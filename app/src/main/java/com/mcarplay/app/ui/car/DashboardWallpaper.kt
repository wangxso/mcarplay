package com.mcarplay.app.ui.car

import android.content.Context
import android.graphics.PorterDuff
import android.view.View
import android.widget.ImageView
import com.mcarplay.app.R

/** A static, non-interactive background shared by the navigation and app pages. */
internal fun createDashboardWallpaper(context: Context): ImageView =
    ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

internal fun ImageView.updateDashboardWallpaper(dark: Boolean) {
    setImageResource(dashboardWallpaperResource(dark))
    setColorFilter(if (dark) 0x24000000 else 0x18000000, PorterDuff.Mode.SRC_OVER)
}

internal fun dashboardWallpaperResource(dark: Boolean): Int =
    if (dark) R.drawable.dashboard_wallpaper_night else R.drawable.dashboard_wallpaper_day
