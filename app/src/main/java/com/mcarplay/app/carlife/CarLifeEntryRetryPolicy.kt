package com.mcarplay.app.carlife

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/** 当前影响 CarWith 入口能否生效的电源状态快照。 */
internal data class EntryPowerState(
    val interactive: Boolean,
    val keyguardLocked: Boolean,
    val deviceIdle: Boolean,
) {
    /** 亮屏、已解锁且不在 Doze 时才发起入口请求；未知字段按允许处理。 */
    val canRequestEntry: Boolean
        get() = interactive && !keyguardLocked && !deviceIdle

    companion object {
        fun read(context: Context): EntryPowerState {
            val power = runCatching { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
            val keyguard = runCatching { context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager }.getOrNull()
            return EntryPowerState(
                interactive = runCatching { power?.isInteractive }.getOrNull() ?: true,
                keyguardLocked = runCatching { keyguard?.isKeyguardLocked }.getOrNull() ?: false,
                deviceIdle = runCatching { power?.isDeviceIdleMode }.getOrNull() ?: false,
            )
        }
    }
}

/**
 * CarWith 入口请求的运行时门槛（G2）：锁屏或 Doze 下不浪费一次性入口请求，电源状态恢复后补请求。
 *
 * 旧实现只在第一次 7240 失败时请求一次；入口若在锁屏 + Doze 时被系统/锁屏状态吞掉，解锁后
 * 也不会重试。这里把“请求入口”延后到真正可用的电源状态，同时保留原来的防重入与一次性语义：
 * 同一段可用状态只请求一次，每个会话最多 [maxReadyRequests] 次，且两次之间至少间隔
 * [minRetryIntervalMs]。七口就绪或会话结束后不再请求。
 */
internal class CarLifeEntryRetryPolicy(
    private val minRetryIntervalMs: Long = DEFAULT_RETRY_INTERVAL_MS,
    private val maxReadyRequests: Int = MAX_READY_REQUESTS,
) {
    enum class Decision {
        REQUEST,

        /** 已附着七口但无视频的延迟补请求在解锁/退出 Doze 后仍允许发出一次，不受 portsConnected 复核拦截。 */
        REQUEST_ATTACHED_DEFERRED,
        DEFER,
        IGNORE,
        RETRY_LATER,
    }

    private var deferred = false
    private var readyRequests = 0
    private var blockedAfterRequest = false
    private var lastRequestAtMs: Long? = null
    private var previousRequestAtMs: Long? = null
    private var pendingRetryAtMs: Long? = null
    private var portsConnected = false
    private var finished = false

    /** 连接失败/附着无视频等入口需要信号；锁屏或 Doze 下仅记录延迟，不请求。 */
    fun onEntryNeeded(
        nowMs: Long,
        state: EntryPowerState,
    ): Decision {
        if (finished) return Decision.IGNORE
        if (!state.canRequestEntry) {
            if (readyRequests > 0) {
                if (!portsConnected) blockedAfterRequest = true
                return Decision.IGNORE
            }
            if (deferred) return Decision.IGNORE
            deferred = true
            pendingRetryAtMs = null
            return Decision.DEFER
        }
        if (readyRequests > 0) return Decision.IGNORE
        return request(nowMs)
    }

    /** 收到亮屏/解锁/Doze 变化广播后重新评估：释放推迟的请求或补一次受限重试。 */
    fun onPowerStateChanged(
        nowMs: Long,
        state: EntryPowerState,
    ): Decision {
        if (finished) return Decision.IGNORE
        if (!state.canRequestEntry) {
            pendingRetryAtMs = null
            if (readyRequests > 0 && !portsConnected) blockedAfterRequest = true
            return Decision.IGNORE
        }
        if (deferred) {
            pendingRetryAtMs = null
            if (readyRequests >= maxReadyRequests) return Decision.IGNORE
            return request(nowMs, attachedDeferred = portsConnected)
        }
        // 七口已就绪后不再因普通电源迁移/补请求重试；附着无视频的新延迟请求由 deferred 分支处理。
        if (portsConnected || !blockedAfterRequest) {
            pendingRetryAtMs = null
            return Decision.IGNORE
        }
        if (readyRequests >= maxReadyRequests) {
            pendingRetryAtMs = null
            blockedAfterRequest = false
            return Decision.IGNORE
        }
        val last = lastRequestAtMs
        if (last != null && nowMs - last < minRetryIntervalMs) {
            if (pendingRetryAtMs == null) {
                pendingRetryAtMs = last + minRetryIntervalMs
                return Decision.RETRY_LATER
            }
            if (nowMs < (pendingRetryAtMs ?: nowMs)) return Decision.IGNORE
            pendingRetryAtMs = null
            return request(nowMs)
        }
        pendingRetryAtMs = null
        return request(nowMs)
    }

    /** 节流定时器到期：即使期间没有新的电源广播，也补发这次 ready 重试。 */
    fun onRetryTimerFired(
        nowMs: Long,
        state: EntryPowerState,
    ): Decision {
        if (finished) return Decision.IGNORE
        if (!state.canRequestEntry) {
            if (readyRequests > 0 && !portsConnected) blockedAfterRequest = true
            return Decision.IGNORE
        }
        if (deferred) {
            pendingRetryAtMs = null
            if (readyRequests >= maxReadyRequests) return Decision.IGNORE
            return request(nowMs, attachedDeferred = portsConnected)
        }
        val pending = pendingRetryAtMs
        if (portsConnected || !blockedAfterRequest || pending == null) return Decision.IGNORE
        if (nowMs < pending) return Decision.RETRY_LATER
        pendingRetryAtMs = null
        if (readyRequests >= maxReadyRequests) {
            blockedAfterRequest = false
            return Decision.IGNORE
        }
        return request(nowMs)
    }

    fun pendingRetryDelayMs(nowMs: Long): Long? = pendingRetryAtMs?.let { (it - nowMs).coerceAtLeast(0L) }

    /** 供请求执行阶段在锁内复核：决策后七口可能已就绪，普通重试不能再补发入口。 */
    val isPortsConnected: Boolean
        get() = portsConnected

    /** 已消耗的 ready 请求预算，供拒绝路径的退回逻辑测试。 */
    internal val readyRequestCount: Int
        get() = readyRequests

    private fun request(
        nowMs: Long,
        attachedDeferred: Boolean = false,
    ): Decision {
        readyRequests++
        previousRequestAtMs = lastRequestAtMs
        lastRequestAtMs = nowMs
        deferred = false
        blockedAfterRequest = false
        pendingRetryAtMs = null
        return if (attachedDeferred) Decision.REQUEST_ATTACHED_DEFERRED else Decision.REQUEST
    }

    /** 七口已就绪：清除待发的入口请求；附着后无视频仍可按旧流程补请求一次。 */
    fun onPortsConnected() {
        portsConnected = true
        deferred = false
        blockedAfterRequest = false
        pendingRetryAtMs = null
    }

    /** 视频已到达：附着无视频的延迟补请求不再成立，之后解锁/退出 Doze 不应再补请求。 */
    fun onVideoArrived() {
        deferred = false
        pendingRetryAtMs = null
        blockedAfterRequest = false
    }

    /**
     * 决策已消耗一次预算但在执行阶段被拒绝（决策后七口恰好就绪）：
     * 退回预算与上一次请求时间，避免无谓占用每会话上限。
     */
    fun refundReadyRequest() {
        if (readyRequests <= 0) return
        readyRequests--
        lastRequestAtMs = previousRequestAtMs
    }

    /** 会话停止：本会话不再请求入口。 */
    fun finish() {
        finished = true
        deferred = false
        blockedAfterRequest = false
        pendingRetryAtMs = null
        previousRequestAtMs = null
    }

    companion object {
        const val DEFAULT_RETRY_INTERVAL_MS = 3_000L
        const val MAX_READY_REQUESTS = 2
    }
}

/**
 * 入口请求阶段监听亮屏/解锁/Doze 变化；回调发生在主线程，调用方必须转到后台再执行入口请求。
 * 与 [ScreenLockMonitor] 独立注册，因为入口请求发生在推流开始之前。
 */
internal object CarLifeEntryPowerWatcher {
    private val actions =
        arrayOf(
            Intent.ACTION_SCREEN_OFF,
            Intent.ACTION_SCREEN_ON,
            Intent.ACTION_USER_PRESENT,
            PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED,
        )

    fun register(
        context: Context,
        onPowerWake: () -> Unit,
    ): AutoCloseable? {
        val app = context.applicationContext ?: context
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    ctx: Context,
                    intent: Intent,
                ) {
                    if (intent.action in actions) onPowerWake()
                }
            }
        return runCatching {
            app.registerReceiver(
                receiver,
                IntentFilter().apply { actions.forEach(::addAction) },
            )
            AutoCloseable { runCatching { app.unregisterReceiver(receiver) } }
        }.getOrNull()
    }

    /** 节流到期调度：主线程 Handler 只负责触发，调用方仍把入口请求转到后台。 */
    fun scheduleRetry(
        delayMs: Long,
        work: () -> Unit,
    ): AutoCloseable {
        val handler = Handler(Looper.getMainLooper())
        val runnable = Runnable { work() }
        handler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
        return AutoCloseable { handler.removeCallbacks(runnable) }
    }
}
