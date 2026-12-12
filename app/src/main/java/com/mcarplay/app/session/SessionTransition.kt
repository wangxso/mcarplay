package com.mcarplay.app.session

internal data class SessionTransitionInput(
    val phase: SessionPhase,
    val currentIdentity: SessionIdentity,
    val event: SessionEvent,
)

internal enum class SessionTransitionBranch {
    START_DEFERRED,
    START_DUPLICATE,
    START_NEW,
    ENDPOINT_NO_CONTEXT,
    ENDPOINT_STALE,
    ENDPOINT_RECONNECT_BLOCKED,
    ENDPOINT_OWNERSHIP_LOST,
    ENDPOINT_CANCELLED,
    ENDPOINT_ADMISSION_REJECTED,
    ENDPOINT_RETIRED,
    ENDPOINT_REDUNDANT_STREAM,
    ENDPOINT_PAIRING_MERGE,
    ENDPOINT_HANDOFF_QUEUE,
    ENDPOINT_ADMITTED,
    LINK_CLOSE_TEARDOWN,
    LINK_CLOSE_KEEP_BY_POLICY,
    LINK_CLOSE_KEEP_WIFI_DETACHED,
    LINK_CLOSE_CANCEL_OWNER,
    LINK_CLOSE_IGNORE_NON_OWNER,
    ATTEMPT_END_OLD_SCOPE,
    ATTEMPT_END_REPLAY_PENDING,
    ATTEMPT_END_FINISH,
    ATTEMPT_END_CANCELLED,
    INVITE_STOP_GUARD,
    INVITE_STALE,
    INVITE_DEFER_TO_ATTEMPT,
    INVITE_START_WIFI_HANDOFF,
    INVITE_RECONNECT_ENDED,
    INVITE_STREAMING_POLICY,
    INVITE_STREAMING_PRESERVE,
    INVITE_IGNORE_UNOWNED,
    MEDIA_READY_CURRENT,
    MEDIA_READY_STALE,
    DISCONNECT_BEGIN_STOP,
    DISCONNECT_ALREADY_STOPPING,
    ROUND_RESET,
    RECEIVER_ENDED,
    RECEIVER_END_OLD_SCOPE,
    TEARDOWN_COMPLETED,
    ACTIVITY_RECREATE_ACTIVE,
    ACTIVITY_RECREATE_IDLE,
}

internal data class SessionTransition(
    val nextPhase: SessionPhase,
    val actions: Set<SessionAction>,
    val branch: SessionTransitionBranch,
)

/**
 * Pure reducer for cross-round decisions. It receives a snapshot of existing identity and phase and never performs effects.
 */
internal fun transition(input: SessionTransitionInput): SessionTransition {
    val phase = input.phase
    val event = input.event
    return when (event) {
        is SessionEvent.StartRequested ->
            when {
                event.teardownPending || phase == SessionPhase.STOPPING ->
                    result(
                        SessionPhase.STOPPING,
                        SessionAction.DEFER_START_UNTIL_STOP_COMPLETES,
                        SessionTransitionBranch.START_DEFERRED,
                    )

                event.alreadyRunning || event.sessionStarting ->
                    result(phase, SessionAction.PRESERVE_RUNNING_SESSION, SessionTransitionBranch.START_DUPLICATE)

                else -> result(SessionPhase.LISTENING, SessionAction.START_SESSION, SessionTransitionBranch.START_NEW)
            }

        is SessionEvent.EndpointObserved ->
            when {
                !event.contextAvailable ->
                    endpointResult(
                        phase,
                        event,
                        SessionAction.IGNORE_ENDPOINT_WITHOUT_CONTEXT,
                        SessionTransitionBranch.ENDPOINT_NO_CONTEXT,
                    )

                !event.observationCurrent ->
                    endpointResult(
                        phase,
                        event,
                        SessionAction.IGNORE_STALE_ENDPOINT,
                        SessionTransitionBranch.ENDPOINT_STALE,
                    )

                event.reconnectBlocked ->
                    endpointResult(
                        phase,
                        event,
                        SessionAction.IGNORE_ENDPOINT_WHILE_RECONNECT_BLOCKED,
                        SessionTransitionBranch.ENDPOINT_RECONNECT_BLOCKED,
                    )

                event.ownershipLost ->
                    endpointResult(
                        phase,
                        event,
                        SessionAction.IGNORE_ENDPOINT_AFTER_OWNERSHIP_LOST,
                        SessionTransitionBranch.ENDPOINT_OWNERSHIP_LOST,
                    )

                event.cancelled || phase == SessionPhase.STOPPING ->
                    result(
                        phase,
                        SessionAction.IGNORE_CANCELLED_ENDPOINT,
                        SessionTransitionBranch.ENDPOINT_CANCELLED,
                    )

                event.admissionRejected ->
                    endpointResult(
                        phase,
                        event,
                        SessionAction.REJECT_ENDPOINT,
                        SessionTransitionBranch.ENDPOINT_ADMISSION_REJECTED,
                    )

                event.late && !event.bluetoothActive ->
                    endpointResult(
                        phase,
                        event,
                        SessionAction.IGNORE_RETIRED_ENDPOINT,
                        SessionTransitionBranch.ENDPOINT_RETIRED,
                    )

                event.streaming || phase == SessionPhase.STREAMING ->
                    endpointResult(
                        SessionPhase.STREAMING,
                        event,
                        SessionAction.IGNORE_REDUNDANT_ENDPOINT,
                        SessionTransitionBranch.ENDPOINT_REDUNDANT_STREAM,
                    )

                event.samePairingSlot ->
                    endpointResult(
                        phase,
                        event,
                        SessionAction.MERGE_ENDPOINT_INTO_PAIRING_CLIENT,
                        SessionTransitionBranch.ENDPOINT_PAIRING_MERGE,
                    )

                event.handoffBusyForPeer ->
                    endpointResult(
                        phase,
                        event,
                        SessionAction.QUEUE_ENDPOINT_FOR_HANDOFF,
                        SessionTransitionBranch.ENDPOINT_HANDOFF_QUEUE,
                    )

                else ->
                    endpointResult(
                        if (event.endpointHasWifi) SessionPhase.ESTABLISHING else SessionPhase.AWAITING_ENDPOINT,
                        event,
                        SessionAction.ACCEPT_ENDPOINT,
                        SessionTransitionBranch.ENDPOINT_ADMITTED,
                    )
            }

        is SessionEvent.SenderLinkClosed ->
            when {
                event.keepNetworkByPolicy ->
                    result(phase, SessionAction.KEEP_WIFI_SESSION, SessionTransitionBranch.LINK_CLOSE_KEEP_BY_POLICY)

                event.wifiHandoffDetached ->
                    result(
                        phase,
                        SessionAction.KEEP_WIFI_SESSION,
                        SessionTransitionBranch.LINK_CLOSE_KEEP_WIFI_DETACHED,
                    )

                event.ownedHandoff ->
                    result(
                        phase,
                        SessionAction.CANCEL_OWNED_ATTEMPT_AND_RELEASE_HANDOFF,
                        SessionTransitionBranch.LINK_CLOSE_CANCEL_OWNER,
                    )

                event.teardownPending || phase == SessionPhase.STOPPING ->
                    result(
                        phase,
                        SessionAction.IGNORE_NON_OWNER_LINK_CLOSE,
                        SessionTransitionBranch.LINK_CLOSE_TEARDOWN,
                    )

                else ->
                    result(
                        phase,
                        SessionAction.IGNORE_NON_OWNER_LINK_CLOSE,
                        SessionTransitionBranch.LINK_CLOSE_IGNORE_NON_OWNER,
                    )
            }

        is SessionEvent.AttemptEnded -> {
            // Scope identity is the hard ownership gate. Client/generation can only add evidence when the ending round
            // actually produced a client; a missing client must not turn a scope-only match into a false stale result.
            val scopeMatchesCurrent = event.identity.sameScope(input.currentIdentity)
            val knownPartsDiffer =
                event.identityComplete && !event.identity.matchesKnownParts(input.currentIdentity)
            when {
                !scopeMatchesCurrent || knownPartsDiffer ->
                    result(phase, SessionAction.IGNORE_OLD_ATTEMPT_END, SessionTransitionBranch.ATTEMPT_END_OLD_SCOPE)

                event.outcome == AttemptOutcome.PAIRING_FAILED &&
                    event.scopeActive &&
                    !event.cancelled &&
                    !event.recovered &&
                    event.pendingEndpoint ->
                    result(
                        SessionPhase.ESTABLISHING,
                        SessionAction.REPLAY_PENDING_ENDPOINT_ONCE,
                        SessionTransitionBranch.ATTEMPT_END_REPLAY_PENDING,
                    )

                !event.scopeActive || event.cancelled || event.recovered ->
                    result(
                        phase,
                        SessionAction.FINISH_CURRENT_ATTEMPT,
                        SessionTransitionBranch.ATTEMPT_END_CANCELLED,
                    )

                else ->
                    result(phase, SessionAction.FINISH_CURRENT_ATTEMPT, SessionTransitionBranch.ATTEMPT_END_FINISH)
            }
        }

        is SessionEvent.CtrlInvite ->
            when {
                event.disconnecting || phase == SessionPhase.STOPPING || event.cancelled ->
                    result(phase, SessionAction.CHECK_EXISTING_STOP_GUARDS, SessionTransitionBranch.INVITE_STOP_GUARD)

                !event.identity.matchesKnownParts(input.currentIdentity) ->
                    result(phase, SessionAction.IGNORE_UNOWNED_INVITE, SessionTransitionBranch.INVITE_STALE)

                event.sessionStarting ->
                    result(
                        phase,
                        SessionAction.DEFER_INVITE_TO_CURRENT_ATTEMPT,
                        SessionTransitionBranch.INVITE_DEFER_TO_ATTEMPT,
                    )

                !event.hasClient && event.hasPendingEndpoint ->
                    result(
                        phase,
                        SessionAction.START_INVITED_WIFI_HANDOFF,
                        SessionTransitionBranch.INVITE_START_WIFI_HANDOFF,
                    )

                !event.hasClient ->
                    result(phase, SessionAction.IGNORE_UNOWNED_INVITE, SessionTransitionBranch.INVITE_IGNORE_UNOWNED)

                event.clientEnded ->
                    result(
                        phase,
                        SessionAction.RECONNECT_ENDED_SESSION,
                        SessionTransitionBranch.INVITE_RECONNECT_ENDED,
                    )

                event.streaming && event.reconnectPolicyEnabled ->
                    result(
                        phase,
                        SessionAction.DELEGATE_STREAMING_INVITE_POLICY,
                        SessionTransitionBranch.INVITE_STREAMING_POLICY,
                    )

                event.streaming ->
                    result(
                        SessionPhase.STREAMING,
                        SessionAction.PRESERVE_STREAMING_SESSION,
                        SessionTransitionBranch.INVITE_STREAMING_PRESERVE,
                    )

                else ->
                    result(
                        phase,
                        SessionAction.DEFER_INVITE_TO_CURRENT_ATTEMPT,
                        SessionTransitionBranch.INVITE_DEFER_TO_ATTEMPT,
                    )
            }

        is SessionEvent.MediaReady ->
            if (phase == SessionPhase.STOPPING || !event.identity.matchesMediaRound(input.currentIdentity)) {
                result(phase, SessionAction.IGNORE_STALE_MEDIA_READY, SessionTransitionBranch.MEDIA_READY_STALE)
            } else {
                result(SessionPhase.STREAMING, SessionAction.MARK_MEDIA_READY, SessionTransitionBranch.MEDIA_READY_CURRENT)
            }

        is SessionEvent.DisconnectRequested ->
            if (event.alreadyStopping || phase == SessionPhase.STOPPING) {
                result(
                    SessionPhase.STOPPING,
                    SessionAction.PRESERVE_STOPPING_SESSION,
                    SessionTransitionBranch.DISCONNECT_ALREADY_STOPPING,
                )
            } else {
                result(SessionPhase.STOPPING, SessionAction.BEGIN_STOP, SessionTransitionBranch.DISCONNECT_BEGIN_STOP)
            }

        is SessionEvent.RoundReset ->
            result(phase, SessionAction.RESET_ROUND_RESOURCES, SessionTransitionBranch.ROUND_RESET)

        is SessionEvent.ReceiverEnded ->
            if (!event.identity.sameScope(input.currentIdentity) || !event.identity.matchesKnownParts(input.currentIdentity)) {
                result(phase, SessionAction.IGNORE_STALE_RECEIVER_END, SessionTransitionBranch.RECEIVER_END_OLD_SCOPE)
            } else {
                result(
                    if (phase == SessionPhase.STOPPING) {
                        SessionPhase.STOPPING
                    } else if (event.bluetoothActive) {
                        SessionPhase.LISTENING
                    } else {
                        SessionPhase.IDLE
                    },
                    SessionAction.RETIRE_RECEIVER_SESSION,
                    SessionTransitionBranch.RECEIVER_ENDED,
                )
            }

        is SessionEvent.TeardownCompleted ->
            result(SessionPhase.IDLE, SessionAction.COMPLETE_TERMINAL_DISCONNECT, SessionTransitionBranch.TEARDOWN_COMPLETED)

        is SessionEvent.ActivityRecreated ->
            if (phase == SessionPhase.IDLE) {
                result(phase, SessionAction.KEEP_IDLE_SESSION, SessionTransitionBranch.ACTIVITY_RECREATE_IDLE)
            } else {
                result(phase, SessionAction.PRESERVE_PROCESS_SESSION, SessionTransitionBranch.ACTIVITY_RECREATE_ACTIVE)
            }
    }
}

private fun result(
    phase: SessionPhase,
    action: SessionAction,
    branch: SessionTransitionBranch,
): SessionTransition = SessionTransition(phase, setOf(action), branch)

private fun endpointResult(
    phase: SessionPhase,
    event: SessionEvent.EndpointObserved,
    action: SessionAction,
    branch: SessionTransitionBranch,
): SessionTransition {
    val actions =
        if (event.refreshCredentials) {
            setOf(SessionAction.REFRESH_ENDPOINT_CREDENTIALS, action)
        } else {
            setOf(action)
        }
    return SessionTransition(phase, actions, branch)
}
