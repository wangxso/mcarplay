package com.mcarplay.app.shizuku

/**
 * 临时静默 Wi-Fi 的服务端核心（与 Android Service 外壳解耦，JVM 单测可完整覆盖
 * 输入校验、所有权、回滚、allowAutojoin 回读与拒绝未知 forget）。
 *
 * 所有会改变系统配置的外部副作用都经过 [TemporaryWifiReflectiveGateway]；
 * 本类只在短临界区内维护内存所有权表，不在调用外部方法时持有锁。
 */
internal class TemporaryWifiServiceCore(
    private val gateway: TemporaryWifiReflectiveGateway,
    private val configFactory: (String, String, Int, Int) -> Any?,
    private val readField: (Any, String) -> Any?,
    private val writeField: (Any, String, Any) -> Boolean,
    private val uidProvider: () -> Int,
    private val log: (String) -> Unit,
) {
    private val stateLock = Any()

    /** 本服务实际创建且尚未成功 forget 的临时配置：netId -> 目标 SSID。 */
    private val ownedNetIds = LinkedHashMap<Int, String>()

    fun connectTemporaryWifi(
        wifiManagerProvider: () -> Any?,
        ssid: String?,
        passphrase: String?,
        securityType: Int,
        channel: Int,
    ): String {
        val validationError = TemporaryWifiProtocol.validateJoinInput(ssid, passphrase, securityType, channel)
        if (validationError != null) {
            log("temporary wifi: rejected input reason=$validationError")
            return TemporaryWifiProtocol.encodeUnavailable(validationError)
        }
        val targetSsid = ssid!!
        val wifiManager =
            wifiManagerProvider()
                ?: run {
                    log("temporary wifi: shell WifiManager unavailable")
                    return TemporaryWifiProtocol.encodeUnavailable("shell_wifi_manager_unavailable")
                }
        val configured =
            gateway.readPrivilegedConfiguredNetworks(wifiManager)
                ?: run {
                    log("temporary wifi: getPrivilegedConfiguredNetworks unavailable")
                    return TemporaryWifiProtocol.encodeUnavailable("configured_networks_unavailable")
                }
        val candidates = configured.mapIndexed { index, config -> candidateOf(index, config) }

        // 识别并清理本服务此前失败回滚遗留的同 SSID 临时配置：它绝不能被当作「用户保存网络」。
        var usableCandidates = candidates
        val ownedLeftovers =
            candidates.filter { candidate ->
                isOwned(candidate.netId) &&
                    TemporaryWifiProtocol.configSsidEquals(candidate.ssid, targetSsid)
            }
        for (leftover in ownedLeftovers) {
            val netId = leftover.netId!!
            log("temporary wifi: recognized leftover service-owned config netId=$netId — cleaning before join")
            if (gateway.forgetNetwork(wifiManager, netId)) {
                forgetOwned(netId)
                usableCandidates = usableCandidates.filterNot { it.netId == netId }
                log("temporary wifi: cleaned leftover service-owned config netId=$netId")
            } else {
                log("temporary wifi: leftover cleanup failed netId=$netId")
                return TemporaryWifiProtocol.encodeUnavailable("leftover_cleanup_failed", cleanupNetId = netId)
            }
        }

        val decision = TemporaryWifiProtocol.classifyExistingWifiConfigs(targetSsid, usableCandidates)
        if (decision.ignoredSuggestionBacked > 0 || decision.ignoredSpecifierBacked > 0) {
            log(
                "temporary wifi: ignoring non-user same-SSID config(s) " +
                    "fromSuggestion=${decision.ignoredSuggestionBacked} " +
                    "fromSpecifier=${decision.ignoredSpecifierBacked} (not treated as user-saved)",
            )
        }
        val existing = decision.userSaved
        if (existing != null) {
            val netId = existing.netId
            if (netId == null || netId < 0) {
                log("temporary wifi: existing same-SSID config has invalid netId")
                return TemporaryWifiProtocol.encodeUnavailable("existing_config_invalid")
            }
            // 手机流量优先：只返回 existing，绝不调用系统级 connect(int) 把用户已保存热点提升为系统默认路由。
            // 上层只会在当前已连在该热点时沿现有绑定路径处理，否则回退默认手机流量流程。
            log(
                "temporary wifi: existing user-saved config netId=$netId noInternetAccessExpected=${existing.noInternetAccessExpected} " +
                    "allowAutojoin=${existing.allowAutojoin} (left unchanged, not owned, no system connect)",
            )
            return TemporaryWifiProtocol.encodeExisting(netId, existing.noInternetAccessExpected)
        }

        val preExistingAllNetIds = TemporaryWifiProtocol.preExistingNetIds(usableCandidates)
        // channel 仅用于诊断日志；WifiConfiguration 没有稳定可用的公开 STA 频段字段，
        // 实际频段由上层绑定后 matchesReceiverBand 核验，错频段临时配置会被立即清理并回退。
        val config =
            configFactory(targetSsid, passphrase.orEmpty(), securityType, channel)
                ?: return TemporaryWifiProtocol.encodeUnavailable("config_build_failed")
        val allowAutojoinFieldSet = writeField(config, "allowAutojoin", false)
        val noInternetFieldSet = writeField(config, "noInternetAccessExpected", false)
        if (!allowAutojoinFieldSet) log("temporary wifi: allowAutojoin field not writable (will verify via method/readback)")
        if (!noInternetFieldSet) log("temporary wifi: noInternetAccessExpected field not writable")

        // add 前 fail-fast 确认 connect / forget / allowAutojoin 能力，避免创建含凭据配置后才发现无法清理。
        if (!gateway.hasConnectMethod(wifiManager, config)) {
            log("temporary wifi: connect method unavailable before add")
            return TemporaryWifiProtocol.encodeUnavailable("connect_method_unavailable")
        }
        if (!gateway.hasForgetMethod(wifiManager)) {
            log("temporary wifi: forget method unavailable before add")
            return TemporaryWifiProtocol.encodeUnavailable("forget_method_unavailable")
        }
        if (!gateway.hasAllowAutojoinMethod(wifiManager)) {
            log("temporary wifi: allowAutojoin method unavailable before add")
            return TemporaryWifiProtocol.encodeUnavailable("allow_autojoin_method_unavailable")
        }

        val netId =
            gateway.addNetwork(wifiManager, config, uidProvider())
                ?: return TemporaryWifiProtocol.encodeUnavailable("add_network_failed")
        if (!TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(netId, preExistingAllNetIds)) {
            log("temporary wifi: addNetworkPrivileged returned pre-existing netId=$netId — refusing ownership (not forgotten)")
            return TemporaryWifiProtocol.encodeUnavailable("existing_net_id_collision")
        }

        // 若可读，确认返回 netId 确实存在且不是 suggestion/specifier 框架条目，再登记服务所有权。
        val afterAdd = gateway.readPrivilegedConfiguredNetworks(wifiManager)
        if (afterAdd != null) {
            val addedConfig = afterAdd.firstOrNull { candidateNetId(it) == netId }
            if (addedConfig == null) {
                log("temporary wifi: created config not observable netId=$netId")
                return failAndRollback(wifiManager, netId, targetSsid, "created_config_unobservable", failed = false)
            }
            if (readBoolean(addedConfig, "fromWifiNetworkSuggestion") || readBoolean(addedConfig, "fromWifiNetworkSpecifier")) {
                log("temporary wifi: returned netId=$netId is suggestion/specifier-backed — refusing ownership (not forgotten)")
                return TemporaryWifiProtocol.encodeUnavailable("created_config_not_owned")
            }
        }
        rememberOwned(netId, targetSsid)

        if (!gateway.setAllowAutojoin(wifiManager, netId, false)) {
            log("temporary wifi: allowAutojoin method call failed netId=$netId")
            return failAndRollback(wifiManager, netId, targetSsid, "allow_autojoin_failed", failed = false)
        }
        if (!verifyAllowAutojoin(wifiManager, netId)) {
            return failAndRollback(wifiManager, netId, targetSsid, "allow_autojoin_unverified", failed = false)
        }
        val connected = gateway.connectNetwork(wifiManager, netId, config)
        if (!connected.ok) {
            log("temporary wifi: connect failed netId=$netId reason=${connected.reason}")
            return failAndRollback(wifiManager, netId, targetSsid, "connect_${connected.reason}", failed = true)
        }
        // connect 可能触发框架重新读取/规范化配置：成功后再关一次并回读确认。
        if (!gateway.setAllowAutojoin(wifiManager, netId, false)) {
            log("temporary wifi: post-connect allowAutojoin method call failed netId=$netId")
            return failAndRollback(wifiManager, netId, targetSsid, "allow_autojoin_failed", failed = false)
        }
        if (!verifyAllowAutojoin(wifiManager, netId)) {
            return failAndRollback(wifiManager, netId, targetSsid, "allow_autojoin_unverified", failed = false)
        }
        // 只有上述回读确认成功后才记录 allowAutojoin=false 成功日志。
        log(
            "temporary wifi: created netId=$netId channel=$channel hiddenSSID=true " +
                "noInternetAccessExpected=false(field=$noInternetFieldSet) " +
                "allowAutojoin=false(field=$allowAutojoinFieldSet method=true verified=true)",
        )
        return TemporaryWifiProtocol.encodeCreated(netId)
    }

    fun forgetTemporaryWifi(
        wifiManagerProvider: () -> Any?,
        netId: Int,
    ): Int {
        if (netId < 0) return TemporaryWifiProtocol.FORGET_NOT_OWNED
        val expectedSsid =
            synchronized(stateLock) {
                ownedNetIds[netId]
                    ?: run {
                        log("temporary wifi: refuse forget unknown netId=$netId (not created by this service)")
                        return TemporaryWifiProtocol.FORGET_NOT_OWNED
                    }
            }
        val wifiManager =
            wifiManagerProvider()
                ?: run {
                    log("temporary wifi: shell WifiManager unavailable for forget netId=$netId")
                    return TemporaryWifiProtocol.FORGET_UNAVAILABLE
                }
        val configured =
            gateway.readPrivilegedConfiguredNetworks(wifiManager)
                ?: run {
                    log("temporary wifi: forget netId=$netId configured networks unavailable")
                    return TemporaryWifiProtocol.FORGET_UNAVAILABLE
                }
        val current = configured.firstOrNull { candidateNetId(it) == netId }
        if (current == null) {
            forgetOwned(netId)
            log("temporary wifi: forget netId=$netId config already absent — cleared stale ownership")
            return TemporaryWifiProtocol.FORGET_OK
        }
        val currentSsid = readConfigSsid(current)
        if (currentSsid == null) {
            // 部分 ROM 的 getPrivilegedConfiguredNetworks() 可能读不到 SSID：无法确认归属，
            // 不能当作「已被用户复用」清除所有权或拒绝，保留所有权返回不可用等待重试/上层兜底。
            log("temporary wifi: forget netId=$netId configured SSID unreadable — keep ownership for retry")
            return TemporaryWifiProtocol.FORGET_UNAVAILABLE
        }
        if (!TemporaryWifiProtocol.configSsidEquals(currentSsid, expectedSsid)) {
            // netId 已被用户删除/复用为其它配置：拒绝误删，并清除陈旧所有权。
            forgetOwned(netId)
            log("temporary wifi: refuse forget netId=$netId because configured SSID no longer matches owned — cleared ownership")
            return TemporaryWifiProtocol.FORGET_NOT_OWNED
        }
        if (!gateway.forgetNetwork(wifiManager, netId)) {
            log("temporary wifi: forget failed netId=$netId")
            return TemporaryWifiProtocol.FORGET_UNAVAILABLE
        }
        synchronized(stateLock) { ownedNetIds.remove(netId) }
        log("temporary wifi: forgot service-owned netId=$netId")
        return TemporaryWifiProtocol.FORGET_OK
    }

    /** 仅用于测试确认服务所有权状态；生产代码不要依赖此快照。 */
    internal fun ownedNetIdsForTest(): Set<Int> = synchronized(stateLock) { ownedNetIds.keys.toSet() }

    private fun candidateOf(
        index: Int,
        config: Any,
    ): ExistingWifiConfigCandidate =
        ExistingWifiConfigCandidate(
            slotIndex = index,
            ssid = readConfigSsid(config),
            netId = candidateNetId(config),
            noInternetAccessExpected = readBoolean(config, "noInternetAccessExpected"),
            allowAutojoin = (readField(config, "allowAutojoin") as? Boolean) ?: true,
            fromWifiNetworkSuggestion = readBoolean(config, "fromWifiNetworkSuggestion"),
            fromWifiNetworkSpecifier = readBoolean(config, "fromWifiNetworkSpecifier"),
        )

    private fun candidateNetId(config: Any): Int? = (readField(config, "networkId") as? Number)?.toInt()

    private fun readBoolean(
        config: Any,
        name: String,
    ): Boolean = readField(config, name) as? Boolean ?: false

    private fun readConfigSsid(config: Any): String? {
        (readField(config, "SSID") as? String)?.takeIf { it.isNotBlank() }?.let { return it }
        readField(config, "wifiSsid")?.let { value ->
            val text = if (value is String) value else runCatching { value.toString() }.getOrNull()
            text?.takeIf { it.isNotBlank() }?.let { return it }
        }
        // 兼容不同 API/ROM：WifiConfiguration 暴露 getSsid()/getSSID() 或 WifiSsid 对象。
        // 注意 getSSID() 可能返回空串而 getSsid() 才是有效值，需遍历候选方法直到拿到非空值。
        val methods =
            runCatching {
                config.javaClass.methods.filter { method ->
                    method.parameterTypes.isEmpty() &&
                        method.name in setOf("getSSID", "getSsid", "getWifiSsid")
                }
            }.getOrDefault(emptyList())
        for (method in methods) {
            val value = runCatching { method.invoke(config) }.getOrNull()
            val text = if (value is String) value else runCatching { value?.toString() }.getOrNull()
            text?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun verifyAllowAutojoin(
        wifiManager: Any,
        netId: Int,
    ): Boolean {
        val configured =
            gateway.readPrivilegedConfiguredNetworks(wifiManager)
                ?: run {
                    log("temporary wifi: allowAutojoin readback unavailable netId=$netId")
                    return false
                }
        val entry = configured.firstOrNull { candidateNetId(it) == netId }
        if (entry == null) {
            log("temporary wifi: allowAutojoin readback missing netId=$netId")
            return false
        }
        val persisted = readField(entry, "allowAutojoin") as? Boolean
        if (persisted != false) {
            log("temporary wifi: allowAutojoin readback unverified netId=$netId persisted=${persisted ?: "unknown"}")
            return false
        }
        return true
    }

    private fun failAndRollback(
        wifiManager: Any,
        netId: Int,
        ssid: String,
        reason: String,
        failed: Boolean,
    ): String {
        rememberOwned(netId, ssid)
        val forgotten = gateway.forgetNetwork(wifiManager, netId)
        if (forgotten) {
            forgetOwned(netId)
            log("temporary wifi: rolled back temporary config netId=$netId reason=$reason")
            return if (failed) {
                TemporaryWifiProtocol.encodeFailed(reason)
            } else {
                TemporaryWifiProtocol.encodeUnavailable(reason)
            }
        }
        log("temporary wifi: rollback forget failed netId=$netId reason=$reason — returning cleanupNetId to caller")
        return if (failed) {
            TemporaryWifiProtocol.encodeFailed(reason, cleanupNetId = netId)
        } else {
            TemporaryWifiProtocol.encodeUnavailable(reason, cleanupNetId = netId)
        }
    }

    private fun isOwned(netId: Int?): Boolean {
        if (netId == null || netId < 0) return false
        return synchronized(stateLock) { ownedNetIds.containsKey(netId) }
    }

    private fun rememberOwned(
        netId: Int,
        ssid: String,
    ) {
        synchronized(stateLock) {
            ownedNetIds[netId] = ssid
        }
    }

    private fun forgetOwned(netId: Int) {
        synchronized(stateLock) { ownedNetIds.remove(netId) }
    }
}

internal fun readReflectiveField(
    instance: Any,
    name: String,
): Any? {
    var cls: Class<*>? = instance.javaClass
    while (cls != null) {
        val field = runCatching { cls.getDeclaredField(name) }.getOrNull()
        if (field != null) {
            return runCatching {
                field.isAccessible = true
                field.get(instance)
            }.getOrNull()
        }
        cls = cls.superclass
    }
    return null
}

internal fun writeReflectiveField(
    instance: Any,
    name: String,
    value: Any,
): Boolean {
    var cls: Class<*>? = instance.javaClass
    while (cls != null) {
        val field = runCatching { cls.getDeclaredField(name) }.getOrNull()
        if (field != null) {
            return runCatching {
                field.isAccessible = true
                field.set(instance, value)
            }.isSuccess
        }
        cls = cls.superclass
    }
    return false
}
