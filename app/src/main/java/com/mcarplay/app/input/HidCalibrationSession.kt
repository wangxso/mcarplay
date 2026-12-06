package com.mcarplay.app.input

import android.content.Context

/**
 * 方向盘/中控按键校准的运行时协调器（跨 AirPlay 与 iAP2 两条 HID 通道共享）。
 *
 * 职责：
 * - 学习态：拦截非触摸 HID 帧（避免切歌或误操作），采集「按下 → 松开（或脉冲超时）」并推断持久化规则；
 * - 运行态/测试态：优先匹配当前车机已校准规则并经 [MediaKeyEdge] 去抖派发；未校准的按键保持
 *   [HidCalibrationResult.PassThrough]，继续走默认 HID 解析链；
 * - 实时监测（设置页弹窗打开期间）：统计 AirPlay/iAP2 帧数与最近报文，供 UI 判断「零帧/未上送」。
 */
object HidCalibrationSession {
    /** 无独立松开帧的脉冲型按键：按下后等待此时长即按当前基线完成学习。 */
    const val PULSE_FINALIZE_MS = 800L

    data class LiveSnapshot(
        val monitoring: Boolean = false,
        val learningAction: CalibratedAction? = null,
        val waitingRelease: Boolean = false,
        val airplayFrames: Int = 0,
        val iap2Frames: Int = 0,
        val lastFrame: RawHidFrame? = null,
        val lastMatchedActions: List<CalibratedAction> = emptyList(),
        val learningStartMs: Long = 0L,
        val framesAtLearningStart: Int = 0,
    )

    interface Listener {
        fun onSnapshot(snapshot: LiveSnapshot)

        fun onRuleLearned(rule: HidKeyRule)
    }

    private val lock = Any()
    private val listeners = LinkedHashSet<Listener>()
    private val idleBySourceLen = HashMap<String, ByteArray>()
    private val activeCalibratedSources = HashSet<String>()
    private val edgesBySource = HashMap<String, MediaKeyEdge>()

    private var monitoring = false
    private var learningAction: CalibratedAction? = null
    private var pendingPress: RawHidFrame? = null
    private var learningStartMs = 0L
    private var framesAtLearningStart = 0
    private var airplayFrames = 0
    private var iap2Frames = 0
    private var lastFrame: RawHidFrame? = null
    private var lastMatchedActions: List<CalibratedAction> = emptyList()

    fun startMonitoring(listener: Listener) {
        val snapshot: LiveSnapshot
        synchronized(lock) {
            listeners += listener
            if (!monitoring) {
                monitoring = true
                airplayFrames = 0
                iap2Frames = 0
                lastFrame = null
                lastMatchedActions = emptyList()
            }
            snapshot = buildSnapshotLocked()
        }
        listener.onSnapshot(snapshot)
    }

    fun stopMonitoring(listener: Listener) {
        synchronized(lock) {
            listeners -= listener
            if (listeners.isEmpty()) {
                monitoring = false
                clearLearningLocked()
                edgesBySource.clear()
                activeCalibratedSources.clear()
            }
        }
    }

    fun beginLearning(
        action: CalibratedAction,
        nowMs: Long,
    ) {
        val snapshot: LiveSnapshot
        val targets: List<Listener>
        synchronized(lock) {
            learningAction = action
            pendingPress = null
            learningStartMs = nowMs
            framesAtLearningStart = airplayFrames + iap2Frames
            lastMatchedActions = emptyList()
            edgesBySource.clear()
            activeCalibratedSources.clear()
            snapshot = buildSnapshotLocked()
            targets = listeners.toList()
        }
        targets.forEach { it.onSnapshot(snapshot) }
    }

    fun cancelLearning() {
        val snapshot: LiveSnapshot
        val targets: List<Listener>
        synchronized(lock) {
            clearLearningLocked()
            snapshot = buildSnapshotLocked()
            targets = listeners.toList()
        }
        targets.forEach { it.onSnapshot(snapshot) }
    }

    fun clearEdges() {
        synchronized(lock) {
            edgesBySource.clear()
            activeCalibratedSources.clear()
        }
    }

    /**
     * 轮询脉冲型按键学习超时：收到按下帧后若在 [PULSE_FINALIZE_MS] 内未收到松开帧，
     * 按最近记录的同长度基线（或全 0 基线）直接落盘规则。
     */
    fun pollLearningTimeout(
        context: Context?,
        receiverIdentity: String,
        nowMs: Long,
    ): HidKeyRule? {
        var learned: HidKeyRule? = null
        val snapshot: LiveSnapshot
        val targets: List<Listener>
        synchronized(lock) {
            val action = learningAction ?: return null
            val press = pendingPress ?: return null
            if (nowMs - press.uptimeMs < PULSE_FINALIZE_MS) return null

            val base = idleBySourceLen[baselineKey(press)]
            learned = HidKeyCalibration.inferRule(action, press, base)
            if (learned != null) {
                HidCalibrationMemory.saveRule(context, receiverIdentity, learned!!)
                lastMatchedActions = listOf(action)
            }
            clearLearningLocked()
            snapshot = buildSnapshotLocked()
            targets = listeners.toList()
        }
        targets.forEach { listener ->
            if (learned != null) listener.onRuleLearned(learned!!)
            listener.onSnapshot(snapshot)
        }
        return learned
    }

    fun onFrame(
        context: Context?,
        receiverIdentity: String,
        frame: RawHidFrame,
    ): HidCalibrationResult {
        var learnedRule: HidKeyRule? = null
        var snapshotToNotify: LiveSnapshot? = null
        var targets: List<Listener> = emptyList()
        val result: HidCalibrationResult

        synchronized(lock) {
            val shouldRecordStats = monitoring && !frame.isTouchDevice
            if (shouldRecordStats) {
                when (frame.channel) {
                    HidChannel.AIRPLAY -> airplayFrames++
                    HidChannel.IAP2 -> iap2Frames++
                }
                lastFrame = frame
            }

            if (frame.bytes.all { it.toInt() == 0 }) {
                idleBySourceLen[baselineKey(frame)] = frame.bytes.copyOf()
            }

            val currentLearn = learningAction
            if (currentLearn != null) {
                if (frame.isTouchDevice) {
                    return HidCalibrationResult.Intercepted
                }
                val press = pendingPress
                val idleKey = baselineKey(frame)
                if (press == null) {
                    val knownIdle = idleBySourceLen[idleKey]
                    val isIdle = frame.bytes.all { it.toInt() == 0 } || (knownIdle != null && knownIdle.contentEquals(frame.bytes))
                    if (!isIdle) {
                        pendingPress = frame
                    }
                } else if (press.sourceKey() == frame.sourceKey() && !frame.bytes.contentEquals(press.bytes)) {
                    // 收到同一设备的释放/变化帧，以此作为基线推断精确规则并立即完成本次学习。
                    idleBySourceLen[idleKey] = frame.bytes.copyOf()
                    learnedRule = HidKeyCalibration.inferRule(currentLearn, press, frame.bytes)
                    if (learnedRule != null) {
                        HidCalibrationMemory.saveRule(context, receiverIdentity, learnedRule!!)
                        lastMatchedActions = listOf(currentLearn)
                    }
                    clearLearningLocked()
                }
                result = HidCalibrationResult.Intercepted
                if (monitoring) {
                    snapshotToNotify = buildSnapshotLocked()
                    targets = listeners.toList()
                }
            } else {
                val profile = HidCalibrationMemory.load(context, receiverIdentity)
                val sourceKey = frame.sourceKey()
                val matched =
                    if (profile.isEmpty || frame.isTouchDevice) {
                        emptyList()
                    } else {
                        profile.rules
                            .filter { it.matches(frame) }
                            .map { it.action }
                            .distinct()
                    }
                if (matched.isNotEmpty()) {
                    activeCalibratedSources += sourceKey
                    val edge = edgesBySource.getOrPut(sourceKey) { MediaKeyEdge() }
                    val firedIds = edge.onReport(matched.map { it.ordinal + 1 }, frame.uptimeMs)
                    val firedActions = firedIds.mapNotNull { id -> CalibratedAction.entries.getOrNull(id - 1) }
                    if (shouldRecordStats) {
                        lastMatchedActions = matched
                    }
                    result = HidCalibrationResult.Handled(firedActions)
                } else if (activeCalibratedSources.remove(sourceKey)) {
                    edgesBySource[sourceKey]?.onReport(emptyList(), frame.uptimeMs)
                    if (shouldRecordStats) {
                        lastMatchedActions = emptyList()
                    }
                    result = HidCalibrationResult.Handled(emptyList())
                } else {
                    if (shouldRecordStats) {
                        lastMatchedActions = emptyList()
                    }
                    result = HidCalibrationResult.PassThrough
                }
                if (shouldRecordStats) {
                    snapshotToNotify = buildSnapshotLocked()
                    targets = listeners.toList()
                }
            }
        }

        val snapshot = snapshotToNotify
        if (snapshot != null) {
            targets.forEach { listener ->
                if (learnedRule != null) listener.onRuleLearned(learnedRule!!)
                listener.onSnapshot(snapshot)
            }
        }
        return result
    }

    internal fun resetForTest() {
        synchronized(lock) {
            listeners.clear()
            idleBySourceLen.clear()
            activeCalibratedSources.clear()
            edgesBySource.clear()
            monitoring = false
            clearLearningLocked()
            airplayFrames = 0
            iap2Frames = 0
            lastFrame = null
            lastMatchedActions = emptyList()
        }
    }

    private fun baselineKey(frame: RawHidFrame): String = "${frame.sourceKey()}:${frame.bytes.size}"

    private fun clearLearningLocked() {
        learningAction = null
        pendingPress = null
        learningStartMs = 0L
        framesAtLearningStart = 0
    }

    private fun buildSnapshotLocked(): LiveSnapshot =
        LiveSnapshot(
            monitoring = monitoring,
            learningAction = learningAction,
            waitingRelease = pendingPress != null,
            airplayFrames = airplayFrames,
            iap2Frames = iap2Frames,
            lastFrame = lastFrame,
            lastMatchedActions = lastMatchedActions,
            learningStartMs = learningStartMs,
            framesAtLearningStart = framesAtLearningStart,
        )
}
