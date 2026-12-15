package com.mcarplay.app.shizuku

/**
 * Shizuku UserService 临时静默 Wi-Fi 助手的结果（纯协议，可 JVM 单测）。
 *
 * 只通过 AIDL `String` 传输，避免跨版本 AIDL Parcelable 兼容问题；内容不含密码、SSID 或异常原文。
 */
internal sealed interface TemporaryWifiJoinOutcome {
    /** 本助手新建的临时配置；[netId] 精确对应本进程创建的配置，会话末可清理。 */
    data class Created(
        val netId: Int,
    ) : TemporaryWifiJoinOutcome

    /** 用户已手动保存的同名配置；绝不登记自动清理，也不改写/删除用户配置。 */
    data class Existing(
        val netId: Int,
        val noInternetAccessExpected: Boolean,
    ) : TemporaryWifiJoinOutcome

    /** 连接请求被拒绝或立即失败；调用方回退 `cmd wifi connect-network` 或原手机流量流程。 */
    data class Failed(
        val reason: String,
    ) : TemporaryWifiJoinOutcome

    /** 反射/权限/服务不可用；调用方回退 `cmd wifi connect-network` 或原手机流量流程。 */
    data class Unavailable(
        val reason: String,
    ) : TemporaryWifiJoinOutcome
}

/**
 * `getPrivilegedConfiguredNetworks()` 中的一条同 SSID 配置快照（纯数据，供分类单测）。
 *
 * `fromWifiNetworkSuggestion` / `fromWifiNetworkSpecifier` 标记由框架持有的临时条目；
 * 只有两者都为 false 的条目才是用户手动保存的系统配置，必须原样保留、绝不自动删除。
 */
internal data class ExistingWifiConfigCandidate(
    val slotIndex: Int = 0,
    val ssid: String?,
    val netId: Int? = null,
    val noInternetAccessExpected: Boolean = false,
    val allowAutojoin: Boolean = true,
    val fromWifiNetworkSuggestion: Boolean = false,
    val fromWifiNetworkSpecifier: Boolean = false,
) {
    val isUserSavedManual: Boolean
        get() = !fromWifiNetworkSuggestion && !fromWifiNetworkSpecifier
}

/** 同 SSID 配置分类结果：用户手动配置至多取第一条；其余临时条目仅计数用于诊断日志。 */
internal data class ExistingWifiConfigDecision(
    val userSaved: ExistingWifiConfigCandidate?,
    val ignoredSuggestionBacked: Int,
    val ignoredSpecifierBacked: Int,
)

/** UserService 与 App 进程共用的编码/解析与 SSID 比较纯函数。 */
internal object TemporaryWifiProtocol {
    const val FORGET_OK = 0
    const val FORGET_UNAVAILABLE = -1
    const val FORGET_PERMISSION_DENIED = -2

    fun encodeCreated(netId: Int): String = "created:$netId"

    fun encodeExisting(
        netId: Int,
        noInternetAccessExpected: Boolean,
    ): String = "existing:$netId:nie=${if (noInternetAccessExpected) 1 else 0}"

    fun encodeFailed(reason: String): String = "failed:${sanitizeReason(reason)}"

    fun encodeUnavailable(reason: String): String = "unavailable:${sanitizeReason(reason)}"

    fun encodeDenied(): String = "denied"

    fun parse(raw: String?): TemporaryWifiJoinOutcome {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return TemporaryWifiJoinOutcome.Unavailable("empty")
        val parts = text.split(':')
        return when (parts.first()) {
            "created" -> {
                val netId = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 }
                if (netId == null) {
                    TemporaryWifiJoinOutcome.Failed("invalid_created")
                } else {
                    TemporaryWifiJoinOutcome.Created(netId)
                }
            }

            "existing" -> {
                val netId = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 }
                if (netId == null) {
                    TemporaryWifiJoinOutcome.Failed("invalid_existing")
                } else {
                    TemporaryWifiJoinOutcome.Existing(
                        netId = netId,
                        noInternetAccessExpected = parts.getOrNull(2) == "nie=1",
                    )
                }
            }

            "failed" -> TemporaryWifiJoinOutcome.Failed(joinReason(parts))
            "unavailable" -> TemporaryWifiJoinOutcome.Unavailable(joinReason(parts))
            "denied" -> TemporaryWifiJoinOutcome.Unavailable("denied")
            else -> TemporaryWifiJoinOutcome.Unavailable("unknown_response")
        }
    }

    /** `WifiConfiguration.SSID` 的带引号转义形式。 */
    fun quoteSsid(ssid: String): String = "\"" + ssid.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    fun unquoteSsid(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        val inner =
            if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                trimmed.substring(1, trimmed.length - 1)
            } else {
                trimmed
            }
        val out = StringBuilder(inner.length)
        var escaped = false
        for (ch in inner) {
            if (escaped) {
                out.append(ch)
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else {
                out.append(ch)
            }
        }
        if (escaped) out.append('\\')
        return out.toString()
    }

    fun configSsidEquals(
        configSsid: String?,
        expected: String,
    ): Boolean = unquoteSsid(configSsid) == expected

    /**
     * 找出同 SSID 的用户手动保存配置；suggestion/specifier 临时条目单独计数、绝不当作手动配置。
     * 只要存在真正的用户手动配置就优先返回它（严格保留，不修改/不清理）。
     */
    fun classifyExistingWifiConfigs(
        targetSsid: String,
        candidates: List<ExistingWifiConfigCandidate>,
    ): ExistingWifiConfigDecision {
        val matching = candidates.filter { configSsidEquals(it.ssid, targetSsid) }
        return ExistingWifiConfigDecision(
            userSaved = matching.firstOrNull { it.isUserSavedManual },
            ignoredSuggestionBacked = matching.count { it.fromWifiNetworkSuggestion },
            ignoredSpecifierBacked = matching.count { it.fromWifiNetworkSpecifier },
        )
    }

    /** addNetworkPrivileged 前记录全部非 suggestion 配置的 netId（含用户配置/specifier），用于证明新建归属。 */
    fun preExistingNonSuggestionNetIds(candidates: List<ExistingWifiConfigCandidate>): Set<Int> =
        candidates.filter { !it.fromWifiNetworkSuggestion }.mapNotNull { it.netId }.toSet()

    /** 只有非负且不与此前已有非 suggestion netId 冲突的返回 id 才可登记为本应用新建拥有。 */
    fun isNewlyCreatedOwnedNetId(
        netId: Int,
        preExistingNonSuggestionNetIds: Set<Int>,
    ): Boolean = netId >= 0 && netId !in preExistingNonSuggestionNetIds

    private fun joinReason(parts: List<String>): String = sanitizeReason(parts.drop(1).joinToString("_"))

    private fun sanitizeReason(reason: String): String =
        reason
            .take(80)
            .map { ch -> if (ch.isLetterOrDigit() || ch in "._-") ch else '_' }
            .joinToString("")
            .ifEmpty { "unknown" }
}
