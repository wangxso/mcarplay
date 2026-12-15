package com.mcarplay.app.audio

import java.io.IOException
import java.net.PortUnreachableException
import java.util.Locale

internal enum class SyncFailureKind {
    /** 接收端对目标端口回 ICMP port unreachable / ECONNREFUSED：端口未监听。 */
    PORT_REFUSED,

    /** 短暂网络错误（路由/网卡抖动等），仍按原有宽限期处理。 */
    TRANSIENT,
}

internal fun classifySyncFailure(error: IOException): SyncFailureKind =
    if (isPortRefused(error)) SyncFailureKind.PORT_REFUSED else SyncFailureKind.TRANSIENT

private fun isPortRefused(error: Throwable): Boolean {
    val seen = HashSet<Throwable>()
    var current: Throwable? = error
    while (current != null && seen.add(current)) {
        if (current is PortUnreachableException) return true
        val message = current.message.orEmpty().lowercase(Locale.US)
        if (
            message.contains("econnrefused") ||
            message.contains("connection refused") ||
            message.contains("port unreachable") ||
            message.contains("portunreachable")
        ) {
            return true
        }
        current = current.cause
    }
    return false
}

/**
 * 音频同步包（controlPort）的发送失败状态机。
 *
 * connected UDP 套接字在接收端未监听 controlPort 时，会由下一次 `send` 抛出
 * PortUnreachableException / ECONNREFUSED（ICMP port unreachable）。旧实现把它当普通
 * 短暂失败，每秒重试一次，并在交替的 ICMP 反馈里反复误报「发送已恢复」。
 *
 * 现在区分：
 *  - 短暂网络错误（[SyncFailureKind.TRANSIENT]）：保持原宽限期重试；恢复时仍返回
 *    [Outcome.TransientRecovered]（日志保留「同步包发送已恢复（丢 N 个）」）。
 *  - 端口拒绝（[SyncFailureKind.PORT_REFUSED]）：进入 [State.DEGRADED]，只由
 *    [Outcome.EnteredDegraded] 通知调用方记录一次清晰诊断；重试间隔按
 *    1s → 2s → 5s → 10s → 30s 渐进退避，稳定拒绝后封顶 30s。
 *    由于 UDP `send` 成功并不代表接收端真的收到（ICMP 会在下次 send 才上报），降级期间
 *    需要连续 [degradedConfirmations] 次成功探测才退出降级，避免单次假成功导致日志刷屏。
 *
 * 纯逻辑，时间由调用方传入（毫秒），可直接单测。
 */
internal class SyncSendPolicy(
    private val graceMillis: Long = DEFAULT_GRACE_MILLIS,
    private val retryDelaysMillis: List<Long> = DEFAULT_RETRY_DELAYS_MILLIS,
    private val degradedConfirmations: Int = DEFAULT_DEGRADED_CONFIRMATIONS,
) {
    init {
        require(graceMillis >= 0L) { "graceMillis must not be negative" }
        require(retryDelaysMillis.isNotEmpty() && retryDelaysMillis.all { it > 0L }) {
            "retryDelaysMillis must be a non-empty list of positive delays"
        }
        require(degradedConfirmations >= 1) { "degradedConfirmations must be positive" }
    }

    enum class State { NORMAL, TRANSIENT_FAILING, DEGRADED }

    sealed interface Outcome {
        /** 正常成功，无需日志。 */
        data object None : Outcome

        /** 短暂网络错误后恢复：日志保留原有「已恢复」语义。 */
        data class TransientRecovered(
            val dropped: Int,
        ) : Outcome

        /** 降级后的端口恢复响应（连续确认成功）。 */
        data class DegradedRecovered(
            val retries: Long,
        ) : Outcome

        /** 短暂失败仍在宽限期内，调用方照常等待后重试。 */
        data class TransientRetry(
            val firstFailure: Boolean,
        ) : Outcome

        /** 宽限期耗尽，调用方应停止同步包发送。 */
        data object GiveUp : Outcome

        /** 首次判定为 controlPort 被拒绝：调用方记录一次降级诊断，并按 delayMillis 退避。 */
        data class EnteredDegraded(
            val delayMillis: Long,
        ) : Outcome

        /** 降级中的退避重试失败，保持静默；delayMillis 为下一次重试间隔。 */
        data class RetryDegraded(
            val retries: Long,
            val delayMillis: Long,
        ) : Outcome

        /** 降级中收到一次成功探测，等待下一次确认。 */
        data class DegradedConfirm(
            val consecutive: Int,
        ) : Outcome
    }

    var state: State = State.NORMAL
        private set

    var degradedRetries: Long = 0L
        private set

    /** 首次进入降级后的重试间隔（默认 1s）。 */
    val initialRetryIntervalMillis: Long
        get() = retryDelaysMillis.first()

    /** 渐进退避封顶后的重试间隔（默认 30s）。 */
    val maxRetryIntervalMillis: Long
        get() = retryDelaysMillis.last()

    private var failingSince = 0L
    private var dropped = 0
    private var degradedSuccesses = 0

    fun onSuccess(): Outcome =
        when (state) {
            State.NORMAL -> Outcome.None
            State.TRANSIENT_FAILING -> {
                val lost = dropped
                resetTransient()
                state = State.NORMAL
                Outcome.TransientRecovered(lost)
            }
            State.DEGRADED -> {
                degradedSuccesses++
                if (degradedSuccesses >= degradedConfirmations) {
                    val retries = degradedRetries
                    degradedSuccesses = 0
                    degradedRetries = 0
                    state = State.NORMAL
                    Outcome.DegradedRecovered(retries)
                } else {
                    Outcome.DegradedConfirm(degradedSuccesses)
                }
            }
        }

    fun onFailure(
        error: IOException,
        nowMillis: Long,
    ): Outcome {
        val kind = classifySyncFailure(error)
        return when (state) {
            State.NORMAL -> {
                if (kind == SyncFailureKind.PORT_REFUSED) {
                    enterDegraded()
                } else {
                    state = State.TRANSIENT_FAILING
                    failingSince = nowMillis
                    dropped = 1
                    if (nowMillis - failingSince < graceMillis) {
                        Outcome.TransientRetry(firstFailure = true)
                    } else {
                        resetTransient()
                        state = State.NORMAL
                        Outcome.GiveUp
                    }
                }
            }
            State.TRANSIENT_FAILING -> {
                if (kind == SyncFailureKind.PORT_REFUSED) {
                    resetTransient()
                    enterDegraded()
                } else {
                    dropped++
                    if (nowMillis - failingSince < graceMillis) {
                        Outcome.TransientRetry(firstFailure = false)
                    } else {
                        state = State.NORMAL
                        dropped = 0
                        Outcome.GiveUp
                    }
                }
            }
            State.DEGRADED -> {
                degradedSuccesses = 0
                degradedRetries++
                Outcome.RetryDegraded(degradedRetries, retryDelayFor(degradedRetries))
            }
        }
    }

    private fun enterDegraded(): Outcome {
        state = State.DEGRADED
        degradedRetries = 0
        degradedSuccesses = 0
        return Outcome.EnteredDegraded(retryDelaysMillis.first())
    }

    private fun retryDelayFor(retries: Long): Long {
        val index = minOf(retries, (retryDelaysMillis.size - 1).toLong()).toInt()
        return retryDelaysMillis[index]
    }

    private fun resetTransient() {
        dropped = 0
        failingSince = 0L
    }

    companion object {
        /** 与旧 [UdpSendGate] 相同：短暂网络错误宽限 3 秒。 */
        const val DEFAULT_GRACE_MILLIS = 3_000L

        /** 端口拒绝后的渐进退避间隔：1s → 2s → 5s → 10s → 30s 封顶。 */
        val DEFAULT_RETRY_DELAYS_MILLIS = listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L)

        /** UDP 单次成功不代表接收端收到；连续两次探测成功才退出降级。 */
        const val DEFAULT_DEGRADED_CONFIRMATIONS = 2
    }
}
