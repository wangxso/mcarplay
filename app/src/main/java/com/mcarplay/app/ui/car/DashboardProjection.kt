package com.mcarplay.app.ui.car

import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.os.Binder
import android.view.KeyEvent
import android.view.Surface
import com.mcarplay.app.session.EventCommandRouter
import com.mcarplay.app.shizuku.CarInputClient
import com.mcarplay.app.shizuku.ICarInput
import com.mcarplay.app.shizuku.Shell
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun dashboardDisplayDpi(
    width: Int,
    height: Int,
): Int = (minOf(width, height) * 160 / 440).coerceIn(96, 640)

/** The app pane needs enough logical space without increasing the encoded dashboard resolution. */
internal fun dashboardAppDisplayDpi(
    appWidth: Int,
    appHeight: Int,
    dashboardDpi: Int,
): Int {
    if (appWidth <= 0 || appHeight <= 0) return dashboardDpi
    val targetDpi =
        if (appWidth < appHeight) {
            minOf(appWidth * 160 / 360, appHeight * 160 / 580)
        } else {
            minOf(appWidth * 160 / 700, appHeight * 160 / 560)
        }
    return targetDpi.coerceIn(minOf(120, dashboardDpi), dashboardDpi)
}

internal enum class DashboardAppEntryKind {
    CAR_LANDSCAPE,
    STANDARD,
}

/** Virtual displays may be parked independently, but must never share a BufferQueue producer. */
internal class DashboardAppTextures(
    private val standard: SurfaceTexture,
    private val ucar: SurfaceTexture,
) {
    init {
        require(standard !== ucar)
    }

    fun forAppDisplay(destroyContentOnRemoval: Boolean): SurfaceTexture = if (destroyContentOnRemoval) ucar else standard

    fun contains(texture: SurfaceTexture): Boolean = texture === standard || texture === ucar
}

private const val AMAP_CAR_ENTRY = "com.autonavi.minimap/com.autonavi.map.activity.UcarSplashActivity"

internal data class DashboardAppLaunchAttempt(
    val kind: DashboardAppEntryKind,
    val component: String,
) {
    // The normal AMap entry can reuse a phone task. Never put it on the disposable UCAR display.
    val destroyContentOnRemoval: Boolean
        get() = kind == DashboardAppEntryKind.CAR_LANDSCAPE && component == AMAP_CAR_ENTRY

    fun command(displayId: Int): String {
        require(displayId > 0)
        return when (kind) {
            DashboardAppEntryKind.STANDARD -> "am start --display $displayId -n '$component'"
            DashboardAppEntryKind.CAR_LANDSCAPE ->
                "am start --display $displayId --activity-single-top " +
                    "-n $component " +
                    "-a com.ucar.intent.action.UCAR -c com.ucar.intent.category.UCAR " +
                    "--ez isUcarMode true --ei displayId $displayId --ei screenMode 1 " +
                    "--ez isUCarNaviUseVerticalScreenLayout false"
        }
    }
}

internal fun dashboardAppLaunchAttempts(
    packageName: String,
    flattenedComponent: String,
    preferPortraitMapEntry: Boolean,
): List<DashboardAppLaunchAttempt> {
    require(flattenedComponent.matches(Regex("[a-zA-Z0-9_.$/]+"))) { "Invalid Android component" }
    val standard = DashboardAppLaunchAttempt(DashboardAppEntryKind.STANDARD, flattenedComponent)
    val carEntry =
        when (packageName) {
            "com.autonavi.minimap" -> AMAP_CAR_ENTRY
            "com.baidu.BaiduMap" -> "com.baidu.BaiduMap/com.baidu.hicar.HiCarWelcomeScreen"
            else -> null
        } ?: return listOf(standard)
    val carLandscape = DashboardAppLaunchAttempt(DashboardAppEntryKind.CAR_LANDSCAPE, carEntry)
    return if (preferPortraitMapEntry) {
        listOf(standard, carLandscape)
    } else {
        listOf(carLandscape, standard)
    }
}

/** A start is provisional until the map is visible on the requested display. */
internal fun runDashboardAppLaunchAttempts(
    attempts: List<DashboardAppLaunchAttempt>,
    isCurrent: () -> Boolean,
    start: (DashboardAppLaunchAttempt) -> Boolean,
    verify: ((reportVisible: (Boolean) -> Unit) -> Unit)?,
    onFallback: (DashboardAppLaunchAttempt) -> Unit = {},
    completed: (Boolean) -> Unit,
) {
    fun tryNext(index: Int) {
        val attempt = attempts.getOrNull(index)
        if (!isCurrent() || attempt == null) {
            completed(false)
            return
        }

        fun onResult(visible: Boolean) {
            if (!isCurrent()) {
                completed(false)
            } else if (visible) {
                completed(true)
            } else {
                if (index + 1 < attempts.size) onFallback(attempt)
                tryNext(index + 1)
            }
        }
        when {
            !start(attempt) -> onResult(false)
            verify == null -> onResult(true)
            else -> verify(::onResult)
        }
    }
    tryNext(0)
}

/** A car UI display feeding the encoder and an app display feeding the UI's TextureView. */
internal class DashboardProjection(
    private val context: Context,
    val width: Int,
    val height: Int,
    private val log: (String) -> Unit,
) : AutoCloseable,
    EventCommandRouter.TouchTarget {
    // A recreated dashboard or encoder surface reattachment must not apply a pending choice.
    val cardLayout = DashboardCardLayoutPrefs.read(context)
    val compactMediaKeys = DashboardCompactMediaKeys()
    private val dpi = dashboardDisplayDpi(width, height)
    private val closed = AtomicBoolean(false)
    private val worker =
        ScheduledThreadPoolExecutor(1) { task -> Thread(task, "car-dashboard-apps").apply { isDaemon = true } }.apply {
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        }
    private val displayLock = Any()
    private val displayOwner = Binder()
    private val activityLaunch = DashboardActivityLaunch()
    private val dashboardBounds = Rect(0, 0, width, height)
    private var input: ICarInput? = null

    @Volatile
    private var carDisplay = -1

    private var pointerTarget: TouchTarget? = null
    private var pointerX = 0
    private var pointerY = 0
    private var backProbe: BackProbe? = null

    @Volatile
    private var appDisplay: AppDisplay? = null

    // The normal app pane and AMap UCAR cannot share a display removal policy.
    private val appDisplays = mutableMapOf<Boolean, AppDisplay>()

    @Volatile
    private var appInputBounds: AppInputBounds? = null

    private data class AppInputBounds(
        val rect: Rect,
        val texture: SurfaceTexture,
    )

    private data class TouchTarget(
        val id: Int,
        val bounds: Rect,
        val width: Int,
        val height: Int,
    )

    private data class BackProbe(
        val display: AppDisplay,
        val onEmpty: () -> Unit,
        val remaining: Int = 2,
    )

    private data class AppDisplay(
        val controller: ICarInput,
        val id: Int,
        val texture: SurfaceTexture,
        val surface: Surface,
        val width: Int,
        val height: Int,
        val dpi: Int,
    ) {
        fun release() {
            runCatching { controller.releaseDisplay(id) }
            surface.release()
        }
    }

    // Called off the main thread, once for each encoder surface in this CarPlay session.
    fun attach(surface: Surface) {
        val displayId =
            synchronized(displayLock) {
                check(!closed.get()) { "Dashboard already closed" }
                val controller = input ?: checkNotNull(CarInputClient.awaitReady(context, 2_500L)) { "Shizuku input service unavailable" }
                input = controller
                if (carDisplay > 0) {
                    check(controller.setDisplaySurface(carDisplay, surface)) { "Could not reattach the dashboard display" }
                    return
                }
                carDisplay = controller.createOwnedDisplay("CarPlayDashboard", width, height, dpi, surface, true, true, displayOwner)
                check(carDisplay > 0) { "Could not create the dashboard display" }
                carDisplay
            }
        val component = ComponentName(context, CarDashboardActivity::class.java)
        check(startActivity(activityLaunch.command(component.flattenToString(), displayId))) { "Could not start the dashboard activity" }
        log("DASHBOARD: 显示就绪 ${width}x$height @$dpi dpi, display=$displayId")
    }

    fun acceptsLaunchToken(token: String?): Boolean = activityLaunch.matches(token)

    // Activity callbacks can run inside a touch whose synchronous injection holds displayLock.
    // Read the published display ID without waiting for the input event to finish.
    fun ownsDisplay(displayId: Int): Boolean = displayId > 0 && carDisplay == displayId && !closed.get()

    fun displayIds(): Set<Int> =
        synchronized(displayLock) { (listOf(carDisplay).filter { it > 0 } + appDisplays.values.map { it.id }).toSet() }

    fun setAppInputBounds(
        bounds: Rect?,
        texture: SurfaceTexture? = null,
    ) {
        appInputBounds = if (bounds != null && texture != null) AppInputBounds(bounds, texture) else null
    }

    fun detachEncoder(): Boolean =
        synchronized(displayLock) {
            val controller = input ?: return@synchronized false
            if (closed.get() || carDisplay <= 0) return@synchronized false
            pointerTarget?.let {
                runCatching { controller.pointerUp(it.id, pointerX, pointerY) }
                pointerTarget = null
            }
            runCatching { controller.setDisplaySurface(carDisplay, null) }.getOrDefault(false)
        }

    override val videoWidth: Int get() = width
    override val videoHeight: Int get() = height

    override fun sendTouch(
        x: Int,
        y: Int,
        down: Boolean,
    ): Boolean =
        synchronized(displayLock) {
            val controller = input ?: return@synchronized false
            if (closed.get() || carDisplay <= 0) return@synchronized false
            val current = pointerTarget
            if (!down && current == null) return@synchronized false
            val target = current ?: touchTarget(x, y)
            pointerX = ((x - target.bounds.left) * target.width / target.bounds.width()).coerceIn(0, target.width - 1)
            pointerY = ((y - target.bounds.top) * target.height / target.bounds.height()).coerceIn(0, target.height - 1)
            val written = runCatching { sendTouch(controller, target.id, pointerX, pointerY, down, current != null) }.getOrDefault(false)
            pointerTarget = if (down && (written || current != null)) target else null
            written
        }

    // Send map and keyboard touches straight to their display to preserve the active editor's focus.
    private fun touchTarget(
        x: Int,
        y: Int,
    ): TouchTarget {
        val bounds = appInputBounds
        val app = appDisplay
        if (bounds != null && app != null && bounds.texture === app.texture && bounds.rect.contains(x, y)) {
            return TouchTarget(app.id, bounds.rect, app.width, app.height)
        }
        return TouchTarget(carDisplay, dashboardBounds, width, height)
    }

    fun key(keyCode: Int): Boolean =
        synchronized(displayLock) {
            if (closed.get() || carDisplay <= 0) return@synchronized false
            val app = if (keyCode != KeyEvent.KEYCODE_BACK) appDisplay?.takeIf { it.texture === appInputBounds?.texture } else null
            runCatching {
                input?.keyEvent(app?.id ?: carDisplay, keyCode) == true
            }.getOrDefault(false)
        }

    fun openApp(
        component: ComponentName,
        textures: DashboardAppTextures,
        width: Int,
        height: Int,
        reuseVisibleApp: Boolean,
        verifyMap: Boolean,
        canLaunch: () -> Boolean = { true },
        preferPortraitMapEntry: Boolean = false,
        completed: (SurfaceTexture?) -> Unit,
    ) {
        fun finish(texture: SurfaceTexture?) {
            if (texture == null && !closed.get() && canLaunch()) log("DASHBOARD: 应用打开失败 ${component.packageName}")
            completed(texture)
        }
        if (!enqueue {
                if (closed.get() || !canLaunch()) return@enqueue completed(null)
                val display = appDisplay
                if (reuseVisibleApp &&
                    display != null &&
                    textures.contains(display.texture) &&
                    display.width == width &&
                    display.height == height &&
                    hasVisibleApp(display, component.packageName) != false
                ) {
                    return@enqueue finish(display.texture)
                }
                launchApp(component, textures, width, height, preferPortraitMapEntry, verifyMap, canLaunch, ::finish)
            }
        ) {
            finish(null)
        }
    }

    private fun checkAfterMapLaunch(
        display: AppDisplay,
        packageName: String,
        isCurrent: () -> Boolean,
        completed: (Boolean) -> Unit,
        remaining: Int = 3,
    ) {
        try {
            worker.schedule({
                if (!isCurrent() || appDisplay !== display) {
                    completed(false)
                } else if (hasVisibleApp(display, packageName) != false) {
                    completed(true)
                } else if (remaining > 1) {
                    checkAfterMapLaunch(display, packageName, isCurrent, completed, remaining - 1)
                } else {
                    completed(false)
                }
            }, 750L, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            completed(false)
        }
    }

    // SurfaceTexture destruction is serialized behind any in-flight launch using that texture.
    fun releaseTexture(texture: SurfaceTexture) {
        if (!enqueue {
                synchronized(displayLock) {
                    appDisplays.entries.filter { it.value.texture === texture }.map { it.key }.forEach { key ->
                        appDisplays.remove(key)?.let { display ->
                            if (appDisplay === display) appDisplay = null
                            display.release()
                        }
                    }
                }
                texture.release()
            }
        ) {
            texture.release()
        }
    }

    fun appBack(onEmpty: () -> Unit) {
        enqueue {
            if (closed.get() || backProbe != null) return@enqueue
            val display = appDisplay ?: return@enqueue onEmpty()
            if (hasVisibleApp(display) == false) return@enqueue returnToDashboardHome(onEmpty)
            backProbe = BackProbe(display, onEmpty)
            runCatching { display.controller.keyEvent(display.id, KeyEvent.KEYCODE_BACK) }
            scheduleBackProbe()
        }
    }

    private fun scheduleBackProbe() {
        try {
            worker.schedule(::checkAfterAppBack, 300, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            backProbe = null
        }
    }

    private fun checkAfterAppBack() {
        val probe = backProbe ?: return
        backProbe = null
        if (closed.get() || appDisplay !== probe.display) return
        if (hasVisibleApp(probe.display) == false) {
            returnToDashboardHome(probe.onEmpty)
        } else if (probe.remaining > 1) {
            backProbe = probe.copy(remaining = probe.remaining - 1)
            scheduleBackProbe()
        }
    }

    private fun hasVisibleApp(
        display: AppDisplay,
        packageName: String? = null,
    ): Boolean? {
        val snapshot = Shell.exec("cmd activity stack list", timeoutMs = 800L)
        return if (snapshot.ok) hasVisibleDashboardTask(snapshot.output, display.id, packageName) else null
    }

    private fun returnToDashboardHome(onEmpty: () -> Unit) {
        log("DASHBOARD: 应用已退出，返回自绘首页")
        onEmpty()
    }

    private fun ensureAppDisplay(
        texture: SurfaceTexture,
        width: Int,
        height: Int,
        destroyContentOnRemoval: Boolean,
    ): AppDisplay =
        synchronized(displayLock) {
            check(!closed.get()) { "Dashboard already closed" }
            val active = appDisplay
            if (active != null && active !== appDisplays[destroyContentOnRemoval]) {
                pointerTarget?.takeIf { it.id == active.id }?.let {
                    runCatching { active.controller.pointerUp(active.id, pointerX, pointerY) }
                    pointerTarget = null
                }
                check(active.controller.setDisplaySurface(active.id, null)) { "Could not park the app display" }
                appDisplay = null
            }
            val appDpi = dashboardAppDisplayDpi(width, height, dpi)
            texture.setDefaultBufferSize(width, height)
            try {
                val previous = appDisplays[destroyContentOnRemoval]
                if (previous?.texture === texture) {
                    val sameSize = previous.width == width && previous.height == height && previous.dpi == appDpi
                    if (sameSize || previous.controller.resizeDisplay(previous.id, width, height, appDpi)) {
                        if (appDisplay !== previous) {
                            check(
                                previous.controller.setDisplaySurface(previous.id, previous.surface),
                            ) { "Could not restore the app display" }
                        }
                        val display = if (sameSize) previous else previous.copy(width = width, height = height, dpi = appDpi)
                        appDisplays[destroyContentOnRemoval] = display
                        appDisplay = display
                        return display
                    }
                }
                if (appDisplay === previous) appDisplay = null
                appDisplays.remove(destroyContentOnRemoval)?.release()
                val controller = checkNotNull(input)
                val surface = Surface(texture)
                val id =
                    try {
                        val name = if (destroyContentOnRemoval) "CarPlayDashboardAmapUcar" else "CarPlayDashboardApp"
                        controller
                            .createOwnedDisplay(name, width, height, appDpi, surface, true, destroyContentOnRemoval, displayOwner)
                            .also { check(it > 0) { "Could not create the app display" } }
                    } catch (error: Exception) {
                        surface.release()
                        throw error
                    }
                log("DASHBOARD: 应用屏就绪 ${width}x$height @$appDpi dpi (主屏=$dpi dpi), display=$id, ucar=$destroyContentOnRemoval")
                val display = AppDisplay(controller, id, texture, surface, width, height, appDpi)
                appDisplays[destroyContentOnRemoval] = display
                appDisplay = display
                return display
            } catch (error: Exception) {
                if (active != null && appDisplay == null && appDisplays.values.any { it === active }) {
                    runCatching {
                        active.texture.setDefaultBufferSize(active.width, active.height)
                        if (active.controller.setDisplaySurface(active.id, active.surface)) appDisplay = active
                    }
                }
                throw error
            }
        }

    private fun launchApp(
        component: ComponentName,
        textures: DashboardAppTextures,
        width: Int,
        height: Int,
        preferPortraitMapEntry: Boolean,
        verifyMap: Boolean,
        canLaunch: () -> Boolean,
        completed: (SurfaceTexture?) -> Unit,
    ) {
        val attempts =
            runCatching {
                dashboardAppLaunchAttempts(component.packageName, component.flattenToString(), preferPortraitMapEntry)
            }.getOrElse { return completed(null) }
        val isCurrent = { !closed.get() && canLaunch() }
        var launchedDisplay: AppDisplay? = null
        val verify: (((Boolean) -> Unit) -> Unit)? =
            if (verifyMap) {
                { reportVisible ->
                    val display = launchedDisplay
                    if (display == null) {
                        reportVisible(false)
                    } else {
                        checkAfterMapLaunch(display, component.packageName, isCurrent, reportVisible)
                    }
                }
            } else {
                null
            }
        runDashboardAppLaunchAttempts(
            attempts = attempts,
            isCurrent = isCurrent,
            start = { attempt ->
                val started =
                    runCatching {
                        val texture = textures.forAppDisplay(attempt.destroyContentOnRemoval)
                        val display = ensureAppDisplay(texture, width, height, attempt.destroyContentOnRemoval)
                        launchedDisplay = display
                        isCurrent() && startActivity(attempt.command(display.id))
                    }.getOrDefault(false)
                if (started && attempts.size > 1) {
                    val entry =
                        when (attempt.kind) {
                            DashboardAppEntryKind.CAR_LANDSCAPE -> "车载横屏入口"
                            DashboardAppEntryKind.STANDARD -> "普通手机版入口"
                        }
                    log("DASHBOARD: 已请求启动$entry ${component.packageName}")
                }
                started
            },
            verify = verify,
            onFallback = { attempt ->
                val fallback =
                    when (attempt.kind) {
                        DashboardAppEntryKind.CAR_LANDSCAPE -> "DASHBOARD: 车载入口不可用，尝试普通地图入口 ${component.packageName}"
                        DashboardAppEntryKind.STANDARD -> "DASHBOARD: 普通手机版入口不可用，回退车载入口 ${component.packageName}"
                    }
                log(fallback)
            },
            completed = { ok -> completed(if (ok) launchedDisplay?.texture else null) },
        )
    }

    private fun startActivity(command: String): Boolean {
        if (closed.get()) return false
        val result = Shell.exec("$command 2>&1")
        return result.ok && result.output.lineSequence().none { it.trimStart().startsWith("Error", ignoreCase = true) }
    }

    private fun enqueue(block: () -> Unit): Boolean =
        try {
            worker.execute(block)
            true
        } catch (_: RejectedExecutionException) {
            false
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        compactMediaKeys.clear()
        synchronized(displayLock) {
            appDisplay = null
            appInputBounds = null
            appDisplays.remove(true)?.release()
            appDisplays.remove(false)?.release()
            if (carDisplay > 0) runCatching { input?.releaseDisplay(carDisplay) }
            carDisplay = -1
            input = null
            pointerTarget = null
        }
        worker.shutdown()
    }

    private fun sendTouch(
        controller: ICarInput,
        id: Int,
        x: Int,
        y: Int,
        down: Boolean,
        wasDown: Boolean,
    ): Boolean =
        when {
            down && !wasDown -> controller.pointerDown(id, x, y)
            down -> controller.pointerMove(id, x, y)
            wasDown -> controller.pointerUp(id, x, y)
            else -> false
        }
}

private val rootDisplay = Regex("\\bdisplayId=(\\d+)\\b")
private val taskVisibility = Regex("\\bvisible=(true|false)\\b")

private val topActivityPackage = Regex("""\btopActivity=ComponentInfo\{([\w.]+)/""")
private val taskPackage = Regex("""^taskId=\d+:\s+([\w.]+)/""")

/** Null means the system did not return a task list we can safely interpret. */
internal fun hasVisibleDashboardTask(
    snapshot: String,
    displayId: Int,
    packageName: String? = null,
): Boolean? {
    var hasRootTask = false
    var onAppDisplay = false
    var unknownTask = false
    for (line in snapshot.lineSequence().map(String::trimStart)) {
        if (line.startsWith("RootTask id=")) {
            val id =
                rootDisplay
                    .find(line)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull() ?: return null
            hasRootTask = true
            onAppDisplay = id == displayId
        } else if (onAppDisplay && line.startsWith("taskId=")) {
            when (taskVisibility.find(line)?.groupValues?.get(1)) {
                "true" -> {
                    if (packageName == null) return true
                    val visiblePackage = topActivityPackage.find(line) ?: taskPackage.find(line)
                    if (visiblePackage?.groupValues?.get(1) == packageName) return true
                    if (visiblePackage == null) unknownTask = true
                }

                "false" -> Unit
                else -> unknownTask = true
            }
        }
    }
    return if (hasRootTask && !unknownTask) false else null
}
