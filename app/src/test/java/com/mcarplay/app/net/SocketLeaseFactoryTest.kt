package com.mcarplay.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import java.net.DatagramSocket
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SocketLeaseFactoryTest.VpnConnectivityShadow::class])
class SocketLeaseFactoryTest {
    @Test
    fun disabledOrMissingNetworkReturnsNullWithoutCallingProvider() {
        val network = ShadowNetwork.newInstance(701)
        var providerCalls = 0
        val providerFactory: (Network) -> SocketProvider = {
            providerCalls++
            RecordingProvider()
        }

        assertNull(SocketLeaseFactory.create(false, network, {}, providerFactory = providerFactory))
        assertNull(SocketLeaseFactory.create(true, null, {}, providerFactory = providerFactory))
        assertTrue("关闭或缺少已验证网络时不得构造绑定 provider", providerCalls == 0)
    }

    @Test
    fun enabledWithVerifiedNetworkUsesProviderAndVpnSnapshot() {
        val network = ShadowNetwork.newInstance(702)
        var seenNetwork: Network? = null
        val provider = RecordingProvider()
        val logs = mutableListOf<String>()
        val lease =
            SocketLeaseFactory.create(
                experimentEnabled = true,
                verifiedNetwork = network,
                log = logs::add,
                vpnActive = { true },
                providerFactory = {
                    seenNetwork = it
                    provider
                },
            )!!
        try {
            assertSame(network, seenNetwork)
            assertSame(provider.udpSocket, lease.udp())
            assertTrue(logs.any { it == "NETWORK: socket lease active vpn=true" })
        } finally {
            lease.close()
        }
        assertTrue(provider.udpSocket.isClosed)
    }

    @Test
    fun resolvingFactoryDefersNetworkLookupAndStaysLegacyWhileUnavailable() {
        val logs = mutableListOf<String>()
        var resolveCalls = 0
        assertNull(
            SocketLeaseFactory.createResolving(
                experimentEnabled = false,
                log = logs::add,
                networkResolver = {
                    resolveCalls++
                    null
                },
            ),
        )
        assertEquals("关闭开关不得查询网络", 0, resolveCalls)

        var resolved: Network? = null
        var seenNetwork: Network? = null
        val provider = RecordingProvider()
        val lease =
            SocketLeaseFactory.createResolving(
                experimentEnabled = true,
                log = logs::add,
                networkResolver = {
                    resolveCalls++
                    resolved
                },
                providerFactory = {
                    seenNetwork = it
                    provider
                },
            )!!
        try {
            val legacy = lease.udp()
            assertTrue(!legacy.isClosed)
            assertEquals("首个 Socket 创建时解析一次网络", 1, resolveCalls)
            assertNull("网络尚未就绪时不得构造绑定 provider", seenNetwork)
            assertTrue("网络未就绪的回退不得输出实验日志", logs.isEmpty())

            resolved = ShadowNetwork.newInstance(703)
            assertSame(provider.udpSocket, lease.udp())
            assertEquals(2, resolveCalls)
            assertSame(resolved, seenNetwork)
            assertTrue(logs.any { it == "NETWORK: socket lease active vpn=false" })
        } finally {
            lease.close()
        }
        assertTrue(provider.udpSocket.isClosed)
    }

    @Test
    fun vpnProbeReadsActiveAndProcessBoundNetworkTransports() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadow = shadowOf(manager) as VpnConnectivityShadow
        val active = ShadowNetwork.newInstance(801)
        val bound = ShadowNetwork.newInstance(802)
        shadow.setNetworkCapabilities(
            active,
            shadowOf(NetworkCapabilities()).addTransportType(NetworkCapabilities.TRANSPORT_VPN),
        )
        shadow.setNetworkCapabilities(
            bound,
            shadowOf(NetworkCapabilities()).addTransportType(NetworkCapabilities.TRANSPORT_VPN),
        )

        shadow.active = active
        assertTrue(SocketLeaseFactory.isVpnActive(manager))
        val probe = SocketLeaseFactory.vpnProbe(context)
        assertTrue(probe())
        shadow.active = null

        bindProcess(bound)
        assertTrue("仅 boundNetworkForProcess 为 VPN 时也要记录 vpn=true", SocketLeaseFactory.isVpnActive(manager))

        bindProcess(active)
        shadow.setNetworkCapabilities(
            active,
            shadowOf(NetworkCapabilities()).addTransportType(NetworkCapabilities.TRANSPORT_WIFI),
        )
        assertFalse("普通 Wi-Fi 网络不得误报 VPN", SocketLeaseFactory.isVpnActive(manager))
        shadow.active = active
        assertFalse(SocketLeaseFactory.vpnProbe(context)())
    }

    private fun bindProcess(network: Network?) {
        val field =
            Class
                .forName("org.robolectric.shadows.ShadowConnectivityManager")
                .getDeclaredField("processBoundNetwork")
        field.isAccessible = true
        field.set(null, network)
    }

    @Implements(ConnectivityManager::class)
    class VpnConnectivityShadow : ShadowConnectivityManager() {
        var active: Network? = null

        @Implementation
        override fun getActiveNetwork(): Network? = active
    }

    private class RecordingProvider : SocketProvider {
        val tcpSocket = Socket()
        val udpSocket = DatagramSocket(null)

        override fun tcp(): Socket = tcpSocket

        override fun udp(): DatagramSocket = udpSocket

        override fun bind(socket: Socket) = Unit

        override fun bind(socket: DatagramSocket) = Unit
    }
}
