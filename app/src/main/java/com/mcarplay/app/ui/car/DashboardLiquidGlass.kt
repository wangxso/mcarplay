package com.mcarplay.app.ui.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

internal enum class LiquidGlassVariant {
    CARD,
    SUBTLE_CARD,
    ICON_TILE,
    CONTROL_BUTTON,
}

internal data class LiquidGlassTokens(
    val topTint: Int,
    val midTint: Int,
    val bottomTint: Int,
    val sheenTop: Int,
    val rimStart: Int,
    val rimMid: Int,
    val rimEnd: Int,
    val outerHairline: Int,
)

internal fun liquidGlassTokens(
    variant: LiquidGlassVariant,
    dark: Boolean,
): LiquidGlassTokens =
    when (variant) {
        LiquidGlassVariant.CARD ->
            if (dark) {
                LiquidGlassTokens(
                    topTint = 0x56233447,
                    midTint = 0x421a2838,
                    bottomTint = 0x5c14202e,
                    sheenTop = 0x22ffffff,
                    rimStart = 0x85ffffff.toInt(),
                    rimMid = 0x1cffffff,
                    rimEnd = 0x489ed1ff,
                    outerHairline = 0x2a000000,
                )
            } else {
                LiquidGlassTokens(
                    topTint = 0x66ffffff,
                    midTint = 0x44f4f8fd,
                    bottomTint = 0x58e4eef9,
                    sheenTop = 0x48ffffff,
                    rimStart = 0xdeffffff.toInt(),
                    rimMid = 0x3affffff,
                    rimEnd = 0x80ffffff.toInt(),
                    outerHairline = 0x1e162c45,
                )
            }

        LiquidGlassVariant.SUBTLE_CARD ->
            if (dark) {
                LiquidGlassTokens(
                    topTint = 0x3825374a,
                    midTint = 0x261a2838,
                    bottomTint = 0x3a14202e,
                    sheenTop = 0x1affffff,
                    rimStart = 0x6effffff,
                    rimMid = 0x16ffffff,
                    rimEnd = 0x3c9ed1ff,
                    outerHairline = 0x20000000,
                )
            } else {
                LiquidGlassTokens(
                    topTint = 0x44ffffff,
                    midTint = 0x28f4f8fd,
                    bottomTint = 0x38e4eef9,
                    sheenTop = 0x36ffffff,
                    rimStart = 0xc8ffffff.toInt(),
                    rimMid = 0x2cffffff,
                    rimEnd = 0x66ffffff,
                    outerHairline = 0x18162c45,
                )
            }

        LiquidGlassVariant.ICON_TILE ->
            if (dark) {
                LiquidGlassTokens(
                    topTint = 0x68334960,
                    midTint = 0x4e25384d,
                    bottomTint = 0x661a2a3b,
                    sheenTop = 0x36ffffff,
                    rimStart = 0xa8ffffff.toInt(),
                    rimMid = 0x24ffffff,
                    rimEnd = 0x5c9ed1ff,
                    outerHairline = 0x30000000,
                )
            } else {
                LiquidGlassTokens(
                    topTint = 0x80ffffff.toInt(),
                    midTint = 0x56eef5fc,
                    bottomTint = 0x6edeeaf7,
                    sheenTop = 0x5cffffff,
                    rimStart = 0xebffffff.toInt(),
                    rimMid = 0x42ffffff,
                    rimEnd = 0x99ffffff.toInt(),
                    outerHairline = 0x22162c45,
                )
            }

        LiquidGlassVariant.CONTROL_BUTTON ->
            if (dark) {
                LiquidGlassTokens(
                    topTint = 0x4d3a5168,
                    midTint = 0x382a3d52,
                    bottomTint = 0x4a203042,
                    sheenTop = 0x28ffffff,
                    rimStart = 0x76ffffff,
                    rimMid = 0x18ffffff,
                    rimEnd = 0x409ed1ff,
                    outerHairline = 0x24000000,
                )
            } else {
                LiquidGlassTokens(
                    topTint = 0x64ffffff,
                    midTint = 0x44edf3fa,
                    bottomTint = 0x58dde8f5,
                    sheenTop = 0x44ffffff,
                    rimStart = 0xd6ffffff.toInt(),
                    rimMid = 0x34ffffff,
                    rimEnd = 0x72ffffff,
                    outerHairline = 0x18162c45,
                )
            }
    }

internal fun centerCropRect(
    srcWidth: Int,
    srcHeight: Int,
    dstWidth: Int,
    dstHeight: Int,
): Rect {
    if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) {
        return Rect(0, 0, srcWidth.coerceAtLeast(0), srcHeight.coerceAtLeast(0))
    }
    val srcAspect = srcWidth.toFloat() / srcHeight.toFloat()
    val dstAspect = dstWidth.toFloat() / dstHeight.toFloat()
    return if (srcAspect > dstAspect) {
        val cropW = (srcHeight * dstAspect).toInt().coerceIn(1, srcWidth)
        val left = (srcWidth - cropW) / 2
        Rect(left, 0, left + cropW, srcHeight)
    } else if (srcAspect < dstAspect) {
        val cropH = (srcWidth / dstAspect).toInt().coerceIn(1, srcHeight)
        val top = (srcHeight - cropH) / 2
        Rect(0, top, srcWidth, top + cropH)
    } else {
        Rect(0, 0, srcWidth, srcHeight)
    }
}

internal fun boxBlurArgb(
    pixels: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    passes: Int = 3,
) {
    if (width <= 0 || height <= 0 || radius <= 0 || passes <= 0 || pixels.size < width * height) return
    val scratch = IntArray(width * height)
    val kernel = radius * 2 + 1
    repeat(passes) {
        // Horizontal pass: pixels -> scratch
        for (y in 0 until height) {
            val rowOffset = y * width
            var sumA = 0
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (k in -radius..radius) {
                val sample = pixels[rowOffset + k.coerceIn(0, width - 1)]
                sumA += (sample ushr 24) and 0xff
                sumR += (sample ushr 16) and 0xff
                sumG += (sample ushr 8) and 0xff
                sumB += sample and 0xff
            }
            for (x in 0 until width) {
                scratch[rowOffset + x] =
                    ((sumA / kernel) shl 24) or
                    ((sumR / kernel) shl 16) or
                    ((sumG / kernel) shl 8) or
                    (sumB / kernel)
                val outX = (x - radius).coerceIn(0, width - 1)
                val inX = (x + radius + 1).coerceIn(0, width - 1)
                val outSample = pixels[rowOffset + outX]
                val inSample = pixels[rowOffset + inX]
                sumA += ((inSample ushr 24) and 0xff) - ((outSample ushr 24) and 0xff)
                sumR += ((inSample ushr 16) and 0xff) - ((outSample ushr 16) and 0xff)
                sumG += ((inSample ushr 8) and 0xff) - ((outSample ushr 8) and 0xff)
                sumB += (inSample and 0xff) - (outSample and 0xff)
            }
        }
        // Vertical pass: scratch -> pixels
        for (x in 0 until width) {
            var sumA = 0
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (k in -radius..radius) {
                val sample = scratch[k.coerceIn(0, height - 1) * width + x]
                sumA += (sample ushr 24) and 0xff
                sumR += (sample ushr 16) and 0xff
                sumG += (sample ushr 8) and 0xff
                sumB += sample and 0xff
            }
            for (y in 0 until height) {
                pixels[y * width + x] =
                    ((sumA / kernel) shl 24) or
                    ((sumR / kernel) shl 16) or
                    ((sumG / kernel) shl 8) or
                    (sumB / kernel)
                val outY = (y - radius).coerceIn(0, height - 1)
                val inY = (y + radius + 1).coerceIn(0, height - 1)
                val outSample = scratch[outY * width + x]
                val inSample = scratch[inY * width + x]
                sumA += ((inSample ushr 24) and 0xff) - ((outSample ushr 24) and 0xff)
                sumR += ((inSample ushr 16) and 0xff) - ((outSample ushr 16) and 0xff)
                sumG += ((inSample ushr 8) and 0xff) - ((outSample ushr 8) and 0xff)
                sumB += (inSample and 0xff) - (outSample and 0xff)
            }
        }
    }
}

internal fun boostVibrancyArgb(
    pixels: IntArray,
    factor: Float = 1.18f,
) {
    for (index in pixels.indices) {
        val color = pixels[index]
        val a = (color ushr 24) and 0xff
        val r = (color ushr 16) and 0xff
        val g = (color ushr 8) and 0xff
        val b = color and 0xff
        val luma = 0.299f * r + 0.587f * g + 0.114f * b
        val outR = (luma + (r - luma) * factor).toInt().coerceIn(0, 255)
        val outG = (luma + (g - luma) * factor).toInt().coerceIn(0, 255)
        val outB = (luma + (b - luma) * factor).toInt().coerceIn(0, 255)
        pixels[index] = (a shl 24) or (outR shl 16) or (outG shl 8) or outB
    }
}

internal class DashboardGlassBackdrop(
    private val context: Context,
    private val decodeWallpaper: (Boolean) -> Bitmap? = { dark ->
        val resId = dashboardWallpaperResource(dark)
        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
        runCatching { BitmapFactory.decodeResource(context.resources, resId, options) }.getOrNull()
            ?: runCatching {
                context.resources.openRawResource(resId).use { stream ->
                    BitmapFactory.decodeStream(stream, null, options)
                }
            }.getOrNull()
    },
) {
    private var rootView: View? = null
    private var cachedDark: Boolean? = null
    private var cachedWidth = 0
    private var cachedHeight = 0
    private var cachedBitmap: Bitmap? = null

    fun attach(root: View) {
        rootView = root
    }

    fun onThemeChanged(dark: Boolean) {
        if (cachedDark != dark) {
            releaseBitmap()
        }
    }

    fun rootSize(): Pair<Int, Int>? {
        val root = rootView ?: return null
        if (root.width <= 0 || root.height <= 0) return null
        return root.width to root.height
    }

    fun bitmapFor(dark: Boolean): Bitmap? {
        val root = rootView ?: return null
        val rootW = root.width
        val rootH = root.height
        if (rootW <= 0 || rootH <= 0) return null
        val existing = cachedBitmap
        if (existing != null && cachedDark == dark && cachedWidth == rootW && cachedHeight == rootH) {
            return existing
        }
        releaseBitmap()
        val built = buildBlurredWallpaper(rootW, rootH, dark) ?: return null
        cachedBitmap = built
        cachedDark = dark
        cachedWidth = rootW
        cachedHeight = rootH
        return built
    }

    fun offsetInRoot(view: View): Pair<Float, Float>? {
        val root = rootView ?: return null
        if (root.width <= 0 || root.height <= 0) return null
        var x = 0f
        var y = 0f
        var current: View? = view
        while (current != null && current !== root) {
            x += current.left - current.scrollX + current.translationX
            y += current.top - current.scrollY + current.translationY
            current = current.parent as? View
        }
        return if (current === root) x to y else null
    }

    fun release() {
        releaseBitmap()
        rootView = null
    }

    private fun releaseBitmap() {
        cachedBitmap?.recycle()
        cachedBitmap = null
        cachedDark = null
        cachedWidth = 0
        cachedHeight = 0
    }

    private fun buildBlurredWallpaper(
        rootWidth: Int,
        rootHeight: Int,
        dark: Boolean,
    ): Bitmap? {
        val decoded = decodeWallpaper(dark) ?: return null
        return try {
            val maxDim = 240f
            val scale = maxDim / maxOf(rootWidth, rootHeight).coerceAtLeast(1)
            val targetW = (rootWidth * scale).toInt().coerceIn(32, 240)
            val targetH = (rootHeight * scale).toInt().coerceIn(32, 240)
            val cropped = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(cropped)
            val srcRect = centerCropRect(decoded.width, decoded.height, rootWidth, rootHeight)
            val dstRect = Rect(0, 0, targetW, targetH)
            canvas.drawBitmap(decoded, srcRect, dstRect, Paint(Paint.FILTER_BITMAP_FLAG))
            // Match the subtle scrim applied to the wallpaper ImageView in DashboardWallpaper.kt.
            canvas.drawColor(if (dark) 0x24000000 else 0x18000000)
            val pixels = IntArray(targetW * targetH)
            cropped.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
            boxBlurArgb(pixels, targetW, targetH, radius = 6, passes = 3)
            boostVibrancyArgb(pixels, factor = 1.18f)
            cropped.setPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
            cropped
        } finally {
            decoded.recycle()
        }
    }
}

internal class LiquidGlassDrawable(
    private val hostView: View,
    private val backdrop: DashboardGlassBackdrop,
    private val variant: LiquidGlassVariant,
    private val cornerRadiusPx: Float,
    private val borderWidthPx: Float,
    private val isDark: () -> Boolean,
) : Drawable() {
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val hairlinePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
        }
    private val clipPath = Path()
    private val rectF = RectF()
    private val srcRect = Rect()
    private val dstRect = Rect()

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val dark = isDark()
        val tokens = liquidGlassTokens(variant, dark)
        rectF.set(bounds)

        val save = canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        canvas.clipPath(clipPath)

        val blurred = backdrop.bitmapFor(dark)
        val rootSize = backdrop.rootSize()
        val offset = backdrop.offsetInRoot(hostView)
        if (blurred != null && rootSize != null && offset != null) {
            val (rootW, rootH) = rootSize
            val (offsetX, offsetY) = offset
            val scaleX = blurred.width.toFloat() / rootW
            val scaleY = blurred.height.toFloat() / rootH
            val viewLeft = offsetX + bounds.left
            val viewTop = offsetY + bounds.top
            val viewRight = viewLeft + bounds.width()
            val viewBottom = viewTop + bounds.height()
            srcRect.set(
                (viewLeft * scaleX).toInt().coerceIn(0, blurred.width - 1),
                (viewTop * scaleY).toInt().coerceIn(0, blurred.height - 1),
                (viewRight * scaleX).toInt().coerceIn(1, blurred.width),
                (viewBottom * scaleY).toInt().coerceIn(1, blurred.height),
            )
            if (srcRect.right <= srcRect.left) srcRect.right = (srcRect.left + 1).coerceAtMost(blurred.width)
            if (srcRect.bottom <= srcRect.top) srcRect.bottom = (srcRect.top + 1).coerceAtMost(blurred.height)
            dstRect.set(bounds)
            canvas.drawBitmap(blurred, srcRect, dstRect, bitmapPaint)
        }

        fillPaint.shader =
            LinearGradient(
                rectF.left,
                rectF.top,
                rectF.right,
                rectF.bottom,
                intArrayOf(tokens.topTint, tokens.midTint, tokens.bottomTint),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        canvas.drawRect(rectF, fillPaint)

        val sheenBottom = rectF.top + rectF.height() * 0.44f
        sheenPaint.shader =
            LinearGradient(
                rectF.left,
                rectF.top,
                rectF.left,
                sheenBottom,
                tokens.sheenTop,
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
        canvas.drawRect(rectF.left, rectF.top, rectF.right, sheenBottom, sheenPaint)
        canvas.restoreToCount(save)

        val inset = borderWidthPx * 0.5f
        rectF.set(
            bounds.left + inset,
            bounds.top + inset,
            bounds.right - inset,
            bounds.bottom - inset,
        )
        val innerRadius = (cornerRadiusPx - inset).coerceAtLeast(0f)
        borderPaint.strokeWidth = borderWidthPx
        borderPaint.shader =
            LinearGradient(
                rectF.left,
                rectF.top,
                rectF.right,
                rectF.bottom,
                intArrayOf(tokens.rimStart, tokens.rimMid, tokens.rimEnd),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP,
            )
        canvas.drawRoundRect(rectF, innerRadius, innerRadius, borderPaint)

        hairlinePaint.color = tokens.outerHairline
        val outerInset = 0.5f
        rectF.set(
            bounds.left + outerInset,
            bounds.top + outerInset,
            bounds.right - outerInset,
            bounds.bottom - outerInset,
        )
        canvas.drawRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, hairlinePaint)
    }

    override fun getOutline(outline: Outline) {
        outline.setRoundRect(bounds, cornerRadiusPx)
    }

    override fun setAlpha(alpha: Int) {
        bitmapPaint.alpha = alpha
        fillPaint.alpha = alpha
        sheenPaint.alpha = alpha
        borderPaint.alpha = alpha
        hairlinePaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bitmapPaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
        sheenPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
        hairlinePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal class GlassIconRimDrawable(
    private val cornerRadiusPx: Float,
    private val borderWidthPx: Float,
    private val isDark: () -> Boolean,
) : Drawable() {
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val clipPath = Path()
    private val rectF = RectF()

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val tokens = liquidGlassTokens(LiquidGlassVariant.ICON_TILE, isDark())
        rectF.set(bounds)
        val save = canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        canvas.clipPath(clipPath)
        val sheenBottom = rectF.top + rectF.height() * 0.34f
        sheenPaint.shader =
            LinearGradient(
                rectF.left,
                rectF.top,
                rectF.left,
                sheenBottom,
                0x28ffffff,
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
        canvas.drawRect(rectF.left, rectF.top, rectF.right, sheenBottom, sheenPaint)
        canvas.restoreToCount(save)

        val inset = borderWidthPx * 0.5f
        rectF.set(
            bounds.left + inset,
            bounds.top + inset,
            bounds.right - inset,
            bounds.bottom - inset,
        )
        val innerRadius = (cornerRadiusPx - inset).coerceAtLeast(0f)
        borderPaint.strokeWidth = borderWidthPx
        borderPaint.shader =
            LinearGradient(
                rectF.left,
                rectF.top,
                rectF.right,
                rectF.bottom,
                intArrayOf(tokens.rimStart, tokens.rimMid, tokens.rimEnd),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP,
            )
        canvas.drawRoundRect(rectF, innerRadius, innerRadius, borderPaint)
    }

    override fun setAlpha(alpha: Int) {
        sheenPaint.alpha = alpha
        borderPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        sheenPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
