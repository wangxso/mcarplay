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
