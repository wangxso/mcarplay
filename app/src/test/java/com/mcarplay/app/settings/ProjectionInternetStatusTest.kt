package com.mcarplay.app.settings

import com.mcarplay.app.R
import com.mcarplay.app.settings.ProjectionInternetStatus.Transport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionInternetStatusTest {
    @Test
    fun phoneModeDistinguishesCarHotspotFromUnavailableCellular() {
        fun hint(
            transport: Transport,
            validated: Boolean,
            carIsDefault: Boolean?,
        ) = ProjectionInternetStatus(InternetNetwork.PHONE, transport, validated, carIsDefault).hint
        assertEquals(R.string.main_internet_car_default_offline, hint(Transport.WIFI, false, true))
        assertEquals(R.string.main_internet_car_default, hint(Transport.WIFI, true, true))
        assertEquals(R.string.main_internet_cellular_offline, hint(Transport.CELLULAR, false, false))
        assertEquals(R.string.main_internet_default_offline, hint(Transport.NONE, false, null))
        assertNull(hint(Transport.CELLULAR, true, false))
        assertNull(hint(Transport.WIFI, true, null))
    }

    @Test
    fun carModeOnlyReportsMismatchWhenKnownAndHealthyRouteIsQuiet() {
        fun hint(
            transport: Transport,
            validated: Boolean,
            carIsDefault: Boolean?,
        ) = ProjectionInternetStatus(InternetNetwork.CAR, transport, validated, carIsDefault).hint
        assertNull(hint(Transport.WIFI, true, true))
        assertNull(hint(Transport.WIFI, true, null))
        assertEquals(R.string.main_internet_car_default_offline, hint(Transport.WIFI, false, true))
        assertEquals(R.string.main_internet_car_using_cellular, hint(Transport.CELLULAR, true, false))
        assertEquals(R.string.main_internet_car_other_route, hint(Transport.WIFI, true, false))
    }

    @Test
    fun autoModeIsQuietWhenValidatedAndOnlyWarnsMildlyForOfflineCarDefault() {
        fun status(
            transport: Transport,
            validated: Boolean,
            carIsDefault: Boolean?,
        ) = ProjectionInternetStatus(InternetNetwork.AUTO, transport, validated, carIsDefault)

        val cellular = status(Transport.CELLULAR, validated = true, carIsDefault = false)
        assertNull("validated cellular must not raise a false alarm under AUTO", cellular.hint)
        assertTrue(cellular.preferenceMatches == true)

        val carOnline = status(Transport.WIFI, validated = true, carIsDefault = true)
        assertNull("validated car Wi-Fi must be quiet under AUTO", carOnline.hint)
        assertTrue(carOnline.preferenceMatches == true)

        val carOffline = status(Transport.WIFI, validated = false, carIsDefault = true)
        assertEquals(R.string.main_internet_auto_car_default_offline, carOffline.hint)
        assertFalse(carOffline.preferenceMatches == true)
        assertEquals(false, carOffline.preferenceMatches)

        val cellularOffline = status(Transport.CELLULAR, validated = false, carIsDefault = false)
        assertEquals(R.string.main_internet_cellular_offline, cellularOffline.hint)
        assertNull(cellularOffline.preferenceMatches)

        val unknown = status(Transport.NONE, validated = false, carIsDefault = null)
        assertEquals(R.string.main_internet_default_offline, unknown.hint)
        assertNull(unknown.preferenceMatches)
    }

    @Test
    fun summaryOnlyExposesEnumsAndBooleanFlags() {
        assertEquals(
            "NETWORK: default-route transport=WIFI validated=true preference=PHONE matches=unknown",
            ProjectionInternetStatus(InternetNetwork.PHONE, Transport.WIFI, true, null).logLine(),
        )
        assertEquals(
            "NETWORK: default-route transport=CELLULAR validated=true preference=PHONE matches=true",
            ProjectionInternetStatus(InternetNetwork.PHONE, Transport.CELLULAR, true, false).logLine(),
        )
        assertEquals(
            "NETWORK: default-route transport=CELLULAR validated=true preference=AUTO matches=true",
            ProjectionInternetStatus(InternetNetwork.AUTO, Transport.CELLULAR, true, false).logLine(),
        )
    }
}
