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

    @Test
    fun encryptedEventChangeModesReturnsStateOnTheOriginalCseq() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val client =
                AirPlayClient(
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
                    ),
                    log = {},
                )
            val sessionKey = ByteArray(32) { it.toByte() }
            val salt = "Events-Salt".toByteArray()
            val cipher =
                ControlCipher(
                    readKey = AirPlayCrypto.hkdfSha512(sessionKey, salt, "Events-Read-Encryption-Key".toByteArray()),
                    writeKey = AirPlayCrypto.hkdfSha512(sessionKey, salt, "Events-Write-Encryption-Key".toByteArray()),
                )
            try {
                client.connectEventChannel(
                    sessionKey = sessionKey,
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
                ) { command ->
                    if (command["type"] == "changeModes") {
                        val state = client.modes.applyChangeAndSnapshot(command["params"] as Map<*, *>)
                        AirPlayClient.EventReply(mapOf("status" to 0L, "params" to state))
                    } else {
                        null
                    }
                }

                server.soTimeout = 3_000
                server.accept().use { peer ->
                    peer.soTimeout = 3_000
                    val requests =
                        listOf(
                            42 to
                                mapOf(
                                    "type" to "changeModes",
                                    "params" to
                                        mapOf(
                                            "resources" to
                                                listOf(
                                                    mapOf(
                                                        "resourceID" to 1L,
                                                        "transferType" to 1L,
                                                        "transferPriority" to 500L,
                                                    ),
                                                ),
                                        ),
                                ),
                            43 to mapOf("type" to "ping"),
                        )
                    val output = peer.getOutputStream()
                    requests.forEach { (cseq, request) ->
                        val body = BinaryPlist.encode(request)
                        val head = "POST /command RTSP/1.0\r\nCSeq: $cseq\r\nContent-Length: ${body.size}\r\n\r\n"
                        output.write(cipher.encrypt(head.toByteArray(Charsets.US_ASCII) + body))
                    }
                    output.flush()

                    val replies = mutableListOf<RtspFramer.Message>()
                    val framer = RtspFramer()
                    val input = peer.getInputStream()
                    val buffer = ByteArray(4096)
                    var pending = ByteArray(0)
                    while (replies.size < requests.size) {
                        val size = input.read(buffer)
                        assertTrue(size > 0)
                        val decrypted = cipher.decrypt(pending + buffer.copyOf(size))
                        pending = decrypted.rest
                        replies += framer.offer(decrypted.data)
                    }

                    val (changed, ping) = replies
                    assertEquals(2, replies.size)
                    assertEquals("RTSP/1.0 200 OK", changed.firstLine)
                    assertTrue(changed.head.lineSequence().any { it == "CSeq: 42" })
                    assertTrue(changed.head.lineSequence().any { it == "Content-Type: application/x-apple-binary-plist" })
                    val reply = BinaryPlist.parse(changed.body) as Map<*, *>
                    assertEquals(0L, reply["status"])
                    assertEquals(client.modes.statePayload(), reply["params"])
                    assertFalse(client.modes.phoneOwnsScreen)
                    assertEquals("RTSP/1.0 200 OK", ping.firstLine)
                    assertTrue(ping.head.lineSequence().any { it == "CSeq: 43" })
                    assertTrue(ping.body.isEmpty())
                }
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun encryptedEventChannelEchoesHttpProtocolWithoutCseqAndLogsHeaderNames() {
        val secret = ByteArray(32) { (it + 7).toByte() }
        val salt = "Events-Salt".toByteArray()
        val peerCipher =
            ControlCipher(
                readKey = AirPlayCrypto.hkdfSha512(secret, salt, "Events-Read-Encryption-Key".toByteArray()),
                writeKey = AirPlayCrypto.hkdfSha512(secret, salt, "Events-Write-Encryption-Key".toByteArray()),
            )

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val logs = mutableListOf<String>()
            val client =
                AirPlayClient(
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
                    ),
                    log = { logs += it },
                )
            try {
                client.connectEventChannel(
                    sessionKey = secret,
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
                ) { command ->
                    if (command["type"] == "changeModes") {
                        val state = client.modes.applyChangeAndSnapshot(command["params"] as Map<*, *>)
                        AirPlayClient.EventReply(mapOf("status" to 0L, "params" to state))
                    } else {
                        null
                    }
                }

                server.soTimeout = 3_000
                server.accept().use { peer ->
                    peer.soTimeout = 3_000
                    val changeBody =
                        BinaryPlist.encode(
                            mapOf(
                                "type" to "changeModes",
                                "params" to
                                    mapOf(
                                        "resources" to
                                            listOf(
                                                mapOf(
                                                    "resourceID" to 1L,
                                                    "transferType" to 1L,
                                                    "transferPriority" to 500L,
                                                ),
                                            ),
                                    ),
                            ),
                        )
                    val changeHead =
                        "POST /command HTTP/1.1\r\n" +
                            "Content-Type: application/x-apple-binary-plist\r\n" +
                            "Content-Length: ${changeBody.size}\r\n\r\n"
                    val iapBody = BinaryPlist.encode(mapOf("type" to "iAPSendMessage", "params" to mapOf("data" to byteArrayOf(1, 2))))
                    val iapHead =
                        "POST /command HTTP/1.1\r\n" +
                            "Content-Type: application/x-apple-binary-plist\r\n" +
                            "Content-Length: ${iapBody.size}\r\n\r\n"
                    val output = peer.getOutputStream()
                    output.write(peerCipher.encrypt(changeHead.toByteArray(Charsets.US_ASCII) + changeBody))
                    output.write(peerCipher.encrypt(iapHead.toByteArray(Charsets.US_ASCII) + iapBody))
                    output.flush()

                    val replies = mutableListOf<RtspFramer.Message>()
                    val framer = RtspFramer()
                    val input = peer.getInputStream()
                    val buffer = ByteArray(4096)
                    var pending = ByteArray(0)
                    while (replies.size < 2) {
                        val size = input.read(buffer)
                        assertTrue(size > 0)
                        val decrypted = peerCipher.decrypt(pending + buffer.copyOf(size))
                        pending = decrypted.rest
                        replies += framer.offer(decrypted.data)
                    }

                    val (changed, iap) = replies
                    assertEquals("HTTP/1.1 200 OK", changed.firstLine)
                    assertFalse(changed.head.contains("CSeq", ignoreCase = true))
                    val reply = BinaryPlist.parse(changed.body) as Map<*, *>
                    assertEquals(0L, reply["status"])
                    assertEquals("HTTP/1.1 200 OK", iap.firstLine)
                    assertTrue(iap.body.isEmpty())
                    assertTrue(
                        logs.any {
                            it.contains("EVENT: changeModes 原请求回复 proto=HTTP/1.1 CSeq=none") &&
                                it.contains("headers=[Content-Type, Content-Length]") &&
                                it.contains("status=0 sent=true")
                        },
                    )
                }
            } finally {
                client.close()
            }
        }
    }
}
