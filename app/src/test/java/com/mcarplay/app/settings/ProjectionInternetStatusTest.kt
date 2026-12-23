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
        assertEquals(R.string.main_internet_phone_car_default_offline, hint(Transport.WIFI, false, true))
        assertEquals(R.string.main_internet_phone_car_default, hint(Transport.WIFI, true, true))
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
    fun autoUsesFrozenShizukuReadinessOrResolvedEffectiveMode() {
        // AUTO + Shizuku ready -> effective PHONE: car default must warn even when validated.
        val phoneOnline =
            ProjectionInternetStatus(InternetNetwork.AUTO, Transport.WIFI, validated = true, carIsDefault = true, shizukuReady = true)
        assertEquals(InternetNetwork.PHONE, phoneOnline.effectiveMode)
        assertEquals(R.string.main_internet_phone_car_default, phoneOnline.hint)
        assertEquals(false, phoneOnline.preferenceMatches)

        val phoneOffline =
            ProjectionInternetStatus(InternetNetwork.AUTO, Transport.WIFI, validated = false, carIsDefault = true, shizukuReady = true)
        assertEquals(R.string.main_internet_phone_car_default_offline, phoneOffline.hint)
        assertEquals(false, phoneOffline.preferenceMatches)

        val phoneCellularOffline =
            ProjectionInternetStatus(InternetNetwork.AUTO, Transport.CELLULAR, validated = false, carIsDefault = false, shizukuReady = true)
        assertEquals(R.string.main_internet_cellular_offline, phoneCellularOffline.hint)

        // AUTO + Shizuku not ready -> effective CAR (Android default WLAN rules).
        val carOnline =
            ProjectionInternetStatus(InternetNetwork.AUTO, Transport.WIFI, validated = true, carIsDefault = true, shizukuReady = false)
        assertEquals(InternetNetwork.CAR, carOnline.effectiveMode)
        assertNull(carOnline.hint)
        assertEquals(true, carOnline.preferenceMatches)

        val carOffline =
            ProjectionInternetStatus(InternetNetwork.AUTO, Transport.WIFI, validated = false, carIsDefault = true, shizukuReady = false)
        assertEquals(R.string.main_internet_car_default_offline, carOffline.hint)
        assertEquals(true, carOffline.preferenceMatches)

        val unknown =
            ProjectionInternetStatus(InternetNetwork.AUTO, Transport.NONE, validated = false, carIsDefault = null, shizukuReady = false)
        assertEquals(R.string.main_internet_default_offline, unknown.hint)
        assertNull(unknown.preferenceMatches)

        // Explicit resolved effective mode is also accepted (callers may pass session snapshot directly).
        val resolvedOverride =
            ProjectionInternetStatus(
                InternetNetwork.AUTO,
                Transport.WIFI,
                validated = true,
                carIsDefault = true,
                shizukuReady = false,
                effectivePreference = InternetNetwork.PHONE,
            )
        assertEquals(R.string.main_internet_phone_car_default, resolvedOverride.hint)
        assertFalse(resolvedOverride.preferenceMatches == true)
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
            ProjectionInternetStatus(
                InternetNetwork.AUTO,
                Transport.CELLULAR,
                true,
                false,
                shizukuReady = true,
            ).logLine(),
        )
        assertEquals(
            "NETWORK: default-route transport=CELLULAR validated=true preference=AUTO matches=false",
            ProjectionInternetStatus(
                InternetNetwork.AUTO,
                Transport.CELLULAR,
                true,
                false,
                shizukuReady = false,
            ).logLine(),
        )
        assertTrue(
            ProjectionInternetStatus(InternetNetwork.PHONE, Transport.CELLULAR, true, false).preferenceMatches == true,
        )
    }

    @Test
    fun phoneModeCarHotspotDefaultExposesActionableState() {
        // issue #312：PHONE 且系统默认仍是车机热点时，界面要能说明原因并提供 WLAN 设置入口。
        assertTrue(ProjectionInternetStatus(InternetNetwork.PHONE, Transport.WIFI, true, true).phoneModeCarHotspotDefault)
        assertTrue(ProjectionInternetStatus(InternetNetwork.PHONE, Transport.WIFI, false, true).phoneModeCarHotspotDefault)
        // 同一状态在 CAR 模式是符合预期的选择，不给“去 WLAN 忘记”提示。
        assertFalse(ProjectionInternetStatus(InternetNetwork.CAR, Transport.WIFI, true, true).phoneModeCarHotspotDefault)
        // AUTO 解析为 CAR（无 Shizuku）时同上；解析为 PHONE 时才提示。
        assertFalse(
            ProjectionInternetStatus(InternetNetwork.AUTO, Transport.WIFI, true, true, shizukuReady = false).phoneModeCarHotspotDefault,
        )
        assertTrue(
            ProjectionInternetStatus(InternetNetwork.AUTO, Transport.WIFI, true, true, shizukuReady = true).phoneModeCarHotspotDefault,
        )
        // 默认路由不是车机热点（蜂窝/未知）时不显示入口。
        assertFalse(ProjectionInternetStatus(InternetNetwork.PHONE, Transport.CELLULAR, true, false).phoneModeCarHotspotDefault)
        assertFalse(ProjectionInternetStatus(InternetNetwork.PHONE, Transport.WIFI, true, null).phoneModeCarHotspotDefault)
    }
}
