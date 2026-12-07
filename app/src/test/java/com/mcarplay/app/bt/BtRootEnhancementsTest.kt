package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtRootEnhancementsTest {
    @Test
    fun parsesAndRedactsDumpsysSummary() {
        val raw =
            """
            enabled: true
            state: ON
            address: 12:34:56:78:9A:BC
            name: TestCarHU
            HeadsetService:
              mStateMachine: connected
            A2dpService:
              active: 12:34:56:78:9A:BC
            ScanClient id=1
            ScanClient id=2
            UUID: 00000000-deca-fade-deca-deafdecacaff
            UUID: 93200a65-fdcf-472c-b1a8-8db8a48de8ea
            """.trimIndent()

        val summary = BtRootEnhancements.parseDumpsysSummary(raw)
        assertTrue(summary.contains("enabled: true"))
        assertTrue(summary.contains("state: ON"))
        assertTrue(summary.contains("scanClients=2"))
        assertTrue(summary.contains("HFP=true A2DP=true"))
        assertTrue(summary.contains("iAP2UUID=true leCarPlay=true"))
        assertFalse(summary.contains("12:34:56:78:9A:BC"))
    }

    @Test
    fun handlesBlankDumpsysAndSanitizesInputs() {
        assertEquals("空输出", BtRootEnhancements.parseDumpsysSummary("   "))
        assertEquals("1", BtRootEnhancements.sanitizeSettingValue("1\n"))
        assertEquals("0", BtRootEnhancements.sanitizeSettingValue("invalid; rm -rf"))
        assertEquals("AA:BB:CC:DD:EE:FF", BtRootEnhancements.sanitizeMacAddress("aa:bb:cc:dd:ee:ff"))
        assertNull(BtRootEnhancements.sanitizeMacAddress("AA:BB:CC;id"))
    }
}
