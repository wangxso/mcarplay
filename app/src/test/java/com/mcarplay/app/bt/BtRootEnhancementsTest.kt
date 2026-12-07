package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BtRootEnhancementsTest {
    @Test
    fun parsesAndRedactsDumpsysSummary() {
        val raw =
            """
            enabled: true address: 12:34:56:78:9A:BC name: TestCarHU
            state: ON active: 12:34:56:78:9A:BC
            HeadsetService:
              mStateMachine: connected
            A2dpService:
              active: 12:34:56:78:9A:BC
            ScanClient id=1
            ScanClient id=2
            UUID: 00000000-deca-fade-deca-deafdecacaff
            UUID: 93200a65-fdcf-472c-b1a8-8db8a48de8ea
            """.trimIndent()

        val summary = BtRootEnhancements.parseDumpsysSummary(raw)
        assertTrue(summary.contains("enabled: true"))
        assertTrue(summary.contains("state: ON"))
        assertTrue(summary.contains("scanClients=2"))
        assertTrue(summary.contains("HFP=true A2DP=true"))
        assertTrue(summary.contains("iAP2UUID=true leCarPlay=true"))
        assertFalse(summary.contains("12:34:56:78:9A:BC"))
        assertFalse(summary.contains("TestCarHU"))
    }

    @Test
    fun handlesBlankDumpsysAndSanitizesInputs() {
        assertEquals("空输出", BtRootEnhancements.parseDumpsysSummary("   "))
        assertEquals("1", BtRootEnhancements.sanitizeSettingValue("1\n"))
        assertEquals("0", BtRootEnhancements.sanitizeSettingValue("invalid; rm -rf"))
        assertEquals("AA:BB:CC:DD:EE:FF", BtRootEnhancements.sanitizeMacAddress("aa:bb:cc:dd:ee:ff"))
        assertNull(BtRootEnhancements.sanitizeMacAddress("AA:BB:CC;id"))
    }

    @Test
    fun runProcessWithTimeoutTerminatesHangingProcessPromptly() {
        val process = ProcessBuilder("sh", "-c", "sleep 5").redirectErrorStream(true).start()
        val startedNs = System.nanoTime()
        val result = BtRootEnhancements.runProcessWithTimeout(process, timeoutMs = 150L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        assertFalse(result.ok)
        assertEquals(-1, result.exitCode)
        assertTrue("Expected prompt termination under 2000ms, took ${elapsedMs}ms", elapsedMs < 2_000L)
    }

    @Test
    fun runProcessWithTimeoutCapturesNormalOutput() {
        val process = ProcessBuilder("sh", "-c", "echo uid=0").redirectErrorStream(true).start()
        val result = BtRootEnhancements.runProcessWithTimeout(process, timeoutMs = 2_000L)
        assertTrue(result.ok)
        assertEquals("uid=0", result.output)
    }

    @Test
    fun bleScanCoordinatorSerializesInFlightSuppressAndRestore() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val suppressEntered = CountDownLatch(1)
            val allowSuppressExit = CountDownLatch(1)
            val restoreCompleted = CountDownLatch(1)
            val events = java.util.Collections.synchronizedList(ArrayList<String>())

            val coordinator =
                BleScanCoexCoordinator(
                    executor = executor,
                    applySuppress = {
                        events += "suppress-start"
                        suppressEntered.countDown()
                        allowSuppressExit.await(2, TimeUnit.SECONDS)
                        events += "suppress-end"
                    },
                    applyRestore = {
                        events += "restore"
                        restoreCompleted.countDown()
                    },
                )

            coordinator.requestSuppress()
            assertTrue(suppressEntered.await(2, TimeUnit.SECONDS))
            coordinator.requestRestore()
            // 释放 suppress；restore 必须严格在 suppress-end 之后运行
            allowSuppressExit.countDown()
            assertTrue(restoreCompleted.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("suppress-start", "suppress-end", "restore"), events)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun bleScanCoordinatorSkipsQueuedSuppressAfterRestore() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val gate = CountDownLatch(1)
            val blockerEntered = CountDownLatch(1)
            val restoreDone = CountDownLatch(1)
            val events = java.util.Collections.synchronizedList(ArrayList<String>())

            // 占位任务先堵住单线程执行器，模拟 suppress 与 restore 同时排队
            executor.execute {
                blockerEntered.countDown()
                gate.await(2, TimeUnit.SECONDS)
            }
            assertTrue(blockerEntered.await(2, TimeUnit.SECONDS))

            val coordinator =
                BleScanCoexCoordinator(
                    executor = executor,
                    applySuppress = { events += "suppress" },
                    applyRestore = {
                        events += "restore"
                        restoreDone.countDown()
                    },
                )
            coordinator.requestSuppress()
            coordinator.requestRestore()
            gate.countDown()
            assertTrue(restoreDone.await(2, TimeUnit.SECONDS))
            assertFalse(events.contains("suppress"))
            assertTrue(events.contains("restore"))
        } finally {
            executor.shutdownNow()
        }
    }
}
