package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BtCoexGuardTest {
    @Test
    fun classifiesWifiBandsAccurately() {
        assertEquals(BtCoexGuard.WifiBand.BAND_2_4_GHZ, BtCoexGuard.classifyWifiBand(2412))
        assertEquals(BtCoexGuard.WifiBand.BAND_2_4_GHZ, BtCoexGuard.classifyWifiBand(2462))
        assertEquals(BtCoexGuard.WifiBand.BAND_5_GHZ, BtCoexGuard.classifyWifiBand(5180))
        assertEquals(BtCoexGuard.WifiBand.BAND_5_GHZ, BtCoexGuard.classifyWifiBand(5745))
        assertEquals(BtCoexGuard.WifiBand.BAND_6_GHZ, BtCoexGuard.classifyWifiBand(6175))
        assertEquals(BtCoexGuard.WifiBand.UNKNOWN, BtCoexGuard.classifyWifiBand(-1))
        assertEquals(BtCoexGuard.WifiBand.UNKNOWN, BtCoexGuard.classifyWifiBand(0))
    }

    @Test
    fun formatsReadableCoexSummary() {
        val fiveGhz = BtCoexGuard.formatCoexSummary(5180, discoveryCancelled = true)
        assertTrue(fiveGhz.contains("5GHz"))
        assertTrue(fiveGhz.contains("5180MHz"))
        assertTrue(fiveGhz.contains("已停止蓝牙扫描"))

        val twoFourGhz = BtCoexGuard.formatCoexSummary(2437, discoveryCancelled = false)
        assertTrue(twoFourGhz.contains("2.4GHz"))
        assertFalse(twoFourGhz.contains("已停止蓝牙扫描"))
    }
}
