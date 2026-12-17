package com.mcarplay.app.net

import android.net.Network
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket

/** 车机数据面 Socket 的创建/绑定来源；null provider 表示实验关闭或本轮没有已验证网络。 */
internal interface SocketProvider {
    fun tcp(): Socket

    fun udp(): DatagramSocket

    fun bind(socket: Socket)

    fun bind(socket: DatagramSocket)
}

/**
 * 把 Socket 显式绑定到本轮车机 `Network`。
 *
 * TCP 用 `Network.socketFactory` 创建即绑定；UDP 先 `bindSocket`，若 ROM 不允许对已绑定端口的
 * DatagramSocket 再绑网络，则退化为「先建未绑定 Socket → 绑网络 → 绑本地端口」。
 */
internal class NetworkSocketProvider(
    private val network: Network,
) : SocketProvider {
    override fun tcp(): Socket = network.socketFactory.createSocket()

    override fun udp(): DatagramSocket {
        val primary = DatagramSocket()
        try {
            network.bindSocket(primary)
            return primary
        } catch (error: Exception) {
            runCatching { primary.close() }
            val deferred = DatagramSocket(null)
            try {
                network.bindSocket(deferred)
                deferred.bind(InetSocketAddress(0))
                return deferred
            } catch (fallback: Exception) {
                runCatching { deferred.close() }
                fallback.addSuppressed(error)
                throw fallback
            }
        }
    }

    override fun bind(socket: Socket) {
        network.bindSocket(socket)
    }

    override fun bind(socket: DatagramSocket) {
        network.bindSocket(socket)
    }
}

internal enum class SocketKind(
    val token: String,
) {
    TCP("tcp"),
    UDP("udp"),
}

internal enum class SocketBindReason(
    val token: String,
) {
    EPERM("eperm"),
    SECURITY("security"),
    NETWORK_UNREACHABLE("network_unreachable"),
    SOCKET("socket"),
    OTHER("other"),
}

/** 只把异常分类为稳定 token；原始异常消息（可能含地址/接口名）不进入日志。 */
internal object SocketBindDiagnostics {
    fun reason(error: Throwable): SocketBindReason {
        if (error is SecurityException) return SocketBindReason.SECURITY
        val message = error.message.orEmpty()
        if (
            message.contains("eperm", ignoreCase = true) ||
            message.contains("eacces", ignoreCase = true) ||
            message.contains("operation not permitted", ignoreCase = true) ||
            message.contains("permission denied", ignoreCase = true)
        ) {
            return SocketBindReason.EPERM
        }
        if (
            message.contains("enetunreach", ignoreCase = true) ||
            message.contains("network is unreachable", ignoreCase = true) ||
            message.contains("enonet", ignoreCase = true) ||
            message.contains("machine is not on the network", ignoreCase = true)
        ) {
            return SocketBindReason.NETWORK_UNREACHABLE
        }
        return if (error is IOException) SocketBindReason.SOCKET else SocketBindReason.OTHER
    }
}

/**
 * 一轮车机会话的 Socket 租约（默认关闭实验，见 docs/SOCKET-LEASE.md）。
 *
 * - [provider] 非 null 时，新建 TCP/UDP Socket 都来自/绑定到本轮已核验的 `Network`；
 * - 绑定失败只记一次稳定诊断，随后回退未绑定 Socket（影子期不改变连接决策）；
 * - 本租约创建的 Socket 由 [close] 兜底关闭；调用方正常路径仍自行关闭（幂等）。
 */
class SocketLease internal constructor(
    private val provider: SocketProvider?,
    private val log: (String) -> Unit,
    private val vpnActive: () -> Boolean = { false },
    /** 延迟解析 provider：用于 attempt 创建时尚未入网、首个 Socket 创建前才拿到已验证 Network 的轮次。 */
    private val providerResolver: (() -> SocketProvider?)? = null,
) : AutoCloseable {
    private val lock = Any()
    private val sockets = ArrayList<AutoCloseable>()
    private val loggedReasons = HashSet<SocketBindReason>()
    private var closed = false
    private var activeLogged = false

    fun tcp(): Socket {
        val source =
            try {
                sourceProvider()
            } catch (error: Exception) {
                report(SocketKind.TCP, error)
                null
            }
        val socket =
            if (source == null) {
                Socket()
            } else {
                try {
                    source.tcp().also { logActiveOnce() }
                } catch (error: Exception) {
                    report(SocketKind.TCP, error)
                    Socket()
                }
            }
        return track(socket)
    }

    fun udp(): DatagramSocket {
        val source =
            try {
                sourceProvider()
            } catch (error: Exception) {
                report(SocketKind.UDP, error)
                null
            }
        val socket =
            if (source == null) {
                DatagramSocket()
            } else {
                try {
                    source.udp().also { logActiveOnce() }
                } catch (error: Exception) {
                    report(SocketKind.UDP, error)
                    DatagramSocket()
                }
            }
        return track(socket)
    }

    /** 供自行创建 Socket 的既有调用点使用；必须在 `connect()` 前调用。 */
    fun bind(socket: Socket): Boolean {
        if (isClosed()) return false
        return try {
            val source = sourceProvider() ?: return false
            source.bind(socket)
            logActiveOnce()
            true
        } catch (error: Exception) {
            report(SocketKind.TCP, error)
            false
        }
    }

    fun bind(socket: DatagramSocket): Boolean {
        if (isClosed()) return false
        return try {
            val source = sourceProvider() ?: return false
            source.bind(socket)
            logActiveOnce()
            true
        } catch (error: Exception) {
            report(SocketKind.UDP, error)
            false
        }
    }

    private fun sourceProvider(): SocketProvider? = provider ?: providerResolver?.invoke()

    override fun close() {
        val snapshot =
            synchronized(lock) {
                if (closed) return
                closed = true
                ArrayList(sockets).also { sockets.clear() }
            }
        for (index in snapshot.indices.reversed()) {
            runCatching { snapshot[index].close() }
        }
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun <T : AutoCloseable> track(socket: T): T {
        val closeNow =
            synchronized(lock) {
                if (closed) {
                    true
                } else {
                    sockets.add(socket)
                    false
                }
            }
        if (closeNow) runCatching { socket.close() }
        return socket
    }

    private fun logActiveOnce() {
        val shouldLog =
            synchronized(lock) {
                if (closed || activeLogged) {
                    false
                } else {
                    activeLogged = true
                    true
                }
            }
        if (shouldLog) emit("NETWORK: socket lease active vpn=${vpnSnapshot()}")
    }

    private fun report(
        kind: SocketKind,
        error: Throwable,
    ) {
        val reason = SocketBindDiagnostics.reason(error)
        val shouldLog =
            synchronized(lock) {
                !closed && loggedReasons.add(reason)
            }
        if (shouldLog) {
            emit("NETWORK: socket lease bind_failed kind=${kind.token} reason=${reason.token} vpn=${vpnSnapshot()}")
        }
    }

    private fun vpnSnapshot(): Boolean = runCatching { vpnActive() }.getOrDefault(false)

    private fun emit(line: String) {
        runCatching { log(line) }
    }
}
