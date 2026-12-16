package com.mcarplay.app.shizuku

/**
 * `CarInputClient.forgetTemporaryWifi` 的明确结果：
 * - [NOT_OWNED] 仅在同服务实例可证明时返回，禁止 cmd 回退并可移除应用登记；
 * - [NOT_OWNED_UNVERIFIED] 服务拒绝但实例 token 不可读/缺失，未证明同实例；
 *   调用方必须保留登记与 token、不执行 cmd，等待下次重试。
 */
internal enum class TemporaryWifiForgetOutcome {
    FORGOTTEN,
    NOT_OWNED,
    NOT_OWNED_UNVERIFIED,
    UNAVAILABLE,
    SERVICE_RESTARTED,
}
