package com.mcarplay.app.session

import androidx.annotation.StringRes
import com.mcarplay.app.SessionController
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.PairVerifyClient
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.diagnostics.ConnectionStage
import com.mcarplay.app.diagnostics.ConnectionStagePolicy
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.pairingFallback
import java.util.concurrent.atomic.AtomicBoolean

internal data class DiscoveredAttempt(
    val endpoint: Iap2SenderSession.CarPlayEndpoint,
)

internal data class PairedAttempt(
    val client: AirPlayClient,
    val keys: PairVerifyClient.ControlKeys?,
    val noPairing: Boolean,
    val plainSession: Boolean,
)

internal data class PreparedAttempt(
    val client: AirPlayClient,
    val setup: AirPlayClient.SetupInfo,
    val sessionKey: ByteArray?,
)

/** 本轮配对 worker 的运行事实；不得提升为跨轮状态。 */
internal class AttemptRunFacts {
    val airPlayConnected = AtomicBoolean(false)

    @Volatile
    var inviteRetryScheduled: Boolean = false
}

internal interface AttemptNetworkPort {
    fun endpointSelfContained(endpoint: Iap2SenderSession.CarPlayEndpoint): Boolean

    fun hasUsableAddresses(endpoint: Iap2SenderSession.CarPlayEndpoint): Boolean

    fun awaitInvite(
        attempt: Attempt,
        timeoutMillis: Long,
    ): Boolean

    fun resolve(
        attempt: Attempt,
        allowGatewayFallback: Boolean,
    ): Iap2SenderSession.CarPlayEndpoint

    fun wifiDetached(attempt: Attempt): Boolean

    fun mergePending(
        attempt: Attempt,
        resolved: Iap2SenderSession.CarPlayEndpoint,
    ): Iap2SenderSession.CarPlayEndpoint

    fun drainPending(client: AirPlayClient)
}

internal interface AttemptJoinPort {
    fun dispatch(
        attempt: Attempt,
        onResult: (Boolean) -> Unit,
    ): Boolean

    fun reportJoinFailure(attempt: Attempt)

    fun recoverHandoff(
        attempt: Attempt,
        code: DiagnosticCode?,
    ): Boolean

    fun finishFailedJoin(attempt: Attempt)

    fun cancelClaim(attempt: Attempt)

    fun prepareDiscovery(attempt: Attempt): Boolean
}

internal interface AttemptClientPort {
    fun create(
        attempt: Attempt,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        onMilestone: (ConnectionMilestone, String) -> Unit,
    ): AirPlayClient?

    fun runPairing(client: AirPlayClient): PairVerifyClient.ControlKeys?

    fun skipPairing(
        client: AirPlayClient,
        reason: String,
    )

    fun reconnect(
        client: AirPlayClient,
        timeoutMillis: Int = 5_000,
    ): Boolean

    fun close(client: AirPlayClient)

    fun runSetup(
        client: AirPlayClient,
        keys: PairVerifyClient.ControlKeys? = null,
    ): AirPlayClient.SetupInfo?

    fun retryWithPairing(
        client: AirPlayClient,
        windowMillis: Long,
    ): PairVerifyClient.ControlKeys?
}

internal interface PairingPreferences {
    fun allowPlainAfterFailure(): Boolean
}

internal interface AttemptLifecyclePort {
    fun releaseHandoff(attempt: Attempt)

    fun retireRound()

    fun setBtSessionActive(active: Boolean)

    fun scheduleInviteRetry(attempt: Attempt): Boolean

    fun setupRejected(
        attempt: Attempt,
        client: AirPlayClient,
    )
}

internal interface AttemptOutput {
    fun log(line: String)

    fun text(
        @StringRes id: Int,
        vararg args: Any,
    ): String

    val ui: SessionUiPort<SessionController.DialogSpec>

    fun stage(
        attemptId: String,
        stage: ConnectionStage,
    )

    val currentStage: ConnectionStage?

    fun milestone(
        attemptId: String,
        milestone: ConnectionMilestone,
        detail: String,
    )

    fun note(
        attemptId: String,
        detail: String,
    )

    fun finish(
        attemptId: String,
        code: DiagnosticCode,
        failed: Boolean,
    )

    fun abandon(
        attemptId: String,
        cancelled: Boolean,
        fallback: DiagnosticCode?,
    )

    fun currentCode(attemptId: String): DiagnosticCode?
}

/**
 * 一轮端点交接的发现、配对与 SETUP 执行器。
 *
 * 本阶段不拥有资源、不取消 scope、不处理跨轮恢复；返回 [PreparedAttempt] 后由控制器委托
 * [AttemptMediaStartup] 继续媒体启动，媒体与事件接线已在 4a-2b 迁入 `session/`。
 */
internal class AttemptRunner(
    private val session: ConnectionSession,
    private val network: AttemptNetworkPort,
    private val join: AttemptJoinPort,
    private val clients: AttemptClientPort,
    private val lifecycle: AttemptLifecyclePort,
    private val prefs: PairingPreferences,
    private val output: AttemptOutput,
    private val uptimeMillis: () -> Long,
    private val ctrlInviteWaitMs: Long,
    private val pairingUpgradeWindowMs: Long,
    private val initialSetupWindowMs: Long,
) {
    fun joinWifi(
        attempt: Attempt,
        onNetworkReady: (AttemptRunFacts) -> Unit,
    ): Boolean {
        val dispatched =
            join.dispatch(attempt) { bound ->
                onJoinResult(attempt, bound, onNetworkReady)
            }
        if (!dispatched) join.cancelClaim(attempt)
        return dispatched
    }

    private fun onJoinResult(
        attempt: Attempt,
        bound: Boolean,
        onNetworkReady: (AttemptRunFacts) -> Unit,
    ) {
        val scope = attempt.scope
        if (!bound || session.handoffCancelled(attempt)) {
            output.abandon(attempt.diagnosticAttempt, !scope.isActive, DiagnosticCode.WIFI_JOIN_FAILED)
            val joinCode = output.currentCode(attempt.diagnosticAttempt)
            join.reportJoinFailure(attempt)
            if (join.recoverHandoff(attempt, joinCode)) {
                lifecycle.releaseHandoff(attempt)
                return
            }
            join.finishFailedJoin(attempt)
            return
        }
        output.milestone(attempt.diagnosticAttempt, ConnectionMilestone.WIFI_JOINED, "")
        output.stage(attempt.diagnosticAttempt, ConnectionStage.DISCOVERY)
        if (!join.prepareDiscovery(attempt)) {
            if (scope.cancelReason == DiagnosticCode.WIFI_LOST) join.recoverHandoff(attempt, DiagnosticCode.WIFI_LOST)
            lifecycle.releaseHandoff(attempt)
            join.cancelClaim(attempt)
            return
        }
        onNetworkReady(AttemptRunFacts())
    }

    fun prepare(
        attempt: Attempt,
        facts: AttemptRunFacts,
    ): PreparedAttempt? {
        val discovered = discover(attempt) ?: return null
        val paired = pair(attempt, discovered, facts) ?: return null
        return setup(attempt, paired, facts)
    }

    private fun discover(attempt: Attempt): DiscoveredAttempt? {
        val scope = attempt.scope
        val input = attempt.input
        val endpoint = input.endpoint
        if (!scope.isActive) {
            handleCancellation(attempt)
            return null
        }
        val endpointSelfContained = network.endpointSelfContained(endpoint)
        val endpointReady =
            if (endpointSelfContained) {
                output.log(
                    "AIRPLAY: 0x4301 端点完整（${endpoint.ipAddresses.firstOrNull()}:${endpoint.airPlayPort}）" +
                        "——直接配对，不等 ctrl 邀请",
                )
                true
            } else {
                network.awaitInvite(attempt, ctrlInviteWaitMs)
            }
        if (scope.cancelReason == DiagnosticCode.WIFI_LOST) return null
        val detachedWithoutInvite = !endpointReady && network.wifiDetached(attempt)
        var effectiveEndpoint =
            network.resolve(
                attempt,
                allowGatewayFallback = !detachedWithoutInvite,
            )
        if (scope.cancelReason == DiagnosticCode.WIFI_LOST) return null
        effectiveEndpoint = network.mergePending(attempt, effectiveEndpoint)
        if (detachedWithoutInvite &&
            (
                effectiveEndpoint.portIsFallback ||
                    effectiveEndpoint.airPlayPort <= 0 ||
                    !network.hasUsableAddresses(effectiveEndpoint)
            )
        ) {
            return null
        }
        if (effectiveEndpoint.airPlayPort > 0 && network.hasUsableAddresses(effectiveEndpoint)) {
            output.milestone(
                attempt.diagnosticAttempt,
                ConnectionMilestone.RECEIVER_RESOLVED,
                if (effectiveEndpoint.portIsFallback) "port=fallback" else "port=advertised",
            )
        }
        if (!scope.isActive) {
            handleCancellation(attempt)
            return null
        }
        return DiscoveredAttempt(effectiveEndpoint)
    }

    private fun handleCancellation(attempt: Attempt) {
        if (attempt.scope.cancelReason == DiagnosticCode.WIFI_LOST) return
        output.log("AIRPLAY: 用户已取消——中止配对")
        lifecycle.releaseHandoff(attempt)
    }

    private fun pair(
        attempt: Attempt,
        discovered: DiscoveredAttempt,
        facts: AttemptRunFacts,
    ): PairedAttempt? {
        val scope = attempt.scope
        val input = attempt.input

        fun lostDuringPublication(client: AirPlayClient): Boolean {
            if (scope.cancelReason != DiagnosticCode.WIFI_LOST) return false
            if (session.isCurrentClient(client)) lifecycle.retireRound() else clients.close(client)
            return true
        }

        val onMilestone: (ConnectionMilestone, String) -> Unit = { reached, detail ->
            if (reached == ConnectionMilestone.AIRPLAY_CONNECTED) {
                facts.airPlayConnected.set(true)
                val current = output.currentStage
                if (ConnectionStagePolicy.shouldEnterPairing(current)) {
                    output.stage(attempt.diagnosticAttempt, ConnectionStage.PAIRING)
                }
            }
            output.milestone(attempt.diagnosticAttempt, reached, detail)
        }
        if (scope.isCurrent) lifecycle.retireRound()
        lifecycle.setBtSessionActive(true)
        output.ui.phase(output.text(com.mcarplay.app.R.string.sc_pairing))
        var client = clients.create(attempt, discovered.endpoint, onMilestone) ?: return null
        if (!scope.isActive) {
            clients.close(client)
            return null
        }
        session.publishClient(attempt, client)
        if (lostDuringPublication(client)) return null
        network.drainPending(client)
        val compatibility = ReceiverCompatibility.describe(client.receiverCompatibility())
        output.log(compatibility)
        output.note(attempt.diagnosticAttempt, compatibility)
        val noPairing = client.receiverCompatibility().pairingMode == ReceiverCompatibility.PairingMode.ADVERTISED_PLAIN
        var keys: PairVerifyClient.ControlKeys? =
            if (noPairing) {
                clients.skipPairing(client, "TXT features 未声明 HK_PAIRING_AND_ENCRYPT")
                clients.reconnect(client)
                null
            } else {
                clients.runPairing(client)
            }
        if (!scope.isActive) {
            if (scope.isCurrent) lifecycle.retireRound()
            handleCancellation(attempt)
            return null
        }
        val fallbackAfterFirstRound =
            pairingFallback(
                keysEstablished = keys != null,
                noPairing = noPairing,
                pairSetupRejected = client.pairSetupRejected,
                pairingForbidden = client.pairingForbidden,
                attemptedPairing = client.attemptedPairing,
                pairingUnsupported = client.pairingUnsupported,
                policy = client.receiverCompatibility(),
            )
        if (fallbackAfterFirstRound.useBtRetireHack) {
            session.retireBluetoothForPairingRetry()
            client = clients.create(attempt, discovered.endpoint, onMilestone) ?: return null
            if (!scope.isActive) {
                clients.close(client)
                return null
            }
            session.publishClient(attempt, client)
            if (lostDuringPublication(client)) return null
            network.drainPending(client)
            keys = clients.runPairing(client)
            if (!scope.isActive) {
                if (scope.isCurrent) lifecycle.retireRound()
                handleCancellation(attempt)
                return null
            }
        }
        val plainSession =
            pairingFallback(
                keysEstablished = keys != null,
                noPairing = noPairing,
                pairSetupRejected = client.pairSetupRejected,
                pairingForbidden = client.pairingForbidden,
                attemptedPairing = client.attemptedPairing,
                pairingUnsupported = client.pairingUnsupported,
                policy = client.receiverCompatibility(),
                allowPlainAfterFailure = prefs.allowPlainAfterFailure(),
            ).usePlainSession
        if (plainSession &&
            prefs.allowPlainAfterFailure() &&
            !client.pairingUnsupported &&
            client.receiverCompatibility().pairingMode != ReceiverCompatibility.PairingMode.ADVERTISED_PLAIN
        ) {
            output.log("COMPAT: 用户开启「配对失败后尝试明文」，本轮按明文会话兜底")
        }
        if (plainSession) {
            output.ui.phase(output.text(com.mcarplay.app.R.string.sc_plain_session))
            output.log(
                "AIRPLAY: 配对不可用（${if (client.pairingUnsupported) "接收端不支持" else "配对失败"}）" +
                    "——改用 et=NONE 明文会话 + AES-CTR 屏幕流（catplay 接收端分类 1/2）",
            )
            if (!clients.reconnect(client)) {
                output.log("AIRPLAY: 明文会话首次重连未成功——继续按窗口重试 SETUP")
            }
        }
        if (keys == null && !plainSession) return null
        return PairedAttempt(client, keys, noPairing, plainSession)
    }

    private fun setup(
        attempt: Attempt,
        paired: PairedAttempt,
        facts: AttemptRunFacts,
    ): PreparedAttempt? {
        val scope = attempt.scope
        val client = paired.client
        val pairedKeys = paired.keys

        fun replaced(keys: PairVerifyClient.ControlKeys?): Boolean =
            keys?.controlIdentity?.let { it !== client.controlIdentity || client.sessionStopping } == true

        if (replaced(pairedKeys)) return null
        output.stage(attempt.diagnosticAttempt, ConnectionStage.SETUP)
        output.ui.phase(
            if (pairedKeys != null) {
                output.text(com.mcarplay.app.R.string.sc_paired_setup)
            } else {
                output.text(com.mcarplay.app.R.string.sc_plain_session)
            },
        )
        if (replaced(pairedKeys)) return null
        if (pairedKeys != null) {
            output.log(
                "AIRPLAY: ✓ 配对完成 writeKey=" +
                    pairedKeys.phoneWriteKey.joinToString("") { "%02x".format(it) }.take(16) + "… " +
                    "readKey=" + pairedKeys.phoneReadKey.joinToString("") { "%02x".format(it) }.take(16) + "…",
            )
        }
        if (replaced(pairedKeys)) return null
        var sessionKey = pairedKeys?.sharedSecret
        var setup = runInitialSetup(attempt, paired)
        if (replaced(pairedKeys)) return null

        fun stopped(): Boolean {
            if (!scope.isActive) {
                if (!client.teardownOwnsChannels) clients.close(client)
                return true
            }
            return client.teardownOwnsChannels
        }
        if (stopped()) return null
        if (setup == null && paired.plainSession && paired.noPairing) {
            val upgraded = clients.retryWithPairing(client, pairingUpgradeWindowMs)
            if (stopped()) return null
            if (upgraded != null) {
                sessionKey = upgraded.sharedSecret
                if (replaced(upgraded)) return null
                setup = clients.runSetup(client, upgraded)
                if (replaced(upgraded)) return null
                if (stopped()) return null
            }
        }
        if (setup != null && client.controlChannelClosed) {
            output.log(
                "AIRPLAY: 车机在初始 SETUP 后立即关闭控制通道（多为未等到新鲜 ctrl 邀请就连入）" +
                    "——放弃本次会话，等车机下一次邀请后重连",
            )
            runCatching { clients.close(client) }
            facts.inviteRetryScheduled = lifecycle.scheduleInviteRetry(attempt)
            return null
        }
        if (setup == null) {
            lifecycle.setupRejected(attempt, client)
            return null
        }
        return PreparedAttempt(client, setup, sessionKey)
    }

    private fun runInitialSetup(
        attempt: Attempt,
        paired: PairedAttempt,
    ): AirPlayClient.SetupInfo? {
        val scope = attempt.scope
        val client = paired.client
        val first = clients.runSetup(client, paired.keys)
        if (first != null || !paired.plainSession) return first

        fun retryStopped(): Boolean = !scope.isActive || client.teardownOwnsChannels

        val deadline = uptimeMillis() + initialSetupWindowMs
        var attemptNumber = 1
        while (uptimeMillis() < deadline && scope.isActive) {
            if (client.teardownOwnsChannels) return null
            attemptNumber++
            output.log(
                "AIRPLAY: 明文 SETUP 第 ${attemptNumber - 1} 次未通过——2s 后重连重试（车机 AirPlay 端口可能尚未开放）",
            )
            if (!scope.sleep(2_000L)) return null
            if (retryStopped()) return null
            clients.close(client)
            if (retryStopped()) return null
            if (!clients.reconnect(client, 2_000)) continue
            if (retryStopped()) return null
            val retried = clients.runSetup(client)
            if (retried != null) {
                output.log("AIRPLAY: ✓ 明文 SETUP 在第 $attemptNumber 次尝试成功")
                return retried
            }
            if (!paired.noPairing) return null
        }
        return null
    }
}
