package com.mcarplay.app.airplay

import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Peer
import com.mcarplay.app.compat.InfoRequest
import com.mcarplay.app.compat.PolicyFreezeBoundary
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.net.AirPlayFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InitialInfoOwnershipTest {
    @Test
    fun earlierInfoCannotReplaceTheNewControlPolicy() = replace(paired = false)

    @Test
    fun earlierPairedInfoCannotReplaceTheNewControlPolicy() = replace(paired = true)

    @Test
    fun earlierMethodFallbackDoesNotChangeTheNextControl() = replace(paired = false, fallback = true)

    @Test
    fun metadataOnlyRefreshDuringInfoPreservesBothSources() = refresh(ReceiverProfile.Signals())

    @Test
    fun bmwMetadataOnlyRefreshPreservesControlAndInfo() = refresh(ReceiverProfile.Signals(manufacturer = "BMW Group", model = "MGU-44"))

    private fun refresh(signals: ReceiverProfile.Signals) {
        Peer().use { peer ->
            val model = signals.model ?: "former"
            peer.serve(model)
            val target = endpoint(peer).copy(receiverSignals = signals)
            lateinit var client: AirPlayClient
            client =
                AirPlayClient(target, { line ->
                    if ("/info 顶层字段" in line) {
                        assertFalse(Thread.holdsLock(client))
                        assertTrue(client.updateEndpoint(target.copy(sourceVersion = "777.1"), "metadata"))
                    }
                })
            try {
                assertTrue(client.reconnect())
                assertNotNull(client.runSetup())
                val snapshot = client.frozenCompatibilitySnapshot()
                assertEquals(model, snapshot.inputs.signals.model)
                assertEquals(PolicyFreezeBoundary.AIRPLAY_INFO, snapshot.boundary)
                assertEquals("777.1", client.currentEndpoint.sourceVersion)
                assertTrue(client.record())
                assertEquals(listOf("SETUP", "GET", "RECORD"), peer.methods())
            } finally {
                client.close()
            }
        }
    }

    private fun replace(
        paired: Boolean,
        fallback: Boolean = false,
    ) {
        Peer().use { first ->
            Peer().use { next ->
                first.serve("former", fallback)
                next.serve("next")
                lateinit var client: AirPlayClient
                var changed = false
                val log: (String) -> Unit = { line ->
                    if (!changed && "/info 顶层字段" in line) {
                        changed = true
                        assertFalse(Thread.holdsLock(client))
                        assertTrue(client.updateEndpoint(endpoint(next), "replace"))
                        assertNotNull(setup(client, paired))
                        checkNext(client, "during replacement")
                    }
                }
                client = AirPlayClient(endpoint(first), log, detecting = fallback)
                try {
                    val previous = setup(client, paired)
                    assertTrue(changed)
                    assertTrue(client.record())
                    val earlier = first.methods()
                    val current = next.methods()
                    val snapshot = client.frozenCompatibilitySnapshot()
                    val state =
                        "paired=$paired old=$earlier new=$current returned=${previous != null} " +
                            "model=${snapshot.inputs.signals.model} mode=${snapshot.policy.pairingMode} method=${client.negotiatedInfoRequest}"
                    println(state)
                    val handshake = if (paired) List(5) { "POST" } else emptyList()
                    val setup = handshake + listOf("SETUP", "GET")
                    assertEquals(state, if (fallback) setup + "POST" else setup, earlier)
                    assertEquals(state, setup + "RECORD", current)
                    assertEquals(next.port, client.currentEndpoint.airPlayPort)
                    checkNext(client, state)
                    assertNull(state, previous)
                    assertEquals(InfoRequest.GET_EMPTY_PLIST, client.negotiatedInfoRequest)
                } finally {
                    client.close()
                }
            }
        }
    }

    private fun checkNext(
        client: AirPlayClient,
        state: String,
    ) {
        val snapshot = client.frozenCompatibilitySnapshot()
        assertEquals(state, PolicyFreezeBoundary.AIRPLAY_INFO, snapshot.boundary)
        assertEquals(state, "next", snapshot.inputs.signals.model)
        assertEquals(state, ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT, snapshot.policy.pairingMode)
        assertEquals(state, snapshot.policy, client.receiverCompatibility())
    }

    private fun endpoint(peer: Peer) = CarPlayEndpoint("test", "", 0, 0, peer.port, "local", null, null, listOf("127.0.0.1"))

    private fun setup(
        client: AirPlayClient,
        paired: Boolean,
    ): AirPlayClient.SetupInfo? {
        if (paired) return client.runSetup(requireNotNull(client.runPairing(3_500, false)))
        assertTrue(client.reconnect())
        return client.runSetup()
    }

    private fun Peer.methods() = generateSequence { next(70) }.map { it.method }.toList()

    private fun Peer.serve(
        model: String,
        fallback: Boolean = false,
    ) {
        val receiver = AirPlayPairingTest.MockReceiver()
        val features = if (model == "next") AirPlayFeatures.HK_PAIRING_AND_ENCRYPT else 0L
        reply = { request ->
            when {
                request.path.startsWith("/pair-") -> {
                    request.respond(200, receiver.handle(request.path, request.body))
                    if (request.path == "/pair-verify" && Tlv8.decode(request.body)[Tlv8.TYPE_STATE]?.first()?.toInt() == 3) {
                        request.connection.cipher =
                            ControlCipher(requireNotNull(receiver.lastReadKey), requireNotNull(receiver.lastWriteKey))
                    }
                }
                request.method == "SETUP" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))
                request.path == "/info" && request.method == "GET" && fallback -> request.respond(405)
                request.path == "/info" -> request.respond(200, BinaryPlist.encode(mapOf("features" to features, "model" to model)))
                request.method == "RECORD" -> request.respond(200)
                else -> request.respond(500)
            }
        }
    }
}
