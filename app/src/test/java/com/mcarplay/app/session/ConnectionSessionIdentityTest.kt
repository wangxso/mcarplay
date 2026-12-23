package com.mcarplay.app.session

import android.content.Context
import com.mcarplay.app.SessionHandoffOwnership
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2SenderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A1/A2：同一 scope 的两个 client、同一 client 的旧 generation 必须保持为独立归属维度。 */
@RunWith(RobolectricTestRunner::class)
class ConnectionSessionIdentityTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val observation = ReceiverObservation(binding = "test-binding", epoch = 4, session = 7)

    @Test
    fun a1PublishingBKeepsBothClientsBoundToTheSameLiveScopeWhileOnlyBIsCurrent() {
        val registry = AttemptRegistry()
        val slot = FakeClientSlot()
        val session =
            ConnectionSession(
                registry = registry,
                handoff = SessionHandoffOwnership(AtomicBoolean(false)),
                clientSlot = slot,
                bluetooth = FakeBluetoothRequests(),
            )
        val scope = RealAttemptScope("attempt-a1", observation)
        val attempt = session.activateAttempt(input(), scope)
        val clientA = client(observation)
        val clientB = client(observation)

        session.publishClient(attempt, clientA)
        session.publishClient(attempt, clientB)

        assertSame(clientB, slot.current)
        assertFalse("A 的晚到回调不能通过身份门", session.isCurrentClient(clientA))
        assertTrue(session.isCurrentClient(clientB))
        assertTrue("发布 B 不取消同一轮 scope", scope.isActive)
        assertTrue(scope.isCurrent)
        assertSame("A→B 是同 scope 的合法两次发布，registry 必须保留两个映射", scope, registry.scopeForClient(clientA))
        assertSame(scope, registry.scopeForClient(clientB))

        clientA.close()
        clientB.close()
    }

    @Test
    fun a2SameClientKeepsIdentityAcrossReconnectWhileOldGenerationStaysStale() {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val accepted = CopyOnWriteArrayList<Socket>()
            val acceptedLatch = CountDownLatch(2)
            val acceptor =
                Thread {
                    repeat(2) {
                        runCatching {
                            server.accept().also {
                                accepted += it
                                acceptedLatch.countDown()
                            }
                        }
                    }
                }
            acceptor.isDaemon = true
            acceptor.start()

            val client = AirPlayClient(endpoint(observation, server.localPort), log = {})
            try {
                assertTrue(client.reconnect(2_000))
                val oldGeneration = client.connectionGeneration
                val registry = AttemptRegistry()
                val slot = FakeClientSlot()
                val session =
                    ConnectionSession(
                        registry = registry,
                        handoff = SessionHandoffOwnership(AtomicBoolean(false)),
                        clientSlot = slot,
                        bluetooth = FakeBluetoothRequests(),
                    )
                val scope = RealAttemptScope("attempt-a2", observation)
                val attempt = session.activateAttempt(input(), scope)
                session.publishClient(attempt, client)

                client.close()
                assertTrue(client.reconnect(2_000))
                assertTrue(acceptedLatch.await(2, TimeUnit.SECONDS))

                assertTrue("对象身份仍属于当前 client", session.isCurrentClient(client))
                assertSame("close/reconnect 不得改写已发布的 client 槽", client, slot.current)
                assertSame("close/reconnect 不得摘掉 registry 绑定", scope, registry.scopeForClient(client))
                assertFalse("旧连接代际必须独立失效", client.isConnectionCurrent(oldGeneration))
                assertTrue(client.isConnectionCurrent(client.connectionGeneration))
            } finally {
                client.close()
                accepted.forEach { runCatching { it.close() } }
            }
        }
    }

    @Test
    fun sessionRoundTokenAdvancesOnlyAtExplicitBoundaries() {
        val session =
            ConnectionSession(
                registry = AttemptRegistry(),
                handoff = SessionHandoffOwnership(AtomicBoolean(false)),
                clientSlot = FakeClientSlot(),
                bluetooth = FakeBluetoothRequests(),
            )
        assertEquals(0L, session.roundToken())
        assertEquals(1L, session.beginRound())
        assertEquals(1L, session.roundToken())
        assertEquals(2L, session.beginRound())
        assertEquals(2L, session.roundToken())
    }

    @Test
    fun activateDetachAndIdentityQueriesUseOnlyTheExistingSlots() {
        val registry = AttemptRegistry()
        val slot = FakeClientSlot()
        val handoff = SessionHandoffOwnership(AtomicBoolean(false))
        val bluetooth = FakeBluetoothRequests()
        val session = ConnectionSession(registry, handoff, slot, bluetooth)
        val scope = RealAttemptScope("attempt-carrier", observation)
        val attempt = session.activateAttempt(input(), scope)

        assertSame(scope, attempt.scope)
        assertSame(scope, attempt.realScope)
        assertEquals("attempt-carrier", attempt.diagnosticAttempt)
        assertSame(scope, registry.activeScope())

        session.detachEmptyEndpointAttempt(attempt)
        registry.cancelActive(DiagnosticCode.USER_STOP)
        assertNull(registry.activeScope())
        assertTrue("空端点摘除只离开活跃槽，不取消 scope", scope.isActive)
        assertTrue(scope.isCurrent)

        val client = client(observation)
        session.publishClient(attempt, client)
        scope.supersede()
        assertTrue("client 身份判断不自动 AND scope 活跃度", session.isCurrentClient(client))
        assertSame(client, slot.current)

        session.retireBluetoothForPairingRetry()
        session.dropBluetoothAfterEndpointTimeout()
        assertEquals(1, bluetooth.pairingRetries)
        assertEquals(1, bluetooth.timeoutDrops)
        client.close()
    }

    @Test
    fun handoffCancellationKeepsScopeAndOwnershipAsSeparateLayers() {
        val registry = AttemptRegistry()
        val handoff = SessionHandoffOwnership(AtomicBoolean(false))
        val session = ConnectionSession(registry, handoff, FakeClientSlot(), FakeBluetoothRequests())
        val scope = RealAttemptScope("attempt-handoff", observation)
        val attempt = session.activateAttempt(input(), scope)

        assertTrue(handoff.begin(observation))
        assertFalse(session.handoffCancelled(attempt))

        handoff.release()
        assertTrue("活跃 scope 必须识别已释放的 handoff", session.handoffCancelled(attempt))

        assertTrue(handoff.begin(observation))
        scope.cancel(DiagnosticCode.USER_STOP)
        assertTrue("取消先短路，仍由本轮负责释放交接", session.handoffCancelled(attempt))

        handoff.release()
        assertTrue("有 scope 但无交接归属仍然取消", session.handoffCancelled(attempt))

        val activeScope = RealAttemptScope("attempt-handoff-active", observation)
        val activeAttempt = session.activateAttempt(input(), activeScope)
        val otherObservation = observation.copy(session = observation.session + 1)
        assertTrue(handoff.begin(otherObservation))
        assertTrue("活跃 scope 不得接受另一 observation 的 handoff", session.handoffCancelled(activeAttempt))
        handoff.release()
        assertTrue(handoff.begin(observation))
        assertFalse(session.handoffCancelled(activeAttempt))
        handoff.release()
    }

    private fun input(): AttemptInput =
        AttemptInput(
            context = context,
            endpoint = endpoint(observation),
            source = "test",
            peerAddress = null,
            verifiedCurrentNetwork = null,
            requireCurrentBinding = false,
            claimLease = null,
        )

    private fun client(observation: ReceiverObservation): AirPlayClient = AirPlayClient(endpoint(observation), log = {})

    private fun endpoint(
        observation: ReceiverObservation,
        port: Int = 7000,
    ): Iap2SenderSession.CarPlayEndpoint =
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "test-ssid",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = port,
            deviceIdentifier = null,
            publicKey = null,
            sourceVersion = null,
            ipAddresses = listOf("127.0.0.1"),
            observation = observation,
        )

    private class FakeClientSlot : CurrentClientSlot {
        override var current: AirPlayClient? = null
    }

    private class FakeBluetoothRequests : BluetoothDetachRequests {
        var pairingRetries: Int = 0
        var timeoutDrops: Int = 0

        override fun retireBluetoothForPairingRetry() {
            pairingRetries++
        }

        override fun dropBluetoothAfterEndpointTimeout() {
            timeoutDrops++
        }
    }
}
