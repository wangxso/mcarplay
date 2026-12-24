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

/** 返回车机后拆主屏流实验开关：默认关闭，持久化键固定为 compat_return_to_car_screen_teardown。 */
@RunWith(RobolectricTestRunner::class)
class CompatibilityPrefsReturnToCarTeardownTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        settings().edit().clear().commit()
        CompatibilityPrefs.setReturnToCarScreenTeardown(context, false)
    }

    @After
    fun tearDown() {
        CompatibilityPrefs.setReturnToCarScreenTeardown(context, false)
        settings().edit().clear().commit()
    }

    @Test
    fun returnToCarScreenTeardownDefaultsOffAndRoundTripsThroughSettings() {
        assertFalse(CompatibilityPrefs.RETURN_TO_CAR_SCREEN_TEARDOWN_DEFAULT)
        assertFalse(CompatibilityPrefs.returnToCarScreenTeardown(context))
        assertFalse(CompatibilityPrefs.returnToCarScreenTeardownRuntime)

        CompatibilityPrefs.setReturnToCarScreenTeardown(context, true)
        assertTrue(CompatibilityPrefs.returnToCarScreenTeardown(context))
        assertTrue(CompatibilityPrefs.returnToCarScreenTeardownRuntime)
        assertTrue(settings().getBoolean(KEY_RETURN_TO_CAR_SCREEN_TEARDOWN, false))

        CompatibilityPrefs.setReturnToCarScreenTeardown(context, false)
        assertFalse(CompatibilityPrefs.returnToCarScreenTeardown(context))
        assertFalse(CompatibilityPrefs.returnToCarScreenTeardownRuntime)
    }

    @Test
    fun persistedKeyIsStableAndLoadRuntimeSyncsTheProcessCache() {
        assertFalse(CompatibilityPrefs.returnToCarScreenTeardownRuntime)
        settings().edit().putBoolean(KEY_RETURN_TO_CAR_SCREEN_TEARDOWN, true).commit()
        assertTrue(CompatibilityPrefs.returnToCarScreenTeardown(context))
        assertFalse("only loadRuntime updates the process cache", CompatibilityPrefs.returnToCarScreenTeardownRuntime)

        CompatibilityPrefs.loadRuntime(context)
        assertTrue(CompatibilityPrefs.returnToCarScreenTeardownRuntime)
    }

    private fun settings() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private companion object {
        const val KEY_RETURN_TO_CAR_SCREEN_TEARDOWN = "compat_return_to_car_screen_teardown"
    }
}
