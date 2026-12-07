package com.mcarplay.app.compat

import android.content.Context
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** C2-2 实验开关的生产读取路径：默认关闭，写入后同进程立即可读。 */
@RunWith(RobolectricTestRunner::class)
class CompatibilityPrefsEndpointCandidateTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun endpointCandidateRaceIsDefaultOffAndRoundTripsThroughSettings() {
        assertFalse(CompatibilityPrefs.ENDPOINT_CANDIDATE_RACE_DEFAULT)
        assertFalse(CompatibilityPrefs.endpointCandidateRace(context))

        CompatibilityPrefs.setEndpointCandidateRace(context, true)
        assertTrue(CompatibilityPrefs.endpointCandidateRace(context))
        assertTrue(
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENDPOINT_CANDIDATE_RACE, false),
        )

        CompatibilityPrefs.setEndpointCandidateRace(context, false)
        assertFalse(CompatibilityPrefs.endpointCandidateRace(context))
    }

    private companion object {
        const val PREFS_NAME = "settings"
        const val KEY_ENDPOINT_CANDIDATE_RACE = "compat_endpoint_candidate_race"
    }
}
