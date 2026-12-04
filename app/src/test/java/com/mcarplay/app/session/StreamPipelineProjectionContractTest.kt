package com.mcarplay.app.session

import android.app.Application
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.audio.AudioDuckingConfig
import com.mcarplay.app.audio.AudioSender
import com.mcarplay.app.audio.CarLifeAudioBridge
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeFrame
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.carlife.CarWithProjectionSource
import com.mcarplay.app.session.StreamPipelineTestSupport.annexB
import com.mcarplay.app.session.StreamPipelineTestSupport.idr
import com.mcarplay.app.session.StreamPipelineTestSupport.pps
import com.mcarplay.app.session.StreamPipelineTestSupport.sender
import com.mcarplay.app.session.StreamPipelineTestSupport.slice
import com.mcarplay.app.session.StreamPipelineTestSupport.sps720
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** S1（Issue #205）：真实 CarWith 会话经统一投影契约进入原有门控、时间线与音频桥。 */
class StreamPipelineProjectionContractTest {
    private val ports = FakeStreamPorts()
    private val pipeline = StreamPipeline(ports)

    @Test
    fun carWithSessionRoutesVideoThroughProjectionContract() {
        val session = pipeline.newFormalSession(Application())
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        pipeline.publishOutput("projection", sender(running = true))

        session.handleVideo(videoFrame(timestamp = 1, payload = annexB(sps720, pps, idr)))
        // 时间戳推进才冲刷最后一个 NAL；这正是真实视频口的访问单元切分方式。
        session.handleVideo(videoFrame(timestamp = 2, payload = annexB(slice)))

        assertEquals("真实 CarWith 源必须经适配器进入同一 IDR 门控", 1, pipeline.currentOutput()!!.gate.joins)
        assertEquals(1, ports.sourceFrames)
        assertTrue(ports.notes.any { it.second == "CARWITH_VIDEO_FORMAT 1280x720" })
    }

    @Test
    fun carWithAudioFormatPcmAndEndedReachTimelineAndBridge() {
        val session = pipeline.newFormalSession(Application())
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        pipeline.publishOutput("projection", sender())
        val audioSender =
            AudioSender(
                host = "127.0.0.1",
                dataPort = 9,
                streamKey = ByteArray(32) { (it + 1).toByte() },
                log = {},
                context = null,
                sampleRate = 48_000,
                codec = AudioCodec.PCM,
                streamType = 100L,
            )
        val bridge = CarLifeAudioBridge(audioSender, 48_000, AudioDuckingConfig(), {})
        ports.bridge = bridge
        try {
            session.handleAudio(
                audioFrame(
                    CarLifeChannel.MEDIA,
                    CarLifeProtocol.MEDIA_INIT,
                    CarLifeProtocol.pbInt(1, 48_000) + CarLifeProtocol.pbInt(2, 2) + CarLifeProtocol.pbInt(3, 16),
                ),
            )
            session.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_DATA, ByteArray(3_840) { 1 }))
            session.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_STOP, ByteArray(0)))

            assertEquals(
                listOf("CARWITH_AUDIO_FORMAT channel=MEDIA rate=48000 channels=2 bits=16"),
                ports.notes.map { it.second },
            )
            assertEquals(listOf(Triple("projection", false, 3_840)), ports.media)
            assertTrue("PCM must reach the real audio bridge path", ports.media.isNotEmpty())
            assertNull("No decoder error should be reported", ports.finishes.firstOrNull())
        } finally {
            bridge.stop()
            audioSender.stopExternalSource()
        }
    }

    @Test
    fun carWithEndedThroughAdapterStopsSenderAndReleasesLease() {
        val session = pipeline.newFormalSession(Application())
        val sender = sender(running = true)
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        pipeline.publishOutput("ended", sender)

        failSession(session, "CarWith 关键通道 VIDEO 已断开")

        assertFalse("适配器上报的结束必须停掉本轮发送端", sender.isRunning)
        assertNull("结束必须释放源租约", pipeline.currentFormalSession())
        assertEquals(1, ports.finishes.size)
        assertEquals("ended", ports.finishes.single().attempt)
    }

    @Test
    fun detachedAdapterStopsDeliveringAndStopEndsSession() {
        val source = CarWithProjectionSource(Application(), null, false, {})
        val output = RecordingOutput()
        assertTrue(source.attach(output))
        val session = source.session
        session.handleVideo(videoFrame(timestamp = 1, payload = annexB(sps720, pps, idr)))
        session.handleVideo(videoFrame(timestamp = 2, payload = annexB(slice)))
        assertEquals(1, output.videoFrames)

        source.detach()
        session.handleVideo(videoFrame(timestamp = 3, payload = annexB(sps720, pps, idr)))
        session.handleVideo(videoFrame(timestamp = 4, payload = annexB(slice)))
        assertEquals("detach 后旧输出不得再收帧", 1, output.videoFrames)

        source.stop()
        assertFalse(session.isRunning)
    }

    @Test
    fun staleRoundVideoAndAudioAreIsolatedAfterRoundSwitch() {
        val first = pipeline.newFormalSession(Application())
        val firstSender = sender(running = true)
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, first))
        pipeline.publishOutput("first", firstSender)

        val second = pipeline.newFormalSession(Application())
        val secondSender = sender(running = true)
        assertTrue(pipeline.release(first))
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, second))
        pipeline.publishOutput("second", secondSender)

        first.handleVideo(videoFrame(timestamp = 1, payload = annexB(sps720, pps, idr)))
        first.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_DATA, ByteArray(8)))

        assertEquals("旧轮视频不得进入新一轮门控", 0, pipeline.currentOutput()!!.gate.joins)
        assertTrue("旧轮音频不得进入新一轮时间线", ports.media.isEmpty())
        assertTrue(firstSender.isRunning)
        assertTrue(secondSender.isRunning)
    }

    private class RecordingOutput : com.mcarplay.app.media.ProjectionOutput {
        var videoFrames = 0
        var ended = 0

        override fun onVideoFrame(frame: com.mcarplay.app.video.ExternalVideoFrame) {
            videoFrames++
        }

        override fun onAudioEvent(event: com.mcarplay.app.media.SourceAudioEvent) = Unit

        override fun onEnded(reason: String) {
            ended++
        }
    }

    private fun failSession(
        session: CarLifeSession,
        reason: String,
    ) {
        val method = CarLifeSession::class.java.getDeclaredMethod("fail", String::class.java, Exception::class.java)
        method.isAccessible = true
        method.invoke(session, reason, null)
    }

    private fun audioFrame(
        channel: CarLifeChannel,
        kind: Int,
        payload: ByteArray,
    ): CarLifeFrame =
        CarLifeFrame(
            channel = channel.port,
            kind = kind,
            timestamp = 0,
            reserved = 0,
            payload = payload,
        )

    private fun videoFrame(
        timestamp: Int,
        payload: ByteArray,
    ): CarLifeFrame =
        CarLifeFrame(
            channel = CarLifeChannel.VIDEO.port,
            kind = CarLifeProtocol.VIDEO_FRAME,
            timestamp = timestamp,
            reserved = 0,
            payload = payload,
        )
}
