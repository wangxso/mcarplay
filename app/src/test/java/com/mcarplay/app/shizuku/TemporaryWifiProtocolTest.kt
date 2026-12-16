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
            TemporaryWifiJoinOutcome.Failed("connect_timeout", cleanupNetId = 55),
            TemporaryWifiProtocol.parse(TemporaryWifiProtocol.encodeFailed("connect_timeout", cleanupNetId = 55)),
        )
        assertEquals(
            TemporaryWifiJoinOutcome.Unavailable("allow_autojoin_unverified", cleanupNetId = 56),
            TemporaryWifiProtocol.parse(
                TemporaryWifiProtocol.encodeUnavailable("allow_autojoin_unverified", cleanupNetId = 56),
            ),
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
        val failedNoCleanup = TemporaryWifiProtocol.parse("failed:reason:net=bad")
        assertTrue(failedNoCleanup is TemporaryWifiJoinOutcome.Failed)
        assertNull((failedNoCleanup as TemporaryWifiJoinOutcome.Failed).cleanupNetId)
    }

    @Test
    fun inputValidationEnforcesNullSsidLengthSecurityAndPassphraseRules() {
        val wpa = CharArray(12) { i -> ('a' + i) }.concatToString()
        val hex64 = "a".repeat(64)
        assertEquals(null, TemporaryWifiProtocol.validateJoinInput("Car", wpa, 2, 36))
        assertEquals(null, TemporaryWifiProtocol.validateJoinInput("Car", wpa, 3, 36))
        assertEquals(null, TemporaryWifiProtocol.validateJoinInput("Car", hex64, 2, 0))
        assertEquals(null, TemporaryWifiProtocol.validateJoinInput("Car", null, 0, 0))
        assertEquals(null, TemporaryWifiProtocol.validateJoinInput("Car", "bad\u0001", 0, 0))
        assertEquals(null, TemporaryWifiProtocol.validateJoinInput("Car", CharArray(10) { i -> ('0' + i) }.concatToString(), 4, 36))

        assertEquals("invalid_ssid", TemporaryWifiProtocol.validateJoinInput(null, wpa, 2, 36))
        assertEquals("invalid_ssid", TemporaryWifiProtocol.validateJoinInput(" ", wpa, 2, 36))
        assertEquals("invalid_ssid", TemporaryWifiProtocol.validateJoinInput("a".repeat(33), wpa, 2, 36))
        assertEquals(null, TemporaryWifiProtocol.validateJoinInput("a".repeat(32), wpa, 2, 36))
        assertEquals("invalid_ssid", TemporaryWifiProtocol.validateJoinInput("车".repeat(11), wpa, 2, 36))

        assertEquals("invalid_passphrase", TemporaryWifiProtocol.validateJoinInput("Car", null, 2, 36))
        assertEquals("invalid_passphrase", TemporaryWifiProtocol.validateJoinInput("Car", "short", 2, 36))
        assertEquals("invalid_passphrase", TemporaryWifiProtocol.validateJoinInput("Car", "a".repeat(63) + "z", 2, 36))
        assertEquals("invalid_passphrase", TemporaryWifiProtocol.validateJoinInput("Car", "g".repeat(64), 2, 36))
        assertEquals("invalid_passphrase", TemporaryWifiProtocol.validateJoinInput("Car", "1234567\u0001", 2, 36))
        assertEquals("invalid_passphrase", TemporaryWifiProtocol.validateJoinInput("Car", "密码密码密码", 2, 36))
        assertEquals("invalid_passphrase", TemporaryWifiProtocol.validateJoinInput("Car", "", 4, 36))
        assertEquals("invalid_passphrase", TemporaryWifiProtocol.validateJoinInput("Car", "a".repeat(64), 4, 36))
        assertEquals("invalid_passphrase", TemporaryWifiProtocol.validateJoinInput("Car", "abc\u0000def", 4, 36))
        assertEquals("unsupported_security", TemporaryWifiProtocol.validateJoinInput("Car", wpa, 1, 36))
        assertEquals("unsupported_security", TemporaryWifiProtocol.validateJoinInput("Car", wpa, 9, 36))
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
        val preExisting = TemporaryWifiProtocol.preExistingNetIds(candidates)
        assertEquals("必须包含全部既有 netId（含 suggestion 42）", setOf(42, 7, 8), preExisting)
        assertEquals(preExisting, TemporaryWifiProtocol.preExistingNonSuggestionNetIds(candidates))
        assertTrue(
            "addNetworkPrivileged 返回已有 suggestion netId 时也不得登记为新建拥有",
            !TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(42, preExisting),
        )
        assertTrue(
            "addNetworkPrivileged 返回已有非 suggestion netId 时不得登记为新建拥有",
            !TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(7, preExisting),
        )
        assertTrue(!TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(8, preExisting))
        assertTrue(TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(9, preExisting))
        assertTrue(!TemporaryWifiProtocol.isNewlyCreatedOwnedNetId(-1, preExisting))
    }

    @Test
    fun forgetResultClassifierDistinguishesServiceRestartFromTrulyUnknownNetId() {
        assertEquals(
            TemporaryWifiForgetOutcome.FORGOTTEN,
            TemporaryWifiProtocol.classifyForgetResult(
                TemporaryWifiProtocol.FORGET_OK,
                creationServiceToken = 100L,
                currentServiceToken = 200L,
            ),
        )
        assertEquals(
            TemporaryWifiForgetOutcome.NOT_OWNED,
            TemporaryWifiProtocol.classifyForgetResult(
                TemporaryWifiProtocol.FORGET_NOT_OWNED,
                creationServiceToken = 100L,
                currentServiceToken = 100L,
            ),
        )
        assertEquals(
            TemporaryWifiForgetOutcome.SERVICE_RESTARTED,
            TemporaryWifiProtocol.classifyForgetResult(
                TemporaryWifiProtocol.FORGET_NOT_OWNED,
                creationServiceToken = 100L,
                currentServiceToken = 200L,
            ),
        )
        assertEquals(
            "缺少创建 token 时无法证明同实例，只能保守判定未验证拒绝",
            TemporaryWifiForgetOutcome.NOT_OWNED_UNVERIFIED,
            TemporaryWifiProtocol.classifyForgetResult(
                TemporaryWifiProtocol.FORGET_NOT_OWNED,
                creationServiceToken = null,
                currentServiceToken = 200L,
            ),
        )
        assertEquals(
            "创建 token 非正同样无法证明同实例",
            TemporaryWifiForgetOutcome.NOT_OWNED_UNVERIFIED,
            TemporaryWifiProtocol.classifyForgetResult(
                TemporaryWifiProtocol.FORGET_NOT_OWNED,
                creationServiceToken = 0L,
                currentServiceToken = 200L,
            ),
        )
        assertEquals(
            "当前 token 不可读时不得判为同实例拒绝",
            TemporaryWifiForgetOutcome.NOT_OWNED_UNVERIFIED,
            TemporaryWifiProtocol.classifyForgetResult(
                TemporaryWifiProtocol.FORGET_NOT_OWNED,
                creationServiceToken = 100L,
                currentServiceToken = 0L,
            ),
        )
        assertEquals(
            TemporaryWifiForgetOutcome.NOT_OWNED_UNVERIFIED,
            TemporaryWifiProtocol.classifyForgetResult(
                TemporaryWifiProtocol.FORGET_NOT_OWNED,
                creationServiceToken = null,
                currentServiceToken = 0L,
            ),
        )
        assertEquals(
            TemporaryWifiForgetOutcome.UNAVAILABLE,
            TemporaryWifiProtocol.classifyForgetResult(
                TemporaryWifiProtocol.FORGET_UNAVAILABLE,
                creationServiceToken = 100L,
                currentServiceToken = 200L,
            ),
        )
    }

    @Test
    fun raw64HexWpaPskIsNotQuotedForWifiConfiguration() {
        val rawHex = "01".repeat(32)
        assertEquals(rawHex, TemporaryWifiProtocol.preSharedKeyForConfiguration(rawHex, 2))
        assertEquals(rawHex, TemporaryWifiProtocol.preSharedKeyForConfiguration(rawHex, 3))
        val regular = CharArray(12) { i -> ('a' + i) }.concatToString()
        assertEquals(TemporaryWifiProtocol.quoteSsid(regular), TemporaryWifiProtocol.preSharedKeyForConfiguration(regular, 2))
        assertEquals(null, TemporaryWifiProtocol.preSharedKeyForConfiguration(null, 0))
        assertEquals(null, TemporaryWifiProtocol.preSharedKeyForConfiguration(regular, 0))
        assertTrue(TemporaryWifiProtocol.isRawWpaPskHex(rawHex, 2))
        assertFalse(TemporaryWifiProtocol.isRawWpaPskHex("z".repeat(64), 2))
        assertFalse(TemporaryWifiProtocol.isRawWpaPskHex(rawHex, 4))
    }

    @Test
    fun unquoteSsidPreservesLeadingTrailingSpacesAsContent() {
        assertEquals("  Padded Car  ", TemporaryWifiProtocol.unquoteSsid("\"  Padded Car  \""))
        assertEquals("  raw-space  ", TemporaryWifiProtocol.unquoteSsid("  raw-space  "))
        assertEquals("plain", TemporaryWifiProtocol.unquoteSsid("plain"))
    }
}
