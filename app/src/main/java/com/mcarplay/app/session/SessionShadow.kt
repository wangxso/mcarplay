package com.mcarplay.app.session

/** Bounded coverage of the shadow channel: a scenario with no comparison stays [UNOBSERVED]. */
internal enum class SessionShadowCoverage {
    UNOBSERVED,
    MATCHED,
    DIVERGED,
}

/**
 * One immutable comparison of a shadow prediction with the fact the live path already produced.
 *
 * [event] is only the event class name; no receiver address, SSID, credential or session object is retained, so the
 * bounded telemetry below is safe to write to the normal log file.
 */
internal data class SessionShadowObservation(
    val event: String,
    val branch: SessionTransitionBranch,
    val predictedPhase: SessionPhase,
    val observedPhase: SessionPhase,
    val predictedActions: Set<SessionAction>,
    val observedActions: Set<SessionAction>,
) {
    val matches: Boolean
        get() = predictedPhase == observedPhase && predictedActions == observedActions

    val coverage: SessionShadowCoverage
        get() = if (matches) SessionShadowCoverage.MATCHED else SessionShadowCoverage.DIVERGED

    /** Stable, identifier-free line consumed by the ordinary log/diagnostic surface. */
    fun describe(): String =
        "SHADOW: coverage=$coverage event=$event branch=$branch " +
            "predictedPhase=$predictedPhase predictedActions=${predictedActions.csv()} " +
            "observedPhase=$observedPhase observedActions=${observedActions.csv()}"

    private fun Set<SessionAction>.csv(): String = if (isEmpty()) "none" else sortedBy { it.name }.joinToString("+") { it.name }
}

/**
 * Bounded observer: it retains only the latest immutable comparison, never a live session identity or phase.
 *
 * Telemetry is change-driven and capped so endpoint-heavy paths cannot flood the log. Repeated identical
 * comparisons (including a repeated known divergence such as a late first frame) are emitted once; a different
 * branch/phase/action tuple is emitted again. The cap is per process, so the file log stays bounded.
 */
internal class SessionShadow {
    /** Bounded read-only comparison output; this is observation telemetry, never live session state. */
    @Volatile
    var latestObservation: SessionShadowObservation? = null
        private set

    @Volatile
    var comparisonCount: Long = 0
        private set

    @Volatile
    var mismatchCount: Long = 0
        private set

    private val telemetryLock = Any()

    /** Bounded seen-key set: A-B-A emits A once, and the set never exceeds [MAX_TELEMETRY_LINES]. */
    private val telemetryKeys = HashSet<String>()
    private var telemetryLines = 0

    /** Distinguishes "no comparison happened in the current round" from an observed consistent result. */
    fun coverage(): SessionShadowCoverage = latestObservation?.coverage ?: SessionShadowCoverage.UNOBSERVED

    /**
     * Clears only the coverage projection for a new round/scenario. The seen-key set and the process-wide
     * [MAX_TELEMETRY_LINES] cap are intentionally retained so repeated rounds cannot bypass log bounding.
     */
    fun resetCoverage() {
        synchronized(this) {
            latestObservation = null
        }
    }

    fun observe(
        input: SessionTransitionInput,
        observedPhase: SessionPhase,
        observedActions: Set<SessionAction>,
    ): SessionShadowObservation {
        val prediction = transition(input)
        val observation =
            SessionShadowObservation(
                event = input.event::class.simpleName ?: "SessionEvent",
                branch = prediction.branch,
                predictedPhase = prediction.nextPhase,
                observedPhase = observedPhase,
                predictedActions = prediction.actions,
                observedActions = observedActions,
            )
        synchronized(this) {
            latestObservation = observation
            comparisonCount++
            if (!observation.matches) mismatchCount++
        }
        return observation
    }

    /**
     * Returns a log line at most once per distinct comparison, bounded per process. Never touches disk itself.
     * The check-and-insert happens under one lock, so concurrent observers cannot emit the same key twice.
     */
    fun telemetry(observation: SessionShadowObservation): String? =
        synchronized(telemetryLock) {
            if (telemetryLines >= MAX_TELEMETRY_LINES) return null
            val key =
                listOf(
                    observation.event,
                    observation.branch,
                    observation.predictedPhase,
                    observation.observedPhase,
                    observation.predictedActions,
                    observation.observedActions,
                ).joinToString("|")
            if (!telemetryKeys.add(key)) return null
            telemetryLines++
            observation.describe()
        }

    private companion object {
        const val MAX_TELEMETRY_LINES = 128
    }
}
