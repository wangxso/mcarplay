package com.mcarplay.app.net

/** 临时静默配置的创建来源：决定会话末优先使用 UserService forget 还是直接 cmd forget。 */
internal enum class TemporaryWifiOwnershipSource {
    CMD,
    SERVICE,
}
