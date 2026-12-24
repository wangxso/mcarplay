package com.mcarplay.app.replay

import android.app.Application
import com.mcarplay.app.RoundActions
import com.mcarplay.app.RoundRetirement
import com.mcarplay.app.RoundSlots
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayCrypto
import com.mcarplay.app.airplay.ModeArbiter
import com.mcarplay.app.airplay.StreamFrameCipher
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.audio.AudioDuckingConfig
import com.mcarplay.app.audio.AudioSender
import com.mcarplay.app.audio.CarLifeAudioBridge
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeFrame
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.WifiBindingMatch
import com.mcarplay.app.iap2.WifiCredentialCache
import com.mcarplay.app.iap2.WifiCredentialSource
import com.mcarplay.app.iap2.WifiHandoffAction
import com.mcarplay.app.iap2.WifiHandoffPolicy
import com.mcarplay.app.iap2.WifiIdentityChange
import com.mcarplay.app.iap2.rememberEndpoint
import com.mcarplay.app.media.ProjectionOutput
import com.mcarplay.app.net.EndpointResolver
import com.mcarplay.app.net.syntheticWifiFixture
import com.mcarplay.app.session.AttemptScope
import com.mcarplay.app.session.EventCommandRouter
import com.mcarplay.app.session.FakeStreamPorts
import com.mcarplay.app.session.ProjectionControlSurface
import com.mcarplay.app.session.ProjectionMediaOutput
import com.mcarplay.app.session.ProjectionTimelinePort
import com.mcarplay.app.session.ScreenSenderHooks
import com.mcarplay.app.session.ScreenSenderPlan
import com.mcarplay.app.session.StreamPipeline
import com.mcarplay.app.session.StreamPipelineTestSupport
import com.mcarplay.app.session.asProjectionVideoSink
import com.mcarplay.app.transport.Iap2LinkChannel
import com.mcarplay.app.video.ExternalVideoSource
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * TI-7: Automated end-to-end tests connecting [SimulatedCarWithMediaSource], [VirtualIap2Receiver],
 * [Iap2SenderSession], [AirPlayClient], [VideoSender], [AudioSender], [EventCommandRouter],
 * [VirtualAirPlayRtspReceiver], and [FaultInjector].
 */
class EndToEndVirtualCarPlayTest {
    @Test
    fun endToEndColdStartBringupVideoAudioTouchAndOrderlyTeardown() {
        val touchUuid = "touch-1"
        val receiverConfig =
            VirtualAirPlayRtspReceiver.Config(
                hidDevices =
                    listOf(
                        mapOf(
                            "uuid" to touchUuid,
                            "name" to "VirtualTouch",
                            "hidDescriptor" to digitizerDescriptor(maxX = 1279, maxY = 719),
                        ),
                    ),
            )
        VirtualAirPlayRtspReceiver(receiverConfig).use { rtspReceiver ->
            val iap2Receiver =
                VirtualIap2Receiver(
                    VirtualIap2Receiver.Config(
                        airPlayIp = "127.0.0.1",
                        airPlayPort = rtspReceiver.port,
                        wifiSsid = "E2ECar-5G",
                        wifiPassphrase = "E2ESecretPass1",
                    ),
                )
            val channel = Iap2LinkChannel(iap2Receiver.stream, name = "e2e-iap2", role = Iap2LinkChannel.Role.INITIATOR)
            var client: AirPlayClient? = null
            var videoSender: VideoSender? = null
            var audioSender: AudioSender? = null
            var bridge: CarLifeAudioBridge? = null
            val scope = TestAttemptScope()
            try {
                val session = Iap2SenderSession(channel, log = {}, bluetoothMac = "5C:40:71:A4:0A:90")
                val endpoint = session.run(timeoutMillis = 10_000L)
                assertEquals("E2ECar-5G", endpoint.ssid)
                assertEquals(rtspReceiver.port, endpoint.airPlayPort)

                client = AirPlayClient(endpoint, log = {})
                assertTrue(client.reconnect())
                val setup = client.runSetup()!!
                assertEquals(1280, setup.displayWidth)
                assertEquals(720, setup.displayHeight)
                assertTrue(client.record())
                val screen = client.runScreenStream(null, setup.displayUuid)
                assertNotNull(screen)
                assertEquals(rtspReceiver.screenDataPort, screen!!.dataPort)

                val mediaSource = SimulatedCarWithMediaSource(setup.displayWidth, setup.displayHeight)

                // 1. Production VideoSender (128B headers + avcC config + encrypted frames)
                val senderVideo =
                    VideoSender(
                        host = "127.0.0.1",
                        dataPort = screen.dataPort,
                        frameCipher = screen.cipher,
                        width = setup.displayWidth,
                        height = setup.displayHeight,
                        log = {},
                        // S1：接收端要帧走统一 ProjectionSource 控制面
                        externalVideoSource = mediaSource,
                        uptimeMs = { System.nanoTime() / 1_000_000L },
                    ).also { videoSender = it }
                assertTrue(senderVideo.start {})

                // 2. Production AudioSender (RTP header + ChaCha20-Poly1305 sealed big-endian PCM + 8B nonce)
                val audioKey = ByteArray(32) { (it + 1).toByte() }
                val senderAudio =
                    AudioSender(
                        host = "127.0.0.1",
                        dataPort = rtspReceiver.audioDataPort,
                        streamKey = audioKey,
                        log = {},
                        context = null,
                        sampleRate = 48_000,
                        codec = AudioCodec.PCM,
                        streamType = 100L,
                    ).also { audioSender = it }
                assertTrue(senderAudio.startExternalSource())
                val audioBridge = CarLifeAudioBridge(senderAudio, 48_000, AudioDuckingConfig(), {}).also { bridge = it }
                audioBridge.start()

                val timeline = RecordingProjectionTimeline()
                val endedReasons = CopyOnWriteArrayList<String>()
                var roundCurrent = true
                // S1：模拟源与真实 CarWith 共用同一生产 ProjectionMediaOutput（门控/时间线/音频桥）。
                val projectionOutput =
                    ProjectionMediaOutput(
                        attempt = "e2e-round-1",
                        video = senderVideo.asProjectionVideoSink(),
                        timeline = timeline,
                        log = {},
                        audio = { channel, event -> audioBridge.submit(channel, event) },
                        onEnded = { reason ->
                            endedReasons += reason
                            roundCurrent = false
                            senderVideo.stop()
                        },
                        isCurrent = { roundCurrent },
                    )
                assertTrue(mediaSource.attach(projectionOutput))
                assertTrue("Same output attach must be idempotent", mediaSource.attach(projectionOutput))
                assertFalse(
                    "Attach with a different output must fail",
                    mediaSource.attach(
                        object : ProjectionOutput {
                            override fun onVideoFrame(frame: com.mcarplay.app.video.ExternalVideoFrame) = Unit

                            override fun onAudioEvent(event: com.mcarplay.app.media.SourceAudioEvent) = Unit

                            override fun onEnded(reason: String) = Unit
                        },
                    ),
                )
                repeat(3) { assertTrue(mediaSource.emitNextVideoFrame()) }
                repeat(3) { assertTrue(mediaSource.emitNextAudioFrame()) }

                assertTrue(
                    "Virtual receiver must receive VideoConfig (opcode=1) and 3 encrypted video frames (opcode=0)",
                    rtspReceiver.awaitScreenPackets(minCount = 4, timeoutMs = 15_000L),
                )
                val screenPackets = rtspReceiver.receivedScreenPackets
                assertEquals(1, screenPackets.first().opcode)
                assertEquals(
                    1,
                    screenPackets
                        .first()
                        .body
                        .firstOrNull()
                        ?.toInt()
                        ?.and(0xFF),
                )
                val videoFrames = screenPackets.filter { it.opcode == 0 }
                assertTrue("Expected at least 3 opcode=0 video frames, got ${videoFrames.size}", videoFrames.size >= 3)
                assertTrue(videoFrames.all { it.header.size == 128 && it.body.isNotEmpty() })
                assertTrue("VideoSender must route receiver key-frame requests to the source", senderVideo.requestKeyFrame())
                assertEquals("Request must arrive through VideoSender -> ExternalVideoSource", 1, mediaSource.keyFrameRequests)
                assertTrue("Contract night-mode surface must reach the simulated source", mediaSource.setNightMode(true))
                assertEquals(listOf(true), mediaSource.nightModesRecorded)
                assertEquals(3, timeline.sourceFrames.get())
                assertEquals("Audio timeline must observe the same PCM path", listOf(3_840, 3_840, 3_840), timeline.media.toList())
                assertTrue(
                    "Virtual receiver must observe encrypted RTP audio packets over UDP",
                    rtspReceiver.awaitAudioPackets(minCount = 2, timeoutMs = 15_000L),
                )
                val audioPacket = rtspReceiver.receivedAudioPackets.first()
                assertEquals(12 + AudioSender.PACKET_BYTES + 16 + 8, audioPacket.size)
                assertEquals(0x80, audioPacket[0].toInt() and 0xC0)
                assertEquals(100, audioPacket[1].toInt() and 0x7F)
                assertTrue("First RTP audio packet must carry Marker bit", (audioPacket[1].toInt() and 0x80) != 0)
                val nonce = ByteArray(12).also { audioPacket.copyInto(it, destinationOffset = 4, startIndex = audioPacket.size - 8) }
                val aad = audioPacket.copyOfRange(4, 12)
                val decryptedPcm =
                    AirPlayCrypto.chachaOpen(
                        key = audioKey,
                        nonce = nonce,
                        ciphertextAndTag = audioPacket.copyOfRange(12, audioPacket.size - 8),
                        aad = aad,
                    )
                assertEquals(AudioSender.PACKET_BYTES, decryptedPcm.size)

                // 3. Production EventChannel -> EventCommandRouter -> TouchReports -> TouchTarget
                val deliveredTouches = CopyOnWriteArrayList<RecordedTouch>()
                val touchesLatch = CountDownLatch(2)
                val touchTarget =
                    object : EventCommandRouter.TouchTarget {
                        override val videoWidth: Int = setup.displayWidth
                        override val videoHeight: Int = setup.displayHeight

                        override fun sendTouch(
                            x: Int,
                            y: Int,
                            down: Boolean,
                        ): Boolean {
                            val accepted = mediaSource.sendTouch(x, y, down)
                            deliveredTouches += RecordedTouch(x, y, down)
                            touchesLatch.countDown()
                            return accepted
                        }
                    }
                val router =
                    EventCommandRouter(
                        scope = scope,
                        setup = setup,
                        isStaleClient = { false },
                        client =
                            object : EventCommandRouter.EventClient {
                                override val modes = ModeArbiter()

                                override fun onIapEventBytes(data: ByteArray) = Unit
                            },
                        counters =
                            object : EventCommandRouter.EventCounters {
                                override var touchLogCount: Int = 0
                                override var consumerReleaseCount: Int = 0
                                override var iapEventMessageCount: Int = 0
                                override var forceKeyFrameCount: Int = 0
                                override var requestUiCount: Int = 0
                            },
                        nowUptimeMillis = { System.nanoTime() / 1_000_000L },
                        output =
                            object : EventCommandRouter.EventOutput {
                                override fun appendLog(line: String) = Unit

                                override fun routeCarMediaKey(
                                    keyCode: Int,
                                    label: String,
                                ) = Unit

                                override fun injectNavigationKey(keyCode: Int) = Unit

                                override fun enqueueModesAssert(
                                    reason: String,
                                    requestKeyFrame: Boolean,
                                    retakeScreen: Boolean,
                                    rebuildStream: Boolean,
                                ) = Unit

                                override fun runBackground(
                                    name: String,
                                    task: () -> Unit,
                                ) = task()

                                override fun retryAudioAfterClaimReturned() = Unit

                                override fun onTouchSent() = Unit
                            },
                        currentVideoSender = { null },
                        currentTouchTarget = { touchTarget },
                        audioEnabled = { true },
                        audioStreamRunning = { true },
                        resolveScreenReturnRebuild = { false },
                    )
                client.connectEventChannel(sessionKey = null, setup = setup) { command ->
                    router.onCommand(command)
                }
                assertTrue(rtspReceiver.awaitEventChannelConnected(3_000L))
                assertTrue(
                    rtspReceiver.sendEventCommand(
                        mapOf(
                            "type" to "hidSendReport",
                            "uuid" to touchUuid,
                            "hidReport" to singleAbsoluteTouchReport(x = 640, y = 360, down = true),
                        ),
                    ),
                )
                assertTrue(
                    rtspReceiver.sendEventCommand(
                        mapOf(
                            "type" to "hidSendReport",
                            "uuid" to touchUuid,
                            "hidReport" to singleAbsoluteTouchReport(x = 640, y = 360, down = false),
                        ),
                    ),
                )
                assertTrue("Production EventCommandRouter must dispatch DOWN and UP touches", touchesLatch.await(3, TimeUnit.SECONDS))
                assertEquals(listOf(true, false), deliveredTouches.map { it.down })
                assertTrue(deliveredTouches.all { it.x in 638..642 && it.y in 358..362 })
                assertEquals(
                    "ProjectionSource must receive the same DOWN/UP taps",
                    listOf(SimulatedCarWithMediaSource.ACTION_DOWN, SimulatedCarWithMediaSource.ACTION_UP),
                    mediaSource.touchEventsRecorded.map { it.action },
                )

                client.startFeedbackLoop()
                assertNotNull(rtspReceiver.awaitRequest(3_000L) { it.method == "POST" && it.path.endsWith("/feedback") })

                // 源中止：生产 onEnded 停旧发送端；旧源仍附着时迟到帧被 isCurrent 隔离。
                assertTrue(mediaSource.emitEnded("e2e_source_aborted"))
                assertEquals(listOf("e2e_source_aborted"), endedReasons)
                assertFalse("onEnded must stop the round-1 sender", senderVideo.isRunning)
                val round1Packets = rtspReceiver.receivedScreenPackets.size
                assertTrue("Ended round still owns its old output reference", mediaSource.emitNextVideoFrame())
                assertTrue(mediaSource.emitNextAudioFrame())
                assertEquals("Ended round must not emit more screen packets", round1Packets, rtspReceiver.receivedScreenPackets.size)

                // 重连：新源绑定新生产输出与同一虚拟接收端端口，旧轮不干扰新轮。
                val reconnectSource = SimulatedCarWithMediaSource(setup.displayWidth, setup.displayHeight)
                val reconnectSender =
                    VideoSender(
                        host = "127.0.0.1",
                        dataPort = screen.dataPort,
                        frameCipher = screen.cipher,
                        width = setup.displayWidth,
                        height = setup.displayHeight,
                        log = {},
                        externalVideoSource = reconnectSource,
                        uptimeMs = { System.nanoTime() / 1_000_000L },
                    ).also { videoSender = it }
                assertTrue(reconnectSender.start {})
                val reconnectOutput =
                    ProjectionMediaOutput(
                        attempt = "e2e-round-2",
                        video = reconnectSender.asProjectionVideoSink(),
                        timeline = RecordingProjectionTimeline(),
                        log = {},
                        audio = { channel, event -> audioBridge.submit(channel, event) },
                        onEnded = { reconnectSender.stop() },
                    )
                assertTrue(reconnectSource.attach(reconnectOutput))
                repeat(2) { assertTrue(reconnectSource.emitNextVideoFrame()) }
                assertTrue(
                    "Reconnected round must deliver a fresh VideoConfig and IDR",
                    rtspReceiver.awaitScreenPackets(minCount = round1Packets + 3, timeoutMs = 15_000L),
                )
                assertFalse("Stopped round-1 sender must stay stopped after reconnect", senderVideo.isRunning)
                assertEquals(2, rtspReceiver.receivedScreenPackets.drop(round1Packets).count { it.opcode == 0 })
                reconnectSource.detach()

                mediaSource.detach()
                assertFalse("Detached source must not emit into the old output", mediaSource.emitNextVideoFrame())
                audioBridge.stop()
                audioSender?.stopExternalSource()
                videoSender?.stop()
                client.beginOrderlyStop()
                assertTrue(client.stopLikeIphone())
            } finally {
                scope.cancel(DiagnosticCode.USER_STOP)
                runCatching { bridge?.stop() }
                runCatching { audioSender?.stopExternalSource() }
                runCatching { videoSender?.stop() }
                client?.close()
                channel.close()
                iap2Receiver.close()
            }
        }
    }

    /**
     * S1 #205 test_asset: CarWith + simulated media through the real [StreamPipeline] lease,
     * published production [ProjectionMediaOutput], [VideoSender], [AudioSender] and virtual
     * AirPlay receiver. This is the pipeline-level variant of the simulated-source E2E:
     * claim -> publishOutput -> virtual first frame/PCM -> return-to-car pause/resume ->
     * RoundRetirement reconnect -> stale callback isolation -> cancel/release/reclaim.
     *
     * Production [com.mcarplay.app.session.AttemptScreenPlanFactory] policy, SessionController
     * orchestration and L3 device behavior remain covered separately (or pending L3).
     */
    @Test
    fun endToEndStreamPipelineClaimReconnectCancelWithVirtualReceiver() {
        VirtualAirPlayRtspReceiver().use { rtspReceiver ->
            val iap2Receiver =
                VirtualIap2Receiver(
                    VirtualIap2Receiver.Config(
                        airPlayIp = "127.0.0.1",
                        airPlayPort = rtspReceiver.port,
                        wifiSsid = "E2EPipeline-5G",
                        wifiPassphrase = "E2EPipelinePass1",
                    ),
                )
            val channel = Iap2LinkChannel(iap2Receiver.stream, name = "e2e-pipeline-iap2", role = Iap2LinkChannel.Role.INITIATOR)
            var client: AirPlayClient? = null
            var pipeline: StreamPipeline? = null
            var sender1: VideoSender? = null
            var sender2: VideoSender? = null
            var audio1: AudioSender? = null
            var audio2: AudioSender? = null
            var bridge1: CarLifeAudioBridge? = null
            var bridge2: CarLifeAudioBridge? = null
            try {
                val endpoint = Iap2SenderSession(channel, log = {}, bluetoothMac = "5C:40:71:A4:0A:90").run(timeoutMillis = 10_000L)
                val airPlay = AirPlayClient(endpoint, log = {}).also { client = it }
                assertTrue(airPlay.reconnect())
                val setup = airPlay.runSetup()!!
                assertEquals(1280, setup.displayWidth)
                assertEquals(720, setup.displayHeight)
                assertTrue(airPlay.record())
                val screen = airPlay.runScreenStream(null, setup.displayUuid)
                assertNotNull(screen)

                val ports = FakeStreamPorts().apply { this.client = airPlay }
                val streamPipeline = StreamPipeline(ports).also { pipeline = it }
                val hooks = PipelineScreenHooks()
                val plan =
                    ScreenSenderPlan(
                        host = "127.0.0.1",
                        width = 1280,
                        height = 720,
                        targetFps = 30,
                        keepAliveWithStats = false,
                        receiverMaxFps = 30,
                        externalVideoSource =
                            object : ExternalVideoSource {
                                override fun requestKeyFrame(): Boolean = true
                            },
                        phoneOwnsScreen = { airPlay.modes.phoneOwnsScreen },
                        hooks = hooks,
                    )

                // Round 1: claim -> publishOutput through the production sender factory.
                val round1 = streamPipeline.newFormalSession(Application())
                assertTrue(streamPipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, round1))
                val round1Sender = streamPipeline.newScreenSender(plan, screen!!).also { sender1 = it }
                streamPipeline.sender = round1Sender
                streamPipeline.publishOutput("e2e-pipeline-round-1", round1Sender)
                assertTrue(round1Sender.openDataPort())
                assertTrue(round1Sender.start {})
                assertSame(round1Sender, streamPipeline.outputSender())

                val audioKey1 = ByteArray(32) { (it + 1).toByte() }
                val round1Audio = startPipelineAudio(rtspReceiver.audioDataPort, audioKey1).also { audio1 = it }
                val round1Bridge = startPipelineBridge(round1Audio).also { bridge1 = it }
                ports.bridge = round1Bridge

                val controls = ProjectionControlSurface { streamPipeline.currentFormalSource() }
                val round1Source = controls.currentSource()
                assertNotNull("claim 后控制面必须解析到当前 ProjectionSource", round1Source)

                // First real frame while the phone owns the screen.
                assertTrue("首帧前主屏必须归手机", airPlay.modes.phoneOwnsScreen)
                pushPipelineVideo(round1, firstTimestamp = 1)
                assertTrue("虚拟接收端必须收到 VideoConfig 与首帧", rtspReceiver.awaitScreenPackets(minCount = 2, timeoutMs = 15_000L))
                val firstPackets = rtspReceiver.receivedScreenPackets
                assertEquals(1, firstPackets.first().opcode)
                assertTrue("必须实际发出 opcode=0 视频帧", firstPackets.any { it.opcode == 0 && it.header.size == 128 })
                assertTrue(
                    "VideoSender 首帧观察器必须被触发",
                    awaitCondition(10_000L) { hooks.videoFrames.get() > 0 },
                )

                // Return-to-car through the published output: the real mode arbiter hands the
                // screen to the car and VideoSender must pause until a new IDR after recovery.
                val packetsBeforePause = rtspReceiver.receivedScreenPackets.size
                val opcode0BeforePause = rtspReceiver.receivedScreenPackets.count { it.opcode == 0 }
                val configsBeforePause = rtspReceiver.receivedScreenPackets.count { it.opcode == 1 }
                val mediaPacketsBeforePause = mediaPacketCount(rtspReceiver)
                streamPipeline.currentOutput()!!.onReturnToCar()
                assertFalse("返回车机必须交还主屏", airPlay.modes.phoneOwnsScreen)
                assertTrue(airPlay.modes.screenNeedsRebuild)
                pushPipelineVideo(round1, firstTimestamp = 3)
                assertTrue("返回车机后必须暂停屏幕输出", awaitCondition(10_000L) { true in hooks.suspended })
                assertEquals("暂停期间不得再写视频/配置包（keepalive 不计）", mediaPacketsBeforePause, mediaPacketCount(rtspReceiver))

                airPlay.modes.onUserRequestedUi(takeAudio = false)
                assertTrue("用户重进 CarPlay 后主屏必须归还手机", airPlay.modes.phoneOwnsScreen)
                assertTrue("恢复探针前接收端必须已静止", awaitMediaQuiescent(rtspReceiver))
                val mediaPacketsBeforeResumeProbe = mediaPacketCount(rtspReceiver)
                val configsBeforeResumeProbe = rtspReceiver.receivedScreenPackets.count { it.opcode == 1 }
                pushPipelineInterFrame(round1, firstTimestamp = 5)
                val pFrameLeaked =
                    awaitCondition(400L) {
                        mediaPacketCount(rtspReceiver) > mediaPacketsBeforeResumeProbe ||
                            rtspReceiver.receivedScreenPackets.count { it.opcode == 1 } > configsBeforeResumeProbe
                    }
                assertFalse("P 帧不得在恢复 IDR 前放行", pFrameLeaked)
                pushPipelineVideo(round1, firstTimestamp = 7)
                assertTrue("归还主屏后必须从新 IDR 恢复", awaitCondition(10_000L) { false in hooks.suspended })
                assertTrue(
                    "恢复后必须重新出画",
                    rtspReceiver.awaitScreenPackets(minCount = packetsBeforePause + 1, timeoutMs = 15_000L),
                )
                assertTrue(
                    "恢复后必须重发 VideoConfig 并出现新的 opcode=0 可见视频帧（新 IDR）",
                    awaitCondition(15_000L) {
                        val resumed = rtspReceiver.receivedScreenPackets.drop(packetsBeforePause)
                        resumed.any { it.opcode == 1 } && resumed.any { it.opcode == 0 }
                    },
                )
                val resumedMedia =
                    rtspReceiver.receivedScreenPackets
                        .drop(packetsBeforePause)
                        .filter { it.opcode == 0 || it.opcode == 1 }
                val configIndex = resumedMedia.indexOfFirst { it.opcode == 1 }
                val resumedFrameIndex = resumedMedia.indexOfFirst { it.opcode == 0 }
                assertTrue("恢复时必须先发 VideoConfig 再放行新 IDR", configIndex >= 0 && resumedFrameIndex > configIndex)
                assertTrue(
                    "恢复后 VideoConfig 计数必须增长（P 帧恢复不应通过）",
                    rtspReceiver.receivedScreenPackets.count { it.opcode == 1 } > configsBeforePause,
                )
                assertTrue(
                    "恢复后可见视频帧计数必须增长",
                    rtspReceiver.receivedScreenPackets.count { it.opcode == 0 } > opcode0BeforePause,
                )
                assertTrue(
                    "config 与首个恢复视频帧之间不得夹入其它 opcode=0",
                    resumedMedia.subList(configIndex + 1, resumedFrameIndex).none { it.opcode == 0 },
                )
                val allOpcode0 = rtspReceiver.receivedScreenPackets.filter { it.opcode == 0 }
                assertTrue("恢复首帧必须已到达虚拟接收端", allOpcode0.size > opcode0BeforePause)
                val resumedPlaintext =
                    decryptOpcode0Frames(rtspReceiver.receivedScreenPackets, screen.cipher)[opcode0BeforePause]
                assertTrue(
                    "恢复后首个 opcode=0 必须是含 IDR（NAL type 5）的访问单元",
                    5 in nalTypes(resumedPlaintext),
                )

                val audioPacketsBefore = rtspReceiver.receivedAudioPackets.size
                pushPipelineAudio(round1, pcmFrames = 3)
                assertTrue("虚拟接收端必须收到 RTP 音频", rtspReceiver.awaitAudioPackets(minCount = audioPacketsBefore + 2, timeoutMs = 15_000L))
                val round1AudioPackets = rtspReceiver.receivedAudioPackets.drop(audioPacketsBefore)
                assertTrue("RTP 音频包结构必须与生产 AudioSender 一致", round1AudioPackets.all { it.size == 12 + AudioSender.PACKET_BYTES + 16 + 8 })
                assertTrue(
                    "PCM 必须经过 CarLifeAudioBridge/混音后以非静音负载发出",
                    round1AudioPackets.any { packet -> decryptAudioPacket(packet, audioKey1).any { it != 0.toByte() } },
                )

                // Retire round 1 through the real RoundRetirement; sender/audio/bridge/source
                // must all be torn down before the reconnect.
                retirePipelineRound(streamPipeline, round1Sender, round1Audio, round1Bridge)
                assertFalse("RoundRetirement 必须停止 round1 sender", round1Sender.isRunning)
                assertTrue("RoundRetirement 必须停止 round1 AudioSender", awaitCondition(10_000L) { !round1Audio.isRunning })
                assertTrue("RoundRetirement 必须让 round1 bridge worker 退出", awaitCondition(10_000L) { !round1Bridge.isWorkerAlive })
                assertNull(streamPipeline.currentOutput())
                assertNull(streamPipeline.currentFormalSession())
                assertNull(controls.currentSource())

                // Round 2: new sender and new AudioSender/bridge (fresh audio init/retire).
                val round2 = streamPipeline.newFormalSession(Application())
                assertTrue("重连必须能重新 claim 租约", streamPipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, round2))
                val round2Sender = streamPipeline.newScreenSender(plan, screen).also { sender2 = it }
                streamPipeline.sender = round2Sender
                streamPipeline.publishOutput("e2e-pipeline-round-2", round2Sender)
                assertTrue(round2Sender.openDataPort())
                assertTrue(round2Sender.start {})
                val audioKey2 = ByteArray(32) { (it + 33).toByte() }
                val round2Audio = startPipelineAudio(rtspReceiver.audioDataPort, audioKey2).also { audio2 = it }
                val round2Bridge = startPipelineBridge(round2Audio).also { bridge2 = it }
                ports.bridge = round2Bridge
                val round2Source = controls.currentSource()
                assertNotNull(round2Source)
                assertNotSame("重连后控制面必须切到新 source", round1Source, round2Source)
                assertSame(round2Sender, streamPipeline.outputSender())

                val round2PacketsBefore = rtspReceiver.receivedScreenPackets.size
                pushPipelineVideo(round2, firstTimestamp = 1)
                assertTrue(
                    "重连后必须重新出画",
                    rtspReceiver.awaitScreenPackets(minCount = round2PacketsBefore + 1, timeoutMs = 15_000L),
                )
                assertTrue(
                    "重连后必须重发 VideoConfig 并出现新的 opcode=0 视频帧",
                    awaitCondition(15_000L) {
                        val round2Packets = rtspReceiver.receivedScreenPackets.drop(round2PacketsBefore)
                        round2Packets.any { it.opcode == 1 } && round2Packets.any { it.opcode == 0 }
                    },
                )
                val round2Output = streamPipeline.currentOutput()!!
                val joinsBefore = round2Output.gate.joins
                val framesBefore = ports.sourceFrames

                val audio2Before = rtspReceiver.receivedAudioPackets.size
                pushPipelineAudio(round2, pcmFrames = 2)
                assertTrue("新轮音频必须重新 INIT 并进入虚拟接收端", rtspReceiver.awaitAudioPackets(minCount = audio2Before + 1, timeoutMs = 15_000L))
                val round2AudioPackets = rtspReceiver.receivedAudioPackets.drop(audio2Before)
                assertTrue(
                    "新轮 PCM 必须使用新 AudioSender/桥后仍非静音",
                    round2AudioPackets.any { packet -> decryptAudioPacket(packet, audioKey2).any { it != 0.toByte() } },
                )

                val mediaBefore = ports.media.toList()
                val mediaPacketsBeforeStale = mediaPacketCount(rtspReceiver)
                pushPipelineVideo(round1, firstTimestamp = 3)
                failCarLifeSession(round1, "旧轮迟到结束")
                assertEquals("旧轮视频不得进入新轮门控", joinsBefore, round2Output.gate.joins)
                assertEquals("旧轮视频不得占用新轮时间线", framesBefore, ports.sourceFrames)
                assertEquals("旧轮音频不得进入新轮时间线", mediaBefore, ports.media.toList())
                assertEquals("旧轮迟到帧不得再写虚拟接收端", mediaPacketsBeforeStale, mediaPacketCount(rtspReceiver))
                assertTrue("旧轮结束不得停新 sender", round2Sender.isRunning)
                assertSame("新轮租约不得被旧轮结束释放", round2, streamPipeline.currentFormalSession())
                assertSame("新轮输出必须仍指向新 sender", round2Sender, streamPipeline.currentOutput()!!.sender)

                // New round media continues after old video/end callbacks.
                val round2AudioAfterStale = rtspReceiver.receivedAudioPackets.size
                pushPipelineAudio(round2, pcmFrames = 1)
                assertTrue("新轮音频必须继续进入虚拟接收端", rtspReceiver.awaitAudioPackets(minCount = round2AudioAfterStale + 1, timeoutMs = 15_000L))
                val mediaAfterRound2Audio = ports.media.toList()

                // The external pacer intentionally fills silence after the first real frame;
                // stop only this round's AudioSender so the stale-audio negative check is not
                // masked by background silence packets. The bridge stays running to expose any
                // source-binding leak through the timeline assertion.
                round2Audio.stopExternalSource()
                assertTrue("新轮 AudioSender 必须可退役", awaitCondition(10_000L) { !round2Audio.isRunning })
                val audioSettled = awaitSettledAudioCount(rtspReceiver)
                pushPipelineAudio(round1, pcmFrames = 1)
                val staleAudioLeak =
                    awaitCondition(400L) {
                        rtspReceiver.receivedAudioPackets.size > audioSettled
                    }
                assertFalse("旧轮迟到音频不得再写虚拟接收端", staleAudioLeak)
                assertEquals("旧轮迟到音频不得进入新轮时间线", mediaAfterRound2Audio, ports.media.toList())
                assertEquals("旧轮迟到音频不得再写虚拟接收端（计数）", audioSettled, rtspReceiver.receivedAudioPackets.size)

                // Cancel cleanup through RoundRetirement; same pipeline can reclaim/release.
                retirePipelineRound(streamPipeline, round2Sender, round2Audio, round2Bridge)
                assertFalse("RoundRetirement 必须停止 round2 sender", round2Sender.isRunning)
                assertTrue("RoundRetirement 必须停止 round2 AudioSender", awaitCondition(10_000L) { !round2Audio.isRunning })
                assertTrue("RoundRetirement 必须让 round2 bridge worker 退出", awaitCondition(10_000L) { !round2Bridge.isWorkerAlive })
                assertNull(streamPipeline.currentOutput())
                assertNull(streamPipeline.currentFormalSession())
                assertNull(controls.currentSource())
                val round3 = streamPipeline.newFormalSession(Application())
                assertTrue("取消清理后必须能再次 claim", streamPipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, round3))
                assertNotNull("取消清理后控制面必须能解析新 source", streamPipeline.currentFormalSource())
                assertTrue("release 必须释放取消后重新申请的租约", streamPipeline.release(round3))
                assertNull(streamPipeline.currentFormalSession())
                assertNull(streamPipeline.currentFormalSource())
                round3.stop()
            } finally {
                runCatching { bridge1?.stop() }
                runCatching { bridge2?.stop() }
                runCatching { audio1?.stopExternalSource() }
                runCatching { audio2?.stopExternalSource() }
                runCatching { sender1?.stop() }
                runCatching { sender2?.stop() }
                runCatching { pipeline?.stopFormal() }
                client?.close()
                channel.close()
                iap2Receiver.close()
            }
        }
    }

    private class PipelineScreenHooks : ScreenSenderHooks {
        val suspended = CopyOnWriteArrayList<Boolean>()
        val videoFrames = AtomicInteger()
        val configs = CopyOnWriteArrayList<Pair<Int, Int>>()
        val ended = CopyOnWriteArrayList<VideoSender>()

        override fun onScreenOutputSuspended(suspended: Boolean) {
            this.suspended += suspended
        }

        override fun newVideoFrameObserver(): (Int) -> Unit = { videoFrames.incrementAndGet() }

        override fun newVideoConfigObserver(): ((Int, Int) -> Unit)? = { width, height -> configs += width to height }

        override fun onEnded(sender: VideoSender) {
            ended += sender
        }
    }

    private fun startPipelineAudio(
        dataPort: Int,
        key: ByteArray,
    ): AudioSender {
        val sender =
            AudioSender(
                host = "127.0.0.1",
                dataPort = dataPort,
                streamKey = key,
                log = {},
                context = null,
                sampleRate = 48_000,
                codec = AudioCodec.PCM,
                streamType = 100L,
            )
        assertTrue(sender.startExternalSource())
        return sender
    }

    private fun startPipelineBridge(audio: AudioSender): CarLifeAudioBridge {
        val bridge = CarLifeAudioBridge(audio, 48_000, AudioDuckingConfig(), {})
        bridge.start()
        return bridge
    }

    private fun retirePipelineRound(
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

    private fun awaitSettledAudioCount(receiver: VirtualAirPlayRtspReceiver): Int {
        var last = -1
        var stableSince = System.currentTimeMillis()
        val deadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < deadline) {
            val now = receiver.receivedAudioPackets.size
            if (now != last) {
                last = now
                stableSince = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - stableSince >= 100L) {
                return now
            }
            Thread.sleep(10L)
        }
        return receiver.receivedAudioPackets.size
    }

    private fun mediaPacketCount(receiver: VirtualAirPlayRtspReceiver): Int =
        receiver.receivedScreenPackets.count { it.opcode == 0 || it.opcode == 1 }

    private fun decryptOpcode0Frames(
        packets: List<VirtualAirPlayRtspReceiver.ScreenPacket>,
        cipher: StreamFrameCipher,
    ): List<ByteArray> {
        val frames = packets.filter { it.opcode == 0 }
        return when (cipher) {
            is StreamFrameCipher.ChaCha ->
                frames.mapIndexed { index, packet ->
                    AirPlayCrypto.chachaOpen(
                        key = cipher.key,
                        nonce = AirPlayCrypto.nonce64(index.toLong()),
                        ciphertextAndTag = packet.body,
                        aad = packet.header,
                    )
                }
            is StreamFrameCipher.AesCtr -> {
                val stream = AirPlayCrypto.Aes128CtrStream(cipher.key, cipher.iv)
                frames.map { packet -> packet.body.copyOf().also(stream::applyKeystream) }
            }
        }
    }

    private fun nalTypes(lengthPrefixed: ByteArray): List<Int> {
        val types = mutableListOf<Int>()
        var offset = 0
        while (offset + 5 <= lengthPrefixed.size) {
            val length =
                ((lengthPrefixed[offset].toInt() and 0xFF) shl 24) or
                    ((lengthPrefixed[offset + 1].toInt() and 0xFF) shl 16) or
                    ((lengthPrefixed[offset + 2].toInt() and 0xFF) shl 8) or
                    (lengthPrefixed[offset + 3].toInt() and 0xFF)
            offset += 4
            if (length <= 0 || offset + length > lengthPrefixed.size) break
            types += lengthPrefixed[offset].toInt() and 0x1F
            offset += length
        }
        return types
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

    /**
     * 等虚拟接收端在 [quietMs] 内不再收到新的视频/配置包。
     *
     * 「P 帧不得在恢复 IDR 前放行」是负向断言：如果前一步的包还在网络上迟到，固定 400ms
     * 观察窗会把旧包误判成泄漏。先等接收端静止，再快照计数，才能只观察本轮 P 帧。
     */
    private fun awaitMediaQuiescent(
        receiver: VirtualAirPlayRtspReceiver,
        quietMs: Long = 250L,
        timeoutMs: Long = 5_000L,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = mediaPacketCount(receiver)
        var stableSince = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
            val current = mediaPacketCount(receiver)
            if (current != last) {
                last = current
                stableSince = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - stableSince >= quietMs) {
                return true
            }
        }
        return false
    }

    private fun pipelineVideoFrame(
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

    private fun pushPipelineInterFrame(
        session: CarLifeSession,
        firstTimestamp: Int,
    ) {
        session.handleVideo(pipelineVideoFrame(firstTimestamp, StreamPipelineTestSupport.annexB(StreamPipelineTestSupport.slice)))
        session.handleVideo(pipelineVideoFrame(firstTimestamp + 1, StreamPipelineTestSupport.annexB(StreamPipelineTestSupport.slice)))
    }

    private fun pushPipelineVideo(
        session: CarLifeSession,
        firstTimestamp: Int,
    ) {
        session.handleVideo(
            CarLifeFrame(
                channel = CarLifeChannel.VIDEO.port,
                kind = CarLifeProtocol.VIDEO_FRAME,
                timestamp = firstTimestamp,
                reserved = 0,
                payload =
                    StreamPipelineTestSupport.annexB(
                        StreamPipelineTestSupport.sps720,
                        StreamPipelineTestSupport.pps,
                        StreamPipelineTestSupport.idr,
                    ),
            ),
        )
        // Advancing the timestamp flushes the last NAL, matching the real video socket.
        session.handleVideo(
            CarLifeFrame(
                channel = CarLifeChannel.VIDEO.port,
                kind = CarLifeProtocol.VIDEO_FRAME,
                timestamp = firstTimestamp + 1,
                reserved = 0,
                payload = StreamPipelineTestSupport.annexB(StreamPipelineTestSupport.slice),
            ),
        )
    }

    private fun pushPipelineAudio(
        session: CarLifeSession,
        pcmFrames: Int,
    ) {
        session.handleAudio(
            CarLifeFrame(
                channel = CarLifeChannel.MEDIA.port,
                kind = CarLifeProtocol.MEDIA_INIT,
                timestamp = 0,
                reserved = 0,
                payload = CarLifeProtocol.pbInt(1, 48_000) + CarLifeProtocol.pbInt(2, 2) + CarLifeProtocol.pbInt(3, 16),
            ),
        )
        repeat(pcmFrames) {
            session.handleAudio(
                CarLifeFrame(
                    channel = CarLifeChannel.MEDIA.port,
                    kind = CarLifeProtocol.MEDIA_DATA,
                    timestamp = 0,
                    reserved = 0,
                    payload = ByteArray(3_840) { 1 },
                ),
            )
        }
    }

    private fun failCarLifeSession(
        session: CarLifeSession,
        reason: String,
    ) {
        val method = CarLifeSession::class.java.getDeclaredMethod("fail", String::class.java, Exception::class.java)
        method.isAccessible = true
        method.invoke(session, reason, null)
    }

    private fun decryptAudioPacket(
        packet: ByteArray,
        key: ByteArray,
    ): ByteArray {
        val nonce = ByteArray(12).also { packet.copyInto(it, destinationOffset = 4, startIndex = packet.size - 8) }
        val aad = packet.copyOfRange(4, 12)
        return AirPlayCrypto.chachaOpen(
            key = key,
            nonce = nonce,
            ciphertextAndTag = packet.copyOfRange(12, packet.size - 8),
            aad = aad,
        )
    }

    @Test
    fun endToEndWifiCredentialRotationAndMidStreamDropRecovery() {
        val oldFixture = syntheticWifiFixture("old")
        val newFixture = syntheticWifiFixture("new")
        val clock = VirtualClock(0L)
        val injector = FaultInjector(clock)
        val baseConfig =
            VirtualIap2Receiver.Config(
                wifiSsid = "CarWifi-Old",
                wifiPassphrase = oldFixture,
                wifiChannel = 149,
            )

        // Retain the same AirPlayClient across Round 1 mid-stream drop and Round 2 credential rotation
        var retainedClient: AirPlayClient? = null
        try {
            // Round 1: RTSP drops right after RECORD
            VirtualAirPlayRtspReceiver(
                VirtualAirPlayRtspReceiver.Config(dropAfterMethod = "RECORD"),
            ).use { rtspRound1 ->
                val iap2Round1 =
                    VirtualIap2Receiver(
                        baseConfig.copy(airPlayIp = "127.0.0.1", airPlayPort = rtspRound1.port),
                    )
                val ch1 = Iap2LinkChannel(iap2Round1.stream, name = "e2e-r1", role = Iap2LinkChannel.Role.INITIATOR)
                try {
                    val ep1 = Iap2SenderSession(ch1, log = {}).run(timeoutMillis = 10_000L)
                    retainedClient = AirPlayClient(ep1, log = {})
                    assertTrue(retainedClient.reconnect())
                    val setup1 = retainedClient.runSetup()!!
                    assertTrue(retainedClient.record())
                    assertNull(
                        "Mid-stream drop after RECORD must fail screen SETUP cleanly",
                        retainedClient.runScreenStream(null, setup1.displayUuid),
                    )
                } finally {
                    ch1.close()
                    iap2Round1.close()
                }
            }

            // Round 2: Rotate Wi-Fi credentials and merge into the existing AirPlayClient instance
            clock.advanceBy(1_000L)
            val rotatedConfig =
                injector.rotateReceiverConfig(
                    baseConfig,
                    FaultRule.CredentialRotation(
                        newSsid = "CarWifi-Rotated",
                        newPassphrase = newFixture,
                        newChannel = 36,
                    ),
                )
            VirtualAirPlayRtspReceiver().use { rtspRound2 ->
                val iap2Round2 =
                    VirtualIap2Receiver(
                        rotatedConfig.copy(airPlayIp = "127.0.0.1", airPlayPort = rtspRound2.port),
                    )
                val ch2 = Iap2LinkChannel(iap2Round2.stream, name = "e2e-r2", role = Iap2LinkChannel.Role.INITIATOR)
                try {
                    val ep2 = Iap2SenderSession(ch2, log = {}).run(timeoutMillis = 10_000L)
                    assertEquals("CarWifi-Rotated", ep2.ssid)
                    assertEquals(newFixture, ep2.passphrase)
                    assertEquals(36, ep2.channel)

                    val client = requireNotNull(retainedClient)
                    val merged = EndpointResolver.preferEndpoint(late = ep2, fallback = client.currentEndpoint)
                    assertTrue("Existing client must absorb rotated endpoint", client.updateEndpoint(merged, "credential_rotation"))
                    assertEquals("CarWifi-Rotated", client.currentEndpoint.ssid)
                    assertEquals(newFixture, client.currentEndpoint.passphrase)
                    assertEquals(36, client.currentEndpoint.channel)
                    assertEquals(rtspRound2.port, client.currentEndpoint.airPlayPort)

                    assertTrue("Retained client must reconnect after endpoint rotation", client.reconnect())
                    val setup2 = client.runSetup()!!
                    assertTrue(client.record())
                    val screen2 = client.runScreenStream(null, setup2.displayUuid)
                    assertNotNull(screen2)
                    assertEquals(rtspRound2.screenDataPort, screen2!!.dataPort)

                    val redacted =
                        iap2Round2.buildRedactedTranscript(
                            scenario = "credential_rotation_recovery",
                            meta = mapOf("ssid" to ep2.ssid, "passphrase" to ep2.passphrase),
                        )
                    val jsonl = redacted.toJsonl()
                    listOf(oldFixture, newFixture, "CarWifi-Old", "CarWifi-Rotated").forEach { secret ->
                        assertFalse("Leaked rotated credential: $secret", jsonl.contains(secret))
                    }
                } finally {
                    ch2.close()
                    iap2Round2.close()
                }
            }
        } finally {
            retainedClient?.close()
        }
    }

    @Test
    fun endToEndVirtualClockDuplicateDropAndDelayFaultInjection() {
        val clock = VirtualClock(0L)
        val injector = FaultInjector(clock)
        val sync =
            Iap2LinkEngine.SynchronizationPayload(
                maxOutgoing = 4,
                maxLength = 65_535,
                retransmissionTimeoutMillis = 4_000,
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = 4,
                maxAcknowledgements = 3,
                sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.SESSION_CONTROL, 0, 2)),
            )
        val replay = BidirectionalIap2Replay(Iap2LinkEngine())
        var droppedOnce = false
        replay.onPhoneFrame = { timed ->
            val f = timed.frame
            when {
                f.isSyn && !f.isAck ->
                    injector.applyToPeerReply(
                        timed.tMs,
                        FaultRule.Delay(delayMs = 5L),
                        PeerAction.SendSyn(peerSequence = 60, sync = sync, withMarker = true),
                    )
                f.isSyn && f.isAck ->
                    listOf(PeerAction.SendAck(ackSequence = f.sequence, delayMs = 2L))
                f.isData && !droppedOnce -> {
                    droppedOnce = true
                    injector.applyToPeerReply(timed.tMs, FaultRule.Drop("dropped-first-tx"), PeerAction.SendAck(f.sequence))
                }
                f.isData ->
                    injector.applyToPeerReply(
                        timed.tMs,
                        FaultRule.Duplicate(copies = 2, spacingMs = 5L),
                        PeerAction.SendAck(ackSequence = f.sequence),
                    )
                else -> emptyList()
            }
        }

        replay.startInitiator()
        replay.advanceTo(50L)
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)

        assertTrue(replay.sendControl(Iap2Csm.encode(Iap2MessageIds.START_IDENTIFICATION)))
        replay.advanceBy(4_200L)

        // Duplicate inbound data frame must only be delivered once by Iap2LinkEngine
        val identPayload = Iap2Csm.encode(Iap2MessageIds.IDENTIFICATION_INFORMATION, Iap2Csm.string(0, "TestCar"))
        val dupActions =
            injector.applyToPeerReply(
                replay.nowMillis,
                FaultRule.Duplicate(copies = 2, spacingMs = 5L),
                PeerAction.SendData(
                    peerSequence = 61,
                    ackSequence =
                        replay.txControlFrames
                            .last()
                            .frame.sequence,
                    sessionId = 10,
                    payload = identPayload,
                ),
            )
        dupActions.forEach { replay.schedulePeerAction(replay.nowMillis, it) }
        replay.advanceBy(50L)

        assertEquals(1, replay.rxControls.size)
        assertEquals(1, replay.retransmittedDataSequences().size)
        assertTrue(injector.appliedFaults.any { it.rule is FaultRule.Drop })
        assertTrue(injector.appliedFaults.any { it.rule is FaultRule.Duplicate })
        assertTrue(injector.appliedFaults.any { it.rule is FaultRule.Delay })

        val transcript = replay.buildTranscript("fault_injection_e2e")
        val jsonl = transcript.toJsonl()
        assertEquals(jsonl, ProtocolTranscript.fromJsonl(jsonl).toJsonl())
    }

    private class RecordingProjectionTimeline : ProjectionTimelinePort {
        val sourceFrames =
            java.util.concurrent.atomic
                .AtomicInteger()
        val notes = CopyOnWriteArrayList<String>()
        val media = CopyOnWriteArrayList<Int>()

        override fun sourceFrame(attempt: String) {
            sourceFrames.incrementAndGet()
        }

        override fun note(
            attempt: String,
            note: String,
        ) {
            notes += note
        }

        override fun media(
            attempt: String,
            video: Boolean,
            bytes: Int,
        ) {
            media += bytes
        }
    }

    private data class RecordedTouch(
        val x: Int,
        val y: Int,
        val down: Boolean,
    )

    private class TestAttemptScope : AttemptScope {
        override val id: String = "e2e-attempt"
        override val observation: ReceiverObservation? = null

        @Volatile
        override var isCurrent: Boolean = true

        @Volatile
        override var isActive: Boolean = true
        override var cancelReason: DiagnosticCode? = null

        override fun claimWifiLoss(): Boolean = isActive

        override fun cancel(reason: DiagnosticCode) {
            cancelReason = reason
            isActive = false
            isCurrent = false
        }

        override fun checkActive() = Unit

        override fun <T : AutoCloseable> own(resource: T): T = resource

        override fun await(
            latch: CountDownLatch,
            timeoutMs: Long,
        ): Boolean = latch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)

        override fun sleep(ms: Long): Boolean = true
    }

    private fun singleAbsoluteTouchReport(
        x: Int,
        y: Int,
        down: Boolean,
    ): ByteArray {
        val out = ByteArray(5)
        out[0] = if (down) 1 else 0
        out[1] = (x and 0xFF).toByte()
        out[2] = ((x ushr 8) and 0xFF).toByte()
        out[3] = (y and 0xFF).toByte()
        out[4] = ((y ushr 8) and 0xFF).toByte()
        return out
    }

    private fun digitizerDescriptor(
        maxX: Int,
        maxY: Int,
    ): ByteArray =
        byteArrayOf(
            0x05,
            0x0D, // Usage Page (Digitizers)
            0x09,
            0x04, // Usage (Touch Screen)
            0xA1.toByte(),
            0x01, // Collection (Application)
            0x05,
            0x0D, // Usage Page (Digitizers)
            0x09,
            0x22, // Usage (Finger)
            0xA1.toByte(),
            0x02, // Collection (Logical)
            0x09,
            0x42, // Usage (Tip Switch)
            0x15,
            0x00, // Logical Min (0)
            0x25,
            0x01, // Logical Max (1)
            0x75,
            0x08, // Report Size (8)
            0x95.toByte(),
            0x01, // Report Count (1)
            0x81.toByte(),
            0x02, // Input (Data,Var,Abs)
            0x05,
            0x01, // Usage Page (Generic Desktop)
            0x09,
            0x30, // Usage (X)
            0x15,
            0x00, // Logical Min (0)
            0x26,
            (maxX and 0xFF).toByte(),
            ((maxX ushr 8) and 0xFF).toByte(), // Logical Max (maxX)
            0x75,
            0x10, // Report Size (16)
            0x95.toByte(),
            0x01, // Report Count (1)
            0x81.toByte(),
            0x02, // Input (Data,Var,Abs)
            0x09,
            0x31, // Usage (Y)
            0x26,
            (maxY and 0xFF).toByte(),
            ((maxY ushr 8) and 0xFF).toByte(), // Logical Max (maxY)
            0x81.toByte(),
            0x02, // Input (Data,Var,Abs)
            0xC0.toByte(),
            0xC0.toByte(),
        )

    @Test
    fun credentialRotationReplaySameSsidNewBindingIdentityMustNotReuseStalePassword() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        try {
            val first =
                runIap2CredentialRound(passphrase = syntheticWifiFixture("round-one"), channel = 36, security = 2, device = "uuid-one")
            val second =
                runIap2CredentialRound(passphrase = syntheticWifiFixture("round-two"), channel = 149, security = 3, device = "uuid-two")
            assertEquals("同名热点必须来自同一轮的同一 SSID", first.ssid, second.ssid)
            assertFalse(first.passphrase == second.passphrase)

            val cache = WifiCredentialCache()
            assertTrue(cache.rememberEndpoint("binding-one", first))
            val firstIdentity = requireNotNull(cache.identity("binding-one", first.ssid))
            assertEquals(first.passphrase, requireNotNull(cache.lookup("binding-one", first.ssid)).passphrase)

            val roundTwoKnownSsid =
                second.copy(
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    wifiCredentialSource = WifiCredentialSource.KNOWN_SSID,
                )
            val sameBindingLookup = cache.lookupEndpointState("binding-one", roundTwoKnownSsid)
            assertNull("同名同绑定但端点 UUID 已变化：不得把旧密码交给仅 SSID 的交接", sameBindingLookup.configuration)
            assertTrue("必须先显式标记 stale", sameBindingLookup.stale)
            assertEquals(
                "stale 缓存不得进入 JOIN_CACHED",
                WifiHandoffAction.ASK_JOIN_KNOWN,
                WifiHandoffPolicy.decide(
                    source = WifiCredentialSource.KNOWN_SSID,
                    targetCurrent = true,
                    liveSsidMatches = false,
                    liveWifiPresent = true,
                    freshInvite = false,
                    cachedCredentials = sameBindingLookup.configuration != null,
                    staleCachedCredentials = sameBindingLookup.stale,
                    bindingMatch = WifiBindingMatch.MATCH,
                ),
            )

            val differentBindingLookup = cache.lookupEndpointState("binding-two", roundTwoKnownSsid)
            assertNull("另一台车机的绑定不得命中该缓存", differentBindingLookup.configuration)
            assertFalse(differentBindingLookup.stale)
            assertEquals(
                "不同 binding 不得静默绑定同名网络",
                WifiHandoffAction.ASK_JOIN_KNOWN,
                WifiHandoffPolicy.decide(
                    source = WifiCredentialSource.KNOWN_SSID,
                    targetCurrent = true,
                    liveSsidMatches = true,
                    liveWifiPresent = true,
                    freshInvite = false,
                    cachedCredentials = differentBindingLookup.configuration != null,
                    staleCachedCredentials = differentBindingLookup.stale,
                    bindingMatch = WifiBindingMatch.DIFFERENT,
                ),
            )

            // 第二轮真实端点使用不同 binding：旧 binding 的缓存条目必须被替换/不可见，不能跨车复用。
            assertTrue(cache.rememberEndpoint("binding-two", second))
            val secondIdentity = requireNotNull(cache.identity("binding-two", second.ssid))
            assertFalse("同名换凭据必须重新识别网络身份", firstIdentity.sameNetworkAs(secondIdentity))
            assertTrue(WifiIdentityChange.CREDENTIAL in secondIdentity.changesFrom(firstIdentity))
            assertTrue(WifiIdentityChange.ENDPOINT in secondIdentity.changesFrom(firstIdentity))
            assertNull(cache.lookup("binding-one", first.ssid))
            val cached = requireNotNull(cache.lookup("binding-two", second.ssid))
            assertEquals(second.passphrase, cached.passphrase)
            assertEquals(second.channel, cached.channel)
            assertEquals(second.securityType, cached.securityType)
            assertEquals(second.accessoryWifiOrNull(), cache.lookupEndpoint("binding-two", second))
            assertFalse(firstIdentity.toString().contains(first.passphrase))
        } finally {
            CompatibilityPrefs.credentialIdentityRuntime = false
        }
    }

    private fun runIap2CredentialRound(
        passphrase: String,
        channel: Int,
        security: Int,
        device: String,
    ): Iap2SenderSession.CarPlayEndpoint =
        VirtualIap2Receiver(
            VirtualIap2Receiver.Config(
                wifiSsid = "RotatingCar-5G",
                wifiPassphrase = passphrase,
                wifiChannel = channel,
                wifiSecurity = security,
                deviceIdentifier = device,
                airPlayIp = "127.0.0.1",
            ),
        ).use { receiver ->
            val iap2Channel = Iap2LinkChannel(receiver.stream, name = "c23-iap2", role = Iap2LinkChannel.Role.INITIATOR)
            Iap2SenderSession(iap2Channel, log = {}, bluetoothMac = "5C:40:71:A4:0A:90").run(timeoutMillis = 10_000L)
        }
}
