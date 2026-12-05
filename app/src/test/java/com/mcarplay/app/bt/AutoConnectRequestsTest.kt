package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AutoConnectRequestsTest {
    private val peer = "AA:BB:CC:DD:EE:01"

    @Test
    fun repeatedConnectedBroadcastWithinWindowIsDeduplicated() {
        val tracker = AutoConnectRequestTracker(duplicateWindowMs = 2_000L)

        val first = tracker.onAclConnected(peer, nowMs = 10_000L)
        val duplicate = tracker.onAclConnected(peer.lowercase(), nowMs = 11_999L)

        assertNotNull(first)
        assertNull(duplicate)
        assertEquals(first, tracker.active())
        assertTrue(tracker.isCurrent(first!!.id, peer))
    }

    @Test
    fun disconnectThenReconnectImmediatelyIsAccepted() {
        val tracker = AutoConnectRequestTracker(duplicateWindowMs = 2_000L)
        val first = tracker.onAclConnected(peer, nowMs = 10_000L)

        tracker.onAclDisconnected(peer.lowercase())
        val second = tracker.onAclConnected(peer, nowMs = 10_100L)

        assertNotNull(first)
        assertNotNull(second)
        assertFalse(tracker.isCurrent(first!!.id, peer))
        assertTrue(tracker.isCurrent(second!!.id, peer))
    }

    @Test
    fun duplicateWindowExpiryAcceptsANewRequestIdentity() {
        val tracker = AutoConnectRequestTracker(duplicateWindowMs = 2_000L)
        val first = tracker.onAclConnected(peer, nowMs = 10_000L)
        val second = tracker.onAclConnected(peer, nowMs = 12_000L)

        assertNotNull(first)
        assertNotNull(second)
        assertEquals(first!!.id + 1, second!!.id)
        assertFalse(tracker.isCurrent(first.id, peer))
    }

    @Test
    fun cancelInvalidatesQueuedWorkAndClearsDeduplication() {
        val tracker = AutoConnectRequestTracker(duplicateWindowMs = 2_000L)
        val first = tracker.onAclConnected(peer, nowMs = 10_000L)

        assertEquals(first, tracker.cancelAll())
        assertFalse(tracker.isCurrent(first!!.id, peer))
        assertFalse(tracker.isActiveForPeer(peer))
        assertNull(tracker.active())

        val afterCancel = tracker.onAclConnected(peer, nowMs = 10_100L)
        assertNotNull("取消后同地址应能重新申请，不受旧去重窗口阻挡", afterCancel)
        assertEquals(first.id + 1, afterCancel!!.id)
    }

    @Test
    fun peerScopedCancelDoesNotDropAnotherReceiversRequest() {
        val tracker = AutoConnectRequestTracker(duplicateWindowMs = 2_000L)
        val request = tracker.onAclConnected(peer, nowMs = 10_000L)

        assertNull(tracker.cancelIfCurrent("AA:BB:CC:DD:EE:02"))
        assertTrue(tracker.isCurrent(request!!.id, peer))
        assertEquals(request, tracker.cancelIfCurrent(peer.lowercase()))
        assertFalse(tracker.isActiveForPeer(peer))
    }

    @Test
    fun newestPeerSupersedesOlderRequestAndAcceptsAutoModeWithoutTarget() {
        val tracker = AutoConnectRequestTracker(duplicateWindowMs = 2_000L)
        val first = tracker.onAclConnected(peer, nowMs = 10_000L)
        val other = tracker.onAclConnected("AA:BB:CC:DD:EE:02", nowMs = 10_500L)

        assertNotNull(first)
        assertNotNull(other)
        assertFalse(tracker.isCurrent(first!!.id))
        assertTrue(tracker.isCurrent(other!!.id))
        assertTrue(tracker.isActiveForPeer(null))
        assertTrue(tracker.isActiveForPeer("aa:bb:cc:dd:ee:02"))
        assertFalse(tracker.isActiveForPeer(peer))
    }

    @Test
    fun concurrentDuplicateBroadcastsProduceOneRequest() {
        val tracker = AutoConnectRequestTracker(duplicateWindowMs = 2_000L)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        val requests = java.util.Collections.synchronizedList(mutableListOf<AutoConnectRequest?>())
        try {
            repeat(8) {
                pool.execute {
                    start.await()
                    requests += tracker.onAclConnected(peer, nowMs = 10_000L)
                }
            }
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, requests.count { it != null })
        assertNotNull(tracker.active())
    }
}
