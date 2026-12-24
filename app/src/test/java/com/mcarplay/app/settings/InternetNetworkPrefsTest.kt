package com.mcarplay.app.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetNetworkPrefsTest {
    @Test
    fun missingOrUnknownValueDefaultsToPhone() {
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.DEFAULT)
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.parse(null))
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.parse(""))
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.parse("unexpected"))
    }

    @Test
    fun parsesStoredValuesIncludingExplicitAutoAndLegacyPhoneAndCar() {
        assertEquals(InternetNetwork.AUTO, InternetNetworkPrefs.parse("auto"))
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.parse("phone"))
        assertEquals(InternetNetwork.CAR, InternetNetworkPrefs.parse("car"))
    }

    @Test
    fun effectiveResolvesAutoFromShizukuAndKeepsExplicitChoicesLocked() {
        assertEquals(InternetNetwork.PHONE, InternetNetworkPolicy.effective(InternetNetwork.AUTO, shizukuReady = true))
        assertEquals(InternetNetwork.CAR, InternetNetworkPolicy.effective(InternetNetwork.AUTO, shizukuReady = false))
        assertEquals(InternetNetwork.PHONE, InternetNetworkPolicy.effective(InternetNetwork.PHONE, shizukuReady = true))
        assertEquals(InternetNetwork.PHONE, InternetNetworkPolicy.effective(InternetNetwork.PHONE, shizukuReady = false))
        assertEquals(InternetNetwork.CAR, InternetNetworkPolicy.effective(InternetNetwork.CAR, shizukuReady = true))
        assertEquals(InternetNetwork.CAR, InternetNetworkPolicy.effective(InternetNetwork.CAR, shizukuReady = false))
    }

    @Test
    fun systemWifiRequiresResolvedCarModeAndShizuku() {
        assertTrue(InternetNetworkPolicy.useSystemWifi(InternetNetwork.CAR, shizukuReady = true))
        assertFalse(InternetNetworkPolicy.useSystemWifi(InternetNetwork.CAR, shizukuReady = false))
        assertFalse(InternetNetworkPolicy.useSystemWifi(InternetNetwork.PHONE, shizukuReady = true))
        assertFalse(InternetNetworkPolicy.useSystemWifi(InternetNetwork.PHONE, shizukuReady = false))
        assertFalse(InternetNetworkPolicy.useSystemWifi(InternetNetwork.AUTO, shizukuReady = true))
        assertFalse(InternetNetworkPolicy.useSystemWifi(InternetNetwork.AUTO, shizukuReady = false))
    }

    @Test
    fun existingSystemWifiAndFallbackFollowResolvedMode() {
        assertFalse(InternetNetworkPolicy.allowExistingSystemWifi(InternetNetwork.PHONE, shizukuReady = true))
        assertFalse(InternetNetworkPolicy.allowExistingSystemWifi(InternetNetwork.PHONE, shizukuReady = false))
        assertTrue(InternetNetworkPolicy.allowExistingSystemWifi(InternetNetwork.CAR, shizukuReady = true))
        assertTrue(InternetNetworkPolicy.allowExistingSystemWifi(InternetNetwork.CAR, shizukuReady = false))
        assertFalse(
            "AUTO + Shizuku resolves to PHONE",
            InternetNetworkPolicy.allowExistingSystemWifi(InternetNetwork.AUTO, shizukuReady = true),
        )
        assertTrue(
            "AUTO without Shizuku follows system default rules",
            InternetNetworkPolicy.allowExistingSystemWifi(InternetNetwork.AUTO, shizukuReady = false),
        )

        assertFalse(InternetNetworkPolicy.allowSystemFallback(InternetNetwork.PHONE, shizukuReady = true))
        assertFalse(InternetNetworkPolicy.allowSystemFallback(InternetNetwork.PHONE, shizukuReady = false))
        assertTrue(InternetNetworkPolicy.allowSystemFallback(InternetNetwork.CAR, shizukuReady = true))
        assertFalse(InternetNetworkPolicy.allowSystemFallback(InternetNetwork.CAR, shizukuReady = false))
        assertFalse(InternetNetworkPolicy.allowSystemFallback(InternetNetwork.AUTO, shizukuReady = true))
        assertFalse(InternetNetworkPolicy.allowSystemFallback(InternetNetwork.AUTO, shizukuReady = false))
    }

    @Test
    fun temporarySilentWifiCoversAutoWithShizukuAndExplicitPhone() {
        assertFalse(InternetNetworkPolicy.useTemporarySilentWifi(InternetNetwork.PHONE, shizukuReady = true, experimentEnabled = false))
        assertFalse(InternetNetworkPolicy.useTemporarySilentWifi(InternetNetwork.PHONE, shizukuReady = false, experimentEnabled = true))
        assertFalse(InternetNetworkPolicy.useTemporarySilentWifi(InternetNetwork.CAR, shizukuReady = true, experimentEnabled = true))
        assertTrue(InternetNetworkPolicy.useTemporarySilentWifi(InternetNetwork.PHONE, shizukuReady = true, experimentEnabled = true))
        assertTrue(InternetNetworkPolicy.useTemporarySilentWifi(InternetNetwork.AUTO, shizukuReady = true, experimentEnabled = true))
        assertFalse(InternetNetworkPolicy.useTemporarySilentWifi(InternetNetwork.AUTO, shizukuReady = true, experimentEnabled = false))
        assertFalse(InternetNetworkPolicy.useTemporarySilentWifi(InternetNetwork.AUTO, shizukuReady = false, experimentEnabled = true))
    }

    @Test
    fun phoneSpecifierFirstOnlyAppliesToResolvedPhoneModeWithSwitchOn() {
        // 生产侧传入的是已解析的冻结模式：AUTO 已解析为 PHONE/CAR，这里按解析后的值断言。
        assertFalse(InternetNetworkPolicy.usePhoneSpecifierFirst(InternetNetwork.PHONE, specifierEnabled = false))
        assertTrue(InternetNetworkPolicy.usePhoneSpecifierFirst(InternetNetwork.PHONE, specifierEnabled = true))
        assertFalse(InternetNetworkPolicy.usePhoneSpecifierFirst(InternetNetwork.CAR, specifierEnabled = true))
        assertFalse(InternetNetworkPolicy.usePhoneSpecifierFirst(InternetNetwork.CAR, specifierEnabled = false))
    }
}
