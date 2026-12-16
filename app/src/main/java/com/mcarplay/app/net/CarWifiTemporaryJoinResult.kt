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

    /**
     * UserService 新建配置后失败；[cleanupNetId] 非空表示其内部回滚 forget 失败，
     * 上层仍须登记该 netId 为临时所有权并尝试通过 cmd 清理，不能视为无残留。
     */
    data class Failed(
        val reason: String = "failed",
        val cleanupNetId: Int? = null,
    ) : CarWifiTemporaryJoinResult

    /** UserService 不可用/拒绝；[cleanupNetId] 同 [Failed.cleanupNetId]。 */
    data class Unavailable(
        val reason: String = "unavailable",
        val cleanupNetId: Int? = null,
    ) : CarWifiTemporaryJoinResult
}
