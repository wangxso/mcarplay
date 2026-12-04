package com.mcarplay.app.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionShadowTest {
    @Test
    fun comparesBothProjectedPhaseAndActionPlan() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 3)
        val input =
            SessionTransitionInput(
                phase = SessionPhase.STREAMING,
                currentIdentity = identity,
                event =
                    SessionEvent.StartRequested(
                        identity = identity,
                        alreadyRunning = true,
                        sessionStarting = false,
                        teardownPending = false,
                    ),
            )
        val shadow = SessionShadow()
        val matched =
            shadow.observe(
                input,
                observedPhase = SessionPhase.STREAMING,
                observedActions = setOf(SessionAction.PRESERVE_RUNNING_SESSION),
            )
        assertTrue(matched.matches)
        assertEquals(SessionTransitionBranch.START_DUPLICATE, matched.branch)
        assertEquals(setOf(SessionAction.PRESERVE_RUNNING_SESSION), matched.predictedActions)
        assertEquals(matched, shadow.latestObservation)

        val mismatch =
            shadow.observe(
                input,
                observedPhase = SessionPhase.IDLE,
                observedActions = setOf(SessionAction.START_SESSION),
            )
        assertFalse(mismatch.matches)
        assertEquals(SessionPhase.STREAMING, mismatch.predictedPhase)
        assertEquals(SessionPhase.IDLE, mismatch.observedPhase)
        assertEquals(setOf(SessionAction.START_SESSION), mismatch.observedActions)
        assertEquals(mismatch, shadow.latestObservation)
    }

    @Test
    fun coverageStartsUnobservedThenDistinguishesMatchedAndDiverged() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 1)
        val shadow = SessionShadow()
        assertEquals(SessionShadowCoverage.UNOBSERVED, shadow.coverage())
        assertEquals(null, shadow.latestObservation)

        val matched =
            shadow.observe(
                SessionTransitionInput(
                    phase = SessionPhase.STREAMING,
                    currentIdentity = identity,
                    event =
                        SessionEvent.StartRequested(
                            identity = identity,
                            alreadyRunning = true,
                            sessionStarting = false,
                            teardownPending = false,
                        ),
                ),
                observedPhase = SessionPhase.STREAMING,
                observedActions = setOf(SessionAction.PRESERVE_RUNNING_SESSION),
            )
        assertEquals(SessionShadowCoverage.MATCHED, matched.coverage)
        assertEquals(SessionShadowCoverage.MATCHED, shadow.coverage())
        assertEquals(1L, shadow.comparisonCount)
        assertEquals(0L, shadow.mismatchCount)

        val diverged =
            shadow.observe(
                SessionTransitionInput(
                    phase = SessionPhase.STREAMING,
                    currentIdentity = identity,
                    event = SessionEvent.MediaReady(SessionIdentity(scope = Any(), client = identity.client, generation = 1)),
                ),
                observedPhase = SessionPhase.STREAMING,
                observedActions = setOf(SessionAction.MARK_MEDIA_READY),
            )
        assertEquals(SessionShadowCoverage.DIVERGED, diverged.coverage)
        assertEquals(SessionShadowCoverage.DIVERGED, shadow.coverage())
        assertEquals(1L, shadow.mismatchCount)
    }

    @Test
    fun telemetryDescribesTheKnownLateFirstFrameDivergenceWithoutIdentifiersAndDeduplicates() {
        val active = SessionIdentity(scope = Any(), client = Any(), generation = 9)
        val shadow = SessionShadow()
        val observation =
            shadow.observe(
                SessionTransitionInput(
                    phase = SessionPhase.ESTABLISHING,
                    currentIdentity = active,
                    event = SessionEvent.MediaReady(SessionIdentity(scope = Any(), client = active.client, generation = 9)),
                ),
                observedPhase = SessionPhase.ESTABLISHING,
                observedActions = setOf(SessionAction.MARK_MEDIA_READY),
            )

        val line = shadow.telemetry(observation)
        checkNotNull(line)
        assertTrue(line.contains("coverage=DIVERGED"))
        assertTrue(line.contains("event=MediaReady"))
        assertTrue(line.contains("branch=MEDIA_READY_STALE"))
        assertTrue(line.contains("predictedActions=IGNORE_STALE_MEDIA_READY"))
        assertTrue(line.contains("observedActions=MARK_MEDIA_READY"))
        // 不含接收端地址/SSID/凭据等现场标识。
        assertFalse(line.contains("@"))

        // 同一对照只写一次，避免热路径重复噪音。
        assertEquals(null, shadow.telemetry(observation))
    }

    @Test
    fun scopeAndClientUseReferenceIdentityAndGenerationUsesExactValue() {
        val scope = Any()
        val client = Any()
        val first = SessionIdentity(scope = scope, client = client, generation = 7)
        assertTrue(first.matchesMediaRound(SessionIdentity(scope = scope, client = client, generation = 7)))
        assertFalse(first.matchesMediaRound(SessionIdentity(scope = Any(), client = client, generation = 7)))
        assertFalse(first.matchesMediaRound(SessionIdentity(scope = scope, client = Any(), generation = 7)))
        assertFalse(first.matchesMediaRound(SessionIdentity(scope = scope, client = client, generation = 8)))
    }

    @Test
    fun staleFirstFrameCallbackIsReportedAsMismatchWithoutChangingItsObservedAction() {
        val active = SessionIdentity(scope = Any(), client = Any(), generation = 9)
        val stale = SessionIdentity(scope = Any(), client = active.client, generation = 9)
        val shadow = SessionShadow()

        val observation =
            shadow.observe(
                input =
                    SessionTransitionInput(
                        phase = SessionPhase.ESTABLISHING,
                        currentIdentity = active,
                        event = SessionEvent.MediaReady(stale),
                    ),
                observedPhase = SessionPhase.ESTABLISHING,
                observedActions = setOf(SessionAction.MARK_MEDIA_READY),
            )

        assertEquals(SessionTransitionBranch.MEDIA_READY_STALE, observation.branch)
        assertEquals(setOf(SessionAction.IGNORE_STALE_MEDIA_READY), observation.predictedActions)
        assertEquals(setOf(SessionAction.MARK_MEDIA_READY), observation.observedActions)
        assertFalse(observation.matches)
        assertEquals(observation, shadow.latestObservation)
    }
}
