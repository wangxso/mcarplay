package com.mcarplay.app.architecture

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动连接跨越静态广播接收器、前台服务、控制器和设置页，行为难以只靠单个 JVM
 * 单测覆盖。这里钉住四条时序契约；真实冷启动与锁屏点火仍需实车验证。
 */
class AutoConnectLifecycleTest {
    private val receiver =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("bt/CarBluetoothReceiver.kt").readText()).code
    private val service =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("service/CarPlayService.kt").readText()).code
    private val controller =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    private val prefs =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("bt/AutoConnectPrefs.kt").readText()).code
    private val settings =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("settings/DisplayPanelFragment.kt").readText()).code

    @Test
    fun receiverCarriesARequestIdentityAcrossTheAsyncForegroundStart() {
        val body = function(receiver, "onReceive")
        val asyncStart = function(receiver, "startAutoSession")

        assertTrue("广播接收器必须在返回前保留异步完成权", asyncStart.contains("goAsync()"))
        assertTrue("ACL 触发必须生成去重后的请求号", body.contains("AutoConnectRequests.onAclConnected("))
        assertTrue("服务 intent 必须携带请求号", asyncStart.contains("EXTRA_AUTO_REQUEST_ID"))
        assertTrue("补授权与启动服务之间必须复核请求", asyncStart.contains("AutoConnectRequests.isCurrent(requestId, address)"))
    }

    @Test
    fun autoStartDeclaresForegroundBeforeEveryRejectionPath() {
        val body = function(service, "onStartCommand")
        val declareAt = requireIndex(body, "if (!declareForeground(autoRequestId))", "必须先声明前台服务")
        val disabledAt = requireIndex(body, "if (!AutoConnectPrefs.enabled(applicationContext))", "必须检查开关")
        val cancelledAt = requireIndex(body, "if (!AutoConnectRequests.isCurrent(autoRequestId, autoPeer))", "必须检查请求")
        val cooldownAt = requireIndex(body, "AutoConnectPrefs.isManualStopCoolingDown", "必须检查手动断开冷却")

        assertTrue("关闭开关的拒绝必须晚于 startForeground", declareAt < disabledAt)
        assertTrue("请求作废的拒绝必须晚于 startForeground", declareAt < cancelledAt)
        assertTrue("冷却拒绝必须晚于 startForeground", declareAt < cooldownAt)
        assertTrue(
            "拒绝路径必须以本次 startId 收掉前台服务",
            function(service, "rejectAutoStart").contains("stopIdleForeground(startId)"),
        )
        val stopHelper = function(service, "stopIdleForeground")
        assertTrue("只在没有更新启动时才移除前台通知", stopHelper.contains("if (stopSelfResult(startId))"))
        assertTrue("前台通知移除必须受最新 startId 保护", stopHelper.contains("stopForeground(STOP_FOREGROUND_REMOVE)"))
    }

    @Test
    fun queuedAutomaticStartsRequireAStillCurrentRequestAtSessionEntry() {
        val start = function(controller, "startConnection")

        val enabledAt = requireIndex(start, "!AutoConnectPrefs.enabled(context)", "控制器必须复核开关")
        val requestAt = requireIndex(start, "AutoConnectRequests.isActiveForPeer(automaticPeerAddress)", "控制器必须复核请求")
        val teardownAt = requireIndex(start, "teardownCoordination.deferStartIfStopping(", "必须等待旧轮次收尾")

        assertTrue("开关复核必须早于收尾等待", enabledAt < teardownAt)
        assertTrue("请求复核必须早于收尾等待", requestAt < teardownAt)
    }

    @Test
    fun serviceReleasesForegroundWhenAutomaticStartDoesNotReachASession() {
        val body = function(service, "onStartCommand")
        val callbackAt = requireIndex(body, "val stopIfDeferredStartWasAbandoned", "必须提供延迟启动收尾回调")
        val startCallAt = requireIndex(body, "val started =", "必须记录连接控制器结果", callbackAt)
        val cleanupAt = requireIndex(body, "if (!started &&", "拒绝启动时必须清理空闲服务", startCallAt)

        assertTrue("回调必须在 startConnection 之前准备", callbackAt < startCallAt)
        assertTrue("清理必须发生在 startConnection 返回之后", cleanupAt > startCallAt)
        assertTrue(
            "延迟收尾前必须确认没有活动会话",
            body.substring(callbackAt, startCallAt).contains("!SessionController.isSessionRunning()"),
        )
        assertTrue(
            "拒绝启动路径必须移除空闲前台服务",
            requireIndex(body, "stopIdleForeground(startId)", "拒绝启动路径必须清理服务", cleanupAt) > cleanupAt,
        )
        assertTrue(
            "拒绝清理不能停止已有会话或自检",
            body
                .substring(cleanupAt, body.indexOf("stopIdleForeground(startId)", cleanupAt))
                .let { it.contains("!SessionController.isSessionRunning()") && it.contains("!CarLifeDiagnostics.isRunning()") },
        )
    }

    @Test
    fun aclDisconnectCancelsOnlyTheMatchingPendingAutomaticRequest() {
        val body = function(service, "onStartCommand")

        assertTrue(
            "ACL 断开收尾必须取消当前车机的排队请求",
            body.contains("AutoConnectRequests.cancelIfCurrent(stopPeer)"),
        )
    }

    @Test
    fun manualStopAndDisableCancelQueuedAutomaticStartsBeforeReturning() {
        val disconnect = function(controller, "disconnect")
        val cancelAt = requireIndex(disconnect, "AutoConnectRequests.cancelAll()", "手动停必须取消排队请求")
        val earlyReturnAt = requireIndex(disconnect, "if (disconnectCompletion != null) return", "已有收尾时仍要取消")
        assertTrue("取消必须早于可能的提前返回", cancelAt < earlyReturnAt)

        val setEnabled = function(prefs, "setEnabled")
        assertTrue("关闭开关必须取消排队请求", setEnabled.contains("if (!enabled) AutoConnectRequests.cancelAll()"))

        val applyAutoConnect = function(settings, "applyAutoConnect")
        val settingCancelledAt = requireIndex(applyAutoConnect, "SessionController.onAutoConnectDisabled()", "设置页须通知控制器")
        val preferenceAt = requireIndex(applyAutoConnect, "AutoConnectPrefs.setEnabled(ctx, enabled)", "设置页须写偏好")
        assertTrue("先取消请求再写关闭偏好", settingCancelledAt < preferenceAt)
    }

    private fun function(
        source: String,
        name: String,
    ): String {
        val marker = "fun $name("
        val start = requireIndex(source, marker, "找不到函数 $name")
        var parentheses = 0
        var index = source.indexOf('(', start)
        while (index < source.length) {
            when (source[index]) {
                '(' -> parentheses++
                ')' -> {
                    parentheses--
                    if (parentheses == 0) break
                }
            }
            index++
        }
        val open = requireIndex(source, "{", "找不到 $name 函数体", startIndex = index)
        var braces = 0
        var cursor = open
        while (cursor < source.length) {
            when (source[cursor]) {
                '{' -> braces++
                '}' -> {
                    braces--
                    if (braces == 0) return source.substring(start, cursor + 1)
                }
            }
            cursor++
        }
        error("$name 函数体没有闭合")
    }

    private fun requireIndex(
        source: String,
        needle: String,
        message: String,
        startIndex: Int = 0,
    ): Int {
        val index = source.indexOf(needle, startIndex)
        check(index >= 0) { "$message：$needle" }
        return index
    }
}
