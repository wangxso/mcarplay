package com.mcarplay.app.replay

import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2LinkPacket
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.transport.DuplexStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * In-memory [DuplexStream] pairing a real [com.mcarplay.app.transport.Iap2LinkChannel]
 * with a programmable peer write handler. Thread-safe with explicit EOF wakeup.
 */
class InMemoryDuplexStream(
    private val onWrite: (ByteArray) -> Unit,
) : DuplexStream {
    private val rxQueue = LinkedBlockingQueue<ByteArray>()
    private var leftover: ByteArray = ByteArray(0)
    private var leftoverOffset = 0

    @Volatile
    private var closed = false

    fun feed(bytes: ByteArray) {
        if (closed || bytes.isEmpty()) return
        rxQueue.offer(bytes.copyOf())
    }

    fun feedEof() {
        closed = true
        rxQueue.offer(EOF_SENTINEL)
    }

    override fun read(buffer: ByteArray): Int {
        while (true) {
            if (leftoverOffset < leftover.size) {
                val count = minOf(buffer.size, leftover.size - leftoverOffset)
                System.arraycopy(leftover, leftoverOffset, buffer, 0, count)
                leftoverOffset += count
                return count
            }
            if (closed) {
                val queued = rxQueue.poll() ?: return -1
                if (queued === EOF_SENTINEL) return -1
                leftover = queued
                leftoverOffset = 0
                continue
            }
            val next =
                try {
                    rxQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return -1
                }
            if (next === EOF_SENTINEL) return -1
            leftover = next
            leftoverOffset = 0
        }
    }

    override fun write(bytes: ByteArray) {
        if (!closed && bytes.isNotEmpty()) {
            onWrite(bytes.copyOf())
        }
    }

    override fun close() {
        feedEof()
    }

    private companion object {
        val EOF_SENTINEL = ByteArray(0)
    }
}

/**
 * TI-3: Programmable iAP2 virtual receiver operating over wire-level FF5A / CSM frames.
 *
 * Plugs directly into a production [com.mcarplay.app.transport.Iap2LinkChannel] +
 * [com.mcarplay.app.iap2.Iap2SenderSession] via [stream] to reproduce real-world vehicle
 * behaviors in L2 tests: BMW repeated SYN retries, Audi late 0x4301, Chery MFi challenge
 * length rejection, stop-and-wait zero-retry with unacked 0x4E0E, 0x1D03 rejection,
 * sudden ignition-off EOF, and redacted transcript capture.
 */
class VirtualIap2Receiver(
    val config: Config = Config(),
) : Closeable {
    enum class MfiResponseTiming { WHOLE, FRAGMENTED, EARLY_PREFIX, EARLY_PREFIX_WITH_FUTURE_ACK, RACE_EARLY_PREFIX_FUTURE_ACK }

    enum class AckMode {
        ALL,
        NONE,
        SKIP_4E0E,
    }

    data class Config(
        val syncPayload: Iap2LinkEngine.SynchronizationPayload =
            Iap2LinkEngine.SynchronizationPayload(
                maxOutgoing = 4,
                maxLength = 65_535,
                retransmissionTimeoutMillis = 4_000,
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = 4,
                maxAcknowledgements = 3,
                sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.SESSION_CONTROL, 0, 2)),
            ),
        val initialPeerSequence: Int = 50,
        val extraSynSequences: List<Int> = emptyList(),
        val ackMode: AckMode = AckMode.ALL,
        val dropFirstTransportIdentifier: Boolean = false,
        val name: String = "VirtualHU",
        val model: String = "TestModel",
        val manufacturer: String = "TestOEM",
        val serialNumber: String = "SN-TEST-001",
        val firmwareVersion: String = "1.0.0",
        val sendIds: IntArray =
            intArrayOf(
                Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION,
                Iap2MessageIds.CARPLAY_START_SESSION,
            ),
        /** null omits identification parameter 7; an empty array declares an empty list. */
        val receiveIds: IntArray? =
            intArrayOf(
                Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION,
                Iap2MessageIds.CARPLAY_AVAILABILITY,
                Iap2MessageIds.WIRELESS_CARPLAY_UPDATE,
                Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER,
            ),
        val eaProtocols: List<Pair<Int, String>> = emptyList(),
        val sendIdentificationRejected: Boolean = false,
        val closeOnIdentificationRejected: Boolean = true,
        val mfiAcceptedLengths: Set<Int> = setOf(20, 32, 16),
        val mfiRejectedLengths: Set<Int> = emptySet(),
        val mfiSilentLengths: Set<Int> = emptySet(),
        val answerMfiCertificate: Boolean = true,
        val mfiResponseTiming: MfiResponseTiming = MfiResponseTiming.WHOLE,
        val wifiSsid: String = "VirtualCar-5G",
        val wifiPassphrase: String = "VirtualPass123",
        val wifiChannel: Int = 149,
        val wifiSecurity: Int = 2,
        val answerWifi5702: Boolean = true,
        val wifiRequiresTransportIdentifier: Boolean = false,
        val sendStartSession4301: Boolean = true,
        val airPlayPort: Int = 7000,
        val airPlayIp: String = "192.168.50.1",
        val sourceVersion: String = "320.17.7",
        val deviceIdentifier: String = "AA:BB:CC:DD:EE:FF",
        val publicKey: String = "0123456789abcdef0123456789abcdef",
        val dropLinkAfterCsmId: Int? = null,
        /** 每次收到 0x1D00 后依次发送的帧；空项表示静默，脚本用尽后恢复常规身份应答。 */
        val identificationReplies: List<List<Iap2Csm.Frame>> = emptyList(),
        val sendHidAfterAuthentication: Boolean = false,
    )

    private val lock = Any()
    private val rxStream = ByteArrayOutputStream()
    private val csmParser = Iap2Csm.Parser()
    private val startedAtMs = System.nanoTime() / 1_000_000L
    private val mfiResponse = Iap2Csm.encode(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.param(0, ByteArray(64) { (it * 3).toByte() }))

    private var peerSeq = config.initialPeerSequence
    private var lastReceivedPhoneSeq = 0
    private var handshakeStarted = false
    private var extraSynIndex = 0
    private var identificationRequests = 0
    private var controlSessionId =
        config.syncPayload.sessions
            .firstOrNull { it.kind == 0 }
            ?.id ?: Iap2LinkEngine.SESSION_CONTROL
    private var closed = false
    private var transportIdentifierDropped = false

    private val _receivedCsmIds = ArrayList<Int>()
    private val _mfiChallengeLengths = ArrayList<Int>()
    private val transcriptEntries = ArrayList<ProtocolTranscript.Entry>()

    var wirelessUpdateCount: Int = 0
        private set
    var transportIdentifierCount: Int = 0
        private set
    var synSentCount: Int = 0
        private set
    var startSessionSentCount: Int = 0
        private set

    val receivedCsmIds: List<Int>
        get() = synchronized(lock) { _receivedCsmIds.toList() }

    val mfiChallengeLengths: List<Int>
        get() = synchronized(lock) { _mfiChallengeLengths.toList() }

    val stream: InMemoryDuplexStream = InMemoryDuplexStream(::onPhoneBytes)

    /** Initiates handshake as accessory (used when phone channel runs in [Iap2LinkChannel.Role.RESPONDER]). */
    fun startHandshake() {
        synchronized(lock) {
            if (closed || handshakeStarted) return
            handshakeStarted = true
            sendSynLocked(config.initialPeerSequence, withMarker = true)
        }
    }

    /** Injects a late 0x4301 CarPlayStartSession frame while the link is active (e.g. during keep-alive). */
    fun pushLateStartSession(airPlayPort: Int = config.airPlayPort) {
        synchronized(lock) {
            if (closed) return
            sendCsmLocked(Iap2MessageIds.CARPLAY_START_SESSION, buildStartSession4301Body(airPlayPort))
            startSessionSentCount++
        }
    }

    fun buildTranscript(
        scenario: String,
        meta: Map<String, String> = emptyMap(),
    ): ProtocolTranscript =
        synchronized(lock) {
            ProtocolTranscript(
                scenario = scenario,
                transport = "iap2-virtual-receiver",
                meta = meta,
                entries = transcriptEntries.toList(),
                redacted = false,
            )
        }

    fun buildRedactedTranscript(
        scenario: String,
        meta: Map<String, String> = emptyMap(),
        knownNames: List<String> = emptyList(),
    ): ProtocolTranscript = ProtocolTranscriptRedactor(knownNames).redact(buildTranscript(scenario, meta))

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        stream.close()
    }

    private fun onPhoneBytes(bytes: ByteArray) {
        synchronized(lock) {
            if (closed) return
            rxStream.write(bytes)
            parseRxBufferLocked()
        }
    }

    private fun parseRxBufferLocked() {
        var buf = rxStream.toByteArray()
        var offset = 0
        while (offset < buf.size && !closed) {
            if (offset + Iap2LinkEngine.MARKER.size <= buf.size && matchesMarker(buf, offset)) {
                recordEntryLocked(
                    dir = ProtocolTranscript.Direction.RX,
                    kind = "MARKER",
                    fields = mapOf("count" to 1),
                    payloadHex = Iap2LinkEngine.MARKER.toHexString(),
                )
                offset += Iap2LinkEngine.MARKER.size
                if (!handshakeStarted) {
                    handshakeStarted = true
                    sendSynLocked(config.initialPeerSequence, withMarker = true)
                }
                continue
            }
            if (offset + Iap2LinkEngine.HEADER_BYTES <= buf.size &&
                (buf[offset].toInt() and 0xFF) == 0xFF &&
                (buf[offset + 1].toInt() and 0xFF) == 0x5A
            ) {
                if (!Iap2LinkPacket.verify(buf, offset, offset + Iap2LinkEngine.HEADER_BYTES)) {
                    offset += 1
                    continue
                }
                val length = ((buf[offset + 2].toInt() and 0xFF) shl 8) or (buf[offset + 3].toInt() and 0xFF)
                if (length < Iap2LinkEngine.HEADER_BYTES) {
                    offset += 1
                    continue
                }
                if (offset + length > buf.size) break
                if (length > Iap2LinkEngine.HEADER_BYTES &&
                    !Iap2LinkPacket.verify(buf, offset + Iap2LinkEngine.HEADER_BYTES, offset + length)
                ) {
                    offset += 1
                    continue
                }
                val raw = buf.copyOfRange(offset, offset + length)
                val payload =
                    if (length > Iap2LinkEngine.HEADER_BYTES) {
                        buf.copyOfRange(offset + Iap2LinkEngine.HEADER_BYTES, offset + length - 1)
                    } else {
                        null
                    }
                val frame =
                    Iap2WireFrame(
                        control = buf[offset + 4].toInt() and 0xFF,
                        sequence = buf[offset + 5].toInt() and 0xFF,
                        ack = buf[offset + 6].toInt() and 0xFF,
                        sessionId = buf[offset + 7].toInt() and 0xFF,
                        payload = payload,
                        rawBytes = raw,
                    )
                offset += length
                handlePhoneFrameLocked(frame)
                continue
            }
            // Wait if buffer ends with partial marker or partial FF5A header
            if (buf.size - offset < Iap2LinkEngine.HEADER_BYTES && (buf[offset].toInt() and 0xFF) == 0xFF) {
                break
            }
            offset += 1
        }
        rxStream.reset()
        if (offset < buf.size) {
            rxStream.write(buf, offset, buf.size - offset)
        }
    }

    private fun handlePhoneFrameLocked(frame: Iap2WireFrame) {
        recordWireFrameLocked(ProtocolTranscript.Direction.RX, frame)
        if (frame.isReset) {
            closed = true
            stream.feedEof()
            return
        }
        if (frame.isSyn) {
            lastReceivedPhoneSeq = frame.sequence
            if (!frame.isAck) {
                // Initiator channel sent pure SYN: start responder/BMW SYN exchange if not yet sent
                if (!handshakeStarted) {
                    handshakeStarted = true
                    sendSynLocked(config.initialPeerSequence, withMarker = true)
                }
            } else {
                // Phone replied SYN|ACK: either emit next extra SYN (BMW repeated retry) or send final ACK
                if (extraSynIndex < config.extraSynSequences.size) {
                    val nextSeq = config.extraSynSequences[extraSynIndex++]
                    sendSynLocked(nextSeq, withMarker = false)
                } else {
                    sendBareAckLocked()
                }
            }
            return
        }
        if (frame.isData) {
            val frames = csmParser.offer(frame.payload!!)
            val contains4E0E = frames.any { it.messageId == Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER }
            if (contains4E0E && config.dropFirstTransportIdentifier && !transportIdentifierDropped) {
                transportIdentifierDropped = true
                return // On the wire, but neither acknowledged nor delivered to the accessory.
            }
            lastReceivedPhoneSeq = frame.sequence
            val shouldAck =
                when (config.ackMode) {
                    AckMode.ALL -> true
                    AckMode.NONE -> false
                    AckMode.SKIP_4E0E -> !contains4E0E
                }
            if (shouldAck) {
                sendBareAckLocked()
            }
            frames.forEach { csm ->
                _receivedCsmIds += csm.messageId
                handlePhoneCsmLocked(csm)
                if (closed) return
            }
        }
    }

    private fun handlePhoneCsmLocked(frame: Iap2Csm.Frame) {
        if (config.dropLinkAfterCsmId == frame.messageId) {
            closed = true
            stream.feedEof()
            return
        }
        when (frame.messageId) {
            Iap2MessageIds.START_IDENTIFICATION -> {
                val replies =
                    config.identificationReplies.getOrNull(identificationRequests++)
                        ?: if (config.sendIdentificationRejected) {
                            listOf(Iap2Csm.Frame(Iap2MessageIds.IDENTIFICATION_REJECTED, ByteArray(0)))
                        } else {
                            listOf(Iap2Csm.Frame(Iap2MessageIds.IDENTIFICATION_INFORMATION, buildIdentInfoBody()))
                        }
                for (reply in replies) {
                    sendCsmLocked(reply.messageId, reply.body)
                    if (reply.messageId == Iap2MessageIds.IDENTIFICATION_REJECTED && config.closeOnIdentificationRejected) {
                        closed = true
                        stream.feedEof()
                        return
                    }
                }
            }

            Iap2MessageIds.MFI_REQUEST_CERTIFICATE -> {
                if (config.answerMfiCertificate) sendMfiCertificateLocked()
            }

            Iap2MessageIds.MFI_REQUEST_CHALLENGE -> {
                val challengeLen =
                    Iap2Csm
                        .parseParams(frame.body)
                        .firstOrNull { it.id == 0 }
                        ?.value
                        ?.size ?: 0
                _mfiChallengeLengths += challengeLen
                when {
                    challengeLen in config.mfiSilentLengths -> Unit
                    challengeLen in config.mfiRejectedLengths || challengeLen !in config.mfiAcceptedLengths ->
                        sendCsmLocked(Iap2MessageIds.MFI_AUTHENTICATION_FAILED)
                    else -> sendMfiResponseLocked()
                }
            }

            Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED -> {
                if (config.sendHidAfterAuthentication) sendCsmLocked(Iap2MessageIds.START_HID, Iap2Csm.u16(0, 0))
            }

            Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION -> {
                if (config.answerWifi5702 && (!config.wifiRequiresTransportIdentifier || transportIdentifierCount > 0)) {
                    sendCsmLocked(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION, buildWifiConfig5703Body())
                }
            }

            Iap2MessageIds.CARPLAY_AVAILABILITY -> {
                if (config.sendStartSession4301) {
                    sendCsmLocked(Iap2MessageIds.CARPLAY_START_SESSION, buildStartSession4301Body())
                    startSessionSentCount++
                }
            }

            Iap2MessageIds.WIRELESS_CARPLAY_UPDATE -> wirelessUpdateCount++
            Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER -> transportIdentifierCount++
        }
    }

    private fun sendSynLocked(
        sequence: Int,
        withMarker: Boolean,
    ) {
        peerSeq = sequence and 0xFF
        synSentCount++
        val raw = Iap2WireCodec.encodeSyn(peerSeq, config.syncPayload, withMarker = withMarker)
        if (withMarker) {
            recordEntryLocked(
                dir = ProtocolTranscript.Direction.TX,
                kind = "MARKER",
                fields = mapOf("count" to 1),
                payloadHex = Iap2LinkEngine.MARKER.toHexString(),
            )
            val frameOnly = raw.copyOfRange(Iap2LinkEngine.MARKER.size, raw.size)
            Iap2WireCodec.parseWireStream(frameOnly).second.forEach {
                recordWireFrameLocked(ProtocolTranscript.Direction.TX, it)
            }
        } else {
            Iap2WireCodec.parseWireStream(raw).second.forEach {
                recordWireFrameLocked(ProtocolTranscript.Direction.TX, it)
            }
        }
        stream.feed(raw)
    }

    private fun sendBareAckLocked() {
        val raw = Iap2WireCodec.encodeAck(ack = lastReceivedPhoneSeq, sequence = peerSeq)
        Iap2WireCodec.parseWireStream(raw).second.forEach {
            recordWireFrameLocked(ProtocolTranscript.Direction.TX, it)
        }
        stream.feed(raw)
    }

    private fun sendCsmLocked(
        messageId: Int,
        body: ByteArray = ByteArray(0),
    ) = sendControlPayloadLocked(Iap2Csm.encode(messageId, body))

    private fun sendMfiCertificateLocked() {
        val certificate = Iap2Csm.encode(Iap2MessageIds.MFI_CERTIFICATE, Iap2Csm.param(0, ByteArray(64) { it.toByte() }))
        val prefixAck =
            when (config.mfiResponseTiming) {
                MfiResponseTiming.EARLY_PREFIX -> lastReceivedPhoneSeq
                MfiResponseTiming.EARLY_PREFIX_WITH_FUTURE_ACK -> (lastReceivedPhoneSeq + 1) and 0xFF
                MfiResponseTiming.RACE_EARLY_PREFIX_FUTURE_ACK -> (lastReceivedPhoneSeq + 1) and 0xFF
                else -> null
            }
        val wire = encodeControlPayloadLocked(certificate, lastReceivedPhoneSeq)
        if (prefixAck == null) {
            stream.feed(wire)
            return
        }
        val prefixLength = if (config.mfiResponseTiming == MfiResponseTiming.RACE_EARLY_PREFIX_FUTURE_ACK) 5 else 3
        val prefix = encodeControlPayloadLocked(mfiResponse.copyOfRange(0, prefixLength), prefixAck)
        if (config.mfiResponseTiming == MfiResponseTiming.RACE_EARLY_PREFIX_FUTURE_ACK) {
            // 第 7 个原始字节包含 ACK；测试可在读到它后暂停、让 challenge 先发出，再继续解析。
            stream.feed(wire)
            stream.feed(prefix.copyOfRange(0, 7))
            stream.feed(prefix.copyOfRange(7, prefix.size))
        } else {
            // 保证证书和提前的前缀一起读入，测试前缀出现时挑战仍未发送。
            stream.feed(wire + prefix)
        }
    }

    private fun sendMfiResponseLocked() {
        when (config.mfiResponseTiming) {
            MfiResponseTiming.WHOLE -> sendControlPayloadLocked(mfiResponse)
            MfiResponseTiming.FRAGMENTED -> {
                sendControlPayloadLocked(mfiResponse.copyOfRange(0, 3))
                sendControlPayloadLocked(mfiResponse.copyOfRange(3, mfiResponse.size))
            }
            MfiResponseTiming.EARLY_PREFIX, MfiResponseTiming.EARLY_PREFIX_WITH_FUTURE_ACK ->
                sendControlPayloadLocked(mfiResponse.copyOfRange(3, mfiResponse.size))
            MfiResponseTiming.RACE_EARLY_PREFIX_FUTURE_ACK ->
                sendControlPayloadLocked(mfiResponse.copyOfRange(5, mfiResponse.size))
        }
    }

    private fun sendControlPayloadLocked(payload: ByteArray) = stream.feed(encodeControlPayloadLocked(payload, lastReceivedPhoneSeq))

    private fun encodeControlPayloadLocked(
        payload: ByteArray,
        acknowledgement: Int,
    ): ByteArray {
        peerSeq = (peerSeq + 1) and 0xFF
        val raw = Iap2WireCodec.encodeData(peerSeq, acknowledgement, controlSessionId, payload)
        Iap2WireCodec.parseWireStream(raw).second.forEach {
            recordWireFrameLocked(ProtocolTranscript.Direction.TX, it)
        }
        return raw
    }

    private fun buildIdentInfoBody(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(Iap2Csm.string(0, config.name))
        out.write(Iap2Csm.string(1, config.model))
        out.write(Iap2Csm.string(2, config.manufacturer))
        out.write(Iap2Csm.string(3, config.serialNumber))
        out.write(Iap2Csm.string(4, config.firmwareVersion))
        out.write(Iap2Csm.string(5, "1.0"))
        if (config.sendIds.isNotEmpty()) {
            out.write(Iap2Csm.u16List(6, config.sendIds))
        }
        config.receiveIds?.let { out.write(Iap2Csm.u16List(7, it)) }
        config.eaProtocols.forEachIndexed { index, (id, protocolName) ->
            out.write(Iap2Csm.group(10 + index, Iap2Csm.u8(0, id), Iap2Csm.string(1, protocolName)))
        }
        return out.toByteArray()
    }

    private fun buildWifiConfig5703Body(): ByteArray =
        Iap2Csm.string(1, config.wifiSsid) +
            Iap2Csm.string(2, config.wifiPassphrase) +
            Iap2Csm.u8(3, config.wifiSecurity) +
            Iap2Csm.u8(4, config.wifiChannel)

    private fun buildStartSession4301Body(airPlayPort: Int = config.airPlayPort): ByteArray =
        Iap2Csm.group(
            1,
            Iap2Csm.string(0, config.wifiSsid),
            Iap2Csm.string(1, config.wifiPassphrase),
            Iap2Csm.u8(2, config.wifiChannel),
            Iap2Csm.string(3, config.airPlayIp),
            Iap2Csm.u8(4, config.wifiSecurity),
        ) +
            Iap2Csm.u32(2, airPlayPort.toLong()) +
            Iap2Csm.string(3, config.deviceIdentifier) +
            Iap2Csm.string(4, config.publicKey) +
            Iap2Csm.string(5, config.sourceVersion)

    private fun recordWireFrameLocked(
        dir: ProtocolTranscript.Direction,
        frame: Iap2WireFrame,
    ) {
        val kind =
            when {
                frame.isReset -> "RST"
                frame.isSyn && frame.isAck -> "SYN_ACK"
                frame.isSyn -> "SYN"
                frame.isData -> "DATA"
                frame.isAck -> "ACK"
                else -> "FRAME"
            }
        val fields =
            linkedMapOf<String, Any>(
                "ack" to frame.ack,
                "control" to "0x%02x".format(frame.control),
                "seq" to frame.sequence,
                "sessionId" to frame.sessionId,
            )
        if (frame.isData) {
            fields["csmIds"] = frame.decodeCsm().map { "0x%04x".format(it.messageId) }
        }
        recordEntryLocked(dir, kind, fields, frame.rawBytes.toHexString())
    }

    private fun recordEntryLocked(
        dir: ProtocolTranscript.Direction,
        kind: String,
        fields: Map<String, Any>,
        payloadHex: String?,
    ) {
        val elapsed = (System.nanoTime() / 1_000_000L - startedAtMs).coerceAtLeast(0L)
        transcriptEntries +=
            ProtocolTranscript.Entry(
                tMs = elapsed,
                dir = dir,
                layer = ProtocolTranscript.Layer.IAP2_LINK,
                kind = kind,
                fields = fields,
                payloadHex = payloadHex,
            )
    }

    private fun matchesMarker(
        bytes: ByteArray,
        offset: Int,
    ): Boolean =
        bytes[offset] == Iap2LinkEngine.MARKER[0] &&
            bytes[offset + 1] == Iap2LinkEngine.MARKER[1] &&
            bytes[offset + 2] == Iap2LinkEngine.MARKER[2] &&
            bytes[offset + 3] == Iap2LinkEngine.MARKER[3] &&
            bytes[offset + 4] == Iap2LinkEngine.MARKER[4] &&
            bytes[offset + 5] == Iap2LinkEngine.MARKER[5]
}
