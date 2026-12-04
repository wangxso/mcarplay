package com.mcarplay.app.net

import com.mcarplay.app.airplay.BinaryPlist
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * 候选身份探测：在已绑定的车机网络上建立一条独立 TCP，只发一次无副作用的
 * `GET /info`（空 bplist），把候选自报身份与本轮车机端点身份做比较。
 *
 * 这里绝不执行 pair-setup/pair-verify 或 SETUP/RECORD：有副作用的握手只允许在
 * 胜出的唯一控制通道上进行。探测失败的 socket 立即关闭；验证通过的 socket
 * 由 [EndpointCandidateProbeAttempt.takeVerifiedChannel] 移交给竞速运行时。
 */
internal class EndpointCandidateProbe(
    private val resolveAddress: (String) -> InetAddress,
    private val connectTimeoutMillis: Int = 1_000,
    private val readTimeoutMillis: Int = 800,
    private val userAgent: String = "AirPlay/566.25.21",
    private val socketFactory: () -> Socket = { Socket() },
) {
    fun start(candidate: EndpointCandidate): EndpointCandidateProbeAttempt =
        EndpointCandidateProbeAttempt(
            candidate = candidate,
            resolveAddress = resolveAddress,
            connectTimeoutMillis = connectTimeoutMillis,
            readTimeoutMillis = readTimeoutMillis,
            userAgent = userAgent,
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
    private val socketFactory: () -> Socket,
) {
    private var socket: Socket? = null
    private var address: InetAddress? = null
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
            address = resolved
        }
        return try {
            probe.tcpNoDelay = true
            probe.connect(InetSocketAddress(resolved, candidate.port), connectTimeoutMillis)
            if (synchronized(this) { cancelled }) {
                release()
                return EndpointCandidateOutcome.Failed(candidate, "cancelled")
            }
            probe.soTimeout = readTimeoutMillis
            val info = requestInfo(probe)
            val observed =
                EndpointCandidateObservedIdentity(
                    deviceId = identityText(info["deviceID"]),
                    macAddress = identityText(info["macAddress"]),
                )
            when (EndpointCandidateIdentity.verdict(candidate.expectedIdentity, observed)) {
                EndpointCandidateIdentityVerdict.MATCH ->
                    EndpointCandidateOutcome.Verified(candidate, observed.deviceId ?: observed.macAddress)

                EndpointCandidateIdentityVerdict.MISMATCH -> {
                    release()
                    EndpointCandidateOutcome.Rejected(
                        candidate,
                        observed.deviceId ?: observed.macAddress,
                        "identity-mismatch",
                    )
                }

                EndpointCandidateIdentityVerdict.UNKNOWN -> {
                    release()
                    EndpointCandidateOutcome.Failed(candidate, "identity-unverifiable")
                }
            }
        } catch (error: Exception) {
            release()
            EndpointCandidateOutcome.Failed(candidate, failureReason(error))
        }
    }

    fun takeVerifiedChannel(): EndpointCandidateVerifiedChannel? =
        synchronized(this) {
            if (taken) return null
            val current = socket ?: return null
            val resolved = address ?: return null
            taken = true
            socket = null
            EndpointCandidateVerifiedChannel(candidate, current, resolved)
        }

    fun release() {
        synchronized(this) {
            if (taken) return
            cancelled = true
            val current = socket
            socket = null
            runCatching { current?.close() }
        }
    }

    private fun requestInfo(probe: Socket): Map<*, *> {
        val payload = BinaryPlist.encode(linkedMapOf<String, Any?>())
        val head =
            "GET /info RTSP/1.0\r\n" +
                "CSeq: 1\r\n" +
                "User-Agent: $userAgent\r\n" +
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
        if (!statusLine.contains("200")) throw IOException("info-status:${statusLine.take(24)}")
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
