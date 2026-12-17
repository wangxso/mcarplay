package com.mcarplay.app.bridge

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeProtocolP0Test {
    @Test
    fun loopbackBridgeUrlsAreDetectedWithoutMatchingOtherHosts() {
        assertTrue(isLoopbackBridgeUrl("ws://127.0.0.1:8787"))
        assertTrue(isLoopbackBridgeUrl("ws://127.0.0.1:8787/"))
        assertTrue(isLoopbackBridgeUrl("ws://localhost:8787/ws"))
        assertTrue(isLoopbackBridgeUrl("wss://[::1]:8787/ws"))

        assertFalse(isLoopbackBridgeUrl("ws://192.168.1.20:8787/"))
        assertFalse(isLoopbackBridgeUrl("ws://127.0.0.1.example.com:8787/"))
        assertFalse(isLoopbackBridgeUrl("not a url"))
    }

    @Test
    fun commandResultForwardsOptionalCodeAndData() {
        val result =
            JSONObject()
                .put("ok", false)
                .put("detail", "缺少前置条件")
                .put("code", "CARWITH_UNAVAILABLE")
                .put("data", JSONObject().put("audio", false))
        val message = commandResultMessage("cmd-1", result)

        assertEquals("cmd.result", message.getString("t"))
        assertEquals("cmd-1", message.getString("id"))
        assertFalse(message.getBoolean("ok"))
        assertEquals("缺少前置条件", message.getString("detail"))
        assertEquals("CARWITH_UNAVAILABLE", message.getString("code"))
        assertFalse(message.getJSONObject("data").getBoolean("audio"))
    }

    @Test
    fun commandResultKeepsLegacyShapeWhenNoStructuredFieldsExist() {
        val message =
            commandResultMessage(
                "cmd-2",
                JSONObject().put("ok", true).put("detail", "pong"),
            )

        assertTrue(message.getBoolean("ok"))
        assertEquals("pong", message.getString("detail"))
        assertFalse(message.has("code"))
        assertFalse(message.has("data"))
    }
}
