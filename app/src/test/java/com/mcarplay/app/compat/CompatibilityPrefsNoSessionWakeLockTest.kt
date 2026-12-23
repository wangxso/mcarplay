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
class CompatibilityPrefsNoSessionWakeLockTest {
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
    fun noSessionWakeLockExperimentDefaultsOffAndRoundTrips() {
        assertFalse(CompatibilityPrefs.EXPERIMENTAL_NO_SESSION_WAKE_LOCK_DEFAULT)
        assertFalse(CompatibilityPrefs.experimentalNoSessionWakeLock(context))

        CompatibilityPrefs.setExperimentalNoSessionWakeLock(context, true)
        assertTrue(CompatibilityPrefs.experimentalNoSessionWakeLock(context))

        CompatibilityPrefs.setExperimentalNoSessionWakeLock(context, false)
        assertFalse(CompatibilityPrefs.experimentalNoSessionWakeLock(context))
    }

    @Test
    fun persistedKeyIsStableForAdbAndSettingsUi() {
        settings().edit().putBoolean("compat_no_session_wake_lock", true).commit()
        assertTrue(CompatibilityPrefs.experimentalNoSessionWakeLock(context))
    }

    private fun settings() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
