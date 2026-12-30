package com.mcarplay.app

import com.mcarplay.app.ControllerTeardownOwnershipTest.Marker
import com.mcarplay.app.ControllerTeardownOwnershipTest.Session
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Peer
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Request
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.session.SharedPreferencesMarkerBacking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ControlSessionConfirmationTest {
    private val fixture = ControllerTeardownOwnershipTest()

    @get:Rule
    val folder = fixture.folder

    private fun runSession(
        register: Boolean = true,
        body: (Session, Marker) -> Unit,
    ) {
        fixture.Session(false).use { session ->
            fixture.Marker().use { marker ->
                session.start(active = true)
                marker.prepare()
                if (register) marker.mark(session.client)
                session.peer.reply = {}
                try {
                    body(session, marker)
                } finally {
                    marker.resumeWrite.countDown()
                    marker.resumeClear.countDown()
                    SessionController.awaitDisconnect(5_000)
                    session.assertSenderExited()
                }
            }
        }
    }

    private fun Session.sessionRequest(screenStatus: Int = 200): Request {
        val screen = requireNotNull(peer.next())
        assertEquals("TEARDOWN", screen.method)
        assertEquals(mapOf("streams" to listOf(mapOf("type" to 110L))), BinaryPlist.parse(screen.body))
        screen.respond(screenStatus)
        val session = requireNotNull(peer.next())
        assertEquals("TEARDOWN", session.method)
        assertTrue(session.body.isEmpty())
        assertTrue(screen.connection === session.connection && screen.cseq != session.cseq)
        return session
    }

    @Test
    fun registeringDuringStopRetainsFailedSession() = delayedRegistration(500)

    @Test
    fun registeringDuringStopRetainsUnansweredSession() = delayedRegistration(null)

    @Test
    fun registeringDuringStopWritesThenClearsOnConfirmation() = delayedRegistration(200)

    @Test
    fun registrationAfterConfirmationDoesNotRestoreTheMarker() = delayedRegistration(200, finishFirst = true)

    @Test
    fun registrationAfterFailedCloseUsesTheAcceptedRecord() = delayedRegistration(500, finishFirst = true)

    @Test
    fun confirmationDuringRegistrationClearsOnlyAfterTheWrite() {
        runSession(register = false) { session, marker ->
            marker.pauseRegistration = true
            val pending = session.workers.submit { marker.register(session.client) }
            assertTrue(marker.writing.await(2, TimeUnit.SECONDS))
            session.disconnect()
            session.sessionRequest().respond(200)
            fixture.awaitCondition { session.confirmed.count == 0L || confirmed(session.client) }
            assertTrue(marker.writes.isEmpty())
            marker.resumeWrite.countDown()
            pending.get(2, TimeUnit.SECONDS)
            session.assertFinished()
            assertEquals(listOf(true, false), marker.writes)
            assertNull(marker.store.consumeIfDirty())
        }
    }

    @Test
    fun failedRegistrationGetsOneRetry() = failedRegistration(1)

    @Test
    fun permanentRegistrationFailureIsReported() = failedRegistration(2)

    private fun failedRegistration(failures: Int) {
        runSession(register = false) { session, marker ->
            marker.failWrites = failures
            marker.register(session.client)
            assertEquals(0, marker.failWrites)
            assertEquals(if (failures == 1) listOf(true) else emptyList(), marker.writes)
            if (failures == 2) assertTrue("活跃会话标记写入失败" in SessionController.logText())
            session.disconnect()
            session.sessionRequest().respond(500)
            session.assertFinished()
            assertEquals(failures == 1, marker.store.consumeIfDirty() != null)
        }
    }

    @Test
    fun unsuccessfulSynchronousCommitSignalsFailure() {
        fixture.commitWorks = false
        val backing = SharedPreferencesMarkerBacking(fixture.context)
        assertTrue(runCatching { backing.writeSync(null) }.exceptionOrNull() is java.io.IOException)
    }

    private fun delayedRegistration(
        status: Int?,
        finishFirst: Boolean = false,
    ) {
        runSession(register = false) { session, marker ->
            val worker = AtomicReference<Thread>()
            val request: Request
            val registration =
                synchronized(marker.lock) {
                    val pending =
                        session.workers.submit {
                            worker.set(Thread.currentThread())
                            marker.register(session.client)
                        }
                    fixture.awaitCondition { worker.get()?.state == Thread.State.BLOCKED }
                    assertTrue(worker.get().stackTrace.any { it.methodName == "markActiveAirPlaySession" })
                    session.disconnect()
                    request = session.sessionRequest()
                    assertTrue(session.client.sessionActive && session.client.sessionStopping)
                    if (finishFirst) {
                        request.respond(requireNotNull(status))
                        if (status == 200) {
                            fixture.awaitCondition {
                                session.confirmed.count == 0L || confirmed(session.client)
                            }
                        } else {
                            session.assertFinished()
                        }
                    }
                    pending
                }
            registration.get(2, TimeUnit.SECONDS)
            val before = marker.writes.toList()
            if (!finishFirst && status != null) request.respond(status)
            session.assertFinished()
            val writes = marker.writes.toList()
            val dirty = marker.store.consumeIfDirty()
            val state = "response=$status first=$finishFirst before=$before writes=$writes dirty=${dirty != null}"
            println(state)
            val skip = finishFirst && status == 200
            assertEquals(state, if (skip) emptyList() else listOf(true), before)
            assertEquals(state, if (!finishFirst && status == 200) listOf(true, false) else before, writes)
            assertEquals(state, if (status == 200) null else session.peer.port, dirty?.receiverPort)
            assertNull(marker.store.consumeIfDirty())
            assertNull(session.peer.next(100))
        }
    }

    @Test
    fun delayedRegistrationCannotReplaceNewClient() = replacedRegistration(false)

    @Test
    fun delayedRegistrationCannotReplaceReconnectedClient() = replacedRegistration(true)

    private fun replacedRegistration(sameClient: Boolean) {
        runSession(register = false) { session, marker ->
            Peer().use { next ->
                val worker = AtomicReference<Thread>()
                val pending =
                    synchronized(marker.lock) {
                        val future =
                            session.workers.submit {
                                worker.set(Thread.currentThread())
                                marker.register(session.client)
                            }
                        fixture.awaitCondition { worker.get()?.state == Thread.State.BLOCKED }
                        if (sameClient) {
                            val stop = session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }
                            session.sessionRequest().respond(500)
                            assertFalse(stop.get(2, TimeUnit.SECONDS))
                            assertTrue(session.bothClosed())
                            session.reconnect(next)
                            marker.mark(session.client)
                        } else {
                            session.disconnect()
                            session.sessionRequest().respond(500)
                            session.assertFinished()
                            session.checkReplacement(afterRecord = { marker.mark(it) })
                        }
                        future
                    }
                val replacement = marker.store.peek()
                pending.get(2, TimeUnit.SECONDS)
                assertTrue(replacement?.active == true && replacement.receiverPort != session.peer.port)
                assertEquals(replacement, marker.store.consumeIfDirty())
                assertNull(marker.store.consumeIfDirty())
                assertEquals(listOf(true, false), marker.writes)
            }
        }
    }

    private fun Session.reconnect(next: Peer) {
        client.close()
        assertTrue(client.updateEndpoint(client.currentEndpoint.copy(airPlayPort = next.port), "next"))
        assertTrue(client.reconnect())
        assertTrue(client.record())
        assertEquals("RECORD", next.next()?.method)
    }

    @Test
    fun sameNumberCommandIsAcknowledgedSeparately() = exchange("POST /command RTSP/1.0", reply = "RTSP/1.0/#")

    @Test
    fun otherNumberCommandIsAcknowledgedSeparately() = exchange("POST /command RTSP/1.0", "CSeq: 95", reply = "RTSP/1.0/95")

    @Test
    fun commandWithoutSequenceGetsAnUnnumberedReply() = exchange("POST /command RTSP/1.0", "", reply = "RTSP/1.0/")

    @Test
    fun httpCommandUsesItsOwnProtocol() = exchange("POST /command HTTP/1.1", "CSeq: 95", reply = "HTTP/1.1/95")

    @Test
    fun interimResponseWaitsForSuccess() = exchange("RTSP/1.0 100 Continue")

    @Test
    fun interimResponseWaitsForFailure() = exchange("RTSP/1.0 100 Continue", finalStatus = 500)

    @Test
    fun malformedStatusDoesNotConfirm() = exchange("OK 200 OK", finalStatus = 500)

    @Test
    fun malformedProtocolDoesNotConfirm() = exchange("RTSP/x 200 OK", finalStatus = 500)

    @Test
    fun malformedStatusCodeDoesNotConsumeResponse() = exchange("RTSP/1.0 200x OK")

    @Test
    fun successThenFailureIsConfirmed() = exchange("RTSP/1.0 200 OK", finalStatus = 500, expected = 200)

    @Test
    fun failureThenSuccessIsRejected() = exchange("RTSP/1.0 500 Error", expected = 500)

    @Test
    fun httpControlResponseIsStillAccepted() = exchange("HTTP/1.1 200 OK", finalStatus = 500, expected = 200)

    @Test
    fun screenFailureDoesNotPreventSessionConfirmation() = exchange("RTSP/1.0 200", screen = 500, finalStatus = 500, expected = 200)

    @Test
    fun extensionBeforeAnotherSequenceCannotConfirm() = exchange("RTSP/1.0 200 OK", "X-CSeq: #\r\nCSeq: 95", 500)

    @Test
    fun extensionAfterAnotherSequenceCannotConfirm() = exchange("RTSP/1.0 200 OK", "CSeq: 95\r\nX-CSeq: #", 500)

    @Test
    fun extensionDoesNotHideRealSequence() = exchange("RTSP/1.0 200 OK", "X-CSeq: 95\r\nCSeq: #", 500, 200)

    @Test
    fun otherSequenceCannotConfirm() = exchange("RTSP/1.0 200 OK", "CSeq: 95", 500)

    @Test
    fun otherSequenceCannotReject() = exchange("RTSP/1.0 500 Error", "CSeq: 95")

    @Test
    fun firstLineCannotSupplySequence() = exchange("RTSP/1.0 200 CSeq: #", "CSeq: 95", 500)

    @Test
    fun conflictingSequenceIsAmbiguous() = exchange("RTSP/1.0 200 OK", "CSeq: #\r\ncseq: 95", 500)

    @Test
    fun duplicateSequenceIsAmbiguous() = exchange("RTSP/1.0 200 OK", "CSeq: #\r\nCSeq: #", 500)

    @Test
    fun numericPrefixCannotSupplySequence() = exchange("RTSP/1.0 200 OK", "CSeq: #x", 500)

    @Test
    fun missingSequenceDoesNotConsumeResponse() = exchange("RTSP/1.0 200 OK", "", 500)

    @Test
    fun signedSequenceDoesNotConsumeResponse() = exchange("RTSP/1.0 200 OK", "CSeq: +#", 500)

    @Test
    fun overflowingSequenceDoesNotConsumeResponse() = exchange("RTSP/1.0 200 OK", "CSeq: 9223372036854775808", 500)

    @Test
    fun mixedCaseSequenceWithWhitespaceIsAccepted() = exchange("RTSP/1.0 200 OK", "cSeQ:\t00# \t", 500, 200)

    @Test
    fun invalidFieldAlongsideValidSequenceIsAmbiguous() = exchange("RTSP/1.0 200 OK", "CSeq: #\r\nCSeq: nope", 500)

    @Test
    fun malformedLineBreakCannotTerminateStatus() = exchange("RTSP/1.0 200\ntrailing", finalStatus = 500)

    @Test
    fun invalidFieldContinuationCannotSupplySequence() = exchange("RTSP/1.0 200 OK", "CSeq: #\r\n 95", 500)

    @Test
    fun invalidFieldSeparatorCannotHideAnotherSequence() = exchange("RTSP/1.0 200 OK", "X-Test: ok\nCSeq: 95\r\nCSeq: #", 500)

    @Test
    fun extensionContinuationDoesNotChangeSequence() = exchange("RTSP/1.0 200 OK", "CSeq: #\r\nX-Test: ok\r\n more", 500, 200)

    private fun exchange(
        first: String,
        sequence: String = "CSeq: #",
        finalStatus: Int = 200,
        expected: Int = finalStatus,
        reply: String? = null,
        screen: Int = 200,
    ) {
        runSession { session, marker ->
            session.disconnect()
            val request = session.sessionRequest(screen)
            val headers = if (sequence.isEmpty()) "" else "$sequence\r\n"
            val frames =
                "$first\r\n${headers}Content-Length: 0\r\n\r\n" +
                    "RTSP/1.0 $finalStatus response\r\nCSeq: #\r\nContent-Length: 0\r\n\r\n"
            request.connection.socket
                .getOutputStream()
                .write(frames.replace("#", request.cseq).toByteArray())
            session.assertFinished()
            val ack = session.peer.next(150)
            val actual = ack?.let { "${it.method}/${it.cseq}" }
            val status =
                session.logs
                    .single { "TEARDOWN（会话）" in it }
                    .substringAfter('[')
                    .substringBefore(']')
            val state = "screen=$screen session=${request.cseq} status=$status ack=$actual writes=${marker.writes}"
            println(state)
            assertEquals(state, reply?.replace("#", request.cseq), actual)
            if (ack != null) {
                assertEquals("200", ack.path)
                assertEquals(0, ack.body.size)
                assertNull(session.peer.next(100))
            }
            assertTrue(state, status.startsWith("RTSP/") || status.startsWith("HTTP/"))
            assertEquals(state, expected.toString(), status.split(" ")[1])
            assertEquals(state, if (expected == 200) listOf(true, false) else listOf(true), marker.writes)
            assertEquals(state, expected != 200, marker.store.consumeIfDirty() != null)
            assertNull(marker.store.consumeIfDirty())
        }
    }

    @Test
    fun concurrentCallersEachHearOneConfirmation() {
        runSession { session, _ ->
            val notifications = AtomicInteger()
            val callback: () -> Unit = { notifications.incrementAndGet() }
            val owner = session.workers.submit<Boolean> { session.client.teardownSession(callback) }
            val request = requireNotNull(session.peer.next())
            assertEquals("TEARDOWN", request.method)
            val joining = AtomicReference<Thread>()
            val waiter =
                session.workers.submit<Boolean> {
                    joining.set(Thread.currentThread())
                    session.client.teardownSession(callback)
                }
            fixture.awaitCondition { joining.get()?.state == Thread.State.TIMED_WAITING }
            request.respond(200)
            assertTrue(owner.get(2, TimeUnit.SECONDS))
            assertTrue(waiter.get(2, TimeUnit.SECONDS))
            assertTrue(session.client.teardownSession(callback))
            assertEquals(2, notifications.get())
            assertNull(session.peer.next(100))
        }
    }

    @Test
    fun failedThenSuccessfulResponseDoesNotNotify() = notifyOnce(500, 200)

    @Test
    fun successfulThenFailedResponseNotifiesOnce() = notifyOnce(200, 500)

    private fun notifyOnce(
        first: Int,
        second: Int,
    ) {
        runSession { session, _ ->
            val notifications = AtomicInteger()
            val owner = session.workers.submit<Boolean> { session.client.teardownSession { notifications.incrementAndGet() } }
            val request = requireNotNull(session.peer.next())
            assertEquals("TEARDOWN", request.method)
            val wire =
                listOf(100, first, second).joinToString("") { status ->
                    "RTSP/1.0 $status OK\r\nCSeq: ${request.cseq}\r\nContent-Length: 0\r\n\r\n"
                }
            request.connection.socket
                .getOutputStream()
                .write(wire.toByteArray())
            assertEquals(first == 200, owner.get(2, TimeUnit.SECONDS))
            assertEquals(if (first == 200) 1 else 0, notifications.get())
            assertNull(session.peer.next(100))
        }
    }

    @Test
    fun interruptedOwnerCannotConsumeTheClear() = deadlineBeforeNotification()

    @Test
    fun interruptedOwnerDoesNotWriteEvenWhenStorageIsFast() = deadlineBeforeNotification(pause = false)

    @Test
    fun delayedSenderCannotClearReconnectedSession() = deadlineBeforeNotification(replace = true)

    private fun deadlineBeforeNotification(
        pause: Boolean = true,
        replace: Boolean = false,
    ) {
        runSession { session, marker ->
            marker.pauseClear = pause
            val start = System.nanoTime()
            val graceful = session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }
            val request = session.sessionRequest()
            val waiter = Thread.getAllStackTraces().keys.single { it.name == "graceful-teardown" }
            val sender = Thread.getAllStackTraces().keys.single { it.name == "airplay-teardown" }
            Peer().use { next ->
                val interrupted: Boolean
                val elapsed: Long
                synchronized(session.client) {
                    request.respond(200)
                    fixture.awaitCondition {
                        confirmed(session.client) &&
                            sender.state == Thread.State.BLOCKED &&
                            sender.stackTrace.any { it.methodName == "request" }
                    }
                    assertFalse(graceful.get(2, TimeUnit.SECONDS))
                    elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                    assertTrue(session.bothClosed())
                    fixture.awaitCondition { waiter.state == Thread.State.BLOCKED }
                    interrupted = waiter.isInterrupted
                    if (replace) {
                        session.reconnect(next)
                        marker.mark(session.client)
                    }
                }
                marker.resumeClear.countDown()
                waiter.join(2_000)
                sender.join(2_000)
                assertFalse(waiter.isAlive || sender.isAlive)
                if (replace) {
                    assertTrue(session.client.sessionActive)
                    assertEquals(next.port, marker.store.peek()?.receiverPort)
                    session.client.close()
                }
                session.disconnect()
                session.assertFinished()
                val state = "ms=$elapsed interrupted=$interrupted replace=$replace attempts=${marker.attempts} writes=${marker.writes}"
                println(state)
                assertTrue(state, interrupted && elapsed in 700..1_600)
                assertEquals(state, listOf(true, replace), marker.writes)
                assertEquals(state, if (replace) emptyList() else listOf("airplay-teardown/false"), marker.attempts)
                assertEquals(replace, marker.active())
                assertEquals(0L, session.confirmed.count)
                assertNull(session.peer.next(100))
                assertNull(next.next(100))
            }
        }
    }

    @Test
    fun joiningBeforeTimeoutDoesNotWaitForStorage() = slowClear(true)

    @Test
    fun joiningAfterTimeoutDoesNotWaitForStorage() = slowClear(false)

    private fun slowClear(early: Boolean) {
        runSession { session, marker ->
            marker.pauseClear = true
            val start = System.nanoTime()
            val graceful = session.workers.submit<Boolean> { SessionController.boundedGracefulTeardown(750) }
            session.sessionRequest().respond(200)
            assertTrue(marker.clearing.await(2, TimeUnit.SECONDS))
            if (early) session.disconnect()
            assertFalse(graceful.get(2, TimeUnit.SECONDS))
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            assertTrue(session.bothClosed())
            if (!early) session.disconnect()
            val done = SessionController.awaitDisconnect(1_200)
            assertEquals(listOf(true), marker.writes)
            marker.resumeClear.countDown()
            session.assertFinished()
            assertTrue(session.confirmed.await(2, TimeUnit.SECONDS))
            session.assertSenderExited()
            val state = "ms=$elapsed early=$early done=$done attempts=${marker.attempts} writes=${marker.writes}"
            println(state)
            assertTrue(state, done && elapsed in 700..1_600)
            assertEquals(listOf(true, false), marker.writes)
            assertEquals(listOf("airplay-teardown/false"), marker.attempts)
            assertNull(session.peer.next(100))
        }
    }

    @Test
    fun oneFailedClearIsCompensatedOnce() = failedClear(1)

    @Test
    fun repeatedStorageFailureDoesNotClaimSuccess() = failedClear(2)

    private fun failedClear(failures: Int) {
        runSession { session, marker ->
            marker.failClears = failures
            session.disconnect()
            session.sessionRequest().respond(200)
            session.assertFinished()
            session.assertSenderExited()
            val state = "failures=$failures attempts=${marker.attempts} writes=${marker.writes}"
            println(state)
            assertEquals(state, 0L, session.confirmed.count)
            assertEquals(state, 2, marker.attempts.size)
            assertEquals(state, if (failures == 1) listOf(true, false) else listOf(true), marker.writes)
            if (failures == 2) assertTrue("清除活跃会话标记失败" in SessionController.logText())
            assertEquals(failures == 2, marker.store.consumeIfDirty() != null)
            assertNull(session.peer.next(100))
        }
    }

    private fun confirmed(client: AirPlayClient): Boolean {
        val field = AirPlayClient::class.java.declaredFields.singleOrNull { it.name == "teardownAttempt" } ?: return false
        val attempt = field.apply { isAccessible = true }.get(client) ?: return false
        return attempt.javaClass
            .getDeclaredField("confirmed")
            .apply { isAccessible = true }
            .getBoolean(attempt)
    }
}
