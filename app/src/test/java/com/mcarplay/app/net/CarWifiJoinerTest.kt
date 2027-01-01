package com.mcarplay.app.net

import com.mcarplay.app.ActiveReceiverObservations
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.WifiNetworkToken
import com.mcarplay.app.architecture.KotlinSource
import com.mcarplay.app.architecture.SourceTree
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.Iap2SenderSession.WifiConfiguration
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.iap2.WifiCredentialCache
import com.mcarplay.app.iap2.WifiCredentialLookup
import com.mcarplay.app.iap2.WifiCredentialSource
import com.mcarplay.app.iap2.WifiHandoffAction
import com.mcarplay.app.iap2.WifiNetworkIdentityDigest
import com.mcarplay.app.iap2.rememberEndpoint
import com.mcarplay.app.iap2.wifiNetworkIdentity
import com.mcarplay.app.settings.InternetNetwork
import com.mcarplay.app.settings.InternetNetworkPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [CarWifiJoiner] 的确定性 JVM 测试矩阵（Phase 2c-2 设计方案 §6–§7：J02–J16 与 S01/S02 接线契约）。
 *
 * 全程使用可控单调 [FakeClock]（非零起步）、[FakeCarWifiLink]、[FakeShell]、[FakeUi] 与显式后台任务队列，
 * 绝不调用真实 `Thread.sleep` 或依赖 Android `Network` stub。
 */

/**
 * Deterministic, opaque test-only Wi-Fi fixture. It is deliberately generated from a short
 * label so secret scanners do not mistake synthetic test values for real credentials.
 */
internal fun defaultEffectivePreference(
    preference: CarWifiInternetPreference,
    shizukuReady: Boolean,
): CarWifiInternetPreference =
    when (preference) {
        CarWifiInternetPreference.AUTO ->
            if (shizukuReady) CarWifiInternetPreference.PHONE else CarWifiInternetPreference.CAR

        CarWifiInternetPreference.PHONE,
        CarWifiInternetPreference.CAR,
        -> preference
    }

internal fun syntheticWifiFixture(label: String): String {
    val bytes = ByteArray(24)
    var state = label.hashCode()
    for (i in bytes.indices) {
        state = state * 1_103_515_245 + 12_345
        bytes[i] = (state ushr 16).toByte()
    }
    return bytes.joinToString("") { "%02x".format(it) }
}

class CarWifiJoinerTest {
    @After
    fun resetCredentialIdentityExperiment() {
        CompatibilityPrefs.credentialIdentityRuntime = false
    }

    private data class WifiId(
        val id: String,
    ) {
        override fun toString(): String = id
    }

    private sealed interface Trace {
        data class TaskSubmitted(
            val name: String,
        ) : Trace

        data class Phase(
            val value: String?,
        ) : Trace

        data class HintRegistered(
            val id: Int,
        ) : Trace

        data class HintEvaluated(
            val value: String,
        ) : Trace

        data class Ask(
            val prompt: CarWifiDialogPrompt,
            val shownToken: WifiNetworkToken<WifiId>?,
            val answer: Boolean?,
            val cancelledAtEntry: Boolean = false,
        ) : Trace

        data class ShellExec(
            val command: String,
            val timeoutMs: Long,
            val exitCode: Int,
        ) : Trace

        data class Sleep(
            val millis: Long,
            val clockAfter: Long,
        ) : Trace

        data class JoinCarPlayNetwork(
            val ssid: String,
            val channel: Int,
            val timeoutMillis: Long,
            val hasQuickFallback: Boolean,
            val hasDeepFallback: Boolean,
            val requireReceiverBand: Boolean,
        ) : Trace

        data class BindVerifiedNetwork(
            val network: WifiId,
            val ssidHint: String?,
        ) : Trace

        data class BindCurrentWifi(
            val ssidHint: String?,
            val expectedSsid: String?,
        ) : Trace

        data class BindVerifiedAndRegister(
            val ssid: String,
            val network: WifiId?,
            val requiredCurrent: WifiId?,
            val lockHeld: Boolean,
            val keepAlive: Boolean = false,
        ) : Trace

        data class TemporaryJoin(
            val ssid: String,
            val securityType: Int,
            val channel: Int,
        ) : Trace

        data class ClearCarPlaySuggestions(
            val ssid: String,
        ) : Trace

        data class Reannounce(
            val ssid: String,
            val force: Boolean,
            val network: WifiId?,
        ) : Trace

        data object OpenWlanSettings : Trace

        data class CopyPassphrase(
            val passphrase: String,
        ) : Trace

        data class Log(
            val message: String,
        ) : Trace

        data class LateEndpoint(
            val phase: String,
        ) : Trace
    }

    private class FakeClock(
        initialMillis: Long = 100_000L,
    ) {
        var now: Long = initialMillis

        fun read(): Long = now

        fun advance(millis: Long): Long {
            now += millis
            return now
        }
    }

    private class FakeCarWifiLink(
        private val trace: MutableList<Trace>,
    ) : CarWifiLink<WifiId>,
        CarWifiLiveIdentityProbe {
        override var currentNetwork: WifiId? = null
        var activeWifiNetwork: WifiId? = null
        var apiSsid: String? = null
        var existingWifi: Boolean = false
        var uniqueWifiNetwork: WifiId? = null
        var systemStateBySsid: MutableMap<String, CarWifiLink.SystemWifiState> = mutableMapOf()
        var onSystemWifiProbe: ((String) -> Unit)? = null
        var verifiedBySsid: MutableMap<String, WifiId?> = mutableMapOf()
        var trustedBySsid: MutableMap<String, WifiId?> = mutableMapOf()
        var bindVerifiedResult: Boolean = true
        var onBindCurrentWifi: ((String?, String?, (WifiId?) -> Unit) -> Unit)? = null
        var liveIdentity: LiveWifiIdentity? = null

        override fun currentWifiLinkIdentity(): LiveWifiIdentity? = liveIdentity

        var onJoinCarPlayNetwork:
            (
                (
                    ssid: String,
                    passphrase: String,
                    securityType: Int,
                    timeoutMillis: Long,
                    isCancelled: () -> Boolean,
                    quickFallback: (() -> WifiId?)?,
                    deepFallback: (() -> WifiId?)?,
                    userChoicePending: ((Long) -> Boolean)?,
                    awaitLatch: (CountDownLatch, Long) -> Boolean,
                ) -> CarWifiLink.JoinResult<WifiId>
            )? = null
        var nextJoinResult: CarWifiLink.JoinResult<WifiId> = CarWifiLink.JoinResult.Unavailable
        var suggestResult: Boolean = false
        var onSuggestCarPlayNetwork: ((String, String, Int, Int) -> Boolean)? = null
        val suggestedSsids = ArrayList<String>()
        val suggestedLocalOnly = ArrayList<Boolean>()
        var releaseCount: Int = 0
        val frequencies = mutableMapOf<WifiId, Int>()

        override fun matchesReceiverBand(
            network: WifiId,
            channel: Int,
            receiverIdentity: WifiJoinTarget?,
        ): Boolean {
            val band = WifiIdentity.bandForChannel(channel) ?: return true
            val frequency = frequencies[network] ?: return true
            return WifiIdentity.frequencyMatchesBand(frequency, band)
        }

        override fun currentWifiNetwork(): WifiId? = currentNetwork ?: activeWifiNetwork

        override fun currentWifiSsid(): String? = apiSsid

        override fun hasExistingWifi(): Boolean = existingWifi

        override fun singleWifiNetwork(): WifiId? = uniqueWifiNetwork

        override fun systemActiveWifiState(ssid: String): CarWifiLink.SystemWifiState {
            onSystemWifiProbe?.invoke(ssid)
            return systemStateBySsid[ssid] ?: CarWifiLink.SystemWifiState.NONE
        }

        override fun verifiedWifiNetwork(ssid: String): WifiId? = verifiedBySsid[ssid]

        override fun trustedWifiNetwork(ssid: String): WifiId? = trustedBySsid[ssid]

        override fun isTrustedWifiNetwork(network: WifiId): Boolean = trustedBySsid.values.any { it == network }

        override fun suggestCarPlayNetwork(
            ssid: String,
            passphrase: String,
            securityType: Int,
            channel: Int,
            localOnly: Boolean,
            owner: CarWifiLink.SuggestionOwner?,
        ): Boolean {
            suggestedSsids += ssid
            suggestedLocalOnly += localOnly
            return onSuggestCarPlayNetwork?.invoke(ssid, passphrase, securityType, channel) ?: suggestResult
        }

        override fun clearCarPlayNetworkSuggestions(ssid: String) {
            trace += Trace.ClearCarPlaySuggestions(ssid)
        }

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
            quickFallback: (() -> WifiId?)?,
            deepFallback: (() -> WifiId?)?,
            userChoicePending: ((Long) -> Boolean)?,
            awaitLatch: (CountDownLatch, Long) -> Boolean,
        ): CarWifiLink.JoinResult<WifiId> {
            trace +=
                Trace.JoinCarPlayNetwork(
                    ssid = ssid,
                    channel = channel,
                    timeoutMillis = timeoutMillis,
                    hasQuickFallback = quickFallback != null,
                    hasDeepFallback = deepFallback != null,
                    requireReceiverBand = requireReceiverBand,
                )
            val custom = onJoinCarPlayNetwork
            val result =
                if (custom != null) {
                    custom(
                        ssid,
                        passphrase,
                        securityType,
                        timeoutMillis,
                        isCancelled,
                        quickFallback,
                        deepFallback,
                        userChoicePending,
                        awaitLatch,
                    )
                } else {
                    nextJoinResult
                }
            if (result is CarWifiLink.JoinResult.Joined) {
                currentNetwork = result.network
            }
            return result
        }

        override fun bindCurrentWifi(
            ssidHint: String?,
            expectedSsid: String?,
            isCancelled: () -> Boolean,
            onResult: (WifiId?) -> Unit,
        ): AutoCloseable {
            trace += Trace.BindCurrentWifi(ssidHint, expectedSsid)
            onBindCurrentWifi?.invoke(ssidHint, expectedSsid, onResult)
            return AutoCloseable {}
        }

        override fun bindVerifiedNetwork(
            network: WifiId,
            ssidHint: String?,
        ): Boolean {
            trace += Trace.BindVerifiedNetwork(network, ssidHint)
            if (bindVerifiedResult) {
                currentNetwork = network
            }
            return bindVerifiedResult
        }

        var onWifiScan: () -> Unit = {}

        override fun triggerWifiScan(): Boolean {
            onWifiScan()
            return true
        }

        override fun captureSuggestionRelease(): AutoCloseable = AutoCloseable { releaseCount++ }

        override fun release() {
            releaseCount++
            currentNetwork = null
        }
    }

    private class FakeShell(
        private val trace: MutableList<Trace>,
    ) : CarWifiShellPort {
        var statusEnabled: Boolean = true
        var statusSsid: String? = null
        var statusExitCode: Int = 0
        var listNetworksOutput: String = "Network Id      SSID      Security type\n"
        var listNetworksExitCode: Int = 0
        var setWifiEnabledExitCode: Int = 0
        var setWifiEnabledOutput: String = ""
        var enableWifiOnCommand: Boolean = true
        var connectNetworkExitCode: Int = 0
        var connectNetworkOutput: String = ""
        var connectUpdatesStatusSsidTo: String? = null
        var forgetExitCodeByNetId: MutableMap<String, Int> = mutableMapOf()
        var onConnect: (() -> Unit)? = null
        var customHandler: ((String, Long) -> CarWifiShellResult?)? = null

        override fun exec(
            command: String,
            timeoutMs: Long,
        ): CarWifiShellResult {
            val result =
                customHandler?.invoke(command, timeoutMs) ?: when {
                    command == "cmd wifi status" -> {
                        val body =
                            if (!statusEnabled) {
                                "Wifi is disabled"
                            } else if (statusSsid != null) {
                                "Wifi is enabled\nWifi is connected to \"$statusSsid\""
                            } else {
                                "Wifi is enabled\nWifi is not connected"
                            }
                        CarWifiShellResult(statusExitCode, body)
                    }

                    command == "cmd wifi list-networks" ->
                        CarWifiShellResult(listNetworksExitCode, listNetworksOutput)

                    command == "cmd wifi set-wifi-enabled enabled" -> {
                        if (setWifiEnabledExitCode == 0 && enableWifiOnCommand) {
                            statusEnabled = true
                        }
                        CarWifiShellResult(setWifiEnabledExitCode, setWifiEnabledOutput)
                    }

                    command.startsWith("cmd wifi connect-network ") -> {
                        if (connectNetworkExitCode == 0 && connectUpdatesStatusSsidTo != null) {
                            statusSsid = connectUpdatesStatusSsidTo
                        }
                        CarWifiShellResult(connectNetworkExitCode, connectNetworkOutput)
                    }

                    command.startsWith("cmd wifi forget-network ") -> {
                        val target = command.removePrefix("cmd wifi forget-network ").trim()
                        val code = forgetExitCodeByNetId[target] ?: 0
                        CarWifiShellResult(code, "")
                    }

                    else -> error("未预期的 shell 命令: $command")
                }
            if (command.startsWith("cmd wifi connect-network")) onConnect?.invoke()
            trace += Trace.ShellExec(command, timeoutMs, result.exitCode)
            return result
        }
    }

    private class Harness(
        initialClockMillis: Long = 100_000L,
        private val maxSleeps: Int = 200,
    ) {
        val clock = FakeClock(initialClockMillis)
        val trace = ArrayList<Trace>()
        val logs = ArrayList<String>()
        val phases = ArrayList<String?>()
        val lazyHints = ArrayList<() -> String>()
        val evaluatedHints = ArrayList<String>()
        var evaluateHintsOnArrival: Boolean = true

        val state = CarWifiState()
        val lock = Any()
        var linkAvailable: Boolean = true
        val link = FakeCarWifiLink(trace)
        val shell = FakeShell(trace)

        var globalCancelled: Boolean = false
        var shellReady: Boolean = true
        var preference: CarWifiInternetPreference = CarWifiInternetPreference.CAR
        val preferenceReads = ArrayList<CarWifiInternetPreference>()
        var onReadPreference: (() -> CarWifiInternetPreference)? = null

        /** 模拟会话开始时冻结的 Shizuku 快照；null 时沿用 live shellReady。 */
        var effectiveResolutionReady: Boolean? = null

        var temporaryExperimentEnabled: Boolean = false
        val temporaryWifiJoinResults = ArrayDeque<CarWifiTemporaryJoinResult>()
        var temporaryJoinHandler: ((String, String, Int, Int) -> CarWifiTemporaryJoinResult)? = null
        val temporaryJoinCalls = ArrayList<Trace.TemporaryJoin>()
        var temporaryForgetResult: Boolean = true
        var temporaryForgetOutcome: CarWifiTemporaryForgetResult? = null
        val temporaryForgetOutcomes = ArrayDeque<CarWifiTemporaryForgetResult>()
        val temporaryForgetCalls = ArrayList<Int>()
        val releasedTemporaryTracking = ArrayList<Int>()
        var supportsHiddenSsidFlag: Boolean = false
        var forceWpa3LongName: Boolean = false

        val dialogAnswers = ArrayDeque<Boolean?>()
        var dismissNextPrompt = false
        var identitySettingsOpened = 0
        var onAskChoice: ((CarWifiDialogPrompt, WifiNetworkToken<WifiId>?, () -> Boolean) -> Boolean?)? = null

        var verifiedNetworkBySsid: MutableMap<String, WifiId?> = mutableMapOf()
        var bindVerifiedAndRegisterResult: Boolean = true
        var onReannounce: (() -> Unit)? = null
        var onBindVerifiedAndRegister: ((String, WifiId?, () -> Boolean, WifiId?) -> Boolean)? = null

        val pendingBackgroundTasks = ArrayDeque<Pair<String, () -> Unit>>()
        var runBackgroundImmediately: Boolean = true

        fun runPendingBackground() {
            while (pendingBackgroundTasks.isNotEmpty()) {
                pendingBackgroundTasks.removeFirst().second()
            }
        }

        var sleepCount: Int = 0
            private set
        var onSleep: ((Long, Int) -> Unit)? = null
        var userChoicePendingResult: Boolean = false

        val ui =
            object : CarWifiUiPort {
                override fun phase(hint: String?) {
                    phases += hint
                    trace += Trace.Phase(hint)
                }

                override fun hint(message: () -> String) {
                    lazyHints += message
                    trace += Trace.HintRegistered(lazyHints.size)
                    if (evaluateHintsOnArrival) {
                        val value = message()
                        evaluatedHints += value
                        trace += Trace.HintEvaluated(value)
                    }
                }
            }

        private fun recordBind(
            ssid: String,
            verifiedNetwork: WifiId?,
            isCancelled: () -> Boolean,
            requiredCurrent: WifiId?,
            keepAlive: Boolean,
        ): Boolean {
            val holdsLock = Thread.holdsLock(lock)
            trace += Trace.BindVerifiedAndRegister(ssid, verifiedNetwork, requiredCurrent, holdsLock, keepAlive)
            val custom = onBindVerifiedAndRegister
            return if (custom != null) {
                custom(ssid, verifiedNetwork, isCancelled, requiredCurrent)
            } else if (!isCancelled() && bindVerifiedAndRegisterResult && verifiedNetwork != null) {
                link.currentNetwork = verifiedNetwork
                state.boundCarSsid = ssid
                ui.phase(formatRes(R.string.sc_joined, emptyArray()))
                trace += Trace.Reannounce(ssid, true, link.currentNetwork)
                true
            } else {
                false
            }
        }

        val joiner =
            CarWifiJoiner<WifiId, WifiNetworkToken<WifiId>>(
                link = { if (linkAvailable) link else null },
                state = state,
                bindingLock = lock,
                globalCancelled = { globalCancelled },
                ui = ui,
                text = ::formatRes,
                askChoice = { prompt, shownToken, isCancelled, _ ->
                    val cancelledNow = isCancelled()
                    val answer =
                        if (cancelledNow) {
                            null
                        } else {
                            onAskChoice?.invoke(prompt, shownToken, isCancelled)
                                ?: if (dialogAnswers.isNotEmpty()) dialogAnswers.removeFirst() else null
                        }
                    trace += Trace.Ask(prompt, shownToken, answer, cancelledAtEntry = cancelledNow)
                    if (dismissNextPrompt) {
                        dismissNextPrompt = false
                        WifiPromptAnswer.DISMISSED
                    } else {
                        WifiPromptAnswer.fromButton(answer)
                    }
                },
                captureToken = {
                    val currentLink = if (linkAvailable) link else null
                    val liveSsid =
                        currentLink?.currentWifiSsid()?.takeIf { it.isNotBlank() }
                            ?: if (shell.statusExitCode == 0 && shell.statusEnabled) {
                                shell.statusSsid?.takeIf { it.isNotBlank() }
                            } else {
                                null
                            }
                    WifiNetworkToken(currentLink?.currentWifiNetwork(), liveSsid).takeIf { it.hasIdentity }
                },
                matchesToken = { token, currentNetwork, currentSsid ->
                    token.matches(currentNetwork, currentSsid)
                },
                shellReady = { shellReady },
                shell = shell,
                readPreference = {
                    val current = onReadPreference?.invoke() ?: preference
                    preferenceReads += current
                    current
                },
                effectivePreference = { preference ->
                    defaultEffectivePreference(preference, effectiveResolutionReady ?: shellReady)
                },
                useSystemWifi = { preference, liveShellReady ->
                    val policyReady = effectiveResolutionReady ?: shellReady
                    liveShellReady &&
                        defaultEffectivePreference(preference, policyReady) == CarWifiInternetPreference.CAR &&
                        policyReady
                },
                allowExistingSystemWifi = { preference, _ ->
                    val policyReady = effectiveResolutionReady ?: shellReady
                    defaultEffectivePreference(preference, policyReady) == CarWifiInternetPreference.CAR
                },
                allowSystemFallback = { preference, liveShellReady ->
                    val policyReady = effectiveResolutionReady ?: shellReady
                    liveShellReady &&
                        defaultEffectivePreference(preference, policyReady) == CarWifiInternetPreference.CAR &&
                        policyReady
                },
                bindVerifiedAndRegister = { ssid, verifiedNetwork, isCancelled, requiredCurrent ->
                    recordBind(ssid, verifiedNetwork, isCancelled, requiredCurrent, keepAlive = false)
                },
                useTemporarySilentWifi = { preference, liveShellReady ->
                    val policyReady = effectiveResolutionReady ?: shellReady
                    temporaryExperimentEnabled &&
                        liveShellReady &&
                        defaultEffectivePreference(preference, policyReady) == CarWifiInternetPreference.PHONE &&
                        policyReady
                },
                temporaryWifiJoin = { ssid, passphrase, securityType, channel ->
                    val call = Trace.TemporaryJoin(ssid, securityType, channel)
                    trace += call
                    temporaryJoinCalls += call
                    temporaryJoinHandler?.invoke(ssid, passphrase, securityType, channel)
                        ?: temporaryWifiJoinResults.removeFirstOrNull()
                        ?: CarWifiTemporaryJoinResult.Unavailable("not_configured")
                },
                temporaryWifiForget = { netId ->
                    temporaryForgetCalls += netId
                    temporaryForgetOutcomes.removeFirstOrNull()
                        ?: temporaryForgetOutcome
                        ?: if (temporaryForgetResult) {
                            CarWifiTemporaryForgetResult.FORGOTTEN
                        } else {
                            CarWifiTemporaryForgetResult.UNAVAILABLE
                        }
                },
                releaseTemporaryWifiTracking = { netId ->
                    releasedTemporaryTracking += netId
                },
                bindVerifiedWithKeepAlive = { ssid, verifiedNetwork, isCancelled, requiredCurrent ->
                    recordBind(ssid, verifiedNetwork, isCancelled, requiredCurrent, keepAlive = true)
                },
                supportsHiddenSsidCommand = { supportsHiddenSsidFlag },
                forceWpa3LongName = { forceWpa3LongName },
                verifiedNetworkFor = { ssid ->
                    if (verifiedNetworkBySsid.containsKey(ssid)) {
                        verifiedNetworkBySsid[ssid]
                    } else {
                        link.verifiedWifiNetwork(ssid)
                    }
                },
                reannounce = { ssid, force, network ->
                    trace += Trace.Reannounce(ssid, force, network)
                    onReannounce?.invoke()
                },
                background = { name, block ->
                    trace += Trace.TaskSubmitted(name)
                    if (runBackgroundImmediately) {
                        block()
                    } else {
                        pendingBackgroundTasks.addLast(name to block)
                    }
                },
                uptimeMillis = { clock.read() },
                sleep = { millis ->
                    sleepCount++
                    check(sleepCount <= maxSleeps) { "超过最大假睡眠次数 $maxSleeps，疑似死循环" }
                    val after = clock.advance(millis)
                    trace += Trace.Sleep(millis, after)
                    onSleep?.invoke(millis, sleepCount)
                },
                openWlanSettings = {
                    trace += Trace.OpenWlanSettings
                },
                openWifiIdentitySettings = { identitySettingsOpened++ },
                copyHotspotPsk = { passphrase ->
                    trace += Trace.CopyPassphrase(passphrase)
                },
                userChoicePending = { userChoicePendingResult },
                log = { message ->
                    logs += message
                    trace += Trace.Log(message)
                },
                invitedWifiLabel = "(车机所在 WLAN)",
            )

        fun formatRes(
            id: Int,
            args: Array<out Any>,
        ): String {
            val name =
                when (id) {
                    R.string.sc_bind_failed -> "sc_bind_failed"
                    R.string.sc_silent_join -> "sc_silent_join"
                    R.string.sc_switching -> "sc_switching"
                    R.string.sc_bound_existing -> "sc_bound_existing"
                    R.string.sc_joining_no_data -> "sc_joining_no_data"
                    R.string.sc_joined -> "sc_joined"
                    R.string.sc_saved_title -> "sc_saved_title"
                    R.string.sc_saved_body -> "sc_saved_body"
                    R.string.sc_saved_forget -> "sc_saved_forget"
                    R.string.sc_saved_keep -> "sc_saved_keep"
                    R.string.sc_wifi_off_title -> "sc_wifi_off_title"
                    R.string.sc_wifi_off_body -> "sc_wifi_off_body"
                    R.string.sc_open_wifi_settings -> "sc_open_wifi_settings"
                    R.string.sc_cancel -> "sc_cancel"
                    R.string.sc_turn_on_wifi -> "sc_turn_on_wifi"
                    R.string.sc_cancelled_wifi_needed -> "sc_cancelled_wifi_needed"
                    R.string.sc_wifi_off_needed -> "sc_wifi_off_needed"
                    R.string.sc_waiting_wifi -> "sc_waiting_wifi"
                    R.string.sc_cancelled -> "sc_cancelled"
                    R.string.sc_wifi_off -> "sc_wifi_off"
                    R.string.sc_join_failed_title -> "sc_join_failed_title"
                    R.string.sc_phone_join_failed_body -> "sc_phone_join_failed_body"
                    R.string.sc_phone_join_failed_retry -> "sc_phone_join_failed_retry"
                    R.string.sc_join_failed_body -> "sc_join_failed_body"
                    R.string.sc_retry -> "sc_retry"
                    R.string.sc_join_failed_manual -> "sc_join_failed_manual"
                    R.string.sc_join_failed_retry -> "sc_join_failed_retry"
                    R.string.sc_use_current_title -> "sc_use_current_title"
                    R.string.sc_use_current_body -> "sc_use_current_body"
                    R.string.sc_use_current -> "sc_use_current"
                    R.string.sc_bound_current -> "sc_bound_current"
                    R.string.sc_connect_in_settings -> "sc_connect_in_settings"
                    R.string.sc_join_aborted -> "sc_join_aborted"
                    R.string.sc_not_on_hotspot -> "sc_not_on_hotspot"
                    R.string.sc_join_title -> "sc_join_title"
                    R.string.sc_join_body -> "sc_join_body"
                    R.string.sc_join_continue -> "sc_join_continue"
                    R.string.sc_auto_joining -> "sc_auto_joining"
                    R.string.sc_auto_join_failed -> "sc_auto_join_failed"
                    R.string.sc_joining_may_revert -> "sc_joining_may_revert"
                    R.string.sc_not_staying -> "sc_not_staying"
                    R.string.sc_not_staying_hint -> "sc_not_staying_hint"
                    else -> "res_$id"
                }
            return if (args.isEmpty()) name else "$name(${args.joinToString(",")})"
        }
    }

    private fun wifiConfig(
        ssid: String = "CarHotspot-5G",
        passphrase: String = syntheticWifiFixture("default"),
        channel: Int = 36,
        securityType: Int = 2,
    ): WifiConfiguration =
        WifiConfiguration(
            ssid = ssid,
            passphrase = passphrase,
            channel = channel,
            securityType = securityType,
        )

    /** 端点交接分派的测试驱动：真实 CarWifiHandoffRequest，记录取消/续体/晚到端点消费。 */
    private class HandoffHarness(
        val harness: Harness,
    ) {
        val results = ArrayList<Boolean>()
        val releases = ArrayList<Unit>()
        val clears = ArrayList<Unit>()
        var targetCurrent: Boolean = true
        var scopeActive: Boolean = true
        var retryCancelled: Boolean = false
        var manualConnection: Boolean = false
        var handoffCancelled: Boolean = false
        var freshInvite: Boolean = false
        var observations: ActiveReceiverObservations? = null
        var beginOfStep: (() -> Unit)? = null

        fun request(
            source: CarWifiHandoffSource,
            ssid: String,
            accessoryWifi: WifiConfiguration? = null,
            cachedWifi: WifiConfiguration? = null,
            staleCachedCredentials: Boolean = false,
            targetBinding: String? = null,
            endpointChanged: Boolean = false,
            endpointFingerprint: String? = null,
            targetSecurityType: Int? = null,
            targetChannel: Int? = null,
            verifiedCurrentNetwork: WifiId? = null,
            replacementGeneration: Long? = null,
            requireCurrentBinding: Boolean = false,
            pendingEndpoint: CarWifiPendingEndpointPort? = null,
            inviteNetwork: () -> WifiId? = { null },
            earlyJoin: CompletableFuture<EarlyWifiJoinResult>? = null,
        ): CarWifiHandoffRequest<WifiId> =
            CarWifiHandoffRequest(
                sourceLabel = "endpoint",
                source = source,
                ssid = ssid,
                accessoryWifi = accessoryWifi,
                cachedWifi = cachedWifi,
                staleCachedCredentials = staleCachedCredentials,
                targetBinding = targetBinding,
                endpointChanged = endpointChanged,
                endpointFingerprint = endpointFingerprint,
                targetSecurityType = targetSecurityType,
                targetChannel = targetChannel,
                verifiedCurrentNetwork = verifiedCurrentNetwork,
                replacementGeneration = replacementGeneration,
                requireCurrentBinding = requireCurrentBinding,
                pendingEndpoint = pendingEndpoint,
                targetCurrent = { targetCurrent },
                scopeActive = { scopeActive },
                retryCancelled = { retryCancelled },
                manualConnection = { manualConnection },
                handoffCancelled = { handoffCancelled },
                freshInvite = { freshInvite },
                continueWithNetwork = { results += it },
                releaseHandoff = { releases += Unit },
                clearCachedCredentials = { clears += Unit },
                inviteNetwork = inviteNetwork,
                earlyJoin = earlyJoin,
                reserveJoin = { proposed, previous ->
                    observations?.startWifiJoin(requireNotNull(accessoryWifi ?: cachedWifi), proposed, previous, retryBroadcast = false)
                        ?: proposed
                },
            )

        fun dispatch(request: CarWifiHandoffRequest<WifiId>) {
            beginOfStep?.invoke()
            harness.joiner.dispatchHandoff(request)
        }
    }

    private fun Harness.handoff(): HandoffHarness = HandoffHarness(this)

    private fun Harness.backgroundNames(): List<String> = trace.filterIsInstance<Trace.TaskSubmitted>().map { it.name }

    @Test
    fun j02_preferenceReadDynamicallyAtEachEntryAndPolicyControlsSystemPaths() {
        val harness = Harness()
        val wifi = wifiConfig(channel = 157)
        harness.preference = CarWifiInternetPreference.PHONE
        harness.shellReady = true
        harness.shell.listNetworksOutput = "Network Id      SSID      Security type\n"
        harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.NONE
        harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("net-phone"))

        harness.joiner.autoJoinCarWifi(wifi)

        assertEquals(
            listOf(CarWifiInternetPreference.PHONE),
            harness.preferenceReads,
        )
        assertTrue(
            harness.logs.contains("NETWORK: 互联网优先=手机流量（车机热点仅绑定本进程）"),
        )
        assertTrue(
            harness.logs.contains("NETWORK: 手机流量优先——跳过系统级存储与 connect-network 兜底"),
        )
        val joinCall = harness.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().single()
        assertEquals(157, joinCall.channel)
        assertEquals(40_000L, joinCall.timeoutMillis)
        assertFalse("PHONE 模式必须禁用 quickFallback", joinCall.hasQuickFallback)
        assertFalse("PHONE 模式必须禁用 deepFallback", joinCall.hasDeepFallback)
        assertFalse(
            "PHONE 模式不得走静默 connect-network",
            harness.trace.filterIsInstance<Trace.ShellExec>().any { it.command.startsWith("cmd wifi connect-network") },
        )
    }

    @Test
    fun j03_silentJoinShortcutsAndFullSuccessSequence() {
        // 1) 已绑定同 SSID 且 currentNetwork 非空：直接返回 Joined，不 release、不重复公告、不弹窗
        val harnessBound = Harness()
        val wifi = wifiConfig()
        val netA = WifiId("net-A")
        harnessBound.state.boundCarSsid = wifi.ssid
        harnessBound.link.currentNetwork = netA
        val resBound = harnessBound.joiner.joinCarWifiSilently(wifi)
        assertEquals(CarWifiLink.JoinResult.Joined(netA), resBound)
        assertEquals(listOf("WIFI: 车机热点已就绪且网络通道已绑定——跳过重复加入"), harnessBound.logs)
        assertEquals(0, harnessBound.link.releaseCount)
        assertTrue(harnessBound.trace.filterIsInstance<Trace.Ask>().isEmpty())
        assertTrue(harnessBound.trace.filterIsInstance<Trace.ShellExec>().isEmpty())

        // 2) 手机已连在目标 SSID 但尚未绑定进程通道：跳过 connect-network，直接核验并绑定
        val harnessAlreadyOnSsid = Harness()
        harnessAlreadyOnSsid.link.apiSsid = wifi.ssid
        harnessAlreadyOnSsid.verifiedNetworkBySsid[wifi.ssid] = netA
        val resAlreadyOnSsid = harnessAlreadyOnSsid.joiner.joinCarWifiSilently(wifi)
        assertEquals(CarWifiLink.JoinResult.Joined(netA), resAlreadyOnSsid)
        assertTrue(harnessAlreadyOnSsid.logs.contains("WIFI: 手机已连在车机热点 \"${wifi.ssid}\"——直接建立网络通道并绑定"))
        assertFalse(
            harnessAlreadyOnSsid.trace.filterIsInstance<Trace.ShellExec>().any { it.command.startsWith("cmd wifi connect-network") },
        )
        val bindCall1 = harnessAlreadyOnSsid.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().single()
        assertTrue("joinCarWifiSilently 必须持传入的同一把 bindingLock 调用绑定", bindCall1.lockHeld)

        // 3) 完整静默路径：WLAN 关闭 -> 静默开启（轮询 500ms 后开启）-> connect-network -> 轮询 SSID（3s 节流）-> 核验并绑定
        val harnessFull = Harness(initialClockMillis = 50_000L)
        harnessFull.shell.statusEnabled = false
        harnessFull.shell.enableWifiOnCommand = false
        harnessFull.shell.statusSsid = "Office-WiFi"
        harnessFull.verifiedNetworkBySsid[wifi.ssid] = netA
        harnessFull.onSleep = { millis, count ->
            // 第 1 次 500ms sleep 后 WLAN 开启；随后 connect-network 后第 7 次 500ms sleep（+3500ms）切到目标 SSID
            if (millis == 500L && count == 1) {
                harnessFull.shell.statusEnabled = true
            }
            if (millis == 500L && count == 8) {
                harnessFull.shell.statusSsid = wifi.ssid
            }
        }
        val resFull = harnessFull.joiner.joinCarWifiSilently(wifi)
        assertEquals(CarWifiLink.JoinResult.Joined(netA), resFull)
        assertEquals(wifi.ssid, harnessFull.state.boundCarSsid)
        assertTrue(harnessFull.trace.filterIsInstance<Trace.Ask>().isEmpty())
        assertEquals(
            listOf(
                "WIFI: WLAN 未开启——经 Shizuku 打开（cmd wifi set-wifi-enabled enabled，免手动）",
                ">>> 静默加入车机热点 \"${wifi.ssid}\"（cmd wifi connect-network，0 弹窗；当前 WiFi（SSID 已读取））",
                "WIFI: 等待切换到车机热点（当前 WiFi（SSID 已读取））…",
                "WIFI: 等待切换到车机热点（当前 WiFi（SSID 已读取））…",
                "WIFI: 已切到车机热点 \"${wifi.ssid}\"",
            ),
            harnessFull.logs,
        )
        assertEquals(
            listOf(
                "sc_silent_join(${wifi.ssid})",
                "sc_switching(${wifi.ssid})",
                "sc_switching(${wifi.ssid})",
                "sc_joined",
            ),
            harnessFull.phases,
        )
    }

    @Test
    fun j04_silentJoinFailuresAndAssociatedSsidDoesNotFallBackToSpecifier() {
        val wifi = wifiConfig()

        // 1) 打开 WLAN 命令失败（输出截断 60 字符）
        val hEnableFail = Harness()
        hEnableFail.shell.statusEnabled = false
        hEnableFail.shell.setWifiEnabledExitCode = 7
        hEnableFail.shell.setWifiEnabledOutput = "E".repeat(80)
        assertEquals(CarWifiLink.JoinResult.Unavailable, hEnableFail.joiner.joinCarWifiSilently(wifi))
        assertTrue(hEnableFail.logs.contains("WIFI: 打开 WLAN 失败（exit=7 ${"E".repeat(60)}）"))

        // 2) 打开 WLAN 10s 超时（20 * 500ms = 10_000ms）
        val hEnableTimeout = Harness()
        hEnableTimeout.shell.statusEnabled = false
        hEnableTimeout.shell.enableWifiOnCommand = false
        assertEquals(CarWifiLink.JoinResult.Unavailable, hEnableTimeout.joiner.joinCarWifiSilently(wifi))
        assertEquals(20, hEnableTimeout.sleepCount)
        assertTrue(hEnableTimeout.logs.contains("WIFI: 等待 WLAN 开启超时（10s）"))

        // 3) connect-network 失败（输出截断 80 字符）
        val hConnectFail = Harness()
        hConnectFail.shell.connectNetworkExitCode = 3
        hConnectFail.shell.connectNetworkOutput = "X".repeat(100)
        assertEquals(CarWifiLink.JoinResult.Unavailable, hConnectFail.joiner.joinCarWifiSilently(wifi))
        assertTrue(hConnectFail.logs.contains("WIFI: connect-network 失败（exit=3 ${"X".repeat(80)}）"))

        // 4) waitForCarSsid 25s 超时（50 * 500ms = 25_000ms）
        val hSsidTimeout = Harness()
        hSsidTimeout.shell.statusSsid = null
        assertEquals(CarWifiLink.JoinResult.Unavailable, hSsidTimeout.joiner.joinCarWifiSilently(wifi))
        assertEquals(50, hSsidTimeout.sleepCount)
        assertTrue(hSsidTimeout.logs.last() == "WIFI: 等待切换到车机热点超时（当前 WiFi（未连接））")

        // 5) 静默已连上目标 SSID，但拿不到 verifiedNetwork：autoJoinCarWifi 走 confirmCurrent，失败则写 sc_bind_failed 并中止，绝不转 specifier
        val hAssociatedNoHandle = Harness()
        hAssociatedNoHandle.shell.connectUpdatesStatusSsidTo = wifi.ssid
        hAssociatedNoHandle.verifiedNetworkBySsid[wifi.ssid] = null
        hAssociatedNoHandle.dialogAnswers.addLast(null)

        hAssociatedNoHandle.joiner.autoJoinCarWifi(wifi)

        assertEquals(1, hAssociatedNoHandle.trace.filterIsInstance<Trace.Ask>().size)
        assertEquals(
            "sc_use_current_title",
            hAssociatedNoHandle.trace
                .filterIsInstance<Trace.Ask>()
                .single()
                .prompt.title,
        )
        assertTrue(
            "已连上目标 SSID 时绝不能退回会弹窗的 specifier",
            hAssociatedNoHandle.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().isEmpty(),
        )
        assertEquals("sc_bind_failed", hAssociatedNoHandle.phases.last())
        assertTrue(
            hAssociatedNoHandle.logs.contains(
                "WIFI: 已连在 \"${wifi.ssid}\" 但未能绑定唯一的 Network 句柄——本轮中止（不退回会弹窗的 specifier，也不发起通配绑定）",
            ),
        )
    }

    @Test
    fun j05_specifierFourOutcomesExistingWifiShortcutsAndExactSimpleNameLog() {
        val wifi = wifiConfig()
        val netExisting = WifiId("net-existing")
        val netSpec = WifiId("net-spec")

        // 1) 请求前系统已连接同一局域网且绑定成功 -> 直接返回 Joined，不调 joinCarPlayNetwork
        val hPreHit = Harness()
        hPreHit.link.apiSsid = wifi.ssid
        hPreHit.verifiedNetworkBySsid[wifi.ssid] = netExisting
        val resPreHit = hPreHit.joiner.joinCarWifiSpecifier(wifi)
        assertEquals(CarWifiLink.JoinResult.Joined(netExisting), resPreHit)
        assertEquals(wifi.ssid, hPreHit.state.boundCarSsid)
        assertEquals(listOf("sc_bound_existing"), hPreHit.phases)
        assertTrue(hPreHit.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().isEmpty())
        assertEquals(
            listOf(
                "WIFI: 系统已连接同一局域网 \"${wifi.ssid}\"——直接绑定现有 Wi-Fi，跳过加入请求",
                ">>> 现有 Wi-Fi 已绑定，ctrl 广播已重新注册，等待车机邀请",
            ),
            hPreHit.logs,
        )

        // 2) 请求前系统已连接同一局域网但现有绑定失败 -> 记录日志并继续发起 specifier 请求，成功后写 sc_joined
        val hPreFailThenJoined = Harness()
        hPreFailThenJoined.link.apiSsid = wifi.ssid
        hPreFailThenJoined.verifiedNetworkBySsid[wifi.ssid] = netExisting
        hPreFailThenJoined.link.bindVerifiedResult = false
        hPreFailThenJoined.link.nextJoinResult = CarWifiLink.JoinResult.Joined(netSpec)
        val resPreFail = hPreFailThenJoined.joiner.joinCarWifiSpecifier(wifi)
        assertEquals(CarWifiLink.JoinResult.Joined(netSpec), resPreFail)
        assertEquals(wifi.ssid, hPreFailThenJoined.state.boundCarSsid)
        assertEquals(listOf("sc_joining_no_data(${wifi.ssid})", "sc_joined"), hPreFailThenJoined.phases)
        assertTrue(hPreFailThenJoined.logs.contains("WIFI: 检测到同一局域网，但现有 Wi-Fi 网络通道绑定失败——继续尝试专用网络"))
        assertTrue(hPreFailThenJoined.logs.contains(">>> WiFi 已加入车机热点（应用专属网络），ctrl 广播已重新注册，等待车机 ctrl 邀请"))

        // 3) 锁内已有同 SSID 的应用网络：跳过 joinCarPlayNetwork，仍保留 Joined 后置 phase/reannounce/log
        val hInLock = Harness()
        hInLock.state.boundCarSsid = wifi.ssid
        hInLock.link.currentNetwork = netSpec
        val resInLock = hInLock.joiner.joinCarWifiSpecifier(wifi, allowExistingSystemWifi = false)
        assertEquals(CarWifiLink.JoinResult.Joined(netSpec), resInLock)
        assertTrue(hInLock.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().isEmpty())
        assertTrue(hInLock.logs.contains("WIFI: 应用专属网络已在位——跳过重复加入"))
        assertEquals(listOf("sc_joining_no_data(${wifi.ssid})", "sc_joined"), hInLock.phases)

        // 4) specifier 返回 Unavailable（及 Unsupported），后置系统已连接近路命中（保留 ${result.javaClass.simpleName}）
        for (failedResult in listOf(CarWifiLink.JoinResult.Unavailable, CarWifiLink.JoinResult.Unsupported)) {
            val hPostHit = Harness()
            hPostHit.link.onJoinCarPlayNetwork = { _, _, _, _, _, _, _, _, _ ->
                // 请求期间系统自动连上了已保存的热点
                hPostHit.link.apiSsid = wifi.ssid
                hPostHit.verifiedNetworkBySsid[wifi.ssid] = netExisting
                failedResult
            }
            val resPostHit = hPostHit.joiner.joinCarWifiSpecifier(wifi)
            assertEquals(CarWifiLink.JoinResult.Joined(netExisting), resPostHit)
            assertTrue(
                hPostHit.logs.contains("WIFI: 应用专属网络加入未成功（${failedResult.javaClass.simpleName}）"),
            )
            assertTrue(
                hPostHit.logs.contains("WIFI: 系统当前已连着 \"${wifi.ssid}\"——直接绑定现有连接（保存网络自动连上的近路）"),
            )
            assertTrue(
                hPostHit.logs.contains(">>> WiFi 已绑定现有 \"${wifi.ssid}\" 连接，ctrl 广播已重新注册"),
            )
            assertEquals(listOf("sc_joining_no_data(${wifi.ssid})", "sc_joined"), hPostHit.phases)
        }
    }

    @Test
    fun j06_specifierQuickAndDeepFallbackCallbacks() {
        val wifi = wifiConfig(ssid = "CarHotspot-O'Reilly", passphrase = syntheticWifiFixture("quoted") + "'suffix")
        val netQuick = WifiId("net-quick")
        val netDeep = WifiId("net-deep")

        // 1) quickFallback 命中：不执行 connect-network，直接绑定并跳过 deepFallback
        val hQuick = Harness()
        hQuick.verifiedNetworkBySsid[wifi.ssid] = netQuick
        hQuick.link.onJoinCarPlayNetwork = { _, _, _, _, _, quick, deep, _, _ ->
            hQuick.link.apiSsid = wifi.ssid
            val q = quick?.invoke()
            if (q != null) {
                CarWifiLink.JoinResult.Joined(q)
            } else {
                val d = deep?.invoke()
                if (d != null) CarWifiLink.JoinResult.Joined(d) else CarWifiLink.JoinResult.Unavailable
            }
        }
        val resQuick = hQuick.joiner.joinCarWifiSpecifier(wifi, allowExistingSystemWifi = false)
        assertEquals(CarWifiLink.JoinResult.Joined(netQuick), resQuick)
        assertEquals(wifi.ssid, hQuick.state.boundCarSsid)
        assertTrue(hQuick.logs.contains("WIFI: 系统已连着 \"${wifi.ssid}\"——直接绑定（快速兜底）"))
        assertFalse(
            hQuick.trace.filterIsInstance<Trace.ShellExec>().any { it.command.startsWith("cmd wifi connect-network") },
        )

        // 2) quickFallback 未命中 -> deepFallback 命中（含单引号 POSIX shell 转义 + 300ms 轮询）
        val hDeep = Harness()
        hDeep.verifiedNetworkBySsid[wifi.ssid] = netDeep
        hDeep.onSleep = { millis, count ->
            if (millis == 300L && count == 2) {
                hDeep.shell.statusSsid = wifi.ssid
            }
        }
        hDeep.link.onJoinCarPlayNetwork = { _, _, _, _, _, quick, deep, _, _ ->
            assertNull(quick?.invoke())
            val d = deep?.invoke()
            if (d != null) CarWifiLink.JoinResult.Joined(d) else CarWifiLink.JoinResult.Unavailable
        }
        val resDeep = hDeep.joiner.joinCarWifiSpecifier(wifi, allowExistingSystemWifi = false)
        assertEquals(CarWifiLink.JoinResult.Joined(netDeep), resDeep)
        assertEquals(wifi.ssid, hDeep.state.boundCarSsid)
        // 深度兜底改用 netId 差集登记会话末清理，不再写 SSID 级 shellFallbackCleanupSsid（issue #312）。
        // 本用例的系统列表没有新增行（FakeShell 不模拟副作用），因此不得登记任何清理，
        // 更不能退化为按 SSID 删除。
        assertNull(hDeep.state.shellFallbackCleanupSsid)
        assertFalse(hDeep.joiner.usesOwnedNetworkCleanup())
        val connectCmd =
            hDeep.trace
                .filterIsInstance<Trace.ShellExec>()
                .first { it.command.startsWith("cmd wifi connect-network") }
        assertEquals(
            "cmd wifi connect-network 'CarHotspot-O'\\''Reilly' wpa2 '${syntheticWifiFixture("quoted")}'\\''suffix' -r none",
            connectCmd.command,
        )
        assertEquals(10_000L, connectCmd.timeoutMs)
        assertTrue(hDeep.logs.contains("WIFI: connect-network 已连上 \"${wifi.ssid}\""))
    }

    @Test
    fun j08_legacyJoinAllFourExitsAnd20x800msPolling() {
        val wifi = wifiConfig(securityType = 1)
        val netLegacy = WifiId("net-legacy")

        // 1) 无 Shizuku：写 sc_not_on_hotspot 与日志并立即返回
        val hNoShell = Harness()
        hNoShell.joiner.legacyJoinCarWifi(wifi, shellReady = false)
        assertEquals(listOf("sc_not_on_hotspot(${wifi.ssid})"), hNoShell.phases)
        assertEquals(
            listOf(
                ">>> 手机不在车机热点 \"${wifi.ssid}\" 且 Shizuku 未就绪（无法自动加入）——请到 系统设置>WLAN 手动加入（密码可点「去连接」复制）",
            ),
            hNoShell.logs,
        )

        // 2) 已在目标热点：直接核验绑定，不弹窗
        val hAlready = Harness()
        hAlready.link.apiSsid = wifi.ssid
        hAlready.verifiedNetworkBySsid[wifi.ssid] = netLegacy
        hAlready.joiner.legacyJoinCarWifi(wifi, shellReady = true)
        assertTrue(hAlready.trace.filterIsInstance<Trace.Ask>().isEmpty())
        assertTrue(hAlready.logs.contains("WIFI: 手机已在车机热点 \"${wifi.ssid}\"——直接绑定"))
        assertEquals(wifi.ssid, hAlready.state.boundCarSsid)

        // 3) 弹窗无人应答（null）：写 sc_join_failed_retry 与中止日志
        val hNull = Harness()
        hNull.dialogAnswers.addLast(null)
        hNull.joiner.legacyJoinCarWifi(wifi, shellReady = true)
        assertEquals(listOf("sc_join_failed_retry"), hNull.phases)
        assertTrue(hNull.logs.contains("WIFI: 弹窗无人应答——自动加入中止"))

        // 4) 弹窗选 true -> connect-network 失败（空输出退回 exit=N）
        val hCmdFail = Harness()
        hCmdFail.dialogAnswers.addLast(true)
        hCmdFail.shell.connectNetworkExitCode = 9
        hCmdFail.shell.connectNetworkOutput = ""
        hCmdFail.joiner.legacyJoinCarWifi(wifi, shellReady = true)
        assertEquals(listOf("sc_auto_joining(${wifi.ssid})", "sc_auto_join_failed(${wifi.ssid})"), hCmdFail.phases)
        assertTrue(
            hCmdFail.logs.contains(
                "WIFI: connect-network 失败（exit=9）——请到 系统设置>WLAN 手动加入（密码可点「去连接」复制）",
            ),
        )

        // 5) 弹窗选 true -> connect-network 成功 -> 20 * 800ms 超时 -> 先 phase 后惰性 hint 再日志
        val hTimeout = Harness()
        hTimeout.evaluateHintsOnArrival = false
        hTimeout.dialogAnswers.addLast(true)
        hTimeout.shell.statusSsid = "Home-WiFi"
        hTimeout.joiner.legacyJoinCarWifi(wifi, shellReady = true)
        assertEquals(20, hTimeout.sleepCount)
        assertEquals(
            listOf(
                "sc_auto_joining(${wifi.ssid})",
                "sc_joining_may_revert(${wifi.ssid})",
                "sc_not_staying(${wifi.ssid})",
            ),
            hTimeout.phases,
        )
        // 验证 hint 在注册时未提前求值，调用时才求值
        assertTrue(hTimeout.evaluatedHints.isEmpty())
        assertEquals(1, hTimeout.lazyHints.size)
        assertEquals("sc_not_staying_hint(${wifi.ssid})", hTimeout.lazyHints.single().invoke())
        assertTrue(
            hTimeout.logs.last().contains(">>> WiFi 自动加入超时（可能被系统切回原 WiFi）"),
        )
    }

    @Test
    fun j09_manualJoinTokenConfirmationAnd120sPolling() {
        val wifi = wifiConfig()
        val netA = WifiId("net-A")
        val netB = WifiId("net-B")

        // 1) 当前有 Wi-Fi 但 SSID 不可读：用户确认同一局域网且令牌未变 -> 持锁绑定 current，不复制密码不跳设置
        val hConfirmOk = Harness()
        hConfirmOk.link.existingWifi = true
        hConfirmOk.link.apiSsid = null
        hConfirmOk.shell.statusSsid = null
        hConfirmOk.link.activeWifiNetwork = netA
        hConfirmOk.dialogAnswers.addLast(true)
        hConfirmOk.joiner.manualJoinCarWifi(wifi)
        assertEquals(wifi.ssid, hConfirmOk.state.boundCarSsid)
        assertEquals(netA, hConfirmOk.link.currentNetwork)
        assertEquals(listOf("sc_bound_current"), hConfirmOk.phases)
        assertTrue(hConfirmOk.logs.contains("WIFI: 用户确认同一局域网，已绑定当前 Wi-Fi（net-A）"))
        assertTrue(hConfirmOk.trace.filterIsInstance<Trace.CopyPassphrase>().isEmpty())

        // 2) 用户确认期间当前网络从 A 换成了 B -> 拒绝套用确认，不绑定 B，直接返回
        val hTokenChanged = Harness()
        hTokenChanged.link.existingWifi = true
        hTokenChanged.link.apiSsid = null
        hTokenChanged.shell.statusSsid = null
        hTokenChanged.link.activeWifiNetwork = netA
        hTokenChanged.onAskChoice = { _, _, _ ->
            hTokenChanged.link.activeWifiNetwork = netB
            true
        }
        hTokenChanged.joiner.manualJoinCarWifi(wifi)
        assertNull(hTokenChanged.state.boundCarSsid)
        assertNull(hTokenChanged.link.currentNetwork)
        assertTrue(hTokenChanged.logs.contains("WIFI: 用户确认期间当前网络已变化——不绑定新的 current"))
        assertTrue(hTokenChanged.trace.filterIsInstance<Trace.CopyPassphrase>().isEmpty())

        // 3) 设置路线：复制密码 -> 打开设置 -> sc_connect_in_settings -> 第 3 次 5000ms 轮询命中并核验绑定
        val hSettingsHit = Harness()
        hSettingsHit.verifiedNetworkBySsid[wifi.ssid] = netA
        hSettingsHit.onSleep = { millis, count ->
            assertEquals(5_000L, millis)
            if (count == 3) {
                hSettingsHit.shell.statusSsid = wifi.ssid
            }
        }
        hSettingsHit.joiner.manualJoinCarWifi(wifi)
        assertEquals(3, hSettingsHit.sleepCount)
        assertEquals(wifi.ssid, hSettingsHit.state.boundCarSsid)
        assertEquals(
            listOf(
                Trace.CopyPassphrase(wifi.passphrase),
                Trace.OpenWlanSettings,
                Trace.Phase("sc_connect_in_settings(${wifi.ssid})"),
            ),
            hSettingsHit.trace.take(3),
        )

        // 4) 设置路线 120s 超时（24 * 5000ms = 120_000ms）：写 sc_join_aborted 与超时日志
        val hSettingsTimeout = Harness()
        hSettingsTimeout.joiner.manualJoinCarWifi(wifi)
        assertEquals(24, hSettingsTimeout.sleepCount)
        assertEquals("sc_join_aborted(${wifi.ssid})", hSettingsTimeout.phases.last())
        assertEquals("WIFI: 手动连接等待超时——自动加入中止", hSettingsTimeout.logs.last())
    }

    @Test
    fun phoneModeDoesNotForgetConflictingSavedNetworksBeforePrivateJoinEntry() {
        val wifi = wifiConfig()
        for (system in CarWifiLink.SystemWifiState.entries) {
            for (early in listOf(true, false)) {
                val h = Harness()
                h.preference = CarWifiInternetPreference.PHONE
                h.link.systemStateBySsid[wifi.ssid] = system
                h.shell.listNetworksOutput = "Network Id      SSID      Security type\n318      ${wifi.ssid}      WPA2\n"
                h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("projection"))
                if (early) {
                    var joined = false
                    h.joiner.autoJoinCarWifi(wifi, onResult = { joined = it })
                    assertTrue(joined)
                } else {
                    assertTrue(h.joiner.joinCarWifi(wifi, true) is CarWifiLink.JoinResult.Joined)
                }
                val call = h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().single()
                assertFalse(call.hasQuickFallback || call.hasDeepFallback)
                assertTrue(h.trace.filterIsInstance<Trace.Ask>().isEmpty())
                val shellCommands = h.trace.filterIsInstance<Trace.ShellExec>().map { it.command }
                assertTrue(shellCommands.none { it == "cmd wifi list-networks" || it.startsWith("cmd wifi forget-network") })
                assertTrue(shellCommands.none { it.startsWith("cmd wifi connect-network") })
            }
        }
    }

    @Test
    fun activeSystemHotspotIsAdvisoryAfterPrivateJoinFailureAndNeverAdopted() {
        val wifi = wifiConfig()
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.TARGET
        h.link.nextJoinResult = CarWifiLink.JoinResult.Unavailable
        h.dialogAnswers.addLast(false)

        var joined = true
        h.joiner.autoJoinCarWifi(wifi, onResult = { joined = it })

        assertFalse(joined)
        val attempt = h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().single()
        val prompt = h.trace.filterIsInstance<Trace.Ask>().single()
        assertTrue(h.trace.indexOf(attempt) < h.trace.indexOf(prompt))
        assertEquals("sc_phone_join_failed_body(${wifi.ssid})", prompt.prompt.message)
        assertEquals(1, h.trace.filterIsInstance<Trace.OpenWlanSettings>().size)
        assertTrue(h.trace.filterIsInstance<Trace.CopyPassphrase>().isEmpty())
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
        assertTrue(h.logs.contains("NETWORK: phone-private-join-failed systemOnCar=true"))
    }

    @Test
    fun unknownSystemWifiPresenceLogsDiagnosticMarkerInPhoneMode() {
        val wifi = wifiConfig()
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.UNKNOWN
        h.link.nextJoinResult = CarWifiLink.JoinResult.Unavailable
        h.dialogAnswers.addLast(null)

        var joined = true
        h.joiner.autoJoinCarWifi(wifi, onResult = { joined = it })

        assertFalse(joined)
        assertTrue(h.logs.contains("NETWORK: phone-private-join-failed systemOnCar=unknown systemWifiPresent=true"))
        assertFalse(h.logs.contains("NETWORK: phone-private-join-failed systemOnCar=true"))
    }

    @Test
    fun j12_specifierDeepFallbackSavedNetworkThreeStateRegistration() {
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"

        // 1) 此前未保存（空列表）+ connect-network 成功 -> 立即按选择结果登记会话末 netId 清理，
        //    即使随后超时/取消也保留登记；不再使用 SSID 级 shellFallbackCleanupSsid（issue #312）。
        val hNewSaved = Harness()
        hNewSaved.shell.listNetworksOutput = header
        hNewSaved.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                hNewSaved.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        assertNull(hNewSaved.joiner.specifierDeepFallback(wifi))
        assertEquals(30, hNewSaved.sleepCount)
        assertNull("deep 兜底改用 netId 登记，不再设置 SSID 级清理", hNewSaved.state.shellFallbackCleanupSsid)
        assertTrue(hNewSaved.joiner.usesOwnedNetworkCleanup())
        assertTrue(
            hNewSaved.logs.contains(
                "WIFI: connect-network 已执行（新增系统网络已登记会话末按 netId 清除）",
            ),
        )
        assertTrue(hNewSaved.logs.contains("WIFI: connect-network 后 9s 未切到车机热点——按失败返回（系统网络已登记，会话末清除）"))

        // 2) 此前已保存（非空列表）+ connect-network 成功 -> 不登记清理
        val hPreExisting = Harness()
        hPreExisting.shell.listNetworksOutput =
            "Network Id      SSID      Security type\n" +
            "5               ${wifi.ssid}   wpa2-psk\n"
        hPreExisting.onSleep = { _, _ -> hPreExisting.globalCancelled = true }
        assertNull(hPreExisting.joiner.specifierDeepFallback(wifi))
        assertNull(hPreExisting.state.shellFallbackCleanupSsid)
        assertFalse("用户已保存的同名网络不得进入会话末清理", hPreExisting.joiner.usesOwnedNetworkCleanup())
        assertTrue(hPreExisting.logs.contains("WIFI: \"${wifi.ssid}\" 此前已保存在系统（用户选过保留）——不作会话末清除"))

        // 3) 保存状态读取失败（null）+ connect-network 成功 -> 为防误删不登记清理
        val hUnknownSaved = Harness()
        hUnknownSaved.shell.listNetworksExitCode = 2
        hUnknownSaved.onSleep = { _, _ -> hUnknownSaved.globalCancelled = true }
        assertNull(hUnknownSaved.joiner.specifierDeepFallback(wifi))
        assertNull(hUnknownSaved.state.shellFallbackCleanupSsid)
        assertFalse("读不到保存状态时不得登记清理", hUnknownSaved.joiner.usesOwnedNetworkCleanup())
        assertTrue(hUnknownSaved.logs.contains("WIFI: 无法读取 \"${wifi.ssid}\" 的系统保存状态——为防误删，不作会话末清除"))
    }

    @Test
    fun phoneModeConfirmedSwitchRegistersSessionEndCleanupWhileCarSilentPathKeepsSavedHotspot() {
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"

        // 1) CAR 静默路径（默认 trackSessionEnd=false）：按设计保存热点供下次自动重连，
        //    会话末不得删除（issue #312 只清理手机流量优先路径）。
        val carSilent = Harness()
        carSilent.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-car")
        carSilent.shell.connectUpdatesStatusSsidTo = wifi.ssid
        carSilent.shell.onConnect = { carSilent.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n" }
        val carResult = carSilent.joiner.joinCarWifiSilently(wifi)
        assertTrue("car logs=${carSilent.logs}", carResult is CarWifiLink.JoinResult.Joined)
        assertFalse("CAR 静默路径按设计保存热点，不得登记会话末清理", carSilent.joiner.usesOwnedNetworkCleanup())

        // 2) PHONE「切换并继续」（trackSessionEnd=true）：同一新建 netId 必须登记会话末清理。
        val phoneSwitch = Harness()
        phoneSwitch.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-phone")
        phoneSwitch.shell.connectUpdatesStatusSsidTo = wifi.ssid
        phoneSwitch.shell.onConnect = { phoneSwitch.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n" }
        assertTrue(phoneSwitch.joiner.joinCarWifiSilently(wifi, trackSessionEnd = true) is CarWifiLink.JoinResult.Joined)
        assertTrue("PHONE 用户确认切换后必须登记会话末清理", phoneSwitch.joiner.usesOwnedNetworkCleanup())
        assertTrue(phoneSwitch.logs.contains("WIFI: connect-network 已执行（新增系统网络已登记会话末按 netId 清除）"))

        // 3) 负例（G0 不误删用户网络）：命令前已存在同名保存项时，即使 trackSessionEnd=true
        //    也无法证明是本应用新建，不得登记清理。与接收端身份无关，未知/其它品牌接收端同样适用。
        val userSaved = Harness()
        userSaved.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-user")
        userSaved.shell.connectUpdatesStatusSsidTo = wifi.ssid
        userSaved.shell.listNetworksOutput = header + "5  ${wifi.ssid}  wpa2-psk\n"
        assertTrue(userSaved.joiner.joinCarWifiSilently(wifi, trackSessionEnd = true) is CarWifiLink.JoinResult.Joined)
        assertFalse("用户已保存的同名网络不得登记会话末清理", userSaved.joiner.usesOwnedNetworkCleanup())
        assertTrue(userSaved.logs.none { it.contains("已登记会话末按 netId 清除") })
    }

    @Test
    fun j13_promptForgetSavedNetworkIfAnyDirectAndUncalledInProduction() {
        val ssid = "SavedCar-AP"
        val harness = Harness()
        harness.shell.listNetworksOutput =
            "Network Id      SSID      Security type\n" +
            "3               $ssid          wpa2-psk\n" +
            "8               $ssid          wpa3-sae\n"
        harness.dialogAnswers.addLast(true)

        harness.joiner.promptForgetSavedNetworkIfAny(ssid)

        val forgetCmds =
            harness.trace
                .filterIsInstance<Trace.ShellExec>()
                .filter { it.command.startsWith("cmd wifi forget-network") }
                .map { it.command }
        assertEquals(listOf("cmd wifi forget-network 3", "cmd wifi forget-network 8"), forgetCmds)
        assertTrue(harness.logs.contains("WIFI: 已按用户选择清除系统级保存的热点 \"$ssid\"（netId=3 ok=true）"))
        assertTrue(harness.logs.contains("WIFI: 已按用户选择清除系统级保存的热点 \"$ssid\"（netId=8 ok=true）"))

        // 同一进程同一 SSID 第二次调用：单次去重，不再查询或弹窗
        harness.trace.clear()
        harness.joiner.promptForgetSavedNetworkIfAny(ssid)
        assertTrue(harness.trace.isEmpty())

        // S 契约：生产主源码中 promptForgetSavedNetworkIfAny 只有定义，没有任何调用点
        val totalOccurrences =
            SourceTree.mainKotlinFiles.values.sumOf { file ->
                Regex("""\bpromptForgetSavedNetworkIfAny\s*\(""").findAll(KotlinSource.scan(file.readText()).code).count()
            }
        assertEquals("promptForgetSavedNetworkIfAny 必须保持未接入热路径（仅 1 处定义）", 1, totalOccurrences)
    }

    @Test
    fun j14_waitForWifiEnabledThreeDialogChoicesAndCumulativePolling() {
        // 1) 用户选 false
        val hFalse = Harness()
        hFalse.dialogAnswers.addLast(false)
        assertFalse(hFalse.joiner.waitForWifiEnabled())
        assertEquals(listOf("sc_cancelled_wifi_needed"), hFalse.phases)
        assertEquals(listOf("WIFI: 用户取消——自动加入中止（WiFi 未开启）"), hFalse.logs)

        // 2) 弹窗无人应答 null
        val hNull = Harness()
        hNull.dialogAnswers.addLast(null)
        assertFalse(hNull.joiner.waitForWifiEnabled())
        assertEquals(listOf("sc_wifi_off_needed"), hNull.phases)
        assertEquals(listOf("WIFI: 弹窗无人应答——自动加入中止（WiFi 未开启）"), hNull.logs)

        // 3) 用户选 true，60 * 2000ms = 120_000ms 累计等待超时
        val hTimeout = Harness()
        hTimeout.shell.statusEnabled = false
        hTimeout.dialogAnswers.addLast(true)
        assertFalse(hTimeout.joiner.waitForWifiEnabled())
        assertEquals(60, hTimeout.sleepCount)
        assertEquals(listOf("sc_waiting_wifi", "sc_wifi_off"), hTimeout.phases)
        assertEquals(listOf("sc_turn_on_wifi"), hTimeout.evaluatedHints)
        assertEquals("WIFI: 等待超时 WiFi 仍未开启——自动加入中止，请打开 WLAN 后重新连接", hTimeout.logs.last())

        // 4) 用户选 true，第 2 次 2000ms 轮询时打开了 WLAN
        val hEnabled = Harness()
        hEnabled.shell.statusEnabled = false
        hEnabled.dialogAnswers.addLast(true)
        hEnabled.onSleep = { _, count ->
            if (count == 2) hEnabled.shell.statusEnabled = true
        }
        assertTrue(hEnabled.joiner.waitForWifiEnabled())
        assertEquals(2, hEnabled.sleepCount)
        assertEquals(listOf("sc_waiting_wifi"), hEnabled.phases)
    }

    @Test
    fun j15_bindExistingCarWifiVerifiedVsCurrentAnd3000msWaitLoop() {
        val ssid = "CarHotspot"
        val net1 = WifiId("net-1")

        // 1) verifySsid = false 且 currentWifiNetwork 为 null：立即返回 null，不发通配 bindCurrentWifi
        val hNoCurrent = Harness()
        assertNull(hNoCurrent.joiner.bindExistingCarWifi(hNoCurrent.link, ssid, verifySsid = false))
        assertTrue(hNoCurrent.trace.filterIsInstance<Trace.BindCurrentWifi>().isEmpty())

        // 2) verifySsid = true 且无 verifiedNetwork：调用 bindCurrentWifi 并最多等待 3000ms（30 * 100ms），最终返回 currentNetwork
        val hPollTimeout = Harness()
        assertNull(hPollTimeout.joiner.bindExistingCarWifi(hPollTimeout.link, ssid, verifySsid = true))
        assertEquals(30, hPollTimeout.sleepCount)
        assertEquals(
            Trace.BindCurrentWifi(ssidHint = ssid, expectedSsid = ssid),
            hPollTimeout.trace.filterIsInstance<Trace.BindCurrentWifi>().single(),
        )

        // 3) bindCurrentWifi 异步在第 3 次 100ms 轮询后完成并设置 currentNetwork
        val hPollHit = Harness()
        var callback: ((WifiId?) -> Unit)? = null
        hPollHit.link.onBindCurrentWifi = { _, _, onResult ->
            callback = onResult
        }
        hPollHit.onSleep = { millis, count ->
            assertEquals(100L, millis)
            if (count == 3) {
                hPollHit.link.currentNetwork = net1
                callback?.invoke(net1)
            }
        }
        assertSame(net1, hPollHit.joiner.bindExistingCarWifi(hPollHit.link, ssid, verifySsid = true))
        assertEquals(3, hPollHit.sleepCount)
    }

    @Test
    fun j07_liveSsidShellStatusQuoteAndLogHelpers() {
        val harness = Harness()

        // 1) API SSID 优先于 shell SSID；API 为空/空白时才回退到 shell status
        harness.link.apiSsid = "Api-CarHotspot"
        harness.shell.statusSsid = "Shell-CarHotspot"
        assertEquals("Api-CarHotspot", harness.joiner.liveWifiSsid())
        assertEquals(0, harness.trace.filterIsInstance<Trace.ShellExec>().size)

        harness.link.apiSsid = "   "
        assertEquals("Shell-CarHotspot", harness.joiner.liveWifiSsid())
        assertEquals(1, harness.trace.filterIsInstance<Trace.ShellExec>().size)

        // 2) shellWifiStatus 失败时回退为 (enabled=true, ssid=null)
        harness.link.apiSsid = null
        harness.shell.statusExitCode = 1
        assertEquals(true to null, harness.joiner.shellWifiStatus())
        assertFalse(harness.joiner.shellWifiDisabled())
        assertNull(harness.joiner.liveWifiSsid())
        assertNull(harness.joiner.liveWifiMatches("Shell-CarHotspot"))

        // 3) shellWifiStatus 正常解析 disabled 与 connected to "..."
        harness.shell.statusExitCode = 0
        harness.shell.statusEnabled = false
        assertTrue(harness.joiner.shellWifiDisabled())
        harness.shell.statusEnabled = true
        harness.shell.statusSsid = "CarPlay-AP"
        assertEquals(true, harness.joiner.liveWifiMatches("\"CarPlay-AP\""))
        assertEquals(false, harness.joiner.liveWifiMatches("Other-AP"))

        // 4) wifiForLog 不泄露原始 SSID；shellQuote 单引号转义
        assertEquals("WiFi（SSID 已读取）", harness.joiner.wifiForLog("Secret\"SSID"))
        assertEquals("WiFi（SSID 不可读）", harness.joiner.wifiForLog(null))
        assertEquals("WiFi（未连接）", harness.joiner.wifiForLog("  ", "未连接"))
        assertEquals("'a'\\''b c'", harness.joiner.shellQuote("a'b c"))
    }

    @Test
    fun s01_s02_sourceWiringAndNoVehicleWordsOrForbiddenDependencies() {
        val controllerCode = SourceTree.scan("SessionController.kt").code
        val joinerCode = SourceTree.scan("net/CarWifiJoiner.kt").code

        assertEquals(
            "SessionController 必须只构造一次长生命周期 CarWifiJoiner",
            1,
            Regex("""\bCarWifiJoiner<Network,\s*WifiNetworkToken<Network>>\(""").findAll(controllerCode).count(),
        )

        // 8 个同名薄转发保留在 SessionController
        val expectedForwarders =
            listOf(
                "carWifiJoiner.autoJoinCarWifi(",
                "carWifiJoiner.joinCarWifi(wifi, shellReady)",
                "carWifiJoiner.bindExistingCarWifi(connector, ssid, verifySsid)",
                "carWifiJoiner.promptSpecifierFailed(wifi, shellReady, isCancelled)",
                "carWifiJoiner.liveWifiSsid()",
                "carWifiJoiner.wifiForLog(ssid, unknown)",
                "carWifiJoiner.liveWifiMatches(ssid)",
                "carWifiJoiner.shellQuote(s)",
            )
        expectedForwarders.forEach { call ->
            assertTrue("SessionController 必须包含转发调用 $call", controllerCode.contains(call))
        }

        // 15 个内部实现函数已迁入 CarWifiJoiner，SessionController 不保留算法副本
        val movedInternalFunctions =
            listOf(
                "joinCarWifiSilently",
                "joinCarWifiSilentlyLocked",
                "ensureWifiEnabledSilently",
                "waitForCarSsid",
                "joinCarWifiSpecifier",
                "specifierQuickFallback",
                "specifierDeepFallback",
                "promptForgetSavedNetworkIfAny",
                "savedNetworkIds",
                "waitForWifiEnabled",
                "manualJoinCarWifi",
                "legacyJoinCarWifi",
                "shellWifiStatus",
                "shellWifiDisabled",
            )
        movedInternalFunctions.forEach { fn ->
            assertFalse("SessionController 不得残留 $fn 的重复定义", controllerCode.contains("fun $fn("))
            assertTrue("CarWifiJoiner 必须定义 $fn", joinerCode.contains("fun $fn("))
        }

        // 2c-3 端点网络分派函数已迁入 CarWifiJoiner；上层绑定/弹窗/清理仍留在 SessionController
        val movedEndpointFunctions =
            listOf(
                "joinAccessoryWifi",
                "bindHandoffWifi",
                "confirmCurrentWifiThenContinue",
                "joinKnownWifiManually",
                "waitForKnownWifiThenContinue",
                "waitForManualWifiThenContinue",
            )
        movedEndpointFunctions.forEach { fn ->
            assertFalse("SessionController 不得残留 $fn 的重复定义", controllerCode.contains("fun $fn("))
            assertTrue("CarWifiJoiner 必须定义 $fn", joinerCode.contains("fun $fn("))
        }

        val retainedInController =
            listOf(
                "onWifiCredentials",
                "verifiedWifiNetworkFor",
                "bindCarWifiAndRegister",
                "cleanupShellFallbackNetwork",
                "askWifiJoinChoice",
                "openWlanSettings",
                "copyHotspotPsk",
            )
        retainedInController.forEach { fn ->
            assertTrue("SessionController 必须保留 $fn", controllerCode.contains("fun $fn("))
        }

        // CarWifiJoiner 禁止直接依赖上层或 Android 静态阻塞设施
        val forbiddenInJoiner =
            listOf(
                "SessionController",
                "SessionUiPort",
                "AttemptScope",
                "InternetNetwork",
                "InternetNetworkPrefs",
                "InternetNetworkPolicy",
                "ShizukuGate",
                "SystemClock",
                "Thread.sleep",
            )
        forbiddenInJoiner.forEach { token ->
            assertFalse(
                "CarWifiJoiner 不得直接引用 $token",
                Regex("""\b${Regex.escape(token)}\b""").containsMatchIn(joinerCode),
            )
        }

        val vehicleWords =
            setOf(
                "passat",
                "audi",
                "honda",
                "cadillac",
                "diplay",
                "winplay",
                "macplay",
                "chery",
                "arrizo",
                "mib3",
                "id7",
                "vw",
                "cinemo",
            )
        val hits = KotlinSource.identifierWords(joinerCode) intersect vehicleWords
        assertTrue("CarWifiJoiner 标识符不得含车型词：$hits", hits.isEmpty())
    }

    @Test
    fun j16_cancellationLayeringCallerPredicateVsGlobalConnectCancelled() {
        val wifi = wifiConfig()
        val harness = Harness()
        harness.globalCancelled = false
        var callerCancelled = true

        // caller isCancelled=true 而 globalCancelled=false 时：
        // legacy / promptSpecifierFailed 在 askChoice 前即短路返回；
        // waitForWifiEnabled 把 caller isCancelled 传给 askChoice（broker 入口立即判过期返回 null），随后在 when(open) 前直接返回 false；
        // manualJoin 在首次 sleep 前立即返回，全程 0 次 sleep。
        harness.joiner.legacyJoinCarWifi(wifi, shellReady = true, isCancelled = { callerCancelled })
        harness.joiner.promptSpecifierFailed(wifi, shellReady = true, isCancelled = { callerCancelled })
        assertTrue(harness.trace.filterIsInstance<Trace.Ask>().isEmpty())

        assertFalse(harness.joiner.waitForWifiEnabled(isCancelled = { callerCancelled }))
        val wifiOffAsk = harness.trace.filterIsInstance<Trace.Ask>().single()
        assertTrue("waitForWifiEnabled 必须把 caller isCancelled 透传给 askChoice", wifiOffAsk.cancelledAtEntry)
        assertFalse("取消时不得落入 null 分支写 sc_wifi_off_needed", harness.phases.contains("sc_wifi_off_needed"))

        val asksBeforeManual = harness.trace.count { it is Trace.Ask }
        harness.joiner.manualJoinCarWifi(wifi, isCancelled = { callerCancelled })
        assertEquals(0, harness.sleepCount)

        // manualJoin 在第 1 次 sleep 期间 caller 失效（globalCancelled 仍为 false）：睡后立即返回，不触发 bindVerifiedCarWifi
        callerCancelled = false
        harness.shell.statusSsid = wifi.ssid
        harness.onSleep = { _, _ -> callerCancelled = true }
        harness.joiner.manualJoinCarWifi(wifi, isCancelled = { callerCancelled })
        assertEquals(1, harness.sleepCount)
        assertTrue(harness.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
        assertEquals("manualJoin 不得新增确认弹窗", asksBeforeManual, harness.trace.count { it is Trace.Ask })
    }

    @Test
    fun j18_endpointDispatchCoversAllEightActionsAndPreservesWaitReleases() {
        val wifi = wifiConfig()
        val net = WifiId("net-endpoint")

        // IGNORE：非当前轮次直接忽略并释放交接，不发起任何网络动作
        val hIgnore = Harness()
        val ignore = hIgnore.handoff().apply { targetCurrent = false }
        ignore.dispatch(ignore.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi))
        assertEquals(1, ignore.releases.size)
        assertTrue(ignore.results.isEmpty())
        assertTrue(hIgnore.logs.contains("WIFI: 旧轮次/非目标端点的网络动作已忽略"))

        // WAIT：没有可验证归属时保持等待并释放交接
        val hWait = Harness()
        val wait = hWait.handoff()
        wait.dispatch(wait.request(CarWifiHandoffSource.NONE, wifi.ssid))
        assertEquals(1, wait.releases.size)
        assertTrue(wait.results.isEmpty())
        assertTrue(hWait.logs.contains("WIFI: 没有可验证的网络归属——保持等待，不绑定任意 Wi-Fi"))

        // JOIN_ACCESSORY -> 复用 joinAccessoryWifi 的后台名与续体
        val hJoinAccessory = Harness()
        hJoinAccessory.dialogAnswers.addLast(null)
        hJoinAccessory.link.nextJoinResult = CarWifiLink.JoinResult.Joined(net)
        val joinAccessory = hJoinAccessory.handoff()
        joinAccessory.dispatch(joinAccessory.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi))
        assertEquals(listOf("wifi-join-on-endpoint"), hJoinAccessory.backgroundNames())
        assertEquals(listOf(true), joinAccessory.results)

        // JOIN_CACHED -> 只对 KNOWN_SSID 的缓存走缓存加入
        val hJoinCached = Harness()
        hJoinCached.link.nextJoinResult = CarWifiLink.JoinResult.Joined(net)
        val joinCached = hJoinCached.handoff()
        joinCached.dispatch(
            joinCached.request(
                CarWifiHandoffSource.KNOWN_SSID,
                wifi.ssid,
                cachedWifi = wifi,
            ),
        )
        assertEquals(listOf("wifi-join-on-endpoint"), hJoinCached.backgroundNames())
        assertEquals(listOf(true), joinCached.results)
        assertTrue(hJoinCached.logs.any { it.startsWith("WIFI: 交接决策=JOIN_CACHED 来源=KNOWN_SSID") })

        // ACCESSORY/CURRENT_NETWORK 即使误带缓存也不得进入 JOIN_CACHED
        val hAccessoryWithCache = Harness()
        hAccessoryWithCache.link.nextJoinResult = CarWifiLink.JoinResult.Joined(net)
        val accessoryWithCache = hAccessoryWithCache.handoff()
        accessoryWithCache.dispatch(
            accessoryWithCache.request(
                CarWifiHandoffSource.ACCESSORY,
                wifi.ssid,
                accessoryWifi = wifi,
                cachedWifi = wifi,
            ),
        )
        assertTrue(
            "缓存只对 KNOWN_SSID 生效",
            hAccessoryWithCache.logs.none { it.contains("交接决策=JOIN_CACHED") },
        )

        // BIND_KNOWN -> 绑定已核验的网络，后台名保持 wifi-bind-handoff
        val hBindKnown = Harness()
        hBindKnown.link.apiSsid = wifi.ssid
        hBindKnown.verifiedNetworkBySsid[wifi.ssid] = net
        val bindKnown = hBindKnown.handoff()
        bindKnown.dispatch(bindKnown.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid))
        assertEquals(listOf("wifi-bind-handoff"), hBindKnown.backgroundNames())
        assertEquals(listOf(true), bindKnown.results)
        assertEquals(wifi.ssid, hBindKnown.state.boundCarSsid)

        // BIND_CURRENT -> 使用上层提供的已验证句柄，并保留 requiredCurrent
        val hBindCurrent = Harness()
        hBindCurrent.link.currentNetwork = net
        val bindCurrent = hBindCurrent.handoff().apply { freshInvite = true }
        bindCurrent.dispatch(
            bindCurrent.request(
                CarWifiHandoffSource.CURRENT_NETWORK,
                wifi.ssid,
                verifiedCurrentNetwork = net,
                requireCurrentBinding = true,
            ),
        )
        assertEquals(listOf("wifi-bind-handoff"), hBindCurrent.backgroundNames())
        assertEquals(listOf(true), bindCurrent.results)
        assertTrue(
            hBindCurrent.trace
                .filterIsInstance<Trace.BindVerifiedAndRegister>()
                .single()
                .requiredCurrent == net,
        )
        assertTrue(
            "invite callback must not be needed when networkToBind is present",
            hBindCurrent.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().size == 1,
        )

        // ASK_CONFIRM_CURRENT -> 后台确认流程；选 false 时不绑定，转入已知网等待
        val hAskConfirm = Harness()
        hAskConfirm.link.currentNetwork = net
        hAskConfirm.link.existingWifi = true
        hAskConfirm.link.apiSsid = null
        hAskConfirm.link.uniqueWifiNetwork = null
        hAskConfirm.dialogAnswers.addLast(false)
        val askConfirm =
            hAskConfirm.handoff().apply {
                freshInvite = false
            }
        askConfirm.dispatch(askConfirm.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid))
        assertEquals(listOf("wifi-confirm-current"), hAskConfirm.backgroundNames())
        assertEquals(listOf(false), askConfirm.results)
        assertTrue(hAskConfirm.trace.filterIsInstance<Trace.OpenWlanSettings>().isNotEmpty())

        // ASK_JOIN_KNOWN -> 已知 SSID 手动加入流程，后台名 wifi-manual-known
        val hAskKnown = Harness()
        hAskKnown.dialogAnswers.addLast(null)
        hAskKnown.link.apiSsid = "Office-WiFi"
        val askKnown = hAskKnown.handoff()
        askKnown.dispatch(askKnown.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid))
        assertEquals(listOf("wifi-manual-known"), hAskKnown.backgroundNames())
        assertEquals(listOf(false), askKnown.results)
    }

    @Test
    fun j18_endpointCacheFailureRealtimeRetryClearsOnceAndDoesNotRecurseIntoJoinCached() {
        val wifi = wifiConfig()
        val h = Harness()
        h.link.apiSsid = "Office-WiFi"
        h.dialogAnswers.addLast(null)
        h.link.nextJoinResult = CarWifiLink.JoinResult.Unavailable
        val handoff = h.handoff()

        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.KNOWN_SSID,
                wifi.ssid,
                cachedWifi = wifi,
            ),
        )

        assertEquals("缓存失败且 scope active 才清一次缓存", 1, handoff.clears.size)
        assertEquals(listOf(false), handoff.results)
        assertTrue(h.logs.contains("WIFI: 缓存热点凭据入网失败——已清除并回退=${WifiHandoffAction.ASK_JOIN_KNOWN}"))
        assertEquals("重判不得再次进入 JOIN_CACHED", 1, h.backgroundNames().count { it == "wifi-join-on-endpoint" })
    }

    @Test
    fun j19_confirmCurrentTokenChangesThreeTimesAndReasksWithoutBindingWrongNetwork() {
        val wifi = wifiConfig()
        val netA = WifiId("net-A")
        val netB = WifiId("net-B")
        val netC = WifiId("net-C")
        val h = Harness()
        h.link.currentNetwork = netA
        h.link.apiSsid = null
        var step = 0
        h.onAskChoice = { _, _, _ ->
            step++
            h.link.currentNetwork =
                when (step) {
                    1 -> netB
                    2 -> netC
                    else -> netA
                }
            true
        }
        h.link.existingWifi = true
        h.link.uniqueWifiNetwork = null
        h.shell.statusSsid = wifi.ssid
        val handoff = h.handoff()
        handoff.targetCurrent = true
        handoff.scopeActive = true

        handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid))

        assertEquals("连续换网会在至多三次尝试内重新提示", 3, step)
        assertEquals("三次令牌都对不上时不得绑定任意网络", listOf(false), handoff.results)
        assertTrue(
            h.logs.count { it.contains("用户确认期间当前网络已变化——重新提示") } >= 2,
        )
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
    }

    @Test
    fun j20_knownWifiWaitEightSecondUnknownConfirmationAnd120SecondTimeout() {
        val wifi = wifiConfig()
        val h = Harness()
        h.shell.statusSsid = null
        h.link.apiSsid = null
        h.dialogAnswers.addLast(null)
        val handoff = h.handoff()
        handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid))

        assertEquals("8 秒未知确认必须先发生一次", 1, h.trace.filterIsInstance<Trace.Ask>().size)
        assertEquals("确认无人应答后立即失败，不继续硬等", listOf(false), handoff.results)
        assertTrue(h.sleepCount == 0)

        val hTimeout = Harness()
        hTimeout.shell.statusSsid = null
        hTimeout.link.apiSsid = null
        hTimeout.dialogAnswers.addLast(false)
        val knownTimeout = hTimeout.handoff()
        knownTimeout.dispatch(knownTimeout.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid))
        assertEquals(120, hTimeout.sleepCount)
        assertEquals(listOf(false), knownTimeout.results)
        assertTrue(hTimeout.logs.last().contains("等待超时——继续等待车机邀请或晚到端点"))
        assertTrue(
            "未知网络先确认，选 false 后继续等待并再次给确认机会",
            hTimeout.trace.filterIsInstance<Trace.Ask>().size >= 1,
        )
    }

    @Test
    fun j20_lateEndpointDuringKnownWaitReplacesAndSuppressesOldBinding() {
        val wifi = wifiConfig()
        val h = Harness()
        h.link.apiSsid = "Office-WiFi"
        h.shell.statusSsid = "Office-WiFi"
        var duringCalls = 0
        var timeoutCalls = 0
        val pending =
            object : CarWifiPendingEndpointPort {
                override fun tryContinueDuringWait(onClaimed: () -> Unit): Boolean {
                    duringCalls++
                    return false
                }

                override fun tryContinueBeforeTimeout(onClaimed: () -> Unit): Boolean {
                    timeoutCalls++
                    onClaimed()
                    return true
                }
            }
        var completed = false
        h.joiner.waitForKnownWifiThenContinue(wifi.ssid, "endpoint", pending, { false }) { completed = true }

        assertTrue("等待期间必须逐轮检查晚到端点", duringCalls > 0)
        assertEquals("超时前最后检查晚到端点一次", 1, timeoutCalls)
        assertFalse("晚到端点接替后不得再回调旧等待完成", completed)
        assertTrue(
            "晚到端点接替后旧等待不得继续绑定",
            h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty(),
        )
        assertEquals(
            "晚到端点接替日志必须只输出一次",
            1,
            h.logs.count { it.contains("手动入网超时前收到完整 0x4301——直接接替本轮连接") },
        )
    }

    @Test
    fun j20_manualWaitUses45SecondsAndStrictlyGreaterThanFiveSecondBoundary() {
        val wifi = wifiConfig()
        val h = Harness()
        h.link.apiSsid = "Other-WiFi"
        h.link.existingWifi = true
        h.shell.statusSsid = "Other-WiFi"
        var bound = true
        h.joiner.waitForManualWifiThenContinue(wifi, { false }) { bound = it }

        assertEquals(45, h.sleepCount)
        assertFalse(bound)
        assertTrue(h.logs.any { it.contains("等待用户在系统 WLAN 中加入车机热点") })
        assertTrue(h.logs.last().contains("等待车机热点超时"))
    }

    @Test
    fun j20_staleCallerCannotBindOldNetworkAfterScopeInvalidation() {
        val wifi = wifiConfig()
        val h = Harness()
        h.link.apiSsid = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-old")
        h.link.existingWifi = true
        h.link.uniqueWifiNetwork = null
        h.link.currentNetwork = null
        h.state.boundCarSsid = null
        val handoff = h.handoff()
        h.dialogAnswers.addLast(true)
        handoff.beginOfStep = { handoff.handoffCancelled = true }

        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.ACCESSORY,
                wifi.ssid,
                accessoryWifi = wifi,
            ),
        )

        assertTrue("旧 caller 失效后不得绑定旧端点网络", h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
        assertEquals("旧 caller 失效必须显式回报 false", listOf(false), handoff.results)
    }

    @Test
    fun p3_productionAdapterWiringIsPinnedToInternetNetworkPolicy() {
        val bodies = carWifiJoinerAdapterBodies()
        val effective = bodies.getValue("effectivePreference")
        assertEquals(
            "effectivePreference 必须读取会话冻结的有效模式而非重新按 live shizukuReady 评估 AUTO",
            1,
            Regex("""preferredEffectiveInternetNetwork\(\)\.toCarWifiPreference\(\)""")
                .findAll(effective)
                .count(),
        )
        assertFalse(
            "effectivePreference 不得直接按 live shizukuReady 重新解析 AUTO",
            effective.contains("InternetNetworkPolicy.effective("),
        )
        val controllerCode = SourceTree.scan("SessionController.kt").code
        assertTrue(
            "SessionController 必须通过 SessionInternetSnapshotStore 在会话开始时冻结 AUTO 解析",
            controllerCode.contains("SessionInternetSnapshotStore("),
        )
        assertTrue(
            "会话开始必须以 diagnostic attempt 为 token 冻结偏好与实验开关",
            Regex("""token\s*=\s*diagnosticAttempt""").containsMatchIn(controllerCode) &&
                controllerCode.contains("temporaryWifiJoinEnabled = temporaryWifiJoinAtStart"),
        )
        assertTrue(
            "teardown 必须按 session token 清除快照而非无条件清空",
            controllerCode.contains("clearSessionInternetSnapshotState(attempt)") &&
                controllerCode.contains("clearForSession(") &&
                controllerCode.contains("sessionInternetSnapshotStore.clearCurrent()"),
        )
        val useTemporary = bodies.getValue("useTemporarySilentWifi")
        assertTrue(
            "临时入网闭包必须使用会话冻结的开关而非 live runtime",
            useTemporary.contains("temporaryWifiJoinEnabledForSession()") &&
                !useTemporary.contains("CompatibilityPrefs.temporaryWifiJoinRuntime"),
        )
        val useSystem = bodies.getValue("useSystemWifi")
        assertTrue(
            "useSystemWifi 必须使用冻结策略位并保留实时 Shizuku 能力门控",
            useSystem.contains("shizukuReady &&") &&
                Regex(
                    """InternetNetworkPolicy\.useSystemWifi\(\s*preference\.toInternetNetwork\(\),\s*sessionPolicyShizukuReady\(\),\s*\)""",
                ).containsMatchIn(useSystem),
        )
        val allowExisting = bodies.getValue("allowExistingSystemWifi")
        assertTrue(
            "allowExistingSystemWifi 必须使用冻结策略位",
            Regex(
                """InternetNetworkPolicy\.allowExistingSystemWifi\(\s*preference\.toInternetNetwork\(\),\s*sessionPolicyShizukuReady\(\),\s*\)""",
            ).containsMatchIn(allowExisting),
        )
        assertFalse("allowExistingSystemWifi 不应使用 live Shizuku 值重新判定", allowExisting.contains("shizukuReady"))
        val allowFallback = bodies.getValue("allowSystemFallback")
        assertTrue(
            "allowSystemFallback 必须使用冻结策略位并保留实时 Shizuku 能力门控",
            allowFallback.contains("shizukuReady &&") &&
                Regex(
                    """InternetNetworkPolicy\.allowSystemFallback\(\s*preference\.toInternetNetwork\(\),\s*sessionPolicyShizukuReady\(\),\s*\)""",
                ).containsMatchIn(allowFallback),
        )
        listOf(useSystem, allowExisting, allowFallback).forEach { body ->
            assertFalse(
                "生产闭包不得再用 Shizuku 状态重新解析 AUTO",
                body.contains("InternetNetworkPolicy.effective("),
            )
            assertFalse(
                "不得绕过 InternetNetworkPolicy 直接按 PHONE/CAR 手写入网策略",
                body.contains("preference == CarWifiInternetPreference.CAR"),
            )
        }
    }

    private fun carWifiJoinerAdapterBodies(): Map<String, String> {
        val code = SourceTree.scan("SessionController.kt").code
        val property = code.indexOf("private val carWifiJoiner =")
        check(property >= 0) { "找不到 CarWifiJoiner 生产装配" }
        val constructor = code.indexOf("CarWifiJoiner<", property)
        check(constructor > property) { "找不到 CarWifiJoiner 构造调用" }
        var depth = 0
        var index = code.indexOf('(', constructor)
        check(index > constructor) { "找不到 CarWifiJoiner 参数表" }
        var end = -1
        while (index < code.length) {
            when (code[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        end = index + 1
                        break
                    }
                }
            }
            index++
        }
        check(end > 0) { "CarWifiJoiner 生产装配没有闭合" }
        val wiring = code.substring(property, end)
        val adapters =
            listOf(
                "effectivePreference",
                "useSystemWifi",
                "allowExistingSystemWifi",
                "allowSystemFallback",
                "bindVerifiedAndRegister",
                "useTemporarySilentWifi",
            )
        val starts = adapters.map { adapter -> adapter to wiring.indexOf("$adapter = {") }
        starts.forEach { (adapter, at) -> check(at >= 0) { "找不到 $adapter 生产适配器" } }
        check(starts.zipWithNext().all { (left, right) -> left.second < right.second }) {
            "生产适配器顺序不符合接线契约"
        }
        return starts
            .mapIndexed { i, (adapter, from) ->
                val to = starts.getOrNull(i + 1)?.second ?: wiring.length
                adapter to wiring.substring(from, to)
            }.toMap()
    }

    @Test
    fun p3_deadControllerBindVerifiedCarWifiIsRemovedAndJoinerHasSingleImplementation() {
        val controllerCode = SourceTree.scan("SessionController.kt").code
        val joinerCode = SourceTree.scan("net/CarWifiJoiner.kt").code
        assertFalse("SessionController 不得残留无调用点的 bindVerifiedCarWifi", controllerCode.contains("fun bindVerifiedCarWifi("))
        assertEquals(
            "joiner 必须只有一份 bindVerifiedCarWifi 实现",
            1,
            Regex("""fun bindVerifiedCarWifi\(""").findAll(joinerCode).count(),
        )
    }

    @Test
    fun c23_productionHandoffUsesStrictEndpointLookupAndStaleGate() {
        val controllerCode = SourceTree.scan("SessionController.kt").code
        val joinerCode = SourceTree.scan("net/CarWifiJoiner.kt").code
        assertTrue(
            "生产 handoff 必须使用端点严格查询：lookupEndpointState",
            controllerCode.contains("lookupEndpointState(targetBinding, endpoint)"),
        )
        assertTrue(
            "生产 handoff 必须把 stale 显式传给请求",
            controllerCode.contains("staleCachedCredentials = cachedLookup.stale"),
        )
        assertTrue(
            "生产 handoff 必须把 target binding 传给请求",
            controllerCode.contains("targetBinding = targetBinding"),
        )
        assertTrue(
            "生产 handoff 必须比较并记录端点指纹",
            controllerCode.contains("endpointChangedSinceBound(targetBinding, endpoint)") &&
                controllerCode.contains("endpointChanged = endpointChanged") &&
                controllerCode.contains("rememberBoundEndpoint(targetBinding, endpoint)"),
        )
        assertTrue(
            "实验关闭不得计算/传递 endpointChanged 或 endpointFingerprint",
            controllerCode.contains("experimentEnabled && cache.endpointChangedSinceBound") &&
                controllerCode.contains("if (experimentEnabled) cache.endpointFingerprint"),
        )
        assertTrue(
            "生产 handoff 必须通过可执行选择 seam",
            controllerCode.contains("resolveHandoffCacheLookup(") &&
                controllerCode.contains("experimentEnabled = CompatibilityPrefs.credentialIdentityRuntime"),
        )
        assertTrue(
            "旧 lookup 仍保留在 seam 的关闭分支",
            controllerCode.contains("legacyLookup = { wifiCredentialCache.lookup(targetBinding, endpoint.ssid) }"),
        )
        assertTrue(
            "policy 必须接收显式 stale，而不是仅依赖 cachedWifi=null",
            joinerCode.contains("staleCachedCredentials = request.staleCachedCredentials && cachedCredentials"),
        )

        // 生产决策层：即使调用方误传 cachedWifi，stale 也不能进入 JOIN_CACHED。
        val h = Harness()
        h.link.apiSsid = "Office-WiFi"
        val handoff = h.handoff()
        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.KNOWN_SSID,
                wifiConfig().ssid,
                cachedWifi = wifiConfig(),
                staleCachedCredentials = true,
            ),
        )
        assertTrue(h.logs.contains("WIFI: [身份] 缓存与本轮端点身份不符——忽略旧凭据"))
        assertTrue(h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().isEmpty())
        assertEquals(listOf(false), handoff.results)
    }

    @Test
    fun c23_dispatchNeverUsesCachedCredentialsWithoutVerifiedBinding() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val h = Harness()
        h.link.apiSsid = wifiConfig().ssid
        val handoff = h.handoff()
        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.KNOWN_SSID,
                wifiConfig().ssid,
                cachedWifi = wifiConfig(),
                targetBinding = "car-b",
            ),
        )
        assertTrue(
            "未验证 binding 时不得走 JOIN_CACHED",
            h.logs.none { it.contains("交接决策=JOIN_CACHED") },
        )
        assertTrue(h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().isEmpty())
    }

    @Test
    fun c23_endpointChangeForcesRejoinOnSilentSpecifierAndAccessoryShortcuts() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val old = WifiId("net-old")
        val fresh = WifiId("net-fresh")

        val silent = Harness()
        silent.state.boundCarSsid = wifi.ssid
        silent.link.currentNetwork = null
        silent.link.apiSsid = wifi.ssid
        silent.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        silent.shell.connectUpdatesStatusSsidTo = wifi.ssid
        silent.shell.onConnect = { silent.verifiedNetworkBySsid[wifi.ssid] = fresh }
        assertEquals(
            CarWifiLink.JoinResult.Joined(fresh),
            silent.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a", forceRejoin = true),
        )

        val specifier = Harness()
        specifier.state.boundCarSsid = wifi.ssid
        specifier.link.currentNetwork = old
        specifier.link.apiSsid = wifi.ssid
        specifier.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        specifier.link.nextJoinResult = CarWifiLink.JoinResult.Joined(fresh)
        assertEquals(
            CarWifiLink.JoinResult.Joined(fresh),
            specifier.joiner.joinCarWifiSpecifier(wifi, targetBinding = "car-a", forceRejoin = true),
        )
        assertEquals(1, specifier.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)

        val accessory = Harness()
        accessory.preference = CarWifiInternetPreference.PHONE
        accessory.state.boundCarSsid = wifi.ssid
        accessory.link.currentNetwork = old
        accessory.link.apiSsid = wifi.ssid
        accessory.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        accessory.link.nextJoinResult = CarWifiLink.JoinResult.Joined(fresh)
        val handoff = accessory.handoff()
        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.ACCESSORY,
                wifi.ssid,
                accessoryWifi = wifi.copy(observation = ReceiverObservation("car-a", 1, 1)),
                targetBinding = "car-a",
                endpointChanged = true,
            ),
        )
        assertEquals(listOf(true), handoff.results)
        assertEquals(1, accessory.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)
    }

    @Test
    fun c23_specifierQuickFallbackRejectsEndpointFingerprintChange() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2).copy(observation = ReceiverObservation("car-a", 1, 1))
        val netA = WifiId("net-a")
        val h = Harness()
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(netA)
        assertTrue(
            h.joiner.joinCarWifiSpecifier(
                wifi,
                targetBinding = "car-a",
                endpointFingerprint = "fp-old",
            ) is CarWifiLink.JoinResult.Joined,
        )
        h.link.apiSsid = wifi.ssid
        h.link.currentNetwork = netA
        h.state.boundCarSsid = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = netA
        h.link.onJoinCarPlayNetwork = { _, _, _, _, _, quick, deep, _, _ ->
            assertNull("endpoint fingerprint 变化时 quickFallback 不能复用旧 currentNetwork", quick?.invoke())
            assertNull("quick 返回 null 后 deepFallback 也不得按旧 same Network 成功", deep?.invoke())
            CarWifiLink.JoinResult.Unavailable
        }

        assertEquals(
            CarWifiLink.JoinResult.Unavailable,
            h.joiner.joinCarWifiSpecifier(
                wifi,
                allowExistingSystemWifi = false,
                targetBinding = "car-a",
                endpointFingerprint = "fp-new",
            ),
        )
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedNetwork>().isEmpty())
    }

    @Test
    fun c23_specifierQuickAndDeepFallbackRespectForceRejoin() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2).copy(observation = ReceiverObservation("car-a", 1, 1))
        val old = WifiId("net-old")
        val h = Harness()
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(old)
        assertTrue(
            h.joiner.joinCarWifiSpecifier(
                wifi,
                targetBinding = "car-a",
                endpointFingerprint = "fp-same",
            ) is CarWifiLink.JoinResult.Joined,
        )
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = old
        h.link.apiSsid = wifi.ssid
        h.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        h.verifiedNetworkBySsid[wifi.ssid] = old
        h.link.onJoinCarPlayNetwork = { _, _, _, _, _, quick, deep, _, _ ->
            assertNull("forceRejoin 时 quickFallback 必须返回 null", quick?.invoke())
            assertNull("forceRejoin 时 deepFallback 必须返回 null", deep?.invoke())
            CarWifiLink.JoinResult.Unavailable
        }

        assertEquals(
            CarWifiLink.JoinResult.Unavailable,
            h.joiner.joinCarWifiSpecifier(
                wifi,
                allowExistingSystemWifi = false,
                allowSystemFallback = true,
                targetBinding = "car-a",
                forceRejoin = true,
                endpointFingerprint = "fp-same",
            ),
        )
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedNetwork>().isEmpty())
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
    }

    @Test
    fun c23_autoJoinManualSuccessReportsTrueWithExperimentOff() {
        val wifi = wifiConfig()
        val net = WifiId("net-manual")
        val h = Harness()
        CompatibilityPrefs.credentialIdentityRuntime = false
        h.preference = CarWifiInternetPreference.CAR
        h.link.apiSsid = "Other-WiFi"
        h.shell.statusSsid = "Other-WiFi"
        h.dialogAnswers.addLast(false)
        h.verifiedNetworkBySsid[wifi.ssid] = net
        h.shell.connectNetworkExitCode = 9
        h.onSleep = { _, _ ->
            h.link.apiSsid = wifi.ssid
            h.shell.statusSsid = wifi.ssid
        }

        var result = false
        h.joiner.autoJoinCarWifi(wifi, onResult = { result = it })
        assertTrue("manual 成功后本轮必须 onResult(true)，logs=${h.logs}", result)
    }

    @Test
    fun c23_autoJoinLegacySuccessReportsTrueWithExperimentOff() {
        val wifi = wifiConfig(securityType = 1)
        val net = WifiId("net-legacy")
        val h = Harness()
        CompatibilityPrefs.credentialIdentityRuntime = false
        h.preference = CarWifiInternetPreference.CAR
        h.link.apiSsid = "Other-WiFi"
        h.shell.statusSsid = "Other-WiFi"
        h.dialogAnswers.addLast(true)
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var connects = 0
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                connects++
                if (connects == 1) {
                    CarWifiShellResult(9, "")
                } else {
                    h.shell.statusSsid = wifi.ssid
                    h.link.apiSsid = wifi.ssid
                    CarWifiShellResult(0, "")
                }
            } else {
                null
            }
        }
        h.link.nextJoinResult = CarWifiLink.JoinResult.Unsupported

        var result = false
        h.joiner.autoJoinCarWifi(wifi, onResult = { result = it })
        assertTrue("legacy 成功后本轮必须 onResult(true)，实际 connects=$connects logs=${h.logs}", result)
    }

    @Test
    fun c23_autoJoinForceWithoutHistoryRejectsQuickAndDeepOldNetwork() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val old = WifiId("net-old")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.link.apiSsid = wifi.ssid
        h.link.currentNetwork = old
        h.verifiedNetworkBySsid[wifi.ssid] = old
        h.link.onJoinCarPlayNetwork = { _, _, _, _, _, quick, deep, _, _ ->
            assertNull("无历史 force 轮次 quick 必须拒绝旧 Network", quick?.invoke())
            assertNull("无历史 force 轮次 deep 必须拒绝旧 Network", deep?.invoke())
            CarWifiLink.JoinResult.Unavailable
        }
        h.dialogAnswers.addLast(null)

        var result = true
        h.joiner.autoJoinCarWifi(
            wifi,
            forceRejoin = true,
            endpointFingerprint = "fp-new",
            onResult = { result = it },
        )
        assertFalse(result)
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
    }

    @Test
    fun c23_autoJoinPromptRetrySuccessReportsTrue() {
        val wifi = wifiConfig()
        val net = WifiId("net-retry")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.dialogAnswers.addLast(true)
        var attempts = 0
        h.link.onJoinCarPlayNetwork = { _, _, _, _, _, _, _, _, _ ->
            attempts++
            if (attempts == 1) CarWifiLink.JoinResult.Unavailable else CarWifiLink.JoinResult.Joined(net)
        }

        var result = false
        h.joiner.autoJoinCarWifi(wifi, onResult = { result = it })
        assertTrue("retry 成功后本轮必须 onResult(true)", result)
        assertEquals(2, attempts)
    }

    @Test
    fun c23_autoJoinConflictFailureReturnsFalseDespiteOldBoundState() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val newCreds = wifiConfig(passphrase = syntheticWifiFixture("new"), channel = 149, securityType = 3)
        val old = WifiId("net-old")
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = old
        h.link.apiSsid = wifi.ssid
        h.link.liveIdentity = LiveWifiIdentity(setOf(4), 149)
        h.shell.connectNetworkExitCode = 9
        h.link.nextJoinResult = CarWifiLink.JoinResult.Unavailable
        h.dialogAnswers.addLast(null)

        var result = true
        h.joiner.autoJoinCarWifi(
            newCreds,
            targetBinding = "car-b",
            forceRejoin = true,
            endpointFingerprint = "fp-new",
            onResult = { result = it },
        )
        assertFalse("旧 bound 状态不得让本轮冲突失败变成 true", result)
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
    }

    @Test
    fun c23_rejoinProofUsesNetworkValueEqualityNotReference() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.link.currentNetwork = WifiId("same-net")
        h.shell.statusSsid = wifi.ssid
        h.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("same-net")

        assertEquals(
            "同一 netId 的不同 Network 实例仍是旧关联",
            CarWifiLink.JoinResult.Unavailable,
            h.joiner.joinCarWifiSilently(
                wifi,
                targetBinding = "car-a",
                forceRejoin = true,
            ),
        )

        val noBound = Harness()
        noBound.preference = CarWifiInternetPreference.CAR
        noBound.link.currentNetwork = null
        noBound.shell.statusSsid = wifi.ssid
        noBound.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        noBound.verifiedNetworkBySsid[wifi.ssid] = WifiId("old-verified")
        assertEquals(
            "beforeBound 为空但 beforeVerified 仍是旧句柄时必须拒绝",
            CarWifiLink.JoinResult.Unavailable,
            noBound.joiner.joinCarWifiSilently(
                wifi,
                targetBinding = "car-a",
                forceRejoin = true,
            ),
        )
    }

    @Test
    fun c23_forceRejoinRequiresProofOfNewNetworkHandle() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val old = WifiId("net-old")
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = old
        h.shell.statusSsid = wifi.ssid
        h.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        h.verifiedNetworkBySsid[wifi.ssid] = old

        assertEquals(
            CarWifiLink.JoinResult.Unavailable,
            h.joiner.joinCarWifiSilently(
                wifi,
                targetBinding = "car-a",
                forceRejoin = true,
                endpointFingerprint = "fp-new",
            ),
        )
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
        assertTrue(h.logs.any { it.contains("无法证明本轮已关联到新网络") })
    }

    @Test
    fun c23_silentConflictFailureIsNotReboundByLiveSsidFallback() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val old = WifiId("net-old")
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.shellReady = true
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = old
        h.link.apiSsid = wifi.ssid
        h.link.liveIdentity = LiveWifiIdentity(setOf(4), 149)
        h.shell.connectNetworkExitCode = 9
        h.verifiedNetworkBySsid[wifi.ssid] = old

        assertEquals(
            CarWifiLink.JoinResult.Unavailable,
            h.joiner.joinCarWifi(wifi, shellReady = true, targetBinding = "car-a"),
        )
        assertTrue(
            "静默冲突失败后 caller 不得再绑定旧 currentNetwork",
            h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty(),
        )
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedNetwork>().isEmpty())
    }

    @Test
    fun c23_endpointFingerprintIdentityChangeForcesRejoinOnAllBoundShortcuts() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val netA = WifiId("net-a")
        val netB = WifiId("net-b")

        // silent: 先以 fp-old 成功绑定，再以同 binding/SSID/security/channel/password 但 fp-new 进入。
        val silent = Harness()
        silent.link.apiSsid = wifi.ssid
        silent.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        silent.shell.connectUpdatesStatusSsidTo = wifi.ssid
        var silentVerified = netA
        silent.shell.onConnect = { silent.verifiedNetworkBySsid[wifi.ssid] = silentVerified }
        assertTrue(
            silent.joiner.joinCarWifiSilently(
                wifi,
                targetBinding = "car-a",
                endpointFingerprint = "fp-old",
            ) is CarWifiLink.JoinResult.Joined,
        )
        val silentConnectsBefore =
            silent.trace.filterIsInstance<Trace.ShellExec>().count {
                it.command.startsWith(
                    "cmd wifi connect-network",
                )
            }
        silent.link.currentNetwork = null
        silentVerified = netB
        assertTrue(
            silent.joiner.joinCarWifiSilently(
                wifi,
                targetBinding = "car-a",
                endpointFingerprint = "fp-new",
            ) is CarWifiLink.JoinResult.Joined,
        )
        assertEquals(
            "silent 不得因同凭据短路旧 Network",
            silentConnectsBefore + 1,
            silent.trace.filterIsInstance<Trace.ShellExec>().count { it.command.startsWith("cmd wifi connect-network") },
        )

        // specifier: last identity fp-old，target fp-new。
        val specifier = Harness()
        specifier.link.nextJoinResult = CarWifiLink.JoinResult.Joined(netA)
        assertTrue(
            specifier.joiner.joinCarWifiSpecifier(
                wifi,
                targetBinding = "car-a",
                endpointFingerprint = "fp-old",
            ) is CarWifiLink.JoinResult.Joined,
        )
        specifier.link.apiSsid = wifi.ssid
        specifier.link.currentNetwork = netA
        specifier.state.boundCarSsid = wifi.ssid
        specifier.link.nextJoinResult = CarWifiLink.JoinResult.Joined(netB)
        assertTrue(
            specifier.joiner.joinCarWifiSpecifier(
                wifi,
                targetBinding = "car-a",
                endpointFingerprint = "fp-new",
            ) is CarWifiLink.JoinResult.Joined,
        )
        assertEquals(2, specifier.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)

        // accessory handoff: 同凭据不同 endpoint fingerprint，不得走旧 currentNetwork。
        val accessory = Harness()
        accessory.preference = CarWifiInternetPreference.PHONE
        accessory.link.apiSsid = wifi.ssid
        accessory.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        accessory.shell.connectUpdatesStatusSsidTo = wifi.ssid
        accessory.shell.onConnect = { accessory.verifiedNetworkBySsid[wifi.ssid] = netA }
        assertTrue(
            accessory.joiner.joinCarWifiSilently(
                wifi,
                targetBinding = "car-a",
                endpointFingerprint = "fp-old",
            ) is CarWifiLink.JoinResult.Joined,
        )
        accessory.link.currentNetwork = netA
        accessory.state.boundCarSsid = wifi.ssid
        accessory.link.nextJoinResult = CarWifiLink.JoinResult.Joined(netB)
        val handoff = accessory.handoff()
        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.ACCESSORY,
                wifi.ssid,
                accessoryWifi = wifi.copy(observation = ReceiverObservation("car-a", 1, 1)),
                targetBinding = "car-a",
                endpointFingerprint = "fp-new",
            ),
        )
        assertEquals(listOf(true), handoff.results)
        assertEquals(1, accessory.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)
    }

    @Test
    fun c23_staleRoundEndpointChangeDoesNotClearNewBoundState() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val net = WifiId("net-current")
        val h = Harness()
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = net
        val handoff = h.handoff().apply { targetCurrent = false }
        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.ACCESSORY,
                wifi.ssid,
                accessoryWifi = wifi,
                targetBinding = "car-a",
                endpointChanged = true,
            ),
        )
        assertEquals("旧轮迟到不得清新轮 boundCarSsid", wifi.ssid, h.state.boundCarSsid)
        assertEquals(net, h.link.currentNetwork)
        assertEquals(1, handoff.releases.size)
    }

    @Test
    fun c23_bindSuccessUpdatesLastBoundIdentityForFollowingSilentRound() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val net = WifiId("net-bind")
        val h = Harness()
        h.link.apiSsid = wifi.ssid
        h.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.shell.onConnect = { h.verifiedNetworkBySsid[wifi.ssid] = net }
        assertTrue(
            h.joiner.joinCarWifiSilently(
                wifi,
                targetBinding = "car-a",
                endpointFingerprint = "fp-old",
            ) is CarWifiLink.JoinResult.Joined,
        )
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = net

        val handoff = h.handoff()
        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.KNOWN_SSID,
                wifi.ssid,
                targetBinding = "car-a",
                endpointFingerprint = "fp-round",
                targetSecurityType = 2,
                targetChannel = 36,
            ),
        )
        assertEquals(listOf(true), handoff.results)

        // BIND 成功后同轮/下一轮 0x5703 静默路径应直接复用，不再 connect-network。
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = net
        val before = h.trace.filterIsInstance<Trace.ShellExec>().count { it.command.startsWith("cmd wifi connect-network") }
        assertTrue(
            h.joiner.joinCarWifiSilently(
                wifi,
                targetBinding = "car-a",
                endpointFingerprint = "fp-round",
            ) is CarWifiLink.JoinResult.Joined,
        )
        assertEquals(
            "BIND 成功记录 identity 后不得无谓重连",
            before,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command.startsWith("cmd wifi connect-network") },
        )
    }

    @Test
    fun c23_bindOpenRecordsIdentityButUnknownSecurityStaysConservative() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val open = wifiConfig(passphrase = "", securityType = 0)
        val net = WifiId("net-open")

        fun setup(): Harness {
            val h = Harness()
            h.link.apiSsid = open.ssid
            h.link.liveIdentity = LiveWifiIdentity(setOf(0), 36)
            h.shell.connectUpdatesStatusSsidTo = open.ssid
            h.shell.onConnect = { h.verifiedNetworkBySsid[open.ssid] = net }
            assertTrue(
                h.joiner.joinCarWifiSilently(
                    open,
                    targetBinding = "car-a",
                    endpointFingerprint = "fp-old",
                ) is CarWifiLink.JoinResult.Joined,
            )
            h.state.boundCarSsid = open.ssid
            h.link.currentNetwork = net
            return h
        }

        // 明确 open：BIND 记录 open identity，后续同指纹静默直接复用。
        val openHarness = setup()
        val openHandoff = openHarness.handoff()
        openHandoff.dispatch(
            openHandoff.request(
                CarWifiHandoffSource.KNOWN_SSID,
                open.ssid,
                targetBinding = "car-a",
                endpointFingerprint = "fp-new",
                targetSecurityType = 0,
                targetChannel = 36,
            ),
        )
        assertEquals(listOf(true), openHandoff.results)
        val beforeOpen = openHarness.trace.filterIsInstance<Trace.ShellExec>().count { it.command.startsWith("cmd wifi connect-network") }
        assertTrue(
            openHarness.joiner.joinCarWifiSilently(
                open,
                targetBinding = "car-a",
                endpointFingerprint = "fp-new",
            ) is CarWifiLink.JoinResult.Joined,
        )
        assertEquals(
            beforeOpen,
            openHarness.trace.filterIsInstance<Trace.ShellExec>().count { it.command.startsWith("cmd wifi connect-network") },
        )

        // 未知 security：BIND 不写完整 identity，后续指纹变化必须保守重入网。
        val unknownHarness = setup()
        val unknownHandoff = unknownHarness.handoff()
        unknownHandoff.dispatch(
            unknownHandoff.request(
                CarWifiHandoffSource.KNOWN_SSID,
                open.ssid,
                targetBinding = "car-a",
                endpointFingerprint = "fp-new",
                targetSecurityType = null,
                targetChannel = 36,
            ),
        )
        assertEquals(listOf(true), unknownHandoff.results)
        val beforeUnknown =
            unknownHarness.trace.filterIsInstance<Trace.ShellExec>().count { it.command.startsWith("cmd wifi connect-network") }
        unknownHarness.joiner.joinCarWifiSilently(
            open,
            targetBinding = "car-a",
            endpointFingerprint = "fp-new",
        )
        assertTrue(
            "未知 security 不得被当作完整 open identity",
            unknownHarness.trace.filterIsInstance<Trace.ShellExec>().count { it.command.startsWith("cmd wifi connect-network") } >
                beforeUnknown,
        )
    }

    @Test
    fun c23_credentialIdentityRevisionIsMonotonicUnderConcurrentToggle() {
        val start = CompatibilityPrefs.credentialIdentityRevision
        val threads =
            List(4) { index ->
                Thread {
                    repeat(200) {
                        CompatibilityPrefs.credentialIdentityRuntime = (it + index) % 2 == 0
                    }
                }
            }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(start + 800L, CompatibilityPrefs.credentialIdentityRevision)
        CompatibilityPrefs.credentialIdentityRuntime = false
    }

    @Test
    fun c23_identityToggleClearsJoinerHistoryBothWays() {
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val netA = WifiId("net-a")
        val netB = WifiId("net-b")
        val h = Harness()
        CompatibilityPrefs.credentialIdentityRuntime = false
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(netA)
        assertTrue(h.joiner.joinCarWifiSpecifier(wifi, targetBinding = "car-a") is CarWifiLink.JoinResult.Joined)
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = netA

        CompatibilityPrefs.credentialIdentityRuntime = true
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(netB)
        assertTrue(h.joiner.joinCarWifiSpecifier(wifi, targetBinding = "car-a") is CarWifiLink.JoinResult.Joined)
        assertEquals("开启后必须从无历史状态开始并重入网", 2, h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)

        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = netB
        CompatibilityPrefs.credentialIdentityRuntime = false
        CompatibilityPrefs.credentialIdentityRuntime = true
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(netA)
        assertTrue(h.joiner.joinCarWifiSpecifier(wifi, targetBinding = "car-a") is CarWifiLink.JoinResult.Joined)
        assertEquals("关闭再开启也必须清空历史", 3, h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)
    }

    @Test
    fun c23_bindKnownRequiresMatchingRecentlyBoundBinding() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val net = WifiId("net-a")
        val h = Harness()
        h.link.apiSsid = wifi.ssid
        h.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.shell.onConnect = { h.verifiedNetworkBySsid[wifi.ssid] = net }
        assertTrue(h.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a") is CarWifiLink.JoinResult.Joined)
        val bindCountBefore = h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().size

        val handoff = h.handoff()
        handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, targetBinding = "car-b"))
        assertTrue(h.logs.any { it.startsWith("WIFI: 交接决策=ASK_JOIN_KNOWN") })
        assertEquals("binding 变化时不得 BIND_KNOWN", bindCountBefore, h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().size)
    }

    @Test
    fun c23_handoffIdentityInputsSeamGatesExperimentFields() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        val first =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "Car_AP",
                passphrase = syntheticWifiFixture("old"),
                channel = 36,
                securityType = 2,
                airPlayPort = 7000,
                deviceIdentifier = "uuid-a",
                publicKey = "pk-a",
                sourceVersion = "320.17.7",
                ipAddresses = emptyList(),
                wifiCredentialSource = WifiCredentialSource.ACCESSORY,
            )
        val second =
            first.copy(
                passphrase = "",
                channel = 0,
                securityType = 0,
                deviceIdentifier = "uuid-b",
                publicKey = "pk-b",
                wifiCredentialSource = WifiCredentialSource.KNOWN_SSID,
            )
        cache.rememberBoundEndpoint("car-a", first)

        val on =
            SessionController.resolveHandoffIdentityInputs(
                cache = cache,
                experimentEnabled = true,
                targetBinding = "car-a",
                endpoint = second,
            )
        assertTrue(on.endpointChanged)
        assertNotNull(on.endpointFingerprint)
        assertNull("KNOWN_SSID security=0 是未知，不得当明确开放", on.targetSecurityType)
        assertNull(on.targetChannel)
        assertTrue(on.experimental)

        val off =
            SessionController.resolveHandoffIdentityInputs(
                cache = cache,
                experimentEnabled = false,
                targetBinding = "car-a",
                endpoint = second,
            )
        assertFalse(off.endpointChanged)
        assertNull(off.endpointFingerprint)
        assertNull(off.targetSecurityType)
        assertNull(off.targetChannel)
        assertFalse(off.experimental)
    }

    @Test
    fun c23_productionHandoffUsesRealCacheAndJoinerForStrictLookup() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cache = WifiCredentialCache()
        val first =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "Car_AP",
                passphrase = syntheticWifiFixture("old"),
                channel = 36,
                securityType = 2,
                airPlayPort = 7000,
                deviceIdentifier = "uuid-a",
                publicKey = "pk-a",
                sourceVersion = "320.17.7",
                ipAddresses = emptyList(),
                wifiCredentialSource = WifiCredentialSource.ACCESSORY,
            )
        val second =
            first.copy(
                passphrase = "",
                channel = 0,
                securityType = 0,
                deviceIdentifier = "uuid-b",
                publicKey = "pk-b",
                wifiCredentialSource = WifiCredentialSource.KNOWN_SSID,
            )
        assertTrue(cache.rememberEndpoint("car-a", first))

        val selected =
            SessionController.resolveHandoffCacheLookup(
                experimentEnabled = true,
                sourceKind = WifiCredentialSource.KNOWN_SSID,
                legacyLookup = { cache.lookup("car-a", first.ssid) },
                endpointLookup = { cache.lookupEndpointState("car-a", second) },
            )
        assertNull(selected.configuration)
        assertTrue(selected.stale)

        val h = Harness()
        h.link.apiSsid = "Office-WiFi"
        val handoff = h.handoff()
        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.KNOWN_SSID,
                first.ssid,
                cachedWifi = selected.configuration,
                staleCachedCredentials = selected.stale,
                targetBinding = "car-a",
            ),
        )
        assertTrue(h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().isEmpty())
        assertTrue(h.logs.contains("WIFI: [身份] 缓存与本轮端点身份不符——忽略旧凭据"))

        val off =
            SessionController.resolveHandoffCacheLookup(
                experimentEnabled = false,
                sourceKind = WifiCredentialSource.KNOWN_SSID,
                legacyLookup = { cache.lookup("car-a", first.ssid) },
                endpointLookup = { cache.lookupEndpointState("car-a", second) },
            )
        assertEquals("实验关闭必须仍走旧 lookup", first.accessoryWifiOrNull(), off.configuration)
        assertFalse(off.stale)
    }

    @Test
    fun c23_handoffCacheLookupSeamSelectsExperimentSourceAndStale() {
        val wifi = wifiConfig()
        var legacyCalls = 0
        var endpointCalls = 0

        val on =
            SessionController.resolveHandoffCacheLookup(
                experimentEnabled = true,
                sourceKind = WifiCredentialSource.KNOWN_SSID,
                legacyLookup = {
                    legacyCalls++
                    wifi
                },
                endpointLookup = {
                    endpointCalls++
                    WifiCredentialLookup(wifi, stale = true)
                },
            )
        assertEquals(0, legacyCalls)
        assertEquals(1, endpointCalls)
        assertEquals(wifi, on.configuration)
        assertTrue(on.stale)

        val off =
            SessionController.resolveHandoffCacheLookup(
                experimentEnabled = false,
                sourceKind = WifiCredentialSource.KNOWN_SSID,
                legacyLookup = {
                    legacyCalls++
                    wifi
                },
                endpointLookup = {
                    endpointCalls++
                    WifiCredentialLookup(null, stale = true)
                },
            )
        assertEquals(1, legacyCalls)
        assertEquals(1, endpointCalls)
        assertEquals(wifi, off.configuration)
        assertFalse(off.stale)

        val accessory =
            SessionController.resolveHandoffCacheLookup(
                experimentEnabled = true,
                sourceKind = WifiCredentialSource.ACCESSORY,
                legacyLookup = {
                    legacyCalls++
                    wifi
                },
                endpointLookup = {
                    endpointCalls++
                    WifiCredentialLookup(wifi, stale = true)
                },
            )
        assertNull(accessory.configuration)
        assertEquals(1, legacyCalls)
        assertEquals(1, endpointCalls)
    }

    @Test
    fun c23_autoJoinTargetBindingCoversMissingObservationForOwnership() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val ssid = wifiConfig().ssid
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.shell.listNetworksOutput = header
        var nextId = 9
        h.shell.customHandler = { command, _ ->
            when {
                command.startsWith("cmd wifi forget-network ") -> {
                    val id = command.removePrefix("cmd wifi forget-network ").trim()
                    h.shell.listNetworksOutput =
                        h.shell.listNetworksOutput
                            .lineSequence()
                            .filterNot { it.trim().startsWith("$id ") }
                            .joinToString("\n")
                    CarWifiShellResult(0, "")
                }
                command.startsWith("cmd wifi connect-network ") -> {
                    val id = nextId++
                    val body =
                        h.shell.listNetworksOutput
                            .lineSequence()
                            .drop(1)
                            .filter { it.isNotBlank() }
                            .joinToString("\n")
                    h.shell.listNetworksOutput = header + (if (body.isBlank()) "" else body + "\n") + "$id  $ssid  wpa2-psk\n"
                    h.shell.statusSsid = ssid
                    CarWifiShellResult(0, "")
                }
                else -> null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = ssid
        h.verifiedNetworkBySsid[ssid] = WifiId("net-9")

        var firstJoined = false
        h.joiner.autoJoinCarWifi(
            wifiConfig(passphrase = syntheticWifiFixture("one")),
            targetBinding = "car-a",
            onResult = { firstJoined = it },
        )
        assertTrue(firstJoined)

        h.link.currentNetwork = null
        h.link.liveIdentity = LiveWifiIdentity(setOf(3, 4), 149)
        h.shell.connectUpdatesStatusSsidTo = ssid
        var nextVerified = WifiId("net-10")
        h.shell.onConnect = { h.verifiedNetworkBySsid[ssid] = nextVerified }
        h.verifiedNetworkBySsid[ssid] = WifiId("net-9")
        var secondJoined = false
        h.joiner.autoJoinCarWifi(
            wifiConfig(passphrase = syntheticWifiFixture("two"), channel = 149, securityType = 3),
            targetBinding = "car-a",
            onResult = { secondJoined = it },
        )
        assertTrue(secondJoined)
        val commands = h.trace.filterIsInstance<Trace.ShellExec>().map { it.command }
        assertTrue(
            "autoJoin 必须实际读取 targetBinding 并清理上一代 owned netId commands=$commands logs=${h.logs}",
            commands.contains("cmd wifi forget-network 9"),
        )
    }

    @Test
    fun c23_identityExperimentOffKeepsLegacyCleanupAndOnUsesNetIdOwnership() {
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"

        assertFalse("C2-3 实验必须默认关闭", CompatibilityPrefs.CREDENTIAL_IDENTITY_DEFAULT)
        CompatibilityPrefs.credentialIdentityRuntime = false
        val off = Harness()
        off.shell.listNetworksOutput = header
        off.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                off.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        assertNull(off.joiner.specifierDeepFallback(wifi))
        assertNull("实验关闭时也按 netId 登记，不再写 SSID 级清理", off.state.shellFallbackCleanupSsid)
        assertTrue("实验关闭时 deep 兜底也必须登记会话末 netId 清理（issue #312）", off.joiner.usesOwnedNetworkCleanup())
        assertTrue(off.logs.contains("WIFI: connect-network 已执行（新增系统网络已登记会话末按 netId 清除）"))
        assertTrue(off.logs.none { it.contains("[身份]") })

        CompatibilityPrefs.credentialIdentityRuntime = true
        val on = Harness()
        val boundWifi = wifi.copy(observation = ReceiverObservation("car-a", 1, 1))
        on.shell.listNetworksOutput = header
        on.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                on.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        assertNull(on.joiner.specifierDeepFallback(boundWifi))
        assertNull("实验开启时不得登记 SSID 级会话末清除", on.state.shellFallbackCleanupSsid)
        assertTrue(on.logs.contains("WIFI: [身份] 已登记 1 个 App 自建 Wi-Fi 配置（binding 与 security 已确认）"))
        assertTrue(on.logs.contains("WIFI: [身份] 新存配置仅按 netId 归属清理，不登记 SSID 级会话末清除"))
    }

    @Test
    fun c23_onlyAppOwnedSameSsidNetworkIsForgottenOnCredentialRotation() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val old = wifiConfig(passphrase = syntheticWifiFixture("old"), channel = 36, securityType = 2)
        val new = wifiConfig(passphrase = syntheticWifiFixture("new"), channel = 149, securityType = 3)
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                h.shell.listNetworksOutput = header + "9  ${old.ssid}  wpa2-psk\n"
                h.shell.statusSsid = old.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = old.ssid
        h.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        h.verifiedNetworkBySsid[old.ssid] = WifiId("net-old")
        assertTrue(h.joiner.joinCarWifiSilently(old, targetBinding = "car-a") is CarWifiLink.JoinResult.Joined)

        // 3 是用户自己保存的同名网络；9 是本进程刚创建的 App 自建网络。
        h.shell.listNetworksOutput =
            header + "3  ${old.ssid}  wpa2-psk\n" + "9  ${old.ssid}  wpa2-psk\n"
        h.shell.customHandler = null
        h.shell.connectUpdatesStatusSsidTo = new.ssid
        h.verifiedNetworkBySsid[new.ssid] = WifiId("net-new")
        h.joiner.joinCarWifiSilently(new, targetBinding = "car-a")

        val forgets =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .filter { it.startsWith("cmd wifi forget-network") }
        assertEquals(listOf("cmd wifi forget-network 9"), forgets)
        assertTrue(h.logs.contains("WIFI: [身份] 已清理 1 个 App 自建过期网络"))
    }

    @Test
    fun c23_ownershipRegistrationRejectsMultipleConcurrentNewRows() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                h.shell.listNetworksOutput =
                    header + "9  ${wifi.ssid}  wpa2-psk\n" + "10  ${wifi.ssid}  wpa2-psk\n"
                h.shell.statusSsid = wifi.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-new")
        h.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a")

        assertTrue(h.logs.contains("WIFI: [身份] connect-network 后出现 2 个同名新增配置——不登记所有权，不自动删除"))
        assertTrue(h.logs.none { it.contains("已登记 1 个 App 自建") })
    }

    @Test
    fun c23_existingUserSameSsidIsNeverRegisteredOrForgotten() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val new = wifiConfig(passphrase = syntheticWifiFixture("new"), channel = 149, securityType = 3)
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header + "3  ${wifi.ssid}  wpa2-psk\n"
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                h.shell.listNetworksOutput =
                    header + "3  ${wifi.ssid}  wpa2-psk\n" + "9  ${wifi.ssid}  wpa2-psk\n"
                h.shell.statusSsid = wifi.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-old")
        h.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a")
        assertTrue("用户已保存同名网络时不登记 App 所有权", h.logs.none { it.contains("已登记 1 个 App 自建") })

        h.shell.customHandler = null
        h.shell.connectUpdatesStatusSsidTo = new.ssid
        h.verifiedNetworkBySsid[new.ssid] = WifiId("net-new")
        h.joiner.joinCarWifiSilently(new, targetBinding = "car-a")
        assertTrue(
            "未登记的同名 netId 不得自动删除",
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun c23_connectFailureOrSecurityMismatchNeverRegistersOwnership() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val header = "Network Id      SSID      Security type\n"

        val failed = Harness()
        failed.shell.listNetworksOutput = header
        failed.shell.connectNetworkExitCode = 9
        failed.joiner.joinCarWifiSilently(wifiConfig(), targetBinding = "car-a")
        assertTrue(failed.logs.none { it.contains("已登记 1 个 App 自建") })

        val mismatch = Harness()
        val wpa3 = wifiConfig(passphrase = syntheticWifiFixture("wpa3"), securityType = 4)
        mismatch.shell.listNetworksOutput = header
        mismatch.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                mismatch.shell.listNetworksOutput = header + "9  ${wpa3.ssid}  wpa2-psk\n"
                mismatch.shell.statusSsid = wpa3.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        mismatch.shell.connectUpdatesStatusSsidTo = wpa3.ssid
        mismatch.verifiedNetworkBySsid[wpa3.ssid] = WifiId("net-wpa3")
        mismatch.joiner.joinCarWifiSilently(wpa3, targetBinding = "car-a")
        assertTrue(mismatch.logs.contains("WIFI: [身份] 新增配置的 security 与本轮目标不一致——不登记所有权"))
        assertTrue(mismatch.logs.none { it.contains("已登记 1 个 App 自建") })
    }

    @Test
    fun c23_inPlaceSameSsidEditDropsOwnershipInsteadOfDeleting() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val old = wifiConfig(passphrase = syntheticWifiFixture("old"))
        val edited = wifiConfig(passphrase = syntheticWifiFixture("edited"), channel = 149, securityType = 3)
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                h.shell.listNetworksOutput = header + "9  ${old.ssid}  wpa2-psk\n"
                h.shell.statusSsid = old.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = old.ssid
        h.verifiedNetworkBySsid[old.ssid] = WifiId("net-old")
        h.joiner.joinCarWifiSilently(old, targetBinding = "car-a")

        // 用户把同一 netId 的 security 改成 wpa3-sae：视为编辑，丢弃所有权而不是删除。
        h.shell.listNetworksOutput = header + "9  ${edited.ssid}  wpa3-sae\n"
        h.shell.customHandler = null
        h.shell.connectUpdatesStatusSsidTo = edited.ssid
        h.verifiedNetworkBySsid[edited.ssid] = WifiId("net-edited")
        h.joiner.joinCarWifiSilently(edited, targetBinding = "car-a")
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        val forgets =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .filter { it.startsWith("cmd wifi forget-network") }
        assertTrue(
            "原地同名配置不得在后续会话末被自动删除 forgets=$forgets logs=${h.logs}",
            forgets.isEmpty(),
        )
    }

    @Test
    fun c23_sessionEndOwnershipChecksNetIdSsidAndSecurity() {
        val digest = WifiNetworkIdentityDigest.forTest(ByteArray(32) { 11 })
        val identity = wifiNetworkIdentity("car-a", wifiConfig(), digest)!!
        val registry = WifiOwnedNetworks()
        registry.record(9, identity, setOf("wpa2-psk"), sessionEndCleanup = true)
        val ssid = identity.ssid

        assertEquals(
            "完全相同才可清理",
            setOf(9),
            registry.presentOwnedIds(listOf(SavedWifiNetwork(9, ssid, "wpa2-psk"))),
        )

        val reused = WifiOwnedNetworks()
        reused.record(9, identity, setOf("wpa2-psk"), sessionEndCleanup = true)
        assertEquals(
            "同 netId 被复用为不同 SSID 时不得清理",
            emptySet<Int>(),
            reused.presentOwnedIds(listOf(SavedWifiNetwork(9, "UserHome", "wpa2-psk"))),
        )

        val edited = WifiOwnedNetworks()
        edited.record(9, identity, setOf("wpa2-psk"), sessionEndCleanup = true)
        assertEquals(
            "SSID 相同但 security 变化时不得清理",
            emptySet<Int>(),
            edited.presentOwnedIds(listOf(SavedWifiNetwork(9, ssid, "wpa3-sae"))),
        )

        val snapshot = WifiOwnedNetworks()
        snapshot.record(9, identity, setOf("wpa2-psk"), sessionEndCleanup = true)
        val beforeNew = listOf(SavedWifiNetwork(9, ssid, "wpa2-psk"))
        val ownedBeforeNew = snapshot.presentOwnedIds(beforeNew)
        snapshot.record(10, identity, setOf("wpa2-psk"), sessionEndCleanup = true)
        assertEquals(
            "cleanup 快照之后新注册的 netId 不能进入本轮清理",
            setOf(9),
            ownedBeforeNew,
        )
    }

    @Test
    fun c23_restartedRegistryNeverGuessesOwnership() {
        val digest = WifiNetworkIdentityDigest.forTest(ByteArray(32) { 9 })
        val identity = wifiNetworkIdentity("car-a", wifiConfig(), digest)!!
        val present = listOf(SavedWifiNetwork(9, wifiConfig().ssid, "wpa2-psk"))
        val beforeRestart = WifiOwnedNetworks()
        beforeRestart.record(9, identity, setOf("wpa2-psk"))
        assertEquals(
            listOf(9),
            beforeRestart.staleFor(wifiNetworkIdentity("car-a", wifiConfig(passphrase = syntheticWifiFixture("new")), digest)!!, present),
        )

        val afterRestart = WifiOwnedNetworks()
        assertEquals(
            "进程重启后 registry 为空时不能猜所有权",
            emptyList<Int>(),
            afterRestart.staleFor(wifiNetworkIdentity("car-a", wifiConfig(passphrase = syntheticWifiFixture("new")), digest)!!, present),
        )
    }

    @Test
    fun c23_cancelDuringIdentityListDoesNotConnectOrForget() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val h = Harness()
        var cancelled = false
        h.shell.listNetworksOutput = "Network Id      SSID      Security type\n9  ${wifi.ssid}  wpa2-psk\n"
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi list-networks")) cancelled = true
            null
        }

        assertEquals(
            CarWifiLink.JoinResult.Unavailable,
            h.joiner.joinCarWifiSilently(wifi, isCancelled = { cancelled }, targetBinding = "car-a"),
        )
        assertTrue(
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .none { it.command.startsWith("cmd wifi connect-network") || it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun c23_consecutiveRotationRegistersSecondGenerationAndThirdCleans() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val ssid = wifiConfig().ssid
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        var nextId = 9

        fun remove(id: String) {
            h.shell.listNetworksOutput =
                h.shell.listNetworksOutput
                    .lineSequence()
                    .filterNot { it.trim().startsWith("$id ") }
                    .joinToString("\n")
        }
        h.shell.customHandler = { command, _ ->
            when {
                command.startsWith("cmd wifi forget-network ") -> {
                    remove(command.removePrefix("cmd wifi forget-network ").trim())
                    CarWifiShellResult(0, "")
                }
                command.startsWith("cmd wifi connect-network ") -> {
                    val id = nextId++
                    val body =
                        h.shell.listNetworksOutput
                            .lineSequence()
                            .drop(1)
                            .filter { it.isNotBlank() }
                            .joinToString("\n")
                    h.shell.listNetworksOutput = header + (if (body.isBlank()) "" else body + "\n") + "$id  $ssid  wpa2-psk\n"
                    h.shell.statusSsid = ssid
                    CarWifiShellResult(0, "")
                }
                else -> null
            }
        }

        fun round(
            pass: String,
            channel: Int,
            net: String,
        ) {
            val wifi = wifiConfig(passphrase = pass, channel = channel, securityType = 2)
            h.verifiedNetworkBySsid[ssid] = WifiId(net)
            h.joiner.specifierDeepFallback(wifi.copy(observation = ReceiverObservation("car-a", 1, 1)))
        }

        round(syntheticWifiFixture("one"), 36, "net-9")
        round(syntheticWifiFixture("two"), 149, "net-10")
        val registrationsAfterSecond = h.logs.count { it.contains("已登记 1 个 App 自建") }
        assertTrue("第二代 netId 必须可登记，实际=$registrationsAfterSecond", registrationsAfterSecond >= 2)
        round(syntheticWifiFixture("three"), 44, "net-11")

        val forgets =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .filter { it.startsWith("cmd wifi forget-network") }
        assertEquals(listOf("cmd wifi forget-network 9", "cmd wifi forget-network 10"), forgets)
    }

    @Test
    fun c23_sessionEndCleansSecondGenerationOwnedNetId() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val ssid = wifiConfig().ssid
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        var nextId = 9
        h.shell.customHandler = { command, _ ->
            when {
                command.startsWith("cmd wifi forget-network ") -> {
                    val id = command.removePrefix("cmd wifi forget-network ").trim()
                    h.shell.listNetworksOutput =
                        h.shell.listNetworksOutput
                            .lineSequence()
                            .filterNot { it.trim().startsWith("$id ") }
                            .joinToString("\n")
                    CarWifiShellResult(0, "")
                }
                command.startsWith("cmd wifi connect-network ") -> {
                    val id = nextId++
                    val body =
                        h.shell.listNetworksOutput
                            .lineSequence()
                            .drop(1)
                            .filter { it.isNotBlank() }
                            .joinToString("\n")
                    h.shell.listNetworksOutput = header + (if (body.isBlank()) "" else body + "\n") + "$id  $ssid  wpa2-psk\n"
                    h.shell.statusSsid = ssid
                    CarWifiShellResult(0, "")
                }
                else -> null
            }
        }

        fun round(
            pass: String,
            channel: Int,
            net: String,
        ) {
            val wifi = wifiConfig(passphrase = pass, channel = channel, securityType = 2)
            h.verifiedNetworkBySsid[ssid] = WifiId(net)
            h.joiner.specifierDeepFallback(wifi.copy(observation = ReceiverObservation("car-a", 1, 1)))
        }

        round(syntheticWifiFixture("one"), 36, "net-9")
        round(syntheticWifiFixture("two"), 149, "net-10")
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        val forgets =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .filter { it.startsWith("cmd wifi forget-network") }
        assertEquals(listOf("cmd wifi forget-network 9", "cmd wifi forget-network 10"), forgets)
    }

    @Test
    fun c23_sessionEndCleansOnlyOwnedNetIdAndRestartNeverGuesses() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                h.shell.statusSsid = wifi.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-owned")
        h.joiner.specifierDeepFallback(wifi.copy(observation = ReceiverObservation("car-a", 1, 1)))

        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        val firstForgets =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .filter { it.startsWith("cmd wifi forget-network") }
        assertEquals(listOf("cmd wifi forget-network 9"), firstForgets)
        assertTrue(h.logs.contains("WIFI: [身份] 会话末已清理 1 个本进程创建的 Wi-Fi 配置"))

        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(1, h.trace.filterIsInstance<Trace.ShellExec>().count { it.command.startsWith("cmd wifi forget-network") })

        val restarted = Harness()
        restarted.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
        restarted.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertTrue(
            "进程重启后 registry 为空，不得按同 SSID 猜测删除",
            restarted.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun c23_sessionEndCleanupGuardPreventsDuplicateForgetAfterFailure() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                h.shell.statusSsid = wifi.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-owned")
        h.joiner.specifierDeepFallback(wifi.copy(observation = ReceiverObservation("car-a", 1, 1)))
        h.shell.forgetExitCodeByNetId["9"] = 1

        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(
            "失败后下一次会话末必须允许重试",
            2,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 9" },
        )
    }

    @Test
    fun c23_rotationRechecksListBeforeForgetAndSkipsUserEdit() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(passphrase = syntheticWifiFixture("old"))
        val next = wifiConfig(passphrase = syntheticWifiFixture("new"), channel = 149, securityType = 3)
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        var phase = 0
        var listCalls = 0
        h.shell.customHandler = { command, _ ->
            when {
                command == "cmd wifi list-networks" -> {
                    if (phase == 2) {
                        listCalls++
                        if (listCalls == 1) {
                            h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                        } else if (listCalls == 2) {
                            h.shell.listNetworksOutput = header + "9  UserHome  wpa2-psk\n"
                        }
                    }
                    null
                }
                command.startsWith("cmd wifi connect-network") -> {
                    if (phase == 0) {
                        h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                        h.shell.statusSsid = wifi.ssid
                    }
                    CarWifiShellResult(0, "")
                }
                else -> null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-old")
        h.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a")

        phase = 2
        listCalls = 0
        h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
        h.verifiedNetworkBySsid[next.ssid] = WifiId("net-new")
        h.joiner.joinCarWifiSilently(next, targetBinding = "car-a")

        val forgets =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .filter { it.startsWith("cmd wifi forget-network") }
        assertTrue("list→forget 复核发现用户编辑时不得 forget，实际=$forgets", forgets.isEmpty())
    }

    @Test
    fun c23_sessionEndRechecksListBeforeForgetAndSkipsUserEdit() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        var phase = 0
        var listCalls = 0
        h.shell.customHandler = { command, _ ->
            when {
                command == "cmd wifi list-networks" -> {
                    if (phase == 2) {
                        listCalls++
                        if (listCalls == 1) {
                            h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                        } else {
                            h.shell.listNetworksOutput = header + "9  UserHome  wpa2-psk\n"
                        }
                    }
                    null
                }
                command.startsWith("cmd wifi connect-network") -> {
                    if (phase == 0) {
                        h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                        h.shell.statusSsid = wifi.ssid
                    }
                    CarWifiShellResult(0, "")
                }
                else -> null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-owned")
        h.joiner.specifierDeepFallback(wifi.copy(observation = ReceiverObservation("car-a", 1, 1)))

        phase = 2
        listCalls = 0
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        val forgets =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .filter { it.startsWith("cmd wifi forget-network") }
        assertTrue("会话末 list→forget 复核失败时不得删除用户网络，实际=$forgets", forgets.isEmpty())
    }

    @Test
    fun c23_legacyForgetDialogSecurityEditIsSkipped() {
        CompatibilityPrefs.credentialIdentityRuntime = false
        val ssid = wifiConfig().ssid
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header + "9  $ssid  wpa2-psk\n"
        h.onAskChoice = { _, _, _ ->
            h.shell.listNetworksOutput = header + "9  $ssid  wpa3-sae\n"
            true
        }
        h.joiner.promptForgetSavedNetworkIfAny(ssid)
        assertTrue(
            "弹窗期间 security 变化后 legacy forget 必须跳过",
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun c23_userConfirmForgetRechecksAfterDialogEdit() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                h.shell.statusSsid = wifi.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-owned")
        h.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a")

        h.shell.customHandler = null
        h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
        h.onAskChoice = { _, _, _ ->
            h.shell.listNetworksOutput = header + "9  UserHome  wpa2-psk\n"
            true
        }
        h.joiner.promptForgetSavedNetworkIfAny(wifi.ssid, targetBinding = "car-a")
        assertTrue(
            "弹窗期间用户编辑 SSID 后不得 forget",
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun c23_sessionEndDoesNotDeleteSilentJoinConfiguration() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.shell.listNetworksOutput = header
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network")) {
                h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  wpa2-psk\n"
                h.shell.statusSsid = wifi.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-silent")
        h.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a")
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertTrue(
            "静默入网本就会保存系统网络，会话末不得删除",
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun c23_noShizukuSkipsOwnershipCleanupWithoutBreakingCacheHintPath() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val h = Harness()
        h.shellReady = false
        h.preference = CarWifiInternetPreference.PHONE
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("net-phone"))

        var joined = false
        h.joiner.autoJoinCarWifi(wifi, onResult = { joined = it })

        assertTrue(joined)
        assertTrue(
            "无 Shizuku 不得调用 list-networks/forget-network",
            h.trace.filterIsInstance<Trace.ShellExec>().none {
                it.command.contains(
                    "list-networks",
                ) ||
                    it.command.contains("forget-network")
            },
        )
        assertTrue(h.logs.none { it.contains("[身份]") })
    }

    @Test
    fun c23_liveSecurityOrChannelMismatchAvoidsBindingWrongExistingNetwork() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val existing = WifiId("net-old")
        val fresh = WifiId("net-fresh")

        // specifier 的「系统已连着同一 SSID」近路不得把安全类型/频道不同的旧网络当成目标。
        val hSpecifier = Harness()
        hSpecifier.link.existingWifi = true
        hSpecifier.link.apiSsid = wifi.ssid
        hSpecifier.link.activeWifiNetwork = existing
        hSpecifier.link.liveIdentity = LiveWifiIdentity(setOf(4), 149)
        hSpecifier.link.nextJoinResult = CarWifiLink.JoinResult.Joined(fresh)
        assertEquals(CarWifiLink.JoinResult.Joined(fresh), hSpecifier.joiner.joinCarWifiSpecifier(wifi))
        assertTrue(hSpecifier.logs.contains("WIFI: [身份] 当前同名网络的 binding/安全类型/频道与目标不符——不直接绑定现有连接"))
        assertTrue(hSpecifier.trace.filterIsInstance<Trace.BindVerifiedNetwork>().isEmpty())
        assertEquals(1, hSpecifier.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)

        // 静默路径重新加入后身份仍不符时也不得绑定该网络。
        val hSilent = Harness()
        hSilent.link.apiSsid = wifi.ssid
        hSilent.link.liveIdentity = LiveWifiIdentity(setOf(4), 149)
        hSilent.verifiedNetworkBySsid[wifi.ssid] = existing
        assertEquals(CarWifiLink.JoinResult.Unavailable, hSilent.joiner.joinCarWifiSilently(wifi))
        assertTrue(hSilent.logs.any { it.contains("无法证明本轮已关联到新网络") })
        assertTrue(hSilent.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
    }

    @Test
    fun c23_identityListFailureSkipsCleanupButStillJoins() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig()
        val net = WifiId("net-joined")
        val h = Harness()
        h.shell.listNetworksExitCode = 2
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = net

        assertEquals(CarWifiLink.JoinResult.Joined(net), h.joiner.joinCarWifiSilently(wifi))

        assertTrue(h.logs.contains("WIFI: [身份] 无法读取系统已保存网络（exit=2）——跳过身份清理"))
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun c23_secureEmptyPasswordNeverBecomesAnOpenJoin() {
        for (security in listOf(3, 4)) {
            val empty = wifiConfig(passphrase = "", securityType = security)
            val h = Harness()
            assertEquals(CarWifiLink.JoinResult.Unavailable, h.joiner.joinCarWifiSilently(empty))
            assertTrue(h.logs.any { it.contains("但没有密码——不合成开放热点") })
            assertTrue(
                h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi connect-network") },
            )

            val deep = Harness()
            assertNull(deep.joiner.specifierDeepFallback(empty))
            assertTrue(deep.logs.any { it.contains("但没有密码——不合成开放热点") })
            assertTrue(
                deep.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi connect-network") },
            )
        }
    }

    @Test
    fun c23_boundShortcutsDoNotReturnOldNetworkWhenIdentityChanged() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val old = WifiId("net-old")
        val fresh = WifiId("net-fresh")

        // 1) silent：已绑定同名旧网络+当前句柄，但本轮 binding 未知/变化且实时身份不符。
        val hSilent = Harness()
        hSilent.state.boundCarSsid = wifi.ssid
        hSilent.link.currentNetwork = old
        hSilent.link.apiSsid = wifi.ssid
        hSilent.link.liveIdentity = LiveWifiIdentity(setOf(4), 149)
        hSilent.verifiedNetworkBySsid[wifi.ssid] = fresh
        assertEquals(
            CarWifiLink.JoinResult.Unavailable,
            hSilent.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a"),
        )
        assertFalse(hSilent.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isNotEmpty())

        // 2) specifier inner/outer：旧 currentNetwork 不得短路，必须重新发起专用网络。
        val hSpecifier = Harness()
        hSpecifier.state.boundCarSsid = wifi.ssid
        hSpecifier.link.currentNetwork = old
        hSpecifier.link.apiSsid = wifi.ssid
        hSpecifier.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        hSpecifier.link.nextJoinResult = CarWifiLink.JoinResult.Joined(fresh)
        assertEquals(
            CarWifiLink.JoinResult.Joined(fresh),
            hSpecifier.joiner.joinCarWifiSpecifier(wifi, targetBinding = "car-a"),
        )
        assertEquals(1, hSpecifier.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)
        assertTrue(hSpecifier.trace.filterIsInstance<Trace.BindVerifiedNetwork>().isEmpty())

        // 3) 配件交接入口：旧 bound currentNetwork 不得作为成功结果直接返回。
        val hHandoff = Harness()
        hHandoff.preference = CarWifiInternetPreference.PHONE
        hHandoff.state.boundCarSsid = wifi.ssid
        hHandoff.link.currentNetwork = old
        hHandoff.link.apiSsid = wifi.ssid
        hHandoff.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        hHandoff.link.nextJoinResult = CarWifiLink.JoinResult.Joined(fresh)
        val handoff = hHandoff.handoff()
        handoff.dispatch(
            handoff.request(
                CarWifiHandoffSource.ACCESSORY,
                wifi.ssid,
                accessoryWifi = wifi.copy(observation = ReceiverObservation("car-a", 1, 1)),
                targetBinding = "car-a",
            ),
        )
        assertEquals(listOf(true), handoff.results)
        assertEquals(1, hHandoff.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)
    }

    @Test
    fun c23_wpa3TransitionAndSaeReachTheSpecifierUnchanged() {
        val net = WifiId("net-wpa3")
        for (security in listOf(3, 4)) {
            val h = Harness()
            var captured: Triple<String, String, Int>? = null
            h.link.onJoinCarPlayNetwork = { ssid, passphrase, securityType, _, _, _, _, _, _ ->
                captured = Triple(ssid, passphrase, securityType)
                CarWifiLink.JoinResult.Joined(net)
            }
            val wifi = wifiConfig(passphrase = syntheticWifiFixture("wpa3"), securityType = security)
            assertEquals(CarWifiLink.JoinResult.Joined(net), h.joiner.joinCarWifiSpecifier(wifi))
            assertEquals(Triple(wifi.ssid, wifi.passphrase, security), captured)
        }
    }

    @Test
    fun c23_ownedNetworkCleanupNeverCrossesAnUnknownOrDifferentBinding() {
        val digest = WifiNetworkIdentityDigest.forTest(ByteArray(32) { 7 })
        val ownedWifi = wifiConfig(passphrase = syntheticWifiFixture("old"), channel = 36, securityType = 2)
        val newWifi = wifiConfig(passphrase = syntheticWifiFixture("new"), channel = 149, securityType = 3)
        val present = listOf(SavedWifiNetwork(netId = 4, ssid = ownedWifi.ssid, security = "wpa2-psk"))
        val registry = WifiOwnedNetworks()
        registry.record(4, wifiNetworkIdentity("car-a", ownedWifi, digest)!!, setOf("wpa2-psk"))

        assertEquals(
            "当前绑定未知时不能猜成另一台车机并删除",
            emptyList<Int>(),
            registry.staleFor(wifiNetworkIdentity(null, newWifi, digest)!!, present),
        )
        assertEquals(
            "不同绑定的同名 App 自建网络不得互相清理",
            emptyList<Int>(),
            registry.staleFor(wifiNetworkIdentity("car-b", newWifi, digest)!!, present),
        )
        assertEquals(
            "同一绑定换凭据才清理",
            listOf(4),
            registry.staleFor(wifiNetworkIdentity("car-a", newWifi, digest)!!, present),
        )
    }

    @Test
    fun c23_savedNetworkParserKeepsRowsForOwnershipDecisions() {
        val output =
            """
            Network Id      SSID                         Security type
            0            2-502                            wpa2-psk
            0            2-502                            wpa3-sae
            3            Car Hotspot                       open
            """.trimIndent()
        val rows = WifiSavedNetworks.networks(output)
        assertEquals(listOf(0, 0, 3), rows.map { it.netId })
        assertEquals(listOf("2-502", "2-502", "Car Hotspot"), rows.map { it.ssid })
        assertEquals(listOf(0), WifiSavedNetworks.idsOf(output, "2-502"))
        assertEquals(listOf(3), WifiSavedNetworks.idsOf(output, "Car Hotspot"))
    }

    @Test
    fun suggestionPathJoinsWithPersistentMacWithoutSpecifier() {
        val h = Harness()
        h.shellReady = false
        val target = WifiId("net-suggestion")
        h.link.suggestResult = true
        h.onSleep = { _, count ->
            if (count == 2) {
                h.verifiedNetworkBySsid["DIRECT-BMW"] = target
            }
        }
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertEquals(true, joined)
        assertEquals(listOf("DIRECT-BMW"), h.link.suggestedSsids)
        assertTrue(
            "网络建议成功时不得触发会生成临时随机 MAC 的 specifier",
            h.trace.none { it is Trace.JoinCarPlayNetwork },
        )
        assertTrue(
            "网络建议成功后应记录持久 MAC 日志",
            h.logs.any { it.contains("持久 MAC 网络建议加入") },
        )
    }

    @Test
    fun passivePreparationDoesNotRequestSpecifierWhenSuggestionIsUnavailable() {
        val h = Harness()
        h.shellReady = false
        h.link.suggestResult = false
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("specifier"))
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi, allowSpecifier = false) { joined = it }

        assertEquals(false, joined)
        assertEquals(listOf("DIRECT-BMW"), h.link.suggestedSsids)
        assertTrue(h.trace.none { it is Trace.JoinCarPlayNetwork })
    }

    @Test
    fun directJoinFallsBackToSpecifierWhenSuggestionCannotVerifySsid() {
        val h = Harness()
        h.shellReady = false
        h.link.suggestResult = false
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("specifier"))
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertEquals(true, joined)
        assertEquals(1, h.trace.count { it is Trace.JoinCarPlayNetwork })
    }

    @Test
    fun discoveryReplacementOnlyBindsTheConfirmedTargetAndNeverPromptsOrRejoins() {
        val wifi = wifiConfig(channel = 149)
        val target = WifiId("replacement")
        for (live in listOf(wifi.ssid, null, "Other")) {
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.CAR
            harness.link.apiSsid = live
            val handoff = harness.handoff()
            val request =
                handoff.request(
                    CarWifiHandoffSource.CURRENT_NETWORK,
                    wifi.ssid,
                    verifiedCurrentNetwork = target,
                    replacementGeneration = harness.joiner.currentJoinGeneration(),
                )
            handoff.dispatch(request)
            assertEquals(listOf(live == wifi.ssid), handoff.results)
            assertEquals(if (live == wifi.ssid) 1 else 0, harness.trace.count { it is Trace.BindVerifiedAndRegister })
            assertTrue(harness.trace.none { it is Trace.Ask || it is Trace.JoinCarPlayNetwork || it is Trace.OpenWlanSettings })
            assertTrue(harness.trace.filterIsInstance<Trace.ShellExec>().all { it.command == "cmd wifi status" })
        }
    }

    @Test
    fun preconnectedTargetUsesPrivateJoinForPhoneAndResolvedAutoWithoutChangingSavedWifi() {
        for (receiver in listOf(null, "CHERY", "ORA")) {
            val wifi = wifiConfig(channel = 149).copy(observation = receiver?.let { ReceiverObservation(it, 1, 1) })
            for (preference in listOf(CarWifiInternetPreference.PHONE, CarWifiInternetPreference.AUTO)) {
                val harness = Harness()
                harness.preference = preference
                harness.shellReady = true
                harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.TARGET
                harness.link.apiSsid = wifi.ssid
                harness.link.trustedBySsid[wifi.ssid] = WifiId("saved")
                harness.link.suggestResult = true
                val privateNetwork = WifiId("private")
                harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(privateNetwork)
                var joined = false

                harness.joiner.autoJoinCarWifi(wifi) { joined = it }

                assertTrue(joined)
                assertEquals(privateNetwork, harness.link.currentNetwork)
                assertTrue(harness.link.suggestedSsids.isEmpty())
                assertEquals(0, harness.sleepCount)
                val request = harness.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().single()
                assertTrue(request.requireReceiverBand)
                assertFalse(request.hasQuickFallback || request.hasDeepFallback)
                assertTrue(harness.trace.filterIsInstance<Trace.ShellExec>().all { it.command == "cmd wifi status" })
                assertEquals(CarWifiLink.JoinResult.Joined(privateNetwork), harness.joiner.joinCarWifi(wifi, shellReady = true))
                assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            }
        }
    }

    @Test
    fun otherSystemWifiUsesPrivateJoinForPhoneAndResolvedAutoAcrossReceivers() {
        val receivers =
            listOf(
                wifiConfig(channel = 0),
                wifiConfig(channel = 153).copy(observation = ReceiverObservation("ORA", 1, 1)),
                wifiConfig(channel = 36).copy(observation = ReceiverObservation("BMW", 1, 1)),
            )
        for (wifi in receivers) {
            for (preference in listOf(CarWifiInternetPreference.PHONE, CarWifiInternetPreference.AUTO)) {
                val harness = Harness()
                harness.preference = preference
                harness.shellReady = preference == CarWifiInternetPreference.AUTO
                harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
                harness.link.apiSsid = "Office"
                harness.link.suggestResult = true
                val target = WifiId("private")
                harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(target)
                var joined = false

                harness.joiner.autoJoinCarWifi(wifi) { joined = it }

                assertTrue(joined)
                assertEquals(target, harness.link.currentNetwork)
                assertTrue(harness.link.suggestedSsids.isEmpty())
                assertEquals(0, harness.sleepCount)
                val request = harness.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().single()
                assertEquals(wifi.channel, request.channel)
                assertEquals(wifi.channel != 0, request.requireReceiverBand)
                assertFalse(request.hasDeepFallback || request.hasQuickFallback)
                assertTrue(harness.trace.none { it is Trace.Ask || it is Trace.OpenWlanSettings })
                assertTrue(harness.trace.filterIsInstance<Trace.ShellExec>().all { it.command == "cmd wifi status" })

                assertEquals(CarWifiLink.JoinResult.Joined(target), harness.joiner.joinCarWifi(wifi, harness.shellReady))
                assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
                assertTrue(harness.link.suggestedSsids.isEmpty())
            }
        }
    }

    @Test
    fun otherWifiDetectedAtPhoneSuggestionTimeoutWithdrawsOnlyTargetBeforePrivateJoin() {
        val wifi = wifiConfig(channel = 0)
        val harness = Harness()
        harness.preference = CarWifiInternetPreference.PHONE
        harness.link.suggestResult = true
        harness.onSleep = { _, _ -> harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER }
        val target = WifiId("private")
        harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(target)

        assertEquals(CarWifiLink.JoinResult.Joined(target), harness.joiner.joinCarWifi(wifi, shellReady = true))

        assertEquals(listOf(wifi.ssid), harness.link.suggestedSsids)
        val cleanup = harness.trace.filterIsInstance<Trace.ClearCarPlaySuggestions>().single()
        assertEquals(Trace.ClearCarPlaySuggestions(wifi.ssid), cleanup)
        val request = harness.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().single()
        assertTrue(harness.trace.indexOf(cleanup) < harness.trace.indexOf(request))
        assertEquals(target, harness.link.currentNetwork)
        assertTrue(harness.trace.none { it is Trace.Ask })
    }

    @Test
    fun phoneRescanAfterReplacingCachedTargetDoesNotWaitForSuggestionTimeout() {
        for ((channel, held, gap) in listOf(Triple(0, 813L, 123L), Triple(149, 610L, 225L))) {
            val observation = ReceiverObservation("receiver", 2, 1)
            val cached = wifiConfig(ssid = "cached").copy(observation = observation)
            val fresh = wifiConfig(channel = channel, passphrase = syntheticWifiFixture("fresh")).copy(observation = observation)
            val tracker = ActiveReceiverObservations()
            tracker.begin(observation)
            val restored = tracker.startWifiJoin(cached)
            val updated = CompletableFuture<EarlyWifiJoinResult>()
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.runBackgroundImmediately = false
            harness.link.systemStateBySsid[cached.ssid] = CarWifiLink.SystemWifiState.OTHER
            harness.link.systemStateBySsid[fresh.ssid] =
                if (channel == 0) CarWifiLink.SystemWifiState.NONE else CarWifiLink.SystemWifiState.UNKNOWN
            val joined = WifiId("fresh")
            harness.link.frequencies[joined] = 5745
            val start = harness.clock.read()
            var submittedAt = 0L
            var requestedAt = 0L
            harness.link.onJoinCarPlayNetwork = { ssid, _, _, _, cancelled, _, _, _, _ ->
                if (ssid == cached.ssid) {
                    harness.clock.advance(held)
                    assertSame(updated, tracker.startWifiJoin(fresh, updated))
                    CompletableFuture
                        .runAsync { harness.joiner.autoJoinCarWifi(fresh, earlyJoin = updated) }
                        .get(5, TimeUnit.SECONDS)
                    assertTrue(cancelled())
                    harness.clock.advance(gap)
                    CarWifiLink.JoinResult.Unavailable
                } else {
                    requestedAt = harness.clock.read()
                    CarWifiLink.JoinResult.Joined(joined)
                }
            }
            harness.link.onSuggestCarPlayNetwork = { _, _, _, _ ->
                submittedAt = harness.clock.read()
                true
            }
            harness.onSleep = { _, count ->
                if (count == 1) {
                    assertSame(updated, tracker.startWifiJoin(fresh.copy()))
                    harness.link.systemStateBySsid[fresh.ssid] = CarWifiLink.SystemWifiState.OTHER
                }
            }

            harness.joiner.autoJoinCarWifi(cached, earlyJoin = restored)
            harness.runPendingBackground()

            assertEquals(EarlyWifiJoinResult.STOPPED, restored.join())
            assertEquals(EarlyWifiJoinResult.JOINED, updated.join())
            assertEquals(held + gap, submittedAt - start)
            assertEquals(listOf(fresh.ssid), harness.link.suggestedSsids)
            val requests = harness.trace.filterIsInstance<Trace.JoinCarPlayNetwork>()
            assertEquals(listOf(cached.ssid, fresh.ssid), requests.map { it.ssid })
            assertEquals(channel != 0, requests.last().requireReceiverBand)
            val cleanup = harness.trace.filterIsInstance<Trace.ClearCarPlaySuggestions>().single { it.ssid == fresh.ssid }
            assertTrue(harness.trace.indexOf(cleanup) < harness.trace.indexOf(requests.last()))
            assertEquals(joined, harness.link.currentNetwork)
            assertEquals(3_000L, requestedAt - submittedAt)
        }
    }

    @Test
    fun phoneRescanUsesTheFirstConfirmedOtherWifiCheckpointIncludingTheDeadline() {
        for ((returnsAt, expected) in listOf(500L to 3_000L, 3_500L to 6_000L, 9_000L to 9_000L, 9_500L to 12_000L)) {
            val harness = Harness()
            val wifi = wifiConfig(channel = 149)
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.link.suggestResult = true
            harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("private"))
            val start = harness.clock.read()
            harness.onSleep = { _, _ ->
                if (harness.clock.read() - start >= returnsAt) harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
            }
            val probes = mutableListOf<Long>()
            harness.link.onSystemWifiProbe = {
                assertFalse(Thread.holdsLock(harness.lock))
                probes += harness.clock.read() - start
            }

            assertEquals(harness.link.nextJoinResult, harness.joiner.joinCarWifi(wifi, shellReady = false))
            assertEquals(expected, harness.clock.read() - start)
            assertEquals((0L..expected step 3_000L).toList(), probes)
            assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            assertEquals(1, harness.trace.count { it is Trace.ClearCarPlaySuggestions })
        }
    }

    @Test
    fun phoneRescanKeepsSuggestionForMissingMaskedOrTargetWifi() {
        for (state in CarWifiLink.SystemWifiState.entries.filter { it != CarWifiLink.SystemWifiState.OTHER }) {
            val harness = Harness()
            val wifi = wifiConfig(channel = 0)
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.link.suggestResult = true
            harness.link.systemStateBySsid[wifi.ssid] = state
            var scans = 0
            harness.link.onWifiScan = { scans++ }
            val start = harness.clock.read()
            harness.link.onSystemWifiProbe = {
                if (state == CarWifiLink.SystemWifiState.UNKNOWN && harness.clock.read() - start in 1L..11_999L) {
                    harness.clock.advance(1_000L)
                }
            }

            assertEquals(CarWifiLink.JoinResult.Unavailable, harness.joiner.joinCarWifi(wifi, shellReady = false))
            assertEquals(12_000L, harness.clock.read() - start)
            assertEquals(4, scans)
            assertEquals(1, harness.link.releaseCount)
            assertTrue(harness.trace.none { it is Trace.JoinCarPlayNetwork || it is Trace.ClearCarPlaySuggestions })
        }
    }

    @Test
    fun phoneRescanPrivateDenialStopsTheWaitingEndpointAndDuplicateBroadcast() {
        val wifi = wifiConfig(channel = 0).copy(observation = ReceiverObservation("ORA", 1, 1))
        val tracker = ActiveReceiverObservations()
        tracker.begin(wifi.observation)
        val early = tracker.startWifiJoin(wifi)
        val harness = Harness()
        harness.preference = CarWifiInternetPreference.PHONE
        harness.shellReady = false
        harness.link.suggestResult = true
        harness.link.nextJoinResult = CarWifiLink.JoinResult.Blocked.NOT_ALLOWED
        val handoff = harness.handoff().apply { observations = tracker }
        val start = harness.clock.read()
        harness.onSleep = { _, count ->
            if (count == 1) {
                handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early))
                harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
            }
        }

        harness.joiner.autoJoinCarWifi(wifi, earlyJoin = early, canPrompt = { false })

        assertEquals(3_000L, harness.clock.read() - start)
        assertEquals(EarlyWifiJoinResult.STOPPED, early.join())
        assertSame(early, tracker.startWifiJoin(wifi.copy()))
        assertEquals(listOf(false), handoff.results)
        assertTrue(handoff.clears.isEmpty())
        assertNull(harness.link.currentNetwork)
        assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
        assertEquals(1, harness.trace.count { it is Trace.ClearCarPlaySuggestions })
    }

    @Test
    fun phoneRescanLetsVerifiedLocalTargetWinBeforeOrDuringTheOtherWifiProbe() {
        for (duringProbe in listOf(false, true)) {
            val harness = Harness()
            val wifi = wifiConfig(channel = if (duringProbe) 149 else 0).copy(observation = ReceiverObservation("BMW", 1, 1))
            val local = WifiId("suggestion")
            harness.link.frequencies[local] = 5745
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.link.suggestResult = true
            val start = harness.clock.read()
            harness.onSleep = { _, count ->
                harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
                if (count == 6 && !duringProbe) harness.link.verifiedBySsid[wifi.ssid] = local
            }
            harness.link.onSystemWifiProbe = {
                if (duringProbe && harness.clock.read() > start) harness.link.verifiedBySsid[wifi.ssid] = local
            }

            assertEquals(CarWifiLink.JoinResult.Joined(local), harness.joiner.joinCarWifi(wifi, shellReady = false))
            assertEquals(3_000L, harness.clock.read() - start)
            assertEquals(local, harness.link.currentNetwork)
            assertTrue(harness.trace.none { it is Trace.JoinCarPlayNetwork || it is Trace.ClearCarPlaySuggestions })
        }
    }

    @Test
    fun phoneRescanCancellationAndPreemptionCannotWithdrawOrBind() {
        for (preempt in listOf(false, true)) {
            val harness = Harness()
            val wifi = wifiConfig(channel = 149)
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.link.suggestResult = true
            val start = harness.clock.read()
            harness.link.onSystemWifiProbe = {
                if (harness.clock.read() > start) {
                    assertFalse(Thread.holdsLock(harness.lock))
                    harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
                    if (preempt) {
                        harness.runBackgroundImmediately = false
                        CompletableFuture.runAsync { harness.joiner.autoJoinCarWifi(wifi) }.get(5, TimeUnit.SECONDS)
                    } else {
                        harness.globalCancelled = true
                    }
                }
            }
            val early = CompletableFuture<EarlyWifiJoinResult>()
            harness.joiner.autoJoinCarWifi(wifi, earlyJoin = early)

            assertEquals(EarlyWifiJoinResult.STOPPED, early.join())
            assertEquals(3_000L, harness.clock.read() - start)
            assertEquals(0, harness.link.releaseCount)
            assertTrue(harness.trace.none { it is Trace.JoinCarPlayNetwork || it is Trace.ClearCarPlaySuggestions || it is Trace.Ask })
            if (preempt) {
                harness.link.onSystemWifiProbe = null
                harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("next"))
                harness.runPendingBackground()
                assertEquals(WifiId("next"), harness.link.currentNetwork)
                assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            }
        }
    }

    @Test
    fun phoneRescanDoesNotChangePassiveForcedCarOrAutoPolicy() {
        fun checkPolicy(
            preference: CarWifiInternetPreference,
            shellReady: Boolean = false,
            allowSpecifier: Boolean = true,
            forceRejoin: Boolean = false,
            temporary: Boolean = false,
        ) {
            val harness = Harness()
            val wifi = wifiConfig(channel = 149)
            harness.preference = preference
            harness.shellReady = shellReady
            harness.temporaryExperimentEnabled = temporary
            harness.shell.connectNetworkExitCode = 1
            harness.link.suggestResult = true
            harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("private"))
            harness.onSleep = { _, _ -> harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER }
            val start = harness.clock.read()
            val probes = mutableListOf<Long>()
            harness.link.onSystemWifiProbe = { probes += harness.clock.read() - start }

            harness.joiner.autoJoinCarWifi(wifi, allowSpecifier = allowSpecifier, forceRejoin = forceRejoin, canPrompt = { false })

            assertTrue(probes.none { it in 1L..11_999L })
            assertEquals(12_000L, harness.clock.read() - start)
            assertEquals(listOf(wifi.ssid), harness.link.suggestedSsids)
            assertEquals(if (harness.shellReady) 1 else 0, harness.trace.count { it is Trace.JoinCarPlayNetwork })
        }
        checkPolicy(CarWifiInternetPreference.PHONE, allowSpecifier = false)
        checkPolicy(CarWifiInternetPreference.PHONE, forceRejoin = true)
        checkPolicy(CarWifiInternetPreference.CAR)
        checkPolicy(CarWifiInternetPreference.AUTO)
        checkPolicy(CarWifiInternetPreference.AUTO, shellReady = true)
        checkPolicy(CarWifiInternetPreference.PHONE, shellReady = true, temporary = true)
    }

    @Test
    fun otherWifiDoesNotOverridePassivePreparationOrAutoWithoutShizuku() {
        val wifi = wifiConfig()
        for (preference in listOf(CarWifiInternetPreference.PHONE, CarWifiInternetPreference.AUTO)) {
            val harness = Harness()
            harness.preference = preference
            harness.shellReady = false
            harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
            harness.link.suggestResult = true
            val passive = preference == CarWifiInternetPreference.PHONE

            harness.joiner.autoJoinCarWifi(wifi, allowSpecifier = !passive)

            assertEquals(listOf(passive), harness.link.suggestedLocalOnly)
            assertTrue(harness.trace.none { it is Trace.JoinCarPlayNetwork || it is Trace.ClearCarPlaySuggestions })
        }
    }

    @Test
    fun otherWifiPrivateFailureNeverForcesASwitchWithoutConsent() {
        val wifi = wifiConfig(channel = 0)
        for (shellReady in listOf(true, false)) {
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = shellReady
            harness.link.apiSsid = "Office"
            harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
            harness.link.suggestResult = true
            harness.dialogAnswers.addLast(false)
            var joined = true

            harness.joiner.autoJoinCarWifi(wifi) { joined = it }

            assertFalse(joined)
            assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            assertTrue(harness.trace.filterIsInstance<Trace.ShellExec>().all { it.command == "cmd wifi status" })
            assertTrue(harness.trace.none { it is Trace.Reannounce || it is Trace.OpenWlanSettings })
            assertNull(harness.state.boundCarSsid)
            assertNull(harness.link.currentNetwork)
        }
    }

    @Test
    fun acceptedSuggestionTimeoutOffersManualWifiSwitchWithoutShizuku() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.shellReady = false
        h.shell.statusSsid = "Home-WiFi"
        h.link.suggestResult = true
        h.dialogAnswers.addLast(true)
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertEquals(false, joined)
        assertTrue(h.logs.any { it.contains("没有 Shizuku——提示用户手动断开当前 Wi-Fi 后重试") })
        assertEquals(listOf(wifi.passphrase), h.trace.filterIsInstance<Trace.CopyPassphrase>().map { it.passphrase })
        assertTrue(h.trace.filterIsInstance<Trace.OpenWlanSettings>().isNotEmpty())
        assertTrue(h.trace.none { it is Trace.JoinCarPlayNetwork })
    }

    @Test
    fun acceptedSuggestionTimeoutReturnsSuccessAfterManualWifiJoin() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.shellReady = false
        h.shell.statusSsid = "Home-WiFi"
        h.link.suggestResult = true
        h.dialogAnswers.addLast(true)
        h.onSleep = { _, count ->
            if (count >= 25) {
                h.shell.statusSsid = "DIRECT-BMW"
                h.verifiedNetworkBySsid["DIRECT-BMW"] = WifiId("manual-car-wifi")
            }
        }
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertEquals(true, joined)
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isNotEmpty())
        assertEquals(listOf(wifi.passphrase), h.trace.filterIsInstance<Trace.CopyPassphrase>().map { it.passphrase })
        assertTrue(h.trace.none { it is Trace.JoinCarPlayNetwork })
    }

    @Test
    fun acceptedSuggestionTimeoutDoesNotChangeMacThroughSpecifier() {
        val h = Harness()
        h.shellReady = false
        val startedAt = h.clock.read()
        val scanTimes = mutableListOf<Long>()
        h.link.onWifiScan = { scanTimes += h.clock.read() - startedAt }
        val specifierNet = WifiId("net-specifier")
        h.link.suggestResult = true
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(specifierNet)
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertEquals(false, joined)
        assertEquals(listOf(0L, 3_000L, 6_000L, 9_000L), scanTimes)
        assertEquals(1, h.link.releaseCount)
        assertEquals(listOf("DIRECT-BMW"), h.link.suggestedSsids)
        assertEquals(
            "持久 MAC 网络建议超时不得切换入网身份",
            0,
            h.trace.count { it is Trace.JoinCarPlayNetwork },
        )
        assertTrue(
            "网络建议超时后应记录失败",
            h.logs.any { it.contains("本轮入网失败") },
        )
    }

    @Test
    fun phonePreferenceKeepsPersistentSuggestionLocalToCarPlay() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        h.link.suggestResult = true
        h.link.verifiedBySsid["DIRECT-BMW"] = WifiId("car")
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertEquals(true, joined)
        assertEquals(listOf(true), h.link.suggestedLocalOnly)
        assertTrue(h.trace.none { it is Trace.JoinCarPlayNetwork })
    }

    @Test
    fun carPreferenceAllowsSuggestedNetworkAsSystemInternet() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.shellReady = false
        h.link.suggestResult = true
        h.verifiedNetworkBySsid["DIRECT-BMW"] = WifiId("car")
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)

        h.joiner.autoJoinCarWifi(wifi)

        assertEquals(listOf(false), h.link.suggestedLocalOnly)
    }

    @Test
    fun directJoinAlsoKeepsPhoneInternetPreference() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.link.suggestResult = true
        val car = WifiId("car")
        h.link.verifiedBySsid["DIRECT-BMW"] = car
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)

        val joined = h.joiner.joinCarWifi(wifi, shellReady = false)

        assertEquals(CarWifiLink.JoinResult.Joined(car), joined)
        assertEquals(listOf(true), h.link.suggestedLocalOnly)
        assertTrue(h.trace.none { it is Trace.JoinCarPlayNetwork })
    }

    @Test
    fun phoneJoinReplacesSameSsidOnWrongBandWithConstrainedSpecifier() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        val wrong = WifiId("2.4 GHz")
        val target = WifiId("5 GHz")
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = wrong
        h.link.frequencies[wrong] = 2462
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(target)

        assertEquals(CarWifiLink.JoinResult.Joined(target), h.joiner.joinCarWifi(wifi, shellReady = false))

        assertEquals(listOf(true), h.link.suggestedLocalOnly)
        val request = h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().single()
        assertEquals(157, request.channel)
        assertTrue(request.requireReceiverBand)
        assertFalse(request.hasQuickFallback)
        assertFalse(request.hasDeepFallback)
    }

    @Test
    fun phoneSuggestionCannotUseSameSsidFromSystemWifi() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        h.link.suggestResult = true
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("system")

        assertEquals(CarWifiLink.JoinResult.Unavailable, h.joiner.joinCarWifi(wifi, shellReady = false))
        assertNull(h.link.currentNetwork)
    }

    @Test
    fun cachedSuggestionTimeoutDoesNotBindTrustedWrongBand() {
        verifyCachedTimeout(suggestion = true, channel = 149, frequency = 2412, trusted = true, allowed = false)
    }

    @Test
    fun cachedPrivateTimeoutDoesNotBindTrustedWrongBand() {
        verifyCachedTimeout(suggestion = false, channel = 149, frequency = 2412, trusted = true, allowed = false)
    }

    @Test
    fun cachedTimeoutRequiresAnEligibleLocalNetworkEvenWhenBandIsUnknownOrMatches() {
        for (channel in listOf(0, 149)) {
            verifyCachedTimeout(false, channel, 5745, trusted = false, allowed = true)
            verifyCachedTimeout(false, channel, 5745, trusted = true, allowed = false)
        }
        verifyCachedTimeout(false, 0, 2412, trusted = false, allowed = true)
        verifyCachedTimeout(false, 149, 2412, trusted = false, allowed = false)
    }

    private fun verifyCachedTimeout(
        suggestion: Boolean,
        channel: Int,
        frequency: Int,
        trusted: Boolean,
        allowed: Boolean,
    ) {
        val wifi = wifiConfig(channel = channel)
        val candidate = WifiId("active$frequency")
        val harness = Harness()
        harness.preference = CarWifiInternetPreference.PHONE
        harness.shellReady = false
        harness.link.apiSsid = wifi.ssid
        harness.link.existingWifi = true
        harness.link.activeWifiNetwork = candidate
        harness.link.suggestResult = suggestion
        harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.TARGET
        harness.link.frequencies[candidate] = frequency
        harness.link.verifiedBySsid[wifi.ssid] = candidate
        if (trusted) harness.link.trustedBySsid[wifi.ssid] = candidate
        val handoff = harness.handoff()
        handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, cachedWifi = wifi))
        assertEquals(listOf(allowed), handoff.results)
        assertEquals(candidate.takeIf { allowed }, harness.link.currentNetwork)
        assertEquals(if (suggestion) 0 else 1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
        assertEquals(if (allowed) 1 else 0, harness.trace.count { it is Trace.BindVerifiedAndRegister })
        assertTrue(handoff.clears.isEmpty())
        if (!allowed) assertTrue(harness.trace.none { it is Trace.Reannounce })
    }

    @Test
    fun cachedJoinMustStillOwnTheVerifiedHandleAfterReannouncing() {
        for (replaced in listOf(false, true)) {
            val wifi = wifiConfig(channel = 149)
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            val joined = WifiId("private")
            val replacement = WifiId("replacement")
            harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(joined)
            harness.link.frequencies[joined] = 5745
            harness.onReannounce = {
                if (replaced) {
                    harness.link.currentNetwork = replacement
                } else {
                    harness.link.frequencies[joined] = 2412
                }
            }
            val handoff = harness.handoff()
            handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, cachedWifi = wifi))
            assertEquals(listOf(false), handoff.results)
            assertTrue(handoff.clears.isEmpty())
            assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            if (replaced) assertEquals(replacement, harness.link.currentNetwork)
        }
    }

    @Test
    fun lostRestoreCanBeReplacedDuringAManualConnectionBeforeEndpointClaim() {
        val observation = ReceiverObservation("receiver", 2, 1)
        val wifi = wifiConfig().copy(observation = observation)
        val tracker = ActiveReceiverObservations()
        tracker.begin(observation)
        val harness = Harness()
        harness.preference = CarWifiInternetPreference.PHONE
        harness.shellReady = false
        val restored = tracker.startWifiJoin(wifi)
        harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("restored"))
        harness.joiner.autoJoinCarWifi(wifi, earlyJoin = restored)
        assertEquals(EarlyWifiJoinResult.JOINED, restored.join())
        harness.link.currentNetwork = null
        harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("replacement"))
        val handoff =
            harness.handoff().apply {
                observations = tracker
                retryCancelled = true
                manualConnection = true
            }

        fun reserve() =
            tracker.startCredentialJoin(
                wifi.copy(),
                CompletableFuture(),
                automaticRetry = false,
                manualConnection = true,
                isCancelled = { false },
            ) {
                harness.joiner.hasLiveBinding(wifi, observation.binding)
            }
        val broadcast = reserve()
        assertFalse(broadcast.isDone)
        assertSame(broadcast, reserve())
        handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = restored))
        assertTrue(handoff.results.isEmpty())
        harness.joiner.autoJoinCarWifi(wifi, earlyJoin = broadcast)
        assertEquals(listOf(true), handoff.results)
        assertSame(broadcast, reserve())
        assertEquals(WifiId("replacement"), harness.link.currentNetwork)
        assertEquals(2, harness.trace.count { it is Trace.JoinCarPlayNetwork })
        assertTrue(handoff.clears.isEmpty())
    }

    @Test
    fun manualEndpointCanRecoverALostSuccessOnlyWhileActiveAndWithoutRevivingFailedAttempts() {
        val wifi = wifiConfig(channel = 0)
        for (outcome in EarlyWifiJoinResult.entries) {
            for (active in listOf(true, false)) {
                val harness = Harness()
                harness.preference = CarWifiInternetPreference.PHONE
                harness.shellReady = false
                harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("replacement"))
                val handoff =
                    harness.handoff().apply {
                        manualConnection = true
                        retryCancelled = true
                        scopeActive = active
                    }
                val early = CompletableFuture.completedFuture(outcome)
                handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, cachedWifi = wifi, earlyJoin = early))
                val permitted = active && outcome == EarlyWifiJoinResult.JOINED
                assertEquals(listOf(permitted), handoff.results)
                assertEquals(if (permitted) 1 else 0, harness.trace.count { it is Trace.JoinCarPlayNetwork })
                assertTrue(handoff.clears.isEmpty())
            }
        }
    }

    @Test
    fun outsideDismissalOfFailurePromptStopsWaitingEndpointEvenAfterOrdinaryTimeout() {
        for (shell in listOf(false, true)) {
            for (visible in listOf(true, false)) {
                val wifi = wifiConfig(channel = 0)
                val harness = Harness()
                harness.preference = CarWifiInternetPreference.PHONE
                harness.shellReady = shell
                harness.link.apiSsid = if (visible) "Office" else null
                harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
                harness.dismissNextPrompt = true
                val handoff = harness.handoff()
                val early = CompletableFuture<EarlyWifiJoinResult>()
                handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early))
                harness.joiner.autoJoinCarWifi(wifi, earlyJoin = early)
                assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
                assertEquals(EarlyWifiJoinResult.STOPPED, early.join())
                assertEquals(listOf(false), handoff.results)
                assertEquals(1, harness.trace.count { it is Trace.Ask })
                assertTrue(harness.trace.none { it is Trace.OpenWlanSettings })
                assertTrue(handoff.clears.isEmpty())
                val retry = CompletableFuture<EarlyWifiJoinResult>()
                harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("retry"))
                harness.joiner.autoJoinCarWifi(wifi, earlyJoin = retry)
                assertEquals(EarlyWifiJoinResult.JOINED, retry.join())
                assertEquals(2, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            }
        }
    }

    @Test
    fun cachedConflictNeverFallsThroughToBindingTheSameSsidOnTheWrongBand() {
        for (receiver in listOf(null, "ORA", "BMW")) {
            val wifi = wifiConfig(channel = 36)
            val wrong = WifiId("wrong-band")
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.link.apiSsid = wifi.ssid
            harness.link.existingWifi = true
            harness.link.frequencies[wrong] = 2412
            harness.verifiedNetworkBySsid[wifi.ssid] = wrong
            harness.link.nextJoinResult = CarWifiLink.JoinResult.Blocked.IDENTITY_CONFLICT
            val handoff = harness.handoff()

            handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, cachedWifi = wifi, targetBinding = receiver))

            assertEquals(listOf(false), handoff.results)
            assertTrue(handoff.clears.isEmpty())
            assertNull(harness.link.currentNetwork)
            assertTrue(harness.trace.none { it is Trace.BindVerifiedAndRegister || it is Trace.Reannounce })
            assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
        }
    }

    @Test
    fun cachedPermissionCancellationDoesNotAskToUseAnUnreadableNetwork() {
        val wifi = wifiConfig()
        val harness = Harness()
        harness.preference = CarWifiInternetPreference.PHONE
        harness.shellReady = false
        harness.link.existingWifi = true
        harness.link.nextJoinResult = CarWifiLink.JoinResult.Blocked.IDENTITY_UNAVAILABLE
        harness.dialogAnswers.addLast(false)
        val handoff = harness.handoff()

        handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, cachedWifi = wifi))

        assertEquals(listOf(false), handoff.results)
        assertEquals(1, harness.trace.count { it is Trace.Ask })
        assertTrue(handoff.clears.isEmpty())
        assertEquals(0, harness.identitySettingsOpened)
        assertEquals(listOf("wifi-join-on-endpoint"), harness.backgroundNames())
    }

    @Test
    fun directEndpointStopPreservesCacheAndExplicitRetryCanStillSucceed() {
        for (source in listOf(CarWifiHandoffSource.ACCESSORY, CarWifiHandoffSource.KNOWN_SSID)) {
            for (retry in listOf(false, true)) {
                val wifi = wifiConfig()
                val harness = Harness()
                harness.preference = CarWifiInternetPreference.PHONE
                harness.shellReady = false
                harness.dialogAnswers.addLast(retry)
                var attempts = 0
                harness.link.onJoinCarPlayNetwork = { _, _, _, _, _, _, _, _, _ ->
                    if (++attempts == 1) CarWifiLink.JoinResult.Blocked.NOT_ALLOWED else CarWifiLink.JoinResult.Joined(WifiId("verified"))
                }
                val handoff = harness.handoff()
                handoff.dispatch(
                    handoff.request(
                        source,
                        wifi.ssid,
                        accessoryWifi = wifi.takeIf { source == CarWifiHandoffSource.ACCESSORY },
                        cachedWifi = wifi.takeIf { source == CarWifiHandoffSource.KNOWN_SSID },
                    ),
                )
                assertEquals(listOf(retry), handoff.results)
                assertEquals(if (retry) 2 else 1, attempts)
                assertTrue(handoff.clears.isEmpty())
                assertEquals(1, harness.trace.count { it is Trace.Ask })
            }
        }
    }

    @Test
    fun endpointFirstOrTransientRetrySharesOneRequestAndPublishesStopToAllFollowers() {
        for (restoreFirst in listOf(false, true)) {
            val observation = ReceiverObservation("ORA", 1, 1)
            val wifi = wifiConfig().copy(observation = observation)
            val tracker = ActiveReceiverObservations()
            tracker.begin(observation)
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.runBackgroundImmediately = false
            harness.link.nextJoinResult = CarWifiLink.JoinResult.Blocked.NOT_ALLOWED
            val handoff = harness.handoff().apply { observations = tracker }
            val early = if (restoreFirst) tracker.startWifiJoin(wifi) else null
            val cached = handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, cachedWifi = wifi, earlyJoin = early)
            val full = handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early)
            handoff.dispatch(cached)
            handoff.dispatch(full)
            early?.complete(EarlyWifiJoinResult.RETRYABLE_FAILURE)
            val owner = checkNotNull(tracker.wifiJoin(wifi))
            assertFalse(owner.isDone)
            assertSame(owner, tracker.startWifiJoin(wifi.copy()))
            assertEquals(1, harness.pendingBackgroundTasks.size)
            assertTrue(handoff.results.isEmpty())
            harness.runPendingBackground()
            assertEquals(EarlyWifiJoinResult.STOPPED, owner.join())
            assertSame(owner, tracker.startWifiJoin(wifi.copy()))
            handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, cachedWifi = wifi))
            assertEquals(listOf(false, false, false), handoff.results)
            assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            assertTrue(handoff.clears.isEmpty())
            assertTrue(harness.pendingBackgroundTasks.isEmpty())
        }
    }

    @Test
    fun stoppedRestoreCannotFallThroughToIdentityExperimentConfirmation() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val harness = Harness()
        val wifi = wifiConfig()
        harness.link.apiSsid = wifi.ssid
        harness.link.existingWifi = true
        val handoff = harness.handoff()
        val restore = CompletableFuture<EarlyWifiJoinResult>()
        handoff.dispatch(
            handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, cachedWifi = wifi, targetBinding = "receiver", earlyJoin = restore),
        )
        assertTrue(handoff.results.isEmpty())
        restore.complete(EarlyWifiJoinResult.STOPPED)
        assertEquals(listOf(false), handoff.results)
        assertTrue(harness.backgroundNames().isEmpty())
        assertTrue(handoff.clears.isEmpty())
    }

    @Test
    fun cachedEndpointWaitsForMatchingRestoreAndOnlyRecoversTransientFailure() {
        for (result in EarlyWifiJoinResult.entries) {
            val wifi = wifiConfig()
            val network = WifiId("verified")
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(network)
            val handoff = harness.handoff()
            val restore = CompletableFuture<EarlyWifiJoinResult>()
            handoff.dispatch(handoff.request(CarWifiHandoffSource.KNOWN_SSID, wifi.ssid, cachedWifi = wifi, earlyJoin = restore))
            assertTrue(handoff.results.isEmpty())
            assertTrue(harness.backgroundNames().isEmpty())
            if (result == EarlyWifiJoinResult.JOINED) {
                harness.state.boundCarSsid = wifi.ssid
                harness.link.currentNetwork = network
            }
            restore.complete(result)
            assertEquals(listOf(result != EarlyWifiJoinResult.STOPPED), handoff.results)
            assertEquals(
                if (result ==
                    EarlyWifiJoinResult.RETRYABLE_FAILURE
                ) {
                    1
                } else {
                    0
                },
                harness.trace.count { it is Trace.JoinCarPlayNetwork },
            )
            assertTrue(handoff.clears.isEmpty())
        }
    }

    @Test
    fun waitingEndpointDoesNotReopenPrivateJoinAfterDecliningRetry() {
        val wifi = wifiConfig(channel = 0)
        val harness = Harness()
        harness.preference = CarWifiInternetPreference.PHONE
        harness.shellReady = false
        harness.link.apiSsid = "Office"
        harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
        harness.dialogAnswers.addLast(false)
        harness.dialogAnswers.addLast(false)
        val handoff = harness.handoff()
        val early = CompletableFuture<EarlyWifiJoinResult>()
        handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early))
        assertTrue(handoff.results.isEmpty())
        harness.joiner.autoJoinCarWifi(wifi, earlyJoin = early)

        assertEquals(EarlyWifiJoinResult.STOPPED, early.join())
        assertEquals(listOf(false), handoff.results)
        assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
        assertEquals(1, harness.trace.count { it is Trace.Ask })
        assertEquals(0, harness.trace.count { it is Trace.OpenWlanSettings })
        assertTrue(handoff.clears.isEmpty())
    }

    @Test
    fun deniedPrivateJoinWithoutDialogHostStopsOnlyTheMatchingEndpoint() {
        for (receiver in listOf(null, "ORA", "BMW")) {
            val wifi = wifiConfig().copy(observation = receiver?.let { ReceiverObservation(it, 1, 1) })
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.link.apiSsid = "Other"
            harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
            harness.link.nextJoinResult = CarWifiLink.JoinResult.Blocked.NOT_ALLOWED
            val handoff = harness.handoff()
            val early = CompletableFuture<EarlyWifiJoinResult>()
            handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early))

            harness.joiner.autoJoinCarWifi(wifi, canPrompt = { false }, earlyJoin = early)

            assertEquals(EarlyWifiJoinResult.STOPPED, early.join())
            assertEquals(listOf(false), handoff.results)
            assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            assertTrue(handoff.clears.isEmpty())
            assertTrue(harness.trace.none { it is Trace.Ask || it is Trace.OpenWlanSettings })

            harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(WifiId("next"))
            harness.joiner.autoJoinCarWifi(wifi)
            assertEquals(2, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            assertEquals(WifiId("next"), harness.link.currentNetwork)
        }
    }

    @Test
    fun explicitRetryAfterDenialReusesItsVerifiedResultAndTransientFailureCanStillRecover() {
        for (explicit in listOf(true, false)) {
            val wifi = wifiConfig(channel = 0)
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.link.systemStateBySsid[wifi.ssid] = CarWifiLink.SystemWifiState.OTHER
            val handoff = harness.handoff()
            val early = CompletableFuture<EarlyWifiJoinResult>()
            val replacement = WifiId("verified")
            if (explicit) harness.dialogAnswers.addLast(true)
            var requests = 0
            harness.link.onJoinCarPlayNetwork = { _, _, _, _, _, _, _, _, _ ->
                when {
                    ++requests == 2 -> CarWifiLink.JoinResult.Joined(replacement)
                    explicit -> CarWifiLink.JoinResult.Blocked.NOT_ALLOWED
                    else -> CarWifiLink.JoinResult.Unavailable
                }
            }
            handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early))

            harness.joiner.autoJoinCarWifi(wifi, earlyJoin = early)

            assertEquals(if (explicit) EarlyWifiJoinResult.JOINED else EarlyWifiJoinResult.RETRYABLE_FAILURE, early.join())
            assertEquals(2, requests)
            assertEquals(listOf(true), handoff.results)
            assertEquals(replacement, harness.link.currentNetwork)
            assertEquals(if (explicit) 0 else 1, harness.backgroundNames().count { it == "wifi-join-on-endpoint" })
        }
    }

    @Test
    fun unreadableIdentityOffersOnlyLocationRecoveryAndRequiresConsent() {
        for (answer in listOf(true, false, null)) {
            val wifi = wifiConfig()
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.link.nextJoinResult = CarWifiLink.JoinResult.Blocked.IDENTITY_UNAVAILABLE
            val handoff = harness.handoff()
            val early = CompletableFuture<EarlyWifiJoinResult>()
            harness.dialogAnswers.addLast(answer)
            handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early))

            harness.joiner.autoJoinCarWifi(wifi, earlyJoin = early)

            assertEquals(EarlyWifiJoinResult.STOPPED, early.join())
            assertEquals(listOf(false), handoff.results)
            assertEquals(1, harness.trace.count { it is Trace.JoinCarPlayNetwork })
            val prompt =
                harness.trace
                    .filterIsInstance<Trace.Ask>()
                    .single()
                    .prompt
            assertEquals(harness.formatRes(R.string.sc_wifi_identity_settings, emptyArray()), prompt.positive)
            assertEquals(if (answer == true) 1 else 0, harness.identitySettingsOpened)
            assertTrue(harness.trace.none { it is Trace.OpenWlanSettings || it is Trace.Reannounce })
            assertTrue(handoff.clears.isEmpty())
        }
    }

    @Test
    fun endpointDoesNotRepeatFailedWifiJoinWhenRetriesAreOff() {
        val h = Harness()
        val handoff = h.handoff().apply { retryCancelled = true }
        val wifi = wifiConfig(channel = 157)
        val early = CompletableFuture<EarlyWifiJoinResult>()
        handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early))
        early.complete(EarlyWifiJoinResult.RETRYABLE_FAILURE)

        assertEquals(listOf(false), handoff.results)
        assertTrue(h.backgroundNames().isEmpty())
    }

    @Test
    fun lateEndpointRevalidatesEarlyJoinBeforeReusingTheNetwork() {
        val wifi = wifiConfig(channel = 157)
        val first = WifiId("early")
        val replacement = WifiId("rejoined")
        for (network in listOf(first, null, WifiId("wrong band"))) {
            val harness = Harness()
            harness.preference = CarWifiInternetPreference.PHONE
            harness.shellReady = false
            harness.state.boundCarSsid = wifi.ssid
            harness.link.currentNetwork = network
            if (network != null) harness.link.frequencies[network] = if (network == first) 5785 else 2462
            harness.link.nextJoinResult = CarWifiLink.JoinResult.Joined(replacement)
            val handoff = harness.handoff()
            val early = CompletableFuture.completedFuture(EarlyWifiJoinResult.JOINED)

            handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early))

            assertEquals(listOf(true), handoff.results)
            assertEquals(if (network == first) first else replacement, harness.link.currentNetwork)
            assertEquals(if (network == first) 0 else 1, harness.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().size)
            assertTrue(handoff.clears.isEmpty())
        }
    }

    @Test
    fun staleEarlySuccessCannotBypassCancellationOrStartDisallowedRetries() {
        val wifi = wifiConfig()
        for (cancelled in listOf(false, true)) {
            val harness = Harness()
            val handoff = harness.handoff()
            val early = CompletableFuture<EarlyWifiJoinResult>()
            handoff.dispatch(handoff.request(CarWifiHandoffSource.ACCESSORY, wifi.ssid, accessoryWifi = wifi, earlyJoin = early))
            handoff.handoffCancelled = cancelled
            handoff.retryCancelled = !cancelled
            early.complete(EarlyWifiJoinResult.JOINED)

            assertEquals(listOf(false), handoff.results)
            assertTrue(handoff.clears.isEmpty())
            assertTrue(harness.backgroundNames().isEmpty())
        }
    }

    @Test
    fun cancellationDuringSuggestionSubmissionReleasesItsRequest() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        var cancelled = false
        h.link.onSuggestCarPlayNetwork = { _, _, _, _ ->
            cancelled = true
            true
        }
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi, cancelled = { cancelled }) { joined = it }

        assertEquals(false, joined)
        assertEquals(1, h.link.releaseCount)
        assertTrue(h.trace.none { it is Trace.JoinCarPlayNetwork })
    }

    @Test
    fun cancellationWhileWaitingLeavesSuggestionCleanupToItsOwner() {
        val h = Harness()
        h.shellReady = false
        h.link.suggestResult = true
        var cancelled = false
        h.onSleep = { _, _ -> cancelled = true }
        var scans = 0
        h.link.onWifiScan = { scans++ }
        val wifi = wifiConfig(channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi, cancelled = { cancelled }) { joined = it }

        assertEquals(false, joined)
        assertEquals(1, scans)
        assertEquals(0, h.link.releaseCount)
        assertTrue(h.logs.none { it.contains("本轮入网失败") })
        assertTrue(h.trace.none { it is Trace.JoinCarPlayNetwork })
    }

    @Test
    fun directJoinStopsWhenAcceptedPersistentSuggestionTimesOut() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        h.link.suggestResult = true
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        val result = h.joiner.joinCarWifi(wifi, shellReady = false)
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertTrue(h.trace.none { it is Trace.JoinCarPlayNetwork })
    }

    @Test
    fun phoneModeWithShellReadyPreservesUserSavedNetworksBeforeSuggestion() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.shell.listNetworksOutput =
            """
            Network Id      SSID                         Security type
            4               HomeWiFi                     wpa2-psk
            12              DIRECT-BMW                   wpa2-psk
            19              DIRECT-BMW                   sae
            """.trimIndent()
        val car = WifiId("car-untrusted")
        h.link.verifiedBySsid["DIRECT-BMW"] = car
        val events = mutableListOf<String>()
        h.shell.customHandler = { command, _ ->
            events += "shell:$command"
            when {
                command == "cmd wifi list-networks" -> CarWifiShellResult(0, h.shell.listNetworksOutput)
                command.startsWith("cmd wifi forget-network ") -> CarWifiShellResult(0, "")
                command == "cmd wifi start-scan" -> CarWifiShellResult(0, "")
                else -> null
            }
        }
        h.link.onSuggestCarPlayNetwork = { ssid, _, _, _ ->
            events += "suggest:$ssid"
            true
        }
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertEquals(true, joined)
        assertEquals(
            listOf(
                "suggest:DIRECT-BMW",
                "shell:cmd wifi start-scan",
            ),
            events,
        )
        assertTrue(h.logs.none { it.contains("已清除冲突的系统保存网络") })
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi connect-network") },
        )
    }

    @Test
    fun phoneModeNeverAdoptsTrustedSavedHotspotAndFallsThroughToAppPrivateJoin() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        h.link.suggestResult = true
        val savedNetwork = WifiId("saved-trusted")
        h.link.trustedBySsid["CarHotspot-5G"] = savedNetwork
        h.link.frequencies[savedNetwork] = 5180
        val car = WifiId("car-untrusted")
        h.link.verifiedBySsid["CarHotspot-5G"] = car

        val result = h.joiner.joinCarWifi(wifiConfig(), shellReady = false)

        // 系统里同名的 trusted 保存网络会让系统把车机热点当作默认互联网网络（issue #312）：
        // PHONE 模式绝不采用它，只接受 local-only 建议/应用专属网络核验过的句柄。
        assertEquals(CarWifiLink.JoinResult.Joined(car), result)
        assertEquals(listOf(true), h.link.suggestedLocalOnly)
        assertEquals(car, h.link.currentNetwork)
        assertTrue(
            h.logs.contains(
                "NETWORK: 手机流量优先——系统保存的同名车机热点不采用为互联网网络（等待本地建议或应用专属网络）",
            ),
        )
        assertTrue(h.logs.none { it.contains("已绑定当前连接的同名用户保存网络") })
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().all { it.network != savedNetwork })
        assertTrue(h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") })
    }

    @Test
    fun phoneModeLocalOnlySuggestionSkipsTrustedSavedHotspotWithSameVerifiedHandle() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        h.link.suggestResult = true
        val savedNetwork = WifiId("saved-trusted")
        h.link.trustedBySsid["CarHotspot-5G"] = savedNetwork
        h.link.frequencies[savedNetwork] = 5180
        h.link.activeWifiNetwork = savedNetwork
        h.link.verifiedBySsid["CarHotspot-5G"] = savedNetwork

        val result = h.joiner.joinCarWifi(wifiConfig(), shellReady = false)

        // 系统把保存的车机热点当作 activeNetwork 时，verifiedWifiNetwork 会返回同一 trusted 句柄；
        // local-only 建议轮询必须跳过它并等待真正的建议/专属网络句柄。
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertNull("同一 trusted 句柄不得被绑定为进程网络", h.link.currentNetwork)
        assertEquals("系统默认 activeNetwork 不得被改动", savedNetwork, h.link.activeWifiNetwork)
        assertTrue(
            "轮询候选为 trusted 保存句柄时不得调用 bindVerifiedAndRegister",
            h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty(),
        )
        assertEquals(listOf(true), h.link.suggestedLocalOnly)
        assertTrue(
            h.logs.contains(
                "NETWORK: 手机流量优先——系统保存的同名车机热点不采用为互联网网络（等待本地建议或应用专属网络）",
            ),
        )
        assertTrue(h.logs.any { it.contains("本轮入网失败") })
        assertEquals(1, h.link.releaseCount)
    }

    @Test
    fun phoneModeLocalOnlyVerifiedNetworkForBranchSkipsTrustedSavedHotspotWithSameHandle() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        h.link.suggestResult = true
        val savedNetwork = WifiId("saved-trusted")
        h.link.trustedBySsid["CarHotspot-5G"] = savedNetwork
        h.link.verifiedBySsid["CarHotspot-5G"] = savedNetwork
        h.verifiedNetworkBySsid["CarHotspot-5G"] = savedNetwork

        // channel=0 无频段约束：轮询走 verifiedNetworkFor 分支。
        val result = h.joiner.joinCarWifi(wifiConfig(channel = 0), shellReady = false)

        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertNull(h.link.currentNetwork)
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
        assertEquals(listOf(true), h.link.suggestedLocalOnly)
        assertTrue(h.logs.any { it.contains("本轮入网失败") })
    }

    @Test
    fun phoneModeLocalOnlyForceRejoinSkipsTrustedSavedHotspotThenBindsNewSuggestionHandle() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        h.link.suggestResult = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val savedNetwork = WifiId("saved-trusted")
        val newNetwork = WifiId("suggestion-untrusted")
        h.link.trustedBySsid[wifi.ssid] = savedNetwork
        h.link.verifiedBySsid[wifi.ssid] = savedNetwork
        h.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        h.onSleep = { _, count ->
            if (count == 1) {
                h.link.verifiedBySsid[wifi.ssid] = newNetwork
            }
        }

        val result = h.joiner.joinCarWifi(wifi, shellReady = false, forceRejoin = true)

        assertEquals(CarWifiLink.JoinResult.Joined(newNetwork), result)
        assertEquals(newNetwork, h.link.currentNetwork)
        val binds = h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>()
        assertEquals(listOf(newNetwork), binds.map { it.network })
        assertEquals(listOf(true), h.link.suggestedLocalOnly)
        assertEquals("trusted 保存网络仍保留在系统中", savedNetwork, h.link.trustedBySsid[wifi.ssid])
        assertTrue(
            h.logs.contains(
                "NETWORK: 手机流量优先——系统保存的同名车机热点不采用为互联网网络（等待本地建议或应用专属网络）",
            ),
        )
    }

    @Test
    fun carModeSuggestionStillAcceptsTrustedSavedHandleWhenNotLocalOnly() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.shellReady = false
        h.link.suggestResult = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val savedNetwork = WifiId("saved-trusted")
        h.link.trustedBySsid[wifi.ssid] = savedNetwork
        h.link.verifiedBySsid[wifi.ssid] = savedNetwork

        val result = h.joiner.joinCarWifi(wifi, shellReady = false)

        assertEquals(CarWifiLink.JoinResult.Joined(savedNetwork), result)
        assertEquals(listOf(false), h.link.suggestedLocalOnly)
        assertEquals(
            listOf(savedNetwork),
            h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().map { it.network },
        )
    }

    @Test
    fun phoneModeWithShellDisabledSkipsForgettingSavedNetworks() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        h.shell.listNetworksOutput =
            """
            Network Id      SSID                         Security type
            12              DIRECT-BMW                   wpa2-psk
            """.trimIndent()
        h.link.suggestResult = true
        val car = WifiId("car-untrusted")
        h.link.verifiedBySsid["DIRECT-BMW"] = car
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertEquals(true, joined)
        assertTrue(h.trace.filterIsInstance<Trace.ShellExec>().isEmpty())
    }

    @Test
    fun carModeSkipsForgettingSavedNetworksBeforeSuggestion() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.shellReady = true
        h.shell.connectNetworkExitCode = 1
        h.shell.listNetworksOutput =
            """
            Network Id      SSID                         Security type
            12              DIRECT-BMW                   wpa2-psk
            """.trimIndent()
        h.link.suggestResult = true
        val car = WifiId("car-trusted")
        h.verifiedNetworkBySsid["DIRECT-BMW"] = car
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertEquals(true, joined)
        assertEquals(listOf(false), h.link.suggestedLocalOnly)
        assertTrue(
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .none { it.command == "cmd wifi list-networks" || it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun phoneModeSuggestionDoesNotQuerySavedNetworks() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.shell.customHandler = { command, _ ->
            if (command == "cmd wifi list-networks") throw IllegalStateException("shizuku died")
            null
        }
        h.link.suggestResult = true
        val car = WifiId("car-untrusted")
        h.link.verifiedBySsid["DIRECT-BMW"] = car
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertEquals(true, joined)
        assertEquals(listOf("DIRECT-BMW"), h.link.suggestedSsids)
        assertTrue(h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi list-networks" })
    }

    @Test
    fun phoneModeSuggestionJoinPreservesUserSavedDuplicate() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.shell.listNetworksOutput =
            """
            Network Id      SSID                         Security type
            33              DIRECT-BMW                   wpa2-psk
            """.trimIndent()
        val car = WifiId("car-untrusted")
        h.link.verifiedBySsid["DIRECT-BMW"] = car
        h.link.suggestResult = true
        val events = mutableListOf<String>()
        h.shell.customHandler = { command, _ ->
            events += "shell:$command"
            when {
                command == "cmd wifi list-networks" -> CarWifiShellResult(0, h.shell.listNetworksOutput)
                command.startsWith("cmd wifi forget-network ") -> CarWifiShellResult(0, "")
                else -> null
            }
        }
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertEquals(true, joined)
        assertFalse(events.any { it.startsWith("shell:cmd wifi forget-network") })
        assertFalse(events.any { it == "shell:cmd wifi list-networks" })
    }

    @Test
    fun carModeSuggestionJoinDoesNotRegisterCleanupOrForget() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.shellReady = true
        h.link.suggestResult = true
        val car = WifiId("car-trusted")
        h.verifiedNetworkBySsid["DIRECT-BMW"] = car
        val events = mutableListOf<String>()
        h.shell.customHandler = { command, _ ->
            events += "shell:$command"
            when {
                command == "cmd wifi list-networks" -> CarWifiShellResult(0, h.shell.listNetworksOutput)
                command.startsWith("cmd wifi forget-network ") -> CarWifiShellResult(0, "")
                else -> null
            }
        }
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertEquals(true, joined)
        assertFalse(events.any { it.startsWith("shell:cmd wifi forget-network") })
    }

    @Test
    fun phoneModeSuggestionJoinWithoutSavedNetworkDoesNotForgetOnCleanup() {
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.shell.listNetworksOutput = "Network Id      SSID                         Security type\n"
        val car = WifiId("car-untrusted")
        h.link.verifiedBySsid["DIRECT-BMW"] = car
        h.link.suggestResult = true
        val events = mutableListOf<String>()
        h.shell.customHandler = { command, _ ->
            events += "shell:$command"
            when {
                command == "cmd wifi list-networks" -> CarWifiShellResult(0, h.shell.listNetworksOutput)
                command.startsWith("cmd wifi forget-network ") -> CarWifiShellResult(0, "")
                else -> null
            }
        }
        val wifi = WifiConfiguration(ssid = "DIRECT-BMW", passphrase = "secret", securityType = 2, channel = 157)
        var joined: Boolean? = null
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertEquals(true, joined)
        assertFalse(events.any { it.startsWith("shell:cmd wifi forget-network") })
        assertFalse(events.any { it == "shell:cmd wifi list-networks" })
    }

    @Test
    fun phoneModeOffersDisconnectOtherWifiAndForcesCarHotspot() {
        val wifi = wifiConfig()
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shell.statusSsid = "Home-WiFi"
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("car-net")
        h.dialogAnswers.addLast(true)

        h.joiner.promptSpecifierFailed(wifi, shellReady = true)

        assertTrue(h.logs.any { it.contains("用户确认临时切换系统 Wi-Fi 到车机热点") })
        assertTrue(
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .any { it.command.startsWith("cmd wifi connect-network ") },
        )
        assertFalse(
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .any { it.command == "cmd wifi disconnect" },
        )
    }

    @Test
    fun disconnectOtherWifiPolicyRequiresPhoneModeShellAndDifferentSsid() {
        assertTrue(shouldOfferDisconnectOtherWifi(true, true, "CAR", "HOME", false))
        assertFalse(shouldOfferDisconnectOtherWifi(true, true, "CAR", "CAR", false))
        assertFalse(shouldOfferDisconnectOtherWifi(true, true, "CAR", null, false))
        assertFalse(shouldOfferDisconnectOtherWifi(true, true, "CAR", "HOME", true))
        assertFalse(shouldOfferDisconnectOtherWifi(false, true, "CAR", "HOME", false))
        assertFalse(shouldOfferDisconnectOtherWifi(true, false, "CAR", "HOME", false))
    }

    @Test
    fun manualWifiSwitchPolicyRequiresNoShellAndDifferentSsid() {
        assertTrue(shouldOfferManualWifiSwitch(false, "CAR", "HOME", false))
        assertFalse(shouldOfferManualWifiSwitch(true, "CAR", "HOME", false))
        assertFalse(shouldOfferManualWifiSwitch(false, "CAR", "CAR", false))
        assertFalse(shouldOfferManualWifiSwitch(false, "CAR", null, false))
        assertFalse(shouldOfferManualWifiSwitch(false, "CAR", "HOME", true))
    }

    @Test
    fun noShizukuOpensWlanSettingsWhenOtherWifiIsDetected() {
        val wifi = wifiConfig()
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        h.shell.statusSsid = "Home-WiFi"
        h.dialogAnswers.addLast(true)

        h.joiner.promptSpecifierFailed(wifi, shellReady = false)

        assertTrue(h.logs.any { it.contains("没有 Shizuku——提示用户手动断开当前 Wi-Fi 后重试") })
        assertEquals(listOf(wifi.passphrase), h.trace.filterIsInstance<Trace.CopyPassphrase>().map { it.passphrase })
        assertTrue(h.trace.filterIsInstance<Trace.OpenWlanSettings>().isNotEmpty())
    }

    @Test
    fun noShizukuCarPriorityAlsoOffersManualWifiSwitch() {
        val wifi = wifiConfig()
        val h = Harness()
        h.preference = CarWifiInternetPreference.CAR
        h.shellReady = false
        h.shell.statusSsid = "Home-WiFi"
        h.dialogAnswers.addLast(true)

        h.joiner.promptSpecifierFailed(wifi, shellReady = false)

        assertTrue(h.logs.any { it.contains("没有 Shizuku——提示用户手动断开当前 Wi-Fi 后重试") })
        assertEquals(listOf(wifi.passphrase), h.trace.filterIsInstance<Trace.CopyPassphrase>().map { it.passphrase })
        assertTrue(h.trace.filterIsInstance<Trace.OpenWlanSettings>().isNotEmpty())
    }

    @Test
    fun temporaryExperimentOffOrNoShizukuOrCarModeKeepsLegacyFlow() {
        val net = WifiId("net-legacy")

        // 1) 开关关闭：PHONE 模式绝不调用临时静默端口，保持建议流程。
        val off = Harness()
        off.preference = CarWifiInternetPreference.PHONE
        off.shellReady = true
        off.temporaryExperimentEnabled = false
        off.link.suggestResult = true
        off.verifiedNetworkBySsid["CarHotspot-5G"] = net
        off.link.verifiedBySsid["CarHotspot-5G"] = net
        off.shell.customHandler = { command, _ ->
            if (command == "cmd wifi start-scan") CarWifiShellResult(0, "") else null
        }
        var joinedOff = false
        off.joiner.autoJoinCarWifi(wifiConfig()) { joinedOff = it }
        assertTrue(joinedOff)
        assertTrue(off.temporaryJoinCalls.isEmpty())
        assertEquals(listOf(true), off.link.suggestedLocalOnly)
        assertTrue(off.logs.none { it.contains("[临时静默]") })

        // 2) 开关开启但 Shizuku 未就绪：不得尝试临时静默。
        val notReady = Harness()
        notReady.preference = CarWifiInternetPreference.PHONE
        notReady.shellReady = false
        notReady.temporaryExperimentEnabled = true
        notReady.link.suggestResult = true
        notReady.verifiedNetworkBySsid["CarHotspot-5G"] = net
        notReady.link.verifiedBySsid["CarHotspot-5G"] = net
        var joinedNotReady = false
        notReady.joiner.autoJoinCarWifi(wifiConfig()) { joinedNotReady = it }
        assertTrue(joinedNotReady)
        assertTrue(notReady.temporaryJoinCalls.isEmpty())

        // 3) 车机网络优先模式完全不受实验开关影响。
        val car = Harness()
        car.preference = CarWifiInternetPreference.CAR
        car.shellReady = true
        car.temporaryExperimentEnabled = true
        val wifi = wifiConfig()
        car.shell.statusSsid = wifi.ssid
        car.verifiedNetworkBySsid[wifi.ssid] = net
        assertEquals(CarWifiLink.JoinResult.Joined(net), car.joiner.joinCarWifi(wifi, shellReady = true))
        assertTrue(car.temporaryJoinCalls.isEmpty())
        assertTrue(car.logs.none { it.contains("[临时静默]") })
        assertTrue(
            car.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi connect-network") },
        )
    }

    @Test
    fun temporaryUserServiceCreatedRegistersOwnedNetIdAndBindsKeepAlive() {
        val wifi = wifiConfig()
        val net = WifiId("net-temp")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(42)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertEquals(1, h.temporaryJoinCalls.size)
        assertEquals(wifi.ssid, h.temporaryJoinCalls.single().ssid)
        assertEquals(wifi.channel, h.temporaryJoinCalls.single().channel)
        val bind = h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().single()
        assertTrue("临时静默路径必须绑定带活跃保活的已核验句柄", bind.keepAlive)
        assertEquals(wifi.ssid, h.state.boundCarSsid)
        assertEquals(net, h.link.currentNetwork)
        assertTrue(h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().isEmpty())
        assertTrue(h.link.suggestedSsids.isEmpty())
        assertTrue(h.logs.any { it.contains("[临时静默]") && it.contains("netId=42") })
        assertTrue(h.joiner.usesOwnedNetworkCleanup())

        h.shell.listNetworksOutput = "Network Id      SSID      Security type\n42  ${wifi.ssid}  wpa2-psk\n"
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(42), h.temporaryForgetCalls)
        assertTrue(
            "UserService forget 成功时不得再执行 cmd forget-network",
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi forget-network 42" },
        )
        assertTrue(h.logs.any { it.contains("会话末已通过 Shizuku 忘记") })
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(42), h.temporaryForgetCalls)
    }

    @Test
    fun temporarySessionEndCleanupFallsBackToCmdForgetWhenServiceFails() {
        val wifi = wifiConfig()
        val net = WifiId("net-temp")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(43)
        }
        h.temporaryForgetResult = false
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)

        h.shell.listNetworksOutput = "Network Id      SSID      Security type\n43  ${wifi.ssid}  wpa2-psk\n"
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(43), h.temporaryForgetCalls)
        assertEquals(
            1,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 43" },
        )
        assertTrue(h.logs.any { it.contains("cmd forget-network 兜底忘记临时 Wi-Fi") })
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(
            1,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 43" },
        )
    }

    @Test
    fun temporaryUserServiceExistingConfigIsNeverOwnedOrForgotten() {
        val wifi = wifiConfig()
        val net = WifiId("net-existing")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Existing(netId = 7, noInternetAccessExpected = true)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertTrue(h.logs.any { it.contains("noInternetAccessExpected=true") })
        assertTrue(h.logs.any { it.contains("不改写、会话末不删除") })
        assertFalse("用户已保存同名配置不得登记自动清理", h.joiner.usesOwnedNetworkCleanup())
        h.shell.listNetworksOutput = "Network Id      SSID      Security type\n7  ${wifi.ssid}  wpa2-psk\n"
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertTrue(h.temporaryForgetCalls.isEmpty())
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun temporaryUserServiceUnavailableFallsBackToCmdWithDAndHFlags() {
        val wifi = wifiConfig()
        val net = WifiId("net-cmd")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.supportsHiddenSsidFlag = true
        h.shell.statusSsid = "Office-WiFi"
        h.shell.listNetworksOutput = header
        h.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Unavailable("configured_networks_unavailable"))
        h.shell.customHandler = { command, _ ->
            when {
                command.startsWith("cmd wifi connect-network ") -> {
                    h.shell.listNetworksOutput = header + "55  ${wifi.ssid}  wpa2-psk\n"
                    h.shell.statusSsid = wifi.ssid
                    CarWifiShellResult(0, "")
                }

                else -> null
            }
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertEquals(1, h.temporaryJoinCalls.size)
        val connectCommand =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .first { it.startsWith("cmd wifi connect-network ") }
        assertTrue(connectCommand.contains(" -r none"))
        assertTrue(connectCommand.contains(" -d"))
        assertTrue(connectCommand.contains(" -h"))
        assertTrue(
            h.trace
                .filterIsInstance<Trace.BindVerifiedAndRegister>()
                .single()
                .keepAlive,
        )
        assertTrue(h.logs.any { it.contains("[临时静默] 已登记本应用创建的临时 Wi-Fi（netId=55") })

        // cmd 来源必须直接走 cmd forget：即使存活的 UserService 会返回 NOT_OWNED 也不先询问它。
        h.temporaryForgetOutcome = CarWifiTemporaryForgetResult.REJECTED_NOT_OWNED
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertTrue("cmd 来源不得被 UserService 的 NOT_OWNED 拒绝", h.temporaryForgetCalls.isEmpty())
        assertEquals(
            1,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 55" },
        )
        assertTrue(h.logs.any { it.contains("已通过 cmd forget-network") })
    }

    @Test
    fun temporaryCmdFallbackOmitsHiddenFlagBelowApi33() {
        val wifi = wifiConfig()
        val net = WifiId("net-cmd")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.supportsHiddenSsidFlag = false
        h.shell.statusSsid = "Office-WiFi"
        h.shell.listNetworksOutput = header
        h.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Unavailable("configured_networks_unavailable"))
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network ")) {
                h.shell.listNetworksOutput = header + "56  ${wifi.ssid}  wpa2-psk\n"
                h.shell.statusSsid = wifi.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        val command =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .first { it.startsWith("cmd wifi connect-network ") }
        assertTrue(command.contains(" -d"))
        assertFalse(command.contains(" -h"))
    }

    @Test
    fun temporaryCmdFallbackDoesNotMutatePreExistingUserConfigAndFallsBack() {
        val wifi = wifiConfig()
        val net = WifiId("net-suggest")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.shell.listNetworksOutput = header + "3  ${wifi.ssid}  wpa2-psk\n"
        h.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Unavailable("configured_networks_unavailable"))
        h.link.suggestResult = true
        h.verifiedNetworkBySsid[wifi.ssid] = net
        h.link.verifiedBySsid[wifi.ssid] = net
        h.shell.customHandler = { command, _ ->
            if (command == "cmd wifi start-scan") CarWifiShellResult(0, "") else null
        }
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertTrue(h.logs.any { it.contains("系统已存在用户保存的同名配置") })
        assertTrue(h.logs.any { it.contains("回退手机流量优先默认流程") })
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi connect-network") },
        )
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
        )
        assertEquals(listOf(true), h.link.suggestedLocalOnly)
    }

    @Test
    fun temporaryCreatedJoinTimeoutForgetsOwnedNetIdAndFallsBack() {
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Created(77))
        h.temporaryForgetResult = false
        h.shell.listNetworksOutput = header + "77  ${wifi.ssid}  wpa2-psk\n"
        h.link.suggestResult = false
        h.link.nextJoinResult = CarWifiLink.JoinResult.Unavailable
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertFalse(joined)
        assertEquals(listOf(77), h.temporaryForgetCalls)
        assertEquals(
            1,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 77" },
        )
        assertTrue(h.logs.any { it.contains("回退手机流量优先默认流程") })
    }

    @Test
    fun temporaryMissingVerifiedHandleForgetsOwnedNetIdWithoutWildcardBind() {
        val wifi = wifiConfig()
        val net = WifiId("net-suggest")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(78)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = null
        h.link.suggestResult = true
        h.shell.listNetworksOutput = header + "78  ${wifi.ssid}  wpa2-psk\n"
        h.link.onSuggestCarPlayNetwork = { _, _, _, _ -> true }
        h.shell.customHandler = { command, _ ->
            if (command == "cmd wifi start-scan") CarWifiShellResult(0, "") else null
        }
        h.onSleep = { _, count ->
            if (count == 1) {
                h.verifiedNetworkBySsid[wifi.ssid] = net
                h.link.verifiedBySsid[wifi.ssid] = net
            }
        }
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertEquals(listOf(78), h.temporaryForgetCalls)
        assertTrue(h.logs.any { it.contains("已连在车机热点但拿不到核验过的 Network 句柄") })
        assertTrue(
            "回退建议成功后绑定保持非保活路径（由默认流程负责）",
            h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().none { it.keepAlive },
        )
    }

    @Test
    fun temporaryAlreadyOnTargetBindsKeepAliveWithoutCreatingConfig() {
        val wifi = wifiConfig()
        val net = WifiId("net-already")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = wifi.ssid
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertTrue(h.temporaryJoinCalls.isEmpty())
        assertTrue(
            h.trace
                .filterIsInstance<Trace.BindVerifiedAndRegister>()
                .single()
                .keepAlive,
        )
        assertEquals(net, h.link.currentNetwork)
    }

    @Test
    fun autoWithoutShizukuUsesTrustedSuggestionAndAllowsExistingSystemWifi() {
        val wifi = wifiConfig()
        val net = WifiId("net-auto")

        // AUTO + 无 Shizuku：解析为系统默认规则，提交 trusted（localOnly=false）建议。
        val suggested = Harness()
        suggested.preference = CarWifiInternetPreference.AUTO
        suggested.shellReady = false
        suggested.link.suggestResult = true
        suggested.verifiedNetworkBySsid[wifi.ssid] = net
        suggested.link.verifiedBySsid[wifi.ssid] = net
        var joinedSuggestion = false
        suggested.joiner.autoJoinCarWifi(wifi) { joinedSuggestion = it }
        assertTrue(joinedSuggestion)
        assertEquals(listOf(false), suggested.link.suggestedLocalOnly)
        assertTrue(suggested.logs.contains("NETWORK: 互联网优先=自动（无 Shizuku→系统默认规则）"))
        assertTrue(suggested.temporaryJoinCalls.isEmpty())

        // AUTO + 无 Shizuku：允许直接复用系统已经连接的同一局域网 Wi-Fi。
        val existing = Harness()
        existing.preference = CarWifiInternetPreference.AUTO
        existing.shellReady = false
        existing.link.apiSsid = wifi.ssid
        existing.link.suggestResult = false
        existing.link.verifiedBySsid[wifi.ssid] = net
        existing.verifiedNetworkBySsid[wifi.ssid] = net
        val joinedExisting = existing.joiner.joinCarWifi(wifi, shellReady = false)
        assertEquals(CarWifiLink.JoinResult.Joined(net), joinedExisting)
        assertTrue(existing.logs.any { it.contains("系统已连接同一局域网") })
        assertTrue(existing.logs.contains("NETWORK: 互联网优先=自动（无 Shizuku→系统默认规则）"))
        assertTrue(existing.temporaryJoinCalls.isEmpty())
    }

    @Test
    fun autoWithShizukuAndExperimentOnUsesTemporarySilentWifiJoin() {
        val wifi = wifiConfig()
        val net = WifiId("net-auto-temp")
        val h = Harness()
        h.preference = CarWifiInternetPreference.AUTO
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(91)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertEquals(1, h.temporaryJoinCalls.size)
        assertTrue(
            h.trace
                .filterIsInstance<Trace.BindVerifiedAndRegister>()
                .single()
                .keepAlive,
        )
        assertTrue(h.logs.contains("NETWORK: 互联网优先=自动（Shizuku 就绪→手机流量优先）"))
        assertTrue(h.logs.any { it.contains("[临时静默] 已创建临时 Wi-Fi 配置（netId=91") })
        assertTrue(h.trace.filterIsInstance<Trace.JoinCarPlayNetwork>().isEmpty())
    }

    @Test
    fun explicitPhoneWithoutShizukuStillEnforcesPhoneOnlyPolicy() {
        val wifi = wifiConfig()
        val net = WifiId("net-phone-only")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = false
        h.link.suggestResult = true
        h.verifiedNetworkBySsid[wifi.ssid] = net
        h.link.verifiedBySsid[wifi.ssid] = net
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertEquals(listOf(true), h.link.suggestedLocalOnly)
        assertTrue(h.logs.contains("NETWORK: 互联网优先=手机流量（车机热点仅绑定本进程）"))
        assertTrue(h.temporaryJoinCalls.isEmpty())

        // 明确 PHONE 且无 Shizuku 时不得启用 allowExistingSystemWifi 捷径。
        val noAdopt = Harness()
        noAdopt.preference = CarWifiInternetPreference.PHONE
        noAdopt.shellReady = false
        noAdopt.link.apiSsid = wifi.ssid
        noAdopt.link.suggestResult = false
        noAdopt.link.nextJoinResult = CarWifiLink.JoinResult.Unavailable
        noAdopt.link.verifiedBySsid[wifi.ssid] = net
        noAdopt.verifiedNetworkBySsid[wifi.ssid] = net
        assertEquals(
            CarWifiLink.JoinResult.Unavailable,
            noAdopt.joiner.joinCarWifi(wifi, shellReady = false),
        )
        assertTrue(noAdopt.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
    }

    @Test
    fun temporaryJoinClearsOwnSuggestionBeforeServiceAndCmdFallback() {
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"

        // UserService 路径：调用 temporaryWifiJoin 之前清理本应用为同一 SSID 提交的建议。
        val service = Harness()
        service.preference = CarWifiInternetPreference.PHONE
        service.shellReady = true
        service.temporaryExperimentEnabled = true
        service.shell.statusSsid = "Office-WiFi"
        service.temporaryJoinHandler = { _, _, _, _ ->
            service.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(101)
        }
        service.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-clear-service")
        var joinedService = false
        service.joiner.autoJoinCarWifi(wifi) { joinedService = it }
        assertTrue(joinedService)
        val clearBeforeService =
            service.trace.indexOfFirst { it is Trace.ClearCarPlaySuggestions && it.ssid == wifi.ssid }
        val temporaryJoinIndex = service.trace.indexOfFirst { it is Trace.TemporaryJoin }
        assertTrue("临时静默入网前必须清理本应用同名建议", clearBeforeService >= 0)
        assertTrue("清理建议必须发生在 temporaryWifiJoin 之前", clearBeforeService < temporaryJoinIndex)

        // cmd 兜底路径：在 connect-network 兜底前同样清理本应用建议。
        val fallback = Harness()
        fallback.preference = CarWifiInternetPreference.PHONE
        fallback.shellReady = true
        fallback.temporaryExperimentEnabled = true
        fallback.shell.statusSsid = "Office-WiFi"
        fallback.shell.listNetworksOutput = header
        fallback.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Unavailable("configured_networks_unavailable"))
        fallback.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network ")) {
                fallback.shell.listNetworksOutput = header + "102  ${wifi.ssid}  wpa2-psk\n"
                fallback.shell.statusSsid = wifi.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        fallback.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-clear-cmd")
        var joinedFallback = false
        fallback.joiner.autoJoinCarWifi(wifi) { joinedFallback = it }
        assertTrue(joinedFallback)
        val fallbackTempIndex = fallback.trace.indexOfFirst { it is Trace.TemporaryJoin }
        val connectIndex =
            fallback.trace.indexOfFirst {
                it is Trace.ShellExec && it.command.startsWith("cmd wifi connect-network ")
            }
        val clearIndices =
            fallback.trace.withIndex().mapNotNull { (index, entry) ->
                if (entry is Trace.ClearCarPlaySuggestions && entry.ssid == wifi.ssid) index else null
            }
        assertTrue(
            "应在 temporaryWifiJoin 前清理建议",
            clearIndices.any { it < fallbackTempIndex },
        )
        assertTrue(
            "应在 cmd connect-network 兜底前清理建议",
            clearIndices.any { it in (fallbackTempIndex + 1) until connectIndex },
        )
    }

    @Test
    fun autoResolutionStaysFrozenWhenShellReadyFlipsMidSession() {
        val wifi = wifiConfig()
        val net = WifiId("net-frozen")

        // 会话开始 Shizuku 就绪 -> 冻结为 PHONE；随后 binder 掉线也不得翻成 CAR。
        val phoneFrozen = Harness()
        phoneFrozen.preference = CarWifiInternetPreference.AUTO
        phoneFrozen.effectiveResolutionReady = true
        phoneFrozen.shellReady = false // 会话中途 Shizuku 变为不可用
        phoneFrozen.link.suggestResult = true
        phoneFrozen.verifiedNetworkBySsid[wifi.ssid] = net
        phoneFrozen.link.verifiedBySsid[wifi.ssid] = net
        var joinedPhone = false
        phoneFrozen.joiner.autoJoinCarWifi(wifi) { joinedPhone = it }
        assertTrue(joinedPhone)
        assertEquals("冻结为 PHONE 后仍须走 phone-only localOnly=true", listOf(true), phoneFrozen.link.suggestedLocalOnly)
        assertTrue(phoneFrozen.logs.contains("NETWORK: 互联网优先=自动（Shizuku 就绪→手机流量优先）"))
        assertTrue(phoneFrozen.logs.none { it.contains("无 Shizuku→系统默认规则") })

        // 会话开始无 Shizuku -> 冻结为 CAR；随后 Shizuku 启动也不得翻成 PHONE / 临时静默。
        val carFrozen = Harness()
        carFrozen.preference = CarWifiInternetPreference.AUTO
        carFrozen.effectiveResolutionReady = false
        carFrozen.shellReady = true // 会话中途 Shizuku 变为可用
        carFrozen.temporaryExperimentEnabled = true
        carFrozen.shell.statusSsid = "Office-WiFi"
        carFrozen.shell.connectUpdatesStatusSsidTo = wifi.ssid
        carFrozen.link.suggestResult = true
        carFrozen.verifiedNetworkBySsid[wifi.ssid] = net
        carFrozen.link.verifiedBySsid[wifi.ssid] = net
        var joinedCar = false
        carFrozen.joiner.autoJoinCarWifi(wifi) { joinedCar = it }
        assertTrue(joinedCar)
        assertTrue("冻结为 CAR 后不得因 Shizuku 启动改走临时静默", carFrozen.temporaryJoinCalls.isEmpty())
        assertTrue(
            "AUTO 冻结为 CAR 后中途 Shizuku 就绪不得走 system-level/silent connect-network 路径",
            carFrozen.trace
                .filterIsInstance<Trace.ShellExec>()
                .none { it.command.startsWith("cmd wifi connect-network") },
        )
        assertTrue(carFrozen.logs.contains("NETWORK: 互联网优先=自动（无 Shizuku→系统默认规则）"))
        assertTrue(carFrozen.logs.none { it.contains("Shizuku 就绪→手机流量优先") })
        assertEquals("AUTO 冻结为 CAR 后沿用 trusted 系统默认 WLAN 规则", listOf(false), carFrozen.link.suggestedLocalOnly)
    }

    @Test
    fun temporarySilentPathRejectsWrongBandAndFallsBackBandConstrained() {
        val wifi = wifiConfig(channel = 36)
        val wrongBand = WifiId("net-wrong-band")
        val correct = WifiId("net-correct-band")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(201)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = wrongBand
        h.link.frequencies[wrongBand] = 2462 // 2.4GHz，与目标 5GHz 信道 36 不符
        h.shell.listNetworksOutput = header + "201  ${wifi.ssid}  wpa2-psk\n"
        h.link.suggestResult = false
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(correct)
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertEquals("错频段临时配置必须立即清理 owned netId", listOf(201), h.temporaryForgetCalls)
        assertTrue(h.logs.any { it.contains("不在目标频段") })
        assertTrue(
            "错频段回退必须走带频段约束的 suggestion/specifier 流程",
            h.trace
                .filterIsInstance<Trace.JoinCarPlayNetwork>()
                .single()
                .requireReceiverBand,
        )
        assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().none { it.keepAlive })
        assertEquals(correct, h.link.currentNetwork)
    }

    @Test
    fun temporaryFastPathDoesNotReuseAlreadyBoundWrongBandNetwork() {
        val wifi = wifiConfig(channel = 36)
        val wrongBand = WifiId("net-bound-wrong-band")
        val correct = WifiId("net-correct-band")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = wifi.ssid
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = wrongBand
        h.link.frequencies[wrongBand] = 2462
        h.verifiedNetworkBySsid[wifi.ssid] = wrongBand
        h.link.suggestResult = false
        h.link.nextJoinResult = CarWifiLink.JoinResult.Joined(correct)
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertTrue(joined)
        assertTrue(h.logs.any { it.contains("已绑定的同名网络不在目标频段") })
        assertTrue(h.logs.none { it.contains("跳过重复加入") })
        assertTrue(
            h.trace
                .filterIsInstance<Trace.JoinCarPlayNetwork>()
                .single()
                .requireReceiverBand,
        )
        assertEquals(correct, h.link.currentNetwork)
    }

    @Test
    fun temporaryForceRejoinSnapshotsBeforeHandlesBeforeInitiatingJoin() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(channel = 36, securityType = 2)
        val oldNet = WifiId("net-old")
        val newNet = WifiId("net-new")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.verifiedNetworkBySsid[wifi.ssid] = oldNet
        h.link.liveIdentity = LiveWifiIdentity(setOf(2, 3), 36)
        h.shell.listNetworksOutput = header + "301  ${wifi.ssid}  wpa2-psk\n"
        h.temporaryJoinHandler = { _, _, _, _ ->
            // 快速重连：associate 一启动就回调/呈现新句柄。
            h.verifiedNetworkBySsid[wifi.ssid] = newNet
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(301)
        }

        val result =
            h.joiner.joinCarWifi(
                wifi,
                shellReady = true,
                targetBinding = "car-a",
                forceRejoin = true,
                endpointFingerprint = "fp",
            )

        assertEquals(CarWifiLink.JoinResult.Joined(newNet), result)
        assertTrue(h.logs.none { it.contains("无法证明本轮已关联到新网络") })
        val bind = h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().single()
        assertTrue(bind.keepAlive)
        assertEquals(newNet, bind.network)
    }

    @Test
    fun temporarySilentPathSkipsUnsupportedSecurityTypesWithoutCmdFallback() {
        val header = "Network Id      SSID      Security type\n"
        for (security in listOf(1, 5)) {
            val wifi = wifiConfig(passphrase = syntheticWifiFixture("unsupported"), securityType = security)
            val h = Harness()
            h.preference = CarWifiInternetPreference.PHONE
            h.shellReady = true
            h.temporaryExperimentEnabled = true
            h.shell.statusSsid = "Office-WiFi"
            h.shell.listNetworksOutput = header
            h.link.suggestResult = false
            h.link.nextJoinResult = CarWifiLink.JoinResult.Unavailable
            var joined = false

            h.joiner.autoJoinCarWifi(wifi) { joined = it }

            assertFalse(joined)
            assertTrue("securityType=$security 不得调用 UserService", h.temporaryJoinCalls.isEmpty())
            assertTrue(
                "securityType=$security 不得落入 cmd wifi connect-network 兜底",
                h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi connect-network") },
            )
            assertTrue(
                "securityType=$security 不得创建后遗忘配置",
                h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
            )
            assertTrue(h.logs.any { it.contains("不支持临时静默入网") })
            assertEquals(header, h.shell.listNetworksOutput)
        }
    }

    @Test
    fun temporaryImmediateCleanupSkipsForgetWhenOwnershipRecheckFails() {
        val wifi = wifiConfig()
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(88)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = null
        // 同一 netId 已被系统复用为其它 SSID：立即清理复核必须跳过 forget。
        h.shell.listNetworksOutput = header + "88  UserHome  wpa2-psk\n"
        h.link.suggestResult = false
        h.link.nextJoinResult = CarWifiLink.JoinResult.Unavailable
        var joined = false

        h.joiner.autoJoinCarWifi(wifi) { joined = it }

        assertFalse(joined)
        assertTrue(h.temporaryForgetCalls.isEmpty())
        assertTrue(h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") })
        assertTrue(h.logs.any { it.contains("立即清理前复核发现 netId 已被用户编辑/复用或不存在——跳过 forget") })
        assertEquals("复核失败移除临时登记时必须释放 Shizuku 侧 token 跟踪", listOf(88), h.releasedTemporaryTracking)
        assertFalse(h.joiner.usesOwnedNetworkCleanup())
    }

    @Test
    fun internetNetworkDefaultRemainsPhoneWhileAutoStaysExplicitOption() {
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.DEFAULT)
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.parse(null))
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.parse(""))
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.parse("unexpected"))
        assertEquals(InternetNetwork.AUTO, InternetNetworkPrefs.parse("auto"))
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.parse("phone"))
        assertEquals(InternetNetwork.CAR, InternetNetworkPrefs.parse("car"))
    }

    @Test
    fun temporaryExistingConfigWithoutCurrentConnectionFallsBackWithoutSystemConnectOrWait() {
        val wifi = wifiConfig()
        val net = WifiId("net-phone-fallback")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            CarWifiTemporaryJoinResult.Existing(netId = 7, noInternetAccessExpected = false)
        }
        h.link.suggestResult = true
        h.verifiedNetworkBySsid[wifi.ssid] = net
        h.link.verifiedBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        assertTrue(h.logs.any { it.contains("不改写、会话末不删除") })
        assertTrue(h.logs.any { it.contains("不调用系统级 connect") })
        assertEquals("Existing 未连接时不得等待 25s", 0, h.sleepCount)
        assertEquals(listOf(true), h.link.suggestedLocalOnly)
        assertTrue(h.temporaryForgetCalls.isEmpty())
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none {
                it.command.startsWith("cmd wifi connect-network") || it.command.startsWith("cmd wifi forget-network")
            },
        )
    }

    @Test
    fun temporaryExistingWhenAlreadyConnectedBindsWithKeepAliveWithoutOwnership() {
        val wifi = wifiConfig()
        val net = WifiId("net-existing-connected")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Existing(netId = 7, noInternetAccessExpected = true)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        val bind = h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().single()
        assertTrue("已连接 Existing 绑定也必须启用保活", bind.keepAlive)
        assertTrue(h.logs.any { it.contains("noInternetAccessExpected=true") })
        assertTrue(h.temporaryForgetCalls.isEmpty())
        assertFalse(h.joiner.usesOwnedNetworkCleanup())
    }

    @Test
    fun temporaryAlreadyBoundFastPathEnsuresKeepAlive() {
        val wifi = wifiConfig()
        val net = WifiId("net-fast-bound")
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = wifi.ssid
        h.state.boundCarSsid = wifi.ssid
        h.link.currentNetwork = net
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        assertTrue(h.temporaryJoinCalls.isEmpty())
        val bind = h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().single()
        assertTrue("AlreadyBound 临时路径必须重新确认 keep-alive", bind.keepAlive)
        assertEquals(net, h.link.currentNetwork)
    }

    @Test
    fun temporaryServiceLeftoverKeepsThePreviousSecurityDuringCleanup() {
        val harness = Harness()
        val wifi = wifiConfig(ssid = "Smartphone_connect_FENGLANDA", securityType = 3)
        val sae = WifiSavedNetworks.securityCandidates(4).single()
        harness.preference = CarWifiInternetPreference.PHONE
        harness.temporaryExperimentEnabled = true
        harness.forceWpa3LongName = true
        harness.shell.statusSsid = "Other"
        harness.shell.listNetworksOutput = "Network Id      SSID      Security type\n67  ${wifi.ssid}  $sae\n"
        harness.verifiedNetworkBySsid[wifi.ssid] = WifiId("first")
        harness.temporaryJoinHandler = { _, _, security, _ ->
            assertEquals(4, security)
            harness.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(67)
        }
        harness.joiner.autoJoinCarWifi(wifi) { assertTrue(it) }
        assertTrue(harness.temporaryForgetCalls.isEmpty())
        harness.link.release()
        harness.forceWpa3LongName = false
        harness.shell.statusSsid = "Other"
        harness.temporaryJoinHandler = { _, _, security, _ ->
            assertEquals(3, security)
            CarWifiTemporaryJoinResult.Unavailable("leftover_cleanup_failed", cleanupNetId = 67)
        }
        harness.joiner.autoJoinCarWifi(wifi) {}
        assertEquals(listOf(67), harness.temporaryForgetCalls)
    }

    @Test
    fun temporaryServiceRollbackDoesNotForgetAnSaeReplacementForAPskRequest() {
        val wifi = wifiConfig(securityType = 3)
        val harness = Harness()
        harness.preference = CarWifiInternetPreference.PHONE
        harness.shellReady = true
        harness.temporaryExperimentEnabled = true
        harness.shell.statusSsid = "Office-WiFi"
        harness.temporaryJoinHandler = { _, _, security, _ ->
            assertEquals(3, security)
            CarWifiTemporaryJoinResult.Failed("connect_timeout", cleanupNetId = 66)
        }
        val sae = WifiSavedNetworks.securityCandidates(4).single()
        harness.shell.listNetworksOutput = "Network Id      SSID      Security type\n66  ${wifi.ssid}  $sae\n"
        harness.joiner.autoJoinCarWifi(wifi) {}
        harness.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertTrue(harness.logs.any { it.contains("已登记本应用创建的临时 Wi-Fi（netId=66") })
        assertTrue(harness.temporaryForgetCalls.isEmpty())
    }

    @Test
    fun temporaryServiceFailureCleanupNetIdIsRegisteredAndCleaned() {
        val wifi = wifiConfig()
        val net = WifiId("net-fallback-after-cleanup")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryWifiJoinResults.add(
            CarWifiTemporaryJoinResult.Failed("connect_timeout", cleanupNetId = 66),
        )
        h.shell.listNetworksOutput = header + "66  ${wifi.ssid}  wpa2-psk\n"
        h.link.suggestResult = true
        h.verifiedNetworkBySsid[wifi.ssid] = net
        h.link.verifiedBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        assertTrue(h.logs.any { it.contains("已登记本应用创建的临时 Wi-Fi（netId=66") })
        assertEquals(listOf(66), h.temporaryForgetCalls)
        assertTrue(
            "服务失败但已返回 cleanup netId 时必须由上层清理/登记，不得遗留含凭据配置",
            h.logs.any { it.contains("已清理 UserService 失败回滚遗留配置（netId=66）") },
        )
    }

    @Test
    fun temporaryRejectedForgetDoesNotFallBackToCmdForgetUserConfig() {
        val wifi = wifiConfig()
        val net = WifiId("net-suggest-after-reject")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(44)
        }
        h.temporaryForgetOutcome = CarWifiTemporaryForgetResult.REJECTED_NOT_OWNED
        h.shell.listNetworksOutput = header + "44  ${wifi.ssid}  wpa2-psk\n"
        h.verifiedNetworkBySsid[wifi.ssid] = null
        h.link.suggestResult = true
        h.link.onSuggestCarPlayNetwork = { _, _, _, _ ->
            h.verifiedNetworkBySsid[wifi.ssid] = net
            h.link.verifiedBySsid[wifi.ssid] = net
            true
        }
        h.link.verifiedBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        assertEquals(listOf(44), h.temporaryForgetCalls)
        assertTrue(h.logs.any { it.contains("拒绝忘记非本服务创建的 netId=44") })
        assertTrue(
            "服务拒绝未知 netId 时不得回退 cmd forget-network",
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi forget-network") },
        )
    }

    @Test
    fun explicitPhoneAndCarRemainUnaffectedByMidSessionShizukuChanges() {
        val wifi = wifiConfig()
        val net = WifiId("net-explicit")

        // 显式 PHONE：会话开始无 Shizuku（策略冻结 ready=false），中途就绪也不得开启临时静默。
        val phone = Harness()
        phone.preference = CarWifiInternetPreference.PHONE
        phone.effectiveResolutionReady = false
        phone.shellReady = true
        phone.temporaryExperimentEnabled = true
        phone.link.suggestResult = true
        phone.verifiedNetworkBySsid[wifi.ssid] = net
        phone.link.verifiedBySsid[wifi.ssid] = net
        var joinedPhone = false
        phone.joiner.autoJoinCarWifi(wifi) { joinedPhone = it }
        assertTrue(joinedPhone)
        assertTrue(phone.temporaryJoinCalls.isEmpty())
        assertEquals(listOf(true), phone.link.suggestedLocalOnly)

        // 显式 CAR：会话开始无 Shizuku（策略冻结 ready=false），中途就绪也不得改走系统级 connect-network。
        val car = Harness()
        car.preference = CarWifiInternetPreference.CAR
        car.effectiveResolutionReady = false
        car.shellReady = true
        car.temporaryExperimentEnabled = true
        car.link.suggestResult = true
        car.verifiedNetworkBySsid[wifi.ssid] = net
        car.link.verifiedBySsid[wifi.ssid] = net
        var joinedCar = false
        car.joiner.autoJoinCarWifi(wifi) { joinedCar = it }
        assertTrue(joinedCar)
        assertTrue(car.temporaryJoinCalls.isEmpty())
        assertTrue(
            car.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi connect-network") },
        )
        assertEquals(listOf(false), car.link.suggestedLocalOnly)

        // 显式 CAR 会话开始 Shizuku 就绪、中途掉线：不能执行 cmd，但仍沿用 CAR 的系统默认规则建议。
        val carLost = Harness()
        carLost.preference = CarWifiInternetPreference.CAR
        carLost.effectiveResolutionReady = true
        carLost.shellReady = false
        carLost.link.suggestResult = true
        carLost.verifiedNetworkBySsid[wifi.ssid] = net
        carLost.link.verifiedBySsid[wifi.ssid] = net
        var joinedLost = false
        carLost.joiner.autoJoinCarWifi(wifi) { joinedLost = it }
        assertTrue(joinedLost)
        assertTrue(
            carLost.trace.filterIsInstance<Trace.ShellExec>().none { it.command.startsWith("cmd wifi connect-network") },
        )
        assertEquals(listOf(false), carLost.link.suggestedLocalOnly)
    }

    @Test
    fun weatherRepositoryUsesSessionFrozenEffectiveProviderNotLivePrefsOrShizuku() {
        val code = SourceTree.scan("ui/car/DashboardWeatherRepository.kt").code
        assertFalse("天气选网不得每次重读偏好", code.contains("InternetNetworkPrefs"))
        assertFalse("天气选网不得每次重读 live Shizuku 状态", code.contains("ShizukuGate"))
        assertFalse("天气选网不得重新解析 AUTO", code.contains("InternetNetworkPolicy.effective("))
        assertTrue("天气选网必须通过注入/冻结的 effective provider", code.contains("effectivePreferenceProvider()"))
    }

    @Test
    fun temporaryCmdFallbackAcceptsHyperOsDualTransitionRowsAndCleansOwnedNetId() {
        val wifi = wifiConfig(securityType = 2)
        val net = WifiId("net-hyperos-dual")
        val header = "Network Id      SSID      Security type\n"
        val saeToken = WifiSavedNetworks.securityCandidates(4).first()
        val dualRows =
            header +
                "86  ${wifi.ssid}  wpa2-psk\n" +
                "86  ${wifi.ssid}  ${saeToken.uppercase()}^\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.supportsHiddenSsidFlag = true
        h.shell.statusSsid = "Office-WiFi"
        h.shell.listNetworksOutput = header
        h.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Unavailable("service_not_ready"))
        h.shell.customHandler = { command, _ ->
            when {
                command.startsWith("cmd wifi connect-network ") -> {
                    h.shell.listNetworksOutput = dualRows
                    h.shell.statusSsid = wifi.ssid
                    CarWifiShellResult(0, "")
                }

                else -> null
            }
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        assertTrue(
            "同 netId 的 WPA2/WPA3 双行输出必须登记 cmd 兜底临时配置",
            h.logs.any { it.contains("已登记本应用创建的临时 Wi-Fi（netId=86") },
        )
        assertTrue(
            h.logs.none { it.contains("cmd 兜底新增配置的 security 与本轮目标不一致") },
        )

        // 真实语义：cmd 来源不请求 UserService；即使服务会拒绝为 NOT_OWNED 也直接 cmd forget。
        h.temporaryForgetOutcome = CarWifiTemporaryForgetResult.REJECTED_NOT_OWNED
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertTrue(h.temporaryForgetCalls.isEmpty())
        assertEquals(
            1,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 86" },
        )
        assertTrue(h.logs.any { it.contains("已通过 cmd forget-network") })
    }

    @Test
    fun temporaryCmdFallbackRejectsNonTargetOnlySecurityRows() {
        val wifi = wifiConfig(securityType = 2)
        val net = WifiId("net-wrong-security")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.supportsHiddenSsidFlag = true
        h.shell.statusSsid = "Office-WiFi"
        h.shell.listNetworksOutput = header
        h.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Unavailable("service_not_ready"))
        h.shell.customHandler = { command, _ ->
            when {
                command.startsWith("cmd wifi connect-network ") -> {
                    // 只有 open 行，与目标 WPA2(2) 不匹配：必须拒绝登记，防误删用户配置。
                    h.shell.listNetworksOutput = header + "86  ${wifi.ssid}  open\n"
                    h.shell.statusSsid = wifi.ssid
                    CarWifiShellResult(0, "")
                }

                else -> null
            }
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        assertTrue(
            h.logs.any { it.contains("cmd 兜底新增配置的 security 与本轮目标不一致——不登记自动清理") },
        )
        assertTrue(
            h.logs.none { it.contains("已登记本应用创建的临时 Wi-Fi（netId=86") },
        )
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertTrue(h.temporaryForgetCalls.isEmpty())
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none {
                it.command.startsWith("cmd wifi forget-network 86")
            },
        )
    }

    @Test
    fun identityCmdPathAcceptsHyperOsDualTransitionRowsAndCleansOwnedNetId() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val wifi = wifiConfig(securityType = 2)
        val header = "Network Id      SSID      Security type\n"
        val saeToken = WifiSavedNetworks.securityCandidates(4).first()
        val dualRows =
            header +
                "9  ${wifi.ssid}  wpa2-psk\n" +
                "9  ${wifi.ssid}  ${saeToken.uppercase()}^\n"
        val h = Harness()
        h.shell.statusSsid = "Office-WiFi"
        h.shell.listNetworksOutput = header
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.shell.customHandler = { command, _ ->
            when {
                command.startsWith("cmd wifi connect-network ") -> {
                    h.shell.listNetworksOutput = dualRows
                    h.shell.statusSsid = wifi.ssid
                    CarWifiShellResult(0, "")
                }

                command.startsWith("cmd wifi forget-network ") -> {
                    val id = command.removePrefix("cmd wifi forget-network ").trim()
                    h.shell.listNetworksOutput =
                        h.shell.listNetworksOutput
                            .lineSequence()
                            .filterNot { it.trim().startsWith("$id ") }
                            .joinToString("\n")
                    CarWifiShellResult(0, "")
                }

                else -> null
            }
        }
        h.verifiedNetworkBySsid[wifi.ssid] = WifiId("net-id-dual")
        h.joiner.specifierDeepFallback(wifi.copy(observation = ReceiverObservation("car-a", 1, 1)))

        assertTrue(
            "身份 cmd 路径也必须接受同 netId 双行过渡输出",
            h.logs.contains("WIFI: [身份] 已登记 1 个 App 自建 Wi-Fi 配置（binding 与 security 已确认）"),
        )
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        val forgets =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .filter { it.startsWith("cmd wifi forget-network ") }
        assertEquals(listOf("cmd wifi forget-network 9"), forgets)
        assertTrue(h.logs.contains("WIFI: [身份] 会话末已清理 1 个本进程创建的 Wi-Fi 配置"))
    }

    @Test
    fun temporaryServiceRestartAllowsSafeCmdCleanupAfterStillOwnedRecheck() {
        val wifi = wifiConfig()
        val net = WifiId("net-service-restart")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(100)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        h.shell.listNetworksOutput = header + "100  ${wifi.ssid}  wpa2-psk\n"
        h.temporaryForgetOutcome = CarWifiTemporaryForgetResult.SERVICE_RESTARTED

        h.joiner.cleanupOwnedNetworksAtSessionEnd()

        assertEquals(listOf(100), h.temporaryForgetCalls)
        assertTrue(h.logs.any { it.contains("Shizuku 服务实例已重启（netId=100）") })
        assertEquals(
            "服务实例重启后经 stillOwned 复核允许安全 cmd forget",
            1,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 100" },
        )
        assertTrue(h.logs.any { it.contains("会话末已通过 cmd forget-network") })
    }

    @Test
    fun temporaryServiceRestartCmdFallbackStillSkipsNetIdReusedByUser() {
        val wifi = wifiConfig()
        val net = WifiId("net-service-restart-reused")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(101)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)

        // 前两次 list（清理快照 + loop 复核）仍归属；服务返回重启后再复核发现 netId 已被用户复用。
        var listCalls = 0
        h.shell.customHandler = { command, _ ->
            if (command == "cmd wifi list-networks") {
                listCalls++
                val output =
                    if (listCalls >= 3) {
                        header + "101  UserHome  wpa2-psk\n"
                    } else {
                        header + "101  ${wifi.ssid}  wpa2-psk\n"
                    }
                CarWifiShellResult(0, output)
            } else {
                null
            }
        }
        h.temporaryForgetOutcome = CarWifiTemporaryForgetResult.SERVICE_RESTARTED

        h.joiner.cleanupOwnedNetworksAtSessionEnd()

        assertEquals(listOf(101), h.temporaryForgetCalls)
        assertTrue(
            "服务重启后的二次 stillOwned 复核发现用户复用时不得 cmd forget",
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi forget-network 101" },
        )
        assertTrue(h.logs.any { it.contains("cmd 兜底前复核发现 netId 已被用户编辑/复用或不存在——跳过 forget") })
    }

    @Test
    fun temporaryServiceSourceSameInstanceNotOwnedStillRejectsCmdFallback() {
        val wifi = wifiConfig()
        val net = WifiId("net-service-not-owned")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(102)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        h.shell.listNetworksOutput = header + "102  ${wifi.ssid}  wpa2-psk\n"
        h.temporaryForgetOutcome = CarWifiTemporaryForgetResult.REJECTED_NOT_OWNED

        h.joiner.cleanupOwnedNetworksAtSessionEnd()

        assertEquals(listOf(102), h.temporaryForgetCalls)
        assertTrue(
            "同一服务实例明确拒绝未知 netId 时不得回退 cmd",
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi forget-network 102" },
        )
        assertTrue(h.logs.any { it.contains("拒绝忘记非本服务创建的 netId=102") })
        assertTrue(h.logs.any { it.contains("已移除本应用登记避免重复清理") })
        assertEquals(listOf(102), h.releasedTemporaryTracking)
        assertFalse("明确拒绝后已移除本应用登记", h.joiner.usesOwnedNetworkCleanup())

        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals("移除登记后不得后续每轮重复清理同一 netId", listOf(102), h.temporaryForgetCalls)
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi forget-network 102" },
        )
    }

    @Test
    fun temporaryServiceRestartCmdFailureRetryStaysRestartAndSucceeds() {
        val wifi = wifiConfig()
        val net = WifiId("net-service-restart-retry")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(103)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        h.shell.listNetworksOutput = header + "103  ${wifi.ssid}  wpa2-psk\n"
        h.temporaryForgetOutcomes.addAll(
            listOf(
                CarWifiTemporaryForgetResult.SERVICE_RESTARTED,
                CarWifiTemporaryForgetResult.SERVICE_RESTARTED,
            ),
        )
        var forgetAttempts = 0
        h.shell.customHandler = { command, _ ->
            if (command == "cmd wifi forget-network 103") {
                forgetAttempts++
                if (forgetAttempts == 1) CarWifiShellResult(1, "fail") else CarWifiShellResult(0, "")
            } else {
                null
            }
        }

        // 首次：服务已重启 → cmd 兜底失败；必须保留登记与 Shizuku 创建 token 供重试。
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(103), h.temporaryForgetCalls)
        assertTrue(h.logs.any { it.contains("Shizuku 服务实例已重启（netId=103）") })
        assertTrue(h.logs.any { it.contains("会话末清理 App 自建 Wi-Fi 失败（exit=1）") })
        assertTrue("cmd 失败时不得释放创建 token 跟踪", h.releasedTemporaryTracking.isEmpty())
        assertTrue("清理失败必须保留登记待重试", h.joiner.usesOwnedNetworkCleanup())

        // 重试：Shizuku 保留创建 token 后仍判为重启（非 NOT_OWNED），cmd 成功并释放跟踪。
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(103, 103), h.temporaryForgetCalls)
        assertEquals(2, h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 103" })
        assertTrue(h.logs.any { it.contains("会话末已通过 cmd forget-network 兜底忘记临时 Wi-Fi（netId=103）") })
        assertEquals(listOf(103), h.releasedTemporaryTracking)
        assertFalse(h.joiner.usesOwnedNetworkCleanup())

        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(103, 103), h.temporaryForgetCalls)
        assertEquals(2, h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 103" })
    }

    @Test
    fun temporaryUnverifiedNotOwnedRetainsRegistrationAndTokenUntilRetryRestart() {
        val wifi = wifiConfig()
        val net = WifiId("net-service-unverified-retry")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(104)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        h.shell.listNetworksOutput = header + "104  ${wifi.ssid}  wpa2-psk\n"
        h.temporaryForgetOutcomes.addAll(
            listOf(
                CarWifiTemporaryForgetResult.NOT_OWNED_UNVERIFIED,
                CarWifiTemporaryForgetResult.SERVICE_RESTARTED,
            ),
        )

        // 首次：拒绝但实例 token 不可读 → 保留登记与 token、不执行 cmd、允许下次重试。
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(104), h.temporaryForgetCalls)
        assertTrue(h.logs.any { it.contains("无法确认服务实例") })
        assertTrue(
            "未验证拒绝不得执行 cmd forget",
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi forget-network 104" },
        )
        assertTrue("未验证拒绝不得释放创建 token 跟踪", h.releasedTemporaryTracking.isEmpty())
        assertTrue("未验证拒绝必须保留登记待重试", h.joiner.usesOwnedNetworkCleanup())

        // 下次 token 可读并判为服务重启 → stillOwned 复核后 cmd 成功并释放跟踪。
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(104, 104), h.temporaryForgetCalls)
        assertEquals(1, h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 104" })
        assertTrue(h.logs.any { it.contains("会话末已通过 cmd forget-network 兜底忘记临时 Wi-Fi（netId=104）") })
        assertEquals(listOf(104), h.releasedTemporaryTracking)
        assertFalse(h.joiner.usesOwnedNetworkCleanup())

        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(104, 104), h.temporaryForgetCalls)
    }

    @Test
    fun temporaryUnverifiedNotOwnedRetriesThenHonorsConfirmedSameInstanceReject() {
        val wifi = wifiConfig()
        val net = WifiId("net-service-unverified-reject")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(105)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        h.shell.listNetworksOutput = header + "105  ${wifi.ssid}  wpa2-psk\n"
        h.temporaryForgetOutcomes.addAll(
            listOf(
                CarWifiTemporaryForgetResult.NOT_OWNED_UNVERIFIED,
                CarWifiTemporaryForgetResult.REJECTED_NOT_OWNED,
            ),
        )

        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(105), h.temporaryForgetCalls)
        assertTrue(h.releasedTemporaryTracking.isEmpty())
        assertTrue(h.joiner.usesOwnedNetworkCleanup())

        // 第二次 token 可读且证明同实例：才移除登记并释放 token，仍绝不回退 cmd。
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(105, 105), h.temporaryForgetCalls)
        assertTrue(h.logs.any { it.contains("拒绝忘记非本服务创建的 netId=105") })
        assertTrue(h.logs.any { it.contains("已移除本应用登记避免重复清理") })
        assertEquals(listOf(105), h.releasedTemporaryTracking)
        assertFalse(h.joiner.usesOwnedNetworkCleanup())
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi forget-network 105" },
        )
    }

    @Test
    fun temporarySessionEndStillOwnedFailureReleasesTemporaryTracking() {
        val wifi = wifiConfig()
        val net = WifiId("net-session-recheck-fail")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(106)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)

        // 第一次 list 仍归属（presentOwnedIds 返回 106）；第二次复核已被用户复用为其它 SSID。
        var listCalls = 0
        h.shell.customHandler = { command, _ ->
            if (command == "cmd wifi list-networks") {
                listCalls++
                val output =
                    if (listCalls == 1) {
                        header + "106  ${wifi.ssid}  wpa2-psk\n"
                    } else {
                        header + "106  UserHome  wpa2-psk\n"
                    }
                CarWifiShellResult(0, output)
            } else {
                null
            }
        }

        h.joiner.cleanupOwnedNetworksAtSessionEnd()

        assertTrue(h.temporaryForgetCalls.isEmpty())
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi forget-network 106" },
        )
        assertTrue(h.logs.any { it.contains("会话末 forget 前复核发现 netId 已被用户编辑/复用——移除登记并跳过") })
        assertEquals("会话末复核失败移除临时登记时必须释放 token 跟踪", listOf(106), h.releasedTemporaryTracking)
        assertFalse(h.joiner.usesOwnedNetworkCleanup())
    }

    @Test
    fun temporarySessionEndPrunedAbsentEntryReleasesTemporaryTracking() {
        val wifi = wifiConfig()
        val net = WifiId("net-session-pruned")
        val header = "Network Id      SSID      Security type\n"
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.shell.statusSsid = "Office-WiFi"
        h.temporaryJoinHandler = { _, _, _, _ ->
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(107)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue(joined)
        // 系统列表已不含该临时 netId：presentOwnedIds prune 条目时必须释放 token 跟踪。
        h.shell.listNetworksOutput = header

        h.joiner.cleanupOwnedNetworksAtSessionEnd()

        assertTrue(h.temporaryForgetCalls.isEmpty())
        assertTrue(
            h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi forget-network 107" },
        )
        assertEquals("presentOwnedIds prune 临时条目时必须释放 token 跟踪", listOf(107), h.releasedTemporaryTracking)
        assertFalse(h.joiner.usesOwnedNetworkCleanup())
    }

    @Test
    fun mca316_forcedWpa3LiveIdentityAcceptsSaeForSilentRejoinAndSuggestion() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val forceWpa3 =
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.FENGLANDA_2024).forceWpa3ForLongName
        assertTrue("FENGLANDA_2024 预设必须启用长名 WPA3 强制策略", forceWpa3)
        val wifi = wifiConfig(ssid = "Smartphone_connect_FENGLANDA", channel = 36, securityType = 2)
        val netA = WifiId("net-fenglanda-a")
        val netB = WifiId("net-fenglanda-b")

        val silent = Harness()
        silent.forceWpa3LongName = forceWpa3
        silent.shell.statusSsid = "Office-WiFi"
        silent.link.liveIdentity = LiveWifiIdentity(setOf(3, 4), 36)
        silent.shell.connectUpdatesStatusSsidTo = wifi.ssid
        silent.shell.onConnect = { silent.verifiedNetworkBySsid[wifi.ssid] = netA }
        assertTrue(
            silent.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a") is CarWifiLink.JoinResult.Joined,
        )
        val firstConnect =
            silent.trace
                .filterIsInstance<Trace.ShellExec>()
                .single { it.command.startsWith("cmd wifi connect-network ") }
        assertTrue("强制长名热点必须下发 wpa3: ${firstConnect.command}", firstConnect.command.contains(" wpa3 "))

        // live 已切到 SAE {3,4}：boundIdentityConflict/liveIdentityConflicts 不得再把 security=2 误判为冲突。
        val connectsBeforeShortcut =
            silent.trace.filterIsInstance<Trace.ShellExec>().count {
                it.command.startsWith("cmd wifi connect-network ")
            }
        assertTrue(
            silent.joiner.joinCarWifiSilently(wifi, targetBinding = "car-a") is CarWifiLink.JoinResult.Joined,
        )
        assertEquals(
            "live 已是 SAE {3,4} 时不得把强制 WPA3 长名热点误判为冲突并重连",
            connectsBeforeShortcut,
            silent.trace.filterIsInstance<Trace.ShellExec>().count {
                it.command.startsWith("cmd wifi connect-network ")
            },
        )

        // 强制重入网后 live 句柄切换到新 Network：liveIdentityMatches 必须接受 SAE {3,4}。
        silent.link.currentNetwork = netA
        silent.state.boundCarSsid = wifi.ssid
        silent.shell.onConnect = { silent.verifiedNetworkBySsid[wifi.ssid] = netB }
        assertEquals(
            CarWifiLink.JoinResult.Joined(netB),
            silent.joiner.joinCarWifiSilently(
                wifi,
                targetBinding = "car-a",
                forceRejoin = true,
                endpointFingerprint = "fp-fenglanda",
            ),
        )
        assertTrue(silent.logs.none { it.contains("无法证明本轮已关联到新网络") })

        // 持久 MAC 建议（forceRejoin）路径同样必须接受 SAE {3,4} 的新句柄。
        val suggestion = Harness()
        suggestion.preference = CarWifiInternetPreference.PHONE
        suggestion.shellReady = true
        suggestion.forceWpa3LongName = forceWpa3
        suggestion.link.currentNetwork = netA
        suggestion.verifiedNetworkBySsid[wifi.ssid] = netA
        suggestion.link.liveIdentity = LiveWifiIdentity(setOf(3, 4), 36)
        suggestion.link.onSuggestCarPlayNetwork = { _, _, _, _ ->
            suggestion.verifiedNetworkBySsid[wifi.ssid] = netB
            suggestion.link.verifiedBySsid[wifi.ssid] = netB
            true
        }
        assertEquals(
            CarWifiLink.JoinResult.Joined(netB),
            suggestion.joiner.joinCarWifi(
                wifi,
                shellReady = true,
                targetBinding = "car-a",
                forceRejoin = true,
                endpointFingerprint = "fp-fenglanda-suggestion",
            ),
        )
        assertTrue(suggestion.logs.none { it.contains("持久 MAC 建议未能证明本轮切到目标网络") })
        assertTrue(
            "PHONE suggestion 路径不得走 cmd connect-network",
            suggestion.trace.filterIsInstance<Trace.ShellExec>().none {
                it.command.startsWith("cmd wifi connect-network")
            },
        )
    }

    @Test
    fun mca316_forcedWpa3LiveIdentityRejectsSaeForShortOrUnforcedHotspots() {
        CompatibilityPrefs.credentialIdentityRuntime = true
        val cases =
            listOf(
                "Smartphone_connect_FENGLANDA" to false,
                "Smartphone_FENGLANDA" to true,
            )
        for ((ssid, forceWpa3) in cases) {
            val wifi = wifiConfig(ssid = ssid, channel = 36, securityType = 2)
            val old = WifiId("net-old-$ssid-$forceWpa3")
            val fresh = WifiId("net-fresh-$ssid-$forceWpa3")
            val h = Harness()
            h.forceWpa3LongName = forceWpa3
            h.state.boundCarSsid = wifi.ssid
            h.link.currentNetwork = old
            h.link.apiSsid = wifi.ssid
            h.link.liveIdentity = LiveWifiIdentity(setOf(3, 4), 36)
            h.verifiedNetworkBySsid[wifi.ssid] = old
            h.shell.connectUpdatesStatusSsidTo = wifi.ssid
            h.shell.onConnect = { h.verifiedNetworkBySsid[wifi.ssid] = fresh }
            assertEquals(
                CarWifiLink.JoinResult.Unavailable,
                h.joiner.joinCarWifiSilently(
                    wifi,
                    targetBinding = "car-a",
                    forceRejoin = true,
                    endpointFingerprint = "fp",
                ),
            )
            val connectCommand =
                h.trace
                    .filterIsInstance<Trace.ShellExec>()
                    .first { it.command.startsWith("cmd wifi connect-network ") }
            assertTrue(
                "ssid=$ssid force=$forceWpa3 必须保持 wpa2: ${connectCommand.command}",
                connectCommand.command.contains(" wpa2 "),
            )
            assertTrue(h.logs.any { it.contains("无法证明本轮已关联到新网络") })
            assertTrue(h.trace.filterIsInstance<Trace.BindVerifiedAndRegister>().isEmpty())
        }
    }

    @Test
    fun mca316_forcedWpa3TemporaryCmdFallbackRegistersSaeRowAndCleansUp() {
        val forceWpa3 =
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.FENGLANDA_2024).forceWpa3ForLongName
        assertTrue(forceWpa3)
        val wifi = wifiConfig(ssid = "Smartphone_connect_FENGLANDA", channel = 36, securityType = 2)
        val net = WifiId("net-fenglanda-temp")
        val header = "Network Id      SSID      Security type\n"
        val saeToken = WifiSavedNetworks.securityCandidates(4).first()
        assertEquals("wpa3-sae", saeToken)
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.supportsHiddenSsidFlag = true
        h.forceWpa3LongName = forceWpa3
        h.shell.statusSsid = "Office-WiFi"
        h.shell.listNetworksOutput = header
        h.verifiedNetworkBySsid[wifi.ssid] = net
        h.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Unavailable("configured_networks_unavailable"))
        var connectCalls = 0
        h.shell.customHandler = { command, _ ->
            when {
                command.startsWith("cmd wifi connect-network ") -> {
                    connectCalls++
                    h.shell.listNetworksOutput = header + "86  ${wifi.ssid}  $saeToken\n"
                    h.shell.statusSsid = wifi.ssid
                    CarWifiShellResult(0, "")
                }

                else -> null
            }
        }
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue("logs=${h.logs}", joined)
        assertEquals(1, connectCalls)
        val connectCommand =
            h.trace
                .filterIsInstance<Trace.ShellExec>()
                .map { it.command }
                .first { it.startsWith("cmd wifi connect-network ") }
        assertTrue("强制长名必须使用 wpa3: $connectCommand", connectCommand.contains(" wpa3 "))
        assertTrue(
            "SAE 行必须登记为自有临时配置: logs=${h.logs}",
            h.logs.any { it.contains("已登记本应用创建的临时 Wi-Fi（netId=86") },
        )
        assertTrue(h.logs.none { it.contains("cmd 兜底新增配置的 security 与本轮目标不一致") })

        // 后续临时入网尝试不得把已登记的自有 SAE 配置当成用户保存网络而拒绝回退。
        h.state.boundCarSsid = null
        h.link.currentNetwork = null
        h.shell.statusSsid = "Office-WiFi"
        h.link.apiSsid = null
        h.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Unavailable("configured_networks_unavailable"))
        var secondJoined = false
        h.joiner.autoJoinCarWifi(wifi) { secondJoined = it }
        assertTrue("第二次临时入网应继续走 cmd 兜底并成功: logs=${h.logs}", secondJoined)
        assertEquals(2, connectCalls)
        assertTrue(
            "自有临时配置不得被当成用户保存网络",
            h.logs.none { it.contains("系统已存在用户保存的同名配置") },
        )

        // 会话末按 netId 清理临时配置。
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(
            1,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 86" },
        )
        assertTrue(h.logs.any { it.contains("会话末已通过 cmd forget-network 兜底忘记临时 Wi-Fi（netId=86") })
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(
            1,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 86" },
        )
    }

    @Test
    fun mca316_forcedWpa3OwnershipRejectsSaeForShortOrUnforcedHotspots() {
        val cases =
            listOf(
                "Smartphone_connect_FENGLANDA" to false,
                "Smartphone_FENGLANDA" to true,
            )
        val header = "Network Id      SSID      Security type\n"
        val saeToken = WifiSavedNetworks.securityCandidates(4).first()
        for ((ssid, forceWpa3) in cases) {
            val wifi = wifiConfig(ssid = ssid, channel = 36, securityType = 2)
            val net = WifiId("net-$ssid-$forceWpa3")
            val h = Harness()
            h.preference = CarWifiInternetPreference.PHONE
            h.shellReady = true
            h.temporaryExperimentEnabled = true
            h.supportsHiddenSsidFlag = true
            h.forceWpa3LongName = forceWpa3
            h.shell.statusSsid = "Office-WiFi"
            h.shell.listNetworksOutput = header
            h.verifiedNetworkBySsid[wifi.ssid] = net
            h.temporaryWifiJoinResults.add(CarWifiTemporaryJoinResult.Unavailable("configured_networks_unavailable"))
            h.shell.customHandler = { command, _ ->
                if (command.startsWith("cmd wifi connect-network ")) {
                    h.shell.listNetworksOutput = header + "86  ${wifi.ssid}  $saeToken\n"
                    h.shell.statusSsid = wifi.ssid
                    CarWifiShellResult(0, "")
                } else {
                    null
                }
            }
            var joined = false
            h.joiner.autoJoinCarWifi(wifi) { joined = it }
            assertTrue("ssid=$ssid force=$forceWpa3 logs=${h.logs}", joined)
            val connectCommand =
                h.trace
                    .filterIsInstance<Trace.ShellExec>()
                    .map { it.command }
                    .first { it.startsWith("cmd wifi connect-network ") }
            assertTrue(
                "ssid=$ssid force=$forceWpa3 必须保持 wpa2: $connectCommand",
                connectCommand.contains(" wpa2 "),
            )
            assertTrue(
                "ssid=$ssid force=$forceWpa3 的 sae 行不得被登记为自有配置",
                h.logs.any { it.contains("cmd 兜底新增配置的 security 与本轮目标不一致——不登记自动清理") },
            )
            assertTrue(h.logs.none { it.contains("已登记本应用创建的临时 Wi-Fi（netId=86") })
            assertFalse("ssid=$ssid force=$forceWpa3 不得登记所有权", h.joiner.usesOwnedNetworkCleanup())
            h.joiner.cleanupOwnedNetworksAtSessionEnd()
            assertTrue(
                "ssid=$ssid force=$forceWpa3 不得误删 sae 行",
                h.trace.filterIsInstance<Trace.ShellExec>().none { it.command == "cmd wifi forget-network 86" },
            )
        }
    }

    @Test
    fun mca316_forcedWpa3SilentTrackSessionEndAcceptsSaeRow() {
        val forceWpa3 =
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.FENGLANDA_2024).forceWpa3ForLongName
        val wifi = wifiConfig(ssid = "Smartphone_connect_FENGLANDA", channel = 36, securityType = 2)
        val net = WifiId("net-fenglanda-session-end")
        val header = "Network Id      SSID      Security type\n"
        val saeToken = WifiSavedNetworks.securityCandidates(4).first()
        val h = Harness()
        h.forceWpa3LongName = forceWpa3
        h.shell.statusSsid = "Office-WiFi"
        h.shell.listNetworksOutput = header
        h.verifiedNetworkBySsid[wifi.ssid] = net
        h.shell.connectUpdatesStatusSsidTo = wifi.ssid
        h.shell.customHandler = { command, _ ->
            if (command.startsWith("cmd wifi connect-network ")) {
                h.shell.listNetworksOutput = header + "9  ${wifi.ssid}  $saeToken\n"
                h.shell.statusSsid = wifi.ssid
                CarWifiShellResult(0, "")
            } else {
                null
            }
        }
        assertTrue(h.joiner.joinCarWifiSilently(wifi, trackSessionEnd = true) is CarWifiLink.JoinResult.Joined)
        assertTrue(
            "SAE 行必须登记会话末清理: logs=${h.logs}",
            h.logs.any { it.contains("已登记会话末按 netId 清除") },
        )
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(
            1,
            h.trace.filterIsInstance<Trace.ShellExec>().count { it.command == "cmd wifi forget-network 9" },
        )
    }

    @Test
    fun mca316_forcedWpa3UserServiceTemporaryOwnershipUsesSaeCandidates() {
        val forceWpa3 =
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.FENGLANDA_2024).forceWpa3ForLongName
        val wifi = wifiConfig(ssid = "Smartphone_connect_FENGLANDA", channel = 36, securityType = 2)
        val net = WifiId("net-fenglanda-service")
        val header = "Network Id      SSID      Security type\n"
        val saeToken = WifiSavedNetworks.securityCandidates(4).first()
        val h = Harness()
        h.preference = CarWifiInternetPreference.PHONE
        h.shellReady = true
        h.temporaryExperimentEnabled = true
        h.forceWpa3LongName = forceWpa3
        h.shell.statusSsid = "Office-WiFi"
        h.shell.listNetworksOutput = header + "42  ${wifi.ssid}  $saeToken\n"
        h.temporaryJoinHandler = { _, _, security, _ ->
            assertEquals(4, security)
            h.shell.statusSsid = wifi.ssid
            CarWifiTemporaryJoinResult.Created(42)
        }
        h.verifiedNetworkBySsid[wifi.ssid] = net
        var joined = false
        h.joiner.autoJoinCarWifi(wifi) { joined = it }
        assertTrue("logs=${h.logs}", joined)
        assertTrue(
            "UserService 创建的 SAE 临时配置必须按候选登记: logs=${h.logs}",
            h.logs.any { it.contains("已登记本应用创建的临时 Wi-Fi（netId=42") },
        )
        h.joiner.cleanupOwnedNetworksAtSessionEnd()
        assertEquals(listOf(42), h.temporaryForgetCalls)
        assertTrue(
            "会话末 stillOwned 复核不得因候选仍是 wpa2 而放弃清理: logs=${h.logs}",
            h.logs.any { it.contains("会话末已通过 Shizuku 忘记本应用创建的临时 Wi-Fi（netId=42）") },
        )
    }
}
