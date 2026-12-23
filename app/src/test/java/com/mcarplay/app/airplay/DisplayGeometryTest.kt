package com.mcarplay.app.airplay

import com.mcarplay.app.input.TouchReports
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

    // ---- C4-3: 同一份流几何快照驱动 HID 逆映射 ----

    @Test
    fun streamGeometryMapsHidThroughActiveViewAreaAndNonSquareEncodedCanvas() {
        val input =
            DisplayGeometry.DisplayInput(
                pixelWidth = 1920,
                pixelHeight = 720,
                // 2.636 physical vs 2.667 pixel: correction < 0.99 → encoded height grows.
                physicalWidthMm = 290.0,
                physicalHeightMm = 110.0,
                viewAreas = listOf(DisplayGeometry.ViewArea(originX = 160, originY = 0, width = 1600, height = 720)),
                initialViewAreaIndex = 0,
            )
        val resolved = DisplayGeometry.resolve(input)
        val geometry =
            DisplayGeometry.buildStreamGeometry(
                input = input,
                displayWidth = 1920,
                displayHeight = 720,
                encodedWidth = resolved.squaredWidth,
                encodedHeight = resolved.squaredHeight,
            )!!
        assertEquals(1920, geometry.encodedWidth)
        assertEquals(728, geometry.encodedHeight)
        assertEquals(160, geometry.activeViewArea?.originX)
        assertTrue(geometry.isValid)
        assertTrue(geometry.describe().contains("display=1920x720 encoded=1920x728"))

        val range = TouchReports.CoordinateRange(0, 1919, 0, 719)
        // Left edge of the displayed video maps to source 0, not the legacy 160/1919 ratio.
        assertEquals(0 to 360, DisplayGeometry.mapHidToSource(160, 360, range, geometry, 1280, 720))
        // Right edge of the view area clamps to the last source pixel.
        assertEquals(1279 to 360, DisplayGeometry.mapHidToSource(1760, 360, range, geometry, 1280, 720))
        // Points in the letterbox are clamped to the video edge, never outside the source.
        assertEquals(0 to 360, DisplayGeometry.mapHidToSource(0, 360, range, geometry, 1280, 720))
        // Center is invariant.
        assertEquals(640 to 360, DisplayGeometry.mapHidToSource(960, 360, range, geometry, 1280, 720))
    }

    @Test
    fun streamGeometryInverseRotatesHidBeforeScalingToSource() {
        val input = DisplayGeometry.DisplayInput(pixelWidth = 1280, pixelHeight = 720, rotationDegrees = 90)
        val resolved = DisplayGeometry.resolve(input)
        assertEquals(720, resolved.squaredWidth)
        assertEquals(1280, resolved.squaredHeight)
        val geometry =
            DisplayGeometry.buildStreamGeometry(
                input = input,
                displayWidth = 1280,
                displayHeight = 720,
                encodedWidth = resolved.squaredWidth,
                encodedHeight = resolved.squaredHeight,
            )!!

        val range = TouchReports.CoordinateRange(0, 1279, 0, 719)
        // Display (0.25, 0.5) -> unrotated canvas (0.5, 0.75).
        assertEquals(640 to 539, DisplayGeometry.mapHidToSource(320, 360, range, geometry, 1280, 720))
        // Center stays centered under rotation (odd source height rounds to the nearest pixel).
        assertEquals(640 to 359, DisplayGeometry.mapHidToSource(640, 360, range, geometry, 1280, 720))
    }

    @Test
    fun streamGeometryMissingPhysicalSizeUsesRawCanvasAndClampsNegativeOrigin() {
        val input =
            DisplayGeometry.DisplayInput(
                pixelWidth = 1280,
                pixelHeight = 720,
                viewAreas = listOf(DisplayGeometry.ViewArea(originX = -10, originY = -5, width = 1000, height = 600)),
            )
        val resolved = DisplayGeometry.resolve(input)
        assertTrue(resolved.usedFallback)
        assertTrue(resolved.fallbackReasons.contains("missing_or_out_of_range_physical_size"))
        assertTrue(resolved.fallbackReasons.contains("clamped_negative_view_area_origin"))
        val geometry =
            DisplayGeometry.buildStreamGeometry(
                input = input,
                displayWidth = 1280,
                displayHeight = 720,
                encodedWidth = resolved.squaredWidth,
                encodedHeight = resolved.squaredHeight,
            )!!
        assertEquals(1280, geometry.encodedWidth)
        assertEquals(720, geometry.encodedHeight)
        assertEquals(0, geometry.activeViewArea?.originX)
        assertEquals(0, geometry.activeViewArea?.originY)

        val range = TouchReports.CoordinateRange(0, 1279, 0, 719)
        assertEquals(819 to 432, DisplayGeometry.mapHidToSource(640, 360, range, geometry, 1280, 720))
    }

    @Test
    fun streamGeometryAndHidMappingRefuseInvalidMetadata() {
        val input = DisplayGeometry.DisplayInput(pixelWidth = 1280, pixelHeight = 720)
        assertNull(DisplayGeometry.buildStreamGeometry(null, 1280, 720, 1280, 720))
        assertNull(DisplayGeometry.buildStreamGeometry(input, 1, 720, 1280, 720))
        assertNull(DisplayGeometry.buildStreamGeometry(input, 1280, 720, 0, 720))

        val geometry =
            DisplayGeometry.buildStreamGeometry(input, 1280, 720, 1280, 720)!!
        assertNull(DisplayGeometry.mapHidToSource(10, 10, TouchReports.CoordinateRange(0, 0, 0, 1), geometry, 1280, 720))
        assertNull(DisplayGeometry.mapHidToSource(10, 10, TouchReports.CoordinateRange(0, 100, 0, 100), geometry, 0, 720))
        assertNull(DisplayGeometry.mapHidToSource(10, 10, TouchReports.CoordinateRange(0, 100, 0, 100), geometry, 1280, 0))
    }

    @Test
    fun resolveHonoursDeclaredInitialViewAreaAndFallsBackWhenIndexIsInvalid() {
        val areas =
            listOf(
                DisplayGeometry.ViewArea(originX = 0, originY = 0, width = 1000, height = 720),
                DisplayGeometry.ViewArea(originX = 160, originY = 0, width = 1600, height = 720),
            )
        val declared =
            DisplayGeometry.resolve(
                DisplayGeometry.DisplayInput(
                    pixelWidth = 1920,
                    pixelHeight = 720,
                    viewAreas = areas,
                    initialViewAreaIndex = 1,
                ),
                useInitialViewArea = true,
            )
        assertEquals(1600, declared.activeViewArea?.width)
        assertEquals(160, declared.activeViewArea?.originX)

        val invalid =
            DisplayGeometry.resolve(
                DisplayGeometry.DisplayInput(
                    pixelWidth = 1920,
                    pixelHeight = 720,
                    viewAreas = areas,
                    initialViewAreaIndex = 9,
                ),
                useInitialViewArea = true,
            )
        assertEquals(1000, invalid.activeViewArea?.width)
        assertTrue(invalid.fallbackReasons.contains("ignored_invalid_initial_view_area"))
    }

    @Test
    fun initialViewAreaIndexStaysAlignedWithTheRawListAfterInvalidEntriesAreDropped() {
        val raw =
            listOf(
                DisplayGeometry.ViewArea(originX = 0, originY = 0, width = 900, height = 720),
                DisplayGeometry.ViewArea(originX = 0, originY = 0, width = 0, height = 720),
                DisplayGeometry.ViewArea(originX = 160, originY = 0, width = 1600, height = 720),
            )
        val latest =
            DisplayGeometry.resolve(
                DisplayGeometry.DisplayInput(
                    pixelWidth = 1920,
                    pixelHeight = 720,
                    viewAreas = raw,
                    initialViewAreaIndex = 2,
                ),
                useInitialViewArea = true,
            )
        // Raw index 2 is the third entry; sanitizing must not shift it to the second.
        assertEquals(1600, latest.activeViewArea?.width)
        assertEquals(160, latest.activeViewArea?.originX)

        // C4-2 shadow keeps the legacy first-area behavior when the flag is off.
        val shadow =
            DisplayGeometry.resolve(
                DisplayGeometry.DisplayInput(
                    pixelWidth = 1920,
                    pixelHeight = 720,
                    viewAreas = raw,
                    initialViewAreaIndex = 2,
                ),
            )
        assertEquals(900, shadow.activeViewArea?.width)
    }

    @Test
    fun streamGeometryInverseRotationHandles270AndViewAreaFrame() {
        val input270 = DisplayGeometry.DisplayInput(pixelWidth = 1280, pixelHeight = 720, rotationDegrees = 270)
        val resolved270 = DisplayGeometry.resolve(input270)
        assertEquals(720, resolved270.squaredWidth)
        assertEquals(1280, resolved270.squaredHeight)
        val geometry270 =
            DisplayGeometry.buildStreamGeometry(
                input = input270,
                displayWidth = 1280,
                displayHeight = 720,
                encodedWidth = resolved270.squaredWidth,
                encodedHeight = resolved270.squaredHeight,
            )!!
        val range = TouchReports.CoordinateRange(0, 1279, 0, 719)
        // Display (0.25, 0.5) -> 270° inverse: (1-v, u) = (0.4993, 0.2502).
        assertEquals(639 to 180, DisplayGeometry.mapHidToSource(320, 360, range, geometry270, 1280, 720))

        val rotViewInput =
            DisplayGeometry.DisplayInput(
                pixelWidth = 1280,
                pixelHeight = 720,
                rotationDegrees = 90,
                viewAreas = listOf(DisplayGeometry.ViewArea(originX = 100, originY = 50, width = 1000, height = 600)),
            )
        val rotViewResolved = DisplayGeometry.resolve(rotViewInput)
        val rotView =
            DisplayGeometry.buildStreamGeometry(
                input = rotViewInput,
                displayWidth = 1280,
                displayHeight = 720,
                encodedWidth = rotViewResolved.squaredWidth,
                encodedHeight = rotViewResolved.squaredHeight,
            )!!
        // HID (640,360) -> display (640.5,360.5) -> view area (0.5405,0.5175)
        // -> 90° inverse (0.5175,0.4595) -> source (662,330).
        assertEquals(662 to 330, DisplayGeometry.mapHidToSource(640, 360, range, rotView, 1280, 720))
    }
}
