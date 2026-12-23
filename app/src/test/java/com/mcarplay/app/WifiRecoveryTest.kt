package com.mcarplay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WifiRecoveryTest {
    private fun begin(
        paired: Boolean = true,
        connected: Boolean = true,
    ) = WifiRecovery.begin("car-a", "DIRECT-CAR", paired, connected, 1_000L)

    private val invite = CtrlInviteEvidence(1_500L, "car-a", "192.0.2.2", "network-a")

    private fun recover(
        evidence: CtrlInviteEvidence<String> = invite,
        target: String = "car-a",
        ssid: String? = "DIRECT-CAR",
        network: String? = "network-a",
        addressNetwork: String? = "network-a",
        now: Long = 2_000L,
    ): String? =
        begin()!!.invitedNetwork(evidence, now, 9_000L, target, ssid, network) { address ->
            if (address == "192.0.2.2") addressNetwork else null
        }

    @Test
    fun savedHotspotCannotReplacePairedVehicleAndBluetoothConnection() {
        assertNotNull(begin())
        assertNull(begin(paired = false))
        assertNull(begin(connected = false))
    }

    @Test
    fun acceptsFreshInvitationForTheSavedVehicleAndHotspot() {
        assertEquals("network-a", recover())
        assertEquals("network-a", recover(ssid = "\"DIRECT-CAR\""))
    }

    @Test
    fun rejectsInvitationsFromBeforeRecoveryOrOutsideTheInvitationWindow() {
        assertNull(recover(invite.copy(receivedAtMillis = 999L)))
        assertNull(recover(now = 10_501L))
        assertNull(recover(now = 1_499L))
    }

    @Test
    fun invitationMustMatchTheCurrentVehicleAndSavedHotspot() {
        assertNull(recover(target = "car-b"))
        assertNull(recover(invite.copy(target = "car-b")))
        assertNull(recover(ssid = "HOME"))
        assertNull(recover(ssid = null))
    }

    @Test
    fun invitationCannotUseAnotherOrLostNetwork() {
        assertNull(recover(network = "network-b"))
        assertNull(recover(network = null))
        assertNull(recover(addressNetwork = "network-b"))
        assertNull(recover(addressNetwork = null))
    }
}
