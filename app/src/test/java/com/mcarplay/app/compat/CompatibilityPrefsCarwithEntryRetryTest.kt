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

@RunWith(RobolectricTestRunner::class)
class CompatibilityPrefsCarwithEntryRetryTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        settings().edit().clear().commit()
    }

    @After
    fun tearDown() {
        settings().edit().clear().commit()
    }

    @Test
    fun carwithEntryRetryExperimentDefaultsOffAndRoundTrips() {
        assertFalse(CompatibilityPrefs.CARWITH_ENTRY_RETRY_DEFAULT)
        assertFalse(CompatibilityPrefs.carwithEntryRetryExperiment(context))

        CompatibilityPrefs.setCarwithEntryRetryExperiment(context, true)
        assertTrue(CompatibilityPrefs.carwithEntryRetryExperiment(context))

        CompatibilityPrefs.setCarwithEntryRetryExperiment(context, false)
        assertFalse(CompatibilityPrefs.carwithEntryRetryExperiment(context))
    }

    private fun settings() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
