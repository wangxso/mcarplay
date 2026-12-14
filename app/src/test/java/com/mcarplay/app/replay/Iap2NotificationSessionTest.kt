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

    /**
     * issue #281：纯旧协议 shape 不得在 `0x5702` 之前抢发 `0x4E0E`。参考实现的顺序是
     * `0x5702 → 0x5703 → 0x4300 → 0x4E0E`；末尾这条仍按发后不管发送，对端不 ACK
     * 也不会触发重传或拆链。
     */
    @Test
    fun legacyWifiExchangeSendsTransportIdentifierAfterAvailability() {
        withRound(legacyStopAndWait(sendStartSession4301 = false)) { peer, _ ->
            val messages = peer.wireMessages()
            val otherGreetings = listOf(0x4E0A, 0x4E09, 0x4E0B, 0x4E0C)
            assertEquals(
                listOf(0xAA05, 0x4E0D) + otherGreetings + listOf(0x5702, 0x5703, 0x4300, 0x4E0E),
                messages.dropWhile { it.id != 0xAA05 }.map { it.id },
            )
            assertEquals("整轮只发一次 0x4E0E", 1, messages.count { it.id == 0x4E0E })
            assertEquals(
                IDENTIFIER_BODY,
                messages
                    .single { it.id == 0x4E0E }
                    .frame.body
                    .toHexString(),
            )
            assertEquals(1, peer.transportIdentifierCount)
        }
    }

    /** 0x4E0E 不回 ACK 时不得重复发送（发后不管语义，见 [Iap2SenderSession.sendFireAndForget]）。 */
    @Test
    fun missingAckForHandoffIdentifierDoesNotRepeatIt() {
        withRound(legacyStopAndWait(sendStartSession4301 = true)) { peer, _ ->
            assertEquals(
                listOf(0x5702, 0x5703, 0x4300, 0x4301, 0x4E0E),
                peer.wireMessages().dropWhile { it.id != 0x5702 }.map { it.id },
            )
            assertEquals("整轮只发一次 0x4E0E", 1, peer.wireMessages().count { it.id == 0x4E0E })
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

    /**
     * issue #281 的确切故障 shape：清单声明收 `0x5702`/`0x4E0E`、发 `0x5703`，但本轮始终
     * 不回 `0x5703`。旧实现在 `0x5702` 之前抢发 `0x4E0E`；修复后第一条 Wi-Fi 消息必须是
     * `0x5702`，且 `0x4E0E` 只在最后一次 `0x5702`（及 `0x4300`）之后出现一次。
     *
     * 用已知热点让会话越过“无凭据”分支，从而在超时后仍能观察到末尾的 `0x4E0E`。
     */
    @Test
    fun issue281ShapeWithout5703NeverSendsIdentifierBeforeWifiRequest() {
        val config =
            VirtualIap2Receiver.Config(
                sendIds = intArrayOf(0xEA02, 0xAA06, 0x5000, 0x5002, 0x5003, 0x5700, 0x5703),
                receiveIds = intArrayOf(0x4E09, 0x4E0A, 0x4E0B, 0x4E0C, 0x4E0D, 0x4E0E, 0x5001, 0x5701, 0x5702),
                answerWifi5702 = false,
                sendStartSession4301 = false,
            )
        VirtualIap2Receiver(config).use { peer ->
            Iap2LinkChannel(peer.stream, name = "notification-issue281", role = Iap2LinkChannel.Role.RESPONDER).use { channel ->
                val session =
                    Iap2SenderSession(
                        channel,
                        log = {},
                        bluetoothMac = "02:11:22:33:44:55",
                        knownCarSsid = { config.wifiSsid },
                    )
                peer.startHandshake()
                val endpoint = session.run(timeoutMillis = 4_000)
                assertEquals(WifiCredentialSource.KNOWN_SSID, endpoint.wifiCredentialSource)

                val ids = peer.wireMessages().map { it.id }
                val firstWifi = ids.indexOf(0x5702)
                assertTrue("必须发出 0x5702", firstWifi >= 0)
                assertTrue("0x5702 之前不得出现 0x4E0E", ids.take(firstWifi).none { it == 0x4E0E })
                assertEquals("整轮只发一次 0x4E0E", 1, ids.count { it == 0x4E0E })
                assertTrue(
                    "0x4E0E 必须在最后一次 0x5702 之后",
                    ids.lastIndexOf(0x4E0E) > ids.lastIndexOf(0x5702),
                )
            }
        }
    }

    private fun legacyStopAndWait(sendStartSession4301: Boolean): VirtualIap2Receiver.Config {
        val config = VirtualIap2Receiver.Config()
        return config.copy(
            syncPayload = config.syncPayload.copy(maxOutgoing = 1, maxLength = 1024, maxRetransmissions = 0),
            sendIds = if (sendStartSession4301) intArrayOf(0x5703, 0x4301) else intArrayOf(0x5703),
            receiveIds = intArrayOf(0x5702, 0x4E0E),
            ackMode = VirtualIap2Receiver.AckMode.SKIP_4E0E,
            sendStartSession4301 = sendStartSession4301,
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
