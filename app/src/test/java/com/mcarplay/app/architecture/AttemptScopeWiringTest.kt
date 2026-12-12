package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AttemptScope 必须接在真实入口与诊断归属之后，不能反向制造一轮新 attempt。 */
class AttemptScopeWiringTest {
    private val controller: String by lazy {
        SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()
    }

    private val controllerCode: String by lazy { KotlinSource.scan(controller).code }

    private val runnerCode: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptRunner.kt").readText()).code
    }

    private val router: String by lazy {
        SourceTree.mainKotlinFiles.getValue("session/EventCommandRouter.kt").readText()
    }

    private val routerCode: String by lazy { KotlinSource.scan(router).code }

    private val helper: String by lazy {
        SourceTree.mainKotlinFiles.getValue("session/AttemptScope.kt").readText()
    }

    private val helperCode: String by lazy { KotlinSource.scan(helper).code }

    private val pipeline: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/StreamPipeline.kt").readText()).code
    }

    private val planFactoryCode: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptScreenPlanFactory.kt").readText()).code
    }

    private val mediaStartupCode: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptMediaStartup.kt").readText()).code
    }

    private val endpointBody: String by lazy { functionBody(controllerCode, "private fun onCarPlayEndpoint(") }

    private val controllerLines: List<String> by lazy { controller.lines() }

    private val legacyToScope =
        mapOf(
            "ownsConnection()" to "scope.isCurrent",
            "wasCancelled()" to "!scope.isActive",
            "!wasCancelled()" to "scope.isActive",
        )

    /** 旧谓词 → 本轮 scope 的逐点迁移快照：按源码顺序登记，定位时动态解析行号。 */
    private data class MigrationSite(
        val legacy: String,
        val expectedText: String,
    )

    private val migrationSites =
        listOf(
            MigrationSite(
                "!wasCancelled()",
                "(retry && scope.isActive && reconnectAttribution.block(peerAddress) != null)",
            ),
            MigrationSite(
                "!wasCancelled()",
                "retryBluetooth = { retry && scope.isActive && retryAfterWifiHandoff(endpoint.observation, diagnosticAttempt) },",
            ),
            MigrationSite(
                "wasCancelled()",
                "ConnectionDiagnostics.timeline.abandon(diagnosticAttempt, !scope.isActive, DiagnosticCode.WIFI_JOIN_FAILED)",
            ),
            MigrationSite("!wasCancelled()", "if (scope.isActive) {"),
            MigrationSite("wasCancelled()", "if (!scope.isActive) {"),
            MigrationSite("wasCancelled()", "if (!scope.isActive) {"),
            MigrationSite("ownsConnection()", "if (scope.isCurrent) retireSession()"),
            MigrationSite("wasCancelled()", "if (!scope.isActive) {"),
            MigrationSite("wasCancelled()", "if (!scope.isActive) {"),
            MigrationSite("ownsConnection()", "if (scope.isCurrent) retireSession()"),
            MigrationSite("wasCancelled()", "if (!scope.isActive) {"),
            MigrationSite("wasCancelled()", "if (!scope.isActive) {"),
            MigrationSite("ownsConnection()", "if (scope.isCurrent) retireSession()"),
            MigrationSite("wasCancelled()", "if (!scope.isActive) {"),
            MigrationSite("!wasCancelled()", "if (scope.isActive && recordAutoReconnectOutcome(diagnosticAttempt, code, peerAddress)) {"),
            // Phase 2g-2：恢复闭包的 10 处 scope 判据迁入 session/StreamPipeline，改为经 ScreenRecoveryPort
            // 的 isScopeActive()/isCurrentClient()/isClientCancelled() 读取，不再登记为控制器迁移点。
            MigrationSite("ownsConnection()", "if (scope.isCurrent && currentClient === client) {"),
            MigrationSite("!wasCancelled()", "if (scope.isActive &&"),
            MigrationSite("ownsConnection()", "if (scope.isCurrent && videoSender?.isRunning != true) {"),
            MigrationSite("wasCancelled()", "!scope.isActive,"),
            MigrationSite(
                "!wasCancelled()",
                "if (!airPlayConnected.get() && scope.isActive) DiagnosticCode.AIRPLAY_CONNECT_FAILED else null,",
            ),
            MigrationSite("ownsConnection()", "scope.isCurrent && videoSender?.isRunning != true"),
            MigrationSite("!wasCancelled()", "scope.isActive &&"),
            MigrationSite("!wasCancelled()", "if (pending != null && scope.isActive) {"),
            MigrationSite("ownsConnection()", "targetCurrent = { scope.isCurrent },"),
            MigrationSite("!wasCancelled()", "scopeActive = { scope.isActive },"),
            MigrationSite("wasCancelled()", "retryCancelled = { !scope.isActive || appContext?.let(AutoConnectPrefs::enabled) != true },"),
        )

    /** 在已去注释/字符串的源码中取块体或表达式体函数。 */
    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "找不到函数 $signature" }
        val parametersOpen = source.indexOf('(', start)
        check(parametersOpen >= 0) { "$signature 没有参数列表" }
        var parameterDepth = 0
        var parametersClose = -1
        for (i in parametersOpen until source.length) {
            when (source[i]) {
                '(' -> parameterDepth++
                ')' -> {
                    parameterDepth--
                    if (parameterDepth == 0) {
                        parametersClose = i
                        break
                    }
                }
            }
        }
        check(parametersClose > parametersOpen) { "$signature 的参数列表没有闭合" }
        val open = source.indexOf('{', parametersClose)
        val equals = source.indexOf('=', parametersClose)
        if (equals >= 0 && (open < 0 || equals < open)) {
            val lineEnd = source.indexOf('\n', equals).let { if (it < 0) source.length else it }
            return source.substring(equals, lineEnd).trim()
        }
        check(open > start) { "$signature 没有函数体" }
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
        error("$signature 的函数体没有闭合")
    }

    private fun requireOrder(
        source: String,
        vararg fragments: String,
    ) {
        val normalizedSource = normalizeWhitespace(source)
        var cursor = -1
        fragments.forEach { fragment ->
            val at = normalizedSource.indexOf(normalizeWhitespace(fragment), cursor + 1)
            assertTrue("函数体中找不到或顺序错误：$fragment", at > cursor)
            cursor = at
        }
    }

    /** 生产代码会在 `=` 与构造器之间换行；顺序保护只看 token 先后，不看排版。 */
    private fun normalizeWhitespace(text: String): String = text.replace(Regex("\\s+"), " ")

    @Test
    fun entryOwnershipIsCheckedBeforeHandoffStateChanges() {
        requireOrder(
            endpointBody,
            "if (usb == null)",
            "if (!ReceiverDetectionRuntime.isCurrent(endpoint.observation))",
            "rejectPreAcquired()",
            "handoffOwnership.beginOrRetain(",
            "if (!handoffOwnership.owns(endpoint.observation))",
        )
    }

    @Test
    fun diagnosticAttemptAndAttachPrecedeScopeConstruction() {
        requireOrder(
            endpointBody,
            "val diagnosticAttempt = ConnectionDiagnostics.receiverAttempt()",
            "ReceiverDetectionRuntime.attach(endpoint.observation, diagnosticAttempt)",
            "val realScope = RealAttemptScope(",
            "val attempt = connectionSession.activateAttempt(",
            "AttemptInput(",
            "realScope,",
            "val scope: AttemptScope = realScope",
        )
    }

    @Test
    fun receiverIdentityWarningStaysWithTheCurrentConnection() {
        requireOrder(
            functionBody(controllerCode, "fun startConnection("),
            "attemptRegistry.supersedeAll()",
            "genericReceiverIdentityWarningPeer = null",
        )
        requireOrder(
            functionBody(controllerCode, "fun disconnect("),
            "connectCancelled = true",
            "genericReceiverIdentityWarningPeer = null",
        )
        requireOrder(
            endpointBody,
            "val attempt = connectionSession.activateAttempt(",
            "genericReceiverIdentityWarningPeer = null",
            "updateGenericReceiverIdentityWarning(",
        )
        requireOrder(
            functionBody(controllerCode, "private fun updateGenericReceiverIdentityWarning("),
            "!realScope.isActive",
            "attemptRegistry.activeScope() !== realScope",
            "genericReceiverIdentityWarningPeer = peerAddress",
        )
        val activity = KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("MainActivity.kt").readText()).code
        requireOrder(
            functionBody(activity, "private fun tickHero("),
            "s != HeroState.IDLE && SessionController.hasGenericReceiverIdentityWarning(selected?.address)",
            "receiverIdentityWarningShown = showReceiverIdentityWarning",
        )
    }

    @Test
    fun controllerHasSevenCurrentAndTwentyThreeActiveChecks() {
        val combined = controllerCode + "\n" + runnerCode + "\n" + planFactoryCode + "\n" + mediaStartupCode
        val current = Regex("""(?<![A-Za-z0-9_.])scope\.isCurrent\b""").findAll(combined).count()
        val negatedActive = Regex("""!scope\.isActive\b""").findAll(combined).count()
        val plainActive = Regex("""(?<![!A-Za-z0-9_.])scope\.isActive\b""").findAll(combined).count()
        assertEquals("SessionController + AttemptRunner + AttemptScreenPlanFactory + AttemptMediaStartup 的 isCurrent 迁移点", 7, current)
        // 11 处取反 + 12 处直查；总数保持 Phase 3c 的 23 个活跃判断。
        assertEquals(
            "SessionController + AttemptRunner + AttemptScreenPlanFactory + AttemptMediaStartup 的取反 isActive 迁移点",
            11,
            negatedActive,
        )
        assertEquals("SessionController + AttemptRunner + AttemptScreenPlanFactory + AttemptMediaStartup 的直查 isActive 判断", 12, plainActive)
        assertEquals("活跃判断合计", 23, negatedActive + plainActive)

        val helperActive = Regex("""!scope\.isActive\b""").findAll(helperCode).count()
        assertEquals("第33处真实 helper 的活跃判断", 1, helperActive)
        val routerActive = Regex("""!scope\.isActive\b""").findAll(routerCode).count()
        assertEquals("事件 router 的活跃判断", 1, routerActive)
        assertEquals(
            "32 处总计 = 7 current + 23 active + router active + helper active",
            32,
            current + negatedActive + plainActive + routerActive + helperActive,
        )

        assertEquals(
            "scope 构造前入口直查必须保留且只有一处",
            1,
            Regex("""if \(usb == null\) \{ if \(!ReceiverDetectionRuntime\.isCurrent\(endpoint\.observation\)\)""")
                .findAll(normalizeWhitespace(endpointBody))
                .count(),
        )
        assertFalse("旧局部 ownsConnection() 不得残留生产调用", controllerCode.contains("ownsConnection("))
        assertFalse("旧局部 wasCancelled() 不得残留生产调用", controllerCode.contains("wasCancelled("))
    }

    @Test
    fun everyControllerCallSiteKeepsItsLegacyPredicateMapping() {
        val discover = functionBody(runnerCode, "private fun discover(")
        val pair = functionBody(runnerCode, "private fun pair(")
        val setup = functionBody(runnerCode, "private fun setup(")
        requireOrder(
            discover,
            "if (!scope.isActive) {",
            "network.awaitInvite(attempt, ctrlInviteWaitMs)",
            "network.resolve(",
            "network.mergePending(",
            "if (!scope.isActive) {",
        )
        requireOrder(
            pair,
            "if (scope.isCurrent) lifecycle.retireRound()",
            "if (!scope.isActive) {",
            "if (!scope.isActive) {",
            "if (scope.isCurrent) lifecycle.retireRound()",
            "if (!scope.isActive) {",
            "if (scope.isCurrent) lifecycle.retireRound()",
        )
        requireOrder(setup, "if (!scope.isActive) {", "if (setup != null && client.controlChannelClosed)")
        requireOrder(
            endpointBody,
            "if (usb == null && scope.isActive && recordAutoReconnectOutcome(",
            "attemptMediaStartup.start(",
            "attemptScreenPlanFactory.build(",
            "if (scope.isCurrent && videoSender?.isRunning != true)",
            "if (pending != null && scope.isActive)",
        )
        assertTrue(mediaStartupCode.contains("if (scope.isCurrent && port.isCurrentClient(client))"))
        requireOrder(
            planFactoryCode,
            "scope.isActive",
            "if (scope.isActive &&",
        )
        val join = functionBody(runnerCode, "private fun onJoinResult(")
        assertTrue("join 失败回调必须保留 !scope.isActive", join.contains("!scope.isActive"))
        requireOrder(
            functionBody(controllerCode, "private fun dispatchJoinHandoff("),
            "targetCurrent = { scope.isCurrent }",
            "scopeActive = { scope.isActive }",
            "retryCancelled = { !scope.isActive || appContext?.let(AutoConnectPrefs::enabled) != true }",
        )
    }

    @Test
    fun handoffHelperIsTheThirtyThirdActiveSiteAndKeepsShortCircuit() {
        val helperBody = functionBody(helperCode, "internal fun attemptHandoffCancelled(")
        requireOrder(helperBody, "!scope.isActive", "||", "!ownsHandoff()")
        assertEquals("helper 只有一处 active 读取", 1, Regex("""!scope\.isActive\b""").findAll(helperBody).count())
        assertFalse("交接归属不得折进 AttemptScope 的 getter", helperCode.contains("handoffOwnership"))
    }

    @Test
    fun independentClientAndVideoGuardsRemainOutsideTheScope() {
        val code = normalizeWhitespace(controllerCode)
        val eventRouterCode = normalizeWhitespace(routerCode)
        val component = normalizeWhitespace(pipeline)

        // Phase 2g-2：恢复闭包迁入 StreamPipeline 后，client 取消/身份、sender 身份与主屏归属仍是
        // scope 活跃之外的独立判据，经 ScreenRecoveryPort 读取而不是折进 AttemptScope。
        assertTrue(
            component.contains(
                "fun canRestore(): Boolean = port.isScopeActive() && !port.isClientCancelled(client) && " +
                    "port.isCurrentClient(client) && port.phoneOwnsScreen(client)",
            ),
        )
        assertTrue(
            component.contains(
                "if (!canRestore() || !sourceIsCurrent() || sender !== replacement)",
            ),
        )
        assertTrue(component.contains("dashboard.isCurrent()"))
        assertTrue(component.contains("!port.isClientCancelled(client)"))
        assertEquals(
            "事件通道 guard 必须留在 router，且只保留一处",
            1,
            Regex("""if \(isStaleClient\(\) \|\| !scope\.isActive\) return""")
                .findAll(eventRouterCode)
                .count(),
        )
        // 控制器仍以独立字段/比较承载 client 取消，而不是折进 scope 的 getter。
        assertTrue(code.contains("override fun isClientCancelled(client: AirPlayClient): Boolean = client.cancelled"))
        assertTrue(code.contains("override fun isCurrentClient(client: AirPlayClient): Boolean = currentClient === client"))
    }

    @Test
    fun finallyStillReleasesHandoffBeforeWakeAndFuseAccounting() {
        requireOrder(
            endpointBody,
            "catch (error: Throwable)",
            "} finally {",
            "if (scope.isCurrent && videoSender?.isRunning != true)",
            "ConnectionDiagnostics.timeline.abandon(",
            "!scope.isActive,",
            "if (!facts.airPlayConnected.get() && scope.isActive)",
            "val abandonCode = ConnectionDiagnostics.timeline.snapshot()?.code",
            "recovered = if (usb == null)",
            "recoverHandoff(abandonCode, retry = !facts.airPlayConnected.get())",
            "BtSessionGate.sessionActive = false",
            "pendingEndpointUpdate.takeIfAndRelease(",
            "scope.isActive &&",
            "release = ::releaseHandoff,",
            "if (pending != null && scope.isActive)",
            "onCarPlayEndpoint(",
        )
    }
}
