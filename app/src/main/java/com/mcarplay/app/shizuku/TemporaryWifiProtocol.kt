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

    private fun joinReason(parts: List<String>): String = sanitizeReason(parts.drop(1).joinToString("_"))

    private fun sanitizeReason(reason: String): String =
        reason
            .take(80)
            .map { ch -> if (ch.isLetterOrDigit() || ch in "._-") ch else '_' }
            .joinToString("")
            .ifEmpty { "unknown" }
}
