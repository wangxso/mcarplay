package com.mcarplay.app.airplay

import android.content.Context
import android.os.SystemClock
import com.mcarplay.app.compat.CompatibilityMemory
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.iap2.EmptyMediaCatalog
import com.mcarplay.app.iap2.FileTransferSender
import com.mcarplay.app.iap2.Iap2ControlStream
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2LinkPacket
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.Iap2Notifications
import com.mcarplay.app.iap2.MfiLengthMemory
import com.mcarplay.app.iap2.NowPlayingSession
import com.mcarplay.app.iap2.NowPlayingState
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.iap2.RouteGuidance
import com.mcarplay.app.iap2.RouteGuidanceCodec
import com.mcarplay.app.iap2.RouteGuidanceSession
import com.mcarplay.app.input.ConsumerKeys
import com.mcarplay.app.input.HidActionKind
import com.mcarplay.app.input.HidCalibrationResult
import com.mcarplay.app.input.HidChannel
import com.mcarplay.app.input.HidKeyCalibration
import com.mcarplay.app.input.HidNavigation
import com.mcarplay.app.input.MediaKeyEdge
import com.mcarplay.app.input.RawHidFrame
import com.mcarplay.app.input.TouchReports
import java.security.SecureRandom
import java.util.TimeZone
import java.util.UUID

/**
 * 事件通道上的虚拟 iAP2 链路（AirPlay 会话之上的「WiFi 隧道」），一条实现服务三种形态：
 *
 *  - **DiPlay（type-130 隧道）**：出站写隧道 TCP；链路协商用「回显先行」语义
 *    （对端引擎硬性期望，见 [Iap2LinkEngine.echoFirst]）；
 *  - **Audi MIB3（事件通道 + 控制通道 POST）**：真机时序（AADisplay 以 Frida 挂
 *    越狱 iPhone mediaserverd 抓包确认）——**屏幕流 SETUP 成功后由手机主动发一次
 *    DETECT（经控制通道 POST /command 的 iAPSendMessage）→ 车机回 SYN（事件通道）
 *    → 手机回 SYN|ACK（控制通道）**，随后控制会话整段重跑：0x1D00 → 0x1D01 →
 *    0x1D02+0xAA00 →（0xAA06 → 0xAA00）→ 0xAA02 挑战 20B → 0xAA03 → 0xAA05 →
 *    手机突发消息 → 应答车机订阅。**只回显空 ACK 的话 MIB3 约 10~12 秒整链拆除**
 *    （本仓库 2026-10-19 两轮实车日志 10.2s 复现，此前误判为心跳缺失）；
 *  - **旧事件形态 / 明文会话**：marker 一问一答回显（保持历史行为）。
 *
 * 车机→手机的链路字节统一从事件通道 iAPSendMessage 进来（[onCarBytes]）；
 * 手机→车机按形态分流（隧道 TCP / 控制通道 POST <-- 默认）。**方向不能对调**：
 * 出站写在事件通道上车机不读（Frida 结论；2026-10-20 Honda HFT 实测复现——
 * 出站改到事件通道后，车机 20 分钟内一条 FF5A 同步包都没回，只按 1Hz 重发 marker）。
 */
class VirtualIap2Link(
    private val log: (String) -> Unit,
    /** 事件通道 iAPSendMessage 出站（旧形态兜底）。 */
    private val sendEventIap: (ByteArray) -> Boolean,
    /** 控制通道 iAPSendMessage 出站（MIB3 手机侧帧的唯一正确通道）。 */
    private val sendControlIap: (ByteArray) -> Unit,
    /** DiPlay type-130 隧道写入口（每次出站动态取用，可为 null）。 */
    private val tunnelWriter: () -> AirPlayClient.IapTunnelClient?,
    /** 节拍线程存活条件（宿主控制连接未关）。 */
    private val alive: () -> Boolean,
    /**
     * 实例作用域记忆的持久化上下文；null = 进程内记忆。
     * AirPlayClient 只在实验开关打开时传入，关闭时旧 [MfiLengthMemory] 路径保持进程内语义。
     */
    private val mfiContext: Context? = null,
    /** 时钟（单测可注入）。 */
    private val nowMillis: () -> Long = { SystemClock.uptimeMillis() },
    /** true 表示控制 iAP 写回调在返回前已同步交给传输层；异步 POST 路径必须保持 false。 */
    private val controlIapOutputIsSynchronous: Boolean = false,
    notificationIdempotence: Boolean = Iap2Notifications.IDEMPOTENCE_ENABLED,
    private val compatibility: () -> ReceiverCompatibility.Policy = { ReceiverCompatibility.resolve(ReceiverProfile.Signals()) },
    private val deviceUuid: () -> String? = { null },
    /** C3-3 实验：隧道 MFi 是否走实例作用域记忆；null = 读取 [CompatibilityMemory.tunnelMfiScopeEnabled]。 */
    private val memoryScopeOverride: Boolean? = null,
    /** 宿主主动停止/用户取消：与普通链路失败区分，避免把取消写入长度结论。 */
    private val sessionCancelled: () -> Boolean = { false },
    /**
     * GM A2LL（凯迪拉克 CT5 33 英寸 / Cinemo）：抑制车机未声明可收的 iAP2 初始突发
     * （0xA100 / 0xFFFA / 0xFFF0）。车机收到其中一条后约 0.1 秒内会要求重建链路，
     * 表现为出画约 20 秒后断连；其他接收端必须保持原突发不变。
     */
    private val suppressUndeclaredBurst: () -> Boolean = { false },
) {
    private val notifications = Iap2Notifications(notificationIdempotence)
    private val lock = Any()
    private var engine = newEngine()
    private val nowPlayingSession = NowPlayingSession()
    private val routeGuidanceSession = RouteGuidanceSession()
    private var pendingSeekMs: Long? = null
    private var invalidCsmLengthLogged = false
    private var parser = newParser()
    private var frameCount = 0
    private var eaCount = 0
    private var started = false

    /** 受控台架启用：只在原本要发的首条挑战超限、且有单帧后备档位时试探一次。 */
    @Volatile
    internal var probeOversizedCsm: Boolean = CSM_REASSEMBLY_PROBE_ENABLED

    @Volatile
    internal var beforeInboundFeed: ((ByteArray) -> Unit)? = null

    /** 车机自己的 marker 已触发控制通道协商；主动 detect 由宿主在调用 armMib3 时同步置位。 */
    var onControlLinkStarted: (() -> Unit)? = null

    private enum class CsmReassembly { UNKNOWN, PROBING, CONFIRMED, SINGLE_PACKET }

    private var csmReassembly = CsmReassembly.UNKNOWN
    private var csmProbeLastSequence: Int? = null
    private var csmProbeTailFlushed = false

    private data class DeferredCsm(
        val frame: ByteArray,
        val optional: Boolean,
    )

    private val deferredCsms = ArrayDeque<DeferredCsm>()

    // ---- DiPlay 隧道路径状态 ----
    private var tunnelCsmStarted = false
    private var tunnelIdentified = false

    /** 同步回显待投递（隧道门闸：回显真正写进隧道 TCP 后才允许发 0x1D00）。 */
    private var pendingEchoFlush = false
    private var tunnelEchoDelivered = false

    // ---- MIB3 路径状态 ----
    private var mib3Armed = false
    private var screenSetupCompleted = false
    private var peerProbeSeen = false
    private var pendingProbeReply: (() -> Unit)? = null

    /**
     * 车机链路代际（枚举与判定收口在 [ReceiverProfile]，判定依据随 PROFILE/IAPLINK
     * 日志输出）。
     *
     * **2026-10-23 二次定谳：marker 协商不再按代际分派**——所有车机都必须完成链路
     * 协商（车机 marker = 它在等我们的会话表，1Hz 无限重发；不回应则链路永远到不了
     * NORMAL，RECORD 后 ~10s 被车机拆链：0.1.9 实测 10.17s、0.1.17 实测 10.18s）。
     * 此前 0.1.16/0.1.17 曾对 CLASSIC_MIB3 忽略 marker，依据是「0.1.9 忽略 marker
     * 时奥迪照常进入」——该论断被 0.1.9 自己的日志（10.17s 拆链）与 0.1.17 车主日志
     * 推翻。当年「协商挂起车机 UI 卡原界面」的真因是协商完成后缺 modesChanged 重申
     * （见 [onControlSessionComplete]）。
     *
     * 代际现在仅用于日志与未来分派，marker 策略统一：按阈值升级协商（Honda HFT 的
     * 媒体键载体在建链后的 0x6802 里，奥迪的切屏前提是链路 NORMAL + 资源重声明）。
     */
    private var generation: ReceiverProfile.LinkGeneration = ReceiverProfile.LinkGeneration.EVENT_LINK
    private var mib3SynAckQueued = false
    private var mib3CsmStarted = false
    private var mib3Identified = false
    private var mib3WifiConfigurationSupported = false
    private var mib3AuthStage = 0
    private var mib3MarkerIgnores = 0
    private var mib3DeferredLogs = 0
    private var mib3WirelessSessionId: String? = null
    private var mib3ControlSessionNotified = false
    private var loggedControlFrames = 0

    /**
     * MIB3 突发发出后车机订阅/后续消息的到达情况（issue #62 观测点）。
     *
     * 奔驰 MB_E-P-4（AirPlay 480.7.4）报告里 MFi 认证「自报成功」、突发也已投递，但 109 s 内
     * 车机**一条订阅都没有**（0x4157/0x4154/0x4170/0x5000/0x6800 都没往返），同期车机不显示
     * 画面、点 CarPlay 图标无反应。真机（奥迪 MIB3）在突发后立即回这批订阅；缺失说明车机
     * 可能不认为这是有效 CarPlay 会话。这里只记录「突发后多久、收到哪些订阅」，不改变时序。
     */
    private var mib3Subscriptions = Mib3SubscriptionWatchdog(Mib3SubscriptionWatchdog.WINDOW_MILLIS)

    /**
     * 事件通道链路模式（2026-10-20 Honda HFT 实测新增）。
     *
     * 车机在**事件通道**上以发起方姿态反复发 SYN marker（`FF 55 02 00 EE 10`，
     * 每秒一次、连续上百次），等的是我们对它回一个 marker 才会继续发同步包。
     * 而 [armMib3] 的 detect 走的是**控制通道**——车机看不到，于是永远重发。
     *
     * 连续第 [EVENT_LINK_MARKER_THRESHOLD] 个 marker 起判定它确实在等回应，
     * 切到本模式：出入站都走事件通道，marker 应答 + 同步包协商即可建链。
     * 链路建立后车机才会发 0x5000（NowPlaying 订阅）、0x6800（StartHID）、
     * 0x6802（HID 报告 = 方向盘/面板媒体键）——切歌按键的载体就在这里。
     */
    private var eventLinkArmed = false
    private var eventLinkMarkers = 0
    private var eventCsmStarted = false

    /**
     * 控制通道协商轮次（2026-10-20 Honda HFT 定案后新增）。
     *
     * 车机的 marker 从**事件通道入站**，但它的 iAP2 栈只从**控制通道**（RTSP
     * POST /command 的 iAPSendMessage）读我们发的字节——项目原有 Frida 结论就写着
     * 「写在事件通道上时车机根本不读」。r5/r6 把出站也挪到事件通道后，车机连一条
     * FF5A 同步包都不回、1Hz 重发 marker 到天亮，正是这一条被踩中。
     *
     * 现在出站回归控制通道：每轮 [armMib3] / [restartControlNegotiation] 发一次
     * 「marker + 本表会话表」，引擎内部按 500ms/1s 重发；[CONTROL_SYN_ROUND_MILLIS]
     * 无进展就进入下一轮，最多 [MAX_CONTROL_SYN_ROUNDS] 轮，之后停在 NEGOTIATING
     * 静默等待（不再打点，避免把车机栈刷懵）。
     */
    private var controlSynRounds = 0
    private var controlSynRoundStartedAtMs = 0L
    private var controlSynGaveUp = false

    /** 未处理的控制会话消息计数（媒体键排查的观测点，见 [maybeRespondControlCsmLocked]）。 */
    private var unknownCsmIds = 0

    /** 上一次记录过的链路状态（只在对日志里出现一次状态迁移）。 */
    private var lastLinkState = Iap2LinkEngine.State.IDLE

    // ---- 车机 HID 媒体键（0x6802）状态 ----
    /** 按下/长按连发的边沿判定（按 HIDComponentIdentifier + Report ID 分组，避免多组件/多 Report ID 互相重置）。 */
    private val hidKeyEdgesByComponent = HashMap<Long, MediaKeyEdge>()

    /** 已打印的参数明细帧数（只打前几帧，之后按需打动作）。 */
    private var hidReportFrames = 0
    private var acceptsLibraryInfo = false
    private var acceptsLibraryUpdates = false
    private var catalogAnnounced = false
    private var mediaRequestsLogged = 0

    // ---- MIB3 隧道 MFi 挑战（按车机持久化记忆；与蓝牙链路**独立记**——同一台车
    // 两条链路的认证后端可能不同，实测 MMI 3315 蓝牙认 32B 而 Frida 隧道是 20B） ----
    private var mfiIdentity: String? = null
    private var mfiMemory = MfiLengthMemory.Entry()
    private var mfiOrder: List<Int> = emptyList()

    /** C3-3 实验开关（默认关）：开启后隧道 MFi 走实例/固件/通道/策略项命名空间。 */
    private val scopedMemoryEnabled = memoryScopeOverride ?: CompatibilityMemory.tunnelMfiScopeEnabled(mfiContext)
    private var mfiScopedNamespace: CompatibilityMemory.Namespace? = null
    private var mfiScopedMemory = MfiLengthMemory.Entry()

    /**
     * 固定隧道 MFi 挑战长度（策略给出；null = 按记忆/基线轮换）。固定时只发这一档、窗口 [PINNED_MFI_WINDOW_MS]，
     * 静默也不再追加挑战，直接 0xAA05。2026-11-02 艾瑞泽 8：车机为 MFi Auth 3.0 芯片，真 iPhone 隧道认证一次 0.45 s；
     * mcarplay 先发 20B 时车机芯片挂约 37 s，后续 32B/16B 排队，会话结束时仍有未完成的认证。
     */
    @Volatile
    var pinnedMfiLength: Int? = null
    private var mfiCertPreferredLength: Int? = null
    private var mfiPosition = -1
    private var mfiCurrentLength = 0
    private var mfiWindowMillis = 0L
    private var mfiChallengeSentAtMs = 0L
    private var mfiFinished = false
    private var authenticationNotified = false

    private fun newParser(): Iap2ControlStream =
        Iap2ControlStream(
            Iap2Csm.Parser { length ->
                if (!invalidCsmLengthLogged) {
                    invalidCsmLengthLogged = true
                    log("IAPLINK: 丢弃非法 CSM 长度 $length（含头应为 ${Iap2Csm.HEADER_BYTES}..${Iap2Csm.MAX_FRAME_BYTES}）")
                }
            },
        )

    private fun newEngine(): Iap2LinkEngine {
        var received = 0
        var sent = 0
        return Iap2LinkEngine().apply {
            piggybackDataAck = true
            onEaData = { bytes -> handleEaData(bytes) }
            onFileTransferData = { bytes -> handleFileTransferDataLocked(bytes) }
            onSynchronizationEchoSent = { pendingEchoFlush = true }
            onPeerSynchronizationAdopted = { sync ->
                log(
                    "IAPLINK: 协商会话表 " +
                        sync.sessions.joinToString(",") { "${it.id}/k${it.kind}/v${it.version}" } +
                        " maxOut=${sync.maxOutgoing} maxLen=${sync.maxLength} " +
                        "retrans=${sync.retransmissionTimeoutMillis}ms maxRetrans=${sync.maxRetransmissions}",
                )
            }
            onFrameReceived = { control, seq, ack, sessionId, size ->
                if (++received <= 20 || (control and 0x80) != 0) {
                    log(
                        "IAPLINK: ← 帧 #$received ctrl=0x${control.toString(16)} " +
                            "seq=$seq ack=$ack sid=$sessionId len=$size",
                    )
                }
            }
            onFrameSent = { control, seq, ack, sessionId, size ->
                if (++sent <= 20 || (control and 0x80) != 0) {
                    log(
                        "IAPLINK: → 帧 #$sent ctrl=0x${control.toString(16)} " +
                            "seq=$seq ack=$ack sid=$sessionId len=$size",
                    )
                }
            }
        }
    }

    /** Detect 终止旧链路。保留 AirPlay 传输与接收端配置，等待新 SYN 建立控制会话。 */
    private fun resetControlLinkLocked() {
        engine = newEngine()
        parser = newParser()
        deferredCsms.clear()
        csmReassembly = CsmReassembly.UNKNOWN
        csmProbeLastSequence = null
        csmProbeTailFlushed = false
        pendingEchoFlush = false
        mib3SynAckQueued = false
        mib3CsmStarted = false
        eventCsmStarted = false
        mib3Identified = false
        mib3AuthStage = 0
        mib3WirelessSessionId = null
        mib3ControlSessionNotified = false
        mib3WifiConfigurationSupported = false
        mfiIdentity = null
        mfiOrder = emptyList()
        mfiMemory = MfiLengthMemory.Entry()
        mfiScopedNamespace = null
        mfiScopedMemory = MfiLengthMemory.Entry()
        mfiCertPreferredLength = null
        mfiPosition = -1
        mfiCurrentLength = 0
        mfiFinished = false
        authenticationNotified = false
        mib3Subscriptions = Mib3SubscriptionWatchdog(Mib3SubscriptionWatchdog.WINDOW_MILLIS)
        controlSynRounds = 0
        controlSynGaveUp = false
        noteLinkStateLocked()
    }

    init {
        Thread(
            {
                while (alive()) {
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    var seekToNotify: Long? = null
                    synchronized(lock) {
                        engine.advanceTime(System.nanoTime() / 1_000_000L)
                        pollTransferTimeoutsLocked()
                        drainLocked()
                        // 未布防时 watchdog 自身返回 null；不在这里按 mib3Armed 过滤，
                        // 因为 Honda 事件链路形态也可能走到突发（见 sendMib3BurstLocked）。
                        mib3Subscriptions.poll(nowMillis())?.let { log("IAPLINK: $it") }
                        seekToNotify = consumePendingSeekLocked()
                    }
                    seekToNotify?.let { pos -> onNowPlayingSeek?.invoke(pos) }
                }
            },
            "iap-link-pacer",
        ).apply {
            isDaemon = true
            start()
        }
    }

    /** 事件形态启动：服务端待命（收到 marker 回 marker，等车机 SYN）。 */
    fun begin() {
        synchronized(lock) {
            if (started) return
            started = true
            engine.enterNegotiating()
        }
    }

    /**
     * 屏幕流 SETUP 完成但本接收端没有主动 detect 证据：只等待车机在事件通道发 marker。
     * 原始实现对所有加密 EVENT_LINK 会话都先发一次 MIB3 detect；issue #223 的 CarLetter
     * 在发出该未请求 `POST /command` 的轮次中复位，但报告尚未隔离该命令与其它步骤的
     * 因果。被动模式仍保留 Honda HFT 的 marker 升级路径，只是不先替车机发起探测。
     */
    fun prepareForReceiverMarkers() {
        synchronized(lock) {
            begin()
            if (screenSetupCompleted) return
            screenSetupCompleted = true
            log("IAPLINK: 屏幕 SETUP 完成——等待车机 marker，不主动发控制通道 detect")
        }
    }

    /** XT5 can send its first probe on either side of screen SETUP. */
    fun replyWhenProbed(onArmed: () -> Unit) {
        synchronized(lock) {
            begin()
            if (mib3Armed || pendingProbeReply != null || tunnelWriter() != null) return
            screenSetupCompleted = true
            pendingProbeReply = onArmed
            if (peerProbeSeen) replyToProbeLocked()
        }
    }

    private fun replyToProbeLocked() {
        val onArmed = pendingProbeReply ?: return
        pendingProbeReply = null
        log("IAPLINK: XT5 V7 已收到车机探测，屏幕就绪，开始应答")
        armMib3()
        onArmed()
    }

    /**
     * MIB3 布防（屏幕流 SETUP 成功后调用，且仅一次）：主动向**控制通道**发一次 DETECT。
     * 必须等 SETUP 完成后再发——早发会在 SETUP 交换期间被冲掉（Frida 结论）；此后
     * 车机的 marker 都是探测重发，真机（MIB3）回一次 SYN 就不再重发。
     *
     * 注意这里**只发裸 marker**：MIB3 的时序是「它回 SYN → 我们回 SYN|ACK」，
     * 提前把会话表拍过去反而会打乱它的状态机（见 [Iap2LinkEngine.startResponder]
     * 的实测记录）。车机若像 Honda HFT 那样反复重发 marker，才由
     * [startControlRoundLocked] 升级成「marker + 本表会话表」并重试。
     */
    fun armMib3() {
        synchronized(lock) {
            begin()
            if (mib3Armed) return
            screenSetupCompleted = true
            mib3Armed = true
            sendControlIap(Iap2LinkEngine.MARKER)
            log("IAPLINK: MIB3 detect 已发（控制通道 iAPSendMessage，代际=$generation）——等待车机")
        }
    }

    /**
     * 显式声明车机链路代际（布防前后均可，幂等）。代际现仅用于日志与未来分派，
     * marker 协商策略全代际统一（2026-10-23 二次定谳，见 [generation] 文档）。
     */
    fun setGeneration(generation: ReceiverProfile.LinkGeneration) {
        synchronized(lock) {
            if (this.generation == generation) return
            this.generation = generation
            log("IAPLINK: 链路代际 → $generation")
        }
    }

    /** 会话结束时报告 MIB3 订阅情况（issue #62：突发后一条订阅都没有是关键证据）。 */
    fun mib3SubscriptionSummary(): String = mib3Subscriptions.summary(nowMillis())

    /** 本轮是否真的发出过 MIB3 突发（决定会话结束时是否值得记订阅汇总）。 */
    val mib3BurstSent: Boolean get() = mib3Subscriptions.armed

    /**
     * 调试/特殊形态用：强制开启一轮控制通道协商（正常路径由车机 marker 触发）。
     * 一经调用，后续 marker 按协商态处理。
     */
    fun forceControlNegotiation(reason: String) {
        synchronized(lock) {
            if (tunnelWriter() != null) return
            eventLinkArmed = true
            onControlLinkStarted?.invoke()
            startControlRoundLocked(reason)
        }
    }

    /**
     * MIB3 控制会话完成回调（auth+burst 发出时触发一次）：宿主应在此之后按
     * AADisplay r17 验证过的时序重申 modesChanged 资源声明（+1.5s 首发、
     * +4/+12/+30s 重申）。**082446 定谳**：协商/MFi/订阅全部成功但只在会话
     * 建立早期声明过一次资源 → 车机全程健康却永不切到 CarPlay 画面——第二控制
     * 会话把车机的资源仲裁重置了一遍，旧声明已失效，它在等一份新的。
     * 注意不得在 0xAA00/0xAA05 进行中声明（与 iAP POST 抢控制通道会把奥迪搞死，
     * AADisplay 注释原话），必须等 burst 完成。
     */
    var onControlSessionComplete: (() -> Unit)? = null

    /** 网络 iAP 已收到本轮挑战应答并发送 AA05；不包含 MIB3 专属的资源突发。 */
    var onAuthenticationComplete: (() -> Unit)? = null

    /**
     * 开一轮控制通道协商：marker + 本表同步包（会话 10/11/12），刷新引擎重发节拍。
     */
    private fun startControlRoundLocked(reason: String) {
        val now = nowMillis()
        controlSynRounds++
        controlSynRoundStartedAtMs = now
        engine.initiate(now)
        log(
            "IAPLINK: 控制通道 marker + 本表同步包（第 $controlSynRounds/$MAX_CONTROL_SYN_ROUNDS 轮，$reason）" +
                "——等车机同步包（FF5A）",
        )
        drainLocked()
    }

    /** 车机链路字节入口（事件通道 iAPSendMessage 的 data）。 */
    fun onCarBytes(bytes: ByteArray) {
        var seekToNotify: Long? = null
        val sentSequenceAtArrival = engine.sentSequenceAtWireSnapshot()
        beforeInboundFeed?.invoke(bytes)
        synchronized(lock) {
            // 隧道存在时切换「回显先行」协商语义（DiPlay 对端引擎硬性期望）
            engine.echoFirst = tunnelWriter() != null
            val isMarker = bytes.contentEquals(Iap2LinkEngine.MARKER)
            if (isMarker &&
                tunnelWriter() == null &&
                mib3Armed &&
                (engine.state == Iap2LinkEngine.State.NORMAL || engine.state == Iap2LinkEngine.State.IDLE)
            ) {
                if (engine.state == Iap2LinkEngine.State.NORMAL) resetControlLinkLocked()
                sendControlIap(Iap2LinkEngine.MARKER.copyOf())
                log("IAPLINK: 已连接链路收到 Detect → 回显 Detect，等待车机 SYN")
                return
            }
            if (isMarker && tunnelWriter() == null) {
                if (!screenSetupCompleted) {
                    peerProbeSeen = true
                    // 屏幕 SETUP 前：不回应——真机在 SETUP 前不 detect，事件通道上的回显
                    // 对 MIB3 无意义（它只认控制通道）；旧明文接收端不走此链路语义。
                    if (mib3DeferredLogs < 2) {
                        mib3DeferredLogs++
                        log("IAPLINK: 屏幕 SETUP 前的车机 marker 暂不回应")
                    }
                    return
                }
                if (pendingProbeReply != null) {
                    peerProbeSeen = true
                    replyToProbeLocked()
                    return
                }
                mib3MarkerIgnores++
                val now = nowMillis()
                when (generation) {
                    // 2026-10-23 定谳：**所有代际都必须完成链路协商**。曾按「奥迪忽略
                    // marker」分派（0.1.16/0.1.17），被车主 0.1.17 日志证伪——车机 marker
                    // 以 1Hz **无限重发**（远超旧注释的「2~5 个后静默」），链路永远到不了
                    // NORMAL，RECORD 后 10.18s 车机拆掉整条会话（0.1.9 同款 10.17s）。
                    // 协商完成本身无副作用（082446 全程健康），缺的是协商完成后的
                    // modesChanged 重申（见 onControlSessionComplete）。
                    ReceiverProfile.LinkGeneration.CLASSIC_MIB3,
                    ReceiverProfile.LinkGeneration.EVENT_LINK,
                    -> {
                        // 主动 detect 后，第一枚 marker 可能是对端对探测的重复；被动模式下
                        // 第一枚 marker 就是车机自己发起请求，应立即回应。
                        val markerThreshold = if (mib3Armed) EVENT_LINK_MARKER_THRESHOLD else 1
                        if (!eventLinkArmed && mib3MarkerIgnores >= markerThreshold) {
                            eventLinkArmed = true
                            onControlLinkStarted?.invoke()
                            log(
                                "IAPLINK: 车机连续发 SYN marker ×$mib3MarkerIgnores" +
                                    "（它在等我们的会话表）→ 控制通道补发协商轮次",
                            )
                            startControlRoundLocked("车机 marker 重发")
                        } else if (eventLinkArmed) {
                            eventLinkMarkers++
                            if (engine.state != Iap2LinkEngine.State.NORMAL && !controlSynGaveUp) {
                                val stale = now - controlSynRoundStartedAtMs >= CONTROL_SYN_ROUND_MILLIS
                                when {
                                    !stale -> Unit
                                    controlSynRounds >= MAX_CONTROL_SYN_ROUNDS -> {
                                        controlSynGaveUp = true
                                        engine.stopNegotiationRetries()
                                        log(
                                            "IAPLINK: 控制通道 $MAX_CONTROL_SYN_ROUNDS 轮协商无应答——停止自动重发，" +
                                                "链路停在 ${engine.state}（车机若发 0x1D01 会自动继续）",
                                        )
                                    }

                                    else -> startControlRoundLocked("上一轮 ${CONTROL_SYN_ROUND_MILLIS}ms 无应答")
                                }
                            }
                            // 引擎节拍线程也会重发，这里把待发字节立刻冲出去
                            drainLocked()
                            if (eventLinkMarkers <= 3 || eventLinkMarkers % 20 == 0) {
                                log(
                                    "IAPLINK: 车机 marker（#$eventLinkMarkers）链路状态=${engine.state}" +
                                        "（控制通道第 $controlSynRounds 轮）",
                                )
                            }
                            return
                        } else if (mib3MarkerIgnores <= 3) {
                            log("IAPLINK: 车机 marker（#$mib3MarkerIgnores）——凑够 $markerThreshold 个后补发协商")
                        }
                    }
                }
            }
            if (engine.state == Iap2LinkEngine.State.IDLE && mib3Armed) engine.enterNegotiating()
            engine.feed(bytes, System.nanoTime() / 1_000_000L, sentSequenceAtArrival)
            drainLocked()
            seekToNotify = consumePendingSeekLocked()
        }
        seekToNotify?.let { pos -> onNowPlayingSeek?.invoke(pos) }
    }

    /**
     * 链路字节出站：隧道 TCP（DiPlay）→ 控制通道 POST /command（MIB3 / Honda HFT）→
     * 事件通道（旧明文形态兜底）。
     *
     * **分工是固定的**：车机的链路字节从事件通道 `iAPSendMessage` **入站**，我们的
     * 出站字节只能写控制通道——写在事件通道上时车机不读（Frida 结论，2026-10-20
     * Honda HFT 再次实测：出站挪到事件通道后，车机 20 分钟里一条 FF5A 都没回）。
     */
    private fun sendLinkBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val tunnel = tunnelWriter()
        when {
            tunnel != null -> tunnel.writeIapBytes(bytes)
            eventLinkArmed -> sendControlIap(bytes)
            mib3Armed -> sendControlIap(bytes)
            else -> sendEventIap(bytes)
        }
    }

    /** 引擎输出只包含完整 Detect 或 FF5A 帧；每帧单独封装为 iAPSendMessage。 */
    private fun sendControlFrames(bytes: ByteArray) {
        val frames =
            splitControlFrames(bytes) { reason ->
                log("IAPLINK: 丢弃截断或无效的出站链路帧（$reason）")
            } ?: return
        if (frames.size > 1) {
            log("IAPLINK: 出站链路帧拆分 bytes=${bytes.size} sizes=${frames.joinToString(",") { it.size.toString() }}")
        }
        frames.forEach { frame ->
            if (++loggedControlFrames <= 16) {
                log("IAPLINK: 出站帧 #$loggedControlFrames ${frame.size}B hex=${frame.joinToString(" ") { "%02x".format(it) }}")
            }
            sendControlIap(frame)
        }
    }

    /**
     * 引擎出站字节落盘：SYN|ACK 真正投递到对应通道后才允许启动 CSM——
     * 对端引擎未见到 SYN|ACK 前收到裸 ACK 会直接 die（DiPlay 实测）。
     */
    private fun flushOutputLocked() {
        val out = engine.takeOutput()
        if (out.isEmpty()) return
        val tunnel = tunnelWriter()
        when {
            tunnel != null -> {
                val ok = tunnel.writeIapBytes(out)
                if (ok && pendingEchoFlush) {
                    pendingEchoFlush = false
                    if (!tunnelEchoDelivered) {
                        tunnelEchoDelivered = true
                        log("IAPLINK: ✓ 同步回显已写入隧道（链路协商完成，发送端 CSM 就绪）")
                    }
                }
            }

            eventLinkArmed -> {
                // 入站事件通道 / 出站控制通道：应答、同步包、CSM 一律写控制通道
                sendControlFrames(out)
                if (pendingEchoFlush) {
                    pendingEchoFlush = false
                    log("IAPLINK: ✓ SYN|ACK 已投递控制通道——链路协商完成，启动控制会话")
                }
            }

            mib3Armed -> {
                sendControlFrames(out)
                if (pendingEchoFlush) {
                    pendingEchoFlush = false
                    mib3SynAckQueued = true
                    log("IAPLINK: ✓ MIB3 SYN|ACK 已投递控制通道——等待链路确认后启动 CSM")
                }
            }

            else -> {
                sendEventIap(out)
                pendingEchoFlush = false
            }
        }
        if (csmReassembly == CsmReassembly.PROBING && tunnel == null && csmProbeLastSequence != null) {
            csmProbeTailFlushed = true
        }
    }

    private fun drainLocked() {
        while (true) {
            when (val event = engine.pollEvent()) {
                null -> break
                is Iap2LinkEngine.Event.Control ->
                    handleFrameLocked(event.bytes, event.acknowledgement)

                is Iap2LinkEngine.Event.Dead -> {
                    catalogAnnounced = false
                    deferredCsms.clear()
                    val pendingLength = mfiCurrentLength
                    if (!mfiFinished && pendingLength > 0 && pinnedMfiLength == null && csmReassembly != CsmReassembly.PROBING) {
                        if (scopedMemoryEnabled) {
                            val outcome =
                                if (sessionCancelled()) {
                                    CompatibilityMemory.Outcome.CANCELLED
                                } else {
                                    CompatibilityMemory.Outcome.NETWORK_FAILURE
                                }
                            mfiScopedMemory =
                                CompatibilityMemory.record(
                                    mfiContext,
                                    mfiScopedNamespace,
                                    mfiScopedMemory,
                                    outcome,
                                    pendingLength,
                                )
                            log(
                                "IAPLINK: 隧道 MFi ${pendingLength}B 等待应答时链路断开——" +
                                    if (outcome == CompatibilityMemory.Outcome.CANCELLED) {
                                        "用户取消，不写入长度结论"
                                    } else {
                                        "普通网络失败，不写入长度结论（仅推进有界重试预算）"
                                    },
                            )
                        } else {
                            mfiIdentity?.let {
                                MfiLengthMemory.recordHardRejected(mfiContext, it, pendingLength)
                            }
                            log(
                                "IAPLINK: 隧道 MFi ${pendingLength}B 等待应答时链路断开" +
                                    "——记入硬拒绝，后续不再优先此档",
                            )
                        }
                        mfiCurrentLength = 0
                    }
                    log("IAPLINK: 虚拟链路终止 - ${event.reason ?: "EOF"}")
                    return
                }
            }
        }
        noteLinkStateLocked()
        engine.flushPendingAck()
        // 先冲刷（回显必须先行送达对端），再启动 CSM；超时换档可能新排队帧，最后再冲一次
        flushOutputLocked()
        maybeStartControlCsmLocked()
        checkMfiTimeoutLocked()
        if (csmReassembly != CsmReassembly.PROBING) {
            while (!engine.isDead && deferredCsms.isNotEmpty()) {
                val next = deferredCsms.removeFirst()
                enqueueCsmLocked(next.frame, next.optional)
            }
        }
        flushOutputLocked()
    }

    /** 链路状态迁移只在日志里出现一次（IDLE→NEGOTIATING→NORMAL 是按键通路是否打通的分水岭）。 */
    private fun noteLinkStateLocked() {
        val state = engine.state
        if (state == lastLinkState) return
        lastLinkState = state
        log("IAPLINK: 链路状态 → $state（NORMAL 才可能收到车机 0x6800/0x6802 媒体键）")
    }

    /** MFi 挑战静默超时：记入该车机的记忆并换下一档重试（节拍线程每 200ms 驱动一次）。 */
    private fun checkMfiTimeoutLocked() {
        if (engine.isDead) return
        if (mfiFinished || mfiCurrentLength == 0) return
        if (nowMillis() - mfiChallengeSentAtMs < mfiWindowMillis) return
        val failed = mfiCurrentLength
        // 固定长度或不可识别车机身份不做学习：既不让一次挂起污染顺序，也不制造 "unknown" 跨设备碰撞
        if (fallBackFromCsmProbeLocked("等待控制会话应答超时")) return
        if (pinnedMfiLength == null) {
            if (scopedMemoryEnabled) {
                mfiScopedMemory =
                    CompatibilityMemory.record(
                        mfiContext,
                        mfiScopedNamespace,
                        mfiScopedMemory,
                        CompatibilityMemory.Outcome.SILENT,
                        failed,
                    )
            } else {
                mfiIdentity?.let { MfiLengthMemory.recordSilent(mfiContext, it, failed) }
            }
        }
        log("IAPLINK: 隧道 MFi ${failed}B 静默 ${mfiWindowMillis}ms——记入记忆，换下一档重试")
        mfiCurrentLength = 0
        startNextMfiChallengeLocked()
    }

    /**
     * 下一档 MFi 挑战（顺序=按车机记忆重排，冷启动基线 20B 优先——Frida 真机值）。
     * 全部档位无应答时与蓝牙路径同语义：跳过校验直接 0xAA05，由车机后续行为判定。
     */
    private fun startNextMfiChallengeLocked() {
        val identity = mfiIdentity
        if (mfiOrder.isEmpty()) {
            val pinned = pinnedMfiLength ?: mfiCertPreferredLength
            when {
                pinned != null -> {
                    mfiOrder = listOf(pinned)
                    val source = if (pinnedMfiLength != null) "接收端策略" else "Auth 3.0 证书识别"
                    log("IAPLINK: 隧道 MFi 固定 ${pinned}B（$source）——只发一次，窗口 ${PINNED_MFI_WINDOW_MS}ms")
                }

                scopedMemoryEnabled -> {
                    val (entry, order) =
                        CompatibilityMemory.beginAttempts(
                            mfiContext,
                            mfiScopedNamespace,
                            mfiScopedMemory,
                            TUNNEL_MFI_BASELINE,
                            CompatibilityMemory.DEFAULT_PROBE_BUDGET,
                        )
                    mfiScopedMemory = entry
                    mfiOrder = order
                    log(
                        "IAPLINK: 隧道 MFi 实例作用域记忆：${CompatibilityMemory.describe(mfiScopedNamespace)}" +
                            "，${CompatibilityMemory.describeEntry(mfiScopedMemory)}" +
                            " → 本轮顺序 ${mfiOrder.joinToString("/")}B",
                    )
                }

                else -> {
                    mfiMemory = identity?.let { MfiLengthMemory.load(mfiContext, it) } ?: MfiLengthMemory.Entry()
                    mfiOrder = MfiLengthMemory.orderAttempts(TUNNEL_MFI_BASELINE, mfiMemory)
                    if (!mfiMemory.isEmpty) {
                        log(
                            "IAPLINK: 隧道 MFi 按车机记忆：${MfiLengthMemory.describe(mfiMemory)}" +
                                " → 本轮顺序 ${mfiOrder.joinToString("/")}B",
                        )
                    }
                }
            }
        }
        val limit = controlPayloadLimit()
        if (
            mfiPosition == -1 &&
            pinnedMfiLength == null &&
            csmReassembly == CsmReassembly.UNKNOWN &&
            (!controlIapOutputIsSynchronous || !probeOversizedCsm) &&
            mib3Armed &&
            mib3Identified &&
            tunnelWriter() == null &&
            mfiOrder.any { it + CHALLENGE_OVERHEAD > limit } &&
            mfiOrder.any { it + CHALLENGE_OVERHEAD <= limit }
        ) {
            mfiOrder = mfiOrder.filter { it + CHALLENGE_OVERHEAD <= limit }
            csmReassembly = CsmReassembly.SINGLE_PACKET
            log("IAPLINK: 未启用可确认的 CSM 分段探测，跳过超限 MFi 档位，改用单帧挑战")
        }
        mfiPosition += 1
        if (csmReassembly == CsmReassembly.SINGLE_PACKET) {
            while (mfiPosition < mfiOrder.size && mfiOrder[mfiPosition] + CHALLENGE_OVERHEAD > limit) mfiPosition++
            if (mfiPosition >= mfiOrder.size) {
                log("IAPLINK: 分片探测的单帧后备挑战已耗尽，结束虚拟链路")
                engine.feedEof()
                return
            }
        }
        if (mfiPosition >= mfiOrder.size) {
            log("IAPLINK: 隧道 MFi 挑战全部无应答——跳过校验直接 0xaa05（由车机后续行为判定）")
            mfiFinished = true
            mib3AuthStage = 4
            sendCsmLocked(Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED)
            sendMib3BurstLocked()
            return
        }
        mfiCurrentLength = mfiOrder[mfiPosition]
        val base = TUNNEL_MFI_WINDOWS[mfiCurrentLength] ?: TUNNEL_MFI_SILENT_WINDOW_MS
        mfiWindowMillis =
            if (pinnedMfiLength != null) {
                PINNED_MFI_WINDOW_MS
            } else {
                val remembered = if (scopedMemoryEnabled) mfiScopedMemory else mfiMemory
                MfiLengthMemory.challengeWindow(mfiCurrentLength, remembered, base, TUNNEL_MFI_SILENT_WINDOW_MS)
            }
        mfiChallengeSentAtMs = nowMillis()
        val challenge = ByteArray(mfiCurrentLength).also { SecureRandom().nextBytes(it) }
        sendCsmLocked(Iap2MessageIds.MFI_REQUEST_CHALLENGE, Iap2Csm.param(0, challenge))
        mib3AuthStage = 3
        log("IAPLINK: 隧道 tx=0xaa02 challenge=${mfiCurrentLength}B（第 ${mfiPosition + 1} 次，窗口 ${mfiWindowMillis}ms）")
    }

    /**
     * 控制会话启动（隧道/MIB3 两形态）：链路 NORMAL 且 SYN|ACK 已投递后，主动发
     * 0x1D00 StartIdentification。缺此步时对端控制端 5 分钟窗口超时即拆掉整条链路
     * （DiPlay 2026-10-11 实测根因；MIB3 的拆除窗口短得多，~10s）。
     */
    private fun maybeStartControlCsmLocked() {
        if (engine.state != Iap2LinkEngine.State.NORMAL) return
        val onTunnel = tunnelWriter() != null
        if (onTunnel) {
            if (tunnelCsmStarted || !tunnelEchoDelivered) return
            tunnelCsmStarted = true
        } else if (eventLinkArmed) {
            // 车机发起方形态：出站走控制通道，只要已采纳对端会话表即可开工
            if (eventCsmStarted || engine.peerSynchronization == null) return
            eventCsmStarted = true
        } else {
            if (!mib3Armed || mib3CsmStarted || !mib3SynAckQueued) return
            mib3CsmStarted = true
        }
        sendCsmLocked(Iap2MessageIds.START_IDENTIFICATION)
    }

    /**
     * 有序断开第一步：控制会话已建立时发 `0x4E0D WirelessCarPlayUpdate`=0（不可用）并立即冲刷。
     * 真 iPhone 关无线局域网时先发这一条，车机随即走正常断开（2026-11-02 艾瑞泽 8 车机日志）。
     */
    fun announceWirelessUnavailable(): Boolean =
        synchronized(lock) {
            val controlSessionUp = tunnelCsmStarted || eventCsmStarted || mib3CsmStarted
            if (engine.state != Iap2LinkEngine.State.NORMAL || !controlSessionUp) return@synchronized false
            notifications.sendWirelessAvailability(available = false) { body ->
                sendCsmLocked(Iap2MessageIds.WIRELESS_CARPLAY_UPDATE, body)
                !engine.isDead
            }
            flushOutputLocked()
            true
        }

    /** 链路上的 CSM 发送（进入引擎 backlog，按对端 maxLength 分片并按发送窗口 flush）。 */
    private fun sendCsmLocked(
        messageId: Int,
        body: ByteArray = ByteArray(0),
        optional: Boolean = false,
    ): Boolean {
        val frame = Iap2Csm.encode(messageId, body)
        val ok = enqueueCsmLocked(frame, optional, challenge = messageId == Iap2MessageIds.MFI_REQUEST_CHALLENGE)
        log(
            "IAPLINK: 隧道 tx 0x${messageId.toString(16)} " +
                "(${Iap2MessageIds.nameOf(messageId)}) ${frame.size}B ok=$ok",
        )
        return ok
    }

    /** 直接投递完整 CSM 帧（按对端 maxLength 经 [enqueueCsmLocked] 校验/分片，Frida 常量保留原字节内容）。 */
    private fun sendRawCsmLocked(frame: ByteArray): Boolean {
        val ok = enqueueCsmLocked(frame, optional = true)
        // CSM 帧布局：40 40 [len:2] [msgId:2] …——消息号在 [4..5]，[2..3] 是含头总长。
        // 曾误取 [2..3]，日志把 0xFFFA 打成 0x32、0xFFF0 打成 0x0E、0x4158 打成 0x64
        // （长度值），排查时极易被带偏（2026-10-23 实际误导过一轮）。
        val messageId = ((frame[4].toInt() and 0xFF) shl 8) or (frame[5].toInt() and 0xFF)
        log(
            "IAPLINK: 隧道 tx 0x${messageId.toString(16)} " +
                "(${Iap2MessageIds.nameOf(messageId)}) ${frame.size}B raw ok=$ok",
        )
        return ok
    }

    private fun controlPayloadLimit(): Int =
        (engine.peerSynchronization?.maxLength ?: Iap2Csm.MAX_FRAME_BYTES) - Iap2LinkPacket.HEADER_BYTES - Iap2LinkPacket.CHECKSUM_BYTES

    /** 只在该链路已有能单帧发送的后备挑战时才开始探测。失败原因不写入车机长度记忆。 */
    private fun fallBackFromCsmProbeLocked(reason: String): Boolean {
        if (csmReassembly != CsmReassembly.PROBING) return false
        csmReassembly = CsmReassembly.SINGLE_PACKET
        mfiCurrentLength = 0
        if (peerAcknowledgedCsmProbeLocked()) {
            log("IAPLINK: 分片挑战$reason，改用单帧挑战")
            startNextMfiChallengeLocked()
        } else {
            // 末片未确认时，后备 CSM 的字节可能被接在半条挑战里。
            log("IAPLINK: 分片挑战$reason，链路未确认末片，结束虚拟链路")
            engine.feedEof()
        }
        return true
    }

    private fun peerAcknowledgedCsmProbeLocked(): Boolean =
        csmProbeTailFlushed && csmProbeLastSequence?.let(engine::hasPeerAcknowledgedControl) == true

    private fun isCsmProbeReplyLocked(message: Iap2ControlStream.Message): Boolean {
        val tailSequence = csmProbeLastSequence ?: return false
        val firstAcknowledgement = message.firstAcknowledgement ?: return false
        val lastAcknowledgement = message.lastAcknowledgement ?: return false
        if (!peerAcknowledgedCsmProbeLocked()) return false
        // 两端分片都要确认挑战末片，避免把早到的应答前缀或同批次的旧应答当成探测结果。
        return ((firstAcknowledgement - tailSequence) and 0xFF) < 0x80 &&
            ((lastAcknowledgement - tailSequence) and 0xFF) < 0x80 &&
            engine.hasPeerAcknowledgedControl(lastAcknowledgement)
    }

    /** 锁内排完同一 CSM 的所有链路载荷；每段的序号、ACK 与重传仍由链路引擎管理。 */
    private fun enqueueCsmLocked(
        frame: ByteArray,
        optional: Boolean,
        challenge: Boolean = false,
    ): Boolean {
        if (csmReassembly == CsmReassembly.PROBING) {
            // 链路 ACK 仍由引擎正常发送。探测结束前，新 CSM 的字节不能进入未确认的挑战流。
            if (deferredCsms.size == MAX_DEFERRED_CSMS) {
                log("IAPLINK: 分片探测期间暂缓的 CSM 已达上限，结束虚拟链路")
                engine.feedEof()
                return false
            }
            deferredCsms += DeferredCsm(frame, optional)
            return true
        }
        val now = System.nanoTime() / 1_000_000L
        val limit = controlPayloadLimit()
        if (frame.size <= limit || limit < MIN_FRAGMENT_PAYLOAD) return engine.sendControl(frame, now)
        var probing = false
        if (csmReassembly != CsmReassembly.CONFIRMED || tunnelWriter() != null) {
            val canProbe =
                challenge &&
                    probeOversizedCsm &&
                    controlIapOutputIsSynchronous &&
                    csmReassembly == CsmReassembly.UNKNOWN &&
                    mib3Identified &&
                    mib3AuthStage in 1..2 &&
                    mfiPosition == 0 &&
                    tunnelWriter() == null &&
                    mfiOrder.drop(1).any { it + CHALLENGE_OVERHEAD <= limit }
            if (!canProbe) {
                log("IAPLINK: 对端出向 CSM 重组未确认，消息 ${frame.size}B 超过单帧载荷 ${limit}B")
                return !optional && engine.sendControl(frame, now)
            }
            csmReassembly = CsmReassembly.PROBING
            probing = true
            log("IAPLINK: 首条挑战超限，试探出向 CSM 重组（${frame.size}B，单帧 ${limit}B）")
        }
        var offset = 0
        while (offset < frame.size) {
            val end = minOf(offset + limit, frame.size)
            val onSent: ((Int) -> Unit)? =
                if (probing && end == frame.size) {
                    { sequence -> csmProbeLastSequence = sequence }
                } else {
                    null
                }
            if (!engine.sendControl(frame.copyOfRange(offset, end), now, onSent = onSent)) return false
            offset = end
        }
        return true
    }

    private fun sendFileTransferDatagramsLocked(datagrams: List<ByteArray>) {
        if (datagrams.isEmpty()) return
        val now = nowMillis()
        for (datagram in datagrams) {
            val ok = engine.sendFileTransfer(datagram, now)
            val tid = datagram.getOrNull(0)?.toInt()?.and(0xFF) ?: -1
            val code = datagram.getOrNull(1)?.toInt()?.and(0xFF) ?: -1
            if (datagram.size <= 16 || (code and FileTransferSender.FLAG_FIRST) != 0 || (code and FileTransferSender.FLAG_LAST) != 0) {
                log("IAPLINK: FT tx tid=0x%02x code=0x%02x %dB ok=%s".format(tid, code, datagram.size, ok))
            }
        }
    }

    private fun handleFileTransferDataLocked(bytes: ByteArray) {
        val maxPayload = engine.peerMaxPayload()
        val outbound = nowPlayingSession.fileTransfer.onCarDatagram(bytes, nowMillis(), maxPayload)
        val tid = bytes.getOrNull(0)?.toInt()?.and(0xFF) ?: -1
        val cmd = bytes.getOrNull(1)?.toInt()?.and(0xFF) ?: -1
        log("IAPLINK: FT rx tid=0x%02x cmd=0x%02x %dB -> %d datagrams".format(tid, cmd, bytes.size, outbound.size))
        sendFileTransferDatagramsLocked(outbound)
    }

    private fun pollTransferTimeoutsLocked() {
        val canceled = nowPlayingSession.fileTransfer.pollTimeout(nowMillis())
        if (canceled.isNotEmpty()) {
            sendFileTransferDatagramsLocked(canceled)
            log("IAPLINK: FT 超时取消 ${canceled.size} 条")
        }
    }

    private fun consumePendingSeekLocked(): Long? = pendingSeekMs.also { pendingSeekMs = null }

    /** 推送当前手机端 Now Playing 元数据与封面到车机（仅在车机已订阅 0x5000 后发送）。 */
    fun updateNowPlaying(
        state: NowPlayingState?,
        artworkJpeg: ByteArray? = null,
        artworkKey: String? = null,
    ) {
        synchronized(lock) {
            val out =
                nowPlayingSession.onStateUpdate(
                    state = state,
                    artworkJpeg = artworkJpeg,
                    artworkKey = artworkKey,
                    nowMs = nowMillis(),
                    fileTransferSupported = engine.fileTransferSessionId() != null,
                    fileTransferVersion = engine.fileTransferVersion(),
                )
            if (out.csmFrames.isEmpty() && out.fileTransferDatagrams.isEmpty()) return
            out.csmFrames.forEach(::sendRawCsmLocked)
            sendFileTransferDatagramsLocked(out.fileTransferDatagrams)
            flushOutputLocked()
        }
    }

    /** 推送当前导航引导、动作与车道信息到车机（仅在车机已订阅 0x5200 后发送）。 */
    fun updateRouteGuidance(guidance: RouteGuidance?) {
        synchronized(lock) {
            val frames = routeGuidanceSession.onGuidanceUpdate(guidance)
            if (frames.isEmpty()) return
            frames.forEach(::sendRawCsmLocked)
            flushOutputLocked()
        }
    }

    /** 内容未变时补发当前导航快照，防止接收端把静止转向判定为过期。 */
    fun refreshRouteGuidance() {
        synchronized(lock) {
            val frames = routeGuidanceSession.onGuidanceRefresh()
            if (frames.isEmpty()) return
            frames.forEach(::sendRawCsmLocked)
            flushOutputLocked()
        }
    }

    /**
     * 控制会话应答（隧道与 MIB3 共用识别/MFi 骨架，MIB3 另有突发与订阅应答）：
     *   0x1D01 → 0x1D02 + 0xAA00；0xAA06 → 再发 0xAA00；
     *   0xAA01 → 0xAA02 挑战（MIB3 20B / DiPlay 32B）；0xAA03 → 0xAA05（MIB3 随发突发）。
     * 订阅（仅 MIB3）：0x4157→0x4158、0x4154→0x4155、0x4170→0x4171、0x5000→0x5001 空态。
     * 0xEA02（requestAppLaunch）/0xA101（VehicleStatus）/0xFFFB（PASCD 定位样本 ~1Hz）
     * 只链路 ACK（引擎自动）——**0xFFFB 漏 ACK 车机同样 ~10s 后关控制通道**（Frida 结论）。
     */
    private fun maybeRespondControlCsmLocked(message: Iap2ControlStream.Message) {
        val frame = message.frame
        val onTunnel = tunnelWriter() != null
        // 车机发起方形态复用 MIB3 那套识别/MFi 骨架（出站同样走控制通道）
        val mib3 = (mib3Armed || eventLinkArmed) && !onTunnel
        if (!onTunnel && !mib3) return
        val ids = Iap2MessageIds
        // 订阅类消息（0x4157/0x4154/0x4170/0x5000/0x6800）到达即记：突发后一条都收不到是
        // 「车机不认这个 CarPlay 会话」的强证据（issue #62），见 [Mib3SubscriptionWatchdog]。
        // 只记突发布防之后的：布防前到达的订阅早于本次突发，不能用来证明车机收到了突发。
        if (frame.messageId in SUBSCRIPTION_MESSAGE_IDS) mib3Subscriptions.observe(frame.messageId)
        when (frame.messageId) {
            ids.IDENTIFICATION_INFORMATION -> {
                val identified = if (onTunnel) tunnelIdentified else mib3Identified
                if (identified) return
                if (onTunnel) tunnelIdentified = true else mib3Identified = true
                val params =
                    Iap2Csm
                        .parseParams(frame.body)
                        .associateBy { it.id }
                log(
                    "IAPLINK: 隧道 rx 0x1d01 接收端身份 " +
                        "name=${params[0]?.value?.decodeToString()?.trimEnd('\u0000')} " +
                        "model=${params[1]?.value?.decodeToString()?.trimEnd('\u0000')}",
                )
                // 参 6/7 = 车机声明「它会发 / 它可收」的消息清单。媒体键排查就靠这两行：
                // 若 0x6800/0x6802 不在发送清单里，说明这台车机根本不用 iAP2 HID 送按键，
                // 不必再在这条通路上耗（改查蓝牙/AVRCP 侧）。
                val sends = params[6]?.value?.let(::u16List)
                val receives = params[7]?.value?.let(::u16List)
                if (sends != null) {
                    log(
                        "IAPLINK: 车机发送清单(${sends.size})=" +
                            sends.joinToString(" ") { "0x%04x".format(it) } +
                            " 含HID0x6800=${sends.contains(Iap2MessageIds.START_HID)}" +
                            " 含0x6802=${sends.contains(Iap2MessageIds.ACCESSORY_HID_REPORT)}",
                    )
                }
                if (receives != null) {
                    log(
                        "IAPLINK: 车机可收清单(${receives.size})=" +
                            receives.joinToString(" ") { "0x%04x".format(it) },
                    )
                }
                if (mib3) {
                    acceptsLibraryInfo = receives?.contains(ids.LIBRARY_INFORMATION) == true
                    acceptsLibraryUpdates = receives?.contains(ids.LIBRARY_UPDATE) == true &&
                        sends?.contains(ids.START_LIBRARY_UPDATES) == true
                    catalogAnnounced = false
                    mib3WifiConfigurationSupported =
                        receives?.contains(ids.REQUEST_ACCESSORY_WIFI_CONFIGURATION) == true &&
                        sends?.contains(ids.ACCESSORY_WIFI_CONFIGURATION) == true
                    // 通过 ReceiverProfile.stableIdentityKeyOf + MfiLengthMemory.tunnelIdentityText 统一生成隔离记忆键；
                    // 未知身份返回 null，跳过记忆读写避免 "unknown"/"tunnel" 跨设备碰撞。
                    val signals = mfiSignalsOf(params)
                    mfiIdentity = mfiIdentityOf(signals)
                    // C3-3 实验：只有本机绑定派生的强实例（Policy.memoryKey）才进入实例作用域记忆；
                    // 缺失时 namespace 为 null，退化为当轮结果，不写持久化。
                    mfiScopedNamespace =
                        if (scopedMemoryEnabled) {
                            CompatibilityMemory.namespace(
                                instance = compatibility().memoryKey,
                                firmware = signals.firmwareVersion,
                                channel = CompatibilityMemory.Channel.IAP2_TUNNEL,
                                item = CompatibilityMemory.Item.MFI_CHALLENGE_LENGTH,
                            )
                        } else {
                            null
                        }
                }
                val rgComponents = RouteGuidanceCodec.parseDisplayComponents(frame.body)
                routeGuidanceSession.onIdentifyComponents(rgComponents)
                if (rgComponents.isNotEmpty()) {
                    log(
                        "IAPLINK: 导航显示组件 count=${rgComponents.size} " +
                            "ids=${rgComponents.map { it.componentId }}",
                    )
                }
                sendCsmLocked(ids.IDENTIFICATION_ACCEPTED)
                val version =
                    engine.peerSynchronization
                        ?.sessions
                        ?.firstOrNull { it.kind == 0 }
                        ?.version ?: 2
                val serial = version >= 2 && sends?.contains(MFI_AUTH_SERIAL) == true
                val request = if (serial) Iap2Csm.param(0, ByteArray(0)) else ByteArray(0)
                sendCsmLocked(ids.MFI_REQUEST_CERTIFICATE, request)
                mib3AuthStage = 1
            }

            MFI_AUTH_SERIAL -> {
                if (!mib3 || mib3AuthStage != 1) return
                sendCsmLocked(ids.MFI_REQUEST_CERTIFICATE)
                mib3AuthStage = 2
                log("IAPLINK: MIB3 0xaa06（auth serial）→ 再发 0xaa00")
            }

            ids.MFI_AUTHENTICATION_FAILED -> {
                if (!mib3 || mfiFinished) return
                if (csmReassembly == CsmReassembly.PROBING) {
                    if (isCsmProbeReplyLocked(message)) fallBackFromCsmProbeLocked("收到 0xaa04")
                    return
                }
                if (scopedMemoryEnabled) {
                    mfiScopedMemory =
                        CompatibilityMemory.record(
                            mfiContext,
                            mfiScopedNamespace,
                            mfiScopedMemory,
                            CompatibilityMemory.Outcome.EXPLICIT_REJECT,
                            mfiCurrentLength,
                        )
                } else {
                    mfiIdentity?.let { MfiLengthMemory.recordRejected(mfiContext, it, mfiCurrentLength) }
                }
                log("IAPLINK: 隧道 MFi ${mfiCurrentLength}B 被拒（0xaa04）——记入记忆，换下一档")
                mfiCurrentLength = 0
                startNextMfiChallengeLocked()
            }

            ids.MFI_CERTIFICATE -> {
                if (csmReassembly == CsmReassembly.PROBING) return
                if (mib3) {
                    if (pinnedMfiLength == null && isAuth3Certificate(frame.body)) {
                        mfiCertPreferredLength = 32
                    }
                    // 长度按车机记忆（Auth 3.0 证书固定 32B；其余冷启动 20B 优先，Frida 真机值）
                    startNextMfiChallengeLocked()
                } else {
                    // DiPlay CARLINKIT 身份只接受精确 32B（长度不符直接断链）
                    val challenge =
                        ByteArray(32).also { SecureRandom().nextBytes(it) }
                    sendCsmLocked(ids.MFI_REQUEST_CHALLENGE, Iap2Csm.param(0, challenge))
                    mib3AuthStage = 3
                }
            }

            ids.MFI_RESPONSE -> {
                val challenged = mib3AuthStage == 3
                if (mib3) {
                    if (mfiFinished) return
                    if (csmReassembly == CsmReassembly.PROBING) {
                        if (nowMillis() - mfiChallengeSentAtMs >= mfiWindowMillis) {
                            checkMfiTimeoutLocked()
                            return
                        }
                        if (!isCsmProbeReplyLocked(message)) return
                        val signature = Iap2Csm.parseParams(frame.body).singleOrNull() ?: return
                        if (signature.id != 0 || signature.value.isEmpty() || signature.value.size + 4 != frame.body.size) return
                        csmReassembly = CsmReassembly.CONFIRMED
                        log("IAPLINK: 首条分片挑战收到完整 0xaa03，本链路已确认出向 CSM 重组")
                    }
                    if (csmReassembly == CsmReassembly.SINGLE_PACKET && controlPayloadLimit() < MIB3_SESSION_ID_CSM_BYTES) {
                        log("IAPLINK: 单帧后备收到 0xaa03，必要的 0x4e0c 仍超过载荷上限，结束虚拟链路")
                        mfiCurrentLength = 0
                        engine.feedEof()
                        return
                    }
                    val succeededLength = mfiCurrentLength
                    val remembered = succeededLength > 0 && mfiPosition == 0
                    if (remembered) {
                        if (scopedMemoryEnabled) {
                            mfiScopedMemory =
                                CompatibilityMemory.record(
                                    mfiContext,
                                    mfiScopedNamespace,
                                    mfiScopedMemory,
                                    CompatibilityMemory.Outcome.SUCCESS,
                                    succeededLength,
                                )
                        } else {
                            mfiIdentity?.let { MfiLengthMemory.recordSuccess(mfiContext, it, succeededLength) }
                        }
                    }
                    log(
                        "IAPLINK: 隧道 rx=0xaa03 签名 ${frame.body.size}B" +
                            "（${succeededLength}B 挑战成功${if (remembered) "，已记忆" else "，迟到档位不训练"}）",
                    )
                    mfiCurrentLength = 0
                    mfiFinished = true
                }
                sendCsmLocked(ids.MFI_AUTHENTICATION_SUCCEEDED)
                if (challenged && !authenticationNotified) {
                    authenticationNotified = true
                    onAuthenticationComplete?.invoke()
                }
                if (mib3) {
                    mib3AuthStage = 4
                    sendMib3BurstLocked()
                } else {
                    log("IAPLINK: 隧道 MFi 完成——等待对端订阅（随后其标记隧道就绪）")
                }
            }

            START_COMMUNICATIONS_UPDATES -> {
                if (!mib3) return
                val requested = Iap2Csm.parseParams(frame.body).map { it.id }.toSet()
                val response =
                    if (requested.isEmpty()) {
                        MIB3_COMMUNICATIONS_UPDATE_IDLE
                    } else {
                        val idleBody = MIB3_COMMUNICATIONS_UPDATE_IDLE.copyOfRange(6, MIB3_COMMUNICATIONS_UPDATE_IDLE.size)
                        val filtered = Iap2Csm.parseParams(idleBody).filter { it.id in requested }
                        val body = filtered.fold(byteArrayOf()) { acc, p -> acc + Iap2Csm.param(p.id, p.value) }
                        Iap2Csm.encode(0x4158, body)
                    }
                if (sendRawCsmLocked(response)) log("IAPLINK: MIB3 0x4157 → 0x4158（空态）")
            }

            START_CALL_STATE_UPDATES -> {
                if (!mib3) return
                if (sendCsmLocked(CALL_STATE_UPDATE, Iap2Csm.u8(0x0002, 0), optional = true)) {
                    log("IAPLINK: MIB3 0x4154 → 0x4155（无通话）")
                }
            }

            START_LIST_UPDATES -> {
                if (!mib3) return
                val body =
                    Iap2Csm.param(0x0000, byteArrayOf(0)) +
                        Iap2Csm.param(0x0002, byteArrayOf(0, 0)) +
                        Iap2Csm.param(0x0005, byteArrayOf(0)) +
                        Iap2Csm.param(0x0007, byteArrayOf(0, 0))
                if (sendCsmLocked(LIST_UPDATE, body, optional = true)) log("IAPLINK: MIB3 0x4170 → 0x4171（空列表）")
            }

            ids.START_LIBRARY_INFORMATION -> {
                if (!mib3 || !mib3BurstSent || !acceptsLibraryInfo || !compatibility().syncCarWithPlayback) return
                if (frame.body.isNotEmpty()) return
                val body = if (acceptsLibraryUpdates) EmptyMediaCatalog.description() else ByteArray(0)
                val accepted = sendCsmLocked(ids.LIBRARY_INFORMATION, body, optional = true)
                catalogAnnounced = accepted && acceptsLibraryUpdates
                log("PLAYBACK: 0x4c00 → 0x4c01 入队=$accepted 空目录标识=$catalogAnnounced")
            }

            ids.START_LIBRARY_UPDATES -> {
                if (!mib3 || !mib3BurstSent || !compatibility().syncCarWithPlayback || !catalogAnnounced) return
                val responses = EmptyMediaCatalog.updates(frame.body)
                val count = responses.takeWhile { sendCsmLocked(ids.LIBRARY_UPDATE, it, optional = true) }.size
                if (mediaRequestsLogged++ < 20) {
                    log(
                        "PLAYBACK: 0x4c03 → 0x4c04 入队=$count/${responses.size} 请求字段=" +
                            Iap2Csm.parseParams(frame.body).take(12).map { it.id },
                    )
                }
            }

            ids.STOP_LIBRARY_UPDATES, 0x4C07, 0x4C08 -> {
                if (compatibility().syncCarWithPlayback && mediaRequestsLogged++ < 20) {
                    log("PLAYBACK: 收到媒体库命令 0x${frame.messageId.toString(16)} 长度=${frame.body.size}")
                }
            }

            ids.STOP_LIBRARY_INFORMATION -> {
                if (compatibility().syncCarWithPlayback) log("PLAYBACK: 车机停止查询媒体库")
            }

            Iap2MessageIds.START_NOW_PLAYING_UPDATES -> {
                val out =
                    nowPlayingSession.onStartUpdates(
                        body = frame.body,
                        nowMs = nowMillis(),
                        idleFallbackFrame = if (mib3) MIB3_NOW_PLAYING_UPDATE_IDLE else null,
                        fileTransferSupported = engine.fileTransferSessionId() != null,
                        fileTransferVersion = engine.fileTransferVersion(),
                        suppressInitialNonPlaying = compatibility().syncCarWithPlayback,
                    )
                val fallbackToIdle = mib3 && out.csmFrames.isEmpty()
                val frames = if (fallbackToIdle) listOf(MIB3_NOW_PLAYING_UPDATE_IDLE) else out.csmFrames
                val queuedCount = frames.count { sendRawCsmLocked(it) }
                sendFileTransferDatagramsLocked(out.fileTransferDatagrams)
                if (fallbackToIdle) {
                    log("IAPLINK: MIB3 0x5000 订阅无可用字段——回退 0x5001 固定空态")
                } else if (queuedCount > 0) {
                    if (mib3 && frames.size == 1 && frames[0] === MIB3_NOW_PLAYING_UPDATE_IDLE) {
                        log("IAPLINK: MIB3 0x5000 → 0x5001（空态）——仪表盘媒体数据待接")
                    } else {
                        log(
                            "IAPLINK: 0x5000 → 0x5001 frames=$queuedCount/${out.csmFrames.size} " +
                                "ft=${out.fileTransferDatagrams.size}",
                        )
                    }
                }
            }

            Iap2MessageIds.STOP_NOW_PLAYING_UPDATES -> {
                val out = nowPlayingSession.onStopUpdates()
                sendFileTransferDatagramsLocked(out.fileTransferDatagrams)
                log("IAPLINK: 0x5002 StopNowPlayingUpdates")
            }

            Iap2MessageIds.SET_NOW_PLAYING_INFORMATION -> {
                val out =
                    nowPlayingSession.onSetInformation(
                        body = frame.body,
                        queueStepEnabled = compatibility().syncCarWithPlayback && mib3 && mib3BurstSent,
                    )
                out.mediaKeyCode?.let { keyCode ->
                    if (mib3 && mib3BurstSent) onMediaKey?.invoke(keyCode)
                }
                out.seekRequestMs?.let { pendingSeekMs = it }
                if (compatibility().syncCarWithPlayback && mediaRequestsLogged++ < 20) {
                    val fields = Iap2Csm.parseParams(frame.body).take(8).map { it.id }
                    log("PLAYBACK: 0x5003 请求字段=$fields 相邻切歌=${out.mediaKeyCode != null}")
                }
                log("IAPLINK: 0x5003 SetNowPlayingInformation seekMs=${out.seekRequestMs ?: "ignored"}")
            }

            Iap2MessageIds.START_ROUTE_GUIDANCE_UPDATES -> {
                val frames = routeGuidanceSession.onStartUpdates(frame.body)
                frames.forEach(::sendRawCsmLocked)
                log("IAPLINK: 0x5200 → ${frames.size} 帧")
            }

            Iap2MessageIds.STOP_ROUTE_GUIDANCE_UPDATES -> {
                val stopped = routeGuidanceSession.onStopUpdates(frame.body)
                log("IAPLINK: 0x5203 StopRouteGuidanceUpdates ok=$stopped")
            }

            ids.START_HID -> {
                // 车机声明「我要开始发 HID 报告了」，通常带描述符与 HIDComponentIdentifier（param 0）
                val params = Iap2Csm.parseParams(frame.body)
                val componentId = hidComponentIdFromParams(params)
                val descriptor =
                    params.firstOrNull { it.id != HID_COMPONENT_ID_PARAM && it.value.size > 8 }?.value
                        ?: params.map { it.value }.firstOrNull { it.size > 8 }
                if (descriptor != null) {
                    if (componentId != null) {
                        hidDescriptorsByComponent[componentId] = descriptor
                        if (hidDescriptor == null) hidDescriptor = descriptor
                    } else {
                        hidDescriptor = descriptor
                    }
                    val consumerDesc = ConsumerKeys.parseDescriptor(descriptor)?.describe() ?: "none"
                    val isNav = HidNavigation.isNavigationDevice(descriptor)
                    val touchFmt = TouchReports.formatFromDescriptor(descriptor)?.name ?: "none"
                    log(
                        "IAPLINK: 0x6800 StartHID summary componentId=${componentId ?: -1} " +
                            "size=${descriptor.size} consumer=$consumerDesc nav=$isNav touch=$touchFmt",
                    )
                    log(
                        "IAPLINK: 车机 0x6800 StartHID 描述符 ${descriptor.size}B hex=" +
                            descriptor.joinToString(" ") { "%02x".format(it) }.take(120),
                    )
                } else {
                    log("IAPLINK: 车机 0x6800 StartHID（无描述符）参数=${params.map { it.id }}")
                }
            }

            ids.ACCESSORY_HID_REPORT -> {
                // 方向盘/面板媒体键。
                //
                // 2026-10-20 本田 HFT 实测帧（11B）：
                //   00 06 00 00 00 03 | 00 05 00 01 04
                //   param id=0 值 00 03（HIDComponentIdentifier，恒定）← 之前被当成报告值
                //   param id=1 值 04（真正的 HID 报文）
                // 多组件车机还会通过不同 HIDComponentIdentifier 注册旋钮/触摸/按键多个描述符，
                // 必须按 componentId 路由对应描述符与独立 MediaKeyEdge，避免后注册的触摸/空描述符覆盖媒体键。
                val params = Iap2Csm.parseParams(frame.body)
                val componentId = hidComponentIdFromParams(params)
                val report = hidReportFromParams(params)
                if (compatibility().syncCarWithPlayback && hidReportFrames < HID_REPORT_VERBOSE_FRAMES) {
                    log("PLAYBACK: 收到按键报告 0x6802 长度=${report?.size ?: 0}")
                }
                val activeDescriptor =
                    when {
                        componentId != null && hidDescriptorsByComponent.containsKey(componentId) ->
                            hidDescriptorsByComponent[componentId]

                        componentId == null || hidDescriptorsByComponent.isEmpty() ->
                            hidDescriptor

                        else -> null
                    }
                var effectiveReport = report
                val keyMap = activeDescriptor?.let(ConsumerKeys::parseDescriptor)
                if (effectiveReport != null) {
                    val hidHook = onHidFrame
                    if (hidHook != null) {
                        val rawFrame =
                            RawHidFrame(
                                channel = HidChannel.IAP2,
                                sourceId = (componentId ?: -1).toString(),
                                descriptorHash = HidKeyCalibration.descriptorHash(activeDescriptor),
                                descriptorIsVariableBitmap = keyMap?.let { !it.isArray } == true,
                                bytes = effectiveReport,
                                isTouchDevice = activeDescriptor?.let { TouchReports.formatFromDescriptor(it) != null } == true,
                                uptimeMs = nowMillis(),
                                hasReportIdPrefix = HidKeyCalibration.descriptorHasReportIds(activeDescriptor),
                                consumerKeyMap = keyMap,
                            )
                        when (val cal = hidHook(rawFrame)) {
                            HidCalibrationResult.Intercepted -> return
                            is HidCalibrationResult.Handled -> {
                                for (action in cal.actions) {
                                    when (action.kind) {
                                        HidActionKind.MEDIA -> onMediaKey?.invoke(action.keyCode)
                                        HidActionKind.NAVIGATION -> onNavKey?.invoke(action.keyCode)
                                        HidActionKind.VOICE -> onVoiceKey?.invoke()
                                    }
                                }
                                effectiveReport = cal.residualReport ?: return
                            }

                            HidCalibrationResult.PassThrough -> Unit
                        }
                    }
                }
                if (effectiveReport != null && HidNavigation.rawLogEnabled) {
                    log(
                        "IAPLINK: HID-RAW componentId=${componentId ?: -1} bytes=" +
                            effectiveReport.joinToString(" ") { "%02X".format(it) } +
                            " desc=${activeDescriptor?.size ?: 0}B",
                    )
                }
                val navKeys =
                    if (effectiveReport != null && HidNavigation.isNavigationDevice(activeDescriptor)) {
                        HidNavigation.handle("iap2-hid-${componentId ?: -1}", activeDescriptor, effectiveReport)
                    } else {
                        emptyList()
                    }
                // 导航类设备（iDrive 旋钮/四向拨杆）：Generic Desktop 页的 Wheel/Hat，
                // 走 DPAD 注入（需要虚拟屏焦点）；若组合描述符当前帧未触发导航键，仍继续检查 Consumer 键。
                if (navKeys.isNotEmpty()) {
                    log("IAPLINK: 旋钮/导航键 " + navKeys.joinToString("+") { HidNavigation.nameOf(it) })
                    navKeys.forEach { onNavKey?.invoke(it) }
                } else {
                    val usages =
                        when {
                            effectiveReport == null -> emptyList()
                            keyMap != null -> keyMap.usagesFor(effectiveReport)
                            // 无描述符：退化为「单字节即 Usage ID」（已注册非 Consumer 描述符时不降级误判）
                            activeDescriptor == null && hidDescriptorsByComponent.isEmpty() ->
                                listOf(effectiveReport[0].toInt() and 0xFF).filter { it != 0 }

                            else -> emptyList()
                        }
                    if (hidReportFrames < HID_REPORT_VERBOSE_FRAMES) {
                        hidReportFrames++
                        log(
                            "IAPLINK: 车机 0x6802 params=" +
                                params.joinToString(",") { "${it.id}=" + it.value.joinToString("") { b -> "%02x".format(b) } } +
                                " componentId=${componentId ?: -1}" +
                                " 报告=" + (effectiveReport?.joinToString(" ") { "%02x".format(it) } ?: "空") +
                                " 位图=" + (keyMap?.describe() ?: "无描述符"),
                        )
                    }
                    val reportId =
                        if (keyMap?.hasReportIds == true && effectiveReport != null && effectiveReport.isNotEmpty()) {
                            effectiveReport[0].toInt() and 0xFF
                        } else {
                            0
                        }
                    val edgeKey = ((componentId ?: -1).toLong() shl 8) or reportId.toLong()
                    fireHidKeysLocked(edgeKey, usages)
                }
            }

            else -> {
                // 未处理的消息也留痕：车机若用非常规 ID 下发媒体键/按键，这里能第一时间
                // 在日志里看到对应消息号（切歌按键排查的关键观测点）。
                // 带全量 hex：宝马 iD9 的 0xad00/0xad02/0xad03 家族既不在 Apple 公开表里，
                // 也没有参考实现的命名——只能靠报文体结构反推它是不是输入（触摸/HID）通路。
                unknownCsmIds++
                if (unknownCsmIds <= 20) {
                    log(
                        "IAPLINK: 未处理的 CSM 0x${frame.messageId.toString(16)} " +
                            "(${Iap2MessageIds.nameOf(frame.messageId)}) ${frame.body.size}B hex=" +
                            frame.body.take(256).joinToString(" ") { "%02x".format(it) } +
                            (if (frame.body.size > 256) "…" else ""),
                    )
                }
            }
        }
    }

    /**
     * 把一批「本次按下的 Usage」转成 Android 媒体键注入。
     * 边沿/长按连发语义见 [MediaKeyEdge]：按住期间的重复报告不会连跳几十首。
     */
    private fun fireHidKeysLocked(
        edgeKey: Long,
        usages: List<Int>,
    ) {
        val edge = hidKeyEdgesByComponent.getOrPut(edgeKey) { MediaKeyEdge(HID_HOLD_REPEAT_MILLIS) }
        for (usage in edge.onReport(usages, nowMillis())) {
            val keyCode = ConsumerKeys.keyCodeFor(usage)
            log(
                "IAPLINK: 车机媒体键 ${ConsumerKeys.nameOf(usage)}(0x%02x) → keyCode=".format(usage) +
                    (if (keyCode != 0) "$keyCode 已注入" else "无对应 Android 键（忽略）"),
            )
            if (keyCode != 0) onMediaKey?.invoke(keyCode)
        }
    }

    /**
     * 0xAA05 后的突发（Frida：真机在认证成功后立即发这一批，先于车机的订阅请求）。
     * 0xFFFA/0xFFF0/0x4158/0x5001 用逐字节常量——字段布局只存在于真机抓包里，
     * 重新编码极易走样（对照 AADisplay WifiIap2Link 的 Frida 常量）。
     */
    private fun sendMib3BurstLocked() {
        val sessionId =
            mib3WirelessSessionId ?: (deviceUuid() ?: UUID.randomUUID().toString().uppercase()).also {
                mib3WirelessSessionId = it
            }
        sendCsmLocked(
            DEVICE_UUID_OR_SESSION,
            Iap2Csm.string(0, sessionId),
        )
        // Wi-Fi 配置交换按当前 iAP2 端点的能力清单与兼容性策略启用；0x5703 由链路确认。
        if (mib3WifiConfigurationSupported && compatibility().refreshWifiConfiguration) {
            sendCsmLocked(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
        }
        val skipUndeclaredBurst = suppressUndeclaredBurst()
        if (skipUndeclaredBurst) {
            // GM A2LL（CT5）的 0x1D01 未声明可收 0xA100/0xFFFA/0xFFF0；发了会触发链路重建。
            log("IAPLINK: CT5/A2LL 白名单——跳过未声明的 0xA100/0xFFFA/0xFFF0 初始突发")
        } else {
            sendCsmLocked(AUX_STATUS_NOTIFICATION, Iap2Csm.param(0x0006, ByteArray(0)))
        }
        sendCsmLocked(
            DEVICE_LANGUAGE,
            Iap2Csm.param(0, "zh".toByteArray(Charsets.UTF_8)),
        )
        sendCsmLocked(DEVICE_TIME, mib3DeviceTimeParams())
        sendCsmLocked(
            DEVICE_INFORMATION_UPDATE,
            Iap2Csm.param(0, "iPhone".toByteArray(Charsets.UTF_8)),
        )
        if (!skipUndeclaredBurst) {
            sendRawCsmLocked(MIB3_START_LOCATION_INFORMATION)
            sendRawCsmLocked(MIB3_GPRMC_DATA_STATUS)
        }
        mib3Subscriptions.arm(nowMillis())
        log("IAPLINK: MIB3 突发已发（会话标识 $sessionId）——等待车机订阅")
        if (!mib3ControlSessionNotified) {
            mib3ControlSessionNotified = true
            onControlSessionComplete?.invoke()
        }
    }

    /** 0x4E0B：u64 秒 + s16 时区偏移(分) + u8 夏令时。 */
    private fun mib3DeviceTimeParams(): ByteArray {
        val now = System.currentTimeMillis()
        val zone = TimeZone.getDefault()
        val offsetMin = zone.getOffset(now) / 60_000
        val dst = if (zone.inDaylightTime(java.util.Date(now))) 1 else 0
        val seconds = ByteArray(8)
        for (i in 0 until 8) {
            seconds[i] = (now / 1000L ushr ((7 - i) * 8)).toByte()
        }
        val tz =
            byteArrayOf(
                (offsetMin shr 8).toByte(),
                offsetMin.toByte(),
            )
        return Iap2Csm.param(0, seconds) + Iap2Csm.param(1, tz) + Iap2Csm.param(2, byteArrayOf(dst.toByte()))
    }

    /** 大端 u16 数组（识别信息里的消息 ID 清单）。 */
    private fun u16List(bytes: ByteArray): List<Int> =
        (0 until bytes.size / 2).map {
            ((bytes[it * 2].toInt() and 0xFF) shl 8) or (bytes[it * 2 + 1].toInt() and 0xFF)
        }

    /** 0x1D01 身份参数（经 [ReceiverProfile.Signals] 与 [MfiLengthMemory.tunnelIdentityText] 统一生成可持久化键）。 */
    private fun mfiIdentityOf(signals: ReceiverProfile.Signals): String? =
        MfiLengthMemory.tunnelIdentityText(ReceiverProfile.stableIdentityKeyOf(signals))

    private fun mfiSignalsOf(params: Map<Int, Iap2Csm.Param>): ReceiverProfile.Signals =
        ReceiverProfile.Signals(
            name = paramText(params, 0),
            model = paramText(params, 1),
            manufacturer = paramText(params, 2),
            firmwareVersion = paramText(params, 4),
            sendIds = params[6]?.value?.let(::u16List)?.toSet(),
            receiveIds = params[7]?.value?.let(::u16List)?.toSet(),
        )

    private fun paramText(
        params: Map<Int, Iap2Csm.Param>,
        id: Int,
    ): String? =
        params[id]
            ?.value
            ?.decodeToString()
            ?.trimEnd('\u0000')
            ?.takeIf { it.isNotBlank() }

    private fun handleFrameLocked(
        bytes: ByteArray,
        acknowledgement: Int?,
    ) {
        frameCount++
        val frames = parser.offer(bytes, acknowledgement)
        for (message in frames) {
            val frame = message.frame
            if (frame.messageId != LOCATION_INFORMATION && (frameCount <= 30 || frameCount % 100 == 0)) {
                val hex =
                    if (frame.messageId in 0x4C00..0x4CFF || frame.messageId == 0x5003) {
                        "(omitted)"
                    } else {
                        frame.body.take(54).joinToString(" ") { "%02x".format(it) }
                    }
                log(
                    "IAPLINK: rx 0x${frame.messageId.toString(16)} " +
                        "(${Iap2MessageIds.nameOf(frame.messageId)}) ${frame.body.size}B hex=${hex.take(160)}",
                )
            }
            maybeRespondControlCsmLocked(message)
        }
        if (frames.isEmpty() && frameCount <= 10) {
            log("IAPLINK: rx ${bytes.size}B（尚无完整 CSM）hex=" + bytes.take(54).joinToString(" ") { "%02x".format(it) }.take(160))
        }
    }

    /** 引擎回调：EA 会话（2 号）数据帧——触摸 HID 的高概率载体。 */
    var onEaData: ((ByteArray) -> Unit)? = null

    /**
     * 引擎回调：iAP2 控制会话下发的 HID 报告解析出的 Android 媒体键。
     *
     * 车机方向盘/面板的上一曲、下一曲在 CarPlay 里走 `0x6802 AccessoryHIDReport`，
     * 只有 iAP2 链路真正建立后才会来（见 [eventLinkArmed]）。
     */
    var onMediaKey: ((Int) -> Unit)? = null

    /** 导航键（iDrive 旋钮/四向）：交给会话层注入虚拟屏（DPAD_*），不是全局媒体键。 */
    var onNavKey: ((Int) -> Unit)? = null

    /** 车机通过 `0x5003 SetNowPlayingInformation` 请求跳转到指定播放位置（毫秒）。 */
    var onNowPlayingSeek: ((Long) -> Unit)? = null

    /** 语音键（校准学习命中方向盘语音键时触发 CarLife VR_START）。 */
    var onVoiceKey: (() -> Unit)? = null

    /** 原始 HID 帧学习与自定义映射旁路（返回 Intercepted/Handled 时跳过默认解码）。 */
    var onHidFrame: ((RawHidFrame) -> HidCalibrationResult)? = null

    /** 车机在 0x6800 StartHID 里给出的 HID 描述符（单组件或未带 componentId 时的回退）。 */
    private var hidDescriptor: ByteArray? = null

    /** 多组件 HID 描述符映射（key = HIDComponentIdentifier param 0）。 */
    private val hidDescriptorsByComponent = HashMap<Int, ByteArray>()

    fun handleEaData(bytes: ByteArray) {
        eaCount++
        val hex = bytes.joinToString(" ") { "%02x".format(it) }
        if (eaCount <= 30 || eaCount % 100 == 0) {
            log("IAPLINK: EA 数据 #$eaCount ${bytes.size}B hex=${hex.take(200)}")
        }
        onEaData?.invoke(bytes)
    }

    companion object {
        private const val CSM_REASSEMBLY_PROBE_ENABLED = false
        private const val MAX_DEFERRED_CSMS = 16

        /** C1-1 真值表中合法 SYN maxLength 的下限。无效协商沿用引擎原路径。 */
        private const val MIN_FRAGMENT_PAYLOAD = 24 - Iap2LinkPacket.HEADER_BYTES - Iap2LinkPacket.CHECKSUM_BYTES
        private const val CHALLENGE_OVERHEAD = Iap2Csm.HEADER_BYTES + 4 // 参数 0 的 TLV 头
        private const val MIB3_SESSION_ID_CSM_BYTES = Iap2Csm.HEADER_BYTES + 4 + 36 // 参数 0 的 UUID 文本

        /** 隧道 MFi 冷启动基线（Frida 真机 20B 优先；顺序会被按车机记忆重排）。 */
        val TUNNEL_MFI_BASELINE = listOf(20, 32, 16)
        val TUNNEL_MFI_WINDOWS = mapOf(20 to 6_000L, 32 to 3_000L, 16 to 3_000L)
        const val TUNNEL_MFI_SILENT_WINDOW_MS = 1_500L

        /** 固定长度挑战的应答等待（覆盖车机芯片约 35 s 的内部超时）。 */
        const val PINNED_MFI_WINDOW_MS = 40_000L

        /**
         * 车机在事件通道上连续发到第几个 SYN marker 才判定「它在等我们回 marker」。
         * 真机（MIB3）在我们主动 detect 后就不再重发；Honda HFT 实测连发上百次，
         * 取 2 既能避开 MIB3 的一次探测重发，又不会让车机白等太久。
         */
        const val EVENT_LINK_MARKER_THRESHOLD = 2

        /**
         * 控制通道协商：每轮多久无进展就重开下一轮，最多几轮。
         * 车机 marker 是 1Hz，4s 一轮 ⇒ 每轮能收到 4 次重发机会；5 轮 ≈ 20s，
         * 之后停手静默等待（它真发 0x1D01 仍会被正常处理）。
         */
        const val CONTROL_SYN_ROUND_MILLIS = 4_000L
        const val MAX_CONTROL_SYN_ROUNDS = 5

        /** Safely split engine output before any part is sent to the receiver. */
        internal fun splitControlFrames(
            bytes: ByteArray,
            onMalformed: (String) -> Unit = {},
        ): List<ByteArray>? {
            val frames = ArrayList<ByteArray>()
            var offset = 0
            while (offset < bytes.size) {
                val remaining = bytes.size - offset
                if (remaining < 2) {
                    onMalformed("offset=$offset header<$remaining>")
                    return null
                }
                val isMarker = bytes[offset] == 0xFF.toByte() && bytes[offset + 1] == 0x55.toByte()
                val length =
                    if (isMarker) {
                        Iap2LinkEngine.MARKER.size
                    } else {
                        if (remaining < Iap2LinkPacket.HEADER_BYTES) {
                            onMalformed("offset=$offset header<$remaining>")
                            return null
                        }
                        if (bytes[offset] != 0xFF.toByte() || bytes[offset + 1] != 0x5A.toByte()) {
                            onMalformed("offset=$offset invalid magic")
                            return null
                        }
                        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)
                    }
                val minimum =
                    if (isMarker) {
                        Iap2LinkEngine.MARKER.size
                    } else {
                        Iap2LinkPacket.HEADER_BYTES
                    }
                if (length < minimum || length > remaining) {
                    onMalformed("offset=$offset length=$length remaining=$remaining")
                    return null
                }
                frames += bytes.copyOfRange(offset, offset + length)
                offset += length
            }
            return frames
        }

        /**
         * 0x6800 StartHID / 0x6802 AccessoryHIDReport 的组件标识参数号（uint16 HIDComponentIdentifier）。
         *
         * 本田 HFT 实测：`param id=0` 恒为 `00 03`（componentId=3），`param id=1` 为 HID 报文。
         */
        const val HID_COMPONENT_ID_PARAM = 0

        /**
         * 0x6802 AccessoryHIDReport 的报文参数号。
         *
         * 本田 HFT 实测：param 0 = 组件标识（`00 03`，永远不变），
         * param 1 = 真正的 HID 报文（如 `04` = 下一首）。取错参数号等于所有按键都解码成「无」。
         */
        const val HID_REPORT_DATA_PARAM = 1

        /** 从参数列表提取大端 uint HIDComponentIdentifier（1~4 字节）；缺失或超长返回 null。 */
        fun hidComponentIdFromParams(params: List<Iap2Csm.Param>): Int? {
            val bytes = params.firstOrNull { it.id == HID_COMPONENT_ID_PARAM }?.value ?: return null
            if (bytes.isEmpty() || bytes.size > 4) return null
            var id = 0
            for (b in bytes) {
                id = (id shl 8) or (b.toInt() and 0xFF)
            }
            return id
        }

        /** 参数明细只打前几帧（之后每帧都会触发按键动作，日志已足够）。 */
        const val HID_REPORT_VERBOSE_FRAMES = 8

        /** 同一按键持续按住多久才允许再次触发（模拟长按连发，短按绝不重复）。 */
        const val HID_HOLD_REPEAT_MILLIS = MediaKeyEdge.HOLD_REPEAT_MILLIS

        /**
         * MIB3 突发后车机应回的订阅类消息：通信/通话/列表/NowPlaying/StartHID。
         * 这些在真机（奥迪 MIB3）上紧跟突发到达；奔驰 MB_E-P-4（issue #62）一条都没有。
         */
        val SUBSCRIPTION_MESSAGE_IDS =
            setOf(
                START_COMMUNICATIONS_UPDATES,
                START_CALL_STATE_UPDATES,
                START_LIST_UPDATES,
                Iap2MessageIds.START_NOW_PLAYING_UPDATES,
                Iap2MessageIds.START_ROUTE_GUIDANCE_UPDATES,
                Iap2MessageIds.START_HID,
            )

        /**
         * 0x6802 的参数表 → HID 报文。
         *
         * 优先取 param [HID_REPORT_DATA_PARAM]；缺省（个别车机只给一个参数）时退回
         * 「最后一个 1~8 字节的参数」——注意**不能取第一个**：本田 HFT 的 param 0 恒为
         * `00 03`（报告类型），当成报文值会让所有按键都解成「无」。
         */
        fun hidReportFromParams(params: List<Iap2Csm.Param>): ByteArray? =
            params.firstOrNull { it.id == HID_REPORT_DATA_PARAM }?.value?.takeIf { it.isNotEmpty() }
                ?: params.lastOrNull { it.value.isNotEmpty() && it.value.size <= 8 }?.value

        // ---- MIB3 消息号（无正式名/未入 Iap2MessageIds 的小集合） ----
        const val MFI_AUTH_SERIAL = 0xAA06

        /** PKCS#7 signedData OID (1.2.840.113549.1.7.2) —— Apple MFi Auth 3.0 证书封套。 */
        private val OID_PKCS7_SIGNED_DATA =
            byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x07, 0x02)

        /** ECDSA id-ecPublicKey OID (1.2.840.10045.2.1) —— Auth 3.0 P-256 芯片，要求 32B SHA-256 挑战。 */
        private val OID_EC_PUBLIC_KEY =
            byteArrayOf(0x06, 0x07, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01)

        internal fun isAuth3Certificate(body: ByteArray): Boolean =
            containsSequence(body, OID_PKCS7_SIGNED_DATA) || containsSequence(body, OID_EC_PUBLIC_KEY)

        private fun containsSequence(
            haystack: ByteArray,
            needle: ByteArray,
        ): Boolean {
            if (needle.isEmpty() || haystack.size < needle.size) return false
            outer@ for (i in 0..(haystack.size - needle.size)) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return true
            }
            return false
        }

        const val LOCATION_INFORMATION = 0xFFFB

        // 隧道侧载荷是随机值，与 Iap2MessageIds.DEVICE_UUID_UPDATE（MAC 派生 UUID）语义是否相同未确认。
        const val DEVICE_UUID_OR_SESSION = 0x4E0C
        const val DEVICE_TIME = 0x4E0B
        const val DEVICE_LANGUAGE = 0x4E0A
        const val DEVICE_INFORMATION_UPDATE = 0x4E09
        const val AUX_STATUS_NOTIFICATION = 0xA100
        const val START_COMMUNICATIONS_UPDATES = 0x4157
        const val CALL_STATE_UPDATE = 0x4155
        const val START_CALL_STATE_UPDATES = 0x4154
        const val START_LIST_UPDATES = 0x4170
        const val LIST_UPDATE = 0x4171

        /** ---- 以下为 Frida 抓包的逐字节常量（MIB3 真机 iPhone → Audi MMI）---- */
        private val HEX_DIGITS = "0123456789abcdef"

        /** 0xFFFA StartLocationInformation。 */
        internal val MIB3_START_LOCATION_INFORMATION: ByteArray =
            hex(
                "40400032fffa00080000000000140004000100088001000000fa" +
                    "0004000200088002000000fa000400040008800400000014",
            )

        /** 0xFFF0 GPRMCDataStatusValuesNotification。 */
        internal val MIB3_GPRMC_DATA_STATUS: ByteArray =
            hex("4040000efff00004000000040001")

        /** 0x5001 NowPlayingUpdate 空态（无媒体/无播放）。 */
        internal val MIB3_NOW_PLAYING_UPDATE_IDLE: ByteArray =
            hex(
                "404000555001002a00000005000100000800040000000000050006000005000c0000" +
                    "0500100000050012000005001a8000250001000500000000080001000000000005" +
                    "000500000500060000050007000005001000",
            )

        /** 0x4158 CommunicationsUpdate 空态（无 SIM/无信号场景的可用占位）。 */
        internal val MIB3_COMMUNICATIONS_UPDATE_IDLE: ByteArray =
            hex(
                "404000644158000500000100050001060005000200000e0004e697a053494de58da1" +
                    "00000500050100050006010005000700000500080000050009000005000a000005" +
                    "000b000005000c010005000d000005000e000005000f0000050010000005001100",
            )

        private fun hex(s: String): ByteArray {
            val clean = s.replace(" ", "")
            return ByteArray(clean.length / 2) { i ->
                val hi = HEX_DIGITS.indexOf(clean[i * 2])
                val lo = HEX_DIGITS.indexOf(clean[i * 2 + 1])
                ((hi shl 4) or lo).toByte()
            }
        }
    }
}
