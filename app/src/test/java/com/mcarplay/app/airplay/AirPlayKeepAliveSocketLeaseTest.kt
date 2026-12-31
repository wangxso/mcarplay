package com.mcarplay.app.airplay

import com.mcarplay.app.audio.AudioSender
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.SocketProvider
import com.mcarplay.app.session.RealAttemptScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** keepAlive UDP 的 SocketLease 接线：默认关闭、开启走租约、绑定失败回退且只记一条诊断。 */
class AirPlayKeepAliveSocketLeaseTest {
    @Test(timeout = 10_000L)
    fun keepAliveUsesLeaseSocketAndClosesOnTeardown() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { peer ->
            peer.soTimeout = 2_000
            AirPlayRecordLifecycleTest.Peer().use { rtsp ->
                val provider = RecordingProvider()
                val logs = CopyOnWriteArrayList<String>()
                val lease = SocketLease(provider, logs::add)
                val client = AirPlayClient(endpoint(rtsp.port), log = { logs += it }, socketLease = lease)
                try {
                    assertTrue(client.reconnect())
                    client.startKeepAlive("127.0.0.1", peer.localPort)
                    val packet = DatagramPacket(ByteArray(16), 16)
                    peer.receive(packet)
                    assertEquals(4, packet.length)
                    assertEquals(1, provider.udpCalls.get())
                    assertEquals(1, logs.count { it == "NETWORK: socket lease active vpn=false" })
                } finally {
                    client.close()
                    lease.close()
                    lease.close()
                }
                assertTrue("teardown 后 keepAlive 租约 Socket 必须关闭", provider.sockets.all { it.isClosed })
            }
        }
    }

    @Test(timeout = 10_000L)
    fun keepAliveBindFailureFallsBackToUnboundSocketWithSingleDiagnostic() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { peer ->
            peer.soTimeout = 2_000
            AirPlayRecordLifecycleTest.Peer().use { rtsp ->
                val provider = RecordingProvider(failure = SocketException("Operation not permitted"))
                val logs = CopyOnWriteArrayList<String>()
                val lease = SocketLease(provider, logs::add, vpnActive = { true })
                val client = AirPlayClient(endpoint(rtsp.port), log = { logs += it }, socketLease = lease)
                val afterControl: Int
                try {
                    assertTrue(client.reconnect())
                    assertEquals(1, logs.count { it == "NETWORK: socket lease active vpn=true" })
                    afterControl = logs.size
                    client.startKeepAlive("127.0.0.1", peer.localPort)
                    val packet = DatagramPacket(ByteArray(16), 16)
                    peer.receive(packet)
                    assertEquals("绑定失败回退未绑定 Socket 后 keepAlive 仍应发出", 4, packet.length)
                } finally {
                    client.close()
                    lease.close()
                }
                assertEquals(1, logs.count { it.contains("NETWORK: socket lease bind_failed") })
                assertTrue(logs.any { it.contains("kind=udp reason=eperm vpn=true") })
                assertTrue(logs.drop(afterControl).none { it.contains("socket lease active") })
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseClosedBeforeKeepAliveSendDoesNotRecordLivenessError() {
        val sendEntered = CountDownLatch(1)
        val closeOnSend = CloseOnSendDatagramSocket(sendEntered)
        val logs = CopyOnWriteArrayList<String>()
        val provider =
            object : SocketProvider {
                override fun tcp(): Socket = Socket()

                override fun udp(): DatagramSocket = closeOnSend

                override fun bind(socket: Socket) = Unit

                override fun bind(socket: DatagramSocket) = Unit
            }
        val lease = SocketLease(provider, logs::add)
        AirPlayRecordLifecycleTest.Peer().use { rtsp ->
            val client = AirPlayClient(endpoint(rtsp.port), log = { logs += it }, socketLease = lease)
            try {
                assertTrue(client.reconnect())
                client.startKeepAlive("127.0.0.1", 9)
                assertTrue("keepAlive 应尝试发送一次", sendEntered.await(2, TimeUnit.SECONDS))
                Thread.sleep(150L)
                val udpChannel = client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]
                assertEquals("租约 teardown 关闭本地 Socket 不得记录 liveness 错误", 0, udpChannel?.errorCount ?: 0)
                assertTrue(udpChannel?.lastDetail != "Socket closed")
                assertTrue(logs.none { it.contains("AIRPLAY: keepAlive 结束") })
            } finally {
                client.close()
                lease.close()
            }
            assertTrue(closeOnSend.isClosed)
        }
    }

    @Test(timeout = 15_000L)
    fun leaseTeardownDuringActiveAudioAndKeepAliveProducesNoPseudoErrors() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { dataReceiver ->
            DatagramSocket(0, loopback).use { syncReceiver ->
                dataReceiver.soTimeout = 2_000
                syncReceiver.soTimeout = 2_000
                val logs = CopyOnWriteArrayList<String>()
                val realSockets = CopyOnWriteArrayList<DatagramSocket>()
                val closeOnSend = CloseOnSendDatagramSocket(CountDownLatch(1))
                var calls = 0
                val provider =
                    object : SocketProvider {
                        override fun tcp(): Socket = Socket()

                        override fun udp(): DatagramSocket {
                            calls++
                            return if (calls <= 2) {
                                DatagramSocket(0, loopback).also { realSockets += it }
                            } else {
                                closeOnSend
                            }
                        }

                        override fun bind(socket: Socket) = Unit

                        override fun bind(socket: DatagramSocket) = Unit
                    }
                val lease = SocketLease(provider, logs::add)
                val scope = RealAttemptScope("combined-lease-teardown", null)
                scope.own(lease)
                AirPlayRecordLifecycleTest.Peer().use { rtsp ->
                    val client = AirPlayClient(endpoint(rtsp.port), log = { logs += it }, socketLease = lease)
                    val sender =
                        AudioSender(
                            host = "127.0.0.1",
                            dataPort = dataReceiver.localPort,
                            streamKey = ByteArray(32) { 1 },
                            log = { logs += it },
                            controlPort = syncReceiver.localPort,
                            socketLease = lease,
                        )
                    try {
                        assertTrue(client.reconnect())
                        assertTrue(sender.startExternalSource())
                        assertEquals(2, calls)
                        sender.submitExternalPcm(ByteArray(AudioSender.PACKET_BYTES))
                        dataReceiver.receive(DatagramPacket(ByteArray(4096), 4096))
                        client.startKeepAlive("127.0.0.1", 9)
                        val deadline = System.nanoTime() + 2_000_000_000L
                        while (System.nanoTime() < deadline && calls < 3) Thread.sleep(10L)
                        assertEquals("keepAlive 应使用同一租约创建第三个 Socket", 3, calls)
                        // 模拟 disconnect：cancelActive 先关闭 scope-owned 租约，早于有序停止。
                        scope.cancel(DiagnosticCode.USER_STOP)
                        Thread.sleep(250L)
                        assertTrue(
                            "teardown 后不得产生伪 UDP 发送错误日志",
                            logs.none { it.contains("AUDIO: UDP 发送失败") || it.contains("AUDIO: UDP 持续发送失败") },
                        )
                        assertTrue("teardown 后不得产生伪同步包错误日志", logs.none { it.contains("AUDIO: 同步包发送失败") })
                        assertTrue("teardown 后不得产生伪 keepAlive 结束日志", logs.none { it.contains("AIRPLAY: keepAlive 结束") })
                        val udpChannel = client.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.UDP_KEEPALIVE]
                        assertEquals("teardown 后不得记录 keepAlive liveness 错误", 0, udpChannel?.errorCount ?: 0)
                    } finally {
                        scope.cancel(DiagnosticCode.USER_STOP)
                        client.close()
                        sender.stopExternalSource()
                        sender.stopExternalSource()
                        lease.close()
                    }
                    assertTrue(realSockets.all { it.isClosed })
                    assertTrue(closeOnSend.isClosed)
                }
            }
        }
    }

    private fun endpoint(port: Int): Iap2SenderSession.CarPlayEndpoint =
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "lease-test",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = port,
            deviceIdentifier = null,
            publicKey = null,
            sourceVersion = "320.17.7",
            ipAddresses = listOf("127.0.0.1"),
        )

    private class CloseOnSendDatagramSocket(
        private val onSend: CountDownLatch? = null,
    ) : DatagramSocket(null as SocketAddress?) {
        @Volatile
        private var closedOnSend = false

        override fun send(p: DatagramPacket) {
            onSend?.countDown()
            closedOnSend = true
            throw SocketException("Socket closed")
        }

        override fun isClosed(): Boolean = closedOnSend || super.isClosed()

        override fun close() {
            closedOnSend = true
            super.close()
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
}
