package com.mcarplay.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.mcarplay.app.MainActivity
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.audio.SilentProjectionActivity
import com.mcarplay.app.bt.AutoConnectPrefs
import com.mcarplay.app.bt.AutoConnectRequests
import com.mcarplay.app.bt.AutoReconnectGuard
import com.mcarplay.app.bt.TargetDevicePrefs
import com.mcarplay.app.carlife.CarLifeDiagnostics
import com.mcarplay.app.carlife.CarLifeDiagnosticsHost
import com.mcarplay.app.carlife.CarLifeLauncher
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.diagnostics.AutoConnectTraceResult
import com.mcarplay.app.diagnostics.AutoConnectTraceStage
import com.mcarplay.app.diagnostics.ConnectionDiagnostics
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.i18n.AppLanguage
import com.mcarplay.app.settings.VideoSource
import com.mcarplay.app.settings.VideoSourcePrefs
import com.mcarplay.app.shizuku.ShizukuGate
import com.mcarplay.app.util.Bg
import com.mcarplay.app.util.DebugFileLog
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 前台保活服务：连接建立期间以 connectedDevice 类型常驻，
 * 防止 app 退到后台后被系统/MagicOS 省电策略杀死导致断连。
 * 连接逻辑仍运行在 MainActivity 派生的线程里——本服务负责保住进程。
 */
class CarPlayService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionWakeLock: SessionWakeLock? = null

    internal var contextForTest: Context? = null

    private fun effectiveContext(): Context = contextForTest ?: applicationContext ?: this

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 息屏保活：CPU 唤醒锁维持编码/协议线程与 TCP 存活探测的响应。
     * 只在真实熄屏时按需持限时租约（见 [SessionWakeLock]），亮屏/常亮或暗幕保持交互时
     * 由屏幕本身维持 CPU 唤醒；避免 HyperOS MiResMonitor 清理长时后台唤醒锁。
     * Wi‑Fi 低延迟锁不在这里拿：它会让入网所需的扫描失败，见 [StreamingWifiLock]。
     */
    private fun acquireLocks() {
        val controller =
            sessionWakeLock ?: SessionWakeLock(createWakeLockPorts()).also { sessionWakeLock = it }
        controller.start()
    }

    private fun releaseLocks() {
        sessionWakeLock?.stop()
        sessionWakeLock = null
        wakeLock = null
        StreamingWifiLock.release()
    }

    private fun createWakeLockPorts(): SessionWakeLockPorts =
        object : SessionWakeLockPorts {
            override fun isInteractive(): Boolean {
                val ctx = effectiveContext()
                return runCatching {
                    (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
                }.getOrDefault(true)
            }

            override fun acquire(timeoutMs: Long): Boolean {
                val ctx = effectiveContext()
                return runCatching {
                    val power = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
                    val lock =
                        wakeLock
                            ?: power
                                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, SessionWakeLock.WAKE_LOCK_TAG)
                                .apply {
                                    setReferenceCounted(false)
                                }.also { wakeLock = it }
                    lock.acquire(timeoutMs)
                    true
                }.getOrElse { error ->
                    wakeLock = null
                    wakeLockLog("POWER: CPU 唤醒锁获取失败（${error.javaClass.simpleName}）")
                    false
                }
            }

            override fun release() {
                val lock = wakeLock
                wakeLock = null
                runCatching { lock?.release() }
            }

            override fun isHeld(): Boolean = wakeLock?.isHeld == true

            override fun schedule(
                delayMs: Long,
                task: () -> Unit,
            ): () -> Unit {
                val future =
                    wakeLockScheduler.schedule(
                        { runCatching { task() } },
                        delayMs,
                        TimeUnit.MILLISECONDS,
                    )
                return { future.cancel(false) }
            }

            override fun registerScreenStateListener(onScreenStateChanged: () -> Unit): (() -> Unit)? {
                val ctx = effectiveContext()
                val receiver =
                    object : BroadcastReceiver() {
                        override fun onReceive(
                            context: Context?,
                            intent: Intent?,
                        ) {
                            when (intent?.action) {
                                Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON -> onScreenStateChanged()
                            }
                        }
                    }
                val registered =
                    runCatching {
                        ctx.registerReceiver(
                            receiver,
                            IntentFilter().apply {
                                addAction(Intent.ACTION_SCREEN_OFF)
                                addAction(Intent.ACTION_SCREEN_ON)
                            },
                        )
                    }.isSuccess
                if (!registered) return null
                return {
                    runCatching { ctx.unregisterReceiver(receiver) }
                }
            }

            override fun log(message: String) {
                wakeLockLog(message)
            }
        }

    private fun wakeLockLog(message: String) {
        android.util.Log.i("CarPlayService", message)
        val ctx = effectiveContext()
        Bg.run("wake-lock-log") {
            runCatching { DebugFileLog.append(ctx, message) }
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val action = intent?.action
        if (action == ACTION_GRACEFUL_STOP) {
            val active =
                SessionController.isSessionRunning() ||
                    SessionController.hasActiveAirPlaySession() ||
                    SessionController.isDisconnecting()
            fileLog("SVC: 收到优雅停止（GRACEFUL_STOP，active=$active）")
            if (active) {
                SessionController.disconnect(effectiveContext(), DiagnosticCode.USER_STOP)
                SessionController.awaitDisconnect(GRACEFUL_STOP_AWAIT_MS)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // ACL 断开不一定是下车：WinPlay 在网络 iAP 接入后会释放蓝牙。
        // 已启动的 Wi-Fi 视频由媒体通道结束/网络失效负责收尾，不能被蓝牙交接误停。
        if (action == ACTION_AUTO_STOP_SESSION) {
            // 只处理本轮车机的 ACL 断开；另一台已配对车机的蓝牙动作不能收掉当前会话，
            // 也不能把 BT_LINK_CLOSED 记到当前接收端的熔断计数上。
            val stopPeer = intent?.getStringExtra(EXTRA_PEER_ADDRESS)?.takeIf { it.isNotBlank() }
            val sessionSnapshot = SessionController.refreshSessionSnapshot()
            val sessionRunning = sessionSnapshot.sessionRunning
            if (sessionRunning && !SessionController.matchesKnownActivePeer(stopPeer)) {
                fileLog("AUTO: 蓝牙断开的是非本轮车机（$stopPeer）——保留当前会话")
                return START_STICKY
            }
            if (shouldKeepSelfCheckOnAclDisconnect(sessionRunning, CarLifeDiagnostics.isRunning())) {
                fileLog("AUTO: CarWith 自检运行中，忽略蓝牙 ACL 断开")
                return START_STICKY
            }
            if (SessionController.bluetoothDisconnectAction() == ReceiverCompatibility.BluetoothLossAction.KEEP_NETWORK_SESSION) {
                val frames = sessionSnapshot.framesSent
                Bg.run("bt-handoff-log") {
                    SessionController.appendLog(
                        if (sessionSnapshot.bluetoothHandoffStarted) {
                            ">>> AUTO: GS3 蓝牙已交接给 AirPlay TCP——保留网络会话，继续等待 RECORD"
                        } else {
                            "AUTO: 蓝牙已断开，兼容策略保留已接入的网络会话（已发送 $frames 帧）"
                        },
                    )
                }
                return START_STICKY
            }
            if (SessionController.keepWifiHandoffAfterAclLoss(stopPeer)) {
                fileLog("AUTO: 蓝牙 ACL 已断开——继续本轮 Wi-Fi 交接，保留监听")
                return START_STICKY
            }
            if (SessionController.keepBluetoothRetryAfterAclLoss(stopPeer)) {
                fileLog("AUTO: 蓝牙握手阶段 ACL 已断开——保留监听，等待重试")
                return START_STICKY
            }
            fileLog("SVC: 收到「下车自动结束」——收起会话")
            AutoConnectRequests.cancelIfCurrent(stopPeer)
            if (sessionRunning) {
                SessionController.disconnect(applicationContext, DiagnosticCode.BT_LINK_CLOSED)
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (action == ACTION_STOP_DIAGNOSTIC) {
            fileLog("SVC: 收到「停止 CarWith 自检」")
            CarLifeDiagnostics.stop()
            if (!SessionController.refreshSessionSnapshot().sessionRunning) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val autoStart = action == ACTION_AUTO_START_SESSION
        val autoRequestId = if (autoStart) intent?.getLongExtra(EXTRA_AUTO_REQUEST_ID, 0L) ?: 0L else 0L
        val autoPeer =
            if (autoStart) {
                intent?.getStringExtra(EXTRA_PEER_ADDRESS)?.takeIf { it.isNotBlank() }
                    ?: TargetDevicePrefs.get(applicationContext)?.address
            } else {
                null
            }
        var foregroundDeclared = false
        if (autoStart) {
            // startForegroundService 要求 5 秒内进入前台，而且**任何**提前返回前都必须
            // 先声明；否则冷启动时遇到开关关闭/请求作废/冷却会变成
            // "did not then call Service.startForeground" 的系统崩溃。
            if (!declareForeground(autoRequestId)) return START_NOT_STICKY
            foregroundDeclared = true
            ConnectionDiagnostics.autoConnect(
                stage = AutoConnectTraceStage.FOREGROUND_SERVICE,
                result = AutoConnectTraceResult.STARTED,
                requestId = autoRequestId,
            )
            if (!AutoConnectPrefs.enabled(applicationContext)) {
                return rejectAutoStart(startId, autoRequestId, "auto_connect_disabled")
            }
            if (!AutoConnectRequests.isCurrent(autoRequestId, autoPeer)) {
                return rejectAutoStart(startId, autoRequestId, "request_cancelled")
            }
            if (AutoConnectPrefs.isManualStopCoolingDown(applicationContext)) {
                return rejectAutoStart(startId, autoRequestId, "manual_stop_cooldown")
            }
            val block = AutoReconnectGuard.block(applicationContext, autoPeer)
            if (block != null) {
                fileLog(
                    "AUTO: 连续 ${block.failures} 次会话在出画前被车机断开——暂停自动重连 ${block.remainingSeconds} 秒" +
                        "（可在 App 内手动连接）",
                )
                return rejectAutoStart(startId, autoRequestId, "reconnect_circuit_open")
            }
        }
        // 必须显式指定类型为 connectedDevice：
        // 2 参 startForeground 会拾取 manifest 声明的全部类型（含 mediaProjection），
        // 而 Android 14 启动 mediaProjection 类型要求 AppOps PROJECT_MEDIA（用户当次授权才有效）——
        // 重启/授权过期后直接 SecurityException 崩溃（2026-10-09 实测踩坑）。
        // 但**已有投影时**必须继续带上 mediaProjection 类型：否则这次 startForeground
        // 会把类型摘掉，Android 14 会连带停掉投影（自动连接刚拿到的令牌就废了）。
        if (!foregroundDeclared && !declareForeground()) return START_NOT_STICKY
        acquireLocks()
        // 授权结果在（用户刚确认投屏）时：升级前台类型再创建投影（try/catch 兜底不崩）
        if (pendingProjectionResult != null) {
            upgradeToProjection()
            takeProjection()
        } else if (mediaProjection != null) {
            upgradeToProjection()
        }
        // 上车自动连接：进程可能是被 ACL 广播冷启动的，先建会话对象（BT client/server、
        // WiFi 连接器、mDNS 广播器都在 ensureSessionObjects 里），再走与首页按钮相同的流程。
        // 放后台线程：冷启动时 ensure 要读偏好/绑定 UserService，别压在服务主线程上。
        if (autoStart) {
            fileLog("SVC: 收到「上车自动启动」——拉起会话")
            val app = applicationContext
            Bg.run("auto-session-start") {
                fun stillAllowed(): Boolean =
                    AutoConnectPrefs.enabled(app) &&
                        AutoConnectRequests.isCurrent(autoRequestId, autoPeer)

                fun cancelBeforeSession(reason: String) {
                    ConnectionDiagnostics.autoConnect(
                        stage = AutoConnectTraceStage.CANCEL,
                        result = AutoConnectTraceResult.CANCELLED,
                        requestId = autoRequestId,
                        detail = reason,
                    )
                    fileLog("AUTO: 自动启动已取消（$reason）")
                    val sessionSnapshot = SessionController.refreshSessionSnapshot()
                    if ((sessionSnapshot.disconnecting || !sessionSnapshot.sessionRunning) &&
                        !CarLifeDiagnostics.isRunning()
                    ) {
                        stopIdleForeground(startId)
                    }
                }

                if (!stillAllowed()) {
                    cancelBeforeSession("before_session_init")
                    return@run
                }
                if (AutoConnectPrefs.isManualStopCoolingDown(app)) {
                    cancelBeforeSession("manual_stop_cooldown")
                    return@run
                }
                if (VideoSourcePrefs.get(app) == VideoSource.DASHBOARD &&
                    ShizukuGate.state(app) != ShizukuGate.State.READY
                ) {
                    cancelBeforeSession("dashboard_shizuku_unavailable")
                    return@run
                }
                SessionController.ensure(app)
                if (!stillAllowed()) {
                    cancelBeforeSession("during_session_init")
                    return@run
                }
                // 自动连接默认带声音：CarWith 原生音频无需投屏授权；否则先静默领取投屏令牌，
                // 失败退回只推视频。（旧写法 `!isAvailable && …` 在 CarWith 可用时恒为 false，
                // 会覆盖用户刚选的「开启声音」——2026-10-27 WinPlay 实测第二次会话无声。）
                // 但会话已在运行时不得改写本次会话的选择：车主选「仅视频」后，车机蓝牙回连
                // 触发的自动连接曾把 audioEnabledForSession 重新置 true，下一次车机发起的
                // AirPlay 会话又带音频（issue #55）。
                val sessionRunning = SessionController.refreshSessionSnapshot().sessionRunning
                automaticAudioDefault(sessionRunning) {
                    stillAllowed() &&
                        if (VideoSourcePrefs.get(app) == VideoSource.DASHBOARD) {
                            mediaProjection != null
                        } else {
                            CarLifeLauncher.isAvailable(app) || acquireProjectionSilently()
                        }
                }?.let { enabled -> SessionController.setAudioEnabledForSession(enabled) }
                if (!stillAllowed()) {
                    cancelBeforeSession("after_audio_setup")
                    return@run
                }
                ConnectionDiagnostics.autoConnect(
                    stage = AutoConnectTraceStage.SESSION_START,
                    result = AutoConnectTraceResult.REQUESTED,
                    requestId = autoRequestId,
                )
                val stopIfDeferredStartWasAbandoned = {
                    if (!SessionController.isSessionRunning() && !CarLifeDiagnostics.isRunning()) {
                        fileLog("AUTO: 延迟自动启动未建立会话——停止空闲前台服务")
                        stopIdleForeground(startId)
                    }
                }
                val started =
                    SessionController.startConnection(
                        app,
                        automatic = true,
                        automaticPeerAddress = autoPeer,
                        onDeferredStartAbandoned = stopIfDeferredStartWasAbandoned,
                    )
                // 返回 false 表示入口在创建任何会话前就拒绝了；deferred 返回 true，
                // 由上面的回调在重试被取消/超时时收尾，不能在这里立即停止服务，
                // 否则会销毁本轮刚领到的 MediaProjection。
                if (!started && !SessionController.isSessionRunning() && !CarLifeDiagnostics.isRunning()) {
                    fileLog("AUTO: 自动启动未建立会话——停止空闲前台服务")
                    stopIdleForeground(startId)
                }
            }
        } else if (action == ACTION_START_DIAGNOSTIC) {
            fileLog("SVC: 收到「启动 CarWith 自检」")
            if (!CarLifeDiagnostics.start(applicationContext, carLifeDiagnosticsHost) &&
                !SessionController.refreshSessionSnapshot().sessionRunning
            ) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    /**
     * 在判断 cooldown/熔断前进入前台，且吞掉服务类型/权限异常。
     * 失败时 service 不应继续运行，否则系统会在 5 秒后抛
     * `ForegroundServiceDidNotStartInTimeException`。
     */
    private fun declareForeground(autoRequestId: Long? = null): Boolean {
        val fgsTypes =
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                if (mediaProjection != null) {
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    0
                }
        return try {
            androidx.core.app.ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                fgsTypes,
            )
            true
        } catch (error: Exception) {
            fileLog("SVC: 进入前台失败（${error.javaClass.simpleName}: ${error.message}）——停止服务")
            ConnectionDiagnostics.autoConnect(
                stage = AutoConnectTraceStage.FOREGROUND_SERVICE,
                result = AutoConnectTraceResult.FAILED,
                requestId = autoRequestId,
                detail = error.javaClass.simpleName,
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            false
        }
    }

    private fun rejectAutoStart(
        startId: Int,
        requestId: Long,
        reason: String,
    ): Int {
        ConnectionDiagnostics.autoConnect(
            stage = AutoConnectTraceStage.CANCEL,
            result = AutoConnectTraceResult.REJECTED,
            requestId = requestId,
            detail = reason,
        )
        fileLog("AUTO: 忽略服务队列中的自动启动（$reason）")
        val sessionSnapshot = SessionController.refreshSessionSnapshot()
        if ((sessionSnapshot.disconnecting || !sessionSnapshot.sessionRunning) &&
            !CarLifeDiagnostics.isRunning()
        ) {
            stopIdleForeground(startId)
        }
        return START_NOT_STICKY
    }

    /**
     * 只有 [startId] 仍是服务最后一次启动时才移除前台通知。旧 Bg 任务晚到时，
     * [stopSelfResult] 会返回 false；此时不能把更新请求刚建立的前台通知一起摘掉。
     */
    private fun stopIdleForeground(startId: Int) {
        if (stopSelfResult(startId)) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * 自动连接时静默领取 MediaProjection（AudioPlaybackCapture 的授权来源）。
     *
     * Android 14 的顺序硬约束：**先**有授权结果 → **再**把 FGS 类型升级为
     * mediaProjection → 才能调 `getMediaProjection`。这里直接复用
     * [pendingProjectionResult] + [upgradeToProjection] + [takeProjection]，
     * 与手动授权走同一条路径（唯一区别是令牌来自 [SilentProjectionActivity]）。
     *
     * @return 是否拿到实例；false 时自动连接只推视频（不弹窗、不重试）
     */
    private fun acquireProjectionSilently(): Boolean {
        val grant =
            SilentProjectionActivity.request(applicationContext)
                ?: run {
                    fileLog("SVC: 静默投屏令牌获取失败——本次自动连接只推视频")
                    return false
                }
        pendingProjectionResult = grant.resultCode to grant.data
        upgradeToProjection()
        takeProjection()
        val ok = mediaProjection != null
        fileLog(
            if (ok) {
                "SVC: 静默投屏令牌已就绪（自动连接带声音）"
            } else {
                "SVC: 静默投屏令牌无效（getMediaProjection 失败）"
            },
        )
        return ok
    }

    private fun takeProjection() {
        val (code, data) = pendingProjectionResult ?: return
        pendingProjectionResult = null
        try {
            val manager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            val projection = manager.getMediaProjection(code, data)
            // Android 14+：createVirtualDisplay 前必须注册回调（资源管理强制）
            projection?.registerCallback(
                object : android.media.projection.MediaProjection.Callback() {
                    override fun onStop() {
                        if (mediaProjection === projection) mediaProjection = null
                        // 关键诊断：授权丢失会导致音频/镜像不可用（此前只写 logcat，HKS 加密看不到）
                        fileLog("SVC: MediaProjection 被系统停止（onStop）——音频/镜像需重新授权")
                    }
                },
                android.os.Handler(android.os.Looper.getMainLooper()),
            )
            mediaProjection = projection
            if (projection != null) {
                fileLog("SVC: MediaProjection 就绪（投影创建成功）")
            } else {
                fileLog("SVC: getMediaProjection 返回 null（授权结果已失效？）")
            }
        } catch (error: Exception) {
            fileLog("SVC: getMediaProjection 失败 - ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun upgradeToProjection() {
        try {
            androidx.core.app.ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } catch (error: Exception) {
            fileLog("SVC: 升级 mediaProjection FGS 类型失败 - ${error.message}")
        }
    }

    override fun onDestroy() {
        // START_NOT_STICKY lets the system tear down a self-test without a
        // follow-up command. Release its sockets and lease before the process
        // can be recreated and treated as a stale formal session.
        CarLifeDiagnostics.stop()
        if (!SessionController.isDisconnecting() && SessionController.hasActiveAirPlaySession()) {
            fileLog("SVC: onDestroy 时仍有活跃 AirPlay 会话——执行有界优雅断开")
            SessionController.boundedGracefulTeardown()
        }
        releaseLocks()
        // Android 14+：MediaProjection 与前台的 mediaProjection 类型绑定——
        // 保活服务停止（如用户点「断开连接」）时系统会连带停止投影。
        fileLog(
            "SVC: onDestroy（保活服务停止）mediaProjection=" +
                (if (mediaProjection != null) "仍在（即将被系统回收）" else "null"),
        )
        super.onDestroy()
    }

    /** 投影生命周期等关键事件：logcat + 文件双写（HKS 环境下文件是唯一可读通道）。 */
    private fun fileLog(message: String) {
        android.util.Log.i("CarPlayService", message)
        DebugFileLog
            .append(this, message)
    }

    companion object {
        private const val CHANNEL_ID = "carplay_connection"
        private const val NOTIFICATION_ID = 1

        /** 上车自动连接：车机蓝牙 ACL 连上时由 CarBluetoothReceiver 投递。 */
        const val ACTION_AUTO_START_SESSION = "com.mcarplay.app.action.AUTO_START"

        /** 触发自动连接的那台车机的 ACL 地址（熔断按它隔离，默认自动模式也有效）。 */
        const val EXTRA_PEER_ADDRESS = "com.mcarplay.app.extra.AUTO_PEER_ADDRESS"

        /** 自动连接请求号；用户关闭开关或手动操作后，旧的排队 intent 据此作废。 */
        const val EXTRA_AUTO_REQUEST_ID = "com.mcarplay.app.extra.AUTO_REQUEST_ID"

        /** 目标蓝牙 ACL 断开时检查是否自动收摊；Wi-Fi 视频已启动时保留会话。 */
        const val ACTION_AUTO_STOP_SESSION = "com.mcarplay.app.action.AUTO_STOP"

        /** CarWith-only connectivity self-test; keeps the process alive without CarPlay. */
        const val ACTION_START_DIAGNOSTIC = "com.mcarplay.app.action.START_CARLIFE_DIAGNOSTIC"

        const val ACTION_STOP_DIAGNOSTIC = "com.mcarplay.app.action.STOP_CARLIFE_DIAGNOSTIC"

        /** Pre-install / ADB graceful stop entry point: triggers clean disconnect before process replacement. */
        const val ACTION_GRACEFUL_STOP = "com.mcarplay.app.action.GRACEFUL_STOP"

        private const val GRACEFUL_STOP_AWAIT_MS = 800L

        /** 镜像模式：授权后由 MainActivity 写入；服务重声明 FGS 类型后方可创建虚拟屏。 */
        @Volatile
        var mediaProjection: android.media.projection.MediaProjection? = null

        /** 授权结果暂存：由服务在前台类型升级后调用 getMediaProjection（Android 14+ 顺序要求）。 */
        @Volatile
        var pendingProjectionResult: Pair<Int, Intent>? = null

        /** 唤醒锁续期调度（daemon 线程，进程退出不阻塞）。 */
        private val wakeLockScheduler: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "carplay-wake-lock").apply { isDaemon = true }
            }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, CarPlayService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CarPlayService::class.java))
        }

        private val carLifeDiagnosticsHost =
            object : CarLifeDiagnosticsHost {
                override fun isFormalActive(): Boolean = SessionController.isFormalCarLifeActive()

                override fun claimDiagnostic(session: CarLifeSession): Boolean =
                    SessionController.claimCarLifeSession(CarLifeSessionRegistry.Owner.DIAGNOSTIC, session)

                override fun release(session: CarLifeSession): Boolean = SessionController.releaseCarLifeSession(session)

                override fun onSelfTestEnded(appContext: Context) = stopDiagnostic(appContext)

                override fun log(message: String) = SessionController.appendLog(message)
            }

        fun startDiagnostic(context: Context) {
            context.startForegroundService(
                Intent(context, CarPlayService::class.java).setAction(ACTION_START_DIAGNOSTIC),
            )
        }

        fun stopDiagnostic(context: Context) {
            context.startService(
                Intent(context, CarPlayService::class.java).setAction(ACTION_STOP_DIAGNOSTIC),
            )
        }
    }

    private fun buildNotification(): Notification {
        val text = AppLanguage.localized(this)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    text.getString(R.string.notif_channel_connection),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = text.getString(R.string.notif_channel_connection_desc)
                    setShowBadge(false)
                },
            )
        }
        // 点击通知 → 打开 App 主界面（此前缺 setContentIntent，点击无反应）
        val contentIntent =
            android.app.PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        val stopIntent =
            android.app.PendingIntent.getService(
                this,
                0,
                Intent(this, CarPlayService::class.java).setAction(ACTION_GRACEFUL_STOP),
                android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(text.getString(R.string.notif_running_title))
            .setContentText(text.getString(R.string.notif_running_text))
            .setContentIntent(contentIntent)
            .addAction(0, text.getString(R.string.ma_cta_disconnect), stopIntent)
            .setAutoCancel(false)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}

/** ACL 自动收摊只结束 CarPlay 会话；独立运行的 CarWith 自检不能被蓝牙广播收掉。 */
internal fun shouldKeepSelfCheckOnAclDisconnect(
    sessionRunning: Boolean,
    selfCheckRunning: Boolean,
): Boolean = !sessionRunning && selfCheckRunning

/**
 * 自动连接（车机蓝牙 ACL 回连）的音频选择。
 *
 * 返回 null 表示会话已在运行：沿用本次会话已有的选择，既不重新打开声音，也不为默认值
 * 申请投屏授权。否则返回自动连接的默认值（CarWith 可用或能静默领取投屏）。
 *
 * issue #55 车主报告：已选「仅视频」后会话仍在运行，ACL 回连触发的自动连接把
 * `audioEnabledForSession` 重新置为 true，车机随后发起的 AirPlay 会话又带音频并被拆链。
 */
internal fun automaticAudioDefault(
    sessionRunning: Boolean,
    default: () -> Boolean,
): Boolean? = if (sessionRunning) null else default()
