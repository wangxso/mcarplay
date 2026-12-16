package com.mcarplay.app.shizuku

import java.util.concurrent.ConcurrentHashMap

/**
 * 临时 Wi-Fi 创建 netId -> UserService 进程实例 token 的生命周期表。
 *
 * 进程实例 token 由 [resolveTemporaryServiceInstanceToken] 从服务 `pid()` 取得：
 * - 仅在 FORGOTTEN 或**可证明同实例**的 NOT_OWNED 时删除 token；
 * - SERVICE_RESTARTED 必须保留创建 token，直到上层 cmd 清理成功后调用 [release]，
 *   否则 cmd 失败后的重试会把 NOT_OWNED 误判为同实例拒绝并永久阻断 cmd 兜底；
 * - UNAVAILABLE 或未证明同实例的 NOT_OWNED（如当前 token 读取失败）不删除 token，
 *   下一次重试仍可判定重启或保持保守的同实例拒绝。
 */
internal class TemporaryWifiServiceTokenTracker {
    private val creationTokens = ConcurrentHashMap<Int, Long>()

    /** 记录创建/回滚遗留 netId 属于哪个服务进程实例；token<=0 表示实例不可辨识，明确降级不记录。 */
    fun recordCreation(
        netId: Int,
        serviceToken: Long,
    ) {
        if (netId < 0 || serviceToken <= 0L) return
        creationTokens[netId] = serviceToken
    }

    /**
     * 根据服务 forget 返回码、创建 token 与当前绑定 token 计算结果并更新 token 生命周期。
     * [result] 为 `TemporaryWifiProtocol.FORGET_*` 原始返回码。
     */
    fun classifyForget(
        netId: Int,
        result: Int,
        currentServiceToken: Long,
    ): TemporaryWifiForgetOutcome {
        val creationToken = creationTokens[netId]
        val outcome = TemporaryWifiProtocol.classifyForgetResult(result, creationToken, currentServiceToken)
        when (outcome) {
            TemporaryWifiForgetOutcome.FORGOTTEN -> creationTokens.remove(netId)
            TemporaryWifiForgetOutcome.NOT_OWNED -> {
                val provenSameInstance =
                    creationToken != null &&
                        creationToken > 0L &&
                        currentServiceToken > 0L &&
                        creationToken == currentServiceToken
                if (provenSameInstance) creationTokens.remove(netId)
            }

            TemporaryWifiForgetOutcome.SERVICE_RESTARTED, TemporaryWifiForgetOutcome.UNAVAILABLE -> Unit
        }
        return outcome
    }

    /** 上层已通过 cmd 完成清理或放弃该 netId 登记时释放跟踪，避免长期滞留已重启实例的旧 token。 */
    fun release(netId: Int) {
        creationTokens.remove(netId)
    }

    internal fun creationTokenForTest(netId: Int): Long? = creationTokens[netId]
}

/**
 * 解析当前绑定 UserService 的进程实例 token。
 *
 * `pid()` 是跨进程事务：首次调用可能因瞬时 binder 异常/返回非法值失败，这里重试数次。
 * 若仍不可用返回 0，调用方不记录创建 token（明确降级）：
 * - 服务重启后的 NOT_OWNED 无法判为 SERVICE_RESTARTED，会保守退回同实例拒绝、不执行 cmd 兜底
 *   （宁可需手动清理也不误删用户配置）；
 * - PID 复用只可能让不同实例看起来同 token（保守阻断 cmd），不会把同实例未知 netId 放宽成允许 cmd。
 */
internal fun resolveTemporaryServiceInstanceToken(
    attempts: Int = 3,
    retryDelayMs: Long = 15L,
    sleep: (Long) -> Unit = { ms ->
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    },
    pid: () -> Int,
): Long {
    val maxAttempts = attempts.coerceAtLeast(1)
    repeat(maxAttempts) { index ->
        val value = runCatching { pid() }.getOrDefault(0)
        if (value > 0) return value.toLong()
        if (index + 1 < maxAttempts) sleep(retryDelayMs)
    }
    return 0L
}
