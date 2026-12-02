package com.mcarplay.app.ui.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class DashboardActivityLaunchTest {
    @Test
    fun everyProjectionLaunchRequestsAnIndependentTaskOnItsOwnDisplay() {
        val token = UUID.fromString("00000000-0000-0000-0000-000000000123")
        val launch = DashboardActivityLaunch(token)
        val component = "com.mcarplay.app/.ui.car.CarDashboardActivity"
        assertEquals(
            "am start --display 327 -f 0x18000000 -n '$component' " +
                "--es ${DashboardActivityLaunch.EXTRA_SESSION} $token",
            launch.command(component, 327),
        )
    }

    @Test
    fun aReusedDisplayIdDoesNotMakeAnOlderLaunchValid() {
        val first = UUID.fromString("00000000-0000-0000-0000-000000000123")
        val second = UUID.fromString("00000000-0000-0000-0000-000000000124")
        val newLaunch = DashboardActivityLaunch(second)
        assertFalse(newLaunch.matches(first.toString()))
        assertFalse(newLaunch.matches(null))
        assertTrue(newLaunch.matches(second.toString()))
    }
}
