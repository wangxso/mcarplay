package com.mcarplay.app.ui.car

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.doOnAttach
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.i18n.AppLanguage
import com.mcarplay.app.media.MediaSessionsState
import com.mcarplay.app.settings.DashboardMaps
import com.mcarplay.app.util.Bg

/** Our own controls stay on the encoder display, including while a map occupies the app area. */
class CarDashboardActivity :
    Activity(),
    TextureView.SurfaceTextureListener {
    private lateinit var projection: DashboardProjection
    private lateinit var paneLayout: DashboardPaneLayout
    private var canChooseCardLayout = false
    private lateinit var glassBackdrop: DashboardGlassBackdrop
    private lateinit var appView: TextureView
    private lateinit var ucarAppView: TextureView
    private var foregroundAppView: TextureView? = null
    private var appLaunchInProgress = false
    private lateinit var homeView: View
    private lateinit var appDrawer: View
    private lateinit var dashboardContent: View
    private lateinit var mapButton: ImageButton
    private lateinit var playerButton: ImageButton
    private var dockPlayerIconPackage: String? = null
    private lateinit var backButton: ImageButton
    private lateinit var musicPlay: ImageButton
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var artwork: ImageView
    private lateinit var musicProgress: ProgressBar
    private lateinit var elapsedTime: TextView
    private lateinit var totalTime: TextView
    private lateinit var networkStatus: LinearLayout
    private lateinit var batteryIndicator: LinearLayout
    private lateinit var batteryStatusIcon: ImageView
    private lateinit var batteryStatus: TextView
    private var centerClock: DashboardClockView? = null
    private var centerWidget: DashboardCenterWidgetHost? = null
    private val sessionStartedAtMs = SystemClock.elapsedRealtime()
    private var lastPhoneStatus: DashboardStatus? = null
    private var simStatuses = emptyList<DashboardSimSignal>()
    private val simSignals by lazy {
        DashboardSimSignals(applicationContext) { statuses ->
            if (simStatuses != statuses) {
                simStatuses = statuses
                lastPhoneStatus?.let(::renderNetworkStatus)
            }
        }
    }
    private var palette = DashboardPalette.LIGHT
    private val themeUpdates = mutableListOf<() -> Unit>()

    @Volatile private var launchGeneration = 0
    private var pendingApp: ComponentName? = null
    private var foregroundApp: ComponentName? = null
    private lateinit var installedMaps: List<Pair<Int, ComponentName>>
    private var homeMap: ComponentName? = null
    private lateinit var panelHost: FrameLayout
    private lateinit var panelFocus: DashboardPanelFocus
    private var panelOverlay: View? = null
    private var dashboardStarted = false
    private val statusHandler = Handler(Looper.getMainLooper())
    private var compactMediaTarget: DashboardCompactMediaKeys.Target? = null
    private val playerResume by lazy {
        DashboardPlayerResume(
            tryPlay = { playerPackage, isActive, result ->
                val dashboardDisplayId = display?.displayId ?: -1
                Bg.run("dashboard-resume-playback") {
                    val status =
                        MediaSessionsState.tryResumePlayer(applicationContext, playerPackage) {
                            isActive() && SessionController.dashboardFor(dashboardDisplayId) === projection
                        }
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing && !finishIfStale()) result(status)
                    }
                }
            },
            launch = ::openPreferredPlayer,
            schedule = { delay, task -> statusHandler.postDelayed({ task() }, delay) },
            onFinished = { result ->
                when (result) {
                    DashboardPlayerResume.Result.PLAY_SENT -> MediaSessionsState.requestResync()
                    DashboardPlayerResume.Result.LAUNCH_FAILED -> notice(R.string.car_app_start_failed)
                    DashboardPlayerResume.Result.TIMED_OUT -> notice(R.string.car_player_resume_timeout)
                    DashboardPlayerResume.Result.NO_ACCESS -> notice(R.string.car_player_resume_no_access)
                }
            },
        )
    }
    private val refreshStatus =
        object : Runnable {
            override fun run() {
                val state = DashboardStatus.read(applicationContext)
                if (state != lastPhoneStatus) {
                    lastPhoneStatus = state
                    renderStatus(state)
                }
                statusHandler.postDelayed(this, 5_000L)
            }
        }
    private val refreshProgress =
        object : Runnable {
            override fun run() {
                renderProgress()
                statusHandler.postDelayed(this, 1_000L)
            }
        }
    private val refreshMedia: () -> Unit = { runOnUiThread { if (!isDestroyed) renderMedia() } }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(if (Build.VERSION.SDK_INT >= 33) newBase else AppLanguage.localized(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val source = SessionController.dashboardFor(display?.displayId ?: -1)
        if (source == null || !source.acceptsLaunchToken(intent.getStringExtra(DashboardActivityLaunch.EXTRA_SESSION))) {
            SessionController.appendLog("DASHBOARD: 忽略过期仪表盘启动 display=${display?.displayId ?: -1}")
            finish()
            return
        }
        projection = source
        SessionController.appendLog("DASHBOARD: 仪表盘绑定当前会话 display=${display?.displayId ?: -1}")
        palette = paletteFor(resources.configuration)
        glassBackdrop = DashboardGlassBackdrop(this)
        installedMaps =
            DashboardMaps.apps.mapNotNull { (name, packages) ->
                packages.firstNotNullOfOrNull(::launcher)?.let { name to it }
            }
        val savedPackage = getPreferences(MODE_PRIVATE).getString("home_map", null)
        homeMap =
            installedMaps.firstOrNull { it.second.packageName == savedPackage }?.second
                ?: installedMaps.firstOrNull { it.first == R.string.car_amap }?.second
                ?: installedMaps.firstOrNull()?.second
        val root =
            LinearLayout(this)
                .apply {
                    orientation = LinearLayout.HORIZONTAL
                }
        val wallpaper = createDashboardWallpaper(this).themed { updateDashboardWallpaper(palette === DashboardPalette.DARK) }
        val gap = dp(DashboardPaneLayout.PANE_GAP_DP)
        val dockWidth = dp(DashboardPaneLayout.DOCK_WIDTH_DP)
        val dockStartMargin = dp(DashboardPaneLayout.DOCK_START_MARGIN_DP)
        val dockInset = dockWidth + dockStartMargin
        val automaticLayout =
            DashboardPaneLayout.select(
                projection.width,
                projection.height,
                resources.configuration.screenWidthDp,
                dockInset,
                gap,
            )
        canChooseCardLayout = automaticLayout == DashboardPaneLayout.THREE_PANES
        paneLayout = projection.cardLayout.resolve(automaticLayout)
        val threePaneMapSize = DashboardPaneLayout.threePaneMapSize(projection.width, projection.height, dockInset, gap)
        SessionController.appendLog(
            "DASHBOARD: 布局=${paneLayout.name} stream=${projection.width}x${projection.height} " +
                "screenWidthDp=${resources.configuration.screenWidthDp} threePaneMap=${threePaneMapSize.widthPx}x${threePaneMapSize.heightPx}",
        )
        val area =
            FrameLayout(this)
                .apply {
                    clipToOutline = true
                    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        updateAppInputBounds()
                        if (::dashboardContent.isInitialized) invalidateGlassSubtree(dashboardContent)
                    }
                }.themed {
                    background = glassDrawable(this, LiquidGlassVariant.CARD, 20)
                }
        appView = createAppView()
        ucarAppView = createAppView()
        area.addView(appView, FrameLayout.LayoutParams(-1, -1))
        area.addView(ucarAppView, FrameLayout.LayoutParams(-1, -1))
        homeView = createHome()
        area.addView(homeView, FrameLayout.LayoutParams(-1, -1))
        val dashboard: View =
            if (paneLayout == DashboardPaneLayout.THREE_PANES) {
                DashboardThreePaneRow(
                    context = this,
                    mapPane = area,
                    clockPane = createCenterPlaceholder(),
                    musicPane = createMusic(),
                    gapPx = gap,
                    initialOrder = projection.cardLayout.threePaneOrder,
                ).also {
                    dashboardContent = it
                }
            } else {
                LinearLayout(this).also { row ->
                    dashboardContent = row
                    paneLayout.arrange(row, area, gap, ::createCenterPlaceholder, ::createMusic)
                }
            }
        appDrawer =
            FrameLayout(this).apply {
                visibility = View.GONE
                isClickable = true
                addView(createAppDrawer(), FrameLayout.LayoutParams(-1, -1).apply { setMargins(gap, gap, gap, gap) })
            }
        val content =
            FrameLayout(this).apply {
                addView(dashboard, FrameLayout.LayoutParams(-1, -1))
                addView(appDrawer, FrameLayout.LayoutParams(-1, -1))
            }
        root.addView(createDock(), LinearLayout.LayoutParams(dockWidth, -1).apply { setMargins(dockStartMargin, gap, 0, gap) })
        root.addView(content, LinearLayout.LayoutParams(0, -1, 1f))
        root.doOnAttach { view ->
            view.windowInsetsController?.let {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsets.Type.systemBars())
            }
        }
        panelHost = FrameLayout(this).apply { visibility = View.GONE }
        panelFocus = DashboardPanelFocus(root)
        val screen =
            FrameLayout(this)
                .apply {
                    addView(wallpaper, FrameLayout.LayoutParams(-1, -1))
                    addView(root, FrameLayout.LayoutParams(-1, -1))
                    addView(panelHost, FrameLayout.LayoutParams(-1, -1))
                }.themed {
                    background = GradientDrawable(GradientDrawable.Orientation.TL_BR, palette.backdrop)
                }
        glassBackdrop.attach(screen)
        screen.addOnLayoutChangeListener { view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                invalidateGlassSubtree(view)
            }
        }
        setContentView(screen)
        MediaSessionsState.addListener(refreshMedia)
        renderMedia()
        homeMap?.let(::selectApp)
    }

    private fun createCenterPlaceholder(): View {
        val prefs = getPreferences(MODE_PRIVATE)
        val savedMode =
            prefs.getString(CENTER_CLOCK_MODE, null)?.let { name ->
                runCatching { DashboardClockMode.valueOf(name) }.getOrNull()
            } ?: DashboardClockMode.HYBRID
        val clock =
            DashboardClockView(this)
                .apply {
                    mode = savedMode
                    setPadding(dp(14), dp(14), dp(14), dp(4))
                    onModeChanged = { nextMode ->
                        prefs.edit().putString(CENTER_CLOCK_MODE, nextMode.name).apply()
                    }
                }.themed {
                    updateTheme(palette, palette === DashboardPalette.DARK)
                }
        val savedWidget = DashboardCenterWidget.fromId(prefs.getString(CENTER_WIDGET, null))
        val widgetHost =
            DashboardCenterWidgetHost(this, sessionStartedAtMs)
                .apply {
                    onWidgetChanged = { nextWidget ->
                        prefs.edit().putString(CENTER_WIDGET, nextWidget.id).apply()
                        Toast
                            .makeText(
                                this@CarDashboardActivity,
                                getString(R.string.car_widget_switched, getString(nextWidget.labelRes)),
                                Toast.LENGTH_SHORT,
                            ).show()
                    }
                    selectWidget(savedWidget)
                }.themed {
                    updateTheme(palette, palette === DashboardPalette.DARK)
                }
        val divider =
            View(this).themed {
                setBackgroundColor(if (palette === DashboardPalette.DARK) 0x20ffffff else 0x18162c45)
            }
        centerClock = clock
        centerWidget = widgetHost
        return LinearLayout(this)
            .apply {
                orientation = LinearLayout.VERTICAL
                clipToOutline = true
                addView(clock, LinearLayout.LayoutParams(-1, 0, 0.50f))
                addView(
                    divider,
                    LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply {
                        setMargins(dp(18), 0, dp(18), 0)
                    },
                )
                addView(widgetHost, LinearLayout.LayoutParams(-1, 0, 0.50f))
            }.themed {
                background = glassDrawable(this, LiquidGlassVariant.SUBTLE_CARD, 22)
            }
    }

    override fun onResume() {
        super.onResume()
        if (finishIfStale()) return
        centerClock?.refreshNow()
    }

    private fun finishIfStale(): Boolean {
        if (::projection.isInitialized && SessionController.dashboardFor(display?.displayId ?: -1) === projection) return false
        if (!isFinishing) finish()
        return true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (finishIfStale()) return
        val next = paletteFor(newConfig)
        if (palette === next) return
        palette = next
        glassBackdrop.onThemeChanged(palette === DashboardPalette.DARK)
        themeUpdates.forEach { it() }
        dismissPanel()
        lastPhoneStatus?.let(::renderStatus)
        if (::artwork.isInitialized) renderMedia()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_BACK || !::projection.isInitialized) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
            if (panelOverlay != null) {
                dismissPanel()
            } else {
                returnFromApp()
            }
        }
        return true
    }

    private fun createHome(): View {
        val content =
            LinearLayout(this)
                .apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(20), dp(16), dp(20), dp(16))
                }
        if (installedMaps.isEmpty()) {
            content.addView(label(getString(R.string.car_no_maps), 20, bold = true))
        } else {
            content.addView(button(getString(R.string.car_choose_map), ::chooseMap))
        }
        return ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
    }

    private fun createMusic(): View {
        val panel = glassColumn(LiquidGlassVariant.CARD)
        artwork =
            ImageView(this)
                .apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    clipToOutline = true
                }.themed {
                    background = rounded(palette.control, 12)
                }
        val metadata = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        title = label("", 19, bold = true)
        artist = label("", 14, muted = true).apply { maxLines = 1 }
        metadata.addView(title)
        metadata.addView(artist)
        // The footer is measured first, so extra metadata lines reduce the cover area.
        val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val coverArea = FrameLayout(this)
        coverArea.addView(artwork, FrameLayout.LayoutParams(dp(104), dp(104), Gravity.CENTER))
        coverArea.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            val size = minOf(view.width, view.height)
            val params = artwork.layoutParams
            if (params.width != size) {
                params.width = size
                params.height = size
                artwork.layoutParams = params
            }
        }
        details.addView(coverArea, LinearLayout.LayoutParams(-1, 0, 1f))
        details.addView(metadata, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        panel.addView(details, LinearLayout.LayoutParams(-1, 0, 1f))
        musicProgress =
            ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
                .apply {
                    max = 1_000
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }.themed {
                    progressTintList = ColorStateList.valueOf(palette.accent)
                    progressBackgroundTintList = ColorStateList.valueOf(palette.track)
                }
        panel.addView(musicProgress, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(12) })
        elapsedTime = label("", 12, muted = true)
        totalTime = label("", 12, muted = true).apply { gravity = Gravity.END }
        val times = LinearLayout(this)
        times.addView(elapsedTime, LinearLayout.LayoutParams(0, -2, 1f))
        times.addView(totalTime, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(times, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        val actions = LinearLayout(this)
        musicPlay = iconButton(R.string.car_play, R.drawable.ic_play, prominent = true, pressed = ::togglePlayback)
        listOf(
            iconButton(R.string.car_previous, R.drawable.ic_dashboard_previous, liquidGlass = true) {
                mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            },
            musicPlay,
            iconButton(R.string.car_next, R.drawable.ic_dashboard_next, liquidGlass = true) {
                mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            },
        ).forEach { icon ->
            actions.addView(icon, LinearLayout.LayoutParams(0, dp(52), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
        }
        panel.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })
        return panel
    }

    private fun createDock(): View =
        LinearLayout(this)
            .apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(7), 0, dp(7), 0)
                addView(
                    TextClock(context)
                        .apply {
                            format12Hour = "h:mm"
                            format24Hour = "HH:mm"
                            textSize = 22f
                            gravity = Gravity.CENTER
                        }.themed {
                            setTextColor(palette.text)
                            addWallpaperTextShadow(this)
                        },
                    LinearLayout.LayoutParams(-1, -2),
                )
                networkStatus = LinearLayout(context).apply { gravity = Gravity.CENTER }
                addView(networkStatus, LinearLayout.LayoutParams(-1, dp(30)))
                batteryIndicator =
                    LinearLayout(context).apply {
                        gravity = Gravity.CENTER
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    }
                batteryStatusIcon = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                batteryStatus =
                    label("", 12)
                        .apply {
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }.themed {
                            addWallpaperTextShadow(this)
                        }
                batteryIndicator.addView(batteryStatusIcon, LinearLayout.LayoutParams(dp(26), dp(24)))
                batteryIndicator.addView(batteryStatus, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
                addView(batteryIndicator, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
                backButton = dockButton(R.string.car_back, R.drawable.ic_chev_left, withPlate = true, pressed = ::returnFromApp)
                backButton.isEnabled = false
                mapButton =
                    dockButton(R.string.car_navigation, R.drawable.ic_dashboard_map, pressed = ::openNavigation)
                        .themed { renderMapButton(this) }
                playerButton =
                    dockButton(R.string.car_open_player, R.drawable.ic_music, pressed = ::openDockPlayer)
                        .themed { renderPlayerButton(this) }
                val apps = dockButton(R.string.car_apps, R.drawable.ic_menu_grid, withPlate = true, pressed = ::showAppDrawer)
                val settings =
                    dockButton(R.string.car_dashboard_settings, R.drawable.ic_tab_settings, pressed = ::showSettings)
                        .themed { renderSettingsButton(this) }
                listOf(mapButton, playerButton, settings, backButton, apps).forEach {
                    addView(
                        it,
                        LinearLayout.LayoutParams(dp(DOCK_TOUCH_WIDTH_DP), dp(DOCK_TOUCH_HEIGHT_DP)).apply {
                            setMargins(0, dp(3), 0, dp(3))
                        },
                    )
                }
            }

    private fun createAppDrawer(): View {
        val gridPadding = dp(DashboardAppGridLayout.GRID_PADDING_DP)
        val apps =
            DashboardAppGridLayout(
                context = this,
                cellWidthPx = dp(DashboardAppGridLayout.CELL_WIDTH_DP),
                minCellHeightPx = dp(DashboardAppGridLayout.MIN_CELL_HEIGHT_DP),
                horizontalGapPx = dp(DashboardAppGridLayout.HORIZONTAL_GAP_DP),
                verticalGapPx = dp(DashboardAppGridLayout.VERTICAL_GAP_DP),
            ).apply {
                setPadding(gridPadding, gridPadding, gridPadding, gridPadding)
            }
        val returnToCar =
            appDrawerItem(R.string.car_return_to_car, R.drawable.ic_car) {
                if (!SessionController.returnDashboardToCar(projection)) notice(R.string.car_return_to_car_unavailable)
            }
        val mapButtons =
            installedMaps.map { (name, component) ->
                val appIcon = runCatching { packageManager.getActivityIcon(component) }.getOrNull()
                appDrawerItem(name, R.drawable.ic_dashboard_map, appIcon) {
                    selectMap(component)
                }
            }
        orderAppDrawerItems(returnToCar, mapButtons, emptyList()).forEach(apps::addView)
        return ScrollView(this).apply {
            isFillViewport = true
            addView(apps, FrameLayout.LayoutParams(-1, -2))
            setOnScrollChangeListener { _, _, _, _, _ -> invalidateGlassSubtree(apps) }
        }
    }

    private fun appDrawerItem(
        name: Int,
        fallbackIcon: Int,
        appIcon: Drawable? = null,
        pressed: () -> Unit,
    ): View =
        LinearLayout(this)
            .apply {
                val caption = getString(name)
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
                setPadding(dp(4), dp(8), dp(4), dp(8))
                contentDescription = caption
                isFocusable = true
                setOnClickListener { pressed() }
                val icon =
                    ImageView(context)
                        .apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            clipToOutline = true
                            elevation = dp(4).toFloat()
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            if (appIcon != null) {
                                setImageDrawable(appIcon)
                            } else {
                                setImageResource(fallbackIcon)
                                setPadding(dp(10), dp(10), dp(10), dp(10))
                            }
                        }.themed {
                            if (appIcon == null) {
                                background = glassDrawable(this, LiquidGlassVariant.ICON_TILE, 13)
                                foreground = null
                                imageTintList = ColorStateList.valueOf(palette.text)
                            } else {
                                background = rounded(Color.TRANSPARENT, 13)
                                foreground =
                                    GlassIconRimDrawable(
                                        cornerRadiusPx = dp(13).toFloat(),
                                        borderWidthPx = dp(1).toFloat(),
                                        isDark = { palette === DashboardPalette.DARK },
                                    )
                            }
                        }
                addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)))
                val nameLabel =
                    label(caption, 15, bold = true)
                        .apply {
                            gravity = Gravity.CENTER
                            setPadding(dp(2), 0, dp(2), 0)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }.themed {
                            val style = appDrawerLabelStyle(palette === DashboardPalette.DARK)
                            val density = resources.displayMetrics.density
                            setTextColor(style.textColor)
                            setShadowLayer(style.shadowRadiusDp * density, 0f, style.shadowDyDp * density, style.shadowColor)
                        }
                addView(nameLabel, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
            }.themed {
                background = actionBackground(Color.TRANSPARENT)
            }

    private fun dockButton(
        description: Int,
        icon: Int,
        withPlate: Boolean = false,
        pressed: () -> Unit,
    ): ImageButton =
        iconButton(description, icon, surfaceAlpha = 0, pressed = pressed)
            .themed { styleDockButton(this, withPlate) }

    private fun styleDockButton(
        view: ImageButton,
        withPlate: Boolean,
    ) = view.applyDashboardDockTile(withPlate, ::dp) {
        if (withPlate) glassRipple(view, LiquidGlassVariant.ICON_TILE, DOCK_TILE_CORNER_DP) else actionBackground(Color.TRANSPARENT)
    }

    private fun addWallpaperTextShadow(text: TextView) {
        val shadow = if (palette === DashboardPalette.DARK) 0xcc000000.toInt() else 0xd9ffffff.toInt()
        text.setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), shadow)
    }

    private fun showAppDrawer() {
        dismissPanel(restoreInput = false)
        playerResume.cancel()
        projection.setAppInputBounds(null)
        setAppDrawerVisible(true)
    }

    private fun setAppDrawerVisible(visible: Boolean) {
        appDrawer.visibility = if (visible) View.VISIBLE else View.GONE
        updateCenterWidgetActivity()
        // Hide the map below the selector without detaching its live TextureView.
        dashboardContent.alpha = if (visible) 0f else 1f
        dashboardContent.importantForAccessibility =
            if (visible) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    private fun openNavigation() {
        dismissPanel(restoreInput = false)
        playerResume.cancel()
        setAppDrawerVisible(false)
        val map = homeMap ?: return showHome()
        if (pendingApp != map) {
            pendingApp = map
            launchPendingApp(reuseVisibleApp = map == foregroundApp)
        }
        updateAppInputBounds()
    }

    override fun onStart() {
        super.onStart()
        dashboardStarted = true
        if (::networkStatus.isInitialized) {
            simSignals.start()
            statusHandler.post(refreshStatus)
            if (::musicProgress.isInitialized) statusHandler.post(refreshProgress)
        }
        if (::paneLayout.isInitialized && paneLayout == DashboardPaneLayout.COMPACT) {
            val target =
                DashboardCompactMediaKeys.Target(
                    selectedPlayer = ::preferredPlayerPackage,
                    post = { task -> statusHandler.post { task() } },
                    play = { if (!finishIfStale()) playerResume.play(it) },
                    cancel = { playerResume.cancel() },
                )
            compactMediaTarget = target
            projection.compactMediaKeys.attach(target)
        }
        centerClock?.startUpdates()
        updateCenterWidgetActivity()
    }

    override fun onStop() {
        dashboardStarted = false
        compactMediaTarget?.let { projection.compactMediaKeys.detach(it) }
        compactMediaTarget = null
        playerResume.cancel()
        statusHandler.removeCallbacks(refreshStatus)
        statusHandler.removeCallbacks(refreshProgress)
        centerClock?.stopUpdates()
        updateCenterWidgetActivity()
        if (::networkStatus.isInitialized) simSignals.stop()
        super.onStop()
    }

    private fun updateCenterWidgetActivity() {
        centerWidget?.setActive(dashboardStarted && ::appDrawer.isInitialized && appDrawer.visibility != View.VISIBLE)
    }

    private fun renderStatus(state: DashboardStatus) {
        renderNetworkStatus(state)
        batteryStatusIcon.setImageDrawable(
            batteryIcon(state, if (state.charging) palette.charging else palette.accent, palette.text, palette.dock),
        )
        batteryStatus.text = state.battery?.let { getString(R.string.car_battery_percent, it) }.orEmpty()
        batteryIndicator.contentDescription =
            when {
                state.battery == null -> getString(R.string.car_battery_unknown)
                state.charging -> getString(R.string.car_battery_charging, state.battery)
                else -> getString(R.string.car_battery, state.battery)
            }
    }

    private fun renderNetworkStatus(state: DashboardStatus) {
        networkStatus.removeAllViews()
        if (simStatuses.isEmpty()) {
            val network = getString(state.network.label)
            val statusIcon =
                ImageView(this).apply {
                    setImageDrawable(networkIcon(state.network, state.signal, palette.text, palette.track))
                    contentDescription = state.signal?.let { getString(R.string.car_network_with_signal, network, it) } ?: network
                }
            networkStatus.addView(statusIcon, LinearLayout.LayoutParams(dp(26), dp(24)))
            return
        }
        simStatuses.forEachIndexed { index, sim ->
            val generation = sim.generation
            val badge =
                TextView(this).apply {
                    text = generation ?: getString(R.string.car_status_unknown)
                    textSize = 9f
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    typeface = Typeface.DEFAULT_BOLD
                    val color = if (index == 0) palette.accent else palette.charging
                    setTextColor(if (generation == null) palette.muted else palette.dock)
                    background = rounded(if (generation == null) palette.control else color, 4)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            val signal =
                ImageView(this).apply {
                    setImageDrawable(networkIcon(DashboardStatus.Network.CELLULAR, sim.level, palette.text, palette.track))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            val column =
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    val label = getString(R.string.car_sim_network, sim.slot + 1, generation ?: getString(R.string.car_network_cell))
                    contentDescription = sim.level?.let { getString(R.string.car_network_with_signal, label, it) } ?: label
                    addView(badge, LinearLayout.LayoutParams(dp(23), dp(13)))
                    addView(signal, LinearLayout.LayoutParams(dp(22), dp(15)))
                }
            networkStatus.addView(column, LinearLayout.LayoutParams(dp(31), -2))
        }
    }

    private fun chooseMap() {
        if (installedMaps.isEmpty()) {
            notice(R.string.car_no_maps)
            return
        }
        showPanel(R.string.car_choose_map, mapOptions())
    }

    private fun mapOptions(): List<DashboardPanelOption> =
        installedMaps.map { (name, component) ->
            DashboardPanelOption(
                label = getString(name),
                selected = component == homeMap,
            ) { selectMap(component) }
        }

    private fun selectMap(component: ComponentName) {
        homeMap = component
        renderMapButton(mapButton)
        getPreferences(MODE_PRIVATE).edit().putString("home_map", component.packageName).apply()
        selectApp(component)
    }

    private fun showSettings() {
        val items =
            mutableListOf(
                DashboardPanelOption(label = getString(R.string.car_choose_map), hasChevron = true, onSelect = ::chooseMap),
                DashboardPanelOption(label = getString(R.string.car_choose_player), hasChevron = true, onSelect = ::choosePlayer),
            )
        if (centerWidget != null) {
            items +=
                DashboardPanelOption(
                    label = getString(R.string.car_choose_center_widget),
                    hasChevron = true,
                    onSelect = ::chooseCenterWidget,
                )
        }
        if (canChooseCardLayout) {
            items +=
                DashboardPanelOption(
                    label = getString(R.string.car_choose_card_layout),
                    hasChevron = true,
                    onSelect = ::chooseCardLayout,
                )
        }
        showPanel(R.string.car_dashboard_settings, items)
    }

    private fun chooseCardLayout() {
        val saved = DashboardCardLayoutPrefs.read(this)

        fun save(order: DashboardThreePaneOrder?) {
            DashboardCardLayoutPrefs.save(this, saved.choosing(order))
            notice(R.string.car_card_layout_next_connection)
        }
        val twoPanes =
            DashboardPanelOption(
                label = getString(R.string.car_pane_map_music_dual),
                selected = saved.twoPanes,
            ) { save(null) }
        showPanel(
            R.string.car_choose_card_layout,
            listOf(twoPanes) +
                DashboardThreePaneOrder.entries.map { order ->
                    DashboardPanelOption(
                        label = order.slots.joinToString("  ·  ") { slot -> getString(slot.labelRes) },
                        selected = !saved.twoPanes && order == saved.threePaneOrder,
                    ) { save(order) }
                },
        )
    }

    private fun chooseCenterWidget() {
        val current = centerWidget?.currentWidget() ?: DashboardCenterWidget.WEATHER
        showPanel(
            R.string.car_choose_center_widget,
            DashboardCenterWidget.entries.map { widget ->
                DashboardPanelOption(
                    label = getString(widget.labelRes),
                    selected = widget == current,
                ) {
                    getPreferences(MODE_PRIVATE).edit().putString(CENTER_WIDGET, widget.id).apply()
                    centerWidget?.selectWidget(widget)
                }
            },
        )
    }

    private fun showPanel(
        heading: Int,
        options: List<DashboardPanelOption>,
    ) {
        dismissPanel(restoreInput = false)
        val containerWidth = panelHost.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val containerHeight = panelHost.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        var initialFocus: View? = null
        val overlay =
            createDashboardGlassPanel(
                context = this,
                heading = getString(heading),
                closeDescription = getString(R.string.action_close),
                options = options,
                palette = palette,
                dark = palette === DashboardPalette.DARK,
                backdrop = glassBackdrop,
                containerWidthPx = containerWidth,
                containerHeightPx = containerHeight,
                onDismiss = ::dismissPanel,
                onOptionClick = { option ->
                    dismissPanel(restoreInput = false)
                    option.onSelect()
                    if (panelOverlay == null) updateAppInputBounds()
                },
                onInvalidateSubtree = ::invalidateGlassSubtree,
                onInitialFocus = { initialFocus = it },
            )
        panelHost.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        panelHost.visibility = View.VISIBLE
        panelOverlay = overlay
        projection.setAppInputBounds(null)
        initialFocus?.let(panelFocus::enter)
    }

    private fun dismissPanel(restoreInput: Boolean = true) {
        if (panelOverlay == null) return
        panelHost.removeAllViews()
        panelHost.visibility = View.GONE
        panelOverlay = null
        panelFocus.exit()
        if (restoreInput) updateAppInputBounds()
    }

    private fun showHome() {
        ++launchGeneration
        appLaunchInProgress = false
        pendingApp = null
        foregroundApp = null
        foregroundAppView = null
        projection.setAppInputBounds(null)
        homeView.visibility = View.VISIBLE
        backButton.isEnabled = false
    }

    private fun returnFromApp() {
        playerResume.cancel()
        if (foregroundApp == null) {
            showHome()
            return
        }
        val generation = launchGeneration
        projection.appBack {
            runOnUiThread {
                if (!isDestroyed && !isFinishing && generation == launchGeneration) showHome()
            }
        }
    }

    private fun selectApp(component: ComponentName) {
        playerResume.cancel()
        pendingApp = component
        launchPendingApp()
    }

    private fun launchPendingApp(reuseVisibleApp: Boolean = false) {
        if (finishIfStale()) return
        val component = pendingApp ?: return
        launchInAppArea(component, reuseVisibleApp, installedMaps.any { (_, map) -> map == component })
    }

    private fun launchInAppArea(
        component: ComponentName,
        reuseVisibleApp: Boolean = false,
        isMap: Boolean = false,
        canLaunch: () -> Boolean = { true },
        onLaunched: ((Boolean) -> Unit)? = null,
    ): Boolean {
        val standardTexture = appView.surfaceTexture ?: return false
        val ucarTexture = ucarAppView.surfaceTexture ?: return false
        if (appView.width <= 0 || appView.height <= 0) return false
        val generation = ++launchGeneration
        appLaunchInProgress = true
        projection.setAppInputBounds(null)
        projection.openApp(
            component,
            DashboardAppTextures(standardTexture, ucarTexture),
            appView.width,
            appView.height,
            reuseVisibleApp,
            isMap,
            canLaunch = { generation == launchGeneration && canLaunch() },
            preferPortraitMapEntry = isMap && paneLayout.preferPortraitMapEntry,
        ) { texture ->
            runOnUiThread {
                if (isDestroyed || isFinishing || generation != launchGeneration || finishIfStale()) {
                    onLaunched?.invoke(false)
                    return@runOnUiThread
                }
                appLaunchInProgress = false
                if (!canLaunch()) {
                    updateAppInputBounds()
                    onLaunched?.invoke(false)
                    return@runOnUiThread
                }
                val visibleView =
                    when {
                        texture == null -> null
                        texture === appView.surfaceTexture -> appView
                        texture === ucarAppView.surfaceTexture -> ucarAppView
                        else -> null
                    }
                if (visibleView != null) {
                    pendingApp = null
                    foregroundApp = component
                    foregroundAppView = visibleView
                    appView.alpha = if (visibleView === appView) 1f else 0f
                    ucarAppView.alpha = if (visibleView === ucarAppView) 1f else 0f
                    setAppDrawerVisible(false)
                    homeView.visibility = View.GONE
                    backButton.isEnabled = true
                    updateAppInputBounds()
                } else if (onLaunched == null) {
                    showHome()
                    notice(if (isMap) R.string.car_map_start_failed_retry else R.string.car_app_start_failed)
                } else {
                    updateAppInputBounds()
                }
                onLaunched?.invoke(visibleView != null)
            }
        }
        return true
    }

    private fun openPreferredPlayer(
        playerPackage: String,
        canLaunch: () -> Boolean,
        onLaunched: (Boolean) -> Unit,
    ) {
        if (finishIfStale()) {
            onLaunched(false)
            return
        }
        val component = launcher(playerPackage)
        if (component == null || !launchInAppArea(component, canLaunch = canLaunch, onLaunched = onLaunched)) onLaunched(false)
    }

    private fun updateAppInputBounds() {
        val view = foregroundAppView ?: return
        val texture = view.surfaceTexture ?: return
        if (appLaunchInProgress || view.width == 0 || view.height == 0) return
        if (panelOverlay != null || appDrawer.visibility == View.VISIBLE) return
        val origin = IntArray(2)
        view.getLocationOnScreen(origin)
        projection.setAppInputBounds(Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height), texture)
    }

    private fun createAppView(): TextureView =
        TextureView(this).apply {
            surfaceTextureListener = this@CarDashboardActivity
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateAppInputBounds() }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    override fun onSurfaceTextureAvailable(
        texture: SurfaceTexture,
        width: Int,
        height: Int,
    ) {
        if (!appLaunchInProgress) launchPendingApp()
    }

    override fun onSurfaceTextureSizeChanged(
        texture: SurfaceTexture,
        width: Int,
        height: Int,
    ) = Unit

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        if (foregroundAppView?.surfaceTexture === texture || appLaunchInProgress) {
            val resumeApp = pendingApp ?: foregroundApp
            showHome()
            pendingApp = resumeApp
        }
        // Let a hidden view draw to recreate its texture if Android reattaches it.
        if (appView.surfaceTexture === texture) appView.alpha = 1f
        if (ucarAppView.surfaceTexture === texture) ucarAppView.alpha = 1f
        projection.releaseTexture(texture)
        return false
    }

    private fun launcher(packageName: String): ComponentName? =
        runCatching { packageManager.getLaunchIntentForPackage(packageName)?.component }.getOrNull()

    private fun preferredPlayerPackage(): String? = getPreferences(MODE_PRIVATE).getString(PREFERRED_PLAYER, null)

    private fun dockPlayerPackage(): String? = MediaSessionsState.nowPlaying?.pkg ?: preferredPlayerPackage()

    private fun openDockPlayer() {
        val component = dockPlayerPackage()?.let(::launcher) ?: preferredPlayerPackage()?.let(::launcher)
        if (component == null) {
            choosePlayer()
        } else {
            selectApp(component)
        }
    }

    private fun choosePlayer() {
        val manager = packageManager
        val mediaIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)
        val browsers = Intent("android.media.browse.MediaBrowserService")
        Bg.run("dashboard-players") {
            val packages =
                MEDIA_PACKAGES + manager.queryIntentActivities(mediaIntent, 0).map { it.activityInfo.packageName } +
                    manager.queryIntentServices(browsers, 0).map { it.serviceInfo.packageName } +
                    listOfNotNull(MediaSessionsState.nowPlaying?.pkg)
            val players =
                packages
                    .distinct()
                    .mapNotNull { pkg ->
                        val component = launcher(pkg) ?: return@mapNotNull null
                        val name =
                            runCatching {
                                manager.getApplicationLabel(manager.getApplicationInfo(pkg, 0)).toString()
                            }.getOrDefault(pkg)
                        name to component
                    }.sortedBy { it.first }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (players.isEmpty()) {
                    notice(R.string.car_no_players)
                    return@runOnUiThread
                }
                val preferred = preferredPlayerPackage()
                showPanel(
                    R.string.car_choose_player,
                    players.map { (name, component) ->
                        DashboardPanelOption(
                            label = name,
                            selected = component.packageName == preferred,
                        ) {
                            getPreferences(MODE_PRIVATE).edit().putString(PREFERRED_PLAYER, component.packageName).apply()
                            renderPlayerButton(playerButton)
                            selectApp(component)
                        }
                    },
                )
            }
        }
    }

    private fun renderMedia() {
        val state = MediaSessionsState.nowPlaying
        if (dockPlayerIconPackage != (state?.pkg ?: preferredPlayerPackage())) renderPlayerButton(playerButton)
        val playing = state?.playing == true
        centerWidget?.setMediaState(playing)
        if (!::musicPlay.isInitialized) return
        val action = getString(if (playing) R.string.car_pause else R.string.car_play)
        val icon = if (playing) R.drawable.ic_dashboard_pause else R.drawable.ic_play
        musicPlay.setImageResource(icon)
        musicPlay.contentDescription = action
        musicPlay.tooltipText = action
        title.text = state?.title ?: getString(R.string.car_music_idle)
        artist.text =
            state?.artist ?: if (MediaSessionsState.accessGranted) "" else getString(R.string.car_media_access)
        val cover = state?.art
        if (cover != null) {
            artwork.scaleType = ImageView.ScaleType.CENTER_CROP
            artwork.imageTintList = null
            artwork.setImageBitmap(cover)
        } else {
            artwork.scaleType = ImageView.ScaleType.CENTER
            artwork.imageTintList = ColorStateList.valueOf(palette.muted)
            artwork.setImageResource(R.drawable.ic_music)
        }
        renderProgress()
    }

    private fun renderProgress() {
        val state = MediaSessionsState.nowPlaying
        val duration = state?.durationMs?.takeIf { it > 0 }
        val position = state?.takeIf { it.positionMs >= 0 && duration != null }?.displayPositionAt(SystemClock.elapsedRealtime())
        musicProgress.progress =
            if (duration != null && position != null) (position.toDouble() * musicProgress.max / duration).toInt() else 0
        val unavailable = getString(R.string.car_status_unknown)
        elapsedTime.text = position?.let { DateUtils.formatElapsedTime(it / 1_000L) } ?: unavailable
        totalTime.text = duration?.let { DateUtils.formatElapsedTime(it / 1_000L) } ?: unavailable
    }

    private fun togglePlayback() {
        if (finishIfStale()) return
        if (MediaSessionsState.nowPlaying?.playing == true) {
            playerResume.cancel()
            mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        } else {
            val player = getPreferences(MODE_PRIVATE).getString(PREFERRED_PLAYER, null)
            if (player != null) playerResume.play(player) else mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        }
    }

    private fun mediaKey(keyCode: Int) {
        Bg.run("dashboard-media") {
            if (!MediaSessionsState.controlCurrentPlayer(applicationContext, keyCode)) {
                SessionController.dispatchMediaKey(keyCode)
            }
            MediaSessionsState.requestResync()
        }
    }

    private fun notice(message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun renderMapButton(view: ImageButton) {
        val icon = homeMap?.let { runCatching { packageManager.getActivityIcon(it) }.getOrNull() }
        renderDockIcon(view, icon, R.drawable.ic_dashboard_map, plateOnFallback = true)
    }

    private fun renderSettingsButton(view: ImageButton) {
        val icon =
            runCatching { packageManager.getApplicationIcon("com.android.settings") }.getOrNull()
                ?: getDrawable(R.drawable.ic_dashboard_settings_badge)
        renderDockIcon(view, icon, R.drawable.ic_tab_settings)
    }

    private fun renderPlayerButton(view: ImageButton) {
        val pkg = dockPlayerPackage()
        dockPlayerIconPackage = pkg
        val icon = pkg?.let { runCatching { packageManager.getApplicationIcon(it) }.getOrNull() }
        renderDockIcon(view, icon, R.drawable.ic_music, plateOnFallback = true)
    }

    private fun renderDockIcon(
        view: ImageButton,
        icon: Drawable?,
        fallbackIcon: Int,
        plateOnFallback: Boolean = false,
    ) {
        view.renderDashboardDockIcon(icon, fallbackIcon, palette.text, plateOnFallback) { withPlate ->
            styleDockButton(view, withPlate)
        }
    }

    private fun glassColumn(variant: LiquidGlassVariant) =
        LinearLayout(this)
            .apply {
                orientation = LinearLayout.VERTICAL
                clipToOutline = true
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }.themed {
                background = glassDrawable(this, variant, 22)
            }

    private fun glassDrawable(
        host: View,
        variant: LiquidGlassVariant,
        radiusDp: Int,
    ): Drawable =
        LiquidGlassDrawable(
            hostView = host,
            backdrop = glassBackdrop,
            variant = variant,
            cornerRadiusPx = dp(radiusDp).toFloat(),
            borderWidthPx = dp(1).toFloat(),
            isDark = { palette === DashboardPalette.DARK },
        )

    private fun glassRipple(
        host: View,
        variant: LiquidGlassVariant,
        radiusDp: Int,
    ): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(palette.ripple),
            glassDrawable(host, variant, radiusDp),
            rounded(Color.WHITE, radiusDp),
        )

    private fun invalidateGlassSubtree(view: View) {
        view.invalidate()
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                invalidateGlassSubtree(view.getChildAt(index))
            }
        }
    }

    private fun button(
        label: String,
        pressed: () -> Unit,
    ) = Button(this)
        .apply {
            text = label
            isAllCaps = false
            textSize = 17f
            isSingleLine = true
            minHeight = dp(52)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { pressed() }
        }.themed {
            setTextColor(palette.text)
            background = actionBackground(palette.control)
        }

    private fun iconButton(
        description: Int,
        icon: Int,
        prominent: Boolean = false,
        surfaceAlpha: Int = 255,
        liquidGlass: Boolean = false,
        pressed: () -> Unit,
    ) = ImageButton(this)
        .apply {
            contentDescription = getString(description)
            tooltipText = contentDescription
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(11), dp(10), dp(11), dp(10))
            setImageResource(icon)
            setOnClickListener { pressed() }
        }.themed {
            imageTintList =
                ColorStateList(
                    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                    intArrayOf(palette.track, if (prominent) palette.onAccent else palette.text),
                )
            background =
                if (liquidGlass) {
                    glassRipple(this, LiquidGlassVariant.CONTROL_BUTTON, 12)
                } else {
                    val color = if (prominent) palette.accent else palette.control
                    actionBackground((color and 0x00ffffff) or (surfaceAlpha shl 24))
                }
        }

    private fun actionBackground(color: Int) =
        RippleDrawable(ColorStateList.valueOf(palette.ripple), rounded(color, 12), rounded(Color.WHITE, 12))

    private fun label(
        text: String,
        size: Int,
        bold: Boolean = false,
        muted: Boolean = false,
    ) = TextView(this)
        .apply {
            this.text = text
            textSize = size.toFloat()
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }.themed {
            setTextColor(if (muted) palette.muted else palette.text)
        }

    private fun <T : View> T.themed(update: T.() -> Unit): T {
        update()
        themeUpdates += { update() }
        return this
    }

    private fun paletteFor(configuration: Configuration): DashboardPalette =
        if ((configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES) {
            DashboardPalette.DARK
        } else {
            DashboardPalette.LIGHT
        }

    private fun rounded(
        color: Int,
        radius: Int,
    ) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroy() {
        ++launchGeneration
        playerResume.cancel()
        centerClock?.stopUpdates()
        centerWidget?.release()
        MediaSessionsState.removeListener(refreshMedia)
        if (::panelHost.isInitialized) dismissPanel(restoreInput = false)
        if (::glassBackdrop.isInitialized) glassBackdrop.release()
        super.onDestroy()
    }

    internal companion object {
        const val DOCK_TOUCH_WIDTH_DP = 60
        const val DOCK_TOUCH_HEIGHT_DP = 56
        const val DOCK_TILE_DP = 54
        const val DOCK_TILE_CORNER_DP = 14
        const val DOCK_PLATE_GLYPH_INSET_DP = 13
        private const val CENTER_CLOCK_MODE = "center_clock_mode"
        private const val CENTER_WIDGET = "center_widget"
        private const val PREFERRED_PLAYER = "music_player_package"
        private val MEDIA_PACKAGES =
            listOf(
                "com.spotify.music",
                "com.google.android.apps.youtube.music",
                "com.apple.android.music",
                "deezer.android.app",
                "org.videolan.vlc",
                "com.netease.cloudmusic",
                "com.tencent.qqmusic",
                "com.kugou.android",
            )
    }
}
