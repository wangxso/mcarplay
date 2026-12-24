package com.mcarplay.app.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.mcarplay.app.BuildConfig
import com.mcarplay.app.compat.ReceiverDetectionRuntime
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.shizuku.ShizukuGate
import com.mcarplay.app.transport.Iap2LinkChannel
import com.mcarplay.app.transport.StreamDuplexStream
import com.mcarplay.app.util.Bg
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 手机侧（iPhone 角色）的 iAP2 蓝牙 RFCOMM 监听。
 *
 * 真实无线 CarPlay 里 iPhone 配对后监听这个 SDP 服务等待车机回连；
 * 测试台上 DiPlay/xcertplay 会扫描已配对的 PHONE_SMART 设备并主动连入。
 *
 * 连入后：链路协商（marker/同步/ACK）→ 完整发送端 bring-up（Phase 1），
 * 成功时回调 [onEndpoint] 交出热点 SSID/密码与 AirPlay 端点。
 */
class Iap2BluetoothServer(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onEndpoint: (Iap2SenderSession.CarPlayEndpoint) -> Unit = {},
    /** 0x5703 一到即触发（绑 WiFi + 广播 _carplay-ctrl），真车 0x4301 的前置条件。 */
    private val onWifiCredentials: (Iap2SenderSession.WifiConfiguration) -> Unit = {},
    /** Phase 1 之后车机补发 0x4301（CarPlay 窗口晚开）时交给主控热更新端点。 */
    private val onEndpointUpdate: (Iap2SenderSession.CarPlayEndpoint) -> Unit = {},
    /** 发送端链路断开（保活泵退出）时通知主控（释放僵尸轮次，见 SessionController.onSenderLinkClosed）。 */
    /** 链路断开：同时携带 RFCOMM 观察归属（交接所有权）与对端地址（熔断隔离）。 */
    private val onLinkClosed: (ReceiverObservation?, String?) -> Unit = { _, _ -> },
    /** Phase 1 之前失败（未交付端点）：主控据此结束时间线并计入自动重连熔断（bug #66）。 */
    private val onPreEndpointFailure: (String, String?) -> Unit = { _, _ -> },
    /** 本进程已知的车机热点 SSID（本轮无新凭据时沿用，避免每轮 8 秒拆链）。 */
    private val knownCarSsid: () -> String? = { null },
    /** 车机是否已在 WiFi 上发过 ctrl 邀请（无凭据时据此不拆链）。 */
    private val receiverInvited: (ReceiverObservation?) -> Boolean = { false },
    private val onObservation: (ReceiverObservation?, Boolean) -> Unit = { _, _ -> },
    private val unverifiedInvitePending: () -> Boolean = { false },
    /** 0x1D01 画像判定的链路代际（Phase 1 完成后回调，AirPlay 阶段分派用）。 */
    private val onGeneration: (ReceiverProfile.LinkGeneration) -> Unit = {},
    /** 目标车机（动态读取：拒绝非目标设备的连入；null=来者不拒）。 */
    private val targetProvider: () -> TargetDevicePrefs.Target? = { null },
    /** 正式版接管蓝牙监听后通知主控退役当前调试会话。 */
    private val onPreempted: () -> Unit = {},
    private val diagnostics: BluetoothDiagnostics = BluetoothDiagnostics({}),
) {
    companion object {
        /**
         * iPhone 的 iAP2 服务 UUID（Oligo Security 公布；与 xcertplay
         * CarPlayController.IAP2_IPHONE_UUID 一致）。配件端是 …decacaff。
         */
        val IPHONE_IAP2_UUID: UUID = PhoneSdpRecords.IPHONE_IAP2_UUID
        private const val SESSION_TIMEOUT_MILLIS = 60_000L
        private const val ACCEPT_READY_TIMEOUT_MS = 1_000L
    }

    enum class StartResult {
        STARTED,
        ALREADY_RUNNING,
        BLOCKED_BY_OTHER_INSTANCE,
        STALE_START,
        FAILED,
    }

    private val bmwSdpSlotPromoter =
        BmwSdpSlotPromoter(
            isShizukuReady = { ShizukuGate.state(context) == ShizukuGate.State.READY },
            log = log,
        )

    private var diagnosticsEpoch = 0L
    private val listenerLifecycle = BluetoothListenerLifecycle()

    @Volatile
    private var preemptionInProgress = false
    private val listenerLease =
        BluetoothListenerLease(
            owner =
                if (BuildConfig.FLAVOR == "standard") {
                    BluetoothListenerLease.Owner.STANDARD
                } else {
                    BluetoothListenerLease.Owner.REMOTE_DEBUG
                },
            onPreempted = { lease, token ->
                val stopped =
                    listenerLifecycle.preemptIfCurrent(token, lease::isCurrent) {
                        preemptionInProgress = true
                        log("BT: 正式版 mcarplay 已请求蓝牙监听——当前调试实例主动让出")
                        stopLocked()
                        true
                    } ?: false
                if (stopped) {
                    try {
                        onPreempted()
                    } finally {
                        preemptionInProgress = false
                    }
                }
            },
        )
    private val listener =
        PhoneSdpListener(
            open = ::openRecords,
            onOpened = ::listenRecords,
            onClosed = { diagnostics.serverStopped(diagnosticsEpoch) },
        )

    @Volatile
    private var acceptReadiness: AcceptLoopReadiness? = null

    @Volatile
    private var activeChannel: Iap2LinkChannel? = null
    private var inboundPeer: String? = null

    internal fun watchAfterWifiLoss(
        peer: String?,
        stillLost: () -> Boolean,
    ): Boolean {
        if (peer.isNullOrBlank()) return false
        val channel =
            synchronized(channelLock) {
                activeChannel?.takeIf { peer.equals(inboundPeer, ignoreCase = true) }
            } ?: return false
        return channel.watchAfterWifiLoss(stillLost)
    }

    /** [activeChannel] 上的会话对象（与之同锁维护），退役时据此发 0xEA01。 */
    private var activeSession: Iap2SenderSession? = null
    private val channelLock = Any()

    val isRunning: Boolean get() = listener.isRunning

    fun isPreemptionInProgress(): Boolean = preemptionInProgress

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    fun listenerGeneration(): Long = listenerLifecycle.currentGeneration()

    /** Must run on a worker thread because the cross-package lease performs loopback socket I/O. */
    fun start(
        expectedGeneration: Long? = null,
        confirmedSdpAddress: String? = null,
        isSdpCancelled: () -> Boolean = { false },
    ): StartResult {
        if (preemptionInProgress) return StartResult.STALE_START
        val operation = operation@{
            if (listener.isRunning) return@operation StartResult.ALREADY_RUNNING
            when (listenerLease.acquire()) {
                BluetoothListenerLease.Result.ALREADY_HELD -> Unit
                BluetoothListenerLease.Result.ACQUIRED -> Unit
                BluetoothListenerLease.Result.BLOCKED -> {
                    log("BT: 另一个 mcarplay 或本地服务正在占用蓝牙监听互斥端口——本实例不注册 SDP，避免回连被错误实例拒绝")
                    return@operation StartResult.BLOCKED_BY_OTHER_INSTANCE
                }
            }
            if (!listenerLease.isHeld) return@operation StartResult.FAILED
            try {
                listener.start { records ->
                    bmwSdpSlotPromoter.promoteIfConfirmed(confirmedSdpAddress, targetProvider) {
                        !isSdpCancelled() && listener.isCurrent(records)
                    }
                }
                acceptReadiness?.awaitReady(ACCEPT_READY_TIMEOUT_MS)
                StartResult.STARTED
            } catch (error: IOException) {
                log("BT: 监听失败 - ${BluetoothFailure.describe(error)}")
                listener.recoveryToken()?.let(::recoverListener) ?: listenerLease.close()
                StartResult.FAILED
            } catch (error: SecurityException) {
                log("BT: 监听失败 - ${BluetoothFailure.describe(error)}")
                listenerLease.close()
                StartResult.FAILED
            }
        }
        val result =
            if (expectedGeneration == null) {
                listenerLifecycle.start(operation)
            } else {
                listenerLifecycle.startAfter(expectedGeneration, operation)
            }
        return result ?: StartResult.STALE_START
    }

    /** 复用客户端的系统状态广播；仅恢复仍由用户请求的公告，不重新启动媒体或连接车机。 */
    internal fun onAdapterStateChanged(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                listenerLifecycle.stop {
                    listener.adapterUnavailable()
                    listenerLease.close()
                }
            }

            BluetoothAdapter.STATE_ON -> {
                val token = listener.recoveryToken() ?: return
                val lifecycleGeneration = listenerLifecycle.currentGeneration()
                Bg.run("bt-lease-resume") {
                    if (listener.recoveryToken() != token) return@run
                    when (listenerLease.acquire()) {
                        BluetoothListenerLease.Result.ACQUIRED -> {
                            val leaseToken = listenerLease.currentToken()
                            val resumed =
                                listenerLifecycle.withCurrentGeneration(lifecycleGeneration) {
                                    if (listener.recoveryState().requestToken == token) {
                                        recoverListener(token)
                                        true
                                    } else {
                                        false
                                    }
                                } ?: false
                            if (!resumed && leaseToken != null) {
                                listenerLifecycle.withLock {
                                    val state = listener.recoveryState()
                                    if (
                                        BluetoothListenerResumePolicy.shouldReleaseAcquiredLease(
                                            currentRequestToken = state.requestToken,
                                            listenerRunning = state.running,
                                        )
                                    ) {
                                        listenerLease.releaseIfCurrent(leaseToken)
                                    }
                                }
                            }
                        }

                        BluetoothListenerLease.Result.ALREADY_HELD -> {
                            listenerLifecycle.withCurrentGeneration(lifecycleGeneration) {
                                if (listener.recoveryToken() == token) recoverListener(token)
                            }
                        }

                        BluetoothListenerLease.Result.BLOCKED -> {
                            val stopped =
                                listenerLifecycle.withCurrentGeneration(lifecycleGeneration) {
                                    if (listener.recoveryToken() == token) {
                                        listener.stop()
                                        log("BT: 蓝牙重新开启时另一个 mcarplay 已接管监听——本实例保持停止")
                                        true
                                    } else {
                                        false
                                    }
                                } ?: false
                            if (stopped) onPreempted()
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRecords(): PhoneSdpRecords<BluetoothServerSocket> {
        if (!hasPermission()) throw SecurityException("BLUETOOTH_CONNECT not granted")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) throw IOException("Bluetooth adapter unavailable")
        val diagnosticEpoch = diagnostics.epoch().also { diagnosticsEpoch = it }
        return PhoneSdpRecords.open { name, uuid ->
            val service =
                if (uuid == PhoneSdpRecords.IPHONE_IAP2_UUID) {
                    BluetoothDiagnostics.Service.IAP2
                } else if (uuid == PhoneSdpRecords.IPHONE_WIRELESS_IAP_UUID) {
                    BluetoothDiagnostics.Service.WIRELESS_IAP
                } else {
                    BluetoothDiagnostics.Service.CARPLAY
                }
            val startedAt = SystemClock.elapsedRealtime()
            try {
                adapter.listenUsingRfcommWithServiceRecord(name, uuid).also {
                    diagnostics.registration(diagnosticEpoch, service, SystemClock.elapsedRealtime() - startedAt)
                }
            } catch (error: Exception) {
                diagnostics.registration(diagnosticEpoch, service, SystemClock.elapsedRealtime() - startedAt, error)
                throw error
            }
        }
    }

    private fun listenRecords(records: PhoneSdpRecords<BluetoothServerSocket>) {
        val diagnosticEpoch = diagnosticsEpoch
        val readiness =
            AcceptLoopReadiness(
                expected = 3,
                isCurrent = { listener.isCurrent(records) },
                publish = {
                    diagnostics.listener(diagnosticEpoch, BluetoothDiagnostics.Service.IAP2, listening = true)
                    diagnostics.listener(diagnosticEpoch, BluetoothDiagnostics.Service.CARPLAY, listening = true)
                    diagnostics.listener(diagnosticEpoch, BluetoothDiagnostics.Service.WIRELESS_IAP, listening = true)
                    log("BT: 监听 iAP2 并发布无线 CarPlay 手机能力，等待接收端回连…")
                },
            )
        acceptReadiness = readiness
        startAcceptThread("wireless-iap-accept") {
            acceptLoop(
                records,
                diagnosticEpoch,
                records.wirelessIap,
                BluetoothDiagnostics.Service.WIRELESS_IAP,
                onReady = readiness::markReady,
            )
        }
        startAcceptThread("iap2-bt-accept") {
            acceptLoop(records, diagnosticEpoch, onReady = readiness::markReady)
        }
        startAcceptThread("carplay-sdp-accept") {
            acceptCapabilityLoop(records, diagnosticEpoch, onReady = readiness::markReady)
        }
        readiness.start()
    }

    private fun startAcceptThread(
        name: String,
        loop: () -> Unit,
    ) {
        Thread(loop, name).apply {
            isDaemon = true
            start()
        }
    }

    private fun recoverListener(token: Long) {
        val lifecycleGeneration = listenerLifecycle.currentGeneration()
        val leaseToken = listenerLease.currentToken() ?: return
        Bg.run("bt-sdp-recover") {
            try {
                for ((index, delay) in listOf(0L, 500L, 1_500L).withIndex()) {
                    try {
                        if (delay > 0) Thread.sleep(delay)
                        if (!listenerLease.isCurrent(leaseToken)) return@run
                        // 手动停止、蓝牙再次关闭或另一任务已恢复时，旧任务直接退役。
                        if (listener.recover(token)) {
                            if (acceptReadiness?.awaitReady(ACCEPT_READY_TIMEOUT_MS) != false) {
                                log("BT: 已恢复本机 iAP2/CarPlay 公告（不代表车机已识别）")
                            }
                        }
                        return@run
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@run
                    } catch (error: IOException) {
                        log("BT: 公告恢复 ${index + 1}/3 失败 - ${BluetoothFailure.describe(error)}")
                    } catch (error: SecurityException) {
                        log("BT: 公告恢复需要蓝牙权限 - ${BluetoothFailure.describe(error)}")
                        break
                    }
                }
            } finally {
                listenerLifecycle.withCurrentGeneration(lifecycleGeneration) {
                    val state = listener.recoveryState()
                    if (
                        BluetoothListenerRecoveryPolicy.shouldReleaseLease(
                            attemptToken = token,
                            currentRequestToken = state.requestToken,
                            listenerRunning = state.running,
                        )
                    ) {
                        listenerLease.releaseIfCurrent(leaseToken)
                    }
                }
            }
        }
    }

    private fun listenerFailed(
        records: PhoneSdpRecords<BluetoothServerSocket>,
        diagnosticEpoch: Long,
        service: BluetoothDiagnostics.Service,
        error: IOException,
    ) {
        var retired = false
        val token =
            listener.failed(records) {
                retired = true
                diagnostics.listener(diagnosticEpoch, service, listening = false, error = error)
                log("BT: ${service.name} 监听结束，本机公告已退役 - ${BluetoothFailure.describe(error)}")
            }
        if (token != null) {
            recoverListener(token)
        } else if (retired) {
            log("BT: 公告自动恢复已达 3 次上限，请检查蓝牙后重新启动连接")
        }
    }

    @SuppressLint("MissingPermission")
    private fun acceptLoop(
        records: PhoneSdpRecords<BluetoothServerSocket>,
        diagnosticEpoch: Long,
        server: BluetoothServerSocket = records.iap2,
        service: BluetoothDiagnostics.Service = BluetoothDiagnostics.Service.IAP2,
        onReady: () -> Unit = {},
    ) {
        var readySignaled = false
        while (listener.isCurrent(records)) {
            if (!readySignaled) {
                readySignaled = true
                onReady()
            }
            val socket: BluetoothSocket =
                try {
                    server.accept()
                } catch (error: IOException) {
                    listenerFailed(records, diagnosticEpoch, service, error)
                    break
                }
            if (!listener.isCurrent(records)) {
                runCatching { socket.close() }
                break
            }
            // 指定了目标车机时拒绝其它设备的连入（用户配对了多台车机：非目标车机
            // 的控制器也会周期回连，放行会抢占/误建会话）。地址比对，大小写不敏感。
            val target = targetProvider()
            val peerAddress =
                try {
                    socket.remoteDevice?.address
                } catch (_: SecurityException) {
                    null
                }
            val match = peerMatch(target, peerAddress)
            val accepted = match != BluetoothDiagnostics.PeerMatch.OTHER && BtSessionGate.admitInbound()
            if (!accepted) runCatching { socket.close() }
            var workerStarted = false
            try {
                val peerName = runCatching { socket.remoteDevice?.name }.getOrNull() ?: "unknown"
                if (target != null && match == BluetoothDiagnostics.PeerMatch.OTHER) {
                    diagnostics.incoming(diagnosticEpoch, service, peerAddress, match)
                    log(
                        "BT: 忽略非目标设备连入 name=$peerName addr=${peerAddress ?: "?"}" +
                            "（当前目标：「${target.name}」）",
                    )
                    continue
                }
                diagnostics.incoming(
                    diagnosticEpoch,
                    service,
                    peerAddress,
                    match,
                    busy = !accepted,
                )
                if (!accepted) {
                    log("BT: 拒绝 $peerName 的 iAP2 回连（已有拨号或会话，继续监听）")
                    continue
                }
                log("BT: 接收端已连入 name=$peerName，开始 iAP2 握手")
                val observation = ReceiverDetectionRuntime.observation(peerAddress)
                thread(isDaemon = true, name = "iap2-bt-session") {
                    try {
                        if (listener.isCurrent(records)) runSession(socket, observation, records)
                    } catch (error: IOException) {
                        log("BT: RFCOMM 初始化失败 - ${error.message}")
                    } finally {
                        closeInbound(socket)
                    }
                }
                workerStarted = true
            } finally {
                if (accepted && !workerStarted) closeInbound(socket)
            }
        }
    }

    private fun closeInbound(socket: BluetoothSocket) {
        runCatching { socket.close() }
        BtSessionGate.inboundFinished()
    }

    /** 该 UUID 仅声明 CarPlay 能力；真正的 iAP2 字节流仍由 …cafe 服务承载。 */
    @SuppressLint("MissingPermission")
    private fun acceptCapabilityLoop(
        records: PhoneSdpRecords<BluetoothServerSocket>,
        diagnosticEpoch: Long,
        onReady: () -> Unit = {},
    ) {
        var readySignaled = false
        while (listener.isCurrent(records)) {
            if (!readySignaled) {
                readySignaled = true
                onReady()
            }
            try {
                records.carPlay.accept().use { socket ->
                    if (listener.isCurrent(records)) {
                        val address = runCatching { socket.remoteDevice?.address }.getOrNull()
                        diagnostics.incoming(
                            diagnosticEpoch,
                            BluetoothDiagnostics.Service.CARPLAY,
                            address,
                            peerMatch(targetProvider(), address),
                        )
                    }
                }
            } catch (error: IOException) {
                listenerFailed(records, diagnosticEpoch, BluetoothDiagnostics.Service.CARPLAY, error)
                break
            }
        }
    }

    private fun peerMatch(
        target: TargetDevicePrefs.Target?,
        address: String?,
    ): BluetoothDiagnostics.PeerMatch =
        when {
            target == null -> BluetoothDiagnostics.PeerMatch.UNSELECTED
            TargetDevicePrefs.matches(target, address) -> BluetoothDiagnostics.PeerMatch.TARGET
            else -> BluetoothDiagnostics.PeerMatch.OTHER
        }

    private fun runSession(
        socket: BluetoothSocket,
        observation: ReceiverObservation?,
        records: PhoneSdpRecords<BluetoothServerSocket>,
    ) {
        val pairing = Iap2Pairings.current(context).attempt(socket)
        log("BT: iAP2 RFCOMM 入站握手角色=${pairing.role}")
        val stream =
            StreamDuplexStream(socket.inputStream, socket.outputStream) {
                runCatching { socket.close() }
            }
        val channel = createIap2BluetoothLinkChannel(stream, name = "iap2-bt", role = pairing.role, log = log)
        synchronized(channelLock) {
            activeChannel = channel
            inboundPeer = socket.remoteDevice?.address
        }
        try {
            if (!listener.isCurrent(records)) return
            channel.runSenderSession(
                context,
                SESSION_TIMEOUT_MILLIS,
                log,
                {
                    pairing.complete()
                    onEndpoint(it)
                },
                onWifiCredentials,
                onEndpointUpdate,
                onLinkClosed,
                onPreEndpointFailure,
                knownCarSsid,
                receiverInvited,
                onGeneration,
                peerAddress = socket.remoteDevice?.address,
                observation = observation,
                onObservation = onObservation,
                unverifiedInvitePending = unverifiedInvitePending,
                onSession = { session ->
                    synchronized(channelLock) { if (activeChannel === channel) activeSession = session }
                },
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: IOException) {
            log("SESSION 失败: ${error.message}")
        } finally {
            synchronized(channelLock) {
                if (activeChannel === channel) {
                    activeChannel = null
                    inboundPeer = null
                    activeSession = null
                }
            }
            channel.close()
            log("SESSION 结束，等待接收端重连（BT 监听仍在运行）")
        }
    }

    /**
     * 主动结束当前 BT 控制会话（不影响监听）。
     *
     * [eaStopReason] 非空时先结束本轮 EA 会话（0xEA01，见 [retireControlLink]）；
     * 为 null 时立即关闭，用于 AirPlay 配对前复现控制通道退役状态。
     */
    fun detachCurrentSession(eaStopReason: String? = null) {
        val (channel, session) =
            synchronized(channelLock) {
                (activeChannel to activeSession).also {
                    activeChannel = null
                    inboundPeer = null
                    activeSession = null
                }
            }
        channel ?: return
        retireControlLink(session, eaStopReason) { channel.close() }
        log(
            if (eaStopReason == null) {
                "BT: 已主动断开当前控制会话（模拟 tunnel handoff 后的退役）"
            } else {
                "BT: 已主动断开当前控制会话（$eaStopReason）"
            },
        )
    }

    fun stop() {
        listenerLifecycle.stop { stopLocked() }
    }

    private fun stopLocked() {
        listener.stop()
        detachCurrentSession()
        listenerLease.close()
        log("BT: 监听已停止")
    }
}

/**
 * 三个蓝牙 accept loop 都进入监听循环后才发布「监听就绪」日志与诊断状态。
 * 日志是台架判断手机可回连的就绪信号，不能在 accept 线程真正启动前发出。
 */
internal class AcceptLoopReadiness(
    expected: Int,
    private val isCurrent: () -> Boolean,
    private val publish: () -> Unit,
    private val pollIntervalMs: Long = 50L,
) {
    private val ready = CountDownLatch(expected)
    private val published = AtomicBoolean(false)

    fun markReady() {
        ready.countDown()
    }

    /** 监听线程启动后异步等待三个 accept loop 全部进入循环；超时不会丢失就绪信号。 */
    fun start() {
        Thread({
            while (true) {
                val allReady =
                    try {
                        ready.await(pollIntervalMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Thread
                    }
                if (allReady) {
                    publishIfCurrent()
                    return@Thread
                }
                if (!isCurrent()) return@Thread
            }
        }, "bt-listener-ready").apply {
            isDaemon = true
            start()
        }
    }

    /** 启动/恢复调用方有界等待；即使这里超时，[start] 的后台等待仍会在 loop 真正就绪后发布。 */
    fun awaitReady(timeoutMs: Long): Boolean {
        val allReady =
            try {
                ready.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        return allReady && publishIfCurrent()
    }

    private fun publishIfCurrent(): Boolean {
        if (!isCurrent()) return false
        if (published.compareAndSet(false, true)) publish()
        return true
    }
}
