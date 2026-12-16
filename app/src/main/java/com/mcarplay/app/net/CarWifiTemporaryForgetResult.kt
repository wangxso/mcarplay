package com.mcarplay.app.net

/**
 * `forget` 临时配置结果：
 * - [REJECTED_NOT_OWNED]：同一服务实例明确拒绝非本服务 netId，禁止回退 cmd 防误删；
 * - [SERVICE_RESTARTED]：创建时的服务进程已重启，允许上层复核 stillOwned 后安全回退 cmd。
 */
internal enum class CarWifiTemporaryForgetResult {
    FORGOTTEN,
    REJECTED_NOT_OWNED,
    UNAVAILABLE,
    SERVICE_RESTARTED,
}
