package com.mcarplay.app.replay

import com.mcarplay.app.media.ProjectionOutput
import com.mcarplay.app.media.ProjectionSource
import com.mcarplay.app.media.SourceAudioChannel
import com.mcarplay.app.media.SourceAudioEvent
import com.mcarplay.app.video.ExternalVideoFrame
import com.mcarplay.app.video.ExternalVideoSource
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/**
 * TI-6: Deterministic simulated CarWith media source (pure JVM, no Android runtime needed).
 *
 * Emits repeatable H.264 Annex-B video access units (SPS/PPS/IDR followed by P-frames),
 * 48 kHz 16-bit stereo PCM audio payloads (960 samples = 20 ms = 3840 bytes), and scripted
 * touch events for end-to-end virtual receiver regression tests.
 *
 * S1（Issue #205）：与真实 CarWith 源一样实现 [ProjectionSource]，只通过 [ProjectionOutput]
 * 输出视频/音频/结束事件，并接受反向要帧、触控和日夜模式。
 */
class SimulatedCarWithMediaSource(
    val width: Int = 1280,
    val height: Int = 720,
) : ProjectionSource,
    ExternalVideoSource {
    data class TouchEvent(
        val action: Int,
        val x: Float,
        val y: Float,
        val timestampMs: Long,
    )

    private val output = AtomicReference<ProjectionOutput?>()

    var videoFramesEmitted: Int = 0
        private set
    var audioFramesEmitted: Int = 0
        private set
    var keyFrameRequests: Int = 0
        private set
    val touchEventsRecorded = ArrayList<TouchEvent>()
    val nightModesRecorded = ArrayList<Boolean>()
    val hardKeysRecorded = ArrayList<Int>()

    override val displayWidth: Int get() = width

    override val displayHeight: Int get() = height

    override val isVideoRunning: Boolean get() = output.get() != null

    override fun attach(output: ProjectionOutput): Boolean = this.output.compareAndSet(null, output) || this.output.get() === output

    override fun detach() {
        output.set(null)
    }

    override fun requestKeyFrame(): Boolean {
        keyFrameRequests++
        return isVideoRunning
    }

    override fun sendTouch(
        x: Int,
        y: Int,
        down: Boolean,
    ): Boolean {
        emitTouch(
            TouchEvent(
                action = if (down) ACTION_DOWN else ACTION_UP,
                x = x.toFloat(),
                y = y.toFloat(),
                timestampMs = System.nanoTime() / 1_000_000L,
            ),
        )
        return isVideoRunning
    }

    override fun sendHardKey(keyCode: Int): Boolean {
        hardKeysRecorded += keyCode
        return isVideoRunning
    }

    override fun setNightMode(night: Boolean): Boolean {
        nightModesRecorded += night
        return isVideoRunning
    }

    fun nextVideoAccessUnit(): ByteArray {
        val index = videoFramesEmitted++
        return if (index == 0) {
            ANNEX_B_SPS + ANNEX_B_PPS + ANNEX_B_IDR
        } else {
            ANNEX_B_P_FRAME + byteArrayOf((index and 0xFF).toByte())
        }
    }

    fun nextAudioPcmFrame(): ByteArray {
        val index = audioFramesEmitted++
        // 48 kHz, 16-bit stereo, 20 ms = 960 frames * 4 bytes = 3840 bytes
        val out = ByteArray(PCM_20MS_BYTES)
        val marker = (index and 0x7F).toByte()
        var i = 0
        while (i < out.size) {
            out[i] = marker
            out[i + 1] = 0x01
            out[i + 2] = marker
            out[i + 3] = 0x01
            i += 4
        }
        return out
    }

    /** 通过统一契约发送下一帧 H.264 访问单元；首个访问单元为 IDR。 */
    fun emitNextVideoFrame(): Boolean {
        val sink = output.get() ?: return false
        val index = videoFramesEmitted
        val accessUnit = nextVideoAccessUnit()
        sink.onVideoFrame(
            ExternalVideoFrame(
                data = accessUnit,
                keyFrame = index == 0,
                timestampUs = index * FRAME_INTERVAL_US,
                sps = RAW_SPS,
                pps = RAW_PPS,
            ),
        )
        return true
    }

    /** 通过统一契约发送 20 ms 媒体 PCM；后续由既有音频桥重采样与混音。 */
    fun emitNextAudioFrame(): Boolean {
        val sink = output.get() ?: return false
        val pcm = nextAudioPcmFrame()
        sink.onAudioEvent(
            SourceAudioEvent.Pcm(
                channel = SourceAudioChannel.MEDIA,
                littleEndian = pcm,
                sampleRate = SAMPLE_RATE,
                channels = CHANNELS,
            ),
        )
        return true
    }

    fun emitEnded(reason: String): Boolean {
        val sink = output.get() ?: return false
        sink.onEnded(reason)
        return true
    }

    fun emitReturnToCar(): Boolean {
        val sink = output.get() ?: return false
        sink.onReturnToCar()
        return true
    }

    fun emitTouch(event: TouchEvent) {
        touchEventsRecorded += event
    }

    fun reset() {
        videoFramesEmitted = 0
        audioFramesEmitted = 0
        keyFrameRequests = 0
        touchEventsRecorded.clear()
        nightModesRecorded.clear()
        hardKeysRecorded.clear()
    }

    /** Streams [count] deterministic H.264 access units over TCP to [host]:[port] (e.g. screenDataPort). */
    fun streamVideoFramesTo(
        host: String,
        port: Int,
        count: Int,
    ): Int {
        var totalBytes = 0
        Socket(host, port).use { socket ->
            val out = socket.getOutputStream()
            repeat(count) {
                val au = nextVideoAccessUnit()
                out.write(au)
                totalBytes += au.size
            }
            out.flush()
        }
        return totalBytes
    }

    companion object {
        const val PCM_20MS_BYTES = 960 * 4
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        const val FRAME_INTERVAL_US = 33_333L

        const val ACTION_DOWN = 1
        const val ACTION_UP = 0

        // Minimal Annex-B NAL units with 4-byte start codes: SPS (type 7), PPS (type 8), IDR (type 5), P (type 1)
        val ANNEX_B_SPS = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x80.toByte(), 0x28, 0xDA.toByte(), 0x01, 0x40, 0x16)
        val ANNEX_B_PPS = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x06, 0xE2.toByte())
        val ANNEX_B_IDR = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0xA0.toByte())
        val ANNEX_B_P_FRAME = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x24, 0x6C)

        val RAW_SPS: ByteArray = ANNEX_B_SPS.copyOfRange(4, ANNEX_B_SPS.size)
        val RAW_PPS: ByteArray = ANNEX_B_PPS.copyOfRange(4, ANNEX_B_PPS.size)
    }
}
