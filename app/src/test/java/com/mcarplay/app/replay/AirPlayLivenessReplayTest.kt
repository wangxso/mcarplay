package com.mcarplay.app.replay

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayLivenessMonitor
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** L2 AirPlay channel-fault replays over loopback RTSP with virtual liveness time. */
class AirPlayLivenessReplayTest {
    @Test
    fun feedbackLoopSendsAnotherRequestAfterItsOneSecondWait() {
        val clock = AtomicLong(1_000L)
        val feedbackCount = AtomicInteger()
        val firstFeedbackAtNanos = AtomicLong(0L)
        val secondFeedbackIntervalMs = AtomicLong(0L)
        val secondFeedbackEntered = CountDownLatch(1)
        val receiver =
            VirtualAirPlayRtspReceiver(
                VirtualAirPlayRtspReceiver.Config(
                    onRequest = { request ->
                        if (request.method == "POST" && request.path.endsWith("/feedback")) {
                            val count = feedbackCount.incrementAndGet()
                            if (count == 1) {
                                firstFeedbackAtNanos.set(System.nanoTime())
                            } else if (count == 2) {
                                secondFeedbackIntervalMs.set(
                                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - firstFeedbackAtNanos.get()),
                                )
                                secondFeedbackEntered.countDown()
                            }
                        }
                        null
                    },
                ),
            )
        receiver.use {
            val client = clientFor(receiver.port)
            client.configureLivenessForTest(nowMillis = clock::get, sampleIntervalMs = 60_000L)
            try {
                assertTrue(client.reconnect())
                client.startFeedbackLoop()
                assertTrue("Second POST /feedback did not arrive", secondFeedbackEntered.await(4, TimeUnit.SECONDS))
                assertTrue(
                    "Second feedback arrived before the one-second post-response wait",
                    secondFeedbackIntervalMs.get() >= 900L,
                )
                assertTrue(feedbackCount.get() >= 2)
                client.beginOrderlyStop()
                assertTrue(client.livenessSnapshot().stopping)
                assertFalse(client.livenessSnapshot().confirmedDisconnected)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun unansweredFeedbackCrossesProbeStallAndRepeatBoundariesThenRecovers() {
        val clock = AtomicLong(1_000L)
        val feedbackEntered = CountDownLatch(1)
        val releaseFeedback = CountDownLatch(1)
        val receiver =
            VirtualAirPlayRtspReceiver(
                VirtualAirPlayRtspReceiver.Config(
                    onRequest = { request ->
                        if (request.method == "POST" && request.path.endsWith("/feedback")) {
                            feedbackEntered.countDown()
                            val released = releaseFeedback.await(5, TimeUnit.SECONDS)
                            if (released) {
                                VirtualAirPlayRtspReceiver.RtspResponse(
                                    status = 200,
                                    body = BinaryPlist.encode(mapOf("streams" to emptyList<Any>())),
                                    contentType = "application/x-apple-binary-plist",
                                )
                            } else {
                                VirtualAirPlayRtspReceiver.RtspResponse(status = 503)
                            }
                        } else {
                            null
                        }
                    },
                ),
            )
        receiver.use {
            val client = clientFor(receiver.port)
            client.configureLivenessForTest(nowMillis = clock::get, sampleIntervalMs = 60_000L)
            try {
                assertTrue(client.reconnect())
                client.startFeedbackLoop()
                assertTrue("Virtual receiver did not receive POST /feedback", feedbackEntered.await(2, TimeUnit.SECONDS))
                assertTrue(
                    "Virtual receiver did not record the feedback request",
                    receiver.awaitRequest(2_000L) { it.method == "POST" && it.path.endsWith("/feedback") } != null,
                )

                // Input: feedback started at 1,000 ms and its response is withheld by the peer.
                clock.set(3_016L)
                assertEquals(
                    AirPlayLivenessMonitor.State.HEALTHY,
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state,
                )
                clock.set(3_017L)
                val probe = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.PROBE_DUE, probe.overallState)
                assertEquals(AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK, probe.dominantChannel)

                clock.set(10_999L)
                assertEquals(
                    AirPlayLivenessMonitor.State.PROBE_DUE,
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.state,
                )
                clock.set(11_000L)
                val stalled = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.STALLED, stalled.overallState)
                assertEquals(1, stalled.stalledNotificationCount)
                assertFalse(stalled.confirmedDisconnected)

                // The second notice is 180 s after the 10 s stall boundary, not a disconnect.
                clock.set(190_999L)
                assertEquals(1, client.livenessSnapshot().stalledNotificationCount)
                clock.set(191_000L)
                val repeated = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.STALLED, repeated.overallState)
                assertEquals(2, repeated.stalledNotificationCount)
                assertFalse(repeated.confirmedDisconnected)

                releaseFeedback.countDown()
                awaitLiveness(2_000L) {
                    client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.RTSP_FEEDBACK]?.lastDetail == "ok"
                }
                val recovered = client.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.HEALTHY, recovered.overallState)
                assertEquals(0, recovered.stalledNotificationCount)
            } finally {
                releaseFeedback.countDown()
                client.close()
            }
        }
    }

    @Test
    fun virtualReceiverEofAfterRecordConfirmsDisconnectWithoutTimeout() {
        val clock = AtomicLong(1_000L)
        val receiver =
            VirtualAirPlayRtspReceiver(
                VirtualAirPlayRtspReceiver.Config(dropAfterMethod = "RECORD"),
            )
        receiver.use {
            val client = clientFor(receiver.port)
            client.configureLivenessForTest(nowMillis = clock::get, sampleIntervalMs = 60_000L)
            try {
                assertTrue(client.reconnect())
                assertTrue(client.record())
                awaitLiveness(2_000L) { client.livenessSnapshot().confirmedDisconnected }

                val eof = client.livenessSnapshot()
                assertEquals(1_000L, clock.get())
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, eof.overallState)
                assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, eof.dominantChannel)
                assertEquals("peer_closed", eof.confirmedDisconnectReason)
                assertEquals(0, eof.stalledNotificationCount)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun socketResetConfirmsDisconnectBeforeVirtualTimeAdvances() {
        val clock = AtomicLong(1_000L)
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client = clientFor(peer.port)
            client.configureLivenessForTest(nowMillis = clock::get, sampleIntervalMs = 60_000L)
            peer.reply = { request -> if (!request.path.endsWith("/feedback")) request.respond(200) }
            try {
                assertTrue(client.reconnect())
                assertTrue(client.record())
                assertEquals("RECORD", peer.next()!!.method)
                client.startFeedbackLoop()
                val feedback = peer.next()!!
                assertEquals("/feedback", feedback.path)

                // Input: the peer resets the established TCP socket while a feedback response is pending.
                feedback.connection.socket.setSoLinger(true, 0)
                feedback.connection.socket.close()
                awaitLiveness(2_000L) { client.livenessSnapshot().confirmedDisconnected }

                val reset = client.livenessSnapshot()
                assertEquals(1_000L, clock.get())
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, reset.overallState)
                assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, reset.dominantChannel)
                assertEquals("peer_closed", reset.confirmedDisconnectReason)
                assertEquals(0, reset.stalledNotificationCount)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun udpKeepAliveSendsEveryTwoSecondsForUnknownAndOtherBrandReceivers() {
        listOf(
            ReceiverProfile.Signals(),
            ReceiverProfile.Signals(manufacturer = "Pioneer", model = "VirtualReceiver"),
        ).forEach { signals ->
            assertUdpKeepAliveCadence(signals)
        }
    }

    @Test
    fun silentUdpPeerAndActiveMediaPauseRemainAdvisory() {
        val clock = AtomicLong(1_000L)
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { silentUdpPeer ->
            VirtualAirPlayRtspReceiver().use { receiver ->
                val client = clientFor(receiver.port)
                client.configureLivenessForTest(nowMillis = clock::get, sampleIntervalMs = 60_000L)
                try {
                    assertTrue(client.reconnect())
                    client.recordMediaStreamActive()
                    client.recordMediaStreamSuspended(true)
                    assertEquals(
                        AirPlayLivenessMonitor.State.IDLE,
                        client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state,
                    )

                    // Input: UDP send() succeeds to a receiver that never reads or replies; stop its real
                    // 2 s worker after the first send so all following threshold steps use virtual time.
                    client.startKeepAlive("127.0.0.1", silentUdpPeer.localPort)
                    awaitLiveness(2_000L) {
                        client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.lastDetail == "sent"
                    }
                    client.beginOrderlyStop()

                    clock.set(4_999L)
                    assertEquals(
                        AirPlayLivenessMonitor.State.HEALTHY,
                        client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state,
                    )

                    clock.set(5_000L)
                    val probe = client.livenessSnapshot()
                    assertEquals(
                        AirPlayLivenessMonitor.State.PROBE_DUE,
                        probe.channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state,
                    )
                    assertEquals(AirPlayLivenessMonitor.State.HEALTHY, probe.overallState)
                    assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, probe.dominantChannel)
                    assertEquals(AirPlayLivenessMonitor.State.IDLE, probe.channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state)
                    assertFalse(probe.confirmedDisconnected)

                    clock.set(10_999L)
                    assertEquals(
                        AirPlayLivenessMonitor.State.PROBE_DUE,
                        client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state,
                    )

                    clock.set(11_000L)
                    val stalledUdp = client.livenessSnapshot()
                    assertEquals(
                        AirPlayLivenessMonitor.State.STALLED,
                        stalledUdp.channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]?.state,
                    )
                    assertEquals(AirPlayLivenessMonitor.State.HEALTHY, stalledUdp.overallState)
                    assertEquals(AirPlayLivenessMonitor.Channel.TCP_CONTROL, stalledUdp.dominantChannel)
                    assertTrue(stalledUdp.stopping)
                    assertFalse(stalledUdp.confirmedDisconnected)
                } finally {
                    client.close()
                }
            }
        }
    }

    private fun assertUdpKeepAliveCadence(signals: ReceiverProfile.Signals) {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { peer ->
            peer.soTimeout = 6_000
            VirtualAirPlayRtspReceiver().use { receiver ->
                val client = clientFor(receiver.port, signals)
                try {
                    assertTrue(client.reconnect())
                    client.startKeepAlive("127.0.0.1", peer.localPort)

                    val first = DatagramPacket(ByteArray(16), 16)
                    peer.receive(first)
                    val firstAt = System.nanoTime()
                    val second = DatagramPacket(ByteArray(16), 16)
                    peer.receive(second)
                    val gapMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - firstAt)

                    assertEquals(4, first.length)
                    assertEquals(4, second.length)
                    assertTrue(
                        "UDP keepAlive gap was ${gapMs}ms, expected about 2s",
                        gapMs in 1_800L..4_500L,
                    )
                } finally {
                    client.close()
                }
            }
        }
    }

    private fun clientFor(
        port: Int,
        receiverSignals: ReceiverProfile.Signals =
            ReceiverProfile.Signals(manufacturer = "VirtualOEM", model = "VirtualReceiver"),
    ): AirPlayClient {
        val endpoint =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "virtual",
                passphrase = "",
                channel = 0,
                securityType = 0,
                airPlayPort = port,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = "320.17.7",
                ipAddresses = listOf("127.0.0.1"),
                receiverSignals = receiverSignals,
            )
        return AirPlayClient(endpoint, log = {})
    }

    private fun awaitLiveness(
        timeoutMs: Long,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline && !condition()) {
            Thread.yield()
        }
        assertTrue("Liveness condition not met within ${timeoutMs}ms", condition())
    }
}
