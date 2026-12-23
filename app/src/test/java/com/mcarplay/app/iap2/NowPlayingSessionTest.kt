package com.mcarplay.app.iap2

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NowPlayingSessionTest {
    private val playing =
        NowPlayingState(
            media = NowPlayingMediaItem(persistentId = 1uL, title = "A", artist = "Artist"),
            playback =
                NowPlayingPlayback(
                    status = PlaybackStatus.PLAYING,
                    queueIndex = 1u,
                    queueCount = 5u,
                ),
        )

    @Test
    fun cadillacCanSuppressTheInitialPausedNotificationWithoutChangingOtherReceivers() {
        for (suppress in listOf(false, true)) {
            val session = NowPlayingSession()
            session.onStateUpdate(
                state =
                    NowPlayingState(
                        media = NowPlayingMediaItem(persistentId = 1uL, title = "Paused"),
                        playback = NowPlayingPlayback(status = PlaybackStatus.PAUSED),
                    ),
                nowMs = 1_000L,
            )
            val output =
                session.onStartUpdates(
                    body = request(NowPlayingCodec.PLAYBACK_STATUS),
                    nowMs = 1_000L,
                    suppressInitialNonPlaying = suppress,
                )
            val status = fields(output)[NowPlayingCodec.PLAYBACK_STATUS]!!.single().toInt()
            assertEquals(
                if (suppress) PlaybackStatus.STOPPED.wireValue.toInt() else PlaybackStatus.PAUSED.wireValue.toInt(),
                status,
            )
        }
    }

    @Test
    fun queueStepRoutesOnlyOneAdjacentStepOfTheCurrentAdvertisedQueue() {
        val session = NowPlayingSession()
        session.onStateUpdate(playing, nowMs = 1_000L)
        session.onStartUpdates(
            body =
                request(
                    NowPlayingCodec.PLAYBACK_STATUS,
                    NowPlayingCodec.PLAYBACK_QUEUE_INDEX,
                    NowPlayingCodec.PLAYBACK_QUEUE_COUNT,
                ),
            nowMs = 1_000L,
        )
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_NEXT,
            session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_QUEUE_INDEX, 2L), queueStepEnabled = true).mediaKeyCode,
        )
        assertNull(session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_QUEUE_INDEX, 2L), queueStepEnabled = true).mediaKeyCode)
        assertNull(session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_QUEUE_INDEX, 4L), queueStepEnabled = true).mediaKeyCode)

        session.onStateUpdate(playing.copy(playback = playing.playback!!.copy(queueIndex = 2u)), nowMs = 1_400L)
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_QUEUE_INDEX, 1L), queueStepEnabled = true).mediaKeyCode,
        )
        session.onStopUpdates()
        assertNull(session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_QUEUE_INDEX, 0L), queueStepEnabled = true).mediaKeyCode)
    }

    @Test
    fun queueStepRequiresOptInDeclaredFieldsAndMatchingLiveState() {
        val session = NowPlayingSession()
        session.onStateUpdate(playing, nowMs = 1_000L)
        session.onStartUpdates(
            body =
                request(
                    NowPlayingCodec.PLAYBACK_STATUS,
                    NowPlayingCodec.PLAYBACK_QUEUE_INDEX,
                    NowPlayingCodec.PLAYBACK_QUEUE_COUNT,
                ),
            nowMs = 1_000L,
        )
        assertNull(session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_QUEUE_INDEX, 2L)).mediaKeyCode)
        assertNull(session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_QUEUE_INDEX, 9L), queueStepEnabled = true).mediaKeyCode)

        session.onStateUpdate(
            playing.copy(playback = playing.playback!!.copy(status = PlaybackStatus.PAUSED)),
            nowMs = 1_300L,
        )
        assertNull(session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_QUEUE_INDEX, 2L), queueStepEnabled = true).mediaKeyCode)

        val unsubscribed = NowPlayingSession()
        unsubscribed.onStateUpdate(playing, nowMs = 1_000L)
        unsubscribed.onStartUpdates(
            body = request(NowPlayingCodec.PLAYBACK_STATUS),
            nowMs = 1_000L,
        )
        assertNull(
            unsubscribed.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_QUEUE_INDEX, 2L), queueStepEnabled = true).mediaKeyCode,
        )
    }

    private fun request(vararg playbackIds: Int): ByteArray =
        Iap2Csm.group(
            NowPlayingCodec.GROUP_PLAYBACK,
            *playbackIds.map { Iap2Csm.param(it, ByteArray(0)) }.toTypedArray(),
        )

    private fun fields(output: NowPlayingSession.Output): Map<Int, ByteArray> {
        val frame = output.csmFrames.single()
        val group =
            Iap2Csm
                .parseParams(frame.copyOfRange(Iap2Csm.HEADER_BYTES, frame.size))
                .single { it.id == NowPlayingCodec.GROUP_PLAYBACK }
        return Iap2Csm.parseParams(group.value).associate { it.id to it.value }
    }
}
