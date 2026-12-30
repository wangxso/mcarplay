package com.mcarplay.app

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Peer
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.airplay.VirtualIap2LinkTest
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.SocketProvider
import com.mcarplay.app.session.ActiveSessionMarkerStore
import com.mcarplay.app.session.AttemptRegistry
import com.mcarplay.app.session.MarkerBacking
import com.mcarplay.app.session.RealAttemptScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.net.DatagramSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ControllerTeardownOwnershipTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun ordinaryImmediateAcknowledgementsClearMarker() = responses(0, 0, 0)

    @Test
    fun ordinarySlowStepsKeepTheirIndividualBudgets() = responses(1_200, 1_230, 1_230)

    @Test
    fun ordinarySlowStepsWithoutIapAreConfirmed() = responses(null, 1_230, 1_230)

    @Test
    fun ordinaryMissingSessionResponseRetainsMarker() = responses(0, 0, null)

    @Test
    fun ordinaryJoinSharesTheThreeSlowSteps() = responses(1_200, 1_230, 1_230, join = true)

    private fun responses(
        post: Long?,
        screen: Long,
        sessionReply: Long?,
        join: Boolean = false,
    ) {
        withMarker { session, marker ->
            if (post != null) session.installIap()
            val delays = if (post == null) listOf(screen, sessionReply) else listOf(post, screen, sessionReply)
            val expected = if (post == null) listOf("screen", "session") else listOf("post", "screen", "session")
            val responses = CopyOnWriteArrayList<Long>()
            val start = System.nanoTime()
            session.replyDelay = {
                when (it) {
                    "post" -> post
                    "screen" -> screen
                    "session" -> sessionReply
                    else -> error(it)
                }
            }
            session.replied = {
                responses += elapsed(start)
            }
            session.disconnect()
            val joining =
                if (join) {
                    awaitCondition { session.requests.size >= 2 }
                    session.workers.submit<Boolean> { session.client.teardownSession() }
                } else {
                    null
                }
            val done = SessionController.awaitDisconnect(6_000)
            val finish = elapsed(start)
            val joined = joining?.get(1, TimeUnit.SECONDS)
            val active = marker.active()
            val closed = session.bothClosed()
            if (sessionReply != null) awaitCondition { responses.size == session.requests.size }
            val state = "done=$done ms=$finish calls=${session.requests} replies=$responses active=$active closed=$closed joined=$joined"
            println(state)
            assertTrue(state, done && closed && joined != false)
            assertEquals(expected, session.requests)
            assertEquals(delays.filterNotNull().size, responses.size)
            responses.zipWithNext().forEachIndexed { index, (before, after) ->
                assertTrue(state, after - before >= requireNotNull(delays[index + 1]) + 130)
            }
            assertEquals(state, sessionReply == null, active)
            assertEquals(active, marker.active())
            assertEquals(sessionReply != null, session.confirmed.count == 0L)
            session.checkReplacement()
        }
    }

    @Test
    fun ordinaryConfirmedBeforeBlockedSuccessLog() {
        withMarker { session, marker ->
            session.pauseFailure = true
            val start = System.nanoTime()
            session.disconnect()
            assertTrue(session.confirmed.await(2, TimeUnit.SECONDS))
            Thread.sleep(3_800)
            val done = SessionController.awaitDisconnect(1)
            val active = marker.active()
            val released = elapsed(start)
            session.releaseFailure.countDown()
            session.assertFinished()
            session.assertSenderExited()
            val state = "release=$released done=$done active=$active after=${marker.active()} calls=${session.requests}"
            println(state)
            assertFalse(state, active || marker.active())
            assertEquals(listOf("screen", "session"), session.requests)
        }
    }

    @Test
    fun gracefulConfirmedBeforeOrdinaryJoin() = pausedGraceful(early = true)

    @Test
    fun gracefulConfirmedBeforeLateDisconnect() = pausedGraceful(early = false)

    @Test
    fun gracefulClosingLogPreservesConfirmation() = pausedGraceful(early = false, closing = true)

    private fun pausedGraceful(
        early: Boolean,
        closing: Boolean = false,
    ) {
        withMarker { session, marker ->
            session.pauseFailure = !closing
            session.pauseCloseLog = closing
            val start = System.nanoTime()
            val graceful = session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }
            assertTrue(session.confirmed.await(2, TimeUnit.SECONDS))
            if (closing) assertTrue(session.closing.await(2, TimeUnit.SECONDS))
            if (early) session.disconnect()
            val result = graceful.get(2, TimeUnit.SECONDS)
            val finish = elapsed(start)
            val closed = session.bothClosed()
            if (!early) session.disconnect()
            session.assertFinished()
            val active = marker.active()
            session.checkReplacement(afterRecord = {
                marker.mark(it)
                session.releaseFailure.countDown()
                session.resumePhysicalClose.countDown()
                session.assertSenderExited()
                assertTrue(marker.active() && it.sessionActive)
            })
            val state = "early=$early closing=$closing result=$result ms=$finish closed=$closed active=$active calls=${session.requests}"
            println(state)
            assertTrue(state, !result && finish in 700..1_600 && closed && !active)
            assertEquals(listOf("screen", "session"), session.requests)
            assertNull(session.nextPath())
        }
    }

    @Test
    fun gracefulTimeoutDoesNotWaitForMarkerStorage() {
        withMarker { session, marker ->
            marker.pauseClear = true
            val start = System.nanoTime()
            val graceful = session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }
            assertTrue(marker.clearing.await(2, TimeUnit.SECONDS))
            assertFalse(graceful.get(2, TimeUnit.SECONDS))
            val finish = elapsed(start)
            println("storage ms=$finish closed=${session.bothClosed()}")
            assertTrue(finish in 700..1_600 && session.bothClosed())
            marker.resumeClear.countDown()
            session.disconnect()
            session.assertFinished()
            assertFalse(marker.active())
            session.assertSenderExited()
        }
    }

    @Test
    fun gracefulRevokedBeforeResponseCannotConfirmLater() {
        withMarker { session, marker ->
            session.replyDelay = { if (it == "session") 1_050 else 0 }
            val reply = CountDownLatch(2)
            session.replied = { reply.countDown() }
            assertFalse(SessionController.boundedGracefulTeardown(750))
            session.disconnect()
            session.assertFinished()
            assertTrue(marker.active())
            session.checkReplacement(afterRecord = {
                marker.mark(it)
                assertTrue(reply.await(2, TimeUnit.SECONDS))
                assertTrue(marker.active() && it.sessionActive)
                assertEquals(1L, session.confirmed.count)
            })
        }
    }

    @Test
    fun gracefulLateLogCannotClearSameClientAfterReconnect() {
        withMarker { session, marker ->
            session.pauseFailure = true
            val graceful = session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }
            assertTrue(session.confirmed.await(2, TimeUnit.SECONDS))
            assertFalse(graceful.get(2, TimeUnit.SECONDS))
            session.client.close()
            assertFalse(marker.active())
            assertTrue(session.client.reconnect())
            assertTrue(session.client.record())
            marker.mark(session.client)
            session.releaseFailure.countDown()
            session.assertSenderExited()
            assertTrue(marker.active() && session.client.sessionActive)
            assertEquals(listOf("TEARDOWN", "TEARDOWN", "RECORD"), List(3) { session.peer.next()!!.method })
            assertNull(session.peer.next(120))
        }
    }

    @Test
    fun ordinaryRevocationWhileAwaitingSessionCannotClearReplacement() {
        withMarker { session, marker ->
            val received = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val replied = CountDownLatch(1)
            val owner = AtomicReference<Thread>()
            session.peer.reply = { request ->
                if (request.body.isEmpty()) {
                    received.countDown()
                    check(resume.await(6, TimeUnit.SECONDS))
                    try {
                        request.respond(200)
                    } finally {
                        replied.countDown()
                    }
                } else {
                    request.respond(200)
                }
            }
            try {
                val result =
                    session.workers.submit<Boolean> {
                        owner.set(Thread.currentThread())
                        session.client.stopLikeIphone()
                    }
                assertTrue(received.await(2, TimeUnit.SECONDS))
                owner.get().interrupt()
                assertFalse(result.get(2, TimeUnit.SECONDS))
                assertTrue(session.bothClosed() && marker.active())
                session.disconnect()
                session.assertFinished()
                session.checkReplacement(afterRecord = {
                    marker.mark(it)
                    resume.countDown()
                    assertTrue(replied.await(2, TimeUnit.SECONDS))
                    assertTrue(marker.active() && it.sessionActive)
                    assertEquals(1L, session.confirmed.count)
                })
                assertEquals(listOf("TEARDOWN", "TEARDOWN"), List(2) { session.peer.next()!!.method })
                assertNull(session.peer.next(120))
            } finally {
                resume.countDown()
            }
        }
    }

    @Test
    fun ordinaryFailedAttemptDoesNotBecomeAnEmptySuccess() {
        Session(false).use { session ->
            session.start(active = true)
            session.peer.reply = { request -> request.respond(if (request.body.isEmpty()) 500 else 200) }
            assertFalse(session.client.stopLikeIphone())
            assertFalse(session.client.teardownSession { error("failed session") })
            session.client.close()
            assertFalse(session.client.teardownSession { error("failed session") })
            session.client.close()
            assertFalse(session.client.teardownSession())
            assertTrue(session.client.reconnect())
            assertTrue(session.client.teardownSession { error("new session") })
            assertEquals(listOf("TEARDOWN", "TEARDOWN"), List(2) { session.peer.next()!!.method })
            assertNull(session.peer.next(120))
        }
    }

    @Test
    fun ordinaryInterruptOwnerReleasesThePausedSender() {
        Session(false).use { session ->
            session.start(active = true)
            session.pauseGraceful = true
            val thread = AtomicReference<Thread>()
            val owner =
                session.workers.submit<Boolean> {
                    thread.set(Thread.currentThread())
                    session.client.stopLikeIphone()
                }
            assertTrue(session.announced.await(2, TimeUnit.SECONDS))
            thread.get().interrupt()
            assertFalse(owner.get(2, TimeUnit.SECONDS))
            assertTrue(session.bothClosed())
            session.releaseGraceful.countDown()
            session.assertSenderExited()
            assertNull(session.peer.next(120))
        }
    }

    @Test
    fun ordinaryInterruptedJoinDoesNotAbortOwner() = joinPaused(interrupt = true)

    @Test
    fun ordinaryJoinDoesNotResetStalledSenderDeadline() = joinPaused(interrupt = false)

    private fun joinPaused(interrupt: Boolean) {
        Session(false).use { session ->
            session.start(active = true)
            session.pauseGraceful = true
            val start = System.nanoTime()
            val owner = session.workers.submit<Boolean> { session.client.stopLikeIphone() }
            assertTrue(session.announced.await(2, TimeUnit.SECONDS))
            if (!interrupt) Thread.sleep(600)
            val waiter = AtomicReference<Thread>()
            val joining =
                session.workers.submit<Pair<Boolean, Boolean>> {
                    waiter.set(Thread.currentThread())
                    session.client.teardownSession() to Thread.currentThread().isInterrupted
                }
            awaitCondition { waiter.get()?.state == Thread.State.TIMED_WAITING }
            if (interrupt) waiter.get().interrupt()
            val result = joining.get(5, TimeUnit.SECONDS)
            val finish = elapsed(start)
            session.releaseGraceful.countDown()
            val sent = owner.get(2, TimeUnit.SECONDS)
            session.assertSenderExited()
            println("interrupt=$interrupt joined=$result owner=$sent ms=$finish closed=${session.bothClosed()} calls=${session.requests}")
            assertEquals(false to interrupt, result)
            assertEquals(interrupt, sent)
            assertEquals(!interrupt, session.bothClosed())
            if (!interrupt) assertTrue(finish in 3_250..3_950)
            assertEquals(if (interrupt) listOf("screen", "session") else emptyList(), session.requests)
        }
    }

    @Test
    fun ordinaryEmptyTeardownAfterUnusedCloseRemainsIdempotent() {
        Session(false).use { session ->
            assertNull(session.client.runSetup())
            session.client.close()
            assertTrue(session.client.teardownSession { error("empty session") })
            assertFalse(session.client.stopLikeIphone())
            assertTrue(session.requests.isEmpty())
        }
    }

    @Test
    fun ordinaryRepeatAfterConfirmationIsAnEmptyOperation() {
        Session(false).use { session ->
            session.start()
            var callbacks = 0
            assertTrue(session.client.teardownSession { callbacks++ })
            assertTrue(session.client.teardownSession { callbacks++ })
            assertEquals(1, callbacks)
            assertEquals(listOf("session"), session.requests)
            assertNull(session.nextPath())
        }
    }

    private fun elapsed(start: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

    private fun withMarker(body: (Session, Marker) -> Unit) {
        Session(false).use { session ->
            Marker().use { marker ->
                session.start(active = true)
                marker.mark(session.client)
                body(session, marker)
            }
        }
    }

    internal inner class Marker :
        MarkerBacking,
        AutoCloseable {
        private var value: String? = null
        val store = ActiveSessionMarkerStore(this)
        private val controller = SessionController::class.java
        private val owner =
            controller.declaredFields
                .single { it.name == "markerControl" || it.name == "markerClient" }
                .apply { isAccessible = true }
        private val savedOwner = owner.get(null)
        private val stores = reference("activeSessionMarkerRef")
        private val recoveries = reference("dirtySessionRecoveryRef")
        private val savedStore = stores.getAndSet(store)
        private val savedRecovery = recoveries.getAndSet(null)
        val clearing = CountDownLatch(1)
        val resumeClear = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Boolean>()
        val attempts = CopyOnWriteArrayList<String>()
        val lock = requireNotNull(controller.getDeclaredField("activeSessionMarkerLock").apply { isAccessible = true }.get(null))
        var failClears = 0
        var failWrites = 0
        val writing = CountDownLatch(1)
        val resumeWrite = CountDownLatch(1)
        var pauseRegistration = false

        @Volatile
        var pauseClear = false

        @Suppress("UNCHECKED_CAST")
        private fun reference(name: String) =
            controller.getDeclaredField(name).apply { isAccessible = true }.get(null) as AtomicReference<Any?>

        fun mark(client: AirPlayClient) {
            register(client)
            assertTrue(active())
        }

        fun prepare() {
            controller.declaredMethods.single { it.name == "dirtyRecovery" }.apply {
                isAccessible = true
                invoke(SessionController, context)
            }
        }

        fun register(client: AirPlayClient) {
            controller.declaredMethods.single { it.name == "markActiveAirPlaySession" }.apply {
                isAccessible = true
                val accepted =
                    if (parameterTypes.last() == AirPlayClient::class.java) {
                        client
                    } else {
                        AirPlayClient::class.java
                            .getDeclaredField("recordedSession")
                            .apply { isAccessible = true }
                            .get(client)
                    }
                invoke(SessionController, context, null, accepted)
            }
        }

        fun active(): Boolean = requireNotNull(store.peek()).active

        override fun read(): String? = value

        override fun writeSync(value: String?) {
            val active = value?.contains("\"active\":true") == true
            if (active) {
                if (pauseRegistration) {
                    writing.countDown()
                    check(resumeWrite.await(5, TimeUnit.SECONDS))
                }
                if (failWrites > 0) {
                    failWrites--
                    throw java.io.IOException("simulated registration failure")
                }
            } else {
                val thread = Thread.currentThread()
                attempts += "${thread.name}/${thread.isInterrupted}"
                if (pauseClear) {
                    clearing.countDown()
                    check(resumeClear.await(5, TimeUnit.SECONDS))
                }
                if (failClears > 0) {
                    failClears--
                    throw java.io.IOException("simulated write failure")
                }
            }
            this.value = value
            writes += active
        }

        override fun close() {
            resumeWrite.countDown()
            resumeClear.countDown()
            stores.set(savedStore)
            recoveries.set(savedRecovery)
            owner.set(null, savedOwner)
        }
    }

    @Test
    fun halfClosedEventCannotWriteAfterDisconnectAndReplacement() = lastWrite("disconnect")

    @Test
    fun halfClosedEventCannotWriteAfterGracefulStopAndReplacement() = lastWrite("graceful")

    @Test
    fun halfClosedEventCannotWriteAfterMediaFailureAndReplacement() = lastWrite("failure")

    @Test
    fun openEventCannotWriteAfterDisconnectAndReplacement() = lastWrite("open")

    private fun lastWrite(path: String) {
        Session(false).use { session ->
            session.start(active = path != "failure", gateEvent = true)
            val event = session.channel("eventCommandSocket") as FinalWriteSocket
            try {
                assertTrue(session.client.postEventCommand(mapOf("type" to "ready")))
                val remote = requireNotNull(session.peer.next()).connection.socket
                assertEquals(event.localPort, remote.port)
                event.armed = true
                val writing = session.workers.submit<Boolean> { session.client.postEventCommand(mapOf("type" to "late")) }
                assertTrue(event.writing.await(2, TimeUnit.SECONDS))
                if (path != "open") {
                    remote.shutdownOutput()
                    assertTrue(event.readerClosing.await(2, TimeUnit.SECONDS))
                    assertTrue(session.logs.any { "EOF" in it })
                    assertFalse(event.isClosed)
                }
                if (path == "graceful") {
                    assertTrue(session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }.get(2, TimeUnit.SECONDS))
                }
                if (path == "failure") session.workers.submit { session.failMedia() }.get(2, TimeUnit.SECONDS)
                session.disconnect()
                val done = SessionController.awaitDisconnect(2_200)
                val closed = session.bothClosed()
                if (!done) event.resumeWrite.countDown()
                assertTrue("disconnect stalled while writing", done)
                session.checkReplacement(afterRecord = {
                    event.resumeWrite.countDown()
                    val sent = writing.get(2, TimeUnit.SECONDS)
                    val late = session.nextPath()
                    val state = "path=$path closed=$closed sent=$sent late=$late calls=${session.requests}"
                    println(state)
                    assertTrue(state, closed && !sent && late == null)
                    event.resumeClose.countDown()
                    session.reader.get(2, TimeUnit.SECONDS)
                    assertTrue(it.sessionActive)
                })
                assertEquals(if (path == "failure") listOf("session") else listOf("screen", "session"), session.requests)
            } finally {
                event.resumeWrite.countDown()
                event.resumeClose.countDown()
            }
        }
    }

    private class FinalWriteSocket(
        port: Int,
    ) : Socket("127.0.0.1", port) {
        val writing = CountDownLatch(1)
        val readerClosing = CountDownLatch(1)
        val resumeClose = CountDownLatch(1)
        val resumeWrite = CountDownLatch(1)

        @Volatile
        var armed = false

        @Volatile
        var reader: Thread? = null

        override fun getOutputStream(): OutputStream =
            object : FilterOutputStream(super.getOutputStream()) {
                override fun write(data: ByteArray) {
                    if (armed) {
                        writing.countDown()
                        check(resumeWrite.await(10, TimeUnit.SECONDS))
                    }
                    out.write(data)
                }
            }

        override fun close() {
            if (Thread.currentThread() === reader) {
                readerClosing.countDown()
                check(resumeClose.await(10, TimeUnit.SECONDS))
            }
            super.close()
        }
    }

    @Test
    fun disconnectFirstClosesBlockedEventWriterAfterControlAck() = eventWriter(disconnectFirst = true, leased = true)

    @Test
    fun disconnectFirstClosesBlockedEventWriterWithoutLease() = eventWriter(disconnectFirst = true, leased = false)

    @Test
    fun mediaFailureFirstClosesBlockedEventWriterAfterControlAck() = eventWriter(disconnectFirst = false, leased = true)

    @Test
    fun mediaFailureFirstClosesBlockedEventWriterWithoutLease() = eventWriter(disconnectFirst = false, leased = false)

    private fun eventWriter(
        disconnectFirst: Boolean,
        leased: Boolean,
    ) {
        Session(leased).use { session ->
            session.start()
            val event = session.channel("eventCommandSocket")
            event.sendBufferSize = 4_096
            val writer = AtomicReference<Thread>()
            session.blockEvent = true
            assertTrue(session.client.postEventCommand(mapOf("type" to "pause")))
            assertTrue(session.eventPaused.await(2, TimeUnit.SECONDS))
            val writing =
                session.workers.submit<Boolean> {
                    writer.set(Thread.currentThread())
                    session.client.postEventCommand(mapOf("data" to ByteArray(8 * 1024 * 1024)))
                }
            awaitCondition {
                writer.get()?.stackTrace?.any { it.methodName == "implWrite" || it.methodName == "socketWrite0" } == true
            }
            if (disconnectFirst) session.disconnect()
            val failure = session.workers.submit { session.failMedia() }
            assertTrue(session.confirmed.await(3, TimeUnit.SECONDS))
            if (!disconnectFirst) session.disconnect()
            session.assertFinished()
            failure.get(2, TimeUnit.SECONDS)
            assertFalse(writing.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("session"), session.requests)
            session.checkReplacement()
        }
    }

    @Test
    fun disconnectFirstAbortsBlockedTeardownWrite() = controlWriter(disconnectFirst = true, waitingForLock = false)

    @Test
    fun failureFirstAbortsBlockedTeardownWrite() = controlWriter(disconnectFirst = false, waitingForLock = false)

    @Test
    fun disconnectFirstAbortsWriterAheadOfTeardown() = controlWriter(disconnectFirst = true, waitingForLock = true)

    @Test
    fun failureFirstAbortsWriterAheadOfTeardown() = controlWriter(disconnectFirst = false, waitingForLock = true)

    private fun controlWriter(
        disconnectFirst: Boolean,
        waitingForLock: Boolean,
    ) {
        Session(false).use { session ->
            session.start(gated = true)
            val gate = session.control as GatedSocket
            gate.armed = true
            if (waitingForLock) {
                session.client.postControlIap(byteArrayOf(1))
                assertTrue(gate.writing.await(2, TimeUnit.SECONDS))
            }
            if (disconnectFirst) session.disconnect()
            val failure = session.workers.submit { session.failMedia() }
            assertTrue(gate.writing.await(2, TimeUnit.SECONDS))
            if (!disconnectFirst) {
                awaitCondition { SessionController.currentClientForTest() == null }
                session.disconnect()
            }
            session.assertFinished()
            failure.get(2, TimeUnit.SECONDS)
            assertTrue(gate.returned.await(1, TimeUnit.SECONDS))
            assertTrue(session.requests.isEmpty())
            session.checkReplacement()
        }
    }

    @Test
    fun gracefulStopAndFailedScreenShareOneSessionRequest() = competingStop(leased = false, disconnectFirst = false)

    @Test
    fun gracefulStopAndFailedScreenShareOneSessionRequestWithLease() = competingStop(leased = true, disconnectFirst = false)

    @Test
    fun disconnectAndGracefulStopShareOneSessionRequest() = competingStop(leased = false, disconnectFirst = true)

    @Test
    fun disconnectAndGracefulStopShareOneSessionRequestWithLease() = competingStop(leased = true, disconnectFirst = true)

    private fun competingStop(
        leased: Boolean,
        disconnectFirst: Boolean,
    ) {
        val observed = concurrentStop(leased, disconnectFirst)
        assertEquals(listOf("screen", "session"), observed.requests)
        assertTrue(observed.confirmed)
    }

    internal data class ConcurrentStop(
        val confirmed: Boolean,
        val requests: List<String>,
        val closed: Boolean,
        val logs: List<String>,
    )

    internal fun concurrentStop(
        leased: Boolean,
        disconnectFirst: Boolean,
    ): ConcurrentStop {
        Session(leased).use { session ->
            session.start(active = true)
            session.pauseGraceful = true
            val graceful = session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }
            assertTrue(session.announced.await(2, TimeUnit.SECONDS))
            assertNull(session.client.runScreenStream(null, null))
            if (disconnectFirst) session.disconnect()
            val failure = session.workers.submit { session.failMedia() }
            awaitCondition { SessionController.currentClientForTest() == null }
            if (!disconnectFirst) session.disconnect()
            session.confirmed.await(140, TimeUnit.MILLISECONDS)
            session.releaseGraceful.countDown()
            val result = graceful.get(2, TimeUnit.SECONDS)
            session.releaseFailure.countDown()
            failure.get(3, TimeUnit.SECONDS)
            session.assertFinished()
            session.checkReplacement()
            return ConcurrentStop(result, session.requests.toList(), session.bothClosed(), session.logs.toList())
        }
    }

    @Test
    fun lateFailureConfirmationCannotCloseTheNextClient() {
        Session(true).use { session ->
            session.start()
            session.pauseFailure = true
            val failure = session.workers.submit { session.failMedia() }
            assertTrue(session.confirmed.await(3, TimeUnit.SECONDS))
            session.disconnect()
            session.assertFinished()
            assertEquals(1L, session.callbackReturned.count)
            session.checkReplacement {
                session.releaseFailure.countDown()
                assertTrue(session.callbackReturned.await(2, TimeUnit.SECONDS))
                failure.get(2, TimeUnit.SECONDS)
            }
            assertEquals(listOf("session"), session.requests)
        }
    }

    @Test
    fun senderDeadlineThenPendingDeadlineCloseBothChannels() = competingAbort(leased = false)

    @Test
    fun senderDeadlineThenPendingDeadlineCloseBothLeasedChannels() = competingAbort(leased = true)

    @Test
    fun interruptedSenderAndPendingTimeoutCloseBothChannels() = competingAbort(leased = false, interrupt = "sender")

    @Test
    fun interruptedPendingThenSenderRevokesTheSameChannels() = competingAbort(leased = true, interrupt = "pending")

    private fun competingAbort(
        leased: Boolean,
        interrupt: String = "",
    ) {
        Session(leased, gatedProvider = leased).use { session ->
            session.start(gated = true)
            session.pauseFailure = true
            session.pausePhysicalClose = true
            val writing = session.pauseEventWrite()
            val owner = AtomicReference<Thread>()
            val start = System.nanoTime()
            val failure =
                session.workers.submit {
                    owner.set(Thread.currentThread())
                    session.failMedia()
                }
            assertTrue(session.confirmed.await(2, TimeUnit.SECONDS))
            if (interrupt.isEmpty()) Thread.sleep(150)
            session.disconnect()
            if (interrupt == "pending") {
                val pending = AtomicReference<Thread>()
                awaitCondition {
                    val waiting =
                        Thread.getAllStackTraces().entries.firstOrNull { (_, trace) ->
                            trace.any { it.className.endsWith(".PendingTeardown") && it.methodName == "awaitOrAbort" }
                        }
                    pending.set(waiting?.key)
                    waiting != null
                }
                pending.get().interrupt()
            }
            if (interrupt == "sender") owner.get().interrupt()
            assertTrue(session.closing.await(4_000, TimeUnit.MILLISECONDS))
            assertTrue(session.control.isClosed)
            if (interrupt == "pending") owner.get().interrupt()
            val done =
                if (interrupt == "pending") {
                    failure.get(2, TimeUnit.SECONDS)
                    failure.isDone
                } else {
                    SessionController.awaitDisconnect(4_000)
                }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            val closed = session.bothClosed()
            session.resumeWrite.countDown()
            val sent = writing.get(2, TimeUnit.SECONDS)
            val late = session.nextPath()
            val state = "done=$done closed=$closed sent=$sent late=$late elapsed=$elapsed requests=${session.requests}"
            println("abort leased=$leased interrupt=$interrupt $state")
            assertTrue(state, done && closed && !sent && late == null && elapsed < 4_500)
            if (interrupt == "pending") {
                session.resumePhysicalClose.countDown()
                session.assertFinished()
            }
            session.checkReplacement {
                session.resumePhysicalClose.countDown()
                session.releaseFailure.countDown()
                failure.get(2, TimeUnit.SECONDS)
                session.assertSenderExited()
            }
            assertEquals(listOf("session"), session.requests)
        }
    }

    @Test
    fun confirmedGracefulStopClosesChannelsBeforeBlockedLog() = verifyGraceful(leased = false)

    @Test
    fun confirmedGracefulStopClosesLeasedChannelsBeforeBlockedLog() = verifyGraceful(leased = true)

    @Test
    fun confirmedGracefulStopStillClosesBothDuringPhysicalClose() = verifyGraceful(leased = false, physical = true)

    @Test
    fun confirmedGracefulStopWithoutWriterClosesBeforeBlockedLog() = verifyGraceful(leased = false, writer = false)

    @Test
    fun disconnectBeforeGracefulDeadlineHelpsFinishDetachedClose() = earlyDisconnect(leased = false)

    @Test
    fun disconnectBeforeGracefulDeadlineHelpsFinishDetachedLeasedClose() = earlyDisconnect(leased = true)

    private fun earlyDisconnect(leased: Boolean) {
        Session(leased, gatedProvider = leased).use { session ->
            session.start(active = true, gated = true)
            val writing = session.pauseEventWrite()
            session.pausePhysicalClose = true
            val graceful = session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }
            assertTrue(session.closing.await(2, TimeUnit.SECONDS))
            assertTrue(session.confirmed.await(1, TimeUnit.SECONDS))
            session.disconnect()
            val done = SessionController.awaitDisconnect(450)
            val closed = session.bothClosed()
            val early = !graceful.isDone
            session.resumeWrite.countDown()
            val sent = writing.get(2, TimeUnit.SECONDS)
            val late = session.nextPath()
            val state = "done=$done closed=$closed early=$early sent=$sent late=$late requests=${session.requests}"
            println("early-disconnect leased=$leased $state")
            assertTrue(state, early && done && closed && !sent && late == null)
            assertEquals(listOf("screen", "session"), session.requests)
            session.checkReplacement {
                assertFalse(graceful.get(2, TimeUnit.SECONDS))
                session.resumePhysicalClose.countDown()
                session.assertSenderExited()
            }
        }
    }

    private fun verifyGraceful(
        leased: Boolean,
        writer: Boolean = true,
        physical: Boolean = false,
    ) {
        val result = graceful(leased, writer, physical)
        val state = result.copy(logs = emptyList()).toString()
        println("graceful leased=$leased writer=$writer physical=$physical $state")
        assertFalse(state, result.confirmed)
        assertTrue(state, result.elapsed in 700..1_600)
        assertTrue(state, result.atTimeout && result.done && result.controlClosed && result.eventClosed)
        assertFalse(state, result.sent)
        assertNull(state, result.late)
        assertEquals(listOf("screen", "session"), result.requests)
    }

    internal data class GracefulObservation(
        val confirmed: Boolean,
        val elapsed: Long,
        val atTimeout: Boolean,
        val done: Boolean,
        val controlClosed: Boolean,
        val eventClosed: Boolean,
        val sent: Boolean,
        val late: String?,
        val requests: List<String>,
        val logs: List<String>,
    )

    internal fun graceful(
        leased: Boolean,
        writer: Boolean,
        physical: Boolean = false,
    ): GracefulObservation {
        Session(leased, gatedProvider = leased).use { session ->
            session.start(active = true, gated = physical)
            val writing = if (writer) session.pauseEventWrite() else null
            session.pausePhysicalClose = physical
            session.pauseCloseLog = !physical
            val start = System.nanoTime()
            val graceful = session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }
            assertTrue(session.closing.await(2, TimeUnit.SECONDS))
            assertTrue(session.confirmed.await(1, TimeUnit.SECONDS))
            val result = graceful.get(2, TimeUnit.SECONDS)
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            val atTimeout = session.bothClosed()
            session.disconnect()
            val done = SessionController.awaitDisconnect(1_200)
            val controlClosed = session.control.isClosed
            val eventClosed = session.eventClosed()
            session.resumeWrite.countDown()
            val sent = writing?.get(2, TimeUnit.SECONDS) == true
            val late = session.nextPath()
            if (done) {
                session.checkReplacement {
                    session.resumePhysicalClose.countDown()
                    session.assertSenderExited()
                }
            }
            return GracefulObservation(
                result,
                elapsed,
                atTimeout,
                done,
                controlClosed,
                eventClosed,
                sent,
                late,
                session.requests.toList(),
                session.logs.toList(),
            )
        }
    }

    private class GatedSocket(
        private val delegate: Socket,
        private val onClosed: () -> Unit,
    ) : Socket() {
        val writing = CountDownLatch(1)
        val returned = CountDownLatch(1)
        private val closed = CountDownLatch(1)

        @Volatile
        var armed = false

        override fun isClosed() = delegate.isClosed

        override fun isConnected() = delegate.isConnected

        override fun getInputStream(): InputStream = delegate.getInputStream()

        override fun getOutputStream(): OutputStream =
            object : FilterOutputStream(delegate.getOutputStream()) {
                override fun write(data: ByteArray) {
                    if (armed) {
                        writing.countDown()
                        check(closed.await(12, TimeUnit.SECONDS))
                        returned.countDown()
                    }
                    out.write(data)
                }
            }

        override fun close() {
            delegate.close()
            closed.countDown()
            onClosed()
        }
    }

    internal inner class Session(
        leased: Boolean,
        gatedProvider: Boolean = false,
    ) : AutoCloseable {
        private val savedClient = SessionController.currentClientForTest()
        private val savedCancellation = SessionController.connectCancelledForTest()
        private val registry =
            SessionController::class.java
                .getDeclaredField("attemptRegistry")
                .apply { isAccessible = true }
                .get(null) as AttemptRegistry
        private val scope = RealAttemptScope("teardown", null)

        @Volatile
        private var providerCreated = false
        private val provider =
            object : SocketProvider {
                private val first = AtomicBoolean(true)

                override fun tcp(): Socket {
                    providerCreated = true
                    val controlSocket = first.getAndSet(false)
                    return object : Socket() {
                        override fun close() {
                            super.close()
                            if (controlSocket) afterControlClose()
                        }

                        override fun getOutputStream(): OutputStream {
                            val stream = super.getOutputStream()
                            if (controlSocket) return stream
                            return object : FilterOutputStream(stream) {
                                override fun write(data: ByteArray) {
                                    pauseWriter()
                                    stream.write(data)
                                }
                            }
                        }
                    }
                }

                override fun udp() = DatagramSocket()

                override fun bind(socket: Socket) = Unit

                override fun bind(socket: DatagramSocket) = Unit
            }
        private val lease = if (leased) scope.own(SocketLease(if (gatedProvider) provider else null, {})) else null
        val peer = Peer()
        private val target = CarPlayEndpoint("test", "", 0, 0, peer.port, null, null, null, listOf("127.0.0.1"))
        val workers = Executors.newFixedThreadPool(3)
        val requests = CopyOnWriteArrayList<String>()
        val logs = CopyOnWriteArrayList<String>()
        val closing = CountDownLatch(1)
        val resumePhysicalClose = CountDownLatch(1)
        val resumeWrite = CountDownLatch(1)
        private val writerEntered = CountDownLatch(1)
        private val closingThread = AtomicReference<Thread>()
        private val sender = AtomicReference<Thread>()
        val confirmed = CountDownLatch(1)
        val announced = CountDownLatch(1)
        val releaseGraceful = CountDownLatch(1)
        val releaseFailure = CountDownLatch(1)
        val callbackReturned = CountDownLatch(1)
        val eventPaused = CountDownLatch(1)
        private val releaseEvent = CountDownLatch(1)
        private val orderlyThread = AtomicReference<Thread>()
        lateinit var control: Socket
        private lateinit var event: Socket
        lateinit var reader: java.util.concurrent.Future<*>

        @Volatile
        var blockEvent = false

        @Volatile
        var pauseGraceful = false

        @Volatile
        var pauseFailure = false

        @Volatile
        var pausePhysicalClose = false

        @Volatile
        var pauseCloseLog = false

        val client = AirPlayClient(target, ::observe, socketLease = lease)
        var replyDelay: ((String) -> Long?)? = null
        var replied: () -> Unit = {}

        fun installIap() {
            val harness = VirtualIap2LinkTest.Harness()
            harness.link.armMib3()
            harness.car.start(0)
            harness.exchangeUntilNormal()
            harness.deliverControl = { client.postControlIap(it) }
            AirPlayClient::class.java
                .getDeclaredField("iapLink")
                .apply { isAccessible = true }
                .set(client, harness.link)
        }

        private fun pauseClose() {
            if (!closingThread.compareAndSet(null, Thread.currentThread())) return
            closing.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(11)
            while (resumePhysicalClose.count != 0L) {
                try {
                    check(resumePhysicalClose.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
                } catch (_: InterruptedException) {
                    continue
                }
            }
        }

        private fun afterControlClose() {
            if (pausePhysicalClose) pauseClose()
        }

        private fun pauseWriter() {
            writerEntered.countDown()
            check(resumeWrite.await(12, TimeUnit.SECONDS))
        }

        fun pauseEventWrite(): java.util.concurrent.Future<Boolean> {
            val command = mapOf("type" to "late")
            val gated =
                object : Map<String, String> by command {
                    override val keys: Set<String>
                        get() {
                            if (!providerCreated) pauseWriter()
                            return command.keys
                        }
                }
            val writing = workers.submit<Boolean> { client.postEventCommand(gated) }
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
            return writing
        }

        fun eventClosed(): Boolean = event.isClosed

        fun bothClosed(): Boolean = control.isClosed && event.isClosed

        fun nextPath(): String? {
            repeat(requests.size) { assertEquals("TEARDOWN", peer.next(120)?.method) }
            return peer.next(120)?.path
        }

        fun assertSenderExited() {
            val captured = listOfNotNull(sender.get(), closingThread.get(), orderlyThread.get())
            captured.distinct().filter { it.name.endsWith("teardown") }.forEach {
                it.join(2_000)
                assertFalse(it.name, it.isAlive)
            }
        }

        private fun observe(line: String) {
            logs += line
            if (pauseCloseLog && "CONFIRMED_DISCONNECTED" in line && client.sessionStopping && !client.sessionActive) pauseClose()
            if ("有序断开——" in line && orderlyThread.compareAndSet(null, Thread.currentThread()) && pauseGraceful) {
                announced.countDown()
                check(releaseGraceful.await(4, TimeUnit.SECONDS))
            }
            if ("TEARDOWN（会话）[RTSP/1.0 200" in line) {
                sender.set(Thread.currentThread())
                confirmed.countDown()
                if (pauseFailure || (pauseGraceful && Thread.currentThread() !== orderlyThread.get())) {
                    check(releaseFailure.await(10, TimeUnit.SECONDS))
                    callbackReturned.countDown()
                }
            }
        }

        fun channel(name: String): Socket =
            AirPlayClient::class.java
                .getDeclaredField(name)
                .apply { isAccessible = true }
                .get(client) as Socket

        fun start(
            active: Boolean = false,
            gated: Boolean = false,
            gateEvent: Boolean = false,
        ) {
            assertFalse(SessionController.isDisconnecting())
            peer.reply = reply@{ request ->
                val delay = replyDelay
                if (delay != null) {
                    val step =
                        when {
                            request.method == "POST" && request.path == "/command" -> "post"
                            request.method != "TEARDOWN" -> "unexpected"
                            request.body.isEmpty() || BinaryPlist.parse(request.body) == emptyMap<Any, Any>() -> "session"
                            else -> "screen"
                        }
                    requests += step
                    delay(step)?.let { millis ->
                        Thread.sleep(millis)
                        try {
                            request.respond(200)
                        } finally {
                            replied()
                        }
                    }
                    return@reply
                }
                when (request.method) {
                    "SETUP" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to peer.port.toLong())))
                    "GET" -> request.respond(200, BinaryPlist.encode(mapOf("model" to "test")))
                    "RECORD" -> request.respond(if (active) 200 else 500)
                    "TEARDOWN" -> {
                        val body = if (request.body.isEmpty()) emptyMap<Any, Any>() else BinaryPlist.parse(request.body)
                        val screen = mapOf("streams" to listOf(mapOf("type" to 110L)))
                        requests +=
                            when (body) {
                                screen -> "screen"
                                emptyMap<Any, Any>() -> "session"
                                else -> "unexpected"
                            }
                        request.respond(200)
                    }
                    else -> {
                        request.respond(200)
                        if (blockEvent) {
                            eventPaused.countDown()
                            releaseEvent.await(12, TimeUnit.SECONDS)
                        }
                    }
                }
            }
            assertTrue(client.reconnect())
            control = channel("socket")
            if (gated && !providerCreated) {
                control = GatedSocket(control, ::afterControlClose)
                AirPlayClient::class.java
                    .getDeclaredField("socket")
                    .apply { isAccessible = true }
                    .set(client, control)
            }
            val setup = requireNotNull(client.runSetup())
            if (gateEvent) {
                val gatedChannel = FinalWriteSocket(setup.eventPort)
                AirPlayClient::class.java
                    .getDeclaredField("eventCommandSocket")
                    .apply { isAccessible = true }
                    .set(client, gatedChannel)
                val read =
                    AirPlayClient::class.java.declaredMethods.single {
                        it.name.startsWith("connectEventChannel\$lambda") && it.parameterTypes.firstOrNull() == Socket::class.java
                    }
                read.isAccessible = true
                reader =
                    workers.submit {
                        gatedChannel.reader = Thread.currentThread()
                        read.invoke(null, gatedChannel, client, null, { _: Map<*, *> -> null })
                    }
            } else {
                client.connectEventChannel(null, setup)
            }
            event = channel("eventCommandSocket")
            assertEquals(active, client.record())
            assertEquals(listOf("SETUP", "GET", "RECORD"), List(3) { peer.next()!!.method })
            logs.clear()
            registry.activate(scope)
            registry.bindClient(client, scope)
            SessionController.setCurrentClientForTest(client)
        }

        fun disconnect() = SessionController.disconnect(context, DiagnosticCode.USER_STOP)

        fun failMedia() {
            val failure =
                SessionController::class.java.declaredMethods.single {
                    it.name.endsWith("\$failMediaStartup") && Modifier.isPrivate(it.modifiers) && it.parameterCount == 8
                }
            failure.isAccessible = true
            failure.invoke(null, client, scope.id, null, scope, null, context, DiagnosticCode.SETUP_FAILED, "")
        }

        fun assertFinished() {
            val done = SessionController.awaitDisconnect(4_500)
            val state = "done=$done control=${control.isClosed} event=${event.isClosed} requests=$requests"
            assertTrue(state, done && control.isClosed && event.isClosed)
            assertNull(SessionController.currentClientForTest())
        }

        fun checkReplacement(
            afterRecord: (AirPlayClient) -> Unit = {},
            afterConnect: () -> Unit = {},
        ) {
            Peer().use { other ->
                val next = AirPlayClient(target.copy(airPlayPort = other.port), {})
                val replacement = RealAttemptScope("new", null)
                try {
                    registry.activate(replacement)
                    registry.bindClient(next, replacement)
                    SessionController.setCurrentClientForTest(next)
                    assertTrue(next.reconnect())
                    afterConnect()
                    failMedia()
                    assertSame(next, SessionController.currentClientForTest())
                    assertTrue(next.record())
                    assertEquals("RECORD", other.next()?.method)
                    afterRecord(next)
                } finally {
                    next.close()
                }
            }
        }

        override fun close() {
            resumeWrite.countDown()
            resumePhysicalClose.countDown()
            releaseFailure.countDown()
            releaseGraceful.countDown()
            releaseEvent.countDown()
            if (::control.isInitialized) control.close()
            if (::event.isInitialized) event.close()
            workers.shutdown()
            workers.awaitTermination(5, TimeUnit.SECONDS)
            SessionController.awaitDisconnect(5_000)
            registry.supersedeAll()
            scope.supersede()
            SessionController.setCurrentClientForTest(savedClient)
            SessionController.setConnectCancelledForTest(savedCancellation)
            client.close()
            peer.close()
        }
    }

    internal fun awaitCondition(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!predicate() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(predicate())
    }

    internal var commitWorks = true

    internal val context: Context =
        object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this

            override fun getFilesDir(): File = folder.root

            override fun stopService(service: Intent?): Boolean = true

            override fun getSystemService(name: String): Any? = null

            override fun getSharedPreferences(
                name: String?,
                mode: Int,
            ): SharedPreferences {
                val type = SharedPreferences::class.java
                val editor = SharedPreferences.Editor::class.java
                return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                    when (method.name) {
                        "edit" ->
                            Proxy.newProxyInstance(editor.classLoader, arrayOf(editor)) { proxy, operation, _ ->
                                when (operation.name) {
                                    "commit" -> commitWorks
                                    "apply" -> null
                                    else -> proxy
                                }
                            }
                        "contains" -> false
                        "getAll" -> emptyMap<String, Any>()
                        else -> args?.getOrNull(1)
                    }
                } as SharedPreferences
            }
        }
}
