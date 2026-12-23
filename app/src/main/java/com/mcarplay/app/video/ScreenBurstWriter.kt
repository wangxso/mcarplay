package com.mcarplay.app.video

import java.io.OutputStream
import java.util.concurrent.locks.LockSupport

/** Pace large passthrough frames inside the existing frame write lock. */
internal object ScreenBurstWriter {
    private const val CHUNK = 16 * 1024
    private const val START_AT = 64 * 1024
    private const val INTERVAL_NS = 3_000_000L
    private const val MAX_DELAY_NS = 32_000_000L

    fun write(
        output: OutputStream,
        bytes: ByteArray,
        clock: () -> Long = System::nanoTime,
        waitNanos: (Long) -> Unit = LockSupport::parkNanos,
    ) {
        if (bytes.size < START_AT) {
            output.write(bytes)
            return
        }
        val start = clock()
        val chunks = (bytes.size - 1) / CHUNK + 1
        val interval = minOf(INTERVAL_NS, MAX_DELAY_NS / (chunks - 1))
        var offset = 0
        while (offset < bytes.size) {
            val size = minOf(CHUNK, bytes.size - offset)
            output.write(bytes, offset, size)
            offset += size
            if (offset < bytes.size) {
                val remaining = (offset / CHUNK) * interval - (clock() - start)
                if (remaining > 0L) waitNanos(remaining)
            }
        }
    }
}
