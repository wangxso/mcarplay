package com.mcarplay.app.airplay

import kotlin.math.floor

/**
 * C4-1 pure-function display & touch geometry model derived from CarKit's
 * `CRDisplayScaleInfo` / `CRScreenScaleHeuristics` generic algorithm (#164 Section 4.2).
 *
 * Pure and side-effect-free: missing or out-of-range physical dimensions / `viewAreas`
 * always fall back cleanly without rejecting a connection or changing active video output.
 */
object DisplayGeometry {
    const val PHYSICAL_MIN_MM = 1.0
    const val PHYSICAL_MAX_MM = 500.0
    const val OPTIMAL_POINTS_PER_MM = 2.655
    const val ASPECT_CORRECTION_HIGH = 1.01
    const val ASPECT_CORRECTION_LOW = 0.99
    const val SCALE_3X_WIDTH_THRESHOLD = 1122.0
    const val SCALE_3X_HEIGHT_THRESHOLD = 684.0

    data class ViewArea(
        val originX: Int = 0,
        val originY: Int = 0,
        val width: Int,
        val height: Int,
        val safeAreaTop: Int = 0,
        val safeAreaBottom: Int = 0,
        val safeAreaLeft: Int = 0,
        val safeAreaRight: Int = 0,
    )

    data class DisplayInput(
        val pixelWidth: Int,
        val pixelHeight: Int,
        val physicalWidthMm: Double? = null,
        val physicalHeightMm: Double? = null,
        val rotationDegrees: Int = 0,
        val zoomFactor: Double = 1.0,
        val viewAreas: List<ViewArea> = emptyList(),
    )

    data class SquaredSize(
        val width: Int,
        val height: Int,
        val aspectCorrection: Double,
        val usedFallback: Boolean,
        val fallbackReason: String? = null,
    )

    data class ResolutionResult(
        val squaredWidth: Int,
        val squaredHeight: Int,
        val aspectCorrection: Double,
        val recommendedScale: Int,
        val adjustedScale: Double,
        val effectiveRotationDegrees: Int,
        val activeViewArea: ViewArea?,
        val usedFallback: Boolean,
        val fallbackReasons: List<String>,
    )

    data class NormalizedTouch(
        val viewX: Double,
        val viewY: Double,
        val normalizedX: Double,
        val normalizedY: Double,
    )

    data class ShadowDiff(
        val legacyWidth: Int?,
        val legacyHeight: Int?,
        val resolved: ResolutionResult?,
        val diffs: List<String>,
    )

    /**
     * C4-2 observe-only comparison between [resolve] and legacy `displays[0]` negotiation.
     * Returns semantic diff tags without changing any active stream or touch path.
     */
    fun compareShadow(
        input: DisplayInput?,
        legacyWidth: Int? = null,
        legacyHeight: Int? = null,
        panelHeightMismatch: Boolean = false,
    ): ShadowDiff {
        if (input == null) {
            return ShadowDiff(
                legacyWidth = legacyWidth,
                legacyHeight = legacyHeight,
                resolved = null,
                diffs = if (panelHeightMismatch) listOf("missing_display", "panel_mismatch") else listOf("missing_display"),
            )
        }
        val resolved = resolve(input)
        val swapped = resolved.effectiveRotationDegrees == 90 || resolved.effectiveRotationDegrees == 270
        val effPixelW = if (swapped) input.pixelHeight else input.pixelWidth
        val effPixelH = if (swapped) input.pixelWidth else input.pixelHeight

        val diffs = ArrayList<String>()
        if (resolved.squaredWidth != effPixelW || resolved.squaredHeight != effPixelH) {
            diffs += "non_square_pixels"
        }
        if (resolved.effectiveRotationDegrees != 0) {
            diffs += "rotation"
        }
        resolved.activeViewArea?.let { area ->
            if (area.originX != 0 ||
                area.originY != 0 ||
                area.width != resolved.squaredWidth ||
                area.height != resolved.squaredHeight
            ) {
                diffs += "view_area_subset"
            }
        }
        if (legacyWidth != null &&
            legacyHeight != null &&
            (legacyWidth != resolved.squaredWidth || legacyHeight != resolved.squaredHeight)
        ) {
            diffs += "legacy_size_diff"
        }
        if (panelHeightMismatch) {
            diffs += "panel_mismatch"
        }
        return ShadowDiff(
            legacyWidth = legacyWidth,
            legacyHeight = legacyHeight,
            resolved = resolved,
            diffs = diffs,
        )
    }

    fun hasValidPhysicalSize(
        widthMm: Double?,
        heightMm: Double?,
    ): Boolean =
        widthMm != null &&
            heightMm != null &&
            widthMm.isFinite() &&
            heightMm.isFinite() &&
            widthMm > PHYSICAL_MIN_MM &&
            widthMm <= PHYSICAL_MAX_MM &&
            heightMm > PHYSICAL_MIN_MM &&
            heightMm <= PHYSICAL_MAX_MM

    fun computeSquaredPixelSize(
        pixelWidth: Int,
        pixelHeight: Int,
        physicalWidthMm: Double?,
        physicalHeightMm: Double?,
    ): SquaredSize {
        if (pixelWidth < 2 || pixelHeight < 2) {
            return SquaredSize(
                width = pixelWidth,
                height = pixelHeight,
                aspectCorrection = 1.0,
                usedFallback = true,
                fallbackReason = "invalid_pixel_size",
            )
        }
        if (!hasValidPhysicalSize(physicalWidthMm, physicalHeightMm)) {
            return SquaredSize(
                width = pixelWidth,
                height = pixelHeight,
                aspectCorrection = 1.0,
                usedFallback = true,
                fallbackReason = "missing_or_out_of_range_physical_size",
            )
        }
        val physicalAspect = physicalWidthMm!! / physicalHeightMm!!
        val pixelAspect = pixelWidth.toDouble() / pixelHeight.toDouble()
        val aspectCorrection = physicalAspect / pixelAspect
        val (squaredW, squaredH) =
            when {
                aspectCorrection > ASPECT_CORRECTION_HIGH -> {
                    val w = (floor(pixelWidth * aspectCorrection).toInt() + 1) and 1.inv()
                    w.coerceAtLeast(2) to pixelHeight
                }
                aspectCorrection < ASPECT_CORRECTION_LOW -> {
                    val h = (floor(pixelHeight / aspectCorrection).toInt() + 1) and 1.inv()
                    pixelWidth to h.coerceAtLeast(2)
                }
                else -> pixelWidth to pixelHeight
            }
        return SquaredSize(
            width = squaredW,
            height = squaredH,
            aspectCorrection = aspectCorrection,
            usedFallback = false,
            fallbackReason = null,
        )
    }

    fun resolve(input: DisplayInput): ResolutionResult {
        val reasons = ArrayList<String>()
        val normalizedRotation = normalizeRotation(input.rotationDegrees)
        val swapped = normalizedRotation == 90 || normalizedRotation == 270
        val effPixelW = if (swapped) input.pixelHeight else input.pixelWidth
        val effPixelH = if (swapped) input.pixelWidth else input.pixelHeight
        val effPhysW = if (swapped) input.physicalHeightMm else input.physicalWidthMm
        val effPhysH = if (swapped) input.physicalWidthMm else input.physicalHeightMm

        val squared = computeSquaredPixelSize(effPixelW, effPixelH, effPhysW, effPhysH)
        if (squared.usedFallback && squared.fallbackReason != null) {
            reasons += squared.fallbackReason
        }

        val sanitizedViewAreas =
            input.viewAreas.mapNotNull { area ->
                if (area.width <= 0 || area.height <= 0) {
                    reasons += "ignored_non_positive_view_area"
                    null
                } else if (area.originX < 0 || area.originY < 0) {
                    reasons += "clamped_negative_view_area_origin"
                    area.copy(originX = area.originX.coerceAtLeast(0), originY = area.originY.coerceAtLeast(0))
                } else {
                    area
                }
            }
        val primaryViewArea = sanitizedViewAreas.firstOrNull()
        val heuristicW = primaryViewArea?.width?.toDouble() ?: squared.width.toDouble()
        val heuristicH = primaryViewArea?.height?.toDouble() ?: squared.height.toDouble()
        val scale =
            if (heuristicW >= SCALE_3X_WIDTH_THRESHOLD && heuristicH >= SCALE_3X_HEIGHT_THRESHOLD) {
                3
            } else {
                2
            }
        val safeZoom = if (input.zoomFactor.isFinite() && input.zoomFactor > 0.0) input.zoomFactor else 1.0
        val adjustedScale = scale.toDouble() / safeZoom
        return ResolutionResult(
            squaredWidth = squared.width,
            squaredHeight = squared.height,
            aspectCorrection = squared.aspectCorrection,
            recommendedScale = scale,
            adjustedScale = adjustedScale,
            effectiveRotationDegrees = normalizedRotation,
            activeViewArea = primaryViewArea,
            usedFallback = squared.usedFallback,
            fallbackReasons = reasons.distinct(),
        )
    }

    fun parseViewAreas(raw: Any?): List<ViewArea> {
        val list = raw as? List<*> ?: return emptyList()
        return list.mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val width = (map["widthPixels"] as? Number ?: map["width"] as? Number)?.toInt() ?: return@mapNotNull null
            val height = (map["heightPixels"] as? Number ?: map["height"] as? Number)?.toInt() ?: return@mapNotNull null
            val originX = (map["originXPixels"] as? Number ?: map["originX"] as? Number ?: map["x"] as? Number)?.toInt() ?: 0
            val originY = (map["originYPixels"] as? Number ?: map["originY"] as? Number ?: map["y"] as? Number)?.toInt() ?: 0
            ViewArea(
                originX = originX,
                originY = originY,
                width = width,
                height = height,
            )
        }
    }

    /**
     * Pure 3-layer touch coordinate mapping:
     * 1. CarWith/encoded stream canvas `(canvasWidth x canvasHeight)` -> `[0, 1]`
     * 2. Active receiver `viewArea` `(originX, originY, width, height)`
     * 3. Receiver full display `(displayWidth x displayHeight)` normalized `[0, 1]`.
     */
    fun mapTouchToNormalized(
        touchX: Double,
        touchY: Double,
        canvasWidth: Int,
        canvasHeight: Int,
        activeViewArea: ViewArea? = null,
        displayWidth: Int? = null,
        displayHeight: Int? = null,
    ): NormalizedTouch? {
        if (canvasWidth <= 0 || canvasHeight <= 0 || !touchX.isFinite() || !touchY.isFinite()) return null
        val canvasU = (touchX / canvasWidth.toDouble()).coerceIn(0.0, 1.0)
        val canvasV = (touchY / canvasHeight.toDouble()).coerceIn(0.0, 1.0)
        val usableViewArea = activeViewArea?.takeIf { it.width > 0 && it.height > 0 }
        val viewX =
            if (usableViewArea != null) {
                usableViewArea.originX.coerceAtLeast(0).toDouble() + canvasU * usableViewArea.width.toDouble()
            } else {
                canvasU * (displayWidth?.takeIf { it > 0 } ?: canvasWidth).toDouble()
            }
        val viewY =
            if (usableViewArea != null) {
                usableViewArea.originY.coerceAtLeast(0).toDouble() + canvasV * usableViewArea.height.toDouble()
            } else {
                canvasV * (displayHeight?.takeIf { it > 0 } ?: canvasHeight).toDouble()
            }
        val totalW =
            (
                displayWidth?.takeIf { it > 0 }
                    ?: usableViewArea?.let { it.originX.coerceAtLeast(0) + it.width }
                    ?: canvasWidth
            ).toDouble()
        val totalH =
            (
                displayHeight?.takeIf { it > 0 }
                    ?: usableViewArea?.let { it.originY.coerceAtLeast(0) + it.height }
                    ?: canvasHeight
            ).toDouble()
        return NormalizedTouch(
            viewX = viewX,
            viewY = viewY,
            normalizedX = (viewX / totalW).coerceIn(0.0, 1.0),
            normalizedY = (viewY / totalH).coerceIn(0.0, 1.0),
        )
    }

    private fun normalizeRotation(degrees: Int): Int {
        val mod = ((degrees % 360) + 360) % 360
        return when (mod) {
            90, 180, 270 -> mod
            else -> 0
        }
    }
}
