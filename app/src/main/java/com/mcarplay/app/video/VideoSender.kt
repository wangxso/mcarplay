package com.mcarplay.app.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import com.mcarplay.app.airplay.AirPlayCrypto
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.airplay.StreamFrameCipher
import com.mcarplay.app.airplay.TimingServer
import com.mcarplay.app.carlife.spsDimensions
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.TcpLiveness
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * CarPlay 主屏视频发送端（Phase 2-C2）。
 *
 * 线格式（对照 DiPlay ScreenStream.kt）：
 *  - 每条消息 = 128 字节头 + body；头部 = [0..3] u32LE body 长度、[4] opcode、
 *    [8..15] NTP 32.32 LE 发送时间；整头作帧加密 AAD，其余字节为零
 *  - opcode 1 = VideoConfig：明文 avcC 记录（looksLikeAvcC 判定）
 *  - opcode 0 = VideoFrame：ChaCha20-Poly1305 密封的「4 字节 BE 长度前缀 NAL 序列」，
 *    nonce = nonce64(帧计数)，计数按帧顺序从 0 递增
 *
 * 视频源：MediaCodec Surface 输入（H.264 硬编码），内容由画面源渲染
 * （隐形屏模式的 DualDisplayComposer 输入 Surface）。
 */
class VideoSender(
    private val host: String,
    private val dataPort: Int,
    /**
     * 帧加密方式（catplay `ScreenFrameCodec` 三种形态）：
     *  - ChaCha：已配对（pair-verify 派生流密钥）
     *  - AesCtr：未配对会话（`et=NONE`，AES-128-CTR + 全零会话密钥）
     */
    private val frameCipher: StreamFrameCipher,
    /** H.264 4:2:0 要求偶数尺寸——奇数高度会让编码器在首帧输入时进错误态（125% 缩放实测踩坑）。 */
    width: Int,
    height: Int,
    /** 目标帧率（30/60）：编码器元数据 + 60fps 提码率；实际节奏由合成器驱动。 */
    private val targetFps: Int = 30,
    private val log: (String) -> Unit,
    /** 推流自然结束（对端断开等）时回调——CarPlay 会话真实结束的信号。 */
    private val onEnded: (() -> Unit)? = null,
    /**
     * 屏幕流内 keepAlive 帧是否携带统计体（车机 /info 的 `keepAliveSendStatsAsBody`）。
     * 奥迪 MMI 3315 声明 true → opcode=5 + bplist 统计体；否则 opcode=2 空帧。
     * 真 iPhone/catplay 在视频持续推流时**仍然每秒发一次**——它不是视频流量的备份，
     * 而是接收端屏幕上独立的存活信号（2026-10-19 奥迪 3315 两轮实测：缺它时
     * RECORD 后 10.2s 整轮被 reset，视频/feedback/事件通道全都健康）。
     */
    private val keepAliveWithStats: Boolean = false,
    /**
     * Optional external H.264 source. When set, no MediaCodec encoder is
     * created; access units are framed and encrypted exactly like encoded
     * frames from the local Surface path.
     */
    private val externalVideoSource: ExternalVideoSource? = null,
    /** Plain payload bytes of a successfully sent frame, from passthrough or an encoder. */
    private val onVideoFrameSent: ((Int) -> Unit)? = null,
    /** 车机 /info displays[0].maxFPS（0 = 未知）；只约束转码时的编码帧率。 */
    private val receiverMaxFps: Int = 0,
    /** 首帧即走手机端转码（Baseline + 按 maxFPS 限帧），不等 forceKeyFrame 风暴。 */
    private val transcodeFromStart: Boolean = false,
    /**
     * 主屏此刻是否归手机。归车机时暂停全部视频帧；归还后等新的 IDR 再恢复。
     * 默认 true = 调用方未提供资源仲裁状态时不改变原行为。
     */
    private val phoneOwnsScreen: () -> Boolean = { true },
    /** 主屏归属导致的屏幕视频暂停/恢复；用于让诊断层区分“主动暂停”和“传输停滞”。 */
    private val onScreenOutputSuspended: (Boolean) -> Unit = {},
    /** 实验开关：源帧 SPS 尺寸与车机流尺寸不符时，首个源帧即启动手机端转码（无需等要帧风暴）。 */
    private val transcodeOnGeometryMismatch: Boolean = false,
    /** 自动宽高比转码：源画面明显宽于车机流时，首个源帧即启动手机端转码（由 Policy 门控）。 */
    private val transcodeOnAspectMismatch: Boolean = false,
    private val paceScreenBursts: Boolean = false,
    private val uptimeMs: () -> Long = { android.os.SystemClock.uptimeMillis() },
    private val onPhysicalLayoutTranscodeFailed: (() -> Unit)? = null,
    /** 本轮共享租约；null 保持原有未绑定 Socket 路径，非 null 时仅由租约提供数据口 Socket。 */
    private val socketLease: SocketLease? = null,
) {
    /** 由 [ScreenSenderPlan] 注入；同一轮 recovery 的 replacement sender 共用。 */
    internal var frameTimestampAllocator = MonotonicVideoFrameTimestamp()

    /**
     * 画布尺寸 + 是否转码：两者必须原子地一起读写（评审 P2）。
     * 见 [VideoCanvasState]：源尺寸更新与转码发布经同一把锁，避免「源线程判断未转码 → 转码线程
     * 发布固定画布 → 源线程再覆盖」的交错。
     */
    private val canvas = VideoCanvasState((width / 2) * 2, (height / 2) * 2)

    /** 读取画布的一次性快照（两者来自同一版本）。 */
    private fun canvasSize(): VideoCanvasState.Size = canvas.read()

    val videoWidth: Int get() = canvasSize().width
    val videoHeight: Int get() = canvasSize().height

    /**
     * 诊断/实验：VideoConfig 成功写出后回调**实际发送的**画布尺寸。
     *
     * 透传路径 = CarWith SPS 尺寸；转码/本地编码 = 编码器画布。只在写成功之后回调，
     * 因此可以用它判断「实验是否真的改变了发给车机的尺寸」——不能拿请求值或首个源帧
     * 到达时的画布代替（PR #78 评审 P2：源帧可能未发送，之后尺寸还可能变）。
     */
    @Volatile
    var onVideoConfigSent: ((width: Int, height: Int) -> Unit)? = null

    /**
     * CarWith 源尺寸是否与上次 [setVideoDimensions] 记录的不同。转码后 [videoWidth]/[videoHeight]
     * 固定为车机流尺寸，拿源尺寸比它会每帧都误判为格式变化（2026-11-01 审查）。
     */
    fun isNewSourceSize(
        sourceWidth: Int,
        sourceHeight: Int,
    ): Boolean = (sourceWidth / 2) * 2 != this.sourceWidth || (sourceHeight / 2) * 2 != this.sourceHeight

    /** 与车机协商的流尺寸（屏幕 SETUP 时定型）；转码时的输出尺寸。 */
    private val streamWidth: Int = (width / 2) * 2
    private val streamHeight: Int = (height / 2) * 2

    /** CarWith 实际 SPS 尺寸（0 = 尚未收到）。 */
    @Volatile
    private var sourceWidth = 0

    @Volatile
    private var sourceHeight = 0

    private enum class PhysicalLayoutState { ACTIVE, WAITING_FOR_BASELINE, BASELINE }

    @Volatile
    private var physicalLayoutState =
        if (onPhysicalLayoutTranscodeFailed == null) PhysicalLayoutState.BASELINE else PhysicalLayoutState.ACTIVE
    private val baselineReady = CountDownLatch(1)
    internal val waitingForBaselineSource: Boolean
        get() = physicalLayoutState == PhysicalLayoutState.WAITING_FOR_BASELINE

    /** 透传失败后的手机端转码（null = 透传）；只切换一次，失败不再重试。 */
    @Volatile
    private var transcoder: CarWithTranscoder? = null

    /** 转码只尝试一次：事件线程与控制动作线程都可能触发，原子认领。 */
    private val transcodeClaimed = AtomicBoolean(false)
    private val keyFrameStorm = KeyFrameStorm()
    private val sustainedStormNoted = AtomicBoolean(false)

    /** 透传码流特征与车机要帧时序（诊断）；会话结束时汇总一行。 */
    private val streamStats = PassthroughStreamStats()
    private val streamStatsLogged = AtomicBoolean(false)
    private val screenOutputGate = ScreenOutputGate()
    private val screenSuspendedReported = AtomicBoolean(false)
    private val screenOwnershipErrorLogged = AtomicBoolean(false)
    private var lastStreamStatsLogAt = 0L

    /** 车机经屏幕数据口回传的字节数（正常为 0；非 0 或被车机关闭都值得记录）。 */
    private val inboundBytes =
        java.util.concurrent.atomic
            .AtomicLong()

    /** 最近一次车机 `forceKeyFrame` 距上一个已发 IDR 的毫秒数（null = 尚无 IDR）。 */
    @Volatile
    var lastReceiverRequestIdrGapMs: Long? = null
        private set

    /** 透传线程与转码编码线程都会在退出时收尾：每个 sender 实例只通知一次。 */
    private val endNotification = VideoEndNotification()

    /** 透传线程与转码编码线程可能同时写数据口：所有网络写入串行。 */
    private val writeLock = Any()

    /**
     * 转码资源发布与 [stop] 互斥：stop 之后才初始化完的编码器 / EGL 由初始化方自己释放。
     * 发布时会在持有本锁的情况下等 [writeLock]，而写线程可能阻塞在 socket 上，
     * 所以 stop 必须先关 socket、再取本锁（否则断开按钮会卡住主线程）。
     */
    private val lifecycleLock = Any()

    /** 正在把 CarWith 画面缩放转码（而非原样透传）。 */
    val isTranscoding: Boolean get() = transcoder != null

    /** 正在原样透传外部 H.264（关键帧请求只能转给 CarWith，无法保证立即生效）。 */
    val isExternalPassthrough: Boolean get() = externalVideoSource != null && transcoder == null

    @Volatile
    private var socket: Socket? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private val running = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)

    /** 有序拆会话时停止新帧，暂留数据 socket，直到 TEARDOWN 后由 stop() 关闭。 */
    private val quiescing = AtomicBoolean(false)
    private var frameCounter = 0L
    private var configSent = false

    /** AES-CTR 密钥流实例：状态必须跨帧连续（每帧新建会导致对端解出乱码）。 */
    private val aesStream: AirPlayCrypto.Aes128CtrStream? =
        (frameCipher as? StreamFrameCipher.AesCtr)?.let { AirPlayCrypto.Aes128CtrStream(it.key, it.iv) }

    // ---- 视频输出停滞看门狗（issue #72 任务 C）----
    // 观测值全部是 volatile：由写线程/编码线程更新，健康线程只读。健康线程自己**不写 socket**，
    // 它只判定并置位 [healthKeyFramePending]，由仍活着的 drain 线程消费后补关键帧——
    // 写阻塞时 drain 线程正卡在 write 里，天然不会把新 IDR 塞到积压之后。
    private val healthClockMs: () -> Long = uptimeMs

    /** 最近一次「视频帧成功写出」的时刻；0 = 本次会话尚未写过。 */
    @Volatile
    private var lastVideoWriteAtMs = 0L

    /**
     * 本次会话是否已经成功写出过视频帧。
     *
     * 看门狗只在「已经出过帧」之后才判定停滞：启动/首帧建立慢由连接 timeline 负责，
     * 这里没有足够证据区分「编码器故障」与「还没开始出帧」，所以不报警、更不补帧。
     */
    @Volatile
    private var videoWriteSeen = false

    /** 当前这次 socket 写进入 `write`/`flush` 的时刻；0 = 没有写在途（含还没开始写）。 */
    @Volatile
    private var writeStartedAtMs = 0L

    /**
     * 源输入与编码器输出的单调序号。
     *
     * 不能用「可清布尔」表达「自上次成功写以来是否有新输入」：写线程在 `flush` 返回后还要等
     * `outputHealth` 锁（健康线程可能正在锁内记日志），这段时间里另一条线程完全可能送入新帧；
     * 布尔值随后被写线程清掉，新输入就永久丢失，编码器卡在这帧上时会被误判成「无输入」。
     * 序号只增不减，配合「写入开始前的快照」，写入期间/之后到达的事件不可能被抹掉。
     */
    private val sourceInputSeq = AtomicLong(0)
    private val encoderOutputSeq = AtomicLong(0)

    /** 最近一次成功写视频帧**开始前**的序号快照；序号更大即表示写完之后确实有新事件。 */
    @Volatile
    private var sourceInputSeqAtLastWrite = 0L

    @Volatile
    private var encoderOutputSeqAtLastWrite = 0L

    /** 健康判定要求补一次关键帧；由 drain 线程消费。 */
    private val healthKeyFramePending = AtomicBoolean(false)

    private val outputHealth = VideoOutputHealth()

    @Volatile
    private var healthThread: Thread? = null
    private val healthMonitorRunning = AtomicBoolean(false)

    /** 上一次屏幕流 keepAlive 的时刻（uptimeMillis；0 = 尚未发过）。 */
    private var lastKeepAliveAt = 0L

    /** 两次 keepAlive 之间的帧数/字节数（统计体用，catplay ScreenSenderStats 同义）。 */
    private var framesSinceKeepAlive = 0
    private var bytesSinceKeepAlive = 0L
    private var keepAliveCount = 0L
    private var cachedVideoConfig: ByteArray? = null
    private var encoderSps: ByteArray? = null
    private var encoderPps: ByteArray? = null

    /** 主屏拿回后，下一个 CarWith IDR 前重发 VideoConfig 并内联 SPS/PPS（见 [reprimeOnNextKeyFrame]）。 */
    private val reprimePending = AtomicBoolean(false)
    private val encoderReprimePending = AtomicBoolean(false)

    /**
     * 透传队列（容量 8，见 [PassthroughFrameQueue]）。入队方是 CarLife 读线程，出队方是推流线程；
     * 本字段只做内存排队，不做任何阻塞式网络调用。
     *
     * 丢帧后的「解码链已断」标记随帧入队（[PassthroughFrameQueue.Entry.discontinuityBefore]），
     * 不单独保存：否则入队唤醒推流线程与打标记之间存在窗口，新 IDR 可能先被消费、
     * 再被迟到的标记多等一个 IDR（2026-11-16 审查）。
     */
    private val externalQueue = PassthroughFrameQueue()

    /** 队满换入新 IDR 的累计次数（日志限流用，避免每秒刷屏）。 */
    private val queueReplacements =
        java.util.concurrent.atomic
            .AtomicLong()

    /** 队满后向 CarWith 补要关键帧：限流 + 后台线程，避免阻塞 CarLife 读线程。 */
    private val overflowKeyFrameRecovery =
        OverflowKeyFrameRecovery(
            request = {
                // 会话已停止/在拆：后台线程不得再向 CarWith 发命令。
                if (stopped.get() || quiescing.get() || !running.get()) {
                    false
                } else {
                    requestKeyFrame(fromReceiver = false)
                }
            },
            // 与屏幕门控/统计共用同一个单调时钟（SystemClock.uptimeMillis）。
            nowMillis = uptimeMs,
            log = log,
        )

    @Volatile
    private var framesSent = 0L

    /** 推流是否活跃（静默降噪守卫判断用：start 失败时保持 false）。 */
    val isRunning: Boolean get() = running.get()

    /** 已发送帧总数（英雄卡实时帧率 = 1s 轮询取差值）。 */
    val framesSentTotal: Long get() = framesSent

    internal val screenFramesSkippedTotal: Long
        get() = synchronized(screenOutputGate) { screenOutputGate.skippedFramesTotal }

    /** 转码恢复后需要重发编码器 VideoConfig；测试用。 */
    internal val isEncoderReprimePending: Boolean
        get() = encoderReprimePending.get()

    /** 透传恢复后需要重发 CarWith VideoConfig；测试用。 */
    internal val isPassthroughReprimePending: Boolean
        get() = reprimePending.get()

    /** 视频输出停滞看门狗摘要；测试用。 */
    internal fun outputHealthSummary(): String = synchronized(outputHealth) { outputHealth.summary() }

    /** 本轮停滞累计补关键帧次数；测试用。 */
    internal fun outputHealthKeyFrameRequests(): Int = synchronized(outputHealth) { outputHealth.requestedKeyFrames }

    /** 显式驱动一次健康采样；测试用（模拟迟到的监测轮次）。 */
    internal fun sampleOutputHealthForTest() = sampleOutputHealth()

    /** 模拟源线程在写进行期间送入新帧；测试用。 */
    internal fun markSourceInputForTest() = markSourceInput()

    /** 当前是否有 socket 写卡在 `write`/`flush` 里；测试用。 */
    internal fun isHealthWriteInFlightForTest(): Boolean = writeStartedAtMs != 0L

    /** 健康线程是否仍在运行（会话停止后必须结束）；测试用。 */
    internal fun isHealthMonitorAlive(): Boolean = healthMonitorRunning.get()

    /** 队满补要关键帧的派发线程是否仍在运行；测试用。 */
    internal fun isOverflowRecoveryAlive(): Boolean = overflowKeyFrameRecovery.isWorkerAlive

    /** 测试专用：start() 发布运行状态前的同步点；生产路径保持 null。 */
    internal var beforeStartPublishForTest: (() -> Unit)? = null

    /** 测试专用：start() 发布运行状态成功后、后继副作用前的同步点；生产路径保持 null。 */
    internal var afterStartPublishForTest: (() -> Unit)? = null

    /** 测试专用：替换启动编码器创建；生产路径保持 null，始终走真实 MediaCodec。 */
    internal var startEncoderForTest: ((Int, Int, Int) -> StartEncoderResources)? = null

    /** 测试专用：实际释放非空编码资源后回调；生产路径保持 null。 */
    internal var onVideoResourcesReleasedForTest: (() -> Unit)? = null

    internal class StartEncoderResources(
        val codec: MediaCodec?,
        val surface: Surface?,
        val release: () -> Unit,
    )

    /**
     * 队列里是否还有带断流标记的帧（测试与诊断用）。
     *
     * 标记与帧一起入队、随帧一起取出，所以这里读到 true 就表示「消费方还没拿到那个恢复点」。
     */
    internal val isPassthroughResyncPending: Boolean
        get() = externalQueue.hasPendingDiscontinuity()

    /** 转码路径：门控已确认暂停时不再解码/编码；读取失败按暂停处理，与 [admitScreenFrame] 一致。 */
    private fun screenFeedPaused(): Boolean {
        val owns =
            try {
                phoneOwnsScreen()
            } catch (_: Exception) {
                false
            }
        if (owns) return false
        return synchronized(screenOutputGate) { screenOutputGate.isSuspended }
    }

    /**
     * 视频输出停滞看门狗（issue #72 任务 C）。
     *
     * 独立于阻塞的 socket 写：写阻塞时写线程卡在 `write` 里，只有另一条线程还能观察到
     * 「已经 5 s 没有成功写出」。本线程**只采样 + 记日志**，从不写 socket、从不直接向 CarLife
     * 要帧——补帧通过 [healthKeyFramePending] 交给 drain 线程，写阻塞时 drain 也被卡住，
     * 于是不会把新 IDR 排到积压之后。主屏暂停、有序关闭、会话停止时整体短路。
     *
     * 用 [uptimeMs]（可注入）而非壁钟：设备改时间不影响停滞判定。
     */
    private fun startHealthMonitor() {
        if (externalVideoSource == null) return
        healthMonitorRunning.set(true)
        val thread =
            Thread({
                try {
                    while (running.get() && !quiescing.get() && !stopped.get()) {
                        runCatching { sampleOutputHealth() }
                        try {
                            Thread.sleep(HEALTH_SAMPLE_INTERVAL_MS)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                    }
                } finally {
                    // 只在线程真正退出时清标志：测试据此确认 stop() 没有留下线程
                    healthMonitorRunning.set(false)
                }
            }, "video-health").apply {
                isDaemon = true
                start()
            }
        synchronized(lifecycleLock) {
            if (stopped.get() || quiescing.get()) {
                thread.interrupt()
            } else {
                healthThread = thread
            }
        }
    }

    /**
     * 主屏输出是否被扣住：手机不再持有主屏，或门控正在等新 IDR。
     * 这两段本来就不写视频帧，健康监测必须短路，否则会把主动暂停误报成传输停滞。
     */
    private fun screenOutputHeld(): Boolean {
        val owns =
            try {
                phoneOwnsScreen()
            } catch (_: Exception) {
                false
            }
        if (!owns) return true
        return synchronized(screenOutputGate) { screenOutputGate.isHoldingOutput }
    }

    private fun sampleOutputHealth() {
        val paused = screenOutputHeld()
        val halted = paused || stopped.get() || quiescing.get()
        // 定稿判定、采样、时间戳读取、请求标志发布/失效、以及日志报告全部在同一把锁内完成：
        //  - stop() 若先定稿并 reset，旧采样不得再把状态填回去或重新置位补帧请求；
        //  - 采样若先完成、stop() 随后定稿，日志也不得打在会话结束之后（no-late-log）。
        synchronized(outputHealth) {
            if (healthFinalized.get()) return
            if (!videoWriteSeen) {
                // 还没出过帧：没有证据区分「编码器故障」与「启动/首帧建立慢」，不判定
                healthKeyFramePending.set(false)
                outputHealth.reset()
                return
            }
            val now = healthClockMs()
            if (halted) {
                // 主屏暂停/关闭期间的「没有写」是预期行为：把基线推进到当前时刻，
                // 否则恢复后第一次采样就会把暂停时长当成停滞（可能直接 GIVE_UP）。
                // 同时提交序号快照：暂停期间到达的输入不属于「恢复后的新事件」
                lastVideoWriteAtMs = now
                sourceInputSeqAtLastWrite = sourceInputSeq.get()
                encoderOutputSeqAtLastWrite = encoderOutputSeq.get()
            }
            val lastWrite = lastVideoWriteAtMs
            // 还没有成功写过（理论上 start 已设基线）：按 0 处理，不误报
            val sinceLastWrite = if (lastWrite == 0L) 0L else now - lastWrite
            val inFlightStart = writeStartedAtMs
            val inFlight = if (inFlightStart == 0L) 0L else (now - inFlightStart).coerceAtLeast(0L)
            val sourceInputSinceLastWrite = sourceInputSeq.get() > sourceInputSeqAtLastWrite
            val encoderOutputSinceLastWrite =
                if (transcoder != null) encoderOutputSeq.get() > encoderOutputSeqAtLastWrite else null
            val sampled =
                outputHealth.sample(
                    sinceLastWriteMs = sinceLastWrite,
                    writeInFlightMillis = inFlight,
                    sourceInputSinceLastWrite = sourceInputSinceLastWrite,
                    encoderOutputSinceLastWrite = encoderOutputSinceLastWrite,
                    paused = paused,
                    stopped = stopped.get() || quiescing.get(),
                )
            if (sampled.action == VideoOutputHealth.Action.REQUEST_KEY_FRAME) {
                healthKeyFramePending.set(true)
            } else if (!sampled.keepsPendingKeyFrameRequest) {
                // 写阻塞/用尽/恢复/无输入/暂停：任何未消费的补帧请求都必须作废
                healthKeyFramePending.set(false)
            }
            reportHealth(sampled)
        }
    }

    /** 让尚未被 drain 消费的补帧请求失效（暂停、启动早期等不判定的窗口）。 */
    private fun invalidateHealthRequest() {
        synchronized(outputHealth) {
            healthKeyFramePending.set(false)
            outputHealth.reset()
        }
    }

    private fun reportHealth(decision: VideoOutputHealth.Decision) {
        when (decision.action) {
            VideoOutputHealth.Action.NONE ->
                if (decision.recovered) {
                    log("VIDEO: 视频输出恢复（停滞最长 ${decision.maxStalledMillis}ms）")
                }
            VideoOutputHealth.Action.WARN -> {
                if (!decision.warning) return
                log(
                    "VIDEO: 视频输出停滞 ${decision.stalledMillis}ms（${decision.kind.label}）——" +
                        when (decision.kind) {
                            VideoOutputHealth.Kind.WRITE_BLOCKED -> "写路径阻塞，补关键帧只会加剧积压，只记诊断"
                            VideoOutputHealth.Kind.NO_SOURCE_INPUT -> "CarWith 暂无新帧，不是编码器故障"
                            else -> "等待编码器输出"
                        },
                )
            }
            VideoOutputHealth.Action.REQUEST_KEY_FRAME -> {
                log(
                    "VIDEO: 视频输出停滞 ${decision.stalledMillis}ms（${decision.kind.label}）——" +
                        "补关键帧第 ${decision.keyFrameRequests}/${VideoOutputHealth.MAX_KEY_FRAME_REQUESTS} 轮",
                )
            }
            VideoOutputHealth.Action.GIVE_UP -> {
                if (decision.giveUp) {
                    val remedy =
                        if (decision.keyFrameRequests > 0) {
                            "自动补救已用尽（已补 ${decision.keyFrameRequests} 轮）"
                        } else {
                            "未补关键帧（${decision.kind.label}）"
                        }
                    log(
                        "VIDEO: 视频输出停滞 ${decision.stalledMillis}ms（${decision.kind.label}）——" +
                            "$remedy，保留传输，交给 TCP keepalive 判死",
                    )
                }
            }
        }
    }

    /** 供 drain 线程调用：消费健康线程置位的补帧请求。在 drain 线程内执行，避免额外线程直接要帧。 */
    private fun consumeHealthKeyFrameRequest() {
        if (!healthKeyFramePending.getAndSet(false)) return
        if (!running.get() || quiescing.get() || stopped.get()) return
        val requested = requestKeyFrame(fromReceiver = false)
        log("VIDEO: 停滞自动补救——补关键帧${if (requested) "已提交" else "未提交"}")
    }

    /** 包住一次 socket 写：记录「有写在途」，健康线程据此把停滞判成写阻塞而非编码器故障。 */
    private inline fun <T> trackedWrite(block: () -> T): T {
        writeStartedAtMs = healthClockMs()
        try {
            return block()
        } finally {
            writeStartedAtMs = 0L
        }
    }

    /**
     * 视频帧成功写出：清空自上次写出以来的输入/编码器标记，并刷新「上次成功写」时间。
     *
     * **不在这里重置健康状态机**：`warned`/`gaveUp`/`maxStalled` 必须保留到下一次采样，由
     * [VideoOutputHealth.sample] 的恢复分支统一收尾并报告 `视频输出恢复`（附带最长停滞时长）。
     * 若在这里提前 reset，恢复事件永远无法被观察到，最长停滞时长也随之丢失。
     */

    /**
     * 视频帧成功写出：把「写入开始前」的输入/输出序号快照提交为基线，并刷新写出时间。
     *
     * **不在这里重置健康状态机**：`warned`/`gaveUp`/`maxStalled` 必须保留到下一次采样，由
     * [VideoOutputHealth.sample] 的恢复分支统一收尾并报告 `视频输出恢复`（附带最长停滞时长）。
     * 若在这里提前 reset，恢复事件永远无法被观察到，最长停滞时长也随之丢失。
     *
     * 用提交快照而不是「清布尔」：`flush` 返回后到本方法拿到锁之间，源线程/编码线程可能又推进了
     * 序号；只要它们的序号大于快照，就会被算作「写完之后的新事件」，不会被这里抹掉。
     */
    private fun markVideoWriteSucceeded(
        sourceSeqBeforeWrite: Long,
        encoderSeqBeforeWrite: Long,
    ) {
        synchronized(outputHealth) {
            lastVideoWriteAtMs = healthClockMs()
            videoWriteSeen = true
            sourceInputSeqAtLastWrite = sourceSeqBeforeWrite
            encoderOutputSeqAtLastWrite = encoderSeqBeforeWrite
            // 输出已经恢复：尚未被 drain 消费的补帧请求随之作废
            healthKeyFramePending.set(false)
        }
    }

    private fun markSourceInput() {
        sourceInputSeq.incrementAndGet()
    }

    private fun markEncoderOutput() {
        encoderOutputSeq.incrementAndGet()
    }

    /**
     * 提前建立屏幕数据端口 TCP 连接（幂等）。
     *
     * 车机看门狗（2026-10-17 奥迪实测）：屏幕流 SETUP 之后 ~2s 内数据端口必须连上，
     * 否则直接 reset 控制通道拆掉整轮会话。音频 SETUP 本身要 ~2.1s，若排在它后面，
     * 端口连接必然迟到——所以协商音频前先调本方法。catplay 亦然（视频 SETUP 后立即
     * finish_tx 连流，再协商音频）。
     */
    fun openDataPort(): Boolean {
        if (stopped.get() || quiescing.get()) return false
        val lease = socketLease
        if (lease?.isClosed() == true) return false
        if (reuseDataSocketIfOpen()) return true
        if (leaseCancelled(lease)) return false
        var candidate: Socket? = null
        return try {
            val client =
                if (lease == null) {
                    Socket()
                } else {
                    lease.tcp()
                }
            candidate = client
            if (leaseCancelled(lease)) {
                discardDataSocket(client)
                return false
            }
            if (paceScreenBursts) {
                runCatching { client.sendBufferSize = 96 * 1024 }
                    .onFailure {
                        if (!leaseCancelled(lease)) {
                            log("VIDEO: 无法缩小发送缓冲，保留系统默认值")
                        }
                    }
            }
            if (leaseCancelled(lease)) {
                discardDataSocket(client)
                return false
            }
            client.connect(InetSocketAddress(host, dataPort), 5_000)
            if (leaseCancelled(lease)) {
                discardDataSocket(client)
                return false
            }
            client.tcpNoDelay = true
            // 推流是长连接：车机熄火/走出热点时链路常不发 RST，写入会阻塞在满窗口上，
            // 编码器线程随之卡死（表现为「画面停在最后一帧」）。
            TcpLiveness.configure(
                client,
                "视频数据口",
                if (lease == null) {
                    log
                } else {
                    { line -> if (!leaseCancelled(lease)) log(line) }
                },
            )
            if (leaseCancelled(lease)) {
                discardDataSocket(client)
                return false
            }
            when (publishDataSocket(client, lease)) {
                DataPortPublication.REJECTED -> {
                    discardDataSocket(client)
                    return false
                }

                DataPortPublication.ALREADY_OPEN -> {
                    runCatching { client.close() }
                    return !leaseCancelled(lease)
                }

                DataPortPublication.PUBLISHED -> Unit
            }
            if (leaseCancelled(lease)) {
                discardDataSocket(client)
                return false
            }
            if (!logDataPortReady(client, lease)) {
                discardDataSocket(client)
                return false
            }
            startInboundMonitor(client)
            if (leaseCancelled(lease)) {
                discardDataSocket(client)
                return false
            }
            true
        } catch (error: Exception) {
            candidate?.let { discardDataSocket(it) }
            if (!leaseCancelled(lease)) {
                log("VIDEO: 数据端口连接失败 - ${error.message}")
            }
            false
        }
    }

    private fun logDataPortReady(
        client: Socket,
        lease: SocketLease?,
    ): Boolean {
        val message =
            "VIDEO: 数据端口已连通 $host:$dataPort（等 RECORD 后启动编码器） " +
                "sndBuf=${runCatching { client.sendBufferSize }.getOrNull()} " +
                "rcvBuf=${runCatching { client.receiveBufferSize }.getOrNull()}"
        if (lease == null) {
            log(message)
            return true
        }
        return lease.ifOpen {
            if (stopped.get() || quiescing.get()) {
                false
            } else {
                log(message)
                true
            }
        } == true
    }

    private enum class DataPortPublication { PUBLISHED, ALREADY_OPEN, REJECTED }

    private fun reuseDataSocketIfOpen(): Boolean {
        val existing = socket ?: return false
        if (existing.isClosed) return false
        val lease = socketLease ?: return true
        return lease.ifOpen {
            synchronized(lifecycleLock) {
                !stopped.get() && !quiescing.get() && socket === existing && !existing.isClosed
            }
        } == true
    }

    private fun leaseCancelled(lease: SocketLease?): Boolean = lease != null && (stopped.get() || quiescing.get() || lease.isClosed())

    private fun publishDataSocket(
        client: Socket,
        lease: SocketLease?,
    ): DataPortPublication {
        fun publish(): DataPortPublication =
            synchronized(lifecycleLock) {
                if (stopped.get() || quiescing.get() || client.isClosed) {
                    DataPortPublication.REJECTED
                } else {
                    val current = socket
                    if (current != null && !current.isClosed) {
                        DataPortPublication.ALREADY_OPEN
                    } else {
                        socket = client
                        DataPortPublication.PUBLISHED
                    }
                }
            }
        return if (lease == null) publish() else lease.ifOpen { publish() } ?: DataPortPublication.REJECTED
    }

    private fun discardDataSocket(client: Socket) {
        synchronized(lifecycleLock) {
            if (socket === client) socket = null
        }
        runCatching { client.close() }
    }

    /**
     * 原子发布启动运行状态。
     *
     * 锁序固定为 `lease.ifOpen` → `synchronized(lifecycleLock)`。禁止在持有 `lifecycleLock` 时
     * 调用任何租约方法（含 `SocketLease.close()`/`isClosed()`）：`SocketLease.close()` 需要租约锁，
     * 反向获取会与发布线程互锁。测试/回调不得伪造持锁调用租约，须通过回调、并发线程或锁外同步点
     * （如 [beforeStartPublishForTest]/[afterStartPublishForTest]）触发取消。
     */
    private fun publishStartState(publish: () -> Unit): Boolean {
        fun commit(): Boolean =
            synchronized(lifecycleLock) {
                if (stopped.get() || quiescing.get()) {
                    false
                } else {
                    publish()
                    true
                }
            }
        val lease = socketLease
        return if (lease == null) commit() else lease.ifOpen { commit() } ?: false
    }

    /**
     * 发布后的统一取消判定（仅非空租约；null 保持原有路径语义）。
     *
     * 在锁外先读取最终已发布 Socket 状态，再检查停止/静默，最后读取租约关闭状态。
     * `SocketLease.close()` 先在租约锁内发布 `closed`，再在锁外逆序关闭跟踪的 Socket；
     * 若先读 `lease.isClosed()` 再读 `client.isClosed`，多 Socket 关闭被延迟时会误判可启动。
     * 调用方必须在每个外部可见步骤之前，以及每个可能重入关闭的回调/日志返回之后重新调用，
     * 不得只依赖 `lease.ifOpen` 的进入检查。
     */
    private fun leasedStartCancelled(lease: SocketLease?): Boolean {
        if (lease == null) return false
        val client = socket
        val clientClosed = client == null || client.isClosed
        return clientClosed || stopped.get() || quiescing.get() || lease.isClosed()
    }

    /** 租约启动已取消时在锁外收尾；返回 true 表示已停止并清理。null 租约路径永不触发。 */
    private fun abortLeasedStartIfCancelled(lease: SocketLease?): Boolean {
        if (!leasedStartCancelled(lease)) return false
        stop()
        return true
    }

    /**
     * 屏幕数据口是单向的（手机 → 车机）。车机关闭数据口时关闭本端 socket，唤醒可能阻塞的发送线程。
     */
    private fun startInboundMonitor(client: Socket) {
        Thread({
            if (socketLease?.isClosed() == true) return@Thread
            val buffer = ByteArray(2048)
            try {
                val input = client.getInputStream()
                while (!client.isClosed) {
                    val count =
                        try {
                            input.read(buffer)
                        } catch (_: java.net.SocketTimeoutException) {
                            continue
                        }
                    if (count < 0) {
                        if (socket === client && socketLease?.isClosed() != true) {
                            log("VIDEO: 车机关闭了屏幕数据口（EOF，此前回传 ${inboundBytes.get()}B，已发 $framesSent 帧）")
                            if (!quiescing.get()) client.close()
                        }
                        return@Thread
                    }
                    val total = inboundBytes.addAndGet(count.toLong())
                    if (total == count.toLong() || total / 4096 != (total - count) / 4096) {
                        log(
                            "VIDEO: 车机经屏幕数据口回传 ${count}B（累计 ${total}B）前 32 字节=" +
                                buffer.take(minOf(count, 32)).joinToString(" ") { "%02x".format(it) },
                        )
                    }
                }
            } catch (error: Exception) {
                if (socket === client && socketLease?.isClosed() != true) {
                    log("VIDEO: 屏幕数据口读取结束 - ${error.message}（已发 $framesSent 帧）")
                }
            }
        }, "video-inbound").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 启动编码与推流。编码器输入 Surface 通过 [onSurfaceReady] 交给调用方渲染
     * （隐形屏模式下由 DualDisplayComposer 的合成画布填充）。
     */
    fun start(onSurfaceReady: (Surface) -> Unit): Boolean {
        val lease = socketLease
        if (stopped.get() || quiescing.get()) return false
        if (lease?.isClosed() == true) return false
        if (running.get()) return true
        return try {
            if (!openDataPort()) {
                if (!quiescing.get()) stop()
                return false
            }
            if (externalVideoSource != null) {
                beforeStartPublishForTest?.invoke()
                val published =
                    publishStartState {
                        running.set(true)
                        lastKeepAliveAt = android.os.SystemClock.uptimeMillis()
                        lastVideoWriteAtMs = healthClockMs()
                    }
                if (!published) {
                    if (lease != null) stop()
                    return false
                }
                if (abortLeasedStartIfCancelled(lease)) return false
                afterStartPublishForTest?.invoke()
                if (abortLeasedStartIfCancelled(lease)) return false
                // 两条独立的守护线程：#75 的输出停滞看门狗与 #76 的队满补要关键帧。
                startHealthMonitor()
                if (abortLeasedStartIfCancelled(lease)) return false
                overflowKeyFrameRecovery.start()
                if (abortLeasedStartIfCancelled(lease)) return false
                Thread({ drainExternalVideo() }, "video-external-drain").apply {
                    isDaemon = true
                    start()
                }
                if (abortLeasedStartIfCancelled(lease)) return false
                reportScreenSuspended(false, force = true)
                if (abortLeasedStartIfCancelled(lease)) return false
                if (!logExternalStartup(lease)) {
                    if (lease != null) stop()
                    return false
                }
                if (abortLeasedStartIfCancelled(lease)) return false
                return true
            }
            val size = canvasSize()
            val resources =
                startEncoderForTest?.invoke(size.width, size.height, targetFps)
                    ?: createStartEncoder(size.width, size.height, targetFps, logStartup = lease == null)
            beforeStartPublishForTest?.invoke()
            val published =
                publishStartState {
                    encoder = resources.codec
                    inputSurface = resources.surface
                    running.set(true)
                    lastKeepAliveAt = android.os.SystemClock.uptimeMillis()
                    lastVideoWriteAtMs = healthClockMs()
                }
            if (!published) {
                resources.release()
                if (lease != null) stop()
                return false
            }
            if (abortLeasedStartIfCancelled(lease)) return false
            afterStartPublishForTest?.invoke()
            if (abortLeasedStartIfCancelled(lease)) return false
            if (lease != null && !logEncoderStartupAfterPublish(lease, size.width, size.height, targetFps)) {
                stop()
                return false
            }
            if (abortLeasedStartIfCancelled(lease)) return false
            val surface = resources.surface ?: error("编码器未返回输入 Surface")
            if (abortLeasedStartIfCancelled(lease)) return false
            startHealthMonitor()
            if (abortLeasedStartIfCancelled(lease)) return false
            onSurfaceReady(surface)
            if (abortLeasedStartIfCancelled(lease)) return false
            Thread({ drainEncoder() }, "video-drain").apply {
                isDaemon = true
                start()
            }
            if (abortLeasedStartIfCancelled(lease)) return false
            true
        } catch (error: Exception) {
            if (lease == null || !leasedStartCancelled(lease)) {
                log("VIDEO: 启动失败 - ${error.message}")
            }
            stop()
            false
        }
    }

    private fun logExternalStartup(lease: SocketLease?): Boolean {
        val message = "VIDEO: 外部 CarWith H.264 输入已启动 ${canvasSize().width}x${canvasSize().height}@$targetFps"
        if (lease == null) {
            log(message)
            return true
        }
        val logged =
            lease.ifOpen {
                val client = socket
                if (stopped.get() || quiescing.get() || client == null || client.isClosed) {
                    false
                } else {
                    log(message)
                    true
                }
            } == true
        return logged && !leasedStartCancelled(lease)
    }

    private fun logEncoderStartupAfterPublish(
        lease: SocketLease,
        encodeWidth: Int,
        encodeHeight: Int,
        fps: Int,
    ): Boolean {
        val logged =
            lease.ifOpen {
                val client = socket
                if (stopped.get() || quiescing.get() || client == null || client.isClosed) {
                    false
                } else {
                    logEncoderStartup(encodeWidth, encodeHeight, fps)
                    true
                }
            } == true
        return logged && !leasedStartCancelled(lease)
    }

    private fun createStartEncoder(
        encodeWidth: Int,
        encodeHeight: Int,
        fps: Int,
        logStartup: Boolean,
    ): StartEncoderResources {
        val (codec, surface) = createEncoder(encodeWidth, encodeHeight, fps, logStartup = logStartup)
        return StartEncoderResources(codec, surface) {
            releaseVideoResources(null, codec, surface)
        }
    }

    private fun logEncoderStartup(
        encodeWidth: Int,
        encodeHeight: Int,
        fps: Int,
        bitrate: Int = EncoderFormatRules.bitrateFor(encodeWidth, encodeHeight, fps),
    ) {
        log("VIDEO: 启动编码器 ${encodeWidth}x$encodeHeight@$fps ${bitrate / 1_000_000}Mbps（端口已连通）")
    }

    /**
     * 建 H.264 硬编码器（Surface 输入）。本地画面源与转码共用：level 4.0 固定、
     * 被拒时回退自动选择的约束两者一致。
     */
    private fun createEncoder(
        encodeWidth: Int,
        encodeHeight: Int,
        fps: Int,
        /**
         * true = 用 KEY_MAX_FPS_TO_ENCODER 实际限帧（转码：源帧率不受控，车机声明了 maxFPS）。
         * KEY_FRAME_RATE 只是码率提示，不会丢帧。
         */
        capEncoderFps: Boolean = false,
        /**
         * true = 要求 Baseline profile（转码：与 CarWith 透传流同为 Baseline、无 CABAC）。帕萨特 2026-11-01 22:46：
         * 手机编码器默认出 High(100)+CABAC，切换后车机仍要关键帧、13 s 后关闭屏幕数据口。
         */
        baselineProfile: Boolean = false,
        logStartup: Boolean = true,
    ): Pair<MediaCodec, Surface> {
        val bitrate = EncoderFormatRules.bitrateFor(encodeWidth, encodeHeight, fps)
        if (logStartup) logEncoderStartup(encodeWidth, encodeHeight, fps, bitrate)
        if (baselineProfile) {
            log("VIDEO: 转码编码器键 ${EncoderFormatPolicy.describe(fps)}")
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        // 只读核对「实际创建的这个编码器」声明了什么：候选尺寸/帧率/profile/level 是否在能力表内。
        // 只记录、不阻断——厂商能力表常低估，据此提前失败会让原本能 configure 成功的设备黑屏；
        // 也不能按对齐取整或换 codec，那会改动已协商、并写进 VideoConfig 头部让车机建画布的尺寸。
        logEncoderCapability(codec, encodeWidth, encodeHeight, fps, baselineProfile)
        // configure / createInputSurface / start 任一失败都要释放全部已创建资源：原实现只在 start 之后
        // 由调用方收尾，此处提前失败会泄漏一个编码器实例（转码路径重试时尤为明显）；
        // Surface 同理——start 抛异常时它尚未返回给调用方，只能在这里释放。
        var surface: Surface? = null
        return releaseOnFailure(
            {
                surface?.let { runCatching { it.release() } }
                runCatching { codec.release() }
            },
        ) {
            // 逐级回退：每一级只在上一级被编码器拒绝时才尝试，且必须先 reset() 才能重新 configure。
            // 级数与「这一级撤销了什么」由 EncoderFormatPolicy.attempts 决定并有单测；
            // 转码专用键不随 level/Profile 撤销。
            val attempts =
                EncoderFormatPolicy.attempts(baselineProfile).map { attempt ->
                    format(encodeWidth, encodeHeight, fps, bitrate, capEncoderFps, baselineProfile, attempt) to
                        attempt.dropped
                }
            var lastRejection: Exception? = null
            for ((index, attempt) in attempts.withIndex()) {
                if (index > 0) runCatching { codec.reset() }
                try {
                    codec.configure(attempt.first, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    attempt.second?.let { dropped ->
                        if (dropped.startsWith("priority")) {
                            log("VIDEO: 编码器拒绝 $dropped（${lastRejection?.message}）——去掉后重试，其余参数不变")
                        } else {
                            log("VIDEO: 指定 $dropped 被编码器拒绝（${lastRejection?.message}）——回退自动选择（部分车机可能黑屏）")
                        }
                    }
                    lastRejection = null
                    break
                } catch (rejected: Exception) {
                    lastRejection = rejected
                }
            }
            // 全部候选都被拒绝：清理后原样抛出（清理已由 releaseOnFailure 统一负责）
            lastRejection?.let { throw it }
            val created = codec.createInputSurface()
            surface = created
            codec.start()
            codec to created
        }
    }

    private fun format(
        encodeWidth: Int,
        encodeHeight: Int,
        fps: Int,
        bitrate: Int,
        capEncoderFps: Boolean,
        baselineProfile: Boolean,
        attempt: EncoderFormatPolicy.Attempt,
    ): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encodeWidth, encodeHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (capEncoderFps) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            if (baselineProfile) {
                // 转码路径：禁 B 帧 + 无新帧时按帧间隔重复上一帧（单位微秒，见 EncoderFormatPolicy）。
                // 即使下面这一级撤销了 level/Profile，这两个键也必须保留。
                EncoderFormatPolicy.transcodeKeys(fps).applyTo(this)
            }
            if (attempt.withLevelAndProfile) {
                if (baselineProfile) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                }
                // 固定 H.264 level 4.0（SPS level_idc=40，真 iPhone 同款流形态）。
                // 不固定时编码器按「分辨率+帧率」自动选：默认 30fps 下 1412x654
                // 合法落入 level 3.2——奥迪 DELPHI 解码器对该 level 静默不渲染
                // （TCP 照收、会话活着、车机黑屏，2026-10-22 奥迪 0628 真机日志
                // 定谳：同机 level=40 全部成功、level=32 首例黑屏）。60fps 时编码
                // 器本来就选 4.0，此设置对它无变化。
                runCatching {
                    setInteger(
                        MediaFormat.KEY_LEVEL,
                        EncoderFormatPolicy.avcLevelFor(encodeWidth, encodeHeight),
                    )
                }
            }
            if (attempt.withOptionalRealtime) EncoderFormatPolicy.applyOptionalRealtime(this)
        }

    /**
     * 「候选 → 选中 → 依据」一行日志。能力读取失败时如实记未知，不当作不支持。
     *
     * 新增短语不匹配 `tools/logbot/rules.py` 的任何 `LogPattern`，无需三处同改；
     * 也刻意不复用 `VIDEO: 启动编码器` 等既有行，避免改变既有日志的解析口径。
     */
    private fun logEncoderCapability(
        codec: MediaCodec,
        encodeWidth: Int,
        encodeHeight: Int,
        fps: Int,
        baselineProfile: Boolean,
    ) {
        val check =
            EncoderCapabilityRules.assess(
                capability = readEncoderCapability(codec, encodeWidth, encodeHeight, fps),
                width = encodeWidth,
                height = encodeHeight,
                fps = fps,
                baselineProfile = baselineProfile,
                level4 = true,
            )
        log("VIDEO: 编码能力核对 ${check.summary}")
        if (check.problems.isNotEmpty()) {
            log("VIDEO: 编码能力核对差异 - ${check.problems.joinToString("；")}（仍按原参数 configure）")
        }
    }

    /**
     * 会话结束时的最终摘要：一次性捕获后缓存，供并发的第二次 [stop] 与迟到的监测采样复用。
     *
     * 两个竞态都必须挡在这里：① 健康线程可能已经通过循环条件、正卡在 `sampleOutputHealth()`
     * 的锁上，若不先捕获就发布 `stopped`，它会用 `stopped = true` 采样并 reset，摘要永远为空；
     * ② 透传与转码 drain 线程可能并发调用 [stop]，两个调用者各自快照时，后到的一个会读到
     * 已被 reset 的 `无停滞` 且赢下 `streamStatsLogged`。
     */
    private val healthFinalized = AtomicBoolean(false)

    @Volatile
    private var healthFinalSummary: String? = null

    /** 一次性：捕获本轮真实摘要并 reset。并发/迟到调用直接拿到同一份缓存结果。 */
    private fun finalizeOutputHealth(): String =
        synchronized(outputHealth) {
            if (healthFinalized.compareAndSet(false, true)) {
                healthKeyFramePending.set(false)
                outputHealth.summary().also {
                    healthFinalSummary = it
                    outputHealth.reset()
                }
            } else {
                healthFinalSummary ?: "无停滞"
            }
        }

    fun stop() {
        // 先捕获最终摘要，再发布 stopped：顺序反了，健康线程的迟到采样会把它 reset 掉
        val healthSummary = finalizeOutputHealth()
        stopped.set(true)
        running.set(false)
        // 先停补要线程：否则它可能在会话结束后仍向 CarWith 发命令。
        // 不 join（守护线程、请求本身可能阻塞在命令通道），断开按钮不被它拖住。
        overflowKeyFrameRecovery.stop()
        // clear() 同时清掉队列里带断流标记的帧与尚未附着的标记。
        externalQueue.clear()
        val monitor = healthThread
        healthThread = null
        monitor?.interrupt()
        // 先关 socket：解开阻塞在写入上的线程（它持有 writeLock，转码发布方持有 lifecycleLock 等它）
        val closing = socket
        socket = null
        runCatching { closing?.close() }
        val active: CarWithTranscoder?
        val codec: MediaCodec?
        val surface: Surface?
        synchronized(lifecycleLock) {
            running.set(false)
            active = transcoder
            codec = encoder
            surface = inputSurface
            transcoder = null
            encoder = null
            inputSurface = null
        }
        releaseVideoResources(active, codec, surface)
        if (externalVideoSource != null && streamStatsLogged.compareAndSet(false, true)) {
            val gate = synchronized(screenOutputGate) { screenOutputGate.summary() }
            log("VIDEO: 透传码流统计（会话结束）${streamStats.summary()}\n  ↳ 屏幕输出门控：$gate\n  ↳ 输出健康看门狗：$healthSummary")
        }
    }

    /** 不等待写锁或关闭 socket：阻塞中的写仍可由随后的 stop() 解开。 */
    fun quiesceForOrderlyStop() {
        quiescing.set(true)
        overflowKeyFrameRecovery.stop()
        externalQueue.clear()
    }

    /** 先停转码（停止往编码器 Surface 渲染），再释放编码器与其输入 Surface。 */
    private fun releaseVideoResources(
        pipeline: CarWithTranscoder?,
        codec: MediaCodec?,
        surface: Surface?,
    ) {
        if (pipeline == null && codec == null && surface == null) return
        pipeline?.let { runCatching { it.stop() } }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { surface?.release() }
        onVideoResourcesReleasedForTest?.invoke()
    }

    /**
     * 立即编码一个关键帧（车机 `/command` 的 `forceKeyFrame` 请求）。
     *
     * 车机解不出画面时会反复要 I 帧；我们本身每秒一个，但**要帧请求必须立即响应**——
     * 否则车机可能一直卡在「等下一个 I 帧」的状态，表现就是「连上了但没画面」
     * （宝马 iD9 2026-10-20 实测：会话刚起时收到一次 forceKeyFrame）。
     *
     * [fromReceiver] = false 表示我们自己补的 I 帧（如 requestUI 后），不计入要帧风暴与诊断统计。
     */
    fun requestKeyFrame(fromReceiver: Boolean = true): Boolean {
        if (quiescing.get()) return false
        if (fromReceiver && externalVideoSource != null) {
            lastReceiverRequestIdrGapMs =
                streamStats.onReceiverKeyFrameRequest(android.os.SystemClock.uptimeMillis(), transcoding = transcoder != null)
        }
        if (externalVideoSource != null && transcoder == null) {
            val storm =
                if (fromReceiver && physicalLayoutState == PhysicalLayoutState.BASELINE && !transcodeClaimed.get()) {
                    keyFrameStorm.record(android.os.SystemClock.uptimeMillis())
                } else {
                    KeyFrameStorm.Level.NONE
                }
            val sizeMismatch = TranscodePolicy.needsTranscode(sourceWidth, sourceHeight, streamWidth, streamHeight)
            if (storm == KeyFrameStorm.Level.SUSTAINED && !sizeMismatch && sustainedStormNoted.compareAndSet(false, true)) {
                log(
                    "VIDEO: 车机持续要关键帧，但 CarWith 与车机流尺寸一致——多为主屏此刻不归手机（见资源仲裁 modesChanged），" +
                        "不切换转码（帕萨特 2026-11-01：同尺寸透传在主屏归手机时可正常出画）",
                )
            }
            if (TranscodePolicy.shouldTranscode(storm, sizeMismatch) &&
                transcodeClaimed.compareAndSet(false, true)
            ) {
                // 建编码器 + EGL 最长数秒：不能占用车机事件读取线程（2026-11-01 审查），
                // 后台只起这一次；准备期间关键帧请求仍转给 CarWith
                Thread({ startTranscoding(storm) }, "video-transcode-start").apply {
                    isDaemon = true
                    start()
                }
            }
            if (transcoder == null) return externalVideoSource.requestKeyFrame()
        }
        val codec = encoder ?: return false
        return try {
            val params = android.os.Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            codec.setParameters(params)
            true
        } catch (error: Exception) {
            log("VIDEO: 请求关键帧失败 - ${error.message}")
            false
        }
    }

    /**
     * 车机把主屏还给手机（用户点 CarPlay 图标）后调用：下一个 CarWith IDR 前重发 VideoConfig，
     * 并在该 IDR 里内联 SPS/PPS。
     *
     * 帕萨特 2025 2026-11-01 23:22：开场拿回主屏能出画；用户回原车主界面（changeModes take）后再点图标，
     * 手机报回「主屏=手机」，车机既不出画也不再要关键帧。CarWith 只有首个 IDR 带 SPS/PPS，
     * 参数集只在开流时随 VideoConfig 发过一次——车机回原车界面若拆掉了解码器，之后的 IDR 无从解码。
     */
    fun reprimeOnNextKeyFrame() {
        if (externalVideoSource != null && transcoder == null) {
            reprimePending.set(true)
        } else if (transcoder != null) {
            encoderReprimePending.set(true)
        }
    }

    /**
     * 按主屏归属决定本帧是否发送。
     *
     * 暂停期间连 IDR 也不发：车机正在显示原车界面或倒车影像，任何视频帧都属于无意义流量。
     * 归还后必须等新的 IDR，因为暂停前的参考帧已经无法接续。
     */
    internal fun admitScreenFrame(
        keyFrame: Boolean,
        passthrough: Boolean,
    ): Boolean {
        // 读取失败时按“车机持有”暂停：宁可晚一帧恢复，也不要把画面继续推给正在显示
        // 原车界面/倒车影像的车机（失败方向必须保守）。
        val ownsScreen =
            try {
                phoneOwnsScreen()
            } catch (error: Exception) {
                if (screenOwnershipErrorLogged.compareAndSet(false, true)) {
                    log("VIDEO: 主屏归属读取失败，按车机持有处理（暂停发帧）- ${error.message}")
                }
                false
            }
        val decision =
            synchronized(screenOutputGate) {
                screenOutputGate.admit(ownsScreen, keyFrame, uptimeMs())
            }
        when (decision.transition) {
            ScreenOutputGate.Transition.PAUSED -> {
                // 主动暂停不是传输停滞：在同一把锁内清空看门狗基线并作废未消费的补帧请求
                invalidateHealthRequest()
                reportScreenSuspended(true)
                log("VIDEO: 主屏归车机——暂停发送全部视频帧（keepAlive 继续；归还后从新的 IDR 恢复）")
            }

            ScreenOutputGate.Transition.RESUMING -> {
                log(
                    "VIDEO: 主屏已归还——等待新的 IDR 恢复（本次暂停已跳过 ${decision.skippedThisPause} 帧）",
                )
                prepareScreenResume(passthrough)
            }

            ScreenOutputGate.Transition.RESUMED -> {
                reportScreenSuspended(false)
                log("VIDEO: 主屏输出恢复——首个 IDR 已放行（本次暂停共跳过 ${decision.skippedThisPause} 帧）")
                prepareScreenResume(passthrough)
            }

            null -> Unit
        }
        if (decision.requestKeyFrame) {
            val requested = requestKeyFrame(fromReceiver = false)
            if (decision.transition == null) {
                log(
                    "VIDEO: 等待 IDR 超时——重试关键帧请求（第 ${decision.keyFrameRequestAttempt} 次，" +
                        "结果=${if (requested) "已提交" else "未提交"}）",
                )
            }
        }
        return decision.send
    }

    private fun reportScreenSuspended(
        suspended: Boolean,
        force: Boolean = false,
    ) {
        if (!force && screenSuspendedReported.getAndSet(suspended) == suspended) return
        screenSuspendedReported.set(suspended)
        runCatching { onScreenOutputSuspended(suspended) }
    }

    /** 暂停可能持续到车机拆掉解码器，恢复时重新声明参数集。 */
    private fun prepareScreenResume(passthrough: Boolean) {
        if (passthrough) {
            reprimePending.set(true)
        } else {
            encoderReprimePending.set(true)
        }
    }

    /** 转码 / 本地编码路径恢复时重发编码器 VideoConfig。 */
    private fun resendVideoConfig(avcC: ByteArray) {
        val output = socket?.getOutputStream() ?: return
        synchronized(writeLock) {
            if (quiescing.get()) return
            // 快照：header、日志与「实际发送尺寸」回调必须用同一份尺寸（评审 P2）。
            val sent = canvasSize()
            trackedWrite {
                output.write(buildVideoConfigHeader(avcC.size, sent.width, sent.height))
                output.write(avcC)
                output.flush()
            }
            log("VIDEO: 主屏输出恢复——重发 VideoConfig avcC=${avcC.size}B ${sent.width}x${sent.height}")
            onVideoConfigSent?.invoke(sent.width, sent.height)
        }
    }

    // ---- 编码输出 → 协议封装发送 ----

    /**
     * Submit one complete Annex B access unit from CarWith.
     *
     * Returns false when the bounded queue is full; callers should drop the
     * packet rather than block CarLife's video reader.
     *
     * 容量 8（[PassthroughFrameQueue]）。队满时：
     *  - 普通帧丢弃并返回 false（调用方重置入流门控等下一个 IDR），并额外派发一次补要关键帧；
     *  - 关键帧替换已排队的旧帧后仍然入队（返回 true），因为它是唯一可用的恢复边界——
     *    不能让它被丢弃，也不能把更早的旧关键帧当成恢复点；此时恢复点已到，不再补要。
     * 丢帧后的断流标记随入队的帧一起交给推流线程，不在这里单独置位（见 [externalQueue]）。
     * 两条路径都只做内存操作，本线程（CarLife 读线程）不做任何网络调用。
     */
    fun submitExternalFrame(frame: ExternalVideoFrame): Boolean =
        if (externalVideoSource == null ||
            !running.get() ||
            quiescing.get() ||
            physicalLayoutState == PhysicalLayoutState.WAITING_FOR_BASELINE
        ) {
            false
        } else {
            val offer = externalQueue.offer(frame)
            when (offer.outcome) {
                PassthroughFrameQueue.Outcome.ACCEPTED -> true

                PassthroughFrameQueue.Outcome.REPLACED_STALE -> {
                    val replacements = queueReplacements.incrementAndGet()
                    if (replacements <= 3 || replacements % 50 == 0L) {
                        log(
                            "VIDEO: 透传队列已满（深度 ${offer.depth}/${PassthroughFrameQueue.DEFAULT_CAPACITY}），" +
                                "丢弃已排队旧帧 ${offer.evicted} 帧以换入新 IDR（旧 IDR 不再作为恢复点），" +
                                "累计 $replacements 次",
                        )
                    }
                    // 恢复点已经到达，不再补要关键帧：否则会白白消耗限流窗口，
                    // 让紧接着真正需要的那次补要（DROPPED_FULL）被压住。
                    true
                }

                PassthroughFrameQueue.Outcome.DROPPED_FULL -> {
                    // 转码路径由推流线程在下一次投喂前看到随帧携带的断流标记；透传路径的恢复
                    // 由调用方 reset 入流门控完成，标记只是随下一帧一起被丢弃。
                    val drops = streamStats.onQueueDrop()
                    if (drops <= 3 || drops % 50 == 0L) {
                        // 最近一次写入耗时用于区分「车机/链路慢」与「本机解码/编码慢」：
                        // 写得很慢却仍队满 → 数据口拥塞；写很快却排不上 → 本机管线跟不上。
                        log(
                            "VIDEO: 透传队列已满（深度 ${offer.depth}/${PassthroughFrameQueue.DEFAULT_CAPACITY}），" +
                                "丢弃 CarWith 帧（关键帧=${frame.keyFrame}，路径=${if (transcoder == null) "透传" else "转码"}，" +
                                "最近写入=${streamStats.lastWriteMillis()}ms），累计 $drops 次（随后等下一个 IDR）",
                        )
                    }
                    requestOverflowKeyFrame()
                    false
                }
            }
        }

    /** 队满后的补要关键帧：限流在 [OverflowKeyFrameRecovery] 内，真正的请求走它的后台线程。 */
    private fun requestOverflowKeyFrame() {
        overflowKeyFrameRecovery.signal()
    }

    /**
     * Align the CarPlay canvas to the SPS dimensions from CarWith.
     *
     * **只取画布短锁，绝不取 [lifecycleLock]**（PR #78 复审 P1）：转码发布在持有 lifecycleLock
     * 的情况下等 [writeLock]，而 writeLock 可能正被阻塞的车机 socket 写占用；本方法由 CarWith
     * 视频读取线程调用，若在此等 lifecycleLock，整个视频读取会被网络写入拖住。
     *
     * 「是否已转码」的判断与画布写入由 [VideoCanvasState] 在同一把短锁内完成，因此不需要
     * lifecycleLock 也能保证原子；[VideoCanvasState] 的锁从不持有其它锁、也不会阻塞在 I/O 上。
     */
    fun setVideoDimensions(
        newWidth: Int,
        newHeight: Int,
    ) {
        if (newWidth <= 0 || newHeight <= 0) return
        val alignedWidth = (newWidth / 2) * 2
        val alignedHeight = (newHeight / 2) * 2
        sourceWidth = alignedWidth
        sourceHeight = alignedHeight
        // 转码中画布固定为车机流尺寸；CarWith 尺寸变化交给解码器自适应
        if (physicalLayoutState == PhysicalLayoutState.BASELINE && canvas.applySourceSize(alignedWidth, alignedHeight)) {
            cachedVideoConfig = null
        }
    }

    internal fun resumeWithBaselineSource(): Boolean {
        if (!waitingForBaselineSource || !isRunning || quiescing.get() || transcoder != null) {
            return false
        }
        externalQueue.clear()
        sourceWidth = 0
        sourceHeight = 0
        canvas.reset(streamWidth, streamHeight)
        cachedVideoConfig = null
        configSent = false
        transcodeClaimed.set(false)
        physicalLayoutState = PhysicalLayoutState.BASELINE
        baselineReady.countDown()
        return true
    }

    /**
     * 透传 → 转码（只尝试一次）。建编码器（车机流尺寸、帧率不超 maxFPS）与转码管线，
     * 之后 CarWith 帧改喂解码器，编码输出走与本地画面源相同的发送路径。
     * 失败则保持透传。
     */
    @Synchronized
    private fun startTranscoding(
        storm: KeyFrameStorm.Level?,
        initialFrame: ExternalVideoFrame? = null,
        initialDiscontinuity: Boolean = false,
        firstFrameReason: String? = null,
        requiredSourceSize: Pair<Int, Int>? = null,
    ): Boolean {
        if (!running.get() || quiescing.get()) return false
        val fps = TranscodePolicy.cappedFps(targetFps, receiverMaxFps)
        val srcWidth = requiredSourceSize?.first ?: sourceWidth.takeIf { it > 0 } ?: streamWidth
        val srcHeight = requiredSourceSize?.second ?: sourceHeight.takeIf { it > 0 } ?: streamHeight
        val mismatchReason =
            if (TranscodePolicy.needsTranscode(sourceWidth, sourceHeight, streamWidth, streamHeight)) {
                "CarWith ${sourceWidth}x$sourceHeight 与车机流 ${streamWidth}x$streamHeight 不符，"
            } else {
                "CarWith ${sourceWidth}x$sourceHeight 与车机流尺寸一致，"
            }
        when {
            storm != null -> {
                val cadence = if (storm == KeyFrameStorm.Level.SUSTAINED) "持续" else "密集"
                log(
                    "VIDEO: $mismatchReason" + "且车机${cadence}要关键帧（透传解不出画）——切换为手机端转码 ${streamWidth}x$streamHeight@$fps" +
                        "\n  ↳ 切换前透传统计：${streamStats.summary()}",
                )
            }
            firstFrameReason != null -> {
                log("VIDEO: $mismatchReason$firstFrameReason——直接启动手机端转码 ${streamWidth}x$streamHeight@$fps")
            }
            else -> {
                log(
                    "VIDEO: 策略要求开局转码 ${srcWidth}x$srcHeight → ${streamWidth}x$streamHeight@$fps" +
                        "（Baseline，限帧 maxFPS=$receiverMaxFps）",
                )
            }
        }
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var pipeline: CarWithTranscoder? = null
        var published = false
        try {
            val created = createEncoder(streamWidth, streamHeight, fps, capEncoderFps = true, baselineProfile = true)
            codec = created.first
            surface = created.second
            pipeline =
                CarWithTranscoder(surface, streamWidth, streamHeight, srcWidth, srcHeight, log) {
                    externalVideoSource?.requestKeyFrame()
                }
            pipeline.start()
            if (requiredSourceSize != null) {
                check(pipeline.prepareDecoder(requireNotNull(initialFrame))) { "无法初始化 CarWith 解码器" }
            }
            // 初始化可能耗时数秒：期间断开的话 stop() 已收尾，资源不再发布到字段
            published =
                synchronized(lifecycleLock) {
                    if (!running.get() || quiescing.get()) return@synchronized false
                    synchronized(writeLock) {
                        // 画布与「已转码」标记一起发布：与 setVideoDimensions() 同一把锁。
                        canvas.publishEncodedCanvas(streamWidth, streamHeight)
                        configSent = false
                        cachedVideoConfig = null
                        encoder = codec
                        inputSurface = surface
                        transcoder = pipeline
                    }
                    true
                }
            if (!published) {
                log("VIDEO: 转码初始化期间会话已停止，释放转码资源")
                return false
            }
            val started = pipeline ?: return false
            if (initialFrame != null) {
                val paused = screenFeedPaused()
                if (initialDiscontinuity || paused) started.notifyDiscontinuity()
                if (!paused) started.submit(initialFrame)
            }
            Thread({ drainEncoder() }, "video-transcode-drain").apply {
                isDaemon = true
                start()
            }
            return true
        } catch (error: Exception) {
            if (requiredSourceSize != null) {
                log("VIDEO: 物理比例布局转码启动失败 - ${error.message}")
            } else {
                log("VIDEO: 转码启动失败，保持透传 - ${error.message}")
            }
            return false
        } finally {
            if (!published) releaseVideoResources(pipeline, codec, surface)
        }
    }

    private fun drainExternalVideo() {
        try {
            val client = socket ?: return
            val output = client.getOutputStream()
            val layoutResync = IdrResync()
            while (running.get() && !client.isClosed) {
                if (physicalLayoutState == PhysicalLayoutState.WAITING_FOR_BASELINE) {
                    maybeSendKeepAlive(output)
                    baselineReady.await(250, TimeUnit.MILLISECONDS)
                    continue
                }
                val entry = externalQueue.poll(250)
                // 转码中：帧改喂解码器，数据口（含 keepAlive）由编码线程独占
                val pipeline = transcoder
                if (quiescing.get()) continue
                if (pipeline != null) {
                    if (entry != null) markSourceInput()
                    // 断流标记随帧到达（入队时原子写入）：先标记，再喂这一帧。新 IDR 因此
                    // 一定会经过「等 IDR」逻辑，而不会先被当成正常帧喂进去再被迟到的标记
                    // 逼着多等一个 IDR（2026-11-16 审查）。
                    if (entry != null && entry.discontinuityBefore) pipeline.notifyDiscontinuity()
                    // 门控已确认暂停后停止喂帧：解码/编码一场倒车影像的输入是纯功耗；
                    // 跳过帧时同步通知断流，恢复后由转码管线等新 IDR 起解，避免把断层 P 帧喂给解码器。
                    if (entry != null) {
                        if (screenFeedPaused()) {
                            pipeline.notifyDiscontinuity()
                        } else {
                            pipeline.submit(entry.frame)
                        }
                    }
                    continue
                }
                if (entry == null) {
                    // 透传线程是本路径唯一的 drain：在这里消费看门狗的补帧请求
                    consumeHealthKeyFrameRequest()
                    maybeSendKeepAlive(output)
                    continue
                }
                val frame = entry.frame
                val physicalLayout = physicalLayoutState == PhysicalLayoutState.ACTIVE
                val frameSize = if (physicalLayout) frame.sps?.let(::spsDimensions) else null
                if (physicalLayout && frameSize == null) {
                    layoutResync.discontinuity()
                    maybeSendKeepAlive(output)
                    continue
                }
                val inputWidth = frameSize?.first ?: sourceWidth
                val inputHeight = frameSize?.second ?: sourceHeight
                val sizeMismatch = TranscodePolicy.needsTranscode(inputWidth, inputHeight, streamWidth, streamHeight)
                val requiresTranscode = physicalLayout && sizeMismatch
                if (requiresTranscode && !frame.keyFrame) {
                    layoutResync.discontinuity()
                    maybeSendKeepAlive(output)
                    continue
                }
                if (physicalLayout && !layoutResync.admit(frame.keyFrame)) {
                    maybeSendKeepAlive(output)
                    continue
                }
                val sourceWiderThanStream =
                    TranscodePolicy.sourceWiderThanStream(inputWidth, inputHeight, streamWidth, streamHeight)
                val mismatchStartReason =
                    if (!transcodeFromStart &&
                        TranscodePolicy.shouldTranscodeOnFirstFrame(
                            sizeMismatch = sizeMismatch,
                            sourceWiderThanStream = sourceWiderThanStream,
                            forceOnAnyMismatch = transcodeOnGeometryMismatch || requiresTranscode,
                            autoOnAspectMismatch = transcodeOnAspectMismatch,
                        )
                    ) {
                        when {
                            requiresTranscode -> "物理比例布局要求输出尺寸匹配"
                            sourceWiderThanStream && transcodeOnAspectMismatch -> "源画面明显宽于车机流"
                            else -> "已启用尺寸不符即转码"
                        }
                    } else {
                        null
                    }
                if ((transcodeFromStart || mismatchStartReason != null) &&
                    transcodeClaimed.compareAndSet(false, true)
                ) {
                    val started =
                        startTranscoding(
                            storm = null,
                            initialFrame = frame,
                            initialDiscontinuity = entry.discontinuityBefore,
                            firstFrameReason = mismatchStartReason,
                            requiredSourceSize = frameSize.takeIf { requiresTranscode },
                        )
                    if (started) {
                        markSourceInput()
                        maybeSendKeepAlive(output)
                        continue
                    }
                    if (requiresTranscode && running.get() && !quiescing.get()) {
                        physicalLayoutState = PhysicalLayoutState.WAITING_FOR_BASELINE
                        onPhysicalLayoutTranscodeFailed?.invoke()
                    }
                }
                if (requiresTranscode) {
                    maybeSendKeepAlive(output)
                    continue
                }
                var nalUnits = splitAnnexB(frame.data)
                if (nalUnits.isEmpty()) continue
                markSourceInput()
                // 透传路径不消费断流标记：它已经随这一帧取出并就此消失，不会残留到
                // 之后的转码切换（透传丢帧的恢复由调用方 reset 入流门控完成）。
                if (!admitScreenFrame(frame.keyFrame, passthrough = true)) {
                    maybeSendKeepAlive(output)
                    continue
                }
                if (frame.keyFrame) {
                    // 每个 IDR 访问单元都在切片前内联 SPS+PPS：CarWith 只有首个 IDR 自带参数集，
                    // 后续 IDR 用解析器缓存补齐（与重发 VideoConfig 使用同一份缓存）。
                    val inlined = withParameterSets(nalUnits, frame.sps, frame.pps)
                    if (reprimePending.compareAndSet(true, false)) {
                        val filled =
                            if (inlined.size > nalUnits.size) {
                                "，本 IDR 补内联 SPS/PPS（来自解析器缓存）"
                            } else {
                                "（本 IDR 已带 SPS/PPS）"
                            }
                        log("VIDEO: 主屏拿回后重发 VideoConfig$filled")
                        cachedVideoConfig = null
                    }
                    nalUnits = inlined
                }
                val sps = nalUnits.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
                val pps = nalUnits.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
                if (sps != null && pps != null) {
                    val config = buildAvcC(sps, pps)
                    if (!config.contentEquals(cachedVideoConfig) && sendVideoConfigBytes(config, output)) {
                        log(
                            "VIDEO: CarWith 参数集 ${PassthroughStreamStats.describeParameterSets(sps, pps)}" +
                                "（发出时 level 补丁为 ${config[3].toInt() and 0xFF}）",
                        )
                    }
                }
                if (!configSent) continue
                val packed = packLengthPrefixed(nalUnits)
                val writeStart = android.os.SystemClock.uptimeMillis()
                if (!sendPlainFrame(packed, frame.keyFrame, output)) continue
                val now = android.os.SystemClock.uptimeMillis()
                streamStats.onFrameSent(nalUnits, frame.keyFrame, now, packed.size, now - writeStart, externalQueue.depth)
                if (framesSent == STREAM_STATS_EARLY_FRAMES) {
                    lastStreamStatsLogAt = now
                    log("VIDEO: 透传码流统计（前 $framesSent 帧）${streamStats.summary()}")
                } else if (framesSent > STREAM_STATS_EARLY_FRAMES && now - lastStreamStatsLogAt >= STREAM_STATS_INTERVAL_MS) {
                    lastStreamStatsLogAt = now
                    log("VIDEO: 透传码流统计（第 $framesSent 帧）${streamStats.summary()}")
                }
                runCatching { onVideoFrameSent?.invoke(packed.size) }
                maybeSendKeepAlive(output)
            }
        } catch (error: Exception) {
            if (socketLease?.isClosed() != true) {
                log("VIDEO: 外部视频推流中止 - ${error.message}")
            }
        } finally {
            endNotification.afterDrain(stop = { stop() }, notify = { if (socketLease?.isClosed() != true) onEnded?.invoke() })
        }
    }

    private fun packLengthPrefixed(nalUnits: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for (nal in nalUnits) {
            val value = if (nal.isNotEmpty() && (nal[0].toInt() and 0x1F) == 7) patchSpsLevel(nal) else nal
            out.write((value.size ushr 24) and 0xFF)
            out.write((value.size ushr 16) and 0xFF)
            out.write((value.size ushr 8) and 0xFF)
            out.write(value.size and 0xFF)
            out.write(value)
        }
        return out.toByteArray()
    }

    private fun buildAvcC(
        rawSps: ByteArray,
        pps: ByteArray,
    ): ByteArray {
        val sps = patchSpsLevel(rawSps)
        return ByteArrayOutputStream(11 + sps.size + pps.size)
            .apply {
                write(1)
                write(sps[1].toInt())
                write(sps[2].toInt())
                write(sps[3].toInt())
                write(0xFF)
                write(0xE1)
                write((sps.size ushr 8) and 0xFF)
                write(sps.size and 0xFF)
                write(sps)
                write(1)
                write((pps.size ushr 8) and 0xFF)
                write(pps.size and 0xFF)
                write(pps)
            }.toByteArray()
    }

    /** 返回是否已发出（已切换转码时丢弃）。 */
    private fun sendVideoConfigBytes(
        avcC: ByteArray,
        output: java.io.OutputStream,
    ): Boolean =
        synchronized(writeLock) {
            // 已切换转码：透传线程在切换前取到的旧配置不得混进新流
            if (transcoder != null || quiescing.get()) return@synchronized false
            // 快照：header、日志与「实际发送尺寸」回调必须用同一份尺寸（评审 P2）。
            val sent = canvasSize()
            val header = buildVideoConfigHeader(avcC.size, sent.width, sent.height)
            trackedWrite {
                output.write(header)
                output.write(avcC)
                output.flush()
            }
            cachedVideoConfig = avcC
            configSent = true
            log(
                "VIDEO: ✓ CarWith VideoConfig 已发送 avcC=${avcC.size}B ${sent.width}x${sent.height}" +
                    "\n  ↳ 头部前 24 字节=" + header.take(24).joinToString(" ") { "%02x".format(it) } +
                    "\n  ↳ avcC=" + avcC.joinToString(" ") { "%02x".format(it) },
            )
            onVideoConfigSent?.invoke(sent.width, sent.height)
            true
        }

    /** 返回是否已发出（已切换转码时丢弃）。 */
    private fun sendPlainFrame(
        plain: ByteArray,
        keyFrame: Boolean,
        output: java.io.OutputStream,
    ): Boolean =
        synchronized(writeLock) {
            // 已切换转码：透传线程在切换前取到的旧格式帧不得跨配置发出
            if (transcoder != null || quiescing.get()) return@synchronized false
            val header =
                buildHeader(
                    OP_FRAME,
                    if (frameCipher is StreamFrameCipher.ChaCha) plain.size + TAG_SIZE else plain.size,
                )
            val sealed =
                when (val cipher = frameCipher) {
                    is StreamFrameCipher.ChaCha ->
                        AirPlayCrypto.chachaSeal(cipher.key, AirPlayCrypto.nonce64(frameCounter), plain, header)

                    is StreamFrameCipher.AesCtr -> {
                        val encrypted = plain.copyOf()
                        aesStream?.applyKeystream(encrypted)
                        encrypted
                    }
                }
            frameCounter++
            // 写入开始前取快照：写入期间或之后到达的源输入/编码器输出都会大于它
            val sourceSeqBeforeWrite = sourceInputSeq.get()
            val encoderSeqBeforeWrite = encoderOutputSeq.get()
            val writeStart = if (paceScreenBursts) uptimeMs() else 0L
            trackedWrite {
                output.write(header)
                if (paceScreenBursts) ScreenBurstWriter.write(output, sealed) else output.write(sealed)
                output.flush()
            }
            if (paceScreenBursts && keyFrame) {
                val elapsed = uptimeMs() - writeStart
                if (elapsed >= 60L || framesSent == 0L || framesSent % 400L == 0L) {
                    log("VIDEO: 分段传输 关键帧=${plain.size}B 写入=${elapsed}ms")
                }
            }
            markVideoWriteSucceeded(sourceSeqBeforeWrite, encoderSeqBeforeWrite)
            framesSent++
            framesSinceKeepAlive++
            bytesSinceKeepAlive += plain.size.toLong()
            if (keyFrame || framesSent <= 3 || framesSent % 150 == 0L) {
                log("VIDEO: CarWith 帧 #$framesSent ${plain.size}B${if (keyFrame) " (key)" else ""} 已发送")
            }
            true
        }

    private fun drainEncoder() {
        val codec = encoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            val client = socket ?: return
            val output = client.getOutputStream()
            while (running.get() && !client.isClosed) {
                val index =
                    try {
                        codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    } catch (error: Exception) {
                        // 编码器进错误态（如非法尺寸首帧）：必须留痕——静默 break 曾让
                        // 「零帧推流 4 秒后断开」无从排查（接收端只见 peer EOF）
                        log("VIDEO: 编码器取帧异常，停止推流 - ${error.message}")
                        break
                    }
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // 编码器这轮没有产出：让看门狗知道「有输入、无输出」可能成立
                        consumeHealthKeyFrameRequest()
                        maybeSendKeepAlive(output)
                        continue
                    }

                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        log("VIDEO: 编码器输出格式 ${runCatching { codec.outputFormat.toString() }.getOrNull()}（${codec.name}）")
                        continue
                    }

                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index) ?: continue
                        val flags = bufferInfo.flags
                        if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            sendVideoConfig(buffer, bufferInfo.size, output)
                        } else if (bufferInfo.size > 0) {
                            val keyFrame = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            // 编码器确实有产出：即使随后被主屏门控丢弃，也不是「编码器无输出」
                            markEncoderOutput()
                            val sent =
                                if (admitScreenFrame(keyFrame, passthrough = false)) {
                                    if (keyFrame && encoderReprimePending.compareAndSet(true, false)) {
                                        cachedVideoConfig?.let { resendVideoConfig(it) }
                                    }
                                    sendVideoFrame(buffer, bufferInfo.size, keyFrame, output)
                                } else {
                                    0
                                }
                            // 本地编码或 CarWith 转码写出成功后都更新诊断；被丢弃的帧不计入。
                            if (sent > 0) runCatching { onVideoFrameSent?.invoke(sent) }
                            if (sent > 0 && externalVideoSource != null) {
                                val now = android.os.SystemClock.uptimeMillis()
                                streamStats.onTranscodedFrameSent(keyFrame, now)
                                if (now - lastStreamStatsLogAt >= STREAM_STATS_INTERVAL_MS) {
                                    lastStreamStatsLogAt = now
                                    log(
                                        "VIDEO: 转码统计（已发 $framesSent 帧）${transcoder?.statsLine() ?: ""}" +
                                            "\n  ↳ ${streamStats.summary()}",
                                    )
                                }
                            }
                        }
                        codec.releaseOutputBuffer(index, false)
                        maybeSendKeepAlive(output)
                    }
                }
            }
        } catch (error: Exception) {
            // 视频数据口断开（如接收端屏幕关闭收摊会话）：只终止推流，绝不冒泡——
            // 后台线程未捕获异常会杀死整个进程（曾导致锁屏后 app 消失）
            if (socketLease?.isClosed() != true) {
                log("VIDEO: 推流中止 - ${error.message}（等待接收端恢复后重连）")
            }
        } finally {
            // 会话真实结束信号（静默降噪解除 / 状态收尾）
            endNotification.afterDrain(stop = { stop() }, notify = { if (socketLease?.isClosed() != true) onEnded?.invoke() })
        }
    }

    /**
     * 屏幕流 keepAlive 帧（catplay `ScreenTransmitSession::create_keep_alive`，1s 间隔）。
     *
     * 与 UDP keepAlive / RTSP feedback 是三条相互独立的存活信号；接收端（奥迪 3315）
     * 只看视频帧不够——缺这条时 RECORD 后约 10s 会 reset 整轮会话（2026-10-19 两轮
     * 实测）。帧是**明文**的（catplay 仅对 opcode=VideoFrame 加密），因此不消耗 ChaCha
     * 帧计数；带统计体时 opcode=5，并把 body 长度写进头部 params[14] 的后 4 字节
     * （f32 LE），与 catplay 逐字节一致。
     */
    private fun maybeSendKeepAlive(output: java.io.OutputStream) {
        synchronized(writeLock) { maybeSendKeepAliveLocked(output) }
    }

    private fun maybeSendKeepAliveLocked(output: java.io.OutputStream) {
        if (!running.get() || quiescing.get()) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastKeepAliveAt < KEEPALIVE_INTERVAL_MS) return
        val elapsedNanos = (now - lastKeepAliveAt).coerceAtLeast(1L) * 1_000_000.0
        val frames = framesSinceKeepAlive
        val bytes = bytesSinceKeepAlive
        val framesPerSecond = (frames * 1_000_000_000.0 / elapsedNanos).toInt()
        val bytesPerSecond = bytes * 1_000_000_000.0 / elapsedNanos
        framesSinceKeepAlive = 0
        bytesSinceKeepAlive = 0
        lastKeepAliveAt = now
        keepAliveCount++
        val frame = buildKeepAliveFrame(keepAliveWithStats, frames, bytesPerSecond, framesPerSecond)
        // 只登记在途写，不更新「上次成功写视频帧」：写阻塞时 keepAlive 也会卡住，
        // 若把它当成视频进度，看门狗永远判不出写阻塞
        trackedWrite {
            output.write(frame)
            output.flush()
        }
        if (keepAliveCount <= 3 || keepAliveCount % 30 == 0L) {
            log(
                "VIDEO: keepAlive #$keepAliveCount " +
                    "opcode=${if (keepAliveWithStats) OP_KEEP_ALIVE_WITH_BODY else OP_KEEP_ALIVE} " +
                    "body=${frame.size - HEADER_LEN}B fps=$framesPerSecond",
            )
        }
    }

    internal fun sendVideoConfig(
        buffer: java.nio.ByteBuffer,
        size: Int,
        output: java.io.OutputStream,
    ): Unit =
        synchronized(writeLock) {
            if (quiescing.get()) return
            val annexB = ByteArray(size)
            buffer.get(annexB)
            val nalUnits = splitAnnexB(annexB)
            val rawSps = nalUnits.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
            val pps = nalUnits.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
            if (rawSps == null || pps == null) {
                log("VIDEO: csd 缺少 SPS/PPS（${nalUnits.size} 个 NAL），跳过 config")
                return
            }
            encoderSps = rawSps
            encoderPps = pps
            val body = buildAvcC(rawSps, pps)
            // 头部必须与 catplay `ScreenFrame::config` 一致，否则部分车机（Audi/DELPHI 实测：
            // 连接与触摸都正常、车机屏全黑）会把后续加密帧按明文 NAL 解析 → 解码失败：
            //  - small_param[1] |= ScreenFlag::Encrypted(0x04)：声明「视频帧是加密的」
            //  - params[1] = (width, height) 两个 f32 LE：车机据此建立解码器画布
            //  - params[0] 归零（catplay 的 config 不带 PTS；只有 VideoFrame 才写 params[0]）
            // 旧实现三项都没写——DiPlay/WinPlay 只读 body、不校验头，所以测试台一直正常，
            // 真车（Audi 4851）却黑屏（2026-10-19 用户日志）。
            // 快照：header、日志与「实际发送尺寸」回调必须用同一份尺寸（评审 P2）。
            val sent = canvasSize()
            val header = buildVideoConfigHeader(body.size, sent.width, sent.height)
            trackedWrite {
                output.write(header)
                output.write(body)
                output.flush()
            }
            configSent = true
            log(
                "VIDEO: ✓ VideoConfig 已发送 avcC=${body.size}B（SPS ${rawSps.size}B/PPS ${pps.size}B，" +
                    "profile=${rawSps[1].toInt() and 0xFF} level=${rawSps[3].toInt() and 0xFF} " +
                    "flags=0x%02x ${sent.width}x${sent.height}）".format(header[6].toInt() and 0xFF) +
                    "\n  ↳ 头部前 24 字节=" + header.take(24).joinToString(" ") { "%02x".format(it) } +
                    "\n  ↳ 参数集 ${PassthroughStreamStats.describeParameterSets(rawSps, pps)}",
            )
            cachedVideoConfig = body
            onVideoConfigSent?.invoke(sent.width, sent.height)
        }

    /** 返回已发出的明文字节数（0 = 丢弃）。 */
    internal fun sendVideoFrame(
        buffer: java.nio.ByteBuffer,
        size: Int,
        keyFrame: Boolean,
        output: java.io.OutputStream,
    ): Int =
        synchronized(writeLock) {
            if (quiescing.get()) return 0
            if (!configSent) {
                log("VIDEO: 丢弃一帧（config 尚未发送）")
                return 0
            }
            val annexB = ByteArray(size)
            buffer.get(annexB)
            val rawUnits = splitAnnexB(annexB)
            if (rawUnits.isEmpty()) return 0
            // 编码器 csd 通常只随首个 VideoConfig 发送，后续关键帧未必内嵌参数集；
            // 每个 IDR 访问单元都补齐内联 SPS+PPS，保持与透传路径一致的随机访问点。
            val nalUnits =
                if (keyFrame) withParameterSets(rawUnits, encoderSps, encoderPps) else rawUnits

            // 关键帧内嵌的 SPS 同步打 level 补丁：车机会用帧内 SPS 更新解码器参数，
            // 只改 csd 不改帧内 SPS 的话，收到第一个关键帧就又变回低 level 了
            val packed = ByteArrayOutputStream(size)
            for (nal in nalUnits) {
                val out =
                    if (nal.isNotEmpty() && (nal[0].toInt() and 0x1F) == 7) patchSpsLevel(nal) else nal
                packed.write((out.size ushr 24) and 0xFF)
                packed.write((out.size ushr 16) and 0xFF)
                packed.write((out.size ushr 8) and 0xFF)
                packed.write(out.size and 0xFF)
                packed.write(out)
            }
            val plain = packed.toByteArray()

            // 加密方式按会话的 et 选择（catplay ScreenFrameCodec）：
            //  - ChaCha：header 作 AAD，body 长度含 16B tag；
            //  - AES-128-CTR：无 tag、不改长度，密钥流跨帧连续。
            // keepAlive/config 帧在两种模式下都不加密。头只能构造一次——ChaCha 的 AAD
            // 必须是最终发出的那 128 字节（重复构造会带不同时间戳，对端解密必然失败）。
            val header =
                buildHeader(
                    OP_FRAME,
                    if (frameCipher is StreamFrameCipher.ChaCha) plain.size + TAG_SIZE else plain.size,
                )
            val sealed =
                when (val cipher = frameCipher) {
                    is StreamFrameCipher.ChaCha ->
                        AirPlayCrypto.chachaSeal(cipher.key, AirPlayCrypto.nonce64(frameCounter), plain, header)
                    is StreamFrameCipher.AesCtr -> {
                        val encrypted = plain.copyOf()
                        aesStream?.applyKeystream(encrypted)
                        encrypted
                    }
                }
            frameCounter++
            // 写入开始前取快照：写入期间或之后到达的源输入/编码器输出都会大于它
            val sourceSeqBeforeWrite = sourceInputSeq.get()
            val encoderSeqBeforeWrite = encoderOutputSeq.get()
            val writeStart = android.os.SystemClock.uptimeMillis()
            // trackedWrite 让健康线程知道「有写在途」，据此把停滞判成写阻塞而不是编码器故障；
            // 写耗时同时喂给队满诊断（#76），两条路径共用这一个测量点。
            trackedWrite {
                output.write(header)
                output.write(sealed)
                output.flush()
            }
            streamStats.onFrameWrite(android.os.SystemClock.uptimeMillis() - writeStart)
            markVideoWriteSucceeded(sourceSeqBeforeWrite, encoderSeqBeforeWrite)
            framesSent++
            framesSinceKeepAlive++
            bytesSinceKeepAlive += plain.size.toLong()
            if (keyFrame || framesSent <= 3 || framesSent % 150 == 0L) {
                log("VIDEO: 帧 #$framesSent ${plain.size}B${if (keyFrame) " (key)" else ""} 已发送")
            }
            plain.size
        }

    /** 128 字节消息头：u32LE body 长度、opcode、NTP 32.32 LE 时间戳，其余为零。 */
    private fun buildHeader(
        opcode: Int,
        bodyLength: Int,
    ): ByteArray {
        val header = ByteArray(HEADER_LEN)
        header[0] = (bodyLength and 0xFF).toByte()
        header[1] = ((bodyLength ushr 8) and 0xFF).toByte()
        header[2] = ((bodyLength ushr 16) and 0xFF).toByte()
        header[3] = ((bodyLength ushr 24) and 0xFF).toByte()
        header[4] = opcode.toByte()
        writeFrameTimestamp(header, frameTimestampAllocator.nextNanos())
        return header
    }

    private fun writeMessage(
        opcode: Int,
        body: ByteArray,
        declaredLength: Int,
        output: java.io.OutputStream,
    ) {
        output.write(buildHeader(opcode, declaredLength))
        output.write(body)
        output.flush()
    }

    /** 按 00 00 00 01 / 00 00 01 起始码切分 AnnexB 码流为 NAL 列表。 */
    private fun splitAnnexB(bytes: ByteArray): List<ByteArray> = AnnexB.split(bytes)

    companion object {
        /** IDR 缺 SPS 或 PPS 时用缓存补在最前（AUD 之后）；缓存缺一个就原样返回。 */
        internal fun withParameterSets(
            nalUnits: List<ByteArray>,
            sps: ByteArray?,
            pps: ByteArray?,
        ): List<ByteArray> {
            fun has(type: Int) = nalUnits.any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == type }
            if (has(7) && has(8)) return nalUnits
            if (sps == null || pps == null) return nalUnits
            val lead = nalUnits.takeWhile { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 9 }
            val rest =
                nalUnits.drop(lead.size).filterNot { it.isNotEmpty() && (it[0].toInt() and 0x1F).let { t -> t == 7 || t == 8 } }
            return lead + listOf(sps, pps) + rest
        }

        private const val HEADER_LEN = 128
        private const val OP_FRAME = 0
        private const val OP_CONFIG = 1
        private const val OP_KEEP_ALIVE = 2
        private const val OP_KEEP_ALIVE_WITH_BODY = 5
        private const val TAG_SIZE = 16

        /** 透传前这么多帧后先记一次码流统计（会话可能在车机无画面时被用户中途停掉）。 */
        private const val STREAM_STATS_EARLY_FRAMES = 300L

        /** 之后每隔这么久再记一次（用户可能随时停止或熄火，结束时的汇总不一定写得出来）。 */
        private const val STREAM_STATS_INTERVAL_MS = 30_000L

        /**
         * 头部位标志（catplay `ScreenFlag`）：写进 `small_param[1]`（头部偏移 6）。
         * `Encrypted = 1<<2`：视频帧是 ChaCha 密封的；VideoConfig 里必须声明，
         * 否则车机按明文 NAL 解析 → 解码失败黑屏（会话与触摸仍正常）。
         */
        private const val SCREEN_FLAG_ENCRYPTED = 0x04

        /** VideoConfig 头部 `params[1]` 的偏移：8 + 1×8，两个 f32 LE = 宽、高。 */
        private const val CONFIG_WIDTH_HEIGHT_OFFSET = 16

        /** 屏幕流 keepAlive 间隔（catplay `DEFAULT_KEEP_ALIVE` = 1s）。 */
        private const val KEEPALIVE_INTERVAL_MS = 1_000L

        /** 健康监测采样间隔：够密以在 5 s 阈值附近判定，又足够便宜（只读几个 volatile）。 */
        private const val HEALTH_SAMPLE_INTERVAL_MS = 100L

        /**
         * 帧头偏移 8..16 写入 NTP 32.32 LE 时间戳。
         *
         * [ntpNanos] 必须与 [TimingServer] 计时应答同一时钟域（[TimingServer.ntpNanosNow]）：
         * 接收端用计时协议换算出的偏移来解释这个时间戳，时钟域不一致时帧会被当成约 126 年前的数据。
         */
        internal fun writeFrameTimestamp(
            header: ByteArray,
            ntpNanos: Long,
        ) {
            val seconds = ntpNanos / 1_000_000_000L
            val fraction = ((ntpNanos % 1_000_000_000L) shl 32) / 1_000_000_000L
            val ntp = (seconds shl 32) or fraction
            for (index in 0 until 8) {
                header[8 + index] = ((ntp ushr (8 * index)) and 0xFF).toByte()
            }
        }

        /**
         * 构造屏幕流 keepAlive 帧（明文头 + 可选 bplist 统计体）。
         *
         * 拆成纯函数是为了单测：帧格式一旦写错（opcode/body 长度字段/统计体键名），
         * 接收端会静默忽略而不报错——现象仍是 10 秒后被拆链，排查成本极高。
         */
        internal fun buildKeepAliveFrame(
            withStats: Boolean,
            frames: Int,
            bytesPerSecond: Double,
            framesPerSecond: Int,
        ): ByteArray {
            val body =
                if (withStats) {
                    // 字段名对照 catplay ScreenSenderStats（serde camelCase）
                    BinaryPlist.encode(
                        linkedMapOf(
                            "txUsageAvg" to bytesPerSecond,
                            "encoderCurrentFPS" to framesPerSecond.toLong(),
                            "sentFramesAvg" to frames.toLong(),
                            "queuedFramesAvg" to 0L,
                            "lossAvg" to 0.0,
                        ),
                    )
                } else {
                    ByteArray(0)
                }
            val header = ByteArray(HEADER_LEN)
            // 头部布局：u32LE body 长度、u8 opcode、3 字节小参数、15 × 8 字节参数
            header[0] = (body.size and 0xFF).toByte()
            header[1] = ((body.size ushr 8) and 0xFF).toByte()
            header[2] = ((body.size ushr 16) and 0xFF).toByte()
            header[3] = ((body.size ushr 24) and 0xFF).toByte()
            header[4] = (if (body.isEmpty()) OP_KEEP_ALIVE else OP_KEEP_ALIVE_WITH_BODY).toByte()
            if (body.isNotEmpty()) {
                // params[14]（偏移 8+14*8=120）：前 4 字节 0.0f，后 4 字节 body 长度 f32 LE
                writeLittleEndianFloat(header, 120, 0f)
                writeLittleEndianFloat(header, 124, body.size.toFloat())
            }
            return if (body.isEmpty()) header else header + body
        }

        /**
         * VideoConfig 帧头（catplay `ScreenFrame::config` 逐字节对齐）：
         *  - `small_param[1]`（偏移 6）置 Encrypted(0x04) —— 声明后续视频帧是密封的
         *  - `params[1]`（偏移 16）= 宽、高两个 f32 LE —— 车机据此建解码器画布
         *  - `params[0]`（偏移 8..16）保持 0 —— config 不带 PTS
         *
         * 拆成纯函数是为了单测：真车（Audi 4851）缺这两项时**会话不断、触摸正常、屏全黑**，
         * 日志里看不出任何错误，极难排查。
         */
        internal fun buildVideoConfigHeader(
            bodySize: Int,
            width: Int,
            height: Int,
        ): ByteArray {
            val header = ByteArray(HEADER_LEN)
            header[0] = (bodySize and 0xFF).toByte()
            header[1] = ((bodySize ushr 8) and 0xFF).toByte()
            header[2] = ((bodySize ushr 16) and 0xFF).toByte()
            header[3] = ((bodySize ushr 24) and 0xFF).toByte()
            header[4] = OP_CONFIG.toByte()
            header[6] = SCREEN_FLAG_ENCRYPTED.toByte()
            for (index in 0 until 4) {
                val widthBits = width.toFloat().toRawBits()
                header[CONFIG_WIDTH_HEIGHT_OFFSET + index] = ((widthBits ushr (8 * index)) and 0xFF).toByte()
                val heightBits = height.toFloat().toRawBits()
                header[CONFIG_WIDTH_HEIGHT_OFFSET + 4 + index] = ((heightBits ushr (8 * index)) and 0xFF).toByte()
            }
            return header
        }

        private fun writeLittleEndianFloat(
            target: ByteArray,
            offset: Int,
            value: Float,
        ) {
            val bits = value.toRawBits()
            for (index in 0 until 4) {
                target[offset + index] = ((bits ushr (8 * index)) and 0xFF).toByte()
            }
        }
    }
}

/** H.264 level_idc 目标值：4.0（0x28）。真 iPhone 同款流形态。 */
private const val TARGET_LEVEL_IDC = 40

/**
 * 把 SPS 的 level_idc 补丁到 4.0（3.1→4.0 是放宽约束，安全）。
 *
 * 为什么不改用 MediaFormat.KEY_LEVEL：实测（MagicOS/Android 17）编码器**静默忽略**
 * 该键——不抛异常、SPS 里仍是 3.1。只能后处理。
 *
 * 为什么安全：① level_idc 在 SPS 的固定偏移（nal[3]），单字节改值不改长度；
 * ② 3.1→4.0 只放宽 maxMBPS/maxFS/maxBR 上限，解码器按 4.0 分配的资源对 3.1 编码
 * 的流只多不少；③ 0x28 非零且不会引入 emulation prevention 序列（00 00 0x）。
 * 若 SPS 本来就 ≥4.0（如 60fps 时自动选 4.2），保持原值不降级。
 *
 * 动机：奥迪 DELPHI 解码器对 level 3.1/3.2 的流静默不渲染（TCP 照收、会话正常、
 * 车机黑屏；2026-10-22 奥迪 0628 真机日志：同机 level=40 全部成功、level=32 首例黑屏）。
 */
internal fun patchSpsLevel(sps: ByteArray): ByteArray {
    if (sps.size < 4) return sps
    val current = sps[3].toInt() and 0xFF
    if (current >= TARGET_LEVEL_IDC) return sps
    val patched = sps.copyOf()
    patched[3] = TARGET_LEVEL_IDC.toByte()
    return patched
}
