package com.mcarplay.app.bt

import android.content.Context

/**
 * L7 蓝牙连接增强开关（三档权限分层，全部默认关闭）。
 *
 * - 等级 1（标准 APK）：预握手识别与记忆、统一风暴 Denylist、BT/Wi-Fi 共存缓解、
 *   BLE CarPlay 发现、系统伴随设备在场监听；
 * - 等级 2（Shizuku 增强）：会话期临时抑制系统 HFP/A2DP 自动回连、Android 14+ 低延迟共存联动；
 * - 等级 3（Root 实验）：Root 级 HFP/A2DP 策略抑制兜底、推流期临时关闭后台 BLE 扫描。
 */
object BtEnhancementPrefs {
    private const val PREFS = "settings"

    private const val KEY_ENHANCED_RECOGNITION = "bt_l7_enhanced_recognition"
    private const val KEY_STORM_DENYLIST = "bt_l7_storm_denylist"
    private const val KEY_COEX_GUARD = "bt_l7_coex_guard"
    private const val KEY_BLE_DISCOVERY = "bt_l7_ble_discovery"
    private const val KEY_COMPANION_PRESENCE = "bt_l7_companion_presence"

    private const val KEY_SHIZUKU_PROFILE_POLICY = "bt_l7_shizuku_profile_policy"
    private const val KEY_SHIZUKU_COEX_WIFI_BOOST = "bt_l7_shizuku_coex_wifi_boost"

    private const val KEY_ROOT_PROFILE_FALLBACK = "bt_l7_root_profile_fallback"
    private const val KEY_ROOT_BLE_SCAN_THROTTLE = "bt_l7_root_ble_scan_throttle"

    const val DEFAULT_ENABLED = false

    data class TierCounts(
        val tier1: Int,
        val tier2: Int,
        val tier3: Int,
    ) {
        val total: Int get() = tier1 + tier2 + tier3
    }

    data class Snapshot(
        val enhancedRecognition: Boolean = DEFAULT_ENABLED,
        val unifiedStormDenyList: Boolean = DEFAULT_ENABLED,
        val btWifiCoexGuard: Boolean = DEFAULT_ENABLED,
        val bleCarPlayDiscovery: Boolean = DEFAULT_ENABLED,
        val companionPresence: Boolean = DEFAULT_ENABLED,
        val shizukuProfilePolicySuppression: Boolean = DEFAULT_ENABLED,
        val shizukuCoexWifiBoost: Boolean = DEFAULT_ENABLED,
        val rootProfilePolicyFallback: Boolean = DEFAULT_ENABLED,
        val rootBleScanThrottle: Boolean = DEFAULT_ENABLED,
    ) {
        fun tierCounts(): TierCounts =
            TierCounts(
                tier1 =
                    listOf(
                        enhancedRecognition,
                        unifiedStormDenyList,
                        btWifiCoexGuard,
                        bleCarPlayDiscovery,
                        companionPresence,
                    ).count { it },
                tier2 =
                    listOf(
                        shizukuProfilePolicySuppression,
                        shizukuCoexWifiBoost,
                    ).count { it },
                tier3 =
                    listOf(
                        rootProfilePolicyFallback,
                        rootBleScanThrottle,
                    ).count { it },
            )
    }

    fun snapshot(context: Context): Snapshot =
        Snapshot(
            enhancedRecognition = enhancedRecognition(context),
            unifiedStormDenyList = unifiedStormDenyList(context),
            btWifiCoexGuard = btWifiCoexGuard(context),
            bleCarPlayDiscovery = bleCarPlayDiscovery(context),
            companionPresence = companionPresence(context),
            shizukuProfilePolicySuppression = shizukuProfilePolicySuppression(context),
            shizukuCoexWifiBoost = shizukuCoexWifiBoost(context),
            rootProfilePolicyFallback = rootProfilePolicyFallback(context),
            rootBleScanThrottle = rootBleScanThrottle(context),
        )

    fun resetAll(context: Context) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENHANCED_RECOGNITION, DEFAULT_ENABLED)
            .putBoolean(KEY_STORM_DENYLIST, DEFAULT_ENABLED)
            .putBoolean(KEY_COEX_GUARD, DEFAULT_ENABLED)
            .putBoolean(KEY_BLE_DISCOVERY, DEFAULT_ENABLED)
            .putBoolean(KEY_COMPANION_PRESENCE, DEFAULT_ENABLED)
            .putBoolean(KEY_SHIZUKU_PROFILE_POLICY, DEFAULT_ENABLED)
            .putBoolean(KEY_SHIZUKU_COEX_WIFI_BOOST, DEFAULT_ENABLED)
            .putBoolean(KEY_ROOT_PROFILE_FALLBACK, DEFAULT_ENABLED)
            .putBoolean(KEY_ROOT_BLE_SCAN_THROTTLE, DEFAULT_ENABLED)
            .apply()
    }

    fun enhancedRecognition(context: Context): Boolean = read(context, KEY_ENHANCED_RECOGNITION)

    fun setEnhancedRecognition(
        context: Context,
        enabled: Boolean,
    ) = write(context, KEY_ENHANCED_RECOGNITION, enabled)

    fun unifiedStormDenyList(context: Context): Boolean = read(context, KEY_STORM_DENYLIST)

    fun setUnifiedStormDenyList(
        context: Context,
        enabled: Boolean,
    ) = write(context, KEY_STORM_DENYLIST, enabled)

    fun btWifiCoexGuard(context: Context): Boolean = read(context, KEY_COEX_GUARD)

    fun setBtWifiCoexGuard(
        context: Context,
        enabled: Boolean,
    ) = write(context, KEY_COEX_GUARD, enabled)

    fun bleCarPlayDiscovery(context: Context): Boolean = read(context, KEY_BLE_DISCOVERY)

    fun setBleCarPlayDiscovery(
        context: Context,
        enabled: Boolean,
    ) = write(context, KEY_BLE_DISCOVERY, enabled)

    fun companionPresence(context: Context): Boolean = read(context, KEY_COMPANION_PRESENCE)

    fun setCompanionPresence(
        context: Context,
        enabled: Boolean,
    ) = write(context, KEY_COMPANION_PRESENCE, enabled)

    fun shizukuProfilePolicySuppression(context: Context): Boolean = read(context, KEY_SHIZUKU_PROFILE_POLICY)

    fun setShizukuProfilePolicySuppression(
        context: Context,
        enabled: Boolean,
    ) = write(context, KEY_SHIZUKU_PROFILE_POLICY, enabled)

    fun shizukuCoexWifiBoost(context: Context): Boolean = read(context, KEY_SHIZUKU_COEX_WIFI_BOOST)

    fun setShizukuCoexWifiBoost(
        context: Context,
        enabled: Boolean,
    ) = write(context, KEY_SHIZUKU_COEX_WIFI_BOOST, enabled)

    fun rootProfilePolicyFallback(context: Context): Boolean = read(context, KEY_ROOT_PROFILE_FALLBACK)

    fun setRootProfilePolicyFallback(
        context: Context,
        enabled: Boolean,
    ) = write(context, KEY_ROOT_PROFILE_FALLBACK, enabled)

    fun rootBleScanThrottle(context: Context): Boolean = read(context, KEY_ROOT_BLE_SCAN_THROTTLE)

    fun setRootBleScanThrottle(
        context: Context,
        enabled: Boolean,
    ) = write(context, KEY_ROOT_BLE_SCAN_THROTTLE, enabled)

    private fun read(
        context: Context,
        key: String,
    ): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(key, DEFAULT_ENABLED)

    private fun write(
        context: Context,
        key: String,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(key, enabled)
            .apply()
    }
}
