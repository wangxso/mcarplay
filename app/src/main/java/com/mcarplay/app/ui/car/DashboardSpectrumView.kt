package com.mcarplay.app.ui.car

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.mcarplay.app.R
import com.mcarplay.app.audio.AudioSpectrumState
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class DashboardSpectrumStyle(
    val id: String,
) {
    WAVEFORM("waveform"),
    NEON_EQ("neon_eq"),
    ;

    fun next(): DashboardSpectrumStyle = if (this == WAVEFORM) NEON_EQ else WAVEFORM

    companion object {
        fun fromId(id: String?): DashboardSpectrumStyle = entries.firstOrNull { it.id == id } ?: WAVEFORM
    }
}

/**
 * Liquid Glass 18-band audio spectrum visualizer supporting two switchable styles:
 * symmetric rainbow soundwave pills (default) and segmented neon LED equalizer.
 */
internal class DashboardSpectrumView(
    context: Context,
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
) : View(context) {
    private val prefs by lazy { context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    private var palette = DashboardPalette.LIGHT
    private var dark = false
    private var style =
        runCatching {
            DashboardSpectrumStyle.fromId(prefs.getString(KEY_STYLE, null))
        }.getOrDefault(DashboardSpectrumStyle.WAVEFORM)
    private var playingMusic = false
    private var updatesRunning = false
    private var animScheduled = false
    private val handler = Handler(Looper.getMainLooper())
    private val analysisOwner = Any()

    private val rawBands = FloatArray(AudioSpectrumState.BAND_COUNT)
    private val displayBands = FloatArray(AudioSpectrumState.BAND_COUNT)
    private val smoothedSpatialBands = FloatArray(AudioSpectrumState.BAND_COUNT)
    private val peakBands = FloatArray(AudioSpectrumState.BAND_COUNT)

    private var cachedWidth = -1
    private var cachedHeight = -1
    private var cachedPadL = -1
    private var cachedPadR = -1
    private var cachedDark = false
    private var cachedStyle: DashboardSpectrumStyle? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val idlePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT
        }
    private val scratchRect = RectF()
    private val glowRect = RectF()

    private val frameTick =
        object : Runnable {
            override fun run() {
                animScheduled = false
                if (!updatesRunning) return
                val settled = stepFrame()
                invalidate()
                if (updatesRunning && (playingMusic || !settled)) {
                    animScheduled = true
                    handler.postDelayed(this, FRAME_INTERVAL_MS)
                }
            }
        }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = str(R.string.car_widget_spectrum, "Audio spectrum")
        setOnClickListener { toggleStyle() }
    }

    fun currentStyle(): DashboardSpectrumStyle = style

    fun selectStyle(nextStyle: DashboardSpectrumStyle) {
        if (style == nextStyle) return
        style = nextStyle
        runCatching { prefs.edit().putString(KEY_STYLE, style.id).apply() }
        rebuildShaders()
        invalidate()
    }

    fun updateTheme(
        palette: DashboardPalette,
        dark: Boolean,
    ) {
        val changed = this.palette !== palette || this.dark != dark
        this.palette = palette
        this.dark = dark
        if (changed) {
            rebuildShaders()
            invalidate()
        }
    }

    fun setMediaState(playing: Boolean) {
        if (playingMusic == playing) return
        playingMusic = playing
        updateAudioConsumer()
        if (playing && updatesRunning && !animScheduled) {
            animScheduled = true
            handler.post(frameTick)
        }
        invalidate()
    }

    fun startUpdates() {
        if (updatesRunning) return
        updatesRunning = true
        updateAudioConsumer()
        if (!animScheduled && (playingMusic || displayBands.any { it > 0.01f } || peakBands.any { it > 0.01f })) {
            animScheduled = true
            handler.post(frameTick)
        }
    }

    fun stopUpdates() {
        updatesRunning = false
        animScheduled = false
        handler.removeCallbacks(frameTick)
        updateAudioConsumer()
        displayBands.fill(0f)
        peakBands.fill(0f)
    }

    private fun updateAudioConsumer() {
        AudioSpectrumState.setConsumerEnabled(analysisOwner, enabled = updatesRunning && playingMusic)
    }

    fun setBandsForTest(
        playing: Boolean,
        bands: FloatArray,
    ) {
        playingMusic = playing
        val count = minOf(bands.size, displayBands.size)
        for (i in 0 until count) {
            val v = bands[i].coerceIn(0f, 1f)
            displayBands[i] = v
            peakBands[i] = v
        }
        for (i in count until displayBands.size) {
            displayBands[i] = 0f
            peakBands[i] = 0f
        }
        invalidate()
    }

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int,
    ) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShaders()
    }

    override fun onDetachedFromWindow() {
        stopUpdates()
        super.onDetachedFromWindow()
    }

    private fun toggleStyle() {
        selectStyle(style.next())
    }

    internal fun stepFrame(): Boolean {
        val hasLivePcm = playingMusic && AudioSpectrumState.readBands(nowElapsedMs(), rawBands)
        var settled = true

        for (i in displayBands.indices) {
            // A playing MediaSession can have no capturable audio. Decay to rest rather than invent a beat.
            val target = if (hasLivePcm) rawBands[i] else 0f
            val current = displayBands[i]
            val next =
                if (target >= current) {
                    current + (target - current) * 0.56f
                } else {
                    (current - 0.058f).coerceAtLeast(target)
                }
            displayBands[i] = next
            val nextPeak = maxOf(next, (peakBands[i] - 0.022f).coerceAtLeast(0f))
            peakBands[i] = nextPeak
            if (next > 0.01f || nextPeak > 0.01f) settled = false
        }
        return settled
    }

    private fun rebuildShaders() {
        if (width <= 0 || height <= 0) return
        cachedWidth = width
        cachedHeight = height
        cachedPadL = paddingLeft
        cachedPadR = paddingRight
        cachedDark = dark
        cachedStyle = style

        val leftX = paddingLeft.toFloat()
        val rightX = (width - paddingRight).toFloat().coerceAtLeast(leftX + 1f)
        val colors =
            when (style) {
                DashboardSpectrumStyle.WAVEFORM -> if (dark) WAVEFORM_DARK_COLORS else WAVEFORM_LIGHT_COLORS
                DashboardSpectrumStyle.NEON_EQ -> if (dark) NEON_DARK_COLORS else NEON_LIGHT_COLORS
            }
        val glowAlpha = if (dark) 58 else 40
        val glowColors = IntArray(colors.size) { idx -> withAlpha(colors[idx], glowAlpha) }

        fillPaint.shader = LinearGradient(leftX, 0f, rightX, 0f, colors, null, Shader.TileMode.CLAMP)
        glowPaint.shader = LinearGradient(leftX, 0f, rightX, 0f, glowColors, null, Shader.TileMode.CLAMP)
        capPaint.shader = LinearGradient(leftX, 0f, rightX, 0f, colors, null, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        if (availW <= 0f || availH <= 0f) return
        if (cachedWidth != width ||
            cachedHeight != height ||
            cachedPadL != paddingLeft ||
            cachedPadR != paddingRight ||
            cachedDark != dark ||
            cachedStyle != style
        ) {
            rebuildShaders()
        }

        val cx = paddingLeft + availW * 0.5f
        val top = paddingTop.toFloat()

        val chartTop = top + dp(6f)
        val footerReserve = if (playingMusic) dp(6f) else (availH * 0.16f).coerceIn(dp(18f), dp(26f))
        val chartBottom = top + availH - footerReserve
        val chartH = (chartBottom - chartTop).coerceAtLeast(dp(36f))

        when (style) {
            DashboardSpectrumStyle.WAVEFORM -> drawWaveformStyle(canvas, availW, chartTop, chartBottom, chartH)
            DashboardSpectrumStyle.NEON_EQ -> drawNeonEqStyle(canvas, availW, chartTop, chartBottom, chartH)
        }

        if (!playingMusic) {
            idlePaint.textSize = (availH * 0.10f).coerceIn(dp(11f), dp(14f))
            idlePaint.color = palette.muted
            val fm = idlePaint.fontMetrics
            val y = top + availH - footerReserve * 0.45f - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(str(R.string.car_music_idle, "Nothing playing"), cx, y, idlePaint)
        }
    }

    private fun drawWaveformStyle(
        canvas: Canvas,
        availW: Float,
        chartTop: Float,
        chartBottom: Float,
        chartH: Float,
    ) {
        val count = displayBands.size
        val slotW = availW / count
        val barW = (slotW * 0.54f).coerceIn(dp(4.5f), dp(12f))
        val cornerR = barW * 0.5f
        val centerY = (chartTop + chartBottom) * 0.5f
        val maxHalfH = (chartH * 0.47f).coerceAtLeast(dp(12f))
        val minHalfH = maxOf(barW * 0.55f, dp(3f))
        val glowPad = dp(2.5f)
        val denom = (count - 1).coerceAtLeast(1)

        // Spatial 3-tap blur gives adjacent capsules an organic soundwave silhouette.
        for (i in 0 until count) {
            val prev = displayBands[(i - 1).coerceAtLeast(0)]
            val curr = displayBands[i]
            val next = displayBands[(i + 1).coerceAtMost(count - 1)]
            val norm = i.toFloat() / denom
            val edgeEnvelope = 0.50f + 0.50f * sin(norm * PI).toFloat().pow(0.55f)
            val blended = ((prev * 0.22f + curr * 0.56f + next * 0.22f) * edgeEnvelope).coerceIn(0f, 1f)
            smoothedSpatialBands[i] = blended
        }

        for (i in 0 until count) {
            val level = smoothedSpatialBands[i]
            val halfH = minHalfH + (maxHalfH - minHalfH) * level
            val bx = paddingLeft + i * slotW + (slotW - barW) * 0.5f
            val barTop = centerY - halfH
            val barBottom = centerY + halfH

            if (level > 0.04f) {
                glowRect.set(bx - glowPad, barTop - glowPad * 0.6f, bx + barW + glowPad, barBottom + glowPad * 0.6f)
                val glowR = (barW + glowPad * 2f) * 0.5f
                canvas.drawRoundRect(glowRect, glowR, glowR, glowPaint)
            }
            scratchRect.set(bx, barTop, bx + barW, barBottom)
            canvas.drawRoundRect(scratchRect, cornerR, cornerR, fillPaint)
        }
    }

    private fun drawNeonEqStyle(
        canvas: Canvas,
        availW: Float,
        chartTop: Float,
        chartBottom: Float,
        chartH: Float,
    ) {
        val count = displayBands.size
        val slotW = availW / count
        val barW = (slotW * 0.68f).coerceIn(dp(5f), dp(16f))
        val segRadius = dp(1.8f)
        val approxStep = dp(6.2f)
        val segmentCount = (chartH / approxStep).toInt().coerceIn(8, 22)
        val cellH = chartH / segmentCount
        val segH = (cellH - dp(2.0f)).coerceAtLeast(dp(2.4f))
        val glowPad = dp(2.0f)

        for (i in 0 until count) {
            val level = displayBands[i].coerceIn(0f, 1f)
            val activeSegs =
                if (level <= 0.015f) {
                    if (playingMusic) 1 else 0
                } else {
                    (level * segmentCount).roundToInt().coerceIn(1, segmentCount)
                }
            val bx = paddingLeft + i * slotW + (slotW - barW) * 0.5f

            if (activeSegs > 0) {
                val activeTop = chartBottom - activeSegs * cellH + (cellH - segH)
                glowRect.set(bx - glowPad, activeTop - glowPad, bx + barW + glowPad, chartBottom + glowPad * 0.5f)
                canvas.drawRoundRect(glowRect, segRadius * 1.5f, segRadius * 1.5f, glowPaint)

                for (seg in 0 until activeSegs) {
                    val segBottom = chartBottom - seg * cellH
                    val segTop = segBottom - segH
                    scratchRect.set(bx, segTop, bx + barW, segBottom)
                    canvas.drawRoundRect(scratchRect, segRadius, segRadius, fillPaint)
                }
            } else {
                // Resting idle baseline cap so paused state remains sleek without ugly gray grids.
                val baseTop = chartBottom - segH * 0.7f
                scratchRect.set(bx, baseTop, bx + barW, chartBottom)
                canvas.drawRoundRect(scratchRect, segRadius, segRadius, glowPaint)
            }

            val peak = peakBands[i].coerceIn(0f, 1f)
            if (peak > 0.05f) {
                val peakSeg = (peak * segmentCount).toInt().coerceIn(0, segmentCount - 1)
                if (peakSeg >= activeSegs) {
                    val capBottom = chartBottom - peakSeg * cellH
                    val capTop = capBottom - segH * 0.72f
                    scratchRect.set(bx, capTop, bx + barW, capBottom)
                    canvas.drawRoundRect(scratchRect, segRadius, segRadius, capPaint)
                }
            }
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun str(
        resId: Int,
        fallback: String,
    ): String = runCatching { context.getString(resId) }.getOrDefault(fallback)

    private fun withAlpha(
        color: Int,
        alpha: Int,
    ): Int = (alpha.coerceIn(0, 255) shl 24) or (color and 0x00ffffff)

    private companion object {
        const val PREFS_NAME = "dashboard_spectrum"
        const val KEY_STYLE = "style"
        const val FRAME_INTERVAL_MS = 33L

        val WAVEFORM_DARK_COLORS =
            intArrayOf(
                0xFFFFFAF2.toInt(),
                0xFFFFE59E.toInt(),
                0xFFFFB792.toInt(),
                0xFFFF8EC2.toInt(),
                0xFFCA8BFF.toInt(),
                0xFF7E6BFF.toInt(),
                0xFF5DC8FF.toInt(),
                0xFF4BE6B8.toInt(),
            )
        val WAVEFORM_LIGHT_COLORS =
            intArrayOf(
                0xFFE69F24.toInt(),
                0xFFF07855.toInt(),
                0xFFE84F97.toInt(),
                0xFFA252F2.toInt(),
                0xFF5B5CE6.toInt(),
                0xFF2196F3.toInt(),
                0xFF12B89A.toInt(),
            )
        val NEON_DARK_COLORS =
            intArrayOf(
                0xFF34F5FF.toInt(),
                0xFF3D8BFF.toInt(),
                0xFF8E54FF.toInt(),
                0xFFFF4FD8.toInt(),
            )
        val NEON_LIGHT_COLORS =
            intArrayOf(
                0xFF00B8D4.toInt(),
                0xFF2962FF.toInt(),
                0xFF7B3FE4.toInt(),
                0xFFD81B9B.toInt(),
            )
    }
}
