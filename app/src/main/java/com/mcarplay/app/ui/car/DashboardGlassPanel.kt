package com.mcarplay.app.ui.car

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal data class DashboardPanelOption(
    val label: String,
    val selected: Boolean = false,
    val hasChevron: Boolean = false,
    val onSelect: () -> Unit,
)

internal data class DashboardPanelSize(
    val widthPx: Int,
    val maxHeightPx: Int,
)

internal fun dashboardPanelSize(
    containerWidthPx: Int,
    containerHeightPx: Int,
    density: Float,
): DashboardPanelSize {
    fun dp(value: Int): Int = (value * density + 0.5f).toInt()
    val horizontalMargin = dp(32)
    val verticalMargin = dp(32)
    val maxWidth = (containerWidthPx - horizontalMargin).coerceAtLeast(1)
    val width = minOf((containerWidthPx * 0.56f).toInt(), dp(360)).coerceAtMost(maxWidth).coerceAtLeast(1)
    val maxHeight = (containerHeightPx - verticalMargin).coerceAtLeast(1)
    return DashboardPanelSize(widthPx = width, maxHeightPx = maxHeight)
}

internal fun dashboardPanelScrimColor(dark: Boolean): Int = if (dark) 0x78060c14 else 0x520e1b2a

/** The overlay shares a window with the dashboard, so it has to manage focus explicitly. */
internal class DashboardPanelFocus(
    private val background: ViewGroup,
) {
    private var previousFocus: View? = null
    private var restoreBackground: (() -> Unit)? = null

    fun enter(initialFocus: View) {
        if (restoreBackground == null) {
            previousFocus = background.findFocus()
            val oldFocusability = background.descendantFocusability
            val oldAccessibility = background.importantForAccessibility
            restoreBackground = {
                background.descendantFocusability = oldFocusability
                background.importantForAccessibility = oldAccessibility
            }
            background.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            background.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        initialFocus.requestFocus()
    }

    fun exit() {
        restoreBackground?.invoke()
        restoreBackground = null
        previousFocus?.takeIf { it.isShown }?.requestFocus()
        previousFocus = null
    }
}

internal fun createDashboardGlassPanel(
    context: Context,
    heading: String,
    closeDescription: String,
    options: List<DashboardPanelOption>,
    palette: DashboardPalette,
    dark: Boolean,
    backdrop: DashboardGlassBackdrop,
    containerWidthPx: Int,
    containerHeightPx: Int,
    onDismiss: () -> Unit,
    onOptionClick: (DashboardPanelOption) -> Unit,
    onInvalidateSubtree: (View) -> Unit,
    onInitialFocus: (View) -> Unit = {},
): View {
    val density = context.resources.displayMetrics.density

    fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    fun roundedMask(
        color: Int,
        radiusDp: Int,
    ) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    val panelSize = dashboardPanelSize(containerWidthPx, containerHeightPx, density)
    val maxListHeight = (panelSize.maxHeightPx - dp(96)).coerceAtLeast(dp(120))

    val card =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipToOutline = true
            isClickable = true
            elevation = dp(12).toFloat()
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background =
                LiquidGlassDrawable(
                    hostView = this,
                    backdrop = backdrop,
                    variant = LiquidGlassVariant.CARD,
                    cornerRadiusPx = dp(24).toFloat(),
                    borderWidthPx = 1.2f * density,
                    isDark = { dark },
                )
        }

    val header =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
    val headingView =
        TextView(context).apply {
            text = heading
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
    val closeButton =
        TextView(context).apply {
            text = "✕"
            textSize = 16f
            gravity = Gravity.CENTER
            contentDescription = closeDescription
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            clipToOutline = true
            setTextColor(palette.text)
            background =
                RippleDrawable(
                    ColorStateList.valueOf(palette.ripple),
                    LiquidGlassDrawable(
                        hostView = this,
                        backdrop = backdrop,
                        variant = LiquidGlassVariant.CONTROL_BUTTON,
                        cornerRadiusPx = dp(20).toFloat(),
                        borderWidthPx = dp(1).toFloat(),
                        isDark = { dark },
                    ),
                    roundedMask(Color.WHITE, 20),
                )
            setOnClickListener { onDismiss() }
        }
    header.addView(headingView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    header.addView(closeButton, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(12) })
    onInitialFocus(closeButton)
    card.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    val divider =
        View(context).apply {
            setBackgroundColor(if (dark) 0x22ffffff else 0x1a162c45)
        }
    card.addView(
        divider,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
            topMargin = dp(12)
            bottomMargin = dp(12)
        },
    )

    val listColumn =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
    options.forEachIndexed { index, option ->
        val row =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                clipToOutline = true
                isClickable = true
                isFocusable = true
                contentDescription = option.label
                setPadding(dp(16), dp(12), dp(16), dp(12))
                val baseDrawable =
                    if (option.selected) {
                        val accentFill = ((if (dark) 0x38 else 0x22) shl 24) or (palette.accent and 0x00ffffff)
                        GradientDrawable().apply {
                            setColor(accentFill)
                            cornerRadius = dp(14).toFloat()
                            setStroke(dp(1).coerceAtLeast(1), palette.accent)
                        }
                    } else {
                        LiquidGlassDrawable(
                            hostView = this,
                            backdrop = backdrop,
                            variant = LiquidGlassVariant.CONTROL_BUTTON,
                            cornerRadiusPx = dp(14).toFloat(),
                            borderWidthPx = dp(1).toFloat(),
                            isDark = { dark },
                        )
                    }
                background =
                    RippleDrawable(
                        ColorStateList.valueOf(palette.ripple),
                        baseDrawable,
                        roundedMask(Color.WHITE, 14),
                    )
                setOnClickListener { onOptionClick(option) }
            }
        val optionLabel =
            TextView(context).apply {
                text = option.label
                textSize = 16f
                typeface = if (option.selected) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
                setTextColor(if (option.selected) palette.accent else palette.text)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        row.addView(optionLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (option.selected || option.hasChevron) {
            val trailing =
                TextView(context).apply {
                    text = if (option.selected) "✓" else "›"
                    textSize = if (option.selected) 17f else 20f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(if (option.selected) palette.accent else palette.muted)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            row.addView(
                trailing,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(10)
                },
            )
        }
        listColumn.addView(
            row,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) topMargin = dp(10)
            },
        )
    }

    val scroll =
        MaxHeightScrollView(context, maxListHeight) {
            onInvalidateSubtree(listColumn)
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(listColumn, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
    card.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    return FrameLayout(context).apply {
        setBackgroundColor(dashboardPanelScrimColor(dark))
        isClickable = true
        isFocusable = true
        setOnClickListener { onDismiss() }
        addView(
            card,
            FrameLayout.LayoutParams(panelSize.widthPx, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
    }
}

private class MaxHeightScrollView(
    context: Context,
    private val maxHeightPx: Int,
    private val onScrollChangedCallback: () -> Unit,
) : ScrollView(context) {
    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val constrained =
            if (maxHeightPx > 0) {
                MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            } else {
                heightMeasureSpec
            }
        super.onMeasure(widthMeasureSpec, constrained)
    }

    override fun onScrollChanged(
        l: Int,
        t: Int,
        oldl: Int,
        oldt: Int,
    ) {
        super.onScrollChanged(l, t, oldl, oldt)
        onScrollChangedCallback()
    }
}
