package com.mcarplay.app.net

import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.compat.InfoRequest
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * 候选身份探测：在已绑定的车机网络上建立一条**一次性** TCP，只发一次无副作用的
 * `GET/POST /info`（空 bplist），把候选自报身份与本轮车机端点身份做比较，随后
 * 无条件关闭该 socket。
 *
 * 这里绝不执行 pair-setup/pair-verify 或 SETUP/RECORD：有副作用的握手只允许在
 * 胜者地址上**重新建立**的全新控制 socket 上进行。探测 socket 不参与配对，
 * 因此不会给配对连接预发 `/info`，也不会推进控制连接的 CSeq。
 */
internal class EndpointCandidateProbe(
    private val resolveAddress: (String) -> InetAddress,
    private val connectTimeoutMillis: Int = 1_000,
    private val readTimeoutMillis: Int = 800,
    private val userAgent: String = "AirPlay/566.25.21",
    private val infoRequest: InfoRequest = InfoRequest.GET_EMPTY_PLIST,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val isCurrent: (() -> Boolean)? = null,
    private val socketFactory: () -> Socket = { Socket() },
) {
    fun start(candidate: EndpointCandidate): EndpointCandidateProbeAttempt =
        EndpointCandidateProbeAttempt(
            candidate = candidate,
            resolveAddress = resolveAddress,
            connectTimeoutMillis = connectTimeoutMillis,
            readTimeoutMillis = readTimeoutMillis,
            userAgent = userAgent,
            infoRequest = infoRequest,
            extraHeaders = extraHeaders,
            isCurrent = isCurrent,
            socketFactory = socketFactory,
        )

    internal companion object {
        const val MAX_RESPONSE_BYTES = 1 shl 20
        val HEAD_SEPARATOR = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
        val CONTENT_LENGTH_REGEX = Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE)
    }
}

internal class EndpointCandidateProbeAttempt(
    private val candidate: EndpointCandidate,
    private val resolveAddress: (String) -> InetAddress,
    private val connectTimeoutMillis: Int,
    private val readTimeoutMillis: Int,
    private val userAgent: String,
    private val infoRequest: InfoRequest,
    private val extraHeaders: Map<String, String>,
    private val isCurrent: (() -> Boolean)?,
    private val socketFactory: () -> Socket,
) {
    private var socket: Socket? = null
    private var verifiedEndpoint: EndpointCandidateVerifiedEndpoint? = null
    private var taken = false
    private var cancelled = false

    fun connectAndVerify(): EndpointCandidateOutcome {
        if (EndpointHosts.isLinkLocalWithoutScope(candidate.host)) {
            return EndpointCandidateOutcome.Failed(candidate, "link-local-scope-missing")
        }
        val resolved =
            try {
                resolveAddress(candidate.host)
            } catch (error: Exception) {
                return EndpointCandidateOutcome.Failed(candidate, "resolve:${error.javaClass.simpleName}")
            }
        val probe =
            try {
                if (isCurrent?.invoke() == false) return EndpointCandidateOutcome.Failed(candidate, "cancelled")
                socketFactory()
            } catch (error: Exception) {
                return EndpointCandidateOutcome.Failed(candidate, "socket:${error.javaClass.simpleName}")
            }
        synchronized(this) {
            if (cancelled) {
                runCatching { probe.close() }
                return EndpointCandidateOutcome.Failed(candidate, "cancelled")
            }
            socket = probe
        }
        return try {
            if (isCurrent?.invoke() == false) return EndpointCandidateOutcome.Failed(candidate, "cancelled")
            probe.tcpNoDelay = true
            probe.connect(InetSocketAddress(resolved, candidate.port), connectTimeoutMillis)
            if (synchronized(this) { cancelled } || isCurrent?.invoke() == false) {
                return EndpointCandidateOutcome.Failed(candidate, "cancelled")
            }
            probe.soTimeout = readTimeoutMillis
            val info = requestInfo(probe)
            val observed =
                EndpointCandidateObservedIdentity(
                    deviceId = identityText(info["deviceID"]),
                    macAddress = identityText(info["macAddress"]),
                )
            when (EndpointCandidateIdentity.verdict(candidate.expectedIdentity, observed, candidate.identitySource)) {
                EndpointCandidateIdentityVerdict.MATCH -> {
                    if (isCurrent?.invoke() == false) return EndpointCandidateOutcome.Failed(candidate, "cancelled")
                    val endpoint = EndpointCandidateVerifiedEndpoint(candidate, resolved)
                    synchronized(this) {
                        if (!cancelled && !taken) {
                            verifiedEndpoint = endpoint
                        } else {
                            return EndpointCandidateOutcome.Failed(candidate, "cancelled")
                        }
                    }
                    EndpointCandidateOutcome.Verified(candidate, observed.deviceId ?: observed.macAddress, resolved)
                }

                EndpointCandidateIdentityVerdict.MISMATCH ->
                    EndpointCandidateOutcome.Rejected(
                        candidate,
                        observed.deviceId ?: observed.macAddress,
                        "identity-mismatch",
                    )

                EndpointCandidateIdentityVerdict.UNKNOWN -> EndpointCandidateOutcome.Failed(candidate, "identity-unverifiable")
            }
        } catch (error: Exception) {
            EndpointCandidateOutcome.Failed(candidate, failureReason(error))
        } finally {
            synchronized(this) {
                if (socket === probe) socket = null
            }
            runCatching { probe.close() }
        }
    }

    fun takeVerifiedEndpoint(): EndpointCandidateVerifiedEndpoint? =
        synchronized(this) {
            if (taken) return null
            val endpoint = verifiedEndpoint ?: return null
            taken = true
            verifiedEndpoint = null
            endpoint
        }

    fun release() {
        synchronized(this) {
            if (taken) return
            cancelled = true
            verifiedEndpoint = null
            val current = socket
            socket = null
            runCatching { current?.close() }
        }
    }

    private fun requestInfo(probe: Socket): Map<*, *> {
        val payload = BinaryPlist.encode(linkedMapOf<String, Any?>())
        val method = if (infoRequest == InfoRequest.POST_EMPTY_PLIST) "POST" else "GET"
        val head =
            "$method /info RTSP/1.0\r\n" +
                "CSeq: 1\r\n" +
                "User-Agent: $userAgent\r\n" +
                extraHeaders.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } +
                "Content-Type: application/x-apple-binary-plist\r\n" +
                "Content-Length: ${payload.size}\r\n\r\n"
        probe.getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII) + payload)
            flush()
        }
        val collected = ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var expected = -1
        val input = probe.getInputStream()
        while (true) {
            val count =
                try {
                    input.read(chunk)
                } catch (_: SocketTimeoutException) {
                    -1
                }
            if (count < 0) break
            collected.write(chunk, 0, count)
            val bytes = collected.toByteArray()
            if (bytes.size > EndpointCandidateProbe.MAX_RESPONSE_BYTES) {
                throw IOException("response-too-large")
            }
            if (expected < 0) {
                val separator = indexOf(bytes, EndpointCandidateProbe.HEAD_SEPARATOR)
                if (separator >= 0) {
                    val headText = String(bytes, 0, separator, Charsets.ISO_8859_1)
                    val length =
                        EndpointCandidateProbe.CONTENT_LENGTH_REGEX
                            .find(headText)
                            ?.groupValues
                            ?.get(1)
                            ?.toIntOrNull() ?: 0
                    expected = separator + EndpointCandidateProbe.HEAD_SEPARATOR.size + length
                }
            }
            if (expected >= 0 && bytes.size >= expected) break
        }
        val bytes = collected.toByteArray()
        val separator = indexOf(bytes, EndpointCandidateProbe.HEAD_SEPARATOR)
        if (separator < 0) throw IOException("no-rtsp-head")
        val headText = String(bytes, 0, separator, Charsets.ISO_8859_1)
        val statusLine = headText.lineSequence().firstOrNull().orEmpty()
        val statusCode = statusCode(statusLine)
        if (statusCode != 200) throw IOException("info-status:$statusCode")
        val length =
            EndpointCandidateProbe.CONTENT_LENGTH_REGEX
                .find(headText)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull() ?: 0
        val bodyStart = separator + EndpointCandidateProbe.HEAD_SEPARATOR.size
        if (length <= 0 || bodyStart + length > bytes.size) throw IOException("info-body-missing")
        val body = bytes.copyOfRange(bodyStart, bodyStart + length)
        return runCatching {
            val parsed = BinaryPlist.parseRecovered(body).value
            parsed as? Map<*, *> ?: throw IOException("info-not-dictionary")
        }.getOrElse { throw IOException("info-parse:${it.javaClass.simpleName}") }
    }

    private fun statusCode(statusLine: String): Int? {
        val parts = statusLine.trim().split(Regex("\\s+"))
        if (parts.size < 2 || !parts[0].startsWith("RTSP/")) return null
        return parts[1].toIntOrNull()
    }

    private fun identityText(value: Any?): String? =
        when (value) {
            null -> null
            is String -> value.trim().takeIf { it.isNotEmpty() }
            is ByteArray ->
                when (value.size) {
                    6 -> value.joinToString(":") { "%02x".format(it) }
                    else -> value.joinToString("") { "%02x".format(it) }
                }.takeIf { it.isNotEmpty() }

            is Number -> value.toString()
            else -> value.toString().trim().takeIf { it.isNotEmpty() }
        }

    private fun failureReason(error: Exception): String =
        when (error) {
            is SocketTimeoutException -> "timeout"
            else -> error.message?.take(48) ?: error.javaClass.simpleName
        }

    private fun indexOf(
        source: ByteArray,
        target: ByteArray,
    ): Int {
        outer@ for (index in 0..source.size - target.size) {
            for (offset in target.indices) {
                if (source[index + offset] != target[offset]) continue@outer
            }
            return index
        }
        return -1
    }
}
