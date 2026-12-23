package com.mcarplay.app.airplay

import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.SocketProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** 计时服务：NTP 编码往返 + 请求应答构造（对照 catplay rtcp_timesync.rs 的线格式）。 */
class TimingServerTest {
    @Test
    fun ntpEncodingRoundTrips() {
        val values = listOf(0L, 123_456_789L, 999_999_999L, 1_000_000_000L, 12_345_678_901_234L)
        for (nanos in values) {
            val packed = ByteBuffer.wrap(TimingServer.ntpFromNanos(nanos)).long
            val secs = packed shr 32
            val fracNanos = ((packed and 0xFFFF_FFFFL) * 1_000_000_000L) shr 32
            val back = secs * 1_000_000_000L + fracNanos
            // 分数位定点化有截断：catplay 同款测试允许 ±1ns
            assertTrue("nanos=$nanos back=$back", Math.abs(back - nanos) <= 1)
        }
    }

    @Test
    fun ntpNowUsesNtpEpoch() {
        // 使用 NTP 纪元，同时覆盖 DiPlay 对较短 BigInteger 编码越界的兼容场景。
        val packed = ByteBuffer.wrap(TimingServer.ntpNow()).long
        val secs = packed ushr 32
        val expected = System.currentTimeMillis() / 1000L + 2_208_988_800L
        assertTrue("packed=$packed", packed < 0)
        assertTrue("secs=$secs expected=$expected", Math.abs(secs - expected) <= 2)
    }

    @Test
    fun respondsToTimesyncRequestEchoingT3() {
        val request = ByteArray(32)
        request[0] = (2 shl 6).toByte()
        request[1] = 0xD2.toByte()
        request[2] = 0
        request[3] = 7
        val clientNanos = 987_654_321L
        val packed = ByteBuffer.wrap(TimingServer.ntpFromNanos(clientNanos)).long
        for (index in 0 until 8) {
            request[24 + index] = (packed ushr (8 * (7 - index))).toByte()
        }

        val response = TimingServer.buildResponse(request, nowNanos = 5_000_000_000L)
        assertNotNull(response)
        response!!
        assertEquals(32, response.size)
        assertEquals((2 shl 6).toByte(), response[0])
        assertEquals(0xD3.toByte(), response[1])
        assertEquals(7, ((response[2].toInt() and 0xFF) shl 8) or (response[3].toInt() and 0xFF))
        // t1 = 回显请求的 t3
        assertArrayEquals(request.copyOfRange(24, 32), response.copyOfRange(8, 16))
        // t2 = t3 = 本地 5s 的 NTP 编码
        val expected = TimingServer.ntpFromNanos(5_000_000_000L)
        assertArrayEquals(expected, response.copyOfRange(16, 24))
        assertArrayEquals(expected, response.copyOfRange(24, 32))
    }

    @Test
    fun legacyTimingServerStartsWithoutLeaseDiagnostics() {
        val logs = CopyOnWriteArrayList<String>()
        val server = TimingServer(logs::add)
        try {
            assertTrue(server.start())
            assertTrue(server.port > 0)
            assertNotNull(roundTrip(server.port))
        } finally {
            server.stop()
        }
        assertTrue(logs.none { it.contains("socket lease") })
    }

    @Test
    fun leaseBackedTimingServerUsesProviderSocketAndAnswersTimesync() {
        val provider = RecordingProvider()
        val logs = CopyOnWriteArrayList<String>()
        val lease = SocketLease(provider, logs::add)
        val server = TimingServer(logs::add, lease)
        try {
            assertTrue(server.start())
            assertEquals(1, provider.udpCalls.get())
            assertEquals(1, logs.count { it == "NETWORK: socket lease active vpn=false" })
            val response = roundTrip(server.port)
            assertNotNull(response)
            assertEquals(0xD3.toByte(), response!![1])
        } finally {
            server.stop()
            lease.close()
        }
        assertTrue("租约关闭后时序 Socket 必须全部关闭", provider.sockets.all { it.isClosed })
    }

    @Test
    fun leaseBindFailureFallsBackToUnboundSocketWithSingleDiagnostic() {
        val provider = RecordingProvider(failure = SocketException("Operation not permitted"))
        val logs = CopyOnWriteArrayList<String>()
        val lease = SocketLease(provider, logs::add, vpnActive = { true })
        val server = TimingServer(logs::add, lease)
        try {
            assertTrue(server.start())
            assertTrue("回退未绑定 Socket 后时序端口仍应可用", server.port > 0)
            assertNotNull(roundTrip(server.port))
        } finally {
            server.stop()
            lease.close()
        }
        assertEquals(1, logs.count { it.contains("NETWORK: socket lease bind_failed") })
        assertTrue(logs.any { it.contains("kind=udp reason=eperm vpn=true") })
        assertTrue(logs.none { it.contains("socket lease active") })
    }

    private fun roundTrip(port: Int): ByteArray? {
        val request = ByteArray(32)
        request[0] = (2 shl 6).toByte()
        request[1] = 0xD2.toByte()
        request[3] = 7
        val packed = ByteBuffer.wrap(TimingServer.ntpFromNanos(123_456_789L)).long
        for (index in 0 until 8) {
            request[24 + index] = (packed ushr (8 * (7 - index))).toByte()
        }
        val loopback = InetAddress.getByName("127.0.0.1")
        return DatagramSocket(0, loopback).use { client ->
            client.soTimeout = 2_000
            client.send(DatagramPacket(request, request.size, loopback, port))
            val response = DatagramPacket(ByteArray(64), 64)
            runCatching { client.receive(response) }.getOrNull()?.let { response.data.copyOf(response.length) }
        }
    }

    private class RecordingProvider(
        private val failure: Exception? = null,
    ) : SocketProvider {
        val sockets = CopyOnWriteArrayList<DatagramSocket>()
        val udpCalls = AtomicInteger()

        override fun tcp(): Socket = Socket()

        override fun udp(): DatagramSocket {
            udpCalls.incrementAndGet()
            failure?.let { throw it }
            return DatagramSocket(0, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        }

        override fun bind(socket: Socket) = Unit

        override fun bind(socket: DatagramSocket) = Unit
    }

    @Test
    fun rejectsNonTimesyncPackets() {
        assertNull(TimingServer.buildResponse(ByteArray(8), 0))
        assertNull(TimingServer.buildResponse(ByteArray(32), 0)) // 全零：version=0

        val badVersion = ByteArray(32)
        badVersion[0] = (3 shl 6).toByte()
        badVersion[1] = 0xD2.toByte()
        assertNull(TimingServer.buildResponse(badVersion, 0))

        val responsePt = ByteArray(32)
        responsePt[0] = (2 shl 6).toByte()
        responsePt[1] = 0xD3.toByte() // 应答类型不该被再应答
        assertNull(TimingServer.buildResponse(responsePt, 0))
    }
}
