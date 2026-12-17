package com.mcarplay.app.carlife

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
    enum class Decision { REQUEST, DEFER, IGNORE }

    private var deferred = false
    private var readyRequests = 0
    private var blockedAfterRequest = false
    private var lastRequestAtMs: Long? = null
    private var finished = false

    /** 连接失败/附着无视频等入口需要信号；锁屏或 Doze 下仅记录延迟，不请求。 */
    fun onEntryNeeded(
        nowMs: Long,
        state: EntryPowerState,
    ): Decision {
        if (finished) return Decision.IGNORE
        if (!state.canRequestEntry) {
            if (readyRequests > 0) {
                blockedAfterRequest = true
                return Decision.IGNORE
            }
            if (deferred) return Decision.IGNORE
            deferred = true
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
            if (readyRequests > 0) blockedAfterRequest = true
            return Decision.IGNORE
        }
        if (deferred) {
            if (readyRequests >= maxReadyRequests) return Decision.IGNORE
            return request(nowMs)
        }
        if (!blockedAfterRequest || readyRequests >= maxReadyRequests) return Decision.IGNORE
        val last = lastRequestAtMs
        if (last != null && nowMs - last < minRetryIntervalMs) return Decision.IGNORE
        return request(nowMs)
    }

    private fun request(nowMs: Long): Decision {
        readyRequests++
        lastRequestAtMs = nowMs
        deferred = false
        blockedAfterRequest = false
        return Decision.REQUEST
    }

    /** 七口已就绪：清除待发的入口请求；附着后无视频仍可按旧流程补请求一次。 */
    fun onPortsConnected() {
        deferred = false
        blockedAfterRequest = false
    }

    /** 会话停止：本会话不再请求入口。 */
    fun finish() {
        finished = true
        deferred = false
        blockedAfterRequest = false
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
}
