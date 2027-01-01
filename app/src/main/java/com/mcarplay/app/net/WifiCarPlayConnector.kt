package com.mcarplay.app.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import com.mcarplay.app.net.CarWifiLink.JoinResult
import com.mcarplay.app.net.CarWifiLink.SuggestionCandidate
import com.mcarplay.app.net.CarWifiLink.SuggestionOwner
import com.mcarplay.app.net.CarWifiLink.SuggestionState
import com.mcarplay.app.net.CarWifiLink.SuggestionWithdrawal
import com.mcarplay.app.net.CarWifiLink.SystemWifiState
import com.mcarplay.app.util.Bg
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 当前已连接 Wi-Fi 的本地可读身份；字段未知时不参与身份比较。 */
internal data class LiveWifiIdentity(
    val securityTypes: Set<Int>,
    val channel: Int?,
)

/** `CarWifiJoiner` 只通过这个窄端口读取实时 Wi-Fi 安全类型/频道（不新增 Android 依赖）。 */
internal interface CarWifiLiveIdentityProbe {
    fun currentWifiLinkIdentity(): LiveWifiIdentity?
}

internal class WifiChoiceVisibility {
    private var pausedAt: Long? = null
    private var resumedAt: Long? = null

    @Synchronized
    fun visibilityChanged(
        resumed: Boolean,
        now: Long,
    ) {
        if (!resumed) {
            pausedAt = now
            resumedAt = null
        } else if (pausedAt != null && resumedAt == null) {
            resumedAt = now
        }
    }

    @Synchronized
    fun stopped() {
        pausedAt = null
        resumedAt = null
    }

    @Synchronized
    fun pending(requestedAt: Long): Boolean = resumedAt == null && pausedAt?.let { it >= requestedAt } == true

    @Synchronized
    fun returnedAt(requestedAt: Long): Long? = if (pausedAt?.let { it >= requestedAt } == true) resumedAt else null
}

/** Android 14+ 应用专属网络失败阶段；未知或新增原因不猜，统一返回 unknown。 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal fun localOnlyFailureStage(reason: Int): String =
    when (reason) {
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_ASSOCIATION -> "association"
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_AUTHENTICATION -> "authentication"
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_IP_PROVISIONING -> "ip_provisioning"
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NOT_FOUND -> "not_found"
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NO_RESPONSE -> "no_response"
        else -> "unknown"
    }

/**
 * 用车机热点承载 CarPlay 流量。
 *
 * **两种入网方式（由「互联网网络」偏好选择）**：
 *  - 静默路径（车机网络优先且有 Shizuku，见 `SessionController.joinCarWifiSilently`）：Shizuku 执行
 *    `cmd wifi connect-network`，系统直接把热点连上（**0 弹窗**），随后
 *    [bindCurrentWifi] 用**不带 specifier** 的 `requestNetwork` 捕获 `Network` 句柄并绑定。
 *  - [joinCarPlayNetwork]：`WifiNetworkSpecifier` 应用专属网络——手机流量优先或静默路径不可用时使用。
 *    网络只对本进程可见（不保存、不成为默认网络），但首次加入会弹系统确认框。
 *
 * 关键点：
 *  - 请求不带 `NET_CAPABILITY_INTERNET`，系统不会因「无互联网」拆连接；
 *  - 两条路径都必须 `bindProcessToNetwork` 后再建 socket / 注册 mDNS——mDNS 广播
 *    (`NsdManager.registerService`) 没有 Network 参数，只能跟随进程默认网络；
 *  - SSID 必须精确匹配（热点名可能带空格/中文）：静默路径用 `cmd wifi status` 核对。
 */
internal class WifiCarPlayConnector(
    private val context: Context,
    private val automaticRetries: () -> Boolean = { true },
    /** 手动车型预设（锋兰达 2024）要求长名热点按 WPA3-SAE 入网。 */
    private val forceWpa3LongName: () -> Boolean = { false },
    private val choiceReturnedAt: (Long) -> Long? = { null },
    private val log: (String) -> Unit,
) : CarWifiLink<Network>,
    CarWifiLiveIdentityProbe {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val refusalGeneration = AtomicLong()
    private val binding =
        NetworkBinding<Network, ConnectivityManager.NetworkCallback>(
            bindProcess = { network ->
                if (network != null) {
                    connectivityManager.bindProcessToNetwork(network).also { if (!it) refusalGeneration.incrementAndGet() }
                } else {
                    runCatching { connectivityManager.bindProcessToNetwork(null) }
                        .getOrDefault(false)
                        .also { if (!it) log("WiFi: network-unbind result=failed") }
                }
            },
            isUsable = ::isWifiNetwork,
            isProcessBound = { network -> connectivityManager.boundNetworkForProcess == network },
        )

    private val verifiedKeepAlive =
        VerifiedWifiKeepAlive(
            requestNetwork = { request, callback -> connectivityManager.requestNetwork(request, callback) },
            unregisterNetworkCallback = { callback -> connectivityManager.unregisterNetworkCallback(callback) },
            log = log,
        )

    override val currentNetwork: Network? get() = binding.current()
    override val pendingNetwork: Network? get() = binding.pendingNetwork()
    override val reusableNetwork: Network? get() = binding.current(includePending = false)

    private fun currentSuggestionObservation() = suggestionRequest.get()?.observation?.get()

    override fun canBindVerifiedNetwork(network: Network?): Boolean {
        if (!super.canBindVerifiedNetwork(network)) return false
        val seen = currentSuggestionObservation()
        return network == null || seen?.owner == null || seen.lost != network || binding.requestFor(network) != null
    }

    private val releaseGeneration = AtomicLong()
    private val registeringConfirmation = ThreadLocal<ConfirmationBinding>()

    private inner class ConfirmationBinding(
        val network: Network,
        listener: ConnectivityManager.NetworkCallback?,
        val request: SuggestionRequest?,
        val suggested: SuggestionObservation?,
    ) {
        val expected = AtomicReference(listener)
        private val reservation = Any()
        private var reserved = false
        private var committed = listener != null

        val provisional get() = !committed

        fun current(): Boolean = binding.requestFor(network) === expected.get()

        fun reserve() {
            val owner = suggested?.owner ?: return
            if (committed || reserved) return
            reserved = request?.reserve(owner, reservation) != null
        }

        fun matchesSuggestion(publish: Boolean = false): Boolean {
            if (committed || suggested == null) return true
            val original = request ?: return false
            while (true) {
                val seen = original.observation.get() ?: return false
                if (suggestionRequest.get() !== original ||
                    seen.presence !== suggested.presence ||
                    seen.network != network ||
                    seen.owner !== suggested.owner ||
                    (reserved && reservation !in seen.reservations)
                ) {
                    return false
                }
                if (seen.owner != null && (!suggested.matches(seen.owner) || !seen.matches(seen.owner))) return false
                if (!publish) return true
                val accepted = seen.copy(pending = null, delivered = network, reservations = seen.reservations - reservation)
                if (original.observation.compareAndSet(seen, accepted)) return suggestionRequest.get() === original
            }
        }

        fun register(bind: () -> Boolean): Boolean {
            registeringConfirmation.set(this)
            return try {
                bind()
            } finally {
                registeringConfirmation.remove()
            }
        }

        fun publish(): Boolean {
            val listener = expected.get() ?: return false
            if (committed) return current()
            if (!binding.publish(listener, network) { matchesSuggestion(publish = true) }) return false
            committed = true
            return true
        }

        fun rollback(whenUnbound: () -> Unit) {
            if (committed) return
            if (reserved) request?.removeReservation(reservation)
            val listener = expected.get()
            if (listener != null) {
                if (binding.retireIfUnclaimed(listener)) {
                    runCatching { connectivityManager.unregisterNetworkCallback(listener) }
                } else if (binding.isReplaced(listener)) {
                    return
                }
                binding.whenUnbound(whenUnbound)
            }
            val owner = suggested?.owner ?: return
            if (reserved) {
                reserved = false
                releaseUnboundSuggestion(request, owner, network)
            }
        }
    }

    override fun confirmNetwork(select: () -> Network?): WifiConfirmation<Network>? = confirmNetwork(select, { true })

    private fun confirmNetwork(
        select: () -> Network?,
        stillValid: (Network) -> Boolean,
        verifyIdentity: ((Network) -> Boolean)? = null,
    ): WifiConfirmation<Network>? {
        val generation = releaseGeneration.get()
        val bound = binding.current()
        val listener = bound?.let(binding::requestFor)
        val pending = pendingNetwork
        val request = suggestionRequest.get()
        val seen = request?.observation?.get()
        val network = select() ?: return null
        val suggested = seen?.takeIf { network != bound && it.network == network }
        val registration = ConfirmationBinding(network, listener.takeIf { network == bound }, request, suggested)
        val active = network != bound && suggested == null && connectivityManager.activeNetwork == network
        return WifiConfirmation(
            network,
            this,
            { registration.reserve() },
            registration::register,
            registration::publish,
            registration::rollback,
            verifyIdentity?.let { verify -> { verify(network) } },
        ) {
            generation == releaseGeneration.get() &&
                stillValid(network) &&
                network != pending &&
                registration.current() &&
                (registration.expected.get() != null || canBindVerifiedNetwork(network)) &&
                when {
                    !registration.provisional -> true
                    network == bound -> listener != null
                    suggested != null ->
                        registration.matchesSuggestion() &&
                            (suggested.owner == null || ownsSuggestion(suggested.owner, network))
                    seen?.lost == network -> false
                    active -> connectivityManager.activeNetwork == network
                    else -> runCatching { network in connectivityManager.allNetworks }.getOrDefault(false)
                }
        }
    }

    fun claimNetwork(attemptId: String): Network? {
        val pending = currentSuggestionObservation()?.pending?.takeIf { ownsSuggestion(it.owner) }
        return binding.claim(attemptId) { listener ->
            pending?.listener?.get() === listener &&
                pending.candidateBinding?.canClaim() == true &&
                currentSuggestionObservation()?.pending === pending
        }
    }

    fun networkFor(attemptId: String): Network? = binding.currentFor(attemptId)

    private val localOnlyFailureExecutor = Executor { command -> command.run() }
    private val localOnlyFailureRegistrationFailureLogged = AtomicBoolean(false)

    private fun isWifiNetwork(network: Network): Boolean =
        runCatching {
            connectivityManager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.getOrDefault(false)

    private fun logBindFailure(
        path: String,
        owner: ConnectivityManager.NetworkCallback?,
        network: Network?,
        reason: String,
    ) {
        val request =
            when {
                owner == null -> "unassigned"
                binding.isCurrent(owner) -> "current"
                binding.isReplaced(owner) -> "replaced"
                else -> "released"
            }
        val candidate =
            when {
                network == null -> "unknown"
                isWifiNetwork(network) -> "wifi"
                else -> "unavailable"
            }
        log("WiFi: network-bind path=$path result=$reason owner=$request candidate=$candidate")
    }

    private enum class BindingBlock {
        NOT_LOCAL,
        DISABLED,
        REQUEST_CHANGED,
        SUGGESTION_CHANGED,
        ACCESS_REVOKED,
        CANDIDATE_UNAVAILABLE,
        TRUSTED,
        INTERNET,
        VALIDATED,
        ACTIVE,
        ROUTE_UNAVAILABLE,
        IDENTITY_CHANGED,
        IDENTITY_REDACTED,
        CANCELLED,
        CHECK_FAILED,
    }

    private inner class CandidateBinding(
        private val path: String,
        private val owner: ConnectivityManager.NetworkCallback,
        private val network: Network,
        private val cancelled: (() -> Boolean)? = null,
        private val checkTarget: ((NetworkCapabilities, Boolean) -> BindingBlock?)? = null,
    ) {
        private var retried = false

        private fun blockReason(retry: Boolean = retried): BindingBlock? =
            try {
                checkEligibility(retry)
            } catch (_: Exception) {
                BindingBlock.CHECK_FAILED
            }

        private fun checkEligibility(retry: Boolean): BindingBlock? {
            val check = checkTarget ?: return if (retry) BindingBlock.NOT_LOCAL else null
            if (retry && !automaticRetries()) return BindingBlock.DISABLED
            if (!binding.isCurrent(owner)) return BindingBlock.REQUEST_CHANGED
            if (cancelled?.invoke() == true) return BindingBlock.CANCELLED
            val live = wifiCapabilities(network) ?: return BindingBlock.CANDIDATE_UNAVAILABLE
            val active = runCatching { connectivityManager.activeNetwork }.getOrElse { return BindingBlock.ROUTE_UNAVAILABLE }
            if (active == network) return BindingBlock.ACTIVE
            if (!binding.isCurrent(owner)) return BindingBlock.REQUEST_CHANGED
            if (cancelled?.invoke() == true) return BindingBlock.CANCELLED
            return check(live, retry)
        }

        private fun reject(
            reason: BindingBlock,
            retry: Boolean = retried,
        ): Boolean {
            val result =
                when {
                    !retry -> "BIND_INVALIDATED"
                    retried -> "RETRY_INVALIDATED"
                    else -> "RETRY_SKIPPED"
                }
            val detail = if (reason == BindingBlock.IDENTITY_REDACTED) "IDENTITY_CHANGED evidence=redacted" else reason.name
            log("WiFi: network-bind path=$path result=$result reason=$detail")
            return false
        }

        fun bind(): Boolean {
            var rejected = false

            fun attempt(retry: Boolean): Boolean {
                var blocked: BindingBlock? = null

                fun validate(): Boolean {
                    blocked = blockReason(retry)
                    if (retry && blocked == null) retried = true
                    return blocked == null
                }
                val validateLocal = if (checkTarget != null) ::validate else null
                return binding.bind(owner, network, validateForPublication = validateLocal) { failure ->
                    rejected = failure == NetworkBinding.Failure.PROCESS_FALSE
                    val reason =
                        blocked ?: when {
                            !retry -> null
                            failure == NetworkBinding.Failure.REQUEST_RELEASED ||
                                failure == NetworkBinding.Failure.REQUEST_REPLACED -> BindingBlock.REQUEST_CHANGED
                            failure == NetworkBinding.Failure.CANDIDATE_UNAVAILABLE -> BindingBlock.CANDIDATE_UNAVAILABLE
                            else -> null
                        }
                    if (reason == null) logBindFailure(path, owner, network, failure.name) else reject(reason, retry)
                }
            }

            val bound = attempt(retry = false)
            if (!rejected) return bound
            blockReason(retry = true)?.let { return reject(it, retry = true) }
            return attempt(retry = true)
        }

        fun canClaim(): Boolean = !retried && blockReason() == null

        fun valid(): Boolean = blockReason()?.let { reject(it) } ?: true

        fun publish(confirm: () -> Boolean): Boolean {
            var blocked: BindingBlock? = null
            val published =
                binding.publish(owner, network) {
                    blocked = blockReason()
                    blocked == null && confirm()
                }
            if (!published) {
                (blocked ?: blockReason())?.let { return reject(it) }
                logBindFailure(path, owner, network, "BIND_INVALIDATED")
            } else if (retried) {
                log("WiFi: network-bind path=$path result=RETRY_BOUND")
            }
            return published
        }
    }

    override fun isTrustedWifiNetwork(network: Network): Boolean =
        wifiCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) == true

    override fun matchesReceiverBand(
        network: Network,
        channel: Int,
        receiverIdentity: WifiJoinTarget?,
    ): Boolean {
        val band = WifiIdentity.bandForChannel(channel) ?: return true
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
        val frequency = (capabilities.transportInfo as? WifiInfo)?.frequency ?: 0
        if (frequency > 0) return WifiIdentity.frequencyMatchesBand(frequency, band)
        val owner = binding.requestFor(network) ?: return false
        return owner is PrivateRequest &&
            owner.verifiedTarget(network, capabilities, band, receiverIdentity) &&
            binding.requestFor(network) === owner
    }

    override fun matchesReceiverNetwork(
        network: Network,
        ssid: String,
        securityType: Int,
        channel: Int,
        receiverIdentity: WifiJoinTarget?,
    ): Boolean {
        val capabilities = wifiCapabilities(network) ?: return false
        val band = WifiIdentity.bandForChannel(channel)
        val owner = binding.requestFor(network)
        if (owner is PrivateRequest) {
            return owner.verifiedTarget(network, capabilities, band, receiverIdentity, ssid, securityType) &&
                binding.requestFor(network) === owner
        }
        val info = capabilities.transportInfo as? WifiInfo ?: return false
        val actual = WifiIdentity.normalizeSsid(info.ssid)
        return (actual == null || WifiIdentity.matches(ssid, actual)) &&
            securityType in securityTypesOf(info.currentSecurityType) &&
            (band == null || WifiIdentity.frequencyMatchesBand(info.frequency, band))
    }

    private interface PrivateRequest {
        fun verifiedTarget(
            network: Network,
            capabilities: NetworkCapabilities,
            band: Int?,
            identity: WifiJoinTarget?,
            expectedSsid: String? = null,
            expectedSecurity: Int? = null,
        ): Boolean
    }

    // 建议网络的需求独立于进程绑定；绑定已核验句柄时不能撤回这个需求。
    private val suggestionRequest = AtomicReference<SuggestionRequest?>(null)
    private val suggestionBssids = SuggestionBssidCache<MacAddress>()
    private val suggestionLocalOnly = ConcurrentHashMap<String, Boolean>()
    private val suggestionMutationGate = WifiSuggestionMutationGate()
    private val registeringSuggestion = ThreadLocal<PendingSuggestion>()

    private data class SuggestionObservation(
        val owner: SuggestionOwner? = null,
        val selected: Network? = null,
        val network: Network? = null,
        val independent: Network? = null,
        val presence: Any = Any(),
        val reservations: Set<Any> = emptySet(),
        val delivered: Network? = null,
        val frequency: Int = 0,
        val security: Int = WifiInfo.SECURITY_TYPE_UNKNOWN,
        val internet: Boolean? = null,
        val matchGeneration: Long? = null,
        val lost: Network? = null,
        val rejected: Network? = null,
        val pending: PendingSuggestion? = null,
    ) {
        fun accepts(candidate: Network) = (selected == null || selected == candidate) && lost != candidate && rejected != candidate

        fun tracks(candidate: Network) = if (selected != null) selected == candidate else rejected == null

        fun withoutMatch(
            network: Network,
            best: Network? = selected,
        ): SuggestionObservation {
            val tracked = this.network == network || pending?.network == network || independent == network
            return SuggestionObservation(
                owner = owner,
                selected = best,
                lost = if (tracked) network else lost,
                rejected = network,
                reservations = reservations,
                delivered = delivered,
            )
        }

        fun select(best: Network): SuggestionObservation {
            val previous = selected ?: network ?: pending?.network ?: independent
            return if (previous == null || previous == best) copy(selected = best) else withoutMatch(previous, best)
        }

        private fun radioIdentity(expected: SuggestionOwner): IdentityCheck =
            checkRadioIdentity(WifiIdentity.bandForChannel(expected.channel), expected.securityType, frequency, security)

        fun matches(expected: SuggestionOwner) = owner === expected && radioIdentity(expected) == IdentityCheck.MATCH

        fun withOwner(next: SuggestionOwner?): SuggestionObservation {
            val updated = copy(owner = next, independent = null, pending = null, delivered = null, reservations = emptySet())
            if (next == null || network == null) return updated
            return when (radioIdentity(next)) {
                IdentityCheck.MATCH -> updated
                IdentityCheck.INCOMPLETE -> updated.copy(network = null, matchGeneration = null, presence = Any())
                IdentityCheck.CONFLICT -> updated.withoutMatch(network)
            }
        }
    }

    private inner class PendingSuggestion(
        val request: SuggestionRequest?,
        val owner: SuggestionOwner,
        val network: Network,
        val isCancelled: () -> Boolean,
    ) : AutoCloseable {
        val listener = AtomicReference<ConnectivityManager.NetworkCallback?>()

        var candidateBinding: CandidateBinding? = null
        var installed = false
        var internet = false

        fun checkTarget(
            capabilities: NetworkCapabilities,
            retry: Boolean,
        ): BindingBlock? {
            if (retry && !owner.allowBindRetry) return BindingBlock.DISABLED
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)) return BindingBlock.TRUSTED
            if (internet && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return BindingBlock.VALIDATED
            val original = request ?: return BindingBlock.SUGGESTION_CHANGED
            val state = suggestionState(owner)
            if (state == SuggestionState.ACCESS_REVOKED || !WifiConnectionPermissions.canReadWifiSsid(context)) {
                return BindingBlock.ACCESS_REVOKED
            }
            val seen = original.observation.get()
            if (suggestionRequest.get() !== original ||
                state != SuggestionState.CURRENT ||
                seen?.pending !== this ||
                !seen.accepts(network)
            ) {
                return BindingBlock.SUGGESTION_CHANGED
            }
            val info = capabilities.transportInfo as? WifiInfo ?: return BindingBlock.IDENTITY_CHANGED
            val band = WifiIdentity.bandForChannel(owner.channel)
            val matched = seen.network == network && seen.matches(owner)
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != internet ||
                (internet && !matched) ||
                (seen.internet != null && seen.internet != internet)
            ) {
                return BindingBlock.INTERNET
            }
            val identity = original.identity(owner, capabilities)
            if (identity == IdentityCheck.CONFLICT ||
                checkRadioIdentity(band, owner.securityType, info.frequency, info.currentSecurityType) != IdentityCheck.MATCH
            ) {
                return BindingBlock.IDENTITY_CHANGED
            }
            if (identity == IdentityCheck.INCOMPLETE) {
                val proof =
                    if (retry) {
                        matched && seen.matchGeneration == refusalGeneration.get()
                    } else {
                        matched || seen.independent == network
                    }
                if (!proof) return BindingBlock.IDENTITY_REDACTED
            }
            return null
        }

        fun register(bind: () -> Boolean): Boolean {
            registeringSuggestion.set(this)
            return try {
                bind()
            } finally {
                registeringSuggestion.remove()
            }
        }

        fun replaced(): Boolean = listener.get()?.let(binding::isReplaced) == true

        fun rollback(whenUnbound: () -> Unit) {
            close()
            if (listener.get() != null) binding.whenUnbound(whenUnbound)
        }

        override fun close() {
            val callback =
                synchronized(binding) {
                    if (!installed) listener.set(null)
                    listener.get()
                }
            if (callback != null) {
                if (!binding.retireIfUnclaimed(callback)) return
                runCatching { connectivityManager.unregisterNetworkCallback(callback) }
            }
            releaseUnboundSuggestion(request, owner, network, this)
        }
    }

    private inner class SuggestionRequest(
        val ssid: String,
        val bssid: MacAddress?,
    ) : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
        val observation = AtomicReference<SuggestionObservation?>(SuggestionObservation())
        val network get() = observation.get()?.network
        val owner get() = observation.get()?.owner

        fun reserve(
            expected: SuggestionOwner,
            ticket: Any,
            unsampledOnly: Boolean = false,
        ): SuggestionObservation? =
            observation
                .updateAndGet { seen ->
                    when {
                        seen?.owner !== expected -> seen
                        unsampledOnly && (seen.pending != null || seen.delivered != null) -> seen
                        else -> seen.copy(reservations = seen.reservations + ticket)
                    }
                }?.takeIf { ticket in it.reservations }

        fun removeReservation(ticket: Any): Boolean =
            observation
                .getAndUpdate { seen ->
                    if (seen != null && ticket in seen.reservations) seen.copy(reservations = seen.reservations - ticket) else seen
                }?.reservations
                ?.contains(ticket) == true

        fun identity(
            expected: SuggestionOwner?,
            capabilities: NetworkCapabilities,
        ): IdentityCheck =
            checkWifiIdentity(ssid, bssid, expected?.let { WifiIdentity.bandForChannel(it.channel) }, expected?.securityType, capabilities)

        private fun rejectsCapabilities(
            capabilities: NetworkCapabilities,
            internet: Boolean,
        ): Boolean =
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) ||
                internet &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

        fun recordIndependentMatch(
            initial: SuggestionObservation,
            network: Network,
            capabilities: NetworkCapabilities,
        ) {
            val expected = initial.owner ?: return
            val identity = identity(expected, capabilities)
            val internet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val conflict = rejectsCapabilities(capabilities, internet) || identity == IdentityCheck.CONFLICT
            observation.updateAndGet { seen ->
                when {
                    seen?.owner !== expected || seen.presence !== initial.presence || seen.pending != null || !seen.accepts(network) -> seen
                    conflict || seen.internet != null && seen.internet != internet -> seen.withoutMatch(network)
                    internet -> seen.copy(internet = true)
                    identity != IdentityCheck.MATCH -> seen
                    else -> seen.copy(independent = network, internet = false)
                }
            }
        }

        override fun onAvailable(network: Network) {
            if (suggestionRequest.get() === this) observation.updateAndGet { it?.select(network) }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities,
        ) {
            val generationAtEntry = refusalGeneration.get()
            if (suggestionRequest.get() !== this) return
            val info = capabilities.transportInfo as? WifiInfo
            val internet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val ineligible = rejectsCapabilities(capabilities, internet)
            observation.updateAndGet { seen ->
                if (seen == null || !seen.tracks(network)) return@updateAndGet seen
                val identity = identity(seen.owner, capabilities)
                if (ineligible || identity == IdentityCheck.CONFLICT) return@updateAndGet seen.withoutMatch(network)
                val changed = seen.pending?.network?.let { it != network } == true || seen.internet != null && seen.internet != internet
                if (identity == IdentityCheck.INCOMPLETE || info == null) {
                    return@updateAndGet if (changed) seen.withoutMatch(network) else seen.copy(internet = internet)
                }
                val sameMatch = !changed && seen.network == network
                if (sameMatch && seen.matchGeneration != null && seen.matchGeneration > generationAtEntry) return@updateAndGet seen
                seen.copy(
                    network = network,
                    presence = if (sameMatch) seen.presence else Any(),
                    frequency = info.frequency,
                    security = info.currentSecurityType,
                    internet = internet,
                    matchGeneration = generationAtEntry,
                    lost = seen.lost?.takeUnless { it == network },
                    rejected = null,
                    pending = seen.pending.takeUnless { changed },
                    independent = null,
                )
            }
        }

        override fun onLost(network: Network) {
            observation.updateAndGet { seen ->
                if (seen?.selected == network ||
                    seen?.network == network ||
                    seen?.pending?.network == network ||
                    seen?.independent == network
                ) {
                    seen.withoutMatch(network, best = null)
                } else {
                    seen
                }
            }
        }

        fun withdrawUnlessMatched(
            owner: SuggestionOwner,
            shouldProceed: () -> Boolean,
        ): SuggestionWithdrawal<Network> {
            while (true) {
                val seen = observation.get() ?: return SuggestionWithdrawal.Superseded
                if (seen.owner !== owner || !shouldProceed() || suggestionRequest.get() !== this) return SuggestionWithdrawal.Superseded
                if (seen.network != null && seen.matches(owner)) {
                    if (observation.get() !== seen) continue
                    return SuggestionWithdrawal.Candidate(seen.network)
                }
                if (observation.compareAndSet(seen, null)) return SuggestionWithdrawal.Withdrawn
            }
        }
    }

    /** 只选择已绑定、建议请求核验过的网络或系统 active Wi-Fi。 */
    override fun currentWifiNetwork(): Network? =
        chooseWifiNetworkTarget(
            binding.current() ?: suggestionRequest.get()?.network,
            connectivityManager.activeNetwork,
            ::isWifiNetwork,
        )

    private fun networkCapabilities(network: Network): NetworkCapabilities? =
        runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()

    private fun wifiCapabilities(network: Network): NetworkCapabilities? =
        networkCapabilities(network)?.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }

    /**
     * Reads system Wi-Fi state independently from any process-private binding.
     * Inspects all non-bound `TRANSPORT_WIFI` networks rather than only `activeNetwork`,
     * because an unvalidated car hotspot often leaves `CELLULAR` as `activeNetwork`.
     */
    override fun systemActiveWifiState(ssid: String): SystemWifiState {
        val targets =
            runCatching {
                systemWifiNetworks(
                    bound = binding.current(),
                    active = connectivityManager.activeNetwork,
                    all = connectivityManager.allNetworks.toList(),
                    isWifi = ::isTrustedWifiNetwork,
                )
            }.getOrElse { return SystemWifiState.UNKNOWN }
        if (targets.isEmpty()) return SystemWifiState.NONE
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return SystemWifiState.UNKNOWN
        }
        val targetSet = targets.toSet()
        val observed = ConcurrentHashMap<Network, String>()
        val latch = CountDownLatch(1)
        val observer =
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    if (network !in targetSet) return
                    val actual = WifiIdentity.normalizeSsid((capabilities.transportInfo as? WifiInfo)?.ssid) ?: return
                    observed[network] = actual
                    if (WifiIdentity.matches(ssid, actual) || observed.size >= targetSet.size) {
                        latch.countDown()
                    }
                }
            }
        val request = wifiRequest(requireTrusted = true)
        return try {
            connectivityManager.registerNetworkCallback(request, observer)
            latch.await(1_000, TimeUnit.MILLISECONDS)
            classifySystemWifiState(
                targetSsid = ssid,
                systemWifiCount = targetSet.size,
                hasLocationPermission = true,
                observedSsids = observed.values,
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            SystemWifiState.UNKNOWN
        } catch (_: Exception) {
            SystemWifiState.UNKNOWN
        } finally {
            runCatching { connectivityManager.unregisterNetworkCallback(observer) }
        }
    }

    /**
     * 按目标 SSID 取得可核验的 Wi-Fi `Network` 句柄；无定位权限时宁可失败也不猜网络。
     *
     * - 已绑定到某个 Wi-Fi 时只核验该绑定句柄，不跨到其它网络（避免绑定错网）。
     * - 无进程绑定时：先复用已核验的本地 suggestion 句柄；否则在短时回调中按 SSID 扫描
     *   `allNetworks`。临时静默路径清掉 suggestion request 后，蜂窝仍是 activeNetwork 且
     *   allNetworks 同时有 P2P/其它 Wi-Fi 时，目标句柄仍可通过 SSID 匹配拿到，不再退回 null。
     */
    override fun verifiedWifiNetwork(ssid: String): Network? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val suggested = suggestionRequest.get()
        if (suggested != null && WifiIdentity.matches(ssid, suggested.ssid)) {
            suggested.network?.takeIf { wifiCapabilities(it) != null }?.let { return it }
        }
        val bound = binding.current()
        if (bound != null) {
            val capabilities = wifiCapabilities(bound) ?: return null
            return bound.takeIf { WifiIdentity.matches(ssid, readWifiSsid(bound, capabilities)) }
        }
        // 系统 activeNetwork 是 Wi-Fi 时保持既有“只核验 active Wi-Fi 句柄”的路径（含 trusted 请求约束）；
        // 仅当 activeNetwork 为蜂窝/null 且可能存在未被 activeNetwork 返回的临时热点时扫描 allNetworks。
        val activeWifi =
            runCatching { connectivityManager.activeNetwork }.getOrNull()?.takeIf { network ->
                wifiCapabilities(network) != null
            }
        if (activeWifi != null) {
            val capabilities = wifiCapabilities(activeWifi) ?: return null
            return activeWifi.takeIf { WifiIdentity.matches(ssid, readWifiSsid(activeWifi, capabilities)) }
        }
        val candidates =
            runCatching {
                connectivityManager.allNetworks.filter { network ->
                    connectivityManager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
            }.getOrDefault(emptyList())
        if (candidates.isEmpty()) return null
        val requireTrusted = candidates.all { isTrustedWifiNetwork(it) }
        val request = wifiRequest(requireTrusted = requireTrusted)
        val local = suggested?.takeIf { WifiIdentity.matches(ssid, it.ssid) }
        val initial = local?.observation?.get()?.takeIf { it.owner != null }
        val matched = ConcurrentHashMap<Network, NetworkCapabilities>()
        val latch = CountDownLatch(1)
        val observer =
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    if (initial != null &&
                        matched.containsKey(network) &&
                        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
                        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        local.identity(initial.owner, capabilities) == IdentityCheck.INCOMPLETE
                    ) {
                        return
                    }
                    val actual = (capabilities.transportInfo as? WifiInfo)?.ssid
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && WifiIdentity.matches(ssid, actual)) {
                        matched[network] = capabilities
                        latch.countDown()
                    } else {
                        matched.remove(network)
                    }
                }

                override fun onLost(network: Network) {
                    matched.remove(network)
                }
            }
        return try {
            connectivityManager.registerNetworkCallback(request, observer)
            latch.await(1_000, TimeUnit.MILLISECONDS)
            val result =
                matched.entries.firstOrNull { it.key == initial?.selected }
                    ?: matched.entries.firstOrNull { local != null && !it.value.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) }
                    ?: matched.entries.firstOrNull() ?: return null
            if (initial != null && suggestionRequest.get() === local && WifiConnectionPermissions.canReadWifiSsid(context)) {
                local.recordIndependentMatch(initial, result.key, result.value)
            }
            result.key
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { connectivityManager.unregisterNetworkCallback(observer) }
        }
    }

    /** The user's already-connected saved network may outrank a local-only suggestion with the same SSID. */
    override fun trustedWifiNetwork(ssid: String): Network? {
        if (ssid.isBlank() ||
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return runCatching {
            connectivityManager.allNetworks
                .filter { network ->
                    val capabilities = wifiCapabilities(network) ?: return@filter false
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
                        WifiIdentity.matches(ssid, readWifiSsid(network, capabilities))
                }.singleOrNull()
        }.getOrNull()
    }

    /** 从 ctrl 入站连接的本机地址反查实际承载它的 Wi-Fi Network。 */
    fun wifiNetworkWithLocalAddress(address: String): Network? {
        val target = address.substringBefore('%')
        return runCatching {
            connectivityManager.allNetworks.firstOrNull { network ->
                connectivityManager
                    .getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                    connectivityManager
                        .getLinkProperties(network)
                        ?.linkAddresses
                        ?.any { it.address.hostAddress?.substringBefore('%') == target } == true
            }
        }.getOrNull()
    }

    /**
     * 应用专属网络被系统断开（热点关闭/离开范围）时回调。会话层据此提示用户；
     * 空实现 = 不关心（例如手动绑定路径）。
     */
    @Volatile
    var onNetworkLost: ((ssid: String, attemptId: String?) -> Unit)? = null

    /**
     * 当前绑定网络的默认路由网关（车机热点场景 = 车机 IP），按 IPv4 → 全局 IPv6 →
     * 链路本地排序（[EndpointHosts.gatewayCandidates]）。没有有效网关时使用 DHCP 服务器地址。
     */
    fun gatewayCandidates(): List<String> {
        val network = currentNetwork ?: return emptyList()
        return try {
            val properties = connectivityManager.getLinkProperties(network) ?: return emptyList()
            val gateways =
                properties.routes
                    .filter { it.isDefaultRoute }
                    .mapNotNull { it.gateway?.hostAddress }
            EndpointHosts.gatewayCandidates(gateways, properties.dhcpServerAddress?.hostAddress)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** [gatewayCandidates] 的首选项。 */
    fun gatewayAddress(): String? = gatewayCandidates().firstOrNull()

    /**
     * 本机在当前绑定网络上的 IPv4 地址（如 10.174.189.57）。
     * 用于 mDNS 结果过滤：手机双归属（连车机热点 + 自己开热点共享给电脑）时，
     * mDNS 会跨网发现电脑的 AirPlay 接收器——非本网段地址一律不是车机。
     */
    fun localIpv4Address(): String? {
        val network = currentNetwork ?: return null
        return try {
            connectivityManager
                .getLinkProperties(network)
                ?.linkAddresses
                ?.mapNotNull { it.address.hostAddress }
                ?.firstOrNull { it.contains('.') && !it.contains(':') }
                ?.substringBefore('/')
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Reads existing Wi-Fi identities without requesting another connection.
     * Android 12+ always redacts SSIDs from synchronous getNetworkCapabilities;
     * location permission plus FLAG_INCLUDE_LOCATION_INFO are required here.
     */
    @WorkerThread
    override fun currentWifiSsid(): String? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null

        // 优先本进程绑定或建议请求核验过的车机网络；否则只接受系统 active Wi-Fi。
        // 不能取“任一 Wi-Fi 回调的第一个结果”——手机热点、P2P 与车机热点并存时会选错。
        // 已失效的绑定网络不会再有回调，选它只会白等满 1 s 的 latch。
        // minSdk 31：同步 getNetworkCapabilities 的 SSID 恒被脱敏，只能走下方带定位信息的回调。
        val target = currentWifiNetwork() ?: return null
        val capabilities = wifiCapabilities(target) ?: return null
        return readWifiSsid(target, capabilities)
    }

    private fun readWifiSsid(
        target: Network,
        capabilities: NetworkCapabilities,
    ): String? = WifiIdentity.normalizeSsid(readWifiInfo(target, capabilities)?.ssid)

    private fun readWifiInfo(
        target: Network,
        capabilities: NetworkCapabilities,
        timeoutMs: Long = 1_000L,
        await: (CountDownLatch, Long) -> Boolean = { latch, millis -> latch.await(millis, TimeUnit.MILLISECONDS) },
    ): WifiInfo? {
        val request = wifiRequest(requireTrusted = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
        val result = AtomicReference<WifiInfo?>(null)
        val latch = CountDownLatch(1)
        val observer =
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    if (network != target) return
                    val info = capabilities.transportInfo as? WifiInfo ?: return
                    if (WifiIdentity.normalizeSsid(info.ssid) == null) return
                    if (result.compareAndSet(null, info)) latch.countDown()
                }
            }
        return try {
            connectivityManager.registerNetworkCallback(request, observer)
            if (await(latch, timeoutMs)) result.get() else null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { connectivityManager.unregisterNetworkCallback(observer) }
        }
    }

    @WorkerThread
    fun discoveryReplacementProbe(
        attemptId: String,
        ssid: String,
        securityType: Int,
        channel: Int,
        await: (CountDownLatch, Long) -> Boolean = { latch, millis -> latch.await(millis, TimeUnit.MILLISECONDS) },
        credentialsCurrent: () -> Boolean = { true },
    ): ((Long) -> WifiConfirmation<Network>?)? {
        val original = networkFor(attemptId) ?: return null
        val band = WifiIdentity.bandForChannel(channel) ?: return null
        if (securityType !in 2..4) return null

        fun activeWifi(network: Network): Boolean =
            credentialsCurrent() &&
                connectivityManager.activeNetwork == network &&
                isTrustedWifiNetwork(network) &&
                WifiConnectionPermissions.canReadWifiSsid(context)

        fun accessPoint(
            network: Network,
            remaining: Long = 500L,
        ): String? {
            if (!activeWifi(network)) return null
            val info = readWifiInfo(network, wifiCapabilities(network) ?: return null, minOf(remaining, 500L), await) ?: return null
            if (!WifiIdentity.matches(ssid, info.ssid) ||
                securityType !in securityTypesOf(info.currentSecurityType) ||
                !WifiIdentity.frequencyMatchesBand(info.frequency, band)
            ) {
                return null
            }
            val address = info.bssid?.lowercase() ?: return null
            return address.takeIf {
                it != "02:00:00:00:00:00" &&
                    it != "00:00:00:00:00:00" &&
                    runCatching { MacAddress.fromString(it).addressType == MacAddress.TYPE_UNICAST }.getOrDefault(false)
            }
        }

        val expected = accessPoint(original) ?: return null
        if (networkFor(attemptId) != original) return null
        return { remaining ->
            confirmNetwork(
                select = {
                    connectivityManager.activeNetwork?.takeIf {
                        it != original && currentNetwork == null && accessPoint(it, remaining) == expected
                    }
                },
                stillValid = ::activeWifi,
                verifyIdentity = { accessPoint(it) == expected && activeWifi(it) },
            )
        }
    }

    /**
     * 读取当前 Wi-Fi 的安全类型候选与频道，供 C2-3 身份实验判断缓存是否已过期。
     * 无定位权限或读不到时返回 null；绝不按不可读信息猜测网络身份。
     */
    override fun currentWifiLinkIdentity(): LiveWifiIdentity? {
        if (context.checkPermission(
                Manifest.permission.ACCESS_FINE_LOCATION,
                android.os.Process.myPid(),
                android.os.Process.myUid(),
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        val target = currentWifiNetwork() ?: return null
        val targetCapabilities = wifiCapabilities(target) ?: return null
        val result = AtomicReference<LiveWifiIdentity?>(null)
        val latch = CountDownLatch(1)
        val observer =
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    if (network != target) return
                    val info = capabilities.transportInfo as? WifiInfo ?: return
                    val identity =
                        LiveWifiIdentity(
                            securityTypes = securityTypesOf(info.currentSecurityType),
                            channel = channelForFrequency(info.frequency),
                        )
                    if (identity.securityTypes.isEmpty() && identity.channel == null) return
                    if (result.compareAndSet(null, identity)) latch.countDown()
                }
            }
        val request = wifiRequest(requireTrusted = targetCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
        return try {
            connectivityManager.registerNetworkCallback(request, observer)
            latch.await(1_000, TimeUnit.MILLISECONDS)
            result.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { connectivityManager.unregisterNetworkCallback(observer) }
        }
    }

    private fun wifiRequest(requireTrusted: Boolean): NetworkRequest =
        NetworkRequest
            .Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .apply {
                if (!requireTrusted) removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
            }.build()

    /** Match a live system Wi-Fi without opening the specifier confirmation dialog. */
    fun isConnectedTo(ssid: String): Boolean = WifiIdentity.matches(ssid, currentWifiSsid())

    /** 检查目标热点是否已连接或出现在近期扫描结果中（不主动触发扫描、无权限时返回 false）。 */
    fun isSsidNearby(ssid: String): Boolean {
        if (ssid.isBlank()) return false
        if (isConnectedTo(ssid)) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return false
        val nowMicros = SystemClock.elapsedRealtimeNanos() / 1_000
        return runCatching {
            wifi.scanResults.any {
                nowMicros - it.timestamp in 0..NEARBY_SCAN_AGE_MICROS &&
                    it.wifiSsid?.toString()?.removeSurrounding("\"") == ssid
            }
        }.getOrDefault(false)
    }

    /** Availability only; does not infer the identity of a Wi-Fi whose SSID is redacted. */
    override fun hasExistingWifi(): Boolean =
        runCatching {
            connectivityManager.allNetworks.any {
                connectivityManager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrDefault(false)

    /**
     * 系统里唯一的一张 Wi-Fi 网络；两张及以上并存时返回 null。
     *
     * 没有定位权限（`verifiedWifiNetwork` 拿不到 SSID）时，用它证明「唯一性」：
     * Shizuku 读到的站端 SSID 与目标一致，而系统只有这一张 Wi-Fi，该句柄只能是目标。
     * 多张并存时手机热点/P2P 都可能混进来，仍必须由用户确认，不做猜测。
     */
    override fun singleWifiNetwork(): Network? =
        runCatching {
            connectivityManager.allNetworks
                .filter {
                    connectivityManager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }.singleOrNull()
        }.getOrNull()

    /**
     * 本机在当前绑定网络上的全部 IPv6 地址。
     *
     * mDNS 结果的网段验收用：奥迪 4xxx 的 `_airplay._tcp` 常只发链路本地 IPv6，
     * 旧过滤只按 IPv4 前缀判定，会把车机本身也当成「非本网段」丢掉（2026-10-19）。
     */
    fun localIpv6Addresses(): List<String> {
        val network = currentNetwork ?: return emptyList()
        return try {
            connectivityManager
                .getLinkProperties(network)
                ?.linkAddresses
                ?.mapNotNull { it.address.hostAddress }
                ?.filter { it.contains(':') }
                ?.map { it.substringBefore('%').substringBefore('/') }
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 提交持久 MAC 建议；与清除建议共用短锁，避免与旧轮次清理交错。 */
    override fun suggestCarPlayNetwork(
        ssid: String,
        passphrase: String,
        securityType: Int,
        channel: Int,
        localOnly: Boolean,
        owner: SuggestionOwner?,
    ): Boolean =
        suggestionMutationGate.run {
            val accepted = suggestCarPlayNetworkLocked(ssid, passphrase, securityType, channel, localOnly)
            if (accepted && localOnly) {
                suggestionRequest.get()?.observation?.updateAndGet { it?.withOwner(owner) }
            }
            accepted
        }

    override fun suggestionState(
        owner: SuggestionOwner,
        network: Network?,
    ): SuggestionState {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return SuggestionState.ACCESS_REVOKED
        }
        val current = suggestionRequest.get() ?: return SuggestionState.LOST
        val seen = current.observation.get() ?: return SuggestionState.LOST
        val active = suggestionRequest.get() ?: return SuggestionState.LOST
        if (active !== current || seen.owner !== owner) return SuggestionState.SUPERSEDED
        if (network != null && (seen.network != network || !seen.matches(owner))) return SuggestionState.LOST
        return SuggestionState.CURRENT
    }

    override fun matchedSuggestion(owner: SuggestionOwner): Network? =
        suggestionRequest
            .get()
            ?.observation
            ?.get()
            ?.takeIf { it.matches(owner) }
            ?.network

    override fun reserveUnboundSuggestion(owner: SuggestionOwner): AutoCloseable? {
        val request = suggestionRequest.get() ?: return null
        val ticket = Any()
        val seen = request.reserve(owner, ticket, unsampledOnly = true) ?: return null
        return AutoCloseable {
            if (request.removeReservation(ticket)) releaseUnboundSuggestion(request, owner, seen.network ?: seen.lost)
        }
    }

    override fun sampleSuggestion(
        owner: SuggestionOwner,
        network: Network,
        fromCallback: Boolean,
        isCancelled: () -> Boolean,
    ): SuggestionCandidate<Network> {
        val request = suggestionRequest.get()
        val pending = PendingSuggestion(request, owner, network, isCancelled)
        val sampled =
            request?.observation?.updateAndGet { seen ->
                if (seen?.owner !== owner || !seen.accepts(network) || seen.pending != null) {
                    seen
                } else {
                    seen.copy(pending = pending)
                }
            }
        val observed = fromCallback || sampled?.network == network

        fun check(commit: Boolean): Boolean {
            if (request == null || !ownsSuggestion(owner)) return false

            fun confirm(): Boolean {
                while (true) {
                    val seen = request.observation.get() ?: return false
                    if (seen.pending !== pending || suggestionRequest.get() !== request) return false
                    if ((observed || seen.network != null) && (seen.network != network || !seen.matches(owner))) return false
                    if (!commit) return true
                    if (request.observation.compareAndSet(seen, seen.copy(pending = null, independent = null, delivered = network))) {
                        return suggestionRequest.get() === request
                    }
                }
            }
            val listener = pending.listener.get() ?: return confirm()
            val attempt = pending.candidateBinding ?: return false
            return if (commit) {
                attempt.publish(::confirm)
            } else {
                attempt.valid() && confirm() && binding.requestFor(network) === listener
            }
        }
        return SuggestionCandidate(network, ::check, pending::rollback, pending::register, pending::replaced)
    }

    override fun withdrawLocalSuggestion(
        ssid: String,
        owner: SuggestionOwner,
        shouldProceed: () -> Boolean,
    ): SuggestionWithdrawal<Network> =
        suggestionMutationGate.run {
            val current = suggestionRequest.get()
            if (current == null || !WifiIdentity.matches(ssid, current.ssid)) return@run SuggestionWithdrawal.Superseded
            val result = current.withdrawUnlessMatched(owner, shouldProceed)
            if (result == SuggestionWithdrawal.Withdrawn) clearCarPlayNetworkSuggestionsLocked(ssid)
            result
        }

    private fun suggestCarPlayNetworkLocked(
        ssid: String,
        passphrase: String,
        securityType: Int,
        channel: Int,
        localOnly: Boolean,
    ): Boolean {
        if (ssid.isBlank()) return false
        if (!WifiConnectionPermissions.canReadWifiSsid(context)) {
            log("WiFi: 缺少精确位置权限或位置服务，无法核验持久 MAC 建议——改用应用专属网络")
            return false
        }
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return false
        val builder =
            WifiNetworkSuggestion
                .Builder()
                .setSsid(ssid)
                // CarPlay 配件热点通常不广播 SSID；广播热点也会响应 directed probe。
                .setIsHiddenSsid(true)
                .setPriority(100)
                .setIsAppInteractionRequired(false)
                .setMacRandomizationSetting(WifiNetworkSuggestion.RANDOMIZATION_PERSISTENT)
                .setUntrusted(localOnly)
        if (localOnly) builder.setCredentialSharedWithUser(false)
        when (securityType) {
            0 -> Unit
            1 -> return false
            2, 3 -> {
                if (passphrase.isEmpty()) return false
                if (WifiConnectCommand.shouldForceWpa3ForLongName(ssid, passphrase, securityType, forceWpa3LongName())) {
                    builder.setWpa3Passphrase(passphrase)
                } else {
                    builder.setWpa2Passphrase(passphrase)
                }
            }
            4 -> {
                if (passphrase.isEmpty()) return false
                builder.setWpa3Passphrase(passphrase)
            }
            else -> return false
        }
        val frequency = WifiIdentity.frequencyForChannel(channel)
        val security = WifiIdentity.scanSecurityFor(securityType)
        val bssid =
            if (frequency != null && security != null) {
                suggestionBssids.select(ssid, frequency, scanBssid(wifi, ssid, frequency, security))
            } else {
                null
            }
        if (bssid != null) {
            builder.setBssid(bssid)
            log("WiFi: 持久 MAC 建议按车机信道 $channel（$frequency MHz）锁定接入点")
        } else if (frequency != null) {
            log("WiFi: 车机信道 $channel（$frequency MHz）暂未扫到唯一接入点，按 SSID 提交持久 MAC 建议")
        }
        val suggestion = builder.build()
        val request = if (localOnly) wifiRequest(requireTrusted = false) else null
        val submitted =
            submitSuggestionWithRequest(
                localOnly = localOnly,
                createCallback = { SuggestionRequest(ssid, bssid) },
                slot = suggestionRequest,
                canReuseExisting = { current -> WifiIdentity.matches(ssid, current.ssid) && bssid == current.bssid },
                releaseExisting = ::releaseSuggestion,
                registerRequest = { callback -> connectivityManager.requestNetwork(request!!, callback) },
                unregisterRequest = { callback -> connectivityManager.unregisterNetworkCallback(callback) },
                addSuggestion = {
                    var status = WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS
                    val outcome =
                        syncNetworkSuggestion(
                            desired = suggestion,
                            existingForSsid = { wifi.networkSuggestions.filter { it.ssid == ssid } },
                            removeExisting = { wifi.removeNetworkSuggestions(it) },
                            addDesired = { target ->
                                status = runCatching { wifi.addNetworkSuggestions(listOf(target)) }.getOrDefault(-1)
                                status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS
                            },
                            matchesDesired = { existing, target ->
                                existing == target && suggestionLocalOnly[ssid] == localOnly
                            },
                        )
                    if (outcome == SuggestionSyncOutcome.FAILED) {
                        suggestionLocalOnly.remove(ssid)
                    } else {
                        suggestionLocalOnly[ssid] = localOnly
                    }
                    when (outcome) {
                        SuggestionSyncOutcome.REUSED -> {
                            log("WiFi: 复用已提交的持久 MAC 网络建议 \"$ssid\"")
                            true
                        }
                        SuggestionSyncOutcome.ADDED -> {
                            log("WiFi: 提交持久 MAC 网络建议 \"$ssid\"（无需 Shizuku）status=$status ok=true")
                            true
                        }
                        SuggestionSyncOutcome.FAILED -> {
                            log("WiFi: 提交持久 MAC 网络建议 \"$ssid\"（无需 Shizuku）status=$status ok=false")
                            false
                        }
                    }
                },
                onRequestFailed = { e -> log("WiFi: 本地网络建议请求失败（${e.message}）") },
            )
        if (submitted && localOnly) {
            log("WiFi: 持久 MAC 车机网络仅用于本地连接，保留手机默认互联网路由")
        }
        return submitted
    }

    /**
     * 清除**本应用**为目标 SSID 提交的持久 MAC 网络建议，防止旧建议出现在
     * `getPrivilegedConfiguredNetworks()` 时被临时静默入网误判为用户手动保存网络。
     * `networkSuggestions` / `removeNetworkSuggestions` 只操作本应用自己的建议，不会删除
     * 其它应用的建议；同时仅释放目标 SSID 对应的本地 `suggestionRequest`。
     *
     * [clearPhoneModeCarPlayNetworkSuggestions] 在手机流量优先会话末调用，处理按既有设计保留的
     * 普通 suggestion 路径：它不再是“跨会话保留”，而是按本应用提交的 SSID 精确清理。
     */
    override fun clearCarPlayNetworkSuggestions(ssid: String) {
        clearCarPlayNetworkSuggestions(ssid) { true }
    }

    override fun clearCarPlayNetworkSuggestions(
        ssid: String,
        shouldProceed: () -> Boolean,
    ) {
        if (ssid.isBlank()) return
        suggestionMutationGate.runIf(shouldProceed) { clearCarPlayNetworkSuggestionsLocked(ssid) }
    }

    /**
     * 手机流量优先会话末清除本应用提交的全部持久 MAC 建议（issue #312）。
     *
     * 只按本进程 `suggestionLocalOnly` 记录过的 SSID 移除：这些 SSID 全部是本应用为车机热点
     * 提交的建议，`removeNetworkSuggestions` 也只作用于本应用，不会删除其它应用的建议或用户
     * 保存的网络。移除成功后释放对应本地建议请求并删除标记；移除失败保留标记，交由下次会话末
     * 重试，避免系统凭旧建议继续自动加入车机热点。
     */
    override fun clearPhoneModeCarPlayNetworkSuggestions(): Int {
        if (suggestionLocalOnly.isEmpty()) return 0
        return suggestionMutationGate.run {
            // 锁内重读：提交/清除建议共用同一把锁，等待期间标记可能已变化。
            val submittedSsids = suggestionLocalOnly.keys.toList()
            val wifi = wifiManager ?: return@run 0
            val suggestions = runCatching { wifi.networkSuggestions }.getOrNull().orEmpty()
            val cleanup =
                cleanupSubmittedSuggestions(
                    submittedSsids = submittedSsids,
                    existing = suggestions,
                    suggestionSsid = { it.ssid },
                    remove = { matches ->
                        val status = runCatching { wifi.removeNetworkSuggestions(matches) }.getOrDefault(-1)
                        if (status != WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
                            log("WiFi: 会话末清除手机流量优先的持久 MAC 网络建议失败（status=$status）")
                            false
                        } else {
                            true
                        }
                    },
                )
            for (ssid in cleanup.clearedSsids) {
                releaseSuggestionForSsid(ssid)
                suggestionLocalOnly.remove(ssid)
            }
            if (cleanup.removed > 0) {
                log("WiFi: 会话末已清除本应用以手机流量优先提交的 ${cleanup.removed} 条持久 MAC 网络建议（不改用户保存网络）")
            }
            if (cleanup.failed) log("WiFi: 仍有手机流量优先的持久 MAC 网络建议未能清除——将在下次会话末重试")
            cleanup.removed
        }
    }

    private fun clearCarPlayNetworkSuggestionsLocked(ssid: String) {
        releaseSuggestionForSsid(ssid)
        val wifi = wifiManager ?: return
        val suggestions = runCatching { wifi.networkSuggestions }.getOrNull().orEmpty()
        if (suggestions.isEmpty()) return
        val removed =
            removeMatchingSuggestionEntries(
                ssid = ssid,
                existing = suggestions,
                suggestionSsid = { it.ssid },
                remove = { matches ->
                    val status = runCatching { wifi.removeNetworkSuggestions(matches) }.getOrDefault(-1)
                    if (status != WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
                        log("WiFi: 清除本应用持久 MAC 网络建议失败（status=$status）")
                        false
                    } else {
                        true
                    }
                },
            )
        if (removed > 0) {
            suggestionLocalOnly.keys.filter { WifiIdentity.matches(ssid, it) }.forEach(suggestionLocalOnly::remove)
            log("WiFi: 已清除本应用为目标热点提交的 $removed 条持久 MAC 网络建议（不触碰其它应用）")
        }
    }

    private fun releaseSuggestionForSsid(ssid: String) {
        releaseSuggestionRequestIfMatches(
            ssid = ssid,
            slot = suggestionRequest,
            requestSsid = { it.ssid },
            release = { callback ->
                runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                log("WiFi: 已释放目标热点的本地持久 MAC 建议请求")
            },
        )
    }

    @Suppress("DEPRECATION")
    override fun triggerWifiScan(): Boolean = runCatching { wifiManager?.startScan() == true }.getOrDefault(false)

    /**
     * 用应用专属网络（`WifiNetworkSpecifier`）加入车机热点——**静默路径不可用时的兜底**。
     * 首次加入会弹一次系统确认框；网络不保存、不成为默认网络。
     *
     * 阻塞直到连接成功/系统拒绝/超时（内部 200ms 分片，[isCancelled] 可即时退出）。
     * 成功后进程网络已绑定，调用方可直接注册 mDNS / 建 socket。
     *
     * 安全类型映射按 0x5703（xcertplay Iap2WirelessSecurity）：
     * 0=NONE 1=WEP 2=WPA/WPA2 3=WPA3 过渡 4=WPA3 仅。
     * WEP 无对应 API（返回 [JoinResult.Unsupported]，调用方走旧路径）。
     */
    override fun joinCarPlayNetwork(
        ssid: String,
        passphrase: String,
        securityType: Int,
        channel: Int,
        receiverIdentity: WifiJoinTarget?,
        timeoutMillis: Long,
        requireReceiverBand: Boolean,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
        /** 首窗无回调时的快速探测（毫秒级 shell 往返 + ≤3s 绑定，必须不阻塞重发）。 */
        quickFallback: (() -> Network?)?,
        /** 重发窗也无回调后的深度兜底（connect-network，10s 量级——本轮窗口已过，为下一轮省时间）。 */
        deepFallback: (() -> Network?)?,
        /** 参数为请求发出时刻（uptimeMillis）；返回 true 表示系统选择框正等用户选择。 */
        userChoicePending: ((Long) -> Boolean)?,
        /** 中性等待端口：生产侧绑定可取消的 `scope.await`/`SessionCancelSignal.await`。 */
        awaitLatch: (CountDownLatch, Long) -> Boolean,
    ): JoinResult<Network> {
        val generation = releaseGeneration.get()

        fun cancelled() = isCancelled() || generation != releaseGeneration.get()
        if (cancelled()) return JoinResult.Unavailable
        val built =
            buildSpecifier(ssid, passphrase, securityType, channel)
                ?: return if (requireReceiverBand) JoinResult.Unavailable else JoinResult.Unsupported
        if (cancelled()) return JoinResult.Unavailable
        releaseForRebind()
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(built.specifier)
                .build()
        // 等待节奏按「车机窗口」设计（2026-10-23 奥迪 3315 真机日志定谳）：0x4301 后
        // 车机 ~15s 拆 BT、~21s 后 AirPlay 服务窗关闭（晚到即 ECONNREFUSED，BT 再健康
        // 也无法激活）——从 0x5703 起算的入网预算只有 ~9-14s。 specifier 挂起形态下
        // （「系统已保存该 SSID + 部分 ROM（Android 16/小米实测）」或 forget→request
        // 紧邻操作，请求**永久 pending** 零回调）各阶段的预算：
        //  ① 首窗 5s（2026-10-23 真机证实 5s 足以覆盖正常关联；挂起时尽快撤回以留足重发预算）；
        //  ② 快速探测（quickFallback：系统已自己连上该 SSID 则直接绑定，≤3s）；
        //  ③ 撤回间隔 400ms 后重发 specifier（实测挂起后 release→重发 1.6s 即入网——**被验证
        //     有效的恢复手段，必须紧跟探测**，避免同毫秒拆建触发 WifiNetworkFactory 竞态），20s 窗；
        //  ④ 深度兜底（deepFallback：connect-network 直连，10s 量级）——本轮窗口必然
        //     已过，价值是让手机先挂上热点，下一轮（车机 0.17s 即重连 BT）走「已连着」近路。
        // 旧 20s 首窗的教训：第 1 轮首窗没走完车机就拆链（15.2s），排在首窗**之后**的
        // 任何兜底都轮不到执行；第 2 轮 20s+1.6s=21.6s 入网时 7000 端口已拒绝连接。
        // 系统选择框正在等用户时不按首窗撤回：挂起形态没有选择框，重发才有意义；框在屏
        // 时重发只会撤掉用户正在看的框（提示「该应用已取消选择设备的请求」）再弹一次，
        // 2026-10-27 小米实测。此时首窗延长到用户选择或关闭框，最长 timeoutMillis。
        var windowOwner: ConnectivityManager.NetworkCallback? = null
        return runSpecifierJoin(
            ssid = ssid,
            timeoutMillis = timeoutMillis,
            automaticRetries = automaticRetries(),
            nowMs = SystemClock::uptimeMillis,
            isCancelled = ::cancelled,
            requestWindow = { windowLabel, windowMs, holdLimitMs, failure ->
                requestAndAwait(
                    ssid = ssid,
                    request = request,
                    target = built,
                    localOnly = localOnly,
                    receiverIdentity = receiverIdentity,
                    onRegistered = { windowOwner = it },
                    firstWindow = windowOwner == null,
                    timeoutMillis = windowMs,
                    isCancelled = ::cancelled,
                    failure = failure,
                    windowLabel = windowLabel,
                    userChoicePending = userChoicePending,
                    holdLimitMillis = holdLimitMs,
                    awaitLatch = awaitLatch,
                )
            },
            release = { windowOwner?.let(::retireRequest) },
            quickFallback = quickFallback,
            awaitSettle = { settleDelayMs ->
                awaitResendSettle(
                    settleDelayMs = settleDelayMs,
                    nowMs = SystemClock::uptimeMillis,
                    isCancelled = ::cancelled,
                    awaitLatch = awaitLatch,
                )
            },
            deepFallback = deepFallback,
            log = log,
        )
    }

    /**
     * Android 14+ 的应用专属网络失败监听只用于诊断：把笼统的 `onUnavailable` 细分为
     * 关联/鉴权/地址分配等阶段。注册失败每进程只记一次，不改变入网决策或重试窗口。
     */
    private fun observeLocalOnlyFailures(target: WifiNetworkSpecifier?): AutoCloseable? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return observeLocalOnlyFailuresApi34(target)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun observeLocalOnlyFailuresApi34(target: WifiNetworkSpecifier?): AutoCloseable? {
        val manager = wifiManager ?: return null
        val loggedReasons = ConcurrentHashMap.newKeySet<Int>()
        val listener =
            object : WifiManager.LocalOnlyConnectionFailureListener {
                override fun onConnectionFailed(
                    specifier: WifiNetworkSpecifier,
                    reason: Int,
                ) {
                    if (target != null && specifier != target) return
                    if (loggedReasons.add(reason)) {
                        log("WiFi: 应用专属网络失败阶段=${localOnlyFailureStage(reason)}")
                    }
                }
            }
        return try {
            manager.addLocalOnlyConnectionFailureListener(localOnlyFailureExecutor, listener)
            object : AutoCloseable {
                override fun close() {
                    runCatching { manager.removeLocalOnlyConnectionFailureListener(listener) }
                }
            }
        } catch (error: Exception) {
            if (localOnlyFailureRegistrationFailureLogged.compareAndSet(false, true)) {
                log("WiFi: 无法注册应用专属网络失败监听（${error.javaClass.simpleName}）")
            }
            null
        }
    }

    private fun retireRequest(callback: ConnectivityManager.NetworkCallback) {
        if (binding.retireForRebind(callback)) runCatching { connectivityManager.unregisterNetworkCallback(callback) }
    }

    private fun requestAndAwait(
        ssid: String,
        request: NetworkRequest,
        target: BuiltSpecifier,
        localOnly: Boolean,
        receiverIdentity: WifiJoinTarget?,
        onRegistered: (ConnectivityManager.NetworkCallback) -> Unit,
        firstWindow: Boolean,
        timeoutMillis: Long,
        isCancelled: () -> Boolean,
        failure: AtomicReference<JoinResult<Nothing>?>,
        windowLabel: String = "首窗",
        userChoicePending: ((Long) -> Boolean)? = null,
        holdLimitMillis: Long = timeoutMillis,
        awaitLatch: (CountDownLatch, Long) -> Boolean = { latch, ms -> latch.await(ms, TimeUnit.MILLISECONDS) },
    ): Network? {
        if (isCancelled()) return null
        val previousNetworks = runCatching { connectivityManager.allNetworks.toSet() }.getOrNull()
        val latch = CountDownLatch(1)
        val result = AtomicReference<Network?>(null)
        val matchGeneration = AtomicReference<Long?>(null)
        val incomplete = AtomicBoolean(false)
        val requestedAtMs = AtomicLong(SystemClock.uptimeMillis())
        val path = if (firstWindow) "private_first" else "private_resend"

        fun elapsedMs(): Long = (SystemClock.uptimeMillis() - requestedAtMs.get()).coerceAtLeast(0L)

        fun invalidPrivateHandle(
            network: Network,
            capabilities: NetworkCapabilities,
        ): BindingBlock? =
            when {
                previousNetworks == null || network in previousNetworks -> BindingBlock.REQUEST_CHANGED
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) -> BindingBlock.TRUSTED
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> BindingBlock.INTERNET
                capabilities.networkSpecifier != null &&
                    !runCatching { request.canBeSatisfiedBy(capabilities) }.getOrDefault(false) -> BindingBlock.REQUEST_CHANGED
                else -> null
            }

        fun isSystemWifi(
            network: Network,
            capabilities: NetworkCapabilities,
        ): Boolean {
            if (!localOnly) return false
            return invalidPrivateHandle(network, capabilities) != null ||
                runCatching { connectivityManager.activeNetwork == network }.getOrDefault(true)
        }

        val newCallback =
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO), PrivateRequest {
                @Volatile
                private var available: Network? = null

                override fun verifiedTarget(
                    network: Network,
                    capabilities: NetworkCapabilities,
                    band: Int?,
                    identity: WifiJoinTarget?,
                    expectedSsid: String?,
                    expectedSecurity: Int?,
                ): Boolean {
                    val sameTarget = receiverIdentity?.matches(identity) ?: (identity == null)
                    return sameTarget &&
                        (expectedSsid == null || expectedSsid == ssid) &&
                        (expectedSecurity == null || expectedSecurity == target.securityType) &&
                        target.band == band &&
                        target.checkIdentity(ssid, capabilities) != IdentityCheck.CONFLICT &&
                        result.get() == network &&
                        failure.get() == null
                }

                override fun onAvailable(network: Network) {
                    if (!binding.isCurrent(this) || failure.get() != null) return
                    if (available != null && network != available) {
                        revoke(available)
                        return
                    }
                    available = network
                }

                private var lastSignal: Int? = null

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    val generationAtEntry = refusalGeneration.get()
                    if (!binding.isCurrent(this) || failure.get() != null || network != available) return
                    if (isSystemWifi(network, networkCapabilities)) {
                        revoke(network, JoinResult.Blocked.IDENTITY_CONFLICT)
                        log("WiFi: 手机流量优先——系统热点不能作为应用专属网络")
                        return
                    }
                    lastSignal = networkCapabilities.signalStrength.takeIf { it in -126..-1 }
                    when (target.checkIdentity(ssid, networkCapabilities)) {
                        IdentityCheck.CONFLICT -> {
                            revoke(network, JoinResult.Blocked.IDENTITY_CONFLICT)
                            log("WiFi: 应用专属网络未通过热点身份、频段或安全类型核验")
                        }
                        IdentityCheck.INCOMPLETE -> {
                            matchGeneration.updateAndGet { previous -> previous?.takeIf { it > generationAtEntry } }
                            if (result.get() == network) return
                            incomplete.set(true)
                            if (!WifiConnectionPermissions.canReadWifiSsid(context)) {
                                revoke(network, JoinResult.Blocked.IDENTITY_UNAVAILABLE)
                            }
                        }
                        IdentityCheck.MATCH -> {
                            if (failure.get() != null || !binding.isCurrent(this)) return
                            matchGeneration.updateAndGet { previous -> maxOf(previous ?: generationAtEntry, generationAtEntry) }
                            result.set(network)
                            latch.countDown()
                        }
                    }
                }

                override fun onLosing(
                    network: Network,
                    maxMsToLive: Int,
                ) {
                    if (binding.isCurrent(this)) log("WiFi: 系统预告即将断开，剩余 ${maxMsToLive}ms，最近信号=$lastSignal")
                }

                override fun onUnavailable() {
                    if (!binding.isCurrent(this)) return
                    revoke(available, JoinResult.Blocked.NOT_ALLOWED)
                    log("WiFi: 系统未允许加入 \"$ssid\"（$windowLabel+${elapsedMs()}ms，用户拒绝或热点不在范围内）")
                }

                override fun onLost(network: Network) {
                    if (network != available || !binding.isCurrent(this)) return
                    val beforeBind = binding.requestFor(network) !== this
                    revoke(network)
                    if (beforeBind) logBindFailure(path, this, network, "CANDIDATE_LOST")
                }

                private fun revoke(
                    network: Network?,
                    reason: JoinResult<Nothing> = JoinResult.Unavailable,
                ) {
                    failure.compareAndSet(null, reason)
                    latch.countDown()
                    if (network != null && result.getAndSet(null) == network) {
                        binding.lost(this, network) { attemptId ->
                            log("WiFi: 应用专属网络 \"$ssid\" 已断开（$network），最近信号=$lastSignal")
                            onNetworkLost?.invoke(ssid, attemptId)
                        }
                    }
                    retireRequest(this)
                }
            }
        if (!binding.installIfVacant(newCallback)) {
            failure.compareAndSet(null, JoinResult.Unavailable)
            logBindFailure(path, newCallback, null, "REQUEST_REPLACED")
            return null
        }
        onRegistered(newCallback)
        val requestedAt = SystemClock.uptimeMillis()
        requestedAtMs.set(requestedAt)
        val failureObservation = observeLocalOnlyFailures(target.specifier)
        val joined: Network
        val attempt: CandidateBinding
        try {
            val accepted =
                try {
                    if (isCancelled()) return null
                    log("WiFi: 申请应用专属网络（$windowLabel 指定接入点=${target.bssid != null} 核验频段=${target.band != null}）")
                    connectivityManager.requestNetwork(request, newCallback)
                    if (!binding.isCurrent(newCallback)) {
                        if (failure.compareAndSet(null, JoinResult.Unavailable)) {
                            logBindFailure(path, newCallback, result.get(), "REQUEST_CHANGED")
                        }
                        runCatching { connectivityManager.unregisterNetworkCallback(newCallback) }
                        return null
                    }
                    true
                } catch (error: Exception) {
                    failure.compareAndSet(null, JoinResult.Unavailable)
                    log("WiFi: 发起应用专属网络请求失败（${error.message}）——可能需要位置权限或系统不支持")
                    false
                }
            if (!accepted) return null
            val deadline = requestedAt + timeoutMillis
            val holdDeadline = requestedAt + maxOf(timeoutMillis, holdLimitMillis)
            var holdLogged = false
            var graceLogged = false
            while (true) {
                if (!binding.isCurrent(newCallback)) {
                    if (failure.compareAndSet(null, JoinResult.Unavailable)) {
                        logBindFailure(path, newCallback, result.get(), "REQUEST_CHANGED")
                    }
                    return null
                }
                val now = SystemClock.uptimeMillis()
                val holding = holdLogged || userChoicePending?.invoke(requestedAt) == true
                val returned =
                    if (now >= deadline && !holding && firstWindow) {
                        choiceReturnedAt(requestedAt)?.takeIf { it in requestedAt..deadline }
                    } else {
                        null
                    }
                val graceDeadline = returned?.let { minOf(holdDeadline, it + CHOICE_RETURN_GRACE_MS) } ?: deadline
                if (!shouldKeepWaiting(now, maxOf(deadline, graceDeadline), holdDeadline, holding)) {
                    if (result.get() == null) {
                        if (incomplete.get()) {
                            failure.compareAndSet(null, JoinResult.Blocked.IDENTITY_UNAVAILABLE)
                        } else if (holding) {
                            failure.compareAndSet(null, JoinResult.Blocked.NOT_ALLOWED)
                        }
                    }
                    break
                }
                if (holding && now >= deadline && !holdLogged) {
                    holdLogged = true
                    log("WiFi: Activity 生命周期提示系统选择框可能正在等待用户——继续等待，不撤回重发（未确认弹窗实际可见）")
                }
                if (!graceLogged && now >= deadline && now < graceDeadline) {
                    graceLogged = true
                    log("WiFi: 首窗即将结束时界面返回前台，短等本次申请的网络回调")
                }
                if (isCancelled()) return null
                try {
                    val until = if (holding) holdDeadline else maxOf(deadline, graceDeadline)
                    if (awaitLatch(latch, minOf(200L, until - now))) break
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    failure.compareAndSet(null, JoinResult.Unavailable)
                    return null
                }
                if (isCancelled()) return null
            }
            val network = result.get() ?: return null
            if (isCancelled() || failure.get() != null) return null
            val current = wifiCapabilities(network)
            if (current == null) {
                logBindFailure(path, newCallback, network, "CANDIDATE_UNAVAILABLE")
                failure.compareAndSet(null, JoinResult.Unavailable)
                return null
            }
            if (isSystemWifi(network, current) || target.checkIdentity(ssid, current) == IdentityCheck.CONFLICT) {
                logBindFailure(path, newCallback, network, "IDENTITY_CONFLICT")
                failure.compareAndSet(null, JoinResult.Blocked.IDENTITY_CONFLICT)
                return null
            }
            if (isCancelled() || failure.get() != null) return null

            fun checkTarget(
                live: NetworkCapabilities,
                retry: Boolean,
            ): BindingBlock? {
                if (failure.get() != null || result.get() != network) return BindingBlock.REQUEST_CHANGED
                invalidPrivateHandle(network, live)?.let { return it }
                if (!WifiConnectionPermissions.canReadWifiSsid(context)) return BindingBlock.ACCESS_REVOKED
                return when (target.checkIdentity(ssid, live)) {
                    IdentityCheck.MATCH -> null
                    IdentityCheck.INCOMPLETE -> {
                        when {
                            !retry -> null
                            !target.hasSecurityAndBand(live) -> BindingBlock.IDENTITY_CHANGED
                            matchGeneration.get() != refusalGeneration.get() -> BindingBlock.IDENTITY_REDACTED
                            else -> null
                        }
                    }
                    IdentityCheck.CONFLICT -> BindingBlock.IDENTITY_CHANGED
                }
            }
            attempt = CandidateBinding(path, newCallback, network, isCancelled, if (localOnly) ::checkTarget else null)
            if (!attempt.bind()) {
                failure.compareAndSet(null, JoinResult.Unavailable)
                return null
            }
            if (isCancelled() ||
                failure.get() != null ||
                !binding.isCurrent(newCallback) ||
                currentNetwork != network ||
                !attempt.valid()
            ) {
                logBindFailure(path, newCallback, network, "BIND_INVALIDATED")
                binding.lost(newCallback, network)
                failure.compareAndSet(null, JoinResult.Unavailable)
                return null
            }
            val newHandle = previousNetworks?.let { network !in it }?.toString() ?: "unknown"
            log("WiFi: 已加入应用专属网络（热点核验通过 bindProcessToNetwork=true 新句柄=$newHandle $windowLabel+${elapsedMs()}ms）")
            joined = network
        } finally {
            failureObservation?.close()
            if (failure.get() == JoinResult.Blocked.IDENTITY_UNAVAILABLE) {
                log("WiFi: 无法读取完整热点身份，未绑定应用专属网络，请检查精确位置权限与位置服务")
            }
        }
        val published =
            if (localOnly) {
                attempt.publish { true }
            } else {
                !isCancelled() && currentNetwork == joined && binding.requestFor(joined) === newCallback && failure.get() == null
            }
        if (!published) {
            binding.lost(newCallback, joined)
            failure.compareAndSet(null, JoinResult.Unavailable)
            return null
        }
        return joined
    }

    private enum class IdentityCheck { MATCH, INCOMPLETE, CONFLICT }

    private data class BuiltSpecifier(
        val specifier: WifiNetworkSpecifier,
        val bssid: MacAddress?,
        val band: Int?,
        val securityType: Int,
    ) {
        fun hasSecurityAndBand(capabilities: NetworkCapabilities): Boolean {
            val info = capabilities.transportInfo as? WifiInfo ?: return false
            return checkRadioIdentity(band, securityType, info.frequency, info.currentSecurityType) == IdentityCheck.MATCH
        }

        fun checkIdentity(
            ssid: String,
            capabilities: NetworkCapabilities,
        ): IdentityCheck = checkWifiIdentity(ssid, bssid, band, securityType, capabilities)
    }

    /** 构造 specifier；WEP 或参数不合法返回 null（走旧路径）。 */
    private fun buildSpecifier(
        ssid: String,
        passphrase: String,
        securityType: Int,
        channel: Int,
    ): BuiltSpecifier? {
        return try {
            val builder =
                WifiNetworkSpecifier
                    .Builder()
                    .setSsid(ssid)
                    // CarPlay 配件热点通常不广播 SSID；广播热点也会响应 directed probe。
                    .setIsHiddenSsid(true)
            val effectiveSecurity = WifiConnectCommand.effectiveSavedSecurityType(ssid, passphrase, securityType, forceWpa3LongName())
            when (effectiveSecurity) {
                // 开放热点：无密码
                0 -> Unit
                // WEP：WifiNetworkSpecifier 无对应 API（现代车机不再使用）
                1 -> return null
                // WPA/WPA2 与 WPA3 过渡模式：过渡模式 AP 同时接受 WPA2-PSK
                2, 3 -> {
                    if (passphrase.isEmpty()) return null
                    builder.setWpa2Passphrase(passphrase)
                }
                // WPA3 仅
                4 -> {
                    if (passphrase.isEmpty()) return null
                    builder.setWpa3Passphrase(passphrase)
                }
                // 未知类型：按有密码的 WPA2 尝试（比直接放弃更可能成功）
                else -> {
                    if (passphrase.isEmpty()) return null
                    builder.setWpa2Passphrase(passphrase)
                }
            }
            val bssid = selectAccessPoint(ssid, effectiveSecurity, channel)
            if (bssid != null) builder.setBssid(bssid)
            BuiltSpecifier(builder.build(), bssid, WifiIdentity.bandForChannel(channel), effectiveSecurity.takeIf { it in 0..4 } ?: 2)
        } catch (error: Exception) {
            log("WiFi: 构造应用专属网络参数失败（${error.message}）")
            null
        }
    }

    private fun selectAccessPoint(
        ssid: String,
        securityType: Int,
        channel: Int,
    ): MacAddress? {
        val frequency = WifiIdentity.frequencyForChannel(channel) ?: return null
        val security = WifiIdentity.scanSecurityFor(securityType) ?: return null
        val bssid = wifiManager?.let { scanBssid(it, ssid, frequency, security) }
        if (bssid != null) {
            log("WiFi: 按车机信道 $channel（$frequency MHz）选择唯一匹配的接入点")
        } else {
            log("WiFi: 车机信道 $channel（$frequency MHz）无唯一接入点，按 SSID 申请并在绑定前核验频段")
        }
        return bssid
    }

    private fun scanBssid(
        wifi: WifiManager,
        ssid: String,
        frequency: Int,
        security: Int,
    ): MacAddress? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        // 复用最近的扫描；新发起扫描可能错过车机的交接窗口。
        val nowMicros = SystemClock.elapsedRealtimeNanos() / 1_000
        return runCatching {
            wifi.scanResults
                .asSequence()
                .filter {
                    nowMicros - it.timestamp in 0..MAX_SCAN_AGE_MICROS &&
                        it.frequency == frequency &&
                        it.wifiSsid?.toString()?.removeSurrounding("\"") == ssid &&
                        security in it.securityTypes
                }.mapNotNull { it.BSSID }
                .distinct()
                .take(2)
                .toList()
                .singleOrNull()
                ?.let(MacAddress::fromString)
        }.getOrNull()
    }

    /**
     * 绑定「当前已连接的 WiFi」——静默命令行连网成功后用它捕获 `Network` 句柄。
     *
     * 请求**不带 specifier**（只声明 TRANSPORT_WIFI、移除 INTERNET），所以系统不会弹
     * 任何确认框，也会把刚连上的车机 WiFi 立刻回调过来。热点无互联网时系统可能不把它
     * 设为默认网络，必须显式 bindProcessToNetwork，我们的 socket / mDNS 才会走 WiFi。
     * 带看门狗：WiFi 未连接时 requestNetwork 会无限静默挂起——5 秒无果给出明确指引
     * （请求保持挂起，用户加入热点后仍会自动完成绑定并回调）。
     */
    override fun bindCurrentWifi(
        /** 绑定目标热点的 SSID——断开通知（[onNetworkLost]）需要它；未知则传 null（不断开通知）。 */
        ssidHint: String?,
        /** 指定时必须核对 live SSID，避免把另一张 Wi-Fi 当成同一局域网目标。 */
        expectedSsid: String?,
        isCancelled: () -> Boolean,
        onResult: (Network?) -> Unit,
    ): AutoCloseable {
        if (isCancelled()) return AutoCloseable {}
        releaseForRebind()
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
        // 网络回调线程与 Bg 看门狗线程并发读写——原子标志保证可见性与单次投递
        val reported =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val newCallback =
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) {
                    tryBind(network)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    tryBind(network, capabilities)
                }

                override fun onUnavailable() {
                    if (!binding.isCurrent(this)) return
                    log("WiFi: 没有可用的WiFi连接——请先在系统设置里加入接收端热点")
                    if (reported.compareAndSet(false, true)) onResult(null)
                }

                override fun onLost(network: Network) {
                    binding.lost(this, network) { attemptId ->
                        // 熄火/离开范围：解绑进程网络，否则所有 socket 继续指向死网络；
                        // 并通知会话层（英雄卡不能停在「已连接」）。
                        // 与 specifier 路径同语义：兜底入网（bindCurrentWifi）是奥迪 3315
                        // 的主路径，不转发 onLost 会停在假「已连接」拖到心跳超时才死
                        // （2026-10-23 审阅定谳）。
                        log("WiFi: 绑定的 WiFi 网络已断开（$network）")
                        ssidHint?.let { onNetworkLost?.invoke(it, attemptId) }
                    }
                }

                private fun tryBind(
                    network: Network,
                    capabilities: NetworkCapabilities? =
                        connectivityManager.getNetworkCapabilities(network),
                ) {
                    if (reported.get() || !binding.isCurrent(this) || isCancelled()) return
                    if (expectedSsid != null) {
                        val actual =
                            WifiIdentity.normalizeSsid(
                                (capabilities?.transportInfo as? WifiInfo)?.ssid,
                            )
                        if (!WifiIdentity.matches(expectedSsid, actual)) return
                    }
                    if (isCancelled()) return
                    val bound = CandidateBinding("current", this, network).bind()
                    if (isCancelled()) {
                        retireRequest(this)
                        return
                    }
                    if (bound && binding.isCurrent(this) && reported.compareAndSet(false, true)) {
                        log("WiFi: 已绑定现有WiFi网络 bindProcessToNetwork=true")
                        onResult(network)
                    }
                }
            }
        val owner = AutoCloseable { retireRequest(newCallback) }
        if (isCancelled()) return owner
        if (!binding.installIfVacant(newCallback)) {
            logBindFailure("current", newCallback, null, "REQUEST_REPLACED")
            if (reported.compareAndSet(false, true)) onResult(null)
            return owner
        }
        try {
            connectivityManager.requestNetwork(request, newCallback)
        } catch (error: Exception) {
            owner.close()
            log("WiFi: 绑定现有 Wi-Fi 请求失败（${error.javaClass.simpleName}）")
            if (reported.compareAndSet(false, true)) onResult(null)
            return owner
        }
        if (!binding.isCurrent(newCallback)) {
            runCatching { connectivityManager.unregisterNetworkCallback(newCallback) }
            return owner
        }
        if (isCancelled()) {
            owner.close()
            return owner
        }
        // 提示性看门狗（**不决定成败**）：requestNetwork 在「手机尚未连上 WiFi」时
        // 会一直挂起，等系统关联+DCHP 完成才回调 onAvailable——实测用户手动加入
        // 热点时可达 10s+。这里只在 5s 时给用户一句指引，超时判定由调用方的
        // WIFI_BIND_WAIT_S 负责；不要在这里取消请求（回调晚到仍会正确绑定）。
        Bg.run("wifi-bind-watchdog") {
            try {
                Thread.sleep(5_000)
            } catch (_: InterruptedException) {
                return@run
            }
            if (!reported.get() && binding.isCurrent(newCallback)) {
                log("WiFi: 5 秒尚未绑定（手机可能还没连上热点）——请到 设置>WLAN 加入接收端热点，加入后本轮绑定会自动完成")
            }
        }
        return owner
    }

    /**
     * 直接绑定已由调用方核验过的 [network]，不再发通配 requestNetwork。
     * 两张 Wi-Fi 并存或核验后切网时，避免回调把进程绑到另一张网络。
     */
    override fun bindVerifiedNetwork(
        network: Network,
        ssidHint: String?,
    ): Boolean = bindVerifiedNetwork(network, ssidHint, keepAlive = false)

    /**
     * [bindVerifiedNetwork] 的可选主动保活版本：`keepAlive = true` 时额外注册一个
     * `requestNetwork(TRANSPORT_WIFI without INTERNET)`，防止未验证车机热点在手机流量仍是
     * 系统默认网络时被 ConnectivityService 约 30s 回收。保活回调不接触绑定句柄；
     * `release()` / 下一次绑定会先释放上一个保活请求。
     */
    fun bindVerifiedNetwork(
        network: Network,
        ssidHint: String?,
        keepAlive: Boolean,
        onSuggestionBinding: ((AutoCloseable) -> Unit)? = null,
    ): Boolean {
        val generation = binding.requestGeneration()
        val pending = registeringSuggestion.get()
        val confirmation = registeringConfirmation.get()?.also { registeringConfirmation.remove() }
        val suggestion = suggestionRequest.get()
        if (pending != null) {
            registeringSuggestion.remove()
            if (pending.network != network || suggestion?.observation?.get()?.pending !== pending) {
                logBindFailure("verified", null, network, "SUGGESTION_CHANGED")
                return false
            }
        }
        val capabilities = wifiCapabilities(network)
        if (capabilities == null) {
            logBindFailure("verified", null, network, "CANDIDATE_UNAVAILABLE")
            return false
        }
        if (pending != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)) {
            logBindFailure("verified", null, network, "IDENTITY_CONFLICT")
            return false
        }
        val request = wifiRequest(requireTrusted = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))

        val keepAliveToken = AtomicLong(VerifiedWifiKeepAlive.NO_TOKEN)
        val lostBeforeKeepAlive = AtomicBoolean(false)
        val callback =
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onLost(lost: Network) {
                    if (lost == network && pending?.listener?.get() === this) {
                        suggestion?.observation?.updateAndGet { seen ->
                            if (seen?.pending === pending) seen.withoutMatch(lost) else seen
                        }
                    }
                    binding.lost(this, lost) { attemptId ->
                        lostBeforeKeepAlive.set(true)
                        verifiedKeepAlive.release(keepAliveToken.get())
                        log("WiFi: 已绑定的网络已断开（$lost）")
                        ssidHint?.let { onNetworkLost?.invoke(it, attemptId) }
                    }
                }
            }
        if (pending != null) {
            if (!pending.listener.compareAndSet(null, callback)) return false
            pending.internet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            onSuggestionBinding?.invoke(pending)
        } else if (!keepAlive) {
            onSuggestionBinding?.invoke(
                AutoCloseable {
                    if (binding.retireIfUnclaimed(callback)) runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                },
            )
        }
        synchronized(binding) {
            if (generation != binding.requestGeneration() ||
                (pending != null && (currentSuggestionObservation()?.pending !== pending || pending.listener.get() !== callback))
            ) {
                logBindFailure("verified", callback, network, "REQUEST_CHANGED")
                return false
            }
            if (confirmation != null) {
                if (network != confirmation.network || !confirmation.current()) return false
                confirmation.expected.set(callback)
            }
            pending?.installed = true
            binding.replaceRequest(
                callback,
                verifiedNetwork = network,
                deferPublication =
                    pending != null || confirmation?.provisional == true,
            )
        }?.let {
            runCatching { connectivityManager.unregisterNetworkCallback(it) }
        }
        if (binding.isCurrent(callback)) verifiedKeepAlive.releaseAll()
        val attempt = CandidateBinding("verified", callback, network, pending?.isCancelled, pending?.let { it::checkTarget })
        if (!attempt.bind()) {
            if (pending == null && confirmation == null) binding.retireIfUnclaimed(callback)
            return false
        }
        pending?.candidateBinding = attempt
        if (!binding.isCurrent(callback)) {
            logBindFailure("verified", callback, network, "REQUEST_CHANGED")
            return false
        }
        val registered =
            runCatching {
                connectivityManager.registerNetworkCallback(request, callback)
                true
            }.getOrElse {
                logBindFailure("verified", callback, network, "LISTENER_EXCEPTION")
                false
            }

        fun stillBound(): Boolean =
            attempt.valid() && binding.isCurrent(callback) && !lostBeforeKeepAlive.get() && binding.current() == network

        fun failedRegistration(): Boolean {
            logBindFailure("verified", callback, network, if (lostBeforeKeepAlive.get()) "CANDIDATE_LOST" else "BIND_INVALIDATED")
            verifiedKeepAlive.release(keepAliveToken.get())
            if (pending == null && confirmation == null) binding.retireIfUnclaimed(callback)
            if (registered) runCatching { connectivityManager.unregisterNetworkCallback(callback) }
            return false
        }
        if (!stillBound()) return failedRegistration()
        if (registered && keepAlive) {
            val token = verifiedKeepAlive.acquire(request)
            keepAliveToken.set(token)
            if (!stillBound()) return failedRegistration()
        }
        val keepAliveActive = keepAliveToken.get() != VerifiedWifiKeepAlive.NO_TOKEN
        log("WiFi: 已按已核验 Network 绑定（SSID 已知=${!ssidHint.isNullOrBlank()} keepAlive=$keepAliveActive）")
        return stillBound() || failedRegistration()
    }

    /**
     * 已绑定/重绑定分支（如临时路径 AlreadyBound）重新确认活跃保活请求。
     * 日志/返回值均按 `VerifiedWifiKeepAlive.acquire/ensure` 的实际结果，不宣称未注册成功。
     */
    fun ensureVerifiedKeepAlive(): Boolean {
        val network = binding.current() ?: return false
        val capabilities = wifiCapabilities(network) ?: return false
        val request = wifiRequest(requireTrusted = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
        val token = verifiedKeepAlive.ensure(request)
        val active = token != VerifiedWifiKeepAlive.NO_TOKEN
        log("WiFi: 已绑定网络保活确认 keepAlive=$active")
        return active
    }

    private fun releaseBinding() {
        verifiedKeepAlive.releaseAll()
        binding.replaceRequest(null)?.let {
            runCatching { connectivityManager.unregisterNetworkCallback(it) }
        }
    }

    /**
     * 发起新一轮 join 请求前释放旧回调、保活与建议请求，但保留当前 attempt 已占用的
     * Network/claim，直到新回调绑定成功或真正的丢失/不可用被观察到。
     */
    private fun releaseForRebind() {
        verifiedKeepAlive.releaseAll()
        releaseSuggestion()
        binding.replaceRequest(null, preserveClaim = true)?.let {
            runCatching { connectivityManager.unregisterNetworkCallback(it) }
        }
    }

    private fun releaseSuggestion() {
        suggestionRequest.getAndSet(null)?.let {
            runCatching { connectivityManager.unregisterNetworkCallback(it) }
        }
    }

    private fun releaseUnboundSuggestion(
        request: SuggestionRequest?,
        owner: SuggestionOwner?,
        network: Network?,
        pending: PendingSuggestion? = null,
    ) {
        if (request == null || suggestionRequest.get() !== request) return
        while (true) {
            val seen = request.observation.get() ?: return
            if (seen.owner !== owner || seen.reservations.isNotEmpty()) return
            if (pending != null && seen.pending != null && seen.pending !== pending) return
            val candidate = network ?: seen.network ?: seen.lost
            if (candidate != null && binding.requestFor(candidate) != null) return
            if (seen.delivered != null && binding.requestFor(seen.delivered) != null) return
            val finished =
                suggestionMutationGate.run {
                    if (suggestionRequest.get() !== request) return@run true
                    if (!request.observation.compareAndSet(seen, null)) return@run false
                    if (suggestionRequest.compareAndSet(request, null)) {
                        runCatching { connectivityManager.unregisterNetworkCallback(request) }
                    }
                    true
                }
            if (finished) return
        }
    }

    override fun releaseLocalSuggestion(owner: SuggestionOwner) {
        suggestionMutationGate.runIf({ suggestionRequest.get()?.owner === owner }, ::releaseSuggestion)
    }

    override fun captureSuggestionRelease(): AutoCloseable {
        val request = suggestionRequest.get()
        val owner = request?.owner
        return AutoCloseable { releaseUnboundSuggestion(request, owner, null) }
    }

    override fun release() {
        releaseGeneration.incrementAndGet()
        releaseBinding()
        releaseSuggestion()
    }

    internal enum class SuggestionSyncOutcome {
        REUSED,
        ADDED,
        FAILED,
    }

    internal data class SpecifierWindows(
        val firstWindowMs: Long,
        val secondWindowMs: Long,
        val settleDelayMs: Long,
    )

    companion object {
        private fun checkRadioIdentity(
            band: Int?,
            securityType: Int?,
            frequency: Int,
            security: Int,
        ): IdentityCheck {
            val knownSecurity = security != WifiInfo.SECURITY_TYPE_UNKNOWN
            if (band != null && frequency > 0 && !WifiIdentity.frequencyMatchesBand(frequency, band)) return IdentityCheck.CONFLICT
            if (securityType != null && knownSecurity && securityType !in securityTypesOf(security)) return IdentityCheck.CONFLICT
            if (band != null && frequency <= 0 || securityType != null && !knownSecurity) return IdentityCheck.INCOMPLETE
            return IdentityCheck.MATCH
        }

        private fun checkWifiIdentity(
            ssid: String,
            bssid: MacAddress?,
            band: Int?,
            securityType: Int?,
            capabilities: NetworkCapabilities,
        ): IdentityCheck {
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return IdentityCheck.CONFLICT
            val info = capabilities.transportInfo as? WifiInfo ?: return IdentityCheck.INCOMPLETE
            val name = WifiIdentity.normalizeSsid(info.ssid)
            val address = info.bssid?.takeUnless { it.isBlank() || it == "02:00:00:00:00:00" }
            if (name != null && WifiIdentity.normalizeSsid(ssid) != name) return IdentityCheck.CONFLICT
            if (bssid != null && address != null && !bssid.toString().equals(address, ignoreCase = true)) return IdentityCheck.CONFLICT
            val radio = checkRadioIdentity(band, securityType, info.frequency, info.currentSecurityType)
            if (radio != IdentityCheck.MATCH) return radio
            return if (name == null || bssid != null && address == null) IdentityCheck.INCOMPLETE else IdentityCheck.MATCH
        }

        private const val MAX_SCAN_AGE_MICROS = 30_000_000L
        private const val NEARBY_SCAN_AGE_MICROS = 120_000_000L
        internal const val SPECIFIER_FIRST_WINDOW_MS = 5_000L
        internal const val SPECIFIER_SECOND_WINDOW_MS = 20_000L
        internal const val SPECIFIER_RESEND_SETTLE_MS = 400L
        internal const val CHOICE_RETURN_GRACE_MS = 1_000L

        /** 可取消的撤回间隔等待；用于让系统 WifiNetworkFactory 完成旧请求清理后再重发。 */
        internal fun awaitResendSettle(
            settleDelayMs: Long,
            nowMs: () -> Long,
            isCancelled: () -> Boolean,
            awaitLatch: (CountDownLatch, Long) -> Boolean,
        ): Boolean {
            if (settleDelayMs <= 0L) return !isCancelled()
            val deadline = nowMs() + settleDelayMs
            val settleLatch = CountDownLatch(1)
            while (!isCancelled()) {
                val remaining = deadline - nowMs()
                if (remaining <= 0L) return true
                try {
                    awaitLatch(settleLatch, minOf(remaining, 200L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return false
        }

        /** 执行首窗 → 撤回 → 快速兜底 → settle → 重发窗 → 深度兜底的状态编排（可单测驱动）。 */
        internal fun <T : Any> runSpecifierJoin(
            ssid: String,
            timeoutMillis: Long,
            automaticRetries: Boolean = true,
            nowMs: () -> Long,
            isCancelled: () -> Boolean,
            requestWindow: (
                windowLabel: String,
                windowMs: Long,
                holdLimitMs: Long,
                failure: AtomicReference<JoinResult<Nothing>?>,
            ) -> T?,
            release: () -> Unit,
            quickFallback: (() -> T?)?,
            awaitSettle: (Long) -> Boolean,
            deepFallback: (() -> T?)?,
            log: (String) -> Unit,
        ): JoinResult<T> {
            val joinStartedAt = nowMs()
            val windows = computeSpecifierWindows(timeoutMillis, automaticRetries)
            var failure = AtomicReference<JoinResult<Nothing>?>()
            var network = requestWindow("首窗", windows.firstWindowMs, timeoutMillis, failure)
            // 系统明确拒绝（onUnavailable：用户拒了授权框/热点不在范围）后重发无意义，
            // 只会再拒一次——与挂起（零回调）必须区分开。
            if (network == null && !isCancelled() && failure.get() == null && windows.secondWindowMs > 0) {
                release()
                if (!isCancelled()) {
                    quickFallback?.invoke()?.let { fallback ->
                        log("WiFi: 快速兜底入网成功（$fallback）——跳过 specifier 重发")
                        return JoinResult.Joined(fallback)
                    }
                }
                if (!isCancelled()) {
                    if (windows.settleDelayMs > 0L) {
                        log(
                            "WiFi: 首窗 ${windows.firstWindowMs / 1000}s 零回调——specifier 可能挂起，" +
                                "${windows.settleDelayMs}ms 后重发网络请求",
                        )
                    } else {
                        log("WiFi: 首窗 ${windows.firstWindowMs / 1000}s 零回调——specifier 可能挂起，重发网络请求")
                    }
                    if (awaitSettle(windows.settleDelayMs)) {
                        val remainingTotalMs = timeoutMillis - (nowMs() - joinStartedAt)
                        if (remainingTotalMs > 0 && !isCancelled()) {
                            failure = AtomicReference()
                            network = requestWindow("重发窗", minOf(windows.secondWindowMs, remainingTotalMs), remainingTotalMs, failure)
                        }
                    }
                }
                if (network == null && !isCancelled() && failure.get() == null) {
                    release()
                    if (!isCancelled()) {
                        deepFallback?.invoke()?.let { fallback ->
                            log("WiFi: 深度兜底入网成功（$fallback）")
                            return JoinResult.Joined(fallback)
                        }
                    }
                }
            }
            if (network == null || failure.get() != null) {
                if (automaticRetries) {
                    log(
                        "WiFi: 等待加入 \"$ssid\" 失败（首窗 ${windows.firstWindowMs / 1000}s + " +
                            "重发窗 ${windows.secondWindowMs / 1000}s + 两级兜底）",
                    )
                } else {
                    log("WiFi: 等待加入 \"$ssid\" 失败（单次请求，最多 ${windows.firstWindowMs / 1000}s）")
                }
                release()
                return failure.get() ?: JoinResult.Unavailable
            }
            return JoinResult.Joined(network)
        }

        /** 计算 specifier 首窗、撤回间隔与重发窗预算。 */
        internal fun computeSpecifierWindows(
            timeoutMillis: Long,
            automaticRetries: Boolean = true,
        ): SpecifierWindows {
            if (!automaticRetries) return SpecifierWindows(timeoutMillis.coerceAtLeast(0L), 0L, 0L)
            val first = minOf(timeoutMillis, SPECIFIER_FIRST_WINDOW_MS).coerceAtLeast(0L)
            val remainingAfterFirst = (timeoutMillis - first).coerceAtLeast(0L)
            val settle = if (remainingAfterFirst > SPECIFIER_RESEND_SETTLE_MS) SPECIFIER_RESEND_SETTLE_MS else 0L
            val second = minOf((remainingAfterFirst - settle).coerceAtLeast(0L), SPECIFIER_SECOND_WINDOW_MS)
            return SpecifierWindows(first, second, settle)
        }

        /**
         * Android `WifiInfo` 安全类型 → iAP2 0x5703 安全类型候选。
         *
         * PSK 可能同时代表 WPA2 与 WPA3 过渡（过渡 AP 的 ReportedSecurityType），无法区分时
         * 返回两个候选，避免把 WPA3 过渡误判成另一张网络。未知类型返回空集合。
         */
        internal fun securityTypesOf(systemSecurityType: Int): Set<Int> =
            when (systemSecurityType) {
                WifiInfo.SECURITY_TYPE_OPEN -> setOf(0)
                WifiInfo.SECURITY_TYPE_WEP -> setOf(1)
                WifiInfo.SECURITY_TYPE_PSK -> setOf(2, 3)
                // 过渡 AP（target 3）可能以 SAE 关联；SAE-only（target 4）仍只接受 SAE。
                WifiInfo.SECURITY_TYPE_SAE -> setOf(3, 4)
                else -> emptySet()
            }

        /** Wi-Fi 频率（MHz）→ 信道；未知/非标准返回 null。 */
        internal fun channelForFrequency(mhz: Int): Int? =
            when {
                mhz == 2484 -> 14
                mhz in 2412..2472 -> (mhz - 2407) / 5
                mhz == 5935 -> 2
                mhz in 5170..5895 -> (mhz - 5000) / 5
                mhz in 5955..7115 -> (mhz - 5950) / 5
                else -> null
            }

        /**
         * 与目标配置完全一致的已提交建议直接复用，避免无谓 remove/re-add 导致已连上的非信任建议网络断开；
         * 仅在不存在或配置变更（密码/BSSID/安全类型/untrusted 变化）时才先移除旧建议再重新提交。
         */
        internal fun <S : Any> syncNetworkSuggestion(
            desired: S,
            existingForSsid: () -> List<S>,
            removeExisting: (List<S>) -> Unit,
            addDesired: (S) -> Boolean,
            matchesDesired: (existing: S, desired: S) -> Boolean = { existing, target -> existing == target },
        ): SuggestionSyncOutcome {
            val existing = runCatching { existingForSsid() }.getOrNull()
            if (existing != null && existing.size == 1 && matchesDesired(existing.first(), desired)) {
                return SuggestionSyncOutcome.REUSED
            }
            if (!existing.isNullOrEmpty()) {
                runCatching { removeExisting(existing) }
            }
            return if (runCatching { addDesired(desired) }.getOrDefault(false)) {
                SuggestionSyncOutcome.ADDED
            } else {
                SuggestionSyncOutcome.FAILED
            }
        }

        /** 只挑出与目标 SSID 匹配的本应用建议交给移除器；仅移除回调返回 true 时返回实际删除条数。 */
        internal fun <S> removeMatchingSuggestionEntries(
            ssid: String,
            existing: List<S>,
            suggestionSsid: (S) -> String?,
            remove: (List<S>) -> Boolean,
        ): Int {
            if (ssid.isBlank()) return 0
            val matches = existing.filter { WifiIdentity.matches(ssid, suggestionSsid(it)) }
            if (matches.isEmpty()) return 0
            return if (runCatching { remove(matches) }.getOrDefault(false)) matches.size else 0
        }

        /** 手机流量优先会话末建议清理的结果（纯逻辑，单测覆盖）。 */
        internal data class SubmittedSuggestionCleanup(
            /** 已成功移除的条数。 */
            val removed: Int,
            /** 系统侧已无该 SSID、可以删除本地标记的 SSID。 */
            val clearedSsids: Set<String>,
            /** 系统侧仍有该 SSID 但移除失败：保留标记待下次会话末重试。 */
            val failed: Boolean,
        )

        /**
         * 逐个移除本应用提交过的车机热点建议，只匹配这些 SSID。
         *
         * 移除成功 → 计入 [SubmittedSuggestionCleanup.removed] 并允许删除本地标记；
         * 系统侧已无该 SSID（用户忘记/ROM 清理）→ 只删除本地标记；
         * 系统侧仍在但移除失败 → 保留标记并标记 [SubmittedSuggestionCleanup.failed]。
         * 不按 SSID 猜测其它应用的配置，也不会触碰用户保存的网络。
         */
        internal fun <S> cleanupSubmittedSuggestions(
            submittedSsids: Collection<String>,
            existing: List<S>,
            suggestionSsid: (S) -> String?,
            remove: (List<S>) -> Boolean,
        ): SubmittedSuggestionCleanup {
            var removed = 0
            var failed = false
            val clearedSsids = LinkedHashSet<String>()
            for (ssid in submittedSsids) {
                if (existing.isEmpty()) break
                val count =
                    removeMatchingSuggestionEntries(
                        ssid = ssid,
                        existing = existing,
                        suggestionSsid = suggestionSsid,
                        remove = remove,
                    )
                if (count > 0) {
                    removed += count
                    clearedSsids += ssid
                } else if (existing.any { WifiIdentity.matches(ssid, suggestionSsid(it)) }) {
                    failed = true
                } else {
                    clearedSsids += ssid
                }
            }
            return SubmittedSuggestionCleanup(removed, clearedSsids, failed)
        }

        /** 仅当本地建议请求目标为同一 SSID 时从槽位摘除并释放；其它 SSID 保持不动。 */
        internal fun <R> releaseSuggestionRequestIfMatches(
            ssid: String,
            slot: AtomicReference<R?>,
            requestSsid: (R) -> String?,
            release: (R) -> Unit,
        ): Boolean {
            if (ssid.isBlank()) return false
            val current = slot.get() ?: return false
            if (!WifiIdentity.matches(ssid, requestSsid(current))) return false
            if (!slot.compareAndSet(current, null)) return false
            release(current)
            return true
        }

        /**
         * 本地模式（`localOnly == true`）必须先注册非信任 `NetworkRequest` 再提交 `addNetworkSuggestions`，
         * 否则 Android `WifiNetworkSelector` 会跳过建议；若同 SSID 的本地请求已在位则直接复用，
         * 避免拆掉已核验的 `Network` 句柄；若建议提交失败或抛异常，回滚并注销已注册请求。
         */
        internal fun <C : Any> submitSuggestionWithRequest(
            localOnly: Boolean,
            createCallback: () -> C,
            slot: AtomicReference<C?>,
            releaseExisting: () -> Unit,
            registerRequest: (C) -> Unit,
            unregisterRequest: (C) -> Unit,
            addSuggestion: () -> Boolean,
            onRequestFailed: (Exception) -> Unit,
            canReuseExisting: (C) -> Boolean = { false },
        ): Boolean {
            val existingCallback = slot.get()
            val reused = localOnly && existingCallback != null && canReuseExisting(existingCallback)
            val callback =
                if (reused) {
                    existingCallback
                } else {
                    releaseExisting()
                    if (localOnly) createCallback() else null
                }
            if (callback != null && !reused) {
                slot.set(callback)
                try {
                    registerRequest(callback)
                } catch (e: Exception) {
                    if (slot.compareAndSet(callback, null)) {
                        runCatching { unregisterRequest(callback) }
                    }
                    onRequestFailed(e)
                    return false
                }
                if (slot.get() !== callback) {
                    runCatching { unregisterRequest(callback) }
                    return false
                }
            }
            val ok = runCatching { addSuggestion() }.getOrDefault(false)
            if (!ok) {
                if (callback != null && slot.compareAndSet(callback, null)) {
                    runCatching { unregisterRequest(callback) }
                }
                return false
            }
            if (callback != null && slot.get() !== callback) {
                return false
            }
            return true
        }

        /** 仍在的绑定 Wi-Fi 优先；否则使用 active Wi-Fi，绝不从多个 Wi-Fi 回调里任取第一个。 */
        internal fun <T> chooseWifiNetworkTarget(
            bound: T?,
            active: T?,
            isWifi: (T) -> Boolean,
        ): T? = bound?.takeIf(isWifi) ?: active?.takeIf(isWifi)

        /** 收集除本进程绑定 [bound] 之外的系统 Wi-Fi 网络（优先 [active]，按出现顺序去重）。 */
        internal fun <T> systemWifiNetworks(
            bound: T?,
            active: T?,
            all: List<T>,
            isWifi: (T) -> Boolean,
        ): List<T> {
            val result = ArrayList<T>()

            fun addIfSystemWifi(network: T?) {
                if (network != null && network != bound && network !in result && isWifi(network)) {
                    result += network
                }
            }
            addIfSystemWifi(active)
            all.forEach(::addIfSystemWifi)
            return result
        }

        /** 根据已观察到的系统 Wi-Fi 数量、定位权限及可读 SSID 归类系统 Wi-Fi 状态。 */
        internal fun classifySystemWifiState(
            targetSsid: String,
            systemWifiCount: Int,
            hasLocationPermission: Boolean,
            observedSsids: Collection<String?>,
        ): SystemWifiState {
            if (systemWifiCount <= 0) return SystemWifiState.NONE
            if (!hasLocationPermission) return SystemWifiState.UNKNOWN
            val normalized = observedSsids.mapNotNull { WifiIdentity.normalizeSsid(it) }
            if (normalized.any { WifiIdentity.matches(targetSsid, it) }) return SystemWifiState.TARGET
            return if (normalized.size >= systemWifiCount) SystemWifiState.OTHER else SystemWifiState.UNKNOWN
        }

        /** 窗口内继续等；窗口已过但选择框仍在等用户时，等到 [holdDeadline]。 */
        internal fun shouldKeepWaiting(
            now: Long,
            deadline: Long,
            holdDeadline: Long,
            userChoicePending: Boolean,
        ): Boolean = now < deadline || (userChoicePending && now < holdDeadline)
    }
}

/** Stable SSID comparisons for live Same-LAN and hotspot networks. */
internal object WifiIdentity {
    /** iAP2 热点配置的 2.4 GHz / 5 GHz 信道号。0 表示车机未提供信道。 */
    fun frequencyForChannel(channel: Int): Int? =
        when (channel) {
            in 1..13 -> 2407 + 5 * channel
            14 -> 2484
            in 32..177 -> 5000 + 5 * channel
            else -> null
        }

    fun bandForChannel(channel: Int): Int? =
        when (channel) {
            in 1..14 -> ScanResult.WIFI_BAND_24_GHZ
            in 32..177 -> ScanResult.WIFI_BAND_5_GHZ
            else -> null
        }

    fun frequencyMatchesBand(
        frequency: Int,
        band: Int,
    ): Boolean =
        when (band) {
            ScanResult.WIFI_BAND_24_GHZ -> frequency in 2400..2500
            ScanResult.WIFI_BAND_5_GHZ -> frequency in 4900..5900
            else -> false
        }

    /**
     * iAP2 `securityType` → `WifiInfo.SECURITY_TYPE_*`，用于按安全类型筛选扫描结果。
     *
     * 之前两处各写一遍的映射把开放热点(0)/WEP(1) 都当成 PSK，导致这两类热点永远匹配不到
     * BSSID；收敛到本函数后 specifier 与网络建议两条路径行为一致。
     */
    fun scanSecurityFor(securityType: Int): Int? =
        when (securityType) {
            0 -> WifiInfo.SECURITY_TYPE_OPEN
            1 -> WifiInfo.SECURITY_TYPE_WEP
            2, 3 -> WifiInfo.SECURITY_TYPE_PSK
            4 -> WifiInfo.SECURITY_TYPE_SAE
            else -> null
        }

    fun normalizeSsid(raw: String?): String? {
        val value = raw?.removeSurrounding("\"")
        return value?.takeUnless {
            it.isEmpty() || it == "<unknown ssid>" || it == "0x" || it.matches(Regex("0x0+"))
        }
    }

    fun matches(
        expected: String?,
        actual: String?,
    ): Boolean {
        val expectedSsid = normalizeSsid(expected) ?: return false
        return expectedSsid == normalizeSsid(actual)
    }
}
