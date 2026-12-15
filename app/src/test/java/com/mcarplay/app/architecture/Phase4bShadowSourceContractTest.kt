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
import com.mcarplay.app.session.SessionTransitionBranch
import com.mcarplay.app.session.SessionTransitionInput
import com.mcarplay.app.session.transition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch

/** Phase 4b committed the reducer through one state holder; Phase 4d retired the shadow comparison path. */
class Phase4bShadowSourceContractTest {
    private val controller: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    }

    private val connectionSession: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("session/ConnectionSession.kt").readText()).code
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

        listOf(start, linkClosed, ctrlInvite, firstFrame, attemptEnd)
            .forEach { body -> assertTrue(body.contains("commitSessionTransition(")) }
        assertTrue(lateEndpoint.contains("commitEndpointDecision("))
        assertTrue(start.contains("SessionEvent.StartRequested"))
        assertTrue(linkClosed.contains("SessionEvent.SenderLinkClosed"))
        assertTrue(ctrlInvite.contains("SessionEvent.CtrlInvite"))
        assertTrue(firstFrame.contains("SessionEvent.MediaReady"))
        assertTrue(attemptEnd.contains("SessionEvent.AttemptEnded"))
        assertTrue(controller.contains("val mediaConnectionGeneration = client.connectionGeneration"))
        assertTrue(controller.contains("generation = mediaConnectionGeneration"))
        assertFalse(controller.contains("private fun legacySessionPhase()"))
        assertTrue(controller.contains("sessionStateSnapshot(): SessionStateSnapshot = connectionSession.stateSnapshot()"))
        assertTrue(controller.contains("@Synchronized\n    fun startConnection("))
        assertTrue(controller.contains("@Synchronized\n    fun disconnect("))
        assertTrue(connectionSession.contains("private val stateHolder = SessionStateHolder()"))
        assertTrue(connectionSession.contains("private val round = AtomicLong(0L)"))
        assertEquals(1, SourceTree.mainKotlinFiles.values.count { it.readText().contains("SessionStateHolder()") })
        assertFalse(controller.contains("SessionStateHolder()"))
        assertFalse(controller.contains("var sessionPhase"))

        assertTrue(cancelConnecting.contains("disconnect(context)"))
        assertTrue(start.indexOf("commitSessionTransition(") < start.indexOf("val diagnosticAttempt"))
        assertTrue(disconnect.indexOf("SessionEvent.DisconnectRequested") < disconnect.indexOf("disconnectCompletion = completed"))
        assertTrue(disconnect.indexOf("SessionEvent.DisconnectRequested") < disconnect.indexOf("retireSession("))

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
    fun realEntriesCommitAuthorityAtActualBranches() {
        val start = functionBody(controller, "fun startConnection(")
        val invite = functionBody(controller, "private fun onCtrlInvite(")
        val firstFrame = functionBody(controller, "override fun onFirstVideoFrame()")
        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")

        val late = functionBody(controller, "private fun onLateEndpoint(")
        val admit = functionBody(controller, "private fun onCarPlayEndpoint(")
        val linkClosed = functionBody(controller, "fun onSenderLinkClosed(")
        assertTrue(late.contains("val lateRound = connectionSession.roundToken()"))
        assertTrue(late.contains("round = lateRound"))
        assertTrue(controller.contains("round: Long,"))
        assertTrue(invite.contains("val inviteRound = connectionSession.roundToken()"))
        assertTrue(invite.contains("CtrlInviteSnapshot(invite, inviteRound)"))
        assertTrue(invite.contains("sessionIdentity(observation = invite.observation)"))
        assertTrue(linkClosed.contains("val linkIdentity = sessionIdentity(observation = observation)"))
        val endpointDecision = functionBody(controller, "private fun commitEndpointDecision(")
        assertTrue(endpointDecision.contains("SessionEvent.EndpointObserved("))
        assertTrue(endpointDecision.contains("commitSessionTransition(event, currentIdentity)"))

        // P2：启动/邀请的 observed 动作在真实执行分支内计算，而不是复制预测输入。
        assertTrue(start.contains("SessionEvent.StartRequested"))
        assertEquals(2, Regex("connectionSession\\.beginRound\\(\\)").findAll(start).count())
        assertTrue(
            start.indexOf("connectionSession.beginRound()") <
                start.indexOf("SessionEvent.StartRequested"),
        )
        assertTrue(invite.contains("observedInviteAction"))
        assertTrue(invite.contains("SessionAction.START_INVITED_WIFI_HANDOFF"))
        assertTrue(invite.contains("ScreenOwnership") || controller.contains("screenOwnership.onStreamingInvite(client)"))

        // P2：收尾身份取自本轮自己的 client，而不是重连后的 currentClient。
        assertTrue(attemptEnd.contains("var attemptClient: AirPlayClient?"))
        assertTrue(attemptEnd.contains("attemptClient = client"))
        assertTrue(attemptEnd.contains("client = attemptClient"))
        assertTrue(attemptEnd.contains("identityComplete"))

        // 旧首帧身份仍按本轮冻结 scope/client/generation 构造事件，再经唯一权威提交。
        assertTrue(firstFrame.contains("SessionEvent.MediaReady(mediaIdentity)"))
        assertTrue(firstFrame.contains("identityAtMediaReady"))
    }

    @Test
    fun ctrlInviteExecutionUsesPendingReadAtTheBranch() {
        val invite = functionBody(controller, "private fun onCtrlInvite(")
        // 事件构造用冻结快照，执行分支必须重新读取 pendingNow，并把 pendingNow 传给 continueOnInvitedWifi。
        assertEquals(2, Regex("pendingStartSessionEndpoint\\.get\\(\\)").findAll(invite).count())
        assertTrue(invite.contains("val pendingAtEvent = pendingStartSessionEndpoint.get()"))
        assertTrue(invite.contains("val pendingNow = pendingStartSessionEndpoint.get()"))
        assertTrue(invite.contains("observedCtrlInviteAction("))
        assertTrue(invite.contains("pendingNowAvailable = pendingNow != null"))
        assertTrue(invite.contains("continueOnInvitedWifi(pendingNow"))
        assertTrue(invite.contains("val inviteRound = connectionSession.roundToken()"))
        assertTrue(invite.contains("commitSessionTransition(inviteEvent)"))
        // stop guard 决定执行：只有 START 动作才允许启动交接，CHECK/GUARD 不会落到 continueOnInvitedWifi。
        assertTrue(invite.contains("action == SessionAction.START_INVITED_WIFI_HANDOFF && pendingNow != null"))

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
        assertTrue(invite.contains("cancelled = cancelledAtInvite"))
        assertTrue(invite.contains("disconnecting = disconnectingAtInvite"))
        val actionCalls = Regex("observedCtrlInviteAction\\(").findAll(invite).toList()
        assertEquals(2, actionCalls.size)
        val hasClientStart = actionCalls[1].range.first
        val hasClientBlock = invite.substring(hasClientStart, invite.indexOf("when (action)", hasClientStart))
        assertTrue(hasClientBlock.contains("clientEnded = clientEnded"))
        assertTrue(hasClientBlock.contains("cancelled = connectCancelled"))
        assertTrue(hasClientBlock.contains("disconnecting = isDisconnecting()"))
        assertTrue(invite.contains("SessionAction.RECONNECT_ENDED_SESSION -> scheduleInviteReconnect"))
        assertTrue(invite.contains("SessionAction.CHECK_EXISTING_STOP_GUARDS -> Unit"))
    }

    @Test
    fun endpointAdmissionRecordsDistinctQueueRejectAndAcceptResultsAtEachExit() {
        val admit = functionBody(controller, "private fun onCarPlayEndpoint(")
        val late = functionBody(controller, "private fun onLateEndpoint(")

        assertTrue(admit.contains("BeginResult.RETAINED"))
        assertTrue(admit.contains("pendingEndpointUpdate.mergeOrPut("))
        listOf(
            "contextAvailable = false",
            "reconnectBlocked = true",
            "admissionRejected = true",
            "ownershipLost = true",
        ).forEach { marker -> assertTrue("admission must record $marker", admit.contains(marker)) }
        assertTrue(admit.contains("commitEndpointDecision("))
        assertTrue(admit.contains("return attemptRunner.joinWifi(attempt, ::startPreparedAttempt)"))
        assertFalse(late.contains("SessionAction.ACCEPT_ENDPOINT"))

        assertTrue(admit.contains("refreshCredentials = credentialsRefreshed"))
        assertTrue(controller.contains("round: Long,"))
        assertFalse(controller.contains("round: Long = connectionSession.roundToken()"))
        assertTrue(late.contains("val lateRound = connectionSession.roundToken()"))
        assertTrue(late.contains("val lateCredentialsRefreshed = rememberEndpointWifi(endpoint)"))
        assertTrue(late.contains("credentialsRefreshed = lateCredentialsRefreshed"))
        assertTrue(late.contains("round = lateRound"))
        listOf(
            "round = pending.round",
            "credentialsRefreshed = pending.credentialsRefreshed",
            "round = late.round",
            "credentialsRefreshed = late.credentialsRefreshed",
            "credentialsRefreshed = endpointWifiRefreshApplicable(wifi.ssid)",
        ).forEach { marker -> assertTrue("replay must carry $marker", controller.contains(marker)) }
        val mergePending = functionBody(controller, "private fun mergePendingEndpoints(")
        assertTrue(mergePending.contains("round = latest.round"))
        assertTrue(mergePending.contains("credentialsRefreshed = previous.credentialsRefreshed || latest.credentialsRefreshed"))
        assertTrue(mergePending.contains("previous.copy("))
        assertFalse(com.mcarplay.app.endpointWifiRefreshApplicable(""))
        assertFalse(com.mcarplay.app.endpointWifiRefreshApplicable(com.mcarplay.app.SessionController.INVITED_WIFI_LABEL))
        assertTrue(com.mcarplay.app.endpointWifiRefreshApplicable("CarSSID"))

        // 早退先 cancel/release，再提交权威事件。
        assertTrue(
            admit.indexOf("explicitStartScreenClaim.cancel(explicitStartScreenClaimLease)") <
                admit.indexOf("commitEndpointDecision("),
        )
        assertTrue(admit.indexOf("rejectPreAcquired()") < admit.indexOf("commitEndpointDecision("))
        val retiredAt = late.indexOf("SessionAction.IGNORE_RETIRED_ENDPOINT")
        assertTrue(retiredAt < 0)
        val retiredBlockStart = late.indexOf("if (bluetoothClient?.isRunning != true")
        val retiredBlock = late.substring(retiredBlockStart, late.indexOf("return", retiredBlockStart))
        assertTrue(
            retiredBlock.indexOf("explicitStartScreenClaim.cancel(claimLease)") in 0 until retiredBlock.indexOf("commitEndpointDecision("),
        )
        val mergeAt = late.indexOf("if (pendingEndpointUpdate.routeIfActive(")
        val mergeBlock = late.substring(mergeAt, late.indexOf("return", mergeAt))
        assertTrue(
            mergeBlock.indexOf("explicitStartScreenClaim.cancel(claimLease)") in 0 until mergeBlock.indexOf("commitEndpointDecision("),
        )
        assertFalse(late.contains("backgroundTelemetry"))
    }

    @Test
    fun firstFrameCommitsMediaReadyWithoutShadowTelemetryQueue() {
        val firstFrame = functionBody(controller, "override fun onFirstVideoFrame()")
        assertTrue(firstFrame.contains("SessionEvent.MediaReady(mediaIdentity)"))
        assertTrue(firstFrame.contains("commitSessionTransition("))
        assertFalse(firstFrame.contains("backgroundTelemetry"))
        assertFalse(controller.contains("ShadowTelemetryQueue"))
        assertFalse(controller.contains("shadowTelemetryQueue"))
        assertFalse(controller.contains("mediaShadowRound"))
        assertFalse(controller.contains("attemptShadowRound"))
    }

    @Test
    fun disconnectFreezesFactsThenClosesAndCommits() {
        val disconnect = functionBody(controller, "fun disconnect(")
        val block = disconnect.indexOf("handoffOwnership.blockNewHandoffs()")
        val cancel = disconnect.indexOf("connectCancelled = true")
        val terminal = disconnect.indexOf("explicitStartScreenClaim.terminalDisconnect()")
        val begin = disconnect.indexOf("connectionSession.beginRound()")
        val commit = disconnect.indexOf("SessionEvent.DisconnectRequested")
        val completion = disconnect.indexOf("disconnectCompletion = completed")
        assertTrue(begin in 0 until commit)
        assertTrue(block in 0 until completion)
        assertTrue(cancel in 0 until completion)
        assertTrue(terminal in 0 until completion)
        assertTrue(disconnect.contains("alreadyStopping = alreadyStopping"))
        assertFalse(disconnect.contains("recordSessionShadow"))
        assertFalse(disconnect.contains("backgroundTelemetry"))
    }

    @Test
    fun attemptEndUsesItsOwnClientAndCommitsThroughAuthority() {
        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")
        assertTrue(attemptEnd.contains("SessionEvent.AttemptEnded("))
        assertTrue(attemptEnd.contains("attemptClient?.connectionGeneration"))
        assertTrue(attemptEnd.contains("commitSessionTransition("))
        assertFalse(attemptEnd.contains("shadowRound"))
        assertTrue(attemptEnd.contains("Bg.run("))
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
        assertTrue(watch.contains("connectionSession.roundToken() != pending.round"))
        assertTrue(watch.contains("continueOnInvitedWifi(pending, source, pending.round)"))
        assertTrue(watch.contains("round = pending.round"))
        assertTrue(watch.contains("isDisconnecting()"))

        val continueBody = functionBody(controller, "private fun continueOnInvitedWifi(")
        assertTrue(controller.contains("inviteRound: Long"))
        assertTrue(continueBody.contains("connectionSession.roundToken() != inviteRound"))
        assertTrue(continueBody.contains("isDisconnecting()"))
        assertTrue(continueBody.contains("round = late?.round ?: pending.round"))

        val retry = functionBody(controller, "private fun scheduleInviteRetry(")
        assertTrue(controller.contains("private fun scheduleInviteRetry(\n        attempt: Attempt,\n        round: Long,"))
        assertTrue(retry.contains("connectionSession.roundToken() == round"))
        assertTrue(retry.contains("round = round"))

        val ended = functionBody(controller, "private fun reconnectEndedSessionOnInvite(")
        assertTrue(ended.contains("connectionSession.roundToken() != inviteRound"))
        assertTrue(ended.contains("round = inviteRound"))
        assertTrue(ended.contains("isDisconnecting()"))

        val streaming = functionBody(controller, "private fun reconnectOnStreamingInvite(")
        assertTrue(streaming.contains("connectionSession.roundToken() != inviteRound"))
        assertTrue(streaming.contains("onCarPlayEndpoint(endpoint,"))
        assertTrue(streaming.contains("isDisconnecting()"))
        assertTrue(streaming.contains("round = inviteRound"))
        assertTrue(
            SourceTree.mainKotlinFiles
                .getValue("SessionController.kt")
                .readText()
                .contains("onCarPlayEndpoint(endpoint, \"推流中邀请重连\")"),
        )

        val invite = functionBody(controller, "private fun onCtrlInvite(")
        assertTrue(invite.contains("continueOnInvitedWifi(pendingNow,"))
        assertTrue(invite.contains("inviteRound)"))
        assertTrue(invite.contains("scheduleInviteReconnect(client, invite, inviteRound)"))
        assertTrue(invite.contains("streamingInviteRound = inviteRound"))

        val buffered = functionBody(controller, "private fun retryBufferedInvite(")
        assertTrue(buffered.contains("val snapshot = ctrlInviteEvidence"))
        assertTrue(buffered.contains("snapshot.evidence"))
        assertTrue(buffered.contains("snapshot.roundFor(invite)"))
        assertFalse(controller.contains("lastCtrlInviteShadowRound"))

        val wifi = functionBody(controller, "fun onWifiCredentials(")
        assertTrue(wifi.contains("round = pending.round"))
        assertTrue(wifi.contains("credentialsRefreshed = endpointWifiRefreshApplicable(wifi.ssid)"))
        assertTrue(functionBody(controller, "private fun finishFailedJoinHandoff(").contains("round = late.round"))
        assertTrue(functionBody(controller, "private fun continueWithLateEndpoint(").contains("round = late.round"))
        val wake = functionBody(controller, "private fun wakePendingHandoffs(")
        assertTrue(wake.contains("round = pending.round"))
        assertTrue(wake.contains("credentialsRefreshed = pending.credentialsRefreshed"))
        assertTrue(functionBody(controller, "private fun onLateEndpoint(").contains("round = lateRound"))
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
        val roundAt = invite.indexOf("val inviteRound = connectionSession.roundToken()")
        val evidenceAt = invite.indexOf("CtrlInviteEvidence(")
        assertTrue(roundAt in 0 until evidenceAt)
        assertTrue(invite.contains("ctrlInviteEvidence = CtrlInviteSnapshot(invite, inviteRound)"))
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
        assertTrue(clear.contains("streamingInviteRound = 0L"))
    }

    @Test
    fun inviteCleanupRunsInsideTheCurrentRoundRetirementPath() {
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
        assertTrue(lateBlock.contains("round = late.round"))
        assertTrue(lateBlock.contains("credentialsRefreshed = late.credentialsRefreshed"))
        val syntheticStart = continueBody.indexOf("handoffEndpoint,")
        val syntheticBlock = continueBody.substring(syntheticStart, continueBody.indexOf("transferred = true", syntheticStart))
        assertTrue(syntheticBlock.contains("round = late?.round ?: pending.round"))

        val attemptEnd = functionBody(controller, "fun startPreparedAttempt(facts: AttemptRunFacts)")
        val retryStart = attemptEnd.indexOf("if (pending != null && scope.isActive)")
        val retryEnd = attemptEnd.indexOf("explicitStartScreenClaimRetries.finish", retryStart)
        val retryBlock = attemptEnd.substring(retryStart, retryEnd)
        assertTrue(retryBlock.contains("round = pending.round"))
        assertTrue(retryBlock.contains("credentialsRefreshed = pending.credentialsRefreshed"))
    }

    @Test
    fun lowLevelRoundHasNoSilentDefaults() {
        assertFalse(controller.contains("round: Long = 0L"))
        assertFalse(controller.contains("round: Long = connectionSession.roundToken()"))
        assertFalse(controller.contains("round: Long = streamingInviteReplayRound"))
        assertTrue(controller.contains("private data class PendingCarPlayEndpoint("))
        assertTrue(controller.contains("val round: Long,"))
        assertTrue(controller.contains("round: Long,"))
    }

    @Test
    fun everyLateBranchDoesCleanupBeforeCommit() {
        val late = functionBody(controller, "private fun onLateEndpoint(")

        fun assertBlock(branchStart: String) {
            val start = late.indexOf(branchStart)
            assertTrue("missing branch $branchStart", start >= 0)
            val commitAt = late.indexOf("commitEndpointDecision(", start)
            assertTrue("missing commit after $branchStart", commitAt >= 0)
            val nextReturn = late.indexOf("return", commitAt)
            val block = late.substring(start, nextReturn)
            assertTrue(
                "commit must stay in $branchStart branch",
                block.indexOf("commitEndpointDecision(") >= 0,
            )
            listOf("explicitStartScreenClaim.cancel(", "rejectPreAcquired(", "releaseHandoff").forEach { cleanup ->
                val cleanupAt = block.indexOf(cleanup)
                if (cleanupAt >= 0) {
                    assertTrue("$cleanup must precede commit in $branchStart", cleanupAt < block.indexOf("commitEndpointDecision("))
                }
            }
        }
        assertBlock("if (!observationCurrent)")
        assertBlock("if (connectCancelled)")
        assertBlock("if (videoSender?.isRunning == true)")
        assertBlock("if (endpoint.observation != null &&")
        assertBlock("if (pendingEndpointUpdate.routeIfActive(")
        assertBlock("if (bluetoothClient?.isRunning != true")
    }

    @Test
    fun theEightEventClassesAndTheirExceptionTestsAreAllStillPresent() {
        val eventSource = SourceTree.mainKotlinFiles.getValue("session/SessionEvent.kt").readText()
        val matrixSource =
            File(SourceTree.repoRoot, "app/src/test/java/com/mcarplay/app/session/SessionTransitionMatrixTest.kt").readText()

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

        assertFalse(controller.contains("ActivityRecreated"))
    }

    @Test
    fun shadowTypesAndTelemetryAreRetired() {
        assertFalse(SourceTree.mainKotlinFiles.containsKey("session/SessionShadow.kt"))
        assertFalse(controller.contains("SessionShadow"))
        assertFalse(controller.contains("ShadowTelemetryQueue"))
        assertFalse(controller.contains("observeSessionShadow"))
        assertFalse(controller.contains("recordSessionShadow"))
        assertFalse(controller.contains("observeEndpointShadow"))
        assertFalse(controller.contains("shadowRound"))
        assertFalse(controller.contains("shadowCoverage"))
        assertFalse(connectionSession.contains("shadow"))
        assertFalse(stateHolder.contains("appendLog("))
        assertFalse(stateHolder.contains("Bg.run("))
        SourceTree.mainKotlinFiles
            .filterKeys { it.startsWith("session/") }
            .forEach { (path, file) ->
                val text = KotlinSource.scan(file.readText()).code
                assertFalse("$path still references SessionShadow", text.contains("SessionShadow"))
                assertFalse("$path still emits SHADOW telemetry", text.contains("SHADOW:"))
            }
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

    private data class TestContract(
        val name: String,
        val branches: List<String>,
        val actions: List<String>,
    )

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
