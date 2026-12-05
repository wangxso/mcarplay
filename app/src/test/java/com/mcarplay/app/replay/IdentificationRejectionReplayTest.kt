package com.mcarplay.app.replay

import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.IdentificationRejection
import com.mcarplay.app.iap2.readAccessoryIdentification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class IdentificationRejectionReplayTest {
    private val identity = (0..5).map { Iap2Csm.string(it, "field-$it") }.reduce(ByteArray::plus)
    private val rejectedEa = Iap2Csm.encode(0x1D03, "0004000a".hexToBytes())

    /** L1 合成对端只在收到 0x1D00 后排入下一条 FF5A 数据帧，延迟全部用回放虚拟时钟。 */
    private class Replay(
        vararg replies: Pair<Long, ByteArray>,
    ) {
        val wire = BidirectionalIap2Replay()

        init {
            var requestIndex = 0
            var peerSequence = 50
            wire.onPhoneFrame = { timed ->
                val frame = timed.frame
                when {
                    frame.isSyn -> listOf(PeerAction.SendAck(frame.sequence, peerSequence = peerSequence))
                    frame.isData -> {
                        assertEquals(Iap2Csm.Frame(0x1D00, byteArrayOf()), frame.decodeCsm().single())
                        val reply = replies.getOrNull(requestIndex++)
                        if (reply == null) {
                            listOf(PeerAction.SendAck(frame.sequence, peerSequence = peerSequence))
                        } else {
                            listOf(PeerAction.SendData(++peerSequence, frame.sequence, frame.sessionId, reply.second, reply.first))
                        }
                    }
                    else -> emptyList()
                }
            }
            wire.startBluetoothResponder()
            wire.schedulePeerAction(0L, PeerAction.SendSyn(peerSequence, VirtualIap2Receiver.Config().syncPayload, withMarker = true))
            wire.advanceTo(0L)
            assertEquals(Iap2LinkEngine.State.NORMAL, wire.engine.state)
        }

        fun identify(): Pair<Iap2Csm.Frame, IdentificationRejection?> =
            readAccessoryIdentification(
                deadline = 100L,
                request = { until, _ ->
                    assertTrue(wire.sendControl(Iap2Csm.encode(0x1D00)))
                    while (wire.rxControls.isEmpty() && wire.nowMillis < until) wire.advanceBy(1L)
                    if (wire.rxControls.isEmpty()) throw IOException("回放截止")
                    Iap2Csm.Parser().offer(wire.rxControls.removeAt(0)).single()
                },
                log = {},
            )
    }

    @Test
    fun explicitFieldsAndDirectedListsKeepTheActualPeerIdentity() {
        val body = "00060006680000080007ea00ea010004000a".hexToBytes()
        val replay = Replay(80L to Iap2Csm.encode(0x1D03, body), 8L to Iap2Csm.encode(0x1D01, identity))
        val (info, rejected) = replay.identify()
        assertEquals(Iap2Csm.Frame(0x1D01, identity), info)
        assertEquals(IdentificationRejection(true, setOf(0x6800), setOf(0xEA00, 0xEA01)), rejected)
        assertEquals(2, replay.wire.txControlFrames.size)
        assertEquals(88L, replay.wire.nowMillis)
    }

    @Test
    fun unknownRequiredAmbiguousAndTruncatedRejectionsGiveNoPartialDowngrade() {
        val invalid =
            listOf(
                "",
                "00040000",
                "0004ffff",
                "00040006",
                "0005000768",
                "00060007aa02",
                "000600076800",
                "000800066800ff00",
                "0006000a0001",
                "0003000a",
                "0004000a000500",
                "0004000a00",
                "0004000a0004ffff",
                "0004000a0004000a",
            )
        for (hex in invalid) {
            val replay = Replay(1L to Iap2Csm.encode(0x1D03, hex.hexToBytes()))
            assertThrows("0x1D03 body=$hex", IOException::class.java) { replay.identify() }
            assertEquals(hex, 1, replay.wire.txControlFrames.size)
            assertEquals(hex, 1L, replay.wire.nowMillis)
        }
    }

    @Test
    fun evenADifferentSecondRejectionEndsTheRound() {
        val replay = Replay(5L to rejectedEa, 7L to Iap2Csm.encode(0x1D03, "000600066800".hexToBytes()))
        assertThrows(IOException::class.java) { replay.identify() }
        assertEquals(2, replay.wire.txControlFrames.size)
        assertEquals(12L, replay.wire.nowMillis)
    }

    @Test
    fun repeatedEaFieldIsAmbiguousOnlyForARejectionOfThatField() {
        val body =
            identity +
                Iap2Csm.group(10, Iap2Csm.u8(0, 1), Iap2Csm.string(1, "test.one")) +
                Iap2Csm.group(10, Iap2Csm.u8(0, 2), Iap2Csm.string(1, "test.two"))
        val info = Iap2Csm.encode(0x1D01, body)
        val ambiguous = Replay(1L to rejectedEa, 2L to info)
        assertThrows(IOException::class.java) { ambiguous.identify() }
        val rejectedHid = Iap2Csm.encode(0x1D03, "000600066800".hexToBytes())
        val (actual, rejected) = Replay(1L to rejectedHid, 2L to info).identify()
        assertEquals(Iap2Csm.Frame(0x1D01, body), actual)
        assertEquals(IdentificationRejection(false, setOf(0x6800), emptySet()), rejected)
    }

    @Test
    fun retryUsesOnlyTimeRemainingFromFirstRequest() {
        val replay = Replay(97L to rejectedEa, 4L to Iap2Csm.encode(0x1D01, identity))
        assertThrows(IOException::class.java) { replay.identify() }
        assertEquals(100L, replay.wire.nowMillis)
        assertEquals(2, replay.wire.txControlFrames.size)
    }

    @Test
    fun partialIdentityCannotCompleteRecovery() {
        val invalid =
            listOf(
                byteArrayOf(),
                Iap2Csm.string(0, "name"),
                identity + byteArrayOf(0),
                identity + Iap2Csm.string(0, "duplicate"),
                identity + Iap2Csm.u8(6, 0xAA),
                identity + Iap2Csm.param(10, byteArrayOf(0)),
                identity.copyOfRange(0, identity.size - 1) + byteArrayOf(1),
            )
        for (body in invalid) {
            val replay = Replay(1L to rejectedEa, 2L to Iap2Csm.encode(0x1D01, body))
            assertThrows(IOException::class.java) { replay.identify() }
            assertEquals(2, replay.wire.txControlFrames.size)
            assertEquals(3L, replay.wire.nowMillis)
        }
    }
}
