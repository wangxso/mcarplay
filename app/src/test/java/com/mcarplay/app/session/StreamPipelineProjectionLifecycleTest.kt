package com.mcarplay.app.session

import android.app.Application
import com.mcarplay.app.RoundActions
import com.mcarplay.app.RoundRetirement
import com.mcarplay.app.RoundSlots
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.audio.AudioDuckingConfig
import com.mcarplay.app.audio.AudioSender
import com.mcarplay.app.audio.CarLifeAudioBridge
import com.mcarplay.app.carlife.CarLifeAudioEvent
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeFrame
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.session.StreamPipelineTestSupport.annexB
import com.mcarplay.app.session.StreamPipelineTestSupport.idr
import com.mcarplay.app.session.StreamPipelineTestSupport.pps
import com.mcarplay.app.session.StreamPipelineTestSupport.sender
import com.mcarplay.app.session.StreamPipelineTestSupport.slice
import com.mcarplay.app.session.StreamPipelineTestSupport.sps720
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * S1（Issue #205）：模拟重连与取消经过真实 [StreamPipeline] 的 claim/publish/release。
 *
 * 源侧走真实 [CarLifeSession] 的 handleVideo/handleAudio 入口（即生产
 * CarWithProjectionSource 适配链），而不是测试专用的 ProjectionOutput 替身，
 * 用来验证旧源迟到回调不会停新 sender、不会串音，取消后桥与租约可清理并再次申请。
 */
class StreamPipelineProjectionLifecycleTest {
    private val ports = FakeStreamPorts()
    private val pipeline = StreamPipeline(ports)

    @Test
    fun simulatedReconnectUsesClaimPublishReleaseAndIsolatesOldSource() {
        val round1 = pipeline.newFormalSession(Application())
        val sender1 = sender(running = true)
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, round1))
        pipeline.sender = sender1
        pipeline.publishOutput("round-1", sender1)
        pushIdr(round1)
        assertEquals(1, pipeline.currentOutput()!!.gate.joins)
        assertEquals(1, ports.sourceFrames)

        // 退役旧轮源/输出，再按 claim -> publish 建立新一轮；发送端由调用方各自管理。
        pipeline.stopFormal()
        val round2 = pipeline.newFormalSession(Application())
        val sender2 = sender(running = true)
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, round2))
        pipeline.sender = sender2
        pipeline.publishOutput("round-2", sender2)
        val joinsBefore = pipeline.currentOutput()!!.gate.joins
        val framesBefore = ports.sourceFrames
        val notesBefore = ports.notes.toList()
        val mediaBefore = ports.media.toList()

        // 旧源仍会从自己的真实会话入口吐出迟到视频/音频与结束回调。
        pushIdr(round1, firstTimestamp = 3)
        round1.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_INIT, audioInitPayload()))
        round1.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_DATA, ByteArray(3_840)))
        failSession(round1, "旧轮迟到结束")

        assertEquals("旧轮视频不得进入新轮门控", joinsBefore, pipeline.currentOutput()!!.gate.joins)
        assertEquals("旧轮视频不得占用新轮节拍", framesBefore, ports.sourceFrames)
        assertEquals("旧轮视频不得改写新轮协商记录", notesBefore, ports.notes)
        assertEquals("旧轮音频不得串入新轮时间线", mediaBefore, ports.media)
        assertTrue("旧轮结束不得停新 sender", sender2.isRunning)
        assertEquals("新轮仍持有源租约", round2, pipeline.currentFormalSession())
        assertSame("新轮输出仍指向新 sender", sender2, pipeline.currentOutput()!!.sender)

        pushIdr(round2)
        assertEquals("新轮仍可正常接入 IDR", 1, pipeline.currentOutput()!!.gate.joins)
        assertTrue(sender2.isRunning)

        pipeline.stopFormal()
        sender1.stop()
        sender2.stop()
    }

    @Test
    fun simulatedCancelStopsBridgeAndLeaseThenAllowsFreshClaim() {
        val round1 = pipeline.newFormalSession(Application())
        val sender1 = sender(running = true)
        val packets1 = AtomicInteger()
        val firstPacket1 = CountDownLatch(1)
        val stopped1 = CountDownLatch(1)
        val audio1 = audioSender(packets1, firstPacket1, stopped1)
        val bridge1 = CarLifeAudioBridge(audio1, 48_000, AudioDuckingConfig(), {})
        bridge1.start()
        ports.bridge = bridge1
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, round1))
        pipeline.sender = sender1
        pipeline.publishOutput("round-1", sender1)
        pushAudio(round1)
        assertTrue("取消前桥必须实际处理音频", firstPacket1.await(3, TimeUnit.SECONDS))

        // 取消终态驱动真实 RoundRetirement，而不是测试自己依次 stop 后只断言输出槽。
        retire(
            pipeline = pipeline,
            sender = sender1,
            audio = audio1,
            bridge = bridge1,
        )
        assertFalse("RoundRetirement 必须停止本轮 sender", sender1.isRunning)
        assertTrue("桥的发送端必须随取消停止", stopped1.await(3, TimeUnit.SECONDS))
        assertFalse("RoundRetirement 必须让 bridge worker 退出", bridge1.isWorkerAlive)
        val stopsAfterRetire = bridge1.acceptedMediaStops
        bridge1.submit(CarLifeChannel.MEDIA, CarLifeAudioEvent.Stop(CarLifeProtocol.MEDIA_STOP))
        assertEquals("RoundRetirement 停止后的桥不得再接受事件", stopsAfterRetire, bridge1.acceptedMediaStops)
        assertNull(pipeline.currentOutput())
        assertNull(pipeline.currentFormalSession())
        val packetsAfterCancel = packets1.get()

        // 旧源取消后的迟到音频/结束不得复活旧桥或占用租约。
        pushAudio(round1)
        failSession(round1, "取消后的旧源结束")
        assertEquals("已停止的桥不得再收旧源音频", packetsAfterCancel, packets1.get())
        assertNull("旧源结束后仍不得占租约", pipeline.currentFormalSession())

        // 同一 StreamPipeline 可再次申请租约、发布输出并接上新桥。
        val round2 = pipeline.newFormalSession(Application())
        val sender2 = sender(running = true)
        val packets2 = AtomicInteger()
        val firstPacket2 = CountDownLatch(1)
        val stopped2 = CountDownLatch(1)
        val audio2 = audioSender(packets2, firstPacket2, stopped2)
        val bridge2 = CarLifeAudioBridge(audio2, 48_000, AudioDuckingConfig(), {})
        bridge2.start()
        ports.bridge = bridge2
        assertTrue("取消清理后必须能再次申请租约", pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, round2))
        pipeline.sender = sender2
        pipeline.publishOutput("round-2", sender2)
        pushAudio(round2)
        assertTrue("新桥必须接收新一轮音频", firstPacket2.await(3, TimeUnit.SECONDS))

        // 旧源迟到回调不能串入新轮时间线，也不能停新 sender。
        val mediaBefore = ports.media.toList()
        pushAudio(round1)
        assertEquals("取消后的旧源音频不得串入新轮", mediaBefore, ports.media)
        failSession(round1, "取消后旧源再次结束")
        assertTrue(sender2.isRunning)
        assertEquals(round2, pipeline.currentFormalSession())

        bridge2.stop()
        assertTrue(stopped2.await(3, TimeUnit.SECONDS))
        assertFalse("显式停止必须让 bridge worker 退出", bridge2.isWorkerAlive)
        pipeline.stopFormal()
        sender2.stop()
    }

    private fun retire(
        pipeline: StreamPipeline,
        sender: VideoSender,
        audio: AudioSender,
        bridge: CarLifeAudioBridge,
    ) {
        val slots =
            object : RoundSlots<AirPlayClient, VideoSender, AudioSender, CarLifeAudioBridge, Any> {
                override var client: AirPlayClient? = null
                override var sender: VideoSender? = sender
                override var audio: AudioSender? = audio
                override var bridge: CarLifeAudioBridge? = bridge
                override val context: Any? = null

                override fun clearRecovery() {
                    pipeline.clearRecovery()
                }

                override fun clearSharedSecret() = Unit

                override fun clearAudioHost() = Unit

                override fun markCancelled(client: AirPlayClient) = Unit

                override fun setSessionInactive() = Unit
            }
        val actions =
            object : RoundActions<AirPlayClient, VideoSender, AudioSender, CarLifeAudioBridge, Any> {
                override fun beginClient(client: AirPlayClient) = Unit

                override fun stopAutoPlayWatch() = Unit

                override fun stopSender(sender: VideoSender) {
                    sender.stop()
                }

                override fun quiesceSender(sender: VideoSender) {
                    sender.quiesceForOrderlyStop()
                }

                override fun releaseWifiLock() = Unit

                override fun stopScreenMonitor(context: Any) = Unit

                override fun setDimmerInactive() = Unit

                override fun restorePhoneScreen(sleepIfCarSide: Boolean) = Unit

                override fun stopAudio(audio: AudioSender) {
                    audio.stop()
                }

                override fun stopBridge(bridge: CarLifeAudioBridge) {
                    bridge.stop()
                }

                override fun stopFormalCarLife() {
                    pipeline.stopFormal()
                }

                override fun closeClient(client: AirPlayClient) = Unit
            }
        RoundRetirement(slots, actions).retire(closeClient = false, preserveScreenSocket = false)
    }

    private fun pushIdr(
        session: CarLifeSession,
        firstTimestamp: Int = 1,
    ) {
        session.handleVideo(videoFrame(timestamp = firstTimestamp, payload = annexB(sps720, pps, idr)))
        // 时间戳推进才冲刷最后一个 NAL；与真实视频口的分帧方式一致。
        session.handleVideo(videoFrame(timestamp = firstTimestamp + 1, payload = annexB(slice)))
    }

    private fun pushAudio(session: CarLifeSession) {
        session.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_INIT, audioInitPayload()))
        session.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_DATA, ByteArray(3_840) { 1 }))
    }

    private fun audioInitPayload(): ByteArray =
        CarLifeProtocol.pbInt(1, 48_000) + CarLifeProtocol.pbInt(2, 2) + CarLifeProtocol.pbInt(3, 16)

    private fun audioSender(
        packets: AtomicInteger,
        firstPacket: CountDownLatch,
        stopped: CountDownLatch,
    ): AudioSender =
        AudioSender(
            host = "127.0.0.1",
            dataPort = 9,
            streamKey = ByteArray(32) { (it + 1).toByte() },
            log = {},
            context = null,
            sampleRate = 48_000,
            codec = AudioCodec.PCM,
            streamType = 100L,
            onPacketSent = {
                packets.incrementAndGet()
                firstPacket.countDown()
            },
            onStopped = { stopped.countDown() },
        )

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
