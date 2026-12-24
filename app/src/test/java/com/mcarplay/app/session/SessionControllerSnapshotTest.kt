package com.mcarplay.app.session

import com.mcarplay.app.SessionController
import com.mcarplay.app.airplay.StreamFrameCipher
import com.mcarplay.app.video.ExternalVideoSource
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionControllerSnapshotTest {
    @Test
    fun facadeSettersPublishUpdatedAudioAndFrameRateValues() {
        val previous = SessionController.sessionSnapshot()
        val nextTargetFps = if (previous.targetFps == 60) 30 else 60
        val nextAudioEnabled = !previous.audioEnabled

        try {
            SessionController.setAudioEnabledForSession(nextAudioEnabled)
            SessionController.setActiveTargetFps(nextTargetFps)

            val published = SessionController.sessionSnapshot()
            assertEquals(nextAudioEnabled, published.audioEnabled)
            assertEquals(nextTargetFps, published.targetFps)
        } finally {
            if (previous.audioSelection == AudioSelection.UNSET) {
                SessionController.resetAudioSelectionForSession()
            } else {
                SessionController.setAudioEnabledForSession(previous.audioEnabled)
            }
            SessionController.setActiveTargetFps(previous.targetFps)
        }
    }

    @Test
    fun replacingVideoSenderResetsPublishedFramesAndConnectedState() {
        val previousSender = SessionController.videoSender
        val replacement =
            VideoSender(
                host = "127.0.0.1",
                dataPort = 1,
                frameCipher = StreamFrameCipher.ChaCha(ByteArray(32)),
                width = 640,
                height = 480,
                log = {},
                externalVideoSource =
                    object : ExternalVideoSource {
                        override fun requestKeyFrame(): Boolean = true
                    },
            )

        try {
            SessionController.videoSender = replacement
            val holder =
                SessionController::class.java
                    .getDeclaredField("sessionSnapshotHolder")
                    .apply { isAccessible = true }
                    .get(SessionController) as SessionSnapshotHolder
            val sampledConnected =
                holder.publishMetrics(12L) { framesSent ->
                    SessionSnapshot(videoRunning = true, framesSent = framesSent)
                }
            assertTrue(sampledConnected.connected)

            SessionController.videoSender = null
            val reset = SessionController.sessionSnapshot()
            assertEquals(0L, reset.framesSent)
            assertFalse(reset.videoRunning)
            assertFalse(reset.connected)
        } finally {
            SessionController.videoSender = previousSender
        }
    }
}
