package com.mcarplay.app.carlife

/**
 * 把接收端日夜模式串行、去重地交给一条 CarLife 会话。
 *
 * CarWith 在 VIDEO_RUNNING 前还没有可切换的投屏界面，因此先记住目标值，等视频初始化完成后
 * 再发送。每条 CarLife 会话使用独立实例：重连后即使模式值没变，也会向新会话补发一次。
 */
internal class CarLifeNightModeRelay(
    private val ready: () -> Boolean,
    private val send: (Boolean) -> Boolean,
    private val log: (String) -> Unit,
) {
    private var desired: Boolean? = null
    private var attempted: Boolean? = null
    private var applied: Boolean? = null

    @Synchronized
    fun observe(night: Boolean) {
        if (desired == night) return
        desired = night
        if (ready()) {
            emitLocked()
        } else {
            log("CARLIFE: 记录车机日夜模式=${label(night)}，CarWith 视频未就绪，等待同步")
        }
    }

    @Synchronized
    fun onVideoReady() {
        emitLocked()
    }

    private fun emitLocked() {
        if (!ready()) return
        val target = desired ?: return
        if (applied == target || attempted == target) return
        attempted = target
        if (send(target)) {
            applied = target
            log("CARLIFE: 车机日夜模式=${label(target)} → 主题切换 0x18078 已发送（未等画面回执）")
        } else {
            log("CARLIFE: 车机日夜模式=${label(target)} → 主题切换 0x18078 发送失败，CarWith 外观保持原状")
        }
    }

    private fun label(night: Boolean): String = if (night) "夜间" else "日间"
}
