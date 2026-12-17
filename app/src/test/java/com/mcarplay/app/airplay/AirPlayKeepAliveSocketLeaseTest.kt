package com.mcarplay.app.airplay

import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.SocketProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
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
                try {
                    assertTrue(client.reconnect())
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
                assertTrue(logs.none { it.contains("socket lease active") })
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
