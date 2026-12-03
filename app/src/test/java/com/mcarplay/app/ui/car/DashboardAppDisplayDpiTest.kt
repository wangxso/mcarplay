package com.mcarplay.app.ui.car

import org.junit.Assert.assertEquals
import org.junit.Test

class DashboardAppDisplayDpiTest {
    @Test
    fun landscapePaneKeepsMoreLogicalSpaceWithoutIncreasingPixelDimensions() {
        assertEquals(173, dashboardAppDisplayDpi(757, 688, 261))
        assertEquals(191, dashboardAppDisplayDpi(1179, 670, 255))
        assertEquals(294, dashboardAppDisplayDpi(1577, 1030, 392))
        assertEquals(130, dashboardAppDisplayDpi(798, 458, 174))
    }

    @Test
    fun portraitPaneUsesPhoneLogicalDimensions() {
        assertEquals(387, dashboardAppDisplayDpi(872, 1432, 545))
        assertEquals(232, dashboardAppDisplayDpi(523, 1030, 392))
        assertEquals(370, dashboardAppDisplayDpi(834, 1840, 640))
    }

    @Test
    fun densityIsBoundedAndInvalidPaneDimensionsKeepTheDashboardDensity() {
        assertEquals(120, dashboardAppDisplayDpi(400, 200, 255))
        assertEquals(96, dashboardAppDisplayDpi(400, 200, 96))
        assertEquals(640, dashboardAppDisplayDpi(1464, 2320, 640))
        assertEquals(392, dashboardAppDisplayDpi(0, 1030, 392))
        assertEquals(392, dashboardAppDisplayDpi(523, 0, 392))
    }
}
