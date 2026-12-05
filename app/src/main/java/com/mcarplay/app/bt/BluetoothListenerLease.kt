package com.mcarplay.app.bt

import java.io.Closeable
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * A process-independent lease for the phone-side iAP2/CarPlay SDP records.
 *
 * Android lets separately installed app packages advertise the same Bluetooth UUID. If the
 * standard and remote-debug builds are both alive, the head unit can deliver its inbound
 * connection to either listener. Binding a loopback-only socket gives both processes one
 * kernel-owned mutex and lets the standard build preempt the debug build.
 */
internal class BluetoothListenerLease(
    private val owner: Owner,
    private val port: Int = DEFAULT_PORT,
    private val onPreempted: (BluetoothListenerLease, Long) -> Unit = { _, _ -> },
) : Closeable {
    enum class Owner(
        val priority: Int,
    ) {
        REMOTE_DEBUG(1),
        STANDARD(2),
    }

    enum class Result {
        ACQUIRED,
        ALREADY_HELD,
        BLOCKED,
    }

    private enum class ProbeResult {
        ACQUIRED,
        BLOCKED,
        NOT_MINE,
        YIELDED,
    }

    private val loopback = InetAddress.getByName(LOOPBACK_ADDRESS)
    private val monitor = Any()
    private var server: ServerSocket? = null
    private var nextGeneration = 0L
    private var heldGeneration = 0L

    val isHeld: Boolean
        get() = synchronized(monitor) { server != null }

    fun currentToken(): Long? = synchronized(monitor) { heldGeneration.takeIf { server != null } }

    fun isCurrent(token: Long): Boolean = synchronized(monitor) { server != null && heldGeneration == token }

    /** Blocking loopback I/O; call from a worker thread. */
    fun acquire(): Result {
        val deadline = System.nanoTime() + YIELD_WAIT_NANOS
        synchronized(monitor) {
            if (server != null) return Result.ALREADY_HELD
            when (probe()) {
                ProbeResult.ACQUIRED -> return Result.ACQUIRED
                // The old owner clears its server before closing the socket. Its listener
                // can therefore answer "busy" or refuse the claim during that handoff;
                // retry within the bounded wait instead of treating the stale answer as final.
                ProbeResult.BLOCKED, ProbeResult.NOT_MINE, ProbeResult.YIELDED -> Unit
            }
        }

        while (System.nanoTime() < deadline) {
            synchronized(monitor) {
                when (probe()) {
                    ProbeResult.ACQUIRED -> return Result.ACQUIRED
                    ProbeResult.BLOCKED, ProbeResult.YIELDED -> Unit
                    // The yielding process may close between our bind attempt and claim.
                    // Treat that one refused loopback connection as transient and retry.
                    ProbeResult.NOT_MINE -> Unit
                }
            }
            runCatching { Thread.sleep(RETRY_DELAY_MILLIS) }
        }
        return Result.BLOCKED
    }

    override fun close() {
        release()
    }

    fun releaseIfCurrent(token: Long): Boolean = release(expectedGeneration = token)

    private fun probe(): ProbeResult {
        return try {
            val socket = ServerSocket()
            // Allows immediate handoff from a closed listener while still preventing two
            // simultaneously active listeners (SO_REUSEADDR is not SO_REUSEPORT).
            socket.reuseAddress = true
            try {
                socket.bind(InetSocketAddress(loopback, port), 2)
            } catch (error: BindException) {
                runCatching { socket.close() }
                return requestYield()
            } catch (error: IOException) {
                runCatching { socket.close() }
                return ProbeResult.NOT_MINE
            }
            val token = ++nextGeneration
            server = socket
            heldGeneration = token
            thread(isDaemon = true, name = "mcarplay-bt-listener-lease") {
                acceptClaims(socket, token)
            }
            ProbeResult.ACQUIRED
        } catch (_: IOException) {
            ProbeResult.NOT_MINE
        } catch (_: SecurityException) {
            ProbeResult.NOT_MINE
        }
    }

    private fun requestYield(): ProbeResult =
        try {
            Socket().use { socket ->
                socket.soTimeout = PROBE_TIMEOUT_MILLIS
                socket.connect(InetSocketAddress(loopback, port), PROBE_TIMEOUT_MILLIS)
                socket.getOutputStream().bufferedWriter(Charsets.UTF_8).run {
                    write("$PROTOCOL_MAGIC ${owner.priority}\n")
                    flush()
                }
                when (socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine()) {
                    RESPONSE_YIELD -> ProbeResult.YIELDED
                    RESPONSE_BUSY -> ProbeResult.BLOCKED
                    else -> ProbeResult.NOT_MINE
                }
            }
        } catch (_: IOException) {
            ProbeResult.NOT_MINE
        } catch (_: SecurityException) {
            ProbeResult.NOT_MINE
        }

    private fun acceptClaims(
        serverSocket: ServerSocket,
        generation: Long,
    ) {
        while (isCurrent(serverSocket)) {
            val incoming =
                try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    return
                }
            incoming.use { socket ->
                socket.soTimeout = PROBE_TIMEOUT_MILLIS
                val requestPriority =
                    try {
                        socket
                            .getInputStream()
                            .bufferedReader(Charsets.UTF_8)
                            .readLine()
                            ?.takeIf { it.startsWith("$PROTOCOL_MAGIC ") }
                            ?.substringAfter("$PROTOCOL_MAGIC ")
                            ?.toIntOrNull()
                    } catch (_: IOException) {
                        null
                    }
                val writer = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                if (requestPriority != null && requestPriority > owner.priority && isCurrent(generation)) {
                    writer.run {
                        write("$RESPONSE_YIELD\n")
                        flush()
                    }
                    try {
                        onPreempted(this, generation)
                    } finally {
                        release(expectedServer = serverSocket, expectedGeneration = generation)
                    }
                    return
                }
                runCatching {
                    writer.run {
                        write("$RESPONSE_BUSY\n")
                        flush()
                    }
                }
            }
        }
    }

    private fun isCurrent(expected: ServerSocket): Boolean = synchronized(monitor) { server === expected }

    private fun release(
        expectedServer: ServerSocket? = null,
        expectedGeneration: Long? = null,
    ): Boolean {
        val old =
            synchronized(monitor) {
                val current = server ?: return false
                if (expectedServer != null && current !== expectedServer) return false
                if (expectedGeneration != null && heldGeneration != expectedGeneration) return false
                server = null
                current
            }
        runCatching { old.close() }
        return true
    }

    companion object {
        // Outside Linux's usual ephemeral range, and deliberately loopback-only.
        const val DEFAULT_PORT = 61373

        private const val LOOPBACK_ADDRESS = "127.0.0.1"
        private const val PROTOCOL_MAGIC = "mcarplay-bt-listener-v1"
        private const val RESPONSE_YIELD = "yield"
        private const val RESPONSE_BUSY = "busy"
        private const val PROBE_TIMEOUT_MILLIS = 350
        private const val RETRY_DELAY_MILLIS = 25L
        private const val YIELD_WAIT_NANOS = 2_000_000_000L
    }
}
