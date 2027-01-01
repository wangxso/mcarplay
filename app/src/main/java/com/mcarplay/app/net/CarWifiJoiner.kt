package com.mcarplay.app.net

import androidx.annotation.StringRes
import com.mcarplay.app.R
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.WIFI_CHANNEL_MAX
import com.mcarplay.app.iap2.WifiBindingMatch
import com.mcarplay.app.iap2.WifiCredentialSource
import com.mcarplay.app.iap2.WifiHandoffAction
import com.mcarplay.app.iap2.WifiHandoffPolicy
import com.mcarplay.app.iap2.WifiNetworkIdentity
import com.mcarplay.app.iap2.WifiNetworkIdentityDigest
import com.mcarplay.app.iap2.wifiNetworkIdentity
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [CarWifiJoiner] 向编排层输出阶段提示与惰性 Snackbar 提示的窄 UI 端口。
 *
 * `phase` 同步更新阶段副标题；`hint` 保持 `() -> String` 惰性传递，不提前求值。
 */
internal interface CarWifiUiPort {
    fun phase(hint: String?)

    fun hint(message: () -> String)
}

/**
 * [CarWifiJoiner] 发起两按钮确认弹窗的中性文案数据，由编排层转换为 `DialogSpec` 并接入单飞代理。
 */
internal data class CarWifiDialogPrompt(
    val title: String,
    val message: String,
    val positive: String,
    val negative: String,
)

internal enum class WifiPromptAnswer {
    POSITIVE,
    NEGATIVE,
    DISMISSED,
    ;

    companion object {
        fun fromButton(choice: Boolean?): WifiPromptAnswer? =
            when (choice) {
                true -> POSITIVE
                false -> NEGATIVE
                null -> null
            }
    }
}

/**
 * `cmd wifi` shell 命令执行结果的中性视图。
 */
internal data class CarWifiShellResult(
    val exitCode: Int,
    val output: String,
) {
    val ok: Boolean get() = exitCode == 0
}

/**
 * [CarWifiJoiner] 执行 `cmd wifi` 命令的窄端口。
 */
internal fun interface CarWifiShellPort {
    fun exec(
        command: String,
        timeoutMs: Long,
    ): CarWifiShellResult
}

/**
 * 互联网网络路由偏好的引擎层中性表示（避免 `net/` 反向依赖 `settings/`）。
 */
internal enum class CarWifiInternetPreference {
    AUTO,
    PHONE,
    CAR,
}

internal enum class EarlyWifiJoinResult {
    JOINED,
    RETRYABLE_FAILURE,
    STOPPED,
}

/**
 * 手机流量优先模式下，系统可能因为已连上另一张 validated Wi-Fi 而不采纳本地车机热点建议。
 * 仅在能确认当前 SSID 确实是另一张网络、Shizuku 可用且本次连接尚未询问过时，才提示用户
 * 临时断开它；不猜测不可读的 SSID，也不重复弹窗。
 */
internal fun shouldOfferDisconnectOtherWifi(
    phoneMode: Boolean,
    shellReady: Boolean,
    targetSsid: String,
    liveSsid: String?,
    alreadyPrompted: Boolean,
): Boolean =
    phoneMode &&
        shellReady &&
        !alreadyPrompted &&
        liveSsid != null &&
        !WifiIdentity.matches(targetSsid, liveSsid)

/** 没有 Shizuku 时无法执行 `cmd wifi`，只能提示用户到系统 WLAN 手动断开/切换。 */
internal fun shouldOfferManualWifiSwitch(
    shellReady: Boolean,
    targetSsid: String,
    liveSsid: String?,
    alreadyPrompted: Boolean,
): Boolean =
    !shellReady &&
        !alreadyPrompted &&
        liveSsid != null &&
        !WifiIdentity.matches(targetSsid, liveSsid)

/** 端点网络分派的凭据来源（与 `WifiCredentialSource` 一一映射，net 不反向依赖 iap2）。 */
internal enum class CarWifiHandoffSource {
    ACCESSORY,
    KNOWN_SSID,
    CURRENT_NETWORK,
    NONE,
}

/** 等待已知/手动 SSID 时，上层消费晚到完整 0x4301 的窄端口。 */
internal interface CarWifiPendingEndpointPort {
    /** 等待轮询中发现完整 0x4301：先执行 [onClaimed] 记录原等待日志，再接替本轮连接并返回 true。 */
    fun tryContinueDuringWait(onClaimed: () -> Unit): Boolean

    /** 超时前最后一次发现完整 0x4301：先执行 [onClaimed] 记录原等待日志，再接替本轮连接并返回 true。 */
    fun tryContinueBeforeTimeout(onClaimed: () -> Unit): Boolean
}

/**
 * 端点交接的网络分派输入。
 *
 * scope、交接归属、端点对象与配对/推流续体仍由上层闭包持有；joiner 只读取中性来源、
 * 目标是否当前轮次、邀请新鲜度与缓存快照，再执行八个网络动作。
 */
internal class CarWifiHandoffRequest<N : Any>(
    val sourceLabel: String,
    val source: CarWifiHandoffSource,
    val ssid: String,
    val accessoryWifi: Iap2SenderSession.WifiConfiguration?,
    val cachedWifi: Iap2SenderSession.WifiConfiguration?,
    /** C2-3：缓存与本轮端点已知身份冲突；旧调用默认 false。 */
    val staleCachedCredentials: Boolean = false,
    /** C2-3：本轮目标车机绑定（未知 = null）；旧调用默认 null。 */
    val targetBinding: String? = null,
    /** C2-3：同一 binding+SSID 的端点 UUID/publicKey 指纹已变化。 */
    val endpointChanged: Boolean = false,
    /** C2-3：本轮端点 UUID/publicKey 加盐指纹，用于 bound identity。 */
    val endpointFingerprint: String? = null,
    /** C2-3：BIND 路径可用的本轮目标 security/channel（未知为 null）。 */
    val targetSecurityType: Int? = null,
    val targetChannel: Int? = null,
    /** C2-3：成功绑定后的上层通知（例如记录端点指纹），不改变原 continueWithNetwork 接线。 */
    val onBound: (() -> Unit)? = null,
    val verifiedCurrentNetwork: N?,
    val currentConfirmation: WifiConfirmation<N>? = null,
    val replacementGeneration: Long? = null,
    val requireCurrentBinding: Boolean,
    val pendingEndpoint: CarWifiPendingEndpointPort?,
    val targetCurrent: () -> Boolean,
    val scopeActive: () -> Boolean,
    val retryCancelled: () -> Boolean,
    val manualConnection: () -> Boolean = { false },
    val handoffCancelled: () -> Boolean,
    val freshInvite: () -> Boolean,
    val continueWithNetwork: (Boolean) -> Unit,
    val releaseHandoff: () -> Unit,
    val clearCachedCredentials: () -> Unit,
    val inviteNetwork: () -> N? = { null },
    val sleep: ((Long) -> Unit)? = null,
    val awaitLatch: ((CountDownLatch, Long) -> Boolean)? = null,
    val detached: (() -> Boolean)? = null,
    val earlyJoin: CompletableFuture<EarlyWifiJoinResult>? = null,
    val reserveJoin: (
        CompletableFuture<EarlyWifiJoinResult>,
        CompletableFuture<EarlyWifiJoinResult>?,
    ) -> CompletableFuture<EarlyWifiJoinResult> = { proposed, _ -> proposed },
)

/**
 * 车机热点四条凭据入网路径（静默 shell、应用专属网络 specifier、旧安全类型 legacy、手动 WLAN 指引）
 * 与手机流量优先失败引导（Phase 2c-2）。
 *
 * 严格保持原有锁（注入同一 `wifiHandoffGuard.lock`）、后台任务名、超时轮询边界、取消分层与全部日志模板。
 */
internal class CarWifiJoiner<N : Any, T : Any>(
    private val link: () -> CarWifiLink<N>?,
    private val state: CarWifiState,
    bindingLock: Any,
    private val globalCancelled: () -> Boolean,
    private val ui: CarWifiUiPort,
    private val text: (Int, Array<out Any>) -> String,
    private val askChoice: (CarWifiDialogPrompt, T?, () -> Boolean, (CountDownLatch, Long) -> Boolean) -> WifiPromptAnswer?,
    private val captureToken: () -> T?,
    private val matchesToken: (T, N?, String?) -> Boolean,
    private val shellReady: () -> Boolean,
    private val shell: CarWifiShellPort,
    private val readPreference: () -> CarWifiInternetPreference,
    private val effectivePreference: (CarWifiInternetPreference) -> CarWifiInternetPreference = { preference -> preference },
    private val useSystemWifi: (CarWifiInternetPreference, Boolean) -> Boolean = { preference, shizukuReady ->
        preference == CarWifiInternetPreference.CAR && shizukuReady
    },
    private val allowExistingSystemWifi: (CarWifiInternetPreference, Boolean) -> Boolean = { preference, _ ->
        preference == CarWifiInternetPreference.CAR
    },
    private val allowSystemFallback: (CarWifiInternetPreference, Boolean) -> Boolean = { preference, shizukuReady ->
        preference == CarWifiInternetPreference.CAR && shizukuReady
    },
    private val bindVerifiedAndRegister: (String, N?, () -> Boolean, N?) -> Boolean,
    private val verifiedNetworkFor: (String) -> N?,
    private val reannounce: (String, Boolean, N?) -> Unit,
    private val background: (String, () -> Unit) -> Unit,
    private val uptimeMillis: () -> Long,
    private val sleep: (Long) -> Unit,
    private val awaitLatch: (CountDownLatch, Long) -> Boolean = { latch, ms -> latch.await(ms, TimeUnit.MILLISECONDS) },
    private val openWlanSettings: () -> Unit,
    private val openWifiIdentitySettings: () -> Unit = {},
    private val copyHotspotPsk: (String) -> Unit,
    private val userChoicePending: (Long) -> Boolean = { false },
    private val log: (String) -> Unit,
    private val invitedWifiLabel: String,
    private val useTemporarySilentWifi: (CarWifiInternetPreference, Boolean) -> Boolean = { _, _ -> false },
    private val temporaryWifiJoin: (String, String, Int, Int) -> CarWifiTemporaryJoinResult = { _, _, _, _ ->
        CarWifiTemporaryJoinResult.Unavailable("not_configured")
    },
    private val temporaryWifiForget: (Int) -> CarWifiTemporaryForgetResult = { CarWifiTemporaryForgetResult.UNAVAILABLE },
    /** 临时配置的清理/登记结束（cmd 清理成功或明确拒绝放弃）后释放 Shizuku 侧实例 token 跟踪。 */
    private val releaseTemporaryWifiTracking: (Int) -> Unit = {},
    private val bindVerifiedWithKeepAlive: (
        String,
        N?,
        () -> Boolean,
        N?,
    ) -> Boolean = { ssid, verifiedNetwork, isCancelled, requiredCurrent ->
        bindVerifiedAndRegister(ssid, verifiedNetwork, isCancelled, requiredCurrent)
    },
    private val supportsHiddenSsidCommand: () -> Boolean = {
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
    },
    /** 手动车型预设（锋兰达 2024）要求长名热点按 WPA3-SAE 入网。 */
    private val forceWpa3LongName: () -> Boolean = { false },
) {
    private val wifiBindLock: Any = bindingLock
    private var disconnectOtherWifiPrompted = false
    private var manualWifiSwitchPrompted = false

    /** C2-3 身份实验的每进程盐与 App 自建网络 netId 登记；默认关闭时不使用。 */
    private val identityDigest = WifiNetworkIdentityDigest.shared
    private val ownedNetworks = WifiOwnedNetworks(onTemporaryReleased = { netId -> releaseTemporaryWifiTracking(netId) })
    private val sessionEndCleanupStarted = AtomicBoolean(false)

    /** 最近一次成功绑定的车机 binding 与完整身份；只用于 C2-3 实验，未知时不猜。 */
    @Volatile
    private var lastBoundBinding: String? = null

    @Volatile
    private var lastBoundIdentity: WifiNetworkIdentity? = null

    /** autoJoinCarWifi 的调用方 binding 在当前线程内透传，避免为单一路径扩大公开签名。 */
    private val pendingTargetBinding = ThreadLocal<String?>()

    private val pendingForceRejoin = ThreadLocal<Boolean>()
    private val pendingEndpointFingerprint = ThreadLocal<String?>()
    private val activeForceRejoin = ThreadLocal<Boolean>()
    private val activeEndpointFingerprint = ThreadLocal<String?>()

    private val wifiConnector: CarWifiLink<N>?
        get() = link()

    /** 入网轮次代次：新邀请/新轮次抢占旧等待，避免旧轮次占锁或迟到释放新绑定的网络。 */
    private val joinRounds = WifiJoinRoundGate()

    fun currentJoinGeneration(): Long = joinRounds.current()?.generation ?: 0L

    private val threadJoinRound = ThreadLocal<WifiJoinRound?>()

    private inline fun <R> withJoinRound(
        round: WifiJoinRound,
        block: () -> R,
    ): R {
        val previous = threadJoinRound.get()
        threadJoinRound.set(round)
        try {
            return block()
        } finally {
            if (previous == null) threadJoinRound.remove() else threadJoinRound.set(previous)
        }
    }

    /** 当前线程已有轮次（即使已被抢占）直接复用；只有完全没有轮次时才允许创建新 generation。 */
    private inline fun <R> asJoinRound(
        callerCancelled: () -> Boolean = { false },
        block: (WifiJoinRound) -> R,
    ): R {
        val existing = threadJoinRound.get()
        if (existing != null) return block(existing)
        val round =
            if (callerCancelled()) {
                WifiJoinRound(-1L).also { it.cancel() }
            } else {
                joinRounds.begin()
            }
        return withJoinRound(round) { block(round) }
    }

    /**
     * 后台/入口线程没有继承调用方 ThreadLocal 时，在调用点解析轮次：
     * 当前线程有轮次就复用（含已取消 token），调用方已取消则用不触碰全局 gate 的取消 token，
     * 只有活跃的新入口才发布新 generation。
     */
    private fun roundForEntry(callerCancelled: () -> Boolean): WifiJoinRound =
        threadJoinRound.get()
            ?: if (callerCancelled()) {
                WifiJoinRound(-1L).also { it.cancel() }
            } else {
                joinRounds.begin()
            }

    private val connectCancelled: Boolean
        get() = globalCancelled()

    private var boundCarSsid: String?
        get() = state.boundCarSsid
        set(value) {
            state.boundCarSsid = value
        }

    private val forgetPromptHandled: MutableSet<String>
        get() = state.forgetPromptHandled

    private var shellFallbackCleanupSsid: String?
        get() = state.shellFallbackCleanupSsid
        set(value) {
            state.shellFallbackCleanupSsid = value
        }

    private fun appendLog(message: String) = log(message)

    private fun t(
        @StringRes id: Int,
        vararg args: Any,
    ): String = text(id, args)

    private fun currentNetworkToken(): T? = captureToken()

    @Volatile
    private var identityMode: Boolean = CompatibilityPrefs.credentialIdentityRuntime

    @Volatile
    private var identityRevision: Long = CompatibilityPrefs.credentialIdentityRevision

    private fun identityRotationEnabled(): Boolean {
        val current = CompatibilityPrefs.credentialIdentityRuntime
        val revision = CompatibilityPrefs.credentialIdentityRevision
        if (current != identityMode || revision != identityRevision) {
            identityMode = current
            identityRevision = revision
            lastBoundBinding = null
            lastBoundIdentity = null
        }
        return current
    }

    private fun targetBindingOf(
        wifi: Iap2SenderSession.WifiConfiguration,
        targetBinding: String? = null,
    ): String? =
        targetBinding?.trim()?.takeIf { it.isNotEmpty() }
            ?: wifi.observation
                ?.binding
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: pendingTargetBinding.get()?.trim()?.takeIf { it.isNotEmpty() }

    private fun wifiIdentityOf(
        wifi: Iap2SenderSession.WifiConfiguration,
        targetBinding: String? = null,
        endpointFingerprint: String? = null,
    ): WifiNetworkIdentity? =
        wifiNetworkIdentity(
            targetBindingOf(wifi, targetBinding),
            wifi,
            identityDigest,
            endpointFingerprint ?: pendingEndpointFingerprint.get(),
        )

    private fun rememberBoundBinding(binding: String?) {
        if (!identityRotationEnabled()) return
        binding?.trim()?.takeIf { it.isNotEmpty() }?.let { lastBoundBinding = it }
    }

    private fun rememberBoundIdentity(
        wifi: Iap2SenderSession.WifiConfiguration,
        targetBinding: String? = null,
        endpointFingerprint: String? = null,
    ) {
        if (!identityRotationEnabled()) return
        wifiIdentityOf(wifi, targetBinding, endpointFingerprint)?.let {
            lastBoundIdentity = it
            rememberBoundBinding(it.targetBinding)
        }
    }

    private fun bindingMatch(targetBinding: String?): WifiBindingMatch {
        if (!identityRotationEnabled()) return WifiBindingMatch.MATCH
        val target = targetBinding?.trim()?.takeIf { it.isNotEmpty() }
        val bound = lastBoundBinding
        return when {
            target == null || bound == null -> WifiBindingMatch.UNKNOWN
            target == bound -> WifiBindingMatch.MATCH
            else -> WifiBindingMatch.DIFFERENT
        }
    }

    /** 直接绑定已有 currentNetwork 前必须同时通过 binding 与实时 security/channel 核对。 */
    private fun boundIdentityConflict(
        wifi: Iap2SenderSession.WifiConfiguration,
        targetBinding: String? = null,
        isCancelled: () -> Boolean = { false },
        endpointFingerprint: String? = null,
        includePendingForce: Boolean = true,
    ): Boolean {
        if (!identityRotationEnabled() || isCancelled()) return false
        if (includePendingForce && pendingForceRejoin.get() == true) return true
        if (bindingMatch(targetBindingOf(wifi, targetBinding)) != WifiBindingMatch.MATCH) return true
        val targetIdentity = wifiIdentityOf(wifi, targetBinding, endpointFingerprint) ?: return true
        val boundIdentity = lastBoundIdentity ?: return true
        if (!targetIdentity.sameNetworkAs(boundIdentity)) return true
        return liveIdentityConflicts(wifi, isCancelled)
    }

    /**
     * C2-3：入网前只清理本进程登记、且同一 SSID 下身份已变化的 App 自建系统配置。
     *
     * 返回清理前的系统已保存网络快照供新建登记使用；无 Shizuku、读不到列表或身份不完整时
     * 返回 null 并继续入网——宁可不清理，也不按 SSID 猜测所有权。
     */
    private fun prepareOwnedNetworkForJoin(
        wifi: Iap2SenderSession.WifiConfiguration,
        targetBinding: String? = null,
        isCancelled: () -> Boolean,
        endpointFingerprint: String? = null,
    ): List<SavedWifiNetwork>? {
        if (!identityRotationEnabled()) return null
        if (!shellWifiReady()) {
            appendLog("WIFI: [身份] 无 Shizuku——跳过 App 自建网络身份清理（缓存/提示路径不受影响）")
            return null
        }
        if (isCancelled()) return null
        val present = savedNetworksForIdentity() ?: return null
        if (isCancelled()) return present
        val identity = wifiIdentityOf(wifi, targetBinding, endpointFingerprint) ?: return present
        val stale = ownedNetworks.staleFor(identity, present)
        if (stale.isEmpty()) return present
        appendLog("WIFI: [身份] 发现 ${stale.size} 个 App 自建的同 SSID 过期配置——只按 netId 清理")
        var cleaned = 0
        val cleanedIds = HashSet<Int>()
        for (netId in stale) {
            if (isCancelled()) break
            val refreshed = savedNetworksForIdentity()
            if (refreshed == null) {
                appendLog("WIFI: [身份] forget 前无法重新读取系统网络——放弃本轮清理")
                break
            }
            if (!ownedNetworks.stillOwned(netId, refreshed)) {
                appendLog("WIFI: [身份] forget 前复核发现 netId 已被用户编辑/复用——跳过")
                continue
            }
            val result = shell.exec("cmd wifi forget-network $netId", 5_000L)
            if (result.ok) {
                ownedNetworks.forget(netId)
                cleanedIds += netId
                cleaned++
            } else {
                appendLog("WIFI: [身份] 清理 App 自建过期网络失败（exit=${result.exitCode}）")
            }
        }
        if (cleaned > 0) appendLog("WIFI: [身份] 已清理 $cleaned 个 App 自建过期网络")
        // 返回清理后的快照：已成功 forget 的旧 netId 不能再作为 beforeSameIds 阻止本轮新登记。
        return present.filterNot { it.netId in cleanedIds }
    }

    /**
     * `connect-network` 成功后登记 netId。只有以下条件全部满足才登记，否则一律不自动删除：
     * 明确成功（调用点）、同一 SSID 在 before 不存在、after 恰好一个新增 netId、所有新增行
     * 的系统 security 与本轮目标一致、binding 已知。before 已有同名配置时视为用户/原地编辑
     * 不可区分，直接放弃该 SSID 的本进程所有权，避免后续删除用户配置。
     *
     * [alsoTrackAtSessionEnd] 为 true 时**不依赖** `compat_credential_identity` 实验：即使没有
     * binding（普通 connect-network 兜底）也按同一 before/after 差集与 security 证据登记
     * 会话末 netId 清理（`WifiOwnedNetworks.recordSessionEnd`）。实验关闭时该登记是
     * `connect-network` 配置唯一的会话末清理来源；证据不足一律放弃。
     */
    private fun recordCreatedNetworks(
        wifi: Iap2SenderSession.WifiConfiguration,
        targetBinding: String? = null,
        before: List<SavedWifiNetwork>?,
        isCancelled: () -> Boolean = { false },
        sessionEndCleanup: Boolean = false,
        endpointFingerprint: String? = null,
        alsoTrackAtSessionEnd: Boolean = false,
    ) {
        if (before == null || isCancelled()) return
        val trackAtSessionEnd = alsoTrackAtSessionEnd || identityRotationEnabled()
        if (!trackAtSessionEnd) return
        val identity = wifiIdentityOf(wifi, targetBinding, endpointFingerprint)
        val binding = identity?.targetBinding
        val beforeSameIds = before.filter { it.ssid == wifi.ssid }.map { it.netId }.distinct()
        if (beforeSameIds.isNotEmpty()) {
            // 同名配置在本轮命令前已存在：可能是用户保存或用户编辑，无法证明新建。
            if (binding != null) {
                ownedNetworks.ownedIds(binding, wifi.ssid, before).forEach { ownedNetworks.forget(it) }
            }
            return
        }
        if (isCancelled()) return
        val after = savedNetworksForIdentity() ?: return
        val beforeIds = before.mapTo(HashSet()) { it.netId }
        val newRows = after.filter { it.netId !in beforeIds && it.ssid == wifi.ssid }
        val newIds = newRows.map { it.netId }.distinct()
        if (newIds.size != 1) {
            if (newIds.size > 1) {
                appendLog("WIFI: [身份] connect-network 后出现 ${newIds.size} 个同名新增配置——不登记所有权，不自动删除")
            }
            return
        }
        val effectiveSecurityType = effectiveSavedSecurityTypeOf(wifi)
        val matchingSecurityRows =
            newRows.filter { WifiSavedNetworks.securityMatches(effectiveSecurityType, it.security) }
        if (matchingSecurityRows.isEmpty()) {
            appendLog("WIFI: [身份] 新增配置的 security 与本轮目标不一致——不登记所有权")
            return
        }
        val securityTokens = matchingSecurityRows.mapTo(LinkedHashSet()) { WifiSavedNetworks.normalizeSecurityToken(it.security) }
        if (binding != null && identity != null) {
            // 同 netId 的多行 WPA2/WPA3 transition 输出按任一兼容行即接受；所有权只记录兼容行，
            // 后续 presentOwnedIds 仍以“任一行匹配已登记 security”复核，不会被多余过渡行丢弃。
            // `alsoTrackAtSessionEnd` 与实验无关：身份完整时同样必须在会话末清理。
            val cleanupAtSessionEnd = sessionEndCleanup || alsoTrackAtSessionEnd
            ownedNetworks.record(newIds.single(), identity, securityTokens, cleanupAtSessionEnd)
            if (cleanupAtSessionEnd) sessionEndCleanupStarted.set(false)
            appendLog("WIFI: [身份] 已登记 1 个 App 自建 Wi-Fi 配置（binding 与 security 已确认）")
        } else if (alsoTrackAtSessionEnd) {
            ownedNetworks.recordSessionEnd(newIds.single(), wifi.ssid, securityTokens)
            appendLog("WIFI: connect-network 已执行（新增系统网络已登记会话末按 netId 清除）")
        }
    }

    /** 实验开启时由 SessionController 走 owned netId 清理；关闭时继续原 SSID 清理。 */
    fun usesOwnedNetworkCleanup(): Boolean = identityRotationEnabled() || ownedNetworks.hasSessionEndCleanup()

    /**
     * 会话末清理本进程确认 owned 的系统配置。只按 netId；无 Shizuku、读不到列表或重启后
     * registry 为空时一律不猜、不删除用户网络。
     *
     * 临时静默入网按登记来源清理：cmd 兜底来源直接 stillOwned 复核后执行 cmd forget；
     * UserService 来源优先经服务 `forget`，服务实例重启（token 变化）时复核 stillOwned 后
     * 允许回退 cmd，同一服务实例明确拒绝未知 netId 时绝不回退 cmd。
     *
     * 注意：所有权表只保存在本进程内存，进程崩溃/被杀后无法恢复待清理 netId；
     * 宁可不删除也不按 SSID 猜测用户配置（见 `WifiOwnedNetworks` KDoc）。
     * 长操作（list/forget/UserService）全部在 `wifiBindLock` 之外执行，锁不覆盖任何等待。
     */
    fun cleanupOwnedNetworksAtSessionEnd() {
        if (!identityRotationEnabled() && !ownedNetworks.hasSessionEndCleanup()) return
        if (!sessionEndCleanupStarted.compareAndSet(false, true)) return
        try {
            if (!shellWifiReady()) {
                appendLog("WIFI: [身份] 无 Shizuku——会话末跳过 owned netId 清理（不猜所有权）")
                return
            }
            val present = savedNetworksForIdentity() ?: return
            val ids = ownedNetworks.presentOwnedIds(present)
            if (ids.isEmpty()) return
            var cleaned = 0
            var cleanedTemporary = 0
            for (id in ids) {
                val refreshed = savedNetworksForIdentity()
                if (refreshed == null) {
                    appendLog("WIFI: [身份] 会话末 forget 前无法重新读取系统网络——保留 owned 状态待重试")
                    break
                }
                if (!ownedNetworks.stillOwned(id, refreshed)) {
                    // 复核失败必须移除旧登记，否则会永久阻塞/反复跳过同一 netId。
                    ownedNetworks.forget(id)
                    appendLog("WIFI: [身份] 会话末 forget 前复核发现 netId 已被用户编辑/复用——移除登记并跳过")
                    continue
                }
                val temporarySource = ownedNetworks.temporarySource(id)
                val temporary = temporarySource != null
                val ok =
                    when (temporarySource) {
                        TemporaryWifiOwnershipSource.CMD ->
                            forgetTemporaryViaCommand(id, sessionEnd = true)

                        TemporaryWifiOwnershipSource.SERVICE ->
                            forgetTemporaryViaServiceOrCommand(id, sessionEnd = true)

                        null -> {
                            val result = shell.exec("cmd wifi forget-network $id", 5_000L)
                            if (!result.ok) {
                                appendLog("WIFI: [身份] 会话末清理 App 自建 Wi-Fi 失败（exit=${result.exitCode}）")
                            }
                            result.ok
                        }
                    }
                if (ok) {
                    ownedNetworks.forget(id)
                    cleaned++
                    if (temporary) cleanedTemporary++
                }
            }
            if (cleaned > 0) {
                if (cleanedTemporary == cleaned) {
                    appendLog("WIFI: [临时静默] 会话末已清理 $cleaned 个本应用创建的临时 Wi-Fi 配置")
                } else {
                    appendLog("WIFI: [身份] 会话末已清理 $cleaned 个本进程创建的 Wi-Fi 配置")
                }
            }
        } finally {
            // 无论成功、失败还是提前返回，本轮结束都复位，允许下一次会话末清理（已删条目不会重复）。
            sessionEndCleanupStarted.set(false)
        }
    }

    /**
     * Service 来源临时配置 forget：UserService 成功即完成；同一实例明确 NOT_OWNED 时拒绝 cmd，
     * 并移除本应用登记避免后续每轮重复清理，同时释放 token 跟踪。
     * 服务实例重启导致其内存 ownedNetIds 丢失时返回 SERVICE_RESTARTED，必须复核 stillOwned 后再回退
     * cmd，避免把 netId 被用户复用后的配置误删；Shizuku 侧保留创建 token 直到 cmd 清理成功后释放，
     * 使 cmd 失败重试仍判为重启而不退化为同实例拒绝。服务不可用（UNAVAILABLE）直接回退 cmd。
     */
    private fun forgetTemporaryViaServiceOrCommand(
        netId: Int,
        sessionEnd: Boolean,
    ): Boolean =
        when (temporaryWifiForget(netId)) {
            CarWifiTemporaryForgetResult.FORGOTTEN -> {
                appendLog(
                    if (sessionEnd) {
                        "WIFI: [临时静默] 会话末已通过 Shizuku 忘记本应用创建的临时 Wi-Fi（netId=$netId）"
                    } else {
                        "WIFI: [临时静默] 已通过 Shizuku 清理未完成的临时 Wi-Fi（netId=$netId）"
                    },
                )
                true
            }

            CarWifiTemporaryForgetResult.REJECTED_NOT_OWNED -> {
                // 同一服务实例明确拒绝后即使保留登记也只会每轮重复收到 NOT_OWNED；移除登记
                // （自动释放 token 跟踪），绝不放宽成 cmd forget 以免误删用户配置。
                ownedNetworks.forget(netId)
                appendLog(
                    "WIFI: [临时静默] Shizuku 拒绝忘记非本服务创建的 netId=$netId——不回退 cmd，避免误删用户配置；已移除本应用登记避免重复清理",
                )
                false
            }

            CarWifiTemporaryForgetResult.NOT_OWNED_UNVERIFIED -> {
                // 服务拒绝但无法证明同实例（如当前/创建 token 不可读）：保留登记与 token 待下次
                // 重试，等待 token 可读后再判 SERVICE_RESTARTED 或同实例拒绝；本次不执行 cmd。
                appendLog(
                    "WIFI: [临时静默] Shizuku 拒绝忘记 netId=$netId 但无法确认服务实例——保留本应用登记与跟踪待下次重试，不执行 cmd",
                )
                false
            }

            CarWifiTemporaryForgetResult.SERVICE_RESTARTED -> {
                appendLog(
                    "WIFI: [临时静默] Shizuku 服务实例已重启（netId=$netId）——复核仍归属本应用后回退 cmd 清理",
                )
                if (!confirmStillOwnedBeforeCommandForget(netId)) {
                    false
                } else {
                    forgetTemporaryViaCommand(netId, sessionEnd = sessionEnd)
                }
            }

            CarWifiTemporaryForgetResult.UNAVAILABLE -> forgetTemporaryViaCommand(netId, sessionEnd = sessionEnd)
        }

    /** cmd 来源或服务重启/不可用后的回退清理；调用前必须已完成 stillOwned 归属复核。 */
    private fun forgetTemporaryViaCommand(
        netId: Int,
        sessionEnd: Boolean,
    ): Boolean {
        val result = shell.exec("cmd wifi forget-network $netId", 5_000L)
        if (result.ok) {
            appendLog(
                if (sessionEnd) {
                    "WIFI: [临时静默] 会话末已通过 cmd forget-network 兜底忘记临时 Wi-Fi（netId=$netId）"
                } else {
                    "WIFI: [临时静默] 已通过 cmd forget-network 兜底清理未完成的临时 Wi-Fi（netId=$netId）"
                },
            )
            return true
        }
        appendLog(
            if (sessionEnd) {
                "WIFI: [身份] 会话末清理 App 自建 Wi-Fi 失败（exit=${result.exitCode}）"
            } else {
                "WIFI: [临时静默] 临时 Wi-Fi 清理失败（netId=$netId exit=${result.exitCode}）——保留登记待会话末清理"
            },
        )
        return false
    }

    /** 服务实例重启后回退 cmd 前的二次复核：仍须是同一 netId/SSID/安全类型 的已登记配置。 */
    private fun confirmStillOwnedBeforeCommandForget(netId: Int): Boolean {
        val present =
            savedNetworkRows()
                ?: run {
                    appendLog("WIFI: [临时静默] cmd 兜底前无法重新读取系统已保存网络（netId=$netId）——保留登记待会话末清理")
                    return false
                }
        if (!ownedNetworks.stillOwned(netId, present)) {
            ownedNetworks.forget(netId)
            appendLog("WIFI: [临时静默] cmd 兜底前复核发现 netId 已被用户编辑/复用或不存在——跳过 forget")
            return false
        }
        return true
    }

    private fun savedNetworksForIdentity(): List<SavedWifiNetwork>? {
        val listing = shell.exec("cmd wifi list-networks", 5_000L)
        if (!listing.ok) {
            appendLog("WIFI: [身份] 无法读取系统已保存网络（exit=${listing.exitCode}）——跳过身份清理")
            return null
        }
        return WifiSavedNetworks.networks(listing.output)
    }

    /**
     * 实时网络身份与目标凭据冲突：只在 C2-3 实验开启且双方字段都可读时成立。
     * 调用方必须先确认当前 SSID 与目标一致，避免把另一张 Wi-Fi 的信息套到目标上。
     */
    private fun liveIdentityConflicts(
        target: Iap2SenderSession.WifiConfiguration,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        if (!identityRotationEnabled() || isCancelled()) return false
        val probe = wifiConnector as? CarWifiLiveIdentityProbe ?: return false
        val live = probe.currentWifiLinkIdentity() ?: return false
        val targetChannel = target.channel.takeIf { it in 1..WIFI_CHANNEL_MAX }
        if (targetChannel != null && live.channel != null && targetChannel != live.channel) return true
        val targetSecurityTypes = effectiveLiveSecurityTypesOf(target)
        return targetSecurityTypes.isNotEmpty() &&
            live.securityTypes.isNotEmpty() &&
            targetSecurityTypes.none { it in live.securityTypes }
    }

    /** 仅当 live security/channel 完整可读且与目标兼容时返回 true；不可读返回 null。 */
    private fun liveIdentityMatches(
        target: Iap2SenderSession.WifiConfiguration,
        isCancelled: () -> Boolean = { false },
    ): Boolean? {
        if (!identityRotationEnabled() || isCancelled()) return null
        val probe = wifiConnector as? CarWifiLiveIdentityProbe ?: return null
        val live = probe.currentWifiLinkIdentity() ?: return null
        val targetChannel = target.channel.takeIf { it in 1..WIFI_CHANNEL_MAX }
        if (targetChannel != null && live.channel != null && targetChannel != live.channel) return false
        val targetSecurityTypes = effectiveLiveSecurityTypesOf(target)
        if (targetSecurityTypes.isNotEmpty() &&
            live.securityTypes.isNotEmpty() &&
            targetSecurityTypes.none { it in live.securityTypes }
        ) {
            return false
        }
        return true
    }

    private fun effectiveLiveSecurityTypesOf(target: Iap2SenderSession.WifiConfiguration): Set<Int> =
        WifiConnectCommand.effectiveSecurityTypes(
            target.ssid,
            target.passphrase,
            target.securityType,
            forceWpa3LongName(),
        )

    fun effectiveSavedSecurityTypeOf(wifi: Iap2SenderSession.WifiConfiguration): Int =
        WifiConnectCommand.effectiveSavedSecurityType(
            wifi.ssid,
            wifi.passphrase,
            wifi.securityType,
            forceWpa3LongName(),
        )

    private fun networkHandleChanged(
        beforeBound: N?,
        beforeVerified: N?,
        after: N?,
    ): Boolean {
        if (after == null) return false
        // Network 身份按 netId/equals，而不是 Kotlin 引用；同一 netId 的新实例仍是旧关联。
        if (beforeBound == null && beforeVerified == null) return true
        if (beforeBound != null && after == beforeBound) return false
        if (beforeVerified != null && after == beforeVerified) return false
        return true
    }

    private fun askWifiJoinChoice(
        spec: CarWifiDialogPrompt,
        shownNetwork: T? = null,
        isCancelled: () -> Boolean = { connectCancelled },
        awaitLatch: (CountDownLatch, Long) -> Boolean = this.awaitLatch,
    ): Boolean? {
        val round = threadJoinRound.get()
        val answer = askChoice(spec, shownNetwork, { isCancelled() || round?.isCancelled == true }, awaitLatch)
        return when (answer) {
            WifiPromptAnswer.POSITIVE -> true
            WifiPromptAnswer.NEGATIVE -> false
            WifiPromptAnswer.DISMISSED -> {
                round?.cancel()
                null
            }
            null -> null
        }
    }

    /**
     * 校对真实 WiFi 并加入车机热点。按「互联网网络」偏好选择入网方式：
     *  - **车机网络优先且 Shizuku 就绪**时走静默路径：
     *  1. `cmd wifi set-wifi-enabled` + `cmd wifi connect-network`（Shizuku）：系统直接
     *     连上热点，**0 弹窗、0 用户操作**；热点被存进系统配置，下次进入范围自动重连；
     *  2. `requestNetwork(TRANSPORT_WIFI)`（**不带 specifier**）拿到 WiFi 的 `Network`
     *     句柄并绑定进程网络——没有 specifier 就不会弹系统确认框；
     *  3. 各环节检查 [connectCancelled]——用户取消后不得继续跑（否则 phaseHint 被覆盖、
     *     ctrl 广播被重新拉起，表现为「取消不了」）。
     *  - **手机流量优先**或静默路径失败时走应用专属网络（`WifiNetworkSpecifier`）：
     *    应用不主动保存热点或将其设为系统默认；首次加入会弹系统确认框。
     * 全失败时提示重试或检查系统 WLAN；车机网络模式可手动加入。
     */
    fun autoJoinCarWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        cancelled: () -> Boolean = { connectCancelled },
        canPrompt: () -> Boolean = { !cancelled() },
        targetBinding: String? = null,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
        allowSpecifier: Boolean = true,
        earlyJoin: CompletableFuture<EarlyWifiJoinResult>? = null,
        onResult: (Boolean) -> Unit = {},
    ) {
        disconnectOtherWifiPrompted = false
        manualWifiSwitchPrompted = false
        val round = roundForEntry(cancelled)

        fun halted(): Boolean = cancelled() || round.isCancelled

        fun run(): Boolean {
            var joinedThisRound = false

            fun networkBoundThisRound(): Boolean =
                !halted() &&
                    boundCarSsid == wifi.ssid &&
                    wifiConnector?.networkForResult(round) != null &&
                    !boundIdentityConflict(
                        wifi,
                        targetBinding,
                        endpointFingerprint = endpointFingerprint,
                        includePendingForce = false,
                    )

            if (halted()) return false
            val rawPreference = readPreference()
            val internetNetwork = effectivePreference(rawPreference)
            val shellReady = shellWifiReady()
            appendLog(preferenceLogLine(rawPreference, internetNetwork))
            // 1) 首选静默路径：Shizuku 命令行连网（0 弹窗）
            if (useSystemWifi(internetNetwork, shellReady)) {
                val silent =
                    synchronized(wifiBindLock) {
                        if (halted()) return false
                        joinCarWifiSilentlyLocked(wifi, isCancelled = cancelled)
                    }
                if (silent is CarWifiLink.JoinResult.Joined) {
                    joinedThisRound = true
                    return true
                }
                if (halted()) return false
                // 热点已连上、只是 Network 通道没绑成：绝不能退回 specifier——那会重新
                // 关联热点并弹系统确认框（用户看到「连上了又弹窗」）。
                // 有核验句柄就只绑它；拿不到句柄时转用户确认，绝不发起通配绑定。
                if (liveWifiSsid() == wifi.ssid &&
                    !forceRejoin &&
                    !boundIdentityConflict(wifi, targetBinding, { halted() }, endpointFingerprint)
                ) {
                    var bound = false
                    bindVerifiedCarWifi(wifi.ssid, "静默入网", isCancelled = { halted() }) { bound = it }
                    if (bound) {
                        joinedThisRound = true
                        rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
                        return true
                    }
                    ui.phase(t(R.string.sc_bind_failed))
                    appendLog(
                        "WIFI: 已连在 \"${wifi.ssid}\" 但未能绑定唯一的 Network 句柄——本轮中止" +
                            "（不退回会弹窗的 specifier，也不发起通配绑定）",
                    )
                    return false
                }
            }
            // 1b) 实验：手机流量优先 + Shizuku 就绪 + 开关开启时，尝试临时 allowAutojoin=false
            // 的隐藏配置零弹窗入网并绑定活跃保活请求；失败回退原手机流量默认流程。
            // 临时路径不持有 wifiBindLock 执行任何长操作（UserService/cmd/wait/forget）。
            val tryTemporary = shellReady && useTemporarySilentWifi(internetNetwork, shellReady)
            if (tryTemporary) {
                appendLog("NETWORK: 手机流量优先——Shizuku 临时静默入网实验已启用")
                if (halted()) return false
                val temporary =
                    joinCarWifiTemporarily(
                        wifi = wifi,
                        sleepFn = sleep,
                        isCancelled = { halted() },
                        targetBinding = targetBinding,
                        forceRejoin = forceRejoin,
                        endpointFingerprint = endpointFingerprint,
                    )
                if (temporary is CarWifiLink.JoinResult.Joined) {
                    joinedThisRound = true
                    return true
                }
                if (halted()) return false
                appendLog("WIFI: [临时静默] 未成功——回退手机流量优先默认流程")
            }
            if (halted()) return false
            val suggested =
                joinCarWifiBySuggestion(
                    wifi,
                    localOnly = !allowExistingSystemWifi(internetNetwork, shellReady),
                    recheckOnRescan = rawPreference == CarWifiInternetPreference.PHONE && !tryTemporary,
                    allowSpecifier = allowSpecifier,
                    shellReady = shellReady,
                    round = round,
                    targetBinding = targetBinding,
                    forceRejoin = forceRejoin,
                    endpointFingerprint = endpointFingerprint,
                    isCancelled = cancelled,
                )
            if (suggested != null) {
                if (suggested is CarWifiLink.JoinResult.Joined) return true
                if (halted()) return false
                promptSpecifierFailed(
                    wifi,
                    shellReady,
                    isCancelled = { !canPrompt() },
                    targetBinding = targetBinding,
                    forceRejoin = forceRejoin,
                    endpointFingerprint = endpointFingerprint,
                )
                joinedThisRound = networkBoundThisRound()
            } else {
                if (!allowSpecifier || halted()) return false
                // 3) 回退：应用专属网络（不主动保存为系统网络）
                if (shellReady && shellWifiDisabled() && !waitForWifiEnabled(isCancelled = cancelled)) return false
                if (halted()) return false
                if (internetNetwork == CarWifiInternetPreference.PHONE && shellReady) {
                    appendLog("NETWORK: 手机流量优先——跳过系统级存储与 connect-network 兜底")
                }
                val result =
                    synchronized(wifiBindLock) {
                        if (halted()) return false
                        joinCarWifiSpecifier(
                            wifi,
                            allowExistingSystemWifi = allowExistingSystemWifi(internetNetwork, shellReady),
                            allowSystemFallback = allowSystemFallback(internetNetwork, shellReady),
                            targetBinding = targetBinding,
                            forceRejoin = forceRejoin,
                            endpointFingerprint = endpointFingerprint,
                            isCancelled = { halted() },
                        )
                    }
                if (result is CarWifiLink.JoinResult.Blocked) round.endpointRetryBlocked = true
                if (result !is CarWifiLink.JoinResult.Joined && halted()) return false
                when (result) {
                    is CarWifiLink.JoinResult.Joined -> {
                        joinedThisRound = true
                        return true
                    }

                    CarWifiLink.JoinResult.Unsupported -> {
                        if (internetNetwork == CarWifiInternetPreference.CAR) {
                            appendLog("WIFI: 热点安全类型 ${wifi.securityType} 无法用应用专属网络表达——退回系统级加入")
                            legacyJoinCarWifi(wifi, shellReady, isCancelled = cancelled)
                        } else {
                            appendLog("WIFI: 手机流量优先——该热点安全类型无法使用应用专属网络，请到 WLAN 手动加入")
                            promptSpecifierFailed(wifi, shellReady, isCancelled = { !canPrompt() })
                        }
                        joinedThisRound = networkBoundThisRound()
                    }

                    CarWifiLink.JoinResult.Unavailable,
                    is CarWifiLink.JoinResult.Blocked,
                    -> {
                        if (result == CarWifiLink.JoinResult.Blocked.IDENTITY_UNAVAILABLE) {
                            promptWifiIdentityAccess({ !canPrompt() || halted() }, awaitLatch)
                            return false
                        }
                        promptSpecifierFailed(wifi, shellReady, isCancelled = { !canPrompt() })
                        joinedThisRound = networkBoundThisRound()
                    }
                }
            }
            return !halted() &&
                joinedThisRound &&
                !boundIdentityConflict(
                    wifi,
                    targetBinding,
                    endpointFingerprint = endpointFingerprint,
                    includePendingForce = false,
                ) &&
                boundNetworkFor(
                    wifi,
                    localOnly = !allowExistingSystemWifi(internetNetwork, shellReady),
                    targetBinding = targetBinding,
                    endpointFingerprint = endpointFingerprint,
                    finishing = round,
                ) != null
        }

        background("wifi-auto-join") {
            withJoinRound(round) {
                round.deferSuggestionCommit = true
                val previousTarget = pendingTargetBinding.get()
                val previousForce = pendingForceRejoin.get()
                val previousFingerprint = pendingEndpointFingerprint.get()
                if (targetBinding != null) pendingTargetBinding.set(targetBinding)
                pendingForceRejoin.set(forceRejoin)
                if (endpointFingerprint != null) pendingEndpointFingerprint.set(endpointFingerprint)
                var joined = false
                try {
                    joined = run()
                } finally {
                    if (joined &&
                        !boundIdentityConflict(wifi, targetBinding, endpointFingerprint = endpointFingerprint, includePendingForce = false)
                    ) {
                        rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
                    }
                    if (previousTarget == null) pendingTargetBinding.remove() else pendingTargetBinding.set(previousTarget)
                    if (previousForce == null) pendingForceRejoin.remove() else pendingForceRejoin.set(previousForce)
                    if (previousFingerprint ==
                        null
                    ) {
                        pendingEndpointFingerprint.remove()
                    } else {
                        pendingEndpointFingerprint.set(previousFingerprint)
                    }
                    joined = round.finishSuggestion(joined)
                    earlyJoin?.complete(
                        when {
                            joined -> EarlyWifiJoinResult.JOINED
                            round.endpointRetryBlocked || halted() -> EarlyWifiJoinResult.STOPPED
                            else -> EarlyWifiJoinResult.RETRYABLE_FAILURE
                        },
                    )
                    onResult(joined)
                }
            }
        }
    }

    /** 端点先于 0x5703 到达（或上一轮换网失败）时的入网入口，遵循「互联网网络」偏好。 */
    fun joinCarWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        shellReady: Boolean,
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean = { connectCancelled },
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        targetBinding: String? = null,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
    ): CarWifiLink.JoinResult<N> =
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
            val rawPreference = readPreference()
            val internetNetwork = effectivePreference(rawPreference)
            appendLog(preferenceLogLine(rawPreference, internetNetwork))
            if (!useSystemWifi(internetNetwork, shellReady)) {
                val tryTemporary = shellReady && useTemporarySilentWifi(internetNetwork, shellReady)
                if (tryTemporary) {
                    appendLog("NETWORK: 手机流量优先——Shizuku 临时静默入网实验已启用")
                    if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                    val temporary =
                        joinCarWifiTemporarily(
                            wifi = wifi,
                            sleepFn = sleepFn,
                            isCancelled = roundCancelled,
                            targetBinding = targetBinding,
                            forceRejoin = forceRejoin,
                            endpointFingerprint = endpointFingerprint,
                        )
                    if (temporary is CarWifiLink.JoinResult.Joined) return@asJoinRound temporary
                    if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                    appendLog("WIFI: [临时静默] 未成功——回退手机流量优先默认流程")
                }
                val suggested =
                    joinCarWifiBySuggestion(
                        wifi,
                        localOnly = !allowExistingSystemWifi(internetNetwork, shellReady),
                        recheckOnRescan = rawPreference == CarWifiInternetPreference.PHONE && !tryTemporary,
                        shellReady = shellReady,
                        round = round,
                        targetBinding = targetBinding,
                        forceRejoin = forceRejoin,
                        endpointFingerprint = endpointFingerprint,
                        sleepFn = sleepFn,
                        isCancelled = roundCancelled,
                    )
                if (suggested != null) return@asJoinRound suggested
                if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                return@asJoinRound joinCarWifiSpecifier(
                    wifi,
                    allowExistingSystemWifi = allowExistingSystemWifi(internetNetwork, shellReady),
                    allowSystemFallback = allowSystemFallback(internetNetwork, shellReady),
                    sleepFn = sleepFn,
                    awaitLatchFn = awaitLatchFn,
                    isCancelled = roundCancelled,
                    targetBinding = targetBinding,
                    forceRejoin = forceRejoin,
                    endpointFingerprint = endpointFingerprint,
                )
            }
            val silent = joinCarWifiSilently(wifi, sleepFn, roundCancelled, targetBinding, forceRejoin, endpointFingerprint)
            if (silent is CarWifiLink.JoinResult.Joined) return@asJoinRound silent
            if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
            // 热点已连上但通道没绑成：不再走会弹窗的 specifier（见 autoJoinCarWifi 同款判断）；
            // 只接受核验过的 Network 句柄，拿不到时请用户确认当前网络。
            if (!roundCancelled() &&
                liveWifiSsid() == wifi.ssid &&
                !forceRejoin &&
                !boundIdentityConflict(wifi, targetBinding, roundCancelled, endpointFingerprint)
            ) {
                var bound = false
                bindVerifiedCarWifi(wifi.ssid, "静默入网", roundCancelled, sleepFn, awaitLatchFn) { bound = it }
                if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                val boundNetwork = wifiConnector?.currentNetwork
                return@asJoinRound if (bound && boundNetwork != null) {
                    CarWifiLink.JoinResult.Joined(boundNetwork)
                } else {
                    silent
                }
            }
            joinCarWifiSpecifier(
                wifi,
                sleepFn = sleepFn,
                awaitLatchFn = awaitLatchFn,
                isCancelled = roundCancelled,
                targetBinding = targetBinding,
                forceRejoin = forceRejoin,
                endpointFingerprint = endpointFingerprint,
            )
        }

    private fun preferredInternetNetwork(): CarWifiInternetPreference = readPreference()

    private fun preferredEffectiveInternetNetwork(raw: CarWifiInternetPreference = preferredInternetNetwork()): CarWifiInternetPreference =
        effectivePreference(raw)

    private fun preferenceLogLine(
        raw: CarWifiInternetPreference,
        effective: CarWifiInternetPreference,
    ): String =
        when (raw) {
            CarWifiInternetPreference.AUTO ->
                if (effective == CarWifiInternetPreference.PHONE) {
                    "NETWORK: 互联网优先=自动（Shizuku 就绪→手机流量优先）"
                } else {
                    "NETWORK: 互联网优先=自动（无 Shizuku→系统默认规则）"
                }

            CarWifiInternetPreference.PHONE ->
                "NETWORK: 互联网优先=手机流量（车机热点仅绑定本进程）"

            CarWifiInternetPreference.CAR ->
                "NETWORK: 互联网优先=车机网络（允许系统级使用车机热点）"
        }

    private fun requiresLocalWifi(): Boolean = !allowExistingSystemWifi(preferredEffectiveInternetNetwork(), shellWifiReady())

    private fun joinTarget(
        wifi: Iap2SenderSession.WifiConfiguration,
        targetBinding: String?,
        endpointFingerprint: String?,
    ): WifiJoinTarget? = wifiIdentityOf(wifi, targetBinding, endpointFingerprint)?.let { WifiJoinTarget(wifi.observation, it) }

    fun hasLiveBinding(
        wifi: Iap2SenderSession.WifiConfiguration,
        targetBinding: String?,
        endpointFingerprint: String? = null,
    ): Boolean = boundNetworkFor(wifi, requiresLocalWifi(), targetBinding, endpointFingerprint) != null

    private fun CarWifiLink<N>.networkForResult(finishing: WifiJoinRound?): N? =
        if (finishing?.pendingSuggestion != null) currentNetwork else reusableNetwork

    private fun boundNetworkFor(
        wifi: Iap2SenderSession.WifiConfiguration,
        localOnly: Boolean,
        targetBinding: String? = null,
        endpointFingerprint: String? = null,
        finishing: WifiJoinRound? = null,
    ): N? {
        if (boundCarSsid != wifi.ssid) return null
        val connector = wifiConnector ?: return null
        if (boundIdentityConflict(wifi, targetBinding, endpointFingerprint = endpointFingerprint, includePendingForce = false)) {
            return null
        }
        val bound = connector.networkForResult(finishing) ?: return null
        if (threadJoinRound.get()?.rejectedSuggestionNetwork == bound) return null
        if (!localOnly) return bound
        val target = joinTarget(wifi, targetBinding, endpointFingerprint)
        return bound.takeIf {
            connector.matchesReceiverNetwork(it, wifi.ssid, effectiveSavedSecurityTypeOf(wifi), wifi.channel, target) &&
                connector.networkForResult(finishing) == it
        }
    }

    private fun bindLocalCandidate(
        connector: CarWifiLink<N>,
        wifi: Iap2SenderSession.WifiConfiguration,
        candidate: CarWifiLink.SuggestionCandidate<N>,
        targetBinding: String?,
        endpointFingerprint: String?,
        cancelled: () -> Boolean,
    ): Boolean {
        val network = candidate.network
        val target = joinTarget(wifi, targetBinding, endpointFingerprint)
        val security = effectiveSavedSecurityTypeOf(wifi)

        fun invalid() =
            cancelled() ||
                connector !== wifiConnector ||
                connector.isTrustedWifiNetwork(network) ||
                !connector.matchesReceiverNetwork(network, wifi.ssid, security, wifi.channel, target)

        return !invalid() &&
            candidate.register { bindVerifiedAndRegister(wifi.ssid, network, ::invalid, null) } &&
            connector.currentNetwork == network &&
            !invalid()
    }

    /**
     * 实验：手机流量优先 + Shizuku 就绪时的临时静默入网。
     *
     * 不持有 [wifiBindLock] 执行任何长操作：UserService 创建/绑定、`clearCarPlayNetworkSuggestions`、
     * `cmd wifi connect-network`、`waitForCarSsid` 轮询、forget 都在锁外；仅在最终绑定回调内部
     * 由 HandoffWifiGuard 短暂持锁并复核轮次取消。
     *
     * UserService 新建的 `allowAutojoin=false` 隐藏配置、既有用户配置、cmd 兜底三条来源都
     * 经同一核验句柄与活跃保活绑定；失败清理本次新建的精确 netId 后回退默认手机流量流程。
     * 外部副作用（UserService 返回 Created、cmd connect-network 成功）一旦发生，即使轮次随后被
     * 抢占也先登记精确所有权，再决定是否立即清理，避免遗留含凭据配置。
     */
    private fun joinCarWifiTemporarily(
        wifi: Iap2SenderSession.WifiConfiguration,
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean = { connectCancelled },
        targetBinding: String? = null,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
    ): CarWifiLink.JoinResult<N> {
        fun cancelled(): Boolean = isCancelled()
        val connector = wifiConnector ?: return CarWifiLink.JoinResult.Unavailable
        if (cancelled()) return CarWifiLink.JoinResult.Unavailable
        val existing = connector.reusableNetwork
        val existingBandOk = existing == null || connector.matchesReceiverBand(existing, wifi.channel)
        val fastPathConflict = boundIdentityConflict(wifi, targetBinding, { cancelled() }, endpointFingerprint)
        if (!forceRejoin &&
            boundCarSsid == wifi.ssid &&
            existing != null &&
            existingBandOk &&
            !fastPathConflict
        ) {
            appendLog("WIFI: [临时静默] 车机热点已就绪且网络通道已绑定——跳过重复加入")
            if (cancelled()) return CarWifiLink.JoinResult.Unavailable
            // AlreadyBound 分支也必须确保活跃保活；回调内的 HandoffWifiGuard 会复核取消并重新确认绑定。
            val boundOk = bindVerifiedWithKeepAlive(wifi.ssid, existing, { cancelled() }, null)
            if (cancelled()) return CarWifiLink.JoinResult.Unavailable
            if (!boundOk) return CarWifiLink.JoinResult.Unavailable
            rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
            val network = connector.currentNetwork ?: existing
            return CarWifiLink.JoinResult.Joined(network)
        }
        if (!forceRejoin && boundCarSsid == wifi.ssid && existing != null && !existingBandOk) {
            appendLog("WIFI: [临时静默] 已绑定的同名网络不在目标频段——不复用现有连接，按本轮入网")
        }
        if (!ensureWifiEnabledSilently(sleepFn, { cancelled() })) return CarWifiLink.JoinResult.Unavailable
        if (cancelled()) return CarWifiLink.JoinResult.Unavailable
        val current = liveWifiSsid()
        val liveIdentityConflict =
            current == wifi.ssid && boundIdentityConflict(wifi, targetBinding, { cancelled() }, endpointFingerprint)
        if (wifi.securityType !in setOf(0, 2, 3, 4)) {
            appendLog("WIFI: [临时静默] 不支持临时静默入网的安全类型=${wifi.securityType}——回退手机流量优先默认流程")
            return CarWifiLink.JoinResult.Unavailable
        }
        if (wifi.securityType != 0 && wifi.passphrase.isEmpty()) {
            appendLog("WIFI: [临时静默] 车机安全类型=${wifi.securityType} 但没有密码——不合成开放热点，回退手机流量优先默认流程")
            return CarWifiLink.JoinResult.Unavailable
        }
        var ownedNetId: Int? = null
        var joinInitiated = false
        var alreadyConnectedTarget = false
        // rejoin proof 快照必须在任何入网副作用之前取得，避免快速重连在回调中覆盖旧句柄后误判。
        val requireRejoinProof = liveIdentityConflict || forceRejoin
        val beforeBound = if (requireRejoinProof) existing else null
        val beforeVerified = if (requireRejoinProof) verifiedNetworkFor(wifi.ssid) else null

        if (current == wifi.ssid && !liveIdentityConflict && !forceRejoin) {
            appendLog("WIFI: [临时静默] 手机已连在车机热点——直接核验并绑定（保持活跃保活请求）")
            joinInitiated = true
            alreadyConnectedTarget = true
        } else {
            if (liveIdentityConflict) {
                appendLog("WIFI: [临时静默] 当前同名网络的安全类型/频道与目标不符——按本轮凭据重新临时加入")
            }
            ui.phase(t(R.string.sc_silent_join, wifi.ssid))
            appendLog(
                ">>> [临时静默] 尝试经 Shizuku 临时加入车机热点（allowAutojoin=false，0 弹窗；" +
                    "当前 ${wifiForLog(current, "未连接")}）",
            )
            if (cancelled()) return CarWifiLink.JoinResult.Unavailable
            // 先清掉本应用为目标 SSID 提交的持久 MAC 建议，避免被 UserService 误判为用户手动保存网络，
            // 也避免与临时配置冲突。该操作在 wifiBindLock 外执行。
            connector.clearCarPlayNetworkSuggestions(wifi.ssid, { !cancelled() })
            if (cancelled()) return CarWifiLink.JoinResult.Unavailable
            val serviceSecurity = effectiveSavedSecurityTypeOf(wifi)
            val serviceCandidates = WifiSavedNetworks.securityCandidates(if (serviceSecurity == 3) 2 else serviceSecurity)
            when (val outcome = temporaryWifiJoin(wifi.ssid, wifi.passphrase, serviceSecurity, wifi.channel)) {
                is CarWifiTemporaryJoinResult.Created -> {
                    registerTemporaryOwnedNetId(wifi, outcome.netId, source = "UserService", security = serviceCandidates)
                    ownedNetId = outcome.netId
                    appendLog(
                        "WIFI: [临时静默] 已创建临时 Wi-Fi 配置（netId=${outcome.netId}，" +
                            "allowAutojoin=false、hiddenSSID=true、noInternetAccessExpected=false）",
                    )
                    if (cancelled()) {
                        forgetTemporaryOwnedNetId(outcome.netId)
                        return CarWifiLink.JoinResult.Unavailable
                    }
                    joinInitiated = true
                }

                is CarWifiTemporaryJoinResult.Existing -> {
                    appendLog(
                        "WIFI: [临时静默] 命中用户已保存的同名配置（netId=${outcome.netId}，" +
                            "noInternetAccessExpected=${outcome.noInternetAccessExpected}）——不改写、会话末不删除",
                    )
                    if (cancelled()) return CarWifiLink.JoinResult.Unavailable
                    // 服务不再调用系统级 connect；只接受当前确实已连在该热点的场景，
                    // 否则立即回退默认流程，避免等待 25s 或静默把用户配置提升为系统默认网络。
                    val liveNow = liveWifiSsid()
                    val rejoinRequired =
                        forceRejoin ||
                            liveIdentityConflict ||
                            (liveNow == wifi.ssid && boundIdentityConflict(wifi, targetBinding, { cancelled() }, endpointFingerprint))
                    if (liveNow == wifi.ssid && !rejoinRequired) {
                        joinInitiated = true
                        alreadyConnectedTarget = true
                    } else {
                        appendLog(
                            "WIFI: [临时静默] 用户配置当前未连接或本轮要求重新入网——不调用系统级 connect " +
                                "使其成为系统默认网络，回退手机流量优先默认流程",
                        )
                        return CarWifiLink.JoinResult.Unavailable
                    }
                }

                is CarWifiTemporaryJoinResult.Failed,
                is CarWifiTemporaryJoinResult.Unavailable,
                -> {
                    val reason: String
                    val cleanupNetId: Int?
                    if (outcome is CarWifiTemporaryJoinResult.Failed) {
                        reason = outcome.reason
                        cleanupNetId = outcome.cleanupNetId
                    } else {
                        val unavailable = outcome as CarWifiTemporaryJoinResult.Unavailable
                        reason = unavailable.reason
                        cleanupNetId =
                            unavailable.cleanupNetId?.takeIf {
                                reason != "leftover_cleanup_failed" || ownedNetworks.preferServiceForget(it)
                            }
                    }
                    if (cleanupNetId != null) {
                        if (reason != "leftover_cleanup_failed") {
                            registerTemporaryOwnedNetId(
                                wifi,
                                cleanupNetId,
                                source = "UserService-rollback",
                                security = serviceCandidates,
                            )
                        }
                        ownedNetId = cleanupNetId
                    }
                    val label =
                        if (outcome is CarWifiTemporaryJoinResult.Failed) {
                            "UserService 入网失败"
                        } else {
                            "UserService 不可用"
                        }
                    appendLog("WIFI: [临时静默] $label（$reason）——尝试 cmd wifi connect-network 兜底")
                    if (cancelled()) {
                        cleanupNetId?.let(::forgetTemporaryOwnedNetId)
                        return CarWifiLink.JoinResult.Unavailable
                    }
                    if (cleanupNetId != null) {
                        val cleaned = forgetTemporaryOwnedNetId(cleanupNetId)
                        appendLog(
                            if (cleaned) {
                                "WIFI: [临时静默] 已清理 UserService 失败回滚遗留配置（netId=$cleanupNetId）"
                            } else {
                                "WIFI: [临时静默] UserService 失败回滚遗留配置暂未清理（netId=$cleanupNetId）" +
                                    "——保留登记待 cmd/会话末清理"
                            },
                        )
                        if (cleaned) ownedNetId = null
                    }
                    if (cancelled()) {
                        ownedNetId?.let(::forgetTemporaryOwnedNetId)
                        return CarWifiLink.JoinResult.Unavailable
                    }
                }
            }
            if (!joinInitiated) {
                if (cancelled()) {
                    ownedNetId?.let(::forgetTemporaryOwnedNetId)
                    return CarWifiLink.JoinResult.Unavailable
                }
                val commandOutcome = attemptTemporaryWifiViaCommand(wifi, { cancelled() })
                if (commandOutcome.ownedNetId != null) ownedNetId = commandOutcome.ownedNetId
                if (cancelled()) {
                    ownedNetId?.let(::forgetTemporaryOwnedNetId)
                    return CarWifiLink.JoinResult.Unavailable
                }
                if (!commandOutcome.initiated) return CarWifiLink.JoinResult.Unavailable
                joinInitiated = true
            }
            if (cancelled()) {
                ownedNetId?.let(::forgetTemporaryOwnedNetId)
                return CarWifiLink.JoinResult.Unavailable
            }
            if (!alreadyConnectedTarget) {
                if (!waitForCarSsid(wifi.ssid, CAR_WIFI_JOIN_WAIT_MS, sleepFn, { cancelled() })) {
                    ownedNetId?.let(::forgetTemporaryOwnedNetId)
                    return CarWifiLink.JoinResult.Unavailable
                }
                if (cancelled()) {
                    ownedNetId?.let(::forgetTemporaryOwnedNetId)
                    return CarWifiLink.JoinResult.Unavailable
                }
                if (requireRejoinProof) {
                    val after = verifiedNetworkFor(wifi.ssid)
                    val liveProof = liveIdentityMatches(wifi, { cancelled() })
                    val changed = networkHandleChanged(beforeBound, beforeVerified, after)
                    if (liveProof != true || !changed) {
                        appendLog(
                            "WIFI: [临时静默] 无法证明本轮已关联到新网络" +
                                "（liveIdentityKnown=${liveProof == true} networkChanged=$changed）——不绑定旧句柄",
                        )
                        ownedNetId?.let(::forgetTemporaryOwnedNetId)
                        return CarWifiLink.JoinResult.Unavailable
                    }
                }
            }
        }
        if (cancelled()) {
            ownedNetId?.let(::forgetTemporaryOwnedNetId)
            return CarWifiLink.JoinResult.Unavailable
        }
        val verified = verifiedNetworkFor(wifi.ssid)
        if (verified == null) {
            appendLog("WIFI: [临时静默] 已连在车机热点但拿不到核验过的 Network 句柄——回退手机流量优先默认流程")
            ownedNetId?.let(::forgetTemporaryOwnedNetId)
            return CarWifiLink.JoinResult.Unavailable
        }
        if (!connector.matchesReceiverBand(verified, wifi.channel)) {
            appendLog("WIFI: [临时静默] 已核验网络不在目标频段——清理临时配置并回退带频段约束的默认流程")
            ownedNetId?.let(::forgetTemporaryOwnedNetId)
            return CarWifiLink.JoinResult.Unavailable
        }
        if (cancelled()) {
            ownedNetId?.let(::forgetTemporaryOwnedNetId)
            return CarWifiLink.JoinResult.Unavailable
        }
        // 所有临时路径成功/重绑定分支（含 AlreadyBound、当前已连接、cmd/UserService）都经此带保活绑定回调。
        val bound = bindVerifiedWithKeepAlive(wifi.ssid, verified, { cancelled() }, null)
        if (cancelled()) {
            ownedNetId?.let(::forgetTemporaryOwnedNetId)
            return CarWifiLink.JoinResult.Unavailable
        }
        val network = connector.currentNetwork
        if (!bound || network == null) {
            appendLog("WIFI: [临时静默] 已核验 Network 但绑定失败——清理临时配置并回退手机流量优先默认流程")
            ownedNetId?.let(::forgetTemporaryOwnedNetId)
            return CarWifiLink.JoinResult.Unavailable
        }
        rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
        appendLog("WIFI: [临时静默] 已绑定车机热点并启用活跃保活请求")
        return CarWifiLink.JoinResult.Joined(network)
    }

    private data class TemporaryCommandOutcome(
        val initiated: Boolean,
        val ownedNetId: Int? = null,
    )

    /**
     * UserService 反射路径不可用/失败时的 cmd 兜底：`connect-network -d`（按 API 追加 `-h`）。
     * 已存在用户同名保存配置时不发起（避免改写/误删用户配置），直接回退默认手机流量流程。
     * 全程不持有 wifiBindLock；`connect-network` 一旦成功，即使随后轮次被抢占也先读取并登记精确所有权。
     */
    private fun attemptTemporaryWifiViaCommand(
        wifi: Iap2SenderSession.WifiConfiguration,
        isCancelled: () -> Boolean,
    ): TemporaryCommandOutcome {
        if (isCancelled()) return TemporaryCommandOutcome(false)
        // cmd 兜底前再清一次本应用建议，避免旧建议计入"已存在同名配置"或与新建配置冲突。
        wifiConnector?.clearCarPlayNetworkSuggestions(wifi.ssid, { !isCancelled() })
        if (isCancelled()) return TemporaryCommandOutcome(false)
        val before =
            savedNetworkRows()
                ?: run {
                    appendLog("WIFI: [临时静默] cmd 兜底前无法读取系统已保存网络——不自动创建，回退手机流量优先默认流程")
                    return TemporaryCommandOutcome(false)
                }
        val hasUserSavedSameSsid =
            before.any { row ->
                row.ssid == wifi.ssid && !ownedNetworks.stillOwned(row.netId, before)
            }
        if (hasUserSavedSameSsid) {
            appendLog("WIFI: [临时静默] 系统已存在用户保存的同名配置——cmd 兜底不改写/不删除用户配置，回退默认流程")
            return TemporaryCommandOutcome(false)
        }
        val hiddenSupported = supportsHiddenSsidCommand()
        val command =
            WifiConnectCommand.build(
                wifi.ssid,
                wifi.passphrase,
                wifi.securityType,
                macRandomization = "none",
                disableAutojoin = true,
                hiddenSsid = hiddenSupported,
                forceWpa3ForLongName = forceWpa3LongName(),
            ) ?: return TemporaryCommandOutcome(false)
        if (isCancelled()) return TemporaryCommandOutcome(false)
        appendLog(
            "WIFI: [临时静默] 经 cmd wifi connect-network 兜底创建临时配置" +
                "（-d${if (hiddenSupported) " -h" else ""}；0 弹窗）",
        )
        val result = shell.exec(command, 20_000L)
        if (!result.ok) {
            appendLog("WIFI: [临时静默] cmd wifi connect-network 兜底失败（exit=${result.exitCode}）")
            return TemporaryCommandOutcome(false)
        }
        // connect-network 已成功写入系统配置：取消只能阻止后续等待/绑定，不能丢失所有权登记。
        val ownedNetId = registerTemporaryCommandOwnedNetId(wifi, before)
        if (isCancelled()) {
            return TemporaryCommandOutcome(initiated = false, ownedNetId = ownedNetId)
        }
        return TemporaryCommandOutcome(true, ownedNetId)
    }

    private fun registerTemporaryCommandOwnedNetId(
        wifi: Iap2SenderSession.WifiConfiguration,
        before: List<SavedWifiNetwork>,
    ): Int? {
        val after =
            savedNetworkRows()
                ?: run {
                    appendLog("WIFI: [临时静默] cmd 兜底后无法读取已保存网络——不登记自动清理（防误删）")
                    return null
                }
        val beforeIds = before.mapTo(HashSet()) { it.netId }
        val newRows = after.filter { it.netId !in beforeIds && it.ssid == wifi.ssid }
        val newIds = newRows.map { it.netId }.distinct()
        if (newIds.size != 1) {
            if (newIds.size > 1) {
                appendLog("WIFI: [临时静默] cmd 兜底后出现 ${newIds.size} 个同名新增配置——不登记自动清理")
            }
            return null
        }
        val effectiveSecurityType = effectiveSavedSecurityTypeOf(wifi)
        val matchingSecurityRows =
            newRows.filter { WifiSavedNetworks.securityMatches(effectiveSecurityType, it.security) }
        if (matchingSecurityRows.isEmpty()) {
            appendLog("WIFI: [临时静默] cmd 兜底新增配置的 security 与本轮目标不一致——不登记自动清理")
            return null
        }
        val netId = newIds.single()
        registerTemporaryOwnedNetId(
            wifi,
            netId,
            source = "cmd",
            security =
                matchingSecurityRows.mapTo(LinkedHashSet()) {
                    WifiSavedNetworks.normalizeSecurityToken(it.security)
                },
        )
        return netId
    }

    private fun registerTemporaryOwnedNetId(
        wifi: Iap2SenderSession.WifiConfiguration,
        netId: Int,
        source: String,
        security: Set<String>,
    ) {
        if (security.isEmpty()) {
            appendLog("WIFI: [临时静默] 无法确定新增配置的 security——不登记自动清理")
            return
        }
        val ownershipSource =
            if (source == "cmd") {
                TemporaryWifiOwnershipSource.CMD
            } else {
                TemporaryWifiOwnershipSource.SERVICE
            }
        ownedNetworks.recordTemporary(netId, wifi.ssid, security, source = ownershipSource)
        sessionEndCleanupStarted.set(false)
        appendLog("WIFI: [临时静默] 已登记本应用创建的临时 Wi-Fi（netId=$netId，来源=$source，会话末按 netId 清理）")
    }

    /**
     * 立即清理本次创建但未成功绑定的临时配置：forget 前必须重新读取系统列表并复核 netId/SSID/安全类型，
     * 避免 netId 被用户复用/编辑后误删；长操作在 wifiBindLock 外执行。
     */
    private fun forgetTemporaryOwnedNetId(netId: Int): Boolean {
        val present =
            savedNetworkRows()
                ?: run {
                    appendLog("WIFI: [临时静默] 立即清理前无法读取系统已保存网络（netId=$netId）——保留登记待会话末清理")
                    return false
                }
        if (!ownedNetworks.stillOwned(netId, present)) {
            ownedNetworks.forget(netId)
            appendLog("WIFI: [临时静默] 立即清理前复核发现 netId 已被用户编辑/复用或不存在——跳过 forget")
            return false
        }
        val ok =
            when (ownedNetworks.temporarySource(netId)) {
                TemporaryWifiOwnershipSource.CMD -> forgetTemporaryViaCommand(netId, sessionEnd = false)
                TemporaryWifiOwnershipSource.SERVICE -> forgetTemporaryViaServiceOrCommand(netId, sessionEnd = false)
                null -> false
            }
        if (ok) ownedNetworks.forget(netId)
        return ok
    }

    /**
     * 静默加入车机热点（**两步式，全程 0 弹窗**）。
     *
     * 第一步：Shizuku（uid 2000）执行 `cmd wifi connect-network "<SSID>" wpa2 "<密码>"`，
     * 系统直接关联热点并把它存成普通网络——不经过 `WifiNetworkSpecifier`，
     * 因此**不触发系统确认框**（specifier 的弹窗是框架层强制行为，应用关不掉）。
     *
     * 第二步：用**不带 specifier** 的 `requestNetwork(TRANSPORT_WIFI)` 捕获刚连上的
     * WiFi 的 `Network` 句柄并绑定进程网络（[bindVerifiedAndRegister]）。没有 specifier，
     * 系统不会弹窗，也能立刻把车机 WiFi 的 `Network` 回调给我们。
     */
    fun joinCarWifiSilently(
        wifi: Iap2SenderSession.WifiConfiguration,
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean = { connectCancelled },
        targetBinding: String? = null,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
        trackSessionEnd: Boolean = false,
    ): CarWifiLink.JoinResult<N> =
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
            // 与 specifier 兜底路径共用同一把锁：两条路径都会 release + 重绑进程网络。
            // 持锁实现见 [joinCarWifiSilentlyLocked]。
            synchronized(wifiBindLock) {
                joinCarWifiSilentlyLocked(
                    wifi,
                    sleepFn,
                    roundCancelled,
                    targetBinding,
                    forceRejoin,
                    endpointFingerprint,
                    trackSessionEnd = trackSessionEnd,
                )
            }
        }

    /**
     * [joinCarWifiSilently] 的持锁实现（调用方必须持有 [wifiBindLock]）。
     *
     * [trackSessionEnd] 为 true 时把本轮 `connect-network` 新建的系统配置登记为会话末清理
     * （手机流量优先下用户确认的「切换并继续」；见 issue #312）。默认为 false：车机网络优先的
     * 静默路径本就按设计保存热点供下次自动重连，会话末不得删除。
     */
    fun joinCarWifiSilentlyLocked(
        wifi: Iap2SenderSession.WifiConfiguration,
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean = { connectCancelled },
        targetBinding: String? = null,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
        trackSessionEnd: Boolean = false,
    ): CarWifiLink.JoinResult<N> =
        asJoinRound(callerCancelled = isCancelled) { round ->
            val cancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            val connector = wifiConnector ?: return@asJoinRound CarWifiLink.JoinResult.Unavailable
            if (cancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
            val existing = connector.reusableNetwork
            if (!forceRejoin &&
                boundCarSsid == wifi.ssid &&
                existing != null &&
                !boundIdentityConflict(wifi, targetBinding, cancelled, endpointFingerprint)
            ) {
                appendLog("WIFI: 车机热点已就绪且网络通道已绑定——跳过重复加入")
                return@asJoinRound CarWifiLink.JoinResult.Joined(existing)
            }
            if (!ensureWifiEnabledSilently(sleepFn, cancelled)) return@asJoinRound CarWifiLink.JoinResult.Unavailable
            if (cancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
            val current = liveWifiSsid()
            val liveIdentityConflict =
                current == wifi.ssid && boundIdentityConflict(wifi, targetBinding, cancelled, endpointFingerprint)
            if (current == wifi.ssid && !liveIdentityConflict && !forceRejoin) {
                appendLog("WIFI: 手机已连在车机热点 \"${wifi.ssid}\"——直接建立网络通道并绑定")
            } else {
                if (liveIdentityConflict) {
                    appendLog("WIFI: [身份] 当前同名网络的安全类型/频道与目标不符——不直接绑定，按本轮凭据重新加入")
                }
                if (wifi.securityType != 0 && wifi.passphrase.isEmpty()) {
                    appendLog("WIFI: 车机安全类型=${wifi.securityType} 但没有密码——不合成开放热点，转手动/当前网络核对")
                    return@asJoinRound CarWifiLink.JoinResult.Unavailable
                }
                ui.phase(t(R.string.sc_silent_join, wifi.ssid))
                appendLog(
                    ">>> 静默加入车机热点 \"${wifi.ssid}\"（cmd wifi connect-network，0 弹窗；" +
                        "当前 ${wifiForLog(current, "未连接")}）",
                )
                val requireRejoinProof = liveIdentityConflict || forceRejoin
                val beforeBound = if (requireRejoinProof) existing else null
                val beforeVerified = if (requireRejoinProof) verifiedNetworkFor(wifi.ssid) else null
                val ownedBefore = prepareOwnedNetworkForJoin(wifi, targetBinding, cancelled, endpointFingerprint)
                if (cancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                // 未开身份实验且不登记会话末清理（CAR 静默路径按设计保存热点）时不必读列表；
                // 需要在会话末按 netId 清理（手机流量优先的「切换并继续」/实验）才先取差集基线。
                // 实验关闭时用无日志的 [savedNetworkRows]，避免把「[身份]」日志混进非实验路径。
                val preJoinRows =
                    when {
                        ownedBefore != null -> ownedBefore
                        identityRotationEnabled() -> savedNetworksForIdentity()
                        trackSessionEnd -> savedNetworkRows()
                        else -> null
                    }
                if (preJoinRows == null && (trackSessionEnd || identityRotationEnabled())) {
                    appendLog("WIFI: 无法读取 \"${wifi.ssid}\" 的系统保存状态——为防误删，不作会话末清除")
                }
                // 命令把连接投给 WifiService 就返回，exit=0 不代表已连上 —— 必须轮询 SSID
                val persistentMacCommand =
                    WifiConnectCommand.build(
                        wifi.ssid,
                        wifi.passphrase,
                        wifi.securityType,
                        macRandomization = "none",
                        forceWpa3ForLongName = forceWpa3LongName(),
                    )
                        ?: return@asJoinRound CarWifiLink.JoinResult.Unavailable
                if (cancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                val result = shell.exec(persistentMacCommand, 20_000L)
                if (!result.ok) {
                    appendLog(
                        "WIFI: connect-network 失败（exit=${result.exitCode} " +
                            "${result.output.take(80)}）",
                    )
                    return@asJoinRound CarWifiLink.JoinResult.Unavailable
                }
                // 命令已成功把车机热点写入系统配置：即使此时轮次被取消，也必须完成所有权登记。
                recordCreatedNetworks(
                    wifi,
                    targetBinding,
                    before = preJoinRows,
                    isCancelled = { false },
                    endpointFingerprint = endpointFingerprint,
                    alsoTrackAtSessionEnd = trackSessionEnd,
                )
                if (cancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                if (!waitForCarSsid(wifi.ssid, CAR_WIFI_JOIN_WAIT_MS, sleepFn, cancelled)) {
                    return@asJoinRound CarWifiLink.JoinResult.Unavailable
                }
                if (requireRejoinProof) {
                    val after = verifiedNetworkFor(wifi.ssid)
                    val liveProof = liveIdentityMatches(wifi, cancelled)
                    val changed = networkHandleChanged(beforeBound, beforeVerified, after)
                    if (liveProof != true || !changed) {
                        appendLog(
                            "WIFI: [身份] 无法证明本轮已关联到新网络" +
                                "（liveIdentityKnown=${liveProof == true} networkChanged=$changed）——不绑定旧句柄",
                        )
                        return@asJoinRound CarWifiLink.JoinResult.Unavailable
                    }
                }
            }
            if (cancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
            // SSID 已核对，但必须拿到同一张 Wi-Fi 的 Network 句柄再绑：通配 requestNetwork
            // 在两张 Wi-Fi 并存时可能先返回另一张（句柄交给用户确认路径去取）。
            val verified = verifiedNetworkFor(wifi.ssid)
            if (verified == null) {
                appendLog("WIFI: 已连在车机热点但拿不到核验过的 Network 句柄——转用户确认，不发起通配绑定")
                return@asJoinRound CarWifiLink.JoinResult.Unavailable
            }
            val bound = bindVerifiedAndRegister(wifi.ssid, verified, cancelled, null)
            val network = connector.currentNetwork
            if (cancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
            if (bound && network != null) {
                rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
                CarWifiLink.JoinResult.Joined(network)
            } else {
                CarWifiLink.JoinResult.Unavailable
            }
        }

    /**
     * 绑定已核对 SSID 的目标网络：只使用 [verifiedNetworkFor] 返回的同一 Network 句柄。
     * 拿不到句柄时请用户确认当前网络（[confirmCurrent]），绝不回退到通配 requestNetwork。
     */
    private fun bindVerifiedCarWifi(
        ssid: String,
        source: String,
        isCancelled: () -> Boolean = { connectCancelled },
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        onResult: (Boolean) -> Unit,
    ) {
        val round = roundForEntry(isCancelled)
        val cancelled = { isCancelled() || round.isCancelled }
        if (cancelled()) {
            onResult(false)
            return
        }
        val verified = wifiConnector?.confirmNetwork { verifiedNetworkFor(ssid) }
        if (verified != null) {
            onResult(bindConfirmedWifi(ssid, verified, cancelled))
            return
        }
        appendLog("WIFI: [$source] 已核对 SSID 但拿不到唯一的 Network 句柄——请求用户确认当前网络")
        confirmCurrentWifiThenContinue(ssid, source, null, cancelled, sleepFn, awaitLatchFn, onResult)
    }

    /** WLAN 关着时经 Shizuku 直接打开（`cmd wifi set-wifi-enabled`），返回是否已开启。 */
    fun ensureWifiEnabledSilently(
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean = { connectCancelled },
    ): Boolean =
        asJoinRound(callerCancelled = isCancelled) { round ->
            val cancelled = { isCancelled() || round.isCancelled }
            if (cancelled()) return@asJoinRound false
            if (!shellWifiDisabled()) return@asJoinRound true
            if (cancelled()) return@asJoinRound false
            appendLog("WIFI: WLAN 未开启——经 Shizuku 打开（cmd wifi set-wifi-enabled enabled，免手动）")
            if (cancelled()) return@asJoinRound false
            val result = shell.exec("cmd wifi set-wifi-enabled enabled", 8_000L)
            if (!result.ok) {
                appendLog("WIFI: 打开 WLAN 失败（exit=${result.exitCode} ${result.output.take(60)}）")
                return@asJoinRound false
            }
            if (cancelled()) return@asJoinRound false
            val deadline = uptimeMillis() + WIFI_ENABLE_WAIT_MS
            while (uptimeMillis() < deadline && !cancelled()) {
                if (!shellWifiDisabled()) return@asJoinRound true
                sleepFn(500)
            }
            if (shellWifiDisabled()) {
                appendLog("WIFI: 等待 WLAN 开启超时（${WIFI_ENABLE_WAIT_MS / 1000}s）")
                return@asJoinRound false
            }
            true
        }

    /** 轮询 `cmd wifi status` 直到关联到 [ssid]（可取消）。 */
    fun waitForCarSsid(
        ssid: String,
        timeoutMs: Long,
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean = { connectCancelled },
    ): Boolean =
        asJoinRound(callerCancelled = isCancelled) { round ->
            val cancelled = { isCancelled() || round.isCancelled }
            val deadline = uptimeMillis() + timeoutMs
            var lastLogAt = 0L
            var current: String? = null
            while (uptimeMillis() < deadline) {
                if (cancelled()) return@asJoinRound false
                current = liveWifiSsid()
                if (current == ssid) {
                    appendLog("WIFI: 已切到车机热点 \"$ssid\"")
                    return@asJoinRound true
                }
                val now = uptimeMillis()
                if (now - lastLogAt >= 3_000L) {
                    lastLogAt = now
                    ui.phase(t(R.string.sc_switching, ssid))
                    appendLog("WIFI: 等待切换到车机热点（当前 ${wifiForLog(current, "未连接")}）…")
                }
                sleepFn(500)
            }
            appendLog("WIFI: 等待切换到车机热点超时（当前 ${wifiForLog(current, "未连接")}）")
            false
        }

    /**
     * 用应用专属网络（`WifiNetworkSpecifier`）加入车机热点，成功后进程网络已绑定。
     *
     * 该网络只对本进程可见、不保存、不成为默认网络，但首次加入会弹系统确认框。
     * 手机流量优先时会禁用「直接采用系统现有 Wi-Fi」与 connect-network 兜底，
     * 避免偏好被保存网络或 ROM 自动切网绕过。
     */
    fun joinCarWifiSpecifier(
        wifi: Iap2SenderSession.WifiConfiguration,
        allowExistingSystemWifi: Boolean = true,
        allowSystemFallback: Boolean = true,
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        isCancelled: () -> Boolean = { connectCancelled },
        targetBinding: String? = null,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
    ): CarWifiLink.JoinResult<N> =
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            val connector = wifiConnector ?: return@asJoinRound CarWifiLink.JoinResult.Unavailable
            if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
            val requireReceiverBand = !allowExistingSystemWifi && WifiIdentity.bandForChannel(wifi.channel) != null
            if (allowExistingSystemWifi && !forceRejoin && liveWifiMatches(wifi.ssid) == true) {
                if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                if (boundIdentityConflict(wifi, targetBinding, roundCancelled, endpointFingerprint)) {
                    appendLog("WIFI: [身份] 当前同名网络的 binding/安全类型/频道与目标不符——不直接绑定现有连接")
                } else {
                    if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                    appendLog("WIFI: 系统已连接同一局域网 \"${wifi.ssid}\"——直接绑定现有 Wi-Fi，跳过加入请求")
                    val existing =
                        bindExistingCarWifi(connector, wifi.ssid, sleepFn = sleepFn, isCancelled = roundCancelled)
                    if (existing != null) {
                        if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                        boundCarSsid = wifi.ssid
                        rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
                        ui.phase(t(R.string.sc_bound_existing))
                        reannounce(wifi.ssid, true, existing)
                        appendLog(">>> 现有 Wi-Fi 已绑定，ctrl 广播已重新注册，等待车机邀请")
                        return@asJoinRound CarWifiLink.JoinResult.Joined(existing)
                    }
                    appendLog("WIFI: 检测到同一局域网，但现有 Wi-Fi 网络通道绑定失败——继续尝试专用网络")
                }
            }
            ui.phase(t(R.string.sc_joining_no_data, wifi.ssid))
            appendLog(
                ">>> 以应用专属网络加入 \"${wifi.ssid}\"（不保存为系统 WiFi，其它应用继续走 4G/5G）",
            )
            val previousActiveForce = activeForceRejoin.get()
            val previousActiveFingerprint = activeEndpointFingerprint.get()
            activeForceRejoin.set(forceRejoin)
            if (endpointFingerprint != null) activeEndpointFingerprint.set(endpointFingerprint)
            val result =
                try {
                    synchronized(wifiBindLock) {
                        if (roundCancelled()) {
                            CarWifiLink.JoinResult.Unavailable
                        } else {
                            val existing =
                                if (forceRejoin) {
                                    null
                                } else {
                                    boundNetworkFor(wifi, !allowExistingSystemWifi, targetBinding, endpointFingerprint)
                                }
                            if (existing != null) {
                                appendLog("WIFI: 应用专属网络已在位——跳过重复加入")
                                CarWifiLink.JoinResult.Joined(existing)
                            } else {
                                connector.joinCarPlayNetwork(
                                    ssid = wifi.ssid,
                                    passphrase = wifi.passphrase,
                                    securityType = wifi.securityType,
                                    channel = wifi.channel,
                                    receiverIdentity = joinTarget(wifi, targetBinding, endpointFingerprint),
                                    timeoutMillis = SPECIFIER_JOIN_TIMEOUT_MS,
                                    requireReceiverBand = requireReceiverBand,
                                    localOnly = !allowExistingSystemWifi,
                                    isCancelled = roundCancelled,
                                    quickFallback =
                                        if (allowSystemFallback) {
                                            (
                                                {
                                                    specifierQuickFallback(
                                                        wifi,
                                                        sleepFn,
                                                        roundCancelled,
                                                    )
                                                }
                                            )
                                        } else {
                                            null
                                        },
                                    deepFallback =
                                        if (allowSystemFallback) {
                                            (
                                                {
                                                    specifierDeepFallback(
                                                        wifi,
                                                        sleepFn,
                                                        roundCancelled,
                                                    )
                                                }
                                            )
                                        } else {
                                            null
                                        },
                                    userChoicePending = userChoicePending,
                                    awaitLatch = awaitLatchFn,
                                )
                            }
                        }
                    }
                } finally {
                    if (previousActiveForce == null) activeForceRejoin.remove() else activeForceRejoin.set(previousActiveForce)
                    if (previousActiveFingerprint == null) {
                        activeEndpointFingerprint.remove()
                    } else {
                        activeEndpointFingerprint.set(previousActiveFingerprint)
                    }
                }
            if (result is CarWifiLink.JoinResult.Joined) {
                if (roundCancelled() || connector.currentNetwork != result.network) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                boundCarSsid = wifi.ssid
                rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
                ui.phase(t(R.string.sc_joined))
                // 关键时机：bindProcessToNetwork 完成后再注册，车机才能看到 ctrl 广播
                reannounce(wifi.ssid, true, result.network)
                appendLog(">>> WiFi 已加入车机热点（应用专属网络），ctrl 广播已重新注册，等待车机 ctrl 邀请")
            } else if (allowExistingSystemWifi && result !is CarWifiLink.JoinResult.Blocked && !roundCancelled()) {
                appendLog("WIFI: 应用专属网络加入未成功（${result.javaClass.simpleName}）")
                // 兜底：系统里保存过该热点时，系统可能已自动全局连上它——specifier 挂起
                // 的形态下这条近路反而最稳（2026-10-22 真机：用户选「保留系统网络」+
                // Android 16 specifier 永久 pending）。校验当前 SSID 后直接绑定现有连接。
                val currentSsid = liveWifiSsid()
                if (!forceRejoin &&
                    currentSsid == wifi.ssid &&
                    !boundIdentityConflict(wifi, targetBinding, roundCancelled, endpointFingerprint)
                ) {
                    appendLog("WIFI: 系统当前已连着 \"$currentSsid\"——直接绑定现有连接（保存网络自动连上的近路）")
                    // bindCurrentWifi 异步回调：短等绑定完成（回调很快，系统已在网）
                    if (bindExistingCarWifi(connector, wifi.ssid, sleepFn = sleepFn, isCancelled = isCancelled) != null) {
                        if (roundCancelled()) return@asJoinRound CarWifiLink.JoinResult.Unavailable
                        boundCarSsid = wifi.ssid
                        rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
                        ui.phase(t(R.string.sc_joined))
                        reannounce(wifi.ssid, true, connector.currentNetwork)
                        appendLog(">>> WiFi 已绑定现有 \"$currentSsid\" 连接，ctrl 广播已重新注册")
                        return@asJoinRound CarWifiLink.JoinResult.Joined(connector.currentNetwork!!)
                    }
                    appendLog("WIFI: 绑定现有连接未成功——按失败处理")
                }
            }
            result
        }

    /**
     * specifier 挂起时的快速兜底（首窗 5s 零回调后调用，运行于连接流程线程）。
     *
     * @return 已绑定并可直接使用的网络；null = 未命中（调用方继续重发 specifier）。
     */
    fun specifierQuickFallback(
        wifi: Iap2SenderSession.WifiConfiguration,
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean = { connectCancelled },
    ): N? {
        return asJoinRound(callerCancelled = isCancelled) { round ->
            if (isCancelled()) return null
            if (round.isCancelled) return null
            if (activeForceRejoin.get() == true) {
                appendLog("WIFI: [身份] 快速兜底处于强制重入网轮次——不绑定旧 currentNetwork")
                return null
            }
            if (!shellWifiReady()) return null
            val connector = wifiConnector ?: return null
            val current = liveWifiSsid()
            if (current != wifi.ssid) return null
            val fingerprint = activeEndpointFingerprint.get()
            val cancelled = { isCancelled() || round.isCancelled }
            if (boundIdentityConflict(wifi, isCancelled = cancelled, endpointFingerprint = fingerprint)) {
                appendLog("WIFI: [身份] 快速兜底的同名网络 binding/安全类型/频道与目标不符——不直接绑定")
                return null
            }
            if (cancelled()) return null
            appendLog("WIFI: 系统已连着 \"$current\"——直接绑定（快速兜底）")
            val network = bindExistingCarWifi(connector, wifi.ssid, sleepFn = sleepFn, isCancelled = isCancelled)
            if (network != null) {
                if (cancelled()) return null
                boundCarSsid = wifi.ssid
                rememberBoundIdentity(wifi, endpointFingerprint = fingerprint)
            }
            network
        }
    }

    /**
     * specifier 重发窗也无回调后的深度兜底：`cmd wifi connect-network` 直连热点。
     *
     * 清理登记以命令前的 `list-networks` 为差集基线：命令成功即登记本轮新建的 netId 供会话末
     * 清理（不依赖身份实验）。该 SSID 在本轮**之前**就已保存在系统里、或保存状态不可读时
     * **不登记**，防止误删用户决定保留的网络。旧的 SSID 级 [shellFallbackCleanupSsid] 通道
     * 已不再由本方法写入：所有新建配置都按 netId 登记，SSID 级删除无法区分用户网络。
     */
    fun specifierDeepFallback(
        wifi: Iap2SenderSession.WifiConfiguration,
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean = { connectCancelled },
    ): N? {
        return asJoinRound(callerCancelled = isCancelled) { round ->
            if (isCancelled()) return null
            if (round.isCancelled) return null
            val cancelled = { isCancelled() || round.isCancelled }
            if (activeForceRejoin.get() == true) {
                appendLog("WIFI: [身份] 深度兜底处于强制重入网轮次——不绑定旧 currentNetwork")
                return null
            }
            if (!shellWifiReady()) return null
            val connector = wifiConnector ?: return null
            val endpointFingerprint = activeEndpointFingerprint.get()
            val hasBoundHistory = lastBoundIdentity != null
            if (hasBoundHistory &&
                boundIdentityConflict(wifi, isCancelled = cancelled, endpointFingerprint = endpointFingerprint)
            ) {
                appendLog("WIFI: [身份] 深度兜底检测到 binding/安全类型/频道/端点身份冲突——不绑定旧 currentNetwork")
                return null
            }
            if (cancelled()) return null
            appendLog(
                "WIFI: specifier 两窗均无回调——深度兜底 connect-network 直连 \"${wifi.ssid}\"" +
                    "（本轮窗口大概率已过，为下一轮占位）",
            )
            if (wifi.securityType != 0 && wifi.passphrase.isEmpty()) {
                appendLog("WIFI: 车机安全类型=${wifi.securityType} 但没有密码——不合成开放热点，跳过深度兜底")
                return null
            }
            if (cancelled()) return null
            val ownedBefore = prepareOwnedNetworkForJoin(wifi, isCancelled = cancelled, endpointFingerprint = endpointFingerprint)
            if (cancelled()) return null
            // 只读一次系统列表：既是命令前的差集基线，也是“此前已保存”判定依据。
            // 用无日志的 [savedNetworkRows]：读失败由下面的“无法读取…保存状态”统一说明。
            val preJoinRows = ownedBefore ?: savedNetworkRows()
            val savedIds = preJoinRows?.filter { it.ssid == wifi.ssid }?.map { it.netId }?.distinct()
            val preExisting = savedIds == null || savedIds.isNotEmpty()
            val command =
                WifiConnectCommand.build(
                    wifi.ssid,
                    wifi.passphrase,
                    wifi.securityType,
                    macRandomization = "none",
                    forceWpa3ForLongName = forceWpa3LongName(),
                ) ?: return null
            if (cancelled()) return null
            val r = shell.exec(command, 10_000L)
            if (!r.ok) {
                appendLog("WIFI: connect-network 失败（${r.output.take(80)}）")
                return null
            }
            // 命令已成功保存热点：取消只能阻止后续动作，不能丢失清理/所有权登记。
            // 未开身份实验时 `prepareOwnedNetworkForJoin` 返回 null，此时也必须按 before/after
            // netId 差集登记会话末清理——experiment 关闭不应让 connect-network 配置跨会话残留。
            recordCreatedNetworks(
                wifi,
                before = preJoinRows,
                isCancelled = { false },
                sessionEndCleanup = true,
                endpointFingerprint = endpointFingerprint,
                alsoTrackAtSessionEnd = true,
            )
            when {
                preJoinRows == null ->
                    appendLog("WIFI: 无法读取 \"${wifi.ssid}\" 的系统保存状态——为防误删，不作会话末清除")
                preExisting ->
                    appendLog("WIFI: \"${wifi.ssid}\" 此前已保存在系统（用户选过保留）——不作会话末清除")
                identityRotationEnabled() ->
                    appendLog("WIFI: [身份] 新存配置仅按 netId 归属清理，不登记 SSID 级会话末清除")
            }
            if (cancelled()) return null
            // 轮询切网完成（断旧网/关联/DHCP，实测 2-10s）
            repeat(30) {
                if (isCancelled()) return null
                if (round.isCancelled) return null
                sleepFn(300)
                if (isCancelled()) return null
                if (round.isCancelled) return null
                if (liveWifiSsid() == wifi.ssid) {
                    val network = bindExistingCarWifi(connector, wifi.ssid, sleepFn = sleepFn, isCancelled = isCancelled)
                    if (network != null) {
                        if (cancelled()) return null
                        boundCarSsid = wifi.ssid
                        rememberBoundBinding(targetBindingOf(wifi))
                        appendLog("WIFI: connect-network 已连上 \"${wifi.ssid}\"")
                    }
                    return network
                }
            }
            if (cancelled()) return null
            appendLog("WIFI: connect-network 后 9s 未切到车机热点——按失败返回（系统网络已登记，会话末清除）")
            null
        }
    }

    /**
     * 非 Shizuku 持久 MAC 入网：提交 `WifiNetworkSuggestion`（Android 默认按 SSID 固定持久 MAC，
     * 避免 `WifiNetworkSpecifier` 每次生成全新随机 MAC 导致车机重连不认设备），短等系统关联后核验绑定。
     * null 表示未提交建议或已撤回与其他系统 Wi-Fi 竞争的本地建议，允许调用方发起应用专属请求。
     */
    private fun joinCarWifiBySuggestion(
        wifi: Iap2SenderSession.WifiConfiguration,
        localOnly: Boolean,
        recheckOnRescan: Boolean,
        shellReady: Boolean,
        round: WifiJoinRound,
        allowSpecifier: Boolean = true,
        targetBinding: String? = null,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean,
    ): CarWifiLink.JoinResult<N>? {
        val connector = wifiConnector ?: return null

        fun halted(): Boolean = isCancelled() || round.isCancelled

        fun systemWifiState(): CarWifiLink.SystemWifiState? =
            if (localOnly && allowSpecifier && !forceRejoin && !halted()) connector.systemActiveWifiState(wifi.ssid) else null

        fun needsPrivateJoin(state: CarWifiLink.SystemWifiState?): Boolean {
            if (state == CarWifiLink.SystemWifiState.OTHER) return true
            if (state != CarWifiLink.SystemWifiState.TARGET || halted()) return false
            val saved = connector.trustedWifiNetwork(wifi.ssid) ?: return false
            return connector.matchesReceiverNetwork(
                saved,
                wifi.ssid,
                effectiveSavedSecurityTypeOf(wifi),
                wifi.channel,
                joinTarget(wifi, targetBinding, endpointFingerprint),
            )
        }

        fun proceedToPrivateJoin(timedOut: Boolean = false): CarWifiLink.JoinResult<N>? {
            if (halted() || connector !== wifiConnector) return CarWifiLink.JoinResult.Unavailable
            if (timedOut) appendLog("WIFI: 持久 MAC 网络建议 ${SUGGESTION_JOIN_WAIT_MS / 1000}s 内未关联，撤回本应用的目标建议")
            appendLog("WIFI: 手机流量优先且已有系统 Wi-Fi，改用应用专属网络")
            return null
        }

        fun withdrawForPrivateJoin(timedOut: Boolean = false): CarWifiLink.JoinResult<N>? {
            connector.clearCarPlayNetworkSuggestions(wifi.ssid) { !halted() && connector === wifiConnector }
            return proceedToPrivateJoin(timedOut)
        }

        val initialState = systemWifiState()
        val privateJoin = needsPrivateJoin(initialState)
        val owner =
            if (localOnly && !privateJoin) {
                CarWifiLink.SuggestionOwner(wifi.channel, effectiveSavedSecurityTypeOf(wifi), allowBindRetry = initialState != null)
            } else {
                null
            }

        fun ownsSuggestion() = owner == null || (connector === wifiConnector && connector.ownsSuggestion(owner))

        fun unavailable(candidate: CarWifiLink.SuggestionCandidate<N>? = null): CarWifiLink.JoinResult<N> {
            if (owner == null) return CarWifiLink.JoinResult.Unavailable
            if (!halted()) {
                val state = if (connector === wifiConnector) connector.suggestionState(owner) else CarWifiLink.SuggestionState.SUPERSEDED
                val revoked = state == CarWifiLink.SuggestionState.ACCESS_REVOKED
                if (revoked && candidate == null) connector.releaseLocalSuggestion(owner)
                if (revoked || state == CarWifiLink.SuggestionState.SUPERSEDED || candidate?.replaced() == true) round.cancel()
            }
            if (candidate != null) {
                round.rejectedSuggestionNetwork = candidate.network
                candidate.rollback {
                    if (connector === wifiConnector && boundCarSsid == wifi.ssid) boundCarSsid = null
                }
            }
            return CarWifiLink.JoinResult.Unavailable
        }

        val requireReceiverBand = localOnly && WifiIdentity.bandForChannel(wifi.channel) != null
        val handoff = owner?.takeIf { initialState != null }?.let { WifiSuggestionHandoff { connector.reserveUnboundSuggestion(it) } }
        val releaseSuggestion: AutoCloseable
        var beforeBound: N? = null
        var beforeVerified: N? = null
        var trustedSavedNoticeLogged = false
        synchronized(wifiBindLock) {
            if (halted()) return CarWifiLink.JoinResult.Unavailable
            val pending = connector.pendingNetwork
            if (pending != null && boundCarSsid == wifi.ssid && !forceRejoin) {
                round.rejectedSuggestionNetwork = pending
                return CarWifiLink.JoinResult.Unavailable
            }
            val existing =
                if (forceRejoin) {
                    null
                } else {
                    boundNetworkFor(wifi, localOnly, targetBinding, endpointFingerprint)
                }
            if (existing != null) {
                appendLog("WIFI: 已绑定车机热点，跳过重复绑定")
                return CarWifiLink.JoinResult.Joined(existing)
            }
            if (privateJoin) return withdrawForPrivateJoin()
            beforeBound = if (forceRejoin) connector.currentNetwork else null
            beforeVerified = if (forceRejoin) verifiedNetworkFor(wifi.ssid) else null
            if (handoff != null && !joinRounds.setSuggestionHandoff(round, handoff)) return CarWifiLink.JoinResult.Unavailable
            val suggestionAccepted =
                connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, localOnly, owner)
            if (!suggestionAccepted) {
                handoff?.submitted(false)
                return null
            }
            releaseSuggestion = connector.captureSuggestionRelease()
            if (localOnly && !forceRejoin) {
                // 手机流量优先：本轮提交的是 local-only（不可当互联网）建议。系统里同名的
                // 用户/系统保存网络是另一张 trusted 网络，直接采用就等于让系统继续把车机热点
                // 当默认网络（issue #312）。这里只接受建议请求/应用专属网络核验过的句柄。
                val trustedSaved =
                    connector
                        .trustedWifiNetwork(wifi.ssid)
                        ?.takeIf { connector.matchesReceiverBand(it, wifi.channel) }
                if (trustedSaved != null) {
                    trustedSavedNoticeLogged = true
                    appendLog(
                        "NETWORK: 手机流量优先——系统保存的同名车机热点不采用为互联网网络" +
                            "（等待本地建议或应用专属网络）",
                    )
                }
            }
        }
        handoff?.submitted(true)
        if (handoff != null && round.isCancelled) return CarWifiLink.JoinResult.Unavailable
        triggerFullChannelScanForSuggestion(shellReady, connector)
        if (isCancelled() && !round.isCancelled) {
            synchronized(wifiBindLock) {
                if (isCancelled() && !round.isCancelled && ownsSuggestion()) releaseSuggestion.close()
            }
            return CarWifiLink.JoinResult.Unavailable
        }
        if (halted()) {
            return CarWifiLink.JoinResult.Unavailable
        }

        fun sample(
            network: N,
            fromCallback: Boolean = false,
        ): CarWifiLink.SuggestionCandidate<N> {
            if (handoff != null) joinRounds.setSuggestionHandoff(round, null)
            return owner?.let {
                connector.sampleSuggestion(it, network, fromCallback) { halted() || connector !== wifiConnector }
            } ?: CarWifiLink.SuggestionCandidate(network)
        }

        fun matchedSuggestion() = owner?.let { connector.matchedSuggestion(it) }?.let { sample(it, fromCallback = true) }

        fun verifiedSuggestion(): CarWifiLink.SuggestionCandidate<N>? {
            val candidate =
                if (requireReceiverBand) {
                    connector.verifiedWifiNetwork(wifi.ssid)?.takeIf { connector.matchesReceiverBand(it, wifi.channel) }
                } else {
                    verifiedNetworkFor(wifi.ssid)
                }
            // local-only 建议轮询（含 forceRejoin 与 verifiedNetworkFor 分支）只接受非 trusted 句柄：
            // 系统保存的同名车机热点仍可能是 activeNetwork，拿到同一 trusted 句柄时继续等待新建议/专属网络。
            if (localOnly && candidate != null && connector.isTrustedWifiNetwork(candidate)) {
                if (!trustedSavedNoticeLogged) {
                    trustedSavedNoticeLogged = true
                    appendLog(
                        "NETWORK: 手机流量优先——系统保存的同名车机热点不采用为互联网网络" +
                            "（等待本地建议或应用专属网络）",
                    )
                }
                return null
            }
            return candidate?.takeUnless { halted() }?.let { sample(it) }
        }

        fun bindSuggestion(candidate: CarWifiLink.SuggestionCandidate<N>): CarWifiLink.JoinResult<N> {
            val verified = candidate.network
            val target = owner?.let { joinTarget(wifi, targetBinding, endpointFingerprint) }

            fun invalid() = halted() || connector !== wifiConnector || !candidate.check(false)

            fun validBinding(commit: Boolean = false): Boolean {
                if (halted() || connector !== wifiConnector || connector.currentNetwork != verified) return false
                if (owner != null &&
                    (
                        connector.isTrustedWifiNetwork(verified) ||
                            !connector.matchesReceiverNetwork(verified, wifi.ssid, owner.securityType, owner.channel, target)
                    )
                ) {
                    return false
                }
                return !halted() && candidate.check(commit)
            }

            if (invalid()) return unavailable(candidate)
            if (forceRejoin) {
                val liveProof = liveIdentityMatches(wifi, { halted() })
                val changed = networkHandleChanged(beforeBound, beforeVerified, verified)
                if (liveProof != true || !changed) {
                    appendLog(
                        "WIFI: [身份] 持久 MAC 建议未能证明本轮切到目标网络" +
                            "（liveIdentityKnown=${liveProof == true} networkChanged=$changed）——不绑定旧句柄",
                    )
                    releaseSuggestion.close()
                    return CarWifiLink.JoinResult.Unavailable
                }
            }
            val registered =
                if (localOnly) {
                    bindLocalCandidate(connector, wifi, candidate, targetBinding, endpointFingerprint, ::invalid)
                } else {
                    bindVerifiedAndRegister(wifi.ssid, verified, { halted() }, null)
                }
            if (!registered || !validBinding()) return unavailable(candidate)
            appendLog("WIFI: 已通过持久 MAC 网络建议加入 \"${wifi.ssid}\"（无需 Shizuku，重连保持固定 MAC）")
            if (!validBinding()) return unavailable(candidate)
            boundCarSsid = wifi.ssid
            reannounce(wifi.ssid, true, verified)
            if (!validBinding(commit = !round.deferSuggestionCommit)) return unavailable(candidate)
            if (owner != null && round.deferSuggestionCommit) {
                round.pendingSuggestion = { success ->
                    if (success && validBinding(commit = true)) {
                        true
                    } else {
                        unavailable(candidate)
                        false
                    }
                }
            }
            round.rejectedSuggestionNetwork = null
            rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
            return CarWifiLink.JoinResult.Joined(verified)
        }

        fun withdrawOrBind(timedOut: Boolean = false): CarWifiLink.JoinResult<N>? {
            if (owner == null) return withdrawForPrivateJoin(timedOut)
            return when (val result = connector.withdrawLocalSuggestion(wifi.ssid, owner) { !halted() && connector === wifiConnector }) {
                is CarWifiLink.SuggestionWithdrawal.Candidate -> bindSuggestion(sample(result.network, fromCallback = true))
                CarWifiLink.SuggestionWithdrawal.Withdrawn -> proceedToPrivateJoin(timedOut)
                CarWifiLink.SuggestionWithdrawal.Superseded -> unavailable()
            }
        }

        var lastScanAt = uptimeMillis()
        val deadline = lastScanAt + SUGGESTION_JOIN_WAIT_MS
        while (!halted() && uptimeMillis() < deadline) {
            if (!ownsSuggestion()) return unavailable()
            var verified = verifiedSuggestion()
            val now = uptimeMillis()
            val rescanDue = now - lastScanAt >= SUGGESTION_RESCAN_INTERVAL_MS
            if (verified == null && rescanDue && recheckOnRescan && initialState != null && owner != null && now < deadline) {
                val systemState = systemWifiState()
                if (halted() || !ownsSuggestion()) return unavailable()
                appendLog("WIFI: 持久 MAC 建议等待复核 初始=$initialState 当前=$systemState")
                if (needsPrivateJoin(systemState)) {
                    verified = verifiedSuggestion()
                    if (halted()) return unavailable(verified)
                    if (verified == null) verified = matchedSuggestion() ?: return synchronized(wifiBindLock) { withdrawOrBind() }
                }
                if (verified == null && uptimeMillis() >= deadline) break
            }
            if (verified != null) return synchronized(wifiBindLock) { bindSuggestion(verified) }
            if (rescanDue) {
                lastScanAt = now
                triggerFullChannelScanForSuggestion(shellReady, connector)
            }
            sleepFn(500L)
        }
        if (halted()) {
            return CarWifiLink.JoinResult.Unavailable
        }
        val switchToPrivate = needsPrivateJoin(systemWifiState())
        if (halted()) return CarWifiLink.JoinResult.Unavailable
        val finalCandidate = if (switchToPrivate) matchedSuggestion() else null
        synchronized(wifiBindLock) {
            if (finalCandidate != null) return bindSuggestion(finalCandidate)
            if (halted() || !ownsSuggestion()) return unavailable()
            if (switchToPrivate) return withdrawOrBind(timedOut = true)
            releaseSuggestion.close()
        }
        appendLog("WIFI: 持久 MAC 网络建议 ${SUGGESTION_JOIN_WAIT_MS / 1000}s 内未关联，本轮入网失败")
        return CarWifiLink.JoinResult.Unavailable
    }

    /**
     * 蓝牙刚连上目标车机时，若有本地持久化的热点凭据，提前提交持久 MAC 建议并触发全信道扫描，
     * 绕过部分 ROM（如 HyperOS）的 partial scan 跳过 5G 高信道，缩短 0x5703 到手后的入网等待。
     */
    fun prewarmPersistentSuggestion(
        wifi: Iap2SenderSession.WifiConfiguration,
        localOnly: Boolean = true,
    ) {
        if (connectCancelled) return
        val connector = wifiConnector ?: return
        val targetBinding = wifi.observation?.binding
        if (connector.pendingNetwork != null && boundCarSsid == wifi.ssid) return
        if (boundNetworkFor(wifi, localOnly = localOnly, targetBinding = targetBinding) != null) return
        val shellReady = shellWifiReady()
        if (connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, localOnly)) {
            appendLog("WIFI: 蓝牙预热持久 MAC 建议并触发全信道扫描 \"${wifi.ssid}\" ch=${wifi.channel}")
            triggerFullChannelScanForSuggestion(shellReady, connector)
        } else if (localOnly && WifiIdentity.bandForChannel(wifi.channel) != null) {
            triggerFullChannelScanForSuggestion(shellReady, connector)
        }
    }

    private fun triggerFullChannelScanForSuggestion(
        shellReady: Boolean,
        connector: CarWifiLink<N>,
    ) {
        if (shellReady) {
            runCatching { shell.exec("cmd wifi start-scan", 5_000L) }
        } else {
            connector.triggerWifiScan()
        }
    }

    /** 绑定当前已连接的 WiFi 并短等绑定完成（兜底路径共用）。返回绑定的网络或 null。 */
    fun bindExistingCarWifi(
        connector: CarWifiLink<N>,
        ssid: String,
        verifySsid: Boolean = true,
        sleepFn: (Long) -> Unit = sleep,
        isCancelled: () -> Boolean = { connectCancelled },
    ): N? {
        val round = roundForEntry(isCancelled)
        val cancelled = { isCancelled() || round.isCancelled }
        if (cancelled()) return null
        val pending = connector.pendingNetwork
        val verifiedNetwork = if (verifySsid) verifiedNetworkFor(ssid) else connector.currentWifiNetwork()
        if (verifiedNetwork != null) {
            if (cancelled() || verifiedNetwork == pending || !connector.canBindVerifiedNetwork(verifiedNetwork)) return null
            return if (connector.bindVerifiedNetwork(verifiedNetwork, ssid)) verifiedNetwork else null
        }
        // 用户确认的是当前网络；拿不到当前句柄时不能请求并绑定任意 Wi-Fi。
        if (!verifySsid) return null
        if (cancelled()) return null
        val bound = CompletableFuture<N?>()
        // ssidHint：绑定断开（熄火）时经 onNetworkLost 通知会话层——兜底入网是主路径，
        // 不通知的话英雄卡停在「已连接」、会话拖到心跳超时才死
        val owner = connector.bindCurrentWifi(ssid, expectedSsid = ssid, isCancelled = cancelled, onResult = bound::complete)
        var accepted = false
        try {
            val waitUntil = uptimeMillis() + 3_000
            while (!bound.isDone && uptimeMillis() < waitUntil && !cancelled()) {
                sleepFn(100)
            }
            val network = bound.getNow(null) ?: return null
            if (connector.currentNetwork != network || cancelled()) return null
            accepted = true
            return network
        } finally {
            if (!accepted) owner.close()
        }
    }

    /** Shizuku 就绪才可跑 `cmd wifi`（与其它 shell 调用同一守卫）。 */
    private fun shellWifiReady(): Boolean = shellReady()

    /**
     * 系统里已保存同名热点时，询问用户是否清除（**不擅自删除**）。
     *
     * 每个 SSID 每个进程只问一次；保持原未调用状态，不因抽取接入热路径。
     */
    fun promptForgetSavedNetworkIfAny(
        ssid: String,
        targetBinding: String? = null,
    ) {
        if (!forgetPromptHandled.add(ssid)) return
        if (identityRotationEnabled()) {
            promptForgetOwnedNetworkIfAny(ssid, targetBinding)
            return
        }
        val beforeRows =
            synchronized(wifiBindLock) {
                savedNetworkRows()
            } ?: return
        val ids = beforeRows.filter { it.ssid == ssid }.map { it.netId }.distinct()
        if (ids.isEmpty()) return
        appendLog(
            "WIFI: 系统里已保存热点 \"$ssid\"（netId=${ids.joinToString(",")}）" +
                "——询问用户是否清除（保留也能正常连接）",
        )
        val forget =
            askWifiJoinChoice(
                CarWifiDialogPrompt(
                    title = t(R.string.sc_saved_title),
                    message =
                        t(R.string.sc_saved_body, ssid),
                    positive = t(R.string.sc_saved_forget),
                    negative = t(R.string.sc_saved_keep),
                ),
            )
        if (connectCancelled) return
        when (forget) {
            true -> {
                synchronized(wifiBindLock) {
                    val afterRows = savedNetworkRows().orEmpty()
                    ids.forEach { id ->
                        val before = beforeRows.firstOrNull { it.netId == id && it.ssid == ssid } ?: return@forEach
                        val after =
                            afterRows.firstOrNull {
                                it.netId == id && it.ssid == before.ssid && it.security == before.security
                            } ?: return@forEach
                        val result = shell.exec("cmd wifi forget-network $id", 5_000L)
                        appendLog(
                            "WIFI: 已按用户选择清除系统级保存的热点 \"$ssid\"（netId=$id ok=${result.ok}）",
                        )
                    }
                }
            }

            false -> appendLog("WIFI: 用户选择保留系统保存的 \"$ssid\"——继续以应用专属网络连接")

            // 无人应答（UI 不在前台）：按「保留」处理，绝不在用户未确认时删网络
            null -> appendLog("WIFI: 无人应答是否清除保存的网络——按保留处理（不改用户配置）")
        }
    }

    /** C2-3：只删除本进程登记为 App 自建的 netId，用户保存的同名网络保持不动。 */
    private fun promptForgetOwnedNetworkIfAny(
        ssid: String,
        targetBinding: String?,
    ) {
        val ids =
            synchronized(wifiBindLock) {
                val present = savedNetworksForIdentity() ?: return
                ownedNetworks.ownedIds(targetBinding, ssid, present)
            }
        if (ids.isEmpty()) {
            appendLog("WIFI: [身份] 该目标热点不属于本进程创建且 binding 已确认的配置——不删除用户网络")
            return
        }
        appendLog("WIFI: [身份] 系统里已保存本进程创建的目标热点配置 ${ids.size} 个——询问用户是否清除")
        val forget =
            askWifiJoinChoice(
                CarWifiDialogPrompt(
                    title = t(R.string.sc_saved_title),
                    message = t(R.string.sc_saved_body, ssid),
                    positive = t(R.string.sc_saved_forget),
                    negative = t(R.string.sc_saved_keep),
                ),
            )
        if (connectCancelled) return
        when (forget) {
            true -> {
                var cleaned = 0
                synchronized(wifiBindLock) {
                    val current = savedNetworksForIdentity()
                    if (current != null) {
                        ids.forEach { id ->
                            if (!ownedNetworks.stillOwned(id, current)) {
                                appendLog("WIFI: [身份] 用户确认后复核发现 netId 已变化——跳过")
                                return@forEach
                            }
                            val result = shell.exec("cmd wifi forget-network $id", 5_000L)
                            if (result.ok) {
                                ownedNetworks.forget(id)
                                cleaned++
                            }
                        }
                    }
                }
                appendLog("WIFI: [身份] 已按用户选择清除 $cleaned 个本进程创建的目标热点配置")
            }

            false -> appendLog("WIFI: [身份] 用户选择保留系统保存的目标热点——继续以应用专属网络连接")

            null -> appendLog("WIFI: 无人应答是否清除保存的网络——按保留处理（不改用户配置）")
        }
    }

    private fun savedNetworkRows(): List<SavedWifiNetwork>? {
        val listing = shell.exec("cmd wifi list-networks", 5_000L)
        if (!listing.ok) return null
        return WifiSavedNetworks.networks(listing.output)
    }

    /** 查系统已保存的、SSID 与目标完全一致的网络 id（`cmd wifi list-networks`）。 */
    fun savedNetworkIds(ssid: String): List<Int>? {
        val listing = shell.exec("cmd wifi list-networks", 5_000L)
        if (!listing.ok) {
            appendLog("WIFI: 无法读取系统已保存网络（exit=${listing.exitCode}）——跳过检查")
            return null
        }
        return WifiSavedNetworks.idsOf(listing.output, ssid)
    }

    /** WiFi 未开启时的引导与等待；true = 已开启可继续。 */
    fun waitForWifiEnabled(
        isCancelled: () -> Boolean = { connectCancelled },
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
    ): Boolean =
        asJoinRound(callerCancelled = isCancelled) { round ->
            val cancelled = { isCancelled() || round.isCancelled }
            val open =
                askWifiJoinChoice(
                    CarWifiDialogPrompt(
                        title = t(R.string.sc_wifi_off_title),
                        message = t(R.string.sc_wifi_off_body),
                        positive = t(R.string.sc_open_wifi_settings),
                        negative = t(R.string.sc_cancel),
                    ),
                    isCancelled = cancelled,
                    awaitLatch = awaitLatchFn,
                )
            if (cancelled()) return@asJoinRound false
            when (open) {
                true -> {
                    openWlanSettings()
                    ui.hint { t(R.string.sc_turn_on_wifi) }
                }

                false -> {
                    ui.phase(t(R.string.sc_cancelled_wifi_needed))
                    appendLog("WIFI: 用户取消——自动加入中止（WiFi 未开启）")
                    return@asJoinRound false
                }

                null -> {
                    ui.phase(t(R.string.sc_wifi_off_needed))
                    appendLog("WIFI: 弹窗无人应答——自动加入中止（WiFi 未开启）")
                    return@asJoinRound false
                }
            }
            var waited = 0
            // 用调用方的判据而不是全局标志：交接被别的链路接手时全局标志可能仍为 false。
            while (shellWifiDisabled() && waited < WLAN_WAIT_TIMEOUT_MS && !cancelled()) {
                if (waited == 0) {
                    ui.phase(t(R.string.sc_waiting_wifi))
                    appendLog("WIFI: 等待用户打开 WLAN（最长 120 秒，取消连接可中止）")
                }
                sleepFn(2_000)
                waited += 2_000
            }
            if (cancelled()) {
                ui.phase(t(R.string.sc_cancelled))
                return@asJoinRound false
            }
            if (shellWifiDisabled()) {
                ui.phase(t(R.string.sc_wifi_off))
                appendLog("WIFI: 等待超时 WiFi 仍未开启——自动加入中止，请打开 WLAN 后重新连接")
                return@asJoinRound false
            }
            true
        }

    private fun promptWifiIdentityAccess(
        isCancelled: () -> Boolean,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean,
    ) {
        if (isCancelled()) return
        val open =
            askWifiJoinChoice(
                CarWifiDialogPrompt(
                    title = t(R.string.sc_wifi_identity_title),
                    message = t(R.string.sc_wifi_identity_body),
                    positive = t(R.string.sc_wifi_identity_settings),
                    negative = t(R.string.sc_cancel),
                ),
                isCancelled = isCancelled,
                awaitLatch = awaitLatchFn,
            )
        if (open == true && !isCancelled()) openWifiIdentitySettings()
    }

    /** 静默路径与应用专属网络都失败：让用户重试或转手动连接。 */
    fun promptSpecifierFailed(
        wifi: Iap2SenderSession.WifiConfiguration,
        shellReady: Boolean,
        isCancelled: () -> Boolean = { connectCancelled },
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        targetBinding: String? = null,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
    ) {
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            if (roundCancelled()) return
            val phoneMode = preferredEffectiveInternetNetwork() == CarWifiInternetPreference.PHONE
            val liveSsid = liveWifiSsid()
            val liveSsidMatch = liveSsid != null && WifiIdentity.matches(wifi.ssid, liveSsid)
            val systemWifiState =
                if (phoneMode && !liveSsidMatch) {
                    wifiConnector?.systemActiveWifiState(wifi.ssid)
                } else {
                    null
                }
            val systemOnTarget =
                phoneMode && (liveSsidMatch || systemWifiState == CarWifiLink.SystemWifiState.TARGET)
            if (roundCancelled()) return
            if (systemOnTarget) {
                appendLog("NETWORK: phone-private-join-failed systemOnCar=true")
            } else if (phoneMode && liveSsid != null) {
                appendLog("NETWORK: phone-private-join-failed systemOnCar=false systemWifiPresent=true")
            } else if (phoneMode && systemWifiState == CarWifiLink.SystemWifiState.UNKNOWN) {
                appendLog("NETWORK: phone-private-join-failed systemOnCar=unknown systemWifiPresent=true")
            }
            var switchedToCarHotspot = false
            if (shouldOfferDisconnectOtherWifi(phoneMode, shellReady, wifi.ssid, liveSsid, disconnectOtherWifiPrompted)) {
                disconnectOtherWifiPrompted = true
                val disconnectChoice =
                    askWifiJoinChoice(
                        CarWifiDialogPrompt(
                            title = t(R.string.sc_disconnect_other_wifi_title),
                            message = t(R.string.sc_disconnect_other_wifi_body, liveSsid.orEmpty(), wifi.ssid),
                            positive = t(R.string.sc_disconnect_other_wifi_positive),
                            negative = t(R.string.sc_disconnect_other_wifi_negative),
                        ),
                        isCancelled = roundCancelled,
                        awaitLatch = awaitLatchFn,
                    )
                if (roundCancelled()) return
                if (disconnectChoice != null) round.endpointRetryBlocked = true
                if (disconnectChoice == false) return
                if (disconnectChoice == true) {
                    appendLog("WIFI: 用户确认临时切换系统 Wi-Fi 到车机热点（强制 connect-network）")
                    val silent =
                        joinCarWifiSilently(
                            wifi,
                            sleepFn,
                            roundCancelled,
                            targetBinding,
                            forceRejoin,
                            endpointFingerprint,
                            // 手机流量优先下此次写入是用户临时同意的旁路：会话末必须清理，
                            // 避免热点在本 App 被切走后成为系统默认网络（issue #312）。
                            trackSessionEnd = true,
                        )
                    if (roundCancelled()) return
                    if (silent is CarWifiLink.JoinResult.Joined) return
                    switchedToCarHotspot = true
                    appendLog("WIFI: 强制切换车机热点失败（${silent::class.simpleName}）")
                }
            }
            if (roundCancelled()) return
            if (switchedToCarHotspot) {
                appendLog("WIFI: 已尝试强制切换车机热点，仍失败——转入重试/手动加入提示")
            }
            if (shouldOfferManualWifiSwitch(shellReady, wifi.ssid, liveSsid, manualWifiSwitchPrompted)) {
                manualWifiSwitchPrompted = true
                val manualChoice =
                    askWifiJoinChoice(
                        CarWifiDialogPrompt(
                            title = t(R.string.sc_no_shizuku_wifi_title),
                            message = t(R.string.sc_no_shizuku_wifi_body, liveSsid.orEmpty(), wifi.ssid),
                            positive = t(R.string.sc_open_wifi_settings),
                            negative = t(R.string.sc_cancel),
                        ),
                        isCancelled = roundCancelled,
                        awaitLatch = awaitLatchFn,
                    )
                if (roundCancelled()) return
                if (manualChoice != null) round.endpointRetryBlocked = true
                if (manualChoice == false) return
                if (manualChoice == true) {
                    appendLog("WIFI: 没有 Shizuku——提示用户手动断开当前 Wi-Fi 后重试")
                    manualJoinCarWifi(wifi, roundCancelled, sleepFn, awaitLatchFn)
                    return
                }
            }
            val choice =
                askWifiJoinChoice(
                    CarWifiDialogPrompt(
                        title = t(R.string.sc_join_failed_title),
                        message =
                            t(if (phoneMode) R.string.sc_phone_join_failed_body else R.string.sc_join_failed_body, wifi.ssid),
                        positive = t(R.string.sc_retry),
                        negative = t(R.string.sc_open_wifi_settings),
                    ),
                    isCancelled = roundCancelled,
                    awaitLatch = awaitLatchFn,
                )
            if (roundCancelled()) return
            if (choice != null) round.endpointRetryBlocked = true
            when (choice) {
                true -> {
                    when (
                        val retry =
                            joinCarWifi(
                                wifi,
                                shellReady,
                                sleepFn,
                                roundCancelled,
                                awaitLatchFn,
                                targetBinding,
                                forceRejoin,
                                endpointFingerprint,
                            )
                    ) {
                        is CarWifiLink.JoinResult.Joined -> Unit
                        CarWifiLink.JoinResult.Unsupported ->
                            if (roundCancelled()) {
                                return
                            } else if (preferredEffectiveInternetNetwork() == CarWifiInternetPreference.CAR) {
                                legacyJoinCarWifi(
                                    wifi,
                                    shellReady,
                                    roundCancelled,
                                    sleepFn,
                                    awaitLatchFn,
                                    targetBinding,
                                    forceRejoin,
                                    endpointFingerprint,
                                )
                            } else {
                                ui.phase(t(R.string.sc_phone_join_failed_retry))
                            }
                        CarWifiLink.JoinResult.Unavailable,
                        is CarWifiLink.JoinResult.Blocked,
                        -> {
                            if (roundCancelled()) return
                            if (retry == CarWifiLink.JoinResult.Blocked.IDENTITY_UNAVAILABLE) {
                                promptWifiIdentityAccess(roundCancelled, awaitLatchFn)
                                return
                            }
                            ui.phase(t(if (phoneMode) R.string.sc_phone_join_failed_retry else R.string.sc_join_failed_manual))
                            appendLog("WIFI: 重试仍未加入 \"${wifi.ssid}\"——请到系统 WLAN 手动连接")
                        }
                    }
                }

                false ->
                    if (roundCancelled()) {
                        return
                    } else if (phoneMode) {
                        openWlanSettings()
                    } else {
                        manualJoinCarWifi(wifi, roundCancelled, sleepFn, awaitLatchFn)
                    }

                null -> {
                    ui.phase(t(R.string.sc_join_failed_retry))
                    appendLog("WIFI: 弹窗无人应答——自动加入中止")
                }
            }
        }
    }

    /** 手动兜底：密码进剪贴板 + 跳 WLAN 设置，轮询用户是否连上。 */
    fun manualJoinCarWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        isCancelled: () -> Boolean = { connectCancelled },
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
    ) {
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            if (roundCancelled()) return
            val connector = wifiConnector
            if (connector != null && connector.hasExistingWifi() && connector.currentWifiSsid() == null) {
                val shown = currentNetworkToken()
                val useCurrent =
                    askWifiJoinChoice(
                        CarWifiDialogPrompt(
                            title = t(R.string.sc_use_current_title),
                            message =
                                t(R.string.sc_use_current_body, wifi.ssid),
                            positive = t(R.string.sc_use_current),
                            negative = t(R.string.sc_open_wifi_settings),
                        ),
                        shownNetwork = shown,
                        isCancelled = roundCancelled,
                        awaitLatch = awaitLatchFn,
                    )
                if (roundCancelled() || useCurrent == null) return
                if (useCurrent) {
                    // 用户确认的是弹窗里那张网络：期间换网则不能把确认套到新网络上。
                    val confirmed = connector.confirmNetwork()
                    if (shown == null || confirmed == null || !matchesToken(shown, confirmed.network, liveWifiSsid())) {
                        appendLog("WIFI: 用户确认期间当前网络已变化——不绑定新的 current")
                        return
                    }
                    if (roundCancelled()) return
                    // The user explicitly confirmed Same-LAN; do not require location access to read the SSID.
                    val network = confirmed.network
                    val invalid = { roundCancelled() || !confirmed.isValid(wifiConnector) }
                    val bound =
                        confirmed.bind(
                            invalid = invalid,
                            whenUnbound = { if (connector === wifiConnector && boundCarSsid == wifi.ssid) boundCarSsid = null },
                            beforePublish = {
                                boundCarSsid = wifi.ssid
                                ui.phase(t(R.string.sc_bound_current))
                                reannounce(wifi.ssid, true, network)
                                appendLog("WIFI: 用户确认同一局域网，已绑定当前 Wi-Fi（$network）")
                            },
                        ) {
                            synchronized(wifiBindLock) {
                                !invalid() && connector.currentWifiNetwork() == network && connector.bindVerifiedNetwork(network, wifi.ssid)
                            }
                        }
                    if (bound || invalid() || connector.currentWifiNetwork() != network) return
                }
            }
            if (roundCancelled()) return
            copyHotspotPsk(wifi.passphrase)
            openWlanSettings()
            ui.phase(t(R.string.sc_connect_in_settings, wifi.ssid))
            appendLog(
                "WIFI: 用户选择手动连接——等待 WLAN 连上 \"${wifi.ssid}\"（最长 120 秒）；" +
                    "注意：手动连接会把该热点保存为系统网络，若它没有互联网可能影响移动数据",
            )
            val manualDeadline = uptimeMillis() + WLAN_WAIT_TIMEOUT_MS
            while (uptimeMillis() < manualDeadline && !round.isCancelled) {
                // 用调用方的判据（含交接所有权），而不是全局 connectCancelled：交接被
                // 别的链路接手后全局标志可能仍为 false，旧任务继续跑会在一轮新交接里
                // 绑定旧端点的热点并重注册 ctrl 广播。
                if (isCancelled()) return
                if (round.isCancelled) return
                sleepFn(5_000)
                if (isCancelled() || round.isCancelled) return
                if (liveWifiSsid() == wifi.ssid) {
                    bindVerifiedCarWifi(wifi.ssid, "手动入网", isCancelled, sleepFn, awaitLatchFn) { }
                    return
                }
            }
            if (round.isCancelled) return
            ui.phase(t(R.string.sc_join_aborted, wifi.ssid))
            appendLog("WIFI: 手动连接等待超时——自动加入中止")
        }
    }

    /**
     * 旧路径（WEP 等 specifier 无法表达的安全类型）：`cmd wifi connect-network`
     * 系统级保存并切换。注意这会保存热点为系统网络——无互联网时可能影响移动数据，
     * 只作为兼容兜底。
     */
    fun legacyJoinCarWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        shellReady: Boolean,
        isCancelled: () -> Boolean = { connectCancelled },
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        targetBinding: String? = null,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
    ) {
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            if (roundCancelled()) return
            if (!shellReady) {
                ui.phase(t(R.string.sc_not_on_hotspot, wifi.ssid))
                appendLog(
                    ">>> 手机不在车机热点 \"${wifi.ssid}\" 且 Shizuku 未就绪（无法自动加入）——" +
                        "请到 系统设置>WLAN 手动加入（密码可点「去连接」复制）",
                )
                return
            }
            val current = liveWifiSsid()
            if (roundCancelled()) return
            if (current == wifi.ssid &&
                !forceRejoin &&
                !boundIdentityConflict(wifi, targetBinding, roundCancelled, endpointFingerprint)
            ) {
                appendLog("WIFI: 手机已在车机热点 \"$current\"——直接绑定")
                bindVerifiedCarWifi(wifi.ssid, "旧安全类型入网", isCancelled, sleepFn, awaitLatchFn) { bound ->
                    if (bound) rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
                }
                return
            }
            if (isCancelled()) return
            if (round.isCancelled) return
            if (wifi.securityType != 0 && wifi.passphrase.isEmpty()) {
                appendLog("WIFI: 车机安全类型=${wifi.securityType} 但没有密码——不合成开放热点，转手动 WLAN 加入")
                manualJoinCarWifi(wifi, isCancelled, sleepFn, awaitLatchFn)
                return
            }
            val choice =
                askWifiJoinChoice(
                    CarWifiDialogPrompt(
                        title = t(R.string.sc_join_title),
                        message =
                            t(R.string.sc_join_body, wifi.ssid, wifi.ssid),
                        positive = t(R.string.sc_join_continue),
                        negative = t(R.string.sc_open_wifi_settings),
                    ),
                    isCancelled = isCancelled,
                    awaitLatch = awaitLatchFn,
                )
            if (roundCancelled()) return
            if (isCancelled()) return
            if (choice == false) {
                manualJoinCarWifi(wifi, isCancelled, sleepFn, awaitLatchFn)
                return
            }
            if (choice == null) {
                ui.phase(t(R.string.sc_join_failed_retry))
                appendLog("WIFI: 弹窗无人应答——自动加入中止")
                return
            }
            ui.phase(t(R.string.sc_auto_joining, wifi.ssid))
            appendLog(
                ">>> 手机当前 ${wifiForLog(current, "未连接")}（非车机热点）——" +
                    "经 Shizuku 自动切换到 \"${wifi.ssid}\"",
            )
            if (roundCancelled()) return
            if (isCancelled()) return
            val ownedBefore =
                synchronized(wifiBindLock) {
                    if (roundCancelled()) return
                    prepareOwnedNetworkForJoin(wifi, targetBinding, roundCancelled)
                }
            // 实验关闭时必须以命令前的列表为差集基线；改到命令成功后读取会把新建行当作 before。
            val preJoinRows = ownedBefore ?: savedNetworkRows()
            if (roundCancelled()) return
            if (identityRotationEnabled() && isCancelled()) return
            val command =
                WifiConnectCommand.build(
                    wifi.ssid,
                    wifi.passphrase,
                    wifi.securityType,
                    macRandomization = "none",
                    forceWpa3ForLongName = forceWpa3LongName(),
                )
                    ?: run {
                        appendLog("WIFI: 安全网络凭据不完整——不生成 connect-network 命令（不合成开放热点）")
                        manualJoinCarWifi(wifi, isCancelled, sleepFn, awaitLatchFn)
                        return
                    }
            if (roundCancelled()) return
            val result = shell.exec(command, 10_000L)
            if (!result.ok) {
                ui.phase(t(R.string.sc_auto_join_failed, wifi.ssid))
                appendLog(
                    "WIFI: connect-network 失败（${result.output.take(80).ifEmpty { "exit=${result.exitCode}" }}）" +
                        "——请到 系统设置>WLAN 手动加入（密码可点「去连接」复制）",
                )
                return
            }
            // shell 成功已产生系统网络副作用：即使随后被取消也要登记本进程所有权。
            // 实验关闭时同样按 before/after netId 差集登记会话末清理（见 `recordCreatedNetworks`）。
            synchronized(wifiBindLock) {
                recordCreatedNetworks(
                    wifi,
                    targetBinding,
                    before = preJoinRows,
                    isCancelled = { false },
                    alsoTrackAtSessionEnd = true,
                )
            }
            if (roundCancelled()) return
            ui.phase(t(R.string.sc_joining_may_revert, wifi.ssid))
            appendLog("WIFI: connect-network 已发起（自动保存网络，等待切换…）")
            // 系统切换是异步的（断开当前网/扫描/关联/DHCP，2-10 秒）：轮询 SSID 确认。
            repeat(20) {
                if (isCancelled()) {
                    appendLog("WIFI: 自动加入已取消（用户断开）")
                    return
                }
                if (round.isCancelled) return
                val ssid = liveWifiSsid()
                if (ssid == null) {
                    // status 命令不可用（非 AOSP 系统）：不做无 SSID 校验的通配绑定，
                    // 只接受核验句柄或用户确认的当前网络。
                    bindVerifiedCarWifi(wifi.ssid, "旧安全类型入网", isCancelled, sleepFn, awaitLatchFn) { }
                    return
                }
                if (ssid == wifi.ssid) {
                    appendLog("WIFI: 已切到车机热点 ${wifi.ssid}")
                    bindVerifiedCarWifi(wifi.ssid, "旧安全类型入网", isCancelled, sleepFn, awaitLatchFn) { }
                    return
                }
                sleepFn(800)
                if (isCancelled()) return
                if (round.isCancelled) return
            }
            if (round.isCancelled) return
            ui.phase(t(R.string.sc_not_staying, wifi.ssid))
            ui.hint { t(R.string.sc_not_staying_hint, wifi.ssid) }
            appendLog(
                ">>> WiFi 自动加入超时（可能被系统切回原 WiFi）——" +
                    "请到 系统设置>WLAN 手动连接 \"${wifi.ssid}\"（手动连接不会被自动切回）",
            )
        }
    }

    /**
     * WiFi 开关与当前连接的 SSID（一次 `cmd wifi status` 查询）。
     * 输出形如：`Wifi is enabled` + `Wifi is connected to "Redmi K40"`（未连接无此行）。
     */
    fun shellWifiStatus(): Pair<Boolean, String?> {
        val result = shell.exec("cmd wifi status", 5_000L)
        if (!result.ok) return true to null
        val enabled = !result.output.contains("Wifi is disabled")
        val ssid = Regex("connected to \"(.*)\"").find(result.output)?.groupValues?.get(1)
        return enabled to ssid
    }

    /** 当前 Wi-Fi SSID：优先系统 API（有定位权限时），否则用 Shizuku 的 shell 状态。 */
    fun liveWifiSsid(): String? =
        wifiConnector
            ?.currentWifiSsid()
            ?.takeIf { it.isNotBlank() }
            ?: shellWifiStatus().second?.takeIf { it.isNotBlank() }

    /** 日志只记录可读性，不输出可能包含引号而绕过 redactor 的 SSID 原文。 */
    fun wifiForLog(
        ssid: String?,
        unknown: String = "SSID 不可读",
    ): String = if (ssid.isNullOrBlank()) "WiFi（$unknown）" else "WiFi（SSID 已读取）"

    fun liveWifiMatches(ssid: String): Boolean? {
        val live = liveWifiSsid() ?: return null
        return WifiIdentity.matches(ssid, live)
    }

    /**
     * 端点交接的网络分派（Phase 2c-3）：决策八个动作并执行对应的入网/绑定/等待。
     *
     * 上层只提供中性来源、实时 scope/邀请判定与续体；端点对象、缓存、配对与推流保持在上层。
     */
    fun dispatchHandoff(request: CarWifiHandoffRequest<N>): Boolean {
        val confirmation =
            request.currentConfirmation
                ?: request.verifiedCurrentNetwork?.let { network -> wifiConnector?.confirmNetwork { network } }
        val sourceKind = request.source
        val targetSsid = request.ssid
        val requestBinding = request.targetBinding
        val endpointChanged = request.endpointChanged
        // 不在决策前修改全局绑定状态：旧轮迟到请求 targetCurrent=false 时必须只 IGNORE/释放，
        // 不能清新轮 boundCarSsid；真正 JOIN 由 forceRejoin/identity 检查在入网路径内处理。
        val targetCurrent = request.targetCurrent()
        val bindingStatus = if (endpointChanged) WifiBindingMatch.DIFFERENT else bindingMatch(requestBinding)
        val cachedWifi = request.cachedWifi
        val sleepFn: (Long) -> Unit = request.sleep ?: sleep
        val awaitLatchFn: (CountDownLatch, Long) -> Boolean = request.awaitLatch ?: awaitLatch
        val continueWithNetwork: (Boolean) -> Unit = { success ->
            if (success) {
                rememberBoundBinding(requestBinding)
                rememberBoundIdentityForRequest(request)
                request.onBound?.invoke()
            }
            request.continueWithNetwork(success)
        }

        fun liveTargetMatches(): Boolean? =
            if (targetSsid.isNotBlank() && targetSsid != invitedWifiLabel) liveWifiMatches(targetSsid) else null

        fun decideHandoff(
            source: CarWifiHandoffSource,
            liveSsidMatches: Boolean?,
            cachedCredentials: Boolean,
        ): WifiHandoffAction =
            WifiHandoffPolicy.decide(
                source = source.toCredentialSource(),
                targetCurrent = targetCurrent,
                liveSsidMatches = liveSsidMatches,
                liveWifiPresent = wifiConnector?.hasExistingWifi() == true,
                freshInvite = request.freshInvite(),
                cachedCredentials = cachedCredentials,
                staleCachedCredentials = request.staleCachedCredentials && cachedCredentials,
                bindingMatch = bindingStatus,
            )

        val liveMatches = liveTargetMatches()
        val action = decideHandoff(sourceKind, liveMatches, cachedCredentials = cachedWifi != null)
        if (request.replacementGeneration != null &&
            (action != WifiHandoffAction.BIND_CURRENT || confirmation == null || liveMatches != true)
        ) {
            request.continueWithNetwork(false)
            return true
        }
        if (request.staleCachedCredentials) {
            appendLog("WIFI: [身份] 缓存与本轮端点身份不符——忽略旧凭据")
        }
        appendLog(
            "WIFI: 交接决策=$action 来源=$sourceKind 当前网络=" +
                when (liveMatches) {
                    true -> "已核对为目标"
                    false -> "不是目标"
                    null -> "SSID 不可读"
                } +
                if (cachedWifi != null) " 缓存命中=true" else "",
        )

        fun dispatchWifiAction(
            nextAction: WifiHandoffAction,
            cached: Iap2SenderSession.WifiConfiguration?,
        ): Boolean =
            when (nextAction) {
                WifiHandoffAction.JOIN_ACCESSORY,
                WifiHandoffAction.JOIN_CACHED,
                -> {
                    val fromCache = nextAction == WifiHandoffAction.JOIN_CACHED
                    val wifi = requireNotNull(if (fromCache) cached else request.accessoryWifi)
                    joinHandoffWifi(wifi, request, sleepFn, awaitLatchFn) { outcome ->
                        when {
                            request.handoffCancelled() || outcome == EarlyWifiJoinResult.STOPPED -> continueWithNetwork(false)
                            outcome == EarlyWifiJoinResult.JOINED -> continueWithNetwork(true)
                            !request.scopeActive() || request.retryCancelled() -> continueWithNetwork(false)
                            requiresLocalWifi() -> continueWithNetwork(false)
                            !fromCache -> {
                                request.clearCachedCredentials()
                                appendLog("WIFI: 完整车机凭据入网失败——已清除凭据缓存")
                                continueWithNetwork(false)
                            }
                            else -> {
                                request.clearCachedCredentials()
                                val retry = decideHandoff(CarWifiHandoffSource.KNOWN_SSID, liveTargetMatches(), cachedCredentials = false)
                                appendLog("WIFI: 缓存热点凭据入网失败——已清除并回退=$retry")
                                dispatchWifiAction(retry, null)
                            }
                        }
                    }
                    true
                }

                WifiHandoffAction.BIND_KNOWN -> {
                    bindHandoffWifi(
                        ssid = targetSsid,
                        source = request.sourceLabel,
                        requireLiveMatch = true,
                        requireInvite = false,
                        pendingEndpoint = request.pendingEndpoint,
                        isCancelled = request.handoffCancelled,
                        sleepFn = sleepFn,
                        awaitLatchFn = awaitLatchFn,
                        inviteNetwork = request.inviteNetwork,
                        onResult = continueWithNetwork,
                    )
                    true
                }

                WifiHandoffAction.BIND_CURRENT -> {
                    bindHandoffWifi(
                        ssid = targetSsid,
                        source = request.sourceLabel,
                        requireLiveMatch = false,
                        requireInvite = sourceKind != CarWifiHandoffSource.CURRENT_NETWORK,
                        pendingEndpoint = request.pendingEndpoint,
                        confirmation = confirmation,
                        replacementGeneration = request.replacementGeneration,
                        expectsConfirmation = request.verifiedCurrentNetwork != null,
                        requiredCurrentNetwork = request.verifiedCurrentNetwork.takeIf { request.requireCurrentBinding },
                        isCancelled = request.handoffCancelled,
                        sleepFn = sleepFn,
                        awaitLatchFn = awaitLatchFn,
                        inviteNetwork = request.inviteNetwork,
                        onResult = continueWithNetwork,
                    )
                    true
                }

                WifiHandoffAction.ASK_CONFIRM_CURRENT -> {
                    runConfirmationHandoff(
                        "wifi-confirm-current",
                        isCancelled = request.handoffCancelled,
                        onResult = continueWithNetwork,
                    ) { stopped, finish ->
                        confirmCurrentWifiThenContinue(
                            rawSsid = targetSsid,
                            source = request.sourceLabel,
                            pendingEndpoint = request.pendingEndpoint,
                            isCancelled = stopped,
                            sleepFn = sleepFn,
                            awaitLatchFn = awaitLatchFn,
                            onResult = finish,
                        )
                    }
                    true
                }

                WifiHandoffAction.ASK_JOIN_KNOWN -> {
                    runConfirmationHandoff(
                        "wifi-manual-known",
                        isCancelled = request.handoffCancelled,
                        onResult = continueWithNetwork,
                    ) { stopped, finish ->
                        joinKnownWifiManually(
                            ssid = targetSsid,
                            source = request.sourceLabel,
                            pendingEndpoint = request.pendingEndpoint,
                            isCancelled = stopped,
                            sleepFn = sleepFn,
                            awaitLatchFn = awaitLatchFn,
                            onResult = finish,
                        )
                    }
                    true
                }

                WifiHandoffAction.WAIT -> {
                    appendLog("WIFI: 没有可验证的网络归属——保持等待，不绑定任意 Wi-Fi")
                    request.releaseHandoff()
                    false
                }

                WifiHandoffAction.IGNORE -> {
                    appendLog("WIFI: 旧轮次/非目标端点的网络动作已忽略")
                    request.releaseHandoff()
                    false
                }
            }
        val early = request.earlyJoin
        if (early != null &&
            action != WifiHandoffAction.IGNORE &&
            action != WifiHandoffAction.JOIN_CACHED &&
            action != WifiHandoffAction.JOIN_ACCESSORY
        ) {
            early.thenAccept { outcome ->
                if (outcome == EarlyWifiJoinResult.STOPPED || request.handoffCancelled()) {
                    continueWithNetwork(false)
                } else {
                    dispatchWifiAction(action, cachedWifi)
                }
            }
            return true
        }
        return dispatchWifiAction(action, cachedWifi)
    }

    private fun rememberBoundIdentityForRequest(request: CarWifiHandoffRequest<N>) {
        val config = request.accessoryWifi ?: request.cachedWifi
        if (config != null) {
            rememberBoundIdentity(config, request.targetBinding, request.endpointFingerprint)
            return
        }
        val binding = request.targetBinding?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val security = request.targetSecurityType?.takeIf { it in 0..4 } ?: return
        lastBoundIdentity =
            WifiNetworkIdentity(
                targetBinding = binding,
                ssid = request.ssid,
                securityType = security,
                channel = request.targetChannel?.takeIf { it in 1..WIFI_CHANNEL_MAX },
                credentialDigest = null,
                endpointFingerprint = request.endpointFingerprint,
            )
        rememberBoundBinding(binding)
    }

    private fun CarWifiHandoffSource.toCredentialSource(): WifiCredentialSource =
        when (this) {
            CarWifiHandoffSource.ACCESSORY -> WifiCredentialSource.ACCESSORY
            CarWifiHandoffSource.KNOWN_SSID -> WifiCredentialSource.KNOWN_SSID
            CarWifiHandoffSource.CURRENT_NETWORK -> WifiCredentialSource.CURRENT_NETWORK
            CarWifiHandoffSource.NONE -> WifiCredentialSource.NONE
        }

    private fun joinHandoffWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        request: CarWifiHandoffRequest<N>,
        sleepFn: (Long) -> Unit,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean,
        onResult: (EarlyWifiJoinResult) -> Unit,
    ) {
        val detached = request.detached ?: { false }

        fun startOrFollow(retryOf: CompletableFuture<EarlyWifiJoinResult>?) {
            if (request.handoffCancelled()) {
                onResult(EarlyWifiJoinResult.STOPPED)
                return
            }
            val proposed = CompletableFuture<EarlyWifiJoinResult>()
            val shared = request.earlyJoin?.takeIf { retryOf == null } ?: request.reserveJoin(proposed, retryOf)
            if (shared === proposed) {
                joinAccessoryWifi(
                    wifi = wifi,
                    isCancelled = request.handoffCancelled,
                    sleepFn = sleepFn,
                    awaitLatchFn = awaitLatchFn,
                    detached = detached,
                    forceRejoin = request.endpointChanged,
                    endpointFingerprint = request.endpointFingerprint,
                    targetBinding = request.targetBinding ?: wifi.observation?.binding,
                ) { outcome ->
                    val result =
                        if (outcome == EarlyWifiJoinResult.RETRYABLE_FAILURE &&
                            request.source == CarWifiHandoffSource.KNOWN_SSID &&
                            requiresLocalWifi() &&
                            tryLateLocalBinding(wifi, request)
                        ) {
                            EarlyWifiJoinResult.JOINED
                        } else {
                            outcome
                        }
                    proposed.complete(result)
                    onResult(result)
                }
                return
            }
            shared.thenAccept { outcome ->
                when {
                    request.handoffCancelled() -> onResult(EarlyWifiJoinResult.STOPPED)
                    outcome == EarlyWifiJoinResult.STOPPED -> {
                        appendLog("WIFI: 早期入网已停止，同凭据端点不再自动申请")
                        onResult(EarlyWifiJoinResult.STOPPED)
                    }
                    outcome == EarlyWifiJoinResult.JOINED &&
                        !request.endpointChanged &&
                        hasLiveBinding(wifi, request.targetBinding, request.endpointFingerprint) ->
                        onResult(EarlyWifiJoinResult.JOINED)
                    retryOf != null || detached() || !request.scopeActive() -> onResult(EarlyWifiJoinResult.STOPPED)
                    request.retryCancelled() && !(outcome == EarlyWifiJoinResult.JOINED && request.manualConnection()) ->
                        onResult(EarlyWifiJoinResult.STOPPED)
                    else -> startOrFollow(shared)
                }
            }
        }
        startOrFollow(null)
    }

    private fun tryLateLocalBinding(
        wifi: Iap2SenderSession.WifiConfiguration,
        request: CarWifiHandoffRequest<N>,
    ): Boolean {
        val round = threadJoinRound.get() ?: return false

        fun cancelled() =
            round.isCancelled ||
                request.handoffCancelled() ||
                !request.scopeActive() ||
                request.retryCancelled() ||
                request.detached?.invoke() == true

        if (cancelled() || request.staleCachedCredentials || request.endpointChanged || wifi.ssid != request.ssid) return false
        val connector = wifiConnector ?: return false
        val verified = connector.verifiedWifiNetwork(wifi.ssid) ?: return false
        if (round.rejectedSuggestionNetwork == verified) return false
        val candidate = CarWifiLink.SuggestionCandidate(verified)
        return bindLocalCandidate(connector, wifi, candidate, request.targetBinding, request.endpointFingerprint, ::cancelled)
    }

    /** 只有完整车机凭据（或目标+SSID 匹配的缓存）才进入这里。 */
    private fun joinAccessoryWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        isCancelled: () -> Boolean,
        sleepFn: (Long) -> Unit,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean,
        detached: () -> Boolean,
        forceRejoin: Boolean = false,
        endpointFingerprint: String? = null,
        targetBinding: String?,
        onResult: (EarlyWifiJoinResult) -> Unit,
    ) {
        val localOnly = requiresLocalWifi()

        fun finish(
            success: Boolean,
            expected: N? = null,
        ) {
            val round = threadJoinRound.get()
            val verified = if (success && localOnly) boundNetworkFor(wifi, true, targetBinding, endpointFingerprint, round) else null
            val mismatch = success && localOnly && (verified == null || expected != null && expected != verified)
            val pending = round?.pendingSuggestion != null
            val accepted = if (pending) round.finishSuggestion(success && !mismatch && !isCancelled()) else success
            when {
                isCancelled() || round?.isCancelled == true -> onResult(EarlyWifiJoinResult.STOPPED)
                mismatch && !pending -> onResult(EarlyWifiJoinResult.STOPPED)
                accepted -> {
                    rememberBoundIdentity(wifi, targetBinding, endpointFingerprint)
                    onResult(EarlyWifiJoinResult.JOINED)
                }
                round?.endpointRetryBlocked == true || detached() -> onResult(EarlyWifiJoinResult.STOPPED)
                else -> onResult(EarlyWifiJoinResult.RETRYABLE_FAILURE)
            }
        }
        if (isCancelled()) {
            finish(false)
            return
        }
        val existing = if (forceRejoin) null else boundNetworkFor(wifi, localOnly, targetBinding, endpointFingerprint)
        if (existing != null) {
            appendLog(">>> 已绑定车机热点，跳过重复绑定")
            finish(true, existing)
            return
        }
        val round = roundForEntry(isCancelled)
        background("wifi-join-on-endpoint") {
            withJoinRound(round) {
                round.deferSuggestionCommit = true
                val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
                var settled = false
                try {
                    while (!roundCancelled()) {
                        val shellReady = shellWifiReady()
                        when (
                            val result =
                                joinCarWifi(
                                    wifi,
                                    shellReady,
                                    sleepFn,
                                    roundCancelled,
                                    awaitLatchFn,
                                    targetBinding = targetBinding,
                                    forceRejoin = forceRejoin,
                                    endpointFingerprint = endpointFingerprint,
                                )
                        ) {
                            is CarWifiLink.JoinResult.Joined -> {
                                if (roundCancelled()) {
                                    settled = true
                                    finish(false)
                                    return@withJoinRound
                                }
                                settled = true
                                finish(true, result.network)
                                return@withJoinRound
                            }

                            CarWifiLink.JoinResult.Unsupported -> {
                                if (detached() || roundCancelled()) {
                                    settled = true
                                    finish(false)
                                    return@withJoinRound
                                }
                                // WEP 等无法用 specifier 表达：等用户在系统 WLAN 里连上后绑定
                                waitForManualWifiThenContinue(wifi, roundCancelled, sleepFn, awaitLatchFn) { bound ->
                                    settled = true
                                    finish(bound)
                                }
                                return@withJoinRound
                            }

                            CarWifiLink.JoinResult.Unavailable,
                            is CarWifiLink.JoinResult.Blocked,
                            -> {
                                if (result is CarWifiLink.JoinResult.Blocked) round.endpointRetryBlocked = true
                                if (roundCancelled()) {
                                    settled = true
                                    finish(false)
                                    return@withJoinRound
                                }
                                if (result == CarWifiLink.JoinResult.Blocked.IDENTITY_UNAVAILABLE) {
                                    promptWifiIdentityAccess({ roundCancelled() || detached() }, awaitLatchFn)
                                    settled = true
                                    finish(false)
                                    return@withJoinRound
                                }
                                promptSpecifierFailed(
                                    wifi,
                                    shellReady,
                                    { roundCancelled() || detached() },
                                    sleepFn,
                                    awaitLatchFn,
                                    targetBinding = targetBinding,
                                    forceRejoin = forceRejoin,
                                    endpointFingerprint = endpointFingerprint,
                                )
                                settled = true
                                val bound =
                                    if (roundCancelled() ||
                                        forceRejoin
                                    ) {
                                        null
                                    } else {
                                        boundNetworkFor(wifi, localOnly, targetBinding, endpointFingerprint, round)
                                    }
                                finish(bound != null, bound)
                                return@withJoinRound
                            }
                        }
                    }
                } finally {
                    if (!settled) finish(false)
                }
            }
        }
    }

    /** 只绑定已验证的当前/已知网络，绝不据此构造 WifiNetworkSpecifier。 */
    private fun bindConfirmedWifi(
        ssid: String,
        candidate: WifiConfirmation<N>,
        isCancelled: () -> Boolean,
        requiredCurrent: N? = null,
        beforePublish: () -> Unit = {},
    ): Boolean {
        val invalid = { isCancelled() || !candidate.isValid(wifiConnector) }
        return candidate.bind(
            invalid,
            whenUnbound = { if (candidate.connector === wifiConnector && boundCarSsid == ssid) boundCarSsid = null },
            beforePublish = beforePublish,
        ) { bindVerifiedAndRegister(ssid, candidate.network, invalid, requiredCurrent) }
    }

    private fun runConfirmationHandoff(
        name: String,
        isCancelled: () -> Boolean,
        onResult: (Boolean) -> Unit,
        replacementGeneration: Long? = null,
        action: (() -> Boolean, (Boolean) -> Unit) -> Unit,
    ) {
        val current = threadJoinRound.get()
        val (round, reservation) =
            if (isCancelled()) {
                (current ?: WifiJoinRound(-1L).also { it.cancel() }) to null
            } else {
                joinRounds.beginHandoff(current, replacementGeneration)
            }
        background(name) {
            withJoinRound(round) {
                var result: Boolean? = null
                reservation.use {
                    action({ isCancelled() || round.isCancelled }) { result = it }
                }
                result?.let(onResult)
            }
        }
    }

    private fun bindHandoffWifi(
        ssid: String,
        source: String,
        requireLiveMatch: Boolean,
        requireInvite: Boolean,
        pendingEndpoint: CarWifiPendingEndpointPort?,
        confirmation: WifiConfirmation<N>? = null,
        replacementGeneration: Long? = null,
        expectsConfirmation: Boolean = false,
        requiredCurrentNetwork: N? = null,
        inviteNetwork: () -> N? = { null },
        isCancelled: () -> Boolean,
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        onResult: (Boolean) -> Unit,
    ) {
        if (confirmation != null && !isCancelled()) confirmation.reserve()
        runConfirmationHandoff("wifi-bind-handoff", isCancelled, onResult, replacementGeneration) { roundCancelled, finish ->
            if (roundCancelled()) {
                confirmation?.rollback {}
                return@runConfirmationHandoff finish(false)
            }
            if (requireLiveMatch) {
                val live = liveWifiSsid()
                if (roundCancelled()) return@runConfirmationHandoff finish(false)
                if (live == null || !WifiIdentity.matches(ssid, live)) {
                    appendLog("WIFI: [$source] 绑定前复核发现当前网络已变化——放弃这次绑定")
                    return@runConfirmationHandoff finish(false)
                }
            }
            val candidate =
                when {
                    requireLiveMatch -> wifiConnector?.confirmNetwork { verifiedNetworkFor(ssid) }
                    expectsConfirmation -> confirmation
                    requireInvite -> wifiConnector?.confirmNetwork(inviteNetwork)
                    else -> wifiConnector?.confirmNetwork()
                }
            if (candidate == null) {
                if (requireLiveMatch && !roundCancelled()) {
                    appendLog("WIFI: [$source] SSID 匹配但无法核验网络句柄——请求用户确认当前网络")
                    confirmCurrentWifiThenContinue(
                        ssid,
                        source,
                        pendingEndpoint,
                        roundCancelled,
                        sleepFn,
                        awaitLatchFn,
                        finish,
                    )
                } else {
                    appendLog("WIFI: [$source] 无法核验目标网络句柄或邀请已失效——放弃这次绑定")
                    finish(false)
                }
                return@runConfirmationHandoff
            }
            val bound =
                bindConfirmedWifi(ssid, candidate, roundCancelled, requiredCurrentNetwork) {
                    appendLog(">>> [$source] 已绑定已验证的网络（不重新加入、不弹系统选择框）")
                }
            if (!bound && !roundCancelled()) appendLog(">>> [$source] 已验证网络绑定失败——等待用户或下一次邀请")
            finish(bound)
        }
    }

    /**
     * 当前 Wi-Fi 归属读不出来时的唯一自动候选：请用户明确确认“正在使用车机网络”。
     * 用户选「打开 WLAN 设置」即直接打开并等待加入（不再弹第二个同义确认框）；
     * 绝不自行绑定任意 Wi-Fi。
     */
    private fun confirmCurrentWifiThenContinue(
        rawSsid: String,
        source: String,
        pendingEndpoint: CarWifiPendingEndpointPort?,
        isCancelled: () -> Boolean,
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        onResult: (Boolean) -> Unit,
    ) {
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            repeat(CONFIRM_CURRENT_MAX_ATTEMPTS) { attempt ->
                if (roundCancelled()) {
                    onResult(false)
                    return
                }
                val knownSsid = rawSsid.takeIf { it.isNotBlank() && it != invitedWifiLabel } ?: liveWifiSsid()
                val label = knownSsid ?: invitedWifiLabel
                // 弹窗展示的是「此刻」的网络：先保存 Network 句柄与可读 SSID 作为令牌。
                // 用户可能在弹窗期间切到另一张 Wi-Fi，返回后必须仍是同一网络，否则会把
                // A 的确认套到 B 上（以 A 的 SSID 绑定 B 并重注册 ctrl）。令牌同时是
                // 弹窗复用/去重的键：换网后既不复用旧答案，也不并入为旧网络展示的弹窗。
                val shown = currentNetworkToken()
                val choice =
                    askWifiJoinChoice(
                        CarWifiDialogPrompt(
                            title = t(R.string.sc_use_current_title),
                            message = t(R.string.sc_use_current_body, knownSsid ?: t(R.string.sc_current_network)),
                            positive = t(R.string.sc_use_current),
                            negative = t(R.string.sc_open_wifi_settings),
                        ),
                        shownNetwork = shown,
                        isCancelled = roundCancelled,
                        awaitLatch = awaitLatchFn,
                    )
                if (roundCancelled()) {
                    onResult(false)
                    return
                }
                when (choice) {
                    true -> {
                        val current = wifiConnector?.confirmNetwork()
                        val currentSsid = liveWifiSsid()
                        // 无令牌时没有可比对的身份：不能把这次确认套到任意 current 上。
                        if (shown == null || !matchesToken(shown, current?.network, currentSsid)) {
                            appendLog(
                                "WIFI: [$source] 用户确认期间当前网络已变化——重新提示" +
                                    "（不把这次确认套到新的 current 上）",
                            )
                            if (attempt == CONFIRM_CURRENT_MAX_ATTEMPTS - 1) {
                                onResult(false)
                                return
                            }
                            return@repeat
                        }
                        if (roundCancelled()) {
                            onResult(false)
                            return
                        }
                        val bound =
                            current != null &&
                                bindConfirmedWifi(label, current, roundCancelled) {
                                    appendLog("WIFI: [$source] 用户确认当前网络归属，已绑定")
                                }
                        onResult(bound)
                        return
                    }

                    false -> {
                        if (roundCancelled()) {
                            onResult(false)
                            return
                        }
                        // 用户已明确选了「打开 WLAN 设置」：直接打开并等待加入。
                        openWlanSettings()
                        waitForKnownWifiThenContinue(
                            knownSsid,
                            source,
                            pendingEndpoint,
                            roundCancelled,
                            sleepFn,
                            awaitLatchFn,
                            onResult,
                        )
                        return
                    }

                    null -> {
                        appendLog("WIFI: [$source] 当前网络确认弹窗无人应答——不绑定任意 Wi-Fi")
                        onResult(false)
                        return
                    }
                }
            }
            onResult(false)
        }
    }

    /**
     * 仅已知 SSID：请用户到系统 WLAN 手动加入，之后只绑定验证到的网络。
     * 「打开 WLAN 设置」与「继续等待」都继续核对当前网络——区别只在是否替用户打开设置；
     * 只有弹窗无人应答（无界面可问）才结束本轮。
     */
    private fun joinKnownWifiManually(
        ssid: String,
        source: String,
        pendingEndpoint: CarWifiPendingEndpointPort?,
        isCancelled: () -> Boolean,
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        onResult: (Boolean) -> Unit,
    ) {
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            if (roundCancelled()) {
                onResult(false)
                return
            }
            if (ssid.isBlank()) {
                appendLog("WIFI: [$source] 没有可用的 SSID 供手动加入")
                onResult(false)
                return
            }
            val choice =
                askWifiJoinChoice(
                    CarWifiDialogPrompt(
                        title = t(R.string.sc_known_ssid_title),
                        message = t(R.string.sc_known_ssid_body, ssid),
                        positive = t(R.string.sc_open_wifi_settings),
                        negative = t(R.string.sc_keep_waiting),
                    ),
                    isCancelled = roundCancelled,
                    awaitLatch = awaitLatchFn,
                )
            if (roundCancelled()) {
                onResult(false)
                return
            }
            when (choice) {
                true -> openWlanSettings()
                false -> appendLog("WIFI: [$source] 用户选择继续等待——不打开设置，继续核对是否已加入车机热点")
                null -> {
                    appendLog("WIFI: [$source] 手动入网提示无人应答")
                    onResult(false)
                    return
                }
            }
            waitForKnownWifiThenContinue(
                ssid,
                source,
                pendingEndpoint,
                roundCancelled,
                sleepFn,
                awaitLatchFn,
                onResult,
            )
        }
    }

    /**
     * 轮询用户是否已在系统 WLAN 加入已知 SSID。SSID 完全读不到（无定位权限且无
     * Shizuku）或本轮根本不知道目标名称（[ssid] 为 null）时，给用户一次明确的
     * “已切换到车机网络”确认，而不是把权限当唯一路径。
     */
    internal fun waitForKnownWifiThenContinue(
        ssid: String?,
        source: String,
        pendingEndpoint: CarWifiPendingEndpointPort?,
        isCancelled: () -> Boolean,
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        onResult: (Boolean) -> Unit,
    ) {
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            val deadline = uptimeMillis() + WLAN_WAIT_TIMEOUT_MS
            val startedAt = uptimeMillis()
            var lastHintAt = startedAt
            var askedForConfirmation = false
            var askedForShellOnlyConfirmation = false
            val target = ssid ?: t(R.string.sc_current_network)
            while (uptimeMillis() < deadline && !roundCancelled()) {
                if (pendingEndpoint != null &&
                    pendingEndpoint.tryContinueDuringWait {
                        appendLog(">>> [$source] 手动入网等待期间收到完整 0x4301——直接接替本轮连接")
                    }
                ) {
                    return
                }
                val live = liveWifiSsid()
                if (ssid != null && WifiIdentity.matches(ssid, live)) {
                    val network = wifiConnector?.confirmNetwork { verifiedNetworkFor(ssid) }
                    if (network == null) {
                        // Shizuku 只能读到 SSID、拿不到带定位信息的 Network 句柄时，
                        // 不用通配请求替用户猜网络；给一次明确的“使用当前网络”确认。
                        if (!askedForShellOnlyConfirmation) {
                            askedForShellOnlyConfirmation = true
                            val shown = currentNetworkToken()
                            val confirmed =
                                askWifiJoinChoice(
                                    CarWifiDialogPrompt(
                                        title = t(R.string.sc_use_current_title),
                                        message = t(R.string.sc_use_current_body, target),
                                        positive = t(R.string.sc_use_current),
                                        negative = t(R.string.sc_keep_waiting),
                                    ),
                                    shownNetwork = shown,
                                    isCancelled = roundCancelled,
                                    awaitLatch = awaitLatchFn,
                                )
                            if (roundCancelled()) {
                                onResult(false)
                                return
                            }
                            if (confirmed == true) {
                                val confirmedNetwork = wifiConnector?.confirmNetwork()
                                val stillShown = shown != null && matchesToken(shown, confirmedNetwork?.network, liveWifiSsid())
                                val bound =
                                    stillShown &&
                                        confirmedNetwork != null &&
                                        bindConfirmedWifi(ssid, confirmedNetwork, roundCancelled)
                                onResult(bound)
                                return
                            }
                            if (confirmed == null) {
                                onResult(false)
                                return
                            }
                        }
                        if (roundCancelled()) {
                            onResult(false)
                            return
                        }
                        sleepFn(1_000)
                        continue
                    }
                    onResult(bindConfirmedWifi(ssid, network, roundCancelled))
                    return
                }
                if ((live == null || ssid == null) &&
                    !askedForConfirmation &&
                    uptimeMillis() - startedAt >= 8_000L
                ) {
                    askedForConfirmation = true
                    val shown = currentNetworkToken()
                    val confirmed =
                        askWifiJoinChoice(
                            CarWifiDialogPrompt(
                                title = t(R.string.sc_use_current_title),
                                message = t(R.string.sc_use_current_body, target),
                                positive = t(R.string.sc_use_current),
                                negative = t(R.string.sc_keep_waiting),
                            ),
                            shownNetwork = shown,
                            isCancelled = roundCancelled,
                            awaitLatch = awaitLatchFn,
                        )
                    if (roundCancelled()) {
                        onResult(false)
                        return
                    }
                    if (confirmed == true) {
                        val confirmedNetwork = wifiConnector?.confirmNetwork()
                        val stillShown = shown != null && matchesToken(shown, confirmedNetwork?.network, liveWifiSsid())
                        val bound =
                            stillShown &&
                                confirmedNetwork != null &&
                                bindConfirmedWifi(ssid ?: live ?: invitedWifiLabel, confirmedNetwork, roundCancelled)
                        onResult(bound)
                        return
                    }
                }
                val now = uptimeMillis()
                if (now - lastHintAt >= 5_000L) {
                    lastHintAt = now
                    ui.phase(t(R.string.sc_waiting_join, target))
                    appendLog("WIFI: [$source] 等待用户在系统 WLAN 加入 ${wifiForLog(ssid, "目标未知")}（当前 ${wifiForLog(live)}）…")
                }
                sleepFn(1_000)
            }
            if (!roundCancelled()) {
                if (pendingEndpoint != null &&
                    pendingEndpoint.tryContinueBeforeTimeout {
                        appendLog(">>> [$source] 手动入网超时前收到完整 0x4301——直接接替本轮连接")
                    }
                ) {
                    return
                }
                appendLog("WIFI: [$source] 手动加入 ${wifiForLog(ssid, "目标未知")} 等待超时——继续等待车机邀请或晚到端点")
            }
            onResult(false)
        }
    }

    /** specifier 不可用时的手动兜底：轮询系统 WLAN 是否连上目标热点，而后绑定。 */
    internal fun waitForManualWifiThenContinue(
        wifi: Iap2SenderSession.WifiConfiguration,
        isCancelled: () -> Boolean,
        sleepFn: (Long) -> Unit = sleep,
        awaitLatchFn: (CountDownLatch, Long) -> Boolean = awaitLatch,
        onBound: (Boolean) -> Unit,
    ) {
        asJoinRound(callerCancelled = isCancelled) { round ->
            val roundCancelled: () -> Boolean = { isCancelled() || round.isCancelled }
            val deadline = uptimeMillis() + CAR_WIFI_BIND_WAIT_MS
            var lastHintAt = uptimeMillis()
            while (uptimeMillis() < deadline && !roundCancelled()) {
                val current = liveWifiSsid()
                if (current == wifi.ssid) {
                    val network = wifiConnector?.confirmNetwork { verifiedNetworkFor(wifi.ssid) }
                    if (network == null) {
                        appendLog("WIFI: 已连在目标热点但拿不到对应 Network 句柄——请求用户确认")
                        confirmCurrentWifiThenContinue(
                            wifi.ssid,
                            "手动入网",
                            null,
                            roundCancelled,
                            sleepFn,
                            awaitLatchFn,
                            onBound,
                        )
                        return
                    }
                    onBound(bindConfirmedWifi(wifi.ssid, network, roundCancelled))
                    return
                }
                if (uptimeMillis() - lastHintAt > 5_000) {
                    lastHintAt = uptimeMillis()
                    ui.phase(t(R.string.sc_waiting_join, wifi.ssid))
                    appendLog("WIFI: 等待用户在系统 WLAN 中加入车机热点（当前 ${wifiForLog(current, "未连接")}）…")
                    openWlanSettings()
                }
                sleepFn(1_000)
            }
            if (!roundCancelled()) {
                ui.phase(t(R.string.sc_not_on_hotspot, wifi.ssid))
                appendLog(">>> 等待车机热点超时——请到 设置>WLAN 加入 \"${wifi.ssid}\" 后重新连接")
                ui.hint { t(R.string.sc_not_joined_hint, wifi.ssid) }
            }
            onBound(false)
        }
    }

    fun shellWifiDisabled(): Boolean = !shellWifiStatus().first

    /** 单引号包裹的 POSIX shell 字面量（SSID/密码可能含空格与特殊字符）。 */
    fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    companion object {
        /** WiFi 等待用户操作的窗口（打开 WLAN 开关 / 手动加入热点的轮询上限）。 */
        internal const val WLAN_WAIT_TIMEOUT_MS = 120_000L

        /** `cmd wifi connect-network` 之后等系统真正关联上热点的时间窗。 */
        internal const val CAR_WIFI_JOIN_WAIT_MS = 25_000L

        /** `cmd wifi set-wifi-enabled enabled` 之后等 WLAN 真正开启的时间窗。 */
        internal const val WIFI_ENABLE_WAIT_MS = 10_000L

        /** `WifiNetworkSuggestion` 持久 MAC 建议提交后，等系统自动关联的短窗。 */
        internal const val SUGGESTION_JOIN_WAIT_MS = 12_000L
        internal const val SUGGESTION_RESCAN_INTERVAL_MS = 3_000L

        /** 等用户确认「连接车机热点」系统弹窗的上限（应用专属网络）。 */
        internal const val SPECIFIER_JOIN_TIMEOUT_MS = 40_000L

        /** 端点已到但手机还没切到车机热点时的等待上限（手动入网兜底）。 */
        internal const val CAR_WIFI_BIND_WAIT_MS = 45_000L

        /** 用户确认「使用当前网络」期间换了 Wi-Fi 时的重新提示次数上限。 */
        const val CONFIRM_CURRENT_MAX_ATTEMPTS = 3
    }
}
