package com.mcarplay.app.ui.car

import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DashboardAppGridLayoutTest {
    @Test
    fun columnCountEnforcesExactFitAndOnePixelBelowThreshold() {
        val cell = 120
        val gap = 16
        val fourCols = 4 * cell + 3 * gap
        assertEquals(4, DashboardAppGridLayout.columnCount(fourCols, cell, gap))
        assertEquals(3, DashboardAppGridLayout.columnCount(fourCols - 1, cell, gap))

        val fiveCols = 5 * cell + 4 * gap
        assertEquals(5, DashboardAppGridLayout.columnCount(fiveCols, cell, gap))
        assertEquals(4, DashboardAppGridLayout.columnCount(fiveCols - 1, cell, gap))

        assertEquals(1, DashboardAppGridLayout.columnCount(0, cell, gap))
        assertEquals(1, DashboardAppGridLayout.columnCount(cell - 20, cell, gap))

        // Representative content widths after Dock (76+6 dp) and outer/grid padding:
        // 1920x1080 (@392 dpi -> ~649 dp content) -> 4 cols; 1888x702 (@255 dpi -> ~1050 dp content) -> 7 cols.
        assertEquals(4, DashboardAppGridLayout.columnCount(649, cell, gap))
        assertEquals(7, DashboardAppGridLayout.columnCount(1050, cell, gap))
    }

    @Test
    fun lastRowStartsAtFirstColumnAndAlignsWithRowAbove() {
        val grid = createGrid(cellWidth = 120, minCellHeight = 112, hGap = 16, vGap = 20, padding = 16)
        val items = List(7) { View(grid.context).also(grid::addView) }

        // Width accommodates 4 columns: 4*120 + 3*16 = 528; plus 32 padding = 560; use 600 to verify block centering.
        measureAndLayout(grid, width = 600, height = 500)

        // Row 0: items 0..3; Row 1: items 4..6 must align under items 0..2 with fixed 120 width and 16 hGap.
        for (col in 0..3) {
            assertEquals(120, items[col].width)
            assertEquals(112, items[col].height)
            if (col > 0) {
                assertEquals(16, items[col].left - items[col - 1].right)
            }
        }
        assertEquals(items[0].left, 16 + (600 - 32 - 528) / 2)
        for (col in 0..2) {
            val secondRowItem = items[4 + col]
            assertEquals(items[col].left, secondRowItem.left)
            assertEquals(items[col].right, secondRowItem.right)
            assertEquals(20, secondRowItem.top - items[col].bottom)
        }
    }

    @Test
    fun missingMapShiftsActionsIntoFirstRowWithoutBreakingAlignment() {
        val grid = createGrid(cellWidth = 120, minCellHeight = 112, hGap = 16, vGap = 20, padding = 16)
        val items = List(6) { View(grid.context).also(grid::addView) }

        measureAndLayout(grid, width = 560, height = 500)

        // 3 maps + 3 actions in 4 columns -> item 3 is in row 0 col 3; items 4 and 5 sit in row 1 cols 0 and 1.
        assertEquals(items[0].top, items[3].top)
        assertEquals(16, items[3].left - items[2].right)
        assertEquals(items[0].left, items[4].left)
        assertEquals(items[1].left, items[5].left)
        assertEquals(20, items[4].top - items[0].bottom)
    }

    @Test
    fun narrowContainerWrapsToSingleColumnAndScrollsWithoutTopClipping() {
        val context = RuntimeEnvironment.getApplication()
        val grid = createGrid(cellWidth = 120, minCellHeight = 112, hGap = 16, vGap = 20, padding = 16)
        val items = List(7) { View(context).also(grid::addView) }
        val scroll =
            ScrollView(context).apply {
                isFillViewport = true
                addView(grid, FrameLayout.LayoutParams(-1, -2))
            }

        // Narrow width forces 1 column; 7 rows exceed 300 px height so top must stay at paddingTop (not clipped).
        measureAndLayout(scroll, width = 160, height = 300)

        assertTrue(grid.height > 300)
        assertEquals(16, items[0].top)
        items.forEachIndexed { index, item ->
            assertEquals(120, item.width)
            assertEquals(items[0].left, item.left)
            if (index > 0) {
                assertEquals(20, item.top - items[index - 1].bottom)
            }
        }

        // In a tall viewport that fits all rows, the grid centers vertically.
        val tallGrid = createGrid(cellWidth = 120, minCellHeight = 112, hGap = 16, vGap = 20, padding = 16)
        val tallItems = List(7) { View(context).also(tallGrid::addView) }
        val tallScroll =
            ScrollView(context).apply {
                isFillViewport = true
                addView(tallGrid, FrameLayout.LayoutParams(-1, -2))
            }
        measureAndLayout(tallScroll, width = 560, height = 600)
        val expectedRowsHeight = 2 * 112 + 20
        val expectedStartY = 16 + (600 - 32 - expectedRowsHeight) / 2
        assertEquals(expectedStartY, tallItems[0].top)
    }

    @Test
    fun tallMultilineCellExpandsRowUniformlyWithoutOverlap() {
        val context = RuntimeEnvironment.getApplication()
        val grid = createGrid(cellWidth = 120, minCellHeight = 112, hGap = 16, vGap = 20, padding = 16)
        val normal = View(context).also(grid::addView)
        val tall =
            object : View(context) {
                override fun onMeasure(
                    widthMeasureSpec: Int,
                    heightMeasureSpec: Int,
                ) {
                    val width = MeasureSpec.getSize(widthMeasureSpec)
                    val desiredHeight = 140
                    val height =
                        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
                            MeasureSpec.getSize(heightMeasureSpec)
                        } else {
                            desiredHeight
                        }
                    setMeasuredDimension(width, height)
                }
            }.also(grid::addView)
        val secondRowFirst = View(context).also(grid::addView)

        // 2 columns: 2*120 + 16 + 32 = 288
        measureAndLayout(grid, width = 288, height = 500)

        assertEquals(140, normal.height)
        assertEquals(140, tall.height)
        assertEquals(140, secondRowFirst.height)
        assertEquals(120, normal.width)
        assertEquals(20, secondRowFirst.top - normal.bottom)
        assertEquals(normal.left, secondRowFirst.left)
    }

    @Test
    fun returnToCarComesBeforeInstalledMapsAndTrailingActions() {
        assertEquals(
            listOf("return", "google", "waze", "amap", "baidu", "player", "settings"),
            orderAppDrawerItems(
                returnToCar = "return",
                maps = listOf("google", "waze", "amap", "baidu"),
                trailingActions = listOf("player", "settings"),
            ),
        )
        assertEquals(
            listOf("return", "amap", "player", "settings"),
            orderAppDrawerItems(
                returnToCar = "return",
                maps = listOf("amap"),
                trailingActions = listOf("player", "settings"),
            ),
        )
        assertEquals(
            listOf("return", "player", "settings"),
            orderAppDrawerItems(
                returnToCar = "return",
                maps = emptyList(),
                trailingActions = listOf("player", "settings"),
            ),
        )
    }

    @Test
    fun appDrawerLabelsAdaptTextAndShadowForLightAndDarkThemes() {
        val darkStyle = appDrawerLabelStyle(dark = true)
        assertEquals(DashboardPalette.DARK.text, darkStyle.textColor)
        assertEquals(0xd9000000.toInt(), darkStyle.shadowColor)
        assertEquals(1f, darkStyle.shadowDyDp)
        assertEquals(3f, darkStyle.shadowRadiusDp)

        val lightStyle = appDrawerLabelStyle(dark = false)
        assertEquals(DashboardPalette.LIGHT.text, lightStyle.textColor)
        assertEquals(0xebffffff.toInt(), lightStyle.shadowColor)
        assertEquals(0f, lightStyle.shadowDyDp)
        assertEquals(3f, lightStyle.shadowRadiusDp)
    }

    private fun createGrid(
        cellWidth: Int,
        minCellHeight: Int,
        hGap: Int,
        vGap: Int,
        padding: Int,
    ): DashboardAppGridLayout =
        DashboardAppGridLayout(
            context = RuntimeEnvironment.getApplication(),
            cellWidthPx = cellWidth,
            minCellHeightPx = minCellHeight,
            horizontalGapPx = hGap,
            verticalGapPx = vGap,
        ).apply {
            setPadding(padding, padding, padding, padding)
        }

    private fun measureAndLayout(
        view: View,
        width: Int,
        height: Int,
    ) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }
}
