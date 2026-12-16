package com.mcarplay.app.net

/** `forget` 临时配置的三态结果；`REJECTED_NOT_OWNED` 明确禁止回退 cmd 误删用户配置。 */
internal enum class CarWifiTemporaryForgetResult {
    FORGOTTEN,
    REJECTED_NOT_OWNED,
    UNAVAILABLE,
}
