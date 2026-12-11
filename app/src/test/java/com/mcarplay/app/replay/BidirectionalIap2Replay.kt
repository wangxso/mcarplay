package com.mcarplay.app.replay

import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2LinkPacket
import java.io.ByteArrayOutputStream
import java.util.PriorityQueue

data class Iap2WireFrame(
    val control: Int,
    val sequence: Int,
    val ack: Int,
    val sessionId: Int,
    val payload: ByteArray?,
    val rawBytes: ByteArray,
) {
    val isSyn: Boolean get() = (control and Iap2LinkPacket.CTRL_SYN) != 0
    val isAck: Boolean get() = (control and Iap2LinkPacket.CTRL_ACK) != 0
    val isReset: Boolean get() = (control and Iap2LinkPacket.CTRL_RST) != 0
    val isData: Boolean get() = payload != null && isAck && !isSyn && (control and Iap2LinkPacket.CTRL_EAK) == 0

    fun decodeCsm(): List<Iap2Csm.Frame> = payload?.let { Iap2Csm.Parser().offer(it) }.orEmpty()

    fun decodeSync(): Iap2LinkEngine.SynchronizationPayload? =
        if (isSyn && payload != null) Iap2LinkEngine.SynchronizationPayload.decode(payload) else null

    override fun equals(other: Any?): Boolean =
        other is Iap2WireFrame &&
            other.control == control &&
            other.sequence == sequence &&
            other.ack == ack &&
            other.sessionId == sessionId &&
            (other.payload?.contentEquals(payload) ?: (payload == null)) &&
            other.rawBytes.contentEquals(rawBytes)

    override fun hashCode(): Int = control * 31 + sequence * 961 + ack * 31 + sessionId + (payload?.contentHashCode() ?: 0)
}

object Iap2WireCodec {
    fun encodeFrame(
        control: Int,
        sequence: Int,
        ack: Int,
        sessionId: Int,
        payload: ByteArray? = null,
        corruptPayloadChecksum: Boolean = false,
    ): ByteArray {
        val length =
            if (payload != null) {
                Iap2LinkEngine.HEADER_BYTES + payload.size + 1
            } else {
                Iap2LinkEngine.HEADER_BYTES
            }
        val frame = ByteArray(length)
        frame[0] = 0xFF.toByte()
        frame[1] = 0x5A
        frame[2] = (length ushr 8).toByte()
        frame[3] = length.toByte()
        frame[4] = control.toByte()
        frame[5] = sequence.toByte()
        frame[6] = ack.toByte()
        frame[7] = sessionId.toByte()
        frame[8] = Iap2LinkPacket.checksum(frame, 0, 8).toByte()
        if (payload != null) {
            payload.copyInto(frame, Iap2LinkEngine.HEADER_BYTES)
            val csum = Iap2LinkPacket.checksum(frame, Iap2LinkEngine.HEADER_BYTES, frame.size - 1)
            frame[frame.size - 1] = (if (corruptPayloadChecksum) csum xor 0x01 else csum).toByte()
        }
        return frame
    }

    fun encodeSyn(
        sequence: Int,
        payload: Iap2LinkEngine.SynchronizationPayload,
        withMarker: Boolean = false,
    ): ByteArray {
        val syn = encodeFrame(Iap2LinkPacket.CTRL_SYN, sequence, 0, 0, payload.encode())
        return if (withMarker) Iap2LinkEngine.MARKER + syn else syn
    }

    fun encodeSynAck(
        sequence: Int,
        ack: Int,
        payload: Iap2LinkEngine.SynchronizationPayload,
    ): ByteArray =
        encodeFrame(
            Iap2LinkPacket.CTRL_SYN or Iap2LinkPacket.CTRL_ACK,
            sequence,
            ack,
            0,
            payload.encode(),
        )

    fun encodeAck(
        ack: Int,
        sequence: Int = 0,
    ): ByteArray = encodeFrame(Iap2LinkPacket.CTRL_ACK, sequence, ack, 0, null)

    fun encodeData(
        sequence: Int,
        ack: Int,
        sessionId: Int,
        payload: ByteArray,
    ): ByteArray = encodeFrame(Iap2LinkPacket.CTRL_ACK, sequence, ack, sessionId, payload)

    fun encodeReset(
        sequence: Int = 0,
        ack: Int = 0,
    ): ByteArray = encodeFrame(Iap2LinkPacket.CTRL_RST, sequence, ack, 0, null)

    fun parseWireStream(bytes: ByteArray): Pair<Int, List<Iap2WireFrame>> {
        var markers = 0
        val frames = ArrayList<Iap2WireFrame>()
        var offset = 0
        while (offset < bytes.size) {
            if (offset + Iap2LinkEngine.MARKER.size <= bytes.size && matchesMarker(bytes, offset)) {
                markers++
                offset += Iap2LinkEngine.MARKER.size
                continue
            }
            if (offset + Iap2LinkEngine.HEADER_BYTES <= bytes.size &&
                (bytes[offset].toInt() and 0xFF) == 0xFF &&
                (bytes[offset + 1].toInt() and 0xFF) == 0x5A &&
                Iap2LinkPacket.verify(bytes, offset, offset + Iap2LinkEngine.HEADER_BYTES)
            ) {
                val frameLength =
                    ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)
                if (frameLength >= Iap2LinkEngine.HEADER_BYTES && offset + frameLength <= bytes.size) {
                    val payload =
                        if (frameLength > Iap2LinkEngine.HEADER_BYTES) {
                            bytes.copyOfRange(offset + Iap2LinkEngine.HEADER_BYTES, offset + frameLength - 1)
                        } else {
                            null
                        }
                    frames +=
                        Iap2WireFrame(
                            control = bytes[offset + 4].toInt() and 0xFF,
                            sequence = bytes[offset + 5].toInt() and 0xFF,
                            ack = bytes[offset + 6].toInt() and 0xFF,
                            sessionId = bytes[offset + 7].toInt() and 0xFF,
                            payload = payload,
                            rawBytes = bytes.copyOfRange(offset, offset + frameLength),
                        )
                    offset += frameLength
                    continue
                }
            }
            offset += 1
        }
        return markers to frames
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

sealed class PeerAction {
    class SendBytes(
        val bytes: ByteArray,
        val delayMs: Long = 0L,
        val chunkSize: Int? = null,
        val chunkIntervalMs: Long = 0L,
    ) : PeerAction()

    class SendAck(
        val ackSequence: Int,
        val delayMs: Long = 0L,
        val peerSequence: Int = 0,
    ) : PeerAction()

    class SendSyn(
        val peerSequence: Int,
        val sync: Iap2LinkEngine.SynchronizationPayload,
        val withMarker: Boolean = false,
        val delayMs: Long = 0L,
    ) : PeerAction()

    class SendSynAck(
        val peerSequence: Int,
        val ackSequence: Int,
        val sync: Iap2LinkEngine.SynchronizationPayload,
        val delayMs: Long = 0L,
    ) : PeerAction()

    class SendData(
        val peerSequence: Int,
        val ackSequence: Int,
        val sessionId: Int,
        val payload: ByteArray,
        val delayMs: Long = 0L,
    ) : PeerAction()

    class Reset(
        val peerSequence: Int = 0,
        val ackSequence: Int = 0,
        val delayMs: Long = 0L,
    ) : PeerAction()

    class Eof(
        val delayMs: Long = 0L,
    ) : PeerAction()

    class Drop(
        val reason: String = "dropped",
    ) : PeerAction()
}

data class TimedWireFrame(
    val tMs: Long,
    val frame: Iap2WireFrame,
)

/**
 * Deterministic virtual-clock bidirectional iAP2 protocol replay engine (TI-2).
 *
 * Drives a real [Iap2LinkEngine] without threads or sleeps, evaluates programmable peer
 * responses and fault injections ([PeerAction]), and records a chronological
 * [ProtocolTranscript] suitable for redaction and golden regression assertions.
 */
class BidirectionalIap2Replay(
    val engine: Iap2LinkEngine = Iap2LinkEngine(),
    private val transport: String = "iap2-rfcomm",
) {
    private data class ScheduledDelivery(
        val deliverAtMs: Long,
        val order: Long,
        val kind: String,
        val bytes: ByteArray? = null,
        val isEof: Boolean = false,
    ) : Comparable<ScheduledDelivery> {
        override fun compareTo(other: ScheduledDelivery): Int = compareValuesBy(this, other, { it.deliverAtMs }, { it.order })
    }

    var nowMillis: Long = 0L
        private set

    var onPhoneFrame: (TimedWireFrame) -> List<PeerAction> = { emptyList() }
    var onPhoneMarker: (Long) -> List<PeerAction> = { emptyList() }

    private val scheduled = PriorityQueue<ScheduledDelivery>()
    private var nextOrder = 0L
    private var lastState = engine.state

    val txFrames = ArrayList<TimedWireFrame>()
    val rxControls = ArrayList<ByteArray>()
    val transcriptEntries = ArrayList<ProtocolTranscript.Entry>()
    var deadReason: String? = null

    var restartReason: String? = null
        private set
    var deadSeen: Boolean = false
        private set

    val txControlFrames: List<TimedWireFrame>
        get() = txFrames.filter { it.frame.isData }

    fun startInitiator() {
        engine.start(nowMillis)
        flushEngine()
    }

    fun startBluetoothResponder() {
        engine.startBluetoothResponder()
        flushEngine()
    }

    fun enterNegotiating() {
        engine.enterNegotiating()
        flushEngine()
    }

    fun initiate() {
        engine.initiate(nowMillis)
        flushEngine()
    }

    fun sendControl(
        bytes: ByteArray,
        awaitAck: Boolean = true,
        holdStopAndWaitSlot: Boolean = false,
    ): Boolean {
        val accepted = engine.sendControl(bytes, nowMillis, awaitAck, holdStopAndWaitSlot)
        flushEngine()
        return accepted
    }

    fun schedulePeerAction(
        atMs: Long,
        action: PeerAction,
    ) {
        require(atMs >= nowMillis) { "Cannot schedule peer action in the past: atMs=$atMs < nowMillis=$nowMillis" }
        enqueueAction(atMs, action)
    }

    fun advanceBy(deltaMs: Long) {
        require(deltaMs >= 0L) { "deltaMs must be non-negative: $deltaMs" }
        advanceTo(nowMillis + deltaMs)
    }

    fun advanceTo(targetMs: Long) {
        require(targetMs >= nowMillis) { "Cannot rewind virtual clock: targetMs=$targetMs < nowMillis=$nowMillis" }
        var steps = 0
        while (steps++ < MAX_VIRTUAL_CLOCK_STEPS) {
            val nextScheduledMs = scheduled.peek()?.deliverAtMs
            val nextEngineMs = engine.nextDeadlineMillis()?.coerceAtLeast(nowMillis)
            val nextEventMs =
                listOfNotNull(nextScheduledMs, nextEngineMs)
                    .filter { it <= targetMs }
                    .minOrNull() ?: break
            if (nextEventMs > nowMillis) {
                nowMillis = nextEventMs
            }
            if (nextScheduledMs != null && nextScheduledMs <= nowMillis) {
                val item = scheduled.poll()!!
                deliverToEngine(item)
                flushEngine()
            } else {
                engine.advanceTime(nowMillis)
                flushEngine()
            }
        }
        check(steps < MAX_VIRTUAL_CLOCK_STEPS) { "Virtual clock exceeded $MAX_VIRTUAL_CLOCK_STEPS steps" }
        nowMillis = maxOf(nowMillis, targetMs)
    }

    fun retransmittedDataSequences(): List<Int> {
        val seen = HashSet<Int>()
        val retransmitted = ArrayList<Int>()
        txControlFrames.forEach { timed ->
            if (!seen.add(timed.frame.sequence)) {
                retransmitted += timed.frame.sequence
            }
        }
        return retransmitted
    }

    fun buildTranscript(
        scenario: String,
        meta: Map<String, String> = emptyMap(),
    ): ProtocolTranscript =
        ProtocolTranscript(
            scenario = scenario,
            transport = transport,
            meta = meta,
            entries = transcriptEntries.toList(),
            redacted = false,
        )

    fun buildRedactedTranscript(
        scenario: String,
        meta: Map<String, String> = emptyMap(),
        knownNames: List<String> = emptyList(),
    ): ProtocolTranscript = ProtocolTranscriptRedactor(knownNames).redact(buildTranscript(scenario, meta))

    private fun deliverToEngine(item: ScheduledDelivery) {
        if (item.isEof) {
            transcriptEntries +=
                ProtocolTranscript.Entry(
                    tMs = nowMillis,
                    dir = ProtocolTranscript.Direction.EVENT,
                    layer = ProtocolTranscript.Layer.IAP2_LINK,
                    kind = "FAULT",
                    fields = mapOf("fault" to "EOF"),
                )
            engine.feedEof()
            return
        }
        val bytes = item.bytes ?: return
        val (markers, frames) = Iap2WireCodec.parseWireStream(bytes)
        if (markers > 0) {
            transcriptEntries +=
                ProtocolTranscript.Entry(
                    tMs = nowMillis,
                    dir = ProtocolTranscript.Direction.RX,
                    layer = ProtocolTranscript.Layer.IAP2_LINK,
                    kind = "MARKER",
                    fields = mapOf("count" to markers),
                    payloadHex = repeatBytes(Iap2LinkEngine.MARKER, markers).toHexString(),
                )
        }
        if (frames.isNotEmpty()) {
            frames.forEach { frame -> recordWireEntry(ProtocolTranscript.Direction.RX, frame) }
        } else if (markers == 0) {
            transcriptEntries +=
                ProtocolTranscript.Entry(
                    tMs = nowMillis,
                    dir = ProtocolTranscript.Direction.RX,
                    layer = ProtocolTranscript.Layer.IAP2_LINK,
                    kind = item.kind,
                    fields = mapOf("bytes" to bytes.size),
                    payloadHex = bytes.toHexString(),
                )
        }
        engine.feed(bytes, nowMillis)
    }

    private fun flushEngine() {
        recordStateChangeIfNeeded()
        while (true) {
            when (val event = engine.pollEvent() ?: break) {
                is Iap2LinkEngine.Event.Control -> {
                    rxControls += event.bytes
                    val csmIds = Iap2Csm.Parser().offer(event.bytes).map { "0x%04x".format(it.messageId) }
                    transcriptEntries +=
                        ProtocolTranscript.Entry(
                            tMs = nowMillis,
                            dir = ProtocolTranscript.Direction.EVENT,
                            layer = ProtocolTranscript.Layer.IAP2_CSM,
                            kind = "CONTROL_DELIVERED",
                            fields = mapOf("bytes" to event.bytes.size, "csmIds" to csmIds),
                            payloadHex = event.bytes.toHexString(),
                        )
                }

                is Iap2LinkEngine.Event.NegotiationRestarted -> {
                    restartReason = event.reason
                }

                is Iap2LinkEngine.Event.Dead -> {
                    deadSeen = true
                    deadReason = event.reason
                    transcriptEntries +=
                        ProtocolTranscript.Entry(
                            tMs = nowMillis,
                            dir = ProtocolTranscript.Direction.EVENT,
                            layer = ProtocolTranscript.Layer.IAP2_LINK,
                            kind = "DEAD",
                            fields = mapOf("reason" to (event.reason ?: "EOF")),
                        )
                }
            }
        }

        val out = engine.takeOutput()
        if (out.isEmpty()) return

        val (markers, frames) = Iap2WireCodec.parseWireStream(out)
        if (markers > 0) {
            transcriptEntries +=
                ProtocolTranscript.Entry(
                    tMs = nowMillis,
                    dir = ProtocolTranscript.Direction.TX,
                    layer = ProtocolTranscript.Layer.IAP2_LINK,
                    kind = "MARKER",
                    fields = mapOf("count" to markers),
                    payloadHex = repeatBytes(Iap2LinkEngine.MARKER, markers).toHexString(),
                )
            repeat(markers) {
                onPhoneMarker(nowMillis).forEach { action -> enqueueAction(nowMillis + actionDelay(action), action) }
            }
        }
        frames.forEach { frame ->
            val timed = TimedWireFrame(nowMillis, frame)
            txFrames += timed
            recordWireEntry(ProtocolTranscript.Direction.TX, frame)
            onPhoneFrame(timed).forEach { action -> enqueueAction(nowMillis + actionDelay(action), action) }
        }
    }

    private fun enqueueAction(
        baseDeliverAtMs: Long,
        action: PeerAction,
    ) {
        when (action) {
            is PeerAction.Drop -> {
                transcriptEntries +=
                    ProtocolTranscript.Entry(
                        tMs = nowMillis,
                        dir = ProtocolTranscript.Direction.EVENT,
                        layer = ProtocolTranscript.Layer.IAP2_LINK,
                        kind = "FAULT",
                        fields = mapOf("fault" to "DROP", "reason" to action.reason),
                    )
            }

            is PeerAction.Eof -> {
                scheduled +=
                    ScheduledDelivery(
                        deliverAtMs = baseDeliverAtMs,
                        order = nextOrder++,
                        kind = "EOF",
                        isEof = true,
                    )
            }

            is PeerAction.Reset -> {
                if (action.delayMs > 0L) recordDelayFault(action.delayMs, "RESET")
                scheduled +=
                    ScheduledDelivery(
                        deliverAtMs = baseDeliverAtMs,
                        order = nextOrder++,
                        kind = "RESET",
                        bytes = Iap2WireCodec.encodeReset(action.peerSequence, action.ackSequence),
                    )
            }

            is PeerAction.SendAck -> {
                if (action.delayMs > 0L) recordDelayFault(action.delayMs, "ACK")
                scheduled +=
                    ScheduledDelivery(
                        deliverAtMs = baseDeliverAtMs,
                        order = nextOrder++,
                        kind = "ACK",
                        bytes = Iap2WireCodec.encodeAck(action.ackSequence, action.peerSequence),
                    )
            }

            is PeerAction.SendSyn -> {
                if (action.delayMs > 0L) recordDelayFault(action.delayMs, "SYN")
                scheduled +=
                    ScheduledDelivery(
                        deliverAtMs = baseDeliverAtMs,
                        order = nextOrder++,
                        kind = "SYN",
                        bytes = Iap2WireCodec.encodeSyn(action.peerSequence, action.sync, action.withMarker),
                    )
            }

            is PeerAction.SendSynAck -> {
                if (action.delayMs > 0L) recordDelayFault(action.delayMs, "SYN_ACK")
                scheduled +=
                    ScheduledDelivery(
                        deliverAtMs = baseDeliverAtMs,
                        order = nextOrder++,
                        kind = "SYN_ACK",
                        bytes = Iap2WireCodec.encodeSynAck(action.peerSequence, action.ackSequence, action.sync),
                    )
            }

            is PeerAction.SendData -> {
                if (action.delayMs > 0L) recordDelayFault(action.delayMs, "DATA")
                scheduled +=
                    ScheduledDelivery(
                        deliverAtMs = baseDeliverAtMs,
                        order = nextOrder++,
                        kind = "DATA",
                        bytes =
                            Iap2WireCodec.encodeData(
                                action.peerSequence,
                                action.ackSequence,
                                action.sessionId,
                                action.payload,
                            ),
                    )
            }

            is PeerAction.SendBytes -> {
                if (action.delayMs > 0L) recordDelayFault(action.delayMs, "RAW")
                val size = action.chunkSize
                if (size == null || size <= 0 || size >= action.bytes.size) {
                    scheduled +=
                        ScheduledDelivery(
                            deliverAtMs = baseDeliverAtMs,
                            order = nextOrder++,
                            kind = "RAW",
                            bytes = action.bytes.copyOf(),
                        )
                } else {
                    var offset = 0
                    var chunkIndex = 0
                    while (offset < action.bytes.size) {
                        val end = minOf(offset + size, action.bytes.size)
                        scheduled +=
                            ScheduledDelivery(
                                deliverAtMs = baseDeliverAtMs + chunkIndex * action.chunkIntervalMs,
                                order = nextOrder++,
                                kind = "RAW_CHUNK",
                                bytes = action.bytes.copyOfRange(offset, end),
                            )
                        offset = end
                        chunkIndex += 1
                    }
                }
            }
        }
    }

    private fun actionDelay(action: PeerAction): Long =
        when (action) {
            is PeerAction.Drop -> 0L
            is PeerAction.Eof -> action.delayMs
            is PeerAction.Reset -> action.delayMs
            is PeerAction.SendAck -> action.delayMs
            is PeerAction.SendBytes -> action.delayMs
            is PeerAction.SendData -> action.delayMs
            is PeerAction.SendSyn -> action.delayMs
            is PeerAction.SendSynAck -> action.delayMs
        }

    private fun recordDelayFault(
        delayMs: Long,
        target: String,
    ) {
        transcriptEntries +=
            ProtocolTranscript.Entry(
                tMs = nowMillis,
                dir = ProtocolTranscript.Direction.EVENT,
                layer = ProtocolTranscript.Layer.IAP2_LINK,
                kind = "FAULT",
                fields = mapOf("fault" to "DELAY", "delayMs" to delayMs, "target" to target),
            )
    }

    private fun recordStateChangeIfNeeded() {
        val current = engine.state
        if (current == lastState) return
        lastState = current
        transcriptEntries +=
            ProtocolTranscript.Entry(
                tMs = nowMillis,
                dir = ProtocolTranscript.Direction.EVENT,
                layer = ProtocolTranscript.Layer.IAP2_LINK,
                kind = "STATE",
                fields = mapOf("state" to current.name),
            )
    }

    private fun recordWireEntry(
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
        frame.decodeSync()?.let { sync ->
            fields["maxOutgoing"] = sync.maxOutgoing
            fields["maxLength"] = sync.maxLength
            fields["maxRetransmissions"] = sync.maxRetransmissions
            fields["sessions"] = sync.sessions.map { "${it.id}/${it.kind}/${it.version}" }
        }
        if (frame.isData) {
            fields["csmIds"] = frame.decodeCsm().map { "0x%04x".format(it.messageId) }
        }
        transcriptEntries +=
            ProtocolTranscript.Entry(
                tMs = nowMillis,
                dir = dir,
                layer = ProtocolTranscript.Layer.IAP2_LINK,
                kind = kind,
                fields = fields,
                payloadHex = frame.rawBytes.toHexString(),
            )
    }

    private fun repeatBytes(
        unit: ByteArray,
        count: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream(unit.size * count)
        repeat(count) { out.write(unit) }
        return out.toByteArray()
    }

    companion object {
        private const val MAX_VIRTUAL_CLOCK_STEPS = 100_000
    }
}
