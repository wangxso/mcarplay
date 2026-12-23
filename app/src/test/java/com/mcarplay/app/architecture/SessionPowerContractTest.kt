package com.mcarplay.app.architecture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 熄屏保活的电源契约（issue #301）：
 *  - 推流两条入口都必须真正开启「常亮+暗幕」会话态；
 *  - 「息屏不持 CPU 唤醒锁」是默认关闭的实验开关：开启时 `CarPlayService` 跳过 CPU 唤醒锁，
 *    关闭时保留既有 `CarPlaySender:session` 基线。
 */
class SessionPowerContractTest {
    private val controllerScan =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText())
    private val controller = controllerScan.code
    private val serviceScan =
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("service/CarPlayService.kt").readText())
    private val service = serviceScan.code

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
    fun alwaysOnSwitchKeepsDimmerSessionWhenDisabled() {
        val activity = SourceTree.scan("MainActivity.kt").code
        val switchBody =
            activity
                .substringAfter("switchAlwaysOn.setOnCheckedChangeListener")
                .substringBefore("switchAutoPlayMusic.isChecked")
                // UI 链式调用跨行书写，归一化空白后再匹配调用
                .replace(Regex("\\s+"), "")
        assertTrue("关闭「常亮+暗幕」必须调用 ScreenDimmer.disableDim() 保留会话态", switchBody.contains("ScreenDimmer.disableDim()"))
        assertFalse("关闭设置不得用 ScreenDimmer.detach() 清掉进行中的会话态", switchBody.contains("ScreenDimmer.detach()"))
    }

    @Test
    fun noSessionWakeLockExperimentGatesTheSessionCpuWakeLock() {
        val acquireBody =
            service
                .substringAfter("private fun acquireLocks()")
                .substringBefore("private fun releaseLocks()")
        assertTrue("取锁路径必须读取默认关闭的实验开关", acquireBody.contains("CompatibilityPrefs.experimentalNoSessionWakeLock("))
        assertTrue("实验开启时必须先于取锁返回", acquireBody.contains("if (noSessionWakeLock || wakeLock?.isHeld == true) return"))
        val skipIndex = acquireBody.indexOf("if (noSessionWakeLock || wakeLock?.isHeld == true) return")
        val acquireIndex = acquireBody.indexOf("newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)")
        assertTrue("跳过判断必须位于取锁之前", skipIndex >= 0 && acquireIndex > skipIndex)
        assertTrue("默认基线仍保留 CarPlaySender:session 锁标签", serviceScan.strings.contains("CarPlaySender:session"))
        assertTrue(
            "实验策略生效时必须有可检索的诊断行",
            serviceScan.strings.any { it.contains("POWER: 实验策略生效——息屏不持 CPU 唤醒锁") },
        )
    }
}
