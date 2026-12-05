package com.mcarplay.app.replay

import java.net.Socket

/**
 * TI-6: Deterministic simulated CarWith media source (pure JVM, no Android runtime needed).
 *
 * Emits repeatable H.264 Annex-B video access units (SPS/PPS/IDR followed by P-frames),
 * 48 kHz 16-bit stereo PCM audio payloads (960 samples = 20 ms = 3840 bytes), and scripted
 * touch events for end-to-end virtual receiver regression tests.
 */
class SimulatedCarWithMediaSource(
    val width: Int = 1280,
    val height: Int = 720,
) {
    data class TouchEvent(
        val action: Int,
        val x: Float,
        val y: Float,
        val timestampMs: Long,
    )

    var videoFramesEmitted: Int = 0
        private set
    var audioFramesEmitted: Int = 0
        private set
    val touchEventsRecorded = ArrayList<TouchEvent>()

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

    fun emitTouch(event: TouchEvent) {
        touchEventsRecorded += event
    }

    fun reset() {
        videoFramesEmitted = 0
        audioFramesEmitted = 0
        touchEventsRecorded.clear()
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

        // Minimal Annex-B NAL units with 4-byte start codes: SPS (type 7), PPS (type 8), IDR (type 5), P (type 1)
        val ANNEX_B_SPS = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x80.toByte(), 0x28, 0xDA.toByte(), 0x01, 0x40, 0x16)
        val ANNEX_B_PPS = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x06, 0xE2.toByte())
        val ANNEX_B_IDR = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0xA0.toByte())
        val ANNEX_B_P_FRAME = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x24, 0x6C)
    }
}
