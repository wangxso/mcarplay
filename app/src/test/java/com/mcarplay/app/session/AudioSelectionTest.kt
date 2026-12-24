package com.mcarplay.app.session

import com.mcarplay.app.SessionController
import com.mcarplay.app.service.automaticAudioDefault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCA-318 / #323：首页与「启动连接」共用同一份声音选择。
 *
 * 未选择（UNSET）与明确仅视频（VIDEO_ONLY）的音频开关都为 false，必须区分：
 * 前者启动时弹窗选择一次，后者及首页已开启都沿用到权限补授后的继续流程。
 */
class AudioSelectionTest {
    private fun snapshot(selection: AudioSelection) =
        SessionSnapshot(
            audioEnabled = selection == AudioSelection.ENABLED,
            audioSelection = selection,
        )

    private fun decision(snapshot: SessionSnapshot) = audioStartDecision(snapshot.audioSelection, snapshot.audioEnabled)

    private fun <T> cleanSession(block: () -> T): T {
        SessionController.resetAudioSelectionForSession()
        return try {
            block()
        } finally {
            SessionController.resetAudioSelectionForSession()
        }
    }

    @Test
    fun homepageEnabledSkipsTheChoiceDialogAndStartsWithSound() {
        val enabled = snapshot(AudioSelection.ENABLED)
        assertTrue(enabled.audioEnabled)
        assertEquals(AudioStartDecision.START_ENABLED, decision(enabled))
        // 蓝牙/Wi-Fi 等权限补授后再次进入判定：沿用已确认的开启，不重新弹窗。
        assertEquals(AudioStartDecision.START_ENABLED, decision(enabled))
    }

    @Test
    fun effectiveAudioEnabledAlsoStartsWithSoundWithoutPrompting() {
        // 自动连接默认开启等已生效状态在首页显示「已开启」，同样不再询问。
        assertEquals(
            AudioStartDecision.START_ENABLED,
            audioStartDecision(AudioSelection.UNSET, audioEnabled = true),
        )
    }

    @Test
    fun unselectedAsksOnceAndCancelKeepsItUnselected() {
        val unset = snapshot(AudioSelection.UNSET)
        assertFalse(unset.audioEnabled)
        assertEquals(AudioStartDecision.ASK, decision(unset))
        // 取消/返回不写选择：快照仍是未选择，再次启动仍会询问并可重新选择。
        assertEquals(AudioStartDecision.ASK, decision(unset))
    }

    @Test
    fun explicitVideoOnlyStartsWithoutSoundAndSurvivesPermissionContinuation() {
        val videoOnly = snapshot(AudioSelection.VIDEO_ONLY)
        assertFalse(videoOnly.audioEnabled)
        assertEquals(AudioStartDecision.START_VIDEO_ONLY, decision(videoOnly))
        // 同一手动连接内补授蓝牙/Wi-Fi 权限后继续：仍直接仅视频，不重复弹窗。
        assertEquals(AudioStartDecision.START_VIDEO_ONLY, decision(videoOnly))
    }

    @Test
    fun defaultSnapshotIsUnselected() {
        val initial = SessionSnapshot()
        assertFalse(initial.audioEnabled)
        assertEquals(AudioSelection.UNSET, initial.audioSelection)
        assertEquals(AudioStartDecision.ASK, decision(initial))
    }

    @Test
    fun controllerPublishesExplicitHomepageAndDialogSelections() {
        cleanSession {
            SessionController.setAudioEnabledForSession(true)
            val enabled = SessionController.sessionSnapshot()
            assertTrue(enabled.audioEnabled)
            assertEquals(AudioSelection.ENABLED, enabled.audioSelection)
            assertEquals(AudioStartDecision.START_ENABLED, decision(enabled))

            SessionController.resetAudioSelectionForSession()
            val cleared = SessionController.sessionSnapshot()
            assertFalse(cleared.audioEnabled)
            assertEquals(AudioSelection.UNSET, cleared.audioSelection)
            assertEquals(AudioStartDecision.ASK, decision(cleared))

            SessionController.setAudioEnabledForSession(false)
            val videoOnly = SessionController.sessionSnapshot()
            assertFalse(videoOnly.audioEnabled)
            assertEquals(AudioSelection.VIDEO_ONLY, videoOnly.audioSelection)
            assertEquals(AudioStartDecision.START_VIDEO_ONLY, decision(videoOnly))
        }
    }

    @Test
    fun sessionEndResetClearsResidualSelectionAndRestoresVideoOnlyEntry() {
        cleanSession {
            SessionController.setAudioEnabledForSession(true)
            assertEquals(AudioSelection.ENABLED, SessionController.sessionSnapshot().audioSelection)

            // 断开后清除残留：首页回到未开启，下一次手动连接仍可重新选择「仅视频」。
            SessionController.resetAudioSelectionForSession()
            val cleared = SessionController.sessionSnapshot()
            assertEquals(AudioSelection.UNSET, cleared.audioSelection)
            assertFalse(cleared.audioEnabled)
            assertEquals(AudioStartDecision.ASK, decision(cleared))
            SessionController.setAudioEnabledForSession(false)
            assertEquals(AudioSelection.VIDEO_ONLY, SessionController.sessionSnapshot().audioSelection)
        }
    }

    @Test
    fun sameSessionBluetoothReconnectKeepsVideoOnlyAndUserCanStillEnableSound() {
        cleanSession {
            SessionController.setAudioEnabledForSession(false)
            val selected = SessionController.sessionSnapshot()
            assertEquals(AudioSelection.VIDEO_ONLY, selected.audioSelection)

            // 会话运行中 ACL 回连：自动连接不返回默认值，不得覆盖用户的选择。
            val automatic = automaticAudioDefault(sessionRunning = true) { true }
            assertNull(automatic)
            automatic?.let { SessionController.applyAutomaticAudioDefault(it) }
            val afterReconnect = SessionController.sessionSnapshot()
            assertFalse(afterReconnect.audioEnabled)
            assertEquals(AudioSelection.VIDEO_ONLY, afterReconnect.audioSelection)

            // 用户仍可在同一会话主动开启声音（保留改选入口）。
            SessionController.setAudioEnabledForSession(true)
            val enabled = SessionController.sessionSnapshot()
            assertTrue(enabled.audioEnabled)
            assertEquals(AudioSelection.ENABLED, enabled.audioSelection)
        }
    }

    @Test
    fun newAutomaticSessionUsesExistingDefaultWithoutFakingExplicitVideoOnly() {
        cleanSession {
            assertEquals(true, automaticAudioDefault(sessionRunning = false) { true })
            assertEquals(false, automaticAudioDefault(sessionRunning = false) { false })

            SessionController.applyAutomaticAudioDefault(true)
            val enabled = SessionController.sessionSnapshot()
            assertTrue(enabled.audioEnabled)
            assertEquals(AudioSelection.ENABLED, enabled.audioSelection)

            SessionController.applyAutomaticAudioDefault(false)
            val disabled = SessionController.sessionSnapshot()
            assertFalse(disabled.audioEnabled)
            // 自动默认的静音不是用户明确选「仅视频」，下一次手动连接仍应询问。
            assertEquals(AudioSelection.UNSET, disabled.audioSelection)
            assertEquals(AudioStartDecision.ASK, decision(disabled))
        }
    }
}
