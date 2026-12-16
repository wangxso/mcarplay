package com.mcarplay.app.shizuku

/** `CarInputClient.forgetTemporaryWifi` 的明确结果；NOT_OWNED 仅在当前服务实例仍同一时拒绝 cmd 回退。 */
internal enum class TemporaryWifiForgetOutcome {
    FORGOTTEN,
    NOT_OWNED,
    UNAVAILABLE,
    SERVICE_RESTARTED,
}
