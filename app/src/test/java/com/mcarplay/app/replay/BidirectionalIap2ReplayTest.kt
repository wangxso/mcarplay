package com.mcarplay.app.replay

import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2MessageIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BidirectionalIap2ReplayTest {
    private val defaultSync =
        Iap2LinkEngine.SynchronizationPayload(
            maxOutgoing = 4,
            maxLength = 65_535,
            retransmissionTimeoutMillis = 4_000,
            acknowledgementTimeoutMillis = 500,
            maxRetransmissions = 4,
            maxAcknowledgements = 3,
            sessions = listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2)),
        )

    @Test
    fun virtualClockDelayedAckTriggersExactlyOneRetransmitAfter4000ms() {
        val replay = BidirectionalIap2Replay(Iap2LinkEngine())
        replay.onPhoneFrame = { timed ->
            val f = timed.frame
            when {
                f.isSyn && !f.isAck ->
                    listOf(PeerAction.SendSyn(peerSequence = 10, sync = defaultSync, withMarker = true, delayMs = 5))
                f.isSyn && f.isAck ->
                    listOf(PeerAction.SendAck(ackSequence = f.sequence, delayMs = 5))
                f.isData ->
                    listOf(PeerAction.SendAck(ackSequence = f.sequence, delayMs = 4_500))
                else -> emptyList()
            }
        }
        replay.startInitiator()
        replay.advanceTo(100)
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)

        assertTrue(replay.sendControl(Iap2Csm.encode(Iap2MessageIds.START_IDENTIFICATION)))
        replay.advanceBy(5_000)

        val controlTx = replay.txControlFrames
        assertEquals("Initial send at 100ms + 1 retransmit at 4100ms", 2, controlTx.size)
        assertEquals(listOf(100L, 4_100L), controlTx.map { it.tMs })
        assertEquals(controlTx[0].frame.sequence, controlTx[1].frame.sequence)
        assertFalse(replay.engine.isDead)
    }

    @Test
    fun chunkedMarkerAndSplitSynBytesAreReassembledCleanly() {
        val replay = BidirectionalIap2Replay(Iap2LinkEngine())
        replay.startBluetoothResponder()
        val combined = Iap2WireCodec.encodeSyn(sequence = 77, payload = defaultSync, withMarker = true)
        replay.schedulePeerAction(
            atMs = 20L,
            action = PeerAction.SendBytes(combined, chunkSize = 2, chunkIntervalMs = 5L),
        )
        replay.onPhoneFrame = { timed ->
            if (timed.frame.isSyn && timed.frame.isAck) {
                listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, delayMs = 10L))
            } else {
                emptyList()
            }
        }

        replay.advanceTo(200L)
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)
        assertFalse(replay.engine.isDead)
        assertTrue(replay.txFrames.any { it.frame.isSyn && it.frame.isAck })
    }

    @Test
    fun faultInjectionsAreRecordedWithMonotonicTimestampsAndRoundTripJsonl() {
        val replay = BidirectionalIap2Replay(Iap2LinkEngine())
        var dropFirstData = true
        replay.onPhoneFrame = { timed ->
            val f = timed.frame
            when {
                f.isSyn && !f.isAck ->
                    listOf(PeerAction.SendSyn(peerSequence = 20, sync = defaultSync, delayMs = 2L))
                f.isSyn && f.isAck ->
                    listOf(PeerAction.SendAck(ackSequence = f.sequence, delayMs = 2L))
                f.isData && dropFirstData -> {
                    dropFirstData = false
                    listOf(PeerAction.Drop("simulated-rfcomm-drop"))
                }
                f.isData ->
                    listOf(PeerAction.Reset(peerSequence = 21, ackSequence = f.sequence, delayMs = 15L))
                else -> emptyList()
            }
        }
        replay.startInitiator()
        replay.advanceTo(50L)
        assertTrue(replay.sendControl(Iap2Csm.encode(Iap2MessageIds.START_IDENTIFICATION)))
        replay.advanceBy(4_500L)

        assertTrue(replay.deadSeen)
        assertEquals("peer sent reset", replay.deadReason)

        val transcript = replay.buildTranscript(scenario = "drop_then_reset", meta = mapOf("role" to "initiator"))
        val timestamps = transcript.entries.map { it.tMs }
        assertEquals(timestamps.sorted(), timestamps)
        assertTrue(transcript.entries.any { it.kind == "FAULT" && it.fields["fault"] == "DROP" })
        assertTrue(transcript.entries.any { it.kind == "FAULT" && it.fields["fault"] == "DELAY" })
        assertTrue(transcript.entries.any { it.kind == "DEAD" && it.fields["reason"] == "peer sent reset" })

        val jsonl = transcript.toJsonl()
        val roundTripped = ProtocolTranscript.fromJsonl(jsonl)
        assertEquals(jsonl, roundTripped.toJsonl())
        assertEquals(roundTripped, ProtocolTranscript.fromJsonl(roundTripped.toJsonl()))
    }
}
