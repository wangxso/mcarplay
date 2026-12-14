package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.DatagramSocket
import java.net.Socket
import java.net.SocketException

class SocketLeaseTest {
    @Test
    fun legacyProviderUsesRawSocketsAndLogsNothing() {
        val logs = mutableListOf<String>()
        val lease = SocketLease(provider = null, log = logs::add)

        val tcp = lease.tcp()
        val udp = lease.udp()
        assertFalse(tcp.isClosed)
        assertFalse(udp.isClosed)

        lease.close()
        assertTrue(tcp.isClosed)
        assertTrue(udp.isClosed)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun networkProviderCreatesAndTracksSockets() {
        val provider = FakeProvider()
        val logs = mutableListOf<String>()
        val lease = SocketLease(provider, logs::add)

        assertSame(provider.tcpSocket, lease.tcp())
        assertSame(provider.udpSocket, lease.udp())
        assertEquals(1, provider.tcpCalls)
        assertEquals(1, provider.udpCalls)
        assertEquals(1, logs.count { it == "NETWORK: socket lease active vpn=false" })

        lease.close()
        assertTrue(provider.tcpSocket.isClosed)
        assertTrue(provider.udpSocket.isClosed)
    }

    @Test
    fun tcpBindFailureFallsBackToUnboundSocketAndDeduplicates() {
        val provider = FakeProvider(tcpFailure = SocketException("Operation not permitted"))
        val logs = mutableListOf<String>()
        val lease = SocketLease(provider, logs::add, vpnActive = { true })

        val first = lease.tcp()
        val second = lease.tcp()
        assertFalse(first.isClosed)
        assertFalse(second.isClosed)
        assertEquals(2, provider.tcpCalls)
        assertEquals(1, logs.count { it.contains("reason=eperm") })
        assertTrue(logs.any { it.contains("kind=tcp") && it.contains("vpn=true") })

        lease.close()
        assertTrue(first.isClosed)
        assertTrue(second.isClosed)
    }

    @Test
    fun udpSecurityFailureMapsToSecurity() {
        val logs = mutableListOf<String>()
        val lease = SocketLease(FakeProvider(udpFailure = SecurityException("denied")), logs::add)

        val udp = lease.udp()
        assertFalse(udp.isClosed)
        assertTrue(logs.any { it.contains("kind=udp reason=security") })
        lease.close()
        assertTrue(udp.isClosed)
    }

    @Test
    fun unreachableAndGenericFailuresMapToStableReasons() {
        val unreachableLogs = mutableListOf<String>()
        SocketLease(FakeProvider(tcpFailure = SocketException("Network is unreachable")), unreachableLogs::add).use { it.tcp() }
        assertTrue(unreachableLogs.any { it.contains("reason=network_unreachable") })

        val socketLogs = mutableListOf<String>()
        SocketLease(FakeProvider(udpFailure = IOException("boom")), socketLogs::add).use { it.udp() }
        assertTrue(socketLogs.any { it.contains("reason=socket") })

        val otherLogs = mutableListOf<String>()
        SocketLease(FakeProvider(tcpFailure = IllegalStateException("boom")), otherLogs::add).use { it.tcp() }
        assertTrue(otherLogs.any { it.contains("reason=other") })
    }

    @Test
    fun bindExistingSocketReportsFailureWithoutOwningIt() {
        val provider = FakeProvider(bindTcpFailure = SocketException("Operation not permitted"))
        val logs = mutableListOf<String>()
        val lease = SocketLease(provider, logs::add)
        val socket = Socket()

        assertFalse(lease.bind(socket))
        assertEquals(1, provider.bindTcpCalls)
        assertFalse(socket.isClosed)
        assertTrue(logs.any { it.contains("bind_failed kind=tcp reason=eperm") })

        socket.close()
        assertTrue(socket.isClosed)
    }

    @Test
    fun bindExistingDatagramSocketReportsUdpFailure() {
        val provider = FakeProvider(bindUdpFailure = SocketException("Network is unreachable"))
        val logs = mutableListOf<String>()
        val lease = SocketLease(provider, logs::add)
        val socket = DatagramSocket(null)

        assertFalse(lease.bind(socket))
        assertEquals(1, provider.bindUdpCalls)
        assertFalse(socket.isClosed)
        assertTrue(logs.any { it.contains("bind_failed kind=udp reason=network_unreachable") })

        socket.close()
    }

    @Test
    fun successfulBindLogsActiveOnce() {
        val provider = FakeProvider()
        val logs = mutableListOf<String>()
        val lease = SocketLease(provider, logs::add)
        val first = Socket()
        val second = Socket()

        assertTrue(lease.bind(first))
        assertTrue(lease.bind(second))
        assertEquals(1, logs.count { it.contains("socket lease active") })

        first.close()
        second.close()
    }

    @Test
    fun closeIsIdempotentAndLateSocketsAreClosed() {
        val provider = FakeProvider()
        val logs = mutableListOf<String>()
        val lease = SocketLease(provider, logs::add)
        val tcp = lease.tcp()
        val udp = lease.udp()

        lease.close()
        lease.close()
        assertTrue(tcp.isClosed)
        assertTrue(udp.isClosed)

        val activeLogs = logs.count { it.contains("socket lease active") }
        val late = lease.tcp()
        assertTrue(late.isClosed)
        assertEquals(activeLogs, logs.count { it.contains("socket lease active") })
    }

    @Test
    fun vpnProbeFailureDoesNotBreakDiagnostics() {
        val logs = mutableListOf<String>()
        val lease =
            SocketLease(
                FakeProvider(tcpFailure = SocketException("Operation not permitted")),
                logs::add,
                vpnActive = { throw IllegalStateException("vpn probe failed") },
            )

        val socket = lease.tcp()
        assertTrue(logs.any { it.contains("reason=eperm") && it.contains("vpn=false") })
        lease.close()
        assertTrue(socket.isClosed)
    }

    private class FakeProvider(
        val tcpSocket: Socket = Socket(),
        val udpSocket: DatagramSocket = DatagramSocket(null),
        private val tcpFailure: Exception? = null,
        private val udpFailure: Exception? = null,
        private val bindTcpFailure: Exception? = null,
        private val bindUdpFailure: Exception? = null,
    ) : SocketProvider {
        var tcpCalls = 0
        var udpCalls = 0
        var bindTcpCalls = 0
        var bindUdpCalls = 0

        override fun tcp(): Socket {
            tcpCalls++
            tcpFailure?.let { throw it }
            return tcpSocket
        }

        override fun udp(): DatagramSocket {
            udpCalls++
            udpFailure?.let { throw it }
            return udpSocket
        }

        override fun bind(socket: Socket) {
            bindTcpCalls++
            bindTcpFailure?.let { throw it }
        }

        override fun bind(socket: DatagramSocket) {
            bindUdpCalls++
            bindUdpFailure?.let { throw it }
        }
    }
}
