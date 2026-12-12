package com.mcarplay.app.ui.car

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.View
import com.mcarplay.app.R
import kotlin.math.cos
import kotlin.math.sin

/** Liquid Glass live weather widget with Canvas vector weather icons and cached offline fallback. */
internal class DashboardWeatherView(
    context: Context,
    private val repository: DashboardWeatherRepository = DashboardWeatherRepository(context.applicationContext),
) : View(context) {
    private var palette = DashboardPalette.LIGHT
    private var dark = false
    private var snapshot: DashboardWeatherSnapshot? = repository.cached()
    private var noPermission = false
    private var loading = false
    private var updatesRunning = false
    private val handler = Handler(Looper.getMainLooper())

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
    private val tempPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.RIGHT
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        }
    private val conditionPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    private val detailPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT
        }
    private val hintPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    private val scratchRect = RectF()
    private val scratchPath = Path()

    private val periodicRefreshRunnable =
        object : Runnable {
            override fun run() {
                if (!updatesRunning) return
                requestRefresh(force = false)
                handler.postDelayed(this, REFRESH_INTERVAL_MS)
            }
        }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = str(R.string.car_widget_weather, "Live weather")
        setOnClickListener { requestRefresh(force = true) }
    }

    fun updateTheme(
        palette: DashboardPalette,
        dark: Boolean,
    ) {
        this.palette = palette
        this.dark = dark
        invalidate()
    }

    fun startUpdates() {
        if (updatesRunning) return
        updatesRunning = true
        snapshot = repository.cached() ?: snapshot
        handler.removeCallbacks(periodicRefreshRunnable)
        requestRefresh(force = false)
        handler.postDelayed(periodicRefreshRunnable, REFRESH_INTERVAL_MS)
    }

    fun stopUpdates() {
        updatesRunning = false
        handler.removeCallbacks(periodicRefreshRunnable)
    }

    fun refreshNow() {
        requestRefresh(force = true)
    }

    fun setSnapshotForTest(
        snapshot: DashboardWeatherSnapshot?,
        noPermission: Boolean = false,
        loading: Boolean = false,
    ) {
        this.snapshot = snapshot
        this.noPermission = noPermission
        this.loading = loading
        invalidate()
    }

    override fun onDetachedFromWindow() {
        stopUpdates()
        super.onDetachedFromWindow()
    }

    private fun requestRefresh(force: Boolean) {
        if (!repository.hasLocationPermission()) {
            noPermission = true
            loading = false
            invalidate()
            return
        }
        noPermission = false
        if (snapshot == null || force) {
            loading = true
            invalidate()
        }
        repository.refresh(force = force) { result ->
            post {
                loading = false
                when (result) {
                    DashboardWeatherLoadResult.NoPermission -> noPermission = true
                    is DashboardWeatherLoadResult.Ready -> {
                        noPermission = false
                        snapshot = result.snapshot
                    }

                    is DashboardWeatherLoadResult.Error -> {
                        noPermission = false
                        if (result.cached != null) snapshot = result.cached
                    }
                }
                invalidate()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        if (availW <= 0f || availH <= 0f) return

        val data = snapshot
        if (data == null) {
            drawEmptyState(canvas, availW, availH)
            return
        }

        val cx = paddingLeft + availW * 0.5f
        val top = paddingTop.toFloat()
        val headerH = availH * 0.52f
        val iconSize = minOf(availW * 0.34f, headerH * 0.80f).coerceAtLeast(dp(36f))
        val iconCx = paddingLeft + availW * 0.27f
        val iconCy = top + headerH * 0.54f
        drawWeatherSymbol(canvas, data.kind, iconCx, iconCy, iconSize)

        val tempText = "${data.tempC}°"
        var tempSize = minOf(headerH * 0.68f, availW * 0.32f).coerceIn(dp(26f), dp(58f))
        tempPaint.textSize = tempSize
        val maxTempW = availW * 0.44f
        val measuredTemp = tempPaint.measureText(tempText)
        if (measuredTemp > maxTempW && measuredTemp > 0f) {
            tempSize *= maxTempW / measuredTemp
            tempPaint.textSize = tempSize
        }
        tempPaint.color = palette.text
        val tempShadow = if (dark) 0x99000000.toInt() else 0xaaffffff.toInt()
        tempPaint.setShadowLayer(dp(2f), 0f, dp(1f), tempShadow)
        val tempFm = tempPaint.fontMetrics
        val tempBaseline = iconCy - (tempFm.ascent + tempFm.descent) * 0.5f
        canvas.drawText(tempText, paddingLeft + availW * 0.88f, tempBaseline, tempPaint)

        val kindLabel = str(data.kind.labelRes, data.kind.name)
        val conditionLine = "$kindLabel  ${data.lowC}° / ${data.highC}°"
        conditionPaint.textSize = (availH * 0.125f).coerceIn(dp(13f), dp(18f))
        conditionPaint.color = palette.text
        val condY = top + headerH + (availH * 0.16f)
        val condFm = conditionPaint.fontMetrics
        canvas.drawText(conditionLine, cx, condY - (condFm.ascent + condFm.descent) * 0.5f, conditionPaint)

        val secondaryMetric =
            if (data.precipProbPct != null && data.precipProbPct > 0) {
                str(R.string.car_weather_rain_prob, "${data.precipProbPct}%", data.precipProbPct)
            } else {
                str(
                    R.string.car_weather_feels_humidity,
                    "${data.apparentTempC}° · ${data.humidityPct}%",
                    data.apparentTempC,
                    data.humidityPct,
                )
            }
        val detailLine =
            if (!data.city.isNullOrBlank()) {
                "${data.city} · $secondaryMetric"
            } else {
                secondaryMetric
            }
        detailPaint.textSize = (availH * 0.10f).coerceIn(dp(11f), dp(15f))
        detailPaint.color = palette.muted
        val detailY = top + headerH + (availH * 0.34f)
        val detailFm = detailPaint.fontMetrics
        canvas.drawText(detailLine, cx, detailY - (detailFm.ascent + detailFm.descent) * 0.5f, detailPaint)
    }

    private fun drawEmptyState(
        canvas: Canvas,
        availW: Float,
        availH: Float,
    ) {
        val cx = paddingLeft + availW * 0.5f
        val iconCy = paddingTop + availH * 0.40f
        drawWeatherSymbol(
            canvas,
            if (loading) DashboardWeatherKind.CLEAR else DashboardWeatherKind.PARTLY_CLOUDY,
            cx,
            iconCy,
            minOf(availW, availH) * 0.34f,
        )
        val message =
            when {
                noPermission -> str(R.string.car_weather_need_location, "Grant location permission")
                loading -> str(R.string.car_weather_loading, "Loading weather...")
                else -> str(R.string.car_weather_retry, "Tap to retry")
            }
        hintPaint.textSize = (availH * 0.11f).coerceIn(dp(12f), dp(16f))
        hintPaint.color = palette.muted
        val fm = hintPaint.fontMetrics
        canvas.drawText(message, cx, paddingTop + availH * 0.72f - (fm.ascent + fm.descent) * 0.5f, hintPaint)
    }

    private fun drawWeatherSymbol(
        canvas: Canvas,
        kind: DashboardWeatherKind,
        cx: Float,
        cy: Float,
        size: Float,
    ) {
        val sunColor = 0xffffc44d.toInt()
        val cloudColor = if (dark) 0xffeef6ff.toInt() else 0xffffffff.toInt()
        val cloudShadowColor = if (dark) 0xffc6d7ea.toInt() else 0xffd7e3f0.toInt()
        when (kind) {
            DashboardWeatherKind.CLEAR -> drawSun(canvas, cx, cy, size * 0.25f, sunColor)
            DashboardWeatherKind.PARTLY_CLOUDY -> {
                drawSun(canvas, cx + size * 0.16f, cy - size * 0.14f, size * 0.18f, sunColor)
                drawCloud(canvas, cx - size * 0.04f, cy + size * 0.08f, size * 0.72f, cloudColor, cloudShadowColor)
            }

            DashboardWeatherKind.CLOUDY -> {
                drawCloud(canvas, cx, cy + size * 0.02f, size * 0.78f, cloudColor, cloudShadowColor)
            }

            DashboardWeatherKind.FOG -> {
                drawCloud(canvas, cx, cy - size * 0.08f, size * 0.68f, cloudColor, cloudShadowColor)
                strokePaint.color = palette.muted
                strokePaint.strokeWidth = size * 0.06f
                canvas.drawLine(cx - size * 0.28f, cy + size * 0.22f, cx + size * 0.28f, cy + size * 0.22f, strokePaint)
                canvas.drawLine(cx - size * 0.20f, cy + size * 0.33f, cx + size * 0.24f, cy + size * 0.33f, strokePaint)
            }

            DashboardWeatherKind.DRIZZLE,
            DashboardWeatherKind.RAIN,
            -> {
                drawCloud(canvas, cx, cy - size * 0.09f, size * 0.72f, cloudColor, cloudShadowColor)
                strokePaint.color = palette.accent
                strokePaint.strokeWidth = size * 0.055f
                val drops = if (kind == DashboardWeatherKind.RAIN) 3 else 2
                for (i in 0 until drops) {
                    val dx = cx + (i - (drops - 1) * 0.5f) * size * 0.18f
                    canvas.drawLine(dx, cy + size * 0.18f, dx - size * 0.06f, cy + size * 0.34f, strokePaint)
                }
            }

            DashboardWeatherKind.SNOW -> {
                drawCloud(canvas, cx, cy - size * 0.09f, size * 0.72f, cloudColor, cloudShadowColor)
                fillPaint.color = if (dark) 0xffeef7ff.toInt() else palette.accent
                for (i in -1..1) {
                    val fx = cx + i * size * 0.18f
                    val fy = cy + size * (if (i == 0) 0.29f else 0.23f)
                    canvas.drawCircle(fx, fy, size * 0.045f, fillPaint)
                }
            }

            DashboardWeatherKind.THUNDERSTORM -> {
                drawCloud(canvas, cx, cy - size * 0.10f, size * 0.72f, cloudColor, cloudShadowColor)
                fillPaint.color = sunColor
                scratchPath.reset()
                scratchPath.moveTo(cx + size * 0.04f, cy + size * 0.10f)
                scratchPath.lineTo(cx - size * 0.10f, cy + size * 0.26f)
                scratchPath.lineTo(cx + size * 0.01f, cy + size * 0.26f)
                scratchPath.lineTo(cx - size * 0.05f, cy + size * 0.41f)
                scratchPath.lineTo(cx + size * 0.11f, cy + size * 0.22f)
                scratchPath.lineTo(cx, cy + size * 0.22f)
                scratchPath.close()
                canvas.drawPath(scratchPath, fillPaint)
            }
        }
    }

    private fun drawSun(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        color: Int,
    ) {
        fillPaint.color = color
        canvas.drawCircle(cx, cy, radius, fillPaint)
        strokePaint.color = color
        strokePaint.strokeWidth = radius * 0.24f
        val innerR = radius * 1.38f
        val outerR = radius * 1.72f
        for (i in 0 until 8) {
            val angle = i * (Math.PI / 4.0)
            val dx = cos(angle).toFloat()
            val dy = sin(angle).toFloat()
            canvas.drawLine(cx + dx * innerR, cy + dy * innerR, cx + dx * outerR, cy + dy * outerR, strokePaint)
        }
    }

    private fun drawCloud(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        w: Float,
        topColor: Int,
        outlineColor: Int,
    ) {
        val baseTop = cy - w * 0.05f
        val baseBottom = cy + w * 0.22f
        fillPaint.color = topColor
        canvas.drawCircle(cx - w * 0.14f, cy - w * 0.04f, w * 0.19f, fillPaint)
        canvas.drawCircle(cx + w * 0.10f, cy - w * 0.10f, w * 0.23f, fillPaint)
        scratchRect.set(cx - w * 0.36f, baseTop, cx + w * 0.36f, baseBottom)
        canvas.drawRoundRect(scratchRect, w * 0.14f, w * 0.14f, fillPaint)
        strokePaint.color = outlineColor
        strokePaint.strokeWidth = w * 0.03f
        canvas.drawRoundRect(scratchRect, w * 0.14f, w * 0.14f, strokePaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun str(
        resId: Int,
        fallback: String,
        vararg args: Any,
    ): String =
        runCatching {
            if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
        }.getOrDefault(fallback)

    private companion object {
        const val REFRESH_INTERVAL_MS = 20 * 60_000L
    }
}
