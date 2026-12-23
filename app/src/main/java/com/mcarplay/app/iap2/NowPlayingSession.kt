package com.mcarplay.app.iap2

import android.view.KeyEvent

/**
 * Coordinates iAP2 Now Playing subscriptions (`0x5000`/`0x5002`), incremental `0x5001` updates,
 * `0x5003` seek requests, and `FileTransferSender` artwork lifecycles.
 */
class NowPlayingSession(
    val fileTransfer: FileTransferSender = FileTransferSender(),
) {
    data class Output(
        val csmFrames: List<ByteArray> = emptyList(),
        val fileTransferDatagrams: List<ByteArray> = emptyList(),
        val seekRequestMs: Long? = null,
        val mediaKeyCode: Int? = null,
    )

    var subscribed: Boolean = false
        private set

    var subscription: NowPlayingSubscription? = null
        private set

    var lastCanSetElapsedTime: Boolean = false
        private set

    private var currentState: NowPlayingState? = null
    private var currentArtworkJpeg: ByteArray? = null
    private var currentArtworkKey: String? = null

    private var lastSentState: NowPlayingState? = null
    private var lastSentArtworkKey: String? = null
    private var lastSentTransferId: UByte? = null
    private var nextTransferId: Int = FIRST_TRANSFER_ID
    private var lastProgressSentAtMs: Long = -1L
    private var lastSnapshotState: NowPlayingState? = null
    private var queueStepBase: NowPlayingState? = null

    fun onStartUpdates(
        body: ByteArray,
        nowMs: Long,
        idleFallbackFrame: ByteArray? = null,
        fileTransferSupported: Boolean = true,
        fileTransferVersion: Int = 2,
        suppressInitialNonPlaying: Boolean = false,
    ): Output {
        val parsed = NowPlayingCodec.parseStartNowPlayingUpdates(body) ?: return Output()
        subscribed = true
        subscription = parsed
        lastSentState = null
        lastSentArtworkKey = null
        lastSentTransferId = null
        lastProgressSentAtMs = -1L
        lastSnapshotState = null
        queueStepBase = null

        val state =
            currentState?.takeUnless {
                suppressInitialNonPlaying && it.playback?.status != PlaybackStatus.PLAYING
            }
        if (state == null) {
            if (parsed.isEmpty && idleFallbackFrame != null) {
                return Output(csmFrames = listOf(idleFallbackFrame))
            }
            val stopped = NowPlayingState(playback = NowPlayingPlayback(status = PlaybackStatus.STOPPED))
            val filtered = NowPlayingCodec.filter(stopped, parsed)
            if (filtered.isEmpty()) return Output()
            lastSentState = filtered
            lastSnapshotState = stopped
            return Output(csmFrames = listOf(NowPlayingCodec.encodeNowPlayingUpdate(filtered, parsed)))
        }

        return emitInitialSnapshot(state, parsed, nowMs, fileTransferSupported, fileTransferVersion)
    }

    fun onStopUpdates(): Output {
        subscribed = false
        subscription = null
        lastSentState = null
        lastSentArtworkKey = null
        lastSentTransferId = null
        lastProgressSentAtMs = -1L
        lastSnapshotState = null
        queueStepBase = null
        return Output(fileTransferDatagrams = fileTransfer.cancelActive())
    }

    fun onSetInformation(
        body: ByteArray,
        queueStepEnabled: Boolean = false,
    ): Output {
        if (queueStepEnabled) {
            queueStep(body)?.let { keyCode -> return Output(mediaKeyCode = keyCode) }
        }
        val parsed = NowPlayingCodec.parseSetNowPlayingInformation(body) ?: return Output()
        val requestedElapsed = parsed.elapsedMs ?: return Output()
        if (!lastCanSetElapsedTime) return Output()
        // Record the head unit's seek position without triggering a media metadata resend.
        lastSentState =
            lastSentState?.let { prev ->
                prev.copy(playback = (prev.playback ?: NowPlayingPlayback()).copy(elapsedMs = requestedElapsed))
            }
        currentState =
            currentState?.let { cur ->
                cur.copy(playback = (cur.playback ?: NowPlayingPlayback()).copy(elapsedMs = requestedElapsed))
            }
        return Output(seekRequestMs = requestedElapsed.toLong())
    }

    fun onStateUpdate(
        state: NowPlayingState?,
        artworkJpeg: ByteArray? = null,
        artworkKey: String? = null,
        nowMs: Long,
        fileTransferSupported: Boolean = true,
        fileTransferVersion: Int = 2,
    ): Output {
        currentState = state
        currentArtworkJpeg = artworkJpeg
        currentArtworkKey = artworkKey
        queueStepBase?.let { base ->
            if (state == null ||
                !sameTrack(state, base) ||
                state.playback?.queueIndex != base.playback?.queueIndex ||
                state.playback?.queueCount != base.playback?.queueCount
            ) {
                queueStepBase = null
            }
        }

        val sub = subscription
        if (!subscribed || sub == null) return Output()

        if (state == null) {
            val ftOut = fileTransfer.cancelActive()
            lastSentArtworkKey = null
            lastSentTransferId = null
            val alreadyStopped = lastSentState?.playback?.status == PlaybackStatus.STOPPED && lastSentState?.media == null
            if (alreadyStopped) return Output(fileTransferDatagrams = ftOut)
            val stopped = NowPlayingState(playback = NowPlayingPlayback(status = PlaybackStatus.STOPPED))
            val delta = NowPlayingCodec.diff(lastSentState, stopped, sub) ?: return Output(fileTransferDatagrams = ftOut)
            lastSentState = NowPlayingCodec.merge(lastSentState, delta)
            lastSnapshotState = stopped
            delta.playback?.canSetElapsedTime?.let { lastCanSetElapsedTime = it }
            return Output(
                csmFrames = listOf(NowPlayingCodec.encodeNowPlayingUpdate(delta, sub)),
                fileTransferDatagrams = ftOut,
            )
        }

        if (lastSentState == null) {
            return emitInitialSnapshot(state, sub, nowMs, fileTransferSupported, fileTransferVersion)
        }

        val (effectiveState, ftDatagrams) =
            attachArtworkAndTransfer(
                state = state,
                sub = sub,
                nowMs = nowMs,
                fileTransferSupported = fileTransferSupported,
                fileTransferVersion = fileTransferVersion,
            )
        val delta = NowPlayingCodec.diff(lastSentState, effectiveState, sub)
        if (delta == null) {
            return Output(fileTransferDatagrams = ftDatagrams)
        }

        if (isThrottledElapsedOnlyDelta(delta, nowMs)) {
            return Output(fileTransferDatagrams = ftDatagrams)
        }

        if (delta.playback?.elapsedMs != null) {
            lastProgressSentAtMs = nowMs
        }
        delta.playback?.canSetElapsedTime?.let { lastCanSetElapsedTime = it }
        lastSentState = NowPlayingCodec.merge(lastSentState, delta)
        lastSnapshotState = state
        return Output(
            csmFrames = listOf(NowPlayingCodec.encodeNowPlayingUpdate(delta, sub)),
            fileTransferDatagrams = ftDatagrams,
        )
    }

    private fun emitInitialSnapshot(
        state: NowPlayingState,
        sub: NowPlayingSubscription,
        nowMs: Long,
        fileTransferSupported: Boolean,
        fileTransferVersion: Int,
    ): Output {
        val (effectiveState, ftDatagrams) =
            attachArtworkAndTransfer(
                state = state,
                sub = sub,
                nowMs = nowMs,
                fileTransferSupported = fileTransferSupported,
                fileTransferVersion = fileTransferVersion,
            )
        val filtered = NowPlayingCodec.filter(effectiveState, sub)
        if (filtered.isEmpty()) return Output(fileTransferDatagrams = ftDatagrams)
        if (filtered.playback?.elapsedMs != null) lastProgressSentAtMs = nowMs
        filtered.playback?.canSetElapsedTime?.let { lastCanSetElapsedTime = it }
        lastSentState = filtered
        lastSnapshotState = state
        return Output(
            csmFrames = listOf(NowPlayingCodec.encodeNowPlayingUpdate(filtered, sub)),
            fileTransferDatagrams = ftDatagrams,
        )
    }

    private fun attachArtworkAndTransfer(
        state: NowPlayingState,
        sub: NowPlayingSubscription,
        nowMs: Long,
        fileTransferSupported: Boolean,
        fileTransferVersion: Int,
    ): Pair<NowPlayingState, List<ByteArray>> {
        val artworkSubscribed = sub.isEmpty || NowPlayingCodec.MEDIA_ARTWORK_TRANSFER_ID in sub.mediaAttributes
        val jpeg = currentArtworkJpeg
        val key = currentArtworkKey ?: jpeg?.contentHashCode()?.toString()
        val media = state.media
        if (!fileTransferSupported || !artworkSubscribed || media == null || jpeg == null || !fileTransfer.isCompleteJpeg(jpeg)) {
            val ftOut =
                if (jpeg == null && fileTransfer.state != FileTransferSender.State.IDLE) {
                    fileTransfer.cancelActive()
                } else {
                    emptyList()
                }
            if (jpeg == null) {
                lastSentArtworkKey = null
                lastSentTransferId = null
            }
            return state to ftOut
        }
        val cachedTid = lastSentTransferId
        if (key == lastSentArtworkKey && cachedTid != null) {
            if (fileTransfer.isActiveOrCommitted(cachedTid, key)) {
                val tid = media.artworkTransferId ?: cachedTid
                return state.copy(media = media.copy(artworkTransferId = tid)) to emptyList()
            }
            lastSentArtworkKey = null
            lastSentTransferId = null
        }
        val transferId = media.artworkTransferId ?: allocateTransferId()
        val ftOut =
            fileTransfer.startTransfer(
                transferId = transferId,
                jpegBytes = jpeg,
                key = key,
                nowMs = nowMs,
                metadataAssociated = true,
                fileTransferVersion = fileTransferVersion,
            )
        if (ftOut.isEmpty()) return state to emptyList()
        lastSentArtworkKey = key
        lastSentTransferId = transferId
        return state.copy(media = media.copy(artworkTransferId = transferId)) to ftOut
    }

    private fun isThrottledElapsedOnlyDelta(
        delta: NowPlayingState,
        nowMs: Long,
    ): Boolean {
        if (delta.media != null) return false
        val pb = delta.playback ?: return false
        val elapsed = pb.elapsedMs ?: return false
        if (pb != NowPlayingPlayback(elapsedMs = elapsed)) return false
        if (lastProgressSentAtMs < 0L || nowMs - lastProgressSentAtMs >= PROGRESS_THROTTLE_MS) return false
        val prevElapsed = lastSentState?.playback?.elapsedMs ?: return false
        val jump = kotlin.math.abs(elapsed.toLong() - prevElapsed.toLong())
        return jump <= SEEK_JUMP_THRESHOLD_MS
    }

    private fun queueStep(body: ByteArray): Int? {
        val params = Iap2Csm.parseParamsStrict(body) ?: return null
        val param = params.singleOrNull() ?: return null
        if (param.id != NowPlayingCodec.SET_INFO_QUEUE_INDEX) return null
        val target = param.asU32()?.takeIf { it in 0..UInt.MAX_VALUE.toLong() }?.toUInt() ?: return null
        val sub = subscription ?: return null
        if (NowPlayingCodec.PLAYBACK_QUEUE_INDEX !in sub.playbackAttributes ||
            NowPlayingCodec.PLAYBACK_QUEUE_COUNT !in sub.playbackAttributes
        ) {
            return null
        }
        val advertised = lastSnapshotState ?: return null
        val current = currentState ?: return null
        val advertisedPlayback = advertised.playback ?: return null
        val currentPlayback = current.playback ?: return null
        val index = advertisedPlayback.queueIndex ?: return null
        val count = advertisedPlayback.queueCount ?: return null
        if (queueStepBase != null ||
            advertisedPlayback.status != PlaybackStatus.PLAYING ||
            currentPlayback.status != PlaybackStatus.PLAYING ||
            count == 0u ||
            index >= count ||
            target >= count ||
            currentPlayback.queueIndex != index ||
            currentPlayback.queueCount != count ||
            !sameTrack(current, advertised)
        ) {
            return null
        }
        val key =
            when (target.toLong() - index.toLong()) {
                1L -> KeyEvent.KEYCODE_MEDIA_NEXT
                -1L -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> return null
            }
        queueStepBase = advertised
        return key
    }

    private fun sameTrack(
        a: NowPlayingState,
        b: NowPlayingState,
    ): Boolean {
        val left = a.media
        val right = b.media
        return left?.persistentId == right?.persistentId &&
            left?.title == right?.title &&
            left?.artist == right?.artist &&
            left?.durationMs == right?.durationMs
    }

    private fun allocateTransferId(): UByte {
        val id = nextTransferId.toUByte()
        nextTransferId = if (nextTransferId >= LAST_TRANSFER_ID) FIRST_TRANSFER_ID else nextTransferId + 1
        return id
    }

    companion object {
        private const val FIRST_TRANSFER_ID = 0x80
        private const val LAST_TRANSFER_ID = 0xFE
        const val PROGRESS_THROTTLE_MS = 1_000L
        private const val SEEK_JUMP_THRESHOLD_MS = 2_000L
    }
}
