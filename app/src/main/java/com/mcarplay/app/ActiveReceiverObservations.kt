package com.mcarplay.app

import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.net.EarlyWifiJoinResult
import java.util.concurrent.CompletableFuture

/** 同时有多个候选或身份未知时，不能把 Wi-Fi 邀请猜成属于其中某一条 RFCOMM 链路。 */
internal class ActiveReceiverObservations {
    private class WifiJoin(
        val configuration: Iap2SenderSession.WifiConfiguration,
        val result: CompletableFuture<EarlyWifiJoinResult>,
    ) {
        var supersededCredentials = false
    }

    private val active = mutableMapOf<ReceiverObservation, WifiJoin?>()
    private var unknown = 0

    @Synchronized
    fun begin(observation: ReceiverObservation?) {
        if (observation == null) {
            unknown++
        } else if (observation !in active) {
            active[observation] = null
        }
    }

    @Synchronized
    fun end(observation: ReceiverObservation?) {
        if (observation == null) unknown = (unknown - 1).coerceAtLeast(0) else active.remove(observation)
    }

    @Synchronized
    fun single(): ReceiverObservation? = if (unknown == 0) active.keys.singleOrNull() else null

    fun startCredentialJoin(
        wifi: Iap2SenderSession.WifiConfiguration,
        proposed: CompletableFuture<EarlyWifiJoinResult>,
        automaticRetry: Boolean,
        manualConnection: Boolean,
        isCancelled: () -> Boolean,
        hasLiveBinding: () -> Boolean,
    ): CompletableFuture<EarlyWifiJoinResult> {
        if (isCancelled()) return CompletableFuture.completedFuture(EarlyWifiJoinResult.STOPPED)
        val previous =
            synchronized(this) {
                val current = wifiJoin(wifi)
                if (current?.getNow(null) != EarlyWifiJoinResult.JOINED) {
                    return startWifiJoin(wifi, proposed, retryBroadcast = automaticRetry)
                }
                current
            }
        val live = hasLiveBinding()
        if (isCancelled()) return CompletableFuture.completedFuture(EarlyWifiJoinResult.STOPPED)
        return synchronized(this) {
            val current = wifiJoin(wifi) ?: return CompletableFuture.completedFuture(EarlyWifiJoinResult.STOPPED)
            when {
                current !== previous || live -> current
                automaticRetry || manualConnection -> startWifiJoin(wifi, proposed, retryOf = previous)
                else -> CompletableFuture.completedFuture(EarlyWifiJoinResult.STOPPED)
            }
        }
    }

    @Synchronized
    fun startWifiJoin(
        wifi: Iap2SenderSession.WifiConfiguration,
        proposed: CompletableFuture<EarlyWifiJoinResult> = CompletableFuture(),
        retryOf: CompletableFuture<EarlyWifiJoinResult>? = null,
        retryBroadcast: Boolean = true,
    ): CompletableFuture<EarlyWifiJoinResult> {
        val observation = wifi.observation ?: return proposed
        if (observation !in active) return CompletableFuture.completedFuture(EarlyWifiJoinResult.STOPPED)
        val current = wifiJoin(wifi)
        if (current != null) {
            val previous = current.getNow(null)
            if (previous == null || previous == EarlyWifiJoinResult.STOPPED) return current
            val retry = retryBroadcast && retryOf == null && previous == EarlyWifiJoinResult.RETRYABLE_FAILURE
            if (current !== retryOf && !retry) return current
        } else if (retryOf != null) {
            return CompletableFuture.completedFuture(EarlyWifiJoinResult.STOPPED)
        }
        active[observation] = WifiJoin(wifi, proposed)
        return proposed
    }

    @Synchronized
    fun hasWifiReady(
        binding: String?,
        isCurrent: (ReceiverObservation) -> Boolean,
    ): Boolean = active.any { (observation, join) -> join != null && observation.binding == binding && isCurrent(observation) }

    @Synchronized
    fun observeAccessoryCredentials(wifi: Iap2SenderSession.WifiConfiguration) {
        val join = active[wifi.observation] ?: return
        if (join.configuration != wifi) join.supersededCredentials = true
    }

    @Synchronized
    fun canRediscover(wifi: Iap2SenderSession.WifiConfiguration): Boolean {
        val join = active[wifi.observation] ?: return false
        return !join.supersededCredentials &&
            join.configuration == wifi &&
            join.result.getNow(null) == EarlyWifiJoinResult.JOINED
    }

    @Synchronized
    fun wifiJoin(wifi: Iap2SenderSession.WifiConfiguration): CompletableFuture<EarlyWifiJoinResult>? =
        active[wifi.observation]?.takeIf { it.configuration == wifi }?.result

    /**
     * 是否还有任何一条 RFCOMM 链路存活（身份未知的也算）。
     *
     * 不能用 `single() != null` 代替：只要有未知身份的链路，或剩下两条以上已知链路，
     * [single] 就返回 null，那会被误读成「没有别的链路」。判断「另一条链路是否还活着、
     * 因此不能替它收尾」时必须用它。
     */
    @Synchronized
    fun hasAny(): Boolean = unknown > 0 || active.isNotEmpty()

    /** 存活链路条数（身份未知的计入），只用于日志与判定。 */
    @Synchronized
    fun count(): Int = unknown + active.size

    /**
     * 该 observation 所属 RFCOMM 链路是否仍存活。
     *
     * [com.mcarplay.app.compat.ReceiverDetectionRuntime.isCurrent] 只比较 epoch/session，
     * 已关闭的链路仍可能返回 true；暂存端点与唤醒必须用本集合判断，否则会把端点
     * 从已断开的链路重新拉起来。观察身份未知（null）时，只有仍有未知链路或以
     * 已知链路在跑才认为存活——全关时不得复活。
     */
    @Synchronized
    fun isActive(observation: ReceiverObservation?): Boolean = if (observation == null) hasAny() else active.contains(observation)
}
