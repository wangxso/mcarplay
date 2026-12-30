package com.mcarplay.app.airplay

import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

class DefaultOffEventSocketLeaseTest {
    @Test
    fun immediateCloseAfterRegistrationIsSilent() = checkReaderFailure(closeClient = true)

    @Test
    fun failedInputAcquisitionUnregistersAndClosesWithoutReadStatistics() = checkReaderFailure(closeClient = false)

    @Test
    fun refusedEventConnectionKeepsOriginalFailure() {
        val result = capture(refuse = true)
        assertTrue(result.errors.isEmpty())
        assertFalse(result.registered)
        assertEquals(1, result.logs.count { it.startsWith("EVENT: 连接失败") })
        assertFalse(result.logs.any { it.contains("socket lease") || it.contains("已连接事件通道") })
    }

    private fun checkReaderFailure(closeClient: Boolean) {
        val result = capture(closeClient)
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertTrue(result.closed)
        assertFalse(result.registered)
        assertEquals(1, result.logs.count { it.startsWith("EVENT: ✓") })
        assertFalse(result.logs.toString(), result.logs.any { it.contains("读取结束") || it.contains("统计") || it.contains("socket lease") })
    }

    internal data class Result(
        val logs: List<String>,
        val errors: List<Throwable>,
        val closed: Boolean,
        val registered: Boolean,
    )

    internal fun capture(
        closeClient: Boolean = false,
        refuse: Boolean = false,
    ): Result =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            if (refuse) server.close()
            val logs = CopyOnWriteArrayList<String>()
            val errors = CopyOnWriteArrayList<Throwable>()
            val endpoint =
                CarPlayEndpoint(
                    ssid = "test",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = port,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = null,
                    ipAddresses = listOf("127.0.0.1"),
                )
            val client = AirPlayClient(endpoint, logs::add)
            val channel = AirPlayClient::class.java.getDeclaredField("eventCommandSocket").apply { isAccessible = true }
            var captured: Socket? = null
            val beforeReaderStart =
                object : InheritableThreadLocal<Boolean>() {
                    override fun childValue(parentValue: Boolean): Boolean {
                        val socket = channel.get(client) as? Socket ?: return false
                        if (captured == null) {
                            captured = socket
                            if (closeClient) client.close() else socket.shutdownInput()
                        }
                        return false
                    }
                }
            val group =
                object : ThreadGroup("event-test") {
                    override fun uncaughtException(
                        thread: Thread,
                        error: Throwable,
                    ) {
                        errors += error
                    }
                }
            val opening =
                Thread(group, {
                    beforeReaderStart.set(true)
                    try {
                        val setup = AirPlayClient.SetupInfo(port, 0, null, emptyList(), 800, 480, displayUuid = null, maxFps = 30)
                        client.connectEventChannel(null, setup)
                    } finally {
                        beforeReaderStart.remove()
                    }
                }, "open-event")
            try {
                opening.start()
                opening.join(6_000)
                assertFalse(opening.isAlive)
                val readers = arrayOfNulls<Thread>(8)
                group.enumerate(readers)
                readers.filterNotNull().filter { it.name == "event-reader" }.forEach {
                    it.join(2_000)
                    assertFalse(it.isAlive)
                }
                if (!refuse) checkNotNull(captured)
                Result(logs.toList(), errors.toList(), captured?.isClosed == true, channel.get(client) != null)
            } finally {
                client.close()
            }
        }
}
