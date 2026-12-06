package com.mcarplay.app.media

import android.media.session.PlaybackState
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaControlActionTest {
    @Test
    fun playPauseOnlyPlayerHonorsPlayPauseAndToggle() {
        val onlyPlayPause = PlaybackState.ACTION_PLAY_PAUSE
        assertEquals(
            MediaControlAction.PLAY,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PLAY, isPlaying = false, actions = onlyPlayPause),
        )
        assertEquals(
            MediaControlAction.PAUSE,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PAUSE, isPlaying = true, actions = onlyPlayPause),
        )
        assertEquals(
            MediaControlAction.TOGGLE_PLAY_PAUSE,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isPlaying = true, actions = onlyPlayPause),
        )
        assertEquals(
            MediaControlAction.TOGGLE_PLAY_PAUSE,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isPlaying = false, actions = onlyPlayPause),
        )
    }

    @Test
    fun playPauseUsesExplicitPlayOrPauseWhenDeclared() {
        val explicit = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE
        assertEquals(
            MediaControlAction.PAUSE,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isPlaying = true, actions = explicit),
        )
        assertEquals(
            MediaControlAction.PLAY,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isPlaying = false, actions = explicit),
        )
    }

    @Test
    fun zeroActionsFallbackAllowsDirectTransportControls() {
        assertEquals(
            MediaControlAction.PLAY,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PLAY, isPlaying = false, actions = 0L),
        )
        assertEquals(
            MediaControlAction.PAUSE,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PAUSE, isPlaying = true, actions = 0L),
        )
        assertEquals(
            MediaControlAction.PAUSE,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isPlaying = true, actions = 0L),
        )
        assertEquals(
            MediaControlAction.PLAY,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isPlaying = false, actions = 0L),
        )
        assertEquals(
            MediaControlAction.SKIP_TO_NEXT,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_NEXT, isPlaying = true, actions = 0L),
        )
        assertEquals(
            MediaControlAction.SKIP_TO_PREVIOUS,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PREVIOUS, isPlaying = true, actions = 0L),
        )
        assertEquals(
            MediaControlAction.STOP,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_STOP, isPlaying = true, actions = 0L),
        )
    }

    @Test
    fun disallowedActionReturnsNullSoCallerFallsBackToAudioManager() {
        val nextOnly = PlaybackState.ACTION_SKIP_TO_NEXT
        assertNull(selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PAUSE, isPlaying = true, actions = nextOnly))
        assertNull(selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isPlaying = true, actions = nextOnly))
        assertEquals(
            MediaControlAction.SKIP_TO_NEXT,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_NEXT, isPlaying = true, actions = nextOnly),
        )
        assertEquals(
            MediaControlAction.PAUSE,
            selectMediaControlAction(KeyEvent.KEYCODE_MEDIA_STOP, isPlaying = true, actions = PlaybackState.ACTION_PAUSE),
        )
    }
}
