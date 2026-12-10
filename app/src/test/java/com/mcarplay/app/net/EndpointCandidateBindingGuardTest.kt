package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointCandidateBindingGuardTest {
    @Test
    fun nullBindingsDoNotOfferARaceGuard() {
        val source = FakeSource(current = null)
        assertNull(EndpointCandidateBindingGuard.open(source))
    }

    @Test
    fun wifiBindingIsCurrentAndProvidesItsInterface() {
        val source = FakeSource(current = "wifi-a", wifi = setOf("wifi-a"), interfaceName = "wlan0")
        val guard = EndpointCandidateBindingGuard.open(source)
        assertTrue(guard != null)
        assertEquals("wlan0", guard!!.scopeInterface)
        assertTrue(guard.isCurrent())
    }

    @Test
    fun nonWifiBindingIsRejected() {
        val source = FakeSource(current = "cell", wifi = setOf("wifi-a"), interfaceName = "rmnet0")
        assertNull(EndpointCandidateBindingGuard.open(source))
    }

    @Test
    fun switchedOrLostBindingMakesGuardStale() {
        val source = FakeSource(current = "wifi-a", wifi = setOf("wifi-a", "wifi-b"), interfaceName = "wlan0")
        val guard = EndpointCandidateBindingGuard.open(source)!!
        source.current = "wifi-b"
        assertFalse("switching networks must invalidate the guard", guard.isCurrent())
        source.current = null
        assertFalse("losing the binding must invalidate the guard", guard.isCurrent())
    }

    @Test
    fun wifiTransportLossAfterBindInvalidatesGuard() {
        val source = FakeSource(current = "wifi-a", wifi = setOf("wifi-a"), interfaceName = "wlan0")
        val guard = EndpointCandidateBindingGuard.open(source)!!
        source.wifi = emptySet()
        assertFalse("a non-WIFI binding must not stay current", guard.isCurrent())
    }

    private class FakeSource(
        var current: Any? = null,
        var wifi: Set<Any> = emptySet(),
        var interfaceName: String? = null,
    ) : EndpointCandidateBindingSource {
        override fun boundNetwork(): Any? = current

        override fun isWifi(network: Any): Boolean = network in wifi

        override fun interfaceName(network: Any): String? = interfaceName
    }
}
