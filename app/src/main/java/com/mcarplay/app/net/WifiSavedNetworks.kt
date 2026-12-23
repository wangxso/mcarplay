package com.mcarplay.app.net

import com.mcarplay.app.iap2.WifiNetworkIdentity

/** `cmd wifi list-networks` 的一行（同一 netId 可能有多行不同安全类型）。 */
internal data class SavedWifiNetwork(
    val netId: Int,
    val ssid: String,
    val security: String,
)

/**
 * 解析 `cmd wifi list-networks` 的输出（纯函数，单测覆盖）。
 *
 * 真实格式（空格对齐、**无制表符**，SSID 可含空格；同一网络按安全类型可能多行）：
 * ```
 * Network Id      SSID                         Security type
 * 0            2-502                            wpa2-psk
 * 1            李志华的iPhone                    wpa3-sae
 * ```
 * 解析规则：首段 = netId，末段 = 安全类型，中间全部拼回 SSID。
 *
 * 已知边界：SSID 内含连续多个空格时会被压成一个——车机热点名极少如此；
 * 此时宁可漏判（不提示用户）也不误删其它网络。
 */
object WifiSavedNetworks {
    /**
     * 返回 SSID 精确匹配的 netId 列表（去重；未匹配返回空）。
     * 调用方只在列表非空时才可能执行 `forget-network`。
     */
    fun idsOf(
        listNetworksOutput: String,
        ssid: String,
    ): List<Int> = networks(listNetworksOutput).filter { it.ssid == ssid }.map { it.netId }.distinct()

    /** 目标 iAP2 安全类型与 `list-networks` 系统字符串是否一致（Transition 接受 PSK/SAE）。 */
    internal fun securityMatches(
        iap2SecurityType: Int,
        systemSecurity: String,
    ): Boolean {
        val raw = systemSecurity.trim()
        val wpa2Wpa3Transition = raw.endsWith("^")
        val value = normalizeSecurityToken(raw)
        return when {
            value == "open" -> iap2SecurityType == 0
            value.startsWith("wep") -> iap2SecurityType == 1
            "wpa3-sae" in value ->
                iap2SecurityType == 3 || iap2SecurityType == 4 || (wpa2Wpa3Transition && iap2SecurityType == 2)
            "wpa2" in value || "wpa-psk" in value -> iap2SecurityType == 2 || iap2SecurityType == 3
            else -> false
        }
    }

    /**
     * Android 17 等版本的 `cmd wifi list-networks` 可能输出带后缀/标记/大小写差异的安全类型
     * （如 `WPA2-PSK^`）。统一小写并去掉首尾非字母数字/连字符标记后再比较，避免误判
     * security 变化而跳过本应清理的临时配置。
     */
    internal fun normalizeSecurityToken(raw: String): String = raw.trim().lowercase().trim { !it.isLetterOrDigit() && it != '-' }

    /** 由 iAP2 安全类型反推 `list-networks` 可能输出的安全类型（用于会话末 netId 复核）。 */
    internal fun securityCandidates(iap2SecurityType: Int): Set<String> =
        when (iap2SecurityType) {
            0 -> setOf("open")
            1 -> setOf("wep", "wep-psk", "wep-eap")
            2 -> setOf("wpa2-psk", "wpa-psk", "wpa2")
            3 -> setOf("wpa2-psk", "wpa-psk", "wpa2", "wpa3-sae")
            4 -> setOf("wpa3-sae")
            else -> emptySet()
        }

    /** 完整行视图；供 App 自建网络所有权与 netId 差集使用。 */
    internal fun networks(listNetworksOutput: String): List<SavedWifiNetwork> =
        listNetworksOutput
            .lineSequence()
            .drop(1)
            .mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                // 至少 netId + SSID + security 三段
                if (parts.size < 3) return@mapNotNull null
                val id = parts.first().toIntOrNull() ?: return@mapNotNull null
                val name = parts.subList(1, parts.size - 1).joinToString(" ")
                SavedWifiNetwork(netId = id, ssid = name, security = normalizeSecurityToken(parts.last()))
            }.toList()
}

/**
 * 本进程确认由 App 通过 `cmd wifi connect-network` 新建/更新的系统 Wi-Fi 配置。
 *
 * 只按 netId 记录，不按 SSID 删除；进程重启后丢失（宁可不清理，也不猜所有权）。
 * 身份变化时只清理同一 SSID 下身份不同、且登记为本进程创建的 netId。
 *
 * 崩溃恢复边界：尚未实现跨进程持久化待清理 netId（避免持久化文件被伪造后误删用户配置）；
 * 会话结束清理仍以本进程登记为准，明确记录此限制。
 * 安全类型统一经 [WifiSavedNetworks.normalizeSecurityToken] 归一化后比较，兼容 Android 17
 * `WPA2-PSK^` 等带后缀输出，防止误判为 security 变化而跳过清理。
 */
internal class WifiOwnedNetworks(
    /** 登记被清理/prune 且原先是临时配置时回调其 netId，用于统一释放 Shizuku 侧实例 token 跟踪。 */
    private val onTemporaryReleased: (Int) -> Unit = {},
) {
    private data class Owned(
        val netId: Int,
        val identity: WifiNetworkIdentity,
        val security: Set<String>,
        val sessionEndCleanup: Boolean,
        val temporarySource: TemporaryWifiOwnershipSource? = null,
    )

    private val entries = LinkedHashMap<Int, Owned>()

    private fun removeEntry(entry: Owned) {
        entries.remove(entry.netId)
        if (entry.temporarySource != null) onTemporaryReleased(entry.netId)
    }

    /** 丢弃已不在系统列表或 security 已变化的登记；临时条目被移除时通知释放 token。 */
    private fun pruneInvalid(present: List<SavedWifiNetwork>) {
        val presentIds = present.mapTo(HashSet()) { it.netId }
        val removed =
            entries.values.filter { entry ->
                entry.netId !in presentIds || !entry.securityUnchanged(present)
            }
        removed.forEach(::removeEntry)
    }

    @Synchronized
    fun record(
        netId: Int,
        identity: WifiNetworkIdentity,
        security: Set<String>,
        sessionEndCleanup: Boolean = false,
    ) {
        val normalized = normalizeSecurity(security)
        if (identity.targetBinding == null || normalized.isEmpty()) return
        val previous = entries[netId]
        entries[netId] = Owned(netId, identity, normalized, sessionEndCleanup)
        // 同 netId 从临时配置被普通身份登记覆盖：旧临时配置的 Shizuku 实例 token 跟踪一并释放。
        if (previous?.temporarySource != null) onTemporaryReleased(netId)
    }

    /**
     * 会话末清理登记（`connect-network` 新建、已用 before/after netId 差集与 security 复核证明）。
     *
     * 与 [record] 不同，不要求车机 binding：普通 `connect-network` 兜底可能没有绑定身份，
     * 但系统配置副作用确实由本应用创建，必须能在会话末按 netId 清除。不设置临时来源，
     * 清理走 `cmd wifi forget-network`（与临时静默配置的 UserService 通道分开）。
     */
    @Synchronized
    fun recordSessionEnd(
        netId: Int,
        ssid: String,
        security: Set<String>,
    ) {
        val normalized = normalizeSecurity(security)
        if (netId < 0 || ssid.isBlank() || normalized.isEmpty()) return
        entries[netId] =
            Owned(
                netId,
                WifiNetworkIdentity(
                    targetBinding = null,
                    ssid = ssid,
                    securityType = null,
                    channel = null,
                    credentialDigest = null,
                    endpointFingerprint = null,
                ),
                normalized,
                sessionEndCleanup = true,
            )
    }

    /**
     * 临时静默入网（手机流量优先实验）由 UserService 或 cmd 兜底精确返回的新建 netId。
     * 该配置可能没有车机 binding，仍只按 netId + SSID + security 复核。
     * [source] 决定清理通道：CMD 来源直接 stillOwned 复核后执行 cmd forget，不先询问
     * UserService（UserService 只承认本实例创建的 netId，会返回 NOT_OWNED 造成残留）；
     * SERVICE 来源优先经 UserService forget，服务实例重启时由上层复核 stillOwned 后回退 cmd。
     */
    @Synchronized
    fun recordTemporary(
        netId: Int,
        ssid: String,
        security: Set<String>,
        sessionEndCleanup: Boolean = true,
        source: TemporaryWifiOwnershipSource = TemporaryWifiOwnershipSource.SERVICE,
    ) {
        val normalized = normalizeSecurity(security)
        if (netId < 0 || ssid.isBlank() || normalized.isEmpty()) return
        val identity =
            WifiNetworkIdentity(
                targetBinding = null,
                ssid = ssid,
                securityType = null,
                channel = null,
                credentialDigest = null,
                endpointFingerprint = null,
            )
        entries[netId] = Owned(netId, identity, normalized, sessionEndCleanup, temporarySource = source)
    }

    private fun normalizeSecurity(security: Set<String>): Set<String> =
        security
            .mapTo(LinkedHashSet()) { WifiSavedNetworks.normalizeSecurityToken(it) }
            .filterTo(LinkedHashSet()) { it.isNotEmpty() }

    /** 是否仍存在需要会话末清理的登记（含临时静默配置）。 */
    @Synchronized
    fun hasSessionEndCleanup(): Boolean = entries.values.any { it.sessionEndCleanup }

    /** 临时配置来源（cmd vs service）；普通 identity 登记返回 null。 */
    @Synchronized
    fun temporarySource(netId: Int): TemporaryWifiOwnershipSource? = entries[netId]?.temporarySource

    /** 该 netId 是否优先走 UserService `forget`（Service 来源的临时静默配置）。 */
    @Synchronized
    fun preferServiceForget(netId: Int): Boolean = entries[netId]?.temporarySource == TemporaryWifiOwnershipSource.SERVICE

    /** 系统 security 与登记不符视为用户编辑/复用 netId：丢弃所有权，不自动删除。 */
    private fun Owned.securityUnchanged(present: List<SavedWifiNetwork>): Boolean =
        present.any {
            it.netId == netId &&
                it.ssid == identity.ssid &&
                WifiSavedNetworks.normalizeSecurityToken(it.security) in security
        }

    @Synchronized
    fun forget(netId: Int) {
        val removed = entries.remove(netId) ?: return
        if (removed.temporarySource != null) onTemporaryReleased(netId)
    }

    /** 已登记且仍存在于系统列表中的同 SSID netId。 */
    @Synchronized
    fun ownedIds(
        binding: String?,
        ssid: String,
        present: List<SavedWifiNetwork>,
    ): Set<Int> {
        val target = binding?.trim()?.takeIf { it.isNotEmpty() } ?: return emptySet()
        pruneInvalid(present)
        return entries.values
            .filter { it.identity.targetBinding == target && it.identity.ssid == ssid }
            .mapTo(LinkedHashSet()) { it.netId }
    }

    /**
     * 同 SSID 但身份不同的已登记配置；同时丢弃已不在系统列表里的旧登记。
     * 身份字段未知时 [WifiNetworkIdentity.sameNetworkAs] 视为同一网络，不会误删。
     */
    @Synchronized
    fun staleFor(
        identity: WifiNetworkIdentity,
        present: List<SavedWifiNetwork>,
    ): List<Int> {
        pruneInvalid(present)
        return entries.values
            .filter {
                // 只清理同一已确认车机绑定；任一端未知都不猜、不删。
                it.identity.targetBinding != null &&
                    it.identity.targetBinding == identity.targetBinding &&
                    it.identity.ssid == identity.ssid &&
                    !it.identity.sameNetworkAs(identity)
            }.map { it.netId }
    }

    /** list→forget 复核：候选 netId 仍必须是同一 SSID/安全类型 的已登记配置。 */
    @Synchronized
    fun stillOwned(
        netId: Int,
        present: List<SavedWifiNetwork>,
    ): Boolean = entries[netId]?.securityUnchanged(present) == true

    /** 会话末清理：只返回仍存在且本进程登记过的 netId；不按 SSID 猜。 */
    @Synchronized
    fun presentOwnedIds(present: List<SavedWifiNetwork>): Set<Int> {
        pruneInvalid(present)
        return entries.values.filter { it.sessionEndCleanup }.mapTo(LinkedHashSet()) { it.netId }
    }

    @Synchronized
    fun clear() {
        val temporaryIds = entries.values.filter { it.temporarySource != null }.map { it.netId }
        entries.clear()
        temporaryIds.forEach(onTemporaryReleased)
    }
}
