package com.mcarplay.app.session

import android.app.Application
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.audio.AudioDuckingConfig
import com.mcarplay.app.audio.AudioSender
import com.mcarplay.app.audio.CarLifeAudioBridge
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeFrame
import com.mcarplay.app.carlife.CarLifeHudCue
import com.mcarplay.app.carlife.CarLifeHudSource
import com.mcarplay.app.carlife.CarLifePayloadCipher
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.carlife.CarLifeStateMachine
import com.mcarplay.app.carlife.CarWithProjectionSource
import com.mcarplay.app.media.CarLifeHudState
import com.mcarplay.app.session.StreamPipelineTestSupport.annexB
import com.mcarplay.app.session.StreamPipelineTestSupport.client
import com.mcarplay.app.session.StreamPipelineTestSupport.idr
import com.mcarplay.app.session.StreamPipelineTestSupport.plan
import com.mcarplay.app.session.StreamPipelineTestSupport.pps
import com.mcarplay.app.session.StreamPipelineTestSupport.sender
import com.mcarplay.app.session.StreamPipelineTestSupport.slice
import com.mcarplay.app.session.StreamPipelineTestSupport.sps720
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
    fun activatedSourceKeepsAudioAndReturnToCarBeforeOutputPublished() {
        val session = pipeline.newFormalSession(Application())
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        val client = client()
        ports.client = client
        val packets = CountDownLatch(1)
        val audioSender = audioSender(packets)
        val bridge = CarLifeAudioBridge(audioSender, 48_000, AudioDuckingConfig(), {})
        bridge.start()
        ports.bridge = bridge
        try {
            session.handleAudio(audioInitFrame())
            session.handleAudio(audioPcmFrame())

            assertTrue("publishOutput 前音频仍须进入 nativeBridge", packets.await(3, TimeUnit.SECONDS))
            assertEquals("Format 必须被真实桥接受", 1L, bridge.acceptedFormats)
            assertTrue("PCM 必须被真实桥接受", bridge.acceptedPcm > 0L)
            assertNull("输出未发布时不得伪造本轮输出", pipeline.currentOutput())
            assertTrue("未发布窗口不应产生时间线音频", ports.media.isEmpty())

            // MEDIA_STOP（SourceAudioEvent.Ended）必须在未发布窗口到达桥，而不是被 output==null 吞掉。
            session.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_STOP, ByteArray(0)))
            assertEquals("未发布窗口 MEDIA_STOP/Ended 必须到达 nativeBridge", 1L, bridge.acceptedMediaStops)

            assertTrue("返回车机前主屏默认归手机", client.modes.phoneOwnsScreen)
            dispatchReturnToCar(session)
            assertFalse("publishOutput 前返回车机仍须交还主屏", client.modes.phoneOwnsScreen)
            assertTrue("返回车机应标记屏幕需要重建", client.modes.screenNeedsRebuild)
        } finally {
            bridge.stop()
            audioSender.stopExternalSource()
        }
    }

    @Test
    fun returnToCarBeforeOutputPublishedUsesCurrentSessionRoute() {
        val session = pipeline.newFormalSession(Application())
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        val client = client()
        ports.client = client
        assertTrue("返回车机前主屏默认归手机", client.modes.phoneOwnsScreen)

        dispatchReturnToCar(session)

        assertFalse("publishOutput 前返回车机不得因 output==null 丢失", client.modes.phoneOwnsScreen)
        assertTrue("返回车机应标记屏幕需要重建", client.modes.screenNeedsRebuild)
        assertNull("返回车机不是输出事件，不得伪造本轮输出", pipeline.currentOutput())
    }

    @Test
    fun activatedSourceKeepsAudioAndReturnToCarDuringRecoveryOutputWindow() {
        val session = pipeline.newFormalSession(Application())
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        val original = sender(running = true)
        pipeline.sender = original
        pipeline.publishOutput("recovery", original)
        val client = client()
        ports.client = client
        val packets = CountDownLatch(1)
        val audioSender = audioSender(packets)
        val bridge = CarLifeAudioBridge(audioSender, 48_000, AudioDuckingConfig(), {})
        bridge.start()
        ports.bridge = bridge
        var fedDuringWindow = false
        try {
            val port =
                FakeRecoveryPort().apply {
                    screenInfo = null
                    onTeardown = {
                        assertNull("installRecovery 清空窗口内 output 必须为空", pipeline.currentOutput())
                        session.handleAudio(audioInitFrame())
                        session.handleAudio(audioPcmFrame())
                        session.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_STOP, ByteArray(0)))
                        dispatchReturnToCar(session)
                        fedDuringWindow = true
                    }
                }
            pipeline.installRecovery(plan(RecordingScreenHooks()), client, { session }, null, "display", "recovery", port)

            assertEquals(ScreenRecoveryResult.FAILED, pipeline.recoveryOrNull()!!.invoke())

            assertTrue("恢复窗口必须真正执行到 output==null 分支", fedDuringWindow)
            assertTrue("恢复窗口音频仍须进入 nativeBridge", packets.await(3, TimeUnit.SECONDS))
            assertEquals("恢复窗口 Format 必须被真实桥接受", 1L, bridge.acceptedFormats)
            assertTrue("恢复窗口 PCM 必须被真实桥接受", bridge.acceptedPcm > 0L)
            assertEquals("恢复窗口 MEDIA_STOP/Ended 必须到达 nativeBridge", 1L, bridge.acceptedMediaStops)
            assertTrue("恢复窗口不应把音频塞进旧轮时间线", ports.media.isEmpty())
            assertFalse("恢复窗口返回车机仍须交还主屏", client.modes.phoneOwnsScreen)
            assertNull("恢复后输出保持待发布状态", pipeline.currentOutput())
            assertEquals("恢复失败不得释放源租约", session, pipeline.currentFormalSession())
        } finally {
            bridge.stop()
            audioSender.stopExternalSource()
            original.stop()
        }
    }

    @Test
    fun stoppedBridgeRejectsLateFormatPcmAndEnded() {
        val session = pipeline.newFormalSession(Application())
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        val packets = CountDownLatch(1)
        val audioSender = audioSender(packets)
        val bridge = CarLifeAudioBridge(audioSender, 48_000, AudioDuckingConfig(), {})
        bridge.start()
        ports.bridge = bridge
        try {
            bridge.stop()
            assertFalse("桥梁 stop 后 worker 必须有界退出", bridge.isWorkerAlive)

            // Keep the AudioSender object alive; the bridge-level accepted counters are the
            // fail-able fact for Format/PCM, and acceptedMediaStops for Ended.
            session.handleAudio(audioInitFrame())
            session.handleAudio(audioPcmFrame())
            session.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_STOP, ByteArray(0)))

            assertEquals("桥梁停止后不得再接受 Format", 0L, bridge.acceptedFormats)
            assertEquals("桥梁停止后不得再接受 PCM", 0L, bridge.acceptedPcm)
            assertEquals("桥梁停止后不得再接受 MEDIA_STOP/Ended", 0L, bridge.acceptedMediaStops)
            assertFalse("桥梁停止后不得再发出 PCM 包", packets.await(300, TimeUnit.MILLISECONDS))
            assertTrue("output 未发布时格式/PCM/停止事件仍不得伪造 timeline", ports.media.isEmpty())
        } finally {
            bridge.stop()
            audioSender.stopExternalSource()
        }
    }

    @Test
    fun carWithHudGuidanceReachesPublishedStateThroughAdapter() {
        val session = pipeline.newFormalSession(Application(), enableCarLifeHud = true)
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        val cipher = CarLifePayloadCipher(ByteArray(16))
        val hud = hudField(session)
        assertTrue(hud.beginQuery())
        assertEquals(true, hud.acceptCapabilities(capability()))
        setVideoRunning(session, cipher)
        try {
            val turn = CarLifeProtocol.pbInt(1, 2) + CarLifeProtocol.pbInt(2, 7) + CarLifeProtocol.pbInt(5, 35)
            assertTrue(session.handleHudFrame(hudFrame(CarLifeHudSource.NEXT_TURN, cipher.encrypt(turn))))

            assertEquals(
                "HUD guidance must cross CarWithProjectionSource into the current formal source state",
                CarLifeHudCue(turn = 7, meters = 35),
                CarLifeHudState.current,
            )
        } finally {
            session.stop()
            CarLifeHudState.clear()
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
    fun staleRoundVideoAudioAndReturnToCarAreIsolatedAfterRoundSwitch() {
        val first = pipeline.newFormalSession(Application())
        val firstSender = sender(running = true)
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, first))
        pipeline.publishOutput("first", firstSender)

        val second = pipeline.newFormalSession(Application())
        val secondSender = sender(running = true)
        assertTrue(pipeline.release(first))
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, second))
        pipeline.publishOutput("second", secondSender)
        val client = client()
        ports.client = client
        assertTrue("新轮主屏默认归手机", client.modes.phoneOwnsScreen)

        first.handleVideo(videoFrame(timestamp = 1, payload = annexB(sps720, pps, idr)))
        first.handleAudio(audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_DATA, ByteArray(8)))
        dispatchReturnToCar(first)

        assertEquals("旧轮视频不得进入新一轮门控", 0, pipeline.currentOutput()!!.gate.joins)
        assertTrue("旧轮音频不得进入新一轮时间线", ports.media.isEmpty())
        assertTrue("旧轮迟到返回车机不得改变新轮模式", client.modes.phoneOwnsScreen)
        assertFalse("旧轮迟到返回车机不得标记新轮重建", client.modes.screenNeedsRebuild)
        assertTrue(firstSender.isRunning)
        assertTrue(secondSender.isRunning)

        dispatchReturnToCar(second)
        assertFalse("新轮合法返回车机仍须交还主屏", client.modes.phoneOwnsScreen)
        assertTrue(client.modes.screenNeedsRebuild)
    }

    @Test
    fun interruptedStopDoesNotThrowAndWorkerExits() {
        val session = pipeline.newFormalSession(Application())
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        val audioSender = audioSender(CountDownLatch(1))
        val bridge = CarLifeAudioBridge(audioSender, 48_000, AudioDuckingConfig(), {})
        bridge.start()
        try {
            Thread.currentThread().interrupt()
            bridge.stop()
            assertTrue("stop 必须保留调用线程中断标志", Thread.currentThread().isInterrupted)
            Thread.interrupted()
            assertTrue("中断后 bridge worker 最终必须退出", awaitCondition(2_000L) { !bridge.isWorkerAlive })
        } finally {
            Thread.interrupted()
            bridge.stop()
            audioSender.stopExternalSource()
        }
    }

    @Test
    fun bridgeRestartAfterStopTracksNewWorker() {
        val audioSender = audioSender(CountDownLatch(1))
        val bridge = CarLifeAudioBridge(audioSender, 48_000, AudioDuckingConfig(), {})
        try {
            bridge.start()
            assertTrue("bridge 启动后 worker 必须存活", bridge.isWorkerAlive)
            bridge.stop()
            assertFalse("bridge 停止后 worker 必须退出", bridge.isWorkerAlive)
            bridge.start()
            assertTrue("正常停止后 restart 必须跟踪新 worker", bridge.isWorkerAlive)
            bridge.stop()
            assertFalse(bridge.isWorkerAlive)
        } finally {
            bridge.stop()
            audioSender.stopExternalSource()
        }
    }

    @Test
    fun bridgeStopTimeoutKeepsWorkerVisibleRejectsRestartAndOldFinallyCannotClearNewWorker() {
        val audioSender = audioSender(CountDownLatch(1))
        val bridge = CarLifeAudioBridge(audioSender, 48_000, AudioDuckingConfig(), {})
        val release = AtomicBoolean(false)
        val oldWorker =
            Thread(
                {
                    while (!release.get()) {
                        try {
                            Thread.sleep(20L)
                        } catch (_: InterruptedException) {
                            // Deliberately ignore interrupt to simulate a stuck worker past join timeout.
                        }
                    }
                },
                "fake-old-bridge-worker",
            ).apply { isDaemon = true }
        val field = CarLifeAudioBridge::class.java.getDeclaredField("workerThread").apply { isAccessible = true }
        try {
            oldWorker.start()
            field.set(bridge, oldWorker)
            bridge.start()
            assertSame("旧 worker 存活时 start 必须拒绝替换", oldWorker, field.get(bridge))

            val startedAt = System.nanoTime()
            bridge.stop()
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            assertTrue("stop 等待必须有界", elapsedMs < 3_000L)
            assertTrue("join 超时后 worker 必须仍被观测为存活", bridge.isWorkerAlive)

            val newWorker = Thread({}, "fake-new-bridge-worker")
            field.set(bridge, newWorker)
            bridge.clearWorkerIfCurrent(oldWorker)
            assertSame("旧 worker 的 finally 不得覆盖新 worker", newWorker, field.get(bridge))
        } finally {
            release.set(true)
            oldWorker.interrupt()
            oldWorker.join(2_000L)
            field.set(bridge, null)
            audioSender.stopExternalSource()
        }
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

    private fun awaitCondition(
        timeoutMs: Long,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10L)
        }
        return condition()
    }

    private fun hudField(session: CarLifeSession): CarLifeHudSource =
        CarLifeSession::class.java
            .getDeclaredField("hudSource")
            .apply { isAccessible = true }
            .get(session) as CarLifeHudSource

    private fun setVideoRunning(
        session: CarLifeSession,
        cipher: CarLifePayloadCipher,
    ) {
        val state =
            CarLifeSession::class.java
                .getDeclaredField("stateMachine")
                .apply { isAccessible = true }
                .get(session) as CarLifeStateMachine
        state.javaClass
            .getDeclaredField("state")
            .apply { isAccessible = true }
            .set(state, CarLifeStateMachine.State.VIDEO_RUNNING)
        state.javaClass
            .getDeclaredField("payloadCipher")
            .apply { isAccessible = true }
            .set(state, cipher)
        CarLifeSession::class.java
            .getDeclaredField("running")
            .apply { isAccessible = true }
            .set(session, AtomicBoolean(true))
    }

    private fun hudFrame(
        kind: Int,
        payload: ByteArray,
    ): CarLifeFrame =
        CarLifeFrame(
            channel = CarLifeChannel.DATA.port,
            kind = kind,
            timestamp = 0,
            reserved = 0,
            payload = payload,
        )

    private fun capability(): ByteArray = byteArrayOf(8, 1, 18, 4, 8, 0, 16, 1)

    private fun audioInitFrame(): CarLifeFrame =
        audioFrame(
            CarLifeChannel.MEDIA,
            CarLifeProtocol.MEDIA_INIT,
            CarLifeProtocol.pbInt(1, 48_000) + CarLifeProtocol.pbInt(2, 2) + CarLifeProtocol.pbInt(3, 16),
        )

    private fun audioPcmFrame(): CarLifeFrame = audioFrame(CarLifeChannel.MEDIA, CarLifeProtocol.MEDIA_DATA, ByteArray(3_840) { 1 })

    private fun audioSender(packets: CountDownLatch): AudioSender =
        AudioSender(
            host = "127.0.0.1",
            dataPort = 9,
            streamKey = ByteArray(32) { (it + 1).toByte() },
            log = {},
            context = null,
            sampleRate = 48_000,
            codec = AudioCodec.PCM,
            streamType = 100L,
            onPacketSent = { packets.countDown() },
        )

    private fun dispatchReturnToCar(session: CarLifeSession) {
        val method = CarLifeSession::class.java.getDeclaredMethod("handleCommand", CarLifeFrame::class.java)
        method.isAccessible = true
        method.invoke(
            session,
            CarLifeFrame(
                channel = CarLifeProtocol.PORT_COMMAND,
                kind = CarLifeProtocol.MD_RETURN_TO_CAR,
                timestamp = 0,
                reserved = 0,
                payload = ByteArray(0),
            ),
        )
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
