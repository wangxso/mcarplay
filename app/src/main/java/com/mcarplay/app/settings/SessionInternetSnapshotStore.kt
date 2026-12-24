package com.mcarplay.app.settings

/**
 * 会话级冻结偏好与开关的线程安全存储：开始时按 session token 写入一次，旧轮 teardown 只能
 * 清除匹配自身 token 的快照，避免迟到视频结束回调清掉新会话刚写入的快照。
 */
internal class SessionInternetSnapshotStore(
    private val storedPreference: () -> InternetNetwork,
    private val storedTemporaryWifiJoin: () -> Boolean,
    private val liveShizukuReady: () -> Boolean,
    private val storedPhoneSpecifierFirst: () -> Boolean = { false },
) {
    @Volatile
    private var snapshot: SessionInternetSnapshot? = null

    @Synchronized
    fun startSession(
        token: String,
        rawPreference: InternetNetwork,
        shizukuReadyAtStart: Boolean,
        temporaryWifiJoinEnabled: Boolean,
        phoneSpecifierFirstEnabled: Boolean = false,
    ) {
        snapshot =
            SessionInternetSnapshot(
                rawPreference = rawPreference,
                effectivePreference = InternetNetworkPolicy.effective(rawPreference, shizukuReadyAtStart),
                shizukuReadyAtSessionStart = shizukuReadyAtStart,
                sessionToken = token,
                temporaryWifiJoinEnabled = temporaryWifiJoinEnabled,
                phoneSpecifierFirstEnabled = phoneSpecifierFirstEnabled,
            )
    }

    @Synchronized
    fun clearForSession(token: String) {
        if (snapshot?.sessionToken == token) snapshot = null
    }

    @Synchronized
    fun clearCurrent() {
        snapshot = null
    }

    fun current(): SessionInternetSnapshot? = snapshot

    fun rawPreference(): InternetNetwork = snapshot?.rawPreference ?: storedPreference()

    fun effectivePreference(): InternetNetwork =
        snapshot?.effectivePreference
            ?: when (val raw = rawPreference()) {
                InternetNetwork.AUTO -> InternetNetworkPolicy.effective(raw, liveShizukuReady())
                else -> raw
            }

    fun policyShizukuReady(): Boolean = snapshot?.shizukuReadyAtSessionStart ?: liveShizukuReady()

    fun temporaryWifiJoinEnabled(): Boolean = snapshot?.temporaryWifiJoinEnabled ?: storedTemporaryWifiJoin()

    fun phoneSpecifierFirstEnabled(): Boolean = snapshot?.phoneSpecifierFirstEnabled ?: storedPhoneSpecifierFirst()
}
