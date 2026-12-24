package com.mcarplay.app.settings

/**
 * 每个连接会话开始时冻结一次的互联网网络快照（不可变）。
 *
 * [effectivePreference] 只在本会话开始时根据当时的 Shizuku 就绪状态解析 AUTO 一次；
 * 会话中途的 binder 断开/启动不会改变它。[shizukuReadyAtSessionStart] 作为策略冻结位，
 * 与实时能力门控（是否真的能执行 shell）分开，避免 AUTO 冻结为 CAR 后因 Shizuku 稍后就绪
 * 误走系统级/静默 connect-network 路径。
 *
 * [sessionToken] 标识创建快照的诊断 attempt；迟到 teardown 必须以相同 token 才能清除快照。
 * [temporaryWifiJoinEnabled] 在会话开始时冻结实验开关，会话中切换只对下次连接生效。
 * [phoneSpecifierFirstEnabled] 同样在会话开始时冻结：specifier-first 实验只改变本轮的入网顺序，
 * 会话中切换不能让同一轮先走 suggestion 再走 specifier。
 */
internal data class SessionInternetSnapshot(
    val rawPreference: InternetNetwork,
    val effectivePreference: InternetNetwork,
    val shizukuReadyAtSessionStart: Boolean,
    val sessionToken: String = "",
    val temporaryWifiJoinEnabled: Boolean = false,
    val phoneSpecifierFirstEnabled: Boolean = false,
)
