package com.mcarplay.app.airplay

import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.compat.VehiclePresetRuntime
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AirPlayEventChannelReplyTest {
    private data class EventReply(
        val statusLine: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    @Test
    fun changeModesRepliesWithBinaryPlistModesStateAndRequestUiRepliesEmptyPlaintext() {
        runEventRoundTrip(sessionKey = null, expectChangeModesBody = true)
    }

    @Test
    fun changeModesRepliesWithBinaryPlistModesStateAndRequestUiRepliesEmptyEncrypted() {
        runEventRoundTrip(sessionKey = ByteArray(32) { (it + 3).toByte() }, expectChangeModesBody = true)
    }

    @Test
    fun changeModesRepliesWithEmptyBodyForNonOptInReceiver() {
        runEventRoundTrip(sessionKey = null, expectChangeModesBody = false)
    }

    private fun runEventRoundTrip(
        sessionKey: ByteArray?,
        expectChangeModesBody: Boolean,
    ) {
        val previousPreset = VehiclePresetRuntime.current
        VehiclePresetRuntime.current = if (expectChangeModesBody) VehiclePreset.MERCEDES_MB_E else VehiclePreset.AUTO
        val peerCipher =
            sessionKey?.let { secret ->
                val peerReadKey =
                    AirPlayCrypto.hkdfSha512(
                        secret,
                        "Events-Salt".toByteArray(),
                        "Events-Read-Encryption-Key".toByteArray(),
                    )
                val peerWriteKey =
                    AirPlayCrypto.hkdfSha512(
                        secret,
                        "Events-Salt".toByteArray(),
                        "Events-Write-Encryption-Key".toByteArray(),
                    )
                ControlCipher(peerReadKey, peerWriteKey)
            }
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 5_000
                val repliesFuture =
                    executor.submit(
                        Callable {
                            server.accept().use { peer ->
                                peer.soTimeout = 5_000
                                val input = peer.getInputStream()
                                val output = peer.getOutputStream()
                                val decryptRemainder = ByteArrayOutputStream()

                                fun sendCommand(
                                    cseq: Int,
                                    command: Map<String, Any?>,
                                ) {
                                    val body = BinaryPlist.encode(command)
                                    val head =
                                        "POST /command RTSP/1.0\r\n" +
                                            "Content-Type: application/x-apple-binary-plist\r\n" +
                                            "Content-Length: ${body.size}\r\n" +
                                            "CSeq: $cseq\r\n\r\n"
                                    val plaintext = head.toByteArray(Charsets.US_ASCII) + body
                                    output.write(peerCipher?.encrypt(plaintext) ?: plaintext)
                                    output.flush()
                                }

                                sendCommand(
                                    cseq = 7,
                                    command =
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
                                                                "takeConstraint" to 500L,
                                                                "borrowConstraint" to 500L,
                                                            ),
                                                        ),
                                                ),
                                        ),
                                )
                                val changeModesReply = readReply(input, peerCipher, decryptRemainder)

                                sendCommand(
                                    cseq = 8,
                                    command = mapOf("type" to "requestUI"),
                                )
                                val requestUiReply = readReply(input, peerCipher, decryptRemainder)

                                changeModesReply to requestUiReply
                            }
                        },
                    )

                val endpoint =
                    Iap2SenderSession.CarPlayEndpoint(
                        "test",
                        "",
                        0,
                        0,
                        0,
                        null,
                        null,
                        null,
                        listOf("127.0.0.1"),
                        receiverSignals =
                            if (expectChangeModesBody) {
                                ReceiverProfile.Signals(manufacturer = "Mercedes-Benz", model = "MB_E-P-4")
                            } else {
                                ReceiverProfile.Signals(manufacturer = "Example", model = "Unknown")
                            },
                    )
                val client = AirPlayClient(endpoint, log = {})
                val setup =
                    AirPlayClient.SetupInfo(
                        eventPort = server.localPort,
                        timingPort = 0,
                        keepAlivePort = null,
                        enabledFeatures = emptyList(),
                        displayWidth = 1920,
                        displayHeight = 1080,
                        displayUuid = "display-test",
                        maxFps = 60,
                    )
                try {
                    client.connectEventChannel(sessionKey, setup) { command ->
                        if (command["type"] == "changeModes") {
                            client.modes.onChangeModes(command["params"] as? Map<*, *>)
                        }
                        null
                    }
                    val (changeModesReply, requestUiReply) = repliesFuture.get(5, TimeUnit.SECONDS)

                    assertEquals("RTSP/1.0 200 OK", changeModesReply.statusLine)
                    assertEquals("7", changeModesReply.headers["cseq"])
                    if (expectChangeModesBody) {
                        assertEquals("application/x-apple-binary-plist", changeModesReply.headers["content-type"])
                        assertTrue(changeModesReply.body.isNotEmpty())
                        val plist = BinaryPlist.parse(changeModesReply.body) as Map<*, *>
                        assertEquals(0L, plist["status"])
                        val params = plist["params"] as Map<*, *>
                        val appStates = params["appStates"] as List<*>
                        assertEquals(3, appStates.size)
                        val resources = (params["resources"] as List<*>).filterIsInstance<Map<*, *>>()
                        val screen = resources.first { it["resourceID"] == ModeArbiter.SCREEN }
                        assertEquals(ModeArbiter.Entity.ACCESSORY.code, screen["entity"])
                        assertEquals(ModeArbiter.Entity.ACCESSORY.code, screen["permanentEntity"])
                    } else {
                        assertEquals("0", changeModesReply.headers["content-length"])
                        assertNull(changeModesReply.headers["content-type"])
                        assertEquals(0, changeModesReply.body.size)
                    }

                    assertEquals("RTSP/1.0 200 OK", requestUiReply.statusLine)
                    assertEquals("8", requestUiReply.headers["cseq"])
                    assertEquals("0", requestUiReply.headers["content-length"])
                    assertNull(requestUiReply.headers["content-type"])
                    assertFalse(client.modes.phoneOwnsScreen)
                    assertEquals(0, requestUiReply.body.size)
                } finally {
                    client.close()
                }
            }
        } finally {
            executor.shutdownNow()
            VehiclePresetRuntime.current = previousPreset
        }
    }

    private fun readReply(
        input: InputStream,
        cipher: ControlCipher?,
        buffer: ByteArrayOutputStream,
    ): EventReply {
        val plaintextAccumulator = ByteArrayOutputStream()
        var encryptedPending = buffer.toByteArray()
        buffer.reset()
        val chunk = ByteArray(4096)

        fun tryParse(): EventReply? {
            val bytes = plaintextAccumulator.toByteArray()
            val sep = findHeaderEnd(bytes)
            if (sep < 0) return null
            val headStr = String(bytes, 0, sep, Charsets.US_ASCII)
            val lines = headStr.split("\r\n")
            val headers =
                lines.drop(1).filter { ':' in it }.associate {
                    it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
                }
            val contentLength = headers["content-length"]?.toInt() ?: 0
            val totalLen = sep + 4 + contentLength
            if (bytes.size < totalLen) return null
            val body = bytes.copyOfRange(sep + 4, totalLen)
            if (bytes.size > totalLen) {
                // Keep any pipelined bytes unlikely in strict request/response tests
                val extra = bytes.copyOfRange(totalLen, bytes.size)
                plaintextAccumulator.reset()
                plaintextAccumulator.write(extra)
            }
            if (encryptedPending.isNotEmpty()) buffer.write(encryptedPending)
            return EventReply(lines.first(), headers, body)
        }

        while (true) {
            tryParse()?.let { return it }
            val n = input.read(chunk)
            check(n >= 0) { "EOF waiting for event channel RTSP reply" }
            if (cipher == null) {
                plaintextAccumulator.write(chunk, 0, n)
            } else {
                val combined = encryptedPending + chunk.copyOf(n)
                val decrypted = cipher.decrypt(combined)
                encryptedPending = decrypted.rest
                if (decrypted.data.isNotEmpty()) plaintextAccumulator.write(decrypted.data)
            }
        }
    }

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0..(bytes.size - 4)) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }
}
