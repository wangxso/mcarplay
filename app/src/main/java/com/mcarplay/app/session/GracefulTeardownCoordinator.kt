package com.mcarplay.app.session

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface GracefulTeardownTarget {
    val identity: Any

    val isSessionActive: Boolean

    fun quiesceOutput()

    fun stopOrderly(
        stepPauseMs: Long,
        requestTimeoutMs: Int,
    ): Boolean

    fun clearMarker()

    fun closeQuietly()

    fun abort() = closeQuietly()
}

/**
 * 进程级有界优雅断开协调器（用于 ShutdownHook 与 `CarPlayService.onDestroy`）。
 *
 * 设计约束：
 *  - 绝不获取控制器大锁，避免与正在持有控制器锁的线程发生死锁；
 *  - 将网络 I/O 放到独立守护线程执行，主线程崩溃或 `Service.onDestroy` 调用不会触发 `NetworkOnMainThreadException`；
 *  - 对同一会话目标严格幂等：并发重复触发会合并等待同一 `CountDownLatch`，超时后立即关闭 socket 并返回。
 */
internal class GracefulTeardownCoordinator(
    private val isDisconnecting: () -> Boolean,
    private val currentTarget: () -> GracefulTeardownTarget?,
    private val onBeforeStop: () -> Unit = {},
    private val stepPauseMs: Long = DEFAULT_STEP_PAUSE_MS,
    private val requestTimeoutMs: Int = DEFAULT_REQUEST_TIMEOUT_MS,
) {
    private val lock = Any()
    private var inFlightIdentity: Any? = null
    private var inFlightLatch: CountDownLatch? = null
    private var lastCompletedIdentity: Any? = null

    fun teardown(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        if (isDisconnecting()) return false
        val target = currentTarget() ?: return false
        if (!target.isSessionActive) return false
        val targetId = target.identity

        val latch: CountDownLatch
        val existingLatch: CountDownLatch?
        synchronized(lock) {
            if (lastCompletedIdentity === targetId) return false
            val currentLatch = inFlightLatch
            if (inFlightIdentity === targetId && currentLatch != null) {
                existingLatch = currentLatch
                latch = currentLatch
            } else {
                existingLatch = null
                latch = CountDownLatch(1)
                inFlightIdentity = targetId
                inFlightLatch = latch
            }
        }
        if (existingLatch != null) {
            awaitQuietly(existingLatch, timeoutMs)
            return false
        }

        val timedOut = AtomicBoolean(false)
        var confirmed = false
        val worker =
            Thread(
                {
                    try {
                        runCatching { onBeforeStop() }
                        runCatching { target.quiesceOutput() }
                        confirmed = runCatching { target.stopOrderly(stepPauseMs, requestTimeoutMs) }.getOrDefault(false)
                        if (confirmed && !timedOut.get()) {
                            runCatching { target.clearMarker() }
                        }
                    } finally {
                        runCatching { target.closeQuietly() }
                        synchronized(lock) {
                            if (inFlightIdentity === targetId) {
                                inFlightIdentity = null
                                inFlightLatch = null
                            }
                            lastCompletedIdentity = targetId
                        }
                        latch.countDown()
                    }
                },
                "graceful-teardown",
            ).apply { isDaemon = true }

        try {
            worker.start()
        } catch (error: Throwable) {
            synchronized(lock) {
                if (inFlightIdentity === targetId) {
                    inFlightIdentity = null
                    inFlightLatch = null
                }
            }
            latch.countDown()
            runCatching { target.closeQuietly() }
            return false
        }

        val completed = awaitQuietly(latch, timeoutMs)
        if (!completed) {
            timedOut.set(true)
            runCatching { target.abort() }
            worker.interrupt()
        }
        return completed && confirmed
    }

    private fun awaitQuietly(
        latch: CountDownLatch,
        timeoutMs: Long,
    ): Boolean =
        try {
            latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 750L
        const val DEFAULT_STEP_PAUSE_MS = 80L
        const val DEFAULT_REQUEST_TIMEOUT_MS = 150
    }
}
