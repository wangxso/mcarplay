package com.mcarplay.app.ui.car

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.core.content.ContextCompat
import com.mcarplay.app.R
import java.util.Locale
import kotlin.math.roundToInt

internal fun filterDrivingSpeedKmh(
    speedMps: Float,
    hasSpeed: Boolean,
    accuracyMeters: Float? = null,
    speedAccuracyMps: Float? = null,
): Int {
    if (!hasSpeed || speedMps <= 0f) return 0
    val kmh = speedMps * 3.6f
    if (kmh < 3.5f) return 0
    if (accuracyMeters != null && accuracyMeters > 30f && kmh < 10f) return 0
    if (speedAccuracyMps != null && speedAccuracyMps > 0f && speedMps <= speedAccuracyMps * 1.15f && kmh < 8f) return 0
    return kmh.roundToInt().coerceIn(0, 299)
}

internal fun speedKmhFromMps(
    speedMps: Float,
    hasSpeed: Boolean,
): Int = filterDrivingSpeedKmh(speedMps, hasSpeed)

internal fun isFreshLocationFix(
    fixAgeMs: Long,
    maxAgeMs: Long = 5_000L,
): Boolean = fixAgeMs in 0L..maxAgeMs

internal fun compassDirectionIndex(bearingDeg: Float): Int = (((((bearingDeg % 360f) + 360f) % 360f) + 22.5f) / 45f).toInt() % 8

internal fun formatTripDuration(elapsedMs: Long): String {
    val totalSeconds = (elapsedMs / 1_000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%dh %02dm", hours, minutes)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

/** Liquid Glass 240° GPS speedometer, compass heading, and session trip timer. */
internal class DashboardDrivingView(
    context: Context,
    private val sessionStartedAtMs: Long = SystemClock.elapsedRealtime(),
    private val nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
) : View(context) {
    private var palette = DashboardPalette.LIGHT
    private var dark = false
    private var hasPermission = hasFineLocationPermission()
    private var speedKmh = 0
    private var compassIdx: Int? = null
    private var lastFixElapsedMs = 0L
    private var updatesRunning = false
    private var gpsListening = false
    private var lastDurationText = ""
    private val handler = Handler(Looper.getMainLooper())

    private val trackPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    private val arcPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    private val arcGlowPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    private val speedPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    private val unitPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT
        }
    private val metaPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    private val arcRect = RectF()

    private val locationListener =
        LocationListener { location ->
            updateFromLocation(location)
        }

    private val durationTicker =
        object : Runnable {
            override fun run() {
                if (!updatesRunning) return
                var changed = checkStalenessLocked()
                val nextText = formatTripDuration(nowElapsedMs() - sessionStartedAtMs)
                if (nextText != lastDurationText) {
                    lastDurationText = nextText
                    changed = true
                }
                if (changed) invalidate()
                handler.postDelayed(this, 1_000L)
            }
        }

    init {
        contentDescription = str(R.string.car_widget_driving, "Driving gauge")
    }

    fun updateTheme(
        palette: DashboardPalette,
        dark: Boolean,
    ) {
        this.palette = palette
        this.dark = dark
        invalidate()
    }

    @SuppressLint("MissingPermission")
    fun startUpdates() {
        if (updatesRunning) return
        updatesRunning = true
        hasPermission = hasFineLocationPermission()
        speedKmh = 0
        compassIdx = null
        lastFixElapsedMs = 0L
        lastDurationText = formatTripDuration(nowElapsedMs() - sessionStartedAtMs)
        handler.removeCallbacks(durationTicker)
        handler.postDelayed(durationTicker, 1_000L)
        if (hasPermission && !gpsListening) {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (manager != null) {
                runCatching {
                    val last = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    if (last != null && isFreshLocation(last)) {
                        updateFromLocation(last)
                    }
                    if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                        manager.requestLocationUpdates(
                            LocationManager.GPS_PROVIDER,
                            1_000L,
                            0f,
                            locationListener,
                            Looper.getMainLooper(),
                        )
                        gpsListening = true
                    }
                }
            }
        }
        invalidate()
    }

    fun stopUpdates() {
        updatesRunning = false
        handler.removeCallbacks(durationTicker)
        if (gpsListening) {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (manager != null) {
                runCatching { manager.removeUpdates(locationListener) }
            }
            gpsListening = false
        }
    }

    fun setDrivingStateForTest(
        hasPermission: Boolean,
        speedKmh: Int,
        compassIdx: Int?,
    ) {
        this.hasPermission = hasPermission
        this.speedKmh = speedKmh.coerceIn(0, 299)
        this.compassIdx = compassIdx
        this.lastFixElapsedMs = if (hasPermission && (speedKmh > 0 || compassIdx != null)) nowElapsedMs() else 0L
        this.lastDurationText = formatTripDuration(nowElapsedMs() - sessionStartedAtMs)
        invalidate()
    }

    internal fun checkStalenessNow(): Boolean {
        val changed = checkStalenessLocked()
        if (changed) invalidate()
        return changed
    }

    private fun checkStalenessLocked(): Boolean {
        if (lastFixElapsedMs > 0L && nowElapsedMs() - lastFixElapsedMs > FIX_STALE_TIMEOUT_MS) {
            lastFixElapsedMs = 0L
            if (speedKmh != 0 || compassIdx != null) {
                speedKmh = 0
                compassIdx = null
                return true
            }
        }
        return false
    }

    private fun isFreshLocation(location: Location): Boolean {
        val elapsedNanos = runCatching { location.elapsedRealtimeNanos }.getOrDefault(0L)
        val ageMs =
            if (elapsedNanos > 0L) {
                nowElapsedMs() - elapsedNanos / 1_000_000L
            } else {
                System.currentTimeMillis() - location.time
            }
        return isFreshLocationFix(ageMs, MAX_INITIAL_FIX_AGE_MS)
    }

    override fun onDetachedFromWindow() {
        stopUpdates()
        super.onDetachedFromWindow()
    }

    private fun updateFromLocation(location: Location) {
        val accuracyMeters = if (location.hasAccuracy()) location.accuracy else null
        val speedAccuracyMps =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    if (location.hasSpeedAccuracy()) location.speedAccuracyMetersPerSecond else null
                }.getOrNull()
            } else {
                null
            }
        val bearingAccuracyDeg =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    if (location.hasBearingAccuracy()) location.bearingAccuracyDegrees else null
                }.getOrNull()
            } else {
                null
            }
        val nextSpeed = filterDrivingSpeedKmh(location.speed, location.hasSpeed(), accuracyMeters, speedAccuracyMps)
        val nextCompass =
            if (nextSpeed >= 4 && location.hasBearing() && (bearingAccuracyDeg == null || bearingAccuracyDeg <= 45f)) {
                compassDirectionIndex(location.bearing)
            } else {
                null
            }
        lastFixElapsedMs = nowElapsedMs()
        if (nextSpeed != speedKmh || nextCompass != compassIdx) {
            speedKmh = nextSpeed
            compassIdx = nextCompass
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        if (availW <= 0f || availH <= 0f) return

        val cx = paddingLeft + availW * 0.5f
        val footerH = (availH * 0.16f).coerceIn(dp(20f), dp(30f))
        val gaugeH = (availH - footerH - dp(4f)).coerceAtLeast(dp(48f))
        val radius = minOf(availW * 0.40f, gaugeH * 0.48f).coerceAtLeast(dp(26f))
        val cy = paddingTop + gaugeH * 0.54f
        val strokeW = (radius * 0.13f).coerceIn(dp(5f), dp(10f))

        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        trackPaint.color = if (dark) 0x33ffffff else 0x26162c45
        trackPaint.strokeWidth = strokeW
        canvas.drawArc(arcRect, 150f, 240f, false, trackPaint)

        val ratio = (speedKmh / MAX_GAUGE_KMH).coerceIn(0f, 1f)
        val activeColor =
            when {
                speedKmh >= 120 -> 0xffff6b6b.toInt()
                speedKmh >= 100 -> 0xffffb74d.toInt()
                else -> palette.accent
            }
        if (hasPermission && ratio > 0f) {
            val sweep = 240f * ratio
            arcGlowPaint.color = withAlpha(activeColor, if (dark) 64 else 48)
            arcGlowPaint.strokeWidth = strokeW * 1.8f
            canvas.drawArc(arcRect, 150f, sweep, false, arcGlowPaint)

            arcPaint.color = activeColor
            arcPaint.strokeWidth = strokeW
            canvas.drawArc(arcRect, 150f, sweep, false, arcPaint)
        }

        val speedText = if (hasPermission) speedKmh.toString() else "--"
        speedPaint.textSize = (radius * 0.88f).coerceIn(dp(24f), dp(52f))
        speedPaint.color = palette.text
        val shadow = if (dark) 0x99000000.toInt() else 0xaaffffff.toInt()
        speedPaint.setShadowLayer(dp(2f), 0f, dp(1f), shadow)
        val speedFm = speedPaint.fontMetrics
        canvas.drawText(speedText, cx, cy - (speedFm.ascent + speedFm.descent) * 0.42f, speedPaint)

        val unitText =
            if (hasPermission) {
                str(R.string.car_driving_unit, "km/h")
            } else {
                str(R.string.car_driving_need_location, "Need GPS")
            }
        unitPaint.textSize = (radius * 0.25f).coerceIn(dp(10f), dp(14f))
        unitPaint.color = palette.muted
        val unitFm = unitPaint.fontMetrics
        canvas.drawText(unitText, cx, cy + radius * 0.46f - (unitFm.ascent + unitFm.descent) * 0.5f, unitPaint)

        val compassText = compassIdx?.let { idx -> str(COMPASS_LABEL_RES[idx], COMPASS_FALLBACK[idx]) } ?: "—"
        val duration = lastDurationText.ifEmpty { formatTripDuration(nowElapsedMs() - sessionStartedAtMs) }
        val tripText = str(R.string.car_driving_trip, "Trip $duration", duration)
        val footerText = "$compassText  ·  $tripText"
        metaPaint.textSize = (availH * 0.105f).coerceIn(dp(11f), dp(15f))
        metaPaint.color = palette.muted
        val metaY = paddingTop + availH - footerH * 0.45f
        val metaFm = metaPaint.fontMetrics
        canvas.drawText(footerText, cx, metaY - (metaFm.ascent + metaFm.descent) * 0.5f, metaPaint)
    }

    private fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun str(
        resId: Int,
        fallback: String,
        vararg args: Any,
    ): String =
        runCatching {
            if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
        }.getOrDefault(fallback)

    private fun withAlpha(
        color: Int,
        alpha: Int,
    ): Int = (alpha.coerceIn(0, 255) shl 24) or (color and 0x00ffffff)

    private companion object {
        const val MAX_GAUGE_KMH = 160f
        const val MAX_INITIAL_FIX_AGE_MS = 5_000L
        const val FIX_STALE_TIMEOUT_MS = 6_000L
        val COMPASS_LABEL_RES =
            intArrayOf(
                R.string.car_compass_n,
                R.string.car_compass_ne,
                R.string.car_compass_e,
                R.string.car_compass_se,
                R.string.car_compass_s,
                R.string.car_compass_sw,
                R.string.car_compass_w,
                R.string.car_compass_nw,
            )
        val COMPASS_FALLBACK = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    }
}
