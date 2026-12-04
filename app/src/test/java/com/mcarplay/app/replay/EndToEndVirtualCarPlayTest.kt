package com.mcarplay.app.replay

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayCrypto
import com.mcarplay.app.airplay.ModeArbiter
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.audio.AudioSender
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
import com.mcarplay.app.net.EndpointResolver
import com.mcarplay.app.net.syntheticWifiFixture
import com.mcarplay.app.session.AttemptScope
import com.mcarplay.app.session.EventCommandRouter
import com.mcarplay.app.transport.Iap2LinkChannel
import com.mcarplay.app.video.ExternalVideoFrame
import com.mcarplay.app.video.ExternalVideoSource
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
                val rawSps =
                    SimulatedCarWithMediaSource.ANNEX_B_SPS.copyOfRange(
                        4,
                        SimulatedCarWithMediaSource.ANNEX_B_SPS.size,
                    )
                val rawPps =
                    SimulatedCarWithMediaSource.ANNEX_B_PPS.copyOfRange(
                        4,
                        SimulatedCarWithMediaSource.ANNEX_B_PPS.size,
                    )

                // 1. Production VideoSender (128B headers + avcC config + encrypted frames)
                val senderVideo =
                    VideoSender(
                        host = "127.0.0.1",
                        dataPort = screen.dataPort,
                        frameCipher = screen.cipher,
                        width = setup.displayWidth,
                        height = setup.displayHeight,
                        log = {},
                        externalVideoSource =
                            object : ExternalVideoSource {
                                override fun requestKeyFrame(): Boolean = true
                            },
                        uptimeMs = { System.nanoTime() / 1_000_000L },
                    ).also { videoSender = it }
                assertTrue(senderVideo.start {})
                repeat(3) { idx ->
                    val au = mediaSource.nextVideoAccessUnit()
                    assertTrue(
                        senderVideo.submitExternalFrame(
                            ExternalVideoFrame(
                                data = au,
                                keyFrame = idx == 0,
                                timestampUs = idx * 33_333L,
                                sps = rawSps,
                                pps = rawPps,
                            ),
                        ),
                    )
                }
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
                repeat(3) {
                    senderAudio.submitExternalPcm(mediaSource.nextAudioPcmFrame())
                }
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
                            deliveredTouches += RecordedTouch(x, y, down)
                            touchesLatch.countDown()
                            return true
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

                client.startFeedbackLoop()
                assertNotNull(rtspReceiver.awaitRequest(3_000L) { it.method == "POST" && it.path.endsWith("/feedback") })

                audioSender?.stopExternalSource()
                videoSender?.stop()
                client.beginOrderlyStop()
                assertTrue(client.stopLikeIphone())
            } finally {
                scope.cancel(DiagnosticCode.USER_STOP)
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
