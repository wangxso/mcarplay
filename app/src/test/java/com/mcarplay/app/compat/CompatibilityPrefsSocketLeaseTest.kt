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
class CompatibilityPrefsSocketLeaseTest {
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
    fun socketLeaseExperimentDefaultsOffAndRoundTrips() {
        assertFalse(CompatibilityPrefs.SOCKET_LEASE_DEFAULT)
        assertFalse(CompatibilityPrefs.socketLeaseExperiment(context))
        assertFalse(settings().contains("compat_socket_lease"))

        CompatibilityPrefs.setSocketLeaseExperiment(context, true)
        assertTrue(CompatibilityPrefs.socketLeaseExperiment(context))
        assertTrue(settings().getBoolean("compat_socket_lease", false))

        CompatibilityPrefs.setSocketLeaseExperiment(context, false)
        assertFalse(CompatibilityPrefs.socketLeaseExperiment(context))
        assertFalse(settings().getBoolean("compat_socket_lease", true))
    }

    @Test
    fun existingSocketLeaseChoiceIsReadFromTheOriginalKey() {
        assertTrue(settings().edit().putBoolean("compat_socket_lease", true).commit())
        assertTrue(CompatibilityPrefs.socketLeaseExperiment(context))
        assertTrue(settings().getBoolean("compat_socket_lease", false))
    }

    private fun settings() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
