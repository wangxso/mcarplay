package com.mcarplay.app.net

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 一次 Wi-Fi 入网轮次的代次与取消令牌。
 *
 * 新轮次开始时旧令牌立即失效，旧等待在下一步轮询/锁内复核时退出；
 * 令牌只停止等待与副作用，不修改已经完成的网络绑定。
 *
 * 适用分类：G2（本轮连接中可观察的入网轮次/用户确认运行时事件），不含任何
 * 接收端身份谓词。证据边界：JVM 行为回归只证明本机轮次与锁语义，不等于实车验证。
 */
internal class WifiJoinRound(
    val generation: Long,
) {
    private val cancelled = AtomicBoolean(false)

    var endpointRetryBlocked = false
    var rejectedSuggestionNetwork: Any? = null
    var deferSuggestionCommit = false
    var pendingSuggestion: ((Boolean) -> Boolean)? = null

    fun finishSuggestion(success: Boolean): Boolean {
        val finish = pendingSuggestion ?: return success
        pendingSuggestion = null
        return finish(success)
    }

    val isCancelled: Boolean
        get() = cancelled.get()

    fun cancel() {
        cancelled.set(true)
    }
}

/**
 * 入网轮次门：同一时间只有一个当前轮次，[begin] 发布新轮次并抢占所有尚未结束的旧等待。
 *
 * 与 `AttemptScope` 不同，这里只服务 `CarWifiJoiner` 的内部等待，不引用会话类型。
 */
internal class WifiJoinRoundGate {
    private val sequence = AtomicLong(0)
    private var active: WifiJoinRound? = null

    @Synchronized
    fun begin(): WifiJoinRound {
        val next = WifiJoinRound(sequence.incrementAndGet())
        active?.cancel()
        active = next
        return next
    }

    @Synchronized
    fun cancel(): WifiJoinRound? {
        val current = active
        current?.cancel()
        return current
    }

    @Synchronized
    fun current(): WifiJoinRound? = active
}
