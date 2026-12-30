package com.mcarplay.app.session

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.mcarplay.app.airplay.AirPlayRecoveryTeardown
import com.mcarplay.app.diagnostics.DiagnosticRedactor
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.net.EndpointHosts
import com.mcarplay.app.util.Bg
import java.io.IOException
import java.net.NetworkInterface
import java.net.Socket
import java.util.Base64
import java.util.Timer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.schedule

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
 * - 用户发起新连接时立即调用 [cancel]，关闭启动恢复的在途 socket；
 * - 尚未发起的清理可移交给 [recoverBeforePairing]。两条路径合计最多一次。
 */
internal class DirtySessionRecovery(
    private val markerStore: ActiveSessionMarkerStore,
    private val ports: DirtySessionRecoveryPorts,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val recoveryBudgetMs: Long = 2_500L,
) {
    // 只保存在本进程，后台与配对前的恢复竞争同一条记录，不重新写入脏标记。
    private var inspected = false
    private var pending: ActiveSessionRecord? = null
    private var inFlight: ActiveSessionRecord? = null
    private val generation = AtomicLong(0L)
    private val cancelled = AtomicBoolean(false)
    private val activeSocket = AtomicReference<Socket?>(null)
    private val lifecycleLock = Any()

    private fun recoveryRecord(startup: Boolean): ActiveSessionRecord? =
        try {
            synchronized(lifecycleLock) {
                if (startup && (cancelled.get() || inspected)) return null
                if (!inspected) {
                    inspected = true
                    pending = markerStore.consumeIfDirty()
                }
                pending.also { if (!startup) pending = null }
            }
        } catch (_: IOException) {
            ports.log("SESSION: 未能消费上次会话标记，跳过本次恢复")
            null
        }

    fun inspectAndRecoverOnce(): Boolean {
        val record = recoveryRecord(startup = true) ?: return false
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
                    ports.log("SESSION: 上次接收端当前不在活跃 Wi-Fi 网段内，跳过后台恢复 TEARDOWN，待同一车机入网后核验")
                }
                return@runBackground
            }
            if (isTaskCancelled()) return@runBackground
            synchronized(lifecycleLock) {
                if (cancelled.get() || pending !== record) return@runBackground
                pending = null
                inFlight = record
            }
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
            synchronized(lifecycleLock) {
                if (inFlight === record) {
                    inFlight = null
                    if (ok && pending === record) pending = null
                }
            }
            if (!isTaskCancelled() && ok) {
                ports.log("SESSION: 异常退出恢复 TEARDOWN 已确认（200 OK）")
            }
        }
        return true
    }

    /** 新一轮 RECORD 成功后，绝不能再从标记中读取本轮会话作为恢复目标。 */
    fun discardPending() {
        synchronized(lifecycleLock) {
            inspected = true
            pending = null
            inFlight = null
        }
    }

    /** 已绑网、已解析端点、尚未发布新 client。只在交接线程内同步执行，不向新会话遗留后台任务。 */
    fun recoverBeforePairing(
        scope: AttemptScope,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        fallbackPeer: String?,
        socketFactory: () -> Socket,
        stillBound: () -> Boolean,
    ) {
        if (endpoint.portIsFallback || !scope.isActive || !stillBound()) return
        val record = recoveryRecord(startup = false) ?: return
        val host = record.receiverHost ?: return
        val peer = endpoint.peerAddress ?: fallbackPeer
        val port = endpoint.airPlayPort
        val key = record.receiverPublicKeyBase64?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        if (!record.controlEncrypted ||
            key?.size != 32 ||
            port !in 1..65535 ||
            port != record.receiverPort ||
            endpoint.ipAddresses.none { EndpointHosts.sameAddress(host, it) } ||
            EndpointHosts.addressKey(host) == null ||
            EndpointHosts.isLinkLocalWithoutScope(host) ||
            (!peer.isNullOrBlank() && !record.peerBtAddress.isNullOrBlank() && !peer.equals(record.peerBtAddress, true))
        ) {
            ports.log("SESSION: 延迟恢复跳过（端点不匹配或缺少加密身份）")
            return
        }
        // 复用已保存的接收端公钥做 pair-verify。即使另一台车使用同一网关，也不能仅凭 IP 拆会话。
        val socketRef = AtomicReference<Socket?>(null)
        val expired = AtomicBoolean(false)
        var confirmed = false
        val stopped = { expired.get() || !scope.isActive || !stillBound() }
        val timer = Timer("deferred-teardown", true)
        try {
            timer.schedule(recoveryBudgetMs) {
                expired.set(true)
                socketRef.getAndSet(null)?.let { runCatching { it.close() } }
            }
            if (stopped()) return
            ports.log("SESSION: 车机 Wi-Fi 已恢复，配对前尝试延迟 TEARDOWN")
            val ok =
                ports.runRecoveryTeardown(
                    record = record,
                    socketFactory = socketFactory,
                    isCancelled = stopped,
                    onSocketOpen = { socket ->
                        socketRef.set(socket)
                        scope.own(socket)
                        if (stopped()) runCatching { socket.close() }
                    },
                    onSocketClose = { socket -> socketRef.compareAndSet(socket, null) },
                )
            timer.cancel()
            if (!stopped()) {
                confirmed = ok
                ports.log(if (ok) "SESSION: 延迟 TEARDOWN 已确认（200 OK）" else "SESSION: 延迟 TEARDOWN 未确认，继续正常配对")
            }
        } catch (error: Exception) {
            timer.cancel()
            if (!stopped()) ports.log("SESSION: 延迟 TEARDOWN 未完成（${error.javaClass.simpleName}），继续正常配对")
        } finally {
            timer.cancel()
            socketRef.getAndSet(null)?.let { runCatching { it.close() } }
            if (expired.get() && !confirmed) ports.log("SESSION: 延迟 TEARDOWN 超时，结束恢复")
        }
    }

    /** 用户开始新连接时立即取消在途的启动恢复。未发起的清理由新轮次在配对前接管。 */
    fun cancel() {
        val socket =
            synchronized(lifecycleLock) {
                cancelled.set(true)
                generation.incrementAndGet()
                // 后台已认领但尚未确认 TEARDOWN 时，取消把该记录交还延迟路径，
                // 让新连接在配对前补做一次清理；已确认的记录不会被恢复。
                inFlight?.let { record -> if (pending == null) pending = record }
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
