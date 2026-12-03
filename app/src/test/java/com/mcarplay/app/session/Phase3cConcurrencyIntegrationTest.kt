package com.mcarplay.app.session

import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.diagnostics.DiagnosticCode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Phase 3c I 层：检测守卫 + 新轮 supersede 的真实线程唤醒与状态单调性。 */
class Phase3cConcurrencyIntegrationTest {
    private val obsA = ReceiverObservation(binding = "binding-p3c", epoch = 1, session = 1)
    private val obsB = ReceiverObservation(binding = "binding-p3c", epoch = 2, session = 2)

    @Test(timeout = 10_000L)
    fun b5WaiterOfGuardStaleScopeWakesPromptlyWhenNewRoundActivates() {
        val registry = AttemptRegistry()
        var currentA = true
        val scopeA =
            RealAttemptScope("p3c-b5-a", obsA) {
                currentA
            }
        registry.activate(scopeA)

        val never = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val done = CountDownLatch(1)
        val result = AtomicBoolean(true)
        val interruptedAfter = AtomicBoolean(true)
        val worker =
            Thread {
                entered.countDown()
                result.set(scopeA.await(never, 5_000L))
                interruptedAfter.set(Thread.currentThread().isInterrupted)
                done.countDown()
            }
        worker.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        Thread.sleep(50L)

        currentA = false
        val scopeB = RealAttemptScope("p3c-b5-b", obsB)
        val start = System.nanoTime()
        registry.activate(scopeB)

        assertTrue("B-5 新轮接手必须唤醒旧轮等待", done.await(500, TimeUnit.MILLISECONDS))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertFalse("B-5 旧轮等待必须返回 false", result.get())
        assertFalse("B-5 唤醒不得泄漏中断位", interruptedAfter.get())
        assertTrue("B-5 唤醒耗时 ${elapsedMs}ms 超过 150ms", elapsedMs < 150L)
        assertFalse(scopeA.isCurrent)
        assertFalse(scopeA.isActive)
        assertTrue(scopeB.isCurrent)
        assertTrue(scopeB.isActive)
        worker.join(1_000L)
    }

    @Test(timeout = 10_000L)
    fun b7CancelWindowKeepsCurrentForHandoffButBlocksLateReplay() {
        val registry = AttemptRegistry()
        val scope = RealAttemptScope("p3c-b7", obsA)
        registry.activate(scope)
        assertTrue("B-7 正常路径允许补投", scope.isActive)

        registry.cancelActive(DiagnosticCode.BT_LINK_CLOSED)
        assertTrue("B-7 取消窗口仍需 current 释放交接", scope.isCurrent)
        assertFalse("B-7 取消窗口必须关闭补投门", scope.isActive)

        registry.supersedeAll()
        assertFalse("B-7 supersede 后 current 同步翻转", scope.isCurrent)
        assertFalse(scope.isActive)
    }
}
