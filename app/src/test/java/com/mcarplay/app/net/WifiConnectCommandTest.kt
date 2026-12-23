package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `cmd wifi connect-network` 参数拼装的回归保护。
 *
 * 车机热点名/密码来自 0x5703（车机下发），含空格、中文、甚至单引号都可能出现；
 * 拼错一处就是「静默入网失败、退回会弹窗的 specifier」，很难从日志看出原因。
 * 这里把边界钉死，顺带锁住安全类型映射（0=NONE 1=WEP 2=WPA2 3=过渡 4=WPA3）。
 */
class WifiConnectCommandTest {
    @Test
    fun quotesSsidAndPassphraseWithSpaces() {
        val spacedFixture = syntheticWifiFixture("spaces") + " word"
        assertEquals(
            "cmd wifi connect-network 'DIRECT-BMW 12345' wpa2 '$spacedFixture'",
            WifiConnectCommand.build("DIRECT-BMW 12345", spacedFixture, 2),
        )
    }

    @Test
    fun escapesSingleQuotes() {
        // POSIX 写法：先关闭引号、转义单引号、再重开引号。
        val quotedPrefix = syntheticWifiFixture("quote")
        assertEquals(
            "cmd wifi connect-network 'a b' wpa2 '$quotedPrefix'\\''suffix'",
            WifiConnectCommand.build("a b", quotedPrefix + "'suffix", 2),
        )
    }

    @Test
    fun openNetworkHasNoPassphrase() {
        assertEquals(
            "cmd wifi connect-network 'DIRECT-BMW' open",
            WifiConnectCommand.build("DIRECT-BMW", "", 0),
        )
    }

    @Test
    fun secureEmptyPassphraseDoesNotSynthesizeOpen() {
        // 安全类型但没密码是矛盾输入：返回 null，调用方不得把安全网络当开放热点。
        assertEquals(null, WifiConnectCommand.build("DIRECT-BMW", "", 2))
        assertEquals(null, WifiConnectCommand.build("DIRECT-BMW", "", 3))
        assertEquals(null, WifiConnectCommand.build("DIRECT-BMW", "", 4))
    }

    @Test
    fun wpa3OnlyUsesWpa3Keyword() {
        val wpa3Fixture = syntheticWifiFixture("wpa3")
        assertEquals(
            "cmd wifi connect-network 'DIRECT-BMW' wpa3 '$wpa3Fixture'",
            WifiConnectCommand.build("DIRECT-BMW", wpa3Fixture, 4),
        )
    }

    @Test
    fun wpa3TransitionAndWepFallBackToWpa2() {
        // iAP2 3=Transition：AOSP 只有 wpa2/wpa3 两种 PSK 配置，过渡 AP 接受 WPA2-PSK；
        // live identity 对 target=3 同时接受 PSK 与 SAE 关联，不把它误判成换网络。
        // WEP 没有关键字，同样按 wpa2 试一次。
        val transitionFixture = syntheticWifiFixture("transition")
        assertEquals(
            "cmd wifi connect-network 'DIRECT-BMW' wpa2 '$transitionFixture'",
            WifiConnectCommand.build("DIRECT-BMW", transitionFixture, 3),
        )
        assertEquals(
            "cmd wifi connect-network 'DIRECT-BMW' wpa2 '$transitionFixture'",
            WifiConnectCommand.build("DIRECT-BMW", transitionFixture, 1),
        )
    }

    @Test
    fun keepsNonAsciiSsidIntact() {
        val nonAsciiFixture = "密码 " + syntheticWifiFixture("non-ascii")
        assertEquals(
            "cmd wifi connect-network '车机 热点' wpa2 '$nonAsciiFixture'",
            WifiConnectCommand.build("车机 热点", nonAsciiFixture, 2),
        )
    }

    @Test
    fun fenglandaLongHotspotUsesWpa3WhenForcedAndLeavesOtherNamesUntouched() {
        val pass = syntheticWifiFixture("frontlander")
        val longSsid = "Smartphone_connect_1A2B3C"
        assertEquals(
            "cmd wifi connect-network 'Smartphone_connect_1A2B3C' wpa3 '$pass' -r none",
            WifiConnectCommand.build(
                longSsid,
                pass,
                2,
                macRandomization = "none",
                forceWpa3ForLongName = true,
            ),
        )
        assertEquals(
            "cmd wifi connect-network 'Smartphone_connect_1A2B3C' wpa3 '$pass' -r none",
            WifiConnectCommand.build(
                longSsid,
                pass,
                3,
                macRandomization = "none",
                forceWpa3ForLongName = true,
            ),
        )
        // 未开启预设、短名热点、开放热点都必须保持原行为。
        assertEquals(
            "cmd wifi connect-network 'Smartphone_connect_1A2B3C' wpa2 '$pass' -r none",
            WifiConnectCommand.build(longSsid, pass, 2, macRandomization = "none"),
        )
        assertEquals(
            "cmd wifi connect-network 'Smartphone_1A2B3C' wpa2 '$pass' -r none",
            WifiConnectCommand.build("Smartphone_1A2B3C", pass, 2, macRandomization = "none", forceWpa3ForLongName = true),
        )
        assertEquals(
            "cmd wifi connect-network 'Smartphone_connect_1A2B3C' open",
            WifiConnectCommand.build(longSsid, "", 0, forceWpa3ForLongName = true),
        )
    }

    @Test
    fun appendsMacRandomizationFlagWhenRequested() {
        assertEquals(
            "cmd wifi connect-network 'DIRECT-BMW 00001' wpa2 'secret123' -r none",
            WifiConnectCommand.build("DIRECT-BMW 00001", "secret123", 2, macRandomization = "none"),
        )
        assertEquals(null, WifiConnectCommand.build("DIRECT-BMW 00001", "secret123", 2, macRandomization = "none; rm"))
    }

    @Test
    fun appendsDisableAutojoinAndHiddenSsidFlagsOnlyWhenRequested() {
        val pass = syntheticWifiFixture("temp")
        assertEquals(
            "cmd wifi connect-network 'Car Hotspot' wpa2 '$pass' -r none -d",
            WifiConnectCommand.build("Car Hotspot", pass, 2, macRandomization = "none", disableAutojoin = true),
        )
        assertEquals(
            "cmd wifi connect-network 'Car Hotspot' wpa2 '$pass' -r none -h",
            WifiConnectCommand.build("Car Hotspot", pass, 2, macRandomization = "none", hiddenSsid = true),
        )
        assertEquals(
            "cmd wifi connect-network 'Car Hotspot' wpa2 '$pass' -r none -d -h",
            WifiConnectCommand.build(
                "Car Hotspot",
                pass,
                2,
                macRandomization = "none",
                disableAutojoin = true,
                hiddenSsid = true,
            ),
        )
        assertEquals(
            "cmd wifi connect-network 'Car Hotspot' open -d",
            WifiConnectCommand.build("Car Hotspot", "", 0, disableAutojoin = true),
        )
    }

    @Test
    fun flagCombinationsStillQuoteAndRejectUnsafeMacValues() {
        val passBase = syntheticWifiFixture("quoted")
        val escapedPass = passBase + "'\\'' suffix"
        assertEquals(
            "cmd wifi connect-network 'a b' wpa3 '$escapedPass' -d -h",
            WifiConnectCommand.build(
                "a b",
                passBase + "' suffix",
                4,
                disableAutojoin = true,
                hiddenSsid = true,
            ),
        )
        assertEquals(
            null,
            WifiConnectCommand.build(
                "DIRECT-BMW",
                "secret123",
                2,
                macRandomization = "persistent -h; rm -rf /",
                disableAutojoin = true,
                hiddenSsid = true,
            ),
        )
        assertEquals(null, WifiConnectCommand.build("DIRECT-BMW", "", 2, disableAutojoin = true, hiddenSsid = true))
    }

    @Test
    fun effectiveSecurityTypesFollowForcedWpa3PolicyAndKeepStrictFallback() {
        val pass = syntheticWifiFixture("effective")
        val longSsid = "Smartphone_connect_1A2B3C"
        val shortSsid = "Smartphone_1A2B3C"

        assertEquals(setOf(2), WifiConnectCommand.effectiveSecurityTypes(longSsid, pass, 2, false))
        assertEquals(setOf(3, 4), WifiConnectCommand.effectiveSecurityTypes(longSsid, pass, 2, true))
        assertEquals(setOf(3), WifiConnectCommand.effectiveSecurityTypes(longSsid, pass, 3, false))
        assertEquals(setOf(3, 4), WifiConnectCommand.effectiveSecurityTypes(longSsid, pass, 3, true))
        assertEquals(setOf(2), WifiConnectCommand.effectiveSecurityTypes(shortSsid, pass, 2, true))
        assertEquals(setOf(0), WifiConnectCommand.effectiveSecurityTypes(longSsid, "", 0, true))
        assertEquals(emptySet<Int>(), WifiConnectCommand.effectiveSecurityTypes(longSsid, pass, 99, true))

        assertEquals(2, WifiConnectCommand.effectiveSavedSecurityType(longSsid, pass, 2, false))
        assertEquals(4, WifiConnectCommand.effectiveSavedSecurityType(longSsid, pass, 2, true))
        assertEquals(3, WifiConnectCommand.effectiveSavedSecurityType(longSsid, pass, 3, false))
        assertEquals(4, WifiConnectCommand.effectiveSavedSecurityType(longSsid, pass, 3, true))
        assertEquals(2, WifiConnectCommand.effectiveSavedSecurityType(shortSsid, pass, 2, true))
        assertEquals(0, WifiConnectCommand.effectiveSavedSecurityType(longSsid, "", 0, true))

        val saeToken = WifiSavedNetworks.securityCandidates(4).first()
        assertEquals("wpa3-sae", saeToken)
        assertFalse("未强制场景保持 WPA2 对纯 SAE 行的严格拒绝", WifiSavedNetworks.securityMatches(2, saeToken))
        assertTrue(WifiSavedNetworks.securityMatches(4, saeToken))
        assertTrue(WifiSavedNetworks.securityMatches(3, saeToken))
    }

    @Test
    fun raw64HexWpaPskPassesUnquotedAndRemainsShellSafe() {
        val rawHex = "0123456789abcdef".repeat(4)
        assertEquals(
            "cmd wifi connect-network 'Car Hotspot' wpa2 $rawHex -r none -d -h",
            WifiConnectCommand.build(
                "Car Hotspot",
                rawHex,
                2,
                macRandomization = "none",
                disableAutojoin = true,
                hiddenSsid = true,
            ),
        )
        assertEquals(
            "cmd wifi connect-network 'Car Hotspot' wpa2 $rawHex",
            WifiConnectCommand.build("Car Hotspot", rawHex, 3),
        )
    }
}
