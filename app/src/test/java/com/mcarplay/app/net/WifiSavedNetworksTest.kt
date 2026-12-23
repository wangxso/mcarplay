package com.mcarplay.app.net

import com.mcarplay.app.iap2.WifiNetworkIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `cmd wifi list-networks` 解析：只用于「询问用户是否清除」，
 * 判错会误删用户网络，因此边界必须锁死。
 */
class WifiSavedNetworksTest {
    /** 真机（荣耀 Android 17）实测输出：空格对齐、无制表符。 */
    private val realOutput =
        """
        Network Id      SSID                         Security type
        0            2-502                            wpa2-psk
        0            2-502                            wpa3-sae^
        1            李志华的iPhone                    wpa3-sae
        2            Weimob_office                    open
        2            Weimob_office                    owe 
        3            Audi_MMI_9310_5GHz               wpa2-psk
        """.trimIndent()

    @Test
    fun findsExactMatchIgnoringOtherNetworks() {
        assertEquals(listOf(3), WifiSavedNetworks.idsOf(realOutput, "Audi_MMI_9310_5GHz"))
    }

    @Test
    fun dedupesMultipleSecurityRowsForSameNetwork() {
        // 同一 netId 可能有 wpa2/wpa3 两行
        assertEquals(listOf(0), WifiSavedNetworks.idsOf(realOutput, "2-502"))
    }

    @Test
    fun handlesSsidWithSpacesAndNonAscii() {
        // SSID 中间的空白被重组为单个空格
        assertEquals(listOf(2), WifiSavedNetworks.idsOf(realOutput, "Weimob_office"))
        assertEquals(listOf(1), WifiSavedNetworks.idsOf(realOutput, "李志华的iPhone"))
    }

    @Test
    fun noMatchReturnsEmpty() {
        // 不存在的 SSID 绝不能被近似匹配到（否则就是误删别人的网络）
        assertEquals(emptyList<Int>(), WifiSavedNetworks.idsOf(realOutput, "Audi_MMI_9310"))
        assertEquals(emptyList<Int>(), WifiSavedNetworks.idsOf(realOutput, "Redmi K40"))
        assertEquals(emptyList<Int>(), WifiSavedNetworks.idsOf(realOutput, ""))
    }

    @Test
    fun headerOnlyOrEmptyOutputIsSafe() {
        assertEquals(emptyList<Int>(), WifiSavedNetworks.idsOf("Network Id SSID Security type", "X"))
        assertEquals(emptyList<Int>(), WifiSavedNetworks.idsOf("", "X"))
    }

    @Test
    fun skipsMalformedRows() {
        val messy =
            """
            Network Id      SSID                         Security type
            notanumber   Foo                          wpa2-psk
            7            OnlyTwoColumns
            8            Bar                          wpa2-psk
            """.trimIndent()
        assertEquals(listOf(8), WifiSavedNetworks.idsOf(messy, "Bar"))
    }

    @Test
    fun securityCandidatesCoverSupportedIap2TypesAndMatchParser() {
        assertEquals(setOf("open"), WifiSavedNetworks.securityCandidates(0))
        assertTrue(WifiSavedNetworks.securityCandidates(2).contains("wpa2-psk"))
        assertTrue(WifiSavedNetworks.securityCandidates(3).contains("wpa3-sae"))
        assertTrue(WifiSavedNetworks.securityCandidates(3).contains("wpa2-psk"))
        assertEquals(setOf("wpa3-sae"), WifiSavedNetworks.securityCandidates(4))
        assertTrue(WifiSavedNetworks.securityCandidates(99).isEmpty())
        for (type in 0..4) {
            for (candidate in WifiSavedNetworks.securityCandidates(type)) {
                assertTrue(
                    "candidate=$candidate 必须被 securityMatches($type) 接受",
                    WifiSavedNetworks.securityMatches(type, candidate),
                )
            }
        }
    }

    @Test
    fun android17SecuritySuffixesAreNormalizedForMatchingAndOwnership() {
        assertEquals("wpa2-psk", WifiSavedNetworks.normalizeSecurityToken(" WPA2-PSK^ "))
        assertEquals("open", WifiSavedNetworks.normalizeSecurityToken("OPEN^"))
        assertTrue(WifiSavedNetworks.securityMatches(2, "WPA2-PSK^"))
        val saeCandidate = WifiSavedNetworks.securityCandidates(4).first()
        assertTrue(WifiSavedNetworks.securityMatches(4, saeCandidate.uppercase() + "^"))

        val android17 =
            """
            Network Id      SSID                         Security type
            9              CarHotspot                   WPA2-PSK^
            10             CarHotspot5G                 ${saeCandidate.uppercase()}^
            """.trimIndent()
        val rows = WifiSavedNetworks.networks(android17)
        assertEquals(listOf("wpa2-psk", saeCandidate), rows.map { it.security })
        assertEquals(listOf(9), WifiSavedNetworks.idsOf(android17, "CarHotspot"))

        val registry = WifiOwnedNetworks()
        registry.recordTemporary(9, "CarHotspot", WifiSavedNetworks.securityCandidates(2))
        registry.recordTemporary(10, "CarHotspot5G", WifiSavedNetworks.securityCandidates(4))
        assertEquals(setOf(9, 10), registry.presentOwnedIds(rows))
        assertEquals(
            setOf(9, 10),
            registry.presentOwnedIds(
                listOf(
                    SavedWifiNetwork(9, "CarHotspot", "WPA2-PSK^"),
                    SavedWifiNetwork(10, "CarHotspot5G", saeCandidate.uppercase() + "^"),
                ),
            ),
        )
        assertTrue(registry.stillOwned(9, listOf(SavedWifiNetwork(9, "CarHotspot", "WPA2-PSK^"))))
    }

    @Test
    fun hyperOsWpa2Wpa3DualRowsMatchWpa2AndSurviveOwnershipCleanup() {
        val saeToken = WifiSavedNetworks.securityCandidates(4).first()
        assertTrue(
            "带 ^ 过渡标记的 WPA3 token 与 WPA2 兼容",
            WifiSavedNetworks.securityMatches(2, saeToken.uppercase() + "^"),
        )
        assertFalse(
            "无过渡标记的纯 WPA3 token 仍不得匹配 WPA2（防误删负例）",
            WifiSavedNetworks.securityMatches(2, saeToken),
        )

        val dualRows =
            """
            Network Id      SSID                         Security type
            86             CarHotspot                    wpa2-psk
            86             CarHotspot                    ${saeToken.uppercase()}^
            """.trimIndent()
        val rows = WifiSavedNetworks.networks(dualRows)
        assertEquals(listOf("wpa2-psk", saeToken), rows.map { it.security })

        val registry = WifiOwnedNetworks()
        registry.recordTemporary(86, "CarHotspot", WifiSavedNetworks.securityCandidates(2))
        assertEquals(
            "同 netId 多一行 WPA2/WPA3 过渡 token 不得丢弃所有权",
            setOf(86),
            registry.presentOwnedIds(rows),
        )
        assertTrue(registry.stillOwned(86, rows))
    }

    @Test
    fun pruningOrForgettingTemporaryEntriesReleasesTrackingCallback() {
        val released = ArrayList<Int>()
        val registry = WifiOwnedNetworks { netId -> released += netId }
        registry.recordTemporary(90, "CarHotspot", setOf("wpa2-psk"), source = TemporaryWifiOwnershipSource.SERVICE)
        assertEquals(emptySet<Int>(), registry.presentOwnedIds(emptyList()))
        assertEquals("presentOwnedIds 因条目不存在 prune 时释放临时 token", listOf(90), released)

        registry.recordTemporary(91, "CarHotspot", setOf("wpa2-psk"), source = TemporaryWifiOwnershipSource.CMD)
        assertEquals(
            emptySet<Int>(),
            registry.presentOwnedIds(listOf(SavedWifiNetwork(91, "CarHotspot", "open"))),
        )
        assertEquals("presentOwnedIds 因 security 变化 prune 时释放临时 token", listOf(90, 91), released)

        registry.recordTemporary(92, "CarHotspot", setOf("wpa2-psk"), source = TemporaryWifiOwnershipSource.SERVICE)
        assertEquals(emptySet<Int>(), registry.ownedIds("binding", "CarHotspot", emptyList()))
        assertEquals("ownedIds prune 时释放临时 token", listOf(90, 91, 92), released)

        registry.recordTemporary(93, "CarHotspot", setOf("wpa2-psk"), source = TemporaryWifiOwnershipSource.SERVICE)
        val identity =
            WifiNetworkIdentity(
                targetBinding = "binding",
                ssid = "CarHotspot",
                securityType = 2,
                channel = 36,
                credentialDigest = null,
                endpointFingerprint = null,
            )
        assertTrue(registry.staleFor(identity, emptyList()).isEmpty())
        assertEquals("staleFor prune 时释放临时 token", listOf(90, 91, 92, 93), released)

        registry.recordTemporary(94, "CarHotspot", setOf("wpa2-psk"), source = TemporaryWifiOwnershipSource.SERVICE)
        registry.forget(94)
        registry.forget(94)
        assertEquals("forget 释放一次且幂等", listOf(90, 91, 92, 93, 94), released)

        registry.recordTemporary(95, "CarHotspot", setOf("wpa2-psk"), source = TemporaryWifiOwnershipSource.SERVICE)
        registry.clear()
        assertEquals("clear 释放剩余临时 token", listOf(90, 91, 92, 93, 94, 95), released)

        registry.recordTemporary(96, "CarHotspot", setOf("wpa2-psk"), source = TemporaryWifiOwnershipSource.SERVICE)
        registry.record(96, identity, setOf("wpa2-psk"))
        assertEquals("普通登记覆盖临时条目时释放旧 token 跟踪", listOf(90, 91, 92, 93, 94, 95, 96), released)
    }

    @Test
    fun sessionEndRegistrationIsBindingLessButScopedToItsOwnNetIdAndSecurity() {
        // issue #312 的 G0 负例：普通 connect-network 兜底没有车机 binding，仍须能在会话末按
        // netId 清理本应用新建的配置；用户保存的其它 netId/SSID、security 已变化的行不得被误删。
        val registry = WifiOwnedNetworks()
        registry.recordSessionEnd(21, "CarHotspot", setOf("wpa2-psk"))
        assertTrue("无 binding 的会话末登记也必须可清理", registry.hasSessionEndCleanup())

        val unchanged =
            listOf(
                SavedWifiNetwork(21, "CarHotspot", "WPA2-PSK^"),
                SavedWifiNetwork(5, "HomeWiFi", "wpa2-psk"),
            )
        assertEquals(setOf(21), registry.presentOwnedIds(unchanged))
        assertTrue(registry.stillOwned(21, unchanged))
        assertFalse("其它 SSID/用户保存网络不在所有权内", registry.stillOwned(5, unchanged))
        assertEquals(
            "无 binding 的会话末登记不走 ownedIds（那是按接收端身份的通道）",
            emptySet<Int>(),
            registry.ownedIds("other-receiver", "CarHotspot", unchanged),
        )

        val securityChanged = listOf(SavedWifiNetwork(21, "CarHotspot", "open"))
        assertEquals("security 变化视为用户编辑，不得清理", emptySet<Int>(), registry.presentOwnedIds(securityChanged))

        // 非法输入一律不登记：不会被当成可删除的用户配置。
        registry.recordSessionEnd(-1, "CarHotspot", setOf("wpa2-psk"))
        registry.recordSessionEnd(22, "", setOf("wpa2-psk"))
        registry.recordSessionEnd(23, "CarHotspot", emptySet())
        assertFalse(registry.hasSessionEndCleanup())
    }

    @Test
    fun temporaryOwnershipRemembersCmdVersusServiceSource() {
        val registry = WifiOwnedNetworks()
        registry.recordTemporary(11, "CarHotspot", setOf("wpa2-psk"), source = TemporaryWifiOwnershipSource.CMD)
        registry.recordTemporary(12, "CarHotspot", setOf("wpa2-psk"), source = TemporaryWifiOwnershipSource.SERVICE)

        assertEquals(TemporaryWifiOwnershipSource.CMD, registry.temporarySource(11))
        assertEquals(TemporaryWifiOwnershipSource.SERVICE, registry.temporarySource(12))
        assertFalse(registry.preferServiceForget(11))
        assertTrue(registry.preferServiceForget(12))
        assertEquals(null, registry.temporarySource(99))
    }
}
