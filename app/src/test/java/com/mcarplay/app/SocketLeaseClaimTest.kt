package com.mcarplay.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.net.NetworkBinding
import com.mcarplay.app.net.SocketLeaseFactory
import com.mcarplay.app.net.SocketProvider
import com.mcarplay.app.net.WifiCarPlayConnector
import com.mcarplay.app.session.Attempt
import com.mcarplay.app.session.AttemptInput
import com.mcarplay.app.session.RealAttemptScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import java.net.DatagramSocket
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SocketLeaseClaimTest {
    @Test
    fun changedClaimWithoutRaceSkipsTheOriginalNetworkThroughReplacement() = checkClaim(race = false, switchAt = 0)

    @Test
    fun changedClaimWithoutAvailableGuardSkipsTheOriginalNetworkThroughReplacement() = checkClaim(race = true, switchAt = 0)

    @Test
    fun replacementRechecksClaimAfterEqualValueInitialHandle() = checkClaim(race = false, switchAt = 1)

    @Test
    fun equalNetworkValuesStillBindOnBothClients() = checkClaim(race = false, switchAt = 2)

    private fun checkClaim(
        race: Boolean,
        switchAt: Int,
    ) {
        val context: Context = RuntimeEnvironment.getApplication()
        val connector = WifiCarPlayConnector(context, log = {})
        val binding = NetworkBinding<Network, ConnectivityManager.NetworkCallback>({ true }, { true })
        val owner = ConnectivityManager.NetworkCallback()
        binding.replaceRequest(owner)
        WifiCarPlayConnector::class.java.getDeclaredField("binding").apply {
            isAccessible = true
            set(connector, binding)
        }
        val controller = SessionController::class.java
        val field = controller.getDeclaredField("wifiConnector").apply { isAccessible = true }
        val original = field.get(SessionController)
        val pairing = controller.getDeclaredMethod("networkForPairing", Attempt::class.java).apply { isAccessible = true }
        val scope = RealAttemptScope("claim-test", null)
        val logs = mutableListOf<String>()
        val provider = RecordingProvider()
        val verified = ShadowNetwork.newInstance(754)
        val lease = scope.own(requireNotNull(SocketLeaseFactory.create(true, verified, logs::add, providerFactory = { provider })))
        try {
            field.set(SessionController, connector)
            AirPlayRecordLifecycleTest.Peer().use { peer ->
                val endpoint =
                    CarPlayEndpoint(
                        ssid = "test",
                        passphrase = "",
                        channel = 0,
                        securityType = 0,
                        airPlayPort = peer.port,
                        deviceIdentifier = null,
                        publicKey = null,
                        sourceVersion = null,
                        ipAddresses = listOf("127.0.0.1"),
                    )
                val attempt = Attempt(AttemptInput(context, endpoint, "test", null, null, false, null, lease), scope)
                repeat(2) { index ->
                    val claimed = ShadowNetwork.newInstance(if (index == switchAt) 755 else 754)
                    assertTrue(binding.bind(owner, claimed))
                    assertEquals(claimed, connector.claimNetwork(scope.id))
                    assertEquals(claimed, pairing.invoke(SessionController, attempt))
                    val client = AirPlayClient(endpoint, log = {}, socketLease = lease)
                    try {
                        client.endpointCandidateRaceEnabledOverride = race
                        client.endpointCandidateBindingGuardFactoryOverride = { null }
                        assertTrue(client.reconnect())
                        lease.udp().close()
                    } finally {
                        client.close()
                    }
                }
                assertEquals(switchAt, provider.tcpCalls)
                assertEquals(switchAt, provider.udpCalls)
                assertEquals(if (switchAt == 2) 0 else 1, logs.count { it.endsWith("reason=network_mismatch") })
                assertEquals(if (switchAt == 0) 0 else 1, logs.count { it.contains("lease active") })
            }
        } finally {
            field.set(SessionController, original)
            scope.supersede()
        }
    }

    private class RecordingProvider : SocketProvider {
        var tcpCalls = 0
        var udpCalls = 0

        override fun tcp(): Socket = Socket().also { tcpCalls++ }

        override fun udp(): DatagramSocket = DatagramSocket().also { udpCalls++ }

        override fun bind(socket: Socket) = error("unexpected bind")

        override fun bind(socket: DatagramSocket) = error("unexpected bind")
    }
}
