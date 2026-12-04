package com.mcarplay.app.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
                round = shadow.roundToken,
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
                round = shadow.roundToken,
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
                round = shadow.roundToken,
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
                round = shadow.roundToken,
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
                round = shadow.roundToken,
            )

        val line = shadow.telemetry(observation)
        checkNotNull(line)
        assertTrue(line.contains("round="))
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
    fun telemetrySeenKeySetSuppressesAba() {
        val shadow = SessionShadow()
        val a = observation("A")
        val b = observation("B")

        assertNotNull(shadow.telemetry(a))
        assertNotNull(shadow.telemetry(b))
        // A-B-A：A 的 key 已见过，不再输出（旧的 last-key 去重会在这里再写一次）。
        assertNull(shadow.telemetry(a))
    }

    @Test
    fun telemetryCapStopsAt128DistinctKeysAndKeepsSuppressingSeenKeys() {
        val shadow = SessionShadow()
        val emitted = (0 until 130).map { index -> shadow.telemetry(observation("E$index")) }
        assertEquals(128, emitted.count { it != null })
        assertNull(shadow.telemetry(observation("E129")))
        // cap 之后仍需按 seen-key 抑制已输出过的 key，不能因为 cap 丢掉集合。
        assertNull(shadow.telemetry(observation("E0")))
        assertNull(shadow.telemetry(observation("E130")))
        // 释放一个 key 后 cap 槽位可重用（submit 失败回退路径）。
        shadow.releaseTelemetry(observation("E0"))
        assertNotNull(shadow.telemetry(observation("E0")))
    }

    @Test
    fun concurrentTelemetryEmitsEachKeyExactlyOnce() {
        val shadow = SessionShadow()
        val observations = (0 until 64).map { observation("C$it") }
        val lines = ConcurrentLinkedQueue<String>()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(8) {
                pool.execute {
                    start.await()
                    observations.forEach { observation -> shadow.telemetry(observation)?.let(lines::add) }
                }
            }
            start.countDown()
        } finally {
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
        assertEquals(64, lines.size)
        assertEquals(64, lines.toSet().size)
    }

    @Test
    fun resetCoverageStartsTheNextRoundUnobservedButKeepsProcessWideTelemetryBounds() {
        val shadow = SessionShadow()
        val first = observation("R1")
        shadow.observe(
            SessionTransitionInput(
                phase = SessionPhase.IDLE,
                currentIdentity = SessionIdentity(),
                event = SessionEvent.ActivityRecreated(SessionIdentity()),
            ),
            observedPhase = SessionPhase.IDLE,
            observedActions = setOf(SessionAction.KEEP_IDLE_SESSION),
            round = shadow.roundToken,
        )
        assertEquals(SessionShadowCoverage.MATCHED, shadow.coverage())
        assertNotNull(shadow.telemetry(first))

        shadow.resetCoverage()
        assertEquals(SessionShadowCoverage.UNOBSERVED, shadow.coverage())
        assertNull(shadow.latestObservation)
        // 去重集合跨轮保留：同一 key 不因重置再次写日志。
        assertNull(shadow.telemetry(first))
    }

    @Test
    fun olderRoundCallbackEmitsButCannotOverwriteCurrentRoundCoverage() {
        val shadow = SessionShadow()
        val firstRound = shadow.beginRound()
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 1)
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
                round = firstRound,
            )
        assertEquals(SessionShadowCoverage.MATCHED, shadow.coverage())
        assertNotNull(shadow.telemetry(matched))

        val secondRound = shadow.beginRound()
        assertTrue(secondRound > firstRound)
        assertEquals(SessionShadowCoverage.UNOBSERVED, shadow.coverage())

        // 旧轮回调仍可产生 telemetry（带旧 round），但不得覆盖新轮 coverage。
        val stale =
            shadow.observe(
                SessionTransitionInput(
                    phase = SessionPhase.STREAMING,
                    currentIdentity = identity,
                    event = SessionEvent.MediaReady(SessionIdentity(scope = Any(), client = identity.client, generation = 1)),
                ),
                observedPhase = SessionPhase.STREAMING,
                observedActions = setOf(SessionAction.MARK_MEDIA_READY),
                round = firstRound,
            )
        assertEquals(SessionShadowCoverage.UNOBSERVED, shadow.coverage())
        val staleLine = shadow.telemetry(stale)
        assertNotNull(staleLine)
        assertTrue(staleLine!!.contains("round=$firstRound"))

        val current =
            shadow.observe(
                SessionTransitionInput(
                    phase = SessionPhase.IDLE,
                    currentIdentity = SessionIdentity(),
                    event = SessionEvent.ActivityRecreated(SessionIdentity()),
                ),
                observedPhase = SessionPhase.IDLE,
                observedActions = setOf(SessionAction.KEEP_IDLE_SESSION),
                round = secondRound,
            )
        assertEquals(current, shadow.latestObservation)
        assertEquals(SessionShadowCoverage.MATCHED, shadow.coverage())
    }

    @Test
    fun roundTokensAreUniqueUnderConcurrentResetsAndResetCoverage() {
        val shadow = SessionShadow()
        val tokens = ConcurrentLinkedQueue<Long>()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(8) {
                pool.execute {
                    start.await()
                    tokens.add(shadow.beginRound())
                }
            }
            start.countDown()
        } finally {
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
        assertEquals(8, tokens.size)
        assertEquals(8, tokens.toSet().size)
        assertEquals(SessionShadowCoverage.UNOBSERVED, shadow.coverage())
        assertEquals(tokens.maxOrNull(), shadow.roundToken)
    }

    @Test
    fun sameTupleIsEmittedAgainInANewRound() {
        val shadow = SessionShadow()
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 2)

        fun observeNow(round: Long): SessionShadowObservation =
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
                round = round,
            )
        val firstRound = shadow.beginRound()
        val first = observeNow(firstRound)
        assertNotNull(shadow.telemetry(first))
        val secondRound = shadow.beginRound()
        val second = observeNow(secondRound)
        val secondLine = shadow.telemetry(second)
        assertNotNull("same tuple in a new round must be emitted again", secondLine)
        assertTrue(secondLine!!.contains("round=$secondRound"))
        assertTrue(secondLine.contains("branch=START_DUPLICATE"))
    }

    @Test
    fun shadowTelemetryQueueIsBoundedFifoAndFlushes() {
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val queue = ShadowTelemetryQueue({ lines.add(it) }, maxPending = 8)
        try {
            repeat(6) { index -> assertTrue(queue.submit("L$index")) }
            assertTrue(queue.flush(2_000))
            assertEquals((0 until 6).map { "L$it" }, lines.toList())
        } finally {
            assertTrue(queue.close(2_000))
        }
        assertFalse(queue.submit("after-close"))
    }

    @Test
    fun shadowTelemetryQueueIsolatesThrowingSink() {
        val queue = ShadowTelemetryQueue({ throw IllegalStateException("listener failed") })
        try {
            assertTrue(queue.submit("boom"))
            assertTrue(queue.flush(2_000))
        } finally {
            assertTrue(queue.close(2_000))
        }
    }

    @Test
    fun shadowTelemetryQueueRejectedExecutionIsReportedAndDoesNotLeakPending() {
        val closedWorker = Executors.newSingleThreadExecutor()
        closedWorker.shutdown()
        val queue = ShadowTelemetryQueue({ }, maxPending = 4, worker = closedWorker)
        assertFalse(queue.submit("rejected"))
        assertTrue(queue.flush(200))
        assertTrue(queue.close(200))
    }

    @Test
    fun closeReportsTimeoutWhileSinkBlockedThenDrainsAfterRelease() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val queue =
            ShadowTelemetryQueue(
                {
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    lines.add("drained")
                },
            )
        try {
            assertTrue(queue.submit("blocked"))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse("close must report bounded timeout", queue.close(50))
            release.countDown()
            assertTrue(queue.flush(2_000))
            assertEquals(listOf("drained"), lines.toList())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun shadowTelemetryQueueDropsWhenPendingBoundIsReached() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queue =
            ShadowTelemetryQueue(
                {
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                },
                maxPending = 1,
            )
        try {
            assertTrue(queue.submit("first"))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(queue.submit("second"))
            release.countDown()
            assertTrue(queue.flush(2_000))
        } finally {
            assertTrue(queue.close(2_000))
        }
    }

    private fun observation(event: String): SessionShadowObservation =
        SessionShadowObservation(
            event = event,
            branch = SessionTransitionBranch.START_NEW,
            predictedPhase = SessionPhase.IDLE,
            observedPhase = SessionPhase.IDLE,
            predictedActions = emptySet(),
            observedActions = emptySet(),
            round = 0L,
        )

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
                round = shadow.roundToken,
            )

        assertEquals(SessionTransitionBranch.MEDIA_READY_STALE, observation.branch)
        assertEquals(setOf(SessionAction.IGNORE_STALE_MEDIA_READY), observation.predictedActions)
        assertEquals(setOf(SessionAction.MARK_MEDIA_READY), observation.observedActions)
        assertFalse(observation.matches)
        assertEquals(observation, shadow.latestObservation)
    }
}
