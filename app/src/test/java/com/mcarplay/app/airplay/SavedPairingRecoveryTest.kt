package com.mcarplay.app.airplay

import android.app.Application
import com.mcarplay.app.airplay.AirPlayPairingTest.MockReceiver
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Peer
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Request
import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.diagnostics.ConnectionStage
import com.mcarplay.app.diagnostics.ConnectionTimeline
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SavedPairingRecoveryTest {
    @Test
    fun signedIdentifierChangeRepairsOnceForUnknownAndVolkswagenReceivers() {
        for (manufacturer in listOf(null, "Volkswagen")) {
            Fixture(manufacturer).use { fixture ->
                val old = fixture.pairFirst()
                val storedBeforeM4 = AtomicReference<String>()
                val details = mutableListOf<String>()
                fixture.client.onMilestone = { milestone, detail ->
                    if (milestone == ConnectionMilestone.PAIR_VERIFY) details += detail
                }
                fixture.receiver.pairingId = "new-receiver-id"
                fixture.peer.reply = { request ->
                    if (request.path == VERIFY && request.state() == 3) storedBeforeM4.set(fixture.saved()?.pairingId)
                    fixture.respond(request)
                }

                val keys = requireNotNull(fixture.pair())
                val requests = fixture.expect(VERIFY, SETUP, SETUP, SETUP, VERIFY, VERIFY)
                assertEquals(2, requests.map { it.connection }.distinct().size)
                assertTrue(requests.drop(1).all { it.connection === requests[1].connection })
                assertEquals(listOf("PAIRING:HOMEKIT_PAIRING(identity_mismatch)"), fixture.issues)
                assertEquals(old.pairingId, storedBeforeM4.get())
                assertEquals("new-receiver-id", fixture.saved()?.pairingId)
                assertArrayEquals(old.publicKey, fixture.saved()?.publicKey)
                assertArrayEquals(fixture.receiver.lastReadKey, keys.phoneWriteKey)
                assertArrayEquals(fixture.receiver.lastWriteKey, keys.phoneReadKey)
                assertEquals(listOf("savedTrust=false"), details)

                assertNotNull(fixture.pair())
                fixture.expect(VERIFY, VERIFY)
                assertEquals(1, fixture.issues.size)
                assertEquals(listOf("savedTrust=false", "savedTrust=true"), details)
            }
        }
    }

    @Test
    fun recoveryAuthenticationRefusalStopsAndPreservesThePairingDiagnosisAfterBluetoothCloses() {
        Fixture().use { fixture ->
            val old = fixture.pairFirst()
            val events = mutableListOf<String>()
            val timeline = ConnectionTimeline(sink = { events += it })
            val attempt = timeline.begin("test")
            timeline.stage(attempt, ConnectionStage.PAIRING)
            fixture.client.onSavedPairingIssue = { timeline.note(attempt, it) }
            fixture.receiver.pairingId = "new-receiver-id"
            fixture.peer.reply = { request ->
                if (request.path == SETUP) {
                    request.respond(
                        200,
                        Tlv8.encode(listOf(Tlv8.Item(Tlv8.TYPE_STATE, byteArrayOf(2)), Tlv8.Item(Tlv8.TYPE_ERROR, byteArrayOf(2)))),
                    )
                } else {
                    fixture.respond(request)
                }
            }

            assertNull(fixture.pair())
            val requests = fixture.expect(VERIFY, SETUP)
            assertEquals(2, requests.map { it.connection }.distinct().size)
            assertEquals(PairingErrorCode.AUTHENTICATION, fixture.client.pairingRejection?.code)
            assertTrue(fixture.client.pairingForbidden)
            assertFalse(fixture.client.pairingUnsupported)
            fixture.assertSaved(old)

            timeline.issue(attempt, DiagnosticCode.BT_LINK_CLOSED)
            timeline.abandon(attempt, cancelled = true)
            val note = events.map(::JSONObject).single { it.getString("event") == "NOTE" }
            assertEquals("PAIRING", note.getString("stage"))
            assertEquals("PAIRING:HOMEKIT_PAIRING(identity_mismatch)", note.getString("detail"))
        }
    }

    @Test
    fun rotatedKeyRequiresConfirmationToForgetOnlyTheRejectedPairing() {
        Fixture().use { fixture ->
            val old = fixture.pairFirst()
            val receiver = MockReceiver().apply { pairingId = "different-receiver-id" }
            fixture.peer.reply = { fixture.respond(it, receiver) }
            var forget: (() -> Boolean)? = null
            fixture.client.onSavedPairingResetAvailable = { forget = it }

            assertNull(fixture.pair())
            fixture.expect(VERIFY)
            assertTrue(fixture.client.pairingForbidden)
            assertEquals(listOf("PAIRING:HOMEKIT_PAIRING(signature_mismatch)"), fixture.issues)
            fixture.assertSaved(old)

            val confirm = requireNotNull(forget)
            fixture.saveDifferentReceiver(old)
            assertTrue(confirm())
            assertNull(fixture.saved())
            assertArrayEquals(old.publicKey, fixture.differentReceiver()?.publicKey)

            assertNotNull(fixture.pair())
            fixture.expect(SETUP, SETUP, SETUP, VERIFY, VERIFY)
            assertEquals(receiver.pairingId, fixture.saved()?.pairingId)
            assertArrayEquals(receiver.staticKey.publicKey, fixture.saved()?.publicKey)
            assertFalse("A stale prompt must leave a newer pairing intact", confirm())
            assertArrayEquals(receiver.staticKey.publicKey, fixture.saved()?.publicKey)
        }
    }

    @Test
    fun aDifferentKeyInSetupCannotReplaceTheSavedKey() {
        Fixture().use { fixture ->
            val old = fixture.pairFirst()
            val receiver = MockReceiver().apply { pairingId = "new-receiver-id" }
            fixture.receiver.pairingId = receiver.pairingId
            fixture.peer.reply = { fixture.respond(it, if (it.path == SETUP) receiver else fixture.receiver) }
            var resetOffered = false
            fixture.client.onSavedPairingResetAvailable = { resetOffered = true }

            assertNull(fixture.pair())
            fixture.expect(VERIFY, SETUP, SETUP, SETUP)
            assertTrue(fixture.client.pairingForbidden)
            assertTrue(resetOffered)
            assertEquals("PAIRING:HOMEKIT_PAIRING(recovery_key_mismatch)", fixture.issues.last())
            fixture.assertSaved(old)
        }
    }

    @Test
    fun cancellationAndEndpointReplacementDuringRecoveryKeepTheSavedRecord() {
        for (cancel in listOf(true, false)) {
            Fixture().use { fixture ->
                val old = fixture.pairFirst()
                fixture.receiver.pairingId = "new-receiver-id"
                fixture.client.onSavedPairingIssue = {
                    if (cancel) fixture.client.cancelled = true else fixture.replaceEndpoint()
                }
                fixture.client.onSavedPairingResetAvailable = { error("no receiver key mismatch") }

                assertNull(fixture.pair())
                fixture.expect(VERIFY)
                fixture.assertSaved(old)
            }
        }
    }

    private class Fixture(
        manufacturer: String? = null,
    ) : Closeable {
        val peer = Peer()
        val receiver = MockReceiver()
        val issues = mutableListOf<String>()
        private val worker = Executors.newSingleThreadExecutor()
        private val context = RuntimeEnvironment.getApplication()
        private val endpoint =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "test",
                passphrase = "",
                channel = 0,
                securityType = 0,
                airPlayPort = peer.port,
                deviceIdentifier = UUID.randomUUID().toString(),
                publicKey = null,
                sourceVersion = null,
                ipAddresses = listOf("127.0.0.1"),
                receiverSignals = ReceiverProfile.Signals(manufacturer = manufacturer),
            )
        private val store = ReceiverPairingStore(context)
        private lateinit var controllerId: String
        val client = AirPlayClient(endpoint, log = {}, context = context).apply { onSavedPairingIssue = { issues += it } }

        fun pairFirst(): PairSetupClient.ReceiverIdentity {
            peer.reply = { respond(it) }
            assertNotNull(pair())
            expect(SETUP, SETUP, SETUP, VERIFY, VERIFY)
            controllerId = receiver.pairings.keys.single()
            return requireNotNull(saved())
        }

        fun respond(
            request: Request,
            from: MockReceiver = receiver,
        ) = request.respond(200, from.handle(request.path, request.body))

        fun pair(): PairVerifyClient.ControlKeys? = worker.submit(Callable { client.runPairing(3_000) }).get(15, TimeUnit.SECONDS)

        fun expect(vararg paths: String): List<Request> =
            paths
                .map { path -> requireNotNull(peer.next()).also { assertEquals(path, it.path) } }
                .also { assertNull("Unexpected extra pairing request", peer.next(0)) }

        fun saved(): PairSetupClient.ReceiverIdentity? = store.load(endpoint, controllerId)

        private val otherEndpoint = endpoint.copy(deviceIdentifier = UUID.randomUUID().toString())

        fun saveDifferentReceiver(pairing: PairSetupClient.ReceiverIdentity) = store.save(otherEndpoint, controllerId, pairing)

        fun differentReceiver(): PairSetupClient.ReceiverIdentity? = store.load(otherEndpoint, controllerId)

        fun replaceEndpoint() = client.updateEndpoint(otherEndpoint, "test")

        fun assertSaved(old: PairSetupClient.ReceiverIdentity) {
            assertEquals(old.pairingId, saved()?.pairingId)
            assertArrayEquals(old.publicKey, saved()?.publicKey)
        }

        override fun close() {
            client.close()
            worker.shutdownNow()
            peer.close()
        }
    }

    private companion object {
        const val SETUP = "/pair-setup"
        const val VERIFY = "/pair-verify"

        fun Request.state(): Int? = Tlv8.decode(body)[Tlv8.TYPE_STATE]?.firstOrNull()?.toInt()
    }
}
