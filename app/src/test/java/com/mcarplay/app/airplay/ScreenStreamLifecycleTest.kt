package com.mcarplay.app.airplay

import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.compat.VehiclePresetRuntime
import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ScreenStreamLifecycleTest {
    private data class Request(
        val method: String,
        val path: String,
        val body: Map<*, *>,
    )

    @Test
    fun screenReturnReusesControlSessionAndDisplayWithFreshStreamKeys() {
        val requests =
            exchange(8) { client ->
                val setup = client.runSetup()
                assertNotNull(setup)
                assertNull(client.runScreenStream(ByteArray(32) { 1 }, setup!!.displayUuid))
                assertEquals(1920, setup.displayWidth)
                assertEquals(720, setup.displayHeight)
                assertTrue(client.record())
                val first = client.runScreenStream(ByteArray(32) { 1 }, setup.displayUuid)
                assertNotNull(first)
                assertTrue(client.teardownScreenStream())
                val second = client.runScreenStream(ByteArray(32) { 1 }, setup.displayUuid)
                assertNotNull(second)
                assertNotEquals(first!!.streamConnectionId, second!!.streamConnectionId)
                assertTrue(client.record())
                var confirmations = 0
                assertTrue(client.teardownSession { confirmations++ })
                assertTrue(client.teardownSession { confirmations++ })
                assertEquals(1, confirmations)
            }
        assertEquals(
            listOf(
                "SETUP /setup",
                "GET /info",
                "RECORD /",
                "SETUP /",
                "TEARDOWN /",
                "SETUP /",
                "TEARDOWN /",
                "TEARDOWN /",
            ),
            requests.map { "${it.method} ${it.path}" },
        )
        for (index in listOf(3, 4, 5, 6)) {
            val stream = (requests[index].body["streams"] as List<*>).single() as Map<*, *>
            assertEquals(110L, stream["type"])
            assertEquals("display-test", stream["uuid"])
        }
        assertTrue(requests.last().body.isEmpty())
        assertEquals(1, requests.count { it.path == "/setup" })
    }

    @Test
    fun cancelledSessionStillSendsFullTeardownAfterScreenTeardownFails() {
        val requests =
            exchange(4, rejectScreenTeardown = true) { client ->
                assertTrue(client.record())
                assertNotNull(client.runScreenStream(null, "display-test"))
                client.cancelled = true
                var confirmed = false
                assertFalse(client.teardownSession { confirmed = true })
                assertTrue(confirmed)
            }
        assertEquals(listOf("RECORD", "SETUP", "TEARDOWN", "TEARDOWN"), requests.map { it.method })
        assertTrue(requests.last().body.isEmpty())
    }

    @Test
    fun rejectedSessionTeardownDoesNotConfirm() {
        exchange(3, sessionTeardownStatus = "500 failure 200") { client ->
            assertNotNull(client.runSetup())
            var confirmed = false

            assertFalse(client.teardownSession { confirmed = true })
            assertFalse(confirmed)
        }
    }

    @Test
    fun stoppingSessionStillSendsScreenAndSessionTeardown() {
        val requests =
            exchange(4) { client ->
                assertTrue(client.record())
                assertNotNull(client.runScreenStream(null, "display-test"))
                client.beginOrderlyStop()
                client.cancelled = true
                assertTrue(client.teardownSession())
                assertFalse(client.record())
            }
        assertEquals(listOf("RECORD", "SETUP", "TEARDOWN", "TEARDOWN"), requests.map { it.method })
        assertTrue(requests.last().body.isEmpty())
    }

    @Test
    fun mercedesMbEPresetUsesOneAbsoluteSessionUriForSessionScopedRequests() {
        val previous = VehiclePresetRuntime.current
        VehiclePresetRuntime.current = VehiclePreset.MERCEDES_MB_E
        try {
            val requests =
                exchange(6) { client ->
                    val setup = client.runSetup()
                    assertNotNull(setup)
                    assertTrue(client.record())
                    assertNotNull(client.runScreenStream(ByteArray(32) { 1 }, setup!!.displayUuid))
                    assertTrue(client.teardownSession())
                }
            assertEquals("GET /info", "${requests[1].method} ${requests[1].path}")
            val uri = requests.first().path
            assertTrue("SETUP 应使用绝对会话 URI：$uri", uri.startsWith("rtsp://127.0.0.1/"))
            val setupBody = requests.first().body
            assertFalse(
                "MB_E-P 不应提议未实现的 mainBuffered",
                (setupBody["features"] as List<*>).contains("mainBuffered"),
            )
            assertEquals(
                listOf("SETUP", "RECORD", "SETUP", "TEARDOWN", "TEARDOWN"),
                requests.filterIndexed { index, _ -> index != 1 }.map { it.method },
            )
            assertTrue(requests.filterIndexed { index, _ -> index != 1 }.all { it.path == uri })
        } finally {
            VehiclePresetRuntime.current = previous
        }
    }

    private fun exchange(
        requestCount: Int,
        rejectScreenTeardown: Boolean = false,
        sessionTeardownStatus: String = "200 OK",
        run: (AirPlayClient) -> Unit,
    ): List<Request> {
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 5_000
                val received =
                    executor.submit(
                        Callable {
                            server.accept().use { peer ->
                                peer.soTimeout = 5_000
                                val input = peer.getInputStream()
                                List(requestCount) {
                                    val header = ByteArrayOutputStream()
                                    var tail = ""
                                    while (!tail.endsWith("\r\n\r\n")) {
                                        val next = input.read()
                                        check(next >= 0)
                                        header.write(next)
                                        tail = (tail + next.toChar()).takeLast(4)
                                        check(header.size() <= 16_384)
                                    }
                                    val lines = header.toString("UTF-8").split("\r\n")
                                    val headers =
                                        lines.drop(1).filter { ':' in it }.associate {
                                            it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
                                        }
                                    val bodyBytes = input.readNBytes(headers.getValue("content-length").toInt())
                                    val body =
                                        if (bodyBytes.isEmpty()) {
                                            emptyMap<String, Any>()
                                        } else {
                                            BinaryPlist.parse(bodyBytes) as Map<*, *>
                                        }
                                    val method = lines.first().substringBefore(' ')
                                    val path = lines.first().split(' ')[1]
                                    val response =
                                        when {
                                            body.containsKey("streams") ->
                                                mapOf("streams" to listOf(mapOf("dataPort" to 12345L)))
                                            path == "/info" -> screenInfo()
                                            path == "/setup" || path.endsWith("/setup") -> mapOf("eventPort" to 0L)
                                            method == "SETUP" -> mapOf("streams" to listOf(mapOf("dataPort" to 12345L)))
                                            else -> emptyMap<String, Any>()
                                        }
                                    val responseBody = BinaryPlist.encode(response)
                                    val status =
                                        when {
                                            method != "TEARDOWN" -> "200 OK"
                                            body.isEmpty() -> sessionTeardownStatus
                                            rejectScreenTeardown -> "500 Rejected"
                                            else -> "200 OK"
                                        }
                                    peer.getOutputStream().apply {
                                        write(
                                            (
                                                "RTSP/1.0 $status\r\nCSeq: ${headers["cseq"]}\r\n" +
                                                    "Content-Length: ${responseBody.size}\r\n\r\n"
                                            ).toByteArray(),
                                        )
                                        write(responseBody)
                                        flush()
                                    }
                                    Request(method, path, body)
                                }
                            }
                        },
                    )
                val endpoint =
                    Iap2SenderSession.CarPlayEndpoint(
                        "test",
                        "",
                        0,
                        0,
                        server.localPort,
                        null,
                        null,
                        null,
                        listOf("127.0.0.1"),
                    )
                val client = AirPlayClient(endpoint, log = {})
                try {
                    assertTrue(client.reconnect())
                    run(client)
                    return received.get(5, TimeUnit.SECONDS)
                } finally {
                    client.close()
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun screenInfo(): Map<String, List<Map<String, Any>>> =
        mapOf(
            "displays" to
                listOf(
                    mapOf(
                        "uuid" to "display-test",
                        "widthPixels" to 1920L,
                        "heightPixels" to 720L,
                        "initialViewArea" to 0L,
                        "viewAreas" to listOf(mapOf("widthPixels" to 1280L, "heightPixels" to 720L)),
                    ),
                ),
        )
}
