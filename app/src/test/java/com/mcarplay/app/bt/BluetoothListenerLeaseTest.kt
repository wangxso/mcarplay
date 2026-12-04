package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BluetoothListenerLeaseTest {
    @Test
    fun standardBuildPreemptsRemoteDebugBuild() {
        val port = freePort()
        val preempted = CountDownLatch(1)
        val remote =
            BluetoothListenerLease(
                BluetoothListenerLease.Owner.REMOTE_DEBUG,
                port,
                onPreempted = { _, _ -> preempted.countDown() },
            )
        val standard = BluetoothListenerLease(BluetoothListenerLease.Owner.STANDARD, port)
        try {
            assertEquals(BluetoothListenerLease.Result.ACQUIRED, remote.acquire())
            assertTrue(remote.isHeld)

            assertEquals(BluetoothListenerLease.Result.ACQUIRED, standard.acquire())
            assertTrue("remote listener should be preempted", preempted.await(2, TimeUnit.SECONDS))
            assertFalse(remote.isHeld)
            assertTrue(standard.isHeld)
        } finally {
            remote.close()
            standard.close()
        }
    }

    @Test
    fun remoteDebugBuildCannotPreemptStandardBuild() {
        val port = freePort()
        val standard = BluetoothListenerLease(BluetoothListenerLease.Owner.STANDARD, port)
        val remote = BluetoothListenerLease(BluetoothListenerLease.Owner.REMOTE_DEBUG, port)
        try {
            assertEquals(BluetoothListenerLease.Result.ACQUIRED, standard.acquire())
            assertEquals(BluetoothListenerLease.Result.BLOCKED, remote.acquire())
            assertTrue(standard.isHeld)
            assertFalse(remote.isHeld)
        } finally {
            remote.close()
            standard.close()
        }
    }

    @Test
    fun releasingOwnerLetsAnotherBuildAcquire() {
        val port = freePort()
        val first = BluetoothListenerLease(BluetoothListenerLease.Owner.STANDARD, port)
        val second = BluetoothListenerLease(BluetoothListenerLease.Owner.REMOTE_DEBUG, port)
        try {
            assertEquals(BluetoothListenerLease.Result.ACQUIRED, first.acquire())
            first.close()
            assertEquals(BluetoothListenerLease.Result.ACQUIRED, second.acquire())
            assertTrue(second.isHeld)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun reacquiredLeaseInvalidatesThePreviousToken() {
        val port = freePort()
        val lease = BluetoothListenerLease(BluetoothListenerLease.Owner.REMOTE_DEBUG, port)
        try {
            assertEquals(BluetoothListenerLease.Result.ACQUIRED, lease.acquire())
            val firstToken = requireNotNull(lease.currentToken())
            lease.close()

            assertEquals(BluetoothListenerLease.Result.ACQUIRED, lease.acquire())
            val secondToken = requireNotNull(lease.currentToken())
            assertNotEquals(firstToken, secondToken)
            assertFalse(lease.isCurrent(firstToken))
            assertTrue(lease.isCurrent(secondToken))
            assertFalse(lease.releaseIfCurrent(firstToken))
            assertTrue(lease.isCurrent(secondToken))
        } finally {
            lease.close()
        }
    }

    @Test
    fun staleAdapterResumeCannotReleaseTheReplacementLease() {
        val port = freePort()
        val lifecycle = BluetoothListenerLifecycle()
        val lease = BluetoothListenerLease(BluetoothListenerLease.Owner.REMOTE_DEBUG, port)
        try {
            assertEquals(BluetoothListenerLease.Result.ACQUIRED, lease.acquire())
            val oldLeaseToken = requireNotNull(lease.currentToken())
            val oldLifecycleGeneration = lifecycle.currentGeneration()

            lifecycle.stop {}
            lease.close()
            assertEquals(BluetoothListenerLease.Result.ACQUIRED, lease.acquire())
            val replacementToken = requireNotNull(lease.currentToken())

            assertNull(
                lifecycle.withCurrentGeneration(oldLifecycleGeneration) {
                    lease.releaseIfCurrent(oldLeaseToken)
                },
            )
            assertTrue(lease.isCurrent(replacementToken))
        } finally {
            lease.close()
        }
    }

    @Test
    fun staleAdapterResumeReleasesOnlyItsOwnAcquiredLease() {
        val port = freePort()
        val lifecycle = BluetoothListenerLifecycle()
        val lease = BluetoothListenerLease(BluetoothListenerLease.Owner.REMOTE_DEBUG, port)
        try {
            val staleGeneration = lifecycle.currentGeneration()
            lifecycle.stop {}

            assertEquals(BluetoothListenerLease.Result.ACQUIRED, lease.acquire())
            val staleLeaseToken = requireNotNull(lease.currentToken())
            val resumed =
                lifecycle.withCurrentGeneration(staleGeneration) {
                    true
                } ?: false
            if (!resumed) lease.releaseIfCurrent(staleLeaseToken)

            assertFalse(resumed)
            assertFalse(lease.isHeld)
        } finally {
            lease.close()
        }
    }

    @Test
    fun unrelatedLoopbackListenerFailsClosed() {
        val port = freePort()
        val occupant = ServerSocket(port, 2, InetAddress.getByName("127.0.0.1"))
        val lease = BluetoothListenerLease(BluetoothListenerLease.Owner.REMOTE_DEBUG, port)
        try {
            assertEquals(BluetoothListenerLease.Result.BLOCKED, lease.acquire())
            assertFalse(lease.isHeld)
        } finally {
            lease.close()
            occupant.close()
        }
    }

    private fun freePort(): Int =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use {
            it.localPort
        }
}
