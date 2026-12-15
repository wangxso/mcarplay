package com.mcarplay.app.net

/**
 * [CarWifiJoiner] 临时静默入网端口的中性结果（`net/` 不反向依赖 `shizuku/`）。
 *
 * 由上层适配器把 Shizuku UserService 结果映射到这里，便于 JVM 单测完全控制。
 */
internal sealed interface CarWifiTemporaryJoinResult {
    /** UserService 新建的临时配置；精确 netId 用于会话末清理。 */
    data class Created(
        val netId: Int,
    ) : CarWifiTemporaryJoinResult

    /** 用户已手动保存的同名配置；绝不登记自动清理，也不改写/删除。 */
    data class Existing(
        val netId: Int,
        val noInternetAccessExpected: Boolean,
    ) : CarWifiTemporaryJoinResult

    data class Failed(
        val reason: String = "failed",
    ) : CarWifiTemporaryJoinResult

    data class Unavailable(
        val reason: String = "unavailable",
    ) : CarWifiTemporaryJoinResult
}
