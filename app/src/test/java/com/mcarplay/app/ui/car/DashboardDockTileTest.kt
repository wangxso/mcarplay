package com.mcarplay.app.ui.car

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.widget.ImageButton
import com.mcarplay.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DashboardDockTileTest {
    @Test
    fun mapAndMusicOnlyShowGlassWhileUsingTheLineIcon() {
        for (fallback in listOf(R.drawable.ic_dashboard_map, R.drawable.ic_music)) {
            val button = ImageButton(RuntimeEnvironment.getApplication())
            val glass = ColorDrawable(Color.WHITE)
            val transparent = ColorDrawable(Color.TRANSPARENT)
            val app = ColorDrawable(Color.BLUE)

            fun render(icon: ColorDrawable?) {
                button.renderDashboardDockIcon(icon, fallback, Color.BLACK, plateOnFallback = true) { withPlate ->
                    button.applyDashboardDockTile(withPlate, { it }) { if (withPlate) glass else transparent }
                }
            }

            render(null)
            assertSame(glass, (button.background as InsetDrawable).drawable)
            assertEquals(16, button.paddingLeft)
            assertEquals(14, button.paddingTop)
            assertEquals(Color.BLACK, button.imageTintList?.defaultColor)

            render(app)
            assertSame(transparent, button.background)
            assertSame(app, button.drawable)
            assertEquals(3, button.paddingLeft)
            assertEquals(1, button.paddingTop)
            assertNull(button.imageTintList)

            render(null)
            assertTrue(button.background is InsetDrawable)
            assertEquals(16, button.paddingLeft)
        }
    }

    @Test
    fun settingsCanKeepAnUnplatedFallback() {
        val button = ImageButton(RuntimeEnvironment.getApplication())
        val transparent = ColorDrawable(Color.TRANSPARENT)
        button.renderDashboardDockIcon(null, R.drawable.ic_tab_settings, Color.BLACK, plateOnFallback = false) { withPlate ->
            button.applyDashboardDockTile(withPlate, { it }) { transparent }
        }
        assertSame(transparent, button.background)
        assertEquals(3, button.paddingLeft)
    }
}
