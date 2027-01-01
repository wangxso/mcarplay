package com.mcarplay.app.audio

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 外部 PCM 帧来源（CarWith 原生音频）：不阻塞地把输入队列拼成整帧，并负责断流/恢复时的
 * 半帧处理。生产实现是 [ExternalPcmQueueSource]；确定性测试可替换为按虚拟时钟供帧的
 * 实现，驱动与 [ExternalAudioPacerRunner] 相同的步进流程。
 */
internal interface ExternalPcmFrameSource {
    /** 不阻塞地拼满 [frame]；返回 true 表示已有完整真实 PCM 帧。 */
    fun assemble(frame: ByteArray): Boolean

    /** 一个真实帧已交给发送端：帧缓冲占用清零（等价原 `externalPending = 0`）。 */
    fun onRealFrameSent()

    /** 进入补静音首帧：丢弃断流前不足一帧的残余 PCM，避免旧尾音拼入恢复帧。 */
    fun onGapStarted()

    /** 最多等 [nanos]（上限 [ExternalAudioPacer.IDLE_WAIT_NANOS]）等下一块 PCM。 */
    fun await(nanos: Long)
}

/**
 * 生产外部 PCM 来源：有界队列（容量 [CAPACITY]）+ 拼帧/残留状态。
 *
 * 队列满时丢弃最旧一块再放入新块（保留最新音频），不无界增长。`assemble` 与残留状态
 * 只在外部发送线程访问；`submit` 可从 CarLife 桥线程并发调用；`clearQueued` 在 stop 时调用。
 */
internal class ExternalPcmQueueSource(
    capacity: Int = CAPACITY,
) : ExternalPcmFrameSource {
    private val queue = LinkedBlockingQueue<ByteArray>(capacity)

    /** 当前帧已填字节数。 */
    private var pending = 0

    /** 上一块没用完的 PCM。 */
    private var carry: ByteArray? = null
    private var carryOffset = 0

    fun submit(pcm: ByteArray) {
        if (!queue.offer(pcm)) {
            queue.poll()
            queue.offer(pcm)
        }
    }

    /** 新外部流开始时清空拼帧进度（队列语义与旧实现一致）。 */
    fun resetFraming() {
        pending = 0
        carry = null
        carryOffset = 0
    }

    fun clearQueued() {
        queue.clear()
    }

    internal fun queuedChunks(): Int = queue.size

    override fun assemble(frame: ByteArray): Boolean {
        while (pending < frame.size) {
            val source = carry ?: queue.poll() ?: return false
            val size = minOf(frame.size - pending, source.size - carryOffset)
            source.copyInto(frame, pending, carryOffset, carryOffset + size)
            pending += size
            carryOffset += size
            if (carryOffset == source.size) {
                carry = null
                carryOffset = 0
            } else {
                carry = source
            }
        }
        return true
    }

    override fun onRealFrameSent() {
        pending = 0
    }

    override fun onGapStarted() {
        pending = 0
        carry = null
        carryOffset = 0
    }

    override fun await(nanos: Long) {
        if (carry != null) return
        val wait = nanos.coerceIn(1L, ExternalAudioPacer.IDLE_WAIT_NANOS)
        carry = queue.poll(wait, TimeUnit.NANOSECONDS) ?: return
        carryOffset = 0
    }

    companion object {
        /** 与旧实现相同的队列上限（约 64 × ~40ms 输入块）。 */
        const val CAPACITY = 64
    }
}

/**
 * 外部 PCM 发送循环的确定性步进器：把原 `runExternalLoop` 里的节拍（
 * [ExternalAudioPacer]）、静音边界淡入淡出（[PcmSilenceFader]）、断流补静音日志和
 * 连续性观测（[AudioContinuityReporter]）留在同一处，发送本身由调用方回调完成。
 *
 * 发送策略不变：`Send` 发真实帧、`Fill` 发静音帧、`Skip` 只前进 seq/ts、`Wait` 由调用方
 * 睡眠/等待 PCM。时钟由构造参数注入，[sendFrame] 可替换，确定性测试无需真实计时器或
 * 网络。仅在真实帧/静音帧**本地发送成功**后才上报 source 事件；补静音属于本地输入填充
 * （`lossDomain=SOURCE_INPUT`，`remotePacketLoss=false`），不是远端断包。
 */
internal class ExternalAudioPacerRunner(
    private val sampleRate: Int,
    samplesPerFrame: Int,
    private val frameBytes: Int,
    startupDelayNanos: Long,
    private val silenceFadeMs: Int,
    private val observations: AudioContinuityReporter?,
    private val epoch: Long,
    private val clock: () -> Long = { System.nanoTime() },
    private val sendFrame: (pcm: ByteArray, real: Boolean) -> Boolean,
    private val log: (String) -> Unit = {},
) {
    sealed interface Step {
        data class Wait(
            val nanos: Long,
            val frameReady: Boolean,
        ) : Step

        data class Send(
            val sent: Boolean,
            val resumedAfterGap: Boolean,
            val gapFrames: Long,
        ) : Step

        data class Fill(
            val sent: Boolean,
        ) : Step

        data class Skip(
            val frames: Long,
        ) : Step
    }

    private val frameSamples = samplesPerFrame.toLong()
    private val frame = ByteArray(frameBytes)
    private val silence = ByteArray(frameBytes)
    private val pacer = ExternalAudioPacer(samplesPerFrame, sampleRate, startupDelayNanos = startupDelayNanos)
    private val fader = PcmSilenceFader(sampleRate, AudioSender.CHANNELS, silenceFadeMs)

    private var gapFrames = 0L

    var gapCount = 0L
        private set

    var clippedSamples = 0L
        private set

    val slots: Long get() = pacer.slots

    val filledFrames: Long get() = pacer.filledFrames

    val skippedFrames: Long get() = pacer.skippedFrames

    val sourceFrames: Long get() = pacer.slots - pacer.filledFrames - pacer.skippedFrames

    val fadeInCount: Long get() = fader.fadeInCount

    val fadeOutCount: Long get() = fader.fadeOutCount

    val maxBoundaryJump: Int get() = fader.maxBoundaryJump

    fun statsSuffix(): String =
        "，削波样本=$clippedSamples，补静音段数=$gapCount，" +
            "淡入=$fadeInCount 淡出=$fadeOutCount，" +
            "静音边界最大跳变=$maxBoundaryJump"

    /**
     * 执行一次节拍决策并完成对应的本地处理/发送。调用方在 `Wait` 时按 `frameReady`
     * 选择睡眠或等待 PCM；`Send`/`Fill` 返回 `sent=false` 时链路已断，应退出循环。
     */
    fun step(source: ExternalPcmFrameSource): Step {
        val ready = source.assemble(frame)
        val nowNanos = clock()
        return when (val next = pacer.next(nowNanos, ready)) {
            is ExternalAudioPacer.Step.Wait -> Step.Wait(next.nanos, ready)
            ExternalAudioPacer.Step.Send -> sendReal(source, nowNanos)
            ExternalAudioPacer.Step.Fill -> sendSilence(source, nowNanos)
            is ExternalAudioPacer.Step.Skip -> Step.Skip(next.frames)
        }
    }

    private fun sendReal(
        source: ExternalPcmFrameSource,
        nowNanos: Long,
    ): Step.Send {
        val gapFrameCount = gapFrames
        val resumedAfterGap = gapFrameCount > 0
        if (resumedAfterGap) {
            gapCount++
            gapFrames = 0
        }
        source.onRealFrameSent()
        clippedSamples += PcmSilenceFader.countClippedSamples(frame)
        fader.processReal(frame)
        // 保持既有日志文本与频率：前 5 次及每 50 次一次；先于发送，与旧顺序一致。
        if (resumedAfterGap && (gapCount <= 5 || gapCount % 50 == 0L)) {
            log(
                "AUDIO: 外部 PCM 断流约 ${gapFrameCount * frameSamples * 1000 / sampleRate}ms，" +
                    "已补 $gapFrameCount 帧静音保持时间轴连续（第 $gapCount 次）${statsSuffix()}",
            )
        }
        val sent = sendFrame(frame, true)
        if (sent) observations?.onRealSourceFrame(epoch, nowNanos)
        return Step.Send(sent = sent, resumedAfterGap = resumedAfterGap, gapFrames = gapFrameCount)
    }

    private fun sendSilence(
        source: ExternalPcmFrameSource,
        nowNanos: Long,
    ): Step.Fill {
        if (gapFrames == 0L) source.onGapStarted()
        gapFrames++
        fader.processSilence(silence)
        val sent = sendFrame(silence, false)
        if (sent) observations?.onPaddingFrame(epoch, nowNanos)
        return Step.Fill(sent = sent)
    }
}
