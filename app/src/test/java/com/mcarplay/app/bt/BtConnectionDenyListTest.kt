package com.mcarplay.app.bt

import com.mcarplay.app.bt.BtConnectionDenyList.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtConnectionDenyListTest {
    private val peerA = "00:0A:08:11:22:33"
    private val peerB = "00:14:9A:44:55:66"

    @Test
    fun belowThresholdDoesNotBlock() {
        val list = BtConnectionDenyList(countThreshold = 3, intervalMillis = 45_000L, baseTimeoutMillis = 120_000L)
        assertFalse(list.recordFailure(peerA, Direction.OUTBOUND, 1_000L).blocked)
        assertFalse(list.recordFailure(peerA, Direction.OUTBOUND, 10_000L).blocked)
        assertNull(list.isBlocked(peerA, Direction.OUTBOUND, 10_000L))
    }

    @Test
    fun reachingThresholdWithinIntervalTripsAndBlocks() {
        val list = BtConnectionDenyList(countThreshold = 3, intervalMillis = 45_000L, baseTimeoutMillis = 120_000L)
        list.recordFailure(peerA, Direction.OUTBOUND, 1_000L)
        list.recordFailure(peerA, Direction.OUTBOUND, 20_000L)
        val decision = list.recordFailure(peerA, Direction.OUTBOUND, 30_000L)
        assertTrue(decision.blocked)
        assertTrue(decision.justTripped)
        assertEquals(3, decision.failuresInWindow)
        assertEquals(120_000L, decision.remainingMillis)

        val block = list.isBlocked(peerA.lowercase(), Direction.OUTBOUND, 60_000L)
        assertNotNull(block)
        assertEquals(90_000L, block?.remainingMillis)
        assertNull(list.isBlocked(peerA, Direction.OUTBOUND, 150_000L))
    }

    @Test
    fun failuresOutsideIntervalExpireAndDoNotTrip() {
        val list = BtConnectionDenyList(countThreshold = 3, intervalMillis = 30_000L, baseTimeoutMillis = 120_000L)
        list.recordFailure(peerA, Direction.OUTBOUND, 1_000L)
        list.recordFailure(peerA, Direction.OUTBOUND, 10_000L)
        // 40_000L 已超出 1_000L 的 30s 窗口，但 10_000L 仍在窗口内（共 2 次）
        val third = list.recordFailure(peerA, Direction.OUTBOUND, 40_000L)
        assertFalse(third.blocked)
        assertEquals(2, third.failuresInWindow)
    }

    @Test
    fun directionsAndPeersAreIsolated() {
        val list = BtConnectionDenyList(countThreshold = 2, intervalMillis = 45_000L, baseTimeoutMillis = 120_000L)
        list.recordFailure(peerA, Direction.OUTBOUND, 1_000L)
        assertTrue(list.recordFailure(peerA, Direction.OUTBOUND, 2_000L).blocked)

        assertNull(list.isBlocked(peerA, Direction.INBOUND, 2_000L))
        assertNull(list.isBlocked(peerB, Direction.OUTBOUND, 2_000L))
    }

    @Test
    fun exponentialBackoffCapsAtMaxTimeoutAndHealthyClears() {
        val list =
            BtConnectionDenyList(
                countThreshold = 2,
                intervalMillis = 45_000L,
                baseTimeoutMillis = 10_000L,
                maxTimeoutMillis = 25_000L,
            )
        list.recordFailure(peerA, Direction.INBOUND, 1_000L)
        assertEquals(10_000L, list.recordFailure(peerA, Direction.INBOUND, 2_000L).remainingMillis)

        // 第一次冷却到期后再次连续失败，冷却翻倍至 20s
        list.recordFailure(peerA, Direction.INBOUND, 15_000L)
        assertEquals(20_000L, list.recordFailure(peerA, Direction.INBOUND, 16_000L).remainingMillis)

        // 第三次触发封顶 25s
        list.recordFailure(peerA, Direction.INBOUND, 40_000L)
        assertEquals(25_000L, list.recordFailure(peerA, Direction.INBOUND, 41_000L).remainingMillis)

        list.recordHealthy(peerA)
        assertNull(list.isBlocked(peerA, Direction.INBOUND, 41_000L))
        assertEquals(0, list.activeBlockedCount(41_000L))
    }

    @Test
    fun nullOrBlankAddressNeverTrips() {
        val list = BtConnectionDenyList(countThreshold = 1)
        assertFalse(list.recordFailure(null, Direction.OUTBOUND, 1_000L).blocked)
        assertFalse(list.recordFailure("   ", Direction.INBOUND, 2_000L).blocked)
        assertNull(list.isBlocked("", Direction.OUTBOUND, 2_000L))
    }
}
