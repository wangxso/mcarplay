package com.mcarplay.app.net

/**
 * `forget` 临时配置结果：
 * - [REJECTED_NOT_OWNED]：同一服务实例明确拒绝非本服务 netId，禁止回退 cmd 并移除应用登记；
 * - [NOT_OWNED_UNVERIFIED]：服务拒绝但无法证明同实例（实例 token 不可读/缺失），
 *   保留应用登记与 token、不执行 cmd，允许下次重试再判定；
 * - [SERVICE_RESTARTED]：创建时的服务进程已重启，允许上层复核 stillOwned 后安全回退 cmd。
 */
internal enum class CarWifiTemporaryForgetResult {
    FORGOTTEN,
    REJECTED_NOT_OWNED,
    NOT_OWNED_UNVERIFIED,
    UNAVAILABLE,
    SERVICE_RESTARTED,
}
