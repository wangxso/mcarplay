package com.mcarplay.app.net

import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiIdentityTest {
    @Test
    fun accessoryChannelUsesItsWifiFrequency() {
        assertEquals(2462, WifiIdentity.frequencyForChannel(11))
        assertEquals(2484, WifiIdentity.frequencyForChannel(14))
        assertEquals(5180, WifiIdentity.frequencyForChannel(36))
        assertEquals(5785, WifiIdentity.frequencyForChannel(157))
        assertNull(WifiIdentity.frequencyForChannel(0))
    }

    @Test
    fun channelMapsToTheBandConstraint() {
        assertEquals(ScanResult.WIFI_BAND_24_GHZ, WifiIdentity.bandForChannel(1))
        assertEquals(ScanResult.WIFI_BAND_24_GHZ, WifiIdentity.bandForChannel(11))
        assertEquals(ScanResult.WIFI_BAND_24_GHZ, WifiIdentity.bandForChannel(14))
        assertEquals(ScanResult.WIFI_BAND_5_GHZ, WifiIdentity.bandForChannel(36))
        assertEquals(ScanResult.WIFI_BAND_5_GHZ, WifiIdentity.bandForChannel(157))
        assertNull(WifiIdentity.bandForChannel(0))
        assertNull(WifiIdentity.bandForChannel(15))
        assertNull(WifiIdentity.bandForChannel(180))
    }

    @Test
    fun iAP2SecurityMapsToScanSecurityIncludingOpenAndWep() {
        assertEquals(WifiInfo.SECURITY_TYPE_OPEN, WifiIdentity.scanSecurityFor(0))
        assertEquals(WifiInfo.SECURITY_TYPE_WEP, WifiIdentity.scanSecurityFor(1))
        assertEquals(WifiInfo.SECURITY_TYPE_PSK, WifiIdentity.scanSecurityFor(2))
        assertEquals(WifiInfo.SECURITY_TYPE_PSK, WifiIdentity.scanSecurityFor(3))
        assertEquals(WifiInfo.SECURITY_TYPE_SAE, WifiIdentity.scanSecurityFor(4))
        assertNull(WifiIdentity.scanSecurityFor(9))
    }

    @Test
    fun quotedSsidMatchesLiveWifiValue() {
        assertTrue(WifiIdentity.matches("TEST_5G", "\"TEST_5G\""))
        assertTrue(WifiIdentity.matches("\"TEST_5G\"", "\"TEST_5G\""))
    }

    @Test
    fun differentOrRedactedSsidNeverMatches() {
        assertFalse(WifiIdentity.matches("TEST_5G", "\"TEST_2G\""))
        assertFalse(WifiIdentity.matches("TEST_5G", "<unknown ssid>"))
        assertFalse(WifiIdentity.matches("TEST_5G", "0x"))
        assertFalse(WifiIdentity.matches("TEST_5G", "0x0"))
        assertFalse(WifiIdentity.matches("TEST_5G", null))
        assertFalse(WifiIdentity.matches(null, "\"TEST_5G\""))
    }

    @Test
    fun unavailableSsidIsNotReturnedAsAValue() {
        assertNull(WifiIdentity.normalizeSsid(null))
        assertNull(WifiIdentity.normalizeSsid(""))
        assertNull(WifiIdentity.normalizeSsid("<unknown ssid>"))
    }
}
