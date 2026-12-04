package com.mcarplay.app.net

import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointCandidateTest {
    @Test
    fun defaultOffKeepsLegacySinglePathDecision() {
        assertFalse(CompatibilityPrefs.ENDPOINT_CANDIDATE_RACE_DEFAULT)
        val plan = EndpointCandidateRacePolicy.plan(endpoint(listOf("10.0.0.2", "fe80::1")), enabled = false)
        assertFalse(plan.raceable)
        assertEquals("experiment-disabled", plan.blockedReason)
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun missingIdentityCannotRaceEvenWhenAddressesAreUsable() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("10.0.0.2", "fe80::1%wlan0"), deviceIdentifier = null),
                enabled = true,
            )
        assertFalse(plan.raceable)
        assertEquals("identity-unavailable", plan.blockedReason)
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun missingPortCannotRace() {
        val plan = EndpointCandidateRacePolicy.plan(endpoint(listOf("10.0.0.2"), port = 0), enabled = true)
        assertFalse(plan.raceable)
        assertEquals("port-unavailable", plan.blockedReason)
    }

    @Test
    fun unscopedLinkLocalIsSkippedInsteadOfBorrowingAnotherInterface() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("10.0.0.2", "fe80::1")),
                enabled = true,
                scopeForLinkLocal = { null },
            )
        assertEquals(listOf("10.0.0.2"), plan.candidates.map { it.host })
        assertEquals(listOf(EndpointCandidateSkip("fe80::1", "link-local-scope-missing")), plan.skipped)
    }

    @Test
    fun actualBoundNetworkSuppliesLinkLocalScope() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("fe80::1")),
                enabled = true,
                scopeForLinkLocal = { host -> if (host == "fe80::1") "wlan0" else null },
            )
        assertTrue(plan.raceable)
        assertEquals(listOf("fe80::1%wlan0"), plan.candidates.map { it.host })
        assertEquals(
            "wlan0",
            plan.candidates
                .single()
                .host
                .substringAfter('%'),
        )
    }

    @Test
    fun explicitScopeAndIpv4KeepEndpointHostsOrder() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("fe80::2%wlan0", "10.0.0.2", "2001:db8::2")),
                enabled = true,
                scopeForLinkLocal = { null },
            )
        assertEquals(listOf("10.0.0.2", "2001:db8::2", "fe80::2%wlan0"), plan.candidates.map { it.host })
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun identityComparesMacSeparatorsAndRejectsWrongReceiver() {
        assertEquals(
            EndpointCandidateIdentityVerdict.MATCH,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "aa-bb-cc-dd-ee-ff", macAddress = null),
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.MISMATCH,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "11:22:33:44:55:66", macAddress = "11-22-33-44-55-66"),
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.UNKNOWN,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = null, macAddress = null),
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.UNKNOWN,
            EndpointCandidateIdentity.verdict(
                null,
                EndpointCandidateObservedIdentity(deviceId = "AA:BB:CC:DD:EE:FF", macAddress = null),
            ),
        )
    }

    @Test
    fun explicitScopeWinsOverUnscopedDuplicateWithoutChangingOtherOrder() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("fe80::1", "10.0.0.2", "fe80::1%wlan0")),
                enabled = true,
                scopeForLinkLocal = { null },
            )
        assertEquals(listOf("10.0.0.2", "fe80::1%wlan0"), plan.candidates.map { it.host })
        assertTrue(plan.skipped.isEmpty())

        val withBoundScope =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("fe80::1", "fe80::1%wlan0")),
                enabled = true,
                scopeForLinkLocal = { "eth9" },
            )
        assertEquals(listOf("fe80::1%wlan0"), withBoundScope.candidates.map { it.host })
    }

    @Test
    fun hostScopeHelpersDoNotTreatEmptyScopeAsExplicit() {
        assertTrue(EndpointHosts.hasExplicitScope("fe80::1%wlan0"))
        assertFalse(EndpointHosts.hasExplicitScope("fe80::1%"))
        assertTrue(EndpointHosts.isLinkLocalWithoutScope("fe80::1"))
        assertTrue(EndpointHosts.isLinkLocalWithoutScope("fe80::1%"))
        assertFalse(EndpointHosts.isLinkLocalWithoutScope("fe80::1%3"))
        assertFalse(EndpointHosts.isLinkLocalWithoutScope("2001:db8::1"))
        assertFalse(EndpointHosts.isLinkLocalWithoutScope("10.0.0.2"))
    }

    private fun endpoint(
        addresses: List<String>,
        deviceIdentifier: String? = "AA:BB:CC:DD:EE:FF",
        port: Int = 7000,
    ): CarPlayEndpoint =
        CarPlayEndpoint(
            ssid = "car",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = port,
            deviceIdentifier = deviceIdentifier,
            publicKey = null,
            sourceVersion = null,
            ipAddresses = addresses,
        )
}
