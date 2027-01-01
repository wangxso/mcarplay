package com.mcarplay.app.net

import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.session.RealAttemptScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SocketLeaseTest {
    @Test
    fun closeFromVpnCallbackSuppressesStaleBindFailure() = checkStaleFailure(close = true)

    @Test
    fun mismatchFromVpnCallbackSuppressesStaleBindFailure() = checkStaleFailure(close = false)

    private fun checkStaleFailure(close: Boolean) {
        val provider = FakeProvider(tcpFailure = SocketException("EPERM"))
        val logs = mutableListOf<String>()
        lateinit var lease: SocketLease
        lease =
            SocketLease(VerifiedSocketProvider("wifi-a", provider), logs::add, vpnActive = {
                if (close) lease.close() else lease.observeCandidateNetwork("wifi-b")
                true
            })
        try {
            repeat(2) { lease.tcp().use { assertEquals(close, it.isClosed) } }
            assertEquals(1, provider.tcpCalls)
            assertEquals(if (close) emptyList() else listOf("NETWORK: socket lease skipped reason=network_mismatch"), logs)
        } finally {
            lease.close()
            provider.tcpSocket.close()
            provider.udpSocket.close()
        }
    }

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
    fun failureDeduplicatesAcrossKindsAndMismatchOnlyDisablesFutureBinds() {
        val failure = SocketException("Operation not permitted")
        val provider = FakeProvider(tcpFailure = failure, bindUdpFailure = failure)
        val logs = mutableListOf<String>()
        provider.tcpSocket.use {
            SocketLease(provider, logs::add, vpnActive = { true }).use { lease ->
                assertFalse(lease.tcp().isClosed)
                DatagramSocket(null).use { assertFalse(lease.bind(it)) }
                assertSame(provider.udpSocket, lease.udp())
                lease.observeCandidateNetwork(null)
                lease.observeCandidateNetwork(null)
                assertFalse(provider.udpSocket.isClosed)
                assertFalse(lease.tcp().isClosed)
                assertFalse(lease.udp() === provider.udpSocket)
                assertEquals(1, provider.tcpCalls)
                assertEquals(1, provider.udpCalls)
                assertEquals(1, provider.bindUdpCalls)
            }
        }
        assertTrue(provider.udpSocket.isClosed)
        assertEquals(
            listOf(
                "NETWORK: socket lease bind_failed kind=tcp reason=eperm vpn=true",
                "NETWORK: socket lease active vpn=true",
                "NETWORK: socket lease skipped reason=network_mismatch",
            ),
            logs,
        )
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

    @Test(timeout = 10_000L)
    fun concurrentCreateAndCloseClosesEveryTrackedSocket() {
        val provider = FreshSocketProvider()
        val logs = CopyOnWriteArrayList<String>()
        val lease = SocketLease(provider, logs::add)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val created = CopyOnWriteArrayList<AutoCloseable>()
        try {
            repeat(4) {
                pool.submit {
                    start.await(2, TimeUnit.SECONDS)
                    repeat(30) { index ->
                        val socket: AutoCloseable =
                            if (index % 2 == 0) lease.tcp() else lease.udp()
                        created += socket
                        if (index % 7 == 0) lease.close()
                    }
                }
            }
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        } finally {
            lease.close()
            lease.close()
            pool.shutdownNow()
        }
        assertEquals(120, created.size)
        assertTrue(
            "租约关闭后所有已创建 Socket 都必须关闭",
            created.all { socket ->
                when (socket) {
                    is Socket -> socket.isClosed
                    is DatagramSocket -> socket.isClosed
                    else -> false
                }
            },
        )
        assertTrue("active 行每轮最多一条", logs.count { it == "NETWORK: socket lease active vpn=false" } <= 1)
        lease.close()
    }

    @Test(timeout = 10_000L)
    fun concurrentBindFailuresLogOnlyOneLinePerLeaseAndFallBackEveryTime() {
        val logs = CopyOnWriteArrayList<String>()
        val provider =
            object : SocketProvider {
                override fun tcp(): Socket = Socket()

                override fun udp(): DatagramSocket = throw SocketException("Operation not permitted")

                override fun bind(socket: Socket) = Unit

                override fun bind(socket: DatagramSocket) = Unit
            }
        val lease = SocketLease(provider, logs::add, vpnActive = { true })
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val created = CopyOnWriteArrayList<DatagramSocket>()
        val receiver = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        try {
            repeat(4) {
                pool.submit {
                    start.await(2, TimeUnit.SECONDS)
                    repeat(15) {
                        created += lease.udp()
                    }
                }
            }
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(60, created.size)
            // 关闭租约之前回退 Socket 必须真实可收发，而不是只验证 close 后 isClosed。
            receiver.soTimeout = 1_000
            val payload = byteArrayOf(0x51, 0x52, 0x53)
            created.first().send(DatagramPacket(payload, payload.size, receiver.localAddress, receiver.localPort))
            val received = DatagramPacket(ByteArray(16), 16)
            receiver.receive(received)
            assertEquals(payload.size, received.length)
            assertTrue(payload.contentEquals(received.data.copyOf(received.length)))
        } finally {
            receiver.close()
            pool.shutdownNow()
            lease.close()
        }
        assertTrue("回退 Socket 必须可用直到租约关闭后统一关闭", created.all { it.isClosed })
        assertEquals(1, logs.count { it.contains("NETWORK: socket lease bind_failed") })
        assertTrue(logs.any { it.contains("kind=udp reason=eperm vpn=true") })
        assertTrue(logs.none { it.contains("socket lease active") })
    }

    @Test
    fun deferredProviderFallsBackToRawSocketUntilNetworkIsVerifiedThenCachesProvider() {
        val logs = mutableListOf<String>()
        var delegate: SocketProvider? = null
        var resolveCalls = 0
        val lease =
            SocketLease(
                provider = null,
                log = logs::add,
                providerResolver = {
                    resolveCalls++
                    delegate
                },
            )
        val first = lease.udp()
        assertFalse(first.isClosed)
        assertEquals(1, resolveCalls)
        assertTrue("解析不到已验证网络时不得输出实验日志", logs.isEmpty())

        val fake = FakeProvider()
        delegate = fake
        assertSame(fake.udpSocket, lease.udp())
        assertSame(fake.udpSocket, lease.udp())
        assertEquals("首个非 null provider 解析后缓存复用", 2, resolveCalls)
        assertEquals(2, fake.udpCalls)
        assertEquals(1, logs.count { it == "NETWORK: socket lease active vpn=false" })
        lease.close()
        assertTrue(first.isClosed)
        assertTrue(fake.udpSocket.isClosed)
    }

    @Test
    fun deferredProviderWithVpnActiveAndNoNetworkLogsStableBindFailedOnce() {
        val logs = mutableListOf<String>()
        val lease =
            SocketLease(
                provider = null,
                log = logs::add,
                vpnActive = { true },
                providerResolver = { null },
            )
        val first = lease.udp()
        val second = lease.udp()
        assertFalse(first.isClosed)
        assertFalse(second.isClosed)
        assertEquals(1, logs.count { it.contains("NETWORK: socket lease bind_failed") })
        assertTrue(logs.any { it.contains("kind=udp reason=network_unreachable vpn=true") })
        assertTrue(logs.none { it.contains("socket lease active") })
        lease.close()
        assertTrue(first.isClosed)
        assertTrue(second.isClosed)
    }

    @Test
    fun networkSocketProviderUdpUsesPrimaryBindWhenAllowed() {
        val ops = FakeNetworkOps()
        val provider = NetworkSocketProvider(ops)
        val socket = provider.udp()
        try {
            assertEquals(1, ops.bound.size)
            assertSame(ops.bound.single(), socket)
            assertFalse(socket.isClosed)
            assertTrue(socket.localPort > 0)
        } finally {
            socket.close()
        }
    }

    @Test
    fun networkSocketProviderUdpFallsBackToDeferredSocketAndBindsLocalPort() {
        val firstFailure = SocketException("Operation not permitted")
        val ops = FakeNetworkOps().apply { bindFailures += firstFailure }
        val provider = NetworkSocketProvider(ops)
        val socket = provider.udp()
        try {
            assertEquals(2, ops.bound.size)
            assertTrue("主路径失败的 DatagramSocket 必须关闭", ops.bound[0].isClosed)
            assertSame(ops.bound[1], socket)
            assertFalse(socket.isClosed)
            assertTrue("回退路径必须绑定本地端口", socket.localPort > 0)
        } finally {
            socket.close()
        }
    }

    @Test
    fun networkSocketProviderUdpClosesBothSocketsAndRethrowsWhenFallbackAlsoFails() {
        val firstFailure = SocketException("Operation not permitted")
        val secondFailure = SocketException("Network is unreachable")
        val ops = FakeNetworkOps().apply { bindFailures += listOf(firstFailure, secondFailure) }
        val provider = NetworkSocketProvider(ops)
        val thrown = runCatching { provider.udp() }.exceptionOrNull()
        assertTrue(thrown is SocketException)
        assertSame(secondFailure, thrown)
        assertTrue("回退异常必须保留主路径异常", thrown?.suppressed?.contains(firstFailure) == true)
        assertEquals(2, ops.bound.size)
        assertTrue("两条失败路径的 DatagramSocket 都必须关闭", ops.bound.all { it.isClosed })
    }

    @Test
    fun attemptScopeCancelAndSupersedeCloseOwnedLease() {
        val cancelLease = SocketLease(FreshSocketProvider(), {})
        val cancelScope = RealAttemptScope("lease-cancel", null)
        cancelScope.own(cancelLease)
        val cancelSocket = cancelLease.udp()
        assertFalse(cancelSocket.isClosed)
        cancelScope.cancel(DiagnosticCode.USER_STOP)
        assertTrue("scope.cancel 必须关闭 owned 租约 Socket", cancelSocket.isClosed)
        cancelScope.cancel(DiagnosticCode.USER_STOP)
        cancelLease.close()
        assertTrue(cancelSocket.isClosed)

        val supersedeLease = SocketLease(FreshSocketProvider(), {})
        val supersedeScope = RealAttemptScope("lease-supersede", null)
        supersedeScope.own(supersedeLease)
        val supersedeSocket = supersedeLease.tcp()
        assertFalse(supersedeSocket.isClosed)
        supersedeScope.supersede()
        assertTrue("scope.supersede 必须关闭 owned 租约 Socket", supersedeSocket.isClosed)
        supersedeLease.close()
        supersedeLease.close()
        assertTrue(supersedeSocket.isClosed)
    }

    @Test
    fun deferredProviderFailureLogsOnceAndFallsBackToRawSocket() {
        val logs = mutableListOf<String>()
        val lease =
            SocketLease(
                provider = null,
                log = logs::add,
                vpnActive = { true },
                providerResolver = { throw SocketException("Operation not permitted") },
            )
        val first = lease.udp()
        val second = lease.udp()
        assertFalse(first.isClosed)
        assertFalse(second.isClosed)
        assertEquals(1, logs.count { it.contains("NETWORK: socket lease bind_failed") })
        assertTrue(logs.any { it.contains("kind=udp reason=eperm vpn=true") })
        lease.close()
        assertTrue(first.isClosed)
        assertTrue(second.isClosed)
    }

    @Test
    fun bindAfterCloseIsRejectedWithoutCallingProviderOrLogging() {
        val provider = FreshSocketProvider()
        val logs = mutableListOf<String>()
        val lease = SocketLease(provider, logs::add)
        lease.close()
        val tcp = Socket()
        val udp = DatagramSocket(null)
        try {
            assertFalse(lease.bind(tcp))
            assertFalse(lease.bind(udp))
            assertEquals(0, provider.bindCalls.get())
            assertTrue(logs.isEmpty())
        } finally {
            tcp.close()
            udp.close()
        }
    }

    private class FreshSocketProvider : SocketProvider {
        val sockets = CopyOnWriteArrayList<AutoCloseable>()
        val bindCalls = AtomicInteger()

        override fun tcp(): Socket =
            Socket().also {
                sockets += it
            }

        override fun udp(): DatagramSocket =
            DatagramSocket(null).also {
                sockets += it
            }

        override fun bind(socket: Socket) {
            bindCalls.incrementAndGet()
        }

        override fun bind(socket: DatagramSocket) {
            bindCalls.incrementAndGet()
        }
    }

    private class FakeNetworkOps : NetworkSocketOps {
        val bound = mutableListOf<DatagramSocket>()
        val bindFailures = ArrayDeque<Exception?>()

        override fun createTcp(): Socket = Socket()

        override fun bind(socket: Socket) = Unit

        override fun bind(socket: DatagramSocket) {
            bound += socket
            bindFailures.removeFirstOrNull()?.let { throw it }
        }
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
