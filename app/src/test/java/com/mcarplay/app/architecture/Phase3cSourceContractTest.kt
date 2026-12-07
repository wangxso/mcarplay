package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3c S 层源码契约（fail closed，去注释/字符串扫描）：
 *  1. `SessionController` 零引用 `DualCheckAttemptScope` / `LegacyAttemptScope` / `SCOPE_MISMATCH`；
 *  2. 真实 scope 构造必须注入检测归属守卫，并直接作为流程权威；
 *  3. `onCarPlayEndpoint` 流程内不再读取 `connectCancelled`（只保留 handoff 获取后的清零写入）；
 *  4. `runInitialSetup`、断流邀请、推流邀请与身份提示改读 scope；
 *  5. `RealAttemptScope` 的守卫活读且资源叶锁内不调用守卫；
 *  6. handoff 与 pending observation 仍为独立层，client 身份判据保留待 Phase 4。
 */
class Phase3cSourceContractTest {
    private val controllerRaw: String by lazy {
        SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()
    }

    private val controllerCode: String by lazy { KotlinSource.scan(controllerRaw).code }

    private val scopeCode: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptScope.kt").readText()).code
    }

    private val realScopeCode: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/RealAttemptScope.kt").readText()).code
    }

    private val runnerCode: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/AttemptRunner.kt").readText()).code
    }

    private val endpointBody: String by lazy { functionBody(controllerCode, "private fun onCarPlayEndpoint(") }

    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "找不到函数：$signature" }
        val paramsOpen = source.indexOf('(', start)
        check(paramsOpen >= 0) { "$signature 缺少参数列表" }
        var depth = 0
        var i = paramsOpen
        while (i < source.length) {
            when (source[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) break
                }
            }
            i++
        }
        check(depth == 0) { "$signature 参数列表未闭合" }
        val open = source.indexOf('{', i)
        val equals = source.indexOf('=', i)
        if (equals >= 0 && (open < 0 || equals < open)) {
            val blockEnd = source.indexOf("\n\n", equals).let { if (it < 0) source.length else it }
            return source.substring(equals, blockEnd).trim()
        }
        check(open > i) { "$signature 缺少函数体" }
        var braces = 0
        var cursor = open
        while (cursor < source.length) {
            when (source[cursor]) {
                '{' -> braces++
                '}' -> {
                    braces--
                    if (braces == 0) return source.substring(open, cursor + 1)
                }
            }
            cursor++
        }
        error("$signature 函数体未闭合")
    }

    private fun requireOrder(
        source: String,
        vararg fragments: String,
    ) {
        val normalized = source.replace(Regex("\\s+"), " ")
        var cursor = -1
        fragments.forEach { fragment ->
            val at = normalized.indexOf(fragment.replace(Regex("\\s+"), " "), cursor + 1)
            assertTrue("找不到或顺序错误：$fragment", at > cursor)
            cursor = at
        }
    }

    @Test
    fun controllerHasNoDualCheckLegacyAuthorityOrMismatchLog() {
        assertFalse(controllerCode.contains("DualCheckAttemptScope"))
        assertFalse(controllerCode.contains("LegacyAttemptScope"))
        assertFalse(controllerCode.contains("SCOPE_MISMATCH"))
    }

    @Test
    fun realScopeFoldsDetectionGuardAndBecomesTheAuthority() {
        requireOrder(
            endpointBody,
            "val realScope = RealAttemptScope(",
            "isObservationCurrent = {",
            "if (usb == null)",
            "ReceiverDetectionRuntime.isCurrent(endpoint.observation)",
            "usbMediaEndpoint === usb",
            "val attempt = connectionSession.activateAttempt(",
            "realScope,",
            "val scope: AttemptScope = realScope",
        )
        assertEquals("控制器只能构造一个 RealAttemptScope", 1, Regex("""RealAttemptScope\(""").findAll(controllerCode).count())
    }

    @Test
    fun attemptFlowHasNoRemainingGlobalCancellationReads() {
        assertEquals(
            "onCarPlayEndpoint 只允许 handoff onAcquired 的清零写入",
            1,
            Regex("""\bconnectCancelled\b""").findAll(endpointBody).count(),
        )
        assertTrue(endpointBody.contains("onAcquired = { connectCancelled = false }"))
        assertFalse(
            "onCarPlayEndpoint 不得再读 connectCancelled",
            Regex("""(!connectCancelled|connectCancelled\s*&&|connectCancelled\s*\|\||\|\|\s*connectCancelled)""")
                .containsMatchIn(endpointBody),
        )

        val setup = functionBody(runnerCode, "private fun runInitialSetup(")
        assertFalse("runInitialSetup 不得再读 connectCancelled", setup.contains("connectCancelled"))
        assertTrue("runInitialSetup 必须改读 scope.isActive", setup.contains("scope.isActive"))
    }

    @Test
    fun endedAndStreamingInviteCallbacksUseTheAttemptScope() {
        val ended = functionBody(controllerCode, "private fun reconnectEndedSessionOnInvite(")
        assertTrue(ended.contains("attemptRegistry.scopeForClient(client)"))
        assertFalse(ended.contains("connectCancelled"))
        assertFalse(ended.contains("ReceiverDetectionRuntime.isCurrent"))

        val streaming = functionBody(controllerCode, "private fun reconnectOnStreamingInvite(")
        assertTrue(streaming.contains("attemptRegistry.scopeForClient(client)"))
        assertFalse(streaming.contains("connectCancelled"))
        assertFalse(streaming.contains("ReceiverDetectionRuntime.isCurrent"))
    }

    @Test
    fun receiverIdentityWarningUsesScopeOnly() {
        val body = functionBody(controllerCode, "private fun updateGenericReceiverIdentityWarning(")
        assertTrue(body.contains("!realScope.isActive"))
        assertFalse(body.contains("connectCancelled"))
        requireOrder(
            body,
            "!realScope.isActive",
            "attemptRegistry.activeScope() !== realScope",
            "genericReceiverIdentityWarningPeer = peerAddress",
        )
    }

    @Test
    fun realAttemptScopeKeepsGuardLiveAndOutsideResourceLeafLock() {
        assertTrue(realScopeCode.contains("private val isObservationCurrent: () -> Boolean = { true }"))
        assertTrue(realScopeCode.contains("get() = !supersededFlag.get() && isObservationCurrent()"))
        assertTrue(realScopeCode.contains("get() = reasonRef.get() == null && isCurrent"))

        val own = functionBody(realScopeCode, "override fun <T : AutoCloseable> own(")
        requireOrder(own, "val active = isActive", "synchronized(resourceLock)", "!active")
        assertFalse("资源叶锁内不得直接调用 isActive（会触发检测守卫）", own.contains("if (resourcesClosed || !isActive)"))
    }

    @Test
    fun handoffAndPendingObservationLayersRemainIndependent() {
        assertTrue(scopeCode.contains("): Boolean = !scope.isActive || !ownsHandoff()"))
        assertFalse("handoff 归属不得折进 AttemptScope", scopeCode.contains("handoffOwnership"))

        val activeObservation = functionBody(controllerCode, "private fun isActiveObservation(")
        assertTrue("实际提取：$activeObservation", activeObservation.contains("ReceiverDetectionRuntime.isCurrent(observation)"))
        assertTrue("实际提取：$activeObservation", activeObservation.contains("activeReceiverObservations.isActive(observation)"))
        assertFalse("pending observation 卫生不能折进当前轮 scope", activeObservation.contains("scope.isActive"))
    }

    @Test
    fun clientIdentityChecksRemainForPhase4() {
        val code = controllerCode.replace(Regex("""\s+"""), " ")
        val planFactoryCode =
            KotlinSource
                .scan(SourceTree.mainKotlinFiles.getValue("session/AttemptScreenPlanFactory.kt").readText())
                .code
                .replace(Regex("""\s+"""), " ")
        val mediaStartupCode =
            KotlinSource
                .scan(SourceTree.mainKotlinFiles.getValue("session/AttemptMediaStartup.kt").readText())
                .code
                .replace(Regex("""\s+"""), " ")
        val dashboardGuard =
            "connectionSession.handoffCancelled(attempt) || currentClient !== client || videoSender !== sessionVideoSender"
        val identityPattern = Regex("""currentClient (===|!==) client""")
        val identityChecks = identityPattern.findAll(code.replace(dashboardGuard, "")).count()
        val planFactoryIdentityChecks = Regex("""port\.isCurrentClient\(\)""").findAll(planFactoryCode).count()
        val mediaStartupIdentityChecks = Regex("""port\.isCurrentClient\(client\)""").findAll(mediaStartupCode).count()
        assertEquals("SessionController 保留 10 处 client 身份检查（含宽屏回退）", 10, identityChecks)
        assertEquals("AttemptScreenPlanFactory 承接 2 处 client 身份检查（含 port.isCurrentClient 委托）", 2, planFactoryIdentityChecks)
        assertEquals("AttemptMediaStartup 承接 1 处 client 身份检查（含 port.isCurrentClient(client) 委托）", 1, mediaStartupIdentityChecks)
        assertEquals("仪表盘在发布前和编码器启动后都必须检查会话归属", 2, Regex(Regex.escape(dashboardGuard)).findAll(code).count())
    }
}
