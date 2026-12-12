package com.mcarplay.app.ui.car

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.View
import com.mcarplay.app.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal enum class DashboardClockMode {
    HYBRID,
    DIGITAL,
}

internal enum class DialTickKind {
    CARDINAL,
    FIVE_MINUTE,
    MINUTE,
}

internal data class ClockHandAngles(
    val hourDegrees: Float,
    val minuteDegrees: Float,
)

internal data class DialTickSegment(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val kind: DialTickKind,
)

internal fun clockHandAngles(
    hour24: Int,
    minute: Int,
): ClockHandAngles {
    val clampedMinute = minute.coerceIn(0, 59)
    val hour12 = ((hour24 % 12) + 12) % 12
    return ClockHandAngles(
        hourDegrees = (hour12 + clampedMinute / 60f) * 30f,
        minuteDegrees = clampedMinute * 6f,
    )
}

internal fun rayRectDistance(
    dx: Float,
    dy: Float,
    halfW: Float,
    halfH: Float,
): Float {
    val tx = if (abs(dx) > 1e-6f) halfW / abs(dx) else Float.MAX_VALUE
    val ty = if (abs(dy) > 1e-6f) halfH / abs(dy) else Float.MAX_VALUE
    return minOf(tx, ty)
}

internal fun rectangularDialTick(
    index: Int,
    cx: Float,
    cy: Float,
    halfW: Float,
    halfH: Float,
    band: Float,
): DialTickSegment {
    val i = ((index % 60) + 60) % 60
    val rad = Math.toRadians(i * 6.0 - 90.0)
    val dx = cos(rad).toFloat()
    val dy = sin(rad).toFloat()
    val tOuter = rayRectDistance(dx, dy, halfW, halfH)
    val innerHalfW = (halfW - band).coerceAtLeast(1f)
    val innerHalfH = (halfH - band).coerceAtLeast(1f)
    val tInner = rayRectDistance(dx, dy, innerHalfW, innerHalfH)
    val kind =
        when {
            i % 15 == 0 -> DialTickKind.CARDINAL
            i % 5 == 0 -> DialTickKind.FIVE_MINUTE
            else -> DialTickKind.MINUTE
        }
    return DialTickSegment(
        startX = cx + dx * tInner,
        startY = cy + dy * tInner,
        endX = cx + dx * tOuter,
        endY = cy + dy * tOuter,
        kind = kind,
    )
}

internal fun formatClockDate(
    calendar: Calendar,
    locale: Locale,
): String {
    if (locale.language == "zh") {
        val month = calendar.get(Calendar.MONTH) + 1
        val day = calendar.get(Calendar.DAY_OF_MONTH)
        val weekdayChar =
            when (calendar.get(Calendar.DAY_OF_WEEK)) {
                Calendar.SUNDAY -> '日'
                Calendar.MONDAY -> '一'
                Calendar.TUESDAY -> '二'
                Calendar.WEDNESDAY -> '三'
                Calendar.THURSDAY -> '四'
                Calendar.FRIDAY -> '五'
                Calendar.SATURDAY -> '六'
                else -> '日'
            }
        return "${month}月${day}日 周$weekdayChar"
    }
    return SimpleDateFormat("MMM d · EEE", locale).format(calendar.time)
}

internal fun formatClockDigits(
    hour24: Int,
    minute: Int,
    is24Hour: Boolean,
): Pair<String, String> {
    val displayHour =
        if (is24Hour) {
            ((hour24 % 24) + 24) % 24
        } else {
            val h = ((hour24 % 12) + 12) % 12
            if (h == 0) 12 else h
        }
    val clampedMinute = minute.coerceIn(0, 59)
    return String.format(Locale.US, "%02d", displayHour) to String.format(Locale.US, "%02d", clampedMinute)
}

internal fun millisUntilNextMinute(nowMillis: Long): Long {
    val remainder = ((nowMillis % 60_000L) + 60_000L) % 60_000L
    return (60_000L - remainder).coerceAtLeast(250L)
}

/** Rectangular hybrid analog+digital clock with minute-aligned updates and click-to-toggle digital mode. */
internal class DashboardClockView(
    context: Context,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : View(context) {
    var mode: DashboardClockMode = DashboardClockMode.HYBRID
        set(value) {
            if (field != value) {
                field = value
                updateContentDescription()
                invalidate()
            }
        }

    var onModeChanged: ((DashboardClockMode) -> Unit)? = null

    private var palette = DashboardPalette.LIGHT
    private var dark = false
    private var fixedTimeMillis: Long? = null
    private var fixedIs24Hour: Boolean? = null
    private var fixedLocale: Locale? = null
    private val calendar = Calendar.getInstance()
    private val handler = Handler(Looper.getMainLooper())
    private var updatesRunning = false

    private val tickPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    private val cardinalPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    private val bigDigitPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
        }
    private val handShadowPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    private val handPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    private val hubOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val hubInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val digitalTimePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    private val datePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    private val minuteTickRunnable =
        object : Runnable {
            override fun run() {
                invalidate()
                if (updatesRunning) {
                    handler.postDelayed(this, millisUntilNextMinute(nowMillis()))
                }
            }
        }

    init {
        isClickable = true
        isFocusable = true
        updateContentDescription()
        setOnClickListener {
            mode =
                if (mode == DashboardClockMode.HYBRID) {
                    DashboardClockMode.DIGITAL
                } else {
                    DashboardClockMode.HYBRID
                }
            onModeChanged?.invoke(mode)
        }
        applyPaletteColors()
    }

    fun updateTheme(
        palette: DashboardPalette,
        dark: Boolean,
    ) {
        this.palette = palette
        this.dark = dark
        applyPaletteColors()
        invalidate()
    }

    fun startUpdates() {
        if (updatesRunning) return
        updatesRunning = true
        handler.removeCallbacks(minuteTickRunnable)
        invalidate()
        handler.postDelayed(minuteTickRunnable, millisUntilNextMinute(nowMillis()))
    }

    fun stopUpdates() {
        updatesRunning = false
        handler.removeCallbacks(minuteTickRunnable)
    }

    fun refreshNow() {
        invalidate()
        if (updatesRunning) {
            handler.removeCallbacks(minuteTickRunnable)
            handler.postDelayed(minuteTickRunnable, millisUntilNextMinute(nowMillis()))
        }
    }

    fun setTimeForTest(
        timeMillis: Long,
        is24Hour: Boolean = true,
        locale: Locale = Locale.getDefault(),
    ) {
        fixedTimeMillis = timeMillis
        fixedIs24Hour = is24Hour
        fixedLocale = locale
        invalidate()
    }

    override fun onDetachedFromWindow() {
        stopUpdates()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        if (availW <= 0f || availH <= 0f) return

        val timeMillis = fixedTimeMillis ?: nowMillis()
        calendar.timeInMillis = timeMillis
        val hour24 = calendar.get(Calendar.HOUR_OF_DAY)
        val minute = calendar.get(Calendar.MINUTE)
        val is24 = fixedIs24Hour ?: DateFormat.is24HourFormat(context)
        val locale = fixedLocale ?: resources.configuration.locales[0] ?: Locale.getDefault()
        val (hourText, minuteText) = formatClockDigits(hour24, minute, is24)
        val dateText = formatClockDate(calendar, locale)

        when (mode) {
            DashboardClockMode.HYBRID -> drawHybridClock(canvas, availW, availH, hour24, minute, hourText, minuteText, dateText)
            DashboardClockMode.DIGITAL -> drawDigitalClock(canvas, availW, availH, hourText, minuteText, dateText)
        }
    }

    private fun drawHybridClock(
        canvas: Canvas,
        availW: Float,
        availH: Float,
        hour24: Int,
        minute: Int,
        hourText: String,
        minuteText: String,
        dateText: String,
    ) {
        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val dateH = (availH * 0.16f).coerceIn(dp(18f), dp(28f))
        val dateGap = dp(7f)
        val maxDialW = availW
        val maxDialH = (availH - dateH - dateGap).coerceAtLeast(dp(48f))
        val dialW = minOf(maxDialW, maxDialH * 1.18f)
        val dialH = minOf(maxDialH, dialW / 1.16f)
        val blockH = dialH + dateGap + dateH
        val dialTop = top + ((availH - blockH) * 0.5f).coerceAtLeast(0f)
        val cx = left + availW * 0.5f
        val cy = dialTop + dialH * 0.5f
        val halfW = dialW * 0.5f
        val halfH = dialH * 0.5f
        val minR = minOf(halfW, halfH)
        val band = (minR * 0.125f).coerceAtLeast(dp(6f))

        for (index in 0 until 60) {
            val tick = rectangularDialTick(index, cx, cy, halfW, halfH, band)
            when (tick.kind) {
                DialTickKind.CARDINAL -> {
                    tickPaint.color = if (dark) 0xebffffff.toInt() else 0xeb162c45.toInt()
                    tickPaint.strokeWidth = dp(1.8f)
                }

                DialTickKind.FIVE_MINUTE -> {
                    tickPaint.color = if (dark) 0xaaffffff.toInt() else 0xaa162c45.toInt()
                    tickPaint.strokeWidth = dp(1.3f)
                }

                DialTickKind.MINUTE -> {
                    tickPaint.color = if (dark) 0x5cffffff else 0x58162c45
                    tickPaint.strokeWidth = dp(1.0f)
                }
            }
            canvas.drawLine(tick.startX, tick.startY, tick.endX, tick.endY, tickPaint)
        }

        val innerHalfW = (halfW - band).coerceAtLeast(1f)
        val innerHalfH = (halfH - band).coerceAtLeast(1f)
        val cardinalSize = (minR * 0.15f).coerceIn(dp(10f), dp(16f))
        cardinalPaint.textSize = cardinalSize
        cardinalPaint.color = if (dark) 0xeeffffff.toInt() else 0xee162c45.toInt()
        val cardinalGap = band * 0.35f
        val cardinalFm = cardinalPaint.fontMetrics
        val cardinalMidOffset = -(cardinalFm.ascent + cardinalFm.descent) * 0.5f

        val topBaseline = (cy - innerHalfH) + cardinalGap - cardinalFm.ascent
        val bottomBaseline = (cy + innerHalfH) - cardinalGap - cardinalFm.descent
        canvas.drawText("12", cx, topBaseline, cardinalPaint)
        canvas.drawText("6", cx, bottomBaseline, cardinalPaint)

        val nineHalfW = cardinalPaint.measureText("9") * 0.5f
        val threeHalfW = cardinalPaint.measureText("3") * 0.5f
        val nineX = (cx - innerHalfW) + cardinalGap + nineHalfW
        val threeX = (cx + innerHalfW) - cardinalGap - threeHalfW
        canvas.drawText("9", nineX, cy + cardinalMidOffset, cardinalPaint)
        canvas.drawText("3", threeX, cy + cardinalMidOffset, cardinalPaint)

        val safeLeftBound = nineX + nineHalfW + dp(4f)
        val safeRightBound = threeX - threeHalfW - dp(4f)
        val centerGap = (dialW * 0.032f).coerceAtLeast(dp(5f))
        val maxHalfDigitW = ((cx - centerGap) - safeLeftBound).coerceAtMost(safeRightBound - (cx + centerGap)).coerceAtLeast(dp(16f))

        var digitSize = (dialH * 0.50f).coerceIn(dp(24f), dp(84f))
        bigDigitPaint.textSize = digitSize
        val sampleWidth = bigDigitPaint.measureText("00")
        if (sampleWidth > maxHalfDigitW && sampleWidth > 0f) {
            digitSize *= maxHalfDigitW / sampleWidth
            bigDigitPaint.textSize = digitSize
        }
        val digitFm = bigDigitPaint.fontMetrics
        val digitBaseline = cy - (digitFm.ascent + digitFm.descent) * 0.5f
        bigDigitPaint.color = if (dark) 0x66eef6ff else 0x4d162c45

        bigDigitPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(hourText, cx - centerGap, digitBaseline, bigDigitPaint)
        bigDigitPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(minuteText, cx + centerGap, digitBaseline, bigDigitPaint)

        val angles = clockHandAngles(hour24, minute)
        val hourLen = minR * 0.43f
        val hourWidth = (minR * 0.068f).coerceAtLeast(dp(3.5f))
        val minuteLen = minR * 0.68f
        val minuteTail = minR * 0.10f
        val minuteWidth = (minR * 0.044f).coerceAtLeast(dp(2.5f))

        val hourRad = Math.toRadians(angles.hourDegrees.toDouble() - 90.0)
        val hourDx = cos(hourRad).toFloat()
        val hourDy = sin(hourRad).toFloat()
        val minRad = Math.toRadians(angles.minuteDegrees.toDouble() - 90.0)
        val minDx = cos(minRad).toFloat()
        val minDy = sin(minRad).toFloat()
        val shadowDy = dp(1f)

        handShadowPaint.color = if (dark) 0x44000000 else 0x55ffffff
        handShadowPaint.strokeWidth = hourWidth
        canvas.drawLine(cx, cy + shadowDy, cx + hourDx * hourLen, cy + shadowDy + hourDy * hourLen, handShadowPaint)
        handShadowPaint.strokeWidth = minuteWidth
        canvas.drawLine(
            cx - minDx * minuteTail,
            cy + shadowDy - minDy * minuteTail,
            cx + minDx * minuteLen,
            cy + shadowDy + minDy * minuteLen,
            handShadowPaint,
        )

        val handColor = if (dark) 0xfff5f9ff.toInt() else DashboardPalette.LIGHT.text
        handPaint.color = handColor
        handPaint.strokeWidth = hourWidth
        canvas.drawLine(cx, cy, cx + hourDx * hourLen, cy + hourDy * hourLen, handPaint)
        handPaint.strokeWidth = minuteWidth
        canvas.drawLine(
            cx - minDx * minuteTail,
            cy - minDy * minuteTail,
            cx + minDx * minuteLen,
            cy + minDy * minuteLen,
            handPaint,
        )

        val hubOuterR = (minR * 0.056f).coerceAtLeast(dp(3.5f))
        val hubInnerR = (minR * 0.024f).coerceAtLeast(dp(1.5f))
        hubOuterPaint.color = handColor
        hubInnerPaint.color = palette.accent
        canvas.drawCircle(cx, cy, hubOuterR, hubOuterPaint)
        canvas.drawCircle(cx, cy, hubInnerR, hubInnerPaint)

        drawDateText(canvas, cx, dialTop + dialH + dateGap + dateH * 0.5f, dateH, dateText)
    }

    private fun drawDigitalClock(
        canvas: Canvas,
        availW: Float,
        availH: Float,
        hourText: String,
        minuteText: String,
        dateText: String,
    ) {
        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val cx = left + availW * 0.5f
        val timeString = "$hourText:$minuteText"
        val dateH = (availH * 0.16f).coerceIn(dp(18f), dp(28f))
        val gap = dp(8f)

        var timeSize = (availH * 0.42f).coerceIn(dp(30f), dp(72f))
        digitalTimePaint.textSize = timeSize
        val maxTimeW = availW * 0.88f
        val measured = digitalTimePaint.measureText(timeString)
        if (measured > maxTimeW && measured > 0f) {
            timeSize *= maxTimeW / measured
            digitalTimePaint.textSize = timeSize
        }
        digitalTimePaint.color = palette.text
        val shadowColor = if (dark) 0xaa000000.toInt() else 0xbbffffff.toInt()
        digitalTimePaint.setShadowLayer(dp(2f), 0f, dp(1f), shadowColor)

        val timeFm = digitalTimePaint.fontMetrics
        val timeH = timeFm.descent - timeFm.ascent
        val blockH = timeH + gap + dateH
        val blockTop = top + ((availH - blockH) * 0.5f).coerceAtLeast(0f)
        val timeBaseline = blockTop - timeFm.ascent
        canvas.drawText(timeString, cx, timeBaseline, digitalTimePaint)

        val dateCenterY = blockTop + timeH + gap + dateH * 0.5f
        drawDateText(canvas, cx, dateCenterY, dateH, dateText)
    }

    private fun drawDateText(
        canvas: Canvas,
        cx: Float,
        centerY: Float,
        dateH: Float,
        dateText: String,
    ) {
        datePaint.textSize = (dateH * 0.68f).coerceIn(dp(11f), dp(17f))
        datePaint.color = palette.text
        val shadowColor = if (dark) 0xb0000000.toInt() else 0xc8ffffff.toInt()
        datePaint.setShadowLayer(dp(1.5f), 0f, dp(1f), shadowColor)
        val fm = datePaint.fontMetrics
        val baseline = centerY - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(dateText, cx, baseline, datePaint)
    }

    private fun applyPaletteColors() {
        datePaint.color = palette.text
        digitalTimePaint.color = palette.text
        hubInnerPaint.color = palette.accent
    }

    private fun updateContentDescription() {
        val resId =
            if (mode == DashboardClockMode.HYBRID) {
                R.string.car_center_clock_hybrid
            } else {
                R.string.car_center_clock_digital
            }
        contentDescription = runCatching { context.getString(resId) }.getOrNull()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
