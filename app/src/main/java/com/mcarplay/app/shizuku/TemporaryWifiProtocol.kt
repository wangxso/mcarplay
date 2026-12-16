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

    /**
     * 连接请求被拒绝或立即失败；调用方回退 `cmd wifi connect-network` 或原手机流量流程。
     * [cleanupNetId] 非空表示本服务已创建该 netId 但回滚 forget 失败，上层必须继续登记/清理，
     * 不能当作不存在的临时配置而永久遗留含凭据的配置。
     */
    data class Failed(
        val reason: String,
        val cleanupNetId: Int? = null,
    ) : TemporaryWifiJoinOutcome

    /** 反射/权限/服务不可用；上层回退 `cmd wifi connect-network` 或原手机流量流程。 */
    data class Unavailable(
        val reason: String,
        val cleanupNetId: Int? = null,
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
    const val FORGET_NOT_OWNED = -3

    fun encodeCreated(netId: Int): String = "created:$netId"

    fun encodeExisting(
        netId: Int,
        noInternetAccessExpected: Boolean,
    ): String = "existing:$netId:nie=${if (noInternetAccessExpected) 1 else 0}"

    fun encodeFailed(
        reason: String,
        cleanupNetId: Int? = null,
    ): String = "failed:${sanitizeReason(reason)}" + cleanupSuffix(cleanupNetId)

    fun encodeUnavailable(
        reason: String,
        cleanupNetId: Int? = null,
    ): String = "unavailable:${sanitizeReason(reason)}" + cleanupSuffix(cleanupNetId)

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

            "failed" -> {
                val decoded = decodeFailure(parts)
                TemporaryWifiJoinOutcome.Failed(decoded.first, decoded.second)
            }

            "unavailable" -> {
                val decoded = decodeFailure(parts)
                TemporaryWifiJoinOutcome.Unavailable(decoded.first, decoded.second)
            }

            "denied" -> TemporaryWifiJoinOutcome.Unavailable("denied")
            else -> TemporaryWifiJoinOutcome.Unavailable("unknown_response")
        }
    }

    /** `WifiConfiguration.SSID` 的带引号转义形式。 */
    fun quoteSsid(ssid: String): String = "\"" + ssid.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** Android `WifiConfiguration.preSharedKey` 要求：64 位十六进制原始 PSK 不加引号，普通口令才加引号。 */
    fun isRawWpaPskHex(
        passphrase: String?,
        securityType: Int,
    ): Boolean =
        (securityType == 2 || securityType == 3) &&
            passphrase != null &&
            passphrase.length == 64 &&
            passphrase.all(::isHexDigit)

    /** 按 WPA/WPA2 规则输出 `preSharedKey`：64 hex 原样、其余口令 quoteSsid、开放网络 null。 */
    fun preSharedKeyForConfiguration(
        passphrase: String?,
        securityType: Int,
    ): String? =
        when {
            securityType == 0 -> null
            passphrase == null -> null
            isRawWpaPskHex(passphrase, securityType) -> passphrase
            else -> quoteSsid(passphrase)
        }

    fun unquoteSsid(raw: String?): String? {
        if (raw == null || raw.isEmpty()) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val inner =
            if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                trimmed.substring(1, trimmed.length - 1)
            } else {
                // 未加引号的原始 SSID 不先 trim，保留首尾空格作为 SSID 内容。
                raw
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

    /**
     * addNetworkPrivileged 前记录**全部**已存在配置的 netId（含用户配置、suggestion 与 specifier），
     * 用于证明返回 id 确实是新建。
     *
     * 旧实现排除了 suggestion，导致系统返回既有 suggestion netId 时被误登记为本服务新建，
     * 后续 cleanup 可能删掉其它路径创建/用户可见的建议配置。
     */
    fun preExistingNetIds(candidates: List<ExistingWifiConfigCandidate>): Set<Int> = candidates.mapNotNull { it.netId }.toSet()

    /** 兼容旧调用名：必须包含全部已存在 netId，不得只排除 suggestion。 */
    fun preExistingNonSuggestionNetIds(candidates: List<ExistingWifiConfigCandidate>): Set<Int> = preExistingNetIds(candidates)

    /** 只有非负且不与此前任何已有 netId 冲突的返回 id 才可登记为本应用新建拥有。 */
    fun isNewlyCreatedOwnedNetId(
        netId: Int,
        preExistingNetIds: Set<Int>,
    ): Boolean = netId >= 0 && netId !in preExistingNetIds

    /**
     * AIDL 入口校验：显式处理 null、SSID UTF-8 字节长度 1..32、安全类型与口令规则。
     * 返回 null 表示合法；否则返回不含任何凭据内容的稳定原因码。
     *
     * - open(0)：忽略口令（即使为 null/非法字符串也接受）。
     * - WPA/WPA2(2/3)：8..63 个可打印 ASCII 字符，或 64 位十六进制字符串；拒绝控制字符/超长/非 ASCII。
     * - SAE(4)：1..63 个可打印 ASCII 字符；拒绝空串/控制字符/超长/非 ASCII。
     * - WEP(1) 及其它未知值：明确不支持。
     */
    fun validateJoinInput(
        ssid: String?,
        passphrase: String?,
        securityType: Int,
        channel: Int,
    ): String? {
        if (ssid == null || ssid.isBlank()) return "invalid_ssid"
        val ssidBytes =
            runCatching { ssid.toByteArray(Charsets.UTF_8) }.getOrElse { return "invalid_ssid" }
        if (ssidBytes.isEmpty() || ssidBytes.size > 32) return "invalid_ssid"
        return when (securityType) {
            0 -> null
            2, 3 -> if (isValidWpaPskPassphrase(passphrase)) null else "invalid_passphrase"
            4 -> if (isValidSaePassphrase(passphrase)) null else "invalid_passphrase"
            else -> "unsupported_security"
        }
    }

    /**
     * 区分三种 NOT_OWNED 语义：
     * - 创建/当前 token 均有效且不同：SERVICE_RESTARTED，上层可复核 stillOwned 后安全回退 cmd；
     * - 创建/当前 token 均有效且相同：同服务实例明确拒绝的 NOT_OWNED，禁止回退 cmd 并可清理登记；
     * - 任一 token 无效/缺失（如 pid() 不可读）：NOT_OWNED_UNVERIFIED，未证明同实例的保守拒绝，
     *   调用方必须保留登记与创建 token 待下次重试，同样不执行 cmd，避免服务重启后永久残留配置。
     */
    fun classifyForgetResult(
        result: Int,
        creationServiceToken: Long?,
        currentServiceToken: Long,
    ): TemporaryWifiForgetOutcome =
        when (result) {
            FORGET_OK -> TemporaryWifiForgetOutcome.FORGOTTEN
            FORGET_NOT_OWNED -> {
                val creationToken = creationServiceToken?.takeIf { it > 0L }
                when {
                    creationToken != null && currentServiceToken > 0L && creationToken != currentServiceToken ->
                        TemporaryWifiForgetOutcome.SERVICE_RESTARTED

                    creationToken != null && currentServiceToken > 0L -> TemporaryWifiForgetOutcome.NOT_OWNED
                    else -> TemporaryWifiForgetOutcome.NOT_OWNED_UNVERIFIED
                }
            }

            else -> TemporaryWifiForgetOutcome.UNAVAILABLE
        }

    private fun isValidWpaPskPassphrase(passphrase: String?): Boolean {
        if (passphrase == null) return false
        if (passphrase.length == 64) return passphrase.all(::isHexDigit)
        if (passphrase.length !in 8..63) return false
        return passphrase.all(::isPrintableAscii)
    }

    private fun isValidSaePassphrase(passphrase: String?): Boolean {
        if (passphrase == null || passphrase.isEmpty() || passphrase.length > 63) return false
        return passphrase.all(::isPrintableAscii)
    }

    private fun isPrintableAscii(ch: Char): Boolean = ch.code in 0x20..0x7E

    private fun isHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun cleanupSuffix(cleanupNetId: Int?): String = cleanupNetId?.takeIf { it >= 0 }?.let { ":net=$it" }.orEmpty()

    private fun decodeFailure(parts: List<String>): Pair<String, Int?> {
        val tail = parts.lastOrNull()
        if (tail != null && tail.startsWith("net=")) {
            val netId = tail.removePrefix("net=").toIntOrNull()?.takeIf { it >= 0 }
            val reasonParts = if (parts.size <= 2) emptyList() else parts.subList(1, parts.size - 1)
            return sanitizeReason(reasonParts.joinToString("_")) to netId
        }
        return sanitizeReason(parts.drop(1).joinToString("_")) to null
    }

    private fun sanitizeReason(reason: String): String =
        reason
            .take(80)
            .map { ch -> if (ch.isLetterOrDigit() || ch in "._-") ch else '_' }
            .joinToString("")
            .ifEmpty { "unknown" }
}
