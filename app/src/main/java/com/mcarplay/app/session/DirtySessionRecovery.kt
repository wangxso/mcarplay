package com.mcarplay.app.session

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.mcarplay.app.airplay.AirPlayRecoveryTeardown
import com.mcarplay.app.diagnostics.DiagnosticRedactor
import com.mcarplay.app.net.EndpointHosts
import com.mcarplay.app.util.Bg
import java.net.NetworkInterface
import java.net.Socket
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal interface DirtySessionRecoveryPorts {
    fun isSessionBusy(): Boolean

    fun findReachableSocketFactory(host: String): (() -> Socket)?

    fun runRecoveryTeardown(
        record: ActiveSessionRecord,
        socketFactory: () -> Socket,
        isCancelled: () -> Boolean,
        onSocketOpen: (Socket) -> Unit,
        onSocketClose: (Socket) -> Unit,
    ): Boolean

    fun runBackground(
        name: String,
        task: () -> Unit,
    )

    fun log(message: String)
}

/**
 * 进程启动时的一次性脏退出检测与后台兜底恢复。
 *
 * - 严格一次性：先原子消费持久化标记，再投递后台任务，永不循环恢复；
 * - 不阻塞 UI、不碰蓝牙或服务状态、不获取会话控制锁；
 * - 用户发起新连接时立即调用 [cancel]，关闭在途恢复 socket 并中止后续 `TEARDOWN`。
 */
internal class DirtySessionRecovery(
    private val markerStore: ActiveSessionMarkerStore,
    private val ports: DirtySessionRecoveryPorts,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val inspected = AtomicBoolean(false)
    private val generation = AtomicLong(0L)
    private val cancelled = AtomicBoolean(false)
    private val activeSocket = AtomicReference<Socket?>(null)
    private val lifecycleLock = Any()

    fun inspectAndRecoverOnce(): Boolean {
        if (!inspected.compareAndSet(false, true)) return false
        val record =
            synchronized(lifecycleLock) {
                if (cancelled.get()) return false
                markerStore.consumeIfDirty()
            } ?: return false
        ports.log(ActiveSessionMarkerStore.formatRedactedDirtyExitLog(record, nowMs()))
        val host = record.receiverHost?.takeIf { it.isNotBlank() }
        if (host == null || record.receiverPort <= 0) return true
        if (ports.isSessionBusy()) return true

        val taskGeneration = generation.incrementAndGet()
        val isTaskCancelled = { cancelled.get() || generation.get() != taskGeneration || ports.isSessionBusy() }
        ports.runBackground("dirty-session-recovery") {
            if (isTaskCancelled()) return@runBackground
            val socketFactory =
                runCatching { ports.findReachableSocketFactory(host) }
                    .getOrNull()
            if (socketFactory == null) {
                if (!isTaskCancelled()) {
                    ports.log("SESSION: 上次接收端当前不在活跃 Wi-Fi 网段内，跳过后台恢复 TEARDOWN")
                }
                return@runBackground
            }
            if (isTaskCancelled()) return@runBackground
            val ok =
                try {
                    ports.runRecoveryTeardown(
                        record = record,
                        socketFactory = socketFactory,
                        isCancelled = isTaskCancelled,
                        onSocketOpen = { socket ->
                            activeSocket.set(socket)
                            if (isTaskCancelled()) {
                                activeSocket.compareAndSet(socket, null)
                                runCatching { socket.close() }
                            }
                        },
                        onSocketClose = { socket -> activeSocket.compareAndSet(socket, null) },
                    )
                } catch (error: Throwable) {
                    if (!isTaskCancelled()) {
                        val safe = DiagnosticRedactor.scrubAtSource(error.message ?: error.javaClass.simpleName)
                        ports.log("SESSION: 异常退出恢复 TEARDOWN 未完成（$safe）")
                    }
                    false
                } finally {
                    activeSocket.getAndSet(null)?.let { socket -> runCatching { socket.close() } }
                }
            if (!isTaskCancelled() && ok) {
                ports.log("SESSION: 异常退出恢复 TEARDOWN 已确认（200 OK）")
            }
        }
        return true
    }

    /** 用户开始新连接时立即取消任何在途恢复，防止误拆新一轮会话。 */
    fun cancel() {
        val socket =
            synchronized(lifecycleLock) {
                cancelled.set(true)
                generation.incrementAndGet()
                activeSocket.getAndSet(null)
            }
        socket?.let { runCatching { it.close() } }
    }

    companion object {
        internal fun matchesWifiNetworkHost(
            host: String,
            interfaceName: String?,
            interfaceIndex: Int?,
            localIpv4: String?,
            localIpv6: List<String>,
        ): Boolean {
            if (EndpointHosts.isIpv4(host) && localIpv4 == null) return false
            if (EndpointHosts.isLinkLocalIpv6(host)) {
                val scope = host.substringAfter('%', "")
                if (scope.isBlank()) return false
                val numericScope = scope.toIntOrNull()
                val matchesIndex = numericScope != null && numericScope == interfaceIndex
                if (scope != interfaceName && !matchesIndex) return false
            }
            if (localIpv4 == null && localIpv6.isEmpty()) return false
            return EndpointHosts.isSameNetwork(host, localIpv4, localIpv6)
        }

        fun create(
            context: Context,
            markerStore: ActiveSessionMarkerStore,
            isSessionBusy: () -> Boolean,
            log: (String) -> Unit,
        ): DirtySessionRecovery {
            val app = context.applicationContext ?: context
            return DirtySessionRecovery(
                markerStore = markerStore,
                ports = AndroidDirtySessionRecoveryPorts(app, isSessionBusy, log),
            )
        }
    }
}

private class AndroidDirtySessionRecoveryPorts(
    private val appContext: Context,
    private val isSessionBusy: () -> Boolean,
    private val log: (String) -> Unit,
) : DirtySessionRecoveryPorts {
    override fun isSessionBusy(): Boolean = isSessionBusy.invoke()

    override fun findReachableSocketFactory(host: String): (() -> Socket)? {
        val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val candidates =
            buildList<Network> {
                connectivity.boundNetworkForProcess?.let(::add)
                connectivity.activeNetwork?.let { if (it !in this) add(it) }
                runCatching { connectivity.allNetworks.toList() }
                    .getOrDefault(emptyList())
                    .forEach { if (it !in this) add(it) }
            }
        val matched =
            candidates.firstOrNull { network ->
                isMatchingWifiNetwork(connectivity, network, host)
            } ?: return null
        return { matched.socketFactory.createSocket() }
    }

    private fun isMatchingWifiNetwork(
        connectivity: ConnectivityManager,
        network: Network,
        host: String,
    ): Boolean {
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
        val linkProps = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: return false
        val interfaceName = linkProps.interfaceName
        val interfaceIndex =
            interfaceName?.let { name ->
                runCatching { NetworkInterface.getByName(name)?.index }.getOrNull()
            }
        val addresses =
            linkProps.linkAddresses
                .mapNotNull { it.address.hostAddress }
        val localIpv4 = addresses.firstOrNull { EndpointHosts.isIpv4(it) }
        val localIpv6 = addresses.filter { EndpointHosts.isIpv6(it) }
        return DirtySessionRecovery.matchesWifiNetworkHost(host, interfaceName, interfaceIndex, localIpv4, localIpv6)
    }

    override fun runRecoveryTeardown(
        record: ActiveSessionRecord,
        socketFactory: () -> Socket,
        isCancelled: () -> Boolean,
        onSocketOpen: (Socket) -> Unit,
        onSocketClose: (Socket) -> Unit,
    ): Boolean {
        val host = record.receiverHost ?: return false
        val identity = AirPlayRecoveryTeardown.loadSavedIdentity(appContext)
        val receiverKey =
            record.receiverPublicKeyBase64?.let { encoded ->
                runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
            }
        return AirPlayRecoveryTeardown.run(
            target =
                AirPlayRecoveryTeardown.Target(
                    host = host,
                    port = record.receiverPort,
                    controlEncrypted = record.controlEncrypted,
                    receiverPairingId = record.receiverPairingId,
                    receiverPublicKey = receiverKey,
                    hkpHeader = record.hkpHeader,
                    sessionUri = record.sessionUri,
                ),
            identity = identity,
            socketFactory = socketFactory,
            isCancelled = isCancelled,
            onSocketOpen = onSocketOpen,
            onSocketClose = onSocketClose,
            log = { line -> log(DiagnosticRedactor.scrubAtSource(line)) },
        )
    }

    override fun runBackground(
        name: String,
        task: () -> Unit,
    ) = Bg.run(name, task)

    override fun log(message: String) = log.invoke(message)
}
