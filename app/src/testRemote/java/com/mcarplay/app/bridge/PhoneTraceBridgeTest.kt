package com.mcarplay.app.bridge

import com.mcarplay.app.diagnostics.ConnectionDiagnostics
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.diagnostics.PhoneTraceRecorder
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PhoneTraceBridgeTest {
    private val context = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        PhoneTraceRecorder.resetForTest()
        runCatching { PhoneTraceRecorder.close("bridge-run") }
    }

    private fun call(
        name: String,
        args: JSONObject,
    ): JSONObject = BridgeCommands.handle(context, name, args)

    @Test
    fun benchOpenPollCloseExportsLiveTimelineWithoutHistoricalJournal() {
        PhoneTraceRecorder.resetForTest()
        // Historical schema=1 records before bench_open must never enter the live run.
        val old = ConnectionDiagnostics.begin("user_start")
        ConnectionDiagnostics.timeline.stage(old, com.mcarplay.app.diagnostics.ConnectionStage.BLUETOOTH)
        ConnectionDiagnostics.timeline.finish(old, DiagnosticCode.USER_STOP, false)

        val opened = call("bench_open", JSONObject().put("runId", "bridge-run"))
        assertTrue(opened.getBoolean("ok"))
        val open = opened.getJSONObject("data")
        assertEquals("phone-trace-bench/v1", open.getString("schema"))
        val startCursor = open.getLong("cursor")

        val live = ConnectionDiagnostics.begin("user_start")
        ConnectionDiagnostics.timeline.stage(live, com.mcarplay.app.diagnostics.ConnectionStage.WIFI)
        ConnectionDiagnostics.timeline.milestone(
            live,
            com.mcarplay.app.diagnostics.ConnectionMilestone.WIFI_JOINED,
        )
        ConnectionDiagnostics.timeline.finish(live, DiagnosticCode.USER_STOP, false)

        val polled = call("bench_poll", JSONObject().put("runId", "bridge-run").put("cursor", startCursor).put("limit", 50))
        assertTrue(polled.getBoolean("ok"))
        val data = polled.getJSONObject("data")
        val events = data.getJSONArray("events")
        assertTrue(events.length() >= 4)
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index)
            assertEquals("phone-trace/v1", event.getString("schema"))
            assertEquals("bridge-run", event.getString("runId"))
            assertTrue(event.getLong("seq") > startCursor)
            // Before-open user_start/finish events were not captured into this run.
            assertTrue(event.getString("event") in setOf("BEGIN", "STAGE", "MILESTONE", "END", "WARNING", "NOTE"))
        }
        assertTrue(data.has("earliestReadableSeq"))
        assertTrue(data.has("dropped"))
        assertTrue(data.getLong("monoMs") >= 0L)
        val first = events.getJSONObject(0)
        assertFalse(first.getJSONObject("attrs").has("detail"))

        val close = call("bench_close", JSONObject().put("runId", "bridge-run"))
        assertTrue(close.getBoolean("ok"))
        assertEquals(true, close.getJSONObject("data").getBoolean("closed"))
        val stale = call("bench_poll", JSONObject().put("runId", "bridge-run"))
        assertFalse(stale.getBoolean("ok"))
        assertEquals("STALE_RUN", stale.getString("code"))
    }

    @Test
    fun singleActiveRunOldRunRejectedWithStructuredCode() {
        PhoneTraceRecorder.resetForTest()
        val opened = call("bench_open", JSONObject().put("runId", "bridge-run"))
        assertTrue(opened.getBoolean("ok"))
        val second = call("bench_open", JSONObject().put("runId", "bridge-run-2"))
        assertFalse(second.getBoolean("ok"))
        assertEquals("RUN_ACTIVE", second.getString("code"))
        val old = call("bench_poll", JSONObject().put("runId", "some-old-run"))
        assertFalse(old.getBoolean("ok"))
        assertEquals("STALE_RUN", old.getString("code"))
        val invalid = call("bench_poll", JSONObject().put("runId", "bridge-run").put("limit", 0))
        assertFalse(invalid.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", invalid.getString("code"))
        val negative = call("bench_poll", JSONObject().put("runId", "bridge-run").put("cursor", -1))
        assertFalse(negative.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", negative.getString("code"))
        val wrongType = call("bench_poll", JSONObject().put("runId", "bridge-run").put("cursor", "abc"))
        assertFalse(wrongType.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", wrongType.getString("code"))
        val wrongProcess = call("bench_poll", JSONObject().put("runId", "bridge-run").put("process", "proc-old"))
        assertFalse(wrongProcess.getBoolean("ok"))
        assertEquals("STALE_RUN", wrongProcess.getString("code"))
    }

    @Test
    fun cmdResultKeepsLegacyFieldsAndAddsStructuredData() {
        val result = call("bench_open", JSONObject().put("runId", "bridge-run"))
        val envelope = BridgeCommands.cmdResult("cmd-1", result)
        assertEquals("cmd.result", envelope.getString("t"))
        assertEquals("cmd-1", envelope.getString("id"))
        assertTrue(envelope.getBoolean("ok"))
        assertTrue(envelope.getString("detail").contains("runId=bridge-run"))
        assertEquals("phone-trace-bench/v1", envelope.getJSONObject("data").getString("schema"))

        val legacy = BridgeCommands.cmdResult("cmd-2", JSONObject().put("ok", true).put("detail", "pong"))
        assertEquals(setOf("t", "id", "ok", "detail"), legacy.keySet())
    }
}
