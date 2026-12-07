package com.mcarplay.app.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingCodecTest {
    @Test
    fun subscriptionOnlyTitleAndArtistSendsOnlyRequestedFields() {
        val session = NowPlayingSession()
        val state =
            NowPlayingState(
                media =
                    NowPlayingMediaItem(
                        persistentId = 42uL,
                        title = "Track A",
                        album = "Album X",
                        artist = "Artist Y",
                        durationMs = 240_000u,
                        artworkTransferId = 0x80u,
                    ),
                playback =
                    NowPlayingPlayback(
                        status = PlaybackStatus.PLAYING,
                        elapsedMs = 15_000u,
                        appName = "Music",
                    ),
            )
        session.onStateUpdate(state, nowMs = 100L)

        // 0x5000 subscribing ONLY to title (1) and artist (12) in group 0, no group 1
        val subBody =
            Iap2Csm.group(
                NowPlayingCodec.GROUP_MEDIA_ITEM,
                Iap2Csm.param(NowPlayingCodec.MEDIA_TITLE, ByteArray(0)),
                Iap2Csm.param(NowPlayingCodec.MEDIA_ARTIST, ByteArray(0)),
            )
        val out = session.onStartUpdates(subBody, nowMs = 200L)
        assertEquals(1, out.csmFrames.size)
        assertTrue(out.fileTransferDatagrams.isEmpty())

        val frame = Iap2Csm.Parser().offer(out.csmFrames.single()).single()
        assertEquals(Iap2MessageIds.NOW_PLAYING_UPDATE, frame.messageId)
        val groups = Iap2Csm.parseParams(frame.body).associateBy { it.id }
        assertNotNull(groups[NowPlayingCodec.GROUP_MEDIA_ITEM])
        assertNull(groups[NowPlayingCodec.GROUP_PLAYBACK])

        val mediaChildren = Iap2Csm.parseParams(groups[NowPlayingCodec.GROUP_MEDIA_ITEM]!!.value).associateBy { it.id }
        assertEquals(setOf(NowPlayingCodec.MEDIA_TITLE, NowPlayingCodec.MEDIA_ARTIST), mediaChildren.keys)
        assertEquals("Track A", mediaChildren[NowPlayingCodec.MEDIA_TITLE]?.asString())
        assertEquals("Artist Y", mediaChildren[NowPlayingCodec.MEDIA_ARTIST]?.asString())
    }

    @Test
    fun playbackStatusChangeSendsOnlyGroup1WithoutClearingMediaItem() {
        val session = NowPlayingSession()
        val subBody =
            Iap2Csm.group(
                NowPlayingCodec.GROUP_MEDIA_ITEM,
                Iap2Csm.param(NowPlayingCodec.MEDIA_PERSISTENT_ID, ByteArray(0)),
                Iap2Csm.param(NowPlayingCodec.MEDIA_TITLE, ByteArray(0)),
                Iap2Csm.param(NowPlayingCodec.MEDIA_ARTIST, ByteArray(0)),
            ) +
                Iap2Csm.group(
                    NowPlayingCodec.GROUP_PLAYBACK,
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_STATUS, ByteArray(0)),
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_ELAPSED_MS, ByteArray(0)),
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_CAN_SET_ELAPSED_TIME, ByteArray(0)),
                )
        session.onStartUpdates(subBody, nowMs = 0L)

        val playing =
            NowPlayingState(
                media = NowPlayingMediaItem(persistentId = 99uL, title = "Song", artist = "Band"),
                playback = NowPlayingPlayback(status = PlaybackStatus.PLAYING, elapsedMs = 5_000u, canSetElapsedTime = true),
            )
        val first = session.onStateUpdate(playing, nowMs = 1_000L)
        assertEquals(1, first.csmFrames.size)

        // Pause without changing media item or elapsed time
        val paused = playing.copy(playback = playing.playback!!.copy(status = PlaybackStatus.PAUSED))
        val second = session.onStateUpdate(paused, nowMs = 2_000L)
        assertEquals(1, second.csmFrames.size)

        val frame = Iap2Csm.Parser().offer(second.csmFrames.single()).single()
        val groups = Iap2Csm.parseParams(frame.body).associateBy { it.id }
        assertNull("Media group must not be resent or cleared", groups[NowPlayingCodec.GROUP_MEDIA_ITEM])
        assertNotNull(groups[NowPlayingCodec.GROUP_PLAYBACK])

        val pbChildren = Iap2Csm.parseParams(groups[NowPlayingCodec.GROUP_PLAYBACK]!!.value).associateBy { it.id }
        assertEquals(setOf(NowPlayingCodec.PLAYBACK_STATUS), pbChildren.keys)
        assertEquals(PlaybackStatus.PAUSED.wireValue.toInt(), pbChildren[NowPlayingCodec.PLAYBACK_STATUS]?.asU8())
    }

    @Test
    fun setNowPlayingInformationUpdatesElapsedWithoutResendingMetadata() {
        val session = NowPlayingSession()
        val subBody =
            Iap2Csm.group(
                NowPlayingCodec.GROUP_MEDIA_ITEM,
                Iap2Csm.param(NowPlayingCodec.MEDIA_TITLE, ByteArray(0)),
            ) +
                Iap2Csm.group(
                    NowPlayingCodec.GROUP_PLAYBACK,
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_STATUS, ByteArray(0)),
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_ELAPSED_MS, ByteArray(0)),
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_CAN_SET_ELAPSED_TIME, ByteArray(0)),
                )
        session.onStartUpdates(subBody, nowMs = 0L)

        val state =
            NowPlayingState(
                media = NowPlayingMediaItem(title = "Track"),
                playback = NowPlayingPlayback(status = PlaybackStatus.PLAYING, elapsedMs = 10_000u, canSetElapsedTime = true),
            )
        session.onStateUpdate(state, nowMs = 1_000L)

        // 0x5003/0 sets elapsedMs to 45_000 ms
        val setInfoOut = session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_ELAPSED_MS, 45_000L))
        assertEquals(45_000L, setInfoOut.seekRequestMs)
        assertTrue(setInfoOut.csmFrames.isEmpty())

        // Subsequent update reflecting the seeked position must not resend metadata
        val synced = state.copy(playback = state.playback!!.copy(elapsedMs = 45_000u))
        val after = session.onStateUpdate(synced, nowMs = 2_000L)
        assertTrue(after.csmFrames.isEmpty())

        // Rejected when canSetElapsedTime=false
        session.onStateUpdate(state.copy(playback = state.playback.copy(canSetElapsedTime = false)), nowMs = 3_000L)
        val denied = session.onSetInformation(Iap2Csm.u32(NowPlayingCodec.SET_INFO_ELAPSED_MS, 60_000L))
        assertNull(denied.seekRequestMs)
    }

    @Test
    fun nullFieldsAreOmittedAndMalformedPacketsAreRejected() {
        val state =
            NowPlayingState(
                media = NowPlayingMediaItem(title = "Only Title", artist = null, album = null),
                playback = NowPlayingPlayback(status = PlaybackStatus.PLAYING, elapsedMs = null, appName = null),
            )
        val encoded = NowPlayingCodec.encodeNowPlayingUpdate(state)
        val frame = Iap2Csm.Parser().offer(encoded).single()
        val groups = Iap2Csm.parseParams(frame.body).associateBy { it.id }
        val mediaIds = Iap2Csm.parseParams(groups[0]!!.value).map { it.id }
        val pbIds = Iap2Csm.parseParams(groups[1]!!.value).map { it.id }
        assertEquals(listOf(NowPlayingCodec.MEDIA_TITLE), mediaIds)
        assertEquals(listOf(NowPlayingCodec.PLAYBACK_STATUS), pbIds)

        // Malformed 0x5000 (truncated TLV header) and malformed 0x5003 (wrong length for elapsedMs)
        assertNull(NowPlayingCodec.parseStartNowPlayingUpdates(byteArrayOf(0x00, 0x05)))
        assertNull(NowPlayingCodec.parseSetNowPlayingInformation(Iap2Csm.u16(0, 123)))
        assertFalse(NowPlayingState().isEmpty().not())
    }

    @Test
    fun failedCanceledOrTimedOutArtworkTransferRetriesWithNewTransferIdOnNextUpdate() {
        val session = NowPlayingSession()
        val subBody =
            Iap2Csm.group(
                NowPlayingCodec.GROUP_MEDIA_ITEM,
                Iap2Csm.param(NowPlayingCodec.MEDIA_TITLE, ByteArray(0)),
                Iap2Csm.param(NowPlayingCodec.MEDIA_ARTWORK_TRANSFER_ID, ByteArray(0)),
            )
        session.onStartUpdates(subBody, nowMs = 0L)

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val state = NowPlayingState(media = NowPlayingMediaItem(title = "Cover Song"))

        val first = session.onStateUpdate(state, artworkJpeg = jpeg, artworkKey = "cover-1", nowMs = 100L)
        assertEquals(1, first.fileTransferDatagrams.size)
        val tid1 = first.fileTransferDatagrams.single()[0].toUByte()
        assertEquals(FileTransferSender.CMD_SETUP, first.fileTransferDatagrams.single()[1].toInt() and 0xFF)

        // While transfer is active or after CMD_SUCCESS, same key reuses cached tid1 without new SETUP
        val whileActive = session.onStateUpdate(state, artworkJpeg = jpeg, artworkKey = "cover-1", nowMs = 200L)
        assertTrue(whileActive.fileTransferDatagrams.isEmpty())

        // Simulate receiver FAILURE on tid1
        session.fileTransfer.onCarDatagram(byteArrayOf(tid1.toByte(), FileTransferSender.CMD_START.toByte()), 210L, 64)
        session.fileTransfer.onCarDatagram(byteArrayOf(tid1.toByte(), FileTransferSender.CMD_FAILURE.toByte()), 220L, 64)

        val retryAfterFailure = session.onStateUpdate(state, artworkJpeg = jpeg, artworkKey = "cover-1", nowMs = 300L)
        assertEquals(1, retryAfterFailure.fileTransferDatagrams.size)
        assertEquals(1, retryAfterFailure.csmFrames.size)
        val tid2 = retryAfterFailure.fileTransferDatagrams.single()[0].toUByte()
        assertTrue(tid2 != tid1)
        val retryFrame = Iap2Csm.Parser().offer(retryAfterFailure.csmFrames.single()).single()
        val retryMedia = Iap2Csm.parseParams(Iap2Csm.parseParams(retryFrame.body).single().value).associateBy { it.id }
        assertEquals(tid2.toInt(), retryMedia[NowPlayingCodec.MEDIA_ARTWORK_TRANSFER_ID]?.asU8())

        // Simulate CANCEL on tid2 -> next update also retries with fresh tid3
        session.fileTransfer.onCarDatagram(byteArrayOf(tid2.toByte(), FileTransferSender.CMD_CANCEL.toByte()), 310L, 64)
        val retryAfterCancel = session.onStateUpdate(state, artworkJpeg = jpeg, artworkKey = "cover-1", nowMs = 400L)
        assertEquals(1, retryAfterCancel.fileTransferDatagrams.size)
        val tid3 = retryAfterCancel.fileTransferDatagrams.single()[0].toUByte()
        assertTrue(tid3 != tid2)

        // Simulate pollTimeout on tid3 -> next update also retries with fresh tid4
        val timedOut = session.fileTransfer.pollTimeout(400L + FileTransferSender.DEFAULT_TRANSFER_TIMEOUT_MS + 1L)
        assertEquals(1, timedOut.size)
        val retryAfterTimeout =
            session.onStateUpdate(
                state,
                artworkJpeg = jpeg,
                artworkKey = "cover-1",
                nowMs = 400L + FileTransferSender.DEFAULT_TRANSFER_TIMEOUT_MS + 2L,
            )
        assertEquals(1, retryAfterTimeout.fileTransferDatagrams.size)
        val tid4 = retryAfterTimeout.fileTransferDatagrams.single()[0].toUByte()
        assertTrue(tid4 != tid3)

        // Once CMD_SUCCESS commits tid4, same key reuses tid4 and does not resend SETUP
        session.fileTransfer.onCarDatagram(byteArrayOf(tid4.toByte(), FileTransferSender.CMD_START.toByte()), 20_000L, 64)
        session.fileTransfer.onCarDatagram(byteArrayOf(tid4.toByte(), FileTransferSender.CMD_SUCCESS.toByte()), 20_010L, 64)
        val afterCommit = session.onStateUpdate(state, artworkJpeg = jpeg, artworkKey = "cover-1", nowMs = 20_100L)
        assertTrue(afterCommit.fileTransferDatagrams.isEmpty())
    }
}
