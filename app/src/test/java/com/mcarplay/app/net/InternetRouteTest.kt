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

    @Test
    fun sharedPhonePreferenceSkipsCaptivePortalAndKeepsVpnExit() {
        val portal = candidate("portal", default = true, validated = true, captive = true, wifi = true)
        val vpn = candidate("vpn", validated = true)
        assertEquals(
            "vpn",
            selectInternetNetwork(InternetRoutePreference.PHONE, listOf(portal, vpn)),
        )
        assertEquals(
            "vpn",
            selectInternetNetwork(InternetRoutePreference.CAR, listOf(portal, vpn)),
        )
        assertNull(selectInternetNetwork(InternetRoutePreference.PHONE, listOf(portal)))
        assertNull(selectInternetNetwork(InternetRoutePreference.CAR, listOf(portal)))
    }

    @Test
    fun carPreferencePrefersProjectionWifiButStillSkipsCaptivePortal() {
        val carOnline = candidate("car", bound = true, default = true, validated = true, wifi = true)
        val phoneCell = candidate("cell", validated = true, cellular = true)
        assertEquals("car", selectInternetNetwork(InternetRoutePreference.CAR, listOf(carOnline, phoneCell)))
        assertEquals("cell", selectInternetNetwork(InternetRoutePreference.PHONE, listOf(carOnline, phoneCell)))

        val portal = carOnline.copy(token = "portal", isCaptivePortal = true)
        val otherWifi = candidate("home", validated = true, wifi = true)
        assertEquals("home", selectInternetNetwork(InternetRoutePreference.CAR, listOf(portal, otherWifi)))
    }

    @Test
    fun sharedPhonePreferenceAvoidsProjectionBeforeUnvalidatedExit() {
        val car = candidate("car", bound = true, validated = true, wifi = true)
        val unvalidated = candidate("other", wifi = true)
        assertEquals(
            "other",
            selectInternetNetwork(InternetRoutePreference.PHONE, listOf(car, unvalidated)),
        )
    }

    @Test
    fun sharedPreferenceKeepsDefaultValidatedAndVpnAsUsableExit() {
        val vpn = candidate("vpn", default = true, validated = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertEquals("vpn", selectInternetNetwork(InternetRoutePreference.PHONE, listOf(vpn, cell)))
        assertEquals("vpn", selectInternetNetwork(InternetRoutePreference.CAR, listOf(vpn, cell)))
        val onlyUnvalidated = candidate("unvalidated", wifi = true)
        assertEquals(
            "unvalidated",
            selectInternetNetwork(InternetRoutePreference.PHONE, listOf(onlyUnvalidated)),
        )
        assertEquals(
            "unvalidated",
            selectInternetNetwork(InternetRoutePreference.CAR, listOf(onlyUnvalidated.copy(isBoundProjectionWifi = true))),
        )
        assertNull(
            selectInternetNetwork(
                InternetRoutePreference.PHONE,
                listOf(onlyUnvalidated.copy(hasInternet = false)),
            ),
        )
        assertNull(
            selectInternetNetwork(
                InternetRoutePreference.CAR,
                listOf(onlyUnvalidated.copy(hasInternet = false)),
            ),
        )
    }

    @Test
    fun projectionWifiBindingRequiresWifiAndExactBoundNetwork() {
        assertEquals(true, isProjectionWifiBinding("car", "car", isWifi = true))
        assertEquals(false, isProjectionWifiBinding("car", null, isWifi = true))
        assertEquals(false, isProjectionWifiBinding("car", "other", isWifi = true))
        assertEquals(false, isProjectionWifiBinding("cell", "cell", isWifi = false))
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
