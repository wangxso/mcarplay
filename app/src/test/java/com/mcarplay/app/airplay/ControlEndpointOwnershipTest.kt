package com.mcarplay.app.airplay

import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.iap2.CarPlayDeviceIdentifierSource
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.net.EndpointCandidateBindingGuard
import com.mcarplay.app.net.EndpointCandidateBindingSource
import com.mcarplay.app.net.SocketLease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ControlEndpointOwnershipTest {
    @Test
    fun ordinaryAddressUpdateStopsPairingOnTheOldControl() = change(race = false, address = true)

    @Test
    fun racedAddressUpdateStopsPairingOnTheOldControl() = change(race = true, address = true)

    @Test
    fun ordinaryPortUpdateStopsPairingWithoutLease() = change(race = false, address = false)

    @Test
    fun racedPortUpdateStopsPairingWithoutLease() = change(race = true, address = false)

    @Test
    fun ordinaryPortUpdateCannotReuseOrCloseTheReplacement() = change(race = false, address = false, pair = false)

    @Test
    fun racedPortUpdateCannotReuseOrCloseTheReplacement() = change(race = true, address = false, pair = false)

    @Test
    fun addressUpdateCannotReuseOrCloseTheReplacement() = change(race = false, address = true, pair = false)

    @Test
    fun racedAddressUpdateCannotReuseOrCloseTheReplacement() = change(race = true, address = true, pair = false)

    private fun change(
        race: Boolean,
        address: Boolean,
        pair: Boolean = true,
    ) {
        AirPlayRecordLifecycleTest.Peer().use { old ->
            AirPlayRecordLifecycleTest.Peer().use { next ->
                val target = endpoint(old.port)
                val changed =
                    if (address) {
                        target.copy(ipAddresses = listOf("127.0.0.2"))
                    } else {
                        target.copy(airPlayPort = next.port)
                    }
                val lease = if (address) SocketLease(null, {}) else null
                val first = AtomicBoolean(true)
                val healthy = CountDownLatch(1)
                val published = CountDownLatch(1)
                val resumeConnection = CountDownLatch(1)
                val resumeUpdate = CountDownLatch(1)
                val successes = CopyOnWriteArrayList<ConnectionMilestone>()
                val log: (String) -> Unit = { line ->
                    if ("TCP_CONTROL=HEALTHY" in line && first.compareAndSet(true, false)) {
                        healthy.countDown()
                        check(resumeConnection.await(8, TimeUnit.SECONDS))
                    }
                    if ("端点更新（publish）" in line) {
                        published.countDown()
                        check(resumeUpdate.await(8, TimeUnit.SECONDS))
                    }
                }
                val client = AirPlayClient(target, log, socketLease = lease)
                client.endpointCandidateRaceEnabledOverride = race
                client.endpointCandidateRaceClockOverride = System::currentTimeMillis
                client.endpointCandidateBindingGuardFactoryOverride = { EndpointCandidateBindingGuard.open(binding) }
                client.onMilestone = { step, _ -> if (step == ConnectionMilestone.AIRPLAY_CONNECTED) successes += step }
                old.reply = { request ->
                    when (request.path) {
                        "/info" -> request.respond(200, BinaryPlist.encode(mapOf("deviceID" to target.deviceIdentifier)))
                        "/pair-setup" -> request.respond(404)
                        else -> request.respond(200)
                    }
                }
                val workers = Executors.newFixedThreadPool(2)
                try {
                    val initial =
                        workers.submit<Boolean> {
                            if (pair) client.runPairing(5_000, false) != null else client.reconnect()
                        }
                    assertTrue(healthy.await(5, TimeUnit.SECONDS))
                    if (race) assertEquals("/info", old.next()!!.path)
                    val update = workers.submit<Boolean> { client.updateEndpoint(changed, "publish") }
                    assertTrue(published.await(4, TimeUnit.SECONDS))
                    assertEquals(changed.airPlayPort, client.currentEndpoint.airPlayPort)
                    assertEquals(changed.ipAddresses, client.currentEndpoint.ipAddresses)
                    resumeConnection.countDown()
                    val result = initial.get(4, TimeUnit.SECONDS)
                    if (!pair && client.activeHost != null && client.reconnect()) client.record(1_000)
                    val stale = old.next(120)
                    assertNull("old destination ${stale?.method} ${stale?.path}, initial=$result, successes=$successes", stale)
                    assertFalse(result)
                    assertTrue(successes.isEmpty())
                    assertNull(client.activeHost)
                    if (address) assertTrue(client.updateEndpoint(endpoint(next.port), "restore-loopback"))
                    client.endpointCandidateRaceEnabledOverride = false
                    assertTrue(client.reconnect())
                    assertTrue(client.reconnect())
                    resumeUpdate.countDown()
                    assertTrue(update.get(3, TimeUnit.SECONDS))
                    assertTrue(client.record())
                    assertEquals("RECORD", next.next()!!.method)
                    assertEquals(1, successes.size)
                    assertNull(old.next(50))
                } finally {
                    resumeConnection.countDown()
                    resumeUpdate.countDown()
                    workers.shutdownNow()
                    workers.awaitTermination(4, TimeUnit.SECONDS)
                    client.close()
                    lease?.close()
                }
            }
        }
    }

    @Test
    fun endpointUpdatePreservesTheControlAlreadyOwnedByTeardown() {
        for (withLease in listOf(false, true)) {
            AirPlayRecordLifecycleTest.Peer().use { peer ->
                val lease = if (withLease) SocketLease(null, {}) else null
                val client = AirPlayClient(endpoint(peer.port), {}, socketLease = lease)
                peer.reply = { request ->
                    request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))
                }
                try {
                    assertTrue(client.reconnect())
                    assertNotNull(client.runSetup())
                    assertEquals(listOf("SETUP", "GET"), List(2) { peer.next()!!.method })
                    client.beginOrderlyStop()
                    client.updateEndpoint(endpoint(peer.port).copy(ipAddresses = listOf("127.0.0.2")), "retired")
                    assertFalse(client.reconnect(100))
                    assertTrue(client.teardownSession())
                    assertEquals("TEARDOWN", peer.next()?.method)
                    assertNull(peer.next(50))
                } finally {
                    client.close()
                    lease?.close()
                }
            }
        }
    }

    private val binding =
        object : EndpointCandidateBindingSource {
            override fun boundNetwork(): Any = "test"

            override fun isWifi(network: Any): Boolean = true

            override fun interfaceName(network: Any): String = "wlan0"
        }

    private fun endpoint(port: Int) =
        CarPlayEndpoint(
            ssid = "test",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = port,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = null,
            sourceVersion = null,
            ipAddresses = listOf("127.0.0.1"),
            peerAddress = "11:22:33:44:55:66",
            deviceIdentifierSource = CarPlayDeviceIdentifierSource.MDNS,
        )
}
