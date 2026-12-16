package com.mcarplay.app.shizuku

/** `CarInputClient.forgetTemporaryWifi` 的明确结果：未知 netId 被拒绝时上层不得回退 cmd 误删。 */
internal enum class TemporaryWifiForgetOutcome {
    FORGOTTEN,
    NOT_OWNED,
    UNAVAILABLE,
}
