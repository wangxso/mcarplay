package com.mcarplay.app.architecture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-D1 源码契约：SessionController 三个收尾入口（disconnect/cancel/start/retire）和真实推流
 * onEnded 的现状结构，由 [KotlinSource] 提取，禁止用全文顺序冒充分支顺序。
 *
 * 这是源码快照断言，不是 JVM 行为测试；真实设备时序仍需台架/实车证据。
 */
class EndAttemptTraceTest {
    private val controllerRaw: String by lazy {
        SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()
    }

    private val controller: String by lazy {
        KotlinSource.scan(controllerRaw).code
    }

    private val videoSenderSource: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("video/VideoSender.kt").readText()).code
    }

    private val disconnectTailSource: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("DisconnectTail.kt").readText()).code
    }

    private val teardownCoordinationSource: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("TeardownCoordination.kt").readText()).code
    }

    private val endNotificationSource: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("video/VideoEndNotification.kt").readText()).code
    }

    private val retirementSource: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("RoundRetirement.kt").readText()).code
    }

    private val videoEndedSource: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("VideoEndedHandling.kt").readText()).code
    }

    private val pipeline: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/StreamPipeline.kt").readText()).code
    }

    private val planFactory: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptScreenPlanFactory.kt").readText()).code
    }

    private val mediaStartup: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptMediaStartup.kt").readText()).code
    }

    private val runner: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptRunner.kt").readText()).code
    }

    private val mainActivity: String by lazy {
        SourceTree.scan("MainActivity.kt").code
    }

    /** 去注释/字符串后的指定函数，包含签名和函数体，避免日志文案或注释里的关键词污染断言。 */
    private fun scFunction(name: String): String = normalize(function(controller, name))

    private fun runnerFunction(name: String): String = normalize(function(runner, name))

    private fun scFunctionLast(name: String): String {
        val marker = "fun $name("
        val at = controller.lastIndexOf(marker)
        assertTrue("找不到函数 $name", at >= 0)
        val open = controller.indexOf('{', at + marker.length)
        check(open >= 0) { "$name 的函数体没有开始" }
        return normalize(balancedFrom(controller, open))
    }

    private fun rawScFunctionLast(name: String): String {
        val marker = "fun $name("
        val at = controller.lastIndexOf(marker)
        assertTrue("找不到函数 $name", at >= 0)
        val open = controller.indexOf('{', at + marker.length)
        check(open >= 0) { "$name 的函数体没有开始" }
        return balancedFrom(controller, open)
    }

    private fun mainFunction(name: String): String {
        val marker = "fun $name("
        val start = requireIndex(mainActivity, marker, "找不到函数 $name")
        val open = requireIndex(mainActivity, "{", start)
        return balancedFrom(mainActivity, open)
    }

    private fun audioTeardownConstructorBlock(): String {
        val start = requireIndex(controller, "private val audioTeardown =", "找不到 AudioTeardown 构造块")
        val constructorAt = requireIndex(controller, "AudioTeardown(", "找不到 AudioTeardown 构造调用")
        val parenOpen = controller.indexOf('(', constructorAt)
        check(parenOpen > start) { "AudioTeardown 参数表没有开始" }
        var parens = 0
        var index = parenOpen
        while (index < controller.length) {
            when (controller[index]) {
                '(' -> parens++
                ')' -> {
                    parens--
                    if (parens == 0) return controller.substring(start, index + 1)
                }
            }
            index++
        }
        error("AudioTeardown 构造块没有闭合")
    }

    private fun constructorCall(
        source: String,
        constructorName: String,
    ): String {
        val start = requireIndex(source, "$constructorName(", "找不到 $constructorName 构造")
        val parenOpen = requireIndex(source, "(", start)
        var parens = 0
        var index = parenOpen
        while (index < source.length) {
            when (source[index]) {
                '(' -> parens++
                ')' -> {
                    parens--
                    if (parens == 0) break
                }
            }
            index++
        }
        check(parens == 0) { "$constructorName 构造调用没有闭合" }
        return normalize(source.substring(start, index + 1))
    }

    private fun tailFunction(name: String): String = normalize(function(disconnectTailSource, name))

    private fun coordinationFunction(name: String): String = normalize(function(teardownCoordinationSource, name))

    private fun retirementFunction(name: String): String = normalize(function(retirementSource, name))

    private fun videoEndedFunction(name: String): String = normalize(function(videoEndedSource, name))

    private fun vsFunction(name: String): String = normalize(function(videoSenderSource, name))

    private fun notificationFunction(name: String): String = normalize(function(endNotificationSource, name))

    private fun normalize(source: String): String = source.replace(Regex("\\s+"), " ")

    private fun function(
        source: String,
        name: String,
    ): String {
        val start = requireIndex(source, "fun $name(", "找不到函数 $name")
        val parenOpen = source.indexOf('(', start)
        check(parenOpen >= 0) { "$name 的参数表没有开始" }
        var parens = 0
        var i = parenOpen
        while (i < source.length) {
            when (source[i]) {
                '(' -> parens++
                ')' -> {
                    parens--
                    if (parens == 0) break
                }
            }
            i++
        }
        check(parens == 0) { "$name 的参数表没有闭合" }
        val open = source.indexOf('{', i)
        check(open > i) { "找不到 $name 的函数体" }
        return balancedFrom(source, open)
    }

    private fun balancedFrom(
        source: String,
        open: Int,
    ): String {
        check(source[open] == '{') { "配平起点不是花括号" }
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
            i++
        }
        error("花括号没有闭合")
    }

    private fun lambdaAfter(
        source: String,
        marker: String,
    ): String {
        val markerAt = requireIndex(source, marker, "找不到标记 $marker")
        val open = source.indexOf('{', markerAt + marker.length)
        check(open >= 0) { "$marker 后没有花括号" }
        return normalize(balancedFrom(source, open))
    }

    private fun lambdaBody(
        source: String,
        parameter: String,
    ): String {
        val markerAt = requireIndex(source, "$parameter = {", "找不到命名参数 $parameter")
        val open = source.indexOf('{', markerAt + parameter.length)
        check(open >= 0) { "$parameter 后没有花括号" }
        return normalize(balancedFrom(source, open))
    }

    /** 函数声明头的指定注解，避免误抓远处注解。 */
    private fun hasAnnotation(
        name: String,
        annotation: String,
    ): Boolean = Regex("@$annotation\\s*\\n\\s*fun $name\\(").containsMatchIn(controller)

    private fun requireIndex(
        source: String,
        needle: String,
        message: String,
    ): Int {
        val at = source.indexOf(needle)
        assertTrue("$message（未找到 $needle）", at >= 0)
        return at
    }

    private fun requireIndex(
        source: String,
        needle: String,
        from: Int,
    ): Int {
        val at = source.indexOf(needle, from)
        check(at >= 0) { "在指定起点后未找到 $needle" }
        return at
    }

    private fun requireOrder(
        source: String,
        first: String,
        second: String,
        message: String,
        from: Int = 0,
    ) {
        val firstAt = source.indexOf(first, from)
        val secondAt = if (firstAt >= 0) source.indexOf(second, firstAt + first.length) else -1
        assertTrue("$message（第一个未找到）", firstAt >= 0)
        assertTrue("$message（第二个未找到）", secondAt >= 0)
        assertTrue(message, firstAt < secondAt)
    }

    /** 在指定作用域内提取带显式类型成员的函数体，避免同名匿名成员或全局首个匹配遮蔽。 */
    private fun memberFunction(
        source: String,
        kind: String,
        name: String,
        scope: String,
    ): String {
        val start = requireIndex(scope, "$kind fun $name(", "找不到成员 $name")
        val open = source.indexOf('{', start)
        check(open >= 0) { "成员 $name 没有函数体" }
        return normalize(balancedFrom(source, open))
    }

    /** 在指定作用域内提取带显式类型成员的属性声明和 getter。 */
    private fun memberProperty(
        source: String,
        kind: String,
        name: String,
        scope: String,
    ): String {
        val start = requireIndex(scope, "$kind $name:", "找不到成员 $name")
        val getterAt = requireIndex(scope, "get()", start)
        val getterOpen = requireIndex(source, "{", getterAt)
        val getterClose = requireIndex(source, "}", getterOpen)
        return normalize(source.substring(start, getterClose + 1))
    }

    /** 提取 `RoundRetirement(...)` 完整构造调用；其尾部用原接收者限定同名叶子。 */
    private fun retirementConstructorCall(): String {
        val start = requireIndex(controller, "RoundRetirement(", "找不到 RoundRetirement 构造")
        val parenOpen = requireIndex(controller, "(", start)
        var parens = 0
        var i = parenOpen
        while (i < controller.length) {
            when (controller[i]) {
                '(' -> parens++
                ')' -> {
                    parens--
                    if (parens == 0) break
                }
            }
            i++
        }
        check(parens == 0) { "RoundRetirement 构造调用没有闭合" }
        return normalize(controller.substring(start, i + 1))
    }

    private fun requireContains(
        source: String,
        needle: String,
        message: String,
    ) {
        assertTrue(message, source.contains(needle))
    }

    private fun requireFirstBefore(
        source: String,
        first: String,
        second: String,
        message: String,
    ) {
        val firstAt = source.indexOf(first)
        val secondAt = source.indexOf(second)
        assertTrue("$message（第一个未找到）", firstAt >= 0)
        assertTrue("$message（第二个未找到）", secondAt >= 0)
        assertTrue(message, firstAt < secondAt)
    }

    private fun assertReplacementRejected(
        label: String,
        original: String,
        replaced: String,
        replacement: String,
        needles: List<String>,
        assertion: (String) -> Unit,
    ) {
        val negative = original.replace(replaced, replacement)
        needles.forEach { needle -> assertTrue("$label 反例应包含 $needle", negative.contains(needle)) }
        runCatching { assertion(negative) }
            .onSuccess { throw AssertionError("$label 反例应被契约断言拒绝") }
    }

    private fun assertContractRejected(
        negative: String,
        needles: List<String>,
        assertion: (String) -> Unit,
    ) {
        needles.forEach { needle -> assertTrue("反例应包含 $needle", negative.contains(needle)) }
        val outcome = runCatching { assertion(negative) }
        assertFalse("反例应被契约断言拒绝: ${needles.joinToString()}", outcome.isSuccess)
    }

    @Test
    fun disconnectEntryAndCaptureContract() {
        assertTrue("disconnect 必须持有控制器锁", hasAnnotation("disconnect", "Synchronized"))
        val body = scFunction("disconnect")
        requireOrder(body, "handoffOwnership.blockNewHandoffs()", "connectCancelled = true", "先关交接入口再置取消标志")
        requireOrder(
            body,
            "connectCancelled = true",
            "val autoAttempt = ConnectionDiagnostics.timeline.snapshot()?.id",
            "取消标志先于 attempt 捕获",
        )
        requireOrder(
            body,
            "val autoAttempt = ConnectionDiagnostics.timeline.snapshot()?.id",
            "if (reason == DiagnosticCode.USER_STOP)",
            "attempt 捕获先于用户停止分支",
        )
        requireOrder(body, "if (reason == DiagnosticCode.USER_STOP)", "userStopGeneration++", "用户停止才递增代际")
        requireOrder(body, "userStopGeneration++", "AutoConnectPrefs.recordManualStop(context)", "代际递增先记手动停止")
        requireOrder(body, "AutoConnectPrefs.recordManualStop(context)", "clearReconnectGuard(context)", "手动停止后清熔断")
        requireOrder(body, "clearReconnectGuard(context)", "if (disconnectCompletion != null) return", "完成去重在用户停止分支后")
        requireContains(body, "if (disconnectCompletion != null) return", "已有收尾任务时直接返回")
        assertTrue(
            "收尾 latch 只能创建一次",
            Regex("val completed = java\\.util\\.concurrent\\.CountDownLatch\\(1\\)").findAll(body).count() == 1,
        )
        requireOrder(
            body,
            "if (disconnectCompletion != null) return",
            "val completed = java.util.concurrent.CountDownLatch(1)",
            "首次收尾才创建 latch",
        )
        requireOrder(body, "val completed = java.util.concurrent.CountDownLatch(1)", "disconnectCompletion = completed", "latch 先发布")
        requireOrder(body, "disconnectCompletion = completed", "val retiringClient = currentClient", "completion 先发布再捕获资源")
        requireOrder(body, "val retiringClient = currentClient", "val retiringWifi = wifiConnector", "捕获 client 后捕获 WiFi")
        requireOrder(body, "val retiringWifi = wifiConnector", "val retiringVideo = videoSender", "捕获 WiFi 后捕获视频")
        requireOrder(body, "val retiringVideo = videoSender", "val hadProjection = CarPlayService.mediaProjection != null", "捕获视频后记录投影状态")
        requireOrder(
            body,
            "val retiringVideo = videoSender",
            "retireSession(closeClient = false, preserveScreenSocket = true)",
            "捕获在 retire 前完成",
        )
        requireOrder(
            body,
            "retireSession(closeClient = false, preserveScreenSocket = true)",
            "BtSessionGate.sessionActive = true",
            "retire 后保持会话静默直到后台",
        )
        requireOrder(body, "BtSessionGate.sessionActive = true", "ui.phase(null)", "会话静默先于同步 UI 收尾")
        requireOrder(body, "ui.phase(null)", "CarPlayService", "UI 收尾先停服务")
        requireOrder(body, "CarPlayService", "boundCarSsid = null", "停服务后清热点")
        requireOrder(body, "boundCarSsid = null", "disconnectTail.enqueue(", "同步收尾后提交后台清理")
        requireContains(body, "retiringClient?.let { RetiringAirPlayClient(it) }", "快照 client 绑定捕获对象")
        requireContains(body, "stopCapturedVideo = { retiringVideo?.stop() }", "快照视频绑定捕获对象")
        requireContains(body, "releaseCapturedWifi = { retiringWifi?.release() }", "快照 WiFi 绑定捕获对象")
        requireContains(body, "completed = completed", "快照 completion 绑定本轮身份")
    }

    @Test
    fun disconnectBackgroundCleanupContract() {
        val background = tailFunction("execute")
        val innerFinally = lambdaAfter(background, "finally")
        requireContains(
            background,
            "if (snapshot.reason == DiagnosticCode.USER_STOP && snapshot.client?.sessionActive == true)",
            "后台协议退出条件",
        )
        requireOrder(
            background,
            "snapshot.client?.sessionActive == true",
            "snapshot.client.stopLikeIphone()",
            "会话活跃才按 iPhone 顺序退出",
        )
        requireOrder(background, "snapshot.client.stopLikeIphone()", "live.withWifiLock", "stopLikeIphone 失败进入 WiFi 锁")
        requireOrder(
            background,
            "live.withWifiLock",
            "snapshot.releaseCapturedWifi()",
            "WiFi fallback 释放先于 teardown",
        )
        requireOrder(background, "snapshot.client?.teardownSession()", "finally", "teardown 分支后进入收尾")
        requireContains(innerFinally, "runCatching { snapshot.stopCapturedVideo() }", "视频清理在 finally")
        requireOrder(
            innerFinally,
            "runCatching { snapshot.stopCapturedVideo() }",
            "runCatching { snapshot.client?.close() }",
            "视频先关再关 client",
        )
        requireOrder(
            innerFinally,
            "runCatching { snapshot.client?.close() }",
            "runCatching { live.detachBt(",
            "client 关闭先于 BT detach",
        )
        requireOrder(innerFinally, "runCatching { live.detachBt(", "runCatching { live.stopBtServer() }", "BT detach 先于 server stop")
        requireOrder(innerFinally, "runCatching { live.stopBtServer() }", "runCatching { live.stopBtClient() }", "server 先停")
        requireOrder(innerFinally, "runCatching { live.stopBtClient() }", "runCatching { live.finishBtDiagnostics() }", "诊断收尾最后")
        requireOrder(
            innerFinally,
            "runCatching { live.finishBtDiagnostics() }",
            "live.withWifiLock",
            "诊断先于 WiFi 清理",
        )
        requireOrder(
            innerFinally,
            "runCatching { live.stopCtrlAdvertiser() }",
            "runCatching { live.stopEndpointBrowser() }",
            "ctrl 先停",
        )
        requireOrder(
            innerFinally,
            "runCatching { live.stopEndpointBrowser() }",
            "runCatching { snapshot.releaseCapturedWifi() }",
            "浏览器后释放捕获 WiFi",
        )
        requireOrder(
            innerFinally,
            "runCatching { snapshot.releaseCapturedWifi() }",
            "runCatching { live.cleanupShellFallback() }",
            "WiFi 捕获释放先于 shell",
        )
        requireOrder(innerFinally, "runCatching { live.cleanupShellFallback() }", "live.completeOuter(snapshot.completed)", "shell 清理先于完成")
        val completeAdapter = lambdaAfter(controller, "override fun completeOuter(completed: java.util.concurrent.CountDownLatch)")
        val completeFunction = coordinationFunction("complete")
        val syncBlock = lambdaAfter(completeFunction, "synchronized(ownerMonitor)")
        val identityBlock = lambdaAfter(syncBlock, "if (state.completion === captured)")
        requireContains(completeAdapter, "teardownCoordination.complete(completed)", "完成端必须接入 TeardownCoordination")
        requireContains(syncBlock, "state.setSessionActive(false)", "锁内先解除会话静默")
        requireOrder(
            syncBlock,
            "state.setSessionActive(false)",
            "if (state.completion === captured)",
            "先解除静默再看完成身份",
        )
        requireContains(identityBlock, "state.allowNewHandoffs()", "身份匹配后开放交接")
        requireContains(identityBlock, "state.completion = null", "身份匹配后清 completion")
        requireOrder(identityBlock, "state.allowNewHandoffs()", "state.completion = null", "仅身份匹配才开放交接并清 completion")
        assertFalse("gate 关闭必须留在完成身份块之前", identityBlock.contains("setSessionActive(false)"))
        assertFalse("countDown 不得在完成身份同步块内", syncBlock.contains("captured.countDown()"))
        requireOrder(completeFunction, "synchronized(ownerMonitor)", "captured.countDown()", "countDown 在完成同步块之后")
        requireContains(completeAdapter, "appendLog(", "countDown 后记录完成日志")
        val deferFunction = coordinationFunction("deferStartIfStopping")
        val stoppingRead = deferFunction.indexOf("val stopping = state.completion ?: return false")
        val generationRead = deferFunction.indexOf("val stopGeneration = state.userStopGeneration")
        val submitCall = deferFunction.indexOf("tasks.submit(")
        assertTrue("defer 必须先读 completion 再读代际", stoppingRead >= 0 && generationRead > stoppingRead && submitCall > generationRead)
        requireContains(deferFunction, "stopping.await(10, TimeUnit.SECONDS)", "真实等待保持 10 秒")
        requireOrder(deferFunction, "stopping.await(10, TimeUnit.SECONDS)", "synchronized(ownerMonitor)", "等待后再取原 monitor")
        requireOrder(deferFunction, "synchronized(ownerMonitor)", "state.userStopGeneration == stopGeneration", "锁内校验代际")
        requireOrder(
            deferFunction,
            "state.userStopGeneration == stopGeneration",
            "retryOriginalEntry()",
            "代际一致才重入原入口",
        )
        val startBody = scFunction("startConnection")
        requireContains(startBody, "teardownCoordination.deferStartIfStopping(", "start 等待必须接入 TeardownCoordination")
        requireContains(
            lambdaBody(startBody, "retryOriginalEntry"),
            "startConnection(",
            "等待端重入原 startConnection",
        )
        requireContains(
            lambdaBody(startBody, "retryOriginalEntry"),
            "onDeferredStartAbandoned = onDeferredStartAbandoned",
            "延迟重试必须保留收尾回调",
        )
        requireContains(
            lambdaBody(startBody, "logTimeout"),
            "appendLog(",
            "超时日志保持在 defer 回调",
        )
        requireOrder(
            startBody,
            "reconnectAttribution.block(peer)",
            "teardownCoordination.deferStartIfStopping(",
            "自动冷却与熔断先于收尾等待",
        )
        requireOrder(startBody, "teardownCoordination.deferStartIfStopping(", "if (waitingForTeardown)", "defer 返回后立即判断等待")
        requireOrder(startBody, "if (waitingForTeardown)", "return", "等待收尾时直接返回")
    }

    @Test
    fun startConnectionDelaysUserStopGeneration() {
        assertTrue("startConnection 必须持有控制器锁", hasAnnotation("startConnection", "Synchronized"))
        val body = scFunction("startConnection")
        requireOrder(
            body,
            "AutoConnectPrefs.isManualStopCoolingDown(context)",
            "reconnectAttribution.block(peer)",
            "自动连接冷却与熔断先于收尾捕获",
        )
        requireOrder(
            body,
            "reconnectAttribution.block(peer)",
            "teardownCoordination.deferStartIfStopping(",
            "熔断检查先于收尾捕获",
        )
        assertFalse("startConnection 两条自动查询必须经 reconnectAttribution seam", body.contains("AutoReconnectGuard.block("))
        requireOrder(
            body,
            "AutoConnectPrefs.clearManualStop(context)",
            "clearReconnectGuard(context)",
            "手动启动先记手动停止清理再清熔断",
        )
        requireOrder(
            body,
            "clearReconnectGuard(context)",
            "TargetDevicePrefs.get(context)?.address",
            "清熔断先于后续选 peer",
        )
        assertFalse("startConnection 不得直接清 AutoReconnectGuard", body.contains("AutoReconnectGuard.clear("))
        assertFalse("SessionController 不得直接清 AutoReconnectGuard", controller.contains("AutoReconnectGuard.clear("))
        requireContains(
            lambdaBody(body, "retryOriginalEntry"),
            "startConnection(",
            "等待任务重入原入口",
        )
        requireContains(
            lambdaBody(body, "logTimeout"),
            "appendLog(",
            "等待任务排队",
        )
    }

    @Test
    fun carPlayEndpointQueriesReconnectAttributionSeam() {
        val body = scFunctionLast("onCarPlayEndpoint")

        requireOrder(body, "reconnectAttribution.block(peerAddress)", "handoffOwnership.beginOrRetain(", "熔断查询先于交接获取")
        requireOrder(
            body,
            "ReceiverDetectionRuntime.isCurrent(endpoint.observation)",
            "reconnectAttribution.block(peerAddress)",
            "过期端点检查先于熔断查询",
        )
        requireOrder(
            body,
            "reconnectAttribution.block(peerAddress)",
            "videoSender?.isRunning == true",
            "熔断查询先于冗余端点检查",
        )
        assertFalse("车机回连查询必须经 reconnectAttribution seam", body.contains("AutoReconnectGuard.block("))
    }

    @Test
    fun heroTickQueriesActiveReconnectThroughFacade() {
        val body = mainFunction("tickHero")

        requireContains(body, "reconnectGuidanceBlock(", "首页引导必须经可测策略")
        requireContains(body, "heroIdle = s == HeroState.IDLE", "引导必须跟随首页状态")
        requireContains(body, "residualPending = pendingResidualDisplays != null", "残留屏提示优先")
        requireContains(body, "startupCheckRunning = startupCheckRunning", "启动检查提示优先")
        requireContains(body, "selectedAddress = selected?.address", "引导必须跟随当前目标接收端")
        requireContains(body, "SessionController.activeReconnectBlock(this, targetAddress)", "首页目标熔断必须经 SC facade")
        requireContains(
            body,
            "reconnectGuidance.visibility = if (reconnectBlock != null) View.VISIBLE else View.GONE",
            "目标熔断必须驱动引导卡可见性",
        )
        assertFalse("MainActivity 不得直接读 AutoReconnectGuard.activeBlock", body.contains("AutoReconnectGuard.activeBlock("))
        assertFalse("MainActivity 不得直接读 AutoReconnectGuard", mainActivity.contains("AutoReconnectGuard."))
    }

    @Test
    fun cancelConnectingOverridesPhaseAfterDisconnect() {
        assertTrue("cancelConnecting 必须持有控制器锁", hasAnnotation("cancelConnecting", "Synchronized"))
        val body = scFunction("cancelConnecting")
        requireOrder(body, "wifiPromptBroker.clear()", "disconnect(context)", "清 broker 先于 disconnect")
        requireOrder(body, "disconnect(context)", "ui.phase(t(R.string.sc_cancelled))", "disconnect 后覆盖取消提示")
    }

    @Test
    fun retireSessionIsRoundScopedAndDoesNotDetachBt() {
        assertFalse("retireSession 不应持有控制器锁", hasAnnotation("retireSession", "Synchronized"))
        val body = scFunction("retireSession")
        requireContains(body, "roundRetirement.retire(closeClient, preserveScreenSocket)", "facade 仅委托 retirement")
        val retireBody = retirementFunction("retire")
        requireOrder(retireBody, "slots.client?.let(actions::beginClient)", "slots.clearRecovery()", "begin 先撤恢复")
        requireOrder(retireBody, "slots.clearRecovery()", "actions.stopAutoPlayWatch()", "恢复先于 watch")
        requireOrder(retireBody, "actions.stopAutoPlayWatch()", "val retiringSender = slots.sender", "watch 先捕获 sender")
        requireOrder(retireBody, "val retiringSender = slots.sender", "slots.sender = null", "先捕获再撤 sender")
        requireOrder(
            retireBody,
            "slots.sender = null",
            "if (preserveScreenSocket)",
            "撤 sender 后再静默或停",
        )
        requireOrder(
            retireBody,
            "if (preserveScreenSocket)",
            "actions.releaseWifiLock()",
            "sender 收口后释放 WiFi",
        )
        requireOrder(retireBody, "actions.releaseWifiLock()", "val context = slots.context", "WiFi 后晚读 Context")
        requireOrder(retireBody, "val context = slots.context", "context?.let(actions::stopScreenMonitor)", "Context 后停锁屏监控")
        requireOrder(retireBody, "context?.let(actions::stopScreenMonitor)", "actions.setDimmerInactive()", "监控后收暗幕")
        requireOrder(retireBody, "actions.setDimmerInactive()", "actions.restorePhoneScreen(false)", "暗幕后恢复物理屏")
        requireOrder(retireBody, "actions.restorePhoneScreen(false)", "val retiringAudio = slots.audio", "屏幕恢复后捕获音频")
        requireOrder(retireBody, "val retiringAudio = slots.audio", "retiringAudio?.let(actions::stopAudio)", "音频捕获后 stop")
        requireOrder(retireBody, "retiringAudio?.let(actions::stopAudio)", "slots.audio = null", "音频 sender 置空")
        requireOrder(retireBody, "slots.audio = null", "val retiringBridge = slots.bridge", "sender 后捕获桥")
        requireOrder(retireBody, "val retiringBridge = slots.bridge", "retiringBridge?.let(actions::stopBridge)", "桥捕获后 stop")
        requireOrder(retireBody, "retiringBridge?.let(actions::stopBridge)", "slots.bridge = null", "桥置空")
        requireOrder(retireBody, "slots.bridge = null", "slots.clearSharedSecret()", "桥后清密钥")
        requireOrder(retireBody, "slots.clearSharedSecret()", "slots.clearAudioHost()", "密钥后清 host")
        requireOrder(retireBody, "slots.clearAudioHost()", "actions.stopFormalCarLife()", "host 后停 CarLife")
        requireOrder(retireBody, "actions.stopFormalCarLife()", "slots.client?.let(slots::markCancelled)", "CarLife 后取消 client")
        requireOrder(retireBody, "slots.client?.let(slots::markCancelled)", "if (closeClient)", "取消后按条件关闭")
        requireOrder(retireBody, "if (closeClient)", "slots.client = null", "关闭后清引用")
        requireOrder(retireBody, "slots.client = null", "slots.setSessionInactive()", "client 清理后解除静默")
        listOf(
            "detachActiveBtSessions",
            "bluetoothServer?.stop()",
            "bluetoothClient?.stop()",
            "cleanupShellFallbackNetwork()",
            "attributeAudioTeardown()",
            "CarPlayService.stop(context)",
            "CountDownLatch",
        ).forEach { needle ->
            assertFalse("retireSession 不应包含 $needle", body.contains(needle) || retireBody.contains(needle))
        }
        assertFalse("retire 不应新增锁", retireBody.contains("synchronized"))
        assertFalse("retire 不应新增 catch", retireBody.contains("catch"))
        assertFalse("retire 不应新增 finally", retireBody.contains("finally"))
        assertFalse("retire 不应新增调度", retireBody.contains("Bg.run"))
        assertFalse("retire 不应新增 BT detach", retireBody.contains("detachActiveBtSessions"))
        listOf(
            "detachActiveBtSessions",
            "bluetoothServer?.stop()",
            "bluetoothClient?.stop()",
            "cleanupShellFallbackNetwork()",
            "attributeAudioTeardown()",
            "CarPlayService.stop(context)",
            "CountDownLatch",
        ).forEach { needle ->
            assertFalse("retireSession 不应包含 $needle", body.contains(needle))
        }
    }

    @Test
    fun screenEndedCallbackFiltersStaleSenderBeforeSideEffects() {
        // Phase 2g-2：发送端工厂迁入 session/StreamPipeline；onEnded 必须把真正结束的 sender 实例传回控制器钩子。
        requireOrder(pipeline, "fun newScreenSender(", "plan.hooks.onEnded(created)", "回调挂在 newScreenSender")
        requireContains(pipeline, "internal interface ScreenSenderHooks", "发送端回调必须经窄端口注入")
        requireContains(controller, "VideoEndedHandling(", "onEnded 收尾 helper 已接入")
        val callback = normalize(function(planFactory, "onEnded"))
        requireContains(callback, "port.handleVideoEnded(", "onEnded 直接委托 port")
        requireContains(callback, "override val senderIdentity: () -> VideoSender = { sender }", "延迟读取真实 sender 身份")
        requireContains(callback, "override val carLifeBinding: () -> CarLifeSession? = { port.carLife() }", "延迟读取真实 CarLife 绑定")
        requireContains(
            callback,
            "override val mediaObservation: () -> Any? = { client.currentEndpoint.observation }",
            "延迟读取当前端点观测",
        )
        requireContains(callback, "override val attempt: String = attempt.diagnosticAttempt", "透传诊断 attempt")
        requireContains(callback, "override val peerAddress: String? = attempt.input.peerAddress", "透传对端地址")
        val normalizedController = normalize(controller)
        requireContains(
            normalizedController,
            "override fun carLife(): CarLifeSession? = carLife()",
            "Controller 端口活读本轮 CarLife 绑定",
        )
        requireContains(
            normalizedController,
            "override fun handleVideoEnded(capture: VideoEndCapture<VideoSender, CarLifeSession>) {",
            "Controller 端口包含视频结束收尾",
        )
        requireContains(
            normalizedController,
            "videoEndedHandling.handle(capture)",
            "Controller 端口把 VideoEndCapture 转发给 helper",
        )
        requireContains(
            normalizedController,
            "finishUsbMediaBench(usb, DiagnosticCode.VIDEO_CLOSED)",
            "USB 会话在视频结束后释放 root 资源",
        )
        val adapter = constructorCall(controller, "VideoEndedHandling")
        requireContains(
            adapter,
            "object : VideoEndSlots<VideoSender, Iap2BluetoothClient, CarLifeAudioBridge, Context>",
            "adapter 必须挂接 slots",
        )
        requireContains(
            adapter,
            "object : VideoEndActions<VideoSender, CarLifeSession, Iap2BluetoothClient, CarLifeAudioBridge, Context>",
            "adapter 必须挂接 actions",
        )
        requireOrder(adapter, "override val currentSender: VideoSender?", "get() = videoSender", "sender 身份必须动态转发")
        requireOrder(
            adapter,
            "override val outputSender: VideoSender?",
            "get() = streamPipeline.outputSender()",
            "输出身份必须动态转发",
        )
        requireOrder(adapter, "override val nativeBridge: CarLifeAudioBridge?", "get() = nativeAudioBridge", "音频桥必须动态转发")
        requireOrder(adapter, "override val btClient: Iap2BluetoothClient?", "get() = bluetoothClient", "蓝牙客户端必须动态转发")
        requireOrder(adapter, "override val context: Context?", "get() = appContext", "Context 必须动态转发")
        requireOrder(adapter, "override fun log(message: String)", "appendLog(message)", "日志委托 SC")
        requireOrder(adapter, "override fun stopCarLife(carLife: CarLifeSession)", "carLife.stop()", "CarLife stop 委托叶子")
        requireOrder(adapter, "override fun releaseCarLife(carLife: CarLifeSession)", "releaseCarLifeSession(carLife)", "CarLife 释放委托叶子")
        requireOrder(adapter, "override fun clearCarLifeOutput()", "streamPipeline.clearOutput()", "输出清理委托组件")
        requireOrder(adapter, "override fun recordAutoReconnectOutcome(", "DiagnosticCode.VIDEO_CLOSED", "记账必须透传 VIDEO_CLOSED")
        requireOrder(adapter, "override fun disconnect(context: Context)", "DiagnosticCode.VIDEO_CLOSED", "终态收尾必须透传 VIDEO_CLOSED")
        val helper = videoEndedFunction("handle")
        val actionsLog = "actions.log("
        val resetSample = "slots.resetEnvironmentSampleAt()"
        requireOrder(helper, "capture.senderIdentity()", "if (slots.currentSender !== sender) return", "先读取身份再守卫")
        requireContains(helper, "if (slots.currentSender !== sender) return", "身份不符立即返回")
        val guardTail = helper.substringAfter("if (slots.currentSender !== sender) return")
        assertFalse("守卫后不得先 return 再执行副作用", guardTail.startsWith("return"))
        requireFirstBefore(helper, "if (slots.currentSender !== sender) return", actionsLog, "守卫先于统计日志")
        requireOrder(helper, "if (slots.currentSender !== sender) return", resetSample, "守卫先于采样清零")
        requireOrder(helper, "if (slots.currentSender !== sender) return", "capture.carLifeBinding()", "守卫先于 CarLife 延迟读取")
        requireOrder(helper, "if (slots.currentSender !== sender) return", "slots.outputSender", "守卫先于输出身份读取")
        requireOrder(helper, resetSample, "videoEndedTimeline(capture.attempt)", "先清采样再记结束")
        requireOrder(helper, "videoEndedTimeline(capture.attempt)", "mediaEnded(capture.mediaObservation())", "诊断先于探测恢复")
        requireOrder(helper, "mediaEnded(capture.mediaObservation())", "stopCarLife(carLife)", "探测后停 CarLife")
        requireOrder(helper, "stopCarLife(carLife)", "releaseCarLife(carLife)", "CarLife stop 后释放")
        requireOrder(helper, "releaseCarLife(carLife)", "clearCarLifeOutput()", "释放后再校验清理输出")
        requireOrder(helper, "clearCarLifeOutput()", "releaseWifiLock()", "输出清理后释放 WiFi")
        requireOrder(helper, "releaseWifiLock()", "slots.context?.let(actions::stopScreenMonitor)", "WiFi 后停锁屏监控")
        requireOrder(
            helper,
            "slots.context?.let(actions::stopScreenMonitor)",
            "slots.nativeBridge?.let(actions::stopNativeBridge)",
            "监控后停音频桥",
        )
        requireOrder(helper, "slots.nativeBridge?.let(actions::stopNativeBridge)", "slots.clearNativeBridge()", "桥置空后清 native 桥")
        requireOrder(helper, "slots.clearNativeBridge()", "slots.btClient?.let(actions::armBluetoothAfterSessionEnd)", "桥后恢复蓝牙探测")
        requireOrder(helper, "slots.btClient?.let(actions::armBluetoothAfterSessionEnd)", "slots.setSessionInactive()", "蓝牙宽限后解除会话静默")
        requireOrder(helper, "setSessionInactive()", "setDimmerInactive()", "静默后收暗幕")
        requireOrder(helper, "setDimmerInactive()", "restorePhoneScreen(sleepIfCarSide = true)", "暗幕后恢复物理屏")
        requireOrder(helper, "restorePhoneScreen(sleepIfCarSide = true)", "cleanupShellFallbackNetwork()", "屏幕恢复后 shell 清理")
        requireOrder(helper, "cleanupShellFallbackNetwork()", "attributeAudioTeardown()", "shell 清理后音频归因")
        requireOrder(helper, "attributeAudioTeardown()", "recordAutoReconnectOutcome(", "归因后记录熔断")
        val finalBlock = lambdaAfter(helper, "if (actions.recordAutoReconnectOutcome")
        requireOrder(helper, "recordAutoReconnectOutcome(", "slots.context?.let(actions::disconnect)", "熔断且 Context 存在才终态收尾")
        requireContains(finalBlock, "slots.context?.let(actions::disconnect)", "终态 disconnect 在熔断块内")
        assertTrue("helper 只允许一次 disconnect", helper.split("actions::disconnect").size - 1 == 1)
        requireContains(
            helper,
            "if (slots.outputSender === capture.senderIdentity()) slots.clearCarLifeOutput()",
            "输出清理必须受身份条件支配",
        )
        assertTrue("输出清理只允许一次", helper.split("slots.clearCarLifeOutput()").size - 1 == 1)
        listOf(
            "retireSession(",
            "bluetoothServer?.stop()",
            "bluetoothClient?.stop()",
            "CarPlayService.stop(context)",
            "CountDownLatch",
            "detachActiveBtSessions",
        ).forEach { needle ->
            assertFalse("普通 onEnded 不应包含 $needle", callback.contains(needle) || helper.contains(needle))
        }
        listOf("client?.secret", "audioSender").forEach { needle ->
            assertFalse("普通 onEnded 不应清理 $needle", callback.contains(needle) || helper.contains(needle))
        }
        assertFalse("helper 不得直接 stop sender", helper.contains("sender.stop("))
    }

    @Test
    fun videoSenderDrainFinallyStopsThenNotifiesOnce() {
        requireContains(
            endNotificationSource,
            "private val endedNotified = AtomicBoolean(false)",
            "每个 sender 通知器共享自己的通知状态",
        )
        val helperBody = notificationFunction("afterDrain")
        requireOrder(helperBody, "stop()", "endedNotified.compareAndSet(false, true)", "helper 先 stop 再 CAS")
        requireOrder(
            helperBody,
            "endedNotified.compareAndSet(false, true)",
            "runCatching { notify() }",
            "CAS 成功才通知",
        )
        requireContains(videoSenderSource, "private val endNotification = VideoEndNotification()", "每个 sender 独立持有通知器")
        requireContains(
            videoSenderSource,
            "endNotification.afterDrain(stop = { stop() }, notify = { if (socketLease?.isClosed() != true) onEnded?.invoke() })",
            "两个 finally 都委托同一通知器",
        )
        assertFalse("不得保留旧共享 CAS 字段", videoSenderSource.contains("endedNotified"))
        val stopBody = vsFunction("stop")
        requireOrder(stopBody, "finalizeOutputHealth()", "stopped.set(true)", "health 先 finalized")
        requireOrder(stopBody, "stopped.set(true)", "running.set(false)", "先 stopped 再 running")
        requireOrder(stopBody, "running.set(false)", "overflowKeyFrameRecovery.stop()", "running false 后停补帧线程")
        requireOrder(stopBody, "overflowKeyFrameRecovery.stop()", "externalQueue.clear()", "补帧线程后清队列")
        requireOrder(stopBody, "externalQueue.clear()", "monitor?.interrupt()", "清队列后中断健康线程")
        requireOrder(stopBody, "monitor?.interrupt()", "runCatching { closing?.close() }", "中断后关 socket")
        requireOrder(stopBody, "runCatching { closing?.close() }", "synchronized(lifecycleLock)", "socket close 先于锁")
        requireOrder(stopBody, "synchronized(lifecycleLock)", "releaseVideoResources(active, codec, surface)", "锁内摘资源后释放")
        assertFalse("stop 本体不应通知 onEnded", stopBody.contains("onEnded"))
        val quiesceBody = vsFunction("quiesceForOrderlyStop")
        requireOrder(quiesceBody, "quiescing.set(true)", "overflowKeyFrameRecovery.stop()", "先静默再停补帧线程")
        requireOrder(quiesceBody, "overflowKeyFrameRecovery.stop()", "externalQueue.clear()", "补帧线程后清队列")
        assertFalse("quiesce 不应关闭 socket", quiesceBody.contains("closing?.close()"))
        assertFalse("quiesce 不应发布 stopped", quiesceBody.contains("stopped.set(true)"))
        assertFalse("quiesce 不应通知 onEnded", quiesceBody.contains("onEnded"))
        val externalBody = vsFunction("drainExternalVideo")
        val externalFinally = lambdaAfter(externalBody, "finally")
        val encoderBody = vsFunction("drainEncoder")
        val encoderFinally = lambdaAfter(encoderBody, "finally")
        requireOrder(
            externalFinally,
            "endNotification.afterDrain(stop = { stop() }",
            "notify = { if (socketLease?.isClosed() != true) onEnded?.invoke() }",
            "透传 finally 委托 stop 闭包与延迟 onEnded 块",
        )
        requireOrder(
            encoderFinally,
            "endNotification.afterDrain(stop = { stop() }",
            "notify = { if (socketLease?.isClosed() != true) onEnded?.invoke() }",
            "编码 finally 委托 stop 闭包与延迟 onEnded 块",
        )
        assertFalse("透传 finally 不得直接保留旧 CAS", externalFinally.contains("endedNotified.compareAndSet"))
        assertFalse("编码 finally 不得直接保留旧 CAS", encoderFinally.contains("endedNotified.compareAndSet"))
    }

    @Test
    fun retireSessionAdapterForwardsToOriginalLeaves() {
        val call = retirementConstructorCall()
        val slotScope = call.substringBefore("object : RoundActions")
        val actionScope = call.substringAfter("object : RoundActions")
        val slotClient = memberProperty(source = slotScope, kind = "override var", name = "client", scope = slotScope)
        val slotSender = memberProperty(source = slotScope, kind = "override var", name = "sender", scope = slotScope)
        val slotAudio = memberProperty(source = slotScope, kind = "override var", name = "audio", scope = slotScope)
        val slotBridge = memberProperty(source = slotScope, kind = "override var", name = "bridge", scope = slotScope)
        val slotContext = memberProperty(source = slotScope, kind = "override val", name = "context", scope = slotScope)
        requireContains(slotClient, "get() = currentClient", "client getter 逐次转发")
        requireContains(slotClient, "currentClient = value", "client setter 只写原字段")
        requireContains(slotSender, "get() = videoSender", "sender getter 逐次转发")
        requireContains(slotSender, "videoSender = value", "sender setter 只写原字段")
        requireContains(slotAudio, "get() = audioSender", "audio getter 逐次转发")
        requireContains(slotAudio, "audioSender = value", "audio setter 只写原字段")
        requireContains(slotBridge, "get() = nativeAudioBridge", "bridge getter 逐次转发")
        requireContains(slotBridge, "nativeAudioBridge = value", "bridge setter 只写原字段")
        requireContains(slotContext, "get() = appContext", "context getter 逐次转发")
        requireContains(
            slotScope,
            "clearRecovery() { streamPipeline.clearRecovery()",
            "clear recovery 委托组件（Phase 2g-2 起字段归组件）",
        )
        requireContains(
            normalize(function(pipeline, "clearRecovery")),
            "recovery = null",
            "组件清恢复闭包只写自身字段",
        )
        requireContains(slotScope, "clearSharedSecret() { currentSharedSecret = null", "clear secret 只写原字段")
        requireContains(slotScope, "clearAudioHost() { currentAudioHost = null", "clear host 只写原字段")
        val markCancelled = memberFunction(source = slotScope, kind = "", name = "markCancelled", scope = slotScope)
        requireContains(markCancelled, "client.cancelled = true", "markCancelled 只写传入 client")
        val setSessionInactive = memberFunction(source = slotScope, kind = "", name = "setSessionInactive", scope = slotScope)
        requireContains(setSessionInactive, "BtSessionGate.sessionActive = false", "gate 赋值在 slot 适配器")
        assertFalse("setSessionInactive 不应 detach BT", setSessionInactive.contains("detachActiveBtSessions"))
        assertFalse(
            "setSessionInactive 不应停 BT",
            setSessionInactive.contains("bluetoothServer?.stop") || setSessionInactive.contains("bluetoothClient?.stop"),
        )

        val beginClient = memberFunction(source = actionScope, kind = "", name = "beginClient", scope = actionScope)
        requireContains(beginClient, "client.beginOrderlyStop()", "begin 转发原 client 方法")
        val stopAutoPlayWatch = memberFunction(source = actionScope, kind = "", name = "stopAutoPlayWatch", scope = actionScope)
        requireContains(stopAutoPlayWatch, "this@SessionController.stopAutoPlayWatch()", "watch 显式绑定原 SC 接收者")
        val stopSender = memberFunction(source = actionScope, kind = "", name = "stopSender", scope = actionScope)
        requireContains(stopSender, "sender.stop()", "stop 转发捕获 sender")
        val quiesceSender = memberFunction(source = actionScope, kind = "", name = "quiesceSender", scope = actionScope)
        requireContains(quiesceSender, "sender.quiesceForOrderlyStop()", "quiesce 转发捕获 sender")
        val releaseWifiLock = memberFunction(source = actionScope, kind = "", name = "releaseWifiLock", scope = actionScope)
        requireContains(releaseWifiLock, "StreamingWifiLock.release()", "WiFi release 转发原静态入口")
        val stopScreenMonitor = memberFunction(source = actionScope, kind = "", name = "stopScreenMonitor", scope = actionScope)
        requireContains(stopScreenMonitor, "ScreenLockMonitor.stop(context)", "monitor 转发原静态入口")
        val setDimmerInactive = memberFunction(source = actionScope, kind = "", name = "setDimmerInactive", scope = actionScope)
        requireContains(setDimmerInactive, "ScreenDimmer.setSessionActive(false)", "dimmer 转发原静态入口")
        val restorePhoneScreen = memberFunction(source = actionScope, kind = "", name = "restorePhoneScreen", scope = actionScope)
        requireContains(restorePhoneScreen, "this@SessionController.restorePhoneScreen(sleepIfCarSide)", "restore 显式绑定原 SC 接收者")
        val stopAudio = memberFunction(source = actionScope, kind = "", name = "stopAudio", scope = actionScope)
        requireContains(stopAudio, "audio.stop()", "audio 转发捕获对象")
        val stopBridge = memberFunction(source = actionScope, kind = "", name = "stopBridge", scope = actionScope)
        requireContains(stopBridge, "bridge.stop()", "bridge 转发捕获对象")
        val stopFormalCarLife = memberFunction(source = actionScope, kind = "", name = "stopFormalCarLife", scope = actionScope)
        requireContains(stopFormalCarLife, "this@SessionController.stopFormalCarLife()", "CarLife 显式绑定原 SC 接收者")
        val closeClient = memberFunction(source = actionScope, kind = "", name = "closeClient", scope = actionScope)
        requireContains(closeClient, "client.close()", "close 转发捕获 client")
    }

    @Test
    fun retireSessionConstructorHasZeroReadsOrSideEffects() {
        val constructor = retirementConstructorCall()
        listOf("slots.client", "slots.sender", "slots.audio", "slots.bridge", "slots.context").forEach { needle ->
            assertFalse("构造不得预读 $needle", constructor.contains(needle))
        }
        listOf(
            "beginOrderlyStop",
            "stopAutoPlayWatch",
            "stopSender",
            "quiesceForOrderlyStop",
            "releaseWifiLock",
            "ScreenLockMonitor.stop",
            "setSessionInactive",
        ).forEach { needle ->
            assertFalse("构造不得预执行 $needle", constructor.startsWith(needle))
        }
        val facade = scFunction("retireSession")
        assertTrue(
            "facade 只能一行委托",
            Regex("\\{ roundRetirement\\.retire\\(closeClient, preserveScreenSocket\\) \\}").containsMatchIn(facade),
        )
    }

    @Test
    fun retirementRoundScopedWithoutNewConcurrencyGuards() {
        val body = retirementFunction("retire")
        assertFalse("retire 不应新增锁", body.contains("synchronized"))
        assertFalse("retire 不应新增 catch", body.contains("catch"))
        assertFalse("retire 不应新增 finally", body.contains("finally"))
        assertFalse("retire 不应新增调度", body.contains("Bg.run"))
        assertFalse("retire 不应新增 latch", body.contains("CountDownLatch"))
        assertFalse("retire 不应新增 BT detach", body.contains("detachActiveBtSessions"))
        assertFalse("retire 不应新增 identity-CAS", body.contains("compareAndSet"))
    }

    @Test
    fun retireSessionCallsUseSixAuthorizedSites() {
        val facade = scFunction("retireSession")
        requireContains(facade, "roundRetirement.retire(closeClient, preserveScreenSocket)", "facade 委托 retirement")
        val disconnect = scFunction("disconnect")
        requireContains(disconnect, "retireSession(closeClient = false, preserveScreenSocket = true)", "disconnect 使用 false,true")
        val reconnect = scFunction("reconnectOnStreamingInvite")
        requireOrder(reconnect, "streamingDiagnosticAttempt = null", "retireSession()", "invite 默认参数")
        val endpointBody = scFunction("onCarPlayEndpoint")
        val pairingScope = runnerFunction("pair")
        requireOrder(
            pairingScope,
            "if (scope.isCurrent) lifecycle.retireRound()",
            "lifecycle.setBtSessionActive(true)",
            "pair-start 默认参数",
        )
        requireOrder(pairingScope, "if (scope.isCurrent) lifecycle.retireRound()", "handleCancellation(attempt)", "pair-cancel 默认参数")
        requireOrder(
            runnerFunction("handleCancellation"),
            "if (attempt.scope.cancelReason == DiagnosticCode.WIFI_LOST) return",
            "lifecycle.releaseHandoff(attempt)",
            "Wi-Fi 丢失要保留交接归属直到 finally 完成重试判断，其余取消照常释放",
        )
        val recordScope = lambdaAfter(mediaStartup, "if (!client.record())")
        requireContains(recordScope, "port.failMediaStartup(client, DiagnosticCode.SETUP_FAILED)", "record 失败委托 port.failMediaStartup")
        requireContains(normalize(controller), "failMediaStartup(code, detail)", "Controller 端口转发 failMediaStartup")
    }

    @Test
    fun btDetachHelperUsesSameReasonForServerAndClient() {
        val body = scFunction("detachActiveBtSessions")
        requireOrder(
            body,
            "bluetoothServer?.detachCurrentSession(eaStopReason)",
            "bluetoothClient?.detachCurrentSession(eaStopReason)",
            "server 先 detach",
        )
    }

    @Test
    fun pairingRetireHackDetachesWithoutEaOrLoopStop() {
        val scope = runnerFunction("pair")
        val fallback = lambdaAfter(scope, "if (fallbackAfterFirstRound.useBtRetireHack)")
        requireOrder(fallback, "session.retireBluetoothForPairingRetry()", "client = clients.create(", "detach 后重建 client")
        requireOrder(fallback, "client = clients.create(", "!scope.isActive", "重建后检查 scope")
        requireOrder(fallback, "!scope.isActive", "clients.close(client)", "scope 失效才关闭")
        val firstCancellation = lambdaAfter(fallback, "if (!scope.isActive)")
        requireContains(firstCancellation, "clients.close(client)", "失效轮次必须关闭重建 client")
        requireContains(firstCancellation, "return null", "失效轮次必须在发布前返回")
        requireOrder(fallback, "if (!scope.isActive) {", "clients.close(client)", "重建 client 先检查取消")
        requireOrder(fallback, "clients.close(client)", "return null", "失效轮次返回前先关闭重建 client")
        requireOrder(fallback, "return null", "session.publishClient(attempt, client)", "重建 client 的取消出口必须早于发布")
        requireOrder(fallback, "clients.close(client)", "session.publishClient(attempt, client)", "关闭后再接管引用")
        requireOrder(fallback, "session.publishClient(attempt, client)", "network.drainPending(client)", "接管后补投端点")
        requireOrder(fallback, "network.drainPending(client)", "keys = clients.runPairing(client)", "补投后再配对")
        requireOrder(fallback, "keys = clients.runPairing(client)", "!scope.isActive", "配对后再检查 scope")
        requireOrder(fallback, "!scope.isActive", "handleCancellation(attempt)", "失效才处理交接取消")
        requireContains(fallback, "session.retireBluetoothForPairingRetry()", "配对退役使用具名请求")
        assertFalse("配对线程不得绕过具名请求", fallback.contains("detachActiveBtSessions(eaStopReason = null)"))
        listOf("bluetoothServer?.stop()", "bluetoothClient?.stop()").forEach { needle ->
            assertFalse("配对退役不应停 $needle", fallback.contains(needle))
        }
    }

    @Test
    fun pendingStartSessionTimeoutDetachesOnlyAfterCas() {
        val body = scFunction("watchForPendingStartSession")
        requireContains(body, "PENDING_START_SESSION_WAIT_MS", "5 分钟观察窗口")
        requireContains(body, "fun stillPending(): Boolean = pendingStartSessionEndpoint.get() === pending", "身份谓词")
        requireOrder(body, "if (!connectCancelled &&", "pendingStartSessionEndpoint.compareAndSet(pending, null)", "取消、占用和 CAS 条件")
        requireOrder(
            body,
            "pendingStartSessionEndpoint.compareAndSet(pending, null)",
            "connectionSession.dropBluetoothAfterEndpointTimeout()",
            "CAS 成功才拆链",
        )
        requireContains(body, "connectionSession.dropBluetoothAfterEndpointTimeout()", "空端点等待超时使用具名请求")
        assertFalse("空端点等待不得绕过具名请求", body.contains("detachActiveBtSessions(eaStopReason ="))
    }

    @Test
    fun teardownReasonLiteralsStayPinned() {
        val innerFinally = lambdaAfter(tailFunction("execute"), "finally")
        val detachCall = innerFinally.substringAfter("runCatching { live.detachBt(", "missing").substringBefore(") }")
        assertTrue("disconnect 的 BT detach 必须携带非 null reason 表达式", detachCall.contains("snapshot.reason.name"))
        assertTrue("disconnect 的 BT detach 不得使用配对退役 reason", !detachCall.contains("eaStopReason = null"))
        requireContains(
            controllerRaw,
            "override fun detachBt(reason: String) = detachActiveBtSessions(eaStopReason = reason)",
            "reason 透传给 BT 拆链",
        )
        val watchBody = scFunction("watchForPendingStartSession")
        requireContains(watchBody, "connectionSession.dropBluetoothAfterEndpointTimeout()", "空端点等待超时使用具名请求")
        assertTrue(
            "超时适配器固定非 null reason",
            normalize(controllerRaw).contains(
                normalize(
                    "override fun dropBluetoothAfterEndpointTimeout() = " +
                        "this@SessionController.detachActiveBtSessions(eaStopReason = \"空端点等待超时\")",
                ),
            ),
        )
        assertFalse("空端点等待不得绕过具名请求", watchBody.contains("detachActiveBtSessions(eaStopReason ="))
    }

    @Test
    fun audioAttributionPreservesClientWatchdogGuard() {
        val bodyTop = normalize(rawScFunctionLast("attributeAudioTeardown"))
        val teardownBlock = normalize(audioTeardownConstructorBlock())
        requireContains(bodyTop, "audioTeardown.attribute()", "收尾必须委托音频拆链归因")
        requireContains(teardownBlock, "profile = audioChannelState.profile", "音频档位必须来自 active profile")
        requireContains(teardownBlock, "startedAtMs = audioChannelState.startedAtMs", "音频起点必须来自真实状态")
        requireContains(teardownBlock, "receiverKey = audioChannelState.receiverKey", "音频身份必须来自真实状态")
        requireContains(teardownBlock, "clearState = { clearActiveAudioState() }", "音频状态清理必须委托 SC")
        requireContains(scFunction("clearActiveAudioState"), "audioChannelState.clear()", "清理必须委托共享三槽")
        requireOrder(teardownBlock, "profile = audioChannelState.profile", "currentClient?.let { client ->", "身份状态先于动态 client 守卫")
        requireContains(teardownBlock, "currentClient?.let { client ->", "看门狗必须读取动态当前 client")
        requireOrder(teardownBlock, "currentClient?.let { client ->", "Mib3LinkWatchdog(", "动态 client 先构造看门狗")
        requireContains(teardownBlock, "armed = client.controlIapLinkArmed", "控制链路状态必须透传")
        requireContains(teardownBlock, "controlSessionDone = client.mib3ControlSessionDone", "MIB3 控制会话状态必须透传")
    }

    @Test
    fun sourceContractRejectsFabricatedTeardownShapes() {
        val disconnect = scFunction("disconnect")
        val swappedEntry =
            disconnect.replace(
                "handoffOwnership.blockNewHandoffs() connectCancelled = true",
                "connectCancelled = true handoffOwnership.blockNewHandoffs()",
            )
        assertReplacementRejected(
            "swapped disconnect entry",
            disconnect,
            "handoffOwnership.blockNewHandoffs() connectCancelled = true",
            "connectCancelled = true handoffOwnership.blockNewHandoffs()",
            listOf("connectCancelled = true", "handoffOwnership.blockNewHandoffs()"),
        ) { source ->
            requireOrder(source, "handoffOwnership.blockNewHandoffs()", "connectCancelled = true", "交接入口先于取消标志")
        }
        val completeAdapter = lambdaAfter(controller, "override fun completeOuter(completed: java.util.concurrent.CountDownLatch)")
        val completeFunction = coordinationFunction("complete")
        val syncBlock = lambdaAfter(completeFunction, "synchronized(ownerMonitor)")
        assertReplacementRejected(
            "countDown inside sync block",
            syncBlock,
            "state.setSessionActive(false)",
            "state.setSessionActive(false) captured.countDown()",
            listOf("state.setSessionActive(false)", "captured.countDown()"),
        ) { source ->
            assertTrue("countDown 不得在完成身份同步块内", !source.contains("captured.countDown()"))
        }
        val onEndedHelper = videoEndedFunction("handle")
        assertReplacementRejected(
            "inverted sender guard",
            onEndedHelper,
            "slots.currentSender !== sender",
            "slots.currentSender === sender",
            listOf("slots.currentSender === sender"),
        ) { source ->
            requireContains(source, "slots.currentSender !== sender", "sender 身份不符立即返回")
        }
        assertReplacementRejected(
            "delayed guard",
            onEndedHelper,
            "if (slots.currentSender !== sender) return",
            "actions.log(STALE_MARKER_PLACEHOLDER) slots.resetEnvironmentSampleAt() if (slots.currentSender !== sender) return",
            listOf("STALE_MARKER_PLACEHOLDER"),
        ) { source ->
            requireFirstBefore(source, "if (slots.currentSender !== sender) return", "actions.log(", "守卫先于统计日志")
        }
        assertReplacementRejected(
            "reversed output identity",
            onEndedHelper,
            "slots.outputSender === capture.senderIdentity()",
            "slots.outputSender !== capture.senderIdentity()",
            listOf("slots.outputSender !== capture.senderIdentity()", "slots.clearCarLifeOutput()"),
        ) { source ->
            assertTrue("输出身份匹配才清理", source.contains("if (slots.outputSender === capture.senderIdentity()) slots.clearCarLifeOutput()"))
        }
        val staticCurrentClient =
            controller.replace("currentClient?.let { client ->", "staticClient?.let { client ->")
        assertReplacementRejected(
            "static current client",
            controller,
            "currentClient?.let { client ->",
            "staticClient?.let { client ->",
            listOf("staticClient?.let { client ->"),
        ) { source ->
            assertTrue("看门狗必须读取动态当前 client", source.contains("currentClient?.let { client ->"))
        }
        val helperBody = notificationFunction("afterDrain")
        val swappedStopAndCas =
            helperBody.replace(
                "stop() if (endedNotified.compareAndSet(false, true)) runCatching { notify() }",
                "if (endedNotified.compareAndSet(false, true)) runCatching { notify() } stop()",
            )
        assertContractRejected(
            swappedStopAndCas,
            listOf("endedNotified.compareAndSet(false, true)", "stop()"),
        ) { source ->
            requireOrder(source, "stop()", "endedNotified.compareAndSet(false, true)", "stop 先于 CAS")
        }
        val externalBody = vsFunction("drainExternalVideo")
        val externalFinally = lambdaAfter(externalBody, "finally")
        val bypassedNotification =
            externalFinally.replace(
                "endNotification.afterDrain(stop = { stop() }, notify = { if (socketLease?.isClosed() != true) onEnded?.invoke() })",
                "stop() if (endedNotified.compareAndSet(false, true)) runCatching { onEnded?.invoke() }",
            )
        assertContractRejected(
            bypassedNotification,
            listOf("endedNotified.compareAndSet(false, true)", "stop()"),
        ) { source ->
            assertTrue("finally 必须委托通知器", source.contains("endNotification.afterDrain(stop = { stop() }"))
        }
    }
}
