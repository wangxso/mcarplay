package com.mcarplay.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PcmSilenceFaderTest {
    private fun writeFrame(
        pcm: ByteArray,
        frame: Int,
        channels: Int,
        values: IntArray,
    ) {
        val base = frame * channels * 2
        for (channel in 0 until channels) {
            val offset = base + channel * 2
            val value = values[channel]
            pcm[offset] = (value and 0xFF).toByte()
            pcm[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
    }

    private fun readSample(
        pcm: ByteArray,
        frame: Int,
        channel: Int,
        channels: Int,
    ): Int {
        val offset = (frame * channels + channel) * 2
        return (((pcm[offset + 1].toInt() and 0xFF) shl 8) or (pcm[offset].toInt() and 0xFF)).toShort().toInt()
    }

    private fun constantFrame(
        frames: Int,
        channels: Int,
        values: IntArray,
    ): ByteArray {
        val pcm = ByteArray(frames * channels * 2)
        for (frame in 0 until frames) writeFrame(pcm, frame, channels, values)
        return pcm
    }

    @Test
    fun continuousRealAudioIsByteForByteUnchanged() {
        val fader = PcmSilenceFader(48_000, 2)
        val frames = 4
        val first = ByteArray(352 * 2 * 2) { index -> ((index * 17 + 3) and 0xFF).toByte() }
        val second = ByteArray(352 * 2 * 2) { index -> ((index * 29 + 11) and 0xFF).toByte() }
        val expectedFirst = first.copyOf()
        val expectedSecond = second.copyOf()

        fader.processReal(first)
        fader.processReal(second)

        assertArrayEquals(expectedFirst, first)
        assertArrayEquals(expectedSecond, second)
        assertEquals(0L, fader.fadeInCount)
        assertEquals(0L, fader.fadeOutCount)
        assertEquals(0, fader.maxBoundaryJump)
    }

    @Test
    fun fadeOutStartsAtLastRealSampleAndReachesZeroWithoutHardCut() {
        val sampleRate = 48_000
        val fader = PcmSilenceFader(sampleRate, 2)
        assertEquals(240, fader.fadeFrames)
        val frames = 352
        val real = constantFrame(frames, 2, intArrayOf(20_000, -12_000))
        fader.processReal(real)
        val lastLeft = readSample(real, frames - 1, 0, 2)
        val lastRight = readSample(real, frames - 1, 1, 2)

        val silence = ByteArray(frames * 2 * 2) { 0x7F }
        fader.processSilence(silence)

        // 淡出起点与最后真实样本连续，终点归零，之后保持全零。
        assertEquals(lastLeft, readSample(silence, 0, 0, 2))
        assertEquals(lastRight, readSample(silence, 0, 1, 2))
        assertEquals(0, readSample(silence, fader.fadeFrames - 1, 0, 2))
        assertEquals(0, readSample(silence, fader.fadeFrames - 1, 1, 2))
        for (frame in fader.fadeFrames until frames) {
            assertEquals(0, readSample(silence, frame, 0, 2))
            assertEquals(0, readSample(silence, frame, 1, 2))
        }

        // 相邻样本最大跳变远小于硬切 20000；边界样本本身无跳变。
        var maxStep = 0
        var previousLeft = lastLeft
        var previousRight = lastRight
        for (frame in 0 until fader.fadeFrames) {
            val left = readSample(silence, frame, 0, 2)
            val right = readSample(silence, frame, 1, 2)
            maxStep = maxOf(maxStep, abs(left - previousLeft), abs(right - previousRight))
            previousLeft = left
            previousRight = right
        }
        assertTrue("maxStep=$maxStep", maxStep <= 86)
        assertTrue("maxStep=$maxStep 远小于硬切 $lastLeft", maxStep < abs(lastLeft) / 10)
        assertEquals(0, fader.maxBoundaryJump)
        assertEquals(1L, fader.fadeOutCount)
    }

    @Test
    fun fadeInStartsAtZeroAndReachesOriginalAmplitude() {
        val sampleRate = 48_000
        val fader = PcmSilenceFader(sampleRate, 2)
        val frames = 352
        val real = constantFrame(frames, 2, intArrayOf(20_000, -12_000))
        fader.processReal(real)
        val silence = ByteArray(frames * 2 * 2)
        repeat(2) { fader.processSilence(silence) }

        val resumed = constantFrame(frames, 2, intArrayOf(-15_000, 9_000))
        val expectedAfterFade = constantFrame(frames, 2, intArrayOf(-15_000, 9_000))
        fader.processReal(resumed)

        assertEquals(0, readSample(resumed, 0, 0, 2))
        assertEquals(0, readSample(resumed, 0, 1, 2))
        assertEquals(-15_000, readSample(resumed, fader.fadeFrames - 1, 0, 2))
        assertEquals(9_000, readSample(resumed, fader.fadeFrames - 1, 1, 2))
        for (frame in fader.fadeFrames until frames) {
            assertEquals(-15_000, readSample(resumed, frame, 0, 2))
            assertEquals(9_000, readSample(resumed, frame, 1, 2))
        }
        for (frame in 0 until fader.fadeFrames) {
            // 淡入期间相对原波形单调向目标增益过渡。
            assertTrue(abs(readSample(resumed, frame, 0, 2)) <= 15_000)
        }
        assertEquals(0, fader.maxBoundaryJump)
        assertEquals(1L, fader.fadeInCount)
        assertEquals(1L, fader.fadeOutCount)
        // 淡入结束后剩余部分与原始输入完全一致。
        val tailStart = fader.fadeFrames * 2 * 2
        assertArrayEquals(expectedAfterFade.copyOfRange(tailStart, expectedAfterFade.size), resumed.copyOfRange(tailStart, resumed.size))
    }

    @Test
    fun multiChannelAndSampleRateUseChannelAwareFadeLength() {
        val sampleRate = 44_100
        for (channels in listOf(1, 2, 4)) {
            val fader = PcmSilenceFader(sampleRate, channels)
            assertEquals(220, fader.fadeFrames)
            val frames = 352
            val values = IntArray(channels) { channel -> 6_000 + channel * 2_500 }
            val real = constantFrame(frames, channels, values)
            fader.processReal(real)
            val silence = ByteArray(frames * channels * 2)
            fader.processSilence(silence)
            for (channel in 0 until channels) {
                assertEquals(values[channel], readSample(silence, 0, channel, channels))
                assertEquals(0, readSample(silence, fader.fadeFrames - 1, channel, channels))
                assertEquals(0, readSample(silence, frames - 1, channel, channels))
            }

            val resumedValues = IntArray(channels) { channel -> -7_000 - channel * 1_500 }
            val resumed = constantFrame(frames, channels, resumedValues)
            fader.processReal(resumed)
            for (channel in 0 until channels) {
                assertEquals(0, readSample(resumed, 0, channel, channels))
                assertEquals(resumedValues[channel], readSample(resumed, fader.fadeFrames - 1, channel, channels))
                assertEquals(resumedValues[channel], readSample(resumed, frames - 1, channel, channels))
            }
            assertTrue("channels=$channels jump=${fader.maxBoundaryJump}", fader.maxBoundaryJump < 5_000)
        }
    }

    @Test
    fun disabledFadeStillMeasuresHardCutBoundaryJump() {
        val fader = PcmSilenceFader(48_000, 2, fadeMs = 0)
        val frames = 352
        val real = constantFrame(frames, 2, intArrayOf(20_000, -10_000))
        fader.processReal(real)
        val silence = ByteArray(frames * 2 * 2)
        fader.processSilence(silence)
        assertEquals(0, readSample(silence, 0, 0, 2))
        assertEquals(20_000, fader.maxBoundaryJump)
        assertEquals(0L, fader.fadeOutCount)
        assertEquals(20_000, maxOf(abs(readSample(real, frames - 1, 0, 2)), abs(readSample(real, frames - 1, 1, 2))))
    }

    @Test
    fun clippingCounterCountsSamplesAtBothRails() {
        val values = intArrayOf(32_767, -32_768, 32_766, -32_767, 0, 1, -1)
        val pcm = ByteArray(values.size * 2)
        values.forEachIndexed { index, value ->
            pcm[index * 2] = (value and 0xFF).toByte()
            pcm[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        assertEquals(3, PcmSilenceFader.countClippedSamples(pcm))
    }
}
