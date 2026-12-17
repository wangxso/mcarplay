package com.mcarplay.app.bridge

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
class BridgeCommandsP0Test {
    @Test
    fun sessionSnapshotReturnsStructuredDataWithoutRawSsid() {
        val app = RuntimeEnvironment.getApplication()
        val result = BridgeCommands.handle(app, "get_session_snapshot", JSONObject())

        assertTrue(result.getBoolean("ok"))
        val data = result.getJSONObject("data")
        assertTrue(data.has("phase"))
        assertTrue(data.has("active"))
        assertTrue(data.has("connected"))
        assertTrue(data.has("framesSent"))
        assertTrue(data.has("audioEnabled"))
        assertFalse(data.has("lastCarWifiSsid"))
        assertTrue(data.has("carWifiKnown"))
        val state = BridgeCommands.handle(app, "get_state", JSONObject())
        assertEquals(state.getString("detail"), result.getString("detail"))
    }

    @Test
    fun runtimeCapabilitiesPermissionStateAndAppHealthAreStructured() {
        val app = RuntimeEnvironment.getApplication()

        val capabilities = BridgeCommands.handle(app, "get_runtime_capabilities", JSONObject())
        assertTrue(capabilities.getBoolean("ok"))
        val capData = capabilities.getJSONObject("data")
        assertEquals(2, capData.getInt("bridgeProtocol"))
        assertTrue(capData.has("videoSource"))
        assertTrue(capData.has("carWithAvailable"))
        assertTrue(capData.has("overlayAllowed"))

        val permissions = BridgeCommands.handle(app, "get_permission_state", JSONObject())
        assertTrue(permissions.getBoolean("ok"))
        val permissionData = permissions.getJSONObject("data")
        assertTrue(permissionData.has("bluetoothConnect"))
        assertTrue(permissionData.has("overlay"))
        assertTrue(permissionData.has("shizukuState"))

        val health = BridgeCommands.handle(app, "get_app_health", JSONObject())
        assertTrue(health.getBoolean("ok"))
        val healthData = health.getJSONObject("data")
        assertEquals(2, healthData.getInt("bridgeProtocol"))
        assertTrue(healthData.has("logSeq"))
        assertTrue(healthData.has("processUptimeMs"))
    }

    @Test
    fun startConnectionReturnsStructuredPreconditionError() {
        val app = RuntimeEnvironment.getApplication()
        val result =
            BridgeCommands.handle(
                app,
                "start_connection",
                JSONObject().put("audio", false),
            )

        assertFalse(result.getBoolean("ok"))
        assertEquals("CARWITH_UNAVAILABLE", result.getString("code"))
        assertTrue(result.getString("detail").isNotBlank())
    }

    @Test
    fun unknownCommandReturnsStructuredCode() {
        val app = RuntimeEnvironment.getApplication()
        val result = BridgeCommands.handle(app, "shell_exec", JSONObject())

        assertFalse(result.getBoolean("ok"))
        assertEquals("UNKNOWN_COMMAND", result.getString("code"))
    }
}
