package com.mcarplay.app.replay

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayCrypto
import com.mcarplay.app.airplay.ModeArbiter
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.audio.AudioDuckingConfig
import com.mcarplay.app.audio.AudioSender
import com.mcarplay.app.audio.CarLifeAudioBridge
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.media.ProjectionOutput
import com.mcarplay.app.net.EndpointResolver
import com.mcarplay.app.session.AttemptScope
import com.mcarplay.app.session.EventCommandRouter
import com.mcarplay.app.session.ProjectionMediaOutput
import com.mcarplay.app.session.ProjectionTimelinePort
import com.mcarplay.app.session.asProjectionVideoSink
import com.mcarplay.app.transport.Iap2LinkChannel
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
                    rtspReceiver.awaitScreenPackets(minCount = 4, timeoutMs = 4_000L),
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
                    rtspReceiver.awaitAudioPackets(minCount = 2, timeoutMs = 4_000L),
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
                    rtspReceiver.awaitScreenPackets(minCount = round1Packets + 3, timeoutMs = 4_000L),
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

    @Test
    fun endToEndWifiCredentialRotationAndMidStreamDropRecovery() {
        val clock = VirtualClock(0L)
        val injector = FaultInjector(clock)
        val baseConfig =
            VirtualIap2Receiver.Config(
                wifiSsid = "CarWifi-Old",
                wifiPassphrase = "OldPassword123",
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
                        newPassphrase = "RotatedSecret456",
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
                    assertEquals("RotatedSecret456", ep2.passphrase)
                    assertEquals(36, ep2.channel)

                    val client = requireNotNull(retainedClient)
                    val merged = EndpointResolver.preferEndpoint(late = ep2, fallback = client.currentEndpoint)
                    assertTrue("Existing client must absorb rotated endpoint", client.updateEndpoint(merged, "credential_rotation"))
                    assertEquals("CarWifi-Rotated", client.currentEndpoint.ssid)
                    assertEquals("RotatedSecret456", client.currentEndpoint.passphrase)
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
                    listOf("OldPassword123", "RotatedSecret456", "CarWifi-Old", "CarWifi-Rotated").forEach { secret ->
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
}
