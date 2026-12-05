package com.mcarplay.app.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarWithThemeSupportTest {
    @Test
    fun onlyVersionsWithTheThemeReceiverAreReportedAsSupported() {
        assertNull(CarWithThemeSupport.supports(null))
        assertEquals(false, CarWithThemeSupport.supports(103_004_001L))
        assertEquals(true, CarWithThemeSupport.supports(103_005_000L))
        assertEquals(true, CarWithThemeSupport.supports(104_000_023L))
    }
}
