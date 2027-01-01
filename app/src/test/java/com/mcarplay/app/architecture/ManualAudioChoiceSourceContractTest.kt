package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCA-318 / #323：首页「车机侧声音」已开启时「启动连接」跳过重复弹窗。
 *
 * 行为判定由 [com.mcarplay.app.session.audioStartDecision] 单测覆盖；这里钉住
 * MainActivity 的接线、权限补授后的续跑路径，以及仅视频不申请投屏/录音权限。
 */
class ManualAudioChoiceSourceContractTest {
    private val activity: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("MainActivity.kt").readText()).code
    }
    private val controller: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()).code
    }
    private val service: String by lazy {
        KotlinSource.scan(SourceTree.mainKotlinFiles.getValue("service/CarPlayService.kt").readText()).code
    }

    @Test
    fun resumeConnectionChecksUsesTheConfirmedAudioChoiceInsteadOfAlwaysPrompting() {
        val resume = function(activity, "resumeConnectionChecks")
        requireOrder(
            resume,
            "ensureBluetoothReady {",
            "if (pendingDetectionTarget != null)",
            "beginWithAudio(enabled = true)",
            "} else if (!requestDashboardSignalPermission())",
            "continueWithChosenAudio()",
        )
        assertFalse("resumeConnectionChecks 不得再无条件弹出声音选择框", resume.contains("showAudioChoiceDialog()"))

        val continueWithChoice = function(activity, "continueWithChosenAudio")
        requireOrder(
            continueWithChoice,
            "val snapshot = SessionController.refreshSessionSnapshot()",
            "when (audioStartDecision(snapshot.audioSelection, snapshot.audioEnabled))",
            "AudioStartDecision.ASK -> showAudioChoiceDialog()",
            "AudioStartDecision.START_ENABLED -> beginWithAudio(enabled = true)",
            "AudioStartDecision.START_VIDEO_ONLY -> beginWithAudio(enabled = false)",
        )
    }

    @Test
    fun bluetoothWifiAndDashboardPermissionCallbacksResumeTheSameChoiceFlow() {
        val btPermission =
            propertySegment(activity, "private val permissionLauncher", "private val pendingStartAfterBtPermission")
        val wifiPermission =
            propertySegment(activity, "private val wifiPermissionLauncher", "private val externalHuPermissionLauncher")
        val dashboardPermission =
            propertySegment(activity, "private val dashboardSignalPermissionLauncher", "private val projectionLauncher")

        assertTrue("蓝牙权限授予后必须继续原流程", btPermission.contains("resumeConnectionChecks()"))
        assertTrue("Wi-Fi 权限授予后必须继续原流程", wifiPermission.contains("resumeConnectionChecks()"))
        assertTrue("仪表信号权限返回后必须继续原流程", dashboardPermission.contains("resumeConnectionChecks()"))
        assertFalse(
            "仪表信号权限返回后不得绕过已确认的音频选择直接弹窗",
            dashboardPermission.contains("showAudioChoiceDialog()"),
        )
    }

    @Test
    fun choiceDialogKeepsVideoOnlyEnableAndCancelWithoutRecordingOnCancel() {
        val dialog = function(activity, "showAudioChoiceDialog")
        requireOrder(
            dialog,
            "getString(R.string.ma_audio_video_only)",
            "beginWithAudio(enabled = false)",
            "getString(R.string.ma_audio_enable)",
            "beginWithAudio(enabled = true)",
        )
        val cancel =
            Regex("""DarkMessageDialog\.Action\(getString\(R\.string\.action_cancel\)\)\s*\{\s*}""")
        assertTrue("取消动作必须保持空操作（不启动、不记录选择）", cancel.containsMatchIn(dialog))
        assertFalse("弹窗动作不得绕过 beginWithAudio 直接写会话选择", dialog.contains("setAudioEnabledForSession"))
    }

    @Test
    fun videoOnlyNeverRequestsAudioProjectionAndEnabledCarWithNeedsNoCapturePermission() {
        val begin = function(activity, "beginWithAudio")
        requireOrder(
            begin,
            "SessionController.setAudioEnabledForSession(enabled)",
            "if (!enabled)",
            "continueConnectionChecks()",
            "return",
            "if (usesCarWith() || CarPlayService.mediaProjection != null)",
            "continueConnectionChecks()",
            "return",
            "pendingStartAfterProjection.set(true)",
            "requestAudioProjection()",
        )
        assertEquals("录音/投屏授权只能从开启声音的缺授权分支发起", 1, Regex("""requestAudioProjection\(""").findAll(begin).count())

        val abort = function(activity, "abortPendingAudioStart")
        assertTrue("音频授权被拒绝或超时后清除已选开启，允许再次选择仅视频", abort.contains("resetAudioSelectionForSession()"))
        assertTrue(abort.contains("pendingStartAfterProjection.getAndSet(false)"))
    }

    @Test
    fun homepageButtonPublishesEnabledChoiceAndReadyRowReadsItFromSnapshot() {
        val button =
            activity
                .substringAfter("btnAudio.setOnClickListener")
                .substringBefore("rowDim", missingDelimiterValue = activity)
        assertTrue(
            "首页「车机侧声音」按钮必须写入本次会话的开启选择",
            button.contains("SessionController.setAudioEnabledForSession(true)"),
        )
        val ready = function(activity, "updateReadyRow")
        assertTrue("连接准备行必须从会话快照读取开启状态", ready.contains("val enabled = snapshot.audioEnabled"))
    }

    @Test
    fun controllerKeepsUnsetAndVideoOnlyDistinctAndClearsAtSessionEnd() {
        val setter = function(controller, "setAudioEnabledForSession")
        assertTrue(setter.contains("AudioSelection.ENABLED"))
        assertTrue(setter.contains("AudioSelection.VIDEO_ONLY"))
        assertTrue(setter.contains("audioEnabledForSession = enabled"))

        val snapshot = function(controller, "createSessionSnapshot")
        assertTrue("会话快照必须带出本次音频选择", snapshot.contains("audioSelection = audioSelectionForSession"))

        val disconnect = function(controller, "disconnect")
        requireOrder(
            disconnect,
            "if (!preserveDetection) resetAudioSelectionForSession()",
            "retireSession(closeClient = false, preserveScreenSocket = true)",
        )
    }

    @Test
    fun automaticConnectionStillPreservesARunningSessionChoice() {
        assertTrue(service.contains("automaticAudioDefault(sessionRunning)"))
        assertTrue(service.contains("?.let { enabled -> SessionController.applyAutomaticAudioDefault(enabled) }"))
        assertFalse(
            "自动连接不得把默认静音记成用户明确选择的仅视频",
            service.contains("SessionController.setAudioEnabledForSession"),
        )
    }

    private fun propertySegment(
        source: String,
        start: String,
        end: String,
    ): String {
        val startAt = requireIndex(source, start, "找不到属性 $start")
        val endAt = requireIndex(source, end, "找不到属性边界 $end", startAt + start.length)
        return source.substring(startAt, endAt)
    }

    private fun function(
        source: String,
        name: String,
    ): String {
        val marker = "fun $name("
        val start = requireIndex(source, marker, "找不到函数 $name")
        var parentheses = 0
        var index = source.indexOf('(', start)
        while (index < source.length) {
            when (source[index]) {
                '(' -> parentheses++
                ')' -> {
                    parentheses--
                    if (parentheses == 0) break
                }
            }
            index++
        }
        val open = requireIndex(source, "{", "找不到 $name 函数体", startIndex = index)
        var braces = 0
        var cursor = open
        while (cursor < source.length) {
            when (source[cursor]) {
                '{' -> braces++
                '}' -> {
                    braces--
                    if (braces == 0) return source.substring(start, cursor + 1)
                }
            }
            cursor++
        }
        error("$name 函数体没有闭合")
    }

    private fun requireIndex(
        source: String,
        needle: String,
        message: String,
        startIndex: Int = 0,
    ): Int {
        val index = source.indexOf(needle, startIndex)
        check(index >= 0) { "$message：$needle" }
        return index
    }

    private fun requireOrder(
        source: String,
        vararg parts: String,
    ) {
        var after = 0
        parts.forEach { part ->
            val at = requireIndex(source, part, "缺少顺序片段", after)
            after = at + part.length
        }
    }
}
