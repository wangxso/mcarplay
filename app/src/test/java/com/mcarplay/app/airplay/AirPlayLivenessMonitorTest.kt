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
    fun thresholdsTransitionAt2017ms10sAndRepeatStallNoticesEvery180s() {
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
        assertEquals(0, probeSnap.stalledNotificationCount)

        now = 1_000L + 10_000L
        val firstStallSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, firstStallSnap.overallState)
        assertEquals(1, firstStallSnap.stalledNotificationCount)
        assertFalse(firstStallSnap.confirmedDisconnected)

        now = 1_000L + 189_999L
        val beforeRepeatSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, beforeRepeatSnap.overallState)
        assertEquals(1, beforeRepeatSnap.stalledNotificationCount)

        now = 1_000L + 190_000L
        val secondStallSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, secondStallSnap.overallState)
        assertEquals(2, secondStallSnap.stalledNotificationCount)
        assertFalse(secondStallSnap.confirmedDisconnected)
        val secondDescribe = secondStallSnap.describe()
        assertTrue(secondDescribe.contains("stallNotice=2"))
        assertTrue(secondDescribe.contains("notice=2"))
        assertEquals(secondDescribe, DiagnosticRedactor().redact(secondDescribe))

        now = 1_000L + 370_000L
        val thirdStallSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, thirdStallSnap.overallState)
        assertEquals(3, thirdStallSnap.stalledNotificationCount)
        assertFalse(thirdStallSnap.confirmedDisconnected)
    }

    @Test
    fun oneSecondFeedbackActivityKeepsRtspHealthyUntilTheChannelGoesSilent() {
        var now = 1_000L
        val monitor = AirPlayLivenessMonitor(nowMillis = { now })
        monitor.recordTcpConnected()
        monitor.recordRtspFeedbackStarted()

        // Input: five successful /feedback responses, each one virtual second after the last.
        repeat(5) { tick ->
            now = 2_000L + tick * 1_000L
            monitor.recordRtspFeedbackOk()
            val response = monitor.snapshot()
            assertEquals(AirPlayLivenessMonitor.State.HEALTHY, response.overallState)
            assertEquals(
                AirPlayLivenessMonitor.State.HEALTHY,
                response.channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state,
            )
            assertEquals(0L, response.channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.silentMs)
        }

        // Input: no further response after t=6 s. The feedback channel stays healthy through 2,016 ms,
        // becomes probe-due at 2,017 ms and stalls at 10 s without confirming a disconnect.
        now = 8_016L
        assertEquals(
            AirPlayLivenessMonitor.State.HEALTHY,
            monitor.snapshot().channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state,
        )
        now = 8_017L
        assertEquals(AirPlayLivenessMonitor.State.PROBE_DUE, monitor.snapshot().overallState)
        now = 16_000L
        val stalled = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, stalled.overallState)
        assertFalse(stalled.confirmedDisconnected)
    }

    @Test
    fun confirmedTcpDisconnectIsImmediateAndNeverBlockedBy180sRepeatWindow() {
        var now = 0L
        val monitor = AirPlayLivenessMonitor(nowMillis = { now })
        monitor.recordTcpConnected()
        monitor.recordRtspFeedbackOk()

        // Confirmed socket close at t = 100 ms must not wait for any stall/repeat timeout
        now = 100L
        monitor.recordTcpConfirmedDisconnect("eof")
        val earlyDisconnect = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, earlyDisconnect.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, earlyDisconnect.dominantChannel)
        assertTrue(earlyDisconnect.confirmedDisconnected)
        assertEquals(0, earlyDisconnect.stalledNotificationCount)
        assertEquals("eof", earlyDisconnect.confirmedDisconnectReason)

        // Even after 180 s repeat stall window, confirmed disconnect remains dominant
        now = 200_000L
        val lateDisconnect = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, lateDisconnect.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, lateDisconnect.dominantChannel)
        assertEquals(0, lateDisconnect.stalledNotificationCount)
    }

    @Test
    fun udpKeepAliveThresholdsAlignWithTwoSecondSendIntervalAndStayAdvisory() {
        var now = 0L
        val monitor = AirPlayLivenessMonitor(nowMillis = { now })
        monitor.recordTcpConnected()
        monitor.recordRtspFeedbackOk()
        monitor.recordUdpKeepAliveSent()

        // The 2 s UDP send cadence stays HEALTHY instead of flapping at the 2,017 ms RTSP probe threshold.
        now = 2_000L
        monitor.recordUdpKeepAliveSent()
        now = 4_000L
        monitor.recordUdpKeepAliveSent()
        now = 6_000L
        monitor.recordUdpKeepAliveSent()
        assertEquals(
            AirPlayLivenessMonitor.State.HEALTHY,
            monitor.snapshot().channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state,
        )

        // Four seconds after the last local send, one missed 2 s cycle becomes probe due.
        now = 9_999L
        monitor.recordRtspFeedbackOk()
        assertEquals(
            AirPlayLivenessMonitor.State.HEALTHY,
            monitor.snapshot().channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state,
        )
        now = 10_000L
        monitor.recordRtspFeedbackOk()
        val probeSnap = monitor.snapshot()
        assertEquals(4_000L, monitor.udpProbeThresholdMs)
        assertEquals(
            AirPlayLivenessMonitor.State.PROBE_DUE,
            probeSnap.channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state,
        )
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, probeSnap.overallState)

        now = 15_999L
        monitor.recordRtspFeedbackOk()
        assertEquals(
            AirPlayLivenessMonitor.State.PROBE_DUE,
            monitor.snapshot().channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state,
        )

        // UDP reaches its 10 s stalled mark while the independent RTSP channel remains healthy.
        now = 16_000L
        monitor.recordRtspFeedbackOk()
        val stalledSnap = monitor.snapshot()
        val udpStalled = stalledSnap.channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]
        assertEquals(10_000L, monitor.udpStalledThresholdMs)
        assertEquals(AirPlayLivenessMonitor.State.STALLED, udpStalled?.state)
        assertEquals(0, udpStalled?.stalledNotificationCount)
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, stalledSnap.overallState)
        assertEquals(0, stalledSnap.stalledNotificationCount)

        // Even when UDP_KEEPALIVE is the sole active channel, it remains strictly advisory past 200 s
        var udpOnlyNow = 0L
        val udpOnlyMonitor = AirPlayLivenessMonitor(nowMillis = { udpOnlyNow })
        udpOnlyMonitor.recordUdpKeepAliveSent()
        udpOnlyNow = 200_000L
        val udpOnlySnap = udpOnlyMonitor.snapshot()
        assertEquals(
            AirPlayLivenessMonitor.State.STALLED,
            udpOnlySnap.channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state,
        )
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, udpOnlySnap.overallState)
        assertEquals(0, udpOnlySnap.stalledNotificationCount)
        assertFalse(udpOnlySnap.confirmedDisconnected)

        // Custom interval scales derived thresholds cleanly
        val custom = AirPlayLivenessMonitor(udpKeepAliveIntervalMs = 8_000L)
        assertEquals(10_000L, custom.udpProbeThresholdMs)
        assertEquals(16_000L, custom.udpStalledThresholdMs)
    }

    @Test
    fun signalOrderAndChannelPrecedenceKeepUdpAndPausedMediaOutOfTerminalAttribution() {
        var now = 0L
        val monitor = AirPlayLivenessMonitor(nowMillis = { now })
        monitor.recordTcpConnected()
        monitor.recordRtspFeedbackOk()
        monitor.recordMediaStreamActive()
        monitor.recordUdpKeepAliveSent()

        // At t=10 s, RTSP, media and UDP are all silent. Equal STALLED severity is attributed
        // to RTSP by channel priority; only a disconnect callback may produce a terminal state.
        now = 10_000L
        val simultaneousStall = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, simultaneousStall.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK, simultaneousStall.dominantChannel)
        assertEquals(AirPlayLivenessMonitor.State.STALLED, simultaneousStall.channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state)
        assertEquals(AirPlayLivenessMonitor.State.STALLED, simultaneousStall.channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state)
        assertEquals(1, simultaneousStall.stalledNotificationCount)
        assertFalse(simultaneousStall.confirmedDisconnected)

        // A fresh feedback at t=10.5 s recovers RTSP, leaving the still-silent media channel dominant.
        now = 10_500L
        monitor.recordRtspFeedbackOk()
        val mediaStall = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, mediaStall.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.MEDIA_STREAM, mediaStall.dominantChannel)
        assertFalse(mediaStall.confirmedDisconnected)

        // The receiver owns the screen: media becomes IDLE. A simulated UDP send error at t=11 s
        // stays advisory even when no other liveness channel is degraded.
        now = 11_000L
        monitor.recordRtspFeedbackOk()
        monitor.recordMediaStreamSuspended(true)
        monitor.recordUdpKeepAliveError("udp_send_failed")
        val pausedWithUdpError = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.IDLE, pausedWithUdpError.channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state)
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, pausedWithUdpError.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, pausedWithUdpError.dominantChannel)
        assertEquals(1, pausedWithUdpError.channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.errorCount)
        assertFalse(pausedWithUdpError.confirmedDisconnected)

        // A confirmed TCP reset is terminal immediately. Late lower-priority activity cannot replace its cause.
        monitor.recordTcpConfirmedDisconnect("peer_reset")
        now = 11_001L
        monitor.recordRtspFeedbackOk()
        monitor.recordMediaStreamActive()
        monitor.recordUdpKeepAliveSent()
        val confirmed = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, confirmed.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, confirmed.dominantChannel)
        assertEquals("peer_reset", confirmed.confirmedDisconnectReason)
        assertTrue(confirmed.confirmedDisconnected)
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

        now = 190_000L
        val stalledSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, stalledSnap.overallState)
        assertEquals(2, stalledSnap.stalledNotificationCount)

        monitor.recordRtspFeedbackOk()
        val recoveredSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, recoveredSnap.overallState)
        assertEquals(0, recoveredSnap.stalledNotificationCount)

        monitor.recordTcpConfirmedDisconnect("peer_reset")
        assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, monitor.snapshot().overallState)

        // Reset on reconnect clears previous disconnect
        now = 195_000L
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

                awaitCondition(2_000L) {
                    logs.any { it.startsWith("AIRPLAY-LIVENESS:") && it.contains("reason=peer_closed") }
                }
                val peerSnap = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, peerSnap.overallState)
                assertTrue(peerSnap.confirmedDisconnected)
                assertEquals("peer_closed", peerSnap.confirmedDisconnectReason)

                client.close()
                val afterCloseSnap = client.livenessSnapshot()
                assertEquals("peer_closed", afterCloseSnap.confirmedDisconnectReason)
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
    fun periodicSamplerEmitsInitialAndRepeatStallNotificationsEvery180s() {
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
                assertEquals("/feedback", peer.next()?.path)
                awaitCondition(2_000L) {
                    val feedback = client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]
                    feedback?.lastDetail == "ok" && feedback.state == AirPlayLivenessMonitor.State.HEALTHY
                }

                // Enter STALLED at +12s (notice #1)
                clock.set(1_000L + 12_000L)
                awaitCondition(2_000L) {
                    logs.any {
                        it.contains("AIRPLAY-LIVENESS:") &&
                            it.contains("overall=STALLED") &&
                            it.contains("stallNotice=1")
                    }
                }

                // At +185s (175s after entering STALLED), repeat notice must NOT have fired yet
                clock.set(1_000L + 185_000L)
                Thread.sleep(60L)
                val beforeRepeat = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.STALLED, beforeRepeat.overallState)
                assertEquals(1, beforeRepeat.stalledNotificationCount)
                assertFalse(beforeRepeat.confirmedDisconnected)
                assertFalse(logs.any { it.contains("stallNotice=2") })

                // At +195s (185s after entering STALLED), sampler emits repeat stall notice #2
                clock.set(1_000L + 195_000L)
                awaitCondition(2_000L) {
                    logs.any {
                        it.contains("AIRPLAY-LIVENESS:") &&
                            it.contains("overall=STALLED") &&
                            it.contains("stallNotice=2")
                    }
                }
                val afterRepeat = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.STALLED, afterRepeat.overallState)
                assertEquals(2, afterRepeat.stalledNotificationCount)
                assertFalse(afterRepeat.confirmedDisconnected)
                val repeatLog = logs.last { it.contains("stallNotice=2") }
                assertEquals(repeatLog, DiagnosticRedactor().redact(repeatLog))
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
                        snap.stalledNotificationCount == 1 &&
                        logs.any {
                            it.contains("AIRPLAY-LIVENESS:") &&
                                it.contains("overall=STALLED dominant=MEDIA_STREAM stallNotice=1")
                        }
                }

                // Wait for a fresh /feedback tick at t=190_500 so RTSP_FEEDBACK stays HEALTHY while MEDIA_STREAM hits repeat 180s
                clock.set(1_000L + 189_500L)
                val ticksBeforeRepeat = feedbackTicks.get()
                awaitCondition(2_500L) { feedbackTicks.get() > ticksBeforeRepeat }
                clock.set(1_000L + 190_500L)
                awaitCondition(2_000L) {
                    val snap = client.livenessSnapshot()
                    snap.channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state == AirPlayLivenessMonitor.State.HEALTHY &&
                        snap.overallState == AirPlayLivenessMonitor.State.STALLED &&
                        snap.dominantChannel == AirPlayLivenessMonitor.Channel.MEDIA_STREAM &&
                        snap.stalledNotificationCount == 2 &&
                        logs.any {
                            it.contains("AIRPLAY-LIVENESS:") &&
                                it.contains("overall=STALLED dominant=MEDIA_STREAM stallNotice=2")
                        }
                }
                assertFalse(client.livenessSnapshot().confirmedDisconnected)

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
        assertEquals(0, pausedSnap.stalledNotificationCount)
        assertEquals(AirPlayLivenessMonitor.State.IDLE, pausedSnap.channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state)

        // Screen returns to phone: watchdog resumes from fresh timestamp (0ms silent -> HEALTHY)
        now = 303_000L
        monitor.recordMediaStreamSuspended(false)
        val resumedSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, resumedSnap.overallState)
        assertEquals(0, resumedSnap.stalledNotificationCount)
        val mediaResumed = resumedSnap.channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]
        assertEquals(AirPlayLivenessMonitor.State.HEALTHY, mediaResumed?.state)
        assertEquals(0L, mediaResumed?.silentMs)

        // Silence after resume still trips 10s STALLED once resumed
        now = 313_000L
        monitor.recordRtspFeedbackOk()
        val stalledSnap = monitor.snapshot()
        assertEquals(AirPlayLivenessMonitor.State.STALLED, stalledSnap.overallState)
        assertEquals(AirPlayLivenessMonitor.Channel.MEDIA_STREAM, stalledSnap.dominantChannel)
        assertEquals(1, stalledSnap.stalledNotificationCount)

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
