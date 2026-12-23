package com.mcarplay.app.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SessionStateHolderTest {
    @Test
    fun phaseAndActionArePublishedAsOneCommit() {
        val holder = SessionStateHolder()
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 1L)
        val commit =
            holder.commit(
                SessionEvent.StartRequested(
                    identity = identity,
                    alreadyRunning = false,
                    sessionStarting = false,
                    teardownPending = false,
                ),
                identity,
            )

        assertEquals(SessionPhase.IDLE, commit.previous.phase)
        assertEquals(SessionPhase.LISTENING, commit.current.phase)
        assertEquals(setOf(SessionAction.START_SESSION), commit.current.lastDecision?.actions)
        assertSame(commit.decision, commit.current.lastDecision)
        assertEquals(commit.previous.revision + 1, commit.current.revision)
        assertEquals(commit.current, holder.snapshot())
    }

    @Test
    fun staleCallbacksCannotOverwriteTheNewClientsGeneration() {
        val scope = Any()
        val client = Any()
        val current = SessionIdentity(scope = scope, client = client, generation = 2L)
        val holder = SessionStateHolder(SessionPhase.ESTABLISHING)

        val staleMedia =
            holder.commit(
                SessionEvent.MediaReady(SessionIdentity(scope = scope, client = client, generation = 1L)),
                current,
            )
        assertEquals(SessionTransitionBranch.MEDIA_READY_STALE, staleMedia.decision.branch)
        assertEquals(setOf(SessionAction.IGNORE_STALE_MEDIA_READY), staleMedia.current.lastDecision?.actions)
        assertEquals(SessionPhase.ESTABLISHING, staleMedia.current.phase)

        val oldAttemptEnd =
            holder.commit(
                SessionEvent.AttemptEnded(
                    identity = SessionIdentity(scope = scope, client = client, generation = 1L),
                    outcome = AttemptOutcome.PAIRING_FAILED,
                    scopeActive = true,
                    cancelled = false,
                    recovered = false,
                    pendingEndpoint = true,
                    bluetoothActive = true,
                ),
                current,
            )
        assertEquals(SessionTransitionBranch.ATTEMPT_END_OLD_SCOPE, oldAttemptEnd.decision.branch)
        assertEquals(SessionPhase.ESTABLISHING, oldAttemptEnd.current.phase)
        assertEquals(setOf(SessionAction.IGNORE_OLD_ATTEMPT_END), oldAttemptEnd.decision.actions)

        val currentMedia = holder.commit(SessionEvent.MediaReady(current), current)
        assertEquals(SessionTransitionBranch.MEDIA_READY_CURRENT, currentMedia.decision.branch)
        assertEquals(SessionPhase.STREAMING, currentMedia.current.phase)
    }

    @Test
    fun inviteFromAnOlderReceiverObservationCannotPromoteTheCurrentRoundToStreaming() {
        val scope = Any()
        val client = Any()
        val current = SessionIdentity(scope = scope, observation = Any(), client = client, generation = 2L)
        val holder = SessionStateHolder(SessionPhase.ESTABLISHING)

        val staleInvite =
            holder.commit(
                SessionEvent.CtrlInvite(
                    identity = SessionIdentity(scope = scope, observation = Any(), client = client, generation = 2L),
                    cancelled = false,
                    disconnecting = false,
                    sessionStarting = false,
                    hasPendingEndpoint = false,
                    hasClient = true,
                    clientEnded = false,
                    streaming = true,
                    reconnectPolicyEnabled = false,
                ),
                current,
            )

        assertEquals(SessionTransitionBranch.INVITE_STALE, staleInvite.decision.branch)
        assertEquals(setOf(SessionAction.IGNORE_UNOWNED_INVITE), staleInvite.decision.actions)
        assertEquals(SessionPhase.ESTABLISHING, staleInvite.current.phase)
    }

    @Test
    fun receiverEndFromAnOlderGenerationCannotRetireTheCurrentRound() {
        val scope = Any()
        val client = Any()
        val current = SessionIdentity(scope = scope, client = client, generation = 2L)
        val holder = SessionStateHolder(SessionPhase.STREAMING)

        val staleEnd =
            holder.commit(
                SessionEvent.ReceiverEnded(
                    identity = SessionIdentity(scope = scope, client = client, generation = 1L),
                    bluetoothActive = false,
                ),
                current,
            )

        assertEquals(SessionTransitionBranch.RECEIVER_END_OLD_SCOPE, staleEnd.decision.branch)
        assertEquals(setOf(SessionAction.IGNORE_STALE_RECEIVER_END), staleEnd.decision.actions)
        assertEquals(SessionPhase.STREAMING, staleEnd.current.phase)
    }

    @Test
    fun currentAttemptCleanupCannotClearAnEstablishedStreamingSession() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 3L)
        val holder = SessionStateHolder(SessionPhase.STREAMING)

        val finished =
            holder.commit(
                SessionEvent.AttemptEnded(
                    identity = identity,
                    outcome = AttemptOutcome.OTHER_FAILURE,
                    scopeActive = true,
                    cancelled = false,
                    recovered = false,
                    pendingEndpoint = false,
                    identityComplete = true,
                    bluetoothActive = false,
                ),
                identity,
            )

        assertEquals(SessionTransitionBranch.ATTEMPT_END_FINISH, finished.decision.branch)
        assertEquals(SessionPhase.STREAMING, finished.current.phase)
    }

    @Test
    fun replayPendingAttemptEndPreservesStoppingPhase() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 6L)
        val holder = SessionStateHolder(SessionPhase.STOPPING)

        val pendingReplay =
            holder.commit(
                SessionEvent.AttemptEnded(
                    identity = identity,
                    outcome = AttemptOutcome.PAIRING_FAILED,
                    scopeActive = true,
                    cancelled = false,
                    recovered = false,
                    pendingEndpoint = true,
                    identityComplete = true,
                    bluetoothActive = true,
                ),
                identity,
            )

        assertEquals(SessionTransitionBranch.ATTEMPT_END_REPLAY_PENDING, pendingReplay.decision.branch)
        assertEquals(setOf(SessionAction.REPLAY_PENDING_ENDPOINT_ONCE), pendingReplay.decision.actions)
        assertEquals(SessionPhase.STOPPING, pendingReplay.current.phase)
    }

    @Test
    fun replayPendingAttemptEndPreservesStreamingPhase() {
        val identity = SessionIdentity(scope = Any(), client = Any(), generation = 7L)
        val holder = SessionStateHolder(SessionPhase.STREAMING)

        val pendingReplay =
            holder.commit(
                SessionEvent.AttemptEnded(
                    identity = identity,
                    outcome = AttemptOutcome.PAIRING_FAILED,
                    scopeActive = true,
                    cancelled = false,
                    recovered = false,
                    pendingEndpoint = true,
                    identityComplete = true,
                    bluetoothActive = false,
                ),
                identity,
            )

        assertEquals(SessionTransitionBranch.ATTEMPT_END_REPLAY_PENDING, pendingReplay.decision.branch)
        assertEquals(setOf(SessionAction.REPLAY_PENDING_ENDPOINT_ONCE), pendingReplay.decision.actions)
        assertEquals(SessionPhase.STREAMING, pendingReplay.current.phase)
    }

    @Test
    fun receiverEndTerminalStopLateWifiAndWirelessRestartKeepTheirBoundaries() {
        val identity = SessionIdentity(scope = Any(), observation = Any(), client = Any(), generation = 8L)
        val holder = SessionStateHolder(SessionPhase.STREAMING)

        val receiverEnded = holder.commit(SessionEvent.ReceiverEnded(identity, bluetoothActive = true), identity)
        assertEquals(SessionTransitionBranch.RECEIVER_ENDED, receiverEnded.decision.branch)
        assertEquals(setOf(SessionAction.RETIRE_RECEIVER_SESSION), receiverEnded.decision.actions)
        assertEquals(SessionPhase.LISTENING, receiverEnded.current.phase)

        val roundReset = holder.commit(SessionEvent.RoundReset(identity), identity)
        assertEquals(SessionTransitionBranch.ROUND_RESET, roundReset.decision.branch)
        assertEquals(setOf(SessionAction.RESET_ROUND_RESOURCES), roundReset.decision.actions)
        assertEquals(SessionPhase.LISTENING, roundReset.current.phase)

        val terminal = holder.commit(SessionEvent.DisconnectRequested(identity, alreadyStopping = false), identity)
        assertEquals(setOf(SessionAction.BEGIN_STOP), terminal.decision.actions)
        assertEquals(SessionPhase.STOPPING, terminal.current.phase)

        val lateWifiEndpoint =
            holder.commit(
                SessionEvent.EndpointObserved(
                    identity = identity,
                    observationCurrent = true,
                    cancelled = true,
                    late = true,
                    refreshCredentials = false,
                    endpointHasWifi = true,
                    streaming = false,
                    samePairingSlot = false,
                    handoffBusyForPeer = false,
                    bluetoothActive = false,
                ),
                identity,
            )
        assertEquals(SessionTransitionBranch.ENDPOINT_CANCELLED, lateWifiEndpoint.decision.branch)
        assertEquals(SessionPhase.STOPPING, lateWifiEndpoint.current.phase)

        val lateAttemptEnd =
            holder.commit(
                SessionEvent.AttemptEnded(
                    identity = identity,
                    outcome = AttemptOutcome.PAIRING_FAILED,
                    scopeActive = false,
                    cancelled = true,
                    recovered = false,
                    pendingEndpoint = true,
                    bluetoothActive = true,
                ),
                identity,
            )
        assertEquals(SessionTransitionBranch.ATTEMPT_END_CANCELLED, lateAttemptEnd.decision.branch)
        assertEquals(setOf(SessionAction.FINISH_CURRENT_ATTEMPT), lateAttemptEnd.decision.actions)
        assertEquals(SessionPhase.STOPPING, lateAttemptEnd.current.phase)

        val complete = holder.commit(SessionEvent.TeardownCompleted(SessionIdentity()), SessionIdentity())
        assertEquals(SessionTransitionBranch.TEARDOWN_COMPLETED, complete.decision.branch)
        assertEquals(setOf(SessionAction.COMPLETE_TERMINAL_DISCONNECT), complete.decision.actions)
        assertEquals(SessionPhase.IDLE, complete.current.phase)

        val wirelessRestart =
            holder.commit(
                SessionEvent.StartRequested(
                    identity = SessionIdentity(),
                    alreadyRunning = false,
                    sessionStarting = false,
                    teardownPending = false,
                ),
                SessionIdentity(),
            )
        assertEquals(SessionTransitionBranch.START_NEW, wirelessRestart.decision.branch)
        assertEquals(SessionPhase.LISTENING, wirelessRestart.current.phase)
    }

    @Test
    fun roundResetReceiverEndAndTerminalCompletionKeepDistinctBluetoothOwnership() {
        val identity = SessionIdentity(scope = Any(), observation = Any(), client = Any(), generation = 4L)
        val holder = SessionStateHolder(SessionPhase.STREAMING)

        val roundReset = holder.commit(SessionEvent.RoundReset(identity), identity)
        assertEquals(setOf(SessionAction.RESET_ROUND_RESOURCES), roundReset.decision.actions)
        assertEquals(SessionPhase.STREAMING, roundReset.current.phase)

        val receiverEnded = holder.commit(SessionEvent.ReceiverEnded(identity, bluetoothActive = true), identity)
        assertEquals(setOf(SessionAction.RETIRE_RECEIVER_SESSION), receiverEnded.decision.actions)
        assertEquals(SessionPhase.LISTENING, receiverEnded.current.phase)

        val receiverEndedWithoutBluetooth =
            holder.commit(SessionEvent.ReceiverEnded(identity, bluetoothActive = false), identity)
        assertEquals(setOf(SessionAction.RETIRE_RECEIVER_SESSION), receiverEndedWithoutBluetooth.decision.actions)
        assertEquals(SessionPhase.IDLE, receiverEndedWithoutBluetooth.current.phase)

        val terminalStop = holder.commit(SessionEvent.DisconnectRequested(identity, alreadyStopping = false), identity)
        assertEquals(setOf(SessionAction.BEGIN_STOP), terminalStop.decision.actions)
        assertEquals(SessionPhase.STOPPING, terminalStop.current.phase)

        val terminalComplete = holder.commit(SessionEvent.TeardownCompleted(SessionIdentity()), SessionIdentity())
        assertEquals(setOf(SessionAction.COMPLETE_TERMINAL_DISCONNECT), terminalComplete.decision.actions)
        assertEquals(SessionPhase.IDLE, terminalComplete.current.phase)
    }

    @Test
    fun dispatchCallbackRunsAfterStateLockIsReleased() {
        val holder = SessionStateHolder()
        val identity = SessionIdentity(scope = Any())
        val readCompleted = CountDownLatch(1)
        var phaseObservedByReader: SessionPhase? = null

        holder.commitAndDispatch(
            SessionEvent.StartRequested(
                identity = identity,
                alreadyRunning = false,
                sessionStarting = false,
                teardownPending = false,
            ),
            identity,
        ) {
            Thread {
                phaseObservedByReader = holder.snapshot().phase
                readCompleted.countDown()
            }.start()
            assertTrue("dispatch must run outside the state lock", readCompleted.await(2, TimeUnit.SECONDS))
        }

        assertEquals(SessionPhase.LISTENING, phaseObservedByReader)
    }

    @Test
    fun concurrentCommitsPublishUniqueIncreasingRevisionsWithoutLostUpdates() {
        val holder = SessionStateHolder()
        val commits = ConcurrentLinkedQueue<SessionStateCommit>()
        val ready = CountDownLatch(24)
        val start = CountDownLatch(1)
        val completed = CountDownLatch(24)

        repeat(24) {
            Thread {
                ready.countDown()
                try {
                    assertTrue(start.await(2, TimeUnit.SECONDS))
                    val identity = SessionIdentity()
                    commits +=
                        holder.commit(
                            SessionEvent.ActivityRecreated(identity),
                            identity,
                        )
                } finally {
                    completed.countDown()
                }
            }.start()
        }

        assertTrue("workers did not reach the commit barrier", ready.await(2, TimeUnit.SECONDS))
        start.countDown()
        assertTrue("concurrent commits did not finish", completed.await(2, TimeUnit.SECONDS))

        val revisions = commits.map { it.current.revision }.sorted()
        assertEquals((1L..24L).toList(), revisions)
        assertEquals(24L, holder.snapshot().revision)
    }
}
