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
}
