package com.mcarplay.app.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class SessionSnapshotTest {
    @Test
    fun lifecyclePublicationPreservesMetricsAndDoesNotMutateOlderSnapshots() {
        val holder = SessionSnapshotHolder()
        val initial = holder.snapshot()

        val streaming =
            holder.publishState { framesSent ->
                SessionSnapshot(
                    phase = SessionPhase.STREAMING,
                    phaseHint = "正在推流",
                    videoRunning = true,
                    framesSent = framesSent,
                    scalePercent = 125,
                    targetFps = 60,
                )
            }
        val sampled =
            holder.publishMetrics(42L) { framesSent ->
                SessionSnapshot(
                    phase = SessionPhase.STREAMING,
                    phaseHint = "正在推流",
                    videoRunning = true,
                    framesSent = framesSent,
                    scalePercent = 125,
                    targetFps = 60,
                )
            }

        assertEquals(SessionPhase.IDLE, initial.phase)
        assertEquals(0L, initial.framesSent)
        assertNotSame(initial, streaming)
        assertEquals(0L, streaming.framesSent)
        assertEquals(SessionPhase.STREAMING, sampled.phase)
        assertEquals(42L, sampled.framesSent)
        assertEquals(125, sampled.scalePercent)
        assertEquals(60, sampled.targetFps)
    }

    @Test
    fun bridgeDetailKeepsTheExistingStateLineAndSessionWording() {
        val running = SessionSnapshot(sessionRunning = true)
        val stopped = SessionSnapshot(sessionRunning = false)

        assertEquals("wifi=true bt=false ctrl=true 会话=运行中", running.bridgeStateDetail("wifi=true bt=false ctrl=true"))
        assertEquals("wifi=false bt=false ctrl=false 会话=停止", stopped.bridgeStateDetail("wifi=false bt=false ctrl=false"))
    }

    @Test
    fun frameMetricsAreSampledOnTheirOwnScheduleAndCanBeStopped() {
        val frames = AtomicLong(7L)
        val published = CountDownLatch(1)
        val latest = AtomicLong(-1L)
        val metrics =
            SessionSnapshotMetrics({ value ->
                latest.set(value)
                published.countDown()
            }, intervalMs = 20L)

        try {
            metrics.start { frames.get() }
            assertTrue("frame metric was not sampled", published.await(1, TimeUnit.SECONDS))
            assertEquals(7L, latest.get())

            metrics.stop()
            frames.set(99L)
            Thread.sleep(60L)
            assertEquals("stopped sampler must not publish later frames", 7L, latest.get())
        } finally {
            metrics.stop()
        }
    }
}
