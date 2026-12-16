package com.mcarplay.app.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * UserService 实例 token 生命周期回归：
 * - P2：服务重启返回 SERVICE_RESTARTED 后不得提前删除创建 token，否则 cmd 清理失败重试会
 *   退化为同实例 NOT_OWNED 并永久阻断 cmd 兜底；
 * - P3：pid() 瞬时失败重试，仍不可用时明确降级为保守的同实例拒绝（不误删用户配置）。
 */
class TemporaryWifiServiceTokensTest {
    @Test
    fun restartedServiceRetainsCreationTokenAcrossFailedCmdRetryUntilRelease() {
        val tracker = TemporaryWifiServiceTokenTracker()
        tracker.recordCreation(103, 100L)

        val first = tracker.classifyForget(103, TemporaryWifiProtocol.FORGET_NOT_OWNED, currentServiceToken = 200L)
        assertEquals(TemporaryWifiForgetOutcome.SERVICE_RESTARTED, first)
        assertEquals("SERVICE_RESTARTED 后必须保留创建 token", 100L, tracker.creationTokenForTest(103))

        // 首次 cmd forget 失败后调用方保留登记并重试：新服务仍返回 NOT_OWNED，
        // 必须继续判为 SERVICE_RESTARTED，不得退化成 NOT_OWNED 阻断 cmd 兜底。
        val retry = tracker.classifyForget(103, TemporaryWifiProtocol.FORGET_NOT_OWNED, currentServiceToken = 200L)
        assertEquals(TemporaryWifiForgetOutcome.SERVICE_RESTARTED, retry)
        assertEquals(100L, tracker.creationTokenForTest(103))

        // cmd 清理成功后释放跟踪。
        tracker.release(103)
        assertNull(tracker.creationTokenForTest(103))
    }

    @Test
    fun genuinelySameInstanceNotOwnedAndForgottenRemoveToken() {
        val tracker = TemporaryWifiServiceTokenTracker()
        tracker.recordCreation(104, 100L)
        assertEquals(
            TemporaryWifiForgetOutcome.NOT_OWNED,
            tracker.classifyForget(104, TemporaryWifiProtocol.FORGET_NOT_OWNED, currentServiceToken = 100L),
        )
        assertNull("真正同实例的 NOT_OWNED 才删除创建 token", tracker.creationTokenForTest(104))

        tracker.recordCreation(105, 100L)
        assertEquals(
            TemporaryWifiForgetOutcome.FORGOTTEN,
            tracker.classifyForget(105, TemporaryWifiProtocol.FORGET_OK, currentServiceToken = 200L),
        )
        assertNull(tracker.creationTokenForTest(105))

        tracker.recordCreation(106, 100L)
        assertEquals(
            TemporaryWifiForgetOutcome.UNAVAILABLE,
            tracker.classifyForget(106, TemporaryWifiProtocol.FORGET_UNAVAILABLE, currentServiceToken = 200L),
        )
        assertEquals("UNAVAILABLE 必须保留创建 token 待重试", 100L, tracker.creationTokenForTest(106))
    }

    @Test
    fun unknownCurrentTokenDoesNotDeleteCreationTokenOrAllowCmdFallback() {
        val tracker = TemporaryWifiServiceTokenTracker()
        tracker.recordCreation(107, 100L)
        assertEquals(
            "当前实例 token 读取失败时不能证明同实例，保持保守 NOT_OWNED",
            TemporaryWifiForgetOutcome.NOT_OWNED,
            tracker.classifyForget(107, TemporaryWifiProtocol.FORGET_NOT_OWNED, currentServiceToken = 0L),
        )
        assertEquals("未证明同实例时不删除创建 token", 100L, tracker.creationTokenForTest(107))
    }

    @Test
    fun pidFailureRetriesAndDegradesConservativelyWhenStillUnavailable() {
        var calls = 0
        var sleeps = 0
        val token =
            resolveTemporaryServiceInstanceToken(
                attempts = 3,
                retryDelayMs = 5L,
                sleep = { sleeps++ },
            ) {
                calls++
                when (calls) {
                    1 -> 0
                    2 -> throw IllegalStateException("binder transaction failed")
                    else -> 321
                }
            }
        assertEquals(321L, token)
        assertEquals(3, calls)
        assertEquals(2, sleeps)

        var degradedCalls = 0
        var degradedSleeps = 0
        val degraded =
            resolveTemporaryServiceInstanceToken(
                attempts = 3,
                retryDelayMs = 5L,
                sleep = { degradedSleeps++ },
            ) {
                degradedCalls++
                if (degradedCalls % 2 == 0) 0 else throw IllegalStateException("pid unavailable")
            }
        assertEquals(0L, degraded)
        assertEquals(3, degradedCalls)
        assertEquals(2, degradedSleeps)

        // token 不可用时明确降级：不记录创建 token，后续 NOT_OWNED 仍按同实例保守拒绝，绝不放宽 cmd 兜底。
        val tracker = TemporaryWifiServiceTokenTracker()
        tracker.recordCreation(108, degraded)
        assertNull(tracker.creationTokenForTest(108))
        assertEquals(
            TemporaryWifiForgetOutcome.NOT_OWNED,
            tracker.classifyForget(108, TemporaryWifiProtocol.FORGET_NOT_OWNED, currentServiceToken = 200L),
        )
    }
}
