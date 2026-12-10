package com.mcarplay.app.net

import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.iap2.CarPlayDeviceIdentifierSource
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.util.DeviceIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun unscopedLinkLocalIsSkippedForRaceOnly() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("10.0.0.2", "fe80::1")),
                enabled = true,
                scopeForLinkLocal = { null },
            )
        assertEquals(listOf("10.0.0.2"), plan.candidates.map { it.host })
        assertEquals("link-local-scope-missing", plan.skipped.single().reason)
    }

    @Test
    fun actualBoundNetworkSuppliesAndOverridesLinkLocalScope() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("fe80::1", "fe80::2%wlan9")),
                enabled = true,
                scopeForLinkLocal = { "wlan0" },
            )
        assertTrue(plan.raceable)
        assertEquals(listOf("fe80::1%wlan0", "fe80::2%wlan0"), plan.candidates.map { it.host })
    }

    @Test
    fun explicitScopeWithoutActualBindingIsSkippedForRace() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("fe80::2%wlan9")),
                enabled = true,
                scopeForLinkLocal = { null },
            )
        assertFalse(plan.raceable)
        assertEquals("link-local-scope-unverifiable", plan.skipped.single().reason)
    }

    @Test
    fun ipv4GlobalAndLinkLocalOrderAndAddressDedupe() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("fe80::2%wlan0", "2001:0db8::2", "10.0.0.2", "2001:db8::2", "fe80::2")),
                enabled = true,
                scopeForLinkLocal = { "wlan0" },
            )
        assertEquals(listOf("10.0.0.2", "2001:0db8::2", "fe80::2%wlan0"), plan.candidates.map { it.host })
    }

    @Test
    fun addressHelpersNormalizeCompressedAndExpandedForms() {
        assertTrue(EndpointHosts.sameAddress("2001:db8::1", "2001:0db8:0:0:0:0:0:1"))
        assertTrue(EndpointHosts.sameAddress("fe80::1%wlan0", "fe80::1%wlan1"))
        assertTrue(EndpointHosts.sameAddress("10.0.0.2", "10.0.0.2"))
        assertFalse(EndpointHosts.sameAddress("10.0.0.2", "10.0.0.3"))
        val scoped = EndpointHosts.raceCandidates(listOf("fe80::1%wlan1", "fe80::1%wlan0", "fe80::1"))
        assertEquals(1, scoped.size)
        assertEquals("fe80::1", EndpointHosts.stripScope(scoped.single()))
        assertEquals(listOf("10.0.0.2", "2001:0db8::1"), EndpointHosts.raceCandidates(listOf("2001:0db8::1", "10.0.0.2", "2001:db8::1")))
    }

    @Test
    fun addressKeysUseLiteralParsingWithoutDnsForHostnamesOrMalformedText() {
        assertNull(EndpointHosts.addressKey("receiver.local"))
        assertNull("literal-only parsing must not resolve localhost", EndpointHosts.addressKey("localhost"))
        assertNull(EndpointHosts.addressKey("does-not-resolve.invalid"))
        assertNull(EndpointHosts.addressKey("10.0.0.2:7000"))
        assertNull(EndpointHosts.addressKey("fe80::gg"))
        assertNull(EndpointHosts.addressKey("1::2::3"))
        assertNull(EndpointHosts.addressKey(":::"))
        assertNull(EndpointHosts.addressKey("fe80:::1"))
        assertNull(EndpointHosts.addressKey("1:2:3:4:5:6:7:8:9"))
        assertNull(EndpointHosts.addressKey("10.0.0.256"))
        assertNull(EndpointHosts.addressKey("10.0.0"))
        assertEquals(EndpointHosts.addressKey("10.0.0.2"), EndpointHosts.addressKey("010.0.0.2"))
        assertEquals(EndpointHosts.addressKey("2001:db8::1"), EndpointHosts.addressKey("2001:0db8:0:0:0:0:0:1"))
        assertFalse(EndpointHosts.sameAddress("1::2::3", "1:0:0:0:0:0:2:3"))
        assertTrue(EndpointHosts.sameAddress("receiver.local", "receiver.local"))
        assertFalse(EndpointHosts.sameAddress("receiver.local", "other.local"))
        assertEquals(listOf("10.0.0.2"), EndpointHosts.raceCandidates(listOf("receiver.local", "10.0.0.2", "10.0.0.999")))
    }

    @Test
    fun malformedIpv6NeverEntersRacePlan() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("1::2::3", ":::", "fe80:::1")),
                enabled = true,
                scopeForLinkLocal = { "wlan0" },
            )
        assertFalse(plan.raceable)
        assertEquals("no-candidate", plan.blockedReason)
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun identityComparesOnlyComparableMacNamespaces() {
        assertEquals(
            EndpointCandidateIdentityVerdict.MATCH,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "aa-bb-cc-dd-ee-ff", macAddress = null),
                EndpointCandidateIdentitySource.WIFI,
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.MISMATCH,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "11:22:33:44:55:66", macAddress = "11-22-33-44-55-66"),
                EndpointCandidateIdentitySource.WIFI,
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.UNKNOWN,
            EndpointCandidateIdentity.verdict(
                "5f2c8f8e-4d5a-4f0e-9f4a-123456789abc",
                EndpointCandidateObservedIdentity(deviceId = "AA:BB:CC:DD:EE:FF", macAddress = null),
                EndpointCandidateIdentitySource.UNKNOWN,
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.UNKNOWN,
            EndpointCandidateIdentity.verdict(
                "receiver-placeholder-id",
                EndpointCandidateObservedIdentity(deviceId = "AA:BB:CC:DD:EE:FF", macAddress = null),
                EndpointCandidateIdentitySource.UNKNOWN,
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.UNKNOWN,
            EndpointCandidateIdentity.verdict(
                DeviceIdentity.PLACEHOLDER_MAC,
                EndpointCandidateObservedIdentity(deviceId = "AA:BB:CC:DD:EE:FF", macAddress = null),
                EndpointCandidateIdentitySource.UNKNOWN,
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.UNKNOWN,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "5f2c8f8e-4d5a-4f0e-9f4a-123456789abc", macAddress = null),
                EndpointCandidateIdentitySource.WIFI,
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.UNKNOWN,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "AA:BB:CC:DD:EE:FF", macAddress = null),
                EndpointCandidateIdentitySource.TRANSPORT,
            ),
        )
    }

    @Test
    fun placeholderTransportIdentityCannotMakeExpectedAComparableWifiMac() {
        listOf(
            DeviceIdentity.PLACEHOLDER_MAC,
            "00:00:00:00:00:00",
            "FF:FF:FF:FF:FF:FF",
            "not-a-bluetooth-address",
        ).forEach { transport ->
            val plan =
                EndpointCandidateRacePolicy.plan(
                    endpoint(listOf("10.0.0.2"), peerAddress = transport),
                    enabled = true,
                )
            assertFalse("transport=$transport must not enter race", plan.raceable)
            assertEquals("identity-source-unknown", plan.blockedReason)
            assertTrue(plan.candidates.isEmpty())
        }
    }

    @Test
    fun placeholderExpectedIdentityBlocksRaceAtPlanLevel() {
        listOf(
            DeviceIdentity.PLACEHOLDER_MAC,
            "00:00:00:00:00:00",
            "FF:FF:FF:FF:FF:FF",
        ).forEach { expected ->
            val plan =
                EndpointCandidateRacePolicy.plan(
                    endpoint(listOf("10.0.0.2"), deviceIdentifier = expected),
                    enabled = true,
                )
            assertFalse("expected=$expected must not enter race", plan.raceable)
            assertEquals("identity-unverifiable", plan.blockedReason)
            assertTrue(plan.candidates.isEmpty())
        }
    }

    @Test
    fun missingPeerIdentitySourceKeepsRaceOffAndVerdictUnknown() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("10.0.0.2"), peerAddress = null),
                enabled = true,
            )
        assertFalse(plan.raceable)
        assertEquals("identity-source-unknown", plan.blockedReason)
        assertEquals(
            EndpointCandidateIdentityVerdict.UNKNOWN,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "11:22:33:44:55:66", macAddress = null),
                EndpointCandidateIdentitySource.UNKNOWN,
            ),
        )
    }

    @Test
    fun wifiIdentityNeedsDistinctTransportPeerBeforeMismatchIsAllowed() {
        val plan = EndpointCandidateRacePolicy.plan(endpoint(listOf("10.0.0.2")), enabled = true)
        assertTrue(plan.raceable)
        assertEquals(EndpointCandidateIdentitySource.WIFI, plan.candidates.single().identitySource)
        assertEquals(
            EndpointCandidateIdentityVerdict.MATCH,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "aa-bb-cc-dd-ee-ff", macAddress = null),
                EndpointCandidateIdentitySource.WIFI,
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.MISMATCH,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "11:22:33:44:55:66", macAddress = null),
                EndpointCandidateIdentitySource.WIFI,
            ),
        )
        assertEquals(
            EndpointCandidateIdentityVerdict.UNKNOWN,
            EndpointCandidateIdentity.verdict(
                "AA:BB:CC:DD:EE:FF",
                EndpointCandidateObservedIdentity(deviceId = "11:22:33:44:55:66", macAddress = null),
                EndpointCandidateIdentitySource.TRANSPORT,
            ),
        )
    }

    @Test
    fun iap2DeviceIdentifierCannotAuthorizeHardMismatchExclusion() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(
                    listOf("10.0.0.2", "10.0.0.3"),
                    deviceIdentifierSource = CarPlayDeviceIdentifierSource.IAP2,
                ),
                enabled = true,
            )
        assertFalse(plan.raceable)
        assertEquals("identity-source-unknown", plan.blockedReason)
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun bluetoothPeerIdentityBlocksRaceInsteadOfRejectingFallback() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(
                    listOf("10.0.0.2"),
                    deviceIdentifier = "AA:BB:CC:DD:EE:FF",
                    peerAddress = "AA:BB:CC:DD:EE:FF",
                ),
                enabled = true,
            )
        assertFalse(plan.raceable)
        assertEquals("identity-transport", plan.blockedReason)
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun nonMacIdentityBlocksRaceInsteadOfExcludingCandidates() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("10.0.0.2"), deviceIdentifier = "5f2c8f8e-4d5a-4f0e-9f4a-123456789abc"),
                enabled = true,
            )
        assertFalse(plan.raceable)
        assertEquals("identity-unverifiable", plan.blockedReason)
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun canonicalMacRejectsInvalidForms() {
        assertNull(EndpointCandidateIdentity.canonicalMac(null))
        assertNull(EndpointCandidateIdentity.canonicalMac(""))
        assertNull(EndpointCandidateIdentity.canonicalMac("not-a-mac"))
        assertNull(EndpointCandidateIdentity.canonicalMac("5f2c8f8e-4d5a-4f0e-9f4a-123456789abc"))
        assertNull(EndpointCandidateIdentity.canonicalMac("AA:BB:CC:DD:EE"))
        assertEquals("aabbccddeeff", EndpointCandidateIdentity.canonicalMac("AA:BB:CC:DD:EE:FF"))
        assertEquals("aabbccddeeff", EndpointCandidateIdentity.canonicalMac("aa-bb-cc-dd-ee-ff"))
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
        peerAddress: String? = "11:22:33:44:55:66",
        deviceIdentifierSource: CarPlayDeviceIdentifierSource = CarPlayDeviceIdentifierSource.MDNS,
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
            peerAddress = peerAddress,
            deviceIdentifierSource = deviceIdentifierSource,
        )
}
