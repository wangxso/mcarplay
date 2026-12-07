package com.mcarplay.app

import android.app.Application
import android.util.Log
import com.mcarplay.app.bt.BtProfilePolicySuppressor
import com.mcarplay.app.bt.BtRootEnhancements
import com.mcarplay.app.bt.DashboardA2dpGuard
import com.mcarplay.app.diagnostics.ConnectionDiagnostics
import com.mcarplay.app.diagnostics.SupportReport
import com.mcarplay.app.i18n.AppLanguage
import com.mcarplay.app.service.WifiLowLatencyForce
import com.mcarplay.app.settings.VideoSourcePrefs
import com.mcarplay.app.util.DebugFileLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 进程级安全网：
 *  1. 进程启动时检测上次是否异常退出（未完成 TEARDOWN），并触发一次性后台恢复；
 *  2. 注册未捕获异常处理器与 `SIGTERM` ShutdownHook：先在有界窗口（~500ms）内向车机发送
 *     `0x4E0D` + `TEARDOWN`，再在 `finally` 中无条件链式回调原默认处理器（绝不吞掉崩溃）。
 */
open class SenderApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 会话日志起点标记：日志文件跨进程累积（2MB 上限），导出默认只取本次启动
        // 之后的部分。必须在这里写（Application 是进程最早入口），晚于任何业务日志
        // 都会让它被算进「历史」。
        DebugFileLog.markSessionStart(this)
        ConnectionDiagnostics.initialize(this)
        SessionController.recoverDirtyExitIfNeeded(this)
        SupportReport.selectedVideoSource = { VideoSourcePrefs.get(it).id }
        // 上次进程被系统杀死时可能没走到 StreamingWifiLock.release()；Shizuku 就绪后恢复。
        WifiLowLatencyForce.restoreAfterCrash(this)
        DashboardA2dpGuard.restoreAfterCrash(this) { DebugFileLog.append(this, it) }
        BtProfilePolicySuppressor.restoreAfterCrash(this) { DebugFileLog.append(this, it) }
        BtRootEnhancements.restoreAfterCrash(this) { DebugFileLog.append(this, it) }
        // 界面语言：未选过时落到默认中文（不跟随系统语言）
        AppLanguage.applyAtStartup(this)
        installGracefulCrashHandler()
        installShutdownHook()
    }

    private fun installGracefulCrashHandler() {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val app = applicationContext ?: this
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(
            GracefulCrashHandler(
                previousHandler = previousHandler,
                onUncaught = { thread, throwable ->
                    ConnectionDiagnostics.uncaught(thread, throwable)
                    Log.e(TAG, "未捕获异常（线程 ${thread.name}）", throwable)
                },
                teardown = {
                    if (SessionController.hasActiveAirPlaySession()) {
                        SessionController.boundedGracefulTeardown(app)
                    }
                },
            ),
        )
    }

    private fun installShutdownHook() {
        if (!shutdownHookInstalled.compareAndSet(false, true)) return
        val app = applicationContext ?: this
        runCatching {
            Runtime.getRuntime().addShutdownHook(
                Thread(
                    {
                        runCatching {
                            if (SessionController.hasActiveAirPlaySession()) {
                                SessionController.boundedGracefulTeardown(app)
                            }
                        }
                    },
                    "carplay-shutdown-teardown",
                ),
            )
        }
    }

    companion object {
        private const val TAG = "CarPlaySender"
        private val crashHandlerInstalled = AtomicBoolean(false)
        private val shutdownHookInstalled = AtomicBoolean(false)
    }
}
