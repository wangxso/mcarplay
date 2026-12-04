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
    )
}
