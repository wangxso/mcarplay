package com.mcarplay.app.session

/** One immutable comparison of a shadow prediction with the decision already made by the live path. */
internal data class SessionShadowObservation(
    val branch: SessionTransitionBranch,
    val predictedPhase: SessionPhase,
    val observedPhase: SessionPhase,
    val predictedActions: Set<SessionAction>,
    val observedActions: Set<SessionAction>,
) {
    val matches: Boolean
        get() = predictedPhase == observedPhase && predictedActions == observedActions
}

/** Bounded observer: it retains only the latest immutable comparison, never a live session identity or phase. */
internal class SessionShadow {
    /** Bounded read-only comparison output; this is observation telemetry, never live session state. */
    @Volatile
    var latestObservation: SessionShadowObservation? = null
        private set

    fun observe(
        input: SessionTransitionInput,
        observedPhase: SessionPhase,
        observedActions: Set<SessionAction>,
    ): SessionShadowObservation {
        val prediction = transition(input)
        val observation =
            SessionShadowObservation(
                branch = prediction.branch,
                predictedPhase = prediction.nextPhase,
                observedPhase = observedPhase,
                predictedActions = prediction.actions,
                observedActions = observedActions,
            )
        latestObservation = observation
        return observation
    }
}
