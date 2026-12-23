package com.mcarplay.app.ui.car

import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.widget.ImageButton
import com.mcarplay.app.ui.car.CarDashboardActivity.Companion.DOCK_PLATE_GLYPH_INSET_DP
import com.mcarplay.app.ui.car.CarDashboardActivity.Companion.DOCK_TILE_DP
import com.mcarplay.app.ui.car.CarDashboardActivity.Companion.DOCK_TOUCH_HEIGHT_DP
import com.mcarplay.app.ui.car.CarDashboardActivity.Companion.DOCK_TOUCH_WIDTH_DP

internal fun ImageButton.applyDashboardDockTile(
    withPlate: Boolean,
    dp: (Int) -> Int,
    makeBackground: () -> Drawable,
) {
    val insetX = dp((DOCK_TOUCH_WIDTH_DP - DOCK_TILE_DP) / 2)
    val insetY = dp((DOCK_TOUCH_HEIGHT_DP - DOCK_TILE_DP) / 2)
    val tile = makeBackground()
    background = if (withPlate) InsetDrawable(tile, insetX, insetY, insetX, insetY) else tile
    val glyphInset = if (withPlate) dp(DOCK_PLATE_GLYPH_INSET_DP) else 0
    // Background assignment can change view padding; restore the correct artwork bounds afterward.
    setPadding(insetX + glyphInset, insetY + glyphInset, insetX + glyphInset, insetY + glyphInset)
}

internal fun ImageButton.renderDashboardDockIcon(
    icon: Drawable?,
    fallbackIcon: Int,
    fallbackTint: Int,
    plateOnFallback: Boolean,
    styleTile: (Boolean) -> Unit,
) {
    styleTile(plateOnFallback && icon == null)
    if (icon == null) {
        imageTintList = ColorStateList.valueOf(fallbackTint)
        setImageResource(fallbackIcon)
    } else {
        imageTintList = null
        setImageDrawable(icon)
    }
}
