package com.mcarplay.app.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.net.wifi.WifiConfiguration
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceControl
import com.mcarplay.app.audio.NavigationPlaybackState
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shizuku UserService 实现：运行在常驻 shell 进程（uid 2000），
 * 通过反射 InputManager.injectInputEvent 直接注入触摸事件到指定 display。
 *
 * injectInputEvent 的位置随版本变化：
 * - Android 13 及以下：InputManager 实例方法；
 * - Android 14+：迁移到 InputManagerGlobal.getInstance() 单例。
 * 部分版本签名带第三参 targetDisplayId，按形参类型自适应；
 * 老签名（两参）依赖 InputEvent.setDisplayId 指定目标屏。
 *
 * 反射失败（ROM hidden API 差异）由 ping()/diag() 暴露，调用方回退 `input -d`。
 * （移植自参考项目 android-auto 的 CarInputServiceImpl）
 */
@Suppress("DEPRECATION")
class CarInputServiceImpl(
    private val context: Context,
) : ICarInput.Stub() {
    private val navigationAudio = ShellNavigationAudio(context)
    private val temporaryWifiLock = Any()

    override fun openNavigationAudio(
        sampleRate: Int,
        owner: IBinder,
        mapUids: IntArray,
    ): ParcelFileDescriptor? {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return null
        val identity = Binder.clearCallingIdentity()
        return try {
            navigationAudio.open(sampleRate, owner, mapUids)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun closeNavigationAudio(owner: IBinder) {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return
        val identity = Binder.clearCallingIdentity()
        try {
            navigationAudio.close(owner)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun navigationPlaybackState(owner: IBinder): Int {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return NavigationPlaybackState.UNKNOWN.wireValue
        val identity = Binder.clearCallingIdentity()
        return try {
            navigationAudio.playbackState(owner).wireValue
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    /**
     * 物理屏是否被我们置为 OFF。服务自尽（APK 升级导致的过期自清）前必须恢复，
     * 否则手机会停在一块「逻辑醒着、物理黑着」的屏上（按电源键两次可恢复）。
     */
    @Volatile
    private var physicalScreenOff = false

    /**
     * 僵尸自清（治本，2026-10-16）：Shizuku 按「组件+进程名+版本(APK lastUpdateTime)」复用
     * 常驻 UserService 进程。重装 APK 后旧版本进程既不受 force-stop 影响、Shizuku 也不回收；
     * 而它创建的虚拟屏**只有它自己能释放**（releaseDisplay 只查本进程的 map）——表现为
     * 「重启后检测到残留屏，点清理却释放 0/N」。本进程周期性比对「启动时读到的
     * lastUpdateTime」与当前安装值：不一致即自身 dex 已过期，自尽交系统回收进程，
     * 它持有的全部虚拟屏随之释放。
     */
    private val startupLastUpdateTime: Long =
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(-1L)

    init {
        fileLog("service start: pkg=${context.packageName} lastUpdate=$startupLastUpdateTime pid=${android.os.Process.myPid()}")
        Thread({
            while (true) {
                try {
                    Thread.sleep(STALE_CHECK_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                val now =
                    runCatching {
                        @Suppress("DEPRECATION")
                        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
                    }.getOrDefault(-1L)
                if (startupLastUpdateTime > 0 && now > 0 && now != startupLastUpdateTime) {
                    // 物理屏若被我们置为 OFF，自尽前必须恢复：否则新版本进程还没起来，
                    // 手机就停在一块「逻辑醒着、物理黑着」的屏上（按电源键两次才恢复）。
                    if (physicalScreenOff) {
                        fileLog("stale self-reap: 恢复物理屏点亮（避免升级后停在黑屏）")
                        runCatching { setPhysicalScreenPower(true) }
                    }
                    fileLog(
                        "stale self-reap: lastUpdateTime $startupLastUpdateTime -> $now，" +
                            "exiting pid=${android.os.Process.myPid()}（其持有的虚拟屏随进程回收）",
                    )
                    android.os.Process.killProcess(android.os.Process.myPid())
                    return@Thread
                }
            }
        }, "carinput-stale-check").apply {
            isDaemon = true
            start()
        }
    }

    private class Injector(
        val receiver: Any,
        val method: Method,
    )

    private val injector: Injector? by lazy {
        val im =
            try {
                context.getSystemService(Context.INPUT_SERVICE) as? InputManager
            } catch (t: Throwable) {
                Log.d(TAG, "probe getSystemService(INPUT_SERVICE) 异常", t)
                null
            }
        if (im != null) {
            val m = findInjectMethod(im.javaClass.methods)
            if (m != null) return@lazy Injector(im, m)
        }
        try {
            val cls = Class.forName("android.hardware.input.InputManagerGlobal")
            val global = cls.getMethod("getInstance").invoke(null)
            val m = findInjectMethod(cls.methods)
            if (m != null) return@lazy Injector(global, m)
        } catch (t: Throwable) {
            Log.d(TAG, "probe InputManagerGlobal 异常", t)
        }
        null
    }

    private fun findInjectMethod(methods: Array<Method>): Method? =
        methods.firstOrNull {
            it.name == "injectInputEvent" &&
                it.parameterTypes.size >= 2 &&
                it.parameterTypes[0] == InputEvent::class.java &&
                it.parameterTypes[1] == Integer.TYPE
        }

    private val setDisplayIdMethod: Method? by lazy {
        (InputEvent::class.java.methods + MotionEvent::class.java.methods)
            .firstOrNull { it.name == "setDisplayId" && it.parameterTypes.size == 1 }
    }

    private var injectFailLogged = false

    private fun inject(
        event: InputEvent,
        displayId: Int,
        mode: Int = INJECT_WAIT_FOR_FINISH,
    ): Boolean {
        val inj = injector
        if (inj == null) {
            recycle(event)
            return false
        }
        return try {
            setDisplayIdMethod?.invoke(event, displayId)
            val m = inj.method
            val result: Boolean =
                when {
                    m.parameterTypes.size == 2 -> m.invoke(inj.receiver, event, mode) as Boolean
                    m.parameterTypes[2] == java.lang.Long.TYPE -> m.invoke(inj.receiver, event, mode, 0L) as Boolean
                    else -> m.invoke(inj.receiver, event, mode, displayId) as Boolean
                }
            if (!result && !injectFailLogged) {
                injectFailLogged = true
                Log.d(TAG, "injectInputEvent 返回 false method=$m")
            }
            result
        } catch (t: Throwable) {
            if (!injectFailLogged) {
                injectFailLogged = true
                Log.d(TAG, "inject 异常 method=${inj.method}", t)
            }
            false
        } finally {
            recycle(event)
        }
    }

    /** KeyEvent 没有可复用的池化语义（recycle 已废弃），只有 MotionEvent 需要回收。 */
    private fun recycle(event: InputEvent) {
        (event as? MotionEvent)?.recycle()
    }

    /**
     * 按键注入（iDrive 旋钮 → 方向键/确认键）：与触摸共用 injectInputEvent，
     * 差别只是 event 换成 KeyEvent 且同样 setDisplayId 到目标虚拟屏。
     */
    override fun keyEvent(
        displayId: Int,
        keyCode: Int,
    ): Boolean {
        // Back can remove the only focused window on an app display.
        val mode = if (keyCode == KeyEvent.KEYCODE_BACK) INJECT_ASYNC else INJECT_WAIT_FOR_FINISH
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        if (!inject(down, displayId, mode)) return false
        val up = KeyEvent(now, now + 24, KeyEvent.ACTION_UP, keyCode, 0)
        return inject(up, displayId, mode)
    }

    @Suppress("DEPRECATION")
    private fun build(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
    ): MotionEvent? =
        try {
            val e =
                MotionEvent.obtain(
                    downTime,
                    eventTime,
                    action,
                    x,
                    y,
                    1f,
                    1f,
                    0,
                    1f,
                    1f,
                    0,
                    0,
                )
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN)
            e
        } catch (t: Throwable) {
            Log.d(TAG, "build MotionEvent 异常", t)
            null
        }

    override fun tap(
        displayId: Int,
        x: Int,
        y: Int,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = build(now, now, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat()) ?: return false
        if (!inject(down, displayId)) return false
        val up = build(now, now + 50, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat()) ?: return false
        return inject(up, displayId)
    }

    override fun swipe(
        displayId: Int,
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Int,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val duration = durationMs.coerceIn(50, 1500)
        val down = build(now, now, MotionEvent.ACTION_DOWN, startX.toFloat(), startY.toFloat()) ?: return false
        if (!inject(down, displayId)) return false
        val steps = 8
        for (i in 1 until steps) {
            val t = duration * i / steps
            val ix = startX + (endX - startX) * i / steps
            val iy = startY + (endY - startY) * i / steps
            val move = build(now, now + t, MotionEvent.ACTION_MOVE, ix.toFloat(), iy.toFloat()) ?: return false
            if (!inject(move, displayId)) return false
        }
        val up = build(now, now + duration, MotionEvent.ACTION_UP, endX.toFloat(), endY.toFloat()) ?: return false
        return inject(up, displayId)
    }

    // A projected touch is active on the dashboard and the app display at the same time.
    private val pointerDownTimes = ConcurrentHashMap<Int, Long>()

    override fun pointerDown(
        displayId: Int,
        x: Int,
        y: Int,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = build(now, now, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat()) ?: return false
        if (!inject(down, displayId)) return false
        pointerDownTimes[displayId] = now
        return true
    }

    override fun pointerMove(
        displayId: Int,
        x: Int,
        y: Int,
    ): Boolean {
        val downTime = pointerDownTimes[displayId] ?: return false
        val now = SystemClock.uptimeMillis()
        val move = build(downTime, now, MotionEvent.ACTION_MOVE, x.toFloat(), y.toFloat()) ?: return false
        return inject(move, displayId)
    }

    override fun pointerUp(
        displayId: Int,
        x: Int,
        y: Int,
    ): Boolean {
        val downTime = pointerDownTimes.remove(displayId) ?: return false
        val now = SystemClock.uptimeMillis()
        val up = build(downTime, now, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat()) ?: return false
        return inject(up, displayId)
    }

    // ---- 受信虚拟屏 ----

    private val virtualDisplays =
        OwnedDisplayRegistry<VirtualDisplay> { display ->
            display.display?.let { pointerDownTimes.remove(it.displayId) }
            display.release()
        }

    // ---- IME 展示策略 ----

    /**
     * 受信虚拟屏的 IME 策略默认是 FALLBACK——键盘被系统路由到手机默认屏，车机侧永远
     * 看不到（2026-10-17 定谳，车机「设置」搜索框点击无键盘根因）。创建受信屏后显式
     * 设 LOCAL 让键盘画进本屏、随合成流推给车机。
     *
     * 枚举值反射自 SystemApi 常量而非硬编码 0：厂商 ROM 有魔改枚举值的风险（2026-10-17
     * 排查时按此防御；本机实测与 AOSP 一致 = 0）。读不到时回落 0 并记日志。
     */
    private val imePolicyLocal: Int by lazy {
        val value =
            try {
                Class
                    .forName("android.view.WindowManager")
                    .getField("DISPLAY_IME_POLICY_LOCAL")
                    .getInt(null)
            } catch (t: Throwable) {
                fileLog("DISPLAY_IME_POLICY_LOCAL 反射失败，回退 AOSP 值 0：$t")
                0
            }
        fileLog("DISPLAY_IME_POLICY_LOCAL=$value")
        value
    }

    /**
     * IWindowManager 代理（按方法名反射，不依赖 AIDL 事务号）。
     * 该 ROM 上走 ServiceManager+Stub.asInterface；WindowManagerGlobal.getWindowManagerService
     * 路径会致进程被杀（2026-10-17 实测），勿用。
     */
    private val windowManagerProxy: Any? by lazy {
        try {
            val binder =
                Class
                    .forName("android.os.ServiceManager")
                    .getMethod("getService", String::class.java)
                    .invoke(null, "window")
            Class
                .forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        } catch (t: Throwable) {
            fileLog("IWindowManager 反射失败（IME 策略将不生效）：$t")
            null
        }
    }

    /**
     * 把受信虚拟屏的 IME 策略设为 LOCAL（键盘画进本屏）。
     * 失败不影响主链路：最坏情况与改动前一致——键盘留在手机主屏、车机侧不可见。
     */
    private fun applyImePolicyLocal(displayId: Int) {
        val proxy = windowManagerProxy ?: return
        try {
            proxy.javaClass
                .getMethod("setDisplayImePolicy", Integer.TYPE, Integer.TYPE)
                .invoke(proxy, displayId, imePolicyLocal)
            val readBack =
                runCatching {
                    proxy.javaClass
                        .getMethod("getDisplayImePolicy", Integer.TYPE)
                        .invoke(proxy, displayId)
                }.getOrNull()
            fileLog("setDisplayImePolicy($displayId, LOCAL=$imePolicyLocal) ok, 读回=$readBack")
        } catch (t: Throwable) {
            fileLog("setDisplayImePolicy($displayId, LOCAL=$imePolicyLocal) 失败：$t")
        }
    }

    /** 文件日志：shell 进程 logcat 被 HKS 加密，写 /data/local/tmp 供 adb 读取。 */
    private fun fileLog(message: String) {
        try {
            java.io.FileWriter("/data/local/tmp/carinput_svc.log", true).use { w ->
                w
                    .append(
                        android.text.format.DateFormat
                            .format("HH:mm:ss.SSS", System.currentTimeMillis())
                            .toString(),
                    ).append(' ')
                    .append(message)
                    .append('\n')
            }
        } catch (_: Throwable) {
        }
    }

    override fun createDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        trusted: Boolean,
    ): Int = createVirtualDisplay(name, width, height, dpi, surface, trusted, destroyContentOnRemoval = false, owner = null)

    override fun createOwnedDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        trusted: Boolean,
        destroyContentOnRemoval: Boolean,
        owner: IBinder,
    ): Int {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return -1
        return createVirtualDisplay(name, width, height, dpi, surface, trusted, destroyContentOnRemoval, owner)
    }

    // Android lint 的 IntDef 模型只认公开的 flags。
    @SuppressLint("WrongConstant")
    private fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        trusted: Boolean,
        destroyContentOnRemoval: Boolean,
        owner: IBinder?,
    ): Int {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return -1
        return try {
            fileLog("createDisplay $name ${width}x$height@$dpi start")
            // 关键：必须用「shell 包的 Context」——系统检查 packageName 与调用 uid(2000) 匹配，
            // 用本 app 的 Context 会报 SecurityException('packageName must match the owner uid')
            val shellContext =
                try {
                    context.createPackageContext("com.android.shell", 0)
                } catch (t: Throwable) {
                    fileLog("createPackageContext(com.android.shell) 失败：$t，回退本 app context")
                    context
                }
            fileLog("ctx package=${shellContext.packageName}")
            val dm = shellContext.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            // VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 << 6（@hide）：
            // 不声明时应用看到 "-touch" 配置（无触摸设备）→ 部分应用（如头条）
            // 切 TV/桌面式大头部布局（2026-10-11 实测：搜索区占满半屏的根因）。
            //
            // VIRTUAL_DISPLAY_FLAG_PUBLIC（公开 API = 1）必须随受信屏一起声明（2026-10-17 定谳）：
            // 不声明时 DisplayDeviceInfo 带 FLAG_PRIVATE（owner=shell 2000），而 WMS.addWindow
            // 的访问闸 displayContent.hasAccess(session.mUid) → Display.hasAccess 对私有屏只放行
            // owner/system/root/UID-present——第三方输入法（uid 10xxx）的键盘窗口会被
            // ADD_INVALID_DISPLAY(-9) 拒绝，永远加不进该屏（车机侧「设置」点搜索框无键盘的
            // 最终根因：策略已 LOCAL、令牌已迁屏，IME 服务也 showWindow 了，但窗口加不进）。
            // 公开化只放宽窗口访问；ROM 的「公开屏默认自动镜像」仅在未声明
            // OWN_CONTENT_ONLY 时生效，我们已声明，不受影响。dock 屏不受信、无输入场景，
            // 维持私有（也避免无关窗口挂上去）。
            val baseFlags =
                (if (trusted) FLAG_TRUSTED or android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC else 0) or
                    FLAG_SUPPORTS_TOUCH or
                    android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                    (if (destroyContentOnRemoval) FLAG_DESTROY_CONTENT_ON_REMOVAL else 0)
            // 受信屏额外要「独立显示组 + 永远已解锁」：
            //  · OWN_DISPLAY_GROUP：手机主屏休眠时虚拟屏不跟着休眠（物理屏断电后仍出帧）；
            //  · ALWAYS_UNLOCKED：设备锁屏时该屏不画 Keyguard（否则车机看到锁屏/黑屏）。
            // OWN_DISPLAY_GROUP 复用 ADD_TRUSTED_DISPLAY（受信屏本来就要）；ALWAYS_UNLOCKED
            // 另需 ADD_ALWAYS_UNLOCKED_DISPLAY——部分 ROM 未授予 shell，带上会抛
            // SecurityException 把整块屏打挂，因此逐级降级重试。
            var vd: android.hardware.display.VirtualDisplay? = null
            if (trusted) {
                vd =
                    createVirtualDisplayAttempt(
                        dm,
                        name,
                        width,
                        height,
                        dpi,
                        surface,
                        baseFlags or FLAG_OWN_DISPLAY_GROUP or FLAG_ALWAYS_UNLOCKED,
                        "受信+独立组+ALWAYS_UNLOCKED",
                    )
                if (vd == null) {
                    fileLog("$name 带 ALWAYS_UNLOCKED 失败——降级为独立组（ROM 可能未给 shell 该权限）")
                    vd =
                        createVirtualDisplayAttempt(
                            dm,
                            name,
                            width,
                            height,
                            dpi,
                            surface,
                            baseFlags or FLAG_OWN_DISPLAY_GROUP,
                            "受信+独立组",
                        )
                }
                if (vd == null) {
                    fileLog("$name 带 OWN_DISPLAY_GROUP 失败——回退基础 flags")
                    vd = createVirtualDisplayAttempt(dm, name, width, height, dpi, surface, baseFlags, "受信基础")
                }
            } else {
                // dock 屏（不受信）默认落在**默认显示组**：物理主屏断电/锁屏时整组跟着灭，
                // 车机侧表现为「app 屏正常、dock 栏全黑」，解锁后恢复（2026-10-23 实测）。
                // 与受信屏同款三级降级：组+解锁 → 组 → 基础。
                //  · AOSP 只在 AUTO_MIRROR 时清掉 OWN_DISPLAY_GROUP，而 AUTO_MIRROR 只随
                //    PUBLIC 自动置上；dock 没声明 PUBLIC，所以该 flag 会保留；
                //  · 两者都只要求权限（ADD_TRUSTED_DISPLAY / ADD_ALWAYS_UNLOCKED_DISPLAY），
                //    不改变 dock「不受信」的语义（第三方任务仍然上不去）。
                vd =
                    createVirtualDisplayAttempt(
                        dm,
                        name,
                        width,
                        height,
                        dpi,
                        surface,
                        baseFlags or FLAG_OWN_DISPLAY_GROUP or FLAG_ALWAYS_UNLOCKED,
                        "非受信+独立组+ALWAYS_UNLOCKED",
                    )
                if (vd == null) {
                    fileLog("$name 带 ALWAYS_UNLOCKED 失败——降级为独立组（ROM 可能未给 shell 该权限）")
                    vd =
                        createVirtualDisplayAttempt(
                            dm,
                            name,
                            width,
                            height,
                            dpi,
                            surface,
                            baseFlags or FLAG_OWN_DISPLAY_GROUP,
                            "非受信+独立组",
                        )
                }
                if (vd == null) {
                    fileLog("$name 带 OWN_DISPLAY_GROUP 失败——回退基础 flags（主屏断电时该屏会跟着休眠）")
                    vd = createVirtualDisplayAttempt(dm, name, width, height, dpi, surface, baseFlags, "非受信")
                }
            }
            val created = vd
            val id = created?.display?.displayId ?: -1
            fileLog("createVirtualDisplay -> vd=$created id=$id")
            // 读回校验（2026-10-23 荣耀实测）：flag 生效时 Display 层 flags 应带
            // ALWAYS_UNLOCKED（1 << 9）——不带 OWN_DISPLAY_GROUP 时系统会静默剥掉
            // ALWAYS_UNLOCKED（创建成功无异常但读回没有），必须靠读回才能发现。
            if (id >= 0) {
                val realFlags =
                    try {
                        dm.getDisplay(id)?.flags ?: 0
                    } catch (_: Throwable) {
                        0
                    }
                val effective = (realFlags and 0x200) != 0
                fileLog(
                    "ALWAYS_UNLOCKED 读回 display.flags=0x${realFlags.toString(16)} -> " +
                        if (effective) "生效" else "未生效（锁屏仍会影响该屏）",
                )
            }
            if (created == null || id < 0) {
                created?.release()
                Log.w(TAG, "createDisplay $name -> null")
                return -1
            }
            // 先设置策略，再订阅死亡；若 owner 已经死亡，登记失败会释放新屏。
            if (trusted) applyImePolicyLocal(id)
            val linkDeath: DisplayDeathLink? =
                owner?.let { binder ->
                    { onDeath ->
                        val recipient =
                            IBinder.DeathRecipient {
                                runCatching(onDeath).onFailure { Log.w(TAG, "releaseDisplay id=$id after owner death", it) }
                            }
                        binder.linkToDeath(recipient, 0)
                        val unlink: () -> Unit = { binder.unlinkToDeath(recipient, 0) }
                        unlink
                    }
                }
            virtualDisplays.register(id, created, linkDeath)
            Log.i(TAG, "createDisplay $name id=$id size=${width}x$height@$dpi")
            id
        } catch (t: Throwable) {
            fileLog("createDisplay $name failed: $t")
            Log.w(TAG, "createDisplay $name failed: $t")
            -1
        }
    }

    override fun resizeDisplay(
        displayId: Int,
        width: Int,
        height: Int,
        dpi: Int,
    ): Boolean {
        val vd = virtualDisplays.get(displayId) ?: return false
        return try {
            vd.resize(width, height, dpi)
            Log.i(TAG, "resizeDisplay id=$displayId -> ${width}x$height@$dpi")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "resizeDisplay $displayId failed: $t")
            false
        }
    }

    override fun setDisplaySurface(
        displayId: Int,
        surface: Surface?,
    ): Boolean {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return false
        val vd = virtualDisplays.get(displayId, ownedOnly = true) ?: return false
        return try {
            vd.setSurface(surface)
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "setDisplaySurface $displayId failed", e)
            false
        }
    }

    override fun releaseDisplay(displayId: Int): Boolean {
        return try {
            if (!virtualDisplays.release(displayId)) {
                // 旧版本 UserService 进程持有的屏仍只能由其创建进程释放。
                fileLog("releaseDisplay id=$displayId -> 非本进程持有（跨进程无法释放）")
                return false
            }
            Log.i(TAG, "releaseDisplay id=$displayId")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "releaseDisplay $displayId failed: $t")
            false
        }
    }

    /** 创建一次虚拟屏；失败（含 SecurityException / ROM 静默返回 null）返回 null 并留痕。 */
    private fun createVirtualDisplayAttempt(
        dm: android.hardware.display.DisplayManager,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int,
        label: String,
    ): android.hardware.display.VirtualDisplay? =
        try {
            fileLog("createDisplay($name) $label flags=0x${flags.toString(16)}")
            dm.createVirtualDisplay(name, width, height, dpi, surface, flags, null, null)
        } catch (t: Throwable) {
            fileLog("createDisplay($name) $label 异常：$t")
            null
        }

    // ---- 物理主屏电源（真息屏；系统保持唤醒） ----

    /**
     * 对**物理主屏**做硬件级断电/点亮（同 scrcpy `-S/--turn-screen-off`）：
     * 不按电源键（那会锁屏），而是直接调 SurfaceFlinger 的 setDisplayPowerMode。
     * 系统仍认为屏幕亮着 → 不锁屏、不进 Doze，虚拟屏继续出帧。
     */
    override fun setPhysicalScreenPower(on: Boolean): Boolean {
        val ok = setPanelPower(on)
        if (ok) physicalScreenOff = !on
        fileLog("setPhysicalScreenPower($on) ok=$ok")
        return ok
    }

    /**
     * 面板电源统一核心（两套实现的合并点，2026-10-24）：
     * token 三路枚举按「实测通过率」排序（任何 ROM 只要有一路可用就能工作）；
     * 断电/点亮统一走 SurfaceControl.setDisplayPowerMode 反射。
     */
    private fun setPanelPower(on: Boolean): Boolean {
        val token =
            physicalDisplayToken() ?: run {
                fileLog("setPanelPower($on) 失败：各入口都拿不到内置屏 token")
                return false
            }
        val mode = if (on) POWER_MODE_NORMAL else POWER_MODE_OFF
        return try {
            Class
                .forName("android.view.SurfaceControl")
                .getMethod("setDisplayPowerMode", IBinder::class.java, Integer.TYPE)
                .invoke(null, token, mode)
            true
        } catch (t: Throwable) {
            fileLog("setPanelPower($on) 失败：$t")
            false
        }
    }

    /**
     * 物理主屏 token，三路按序回退（不同 ROM 删改面不同，全试最稳）：
     * ① SurfaceControl.getInternalDisplayToken——荣耀 A17（SDK 37）实测唯一可用，
     *    放首位（MagicOS 保留了这条「更老」API）；
     * ② DisplayControl 类加载器——SDK 34+ 的正统入口（scrcpy 同款：services.jar 里的
     *    类要 ClassLoaderFactory + android_servers JNI 才可见）；
     * ③ SurfaceControl.getPhysicalDisplayIds/getPhysicalDisplayToken——Android 11~14 旧入口。
     * 首个物理屏 id 即内置屏（AOSP 约定数组首元素为默认屏）。
     */
    // BlockedPrivateApi/DEPRECATION：本方法刻意走隐藏/废弃 API（UserService 跑在 shell
    // 域不受应用层 hidden API 强制约束；三路回退的运行时行为已真机实证）。
    @android.annotation.SuppressLint("BlockedPrivateApi")
    @Suppress("DEPRECATION")
    private fun physicalDisplayToken(): IBinder? {
        // ① getInternalDisplayToken（部分 ROM 的 SurfaceControl 仍保留）
        runCatching {
            val sc = SurfaceControl::class.java
            (sc.getDeclaredMethod("getInternalDisplayToken").invoke(null) as? IBinder)?.let {
                fileLog("token via getInternalDisplayToken")
                return it
            }
        }.onFailure { fileLog("getInternalDisplayToken 入口失败：${it.message}") }
        // ② DisplayControl（新系统：方法已从 SurfaceControl 迁出）
        displayControlClass?.let { cls ->
            runCatching {
                val ids = cls.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
                val id = ids.firstOrNull() ?: return@runCatching
                (cls.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType!!).invoke(null, id) as? IBinder)?.let {
                    fileLog("token via DisplayControl id=$id")
                    return it
                }
            }.onFailure { fileLog("DisplayControl token 入口失败：${it.message}") }
        }
        // ③ getPhysicalDisplayIds/getPhysicalDisplayToken（Android 11~14）
        runCatching {
            val sc = SurfaceControl::class.java
            val ids = sc.getDeclaredMethod("getPhysicalDisplayIds").invoke(null) as LongArray
            val id = ids.firstOrNull() ?: return@runCatching
            (sc.getDeclaredMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType).invoke(null, id) as? IBinder)?.let {
                fileLog("token via SurfaceControl.getPhysicalDisplayToken id=$id")
                return it
            }
        }.onFailure { fileLog("getPhysicalDisplayToken 入口失败：${it.message}") }
        return null
    }

    /** DisplayControl 类加载器（真息屏用）：只运行在 Shizuku UserService（shell uid）里。 */
    private val displayControlClass: Class<*>? by lazy {
        try {
            val factory = Class.forName("com.android.internal.os.ClassLoaderFactory")
            val create =
                factory.getDeclaredMethod(
                    "createClassLoader",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    ClassLoader::class.java,
                    Integer.TYPE,
                    java.lang.Boolean.TYPE,
                    String::class.java,
                )
            val classpath = System.getenv("SYSTEMSERVERCLASSPATH")
            if (classpath.isNullOrEmpty()) {
                fileLog("SYSTEMSERVERCLASSPATH 为空——无法加载 DisplayControl")
                return@lazy null
            }
            val loader =
                create.invoke(
                    null,
                    classpath,
                    null,
                    null,
                    ClassLoader.getSystemClassLoader(),
                    0,
                    true,
                    null,
                ) as ClassLoader
            val cls = loader.loadClass("com.android.server.display.DisplayControl")
            // 静态 JNI 方法在 libandroid_servers.so 里注册；必须加载进这个 ClassLoader
            registerAndroidServersLibrary(cls)
            fileLog("DisplayControl 已就绪")
            cls
        } catch (t: Throwable) {
            fileLog("DisplayControl 加载失败（SDK ${Build.VERSION.SDK_INT}）：$t")
            null
        }
    }

    /**
     * 把 libandroid_servers.so 的 JNI 注册进 [cls] 所在的 ClassLoader（scrcpy 同款路径）。
     *
     * 本类只运行在 Shizuku UserService（shell uid 2000 的 app_process），不受应用进程的
     * hidden-API 限制；lint 的 BlockedPrivateApi 按 targetSdk 应用进程判定，故此处豁免。
     */
    @SuppressLint("BlockedPrivateApi")
    private fun registerAndroidServersLibrary(cls: Class<*>) {
        val loadLibrary0 =
            Runtime::class.java.getDeclaredMethod("loadLibrary0", Class::class.java, String::class.java)
        loadLibrary0.isAccessible = true
        loadLibrary0.invoke(Runtime.getRuntime(), cls, "android_servers")
    }

    override fun ping(): Boolean = injector != null

    override fun setScreenPower(on: Boolean): Boolean {
        val ok = setPanelPower(on)
        fileLog("setScreenPower($on) ok=$ok")
        return ok
    }

    override fun diag(): String =
        "injector=" + (injector?.let { "${it.receiver.javaClass.name} ${it.method}" } ?: "null") +
            " setDisplayId=${setDisplayIdMethod != null}"

    override fun pid(): Int = android.os.Process.myPid()

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "MissingPermission")
    override fun getBluetoothProfilePolicy(
        address: String,
        profile: Int,
    ): Int {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return BT_POLICY_PERMISSION_DENIED
        val identity = Binder.clearCallingIdentity()
        return try {
            withBluetoothProfileProxy(profile, address) { proxy, device ->
                val method = proxy.javaClass.getMethod("getConnectionPolicy", android.bluetooth.BluetoothDevice::class.java)
                (method.invoke(proxy, device) as? Int) ?: BT_POLICY_UNAVAILABLE
            }
        } catch (error: Throwable) {
            classifyBluetoothPolicyError(error)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "MissingPermission")
    override fun setBluetoothProfilePolicy(
        address: String,
        profile: Int,
        policy: Int,
    ): Int {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return BT_POLICY_PERMISSION_DENIED
        val identity = Binder.clearCallingIdentity()
        return try {
            withBluetoothProfileProxy(profile, address) { proxy, device ->
                val method =
                    proxy.javaClass.getMethod(
                        "setConnectionPolicy",
                        android.bluetooth.BluetoothDevice::class.java,
                        Int::class.javaPrimitiveType,
                    )
                val ok = method.invoke(proxy, device, policy) as? Boolean
                if (ok == true) BT_POLICY_OK else BT_POLICY_UNAVAILABLE
            }
        } catch (error: Throwable) {
            classifyBluetoothPolicyError(error)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "MissingPermission")
    override fun connectTemporaryWifi(
        ssid: String,
        passphrase: String,
        securityType: Int,
        channel: Int,
    ): String {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return TemporaryWifiProtocol.encodeDenied()
        val identity = Binder.clearCallingIdentity()
        return try {
            synchronized(temporaryWifiLock) {
                connectTemporaryWifiLocked(ssid, passphrase, securityType, channel)
            }
        } catch (t: Throwable) {
            fileLog("connectTemporaryWifi failed: ${t.javaClass.simpleName}")
            TemporaryWifiProtocol.encodeUnavailable(t.javaClass.simpleName)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "MissingPermission")
    private fun connectTemporaryWifiLocked(
        ssid: String,
        passphrase: String,
        securityType: Int,
        channel: Int,
    ): String {
        if (ssid.isBlank()) return TemporaryWifiProtocol.encodeUnavailable("invalid_ssid")
        if (securityType != 0 && passphrase.isEmpty()) return TemporaryWifiProtocol.encodeUnavailable("missing_passphrase")
        if (securityType !in setOf(0, 2, 3, 4)) return TemporaryWifiProtocol.encodeUnavailable("unsupported_security")
        val wifiManager =
            shellWifiManager() ?: return TemporaryWifiProtocol.encodeUnavailable("shell_wifi_manager_unavailable")
        val configured =
            readConfiguredNetworks(wifiManager)
                ?: run {
                    fileLog("temporary wifi: getPrivilegedConfiguredNetworks unavailable")
                    return TemporaryWifiProtocol.encodeUnavailable("configured_networks_unavailable")
                }
        val candidates =
            configured.mapIndexed { index, config ->
                ExistingWifiConfigCandidate(
                    slotIndex = index,
                    ssid = readConfigSsid(config),
                    netId = (readFieldValue(config, "networkId") as? Number)?.toInt(),
                    noInternetAccessExpected = readFieldValue(config, "noInternetAccessExpected") as? Boolean ?: false,
                    allowAutojoin = readFieldValue(config, "allowAutojoin") as? Boolean ?: true,
                    fromWifiNetworkSuggestion = readFieldValue(config, "fromWifiNetworkSuggestion") as? Boolean ?: false,
                    fromWifiNetworkSpecifier = readFieldValue(config, "fromWifiNetworkSpecifier") as? Boolean ?: false,
                )
            }
        val decision = TemporaryWifiProtocol.classifyExistingWifiConfigs(ssid, candidates)
        if (decision.ignoredSuggestionBacked > 0 || decision.ignoredSpecifierBacked > 0) {
            fileLog(
                "temporary wifi: ignoring non-user same-SSID config(s) " +
                    "fromSuggestion=${decision.ignoredSuggestionBacked} " +
                    "fromSpecifier=${decision.ignoredSpecifierBacked} (not treated as user-saved)",
            )
        }
        val existing = decision.userSaved
        if (existing != null) {
            val netId = existing.netId
            if (netId == null || netId < 0) {
                fileLog("temporary wifi: existing same-SSID config has invalid netId")
                return TemporaryWifiProtocol.encodeUnavailable("existing_config_invalid")
            }
            val noInternet = existing.noInternetAccessExpected
            val allowAutojoin = existing.allowAutojoin
            fileLog(
                "temporary wifi: existing user-saved config netId=$netId noInternetAccessExpected=$noInternet " +
                    "allowAutojoin=$allowAutojoin (left unchanged, not owned)",
            )
            val existingConfig = configured.getOrNull(existing.slotIndex)
            val connected = connectTemporaryNetwork(wifiManager, netId, existingConfig)
            if (!connected.ok) {
                fileLog("temporary wifi: existing connect failed netId=$netId reason=${connected.reason}")
                return TemporaryWifiProtocol.encodeFailed("connect_${connected.reason}")
            }
            return TemporaryWifiProtocol.encodeExisting(netId, noInternet)
        }
        val config =
            buildTemporaryWifiConfiguration(ssid, passphrase, securityType)
                ?: return TemporaryWifiProtocol.encodeUnavailable("config_build_failed")
        val allowAutojoinFieldSet = writeFieldValue(config, "allowAutojoin", false)
        val noInternetFieldSet = writeFieldValue(config, "noInternetAccessExpected", false)
        val netId =
            addTemporaryNetwork(wifiManager, config)
                ?: return TemporaryWifiProtocol.encodeUnavailable("add_network_failed")
        val allowAutojoinMethodOk = setAllowAutojoin(wifiManager, netId, false)
        if (!allowAutojoinFieldSet && !allowAutojoinMethodOk) {
            fileLog("temporary wifi: allowAutojoin could not be disabled netId=$netId")
            forgetTemporaryNetworkBestEffort(wifiManager, netId)
            return TemporaryWifiProtocol.encodeUnavailable("allow_autojoin_unavailable")
        }
        val connected = connectTemporaryNetwork(wifiManager, netId, config)
        if (!connected.ok) {
            fileLog("temporary wifi: connect failed netId=$netId reason=${connected.reason}")
            forgetTemporaryNetworkBestEffort(wifiManager, netId)
            return TemporaryWifiProtocol.encodeFailed("connect_${connected.reason}")
        }
        // connect 可能触发框架重新读取/规范化配置，成功后再显式关一次自动回连。
        setAllowAutojoin(wifiManager, netId, false)
        fileLog(
            "temporary wifi: created netId=$netId channel=$channel hiddenSSID=true " +
                "noInternetAccessExpected=false(field=$noInternetFieldSet) allowAutojoin=false" +
                "(field=$allowAutojoinFieldSet method=$allowAutojoinMethodOk)",
        )
        return TemporaryWifiProtocol.encodeCreated(netId)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "MissingPermission")
    override fun forgetTemporaryWifi(netId: Int): Int {
        if (Binder.getCallingUid() != context.applicationInfo.uid) return TemporaryWifiProtocol.FORGET_PERMISSION_DENIED
        val identity = Binder.clearCallingIdentity()
        return try {
            synchronized(temporaryWifiLock) {
                if (netId < 0) return TemporaryWifiProtocol.FORGET_UNAVAILABLE
                val wifiManager = shellWifiManager() ?: return TemporaryWifiProtocol.FORGET_UNAVAILABLE
                if (forgetTemporaryNetwork(wifiManager, netId)) {
                    TemporaryWifiProtocol.FORGET_OK
                } else {
                    TemporaryWifiProtocol.FORGET_UNAVAILABLE
                }
            }
        } catch (t: Throwable) {
            fileLog("forgetTemporaryWifi failed: ${t.javaClass.simpleName}")
            TemporaryWifiProtocol.FORGET_UNAVAILABLE
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    @Suppress("DEPRECATION")
    private fun buildTemporaryWifiConfiguration(
        ssid: String,
        passphrase: String,
        securityType: Int,
    ): WifiConfiguration? {
        val keyMgmtName =
            when (securityType) {
                0 -> "NONE"
                2, 3 -> "WPA_PSK"
                4 -> "SAE"
                else -> return null
            }
        val keyMgmtValue =
            runCatching {
                Class
                    .forName("android.net.wifi.WifiConfiguration\$KeyMgmt")
                    .getField(keyMgmtName)
                    .getInt(null)
            }.getOrElse { fallback ->
                // AOSP 公开常量的稳定兜底值；反射被 ROM 拦截时仍可尝试连接。
                fileLog("temporary wifi: KeyMgmt.$keyMgmtName 反射失败，使用兜底值：${fallback.javaClass.simpleName}")
                when (securityType) {
                    0 -> WifiConfiguration.KeyMgmt.NONE
                    2, 3 -> WifiConfiguration.KeyMgmt.WPA_PSK
                    4 -> WifiConfiguration.KeyMgmt.SAE
                    else -> return null
                }
            }
        return WifiConfiguration().apply {
            SSID = TemporaryWifiProtocol.quoteSsid(ssid)
            hiddenSSID = true
            preSharedKey = if (securityType == 0) null else TemporaryWifiProtocol.quoteSsid(passphrase)
            allowedKeyManagement = BitSet().apply { set(keyMgmtValue) }
            if (securityType != 0) {
                allowedProtocols =
                    BitSet().apply {
                        set(WifiConfiguration.Protocol.RSN)
                        if (securityType != 4) set(WifiConfiguration.Protocol.WPA)
                    }
                allowedPairwiseCiphers =
                    BitSet().apply {
                        set(WifiConfiguration.PairwiseCipher.CCMP)
                        if (securityType != 4) set(WifiConfiguration.PairwiseCipher.TKIP)
                    }
                allowedGroupCiphers =
                    BitSet().apply {
                        set(WifiConfiguration.GroupCipher.CCMP)
                        if (securityType != 4) set(WifiConfiguration.GroupCipher.TKIP)
                    }
            }
            runCatching { setMacRandomizationNone(this) }
            priority = 0
        }
    }

    private fun setMacRandomizationNone(config: WifiConfiguration) {
        val constant =
            runCatching {
                Class
                    .forName("android.net.wifi.WifiConfiguration")
                    .getField("RANDOMIZATION_NONE")
                    .getInt(null)
            }.getOrDefault(0)
        val method =
            methodsNamed(config, "setMacRandomizationSetting")
                .firstOrNull { it.parameterTypes.size == 1 && isIntType(it.parameterTypes[0]) }
        if (method != null) {
            try {
                invokeReflective(config, method, constant)
                return
            } catch (t: Throwable) {
                fileLog("temporary wifi: setMacRandomizationSetting failed: ${t.javaClass.simpleName}")
            }
        }
        if (!writeFieldValue(config, "macRandomizationSetting", constant)) {
            fileLog("temporary wifi: macRandomizationSetting 字段不可用（保持 ROM 默认）")
        }
    }

    private fun shellWifiManager(): android.net.wifi.WifiManager? {
        val shellContext =
            try {
                context.createPackageContext("com.android.shell", 0)
            } catch (t: Throwable) {
                fileLog("temporary wifi: createPackageContext(com.android.shell) failed: ${t.javaClass.simpleName}")
                return null
            }
        return runCatching {
            shellContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        }.getOrNull()
    }

    private fun readConfiguredNetworks(wifiManager: Any): List<Any>? {
        val method =
            methodsNamed(wifiManager, "getPrivilegedConfiguredNetworks")
                .firstOrNull { it.parameterTypes.isEmpty() }
                ?: return null
        val result =
            try {
                invokeReflective(wifiManager, method)
            } catch (t: Throwable) {
                fileLog("temporary wifi: getPrivilegedConfiguredNetworks failed: ${t.javaClass.simpleName}")
                return null
            }
        return when (result) {
            is List<*> -> result.filterNotNull()
            is Array<*> -> result.filterNotNull()
            else -> null
        }
    }

    private fun readConfigSsid(config: Any): String? {
        (readFieldValue(config, "SSID") as? String)?.let { return it }
        readFieldValue(config, "wifiSsid")?.let { value ->
            runCatching { value.toString() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return runCatching { config.javaClass.getMethod("getSSID").invoke(config) as? String }.getOrNull()
    }

    private fun addTemporaryNetwork(
        wifiManager: Any,
        config: WifiConfiguration,
    ): Int? {
        for (method in methodsNamed(wifiManager, "addNetworkPrivileged")) {
            val params = method.parameterTypes
            val args: Array<Any?> =
                when {
                    params.size == 1 -> arrayOf(config)
                    params.size == 2 && isIntType(params[1]) -> arrayOf(config, android.os.Process.myUid())
                    else -> continue
                }
            val result =
                try {
                    invokeReflective(wifiManager, method, *args)
                } catch (t: Throwable) {
                    fileLog("temporary wifi: addNetworkPrivileged(${params.size}) failed: ${t.javaClass.simpleName}")
                    continue
                }
            val netId = parseAddNetworkResult(result)
            if (netId != null && netId >= 0) {
                fileLog("temporary wifi: addNetworkPrivileged ok netId=$netId arity=${params.size}")
                return netId
            }
        }
        val update = methodsNamed(wifiManager, "updateNetwork").firstOrNull { it.parameterTypes.size == 1 } ?: return null
        val updated =
            try {
                invokeReflective(wifiManager, update, config) as? Int
            } catch (t: Throwable) {
                fileLog("temporary wifi: updateNetwork failed: ${t.javaClass.simpleName}")
                null
            }
        if (updated != null && updated >= 0) {
            fileLog("temporary wifi: updateNetwork ok netId=$updated")
            return updated
        }
        return null
    }

    private fun parseAddNetworkResult(result: Any?): Int? {
        if (result == null) return null
        if (result is Number) return result.toInt()
        val status = (readFieldValue(result, "statusCode") as? Number)?.toInt()
        if (status != null && status != 0) {
            fileLog("temporary wifi: addNetworkPrivileged status=$status")
            return null
        }
        return (readFieldValue(result, "networkId") as? Number)?.toInt()
    }

    private fun setAllowAutojoin(
        wifiManager: Any,
        netId: Int,
        allow: Boolean,
    ): Boolean {
        val method =
            methodsNamed(wifiManager, "allowAutojoin").firstOrNull {
                it.parameterTypes.size == 2 &&
                    isIntType(it.parameterTypes[0]) &&
                    isBooleanType(it.parameterTypes[1])
            } ?: return false
        return try {
            val result = invokeReflective(wifiManager, method, netId, allow)
            when (result) {
                is Boolean -> result
                is Number -> result.toInt() != 0
                else -> true
            }
        } catch (t: Throwable) {
            fileLog("temporary wifi: allowAutojoin failed netId=$netId err=${t.javaClass.simpleName}")
            false
        }
    }

    private fun forgetTemporaryNetworkBestEffort(
        wifiManager: Any,
        netId: Int,
    ) {
        if (!forgetTemporaryNetwork(wifiManager, netId)) {
            fileLog("temporary wifi: cleanup after failed connect skipped netId=$netId")
        }
    }

    private fun forgetTemporaryNetwork(
        wifiManager: Any,
        netId: Int,
    ): Boolean {
        val listenerClass = actionListenerClass() ?: return false
        val method =
            methodsNamed(wifiManager, "forget").firstOrNull {
                it.parameterTypes.size == 2 &&
                    isIntType(it.parameterTypes[0]) &&
                    listenerClass.isAssignableFrom(it.parameterTypes[1])
            } ?: return false
        val latch = CountDownLatch(1)
        val success = AtomicBoolean(false)
        val listener =
            newActionListener(
                onSuccess = {
                    success.set(true)
                    latch.countDown()
                },
                onFailure = { latch.countDown() },
            ) ?: return false
        return try {
            invokeReflective(wifiManager, method, netId, listener)
            val completed = latch.await(FORGET_CALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val ok = completed && success.get()
            fileLog("temporary wifi: forget netId=$netId ok=$ok completed=$completed")
            ok
        } catch (t: Throwable) {
            fileLog("temporary wifi: forget netId=$netId err=${t.javaClass.simpleName}")
            false
        }
    }

    private data class ReflectiveConnectResult(
        val ok: Boolean,
        val reason: String,
    )

    private fun connectTemporaryNetwork(
        wifiManager: Any,
        netId: Int,
        config: Any?,
    ): ReflectiveConnectResult {
        val listenerClass = actionListenerClass() ?: return ReflectiveConnectResult(false, "listener_unavailable")
        val candidates =
            methodsNamed(wifiManager, "connect").filter {
                it.parameterTypes.size == 2 && listenerClass.isAssignableFrom(it.parameterTypes[1])
            }
        val intConnect = candidates.firstOrNull { isIntType(it.parameterTypes[0]) }
        val configConnect =
            config?.let { target ->
                candidates.firstOrNull { it.parameterTypes[0].isAssignableFrom(target.javaClass) }
            }
        val selected: Pair<Method, Any> =
            when {
                intConnect != null -> intConnect to netId
                configConnect != null -> configConnect to config!!
                else -> return ReflectiveConnectResult(false, "connect_method_unavailable")
            }
        val latch = CountDownLatch(1)
        val success = AtomicBoolean(false)
        val failureReason = AtomicInteger(-1)
        val listener =
            newActionListener(
                onSuccess = {
                    success.set(true)
                    latch.countDown()
                },
                onFailure = { reason ->
                    failureReason.set(reason)
                    latch.countDown()
                },
            ) ?: return ReflectiveConnectResult(false, "listener_unavailable")
        try {
            invokeReflective(wifiManager, selected.first, selected.second, listener)
        } catch (t: Throwable) {
            fileLog("temporary wifi: connect invoke failed netId=$netId err=${t.javaClass.simpleName}")
            return ReflectiveConnectResult(false, "connect_invoke_failed")
        }
        val completed =
            try {
                latch.await(CONNECT_CALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        return when {
            completed && success.get() -> ReflectiveConnectResult(true, "success")
            completed -> ReflectiveConnectResult(false, "rejected_${failureReason.get()}")
            else -> {
                fileLog("temporary wifi: connect pending netId=$netId")
                ReflectiveConnectResult(true, "pending")
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun actionListenerClass(): Class<*>? = runCatching { Class.forName("android.net.wifi.WifiManager\$ActionListener") }.getOrNull()

    private fun newActionListener(
        onSuccess: () -> Unit,
        onFailure: (Int) -> Unit,
    ): Any? {
        val iface = actionListenerClass() ?: return null
        val handler =
            java.lang.reflect.InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onSuccess" -> {
                        onSuccess()
                        null
                    }

                    "onFailure" -> {
                        onFailure((args?.firstOrNull() as? Number)?.toInt() ?: -1)
                        null
                    }

                    "toString" -> "mcarplay-wifi-action-listener"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> null
                }
            }
        val loader = iface.classLoader ?: CarInputServiceImpl::class.java.classLoader
        return runCatching {
            Proxy.newProxyInstance(loader, arrayOf(iface), handler)
        }.onFailure { fileLog("temporary wifi: ActionListener proxy failed: ${it.javaClass.simpleName}") }.getOrNull()
    }

    private fun methodsNamed(
        receiver: Any,
        name: String,
    ): List<Method> {
        val cls = receiver.javaClass
        val seen = LinkedHashMap<String, Method>()
        val publicMethods = runCatching { cls.methods.toList() }.getOrElse { emptyList() }
        val declaredMethods = runCatching { cls.declaredMethods.toList() }.getOrElse { emptyList() }
        (publicMethods + declaredMethods).forEach { method ->
            if (method.name == name) {
                seen.putIfAbsent(method.toString(), method)
            }
        }
        return seen.values.toList()
    }

    private fun invokeReflective(
        receiver: Any,
        method: Method,
        vararg args: Any?,
    ): Any? {
        runCatching { method.isAccessible = true }
        return method.invoke(receiver, *args)
    }

    private fun readFieldValue(
        instance: Any,
        name: String,
    ): Any? {
        var cls: Class<*>? = instance.javaClass
        while (cls != null) {
            val field = runCatching { cls.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                return runCatching {
                    field.isAccessible = true
                    field.get(instance)
                }.getOrNull()
            }
            cls = cls.superclass
        }
        return null
    }

    private fun writeFieldValue(
        instance: Any,
        name: String,
        value: Any,
    ): Boolean {
        var cls: Class<*>? = instance.javaClass
        while (cls != null) {
            val field = runCatching { cls.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                return runCatching {
                    field.isAccessible = true
                    field.set(instance, value)
                }.isSuccess
            }
            cls = cls.superclass
        }
        return false
    }

    private fun isIntType(type: Class<*>): Boolean = type == Integer.TYPE || type == Integer::class.java

    private fun isBooleanType(type: Class<*>): Boolean = type == java.lang.Boolean.TYPE || type == java.lang.Boolean::class.java

    @SuppressLint("MissingPermission")
    private fun withBluetoothProfileProxy(
        profile: Int,
        address: String = "",
        block: (android.bluetooth.BluetoothProfile, android.bluetooth.BluetoothDevice) -> Int,
    ): Int {
        if (profile != android.bluetooth.BluetoothProfile.HEADSET &&
            profile != android.bluetooth.BluetoothProfile.A2DP
        ) {
            return BT_POLICY_UNAVAILABLE
        }
        val managerAdapter =
            runCatching {
                (context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter
            }.getOrNull()

        @Suppress("DEPRECATION")
        val adapter =
            managerAdapter ?: runCatching { android.bluetooth.BluetoothAdapter.getDefaultAdapter() }.getOrNull()
                ?: return BT_POLICY_UNAVAILABLE
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return BT_POLICY_UNAVAILABLE
        val latch = java.util.concurrent.CountDownLatch(1)
        val proxyRef =
            java.util.concurrent.atomic
                .AtomicReference<android.bluetooth.BluetoothProfile?>(null)
        val ok =
            adapter.getProfileProxy(
                context,
                object : android.bluetooth.BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(
                        p: Int,
                        service: android.bluetooth.BluetoothProfile,
                    ) {
                        proxyRef.set(service)
                        latch.countDown()
                    }

                    override fun onServiceDisconnected(p: Int) {
                        latch.countDown()
                    }
                },
                profile,
            )
        if (!ok || !latch.await(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            return BT_POLICY_UNAVAILABLE
        }
        val proxy = proxyRef.get() ?: return BT_POLICY_UNAVAILABLE
        return try {
            block(proxy, device)
        } finally {
            runCatching { adapter.closeProfileProxy(profile, proxy) }
        }
    }

    private fun classifyBluetoothPolicyError(error: Throwable): Int {
        val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
        return if (cause is SecurityException) BT_POLICY_PERMISSION_DENIED else BT_POLICY_UNAVAILABLE
    }

    companion object {
        private const val TAG = "CarInputSvc"
        private const val INJECT_ASYNC = 0
        private const val INJECT_WAIT_FOR_FINISH = 2

        /** 自清巡检周期：重装 APK 后旧进程最迟约 15s 内自行退出（成本仅一次 PM 查询）。 */
        private const val STALE_CHECK_INTERVAL_MS = 15_000L

        /** VIRTUAL_DISPLAY_FLAG_TRUSTED（@hide；AOSP 定义 = 1 << 10 = 0x400）。 */
        private const val FLAG_TRUSTED = 1 shl 10

        /** VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH（@hide；AOSP 定义 = 1 << 6 = 0x40）。 */
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6

        /** VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL（@hide；避免任务迁移到手机主屏）。 */
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8

        /**
         * VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP（@hide；AOSP 定义 = 1 << 11 = 0x800）。
         * 虚拟屏进自己的 DisplayGroup：手机主屏休眠/断电时，它不跟着进入 OFF。
         * 需要 ADD_TRUSTED_DISPLAY（受信屏本来就要）——见 DisplayManagerService 的校验。
         */
        private const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11

        /**
         * VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED（@hide；AOSP 定义 = 1 << 12 = 0x1000）。
         * 锁屏状态下该屏不显示 Keyguard。**另需 ADD_ALWAYS_UNLOCKED_DISPLAY**，
         * 部分 ROM 未授予 shell——createDisplay 里必须能降级重试，否则整块屏创建失败。
         */
        private const val FLAG_ALWAYS_UNLOCKED = 1 shl 12

        /** SurfaceControl 显示电源模式：OFF=硬件断电，NORMAL=正常点亮。 */
        private const val POWER_MODE_OFF = 0
        private const val POWER_MODE_NORMAL = 2

        private const val BT_POLICY_OK = 0
        private const val BT_POLICY_UNAVAILABLE = -1
        private const val BT_POLICY_PERMISSION_DENIED = -2

        private const val CONNECT_CALLBACK_TIMEOUT_MS = 6_000L
        private const val FORGET_CALLBACK_TIMEOUT_MS = 5_000L

        /** SurfaceControl 显示电源模式（@hide；AOSP 定义 OFF=0 / NORMAL=2，反射失败时兜底用）。 */
    }
}
