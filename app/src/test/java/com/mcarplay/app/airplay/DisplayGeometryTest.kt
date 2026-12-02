package com.mcarplay.app.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayGeometryTest {
    @Test
    fun horizontalNonSquareStretchCorrectsWidthWhenAspectCorrectionExceeds101() {
        // E.g. 1280x720 (16:9 = 1.778) on 290x110 mm (2.636) ultrawide -> aspectCorrection ~ 1.483
        val squared = DisplayGeometry.computeSquaredPixelSize(1280, 720, 290.0, 110.0)
        assertFalse(squared.usedFallback)
        assertTrue(squared.aspectCorrection > 1.01)
        assertEquals(0, squared.width % 2)
        assertTrue("Expected widened canvas > 1280, got ${squared.width}", squared.width > 1280)
        assertEquals(720, squared.height)
    }

    @Test
    fun verticalNonSquareStretchCorrectsHeightWhenAspectCorrectionBelow099() {
        val squared = DisplayGeometry.computeSquaredPixelSize(1280, 720, 160.0, 120.0)
        assertFalse(squared.usedFallback)
        assertTrue(squared.aspectCorrection < 0.99)
        assertEquals(1280, squared.width)
        assertEquals(0, squared.height % 2)
        assertTrue("Expected heightened canvas > 720, got ${squared.height}", squared.height > 720)
    }

    @Test
    fun squarePixelsWithinTolerancePreserveOriginalResolution() {
        val squared = DisplayGeometry.computeSquaredPixelSize(1920, 1080, 320.0, 180.0)
        assertFalse(squared.usedFallback)
        assertEquals(1920, squared.width)
        assertEquals(1080, squared.height)
    }

    @Test
    fun missingOrOutOfRangePhysicalSizeFallsBackCleanly() {
        listOf(
            null to 112.0,
            200.0 to null,
            0.0 to 112.0,
            1.0 to 112.0,
            501.0 to 250.0,
            Double.NaN to 112.0,
        ).forEach { (wMm, hMm) ->
            val squared = DisplayGeometry.computeSquaredPixelSize(1280, 720, wMm, hMm)
            assertTrue("Expected fallback for ($wMm, $hMm)", squared.usedFallback)
            assertEquals(1280, squared.width)
            assertEquals(720, squared.height)
        }
    }

    @Test
    fun resolveAppliesRotationViewAreasScaleHeuristicsAndZoomFactor() {
        val rawViewAreas =
            listOf(
                mapOf("originXPixels" to -10L, "originYPixels" to 20L, "widthPixels" to 1200L, "heightPixels" to 700L),
            )
        val parsed = DisplayGeometry.parseViewAreas(rawViewAreas)
        assertEquals(1, parsed.size)

        val result =
            DisplayGeometry.resolve(
                DisplayGeometry.DisplayInput(
                    pixelWidth = 720,
                    pixelHeight = 1280,
                    physicalWidthMm = 112.0,
                    physicalHeightMm = 200.0,
                    rotationDegrees = 90,
                    zoomFactor = 2.0,
                    viewAreas = parsed,
                ),
            )
        assertEquals(90, result.effectiveRotationDegrees)
        assertEquals(1280, result.squaredWidth)
        assertEquals(720, result.squaredHeight)
        assertEquals(3, result.recommendedScale)
        assertEquals(1.5, result.adjustedScale, 1e-6)
        assertEquals(0, result.activeViewArea?.originX)
        assertTrue(result.fallbackReasons.contains("clamped_negative_view_area_origin"))

        // Below 1122x684 threshold selects @2x
        val small =
            DisplayGeometry.resolve(
                DisplayGeometry.DisplayInput(
                    pixelWidth = 800,
                    pixelHeight = 480,
                    physicalWidthMm = 154.0,
                    physicalHeightMm = 86.0,
                ),
            )
        assertEquals(2, small.recommendedScale)
        assertEquals(2.0, small.adjustedScale, 1e-6)
    }

    @Test
    fun threeLayerTouchMappingHandlesViewAreaOffsetAndClampsInvalidBounds() {
        val area = DisplayGeometry.ViewArea(originX = 160, originY = 0, width = 1600, height = 720)
        val center =
            DisplayGeometry.mapTouchToNormalized(
                touchX = 640.0,
                touchY = 360.0,
                canvasWidth = 1280,
                canvasHeight = 720,
                activeViewArea = area,
                displayWidth = 1920,
                displayHeight = 720,
            )
        assertNotNull(center)
        assertEquals(960.0, center!!.viewX, 1e-6)
        assertEquals(360.0, center.viewY, 1e-6)
        assertEquals(0.5, center.normalizedX, 1e-6)
        assertEquals(0.5, center.normalizedY, 1e-6)

        assertNull(DisplayGeometry.mapTouchToNormalized(10.0, 10.0, 0, 720))
        assertNull(DisplayGeometry.mapTouchToNormalized(Double.NaN, 10.0, 1280, 720))
    }

    @Test
    fun compareShadowFlagsNonSquareRotationViewAreaPanelAndMissingInput() {
        val square =
            DisplayGeometry.compareShadow(
                DisplayGeometry.DisplayInput(
                    pixelWidth = 1920,
                    pixelHeight = 1080,
                    physicalWidthMm = 320.0,
                    physicalHeightMm = 180.0,
                ),
                legacyWidth = 1920,
                legacyHeight = 1080,
            )
        assertTrue(square.diffs.isEmpty())

        val nonSquare =
            DisplayGeometry.compareShadow(
                DisplayGeometry.DisplayInput(
                    pixelWidth = 1280,
                    pixelHeight = 720,
                    physicalWidthMm = 290.0,
                    physicalHeightMm = 110.0,
                ),
                legacyWidth = 1280,
                legacyHeight = 720,
            )
        assertTrue("non_square_pixels" in nonSquare.diffs)
        assertTrue("legacy_size_diff" in nonSquare.diffs)

        val rotatedViewArea =
            DisplayGeometry.compareShadow(
                DisplayGeometry.DisplayInput(
                    pixelWidth = 720,
                    pixelHeight = 1280,
                    physicalWidthMm = 112.0,
                    physicalHeightMm = 200.0,
                    rotationDegrees = 90,
                    viewAreas = listOf(DisplayGeometry.ViewArea(originX = -5, originY = 20, width = 1200, height = 700)),
                ),
                legacyWidth = 720,
                legacyHeight = 1280,
                panelHeightMismatch = true,
            )
        assertTrue("rotation" in rotatedViewArea.diffs)
        assertTrue("view_area_subset" in rotatedViewArea.diffs)
        assertTrue("legacy_size_diff" in rotatedViewArea.diffs)
        assertTrue("panel_mismatch" in rotatedViewArea.diffs)
        assertTrue("clamped_negative_view_area_origin" in rotatedViewArea.resolved!!.fallbackReasons)

        val missing = DisplayGeometry.compareShadow(null, legacyWidth = 1920, legacyHeight = 720)
        assertNull(missing.resolved)
        assertEquals(listOf("missing_display"), missing.diffs)
    }
}
