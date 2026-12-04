package com.mcarplay.app.iap2

/** 端点到达后的下一步网络动作；所有“加入”动作都必须基于完整凭据或缓存。 */
internal enum class WifiHandoffAction {
    /** 车机明确下发的完整配置（含真正的开放热点）。 */
    JOIN_ACCESSORY,

    /** 目标车机与 SSID 都匹配的进程内缓存。 */
    JOIN_CACHED,

    /** 当前网络已核对为目标 SSID：只绑定，不重新加入。 */
    BIND_KNOWN,

    /** 新鲜 ctrl 邀请已证明当前网络就是车机网络：只绑定。 */
    BIND_CURRENT,

    /** 有当前 Wi-Fi，但读不到 SSID；必须让用户明确确认后才能绑定。 */
    ASK_CONFIRM_CURRENT,

    /** 无法确认当前网络归属：请用户到系统 WLAN 手动加入已知 SSID。 */
    ASK_JOIN_KNOWN,

    /** 没有可用信息，等待晚到端点或邀请。 */
    WAIT,

    /** 端点不属于当前连接轮次/目标。 */
    IGNORE,
}

/**
 * 纯决策：把端点来源、当前网络可见性和邀请新鲜度映射成网络动作。
 *
 * `liveSsidMatches = null` 表示系统没有给出可读 SSID（常见于未授予精确定位的手机），
 * 此时只有新鲜邀请或用户确认才能证明当前网络的归属。
 *
 * `staleCachedCredentials` 只由 C2-3 身份实验在确认缓存与本轮网络身份冲突时置 true；
 * 旧调用保持默认 false，行为与原先一致。
 */

/** 本轮目标 binding 与最近成功绑定的车机是否一致；旧调用默认 MATCH。 */
internal enum class WifiBindingMatch {
    MATCH,
    UNKNOWN,
    DIFFERENT,
}

internal object WifiHandoffPolicy {
    fun decide(
        source: WifiCredentialSource,
        targetCurrent: Boolean,
        liveSsidMatches: Boolean?,
        liveWifiPresent: Boolean,
        freshInvite: Boolean,
        cachedCredentials: Boolean,
        staleCachedCredentials: Boolean = false,
        bindingMatch: WifiBindingMatch = WifiBindingMatch.MATCH,
    ): WifiHandoffAction {
        if (!targetCurrent) return WifiHandoffAction.IGNORE
        return when (source) {
            WifiCredentialSource.ACCESSORY -> WifiHandoffAction.JOIN_ACCESSORY
            WifiCredentialSource.CURRENT_NETWORK ->
                when (bindingMatch) {
                    WifiBindingMatch.MATCH -> WifiHandoffAction.BIND_CURRENT
                    WifiBindingMatch.UNKNOWN -> WifiHandoffAction.ASK_CONFIRM_CURRENT
                    WifiBindingMatch.DIFFERENT -> WifiHandoffAction.ASK_JOIN_KNOWN
                }
            WifiCredentialSource.KNOWN_SSID ->
                when {
                    cachedCredentials && !staleCachedCredentials && bindingMatch == WifiBindingMatch.MATCH ->
                        WifiHandoffAction.JOIN_CACHED
                    liveSsidMatches == true ->
                        when (bindingMatch) {
                            WifiBindingMatch.MATCH -> WifiHandoffAction.BIND_KNOWN
                            WifiBindingMatch.UNKNOWN -> WifiHandoffAction.ASK_CONFIRM_CURRENT
                            WifiBindingMatch.DIFFERENT -> WifiHandoffAction.ASK_JOIN_KNOWN
                        }
                    liveSsidMatches == false -> WifiHandoffAction.ASK_JOIN_KNOWN
                    freshInvite && liveWifiPresent ->
                        when (bindingMatch) {
                            WifiBindingMatch.MATCH -> WifiHandoffAction.BIND_CURRENT
                            WifiBindingMatch.UNKNOWN -> WifiHandoffAction.ASK_CONFIRM_CURRENT
                            WifiBindingMatch.DIFFERENT -> WifiHandoffAction.ASK_JOIN_KNOWN
                        }
                    bindingMatch == WifiBindingMatch.DIFFERENT -> WifiHandoffAction.ASK_JOIN_KNOWN
                    liveWifiPresent -> WifiHandoffAction.ASK_CONFIRM_CURRENT
                    else -> WifiHandoffAction.ASK_JOIN_KNOWN
                }
            WifiCredentialSource.NONE ->
                when {
                    bindingMatch == WifiBindingMatch.DIFFERENT -> WifiHandoffAction.WAIT
                    freshInvite && liveWifiPresent && bindingMatch == WifiBindingMatch.MATCH -> WifiHandoffAction.BIND_CURRENT
                    bindingMatch == WifiBindingMatch.UNKNOWN && liveWifiPresent -> WifiHandoffAction.ASK_CONFIRM_CURRENT
                    else -> WifiHandoffAction.WAIT
                }
        }
    }
}
