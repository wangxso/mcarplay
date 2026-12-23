package com.mcarplay.app.iap2

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CadillacHandoffTest {
    private val second =
        ReceiverProfile.Signals(
            name = "Cadillac",
            manufacturer = "General Motors",
            model = "myCadillac",
            sendIds = setOf(0xaa06, 0x5703),
            receiveIds = setOf(0x4e09, 0x4e0a, 0x4e0b, 0x4e0c, 0x4e0d, 0x4e0e, 0x5702, 0xea00, 0xea01),
        )

    @Test
    fun requiresCompleteIdentificationAndWifi() {
        val first = second.copy(sendIds = null, receiveIds = second.receiveIds.orEmpty() - 0x5702)
        assertFalse(useCadillacWifiHandoff(first, true))
        assertFalse(useCadillacWifiHandoff(second, false))
        assertTrue(useCadillacWifiHandoff(second, true))
    }

    @Test
    fun respectsSessionSupportAndIncompleteLists() {
        assertFalse(useCadillacWifiHandoff(second.copy(sendIds = setOf(0x5703, 0x4301)), true))
        assertFalse(useCadillacWifiHandoff(second.copy(receiveIds = second.receiveIds.orEmpty() + 0x4300), true))
        assertFalse(useCadillacWifiHandoff(second.copy(receiveIds = second.receiveIds.orEmpty() - 0x4e0d), true))
        assertFalse(useCadillacWifiHandoff(second.copy(receiveIds = null), true))
    }

    @Test
    fun doesNotChangeOtherVehicles() {
        assertFalse(useCadillacWifiHandoff(second.copy(manufacturer = "Other"), true))
        assertFalse(useCadillacWifiHandoff(second.copy(model = "Other"), true))
    }
}
