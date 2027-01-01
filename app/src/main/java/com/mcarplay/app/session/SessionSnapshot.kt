package com.mcarplay.app.session

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Immutable state published for UI, services and the remote bridge. */
internal data class SessionSnapshot(
    val phase: SessionPhase = SessionPhase.IDLE,
    val phaseHint: String? = null,
    val sessionRunning: Boolean = false,
    val sessionStarting: Boolean = false,
    val disconnecting: Boolean = false,
    val videoRunning: Boolean = false,
    val framesSent: Long = 0L,
    val audioActive: Boolean = false,
    val audioEnabled: Boolean = false,
    val audioSelection: AudioSelection = AudioSelection.UNSET,
    val scalePercent: Int = 100,
    val targetFps: Int = 30,
    val lastCarWifiSsid: String? = null,
    val usbMediaBenchConnected: Boolean = false,
    val bluetoothHandoffStarted: Boolean = false,
) {
    val active: Boolean get() = sessionRunning || sessionStarting

    val connected: Boolean get() = videoRunning && framesSent > 0L

    fun bridgeStateDetail(statusLine: String): String = "$statusLine 会话=${if (sessionRunning) "运行中" else "停止"}"
}

/** Atomic publication keeps consumers off the state lock and preserves metric values across lifecycle updates. */
internal class SessionSnapshotHolder(
    initial: SessionSnapshot = SessionSnapshot(),
) {
    private val current = AtomicReference(initial)

    fun snapshot(): SessionSnapshot = current.get()

    /** Re-read the lifecycle values while keeping the independently sampled frame count. */
    fun publishState(read: (Long) -> SessionSnapshot): SessionSnapshot = current.updateAndGet { previous -> read(previous.framesSent) }

    /** Publish a low-frequency metric together with a fresh lifecycle snapshot. */
    fun publishMetrics(
        framesSent: Long,
        read: (Long) -> SessionSnapshot,
    ): SessionSnapshot = current.updateAndGet { read(framesSent) }

    fun resetFrames(read: (Long) -> SessionSnapshot): SessionSnapshot = current.updateAndGet { read(0L) }
}

/** Samples frame counters away from the video callback path and never posts per-frame UI callbacks. */
internal class SessionSnapshotMetrics(
    private val publish: (Long) -> Unit,
    private val intervalMs: Long = 1_000L,
) {
    private val lock = Any()
    private val executor =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "session-snapshot-metrics").apply { isDaemon = true }
        }
    private var generation = 0L
    private var task: ScheduledFuture<*>? = null

    fun start(readFrames: () -> Long) {
        synchronized(lock) {
            generation++
            val currentGeneration = generation
            task?.cancel(false)
            task =
                executor.scheduleAtFixedRate(
                    {
                        val frames = runCatching(readFrames).getOrDefault(0L)
                        synchronized(lock) {
                            if (generation == currentGeneration) publish(frames)
                        }
                    },
                    0L,
                    intervalMs,
                    TimeUnit.MILLISECONDS,
                )
        }
    }

    fun stop() {
        synchronized(lock) {
            generation++
            task?.cancel(false)
            task = null
        }
    }
}
