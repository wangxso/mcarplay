package com.mcarplay.app.settings

/**
 * 每个连接会话开始时冻结一次的互联网网络快照（不可变）。
 *
 * [effectivePreference] 只在本会话开始时根据当时的 Shizuku 就绪状态解析 AUTO 一次；
 * 会话中途的 binder 断开/启动不会改变它。[shizukuReadyAtSessionStart] 作为策略冻结位，
 * 与实时能力门控（是否真的能执行 shell）分开，避免 AUTO 冻结为 CAR 后因 Shizuku 稍后就绪
 * 误走系统级/静默 connect-network 路径。
 */
internal data class SessionInternetSnapshot(
    val rawPreference: InternetNetwork,
    val effectivePreference: InternetNetwork,
    val shizukuReadyAtSessionStart: Boolean,
)
