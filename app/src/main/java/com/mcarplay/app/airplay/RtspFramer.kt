package com.mcarplay.app.airplay

import java.io.IOException

/** RTSP 报文超过明确上限或头部无法安全解释。调用方应关闭对应连接。 */
internal class RtspFrameException(
    message: String,
) : IOException(message)

/**
 * 有界 RTSP 分帧器。头部与正文上限分开计数，超出任一上限立即失败，不继续缓存。
 *
 * 头部上限不含结尾的 `\r\n\r\n`；正文上限来自 `Content-Length`，重复值必须一致。
 * 控制通道、事件通道和 `/info` 侧信道共用本实现，避免各自解析出现不同边界。
 */
internal class RtspFramer(
    private val maxHeaderBytes: Int = MAX_HEADER_BYTES,
    private val maxBodyBytes: Int = MAX_BODY_BYTES,
) {
    internal class Message(
        val firstLine: String,
        val head: String,
        val body: ByteArray,
    )

    private var buffer = ByteArray(0)
    private var rejected: RtspFrameException? = null

    init {
        require(maxHeaderBytes > 0) { "maxHeaderBytes must be positive" }
        require(maxBodyBytes >= 0) { "maxBodyBytes must not be negative" }
    }

    /** 控制通道从明文切换到加密流时丢弃旧协议的残留字节。 */
    fun reset() {
        buffer = ByteArray(0)
        rejected = null
    }

    fun offer(bytes: ByteArray): List<Message> {
        rejected?.let { throw it }
        if (bytes.isEmpty()) return emptyList()
        buffer = if (buffer.isEmpty()) bytes.copyOf() else buffer + bytes
        val messages = ArrayList<Message>()
        try {
            while (true) {
                val separator = indexOf(buffer, HEAD_SEPARATOR)
                if (separator < 0) {
                    if (buffer.size > maxHeaderBytes + HEAD_SEPARATOR.size - 1) {
                        throw RtspFrameException("RTSP 头部超过 $maxHeaderBytes 字节上限")
                    }
                    break
                }
                if (separator > maxHeaderBytes) {
                    throw RtspFrameException("RTSP 头部 $separator 字节超过 $maxHeaderBytes 字节上限")
                }
                val headText = String(buffer, 0, separator, Charsets.ISO_8859_1)
                val contentLength = parseContentLength(headText)
                val bodyStart = separator + HEAD_SEPARATOR.size
                if (buffer.size - bodyStart < contentLength) break
                messages +=
                    Message(
                        firstLine = headText.lineSequence().firstOrNull().orEmpty(),
                        head = headText,
                        body = buffer.copyOfRange(bodyStart, bodyStart + contentLength),
                    )
                buffer = buffer.copyOfRange(bodyStart + contentLength, buffer.size)
            }
            return messages
        } catch (error: RtspFrameException) {
            rejected = error
            buffer = ByteArray(0)
            throw error
        }
    }

    private fun parseContentLength(headText: String): Int {
        var length: Int? = null
        var offset = 0
        while (offset < headText.length) {
            val lineEnd = headText.indexOf('\n', offset).let { if (it < 0) headText.length else it }
            val line = headText.substring(offset, lineEnd).trimEnd('\r')
            val colon = line.indexOf(':')
            if (colon >= 0 && line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                val raw = line.substring(colon + 1).trim()
                if (raw.isEmpty() || raw.any { it !in '0'..'9' }) {
                    throw RtspFrameException("RTSP Content-Length 不是非负十进制整数")
                }
                val parsed = raw.toLongOrNull() ?: throw RtspFrameException("RTSP Content-Length 数值溢出")
                if (parsed > maxBodyBytes.toLong()) {
                    throw RtspFrameException("RTSP 正文 $parsed 字节超过 $maxBodyBytes 字节上限")
                }
                val value = parsed.toInt()
                if (length != null && length != value) {
                    throw RtspFrameException("RTSP 报文包含互相冲突的 Content-Length")
                }
                length = value
            }
            offset = lineEnd + 1
        }
        return length ?: 0
    }

    companion object {
        /** 头部上限（不含 `\r\n\r\n`）：16 KiB，覆盖现有 SETUP/应答并限制无分隔符堆积。 */
        const val MAX_HEADER_BYTES = 16 * 1024

        /** 正文上限：1 MiB；当前协议只传 plist、签名和 HID 命令，远小于该值。 */
        const val MAX_BODY_BYTES = 1024 * 1024

        private val HEAD_SEPARATOR = "\r\n\r\n".toByteArray(Charsets.US_ASCII)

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
}
