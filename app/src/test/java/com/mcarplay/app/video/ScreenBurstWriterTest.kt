package com.mcarplay.app.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class ScreenBurstWriterTest {
    @Test
    fun writesExactFramesWithBoundedDelay() {
        for (size in listOf(0, 9876, 65535, 65536, 131590, 358729, 1024 * 1024)) {
            val frame = ByteArray(size) { (it * 11).toByte() }
            val output = ByteArrayOutputStream()
            var now = 0L
            ScreenBurstWriter.write(output, frame, clock = { now }, waitNanos = { now += it })
            assertArrayEquals(frame, output.toByteArray())
            if (size < 65536) assertEquals(0L, now) else assertTrue(now in 1L..32_000_000L)
        }
    }

    @Test
    fun slowOutputAlreadyPacesTheFrame() {
        val frame = ByteArray(358729)
        val output = ByteArrayOutputStream()
        var now = 0L
        ScreenBurstWriter.write(output, frame, clock = {
            now += 5_000_000L
            now
        }, waitNanos = { error("extra delay") })
        assertEquals(frame.size, output.size())
    }
}
