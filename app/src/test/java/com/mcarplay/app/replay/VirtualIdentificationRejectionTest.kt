package com.mcarplay.app.replay

import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.asString
import com.mcarplay.app.transport.DuplexStream
import com.mcarplay.app.transport.Iap2LinkChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class VirtualIdentificationRejectionTest {
    private val rejection = Iap2Csm.Frame(0x1D03, "0004000a00060006680000060007ea01".hexToBytes())
    private val receiver =
        VirtualIap2Receiver.Config(
            name = "DiPlay",
            firmwareVersion = "0.1.0",
            eaProtocols = listOf(2 to "com.shilapi.xcertplay", 7 to "test.second"),
            sendIds = intArrayOf(0x6800, 0x5703, 0x4301),
            receiveIds = intArrayOf(0x5702, 0x4300, 0xEA00, 0xEA01),
            closeOnIdentificationRejected = false,
            identificationReplies = listOf(listOf(rejection)),
            sendHidAfterAuthentication = true,
        )

    private fun withPeer(
        config: VirtualIap2Receiver.Config,
        test: (VirtualIap2Receiver, Iap2LinkChannel) -> Unit,
    ) {
        VirtualIap2Receiver(config).use { peer ->
            Iap2LinkChannel(peer.stream, name = "virtual-identification", role = Iap2LinkChannel.Role.INITIATOR).use { channel ->
                assertTrue(channel.awaitReady(5_000L))
                test(peer, channel)
            }
        }
    }

    private fun wireFrames(peer: VirtualIap2Receiver): List<Pair<ProtocolTranscript.Direction, Iap2Csm.Frame>> =
        peer.buildTranscript("identification").entries.filter { it.kind == "DATA" }.flatMap { entry ->
            val frame = Iap2WireCodec.parseWireStream(entry.payloadHex!!.hexToBytes()).second.single()
            frame.decodeCsm().map { entry.dir to it }
        }

    @Test
    fun livePeerSuppliesIdentityAndMfiBeforeOnlyTheRemainingEaProtocolOpens() {
        withPeer(receiver) { peer, channel ->
            val session = Iap2SenderSession(channel, log = {})
            val endpoint = session.run(timeoutMillis = 5_000L, allowIdentificationDowngrade = true)
            val wire = wireFrames(peer)
            val fromPhone = ProtocolTranscript.Direction.RX
            val fromPeer = ProtocolTranscript.Direction.TX
            assertEquals(
                listOf(
                    fromPhone to 0x1D00,
                    fromPeer to 0x1D03,
                    fromPhone to 0x1D00,
                    fromPeer to 0x1D01,
                    fromPhone to 0x1D02,
                    fromPhone to 0xAA00,
                    fromPeer to 0xAA01,
                    fromPhone to 0xAA02,
                    fromPeer to 0xAA03,
                    fromPhone to 0xAA05,
                ),
                wire.take(10).map { (direction, frame) -> direction to frame.messageId },
            )
            val opened = wire.map { it.second }.filter { it.messageId == 0xEA00 }
            assertEquals(listOf("test.second"), opened.map { frame -> Iap2Csm.parseParams(frame.body).single { it.id == 1 }.asString() })
            assertEquals(0, session.stopEaSessions("test"))
            assertTrue(wire.any { it.first == fromPeer && it.second.messageId == 0x6800 })
            assertFalse(0x6801 in peer.receivedCsmIds)
            assertEquals(setOf("com.shilapi.xcertplay", "test.second"), endpoint.receiverSignals.externalAccessoryProtocols)
            assertEquals(7000, endpoint.airPlayPort)
            assertEquals(1, peer.synSentCount)
            assertTrue(channel.isAlive)
        }
        // 相同身份下一轮正常识别时，两项 EA 都能开、关。
        withPeer(receiver.copy(identificationReplies = emptyList())) { peer, channel ->
            val session = Iap2SenderSession(channel, log = {})
            session.run(timeoutMillis = 5_000L, allowIdentificationDowngrade = true)
            assertEquals(1, peer.receivedCsmIds.count { it == 0x1D00 })
            assertEquals(2, peer.receivedCsmIds.count { it == 0xEA00 })
            assertTrue(0x6801 in peer.receivedCsmIds)
            assertEquals(2, session.stopEaSessions("test"))
        }
    }

    @Test
    fun explicitEaOpenMessageRejectionSuppressesOpensButCompletesNormalBringup() {
        val rejectOpen = Iap2Csm.Frame(0x1D03, "00060007ea00".hexToBytes())
        withPeer(receiver.copy(identificationReplies = listOf(listOf(rejectOpen)))) { peer, channel ->
            val endpoint = Iap2SenderSession(channel, log = {}).run(5_000L, allowIdentificationDowngrade = true)
            assertFalse(0xEA00 in peer.receivedCsmIds)
            assertTrue(0xAA00 in peer.receivedCsmIds && 0xAA02 in peer.receivedCsmIds)
            assertEquals(7000, endpoint.airPlayPort)
        }
    }

    @Test
    fun defaultDoesNotRestartIdentificationOnAKnownOptionalRejection() {
        withPeer(receiver) { peer, channel ->
            assertThrows(IOException::class.java) { Iap2SenderSession(channel, log = {}).run(350L) }
            assertEquals(listOf(0x1D00), peer.receivedCsmIds)
            assertTrue(channel.isAlive)
        }
    }

    @Test
    fun defaultStillUsesUnsolicitedPeerIdentityAfterRejection() {
        val info =
            (0..5).map { Iap2Csm.string(it, "identity-$it") }.reduce(ByteArray::plus) +
                Iap2Csm.u16List(6, intArrayOf(0x5703, 0x4301)) +
                Iap2Csm.u16List(7, intArrayOf(0x5702, 0x4300, 0xEA00, 0xEA01)) +
                Iap2Csm.group(10, Iap2Csm.u8(0, 2), Iap2Csm.string(1, "test.default"))
        withPeer(receiver.copy(identificationReplies = listOf(listOf(rejection, Iap2Csm.Frame(0x1D01, info))))) { peer, channel ->
            val session = Iap2SenderSession(channel, log = {})
            session.run(5_000L)
            assertEquals(listOf(0x1D00, 0x1D02, 0xAA00, 0xAA02, 0xAA05), peer.receivedCsmIds.take(5))
            assertEquals(1, peer.receivedCsmIds.count { it == 0xEA00 })
            assertEquals(1, session.stopEaSessions("test"))
        }
    }

    @Test
    fun earlyCertificateAndSignatureInSeparatePacketsCannotSatisfyLaterMfiRequests() {
        val validIdentity = (0..5).map { Iap2Csm.string(it, "identity-$it") }.reduce(ByteArray::plus)
        val earlyCertificate = Iap2Csm.Frame(0xAA01, Iap2Csm.param(0, byteArrayOf(1)))
        val earlySignature = Iap2Csm.Frame(0xAA03, Iap2Csm.param(0, byteArrayOf(2)))
        for (answersCertificate in listOf(false, true)) {
            val config =
                receiver.copy(
                    identificationReplies =
                        listOf(
                            listOf(rejection),
                            listOf(Iap2Csm.Frame(0x1D01, validIdentity), earlyCertificate, earlySignature),
                        ),
                    answerMfiCertificate = answersCertificate,
                    mfiSilentLengths = setOf(16, 20, 32),
                )
            withPeer(config) { peer, channel ->
                val session = Iap2SenderSession(channel, log = {})
                assertThrows(IOException::class.java) { session.run(1_200L, allowIdentificationDowngrade = true) }
                assertEquals(listOf(0x1D00, 0x1D00, 0x1D02, 0xAA00), peer.receivedCsmIds.take(4))
                assertEquals(answersCertificate, 0xAA02 in peer.receivedCsmIds)
                assertFalse(0xAA05 in peer.receivedCsmIds)
                val peerOnly = wireFrames(peer).filter { it.first == ProtocolTranscript.Direction.TX }.map { it.second.messageId }
                assertTrue(peerOnly.windowed(3).any { it == listOf(0x1D01, 0xAA01, 0xAA03) })
            }
        }
    }

    @Test
    fun mfiReplyHeaderSplitAcrossTheRequestBoundaryIsRejected() {
        val earlyReplies =
            listOf(
                VirtualIap2Receiver.MfiResponseTiming.EARLY_PREFIX,
                VirtualIap2Receiver.MfiResponseTiming.EARLY_PREFIX_WITH_FUTURE_ACK,
            )
        for (timing in earlyReplies) {
            withPeer(receiver.copy(mfiResponseTiming = timing)) { peer, channel ->
                val session = Iap2SenderSession(channel, log = {})
                assertThrows(IOException::class.java) { session.run(1_200L, allowIdentificationDowngrade = true) }
                assertTrue(0xAA02 in peer.receivedCsmIds)
                assertFalse(0xAA05 in peer.receivedCsmIds)
            }
        }
    }

    @Test
    fun futureAckReadBeforeChallengeCannotBeReboundAfterChallengeIsWritten() {
        withPeer(receiver.copy(mfiResponseTiming = VirtualIap2Receiver.MfiResponseTiming.RACE_EARLY_PREFIX_FUTURE_ACK)) {
                peer,
                channel,
            ->
            val challengeExtracted = CountDownLatch(1)
            val releaseChallenge = CountDownLatch(1)
            val prefixRead = CountDownLatch(1)
            val releaseSnapshot = CountDownLatch(1)
            val prefixSnapshotted = CountDownLatch(1)
            val releasePrefix = CountDownLatch(1)
            val completed = AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>()
            channel.beforeOutputHandoff = { bytes ->
                val challenge =
                    Iap2WireCodec
                        .parseWireStream(bytes)
                        .second
                        .any { frame ->
                            frame.decodeCsm().any { it.messageId == Iap2MessageIds.MFI_REQUEST_CHALLENGE }
                        }
                if (challenge) {
                    challengeExtracted.countDown()
                    releaseChallenge.await(5, TimeUnit.SECONDS)
                }
            }
            channel.beforeInboundSnapshot = { buffer, count ->
                if (count == 7 && buffer[0] == 0xFF.toByte() && buffer[1] == 0x5A.toByte()) {
                    prefixRead.countDown()
                    releaseSnapshot.await(5, TimeUnit.SECONDS)
                }
            }
            channel.beforeInboundFeed = { bytes ->
                if (bytes.size == 7 && bytes[0] == 0xFF.toByte() && bytes[1] == 0x5A.toByte()) {
                    prefixSnapshotted.countDown()
                    releasePrefix.await(5, TimeUnit.SECONDS)
                }
            }
            val sessionThread =
                Thread {
                    try {
                        Iap2SenderSession(channel, log = {}).run(5_000L, allowIdentificationDowngrade = true)
                        completed.set(true)
                    } catch (error: Throwable) {
                        failure.set(error)
                    }
                }.apply { start() }

            try {
                assertTrue(challengeExtracted.await(5, TimeUnit.SECONDS))
                assertTrue(prefixRead.await(5, TimeUnit.SECONDS))
                releaseSnapshot.countDown()
                assertTrue(prefixSnapshotted.await(5, TimeUnit.SECONDS))
                releaseChallenge.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (
                    Iap2MessageIds.MFI_REQUEST_CHALLENGE !in peer.receivedCsmIds &&
                    System.nanoTime() < deadline
                ) {
                    Thread.sleep(5)
                }
                assertTrue(Iap2MessageIds.MFI_REQUEST_CHALLENGE in peer.receivedCsmIds)
            } finally {
                releaseSnapshot.countDown()
                releaseChallenge.countDown()
                releasePrefix.countDown()
            }

            sessionThread.join(7_000L)
            assertFalse(sessionThread.isAlive)
            assertFalse(completed.get())
            assertTrue(failure.get() is IOException)
            assertFalse(0xAA05 in peer.receivedCsmIds)
        }
    }

    @Test
    fun responseReadBeforeBlockingWriteReturnsKeepsInProgressHandoff() {
        VirtualIap2Receiver(receiver).use { peer ->
            val releaseWrite = CountDownLatch(1)
            val releaseFeed = CountDownLatch(1)
            val responseSnapshotted = CountDownLatch(1)
            val identificationWrites = AtomicInteger()
            val secondIdentificationInWrite = AtomicBoolean(false)
            val outboundCsm = Iap2Csm.Parser()
            val inboundCsm = Iap2Csm.Parser()
            val stream =
                object : DuplexStream {
                    override fun read(buffer: ByteArray): Int {
                        val first = peer.stream.read(buffer)
                        if (!secondIdentificationInWrite.get() || first < 0 || first >= buffer.size) return first
                        val extra = ByteArray(buffer.size - first)
                        val second = peer.stream.read(extra)
                        if (second > 0) {
                            extra.copyInto(buffer, first, 0, second)
                            return first + second
                        }
                        return first
                    }

                    override fun write(bytes: ByteArray) {
                        val identificationCount =
                            outboundCsm.offer(bytes).count { it.messageId == Iap2MessageIds.START_IDENTIFICATION }
                        val block =
                            identificationCount > 0 &&
                                identificationWrites.addAndGet(identificationCount) >= 2
                        if (block) secondIdentificationInWrite.set(true)
                        peer.stream.write(bytes)
                        if (block) {
                            releaseWrite.await(5, TimeUnit.SECONDS)
                            secondIdentificationInWrite.set(false)
                        }
                    }

                    override fun close() = peer.stream.close()
                }
            Iap2LinkChannel(stream, name = "virtual-identification-write-race").use { channel ->
                channel.beforeInboundFeed = { bytes ->
                    val informationReceived =
                        secondIdentificationInWrite.get() &&
                            inboundCsm.offer(bytes).any {
                                it.messageId == Iap2MessageIds.IDENTIFICATION_INFORMATION
                            }
                    if (informationReceived) {
                        responseSnapshotted.countDown()
                        releaseFeed.await(5, TimeUnit.SECONDS)
                    }
                }
                val completed = AtomicBoolean(false)
                val failure = AtomicReference<Throwable?>()
                val sessionThread =
                    Thread {
                        try {
                            Iap2SenderSession(channel, log = {}).run(5_000L, allowIdentificationDowngrade = true)
                            completed.set(true)
                        } catch (error: Throwable) {
                            failure.set(error)
                        }
                    }.apply { start() }

                try {
                    val snapshotted = responseSnapshotted.await(5, TimeUnit.SECONDS)
                    assertTrue(
                        "identificationWrites=${identificationWrites.get()} " +
                            "secondInWrite=${secondIdentificationInWrite.get()} received=${peer.receivedCsmIds} " +
                            "synSent=${peer.synSentCount} channelAlive=${channel.isAlive} " +
                            "termination=${channel.terminationReason}",
                        snapshotted,
                    )
                } finally {
                    releaseWrite.countDown()
                    releaseFeed.countDown()
                }

                sessionThread.join(7_000L)
                assertFalse(sessionThread.isAlive)
                assertTrue(failure.get()?.stackTraceToString() ?: "session failed", completed.get())
                assertEquals(2, peer.receivedCsmIds.count { it == Iap2MessageIds.START_IDENTIFICATION })
            }
        }
    }

    @Test
    fun fragmentedMfiReplyCanAdvanceWhenBothPacketsConfirmTheChallenge() {
        withPeer(receiver.copy(mfiResponseTiming = VirtualIap2Receiver.MfiResponseTiming.FRAGMENTED)) { peer, channel ->
            val endpoint = Iap2SenderSession(channel, log = {}).run(5_000L, allowIdentificationDowngrade = true)
            assertEquals(7000, endpoint.airPlayPort)
            assertTrue(0xAA05 in peer.receivedCsmIds)
        }
    }

    @Test
    fun openSilentPeerAndMalformedIdentityCannotAdvancePastRetry() {
        val badIdentity = Iap2Csm.Frame(0x1D01, "0005000048".hexToBytes())
        for (second in listOf(emptyList(), listOf(badIdentity), listOf(rejection))) {
            withPeer(receiver.copy(identificationReplies = listOf(listOf(rejection), second))) { peer, channel ->
                val milestones = mutableListOf<ConnectionMilestone>()
                val session = Iap2SenderSession(channel, log = {}, onMilestone = { milestones += it })
                val timeout = if (second.isEmpty()) 1_000L else 5_000L
                assertThrows(IOException::class.java) { session.run(timeout, allowIdentificationDowngrade = true) }
                assertEquals(listOf(0x1D00, 0x1D00), peer.receivedCsmIds)
                assertEquals(listOf(ConnectionMilestone.BT_LINK), milestones)
                assertTrue(channel.isAlive)
            }
        }
    }

    @Test
    fun immediateEofCannotAdvanceOrOpenAnotherLink() {
        withPeer(receiver.copy(closeOnIdentificationRejected = true)) { peer, channel ->
            val session = Iap2SenderSession(channel, log = {})
            val started = System.nanoTime()
            assertThrows(IOException::class.java) { session.run(10_000L, allowIdentificationDowngrade = true) }
            assertTrue("EOF 应唤醒识别等待", System.nanoTime() - started < 4_000_000_000L)
            assertTrue(channel.awaitTerminated(1_000L))
            assertTrue(peer.receivedCsmIds.isNotEmpty() && peer.receivedCsmIds.all { it == 0x1D00 })
            assertEquals(1, peer.synSentCount)
        }
    }

    @Test
    fun missingCertificateAndUnansweredOrRejectedMfiChallengesCannotProduceSuccess() {
        val cases =
            listOf(
                receiver.copy(dropLinkAfterCsmId = 0xAA00),
                receiver.copy(mfiSilentLengths = setOf(16, 20, 32)),
                receiver.copy(mfiAcceptedLengths = emptySet()),
            )
        for (config in cases) {
            withPeer(config) { peer, channel ->
                val milestones = mutableListOf<ConnectionMilestone>()
                val session = Iap2SenderSession(channel, log = {}, onMilestone = { milestones += it })
                val timeout = if (config.mfiSilentLengths.isEmpty()) 5_000L else 1_000L
                assertThrows(IOException::class.java) { session.run(timeout, allowIdentificationDowngrade = true) }
                assertTrue(0x1D02 in peer.receivedCsmIds && 0xAA00 in peer.receivedCsmIds)
                assertEquals(config.dropLinkAfterCsmId == null, 0xAA02 in peer.receivedCsmIds)
                assertFalse(0xAA05 in peer.receivedCsmIds || 0x5702 in peer.receivedCsmIds)
                assertEquals(listOf(ConnectionMilestone.BT_LINK, ConnectionMilestone.IAP2_IDENTIFIED), milestones)
            }
        }
    }
}
