package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BluetoothListenerLifecycleTest {
    @Test
    fun stalePreemptionDoesNotInvalidateOrStopTheCurrentListener() {
        val lifecycle = BluetoothListenerLifecycle()
        var stops = 0

        assertNull(
            lifecycle.preemptIfCurrent(
                token = 1L,
                isCurrent = { it == 2L },
            ) {
                stops++
            },
        )
        assertEquals(0, stops)
        assertEquals(
            "started",
            lifecycle.start {
                "started"
            },
        )
    }

    @Test
    fun staleRecoveryCleanupCannotReleaseANewerAttempt() {
        val lifecycle = BluetoothListenerLifecycle()
        val oldGeneration = lifecycle.currentGeneration()
        var oldCleanupRan = false

        lifecycle.stop {}
        assertEquals(
            "started",
            lifecycle.start {
                "started"
            },
        )

        assertNull(
            lifecycle.withCurrentGeneration(oldGeneration) {
                oldCleanupRan = true
            },
        )
        assertFalse(oldCleanupRan)
    }

    @Test
    fun queuedStartCannotRunAfterPreemptionAdvancedTheGeneration() {
        val lifecycle = BluetoothListenerLifecycle()
        val queuedGeneration = lifecycle.currentGeneration()
        var started = false

        lifecycle.preemptIfCurrent(
            token = 1L,
            isCurrent = { true },
        ) {}

        assertNull(
            lifecycle.startAfter(queuedGeneration) {
                started = true
            },
        )
        assertFalse(started)
    }

    @Test
    fun preemptionWaitsForAnInFlightStartAndThenStopsIt() {
        val lifecycle = BluetoothListenerLifecycle()
        val startEntered = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        val preemptionAttempted = CountDownLatch(1)
        val preemptionFinished = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val workers = Executors.newFixedThreadPool(2)
        try {
            workers.execute {
                lifecycle.start {
                    startEntered.countDown()
                    assertTrue(releaseStart.await(2, TimeUnit.SECONDS))
                    events.add("start")
                }
            }
            assertTrue(startEntered.await(2, TimeUnit.SECONDS))

            workers.execute {
                preemptionAttempted.countDown()
                lifecycle.preemptIfCurrent(
                    token = 1L,
                    isCurrent = { it == 1L },
                ) {
                    events.add("stop")
                    preemptionFinished.countDown()
                }
            }
            assertTrue(preemptionAttempted.await(2, TimeUnit.SECONDS))
            assertFalse(preemptionFinished.await(100, TimeUnit.MILLISECONDS))

            releaseStart.countDown()
            assertTrue(preemptionFinished.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("start", "stop"), events)
        } finally {
            releaseStart.countDown()
            workers.shutdownNow()
        }
    }
}
