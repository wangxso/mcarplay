package com.mcarplay.app.net

/**
 * 串行化本应用 Wi-Fi 建议的提交与清除：新轮次提交建议与旧轮次清理共用同一短锁，
 * 持锁后复核轮次 token，避免旧轮次在新轮次提交后误删同 SSID 建议/请求。
 */
internal class WifiSuggestionMutationGate {
    private val lock = Any()

    fun <T> run(block: () -> T): T = synchronized(lock) { block() }

    fun <T> runIf(
        shouldProceed: () -> Boolean,
        block: () -> T,
    ): T? = synchronized(lock) { if (shouldProceed()) block() else null }
}
