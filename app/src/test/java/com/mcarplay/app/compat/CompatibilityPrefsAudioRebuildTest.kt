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

/** 车机归还主音频后重建音频流实验开关：默认关闭，持久化键固定为 compat_audio_rebuild_after_borrow。 */
@RunWith(RobolectricTestRunner::class)
class CompatibilityPrefsAudioRebuildTest {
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
    fun audioRebuildAfterBorrowIsDefaultOffAndRoundTripsThroughSettings() {
        assertFalse(CompatibilityPrefs.AUDIO_REBUILD_AFTER_BORROW_DEFAULT)
        assertFalse(CompatibilityPrefs.audioRebuildAfterBorrow(context))

        CompatibilityPrefs.setAudioRebuildAfterBorrow(context, true)
        assertTrue(CompatibilityPrefs.audioRebuildAfterBorrow(context))
        assertTrue(
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUDIO_REBUILD_AFTER_BORROW, false),
        )

        CompatibilityPrefs.setAudioRebuildAfterBorrow(context, false)
        assertFalse(CompatibilityPrefs.audioRebuildAfterBorrow(context))
    }

    private companion object {
        const val PREFS_NAME = "settings"
        const val KEY_AUDIO_REBUILD_AFTER_BORROW = "compat_audio_rebuild_after_borrow"
    }
}
