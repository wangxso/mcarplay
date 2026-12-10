package com.mcarplay.app.transport

import com.mcarplay.app.iap2.Iap2LinkEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun newSynKeepsTheChannelAliveAndSurfacesTheRestartEvent() {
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

            // 车机侧用新的 SYN 序号重开协商。RFCOMM 与通道必须保留，并通过事件
            // 让上层在同一 socket 上重跑识别与 MFi。
            pair.sideB.write(synFrame(peerSequence = 161))

            val event = phoneChannel.recvLinkEvent(2_000)
            assertTrue(
                "重启原因必须可被上层看到：$event",
                event is Iap2LinkChannel.ReceiveEvent.NegotiationRestarted &&
                    event.reason.contains("restarted iAP2 negotiation"),
            )
            assertTrue("同一 RFCOMM 会话必须保持在线", phoneChannel.isAlive)
            assertFalse("通道不得因新 SYN 终止", phoneChannel.awaitTerminated(200))
            assertTrue("新代协商期间仍可向通道入队", phoneChannel.sendControl(byteArrayOf(1, 2, 3)))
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
}
