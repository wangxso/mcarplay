package com.mcarplay.app.session

import android.content.Context
import com.mcarplay.app.SessionController
import com.mcarplay.app.SessionHandoffOwnership
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.airplay.PairVerifyClient
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.diagnostics.ConnectionStage
import com.mcarplay.app.diagnostics.ConnectionTimeline
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.iap2.WifiCredentialSource
import com.mcarplay.app.net.SocketLease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A3/A6：runner 只按发现 → 配对 → SETUP 推进，返回后 scope 与 client 绑定仍保留。 */
@RunWith(RobolectricTestRunner::class)
class AttemptRunnerTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val observation = ReceiverObservation(binding = "runner-binding", epoch = 3, session = 2)

    @Test
    fun a3PrepareRunsDiscoveryPairingSetupInOrder() {
        runPreparation(invited = true)
    }

    @Test
    fun inviteTimeoutWithIntactWifiStillResolvesAndPairs() {
        runPreparation(invited = false)
    }

    @Test
    fun wifiLostDuringClientPublicationRetiresItBeforePairing() {
        runPreparation(invited = true, loseDuringPublication = true)
    }

    @Test
    fun missingBindingAfterRecoveryStopsBeforeClientPublication() {
        runPreparation(invited = true, missingBinding = true)
    }

    @Test
    fun disconnectAfterAcceptedSetupLeavesTeardownToTheDisconnectOwner() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            peer.reply = { request ->
                val reply = if (request.method == "SETUP") mapOf("eventPort" to 0L) else mapOf("model" to "test")
                request.respond(200, BinaryPlist.encode(reply))
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                executor.submit { runPreparation(invited = true, cancelAfterSetup = peer) }.get(30, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun plainCancellationAtRetryLogNeverStartsUpgrade() = plainSetup(Interruption.LOG)

    @Test
    fun plainTakeoverAtResetKeepsAcceptedSetup() = plainSetup(Interruption.BEFORE_RESET)

    @Test
    fun plainCancellationAfterResetDoesNotRedial() = plainSetup(Interruption.AFTER_RESET)

    @Test
    fun plainTakeoverAtUpgradeCannotResetAcceptedSetup() = plainSetup(Interruption.UPGRADE)

    @Test
    fun plainTakeoverAtRejectionKeepsAcceptedSetup() = plainSetup(Interruption.REJECTION)

    @Test
    fun plainTakeoverAfterSuccessfulRetryLeavesOnlyOneTeardown() = plainSetup(Interruption.RETRIED)

    @Test
    fun plainRetryStillSucceedsAfterNonDictionaryReply() = plainSetup(Interruption.NONE)

    private enum class Interruption { LOG, BEFORE_RESET, AFTER_RESET, UPGRADE, REJECTION, RETRIED, NONE }

    private fun plainSetup(interruption: Interruption) {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val scope = RealAttemptScope("plain", observation)
            val lease = scope.own(SocketLease(null, {}))
            val registry = AttemptRegistry()
            val session =
                ConnectionSession(
                    registry,
                    SessionHandoffOwnership(AtomicBoolean(false)),
                    FakeClientSlot(),
                    FakeBluetoothRequests(),
                )
            val target = endpoint().copy(airPlayPort = peer.port, advertisedFeatures = 128L)
            val attempt = session.activateAttempt(input().copy(endpoint = target, socketLease = lease), scope)
            val logs = mutableListOf<String>()
            val client = AirPlayClient(target, logs::add, socketLease = lease)
            val arrived = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val events = mutableListOf<String>()
            val first = AtomicBoolean(true)
            peer.reply = { request ->
                when {
                    request.method == "SETUP" && first.getAndSet(false) -> request.respond(200, BinaryPlist.encode(listOf("invalid")))
                    request.method == "SETUP" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))
                    request.path == "/info" -> request.respond(200, BinaryPlist.encode(mapOf("model" to "test")))
                    else -> request.respond(200)
                }
            }

            fun pause(point: Interruption) {
                if (point != interruption) return
                arrived.countDown()
                check(resume.await(8, TimeUnit.SECONDS))
            }
            val clients =
                object : AttemptClientPort by NoopClients {
                    override fun create(
                        attempt: Attempt,
                        endpoint: Iap2SenderSession.CarPlayEndpoint,
                        onMilestone: (ConnectionMilestone, String) -> Unit,
                    ): AirPlayClient = client

                    override fun skipPairing(
                        client: AirPlayClient,
                        reason: String,
                    ) = client.skipPairing(reason)

                    override fun reconnect(
                        client: AirPlayClient,
                        timeoutMillis: Int,
                    ): Boolean {
                        if (timeoutMillis == 2_000) events.add("redial")
                        return client.reconnect(timeoutMillis)
                    }

                    override fun runSetup(
                        client: AirPlayClient,
                        keys: PairVerifyClient.ControlKeys?,
                    ): AirPlayClient.SetupInfo? {
                        val setup = client.runSetup()
                        if (setup != null) pause(Interruption.RETRIED)
                        return setup
                    }

                    override fun close(client: AirPlayClient) {
                        pause(Interruption.BEFORE_RESET)
                        client.closeUnlessTeardown()
                        pause(Interruption.AFTER_RESET)
                    }

                    override fun retryWithPairing(
                        client: AirPlayClient,
                        windowMillis: Long,
                    ): PairVerifyClient.ControlKeys? {
                        events.add("upgrade")
                        pause(Interruption.UPGRADE)
                        return if (interruption == Interruption.REJECTION) null else client.retryWithPairing(0)
                    }
                }
            val lifecycle =
                object : AttemptLifecyclePort {
                    override fun releaseHandoff(attempt: Attempt) = Unit

                    override fun retireRound() = Unit

                    override fun setBtSessionActive(active: Boolean) = Unit

                    override fun scheduleInviteRetry(attempt: Attempt): Boolean = false

                    override fun setupRejected(
                        attempt: Attempt,
                        client: AirPlayClient,
                    ) {
                        pause(Interruption.REJECTION)
                        client.closeUnlessTeardown()
                    }
                }
            val runner =
                AttemptRunner(
                    session,
                    NoopNetwork,
                    NoopJoin,
                    clients,
                    lifecycle,
                    object : PairingPreferences {
                        override fun allowPlainAfterFailure() = false
                    },
                    object : AttemptOutput by RecordingOutput() {
                        override fun log(line: String) {
                            if ("2s 后重连重试" in line) pause(Interruption.LOG)
                        }
                    },
                    uptimeMillis = { 0L },
                    ctrlInviteWaitMs = 1,
                    pairingUpgradeWindowMs = 0,
                    initialSetupWindowMs = if (interruption in listOf(Interruption.UPGRADE, Interruption.REJECTION)) 0 else 30_000,
                )
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<PreparedAttempt?> { runner.prepare(attempt, AttemptRunFacts()) }
                if (interruption != Interruption.NONE) {
                    assertTrue("did not reach $interruption", arrived.await(8, TimeUnit.SECONDS))
                    client.preserveChannelsForTeardown()
                    assertEquals(interruption != Interruption.AFTER_RESET, client.teardownOwnsChannels)
                    if (interruption != Interruption.UPGRADE) {
                        registry.cancelActive(DiagnosticCode.USER_STOP)
                        client.cancelled = true
                    }
                    resume.countDown()
                    assertNull(result.get(4, TimeUnit.SECONDS))
                    if (interruption == Interruption.UPGRADE) registry.cancelActive(DiagnosticCode.USER_STOP)
                } else {
                    assertNotNull(result.get(8, TimeUnit.SECONDS))
                }
                assertTrue(logs.any { "SETUP 应答不是字典" in it })
                assertTrue("$interruption must not upgrade", logs.none { "尝试加密升级" in it })
                assertEquals("SETUP", peer.next()!!.method)
                val retried = interruption == Interruption.RETRIED || interruption == Interruption.NONE
                assertEquals(if (retried) 1 else 0, events.count { it == "redial" })
                assertEquals(interruption in listOf(Interruption.UPGRADE, Interruption.REJECTION), "upgrade" in events)
                if (retried) {
                    assertEquals("SETUP", peer.next()!!.method)
                    assertEquals("/info", peer.next()!!.path)
                }
                if (interruption != Interruption.AFTER_RESET) {
                    assertTrue(executor.submit<Boolean> { client.teardownSession() }.get(3, TimeUnit.SECONDS))
                    assertEquals("TEARDOWN", peer.next()?.method)
                    assertTrue(client.teardownSession())
                }
                assertNull(peer.next(50))
            } finally {
                resume.countDown()
                client.close()
                scope.supersede()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun lossDuringEndpointRefreshStopsTheRealPairingLoopBeforeDialing() {
        lateinit var client: AirPlayClient
        val timeline = ConnectionTimeline(sink = {})
        val scope = RealAttemptScope(timeline.begin("test"), observation)
        timeline.stage(scope.id, ConnectionStage.DISCOVERY)
        var ticks = 0
        client =
            AirPlayClient(
                endpoint(),
                log = {},
                endpointRefresher = {
                    scope.stopDiscoveryOnWifiLoss(timeline)
                    client.cancelled = true
                    null
                },
                retryTick = { ticks++ },
            )

        assertNull(client.runPairing(120_000L, retry = true, nowMillis = { 0L }, sleep = { error("unexpected retry") }))
        assertEquals(0, ticks)
        assertEquals(DiagnosticCode.WIFI_LOST, timeline.snapshot()!!.code)
    }

    private fun runPreparation(
        invited: Boolean,
        loseDuringPublication: Boolean = false,
        missingBinding: Boolean = false,
        cancelAfterSetup: AirPlayRecordLifecycleTest.Peer? = null,
    ) {
        val events = mutableListOf<String>()
        val timeline = ConnectionTimeline(sink = {})
        val scope = RealAttemptScope(timeline.begin("test"), observation)
        timeline.stage(scope.id, ConnectionStage.DISCOVERY)
        var drainSawPublishedBinding = false
        val registry = AttemptRegistry()
        val slot = FakeClientSlot { if (loseDuringPublication) scope.stopDiscoveryOnWifiLoss(timeline) }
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
                    return invited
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
                ): AirPlayClient? {
                    events += "create"
                    if (missingBinding) {
                        scope.stopDiscoveryOnWifiLoss(timeline)
                        return null
                    }
                    if (cancelAfterSetup != null) {
                        val lease = scope.own(SocketLease(null, {}))
                        return AirPlayClient(endpoint.copy(airPlayPort = cancelAfterSetup.port), log = {}, socketLease = lease)
                    }
                    return AirPlayClient(endpoint, log = {}).also {
                        if (!loseDuringPublication) onMilestone(ConnectionMilestone.AIRPLAY_CONNECTED, "connected")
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

                override fun close(client: AirPlayClient) {
                    if (cancelAfterSetup != null) {
                        events += "runnerClose"
                        client.close()
                    }
                }

                override fun runSetup(
                    client: AirPlayClient,
                    keys: PairVerifyClient.ControlKeys?,
                ): AirPlayClient.SetupInfo? {
                    events += "runSetup"
                    if (cancelAfterSetup != null) {
                        assertTrue(client.reconnect())
                        val accepted = requireNotNull(client.runSetup())
                        client.preserveChannelsForTeardown()
                        registry.cancelActive(DiagnosticCode.USER_STOP)
                        return accepted
                    }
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
                    slot.current?.close()
                    slot.current = null
                }

                override fun setBtSessionActive(active: Boolean) {
                    events += "setBtSessionActive=$active"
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
        val attempt = session.activateAttempt(input(), scope)
        val facts = AttemptRunFacts()

        val prepared = runner.prepare(attempt, facts)

        if (cancelAfterSetup != null) {
            val client = requireNotNull(slot.current)
            try {
                assertNull(prepared)
                assertFalse("runnerClose" in events)
                assertEquals("SETUP", cancelAfterSetup.next()!!.method)
                assertEquals("/info", cancelAfterSetup.next()!!.path)
                assertTrue(client.teardownSession())
                assertEquals("TEARDOWN", cancelAfterSetup.next()!!.method)
                assertNull(cancelAfterSetup.next(50))
            } finally {
                client.close()
                scope.supersede()
            }
            return
        }
        if (loseDuringPublication || missingBinding) {
            assertNull(prepared)
            assertNull(slot.current)
            assertFalse(facts.airPlayConnected.get())
            assertFalse("drainPending" in events)
            assertFalse("runPairing" in events)
            assertEquals(DiagnosticCode.WIFI_LOST, scope.cancelReason)
            return
        }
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
        val scope = RealAttemptScope("attempt-cancelled", observation)
        scope.cancel(DiagnosticCode.USER_STOP)
        val attempt = Attempt(input(), scope)
        val output = RecordingOutput()
        val runner = discoveryRunner(NoopNetwork, output, released)

        assertNull(runner.prepare(attempt, AttemptRunFacts()))
        assertTrue(released.get())
        assertTrue(output.logs.contains("AIRPLAY: 用户已取消——中止配对"))
    }

    @Test
    fun discoveryRetryRequiresOptInAndStartsFreshOnceAcrossReceivers() {
        assertFalse(CompatibilityPrefs.discoveryWifiRetry(context))
        CompatibilityPrefs.setDiscoveryWifiRetry(context, true)
        assertTrue(CompatibilityPrefs.discoveryWifiRetry(context))
        CompatibilityPrefs.setDiscoveryWifiRetry(context, false)
        for (manufacturer in listOf(null, "CHERY", "BMW Group")) {
            val retry = DiscoveryWifiRetry()
            val timeline = ConnectionTimeline(sink = {})
            val scope = RealAttemptScope(timeline.begin("test"), observation)
            timeline.stage(scope.id, ConnectionStage.DISCOVERY)
            val original =
                endpoint().copy(
                    airPlayPort = 7000,
                    receiverSignals = ReceiverProfile.Signals(manufacturer = manufacturer),
                    wifiCredentialSource = WifiCredentialSource.ACCESSORY,
                )
            val fresh = retry.endpointForRediscovery(original)
            assertSame(original.observation, fresh.observation)
            assertSame(original.receiverSignals, fresh.receiverSignals)
            assertEquals(WifiCredentialSource.CURRENT_NETWORK, fresh.wifiCredentialSource)
            assertTrue(fresh.ipAddresses.isEmpty())
            assertEquals(0, fresh.airPlayPort)
            assertFalse(fresh.hasCompleteWifiCredentials)
            var elapsed = 0L

            fun recover() =
                retry.await(1, scope, { true }, { "fresh".takeIf { elapsed >= 1_400L } }, { elapsed }) {
                    elapsed += it
                    true
                }
            assertNull(recover())
            scope.stopDiscoveryOnWifiLoss(timeline)
            assertEquals("fresh", recover())
            assertEquals(1_400L, elapsed)
            assertNull(recover())
            assertFalse(scope.isActive)
            assertEquals(DiagnosticCode.WIFI_LOST, timeline.snapshot()?.code)
        }
    }

    @Test
    fun discoveryRetryStopsOnCancellationSupersessionAndTimeoutEvenIfTheLastProbeMatches() {
        for (reason in listOf("cancel", "replace", "late", "lost")) {
            val retry = DiscoveryWifiRetry()
            val scope = RealAttemptScope("old", observation)
            scope.cancel(DiagnosticCode.WIFI_LOST)
            var current = true
            var elapsed = 0L
            val result =
                retry.await(
                    round = 1,
                    scope = scope,
                    current = { current },
                    probe = {
                        when (reason) {
                            "cancel" -> current = false
                            "replace" -> scope.supersede()
                            "late" -> elapsed += 4_001L
                        }
                        "candidate".takeUnless { reason == "lost" }
                    },
                    now = { elapsed },
                    sleep = {
                        elapsed += it
                        true
                    },
                )
            assertNull(result)
            if (reason == "lost") assertEquals(4_000L, elapsed)
        }
    }

    @Test
    fun wifiLossDuringInviteOrResolutionStopsBeforePairingAcrossReceivers() {
        val receivers =
            listOf(
                ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"),
                ReceiverProfile.Signals(),
                ReceiverProfile.Signals(manufacturer = "BMW Group", model = "MGU-44"),
            )
        for (receiver in receivers) {
            for (loseDuringInvite in listOf(true, false)) {
                val timeline = ConnectionTimeline(sink = {})
                val scope = RealAttemptScope(timeline.begin("test"), observation)
                timeline.milestone(scope.id, ConnectionMilestone.WIFI_JOINED)
                timeline.stage(scope.id, ConnectionStage.DISCOVERY)
                val endpoint = endpoint().copy(receiverSignals = receiver, ipAddresses = emptyList())
                val attempt = Attempt(input().copy(endpoint = endpoint), scope)
                val output = RecordingOutput()
                var resolves = 0
                val network =
                    object : AttemptNetworkPort by NoopNetwork {
                        override fun awaitInvite(
                            attempt: Attempt,
                            timeoutMillis: Long,
                        ): Boolean {
                            if (loseDuringInvite) scope.stopDiscoveryOnWifiLoss(timeline)
                            return false
                        }

                        override fun resolve(
                            attempt: Attempt,
                            allowGatewayFallback: Boolean,
                        ): Iap2SenderSession.CarPlayEndpoint {
                            resolves++
                            scope.stopDiscoveryOnWifiLoss(timeline)
                            return endpoint.copy(ipAddresses = listOf("192.0.2.1"), airPlayPort = 7000)
                        }

                        override fun mergePending(
                            attempt: Attempt,
                            resolved: Iap2SenderSession.CarPlayEndpoint,
                        ): Iap2SenderSession.CarPlayEndpoint = error("lost binding must not consume late endpoints")
                    }
                val runner = discoveryRunner(network, output)

                assertNull(runner.prepare(attempt, AttemptRunFacts()))

                assertEquals(if (loseDuringInvite) 0 else 1, resolves)
                assertEquals(DiagnosticCode.WIFI_LOST, scope.cancelReason)
                assertTrue(scope.isCurrent)
                assertFalse(scope.isActive)
                timeline.abandon(scope.id, cancelled = true)
                assertEquals("failed", timeline.snapshot()!!.status)
                assertEquals(DiagnosticCode.WIFI_LOST, timeline.snapshot()!!.code)
                assertTrue(output.milestones.isEmpty())
                assertTrue(output.logs.none { it.contains("用户已取消") })
            }
        }
    }

    @Test
    fun staleLossDoesNotEndAnotherAttemptOrStopStreaming() {
        val timeline = ConnectionTimeline(sink = {})
        val old = RealAttemptScope(timeline.begin("old"), observation)
        val current = RealAttemptScope(timeline.begin("new"), observation)
        timeline.stage(current.id, ConnectionStage.DISCOVERY)
        old.stopDiscoveryOnWifiLoss(timeline)
        assertEquals("waiting", timeline.snapshot()!!.status)
        assertTrue(current.isActive)
        timeline.media(current.id, video = true, bytes = 1)
        current.stopDiscoveryOnWifiLoss(timeline)
        assertEquals("streaming", timeline.snapshot()!!.status)
        assertTrue(current.isActive)
    }

    @Test
    fun wifiLossKeepsDetachedPeerForRecoveryOnlyUntilSuperseded() {
        val timeline = ConnectionTimeline(sink = {})
        val scope = RealAttemptScope(timeline.begin("test"), observation)
        timeline.stage(scope.id, ConnectionStage.DISCOVERY)
        val handoff = SessionHandoffOwnership(AtomicBoolean(false))
        assertTrue(handoff.begin(observation, wifiPeer = "peer"))
        assertTrue(handoff.keepWifiAfterLinkLoss(observation))

        scope.stopDiscoveryOnWifiLoss(timeline)

        assertTrue(scope.canRecoverWifiLoss)
        assertEquals("peer", handoff.detachedWifiPeer(observation))
        timeline.retryBluetooth(scope.id)
        assertEquals(ConnectionStage.BLUETOOTH, timeline.snapshot()!!.stage)
        scope.supersede()
        assertFalse(scope.canRecoverWifiLoss)
    }

    @Test
    fun userCancellationWhileReportingLossRemainsUserStop() {
        lateinit var scope: RealAttemptScope
        val timeline =
            ConnectionTimeline(sink = { line ->
                if (line.contains("WARNING")) scope.cancel(DiagnosticCode.USER_STOP)
            })
        scope = RealAttemptScope(timeline.begin("test"), observation)
        timeline.stage(scope.id, ConnectionStage.DISCOVERY)

        scope.stopDiscoveryOnWifiLoss(timeline)
        timeline.abandon(scope.id, cancelled = true, cancelReason = scope.cancelReason)

        assertEquals(DiagnosticCode.USER_STOP, timeline.snapshot()!!.code)
        assertFalse(scope.canRecoverWifiLoss)
    }

    @Test
    fun pairingCleanupDuringCancellationPreservesFirstWifiLoss() {
        val timeline = ConnectionTimeline(sink = {})
        val scope = RealAttemptScope(timeline.begin("test"), observation)
        timeline.stage(scope.id, ConnectionStage.DISCOVERY)
        scope.own(
            AutoCloseable {
                timeline.abandon(scope.id, !scope.isActive, cancelReason = scope.cancelReason)
            },
        )

        scope.stopDiscoveryOnWifiLoss(timeline)

        assertEquals("failed", timeline.snapshot()!!.status)
        assertEquals(DiagnosticCode.WIFI_LOST, timeline.snapshot()!!.code)
    }

    private fun discoveryRunner(
        network: AttemptNetworkPort,
        output: RecordingOutput,
        released: AtomicBoolean = AtomicBoolean(false),
    ): AttemptRunner {
        val session =
            ConnectionSession(
                AttemptRegistry(),
                SessionHandoffOwnership(AtomicBoolean(false)),
                FakeClientSlot(),
                FakeBluetoothRequests(),
            )
        val runner =
            AttemptRunner(
                session = session,
                network = network,
                join = NoopJoin,
                clients = NoopClients,
                lifecycle =
                    object : AttemptLifecyclePort {
                        override fun releaseHandoff(attempt: Attempt) {
                            released.set(true)
                        }

                        override fun retireRound() = Unit

                        override fun setBtSessionActive(active: Boolean) = Unit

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
        return runner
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

    private class FakeClientSlot(
        private val onPublish: () -> Unit = {},
    ) : CurrentClientSlot {
        override var current: AirPlayClient? = null
            set(value) {
                field = value
                if (value != null) onPublish()
            }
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

        override fun runSetup(
            client: AirPlayClient,
            keys: PairVerifyClient.ControlKeys?,
        ): AirPlayClient.SetupInfo? = null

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
