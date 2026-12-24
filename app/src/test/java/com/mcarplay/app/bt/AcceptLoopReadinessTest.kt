package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AcceptLoopReadinessTest {
    @Test
    fun publishesOnlyAfterAllAcceptLoopsEnterListening() {
        val published = AtomicInteger()
        val current = AtomicBoolean(true)
        val readiness =
            AcceptLoopReadiness(
                expected = 3,
                isCurrent = { current.get() },
                publish = { published.incrementAndGet() },
            )

        readiness.markReady()
        readiness.markReady()
        assertFalse(readiness.awaitReady(20))
        assertEquals(0, published.get())

        readiness.markReady()
        assertTrue(readiness.awaitReady(1_000))
        assertEquals(1, published.get())
        assertTrue(readiness.awaitReady(20))
        assertEquals(1, published.get())
    }

    @Test
    fun asynchronousWaitStillPublishesAfterCallerTimesOut() {
        val published = AtomicInteger()
        val readiness =
            AcceptLoopReadiness(
                expected = 3,
                isCurrent = { true },
                publish = { published.incrementAndGet() },
                pollIntervalMs = 5L,
            )
        readiness.start()

        assertFalse(readiness.awaitReady(10))
        readiness.markReady()
        readiness.markReady()
        assertEquals(0, published.get())
        readiness.markReady()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (published.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(1, published.get())
    }

    @Test
    fun doesNotPublishForStaleListenerRecords() {
        val published = AtomicInteger()
        val readiness =
            AcceptLoopReadiness(
                expected = 2,
                isCurrent = { false },
                publish = { published.incrementAndGet() },
            )
        readiness.markReady()
        readiness.markReady()

        assertFalse(readiness.awaitReady(20))
        assertEquals(0, published.get())
    }
}
