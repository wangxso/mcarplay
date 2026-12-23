package com.mcarplay.app.ui.car

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import com.mcarplay.app.R

internal enum class DashboardCenterWidget(
    val id: String,
    val labelRes: Int,
) {
    WEATHER("weather", R.string.car_widget_weather),
    DRIVING("driving", R.string.car_widget_driving),
    SPECTRUM("spectrum", R.string.car_widget_spectrum),
    ;

    fun next(): DashboardCenterWidget = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromId(id: String?): DashboardCenterWidget = entries.firstOrNull { it.id == id } ?: WEATHER
    }
}

/** Hosts the 3 switchable bottom widgets in the three-pane center card and manages active updates. */
internal class DashboardCenterWidgetHost(
    context: Context,
    sessionStartedAtMs: Long = SystemClock.elapsedRealtime(),
) : FrameLayout(context) {
    var onWidgetChanged: ((DashboardCenterWidget) -> Unit)? = null

    val weatherView = DashboardWeatherView(context)
    val drivingView = DashboardDrivingView(context, sessionStartedAtMs = sessionStartedAtMs)
    val spectrumView = DashboardSpectrumView(context)

    private var selectedWidget = DashboardCenterWidget.WEATHER
    private var active = false

    init {
        val padX = dp(12)
        val padTop = dp(6)
        val padBottom = dp(10)
        listOf(weatherView, drivingView, spectrumView).forEach { child ->
            child.setPadding(padX, padTop, padX, padBottom)
            child.isLongClickable = true
            child.setOnLongClickListener {
                cycleWidget()
                true
            }
            addView(child, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        isLongClickable = true
        setOnLongClickListener {
            cycleWidget()
            true
        }
        applyVisibilityAndUpdates()
    }

    fun currentWidget(): DashboardCenterWidget = selectedWidget

    fun selectWidget(widget: DashboardCenterWidget) {
        if (selectedWidget == widget) return
        selectedWidget = widget
        applyVisibilityAndUpdates()
    }

    fun updateTheme(
        palette: DashboardPalette,
        dark: Boolean,
    ) {
        weatherView.updateTheme(palette, dark)
        drivingView.updateTheme(palette, dark)
        spectrumView.updateTheme(palette, dark)
    }

    fun setMediaState(playing: Boolean) {
        spectrumView.setMediaState(playing)
    }

    fun setActive(active: Boolean) {
        if (this.active == active) return
        this.active = active
        applyVisibilityAndUpdates()
    }

    fun release() {
        active = false
        weatherView.stopUpdates()
        drivingView.stopUpdates()
        spectrumView.stopUpdates()
    }

    private fun cycleWidget() {
        val next = selectedWidget.next()
        selectWidget(next)
        onWidgetChanged?.invoke(next)
    }

    private fun applyVisibilityAndUpdates() {
        weatherView.visibility = if (selectedWidget == DashboardCenterWidget.WEATHER) View.VISIBLE else View.GONE
        drivingView.visibility = if (selectedWidget == DashboardCenterWidget.DRIVING) View.VISIBLE else View.GONE
        spectrumView.visibility = if (selectedWidget == DashboardCenterWidget.SPECTRUM) View.VISIBLE else View.GONE

        if (active && selectedWidget == DashboardCenterWidget.WEATHER) weatherView.startUpdates() else weatherView.stopUpdates()
        if (active && selectedWidget == DashboardCenterWidget.DRIVING) drivingView.startUpdates() else drivingView.stopUpdates()
        if (active && selectedWidget == DashboardCenterWidget.SPECTRUM) spectrumView.startUpdates() else spectrumView.stopUpdates()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
