package com.mcarplay.app.iap2

import java.io.ByteArrayOutputStream

/**
 * iAP2 控制会话（CSM）分帧与 TLV 参数体编解码。
 *
 * 帧：`0x4040 | u16 总长(含头) | u16 消息ID | 体`，大端，无校验和。
 * 参数：`u16 参数总长(含4字节头) | u16 参数ID | 值`，可嵌套（参数值为子参数序列）。
 * 字符串以 NUL 结尾的 UTF-8 传输。
 *
 * CSM 字节流再由链路层 [Iap2LinkPacket]（会话ID 0）分片承载。
 */
object Iap2Csm {
    const val START = 0x4040
    const val HEADER_BYTES = 6
    const val MAX_FRAME_BYTES = 0xFFFF

    data class Frame(
        val messageId: Int,
        val body: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean = other is Frame && other.messageId == messageId && other.body.contentEquals(body)

        override fun hashCode(): Int = messageId * 31 + body.contentHashCode()
    }

    fun encode(
        messageId: Int,
        body: ByteArray = ByteArray(0),
    ): ByteArray {
        require(messageId in 0..0xFFFF) { "messageId must fit u16" }
        require(body.size <= MAX_FRAME_BYTES - HEADER_BYTES) { "body too large" }
        val out = ByteArray(HEADER_BYTES + body.size)
        writeU16(out, 0, START)
        writeU16(out, 2, out.size)
        writeU16(out, 4, messageId)
        body.copyInto(out, HEADER_BYTES)
        return out
    }

    /** 增量解析器：喂入任意分片的 CSM 字节流，弹出完整帧。 */
    class Parser(
        private val onInvalidLength: ((Int) -> Unit)? = null,
    ) {
        private var buffer = ByteArray(HEADER_BYTES)
        private var size = 0

        internal val hasIncompleteFrame: Boolean get() = size != 0

        fun offer(chunk: ByteArray): List<Frame> {
            val frames = ArrayList<Frame>()
            var offset = 0
            while (offset < chunk.size) {
                // 一次至多保留一条 u16 长度的 CSM；粘包可以比这个上限大。
                val count = minOf(chunk.size - offset, MAX_FRAME_BYTES - size)
                if (size + count > buffer.size) {
                    buffer = buffer.copyOf(maxOf(size + count, (buffer.size * 2).coerceAtMost(MAX_FRAME_BYTES)))
                }
                chunk.copyInto(buffer, size, offset, offset + count)
                size += count
                offset += count
                var start = 0
                while (start < size) {
                    if (buffer[start] != 0x40.toByte() || (start + 1 < size && buffer[start + 1] != 0x40.toByte())) {
                        start++
                        continue
                    }
                    if (size - start < 4) break // 包含跨分片的单字节 marker
                    val length = readU16(buffer, start + 2)
                    if (length < HEADER_BYTES) {
                        onInvalidLength?.invoke(length)
                        start++
                        continue
                    }
                    if (size - start < length) break
                    frames += Frame(readU16(buffer, start + 4), buffer.copyOfRange(start + HEADER_BYTES, start + length))
                    start += length
                }
                if (start > 0) {
                    buffer.copyInto(buffer, 0, start, size)
                    size -= start
                }
            }
            return frames
        }
    }

    // ---- TLV 参数体 ----

    data class Param(
        val id: Int,
        val value: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean = other is Param && other.id == id && other.value.contentEquals(value)

        override fun hashCode(): Int = id * 31 + value.contentHashCode()
    }

    fun param(
        id: Int,
        value: ByteArray,
    ): ByteArray {
        require(id in 0..0xFFFF) { "paramId must fit u16" }
        val out = ByteArray(4 + value.size)
        writeU16(out, 0, out.size)
        writeU16(out, 2, id)
        value.copyInto(out, 4)
        return out
    }

    fun u8(
        id: Int,
        value: Int,
    ): ByteArray = param(id, byteArrayOf(value.toByte()))

    fun bool(
        id: Int,
        value: Boolean,
    ): ByteArray = u8(id, if (value) 1 else 0)

    fun u16(
        id: Int,
        value: Int,
    ): ByteArray = param(id, byteArrayOf((value ushr 8).toByte(), value.toByte()))

    fun s16(
        id: Int,
        value: Short,
    ): ByteArray = u16(id, value.toInt() and 0xFFFF)

    fun u32(
        id: Int,
        value: Long,
    ): ByteArray =
        param(
            id,
            byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte(),
            ),
        )

    fun u64(
        id: Int,
        value: ULong,
    ): ByteArray =
        param(
            id,
            ByteArray(8) { index ->
                ((value shr ((7 - index) * 8)) and 0xFFu).toByte()
            },
        )

    fun string(
        id: Int,
        value: String,
    ): ByteArray {
        val nul: Char = 0.toChar()
        require(nul !in value) { "NUL-terminated string must not contain U+0000" }
        return param(id, value.encodeToByteArray() + byteArrayOf(0))
    }

    fun safeString(
        id: Int,
        value: String,
    ): ByteArray = string(id, value.replace("\u0000", ""))

    fun u16List(
        id: Int,
        values: IntArray,
    ): ByteArray {
        val out = ByteArray(values.size * 2)
        values.forEachIndexed { index, value ->
            out[index * 2] = (value ushr 8).toByte()
            out[index * 2 + 1] = value.toByte()
        }
        return param(id, out)
    }

    fun group(
        id: Int,
        vararg children: ByteArray,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        children.forEach(output::write)
        return param(id, output.toByteArray())
    }

    fun group(
        id: Int,
        children: List<ByteArray>,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        children.forEach(output::write)
        return param(id, output.toByteArray())
    }

    fun parseParams(body: ByteArray): List<Param> {
        val params = ArrayList<Param>()
        var offset = 0
        while (offset + 4 <= body.size) {
            val length = readU16(body, offset)
            if (length < 4 || offset + length > body.size) break
            params += Param(readU16(body, offset + 2), body.copyOfRange(offset + 4, offset + length))
            offset += length
        }
        return params
    }

    /** Strict TLV parser: returns null if any trailing bytes or parameter length is malformed. */
    fun parseParamsStrict(body: ByteArray): List<Param>? {
        val params = ArrayList<Param>()
        var offset = 0
        while (offset < body.size) {
            if (offset + 4 > body.size) return null
            val length = readU16(body, offset)
            if (length < 4 || offset + length > body.size) return null
            params += Param(readU16(body, offset + 2), body.copyOfRange(offset + 4, offset + length))
            offset += length
        }
        return params
    }

    private fun readU16(
        bytes: ByteArray,
        offset: Int,
    ): Int = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun writeU16(
        bytes: ByteArray,
        offset: Int,
        value: Int,
    ) {
        bytes[offset] = (value ushr 8).toByte()
        bytes[offset + 1] = value.toByte()
    }
}

fun Iap2Csm.Param.asString(): String? =
    if (value.isNotEmpty() && value.last() == 0.toByte()) {
        value.copyOf(value.size - 1).decodeToString()
    } else {
        null
    }

fun Iap2Csm.Param.asU8(): Int? = if (value.size == 1) value[0].toInt() and 0xFF else null

fun Iap2Csm.Param.asBool(): Boolean? =
    when {
        value.size != 1 -> null
        value[0] == 0.toByte() -> false
        value[0] == 1.toByte() -> true
        else -> null
    }

fun Iap2Csm.Param.asU16(): Int? = if (value.size == 2) ((value[0].toInt() and 0xFF) shl 8) or (value[1].toInt() and 0xFF) else null

fun Iap2Csm.Param.asS16(): Short? = asU16()?.toShort()

fun Iap2Csm.Param.asU32(): Long? =
    if (value.size == 4) {
        ((value[0].toLong() and 0xFFL) shl 24) or
            ((value[1].toLong() and 0xFFL) shl 16) or
            ((value[2].toLong() and 0xFFL) shl 8) or
            (value[3].toLong() and 0xFFL)
    } else {
        null
    }

fun Iap2Csm.Param.asU64(): ULong? {
    if (value.size != 8) return null
    var result = 0uL
    for (byte in value) {
        result = (result shl 8) or (byte.toUByte().toULong())
    }
    return result
}

fun Iap2Csm.Param.asU16List(): List<Int> {
    require(value.size % 2 == 0) { "u16[] payload has odd length" }
    return List(value.size / 2) {
        ((value[it * 2].toInt() and 0xFF) shl 8) or (value[it * 2 + 1].toInt() and 0xFF)
    }
}
