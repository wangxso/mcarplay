package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Phase 4b shadow stays behind the existing synchronous facade and cannot execute action plans. */
class Phase4bShadowSourceContractTest {
    private val controller: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    }

    private val connectionSession: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/ConnectionSession.kt").readText()).code
    }

    private val shadow: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/SessionShadow.kt").readText()).code
    }

    @Test
    fun controllerObservesTheRequiredDecisionSitesWithoutCreatingAnotherStateOwner() {
        val start = functionBody(controller, "fun startConnection(")
        val disconnect = functionBody(controller, "fun disconnect(")
        val linkClosed = functionBody(controller, "fun onSenderLinkClosed(")
        val lateEndpoint = functionBody(controller, "private fun onLateEndpoint(")
        val ctrlInvite = functionBody(controller, "private fun onCtrlInvite(")
        val firstFrame = functionBody(controller, "override fun onFirstVideoFrame()")
        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")

        listOf(start, disconnect, linkClosed, lateEndpoint, ctrlInvite, firstFrame, attemptEnd)
            .forEach { body -> assertTrue(body.contains("observeSessionShadow") || body.contains("observeEndpointShadow")) }
        assertTrue(attemptEnd.contains("SessionEvent.AttemptEnded"))
        assertTrue(controller.contains("val mediaConnectionGeneration = client.connectionGeneration"))
        assertTrue(controller.contains("generation = mediaConnectionGeneration"))
        assertTrue(controller.contains("sessionShadowPhase()"))
        assertTrue(controller.contains("@Synchronized\n    fun startConnection("))
        assertTrue(controller.contains("@Synchronized\n    fun disconnect("))
        assertFalse(controller.contains("SessionStateHolder"))
        assertFalse(controller.contains("var sessionPhase"))
    }

    @Test
    fun realEntriesExposeBoundedShadowTelemetryAndActualBranches() {
        val start = functionBody(controller, "fun startConnection(")
        val invite = functionBody(controller, "private fun onCtrlInvite(")
        val firstFrame = functionBody(controller, "override fun onFirstVideoFrame()")
        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")
        val shadowTelem = functionBody(controller, "private fun observeSessionShadow(")

        // P1：观察结果经现有日志/诊断面输出，事件/phase/动作差异均在行内。
        assertTrue(shadowTelem.contains("connectionSession.shadowTelemetry(observation)"))
        assertTrue(shadowTelem.contains("appendLog"))
        assertTrue(shadow.contains("fun describe()"))
        assertTrue(shadow.contains("MAX_TELEMETRY_LINES"))
        assertTrue(connectionSession.contains("fun shadowCoverage("))

        // 已知迟到首帧分歧通过真实入口可见。
        assertTrue(firstFrame.contains("SessionEvent.MediaReady"))
        assertTrue(firstFrame.contains("SessionAction.MARK_MEDIA_READY"))

        // P2：启动/邀请的 observed 动作在真实执行分支内记录，而不是复制预测输入。
        assertTrue(start.contains("var observedStartAction"))
        assertTrue(start.contains("SessionAction.PRESERVE_RUNNING_SESSION"))
        assertTrue(start.contains("SessionEvent.StartRequested"))
        assertTrue(invite.contains("observedInviteAction"))
        assertTrue(invite.contains("SessionAction.START_INVITED_WIFI_HANDOFF"))
        assertTrue(invite.contains("ScreenOwnership") || controller.contains("screenOwnership.onStreamingInvite(client)"))

        // P2：收尾身份取自本轮自己的 client，而不是重连后的 currentClient。
        assertTrue(attemptEnd.contains("var attemptClient: AirPlayClient?"))
        assertTrue(attemptEnd.contains("attemptClient = client"))
        assertTrue(attemptEnd.contains("client = attemptClient"))
        assertTrue(attemptEnd.contains("identityComplete"))
    }

    @Test
    fun theEightEventClassesAllHaveExceptionBranchCoverageInTheMatrix() {
        val matrix =
            KotlinSource
                .scan(
                    File(SourceTree.repoRoot, "app/src/test/java/com/mcarplay/app/session/SessionTransitionMatrixTest.kt")
                        .readText(),
                ).code
        // 八类事件各自至少一条异常/边界分支被具名断言（B-9 邀请入网交接包含在内）。
        listOf(
            "START_DEFERRED",
            "START_DUPLICATE",
            "ENDPOINT_STALE",
            "ENDPOINT_CANCELLED",
            "ENDPOINT_RETIRED",
            "ENDPOINT_REDUNDANT_STREAM",
            "ENDPOINT_HANDOFF_QUEUE",
            "LINK_CLOSE_TEARDOWN",
            "LINK_CLOSE_KEEP_BY_POLICY",
            "LINK_CLOSE_CANCEL_OWNER",
            "ATTEMPT_END_OLD_SCOPE",
            "ATTEMPT_END_REPLAY_PENDING",
            "ATTEMPT_END_FINISH",
            "INVITE_STOP_GUARD",
            "INVITE_START_WIFI_HANDOFF",
            "INVITE_RECONNECT_ENDED",
            "INVITE_STREAMING_POLICY",
            "MEDIA_READY_STALE",
            "DISCONNECT_ALREADY_STOPPING",
            "ACTIVITY_RECREATE_ACTIVE",
            "ACTIVITY_RECREATE_IDLE",
        ).forEach { branch -> assertTrue("matrix must name $branch", matrix.contains(branch)) }
    }

    @Test
    fun shadowReturnsPredictionsButContainsNoProductionActionDispatch() {
        assertTrue(shadow.contains("transition(input)"))
        assertTrue(shadow.contains("SessionShadowObservation("))
        listOf("Bg.run(", "disconnect(", "startConnection(", "client.stop(", "sender.stop(", "Socket(", "connect(")
            .forEach { forbidden -> assertFalse("shadow must not execute $forbidden", shadow.contains(forbidden)) }
        assertTrue(connectionSession.contains("fun observeShadow("))
        assertTrue(connectionSession.contains("shadow.observe(input, observedPhase, observedActions)"))
    }

    @Test
    fun sharedDisconnectStillUsesTheOriginalRemoteUsbCleanupTail() {
        val disconnect = functionBody(controller, "fun disconnect(")
        assertTrue(disconnect.contains("usbMediaEndpoint = null"))
        assertTrue(disconnect.contains("cleanupUsbMedia = usbCleanup"))
        assertTrue(disconnect.contains("disconnectTail.enqueue("))
        assertEquals(1, Regex("disconnectTail\\.enqueue\\(").findAll(disconnect).count())
        assertTrue(disconnect.contains("retireSession(closeClient = false, preserveScreenSocket = true)"))
    }

    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "找不到函数 $signature" }
        val open = source.indexOf('{', start)
        check(open > start) { "$signature 没有函数体" }
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, index + 1)
                }
            }
        }
        error("$signature 的函数体没有闭合")
    }
}
