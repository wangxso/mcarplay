package com.mcarplay.app.session

/** Immutable state and decision published together by [SessionStateHolder]. */
internal data class SessionStateSnapshot(
    val phase: SessionPhase,
    val revision: Long,
    val lastDecision: SessionTransition?,
)

/** One atomic state/action commit. Identities remain inputs from their existing owners and are not retained in state. */
internal data class SessionStateCommit(
    val input: SessionTransitionInput,
    val previous: SessionStateSnapshot,
    val current: SessionStateSnapshot,
    val decision: SessionTransition,
)

/**
 * Sole writer of the cross-round phase. It computes the transition and publishes the resulting phase and action plan
 * under one lock. It never invokes callbacks or performs I/O; callers dispatch [SessionStateCommit] after this returns.
 *
 * Attempt identity is deliberately not copied into this holder. [AttemptRegistry], [RealAttemptScope], client
 * generations, handoff ownership and source leases keep their existing identity and cancellation responsibilities.
 */
internal class SessionStateHolder(
    initialPhase: SessionPhase = SessionPhase.IDLE,
) {
    private val lock = Any()
    private var current = SessionStateSnapshot(initialPhase, revision = 0L, lastDecision = null)

    fun snapshot(): SessionStateSnapshot = synchronized(lock) { current }

    fun commit(
        event: SessionEvent,
        currentIdentity: SessionIdentity,
    ): SessionStateCommit =
        synchronized(lock) {
            val previous = current
            val input = SessionTransitionInput(previous.phase, currentIdentity, event)
            val predicted = transition(input)
            val committedPhase = resolvePhase(previous.phase, event, predicted)
            val decision = if (predicted.nextPhase == committedPhase) predicted else predicted.copy(nextPhase = committedPhase)
            val next =
                SessionStateSnapshot(
                    phase = committedPhase,
                    revision = previous.revision + 1L,
                    lastDecision = decision,
                )
            current = next
            SessionStateCommit(input, previous, next, decision)
        }

    /** The action callback runs only after [commit] has released the state lock. */
    fun commitAndDispatch(
        event: SessionEvent,
        currentIdentity: SessionIdentity,
        dispatch: (SessionStateCommit) -> Unit,
    ): SessionStateCommit {
        val committed = commit(event, currentIdentity)
        dispatch(committed)
        return committed
    }

    private fun resolvePhase(
        phase: SessionPhase,
        event: SessionEvent,
        decision: SessionTransition,
    ): SessionPhase =
        when (event) {
            is SessionEvent.AttemptEnded ->
                when (decision.branch) {
                    SessionTransitionBranch.ATTEMPT_END_OLD_SCOPE -> phase
                    SessionTransitionBranch.ATTEMPT_END_REPLAY_PENDING ->
                        when (phase) {
                            SessionPhase.STOPPING, SessionPhase.STREAMING -> phase
                            else -> SessionPhase.ESTABLISHING
                        }
                    else ->
                        when {
                            phase == SessionPhase.STOPPING -> SessionPhase.STOPPING
                            phase == SessionPhase.STREAMING -> SessionPhase.STREAMING
                            event.bluetoothActive -> SessionPhase.LISTENING
                            else -> SessionPhase.IDLE
                        }
                }

            else -> decision.nextPhase
        }
}
