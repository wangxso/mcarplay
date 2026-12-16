package com.mcarplay.app.ui.car

import android.graphics.Canvas
import android.os.Looper
import android.view.View
import com.mcarplay.app.audio.AudioSpectrumState
import com.mcarplay.app.settings.InternetNetwork
import com.mcarplay.app.settings.InternetNetworkPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class DashboardCenterWidgetsTest {
    @Test
    fun centerWidgetCatalogCyclesAndFallsBackToWeather() {
        assertEquals(
            listOf(DashboardCenterWidget.WEATHER, DashboardCenterWidget.DRIVING, DashboardCenterWidget.SPECTRUM),
            DashboardCenterWidget.entries,
        )
        assertEquals(DashboardCenterWidget.WEATHER, DashboardCenterWidget.fromId(null))
        assertEquals(DashboardCenterWidget.WEATHER, DashboardCenterWidget.fromId("unknown"))
        DashboardCenterWidget.entries.forEach { widget ->
            assertEquals(widget, DashboardCenterWidget.fromId(widget.id))
        }

        assertEquals(DashboardCenterWidget.DRIVING, DashboardCenterWidget.WEATHER.next())
        assertEquals(DashboardCenterWidget.SPECTRUM, DashboardCenterWidget.DRIVING.next())
        assertEquals(DashboardCenterWidget.WEATHER, DashboardCenterWidget.SPECTRUM.next())
    }

    @Test
    fun openMeteoParserAndWmoCodeMappingHandleValidAndInvalidJson() {
        assertEquals(DashboardWeatherKind.CLEAR, weatherKindForWmoCode(0))
        assertEquals(DashboardWeatherKind.PARTLY_CLOUDY, weatherKindForWmoCode(2))
        assertEquals(DashboardWeatherKind.FOG, weatherKindForWmoCode(45))
        assertEquals(DashboardWeatherKind.RAIN, weatherKindForWmoCode(63))
        assertEquals(DashboardWeatherKind.SNOW, weatherKindForWmoCode(73))
        assertEquals(DashboardWeatherKind.THUNDERSTORM, weatherKindForWmoCode(95))

        val url = buildOpenMeteoUrl(22.5431, 114.0579)
        assertTrue(url.contains("latitude=22.54"))
        assertTrue(url.contains("longitude=114.06"))

        val json =
            """
            {
              "current": {
                "temperature_2m": 24.6,
                "apparent_temperature": 26.2,
                "weather_code": 61,
                "relative_humidity_2m": 78
              },
              "daily": {
                "temperature_2m_max": [27.4],
                "temperature_2m_min": [19.8],
                "precipitation_probability_max": [65]
              }
            }
            """.trimIndent()
        val parsed = parseOpenMeteoWeather(json, city = "Nanshan", updatedAtMs = 123_456L)
        assertNotNull(parsed)
        assertEquals(25, parsed!!.tempC)
        assertEquals(26, parsed.apparentTempC)
        assertEquals(27, parsed.highC)
        assertEquals(20, parsed.lowC)
        assertEquals(78, parsed.humidityPct)
        assertEquals(65, parsed.precipProbPct)
        assertEquals(DashboardWeatherKind.RAIN, parsed.kind)
        assertEquals("Nanshan", parsed.city)

        assertNull(parseOpenMeteoWeather("{not-json", null, 0L))
    }

    @Test
    fun weatherNetworkPickerFollowsInternetNetworkPreference() {
        val carOfflineWifi =
            WeatherNetworkCandidate(
                token = "car_wifi",
                isBoundProjectionWifi = true,
                isSystemDefault = false,
                hasInternet = true,
                isValidated = false,
                isCellular = false,
                isWifi = true,
            )
        val phoneCell =
            WeatherNetworkCandidate(
                token = "phone_5g",
                isBoundProjectionWifi = false,
                isSystemDefault = true,
                hasInternet = true,
                isValidated = true,
                isCellular = true,
                isWifi = false,
            )
        assertEquals("phone_5g", pickWeatherNetwork(InternetNetwork.PHONE, listOf(carOfflineWifi, phoneCell)))
        assertEquals("phone_5g", pickWeatherNetwork(InternetNetwork.CAR, listOf(carOfflineWifi, phoneCell)))

        val carOnlineWifi = carOfflineWifi.copy(isValidated = true)
        assertEquals("phone_5g", pickWeatherNetwork(InternetNetwork.PHONE, listOf(carOnlineWifi, phoneCell)))
        assertEquals("car_wifi", pickWeatherNetwork(InternetNetwork.CAR, listOf(carOnlineWifi, phoneCell)))

        val phoneVpnDefault =
            WeatherNetworkCandidate(
                token = "phone_vpn",
                isBoundProjectionWifi = false,
                isSystemDefault = true,
                hasInternet = true,
                isValidated = true,
                isCellular = false,
                isWifi = false,
            )
        assertEquals("phone_vpn", pickWeatherNetwork(InternetNetwork.PHONE, listOf(carOnlineWifi, phoneVpnDefault)))
        assertEquals("car_wifi", pickWeatherNetwork(InternetNetwork.PHONE, listOf(carOnlineWifi)))
        assertNull(pickWeatherNetwork(InternetNetwork.PHONE, listOf(carOfflineWifi.copy(hasInternet = false))))

        // AUTO 必须先按会话冻结解析为 effective PHONE/CAR，再进入选择器（不再保留不可达 AUTO 分支）。
        val effectivePhone = InternetNetworkPolicy.effective(InternetNetwork.AUTO, shizukuReady = true)
        assertEquals(InternetNetwork.PHONE, effectivePhone)
        assertEquals(phoneCell.token, pickWeatherNetwork(effectivePhone, listOf(carOfflineWifi, phoneCell)))
        assertEquals(phoneCell.token, pickWeatherNetwork(effectivePhone, listOf(carOnlineWifi, phoneCell)))
        assertNull(pickWeatherNetwork(effectivePhone, listOf(carOfflineWifi.copy(hasInternet = false))))

        val effectiveCar = InternetNetworkPolicy.effective(InternetNetwork.AUTO, shizukuReady = false)
        assertEquals(InternetNetwork.CAR, effectiveCar)
        assertEquals("car_wifi", pickWeatherNetwork(effectiveCar, listOf(carOnlineWifi, phoneCell)))
        assertNull(pickWeatherNetwork(effectiveCar, listOf(carOfflineWifi.copy(hasInternet = false))))
        var rejectedUnresolvedAuto = false
        try {
            pickWeatherNetwork(InternetNetwork.AUTO, listOf(carOnlineWifi, phoneCell))
        } catch (_: IllegalArgumentException) {
            rejectedUnresolvedAuto = true
        }
        assertTrue("pickWeatherNetwork 必须拒绝未解析的 AUTO", rejectedUnresolvedAuto)
    }

    @Test
    fun drivingHelpersFilterStationaryDriftValidateFreshnessFormatTripAndComputeCompass() {
        // Stationary GPS drift (~3 km/h), poor indoor accuracy, or noise-floor speed must stay at 0.
        assertEquals(0, filterDrivingSpeedKmh(0.85f, hasSpeed = true))
        assertEquals(0, filterDrivingSpeedKmh(2.0f, hasSpeed = true, accuracyMeters = 45f))
        assertEquals(0, filterDrivingSpeedKmh(1.5f, hasSpeed = true, speedAccuracyMps = 1.6f))
        assertEquals(0, speedKmhFromMps(0.3f, hasSpeed = true))
        assertEquals(0, speedKmhFromMps(15f, hasSpeed = false))
        assertEquals(72, speedKmhFromMps(20.0f, hasSpeed = true))

        assertTrue(isFreshLocationFix(fixAgeMs = 1_500L))
        assertFalse(isFreshLocationFix(fixAgeMs = 15_000L))
        assertFalse(isFreshLocationFix(fixAgeMs = -10L))

        assertEquals(0, compassDirectionIndex(0f))
        assertEquals(0, compassDirectionIndex(350f))
        assertEquals(1, compassDirectionIndex(45f))
        assertEquals(2, compassDirectionIndex(90f))
        assertEquals(4, compassDirectionIndex(180f))
        assertEquals(6, compassDirectionIndex(270f))
        assertEquals(7, compassDirectionIndex(315f))

        assertEquals("00:00", formatTripDuration(-100L))
        assertEquals("05:09", formatTripDuration(309_000L))
        assertEquals("1h 05m", formatTripDuration(3_900_000L))
    }

    @Test
    fun drivingViewAutoResetsStaleSpeedAndCompassAfterTimeout() {
        val context = RuntimeEnvironment.getApplication()
        var nowMs = 10_000L
        val view = DashboardDrivingView(context, sessionStartedAtMs = 0L, nowElapsedMs = { nowMs })
        view.setDrivingStateForTest(hasPermission = true, speedKmh = 3, compassIdx = 6)
        assertFalse(view.checkStalenessNow())

        // Advancing beyond 6s without a fresh GPS update resets speed/compass cleanly.
        nowMs += 7_000L
        assertTrue(view.checkStalenessNow())
    }

    @Test
    fun spectrumRestsWhenPcmIsMissingOrStaleAndResumesWithFreshAudio() {
        AudioSpectrumState.reset()
        var nowMs = 1_000L
        val view = DashboardSpectrumView(RuntimeEnvironment.getApplication(), nowElapsedMs = { nowMs })
        val pcm = alternatingStereoPcm()
        try {
            view.setMediaState(playing = true)
            view.startUpdates()
            for (style in DashboardSpectrumStyle.entries) {
                AudioSpectrumState.reset()
                view.selectStyle(style)
                repeat(60) { view.stepFrame() }
                assertTrue("$style must rest without PCM", view.stepFrame())
                AudioSpectrumState.publishPcm(pcm, pcm.size, 48_000, nowMs)
                assertFalse("$style must respond to fresh PCM", view.stepFrame())
                nowMs += 351L
                repeat(60) { view.stepFrame() }
                assertTrue("$style must decay without a synthetic beat", view.stepFrame())
                AudioSpectrumState.publishPcm(pcm, pcm.size, 48_000, nowMs)
                assertFalse("$style must resume when fresh PCM returns", view.stepFrame())
            }
        } finally {
            view.stopUpdates()
            AudioSpectrumState.reset()
        }
    }

    @Test
    fun switchingToWeatherStopsAudioAnalysisAndRequiresFreshAudioOnReturn() {
        val host = DashboardCenterWidgetHost(RuntimeEnvironment.getApplication())
        val pcm = alternatingStereoPcm()
        val bands = FloatArray(AudioSpectrumState.BAND_COUNT)
        try {
            host.spectrumView.selectStyle(DashboardSpectrumStyle.WAVEFORM)
            host.selectWidget(DashboardCenterWidget.SPECTRUM)
            host.setActive(true)
            host.setMediaState(playing = true)
            AudioSpectrumState.publishPcm(pcm, pcm.size, 48_000, 1_000L)
            assertTrue(AudioSpectrumState.readBands(1_000L, bands))
            host.spectrumView.selectStyle(DashboardSpectrumStyle.NEON_EQ)
            assertTrue("Style changes use the same spectrum history", AudioSpectrumState.readBands(1_040L, bands))

            host.selectWidget(DashboardCenterWidget.WEATHER)
            AudioSpectrumState.publishPcm(pcm, pcm.size, 48_000, 1_080L)
            assertFalse(AudioSpectrumState.readBands(1_080L, bands))
            host.selectWidget(DashboardCenterWidget.SPECTRUM)
            assertFalse(AudioSpectrumState.readBands(1_080L, bands))
            AudioSpectrumState.publishPcm(pcm, pcm.size, 48_000, 1_120L)
            assertTrue(AudioSpectrumState.readBands(1_120L, bands))
        } finally {
            host.release()
            AudioSpectrumState.reset()
        }
    }

    // 500 Hz stereo test tone at 48 kHz (96 samples per period).
    private fun alternatingStereoPcm(): ByteArray =
        ByteArray(512 * 4) { index ->
            when {
                index % 2 == 0 -> 0
                index / 4 % 96 < 48 -> 48
                else -> -48
            }
        }

    @Test
    fun allThreeCenterWidgetsDrawSafelyAcrossDarkAndLightThemesAndSwitchCleanly() {
        AudioSpectrumState.reset()
        val context = RuntimeEnvironment.getApplication()
        val host = DashboardCenterWidgetHost(context, sessionStartedAtMs = 0L)
        val switched = mutableListOf<DashboardCenterWidget>()
        host.onWidgetChanged = { switched += it }

        host.measure(
            View.MeasureSpec.makeMeasureSpec(539, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 539, 500)

        // 1. Weather widget: empty permission state + populated weather across dark/light themes
        assertEquals(DashboardCenterWidget.WEATHER, host.currentWidget())
        assertEquals(View.VISIBLE, host.weatherView.visibility)
        assertEquals(View.GONE, host.drivingView.visibility)
        assertEquals(View.GONE, host.spectrumView.visibility)

        host.weatherView.setSnapshotForTest(null, noPermission = true, loading = false)
        host.updateTheme(DashboardPalette.LIGHT, dark = false)
        host.draw(Canvas())

        val sampleWeather =
            DashboardWeatherSnapshot(
                tempC = 23,
                apparentTempC = 24,
                highC = 26,
                lowC = 17,
                humidityPct = 62,
                precipProbPct = 15,
                kind = DashboardWeatherKind.PARTLY_CLOUDY,
                city = "Shenzhen",
                updatedAtMs = 10_000L,
            )
        host.weatherView.setSnapshotForTest(sampleWeather)
        host.updateTheme(DashboardPalette.DARK, dark = true)
        host.draw(Canvas())

        // 2. Long-press cycles to DRIVING gauge
        assertTrue(host.performLongClick())
        assertEquals(DashboardCenterWidget.DRIVING, host.currentWidget())
        assertEquals(View.VISIBLE, host.drivingView.visibility)
        assertEquals(View.GONE, host.weatherView.visibility)
        host.drivingView.setDrivingStateForTest(hasPermission = true, speedKmh = 88, compassIdx = 1)
        host.draw(Canvas())
        host.updateTheme(DashboardPalette.LIGHT, dark = false)
        host.draw(Canvas())

        // 3. Long-press cycles to SPECTRUM visualizer (both WAVEFORM & NEON_EQ styles + paused)
        assertTrue(host.performLongClick())
        assertEquals(DashboardCenterWidget.SPECTRUM, host.currentWidget())
        assertEquals(View.VISIBLE, host.spectrumView.visibility)
        assertEquals(DashboardSpectrumStyle.WAVEFORM, host.spectrumView.currentStyle())
        host.spectrumView.setBandsForTest(
            playing = true,
            bands = FloatArray(AudioSpectrumState.BAND_COUNT) { 0.25f + (it % 4) * 0.18f },
        )
        host.updateTheme(DashboardPalette.DARK, dark = true)
        host.draw(Canvas())

        // Tapping spectrum card toggles to NEON_EQ style cleanly across light & dark themes.
        assertTrue(host.spectrumView.performClick())
        assertEquals(DashboardSpectrumStyle.NEON_EQ, host.spectrumView.currentStyle())
        host.updateTheme(DashboardPalette.LIGHT, dark = false)
        host.draw(Canvas())

        // Tapping again wraps back to WAVEFORM
        assertTrue(host.spectrumView.performClick())
        assertEquals(DashboardSpectrumStyle.WAVEFORM, host.spectrumView.currentStyle())

        host.setMediaState(playing = false)
        host.draw(Canvas())

        // 4. Long-press wraps back to WEATHER
        assertTrue(host.performLongClick())
        assertEquals(DashboardCenterWidget.WEATHER, host.currentWidget())
        assertEquals(
            listOf(DashboardCenterWidget.DRIVING, DashboardCenterWidget.SPECTRUM, DashboardCenterWidget.WEATHER),
            switched,
        )

        host.setActive(true)
        assertFalse(host.currentWidget() != DashboardCenterWidget.WEATHER)
        host.release()
        shadowOf(Looper.getMainLooper()).idle()
    }
}
