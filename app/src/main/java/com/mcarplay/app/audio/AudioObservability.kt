package com.mcarplay.app.audio

import java.io.IOException

/**
 * 音频连续性观测端口（MCA-324 / #339）。
 *
 * 只报告手机本地边界：[AudioSender] 外部 PCM 输入被观测/断流/本地补静音，以及同步包本地
 * UDP `send` 失败或按 [SyncSendPolicy] 恢复。属性只含固定枚举、计数与相对时间，不含音频
 * 内容、设备标识或原始异常文本；本地恢复不代表接收端收到、解码或出声。
 *
 * A（MCA-323 / #338 的 phone-trace/v1）完成契约后通过 [AudioObservationBus.install] 或
 * [AudioSender] 构造参数接入自己的有界缓冲与 remote Bridge 导出；未安装时本端口不排队、
 * 不做本地 I/O。实现必须非阻塞且线程安全。
 */
fun interface AudioObservationSink {
    fun emit(
        name: String,
        attrs: Map<String, Any>,
    )
}

/** 进程级接入口；由 A 的事件契约挂载，默认无 sink（媒体热路径零新增工作）。 */
object AudioObservationBus {
    @Volatile private var installed: AudioObservationSink? = null

    fun install(sink: AudioObservationSink?) {
        installed = sink
    }

    internal fun installedOrNull(): AudioObservationSink? = installed
}

internal object AudioObservationNames {
    const val SOURCE_GAP = "source.audio.gap"
    const val SOURCE_RESUMED = "source.audio.resumed"
    const val SOURCE_PADDING = "source.audio.padding"
    const val SYNC_ERROR = "sender.audio.sync.error"
    const val SYNC_RECOVERED = "sender.audio.sync.recovered"
}

internal enum class SyncRecoveryKind { TRANSIENT, DEGRADED }

/**
 * 单个音频流的本地观测状态机：聚合并限频，不保留历史事件队列。
 *
 * - 流生命周期由 [beginStream]/[endStream] 的 epoch 闸门保护：stop 后返回，旧 epoch 的
 *   迟到回调（外部发送线程或同步包线程）一律丢弃；新流重新 begin 得到新 epoch。
 * - `source.audio.gap` 表示连续真实 PCM 输入变为未观测，`source.audio.padding` 表示本地
 *   生成静音帧补时间轴，`source.audio.resumed` 表示本地重新观测到真实 PCM。二者都不代表
 *   远端收到或解码，也不代表远端断包（`remotePacketLoss=false`）。
 * - 补静音期间首个帧立即报告 gap+padding；之后每 [minPaddingIntervalNanos] 聚合补报一次
 *   累计补帧；恢复帧到达时若还有未上报的补帧，先补一条累计 padding 再报告 resumed。
 * - `sender.audio.sync.error` 在连续失败段的首个失败立即报告，后续失败按
 *   [minSyncErrorIntervalNanos] 聚合；`sender.audio.sync.recovered` 仅在 [SyncSendPolicy]
 *   判定本地写入恢复（临时恢复或降级确认恢复）时报告一次。错误类别复用 [classifySyncFailure]。
 * - 计数器均为固定标量，没有集合；每次实际投递时构造一份新 attrs，不缓存事件对象。
 */
internal class AudioContinuityReporter(
    private val streamId: String,
    private val sampleRate: Int,
    private val frameSamples: Long,
    private val frameBytes: Int,
    private val codec: AudioCodec,
    private val streamType: Long,
    private val minPaddingIntervalNanos: Long = DEFAULT_PADDING_INTERVAL_NANOS,
    private val minSyncErrorIntervalNanos: Long = DEFAULT_SYNC_ERROR_INTERVAL_NANOS,
    private val sink: AudioObservationSink? = null,
) {
    init {
        require(streamId.isNotBlank()) { "streamId must not be blank" }
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(frameSamples > 0L) { "frameSamples must be positive" }
        require(frameBytes > 0) { "frameBytes must be positive" }
        require(minPaddingIntervalNanos >= 0L) { "minPaddingIntervalNanos must not be negative" }
        require(minSyncErrorIntervalNanos >= 0L) { "minSyncErrorIntervalNanos must not be negative" }
    }

    private data class Event(
        val name: String,
        val attrs: Map<String, Any>,
    )

    private val lock = Any()
    private val deliveryLock = Any()
    private var generation = 0L
    private var active = false
    private var activeSink: AudioObservationSink? = null
    private var startedAtNanos = 0L
    private var streamPath = PATH_NONE

    private var inGap = false
    private var gapFrames = 0L
    private var lastPaddingEmitNanos = 0L
    private var lastPaddingReportedFrames = 0L
    private var paddingFoldedFrames = 0L
    private var paddingEmits = 0L
    private var gapCount = 0L
    private var realFrames = 0L

    private var syncFailures = 0L
    private var syncFirstFailureNanos = 0L
    private var syncLastErrorCategory = CATEGORY_NONE
    private var lastSyncErrorEmitNanos = 0L
    private var syncFoldedErrors = 0L
    private var syncErrorEmits = 0L

    /** 开始一条新流；返回的 epoch 必须随每次回调传入，stop 或开始新流后旧 epoch 失效。 */
    fun beginStream(
        nowNanos: Long,
        path: String,
    ): Long =
        synchronized(deliveryLock) {
            synchronized(lock) {
                generation++
                active = true
                activeSink = sink ?: AudioObservationBus.installedOrNull()
                startedAtNanos = nowNanos
                streamPath = path
                resetSourceLocked()
                resetSyncLocked()
                generation
            }
        }

    /** 停止当前流并等待正在投递的事件结束；返回后不再上报该流的任何事件。 */
    fun endStream() {
        synchronized(deliveryLock) {
            synchronized(lock) {
                active = false
                generation++
                activeSink = null
                resetSourceLocked()
                resetSyncLocked()
            }
        }
    }

    fun onRealSourceFrame(
        epoch: Long,
        nowNanos: Long,
    ) {
        val events: List<Event>?
        synchronized(lock) {
            if (!isCurrentLocked(epoch) || activeSink == null) return
            realFrames++
            if (!inGap) return
            val eventsOut = ArrayList<Event>(2)
            if (gapFrames != lastPaddingReportedFrames) {
                paddingEmits++
                eventsOut += paddingEventLocked(nowNanos, paddingFoldedFrames, reportedFrames = gapFrames)
                lastPaddingReportedFrames = gapFrames
                paddingFoldedFrames = 0L
            }
            eventsOut += resumedEventLocked(nowNanos)
            resetSourceLocked()
            events = eventsOut
        }
        deliver(epoch, events)
    }

    fun onPaddingFrame(
        epoch: Long,
        nowNanos: Long,
    ) {
        val events: List<Event>?
        synchronized(lock) {
            if (!isCurrentLocked(epoch) || activeSink == null) return
            if (!inGap) {
                inGap = true
                gapCount++
                resetGapProgressLocked()
                gapFrames = 1L
                lastPaddingEmitNanos = nowNanos
                lastPaddingReportedFrames = 1L
                paddingEmits = 1L
                events =
                    listOf(
                        gapEventLocked(nowNanos),
                        paddingEventLocked(nowNanos, foldedFrames = 0L, reportedFrames = gapFrames),
                    )
            } else {
                gapFrames++
                if (nowNanos - lastPaddingEmitNanos >= minPaddingIntervalNanos) {
                    paddingEmits++
                    events = listOf(paddingEventLocked(nowNanos, paddingFoldedFrames, reportedFrames = gapFrames))
                    lastPaddingEmitNanos = nowNanos
                    lastPaddingReportedFrames = gapFrames
                    paddingFoldedFrames = 0L
                } else {
                    paddingFoldedFrames++
                    events = null
                }
            }
        }
        deliver(epoch, events)
    }

    fun onSyncFailure(
        epoch: Long,
        nowNanos: Long,
        kind: SyncFailureKind,
    ) {
        val events: List<Event>?
        synchronized(lock) {
            if (!isCurrentLocked(epoch) || activeSink == null) return
            syncLastErrorCategory = kind.name
            syncFailures++
            if (syncFailures == 1L) {
                syncFirstFailureNanos = nowNanos
                lastSyncErrorEmitNanos = nowNanos
                syncFoldedErrors = 0L
                syncErrorEmits = 1L
                events = listOf(syncErrorEventLocked(nowNanos, suppressed = 0L))
            } else if (nowNanos - lastSyncErrorEmitNanos >= minSyncErrorIntervalNanos) {
                syncErrorEmits++
                events = listOf(syncErrorEventLocked(nowNanos, syncFoldedErrors))
                lastSyncErrorEmitNanos = nowNanos
                syncFoldedErrors = 0L
            } else {
                syncFoldedErrors++
                events = null
            }
        }
        deliver(epoch, events)
    }

    /**
     * 同步包本地写入恢复。连续失败数取本流实测计数与策略侧恢复计数的较大值，避免调用边界
     * 让上报少计；仅当本流确实观测到失败时才报告。降级恢复时策略的 `retries` 是进入降级后
     * 的重试次数，首次进入降级的那次失败按 `retries + 1` 计。
     */
    fun onSyncRecovered(
        epoch: Long,
        nowNanos: Long,
        recoveryKind: SyncRecoveryKind,
        policyFailures: Long,
    ) {
        val events: List<Event>?
        synchronized(lock) {
            if (!isCurrentLocked(epoch) || activeSink == null) return
            if (syncFailures == 0L) return
            val consecutive = maxOf(syncFailures, policyFailures.coerceAtLeast(1L))
            val failureWindowMs = ((nowNanos - syncFirstFailureNanos).coerceAtLeast(0L)) / 1_000_000L
            events =
                listOf(
                    syncRecoveredEventLocked(
                        nowNanos = nowNanos,
                        failureWindowMs = failureWindowMs,
                        consecutiveFailures = consecutive,
                        recoveryKind = recoveryKind,
                        suppressed = syncFoldedErrors,
                    ),
                )
            resetSyncLocked()
        }
        deliver(epoch, events)
    }

    private fun isCurrentLocked(epoch: Long): Boolean = active && generation == epoch

    private fun resetSourceLocked() {
        inGap = false
        gapFrames = 0L
        resetGapProgressLocked()
        gapCount = 0L
        realFrames = 0L
    }

    private fun resetGapProgressLocked() {
        gapFrames = 0L
        lastPaddingEmitNanos = 0L
        lastPaddingReportedFrames = 0L
        paddingFoldedFrames = 0L
        paddingEmits = 0L
    }

    private fun resetSyncLocked() {
        syncFailures = 0L
        syncFirstFailureNanos = 0L
        syncLastErrorCategory = CATEGORY_NONE
        lastSyncErrorEmitNanos = 0L
        syncFoldedErrors = 0L
        syncErrorEmits = 0L
    }

    /**
     * 补偿时间的毫秒数：按累计补帧样本数向下取整（与既有
     * `AUDIO: 外部 PCM 断流约 …ms` 日志一致）。截断误差大于等于 0 且小于 1ms；
     * 精确时长可由 [EVENT_ATTR_SAMPLES] 与 sampleRate 计算。
     */
    internal fun framesToMillis(frames: Long): Long {
        val samples = frames * frameSamples
        return samples * 1_000L / sampleRate.toLong()
    }

    private fun elapsedMsLocked(nowNanos: Long): Long = ((nowNanos - startedAtNanos).coerceAtLeast(0L)) / 1_000_000L

    private fun commonAttrsLocked(nowNanos: Long): LinkedHashMap<String, Any> =
        linkedMapOf(
            "streamId" to streamId,
            "elapsedMs" to elapsedMsLocked(nowNanos),
            "sampleRate" to sampleRate,
            "frameSamples" to frameSamples,
            "frameBytes" to frameBytes,
            "codec" to codec.name,
            "streamType" to streamType,
            "path" to streamPath,
            "gapMs" to 0L,
            "compensatedFrames" to 0L,
            "compensatedUnit" to UNIT_FRAME,
            "compensatedSamples" to 0L,
            "compensatedBytes" to 0L,
            "consecutiveFailures" to 0L,
            "errorCategory" to CATEGORY_NONE,
            "inputKind" to "NOT_APPLICABLE",
            "lossDomain" to "NONE",
            "remotePacketLoss" to false,
            "suppressedEvents" to 0L,
        )

    private fun gapEventLocked(nowNanos: Long): Event =
        Event(
            AudioObservationNames.SOURCE_GAP,
            commonAttrsLocked(nowNanos).apply {
                put("inputKind", "UNOBSERVED")
                put("lossDomain", "SOURCE_INPUT")
                put("gapSequence", gapCount)
                put("observedRealFrames", realFrames)
            },
        )

    private fun paddingEventLocked(
        nowNanos: Long,
        foldedFrames: Long,
        reportedFrames: Long = gapFrames,
    ): Event =
        Event(
            AudioObservationNames.SOURCE_PADDING,
            commonAttrsLocked(nowNanos).apply {
                put("gapMs", framesToMillis(reportedFrames))
                put("compensatedFrames", reportedFrames)
                put("compensatedSamples", reportedFrames * frameSamples)
                put("compensatedBytes", reportedFrames * frameBytes.toLong())
                put("inputKind", "LOCAL_PADDING")
                put("lossDomain", "SOURCE_INPUT")
                put("foldedPaddingFrames", foldedFrames)
                put("gapSequence", gapCount)
                put("observedRealFrames", realFrames)
                put("paddingEvents", paddingEmits)
                put("remoteDeliveryObserved", false)
            },
        )

    private fun resumedEventLocked(nowNanos: Long): Event =
        Event(
            AudioObservationNames.SOURCE_RESUMED,
            commonAttrsLocked(nowNanos).apply {
                put("gapMs", framesToMillis(gapFrames))
                put("compensatedFrames", gapFrames)
                put("compensatedSamples", gapFrames * frameSamples)
                put("compensatedBytes", gapFrames * frameBytes.toLong())
                put("inputKind", "REAL_PCM")
                put("lossDomain", "SOURCE_INPUT")
                put("foldedPaddingFrames", 0L)
                put("gapSequence", gapCount)
                put("observedRealFrames", realFrames)
                put("paddingEvents", paddingEmits)
                put("recoveryScope", "LOCAL_PCM_INPUT")
                put("remoteDeliveryObserved", false)
            },
        )

    private fun syncErrorEventLocked(
        nowNanos: Long,
        suppressed: Long,
    ): Event =
        Event(
            AudioObservationNames.SYNC_ERROR,
            commonAttrsLocked(nowNanos).apply {
                put("gapMs", ((nowNanos - syncFirstFailureNanos).coerceAtLeast(0L)) / 1_000_000L)
                put("consecutiveFailures", syncFailures)
                put("errorCategory", syncLastErrorCategory)
                put("lossDomain", "SYNC_WRITE")
                put("suppressedEvents", suppressed)
                put("errorEvents", syncErrorEmits)
            },
        )

    private fun syncRecoveredEventLocked(
        nowNanos: Long,
        failureWindowMs: Long,
        consecutiveFailures: Long,
        recoveryKind: SyncRecoveryKind,
        suppressed: Long,
    ): Event =
        Event(
            AudioObservationNames.SYNC_RECOVERED,
            commonAttrsLocked(nowNanos).apply {
                put("gapMs", failureWindowMs)
                put("consecutiveFailures", consecutiveFailures)
                put("errorCategory", syncLastErrorCategory)
                put("lossDomain", "SYNC_WRITE")
                put("suppressedEvents", suppressed)
                put("errorEvents", syncErrorEmits)
                put("recoveryKind", recoveryKind.name)
                put("recoveryScope", "LOCAL_WRITE")
                put("remoteDeliveryObserved", false)
            },
        )

    private fun deliver(
        epoch: Long,
        events: List<Event>?,
    ) {
        if (events.isNullOrEmpty()) return
        synchronized(deliveryLock) {
            val target = synchronized(lock) { if (isCurrentLocked(epoch)) activeSink else null } ?: return
            for (event in events) {
                runCatching { target.emit(event.name, event.attrs) }
            }
        }
    }

    companion object {
        const val UNIT_FRAME = "frame"
        const val PATH_NONE = "none"
        const val CATEGORY_NONE = "NONE"
        const val DEFAULT_PADDING_INTERVAL_NANOS = 1_000_000_000L
        const val DEFAULT_SYNC_ERROR_INTERVAL_NANOS = 5_000_000_000L

        /** 关键属性名：供 A 的事件契约映射和下游音频断言读取。 */
        const val EVENT_ATTR_STREAM_ID = "streamId"
        const val EVENT_ATTR_ELAPSED_MS = "elapsedMs"
        const val EVENT_ATTR_GAP_MS = "gapMs"
        const val EVENT_ATTR_COMPENSATED_FRAMES = "compensatedFrames"
        const val EVENT_ATTR_COMPENSATED_UNIT = "compensatedUnit"
        const val EVENT_ATTR_COMPENSATED_SAMPLES = "compensatedSamples"
        const val EVENT_ATTR_CONSECUTIVE_FAILURES = "consecutiveFailures"
        const val EVENT_ATTR_ERROR_CATEGORY = "errorCategory"
    }
}

/**
 * 同步包发送结果与 [SyncSendPolicy] 之间的单一接线点：生产同步线程和确定性测试都通过它
 * 处理本地 UDP 发送成功/失败，因此 fake clock 与可替换的发送结果走同一条路径。
 */
internal class AudioSyncObserver(
    private val policy: SyncSendPolicy,
    private val observations: AudioContinuityReporter,
    private val epoch: Long,
    private val nowNanos: () -> Long,
) {
    fun onSendSuccess(): SyncSendPolicy.Outcome = observeSyncSuccess(policy, observations, epoch, nowNanos())

    fun onSendFailure(error: IOException): SyncSendPolicy.Outcome = observeSyncFailure(policy, observations, epoch, error, nowNanos())
}

/**
 * 同步包失败：先把本地失败计数/类别上报给观测端口，再交给原 [SyncSendPolicy] 决定
 * 重试/降级；策略与重试节奏保持不变。
 */
internal fun observeSyncFailure(
    policy: SyncSendPolicy,
    observations: AudioContinuityReporter,
    epoch: Long,
    error: IOException,
    nowNanos: Long,
): SyncSendPolicy.Outcome {
    observations.onSyncFailure(epoch, nowNanos, classifySyncFailure(error))
    return policy.onFailure(error, nowNanos / 1_000_000L)
}

/**
 * 同步包成功：原策略结果不变；仅在策略判定本地写入恢复（临时恢复或降级确认恢复）时上报。
 * 单次降级确认（DegradedConfirm）不算恢复，与 [SyncSendPolicy] 一致。
 */
internal fun observeSyncSuccess(
    policy: SyncSendPolicy,
    observations: AudioContinuityReporter,
    epoch: Long,
    nowNanos: Long,
): SyncSendPolicy.Outcome {
    val outcome = policy.onSuccess()
    when (outcome) {
        is SyncSendPolicy.Outcome.TransientRecovered ->
            observations.onSyncRecovered(epoch, nowNanos, SyncRecoveryKind.TRANSIENT, outcome.dropped.toLong())
        is SyncSendPolicy.Outcome.DegradedRecovered ->
            observations.onSyncRecovered(epoch, nowNanos, SyncRecoveryKind.DEGRADED, outcome.retries + 1L)
        else -> Unit
    }
    return outcome
}
