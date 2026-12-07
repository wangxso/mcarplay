package com.mcarplay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class GracefulCrashHandlerTest {
    @Test
    fun runsDiagnosticsAndTeardownThenChainsToPreviousHandler() {
        val events = mutableListOf<String>()
        var chainedThread: Thread? = null
        var chainedError: Throwable? = null
        val previous =
            Thread.UncaughtExceptionHandler { thread, throwable ->
                events += "previous"
                chainedThread = thread
                chainedError = throwable
            }
        val handler =
            GracefulCrashHandler(
                previousHandler = previous,
                onUncaught = { _, _ -> events += "uncaught" },
                teardown = { events += "teardown" },
            )

        val boom = IllegalStateException("boom")
        handler.uncaughtException(Thread.currentThread(), boom)

        assertEquals(listOf("uncaught", "teardown", "previous"), events)
        assertSame(Thread.currentThread(), chainedThread)
        assertSame(boom, chainedError)
    }

    @Test
    fun stillChainsToPreviousHandlerInFinallyWhenTeardownOrLoggingThrows() {
        val previousCalled = AtomicBoolean(false)
        val teardownCalled = AtomicBoolean(false)
        val previous =
            Thread.UncaughtExceptionHandler { _, _ ->
                previousCalled.set(true)
            }
        val handler =
            GracefulCrashHandler(
                previousHandler = previous,
                onUncaught = { _, _ -> throw RuntimeException("diag failed") },
                teardown = {
                    teardownCalled.set(true)
                    throw OutOfMemoryError("teardown oom")
                },
            )

        handler.uncaughtException(Thread.currentThread(), IllegalArgumentException("original"))

        assertEquals(true, teardownCalled.get())
        assertEquals(true, previousCalled.get())
    }
}
