package com.mcarplay.app.ui.car

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DashboardLiquidGlassTest {
    @Test
    fun centerCropRectMatchesImageViewAspectAndCentersCrop() {
        assertEquals(Rect(200, 0, 1000, 800), centerCropRect(1200, 800, 1000, 1000))
        assertEquals(Rect(0, 100, 1000, 700), centerCropRect(1000, 800, 1000, 600))
        assertEquals(Rect(0, 0, 1920, 1080), centerCropRect(1920, 1080, 1280, 720))
    }

    @Test
    fun boxBlurSmoothsSharpTransitionsAndPreservesSolidColor() {
        val width = 12
        val height = 8
        val pixels =
            IntArray(width * height) { index ->
                val x = index % width
                if (x < width / 2) Color.BLACK else Color.WHITE
            }
        boxBlurArgb(pixels, width, height, radius = 2, passes = 3)
        val boundaryLeft = Color.red(pixels[width / 2 - 1])
        val boundaryRight = Color.red(pixels[width / 2])
        assertTrue(boundaryLeft in 1..254)
        assertTrue(boundaryRight in 1..254)

        val solidColor = 0xff3a6ea5.toInt()
        val solid = IntArray(width * height) { solidColor }
        boxBlurArgb(solid, width, height, radius = 3, passes = 3)
        assertTrue(solid.all { it == solidColor })

        val copy = IntArray(width * height) { index -> if (index % 2 == 0) Color.RED else Color.BLUE }
        val expected = copy.copyOf()
        boxBlurArgb(copy, width, height, radius = 0, passes = 3)
        assertTrue(copy.contentEquals(expected))
    }

    @Test
    fun liquidGlassTokensProvideDistinctTranslucentPalettesForDarkAndLight() {
        listOf(false, true).forEach { dark ->
            LiquidGlassVariant.entries.forEach { variant ->
                val tokens = liquidGlassTokens(variant, dark)
                assertTrue(Color.alpha(tokens.topTint) in 1..200)
                assertTrue(Color.alpha(tokens.midTint) in 1..200)
                assertTrue(Color.alpha(tokens.bottomTint) in 1..200)
                assertTrue(Color.alpha(tokens.rimStart) > 0)
            }
            val card = liquidGlassTokens(LiquidGlassVariant.CARD, dark)
            val subtle = liquidGlassTokens(LiquidGlassVariant.SUBTLE_CARD, dark)
            assertTrue(Color.alpha(subtle.topTint) < Color.alpha(card.topTint))
        }
    }

    @Test
    fun glassDrawableAndOffsetInRootHandleScrollAndDrawSafely() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val container = FrameLayout(context)
        val child = View(context)
        container.addView(child)
        root.addView(container)

        root.measure(
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1280, 720)
        container.layout(100, 40, 1100, 640)
        container.scrollTo(0, 35)
        child.layout(24, 60, 224, 260)

        val backdrop =
            DashboardGlassBackdrop(context) { dark ->
                Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(if (dark) 0xff1b2c3d.toInt() else 0xffcfdded.toInt())
                }
            }
        assertNull(backdrop.offsetInRoot(child))

        backdrop.attach(root)
        assertEquals(124f to 65f, backdrop.offsetInRoot(child))
        assertNotNull(backdrop.bitmapFor(dark = true))
        assertNotNull(backdrop.bitmapFor(dark = false))

        val drawable =
            LiquidGlassDrawable(
                hostView = child,
                backdrop = backdrop,
                variant = LiquidGlassVariant.ICON_TILE,
                cornerRadiusPx = 26f,
                borderWidthPx = 2f,
                isDark = { true },
            )
        drawable.setBounds(0, 0, 200, 200)
        drawable.draw(Canvas())

        val rim =
            GlassIconRimDrawable(
                cornerRadiusPx = 26f,
                borderWidthPx = 2f,
                isDark = { false },
            )
        rim.setBounds(0, 0, 200, 200)
        rim.draw(Canvas())

        backdrop.release()
    }
}
