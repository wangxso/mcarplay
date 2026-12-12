package com.mcarplay.app.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GracefulTeardownCoordinatorTest {
    @Test
    fun defaultBudgetCoversTheThreeNetworkStepsAndTwoPauses() {
        val minimum =
            3L * GracefulTeardownCoordinator.DEFAULT_REQUEST_TIMEOUT_MS +
                2L * GracefulTeardownCoordinator.DEFAULT_STEP_PAUSE_MS

        assertTrue(GracefulTeardownCoordinator.DEFAULT_TIMEOUT_MS >= minimum)
    }

    private class FakeTarget(
        override var isSessionActive: Boolean = true,
        private val stopDelayMs: Long = 0L,
        private val stopResult: () -> Boolean = { true },
    ) : GracefulTeardownTarget {
        override val identity: Any get() = this

        val quiesceCalls = AtomicInteger(0)
        val stopCalls = AtomicInteger(0)
        val closeCalls = AtomicInteger(0)
        val markerClears = AtomicInteger(0)
        val marker =
            ActiveSessionMarkerStore(
                object : MarkerBacking {
                    private var value: String? = null

                    override fun read(): String? = value

                    override fun writeSync(value: String?) {
                        this.value = value
                    }
                },
            ).apply { markActive(null, "192.0.2.1", 7000, null) }
        val stopStarted = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)

        override fun quiesceOutput() {
            quiesceCalls.incrementAndGet()
        }

        override fun stopOrderly(
            stepPauseMs: Long,
            requestTimeoutMs: Int,
        ): Boolean {
            stopCalls.incrementAndGet()
            stopStarted.countDown()
            if (stopDelayMs > 0L) {
                releaseStop.await(stopDelayMs, TimeUnit.MILLISECONDS)
            }
            return stopResult()
        }

        override fun clearMarker() {
            marker.clear()
            markerClears.incrementAndGet()
        }

        override fun closeQuietly() {
            closeCalls.incrementAndGet()
            isSessionActive = false
            releaseStop.countDown()
        }
    }

    @Test
    fun runsOrderlyStopOnceAndIsIdempotentAcrossSequentialAndConcurrentCalls() {
        var disconnecting = false
        val target = FakeTarget(stopDelayMs = 150L)
        val beforeStop = AtomicInteger(0)
        val coordinator =
            GracefulTeardownCoordinator(
                isDisconnecting = { disconnecting },
                currentTarget = { target },
                onBeforeStop = { beforeStop.incrementAndGet() },
            )

        val secondThreadDone = CountDownLatch(1)
        var secondResult = true
        val t2 =
            Thread {
                assertTrue(target.stopStarted.await(1, TimeUnit.SECONDS))
                secondResult = coordinator.teardown(timeoutMs = 1_000L)
                secondThreadDone.countDown()
            }
        t2.start()

        assertTrue(coordinator.teardown(timeoutMs = 1_000L))
        assertTrue(secondThreadDone.await(1, TimeUnit.SECONDS))
        assertFalse(secondResult)

        // Third sequential call after completion must also be a no-op.
        assertFalse(coordinator.teardown(timeoutMs = 500L))

        assertEquals(1, beforeStop.get())
        assertEquals(1, target.quiesceCalls.get())
        assertEquals(1, target.stopCalls.get())
        assertEquals(1, target.markerClears.get())
        assertNull(target.marker.consumeIfDirty())
        assertEquals(1, target.closeCalls.get())
    }

    @Test
    fun returnsWithinBoundedTimeoutAndClosesHungTarget() {
        val target = FakeTarget(stopDelayMs = 5_000L)
        val coordinator =
            GracefulTeardownCoordinator(
                isDisconnecting = { false },
                currentTarget = { target },
            )

        val startedNs = System.nanoTime()
        val completed = coordinator.teardown(timeoutMs = 120L)
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L

        assertFalse(completed)
        assertTrue("Expected bounded timeout <= 450ms, got ${elapsedMs}ms", elapsedMs < 450L)
        assertTrue("Hung target must be closed on timeout", target.closeCalls.get() >= 1)
        assertNotNull(target.marker.consumeIfDirty())
    }

    @Test
    fun unconfirmedOrFailedTeardownKeepsRecoveryMarkerAndClosesTarget() {
        val outcomes = listOf({ false }, { throw java.io.IOException("TEARDOWN failed") })
        for (outcome in outcomes) {
            val target = FakeTarget(stopResult = outcome)
            val coordinator = GracefulTeardownCoordinator(isDisconnecting = { false }, currentTarget = { target })

            assertFalse(coordinator.teardown())
            assertNotNull(target.marker.consumeIfDirty())
            assertEquals(0, target.markerClears.get())
            assertEquals(1, target.closeCalls.get())
        }
    }

    @Test
    fun skipsWhenAlreadyDisconnectingOrNoActiveSession() {
        val target = FakeTarget(isSessionActive = true)
        var disconnecting = true
        val coordinator =
            GracefulTeardownCoordinator(
                isDisconnecting = { disconnecting },
                currentTarget = { target },
            )

        assertFalse(coordinator.teardown())
        assertEquals(0, target.stopCalls.get())

        disconnecting = false
        target.isSessionActive = false
        assertFalse(coordinator.teardown())
        assertEquals(0, target.stopCalls.get())
    }

    @Test
    fun tearsDownNewSessionTargetLaterInSameProcess() {
        var current: FakeTarget? = FakeTarget()
        val coordinator =
            GracefulTeardownCoordinator(
                isDisconnecting = { false },
                currentTarget = { current },
            )

        val first = current!!
        assertTrue(coordinator.teardown())
        assertEquals(1, first.stopCalls.get())

        val second = FakeTarget()
        current = second
        assertTrue(coordinator.teardown())
        assertEquals(1, second.stopCalls.get())
    }
}
