package com.mcarplay.app.diagnostics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoConnectTraceTest {
    @Test
    fun recordCorrelatesTriggerServiceAndConnectionAttemptWithFixedFields() {
        val record =
            autoConnectTraceRecord(
                stage = AutoConnectTraceStage.SESSION_START,
                result = AutoConnectTraceResult.STARTED,
                requestId = 7L,
                attempt = "attempt-42",
                detail = "source=test",
                wallTimeMs = 1_700_000_000_000L,
                elapsedRealtimeMs = 123_456L,
            )

        assertEquals("AUTO_CONNECT", record.getString("event"))
        assertEquals("SESSION_START", record.getString("stage"))
        assertEquals("STARTED", record.getString("result"))
        assertEquals(7L, record.getLong("requestId"))
        assertEquals("attempt-42", record.getString("attempt"))
        assertEquals("source=test", record.getString("detail"))
        assertEquals(1_700_000_000_000L, record.getLong("timeMs"))
        assertEquals(123_456L, record.getLong("elapsedRealtimeMs"))
        assertFalse(record.has("address"))
        assertFalse(record.has("ssid"))
    }

    @Test
    fun rejectedEventOmitsUnknownRequestAndAttemptInsteadOfWritingPlaceholders() {
        val record =
            autoConnectTraceRecord(
                stage = AutoConnectTraceStage.ACL_TRIGGER,
                result = AutoConnectTraceResult.DUPLICATE,
                requestId = null,
                attempt = null,
                detail = "",
                wallTimeMs = 1L,
                elapsedRealtimeMs = 2L,
            )

        assertFalse(record.has("requestId"))
        assertFalse(record.has("attempt"))
        assertFalse(record.has("detail"))
        assertTrue(JSONObject(record.toString()).has("stage"))
    }
}
