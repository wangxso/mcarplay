package com.mcarplay.app.media

/** 投影源音频通道；只保留 CarWith 当前接入的三条媒体通道。 */
enum class SourceAudioChannel { MEDIA, TTS, VOICE }

/**
 * 与具体协议解耦的源音频事件（S1，Issue #205）。
 *
 * 字段语义与现有 CarLife 解析结果一致：PCM 为小端 16-bit 交错采样，[Pcm.sampleRate] /
 * [Pcm.channels] 随包携带，便于音频桥按通道重采样与导航/提示混音。
 */
sealed class SourceAudioEvent {
    abstract val channel: SourceAudioChannel

    data class Format(
        override val channel: SourceAudioChannel,
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
    ) : SourceAudioEvent()

    data class Pcm(
        override val channel: SourceAudioChannel,
        val littleEndian: ByteArray,
        val sampleRate: Int,
        val channels: Int,
    ) : SourceAudioEvent()

    data class Ended(
        override val channel: SourceAudioChannel,
        val kind: Int,
    ) : SourceAudioEvent()
}
