package com.mcarplay.app.airplay

import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    @Test
    fun eventChannelClosesAndUnregistersSocketWhenRtspFramingIsRejected() {
        val logs = CopyOnWriteArrayList<String>()
        val closedObserved = CountDownLatch(1)
        val firstCommandArrived = CountDownLatch(1)
        val bytesBeforeEof = AtomicInteger(0)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val endpoint =
                Iap2SenderSession.CarPlayEndpoint(
                    ssid = "test",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = server.localPort,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = null,
                    ipAddresses = listOf("127.0.0.1"),
                )
            val client = AirPlayClient(endpoint, log = { logs += it })
            val serverWorker =
                Thread {
                    server.accept().use { peerSocket ->
                        peerSocket.soTimeout = 3_000
                        val input = peerSocket.getInputStream()
                        val buf = ByteArray(4096)
                        val read = input.read(buf)
                        if (read > 0) {
                            bytesBeforeEof.set(read)
                            firstCommandArrived.countDown()
                        }
                        // Send malformed RTSP frame on event channel to trigger RtspFrameException
                        peerSocket.getOutputStream().apply {
                            write("POST /command RTSP/1.0\r\nContent-Length: invalid\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            flush()
                        }
                        // Wait until client closes the rejected socket (EOF)
                        while (input.read(buf) >= 0) {
                            // drain until EOF
                        }
                        closedObserved.countDown()
                    }
                }.apply { isDaemon = true }
            serverWorker.start()

            try {
                client.connectEventChannel(
                    sessionKey = null,
                    setup =
                        AirPlayClient.SetupInfo(
                            eventPort = server.localPort,
                            timingPort = 0,
                            keepAlivePort = null,
                            enabledFeatures = emptyList(),
                            displayWidth = 1280,
                            displayHeight = 720,
                            displayUuid = null,
                            maxFps = 30,
                            displayFromInfo = false,
                        ),
                )
                assertTrue(client.postEventCommand(mapOf("type" to "ping")))
                assertTrue(firstCommandArrived.await(3, TimeUnit.SECONDS))
                assertTrue(bytesBeforeEof.get() > 0)

                assertTrue(
                    "Client must close rejected event socket after RtspFrameException",
                    closedObserved.await(3, TimeUnit.SECONDS),
                )

                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (System.nanoTime() < deadline && client.postEventCommand(mapOf("type" to "afterRejection"))) {
                    Thread.sleep(10)
                }
                assertFalse(
                    "Event socket must be unregistered so subsequent postEventCommand returns false",
                    client.postEventCommand(mapOf("type" to "afterRejection")),
                )
                assertTrue(logs.any { it.contains("EVENT: 读取结束 -") })
            } finally {
                client.close()
                serverWorker.join(3_000)
            }
        }
    }
}
