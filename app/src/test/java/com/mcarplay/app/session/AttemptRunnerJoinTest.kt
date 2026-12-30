package com.mcarplay.app.session

import android.content.Context
import com.mcarplay.app.SessionController
import com.mcarplay.app.SessionHandoffOwnership
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.PairVerifyClient
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.diagnostics.ConnectionStage
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.atomic.AtomicBoolean

/** 4a-2a-2：runner 拥有 join 回调分派，控制器只保留请求装配与 UI/收尾叶子。 */
@RunWith(RobolectricTestRunner::class)
class AttemptRunnerJoinTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val observation = ReceiverObservation(binding = "join-binding", epoch = 5, session = 1)

    @Test
    fun dispatchReturnIsSynchronousAndSuccessDeliversFactsOnceAfterDiscoveryPrep() {
        val rig = rig(ownsHandoff = true)
        val facts = mutableListOf<AttemptRunFacts>()

        assertTrue(rig.runner.joinWifi(rig.attempt) { facts += it })
        assertTrue("dispatch 返回时异步 join 回调尚未到达", facts.isEmpty())

        rig.join.pendingResult!!(true)

        assertEquals(1, facts.size)
        assertEquals(listOf("dispatch", "prepareDiscovery"), rig.join.events)
        assertEquals(ConnectionMilestone.WIFI_JOINED, rig.output.milestone)
        assertEquals(ConnectionStage.DISCOVERY, rig.output.stage)
        assertEquals(0, rig.lifecycle.releaseCount)
        assertEquals(0, rig.join.cancelClaimCount)
        assertNull(rig.output.abandon)
    }

    @Test
    fun synchronousRejectedDispatchCancelsOnlyTheClaimAndReturnsFalse() {
        val rig = rig(ownsHandoff = false)
        rig.join.dispatchResult = false
        val facts = mutableListOf<AttemptRunFacts>()

        assertFalse(rig.runner.joinWifi(rig.attempt) { facts += it })

        assertTrue(facts.isEmpty())
        assertEquals(listOf("dispatch", "cancelClaim"), rig.join.events)
        assertNull(rig.output.abandon)
    }

    @Test
    fun failedJoinReportsAbandonsAndRecoversBeforeReleasingHandoff() {
        val rig = rig(ownsHandoff = true)
        rig.join.recoverResult = true
        assertTrue(rig.runner.joinWifi(rig.attempt) {})

        rig.join.pendingResult!!(false)

        assertEquals(
            listOf("dispatch", "reportJoinFailure", "recoverHandoff:WIFI_JOIN_FAILED"),
            rig.join.events,
        )
        assertEquals(JoinAbandon(false, DiagnosticCode.WIFI_JOIN_FAILED), rig.output.abandon)
        assertEquals(1, rig.lifecycle.releaseCount)
        assertEquals(0, rig.join.finishCount)
    }

    @Test
    fun unrecoveredJoinFailureHandsTheRoundToTheControllerWithoutReleasingTwice() {
        val rig = rig(ownsHandoff = false)
        assertTrue(rig.runner.joinWifi(rig.attempt) {})

        rig.join.pendingResult!!(true)

        assertEquals(
            listOf("dispatch", "reportJoinFailure", "recoverHandoff:WIFI_JOIN_FAILED", "finishFailedJoin"),
            rig.join.events,
        )
        assertEquals(0, rig.lifecycle.releaseCount)
    }

    @Test
    fun lossBeforeDiscoveryStartsRecoversAndReleasesExactlyOnce() {
        val rig = rig(ownsHandoff = true)
        rig.join.prepareResult = false
        rig.join.onPrepare = { rig.attempt.scope.cancel(DiagnosticCode.WIFI_LOST) }
        assertTrue(rig.runner.joinWifi(rig.attempt) { error("No network left to discover on") })

        rig.join.pendingResult!!(true)

        assertEquals(listOf("dispatch", "prepareDiscovery", "recoverHandoff:WIFI_LOST", "cancelClaim"), rig.join.events)
        assertEquals(1, rig.lifecycle.releaseCount)
    }

    @Test
    fun discoveryPrepCancellationReleasesAndCancelsTheClaimWithoutStartingPreparation() {
        val rig = rig(ownsHandoff = true)
        rig.join.prepareResult = false
        val facts = mutableListOf<AttemptRunFacts>()
        assertTrue(rig.runner.joinWifi(rig.attempt) { facts += it })

        rig.join.pendingResult!!(true)

        assertTrue(facts.isEmpty())
        assertEquals(
            listOf("dispatch", "prepareDiscovery", "cancelClaim"),
            rig.join.events,
        )
        assertEquals(ConnectionStage.DISCOVERY, rig.output.stage)
        assertEquals(1, rig.lifecycle.releaseCount)
    }

    private fun rig(ownsHandoff: Boolean): Rig {
        val scope = RealAttemptScope("join-attempt", observation)
        val handoff = SessionHandoffOwnership(AtomicBoolean(false))
        if (ownsHandoff) assertTrue(handoff.begin(observation))
        val session =
            ConnectionSession(
                AttemptRegistry(),
                handoff,
                FakeClientSlot(),
                FakeBluetoothRequests(),
            )
        val join = RecordingJoin()
        val lifecycle = RecordingLifecycle()
        val output = RecordingOutput()
        val runner =
            AttemptRunner(
                session = session,
                network = NoopNetwork,
                join = join,
                clients = NoopClients,
                lifecycle = lifecycle,
                prefs =
                    object : PairingPreferences {
                        override fun allowPlainAfterFailure(): Boolean = false
                    },
                output = output,
                uptimeMillis = { 0L },
                ctrlInviteWaitMs = 9_000L,
                pairingUpgradeWindowMs = 30_000L,
                initialSetupWindowMs = 30_000L,
            )
        val attempt =
            Attempt(
                AttemptInput(
                    context = context,
                    endpoint =
                        Iap2SenderSession.CarPlayEndpoint(
                            ssid = "join-ssid",
                            passphrase = "",
                            channel = 0,
                            securityType = 0,
                            airPlayPort = 0,
                            deviceIdentifier = null,
                            publicKey = null,
                            sourceVersion = null,
                            ipAddresses = listOf("127.0.0.1"),
                            observation = observation,
                        ),
                    source = "join-test",
                    peerAddress = null,
                    verifiedCurrentNetwork = null,
                    requireCurrentBinding = false,
                    claimLease = null,
                ),
                scope,
            )
        return Rig(runner, attempt, join, lifecycle, output)
    }

    private data class Rig(
        val runner: AttemptRunner,
        val attempt: Attempt,
        val join: RecordingJoin,
        val lifecycle: RecordingLifecycle,
        val output: RecordingOutput,
    )

    private data class JoinAbandon(
        val cancelled: Boolean,
        val fallback: DiagnosticCode?,
    )

    private class RecordingJoin : AttemptJoinPort {
        val events = mutableListOf<String>()
        var dispatchResult = true
        var recoverResult = false
        var prepareResult = true
        var onPrepare: () -> Unit = {}
        var pendingResult: ((Boolean) -> Unit)? = null
        var cancelClaimCount = 0
        var finishCount = 0

        override fun dispatch(
            attempt: Attempt,
            onResult: (Boolean) -> Unit,
        ): Boolean {
            events += "dispatch"
            pendingResult = onResult
            return dispatchResult
        }

        override fun reportJoinFailure(attempt: Attempt) {
            events += "reportJoinFailure"
        }

        override fun recoverHandoff(
            attempt: Attempt,
            code: DiagnosticCode?,
        ): Boolean {
            events += "recoverHandoff:$code"
            return recoverResult
        }

        override fun finishFailedJoin(attempt: Attempt) {
            events += "finishFailedJoin"
            finishCount++
        }

        override fun cancelClaim(attempt: Attempt) {
            events += "cancelClaim"
            cancelClaimCount++
        }

        override fun prepareDiscovery(attempt: Attempt): Boolean {
            events += "prepareDiscovery"
            onPrepare()
            return prepareResult
        }
    }

    private class RecordingLifecycle : AttemptLifecyclePort {
        var releaseCount = 0

        override fun releaseHandoff(attempt: Attempt) {
            releaseCount++
        }

        override fun retireRound() = Unit

        override fun setBtSessionActive(active: Boolean) = Unit

        override fun scheduleInviteRetry(attempt: Attempt): Boolean = false

        override fun setupRejected(
            attempt: Attempt,
            client: AirPlayClient,
        ) = Unit
    }

    private class RecordingOutput : AttemptOutput {
        var abandon: JoinAbandon? = null
        var milestone: ConnectionMilestone? = null
        var stage: ConnectionStage? = null

        override val ui: SessionUiPort<SessionController.DialogSpec> = NoopUi

        override fun log(line: String) = Unit

        override fun text(
            id: Int,
            vararg args: Any,
        ): String = "string-$id"

        override fun stage(
            attemptId: String,
            stage: ConnectionStage,
        ) {
            this.stage = stage
        }

        override val currentStage: ConnectionStage? = null

        override fun milestone(
            attemptId: String,
            milestone: ConnectionMilestone,
            detail: String,
        ) {
            this.milestone = milestone
        }

        override fun note(
            attemptId: String,
            detail: String,
        ) = Unit

        override fun finish(
            attemptId: String,
            code: DiagnosticCode,
            failed: Boolean,
        ) = Unit

        override fun abandon(
            attemptId: String,
            cancelled: Boolean,
            fallback: DiagnosticCode?,
        ) {
            abandon = JoinAbandon(cancelled, fallback)
        }

        override fun currentCode(attemptId: String): DiagnosticCode? = DiagnosticCode.WIFI_JOIN_FAILED
    }

    private object NoopUi : SessionUiPort<SessionController.DialogSpec> {
        override fun phase(hint: String?) = Unit

        override fun hint(message: () -> String) = Unit

        override fun ssidChanged(ssid: () -> String) = Unit

        override fun ask(
            spec: SessionController.DialogSpec,
            onChoice: (Boolean?) -> Unit,
        ): Boolean = false

        override fun dismiss(requestId: Long) = Unit
    }

    private object NoopNetwork : AttemptNetworkPort {
        override fun endpointSelfContained(endpoint: Iap2SenderSession.CarPlayEndpoint): Boolean = false

        override fun hasUsableAddresses(endpoint: Iap2SenderSession.CarPlayEndpoint): Boolean = true

        override fun awaitInvite(
            attempt: Attempt,
            timeoutMillis: Long,
        ): Boolean = false

        override fun resolve(
            attempt: Attempt,
            allowGatewayFallback: Boolean,
        ): Iap2SenderSession.CarPlayEndpoint = attempt.input.endpoint

        override fun wifiDetached(attempt: Attempt): Boolean = false

        override fun mergePending(
            attempt: Attempt,
            resolved: Iap2SenderSession.CarPlayEndpoint,
        ): Iap2SenderSession.CarPlayEndpoint = resolved

        override fun drainPending(client: AirPlayClient) = Unit
    }

    private object NoopClients : AttemptClientPort {
        override fun create(
            attempt: Attempt,
            endpoint: Iap2SenderSession.CarPlayEndpoint,
            onMilestone: (ConnectionMilestone, String) -> Unit,
        ): AirPlayClient = error("join tests must not create a client")

        override fun runPairing(client: AirPlayClient): PairVerifyClient.ControlKeys? = null

        override fun skipPairing(
            client: AirPlayClient,
            reason: String,
        ) = Unit

        override fun reconnect(
            client: AirPlayClient,
            timeoutMillis: Int,
        ): Boolean = false

        override fun close(client: AirPlayClient) = Unit

        override fun runSetup(
            client: AirPlayClient,
            keys: PairVerifyClient.ControlKeys?,
        ): AirPlayClient.SetupInfo? = null

        override fun retryWithPairing(
            client: AirPlayClient,
            windowMillis: Long,
        ): PairVerifyClient.ControlKeys? = null
    }

    private class FakeClientSlot : CurrentClientSlot {
        override var current: AirPlayClient? = null
    }

    private class FakeBluetoothRequests : BluetoothDetachRequests {
        override fun retireBluetoothForPairingRetry() = Unit

        override fun dropBluetoothAfterEndpointTimeout() = Unit
    }
}
