package com.mcarplay.app.replay

import com.mcarplay.app.airplay.VirtualIap2Link
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2LinkPacket
import com.mcarplay.app.iap2.Iap2MessageIds
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VirtualCsmReassemblyTest {
    @Test
    fun replayMaximumCsmSplitAtHeaderAndCoalescedWithNextFrame() {
        val body = ByteArray(Iap2Csm.MAX_FRAME_BYTES - Iap2Csm.HEADER_BYTES) { 0x40 }
        val maximum = Iap2Csm.encode(0x5000, body)
        val next = Iap2Csm.encode(0x4157)
        val invalidLengths = mutableListOf<Int>()
        val parser = Iap2Csm.Parser { invalidLengths += it }
        // u16 的 0（例如长度溢出）和 5 都放不下 CSM 头；下一条合法 marker 跨片。
        assertTrue(parser.offer(byteArrayOf(0x40, 0x40, 0, 0, 0x40, 0x40, 0, 5, maximum[0])).isEmpty())
        assertTrue(parser.offer(maximum.copyOfRange(1, 5)).isEmpty())
        assertEquals(
            listOf(Iap2Csm.Frame(0x5000, body), Iap2Csm.Frame(0x4157, byteArrayOf())),
            parser.offer(maximum.copyOfRange(5, maximum.size) + next),
        )
        assertEquals(listOf(0, 5), invalidLengths)
        assertThrows(IllegalArgumentException::class.java) { Iap2Csm.encode(0x5000, body + 0) }
    }

    @Test
    fun replayTinyFragmentsOfMaximumCsmProduceExactlyOneMessage() {
        val body = ByteArray(Iap2Csm.MAX_FRAME_BYTES - Iap2Csm.HEADER_BYTES) { it.toByte() }
        val frame = Iap2Csm.encode(0x6802, body)
        val parser = Iap2Csm.Parser()
        for (index in 0 until frame.lastIndex) {
            assertTrue(parser.offer(byteArrayOf(frame[index])).isEmpty())
        }
        assertEquals(listOf(Iap2Csm.Frame(0x6802, body)), parser.offer(byteArrayOf(frame.last())))
    }

    @Test
    fun exactFitUsesOnePacketWithoutPositiveProbe() {
        val expected = VirtualIap2Link.MIB3_COMMUNICATIONS_UPDATE_IDLE
        val peer = Peer(expected.size)
        val reply = peer.request(VirtualIap2Link.START_COMMUNICATIONS_UPDATES).single()
        assertEquals(expected.size + 10, reply.rawBytes.size)
        assertArrayEquals(expected, reply.payload)
    }

    @Test
    fun verifiedReceiverReassemblesOneOversizedReplyWithStopAndWait() {
        val peer = Peer(29, enableProbe = true)
        val first = peer.identifyAndSendCertificate().single()
        val second = peer.ack().single()
        assertEquals(listOf(39, 11), listOf(first.rawBytes.size, second.rawBytes.size))
        assertEquals((first.sequence + 1) and 0xFF, second.sequence)
        assertEquals(listOf(1, 1), listOf(first.sessionId, second.sessionId))
        val payloads = listOf(first, second).map { Iap2LinkPacket.decode(it.rawBytes)!!.payload }
        val parser = Iap2Csm.Parser()
        assertTrue(parser.offer(payloads[0]).isEmpty())
        val challenge = parser.offer(payloads[1]).single()
        assertEquals(Iap2MessageIds.MFI_REQUEST_CHALLENGE, challenge.messageId)
        assertEquals(
            20,
            Iap2Csm
                .parseParams(challenge.body)
                .single()
                .value.size,
        )
        assertTrue(peer.logs.none { "已确认出向 CSM 重组" in it })
        val subscription = Iap2Csm.encode(VirtualIap2Link.START_CALL_STATE_UPDATES)
        assertTrue(peer.send(subscription, ackSequence = first.sequence).isEmpty())
        val response = Iap2Csm.encode(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.u8(0, 1))
        assertTrue(peer.send(response.copyOfRange(0, 3)).isEmpty())
        val authSuccess = peer.send(response.copyOfRange(3, response.size)).single()
        assertEquals(Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED, authSuccess.decodeCsm().single().messageId)
        val repliesAfterProbe = peer.drainReplies(peer.ack()).flatMap { parser.offer(it.payload!!) }
        assertEquals(VirtualIap2Link.CALL_STATE_UPDATE, repliesAfterProbe.last().messageId)
        assertTrue(peer.logs.any { "已确认出向 CSM 重组" in it })

        val reply = peer.drainReplies(peer.request(VirtualIap2Link.START_COMMUNICATIONS_UPDATES))
        assertEquals(listOf(39, 39, 39, 23), reply.map { it.rawBytes.size })
        val reassembled = reply.flatMap { parser.offer(Iap2LinkPacket.decode(it.rawBytes)!!.payload) }.single()
        assertArrayEquals(VirtualIap2Link.MIB3_COMMUNICATIONS_UPDATE_IDLE, Iap2Csm.encode(reassembled.messageId, reassembled.body))

        val list = peer.drainReplies(peer.request(VirtualIap2Link.START_LIST_UPDATES))
        val listUpdate = list.flatMap { parser.offer(it.payload!!) }.single()
        val body = Iap2Csm.u8(0, 0) + Iap2Csm.u16(2, 0) + Iap2Csm.u8(5, 0) + Iap2Csm.u16(7, 0)
        assertEquals(Iap2Csm.Frame(VirtualIap2Link.LIST_UPDATE, body), listUpdate)
    }

    @Test
    fun unconfirmedReceiverCanSendFragmentsAndStillGetFollowingSingleFrameReply() {
        val peer = Peer(80)
        val request = Iap2Csm.encode(VirtualIap2Link.START_COMMUNICATIONS_UPDATES)
        assertTrue(peer.send(request.copyOfRange(0, 3)).isEmpty())
        assertTrue(peer.send(request.copyOfRange(3, request.size)).isEmpty())
        val next = peer.send(Iap2Csm.encode(VirtualIap2Link.START_CALL_STATE_UPDATES)).single()
        assertEquals(VirtualIap2Link.CALL_STATE_UPDATE, next.decodeCsm().single().messageId)
        assertTrue(peer.logs.any { "100B" in it && "80B" in it })
    }

    @Test
    fun skippingOversizedNowPlayingLogsTheFailureAndPreservesTheLink() {
        val peer = Peer(80)
        assertTrue(peer.request(Iap2MessageIds.START_NOW_PLAYING_UPDATES).isEmpty())
        assertTrue(peer.logs.any { "raw ok=false" in it })
        assertFalse(peer.logs.any { "0x5000 → 0x5001" in it })
        assertEquals(
            VirtualIap2Link.CALL_STATE_UPDATE,
            peer
                .request(VirtualIap2Link.START_CALL_STATE_UPDATES)
                .single()
                .decodeCsm()
                .single()
                .messageId,
        )
    }

    @Test
    fun defaultDoesNotProbeAndUsesBoundedSingleFrameChallenge() {
        val peer = Peer(29)
        val challenge =
            peer
                .identifyAndSendCertificate()
                .single()
                .decodeCsm()
                .single()
        assertEquals(Iap2MessageIds.MFI_REQUEST_CHALLENGE, challenge.messageId)
        assertEquals(
            16,
            Iap2Csm
                .parseParams(challenge.body)
                .single()
                .value.size,
        )
        assertTrue(peer.logs.any { "改用单帧挑战" in it })
        assertFalse(peer.logs.any { "试探出向 CSM 重组" in it })
    }

    @Test
    fun asynchronousControlPostUsesSingleFrameChallengeWithoutProbing() {
        val peer = Peer(29, enableProbe = true, synchronousControlIapOutput = false)
        val challenge =
            peer
                .identifyAndSendCertificate()
                .single()
                .decodeCsm()
                .single()
        assertEquals(Iap2MessageIds.MFI_REQUEST_CHALLENGE, challenge.messageId)
        assertEquals(
            16,
            Iap2Csm
                .parseParams(challenge.body)
                .single()
                .value.size,
        )
        assertTrue(peer.logs.any { "改用单帧挑战" in it })
        assertFalse(peer.logs.any { "试探出向 CSM 重组" in it })
    }

    @Test
    fun asynchronousControlPostSkipsLaterChallengeThatCannotFitOnePacket() {
        val peer = Peer(35, enableProbe = true, synchronousControlIapOutput = false)
        val first =
            peer
                .identifyAndSendCertificate()
                .single()
                .decodeCsm()
                .single()
        assertEquals(
            20,
            Iap2Csm
                .parseParams(first.body)
                .single()
                .value.size,
        )

        assertTrue(peer.ack().isEmpty())
        val fallbackFrames =
            peer
                .advance(6_001)
        assertTrue(peer.logs.joinToString("\n"), fallbackFrames.isNotEmpty())
        val fallback = fallbackFrames.single().decodeCsm().single()
        assertEquals(Iap2MessageIds.MFI_REQUEST_CHALLENGE, fallback.messageId)
        assertEquals(
            16,
            Iap2Csm
                .parseParams(fallback.body)
                .single()
                .value.size,
        )
        assertFalse(peer.logs.any { "试探出向 CSM 重组" in it })
    }

    @Test
    fun ackOnlyReceiverFallsBackToACompleteSinglePacketChallenge() {
        val peer = Peer(29, enableProbe = true)
        assertEquals(
            29,
            peer
                .identifyAndSendCertificate()
                .single()
                .payload!!
                .size,
        )
        assertEquals(
            1,
            peer
                .ack()
                .single()
                .payload!!
                .size,
        )
        assertTrue(peer.ack().isEmpty())
        assertTrue(peer.request(Iap2MessageIds.MFI_RESPONSE).isEmpty())
        assertTrue(peer.request(VirtualIap2Link.START_COMMUNICATIONS_UPDATES).isEmpty())
        val fallback =
            peer
                .advance(6_001)
                .single()
                .decodeCsm()
                .single()
        assertEquals(Iap2MessageIds.MFI_REQUEST_CHALLENGE, fallback.messageId)
        assertEquals(
            16,
            Iap2Csm
                .parseParams(fallback.body)
                .single()
                .value.size,
        )
        assertTrue(peer.logs.any { "改用单帧挑战" in it })
        assertFalse(peer.logs.any { "已确认出向 CSM 重组" in it })
        assertTrue(peer.ack().isEmpty())
        assertTrue(peer.advance(3_001).isEmpty())
        assertTrue(peer.logs.any { "单帧后备挑战已耗尽" in it })
    }

    @Test
    fun lostTailAndEarlyApplicationResponseDoNotConfirmOrAppendAnotherCsm() {
        val peer = Peer(29, enableProbe = true)
        assertEquals(
            29,
            peer
                .identifyAndSendCertificate()
                .single()
                .payload!!
                .size,
        )
        // The application response arrives with the ACK that releases the final fragment.
        val tail = peer.request(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.u8(0, 1)).single()
        assertEquals(1, tail.payload!!.size)
        assertTrue(peer.advance(6_001).isEmpty())
        assertTrue(peer.logs.any { "链路未确认末片" in it })
        assertFalse(peer.logs.any { "已确认出向 CSM 重组" in it })
    }

    @Test
    fun unrelatedCsmWaitsUntilProbeTailIsAcknowledged() {
        val peer = Peer(29, enableProbe = true, maxOutgoing = 4)
        val probe = peer.identifyAndSendCertificate()
        assertEquals(listOf(29, 1), probe.map { it.payload!!.size })

        // The receiver leaves the tail unacknowledged and sends an unrelated CSM while the head is partial.
        val acknowledgementsBefore = peer.linkAcknowledgements
        val subscription = Iap2Csm.encode(VirtualIap2Link.START_CALL_STATE_UPDATES)
        assertTrue(peer.send(subscription, ackSequence = probe.first().sequence).isEmpty())
        assertEquals(acknowledgementsBefore + 1, peer.linkAcknowledgements)

        assertTrue(peer.advance(6_001).isEmpty())
        assertTrue(peer.logs.any { "链路未确认末片" in it })
        assertEquals(0, peer.authenticated)
        assertEquals(0, peer.controlSessionCompleted)
    }

    @Test
    fun zeroRetryBurstDoesNotTreatTheLocalWatermarkAsAPeerAck() {
        val peer = Peer(29, enableProbe = true, maxOutgoing = 4, maxRetransmissions = 0)
        val probe = peer.identifyAndSendCertificate()
        assertEquals(listOf(29, 1), probe.map { it.payload!!.size })
        val headSequence = probe.first().sequence
        assertTrue(peer.ack(headSequence).isEmpty())
        val linkAcks = peer.linkAcknowledgements
        val subscription = Iap2Csm.encode(VirtualIap2Link.START_CALL_STATE_UPDATES)
        assertTrue(peer.send(subscription, ackSequence = headSequence).isEmpty())
        assertEquals(linkAcks + 1, peer.linkAcknowledgements)
        val response = Iap2Csm.encode(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.u8(0, 1))
        assertTrue(peer.send(response, ackSequence = headSequence).isEmpty())
        assertTrue(peer.advance(6_001).isEmpty())
        assertTrue(peer.logs.any { "链路未确认末片" in it })
        assertEquals(0, peer.authenticated)
        assertEquals(0, peer.controlSessionCompleted)
    }

    @Test
    fun coalescedTailAckCannotTurnAnEarlierSignatureIntoProbeConfirmation() {
        val peer = Peer(29, enableProbe = true, maxOutgoing = 4, maxRetransmissions = 0)
        val probe = peer.identifyAndSendCertificate()
        val signature = Iap2Csm.encode(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.u8(0, 1))
        assertTrue(peer.send(signature, ackSequence = probe.first().sequence, acknowledgeAfter = probe.last().sequence).isEmpty())
        val fallback =
            peer
                .advance(6_001)
                .single()
                .decodeCsm()
                .single()
        assertEquals(Iap2MessageIds.MFI_REQUEST_CHALLENGE, fallback.messageId)
        assertFalse(peer.logs.any { "已确认出向 CSM 重组" in it })
    }

    @Test
    fun applicationResponseMustStartAfterThePeerAcknowledgesTheProbeTail() {
        val peer = Peer(29, enableProbe = true, maxOutgoing = 4, maxRetransmissions = 0)
        val probe = peer.identifyAndSendCertificate()
        val response = Iap2Csm.encode(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.u8(0, 1))
        assertTrue(peer.send(response.copyOfRange(0, 3), ackSequence = probe.first().sequence).isEmpty())
        assertTrue(peer.send(response.copyOfRange(3, response.size), ackSequence = probe.last().sequence).isEmpty())
        val fallback =
            peer
                .advance(6_001)
                .single()
                .decodeCsm()
                .single()
        assertEquals(Iap2MessageIds.MFI_REQUEST_CHALLENGE, fallback.messageId)
        assertFalse(peer.logs.any { "已确认出向 CSM 重组" in it })
    }

    @Test
    fun prefixAckCannotConfirmATailBufferedDuringTheSameRead() {
        val peer = Peer(29, enableProbe = true)
        val head = peer.identifyAndSendCertificate().single()
        val response = Iap2Csm.encode(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.u8(0, 1))
        val tailSequence = (head.sequence + 1) and 0xFF
        val tail = peer.send(response.copyOfRange(0, 3), ackSequence = tailSequence, acknowledgeBefore = head.sequence).single()
        assertEquals(tailSequence, tail.sequence)
        assertTrue(peer.send(response.copyOfRange(3, response.size)).isEmpty())
        val fallback =
            peer
                .advance(6_001)
                .single()
                .decodeCsm()
                .single()
        assertEquals(Iap2MessageIds.MFI_REQUEST_CHALLENGE, fallback.messageId)
        assertFalse(peer.logs.any { "已确认出向 CSM 重组" in it })
    }

    @Test
    fun earlyFutureAckCannotBeReboundAfterConcurrentTailSend() {
        val peer = Peer(29, enableProbe = true)
        val head = peer.identifyAndSendCertificate().single()
        val tailSequence = (head.sequence + 1) and 0xFF
        val response = Iap2Csm.encode(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.u8(0, 1))
        val responseRead = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()

        peer.beforeInboundFeed { bytes ->
            val payload =
                Iap2WireCodec
                    .parseWireStream(bytes)
                    .second
                    .singleOrNull()
                    ?.payload
            if (payload?.contentEquals(response) == true) {
                responseRead.countDown()
                releaseResponse.await(5, TimeUnit.SECONDS)
            }
        }
        val responseThread =
            Thread {
                try {
                    peer.send(response, ackSequence = tailSequence)
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }.apply { start() }

        try {
            assertTrue(responseRead.await(5, TimeUnit.SECONDS))
            val tail = peer.ack(head.sequence).single()
            assertEquals(1, tail.payload!!.size)
            assertTrue(tail.isData)
            val sentBeforeResponseResumes = peer.sentFrames().size
            releaseResponse.countDown()
            responseThread.join(5_000)
            assertFalse(responseThread.isAlive)
            failure.get()?.let { throw AssertionError("early response processing failed", it) }
            assertTrue(peer.sentFrames().drop(sentBeforeResponseResumes).none { it.isData })
        } finally {
            releaseResponse.countDown()
        }

        assertTrue(peer.advance(6_001).isEmpty())
        assertEquals(0, peer.authenticated)
        assertEquals(0, peer.controlSessionCompleted)
        assertFalse(peer.logs.any { "已确认出向 CSM 重组" in it })
    }

    @Test
    fun singlePacketFallbackDoesNotReportCompletionWhenRequiredBurstCannotFit() {
        val peer = Peer(29, enableProbe = true)
        peer.drainReplies(peer.identifyAndSendCertificate())
        val fallback =
            peer
                .request(Iap2MessageIds.MFI_AUTHENTICATION_FAILED)
                .single()
                .decodeCsm()
                .single()
        assertEquals(Iap2MessageIds.MFI_REQUEST_CHALLENGE, fallback.messageId)
        assertEquals(
            16,
            Iap2Csm
                .parseParams(fallback.body)
                .single()
                .value.size,
        )
        assertTrue(peer.request(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.u8(0, 1)).isEmpty())
        assertTrue(peer.logs.any { "必要的 0x4e0c 仍超过载荷上限" in it })
        assertEquals(0, peer.authenticated)
        assertEquals(0, peer.controlSessionCompleted)
    }

    @Test
    fun maximumInboundCsmIsDispatchedOnceAndDoesNotConsumeTheNextRequest() {
        val peer = Peer(65_525)
        val request = Iap2Csm.encode(VirtualIap2Link.START_CALL_STATE_UPDATES, Iap2Csm.param(0, ByteArray(65_525)))
        assertEquals(Iap2Csm.MAX_FRAME_BYTES, request.size)
        assertTrue(peer.send(request.copyOfRange(0, 65_525)).isEmpty())
        val next = Iap2Csm.encode(VirtualIap2Link.START_LIST_UPDATES)
        val firstReply = peer.send(request.copyOfRange(65_525, request.size) + next).single()
        assertEquals(VirtualIap2Link.CALL_STATE_UPDATE, firstReply.decodeCsm().single().messageId)
        assertEquals(
            VirtualIap2Link.LIST_UPDATE,
            peer
                .ack()
                .single()
                .decodeCsm()
                .single()
                .messageId,
        )
        assertTrue(peer.ack().isEmpty())
    }

    /** L2 车机按真实 FF5A 交换 SYN/ACK、控制分片和订阅，无硬件或私有录制依赖。 */
    private class Peer(
        limit: Int,
        enableProbe: Boolean = false,
        synchronousControlIapOutput: Boolean = true,
        maxOutgoing: Int = 1,
        maxRetransmissions: Int = 4,
    ) {
        val logs = mutableListOf<String>()
        var authenticated = 0
            private set
        var controlSessionCompleted = 0
            private set

        private val frames = mutableListOf<Iap2WireFrame>()
        val linkAcknowledgements: Int
            get() = frames.count { it.control == Iap2LinkPacket.CTRL_ACK && it.payload == null }

        private var sequence = 20
        private var clock = 0L
        private val link =
            VirtualIap2Link(
                log = { logs += it },
                sendEventIap = { error("expected control channel") },
                sendControlIap = { frames += Iap2WireCodec.parseWireStream(it).second },
                tunnelWriter = { null },
                alive = { false },
                nowMillis = { clock },
                controlIapOutputIsSynchronous = synchronousControlIapOutput,
            )

        init {
            link.probeOversizedCsm = enableProbe
            link.onAuthenticationComplete = { authenticated++ }
            link.onControlSessionComplete = { controlSessionCompleted++ }
            link.armMib3()
            val sync =
                Iap2LinkEngine.SynchronizationPayload(
                    maxOutgoing = maxOutgoing,
                    maxLength = limit + Iap2LinkPacket.HEADER_BYTES + Iap2LinkPacket.CHECKSUM_BYTES,
                    retransmissionTimeoutMillis = 4_000,
                    acknowledgementTimeoutMillis = 500,
                    maxRetransmissions = maxRetransmissions,
                    maxAcknowledgements = 1,
                    sessions = listOf(Iap2LinkEngine.SessionDescriptor(1, 0, 2)),
                )
            link.onCarBytes(Iap2WireCodec.encodeSyn(sequence, sync))
            val echo = frames.single { it.isSyn && it.isAck }
            link.onCarBytes(Iap2WireCodec.encodeAck(echo.sequence, sequence))
            assertEquals(
                Iap2MessageIds.START_IDENTIFICATION,
                frames
                    .single { it.isData }
                    .decodeCsm()
                    .single()
                    .messageId,
            )
        }

        fun identifyAndSendCertificate(): List<Iap2WireFrame> {
            val replies = drainReplies(request(Iap2MessageIds.IDENTIFICATION_INFORMATION))
            assertEquals(
                listOf(Iap2MessageIds.IDENTIFICATION_ACCEPTED, Iap2MessageIds.MFI_REQUEST_CERTIFICATE),
                replies.map { it.decodeCsm().single().messageId },
            )
            return request(Iap2MessageIds.MFI_CERTIFICATE, Iap2Csm.u8(0, 1))
        }

        fun beforeInboundFeed(hook: ((ByteArray) -> Unit)?) {
            link.beforeInboundFeed = hook
        }

        fun sentFrames(): List<Iap2WireFrame> = frames.toList()

        fun request(
            id: Int,
            body: ByteArray = byteArrayOf(),
        ): List<Iap2WireFrame> = send(Iap2Csm.encode(id, body))

        fun advance(millis: Long): List<Iap2WireFrame> {
            clock += millis
            return exchange(byteArrayOf())
        }

        fun drainReplies(first: List<Iap2WireFrame>): List<Iap2WireFrame> {
            val replies = first.toMutableList()
            repeat(20) {
                val next = ack()
                if (next.isEmpty()) return replies
                replies += next
            }
            error("phone kept sending after the receiver ACK")
        }

        fun send(
            payload: ByteArray,
            ackSequence: Int = frames.last { it.isData }.sequence,
            acknowledgeAfter: Int? = null,
            acknowledgeBefore: Int? = null,
        ): List<Iap2WireFrame> {
            sequence = (sequence + 1) and 0xFF
            val data = Iap2WireCodec.encodeData(sequence, ackSequence, 1, payload)
            val before = acknowledgeBefore?.let { Iap2WireCodec.encodeAck(it, sequence) } ?: byteArrayOf()
            val after = acknowledgeAfter?.let { Iap2WireCodec.encodeAck(it, sequence) } ?: byteArrayOf()
            return exchange(before + data + after)
        }

        fun ack(ackSequence: Int = frames.last { it.isData }.sequence): List<Iap2WireFrame> =
            exchange(Iap2WireCodec.encodeAck(ackSequence, sequence))

        private fun exchange(wire: ByteArray): List<Iap2WireFrame> {
            val before = frames.size
            link.onCarBytes(wire)
            return frames.drop(before).filter { it.isData }
        }
    }
}
