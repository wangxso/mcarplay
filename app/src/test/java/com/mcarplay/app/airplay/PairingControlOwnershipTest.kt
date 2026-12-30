package com.mcarplay.app.airplay

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.net.SocketLease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

class PairingControlOwnershipTest {
    @Test
    fun endpointChangeDuringSuccessLogInvalidatesKeys() = verifyInvalidation("log", reconnect = false)

    @Test
    fun successLogCannotPassKeysToReconnectedControl() = verifyInvalidation("log")

    @Test
    fun leasedControlCannotInheritKeysFromSuccessLog() = verifyInvalidation("log", leased = true)

    @Test
    fun leasedControlCannotPublishAfterEndpointChange() = verifyInvalidation("log", leased = true, reconnect = false)

    @Test
    fun saveCannotInstallOldCipherOnReconnectedControl() = verifyInvalidation("save")

    @Test
    fun milestoneCannotDeliverKeysAfterReconnection() = verifyInvalidation("milestone")

    @Test
    fun recoverySuccessStillBelongsToItsRetryConnection() = verifyInvalidation("recovery")

    @Test
    fun reconnectBetweenPairingAndSetupRejectsOldResult() = verifyInvalidation("between")

    @Test
    fun reconnectDuringSetupCannotRedirectSetup() = verifyInvalidation("setup")

    @Test
    fun reconnectInSetupMilestoneCannotRedirectInfo() = verifyInvalidation("accepted")

    @Test
    fun runnerCannotDeliverResultsAfterItsSuccessCallback() = verifyInvalidation("runner")

    @Test
    fun reusedTrustStillSetsUpTheSameConnection() {
        val observed = exercise("saved")
        assertTrue(observed.paired && observed.encrypted && observed.setup)
        assertEquals(1, observed.verified)
        assertEquals(1, observed.saves)
        assertEquals(listOf("SETUP /setup", "GET /info"), observed.requests.takeLast(2))
        assertTrue(observed.replacement.isEmpty())
    }

    @Test
    fun stablePairingSetsUpTheSameEncryptedConnection() {
        val observed = exercise("stable")
        assertTrue(observed.paired && observed.encrypted && observed.setup)
        assertEquals(1, observed.verified)
        assertEquals(listOf("SETUP /setup", "GET /info"), observed.requests.takeLast(2))
        assertTrue(observed.replacement.isEmpty())
    }

    private fun verifyInvalidation(
        at: String,
        leased: Boolean = false,
        reconnect: Boolean = true,
    ) {
        val observed = exercise(at, leased, reconnect)
        val beforeSetup = at in listOf("between", "setup", "accepted", "runner")
        val expected = if (beforeSetup || at == "milestone") 1 else 0
        val state = observed.copy(logs = emptyList()).toString()
        println("$at $state")
        assertTrue(state, observed.changed)
        assertEquals(state, reconnect, observed.connected)
        assertEquals(state, beforeSetup, observed.paired)
        assertEquals(state, expected, observed.verified)
        assertFalse(state, observed.encrypted || observed.setup)
        assertTrue(state, observed.replacement.isEmpty())
        if (at == "runner") assertEquals(listOf("replace"), observed.runnerCalls)
        if (at == "accepted") assertEquals("SETUP /setup", observed.requests.last())
    }

    internal data class Observation(
        val changed: Boolean,
        val connected: Boolean,
        val paired: Boolean,
        val verified: Int,
        val encrypted: Boolean,
        val setup: Boolean,
        val requests: List<String>,
        val replacement: List<String>,
        val saves: Int,
        val runnerCalls: List<String>,
        val logs: List<String>,
    )

    internal fun exercise(
        at: String,
        leased: Boolean = false,
        reconnect: Boolean = true,
    ): Observation {
        AirPlayRecordLifecycleTest.Peer().use { old ->
            AirPlayRecordLifecycleTest.Peer().use { next ->
                val target = CarPlayEndpoint("test", "", 0, 0, old.port, "local", null, null, listOf("127.0.0.1"))
                val receiver = AirPlayPairingTest.MockReceiver()
                val logs = CopyOnWriteArrayList<String>()
                val runnerCalls = mutableListOf<String>()
                val lease = if (leased) SocketLease(null, {}) else null
                val stored = at in listOf("save", "recovery", "saved")
                val preferences = MemoryContext()
                var armed = true
                var changed = false
                var verified = 0
                lateinit var client: AirPlayClient

                fun replace() {
                    if (!armed || changed) return
                    check(!Thread.holdsLock(client))
                    check(client.pairingInProgress == (at !in listOf("between", "setup", "accepted", "runner")))
                    changed = client.updateEndpoint(target.copy(airPlayPort = next.port), "test")
                    if (reconnect) check(client.reconnect())
                }

                val log: (String) -> Unit = { line ->
                    logs += line
                    if (at in listOf("log", "recovery") && "控制通道加密已启用" in line) replace()
                    if (at == "setup" && "初始 SETUP body=" in line) replace()
                }
                client = AirPlayClient(target, log, context = if (stored) preferences else null, socketLease = lease)
                client.endpointCandidateRaceEnabledOverride = false
                client.onMilestone = { step, _ ->
                    if (at == "accepted" && step == ConnectionMilestone.SESSION_SETUP) replace()
                    if (armed && step == ConnectionMilestone.PAIR_VERIFY) {
                        verified++
                        if (at == "milestone") replace()
                    }
                }
                if (at == "save") preferences.onSave = ::replace
                old.reply = { request ->
                    if (request.path.startsWith("/pair-")) {
                        request.respond(200, receiver.handle(request.path, request.body))
                        if (request.path == "/pair-verify" && Tlv8.decode(request.body)[Tlv8.TYPE_STATE]?.first()?.toInt() == 3) {
                            request.connection.cipher =
                                ControlCipher(requireNotNull(receiver.lastReadKey), requireNotNull(receiver.lastWriteKey))
                        }
                    } else {
                        request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))
                    }
                }
                next.reply = {
                    if (it.path == "/info") it.respond(200, BinaryPlist.encode(mapOf("model" to "test"))) else it.respond(500)
                }
                try {
                    if (at == "recovery" || at == "saved") {
                        armed = false
                        requireNotNull(client.runPairing(3_500, false))
                        if (at == "recovery") receiver.pairingId = "local-replacement"
                        armed = true
                    }
                    val keys = client.runPairing(3_500, false)
                    if (at == "between") replace()
                    val cipher = AirPlayClient::class.java.getDeclaredField("cipher").apply { isAccessible = true }
                    val setup =
                        when {
                            keys == null -> false
                            at == "save" && cipher.get(client) != null -> false
                            at == "runner" -> DefaultOffSafetyTest().pairedSetup(client, keys, log, runnerCalls, ::replace)
                            else -> client.runSetup() != null
                        }
                    val requests = generateSequence { old.next(50) }.toList()
                    val replacement = generateSequence { next.next(80) }.map { "${it.method} ${it.path}" }.toList()
                    val setupPaths = listOf("/pair-setup", "/pair-setup", "/pair-setup", "/pair-verify", "/pair-verify")
                    val expected =
                        when (at) {
                            "recovery" -> setupPaths + "/pair-verify" + setupPaths
                            "saved" -> setupPaths + listOf("/pair-verify", "/pair-verify")
                            else -> setupPaths
                        }
                    assertEquals(expected, requests.filter { it.path.startsWith("/pair-") }.map { it.path })
                    if (setup) assertTrue(requests.takeLast(2).all { it.connection === requests[expected.lastIndex].connection })
                    return Observation(
                        changed,
                        client.activeHost != null,
                        keys != null,
                        verified,
                        cipher.get(client) != null,
                        setup,
                        requests.map { "${it.method} ${it.path}" },
                        replacement,
                        preferences.saves,
                        runnerCalls,
                        logs.toList(),
                    )
                } finally {
                    client.close()
                    lease?.close()
                }
            }
        }
    }

    private class MemoryContext : ContextWrapper(null) {
        private val values = mutableMapOf<String, String>()
        var onSave: () -> Unit = {}
        var saves = 0

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val type = SharedPreferences::class.java
            val editor = SharedPreferences.Editor::class.java
            return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                when (method.name) {
                    "getString" -> values["$name/${args!![0]}"] ?: args[1]
                    "edit" ->
                        Proxy.newProxyInstance(editor.classLoader, arrayOf(editor)) { proxy, operation, data ->
                            if (operation.name == "putString") values["$name/${data!![0]}"] = data[1] as String
                            if (operation.name == "apply" && name == "airplay_receiver_pairings") {
                                saves++
                                onSave()
                            }
                            proxy
                        }
                    else -> args?.getOrNull(1)
                }
            } as SharedPreferences
        }
    }
}
