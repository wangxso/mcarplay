package com.mcarplay.app.bridge

import com.mcarplay.app.SessionController
import com.mcarplay.app.settings.DisplayPrefs
import com.mcarplay.app.settings.MediaPrefs
import com.mcarplay.app.settings.VideoSource
import com.mcarplay.app.settings.VideoSourcePrefs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BridgeCommandsP1Test {
    @Test
    fun resetTestSessionReturnsStructuredIdleSnapshotWithoutClearingPairing() {
        val app = RuntimeEnvironment.getApplication()
        BridgePrefs.save(app, "ws://127.0.0.1:8787", "PAIR-CODE-1234")
        val deviceIdBefore = BridgePrefs.deviceId(app)
        SessionController.setAudioEnabledForSession(true)

        val result = BridgeCommands.handle(app, "reset_test_session", JSONObject())
        assertTrue(result.getBoolean("ok"))
        assertEquals("测试会话已重置", result.getString("detail"))
        val data = result.getJSONObject("data")
        assertTrue(data.getBoolean("cleanupComplete"))
        assertFalse(data.getBoolean("audioEnabled"))
        val snapshot = data.getJSONObject("snapshot")
        assertFalse(snapshot.getBoolean("active"))
        assertFalse(snapshot.getBoolean("disconnecting"))
        assertFalse(snapshot.getBoolean("audioEnabled"))
        assertFalse(SessionController.isDisconnecting())

        // Pairing / device identity belongs to BridgePrefs and must never be cleared by a session reset.
        assertEquals("ws://127.0.0.1:8787", BridgePrefs.serverUrl(app))
        assertEquals("PAIR-CODE-1234", BridgePrefs.pairCode(app))
        assertEquals(deviceIdBefore, BridgePrefs.deviceId(app))

        val again = BridgeCommands.handle(app, "reset_test_session", JSONObject())
        assertTrue(again.getBoolean("ok"))
        assertTrue(again.getJSONObject("data").getBoolean("cleanupComplete"))
    }

    @Test
    fun setTestConfigAppliesTypedWhitelistAndReportsChanges() {
        val app = RuntimeEnvironment.getApplication()
        val args =
            JSONObject()
                .put("videoSource", "dashboard")
                .put("displayScalePercent", 125)
                .put("displayFps", 60)
                .put("screenOffOnConnect", true)
                .put("autoPlayOnConnect", false)

        val result = BridgeCommands.handle(app, "set_test_config", args)
        assertTrue(result.getString("detail"), result.getBoolean("ok"))
        val data = result.getJSONObject("data")
        val current = data.getJSONObject("current")
        assertEquals("dashboard", current.getString("videoSource"))
        assertEquals(125, current.getInt("displayScalePercent"))
        assertEquals(60, current.getInt("displayFps"))
        assertTrue(current.getBoolean("screenOffOnConnect"))
        assertFalse(current.getBoolean("autoPlayOnConnect"))

        assertEquals(VideoSource.DASHBOARD, VideoSourcePrefs.get(app))
        assertEquals(125, DisplayPrefs.scalePercent(app))
        assertEquals(60, DisplayPrefs.fps(app))
        assertTrue(DisplayPrefs.screenOffOnConnect(app))
        assertFalse(MediaPrefs.autoPlayOnConnect(app))

        val changed = data.getJSONArray("changed")
        val changedKeys = (0 until changed.length()).map { changed.getJSONObject(it).getString("key") }.toSet()
        assertEquals(setOf("videoSource", "displayScalePercent", "displayFps", "screenOffOnConnect", "autoPlayOnConnect"), changedKeys)

        val noChange = BridgeCommands.handle(app, "set_test_config", JSONObject().put("displayFps", 60))
        assertTrue(noChange.getBoolean("ok"))
        assertEquals(0, noChange.getJSONObject("data").getJSONArray("changed").length())
    }

    @Test
    fun setTestConfigRejectsUnknownKeysInvalidValuesAndInvalidTypesWithoutPartialApply() {
        val app = RuntimeEnvironment.getApplication()

        val empty = BridgeCommands.handle(app, "set_test_config", JSONObject())
        assertFalse(empty.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENTS", empty.getString("code"))

        val unknown = BridgeCommands.handle(app, "set_test_config", JSONObject().put("shell_exec", "id"))
        assertFalse(unknown.getBoolean("ok"))
        assertEquals("UNKNOWN_CONFIG_KEY", unknown.getString("code"))

        val partialArgs =
            JSONObject()
                .put("displayFps", 60)
                .put("videoSource", "not-a-source")
        val invalidEnum = BridgeCommands.handle(app, "set_test_config", partialArgs)
        assertFalse(invalidEnum.getBoolean("ok"))
        assertEquals("INVALID_CONFIG_VALUE", invalidEnum.getString("code"))
        // The valid key in the same batch must not be applied when another key fails validation.
        assertEquals(DisplayPrefs.FPS_DEFAULT, DisplayPrefs.fps(app))
        assertEquals(VideoSource.CAR_WITH, VideoSourcePrefs.get(app))

        val invalidCases =
            listOf(
                JSONObject().put("displayScalePercent", 33),
                JSONObject().put("displayScalePercent", 165),
                JSONObject().put("displayScalePercent", "100"),
                JSONObject().put("displayFps", 45),
                JSONObject().put("displayFps", "60"),
                JSONObject().put("screenOffOnConnect", "true"),
                JSONObject().put("autoPlayOnConnect", 1),
            )
        invalidCases.forEach { invalid ->
            val result = BridgeCommands.handle(app, "set_test_config", invalid)
            assertFalse(result.toString(), result.getBoolean("ok"))
            assertEquals("INVALID_CONFIG_VALUE", result.getString("code"))
        }
    }
}
