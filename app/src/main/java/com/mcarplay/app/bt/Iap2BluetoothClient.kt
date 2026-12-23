package com.mcarplay.app.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.mcarplay.app.compat.BluetoothBringup
import com.mcarplay.app.compat.ReceiverDetectionRuntime
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.transport.Iap2LinkChannel
import com.mcarplay.app.transport.StreamDuplexStream
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 手机侧（iPhone 角色）**主动连接车机**的无线 iAP2 RFCOMM 客户端 —— 真车阶段新增。
 *
 * 真无线 CarPlay 建链方向（对照 carplay-wifi-extractor client 模式，已在真车验证）：
 * 手机与车机完成系统级蓝牙配对后，由**手机主动连入**车机 SDP 广播的配件端服务
 * （UUID 00000000-deca-fade-deca-deafdecacaff，奥迪 MIB3 SDP 实测存在）；
 * 奇瑞等接收端则由车机主动回连手机，两个方向均需保留。
 *
 * 连上后复用与测试台完全相同的发送端 bring-up（[Iap2SenderSession]），
 * 成功时回调 [onEndpoint] 交出热点凭据与 AirPlay 端点。
 */
class Iap2BluetoothClient(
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
    /** 目标车机（动态读取：选择后无需重启链路，下一轮尝试即生效）。 */
    private val targetProvider: () -> TargetDevicePrefs.Target? = { null },
    private val diagnostics: BluetoothDiagnostics = BluetoothDiagnostics({}),
    /** 将系统蓝牙开关变化交给手机 SDP 监听，以恢复本轮仍需发布的服务。 */
    private val onAdapterStateChanged: (Int) -> Unit = {},
    /** 车机拒绝主动连入、改为等它回连时调用一次（参数为设备名），界面据此提示「在车机上点本机」。 */
    private val onAwaitingReceiverTap: (String) -> Unit = {},
    private val wifiHandoffDetached: () -> Boolean = { false },
) {
    /** 自动模式 SDP 闸门结论。 */
    enum class SdpGate {
        /** SDP 已声明 …caff。 */
        CONNECT,

        /** SDP 未声明，但有其它证据（车载音频类别 / 曾建立过 iAP2）——仍尝试。 */
        CONNECT_DESPITE_SDP,

        /** 没有任何 CarPlay 证据（耳机、手表等）——跳过，保持其音频连接。 */
        SKIP,
    }

    companion object {
        /**
         * 配件端（车机）无线 iAP2 服务 UUID。
         * 手机端 UUID 是 …cafe（xcertplay IAP2_IPHONE_UUID），配件端是 …caff。
         */
        val ACCESSORY_IAP2_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacaff")

        private const val SESSION_TIMEOUT_MILLIS = 90_000L
        private const val RETRY_DELAY_MILLIS = 3_000L
        private const val DIAL_TIMEOUT_MILLIS = 11_000L
        private val dialTimer =
            Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "iap2-dial-timeout").apply { isDaemon = true }
            }
        private const val FAILURE_LOG_THROTTLE_MILLIS = 15_000L

        /** 「蓝牙已连接→已断开」日志节流（车机可能反复自动重连，避免刷屏）。 */
        private const val PROFILE_LOG_THROTTLE_MILLIS = 15_000L

        /** 出站探测暂停期间的复查间隔（只读内存状态，不发起蓝牙连接）。 */
        private const val PROBE_IDLE_POLL_MILLIS = 5_000L

        /** ACL 状态未知时用配置文件在线状态兜底的复查间隔（每设备）。 */
        private const val PROFILE_ONLINE_RECHECK_MILLIS = 30_000L

        /** SDP 服务探测等待窗（fetchUuidsWithSdp → ACTION_UUID 广播）。 */
        private const val SDP_PROBE_TIMEOUT_MILLIS = 2_500L

        private val KNOWN_SERVICES =
            mapOf(
                0x1101 to "SPP",
                0x1105 to "OPP",
                0x110A to "A2DP源",
                0x110B to "A2DP接收",
                0x110C to "AVRCP目标",
                0x110E to "AVRCP",
                0x1112 to "HSP网关",
                0x1115 to "PANU",
                0x1116 to "NAP",
                0x111E to "HFP",
                0x111F to "HFP网关",
                0x112F to "PBAP",
                0x1132 to "MAP",
                0x1200 to "DID",
            )
        private const val BASE_UUID_SUFFIX = "-0000-1000-8000-00805f9b34fb"

        /** BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO（显式写出，单测里 Android 常量同样可用）。 */
        private const val DEVICE_CLASS_CAR_AUDIO = 0x0420

        private val HFP_HANDS_FREE_UUID: UUID = UUID.fromString("0000111e$BASE_UUID_SUFFIX")
        private val A2DP_SINK_UUID: UUID = UUID.fromString("0000110b$BASE_UUID_SUFFIX")
        private val MAP_NOTIFICATION_UUID: UUID = UUID.fromString("00001133$BASE_UUID_SUFFIX")

        /**
         * 大众帕萨特 2025 款（2026-10-31 诊断报告）SDP 里没有 …caff，RFCOMM 照样能连上并跑完 iAP2 认证；
         * 只按 SDP 判定会让自动模式永远跳过它。以下任一证据都不让 SDP 否决：
         *  - 曾成功建立 …caff RFCOMM；
         *  - 设备类别为车载音频；
         *  - 服务组合像车机：HFP 免提 + A2DP 接收 + MAP 通知（帕萨特 SDP 实测即此组合；
         *    耳机没有 MAP，手表通常没有 A2DP 接收）。误判的代价只是一次失败的 RFCOMM 尝试。
         */
        fun sdpGateDecision(
            hasIap2Service: Boolean,
            deviceClass: Int?,
            rememberedReceiver: Boolean,
            services: List<UUID> = emptyList(),
        ): SdpGate =
            when {
                hasIap2Service -> SdpGate.CONNECT
                rememberedReceiver || deviceClass == DEVICE_CLASS_CAR_AUDIO || looksLikeHeadUnit(services) ->
                    SdpGate.CONNECT_DESPITE_SDP
                else -> SdpGate.SKIP
            }

        /**
         * 自动模式候选：SDP 缓存带 …caff 的排前，再接 [sdpGateDecision] 放行的例外（帕萨特这类不声明
         * …caff 的车机）；两者都没有时退化为全部已配对设备，由连接循环里的 SDP 闸门逐台判断。
         * 筛选后优先尝试 ACL 在线设备；同组保持原顺序。
         */
        fun <T> autoCandidates(
            bonded: List<T>,
            online: (T) -> Boolean,
            gate: (T) -> SdpGate,
        ): List<T> {
            val decisions = bonded.map { it to gate(it) }
            val withService = decisions.filter { it.second == SdpGate.CONNECT }.map { it.first }
            val candidates =
                if (withService.isEmpty()) {
                    bonded
                } else {
                    withService +
                        decisions.filter { it.second == SdpGate.CONNECT_DESPITE_SDP }.map { it.first }
                }
            return candidates.sortedByDescending(online)
        }

        private fun looksLikeHeadUnit(services: List<UUID>): Boolean =
            HFP_HANDS_FREE_UUID in services && A2DP_SINK_UUID in services && MAP_NOTIFICATION_UUID in services

        fun describeDeviceClass(deviceClass: Int?): String =
            when (deviceClass) {
                null -> "未知"
                DEVICE_CLASS_CAR_AUDIO -> "车载音频"
                else -> String.format(java.util.Locale.ROOT, "0x%04X", deviceClass)
            }

        /**
         * 目标设备 SDP 缓存摘要：已知蓝牙标准服务写简称，其余（含厂商私有 UUID）写全称。
         * 缓存未发现 …caff 不能证明服务不存在，车机也可能主动连接手机的 …cafe 服务。
         */
        fun describeServices(uuids: List<UUID>): String {
            val names =
                uuids.distinct().map { uuid ->
                    val text = uuid.toString().lowercase()
                    when {
                        uuid == ACCESSORY_IAP2_UUID -> "iAP2(…caff)"
                        text.endsWith(BASE_UUID_SUFFIX) && text.startsWith("0000") ->
                            text.substring(4, 8).toInt(16).let { short ->
                                KNOWN_SERVICES[short]
                                    ?: String.format(java.util.Locale.ROOT, "0x%04X", short)
                            }
                        else -> text
                    }
                }
            val services = if (names.isEmpty()) "缓存为空" else "缓存 ${names.size} 个服务：${names.joinToString(" / ")}"
            val iap2 = if (ACCESSORY_IAP2_UUID in uuids) "有" else "缓存未发现，服务是否存在未确定"
            return "$services；接收端 iAP2(…caff) 服务=$iap2"
        }
    }

    private var thread: Thread? = null
    private val currentSocket = AtomicReference<BluetoothSocket?>(null)
    private val stateMonitor = AtomicReference<BluetoothStateMonitor?>(null)
    private var diagnosticsEpoch = 0L

    /**
     * 客户端线程世代号：start()/stop() 都会递增。卡在阻塞 connect() 里的线程被
     * stop() 解除阻塞后（关闭 connecting socket），会因世代不符直接退出——
     * 防止「stop 后线程残活、用户再次启动时新旧两代并发连车机」
     * （2026-10-11 实测：多个僵尸线程并发 RFCOMM 会让车机频繁拆链）。
     */
    private val generation =
        java.util.concurrent.atomic
            .AtomicLong(0)

    private val activeChannel = AtomicReference<Iap2LinkChannel?>(null)

    /** 链路及其会话对象（成对保存，退役时只取属于当前链路的会话发 0xEA01）。 */
    private val activeSession = AtomicReference<Pair<Iap2LinkChannel, Iap2SenderSession>?>(null)

    @Volatile
    private var running = false

    /** 目标设备不在已配对列表的提示节流（避免每 3 秒刷屏）。 */
    private var lastTargetMissingLogAt = 0L

    /** 「无 iAP2 服务→跳过」日志去重（每地址一次即可，重复轮询不刷屏）。 */
    private val skippedNoService = java.util.Collections.synchronizedSet(HashSet<String>())

    /** 拒绝主动连入的车机改为等回连（见 [InboundWaitPolicy]）。 */
    private val inboundWait = InboundWaitPolicy { SystemClock.elapsedRealtime() }

    /** 「是否提供 iAP2 服务」结论缓存（地址→结论）：SDP 查询不便宜，勿每 3s 重查。 */
    private val iap2ServiceCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * 设备是否提供配件端 iAP2 服务（…caff）：先读系统 uuids 缓存，缺失再
     * `fetchUuidsWithSdp` 触发一次 SDP 查询并等 `ACTION_UUID` 广播（超时按无服务）。
     * 结论缓存到客户端停止——车机固件升级换 UUID 的场景由重启 App 覆盖。
     * 权限：start() 已校验 BLUETOOTH_CONNECT；uuids/fetchUuidsWithSdp 的
     * SecurityException 由 runCatching 吸收（探测失败按无服务处理，不断音频）。
     */
    @SuppressLint("MissingPermission")
    private fun awaitIap2Service(
        device: BluetoothDevice,
        diagnosticEpoch: Long,
    ): Boolean {
        iap2ServiceCache[device.address]?.let { return it }
        if (cachedUuids(device).contains(ACCESSORY_IAP2_UUID)) {
            iap2ServiceCache[device.address] = true
            return true
        }
        val has = probeServices(device, diagnosticEpoch).second.contains(ACCESSORY_IAP2_UUID)
        iap2ServiceCache[device.address] = has
        return has
    }

    @SuppressLint("MissingPermission")
    private fun cachedUuids(device: BluetoothDevice): List<UUID> =
        runCatching { device.uuids?.map { it.uuid }.orEmpty() }.getOrDefault(emptyList())

    /** 触发一次 SDP 并等结果；返回（是否在等待窗内返回，服务 UUID 列表）。 */
    @SuppressLint("MissingPermission")
    private fun probeServices(
        device: BluetoothDevice,
        diagnosticEpoch: Long,
    ): Pair<Boolean, List<UUID>> {
        val startedAt = SystemClock.elapsedRealtime()
        val latch = java.util.concurrent.CountDownLatch(1)
        val receiver =
            object : android.content.BroadcastReceiver() {
                override fun onReceive(
                    receiverContext: Context,
                    intent: android.content.Intent,
                ) {
                    @Suppress("DEPRECATION")
                    val hit = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    if (hit?.address == device.address) latch.countDown()
                }
            }
        var registered = false
        var error: RuntimeException? = null
        val started =
            try {
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    android.content.IntentFilter(BluetoothDevice.ACTION_UUID),
                    ContextCompat.RECEIVER_EXPORTED,
                )
                registered = true
                device.fetchUuidsWithSdp()
            } catch (failure: RuntimeException) {
                error = failure
                false
            }
        var completed = false
        var interrupted = false
        if (started) {
            try {
                completed = latch.await(SDP_PROBE_TIMEOUT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
                Thread.currentThread().interrupt()
            }
        }
        if (registered) runCatching { context.unregisterReceiver(receiver) }
        val uuids = cachedUuids(device)
        diagnostics.sdp(
            diagnosticEpoch,
            device.address,
            when {
                error != null -> BluetoothDiagnostics.SdpOutcome.ERROR
                interrupted -> BluetoothDiagnostics.SdpOutcome.CANCELLED
                !started -> BluetoothDiagnostics.SdpOutcome.NOT_STARTED
                completed -> BluetoothDiagnostics.SdpOutcome.COMPLETE
                else -> BluetoothDiagnostics.SdpOutcome.TIMEOUT
            },
            SystemClock.elapsedRealtime() - startedAt,
            uuids.size,
            uuids.contains(ACCESSORY_IAP2_UUID),
            error,
        )
        return completed to uuids
    }

    /** 指定目标的服务摘要只读缓存，实际的 SDP 查询由 RFCOMM 拨号发起。 */
    private fun reportTargetServices(
        device: BluetoothDevice,
        name: String,
    ) {
        val uuids = cachedUuids(device)
        log("BT-C: 目标「$name」SDP ${describeServices(uuids)}")
    }

    /** 出站探测窗口（车机 ACL 离线且无会话时停止探测，见 [OutboundProbePolicy]）。 */
    private val probePolicy = OutboundProbePolicy()

    private val probeWake = AtomicReference(CountDownLatch(1))

    /** 当前是否处于「暂停探测」状态（只用于暂停/恢复日志去重）。 */
    @Volatile
    private var probePaused = false

    /** ACL 未知时的配置文件在线结论缓存（地址 → (在线, 查询时间)）。 */
    private val profileOnlineCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Long>>()

    /**
     * CarPlay 会话结束（推流终止）后调用：给一个短暂的探测宽限窗口——车上掉线时还能自动重连，
     * 车机已熄火（ACL 已断）时到点即停，不再整夜探测（2026-11-03/04 奇瑞日志）。
     */
    fun armAfterSessionEnd() {
        probePolicy.arm(SystemClock.elapsedRealtime(), OutboundProbePolicy.SESSION_END_GRACE_MILLIS)
    }

    internal fun retryAfterWifiHandoff(address: String) {
        probePolicy.arm(SystemClock.elapsedRealtime(), OutboundProbePolicy.SESSION_END_GRACE_MILLIS, peer = address)
    }

    fun hasProbeWindow(): Boolean = running && probePolicy.hasOpenWindow(SystemClock.elapsedRealtime())

    fun canRetryAfterAclLoss(address: String?): Boolean {
        val acl = address?.let(BtAclTracker::observe) ?: return false
        return running && probePolicy.shouldProbe(acl, SystemClock.elapsedRealtime(), peer = address)
    }

    /**
     * 该设备此刻是否值得主动连：ACL 在线、或处于探测窗口内；ACL 状态未知（进程启动晚于
     * 车机连上）且窗口已过时，以 HFP/A2DP 是否在线兜底（节流，避免每轮都查）。
     */
    private fun probeAllowed(
        device: BluetoothDevice,
        nowMillis: Long,
    ): Boolean {
        val acl = BtAclTracker.observe(device.address)
        if (probePolicy.shouldProbe(acl, nowMillis, peer = device.address)) return true
        if (acl != null) return false
        val cached = profileOnlineCache[device.address]
        if (cached != null && nowMillis - cached.second < PROFILE_ONLINE_RECHECK_MILLIS) return cached.first
        val online = runCatching { BtProfiles.connectedNames(context, device.address).isNotEmpty() }.getOrDefault(false)
        profileOnlineCache[device.address] = online to nowMillis
        return online
    }

    /** 包住一次本应用发起的蓝牙链路操作（见 [OutboundProbePolicy.beginSelfLinkChange]）。 */
    private inline fun <T> selfLinkChange(block: () -> T): T {
        probePolicy.beginSelfLinkChange(SystemClock.elapsedRealtime())
        try {
            return block()
        } finally {
            probePolicy.endSelfLinkChange(SystemClock.elapsedRealtime())
        }
    }

    /** 「蓝牙已连接→已断开」日志节流时间戳。 */
    private var lastProfileLogAt = 0L

    val isRunning: Boolean get() = running

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    fun start(): Boolean {
        // 用户点连接 / ACL 自动拉起：都打开一次探测窗口（客户端可能正处于暂停探测状态）
        probePolicy.arm(SystemClock.elapsedRealtime(), OutboundProbePolicy.USER_WINDOW_MILLIS)
        if (running) {
            probeWake.getAndSet(CountDownLatch(1)).countDown()
            return true
        }
        if (!hasPermission()) {
            log("BT-C: 缺少 BLUETOOTH_CONNECT 权限")
            return false
        }
        val adapter =
            try {
                context.getSystemService(BluetoothManager::class.java)?.adapter
            } catch (_: Exception) {
                null
            }
        if (adapter == null || !adapter.isEnabled) {
            log("BT-C: 蓝牙不可用或未开启")
            return false
        }
        // 每轮启动重置 SDP 结论与跳过日志（新配对/换固件后重新探测）
        iap2ServiceCache.clear()
        skippedNoService.clear()
        inboundWait.reset()
        profileOnlineCache.clear()
        probePaused = false
        running = true
        val myGeneration = generation.incrementAndGet()
        val diagnosticEpoch = diagnostics.epoch().also { diagnosticsEpoch = it }
        diagnostics.client(diagnosticEpoch, started = true)
        stateMonitor
            .getAndSet(
                BluetoothStateMonitor(
                    context,
                    diagnostics,
                    diagnosticEpoch,
                    targetProvider,
                    onAdapterStateChanged = onAdapterStateChanged,
                ) {
                    running && generation.get() == myGeneration
                }.also { it.start() },
            )?.stop()
        val target = targetProvider()
        log(
            "BT-C: 启动——将主动连入车机的无线 iAP2 服务（…caff）" +
                if (target != null) {
                    "，目标：「${target.name}」${target.address}（只连该设备）"
                } else {
                    "（未指定目标：依次尝试全部候选设备，可在「连接准备」中指定）"
                },
        )
        Thread({ connectLoop(myGeneration, diagnosticEpoch) }, "iap2-bt-client").apply {
            isDaemon = true
            thread = this
            start()
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun connectLoop(
        myGeneration: Long,
        diagnosticEpoch: Long,
    ) {
        val adapter =
            try {
                context.getSystemService(BluetoothManager::class.java)?.adapter
            } catch (_: Exception) {
                null
            } ?: return
        var lastFailureLogAt = 0L
        val profileTrials = HashSet<String>()
        // 每轮独占摘要标记，旧拨号返回时不能消耗新轮的报告机会。
        val targetServicesReported = HashSet<String>()
        while (running && generation.get() == myGeneration) {
            // 检查候选前取得信号，避免上车事件落在检查后、开始等待前。
            val wake = probeWake.get()
            // 静默降噪（2026-10-10 用户实测后启用）——会话期间完全静默，不产生任何连接尝试/日志：
            //  - 有入站连接：接收端正在连我们（两条 RFCOMM 会互相踩；Audi 实测双会话混乱）
            //  - sessionActive：CarPlay 会话已建立（已拿到端点）——与其它接收端的连接尝试全部暂停
            //    典型场景：连着 Redmi/DiPlay 时不再无脑探测车机 Audi（消除日志噪音与蓝牙churn）；
            //    会话结束（任一端 BT 会话终结 / 手动断开）时自动恢复。
            if (BtSessionGate.outboundPaused || wifiHandoffDetached()) {
                awaitProbe(wake, 2_000)
                continue
            }
            val bonded = candidateDevices(adapter)
            if (bonded.isEmpty()) {
                // 指定目标但未配对时 candidateDevices 已给出节流提示；此时其它已配对设备仍在，不能说「没有」
                if (targetProvider() == null) log("BT-C: 没有已配对的蓝牙设备——请先在系统设置里与车机完成蓝牙配对")
                awaitProbe(wake, RETRY_DELAY_MILLIS * 3)
                continue
            }
            // 车机 ACL 已断开且没有会话时不再主动连（2026-11-03/04 奇瑞整夜每分钟探测一次）。
            // 车机重新上电时 ACL 连上，CarBluetoothReceiver 会重新拉起会话。
            val now = SystemClock.elapsedRealtime()
            val candidates = bonded.filter { probeAllowed(it, now) }
            if (candidates.isEmpty()) {
                if (!probePaused) {
                    probePaused = true
                    log("BT-C: 车机蓝牙未连接且无会话——暂停主动探测（车机蓝牙连上或再次点「连接」后恢复）")
                }
                awaitProbe(wake, PROBE_IDLE_POLL_MILLIS)
                continue
            }
            if (probePaused) {
                probePaused = false
                log("BT-C: 恢复主动探测")
            }
            for (device in candidates) {
                if (!running || generation.get() != myGeneration) return
                val name =
                    try {
                        device.name
                    } catch (_: SecurityException) {
                        null
                    } ?: device.address
                runCatching { adapter.cancelDiscovery() }
                // 自动模式（未选目标）先过 SDP 闸门：候选=全部已配对设备，耳机/手表
                // 没有 iAP2 服务，连不上还白白被断 HFP/A2DP（设备级断开兜底更会波及
                // 其它在线设备）——确认提供 …caff 才进入「断开+连接」流程。选定目标直接拨号。
                val selectedTarget = targetProvider() != null
                // 配对记录包含入站成功，只限制单次拨号时长，不豁免回连等待策略。
                val boundedDial = Iap2Pairings.current(context).canRespond(device.address, device.bondState)
                val enhancedRecognition = BtEnhancementPrefs.enhancedRecognition(context)
                val peerQuirk = if (enhancedRecognition) BtPeerQuirkMemory.get(context, device.address) else null
                val deviceClass = runCatching { device.bluetoothClass?.deviceClass }.getOrNull()
                val enhancedCarPeer =
                    enhancedRecognition &&
                        !selectedTarget &&
                        CarDeviceClassifier.isCarDevice(
                            targetAddress = null,
                            address = device.address,
                            name = runCatching { device.name }.getOrNull(),
                            deviceClass = deviceClass,
                            enhancedMatching = true,
                        )
                if (!selectedTarget && !awaitIap2Service(device, diagnosticEpoch)) {
                    if (enhancedCarPeer) {
                        BtPeerQuirkMemory.recordSdpResult(context, device.address, hasAccessoryIap2 = false)
                    }
                    val remembered =
                        Iap2ReceiverMemory.contains(context, device.address) ||
                            (peerQuirk != null && (peerQuirk.inboundOnly || peerQuirk.lastSdpHasAccessoryIap2 == true))
                    val services = cachedUuids(device)
                    when (
                        sdpGateDecision(
                            hasIap2Service = false,
                            deviceClass = deviceClass,
                            rememberedReceiver = remembered,
                            services = services,
                        )
                    ) {
                        SdpGate.SKIP -> {
                            if (skippedNoService.add(device.address)) {
                                log(
                                    "BT-C: 跳过「$name」（未发现 iAP2 服务——非 CarPlay 设备，保持其音频连接；" +
                                        "设备类别=${describeDeviceClass(deviceClass)}）",
                                )
                            }
                            continue
                        }

                        else ->
                            if (skippedNoService.add(device.address)) {
                                log(
                                    "BT-C: 「$name」SDP 未声明 iAP2，但" +
                                        when {
                                            remembered -> "曾建立过 iAP2 链路"
                                            deviceClass == DEVICE_CLASS_CAR_AUDIO -> "设备类别=车载音频"
                                            else -> "服务组合像车机（HFP+A2DP接收+MAP通知）"
                                        } +
                                        "——仍尝试连接（部分车机不在 SDP 里声明 …caff）",
                                )
                            }
                    }
                } else if (enhancedCarPeer) {
                    BtPeerQuirkMemory.recordSdpResult(context, device.address, hasAccessoryIap2 = true)
                }
                // SDP 等待期间用户可能已停止或重启；旧轮不能再创建一个无法被 stop() 关闭的新 socket。
                if (!running || generation.get() != myGeneration) return
                // L7 统一风暴保护：冷却期内跳过出站拨号，留出无竞争恢复窗口
                if (BtEnhancementPrefs.unifiedStormDenyList(context)) {
                    val stormBlock = BtStormGuard.isBlocked(device.address, BtConnectionDenyList.Direction.OUTBOUND)
                    if (stormBlock != null) {
                        val nowMs = android.os.SystemClock.uptimeMillis()
                        if (nowMs - lastFailureLogAt > FAILURE_LOG_THROTTLE_MILLIS) {
                            lastFailureLogAt = nowMs
                            log("BT-C: L7 风暴保护冷却中（近 ${stormBlock.failuresInWindow} 次失败，剩余 ${stormBlock.remainingSeconds} 秒）")
                        }
                        continue
                    }
                }
                // 已确认只接受车机回连，或刚被对端连续秒断出站：暂停每 3 秒重拨，给入站监听留出无竞争窗口
                if (inboundWait.skipOutbound(device.address, boundedDial = boundedDial)) continue
                // 未知设备先保留 HFP/A2DP；只有已保存的本地策略或用户发起的一次对照才断开。
                // 每次 start 对同一目标最多执行一次，失败后恢复保留连接的基线，避免 ACL 反复震荡。
                if (ReceiverDetectionRuntime.bluetooth(device.address) == BluetoothBringup.DISCONNECT_PROFILES &&
                    profileTrials.add(device.address)
                ) {
                    val trialEpoch = ReceiverDetectionRuntime.profileTrialStarting(device.address)
                    // 主动断 HFP/A2DP 可能连带 ACL 断开：标记为自己引起，不能据此停止重试
                    val result =
                        selfLinkChange {
                            BtProfilePolicySuppressor.suppress(context, device.address, log)
                            BtProfiles.disconnectChecked(context, device)
                        }
                    ReceiverDetectionRuntime.profileTrialCompleted(
                        trialEpoch,
                        result.known,
                        result.disconnected,
                        result.before.isNotEmpty(),
                    )
                    if (result.before.isNotEmpty() || !result.known) {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastProfileLogAt > PROFILE_LOG_THROTTLE_MILLIS) {
                            lastProfileLogAt = now
                            log(
                                "BT-C: 本地适配蓝牙对照：known=${result.known} disconnected=${result.disconnected}" +
                                    " before=${result.before.joinToString("/")} remaining=${result.remaining.joinToString("/")}",
                            )
                        }
                    }
                }
                // 出站 RFCOMM 尝试本身可能拉起又拆掉 ACL：同样标记为自己引起（connect() 可阻塞数十秒）
                val socket =
                    selfLinkChange {
                        tryConnect(device, name, myGeneration, diagnosticEpoch, boundedDial, targetServicesReported)
                    }
                try {
                    if (socket != null) {
                        if (!running || generation.get() != myGeneration) return
                        if (BtSessionGate.sessionActive || wifiHandoffDetached()) break
                        log("BT-C: ✓ 已连入 $name 的无线 iAP2 服务（RFCOMM 建立）")
                        Iap2ReceiverMemory.remember(context, device.address)
                        selfLinkChange { runSession(socket) }
                        break
                    }
                    if (BtSessionGate.outboundPaused || wifiHandoffDetached()) break
                    val now = android.os.SystemClock.uptimeMillis()
                    if (!inboundWait.isWaiting(device.address) && now - lastFailureLogAt > FAILURE_LOG_THROTTLE_MILLIS) {
                        lastFailureLogAt = now
                        log("BT-C: 连接 $name 失败（具体阶段与系统异常见 BT-DIAG），3 秒后重试…")
                    }
                } catch (error: IOException) {
                    log("BT-C: RFCOMM 初始化失败 - ${error.message}")
                    break
                } finally {
                    if (socket != null) closeOutbound(socket)
                }
            }
            awaitProbe(wake, RETRY_DELAY_MILLIS)
        }
        log("BT-C: 客户端已停止")
    }

    /**
     * 候选设备：优先 SDP 缓存里带配件端 UUID 的已配对设备，加上 SDP 闸门放行的例外（见 [autoCandidates]）；
     * 缓存缺失时退化为全部已配对设备（connect 时的 SDP 查询会自行过滤）。
     * 指定了目标车机时**只返回该设备**（用户配对了多台车机时避免误连）。
     */
    @SuppressLint("MissingPermission")
    private fun candidateDevices(adapter: android.bluetooth.BluetoothAdapter): List<BluetoothDevice> {
        val bonded =
            try {
                adapter.bondedDevices?.toList().orEmpty()
            } catch (_: SecurityException) {
                emptyList()
            }
        targetProvider()?.let { target ->
            // 目标策略：地址命中即唯一候选——不再按 SDP 缓存过滤（缓存可能缺失，
            // 而用户显式指定就该尝试）；目标不在已配对列表时给一次提示并空转等待。
            val hit = bonded.filter { TargetDevicePrefs.matches(target, it.address) }
            if (hit.isEmpty()) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastTargetMissingLogAt > FAILURE_LOG_THROTTLE_MILLIS) {
                    lastTargetMissingLogAt = now
                    log(
                        "BT-C: 目标设备「${target.name}」(${target.address}) 不在已配对列表" +
                            "——请到系统蓝牙设置完成配对，或在「连接准备」改选目标",
                    )
                }
                return emptyList()
            }
            return hit
        }
        return autoCandidates(bonded, online = { BtAclTracker.observe(it.address)?.connected == true }) { device ->
            val services = cachedUuids(device)
            sdpGateDecision(
                hasIap2Service = ACCESSORY_IAP2_UUID in services,
                deviceClass = runCatching { device.bluetoothClass?.deviceClass }.getOrNull(),
                rememberedReceiver = Iap2ReceiverMemory.contains(context, device.address),
                services = services,
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryConnect(
        device: BluetoothDevice,
        name: String,
        myGeneration: Long,
        diagnosticEpoch: Long,
        boundedDial: Boolean,
        targetServicesReported: MutableSet<String>,
    ): BluetoothSocket? {
        val target = targetProvider()
        val trace =
            diagnostics.connectStarted(
                diagnosticEpoch,
                device.address,
                runCatching { device.bondState }.getOrNull(),
                when {
                    target == null -> BluetoothDiagnostics.PeerMatch.UNSELECTED
                    TargetDevicePrefs.matches(target, device.address) -> BluetoothDiagnostics.PeerMatch.TARGET
                    else -> BluetoothDiagnostics.PeerMatch.OTHER
                },
            )
        val socket =
            try {
                device.createRfcommSocketToServiceRecord(ACCESSORY_IAP2_UUID)
            } catch (error: IOException) {
                diagnostics.connectFinished(
                    trace,
                    creatingSocket = true,
                    error = error,
                    cancelled =
                        !running || generation.get() != myGeneration,
                )
                return null
            } catch (error: SecurityException) {
                diagnostics.connectFinished(
                    trace,
                    creatingSocket = true,
                    error = error,
                    cancelled =
                        !running || generation.get() != myGeneration,
                )
                return null
            }
        // stop() 需要先拿到 socket；仲裁等到真正调用 connect() 前才登记。
        currentSocket.set(socket)
        val connectStartedAt = SystemClock.elapsedRealtime()
        val pending = AtomicBoolean(true)
        val preempted = AtomicBoolean(false)
        var timeout: ScheduledFuture<*>? = null
        var connected = false
        var dialed = false
        var failure: Exception? = null
        try {
            if (running &&
                generation.get() == myGeneration &&
                BtSessionGate.beginOutbound(socket, pending, preempted, wifiHandoffDetached())
            ) {
                if (boundedDial) {
                    timeout =
                        dialTimer.schedule(
                            { expireDial(socket, pending) },
                            DIAL_TIMEOUT_MILLIS,
                            TimeUnit.MILLISECONDS,
                        )
                }
                BtSessionGate.connectOutbound(pending, preempted) {
                    dialed = true
                    socket.connect()
                }
                if (running && generation.get() == myGeneration) {
                    diagnostics.connectFinished(trace)
                    connected = true
                    return socket
                }
            }
        } catch (error: IOException) {
            failure =
                when {
                    pending.getAndSet(false) -> error
                    preempted.get() -> null
                    else -> SocketTimeoutException("RFCOMM dial timeout")
                }
        } catch (error: SecurityException) {
            failure = error
        } finally {
            pending.set(false)
            if (!connected) closeOutbound(socket)
            timeout?.cancel(false)

            if (dialed &&
                !preempted.get() &&
                target != null &&
                running &&
                generation.get() == myGeneration &&
                targetServicesReported.add(device.address)
            ) {
                reportTargetServices(device, name)
            }
        }
        if (preempted.get()) {
            log("BT-C: 入站连接已接管，取消在途出站拨号")
        }
        val cancelled = failure == null || !running || generation.get() != myGeneration
        diagnostics.connectFinished(trace, error = failure, cancelled = cancelled)
        if (!cancelled && failure is IOException) {
            noteConnectFailure(device, name, failure, SystemClock.elapsedRealtime() - connectStartedAt)
        }
        return null
    }

    private fun expireDial(
        socket: BluetoothSocket,
        pending: AtomicBoolean,
    ) {
        runCatching { BtSessionGate.expireOutbound(socket, pending) }
            .onSuccess { expired ->
                if (expired) {
                    currentSocket.compareAndSet(socket, null)
                    log("BT-C: ${DIAL_TIMEOUT_MILLIS}ms 内未拨通，已关闭出站 socket 并释放登记")
                }
            }.onFailure { error ->
                log("BT-C: 拨号超时后关闭出站 socket 失败：${error.message}")
            }
    }

    private fun closeOutbound(socket: BluetoothSocket) {
        currentSocket.compareAndSet(socket, null)
        runCatching { socket.close() }
        BtSessionGate.outboundFinished(socket)
    }

    @SuppressLint("MissingPermission")
    private fun noteConnectFailure(
        device: BluetoothDevice,
        name: String,
        error: IOException,
        elapsedMs: Long,
    ) {
        if (BtEnhancementPrefs.unifiedStormDenyList(context)) {
            val decision = BtStormGuard.recordFailure(device.address, BtConnectionDenyList.Direction.OUTBOUND)
            if (decision.justTripped) {
                log("BT-C: L7 风暴保护触发，暂停对「$name」主动拨号 ${decision.remainingMillis / 1000} 秒")
            }
        }
        val services = cachedUuids(device)
        if (!inboundWait.failed(device.address, services, BluetoothFailure.reason(error), elapsedMs)) return
        if (BtEnhancementPrefs.enhancedRecognition(context)) {
            val deviceClass = runCatching { device.bluetoothClass?.deviceClass }.getOrNull()
            val enhancedCarPeer =
                CarDeviceClassifier.isCarDevice(
                    targetAddress = null,
                    address = device.address,
                    name = runCatching { device.name }.getOrNull(),
                    deviceClass = deviceClass,
                    enhancedMatching = true,
                )
            if (enhancedCarPeer) {
                BtPeerQuirkMemory.recordInboundOnly(context, device.address, inboundOnly = true)
            }
        }
        log(
            "BT-C: 「$name」不接受手机主动连入（SDP 无 …caff，${elapsedMs}ms 即 READ_FAILED" +
                (if (InboundWaitPolicy.INBOUND_ONLY_SIGNATURE in services) "，带艾瑞泽 8 同款厂商服务" else "") +
                "）——改为等待车机回连：请在车机蓝牙/CarPlay 设备列表中点选本机；" +
                "每 ${InboundWaitPolicy.PROBE_INTERVAL_MILLIS / 1000} 秒仍试一次主动连接",
        )
        onAwaitingReceiverTap(name)
    }

    @SuppressLint("MissingPermission")
    private fun runSession(socket: BluetoothSocket) {
        val myGeneration = generation.get()
        val peerAddress = runCatching { socket.remoteDevice?.address }.getOrNull()
        val sessionStartedAt = SystemClock.elapsedRealtime()
        val endpointDelivered = AtomicBoolean(false)
        val pairing = Iap2Pairings.current(context).attempt(socket)
        log("BT-C: iAP2 RFCOMM 出站握手角色=${pairing.role}")
        val stream =
            StreamDuplexStream(socket.inputStream, socket.outputStream) {
                runCatching { socket.close() }
            }
        val channel = createIap2BluetoothLinkChannel(stream, name = "iap2-bt-car", role = pairing.role, log = log)
        if (!running || generation.get() != myGeneration) {
            runCatching { channel.close() }
            return
        }
        activeChannel.set(channel)
        try {
            channel.runSenderSession(
                context,
                SESSION_TIMEOUT_MILLIS,
                log,
                {
                    endpointDelivered.set(true)
                    if (peerAddress != null) {
                        inboundWait.connected(peerAddress)
                        BtStormGuard.recordHealthy(peerAddress)
                    }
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
                peerAddress = peerAddress,
                onObservation = onObservation,
                unverifiedInvitePending = unverifiedInvitePending,
                onSession = { session -> if (activeChannel.get() === channel) activeSession.set(channel to session) },
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: IOException) {
            log("BT-C: SESSION 失败 - ${error.message}")
        } finally {
            val ownedChannel = activeChannel.compareAndSet(channel, null)
            activeSession.get()?.takeIf { it.first === channel }?.let { activeSession.compareAndSet(it, null) }
            channel.close()
            val sessionElapsedMs = SystemClock.elapsedRealtime() - sessionStartedAt
            if (countsAsPostConnectDrop(
                    ownedChannel = ownedChannel,
                    running = running,
                    sameGeneration = generation.get() == myGeneration,
                ) &&
                !endpointDelivered.get() &&
                peerAddress != null
            ) {
                if (BtEnhancementPrefs.unifiedStormDenyList(context)) {
                    BtStormGuard.recordFailure(peerAddress, BtConnectionDenyList.Direction.OUTBOUND)
                }
                if (inboundWait.postConnectDroppedBeforeEndpoint(peerAddress, sessionElapsedMs)) {
                    log(
                        "BT-C: 连续 ${InboundWaitPolicy.POST_CONNECT_DROP_THRESHOLD} 次主动连接在端点交付前被对端快速关闭" +
                            "（${sessionElapsedMs}ms）——暂停主动拨号 ${InboundWaitPolicy.POST_CONNECT_WAIT_MILLIS / 1000} 秒，" +
                            "保持入站监听等待接收端回连",
                    )
                }
            }
            log("BT-C: 本轮会话结束（客户端仍在运行，将自动重连）")
        }
    }

    /**
     * 主动结束当前 BT 控制会话（不影响重连循环）。
     *
     * [eaStopReason] 非空时先结束本轮 EA 会话（0xEA01，见 [retireControlLink]）；
     * 为 null 时立即关闭，供 AirPlay 配对前复现控制通道退役状态。
     */
    fun detachCurrentSession(eaStopReason: String? = null) {
        val channel = activeChannel.getAndSet(null)
        val session = activeSession.getAndSet(null)?.takeIf { it.first === channel }?.second
        val socket = currentSocket.getAndSet(null)
        if (channel == null) {
            socket?.let { runCatching { it.close() } }
            return
        }
        retireControlLink(session, eaStopReason) {
            channel.close()
            socket?.let { runCatching { it.close() } }
        }
        log("BT-C: 已主动断开当前控制会话")
    }

    fun stop() {
        running = false
        // 递增世代：即便有线程卡在 connect()，事后也会因世代不符自杀，不会在下次启动时复活
        generation.incrementAndGet()
        stateMonitor.getAndSet(null)?.stop()
        diagnostics.client(diagnosticsEpoch, started = false)
        currentSocket.getAndSet(null)?.let { runCatching { it.close() } }
        activeChannel.getAndSet(null)?.let { runCatching { it.close() } }
        activeSession.set(null)
        thread?.interrupt()
        thread = null
        log("BT-C: 已停止")
    }

    private fun awaitProbe(
        wake: CountDownLatch,
        millis: Long,
    ) {
        try {
            wake.await(millis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
    }
}

/**
 * 只有本代 [Iap2BluetoothClient] 仍拥有当前通道、仍在运行、且未被新的 start/stop
 * 换代时，端点前断开才计入「对端秒断」退避。主动 [Iap2BluetoothClient.detachCurrentSession]
 * 会把 activeChannel 取空，旧代 stop() 也会先取空再递增 generation，因此都不会误触发 30 秒暂停。
 */
internal fun countsAsPostConnectDrop(
    ownedChannel: Boolean,
    running: Boolean,
    sameGeneration: Boolean,
): Boolean = ownedChannel && running && sameGeneration

/**
 * 只有一条 RFCOMM 通道进入 iAP2。
 * - 出站从调用 `connect()` 前持有登记；若 `connect()` 仍在途阻塞时收到真实入站连接，入站可抢占并关闭在途出站 socket；
 * - 一旦出站 `connect()` 已建立，后续入站照旧拒绝且不拆已建出站会话。
 */
object BtSessionGate {
    private val lock = Any()
    private var inbound = false
    private var preemptingInbound = false
    private var outbound: Closeable? = null
    private var dialingPending: AtomicBoolean? = null
    private var dialingPreempted: AtomicBoolean? = null

    internal val outboundPaused: Boolean
        get() = synchronized(lock) { inbound || preemptingInbound || outbound != null || sessionActive }

    internal fun admitInbound(): Boolean {
        val preemptTarget: Closeable
        synchronized(lock) {
            if (inbound || preemptingInbound) return false
            val currentOutbound = outbound
            if (currentOutbound == null) {
                inbound = true
                return true
            }
            val pending = dialingPending
            val preempted = dialingPreempted
            // 仅当出站仍在 connect() 阻塞中（pending 尚未被超时或完成消费）时才允许入站抢占；
            // 已建立的出站会话或正在超时关闭的 socket 一律保持拒绝。
            if (pending == null || !pending.getAndSet(false)) return false
            preempted?.set(true)
            preemptingInbound = true
            preemptTarget = currentOutbound
        }
        val closed = runCatching { preemptTarget.close() }.isSuccess
        return synchronized(lock) {
            preemptingInbound = false
            if (!closed) {
                false
            } else {
                if (outbound === preemptTarget) outbound = null
                dialingPending = null
                dialingPreempted = null
                inbound = true
                true
            }
        }
    }

    internal fun inboundFinished() {
        synchronized(lock) { inbound = false }
    }

    internal fun beginOutbound(
        socket: Closeable,
        pending: AtomicBoolean? = null,
        preempted: AtomicBoolean? = null,
        wifiHandoffDetached: Boolean = false,
    ): Boolean =
        synchronized(lock) {
            if (inbound || preemptingInbound || outbound != null || sessionActive || wifiHandoffDetached) return false
            outbound = socket
            dialingPending = pending
            dialingPreempted = preempted
            true
        }

    internal fun outboundFinished(socket: Closeable) {
        synchronized(lock) {
            if (outbound === socket) {
                outbound = null
                dialingPending = null
                dialingPreempted = null
            }
        }
    }

    internal fun connectOutbound(
        pending: AtomicBoolean,
        preempted: AtomicBoolean? = null,
        connect: () -> Unit,
    ) {
        synchronized(lock) {
            if (outbound != null) {
                dialingPending = pending
                dialingPreempted = preempted
            }
        }
        try {
            connect()
        } finally {
            synchronized(lock) {
                if (dialingPending === pending) {
                    dialingPending = null
                    dialingPreempted = null
                }
            }
        }
        if (!pending.getAndSet(false)) throw SocketTimeoutException("RFCOMM dial timeout")
    }

    /** 超时先让迟到的 connect() 结果失效，确认 socket 关闭后才允许下一条通道。 */
    internal fun expireOutbound(
        socket: Closeable,
        pending: AtomicBoolean,
    ): Boolean {
        if (!pending.getAndSet(false)) return false
        socket.close()
        outboundFinished(socket)
        return true
    }

    /**
     * CarPlay 会话已建立（任一路径成功拿到端点后置位，由 SessionController 维护）：
     * 暂停一切出站连接尝试（静默降噪）——典型表现为连着 DiPlay 时不再探测 Audi。
     * 会话结束/手动断开时由 SessionController 清除。
     */
    @Volatile
    var sessionActive: Boolean = false
}
