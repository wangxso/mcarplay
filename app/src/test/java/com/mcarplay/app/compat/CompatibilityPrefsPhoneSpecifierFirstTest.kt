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
class CompatibilityPrefsPhoneSpecifierFirstTest {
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
    fun phoneSpecifierFirstDefaultsOffAndRoundTrips() {
        assertFalse(CompatibilityPrefs.PHONE_SPECIFIER_FIRST_DEFAULT)
        assertFalse(CompatibilityPrefs.phoneSpecifierFirst(context))
        assertFalse(CompatibilityPrefs.phoneSpecifierFirstRuntime)

        CompatibilityPrefs.setPhoneSpecifierFirst(context, true)
        assertTrue(CompatibilityPrefs.phoneSpecifierFirst(context))
        assertTrue(CompatibilityPrefs.phoneSpecifierFirstRuntime)

        CompatibilityPrefs.setPhoneSpecifierFirst(context, false)
        assertFalse(CompatibilityPrefs.phoneSpecifierFirst(context))
        assertFalse(CompatibilityPrefs.phoneSpecifierFirstRuntime)
    }

    @Test
    fun loadRuntimeSyncsPersistedFlag() {
        settings().edit().putBoolean("compat_phone_specifier_first", true).commit()
        assertFalse(CompatibilityPrefs.phoneSpecifierFirstRuntime)

        CompatibilityPrefs.loadRuntime(context)
        assertTrue(CompatibilityPrefs.phoneSpecifierFirstRuntime)

        settings().edit().putBoolean("compat_phone_specifier_first", false).commit()
        CompatibilityPrefs.loadRuntime(context)
        assertFalse(CompatibilityPrefs.phoneSpecifierFirstRuntime)
    }

    private fun settings() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
