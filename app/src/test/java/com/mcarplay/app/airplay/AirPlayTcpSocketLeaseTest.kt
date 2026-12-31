package com.mcarplay.app.airplay

import com.mcarplay.app.DisconnectLive
import com.mcarplay.app.DisconnectSnapshot
import com.mcarplay.app.DisconnectTail
import com.mcarplay.app.NamedTasks
import com.mcarplay.app.PendingTeardown
import com.mcarplay.app.SessionController
import com.mcarplay.app.compat.PolicyFreezeBoundary
import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.CarPlayDeviceIdentifierSource
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.net.EndpointCandidate
import com.mcarplay.app.net.EndpointCandidateBindingGuard
import com.mcarplay.app.net.EndpointCandidateBindingSource
import com.mcarplay.app.net.EndpointCandidateIdentitySource
import com.mcarplay.app.net.EndpointCandidateOutcome
import com.mcarplay.app.net.EndpointCandidateRace
import com.mcarplay.app.net.EndpointCandidateRaceHandle
import com.mcarplay.app.net.EndpointCandidateRaceResult
import com.mcarplay.app.net.EndpointCandidateVerifiedEndpoint
import com.mcarplay.app.net.NetworkSocketOps
import com.mcarplay.app.net.NetworkSocketProvider
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.VerifiedSocketProvider
import com.mcarplay.app.session.RealAttemptScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AirPlayTcpSocketLeaseTest {
    @Test
    fun disabledKeepsLegacyControlEventsAndIndependentInfoWithoutLeaseLogs() {
        Round(enabled = false).use { round ->
            val client = round.client()
            assertTrue(client.reconnect())
            round.sendEventsAndSideInfo(client)
            assertTrue(client.record())
            assertEquals("1", round.peer.next()!!.cseq)
            assertEquals(0, round.ops.calls.get())
            assertTrue(round.diagnostics().isEmpty())
        }
    }

    @Test
    fun leasedInfoPublishesLatestEndpointAndInfoFactsAtomically() {
        Round().use { round ->
            round.peer.reply = { request ->
                if (request.path == "/info") {
                    request.respond(200, BinaryPlist.encode(mapOf("features" to 0L, "model" to "leased-refresh")))
                } else if (request.method == "SETUP") {
                    request.respond(200, BinaryPlist.encode(mapOf("eventPort" to round.peer.port.toLong())))
                } else {
                    request.respond(200)
                }
            }
            lateinit var client: AirPlayClient
            var changed = false
            round.onLog = { line ->
                if (!changed && "/info 顶层字段" in line) {
                    changed = true
                    assertFalse(Thread.holdsLock(client))
                    assertTrue(client.updateEndpoint(client.currentEndpoint.copy(sourceVersion = "777.1"), "metadata"))
                }
            }
            client = round.client()
            assertTrue(client.reconnect())
            assertTrue(round.logs.joinToString("\n"), client.runSetup() != null)
            val snapshot = client.frozenCompatibilitySnapshot()
            assertEquals("leased-refresh", snapshot.inputs.signals.model)
            assertEquals(PolicyFreezeBoundary.AIRPLAY_INFO, snapshot.boundary)
            assertEquals("777.1", client.currentEndpoint.sourceVersion)
            assertTrue(client.record())
            assertEquals(listOf("SETUP", "GET", "RECORD"), List(3) { round.peer.next()!!.method })
        }
    }

    @Test
    fun eachNewSocketBindsBeforeConnectAndAnExistingConnectionIsReused() {
        Round().use { round ->
            val client = round.client(race = true)
            assertTrue(client.reconnect())
            val probe = round.peer.next()!!
            assertEquals("/info", probe.path)
            assertTrue(round.ops.sockets[0].isClosed)
            assertTrue(client.reconnect())
            assertEquals(2, round.ops.calls.get())
            assertTrue(client.record())
            val control = round.peer.next()!!
            assertNotSame(probe.connection, control.connection)
            assertEquals("1", control.cseq)
            round.sendEventsAndSideInfo(client)
            assertEquals(List(4) { listOf("bind", "connect") }.flatten(), round.ops.order)
            assertEquals(listOf(true, false, false, true), round.ops.sockets.map { it.isClosed })
            assertEquals(listOf("NETWORK: socket lease active vpn=false"), round.diagnostics())
            client.close()
            assertTrue(round.ops.sockets.all { it.isClosed })
        }
    }

    @Test
    fun mismatchedGuardSkipsTheWholeAttemptEvenAfterReplacement() {
        Round().use { round ->
            round.bound = "wifi-b"
            val client = round.client(race = true)
            assertTrue(client.reconnect())
            assertEquals("/info", round.peer.next()!!.path)
            round.sendEventsAndSideInfo(client)
            client.close()
            round.bound = "wifi-a"
            assertTrue(round.client(race = true).reconnect())
            round.lease!!.udp().use { assertFalse(it.isClosed) }
            assertEquals(0, round.ops.calls.get())
            assertEquals(0, round.ops.udpBinds.get())
            assertEquals(listOf("NETWORK: socket lease skipped reason=network_mismatch"), round.diagnostics())
        }
    }

    @Test
    fun deniedBindingFallsBackOnEveryPathWithOneRedactedDiagnostic() {
        Round().use { round ->
            round.ops.failure = SocketException("EPERM private-network-detail")
            val client = round.client(race = true)
            assertTrue(client.reconnect())
            assertEquals("/info", round.peer.next()!!.path)
            assertTrue(client.record())
            assertEquals("RECORD", round.peer.next()!!.method)
            round.sendEventsAndSideInfo(client)
            assertEquals(4, round.ops.calls.get())
            assertEquals(listOf("NETWORK: socket lease bind_failed kind=tcp reason=eperm vpn=false"), round.diagnostics())
            assertFalse(round.logs.any { it.contains("private-network-detail") })
            round.scope.cancel(DiagnosticCode.USER_STOP)
            assertFalse(client.sessionActive)
            assertFalse(client.reconnect())
        }
    }

    @Test
    fun lossDuringWinnerConnectClosesWinnerBeforeLegacyFallback() {
        Round().use { round ->
            round.ops.afterConnect = { if (it == 2) round.bound = "wifi-b" }
            val client = round.client(race = true)
            assertTrue(client.reconnect())
            assertEquals(2, round.ops.calls.get())
            assertTrue(round.ops.sockets.all { it.isClosed })
            assertFalse(round.logs.any { it.contains("候选竞速胜出）") })
            assertEquals(1, round.diagnostics().count { it.endsWith("reason=network_mismatch") })
            assertTrue(client.record())
        }
    }

    @Test
    fun endpointUpdateWhileConnectingCannotPublishTheOldWinnerOrRetryTheOldAddress() {
        Round().use { round ->
            val client = round.client(race = true)
            round.ops.afterConnect = {
                if (it == 2) client.updateEndpoint(client.currentEndpoint.copy(ipAddresses = listOf("127.0.0.2")), "test")
            }
            assertFalse(client.reconnect())
            assertNull(client.activeHost)
            assertEquals(2, round.ops.calls.get())
            assertTrue(round.ops.sockets.all { it.isClosed })
        }
    }

    @Test(timeout = 10_000L)
    fun lateProbeFactoryResultAfterScopeCancellationCannotConnect() {
        Round().use { round ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val executor = Executors.newSingleThreadExecutor()
            val client = round.client(race = true)
            round.ops.beforeReturn = {
                entered.countDown()
                release.await(4, TimeUnit.SECONDS)
            }
            try {
                val result = executor.submit<Boolean> { client.reconnect() }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                round.scope.cancel(DiagnosticCode.USER_STOP)
                release.countDown()
                assertFalse(result.get(2, TimeUnit.SECONDS))
                assertTrue(round.ops.closed.await(2, TimeUnit.SECONDS))
                assertEquals(listOf("bind"), round.ops.order)
                assertNull(client.activeHost)
                assertTrue(round.diagnostics().isEmpty())
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun clientRebuildSharesLeaseAndOldScopeCannotCloseTheNextAttempt() {
        Round().use { old ->
            val first = old.client()
            assertTrue(first.reconnect())
            val replacement = old.client()
            assertTrue(replacement.reconnect())
            first.close()
            assertTrue(replacement.record())
            assertEquals(listOf(true, false), old.ops.sockets.map { it.isClosed })
            assertEquals(1, old.diagnostics().size)
            Round().use { next ->
                val current = next.client()
                assertTrue(current.reconnect())
                old.scope.supersede()
                old.scope.cancel(DiagnosticCode.USER_STOP)
                old.lease!!.close()
                assertTrue(old.ops.sockets.all { it.isClosed })
                assertFalse(replacement.reconnect())
                assertEquals(2, old.ops.calls.get())
                assertTrue(current.record())
                assertEquals(listOf(false), next.ops.sockets.map { it.isClosed })
            }
        }
    }

    @Test
    fun staleSideProbeCannotFollowAReconnectedControlChannel() {
        Round().use { round ->
            val client = round.client()
            assertTrue(client.reconnect())
            val epoch = client.connectionGeneration
            client.close()
            assertTrue(client.reconnect())
            assertNull(client.probeInfoOnSideConnection(expectedEpoch = epoch))
            assertEquals(2, round.ops.calls.get())
            assertFalse(round.logs.any { it.contains("侧信道") })
        }
    }

    @Test
    fun disconnectKeepsOnlyPublishedChannelsAliveThroughBothTeardowns() {
        Round().use { round ->
            val client = round.client()
            assertTrue(client.reconnect())
            assertTrue(client.record())
            assertEquals("RECORD", round.peer.next()!!.method)
            round.sendEventsAndSideInfo(client)
            val inFlight = round.lease!!.tcp()
            client.preserveChannelsForTeardown()
            round.scope.cancel(DiagnosticCode.USER_STOP)
            round.scope.supersede()
            assertTrue(inFlight.isClosed)
            assertTrue(client.postEventCommand(mapOf("type" to "test"), allowDuringStop = true))
            assertEquals("/command", round.peer.next()!!.path)
            assertTrue(client.stopLikeIphone(0, 1_000))
            assertEquals(listOf("TEARDOWN", "TEARDOWN"), List(2) { round.peer.next()!!.method })
            client.close()
            assertTrue(round.ops.sockets.all { it.isClosed })
        }
    }

    @Test
    fun cancellationDuringFinalWifiQueryCannotPublishOrRetry() = cancelDuringPublication(supersede = false)

    @Test
    fun supersessionDuringFinalWifiQueryCannotPublishOrRetry() = cancelDuringPublication(supersede = true)

    @Test
    fun rebindDuringCapabilityQueryDiscardsWinnerAndDisablesProvider() = changeBinding("capability")

    @Test
    fun rebindDuringFirstHealthyLogDisablesFutureTcpAndUdp() = changeBinding("healthy")

    @Test
    fun rebindInConnectedMilestoneDisablesProviderBeforeReturn() = changeBinding("milestone")

    @Test
    fun stableWifiKeepsProviderAcrossEventsUdpAndReplacement() = changeBinding("stable")

    @Test
    fun switchInsideFirstWifiQueryDisablesProviderBeforeFallback() = changeBinding("first")

    @Test
    fun switchInsideSecondWifiQueryDisablesProviderBeforeFallback() = changeBinding("second")

    @Test
    fun missingBindingIsNotAnObservedMismatch() = changeBinding("missing")

    @Test
    fun cancellationDuringInitialRebindCannotFallBack() = changeBinding("cancel")

    private fun changeBinding(at: String) {
        Round().use { round ->
            val client = round.client(race = true)
            val lease = requireNotNull(round.lease)
            val lock =
                requireNotNull(
                    SocketLease::class.java
                        .getDeclaredField("lock")
                        .apply { isAccessible = true }
                        .get(lease),
                )
            val configured = AtomicBoolean()
            val underLock = AtomicBoolean()
            val queries = AtomicInteger()
            val bindings = CopyOnWriteArrayList<String>()
            val source =
                object : EndpointCandidateBindingSource {
                    override fun boundNetwork(): Any? {
                        if (Thread.holdsLock(client) || Thread.holdsLock(lock)) underLock.set(true)
                        return if (at == "missing") null else round.bound.also(bindings::add)
                    }

                    override fun isWifi(network: Any): Boolean {
                        if (Thread.holdsLock(client) || Thread.holdsLock(lock)) underLock.set(true)
                        val query = queries.incrementAndGet()
                        if (query == 1 && at == "cancel") round.scope.supersede()
                        if ((query == 1 && at in listOf("first", "cancel")) || (query == 2 && at == "second")) round.bound = "wifi-b"
                        if (at == "capability" && configured.compareAndSet(true, false)) round.bound = "wifi-b"
                        return network in listOf("wifi-a", "wifi-b")
                    }

                    override fun interfaceName(network: Any): String = "wlan0"
                }
            client.endpointCandidateBindingGuardFactoryOverride = { EndpointCandidateBindingGuard.open(source) }
            round.onLog = {
                if (it.startsWith("TCP: 控制通道")) configured.set(true)
                if (at == "healthy" && "TCP_CONTROL=HEALTHY" in it) round.bound = "wifi-b"
            }
            val milestones = AtomicInteger()
            client.onMilestone = { step, _ ->
                if (step == ConnectionMilestone.AIRPLAY_CONNECTED) {
                    milestones.incrementAndGet()
                    if (at == "milestone") round.bound = "wifi-b"
                }
            }
            val connected = client.reconnect()
            if (at == "cancel") {
                assertFalse(connected)
                assertEquals(0, round.ops.calls.get())
                assertEquals(0, milestones.get())
                assertFalse(underLock.get())
                return
            }
            assertTrue(connected)
            val early = at in listOf("first", "second", "missing")
            if (!early) assertEquals("/info", round.peer.next()!!.path)
            if (at == "first") assertEquals(listOf("wifi-a", "wifi-a", "wifi-b"), bindings.take(3))
            val before = round.ops.calls.get()
            client.connectEventChannel(null, round.setup())
            assertTrue(client.postEventCommand(mapOf("type" to "test")))
            assertEquals("/command", round.peer.next()!!.path)
            lease.udp().close()
            val after = round.ops.calls.get()
            val winnerClosed = !early && round.ops.sockets[1].isClosed
            client.close()
            if (!early) round.bound = "wifi-a"
            val replacement = round.client()
            assertTrue(replacement.reconnect())
            assertTrue(replacement.record())
            assertEquals("RECORD", round.peer.next()!!.method)
            val actual = listOf(before, after, round.ops.udpBinds.get(), round.ops.calls.get())
            val expected =
                when (at) {
                    "stable" -> listOf(2, 3, 1, 4)
                    "missing" -> listOf(1, 2, 1, 3)
                    "first", "second" -> listOf(0, 0, 0, 0)
                    else -> listOf(2, 2, 0, 2)
                }
            println("binding=$at reads=$bindings control,event,udp,rebuild=$actual ${round.diagnostics()}")
            assertEquals("$at ${round.diagnostics()}", expected, actual)
            assertEquals(at == "capability", winnerClosed)
            assertEquals(if (at == "stable" || at == "missing") 0 else 1, round.diagnostics().count { "network_mismatch" in it })
            assertEquals(1, milestones.get())
            assertFalse(underLock.get())
        }
    }

    @Test
    fun cancellationAfterPublicationClearsOnlyTheExpiredControl() {
        for (race in listOf(false, true)) {
            Round().use { round ->
                val client = round.client(race = race)
                round.onLog = { if ("TCP_CONTROL=HEALTHY" in it) round.scope.supersede() }
                assertFalse(client.reconnect())
                assertFalse(client.isConnectionCurrent(client.connectionGeneration))
                assertNull(client.activeHost)
                assertTrue(client.sessionStopping)
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, client.livenessSnapshot().overallState)
            }
        }
    }

    @Test
    fun reentrantReplacementDuringPublicationRetainsOnlyNewSuccess() {
        for (race in listOf(false, true)) {
            Round().use { round ->
                val client = round.client(race = race)
                val first = AtomicBoolean(true)
                val milestones = AtomicInteger()
                client.onMilestone = { step, _ -> if (step == ConnectionMilestone.AIRPLAY_CONNECTED) milestones.incrementAndGet() }
                round.onLog = {
                    if ("TCP_CONTROL=HEALTHY" in it && first.compareAndSet(true, false)) {
                        client.close()
                        client.endpointCandidateRaceEnabledOverride = false
                        assertTrue(client.reconnect())
                    }
                }
                assertFalse(client.reconnect())
                if (race) assertEquals("/info", round.peer.next()!!.path)
                assertEquals(1, milestones.get())
                assertTrue(client.record())
                assertEquals("RECORD", round.peer.next()!!.method)
            }
        }
    }

    private fun cancelDuringPublication(supersede: Boolean) {
        Round().use { round ->
            val client = round.client(race = true)
            val pause = Pause()
            val configured = AtomicBoolean()
            val underClientLock = AtomicBoolean()
            val milestones = CopyOnWriteArrayList<ConnectionMilestone>()
            client.onMilestone = { step, _ -> milestones.add(step) }
            client.endpointCandidateLegacyConnectOverride = { error("cancelled adoption must not retry") }
            round.onLog = { if (it.startsWith("TCP: 控制通道")) configured.set(true) }
            round.onWifi = {
                if (configured.compareAndSet(true, false)) {
                    underClientLock.set(Thread.holdsLock(client))
                    pause.hold()
                }
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val connected = executor.submit<Boolean> { client.reconnect() }
                pause.awaitEntry()
                if (supersede) round.scope.supersede() else round.scope.cancel(DiagnosticCode.USER_STOP)
                assertTrue(round.ops.sockets.all { it.isClosed })
                pause.release()
                assertFalse(connected.get(3, TimeUnit.SECONDS))
                assertFalse(underClientLock.get())
                assertNull(client.activeHost)
                assertFalse(ConnectionMilestone.AIRPLAY_CONNECTED in milestones)
                assertTrue(round.logs.none { "TCP 已连通" in it })
                assertEquals(2, round.ops.calls.get())
            } finally {
                pause.release()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun reentrantCloseDuringFinalWifiQueryCannotPublishOrRetry() {
        Round().use { round ->
            val client = round.client(race = true)
            val configured = AtomicBoolean()
            round.onLog = { if (it.startsWith("TCP: 控制通道")) configured.set(true) }
            round.onWifi = { if (configured.compareAndSet(true, false)) client.close() }
            val milestones = mutableListOf<ConnectionMilestone>()
            client.onMilestone = { step, _ -> milestones.add(step) }
            assertFalse(client.reconnect())
            assertNull(client.activeHost)
            assertTrue(round.ops.sockets.all { it.isClosed })
            assertEquals(2, round.ops.calls.get())
            assertTrue(round.logs.none { "TCP 已连通" in it })
            assertFalse(ConnectionMilestone.AIRPLAY_CONNECTED in milestones)
        }
    }

    @Test
    fun closedOrdinaryControlCannotPublishEvenWithAnOpenLease() {
        Round().use { round ->
            val client = round.client(hosts = listOf("127.0.0.1", "127.0.0.2"))
            val milestones = mutableListOf<ConnectionMilestone>()
            client.onMilestone = { step, _ -> milestones.add(step) }
            round.onLog = { if (it.startsWith("TCP: 控制通道")) round.ops.sockets[0].close() }
            assertFalse(client.reconnect())
            assertNull(client.activeHost)
            assertEquals(1, round.ops.calls.get())
            assertTrue(round.logs.none { "TCP 已连通" in it })
            assertFalse(ConnectionMilestone.AIRPLAY_CONNECTED in milestones)
        }
    }

    @Test
    fun cancellationFromLivenessCallbackSuppressesBothSuccessNotifications() {
        for (race in listOf(false, true)) {
            Round().use { round ->
                val client = round.client(race = race)
                val milestones = mutableListOf<ConnectionMilestone>()
                client.onMilestone = { step, _ -> milestones.add(step) }
                round.onLog = { if (it.startsWith("AIRPLAY-LIVENESS:")) round.scope.supersede() }
                assertFalse(client.reconnect())
                assertTrue(round.ops.sockets.all { it.isClosed })
                assertTrue(round.logs.none { "TCP 已连通" in it })
                assertFalse(ConnectionMilestone.AIRPLAY_CONNECTED in milestones)
                assertEquals(if (race) 2 else 1, round.ops.calls.get())
            }
        }
    }

    @Test
    fun nonRaceablePlanLosingItsGuardDisablesBindingThroughReplacement() {
        Round().use { round ->
            round.onLog = { if ("竞速不可用" in it) round.bound = "wifi-b" }
            val first = round.client(race = true, identity = null)
            assertTrue(first.reconnect())
            first.close()
            round.bound = "wifi-a"
            assertTrue(round.client().reconnect())
            round.assertLegacyOnly()
        }
    }

    @Test
    fun wrongIdentityRemainsExcludedAfterWifiLoss() = checkIdentityFallback("A2:B3:C4:D5:E6:F7", false, emptyList())

    @Test
    fun wrongIdentityWithAnotherHostFallsBackOnlyToTheOtherHost() = checkIdentityFallback("A2:B3:C4:D5:E6:F7", true, listOf("127.0.0.2"))

    @Test
    fun unverifiableIdentityStillAllowsLegacyAfterWifiLoss() = checkIdentityFallback(null, false, listOf("127.0.0.1"))

    @Test
    fun matchedResponseAfterWifiLossCannotPublishAWinner() = checkIdentityFallback("AA:BB:CC:DD:EE:FF", false, listOf("127.0.0.1"))

    @Test
    fun rejectionBeforeOrAfterWinnerSurvivesBindingLoss() = checkSettlement("binding-lost")

    @Test
    fun rejectionBeforeOrAfterWinnerSurvivesMissingEndpoint() = checkSettlement("winner-missing")

    @Test
    fun rejectionBeforeOrAfterWinnerSurvivesFailedAdoption() = checkSettlement("connect-failed")

    @Test
    fun deadlineExcludesAlreadyReportedRejectionsWithoutAdoptingAQueuedWinner() = checkSettlement("deadline")

    private fun checkSettlement(reason: String) {
        for (rejectionFirst in listOf(true, false)) {
            Round().use { round ->
                val address = InetAddress.getByName("127.0.0.1")
                val winner = EndpointCandidate("127.0.0.1", round.peer.port, "AA:BB:CC:DD:EE:FF", EndpointCandidateIdentitySource.WIFI)
                val wrong = winner.copy(host = "127.0.0.2")
                val unknown = winner.copy(host = "127.0.0.3")
                val candidates = if (rejectionFirst) listOf(wrong, winner, unknown) else listOf(winner, wrong, unknown)
                val released = mutableListOf<EndpointCandidate>()
                var now = 0L
                val result =
                    EndpointCandidateRace(clock = { now }, log = {}).run(
                        candidates,
                        budgetMillis = 1_000,
                        isCancelled = { false },
                        isBindingValid = { reason != "binding-lost" },
                    ) { candidate, report ->
                        when (candidate) {
                            winner -> report.report(EndpointCandidateOutcome.Verified(winner, winner.expectedIdentity, address))
                            wrong -> report.report(EndpointCandidateOutcome.Rejected(wrong, "11:22:33:44:55:66", "identity-mismatch"))
                            else -> {
                                report.report(EndpointCandidateOutcome.Failed(unknown, "identity-unverifiable"))
                                if (reason == "deadline") now = 1_000
                            }
                        }
                        object : EndpointCandidateRaceHandle {
                            override fun takeVerifiedEndpoint() =
                                if (reason == "winner-missing") null else EndpointCandidateVerifiedEndpoint(candidate, address)

                            override fun cancelAndRelease() {
                                released.add(candidate)
                                report.report(EndpointCandidateOutcome.Rejected(candidate, "11:22:33:44:55:66", "identity-mismatch"))
                            }
                        }
                    }
                assertEquals(candidates, released)
                if (reason == "deadline" || reason == "binding-lost") {
                    assertEquals(reason, (result as EndpointCandidateRaceResult.NoWinner).reason)
                } else {
                    assertEquals(reason == "winner-missing", (result as EndpointCandidateRaceResult.Won).endpoint == null)
                }
                val client = round.client(race = true, hosts = listOf(wrong.host, winner.host, unknown.host))
                client.endpointCandidateRaceResultOverride = result
                client.endpointCandidateAdoptOutcomeOverride = AirPlayClient.AdoptOutcome.ConnectFailed
                val fallback = mutableListOf<List<String>>()
                client.endpointCandidateLegacyConnectOverride = { fallback.add(it) }
                assertTrue(client.reconnect())
                assertEquals("rejectionFirst=$rejectionFirst", listOf(listOf(winner.host, unknown.host)), fallback)
                assertEquals(setOf(wrong.host), result.confirmedWrongHosts())
                assertEquals(1, result.attempts.count { it.candidate == wrong })
                client.endpointCandidateLegacyConnectOverride = null
                assertTrue(client.reconnect())
                assertEquals(winner.host, client.activeHost)
                assertEquals(1, round.ops.calls.get())
                assertTrue(client.record())
                assertEquals("RECORD", round.peer.next()!!.method)
            }
        }
    }

    @Test
    fun rejectionReportedWhileGuardIsBlockedCountsButReleaseCallbackIsTooLate() {
        val winner = EndpointCandidate("127.0.0.1", 7000, "AA:BB:CC:DD:EE:FF", EndpointCandidateIdentitySource.WIFI)
        val wrong = winner.copy(host = "127.0.0.2")
        val late = winner.copy(host = "127.0.0.3")
        val checking = CountDownLatch(1)
        val reported = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result =
                EndpointCandidateRace(clock = { 0L }, log = {}).run(
                    listOf(winner, wrong, late),
                    budgetMillis = 1_000,
                    isCancelled = { false },
                    isBindingValid = {
                        checking.countDown()
                        check(reported.await(3, TimeUnit.SECONDS))
                        false
                    },
                ) { candidate, report ->
                    if (candidate == winner) {
                        report.report(EndpointCandidateOutcome.Verified(winner, winner.expectedIdentity, InetAddress.getLoopbackAddress()))
                    }
                    if (candidate == wrong) {
                        executor.submit {
                            check(checking.await(3, TimeUnit.SECONDS))
                            report.report(EndpointCandidateOutcome.Rejected(wrong, "11:22:33:44:55:66", "identity-mismatch"))
                            reported.countDown()
                        }
                    }
                    object : EndpointCandidateRaceHandle {
                        override fun takeVerifiedEndpoint() = null

                        override fun cancelAndRelease() {
                            report.report(EndpointCandidateOutcome.Rejected(candidate, "11:22:33:44:55:66", "identity-mismatch"))
                        }
                    }
                }
            assertEquals("binding-lost", (result as EndpointCandidateRaceResult.NoWinner).reason)
            assertEquals(setOf(wrong.host), result.confirmedWrongHosts())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun foreignDuplicateAndNonWifiReportsCannotExcludeUnverifiedHosts() {
        val unknown = EndpointCandidate("127.0.0.1", 7000, "AA:BB:CC:DD:EE:FF", EndpointCandidateIdentitySource.WIFI)
        val transport = unknown.copy(host = "127.0.0.2", identitySource = EndpointCandidateIdentitySource.TRANSPORT)
        val foreign = unknown.copy(host = "127.0.0.3")
        val result =
            EndpointCandidateRace(clock = { 0L }, log = {}).run(
                listOf(unknown, transport),
                budgetMillis = 1_000,
                isCancelled = { false },
                isBindingValid = { true },
            ) { candidate, report ->
                if (candidate == unknown) {
                    report.report(EndpointCandidateOutcome.Failed(candidate, "identity-unverifiable"))
                    report.report(EndpointCandidateOutcome.Rejected(foreign, "11:22:33:44:55:66", "identity-mismatch"))
                }
                report.report(EndpointCandidateOutcome.Rejected(candidate, "11:22:33:44:55:66", "identity-mismatch"))
                object : EndpointCandidateRaceHandle {
                    override fun takeVerifiedEndpoint() = null

                    override fun cancelAndRelease() = Unit
                }
            }
        assertTrue(result.confirmedWrongHosts().isEmpty())
    }

    private fun checkIdentityFallback(
        observed: String?,
        multiple: Boolean,
        expected: List<String>,
    ) {
        Round().use { round ->
            val hosts = if (multiple) listOf("127.0.0.1", "127.0.0.2") else listOf("127.0.0.1")
            val client = round.client(race = true, hosts = hosts)
            val legacy = mutableListOf<List<String>>()
            client.endpointCandidateLegacyConnectOverride = {
                legacy.add(it)
                true
            }
            round.peer.reply = { request ->
                round.wifi = false
                request.respond(200, BinaryPlist.encode(if (observed == null) emptyMap() else mapOf("deviceID" to observed)))
            }
            assertEquals(expected.isNotEmpty(), client.reconnect())
            assertEquals("/info", round.peer.next()!!.path)
            assertEquals(if (expected.isEmpty()) emptyList() else listOf(expected), legacy)
            assertNull(client.activeHost)
            assertTrue(round.ops.sockets.all { it.isClosed })
            assertEquals(1, round.diagnostics().count { it.endsWith("reason=network_mismatch") })
        }
    }

    @Test(timeout = 15_000L)
    fun twoLateFactoriesAfterDeadlineAndMismatchCannotLogActiveOrConnect() {
        Round().use { round ->
            val started = CountDownLatch(2)
            val release = CountDownLatch(1)
            val workers = CopyOnWriteArrayList<Thread>()
            val client = round.client(race = true, hosts = listOf("127.0.0.1", "127.0.0.2"))
            round.ops.beforeReturn = {
                workers.add(Thread.currentThread())
                started.countDown()
                release.await(8, TimeUnit.SECONDS)
            }
            client.endpointCandidateRaceClockOverride = {
                if (started.count == 0L) {
                    round.bound = "wifi-b"
                    3_001L
                } else {
                    0L
                }
            }
            client.endpointCandidateLegacyConnectOverride = { true }
            try {
                assertTrue(client.reconnect())
                assertTrue(round.logs.any { "deadline" in it })
                assertEquals(2, workers.size)
            } finally {
                release.countDown()
                workers.forEach { it.join(2_000) }
            }
            assertTrue(workers.none { it.isAlive })
            assertTrue(round.ops.sockets.all { it.isClosed })
            assertEquals(listOf("bind", "bind"), round.ops.order)
            round.ops.beforeReturn = {}
            assertTrue(round.client().reconnect())
            round.assertLegacyOnly(previousCalls = 2)
        }
    }

    @Test
    fun oldInfoCannotReplaceNewCapabilitiesDuringDecode() = staleInfo("/info 应答 [侧信道", cancel = false)

    @Test
    fun oldInfoCannotPublishAfterSummary() = staleInfo("/info 摘要", cancel = false)

    @Test
    fun cancelledInfoCannotPublishAfterSummary() = staleInfo("/info 摘要", cancel = true)

    private fun staleInfo(
        stopAt: String,
        cancel: Boolean,
    ) {
        Round().use { round ->
            val client = round.client()
            assertTrue(client.reconnect())
            round.peer.reply = {
                it.respond(200, BinaryPlist.encode(mapOf("audioFormats" to emptyList<Any>(), "model" to "A")))
            }
            val pause = Pause()
            round.onLog = { if (stopAt in it) pause.hold() }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<Map<*, *>?> { client.probeInfoOnSideConnection() }
                pause.awaitEntry()
                if (cancel) {
                    round.scope.cancel(DiagnosticCode.USER_STOP)
                } else {
                    client.close()
                    assertTrue(client.reconnect())
                }
                val fresh = client.publishNegotiatedInfo(mapOf("model" to "B"))
                val digest = client.capabilityDigest
                pause.release()
                val old = result.get(3, TimeUnit.SECONDS)
                assertTrue(client.audioCandidates().isNotEmpty())
                assertSame(fresh, client.frozenCompatibilitySnapshot())
                assertEquals(digest, client.capabilityDigest)
                assertNull(old)
            } finally {
                pause.release()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun delayedHidCannotWriteOldUuidToNewEventChannel() = staleHid(cancel = false)

    @Test
    fun delayedHidCannotWriteToPreservedEventChannelAfterCancellation() = staleHid(cancel = true)

    private fun staleHid(cancel: Boolean) {
        Round().use { round ->
            val client = round.client()
            assertTrue(client.reconnect())
            assertTrue(client.record())
            assertEquals("RECORD", round.peer.next()!!.method)
            client.connectEventChannel(null, round.setup())
            round.peer.reply = {
                it.respond(200, BinaryPlist.encode(mapOf("hidDevices" to listOf(mapOf("uuid" to "old-uuid")))))
            }
            val pause = Pause()
            round.onLog = { if ("补发 hidSetInputMode" in it) pause.hold() }
            try {
                val schedule = AirPlayClient::class.java.getDeclaredMethod("scheduleSideProbe", Long::class.javaPrimitiveType)
                schedule.isAccessible = true
                schedule.invoke(client, 0L)
                pause.awaitEntry()
                assertEquals("/info", round.peer.next()!!.path)
                if (cancel) {
                    client.preserveChannelsForTeardown()
                    round.scope.cancel(DiagnosticCode.USER_STOP)
                } else {
                    client.close()
                    assertTrue(client.reconnect())
                    client.connectEventChannel(null, round.setup())
                }
                pause.release()
                pause.join()
                assertTrue(client.postEventCommand(mapOf("type" to "sentinel"), allowDuringStop = cancel))
                val body = BinaryPlist.parse(round.peer.next()!!.body) as Map<*, *>
                assertEquals("sentinel", body["type"])
                assertFalse(round.logs.any { "old-uuid" in it && "ok=true" in it })
            } finally {
                pause.release()
            }
        }
    }

    @Test
    fun eventFactoryReturningAfterReconnectCannotConnectOrModifyNewControl() = lateEvent(beforeConnect = true)

    @Test
    fun eventConnectCompletingAfterReconnectCannotRegisterOrModifyNewControl() = lateEvent(beforeConnect = false)

    private fun lateEvent(beforeConnect: Boolean) {
        Round().use { round ->
            val client = round.client(paced = true)
            assertTrue(client.stagedReceiverCompatibility().paceScreenBursts)
            assertTrue(client.reconnect())
            val pause = Pause()
            if (beforeConnect) round.ops.beforeReturn = { pause.hold() } else round.ops.afterConnect = { if (it == 2) pause.hold() }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val opening = executor.submit { client.connectEventChannel(null, round.setup()) }
                pause.awaitEntry()
                round.ops.beforeReturn = {}
                client.close()
                assertTrue(client.reconnect())
                val replacement = round.ops.sockets.last()
                replacement.tcpNoDelay = false
                pause.release()
                opening.get(3, TimeUnit.SECONDS)
                assertTrue(round.ops.sockets[1].isClosed)
                assertEquals(if (beforeConnect) 2 else 3, round.ops.order.count { it == "connect" })
                assertFalse(replacement.tcpNoDelay)
                assertFalse(round.logs.any { "已连接事件通道" in it })
                assertFalse(client.postEventCommand(mapOf("type" to "stale")))
                assertTrue(client.record())
            } finally {
                pause.release()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun failedMediaTimeoutClosesBothSocketsBeforeReleasingWifi() = stopStalledOwner(interrupt = false, blockWrites = false)

    @Test
    fun interruptedTailClosesBothSocketsAndRestoresInterrupt() = stopStalledOwner(interrupt = true, blockWrites = false)

    @Test
    fun timeoutBreaksBlockedControlAndEventWritesWithoutTakingTheirLocks() = stopStalledOwner(interrupt = false, blockWrites = true)

    @Test
    fun interruptBreaksBlockedControlAndEventWritesWithoutTakingTheirLocks() = stopStalledOwner(interrupt = true, blockWrites = true)

    @Test
    fun interruptionWhilePeerHoldsTeardownReplyNeverSendsASecondTeardown() =
        stopStalledOwner(interrupt = true, blockWrites = false, inFlight = true)

    private fun stopStalledOwner(
        interrupt: Boolean,
        blockWrites: Boolean,
        inFlight: Boolean = false,
    ) {
        Round().use { round ->
            val client = round.client()
            round.peer.reply = { request ->
                when (request.method) {
                    "SETUP" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to round.peer.port.toLong())))
                    "GET" -> request.respond(200, BinaryPlist.encode(mapOf("model" to "test")))
                    "RECORD" -> request.respond(500)
                    "TEARDOWN" -> if (!inFlight) request.respond(200)
                    else -> request.respond(200)
                }
            }
            assertTrue(client.reconnect())
            val setup = requireNotNull(client.runSetup())
            client.connectEventChannel(null, setup)
            assertFalse(client.record())
            assertEquals(listOf("SETUP", "GET", "RECORD"), List(3) { round.peer.next()!!.method })
            val temporary = round.lease!!.tcp()
            val previous = SessionController.currentClientForTest()
            val executor = Executors.newFixedThreadPool(3)
            val writeStarted = CountDownLatch(2)
            val unblock = List(2) { CountDownLatch(1) }
            val signals = CopyOnWriteArrayList<String>()
            val ownerDone = CountDownLatch(1)
            val outerDone = CountDownLatch(1)
            try {
                synchronized(SessionController) {
                    SessionController.setCurrentClientForTest(client)
                    SessionController.retireSession(closeClient = false, preserveScreenSocket = true)
                    assertNull(SessionController.currentClientForTest())
                }
                val snapshot =
                    DisconnectSnapshot(
                        reason = DiagnosticCode.USER_STOP,
                        client = null,
                        stopCapturedVideo = { signals.add("video") },
                        releaseCapturedWifi = { signals.add("wifi:${round.ops.sockets.all { it.isClosed }}") },
                        completed = outerDone,
                        pendingTeardown = PendingTeardown(ownerDone, client),
                    )
                round.scope.cancel(DiagnosticCode.USER_STOP)
                round.scope.supersede()
                assertTrue(temporary.isClosed)
                assertTrue(
                    round.ops.sockets
                        .take(2)
                        .none { it.isClosed },
                )
                if (blockWrites) {
                    round.ops.beforeWrite = { number ->
                        writeStarted.countDown()
                        check(unblock[number - 1].await(9, TimeUnit.SECONDS))
                    }
                    round.ops.afterClose = { number -> unblock.getOrNull(number - 1)?.countDown() }
                }
                val writes =
                    if (blockWrites) {
                        listOf(
                            executor.submit<Boolean> { client.teardownSession() },
                            executor.submit<Boolean> { client.postEventCommand(mapOf("type" to "old"), allowDuringStop = true) },
                        ).also { assertTrue(writeStarted.await(3, TimeUnit.SECONDS)) }
                    } else if (inFlight) {
                        listOf(executor.submit<Boolean> { client.teardownSession() }).also {
                            assertEquals("TEARDOWN", round.peer.next()?.method)
                        }
                    } else {
                        emptyList()
                    }
                val waiting = CountDownLatch(1)
                val tailThread = AtomicReference<Thread>()
                val tail =
                    executor.submit<Boolean> {
                        tailThread.set(Thread.currentThread())
                        val tail = DisconnectTail(NamedTasks { _, task -> task() })
                        waiting.countDown()
                        tail.enqueue(snapshot, TailLive(signals))
                        Thread.currentThread().isInterrupted
                    }
                assertTrue(waiting.await(3, TimeUnit.SECONDS))
                if (interrupt) tailThread.get().interrupt()
                assertEquals(interrupt, tail.get(if (interrupt) 2L else 6L, TimeUnit.SECONDS))
                assertEquals(listOf("video", "wifi:true", "complete:true"), signals)
                assertEquals(0L, outerDone.count)
                assertEquals(1L, ownerDone.count)
                writes.forEach { assertFalse(it.get(2, TimeUnit.SECONDS)) }
                assertFalse(client.teardownSession())
                assertFalse(client.postEventCommand(mapOf("type" to "late"), allowDuringStop = true))
                assertNull(round.peer.next(50))
                Round().use { next ->
                    val replacement = next.client()
                    assertTrue(replacement.reconnect())
                    SessionController.setCurrentClientForTest(replacement)
                    client.close()
                    ownerDone.countDown()
                    assertTrue(replacement.record())
                    assertEquals("RECORD", next.peer.next()!!.method)
                    assertSame(replacement, SessionController.currentClientForTest())
                }
            } finally {
                unblock.forEach { it.countDown() }
                ownerDone.countDown()
                executor.shutdownNow()
                SessionController.setCurrentClientForTest(previous)
            }
        }
    }

    private class TailLive(
        private val signals: MutableList<String>,
    ) : DisconnectLive {
        override fun log(message: String) = Unit

        override fun detachBt(reason: String) = Unit

        override fun stopBtServer() = Unit

        override fun stopBtClient() = Unit

        override fun finishBtDiagnostics() = Unit

        override fun withWifiLock(body: () -> Unit) = body()

        override fun stopCtrlAdvertiser() = Unit

        override fun stopEndpointBrowser() = Unit

        override fun cleanupShellFallback() = Unit

        override fun completeOuter(completed: CountDownLatch) {
            signals.add("complete:${signals.last() == "wifi:true"}")
            completed.countDown()
        }
    }

    @Test
    fun rejectedRecordRetirementKeepsChannelsWhenDisconnectPrecedesTeardown() = concurrentFailure(beforeSend = true)

    @Test
    fun rejectedRecordRetirementKeepsChannelsWhileWaitingForTeardownReply() = concurrentFailure(beforeSend = false)

    private fun concurrentFailure(beforeSend: Boolean) {
        Round().use { round ->
            val client = round.client()
            assertTrue(client.reconnect())
            round.peer.reply = { request ->
                when {
                    request.method == "SETUP" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to round.peer.port.toLong())))
                    request.path == "/info" -> request.respond(200, BinaryPlist.encode(mapOf("model" to "test")))
                    request.method == "RECORD" -> request.respond(500)
                    request.method != "TEARDOWN" -> request.respond(200)
                }
            }
            val setup = requireNotNull(client.runSetup())
            client.connectEventChannel(null, setup)
            assertFalse(client.record())
            assertEquals(listOf("SETUP", "GET", "RECORD"), List(3) { round.peer.next()!!.method })
            val pending = round.lease!!.tcp()
            val pause = Pause()
            val executor = Executors.newSingleThreadExecutor()
            val confirmations = AtomicInteger()
            val retired = CountDownLatch(1)
            val previous = SessionController.currentClientForTest()
            try {
                SessionController.setCurrentClientForTest(client)
                val result =
                    executor.submit<Boolean> {
                        try {
                            synchronized(SessionController) {
                                assertSame(client, SessionController.currentClientForTest())
                                SessionController.retireSession(closeClient = false, preserveScreenSocket = true)
                            }
                        } finally {
                            retired.countDown()
                        }
                        if (beforeSend) pause.hold()
                        try {
                            !client.controlChannelClosed && client.teardownSession { confirmations.incrementAndGet() }
                        } finally {
                            client.close()
                        }
                    }
                assertTrue(retired.await(5, TimeUnit.SECONDS))
                if (result.isDone) result.get()
                assertNull(SessionController.currentClientForTest())
                assertTrue(client.cancelled)
                val inFlight = if (beforeSend) null else round.peer.next()
                if (beforeSend) pause.awaitEntry() else assertEquals("TEARDOWN", inFlight!!.method)
                round.scope.cancel(DiagnosticCode.USER_STOP)
                round.scope.supersede()
                assertTrue(pending.isClosed)
                assertFalse(round.ops.sockets[0].isClosed)
                assertFalse(round.ops.sockets[1].isClosed)
                assertTrue(client.postEventCommand(mapOf("type" to "test"), allowDuringStop = true))
                assertEquals("/command", round.peer.next()!!.path)
                pause.release()
                val teardown = inFlight ?: round.peer.next()!!
                assertEquals("TEARDOWN", teardown.method)
                teardown.respond(200)
                assertTrue(result.get(3, TimeUnit.SECONDS))
                assertEquals(1, confirmations.get())
                assertNull(round.peer.next(50))
                assertTrue(round.ops.sockets.all { it.isClosed })
                Round().use { next ->
                    val replacement = next.client()
                    assertTrue(replacement.reconnect())
                    round.scope.supersede()
                    assertTrue(replacement.record())
                }
            } finally {
                pause.release()
                executor.shutdownNow()
                SessionController.setCurrentClientForTest(previous)
            }
        }
    }

    private class Pause {
        private val arrived = CountDownLatch(1)
        private val resume = CountDownLatch(1)
        private val thread = AtomicReference<Thread>()

        fun hold() {
            thread.set(Thread.currentThread())
            arrived.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
        }

        fun awaitEntry() = assertTrue(arrived.await(5, TimeUnit.SECONDS))

        fun release() = resume.countDown()

        fun join() {
            thread.get().join(3_000)
            assertFalse(thread.get().isAlive)
        }
    }

    private class Round(
        enabled: Boolean = true,
    ) : EndpointCandidateBindingSource,
        AutoCloseable {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val ops = RecordingOps()
        val logs = CopyOnWriteArrayList<String>()
        val scope = RealAttemptScope("test", null)
        val lease =
            if (enabled) {
                scope.own(SocketLease(VerifiedSocketProvider("wifi-a", NetworkSocketProvider(ops)), logs::add))
            } else {
                null
            }
        private val clients = mutableListOf<AirPlayClient>()

        @Volatile
        var bound = "wifi-a"

        @Volatile
        var wifi = true

        var onLog: (String) -> Unit = {}
        var onWifi: () -> Unit = {}

        init {
            peer.reply = { request ->
                if (request.path == "/info") {
                    request.respond(200, BinaryPlist.encode(mapOf("deviceID" to "AA:BB:CC:DD:EE:FF")))
                } else {
                    request.respond(200)
                }
            }
        }

        override fun boundNetwork(): Any = bound

        override fun isWifi(network: Any): Boolean {
            onWifi()
            return wifi && network == bound
        }

        override fun interfaceName(network: Any): String = "wlan0"

        fun diagnostics() = logs.filter { it.startsWith("NETWORK: socket lease") }

        fun assertLegacyOnly(previousCalls: Int = 0) {
            lease!!.udp().use { assertFalse(it.isClosed) }
            assertEquals(previousCalls, ops.calls.get())
            assertEquals(0, ops.udpBinds.get())
            assertEquals(listOf("NETWORK: socket lease skipped reason=network_mismatch"), diagnostics())
        }

        fun client(
            race: Boolean = false,
            identity: String? = "AA:BB:CC:DD:EE:FF",
            hosts: List<String> = listOf("127.0.0.1"),
            paced: Boolean = false,
        ): AirPlayClient {
            val target =
                CarPlayEndpoint(
                    ssid = "test",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = peer.port,
                    deviceIdentifier = identity,
                    publicKey = null,
                    sourceVersion = if (paced) "320.17.3" else null,
                    ipAddresses = hosts,
                    receiverSignals =
                        if (paced) {
                            ReceiverProfile.Signals(manufacturer = "General Motors", model = "myCadillac", srcvers = "320.17.3")
                        } else {
                            ReceiverProfile.Signals()
                        },
                    peerAddress = "11:22:33:44:55:66",
                    deviceIdentifierSource = CarPlayDeviceIdentifierSource.MDNS,
                )
            val log: (String) -> Unit = { line ->
                logs.add(line)
                onLog(line)
            }
            return AirPlayClient(target, log, socketLease = lease).also {
                clients += it
                it.endpointCandidateRaceEnabledOverride = race
                it.endpointCandidateBindingGuardFactoryOverride = { EndpointCandidateBindingGuard.open(this) }
                it.endpointCandidateRaceClockOverride = System::currentTimeMillis
                it.endpointCandidateRaceBudgetMillisOverride = 3_000L
            }
        }

        fun setup() = AirPlayClient.SetupInfo(peer.port, 0, null, emptyList(), 800, 480, displayUuid = null, maxFps = 30)

        fun sendEventsAndSideInfo(client: AirPlayClient) {
            client.connectEventChannel(null, setup())
            assertTrue(client.postEventCommand(mapOf("type" to "test")))
            val event = peer.next()!!
            assertEquals("/command", event.path)
            assertEquals("AA:BB:CC:DD:EE:FF", client.probeInfoOnSideConnection(1_000)?.get("deviceID"))
            val info = peer.next()!!
            assertEquals("/info", info.path)
            assertEquals("1", info.cseq)
            assertNotSame(event.connection, info.connection)
        }

        override fun close() {
            clients.forEach { it.close() }
            scope.supersede()
            peer.close()
        }
    }

    private class RecordingOps : NetworkSocketOps {
        val calls = AtomicInteger()
        val udpBinds = AtomicInteger()
        val order = CopyOnWriteArrayList<String>()
        val sockets = CopyOnWriteArrayList<Socket>()
        val closed = CountDownLatch(1)
        var afterConnect: (Int) -> Unit = {}
        var beforeReturn: () -> Unit = {}
        var beforeWrite: ((Int) -> Unit)? = null
        var afterClose: (Int) -> Unit = {}
        var failure: Exception? = null

        override fun createTcp(): Socket {
            val number = calls.incrementAndGet()
            failure?.let { throw it }
            val socket =
                object : Socket() {
                    override fun connect(
                        endpoint: SocketAddress,
                        timeout: Int,
                    ) {
                        check(isBound)
                        order += "connect"
                        super.connect(endpoint, timeout)
                        afterConnect(number)
                    }

                    override fun getOutputStream(): OutputStream {
                        val stream = super.getOutputStream()
                        val before = beforeWrite ?: return stream
                        return object : FilterOutputStream(stream) {
                            override fun write(data: ByteArray) {
                                before(number)
                                stream.write(data)
                            }
                        }
                    }

                    override fun close() {
                        super.close()
                        afterClose(number)
                        closed.countDown()
                    }
                }
            sockets += socket
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            order += "bind"
            beforeReturn()
            return socket
        }

        override fun bind(socket: Socket) = error("already bound by the factory")

        override fun bind(socket: DatagramSocket) {
            udpBinds.incrementAndGet()
        }
    }
}
