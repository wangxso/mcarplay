package com.mcarplay.app.transport

import com.mcarplay.app.iap2.Iap2LinkEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class Iap2LinkChannelRestartTest {
    @Test(timeout = 5_000)
    fun bluetoothResponderClosesWhenPeerLeavesBeforeSyn() {
        val pair = InMemoryStreamPair()
        Iap2LinkChannel(pair.sideA, role = Iap2LinkChannel.Role.RESPONDER).use { phone ->
            val marker = Iap2LinkEngine.MARKER
            pair.sideB.write(marker)
            val reply = ByteArray(128)
            val size = pair.sideB.read(reply)
            assertEquals(marker.size, size)
            assertArrayEquals(marker, reply.copyOf(size))
            assertFalse(phone.awaitReady(0))

            pair.sideB.close()
            assertTrue(phone.awaitTerminated(1_000))
            assertFalse(phone.awaitReady(0))
        }
    }

    @Test
    fun newSynClosesTheChannelAndSurfacesTheRestartReason() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-restart")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-restart")
        try {
            assertTrue(phoneChannel.awaitReady(5_000))
            assertTrue(accessoryChannel.awaitReady(5_000))
            // 链路先承载一条控制消息：此后的新 SYN 不再可能只是协商期重试
            // （协商期同表重试应重新回显，见 Iap2LinkEngineTest）。
            assertTrue(phoneChannel.sendControl(byteArrayOf(9, 9, 9)))
            assertNotNull("控制消息应先送达", accessoryChannel.recvControl(2_000))

            // 车机侧用新的 SYN 序号重开协商。链路必须明确终止，而不是让上层请求
            // 继续排队到未确认超时。
            pair.sideB.write(synFrame(peerSequence = 161))

            assertTrue("新 SYN 应关闭旧链路", phoneChannel.awaitTerminated(2_000))
            assertTrue(
                "关闭原因必须可被上层看到：${phoneChannel.terminationReason}",
                phoneChannel.terminationReason?.contains("restarted iAP2 negotiation") == true,
            )
            assertFalse("旧链路不能继续发送", phoneChannel.sendControl(byteArrayOf(1, 2, 3)))
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
        }
    }

    /** Construct a marker + SYN frame with a changed sequence and repaired header checksum. */
    private fun synFrame(peerSequence: Int): ByteArray {
        val template = Iap2LinkEngine()
        template.start(0)
        val raw = template.takeOutput()
        val synOffset = Iap2LinkEngine.MARKER.size
        raw[synOffset + 5] = peerSequence.toByte()
        var sum = 0
        for (index in synOffset until synOffset + 8) sum += raw[index].toInt() and 0xFF
        raw[synOffset + 8] = (-sum and 0xFF).toByte()
        return raw
    }

    /**
     * 通道构造参数必须真正落到引擎上（不能因同名属性遮蔽变成自赋值）：
     * 用脚本化对端验证 NORMAL 态 marker 连发确实收到 marker+SYN，且对端新 SYN 经 ACK 回显后计入 peerRestarts。
     */
    @Test(timeout = 5_000)
    fun channelPropagatesRenegotiateFlagAndSurfacesPeerRestarts() {
        val pair = InMemoryStreamPair()
        val logs = CopyOnWriteArrayList<String>()
        Iap2LinkChannel(
            pair.sideA,
            role = Iap2LinkChannel.Role.RESPONDER,
            renegotiateOnPeerMarker = true,
            log = { logs += it },
        ).use { phone ->
            // 1) 蓝牙响应方开场不发字节：对端 marker 探测，手机原样回 marker。
            pair.sideB.write(Iap2LinkEngine.MARKER)
            assertArrayEquals("对端探测 marker 应原样回显", Iap2LinkEngine.MARKER, readChunk(pair.sideB))

            // 2) 对端发 marker + SYN(161)：手机回 marker + 回显 SYN|ACK。
            pair.sideB.write(synFrame(peerSequence = 161))
            val firstEcho = parseFrames(readChunk(pair.sideB)).single { it.control == 0xC0 }

            // 3) 对端 ACK 回显 → 链路进入 NORMAL。
            pair.sideB.write(ackFrame(firstEcho.sequence))
            assertTrue("回显被 ACK 后链路应就绪", phone.awaitReady(2_000))

            // 4) NORMAL 态连发两个 marker：启用开关的通道必须回 marker + SYN。
            pair.sideB.write(Iap2LinkEngine.MARKER + Iap2LinkEngine.MARKER)
            val renegotiationReply = readChunk(pair.sideB)
            assertArrayEquals(
                "重协商回复以 marker 开头",
                Iap2LinkEngine.MARKER,
                renegotiationReply.copyOfRange(0, Iap2LinkEngine.MARKER.size),
            )
            val renegotiationSyn = parseFrames(renegotiationReply).single { it.control == 0x80 }
            assertEquals("对端 SYN 是 161，重协商 SYN 必须用新序号", (firstEcho.sequence + 1) and 0xFF, renegotiationSyn.sequence)
            assertEquals("仅回 marker+SYN 还不算代际切换", 0, phone.peerRestarts)

            // 5) 对端新 SYN(200) → 采纳并回显；对端 ACK 该回显后 peerRestarts = 1。
            pair.sideB.write(synFrame(peerSequence = 200))
            val newEcho = parseFrames(readChunk(pair.sideB)).single { it.control == 0xC0 }
            assertEquals(200, newEcho.ack)
            pair.sideB.write(ackFrame(newEcho.sequence))
            waitUntil(2_000) { phone.peerRestarts == 1 }
            assertEquals(1, phone.peerRestarts)
            assertTrue("重协商不应拆链", phone.isAlive)
            assertTrue(
                "日志应记录代际事件：$logs",
                logs.any { it.contains("对端重建 iAP2 链路代际 #1") },
            )
        }
    }

    private fun readChunk(stream: DuplexStream): ByteArray {
        val buffer = ByteArray(512)
        val size = stream.read(buffer)
        return buffer.copyOf(size)
    }

    private data class ParsedFrame(
        val control: Int,
        val sequence: Int,
        val ack: Int,
    )

    private fun parseFrames(bytes: ByteArray): List<ParsedFrame> {
        val frames = ArrayList<ParsedFrame>()
        var offset = 0
        while (offset + Iap2LinkEngine.HEADER_BYTES <= bytes.size) {
            if (bytes[offset] != 0xFF.toByte() || bytes[offset + 1] != 0x5A.toByte()) {
                offset++
                continue
            }
            val length = ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)
            frames +=
                ParsedFrame(
                    control = bytes[offset + 4].toInt() and 0xFF,
                    sequence = bytes[offset + 5].toInt() and 0xFF,
                    ack = bytes[offset + 6].toInt() and 0xFF,
                )
            offset += length
        }
        return frames
    }

    private fun ackFrame(ack: Int): ByteArray {
        val frame = ByteArray(Iap2LinkEngine.HEADER_BYTES)
        frame[0] = 0xFF.toByte()
        frame[1] = 0x5A
        frame[3] = Iap2LinkEngine.HEADER_BYTES.toByte()
        frame[4] = 0x40
        frame[6] = ack.toByte()
        var sum = 0
        for (index in 0 until Iap2LinkEngine.HEADER_BYTES - 1) sum += frame[index].toInt() and 0xFF
        frame[Iap2LinkEngine.HEADER_BYTES - 1] = (-sum and 0xFF).toByte()
        return frame
    }

    private fun waitUntil(
        timeoutMillis: Long,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() >= deadline) error("condition not met within ${timeoutMillis}ms")
            Thread.sleep(5)
        }
    }
}
