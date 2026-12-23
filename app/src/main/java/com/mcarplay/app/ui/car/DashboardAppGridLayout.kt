package com.mcarplay.app.ui.car

import android.content.Context
import android.view.View
import android.view.ViewGroup

internal data class AppDrawerLabelStyle(
    val textColor: Int,
    val shadowColor: Int,
    val shadowDyDp: Float,
    val shadowRadiusDp: Float,
)

internal fun <T> orderAppDrawerItems(
    returnToCar: T,
    maps: List<T>,
    trailingActions: List<T>,
): List<T> =
    buildList(1 + maps.size + trailingActions.size) {
        add(returnToCar)
        addAll(maps)
        addAll(trailingActions)
    }

internal fun appDrawerLabelStyle(dark: Boolean): AppDrawerLabelStyle =
    if (dark) {
        AppDrawerLabelStyle(
            textColor = DashboardPalette.DARK.text,
            shadowColor = 0xd9000000.toInt(),
            shadowDyDp = 1f,
            shadowRadiusDp = 3f,
        )
    } else {
        AppDrawerLabelStyle(
            textColor = DashboardPalette.LIGHT.text,
            shadowColor = 0xebffffff.toInt(),
            shadowDyDp = 0f,
            shadowRadiusDp = 3f,
        )
    }

/** Fixed-width, fixed-gutter grid that wraps items by actual width and left-aligns partial last rows. */
internal class DashboardAppGridLayout(
    context: Context,
    private val cellWidthPx: Int,
    private val minCellHeightPx: Int,
    private val horizontalGapPx: Int,
    private val verticalGapPx: Int,
) : ViewGroup(context) {
    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val items = visibleChildren()
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val availableWidth =
            if (widthMode == MeasureSpec.UNSPECIFIED) {
                items.size * cellWidthPx + (items.size - 1).coerceAtLeast(0) * horizontalGapPx
            } else {
                (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            }
        val columns = columnCount(availableWidth, cellWidthPx, horizontalGapPx)
        val effectiveCellWidth = if (availableWidth > 0) minOf(cellWidthPx, availableWidth) else cellWidthPx
        val cellWidthSpec = MeasureSpec.makeMeasureSpec(effectiveCellWidth, MeasureSpec.EXACTLY)
        val heightUnspecifiedSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var rowHeight = minCellHeightPx
        for (child in items) {
            child.measure(cellWidthSpec, heightUnspecifiedSpec)
            if (child.measuredHeight > rowHeight) rowHeight = child.measuredHeight
        }
        val cellHeightSpec = MeasureSpec.makeMeasureSpec(rowHeight, MeasureSpec.EXACTLY)
        for (child in items) {
            if (child.measuredHeight != rowHeight) {
                child.measure(cellWidthSpec, cellHeightSpec)
            }
        }
        val rowCount = if (items.isEmpty()) 0 else (items.size + columns - 1) / columns
        val totalRowsHeight =
            if (rowCount == 0) 0 else rowCount * rowHeight + (rowCount - 1) * verticalGapPx
        val usedColumns = minOf(columns, items.size)
        val gridWidth =
            if (usedColumns == 0) 0 else usedColumns * effectiveCellWidth + (usedColumns - 1) * horizontalGapPx
        setMeasuredDimension(
            resolveSize(paddingLeft + gridWidth + paddingRight, widthMeasureSpec),
            resolveSize(paddingTop + totalRowsHeight + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val items = visibleChildren()
        if (items.isEmpty()) return
        val contentWidth = (right - left - paddingLeft - paddingRight).coerceAtLeast(0)
        val contentHeight = (bottom - top - paddingTop - paddingBottom).coerceAtLeast(0)
        val columns = columnCount(contentWidth, cellWidthPx, horizontalGapPx)
        val effectiveCellWidth = if (contentWidth > 0) minOf(cellWidthPx, contentWidth) else cellWidthPx
        val usedColumns = minOf(columns, items.size)
        val gridWidth = usedColumns * effectiveCellWidth + (usedColumns - 1) * horizontalGapPx
        val startX = paddingLeft + ((contentWidth - gridWidth) / 2).coerceAtLeast(0)
        val rowHeight = maxOf(minCellHeightPx, items.maxOf { it.measuredHeight })
        val rowCount = (items.size + columns - 1) / columns
        val totalRowsHeight = rowCount * rowHeight + (rowCount - 1) * verticalGapPx
        val startY = paddingTop + ((contentHeight - totalRowsHeight) / 2).coerceAtLeast(0)
        items.forEachIndexed { index, child ->
            val row = index / columns
            val col = index % columns
            val childLeft = startX + col * (effectiveCellWidth + horizontalGapPx)
            val childTop = startY + row * (rowHeight + verticalGapPx)
            child.layout(childLeft, childTop, childLeft + effectiveCellWidth, childTop + rowHeight)
        }
    }

    private fun visibleChildren(): List<View> =
        buildList(childCount) {
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                if (child.visibility != View.GONE) add(child)
            }
        }

    companion object {
        const val CELL_WIDTH_DP = 120
        const val MIN_CELL_HEIGHT_DP = 112
        const val HORIZONTAL_GAP_DP = 16
        const val VERTICAL_GAP_DP = 20
        const val GRID_PADDING_DP = 16

        fun columnCount(
            availableWidthPx: Int,
            cellWidthPx: Int,
            horizontalGapPx: Int,
        ): Int {
            if (cellWidthPx <= 0) return 1
            val gap = horizontalGapPx.coerceAtLeast(0)
            val available = availableWidthPx.coerceAtLeast(0)
            return ((available + gap) / (cellWidthPx + gap)).coerceAtLeast(1)
        }
    }
}
