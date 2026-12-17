package com.mcarplay.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionWakeLockTest {
    private class FakePorts : SessionWakeLockPorts {
        var interactive = false
        var acquireResult = true
        var held = false
        val events = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()
        val scheduled = mutableListOf<ScheduledTask>()
        val listeners = mutableListOf<() -> Unit>()
        var registered = 0
        var unregistered = 0
        var cancelled = 0

        inner class ScheduledTask(
            val delayMs: Long,
            val task: () -> Unit,
        ) {
            var cancelled = false
        }

        override fun isInteractive(): Boolean = interactive

        override fun acquire(timeoutMs: Long): Boolean {
            timeouts += timeoutMs
            events += "acquire($timeoutMs)"
            if (!acquireResult) return false
            held = true
            return true
        }

        override fun release() {
            events += "release"
            held = false
        }

        override fun isHeld(): Boolean = held

        override fun schedule(
            delayMs: Long,
            task: () -> Unit,
        ): () -> Unit {
            val entry = ScheduledTask(delayMs, task)
            scheduled += entry
            return {
                if (!entry.cancelled) {
                    entry.cancelled = true
                    cancelled++
                }
            }
        }

        override fun registerScreenStateListener(onScreenStateChanged: () -> Unit): (() -> Unit)? {
            registered++
            listeners += onScreenStateChanged
            return {
                unregistered++
                listeners.remove(onScreenStateChanged)
            }
        }

        override fun log(message: String) {
            logs += message
        }

        fun screenChanged(interactive: Boolean) {
            this.interactive = interactive
            listeners.toList().forEach { it() }
        }

        fun run(task: ScheduledTask) = task.task()
    }

    @Test
    fun holdsTimedLeaseOnScreenOffAndRenewsWithFreshLock() {
        val ports = FakePorts().apply { interactive = false }
        val controller = SessionWakeLock(ports)

        controller.start()

        assertTrue(ports.held)
        assertEquals(listOf(SessionWakeLock.WAKE_LOCK_TIMEOUT_MS), ports.timeouts)
        assertEquals(1, ports.scheduled.size)
        assertEquals(SessionWakeLock.RENEW_INTERVAL_MS, ports.scheduled.single().delayMs)
        assertTrue(ports.logs.last(), ports.logs.last().contains("已持"))

        ports.run(ports.scheduled.first())

        assertTrue(ports.held)
        assertEquals(2, ports.timeouts.size)
        assertEquals(
            listOf(
                "acquire(${SessionWakeLock.WAKE_LOCK_TIMEOUT_MS})",
                "release",
                "acquire(${SessionWakeLock.WAKE_LOCK_TIMEOUT_MS})",
            ),
            ports.events,
        )
        assertTrue(ports.logs.last(), ports.logs.last().contains("续期"))
        assertEquals(2, ports.scheduled.size)
    }

    @Test
    fun doesNotHoldWhileInteractiveAndReactsToScreenState() {
        val ports = FakePorts().apply { interactive = true }
        val controller = SessionWakeLock(ports)

        controller.start()
        assertFalse(ports.held)
        assertTrue(ports.timeouts.isEmpty())
        assertTrue(ports.scheduled.isEmpty())

        ports.screenChanged(false)
        assertTrue(ports.held)
        assertEquals(1, ports.timeouts.size)
        assertEquals(1, ports.scheduled.size)

        ports.screenChanged(true)
        assertFalse(ports.held)
        assertEquals(1, ports.cancelled)
        assertTrue(ports.logs.any { it.contains("已释放") })
    }

    @Test
    fun stopReleasesCancelsRenewalAndUnregisters() {
        val ports = FakePorts().apply { interactive = false }
        val controller = SessionWakeLock(ports)
        controller.start()
        val renewal = ports.scheduled.single()

        controller.stop()

        assertFalse(ports.held)
        assertEquals(1, ports.unregistered)
        assertEquals(1, ports.cancelled)
        val releases = ports.events.count { it == "release" }
        ports.run(renewal)
        assertFalse(ports.held)
        assertEquals(1, ports.timeouts.size)
        assertEquals(releases, ports.events.count { it == "release" })
        assertTrue(ports.logs.last(), ports.logs.last().contains("服务停止"))
    }

    @Test
    fun startIsIdempotent() {
        val ports = FakePorts().apply { interactive = false }
        val controller = SessionWakeLock(ports)

        controller.start()
        controller.start()

        assertEquals(1, ports.registered)
        assertEquals(1, ports.timeouts.size)
        assertEquals(1, ports.scheduled.size)
    }

    @Test
    fun failedAcquireIsLoggedAndRetriedOnNextRenewal() {
        val ports = FakePorts().apply { interactive = false }
        ports.acquireResult = false
        val controller = SessionWakeLock(ports)

        controller.start()
        assertFalse(ports.held)
        assertTrue(ports.logs.any { it.contains("获取失败") })
        assertEquals(1, ports.scheduled.size)

        ports.acquireResult = true
        ports.run(ports.scheduled.single())
        assertTrue(ports.held)
        assertEquals(2, ports.timeouts.size)
        assertTrue(ports.logs.last(), ports.logs.last().contains("已持"))
    }

    @Test
    fun staleRenewalTaskDoesNotOverrideNewerScreenState() {
        val ports = FakePorts().apply { interactive = false }
        val controller = SessionWakeLock(ports)
        controller.start()
        val stale = ports.scheduled.single()

        ports.screenChanged(true)
        ports.screenChanged(false)
        assertEquals(2, ports.timeouts.size)
        val currentEvents = ports.events.toList()

        ports.run(stale)

        assertEquals(currentEvents, ports.events)
        assertTrue(ports.held)
    }

    @Test
    fun lockTagStaysStableForExitHistoryAndDumpsys() {
        assertEquals("CarPlaySender:session", SessionWakeLock.WAKE_LOCK_TAG)
    }
}
