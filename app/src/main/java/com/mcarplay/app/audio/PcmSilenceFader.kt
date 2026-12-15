package com.mcarplay.app.audio

import kotlin.math.roundToInt

/**
 * 真实 PCM 与补静音之间的短淡入/淡出（默认 5ms，按采样率自适应）。
 *
 * 外部 PCM 断流时 [ExternalAudioPacer] 会补全零静音帧保持时间轴连续，但如果真实波形
 * 直接硬切到 0、恢复时又从 0 硬切回真实波形，边界的不连续会产生 click/pop。
 *
 * 处理原则：
 *  - 只在 real→silence 与 silence→real 的边界改写样本；连续真实音频逐字节保持原样。
 *  - 淡出写入**第一帧静音的开头**：从最后真实样本线性降到 0，因此 Timeline 长度不变，
 *    也无需提前一帧缓存真实音频。首样本等于最后真实样本，边界跳变为 0。
 *  - 淡入写入**恢复后第一帧真实音频的开头**：从 0 线性升到原样本，首样本为 0，
 *    与静音末尾无缝衔接；淡入结束后样本与原始输入一致。
 *  - 所有样本为 s16 LE、多声道交错；淡入/淡出长度按帧（每声道样本数）计算。
 *
 * 仅在外部 PCM 发送线程单线程调用。
 */
internal class PcmSilenceFader(
    sampleRate: Int,
    private val channels: Int = AudioSender.CHANNELS,
    fadeMs: Int = DEFAULT_FADE_MS,
) {
    companion object {
        /** 默认边界淡化时长（毫秒）：48kHz 下 240 个采样帧（每声道）。 */
        const val DEFAULT_FADE_MS = 5

        private const val BYTES_PER_SAMPLE = 2
        private const val SHORT_MIN = Short.MIN_VALUE.toInt()
        private const val SHORT_MAX = Short.MAX_VALUE.toInt()

        /**
         * 统计 PCM 中达到削波上限的样本数（单声道逐个计数）：
         * `>= +32767` 或 `<= -32767`（包含 -32768）。
         */
        fun countClippedSamples(
            pcm: ByteArray,
            length: Int = pcm.size,
        ): Int {
            var clipped = 0
            var offset = 0
            while (offset + 1 < length) {
                val value = readSample(pcm, offset)
                if (value >= Short.MAX_VALUE || value <= -Short.MAX_VALUE) clipped++
                offset += BYTES_PER_SAMPLE
            }
            return clipped
        }

        private fun readSample(
            pcm: ByteArray,
            offset: Int,
        ): Int = (((pcm[offset + 1].toInt() and 0xFF) shl 8) or (pcm[offset].toInt() and 0xFF)).toShort().toInt()

        private fun writeSample(
            pcm: ByteArray,
            offset: Int,
            value: Int,
        ) {
            val clamped = value.coerceIn(SHORT_MIN, SHORT_MAX)
            pcm[offset] = (clamped and 0xFF).toByte()
            pcm[offset + 1] = ((clamped shr 8) and 0xFF).toByte()
        }
    }

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(channels > 0) { "channels must be positive" }
        require(fadeMs >= 0) { "fadeMs must not be negative" }
    }

    /** 每个声道的淡入/淡出采样帧数（48000Hz × 5ms = 240）。 */
    val fadeFrames: Int = (sampleRate.toLong() * fadeMs / 1_000L).toInt()

    /** 实际发生过的淡入次数（silence→real）。 */
    var fadeInCount: Long = 0L
        private set

    /** 实际发生过的淡出次数（real→silence）。 */
    var fadeOutCount: Long = 0L
        private set

    /**
     * 静音边界两侧实际输出的最大样本跳变（跨声道取最大绝对值差）。
     * 启用淡化后正常为 0；关闭淡化（fadeMs=0）时等于硬切幅度，可用于诊断/回归。
     */
    var maxBoundaryJump: Int = 0
        private set

    private val frameBytes = channels * BYTES_PER_SAMPLE
    private val lastOutput = IntArray(channels)
    private val fadeOutSource = IntArray(channels)
    private var haveReal = false
    private var silence = false
    private var fadeInActive = false
    private var fadeInPosition = 0
    private var fadeOutActive = false
    private var fadeOutPosition = 0

    /** 处理一帧真实 PCM（原地淡入；连续真实流不改动任何字节）。 */
    fun processReal(
        pcm: ByteArray,
        length: Int = pcm.size,
    ) {
        require(length % frameBytes == 0) { "Incomplete PCM frame" }
        if (length == 0) return
        val previous = if (silence) lastOutput.copyOf() else null
        if (silence) {
            silence = false
            fadeOutActive = false
            fadeOutPosition = 0
            if (fadeFrames > 0) {
                fadeInCount++
                fadeInActive = true
                fadeInPosition = 0
            }
        }
        val frames = length / frameBytes
        for (frame in 0 until frames) {
            val fading = fadeInActive && fadeInPosition < fadeFrames
            if (!fading) continue
            val gain = fadeInGain(fadeInPosition)
            val base = frame * frameBytes
            for (channel in 0 until channels) {
                val offset = base + channel * BYTES_PER_SAMPLE
                val original = readSample(pcm, offset)
                writeSample(pcm, offset, (original * gain).roundToInt())
            }
            fadeInPosition++
            if (fadeInPosition >= fadeFrames) fadeInActive = false
        }
        previous?.let { recordBoundaryJump(it, pcm, 0) }
        captureLastOutput(pcm, length)
        haveReal = true
    }

    /**
     * 生成一帧静音（全零）；若刚从真实音频转入静音，则在帧开头写入淡出斜坡。
     */
    fun processSilence(
        pcm: ByteArray,
        length: Int = pcm.size,
    ) {
        require(length % frameBytes == 0) { "Incomplete PCM frame" }
        if (length == 0) return
        val previous = if (!silence && haveReal) lastOutput.copyOf() else null
        if (!silence && haveReal) {
            silence = true
            if (fadeFrames > 0) {
                fadeOutCount++
                lastOutput.copyInto(fadeOutSource)
                fadeOutActive = true
                fadeOutPosition = 0
            }
        }
        val frames = length / frameBytes
        for (frame in 0 until frames) {
            val fading = fadeOutActive && fadeOutPosition < fadeFrames
            val gain = if (fading) fadeOutGain(fadeOutPosition) else 0.0
            val base = frame * frameBytes
            for (channel in 0 until channels) {
                val offset = base + channel * BYTES_PER_SAMPLE
                val value = if (fading) (fadeOutSource[channel] * gain).roundToInt() else 0
                writeSample(pcm, offset, value)
            }
            if (fading) {
                fadeOutPosition++
                if (fadeOutPosition >= fadeFrames) fadeOutActive = false
            }
        }
        previous?.let { recordBoundaryJump(it, pcm, 0) }
        captureLastOutput(pcm, length)
    }

    private fun fadeInGain(position: Int): Double = if (fadeFrames <= 1) 0.0 else position.toDouble() / (fadeFrames - 1)

    private fun fadeOutGain(position: Int): Double = if (fadeFrames <= 1) 0.0 else (fadeFrames - 1 - position).toDouble() / (fadeFrames - 1)

    private fun recordBoundaryJump(
        previous: IntArray,
        pcm: ByteArray,
        frameOffset: Int,
    ) {
        for (channel in 0 until channels) {
            val value = readSample(pcm, frameOffset + channel * BYTES_PER_SAMPLE)
            val jump = kotlin.math.abs(value - previous[channel])
            if (jump > maxBoundaryJump) maxBoundaryJump = jump
        }
    }

    private fun captureLastOutput(
        pcm: ByteArray,
        length: Int,
    ) {
        val lastFrameOffset = length - frameBytes
        for (channel in 0 until channels) {
            lastOutput[channel] = readSample(pcm, lastFrameOffset + channel * BYTES_PER_SAMPLE)
        }
    }
}
