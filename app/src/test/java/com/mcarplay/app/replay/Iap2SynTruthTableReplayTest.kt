package com.mcarplay.app.replay

import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.asString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L1 bidirectional protocol replay suite for the C1-1 iAP2 SYN parameter truth table
 * on unmodified `origin/dev` ([Iap2LinkEngine]).
 *
 * Hand-off boundary findings recorded during the C1-1 audit (for future C1-1 / C1-2 behavior PRs;
 * this suite locks current baseline behavior without modifying production code):
 * - D1/D3: `ownSyncOf()` bumps `peer.maxOutgoing == 0` to `0x7F`; initiator receiving `SYN|ACK` keeps local `maxOutgoing`.
 * - D2: `handleData()` window lacks `.coerceAtMost(0x7F)` when `peer.maxOutgoing >= 118`.
 * - D4/D5: `drainSendWindow()` does not re-check `peer.maxLength` for messages queued during `NEGOTIATING`.
 * - D6: `drainSendWindow()` overwrites `retransmitDeadline = packet.deadlineMillis` rather than taking the min deadline.
 * - D8/D9/D10: `window > 1` with `lastSentAcknowledged == null`, unacked `awaitAck=false`, or regressive ACKs can mis-track window.
 * - D11: `parseAvailable()` calls `receive.discard(1)` after `receive.take(length)` on bad payload checksum.
 */
class Iap2SynTruthTableReplayTest {
    private fun syncPayload(
        maxOutgoing: Int = 4,
        maxLength: Int = 65_535,
        retransmissionTimeoutMillis: Int = 4_000,
        acknowledgementTimeoutMillis: Int = 500,
        maxRetransmissions: Int = 4,
        maxAcknowledgements: Int = 3,
        sessions: List<Iap2LinkEngine.SessionDescriptor> =
            listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.SESSION_CONTROL, 0, 2)),
    ): Iap2LinkEngine.SynchronizationPayload =
        Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = maxOutgoing,
            maxLength = maxLength,
            retransmissionTimeoutMillis = retransmissionTimeoutMillis,
            acknowledgementTimeoutMillis = acknowledgementTimeoutMillis,
            maxRetransmissions = maxRetransmissions,
            maxAcknowledgements = maxAcknowledgements,
            sessions = sessions,
        )

    /**
     * 链路层停等槽位原语：发后不管帧可临时占用停等槽，让后继可靠帧等到 ACK 或
     * 500ms 宽限再发；占用者不重传、到期不杀链。
     *
     * 注：iAP2 会话层已按 issue #281 回退「0x5702 之前抢发 0x4E0E」的时序，这里
     * 只锁定链路层原语，不再代表会话行为。
     */
    @Test
    fun stopAndWaitHoldSlotReleasesQueuedControlAfterAckOr500msGrace() {
        val replay = BidirectionalIap2Replay(Iap2LinkEngine())
        val b06Sync = syncPayload(maxOutgoing = 1, maxLength = 1024, maxRetransmissions = 4)
        replay.startBluetoothResponder()
        replay.onPhoneFrame = { timed ->
            if (timed.frame.isSyn && timed.frame.isAck) {
                listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 5L))
            } else {
                emptyList()
            }
        }
        replay.schedulePeerAction(10L, PeerAction.SendSyn(peerSequence = 30, sync = b06Sync, withMarker = true))
        replay.advanceTo(50L)

        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)
        val synAck = replay.txFrames.single { it.frame.isSyn && it.frame.isAck }
        assertEquals(1, synAck.frame.decodeSync()?.maxOutgoing)
        assertEquals(1024, synAck.frame.decodeSync()?.maxLength)

        assertTrue(
            replay.sendControl(
                Iap2Csm.encode(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER, Iap2Csm.string(0, "02:11:22:33:44:55")),
                awaitAck = false,
                holdStopAndWaitSlot = true,
            ),
        )
        assertTrue(replay.sendControl(Iap2Csm.encode(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)))

        assertEquals("Only 0x4E0E may be sent initially on stop-and-wait", 1, replay.txControlFrames.size)
        assertEquals(
            Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER,
            replay.txControlFrames[0]
                .frame
                .decodeCsm()
                .single()
                .messageId,
        )

        replay.advanceTo(600L)
        assertEquals("500ms grace releases 0x5702 without retransmitting 0x4E0E", 2, replay.txControlFrames.size)
        assertEquals(
            Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION,
            replay.txControlFrames[1]
                .frame
                .decodeCsm()
                .single()
                .messageId,
        )
        assertTrue(replay.retransmittedDataSequences().isEmpty())
        assertFalse(replay.engine.isDead)
    }

    @Test
    fun mib3ConcurrentBurstAdoptsSessionIdOneAndEchoesWideWindow() {
        val replay = BidirectionalIap2Replay(Iap2LinkEngine())
        val mib3Sync =
            syncPayload(
                maxOutgoing = 4,
                maxLength = 65_535,
                sessions =
                    listOf(
                        Iap2LinkEngine.SessionDescriptor(1, 0, 2),
                        Iap2LinkEngine.SessionDescriptor(2, 2, 1),
                    ),
            )
        replay.startBluetoothResponder()
        replay.onPhoneFrame = { timed ->
            when {
                timed.frame.isSyn && timed.frame.isAck ->
                    listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 2L))
                else -> emptyList()
            }
        }
        replay.schedulePeerAction(10L, PeerAction.SendSyn(peerSequence = 161, sync = mib3Sync, withMarker = true))
        replay.advanceTo(30L)

        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)
        val synAck = replay.txFrames.single { it.frame.isSyn && it.frame.isAck }
        assertEquals(Iap2LinkEngine.MAX_OUTGOING_LIMIT, synAck.frame.decodeSync()?.maxOutgoing)

        val burstIds = listOf(0x4E0C, 0x4E0A, 0x4E09, 0x4E0B, 0x4300, 0xEA00, 0xEA00, 0xEA00)
        burstIds.forEach { id -> assertTrue(replay.sendControl(Iap2Csm.encode(id))) }

        val sent = replay.txControlFrames
        assertEquals(8, sent.size)
        assertTrue("Adopted control sessionId must be 1", sent.all { it.frame.sessionId == 1 })

        val lastSeq = sent.last().frame.sequence
        val identPayload = Iap2Csm.encode(Iap2MessageIds.IDENTIFICATION_INFORMATION, Iap2Csm.string(0, "MIB3-HU"))
        replay.schedulePeerAction(
            atMs = 40L,
            action = PeerAction.SendData(peerSequence = 162, ackSequence = lastSeq, sessionId = 1, payload = identPayload),
        )
        replay.advanceTo(10_000L)

        assertEquals(1, replay.rxControls.size)
        assertTrue(replay.retransmittedDataSequences().isEmpty())
        assertFalse(replay.engine.isDead)
    }

    @Test
    fun diplayZeroRetryEchoFirstTunnelReachesNormalWithoutPeerFinalAck() {
        val engine = Iap2LinkEngine().apply { echoFirst = true }
        val replay = BidirectionalIap2Replay(engine, transport = "airplay-tunnel")
        val diplaySync =
            syncPayload(
                maxOutgoing = 4,
                maxLength = 65_535,
                maxRetransmissions = 0,
                maxAcknowledgements = 0,
            )
        replay.enterNegotiating()
        replay.schedulePeerAction(10L, PeerAction.SendSyn(peerSequence = 50, sync = diplaySync, withMarker = true))
        replay.advanceTo(20L)

        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)
        val synAck = replay.txFrames.single { it.frame.isSyn && it.frame.isAck }
        assertEquals(Iap2LinkEngine.MAX_OUTGOING_LIMIT, synAck.frame.decodeSync()?.maxOutgoing)

        assertTrue(replay.sendControl(Iap2Csm.encode(Iap2MessageIds.START_IDENTIFICATION)))
        assertTrue(replay.sendControl(Iap2Csm.encode(Iap2MessageIds.IDENTIFICATION_ACCEPTED)))
        assertTrue(replay.sendControl(Iap2Csm.encode(Iap2MessageIds.MFI_REQUEST_CERTIFICATE)))
        replay.advanceBy(30_000L)

        assertEquals(3, replay.txControlFrames.size)
        assertTrue(replay.retransmittedDataSequences().isEmpty())
        assertFalse(replay.engine.isDead)
    }

    @Test
    fun bmwCrossedNewSeqSynRetryBeforeAndAfterData() {
        val engine = Iap2LinkEngine().apply { rebuildOnNewSyn = true }
        val replay = BidirectionalIap2Replay(engine)
        val bmwSync = syncPayload(maxOutgoing = 4, maxLength = 65_535)
        replay.onPhoneFrame = { timed ->
            when {
                timed.frame.isSyn && !timed.frame.isAck ->
                    listOf(PeerAction.SendSyn(peerSequence = 161, sync = bmwSync, delayMs = 5L))
                timed.frame.isSyn && timed.frame.isAck ->
                    listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 5L))
                else -> emptyList()
            }
        }
        replay.startInitiator()
        replay.advanceTo(30L)
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)

        // Crossed SYN retry with new peer seq before any data: re-echoes without teardown
        replay.onPhoneFrame = { emptyList() }
        replay.schedulePeerAction(40L, PeerAction.SendSyn(peerSequence = 191, sync = bmwSync))
        replay.advanceTo(50L)

        assertFalse(replay.engine.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)
        val secondEcho = replay.txFrames.last { it.frame.isSyn && it.frame.isAck }
        assertEquals(191, secondEcho.frame.ack)

        // Send control data + ACK, then new SYN triggers bounded DEAD
        assertTrue(replay.sendControl(Iap2Csm.encode(Iap2MessageIds.START_IDENTIFICATION)))
        val dataSeq =
            replay.txControlFrames
                .single()
                .frame.sequence
        replay.schedulePeerAction(60L, PeerAction.SendAck(ackSequence = dataSeq))
        replay.schedulePeerAction(70L, PeerAction.SendSyn(peerSequence = 40, sync = bmwSync))
        replay.advanceTo(100L)

        assertTrue(replay.deadSeen)
        assertTrue(replay.deadReason?.contains("restarted iAP2 negotiation") == true)
    }

    @Test
    fun modulo256SequenceWraparoundOutboundAndInbound() {
        val replay = BidirectionalIap2Replay(Iap2LinkEngine())
        val sync = syncPayload(maxOutgoing = 4, maxLength = 65_535)
        replay.startBluetoothResponder()
        replay.onPhoneFrame = { timed ->
            when {
                timed.frame.isSyn && timed.frame.isAck ->
                    listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 1L))
                else -> emptyList()
            }
        }
        // Peer starts at seq=253 so next inbound frames wrap 254 -> 255 -> 0 -> 1
        replay.schedulePeerAction(10L, PeerAction.SendSyn(peerSequence = 253, sync = sync, withMarker = true))
        replay.advanceTo(20L)
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)

        // Advance outbound sequence from 100 to 253 (153 ACKed control packets)
        replay.onPhoneFrame = { timed ->
            if (timed.frame.isData) listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 1L)) else emptyList()
        }
        repeat(153) {
            assertTrue(replay.sendControl(Iap2Csm.encode(0x5000)))
            replay.advanceBy(2L)
        }
        assertEquals(
            253,
            replay.txControlFrames
                .last()
                .frame.sequence,
        )

        // Disable auto-ACK and send 5 frames across 254 -> 255 -> 0 -> 1 -> 2
        replay.onPhoneFrame = { emptyList() }
        val baseCount = replay.txControlFrames.size
        repeat(5) { idx -> assertTrue(replay.sendControl(Iap2Csm.encode(0x5100 + idx))) }
        val wrapSeqs = replay.txControlFrames.drop(baseCount).map { it.frame.sequence }
        assertEquals(listOf(254, 255, 0, 1, 2), wrapSeqs)

        // Cumulative ACK at 0 must evict 254, 255, 0 and keep 1, 2
        replay.schedulePeerAction(replay.nowMillis + 10L, PeerAction.SendAck(ackSequence = 0))
        replay.advanceBy(4_200L)
        assertEquals(listOf(1, 2), replay.retransmittedDataSequences())

        // Inbound wraparound: 254 -> 255 -> 0 -> 1, plus duplicate 0
        listOf(254, 255, 0, 1, 0).forEachIndexed { idx, seq ->
            replay.schedulePeerAction(
                replay.nowMillis + 10L + idx * 5L,
                PeerAction.SendData(
                    peerSequence = seq,
                    ackSequence = 2,
                    sessionId = Iap2LinkEngine.SESSION_CONTROL,
                    payload = Iap2Csm.encode(0x5200 + idx),
                ),
            )
        }
        replay.advanceBy(100L)
        val deliveredIds =
            replay.rxControls.map {
                Iap2Csm
                    .Parser()
                    .offer(it)
                    .single()
                    .messageId
            }
        assertEquals(listOf(0x5200, 0x5201, 0x5202, 0x5203), deliveredIds)
    }

    @Test
    fun maxLengthBoundaryAcceptsExactLimitAndRejectsOneByteOver() {
        val replay = BidirectionalIap2Replay(Iap2LinkEngine())
        val smallSync = syncPayload(maxOutgoing = 4, maxLength = 64)
        replay.startBluetoothResponder()
        replay.onPhoneFrame = { timed ->
            if (timed.frame.isSyn && timed.frame.isAck) {
                listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 2L))
            } else {
                emptyList()
            }
        }
        replay.schedulePeerAction(10L, PeerAction.SendSyn(peerSequence = 10, sync = smallSync, withMarker = true))
        replay.advanceTo(20L)
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)

        val exactLimit = 64 - Iap2LinkEngine.HEADER_BYTES - 1
        assertEquals(54, exactLimit)
        assertTrue(replay.sendControl(ByteArray(exactLimit) { 0x42 }))
        assertFalse(replay.deadSeen)

        assertFalse(replay.sendControl(ByteArray(exactLimit + 1) { 0x42 }))
        assertTrue(replay.deadSeen)
        assertTrue(replay.deadReason?.contains("exceeds negotiated limit") == true)
    }

    @Test
    fun initiatorVsResponderRoleAsymmetryMatrix() {
        listOf(1, 4, 8).forEach { peerMaxOutgoing ->
            // Responder echoes 1 for 1 else 0x7F
            val respReplay = BidirectionalIap2Replay(Iap2LinkEngine(maxOutgoing = 4))
            respReplay.startBluetoothResponder()
            respReplay.onPhoneFrame = { timed ->
                if (timed.frame.isSyn && timed.frame.isAck) {
                    listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 1L))
                } else {
                    emptyList()
                }
            }
            respReplay.schedulePeerAction(
                10L,
                PeerAction.SendSyn(peerSequence = 15, sync = syncPayload(maxOutgoing = peerMaxOutgoing), withMarker = true),
            )
            respReplay.advanceTo(20L)
            val echoedMax =
                respReplay.txFrames
                    .single { it.frame.isSyn && it.frame.isAck }
                    .frame
                    .decodeSync()
                    ?.maxOutgoing
            assertEquals(if (peerMaxOutgoing == 1) 1 else Iap2LinkEngine.MAX_OUTGOING_LIMIT, echoedMax)

            repeat(6) { idx -> assertTrue(respReplay.sendControl(Iap2Csm.encode(0x5000 + idx))) }
            val expectedRespSent = if (peerMaxOutgoing == 1) 1 else 6
            assertEquals(expectedRespSent, respReplay.txControlFrames.size)

            // Initiator (local maxOutgoing=4) receiving SYN|ACK keeps local window=4 unless peerMaxOutgoing==1
            val initReplay = BidirectionalIap2Replay(Iap2LinkEngine(maxOutgoing = 4))
            initReplay.onPhoneFrame = { timed ->
                if (timed.frame.isSyn && !timed.frame.isAck) {
                    listOf(
                        PeerAction.SendSynAck(
                            peerSequence = 25,
                            ackSequence = timed.frame.sequence,
                            sync = syncPayload(maxOutgoing = peerMaxOutgoing),
                            delayMs = 1L,
                        ),
                    )
                } else {
                    emptyList()
                }
            }
            initReplay.startInitiator()
            initReplay.advanceTo(20L)
            assertEquals(Iap2LinkEngine.State.NORMAL, initReplay.engine.state)

            repeat(6) { idx -> assertTrue(initReplay.sendControl(Iap2Csm.encode(0x5100 + idx))) }
            val expectedInitSent = if (peerMaxOutgoing == 1) 1 else 4
            assertEquals(expectedInitSent, initReplay.txControlFrames.size)
        }
    }

    @Test
    fun endToEndRedactedTranscriptHasNoSecretsAndRemainsReplayable() {
        val rawSsid = "SecretAutoWifi-5G"
        val rawPsk = "SecretPass9876"
        val rawMac = "AA:BB:CC:DD:EE:FF"
        val rawSerial = "SN-SECRET-001"
        val certBytes = ByteArray(16) { (0x50 + it).toByte() }

        val replay = BidirectionalIap2Replay(Iap2LinkEngine())
        val sync = syncPayload(maxOutgoing = 4, maxLength = 65_535)
        replay.startBluetoothResponder()
        replay.onPhoneFrame = { timed ->
            when {
                timed.frame.isSyn && timed.frame.isAck ->
                    listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 2L))
                timed.frame.isData ->
                    listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 2L))
                else -> emptyList()
            }
        }
        replay.schedulePeerAction(10L, PeerAction.SendSyn(peerSequence = 70, sync = sync, withMarker = true))
        replay.advanceTo(20L)
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)

        val ident =
            Iap2Csm.encode(
                Iap2MessageIds.IDENTIFICATION_INFORMATION,
                Iap2Csm.string(0, "MySecretCar") +
                    Iap2Csm.string(1, "TestHU") +
                    Iap2Csm.string(3, rawSerial),
            )
        val cert = Iap2Csm.encode(Iap2MessageIds.MFI_CERTIFICATE, Iap2Csm.param(0, certBytes))
        val wifi =
            Iap2Csm.encode(
                Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION,
                Iap2Csm.string(1, rawSsid) +
                    Iap2Csm.string(2, rawPsk) +
                    Iap2Csm.u8(3, 2) +
                    Iap2Csm.u8(4, 149),
            )
        replay.schedulePeerAction(30L, PeerAction.SendData(71, 100, Iap2LinkEngine.SESSION_CONTROL, ident))
        replay.schedulePeerAction(40L, PeerAction.SendData(72, 100, Iap2LinkEngine.SESSION_CONTROL, cert))
        replay.schedulePeerAction(50L, PeerAction.SendData(73, 100, Iap2LinkEngine.SESSION_CONTROL, wifi))
        replay.advanceTo(60L)
        assertTrue(
            replay.sendControl(
                Iap2Csm.encode(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER, Iap2Csm.string(0, rawMac)),
                awaitAck = false,
            ),
        )
        replay.advanceTo(80L)

        val redacted =
            replay.buildRedactedTranscript(
                scenario = "e2e_syn_and_credentials",
                meta = mapOf("ssid" to rawSsid, "passphrase" to rawPsk, "mac" to rawMac),
                knownNames = listOf("MySecretCar"),
            )
        val jsonl = redacted.toJsonl()
        listOf(rawSsid, rawPsk, rawMac, rawSerial, "MySecretCar", certBytes.toHexString()).forEach { secret ->
            assertFalse("Leaked secret: $secret", jsonl.contains(secret))
            assertFalse("Leaked secret hex: $secret", jsonl.contains(secret.encodeToByteArray().toHexString()))
        }

        val parsed = ProtocolTranscript.fromJsonl(jsonl)
        val rx5703Hex =
            parsed.entries
                .first {
                    it.dir == ProtocolTranscript.Direction.RX &&
                        it.layer == ProtocolTranscript.Layer.IAP2_LINK &&
                        it.kind == "DATA" &&
                        (it.fields["csmIds"] as? List<*>)?.contains("0x5703") == true
                }.payloadHex
        assertNotNull(rx5703Hex)

        // Feed the redacted 0x5703 FF5A link frame into a fresh engine at seq=72 to prove checksum & replayability
        val fresh = Iap2LinkEngine()
        fresh.startBluetoothResponder()
        fresh.feed(Iap2WireCodec.encodeSyn(72, sync, withMarker = true), 1)
        val synAck = Iap2WireCodec.parseWireStream(fresh.takeOutput()).second.single()
        fresh.feed(Iap2WireCodec.encodeAck(synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, fresh.state)

        fresh.feed(rx5703Hex!!.hexToBytes(), 3)
        val controlEvent = fresh.pollEvent() as? Iap2LinkEngine.Event.Control
        assertNotNull(controlEvent)
        val replayed5703 = Iap2Csm.Parser().offer(controlEvent!!.bytes).single()
        val params = Iap2Csm.parseParams(replayed5703.body).associateBy { it.id }
        assertEquals("CarPlay-SSID-1", params[1]?.asString())
        assertEquals("redacted-psk", params[2]?.asString())
        assertEquals(
            2,
            params[3]
                ?.value
                ?.single()
                ?.toInt()
                ?.and(0xFF),
        )
        assertEquals(
            149,
            params[4]
                ?.value
                ?.single()
                ?.toInt()
                ?.and(0xFF),
        )
    }
}
