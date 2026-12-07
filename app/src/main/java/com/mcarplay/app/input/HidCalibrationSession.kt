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
    private val idleByScope = HashMap<String, ByteArray>()
    private val activeCalibratedScopes = HashSet<String>()
    private val defaultDecoderActiveScopes = HashSet<String>()
    private val edgesByScope = HashMap<String, MediaKeyEdge>()

    private var monitoring = false
    private var learningAction: CalibratedAction? = null
    private var pendingPress: RawHidFrame? = null
    private var pendingPressIdentity: String = ""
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
                idleByScope.clear()
                edgesByScope.clear()
                activeCalibratedScopes.clear()
                defaultDecoderActiveScopes.clear()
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
            pendingPressIdentity = ""
            learningStartMs = nowMs
            framesAtLearningStart = airplayFrames + iap2Frames
            lastMatchedActions = emptyList()
            edgesByScope.clear()
            activeCalibratedScopes.clear()
            defaultDecoderActiveScopes.clear()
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
            idleByScope.clear()
            edgesByScope.clear()
            activeCalibratedScopes.clear()
            defaultDecoderActiveScopes.clear()
        }
    }

    /**
     * 轮询脉冲型按键学习超时：收到按下帧后若在 [PULSE_FINALIZE_MS] 内未收到松开帧，
     * 按最近记录的同作用域基线（或补带 Report ID 前缀的空闲基线）直接落盘规则。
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

            val base = idleByScope[press.reportScopeKey()] ?: syntheticIdleBaseline(press)
            val pressIdentity = pendingPressIdentity.ifBlank { receiverIdentity }
            if (HidCalibrationMemory.isPersistableIdentity(pressIdentity)) {
                learned = HidKeyCalibration.inferRule(action, press, base)
                if (learned != null) {
                    HidCalibrationMemory.saveRule(context, pressIdentity, learned!!)
                    lastMatchedActions = listOf(action)
                }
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

            val scope = frame.reportScopeKey()
            val idleFrame = isIdleFrame(frame, idleByScope[scope])
            if (isIdleFrame(frame, null)) {
                idleByScope[scope] = frame.bytes.copyOf()
            }

            val currentLearn = learningAction
            if (currentLearn != null) {
                if (frame.isTouchDevice) {
                    return HidCalibrationResult.Intercepted
                }
                val press = pendingPress
                if (press == null) {
                    if (!idleFrame) {
                        pendingPress = frame
                        pendingPressIdentity = receiverIdentity
                    }
                } else if (pendingPressIdentity == receiverIdentity &&
                    press.reportScopeKey() == scope &&
                    !frame.bytes.contentEquals(press.bytes)
                ) {
                    // 收到同一（设备源 + 长度 + Report ID）的释放/变化帧，以此作为基线推断精确规则并立即完成学习。
                    idleByScope[scope] = frame.bytes.copyOf()
                    if (HidCalibrationMemory.isPersistableIdentity(receiverIdentity)) {
                        learnedRule = HidKeyCalibration.inferRule(currentLearn, press, frame.bytes)
                        if (learnedRule != null) {
                            HidCalibrationMemory.saveRule(context, receiverIdentity, learnedRule!!)
                            lastMatchedActions = listOf(currentLearn)
                        }
                    }
                    clearLearningLocked()
                }
                result = HidCalibrationResult.Intercepted
                if (monitoring) {
                    snapshotToNotify = buildSnapshotLocked()
                    targets = listeners.toList()
                }
            } else {
                // 触摸帧是 HID 热路径且永远不会命中按键校准规则，不读取持久化缓存。
                val profile =
                    if (frame.isTouchDevice) {
                        HidCalibrationMemory.Profile()
                    } else {
                        HidCalibrationMemory.load(context, receiverIdentity)
                    }
                val matchedRules =
                    if (profile.isEmpty) emptyList() else profile.rules.filter { it.matches(frame) }
                val matched = matchedRules.map { it.action }.distinct()
                if (matched.isNotEmpty()) {
                    activeCalibratedScopes += scope
                    val edge = edgesByScope.getOrPut(scope) { MediaKeyEdge() }
                    val firedIds = edge.onReport(matched.map { it.ordinal + 1 }, frame.uptimeMs)
                    val firedActions = firedIds.mapNotNull { id -> CalibratedAction.entries.getOrNull(id - 1) }
                    if (shouldRecordStats) {
                        lastMatchedActions = matched
                    }
                    val residualReport = computeResidualReportLocked(frame, matchedRules, scope)
                    result = HidCalibrationResult.Handled(firedActions, residualReport)
                } else if (activeCalibratedScopes.remove(scope)) {
                    edgesByScope[scope]?.onReport(emptyList(), frame.uptimeMs)
                    val hadDefault = defaultDecoderActiveScopes.remove(scope)
                    if (shouldRecordStats) {
                        lastMatchedActions = emptyList()
                    }
                    // 只有确认为空闲/释放帧（全 0 或 Report ID + 全 0 负载）时才吞掉释放沿；
                    // 若紧接着收到未校准按键报文，记录默认活跃作用域后返回 PassThrough 交给默认解析器；
                    // 若默认解码器此前曾收到未校准/残留按住帧，透传一帧释放让默认边沿同步松开。
                    result =
                        if (idleFrame) {
                            if (hadDefault) {
                                HidCalibrationResult.Handled(emptyList(), frame.bytes.copyOf())
                            } else {
                                HidCalibrationResult.Handled(emptyList())
                            }
                        } else {
                            if (!profile.isEmpty && !frame.isTouchDevice) {
                                defaultDecoderActiveScopes += scope
                            }
                            HidCalibrationResult.PassThrough
                        }
                } else {
                    if (!profile.isEmpty && !frame.isTouchDevice) {
                        if (idleFrame) {
                            defaultDecoderActiveScopes.remove(scope)
                        } else {
                            defaultDecoderActiveScopes += scope
                        }
                    }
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
            idleByScope.clear()
            activeCalibratedScopes.clear()
            defaultDecoderActiveScopes.clear()
            edgesByScope.clear()
            monitoring = false
            clearLearningLocked()
            airplayFrames = 0
            iap2Frames = 0
            lastFrame = null
            lastMatchedActions = emptyList()
        }
    }

    private fun computeResidualReportLocked(
        frame: RawHidFrame,
        matchedRules: List<HidKeyRule>,
        scope: String,
    ): ByteArray? {
        if (matchedRules.any { it.matchType != HidMatchType.BIT_MASK }) {
            return if (defaultDecoderActiveScopes.remove(scope)) idleReportForLocked(frame, scope) else null
        }
        val masked = frame.bytes.copyOf()
        for (rule in matchedRules) {
            if (rule.byteIndex in masked.indices) {
                masked[rule.byteIndex] = (masked[rule.byteIndex].toInt() and rule.maskOrValue.inv()).toByte()
            }
        }
        val maskedIsIdle = isIdleBytes(masked, frame.hasReportIdPrefix, idleByScope[scope])
        return if (!maskedIsIdle) {
            defaultDecoderActiveScopes += scope
            masked
        } else if (defaultDecoderActiveScopes.remove(scope)) {
            masked
        } else {
            null
        }
    }

    private fun idleReportForLocked(
        frame: RawHidFrame,
        scope: String,
    ): ByteArray = idleByScope[scope]?.copyOf() ?: syntheticIdleBaseline(frame) ?: ByteArray(frame.bytes.size)

    private fun isIdleFrame(
        frame: RawHidFrame,
        knownIdle: ByteArray?,
    ): Boolean = isIdleBytes(frame.bytes, frame.hasReportIdPrefix, knownIdle)

    private fun isIdleBytes(
        bytes: ByteArray,
        hasReportIdPrefix: Boolean,
        knownIdle: ByteArray?,
    ): Boolean {
        if (knownIdle != null && knownIdle.contentEquals(bytes)) return true
        return if (hasReportIdPrefix && bytes.size >= 2) {
            (1 until bytes.size).all { bytes[it].toInt() == 0 }
        } else {
            bytes.all { it.toInt() == 0 }
        }
    }

    private fun syntheticIdleBaseline(press: RawHidFrame): ByteArray? {
        if (!press.hasReportIdPrefix || press.bytes.size < 2) return null
        return ByteArray(press.bytes.size).also { it[0] = press.bytes[0] }
    }

    private fun clearLearningLocked() {
        learningAction = null
        pendingPress = null
        pendingPressIdentity = ""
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
