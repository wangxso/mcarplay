package com.mcarplay.app.session

import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.diagnostics.DiagnosticCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3c J 层：RealAttemptScope 成为唯一轮次归属权威后的行为契约。
 *
 * 覆盖附录 B-5（拔线/取消后旧轮不得复活）、B-7（晚到端点补投只在 active 时允许）、
 * handoff 两层短路、旧 client 回调与新轮次接手。
 */
class Phase3cScopeAuthorityTest {
    private val obsA = ReceiverObservation(binding = "binding-a", epoch = 1, session = 1)
    private val obsB = ReceiverObservation(binding = "binding-a", epoch = 2, session = 2)

    @Test
    fun handoffCancelledTruthTableMatchesTheTwoLayerShortCircuit() {
        for (cancelled in listOf(false, true)) {
            for (superseded in listOf(false, true)) {
                for (current in listOf(false, true)) {
                    for (handoffOwned in listOf(false, true)) {
                        val scope =
                            RealAttemptScope("attempt-handoff-$cancelled-$superseded-$current", obsA) {
                                current
                            }
                        if (cancelled) scope.cancel(DiagnosticCode.USER_STOP)
                        if (superseded) scope.supersede()

                        var handoffCalls = 0
                        val actual =
                            attemptHandoffCancelled(scope) {
                                handoffCalls++
                                handoffOwned
                            }
                        val active = !cancelled && !superseded && current
                        val label = "cancelled=$cancelled superseded=$superseded current=$current handoffOwned=$handoffOwned"
                        assertEquals(label, !active || !handoffOwned, actual)
                        assertEquals(label, if (active) 1 else 0, handoffCalls)
                    }
                }
            }
        }
    }

    @Test
    fun b5NewRoundTakeoverRejectsOldScopeAndOldClientBindings() {
        val registry = AttemptRegistry()
        val scopeA = RealAttemptScope("attempt-old", obsA)
        val oldClient = Any()
        val newClient = Any()
        registry.activate(scopeA)
        registry.bindClient(oldClient, scopeA)
        assertSame(scopeA, registry.scopeForClient(oldClient))

        scopeA.cancel(DiagnosticCode.BT_LINK_CLOSED)
        assertFalse("B-5：拔线后旧轮立即不 active", scopeA.isActive)
        assertTrue("B-5：取消后旧轮仍 current 以释放交接", scopeA.isCurrent)
        assertFalse("B-5：拔线后晚到端点补投门必须关闭", scopeA.isActive)

        val scopeB = RealAttemptScope("attempt-new", obsB)
        registry.activate(scopeB)
        registry.bindClient(newClient, scopeB)
        assertFalse("B-5：新轮接手后旧轮不再 current", scopeA.isCurrent)
        assertNull("旧 client 回调不得命中新轮", registry.scopeForClient(oldClient))
        assertSame("新 client 只能绑定新轮 scope", scopeB, registry.scopeForClient(newClient))
        assertTrue(scopeB.isActive)
    }

    @Test
    fun b7LateEndpointReplayIsAllowedOnlyWhileScopeActive() {
        var current = true
        val scope =
            RealAttemptScope("attempt-b7", obsA) {
                current
            }

        assertTrue("活跃轮次允许收尾补投晚到端点", scope.isActive)
        scope.cancel(DiagnosticCode.USER_STOP)
        assertFalse("B-7：用户取消后禁止补投", scope.isActive)
        assertTrue("B-7：取消后仍 current 以释放交接", scope.isCurrent)

        current = false
        assertFalse("B-7：检测归属失效后同样禁止补投", scope.isActive)
        assertFalse(scope.isCurrent)
    }

    @Test
    fun unplugThenGuardRecoveryNeverRevivesSupersededScope() {
        var currentA = true
        val scopeA =
            RealAttemptScope("attempt-unplug", obsA) {
                currentA
            }
        scopeA.cancel(DiagnosticCode.BT_LINK_CLOSED)
        scopeA.supersede()

        currentA = true
        assertFalse("supersede 后即使检测守卫恢复也不得复活 current", scopeA.isCurrent)
        assertFalse("supersede 后永远不 active", scopeA.isActive)
    }

    @Test
    fun oldStreamingClientCallbackCannotReconnectAfterNewRoundTakesOver() {
        val registry = AttemptRegistry()
        val oldClient = Any()
        val newClient = Any()
        val oldScope = RealAttemptScope("attempt-stream-old", obsA)
        registry.activate(oldScope)
        registry.bindClient(oldClient, oldScope)

        val newScope = RealAttemptScope("attempt-stream-new", obsB)
        registry.activate(newScope)
        registry.bindClient(newClient, newScope)

        assertNull("旧推流 client 的邀请回调不得命中新轮", registry.scopeForClient(oldClient))
        assertTrue("新 client 回调只看到新轮 active", registry.scopeForClient(newClient)?.isActive == true)
        assertFalse(oldScope.isCurrent)
        assertFalse(oldScope.isActive)
    }

    @Test
    fun cancelKeepsCurrentOnlyForTheCancelledRound() {
        val registry = AttemptRegistry()
        val scopeA = RealAttemptScope("attempt-cancel-a", obsA)
        registry.activate(scopeA)
        registry.cancelActive(DiagnosticCode.BT_LINK_CLOSED)
        assertTrue("取消轮次仍需 current 释放交接", scopeA.isCurrent)
        assertFalse(scopeA.isActive)

        val scopeB = RealAttemptScope("attempt-cancel-b", obsB)
        registry.activate(scopeB)
        assertFalse("下一轮激活后取消轮次不得再 current", scopeA.isCurrent)
        assertTrue(scopeB.isCurrent)
        assertTrue(scopeB.isActive)
    }
}
