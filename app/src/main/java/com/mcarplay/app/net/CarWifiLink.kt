package com.mcarplay.app.net

import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.WifiNetworkIdentity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class WifiConfirmation<N : Any>(
    val network: N,
    val connector: CarWifiLink<N>,
    val reserve: () -> Unit = {},
    private val register: (() -> Boolean) -> Boolean = { it() },
    private val publish: () -> Boolean = { true },
    val rollback: (() -> Unit) -> Unit = {},
    private val recheckIdentity: (() -> Boolean)? = null,
    private val valid: () -> Boolean,
) {
    fun isValid(current: CarWifiLink<N>?): Boolean = current === connector && valid()

    fun bind(
        invalid: () -> Boolean,
        whenUnbound: () -> Unit,
        beforePublish: () -> Unit = {},
        action: () -> Boolean,
    ): Boolean {
        fun invalidated() = invalid() || (recheckIdentity != null && (!recheckIdentity.invoke() || invalid()))

        var published = false
        try {
            reserve()
            if (invalidated() || !register(action) || invalid()) return false
            beforePublish()
            published = !invalidated() && connector.currentNetwork == network && publish()
            return published
        } finally {
            if (!published) rollback(whenUnbound)
        }
    }
}

internal class WifiJoinTarget(
    private val observation: ReceiverObservation?,
    private val identity: WifiNetworkIdentity,
) {
    fun matches(other: WifiJoinTarget?): Boolean =
        other != null &&
            observation == other.observation &&
            identity.targetBinding == other.identity.targetBinding &&
            identity.sameNetworkAs(other.identity)
}

/**
 * 车机 Wi-Fi 入网与进程网络绑定机制抽象（Phase 2c-1）。
 *
 * 生产环境由 [WifiCarPlayConnector] 实现（`N = android.net.Network`）；
 * JVM 单测可使用不依赖 Android `Network` 空壳的假实现（如 `FakeCarWifiLink<WifiId>`）。
 */
internal interface CarWifiLink<N : Any> {
    /** 应用专属网络的连接结果。 */
    sealed interface JoinResult<out N : Any> {
        /** 已连接并绑定到本进程；[network] 可用于 NSD/端点判断。 */
        data class Joined<out N : Any>(
            val network: N,
        ) : JoinResult<N>

        data object Unavailable : JoinResult<Nothing>

        enum class Blocked : JoinResult<Nothing> {
            NOT_ALLOWED,
            IDENTITY_UNAVAILABLE,
            IDENTITY_CONFLICT,
        }

        /** 该安全类型无法用 WifiNetworkSpecifier 表达（WEP）——调用方走旧路径。 */
        data object Unsupported : JoinResult<Nothing>
    }

    enum class SystemWifiState {
        NONE,
        TARGET,
        OTHER,
        UNKNOWN,
    }

    class SuggestionOwner(
        val channel: Int,
        val securityType: Int,
        val allowBindRetry: Boolean = true,
    )

    class SuggestionCandidate<N : Any>(
        val network: N,
        val check: (commit: Boolean) -> Boolean = { true },
        val rollback: (whenUnbound: () -> Unit) -> Unit = {},
        val register: (() -> Boolean) -> Boolean = { it() },
        val replaced: () -> Boolean = { false },
    )

    enum class SuggestionState {
        CURRENT,
        LOST,
        SUPERSEDED,
        ACCESS_REVOKED,
    }

    sealed interface SuggestionWithdrawal<out N> {
        data class Candidate<N>(
            val network: N,
        ) : SuggestionWithdrawal<N>

        data object Withdrawn : SuggestionWithdrawal<Nothing>

        data object Superseded : SuggestionWithdrawal<Nothing>
    }

    val currentNetwork: N?
    val pendingNetwork: N? get() = null
    val reusableNetwork: N? get() = currentNetwork

    fun canBindVerifiedNetwork(network: N?): Boolean = pendingNetwork?.let { network != null && it != network } ?: true

    fun confirmNetwork(select: () -> N? = ::currentWifiNetwork): WifiConfirmation<N>? {
        val network = select() ?: return null
        return WifiConfirmation(network, this) { canBindVerifiedNetwork(network) }
    }

    /** 车机给出信道时，核验现有网络是否在该频段。 */
    fun matchesReceiverBand(
        network: N,
        channel: Int,
        receiverIdentity: WifiJoinTarget? = null,
    ): Boolean

    fun matchesReceiverNetwork(
        network: N,
        ssid: String,
        securityType: Int,
        channel: Int,
        receiverIdentity: WifiJoinTarget?,
    ): Boolean = matchesReceiverBand(network, channel, receiverIdentity)

    /** 已核验 SSID 对应的网络句柄；只接受绑定网络或系统 active Wi-Fi。 */
    fun currentWifiNetwork(): N?

    /** 读取现有已连接 Wi-Fi 的 SSID；无定位权限或不可读时返回 null。 */
    fun currentWifiSsid(): String?

    /** 系统当前是否存在任意已连接 Wi-Fi 网络。 */
    fun hasExistingWifi(): Boolean

    /** 系统里唯一的一张 Wi-Fi 网络；两张及以上并存或无 Wi-Fi 时返回 null。 */
    fun singleWifiNetwork(): N?

    /** 独立于进程绑定读取系统 Wi-Fi 状态（遍历系统全部 Wi-Fi 网络，排除本进程绑定）。 */
    fun systemActiveWifiState(ssid: String): SystemWifiState

    /** 在同一次网络回调中同时取得目标网络句柄与其 SSID。 */
    fun verifiedWifiNetwork(ssid: String): N?

    /** 已连接且系统标记为 trusted 的同名 Wi-Fi；用于保留用户已有网络的显式回退。 */
    fun trustedWifiNetwork(ssid: String): N? = null

    /**
     * 候选句柄是否属于系统标记为 trusted 的已保存网络（例如用户/系统保存的同名车机热点）。
     * 手机流量优先的 local-only 建议轮询据此跳过 trusted 回退句柄，避免把车机热点再当默认网络。
     */
    fun isTrustedWifiNetwork(network: N): Boolean = false

    /**
     * 通过系统网络建议（`WifiNetworkSuggestion`，无需 Shizuku）注册车机热点，
     * 使系统以按 SSID 持久固定的 MAC 加入热点（区别于 `WifiNetworkSpecifier` 的每次随机 MAC）。
     * [localOnly] 要求网络不参与系统默认互联网路由，同时保持建议网络的持久 MAC。
     * 返回 true 表示系统已接受建议，调用方可短等关联并核验绑定。
     */
    fun suggestCarPlayNetwork(
        ssid: String,
        passphrase: String,
        securityType: Int,
        channel: Int = 0,
        localOnly: Boolean = false,
        owner: SuggestionOwner? = null,
    ): Boolean = false

    fun suggestionState(
        owner: SuggestionOwner,
        network: N? = null,
    ): SuggestionState = SuggestionState.CURRENT

    fun ownsSuggestion(
        owner: SuggestionOwner,
        network: N? = null,
    ): Boolean = suggestionState(owner, network) == SuggestionState.CURRENT

    fun matchedSuggestion(owner: SuggestionOwner): N? = null

    fun reserveUnboundSuggestion(owner: SuggestionOwner): AutoCloseable? = null

    fun sampleSuggestion(
        owner: SuggestionOwner,
        network: N,
        fromCallback: Boolean,
        isCancelled: () -> Boolean = { false },
    ): SuggestionCandidate<N> {
        val observed = network.takeIf { fromCallback || ownsSuggestion(owner, network) }
        return SuggestionCandidate(
            network,
            check = { ownsSuggestion(owner, observed) },
            rollback = { whenUnbound ->
                releaseLocalSuggestion(owner)
                if (currentNetwork == null) whenUnbound()
            },
        )
    }

    fun releaseLocalSuggestion(owner: SuggestionOwner) {}

    fun captureSuggestionRelease(): AutoCloseable = AutoCloseable {}

    fun withdrawLocalSuggestion(
        ssid: String,
        owner: SuggestionOwner,
        shouldProceed: () -> Boolean,
    ): SuggestionWithdrawal<N> {
        clearCarPlayNetworkSuggestions(ssid, shouldProceed)
        return if (shouldProceed()) SuggestionWithdrawal.Withdrawn else SuggestionWithdrawal.Superseded
    }

    /**
     * 清除本应用为目标 SSID 提交过的 `WifiNetworkSuggestion`，并释放目标 SSID 的本地建议请求。
     * 仅作用于本应用自己的建议（Android `removeNetworkSuggestions` 按调用应用隔离），
     * 默认无操作，供临时静默入网路径避免旧建议被误判为用户保存网络。
     */
    fun clearCarPlayNetworkSuggestions(ssid: String) {}

    /**
     * 清除本应用为车机热点提交的**全部**持久 MAC 建议，返回实际移除条数。
     * 只在手机流量优先（PHONE）会话末调用：本应用的全部建议都只针对车机热点，
     * 跨会话保留会让系统凭旧建议自动加入车机热点（issue #312）；CAR 模式会话末不调用。
     * `networkSuggestions`/`removeNetworkSuggestions` 只操作本应用自己的建议，
     * 不触碰其它应用或用户保存的网络；默认无操作。
     */
    fun clearPhoneModeCarPlayNetworkSuggestions(): Int = 0

    /**
     * 带轮次复核的清除入口：实现方与 `suggestCarPlayNetwork` 共用一个短锁，持锁后调用
     * [shouldProceed]；旧轮次被抢占时返回 false 并跳过删除新轮次刚提交的建议。
     */
    fun clearCarPlayNetworkSuggestions(
        ssid: String,
        shouldProceed: () -> Boolean,
    ) {
        if (shouldProceed()) clearCarPlayNetworkSuggestions(ssid)
    }

    /** 主动触发一次全信道扫描（绕过部分厂商 ROM 的 partial scan 跳过 5G 高信道）。 */
    fun triggerWifiScan(): Boolean = false

    /** 用应用专属网络（`WifiNetworkSpecifier`）加入车机热点并绑定到本进程。 */
    fun joinCarPlayNetwork(
        ssid: String,
        passphrase: String,
        securityType: Int,
        channel: Int = 0,
        receiverIdentity: WifiJoinTarget? = null,
        timeoutMillis: Long = 120_000L,
        requireReceiverBand: Boolean = false,
        localOnly: Boolean = false,
        isCancelled: () -> Boolean = { false },
        quickFallback: (() -> N?)? = null,
        deepFallback: (() -> N?)? = null,
        userChoicePending: ((Long) -> Boolean)? = null,
        awaitLatch: (CountDownLatch, Long) -> Boolean = { latch, ms -> latch.await(ms, TimeUnit.MILLISECONDS) },
    ): JoinResult<N>

    /** 绑定当前已连接的 Wi-Fi 网络。 */
    fun bindCurrentWifi(
        ssidHint: String? = null,
        expectedSsid: String? = null,
        isCancelled: () -> Boolean = { false },
        onResult: (N?) -> Unit = {},
    ): AutoCloseable

    /** 直接绑定已由调用方核验过的 [network]，不再发通配 requestNetwork。 */
    fun bindVerifiedNetwork(
        network: N,
        ssidHint: String? = null,
    ): Boolean

    /** 释放当前网络请求或回调并解绑进程网络。 */
    fun release()
}
