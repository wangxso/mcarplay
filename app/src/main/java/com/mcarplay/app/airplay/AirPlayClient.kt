package com.mcarplay.app.airplay

import android.content.Context
import android.os.SystemClock
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.audio.AudioProfile
import com.mcarplay.app.audio.AudioSender
import com.mcarplay.app.audio.AudioTuning
import com.mcarplay.app.carlife.CarWithVideoNegotiation
import com.mcarplay.app.compat.CompatibilityInputs
import com.mcarplay.app.compat.CompatibilityMemory
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.CompatibilityResolver
import com.mcarplay.app.compat.CompatibilityStage
import com.mcarplay.app.compat.FrozenPolicy
import com.mcarplay.app.compat.InfoRequest
import com.mcarplay.app.compat.PolicyFreezeBoundary
import com.mcarplay.app.compat.PolicySettings
import com.mcarplay.app.compat.ReceiverCapabilities
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ReceiverCompatibility.LocalVideoCapability
import com.mcarplay.app.compat.ReceiverDetectionRuntime
import com.mcarplay.app.compat.ReceiverProbePlan
import com.mcarplay.app.compat.ResolvedPolicy
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.compat.VehiclePresetRuntime
import com.mcarplay.app.compat.policySettings
import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.NowPlayingState
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.iap2.RouteGuidance
import com.mcarplay.app.input.ConsumerKeys
import com.mcarplay.app.input.HidCalibrationResult
import com.mcarplay.app.input.HidNavigation
import com.mcarplay.app.input.RawHidFrame
import com.mcarplay.app.input.TouchReports
import com.mcarplay.app.net.EndpointCandidate
import com.mcarplay.app.net.EndpointCandidateBindingGuard
import com.mcarplay.app.net.EndpointCandidateProbe
import com.mcarplay.app.net.EndpointCandidateRace
import com.mcarplay.app.net.EndpointCandidateRaceHandle
import com.mcarplay.app.net.EndpointCandidateRacePolicy
import com.mcarplay.app.net.EndpointCandidateRaceResult
import com.mcarplay.app.net.EndpointCandidateReport
import com.mcarplay.app.net.EndpointCandidateVerifiedEndpoint
import com.mcarplay.app.net.EndpointHosts
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.TcpLiveness
import com.mcarplay.app.net.WifiMacResolver
import com.mcarplay.app.util.DeviceIdentity
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 实际是否在会话 SETUP 提议 `mainBuffered`：接收端策略意图 ∩ 本端发送端实现能力。
 *
 * 策略层保留各接收端的原始意图（如手动奔驰始终撤回）；发送端能力是全局事实，
 * 二者分开表达。当前 [ReceiverCompatibility.SENDER_IMPLEMENTS_BUFFERED_AUDIO] 为
 * `false`，因此任何接收端都不会收到未实现的 type-103 通道声明。
 */
internal fun effectiveMainBufferedAudioOffer(policy: ReceiverCompatibility.Policy): Boolean =
    policy.offerMainBufferedAudio && ReceiverCompatibility.SENDER_IMPLEMENTS_BUFFERED_AUDIO

/**
 * MBUX 绝对会话 URI（HyperCar 0.1.0.588 同车机成功轮的请求形状）。
 *
 * 只改 SETUP `/setup`、屏幕 SETUP `/`、RECORD `/`、TEARDOWN `/` 四类请求；
 * `GET /info`、`POST /command`、`POST /feedback` 等仍走相对路径。IPv6 链路本地
 * 地址的 `%<iface>` 在 URI 中必须写成 `%25<iface>`（RFC 6874）。
 */
internal object AirPlaySessionUri {
    fun build(
        host: String?,
        sessionId: Long,
    ): String? {
        val raw =
            host
                ?.trim()
                ?.removeSurrounding("[", "]")
                ?.takeIf { it.isNotEmpty() }
                ?: return null
        if (raw.any { it.isWhitespace() || it.isISOControl() || it in "/?#@" }) return null
        val authority =
            if (raw.contains(':')) {
                "[${raw.replace("%", "%25")}]"
            } else {
                raw
            }
        return "rtsp://$authority/$sessionId"
    }

    fun resolve(
        sessionUri: String?,
        method: String,
        path: String,
    ): String {
        if (sessionUri == null) return path
        return when {
            method == "SETUP" && (path == "/setup" || path == "/") -> sessionUri
            (method == "RECORD" || method == "TEARDOWN") && path == "/" -> sessionUri
            else -> path
        }
    }
}

/**
 * AirPlay 客户端（Phase 2）：
 *  - /info 能力清单拉取与 bplist 解析
 *  - /pair-setup + /pair-verify 完整配对（持久 RTSP 连接上顺序 POST TLV8）
 * 控制器长期身份（ed25519 + 配对 ID）首次生成后存入 SharedPreferences。
 * 后续在此叠加 SETUP/RECORD 流媒体会话。
 */
class AirPlayClient(
    initialEndpoint: Iap2SenderSession.CarPlayEndpoint,
    private val log: (String) -> Unit,
    private val context: Context? = null,
    /**
     * 车机链路代际（蓝牙侧 0x1D01 画像判定，见 [ReceiverProfile.linkGenerationOf]）。
     * 2026-10-23 二次定谳后 marker 协商策略全代际统一（不完成链路协商车机 ~10s
     * 拆链；切屏靠协商完成后的 modesChanged 重申）。控制通道是否先发 detect 由
     * [ReceiverCompatibility.Policy.probeControlIapAfterScreenSetup] 决定。
     */
    private val linkGeneration: ReceiverProfile.LinkGeneration? = null,
    /**
     * 配对窗口内的端点刷新器（每轮重试前调用，必须非阻塞）：返回并入 mDNS 新结果后的
     * 端点，null = 无新信息。Audi MIB3 的 `_airplay._tcp` 常在首次解析之后才上线，
     * 早期实现只在配对前查一次，失败后只能对着网关兜底地址空转到 120s 窗口耗尽。
     */
    private val endpointRefresher: ((Iap2SenderSession.CarPlayEndpoint) -> Iap2SenderSession.CarPlayEndpoint?)? = null,
    /**
     * 配对重试期间的低频钩子（每 ~10s 一次，必须非阻塞）：主控用它重新公告 ctrl mDNS
     * 并报告 mDNS 发现状态。
     *
     * 为什么需要：2026-10-19 奥迪 0.1.7 日志里车机**始终没有探测 ctrl、也没广播
     * `_airplay._tcp`**，而我们在 4s 邀请窗口超时后只对着网关 `:7000` 空转 54s
     * （`ECONNREFUSED`），期间既不再公告、也不报告「mDNS 一条都没发现」。
     * 车机的 Bonjour 可能错过首次公告；周期性重播给它是真实 iPhone 的做法
     * （catplay 每 1s force_announce）。
     */
    private val retryTick: ((attempt: Int) -> Unit)? = null,
    initialInfoRequest: InfoRequest = InfoRequest.GET_EMPTY_PLIST,
    private val detecting: Boolean = false,
    /** 用户明确启动所形成的一次性主屏接管意图租约；首个 modesChanged 成功后才确认消费。 */
    private val explicitStartScreenClaim: ExplicitStartScreenClaim.Lease? = null,
    /** 本轮车机网络 Socket 租约；null 表示实验关闭或本轮无已验证网络，保持既有未绑定路径。 */
    internal val socketLease: SocketLease? = null,
) : MediaNavigationTarget {
    internal val explicitStartScreenClaimLease: ExplicitStartScreenClaim.Lease?
        get() = explicitStartScreenClaim

    @Volatile
    var negotiatedInfoRequest: InfoRequest = initialInfoRequest
        private set

    val capabilityDigest: String?
        get() =
            ReceiverCapabilities.digest(
                endpoint.receiverSignals.copy(
                    features = endpoint.advertisedFeatures ?: endpoint.receiverSignals.features,
                    srcvers = endpoint.sourceVersion ?: endpoint.receiverSignals.srcvers,
                ),
                negotiatedInfo,
                endpoint.publicKey ?: endpoint.deviceIdentifier,
            )

    /**
     * 当前使用的接收端端点。0x4301 晚到 / mDNS 后上线时由主控热更新；
     * 配对循环每轮重试都重新读取，改动在下一轮即生效。
     */
    @Volatile
    private var endpoint: Iap2SenderSession.CarPlayEndpoint = initialEndpoint

    /** 端点代数：ensureConnected 用它检测「连接途中端点被换掉」，避免把新端点的请求发到旧地址。 */
    @Volatile
    private var endpointGeneration = 0

    @Volatile
    private var socket: Socket? = null
    private var cSeq = 0
    private val attemptedFallbackPorts = HashSet<String>()

    /** C2-2 实验：同一车机候选竞速；无 Context 或开关关闭时保持原单路径。 */
    private val candidateRacePref: Boolean by lazy {
        context != null && CompatibilityPrefs.endpointCandidateRace(context)
    }

    // 生产接线不可注入；下面 internal 钩子仅供同模块测试替换绑定/时钟/预算和旧连接端口。
    internal var endpointCandidateRaceEnabledOverride: Boolean? = null
    internal var endpointCandidateBindingGuardFactoryOverride: ((Context?) -> EndpointCandidateBindingGuard?)? = null
    internal var endpointCandidateRaceClockOverride: (() -> Long)? = null
    internal var endpointCandidateRaceBudgetMillisOverride: Long? = null
    internal var endpointCandidateLegacyConnectOverride: ((List<String>) -> Boolean)? = null
    internal var endpointCandidateRaceResultOverride: EndpointCandidateRaceResult? = null
    internal var endpointCandidateAdoptOutcomeOverride: AdoptOutcome? = null

    /** 单测可替换的 SETUP `macAddress` 候选链来源（默认按本机网络接口解析）。 */
    internal var wifiMacCandidatesForSetup: (InetAddress?) -> List<WifiMacResolver.Resolved> = {
        WifiMacResolver.candidates(it)
    }

    private val candidateRaceEnabled: Boolean
        get() = endpointCandidateRaceEnabledOverride ?: candidateRacePref

    /** 非 null = 本轮 SETUP/屏幕/RECORD/TEARDOWN 共用的绝对会话 URI（仅手动 MB_E-P 预设）。 */
    @Volatile
    private var sessionUri: String? = null

    /**
     * 最近一次成功连上接收端时使用的地址（字符串形式，IPv6 链路本地地址带 `%<iface>`）。
     *
     * 车机（尤其奥迪）的 `_airplay._tcp` / 0x4301 常常只给 **IPv6 link-local**；
     * 旧实现只认 IPv4（`contains('.')`），这类端点会被当成「无地址」，退回
     * 网关:7000 兜底——4xxx 固件的车机网关/端口未必是 .1:7000，于是永远连不上。
     * 现在按 catplay 的做法直接使用 Bonjour/0x4301 给的地址，IPv4 优先、IPv6 兜底，
     * 并把**真正连通的地址**交给视频/音频/事件通道（它们必须与配对走同一地址）。
     */
    @Volatile
    var activeHost: String? = null
        private set

    /** 连通地址的解析结果（视频/音频端口复用同一 InetAddress，避免二次解析失败）。 */
    @Volatile
    private var activeAddress: InetAddress? = null

    /**
     * 计时服务（初始 SETUP 通告端口；车机 NTP ping 它同步媒体时钟）。
     * 懒启动、跨重试常驻（close() 不停它——UDP socket 无会话状态）。
     */
    private val timingServer = TimingServer(log, socketLease)

    /** pair-verify 之后启用：所有后续 RTSP 报文整体加密封装。 */
    private var cipher: ControlCipher? = null

    /** 握手阶段缓存的 /info（音频协商用：audioType/格式/延迟按车机声明选）。 */
    @Volatile
    private var negotiatedInfo: Map<*, *>? = null

    /**
     * C3-2：最近一个协议边界冻结的不可变策略快照。
     *
     * protocol facts 只在 [PolicyFreezeBoundary] 事件发生时变化；这里在构造（初始端点快照）、[updateEndpoint]
     * （已核验端点更新）和 `/info` 解析后各解析一次。消费者读该快照，不再在每次读取时隐式重算。
     */
    @Volatile
    private var frozenPolicy: FrozenPolicy? = null

    private val policyFreezeLock = Any()

    init {
        freezeCompatibilityPolicy(PolicyFreezeBoundary.INITIAL_ENDPOINT, "构造时的初始端点快照")
    }

    // ---- 对外流程 ----

    /** pair-setup 是否被 403 拒绝（真车特征）；主控据此决定是否使用 BT 退役 hack。 */
    @Volatile
    var pairSetupRejected: Boolean = false
        private set

    /**
     * 配对期间出现 403，或已保存的配对无法安全恢复。两种情况均禁止断蓝牙重试和明文降级。
     *
     * 真机抓包定谳（2026-10-21 奥迪 MMI 3315_5GHz sysdiagnose）：真 iPhone 首次
     * 连接在 pair-verify 通过后被车机 403 拒（MFi 认证段），车机 **18~20s 自行重发
     * ctrl 邀请、第二次即成**，全程不断蓝牙。所以任何 403 都意味着「iAP2 信任已
     * 建立的车机在等自己的状态机就绪」——此时断 BT 或降级明文会话都是反向操作，
     * 正确姿势是窗口内保持原流程重试（主控按本标志避开两条歧路）。
     */
    @Volatile
    var pairingForbidden: Boolean = false
        private set

    /** 本轮是否真正开始过配对（TCP 连上过接收端）。DiPlay 断链 hack 的启用条件。 */
    @Volatile
    var attemptedPairing: Boolean = false
        private set

    /**
     * 接收端**根本不支持** HomeKit 配对（/pair-setup 回 404/405/501 或 455）。
     *
     * 这类是 pre-HomeKit 老车机（CarPlay 210.81 时代，catplay 的接收端分类 1）：
     * 它们只接受 `et=NONE` 明文会话 + AES-CTR 屏幕流。继续在配对窗口里重试
     * 120 秒毫无意义——实测用户看到的就是「一直连不上」（2026-10-19 奥迪 4xxx）。
     */
    @Volatile
    var pairingUnsupported: Boolean = false
        private set

    /**
     * 车机在配对应答里给出**确定性**拒绝（TLV Error = MaxPeers / MaxTries，或已保存的信任与重新注册
     * 都被 Authentication 拒绝）。非 null 时配对窗口已提前结束：重试只会拿到同一个码。
     */
    @Volatile
    internal var pairingRejection: PairingRejectedException? = null
        private set

    /** 控制通道是否已加密（pair-verify 完成）。false = 明文会话（老车机 / 未配对）。 */
    val controlEncrypted: Boolean get() = cipher != null

    private data class LivenessLogKey(
        val overallState: AirPlayLivenessMonitor.State = AirPlayLivenessMonitor.State.IDLE,
        val dominantChannel: AirPlayLivenessMonitor.Channel? = null,
        val stalledNotificationCount: Int = 0,
        val confirmedDisconnectReason: String? = null,
        val stopping: Boolean = false,
    ) {
        companion object {
            fun from(snap: AirPlayLivenessMonitor.Snapshot): LivenessLogKey =
                LivenessLogKey(
                    overallState = snap.overallState,
                    dominantChannel = snap.dominantChannel,
                    stalledNotificationCount = snap.stalledNotificationCount,
                    confirmedDisconnectReason = snap.confirmedDisconnectReason,
                    stopping = snap.stopping && !snap.confirmedDisconnected,
                )
        }
    }

    @Volatile
    private var livenessMonitor = AirPlayLivenessMonitor(udpKeepAliveIntervalMs = KEEPALIVE_INTERVAL_MS)

    @Volatile
    private var livenessSampleIntervalMs: Long = 1_000L
    private val livenessLogLock = Any()
    private var lastLoggedLivenessKey = LivenessLogKey()

    fun livenessSnapshot(): AirPlayLivenessMonitor.Snapshot = livenessMonitor.snapshot()

    internal fun configureLivenessForTest(
        nowMillis: () -> Long,
        sampleIntervalMs: Long = 1_000L,
        udpKeepAliveIntervalMs: Long = KEEPALIVE_INTERVAL_MS,
    ) {
        synchronized(this) {
            livenessMonitor = AirPlayLivenessMonitor(nowMillis = nowMillis, udpKeepAliveIntervalMs = udpKeepAliveIntervalMs)
            livenessSampleIntervalMs = sampleIntervalMs.coerceAtLeast(1L)
            synchronized(livenessLogLock) {
                lastLoggedLivenessKey = LivenessLogKey()
            }
        }
    }

    fun recordMediaStreamActive(
        expectedEpoch: Long? = null,
        clearSuspended: Boolean = true,
    ) {
        val recorded =
            synchronized(this) {
                val epochMatch = expectedEpoch == null || expectedEpoch == connectionEpoch
                if (!epochMatch || sessionStopping || socket?.isClosed != false) {
                    false
                } else {
                    livenessMonitor.recordMediaStreamActive(clearSuspended = clearSuspended)
                    true
                }
            }
        if (recorded) logLivenessTransitionIfChanged()
    }

    fun recordMediaStreamSuspended(
        suspended: Boolean,
        expectedEpoch: Long? = null,
    ) {
        val recorded =
            synchronized(this) {
                val epochMatch = expectedEpoch == null || expectedEpoch == connectionEpoch
                if (!epochMatch || sessionStopping || socket?.isClosed != false) {
                    false
                } else {
                    livenessMonitor.recordMediaStreamSuspended(suspended)
                    true
                }
            }
        if (recorded) logLivenessTransitionIfChanged()
    }

    fun recordMediaStreamDisconnected(
        reason: String = "media_closed",
        expectedEpoch: Long? = null,
    ) {
        val recorded =
            synchronized(this) {
                val epochMatch = expectedEpoch == null || expectedEpoch == connectionEpoch
                if (!epochMatch || sessionStopping || socket?.isClosed != false) {
                    false
                } else {
                    livenessMonitor.recordMediaStreamDisconnected(reason)
                    true
                }
            }
        if (recorded) logLivenessTransitionIfChanged()
    }

    private fun logLivenessTransitionIfChanged() {
        val line =
            synchronized(livenessLogLock) {
                val snap = livenessMonitor.snapshot()
                val key = LivenessLogKey.from(snap)
                if (key == lastLoggedLivenessKey) {
                    null
                } else {
                    lastLoggedLivenessKey = key
                    "AIRPLAY-LIVENESS: ${snap.describe()}"
                }
            }
        if (line != null) log(line)
    }

    private fun startLivenessSampler(epoch: Long) {
        val thread =
            Thread({
                try {
                    while (true) {
                        val active =
                            synchronized(this) {
                                connectionEpoch == epoch && socket?.isClosed == false
                            }
                        if (!active) break
                        logLivenessTransitionIfChanged()
                        Thread.sleep(livenessSampleIntervalMs)
                    }
                } catch (_: InterruptedException) {
                } finally {
                    synchronized(this) {
                        if (livenessSamplerThread === Thread.currentThread()) livenessSamplerThread = null
                    }
                }
            }, "airplay-liveness").apply {
                isDaemon = true
            }
        val started =
            synchronized(this) {
                if (connectionEpoch != epoch || socket?.isClosed != false) {
                    false
                } else {
                    livenessSamplerThread?.interrupt()
                    livenessSamplerThread = thread
                    true
                }
            }
        if (started) thread.start()
    }

    /**
     * 跳过 HomeKit 配对，直接走 `et=NONE` 明文会话（pre-HomeKit 老车机）。
     *
     * 依据是 `_airplay._tcp` TXT features 未声明 bit38 HK_PAIRING_AND_ENCRYPT
     * （catplay 的接收端分类 1：「pre-HomeKit: has no /pair-setup and no
     * HK_PAIRING_AND_ENCRYPT Bonjour flag (v210 era +/-)」）。
     * 不试 pair-setup 可以省掉注定失败的请求；若 TXT 判断有误，配对仍会在
     * SETUP 被拒后由调用方回退（不会比旧行为更差）。
     */
    fun skipPairing(reason: String) {
        pairedControl = null
        pairingUnsupported = true
        log("AIRPLAY: 跳过 HomeKit 配对（$reason）——使用 et=NONE 明文会话 + AES-CTR 屏幕流")
    }

    /** 重新建立控制通道（配对失败/跳过配对后，SETUP 之前必须有一次新连接）。 */
    fun reconnect(timeoutMillis: Int = 5_000): Boolean = ensureConnected(timeoutMillis)

    /**
     * 明文 SETUP 被拒后的「加密升级」重试（catplay `handle_setup_result` 同义）：
     * 先按 pre-HomeKit 车机走 `et=NONE`，若 SETUP 被拒且此前没试过配对，
     * 就补做一次 pair-setup/pair-verify 再 SETUP。TXT features 判断错误时不至于直接失败。
     */
    fun retryWithPairing(windowMillis: Long = 30_000): PairVerifyClient.ControlKeys? {
        if (cancelled || socketLease?.isClosed() == true) return null
        if (!closeUnlessTeardown()) return null
        if (cancelled || socketLease?.isClosed() == true) return null
        pairingUnsupported = false
        log("AIRPLAY: 明文 SETUP 未通过——尝试加密升级（补做 HomeKit 配对）")
        return runPairing(windowMillis)
    }

    /**
     * 配对：先试 pair-setup（注册长期公钥）→ pair-verify（派生控制密钥）；
     * 若 pair-setup 被 **403** 拒绝（真车 Audi MIB3 实测：iAP2 阶段已完成 MFi 信任，
     * 不接受匿名 SRP 配对窗口），则改走「已配对设备快路径」直接 pair-verify。
     * 每次重试都换全新 TCP 连接（部分接收端按连接维护状态机）。
     *
     * 不预热 /info：真车实测（2026-10-11）车机对未配对连接上的 /info 应答 455
     * 且此后同连接上的 pair-setup 被 403；Apple 客户端与 catplay 均直接进配对。
     * 配对请求头按 catplay PairingHelperTx 逐字对齐（X-Apple-HKP / X-Apple-PD）。
     */

    /** 取消标志（会话退役时置位）：配对重试循环立即退出，不再跑满等待窗口。 */
    @Volatile
    var cancelled: Boolean = false

    /** 配对重试循环是否仍在跑（主控据此判断「晚到端点」应热更新还是忽略）。 */
    @Volatile
    var pairingInProgress: Boolean = false
        private set

    /** 当前端点（主控合并晚到端点时用作兜底，避免 0x4301 不带 IP 时把可用地址抹掉）。 */
    val currentEndpoint: Iap2SenderSession.CarPlayEndpoint get() = endpoint

    @Volatile
    private var recordAccepted = false

    @Volatile
    internal var recordedSession: RecordedSession? = null
        private set

    @Volatile
    private var sessionSetupAccepted = false

    @Volatile
    private var screenStreamUuid: String? = null

    @Volatile
    private var networkIapAuthenticated = false

    @Volatile
    private var activeControllerPairingId: String? = null

    @Volatile
    private var activeReceiverIdentity: PairSetupClient.ReceiverIdentity? = null

    @Volatile
    private var pairedControl: Any? = null

    @Volatile
    private var connectionEpoch = 0L

    /** 只在停止本轮或关闭连接时置位；下一条新连接建立后恢复。 */
    @Volatile
    var sessionStopping = false
        private set

    /** 本轮唯一的 RECORD 结果，包括应答未知的失败；close 时唤醒所有等待者。 */
    private var recordAttempt: CompletableFuture<Boolean>? = null
    private var feedbackThread: Thread? = null
    private var keepAliveThread: Thread? = null
    private var livenessSamplerThread: Thread? = null

    @Volatile
    private var closingConnections = 0

    /** RECORD 和网络 iAP 认证均完成，软件接收端才可在首帧前释放蓝牙。 */
    val networkHandoffReady: Boolean get() = recordAccepted && networkIapAuthenticated

    /** 初始 SETUP 请求已经成功写出（不等待响应）：GS3 可在此刻开始网络交接。 */
    private val initialSetupWritten = AtomicBoolean(false)

    /**
     * GS3 的 SETUP 交接窗口：控制 TCP 仍存活、尚未开始有序停止，且初始 SETUP 已成功写出。
     * 响应可能在车机关闭蓝牙之后才到，因此不能依赖 `sessionSetupAccepted`。
     */
    val setupHandoffStarted: Boolean
        get() =
            initialSetupWritten.get() &&
                !sessionStopping &&
                !controlChannelClosed &&
                socket?.isClosed == false

    /** 本连接已请求车机关蓝牙（[releaseReceiverBluetooth]），随后的蓝牙断开属预期。 */
    @Volatile
    var bluetoothReleaseRequested = false
        private set

    /** 会话已激活且控制通道仍在：只有这时 [stopLikeIphone] 的 TEARDOWN 才有对象。 */
    val sessionActive: Boolean get() = recordAccepted && socket?.isClosed == false

    /**
     * Existing dynamic policy entry, kept for out-of-scope consumers and as the C3-2 rollback/comparison path.
     * Protocol consumers in this client read [stagedReceiverCompatibility] instead.
     */
    fun receiverCompatibility(preset: VehiclePreset = VehiclePresetRuntime.current): ReceiverCompatibility.Policy =
        resolvedCompatibility(preset).legacyPolicy

    /** Read-only C3-1 comparison at the latest facts currently available to this AirPlay client. */
    internal fun resolvedCompatibility(preset: VehiclePreset = VehiclePresetRuntime.current): ResolvedPolicy =
        CompatibilityResolver.resolve(compatibilityInputs(preset, negotiatedInfo))

    /** C3-2: the immutable snapshot frozen at the last explicit protocol boundary. */
    internal fun frozenCompatibility(preset: VehiclePreset = VehiclePresetRuntime.current): FrozenPolicy {
        val settings =
            PolicySettings(
                preset = preset,
                cheryDisableBluetooth = CompatibilityPrefs.cheryDisableBluetoothRuntime,
                transcodeOnGeometryMismatch = CompatibilityPrefs.transcodeOnGeometryMismatchRuntime,
            )
        frozenPolicy?.let { current -> if (current.inputs.policySettings() == settings) return current }
        return synchronized(policyFreezeLock) {
            val current = frozenPolicy
            val snapshot =
                if (current == null) {
                    CompatibilityResolver.freeze(
                        compatibilityInputs(preset, negotiatedInfo),
                        PolicyFreezeBoundary.INITIAL_ENDPOINT,
                        "首次读取回退到初始端点快照",
                    )
                } else {
                    // A user-settings change re-resolves from the retained protocol facts; it never re-reads a
                    // newer endpoint or /info without the matching boundary.
                    current.withSettings(settings)
                }
            frozenPolicy = snapshot
            snapshot
        }
    }

    /** Resolved policy used by protocol consumers; frozen at the last boundary. */
    internal fun stagedCompatibility(preset: VehiclePreset = VehiclePresetRuntime.current): ResolvedPolicy =
        frozenCompatibility(preset).resolved

    /** Legacy [ReceiverCompatibility.Policy] view of [stagedCompatibility]. */
    internal fun stagedReceiverCompatibility(preset: VehiclePreset = VehiclePresetRuntime.current): ReceiverCompatibility.Policy =
        stagedCompatibility(preset).legacyPolicy

    /** Test/diagnostic view of the snapshot published during construction or by the latest protocol boundary. */
    internal fun frozenCompatibilitySnapshot(): FrozenPolicy = frozenPolicy ?: error("frozen policy is published during construction")

    /**
     * Resolve a protocol boundary while holding [policyFreezeLock].
     *
     * The caller must already hold the lock. `negotiatedInfo` is read here, not at the call site, so an
     * endpoint-update freeze and an `/info` publication cannot interleave into a snapshot that drops `/info` facts.
     */
    private fun freezeLocked(
        boundary: PolicyFreezeBoundary,
        reason: String,
    ): FrozenPolicy =
        CompatibilityResolver
            .freeze(
                compatibilityInputs(VehiclePresetRuntime.current, negotiatedInfo),
                boundary,
                reason,
            ).also { frozenPolicy = it }

    private fun freezeCompatibilityPolicy(
        boundary: PolicyFreezeBoundary,
        reason: String,
    ): FrozenPolicy = synchronized(policyFreezeLock) { freezeLocked(boundary, reason) }

    /**
     * Publish parsed `/info` and its frozen snapshot atomically.
     *
     * `negotiatedInfo` and `frozenPolicy` change in one critical section. A concurrent verified-endpoint freeze either
     * observes the published map or runs before it; in both orders the final snapshot contains the `/info` facts.
     */
    internal fun publishNegotiatedInfo(info: Map<*, *>): FrozenPolicy =
        synchronized(policyFreezeLock) {
            negotiatedInfo = info
            freezeLocked(PolicyFreezeBoundary.AIRPLAY_INFO, "AirPlay /info")
        }

    /** Publish a verified endpoint and its frozen snapshot atomically under the same lock as [negotiatedInfo]. */
    private fun publishVerifiedEndpoint(
        next: Iap2SenderSession.CarPlayEndpoint,
        reason: String,
        replaced: Boolean = false,
    ): FrozenPolicy =
        synchronized(policyFreezeLock) {
            if (replaced) {
                negotiatedInfo = null
                negotiatedInfoRequest = InfoRequest.GET_EMPTY_PLIST
            }
            endpoint = next
            freezeLocked(PolicyFreezeBoundary.VERIFIED_ENDPOINT_UPDATE, reason)
        }

    /**
     * Merge Bluetooth, discovered endpoint and `/info` facts in their existing precedence.
     *
     * [info] is read under [policyFreezeLock] by the boundary callers, so the snapshot cannot pair a newer cached
     * `/info` with stale endpoint facts or vice versa.
     */
    private fun compatibilityInputs(
        preset: VehiclePreset,
        info: Map<*, *>?,
    ): CompatibilityInputs {
        val current = endpoint
        val formats =
            (info?.get("audioFormats") as? List<*>)
                .orEmpty()
                .mapNotNull { it as? Map<*, *> }
                .map { "${it["type"]}|${it["audioType"]}|${it["audioOutputFormats"]}" }
                .sorted()
                .joinToString(";")
        val infoFeatures =
            when (val value = info?.get("features")) {
                is Number -> value.toLong()
                is String ->
                    com.mcarplay.app.net.AirPlayFeatures
                        .parse(value)
                else -> null
            }
        val infoSignals =
            info?.let {
                ReceiverProfile.Signals(
                    model = it["model"] as? String,
                    manufacturer = it["manufacturer"] as? String,
                    firmwareVersion = it["firmwareRevision"] as? String,
                    features = infoFeatures,
                    srcvers = it["sourceVersion"] as? String,
                )
            }
        return CompatibilityInputs.fromSources(
            bluetooth = current.receiverSignals,
            endpointFeatures = current.advertisedFeatures,
            endpointSourceVersion = current.sourceVersion,
            airPlayInfo = infoSignals,
            mediaCapabilities = formats,
            receiverInstance = current.publicKey ?: current.deviceIdentifier,
            receiverObservation = current.observation,
            stage = if (info == null) CompatibilityStage.ENDPOINT_DISCOVERY else CompatibilityStage.AIRPLAY_INFO,
            preset = preset,
            cheryDisableBluetooth = CompatibilityPrefs.cheryDisableBluetoothRuntime,
            transcodeOnGeometryMismatch = CompatibilityPrefs.transcodeOnGeometryMismatchRuntime,
        )
    }

    /**
     * 热更新接收端端点（0x4301 晚到 / 配对期间 mDNS 新结果）。
     * 地址或端口变化时关闭当前 TCP，让配对循环下一轮按新地址重连。
     *
     * @return true = 端点确有变化（已切换）；false = 与当前一致，未做任何事
     */
    fun updateEndpoint(
        newEndpoint: Iap2SenderSession.CarPlayEndpoint,
        reason: String,
    ): Boolean {
        val old = endpoint
        val next =
            newEndpoint.copy(
                observation = newEndpoint.observation ?: old.observation,
                advertisedFeatures = newEndpoint.advertisedFeatures ?: old.advertisedFeatures,
                sourceVersion = newEndpoint.sourceVersion ?: old.sourceVersion,
                peerAddress = newEndpoint.peerAddress ?: old.peerAddress,
                deviceIdentifierSource =
                    if (newEndpoint.deviceIdentifier != null) newEndpoint.deviceIdentifierSource else old.deviceIdentifierSource,
                receiverSignals =
                    if (newEndpoint.receiverSignals == ReceiverProfile.Signals()) old.receiverSignals else newEndpoint.receiverSignals,
            )
        val unchanged =
            old.ipAddresses == next.ipAddresses &&
                old.airPlayPort == next.airPlayPort &&
                old.publicKey == next.publicKey &&
                old.deviceIdentifier == next.deviceIdentifier
        if (old == next) return false
        // C3-2 boundary: verified endpoint facts (late 0x4301 / mDNS refresh) may change pairing and handoff policy.
        // The endpoint and its snapshot are published under the policy lock, so a concurrent /info publication cannot
        // be overwritten by a snapshot built from the pre-/info cache.
        if (unchanged) {
            synchronized(this) {
                if (endpoint !== old) return false
                publishVerifiedEndpoint(next, reason)
            }
        } else {
            val changed =
                closeConnection(protectTeardown = true, expectedEndpoint = old) {
                    endpointGeneration++
                    publishVerifiedEndpoint(next, reason, replaced = true)
                }
            if (!changed) return false
        }
        capabilityDigest?.let { ReceiverDetectionRuntime.capabilities(next.observation, it, negotiatedInfoRequest) }
        if (unchanged) {
            log(ReceiverCompatibility.describe(stagedReceiverCompatibility()))
            return true
        }
        log(
            "AIRPLAY: 端点更新（$reason）" +
                "${old.ipAddresses.firstOrNull()}:${old.airPlayPort} → " +
                "${newEndpoint.ipAddresses.firstOrNull()}:${newEndpoint.airPlayPort}" +
                "（配对循环下一轮使用新地址）",
        )
        return true
    }

    fun runPairing(
        windowMillis: Long = PAIRING_WINDOW_MILLIS,
        retry: Boolean = true,
    ): PairVerifyClient.ControlKeys? = runPairing(windowMillis, retry, System::currentTimeMillis, Thread::sleep)

    internal fun runPairing(
        windowMillis: Long,
        retry: Boolean,
        nowMillis: () -> Long,
        sleep: (Long) -> Unit,
    ): PairVerifyClient.ControlKeys? {
        pairingInProgress = true
        try {
            return runPairingLoop(windowMillis, retry, nowMillis, sleep)
        } finally {
            pairingInProgress = false
        }
    }

    private fun runPairingLoop(
        windowMillis: Long,
        retry: Boolean,
        nowMillis: () -> Long,
        sleep: (Long) -> Unit,
    ): PairVerifyClient.ControlKeys? {
        val identity = loadOrCreateIdentity()
        val pairings = ReceiverPairingStore(context)
        log("AIRPLAY: 控制器身份 pairingId=${identity.pairingId}")
        // 车机 AirPlay 窗口是「用户点车机上的手机图标 / 收到 ctrl 邀请后才开」的
        // （Audi 实测：端口从 Connection refused 变为开放）。因此重试采用时限制：
        // 默认 120s 内每 2s 试一次——用户在车机上点一下的等待不会被提前放弃。
        val deadline = nowMillis() + windowMillis
        var attempt = 0
        var pairingEpoch = connectionEpoch
        pairingRejection = null
        while (nowMillis() < deadline && !cancelled && socketLease?.isClosed() != true) {
            attempt++
            // 每轮重试前吸收一次 mDNS 新结果：网关兜底地址连不通时，车机的
            // _airplay._tcp 可能已经在后台发现到，及时换过去比空转 120s 强。
            endpointRefresher?.invoke(endpoint)?.let { refreshed ->
                updateEndpoint(refreshed, "配对期间 mDNS 刷新")
            }
            if (cancelled) break
            // 低频钩子：主控据此重新公告 ctrl mDNS（车机 Bonjour 可能漏掉首次公告）
            if (attempt == 1 || attempt % RETRY_TICK_ATTEMPTS == 0) {
                runCatching { retryTick?.invoke(attempt) }
            }
            if (cancelled) break
            synchronized(this) {
                if (socket == null) pairingEpoch = connectionEpoch
            }
            if (!closeConnection(protectTeardown = true, expectedEpoch = pairingEpoch)) return null
            pairingEpoch++
            if (!ensureConnected(2_000, pairingEpoch)) {
                if (pairingEpoch != connectionEpoch) {
                    if (!retry || socket != null) break
                    pairingEpoch = connectionEpoch
                }
                if (!retry) break
                if (attempt == 1 || attempt % 5 == 0) {
                    log("AIRPLAY: 车机 AirPlay 端口未开（等待你点车机上的手机图标 / 车机发 ctrl 邀请）…第 $attempt 次重试")
                }
                sleep(2_000)
                continue
            }
            val pairingGeneration: Int
            val pairingEndpoint: Iap2SenderSession.CarPlayEndpoint
            var pairingSocket: Socket
            synchronized(this) {
                if (!isSessionAlive(pairingEpoch) || teardownOwnsChannels || controlEndpointGeneration != endpointGeneration) return null
                pairingSocket = socket ?: return null
                pairedControl = null
                attemptedPairing = true
                pairingGeneration = endpointGeneration
                pairingEndpoint = endpoint
            }

            fun current(): Boolean = ownsControl(pairingSocket, pairingEpoch, pairingGeneration)

            val remembered = pairings.load(pairingEndpoint, identity.pairingId)
            if (!current()) return null
            try {
                val transport =
                    TlvTransport { path, body ->
                        if (!current()) throw IOException("pairing: 接收端控制连接已更替")
                        postPairing(path, body, pairingEpoch, pairingSocket)
                    }
                val handshake =
                    PairingHandshake(
                        identity = identity,
                        transport = { transport },
                        reconnect = {
                            if (pairingGeneration != endpointGeneration) throw IOException("pairing: 接收端端点已更替")
                            if (!closeConnection(protectTeardown = true, expectedEpoch = pairingEpoch)) {
                                throw IOException("pairing: 接收端控制连接已更替")
                            }
                            pairingEpoch++
                            if (!ensureConnected(2_000, pairingEpoch)) throw IOException("pairing: 重新连接控制通道失败")
                            synchronized(this) {
                                pairingSocket = socket ?: throw IOException("pairing: 接收端控制连接已更替")
                                if (!current()) throw IOException("pairing: 接收端端点已更替")
                            }
                        },
                        log = log,
                        onSetupForbidden = {
                            pairSetupRejected = true
                            pairingForbidden = true
                        },
                        onSavedPairingIssue = { reason ->
                            runCatching { onSavedPairingIssue?.invoke("PAIRING:HOMEKIT_PAIRING($reason)") }
                        },
                        onSetupComplete = {
                            if (current()) milestone(ConnectionMilestone.PAIR_SETUP)
                            if (!current()) throw IOException("pairing: 接收端控制连接已更替")
                        },
                        retry = retry,
                    )
                val result = handshake.run(remembered, pairingEndpoint.publicKey?.let(::hexToBytes))
                if (cancelled) return null
                val reusedTrust = remembered != null && result.receiver === remembered
                if (!current()) {
                    val error = IOException("pairing: 接收端控制连接已更替")
                    if (remembered != null && !reusedTrust) throw SavedPairingRecoveryException(error)
                    throw error
                }
                if (!reusedTrust) result.receiver?.let { pairings.save(pairingEndpoint, identity.pairingId, it) }
                val keys = result.keys
                val encryption = ControlCipher(keys.phoneReadKey, keys.phoneWriteKey)
                synchronized(this) {
                    if (!current()) return null
                    activeControllerPairingId = identity.pairingId
                    activeReceiverIdentity = result.receiver ?: remembered
                    keys.controlIdentity = controlIdentity
                    pairedControl = controlIdentity
                    cipher = encryption
                }
                log("AIRPLAY: 控制通道加密已启用")
                if (!current()) return null
                milestone(ConnectionMilestone.PAIR_VERIFY, "savedTrust=$reusedTrust")
                return keys.takeIf { current() }
            } catch (error: IOException) {
                if (cancelled) {
                    closeConnection(protectTeardown = true, expectedEpoch = pairingEpoch)
                    return null
                }
                if (pairingEpoch != connectionEpoch && socket != null) return null
                val message = error.message.orEmpty()
                val recoveryFailure = error as? SavedPairingRecoveryException
                // verify/认证段的 403 与 pair-setup 403 同源（车机信任已建立），
                // 见 pairingForbidden 注释：标记后主控不再断 BT / 不降级明文
                if (recoveryFailure != null || message.contains("403")) pairingForbidden = true
                log("AIRPLAY: 配对第 $attempt 次尝试失败 - $message")
                val rejection = (recoveryFailure?.cause ?: error) as? PairingRejectedException
                if (rejection != null && pairingRejectionAction(rejection, recoveryFailure != null) == PairingRejectionAction.STOP) {
                    pairingRejection = rejection
                    log("AIRPLAY: ⚠ 车机确定性拒绝配对（${rejection.message}），停止重试——${pairingRejectionHint(rejection.code)}")
                }
                if (recoveryFailure != null || pairingRejection != null) {
                    closeConnection(protectTeardown = true, expectedEpoch = pairingEpoch)
                    if (recoveryFailure?.receiverKeyRejected == true && remembered != null && pairingGeneration == endpointGeneration) {
                        runCatching {
                            onSavedPairingResetAvailable?.invoke {
                                pairings.forgetIfUnchanged(pairingEndpoint, identity.pairingId, remembered)
                            }
                        }
                    }
                    return null
                }
                if (!iphonePairingTypeFailed && stagedReceiverCompatibility().iphoneAuthSequence) {
                    iphonePairingTypeFailed = true
                    log("AIRPLAY: X-Apple-HKP: 0 下配对失败——后续尝试回退为 2")
                }
                if (PAIRING_UNSUPPORTED_STATUS.any { message.contains(it) }) {
                    pairingUnsupported = true
                    log("AIRPLAY: 接收端不提供 HomeKit 配对通道——停止重试，转明文会话（et=NONE）")
                    closeConnection(protectTeardown = true, expectedEpoch = pairingEpoch)
                    return null
                }
                // 403 退避（真机抓包：车机首连被拒后需 18~20s 才进入可接受状态，
                // 期间高频重试除徒增车机负载外可能一直重置其就绪状态机）；
                // 其余失败维持快速轮询等端口开放
                if (!retry) break
                sleep(pairingRetryDelayMs(error))
            }
        }
        closeConnection(protectTeardown = true, expectedEpoch = pairingEpoch)
        log(if (cancelled) "AIRPLAY: 配对已取消" else "AIRPLAY: 配对窗口结束（接收端连接或认证未完成）")
        return null
    }

    /** iPhone 序列下 HKP 0 配对失败过：本客户端后续配对回退为 2（Apple 客户端/catplay 的常用值）。 */
    @Volatile
    private var iphonePairingTypeFailed = false

    private fun pairingTypeHeader(): String = if (!iphonePairingTypeFailed && stagedReceiverCompatibility().iphoneAuthSequence) "0" else "2"

    /**
     * iPhone 同款会话内 MFi 认证（`POST /auth-setup`，MFi-SAP）：请求体为版本 0x01 + 本端 X25519 公钥，
     * 应答为车机 X25519 公钥 + 证书长度/证书 + 签名长度/签名。只记录应答结构、不校验证书，失败或超时不影响会话。
     * 车机签名要读 MFi 芯片（iPhone 实测约 0.4 s；芯片偶发挂起时更久），故单独给 [AUTH_SETUP_TIMEOUT_MILLIS]。
     */
    private fun runAuthSetup(
        epoch: Long,
        control: Socket,
    ) {
        if (cipher == null) {
            log("AIRPLAY: 未加密会话——跳过 auth-setup")
            return
        }
        val startedAt = SystemClock.uptimeMillis()
        try {
            val body = byteArrayOf(0x01) + AirPlayCrypto.x25519Generate().publicKey
            val (statusLine, response) =
                request(
                    "POST",
                    "/auth-setup",
                    body,
                    timeoutMillis = AUTH_SETUP_TIMEOUT_MILLIS,
                    expectedEpoch = epoch,
                    expectedControl = control,
                )
            val elapsed = SystemClock.uptimeMillis() - startedAt
            log("AIRPLAY: auth-setup [$statusLine] ${response.size}B ${elapsed}ms ${describeAuthSetupResponse(response)}")
            if (statusLine.contains(" 200")) milestone(ConnectionMilestone.AUTH_SETUP, "elapsedMs=$elapsed")
        } catch (error: IOException) {
            log("AIRPLAY: auth-setup 失败（${SystemClock.uptimeMillis() - startedAt}ms）- ${error.message}——继续 SETUP")
        }
    }

    /** iPhone 同款客户端头（策略 [ReceiverCompatibility.Policy.sendAppleClientHeaders]）；不需要时为空。 */
    private fun appleClientHeadersMap(): Map<String, String> =
        if (stagedReceiverCompatibility().sendAppleClientHeaders) {
            linkedMapOf(
                "X-Apple-Client-Name" to SENDER_CLIENT_NAME,
                "X-Apple-ProtocolVersion" to "1",
            )
        } else {
            emptyMap()
        }

    private fun appleClientHeaders(): String = appleClientHeadersMap().entries.joinToString("") { "${it.key}: ${it.value}\r\n" }

    /** 拉取并解析 /info（注意：接收端在活跃会话期间可能不应答）。 */
    fun fetchInfo(timeoutMillis: Int = 5_000): Map<*, *>? {
        if (!ensureConnected()) return null
        return try {
            val (statusLine, body) = requestInfo(timeoutMillis)
            log("AIRPLAY: ✓ /info [$statusLine] body=${body.size} 字节")
            if (body.isEmpty()) return null
            val root = BinaryPlist.parse(body)
            if (root is Map<*, *>) {
                logInfoSummary(root)
                root
            } else {
                null
            }
        } catch (error: IOException) {
            log("AIRPLAY: /info 失败 - ${error.message}")
            null
        }
    }

    /**
     * KeepAlive UDP 心跳（对照 catplay KeepAliveClient）：向车机 keepAlivePort 发 4 字节
     * 随机 UDP；协议无应答。**缺失时车机 10s 看门狗拆整轮会话**。
     *
     * 间隔取 **2s** 而不是 catplay 的 10s：10s 与车机看门狗等长，`Thread.sleep` 的
     * 毫秒级抖动会让每次心跳都晚到 deadline 之后 1ms（2026-10-19 奥迪 3315 两轮实测：
     * ping #2 距 #1 恰好 10.001s，随后 213~247ms 内整轮被 reset，RECORD 后 10.2s）。
     * 2s 在 10s 看门狗窗口内提供多次发送机会，也短于旧版 5s，降低 sleep 抖动与单次
     * UDP 丢包叠加到边界的概率；catplay 的 10s 只适用于它自家接收端。
     */
    fun startKeepAlive(
        host: String,
        port: Int,
    ) {
        if (port <= 0) return
        val epoch = synchronized(this) { if (sessionStopping || socket?.isClosed != false) return else connectionEpoch }
        val thread =
            Thread({
                var udp: java.net.DatagramSocket? = null
                try {
                    udp = socketLease?.udp() ?: java.net.DatagramSocket()
                    val address = java.net.InetAddress.getByName(host)
                    var sent = 0
                    var lastSentAt = 0L
                    while (isSessionAlive(epoch) && udp?.isClosed == false) {
                        val now = SystemClock.uptimeMillis()
                        val gap = if (lastSentAt == 0L) 0L else now - lastSentAt
                        lastSentAt = now
                        val payload = ByteArray(4).also(java.security.SecureRandom()::nextBytes)
                        udp.send(java.net.DatagramPacket(payload, payload.size, address, port))
                        val sentRecorded =
                            synchronized(this) {
                                if (isSessionAlive(epoch)) {
                                    livenessMonitor.recordUdpKeepAliveSent()
                                    true
                                } else {
                                    false
                                }
                            }
                        if (sentRecorded) logLivenessTransitionIfChanged()
                        sent++
                        if (sent <= 3 || sent % 60 == 0) {
                            log("AIRPLAY: keepAlive ping #$sent → $host:$port（间隔 ${gap}ms）")
                        }
                        Thread.sleep(KEEPALIVE_INTERVAL_MS)
                    }
                } catch (_: InterruptedException) {
                } catch (error: IOException) {
                    // 租约 teardown 主动关闭本地 UDP Socket 不是链路错误；影子实验不应产生伪 liveness 故障。
                    if (!(socketLease != null && udp?.isClosed == true)) {
                        val errorRecorded =
                            synchronized(this) {
                                if (connectionEpoch == epoch && !sessionStopping) {
                                    livenessMonitor.recordUdpKeepAliveError(error.message)
                                    true
                                } else {
                                    false
                                }
                            }
                        if (errorRecorded) logLivenessTransitionIfChanged()
                        log("AIRPLAY: keepAlive 结束 - ${error.message}")
                    }
                } finally {
                    udp?.close()
                    synchronized(this) {
                        if (keepAliveThread === Thread.currentThread()) keepAliveThread = null
                    }
                }
            }, "airplay-keepalive").apply {
                isDaemon = true
            }
        synchronized(this) {
            if (!isSessionAlive(epoch)) return
            keepAliveThread?.interrupt()
            keepAliveThread = thread
            thread.start()
        }
    }

    /**
     * RTSP /feedback 心跳（对照 catplay FEEDBACK_INTERVAL=1000ms）：每秒 POST 空体
     * /feedback——接收端的活动看门狗。RTSP 事务由 [rtspLock] 串行化。
     */
    fun startFeedbackLoop() {
        val epoch = synchronized(this) { if (sessionStopping || socket?.isClosed != false) return else connectionEpoch }
        val thread =
            Thread({
                var sent = 0
                try {
                    while (isSessionAlive(epoch)) {
                        try {
                            val (status, body) = request("POST", "/feedback", ByteArray(0), expectedEpoch = epoch)
                            val okRecorded =
                                synchronized(this) {
                                    if (isSessionAlive(epoch)) {
                                        livenessMonitor.recordRtspFeedbackOk()
                                        true
                                    } else {
                                        false
                                    }
                                }
                            if (okRecorded) logLivenessTransitionIfChanged()
                            sent++
                            if (sent <= 6 || sent % 30 == 0) {
                                log("AIRPLAY: feedback #$sent [$status]${if (body.isNotEmpty()) " body=${body.size}B" else ""}")
                            }
                            // 前 8 次记录车机播放时钟，区分「车机没收到包」和「收到但不播」。
                            if (body.isNotEmpty() && (sent <= 8 || sent % 30 == 0)) {
                                logFeedbackBody(body)
                            }
                        } catch (error: IOException) {
                            val errorRecorded =
                                synchronized(this) {
                                    if (connectionEpoch == epoch && !sessionStopping) {
                                        livenessMonitor.recordRtspFeedbackError(error.message)
                                        true
                                    } else {
                                        false
                                    }
                                }
                            if (errorRecorded) logLivenessTransitionIfChanged()
                            break
                        }
                        try {
                            Thread.sleep(1_000)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                } finally {
                    synchronized(this) {
                        if (feedbackThread === Thread.currentThread()) feedbackThread = null
                    }
                }
            }, "airplay-feedback").apply {
                isDaemon = true
            }
        val started =
            synchronized(this) {
                if (!isSessionAlive(epoch)) {
                    false
                } else {
                    feedbackThread?.interrupt()
                    feedbackThread = thread
                    livenessMonitor.recordRtspFeedbackStarted()
                    thread.start()
                    true
                }
            }
        if (started) logLivenessTransitionIfChanged()
    }

    /** 解析并打印 /feedback 应答（bplist）。字段对照 catplay `StreamFeedback`：
     *  sr / type / streamConnectionID / sampleTime / timestamp / timestampRawNs
     *  （没有包计数——车机回的是自己侧的播放时钟，可据此判断音频流是否被推进）。 */
    private fun logFeedbackBody(body: ByteArray) {
        val root =
            runCatching { BinaryPlist.parse(body) as? Map<*, *> }.getOrNull()
        if (root == null) {
            log("AIRPLAY: feedback body 解析失败（${body.size}B）hex=${body.joinToString("") { "%02x".format(it) }}")
            return
        }
        val streams = root["streams"] as? List<*>
        if (streams == null) {
            log("AIRPLAY: feedback 无 streams 键（keys=${root.keys}）全字段=$root")
            return
        }
        streams.forEachIndexed { index, entry ->
            val stream = entry as? Map<*, *> ?: return@forEachIndexed
            log(
                "AIRPLAY: feedback.stream[$index] type=${stream["type"]} sr=${stream["sr"]} " +
                    "connId=${stream["streamConnectionID"]} sampleTime=${stream["sampleTime"]} " +
                    "ts=${stream["timestamp"]} tsRawNs=${stream["timestampRawNs"]} 全字段=$stream",
            )
        }
    }

    /** 心跳绑定启动时的连接代次；旧线程不能跟随同一客户端的新 socket。 */
    private fun isSessionAlive(epoch: Long): Boolean = !sessionStopping && connectionEpoch == epoch && socket?.isClosed == false

    @Synchronized
    private fun ownsControl(
        control: Socket,
        epoch: Long,
        generation: Int,
    ): Boolean =
        !cancelled &&
            !teardownOwnsChannels &&
            !writesRevoked.get() &&
            socketLease?.isClosed() != true &&
            generation == endpointGeneration &&
            controlEndpointGeneration == generation &&
            socket === control &&
            isSessionAlive(epoch)

    private fun channelExpired(
        epoch: Long,
        control: Socket?,
    ): Boolean {
        val lease = socketLease ?: return false
        return cancelled || lease.isClosed() || socket !== control || !isSessionAlive(epoch)
    }

    internal val connectionGeneration: Long get() = connectionEpoch

    internal fun isConnectionCurrent(generation: Long): Boolean = isSessionAlive(generation)

    @Volatile
    internal var teardownOwnsChannels = false
        private set

    @Volatile
    private var writesRevoked = AtomicBoolean(false)

    internal val controlIdentity: Any get() = writesRevoked

    private class TeardownAttempt(
        private val abort: () -> Unit,
        private val revoked: AtomicBoolean,
        private val record: RecordedSession?,
        private val onConfirmed: () -> Unit,
    ) {
        val result = CompletableFuture<Boolean>()
        private val stallNanos = TimeUnit.MILLISECONDS.toNanos(3_500)
        private val notified = AtomicBoolean()

        @Volatile
        var deadline = System.nanoTime() + stallNanos
            private set

        @Volatile
        var confirmed = false
            private set

        @Volatile
        var screenStopped = true

        val successful: Boolean get() = confirmed && screenStopped

        var worker: Thread? = null

        fun progress() {
            synchronized(revoked) {
                val now = System.nanoTime()
                if (!revoked.get() && now < deadline) deadline = now + stallNanos
            }
        }

        fun confirm() {
            synchronized(revoked) {
                if (revoked.get() || result.isDone) return
                record?.confirmed = true
                confirmed = true
            }
        }

        fun notifyOwner() {
            if (confirmed && notified.compareAndSet(false, true)) runCatching(onConfirmed)
        }

        fun finish() {
            synchronized(revoked) {
                if (!revoked.get()) {
                    result.complete(successful)
                    return
                }
            }
            abortIfPending()
        }

        fun abortIfPending(expiredOnly: Boolean = false) {
            synchronized(revoked) {
                if (result.isDone || (expiredOnly && System.nanoTime() < deadline)) return
                revoked.set(true)
            }
            abort()
            result.complete(successful)
        }
    }

    private var teardownAttempt: TeardownAttempt? = null
    private var unconfirmedClose = false

    private class ClosingChannels(
        val epoch: Long,
        val revoke: () -> Unit,
    )

    private var closingChannels: ClosingChannels? = null

    private fun teardownOnce(
        epoch: Long,
        orderly: Boolean,
        onConfirmed: () -> Unit,
        send: (TeardownAttempt) -> Unit,
    ): Boolean {
        val attempt: TeardownAttempt
        val owner: Boolean
        synchronized(this) {
            if (epoch != connectionEpoch) return false
            val previous = teardownAttempt
            if (!orderly && previous?.result?.isDone == true) return previous.result.getNow(false)
            owner = previous == null
            if (owner) {
                if (!orderly && !sessionSetupAccepted && screenStreamUuid == null) return !unconfirmedClose
                if (writesRevoked.get()) return false
                if (orderly && !sessionActive) return false
                preserveChannelsForTeardown()
            }
            attempt =
                previous ?: TeardownAttempt(captureTeardownAbort(), writesRevoked, recordedSession, onConfirmed).also {
                    teardownAttempt = it
                }
            if (attempt.worker === Thread.currentThread()) return false
        }
        if (owner) {
            val worker =
                Thread({
                    runCatching { send(attempt) }
                    attempt.notifyOwner()
                    attempt.finish()
                }, "airplay-teardown").apply { isDaemon = true }
            synchronized(this) { attempt.worker = worker }
            runCatching { worker.start() }.onFailure { attempt.abortIfPending() }
        }
        try {
            while (true) {
                try {
                    return attempt.result.get((attempt.deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                } catch (_: TimeoutException) {
                    attempt.abortIfPending(expiredOnly = true)
                }
            }
        } catch (_: InterruptedException) {
            if (owner) attempt.abortIfPending()
            Thread.currentThread().interrupt()
            return attempt.result.getNow(false)
        } finally {
            if (!owner && attempt.confirmed && !Thread.currentThread().isInterrupted) {
                runCatching(onConfirmed)
            }
        }
    }

    @Synchronized
    internal fun captureTeardownAbort(epoch: Long = connectionEpoch): () -> Unit {
        closingChannels?.let { if (it.epoch == epoch || epoch == connectionEpoch) return it.revoke }
        if (epoch != connectionEpoch) return {}
        val control = socket
        val events = eventCommandSocket
        val revoked = writesRevoked
        return {
            synchronized(revoked) { revoked.set(true) }
            runCatching { if (control?.isClosed == false) control.close() }
            runCatching { if (events?.isClosed == false) events.close() }
        }
    }

    @Synchronized
    internal fun preserveChannelsForTeardown() {
        if (sessionActive || sessionSetupAccepted || screenStreamUuid != null) {
            teardownOwnsChannels = true
            val lease = socketLease ?: return
            lease.preserveForTeardown(socket, eventCommandSocket)
        }
    }

    /** 停止新业务请求和本轮心跳；仍保留控制通道，供随后有界 TEARDOWN 使用。 */
    fun beginOrderlyStop() = beginOrderlyStop(connectionEpoch)

    private fun beginOrderlyStop(epoch: Long) {
        val threads =
            synchronized(this) {
                if (epoch != connectionEpoch) return
                sessionStopping = true
                preserveChannelsForTeardown()
                livenessMonitor.recordOrderlyStopping("orderly_stop")
                listOfNotNull(feedbackThread, keepAliveThread).also {
                    feedbackThread = null
                    keepAliveThread = null
                }
            }
        threads.forEach(Thread::interrupt)
        logLivenessTransitionIfChanged()
    }

    fun close() {
        closeConnection(protectTeardown = false)
    }

    internal fun closeIfCurrent(epoch: Long) {
        if (!closeConnection(protectTeardown = false, expectedEpoch = epoch)) captureTeardownAbort(epoch).invoke()
    }

    internal fun closeUnlessTeardown(): Boolean = closeConnection(protectTeardown = true)

    private fun closeConnection(
        protectTeardown: Boolean,
        expectedEpoch: Long? = null,
        expectedControl: Socket? = null,
        expectedEndpoint: Iap2SenderSession.CarPlayEndpoint? = null,
        publishEndpoint: (() -> Unit)? = null,
    ): Boolean {
        // 会话结束前记下 MIB3 订阅情况（issue #62）：突发后一条订阅都没有是「车机不认本会话」
        // 的强证据，必须进报告而不是只靠缺席推断。iapLink 由 synchronized(this) 保护，快照必须在
        // 锁内取；日志在锁外打，避免持锁做诊断 I/O。
        var endingLink: VirtualIap2Link? = null
        var samplerToInterrupt: Thread? = null
        val abort: () -> Unit
        val teardown: TeardownAttempt?
        val closing =
            synchronized(this) {
                if (expectedEpoch != null && expectedEpoch != connectionEpoch) return false
                if (expectedControl != null && expectedControl !== socket) return false
                if (expectedEndpoint != null && expectedEndpoint !== endpoint) return false
                if (protectTeardown && teardownOwnsChannels) return false
                synchronized(writesRevoked) { writesRevoked.set(true) }
                if (teardownAttempt != null || sessionSetupAccepted || screenStreamUuid != null) {
                    unconfirmedClose = teardownAttempt?.successful != true
                }
                initialSetupWritten.set(false)
                sessionSetupAccepted = false
                screenStreamUuid = null
                abort = captureTeardownAbort()
                if (closingChannels == null) closingChannels = ClosingChannels(connectionEpoch, abort)
                closingConnections++
                connectionEpoch++
                teardownOwnsChannels = false
                teardown = teardownAttempt
                teardownAttempt = null
                eventCommandSocket = null
                eventCommandCipher = null
                sessionStopping = true
                livenessMonitor.recordTcpConfirmedDisconnect("client_closed")
                recordAttempt?.complete(false)
                recordAttempt = null
                sessionUri = null
                endingLink = iapLink
                iapLink = null
                recordAccepted = false
                networkIapAuthenticated = false
                mib3ControlSessionDone = false
                controlIapLinkArmed = false
                pendingTouchDevice.set(null)
                samplerToInterrupt = livenessSamplerThread
                livenessSamplerThread = null
                Pair(feedbackThread, keepAliveThread).also {
                    socket = null
                    feedbackThread = null
                    keepAliveThread = null
                    activeHost = null
                    activeAddress = null
                    publishEndpoint?.invoke()
                }
            }
        try {
            abort()
            teardown?.abortIfPending()
            logLivenessTransitionIfChanged()
            // 只在本轮真发过 MIB3 突发时记录，避免给 DiPlay 隧道/老会话刷无用行。
            endingLink?.takeIf { it.mib3BurstSent }?.let { link ->
                log("IAPLINK: MIB3 订阅汇总 " + link.mib3SubscriptionSummary())
            }
            closing.first?.interrupt()
            closing.second?.interrupt()
            samplerToInterrupt?.interrupt()
            bluetoothReleaseRequested = false
            activeControllerPairingId = null
            activeReceiverIdentity = null
            // 新连接总是从明文开始；旧 cipher 不得带到新连接。
            cipher = null
            val waiting =
                synchronized(pendingLock) {
                    readerSocket = null
                    readerThread = null
                    readerGeneration++
                    takePendingResponses()
                }
            failPendingResponses(waiting, "控制通道关闭")
            runCatching { iapTunnel?.socket?.close() }
            iapTunnel = null
            timingServer.stop()
        } finally {
            synchronized(this) {
                closingConnections--
                if (closingConnections == 0) closingChannels = null
            }
        }
        // 注意：controlIapTx 不在这里 shutdown——close() 会被同实例的重试路径
        // （retryWithPairing 等）复用，杀掉执行器会废掉重连后的 MIB3 出站；
        // 守护线程常驻的代价可忽略（每客户端实例一根）
        return true
    }

    /**
     * 声明 HID 输入模式（hidSetInputMode，FromDevice 方向——手机→车机的触摸启用命令）。
     * 对照 catplay CommandHidSetInputMode {hidInputMode u8, uuid string}；
     * uuid 为 /info hidDevices[].uuid 的十六进制串（DiPlay sendHidReport 同款 uid.toString(16)）。
     * 奥迪 display features=0x08（高保真触摸）+ hidDevices 齐备，触摸无报文的最大嫌疑
     * 是缺这一步武装。
     */
    fun sendHidSetInputMode(
        deviceUuidHex: String,
        mode: Int = 0,
        expectedEpoch: Long = connectionEpoch,
    ): Boolean {
        val sent = postEventCommand(hidInputModeCommand(deviceUuidHex, mode), expectedEpoch = expectedEpoch)
        log("AIRPLAY: hidSetInputMode(事件通道) uuid=$deviceUuidHex mode=$mode ok=$sent")
        return sent
    }

    private val pendingTouchDevice =
        java.util.concurrent.atomic
            .AtomicReference<Pair<Long, String>?>(null)

    private fun enableTouchAfterHandshake(epoch: Long) {
        val target = pendingTouchDevice.get() ?: return
        if (target.first != epoch || !isSessionAlive(epoch) || !mib3ControlSessionDone || !modes.phoneOwnsScreen) return
        if (!pendingTouchDevice.compareAndSet(target, null)) return
        try {
            val (status, _) =
                request(
                    "POST",
                    "/command",
                    BinaryPlist.encode(hidInputModeCommand(target.second, 0)),
                    timeoutMillis = 1_500,
                    contentType = "application/x-apple-binary-plist",
                    expectedEpoch = epoch,
                )
            log("AIRPLAY: XT5 V8 握手后初始化触摸 [$status]，等待输入事件")
        } catch (error: IOException) {
            log("AIRPLAY: XT5 V8 触摸初始化未确认 ${error.javaClass.simpleName}")
        }
    }

    private fun hidInputModeCommand(
        uuid: String,
        mode: Int,
    ) = linkedMapOf<String, Any?>(
        "type" to "hidSetInputMode",
        "params" to linkedMapOf("hidInputMode" to mode.toLong(), "uuid" to uuid),
    )

    /**
     * 手机侧发起 CarPlay UI 请求（`requestUI`）。R14G17 语义里这是“请车机把 CarPlay 界面带到前台”，
     * 与用户点 CarPlay 图标后车机发出的 `requestUI` 是同一套资源接管路径的两个方向。
     * 当前只用于 Bicv MICA3A01：它声明主屏初始永久归属为车机，但整轮屏幕 SETUP/RECORD 都已接受，
     * 且不会主动送出 `requestUI`，需要控制器侧主动补这个请求。
     */
    fun requestCarplayUi(expectedEpoch: Long = connectionEpoch): Boolean {
        val sent =
            postEventCommand(
                linkedMapOf(
                    "type" to "requestUI",
                    "params" to linkedMapOf<String, Any?>(),
                ),
                expectedEpoch = expectedEpoch,
            )
        log("AIRPLAY: requestUI（手机→车机）ok=$sent")
        return sent
    }

    /** XT5 的事件通道写入成功不代表车机应答。使用与 modesChanged 相同的控制连接。 */
    fun requestOwnedScreenUi(expectedEpoch: Long = connectionEpoch) {
        if (!modes.phoneOwnsScreen) return
        val body = BinaryPlist.encode(linkedMapOf("type" to "requestUI", "params" to emptyMap<String, Any?>()))
        try {
            val (status, response) =
                request(
                    "POST",
                    "/command",
                    body,
                    timeoutMillis = 2_000,
                    contentType = "application/x-apple-binary-plist",
                    expectedEpoch = expectedEpoch,
                )
            log("AIRPLAY: XT5 requestUI 控制通道 [$status] 应答体 ${response.size}B，保持主屏归属")
        } catch (error: IOException) {
            log("AIRPLAY: XT5 requestUI 未确认 ${error.javaClass.simpleName}，继续按现有资源状态启动")
        }
    }

    /**
     * 声明资源归属（modesChanged）：手机持有主屏 + 主音频（对照 catplay assert_modes）。
     * 真车验证的顺序：modesChanged → 屏幕流 SETUP。跳过此声明时 Audi MIB3 对
     * 屏幕流 SETUP 直接 400（资源仲裁未通过）。appStates：话机/导航归 None（0）、
     * 语音 None（-1）；resources：主屏(1)/主音频(2)，entity=permanent=Controller(1)。
     */

    // ---- 事件通道命令发送（对照 DiPlay sendCommandLocked）----
    // 仅用于事件通道上的 POST /command；modesChanged 和 XT5 的主屏重申走控制连接。
    // 异步 fire-and-forget：不等应答（DiPlay 同款写法），独立 CSeq 计数。

    @Volatile
    private var eventCommandSocket: Socket? = null

    /** null = 明文事件通道（et=NONE 的老车机会话，catplay `EventsServer::unencrypted`）。 */
    @Volatile
    private var eventCommandCipher: ControlCipher? = null

    private val eventCommandLock = Any()
    private var eventCseq = 0

    /** 未知请求（非 /command 的合法请求）累计数：前 10 条留痕后静默。 */
    @Volatile
    private var unknownEventRequests = 0

    /** /command 里 plist 解不出来的累计数：前 8 条带原始 hex 留痕（排查车机命令通路）。 */
    @Volatile
    private var badEventCommands = 0

    /**
     * 解不出来的 /command 的「体型指纹」（长度 + 首 8 字节）。
     *
     * 车机一般每秒重发同一批命令，按指纹去重后只对**新出现**的体型做全文取证，
     * 既不刷屏又不会漏掉任何一类（此前只按条数截断，换个车型就只看到前 8 条）。
     */
    private val badEventSignatures = LinkedHashSet<String>()

    /** 车机经事件通道发来的 /command 按 type 计数（会话结束时汇总；首次出现的 type 记一次参数形状）。 */
    private val eventCommandCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 车机对我们事件通道命令的非 200 应答计数（此前静默跳过）。 */
    @Volatile
    private var eventNonOkResponses = 0

    /** 本轮 `modesChanged` 应答按语义分类计数（issue #62：42B `{}` 恒为空回执）。 */
    private val modesAckCounts = java.util.concurrent.ConcurrentHashMap<ModesAckClassifier.Kind, Int>()

    private fun countModesAck(kind: ModesAckClassifier.Kind) {
        modesAckCounts.merge(kind, 1, Int::plus)
    }

    /** 本轮 `modesChanged` 应答分类汇总（会话结束与诊断读取）。 */
    fun modesAckSummary(): String {
        val counts = modesAckCounts.entries.sortedBy { it.key.ordinal }
        if (counts.isEmpty()) return "本轮 modesChanged 无应答体记录"
        val confirmed = counts.firstOrNull { it.key == ModesAckClassifier.Kind.APP_STATES }?.value ?: 0
        return counts.joinToString(" ") { "${it.key.name}=${it.value}" } +
            if (confirmed == 0) "（车机从未回显 appStates——可能是拒绝、也可能走别的确认通道）" else ""
    }

    /** 事件通道建立后由 connectEventChannel 调用。cipher=null 表示明文通道。 */
    private fun registerEventCommandChannel(
        socket: Socket,
        cipher: ControlCipher?,
        epoch: Long,
        control: Socket?,
    ): Boolean =
        synchronized(this) {
            if (epoch != connectionEpoch || control !== this.socket || teardownOwnsChannels || writesRevoked.get()) return false
            if (channelExpired(epoch, control)) return false
            if (eventCommandSocket?.isClosed == false) return false
            eventCommandCipher = cipher
            eventCommandSocket = socket
            true
        }

    /** 事件读线程退出或帧校验失败时注销当前通道，避免已关闭 socket 继续挂起。 */
    private fun closeEventCommandChannel(socket: Socket) {
        runCatching { socket.close() }
        if (!socket.isClosed) return
        synchronized(this) {
            if (eventCommandSocket === socket) {
                eventCommandSocket = null
                eventCommandCipher = null
            }
        }
    }

    /** 在事件通道上发 POST /command（通道加密时加密）。通道未就绪时返回 false。 */
    fun postEventCommand(
        command: Map<String, Any?>,
        allowDuringStop: Boolean = false,
        expectedEpoch: Long = connectionEpoch,
    ): Boolean {
        if (writesRevoked.get() || expectedEpoch != connectionEpoch || (sessionStopping && !allowDuringStop)) return false
        val socket = eventCommandSocket ?: return false
        val cipher = eventCommandCipher
        return try {
            synchronized(eventCommandLock) {
                if (writesRevoked.get()) return false
                if (expectedEpoch != connectionEpoch || (sessionStopping && !allowDuringStop) || eventCommandSocket !== socket) return false
                if (!allowDuringStop && socketLease != null && (cancelled || socketLease.isClosed())) return false
                eventCseq++
                val body = BinaryPlist.encode(command)
                val head =
                    "POST /command RTSP/1.0\r\n" +
                        "Content-Type: application/x-apple-binary-plist\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "CSeq: $eventCseq\r\n\r\n"
                val plaintext = head.toByteArray(Charsets.US_ASCII) + body
                val bytes = cipher?.encrypt(plaintext) ?: plaintext
                if (writesRevoked.get() || expectedEpoch != connectionEpoch || eventCommandSocket !== socket) return false
                socket.getOutputStream().apply {
                    write(bytes)
                    flush()
                }
            }
            true
        } catch (error: IOException) {
            log("EVENT: 命令发送失败 - ${error.message}")
            false
        }
    }

    /**
     * 事件通道请求应答：只对**车机的请求**回 RTSP/1.0 200 OK，并 echo 其 CSeq
     * （DiPlay buildResponse 同款，对照 RtspMessage.kt:76）。踩坑记录（2026-10-11）：
     * 此前对一切入向消息都回 200——对"应答"回应答与 DiPlay 形成乒乓：DiPlay 把我们的
     * 多余应答解析成请求（"RTSP/1.0" 当 method 剥掉后 protocol 取到第三 token），
     * 回出畸形行 "OK 200 OK"；我们再回 → 无限回声，日志雪崩且空耗加密通道。
     * 通道写与 postEventCommand 共用一把锁，避免两线程加密帧交叉。
     */
    private fun respondEventRequest(
        socket: Socket,
        cseq: String?,
        body: ByteArray = ByteArray(0),
        protocol: String = "RTSP/1.0",
    ): Boolean {
        try {
            synchronized(eventCommandLock) {
                if (writesRevoked.get() || eventCommandSocket !== socket) return false
                val head =
                    buildString {
                        append(protocol).append(" 200 OK\r\n")
                        append("Content-Length: ").append(body.size).append("\r\n")
                        cseq?.let { append("CSeq: ").append(it).append("\r\n") }
                        if (body.isNotEmpty()) append("Content-Type: application/x-apple-binary-plist\r\n")
                        append("\r\n")
                    }
                val plaintext = head.toByteArray(Charsets.US_ASCII) + body
                socket.getOutputStream().apply {
                    write(eventCommandCipher?.encrypt(plaintext) ?: plaintext)
                    flush()
                }
                return true
            }
        } catch (_: IOException) {
            return false
        }
    }

    private fun eventHeaderNames(head: String): List<String> =
        head
            .lineSequence()
            .drop(1)
            .mapNotNull { line ->
                val colon = line.indexOf(':')
                if (colon > 0) line.substring(0, colon).trim() else null
            }.toList()

    class EventReply(
        val body: Map<String, Any?>,
        val afterSend: () -> Unit = {},
    )

    /** 本会话的资源仲裁状态：/info modes 初始化，事件通道的 changeModes / requestUI 更新。 */
    internal val modes = ModeArbiter()
    private val initialScreenClaimAwaitingAck = AtomicBoolean(false)

    internal fun armInitialScreenClaimAck() {
        initialScreenClaimAwaitingAck.set(true)
    }

    /** BMW MGU-44 only: claim the initial screen once the video pipeline is ready to produce frames. */
    internal fun claimInitialScreenWhenVideoReady(): Boolean {
        if (!stagedReceiverCompatibility().claimScreenWhenVideoReady ||
            cancelled ||
            !isConnectionCurrent(connectionGeneration)
        ) {
            return false
        }
        if (!modes.claimScreenForInitialConnection()) return false
        armInitialScreenClaimAck()
        val announced = assertModes(expectedEpoch = connectionGeneration, acknowledgeInitialScreenClaim = true)
        log("MODE: BMW 视频通道就绪后主动声明主屏归属（modesChanged=${if (announced) "已确认" else "未确认"}）")
        return announced
    }

    private fun changeModesReplyBody(): ByteArray =
        BinaryPlist.encode(
            linkedMapOf(
                "status" to 0L,
                "params" to modes.statePayload(),
            ),
        )

    fun assertModes(
        releaseScreen: Boolean = false,
        expectedEpoch: Long = connectionEpoch,
        acknowledgeInitialScreenClaim: Boolean = false,
    ): Boolean {
        val resources = modes.resourcesPayload(releaseScreen)
        val announcesPhoneScreen =
            resources
                .firstOrNull { it["resourceID"] == ModeArbiter.SCREEN }
                ?.get("entity") == ModeArbiter.Entity.CONTROLLER.code
        val body =
            BinaryPlist.encode(
                linkedMapOf(
                    "type" to "modesChanged",
                    "params" to modes.statePayload(resources),
                ),
            )
        return try {
            val (statusLine, response) =
                request(
                    "POST",
                    "/command",
                    body,
                    contentType = "application/x-apple-binary-plist",
                    expectedEpoch = expectedEpoch,
                )
            val responseShape =
                if (response.isEmpty()) {
                    null
                } else {
                    runCatching { PlistShape.describe(BinaryPlist.parseRecovered(response).value) }.getOrNull() ?: "非 plist"
                }
            val ack = ModesAckClassifier.classify(response)
            countModesAck(ack)
            val responseText =
                if (response.isEmpty()) "" else " 应答体 " + ModesAckClassifier.describe(response, responseShape)
            val state = if (releaseScreen) "让出主屏，随后拿回" else modes.describe()
            log("AIRPLAY: modesChanged（$state）[$statusLine]$responseText")
            val accepted = statusLine.contains("200")
            if (accepted &&
                announcesPhoneScreen &&
                acknowledgeInitialScreenClaim &&
                initialScreenClaimAwaitingAck.getAndSet(false)
            ) {
                explicitStartScreenClaim?.consume()
            }
            if (accepted && announcesPhoneScreen && !releaseScreen) enableTouchAfterHandshake(expectedEpoch)
            accepted
        } catch (error: IOException) {
            log("AIRPLAY: modesChanged 失败 - ${error.message}")
            false
        }
    }

    /** 主音频 claim 结果：[claimed] = 仲裁允许手机持有；[announced] = modesChanged 是否得到 200。 */
    class MainAudioClaim(
        val note: String,
        val claimed: Boolean,
        val announced: Boolean,
    )

    /**
     * 音频流 SETUP 前把主音频资源报归手机。
     *
     * 与 [assertModes] 分开是因为屏幕可以归车机，而音频仍必须由手机持有；两者不能共用同一个
     * `releaseScreen` 语义。[claimed]=false 表示车机约束不允许抢占，调用方不应发送 SETUP，
     * 等车机归还主音频后重试；[announced]=false 只表示切换未被确认，仍可尝试 SETUP。
     */
    fun claimMainAudioForStreaming(expectedEpoch: Long = connectionEpoch): MainAudioClaim {
        val claim = modes.onAudioStreamStarting()
        log("AIRPLAY: 主音频资源 → ${claim.note}")
        val announced = claim.claimed && assertModes(expectedEpoch = expectedEpoch)
        return MainAudioClaim(claim.note, claim.claimed, announced)
    }

    /**
     * 请车机关闭自身蓝牙（控制通道 POST /command `disableBluetooth`，参数 `deviceID`=本机蓝牙地址）。
     *
     * 2026-11-02 艾瑞泽 8 车机日志：真 iPhone 每次会话开始约 0.1–0.6 s 发出，车机
     * `_AirPlayHandleSessionControl` → `CarplayService_DisableBluetooth` 后关掉整个蓝牙适配器，断开后再恢复。
     * 类型串与参数键取自车机 libcarplayserver 静态字符串；请求体按 modesChanged 同款信封，未抓到 iPhone 原文。
     * 先置位再发：车机约 70 ms 内就关蓝牙，晚于应答置位会让蓝牙断开先被当成下车。
     */
    fun releaseReceiverBluetooth(): Boolean {
        val deviceId = setupDeviceId()
        if (deviceId == DeviceIdentity.PLACEHOLDER_MAC) {
            log("AIRPLAY: 未取得本机蓝牙地址——不发 disableBluetooth（车机蓝牙保持）")
            return false
        }
        bluetoothReleaseRequested = true
        val body = disableBluetoothBody(deviceId)
        return try {
            val (statusLine, _) =
                request("POST", "/command", body, timeoutMillis = 3_000, contentType = "application/x-apple-binary-plist")
            val ok = statusLine.contains("200")
            if (!ok) bluetoothReleaseRequested = false
            log("AIRPLAY: disableBluetooth（请车机关蓝牙，iPhone 同款）[$statusLine]")
            ok
        } catch (error: IOException) {
            bluetoothReleaseRequested = false
            log("AIRPLAY: disableBluetooth 失败 - ${error.message}")
            false
        }
    }

    /** `disableBluetooth` 请求体；deviceID 按车机日志所见的小写冒号格式。 */
    internal fun disableBluetoothBody(deviceId: String): ByteArray =
        BinaryPlist.encode(
            linkedMapOf(
                "type" to "disableBluetooth",
                "params" to linkedMapOf<String, Any?>("deviceID" to deviceId.lowercase(java.util.Locale.ROOT)),
            ),
        )

    /**
     * iPhone 同款有序断开（2026-11-02 艾瑞泽 8 车机日志，真 iPhone 关无线局域网时）：
     *  1. iAP2 `0x4E0D WirelessCarPlayUpdate`=0（不可用），走网络 iAP2 链路；
     *  2. 约 130 ms 后 TEARDOWN 屏幕流；3. 约 220 ms 后 TEARDOWN 整个会话。
     * 车机随后记 `Normal_Disconnected` 并自行停 AirPlay 服务。mcarplay 旧做法是直接关全部连接，
     * 车机走异常路径，20 s 后原厂 `_PerformPeriodTasks` 崩溃（同日复现）。
     * 必须在后台线程调用（[request] 拒绝主线程）。返回整会话 TEARDOWN 是否得到 200。
     */
    fun stopLikeIphone(): Boolean = stopLikeIphone(connectionEpoch)

    internal fun stopLikeIphone(
        epoch: Long,
        onConfirmed: () -> Unit = {},
    ): Boolean = stopLikeIphone(ORDERLY_STOP_STEP_MILLIS, TEARDOWN_TIMEOUT_MILLIS, epoch, onConfirmed)

    internal fun stopLikeIphone(
        stepPauseMillis: Long,
        requestTimeoutMillis: Int,
        epoch: Long = connectionEpoch,
        onConfirmed: () -> Unit = {},
    ): Boolean =
        teardownOnce(epoch, orderly = true, onConfirmed) { attempt ->
            stopOrderly(stepPauseMillis, requestTimeoutMillis, epoch, attempt)
        }

    private fun stopOrderly(
        stepPauseMillis: Long,
        requestTimeoutMillis: Int,
        epoch: Long,
        attempt: TeardownAttempt,
    ) {
        beginOrderlyStop(epoch)
        val link = synchronized(this) { if (epoch != connectionEpoch || writesRevoked.get()) return else iapLink }
        val announced =
            sendOrderlyIapAnnouncement(requestTimeoutMillis.toLong()) {
                link?.announceWirelessUnavailable() == true
            }
        if (announced) attempt.progress()
        log("AIRPLAY: 有序断开——0x4E0D 无线不可用${if (announced) "已尝试投递" else "未确认投递"}")
        if (announced && stepPauseMillis > 0) pauseQuietly(stepPauseMillis)
        val screenBody =
            BinaryPlist.encode(
                linkedMapOf("streams" to listOf(linkedMapOf<String, Any?>("type" to SCREEN_STREAM_TYPE))),
            )
        teardown(screenBody, "屏幕流", requestTimeoutMillis, epoch, onWritten = attempt::progress)
        if (stepPauseMillis > 0) pauseQuietly(stepPauseMillis)
        teardown(ByteArray(0), "会话", requestTimeoutMillis, epoch, attempt, attempt::progress)
    }

    private fun teardown(
        body: ByteArray,
        label: String,
        timeoutMillis: Int,
        epoch: Long,
        session: TeardownAttempt? = null,
        onWritten: (() -> Unit)? = null,
    ): Boolean =
        try {
            val (statusLine, _) =
                request(
                    "TEARDOWN",
                    "/",
                    body,
                    timeoutMillis = timeoutMillis,
                    contentType = "application/x-apple-binary-plist",
                    allowDuringStop = true,
                    expectedEpoch = epoch,
                    sessionTeardown = session,
                    onWritten = onWritten,
                )
            log("AIRPLAY: TEARDOWN（$label）[$statusLine]")
            statusLine.substringAfter(' ', "").substringBefore(' ') == "200"
        } catch (error: IOException) {
            log("AIRPLAY: TEARDOWN（$label）失败 - ${error.message}")
            false
        }

    private fun pauseQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * SETUP #1：发送会话信息，接收 eventPort/timingPort/enabledFeatures。
     *
     * features 必须发「完整 iPhone 能力清单」：接收端计算
     * enabledFeatures = 车机支持 ∩ 手机提议，**不在提议里的能力一律不启用**。
     * 2026-10-11 奥迪实测教训：只提议 ["videoPlayback"] 时车机返回
     * enabledFeatures=[]（视频管线未启用），随后的屏幕流 SETUP 被 400。
     * 清单对照 catplay（真车验证的发送端，含 viewAreas/uiContext 等视频必需项）。
     */
    fun runSetup(): SetupInfo? = runSetup(null)

    internal fun runSetup(keys: PairVerifyClient.ControlKeys?): SetupInfo? {
        val epoch: Long
        val control: Socket?
        val generation: Int
        synchronized(this) {
            if (pairingInProgress) return null
            if (keys != null && keys.controlIdentity !== controlIdentity) return null
            if (pairedControl != null && pairedControl !== controlIdentity) return null
            epoch = connectionEpoch
            control = socket
            generation = endpointGeneration
        }

        fun current(): Boolean =
            if (control == null) {
                synchronized(this) { epoch == connectionEpoch && generation == endpointGeneration && socket == null }
            } else {
                ownsControl(control, epoch, generation)
            }

        if (!current()) return null
        // 同一 client 实例会被重试路径复用：计数按「本轮会话」重置，放在会话起点而不是 close()
        // （close() 与事件读取线程的汇总日志并发，先清会把刚结束那轮的统计抹掉）。
        modesAckCounts.clear()
        val deviceId = setupDeviceId()
        val policy = stagedReceiverCompatibility()
        log(ReceiverCompatibility.describe(policy))
        if (!current()) return null
        val setupUri =
            if (policy.absoluteSessionUri) {
                AirPlaySessionUri
                    .build(
                        control?.inetAddress?.hostAddress,
                        SecureRandom().nextLong() and Long.MAX_VALUE or 1L,
                    )?.also { uri ->
                        log("AIRPLAY: 会话绝对 URI=$uri（SETUP/屏幕/RECORD/TEARDOWN 共用）")
                    } ?: run {
                    log("AIRPLAY: 无法从当前连接地址构造绝对会话 URI——回退相对路径")
                    null
                }
            } else {
                null
            }
        synchronized(this) {
            if (!current()) return null
            sessionUri = setupUri
        }
        if (policy.requiresRealBluetoothIdentity && deviceId == DeviceIdentity.PLACEHOLDER_MAC) {
            log("AIRPLAY: 当前接收端要求真实蓝牙身份；请启动 Shizuku，或在「本机蓝牙地址」中手动填写后重连（未发送占位 deviceID）")
            return null
        }
        if (control == null || !current()) return null
        // 计时端口：catplay 真车实现始终绑定真实 UDP timing server 通告给车机
        // （媒体时钟同步源）；timingPort=0 曾是我们的屏幕流 400 头号嫌疑。
        if (!timingServer.start()) {
            log("AIRPLAY: 计时服务未启动（继续，但媒体时钟无法同步）")
        }
        if (policy.authSetupBeforeSession) runAuthSetup(epoch, control)
        if (!current()) return null
        // SETUP `macAddress`：CT5 A2LL（GM Cinemo）在 500 时按候选链自动换下一个地址重试，
        // 只改 macAddress，sessionUUID 等字段保持不变；其他接收端维持单次 SETUP。
        val isCt5A2ll = isCt5A2llReceiver()
        val wifiMacCandidates =
            if (policy.reportWifiMacInSetup) {
                wifiMacCandidatesForSetup(control.localAddress)
            } else {
                listOf(WifiMacResolver.Resolved(PLACEHOLDER_WIFI_MAC, WifiMacResolver.SOURCE_PLACEHOLDER))
            }
        val setupAttempts = wifiMacCandidates.take(if (isCt5A2ll) wifiMacCandidates.size else 1)
        if (policy.reportWifiMacInSetup) {
            val first = setupAttempts.first()
            log(
                if (first.source == WifiMacResolver.SOURCE_PLACEHOLDER) {
                    "AIRPLAY: 未取得本机 Wi-Fi 地址——SETUP macAddress 仍用占位值"
                } else {
                    "AIRPLAY: SETUP macAddress=本机 Wi-Fi 地址（来源：${first.source}）"
                },
            )
        }
        // 线级最终门控：视频发送器当前只有 AVC/H.264。即便策略字段被旧配置、记忆或未来预设误置为
        // true，也不能把未实现的 HEVC 写进 SETUP；接收端按能力交集启用 HEVC 后会等待永不出现的流。
        val offerHevc = sessionSetupHevcFeatureEnabled(policy.offerHevc)
        // 策略意图与发送端实现的交集：只有真正具备 type-103 缓冲音频发送端时才提议。
        // 本端当前只有 UDP type 100/102 实时音频（SENDER_IMPLEMENTS_BUFFERED_AUDIO=false），
        // 因此无论接收端策略如何，都不在初始 SETUP 声明一条永远发不出数据的通道。
        val offerMainBuffered = effectiveMainBufferedAudioOffer(policy)
        // 同一轮会话重试之间只允许更换 macAddress：两个 UUID 只生成一次。
        val sessionUuid =
            java.util.UUID
                .randomUUID()
                .toString()
                .uppercase()
        val sessionCorrelationUuid =
            java.util.UUID
                .randomUUID()
                .toString()
                .uppercase()
        if (!offerMainBuffered) {
            log(
                "AIRPLAY: 不提议 mainBuffered（策略意图=${policy.offerMainBufferedAudio}，" +
                    "发送端实现=${ReceiverCompatibility.SENDER_IMPLEMENTS_BUFFERED_AUDIO}；" +
                    "type100/102 实时音频不受影响）",
            )
        }
        if (!offerHevc) {
            log(
                if (policy.offerHevc) {
                    "AIRPLAY: 不提议 HEVC（策略请求 HEVC，但本端视频发送器只有 H.264——已按本端能力撤回）"
                } else {
                    "AIRPLAY: 不提议 HEVC（本端视频编码器固定 H.264）"
                },
            )
        }
        var statusLine = ""
        var responseBody = ByteArray(0)
        for ((index, candidate) in setupAttempts.withIndex()) {
            val attempt = index + 1
            val body =
                buildSessionSetupBody(
                    deviceId,
                    timingServer.port,
                    encrypted = cipher != null,
                    macAddress = candidate.mac,
                    includeMainBuffered = offerMainBuffered,
                    includeHevc = offerHevc,
                    sessionUuid = sessionUuid,
                    sessionCorrelationUuid = sessionCorrelationUuid,
                )
            if (attempt == 1) {
                log(
                    "AIRPLAY: 初始 SETUP body=${body.size}B timingPort=${timingServer.port} " +
                        "deviceID=$deviceId 加密=${if (cipher != null) "是" else "否（et=NONE）"}",
                )
            } else {
                log(
                    "AIRPLAY: SETUP 500 自动重试 候选 $attempt/${setupAttempts.size}：" +
                        "仅改 macAddress → ${candidate.mac}（来源：${candidate.source}），其余字段与 sessionUUID 不变",
                )
            }
            if (!current()) return null
            val response =
                try {
                    // 请求 URI 用相对路径 `/setup`（catplay AirPlayRtspClient::initial_setup 同款）：
                    // 部分老固件（210.81 时代）只认相对 URI，发绝对 `rtsp://host:port/` 会 404/400。
                    request(
                        "SETUP",
                        "/setup",
                        body,
                        contentType = "application/x-apple-binary-plist",
                        expectedEpoch = epoch,
                        expectedControl = control,
                        onWritten = {
                            synchronized(this) {
                                if (current()) initialSetupWritten.set(true)
                            }
                            if (policy.keepNetworkSessionDuringSetupHandoffOnBluetoothLoss) {
                                log("GS3: AirPlay SETUP 已发出，进入网络交接窗口——继续等待 RECORD")
                            }
                        },
                    )
                } catch (error: IOException) {
                    synchronized(this) {
                        if (control === socket && epoch == connectionEpoch) initialSetupWritten.set(false)
                    }
                    log("AIRPLAY: SETUP 失败 - ${error.message}")
                    return null
                }
            if (!current()) return null
            statusLine = response.first
            responseBody = response.second
            if (statusLine.contains("200")) break
            synchronized(this) {
                if (control === socket && epoch == connectionEpoch) initialSetupWritten.set(false)
            }
            log(
                "AIRPLAY: SETUP 应答 [$statusLine]（自报 deviceID=$deviceId，" +
                    "macAddress=${candidate.mac} 来源=${candidate.source}）",
            )
            if (!(isCt5A2ll && statusLine.contains("500") && index + 1 < setupAttempts.size)) break
        }
        if (!statusLine.contains("200")) {
            if (statusLine.contains("403")) {
                // 403 的两类成因按可能性排序：设备过滤（WinPlay 等「只接受指定
                // iPhone」）最常见，其次是接收端不接受的配对/信任状态。把本机
                // 蓝牙地址直接打出来，用户对照接收端设置即可自查。
                log(
                    "AIRPLAY: 403 排查——接收端若启用了设备过滤，请在接收端选择本机蓝牙地址 " +
                        "$deviceId" +
                        if (deviceId == DeviceIdentity.PLACEHOLDER_MAC) {
                            "（当前是占位值：未能解析真实蓝牙 MAC，Shizuku 是否就绪？）"
                        } else {
                            ""
                        },
                )
            }
            return null
        }
        synchronized(this) {
            if (!current()) return null
            sessionSetupAccepted = true
        }
        milestone(ConnectionMilestone.SESSION_SETUP)
        if (!current()) return null
        val root =
            try {
                BinaryPlist.parse(responseBody)
            } catch (error: IllegalArgumentException) {
                log("AIRPLAY: SETUP 应答 plist 解析失败（${responseBody.size} 字节）")
                null
            } as? Map<*, *>
        if (root == null) {
            log("AIRPLAY: SETUP 应答不是字典")
            return null
        }
        // 拉取主显示屏参数（跟随接收端屏幕方向；横屏车机应推横屏画面，触摸坐标也按此对齐）
        // 这一路**不能静默失败**：/info 挂掉意味着显示屏几何、HID 设备（触摸）、音频能力
        // 全部退回写死值。2026-10-20 宝马 iD9 就是在这里静默失败，日志只剩
        // `hidDevices uuids=[]` / `displayUuid=null` 两个结果，看不到原因。
        var infoRoot: Map<*, *>? = null
        val infoMap = loadInfoWithDiagnostics(epoch, control, generation)
        if (!current()) return null
        val preset = VehiclePresetRuntime.current
        val compat = stagedReceiverCompatibility(preset)
        val enabledFeatures = (root["enabledFeatures"] as? List<*>)?.map { it.toString() }.orEmpty()
        log(ReceiverCompatibility.describe(compat))
        infoRoot = infoMap
        val display = (infoMap?.get("displays") as? List<*>)?.firstOrNull() as? Map<*, *>
        val infoNightMode = AirPlayNightMode.parse(infoRoot?.get("nightMode"))
        if (display == null) {
            log(
                "AIRPLAY: 未取得 /info displays → 显示屏参数退回手机分辨率兜底" +
                    "（车机侧可能是小画面/黑边）；HID 设备为空 → 车机不会发 hidSendReport（触摸不可用）",
            )
        }
        // 实验（issue #62，仅手动选「奔驰 MB_E-P / GLC（实验）」）：按 displayPanels 的视频表面协商。
        // 根因未定谳，默认关闭；取不到匹配的表面时保持 displays[0] 原值，绝不退化成兜底分辨率。
        val displayUuidRaw =
            uuidText(
                display?.get("uuid")
                    ?: display?.get("UUID")
                    ?: display?.get("displayUUID"),
            )
        val panelGeometry =
            if (compat.usePanelVideoGeometry && !compat.useStreamGeometry) {
                DisplaySurfaceReport.panelVideoGeometry(displayUuidRaw, infoMap?.get("displayPanels") as? List<*>)
            } else {
                null
            }
        val infoPanels = infoMap?.get("displayPanels") as? List<*>
        // C4-3（默认关）：同一份流 generation 的生效几何同时驱动屏幕协商与 HID 逆映射。
        // 几何缺失、面板表面冲突或自报值超出编码预算时返回 null，从而两侧都保持现行基线。
        val streamGeometry =
            if (compat.useStreamGeometry) {
                DisplaySurfaceReport
                    .streamGeometry(display, infoPanels, displayUuidRaw)
                    .also { geometry ->
                        log(
                            if (geometry != null) {
                                "AIRPLAY: C4-3 同一流几何实验启用 → ${DisplaySurfaceReport.describeStreamGeometry(geometry)}"
                            } else {
                                "AIRPLAY: C4-3 同一流几何实验已开，但 /info 几何缺失或表面冲突——画面与触控保持现行几何"
                            },
                        )
                    }
            } else {
                null
            }
        val infoDisplayWidth = (display?.get("widthPixels") as? Long)?.toInt()
        val infoDisplayHeight = (display?.get("heightPixels") as? Long)?.toInt()
        val legacyDisplayWidth = panelGeometry?.width ?: infoDisplayWidth ?: 1080
        val legacyDisplayHeight = panelGeometry?.height ?: infoDisplayHeight ?: 2320
        val (effectiveDisplayWidth, effectiveDisplayHeight) =
            DisplaySurfaceReport.effectiveStreamSize(legacyDisplayWidth, legacyDisplayHeight, streamGeometry)
        val displayFromInfo = infoDisplayWidth != null && infoDisplayWidth >= 2 && infoDisplayHeight != null && infoDisplayHeight >= 2
        if (compat.usePanelVideoGeometry && !compat.useStreamGeometry) {
            log(
                if (panelGeometry != null) {
                    "AIRPLAY: 实验开关按 displayPanels 协商显示几何 ${panelGeometry.text}" +
                        "（displays[0] 原值 " +
                        "${(display?.get("widthPixels") as? Long)}x${(display?.get("heightPixels") as? Long)}）"
                } else {
                    "AIRPLAY: 实验开关已开，但 displayPanels 没有同 UUID 的视频表面——保持 displays[0]" +
                        "（未退回兜底分辨率）"
                },
            )
        }
        // /info 全量转储：找奥迪私有的数据流 UUID（type-130 的 clientTypeUUID 候选）、
        // HID 设备描述（触摸）、以及任何我们没实现的能力声明
        // uuid 原样保留（奥迪发字符串 "0"/"1"，DiPlay 用整数——hidSetInputMode 原样回传）
        val parsedHidUuids = ArrayList<String>()
        // uuid → HID 描述符（媒体键记录需按下标取 Usage，触摸记录不需要但一并留存）
        val parsedHidDescriptors = HashMap<String, ByteArray>()
        infoRoot?.let { root ->
            val skipped = setOf("displays", "displayPanels")
            val summary =
                root.entries.joinToString("; ") { (key, value) ->
                    if (key in skipped) "$key=[${(value as? List<*>)?.size ?: "?"}项]" else "$key=${value.toString().take(200)}"
                }
            log("AIRPLAY: /info 字段: $summary")
            // modes 决定车机如何仲裁主屏/主音频（requestUI 后能否切到 CarPlay），上一行被截断，单独完整记录
            root["modes"]?.let { log("AIRPLAY: /info modes=$it") }
            log("AIRPLAY: 资源仲裁初始 → ${modes.applyInitial(root["modes"] as? Map<*, *>)}")
            val explicitStart = explicitStartScreenClaim?.isPending() == true
            if (needsExplicitStartScreenClaim(explicitStart, compat, modes.phoneOwnsScreen)) {
                val claim = modes.onUserRequestedUi(takeAudio = false)
                initialScreenClaimAwaitingAck.set(claim.allowed)
                if (claim.allowed) {
                    log(
                        "MODE: 用户手动启动且主屏约束≤userInitiated——仅接管主屏（主音频保持原归属）",
                    )
                } else {
                    log("MODE: 用户手动启动但主屏约束高于 userInitiated——保持车机归属")
                }
            } else if (explicitStart && compat.claimScreenOnExplicitStart && modes.phoneOwnsScreen) {
                // 主屏本就归手机；首个资源声明仍是对该手动启动意图的有效确认。
                initialScreenClaimAwaitingAck.set(true)
            } else if (explicitStartScreenClaim?.isPending() != true) {
                initialScreenClaimAwaitingAck.set(false)
            }
            // displays / displayPanels 已在 logInfoSummary 里逐条打印（含键值与几何对照），此处不再重复
            // 音频能力逐条打印（整行 /info 被 take(200) 截断，audioFormats 恰好断在中间）：
            // 决定 audioType 只能靠这里——奥迪 type=100 到底声明了 compatibility 还是 media
            (root["audioFormats"] as? List<*>)?.forEachIndexed { index, entry ->
                val format = entry as? Map<*, *> ?: return@forEachIndexed
                val output = (format["audioOutputFormats"] as? Number)?.toLong() ?: 0L
                val input = (format["audioInputFormats"] as? Number)?.toLong() ?: 0L
                log(
                    "AIRPLAY: audioFormat[$index] type=${format["type"]} audioType=${format["audioType"]} " +
                        "output=0x${output.toString(16)} input=0x${input.toString(16)}" +
                        "（PCM44.1k/48k stereo=" +
                        "${if ((output and (1L shl 11)) != 0L) "✓" else "✗"}" +
                        "${if ((output and (1L shl 15)) != 0L) "✓" else "✗"}，" +
                        "AAC-LC 44.1k=${if ((output and (1L shl 22)) != 0L) "✓" else "✗"}）",
                )
            }
            (root["audioLatencies"] as? List<*>)?.forEachIndexed { index, entry ->
                val latency = entry as? Map<*, *> ?: return@forEachIndexed
                log(
                    "AIRPLAY: audioLatency[$index] type=${latency["type"]} audioType=${latency["audioType"]} " +
                        "in=${latency["inputLatencyMicros"]} out=${latency["outputLatencyMicros"]}",
                )
            }
            for (hidKey in listOf("hidDevices", "hids", "hid")) {
                (root[hidKey] as? List<*>)?.forEachIndexed { index, h ->
                    log("AIRPLAY: /info $hidKey[$index]=$h")
                    if (h is Map<*, *>) {
                        // 奥迪实测：uuid 是字符串 "0"/"1"（13:38 诊断 uuidClass=String）；
                        // DiPlay 是整数。统一转字符串，hidSetInputMode/hidSendReport 原样回传
                        val uuid =
                            when (val raw = h["uuid"]) {
                                is Number -> raw.toString()
                                is String -> raw
                                else -> null
                            }
                        if (uuid != null) parsedHidUuids += uuid
                        (h["hidDescriptor"] as? ByteArray)?.let { descriptor ->
                            val consumerDesc = ConsumerKeys.parseDescriptor(descriptor)?.describe() ?: "none"
                            val isNav = HidNavigation.isNavigationDevice(descriptor)
                            val touchFmt = TouchReports.formatFromDescriptor(descriptor)?.name ?: "none"
                            log(
                                "AIRPLAY: hidDescriptor[$index] summary size=${descriptor.size} " +
                                    "consumer=$consumerDesc nav=$isNav touch=$touchFmt",
                            )
                            log(
                                "AIRPLAY: hidDescriptor[$index] ${descriptor.size}B hex=" +
                                    descriptor.take(96).joinToString(" ") { "%02x".format(it) },
                            )
                            // 媒体键（Consumer Control）的 Usage 数组顺序只能从描述符得到：
                            // Array 报告的字节是「下标」而非 Usage ID（见 ConsumerKeys 注释）
                            if (uuid != null) parsedHidDescriptors[uuid] = descriptor
                        }
                    }
                }
            }
        }
        log("AIRPLAY: hidDevices 解析结果 uuids=$parsedHidUuids")
        val info =
            SetupInfo(
                eventPort = portOf(root["eventPort"]),
                timingPort = portOf(root["timingPort"]),
                keepAlivePort = root["keepAlivePort"]?.let(::portOf)?.takeIf { it != 0 },
                enabledFeatures = enabledFeatures,
                displayWidth = effectiveDisplayWidth,
                displayHeight = effectiveDisplayHeight,
                // C4-3: 实验只切换 CarPlay 投影；仪表盘 DPI/投影分辨率（#186）继续读 legacy 值。
                legacyDisplayWidth = legacyDisplayWidth,
                legacyDisplayHeight = legacyDisplayHeight,
                streamGeometry = streamGeometry,
                displayFromInfo = displayFromInfo,
                // /info displays[0] 的显示屏 UUID（真实 iPhone 会把它回填进屏幕流 SETUP；
                // 键名以小写 "uuid" 为准，大写 "UUID" 兜底）
                displayUuid = displayUuidRaw,
                maxFps = ((display?.get("maxFPS") as? Long) ?: 30L).toInt(),
                hidDeviceUuids = parsedHidUuids,
                hidDescriptors = parsedHidDescriptors,
                // 奥迪 MMI 3315 声明 true：屏幕流 keepAlive 用 opcode=5 带 bplist 统计体
                keepAliveSendStatsAsBody = (infoRoot?.get("keepAliveSendStatsAsBody") as? Boolean) == true,
                // 同一连接只使用一条实验通路：C4-3 生效时不叠加旧的 #62 面板实验。
                experimentalPanelGeometry = if (streamGeometry != null) null else panelGeometry?.let { it.width!! to it.height!! },
                nightMode = infoNightMode,
                carWithLayout =
                    ReceiverCompatibility.carWithLayout(
                        infoMap,
                        compat,
                        viewAreasEnabled = enabledFeatures.any { it.equals("viewAreas", ignoreCase = true) },
                        preset = preset,
                    ),
            )
        log(
            "AIRPLAY: ✓ SETUP 完成 eventPort=${info.eventPort} timingPort=${info.timingPort} " +
                "keepAlive=${info.keepAlivePort ?: "无"} features=${info.enabledFeatures} " +
                "display=${info.displayWidth}x${info.displayHeight}@${info.maxFps} " +
                "displayUuid=${info.displayUuid} nightMode=${info.nightMode?.let(AirPlayNightMode::label) ?: "未声明"}",
        )
        if (!current()) return null
        if (compat.waitForVirtualIapProbe) {
            val uuid = TouchReports.singleTouchDevice(info.hidDescriptors)
            pendingTouchDevice.set(uuid?.let { epoch to it })
            log("AIRPLAY: XT5 V8 识别唯一触摸屏=${uuid != null}")
        }
        return info.takeIf { current() }
    }

    /**
     * 拉 `/info` 并做完整取证（状态行 / body 长度 / 解析异常 / 原始 hex）。
     *
     * 此前的写法是 `catch (_: Exception) { null }`——车机一拒绝就彻底静默（2026-10-20
     * 宝马 iD9：`/info 字段` 那行日志根本没出现，只有 `uuids=[]` 和 `displayUuid=null`）。
     * 会话内被拒时再补一次**独立短连接**探测：接收端的 AirPlay 服务通常允许未绑定
     * 会话的 `/info`（能力查询），而活跃会话内的 `/info` 反而常被按 455/403 拒掉。
     */
    internal fun loadInfoWithDiagnostics(
        expectedEpoch: Long = connectionEpoch,
        expectedControl: Socket? = socket,
        generation: Int = endpointGeneration,
    ): Map<*, *>? {
        val control = expectedControl ?: return null

        fun current() = ownsControl(control, expectedEpoch, generation)

        if (!current()) return null
        var statusLine = "未请求"
        var body = ByteArray(0)
        try {
            val first = requestInfo(expectedEpoch = expectedEpoch, expectedControl = expectedControl)
            statusLine = first.first
            body = first.second
            // 已缓存的方法只是候选；换固件后可回到 GET。检测只对明确不支持方法的响应试 POST。
            ReceiverProbePlan.alternativeInfo(negotiatedInfoRequest, statusLine, detecting)?.let { alternativeRequest ->
                synchronized(this) {
                    if (!current()) return null
                    negotiatedInfoRequest = alternativeRequest
                }
                val alternative = requestInfo(5_000, expectedEpoch, expectedControl)
                statusLine = alternative.first
                body = alternative.second
            }
            if (!statusLine.contains("200") || body.isEmpty()) {
                log("AIRPLAY: /info 首次 [$statusLine] body=${body.size}B → 800ms 后重试一次")
                Thread.sleep(800)
                if (!current()) return null
                ensureConnected(2_000, expectedEpoch)
                val retry = requestInfo(5_000, expectedEpoch, expectedControl)
                log("AIRPLAY: /info 重试 [${retry.first}] body=${retry.second.size}B")
                if (retry.first.contains("200") && retry.second.isNotEmpty()) {
                    statusLine = retry.first
                    body = retry.second
                }
            }
        } catch (error: Exception) {
            log("AIRPLAY: /info 请求异常 - ${error.javaClass.simpleName}: ${error.message}")
        }
        if (!current()) return null
        parseInfoBody(statusLine, body, ::current)?.let { return it }
        if (!current()) return null
        if (!detecting) scheduleSideProbe()
        return null
    }

    /**
     * 延后 [delayMillis] 再走侧信道 `/info`。
     *
     * 为什么不当场探：会话刚建立的头 20 秒正是最关键取证窗口（车机订阅、每秒 `/command`、
     * 隧道 CSM）。万一副连接让车机把主会话拆了，我们就丢掉整轮证据。延后探测即使出事，
     * 也能带着完整日志回来定位。
     *
     * 探到 HID 设备就立刻补发 `hidSetInputMode`——触摸可能当场生效（显示屏几何本轮已定，
     * 改不了，但输入通路可以不重建会话就补上）。
     */
    private fun scheduleSideProbe(delayMillis: Long = 25_000) {
        val epoch = connectionEpoch
        val control = socket
        Thread(
            {
                runCatching { Thread.sleep(delayMillis) }
                val info = readSideInfo(4_000, epoch, control) ?: return@Thread
                if (channelExpired(epoch, control)) return@Thread
                val uuids =
                    (info["hidDevices"] as? List<*>).orEmpty().mapNotNull { entry ->
                        val hid = entry as? Map<*, *> ?: return@mapNotNull null
                        when (val raw = hid["uuid"]) {
                            is Number -> raw.toString()
                            is String -> raw
                            else -> null
                        }
                    }
                if (uuids.isEmpty()) {
                    log("AIRPLAY: 侧信道 /info 成功但车机未声明 HID 设备 → 触摸不走 AirPlay HID 通路")
                    return@Thread
                }
                if (stagedReceiverCompatibility().skipScreenHidArming) {
                    log("AIRPLAY: 侧信道拿到 HID 设备 $uuids，但该车机（GM）禁用 HID 武装——不补发 hidSetInputMode")
                    return@Thread
                }
                log("AIRPLAY: 侧信道拿到 HID 设备 $uuids → 补发 hidSetInputMode（触摸可能立即生效）")
                uuids.forEach { uuid ->
                    if (channelExpired(epoch, control)) return@Thread
                    runCatching {
                        sendHidSetInputMode(uuid, mode = 0, expectedEpoch = if (socketLease == null) connectionEpoch else epoch)
                    }
                }
            },
            "info-side-probe",
        ).apply { isDaemon = true }.start()
    }

    /** `/info` 报文 → 字典。失败时把原因与原始 hex 落日志，并缓存到 negotiatedInfo。 */
    private fun parseInfoBody(
        statusLine: String,
        body: ByteArray,
        current: () -> Boolean = { true },
    ): Map<*, *>? {
        log("AIRPLAY: /info 应答 [$statusLine] body=${body.size}B")
        if (body.isEmpty()) return null
        val info =
            try {
                val result = BinaryPlist.parseRecovered(body)
                result.note?.let { log("AIRPLAY: /info $it") }
                result.value as? Map<*, *>
            } catch (error: IllegalArgumentException) {
                log("AIRPLAY: /info plist 解析失败 - ${error.message}")
                log("AIRPLAY: /info 原始体（${body.size}B）hex=" + hexDump(body, 320))
                null
            }
        if (info == null) return null
        logInfoSummary(info)
        // C3-2 boundary: /info adds identity, capabilities and media declarations. The cache and frozen snapshot are
        // published in one critical section so a concurrent endpoint update cannot erase these facts.
        val published =
            synchronized(this) {
                if (!current()) return null
                val publish = {
                    synchronized(policyFreezeLock) {
                        publishNegotiatedInfo(info)
                        Triple(endpoint.observation, capabilityDigest, negotiatedInfoRequest)
                    }
                }
                val lease = socketLease
                if (lease == null) publish() else lease.ifOpen(publish) ?: return null
            }
        val (observation, digest, method) = published
        digest?.let { ReceiverDetectionRuntime.capabilities(observation, it, method) }
        return info
    }

    /**
     * 独立短连接探测 `/info`（不加密、不带会话）：会话内被拒时的兜底。
     *
     * 只新建一条 TCP，发 `GET /info` 读完一条报文就关闭——不碰控制通道的状态机，
     * 车机若不认（455/403/超时）只是白跑一趟，不会影响已经跑起来的视频流。
     */
    internal fun probeInfoOnSideConnection(
        timeoutMillis: Int = 4_000,
        expectedEpoch: Long = connectionEpoch,
    ): Map<*, *>? = readSideInfo(timeoutMillis, expectedEpoch, socket)

    private fun readSideInfo(
        timeoutMillis: Int,
        expectedEpoch: Long,
        control: Socket?,
    ): Map<*, *>? {
        fun expired() = channelExpired(expectedEpoch, control)

        if (expired()) return null
        val target = endpoint
        if (target.airPlayPort <= 0) return null
        val host =
            activeHost ?: EndpointHosts.candidates(target.ipAddresses).firstOrNull() ?: return null
        var probe: Socket? = null
        return try {
            log("AIRPLAY: /info 侧信道探测 → $host:${target.airPlayPort}（独立短连接，不碰会话）")
            probe = newTcpSocket()
            if (expired()) return null
            probe.connect(InetSocketAddress(resolveAddress(host), target.airPlayPort), timeoutMillis)
            probe.soTimeout = timeoutMillis
            if (expired()) return null
            val payload = BinaryPlist.encode(linkedMapOf<String, Any?>())
            val head =
                "GET /info RTSP/1.0\r\n" +
                    "CSeq: 1\r\n" +
                    "User-Agent: AirPlay/$SENDER_SOURCE_VERSION\r\n" +
                    "Content-Type: application/x-apple-binary-plist\r\n" +
                    "Content-Length: ${payload.size}\r\n\r\n"
            probe.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII) + payload)
                flush()
            }
            val input = probe.getInputStream()
            val chunk = ByteArray(16 * 1024)
            val framer = RtspFramer()
            var reply: RtspFramer.Message? = null
            while (reply == null) {
                val count =
                    try {
                        input.read(chunk)
                    } catch (_: java.net.SocketTimeoutException) {
                        -1
                    }
                if (count < 0) break
                reply = framer.offer(chunk.copyOf(count)).firstOrNull()
            }
            if (expired()) return null
            val message = reply
            if (message == null) {
                log("AIRPLAY: /info 侧信道无有效应答（车机可能只服务已绑定会话）")
                return null
            }
            return parseInfoBody("侧信道 ${message.firstLine}", message.body) { !expired() }
        } catch (error: Exception) {
            if (!expired()) log("AIRPLAY: /info 侧信道失败 - ${error.javaClass.simpleName}: ${error.message}")
            null
        } finally {
            runCatching { probe?.close() }
        }
    }

    class SetupInfo(
        val eventPort: Int,
        val timingPort: Int,
        val keepAlivePort: Int?,
        val enabledFeatures: List<String>,
        /** 主显示屏参数（/info displays[0]，跟随接收端当前屏幕方向）。 */
        val displayWidth: Int,
        val displayHeight: Int,
        /**
         * C4-3 生效几何快照（默认 null = 实验关闭或元数据不可用）。
         *
         * 非 null 时屏幕协商使用 [DisplayGeometry.StreamGeometry.encodedWidth] /
         * [DisplayGeometry.StreamGeometry.encodedHeight]，HID 输入按同一快照逆映射到 CarWith
         * 源画布。旧 generation 的事件仍由既有的 stale client 守卫拒绝，触摸释放沿用 CarLife
         * 会话的原有结束路径。
         */
        val streamGeometry: DisplayGeometry.StreamGeometry? = null,
        /**
         * 实验关闭时的显示几何。仪表盘 DPI 与投影分辨率（#186）和设备无 HID 范围回退继续使用
         * 该值，避免 C4-3 改变仪表盘路径。
         */
        val legacyDisplayWidth: Int = displayWidth,
        val legacyDisplayHeight: Int = displayHeight,
        val displayUuid: String?,
        val maxFps: Int,
        /** 宽高是否来自本轮 `/info` 的 displays[0]，而不是手机端兜底值。 */
        val displayFromInfo: Boolean = false,
        /** /info hidDevices[].uuid 列表（0=触摸、1=旋钮；DiPlay 同款编号）。 */
        val hidDeviceUuids: List<String> = emptyList(),
        /**
         * uuid → HID 描述符。媒体键（Consumer Control）的 Array 报告字节是 Usage 数组下标，
         * 必须解析描述符才能得到正确映射（奥迪实测：按下「下一首」收 0x05=usages[5]=0xB5）。
         */
        val hidDescriptors: Map<String, ByteArray> = emptyMap(),
        /**
         * `/info.keepAliveSendStatsAsBody`：屏幕流 keepAlive 帧是否携带统计体
         * （true → opcode=5 + bplist；false → opcode=2 空帧）。奥迪 3315 为 true。
         */
        val keepAliveSendStatsAsBody: Boolean = false,
        /**
         * 实验（issue #62，手动选「奔驰 MB_E-P / GLC（实验）」且命中面板时）：目标面板几何。
         *
         * 非 null 只表示「请求的是这个尺寸」，**不代表实际输出已是它**——CarWith 可能不采纳，
         * 透传路径还会用实际 SPS 尺寸覆盖画布。调用方必须在拿到实际尺寸后比较并报告。
         */
        val experimentalPanelGeometry: Pair<Int, Int>? = null,
        /** `/info nightMode`：接收端当前日夜模式；null = 未声明。 */
        val nightMode: Boolean? = null,
        val carWithLayout: CarWithVideoNegotiation.Layout? = null,
    )

    /** 屏幕流协商结果。 */
    class ScreenStreamInfo(
        val streamConnectionId: Long,
        val dataPort: Int,
        /** 帧加密方式：ChaCha20（已配对）或 AES-128-CTR（未配对会话）。 */
        val cipher: StreamFrameCipher,
    )

    /**
     * iAP 隧道（type-130 DataStream，对照 DiPlay IapTunnel）：现代 CarPlay 的 iAP2
     * EA 数据通道——**车机→手机的 iAP2 消息（含触摸 HID）走这条加密 TCP**，
     * 手机→车机走事件通道 iAPSendMessage 命令（[sendIap]）。
     * 线格式：ChaCha 帧（2B LE 长度作 AAD + 密文 + 16B tag，nonce=8B LE 计数器，
     * 密钥 = HKDF(shared, "DataStream-Salt$seed", "DataStream-Output-Encryption-Key")）
     * ⊃ APTransportPackage（4B BE 总长，32B 头，偏移 16 处 type="comm"）→ body = iAP2 消息。
     */
    inner class IapTunnelClient(
        val socket: Socket,
        private val readKey: ByteArray,
        private val logPrefix: String = "TUNNEL",
        private val writeKey: ByteArray = readKey,
    ) {
        @Volatile
        var messageCount = 0
            private set

        /** 车机→手机 iAP2 消息回调（CSM 帧字节）。 */
        var onIapMessage: ((Iap2Csm.Frame) -> Unit)? = null

        private val parser =
            Iap2Csm
                .Parser()

        private val writeLock = Any()
        private var writeCounter = 0L
        private var writeFailureLogged = false

        /**
         * 手机→接收端方向（隧道）写入：DiPlay 的隧道链路引擎**只从 TCP socket 读**
         * （AirPlayIapTunnelStream 的 inbound=IapTunnel/TCP，outbound=事件通道），
         * 因此发送端必须把 iAP2 链路字节以「ChaCha 帧（2B LE 长度作 AAD + 密文 + 16B tag）
         * ⊃ APTransportPackage（4B BE 总长、偏移 16 处 type="comm"）」写进该 socket。
         * 密钥与读取方向同源（OUTPUT 标签 = 手机→接收端方向，2026-08 对照源码确认）。
         * 返回是否写出（socket 关闭/异常返回 false，调用方仅记录一次）。
         */
        fun writeIapBytes(bytes: ByteArray): Boolean {
            if (socket.isClosed || !socket.isConnected || bytes.isEmpty()) return false
            return try {
                val size = TUNNEL_PACKAGE_HEADER_BYTES + bytes.size
                val plain = ByteArray(size)
                plain[0] = (size ushr 24).toByte()
                plain[1] = (size ushr 16).toByte()
                plain[2] = (size ushr 8).toByte()
                plain[3] = size.toByte()
                plain[16] = 'c'.code.toByte()
                plain[17] = 'o'.code.toByte()
                plain[18] = 'm'.code.toByte()
                plain[19] = 'm'.code.toByte()
                bytes.copyInto(plain, TUNNEL_PACKAGE_HEADER_BYTES)
                val aad =
                    byteArrayOf(
                        (size and 0xFF).toByte(),
                        ((size ushr 8) and 0xFF).toByte(),
                    )
                // 计数器自增必须与写 socket 同锁：ChaCha nonce 乱序 = 对端解密失败
                synchronized(writeLock) {
                    val sealed =
                        AirPlayCrypto.chachaSeal(
                            writeKey,
                            AirPlayCrypto.nonce64(writeCounter++),
                            plain,
                            aad,
                        )
                    val output = socket.getOutputStream()
                    output.write(aad)
                    output.write(sealed)
                    output.flush()
                }
                writeFailureLogged = false
                true
            } catch (error: IOException) {
                if (!writeFailureLogged) {
                    writeFailureLogged = true
                    log("$logPrefix: 写出失败 - ${error.message}")
                }
                false
            }
        }

        fun startReading() {
            Thread({
                val input = socket.getInputStream()
                var pending = ByteArray(0)
                var plaintext = ByteArray(0)
                val buffer = ByteArray(16 * 1024)
                try {
                    while (socket.isClosed == false) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        pending += buffer.copyOf(count)
                        val decrypted = decryptFrames(pending)
                        pending = decrypted.second
                        plaintext += decrypted.first
                        plaintext = parsePackages(plaintext)
                    }
                    log("$logPrefix: 通道关闭（EOF），共 $messageCount 条 iAP2 消息")
                } catch (error: IOException) {
                    log("$logPrefix: 读取结束 - ${error.message}")
                }
            }, "iap-tunnel-reader").apply {
                isDaemon = true
                start()
            }
        }

        /** ChaCha 帧解密（与 ControlCipher 同帧格式，独立计数器/密钥）。 */
        private fun decryptFrames(buffer: ByteArray): Pair<ByteArray, ByteArray> {
            val output = ArrayList<ByteArray>()
            var offset = 0
            while (buffer.size - offset >= 2) {
                val length = (buffer[offset].toInt() and 0xFF) or ((buffer[offset + 1].toInt() and 0xFF) shl 8)
                val frameLength = 2 + length + 16
                if (buffer.size - offset < frameLength) break
                val aad = buffer.copyOfRange(offset, offset + 2)
                val sealed = buffer.copyOfRange(offset + 2, offset + frameLength)
                val plain =
                    AirPlayCrypto.chachaOpen(
                        readKey,
                        AirPlayCrypto.nonce64(tunnelReadCounter++),
                        sealed,
                        aad,
                    )
                output += plain
                offset += frameLength
            }
            val rest = buffer.copyOfRange(offset, buffer.size)
            return if (output.isEmpty()) ByteArray(0) to rest else output.reduce { a, b -> a + b } to rest
        }

        /** APTransportPackage 解析：4B BE 总长，32B 头，偏移 16 type="comm" → body=iAP2。 */
        private fun parsePackages(buffer: ByteArray): ByteArray {
            var offset = 0
            while (buffer.size - offset >= 32) {
                val size =
                    ((buffer[offset].toInt() and 0xFF) shl 24) or
                        ((buffer[offset + 1].toInt() and 0xFF) shl 16) or
                        ((buffer[offset + 2].toInt() and 0xFF) shl 8) or
                        (buffer[offset + 3].toInt() and 0xFF)
                if (size < 32 || buffer.size - offset < size) break
                val messageType = String(buffer, offset + 16, 4, Charsets.US_ASCII)
                if (messageType == "comm") {
                    val body = buffer.copyOfRange(offset + 32, offset + size)
                    onIapBytes(body)
                }
                offset += size
            }
            return buffer.copyOfRange(offset, buffer.size)
        }

        private fun onIapBytes(bytes: ByteArray) {
            messageCount++
            val frames = parser.offer(bytes)
            for (frame in frames) {
                // hex 格式化有成本：只在真要打日志的分支里做（此前每条消息都先算一遍）
                if (messageCount <= 20) {
                    val hex = bytes.joinToString(" ") { "%02x".format(it) }
                    log(
                        "$logPrefix: iAP2 msg #$messageCount id=0x${frame.messageId.toString(16)} " +
                            "(${Iap2MessageIds.nameOf(frame.messageId)}) body=${frame.body.size}B " +
                            "hex=${hex.take(160)}",
                    )
                } else if (messageCount % 100 == 0) {
                    log("$logPrefix: iAP2 msg #$messageCount id=0x${frame.messageId.toString(16)} body=${frame.body.size}B")
                }
                onIapMessage?.invoke(frame)
            }
        }

        private var tunnelReadCounter = 0L
    }

    /**
     * SETUP type-130 iAP 隧道并连接车机 dataPort。失败返回 null（会话继续，触摸不可用）。
     * 手机→车机方向用 [sendIap]（事件通道 iAPSendMessage）。
     */
    fun runIapTunnel(sessionKey: ByteArray?): IapTunnelClient? {
        // 隧道 socket 用 DataStream 密钥加密，未配对会话没有共享密钥可派生 → 跳过。
        if (sessionKey == null) {
            log("TUNNEL: 未配对会话没有共享密钥——跳过 iAP 隧道（触摸不可用）")
            return null
        }
        if (stagedReceiverCompatibility().skipIapTunnel) {
            log("TUNNEL: 接收端兼容策略跳过 type-130——不 SETUP iAP 隧道")
            return null
        }
        val host = receiverHost() ?: return null
        val seed = (System.currentTimeMillis() % 0x7FFF_FFFFL) + 1L
        val connectionId = java.security.SecureRandom().nextLong() and Long.MAX_VALUE or 1L
        val body =
            BinaryPlist.encode(
                linkedMapOf(
                    "streams" to
                        listOf(
                            linkedMapOf<String, Any?>(
                                "type" to 130L,
                                "clientTypeUUID" to IAP_DATASTREAM_UUID,
                                "seed" to seed,
                                "streamConnectionID" to connectionId,
                            ),
                        ),
                ),
            )
        val (statusLine, responseBody) =
            try {
                request(
                    "SETUP",
                    "/",
                    body,
                    contentType = "application/x-apple-binary-plist",
                    resolveSessionUri = false,
                )
            } catch (error: IOException) {
                log("TUNNEL: SETUP 失败 - ${error.message}")
                return null
            }
        if (!statusLine.contains("200")) {
            log("TUNNEL: SETUP 应答 [$statusLine]（响应头：${lastResponseHeadOfRequest()}）")
            return null
        }
        val root =
            try {
                BinaryPlist.parse(responseBody) as? Map<*, *>
            } catch (_: IllegalArgumentException) {
                null
            } ?: run {
                log("TUNNEL: SETUP 应答解析失败")
                return null
            }
        val streams = root["streams"] as? List<*>
        val stream = streams?.firstOrNull() as? Map<*, *>
        val dataPort = ((stream?.get("dataPort") as? Long) ?: 0L).toInt() and 0xFFFF
        if (dataPort == 0) {
            log("TUNNEL: SETUP 应答无 dataPort（streams=$streams）")
            return null
        }
        val key =
            AirPlayCrypto.hkdfSha512(
                sessionKey,
                "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII),
                "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
            )
        val tcp =
            try {
                Socket()
            } catch (error: IOException) {
                return null
            }
        return try {
            tcp.tcpNoDelay = true
            tcp.connect(java.net.InetSocketAddress(host, dataPort), 5_000)
            log("TUNNEL: ✓ iAP 隧道已建立 $host:$dataPort（seed=$seed）")
            val client = IapTunnelClient(tcp, key)
            client.startReading()
            iapTunnel = client
            client
        } catch (error: IOException) {
            log("TUNNEL: TCP 连接失败 - ${error.message}")
            runCatching { tcp.close() }
            null
        }
    }

    /**
     * 隧道客户端引用（DiPlay 形态）：事件通道虚拟链路（[VirtualIap2Link]）的**出站方向**
     * 必须写进 type-130 TCP（DiPlay 的隧道链路引擎只从 TCP 读；其出站走事件通道，
     * 与我们被动接收一致）。无隧道（Audi 事件通道形态）时出站继续走事件通道 [sendIap]。
     */
    @Volatile
    private var iapTunnel: IapTunnelClient? = null

    private var sendIapCount = 0

    /**
     * 手机→车机 iAP2 消息：事件通道 iAPSendMessage 命令（对照 DiPlay sendIapMessage，
     * params 信封 + data 字节，catplay CommandIApSendMessage 同款）。
     */
    fun sendIap(data: ByteArray): Boolean = sendIapForGeneration(data, connectionEpoch)

    private fun sendIapForGeneration(
        data: ByteArray,
        epoch: Long,
    ): Boolean {
        val sent =
            postEventCommand(
                linkedMapOf(
                    "type" to "iAPSendMessage",
                    "params" to linkedMapOf<String, Any?>("data" to data),
                ),
                allowDuringStop = stopIapTransmissions.get() != null,
                expectedEpoch = epoch,
            )
        sendIapCount++
        if (sendIapCount <= 10) {
            log(
                "IAPLINK: tx(事件通道) ${data.size}B ok=$sent hex=" +
                    data.joinToString(" ") { "%02x".format(it) }.take(120),
            )
        }
        return sent
    }

    // ---- 事件通道上的虚拟 iAP2 链路 ----
    //
    // 奥迪实测（2026-10-11）：车机通过 iAPSendMessage 发来 iAP2 链路层 marker
    // （ff 55 02 00 ee 10）——它在事件通道上开了一条虚拟 iAP2 链路（type-130 TCP
    // 被车机拒绝：200 但无 dataPort）。EA 数据（触摸 HID）走这条链路。
    // 复用 [com.mcarplay.app.iap2.Iap2LinkEngine] 完成握手与帧收发。

    @Volatile
    private var iapLink: VirtualIap2Link? = null

    /**
     * 车机媒体键回调（方向盘/面板的上一曲、下一曲）。
     *
     * 通路：事件通道 → iAPSendMessage → iAP2 控制会话 `0x6802 AccessoryHIDReport`
     * → [ConsumerKeys] 映射成 Android KeyEvent → 本回调。由 SessionController 注入
     * `dispatchMediaKey`（与 HID 直投那条路合并处理）。
     */
    var onMediaKey: ((Int) -> Unit)? = null

    /** 导航键（iDrive 旋钮/四向拨杆）：需要虚拟屏焦点，由会话层注入 DPAD。 */
    var onNavKey: ((Int) -> Unit)? = null

    /** 语音键（由自定义 HID 校准触发）。 */
    var onVoiceKey: (() -> Unit)? = null

    /** iAP2 0x6802 原始 HID 报文学习与自定义规则旁路。 */
    var onHidFrame: ((RawHidFrame) -> HidCalibrationResult)? = null

    /**
     * MIB3 隧道控制会话完成（auth+burst 已发）回调：宿主据此调度 modesChanged
     * 资源重申 burst（AADisplay r17 时序 +1.5/4/12/30s）。082446 定谳：不重申的
     * 话车机全程健康却永不切到 CarPlay 画面。
     */
    var onTunnelControlSessionComplete: (() -> Unit)? = null

    /**
     * 连接里程碑（TCP 连通、pair-setup/verify、auth-setup、SETUP、RECORD）回调，由宿主记到本轮诊断；
     * 每项只看首次，重复到达由时间线忽略。detail 只放固定描述，不放地址。
     */
    @Volatile
    var onMilestone: ((ConnectionMilestone, String) -> Unit)? = null

    internal var onSavedPairingIssue: ((String) -> Unit)? = null

    /** 提供仅限本条记录的清除操作，由可见界面获得用户确认后执行。 */
    internal var onSavedPairingResetAvailable: ((forget: () -> Boolean) -> Unit)? = null

    internal var onControlChannelClosed: (() -> Unit)? = null

    private fun milestone(
        reached: ConnectionMilestone,
        detail: String = "",
    ) {
        runCatching { onMilestone?.invoke(reached, detail) }
    }

    /**
     * 事件通道 iAP2 控制链路是否已开始协商：主动 detect 在 armMib3 时置位；被动模式只在
     * 车机自己的 marker 触发协商后置位。已开始但控制会话没完成就被拆 = 链路看门狗，
     * 与音频档位无关；未收到 marker 的被动会话保持 false。
     */
    @Volatile
    var controlIapLinkArmed: Boolean = false
        private set

    /** MIB3 控制会话是否完成过（auth+burst 已发）。 */
    @Volatile
    var mib3ControlSessionDone: Boolean = false
        private set

    private class NowPlayingSnapshot(
        val state: NowPlayingState?,
        val artworkJpeg: ByteArray?,
        val artworkKey: String?,
    )

    @Volatile
    private var latestNowPlaying: NowPlayingSnapshot? = null

    @Volatile
    private var latestRouteGuidance: RouteGuidance? = null

    /** 车机通过 `0x5003 SetNowPlayingInformation` 请求调整播放进度（毫秒）。 */
    override var onNowPlayingSeek: ((Long) -> Unit)? = null

    /** 更新当前正在播放的媒体状态与封面，供 iAP2 媒体管线推送。 */
    override fun updateNowPlaying(
        state: NowPlayingState?,
        artworkJpeg: ByteArray?,
        artworkKey: String?,
    ) {
        latestNowPlaying = NowPlayingSnapshot(state, artworkJpeg, artworkKey)
        iapLink?.updateNowPlaying(state, artworkJpeg, artworkKey)
    }

    /** 更新当前导航引导信息，供 iAP2 导航管线推送。 */
    override fun updateRouteGuidance(guidance: RouteGuidance?) {
        latestRouteGuidance = guidance
        iapLink?.updateRouteGuidance(guidance)
    }

    /** 内容未变时补发当前导航快照（仅 CarWith HUD 周期刷新入口调用）。 */
    override fun refreshRouteGuidance() {
        iapLink?.refreshRouteGuidance()
    }

    /** 虚拟链路唯一实例（出站路由/三形态语义见 [VirtualIap2Link]）。 */
    private fun obtainIapLink(): VirtualIap2Link {
        val link =
            iapLink ?: synchronized(this) {
                iapLink ?: run {
                    val epoch = connectionEpoch
                    // C3-3：一次判定同时锁定实验开关与持久化 Context；关闭时必须传 null，
                    // 旧隧道 MfiLengthMemory 路径才能保持历史进程内语义。
                    val tunnelMemory = CompatibilityMemory.tunnelMfiExperiment(context)
                    VirtualIap2Link(
                        log = { line -> log(line) },
                        sendEventIap = { data -> sendIapForGeneration(data, epoch) },
                        sendControlIap = { data -> postControlIap(data, expectedEpoch = epoch) },
                        tunnelWriter = {
                            if (connectionEpoch == epoch &&
                                socket?.isClosed == false &&
                                (!sessionStopping || stopIapTransmissions.get() != null)
                            ) {
                                iapTunnel
                            } else {
                                null
                            }
                        },
                        alive = { isSessionAlive(epoch) },
                        // C3-3：只在实验开启时把 Context 交给隧道记忆，并把宿主停止与普通
                        // 链路失败区分；默认关闭时仍走原 MfiLengthMemory 进程内路径。
                        mfiContext = tunnelMemory.context,
                        memoryScopeOverride = tunnelMemory.enabled,
                        sessionCancelled = { sessionStopping },
                        compatibility = ::stagedReceiverCompatibility,
                        deviceUuid = { DeviceIdentity.iap2DeviceUuid(setupDeviceId()) },
                    ).also { created ->
                        created.pinnedMfiLength = stagedReceiverCompatibility().pinnedMfiChallengeLength
                        created.onMediaKey = { keyCode ->
                            if (iapLink === created && isSessionAlive(epoch)) onMediaKey?.invoke(keyCode)
                        }
                        created.onNavKey = { keyCode ->
                            if (iapLink === created && isSessionAlive(epoch)) onNavKey?.invoke(keyCode)
                        }
                        created.onNowPlayingSeek = { posMs ->
                            if (iapLink === created && isSessionAlive(epoch)) onNowPlayingSeek?.invoke(posMs)
                        }
                        latestNowPlaying?.let { snapshot ->
                            created.updateNowPlaying(snapshot.state, snapshot.artworkJpeg, snapshot.artworkKey)
                        }
                        latestRouteGuidance?.let { guidance ->
                            created.updateRouteGuidance(guidance)
                        }
                        created.onVoiceKey = {
                            if (iapLink === created && isSessionAlive(epoch)) onVoiceKey?.invoke()
                        }
                        created.onHidFrame = { frame ->
                            if (iapLink === created && isSessionAlive(epoch)) {
                                onHidFrame?.invoke(frame) ?: HidCalibrationResult.PassThrough
                            } else {
                                HidCalibrationResult.PassThrough
                            }
                        }
                        created.onControlLinkStarted = {
                            synchronized(this) {
                                if (iapLink === created && isSessionAlive(epoch)) controlIapLinkArmed = true
                            }
                        }
                        created.onAuthenticationComplete = {
                            synchronized(this) {
                                if (iapLink === created && isSessionAlive(epoch)) networkIapAuthenticated = true
                            }
                        }
                        created.onControlSessionComplete = {
                            val current =
                                synchronized(this) {
                                    (iapLink === created && isSessionAlive(epoch)).also { if (it) mib3ControlSessionDone = true }
                                }
                            if (current) onTunnelControlSessionComplete?.invoke()
                        }
                        iapLink = created
                    }
                }
            }
        link.begin()
        return link
    }

    /** 车机 iAPSendMessage 字节入口（SessionController 事件命令处理器调用）。 */
    fun onIapEventBytes(data: ByteArray) {
        if (sessionStopping || socket?.isClosed != false) return
        obtainIapLink().onCarBytes(data)
    }

    /**
     * 屏幕流 SETUP 后准备事件通道 iAP2：只有已核验画像才主动经控制通道发一次 DETECT；
     * 其余接收端只等待它自己的 marker。明文会话（pre-HomeKit 老车机）没有此语义，跳过。
     */
    private fun prepareVirtualIapLinkAfterScreenSetup() {
        if (cipher == null) return
        if (iapTunnel != null) return // DiPlay 隧道形态：不需要（也不该）布防
        val generation = linkGeneration ?: ReceiverProfile.LinkGeneration.EVENT_LINK
        val link = obtainIapLink()
        link.setGeneration(generation)
        val compatibility = stagedReceiverCompatibility()
        if (compatibility.waitForVirtualIapProbe) {
            log("IAPLINK: XT5 V7 屏幕就绪，仅响应车机发来的探测")
            link.replyWhenProbed { if (iapLink === link) controlIapLinkArmed = true }
        } else if (compatibility.probeControlIapAfterScreenSetup) {
            link.armMib3()
            controlIapLinkArmed = true
        } else {
            link.prepareForReceiverMarkers()
        }
    }

    /**
     * 控制通道 iAPSendMessage 出站（MIB3）：手机侧 iAP2 链路帧**必须**走 RTSP 控制
     * 连接上的 POST /command——写在事件通道上时 MIB3 根本不读（DiPlay 宽容，奥迪
     * 不宽容；AADisplay Frida 结论）。串行执行器：不阻塞链路节拍线程，与
     * /feedback 心跳共用 request() 的 CSeq/写锁（线程安全设计见 AirPlayClient）。
     */
    private val controlIapTx =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "mib3-iap-tx").apply { isDaemon = true }
        }
    private var controlIapCount = 0

    /** 仅允许有序断开的 iAP 帧穿过 STOPPING，普通迟到帧仍被拒绝。 */
    private val stopIapTransmissions = ThreadLocal<MutableList<java.util.concurrent.Future<Boolean>>>()

    internal fun sendOrderlyIapAnnouncement(send: () -> Boolean): Boolean =
        sendOrderlyIapAnnouncement(TEARDOWN_TIMEOUT_MILLIS.toLong(), send)

    internal fun sendOrderlyIapAnnouncement(
        timeoutMillis: Long,
        send: () -> Boolean,
    ): Boolean {
        val pending = mutableListOf<java.util.concurrent.Future<Boolean>>()
        stopIapTransmissions.set(pending)
        val submitted =
            try {
                send()
            } finally {
                stopIapTransmissions.remove()
            }
        if (!submitted) return false
        return pending.all { future ->
            try {
                future.get(timeoutMillis.coerceAtLeast(1L), java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                future.cancel(true)
                Thread.currentThread().interrupt()
                false
            } catch (_: java.util.concurrent.TimeoutException) {
                future.cancel(true)
                false
            } catch (_: java.util.concurrent.ExecutionException) {
                false
            }
        }
    }

    fun postControlIap(
        frame: ByteArray,
        expectedEpoch: Long = connectionEpoch,
    ) {
        val stopTransmissions = stopIapTransmissions.get()
        val epoch =
            synchronized(this) {
                if (expectedEpoch != connectionEpoch || socket?.isClosed != false || (sessionStopping && stopTransmissions == null)) return
                connectionEpoch
            }
        val completion =
            controlIapTx.submit(
                java.util.concurrent.Callable {
                    try {
                        val body =
                            BinaryPlist.encode(
                                linkedMapOf(
                                    "type" to "iAPSendMessage",
                                    "params" to linkedMapOf<String, Any?>("data" to frame),
                                ),
                            )
                        val (statusLine, reply) =
                            request(
                                "POST",
                                "/command",
                                body,
                                timeoutMillis = if (stopTransmissions != null) TEARDOWN_TIMEOUT_MILLIS else 10_000,
                                contentType = "application/x-apple-binary-plist",
                                expectedEpoch = epoch,
                                allowDuringStop = stopTransmissions != null,
                            )
                        controlIapCount++
                        val head =
                            "IAPLINK: tx(控制通道) #$controlIapCount ${frame.size}B [$statusLine]" +
                                (if (reply.isEmpty()) "" else " resp=${reply.size}B hex=" + hexPrefix(reply))
                        if (controlIapCount <= 10 || controlIapCount % 50 == 0 || reply.isNotEmpty()) {
                            log(head)
                        }
                        // 车机可能把链路字节直接塞在应答体里（而不是另发事件通道）：认出来就喂给
                        // 链路引擎，别让它白躺在响应里。
                        val currentLink = synchronized(this) { if (isSessionAlive(epoch)) iapLink else null }
                        if (currentLink != null && reply.isNotEmpty() && looksLikeIapLink(reply)) {
                            log("IAPLINK: 控制通道应答内含链路字节 ${reply.size}B → 喂给链路引擎")
                            currentLink.onCarBytes(reply)
                        }
                        connectionEpoch == epoch && statusLine.contains("200")
                    } catch (error: IOException) {
                        log("IAPLINK: 控制通道 POST 失败 - ${error.message}")
                        false
                    }
                },
            )
        stopTransmissions?.add(completion)
    }

    /** 应答体的十六进制前缀（诊断用，截断到 24 字节）。 */
    private fun hexPrefix(
        bytes: ByteArray,
        limit: Int = 24,
    ): String = bytes.take(limit).joinToString(" ") { "%02x".format(it) } + if (bytes.size > limit) "…" else ""

    /**
     * 报文全量十六进制（故障取证用）：默认最多 480 字节、每行 48 字节。
     * 排查车机 plist 解不出来时，只给 24 字节前缀看不到出错的对象，必须给全文。
     */
    private fun hexDump(
        bytes: ByteArray,
        limit: Int = 480,
        perLine: Int = 48,
    ): String {
        if (bytes.isEmpty()) return "（空）"
        val shown = minOf(bytes.size, limit)
        val builder = StringBuilder(shown * 3)
        var index = 0
        while (index < shown) {
            if (index > 0) builder.append("\n    ")
            val end = minOf(index + perLine, shown)
            for (position in index until end) {
                builder.append("%02x".format(bytes[position]))
                if (position != end - 1) builder.append(' ')
            }
            index = end
        }
        if (bytes.size > shown) builder.append(" …（共 ${bytes.size}B，只显示前 $shown）")
        return builder.toString()
    }

    /** 应答体是否是 iAP2 链路帧（marker 0xFF55 / 同步包 0xFF5A）。 */
    private fun looksLikeIapLink(bytes: ByteArray): Boolean =
        bytes.size >= 6 &&
            bytes[0] == 0xFF.toByte() &&
            (bytes[1] == 0x5A.toByte() || bytes[1] == 0x55.toByte())

    /** 音频流协商结果（RTP over UDP；密钥同视频流规则，盐用音频连接 ID）。 */
    class AudioStreamInfo(
        val streamConnectionId: Long,
        val dataPort: Int,
        val controlPort: Int,
        val streamKey: ByteArray,
        /** 协商出的采样率（Hz）：按车机声明选择，AudioSender 必须用同一值采集。 */
        val sampleRate: Int = 48_000,
    )

    /** plist 端口是 u16 但以 2 字节有符号整数编码（>32767 读出为负），按位掩出真实值。 */
    private fun portOf(value: Any?): Int = ((value as? Long) ?: 0L).toInt() and 0xFFFF

    private companion object {
        /** 主屏视频流类型（对照接收端 STREAM_TYPE_MAIN_SCREEN；100 是音频、130 是数据/iAP 隧道）。 */
        const val SCREEN_STREAM_TYPE = 110L

        /** 主音频流类型（DiPlay STREAM_TYPE_MAIN_AUDIO；PCM 通路）。 */
        const val AUDIO_STREAM_TYPE = 100L

        /** SETUP `macAddress` 占位（catplay 同款）；只有已登记的车机才换成真实 Wi-Fi 地址。 */
        const val PLACEHOLDER_WIFI_MAC = "aa:bb:cc:dd:ee:ff"

        /** GM A2LL 平台型号（凯迪拉克 CT5 33 英寸）；只匹配 0x1D01 自报的 model。 */
        private val A2LL_MODEL = Regex("A2[A-Z0-9]{2}")

        /** 有序断开各步间隔：真 iPhone 0x4E0D→屏幕流 TEARDOWN 约 130 ms、→会话 TEARDOWN 约 220 ms。 */
        const val ORDERLY_STOP_STEP_MILLIS = 150L

        /** 单个 TEARDOWN 等应答上限：车机不回也不能把用户的断开拖住。 */
        const val TEARDOWN_TIMEOUT_MILLIS = 1_500

        /**
         * 高质量主音频流类型（catplay `StreamType::MainHighAudio`）。
         *
         * 部分车机（2026-10-20 Honda HFT / Alpine 8A250-30A 实测）的**真媒体通路**在这条：
         * `type=102 media` 只声明 AAC-LC，而 `type=100 media` 只声明 PCM——往 100 推 PCM
         * 时车机 SETUP 回 200、给 dataPort，却不消费（`/feedback` 的 sampleTime 恒 0），
         * 约 6.5s 后把整条会话拆掉。
         */
        const val AUDIO_STREAM_TYPE_MAIN_HIGH = 102L

        /** 音频格式位：PCM 48000Hz 16bit 立体声（catplay AudioFormat 定义 1<<15）。 */
        const val AUDIO_FORMAT_PCM_48K_STEREO = 1L shl 15

        /** 音频格式位：PCM 44100Hz 16bit 立体声（1<<11；48k 不可用时的回退）。 */
        const val AUDIO_FORMAT_PCM_44K_STEREO = 1L shl 11

        /** AAC-LC 44100Hz 立体声（1<<22；catplay `AAC_LC_44100_STEREO`）。 */
        const val AUDIO_FORMAT_AAC_LC_44K_STEREO = 1L shl 22

        /** AAC-LC 48000Hz 立体声（1<<23；catplay `AAC_LC_48000_STEREO`）。 */
        const val AUDIO_FORMAT_AAC_48K_STEREO = 1L shl 23

        /**
         * 媒体音频通道的 audioType（真 iPhone 媒体音频走这条）。
         * 具体选哪个由 [negotiateAudio] 按车机 /info 的 audioFormats 决定——这里只是
         * 「有 media 档时优先」的判据与其在 /info 缺失时的协议基线值。
         */
        const val AUDIO_TYPE_MEDIA = "media"

        /**
         * 音频延迟兜底值（ms）：车机 /info 的 audioLatencies 里没给 outputLatencyMicros 时用。
         * catplay 注释：AirPlay 推流最低 250ms 才稳定（clamp 32..2000）——兜底取 250。
         */
        const val AUDIO_LATENCY_FALLBACK_MS = 250L

        /** 车机音量 ≤ 这个值（dB）视为静音位（AirPlay 里 -144 约等于全静音）。 */
        private const val MUTE_THRESHOLD_DB = -100f

        /** 检测到静音位时抬到的音量（dB，0=最大；-25 属于中等偏小，不至于炸响）。 */
        private const val SAFE_VOLUME_DB = -25.0f

        /** 解析 `volume: -12.345678` 这类文本参数。 */
        private val VOLUME_REGEX = Regex("volume:\\s*(-?[0-9.]+)")

        /**
         * SETUP 里的 iPhone 能力清单（接收端按「车机支持 ∩ 提议」计算 enabledFeatures，
         * 缺失的能力整个功能被关——2026-10-11 奥迪实测：videoPlayback 单独提议时
         * 视频管线未启用、屏幕流 400）。清单对照 catplay 真车发送端；`hevc` 默认撤回，
         * 只有真实具备 HEVC 输出能力的路径才可显式提议。
         */
        val CONTROLLER_FEATURES =
            listOf(
                "uiContext",
                "viewAreas",
                "cornerMasks",
                "focusTransfer",
                "h.264Level5.1",
                "mainBuffered",
                "altScreen",
                "enhancedSiri",
                "hevc",
                "sessionManagement",
                "logTransfer",
                "iAPChannel",
                "vehicleStateProtocol",
                "videoPlayback",
            )

        /** 等车机打开 AirPlay 窗口的总时长（用户在车机上点手机图标的等待窗口）。 */
        private const val PAIRING_WINDOW_MILLIS = 120_000L

        /** 候选竞速总预算：只覆盖并行 socket + 身份探测，配对握手仍在胜者上单独执行。 */
        private const val ENDPOINT_CANDIDATE_RACE_BUDGET_MS = 2_000L

        /** 配对重试期间调用 [retryTick] 的间隔（次）：每轮回 2s，10 次 ≈ 每 20s 重新公告一次。 */
        private const val RETRY_TICK_ATTEMPTS = 10

        /**
         * 接收端明确回「没有这个接口」的 HTTP 状态。命中即判定为 pre-HomeKit 老车机，
         * 立刻转明文会话，不再把 120s 配对窗口空跑完。
         */
        private val PAIRING_UNSUPPORTED_STATUS = listOf("404", "405", "455", "501")

        /** 发送端自报的 AirPlay 版本（catplay 真车验证值，iOS 15.0.2 时代；勿用车机的版本）。 */
        private const val SENDER_SOURCE_VERSION = "566.25.21"

        /** auth-setup 应答上限：iPhone 实测车机签名约 0.4 s；不能拖到车机 30 s 连接看门狗。 */
        private const val AUTH_SETUP_TIMEOUT_MILLIS = 10_000

        /** 会话 SETUP `name` 与 `X-Apple-Client-Name` 共用的客户端名。 */
        private const val SENDER_CLIENT_NAME = "iPhone"

        /**
         * UDP keepAlive 间隔。catplay 用 10s，但那是它自家接收端的口径；真车（奥迪
         * MMI 3315）看门狗同为 10s，等长即必输（sleep 抖动让心跳晚 1ms 到）。2s
         * 在同一个看门狗窗口内留出多次发送机会。
         */
        private const val KEEPALIVE_INTERVAL_MS = 2_000L

        /** 读线程结束/连接关闭时投递给等待者的哨兵状态行（非真实 RTSP 应答）。 */
        private const val RTSP_CLOSED_MARK = "__closed__"

        /** 屏幕流延迟（catplay c2a car_manager 实测值）。 */
        private const val SCREEN_LATENCY_MS = 25L

        /** iAP DataStream 的 clientTypeUUID（DiPlay IAP_DATASTREAM_UUID，真 iPhone 同款）。 */
        private const val IAP_DATASTREAM_UUID = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2"

        /** 隧道 APTransportPackage 头长（4B BE 总长 + 12B 保留 + 4B type="comm" + 12B 保留）。 */
        private const val TUNNEL_PACKAGE_HEADER_BYTES = 32

        private val recordOrder = AtomicLong()
        private val EVENT_CSEQ_REGEX = Regex("CSeq:\\s*(\\d+)", RegexOption.IGNORE_CASE)
        private val CONTROL_STATUS = Regex("""(?:RTSP|HTTP)/[0-9]+\.[0-9]+ ([1-5][0-9]{2})(?: [\t\x20-\x7e\x80-\xff]*)?""")
        private val CONTROL_REQUEST = Regex("""[!#$%&'*+.^_`|~0-9A-Za-z-]+ [^ \t\r\n]+ ((?:RTSP|HTTP)/[0-9]+\.[0-9]+)""")
    }

    /**
     * SETUP：协商主音频流（type 100，RTP over UDP）。
     *
     * 线格式与视频同族但传输不同：接收端在应答里开 **UDP** dataPort/controlPort，
     * 手机把 PCM 帧按 [AudioSender] 的格式发过去。密钥 = HKDF(shared,
     * "DataStream-Salt<音频 connId>", "DataStream-Output-Encryption-Key")。
     *
     * 字段按 catplay 发送端（`StreamDescriptionAudio::new`）对齐：
     *  - `audioLatencyMs` 必填（接收端会读；漏发会让严格实现拆会话）
     *  - `audioType` **按车机 /info 声明协商**（见 [negotiateAudio]）：媒体音频优先
     *    `media` 通道；曾经写死 `compatibility` 时车机接受 SETUP、给端口、照收包，
     *    但不接入播放通路（无声）——这是 2026-10-17 的主根因之一
     *  - `streamConnectionID` 用随机正 i64（catplay 同款 `rand::random::<u64>()`）：时间戳
     *    余数在短时间重连时会撞号
     *  - 不额外 GET /info（实测多花 ~2.5s；/info 已在握手阶段拉过并缓存复用）
     *
     * 格式：优先 PCM 48k 立体声（bit15），车机只声明 44.1k 时退 bit11；采样率下发给
     * [AudioSender] 保持一致。
     */
    fun runAudioStream(
        sharedSecret: ByteArray,
        profile: AudioProfile,
        tuning: AudioTuning = AudioTuning.RAW_SPF,
        expectedEpoch: Long = connectionEpoch,
    ): AudioStreamInfo? {
        // 档位由调用方按「车机 /info 声明的候选 + 本车机历史记忆」选定后传进来：
        // 同一台车机上不同 audioType 档位的可用性完全不同（见 AudioProfile 注释），
        // 单档失败就换下一档，而不是每次连接都盲试同一档。
        val negotiation = profile
        log(
            "AIRPLAY: 音频协商 → audioType=${profile.audioType} " +
                "format=0x${profile.formatBit.toString(16)} ${profile.sampleRate}Hz " +
                "latency=${profile.latencyMs}ms（档位=${profile.label}，" +
                "封装=${tuning.detail}）",
        )
        // 随机正 i64：BinaryPlist 按有符号整数编码，掩掉符号位避免负数
        val connectionId = (SecureRandom().nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)
        // spf 取值：AAC 一帧 1024 采样；PCM 与发送端每包 352 帧保持一致
        val spfValue =
            tuning.spf?.let {
                if (profile.codec == AudioCodec.AAC_LC) it.toLong() else AudioSender.SAMPLES_PER_PACKET.toLong()
            }
        val body =
            BinaryPlist.encode(
                linkedMapOf(
                    "streams" to
                        listOf(
                            linkedMapOf<String, Any?>().apply {
                                put("type", profile.streamType)
                                put("streamConnectionID", connectionId)
                                put("audioFormat", negotiation.formatBit)
                                put("audioType", negotiation.audioType)
                                put("audioLatencyMs", negotiation.latencyMs)
                                // 与 catplay 发送端（StreamDescriptionAudio::new）逐字段对齐：
                                // input=false（只下行，无麦克风上行）、
                                // supportsRTPPacketRedundancy=false（我们不打包冗余帧）。
                                // 缺这两个布尔时部分严格实现的接收端会按「未声明=不支持」处理，
                                // 在音频通路初始化阶段就放弃该流。
                                put("input", false)
                                put("supportsRTPPacketRedundancy", false)
                                put("supportsHighAccuracyTimestamps", tuning.highAccuracyTimestamps)
                                // spf = 每包样本帧数：AAC 一帧 1024，PCM 走 352。
                                // 2026-10-20 Honda 实测：不声明 spf 时车机照样收包并按 44.1k
                                // 实时消费，但喇叭无声——「按固定 SPF 排播」的实现需要这个值。
                                spfValue?.let { put("spf", it) }
                            },
                        ),
                ),
            )
        val host = endpoint.ipAddresses.firstOrNull() ?: "receiver"
        val startedAt = SystemClock.uptimeMillis()
        val (statusLine, responseBody) =
            try {
                request(
                    "SETUP",
                    "rtsp://$host:${endpoint.airPlayPort}/",
                    body,
                    // 8s：奥迪音频 SETUP 实测可能耗时 ~2.7s（车机侧资源仲裁）；异步读线程
                    // 保证等待期间 feedback 心跳照常发送，长等待不再触发车机看门狗
                    timeoutMillis = 8_000,
                    contentType = "application/x-apple-binary-plist",
                    expectedEpoch = expectedEpoch,
                )
            } catch (error: IOException) {
                log("AIRPLAY: 音频流协商失败 - ${error.message}")
                return null
            }
        log("AIRPLAY: 音频 SETUP 往返 ${SystemClock.uptimeMillis() - startedAt}ms [$statusLine]")
        if (!statusLine.contains("200")) {
            log("AIRPLAY: 音频流协商应答 [$statusLine]")
            return null
        }
        val root =
            try {
                BinaryPlist.parse(responseBody) as? Map<*, *>
            } catch (error: IllegalArgumentException) {
                null
            } ?: run {
                log("AIRPLAY: 音频流协商应答解析失败")
                return null
            }
        val streams =
            root["streams"] as? List<*> ?: run {
                log("AIRPLAY: 音频流协商应答缺少 streams")
                return null
            }
        val audio =
            streams.firstOrNull { entry ->
                ((entry as? Map<*, *>)?.get("type") as? Long) == profile.streamType
            } as? Map<*, *> ?: run {
                log("AIRPLAY: 音频流被拒绝（streams=$streams）")
                return null
            }
        val dataPort = portOf(audio["dataPort"])
        if (dataPort == 0) {
            log("AIRPLAY: 音频流未返回 dataPort（$audio）")
            return null
        }
        val streamKey =
            AirPlayCrypto.hkdfSha512(
                sharedSecret,
                "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
                "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
            )
        log(
            "AIRPLAY: ✓ 音频流协商成功（type=${profile.streamType} ${negotiation.audioType} " +
                "format=0x${negotiation.formatBit.toString(16)} ${negotiation.sampleRate}Hz " +
                "latency=${negotiation.latencyMs}ms）" +
                "dataPort=$dataPort controlPort=${portOf(audio["controlPort"])} connId=$connectionId" +
                " 全字段=$audio",
        )
        // 音频通路已建好，但「车机在收数据、喇叭没声」还剩一种很常见的原因：
        // 接收端的 AirPlay 音量处于静音位（-144dB）——真 iPhone 会主动 SET_PARAMETER
        // volume。这里先查一次（顺带把值记进日志），查到静音位就抬到 -25dB。
        probeAndFixVolume(host)
        return AudioStreamInfo(
            streamConnectionId = connectionId,
            dataPort = dataPort,
            controlPort = portOf(audio["controlPort"]),
            streamKey = streamKey,
            sampleRate = negotiation.sampleRate,
        )
    }

    /**
     * 查询并纠正接收端音量（AirPlay 的 `GET_PARAMETER`/`SET_PARAMETER` + `volume`）。
     *
     * 为什么需要（2026-10-20 Honda 实测）：AAC-LC 通路建好后车机**在实时消费样本**
     * （`/feedback` 的 `sampleTime` 按 44.1k 走），但喇叭全静音。真 iPhone 在会话里
     * 会主动下发 `SET_PARAMETER volume`；接收端的 AirPlay 增益若停留在静音位
     * （-144dB），表现就正好是「数据在流、声音没有」。
     *
     * 这里只做两件事：① 把车机当前音量记进日志（这是判断「静音位」的直接证据）；
     * ② 若确实处于静音位（≤[MUTE_THRESHOLD_DB]），抬到 [SAFE_VOLUME_DB]。
     * 查询失败/车机不支持都不影响主链路。
     */
    private fun probeAndFixVolume(host: String) {
        val url = "rtsp://$host:${endpoint.airPlayPort}/"
        val volume: Float? =
            try {
                val (status, body) =
                    request(
                        "GET_PARAMETER",
                        url,
                        "volume".toByteArray(Charsets.US_ASCII),
                        timeoutMillis = 4_000,
                        contentType = "text/parameters",
                    )
                val text = body.toString(Charsets.UTF_8).trim()
                log("AIRPLAY: 车机音量查询 $status body=${text.take(160)}")
                VOLUME_REGEX
                    .find(text)
                    ?.groupValues
                    ?.get(1)
                    ?.toFloatOrNull()
            } catch (error: Exception) {
                log("AIRPLAY: 车机音量查询失败 - ${error.message}（忽略，不影响音频流）")
                null
            }
        // 查得到且不在静音位：尊重车机当前音量，不再覆盖。
        if (volume != null && volume > MUTE_THRESHOLD_DB) return
        // 查不到（Honda 实测返回 501 Not Implemented）时也要下发一次：
        // 原来的实现直接 return，等于整个会话从没设置过接收端音量——若车机 AirPlay
        // 增益停在静音位，症状就是「数据在流、喇叭无声」，而我们连日志都拿不到。
        try {
            val payload = String.format(java.util.Locale.US, "volume: %.6f", SAFE_VOLUME_DB)
            val (status, body) =
                request(
                    "SET_PARAMETER",
                    url,
                    payload.toByteArray(Charsets.US_ASCII),
                    timeoutMillis = 4_000,
                    contentType = "text/parameters",
                )
            log(
                if (volume == null) {
                    "AIRPLAY: 车机不支持音量查询 → 仍下发音量 $SAFE_VOLUME_DB dB（$status ${body.size}B）"
                } else {
                    "AIRPLAY: 车机音量在静音位（$volume dB）→ 已设为 $SAFE_VOLUME_DB dB（$status ${body.size}B）"
                },
            )
        } catch (error: Exception) {
            log("AIRPLAY: 设置车机音量失败 - ${error.message}")
        }
    }

    /**
     * 按车机 `/info` 的 audioFormats / audioLatencies 生成**候选音频档位**（有序）。
     *
     * 与旧实现（只返回一个「协商结果」）的差别（2026-10-19 Honda HFT 实测）：
     * 车机常常「接受某档位的 SETUP、给 dataPort、照收 UDP 包，但内部音频通路起不来」，
     * 几秒后整条会话被拆。因此调用方必须能**换档重试**，这里返回全部合法档位。
     *
     * 规则：
     *  1. 只取 `type=100`（主音频）；
     *  2. 每个 `audioType` 档位按自己的 `audioOutputFormats` 位图匹配 PCM 格式
     *     （48k 立体声 bit15 优先，其次 44.1k 立体声 bit11）；
     *  3. 排序：默认 `media` 档优先（真 iPhone 媒体音频通路，奥迪实测唯一能出声的档）；
     *     [preferCompat]=true 时跳过 AAC、只保留 PCM，并按 48k 优先于 44.1k、同采样率
     *     media 优先于 compatibility 排序；若声明中没有可用 PCM 档则回退协议基线 PCM 48k；
     *  4. 延迟取该 (type, audioType) 在 audioLatencies 的 outputLatencyMicros，
     *     取不到用 [AUDIO_LATENCY_FALLBACK_MS]。
     * 拿不到 /info 或未声明 audioFormats 时回退协议基线（media + PCM48k + 250ms）。
     * 清单为空或没有可用媒体格式时默认只推视频；[allowBaseline]（用户开关「音频格式
     * 未声明时仍尝试」）打开后恢复旧行为：照常回退基线，PCM 也可用非媒体档。
     */
    fun audioCandidates(
        preferCompat: Boolean = false,
        allowBaseline: Boolean = false,
    ): List<AudioProfile> {
        val baseline =
            listOf(
                AudioProfile(AUDIO_TYPE_MEDIA, AUDIO_FORMAT_PCM_48K_STEREO, 48_000, AUDIO_LATENCY_FALLBACK_MS),
            )
        val info = negotiatedInfo ?: return baseline
        val declared =
            (info["audioFormats"] as? List<*>)
                ?.mapNotNull { it as? Map<*, *> }
                .orEmpty()
        if (declared.isEmpty()) {
            val explicitlyEmpty = info.containsKey("audioFormats")
            if (explicitlyEmpty && !allowBaseline) {
                log("AIRPLAY: 接收端音频清单为空——仅推视频")
                return emptyList()
            }
            log(
                if (explicitlyEmpty) {
                    "AIRPLAY: 接收端音频清单为空，用户开启兜底 → 按协议基线尝试"
                } else {
                    "AIRPLAY: 未声明 audioFormats → 按协议基线尝试"
                },
            )
            return baseline
        }

        // ---- 1) AAC-LC 通路：MainHighAudio(102) 优先，其次 type=100 ----
        // 车机若在 102/media 上声明 AAC-LC，说明它有一条独立的高质量媒体音频通路
        // （真 iPhone 媒体音频走这条）。往 100 推 PCM 的表现为：SETUP 回 200、给 dataPort、
        // 但 controlPort=0、/feedback 里 sampleTime 恒 0，约 6.5s 后整条会话被拆。
        val aac = mutableListOf<AudioProfile>()
        val aacOptions =
            listOf(
                Triple(AUDIO_STREAM_TYPE_MAIN_HIGH, AUDIO_FORMAT_AAC_LC_44K_STEREO, 44_100),
                Triple(AUDIO_STREAM_TYPE_MAIN_HIGH, AUDIO_FORMAT_AAC_48K_STEREO, 48_000),
                Triple(AUDIO_STREAM_TYPE, AUDIO_FORMAT_AAC_LC_44K_STEREO, 44_100),
                Triple(AUDIO_STREAM_TYPE, AUDIO_FORMAT_AAC_48K_STEREO, 48_000),
            )
        aacOptions.forEach { (streamType, bit, rate) ->
            declared
                .filter { ((it["type"] as? Number)?.toLong()) == streamType }
                .forEach { channel ->
                    val output = (channel["audioOutputFormats"] as? Number)?.toLong() ?: 0L
                    if ((output and bit) == 0L) return@forEach
                    val audioType = (channel["audioType"] as? String)?.lowercase() ?: return@forEach
                    // 媒体音频只走 media 档；compatibility/default 是提示音/兼容场景
                    if (audioType != AUDIO_TYPE_MEDIA) return@forEach
                    aac +=
                        AudioProfile(
                            audioType = audioType,
                            formatBit = bit,
                            sampleRate = rate,
                            latencyMs = latencyFor(info, audioType, streamType),
                            streamType = streamType,
                            codec = AudioCodec.AAC_LC,
                        )
                }
        }

        // ---- 2) PCM 通路（只存在于 type=100）----
        val formats = declared.filter { ((it["type"] as? Number)?.toLong()) == AUDIO_STREAM_TYPE }
        val pcm = mutableListOf<AudioProfile>()
        // 只考虑「媒体类」档位：车机还会声明 telephony / speechRecognition / alert 等档，
        // 它们位图里同样有 PCM48k，但把媒体流推进语音/提示音通路只会得到怪声或无声。
        // media / compatibility / default 这三档是收发两端都当作媒体通路的档位。
        val mediaTypes =
            formats.filter { channel ->
                val type = (channel["audioType"] as? String)?.lowercase()
                type == AUDIO_TYPE_MEDIA || type == "compatibility" || type == "default"
            }
        val pool = if (allowBaseline) mediaTypes.ifEmpty { formats } else mediaTypes
        // 外层按格式（48k → 44.1k），内层按车机声明顺序：同档位时 48k 自然排在前面
        listOf(AUDIO_FORMAT_PCM_48K_STEREO to 48_000, AUDIO_FORMAT_PCM_44K_STEREO to 44_100)
            .forEach { (bit, rate) ->
                pool.forEach { channel ->
                    val output = (channel["audioOutputFormats"] as? Number)?.toLong() ?: 0L
                    if ((output and bit) == 0L) return@forEach
                    val type = (channel["audioType"] as? String)?.lowercase() ?: return@forEach
                    pcm += AudioProfile(type, bit, rate, latencyFor(info, type, AUDIO_STREAM_TYPE))
                }
            }
        // 媒体档最优先；其余按 compatibility → default 的熟悉度排序（组内保持 48k 先）
        val priority = { type: String ->
            when {
                type == AUDIO_TYPE_MEDIA && !preferCompat -> 0
                type == "compatibility" && !preferCompat -> 1
                type == "compatibility" && preferCompat -> 0
                type == AUDIO_TYPE_MEDIA && preferCompat -> 2
                else -> 3
            }
        }
        // 「强制 PCM」= 跳过 AAC，只走 type=100 PCM：PCM 必须 48k 排在 44.1k 前；
        // 同采样率时 media 优先、compatibility 其次（保留兼容档语义但不牺牲 48k 优先）。
        val forcePcmPriority = { type: String ->
            when (type) {
                AUDIO_TYPE_MEDIA -> 0
                "compatibility" -> 1
                else -> 2
            }
        }
        val ordered =
            if (preferCompat) {
                pcm.sortedWith(
                    compareByDescending<AudioProfile> { it.sampleRate }
                        .thenBy { forcePcmPriority(it.audioType) },
                )
            } else {
                aac.distinctBy { it.key } + pcm.sortedBy { priority(it.audioType) }
            }
        if (ordered.isEmpty()) {
            if (preferCompat) {
                log("AIRPLAY: 强制 PCM 未找到已声明的可用 PCM 档（共 ${declared.size} 档）→ 按协议基线 PCM 48k 尝试")
                return baseline
            }
            log(
                "AIRPLAY: 车机未声明可用的 AAC-LC / PCM 立体声格式（共 ${declared.size} 档）→ " +
                    if (allowBaseline) "用户开启兜底，按协议基线尝试" else "仅推视频，不尝试未声明的格式",
            )
            return if (allowBaseline) baseline else emptyList()
        }
        log("AIRPLAY: 音频候选（按偏好）=${ordered.map { it.label }}")
        return ordered.distinctBy { it.key }
    }

    /** 该 (type, audioType) 档位声明的输出延迟（ms）；无有效值用兜底。 */
    private fun latencyFor(
        info: Map<*, *>,
        audioType: String,
        streamType: Long = AUDIO_STREAM_TYPE,
    ): Long {
        val declaredMs =
            (info["audioLatencies"] as? List<*>)
                ?.mapNotNull { it as? Map<*, *> }
                ?.firstOrNull {
                    ((it["type"] as? Number)?.toLong()) == streamType &&
                        (it["audioType"] as? String)?.lowercase() == audioType
                }?.let { (it["outputLatencyMicros"] as? Number)?.toLong() }
                ?.takeIf { it > 0 }
                ?.let { it / 1000 }
        // 下限 250ms：车机声明的 outputLatencyMicros 只是它自己的输出延迟（实测 35ms），
        // 拿它当端到端缓冲会让 WiFi 抖动直接变成欠载。catplay 对 AirPlay 镜像同样是
        // `max(声明值, 250ms)`。
        return declaredMs?.coerceAtLeast(AUDIO_LATENCY_FALLBACK_MS) ?: AUDIO_LATENCY_FALLBACK_MS
    }

    private data class ReceiverIdentityMemo(
        val value: String,
        val info: Map<*, *>?,
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
    )

    @Volatile
    private var receiverIdentityMemo: ReceiverIdentityMemo? = null

    /**
     * 按型号、制造商、固件、AirPlay 栈和音频能力隔离记忆；未知身份不持久化。
     *
     * HID 触摸帧可达约 100 Hz，身份在一次连接内稳定，因此缓存首个非空摘要，避免每帧重算
     * 完整兼容策略与 SHA-256。未识别身份保持空串，后续信息补全后仍可重新计算。
     */
    fun receiverIdentity(): String {
        val info = negotiatedInfo
        val currentEndpoint = endpoint
        val memo = receiverIdentityMemo
        if (memo != null && memo.info === info && memo.endpoint === currentEndpoint) {
            return memo.value
        }
        val identity = receiverCompatibility().memoryKey.orEmpty()
        if (identity.isNotEmpty()) {
            receiverIdentityMemo = ReceiverIdentityMemo(identity, info, currentEndpoint)
        }
        return identity
    }

    /**
     * SETUP #2：协商主屏视频流（type 110）。streamConnectionID 由客户端指定，
     * 两端各自按会话加密方式派生流密钥；接收端开 TCP 数据端口并在应答里返回。
     *
     * [sessionKey]：pair-verify 派生的共享密钥；null = 未配对会话（`et=NONE`），
     * 按 catplay 走 AES-128-CTR + 全零会话密钥。
     */
    fun runScreenStream(
        sessionKey: ByteArray?,
        displayUuid: String? = null,
    ): ScreenStreamInfo? {
        val epoch = connectionEpoch
        if (!recordAccepted || !isSessionAlive(epoch)) return null
        // 对照 catplay（真车验证）：streamConnectionID = 随机 u64（+1 保证非零）
        val connectionId = java.security.SecureRandom().nextLong() and Long.MAX_VALUE or 1L
        val streamUuid =
            displayUuid ?: java.util.UUID
                .randomUUID()
                .toString()
        log(
            "AIRPLAY: 主屏流 SETUP uuid=$streamUuid " +
                if (displayUuid == null) {
                    "（⚠️ /info 未提供 displayUuid，只能用随机值——车机可能收下流却不绑到任何屏）"
                } else {
                    "（来自 /info displays[].uuid）"
                },
        )
        val body =
            BinaryPlist.encode(
                linkedMapOf(
                    "streams" to
                        listOf(
                            linkedMapOf<String, Any?>(
                                "type" to SCREEN_STREAM_TYPE, // 110 = 主屏（100 是音频，DiPlay 会开 UDP 端口）
                                "streamConnectionID" to connectionId,
                                // 真实 iPhone / catplay 发送端：uuid 与 latencyMs 都必带。
                                // uuid 必须是接收端 /info displays[] 声明的显示屏 UUID（真车会校验；
                                // 随机值曾致 Audi 直接 400 拆会话）。latencyMs=25 为 catplay 实测值。
                                "uuid" to streamUuid,
                                "latencyMs" to SCREEN_LATENCY_MS,
                            ),
                        ),
                ),
            )
        // 请求路径与 catplay 完全一致：流 SETUP 走 "/"（初始 SETUP 走 "/setup"）。
        // 部分接收端（Audi 固件）对路径敏感，路径不符会整包 400。
        val (statusLine, responseBody) =
            try {
                request(
                    "SETUP",
                    "/",
                    body,
                    contentType = "application/x-apple-binary-plist",
                    expectedEpoch = epoch,
                )
            } catch (error: IOException) {
                log("AIRPLAY: 流协商失败 - ${error.message}")
                return null
            }
        if (!statusLine.contains("200")) {
            log(
                "AIRPLAY: 流协商应答 [$statusLine]（响应头：${lastResponseHeadOfRequest()}）\n" +
                    "  ↳ 请求体(${body.size}B)=" + body.joinToString("") { "%02x".format(it) },
            )
            return null
        }
        val root =
            try {
                BinaryPlist.parse(responseBody) as? Map<*, *>
            } catch (error: IllegalArgumentException) {
                null
            } ?: run {
                log("AIRPLAY: 流协商应答解析失败")
                return null
            }
        val streams =
            root["streams"] as? List<*> ?: run {
                log("AIRPLAY: 流协商应答缺少 streams")
                return null
            }
        val screen = streams.firstOrNull() as? Map<*, *>
        val dataPort = portOf(screen?.get("dataPort"))
        if (screen == null || dataPort == 0) {
            log("AIRPLAY: 主屏流被拒绝（streams=$streams）")
            return null
        }
        val cipher =
            if (sessionKey != null) {
                StreamFrameCipher.ChaCha(AirPlayStreamKeys.chachaStreamKey(sessionKey, connectionId))
            } else {
                val (key, iv) = AirPlayStreamKeys.aesStreamKeys(AirPlayStreamKeys.ZERO_SESSION_KEY, connectionId)
                StreamFrameCipher.AesCtr(key, iv)
            }
        log(
            "AIRPLAY: ✓ 主屏流协商成功 dataPort=$dataPort connId=$connectionId " +
                "加密=${if (cipher is StreamFrameCipher.ChaCha) "ChaCha20" else "AES-128-CTR（未配对会话）"}",
        )
        // 仅已核验画像在屏幕 SETUP 后由手机主动发 detect；未知接收端只等它的 marker。
        prepareVirtualIapLinkAfterScreenSetup()
        screenStreamUuid = streamUuid
        return ScreenStreamInfo(connectionId, dataPort, cipher)
    }

    fun teardownScreenStream(): Boolean = teardownScreenStream(connectionEpoch)

    private fun teardownScreenStream(epoch: Long): Boolean {
        val uuid = synchronized(this) { if (epoch != connectionEpoch) return false else screenStreamUuid } ?: return true
        val body = linkedMapOf("streams" to listOf(linkedMapOf<String, Any?>("type" to SCREEN_STREAM_TYPE, "uuid" to uuid)))
        val success = teardown(BinaryPlist.encode(body), "屏幕流", TEARDOWN_TIMEOUT_MILLIS, epoch)
        synchronized(this) {
            if (success && epoch == connectionEpoch && screenStreamUuid == uuid) screenStreamUuid = null
        }
        return success
    }

    fun teardownSession(onConfirmed: () -> Unit = {}): Boolean = teardownSession(connectionEpoch, onConfirmed)

    internal fun teardownSession(
        epoch: Long,
        onConfirmed: () -> Unit,
    ): Boolean =
        teardownOnce(epoch, orderly = false, onConfirmed) { attempt ->
            attempt.screenStopped = teardownScreenStream(epoch)
            teardown(BinaryPlist.encode(emptyMap<String, Any?>()), "会话", TEARDOWN_TIMEOUT_MILLIS, epoch, attempt)
        }

    /** 激活本条控制连接的会话。并发调用共享一次 RECORD 的结果，超时后由新连接重新启动。 */
    fun record(timeoutMillis: Int = 10_000): Boolean {
        val epoch: Long
        val attempt: CompletableFuture<Boolean>
        val owner: Boolean
        synchronized(this) {
            if (sessionStopping || socket?.isClosed != false) return false
            epoch = connectionEpoch
            val previous = recordAttempt
            owner = previous == null
            attempt = previous ?: CompletableFuture<Boolean>().also { recordAttempt = it }
        }
        if (!owner) {
            val result =
                try {
                    attempt.get()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                } catch (_: java.util.concurrent.ExecutionException) {
                    false
                }
            log("AIRPLAY: 本会话已请求过 RECORD——${if (result) "跳过重复请求" else "结果未确认，不在原会话重发"}")
            return result && synchronized(this) { connectionEpoch == epoch && !sessionStopping }
        }
        var accepted = false
        try {
            val (statusLine, _) =
                request(
                    "RECORD",
                    "/",
                    BinaryPlist.encode(linkedMapOf<String, Any?>()),
                    timeoutMillis = timeoutMillis,
                    contentType = "application/x-apple-binary-plist",
                    expectedEpoch = epoch,
                )
            accepted =
                synchronized(this) {
                    if (statusLine.substringAfter(' ').substringBefore(' ') == "200" && connectionEpoch == epoch && !sessionStopping) {
                        recordedSession = RecordedSession(controlIdentity, activeSessionInfo())
                        recordAccepted = true
                        true
                    } else {
                        false
                    }
                }
            log(if (accepted) "AIRPLAY: ✓ RECORD 完成——会话已激活" else "AIRPLAY: RECORD 未激活当前会话 [$statusLine]")
            if (accepted) milestone(ConnectionMilestone.RECORD)
        } catch (error: IOException) {
            log("AIRPLAY: RECORD 失败 - ${error.message}")
        } finally {
            attempt.complete(accepted)
        }
        return accepted
    }

    /**
     * 连接事件通道（接收端在 SETUP 应答的 eventPort 上等我们）。
     *
     * [sessionKey] 非 null 时用 Events 密钥加密（注意方向标签与直觉相反：接收端用
     * Events-Read 读我们的数据）；**null = 未配对会话，通道全程明文**（catplay
     * `EventsServer::unencrypted` 同款，pre-HomeKit 老车机只认这种）。
     * 读取线程把明文按 RTSP 报文重组、解析 plist 命令（如 hidSendReport 触摸）并回调 [onCommand]。
     */
    fun connectEventChannel(
        sessionKey: ByteArray?,
        setup: SetupInfo,
        onCommand: (Map<*, *>) -> EventReply? = { null },
    ) {
        if (setup.eventPort == 0) {
            log("EVENT: SETUP 未提供 eventPort，跳过")
            return
        }
        val epoch = connectionEpoch
        val control = this.socket
        if (channelExpired(epoch, control)) return
        val host = receiverHost() ?: return
        var opening: Socket? = null
        try {
            val socket = newTcpSocket()
            opening = socket
            if (channelExpired(epoch, control)) return
            val target = InetSocketAddress(resolveAddress(host), setup.eventPort)
            if (channelExpired(epoch, control)) return
            socket.connect(target, 5_000)
            if (channelExpired(epoch, control)) return
            socket.tcpNoDelay = true
            if (stagedReceiverCompatibility().paceScreenBursts) {
                // 事件回包与小型控制请求均不等 TCP 合并。只在事件通道建立后调整本轮控制连接。
                if (channelExpired(epoch, control)) return
                val currentControl = if (socketLease == null) this.socket else control
                runCatching { currentControl?.tcpNoDelay = true }
                    .onFailure { log("AIRPLAY: 控制通道保留系统发送策略") }
            }
            socket.soTimeout = 30_000
            // 事件通道同样是长连接：对端消失时要能自己发现（见 TcpLiveness 注释）。
            TcpLiveness.configure(socket, "事件通道", log)
            val connected = "EVENT: ✓ 已连接事件通道 $host:${setup.eventPort}（${if (sessionKey != null) "加密" else "明文"}）"
            if (socketLease == null) log(connected)
            val cipher =
                sessionKey?.let { secret ->
                    val phoneWriteKey =
                        AirPlayCrypto.hkdfSha512(
                            secret,
                            "Events-Salt".toByteArray(),
                            "Events-Read-Encryption-Key".toByteArray(),
                        )
                    val phoneReadKey =
                        AirPlayCrypto.hkdfSha512(
                            secret,
                            "Events-Salt".toByteArray(),
                            "Events-Write-Encryption-Key".toByteArray(),
                        )
                    ControlCipher(phoneReadKey, phoneWriteKey)
                }
            if (!registerEventCommandChannel(socket, cipher, epoch, control)) return
            if (socketLease != null) log(connected)
            Thread({
                val input =
                    try {
                        socket.getInputStream()
                    } catch (_: IOException) {
                        closeEventCommandChannel(socket)
                        return@Thread
                    }
                val accumulator = RtspFramer()
                var pending = ByteArray(0)
                val buffer = ByteArray(8192)
                var receivedBytes = 0L
                try {
                    while (true) {
                        val count =
                            try {
                                input.read(buffer)
                            } catch (_: java.net.SocketTimeoutException) {
                                // 30s 空闲是正常状态（事件通道低频）：仅作唤醒节拍，绝不能退出——
                                // 读取线程退出会被接收端视作事件连接断开并拆除整个会话（含视频/蓝牙）
                                continue
                            }
                        if (count < 0) {
                            log("EVENT: 通道关闭（EOF）")
                            break
                        }
                        if (receivedBytes == 0L) log("EVENT: 首次收到车机数据 ${count}B（解析前）")
                        receivedBytes += count
                        pending += buffer.copyOf(count)
                        val plain =
                            if (cipher == null) {
                                val all = pending
                                pending = ByteArray(0)
                                all
                            } else {
                                val decrypted = cipher.decrypt(pending)
                                pending = decrypted.rest
                                decrypted.data
                            }
                        var eventOtherLogged = 0
                        for (message in accumulator.offer(plain)) {
                            val firstLine = message.firstLine
                            // (a) 状态行（"RTSP/1.0 200 OK" 等）= 车机对**我们命令**的应答：
                            //     静默跳过——不回、不记录（回应答会触发乒乓回声，见 respondEventRequest）
                            if (firstLine.startsWith("RTSP/") || firstLine.startsWith("HTTP/")) {
                                if (!firstLine.contains(" 200")) {
                                    eventNonOkResponses++
                                    if (eventNonOkResponses <= 10) log("EVENT: 车机应答非 200 [$firstLine] body=${message.body.size}B")
                                }
                                continue
                            }
                            // (b) 请求判定：方法 token + "/"-开头路径。畸形行（如 "OK 200 OK"：
                            //     第 2 token 是数字）判为非请求 → 静默丢弃，不回不记
                            val tokens = firstLine.split(" ")
                            val isRequest = tokens.size >= 2 && tokens[1].startsWith("/")
                            if (!isRequest) continue
                            val protocol =
                                tokens.getOrNull(2)?.trim()?.takeIf {
                                    it.startsWith("HTTP/", ignoreCase = true) || it.startsWith("RTSP/", ignoreCase = true)
                                } ?: "RTSP/1.0"
                            val cseq = EVENT_CSEQ_REGEX.find(message.head)?.groupValues?.get(1)
                            if (!firstLine.contains("/command")) {
                                respondEventRequest(socket, cseq, protocol = protocol)
                                unknownEventRequests++
                                if (unknownEventRequests <= 10) {
                                    log("EVENT: 未知请求 [$firstLine] body=${message.body.size}B")
                                }
                                continue
                            }
                            var commandError: String? = null
                            val parsed =
                                try {
                                    val result = BinaryPlist.parseRecovered(message.body)
                                    result.note?.let { note ->
                                        log("EVENT: /command 容错解析成功——$note")
                                    }
                                    result.value
                                } catch (error: Throwable) {
                                    // 不能只 catch IllegalArgumentException：越界/长度异常若逃出
                                    // 这里会直接打死事件读线程，车机会把整个会话拆掉。
                                    commandError = "${error.javaClass.simpleName}: ${error.message}"
                                    null
                                }
                            val command = parsed as? Map<*, *>
                            if (command == null) {
                                respondEventRequest(socket, cseq, protocol = protocol)
                                // 车机每秒都会 POST 一条解不出来的 /command——按「体型指纹」
                                // 去重，每种体型留一次全文（原因 + 报文头 + 完整 hex），其余只计数。
                                badEventCommands++
                                val signature =
                                    message.body.size.toString() + ":" + hexPrefix(message.body, 8)
                                if (badEventSignatures.add(signature) && badEventSignatures.size <= 4) {
                                    log(
                                        "EVENT: 命令无法识别 [$firstLine] body=${message.body.size}B " +
                                            "原因=" + (commandError ?: "解析结果=${parsed?.javaClass?.simpleName}"),
                                    )
                                    log(
                                        "EVENT: 命令报文头=" +
                                            message.head.replace("\r\n", " | ").take(300),
                                    )
                                    log("EVENT: 命令报文体（${message.body.size}B）hex=" + hexDump(message.body))
                                }
                                if (badEventCommands % 120 == 0) {
                                    log("EVENT: 累计 $badEventCommands 条 /command 解析失败（已静默，仅计数）")
                                }
                                continue
                            }
                            val type = command["type"]?.toString() ?: "?"
                            val changeModes = type == "changeModes"
                            if (!changeModes) respondEventRequest(socket, cseq, protocol = protocol)
                            if (eventCommandCounts.merge(type, 1, Int::plus) == 1) {
                                log("EVENT: 首次收到车机命令 type=$type 形状=${PlistShape.describe(command.filterKeys { it != "type" })}")
                            }
                            val reply =
                                try {
                                    onCommand(command)?.let { it to BinaryPlist.encode(it.body) }
                                } catch (error: Exception) {
                                    log("EVENT: 命令处理异常 - ${error.message}")
                                    null
                                }
                            if (changeModes) {
                                val fallbackBody =
                                    if (reply == null && stagedReceiverCompatibility().rebuildScreenOnResourceReturn) {
                                        changeModesReplyBody()
                                    } else {
                                        null
                                    }
                                val replyBody = reply?.second ?: fallbackBody
                                val sent =
                                    if (replyBody == null) {
                                        respondEventRequest(socket, cseq, protocol = protocol)
                                    } else {
                                        respondEventRequest(socket, cseq, replyBody, protocol = protocol)
                                    }
                                if (reply != null) {
                                    log(
                                        "EVENT: changeModes 原请求回复 proto=$protocol CSeq=${cseq ?: "none"} " +
                                            "headers=${eventHeaderNames(message.head)} status=${reply.first.body["status"]} sent=$sent",
                                    )
                                    if (sent) {
                                        runCatching { reply.first.afterSend() }
                                            .onFailure { log("EVENT: changeModes 回复后处理异常 - ${it.message}") }
                                    }
                                }
                            }
                        }
                    }
                } catch (error: IOException) {
                    if (socketLease?.isClosed() != true) log("EVENT: 读取结束 - ${error.message}")
                } finally {
                    closeEventCommandChannel(socket)
                    log(
                        "EVENT: 本轮车机命令统计 收到 ${receivedBytes}B " +
                            eventCommandCounts.entries
                                .sortedByDescending { it.value }
                                .joinToString(" ") { "${it.key}=${it.value}" }
                                .ifEmpty { "无" } +
                            "；解析失败 $badEventCommands 条、非 /command 请求 $unknownEventRequests 条、车机非 200 应答 $eventNonOkResponses 条",
                    )
                    log("AIRPLAY: 模式切换应答统计 " + modesAckSummary())
                }
            }, "event-reader").apply {
                isDaemon = true
                start()
            }
            opening = null
        } catch (error: IOException) {
            if (!channelExpired(epoch, control)) log("EVENT: 连接失败 - ${error.message}")
        } finally {
            opening?.let(::closeEventCommandChannel)
        }
    }

    /**
     * `GET /info`（catplay `AirPlayRtspClient::info` 同款）：
     * body 是**空的 bplist 字典**（不是零长度），Content-Type 必须是
     * `application/x-apple-binary-plist`。老固件（210.81 时代）对无 body/错
     * Content-Type 的 /info 会回 400/455，后续 SETUP 直接失败。
     */
    private fun requestInfo(
        timeoutMillis: Int = 10_000,
        expectedEpoch: Long? = null,
        expectedControl: Socket? = null,
    ): Pair<String, ByteArray> =
        request(
            if (negotiatedInfoRequest == InfoRequest.GET_EMPTY_PLIST) "GET" else "POST",
            "/info",
            BinaryPlist.encode(linkedMapOf<String, Any?>()),
            timeoutMillis,
            contentType = "application/x-apple-binary-plist",
            expectedEpoch = expectedEpoch,
            expectedControl = expectedControl,
        )

    // ---- RTSP 请求 ----

    private sealed interface CandidateRaceOutcome {
        data object Connected : CandidateRaceOutcome

        data object Abort : CandidateRaceOutcome

        data class Fallback(
            val excludedHosts: Set<String>,
            val reason: String,
        ) : CandidateRaceOutcome
    }

    private fun newTcpSocket(): Socket = socketLease?.tcp() ?: Socket()

    private var controlEndpointGeneration = -1

    private fun connectionExpired(
        generation: Int,
        connectEpoch: Long,
    ): Boolean =
        cancelled ||
            generation != endpointGeneration ||
            connectEpoch != connectionEpoch ||
            closingConnections != 0 ||
            socketLease?.isClosed() == true

    private fun ensureConnected(
        timeoutMillis: Int = 5_000,
        expectedEpoch: Long? = null,
    ): Boolean {
        // 快照端点与代数：连接期间主控可能换端点（0x4301 晚到），
        // 若用旧地址建好连接再被请求，会一直连错机器到本轮超时。
        val target: Iap2SenderSession.CarPlayEndpoint
        val generation: Int
        val connectEpoch: Long
        synchronized(this) {
            if (expectedEpoch != null && expectedEpoch != connectionEpoch) return false
            if (closingConnections != 0 || cancelled || teardownOwnsChannels || socketLease?.isClosed() == true) return false
            if (socket?.isConnected == true && socket?.isClosed == false) {
                return !sessionStopping && controlEndpointGeneration == endpointGeneration
            }
            target = endpoint
            generation = endpointGeneration
            connectEpoch = connectionEpoch
        }
        val candidates = EndpointHosts.candidates(target.ipAddresses)
        if (candidates.isEmpty()) {
            log("AIRPLAY: 0x4301/ mDNS 未提供可用地址，无法连接")
            return false
        }
        if (target.airPlayPort <= 0) {
            log("AIRPLAY: 端口未知（${target.airPlayPort}），无法连接")
            return false
        }
        var excludedHosts = emptySet<String>()
        if (candidateRaceEnabled) {
            when (val raced = raceEndpointCandidates(target, timeoutMillis, generation, connectEpoch)) {
                CandidateRaceOutcome.Connected -> return true
                CandidateRaceOutcome.Abort -> return false
                is CandidateRaceOutcome.Fallback -> excludedHosts = raced.excludedHosts
            }
        }
        // 竞速失败/预算耗尽/guard 不可用时，除明确错误身份外必须完整交回原候选列表，
        // 让旧 resolveAddress/wifiInterface 继续负责 scope 补全与端口回退。
        val remaining =
            if (excludedHosts.isEmpty()) {
                candidates
            } else {
                candidates.filterNot { host -> excludedHosts.any { excluded -> EndpointHosts.sameAddress(excluded, host) } }
            }
        if (remaining.isEmpty()) {
            log("AIRPLAY: 候选竞速确认所有候选身份均不匹配（排除=$excludedHosts），不再回退旧单路径")
            return false
        }
        if (connectionExpired(generation, connectEpoch)) return false
        return connectLegacy(target, remaining, timeoutMillis, generation, connectEpoch)
    }

    /** 同模块测试接缝；生产只经 ensureConnected 调用。 */
    internal fun ensureConnectedForTest(timeoutMillis: Int = 5_000): Boolean = ensureConnected(timeoutMillis)

    private fun connectLegacy(
        target: Iap2SenderSession.CarPlayEndpoint,
        candidates: List<String>,
        timeoutMillis: Int,
        generation: Int,
        connectEpoch: Long,
    ): Boolean =
        endpointCandidateLegacyConnectOverride?.invoke(candidates)
            ?: connectCandidates(target, candidates, timeoutMillis, generation, connectEpoch)

    private fun raceEndpointCandidates(
        target: Iap2SenderSession.CarPlayEndpoint,
        timeoutMillis: Int,
        generation: Int,
        connectEpoch: Long,
    ): CandidateRaceOutcome {
        val guard =
            endpointCandidateBindingGuardFactoryOverride?.invoke(context)
                ?: EndpointCandidateBindingGuard.open(context)
        if (guard == null || guard.changedOnOpen) {
            if (guard != null) socketLease?.observeCandidateNetwork(null)
            guard?.close()
            log("AIRPLAY: 候选竞速实验已开启，但当前进程没有可核对的 Wi-Fi 绑定——保持原单路径逻辑")
            return CandidateRaceOutcome.Fallback(emptySet(), "binding-unavailable")
        }
        var connected = false

        fun settle(result: EndpointCandidateRaceResult): CandidateRaceOutcome =
            handleRaceResult(result, guard, timeoutMillis, generation, connectEpoch).also {
                connected = it == CandidateRaceOutcome.Connected
            }

        return try {
            socketLease?.observeCandidateNetwork(guard.boundNetwork)
            endpointCandidateRaceResultOverride?.let { return settle(it) }
            val plan = EndpointCandidateRacePolicy.plan(target, enabled = true, scopeForLinkLocal = { guard.scopeInterface })
            plan.skipped.forEach { skip -> log("AIRPLAY: 候选竞速跳过 ${skip.host}（${skip.reason}）") }
            if (!plan.raceable) {
                log("AIRPLAY: 候选竞速不可用（${plan.blockedReason ?: "no-candidate"}）——保持原单路径逻辑")
                return CandidateRaceOutcome.Fallback(emptySet(), plan.blockedReason ?: "not-raceable")
            }
            val budgetMillis =
                endpointCandidateRaceBudgetMillisOverride
                    ?: minOf(ENDPOINT_CANDIDATE_RACE_BUDGET_MS, timeoutMillis.toLong().coerceAtLeast(1L))
            val clock = endpointCandidateRaceClockOverride ?: SystemClock::uptimeMillis
            log(
                "AIRPLAY: 候选竞速开始（${plan.candidates.joinToString("、") { it.label }}），" +
                    "预算 ${budgetMillis}ms",
            )
            val result =
                EndpointCandidateRace(clock = clock, log = { line -> log(line) }).run(
                    candidates = plan.candidates,
                    budgetMillis = budgetMillis,
                    isCancelled = { connectionExpired(generation, connectEpoch) },
                    isBindingValid = { guard.isCurrent() },
                    starter = { candidate, report ->
                        val isCurrent = socketLease?.let { { !connectionExpired(generation, connectEpoch) && guard.isCurrent() } }
                        startCandidateProbe(candidate, timeoutMillis, report, isCurrent)
                    },
                )
            settle(result)
        } finally {
            try {
                if (socketLease != null && !connected && !guard.isCurrent()) socketLease.observeCandidateNetwork(null)
            } finally {
                guard.close()
            }
        }
    }

    internal enum class AdoptOutcome { Adopted, Aborted, BindingLost, ConnectFailed }

    private fun handleRaceResult(
        result: EndpointCandidateRaceResult,
        guard: EndpointCandidateBindingGuard,
        timeoutMillis: Int,
        generation: Int,
        connectEpoch: Long,
    ): CandidateRaceOutcome =
        when (result) {
            is EndpointCandidateRaceResult.Won -> {
                val verified = result.endpoint
                if (verified == null) {
                    log("AIRPLAY: 候选竞速胜者地址已失效——恢复旧单路径")
                    CandidateRaceOutcome.Fallback(result.confirmedWrongHosts(), "winner-missing")
                } else {
                    when (adoptVerifiedEndpoint(verified, guard, timeoutMillis, generation, connectEpoch)) {
                        AdoptOutcome.Adopted -> CandidateRaceOutcome.Connected
                        AdoptOutcome.BindingLost ->
                            CandidateRaceOutcome.Fallback(result.confirmedWrongHosts(), "binding-lost")
                        AdoptOutcome.ConnectFailed ->
                            CandidateRaceOutcome.Fallback(result.confirmedWrongHosts(), "winner-connect-failed")
                        AdoptOutcome.Aborted -> CandidateRaceOutcome.Abort
                    }
                }
            }

            is EndpointCandidateRaceResult.NoWinner ->
                CandidateRaceOutcome.Fallback(result.confirmedWrongHosts(), result.reason)

            is EndpointCandidateRaceResult.Cancelled -> CandidateRaceOutcome.Abort
        }

    private fun startCandidateProbe(
        candidate: EndpointCandidate,
        timeoutMillis: Int,
        report: EndpointCandidateReport,
        isCurrent: (() -> Boolean)?,
    ): EndpointCandidateRaceHandle {
        val infoRequest = negotiatedInfoRequest
        val attempt =
            EndpointCandidateProbe(
                resolveAddress = ::resolveAddress,
                connectTimeoutMillis = minOf(800, timeoutMillis.coerceAtLeast(250)),
                readTimeoutMillis = 700,
                userAgent = "AirPlay/$SENDER_SOURCE_VERSION",
                infoRequest = infoRequest,
                extraHeaders = appleClientHeadersMap(),
                isCurrent = isCurrent,
                socketFactory = ::newTcpSocket,
            ).start(candidate)
        val thread =
            Thread(
                {
                    val outcome = attempt.connectAndVerify()
                    report.report(outcome)
                },
                "endpoint-candidate-${candidate.host.substringBefore('%')}",
            )
        thread.isDaemon = true
        thread.start()
        return object : EndpointCandidateRaceHandle {
            override fun cancelAndRelease() = attempt.release()

            override fun takeVerifiedEndpoint(): EndpointCandidateVerifiedEndpoint? = attempt.takeVerifiedEndpoint()
        }
    }

    /**
     * probe 身份只在一次性连接上验证；这里新建控制连接前只复核 Wi-Fi 绑定，不复核身份。
     * 若接收端在 probe 与 adopt 之间重启或 IP 被重新分配，仍有身份 TOCTOU；协议没有
     * 无副作用二次身份复核，因此该窗口列入 L3 必测：probe→control 身份 TOCTOU，实验保持默认关闭。
     */
    private fun adoptVerifiedEndpoint(
        verified: EndpointCandidateVerifiedEndpoint,
        guard: EndpointCandidateBindingGuard,
        timeoutMillis: Int,
        generation: Int,
        connectEpoch: Long,
    ): AdoptOutcome {
        endpointCandidateAdoptOutcomeOverride?.let { return it }
        if (connectionExpired(generation, connectEpoch)) return AdoptOutcome.Aborted
        if (!guard.isCurrent()) return AdoptOutcome.BindingLost
        if (connectionExpired(generation, connectEpoch)) return AdoptOutcome.Aborted
        val newSocket = newTcpSocket()
        try {
            if (socketLease != null && (!guard.isCurrent() || connectionExpired(generation, connectEpoch))) {
                runCatching { newSocket.close() }
                return if (connectionExpired(generation, connectEpoch)) AdoptOutcome.Aborted else AdoptOutcome.BindingLost
            }
            // 身份探测 socket 已在 probe 中关闭；这里必须新建控制连接，不能把 probe 的连接状态或请求带进配对。
            newSocket.connect(InetSocketAddress(verified.address, verified.candidate.port), timeoutMillis)
            newSocket.soTimeout = 0
            TcpLiveness.configure(newSocket, "控制通道", log)
            if (!guard.isCurrent()) {
                runCatching { newSocket.close() }
                return if (connectionExpired(generation, connectEpoch)) AdoptOutcome.Aborted else AdoptOutcome.BindingLost
            }
            if (!publishControl(newSocket, verified.address, verified.candidate.port, generation, connectEpoch, guard = guard)) {
                if (socket !== newSocket) runCatching { newSocket.close() }
                return AdoptOutcome.Aborted
            }
        } catch (_: IOException) {
            runCatching { newSocket.close() }
            return if (connectionExpired(generation, connectEpoch)) AdoptOutcome.Aborted else AdoptOutcome.ConnectFailed
        }
        return AdoptOutcome.Adopted
    }

    private fun publishControl(
        newSocket: Socket,
        address: InetAddress,
        port: Int,
        generation: Int,
        connectEpoch: Long,
        guard: EndpointCandidateBindingGuard? = null,
        fallback: Boolean = false,
    ): Boolean {
        val host = addressLiteral(address)
        synchronized(this) {
            if (newSocket.isClosed || connectionExpired(generation, connectEpoch) || teardownOwnsChannels || socket?.isClosed == false) {
                return false
            }

            fun publish() {
                writesRevoked = AtomicBoolean(false)
                recordedSession = null
                unconfirmedClose = false
                socket = newSocket
                controlEndpointGeneration = generation
                activeAddress = address
                activeHost = host
                if (fallback) endpoint = endpoint.copy(airPlayPort = port)
                initialSetupWritten.set(false)
                sessionStopping = false
            }
            if (socketLease == null) publish() else socketLease.ifOpen { publish() } ?: return false
            livenessMonitor.resetForNewConnection()
            livenessMonitor.recordTcpConnected()
            synchronized(livenessLogLock) {
                lastLoggedLivenessKey = LivenessLogKey()
            }
        }

        fun current(): Boolean {
            if (socketLease != null && guard != null && !guard.isCurrent()) socketLease.observeCandidateNetwork(null)
            val valid =
                synchronized(this) {
                    !connectionExpired(generation, connectEpoch) && socket === newSocket && !newSocket.isClosed && !sessionStopping
                }
            if (!valid) closeConnection(protectTeardown = true, expectedEpoch = connectEpoch, expectedControl = newSocket)
            return valid
        }
        if (!current()) return false
        logLivenessTransitionIfChanged()
        if (!current()) return false
        startLivenessSampler(connectEpoch)
        val suffix = if (guard != null) "，候选竞速胜出" else ""
        log("AIRPLAY: TCP 已连通 $host:$port（本机 ${newSocket.localAddress.hostAddress}$suffix）")
        if (!current()) return false
        milestone(ConnectionMilestone.AIRPLAY_CONNECTED, if (fallback) "port=fallback" else "port=advertised")
        return current()
    }

    private fun connectCandidates(
        target: Iap2SenderSession.CarPlayEndpoint,
        candidates: List<String>,
        timeoutMillis: Int,
        generation: Int,
        connectEpoch: Long,
    ): Boolean {
        val failures = ArrayList<String>(candidates.size)
        for (host in candidates) {
            val address =
                try {
                    resolveAddress(host)
                } catch (error: Exception) {
                    failures += "$host（解析失败：${error.message}）"
                    continue
                }
            for (port in ReceiverProbePlan.ports(target.airPlayPort, target.portIsFallback, detecting)) {
                if (connectionExpired(generation, connectEpoch)) return false
                if (port != target.airPlayPort && !attemptedFallbackPorts.add("$host:$port")) continue
                val newSocket = newTcpSocket()
                try {
                    if (connectionExpired(generation, connectEpoch)) {
                        newSocket.close()
                        return false
                    }
                    newSocket.connect(InetSocketAddress(address, port), timeoutMillis)
                    if (cancelled || generation != endpointGeneration) {
                        newSocket.close()
                        return false
                    }
                    newSocket.soTimeout = 0
                    TcpLiveness.configure(newSocket, "控制通道", log)
                    if (!publishControl(newSocket, address, port, generation, connectEpoch, fallback = port != target.airPlayPort)) {
                        if (socket !== newSocket) newSocket.close()
                        return false
                    }
                    return true
                } catch (error: IOException) {
                    runCatching { newSocket.close() }
                    if (connectionExpired(generation, connectEpoch)) return false
                    failures += "$host:$port（${error.message}）"
                }
            }
        }
        log(
            "AIRPLAY: 连接失败 - ${failures.joinToString("；")}\n" +
                "  ↳ 若反复失败：确认手机当前连的是接收端热点 \"${target.ssid}\"，" +
                "而不是家里/公司 WiFi（绑定到的网络不对时到达不了车机网段）",
        )
        return false
    }

    /**
     * 解析连接地址。IPv6 link-local 必须带 scope（`%wlan0`）才能被 Java 使用：
     * mDNS 返回的通常是带 scope 的地址，而 0x4301 里的 `fe80::…` 不带——这里补上
     * 当前 WiFi 接口，否则 `connect` 会报 Network is unreachable。
     */
    private fun resolveAddress(host: String): InetAddress {
        val address = InetAddress.getByName(host)
        if (address is Inet6Address && address.isLinkLocalAddress && address.scopeId == 0) {
            val zone = host.substringAfter('%', "").takeIf { it.isNotEmpty() }
            val iface = zone?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() } ?: wifiInterface()
            if (iface != null) {
                return Inet6Address.getByAddress(null, address.address, iface)
            }
        }
        return address
    }

    /** 找承载车机热点流量的接口（IPv6 link-local scope 用）。 */
    private fun wifiInterface(): NetworkInterface? {
        val candidates =
            runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            }.getOrDefault(emptyList())
        return candidates.firstOrNull { nic ->
            nic.isUp &&
                !nic.isLoopback &&
                (nic.name.startsWith("wlan") || nic.name.startsWith("ap") || nic.name.startsWith("eth"))
        } ?: candidates.firstOrNull { nic -> nic.isUp && !nic.isLoopback }
    }

    /**
     * 地址文本：IPv6 链路本地必须带 scope 才能被后续 `InetAddress.getByName` 使用。
     * 统一输出**数字 scope id**（`fe80::1%3`）——接口名形式在不同 ROM 上的解析支持不一致。
     */
    private fun addressLiteral(address: InetAddress): String {
        val text = address.hostAddress ?: return address.toString()
        if (address is Inet6Address && address.scopeId != 0) {
            return "${text.substringBefore('%')}%${address.scopeId}"
        }
        return text
    }

    private fun post(
        path: String,
        body: ByteArray,
    ): ByteArray {
        val (statusLine, responseBody) = request("POST", path, body)
        if (!statusLine.contains("200")) {
            throw IOException("POST $path 应答 [$statusLine]")
        }
        return responseBody
    }

    /**
     * 配对请求（pair-setup / pair-verify）：Apple 客户端与 catplay PairingHelperTx 同款头。
     * carplay 真车实测（catplay TX 方向工作于真实车机）：
     *  - Content-Type: application/pairing+tlv8
     *  - X-Apple-HKP: 2（HomeKit 配对 v2，Apple 客户端的标识头）
     *  - X-Apple-PD: 1（Pair-Derive，pair-verify 专用）
     * 2026-10-11：此前发默认 application/octet-stream 且无这两个头，奥迪对
     * pair-setup/pair-verify 全部回 403（HTTP 层拒绝，未进入 TLV 解析）。
     */
    private fun postPairing(
        path: String,
        body: ByteArray,
        expectedEpoch: Long,
        expectedControl: Socket,
    ): ByteArray {
        val extra =
            buildList {
                add("X-Apple-HKP" to pairingTypeHeader())
                if (path.endsWith("pair-verify")) add("X-Apple-PD" to "1")
            }
        val (statusLine, responseBody) =
            request(
                "POST",
                path,
                body,
                contentType = "application/pairing+tlv8",
                extraHeaders = extra,
                expectedEpoch = expectedEpoch,
                expectedControl = expectedControl,
            )
        // 诊断（真车 403 排查）：请求长度 + 应答状态行/长度/头部字节
        val headHex = responseBody.take(16).joinToString(" ") { "%02x".format(it) }
        log(
            "AIRPLAY: $path req=${body.size}B -> [$statusLine] resp=${responseBody.size}B" +
                if (responseBody.isNotEmpty()) " head=[$headHex]" else "",
        )
        if (!statusLine.contains("200")) {
            throw IOException("POST $path 应答 [$statusLine]")
        }
        return responseBody
    }

    private fun request(
        method: String,
        path: String,
        body: ByteArray,
        timeoutMillis: Int = 10_000,
        contentType: String = "application/octet-stream",
        extraHeaders: List<Pair<String, String>> = emptyList(),
        expectedEpoch: Long? = null,
        allowDuringStop: Boolean = false,
        resolveSessionUri: Boolean = true,
        expectedControl: Socket? = null,
        sessionTeardown: TeardownAttempt? = null,
        onWritten: (() -> Unit)? = null,
    ): Pair<String, ByteArray> {
        val client = socket ?: throw IOException("未连接")
        if (expectedControl != null && expectedControl !== client) throw IOException("控制连接已更替（$method $path）")
        if (writesRevoked.get()) throw IOException("控制通道已关闭（$method $path）")
        // 主线程上 socket 写会抛 NetworkOnMainThreadException，而那时报文已加密、计数已前移：
        // 下一条请求车机解不开，整轮会话被 reset（帕萨特 2026-11-01 23:02:31，点「开启声音」后 0.6 s 断开）。
        // 必须在加密前拒绝。
        if (android.os.Looper
                .getMainLooper()
                ?.isCurrentThread == true
        ) {
            throw IOException("主线程禁止发 RTSP 请求（$method $path）")
        }
        val startedAt = SystemClock.uptimeMillis()
        val queue = java.util.concurrent.LinkedBlockingQueue<Pair<String, ByteArray>>(1)
        val targetPath =
            if (resolveSessionUri) AirPlaySessionUri.resolve(sessionUri, method, path) else path
        val cseq: Int
        synchronized(rtspWriteLock) {
            // 在写锁内复核，防止旧轮心跳/RECORD 在重连后把报文发到新连接。
            if (writesRevoked.get() || client !== socket || (expectedEpoch != null && expectedEpoch != connectionEpoch)) {
                throw IOException("控制连接已更替（$method $path）")
            }
            if (sessionStopping && !allowDuringStop) throw IOException("会话正在结束（$method $path）")
            startReader(client)
            cseq = ++cSeq
            // 先登记再写：响应可能在 write 返回前就到达。登记与 failAllPending 的
            // 快照/清空共用 pendingLock；通道已关时直接失败，绝不登记后白等超时。
            synchronized(pendingLock) {
                if (client !== socket) throw IOException("控制连接已更替（$method $path）")
                if (controlChannelClosed) throw IOException("控制通道已关闭（$method $path）")
                pendingResponses[cseq] = PendingResponse(queue, sessionTeardown)
            }
            try {
                val head =
                    "$method $targetPath RTSP/1.0\r\n" +
                        "CSeq: $cseq\r\n" +
                        "User-Agent: AirPlay/$SENDER_SOURCE_VERSION\r\n" +
                        "Content-Type: $contentType\r\n" +
                        appleClientHeaders() +
                        extraHeaders.joinToString("") { "${it.first}: ${it.second}\r\n" } +
                        "Content-Length: ${body.size}\r\n" +
                        "\r\n"
                val plaintext = head.toByteArray(Charsets.US_ASCII) + body
                val encryption = cipher
                val wire =
                    if (encryption != null) {
                        synchronized(encryption) { encryption.encrypt(plaintext) }
                    } else {
                        plaintext
                    }
                val output = client.getOutputStream()
                if (writesRevoked.get() || client !== socket) throw IOException("控制通道已关闭（$method $path）")
                output.write(wire)
                output.flush()
                onWritten?.invoke()
            } catch (error: Throwable) {
                synchronized(pendingLock) { pendingResponses.remove(cseq) }
                throw error
            }
        }
        val response =
            try {
                queue.poll(timeoutMillis.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
                    ?: throw IOException("RTSP 超时（${timeoutMillis}ms，CSeq=$cseq $method $path）")
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("RTSP 被中断（CSeq=$cseq $method $path）")
            } finally {
                synchronized(pendingLock) { pendingResponses.remove(cseq) }
            }
        if (sessionTeardown?.confirmed == true) {
            synchronized(this) {
                if (sessionTeardown === teardownAttempt) sessionSetupAccepted = false
            }
            sessionTeardown.notifyOwner()
        }
        // 慢应答留痕：>1.5s 说明车机在内部仲裁（同类问题排查的第一手证据）
        val elapsed = SystemClock.uptimeMillis() - startedAt
        if (elapsed > 1_500) {
            log("AIRPLAY: 慢应答 ${elapsed}ms（$method $path，CSeq=$cseq）——等待期间心跳未中断")
        }
        if (response.first == RTSP_CLOSED_MARK) {
            throw IOException("控制通道已关闭（CSeq=$cseq $method $path）")
        }
        lastRequestCSeq.set(cseq)
        return response
    }

    /**
     * 控制通道读线程：统一收包、解密、按 CSeq 把响应派发给对应请求。
     *
     * 为什么必须异步（2026-10-17 实测根因）：奥迪的音频 SETUP 应答要 ~2.7s，此前
     * 「一条连接一把锁 + 同步读响应」会让 feedback 心跳在这段时间完全停摆；车机对
     * feedback 有 ~3s 看门狗——音频 SETUP 期间断供即 reset 事件通道并拆掉整轮会话
     * （日志特征：feedback #1 与 #2 间隔 2.7s、随后 `EVENT: 读取结束 - Connection reset`）。
     * 改为异步后任何长请求都不再阻塞心跳。
     */

    /**
     * 读线程按「加密是否已启用」切分缓冲区：
     * cipher 从 null 变为非 null 的那一刻（pair-verify 完成），此前的明文残渣必须丢弃——
     * 若把明文尾巴拼进密文帧解析，ChaCha 帧边界会错位、后续所有应答都解不出来。
     */
    private fun readLoop(
        client: Socket,
        generation: Int,
    ) {
        var cipherPending = ByteArray(0)
        val framer = RtspFramer()
        var encryptedMode = false
        try {
            val input = client.getInputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                val encryption = cipher
                if (encryption != null && !encryptedMode) {
                    // 切换点：清掉明文侧残留，之后一律走帧解密
                    encryptedMode = true
                    cipherPending = ByteArray(0)
                    framer.reset()
                }
                val data =
                    if (encryption == null) {
                        chunk.copyOf(count)
                    } else {
                        cipherPending += chunk.copyOf(count)
                        val decrypted =
                            try {
                                synchronized(encryption) { encryption.decrypt(cipherPending) }
                            } catch (error: Exception) {
                                log("AIRPLAY: 控制通道解密失败 - ${error.message}")
                                break
                            }
                        cipherPending = decrypted.rest
                        decrypted.data
                    }
                if (data.isEmpty()) continue
                for (message in framer.offer(data)) {
                    dispatchResponse(client, message.firstLine, message.body, message.head)
                }
            }
        } catch (error: IOException) {
            if (error is RtspFrameException && !sessionStopping) {
                log("AIRPLAY: RTSP 分帧拒绝 - ${error.message}")
            }
        } finally {
            val waiting =
                synchronized(pendingLock) {
                    if (generation != readerGeneration || socket !== client) {
                        null
                    } else {
                        takePendingResponses()
                    }
                }
            if (waiting != null) {
                failPendingResponses(waiting, "控制通道读线程结束")
                val recordedPeerClose =
                    synchronized(this) {
                        if (socket === client && !sessionStopping && socketLease?.isClosed() != true) {
                            livenessMonitor.recordTcpConfirmedDisconnect("peer_closed")
                            true
                        } else {
                            false
                        }
                    }
                if (recordedPeerClose) {
                    logLivenessTransitionIfChanged()
                    onControlChannelClosed?.invoke()
                }
            }
        }
    }

    /** 控制通道报文（CSeq 派发用；head 供诊断与请求/应答分类）。 */
    private class RtspMessage(
        val statusLine: String,
        val body: ByteArray,
        head: String,
    ) {
        val responseCode =
            CONTROL_STATUS
                .matchEntire(statusLine)
                ?.groupValues
                ?.get(1)
                ?.toInt()
        val requestProtocol = CONTROL_REQUEST.matchEntire(statusLine)?.groupValues?.get(1)
        val cseq = sequenceNumber(head)

        private fun sequenceNumber(head: String): Int? {
            var sequence: Int? = null
            var sequenceHeader = false
            for ((index, line) in head.splitToSequence("\r\n").withIndex()) {
                if ('\r' in line || '\n' in line) return null
                if (index == 0) continue
                if (sequenceHeader && (line.startsWith(' ') || line.startsWith('\t'))) return null
                sequenceHeader = line.startsWith("CSeq:", ignoreCase = true)
                if (!sequenceHeader) continue
                if (sequence != null) return null
                val raw = line.substringAfter(':').trim(' ', '\t')
                if (raw.isEmpty() || raw.any { it !in '0'..'9' }) return null
                sequence = raw.toIntOrNull() ?: return null
            }
            return sequence
        }
    }

    private fun dispatchResponse(
        client: Socket,
        statusLine: String,
        body: ByteArray,
        head: String,
    ) {
        val message = RtspMessage(statusLine, body, head)
        val sequence = message.cseq
        val code = message.responseCode
        synchronized(pendingLock) {
            if (client !== socket) return
            if (code != null && sequence != null) {
                if (code < 200) return
                pendingResponses.remove(sequence)?.let { pending ->
                    responseHeads[sequence] = head
                    if (code == 200) pending.session?.confirm()
                    pending.queue.offer(message.statusLine to message.body)
                    return
                }
            }
        }
        // 无匹配：车机可能在控制通道上发自己的请求（须回 200 否则它会拆通道）。
        // 仅节流留痕，不静默丢弃——此前同步实现会把它错当成前一个请求的应答。
        unmatchedMessages++
        if (unmatchedMessages <= 5) {
            log(
                "AIRPLAY: 控制通道无匹配报文（#$unmatchedMessages）" +
                    "[$statusLine] cseq=$sequence request=${message.requestProtocol != null} body=${body.size}B",
            )
        }
        if (message.requestProtocol != null) {
            // 复用请求 CSeq 回空应答（与事件通道同一约定）
            runCatching {
                val payload =
                    "${message.requestProtocol} 200 OK\r\nContent-Length: 0\r\n" +
                        (sequence?.let { "CSeq: $it\r\n" } ?: "") + "\r\n"
                val encryption = cipher
                synchronized(rtspWriteLock) {
                    if (writesRevoked.get() || socket !== client) return@runCatching
                    val out = client.getOutputStream()
                    out.write(
                        if (encryption != null) {
                            synchronized(encryption) { encryption.encrypt(payload.toByteArray(Charsets.US_ASCII)) }
                        } else {
                            payload.toByteArray(Charsets.US_ASCII)
                        },
                    )
                    out.flush()
                }
            }
        }
    }

    /** 无匹配报文计数（节流日志用）。 */
    private var unmatchedMessages = 0

    private fun takePendingResponses(): List<java.util.concurrent.LinkedBlockingQueue<Pair<String, ByteArray>>> {
        val waiting = ArrayList<java.util.concurrent.LinkedBlockingQueue<Pair<String, ByteArray>>>()
        synchronized(pendingLock) {
            controlChannelClosed = true
            // 请求线程仍可能因超时/响应并发移除表项。不能用 values.toList()：Kotlin 在 size==1
            // 时直接 next()，若表项恰好被移除会抛 NoSuchElementException，导致其余请求无法唤醒。
            pendingResponses.forEach { _, pending -> waiting.add(pending.queue) }
            pendingResponses.clear()
        }
        return waiting
    }

    private fun failPendingResponses(
        waiting: List<java.util.concurrent.LinkedBlockingQueue<Pair<String, ByteArray>>>,
        reason: String,
    ) {
        if (waiting.isEmpty()) return
        log("AIRPLAY: $reason——唤醒 ${waiting.size} 个待响应请求")
        waiting.forEach { it.offer(RTSP_CLOSED_MARK to ByteArray(0)) }
    }

    private fun startReader(client: Socket) {
        val previous: Socket?
        synchronized(pendingLock) {
            if (client !== socket) throw IOException("控制连接已更替")
            if (readerSocket === client && readerThread?.isAlive == true) return
            // 读线程已在这条连接上以 EOF/异常退出：连接已被对端关掉，不能在死连接上另起读线程并清掉
            // controlChannelClosed——那样后续请求会写进死连接、白等满超时（帕萨特 2026-11-01 22:08：
            // SETUP 后通道被关，/info 仍等了 10 s 才失败，推迟了按邀请重连）。
            if (readerSocket === client && controlChannelClosed) throw IOException("控制通道已被接收端关闭")
            previous = readerSocket
            readerSocket = client
            val generation = ++readerGeneration
            controlChannelClosed = false
            readerThread =
                Thread({ readLoop(client, generation) }, "airplay-rtsp-reader").apply {
                    isDaemon = true
                    start()
                }
        }
        // 旧 socket 由本线程持有其输入流：必须关掉（会抛 SocketException 让旧读线程退出），
        // 否则两个读线程可能阻塞在同一连接上抢包——异步派发后这会导致响应错投
        if (previous != null && previous !== client) {
            runCatching { previous.close() }
        }
    }

    /** 待响应的 CSeq → 响应队列（异步派发；feedback 不再被长请求饿死）。 */
    private class PendingResponse(
        val queue: java.util.concurrent.LinkedBlockingQueue<Pair<String, ByteArray>>,
        val session: TeardownAttempt?,
    )

    private val pendingResponses = mutableMapOf<Int, PendingResponse>()

    /** 保护 pendingResponses 的登记/移除/快照/清空与 controlChannelClosed 的置位。 */
    private val pendingLock = Any()

    /** 写侧串行：CSeq 分配 + 加密器写计数 + socket 写必须原子（读侧在独立线程）。 */
    private val rtspWriteLock = Any()

    private var readerThread: Thread? = null
    private var readerSocket: Socket? = null

    /** 读线程代次：重连后旧线程不得清理新会话的待响应表。 */
    private var readerGeneration = 0

    /**
     * 当前控制连接是否已被对端关掉（当前读线程以 EOF/异常退出；新读线程启动时清零）。
     *
     * 帕萨特 2025（VW4211）对「没等到 ctrl 邀请就连入」的会话：初始 SETUP 照回 200，
     * 随即关控制通道——SETUP 看似成功，/info、事件通道与屏幕流全部失败。调用方据此
     * 区分「被车机拒绝」与真正可用的会话。
     */
    @Volatile
    var controlChannelClosed: Boolean = false
        private set

    /** 最近一次 RTSP 响应头（按 CSeq 存：读线程与请求线程并发，单一字段会错配到别的请求）。 */
    private val responseHeads = java.util.concurrent.ConcurrentHashMap<Int, String>()

    /** 本线程最近一次 request() 的 CSeq（诊断取响应头用；ThreadLocal 避免并发错配）。 */
    private val lastRequestCSeq = ThreadLocal<Int>()

    /** 取本线程最近一次请求的响应头（诊断用；读不到返回空串）。 */
    private fun lastResponseHeadOfRequest(): String =
        lastRequestCSeq
            .get()
            ?.let { responseHeads[it] }
            ?.replace("\r\n", " | ")
            .orEmpty()

    // ---- 身份持久化 ----

    internal data class ActiveSessionInfo(
        val host: String?,
        val port: Int,
        val pairingId: String?,
        val receiverPairingId: String?,
        val receiverPublicKey: ByteArray?,
        val controlEncrypted: Boolean,
        val hkpHeader: String,
        val sessionUri: String?,
    )

    internal class RecordedSession(
        val control: Any,
        val info: ActiveSessionInfo,
    ) {
        val order = recordOrder.incrementAndGet()

        @Volatile
        var confirmed = false
    }

    private fun activeSessionInfo(): ActiveSessionInfo =
        ActiveSessionInfo(
            host = receiverHost(),
            port = endpoint.airPlayPort,
            pairingId = activeReceiverIdentity?.pairingId ?: endpoint.deviceIdentifier ?: activeControllerPairingId,
            receiverPairingId = activeReceiverIdentity?.pairingId,
            receiverPublicKey = activeReceiverIdentity?.publicKey?.copyOf() ?: endpoint.publicKey?.let(::hexToBytes),
            controlEncrypted = cipher != null,
            hkpHeader = pairingTypeHeader(),
            sessionUri = sessionUri,
        )

    private fun loadOrCreateIdentity(): ControllerIdentity {
        val preferences = context?.getSharedPreferences("airplay_identity", Context.MODE_PRIVATE)
        val storedId = preferences?.getString("pairingId", null)
        val storedPrivate = preferences?.getString("privateKey", null)
        if (storedId != null && storedPrivate != null) {
            val privateKey = Base64.getDecoder().decode(storedPrivate)
            val publicKey = AirPlayCrypto.ed25519PublicKey(privateKey)
            return ControllerIdentity(storedId, privateKey, publicKey)
        }
        val keyPair = AirPlayCrypto.ed25519Generate()
        val pairingId = UUID.randomUUID().toString()
        preferences
            ?.edit()
            ?.putString("pairingId", pairingId)
            ?.putString("privateKey", Base64.getEncoder().encodeToString(keyPair.privateKey))
            ?.apply()
        return ControllerIdentity(pairingId, keyPair.privateKey, keyPair.publicKey)
    }

    // ---- 工具 ----

    /**
     * 接收端地址（事件通道 / iAP 隧道 / 视频 / 音频共用）。
     *
     * 优先用**配对时真正连通**的那个地址：多地址端点里 IPv4 可能不可达（奥迪热点
     * 常只给链路本地 IPv6），其它通道若各自回头挑 IPv4 就会「控制通道通了、视频通不了」。
     */
    private fun receiverHost(): String? = activeHost ?: EndpointHosts.candidates(endpoint.ipAddresses).firstOrNull()

    /**
     * 会话级 SETUP 自报的 deviceID（接收端用于识别「这是哪台 iPhone」）。
     *
     * 必须是本机真实蓝牙 MAC：WinPlay 2026-10-19 实测按用户选中的 iPhone 蓝牙
     * 地址过滤，占位/假值一律 403；Audi MIB3 与 DiPlay 不校验，所以旧写死值
     * 一直没暴露问题。BT 阶段必然已解析并缓存（0x4300/0x4E0E 也依赖它），
     * 这里优先读缓存避免再起 shell；缓存缺失才走一次阻塞解析。
     */
    private fun setupDeviceId(): String {
        val applicationContext = context ?: return DeviceIdentity.PLACEHOLDER_MAC
        // 缓存命中即返回（BT 阶段已解析）；缺失时才允许一次阻塞查询。
        return DeviceIdentity.cachedBluetoothMac()
            ?: DeviceIdentity.bluetoothMac(applicationContext)
    }

    /** GM A2LL（凯迪拉克 CT5 33 英寸）：只认 0x1D01 自报身份，其他接收端一律走原路径。 */
    private fun isCt5A2llReceiver(): Boolean {
        val signals = endpoint.receiverSignals
        val manufacturer =
            signals.manufacturer
                ?.trim()
                ?.lowercase()
                .orEmpty()
        val model =
            signals.model
                ?.trim()
                ?.uppercase()
                .orEmpty()
        return manufacturer == "general motors" && A2LL_MODEL.matches(model)
    }

    /**
     * 线级 HEVC 门控的唯一实现：`runSetup` 与回放测试共用。
     *
     * 策略层已把 `offerHevc` 收敛为“接收端声明 ∩ 本端可发送”；这里再按本端实际编码能力兜底，
     * 防止旧配置、兼容记忆或未来预设绕过策略层，把未实现的 HEVC 写进 SETUP。
     */
    internal fun sessionSetupHevcFeatureEnabled(
        policyRequest: Boolean,
        codecs: Set<ReceiverCompatibility.VideoCodec> = LocalVideoCapability.sendableCodecs,
    ): Boolean = LocalVideoCapability.canOfferHevc(policyRequest, codecs)

    /**
     * 构造会话级 SETUP 报文体（拆出来是为了单测：deviceID 一旦退回写死假值，
     * WinPlay 这类按设备过滤的接收端会直接 403，且现象是 45 秒后才断开）。
     */
    internal fun buildSessionSetupBody(
        deviceId: String,
        timingPort: Int,
        /** false = 未配对/未加密会话：必须显式带 `et=NONE`（catplay do_initial_setup 同款）。 */
        encrypted: Boolean = true,
        /** 本机 Wi-Fi 地址；取不到时沿用 catplay 的占位值。 */
        macAddress: String = PLACEHOLDER_WIFI_MAC,
        /**
         * false = 不提议 `mainBuffered`：本端没有 type 103 缓冲音频发送端。
         *
         * 会话路径传入的是 `Policy.offerMainBufferedAudio && SENDER_IMPLEMENTS_BUFFERED_AUDIO`
         * 的交集；这里的默认值只服务直接构造报文的测试/诊断调用，保持历史行为。
         */
        includeMainBuffered: Boolean = true,
        /** false = 不提议 `hevc`：本端只发送 H.264；默认关闭，避免能力声明与编码器不一致。 */
        includeHevc: Boolean = false,
        /** 非 null = 复用同一次 SETUP 重试的会话标识；只允许 SETUP 500 重试更换 macAddress。 */
        sessionUuid: String? = null,
        sessionCorrelationUuid: String? = null,
    ): ByteArray {
        val features =
            CONTROLLER_FEATURES
                .filter { includeMainBuffered || it != "mainBuffered" }
                .filter { includeHevc || it != "hevc" }
        val fields =
            linkedMapOf<String, Any?>(
                "deviceID" to deviceId,
                "macAddress" to macAddress,
                "name" to SENDER_CLIENT_NAME,
                "model" to "iPhone14,2",
                "osName" to "iPhone OS",
                "osBuildVersion" to "19A404",
                "osVersion" to "15.0.2",
                // iPhone 自己的 AirPlay 版本（catplay 实证值）；此前误用车机的 320.17.7
                "sourceVersion" to SENDER_SOURCE_VERSION,
                "timingPort" to timingPort.toLong(),
                "sessionUUID" to
                    (
                        sessionUuid
                            ?: java.util.UUID
                                .randomUUID()
                                .toString()
                                .uppercase()
                    ),
                "sessionCorrelationUUID" to
                    (
                        sessionCorrelationUuid
                            ?: java.util.UUID
                                .randomUUID()
                                .toString()
                                .uppercase()
                    ),
                "statsCollectionEnabled" to false,
                "updateSessionRequest" to false,
                "keepAliveLowPower" to true,
                "features" to features,
            )
        if (!encrypted) {
            // AirPlayEncryptionType::NONE = 1<<0（catplay 未走 /pair-setup 时的降级值）。
            // 缺这个键时严格接收端可能把会话当成「加密但无密钥」而拒绝。
            fields["et"] = 1L
        }
        return BinaryPlist.encode(fields)
    }

    private fun typeName(value: Any?): String =
        when (value) {
            null -> "null"
            is ByteArray -> "data(${value.size}B)"
            is List<*> -> "list(${value.size})"
            is Map<*, *> -> "dict(${value.size})"
            is String -> "str(${value.length})"
            else -> value.javaClass.simpleName
        }

    /**
     * `/info displays[].uuid` 统一字符串化。
     *
     * 三种编码都见过：字符串（奥迪 "0"/"1"、部分固件给 36 位 UUID）、
     * **16 字节 UUID 类型**（bplist 0xB，`toString()` 会变成 `[B@1f2e3d4` 这种垃圾）、
     * CFKeyedArchiver 的 UID（整数）。屏幕流 SETUP 里的 `uuid` 必须与接收端声明的
     * **完全一致**，否则车机可能收下流却不往任何屏上绑（表现为「连上了没画面」）。
     */
    private fun uuidText(value: Any?): String? =
        when (value) {
            null -> null
            is String -> value.takeIf { it.isNotBlank() }
            is ByteArray ->
                if (value.size == 16) {
                    val hex = value.joinToString("") { "%02x".format(it) }
                    "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                        "${hex.substring(16, 20)}-${hex.substring(20)}"
                } else {
                    value.joinToString("") { "%02x".format(it) }
                }
            is Number -> value.toString()
            else -> value.toString().takeIf { it.isNotBlank() }
        }

    private fun logInfoSummary(root: Map<*, *>) {
        // 顶层字段全量清单（键: 类型）——车机把能力藏在哪个键下一目了然，避免只认得
        // Apple 官方那几个键（宝马 iD9 的 HID 声明可能就在我们没解析的键上）
        log(
            "AIRPLAY: /info 顶层字段(${root.size})=" +
                root.entries.joinToString(" ") { (key, value) -> "$key:${typeName(value)}" },
        )
        // 任何名字里带 hid 的键都完整打印（设备清单 + 描述符是触摸通路的前提）
        root.entries
            .filter { (key, _) -> key.toString().contains("hid", ignoreCase = true) }
            .forEach { (key, value) -> log("AIRPLAY: /info $key=$value") }
        val features = root["features"] as? Long
        log(
            "AIRPLAY: /info 摘要 name=${root["name"]} model=${root["model"]} " +
                "deviceID=${root["deviceID"]}" +
                if (features != null) " features=0x${features.toString(16)}" else "",
        )
        val displays = root["displays"] as? List<*>
        displays?.forEachIndexed { index, display ->
            log("AIRPLAY: /info displays[$index]=$display")
            if (display is Map<*, *>) {
                log(
                    "AIRPLAY: /info displays[$index] 键值=" +
                        display.entries.joinToString(" ") { (key, value) ->
                            "$key=${value.toString().take(80)}"
                        },
                )
            }
        }
        // displayPanels 是车机自述的物理面板与它期望接收视频流的表面（initialVideoStreams），
        // 可能与 displays[0] 的高度不同（issue #62 奔驰 MB_E-P-4：1728 vs 1278）。我们按
        // displays[0] 编码，若车机按 panel 建画布就会「流送达却没画面」——两组几何并列记录。
        val panels = root["displayPanels"] as? List<*>
        if (displays != null || panels != null) {
            log("AIRPLAY: /info 显示表面 → ${DisplaySurfaceReport.describe(displays?.firstOrNull() as? Map<*, *>, panels)}")
        }
        log("AIRPLAY: /info C4-0 显示能力 → ${DisplaySurfaceReport.describeCapabilities(root)}")
        log("AIRPLAY: /info C4-2 shadow 几何 → ${DisplaySurfaceReport.describeShadowDiff(root)}")
        // 音频能力逐条打印（整行 /info 的日志会被截断，audioFormats 恰好落在截断处）：
        // 各车机为 type=100 声明的 audioType 档位与位图差异很大，协商依赖这些明细
        (root["audioFormats"] as? List<*>)?.forEachIndexed { index, entry ->
            val format = entry as? Map<*, *> ?: return@forEachIndexed
            val output = (format["audioOutputFormats"] as? Number)?.toLong() ?: 0L
            val input = (format["audioInputFormats"] as? Number)?.toLong() ?: 0L
            log(
                "AIRPLAY: audioFormat[$index] type=${format["type"]} audioType=${format["audioType"]} " +
                    "output=0x${output.toString(16)} input=0x${input.toString(16)}" +
                    "（PCM48k立体声 bit15=${if ((output and (1L shl 15)) != 0L) "✓" else "✗"}）",
            )
        }
        (root["audioLatencies"] as? List<*>)?.forEachIndexed { index, entry ->
            val latency = entry as? Map<*, *> ?: return@forEachIndexed
            log(
                "AIRPLAY: audioLatency[$index] type=${latency["type"]} audioType=${latency["audioType"]} " +
                    "in=${latency["inputLatencyMicros"]} out=${latency["outputLatencyMicros"]}",
            )
        }
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val cleaned = hex.trim()
        if (cleaned.length % 2 != 0) return null
        return try {
            ByteArray(cleaned.length / 2) { index ->
                cleaned.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        } catch (_: NumberFormatException) {
            null
        }
    }
}

/**
 * 配对失败重试退避（纯函数，回放测试钉死）：403 = 真车「信任已建立、车机未就绪」
 * 状态（真机 sysdiagnose：就绪窗约 18~20s，期间高频重试可能一直重置其状态机）；
 * 其余失败（端口未开等）保持快速轮询等邀请。
 */
internal fun pairingRetryBackoffMs(failureMessage: String): Long = if (failureMessage.contains("403")) 5_000L else 500L

/** auth-setup 应答结构：32 字节对端公钥 + 4 字节大端证书长度 + 证书 + 4 字节大端签名长度 + 签名。 */
internal fun describeAuthSetupResponse(response: ByteArray): String {
    if (response.size < 36) return "（应答过短）"

    fun lengthAt(offset: Int): Int? =
        if (offset + 4 > response.size) {
            null
        } else {
            (0 until 4).fold(0) { value, index -> (value shl 8) or (response[offset + index].toInt() and 0xFF) }
        }
    val certLength = lengthAt(32)?.takeIf { it in 0..(response.size - 36) } ?: return "（证书长度非法）"
    val signatureLength = lengthAt(36 + certLength)?.takeIf { 40 + certLength + it == response.size }
    return "公钥=32B 证书=${certLength}B 签名=${signatureLength?.let { "${it}B" } ?: "长度不符"}"
}
