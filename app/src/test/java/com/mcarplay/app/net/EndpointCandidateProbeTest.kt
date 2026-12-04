package com.mcarplay.app.net

import com.mcarplay.app.airplay.BinaryPlist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * C2-2 L2：用本地虚拟 AirPlay `/info` 服务验证「socket 连通」与「身份通过」分离、
 * 错误身份抢先、有效候选晚到、取消回收和链路本地 scope 缺失。
 */
class EndpointCandidateProbeTest {
    @Test
    fun connectedSocketWithWrongIdentityIsRejected() {
        InfoServer(identity = "11:22:33:44:55:66").use { server ->
            val outcome =
                EndpointCandidateProbe(
                    resolveAddress = { InetAddress.getByName(it) },
                    connectTimeoutMillis = 500,
                    readTimeoutMillis = 500,
                ).start(candidate(server.port(), "AA:BB:CC:DD:EE:FF"))
                    .connectAndVerify()

            assertTrue("wrong identity must never verify: $outcome", outcome is EndpointCandidateOutcome.Rejected)
            assertEquals("identity-mismatch", (outcome as EndpointCandidateOutcome.Rejected).reason)
        }
    }

    @Test
    fun matchingIdentityVerifiesAndHandsOffTheSameSocket() {
        InfoServer(identity = "AA:BB:CC:DD:EE:FF").use { server ->
            val attempt =
                EndpointCandidateProbe(
                    resolveAddress = { InetAddress.getByName(it) },
                    connectTimeoutMillis = 500,
                    readTimeoutMillis = 500,
                ).start(candidate(server.port(), "aa-bb-cc-dd-ee-ff"))

            val outcome = attempt.connectAndVerify()
            assertTrue("expected verify, got $outcome", outcome is EndpointCandidateOutcome.Verified)
            val channel = attempt.takeVerifiedChannel()
            assertNotNull(channel)
            assertEquals("127.0.0.1", channel!!.address.hostAddress)
            channel.socket.close()
            assertTrue(server.peerClosed.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun missingScopeFailsWithoutTryingToBorrowAnotherInterface() {
        val resolveCalls = AtomicInteger()
        val outcome =
            EndpointCandidateProbe(
                resolveAddress = {
                    resolveCalls.incrementAndGet()
                    InetAddress.getByName(it)
                },
            ).start(EndpointCandidate(host = "fe80::1", port = 7000, expectedIdentity = "AA:BB:CC:DD:EE:FF"))
                .connectAndVerify()

        assertTrue(outcome is EndpointCandidateOutcome.Failed)
        assertEquals("link-local-scope-missing", (outcome as EndpointCandidateOutcome.Failed).reason)
        assertEquals(0, resolveCalls.get())
    }

    @Test
    fun raceRejectsFasterWrongIdentityAndAdoptsSlowerValidCandidate() {
        InfoServer(identity = "11:22:33:44:55:66").use { wrong ->
            InfoServer(identity = "AA:BB:CC:DD:EE:FF", responseDelayMillis = 200).use { valid ->
                val candidates = listOf(candidate(wrong.port(), "AA:BB:CC:DD:EE:FF"), candidate(valid.port(), "AA:BB:CC:DD:EE:FF"))
                val result = race(candidates)
                val won = result as EndpointCandidateRaceResult.Won
                assertEquals(valid.port(), won.candidate.port)
                assertNotNull(won.channel)
                assertTrue("wrong-identity socket must be released", wrong.peerClosed.await(2, TimeUnit.SECONDS))
                won.channel!!.socket.close()
                assertTrue(valid.peerClosed.await(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun raceCancellationClosesCandidatesThatAlreadyConnected() {
        InfoServer(identity = "AA:BB:CC:DD:EE:FF", responseDelayMillis = 5_000).use { server ->
            val cancelled =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val result = AtomicReference<EndpointCandidateRaceResult>()
            val worker =
                Thread {
                    result.set(race(listOf(candidate(server.port(), "AA:BB:CC:DD:EE:FF")), isCancelled = { cancelled.get() }))
                }
            worker.start()
            assertTrue("probe socket should connect", server.accepted.await(2, TimeUnit.SECONDS))
            cancelled.set(true)
            worker.join(3_000)
            assertTrue(!worker.isAlive)
            assertEquals("cancelled", (result.get() as EndpointCandidateRaceResult.Cancelled).reason)
            assertTrue("cancelled candidate socket must be closed", server.peerClosed.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun ipv6OnlyCandidateCanWinWhenLoopbackIpv6IsAvailable() {
        val server =
            try {
                InfoServer(identity = "AA:BB:CC:DD:EE:FF", bindAddress = InetAddress.getByName("::1"))
            } catch (error: Exception) {
                assumeNoException("IPv6 loopback unavailable", error)
                return
            }
        server.use {
            val result = race(listOf(EndpointCandidate(host = "::1", port = server.port(), expectedIdentity = "AA:BB:CC:DD:EE:FF")))
            val won = result as EndpointCandidateRaceResult.Won
            assertEquals("::1", won.candidate.host)
            assertNotNull(won.channel)
            won.channel!!.socket.close()
        }
    }

    private fun race(
        candidates: List<EndpointCandidate>,
        isCancelled: () -> Boolean = { false },
    ): EndpointCandidateRaceResult =
        EndpointCandidateRace(
            clock = System::currentTimeMillis,
            log = {},
        ).run(
            candidates = candidates,
            budgetMillis = 2_500,
            isCancelled = isCancelled,
            isBindingValid = { true },
            starter = { candidate, report ->
                val attempt =
                    EndpointCandidateProbe(
                        resolveAddress = { InetAddress.getByName(it) },
                        connectTimeoutMillis = 500,
                        readTimeoutMillis = 1_000,
                    ).start(candidate)
                val worker =
                    Thread {
                        report.report(attempt.connectAndVerify())
                    }
                worker.isDaemon = true
                worker.start()
                object : EndpointCandidateRaceHandle {
                    override fun cancelAndRelease() = attempt.release()

                    override fun takeVerifiedChannel(): EndpointCandidateVerifiedChannel? = attempt.takeVerifiedChannel()
                }
            },
        )

    private fun candidate(
        port: Int,
        expectedIdentity: String,
    ): EndpointCandidate = EndpointCandidate(host = "127.0.0.1", port = port, expectedIdentity = expectedIdentity)

    private class InfoServer(
        private val identity: String,
        private val responseDelayMillis: Long = 0,
        bindAddress: InetAddress = InetAddress.getByName("127.0.0.1"),
    ) : AutoCloseable {
        private val server = ServerSocket(0, 8, bindAddress)
        val accepted = CountDownLatch(1)
        val peerClosed = CountDownLatch(1)
        private val thread =
            Thread({
                runCatching {
                    server.accept().use { socket ->
                        accepted.countDown()
                        socket.soTimeout = 3_000
                        if (!readRequest(socket)) {
                            peerClosed.countDown()
                            return@use
                        }
                        if (responseDelayMillis > 0 && awaitPeerClose(socket, responseDelayMillis)) {
                            peerClosed.countDown()
                            return@use
                        }
                        val body = BinaryPlist.encode(linkedMapOf<String, Any?>("deviceID" to identity))
                        val head =
                            "RTSP/1.0 200 OK\r\n" +
                                "Content-Length: ${body.size}\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(head.toByteArray(Charsets.US_ASCII) + body)
                            flush()
                        }
                        socket.soTimeout = 0
                        val input = socket.getInputStream()
                        while (input.read() >= 0) Unit
                        peerClosed.countDown()
                    }
                }.onFailure { peerClosed.countDown() }
            }, "info-server").apply {
                isDaemon = true
                start()
            }

        fun port(): Int = server.localPort

        override fun close() {
            runCatching { server.close() }
            runCatching { thread.join(1_000) }
        }

        private fun readRequest(socket: Socket): Boolean {
            val input = socket.getInputStream()
            val collected = ByteArrayOutputStream()
            val chunk = ByteArray(4 * 1024)
            var headerEnd = -1
            var contentLength = 0
            while (true) {
                val count = input.read(chunk)
                if (count < 0) return false
                collected.write(chunk, 0, count)
                val text = collected.toString(Charsets.ISO_8859_1)
                if (headerEnd < 0) {
                    val index = text.indexOf("\r\n\r\n")
                    if (index >= 0) {
                        headerEnd = index + 4
                        contentLength =
                            Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE)
                                .find(text)
                                ?.groupValues
                                ?.get(1)
                                ?.toIntOrNull() ?: 0
                    }
                }
                if (headerEnd >= 0 && collected.size() >= headerEnd + contentLength) return true
            }
        }

        private fun awaitPeerClose(
            socket: Socket,
            durationMillis: Long,
        ): Boolean {
            val deadline = System.currentTimeMillis() + durationMillis
            socket.soTimeout = 100
            val input = socket.getInputStream()
            while (System.currentTimeMillis() < deadline) {
                val read =
                    try {
                        input.read()
                    } catch (_: java.net.SocketTimeoutException) {
                        continue
                    } catch (_: java.io.IOException) {
                        return true
                    }
                if (read < 0) return true
            }
            return false
        }
    }
}
