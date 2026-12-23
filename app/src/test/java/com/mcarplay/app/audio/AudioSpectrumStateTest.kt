package com.mcarplay.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class AudioSpectrumStateTest {
    @Test
    fun fullWindowSeparatesBassAndStillReturnsZeroForSilence() {
        val bands = FloatArray(AudioSpectrumState.BAND_COUNT)
        val silence = ByteArray(SPECTRUM_WINDOW_FRAMES * 4)
        computeSpectrumBands(silence, silence.size, RATE, bands)
        assertTrue(bands.all { it == 0f })

        val tone = sineStereoPcm(115f)
        computeSpectrumBands(tone, tone.size, RATE, bands)
        assertEquals("115 Hz peaks in its own band", 2, bands.indices.maxByOrNull { bands[it] } ?: -1)
        assertTrue(bands[2] > 0.25f)
        assertTrue("55 Hz should not rise with 115 Hz", bands[0] < bands[2] * 0.65f)
    }

    @Test
    fun spectrumIncludesFrequenciesBetweenHighBandCenters() {
        val tone = sineStereoPcm(6600f, frames = 3072)
        val bands = FloatArray(AudioSpectrumState.BAND_COUNT)
        computeSpectrumBands(tone, tone.size, RATE, bands)
        val peak = bands.indices.maxByOrNull { bands[it] } ?: -1
        assertTrue("6.6 kHz should still fill the adjacent high band, was $peak", peak in 14..15)
        assertTrue(bands[peak] > 0.35f)
    }

    @Test
    fun quietSpectrumRemainsVisibleAndRejectsStaleOrResetAudio() =
        withConsumer {
            val bands = FloatArray(AudioSpectrumState.BAND_COUNT)
            assertFalse(AudioSpectrumState.readBands(1_000L, bands))
            publish(sineStereoPcm(500f, frames = 512, amplitude = 1800), 1_000L)
            assertTrue(AudioSpectrumState.readBands(1_100L, bands))
            assertTrue((bands.maxOrNull() ?: 0f) > 0.35f)
            assertFalse(AudioSpectrumState.readBands(1_400L, bands))
            AudioSpectrumState.reset()
            assertFalse(AudioSpectrumState.readBands(1_100L, bands))
        }

    @Test
    fun rollingWindowRetainsChunksBetweenPublicationsButNotBeforeAnAudioGap() =
        withConsumer {
            val bands = FloatArray(AudioSpectrumState.BAND_COUNT)
            val silence = ByteArray(512 * 4)
            publish(silence, 1_000L)
            publish(sineStereoPcm(630f, frames = 512), 1_011L)
            publish(silence, 1_022L)
            publish(silence, 1_033L)
            assertTrue(AudioSpectrumState.readBands(1_033L, bands))
            assertTrue("The 11 ms chunk is included even though publication is throttled", bands[7] > 0.3f)
            publish(silence, 1_200L)
            assertTrue(AudioSpectrumState.readBands(1_200L, bands))
            assertTrue("An audio interruption drops old samples", bands.all { it == 0f })
        }

    @Test
    fun oldViewCannotStopTheNewViewAndClosedViewDoesNotCollectSamples() {
        val old = Any()
        val current = Any()
        val tone = sineStereoPcm(500f, frames = 480)
        val bands = FloatArray(AudioSpectrumState.BAND_COUNT)
        try {
            AudioSpectrumState.setConsumerEnabled(old, enabled = true)
            AudioSpectrumState.setConsumerEnabled(current, enabled = true)
            AudioSpectrumState.setConsumerEnabled(old, enabled = false)
            publish(tone, 1_000L)
            assertTrue(AudioSpectrumState.readBands(1_000L, bands))
            AudioSpectrumState.setConsumerEnabled(current, enabled = false)
            publish(tone, 1_040L)
            assertFalse(AudioSpectrumState.readBands(1_040L, bands))
            AudioSpectrumState.setConsumerEnabled(current, enabled = true)
            assertFalse("PCM from the hidden period is not reused", AudioSpectrumState.readBands(1_040L, bands))
        } finally {
            AudioSpectrumState.setConsumerEnabled(old, enabled = false)
            AudioSpectrumState.setConsumerEnabled(current, enabled = false)
        }
    }

    private inline fun withConsumer(block: () -> Unit) {
        val owner = Any()
        AudioSpectrumState.setConsumerEnabled(owner, enabled = true)
        try {
            block()
        } finally {
            AudioSpectrumState.setConsumerEnabled(owner, enabled = false)
        }
    }

    private fun publish(
        pcm: ByteArray,
        nowMs: Long,
    ) {
        AudioSpectrumState.publishPcm(pcm, pcm.size, RATE, nowMs)
    }

    private fun sineStereoPcm(
        hz: Float,
        frames: Int = SPECTRUM_WINDOW_FRAMES,
        amplitude: Int = 20_000,
    ): ByteArray {
        val pcm = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val sample = (sin(2.0 * PI * hz * i / RATE) * amplitude).toInt()
            pcm[i * 4] = sample.toByte()
            pcm[i * 4 + 1] = (sample shr 8).toByte()
            pcm[i * 4 + 2] = sample.toByte()
            pcm[i * 4 + 3] = (sample shr 8).toByte()
        }
        return pcm
    }

    private companion object {
        const val RATE = 48_000
    }
}
