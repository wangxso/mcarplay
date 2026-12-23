package com.mcarplay.app.ui.car

import android.graphics.Canvas
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
class DashboardClockViewTest {
    @Test
    fun clockHandAnglesComputeExactHourAndMinutePositions() {
        assertEquals(ClockHandAngles(0f, 0f), clockHandAngles(0, 0))
        assertEquals(ClockHandAngles(0f, 0f), clockHandAngles(12, 0))
        assertEquals(ClockHandAngles(90f, 0f), clockHandAngles(3, 0))
        assertEquals(ClockHandAngles(195f, 180f), clockHandAngles(6, 30))
        assertEquals(ClockHandAngles(256f, 192f), clockHandAngles(20, 32))
    }

    @Test
    fun rectangularDialTicksProjectAllSixtyRaysOntoInnerAndOuterRectangles() {
        val cx = 200f
        val cy = 160f
        val halfW = 140f
        val halfH = 120f
        val band = 16f

        val ticks = (0 until 60).map { rectangularDialTick(it, cx, cy, halfW, halfH, band) }
        assertEquals(4, ticks.count { it.kind == DialTickKind.CARDINAL })
        assertEquals(8, ticks.count { it.kind == DialTickKind.FIVE_MINUTE })
        assertEquals(48, ticks.count { it.kind == DialTickKind.MINUTE })

        ticks.forEach { tick ->
            val outerDx = abs(tick.endX - cx)
            val outerDy = abs(tick.endY - cy)
            val onOuterEdge = abs(outerDx - halfW) < 1e-3f || abs(outerDy - halfH) < 1e-3f
            assertTrue(onOuterEdge)
            assertTrue(outerDx <= halfW + 1e-3f && outerDy <= halfH + 1e-3f)

            val innerDx = abs(tick.startX - cx)
            val innerDy = abs(tick.startY - cy)
            val onInnerEdge = abs(innerDx - (halfW - band)) < 1e-3f || abs(innerDy - (halfH - band)) < 1e-3f
            assertTrue(onInnerEdge)
        }

        // Verify 12, 3, 6, 9 lie on top, right, bottom, left midpoints
        assertEquals(cx, ticks[0].endX, 1e-3f)
        assertEquals(cy - halfH, ticks[0].endY, 1e-3f)
        assertEquals(cx + halfW, ticks[15].endX, 1e-3f)
        assertEquals(cy, ticks[15].endY, 1e-3f)
        assertEquals(cx, ticks[30].endX, 1e-3f)
        assertEquals(cy + halfH, ticks[30].endY, 1e-3f)
        assertEquals(cx - halfW, ticks[45].endX, 1e-3f)
        assertEquals(cy, ticks[45].endY, 1e-3f)
    }

    @Test
    fun formatClockDateAndDigitsRespectLocaleAndHourFormat() {
        val calendar =
            Calendar.getInstance().apply {
                set(2026, Calendar.DECEMBER, 3, 20, 32, 0)
            }
        assertEquals("12月3日 周四", formatClockDate(calendar, Locale.CHINA))
        assertEquals("Dec 3 · Thu", formatClockDate(calendar, Locale.US))

        assertEquals("00" to "05", formatClockDigits(0, 5, is24Hour = true))
        assertEquals("12" to "05", formatClockDigits(0, 5, is24Hour = false))
        assertEquals("20" to "32", formatClockDigits(20, 32, is24Hour = true))
        assertEquals("08" to "32", formatClockDigits(20, 32, is24Hour = false))
    }

    @Test
    fun millisUntilNextMinuteAlignsToMinuteBoundary() {
        assertEquals(60_000L, millisUntilNextMinute(0L))
        assertEquals(45_000L, millisUntilNextMinute(15_000L))
        assertEquals(250L, millisUntilNextMinute(59_900L))
    }

    @Test
    fun clockViewDrawsBothModesAndTogglesOnClick() {
        val context = RuntimeEnvironment.getApplication()
        val clock = DashboardClockView(context)
        val callbackModes = mutableListOf<DashboardClockMode>()
        clock.onModeChanged = { callbackModes += it }

        val fixedMillis =
            Calendar
                .getInstance()
                .apply {
                    set(2026, Calendar.MAY, 11, 20, 32, 0)
                }.timeInMillis
        clock.setTimeForTest(fixedMillis, is24Hour = true, locale = Locale.CHINA)

        clock.measure(
            View.MeasureSpec.makeMeasureSpec(539, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(530, View.MeasureSpec.EXACTLY),
        )
        clock.layout(0, 0, 539, 530)

        assertEquals(DashboardClockMode.HYBRID, clock.mode)
        clock.updateTheme(DashboardPalette.LIGHT, dark = false)
        clock.draw(Canvas())
        clock.updateTheme(DashboardPalette.DARK, dark = true)
        clock.draw(Canvas())

        clock.performClick()
        assertEquals(DashboardClockMode.DIGITAL, clock.mode)
        assertEquals(listOf(DashboardClockMode.DIGITAL), callbackModes)
        clock.draw(Canvas())
        clock.updateTheme(DashboardPalette.LIGHT, dark = false)
        clock.draw(Canvas())

        clock.performClick()
        assertEquals(DashboardClockMode.HYBRID, clock.mode)
        assertEquals(listOf(DashboardClockMode.DIGITAL, DashboardClockMode.HYBRID), callbackModes)

        clock.startUpdates()
        clock.refreshNow()
        clock.stopUpdates()
    }
}
