package com.mcarplay.app.airplay

import android.content.ContextWrapper
import com.mcarplay.app.SessionHandoffOwnership
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.net.EndpointCandidate
import com.mcarplay.app.net.EndpointCandidateBindingGuard
import com.mcarplay.app.net.EndpointCandidateBindingSource
import com.mcarplay.app.net.EndpointCandidateIdentitySource
import com.mcarplay.app.net.EndpointCandidateOutcome
import com.mcarplay.app.net.EndpointCandidateRace
import com.mcarplay.app.net.EndpointCandidateRaceHandle
import com.mcarplay.app.net.EndpointCandidateRaceResult
import com.mcarplay.app.session.Attempt
import com.mcarplay.app.session.AttemptClientPort
import com.mcarplay.app.session.AttemptInput
import com.mcarplay.app.session.AttemptLifecyclePort
import com.mcarplay.app.session.AttemptOutput
import com.mcarplay.app.session.AttemptRegistry
import com.mcarplay.app.session.AttemptRunFacts
import com.mcarplay.app.session.AttemptRunner
import com.mcarplay.app.session.ConnectionSession
import com.mcarplay.app.session.PairedAttempt
import com.mcarplay.app.session.RealAttemptScope
import com.mcarplay.app.session.SessionUiPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class DefaultOffSafetyTest {
    internal data class Observation(
        val calls: List<String>,
        val destinations: List<String>,
        val logs: List<String>,
        val code: DiagnosticCode?,
    )

    @Test
    fun plainCancellationStopsBeforeUpgradeWithoutLease() {
        val observed = plainCancellation()
        assertEquals(listOf("runSetup", "cancel", "close"), observed.calls)
        assertEquals(listOf("SETUP /setup"), observed.destinations)
        assertEquals(DiagnosticCode.USER_STOP, observed.code)
        assertFalse(observed.logs.any { "尝试加密升级" in it || "socket lease" in it })
    }

    @Test
    fun queuedRejectionIsExcludedWithoutLease() {
        val observed = queuedRejection()
        assertEquals(listOf("verified", "rejected", "binding-lost", "connectLegacy"), observed.calls)
        assertEquals(listOf("127.0.0.1", "127.0.0.3"), observed.destinations)
        assertNull(observed.code)
        assertEquals(1, observed.logs.count { "identity-mismatch" in it })
        assertFalse(observed.logs.any { "socket lease" in it })
    }

    internal fun plainCancellation(): Observation {
        val logs = CopyOnWriteArrayList<String>()
        val calls = mutableListOf<String>()
        val scope = RealAttemptScope("plain", null)
        val session = ConnectionSession(AttemptRegistry(), SessionHandoffOwnership(AtomicBoolean(false)), port(), port())
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val target = CarPlayEndpoint("test", "", 0, 0, peer.port, null, null, null, listOf("127.0.0.1"))
            val attempt = session.activateAttempt(AttemptInput(ContextWrapper(null), target, "test", null, null, false, null), scope)
            val client = AirPlayClient(target, logs::add)
            client.endpointCandidateRaceEnabledOverride = false
            assertNull(client.socketLease)
            assertNull(attempt.input.socketLease)
            peer.reply = { it.respond(200, BinaryPlist.encode(listOf("invalid"))) }
            val clients =
                port<AttemptClientPort> { name, args ->
                    calls.add(name)
                    when (name) {
                        "runSetup" -> client.runSetup()
                        "close" -> client.close()
                        "retryWithPairing" -> client.retryWithPairing(args[1] as Long)
                        else -> error(name)
                    }
                }
            val output =
                port<AttemptOutput> { name, args ->
                    when (name) {
                        "getUi" -> port<SessionUiPort<Any>> { _, _ -> Unit }
                        "stage" -> Unit
                        "text" -> ""
                        "log" -> {
                            val line = args.first() as String
                            logs += line
                            if ("2s 后重连重试" in line) {
                                calls += "cancel"
                                scope.cancel(DiagnosticCode.USER_STOP)
                                client.cancelled = true
                            }
                        }
                        else -> error(name)
                    }
                }
            val runner = AttemptRunner(session, port(), port(), clients, port(), port(), output, { 0L }, 1L, 0L, 30_000L)
            try {
                assertTrue(client.reconnect())
                val setup =
                    AttemptRunner::class.java.getDeclaredMethod(
                        "setup",
                        Attempt::class.java,
                        PairedAttempt::class.java,
                        AttemptRunFacts::class.java,
                    )
                setup.isAccessible = true
                assertNull(setup.invoke(runner, attempt, PairedAttempt(client, null, true, true), AttemptRunFacts()))
                val destinations = generateSequence { peer.next(100) }.map { "${it.method} ${it.path}" }.toList()
                assertEquals(1, destinations.size)
                assertEquals(DiagnosticCode.USER_STOP, scope.cancelReason)
                return Observation(calls, destinations, logs.toList(), scope.cancelReason)
            } finally {
                client.close()
                scope.supersede()
            }
        }
    }

    internal fun queuedRejection(): Observation {
        val calls = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val winner = EndpointCandidate("127.0.0.1", 7000, "AA:BB:CC:DD:EE:FF", EndpointCandidateIdentitySource.WIFI)
        val wrong = winner.copy(host = "127.0.0.2")
        val hosts = listOf(wrong.host, winner.host, "127.0.0.3")
        val result =
            EndpointCandidateRace({ 0L }, log = logs::add).run(
                listOf(winner, wrong),
                budgetMillis = 1_000,
                isCancelled = { false },
                isBindingValid = { false },
            ) { candidate, report ->
                if (candidate == winner) {
                    calls.add("verified")
                    report.report(EndpointCandidateOutcome.Verified(winner, winner.expectedIdentity, InetAddress.getByName(winner.host)))
                } else {
                    calls.add("rejected")
                    report.report(EndpointCandidateOutcome.Rejected(wrong, "11:22:33:44:55:66", "identity-mismatch"))
                }
                object : EndpointCandidateRaceHandle {
                    override fun takeVerifiedEndpoint() = null

                    override fun cancelAndRelease() = Unit
                }
            }
        calls.add((result as EndpointCandidateRaceResult.NoWinner).reason)
        val target = CarPlayEndpoint("test", "", 0, 0, winner.port, null, null, null, hosts)
        val client = AirPlayClient(target, logs::add)
        val fallback = mutableListOf<String>()
        client.endpointCandidateRaceEnabledOverride = true
        client.endpointCandidateBindingGuardFactoryOverride = {
            EndpointCandidateBindingGuard.open(
                object : EndpointCandidateBindingSource {
                    override fun boundNetwork(): Any = "wifi"

                    override fun isWifi(network: Any): Boolean = true

                    override fun interfaceName(network: Any): String = "wlan0"
                },
            )
        }
        client.endpointCandidateRaceResultOverride = result
        client.endpointCandidateLegacyConnectOverride = {
            calls.add("connectLegacy")
            fallback.addAll(it)
        }
        try {
            assertNull(client.socketLease)
            assertTrue(client.reconnect())
            return Observation(calls, fallback, logs.toList(), null)
        } finally {
            client.close()
        }
    }

    internal fun pairedSetup(
        client: AirPlayClient,
        keys: PairVerifyClient.ControlKeys,
        log: (String) -> Unit,
        calls: MutableList<String>,
        replace: () -> Unit,
    ): Boolean {
        val scope = RealAttemptScope("paired", null)
        val session = ConnectionSession(AttemptRegistry(), SessionHandoffOwnership(AtomicBoolean(false)), port(), port())
        val input = AttemptInput(ContextWrapper(null), client.currentEndpoint, "test", null, null, false, null)
        val attempt = session.activateAttempt(input, scope)
        val clients =
            port<AttemptClientPort> { name, _ ->
                calls += name
                check(name == "runSetup")
                client.runSetup()
            }
        val output =
            port<AttemptOutput> { name, args ->
                when (name) {
                    "getUi" -> port<SessionUiPort<Any>> { _, _ -> Unit }
                    "stage" -> Unit
                    "text" -> ""
                    "log" -> {
                        val line = args.first() as String
                        log(line)
                        if ("✓ 配对完成" in line) {
                            calls += "replace"
                            replace()
                        }
                    }
                    else -> error(name)
                }
            }
        val lifecycle = port<AttemptLifecyclePort> { name, _ -> calls.add(name) }
        val runner = AttemptRunner(session, port(), port(), clients, lifecycle, port(), output, { 0L }, 1L, 0L, 30_000L)
        return try {
            val setup =
                AttemptRunner::class.java.getDeclaredMethod(
                    "setup",
                    Attempt::class.java,
                    PairedAttempt::class.java,
                    AttemptRunFacts::class.java,
                )
            setup.isAccessible = true
            setup.invoke(runner, attempt, PairedAttempt(client, keys, false, false), AttemptRunFacts()) != null
        } finally {
            scope.supersede()
        }
    }

    private inline fun <reified Port> port(noinline call: (String, Array<out Any?>) -> Any? = { name, _ -> error(name) }): Port =
        Proxy.newProxyInstance(Port::class.java.classLoader, arrayOf(Port::class.java)) { _, method, args ->
            call(method.name, args ?: emptyArray())
        } as Port
}
