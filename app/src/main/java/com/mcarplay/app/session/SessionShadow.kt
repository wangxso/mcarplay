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
 * bounded telemetry below is safe to write to the normal log file. [round] identifies the start/disconnect generation
 * that produced the comparison; callbacks from an older round can still emit telemetry but never overwrite the current
 * round's coverage projection.
 */
internal data class SessionShadowObservation(
    val event: String,
    val branch: SessionTransitionBranch,
    val predictedPhase: SessionPhase,
    val observedPhase: SessionPhase,
    val predictedActions: Set<SessionAction>,
    val observedActions: Set<SessionAction>,
    val round: Long = 0L,
) {
    val matches: Boolean
        get() = predictedPhase == observedPhase && predictedActions == observedActions

    val coverage: SessionShadowCoverage
        get() = if (matches) SessionShadowCoverage.MATCHED else SessionShadowCoverage.DIVERGED

    /** Stable, identifier-free line consumed by the ordinary log/diagnostic surface. */
    fun describe(): String =
        "SHADOW: round=$round coverage=$coverage event=$event branch=$branch " +
            "predictedPhase=$predictedPhase predictedActions=${predictedActions.csv()} " +
            "observedPhase=$observedPhase observedActions=${observedActions.csv()}"

    private fun Set<SessionAction>.csv(): String = if (isEmpty()) "none" else sortedBy { it.name }.joinToString("+") { it.name }
}

/**
 * Bounded observer: it retains only the latest immutable comparison for the current round, never a live session
 * identity or phase.
 *
 * Telemetry is change-driven and capped so endpoint-heavy paths cannot flood the log. The seen-key includes the round
 * token, so the same branch/phase/action tuple is emitted once per round instead of being silently suppressed across
 * reconnects. check-and-insert is atomic; A-B-A inside one round emits A once. The cap is per process.
 */
internal class SessionShadow {
    /** Bounded read-only comparison output for the current round; observation telemetry, never live session state. */
    @Volatile
    var latestObservation: SessionShadowObservation? = null
        private set

    /** Monotonic round token used by start/disconnect scenario boundaries. */
    @Volatile
    var roundToken: Long = 0L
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

    /** Current-round coverage: an old-round callback cannot repopulate it after a reset. */
    fun coverage(): SessionShadowCoverage = latestObservation?.coverage ?: SessionShadowCoverage.UNOBSERVED

    /**
     * Starts a new round: coverage restarts at UNOBSERVED and the returned token must be carried by callbacks that may
     * complete after the boundary. The seen-key set and process-wide [MAX_TELEMETRY_LINES] cap are intentionally retained
     * so repeated rounds cannot bypass log bounding.
     */
    fun beginRound(): Long =
        synchronized(this) {
            roundToken++
            latestObservation = null
            roundToken
        }

    /** Kept for callers that only need a boundary; equivalent to [beginRound]. */
    fun resetCoverage(): Long = beginRound()

    fun observe(
        input: SessionTransitionInput,
        observedPhase: SessionPhase,
        observedActions: Set<SessionAction>,
        round: Long = roundToken,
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
                round = round,
            )
        synchronized(this) {
            // A late callback from the previous round must not overwrite the new round's coverage.
            if (round == roundToken) latestObservation = observation
            comparisonCount++
            if (!observation.matches) mismatchCount++
        }
        return observation
    }

    /**
     * Returns a log line at most once per distinct (round, comparison) tuple, bounded per process. Never touches disk
     * itself. The check-and-insert happens under one lock, so concurrent observers cannot emit the same key twice.
     */
    fun telemetry(observation: SessionShadowObservation): String? =
        synchronized(telemetryLock) {
            if (telemetryLines >= MAX_TELEMETRY_LINES) return null
            val key =
                listOf(
                    observation.round,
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

/** Runs one telemetry sink call in isolation: a throwing log listener must never break the caller. */
internal fun deliverShadowTelemetry(
    line: String?,
    sink: (String) -> Unit,
): Boolean {
    if (line == null) return false
    return runCatching { sink(line) }.isSuccess
}
