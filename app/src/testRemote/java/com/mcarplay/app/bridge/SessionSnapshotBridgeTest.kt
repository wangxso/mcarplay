package com.mcarplay.app.bridge

import com.mcarplay.app.SessionController
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SessionSnapshotBridgeTest {
    @Test
    fun getStateRetainsTheExistingBridgeText() {
        val expectedSnapshot = SessionController.refreshSessionSnapshot()
        val expectedStatusLine = SessionController.statusLine()
        val expectedSession = if (expectedSnapshot.sessionRunning) "运行中" else "停止"

        val result =
            BridgeCommands.handle(
                RuntimeEnvironment.getApplication(),
                "get_state",
                JSONObject(),
            )

        assertTrue(result.getBoolean("ok"))
        assertEquals("$expectedStatusLine 会话=$expectedSession", result.getString("detail"))
    }
}
