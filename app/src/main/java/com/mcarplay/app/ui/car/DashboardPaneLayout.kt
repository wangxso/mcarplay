package com.mcarplay.app.ui.car

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.mcarplay.app.R

internal enum class DashboardThreePaneSlot(
    val labelRes: Int,
) {
    MAP(R.string.car_pane_map),
    CLOCK(R.string.car_pane_clock),
    MUSIC(R.string.car_pane_music),
}

internal enum class DashboardThreePaneOrder(
    val id: String,
    val slots: List<DashboardThreePaneSlot>,
) {
    MAP_CLOCK_MUSIC("map_clock_music", listOf(DashboardThreePaneSlot.MAP, DashboardThreePaneSlot.CLOCK, DashboardThreePaneSlot.MUSIC)),
    MAP_MUSIC_CLOCK("map_music_clock", listOf(DashboardThreePaneSlot.MAP, DashboardThreePaneSlot.MUSIC, DashboardThreePaneSlot.CLOCK)),
    CLOCK_MAP_MUSIC("clock_map_music", listOf(DashboardThreePaneSlot.CLOCK, DashboardThreePaneSlot.MAP, DashboardThreePaneSlot.MUSIC)),
    MUSIC_MAP_CLOCK("music_map_clock", listOf(DashboardThreePaneSlot.MUSIC, DashboardThreePaneSlot.MAP, DashboardThreePaneSlot.CLOCK)),
    CLOCK_MUSIC_MAP("clock_music_map", listOf(DashboardThreePaneSlot.CLOCK, DashboardThreePaneSlot.MUSIC, DashboardThreePaneSlot.MAP)),
    MUSIC_CLOCK_MAP("music_clock_map", listOf(DashboardThreePaneSlot.MUSIC, DashboardThreePaneSlot.CLOCK, DashboardThreePaneSlot.MAP)),
    ;

    companion object {
        fun fromId(id: String?): DashboardThreePaneOrder = entries.firstOrNull { it.id == id } ?: MAP_CLOCK_MUSIC
    }
}

internal data class DashboardCardLayoutPreference(
    val twoPanes: Boolean = false,
    val threePaneOrder: DashboardThreePaneOrder = DashboardThreePaneOrder.MAP_CLOCK_MUSIC,
) {
    fun resolve(automatic: DashboardPaneLayout): DashboardPaneLayout =
        if (twoPanes && automatic == DashboardPaneLayout.THREE_PANES) DashboardPaneLayout.MAP_AND_MUSIC else automatic

    fun choosing(order: DashboardThreePaneOrder?): DashboardCardLayoutPreference =
        if (order == null) copy(twoPanes = true) else copy(twoPanes = false, threePaneOrder = order)
}

internal object DashboardCardLayoutPrefs {
    private const val TWO_PANES = "prefer_two_panes"
    private const val THREE_PANE_ORDER = "three_pane_order"

    // Keep the same file used by Activity.getPreferences(), including existing orders.
    private fun preferences(context: Context): SharedPreferences {
        val name = CarDashboardActivity::class.java.name.removePrefix("${context.packageName}.")
        return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    fun read(context: Context): DashboardCardLayoutPreference {
        val prefs = preferences(context)
        return DashboardCardLayoutPreference(
            twoPanes = prefs.getBoolean(TWO_PANES, false),
            threePaneOrder = DashboardThreePaneOrder.fromId(prefs.getString(THREE_PANE_ORDER, null)),
        )
    }

    fun save(
        context: Context,
        preference: DashboardCardLayoutPreference,
    ) {
        preferences(context)
            .edit()
            .putBoolean(TWO_PANES, preference.twoPanes)
            .putString(THREE_PANE_ORDER, preference.threePaneOrder.id)
            .apply()
    }
}

/**
 * Equal-width three-pane row whose order is fixed for the current projection.
 */
internal class DashboardThreePaneRow(
    context: Context,
    private val mapPane: View,
    private val clockPane: View,
    private val musicPane: View,
    private val gapPx: Int,
    initialOrder: DashboardThreePaneOrder = DashboardThreePaneOrder.MAP_CLOCK_MUSIC,
) : ViewGroup(context) {
    private val paneOrder = initialOrder

    init {
        addView(mapPane)
        addView(clockPane)
        addView(musicPane)
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val totalW = MeasureSpec.getSize(widthMeasureSpec)
        val totalH = MeasureSpec.getSize(heightMeasureSpec)
        val availW = (totalW - 4 * gapPx).coerceAtLeast(0)
        val paneH = (totalH - 2 * gapPx).coerceAtLeast(0)
        val baseW = availW / 3
        val rem = availW % 3
        val heightSpec = MeasureSpec.makeMeasureSpec(paneH, MeasureSpec.EXACTLY)
        paneOrder.slots.forEachIndexed { index, slot ->
            val slotW = baseW + if (index < rem) 1 else 0
            paneFor(slot).measure(MeasureSpec.makeMeasureSpec(slotW, MeasureSpec.EXACTLY), heightSpec)
        }
        setMeasuredDimension(totalW, totalH)
    }

    override fun onLayout(
        changed: Boolean,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
    ) {
        var x = gapPx
        paneOrder.slots.forEach { slot ->
            val child = paneFor(slot)
            val w = child.measuredWidth
            val h = child.measuredHeight
            child.layout(x, gapPx, x + w, gapPx + h)
            x += w + gapPx
        }
    }

    private fun paneFor(slot: DashboardThreePaneSlot): View =
        when (slot) {
            DashboardThreePaneSlot.MAP -> mapPane
            DashboardThreePaneSlot.CLOCK -> clockPane
            DashboardThreePaneSlot.MUSIC -> musicPane
        }
}

internal enum class DashboardPaneLayout(
    val hasSideMusic: Boolean,
    val preferPortraitMapEntry: Boolean,
) {
    COMPACT(hasSideMusic = false, preferPortraitMapEntry = false),
    MAP_AND_MUSIC(hasSideMusic = true, preferPortraitMapEntry = false),
    THREE_PANES(hasSideMusic = true, preferPortraitMapEntry = true),
    ;

    fun arrange(
        row: LinearLayout,
        mapArea: View,
        gap: Int,
        createCenterPlaceholder: () -> View,
        createMusic: () -> View,
    ) {
        row.orientation = LinearLayout.HORIZONTAL
        if (this == THREE_PANES) {
            listOf(mapArea, createCenterPlaceholder(), createMusic()).forEachIndexed { index, pane ->
                row.addView(
                    pane,
                    LinearLayout.LayoutParams(0, -1, 1f).apply {
                        setMargins(gap, gap, if (index == 2) gap else 0, gap)
                    },
                )
            }
        } else {
            // Retain the existing compact and 69%/31% layouts and insets.
            row.addView(
                mapArea,
                LinearLayout.LayoutParams(0, -1, if (hasSideMusic) 0.69f else 1f).apply {
                    setMargins(gap, gap, if (hasSideMusic) 0 else gap, gap)
                },
            )
            if (hasSideMusic) {
                val holder =
                    FrameLayout(row.context).apply {
                        setPadding(gap, gap, gap, gap)
                        addView(createMusic(), FrameLayout.LayoutParams(-1, -1))
                    }
                row.addView(holder, LinearLayout.LayoutParams(0, -1, 0.31f))
            }
        }
    }

    companion object {
        const val DOCK_WIDTH_DP = 76
        const val DOCK_START_MARGIN_DP = 6
        const val PANE_GAP_DP = 10
        private const val COMPACT_MAX_WIDTH_DP = 780
        private const val MIN_THREE_PANE_MAP_WIDTH_PX = 480
        private const val MIN_THREE_PANE_MAP_HEIGHT_PX = 800

        data class PaneSize(
            val widthPx: Int,
            val heightPx: Int,
        )

        fun threePaneMapSize(
            streamWidth: Int,
            streamHeight: Int,
            dockWidthPx: Int,
            gapPx: Int,
        ): PaneSize {
            val contentWidth = (streamWidth - dockWidthPx).coerceAtLeast(0)
            val mapWidth = ((contentWidth - 4 * gapPx) / 3).coerceAtLeast(0)
            val mapHeight = (streamHeight - 2 * gapPx).coerceAtLeast(0)
            return PaneSize(mapWidth, mapHeight)
        }

        fun threePaneMapSizeForStream(
            streamWidth: Int,
            streamHeight: Int,
        ): PaneSize {
            val (dockWidthPx, gapPx) = streamInsetsPx(streamWidth, streamHeight)
            return threePaneMapSize(streamWidth, streamHeight, dockWidthPx, gapPx)
        }

        fun select(
            streamWidth: Int,
            streamHeight: Int,
            availableWidthDp: Int,
            dockWidthPx: Int,
            gapPx: Int,
        ): DashboardPaneLayout =
            when {
                // Check negotiated stream three-pane eligibility first so high-DPI streams like 3072x1920 (@640 dpi -> 768 dp) are not treated as compact.
                fitsThreePanes(streamWidth, streamHeight, dockWidthPx, gapPx) -> THREE_PANES
                // A 16:9 dashboard with a 440 dp short edge is about 782 dp wide.
                availableWidthDp < COMPACT_MAX_WIDTH_DP -> COMPACT
                else -> MAP_AND_MUSIC
            }

        fun select(
            streamWidth: Int,
            streamHeight: Int,
            availableWidthDp: Int,
        ): DashboardPaneLayout {
            val (dockWidthPx, gapPx) = streamInsetsPx(streamWidth, streamHeight)
            return select(streamWidth, streamHeight, availableWidthDp, dockWidthPx, gapPx)
        }

        private fun streamInsetsPx(
            streamWidth: Int,
            streamHeight: Int,
        ): Pair<Int, Int> {
            val density = dashboardDisplayDpi(streamWidth, streamHeight) / 160f

            fun dpPx(value: Int): Int = (value * density + 0.5f).toInt()
            val dockWidthPx = dpPx(DOCK_WIDTH_DP) + dpPx(DOCK_START_MARGIN_DP)
            val gapPx = dpPx(PANE_GAP_DP)
            return dockWidthPx to gapPx
        }

        private fun fitsThreePanes(
            streamWidth: Int,
            streamHeight: Int,
            dockWidthPx: Int,
            gapPx: Int,
        ): Boolean {
            if (streamWidth <= 0 || streamHeight <= 0) return false
            // Whole-screen aspect ratio >= 1.5
            if (streamWidth.toLong() * 2L < streamHeight.toLong() * 3L) return false
            val map = threePaneMapSize(streamWidth, streamHeight, dockWidthPx, gapPx)
            // Map pane >= 480x800 px and height/width ratio >= 1.4
            return map.widthPx >= MIN_THREE_PANE_MAP_WIDTH_PX &&
                map.heightPx >= MIN_THREE_PANE_MAP_HEIGHT_PX &&
                map.heightPx.toLong() * 5L >= map.widthPx.toLong() * 7L
        }
    }
}
