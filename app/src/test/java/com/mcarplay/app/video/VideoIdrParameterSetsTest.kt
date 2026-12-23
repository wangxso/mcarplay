package com.mcarplay.app.video

import com.mcarplay.app.airplay.AirPlayCrypto
import com.mcarplay.app.airplay.StreamFrameCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 编码器路径的每个 IDR 也必须在切片前内联 SPS+PPS：Android 编码器通常把 csd 作为独立的
 * config 缓冲只发一次，后续关键帧未必内嵌参数集；透传路径由解析器缓存补齐，两条路径
 * 都应满足随机访问点的参数集前置要求。
 */
class VideoIdrParameterSetsTest {
    private val key = ByteArray(32) { (it * 5 + 3).toByte() }
    private val sps = byteArrayOf(0x67, 0x42, 0, 0x1f)
    private val pps = byteArrayOf(0x68, 0xce.toByte(), 6, 0xe2.toByte())

    @Test
    fun encoderPathPrependsCsdParameterSetsToBareKeyFramesOnly() {
        val sender = sender()
        val output = ByteArrayOutputStream()
        sendConfig(sender, output)

        val idr = annexB(listOf(byteArrayOf(0x65, 7, 8)))
        assertTrue(sender.sendVideoFrame(ByteBuffer.wrap(idr), idr.size, keyFrame = true, output) > 0)
        val pFrame = annexB(listOf(byteArrayOf(0x41, 9, 10)))
        assertTrue(sender.sendVideoFrame(ByteBuffer.wrap(pFrame), pFrame.size, keyFrame = false, output) > 0)

        val messages = readMessages(output.toByteArray())
        assertEquals(3, messages.size)
        assertEquals(1, messages[0].opcode)
        assertEquals(listOf(7, 8, 5), nalTypes(openFrame(messages[1], counter = 0L)))
        assertEquals(listOf(1), nalTypes(openFrame(messages[2], counter = 1L)))
    }

    @Test
    fun encoderPathDoesNotDuplicateAlreadyInlineParameterSets() {
        val sender = sender()
        val output = ByteArrayOutputStream()
        sendConfig(sender, output)

        val idr = annexB(listOf(sps, pps, byteArrayOf(0x65, 7, 8)))
        assertTrue(sender.sendVideoFrame(ByteBuffer.wrap(idr), idr.size, keyFrame = true, output) > 0)

        val messages = readMessages(output.toByteArray())
        assertEquals(2, messages.size)
        assertEquals(listOf(7, 8, 5), nalTypes(openFrame(messages[1], counter = 0L)))
    }

    private fun sender(): VideoSender =
        VideoSender(
            host = "127.0.0.1",
            dataPort = 1,
            frameCipher = StreamFrameCipher.ChaCha(key),
            width = 640,
            height = 480,
            log = {},
        )

    private fun sendConfig(
        sender: VideoSender,
        output: ByteArrayOutputStream,
    ) {
        val config = annexB(listOf(sps, pps))
        sender.sendVideoConfig(ByteBuffer.wrap(config), config.size, output)
    }

    private fun annexB(units: List<ByteArray>): ByteArray = units.fold(ByteArray(0)) { bytes, nal -> bytes + byteArrayOf(0, 0, 0, 1) + nal }

    private data class Message(
        val opcode: Int,
        val header: ByteArray,
        val body: ByteArray,
    )

    private fun readMessages(bytes: ByteArray): List<Message> {
        val messages = ArrayList<Message>()
        var offset = 0
        while (offset + HEADER_LEN <= bytes.size) {
            val header = bytes.copyOfRange(offset, offset + HEADER_LEN)
            val bodySize = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
            offset += HEADER_LEN
            require(bodySize >= 0 && offset + bodySize <= bytes.size) { "truncated message body ${bodySize}B" }
            val body = bytes.copyOfRange(offset, offset + bodySize)
            offset += bodySize
            messages += Message(header[4].toInt() and 0xFF, header, body)
        }
        return messages
    }

    private fun openFrame(
        message: Message,
        counter: Long,
    ): ByteArray = AirPlayCrypto.chachaOpen(key, AirPlayCrypto.nonce64(counter), message.body, message.header)

    private fun nalTypes(plain: ByteArray): List<Int> {
        val types = ArrayList<Int>()
        var offset = 0
        while (offset + 4 <= plain.size) {
            val length = ByteBuffer.wrap(plain, offset, 4).int
            offset += 4
            if (length <= 0 || offset + length > plain.size) break
            types += plain[offset].toInt() and 0x1F
            offset += length
        }
        return types
    }

    private companion object {
        const val HEADER_LEN = 128
    }
}
