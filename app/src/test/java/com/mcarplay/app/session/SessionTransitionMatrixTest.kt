package com.mcarplay.app.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Phase 4b matrix: assert the named high-risk branch and its action plan, not just terminal equality. */
class SessionTransitionMatrixTest {
    @Test
    fun repeatedStartDuringStreamingPreservesTheExistingSession() {
        val scope = Any()
        val client = Any()
        val identity = SessionIdentity(scope = scope, client = client, generation = 4)
        val result =
            transition(
                input(
                    phase = SessionPhase.STREAMING,
                    identity = identity,
                    event =
                        SessionEvent.StartRequested(
                            identity = identity,
                            alreadyRunning = true,
                            sessionStarting = false,
                            teardownPending = false,
                        ),
                ),
            )

        assertEquals(SessionTransitionBranch.START_DUPLICATE, result.branch)
        assertEquals(SessionPhase.STREAMING, result.nextPhase)
        assertEquals(setOf(SessionAction.PRESERVE_RUNNING_SESSION), result.actions)
        assertSame(scope, identity.scope)
        assertSame(client, identity.client)
    }

    @Test
    fun oldDuplicateAndLateEndpointsHitDistinctBranchesAndPlans() {
        val oldEndpoint =
            transition(
                input(
                    event =
                        endpoint(
                            observationCurrent = false,
                            refreshCredentials = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ENDPOINT_STALE, oldEndpoint.branch)
        assertEquals(setOf(SessionAction.IGNORE_STALE_ENDPOINT), oldEndpoint.actions)

        val duplicateWhileStreaming =
            transition(
                input(
                    phase = SessionPhase.STREAMING,
                    event =
                        endpoint(
                            refreshCredentials = true,
                            streaming = true,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ENDPOINT_REDUNDANT_STREAM, duplicateWhileStreaming.branch)
        assertEquals(
            setOf(SessionAction.REFRESH_ENDPOINT_CREDENTIALS, SessionAction.IGNORE_REDUNDANT_ENDPOINT),
            duplicateWhileStreaming.actions,
        )
        assertEquals(SessionPhase.STREAMING, duplicateWhileStreaming.nextPhase)

        val samePairingSlot =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    event =
                        endpoint(
                            refreshCredentials = true,
                            samePairingSlot = true,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ENDPOINT_PAIRING_MERGE, samePairingSlot.branch)
        assertEquals(
            setOf(SessionAction.REFRESH_ENDPOINT_CREDENTIALS, SessionAction.MERGE_ENDPOINT_INTO_PAIRING_CLIENT),
            samePairingSlot.actions,
        )

        val differentObservationQueued =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    event =
                        endpoint(
                            refreshCredentials = true,
                            handoffBusyForPeer = true,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ENDPOINT_HANDOFF_QUEUE, differentObservationQueued.branch)
        assertEquals(
            setOf(SessionAction.REFRESH_ENDPOINT_CREDENTIALS, SessionAction.QUEUE_ENDPOINT_FOR_HANDOFF),
            differentObservationQueued.actions,
        )

        val lateAfterPairingFailure =
            transition(
                input(
                    phase = SessionPhase.AWAITING_ENDPOINT,
                    event = endpoint(refreshCredentials = true, endpointHasWifi = false),
                ),
            )
        assertEquals(SessionTransitionBranch.ENDPOINT_ADMITTED, lateAfterPairingFailure.branch)
        assertEquals(SessionPhase.AWAITING_ENDPOINT, lateAfterPairingFailure.nextPhase)
        assertEquals(
            setOf(SessionAction.REFRESH_ENDPOINT_CREDENTIALS, SessionAction.ACCEPT_ENDPOINT),
            lateAfterPairingFailure.actions,
        )

        val lateAfterBluetoothRetired =
            transition(
                input(
                    phase = SessionPhase.AWAITING_ENDPOINT,
                    event = endpoint(refreshCredentials = true, bluetoothActive = false),
                ),
            )
        assertEquals(SessionTransitionBranch.ENDPOINT_RETIRED, lateAfterBluetoothRetired.branch)
        assertEquals(
            setOf(SessionAction.REFRESH_ENDPOINT_CREDENTIALS, SessionAction.IGNORE_RETIRED_ENDPOINT),
            lateAfterBluetoothRetired.actions,
        )
    }

    @Test
    fun bluetoothLossBeforeWifiHandoffCancelsOnlyItsOwnerButLossAfterHandoffKeepsWifi() {
        val currentIdentity = SessionIdentity(scope = Any(), observation = "obs-a")
        val beforeWifi =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = currentIdentity,
                    event =
                        SessionEvent.SenderLinkClosed(
                            identity = currentIdentity,
                            keepNetworkByPolicy = false,
                            wifiHandoffDetached = false,
                            ownedHandoff = true,
                            teardownPending = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.LINK_CLOSE_CANCEL_OWNER, beforeWifi.branch)
        assertEquals(setOf(SessionAction.CANCEL_OWNED_ATTEMPT_AND_RELEASE_HANDOFF), beforeWifi.actions)
        assertEquals(SessionPhase.ESTABLISHING, beforeWifi.nextPhase)

        val afterWifi =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = currentIdentity,
                    event =
                        SessionEvent.SenderLinkClosed(
                            identity = currentIdentity,
                            keepNetworkByPolicy = false,
                            wifiHandoffDetached = true,
                            ownedHandoff = false,
                            teardownPending = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.LINK_CLOSE_KEEP_WIFI_DETACHED, afterWifi.branch)
        assertEquals(setOf(SessionAction.KEEP_WIFI_SESSION), afterWifi.actions)

        val receiverPolicy =
            transition(
                input(
                    phase = SessionPhase.STREAMING,
                    identity = currentIdentity,
                    event =
                        SessionEvent.SenderLinkClosed(
                            identity = currentIdentity,
                            keepNetworkByPolicy = true,
                            wifiHandoffDetached = false,
                            ownedHandoff = false,
                            teardownPending = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.LINK_CLOSE_KEEP_BY_POLICY, receiverPolicy.branch)
        assertEquals(setOf(SessionAction.KEEP_WIFI_SESSION), receiverPolicy.actions)
        assertEquals(SessionPhase.STREAMING, receiverPolicy.nextPhase)
    }

    @Test
    fun pairingFailureReplaysMatchingPendingEndpointExactlyOnce() {
        val scope = Any()
        val identity = SessionIdentity(scope = scope, observation = "obs-a")
        val result =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = identity,
                    event =
                        SessionEvent.AttemptEnded(
                            identity = SessionIdentity(scope = scope, observation = "obs-a"),
                            outcome = AttemptOutcome.PAIRING_FAILED,
                            scopeActive = true,
                            cancelled = false,
                            recovered = false,
                            pendingEndpoint = true,
                        ),
                ),
            )

        assertEquals(SessionTransitionBranch.ATTEMPT_END_REPLAY_PENDING, result.branch)
        assertEquals(SessionPhase.ESTABLISHING, result.nextPhase)
        assertEquals(setOf(SessionAction.REPLAY_PENDING_ENDPOINT_ONCE), result.actions)
    }

    @Test
    fun disconnectThenCancelledAttemptEndWithPendingEndpointCannotReplay() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 21)
        val disconnect =
            transition(
                input(
                    phase = SessionPhase.STREAMING,
                    identity = identity,
                    event = SessionEvent.DisconnectRequested(identity, alreadyStopping = false),
                ),
            )
        assertEquals(SessionTransitionBranch.DISCONNECT_BEGIN_STOP, disconnect.branch)
        assertEquals(setOf(SessionAction.BEGIN_STOP), disconnect.actions)

        val attemptEnd =
            transition(
                input(
                    phase = disconnect.nextPhase,
                    identity = identity,
                    event =
                        SessionEvent.AttemptEnded(
                            identity = identity,
                            outcome = AttemptOutcome.PAIRING_FAILED,
                            scopeActive = false,
                            cancelled = true,
                            recovered = false,
                            pendingEndpoint = true,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ATTEMPT_END_CANCELLED, attemptEnd.branch)
        assertEquals(SessionPhase.STOPPING, attemptEnd.nextPhase)
        assertEquals(setOf(SessionAction.FINISH_CURRENT_ATTEMPT), attemptEnd.actions)
    }

    @Test
    fun ctrlInviteDuringDisconnectUsesExistingStopGuardsAndCannotRestart() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 8)
        val result =
            transition(
                input(
                    phase = SessionPhase.STOPPING,
                    identity = identity,
                    event =
                        SessionEvent.CtrlInvite(
                            identity = identity,
                            cancelled = true,
                            disconnecting = true,
                            sessionStarting = false,
                            hasPendingEndpoint = true,
                            hasClient = true,
                            clientEnded = false,
                            streaming = true,
                            reconnectPolicyEnabled = true,
                        ),
                ),
            )

        assertEquals(SessionTransitionBranch.INVITE_STOP_GUARD, result.branch)
        assertEquals(SessionPhase.STOPPING, result.nextPhase)
        assertEquals(setOf(SessionAction.CHECK_EXISTING_STOP_GUARDS), result.actions)
    }

    @Test
    fun lateMediaReadyIsRejectedAcrossScopeClientOrGeneration() {
        val active = SessionIdentity(scope = Any(), client = Any(), generation = 12)
        val oldScopeEvent = SessionEvent.MediaReady(SessionIdentity(scope = Any(), client = active.client, generation = 12))
        val oldScope =
            transition(input(phase = SessionPhase.STREAMING, identity = active, event = oldScopeEvent))
        assertEquals(SessionTransitionBranch.MEDIA_READY_STALE, oldScope.branch)
        assertEquals(setOf(SessionAction.IGNORE_STALE_MEDIA_READY), oldScope.actions)
        assertEquals(SessionPhase.STREAMING, oldScope.nextPhase)

        val oldClientEvent = SessionEvent.MediaReady(SessionIdentity(scope = active.scope, client = Any(), generation = 12))
        val oldClient =
            transition(input(phase = SessionPhase.ESTABLISHING, identity = active, event = oldClientEvent))
        assertEquals(SessionTransitionBranch.MEDIA_READY_STALE, oldClient.branch)
        assertEquals(setOf(SessionAction.IGNORE_STALE_MEDIA_READY), oldClient.actions)

        val oldGenerationEvent = SessionEvent.MediaReady(SessionIdentity(scope = active.scope, client = active.client, generation = 11))
        val oldGeneration =
            transition(input(phase = SessionPhase.ESTABLISHING, identity = active, event = oldGenerationEvent))
        assertEquals(SessionTransitionBranch.MEDIA_READY_STALE, oldGeneration.branch)
        assertEquals(setOf(SessionAction.IGNORE_STALE_MEDIA_READY), oldGeneration.actions)

        val current =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = active,
                    event = SessionEvent.MediaReady(active),
                ),
            )
        assertEquals(SessionTransitionBranch.MEDIA_READY_CURRENT, current.branch)
        assertEquals(SessionPhase.STREAMING, current.nextPhase)
        assertEquals(setOf(SessionAction.MARK_MEDIA_READY), current.actions)
    }

    @Test
    fun oldAttemptEndCannotFinishOrReplayIntoTheCurrentScope() {
        val active = SessionIdentity(scope = Any(), client = Any(), generation = 22)
        val oldScopeResult =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = active,
                    event =
                        SessionEvent.AttemptEnded(
                            identity =
                                SessionIdentity(
                                    scope = Any(),
                                    client = active.client,
                                    generation = active.generation,
                                ),
                            outcome = AttemptOutcome.PAIRING_FAILED,
                            scopeActive = true,
                            cancelled = false,
                            recovered = false,
                            pendingEndpoint = true,
                        ),
                ),
            )

        assertEquals(SessionTransitionBranch.ATTEMPT_END_OLD_SCOPE, oldScopeResult.branch)
        assertEquals(SessionPhase.ESTABLISHING, oldScopeResult.nextPhase)
        assertEquals(setOf(SessionAction.IGNORE_OLD_ATTEMPT_END), oldScopeResult.actions)

        val oldGenerationResult =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = active,
                    event =
                        SessionEvent.AttemptEnded(
                            identity = SessionIdentity(scope = active.scope, client = active.client, generation = 21),
                            outcome = AttemptOutcome.OTHER_FAILURE,
                            scopeActive = true,
                            cancelled = false,
                            recovered = false,
                            pendingEndpoint = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ATTEMPT_END_OLD_SCOPE, oldGenerationResult.branch)
        assertEquals(setOf(SessionAction.IGNORE_OLD_ATTEMPT_END), oldGenerationResult.actions)

        val oldClientResult =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = active,
                    event =
                        SessionEvent.AttemptEnded(
                            identity = SessionIdentity(scope = active.scope, client = Any(), generation = 22),
                            outcome = AttemptOutcome.OTHER_FAILURE,
                            scopeActive = true,
                            cancelled = false,
                            recovered = false,
                            pendingEndpoint = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ATTEMPT_END_OLD_SCOPE, oldClientResult.branch)
        assertEquals(setOf(SessionAction.IGNORE_OLD_ATTEMPT_END), oldClientResult.actions)
    }

    @Test
    fun activityRecreationKeepsTheProcessSessionAndDisconnectMovesToStopping() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 31)
        val recreated =
            transition(
                input(
                    phase = SessionPhase.STREAMING,
                    identity = identity,
                    event = SessionEvent.ActivityRecreated(identity),
                ),
            )
        assertEquals(SessionTransitionBranch.ACTIVITY_RECREATE_ACTIVE, recreated.branch)
        assertEquals(SessionPhase.STREAMING, recreated.nextPhase)
        assertEquals(setOf(SessionAction.PRESERVE_PROCESS_SESSION), recreated.actions)

        val disconnected =
            transition(
                input(
                    phase = SessionPhase.STREAMING,
                    identity = identity,
                    event = SessionEvent.DisconnectRequested(identity, alreadyStopping = false),
                ),
            )
        assertEquals(SessionTransitionBranch.DISCONNECT_BEGIN_STOP, disconnected.branch)
        assertEquals(SessionPhase.STOPPING, disconnected.nextPhase)
        assertEquals(setOf(SessionAction.BEGIN_STOP), disconnected.actions)
    }

    @Test
    fun startDeferredAndFreshStartHitTheirOwnBranches() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 41)
        val deferred =
            transition(
                input(
                    phase = SessionPhase.STOPPING,
                    identity = identity,
                    event =
                        SessionEvent.StartRequested(
                            identity = identity,
                            alreadyRunning = false,
                            sessionStarting = false,
                            teardownPending = true,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.START_DEFERRED, deferred.branch)
        assertEquals(SessionPhase.STOPPING, deferred.nextPhase)
        assertEquals(setOf(SessionAction.DEFER_START_UNTIL_STOP_COMPLETES), deferred.actions)

        val fresh =
            transition(
                input(
                    phase = SessionPhase.IDLE,
                    identity = identity,
                    event =
                        SessionEvent.StartRequested(
                            identity = identity,
                            alreadyRunning = false,
                            sessionStarting = false,
                            teardownPending = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.START_NEW, fresh.branch)
        assertEquals(SessionPhase.LISTENING, fresh.nextPhase)
        assertEquals(setOf(SessionAction.START_SESSION), fresh.actions)
    }

    @Test
    fun cancelledLateEndpointIsIgnoredBeforeAnyCredentialRefresh() {
        val cancelled =
            transition(
                input(
                    event = endpoint(refreshCredentials = true, cancelled = true),
                ),
            )
        assertEquals(SessionTransitionBranch.ENDPOINT_CANCELLED, cancelled.branch)
        assertEquals(setOf(SessionAction.IGNORE_CANCELLED_ENDPOINT), cancelled.actions)
    }

    @Test
    fun linkCloseTeardownAndNonOwnerProduceTheSameIgnoreActionOnDistinctBranches() {
        val identity = SessionIdentity(scope = Any(), observation = "obs-link")
        val duringTeardown =
            transition(
                input(
                    identity = identity,
                    event =
                        SessionEvent.SenderLinkClosed(
                            identity = identity,
                            keepNetworkByPolicy = false,
                            wifiHandoffDetached = false,
                            ownedHandoff = false,
                            teardownPending = true,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.LINK_CLOSE_TEARDOWN, duringTeardown.branch)
        assertEquals(setOf(SessionAction.IGNORE_NON_OWNER_LINK_CLOSE), duringTeardown.actions)

        val nonOwner =
            transition(
                input(
                    identity = identity,
                    event =
                        SessionEvent.SenderLinkClosed(
                            identity = identity,
                            keepNetworkByPolicy = false,
                            wifiHandoffDetached = false,
                            ownedHandoff = false,
                            teardownPending = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.LINK_CLOSE_IGNORE_NON_OWNER, nonOwner.branch)
        assertEquals(setOf(SessionAction.IGNORE_NON_OWNER_LINK_CLOSE), nonOwner.actions)
    }

    @Test
    fun attemptEndFinishCancelledAndMissingClientIdentityStayAttributable() {
        val scope = Any()
        val client = Any()
        val active = SessionIdentity(scope = scope, client = client, generation = 51)
        val finish =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = active,
                    event =
                        SessionEvent.AttemptEnded(
                            identity = active,
                            outcome = AttemptOutcome.OTHER_FAILURE,
                            scopeActive = true,
                            cancelled = false,
                            recovered = false,
                            pendingEndpoint = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ATTEMPT_END_FINISH, finish.branch)
        assertEquals(setOf(SessionAction.FINISH_CURRENT_ATTEMPT), finish.actions)

        val guarded =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = active,
                    event =
                        SessionEvent.AttemptEnded(
                            identity = active,
                            outcome = AttemptOutcome.OTHER_FAILURE,
                            scopeActive = false,
                            cancelled = true,
                            recovered = false,
                            pendingEndpoint = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ATTEMPT_END_CANCELLED, guarded.branch)
        assertEquals(setOf(SessionAction.FINISH_CURRENT_ATTEMPT), guarded.actions)

        // 本轮从未产出 client：identityComplete=false 时只按 scope 归属，不把缺失 client 当成老轮。
        val missingClient =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = active,
                    event =
                        SessionEvent.AttemptEnded(
                            identity = SessionIdentity(scope = scope, client = Any(), generation = 52),
                            outcome = AttemptOutcome.OTHER_FAILURE,
                            scopeActive = true,
                            cancelled = false,
                            recovered = false,
                            pendingEndpoint = false,
                            identityComplete = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ATTEMPT_END_FINISH, missingClient.branch)
        assertEquals(setOf(SessionAction.FINISH_CURRENT_ATTEMPT), missingClient.actions)

        // 老 scope 即使 client 缺失也必须归老轮，不能误结束当前轮。
        val oldScopeMissingClient =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = active,
                    event =
                        SessionEvent.AttemptEnded(
                            identity = SessionIdentity(scope = Any(), client = null, generation = null),
                            outcome = AttemptOutcome.OTHER_FAILURE,
                            scopeActive = true,
                            cancelled = false,
                            recovered = false,
                            pendingEndpoint = false,
                            identityComplete = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.ATTEMPT_END_OLD_SCOPE, oldScopeMissingClient.branch)
        assertEquals(setOf(SessionAction.IGNORE_OLD_ATTEMPT_END), oldScopeMissingClient.actions)
    }

    @Test
    fun ctrlInviteExceptionBranchesIncludingWifiHandoffHitTheirActions() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 61)

        fun invite(
            cancelled: Boolean = false,
            disconnecting: Boolean = false,
            sessionStarting: Boolean = false,
            hasPendingEndpoint: Boolean = false,
            hasClient: Boolean = true,
            clientEnded: Boolean = false,
            streaming: Boolean = false,
            reconnectPolicyEnabled: Boolean = false,
        ) = transition(
            input(
                phase = SessionPhase.ESTABLISHING,
                identity = identity,
                event =
                    SessionEvent.CtrlInvite(
                        identity = identity,
                        cancelled = cancelled,
                        disconnecting = disconnecting,
                        sessionStarting = sessionStarting,
                        hasPendingEndpoint = hasPendingEndpoint,
                        hasClient = hasClient,
                        clientEnded = clientEnded,
                        streaming = streaming,
                        reconnectPolicyEnabled = reconnectPolicyEnabled,
                    ),
            ),
        )

        // B-9：无 client 但有暂存端点 -> 真正执行邀请入网交接。
        val wifiHandoff = invite(hasClient = false, hasPendingEndpoint = true)
        assertEquals(SessionTransitionBranch.INVITE_START_WIFI_HANDOFF, wifiHandoff.branch)
        assertEquals(setOf(SessionAction.START_INVITED_WIFI_HANDOFF), wifiHandoff.actions)

        val unowned = invite(hasClient = false)
        assertEquals(SessionTransitionBranch.INVITE_IGNORE_UNOWNED, unowned.branch)
        assertEquals(setOf(SessionAction.IGNORE_UNOWNED_INVITE), unowned.actions)

        val deferred = invite()
        assertEquals(SessionTransitionBranch.INVITE_DEFER_TO_ATTEMPT, deferred.branch)
        assertEquals(setOf(SessionAction.DEFER_INVITE_TO_CURRENT_ATTEMPT), deferred.actions)

        val started = invite(sessionStarting = true)
        assertEquals(SessionTransitionBranch.INVITE_DEFER_TO_ATTEMPT, started.branch)
        assertEquals(setOf(SessionAction.DEFER_INVITE_TO_CURRENT_ATTEMPT), started.actions)

        val reconnect = invite(clientEnded = true)
        assertEquals(SessionTransitionBranch.INVITE_RECONNECT_ENDED, reconnect.branch)
        assertEquals(setOf(SessionAction.RECONNECT_ENDED_SESSION), reconnect.actions)

        val streamingPolicy = invite(streaming = true, reconnectPolicyEnabled = true)
        assertEquals(SessionTransitionBranch.INVITE_STREAMING_POLICY, streamingPolicy.branch)
        assertEquals(setOf(SessionAction.DELEGATE_STREAMING_INVITE_POLICY), streamingPolicy.actions)

        val streamingPreserve = invite(streaming = true)
        assertEquals(SessionTransitionBranch.INVITE_STREAMING_PRESERVE, streamingPreserve.branch)
        assertEquals(setOf(SessionAction.PRESERVE_STREAMING_SESSION), streamingPreserve.actions)
    }

    @Test
    fun disconnectWhileStoppingAndIdleActivityRecreationHitTheirBranches() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 71)
        val alreadyStopping =
            transition(
                input(
                    phase = SessionPhase.STOPPING,
                    identity = identity,
                    event = SessionEvent.DisconnectRequested(identity, alreadyStopping = true),
                ),
            )
        assertEquals(SessionTransitionBranch.DISCONNECT_ALREADY_STOPPING, alreadyStopping.branch)
        assertEquals(setOf(SessionAction.PRESERVE_STOPPING_SESSION), alreadyStopping.actions)
        assertEquals(SessionPhase.STOPPING, alreadyStopping.nextPhase)

        val idleRecreate =
            transition(
                input(
                    phase = SessionPhase.IDLE,
                    identity = identity,
                    event = SessionEvent.ActivityRecreated(identity),
                ),
            )
        assertEquals(SessionTransitionBranch.ACTIVITY_RECREATE_IDLE, idleRecreate.branch)
        assertEquals(setOf(SessionAction.KEEP_IDLE_SESSION), idleRecreate.actions)
        assertEquals(SessionPhase.IDLE, idleRecreate.nextPhase)
    }

    @Test
    fun endpointEarlyExitsHitDistinctRejectBranchesWithTheirOwnActions() {
        val noContext =
            transition(input(event = endpoint(contextAvailable = false, observationCurrent = false)))
        assertEquals(SessionTransitionBranch.ENDPOINT_NO_CONTEXT, noContext.branch)
        assertEquals(setOf(SessionAction.IGNORE_ENDPOINT_WITHOUT_CONTEXT), noContext.actions)

        val reconnectBlocked =
            transition(input(event = endpoint(reconnectBlocked = true)))
        assertEquals(SessionTransitionBranch.ENDPOINT_RECONNECT_BLOCKED, reconnectBlocked.branch)
        assertEquals(setOf(SessionAction.IGNORE_ENDPOINT_WHILE_RECONNECT_BLOCKED), reconnectBlocked.actions)

        val ownershipLost =
            transition(input(event = endpoint(ownershipLost = true)))
        assertEquals(SessionTransitionBranch.ENDPOINT_OWNERSHIP_LOST, ownershipLost.branch)
        assertEquals(setOf(SessionAction.IGNORE_ENDPOINT_AFTER_OWNERSHIP_LOST), ownershipLost.actions)

        val admissionRejected =
            transition(input(event = endpoint(admissionRejected = true)))
        assertEquals(SessionTransitionBranch.ENDPOINT_ADMISSION_REJECTED, admissionRejected.branch)
        assertEquals(setOf(SessionAction.REJECT_ENDPOINT), admissionRejected.actions)

        val queued =
            transition(input(event = endpoint(handoffBusyForPeer = true)))
        assertEquals(SessionTransitionBranch.ENDPOINT_HANDOFF_QUEUE, queued.branch)
        assertEquals(setOf(SessionAction.QUEUE_ENDPOINT_FOR_HANDOFF), queued.actions)
    }

    @Test
    fun ctrlInviteStopGuardWinsOverPendingWhenDisconnecting() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 81)
        val result =
            transition(
                input(
                    phase = SessionPhase.ESTABLISHING,
                    identity = identity,
                    event =
                        SessionEvent.CtrlInvite(
                            identity = identity,
                            cancelled = false,
                            disconnecting = true,
                            sessionStarting = false,
                            hasPendingEndpoint = true,
                            hasClient = false,
                            clientEnded = false,
                            streaming = false,
                            reconnectPolicyEnabled = false,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.INVITE_STOP_GUARD, result.branch)
        assertEquals(setOf(SessionAction.CHECK_EXISTING_STOP_GUARDS), result.actions)
        assertEquals(SessionPhase.ESTABLISHING, result.nextPhase)
    }

    @Test
    fun ctrlInviteEndedClientDuringDisconnectStillHitsStopGuard() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 82)
        val result =
            transition(
                input(
                    phase = SessionPhase.STREAMING,
                    identity = identity,
                    event =
                        SessionEvent.CtrlInvite(
                            identity = identity,
                            cancelled = false,
                            disconnecting = true,
                            sessionStarting = false,
                            hasPendingEndpoint = false,
                            hasClient = true,
                            clientEnded = true,
                            streaming = true,
                            reconnectPolicyEnabled = true,
                        ),
                ),
            )
        assertEquals(SessionTransitionBranch.INVITE_STOP_GUARD, result.branch)
        assertEquals(setOf(SessionAction.CHECK_EXISTING_STOP_GUARDS), result.actions)
    }

    private fun input(
        phase: SessionPhase = SessionPhase.ESTABLISHING,
        identity: SessionIdentity = SessionIdentity(),
        event: SessionEvent,
    ) = SessionTransitionInput(phase = phase, currentIdentity = identity, event = event)

    private fun endpoint(
        observationCurrent: Boolean = true,
        cancelled: Boolean = false,
        refreshCredentials: Boolean = false,
        endpointHasWifi: Boolean = true,
        streaming: Boolean = false,
        samePairingSlot: Boolean = false,
        handoffBusyForPeer: Boolean = false,
        bluetoothActive: Boolean = true,
        contextAvailable: Boolean = true,
        reconnectBlocked: Boolean = false,
        admissionRejected: Boolean = false,
        ownershipLost: Boolean = false,
    ) = SessionEvent.EndpointObserved(
        identity = SessionIdentity(observation = "incoming"),
        observationCurrent = observationCurrent,
        cancelled = cancelled,
        late = true,
        refreshCredentials = refreshCredentials,
        endpointHasWifi = endpointHasWifi,
        streaming = streaming,
        samePairingSlot = samePairingSlot,
        handoffBusyForPeer = handoffBusyForPeer,
        bluetoothActive = bluetoothActive,
        contextAvailable = contextAvailable,
        reconnectBlocked = reconnectBlocked,
        admissionRejected = admissionRejected,
        ownershipLost = ownershipLost,
    )
}
