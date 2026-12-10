package com.mcarplay.app.transport

import com.mcarplay.app.iap2.Iap2LinkEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
        val phoneChannel =
            Iap2LinkChannel(
                pair.sideA,
                name = "phone-restart",
                allowInSessionRestart = true,
            )
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-restart")
        val restartProcessed = CountDownLatch(1)
        phoneChannel.afterNegotiationRestart = { restartProcessed.countDown() }
        try {
            assertTrue(phoneChannel.awaitReady(5_000))
            assertTrue(accessoryChannel.awaitReady(5_000))
            // 旧代控制帧先排入接收队列但尚未交付；新 SYN 到达后必须丢弃它。
            assertTrue(accessoryChannel.sendControl(byteArrayOf(9, 9, 9)))

            // 车机侧用新的 SYN 序号重开协商。RFCOMM 与通道必须保留，并通过事件
            // 让上层在同一 socket 上重跑识别与 MFi。
            accessoryChannel.restartNegotiationForTest()
            assertTrue(restartProcessed.await(2_000L, TimeUnit.MILLISECONDS))

            val event = phoneChannel.recvLinkEvent(2_000)
            assertTrue(
                "重启原因必须可被上层看到：$event",
                event is Iap2LinkChannel.ReceiveEvent.NegotiationRestarted &&
                    event.reason.contains("restarted iAP2 negotiation"),
            )
            assertTrue("同一 RFCOMM 会话必须保持在线", phoneChannel.isAlive)
            assertFalse("通道不得因新 SYN 终止", phoneChannel.awaitTerminated(200))
            assertNull("旧代控制帧不得跨代交付", phoneChannel.recvLinkEvent(0))
            assertTrue("新代协商必须先完成", phoneChannel.awaitReady(2_000))
            assertTrue("新代协商期间仍可向通道入队", phoneChannel.sendControl(byteArrayOf(1, 2, 3)))
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
        }
    }

    @Test
    fun defaultChannelStillClosesOnNewSynForConsumersWithoutReauthentication() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "wired-like-phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "wired-like-peer")
        try {
            assertTrue(phoneChannel.awaitReady(5_000))
            assertTrue(accessoryChannel.awaitReady(5_000))
            assertTrue(accessoryChannel.sendControl(byteArrayOf(7, 7, 7)))
            accessoryChannel.restartNegotiationForTest()

            assertTrue(phoneChannel.awaitTerminated(2_000))
            assertTrue(
                "默认通道必须保留 fail-fast，实际 ${phoneChannel.terminationReason}",
                phoneChannel.terminationReason?.contains("restarted iAP2 negotiation") == true,
            )
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
        }
    }
}
