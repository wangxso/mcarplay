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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.atomic.AtomicBoolean

/** A3/A6：runner 只按发现 → 配对 → SETUP 推进，返回后 scope 与 client 绑定仍保留。 */
@RunWith(RobolectricTestRunner::class)
class AttemptRunnerTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val observation = ReceiverObservation(binding = "runner-binding", epoch = 3, session = 2)

    @Test
    fun a3PrepareRunsDiscoveryPairingSetupInOrder() {
        val events = mutableListOf<String>()
        lateinit var scope: RealAttemptScope
        var drainSawPublishedBinding = false
        val registry = AttemptRegistry()
        val slot = FakeClientSlot()
        val session =
            ConnectionSession(
                registry = registry,
                handoff = SessionHandoffOwnership(AtomicBoolean(false)),
                clientSlot = slot,
                bluetooth = FakeBluetoothRequests(),
            )
        val network =
            object : AttemptNetworkPort {
                override fun endpointSelfContained(endpoint: Iap2SenderSession.CarPlayEndpoint): Boolean = false

                override fun hasUsableAddresses(endpoint: Iap2SenderSession.CarPlayEndpoint): Boolean = true

                override fun awaitInvite(
                    attempt: Attempt,
                    timeoutMillis: Long,
                ): Boolean {
                    events += "awaitInvite"
                    return true
                }

                override fun resolve(
                    attempt: Attempt,
                    allowGatewayFallback: Boolean,
                ): Iap2SenderSession.CarPlayEndpoint {
                    events += "resolve"
                    return attempt.input.endpoint
                }

                override fun wifiDetached(attempt: Attempt): Boolean = false

                override fun mergePending(
                    attempt: Attempt,
                    resolved: Iap2SenderSession.CarPlayEndpoint,
                ): Iap2SenderSession.CarPlayEndpoint {
                    events += "mergePending"
                    return resolved
                }

                override fun drainPending(client: AirPlayClient) {
                    events += "drainPending"
                    drainSawPublishedBinding =
                        slot.current === client &&
                        registry.scopeForClient(client) === scope
                }
            }
        val clients =
            object : AttemptClientPort {
                override fun create(
                    attempt: Attempt,
                    endpoint: Iap2SenderSession.CarPlayEndpoint,
                    onMilestone: (ConnectionMilestone, String) -> Unit,
                ): AirPlayClient {
                    events += "create"
                    return AirPlayClient(endpoint, log = {}).also {
                        onMilestone(ConnectionMilestone.AIRPLAY_CONNECTED, "connected")
                    }
                }

                override fun runPairing(client: AirPlayClient): PairVerifyClient.ControlKeys? {
                    events += "runPairing"
                    return keys()
                }

                override fun skipPairing(
                    client: AirPlayClient,
                    reason: String,
                ) = Unit

                override fun reconnect(
                    client: AirPlayClient,
                    timeoutMillis: Int,
                ): Boolean = true

                override fun close(client: AirPlayClient) = Unit

                override fun runSetup(client: AirPlayClient): AirPlayClient.SetupInfo? {
                    events += "runSetup"
                    return setup()
                }

                override fun retryWithPairing(
                    client: AirPlayClient,
                    windowMillis: Long,
                ): PairVerifyClient.ControlKeys? = null
            }
        val lifecycle =
            object : AttemptLifecyclePort {
                override fun releaseHandoff(attempt: Attempt) = Unit

                override fun retireRound() {
                    events += "retireRound"
                }

                override fun setBtSessionActive(active: Boolean) {
                    events += "setBtSessionActive=$active"
                }

                override fun updateIdentityWarning(
                    attempt: Attempt,
                    client: AirPlayClient,
                ) {
                    events += "updateIdentityWarning"
                }

                override fun scheduleInviteRetry(attempt: Attempt): Boolean = false

                override fun setupRejected(
                    attempt: Attempt,
                    client: AirPlayClient,
                ) = Unit
            }
        val output = RecordingOutput()
        val runner =
            AttemptRunner(
                session = session,
                network = network,
                join = NoopJoin,
                clients = clients,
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
        scope = RealAttemptScope("attempt-runner", observation)
        val attempt = session.activateAttempt(input(), scope)
        val facts = AttemptRunFacts()

        val prepared = runner.prepare(attempt, facts)

        assertNotNull(prepared)
        assertSame(scope, registry.activeScope())
        assertSame(scope, registry.scopeForClient(prepared!!.client))
        assertTrue(scope.isActive)
        assertTrue(facts.airPlayConnected.get())
        assertEquals(
            listOf(
                "awaitInvite",
                "resolve",
                "mergePending",
                "retireRound",
                "setBtSessionActive=true",
                "create",
                "drainPending",
                "runPairing",
                "runSetup",
                "updateIdentityWarning",
            ),
            events,
        )
        assertTrue("drain 之前 client 必须已发布到槽与 registry", drainSawPublishedBinding)
        assertTrue(output.stages.contains(ConnectionStage.PAIRING))
        assertTrue(output.stages.contains(ConnectionStage.SETUP))
        assertTrue(output.milestones.contains(ConnectionMilestone.AIRPLAY_CONNECTED))
        prepared.client.close()
    }

    @Test
    fun cancelledAttemptStopsBeforeDiscoveryAndReleasesHandoff() {
        val released = AtomicBoolean(false)
        val session =
            ConnectionSession(
                AttemptRegistry(),
                SessionHandoffOwnership(AtomicBoolean(false)),
                FakeClientSlot(),
                FakeBluetoothRequests(),
            )
        val scope = RealAttemptScope("attempt-cancelled", observation)
        scope.cancel(DiagnosticCode.USER_STOP)
        val attempt = Attempt(input(), scope)
        val output = RecordingOutput()
        val runner =
            AttemptRunner(
                session = session,
                network = NoopNetwork,
                join = NoopJoin,
                clients = NoopClients,
                lifecycle =
                    object : AttemptLifecyclePort {
                        override fun releaseHandoff(attempt: Attempt) {
                            released.set(true)
                        }

                        override fun retireRound() = Unit

                        override fun setBtSessionActive(active: Boolean) = Unit

                        override fun updateIdentityWarning(
                            attempt: Attempt,
                            client: AirPlayClient,
                        ) = Unit

                        override fun scheduleInviteRetry(attempt: Attempt): Boolean = false

                        override fun setupRejected(
                            attempt: Attempt,
                            client: AirPlayClient,
                        ) = Unit
                    },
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

        assertEquals(null, runner.prepare(attempt, AttemptRunFacts()))
        assertTrue(released.get())
        assertTrue(output.logs.contains("AIRPLAY: 用户已取消——中止配对"))
    }

    private fun input(): AttemptInput =
        AttemptInput(
            context = context,
            endpoint = endpoint(),
            source = "test",
            peerAddress = null,
            verifiedCurrentNetwork = null,
            requireCurrentBinding = false,
            claimLease = null,
        )

    private fun endpoint(): Iap2SenderSession.CarPlayEndpoint =
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "ssid",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = 0,
            deviceIdentifier = null,
            publicKey = null,
            sourceVersion = null,
            ipAddresses = listOf("127.0.0.1"),
            observation = observation,
        )

    private fun keys(): PairVerifyClient.ControlKeys =
        PairVerifyClient.ControlKeys(
            phoneWriteKey = ByteArray(16) { 1 },
            phoneReadKey = ByteArray(16) { 2 },
            sharedSecret = ByteArray(16) { 3 },
        )

    private fun setup(): AirPlayClient.SetupInfo =
        AirPlayClient.SetupInfo(
            eventPort = 1,
            timingPort = 2,
            keepAlivePort = null,
            enabledFeatures = emptyList(),
            displayWidth = 800,
            displayHeight = 480,
            displayUuid = null,
            maxFps = 30,
        )

    private class FakeClientSlot : CurrentClientSlot {
        override var current: AirPlayClient? = null
    }

    private class FakeBluetoothRequests : BluetoothDetachRequests {
        override fun retireBluetoothForPairingRetry() = Unit

        override fun dropBluetoothAfterEndpointTimeout() = Unit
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

    private object NoopJoin : AttemptJoinPort {
        override fun dispatch(
            attempt: Attempt,
            onResult: (Boolean) -> Unit,
        ): Boolean = true

        override fun reportJoinFailure(attempt: Attempt) = Unit

        override fun recoverHandoff(
            attempt: Attempt,
            code: DiagnosticCode?,
        ): Boolean = false

        override fun finishFailedJoin(attempt: Attempt) = Unit

        override fun cancelClaim(attempt: Attempt) = Unit

        override fun prepareDiscovery(attempt: Attempt): Boolean = true
    }

    private object NoopClients : AttemptClientPort {
        override fun create(
            attempt: Attempt,
            endpoint: Iap2SenderSession.CarPlayEndpoint,
            onMilestone: (ConnectionMilestone, String) -> Unit,
        ): AirPlayClient = error("cancelled runner must not create a client")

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

        override fun runSetup(client: AirPlayClient): AirPlayClient.SetupInfo? = null

        override fun retryWithPairing(
            client: AirPlayClient,
            windowMillis: Long,
        ): PairVerifyClient.ControlKeys? = null
    }

    private class RecordingOutput : AttemptOutput {
        val logs = mutableListOf<String>()
        val stages = mutableListOf<ConnectionStage>()
        val milestones = mutableListOf<ConnectionMilestone>()

        override val ui: SessionUiPort<SessionController.DialogSpec> = NoopUi

        override fun log(line: String) {
            logs += line
        }

        override fun text(
            id: Int,
            vararg args: Any,
        ): String = "string-$id"

        override fun stage(
            attemptId: String,
            stage: ConnectionStage,
        ) {
            stages += stage
        }

        override val currentStage: ConnectionStage? = null

        override fun milestone(
            attemptId: String,
            milestone: ConnectionMilestone,
            detail: String,
        ) {
            milestones += milestone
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
        ) = Unit

        override fun currentCode(attemptId: String): DiagnosticCode? = null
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
}
