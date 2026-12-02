package com.mcarplay.app.replay

import com.mcarplay.app.airplay.BinaryPlist
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * TI-4: Loopback AirPlay RTSP virtual receiver for L2 tests.
 *
 * Speaks RTSP/1.0 (`GET /info`, `POST /auth-setup`, `SETUP /setup`, `SETUP /`,
 * `RECORD`, `POST /feedback`, `POST /command`, `TEARDOWN`), accepts event/screen-data
 * TCP connections on ephemeral loopback ports, can emit `GET /ctrl-int/1/connect`
 * streaming invites, supports mid-stream fault drops (`dropAfterMethod` /
 * `dropBeforeRespondingToMethod`), and records [ProtocolTranscript] entries.
 */
class VirtualAirPlayRtspReceiver(
    val config: Config = Config(),
) : Closeable {
    data class Config(
        val model: String = "VirtualReceiver",
        val manufacturer: String = "VirtualOEM",
        val sourceVersion: String = "320.17.7",
        val features: Long = 0L,
        val displays: List<Map<String, Any?>> =
            listOf(
                linkedMapOf(
                    "uuid" to "main-display-uuid",
                    "widthPixels" to 1280L,
                    "heightPixels" to 720L,
                    "widthPhysical" to 200L,
                    "heightPhysical" to 112L,
                    "maxFPS" to 30L,
                    "features" to 14L,
                ),
            ),
        val displayPanels: List<Map<String, Any?>>? = null,
        val hidDevices: List<Map<String, Any?>> = emptyList(),
        val modes: Map<String, Any?>? = null,
        val dropAfterMethod: String? = null,
        val dropBeforeRespondingToMethod: String? = null,
        val onRequest: ((RtspRequest) -> RtspResponse?)? = null,
    )

    data class RtspRequest(
        val method: String,
        val path: String,
        val cseq: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is RtspRequest &&
                other.method == method &&
                other.path == path &&
                other.cseq == cseq &&
                other.headers == headers &&
                other.body.contentEquals(body)

        override fun hashCode(): Int = method.hashCode() * 31 + path.hashCode()
    }

    data class RtspResponse(
        val status: Int,
        val body: ByteArray = ByteArray(0),
        val contentType: String? = null,
    ) {
        override fun equals(other: Any?): Boolean =
            other is RtspResponse &&
                other.status == status &&
                other.contentType == contentType &&
                other.body.contentEquals(body)

        override fun hashCode(): Int = status * 31 + body.contentHashCode()
    }

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val rtspServer = ServerSocket(0, 10, loopback)
    private val eventServer = ServerSocket(0, 10, loopback)
    private val screenDataServer = ServerSocket(0, 10, loopback)

    private val executor =
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "virtual-airplay-rtsp").apply { isDaemon = true }
        }
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val _receivedRequests = CopyOnWriteArrayList<RtspRequest>()
    private val requestSignal = Object()
    private val screenBytesCounter = AtomicLong(0L)
    private val screenDataSignal = Object()
    private val transcriptLock = Any()
    private val transcriptEntries = ArrayList<ProtocolTranscript.Entry>()
    private val startedAtMs = System.nanoTime() / 1_000_000L

    @Volatile
    private var closed = false

    val port: Int get() = rtspServer.localPort
    val eventPort: Int get() = eventServer.localPort
    val screenDataPort: Int get() = screenDataServer.localPort
    val totalScreenDataBytesReceived: Long get() = screenBytesCounter.get()

    val receivedRequests: List<RtspRequest>
        get() = _receivedRequests.toList()

    init {
        startAcceptLoop(rtspServer) { socket -> handleRtspConnection(socket) }
        startAcceptLoop(eventServer) { socket -> drainSocket(socket, countScreenBytes = false) }
        startAcceptLoop(screenDataServer) { socket -> drainSocket(socket, countScreenBytes = true) }
    }

    fun awaitScreenDataBytes(
        minBytes: Long,
        timeoutMs: Long = 3_000L,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(screenDataSignal) {
            while (!closed && screenBytesCounter.get() < minBytes) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0) return screenBytesCounter.get() >= minBytes
                try {
                    screenDataSignal.wait(remainingMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return screenBytesCounter.get() >= minBytes
        }
    }

    fun awaitRequest(
        timeoutMs: Long = 3_000L,
        predicate: (RtspRequest) -> Boolean,
    ): RtspRequest? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(requestSignal) {
            while (!closed) {
                _receivedRequests.firstOrNull(predicate)?.let { return it }
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0) return null
                try {
                    requestSignal.wait(remainingMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            return _receivedRequests.firstOrNull(predicate)
        }
    }

    /** Sends a CarPlay Control invitation (`GET /ctrl-int/1/connect`) to a phone ctrl server. */
    fun sendStreamingInvite(
        ctrlPort: Int,
        receiverDeviceId: String = "AA:BB:CC:DD:EE:FF",
    ): Int {
        val requestText =
            "GET /ctrl-int/1/connect HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$ctrlPort\r\n" +
                "AirPlay-Receiver-Device-ID: $receiverDeviceId\r\n" +
                "Connection: close\r\n\r\n"
        recordEntry(
            dir = ProtocolTranscript.Direction.TX,
            kind = "CTRL_INVITE",
            fields = mapOf("ctrlPort" to ctrlPort, "deviceId" to receiverDeviceId, "path" to "/ctrl-int/1/connect"),
            payloadHex = requestText.encodeToByteArray().toHexString(),
        )
        Socket(loopback, ctrlPort).use { socket ->
            socket.soTimeout = 3_000
            socket.getOutputStream().apply {
                write(requestText.encodeToByteArray())
                flush()
            }
            val header = readHttpHeader(socket)
            val statusLine = header.lineSequence().firstOrNull().orEmpty()
            val statusCode =
                statusLine
                    .split(" ")
                    .getOrNull(1)
                    ?.toIntOrNull() ?: 0
            recordEntry(
                dir = ProtocolTranscript.Direction.RX,
                kind = "CTRL_INVITE_RESPONSE",
                fields = mapOf("status" to statusCode, "ctrlPort" to ctrlPort),
                payloadHex = header.encodeToByteArray().toHexString(),
            )
            return statusCode
        }
    }

    fun buildTranscript(
        scenario: String,
        meta: Map<String, String> = emptyMap(),
    ): ProtocolTranscript =
        synchronized(transcriptLock) {
            ProtocolTranscript(
                scenario = scenario,
                transport = "airplay-rtsp-virtual-receiver",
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
        closed = true
        runCatching { rtspServer.close() }
        runCatching { eventServer.close() }
        runCatching { screenDataServer.close() }
        sockets.forEach { runCatching { it.close() } }
        synchronized(requestSignal) { requestSignal.notifyAll() }
        synchronized(screenDataSignal) { screenDataSignal.notifyAll() }
        executor.shutdownNow()
    }

    private fun startAcceptLoop(
        server: ServerSocket,
        handler: (Socket) -> Unit,
    ) {
        executor.execute {
            try {
                while (!closed && !server.isClosed) {
                    val socket = server.accept()
                    sockets += socket
                    executor.execute { handler(socket) }
                }
            } catch (_: SocketException) {
                // Server closed.
            }
        }
    }

    private fun drainSocket(
        socket: Socket,
        countScreenBytes: Boolean,
    ) {
        try {
            val input = socket.getInputStream()
            val buf = ByteArray(4096)
            while (!closed && !socket.isClosed) {
                val read = input.read(buf)
                if (read < 0) break
                if (countScreenBytes && read > 0) {
                    screenBytesCounter.addAndGet(read.toLong())
                    synchronized(screenDataSignal) { screenDataSignal.notifyAll() }
                }
            }
        } catch (_: IOException) {
            // Normal close.
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun handleRtspConnection(socket: Socket) {
        try {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            while (!closed && !socket.isClosed) {
                val header = ByteArrayOutputStream()
                var tail = ""
                while (!tail.endsWith("\r\n\r\n")) {
                    val next = input.read()
                    if (next < 0) throw EOFException()
                    header.write(next)
                    tail = (tail + next.toChar()).takeLast(4)
                    check(header.size() <= 32_768) { "RTSP header too large" }
                }
                val headerText = header.toString("UTF-8")
                val lines = headerText.split("\r\n")
                val first = lines.first().split(" ")
                val method = first[0]
                val path = first.getOrElse(1) { "/" }
                val headers =
                    lines
                        .drop(1)
                        .filter { ':' in it }
                        .associate {
                            it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
                        }
                val cseq = headers["cseq"] ?: "0"
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val body =
                    ByteArray(contentLength) {
                        val next = input.read()
                        if (next < 0) throw EOFException()
                        next.toByte()
                    }
                val request = RtspRequest(method, path, cseq, headers, body)
                _receivedRequests += request
                synchronized(requestSignal) { requestSignal.notifyAll() }
                val rawRequest = headerText.encodeToByteArray() + body
                recordEntry(
                    dir = ProtocolTranscript.Direction.RX,
                    kind = "RTSP_REQUEST",
                    fields = mapOf("method" to method, "path" to path, "cseq" to cseq, "bodyBytes" to body.size),
                    payloadHex = rawRequest.toHexString(),
                )

                if (config.dropBeforeRespondingToMethod == method) {
                    recordEntry(
                        dir = ProtocolTranscript.Direction.EVENT,
                        kind = "FAULT",
                        fields = mapOf("fault" to "DROP_BEFORE_RESPONSE", "method" to method),
                        payloadHex = null,
                    )
                    runCatching { socket.close() }
                    return
                }

                val response = config.onRequest?.invoke(request) ?: defaultResponse(request)
                val responseHead =
                    buildString {
                        append("RTSP/1.0 ")
                            .append(response.status)
                            .append(' ')
                            .append(reasonPhrase(response.status))
                            .append("\r\n")
                        append("CSeq: ").append(cseq).append("\r\n")
                        if (response.contentType != null) {
                            append("Content-Type: ").append(response.contentType).append("\r\n")
                        }
                        append("Content-Length: ").append(response.body.size).append("\r\n\r\n")
                    }
                val headBytes = responseHead.encodeToByteArray()
                val rawResponse = headBytes + response.body
                recordEntry(
                    dir = ProtocolTranscript.Direction.TX,
                    kind = "RTSP_RESPONSE",
                    fields = mapOf("status" to response.status, "cseq" to cseq, "bodyBytes" to response.body.size),
                    payloadHex = rawResponse.toHexString(),
                )
                synchronized(socket) {
                    output.write(rawResponse)
                    output.flush()
                }

                if (config.dropAfterMethod == method) {
                    recordEntry(
                        dir = ProtocolTranscript.Direction.EVENT,
                        kind = "FAULT",
                        fields = mapOf("fault" to "DROP_AFTER_METHOD", "method" to method),
                        payloadHex = null,
                    )
                    runCatching { socket.close() }
                    return
                }
            }
        } catch (_: IOException) {
            // Normal client close or simulated socket drop.
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun defaultResponse(request: RtspRequest): RtspResponse =
        when {
            request.method == "GET" && request.path.endsWith("/info") ->
                RtspResponse(
                    status = 200,
                    body = BinaryPlist.encode(buildInfoDict()),
                    contentType = PLIST_MIME,
                )

            request.method == "POST" && request.path.endsWith("/auth-setup") ->
                RtspResponse(status = 200)

            request.method == "SETUP" && request.path.endsWith("/setup") ->
                RtspResponse(
                    status = 200,
                    body = BinaryPlist.encode(mapOf("eventPort" to eventPort.toLong(), "timingPort" to 0L)),
                    contentType = PLIST_MIME,
                )

            request.method == "SETUP" -> {
                val reqMap = runCatching { BinaryPlist.parse(request.body) as? Map<*, *> }.getOrNull()
                val reqStreams = reqMap?.get("streams") as? List<*>
                val firstStream = reqStreams?.firstOrNull() as? Map<*, *>
                val streamType = (firstStream?.get("type") as? Long) ?: 110L
                val respMap =
                    mapOf(
                        "streams" to
                            listOf(
                                mapOf(
                                    "type" to streamType,
                                    "dataPort" to screenDataPort.toLong(),
                                ),
                            ),
                    )
                RtspResponse(status = 200, body = BinaryPlist.encode(respMap), contentType = PLIST_MIME)
            }

            request.method == "RECORD" ->
                RtspResponse(status = 200)

            request.method == "POST" && request.path.endsWith("/feedback") ->
                RtspResponse(
                    status = 200,
                    body = BinaryPlist.encode(mapOf("streams" to emptyList<Any>())),
                    contentType = PLIST_MIME,
                )

            request.method == "POST" && request.path.endsWith("/command") ->
                RtspResponse(
                    status = 200,
                    body = BinaryPlist.encode(emptyMap<String, Any>()),
                    contentType = PLIST_MIME,
                )

            request.method == "TEARDOWN" ->
                RtspResponse(status = 200)

            else ->
                RtspResponse(status = 200)
        }

    private fun buildInfoDict(): Map<String, Any?> {
        val info = linkedMapOf<String, Any?>()
        info["model"] = config.model
        info["manufacturer"] = config.manufacturer
        info["sourceVersion"] = config.sourceVersion
        info["features"] = config.features
        info["displays"] = config.displays
        config.displayPanels?.let { info["displayPanels"] = it }
        if (config.hidDevices.isNotEmpty()) info["hidDevices"] = config.hidDevices
        config.modes?.let { info["modes"] = it }
        return info
    }

    private fun readHttpHeader(socket: Socket): String {
        val input = socket.getInputStream()
        val buf = ByteArrayOutputStream()
        var tail = ""
        while (!tail.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) break
            buf.write(next)
            tail = (tail + next.toChar()).takeLast(4)
            if (buf.size() > 16_384) break
        }
        return buf.toString("UTF-8")
    }

    private fun recordEntry(
        dir: ProtocolTranscript.Direction,
        kind: String,
        fields: Map<String, Any>,
        payloadHex: String?,
    ) {
        val elapsed = (System.nanoTime() / 1_000_000L - startedAtMs).coerceAtLeast(0L)
        synchronized(transcriptLock) {
            transcriptEntries +=
                ProtocolTranscript.Entry(
                    tMs = elapsed,
                    dir = dir,
                    layer = ProtocolTranscript.Layer.AIRPLAY_RTSP,
                    kind = kind,
                    fields = fields,
                    payloadHex = payloadHex,
                )
        }
    }

    private fun reasonPhrase(status: Int): String =
        when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Response"
        }

    private companion object {
        const val PLIST_MIME = "application/x-apple-binary-plist"
    }
}
