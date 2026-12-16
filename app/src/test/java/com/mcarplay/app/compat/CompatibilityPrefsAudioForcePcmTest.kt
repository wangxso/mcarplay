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

/** 强制 PCM 实验开关：默认关闭，持久化键固定为 compat_audio_force_pcm。 */
@RunWith(RobolectricTestRunner::class)
class CompatibilityPrefsAudioForcePcmTest {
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
    fun audioForcePcmIsDefaultOffAndRoundTripsThroughSettings() {
        assertFalse(CompatibilityPrefs.AUDIO_FORCE_PCM_DEFAULT)
        assertFalse(CompatibilityPrefs.audioForcePcm(context))

        CompatibilityPrefs.setAudioForcePcm(context, true)
        assertTrue(CompatibilityPrefs.audioForcePcm(context))
        assertTrue(
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUDIO_FORCE_PCM, false),
        )

        CompatibilityPrefs.setAudioForcePcm(context, false)
        assertFalse(CompatibilityPrefs.audioForcePcm(context))
    }

    private companion object {
        const val PREFS_NAME = "settings"
        const val KEY_AUDIO_FORCE_PCM = "compat_audio_force_pcm"
    }
}
