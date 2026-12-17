package com.mcarplay.app.architecture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 熄屏保活的电源契约（issue #301）：
 *  - 推流两条入口都必须真正开启「常亮+暗幕」会话态，避免系统自动息屏后依赖长时唤醒锁；
 *  - 服务不得再持无超时的 `CarPlaySender:session` 唤醒锁，统一走限时租约。
 */
class SessionPowerContractTest {
    private val controller =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    private val service =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("service/CarPlayService.kt").readText()).code
    private val wakeLock =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("service/SessionWakeLock.kt").readText()).code

    @Test
    fun bothStreamingStartPathsActivateDimmerSession() {
        val dashboardBody =
            controller
                .substringAfter("override fun startDashboardVideo(")
                .substringBefore("override fun markCarWithStage", "")
        assertTrue("自绘投屏推流开始必须开启暗幕/常亮会话态", dashboardBody.contains("ScreenDimmer.setSessionActive(true)"))

        val carWithBody =
            controller
                .substringAfter("override fun onCarWithVideoStarted(")
                .substringBefore("override fun onVideoReady", "")
        assertTrue("CarWith 推流开始必须开启暗幕/常亮会话态", carWithBody.contains("ScreenDimmer.setSessionActive(true)"))
    }

    @Test
    fun serviceUsesBoundedSessionWakeLockInsteadOfUnboundedAcquire() {
        assertTrue("CarPlayService 必须委托 SessionWakeLock", service.contains("SessionWakeLock("))
        assertFalse("服务不得再直接持无超时唤醒锁", service.contains("acquire()"))
        assertFalse("唤醒锁标签应集中由 SessionWakeLock 持有", service.contains("CarPlaySender:session"))
        assertTrue("续期必须带明确超时", wakeLock.contains("acquire(timeoutMs: Long)"))
        assertTrue("必须定义有限的持锁超时", wakeLock.contains("WAKE_LOCK_TIMEOUT_MS"))
        assertTrue("必须在超时前续期", wakeLock.contains("RENEW_INTERVAL_MS"))
    }
}
