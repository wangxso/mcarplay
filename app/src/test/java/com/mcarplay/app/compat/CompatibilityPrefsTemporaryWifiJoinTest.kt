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
class CompatibilityPrefsTemporaryWifiJoinTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        settings().edit().clear().commit()
        CompatibilityPrefs.loadRuntime(context)
    }

    @After
    fun tearDown() {
        settings().edit().clear().commit()
        CompatibilityPrefs.loadRuntime(context)
    }

    @Test
    fun temporaryWifiJoinDefaultsOffAndRoundTrips() {
        assertFalse(CompatibilityPrefs.TEMPORARY_WIFI_JOIN_DEFAULT)
        assertFalse(CompatibilityPrefs.temporaryWifiJoin(context))
        assertFalse(CompatibilityPrefs.temporaryWifiJoinRuntime)

        CompatibilityPrefs.setTemporaryWifiJoin(context, true)
        assertTrue(CompatibilityPrefs.temporaryWifiJoin(context))
        assertTrue(CompatibilityPrefs.temporaryWifiJoinRuntime)

        CompatibilityPrefs.setTemporaryWifiJoin(context, false)
        assertFalse(CompatibilityPrefs.temporaryWifiJoin(context))
        assertFalse(CompatibilityPrefs.temporaryWifiJoinRuntime)
    }

    @Test
    fun loadRuntimeSyncsPersistedFlag() {
        settings().edit().putBoolean("compat_temporary_wifi_join", true).commit()
        assertFalse(CompatibilityPrefs.temporaryWifiJoinRuntime)

        CompatibilityPrefs.loadRuntime(context)
        assertTrue(CompatibilityPrefs.temporaryWifiJoinRuntime)

        settings().edit().putBoolean("compat_temporary_wifi_join", false).commit()
        CompatibilityPrefs.loadRuntime(context)
        assertFalse(CompatibilityPrefs.temporaryWifiJoinRuntime)
    }

    private fun settings() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
