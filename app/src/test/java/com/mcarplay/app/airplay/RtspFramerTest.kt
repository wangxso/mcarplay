package com.mcarplay.app.airplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspFramerTest {
    private val separator = "\r\n\r\n".toByteArray(Charsets.US_ASCII)

    @Test
    fun acceptsHeaderExactlyAtLimit() {
        val head = paddedHeader(RtspFramer.MAX_HEADER_BYTES)
        val messages = RtspFramer().offer(message(head))

        assertEquals(1, messages.size)
        assertEquals("RTSP/1.0 200 OK", messages.single().firstLine)
        assertEquals(head, messages.single().head)
    }

    @Test
    fun rejectsHeaderOneByteOverLimit() {
        val head = paddedHeader(RtspFramer.MAX_HEADER_BYTES + 1)

        val error = assertThrows(RtspFrameException::class.java) { RtspFramer().offer(message(head)) }

        assertTrue(error.message.orEmpty().contains(RtspFramer.MAX_HEADER_BYTES.toString()))
    }

    @Test
    fun rejectsIncompleteHeaderAsSoonAsItCannotFit() {
        val framer = RtspFramer()

        assertThrows(RtspFrameException::class.java) {
            framer.offer(ByteArray(RtspFramer.MAX_HEADER_BYTES + separator.size))
        }
        assertThrows("分帧器失败后必须保持关闭", RtspFrameException::class.java) {
            framer.offer(ByteArray(0))
        }
    }

    @Test
    fun acceptsBodyExactlyAtLimit() {
        val body = ByteArray(RtspFramer.MAX_BODY_BYTES) { (it and 0xFF).toByte() }
        val messages = RtspFramer().offer(message(bodyHeader(RtspFramer.MAX_BODY_BYTES), body))

        assertEquals(1, messages.size)
        assertArrayEquals(body, messages.single().body)
    }

    @Test
    fun rejectsOversizeBodyFromHeaderWithoutBufferingIt() {
        val error =
            assertThrows(RtspFrameException::class.java) {
                RtspFramer().offer(message(bodyHeader(RtspFramer.MAX_BODY_BYTES + 1)))
            }

        assertTrue(error.message.orEmpty().contains(RtspFramer.MAX_BODY_BYTES.toString()))
    }

    @Test
    fun waitsForFragmentedHeaderAndBody() {
        val framer = RtspFramer()
        val body = "hello".toByteArray()
        val bytes = message(bodyHeader(body.size), body)

        assertTrue(framer.offer(bytes.copyOfRange(0, 12)).isEmpty())
        assertTrue(framer.offer(bytes.copyOfRange(12, bytes.size - 2)).isEmpty())
        val messages = framer.offer(bytes.copyOfRange(bytes.size - 2, bytes.size))

        assertEquals(1, messages.size)
        assertArrayEquals(body, messages.single().body)
    }

    @Test
    fun emitsMultipleMessagesAndKeepsPartialTail() {
        val first = message(bodyHeader(3), "one".toByteArray())
        val second = message(bodyHeader(3), "two".toByteArray())
        val third = message(bodyHeader(3), "tri".toByteArray())
        val split = first.size + second.size + third.size / 2
        val framer = RtspFramer()

        val complete = framer.offer((first + second + third).copyOfRange(0, split))
        assertEquals(2, complete.size)
        assertArrayEquals("one".toByteArray(), complete[0].body)
        assertArrayEquals("two".toByteArray(), complete[1].body)

        val tail = framer.offer((first + second + third).copyOfRange(split, first.size + second.size + third.size))
        assertEquals(1, tail.size)
        assertArrayEquals("tri".toByteArray(), tail.single().body)
    }

    @Test
    fun rejectsMalformedOrConflictingContentLength() {
        val invalidHeaders =
            listOf(
                "RTSP/1.0 200 OK\r\nContent-Length: -1",
                "RTSP/1.0 200 OK\r\nContent-Length: 1x",
                "RTSP/1.0 200 OK\r\nContent-Length: 2147483648",
                "RTSP/1.0 200 OK\r\nContent-Length: 1\r\nContent-Length: 2",
            )

        for (head in invalidHeaders) {
            assertThrows(head, RtspFrameException::class.java) {
                RtspFramer().offer(message(head))
            }
        }
    }

    private fun message(
        head: String,
        body: ByteArray = ByteArray(0),
    ): ByteArray = head.toByteArray(Charsets.ISO_8859_1) + separator + body

    private fun paddedHeader(bytes: Int): String {
        val prefix = "RTSP/1.0 200 OK\r\nX-Pad: "
        require(bytes >= prefix.length)
        return prefix + "a".repeat(bytes - prefix.length)
    }

    private fun bodyHeader(bytes: Int): String = "RTSP/1.0 200 OK\r\nContent-Length: $bytes"
}
