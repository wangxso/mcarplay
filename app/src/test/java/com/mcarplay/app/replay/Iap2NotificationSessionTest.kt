package com.mcarplay.app.replay

import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.WifiCredentialSource
import com.mcarplay.app.iap2.asU16List
import com.mcarplay.app.transport.Iap2LinkChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** L2. Exercise the RFCOMM sender and its keep-alive pump through a wire-level accessory. */
class Iap2NotificationSessionTest {
    @Test
    fun defaultSenderStillQueuesTheHandoffIdentifierForAnEmptyReceiveList() {
        VirtualIap2Receiver(VirtualIap2Receiver.Config(receiveIds = intArrayOf())).use { peer ->
            Iap2LinkChannel(peer.stream, name = "notification-default", role = Iap2LinkChannel.Role.RESPONDER).use { channel ->
                peer.startHandshake()
                Iap2SenderSession(channel, log = {}).run(timeoutMillis = 10_000)
                assertEquals(listOf(0x4301, 0x4E0E), peer.wireMessages().takeLast(2).map { it.id })
            }
        }
    }

    @Test
    fun handoffUsesIdentificationReceiveListIncludingExplicitEmptyAndAbsent() {
        for (receiveIds in listOf(intArrayOf(0x4300, 0x4E0E), intArrayOf(0x4300), intArrayOf(), null)) {
            val config = VirtualIap2Receiver.Config(sendIds = intArrayOf(0x5703, 0x4301, 0x4E0E), receiveIds = receiveIds)
            withRound(config) { peer, _ ->
                val messages = peer.wireMessages()
                val identification = messages.single { it.id == 0x1D01 }
                val param7 = Iap2Csm.parseParams(identification.frame.body).singleOrNull { it.id == 7 }
                assertEquals(receiveIds?.toList(), param7?.asU16List())

                val expected = mutableListOf(0x5702, 0x5703, 0x4300, 0x4301)
                if (receiveIds == null || 0x4E0E in receiveIds) expected.add(0x4E0E)
                assertEquals(expected, messages.dropWhile { it.id != 0x5702 }.map { it.id })
                messages.filter { it.id == 0x4E0E }.forEach { assertEquals(IDENTIFIER_BODY, it.frame.body.toHexString()) }
            }
        }
    }

    @Test
    fun missingLegacyCredentialsRecoverLostIdentifierBeforeTheExistingWifiRetry() {
        withRound(legacyConfig().copy(dropFirstTransportIdentifier = true)) { peer, _ ->
            val messages = peer.wireMessages()
            val otherGreetings = listOf(0x4E0A, 0x4E09, 0x4E0B, 0x4E0C)
            val request = listOf(0x4E0E, 0x5702)
            assertEquals(
                listOf(0xAA05, 0x4E0D) + otherGreetings + request + otherGreetings + request + listOf(0x5703, 0x4300),
                messages.dropWhile { it.id != 0xAA05 }.map { it.id },
            )
            val update = messages.single { it.id == 0x4E0D }
            assertEquals("0005000001", update.frame.body.toHexString())
            val identifiers = messages.filter { it.id == 0x4E0E }
            val wifiRequests = messages.filter { it.id == 0x5702 }
            for ((identifier, request) in identifiers.zip(wifiRequests)) {
                assertEquals(IDENTIFIER_BODY, identifier.frame.body.toHexString())
                // The link's 500 ms grace separates each pair on the wire. Allow for reader/pacer scheduling.
                assertTrue("Unacked identifier and Wi-Fi request shared a burst", request.timeMs - identifier.timeMs >= 350)
            }
            assertEquals("Only the recovery copy reached the accessory", 1, peer.transportIdentifierCount)
        }
    }

    @Test
    fun missingAckAloneDoesNotRepeatAnEarlyIdentifier() {
        withRound(legacyConfig()) { peer, _ ->
            assertEquals(
                listOf(0x4E0E, 0x5702, 0x5703, 0x4300),
                peer.wireMessages().dropWhile { it.id != 0x4E0E }.map { it.id },
            )
        }
    }

    @Test
    fun lateHandoffRecoversOncePerRoundAndEveryEndpointUpdateStillArrives() {
        val stopAndWait = VirtualIap2Receiver.Config().syncPayload.copy(maxOutgoing = 1, maxRetransmissions = 1)
        // Reconnect to the same accessory. In the second round even the first 0x4301 arrives during keep-alive.
        for (initialStartSession in listOf(true, false)) {
            val config =
                VirtualIap2Receiver.Config(
                    syncPayload = stopAndWait,
                    sendIds = if (initialStartSession) intArrayOf(0x5703, 0x4301) else intArrayOf(0x5703),
                    receiveIds = null,
                    sendStartSession4301 = initialStartSession,
                    dropFirstTransportIdentifier = true,
                    ackMode = VirtualIap2Receiver.AckMode.SKIP_4E0E,
                )
            val updates = LinkedBlockingQueue<Iap2SenderSession.CarPlayEndpoint>()
            withRound(config, onEndpointUpdate = { updates.add(it) }) { peer, session ->
                assertEquals(1, peer.wireMessages().count { it.id == 0x4E0E })
                assertEquals(0, peer.transportIdentifierCount)
                val pump = thread(isDaemon = true) { session.pumpIncomingForever() }
                try {
                    val newPort = config.airPlayPort + 1
                    // When no 0x4301 arrived in Phase 1, this one late copy has to recover the lost identifier.
                    repeat(if (initialStartSession) 4 else 1) { index ->
                        peer.pushLateStartSession(newPort)
                        assertEquals(newPort, updates.poll(3, TimeUnit.SECONDS)?.airPlayPort)
                        val expectedCopies = if (!initialStartSession || index > 0) 2 else 1
                        assertEquals(expectedCopies, peer.wireMessages().count { it.id == 0x4E0E })
                    }
                    assertEquals(1, peer.transportIdentifierCount)
                } finally {
                    peer.close()
                    pump.join(2_000)
                }
                assertFalse(pump.isAlive)
            }
        }
    }

    private fun legacyConfig(): VirtualIap2Receiver.Config {
        val config = VirtualIap2Receiver.Config()
        return config.copy(
            syncPayload = config.syncPayload.copy(maxOutgoing = 1, maxLength = 1024, maxRetransmissions = 0),
            sendIds = intArrayOf(0x5703),
            receiveIds = intArrayOf(0x5702, 0x4E0E),
            ackMode = VirtualIap2Receiver.AckMode.SKIP_4E0E,
            wifiRequiresTransportIdentifier = true,
            sendStartSession4301 = false,
        )
    }

    private fun withRound(
        config: VirtualIap2Receiver.Config,
        onEndpointUpdate: (Iap2SenderSession.CarPlayEndpoint) -> Unit = {},
        check: (VirtualIap2Receiver, Iap2SenderSession) -> Unit,
    ) {
        VirtualIap2Receiver(config).use { peer ->
            Iap2LinkChannel(peer.stream, name = "notification-test", role = Iap2LinkChannel.Role.RESPONDER).use { channel ->
                val session =
                    Iap2SenderSession(
                        channel,
                        log = {},
                        bluetoothMac = "02:11:22:33:44:55",
                        onEndpointUpdate = onEndpointUpdate,
                        notificationIdempotence = true,
                    )
                peer.startHandshake()
                val endpoint = session.run(timeoutMillis = 10_000)
                assertEquals(config.wifiSsid, endpoint.ssid)
                assertEquals(WifiCredentialSource.ACCESSORY, endpoint.wifiCredentialSource)
                assertTrue(channel.isAlive)
                check(peer, session)
            }
        }
    }

    private data class Message(
        val timeMs: Long,
        val frame: Iap2Csm.Frame,
    ) {
        val id: Int get() = frame.messageId
    }

    private fun VirtualIap2Receiver.wireMessages(): List<Message> =
        buildTranscript("notifications").entries.filter { it.kind == "DATA" }.flatMap { entry ->
            val wireFrame = Iap2WireCodec.parseWireStream(entry.payloadHex!!.hexToBytes()).second.single()
            wireFrame.decodeCsm().map { Message(entry.tMs, it) }
        }

    private companion object {
        // Parameter zero, 17 ASCII MAC characters and the terminating NUL.
        const val IDENTIFIER_BODY = "0016000030323a31313a32323a33333a34343a353500"
    }
}
