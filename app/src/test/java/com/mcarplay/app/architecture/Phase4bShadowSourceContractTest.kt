package com.mcarplay.app.architecture

import com.mcarplay.app.CompletionState
import com.mcarplay.app.NamedTasks
import com.mcarplay.app.TeardownCoordination
import com.mcarplay.app.observedCtrlInviteAction
import com.mcarplay.app.roundFor
import com.mcarplay.app.session.SessionAction
import com.mcarplay.app.session.SessionEvent
import com.mcarplay.app.session.SessionIdentity
import com.mcarplay.app.session.SessionPhase
import com.mcarplay.app.session.SessionShadow
import com.mcarplay.app.session.SessionShadowCoverage
import com.mcarplay.app.session.SessionTransitionBranch
import com.mcarplay.app.session.SessionTransitionInput
import com.mcarplay.app.session.transition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch

/** Phase 4b commits through one state holder while the shadow remains a read-only comparison path. */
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

    private val stateHolder: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/SessionStateHolder.kt").readText()).code
    }

    @Test
    fun lifecycleReducerBranchesAreCoveredAndTerminalCommitPrecedesReopeningHandoffs() {
        val scope = Any()
        val client = Any()
        val observation = Any()
        val currentIdentity = SessionIdentity(scope = scope, observation = observation, client = client, generation = 2L)

        fun branch(
            phase: SessionPhase,
            event: SessionEvent,
        ): SessionTransitionBranch = transition(SessionTransitionInput(phase, currentIdentity, event)).branch

        assertEquals(
            SessionTransitionBranch.INVITE_STALE,
            branch(
                SessionPhase.ESTABLISHING,
                SessionEvent.CtrlInvite(
                    identity = currentIdentity.copy(observation = Any()),
                    cancelled = false,
                    disconnecting = false,
                    sessionStarting = false,
                    hasPendingEndpoint = false,
                    hasClient = true,
                    clientEnded = false,
                    streaming = false,
                    reconnectPolicyEnabled = false,
                ),
            ),
        )
        assertEquals(
            SessionTransitionBranch.ROUND_RESET,
            branch(SessionPhase.STREAMING, SessionEvent.RoundReset(currentIdentity)),
        )
        assertEquals(
            SessionTransitionBranch.RECEIVER_ENDED,
            branch(SessionPhase.STREAMING, SessionEvent.ReceiverEnded(currentIdentity, bluetoothActive = true)),
        )
        assertEquals(
            SessionTransitionBranch.RECEIVER_END_OLD_SCOPE,
            branch(
                SessionPhase.STREAMING,
                SessionEvent.ReceiverEnded(
                    currentIdentity.copy(generation = 1L),
                    bluetoothActive = false,
                ),
            ),
        )
        assertEquals(
            SessionTransitionBranch.TEARDOWN_COMPLETED,
            branch(SessionPhase.STOPPING, SessionEvent.TeardownCompleted(SessionIdentity())),
        )

        val completed = CountDownLatch(1)
        val order = mutableListOf<String>()
        val state =
            object : CompletionState {
                override var completion: CountDownLatch? = completed
                    set(value) {
                        field = value
                        if (value == null) order += "completion-cleared"
                    }
                override val userStopGeneration: Long = 0L

                override fun setSessionActive(active: Boolean) = Unit

                override fun completeSessionState() {
                    order += "terminal-commit"
                }

                override fun allowNewHandoffs() {
                    order += "handoffs-opened"
                }
            }
        TeardownCoordination(Any(), state, NamedTasks { _, _ -> error("complete must not enqueue work") })
            .complete(completed) { order += "log-done" }

        assertEquals(listOf("terminal-commit", "handoffs-opened", "completion-cleared", "log-done"), order)
        assertEquals(0L, completed.count)
        assertNull(state.completion)
    }

    @Test
    fun controllerCommitsRequiredDecisionSitesThroughTheOnlyStateOwner() {
        val start = functionBody(controller, "fun startConnection(")
        val cancelConnecting = functionBody(controller, "fun cancelConnecting(")
        val disconnect = functionBody(controller, "fun disconnect(")
        val linkClosed = functionBody(controller, "fun onSenderLinkClosed(")
        val lateEndpoint = functionBody(controller, "private fun onLateEndpoint(")
        val ctrlInvite = functionBody(controller, "private fun onCtrlInvite(")
        val firstFrame = functionBody(controller, "override fun onFirstVideoFrame()")
        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")

        listOf(start, linkClosed, lateEndpoint, ctrlInvite, firstFrame, attemptEnd)
            .forEach { body -> assertTrue(body.contains("observeSessionShadow") || body.contains("observeEndpointShadow")) }
        assertTrue(disconnect.contains("commitSessionTransition("))
        assertTrue(disconnect.contains("recordSessionShadow("))
        assertTrue(attemptEnd.contains("SessionEvent.AttemptEnded"))
        assertTrue(controller.contains("val mediaConnectionGeneration = client.connectionGeneration"))
        assertTrue(controller.contains("generation = mediaConnectionGeneration"))
        assertTrue(controller.contains("private fun legacySessionPhase()"))
        assertTrue(controller.contains("sessionStateSnapshot(): SessionStateSnapshot = connectionSession.stateSnapshot()"))
        assertTrue(controller.contains("@Synchronized\n    fun startConnection("))
        assertTrue(controller.contains("@Synchronized\n    fun disconnect("))
        assertTrue(connectionSession.contains("private val stateHolder = SessionStateHolder()"))
        assertEquals(1, SourceTree.mainKotlinFiles.values.count { it.readText().contains("SessionStateHolder()") })
        assertFalse(controller.contains("SessionStateHolder()"))
        assertFalse(controller.contains("var sessionPhase"))

        assertTrue(cancelConnecting.contains("disconnect(context)"))
        assertTrue(start.indexOf("val startCommit") < start.indexOf("val diagnosticAttempt"))
        assertTrue(disconnect.indexOf("val disconnectCommit") < disconnect.indexOf("disconnectCompletion = completed"))
        assertTrue(disconnect.indexOf("val disconnectCommit") < disconnect.indexOf("retireSession("))

        val roundRetirement = SourceTree.mainKotlinFiles.getValue("RoundRetirement.kt").readText()
        val retire = functionBody(roundRetirement, "fun retire(")
        assertTrue(retire.indexOf("beforeRetire()") < retire.indexOf("slots.client?.let(actions::beginClient)"))
        assertFalse("per-round retirement must keep Bluetooth ownership", retire.contains("detachBluetooth"))

        val videoEnd = SourceTree.mainKotlinFiles.getValue("VideoEndedHandling.kt").readText()
        val handleVideoEnd = functionBody(videoEnd, "fun handle(capture:")
        assertTrue(handleVideoEnd.indexOf("actions.videoEndedTimeline(") < handleVideoEnd.indexOf("actions.mediaEnded("))

        val teardown = SourceTree.mainKotlinFiles.getValue("TeardownCoordination.kt").readText()
        val complete = functionBody(teardown, "fun complete(")
        assertTrue(complete.indexOf("state.completeSessionState()") < complete.indexOf("state.completion = null"))
        assertTrue(complete.indexOf("state.completeSessionState()") < complete.indexOf("captured.countDown()"))
    }

    @Test
    fun holderCommitsPhaseAndActionsAtomicallyWithoutOwningExternalIdentity() {
        val commit = functionBody(stateHolder, "fun commit(")
        val dispatch = functionBody(stateHolder, "fun commitAndDispatch(")
        assertTrue(stateHolder.contains("synchronized(lock) {"))
        assertTrue(commit.indexOf("transition(input)") < commit.indexOf("current = next"))
        assertTrue(commit.contains("SessionStateSnapshot("))
        assertTrue(commit.contains("lastDecision = decision"))
        assertFalse(stateHolder.contains("AttemptRegistry"))
        assertFalse(stateHolder.contains("RealAttemptScope"))
        assertTrue(dispatch.indexOf("val committed = commit(") < dispatch.indexOf("dispatch(committed)"))
        assertTrue(dispatch.indexOf("dispatch(committed)") < dispatch.indexOf("return committed"))

        val transition = SourceTree.mainKotlinFiles.getValue("session/SessionTransition.kt").readText()
        assertTrue(transition.contains("INVITE_STALE"))
        assertTrue(transition.contains("IGNORE_UNOWNED_INVITE"))

        val holderTests =
            File(SourceTree.repoRoot, "app/src/test/java/com/mcarplay/app/session/SessionStateHolderTest.kt").readText()
        listOf(
            "staleCallbacksCannotOverwriteTheNewClientsGeneration",
            "inviteFromAnOlderReceiverObservationCannotPromoteTheCurrentRoundToStreaming",
            "receiverEndFromAnOlderGenerationCannotRetireTheCurrentRound",
            "currentAttemptCleanupCannotClearAnEstablishedStreamingSession",
            "roundResetReceiverEndAndTerminalCompletionKeepDistinctBluetoothOwnership",
            "dispatchCallbackRunsAfterStateLockIsReleased",
        ).forEach { assertTrue("missing state holder regression $it", holderTests.contains("fun $it()")) }
    }

    @Test
    fun realEntriesExposeBoundedShadowTelemetryAndActualBranches() {
        val start = functionBody(controller, "fun startConnection(")
        val invite = functionBody(controller, "private fun onCtrlInvite(")
        val firstFrame = functionBody(controller, "override fun onFirstVideoFrame()")
        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")
        val shadowTelem = functionBody(controller, "private fun recordSessionShadow(")

        // P1：观察结果经现有日志/诊断面输出，事件/phase/动作差异均在行内。
        assertTrue(shadowTelem.contains("publishShadowTelemetry(observation)"))
        assertTrue(shadowTelem.contains("connectionSession.observeShadow("))
        assertTrue(shadow.contains("fun describe()"))
        assertTrue(shadow.contains("MAX_TELEMETRY_LINES"))
        assertTrue(connectionSession.contains("fun shadowCoverage("))
        val late = functionBody(controller, "private fun onLateEndpoint(")
        val admit = functionBody(controller, "private fun onCarPlayEndpoint(")
        val linkClosed = functionBody(controller, "fun onSenderLinkClosed(")
        assertTrue(late.contains("val lateShadowRound = connectionSession.shadowRound()"))
        assertTrue(late.contains("round = lateShadowRound"))
        assertTrue(admit.contains("val endpointShadowRound = shadowRound"))
        assertTrue(admit.contains("round = endpointShadowRound"))
        assertTrue(invite.contains("val inviteShadowRound = connectionSession.shadowRound()"))
        assertTrue(invite.contains("round = inviteShadowRound"))
        assertTrue(invite.contains("sessionShadowIdentity(observation = invite.observation)"))
        assertFalse(invite.contains("currentIdentity = identityAtInvite"))
        assertTrue(linkClosed.contains("val linkShadowRound = connectionSession.shadowRound()"))
        assertTrue(linkClosed.contains("round = linkShadowRound"))
        val endpointObserve = functionBody(controller, "private fun observeEndpointShadow(")
        assertTrue(controller.contains("round: Long,"))
        assertTrue(
            endpointObserve.contains("commitAndRecordSessionTransition(event, observedPhase, observedActions, currentIdentity, round)"),
        )

        // 已知迟到首帧分歧通过真实入口可见。
        assertTrue(firstFrame.contains("SessionEvent.MediaReady"))
        assertTrue(firstFrame.contains("SessionAction.MARK_MEDIA_READY"))

        // P2：启动/邀请的 observed 动作在真实执行分支内记录，而不是复制预测输入。
        assertTrue(start.contains("var observedStartAction"))
        assertTrue(start.contains("SessionAction.PRESERVE_RUNNING_SESSION"))
        assertTrue(start.contains("SessionEvent.StartRequested"))
        assertEquals(2, Regex("beginShadowRound\\(\\)").findAll(start).count())
        assertTrue(start.contains("round = deferredRound"))
        assertTrue(start.contains("round = startRound"))
        // begin 必须早于该轮的观察；把 begin 移到 observe 之后会让该顺序断言失败。
        assertTrue(
            start.indexOf("val deferredRound = connectionSession.beginShadowRound()") <
                start.indexOf("SessionEvent.StartRequested"),
        )
        assertTrue(
            start.indexOf("val startRound = if (alreadyRunning)") <
                start.indexOf("round = startRound"),
        )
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
    fun ctrlInviteExecutionUsesPendingReadAtTheBranchAndReportsDivergenceFromTheFrozenEvent() {
        val invite = functionBody(controller, "private fun onCtrlInvite(")
        // 事件构造用冻结快照，执行分支必须重新读取 pendingNow，并把 pendingNow 传给 continueOnInvitedWifi。
        assertEquals(2, Regex("pendingStartSessionEndpoint\\.get\\(\\)").findAll(invite).count())
        assertTrue(invite.contains("val pendingAtEvent = pendingStartSessionEndpoint.get()"))
        assertTrue(invite.contains("val pendingNow = pendingStartSessionEndpoint.get()"))
        assertTrue(invite.contains("observedCtrlInviteAction("))
        assertTrue(invite.contains("pendingNowAvailable = pendingNow != null"))
        assertTrue(invite.contains("continueOnInvitedWifi(pendingNow"))
        assertTrue(invite.contains("val inviteShadowRound = connectionSession.shadowRound()"))
        assertTrue(invite.contains("round = inviteShadowRound"))
        // stop guard 决定执行：只有 START 动作才允许启动交接，CHECK/GUARD 不会落到 continueOnInvitedWifi。
        assertTrue(invite.contains("action == SessionAction.START_INVITED_WIFI_HANDOFF && pendingNow != null"))

        // 旧实现用冻结 pending 决策：事件里没有 pending 时会漏启动；实际 pendingNow 存在时必须启动。
        val startWithActualPending =
            observedCtrlInviteAction(
                hasClient = false,
                clientEnded = false,
                streaming = false,
                reconnectPolicyEnabled = false,
                pendingNowAvailable = true,
                cancelled = false,
                disconnecting = false,
                sessionStarting = false,
            )
        assertEquals(SessionAction.START_INVITED_WIFI_HANDOFF, startWithActualPending)

        val staleFrozenPending =
            observedCtrlInviteAction(
                hasClient = false,
                clientEnded = false,
                streaming = false,
                reconnectPolicyEnabled = false,
                pendingNowAvailable = false,
                cancelled = false,
                disconnecting = false,
                sessionStarting = false,
            )
        assertEquals(SessionAction.IGNORE_UNOWNED_INVITE, staleFrozenPending)

        // stop guard 优先于 pending：disconnecting=true 时不得继续启动交接。
        val stopGuardWins =
            observedCtrlInviteAction(
                hasClient = false,
                clientEnded = false,
                streaming = false,
                reconnectPolicyEnabled = false,
                pendingNowAvailable = true,
                cancelled = false,
                disconnecting = true,
                sessionStarting = false,
            )
        assertEquals(SessionAction.CHECK_EXISTING_STOP_GUARDS, stopGuardWins)
        val helperSource = controller.substringAfter("internal fun observedCtrlInviteAction(").substringBefore("\n}\n")
        assertTrue(
            "stop guard must be checked before pending",
            helperSource.indexOf("disconnecting || cancelled") < helperSource.indexOf("pendingNowAvailable &&"),
        )
        assertTrue(
            "stop guard must be checked before hasClient branches",
            helperSource.indexOf("disconnecting || cancelled") < helperSource.indexOf("!hasClient"),
        )

        // ended client + disconnecting：真实 stop 状态必须压过 reconnect/streaming。
        val endedStopGuard =
            observedCtrlInviteAction(
                hasClient = true,
                clientEnded = true,
                streaming = true,
                reconnectPolicyEnabled = true,
                pendingNowAvailable = false,
                cancelled = false,
                disconnecting = true,
                sessionStarting = false,
            )
        assertEquals(SessionAction.CHECK_EXISTING_STOP_GUARDS, endedStopGuard)
        // 事件构造必须使用入口冻结的真实 stop 状态，不能硬编码 false。
        assertTrue(invite.contains("cancelled = cancelledAtInvite"))
        assertTrue(invite.contains("disconnecting = disconnectingAtInvite"))
        // hasClient 分支单独取块：no-client 分支的同名字符串不能替代该断言。
        val actionCalls = Regex("observedCtrlInviteAction\\(").findAll(invite).toList()
        assertEquals(2, actionCalls.size)
        val hasClientStart = actionCalls[1].range.first
        val hasClientBlock = invite.substring(hasClientStart, invite.indexOf("when (action)", hasClientStart))
        assertTrue(hasClientBlock.contains("clientEnded = clientEnded"))
        assertTrue(hasClientBlock.contains("cancelled = connectCancelled"))
        assertTrue(hasClientBlock.contains("disconnecting = isDisconnecting()"))
        assertTrue(invite.contains("SessionAction.RECONNECT_ENDED_SESSION -> scheduleInviteReconnect"))
        assertTrue(invite.contains("SessionAction.CHECK_EXISTING_STOP_GUARDS -> Unit"))

        // 冻结事件与执行事实不同：必须输出 DIVERGED，不能用同一快照伪造 MATCHED。
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 1)
        val frozenEvent =
            SessionEvent.CtrlInvite(
                identity = identity,
                cancelled = false,
                disconnecting = false,
                sessionStarting = false,
                hasPendingEndpoint = false,
                hasClient = false,
                clientEnded = false,
                streaming = false,
                reconnectPolicyEnabled = false,
            )
        val observation =
            SessionShadow().observe(
                SessionTransitionInput(
                    phase = SessionPhase.AWAITING_ENDPOINT,
                    currentIdentity = identity,
                    event = frozenEvent,
                ),
                observedPhase = SessionPhase.AWAITING_ENDPOINT,
                observedActions = setOf(startWithActualPending),
                round = 0L,
            )
        assertEquals(SessionShadowCoverage.DIVERGED, observation.coverage)
        assertEquals(setOf(SessionAction.IGNORE_UNOWNED_INVITE), observation.predictedActions)
        assertEquals(setOf(SessionAction.START_INVITED_WIFI_HANDOFF), observation.observedActions)
        assertNotNull(observation.describe().takeIf { it.contains("coverage=DIVERGED") })
    }

    @Test
    fun endpointAdmissionRecordsDistinctQueueRejectAndAcceptResultsAtEachExit() {
        val admit = functionBody(controller, "private fun onCarPlayEndpoint(")
        val late = functionBody(controller, "private fun onLateEndpoint(")

        // handoff RETAINED 现场记为 QUEUE。
        assertTrue(admit.contains("BeginResult.RETAINED"))
        assertTrue(admit.contains("SessionAction.QUEUE_ENDPOINT_FOR_HANDOFF"))
        // 交接 REJECTED、ownership 丢失、熔断、context 缺失都在各自早退现场记录真实结果。
        listOf(
            "contextAvailable = false",
            "reconnectBlocked = true",
            "admissionRejected = true",
            "ownershipLost = true",
            "SessionAction.IGNORE_ENDPOINT_WITHOUT_CONTEXT",
            "SessionAction.IGNORE_ENDPOINT_WHILE_RECONNECT_BLOCKED",
            "SessionAction.REJECT_ENDPOINT",
            "SessionAction.IGNORE_ENDPOINT_AFTER_OWNERSHIP_LOST",
        ).forEach { marker -> assertTrue("admission must observe $marker", admit.contains(marker)) }
        // 成功 ACCEPT 在生产入口记录，late 入口不再二次观察。
        assertTrue(admit.contains("SessionAction.ACCEPT_ENDPOINT"))
        assertTrue(admit.contains("return attemptRunner.joinWifi(attempt, ::startPreparedAttempt)"))
        assertFalse(late.contains("SessionAction.ACCEPT_ENDPOINT"))

        // P2：迟到路径已 rememberEndpointWifi，ACCEPT 观察必须带 REFRESH；非迟到路径不得误报。
        assertTrue(admit.contains("refreshCredentials = credentialsRefreshed"))
        var acceptCursor = admit.indexOf("action = SessionAction.ACCEPT_ENDPOINT")
        while (acceptCursor >= 0) {
            val refreshCursor = admit.indexOf("refreshCredentials = credentialsRefreshed", acceptCursor)
            assertTrue("ACCEPT observation must carry refresh fact", refreshCursor in (acceptCursor + 1)..(acceptCursor + 400))
            acceptCursor = admit.indexOf("action = SessionAction.ACCEPT_ENDPOINT", acceptCursor + 1)
        }
        assertTrue(controller.contains("shadowRound: Long,"))
        assertFalse(controller.contains("shadowRound: Long = connectionSession.shadowRound()"))
        assertTrue(late.contains("val lateShadowRound = connectionSession.shadowRound()"))
        assertTrue(late.contains("val lateCredentialsRefreshed = rememberEndpointWifi(endpoint)"))
        assertTrue(late.contains("credentialsRefreshed = lateCredentialsRefreshed"))
        assertTrue(late.contains("shadowRound = lateShadowRound"))
        // 回放点必须携带 pending/late 的出生事实。
        listOf(
            "shadowRound = pending.shadowRound",
            "credentialsRefreshed = pending.credentialsRefreshed",
            "shadowRound = late.shadowRound",
            "credentialsRefreshed = late.credentialsRefreshed",
            "credentialsRefreshed = endpointWifiRefreshApplicable(wifi.ssid)",
        ).forEach { marker -> assertTrue("replay must carry $marker", controller.contains(marker)) }
        // 合并保留出生 round 与“至少发生过一次刷新”的事实。
        val mergePending = functionBody(controller, "private fun mergePendingEndpoints(")
        assertTrue(mergePending.contains("shadowRound = latest.shadowRound"))
        assertTrue(mergePending.contains("credentialsRefreshed = previous.credentialsRefreshed || latest.credentialsRefreshed"))
        assertTrue(mergePending.contains("previous.copy("))
        // 空 SSID / 占位标签不刷新；正常 SSID 才刷新。
        assertFalse(com.mcarplay.app.endpointWifiRefreshApplicable(""))
        assertFalse(com.mcarplay.app.endpointWifiRefreshApplicable(com.mcarplay.app.SessionController.INVITED_WIFI_LABEL))
        assertTrue(com.mcarplay.app.endpointWifiRefreshApplicable("CarSSID"))

        // 早退先 cancel/release，再异步观察；慢日志/抛异常不能改变 teardown。
        assertTrue(
            admit.indexOf("explicitStartScreenClaim.cancel(explicitStartScreenClaimLease)") <
                admit.indexOf("observeEndpointShadow("),
        )
        assertTrue(admit.indexOf("rejectPreAcquired()") < admit.indexOf("observeEndpointShadow("))
        // onLateEndpoint 的早退也先 cancel/释放，再观察；retired/merge 顺序必须在各自分支内成立。
        val retiredAt = late.indexOf("SessionAction.IGNORE_RETIRED_ENDPOINT")
        val retiredStart = late.lastIndexOf("if (bluetoothClient?.isRunning", retiredAt)
        val retiredBlock = late.substring(retiredStart, late.indexOf("return", retiredAt))
        assertTrue(
            retiredBlock.indexOf("explicitStartScreenClaim.cancel(claimLease)") in 0 until retiredBlock.indexOf("observeEndpointShadow("),
        )
        val mergeAt = late.indexOf("SessionAction.MERGE_ENDPOINT_INTO_PAIRING_CLIENT")
        val mergeStart = late.lastIndexOf("if (pendingEndpointUpdate.routeIfActive(", mergeAt)
        val mergeBlock = late.substring(mergeStart, late.indexOf("return", mergeAt))
        assertTrue(
            mergeBlock.indexOf("explicitStartScreenClaim.cancel(claimLease)") in 0 until mergeBlock.indexOf("observeEndpointShadow("),
        )
        assertFalse(late.contains("backgroundTelemetry"))
    }

    @Test
    fun mediaCallbackTelemetryUsesTheBoundedFifoAndRoundScopedToken() {
        val firstFrame = functionBody(controller, "override fun onFirstVideoFrame()")
        val publish = functionBody(controller, "private fun publishShadowTelemetry(")
        assertTrue(firstFrame.contains("round = mediaShadowRound"))
        assertFalse(firstFrame.contains("backgroundTelemetry"))
        assertTrue(controller.contains("val mediaShadowRound = attemptShadowRound"))
        assertFalse(controller.contains("val mediaShadowRound = connectionSession.shadowRound()"))
        // 独立有界单线程 FIFO；submit 失败释放 key，sink 异常在 worker 内隔离。
        assertTrue(controller.contains("ShadowTelemetryQueue(::appendLog)"))
        assertTrue(publish.contains("shadowTelemetryQueue.submit(line)"))
        assertTrue(publish.contains("releaseShadowTelemetry(observation)"))
        assertFalse(publish.contains("Bg.run("))
        assertTrue(shadow.contains("class ShadowTelemetryQueue("))
        assertTrue(shadow.contains("newSingleThreadExecutor"))
        assertTrue(shadow.contains("fun flush(timeoutMs: Long): Boolean"))
        assertTrue(shadow.contains("MAX_TELEMETRY_LINES"))
        assertTrue(shadow.contains("telemetryKeys.add(key)"))
        assertTrue(shadow.contains("releaseTelemetry"))
    }

    @Test
    fun disconnectFreezesFactsThenClosesAndObservesAsynchronously() {
        val disconnect = functionBody(controller, "fun disconnect(")
        val block = disconnect.indexOf("handoffOwnership.blockNewHandoffs()")
        val cancel = disconnect.indexOf("connectCancelled = true")
        val terminal = disconnect.indexOf("explicitStartScreenClaim.terminalDisconnect()")
        val observe = disconnect.indexOf("SessionEvent.DisconnectRequested")
        val record = disconnect.indexOf("recordSessionShadow(")
        val completion = disconnect.indexOf("disconnectCompletion = completed")
        assertTrue(block in 0 until completion)
        assertTrue(block in 0 until record)
        assertTrue(cancel in 0 until record)
        assertTrue(terminal in 0 until record)
        val begin = disconnect.indexOf("beginShadowRound()")
        assertTrue(begin in 0 until observe)
        assertTrue(begin in 0 until record)
        assertTrue(observe < record)
        assertTrue(disconnect.contains("round = disconnectRound"))
        assertTrue(disconnect.contains("alreadyStopping = alreadyStopping"))
        assertFalse(disconnect.contains("backgroundTelemetry"))
    }

    @Test
    fun attemptEndCarriesTheRoundFrozenAtAttemptCreation() {
        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")
        assertTrue(attemptEnd.contains("val attemptShadowRound = endpointShadowRound"))
        assertTrue(attemptEnd.contains("round = attemptShadowRound"))
        // token 不得在 Bg.run 真正启动时才读当前轮。
        val attemptStart = attemptEnd.indexOf("val attemptShadowRound = endpointShadowRound")
        val bgStart = attemptEnd.indexOf("Bg.run(")
        assertTrue(attemptStart in 0 until bgStart)
        assertFalse(attemptEnd.substring(0, bgStart).contains("connectionSession.shadowRound()"))
        assertTrue(attemptEnd.contains("attemptClient?.connectionGeneration"))
    }

    @Test
    fun disconnectHandoffBlockMakesInviteStartFutile() {
        val ownership =
            com.mcarplay.app.SessionHandoffOwnership(
                java.util.concurrent.atomic
                    .AtomicBoolean(false),
            )
        ownership.blockNewHandoffs()
        assertFalse(ownership.begin(observation = null))
        val invite = functionBody(controller, "private fun continueOnInvitedWifi(")
        assertTrue(invite.contains("handoffOwnership.begin("))
        assertTrue(invite.contains("if (isDisconnecting()"))
    }

    @Test
    fun asyncInviteAndAttemptReplaysCarryTheirBirthRound() {
        val watch = functionBody(controller, "private fun watchForPendingStartSession(")
        assertTrue(watch.contains("connectionSession.shadowRound() != pending.shadowRound"))
        assertTrue(watch.contains("continueOnInvitedWifi(pending, source, pending.shadowRound)"))
        assertTrue(watch.contains("shadowRound = pending.shadowRound"))
        assertTrue(watch.contains("isDisconnecting()"))

        val continueBody = functionBody(controller, "private fun continueOnInvitedWifi(")
        assertTrue(controller.contains("inviteRound: Long"))
        assertTrue(continueBody.contains("connectionSession.shadowRound() != inviteRound"))
        assertTrue(continueBody.contains("isDisconnecting()"))
        assertTrue(continueBody.contains("shadowRound = late?.shadowRound ?: pending.shadowRound"))

        val retry = functionBody(controller, "private fun scheduleInviteRetry(")
        assertTrue(controller.contains("private fun scheduleInviteRetry(\n        attempt: Attempt,\n        shadowRound: Long,"))
        assertTrue(retry.contains("connectionSession.shadowRound() == shadowRound"))
        assertTrue(retry.contains("shadowRound = shadowRound"))

        val ended = functionBody(controller, "private fun reconnectEndedSessionOnInvite(")
        assertTrue(ended.contains("connectionSession.shadowRound() != inviteRound"))
        assertTrue(ended.contains("shadowRound = inviteRound"))
        assertTrue(ended.contains("isDisconnecting()"))

        val streaming = functionBody(controller, "private fun reconnectOnStreamingInvite(")
        assertTrue(streaming.contains("connectionSession.shadowRound() != inviteRound"))
        assertTrue(streaming.contains("onCarPlayEndpoint(endpoint,"))
        assertTrue(streaming.contains("isDisconnecting()"))
        assertTrue(streaming.contains("shadowRound = inviteRound"))
        assertTrue(
            SourceTree.mainKotlinFiles
                .getValue("SessionController.kt")
                .readText()
                .contains("onCarPlayEndpoint(endpoint, \"推流中邀请重连\")"),
        )

        val invite = functionBody(controller, "private fun onCtrlInvite(")
        assertTrue(invite.contains("continueOnInvitedWifi(pendingNow,"))
        assertTrue(invite.contains("inviteShadowRound)"))
        assertTrue(invite.contains("scheduleInviteReconnect(client, invite, inviteShadowRound)"))
        assertTrue(invite.contains("streamingInviteShadowRound = inviteShadowRound"))

        val buffered = functionBody(controller, "private fun retryBufferedInvite(")
        assertTrue(buffered.contains("val snapshot = ctrlInviteEvidence"))
        assertTrue(buffered.contains("snapshot.evidence"))
        assertTrue(buffered.contains("snapshot.roundFor(invite)"))
        assertFalse(controller.contains("lastCtrlInviteShadowRound"))

        val wifi = functionBody(controller, "fun onWifiCredentials(")
        assertTrue(wifi.contains("shadowRound = pending.shadowRound"))
        assertTrue(wifi.contains("credentialsRefreshed = endpointWifiRefreshApplicable(wifi.ssid)"))
        assertTrue(functionBody(controller, "private fun finishFailedJoinHandoff(").contains("shadowRound = late.shadowRound"))
        assertTrue(functionBody(controller, "private fun continueWithLateEndpoint(").contains("shadowRound = late.shadowRound"))
        val wake = functionBody(controller, "private fun wakePendingHandoffs(")
        assertTrue(wake.contains("shadowRound = pending.shadowRound"))
        assertTrue(wake.contains("credentialsRefreshed = pending.credentialsRefreshed"))
        assertTrue(functionBody(controller, "private fun onLateEndpoint(").contains("shadowRound = lateShadowRound"))
    }

    @Test
    fun bufferedInviteSnapshotKeepsEvidenceAndRoundTogether() {
        val inviteA = com.mcarplay.app.CtrlInviteEvidence<Any>(1L, "target", "local", null)
        val inviteB = com.mcarplay.app.CtrlInviteEvidence<Any>(2L, "target", "local", null)
        val snapshot = com.mcarplay.app.CtrlInviteSnapshot(inviteA, 7L)
        assertEquals(7L, snapshot.roundFor(inviteA))
        assertNull(snapshot.roundFor(inviteB))
        assertNull((null as com.mcarplay.app.CtrlInviteSnapshot<Any>?).roundFor(inviteA))
    }

    @Test
    fun ctrlInvitePublishesOneSnapshotAndClearsStreamingReference() {
        val invite = functionBody(controller, "private fun onCtrlInvite(")
        val roundAt = invite.indexOf("val inviteShadowRound = connectionSession.shadowRound()")
        val evidenceAt = invite.indexOf("CtrlInviteEvidence(")
        assertTrue(roundAt in 0 until evidenceAt)
        assertTrue(invite.contains("ctrlInviteEvidence = CtrlInviteSnapshot(invite, inviteShadowRound)"))
        assertFalse(controller.contains("lastCtrlInviteShadowRound"))
        assertTrue(invite.contains("if (streamingAtInvite && reconnectOnInvite)"))
        assertTrue(
            invite.indexOf("if (streamingAtInvite && reconnectOnInvite)") <
                invite.indexOf("streamingInviteClient = client"),
        )
        val endedReconnect = functionBody(controller, "private fun reconnectEndedSessionOnInvite(")
        assertTrue(endedReconnect.contains("clearStreamingInvite()"))
        assertTrue(endedReconnect.indexOf("clearStreamingInvite()") < endedReconnect.indexOf("retireSession()"))
        val streamingReconnect = functionBody(controller, "private fun reconnectOnStreamingInvite(")
        assertTrue(streamingReconnect.contains("clearStreamingInvite(client)"))
        assertTrue(streamingReconnect.indexOf("clearStreamingInvite(client)") < streamingReconnect.indexOf("retireSession()"))
        // 通用退役路径也必须清空，覆盖正常退役、失败、重连和取消。
        val clearEndedScreen = functionBody(controller, "override fun clearEndedScreen()")
        assertTrue(clearEndedScreen.contains("clearStreamingInvite()"))
        assertTrue(clearEndedScreen.contains("mediaNavigationBridge.detach()"))
        assertTrue(
            clearEndedScreen.indexOf("mediaNavigationBridge.detach()") <
                clearEndedScreen.indexOf("clearStreamingInvite()"),
        )
        val retireRound = functionBody(controller, "override fun retireRound()")
        assertTrue(retireRound.contains("clearStreamingInvite()"))
        assertTrue(retireRound.indexOf("clearStreamingInvite()") < retireRound.indexOf("retireSession()"))
        assertTrue(functionBody(controller, "fun startConnection(").contains("clearStreamingInvite()"))
        assertTrue(functionBody(controller, "fun disconnect(").contains("clearStreamingInvite()"))
        val clear = functionBody(controller, "private fun clearStreamingInvite(")
        assertTrue(clear.contains("streamingInviteClient = null"))
        assertTrue(clear.contains("streamingInviteShadowRound = 0L"))
    }

    @Test
    fun shadowInviteCleanupRunsInsideTheCurrentRoundRetirementPath() {
        val roundRetirement =
            KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("RoundRetirement.kt").readText()).code
        val retire = functionBody(roundRetirement, "fun retire(")
        val clearEndedScreen = retire.indexOf("slots.clearEndedScreen()")
        val clearRecovery = retire.indexOf("slots.clearRecovery()")
        assertTrue(clearEndedScreen >= 0)
        assertTrue(clearRecovery >= 0)
        assertTrue(clearEndedScreen < clearRecovery)
        assertTrue(functionBody(controller, "override fun clearEndedScreen()").contains("clearStreamingInvite()"))
    }

    @Test
    fun lateContinueAndAttemptRetryBlocksCarryTheirOwnRoundAndRefresh() {
        val continueBody = functionBody(controller, "private fun continueOnInvitedWifi(")
        val lateStart = continueBody.indexOf("if (late != null)")
        val lateEnd = continueBody.indexOf("transferred = true", lateStart)
        val lateBlock = continueBody.substring(lateStart, lateEnd)
        assertTrue(lateBlock.contains("shadowRound = late.shadowRound"))
        assertTrue(lateBlock.contains("credentialsRefreshed = late.credentialsRefreshed"))
        val syntheticStart = continueBody.indexOf("handoffEndpoint,")
        val syntheticBlock = continueBody.substring(syntheticStart, continueBody.indexOf("transferred = true", syntheticStart))
        assertTrue(syntheticBlock.contains("shadowRound = late?.shadowRound ?: pending.shadowRound"))

        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")
        val retryStart = attemptEnd.indexOf("if (pending != null && scope.isActive)")
        val retryEnd = attemptEnd.indexOf("explicitStartScreenClaimRetries.finish", retryStart)
        val retryBlock = attemptEnd.substring(retryStart, retryEnd)
        assertTrue(retryBlock.contains("shadowRound = pending.shadowRound"))
        assertTrue(retryBlock.contains("credentialsRefreshed = pending.credentialsRefreshed"))
    }

    @Test
    fun lowLevelRoundHasNoSilentDefaults() {
        assertFalse(shadow.contains("round: Long = 0L"))
        assertFalse(shadow.contains("round: Long = roundToken"))
        assertTrue(shadow.contains("val round: Long,"))
        assertFalse(controller.contains("shadowRound: Long = 0L"))
        assertFalse(controller.contains("shadowRound: Long = connectionSession.shadowRound()"))
        assertFalse(controller.contains("shadowRound: Long = streamingInviteReplayRound"))
        assertTrue(controller.contains("private data class PendingCarPlayEndpoint("))
        assertTrue(controller.contains("val shadowRound: Long,"))
        assertTrue(controller.contains("shadowRound: Long,"))
    }

    @Test
    fun everyLateBranchDoesCleanupBeforeObserve() {
        val late = functionBody(controller, "private fun onLateEndpoint(")

        fun assertBlock(
            branchStart: String,
            actionMarker: String,
        ) {
            val start = late.indexOf(branchStart)
            assertTrue("missing branch $branchStart", start >= 0)
            val actionAt = late.indexOf(actionMarker, start)
            assertTrue("missing $actionMarker after $branchStart", actionAt >= 0)
            val end = late.indexOf("return", actionAt)
            val block = late.substring(start, end)
            val observeAt = block.indexOf("observeEndpointShadow(")
            assertTrue("$actionMarker observe missing", observeAt >= 0)
            listOf("explicitStartScreenClaim.cancel(", "rejectPreAcquired(", "releaseHandoff").forEach { cleanup ->
                val cleanupAt = block.indexOf(cleanup)
                if (cleanupAt >= 0) {
                    assertTrue("$cleanup must precede observe in $actionMarker", cleanupAt < observeAt)
                }
            }
        }
        assertBlock("if (!observationCurrent)", "SessionAction.IGNORE_STALE_ENDPOINT")
        assertBlock("if (connectCancelled)", "SessionAction.IGNORE_CANCELLED_ENDPOINT")
        assertBlock("if (videoSender?.isRunning == true)", "SessionAction.IGNORE_REDUNDANT_ENDPOINT")
        assertBlock("if (endpoint.observation != null &&", "SessionAction.IGNORE_STALE_ENDPOINT")
        assertBlock("if (pendingEndpointUpdate.routeIfActive(", "SessionAction.QUEUE_ENDPOINT_FOR_HANDOFF")
        assertBlock("if (pendingEndpointUpdate.routeIfActive(", "SessionAction.MERGE_ENDPOINT_INTO_PAIRING_CLIENT")
        assertBlock("if (bluetoothClient?.isRunning != true", "SessionAction.IGNORE_RETIRED_ENDPOINT")
    }

    @Test
    fun theEightEventClassesAndTheirExceptionTestsAreAllStillPresent() {
        val eventSource = SourceTree.mainKotlinFiles.getValue("session/SessionEvent.kt").readText()
        val matrixSource =
            File(SourceTree.repoRoot, "app/src/test/java/com/mcarplay/app/session/SessionTransitionMatrixTest.kt").readText()

        // 八类事件必须是真实构造函数；删除任一类都会失败。
        val constructors =
            listOf(
                "StartRequested",
                "EndpointObserved",
                "SenderLinkClosed",
                "AttemptEnded",
                "CtrlInvite",
                "MediaReady",
                "DisconnectRequested",
                "ActivityRecreated",
            )
        constructors.forEach { name ->
            assertTrue("SessionEvent must declare $name", eventSource.contains("data class $name("))
            assertTrue("matrix must construct SessionEvent.$name", matrixSource.contains("SessionEvent.$name("))
        }

        // 每个具名测试及其精确分支/关键动作仍存在；删除任一测试或改掉分支都会失败。
        val required =
            listOf(
                TestContract(
                    "repeatedStartDuringStreamingPreservesTheExistingSession",
                    listOf("START_DUPLICATE"),
                    listOf("PRESERVE_RUNNING_SESSION"),
                ),
                TestContract(
                    "oldDuplicateAndLateEndpointsHitDistinctBranchesAndPlans",
                    listOf(
                        "ENDPOINT_STALE",
                        "ENDPOINT_REDUNDANT_STREAM",
                        "ENDPOINT_PAIRING_MERGE",
                        "ENDPOINT_HANDOFF_QUEUE",
                        "ENDPOINT_ADMITTED",
                    ),
                    listOf(
                        "IGNORE_STALE_ENDPOINT",
                        "IGNORE_REDUNDANT_ENDPOINT",
                        "MERGE_ENDPOINT_INTO_PAIRING_CLIENT",
                        "QUEUE_ENDPOINT_FOR_HANDOFF",
                        "ACCEPT_ENDPOINT",
                    ),
                ),
                TestContract(
                    "bluetoothLossBeforeWifiHandoffCancelsOnlyItsOwnerButLossAfterHandoffKeepsWifi",
                    listOf("LINK_CLOSE_CANCEL_OWNER", "LINK_CLOSE_KEEP_WIFI_DETACHED", "LINK_CLOSE_KEEP_BY_POLICY"),
                    listOf("CANCEL_OWNED_ATTEMPT_AND_RELEASE_HANDOFF", "KEEP_WIFI_SESSION"),
                ),
                TestContract(
                    "pairingFailureReplaysMatchingPendingEndpointExactlyOnce",
                    listOf("ATTEMPT_END_REPLAY_PENDING"),
                    listOf("REPLAY_PENDING_ENDPOINT_ONCE"),
                ),
                TestContract(
                    "disconnectThenCancelledAttemptEndWithPendingEndpointCannotReplay",
                    listOf("DISCONNECT_BEGIN_STOP", "ATTEMPT_END_CANCELLED"),
                    listOf("BEGIN_STOP", "FINISH_CURRENT_ATTEMPT"),
                ),
                TestContract(
                    "ctrlInviteDuringDisconnectUsesExistingStopGuardsAndCannotRestart",
                    listOf("INVITE_STOP_GUARD"),
                    listOf("CHECK_EXISTING_STOP_GUARDS"),
                ),
                TestContract(
                    "lateMediaReadyIsRejectedAcrossScopeClientOrGeneration",
                    listOf("MEDIA_READY_STALE", "MEDIA_READY_CURRENT"),
                    listOf("IGNORE_STALE_MEDIA_READY", "MARK_MEDIA_READY"),
                ),
                TestContract(
                    "oldAttemptEndCannotFinishOrReplayIntoTheCurrentScope",
                    listOf("ATTEMPT_END_OLD_SCOPE"),
                    listOf("IGNORE_OLD_ATTEMPT_END"),
                ),
                TestContract(
                    "activityRecreationKeepsTheProcessSessionAndDisconnectMovesToStopping",
                    listOf("ACTIVITY_RECREATE_ACTIVE", "DISCONNECT_BEGIN_STOP"),
                    listOf("PRESERVE_PROCESS_SESSION", "BEGIN_STOP"),
                ),
                TestContract(
                    "startDeferredAndFreshStartHitTheirOwnBranches",
                    listOf("START_DEFERRED", "START_NEW"),
                    listOf("DEFER_START_UNTIL_STOP_COMPLETES", "START_SESSION"),
                ),
                TestContract(
                    "cancelledLateEndpointIsIgnoredBeforeAnyCredentialRefresh",
                    listOf("ENDPOINT_CANCELLED"),
                    listOf("IGNORE_CANCELLED_ENDPOINT"),
                ),
                TestContract(
                    "linkCloseTeardownAndNonOwnerProduceTheSameIgnoreActionOnDistinctBranches",
                    listOf("LINK_CLOSE_TEARDOWN", "LINK_CLOSE_IGNORE_NON_OWNER"),
                    listOf("IGNORE_NON_OWNER_LINK_CLOSE"),
                ),
                TestContract(
                    "attemptEndFinishCancelledAndMissingClientIdentityStayAttributable",
                    listOf("ATTEMPT_END_FINISH", "ATTEMPT_END_CANCELLED", "ATTEMPT_END_OLD_SCOPE"),
                    listOf("FINISH_CURRENT_ATTEMPT", "IGNORE_OLD_ATTEMPT_END"),
                ),
                TestContract(
                    "ctrlInviteExceptionBranchesIncludingWifiHandoffHitTheirActions",
                    listOf(
                        "INVITE_START_WIFI_HANDOFF",
                        "INVITE_IGNORE_UNOWNED",
                        "INVITE_DEFER_TO_ATTEMPT",
                        "INVITE_RECONNECT_ENDED",
                        "INVITE_STREAMING_POLICY",
                        "INVITE_STREAMING_PRESERVE",
                    ),
                    listOf(
                        "START_INVITED_WIFI_HANDOFF",
                        "IGNORE_UNOWNED_INVITE",
                        "DEFER_INVITE_TO_CURRENT_ATTEMPT",
                        "RECONNECT_ENDED_SESSION",
                        "DELEGATE_STREAMING_INVITE_POLICY",
                        "PRESERVE_STREAMING_SESSION",
                    ),
                ),
                TestContract(
                    "disconnectWhileStoppingAndIdleActivityRecreationHitTheirBranches",
                    listOf("DISCONNECT_ALREADY_STOPPING", "ACTIVITY_RECREATE_IDLE"),
                    listOf("PRESERVE_STOPPING_SESSION", "KEEP_IDLE_SESSION"),
                ),
                TestContract(
                    "ctrlInviteStopGuardWinsOverPendingWhenDisconnecting",
                    listOf("INVITE_STOP_GUARD"),
                    listOf("CHECK_EXISTING_STOP_GUARDS"),
                ),
                TestContract(
                    "ctrlInviteEndedClientDuringDisconnectStillHitsStopGuard",
                    listOf("INVITE_STOP_GUARD"),
                    listOf("CHECK_EXISTING_STOP_GUARDS"),
                ),
                TestContract(
                    "endpointEarlyExitsHitDistinctRejectBranchesWithTheirOwnActions",
                    listOf(
                        "ENDPOINT_NO_CONTEXT",
                        "ENDPOINT_RECONNECT_BLOCKED",
                        "ENDPOINT_OWNERSHIP_LOST",
                        "ENDPOINT_ADMISSION_REJECTED",
                        "ENDPOINT_HANDOFF_QUEUE",
                    ),
                    listOf(
                        "IGNORE_ENDPOINT_WITHOUT_CONTEXT",
                        "IGNORE_ENDPOINT_WHILE_RECONNECT_BLOCKED",
                        "IGNORE_ENDPOINT_AFTER_OWNERSHIP_LOST",
                        "REJECT_ENDPOINT",
                        "QUEUE_ENDPOINT_FOR_HANDOFF",
                    ),
                ),
            )
        required.forEach { contract ->
            val body = functionBody(matrixSource, "fun ${contract.name}(")
            contract.branches.forEach { branch ->
                assertTrue("${contract.name} must assert branch $branch", body.contains(branch))
            }
            contract.actions.forEach { action ->
                assertTrue("${contract.name} must assert action $action", body.contains(action))
            }
        }
        assertEquals(required.size, Regex("@Test").findAll(matrixSource).count())

        // ActivityRecreated 仍只有纯矩阵：生产控制器不得声称已接线。
        assertFalse(controller.contains("ActivityRecreated"))
    }

    private data class TestContract(
        val name: String,
        val branches: List<String>,
        val actions: List<String>,
    )

    @Test
    fun shadowOnlyComparesTheCommittedDecisionAndNeverExecutesProductionActions() {
        assertTrue(shadow.contains("transition(input)"))
        assertTrue(shadow.contains("SessionShadowObservation("))
        listOf("Bg.run(", "disconnect(", "startConnection(", "client.stop(", "sender.stop(", "Socket(", "connect(")
            .forEach { forbidden -> assertFalse("shadow must not execute $forbidden", shadow.contains(forbidden)) }
        assertTrue(connectionSession.contains("fun observeShadow("))
        assertTrue(connectionSession.contains("shadow.observe(input, observedPhase, observedActions, round)"))
        assertTrue(connectionSession.contains("shadow.observe(commit, observedPhase, observedActions, round)"))
        assertFalse(stateHolder.contains("appendLog("))
        assertFalse(stateHolder.contains("Bg.run("))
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
