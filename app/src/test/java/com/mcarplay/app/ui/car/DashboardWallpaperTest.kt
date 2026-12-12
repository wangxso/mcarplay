package com.mcarplay.app.ui.car

import android.view.View
import android.widget.ImageView
import com.mcarplay.app.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DashboardWallpaperTest {
    @Test
    fun fillsTheScreenWithoutStretchingAndSwitchesArtworkWithTheme() {
        val wallpaper = createDashboardWallpaper(RuntimeEnvironment.getApplication())
        assertEquals(ImageView.ScaleType.CENTER_CROP, wallpaper.scaleType)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, wallpaper.importantForAccessibility)

        assertEquals(R.drawable.dashboard_wallpaper_day, dashboardWallpaperResource(dark = false))
        assertEquals(R.drawable.dashboard_wallpaper_night, dashboardWallpaperResource(dark = true))
    }
}
