package com.mcarplay.app.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TemporaryWifiProtocolTest {
    @Test
    fun roundTripsAllOutcomes() {
        assertEquals(
            TemporaryWifiJoinOutcome.Created(42),
            TemporaryWifiProtocol.parse(TemporaryWifiProtocol.encodeCreated(42)),
        )
        assertEquals(
            TemporaryWifiJoinOutcome.Existing(netId = 7, noInternetAccessExpected = true),
            TemporaryWifiProtocol.parse(TemporaryWifiProtocol.encodeExisting(7, noInternetAccessExpected = true)),
        )
        assertEquals(
            TemporaryWifiJoinOutcome.Existing(netId = 8, noInternetAccessExpected = false),
            TemporaryWifiProtocol.parse(TemporaryWifiProtocol.encodeExisting(8, noInternetAccessExpected = false)),
        )
        assertEquals(
            TemporaryWifiJoinOutcome.Failed("connect_rejected_3"),
            TemporaryWifiProtocol.parse(TemporaryWifiProtocol.encodeFailed("connect_rejected_3")),
        )
        assertEquals(
            TemporaryWifiJoinOutcome.Unavailable("configured_networks_unavailable"),
            TemporaryWifiProtocol.parse(TemporaryWifiProtocol.encodeUnavailable("configured_networks_unavailable")),
        )
        assertEquals(
            TemporaryWifiJoinOutcome.Unavailable("denied"),
            TemporaryWifiProtocol.parse(TemporaryWifiProtocol.encodeDenied()),
        )
    }

    @Test
    fun malformedResponsesFailSafelyWithoutThrowing() {
        assertTrue(TemporaryWifiProtocol.parse(null) is TemporaryWifiJoinOutcome.Unavailable)
        assertTrue(TemporaryWifiProtocol.parse("") is TemporaryWifiJoinOutcome.Unavailable)
        assertTrue(TemporaryWifiProtocol.parse("garbage") is TemporaryWifiJoinOutcome.Unavailable)
        assertTrue(TemporaryWifiProtocol.parse("created:not-a-number") is TemporaryWifiJoinOutcome.Failed)
        assertTrue(TemporaryWifiProtocol.parse("created:-1") is TemporaryWifiJoinOutcome.Failed)
        assertTrue(TemporaryWifiProtocol.parse("existing:7:nie=0") is TemporaryWifiJoinOutcome.Existing)
    }

    @Test
    fun encodedReasonsAreSanitized() {
        val encoded = TemporaryWifiProtocol.encodeFailed("bad reason: with spaces/and:colons")
        assertFalse(encoded.contains(" "))
        val reasonPart = encoded.substringAfterFirst(':') ?: ""
        assertFalse(reasonPart.contains(':'))
        val parsed = TemporaryWifiProtocol.parse(encoded)
        assertTrue(parsed is TemporaryWifiJoinOutcome.Failed)
    }

    @Test
    fun ssidQuoteAndUnquoteRoundTripQuotesBackslashesAndUnicode() {
        val ssids =
            listOf(
                "Car Hotspot",
                "车机 热点",
                "DIRECT-BMW 00001",
                "O'Reilly",
                "quote\"inside",
                "back\\slash",
                "a\"b\\c'd",
            )
        ssids.forEach { ssid ->
            val quoted = TemporaryWifiProtocol.quoteSsid(ssid)
            assertTrue(quoted.startsWith("\"") && quoted.endsWith("\""))
            assertEquals(ssid, TemporaryWifiProtocol.unquoteSsid(quoted))
            assertTrue(TemporaryWifiProtocol.configSsidEquals(quoted, ssid))
            assertFalse(TemporaryWifiProtocol.configSsidEquals(quoted, "$ssid-other"))
        }
        assertEquals("plain", TemporaryWifiProtocol.unquoteSsid("plain"))
        assertEquals(null, TemporaryWifiProtocol.unquoteSsid(null))
        assertEquals(null, TemporaryWifiProtocol.unquoteSsid(""))
    }

    private fun String.substringAfterFirst(delimiter: Char): String? = if (delimiter in this) substring(indexOf(delimiter) + 1) else null

    @Test
    fun suggestionBackedConfigIsNotTreatedAsUserSavedManualConfig() {
        val suggestion =
            ExistingWifiConfigCandidate(
                slotIndex = 0,
                ssid = TemporaryWifiProtocol.quoteSsid("Car Hotspot"),
                netId = 42,
                noInternetAccessExpected = false,
                allowAutojoin = true,
                fromWifiNetworkSuggestion = true,
            )
        val decision = TemporaryWifiProtocol.classifyExistingWifiConfigs("Car Hotspot", listOf(suggestion))
        assertNull("本应用建议条目绝不能冒充用户手动保存配置", decision.userSaved)
        assertEquals(1, decision.ignoredSuggestionBacked)
        assertEquals(0, decision.ignoredSpecifierBacked)
    }

    @Test
    fun specifierBackedConfigIsNotTreatedAsUserSavedManualConfig() {
        val specifier =
            ExistingWifiConfigCandidate(
                slotIndex = 3,
                ssid = "\"Car Hotspot\"",
                netId = 43,
                fromWifiNetworkSpecifier = true,
            )
        val decision = TemporaryWifiProtocol.classifyExistingWifiConfigs("Car Hotspot", listOf(specifier))
        assertNull(decision.userSaved)
        assertEquals(0, decision.ignoredSuggestionBacked)
        assertEquals(1, decision.ignoredSpecifierBacked)
    }

    @Test
    fun genuineUserSavedManualConfigIsStrictlyPreserved() {
        val suggestion =
            ExistingWifiConfigCandidate(
                slotIndex = 0,
                ssid = "\"Car Hotspot\"",
                netId = 42,
                fromWifiNetworkSuggestion = true,
            )
        val manual =
            ExistingWifiConfigCandidate(
                slotIndex = 1,
                ssid = "\"Car Hotspot\"",
                netId = 7,
                noInternetAccessExpected = true,
                allowAutojoin = false,
            )
        val decision = TemporaryWifiProtocol.classifyExistingWifiConfigs("Car Hotspot", listOf(suggestion, manual))
        assertEquals(manual, decision.userSaved)
        assertTrue(decision.userSaved!!.isUserSavedManual)
        assertEquals(1, decision.ignoredSuggestionBacked)
        assertEquals(0, decision.ignoredSpecifierBacked)

        val different = TemporaryWifiProtocol.classifyExistingWifiConfigs("Other Hotspot", listOf(manual))
        assertNull(different.userSaved)
    }

    @Test
    fun preExistingNonSuggestionNetIdCollisionIsNeverOwned() {
        val suggestion =
            ExistingWifiConfigCandidate(
                slotIndex = 0,
                ssid = "\"Car Hotspot\"",
                netId = 42,
                fromWifiNetworkSuggestion = true,
            )
        val manual =
            ExistingWifiConfigCandidate(
                slotIndex = 1,
                ssid = "\"Other\"",
                netId = 7,
            )
        val specifier =
            ExistingWifiConfigCandidate(
                slotIndex = 2,
                ssid = "\"Car Hotspot\"",
                netId = 8,
                fromWifiNetworkSpecifier = true,
            )
        val candidates = listOf(suggestion, manual, specifier)
        val preExisting = TemporaryWifiProtocol.preExistingNonSuggestionNetIds(candidates)
        assertEquals(setOf(7, 8), preExisting)
        assertTrue(
            "addNetworkPrivileged 返回已有非 suggestion netId 时不得登记为新建拥有",
            !TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(7, preExisting),
        )
        assertTrue(!TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(8, preExisting))
        assertTrue(TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(9, preExisting))
        assertTrue(TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(42, preExisting))
        assertTrue(!TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(-1, preExisting))
    }
}
