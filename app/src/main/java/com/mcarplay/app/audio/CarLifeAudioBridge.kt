package com.mcarplay.app.audio

import com.mcarplay.app.carlife.CarLifeAudioEvent
import com.mcarplay.app.carlife.CarLifeChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridges CarLife's native PCM into an already-negotiated CarPlay audio
 * stream. The queue decouples CarLife's socket thread from RTP pacing.
 */
class CarLifeAudioBridge(
    private val sender: AudioSender,
    private val targetSampleRate: Int,
    private val ducking: AudioDuckingConfig = AudioDuckingConfig(),
    private val log: (String) -> Unit,
) {
    private val queue = LinkedBlockingQueue<Pair<CarLifeChannel, CarLifeAudioEvent>>(QUEUE_LIMIT)
    private val running = AtomicBoolean(false)

    @Volatile
    private var workerThread: Thread? = null

    /** 工作线程是否仍存活；stop() join 超时后仍为 true，供生命周期测试失败。 */
    internal val isWorkerAlive: Boolean get() = workerThread?.isAlive == true
    private var accepted = 0L
    private var dropped = 0L

    /**
     * 最近一次收到 CarWith MEDIA PCM 的 uptimeMillis；0 = 本桥尚未收到媒体音频。
     * 「上车自动播放音乐」用它判断 CarWith 是否已在自行播放，避免重复起播。
     */
    @Volatile
    var lastMediaPcmAtMs: Long = 0L
        private set

    /**
     * 已接受的 MEDIA 停止/结束事件数（诊断与回归）。
     * 未发布或恢复窗口的 Ended 只有真正回退到本桥时才会增长，可用于确认没有因 output==null 丢失。
     */
    @Volatile
    internal var acceptedMediaStops: Long = 0L
        private set

    /** 已接受的 Format/PCM 事件数；与 acceptedMediaStops 一起覆盖停止后拒绝 Format/PCM/Ended。 */
    @Volatile
    internal var acceptedFormats: Long = 0L
        private set

    @Volatile
    internal var acceptedPcm: Long = 0L
        private set

    fun start() {
        // 旧 worker 仍存活时拒绝 restart；每轮生产使用新 bridge，复用场景由调用方先 stop/等待。
        if (workerThread?.isAlive == true) return
        if (!running.compareAndSet(false, true)) return
        sender.startExternalSource()
        val worker =
            Thread(
                {
                    // 这里把 CarWith 的 PCM 及时交给发送端；息屏后按音频优先级调度
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                    try {
                        while (running.get()) {
                            val next = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
                            if (next == null) {
                                // 音乐停发但没有 STOP 时，靠空闲轮询把等待中的提示放出去。
                                flushPrompts()
                                continue
                            }
                            route(next.first, next.second)
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } finally {
                        mixer.reset()
                        sender.stopExternalSource()
                        // 只清理自己；若 stop 超时后已启动新 worker，旧 finally 不得覆盖新句柄。
                        clearWorkerIfCurrent(Thread.currentThread())
                    }
                },
                "carlife-audio-bridge",
            )
        worker.isDaemon = true
        workerThread = worker
        worker.start()
    }

    /** 会话中调整提示期间的音乐压低幅度；由工作线程在下一次处理时应用。 */
    fun setDuckDb(duckDb: Float) {
        pendingDuckDb.set(duckDb)
    }

    fun setMusicAttenuationDb(db: Float) {
        pendingMusicAttenuationDb.set(db)
    }

    /** Called after publication and before [start]. Preserve any newer slider update already queued. */
    internal fun initializeMusicAttenuationDb(db: Float) {
        pendingMusicAttenuationDb.compareAndSet(null, db)
    }

    fun submit(
        channel: CarLifeChannel,
        event: CarLifeAudioEvent,
    ) {
        if (!running.get()) return
        if (!queue.offer(channel to event)) {
            queue.poll()
            dropped++
            queue.offer(channel to event)
        }
        when (event) {
            is CarLifeAudioEvent.Init -> acceptedFormats++
            is CarLifeAudioEvent.Pcm -> acceptedPcm++
            is CarLifeAudioEvent.Stop -> if (channel == CarLifeChannel.MEDIA) acceptedMediaStops++
        }
    }

    private val converters = mutableMapOf<CarLifeChannel, PcmResampler>()
    private val mixer = AudioDuckingMixer<CarLifeChannel>(targetSampleRate, ducking)
    private var duckingLogged = false

    private val pendingDuckDb = AtomicReference<Float?>()
    private val pendingMusicAttenuationDb = AtomicReference<Float?>()

    /**
     * 9240 音乐直接混音输出；9241 导航 TTS、9242 语音提示进入提示缓存，由 [AudioDuckingMixer]
     * 在音乐淡到目标增益后叠加，或在音乐静止时单独输出。旧实现在提示后 500ms 内整段丢弃
     * 音乐 PCM，听感是「导航一来音乐就断」，且提示结束后的音乐片段被截掉。
     */
    private fun route(
        channel: CarLifeChannel,
        event: CarLifeAudioEvent,
    ) {
        applyPendingLevels()
        if (channel == CarLifeChannel.MEDIA && event is CarLifeAudioEvent.Pcm) {
            lastMediaPcmAtMs = android.os.SystemClock.uptimeMillis()
        }
        if (event !is CarLifeAudioEvent.Pcm) {
            converters.remove(channel)
            if (event is CarLifeAudioEvent.Stop && channel == CarLifeChannel.MEDIA) mixer.mediaStopped()
            flushPrompts()
            return
        }
        val converter =
            converters[channel]?.takeIf { it.sourceRate == event.sampleRate && it.sourceChannels == event.channels }
                ?: PcmResampler(event.sampleRate, event.channels, targetSampleRate).also {
                    converters[channel] = it
                    log("AUDIO: ${channel.name} PCM ${event.sampleRate}Hz/${event.channels}ch → ${targetSampleRate}Hz/2ch")
                }
        val pcm = converter.convert(event.littleEndian)
        if (pcm.isEmpty()) return
        if (channel == CarLifeChannel.MEDIA) {
            emit(mixer.media(pcm))
            logDuckingChange()
        } else {
            mixer.prompt(channel, pcm)
            flushPrompts()
        }
        accepted++
        if (accepted == 1L || accepted % LOG_EVERY == 0L) {
            log(
                "AUDIO: CarWith 原生 PCM 接入 #$accepted ${pcm.size}B nonzero=${pcm.any { it != 0.toByte() }} dropped=$dropped " +
                    "promptDropped=${mixer.droppedPromptFrames} clipped=${mixer.clippedSamples} musicDb=${mixer.config.musicAttenuationDb}",
            )
        }
    }

    /** 音乐未在播放时把缓存的提示单独发出；同时记录压低状态的切换。 */
    private fun flushPrompts() {
        applyPendingLevels()
        emit(mixer.drain())
        logDuckingChange()
    }

    private fun applyPendingLevels() {
        pendingMusicAttenuationDb.getAndSet(null)?.let(mixer::setMusicAttenuationDb)
        val duckDb = pendingDuckDb.getAndSet(null) ?: return
        if (duckDb == mixer.config.duckDb) return
        mixer.setDuckDb(duckDb)
        log("AUDIO: 导航时音乐音量改为 ${duckDb}dB（会话中生效）")
    }

    private fun logDuckingChange() {
        val active = mixer.ducking
        if (active == duckingLogged) return
        duckingLogged = active
        log(
            if (active) {
                "AUDIO: 提示音开始，音乐额外增益 ${mixer.config.duckDb}dB（淡出 ${ducking.attackMs}ms）"
            } else {
                "AUDIO: 提示音结束，音乐淡回基础音量（${ducking.releaseMs}ms）"
            },
        )
    }

    private fun emit(pcm: ByteArray) {
        if (pcm.isNotEmpty()) sender.submitExternalPcm(pcm)
    }

    /** 只允许当前 worker 清理自己的句柄，避免超时后旧 finally 覆盖新 worker。 */
    internal fun clearWorkerIfCurrent(worker: Thread) {
        if (workerThread === worker) workerThread = null
    }

    /** 幂等停止；最多等待 [WORKER_STOP_JOIN_MILLIS] 让 worker 退出，超时保持 isWorkerAlive=true。 */
    fun stop() {
        running.set(false)
        queue.clear()
        val worker = workerThread
        if (worker != null && worker !== Thread.currentThread()) {
            worker.interrupt()
            try {
                worker.join(WORKER_STOP_JOIN_MILLIS)
            } catch (_: InterruptedException) {
                // 停止路径可能运行在已中断的取消线程：恢复标志并继续按 isAlive 收尾，
                // 不把 InterruptedException 抛给 RoundRetirement 的后续动作。
                Thread.currentThread().interrupt()
                log("AUDIO: 等待音频桥 worker 退出时被中断（继续停止）")
            }
        }
        if (workerThread?.isAlive != true) workerThread = null
    }

    private companion object {
        const val QUEUE_LIMIT = 64
        const val POLL_MILLIS = 20L
        const val LOG_EVERY = 2_000L
        const val WORKER_STOP_JOIN_MILLIS = 1_000L
    }
}
