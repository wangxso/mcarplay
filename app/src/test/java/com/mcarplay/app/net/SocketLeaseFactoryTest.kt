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
            assertTrue("显式绑定成功时不得误报 bind_failed", logs.none { it.contains("bind_failed") })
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
        var providerFactoryCalls = 0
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
                    providerFactoryCalls++
                    seenNetwork = it
                    provider
                },
            )!!
        try {
            val legacy = lease.udp()
            assertTrue(!legacy.isClosed)
            assertEquals("未解析时每个 Socket 可重试解析一次", 1, resolveCalls)
            assertNull("网络尚未就绪时不得构造绑定 provider", seenNetwork)
            assertTrue("网络未就绪的回退不得输出实验日志", logs.isEmpty())

            resolved = ShadowNetwork.newInstance(703)
            assertSame(provider.udpSocket, lease.udp())
            assertEquals(2, resolveCalls)
            assertSame(resolved, seenNetwork)
            assertSame(provider.udpSocket, lease.udp())
            assertEquals("首个非 null provider 解析后缓存复用，不再查询网络", 2, resolveCalls)
            assertEquals("provider 只构造一次", 1, providerFactoryCalls)
            assertEquals(2, provider.udpCalls)
            assertTrue(logs.any { it == "NETWORK: socket lease active vpn=false" })
        } finally {
            lease.close()
        }
        assertTrue(provider.udpSocket.isClosed)
    }

    @Test
    fun matchingGuardAcceptsEquivalentAndroidNetworkHandlesOnBothFactoryPaths() {
        val verified = ShadowNetwork.newInstance(705)
        val guard = ShadowNetwork.newInstance(705)
        for (defer in listOf(false, true)) {
            val provider = RecordingProvider()
            val logs = mutableListOf<String>()
            val lease =
                if (defer) {
                    SocketLeaseFactory.createResolving(true, logs::add, networkResolver = { verified }, providerFactory = { provider })
                } else {
                    SocketLeaseFactory.create(true, verified, logs::add, providerFactory = { provider })
                }
            requireNotNull(lease).use {
                it.observeCandidateNetwork(guard)
                assertSame(provider.tcpSocket, it.tcp())
                assertSame(provider.udpSocket, it.udp())
                assertEquals(listOf("NETWORK: socket lease active vpn=false"), logs)
            }
        }
    }

    @Test
    fun missingNetworkCannotBorrowGuardAndDeferredMismatchDisablesBothProtocolsOnce() {
        val guard = ShadowNetwork.newInstance(706)
        var verified: Network? = null
        val logs = mutableListOf<String>()
        val provider = RecordingProvider()
        val lease =
            SocketLeaseFactory.createResolving(
                experimentEnabled = true,
                log = logs::add,
                networkResolver = { verified },
                providerFactory = { provider },
            )!!
        try {
            lease.observeCandidateNetwork(guard)
            assertFalse(lease.tcp() === provider.tcpSocket)
            assertTrue(logs.isEmpty())
            verified = ShadowNetwork.newInstance(707)
            assertFalse(lease.tcp() === provider.tcpSocket)
            lease.observeCandidateNetwork(verified)
            assertFalse(lease.udp() === provider.udpSocket)
            assertFalse(lease.tcp() === provider.tcpSocket)
            assertEquals(listOf("NETWORK: socket lease skipped reason=network_mismatch"), logs)
        } finally {
            lease.close()
            provider.tcpSocket.close()
            provider.udpSocket.close()
        }
    }

    @Test
    fun resolvingFactoryWithVpnActiveAndNoNetworkEmitsStableBindFailed() {
        val logs = mutableListOf<String>()
        var providerCalls = 0
        val lease =
            SocketLeaseFactory.createResolving(
                experimentEnabled = true,
                log = logs::add,
                vpnActive = { true },
                networkResolver = { null },
                providerFactory = {
                    providerCalls++
                    RecordingProvider()
                },
            )!!
        try {
            val first = lease.udp()
            val second = lease.udp()
            assertFalse(first.isClosed)
            assertFalse(second.isClosed)
            assertEquals("VPN 活跃但拿不到已验证网络时必须产生稳定诊断", 1, logs.count { it.contains("bind_failed") })
            assertTrue(logs.any { it.contains("kind=udp reason=network_unreachable vpn=true") })
            assertTrue(logs.none { it.contains("socket lease active") })
            assertEquals("未解析网络时不得构造绑定 provider", 0, providerCalls)
        } finally {
            lease.close()
        }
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

        shadow.bound = bound
        assertTrue("仅 boundNetworkForProcess 为 VPN 时也要记录 vpn=true", SocketLeaseFactory.isVpnActive(manager))

        shadow.bound = active
        shadow.setNetworkCapabilities(
            active,
            shadowOf(NetworkCapabilities()).addTransportType(NetworkCapabilities.TRANSPORT_WIFI),
        )
        assertFalse("普通 Wi-Fi 网络不得误报 VPN", SocketLeaseFactory.isVpnActive(manager))
        shadow.active = active
        assertFalse(SocketLeaseFactory.vpnProbe(context)())
    }

    @Implements(ConnectivityManager::class)
    class VpnConnectivityShadow : ShadowConnectivityManager() {
        var active: Network? = null
        var bound: Network? = null

        @Implementation
        override fun getActiveNetwork(): Network? = active

        @Implementation
        override fun getBoundNetworkForProcess(): Network? = bound
    }

    private class RecordingProvider : SocketProvider {
        val tcpSocket = Socket()
        val udpSocket = DatagramSocket(null)
        var udpCalls = 0

        override fun tcp(): Socket = tcpSocket

        override fun udp(): DatagramSocket {
            udpCalls++
            return udpSocket
        }

        override fun bind(socket: Socket) = Unit

        override fun bind(socket: DatagramSocket) = Unit
    }
}
