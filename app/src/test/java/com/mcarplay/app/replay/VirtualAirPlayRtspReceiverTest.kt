package com.mcarplay.app.replay

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VirtualAirPlayRtspReceiverTest {
    private fun clientFor(
        port: Int,
        logs: MutableList<String> = CopyOnWriteArrayList(),
    ): AirPlayClient {
        val endpoint =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "VirtualCar-5G",
                passphrase = "",
                channel = 0,
                securityType = 0,
                airPlayPort = port,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = "320.17.7",
                ipAddresses = listOf("127.0.0.1"),
                receiverSignals = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"),
            )
        return AirPlayClient(endpoint, log = { logs += it })
    }

    @Test
    fun fullRtspLifecycleInfoSetupRecordScreenFeedbackAndOrderlyTeardown() {
        VirtualAirPlayRtspReceiver().use { receiver ->
            val client = clientFor(receiver.port)
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()
                assertNotNull(setup)
                assertEquals(1280, setup!!.displayWidth)
                assertEquals(720, setup.displayHeight)
                assertEquals("main-display-uuid", setup.displayUuid)

                assertTrue(client.record())
                val screen = client.runScreenStream(null, setup.displayUuid)
                assertNotNull(screen)
                assertEquals(receiver.screenDataPort, screen!!.dataPort)

                client.startFeedbackLoop()
                assertNotNull(
                    receiver.awaitRequest(3_000L) { it.method == "POST" && it.path.endsWith("/feedback") },
                )

                client.beginOrderlyStop()
                assertTrue(client.stopLikeIphone())

                val methods = receiver.receivedRequests.map { "${it.method} ${it.path}" }
                assertTrue(methods.any { it == "SETUP /setup" })
                assertTrue(methods.any { it == "GET /info" })
                assertTrue(methods.any { it == "RECORD *" || it.startsWith("RECORD ") })
                assertTrue(methods.any { it == "SETUP /" })
                assertTrue(methods.any { it == "POST /feedback" })
                assertTrue(methods.count { it.startsWith("TEARDOWN") } >= 2)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun mercedesDisplaysVsDisplayPanelsMismatchScenario() {
        val mbDisplayUuid = "mb-disp-0"
        val receiver =
            VirtualAirPlayRtspReceiver(
                VirtualAirPlayRtspReceiver.Config(
                    model = "MB_E-P-4",
                    manufacturer = "Mercedes-Benz",
                    sourceVersion = "480.7.4",
                    displays =
                        listOf(
                            linkedMapOf(
                                "uuid" to mbDisplayUuid,
                                "widthPixels" to 1920L,
                                "heightPixels" to 1278L,
                                "maxFPS" to 30L,
                            ),
                        ),
                    displayPanels =
                        listOf(
                            linkedMapOf(
                                "widthPixels" to 1920L,
                                "heightPixels" to 1728L,
                                "initialVideoStreams" to listOf(mapOf("uuid" to mbDisplayUuid)),
                            ),
                        ),
                ),
            )
        val logs = CopyOnWriteArrayList<String>()
        receiver.use {
            val client = clientFor(receiver.port, logs)
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()!!
                assertEquals(1920, setup.displayWidth)
                assertEquals(1278, setup.displayHeight)
                assertEquals(mbDisplayUuid, setup.displayUuid)
                assertTrue(
                    "Expected DisplaySurfaceReport height mismatch warning in logs",
                    logs.any { it.contains("displays[0]=1920x1278") && it.contains("1920x1728") && it.contains("高度不同") },
                )
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun vwStreamingInviteReachesCtrlEndpointWhileStreaming() {
        VirtualAirPlayRtspReceiver().use { receiver ->
            val client = clientFor(receiver.port)
            val ctrlServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            val inviteReceived = CountDownLatch(1)
            val inviteText = AtomicReference<String>("")
            val ctrlThread =
                Thread(
                    {
                        runCatching {
                            ctrlServer.accept().use { sock ->
                                val raw = ByteArray(2048)
                                val n = sock.getInputStream().read(raw)
                                if (n > 0) inviteText.set(raw.copyOf(n).decodeToString())
                                inviteReceived.countDown()
                                sock.getOutputStream().apply {
                                    write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".encodeToByteArray())
                                    flush()
                                }
                            }
                        }
                    },
                    "virtual-ctrl-server",
                )
            ctrlThread.start()
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()!!
                assertTrue(client.record())
                assertNotNull(client.runScreenStream(null, setup.displayUuid))

                val status = receiver.sendStreamingInvite(ctrlServer.localPort, receiverDeviceId = "AA:BB:CC:DD:EE:FF")
                assertEquals(200, status)
                assertTrue(inviteReceived.await(2, TimeUnit.SECONDS))
                assertTrue(inviteText.get().contains("GET /ctrl-int/1/connect"))
                assertTrue(inviteText.get().contains("AirPlay-Receiver-Device-ID: AA:BB:CC:DD:EE:FF"))

                client.beginOrderlyStop()
                assertTrue(client.stopLikeIphone())
            } finally {
                client.close()
                runCatching { ctrlServer.close() }
                ctrlThread.join(2_000)
            }
        }
    }

    @Test
    fun suddenIgnitionOffDropsRtspMidStreamAndCleansUpWithoutHang() {
        val receiver =
            VirtualAirPlayRtspReceiver(
                VirtualAirPlayRtspReceiver.Config(dropAfterMethod = "RECORD"),
            )
        receiver.use {
            val client = clientFor(receiver.port)
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()!!
                assertTrue(client.record())

                val startMs = System.nanoTime() / 1_000_000L
                val screen = client.runScreenStream(null, setup.displayUuid)
                val elapsedMs = System.nanoTime() / 1_000_000L - startMs
                assertNull("Screen stream SETUP must fail cleanly after socket drop", screen)
                assertTrue("Expected prompt failure without waiting long timeout (elapsed=${elapsedMs}ms)", elapsedMs < 5_000L)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun airPlayTranscriptExportsRedactedJsonlWithNoSecrets() {
        val secretMac = "11:22:33:44:55:66"
        val secretSsid = "OwnerSecretHomeWifi"
        val secretPsk = "OwnerSecretPassword"
        VirtualAirPlayRtspReceiver().use { receiver ->
            val client = clientFor(receiver.port)
            val ctrlServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            val ctrlThread =
                Thread(
                    {
                        runCatching {
                            ctrlServer.accept().use { sock ->
                                sock.getOutputStream().apply {
                                    write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".encodeToByteArray())
                                    flush()
                                }
                            }
                        }
                    },
                    "virtual-ctrl-redact",
                )
            ctrlThread.start()
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()!!
                assertTrue(client.record())
                assertNotNull(client.runScreenStream(null, setup.displayUuid))
                assertEquals(200, receiver.sendStreamingInvite(ctrlServer.localPort, receiverDeviceId = secretMac))

                val redacted =
                    receiver.buildRedactedTranscript(
                        scenario = "virtual_airplay_lifecycle",
                        meta = mapOf("ip" to "127.0.0.1", "mac" to secretMac, "ssid" to secretSsid, "passphrase" to secretPsk),
                    )
                val jsonl = redacted.toJsonl()
                listOf("127.0.0.1", secretMac, secretSsid, secretPsk).forEach { secret ->
                    assertFalse("Sensitive material leaked: $secret", jsonl.contains(secret))
                }
                assertTrue(redacted.redacted)
                assertTrue(redacted.entries.isNotEmpty())
            } finally {
                client.close()
                runCatching { ctrlServer.close() }
                ctrlThread.join(2_000)
            }
        }
    }

    @Test
    fun exportedTranscriptPreservesFullRtspRequestAndResponseBodies() {
        VirtualAirPlayRtspReceiver().use { receiver ->
            val client = clientFor(receiver.port)
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()!!
                assertTrue(client.record())
                assertNotNull(client.runScreenStream(null, setup.displayUuid))

                val rawTranscript = receiver.buildTranscript("rtsp_body_preservation")
                val rtspEntries =
                    rawTranscript.entries.filter {
                        it.kind == "RTSP_REQUEST" || it.kind == "RTSP_RESPONSE"
                    }
                assertTrue(rtspEntries.isNotEmpty())

                rtspEntries.forEach { entry ->
                    val expectedBodyBytes = (entry.fields["bodyBytes"] as Number).toInt()
                    val wire = entry.payloadHex!!.hexToBytes()
                    val delim = indexOfHeaderDelimiter(wire)
                    assertTrue("Missing CRLFCRLF in ${entry.kind}", delim >= 0)
                    val head = wire.copyOfRange(0, delim).decodeToString()
                    val body = wire.copyOfRange(delim + 4, wire.size)
                    assertEquals(expectedBodyBytes, body.size)
                    val contentLength =
                        Regex("(?im)^Content-Length:\\s*(\\d+)")
                            .find(head)
                            ?.groupValues
                            ?.get(1)
                            ?.toInt()
                    if (contentLength != null) {
                        assertEquals(contentLength, body.size)
                    }
                }

                // /info and SETUP responses must carry parseable bplist00 payloads
                val responseBodies =
                    rawTranscript.entries
                        .filter { it.kind == "RTSP_RESPONSE" && (it.fields["bodyBytes"] as Number).toInt() > 0 }
                        .map { entry ->
                            val wire = entry.payloadHex!!.hexToBytes()
                            val delim = indexOfHeaderDelimiter(wire)
                            BinaryPlist.parse(wire.copyOfRange(delim + 4, wire.size)) as Map<*, *>
                        }
                assertTrue(
                    "Expected /info bplist with 1280x720 display",
                    responseBodies.any { dict ->
                        val displays = dict["displays"] as? List<*>
                        val primary = displays?.firstOrNull() as? Map<*, *>
                        primary?.get("widthPixels") == 1280L && primary["heightPixels"] == 720L
                    },
                )
                assertTrue(
                    "Expected SETUP bplist with screen dataPort",
                    responseBodies.any { dict ->
                        val streams = dict["streams"] as? List<*>
                        val s0 = streams?.firstOrNull() as? Map<*, *>
                        s0?.get("dataPort") == receiver.screenDataPort.toLong()
                    },
                )

                // Redacted transcript must also preserve valid bplist00 + synchronized Content-Length
                val redacted = receiver.buildRedactedTranscript("rtsp_body_redacted")
                val redactedResponses =
                    redacted.entries
                        .filter { it.kind == "RTSP_RESPONSE" && (it.fields["bodyBytes"] as Number).toInt() > 0 }
                        .map { entry ->
                            val redactedWire = entry.payloadHex!!.hexToBytes()
                            val redactedDelim = indexOfHeaderDelimiter(redactedWire)
                            assertTrue(redactedDelim >= 0)
                            val redactedHead = redactedWire.copyOfRange(0, redactedDelim).decodeToString()
                            val redactedBody = redactedWire.copyOfRange(redactedDelim + 4, redactedWire.size)
                            val advertisedLen =
                                Regex("(?im)^Content-Length:\\s*(\\d+)")
                                    .find(redactedHead)
                                    ?.groupValues
                                    ?.get(1)
                                    ?.toInt()
                            assertEquals(redactedBody.size, advertisedLen)
                            BinaryPlist.parse(redactedBody) as Map<*, *>
                        }
                assertTrue(redactedResponses.any { it["model"] == "VirtualReceiver" })
            } finally {
                client.close()
            }
        }
    }

    private fun indexOfHeaderDelimiter(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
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
