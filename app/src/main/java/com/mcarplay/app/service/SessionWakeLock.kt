package com.mcarplay.app.service

/**
 * 会话期间的 CPU 唤醒锁租约。
 *
 * 旧实现从服务启动到销毁一直持有无超时的 `CarPlaySender:session` PARTIAL_WAKE_LOCK。
 * HyperOS 资源监控会在息屏后台长期持锁后结束进程（退出记录
 * `description=UserDefined:MiResMonitor:wakelock`，issue #301）；电池优化豁免、前台服务
 * 与最近任务锁定都挡不住。现在改为按需租约：
 *
 *  - 仅在服务活跃且系统非交互（真实熄屏）时持锁；亮屏或「常亮+暗幕」保持系统交互时，
 *    屏幕本身维持 CPU 唤醒，不持应用唤醒锁；
 *  - 每次持锁带明确超时，到期前释放并重新建立新锁，避免同一把锁无限期累计；
 *  - 服务销毁或恢复交互时立即释放；进程异常时最多只持有 [WAKE_LOCK_TIMEOUT_MS]。
 */
internal class SessionWakeLock(
    private val ports: SessionWakeLockPorts,
) {
    private val lock = Any()
    private var active = false
    private var generation = 0L
    private var cancelRenewal: (() -> Unit)? = null
    private var unregisterScreenState: (() -> Unit)? = null

    fun start() {
        synchronized(lock) {
            if (active) return
            active = true
        }
        val unregister = ports.registerScreenStateListener { refresh() }
        synchronized(lock) {
            if (!active) {
                unregister?.invoke()
                return
            }
            unregisterScreenState = unregister
        }
        refresh()
    }

    fun stop() {
        val cancel: (() -> Unit)?
        val unregister: (() -> Unit)?
        val released: Boolean
        synchronized(lock) {
            active = false
            generation++
            cancel = cancelRenewal
            cancelRenewal = null
            unregister = unregisterScreenState
            unregisterScreenState = null
            released = ports.isHeld()
            if (released) ports.release()
        }
        cancel?.invoke()
        unregister?.invoke()
        if (released) ports.log("POWER: CPU 唤醒锁已释放（服务停止）")
    }

    private fun refresh(expectedGeneration: Long? = null) {
        var message: String? = null
        synchronized(lock) {
            if (!active) return
            if (expectedGeneration != null && generation != expectedGeneration) return
            generation++
            val currentGeneration = generation
            cancelRenewal?.invoke()
            cancelRenewal = null
            if (ports.isInteractive()) {
                if (ports.isHeld()) {
                    ports.release()
                    message = "POWER: CPU 唤醒锁已释放（屏幕交互/常亮，无需持锁）"
                }
            } else {
                val renewing = ports.isHeld()
                if (renewing) ports.release()
                val acquired = ports.acquire(WAKE_LOCK_TIMEOUT_MS)
                message =
                    when {
                        !acquired -> "POWER: CPU 唤醒锁获取失败（息屏保持连接可能受影响）"
                        renewing -> "POWER: CPU 唤醒锁已续期（息屏保持连接，timeoutMs=$WAKE_LOCK_TIMEOUT_MS）"
                        else -> "POWER: CPU 唤醒锁已持（息屏保持连接，timeoutMs=$WAKE_LOCK_TIMEOUT_MS）"
                    }
                cancelRenewal =
                    ports.schedule(RENEW_INTERVAL_MS) {
                        refresh(expectedGeneration = currentGeneration)
                    }
            }
        }
        message?.let(ports::log)
    }

    internal companion object {
        const val WAKE_LOCK_TAG = "CarPlaySender:session"
        const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        const val RENEW_INTERVAL_MS = 5 * 60 * 1000L
    }
}

internal interface SessionWakeLockPorts {
    fun isInteractive(): Boolean

    fun acquire(timeoutMs: Long): Boolean

    fun release()

    fun isHeld(): Boolean

    fun schedule(
        delayMs: Long,
        task: () -> Unit,
    ): () -> Unit

    fun registerScreenStateListener(onScreenStateChanged: () -> Unit): (() -> Unit)?

    fun log(message: String)
}
