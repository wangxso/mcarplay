package com.mcarplay.app.bridge

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.mcarplay.app.BuildConfig
import com.mcarplay.app.SessionController
import com.mcarplay.app.carlife.CarLifeDiagnostics
import com.mcarplay.app.carlife.CarLifeLauncher
import com.mcarplay.app.media.NotificationAccess
import com.mcarplay.app.service.BatteryExemption
import com.mcarplay.app.service.CarPlayService
import com.mcarplay.app.session.SessionSnapshot
import com.mcarplay.app.settings.DisplayPrefs
import com.mcarplay.app.settings.MediaPrefs
import com.mcarplay.app.settings.VideoSource
import com.mcarplay.app.settings.VideoSourcePrefs
import com.mcarplay.app.shizuku.ShizukuGate
import com.mcarplay.app.util.DebugFileLog
import org.json.JSONArray
import org.json.JSONObject

/**
 * 调试命令白名单（**绝不放开任意 shell/反射**——远程通道被劫持时的爆炸半径
 * 限定在这几个动作）。全部走既有公开 API，遵守「UI 线程禁 shell」约定。
 *
 * 远程发起/断开连接时必须「悬浮窗提示 + 自动跳主界面」：用户此刻多半停在
 * 调试设置页（地址输入页），不跳走就看不到连接进度（2026-10-21 用户实测反馈）。
 *
 * 协议 v2 在 `ok/detail` 之外可选返回 `code/data`（均为白名单内的结构化字段）；
 * 旧调用方只读 `ok/detail` 仍然兼容。`get_state` 的文本格式保持不变。
 */
object BridgeCommands {
    const val PROTOCOL_VERSION = 2

    /** reset_test_session 等待优雅断开清理完成的同步上限（调用方在后台线程执行命令）。 */
    private const val RESET_CLEANUP_TIMEOUT_MS = 8_000L

    fun handle(
        context: Context?,
        name: String,
        args: JSONObject,
    ): JSONObject {
        val ctx =
            context?.applicationContext
                ?: return fail("CONTEXT_UNAVAILABLE", "应用上下文未就绪")
        return when (name) {
            "ping" -> JSONObject().put("ok", true).put("detail", "pong ${System.currentTimeMillis()}")

            "get_state" -> {
                val snapshot = SessionController.refreshSessionSnapshot()
                JSONObject()
                    .put("ok", true)
                    .put("detail", snapshot.bridgeStateDetail(SessionController.statusLine()))
            }

            "get_session_snapshot" -> getSessionSnapshot()

            "get_runtime_capabilities" -> getRuntimeCapabilities(ctx)

            "get_permission_state" -> getPermissionState(ctx)

            "get_app_health" -> getAppHealth()

            "ensure_foreground" -> ensureForeground(ctx)

            "reset_test_session" -> resetTestSession(ctx)

            "set_test_config" -> setTestConfig(ctx, args)

            "get_bluetooth_diagnostics" ->
                JSONObject()
                    .put("ok", true)
                    .put("detail", SessionController.bluetoothDiagnosticSummary())

            "get_carlife_diagnostics" ->
                JSONObject()
                    .put("ok", true)
                    .put("detail", CarLifeDiagnostics.reportSummary())

            "export_carwith_system_logs" -> {
                val result = CarWithSystemLogExporter.export(ctx)
                // Only the local file status leaves the phone; system log content is shared by the user.
                JSONObject().put("ok", result.ok).put("detail", result.detail)
            }

            "start_connection" -> startConnection(ctx, args)

            "stop_connection" -> {
                SessionController.disconnect(ctx)
                BridgeOverlay.show(ctx, "开发者已断开车机连接")
                JSONObject().put("ok", true).put("detail", "已断开")
            }
            else -> fail("UNKNOWN_COMMAND", "未知命令：$name")
        }
    }

    private fun getSessionSnapshot(): JSONObject {
        val snapshot = SessionController.refreshSessionSnapshot()
        val detail = snapshot.bridgeStateDetail(SessionController.statusLine())
        return JSONObject().put("ok", true).put("detail", detail).put("data", snapshotData(snapshot))
    }

    private fun snapshotData(snapshot: SessionSnapshot): JSONObject {
        val rawSsid = snapshot.lastCarWifiSsid
        val phaseHint =
            snapshot.phaseHint?.let { hint ->
                if (!rawSsid.isNullOrEmpty()) hint.replace(rawSsid, "<car-wifi>") else hint
            }
        return JSONObject()
            .put("phase", snapshot.phase.name)
            .put("phaseHint", phaseHint ?: JSONObject.NULL)
            .put("active", snapshot.active)
            .put("connected", snapshot.connected)
            .put("sessionRunning", snapshot.sessionRunning)
            .put("sessionStarting", snapshot.sessionStarting)
            .put("disconnecting", snapshot.disconnecting)
            .put("videoRunning", snapshot.videoRunning)
            .put("framesSent", snapshot.framesSent)
            .put("audioActive", snapshot.audioActive)
            .put("audioEnabled", snapshot.audioEnabled)
            .put("scalePercent", snapshot.scalePercent)
            .put("targetFps", snapshot.targetFps)
            // SSID 可能暴露位置：只说明是否存在，不外传原文。
            .put("carWifiKnown", !rawSsid.isNullOrEmpty())
            .put("usbMediaBenchConnected", snapshot.usbMediaBenchConnected)
            .put("bluetoothHandoffStarted", snapshot.bluetoothHandoffStarted)
    }

    private fun getRuntimeCapabilities(ctx: Context): JSONObject {
        val data =
            JSONObject()
                .put("bridgeProtocol", PROTOCOL_VERSION)
                .put("packageName", ctx.packageName)
                .put("appVersion", BuildConfig.VERSION_NAME)
                .put("versionCode", BuildConfig.VERSION_CODE)
                .put("androidSdk", Build.VERSION.SDK_INT)
                .put("videoSource", VideoSourcePrefs.get(ctx).id)
                .put("carWithAvailable", CarLifeLauncher.isAvailable(ctx))
                .put("carWithBackgroundStartAllowed", nullable(CarLifeLauncher.backgroundStartAllowed(ctx)))
                .put("shizukuState", ShizukuGate.state(ctx).name)
                .put("overlayAllowed", Settings.canDrawOverlays(ctx))
                .put("notificationListenerGranted", NotificationAccess.isGrantedInSettings(ctx))
                .put("batteryExemption", nullable(BatteryExemption.isExempt(ctx)))
        return JSONObject().put("ok", true).put("detail", "运行时能力已读取").put("data", data)
    }

    private fun getPermissionState(ctx: Context): JSONObject {
        val bluetoothConnect = permissionValue(ctx, Manifest.permission.BLUETOOTH_CONNECT)
        val fineLocation = permissionValue(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
        val recordAudio = permissionValue(ctx, Manifest.permission.RECORD_AUDIO)
        val overlay = Settings.canDrawOverlays(ctx)
        val data =
            JSONObject()
                .put("bluetoothConnect", bluetoothConnect)
                .put("fineLocation", fineLocation)
                .put("recordAudio", recordAudio)
                .put("overlay", overlay)
                .put("notificationListener", NotificationAccess.isGrantedInSettings(ctx))
                .put("batteryExemption", nullable(BatteryExemption.isExempt(ctx)))
                .put("shizukuState", ShizukuGate.state(ctx).name)
                .put("mediaProjection", CarPlayService.mediaProjection != null)
        val criticalReady = bluetoothConnect == "granted" && overlay
        return JSONObject()
            .put("ok", true)
            .put("detail", if (criticalReady) "关键权限已就绪" else "存在未就绪的关键权限")
            .put("data", data)
    }

    private fun getAppHealth(): JSONObject {
        val snapshot = SessionController.refreshSessionSnapshot()
        val logSeq = DebugFileLog.lastSeq
        val uptimeMs = (SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis()).coerceAtLeast(0L)
        val data =
            JSONObject()
                .put("bridgeProtocol", PROTOCOL_VERSION)
                .put("logSeq", logSeq)
                .put("processUptimeMs", uptimeMs)
                .put("sessionActive", snapshot.active)
                .put("sessionRunning", snapshot.sessionRunning)
        return JSONObject()
            .put("ok", true)
            .put("detail", "日志序号=$logSeq 会话=${if (snapshot.sessionRunning) "运行中" else "停止"}")
            .put("data", data)
    }

    /**
     * 测试会话重置：优雅断开并等待清理完成，清掉本次会话的临时音频请求；不触碰配对码、
     * 设备身份（BridgePrefs）或用户配置。超时或仍未回到空闲时返回结构化失败。
     */
    private fun resetTestSession(ctx: Context): JSONObject {
        val before = SessionController.refreshSessionSnapshot()
        SessionController.disconnect(ctx)
        val cleaned = SessionController.awaitDisconnect(RESET_CLEANUP_TIMEOUT_MS)
        SessionController.setAudioEnabledForSession(false)
        val after = SessionController.refreshSessionSnapshot()
        val data =
            JSONObject()
                .put("previousActive", before.active)
                .put("previousDisconnecting", before.disconnecting)
                .put("cleanupComplete", cleaned)
                .put("audioEnabled", after.audioEnabled)
                .put("snapshot", snapshotData(after))
        if (!cleaned) {
            return JSONObject()
                .put("ok", false)
                .put("code", "RESET_TIMEOUT")
                .put("detail", "优雅断开清理超过 ${RESET_CLEANUP_TIMEOUT_MS}ms 未完成")
                .put("data", data)
        }
        if (after.active || after.disconnecting) {
            return JSONObject()
                .put("ok", false)
                .put("code", "RESET_INCOMPLETE")
                .put("detail", "测试会话仍处于活动或断开中状态")
                .put("data", data)
        }
        return JSONObject().put("ok", true).put("detail", "测试会话已重置").put("data", data)
    }

    /**
     * 类型化白名单测试配置：只接受下列固定 key 与枚举/范围校验，整批校验通过后才写入，
     * 避免任意 SharedPreferences key/value 通过远程桥被修改。会话活动时拒绝修改。
     */
    private fun setTestConfig(
        ctx: Context,
        args: JSONObject,
    ): JSONObject {
        val keys = args.keys().asSequence().toList()
        if (keys.isEmpty()) {
            return fail("INVALID_ARGUMENTS", "至少需要一个测试配置项")
        }
        val allowed = setOf("videoSource", "displayScalePercent", "displayFps", "screenOffOnConnect", "autoPlayOnConnect")
        val unknown = keys.filterNot { it in allowed }
        if (unknown.isNotEmpty()) {
            return fail("UNKNOWN_CONFIG_KEY", "未知测试配置项：${unknown.joinToString(",")}")
        }
        val snapshot = SessionController.refreshSessionSnapshot()
        if (snapshot.active || snapshot.disconnecting) {
            return fail("SESSION_ACTIVE", "请先断开或重置测试会话再修改测试配置")
        }
        var videoSource: VideoSource? = null
        var scalePercent: Int? = null
        var fps: Int? = null
        var screenOff: Boolean? = null
        var autoPlay: Boolean? = null
        for (key in keys) {
            val value = args.opt(key)
            when (key) {
                "videoSource" -> {
                    val id = value as? String
                    val source = VideoSource.entries.firstOrNull { it.id == id }
                    if (source == null) {
                        return invalidConfigValue(key, "必须是 carwith 或 dashboard")
                    }
                    videoSource = source
                }
                "displayScalePercent" -> {
                    val percent = (value as? Number)?.takeIf { isWholeNumber(it) }?.toInt()
                    if (percent == null ||
                        percent < DisplayPrefs.SCALE_MIN ||
                        percent > DisplayPrefs.SCALE_MAX ||
                        (percent - DisplayPrefs.SCALE_MIN) % DisplayPrefs.SCALE_STEP != 0
                    ) {
                        return invalidConfigValue(
                            key,
                            "必须是 ${DisplayPrefs.SCALE_MIN}..${DisplayPrefs.SCALE_MAX} 且步进 ${DisplayPrefs.SCALE_STEP} 的整数",
                        )
                    }
                    scalePercent = percent
                }
                "displayFps" -> {
                    val candidate = (value as? Number)?.takeIf { isWholeNumber(it) }?.toInt()
                    if (candidate == null || (candidate != 30 && candidate != 60)) {
                        return invalidConfigValue(key, "必须是 30 或 60")
                    }
                    fps = candidate
                }
                "screenOffOnConnect" -> {
                    val enabled = value as? Boolean ?: return invalidConfigValue(key, "必须是布尔值")
                    screenOff = enabled
                }
                "autoPlayOnConnect" -> {
                    val enabled = value as? Boolean ?: return invalidConfigValue(key, "必须是布尔值")
                    autoPlay = enabled
                }
            }
        }
        val previous = currentTestConfig(ctx)
        videoSource?.let { VideoSourcePrefs.set(ctx, it) }
        scalePercent?.let { DisplayPrefs.setScalePercent(ctx, it) }
        fps?.let { DisplayPrefs.setFps(ctx, it) }
        screenOff?.let { DisplayPrefs.setScreenOffOnConnect(ctx, it) }
        autoPlay?.let { MediaPrefs.setAutoPlayOnConnect(ctx, it) }
        val current = currentTestConfig(ctx)
        val changed = JSONArray()
        for (key in keys) {
            val oldValue = previous.opt(key)
            val newValue = current.opt(key)
            if (oldValue != newValue) {
                changed.put(
                    JSONObject()
                        .put("key", key)
                        .put("from", oldValue ?: JSONObject.NULL)
                        .put("to", newValue ?: JSONObject.NULL),
                )
            }
        }
        val summary = keys.joinToString(", ") { "$it=${current.opt(it)}" }
        DebugFileLog.append(ctx, "BRIDGE: set_test_config $summary")
        val data =
            JSONObject()
                .put("changed", changed)
                .put("current", current)
        return JSONObject().put("ok", true).put("detail", "测试配置已更新").put("data", data)
    }

    private fun isWholeNumber(value: Number): Boolean =
        when (value) {
            is Int, is Long, is Short, is Byte -> true
            is Double -> value.isFinite() && value == value.toLong().toDouble()
            is Float -> value.isFinite() && value == value.toLong().toFloat()
            else -> false
        }

    private fun invalidConfigValue(
        key: String,
        expected: String,
    ): JSONObject = fail("INVALID_CONFIG_VALUE", "$key $expected")

    private fun currentTestConfig(ctx: Context): JSONObject =
        JSONObject()
            .put("videoSource", VideoSourcePrefs.get(ctx).id)
            .put("displayScalePercent", DisplayPrefs.scalePercent(ctx))
            .put("displayFps", DisplayPrefs.fps(ctx))
            .put("screenOffOnConnect", DisplayPrefs.screenOffOnConnect(ctx))
            .put("autoPlayOnConnect", MediaPrefs.autoPlayOnConnect(ctx))

    private fun ensureForeground(ctx: Context): JSONObject {
        val requested = openMainUi(ctx)
        return if (requested) {
            JSONObject()
                .put("ok", true)
                .put("detail", "已请求将主界面带到前台")
                .put("data", JSONObject().put("requested", true))
        } else {
            fail("FOREGROUND_REQUEST_FAILED", "无法拉起主界面（检查后台弹出界面权限或主界面是否被禁用）")
        }
    }

    private fun startConnection(
        ctx: Context,
        args: JSONObject,
    ): JSONObject {
        val audio = args.optBoolean("audio", false)
        val usesCarWith = VideoSourcePrefs.get(ctx) == VideoSource.CAR_WITH
        if (usesCarWith && !CarLifeLauncher.isAvailable(ctx)) {
            return fail("CARWITH_UNAVAILABLE", "CarWith/CarLife 组件不可用")
        }
        if (!usesCarWith) {
            val shizukuState = ShizukuGate.state(ctx)
            if (shizukuState != ShizukuGate.State.READY) {
                return fail("SHIZUKU_NOT_READY", "Shizuku 未就绪（${shizukuState.name}）")
            }
        }
        if (permissionValue(ctx, Manifest.permission.BLUETOOTH_CONNECT) != "granted") {
            return fail("BLUETOOTH_PERMISSION_DENIED", "缺少 BLUETOOTH_CONNECT 权限")
        }
        if (audio && !usesCarWith && CarPlayService.mediaProjection == null) {
            return fail("AUDIO_PROJECTION_REQUIRED", "非 CarWith 模式开启声音需要先授权屏幕录制（MediaProjection）")
        }
        SessionController.ensure(ctx)
        SessionController.setAudioEnabledForSession(audio)
        // 声音只剩一个模式：通路协商（AAC-LC 优先，不行自动退 PCM）在会话内自动完成，
        // 不再有「兼容档」这种人工分支。
        SessionController.setAudioPreferCompat(false)
        val started = SessionController.startConnection(ctx)
        if (!started) {
            return fail("START_REJECTED", "连接启动被拒绝（检查前置条件或上一轮会话清理）")
        }
        BridgeOverlay.show(ctx, "开发者发起连接——正在进入主界面，进度见英雄卡")
        val foregroundRequested = openMainUi(ctx)
        return JSONObject()
            .put("ok", true)
            .put("detail", "已发起连接（已跳转主界面）")
            .put(
                "data",
                JSONObject()
                    .put("audio", audio)
                    .put("videoSource", if (usesCarWith) "carwith" else "dashboard")
                    .put("foregroundRequested", foregroundRequested),
            )
    }

    private fun permissionValue(
        ctx: Context,
        permission: String,
    ): String = if (ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) "granted" else "denied"

    private fun nullable(value: Boolean?): Any = value ?: JSONObject.NULL

    /** 把主界面带到前台（用户可能在调试设置页，看不到连接进度）。
     *  后台启动 Activity 的限制对本应用豁免：悬浮窗权限（SYSTEM_ALERT_WINDOW）
     *  持有者不受后台启动限制，而调试包必然申请该权限。 */
    private fun openMainUi(ctx: Context): Boolean =
        runCatching {
            val intent =
                Intent()
                    .setClassName(ctx.packageName, "com.mcarplay.app.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)

    private fun fail(detail: String): JSONObject = JSONObject().put("ok", false).put("detail", detail)

    private fun fail(
        code: String,
        detail: String,
    ): JSONObject = JSONObject().put("ok", false).put("code", code).put("detail", detail)
}
