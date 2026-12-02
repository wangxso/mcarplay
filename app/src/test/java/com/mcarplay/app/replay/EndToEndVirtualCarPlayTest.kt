package com.mcarplay.app.replay

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.transport.Iap2LinkChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TI-7: Automated end-to-end tests connecting [SimulatedCarWithMediaSource], [VirtualIap2Receiver],
 * [Iap2SenderSession], [AirPlayClient], [VirtualAirPlayRtspReceiver], and [FaultInjector].
 */
class EndToEndVirtualCarPlayTest {
    @Test
    fun endToEndColdStartBringupVideoAudioTouchAndOrderlyTeardown() {
        VirtualAirPlayRtspReceiver().use { rtspReceiver ->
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
                val streamedBytes = mediaSource.streamVideoFramesTo("127.0.0.1", screen.dataPort, count = 5)
                assertTrue(streamedBytes > 0)
                assertTrue(
                    "Virtual receiver must observe streamed H.264 bytes",
                    rtspReceiver.awaitScreenDataBytes(streamedBytes.toLong(), timeoutMs = 3_000L),
                )
                repeat(3) {
                    assertEquals(SimulatedCarWithMediaSource.PCM_20MS_BYTES, mediaSource.nextAudioPcmFrame().size)
                }
                mediaSource.emitTouch(SimulatedCarWithMediaSource.TouchEvent(action = 0, x = 640f, y = 360f, timestampMs = 100L))
                mediaSource.emitTouch(SimulatedCarWithMediaSource.TouchEvent(action = 1, x = 640f, y = 360f, timestampMs = 140L))
                assertEquals(5, mediaSource.videoFramesEmitted)
                assertEquals(3, mediaSource.audioFramesEmitted)
                assertEquals(2, mediaSource.touchEventsRecorded.size)

                client.startFeedbackLoop()
                assertNotNull(rtspReceiver.awaitRequest(3_000L) { it.method == "POST" && it.path.endsWith("/feedback") })

                client.beginOrderlyStop()
                assertTrue(client.stopLikeIphone())
            } finally {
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

        // Round 1: RTSP drops right after RECORD
        VirtualAirPlayRtspReceiver(
            VirtualAirPlayRtspReceiver.Config(dropAfterMethod = "RECORD"),
        ).use { rtspRound1 ->
            val iap2Round1 =
                VirtualIap2Receiver(
                    baseConfig.copy(airPlayIp = "127.0.0.1", airPlayPort = rtspRound1.port),
                )
            val ch1 = Iap2LinkChannel(iap2Round1.stream, name = "e2e-r1", role = Iap2LinkChannel.Role.INITIATOR)
            var client1: AirPlayClient? = null
            try {
                val ep1 = Iap2SenderSession(ch1, log = {}).run(timeoutMillis = 10_000L)
                client1 = AirPlayClient(ep1, log = {})
                assertTrue(client1.reconnect())
                val setup1 = client1.runSetup()!!
                assertTrue(client1.record())
                assertNull("Mid-stream drop after RECORD must fail screen SETUP cleanly", client1.runScreenStream(null, setup1.displayUuid))
            } finally {
                client1?.close()
                ch1.close()
                iap2Round1.close()
            }
        }

        // Round 2: Rotate Wi-Fi credentials via FaultRule.CredentialRotation and recover cleanly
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
            var client2: AirPlayClient? = null
            try {
                val ep2 = Iap2SenderSession(ch2, log = {}).run(timeoutMillis = 10_000L)
                assertEquals("CarWifi-Rotated", ep2.ssid)
                assertEquals("RotatedSecret456", ep2.passphrase)
                assertEquals(36, ep2.channel)

                client2 = AirPlayClient(ep2, log = {})
                assertTrue(client2.reconnect())
                val setup2 = client2.runSetup()!!
                assertTrue(client2.record())
                assertNotNull(client2.runScreenStream(null, setup2.displayUuid))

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
                client2?.close()
                ch2.close()
                iap2Round2.close()
            }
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
}
