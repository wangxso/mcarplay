package com.mcarplay.app.airplay

import com.mcarplay.app.diagnostics.DiagnosticRedactor
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class AirPlayLivenessMonitorTest {
    @Test
    fun thresholdsTransitionAt2017ms10sAnd180sOnFeedbackAndMediaChannels() {
        var now = 1_000L
        val monitor = AirPlayLivenessMonitor(nowMillis = { now })

        assertEquals(AirPlayLivenessMonitor.State.IDLE, monitor.snapshot().overallState)

        monitor.recordTcpConnected()
        monitor.recordRtspFeedbackOk()
        monitor.recordMediaStreamActive()
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, monitor.snapshot().overallState)

        now = 1_000L + 2_016L
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, monitor.snapshot().overallState)

        now = 1_000L + 2_017L
        val probeSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.PROBE_DUE, probeSnap.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK, probeSnap.dominantChannel)

        now = 1_000L + 10_000L
        assertEquals(AirPlayLivenessMonitor.State.STALLED, monitor.snapshot().overallState)

        now = 1_000L + 180_000L
        val failedSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.FAILED_WATCHDOG, failedSnap.overallState)
        assertFalse(failedSnap.confirmedDisconnected)
    }

    @Test
    fun confirmedTcpDisconnectIsImmediateAndNeverBlockedBy180sWatchdog() {
        var now = 0L
        val monitor = AirPlayLivenessMonitor(nowMillis = { now })
        monitor.recordTcpConnected()
        monitor.recordRtspFeedbackOk()

        // Confirmed socket close at t = 100 ms must not wait for 180_000 ms watchdog
        now = 100L
        monitor.recordTcpConfirmedDisconnect("eof")
        val earlyDisconnect = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, earlyDisconnect.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, earlyDisconnect.dominantChannel)
        assertTrue(earlyDisconnect.confirmedDisconnected)
        assertEquals("eof", earlyDisconnect.confirmedDisconnectReason)

        // Even after 180 s watchdog window, confirmed disconnect remains dominant
        now = 200_000L
        val lateDisconnect = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, lateDisconnect.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, lateDisconnect.dominantChannel)
    }

    @Test
    fun channelPrecedenceKeepsUdpKeepAliveAdvisoryOnly() {
        var now = 0L
        val monitor = AirPlayLivenessMonitor(nowMillis = { now })
        monitor.recordTcpConnected()
        monitor.recordRtspFeedbackOk()
        monitor.recordUdpKeepAliveSent()

        // Silence/errors on UDP alone must NOT promote overall state above HEALTHY when RTSP is healthy
        now = 20_000L
        monitor.recordRtspFeedbackOk()
        monitor.recordUdpKeepAliveError("udp_send_failed")
        val snap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, snap.overallState)
        assertEquals(1, snap.channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.errorCount)
        assertFalse(snap.confirmedDisconnected)
    }

    @Test
    fun feedbackRecoveryClearsStalledWhileConfirmedDisconnectRequiresNewConnection() {
        var now = 0L
        val monitor = AirPlayLivenessMonitor(nowMillis = { now })
        monitor.recordTcpConnected()
        monitor.recordRtspFeedbackOk()

        now = 12_000L
        assertEquals(AirPlayLivenessMonitor.State.STALLED, monitor.snapshot().overallState)

        monitor.recordRtspFeedbackOk()
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, monitor.snapshot().overallState)

        monitor.recordTcpConfirmedDisconnect("peer_reset")
        assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, monitor.snapshot().overallState)

        // Reset on reconnect clears previous disconnect
        now = 15_000L
        monitor.resetForNewConnection()
        monitor.recordTcpConnected()
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, monitor.snapshot().overallState)
        assertFalse(monitor.snapshot().confirmedDisconnected)
    }

    @Test
    fun airPlayClientObserveOnlyLivenessTracksLoopbackLifecycleWithoutAlteringControlFlow() {
        val logs = CopyOnWriteArrayList<String>()
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val endpoint =
                Iap2SenderSession.CarPlayEndpoint(
                    ssid = "test",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = peer.port,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = "320.17.7",
                    ipAddresses = listOf("127.0.0.1"),
                    receiverSignals = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"),
                )
            val client = AirPlayClient(endpoint, log = { logs += it })
            try {
                assertTrue(client.reconnect())
                assertEquals(AirPlayLivenessMonitor.State.HEALTHY, client.livenessSnapshot().overallState)

                assertTrue(client.record())
                assertNotNull(peer.next())

                client.startFeedbackLoop()
                assertEquals("/feedback", peer.next()!!.path)
                val deadline = System.nanoTime() + 2_000_000_000L
                while (System.nanoTime() < deadline &&
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state !=
                    AirPlayLivenessMonitor.State.HEALTHY
                ) {
                    Thread.sleep(10)
                }
                val feedbackSnap = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.HEALTHY, feedbackSnap.overallState)
                assertEquals(
                    AirPlayLivenessMonitor.State.HEALTHY,
                    feedbackSnap.channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state,
                )

                client.close()
                val closedSnap = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, closedSnap.overallState)
                assertTrue(closedSnap.confirmedDisconnected)
                assertTrue(logs.any { it.startsWith("AIRPLAY-LIVENESS:") })
                val redacted = DiagnosticRedactor().redact(closedSnap.describe())
                assertEquals(closedSnap.describe(), redacted)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun peerClosedTcpDisconnectIsRecordedImmediatelyAndPreservedOverClose() {
        val logs = CopyOnWriteArrayList<String>()
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = loopbackClient(peer.port, logs)
            try {
                assertTrue(client.reconnect())
                assertTrue(client.record())
                val req = peer.next()!!
                req.connection.socket.close()

                val deadline = System.nanoTime() + 2_000_000_000L
                while (System.nanoTime() < deadline &&
                    client.livenessSnapshot().overallState != AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED
                ) {
                    Thread.sleep(10)
                }
                val peerSnap = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, peerSnap.overallState)
                assertTrue(peerSnap.confirmedDisconnected)
                assertEquals("peer_closed", peerSnap.confirmedDisconnectReason)

                client.close()
                val afterCloseSnap = client.livenessSnapshot()
                assertEquals("peer_closed", afterCloseSnap.confirmedDisconnectReason)
                assertTrue(logs.any { it.contains("AIRPLAY-LIVENESS:") && it.contains("reason=peer_closed") })
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun beginOrderlyStopMarksStoppingWithoutFalseTcpDisconnectUntilClosed() {
        val logs = CopyOnWriteArrayList<String>()
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = loopbackClient(peer.port, logs)
            try {
                assertTrue(client.reconnect())
                assertTrue(client.record())
                assertNotNull(peer.next())

                client.beginOrderlyStop()
                val stoppingSnap = client.livenessSnapshot()
                assertTrue(stoppingSnap.stopping)
                assertFalse(stoppingSnap.confirmedDisconnected)
                assertFalse(stoppingSnap.overallState == AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED)
                assertEquals(stoppingSnap.describe(), DiagnosticRedactor().redact(stoppingSnap.describe()))
                assertTrue(client.stopLikeIphone())

                client.close()
                val closedSnap = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, closedSnap.overallState)
                assertEquals("client_closed", closedSnap.confirmedDisconnectReason)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun periodicSamplerEmitsWatchdogTransitionEvenWithoutFurtherFeedback() {
        val logs = CopyOnWriteArrayList<String>()
        val clock = AtomicLong(1_000L)
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = loopbackClient(peer.port, logs)
            client.configureLivenessForTest(nowMillis = { clock.get() }, sampleIntervalMs = 15L)
            try {
                assertTrue(client.reconnect())
                assertTrue(client.record())
                assertNotNull(peer.next())

                // Silence /feedback after its first reply so feedback worker sits blocked waiting for response
                var feedbackCount = 0
                peer.reply = { req ->
                    if (req.path == "/feedback" && feedbackCount++ == 0) {
                        req.respond(200)
                    } else if (req.path != "/feedback") {
                        req.respond(200)
                    }
                }
                client.startFeedbackLoop()
                assertEquals("/feedback", peer.next()!!.path)
                awaitCondition(2_000L) {
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state ==
                        AirPlayLivenessMonitor.State.HEALTHY
                }

                // Advance virtual clock without waiting 180s in real time; sampler must emit STALLED & FAILED_WATCHDOG
                clock.set(1_000L + 12_000L)
                awaitCondition(2_000L) {
                    logs.any { it.contains("AIRPLAY-LIVENESS:") && it.contains("overall=STALLED") }
                }
                clock.set(1_000L + 185_000L)
                awaitCondition(2_000L) {
                    logs.any { it.contains("AIRPLAY-LIVENESS:") && it.contains("overall=FAILED_WATCHDOG") }
                }
                assertEquals(AirPlayLivenessMonitor.State.FAILED_WATCHDOG, client.livenessSnapshot().overallState)
                assertFalse(client.livenessSnapshot().confirmedDisconnected)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun mediaStreamActivityAndDisconnectDriveLivenessWhileRtspStaysHealthy() {
        val logs = CopyOnWriteArrayList<String>()
        val clock = AtomicLong(1_000L)
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = loopbackClient(peer.port, logs)
            client.configureLivenessForTest(nowMillis = { clock.get() }, sampleIntervalMs = 15L)
            try {
                assertTrue(client.reconnect())
                assertTrue(client.record())
                assertNotNull(peer.next())

                val feedbackTicks = AtomicLong(0)
                peer.reply = { req ->
                    if (req.path == "/feedback") feedbackTicks.incrementAndGet()
                    req.respond(200)
                }
                client.startFeedbackLoop()
                assertEquals("/feedback", peer.next()!!.path)
                awaitCondition(2_000L) {
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state ==
                        AirPlayLivenessMonitor.State.HEALTHY
                }

                client.recordMediaStreamActive()
                assertEquals(AirPlayLivenessMonitor.State.HEALTHY, client.livenessSnapshot().overallState)
                assertEquals(
                    AirPlayLivenessMonitor.State.HEALTHY,
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state,
                )

                // Wait for a fresh /feedback tick at t=10_000 so RTSP_FEEDBACK stays HEALTHY when MEDIA_STREAM hits 10s
                clock.set(1_000L + 9_500L)
                val ticksBeforeStall = feedbackTicks.get()
                awaitCondition(2_500L) { feedbackTicks.get() > ticksBeforeStall }
                clock.set(1_000L + 10_500L)
                awaitCondition(2_000L) {
                    val snap = client.livenessSnapshot()
                    snap.channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state == AirPlayLivenessMonitor.State.HEALTHY &&
                        snap.overallState == AirPlayLivenessMonitor.State.STALLED &&
                        snap.dominantChannel == AirPlayLivenessMonitor.Channel.MEDIA_STREAM &&
                        logs.any { it.contains("AIRPLAY-LIVENESS:") && it.contains("overall=STALLED dominant=MEDIA_STREAM") }
                }

                // Wait for a fresh /feedback tick at t=180_500 so RTSP_FEEDBACK stays HEALTHY while MEDIA_STREAM hits 180s
                clock.set(1_000L + 179_500L)
                val ticksBeforeWatchdog = feedbackTicks.get()
                awaitCondition(2_500L) { feedbackTicks.get() > ticksBeforeWatchdog }
                clock.set(1_000L + 180_500L)
                awaitCondition(2_000L) {
                    val snap = client.livenessSnapshot()
                    snap.channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state == AirPlayLivenessMonitor.State.HEALTHY &&
                        snap.overallState == AirPlayLivenessMonitor.State.FAILED_WATCHDOG &&
                        snap.dominantChannel == AirPlayLivenessMonitor.Channel.MEDIA_STREAM &&
                        logs.any { it.contains("AIRPLAY-LIVENESS:") && it.contains("overall=FAILED_WATCHDOG dominant=MEDIA_STREAM") }
                }

                client.recordMediaStreamDisconnected("video_ended")
                val disconnectedSnap = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, disconnectedSnap.overallState)
                assertEquals(AirPlayLivenessMonitor.Channel.MEDIA_STREAM, disconnectedSnap.dominantChannel)
                assertTrue(disconnectedSnap.confirmedDisconnected)
                assertEquals("video_ended", disconnectedSnap.confirmedDisconnectReason)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun mediaLivenessIgnoresUnconnectedStaleEpochStoppingAndClosedClients() {
        val logs = CopyOnWriteArrayList<String>()
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = loopbackClient(peer.port, logs)
            try {
                // Before connect: ignored
                client.recordMediaStreamActive()
                assertEquals(
                    AirPlayLivenessMonitor.State.IDLE,
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state,
                )

                assertTrue(client.reconnect())
                val liveEpoch = client.connectionGeneration

                // Stale epoch: ignored
                client.recordMediaStreamActive(expectedEpoch = liveEpoch - 1)
                assertEquals(
                    AirPlayLivenessMonitor.State.IDLE,
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state,
                )

                // Stopping client: ignored
                client.beginOrderlyStop()
                client.recordMediaStreamActive(expectedEpoch = liveEpoch)
                client.recordMediaStreamDisconnected("video_ended", expectedEpoch = liveEpoch)
                assertEquals(
                    AirPlayLivenessMonitor.State.IDLE,
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state,
                )

                // Closed client: ignored and preserves client_closed
                client.close()
                client.recordMediaStreamActive()
                client.recordMediaStreamDisconnected("video_ended")
                val closedSnap = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, closedSnap.overallState)
                assertEquals("client_closed", closedSnap.confirmedDisconnectReason)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun concurrentReconnectAndCloseNeverLeavesClosedClientHealthy() {
        val logs = CopyOnWriteArrayList<String>()
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            repeat(25) {
                val client = loopbackClient(peer.port, logs)
                val ready = CountDownLatch(2)
                val go = CountDownLatch(1)
                val reconnectThread =
                    Thread {
                        ready.countDown()
                        assertTrue(go.await(2, TimeUnit.SECONDS))
                        client.reconnect(timeoutMillis = 1_000)
                    }
                val closeThread =
                    Thread {
                        ready.countDown()
                        assertTrue(go.await(2, TimeUnit.SECONDS))
                        client.close()
                    }
                reconnectThread.start()
                closeThread.start()
                assertTrue(ready.await(2, TimeUnit.SECONDS))
                go.countDown()
                reconnectThread.join(2_000L)
                closeThread.join(2_000L)
                assertFalse(reconnectThread.isAlive)
                assertFalse(closeThread.isAlive)

                // Whenever close won (no current live connection), monitor must NOT remain HEALTHY
                if (!client.isConnectionCurrent(client.connectionGeneration)) {
                    val snap = client.livenessSnapshot()
                    assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, snap.overallState)
                    assertTrue(snap.confirmedDisconnected)
                    assertEquals("client_closed", snap.confirmedDisconnectReason)
                }
                client.close()
                val afterClose = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, afterClose.overallState)
                assertEquals("client_closed", afterClose.confirmedDisconnectReason)
            }
        }
    }

    @Test
    fun screenPauseSuspendsMediaWatchdogAndResetsSilenceOnResume() {
        var now = 1_000L
        val monitor = AirPlayLivenessMonitor(nowMillis = { now })
        monitor.recordTcpConnected()
        monitor.recordRtspFeedbackOk()
        monitor.recordMediaStreamActive()
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, monitor.snapshot().overallState)

        // Screen taken by receiver UI/reverse camera: suspend media watchdog
        now = 2_000L
        monitor.recordMediaStreamSuspended(true)

        // Advance well past 180s and keep RTSP healthy + simulate background audio activity (clearSuspended = false)
        now = 302_000L
        monitor.recordRtspFeedbackOk()
        monitor.recordMediaStreamActive(clearSuspended = false)
        val pausedSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, pausedSnap.overallState)
        assertEquals(AirPlayLivenessMonitor.State.IDLE, pausedSnap.channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state)

        // Screen returns to phone: watchdog resumes from fresh timestamp (0ms silent -> HEALTHY)
        now = 303_000L
        monitor.recordMediaStreamSuspended(false)
        val resumedSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, resumedSnap.overallState)
        val mediaResumed = resumedSnap.channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, mediaResumed?.state)
        assertEquals(0L, mediaResumed?.silentMs)

        // Silence after resume still trips 10s STALLED once resumed
        now = 313_000L
        monitor.recordRtspFeedbackOk()
        val stalledSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, stalledSnap.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.MEDIA_STREAM, stalledSnap.dominantChannel)

        // Real disconnect while suspended must still confirm immediately
        monitor.recordMediaStreamSuspended(true)
        monitor.recordMediaStreamDisconnected("video_ended")
        val disconnectedSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, disconnectedSnap.overallState)
        assertEquals("video_ended", disconnectedSnap.confirmedDisconnectReason)
        assertTrue(disconnectedSnap.confirmedDisconnected)
    }

    @Test
    fun unansweredFirstFeedbackTriggersStalledAtTenSecondsWithoutResettingOnTimeout() {
        val logs = CopyOnWriteArrayList<String>()
        val clock = AtomicLong(1_000L)
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = loopbackClient(peer.port, logs)
            client.configureLivenessForTest(nowMillis = { clock.get() }, sampleIntervalMs = 15L)
            try {
                assertTrue(client.reconnect())
                // Leave first /feedback unanswered
                peer.reply = { req ->
                    if (req.path != "/feedback") req.respond(200)
                }
                client.startFeedbackLoop()
                assertEquals("/feedback", peer.next()!!.path)

                clock.set(1_000L + AirPlayLivenessMonitor.PROBE_THRESHOLD_MS)
                awaitCondition(2_000L) {
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state ==
                        AirPlayLivenessMonitor.State.PROBE_DUE
                }

                clock.set(1_000L + AirPlayLivenessMonitor.STALLED_THRESHOLD_MS)
                awaitCondition(2_000L) {
                    val snap = client.livenessSnapshot()
                    snap.channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state == AirPlayLivenessMonitor.State.STALLED &&
                        snap.overallState == AirPlayLivenessMonitor.State.STALLED
                }
            } finally {
                client.close()
            }
        }
    }

    private fun awaitCondition(
        timeoutMs: Long,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline && !condition()) {
            Thread.sleep(10)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", condition())
    }

    private fun loopbackClient(
        port: Int,
        logs: MutableList<String>,
    ): AirPlayClient {
        val endpoint =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "test",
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
}
