package com.mcarplay.app.net

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.compat.InfoRequest
import com.mcarplay.app.iap2.CarPlayDeviceIdentifierSource
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * C2-2 生产接线端到端（JVM L1/L2 接缝）：经 [AirPlayClient.ensureConnectedForTest] 与
 * `runPairing` 验证实验关闭旧单路径、竞速回退候选顺序、guard 接线、绑定 TOCTOU，
 * 以及“探测用一次性 socket、配对连接首请求仍是 CSeq=1”的约束。
 */
class EndpointCandidateAirPlayWiringTest {
    @Test
    fun experimentOffKeepsLegacyPathAndPairingCSeqStartsAtOne() {
        MultiAirPlayServer(identity = "AA:BB:CC:DD:EE:FF").use { server ->
            val client = client(server.port(), legacyOverride = null)
            client.endpointCandidateRaceEnabledOverride = false
            assertTrue(client.ensureConnectedForTest(1_000))
            client.runPairing(500)
            client.close()

            val pairSetup = server.awaitRequest { it.path.contains("pair-setup") }
            assertTrue("pair-setup must be sent on the legacy path", pairSetup)
            val pairConnection = server.recordWith { it.path.contains("pair-setup") }!!
            assertEquals(1, pairConnection.requests.size)
            assertEquals("POST", pairConnection.requests.single().method)
            assertEquals(1, pairConnection.requests.single().cseq)
            assertFalse(server.allRequests().any { it.path.endsWith("/info") })
        }
    }

    @Test
    fun experimentOnProbesOnOneShotSocketAndPairsOnFreshControlConnection() {
        MultiAirPlayServer(identity = "AA:BB:CC:DD:EE:FF").use { server ->
            val client = client(server.port(), guardFactory = { _ -> wifiGuard() })
            client.endpointCandidateRaceEnabledOverride = true
            client.endpointCandidateRaceClockOverride = System::currentTimeMillis
            client.runPairing(700)
            client.close()

            assertTrue(server.awaitRequest { it.path.contains("pair-setup") })
            val pairConnection = server.recordsWith { record -> record.requests.any { it.path.contains("pair-setup") } }.first()
            assertEquals(
                "pairing connection must not carry a pre-sent /info",
                1,
                pairConnection.requests.size,
            )
            assertEquals("/pair-setup", pairConnection.requests.single().path)
            assertEquals(1, pairConnection.requests.single().cseq)
            val probeRecords = server.recordsWith { record -> record.requests.any { it.path.endsWith("/info") } }
            assertTrue("experiment must actually probe /info", probeRecords.isNotEmpty())
            assertTrue(
                "probe socket must be a different connection from the pairing socket",
                probeRecords.none { it === pairConnection },
            )
        }
    }

    @Test
    fun postAdoptionInfoRequestsContinueOnControlConnectionWithMonotonicCSeq() {
        MultiAirPlayServer(identity = "AA:BB:CC:DD:EE:FF").use { server ->
            val client = client(server.port(), guardFactory = { _ -> wifiGuard() })
            client.endpointCandidateRaceEnabledOverride = true
            client.endpointCandidateRaceClockOverride = System::currentTimeMillis
            assertTrue(client.ensureConnectedForTest(1_000))
            val first = client.loadInfoWithDiagnostics()
            val second = client.loadInfoWithDiagnostics()
            client.close()

            val control = server.recordsWith { record -> record.requests.size > 1 }.firstOrNull()
            assertTrue("first=$first second=$second debug=${server.debug()}", control != null)
            assertEquals(server.debug(), listOf(1, 2), control!!.requests.map { it.cseq })
            assertTrue(control.requests.all { it.path.endsWith("/info") })
        }
    }

    @Test
    fun placeholderTransportFallsBackWithCompleteOriginalCandidateList() {
        MultiAirPlayServer(identity = "11:22:33:44:55:66").use { server ->
            val legacyLists = ArrayList<List<String>>()
            val client = client(port = server.port(), guardFactory = { _ -> wifiGuard() })
            client.endpointCandidateRaceEnabledOverride = true
            client.endpointCandidateRaceClockOverride = System::currentTimeMillis
            client.endpointCandidateLegacyConnectOverride = { candidates ->
                legacyLists += candidates
                true
            }
            client.updateEndpoint(
                endpoint(listOf("127.0.0.1"), port = server.port(), peerAddress = "02:00:00:00:00:00"),
                "test",
            )
            assertTrue(client.ensureConnectedForTest(1_000))
            assertEquals(listOf("127.0.0.1"), legacyLists.single())
        }
    }

    @Test
    fun rejectedEquivalentIpv6AndScopeAreExcludedFromLegacyByAddressBytes() {
        val rejectedExpanded =
            EndpointCandidate(
                host = "2001:0db8:0:0:0:0:0:1",
                port = 7000,
                expectedIdentity = "AA:BB:CC:DD:EE:FF",
                identitySource = EndpointCandidateIdentitySource.WIFI,
            )
        val winnerExpanded = rejectedExpanded.copy(host = "2001:db8::2")
        val expandedResult =
            EndpointCandidateRaceResult.Won(
                candidate = winnerExpanded,
                endpoint = null,
                elapsedMillis = 1,
                attempts =
                    listOf(
                        EndpointCandidateOutcome.Rejected(rejectedExpanded, "11:22:33:44:55:66", "identity-mismatch"),
                        EndpointCandidateOutcome.Verified(winnerExpanded, "AA:BB:CC:DD:EE:FF", InetAddress.getLoopbackAddress()),
                    ),
            )
        assertEquals(
            listOf("10.0.0.2"),
            legacyAfterOverriddenResult(endpoint(listOf("2001:db8::1", "10.0.0.2")), expandedResult),
        )

        val rejectedScoped = rejectedExpanded.copy(host = "fe80::1%wlan0")
        val scopedResult =
            EndpointCandidateRaceResult.Won(
                candidate = rejectedScoped.copy(host = "fe80::2%wlan0"),
                endpoint = null,
                elapsedMillis = 1,
                attempts =
                    listOf(
                        EndpointCandidateOutcome.Rejected(rejectedScoped, "11:22:33:44:55:66", "identity-mismatch"),
                        EndpointCandidateOutcome.Verified(
                            rejectedScoped.copy(host = "fe80::2%wlan0"),
                            "AA:BB:CC:DD:EE:FF",
                            InetAddress.getLoopbackAddress(),
                        ),
                    ),
            )
        assertEquals(
            listOf("10.0.0.2"),
            legacyAfterOverriddenResult(endpoint(listOf("fe80::1%wlan9", "10.0.0.2")), scopedResult),
        )
    }

    @Test
    fun probeToControlIdentityToctouIsRecordedInTrackedL3Handoff() {
        val source =
            com.mcarplay.app.architecture.SourceTree.mainKotlinFiles
                .getValue("airplay/AirPlayClient.kt")
                .readText()
        assertTrue(
            "L3 handoff must name the probe→control identity TOCTOU",
            source.contains("L3 必测：probe→control 身份 TOCTOU"),
        )
    }

    @Test
    fun endpointUpdatePreservesExistingPeerAddressWhenReplacementOmitsIt() {
        val client = client(port = 7000, guardFactory = { _ -> null })
        client.updateEndpoint(endpoint(listOf("10.0.0.2"), peerAddress = null), "test")
        assertEquals("11:22:33:44:55:66", client.currentEndpoint.peerAddress)
    }

    @Test
    fun winnerMissingWiringKeepsOnlyConfirmedWrongHostsOutOfLegacyFallback() {
        assertWonFallback(adoptOutcome = null, withEndpoint = false)
    }

    @Test
    fun winnerConnectFailedWiringKeepsOnlyConfirmedWrongHostsOutOfLegacyFallback() {
        assertWonFallback(adoptOutcome = AirPlayClient.AdoptOutcome.ConnectFailed, withEndpoint = true)
    }

    @Test
    fun winnerBindingLostWiringKeepsOnlyConfirmedWrongHostsOutOfLegacyFallback() {
        assertWonFallback(adoptOutcome = AirPlayClient.AdoptOutcome.BindingLost, withEndpoint = true)
    }

    private fun legacyAfterOverriddenResult(
        endpoint: CarPlayEndpoint,
        result: EndpointCandidateRaceResult,
    ): List<String> {
        val legacyLists = ArrayList<List<String>>()
        val client = client(port = 7000, guardFactory = { _ -> wifiGuard() })
        client.endpointCandidateRaceEnabledOverride = true
        client.endpointCandidateLegacyConnectOverride = { candidates ->
            legacyLists += candidates
            true
        }
        client.updateEndpoint(endpoint, "test")
        client.endpointCandidateRaceResultOverride = result
        assertTrue(client.ensureConnectedForTest(1_000))
        return legacyLists.single()
    }

    private fun assertWonFallback(
        adoptOutcome: AirPlayClient.AdoptOutcome?,
        withEndpoint: Boolean,
    ) {
        val wrong = candidate("10.0.0.2")
        val failed = candidate("10.0.0.3")
        val verified = candidate("10.0.0.4")
        val legacyLists = ArrayList<List<String>>()
        val client = client(port = 7000, guardFactory = { _ -> wifiGuard() })
        client.endpointCandidateRaceEnabledOverride = true
        client.endpointCandidateLegacyConnectOverride = { candidates ->
            legacyLists += candidates
            true
        }
        client.updateEndpoint(
            endpoint(listOf(wrong.host, failed.host, verified.host), port = 7000),
            "test",
        )
        client.endpointCandidateRaceResultOverride =
            EndpointCandidateRaceResult.Won(
                candidate = verified,
                endpoint = if (withEndpoint) EndpointCandidateVerifiedEndpoint(verified, InetAddress.getLoopbackAddress()) else null,
                elapsedMillis = 10,
                attempts =
                    listOf(
                        EndpointCandidateOutcome.Rejected(wrong, "11:22:33:44:55:66", "identity-mismatch"),
                        EndpointCandidateOutcome.Failed(failed, "timeout"),
                        EndpointCandidateOutcome.Verified(verified, "AA:BB:CC:DD:EE:FF", InetAddress.getLoopbackAddress()),
                    ),
            )
        client.endpointCandidateAdoptOutcomeOverride = adoptOutcome

        assertTrue(client.ensureConnectedForTest(1_000))
        assertEquals(listOf(failed.host, verified.host), legacyLists.single())
    }

    private fun candidate(host: String): EndpointCandidate =
        EndpointCandidate(
            host = host,
            port = 7000,
            expectedIdentity = "AA:BB:CC:DD:EE:FF",
            identitySource = EndpointCandidateIdentitySource.WIFI,
        )

    @Test
    fun secondAdoptOnSameClientContinuesCSeqInsteadOfResettingToOne() {
        MultiAirPlayServer(identity = "AA:BB:CC:DD:EE:FF").use { server ->
            val client = client(server.port(), guardFactory = { _ -> wifiGuard() })
            client.endpointCandidateRaceEnabledOverride = true
            client.endpointCandidateRaceClockOverride = System::currentTimeMillis
            assertTrue(client.ensureConnectedForTest(1_000))
            client.loadInfoWithDiagnostics()
            assertEquals(
                1,
                server
                    .lastRecord()
                    .requests
                    .single()
                    .cseq,
            )

            client.close()
            assertTrue(client.ensureConnectedForTest(1_000))
            client.loadInfoWithDiagnostics()
            assertEquals(
                2,
                server
                    .lastRecord()
                    .requests
                    .single()
                    .cseq,
            )
            client.close()
        }
    }

    @Test
    fun guardUnavailableAndIpv6OnlyLinkLocalFallsBackToFullOriginalCandidates() {
        val legacyLists = ArrayList<List<String>>()
        val client = client(port = 7000, guardFactory = { _ -> null })
        client.endpointCandidateRaceEnabledOverride = true
        client.endpointCandidateRaceBudgetMillisOverride = 1L
        client.endpointCandidateLegacyConnectOverride = { candidates ->
            legacyLists += candidates
            true
        }
        val endpoint = endpoint(listOf("fe80::1"))
        client.updateEndpoint(endpoint, "test")
        assertTrue(client.ensureConnectedForTest(1_000))
        assertEquals(listOf("fe80::1"), legacyLists.single())
    }

    @Test
    fun guardWithoutInterfaceStillReturnsLinkLocalCandidateToLegacyScopeResolver() {
        val legacyLists = ArrayList<List<String>>()
        val client = client(port = 7000, guardFactory = { _ -> wifiGuard(interfaceName = null) })
        client.endpointCandidateRaceEnabledOverride = true
        client.endpointCandidateLegacyConnectOverride = { candidates ->
            legacyLists += candidates
            true
        }
        client.updateEndpoint(endpoint(listOf("fe80::1")), "test")
        assertTrue(client.ensureConnectedForTest(1_000))
        assertEquals(listOf("fe80::1"), legacyLists.single())
    }

    @Test
    fun budgetExhaustionReturnsAllOriginalCandidatesToLegacyConnect() {
        val legacyLists = ArrayList<List<String>>()
        val client = client(port = 7000, guardFactory = { _ -> wifiGuard() })
        client.endpointCandidateRaceEnabledOverride = true
        client.endpointCandidateRaceClockOverride = System::currentTimeMillis
        client.endpointCandidateRaceBudgetMillisOverride = 1L
        client.endpointCandidateLegacyConnectOverride = { candidates ->
            legacyLists += candidates
            true
        }
        val endpoint = endpoint(listOf("10.0.0.2", "fe80::1"))
        client.updateEndpoint(endpoint, "test")
        assertTrue(client.ensureConnectedForTest(1_000))
        assertEquals(listOf("10.0.0.2", "fe80::1"), legacyLists.single())
    }

    @Test
    fun cancelledAttemptAbortsWithoutRunningLegacyFallback() {
        val legacyLists = ArrayList<List<String>>()
        val client = client(port = 7000, guardFactory = { _ -> wifiGuard() })
        client.endpointCandidateRaceEnabledOverride = true
        client.endpointCandidateLegacyConnectOverride = { candidates ->
            legacyLists += candidates
            true
        }
        client.updateEndpoint(endpoint(listOf("10.0.0.2")), "test")
        client.cancelled = true
        assertFalse(client.ensureConnectedForTest(1_000))
        assertTrue(legacyLists.isEmpty())
    }

    @Test
    fun onlyConfirmedWrongIdentityHostIsExcludedFromLegacyFallback() {
        MultiAirPlayServer(identity = "11:22:33:44:55:66").use { wrong ->
            val legacyLists = ArrayList<List<String>>()
            val client = client(wrong.port(), guardFactory = { _ -> wifiGuard() })
            client.endpointCandidateRaceEnabledOverride = true
            client.endpointCandidateRaceClockOverride = System::currentTimeMillis
            client.endpointCandidateRaceBudgetMillisOverride = 2_000L
            client.endpointCandidateLegacyConnectOverride = { candidates ->
                legacyLists += candidates
                true
            }
            client.updateEndpoint(endpoint(listOf("127.0.0.1", "192.0.2.1"), port = wrong.port()), "test")
            assertTrue(client.ensureConnectedForTest(2_000))
            assertEquals(listOf("192.0.2.1"), legacyLists.single())
        }
    }

    @Test
    fun allRejectedMdnsHostsFailWithoutReplayingLegacyCandidates() {
        val legacyLists = ArrayList<List<String>>()
        val first = candidate("10.0.0.2")
        val second = candidate("10.0.0.3")
        val client = client(port = 7000, guardFactory = { _ -> wifiGuard() })
        client.endpointCandidateRaceEnabledOverride = true
        client.endpointCandidateLegacyConnectOverride = { candidates ->
            legacyLists += candidates
            true
        }
        client.updateEndpoint(endpoint(listOf(first.host, second.host)), "test")
        client.endpointCandidateRaceResultOverride =
            EndpointCandidateRaceResult.NoWinner(
                reason = "all-candidates-failed",
                attempts =
                    listOf(
                        EndpointCandidateOutcome.Rejected(first, "11:22:33:44:55:66", "identity-mismatch"),
                        EndpointCandidateOutcome.Rejected(second, "11:22:33:44:55:67", "identity-mismatch"),
                    ),
            )

        assertFalse(client.ensureConnectedForTest(1_000))
        assertTrue(legacyLists.isEmpty())
    }

    @Test
    fun bindingLossBetweenVerifiedAndPublishClosesWinnerAndFallsBack() {
        MultiAirPlayServer(identity = "AA:BB:CC:DD:EE:FF").use { server ->
            val source = CountingBindingSource(current = "wifi-a", wifi = setOf("wifi-a"), interfaceName = "wlan0")
            val guard = EndpointCandidateBindingGuard.open(source)!!
            val legacyLists = ArrayList<List<String>>()
            val client = client(server.port(), guardFactory = { _ -> guard })
            client.endpointCandidateRaceEnabledOverride = true
            client.endpointCandidateRaceClockOverride = System::currentTimeMillis
            client.endpointCandidateRaceBudgetMillisOverride = 2_000L
            client.endpointCandidateLegacyConnectOverride = { candidates ->
                legacyLists += candidates
                true
            }
            client.updateEndpoint(endpoint(listOf("127.0.0.1"), port = server.port()), "test")
            source.failAfterWifiChecks = 3
            assertTrue(client.ensureConnectedForTest(2_000))
            assertEquals(listOf("127.0.0.1"), legacyLists.single())
            assertTrue("winner control socket must be closed on binding loss; " + server.debug(), server.awaitClosedConnection())
        }
    }

    private fun client(
        port: Int,
        guardFactory: ((android.content.Context?) -> EndpointCandidateBindingGuard?)? = null,
        legacyOverride: ((List<String>) -> Boolean)? = null,
    ): AirPlayClient {
        val client =
            AirPlayClient(
                endpoint(listOf("127.0.0.1"), port = port),
                log = {},
                context = null,
                initialInfoRequest = InfoRequest.GET_EMPTY_PLIST,
            )
        client.endpointCandidateBindingGuardFactoryOverride = guardFactory
        client.endpointCandidateLegacyConnectOverride = legacyOverride
        return client
    }

    private fun wifiGuard(interfaceName: String? = "wlan0"): EndpointCandidateBindingGuard =
        EndpointCandidateBindingGuard.open(
            object : EndpointCandidateBindingSource {
                private val current = "wifi-a"

                override fun boundNetwork(): Any = current

                override fun isWifi(network: Any): Boolean = network == current

                override fun interfaceName(network: Any): String? = interfaceName
            },
        )!!

    private fun endpoint(
        addresses: List<String>,
        port: Int = 7000,
        peerAddress: String? = "11:22:33:44:55:66",
    ): CarPlayEndpoint =
        CarPlayEndpoint(
            ssid = "car",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = port,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = null,
            sourceVersion = null,
            ipAddresses = addresses,
            peerAddress = peerAddress,
            deviceIdentifierSource = CarPlayDeviceIdentifierSource.MDNS,
        )

    private class CountingBindingSource(
        var current: Any?,
        var wifi: Set<Any>,
        var interfaceName: String?,
    ) : EndpointCandidateBindingSource {
        var failAfterWifiChecks = Int.MAX_VALUE
        private var wifiChecks = 0

        override fun boundNetwork(): Any? = current

        override fun isWifi(network: Any): Boolean {
            wifiChecks++
            return wifiChecks <= failAfterWifiChecks && network in wifi
        }

        override fun interfaceName(network: Any): String? = interfaceName
    }

    private data class Request(
        val method: String,
        val path: String,
        val cseq: Int,
    )

    private class ConnectionRecord {
        val requests = CopyOnWriteArrayList<Request>()
        val closed = CountDownLatch(1)
    }

    private class MultiAirPlayServer(
        private val identity: String,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val records = CopyOnWriteArrayList<ConnectionRecord>()
        private val acceptThread =
            Thread({
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    val record = ConnectionRecord()
                    records += record
                    Thread({ serve(socket, record) }, "airplay-wiring-connection").apply {
                        isDaemon = true
                        start()
                    }
                }
            }, "airplay-wiring-accept").apply {
                isDaemon = true
                start()
            }

        fun port(): Int = server.localPort

        fun allRequests(): List<Request> = records.flatMap { it.requests }

        fun recordWith(predicate: (Request) -> Boolean): ConnectionRecord? =
            records.firstOrNull { record -> record.requests.any(predicate) }

        fun recordsWith(predicate: (ConnectionRecord) -> Boolean): List<ConnectionRecord> = records.filter(predicate)

        fun lastRecord(): ConnectionRecord = records.last()

        fun awaitRequest(
            timeoutMillis: Long = 3_000,
            predicate: (Request) -> Boolean,
        ): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMillis
            while (System.currentTimeMillis() < deadline) {
                if (allRequests().any(predicate)) return true
                Thread.sleep(10)
            }
            return false
        }

        fun debug(): String =
            records
                .mapIndexed { index, record ->
                    "$index requests=${record.requests.map {
                        "${it.method} ${it.path} cseq=${it.cseq}"
                    }} closed=${record.closed.count == 0L}"
                }.joinToString(" | ")

        fun awaitClosedConnection(timeoutMillis: Long = 2_000): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMillis
            while (System.currentTimeMillis() < deadline) {
                if (records.any { it.requests.isEmpty() && it.closed.count == 0L }) return true
                Thread.sleep(10)
            }
            return false
        }

        override fun close() {
            runCatching { server.close() }
            runCatching { acceptThread.join(500) }
        }

        private fun serve(
            socket: Socket,
            record: ConnectionRecord,
        ) {
            try {
                socket.soTimeout = 2_000
                val input = socket.getInputStream()
                val pending = ByteArrayOutputStream()
                val chunk = ByteArray(4 * 1024)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    pending.write(chunk, 0, count)
                    while (true) {
                        val request = takeRequest(pending) ?: break
                        record.requests += request
                        respond(socket, request)
                    }
                }
            } catch (_: Exception) {
                // peer closed or timeout
            } finally {
                runCatching { socket.close() }
                record.closed.countDown()
            }
        }

        private fun takeRequest(pending: ByteArrayOutputStream): Request? {
            val bytes = pending.toByteArray()
            val separator = indexOf(bytes, "\r\n\r\n".toByteArray(Charsets.US_ASCII))
            if (separator < 0) return null
            val head = String(bytes, 0, separator, Charsets.ISO_8859_1)
            val contentLength =
                Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE)
                    .find(head)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull() ?: 0
            val total = separator + 4 + contentLength
            if (bytes.size < total) return null
            pending.reset()
            pending.write(bytes, total, bytes.size - total)
            val (method, path) =
                head
                    .lineSequence()
                    .first()
                    .split(' ')
                    .take(2)
            val cseq =
                Regex("CSeq:\\s*(\\d+)", RegexOption.IGNORE_CASE)
                    .find(head)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull() ?: 0
            return Request(method = method, path = path, cseq = cseq)
        }

        private fun respond(
            socket: Socket,
            request: Request,
        ) {
            val body =
                when {
                    request.path.endsWith("/info") ->
                        BinaryPlist.encode(linkedMapOf<String, Any?>("deviceID" to identity))
                    else -> ByteArray(0)
                }
            val status = if (request.path.endsWith("/info")) "RTSP/1.0 200 OK" else "RTSP/1.0 404 Not Found"
            val head =
                "$status\r\n" +
                    "CSeq: ${request.cseq}\r\n" +
                    "Content-Length: ${body.size}\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII) + body)
                flush()
            }
        }

        private fun indexOf(
            source: ByteArray,
            target: ByteArray,
        ): Int {
            outer@ for (index in 0..source.size - target.size) {
                for (offset in target.indices) {
                    if (source[index + offset] != target[offset]) continue@outer
                }
                return index
            }
            return -1
        }
    }
}
