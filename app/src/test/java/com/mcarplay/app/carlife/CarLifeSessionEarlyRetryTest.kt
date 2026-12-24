package com.mcarplay.app.carlife

import android.app.Application
import com.mcarplay.app.diagnostics.DiagnosticCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CarLifeSessionEarlyRetryTest {
    @Test
    fun earlyVideoDisconnectRetriesSevenChannelsAndRedoesVersionProbe() {
        val attempts = AtomicInteger()
        val logs = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<String>()
        val outputs = ConcurrentHashMap<Int, ByteArrayOutputStream>()
        val session =
            newSession(attempts, logs, ended) { attempt, port ->
                val input =
                    if (attempt == 1 && port == CarLifeChannel.VIDEO.port) {
                        FailingInputStream("Connection reset")
                    } else {
                        BlockingInputStream()
                    }
                TestSocket(input, outputFor(outputs, attempt))
            }

        val source = launch(session)
        try {
            waitUntil("second attempt did not start") {
                logs.any { it.contains("重试七路连接") } &&
                    logs.count { it.contains("七路连接完成，开始协议握手") } >= 2
            }
            waitUntil("second handshake did not advance") {
                stateOf(session) == CarLifeStateMachine.State.VERSION_SENT &&
                    (outputs[2]?.size() ?: 0) > 0
            }

            assertEquals(2, attempts.get())
            assertTrue("early retry must not end the session: $ended", ended.isEmpty())
            assertEquals(CarLifeProtocol.HU_PROTOCOL_VERSION, firstCommandKind(outputs.getValue(1).toByteArray()))
            assertEquals(CarLifeProtocol.HU_PROTOCOL_VERSION, firstCommandKind(outputs.getValue(2).toByteArray()))
            assertEquals(1, logs.count { it.contains("重试七路连接") })
        } finally {
            session.stop()
            source.join(2_000)
        }
        assertFalse(source.isAlive)
        assertTrue(ended.isEmpty())
    }

    @Test
    fun exhaustedEarlyRetryReportsProtocolSilent() {
        val attempts = AtomicInteger()
        val logs = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<String>()
        val session =
            newSession(attempts, logs, ended, maxAttempts = 1) { _, port ->
                val input =
                    if (port == CarLifeChannel.VIDEO.port) {
                        FailingInputStream("Connection reset")
                    } else {
                        BlockingInputStream()
                    }
                TestSocket(input)
            }

        val source = launch(session)
        waitUntil("exhausted retry did not report failure") { ended.isNotEmpty() }
        source.join(2_000)

        assertFalse(source.isAlive)
        assertEquals(2, attempts.get())
        assertEquals(1, logs.count { it.contains("重试七路连接") })
        assertEquals(1, ended.size)
        assertEquals(DiagnosticCode.CARWITH_PROTOCOL_SILENT, session.endDiagnosticCode)
    }

    @Test
    fun receivedCommandWithoutStateAdvanceDoesNotTriggerEarlyRetry() {
        val attempts = AtomicInteger()
        val logs = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<String>()
        val releaseVideoFailure = CountDownLatch(1)
        val session =
            newSession(attempts, logs, ended) { _, port ->
                val input =
                    when (port) {
                        CarLifeChannel.VIDEO.port -> FailingInputStream("Connection reset", releaseVideoFailure)
                        CarLifeChannel.COMMAND.port ->
                            BlockingInputStream(CarLifeProtocol.encodeCommand(0x1FFFF))
                        else -> BlockingInputStream()
                    }
                TestSocket(input)
            }

        val source = launch(session)
        try {
            waitUntil("command frame was not consumed") { commandFrames(session) > 0L }
            assertEquals(CarLifeStateMachine.State.VERSION_SENT, stateOf(session))
            releaseVideoFailure.countDown()
            waitUntil("video failure did not terminate session") { ended.isNotEmpty() }
            source.join(2_000)

            assertFalse(source.isAlive)
            assertEquals(1, attempts.get())
            assertEquals(1, ended.size)
            assertEquals(DiagnosticCode.CARWITH_FAILED, session.endDiagnosticCode)
            assertTrue(ended.single().contains("关键通道 VIDEO 已断开"))
        } finally {
            releaseVideoFailure.countDown()
            session.stop()
            source.join(2_000)
        }
    }

    @Test
    fun bufferedCommandAfterEarlyRetryRequestDoesNotAdvanceOldAttempt() {
        val attempts = AtomicInteger()
        val logs = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<String>()
        val outputs = ConcurrentHashMap<Int, ByteArrayOutputStream>()
        val releaseVideoFailure = CountDownLatch(1)
        val heldCommand = HeldFrameInputStream(CarLifeProtocol.encodeCommand(CarLifeProtocol.MD_PROTOCOL_MATCH))
        val session =
            newSession(attempts, logs, ended) { attempt, port ->
                val input =
                    when {
                        attempt == 1 && port == CarLifeChannel.VIDEO.port ->
                            FailingInputStream("Connection reset", releaseVideoFailure)
                        attempt == 1 && port == CarLifeChannel.COMMAND.port -> heldCommand
                        else -> BlockingInputStream()
                    }
                TestSocket(input, outputFor(outputs, attempt))
            }

        val source = launch(session)
        try {
            waitUntil("first attempt did not start handshake") {
                logs.count { it.contains("七路连接完成，开始协议握手") } >= 1
            }
            releaseVideoFailure.countDown()
            waitUntil("early retry was not requested") { logs.any { it.contains("重试七路连接") } }
            heldCommand.release()
            waitUntil("second attempt did not advance") {
                attempts.get() == 2 &&
                    stateOf(session) == CarLifeStateMachine.State.VERSION_SENT &&
                    (outputs[2]?.size() ?: 0) > 0
            }

            assertTrue("buffered command must not end the session: $ended", ended.isEmpty())
            assertEquals(2, attempts.get())
            assertEquals(0L, commandFrames(session))
            assertEquals(CarLifeProtocol.HU_PROTOCOL_VERSION, firstCommandKind(outputs.getValue(1).toByteArray()))
            assertEquals(CarLifeProtocol.HU_PROTOCOL_VERSION, firstCommandKind(outputs.getValue(2).toByteArray()))
        } finally {
            releaseVideoFailure.countDown()
            heldCommand.release()
            session.stop()
            source.join(2_000)
        }
        assertFalse(source.isAlive)
        assertTrue(ended.isEmpty())
    }

    @Test
    fun manualUserStopDisablesEarlyRetry() {
        val attempts = AtomicInteger()
        val logs = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<String>()
        val releaseVideoFailure = CountDownLatch(1)
        val session =
            newSession(attempts, logs, ended) { _, port ->
                val input =
                    if (port == CarLifeChannel.VIDEO.port) {
                        FailingInputStream("Connection reset", releaseVideoFailure)
                    } else {
                        BlockingInputStream()
                    }
                TestSocket(input)
            }

        val source = launch(session)
        try {
            waitUntil("initial handshake did not start") { stateOf(session) == CarLifeStateMachine.State.VERSION_SENT }
            session.markManualUserStop()
            releaseVideoFailure.countDown()
            waitUntil("manual stop did not terminate session") { ended.isNotEmpty() }
            source.join(2_000)

            assertFalse(source.isAlive)
            assertEquals(1, attempts.get())
            assertEquals(1, ended.size)
            assertTrue(logs.none { it.contains("重试七路连接") })
        } finally {
            releaseVideoFailure.countDown()
            session.stop()
            source.join(2_000)
        }
    }

    @Test
    fun leavingForegroundDisablesEarlyRetry() {
        val attempts = AtomicInteger()
        val logs = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<String>()
        val foreground = AtomicBoolean(true)
        val releaseVideoFailure = CountDownLatch(1)
        val session =
            newSession(attempts, logs, ended, isAppInForeground = { foreground.get() }) { _, port ->
                val input =
                    if (port == CarLifeChannel.VIDEO.port) {
                        FailingInputStream("Connection reset", releaseVideoFailure)
                    } else {
                        BlockingInputStream()
                    }
                TestSocket(input)
            }

        val source = launch(session)
        try {
            waitUntil("initial handshake did not start") { stateOf(session) == CarLifeStateMachine.State.VERSION_SENT }
            foreground.set(false)
            releaseVideoFailure.countDown()
            waitUntil("background failure did not terminate session") { ended.isNotEmpty() }
            source.join(2_000)

            assertFalse(source.isAlive)
            assertEquals(1, attempts.get())
            assertEquals(1, ended.size)
            assertTrue(logs.none { it.contains("重试七路连接") })
        } finally {
            releaseVideoFailure.countDown()
            session.stop()
            source.join(2_000)
        }
    }

    @Test
    fun stopDuringRetryDelayCancelsWithoutFailureOrNewAttempt() {
        val attempts = AtomicInteger()
        val logs = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<String>()
        val session =
            newSession(attempts, logs, ended, retryDelayMs = 5_000L) { _, port ->
                val input =
                    if (port == CarLifeChannel.VIDEO.port) {
                        FailingInputStream("Connection reset")
                    } else {
                        BlockingInputStream()
                    }
                TestSocket(input)
            }

        val source = launch(session)
        waitUntil("early retry was not requested") { logs.any { it.contains("重试七路连接") } }
        session.stop()
        source.join(2_000)

        assertFalse(source.isAlive)
        assertEquals(1, attempts.get())
        assertTrue("stopping during retry delay must not report failure: $ended", ended.isEmpty())
    }

    private fun newSession(
        attempts: AtomicInteger,
        logs: MutableList<String>,
        ended: MutableList<String>,
        maxAttempts: Int = CarLifeSession.EARLY_HANDSHAKE_RETRY_MAX_ATTEMPTS,
        retryDelayMs: Long = 1L,
        isAppInForeground: () -> Boolean = { true },
        socketFactory: (Int, Int) -> Socket,
    ): CarLifeSession =
        CarLifeSession(
            application = Application(),
            onAccessUnit = {},
            onEnded = ended::add,
            log = logs::add,
            entryRetryExperiment = false,
            isAppInForeground = isAppInForeground,
            connectorFactory = { _, _ ->
                val attempt = attempts.incrementAndGet()
                CarLifeChannelConnector(
                    connect = { port -> socketFactory(attempt, port) },
                    sleep = {},
                    log = logs::add,
                )
            },
            notificationSnapshot = { CarWithNotificationSnapshot() },
            attachedFirstFrameWaitMs = 60_000L,
            earlyHandshakeRetryDelayMs = retryDelayMs,
            earlyHandshakeRetryMaxAttempts = maxAttempts,
        )

    private fun launch(session: CarLifeSession): Thread {
        val running = field("running").get(session) as AtomicBoolean
        running.set(true)
        val connectAndRead =
            CarLifeSession::class.java.getDeclaredMethod("connectAndRead").apply { isAccessible = true }
        val thread =
            Thread({ connectAndRead.invoke(session) }, "test-carlife-session").apply {
                isDaemon = true
            }
        field("sourceThread").set(session, thread)
        thread.start()
        return thread
    }

    private fun outputFor(
        outputs: ConcurrentHashMap<Int, ByteArrayOutputStream>,
        attempt: Int,
    ): ByteArrayOutputStream = outputs.computeIfAbsent(attempt) { ByteArrayOutputStream() }

    private fun firstCommandKind(bytes: ByteArray): Int {
        assertTrue("expected a command frame, got ${bytes.size} bytes", bytes.size >= 8)
        return CarLifeProtocol.decodeCommandHeader(bytes.copyOfRange(0, 8)).second
    }

    private fun stateOf(session: CarLifeSession): CarLifeStateMachine.State =
        (field("stateMachine").get(session) as CarLifeStateMachine).state

    private fun commandFrames(session: CarLifeSession): Long = field("commandFramesReceived").get(session) as Long

    private fun waitUntil(
        message: String,
        timeoutMs: Long = 3_000L,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue(message, condition())
    }

    private fun field(name: String) = CarLifeSession::class.java.getDeclaredField(name).apply { isAccessible = true }

    private open class BlockingInputStream(
        initial: ByteArray = ByteArray(0),
    ) : InputStream() {
        private val lock = Object()
        private val queue = java.util.ArrayDeque<Byte>()
        private var closed = false

        init {
            initial.forEach { queue.addLast(it) }
        }

        fun closeFromPeer() {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
        }

        override fun read(): Int {
            val single = ByteArray(1)
            val read = read(single, 0, 1)
            return if (read < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (len == 0) return 0
            synchronized(lock) {
                while (queue.isEmpty() && !closed) {
                    try {
                        lock.wait()
                    } catch (error: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("interrupted", error)
                    }
                }
                if (queue.isEmpty()) return -1
                var count = 0
                while (count < len && queue.isNotEmpty()) {
                    b[off + count] = queue.removeFirst()
                    count++
                }
                return count
            }
        }
    }

    private class HeldFrameInputStream(
        frame: ByteArray,
    ) : BlockingInputStream() {
        private val release = CountDownLatch(1)
        private val frame = frame.copyOf()
        private var offset = 0

        fun release() {
            release.countDown()
        }

        override fun read(): Int {
            val single = ByteArray(1)
            val read = read(single, 0, 1)
            return if (read < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (len == 0) return 0
            try {
                release.await()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("interrupted", error)
            }
            if (offset >= frame.size) return -1
            val count = minOf(len, frame.size - offset)
            frame.copyInto(b, off, offset, offset + count)
            offset += count
            return count
        }
    }

    private class FailingInputStream(
        private val failure: String,
        private val gate: CountDownLatch? = null,
    ) : BlockingInputStream() {
        private fun fail(): Nothing {
            if (gate != null) {
                try {
                    gate.await()
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("interrupted", error)
                }
            }
            throw IOException(failure)
        }

        override fun read(): Int = fail()

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int = fail()
    }

    private class TestSocket(
        private val input: BlockingInputStream,
        private val output: OutputStream = ByteArrayOutputStream(),
    ) : Socket() {
        private val closed = AtomicBoolean(false)

        override fun getInputStream(): InputStream = input

        override fun getOutputStream(): OutputStream = output

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                input.closeFromPeer()
                runCatching { super.close() }
            }
        }

        override fun isClosed(): Boolean = closed.get()
    }
}
