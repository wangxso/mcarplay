package com.mcarplay.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

/** 生产 Android adapter 的 Robolectric 接线验证，防止实验因 bound/capabilities/link-properties 映射错误静默退化。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EndpointCandidateAndroidBindingTest {
    private lateinit var manager: ConnectivityManager
    private lateinit var source: AndroidEndpointCandidateBindingSource

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        source = AndroidEndpointCandidateBindingSource(manager)
    }

    @Test
    fun nullProcessBindingMapsToNoGuard() {
        bind(null)
        assertNull(source.boundNetwork())
        assertNull(EndpointCandidateBindingGuard.open(source))
    }

    @Test
    fun wifiBindingMapsCapabilitiesAndInterfaceName() {
        val network = wifiNetwork(101, "wlan0")
        bind(network)

        assertEquals(network, source.boundNetwork())
        assertTrue(source.isWifi(network))
        assertEquals("wlan0", source.interfaceName(network))
        val guard = EndpointCandidateBindingGuard.open(source)
        assertNotNull(guard)
        assertEquals("wlan0", guard!!.scopeInterface)
        assertTrue(guard.isCurrent())
    }

    @Test
    fun nonWifiBindingIsRejectedByProductionAdapter() {
        val network = ShadowNetwork.newInstance(202)
        shadowOf(manager).setNetworkCapabilities(
            network,
            shadowOf(NetworkCapabilities()).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR),
        )
        bind(network)

        assertFalse(source.isWifi(network))
        assertNull(EndpointCandidateBindingGuard.open(source))
    }

    @Test
    fun switchingBoundNetworkInvalidatesProductionGuard() {
        val first = wifiNetwork(301, "wlan0")
        val second = wifiNetwork(302, "wlan1")
        bind(first)
        val guard = EndpointCandidateBindingGuard.open(source)!!
        assertTrue(guard.isCurrent())

        bind(second)
        assertFalse(guard.isCurrent())
        assertEquals("wlan1", source.interfaceName(second))
    }

    private fun bind(network: android.net.Network?) {
        val field = Class.forName("org.robolectric.shadows.ShadowConnectivityManager").getDeclaredField("processBoundNetwork")
        field.isAccessible = true
        field.set(null, network)
    }

    private fun wifiNetwork(
        netId: Int,
        interfaceName: String,
    ): android.net.Network {
        val network = ShadowNetwork.newInstance(netId)
        shadowOf(manager).setNetworkCapabilities(
            network,
            shadowOf(NetworkCapabilities()).addTransportType(NetworkCapabilities.TRANSPORT_WIFI),
        )
        val linkProperties = LinkProperties().apply { this.interfaceName = interfaceName }
        shadowOf(manager).setLinkProperties(network, linkProperties)
        return network
    }
}
