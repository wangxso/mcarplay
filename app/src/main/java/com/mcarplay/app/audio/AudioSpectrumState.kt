package com.mcarplay.app.audio

import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

private const val PCM_FRAME_BYTES = 4 // PCM16 LE stereo
internal const val SPECTRUM_WINDOW_FRAMES = 2048
private const val SPECTRUM_WINDOW_BYTES = SPECTRUM_WINDOW_FRAMES * PCM_FRAME_BYTES
private const val SILENCE_RMS_FLOOR = 0.0012f
private val BAND_CENTERS_HZ =
    floatArrayOf(55f, 80f, 115f, 165f, 230f, 320f, 450f, 630f, 880f, 1220f, 1680f, 2300f, 3150f, 4300f, 5800f, 7600f, 9500f, 11500f)
private val BAND_UPPER_EDGES_HZ =
    FloatArray(BAND_CENTERS_HZ.size) { i ->
        if (i == BAND_CENTERS_HZ.lastIndex) 15_000f else sqrt(BAND_CENTERS_HZ[i] * BAND_CENTERS_HZ[i + 1])
    }
private val HANN_SCALE = DoubleArray(SPECTRUM_WINDOW_FRAMES) { hann(it, SPECTRUM_WINDOW_FRAMES) }
private val FFT_REVERSED = IntArray(SPECTRUM_WINDOW_FRAMES) { Integer.reverse(it) ushr (32 - 11) }
private val FFT_COS = DoubleArray(SPECTRUM_WINDOW_FRAMES / 2) { cos(-2.0 * PI * it / SPECTRUM_WINDOW_FRAMES) }
private val FFT_SIN = DoubleArray(SPECTRUM_WINDOW_FRAMES / 2) { sin(-2.0 * PI * it / SPECTRUM_WINDOW_FRAMES) }

private fun hann(
    index: Int,
    frameCount: Int,
): Double = if (frameCount <= 2) 1.0 else 0.5 * (1.0 - cos(2.0 * PI * index / (frameCount - 1)))

private fun pcm16(
    pcm: ByteArray,
    offset: Int,
): Int = (pcm[offset + 1].toInt() shl 8) or (pcm[offset].toInt() and 0xff)

internal fun computeSpectrumBands(
    pcm: ByteArray,
    length: Int,
    sampleRate: Int,
    out: FloatArray,
) {
    SpectrumAnalyzer().compute(pcm, length, sampleRate, out)
}

/** Fixed-size Hann-windowed FFT. Integrate contiguous bins, including between band centers. */
private class SpectrumAnalyzer {
    private val real = DoubleArray(SPECTRUM_WINDOW_FRAMES)
    private val imag = DoubleArray(SPECTRUM_WINDOW_FRAMES)
    private val powers = DoubleArray(BAND_CENTERS_HZ.size)

    fun compute(
        pcm: ByteArray,
        length: Int,
        sampleRate: Int,
        out: FloatArray,
    ) {
        out.fill(0f)
        val frames = length.coerceIn(0, pcm.size) / PCM_FRAME_BYTES
        val n = minOf(frames, SPECTRUM_WINDOW_FRAMES)
        if (out.isEmpty() || n <= 0 || sampleRate <= 0) return
        real.fill(0.0)
        imag.fill(0.0)
        powers.fill(0.0)
        val start = (frames - n) * PCM_FRAME_BYTES
        for (i in 0 until n) {
            val at = start + i * PCM_FRAME_BYTES
            val mono = (pcm16(pcm, at) + pcm16(pcm, at + 2)) / 65_536.0
            real[FFT_REVERSED[i]] = mono * if (n == SPECTRUM_WINDOW_FRAMES) HANN_SCALE[i] else hann(i, n)
        }
        transform()
        var band = 0
        val binHz = sampleRate.toFloat() / SPECTRUM_WINDOW_FRAMES
        val upperHz = minOf(sampleRate * 0.48f, BAND_UPPER_EDGES_HZ.last())
        for (bin in 1 until SPECTRUM_WINDOW_FRAMES / 2) { // exclude DC
            val hz = bin * binHz
            if (hz >= upperHz) break
            if (hz < 35f) continue
            while (hz >= BAND_UPPER_EDGES_HZ[band]) band++
            powers[band] += real[bin] * real[bin] + imag[bin] * imag[bin]
        }
        // With a partial/zero-padded window the same energy is spread over more bins.
        val scale = 2.4 / sqrt(n.toDouble() * SPECTRUM_WINDOW_FRAMES)
        val count = minOf(out.size, powers.size)
        for (i in 0 until count) {
            val rms = (sqrt(powers[i]) * scale).toFloat()
            if (rms < SILENCE_RMS_FLOOR) continue
            val tilt = 1f + (i.toFloat() / (BAND_CENTERS_HZ.size - 1)) * 2.4f
            out[i] = (ln(1f + rms * tilt * 32f) / ln(33f)).coerceIn(0f, 1f)
        }
    }

    private fun transform() {
        var size = 2
        while (size <= SPECTRUM_WINDOW_FRAMES) {
            val half = size / 2
            val stride = SPECTRUM_WINDOW_FRAMES / size
            for (start in real.indices step size) {
                for (j in 0 until half) {
                    val i = start + j
                    val k = i + half
                    val angle = j * stride
                    val r = real[k] * FFT_COS[angle] - imag[k] * FFT_SIN[angle]
                    val q = real[k] * FFT_SIN[angle] + imag[k] * FFT_COS[angle]
                    real[k] = real[i] - r
                    imag[k] = imag[i] - q
                    real[i] += r
                    imag[i] += q
                }
            }
            size *= 2
        }
    }
}

/** One currently visible, playing visualization consumes PCM. Audio playback does not depend on this state. */
internal object AudioSpectrumState {
    const val BAND_COUNT = 18
    private const val MIN_PUBLISH_INTERVAL_MS = 33L
    private const val STALE_AFTER_MS = 350L
    private const val PCM_GAP_MS = 150L
    private const val AGC_MIN_PEAK = 0.22f
    private const val AGC_DECAY = 0.985f

    private val lock = Any()
    private val analyzer = SpectrumAnalyzer()
    private val spectrumPcm = ByteArray(SPECTRUM_WINDOW_BYTES)
    private var spectrumBytes = 0
    private val rawBands = FloatArray(BAND_COUNT)
    private val bands = FloatArray(BAND_COUNT)
    private var agcPeak = AGC_MIN_PEAK
    private var currentSampleRate = 0
    private var lastInputMs = -1L
    private var lastPublishMs = -1L

    @Volatile
    private var owner: Any? = null

    fun setConsumerEnabled(
        owner: Any,
        enabled: Boolean,
    ) {
        synchronized(lock) {
            if ((this.owner === owner) == enabled) return
            this.owner = if (enabled) owner else null
            resetInputLocked()
        }
    }

    fun publishPcm(
        pcm: ByteArray,
        length: Int,
        sampleRate: Int,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ) {
        if (owner == null || sampleRate <= 0) return // No analysis when weather, driving card or paused.
        val size = length.coerceIn(0, pcm.size) / PCM_FRAME_BYTES * PCM_FRAME_BYTES
        if (size == 0) return
        synchronized(lock) {
            if (owner == null) return
            if (currentSampleRate != sampleRate || (lastInputMs >= 0L && nowMs - lastInputMs !in 0L..PCM_GAP_MS)) {
                resetInputLocked()
            }
            currentSampleRate = sampleRate
            lastInputMs = nowMs
            appendSpectrumPcm(pcm, size)
            if (lastPublishMs >= 0L && nowMs - lastPublishMs < MIN_PUBLISH_INTERVAL_MS) return
            publishSpectrumLocked(sampleRate)
            lastPublishMs = nowMs
        }
    }

    fun readBands(
        nowMs: Long,
        out: FloatArray,
    ): Boolean =
        synchronized(lock) {
            if (owner == null || !isFreshLocked(nowMs)) return false
            bands.copyInto(out, endIndex = minOf(out.size, bands.size))
            true
        }

    /** AudioSender may restart while the dashboard stays visible. Reset audio, not the consumer. */
    fun reset() {
        synchronized(lock) { resetInputLocked() }
    }

    private fun isFreshLocked(nowMs: Long): Boolean = lastPublishMs >= 0L && nowMs - lastPublishMs in 0L..STALE_AFTER_MS

    private fun resetInputLocked() {
        spectrumBytes = 0
        bands.fill(0f)
        agcPeak = AGC_MIN_PEAK
        currentSampleRate = 0
        lastInputMs = -1L
        lastPublishMs = -1L
    }

    private fun appendSpectrumPcm(
        pcm: ByteArray,
        size: Int,
    ) {
        val added = minOf(size, spectrumPcm.size)
        val keep = minOf(spectrumBytes, spectrumPcm.size - added)
        if (keep > 0 && keep != spectrumBytes) {
            spectrumPcm.copyInto(spectrumPcm, startIndex = spectrumBytes - keep, endIndex = spectrumBytes)
        }
        pcm.copyInto(spectrumPcm, destinationOffset = keep, startIndex = size - added, endIndex = size)
        spectrumBytes = keep + added
    }

    private fun publishSpectrumLocked(sampleRate: Int) {
        analyzer.compute(spectrumPcm, spectrumBytes, sampleRate, rawBands)
        val framePeak = rawBands.maxOrNull() ?: 0f
        agcPeak = maxOf(framePeak, agcPeak * AGC_DECAY).coerceAtLeast(AGC_MIN_PEAK)
        for (i in bands.indices) {
            val norm = (rawBands[i] / agcPeak).coerceIn(0f, 1f)
            val target = sqrt(norm) * 0.85f + norm * 0.15f
            val prev = bands[i]
            bands[i] = prev + (target - prev) * if (target >= prev) 0.72f else 0.38f
        }
    }
}
