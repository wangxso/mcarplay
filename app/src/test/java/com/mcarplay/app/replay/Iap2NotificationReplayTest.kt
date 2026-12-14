package com.mcarplay.app.replay

import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2Notifications
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** L1. Drive the production notification policy over a negotiated link with a virtual clock. */
class Iap2NotificationReplayTest {
    @Test
    fun onlyEnqueuedAvailabilityTransitionsReachTheWire() {
        val replay = stopAndWaitLink()
        val notifications = Iap2Notifications(idempotent = true)

        fun announce(available: Boolean): Boolean =
            notifications.sendWirelessAvailability(available) { body ->
                replay.sendControl(Iap2Csm.encode(0x4E0D, body))
            }
        assertFalse(notifications.sendWirelessAvailability(true) { false })
        assertTrue(announce(true))
        assertFalse(announce(true))
        assertFalse(notifications.sendWirelessAvailability(false) { false })
        assertTrue(announce(false))
        assertFalse(announce(false))
        assertTrue(announce(true))
        replay.advanceBy(10)

        val available = "4040000b4e0d0005000001"
        val unavailable = "4040000b4e0d0005000000"
        assertEquals(listOf(available, unavailable, available), replay.txControlFrames.map { it.frame.payload!!.toHexString() })
        assertTrue(replay.txControlFrames.all { it.frame.sessionId == 1 })
    }

    /**
     * 通知策略的重试额度与链路层停等槽位配合。会话层已按 issue #281 回退在 0x5702
     * 之前抢发 0x4E0E；此用例只锁定通知层“整轮一次补发”和链路原语的宽限释放。
     */
    @Test
    fun duplicateIdentifierTriggersShareOneRetryAndEachHeldCopyReleasesItsSlotAfter500ms() {
        val replay = stopAndWaitLink()
        val notifications = Iap2Notifications(idempotent = true)
        val identifier = Iap2Csm.encode(0x4E0E, Iap2Csm.string(0, "02:11:22:33:44:55"))

        fun announce(retry: Boolean): Boolean =
            notifications.sendTransportIdentifier(declared = true, retry = retry) {
                assertTrue(replay.sendControl(identifier, awaitAck = false, holdStopAndWaitSlot = true))
            }

        assertFalse(announce(retry = true))
        assertTrue(announce(retry = false))
        assertFalse(announce(retry = false))
        assertTrue(replay.sendControl(Iap2Csm.encode(0x5702)))
        replay.advanceBy(3_000)
        assertTrue(announce(retry = true))
        assertFalse(announce(retry = true))
        assertFalse(announce(retry = false))
        assertTrue(replay.sendControl(Iap2Csm.encode(0x5702)))
        replay.advanceBy(10_000)

        val frames = replay.txControlFrames.map { it.frame.decodeCsm().single() }
        assertEquals(listOf(0x4E0E, 0x5702, 0x4E0E, 0x5702), frames.map { it.messageId })
        assertEquals(listOf(10L, 510L, 3_010L, 3_510L), replay.txControlFrames.map { it.tMs })
        assertTrue(replay.retransmittedDataSequences().isEmpty())
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)
    }

    private fun stopAndWaitLink(): BidirectionalIap2Replay {
        val replay = BidirectionalIap2Replay()
        replay.startBluetoothResponder()
        replay.onPhoneFrame = { timed ->
            val isIdentifier = timed.frame.decodeCsm().any { it.messageId == 0x4E0E }
            if (timed.frame.isSyn || (timed.frame.isData && !isIdentifier)) {
                listOf(PeerAction.SendAck(ackSequence = timed.frame.sequence, peerSequence = 30, delayMs = 1))
            } else {
                emptyList()
            }
        }
        val sync =
            Iap2LinkEngine.SynchronizationPayload(
                maxOutgoing = 1,
                maxLength = 1024,
                retransmissionTimeoutMillis = 1000,
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = 0,
                maxAcknowledgements = 1,
                sessions = listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 2)),
            )
        replay.schedulePeerAction(0, PeerAction.SendSyn(30, sync, withMarker = true))
        replay.advanceTo(10)
        assertEquals(Iap2LinkEngine.State.NORMAL, replay.engine.state)
        return replay
    }
}
