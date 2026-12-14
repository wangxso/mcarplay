package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InternetRouteTest {
    @Test
    fun keepsValidatedSystemDefaultInsteadOfSwitchingNetworks() {
        val wifi = candidate("home", default = true, validated = true, wifi = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertNull(selectUpdateNetwork(active = wifi.token, bound = null, candidates = listOf(wifi, cell)))
    }

    @Test
    fun avoidsBoundProjectionWifiInFavorOfValidatedCellular() {
        val car = candidate("car", bound = true, default = true, validated = true, wifi = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertEquals(
            "cell",
            selectUpdateNetwork(active = car.token, bound = car.token, candidates = listOf(car, cell)),
        )
    }

    @Test
    fun avoidsBoundUnvalidatedProjectionWifi() {
        val car = candidate("car", bound = true, default = true, wifi = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertEquals(
            "cell",
            selectUpdateNetwork(active = car.token, bound = car.token, candidates = listOf(car, cell)),
        )
    }

    @Test
    fun explicitDefaultIsReturnedWhenProcessIsBoundElsewhere() {
        val car = candidate("car", bound = true, wifi = true)
        val home = candidate("home", default = true, validated = true, wifi = true)
        assertEquals(
            "home",
            selectUpdateNetwork(active = home.token, bound = car.token, candidates = listOf(car, home)),
        )
    }

    @Test
    fun validatedAlternativeBeatsUnvalidatedDefault() {
        val home = candidate("home", default = true, wifi = true)
        val other = candidate("other", validated = true, wifi = true)
        assertEquals("other", selectUpdateNetwork(active = home.token, bound = null, candidates = listOf(home, other)))
    }

    @Test
    fun unvalidatedCellularBeatsUnvalidatedProjectionWifi() {
        val car = candidate("car", bound = true, default = true, wifi = true)
        val cell = candidate("cell", cellular = true)
        assertEquals(
            "cell",
            selectUpdateNetwork(active = car.token, bound = car.token, candidates = listOf(car, cell)),
        )
    }

    @Test
    fun carModeSystemWifiWinsWhenNotProcessBound() {
        val car = candidate("car", default = true, validated = true, wifi = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertNull(selectUpdateNetwork(active = car.token, bound = null, candidates = listOf(car, cell)))
    }

    @Test
    fun validatedVpnDefaultIsPreserved() {
        val vpn = candidate("vpn", default = true, validated = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertNull(selectUpdateNetwork(active = vpn.token, bound = null, candidates = listOf(vpn, cell)))
    }

    @Test
    fun captivePortalIsSkippedEvenWhenValidated() {
        val portal = candidate("portal", default = true, validated = true, captive = true, wifi = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertEquals(
            "cell",
            selectUpdateNetwork(active = portal.token, bound = null, candidates = listOf(portal, cell)),
        )
        assertNull(selectUpdateNetwork(active = portal.token, bound = null, candidates = listOf(portal)))
    }

    @Test
    fun candidateWithoutInternetIsNotSelected() {
        val wifi = candidate("wifi", default = true, internet = false, wifi = true)
        assertNull(selectUpdateNetwork(active = wifi.token, bound = null, candidates = listOf(wifi)))
    }

    @Test
    fun projectionWifiIsSelectedOnlyWhenNothingElseHasInternet() {
        val car = candidate("car", bound = true, validated = true, wifi = true)
        assertEquals("car", selectUpdateNetwork(active = null, bound = null, candidates = listOf(car)))
    }

    @Test
    fun alreadyDefaultProjectionWifiNeedsNoExplicitRoute() {
        val car = candidate("car", bound = true, default = true, validated = true, wifi = true)
        assertNull(selectUpdateNetwork(active = car.token, bound = car.token, candidates = listOf(car)))
    }

    private fun candidate(
        token: String,
        bound: Boolean = false,
        default: Boolean = false,
        internet: Boolean = true,
        validated: Boolean = false,
        captive: Boolean = false,
        cellular: Boolean = false,
        wifi: Boolean = false,
    ): InternetNetworkCandidate<String> =
        InternetNetworkCandidate(
            token = token,
            isBoundProjectionWifi = bound,
            isSystemDefault = default,
            hasInternet = internet,
            isValidated = validated,
            isCaptivePortal = captive,
            isCellular = cellular,
            isWifi = wifi,
        )
}
