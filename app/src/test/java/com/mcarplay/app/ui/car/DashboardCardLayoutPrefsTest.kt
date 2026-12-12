package com.mcarplay.app.ui.car

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DashboardCardLayoutPrefsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun readsPreviousThreePaneOrderFromActivityPreferences() {
        val legacyName = CarDashboardActivity::class.java.name.substringAfter("${context.packageName}.")
        context
            .getSharedPreferences(legacyName, Context.MODE_PRIVATE)
            .edit()
            .putString("three_pane_order", "music_clock_map")
            .apply()

        val preference = DashboardCardLayoutPrefs.read(context)
        assertFalse(preference.twoPanes)
        assertEquals(DashboardThreePaneOrder.MUSIC_CLOCK_MAP, preference.threePaneOrder)
        assertEquals(DashboardPaneLayout.THREE_PANES, preference.resolve(DashboardPaneLayout.THREE_PANES))
    }

    @Test
    fun layoutAndOrderChoicesOnlyApplyToTheNextProjection() {
        val original = DashboardCardLayoutPreference(threePaneOrder = DashboardThreePaneOrder.CLOCK_MAP_MUSIC)
        DashboardCardLayoutPrefs.save(context, original)

        DashboardProjection(context, 1920, 1080) {}.use { current ->
            DashboardCardLayoutPrefs.save(context, original.choosing(null))
            assertEquals(original, current.cardLayout)

            DashboardProjection(context, 1920, 1080) {}.use { next ->
                assertTrue(next.cardLayout.twoPanes)
                assertEquals(original.threePaneOrder, next.cardLayout.threePaneOrder)
                assertEquals(DashboardPaneLayout.MAP_AND_MUSIC, next.cardLayout.resolve(DashboardPaneLayout.THREE_PANES))

                val nextOrder = DashboardThreePaneOrder.MUSIC_MAP_CLOCK
                DashboardCardLayoutPrefs.save(context, next.cardLayout.choosing(nextOrder))
                assertTrue(next.cardLayout.twoPanes)
                DashboardProjection(context, 1920, 1080) {}.use { reconnected ->
                    assertEquals(DashboardCardLayoutPreference(threePaneOrder = nextOrder), reconnected.cardLayout)
                }
            }
        }
    }

    @Test
    fun savedChoiceDoesNotOverrideCompactOrNaturallyDualPaneLayouts() {
        val preference = DashboardCardLayoutPreference(twoPanes = true)
        assertEquals(DashboardPaneLayout.COMPACT, preference.resolve(DashboardPaneLayout.COMPACT))
        assertEquals(DashboardPaneLayout.MAP_AND_MUSIC, preference.resolve(DashboardPaneLayout.MAP_AND_MUSIC))
        assertEquals(DashboardPaneLayout.MAP_AND_MUSIC, preference.resolve(DashboardPaneLayout.THREE_PANES))
    }
}
