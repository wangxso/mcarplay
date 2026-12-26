package com.mcarplay.app.diagnostics

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PhoneTraceTest {
    private var now = 1_000L

    private fun fixture(name: String): List<JSONObject> {
        val file = File(repoRoot(), "docs/phone-trace/v1/fixtures/$name")
        assertTrue("missing fixture $name", file.isFile)
        return file.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
    }

    private fun repoRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile && File(it, "docs").isDirectory }
            ?: error("repo root not found")

    @After
    fun tearDown() {
        PhoneTraceRecorder.resetForTest()
    }

    @Test
    fun schemaWhitelistMatchesRuntimeContract() {
        val schema = JSONObject(File(repoRoot(), "docs/phone-trace/v1/phone-trace.schema.json").readText())
        val definitions = schema.getJSONObject("\$defs")
        val envelopeProps = schema.getJSONObject("properties").keySet()
        assertEquals(
            setOf("schema", "runId", "process", "attempt", "seq", "monoMs", "source", "event", "attrs"),
            envelopeProps,
        )
        val required = schema.getJSONArray("required").let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }
        assertEquals(setOf("schema", "runId", "process", "attempt", "seq", "monoMs", "source", "event", "attrs"), required)
        val eventSpecs = definitions.getJSONObject("events")
        assertEquals(PhoneTraceContract.events.keys.sorted(), eventSpecs.keySet().sorted())
        PhoneTraceContract.events.forEach { (event, spec) ->
            val definition = eventSpecs.getJSONObject(event)
            assertEquals("source mismatch for $event", spec.source, definition.getString("source"))
            val attrs = definition.getJSONObject("attrs")
            assertEquals("attr keys mismatch for $event", spec.attrs.keys.sorted(), attrs.keySet().sorted())
            val req = definition.getJSONArray("required").let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }
            assertEquals("required mismatch for $event", spec.required.sorted(), req.sorted())
        }
    }

    @Test
    fun everyFixtureRecordConformsToRuntimeWhitelist() {
        val names =
            listOf(
                "success.ndjson",
                "failure.ndjson",
                "user_stop.ndjson",
                "unfinished_snapshot.ndjson",
                "overflow.ndjson",
                "restart_rebind.ndjson",
                "k40s_bench_open_poll_close.ndjson",
            )
        var lastProcess: String? = null
        var perProcessSeq = 0L
        names.forEach { name ->
            val records = fixture(name)
            assertTrue("$name has records", records.isNotEmpty())
            records.forEach { record ->
                assertEquals("phone-trace/v1", record.getString("schema"))
                assertEquals(
                    "$name seq must be process-global monotonic",
                    setOf("schema", "runId", "process", "attempt", "seq", "monoMs", "source", "event", "attrs"),
                    record.keySet(),
                )
                assertTrue(record.getString("runId").isNotBlank())
                val process = record.getString("process")
                assertTrue(process.isNotBlank())
                val seq = record.getLong("seq")
                if (process != lastProcess) {
                    lastProcess = process
                    perProcessSeq = 0L
                }
                assertTrue("seq monotonic across process for $name", seq > perProcessSeq)
                perProcessSeq = seq
                assertTrue(record.getLong("monoMs") >= 0L)
                val attempt = if (record.isNull("attempt")) null else record.getString("attempt")
                assertTrue(PhoneTraceContract.checkAttempt(attempt).valid)
                val attrsJson = record.getJSONObject("attrs")
                val attrs = attrsJson.keySet().associateWith { attrsJson.get(it).takeUnless { v -> v == JSONObject.NULL } }
                assertNotNull(
                    "$name ${record.getString("event")} rejected by whitelist",
                    PhoneTraceContract.validate(record.getString("source"), record.getString("event"), attrs),
                )
            }
        }
    }

    @Test
    fun adapterNeverCopiesFreeFormDetailOrUnknownFields() {
        val record =
            JSONObject()
                .put("schema", 1)
                .put("event", "NOTE")
                .put("track", "carplay")
                .put("attempt", "att-1")
                .put("stage", "PAIRING")
                .put("status", "waiting")
                .put("elapsedMs", 120)
                .put("detail", "address=10.2.3.4 psk=SecretValue 车机名称=Family Car")
                .put("secretField", "should-not-leak")
        val observations = PhoneTraceAdapter.fromTimeline(record)
        assertEquals(1, observations.size)
        val validated = PhoneTraceContract.validate(observations.single().source, observations.single().event, observations.single().attrs)
        assertNotNull(validated)
        assertFalse(validated!!.values.any { it.toString().contains("SecretValue") || it.toString().contains("10.2.3.4") })
        assertFalse(validated.containsKey("detail"))
        assertFalse(validated.containsKey("secretField"))
    }

    @Test
    fun adapterMapsMilestonesToFixedWhitelistedTokensOnly() {
        val observed = mutableListOf<TraceObservation>()
        val timeline =
            ConnectionTimeline(
                wallTime = { 10_000L + now },
                elapsedTime = { now },
                idFactory = { "att-1" },
                sink = {},
                monotonicTime = { now },
                traceSink = { record, _ -> observed += PhoneTraceAdapter.fromTimeline(record) },
                traceActive = { true },
            )
        val id = timeline.begin("user_start")
        timeline.stage(id, ConnectionStage.PAIRING)
        timeline.milestone(id, ConnectionMilestone.PAIR_VERIFY, "savedTrust=true name=Family Car psk=abc")
        timeline.screenOutput(id, suspended = true)
        timeline.media(id, video = true, bytes = 64)
        timeline.screenOutput(id, suspended = false)
        now = 12_000L
        timeline.media(id, video = false, bytes = 128)
        val milestone = observed.map { it.attrs }.single { it.containsKey("milestone") }
        assertEquals(true, milestone["savedTrust"])
        assertFalse(milestone.toString().contains("Family Car"))
        val screen = observed.filter { it.event == "screen.output" }
        assertEquals(2, screen.size)
        assertEquals(true, screen.first().attrs["suspended"])
        assertEquals(false, screen.last().attrs["suspended"])
        assertTrue(observed.any { it.event == "screen.stall.inferred" && it.source == "inference" })
        val eventNames = observed.map { it.event }
        assertTrue(eventNames.containsAll(listOf("screen.sample", "audio.sample", "screen.stall.inferred", "screen.output.first-frame")))
        assertEquals("att-1", observed.first().attempt)
    }

    @Test
    fun paginationReReadIsIdempotentAndOutdatedCursorHasExplicitGap() {
        PhoneTraceRecorder.resetForTest(capacity = 4)
        val opened = PhoneTraceRecorder.open("run-a", "proc-1", { 500L }, { 1_000L })
        assertTrue(opened.ok)
        repeat(6) { index -> PhoneTraceRecorder.observe("observation", "NOTE", "att-1", noteAttrs(index), 500L + index) }
        val first = PhoneTraceRecorder.poll("run-a", cursor = null, limit = 2, process = "proc-1")
        assertTrue(first.ok)
        val data = first.data!!
        assertEquals(3L, data.getLong("earliestReadableSeq"))
        assertEquals(2L, data.getLong("dropped"))
        assertEquals(2, data.getJSONArray("events").length())
        assertEquals(3L, data.getJSONArray("events").getJSONObject(0).getLong("seq"))
        assertEquals(4L, data.getJSONArray("events").getJSONObject(1).getLong("seq"))
        val cursor = data.getLong("cursor")
        val reread = PhoneTraceRecorder.poll("run-a", cursor = 0L, limit = 2, process = "proc-1")
        assertTrue(reread.ok)
        val gap = reread.data!!.getJSONObject("gap")
        assertEquals(1L, gap.getLong("fromSeq"))
        assertEquals(2L, gap.getLong("toSeq"))
        assertEquals(2L, gap.getLong("missingCount"))
        assertEquals(data.getJSONArray("events").toString(), reread.data!!.getJSONArray("events").toString())
        val second = PhoneTraceRecorder.poll("run-a", cursor = cursor, limit = 10, process = "proc-1")
        val third = PhoneTraceRecorder.poll("run-a", cursor = cursor, limit = 10, process = "proc-1")
        assertEquals(second.data!!.getJSONArray("events").toString(), third.data!!.getJSONArray("events").toString())
    }

    private fun noteAttrs(index: Int): Map<String, Any?> =
        mapOf("track" to "carplay", "stage" to "BLUETOOTH", "status" to "waiting", "elapsedMs" to index.toLong())

    @Test
    fun singleActiveRunAndStaleRunRejections() {
        PhoneTraceRecorder.resetForTest()
        assertTrue(PhoneTraceRecorder.open("run-1", "proc-1", { 0L }, { 0L }).ok)
        val duplicate = PhoneTraceRecorder.open("run-1", "proc-1", { 0L }, { 0L })
        assertTrue(duplicate.ok)
        assertTrue(duplicate.data!!.getBoolean("alreadyOpen"))
        val other = PhoneTraceRecorder.open("run-2", "proc-1", { 0L }, { 0L })
        assertFalse(other.ok)
        assertEquals("RUN_ACTIVE", other.code)
        assertTrue(PhoneTraceRecorder.close("run-1").ok)
        val closeAgain = PhoneTraceRecorder.close("run-1")
        assertFalse(closeAgain.ok)
        assertEquals("STALE_RUN", closeAgain.code)
        val reopenClosed = PhoneTraceRecorder.open("run-1", "proc-1", { 0L }, { 0L })
        assertFalse(reopenClosed.ok)
        assertEquals("STALE_RUN", reopenClosed.code)
        assertTrue(PhoneTraceRecorder.open("run-2", "proc-1", { 0L }, { 0L }).ok)
        assertEquals("STALE_RUN", PhoneTraceRecorder.poll("run-1", 1L, 10, "proc-1").code)
        assertEquals("STALE_RUN", PhoneTraceRecorder.poll("run-2", 1L, 10, "proc-other").code)
    }

    @Test
    fun processRebindRequiresNewRunAndMarksAttemptAsUnbound() {
        val first = PhoneTraceRecorder.open("run-p1", "proc-1", { 100L }, { 200L })
        assertTrue(first.ok)
        PhoneTraceRecorder.observe("observation", "BEGIN", null, mapOf("track" to "carplay", "startSource" to "user_start"), 101L)
        val page = PhoneTraceRecorder.poll("run-p1", null, null, "proc-1")
        assertTrue(page.ok)
        val event = page.data!!.getJSONArray("events").getJSONObject(0)
        assertTrue(event.isNull("attempt"))
        PhoneTraceRecorder.resetForTest()
        val reopened = PhoneTraceRecorder.open("run-p2", "proc-2", { 50L }, { 200L })
        assertTrue(reopened.ok)
        val stale = PhoneTraceRecorder.poll("run-p2", page.data!!.getLong("cursor"), null, "proc-1")
        assertFalse(stale.ok)
        assertEquals("STALE_RUN", stale.code)
    }

    @Test
    fun twoConnectionsDoNotMixEventsAndAttemptsStayDistinct() {
        PhoneTraceRecorder.resetForTest()
        PhoneTraceRecorder.open("run-two", "proc-1", { 10L }, { 20L })
        PhoneTraceRecorder.observe("observation", "BEGIN", "att-1", mapOf("track" to "carplay", "startSource" to "user_start"), 11L)
        PhoneTraceRecorder.observe("observation", "END", "att-1", endAttrs("USER_STOP"), 12L)
        PhoneTraceRecorder.observe("observation", "BEGIN", "att-2", mapOf("track" to "carplay", "startSource" to "auto_start"), 13L)
        PhoneTraceRecorder.observe("observation", "END", "att-2", endAttrs("VIDEO_CLOSED"), 14L)
        val events = PhoneTraceRecorder.poll("run-two", null, null, "proc-1").data!!.getJSONArray("events")
        assertEquals(4, events.length())
        val attempts = (0 until events.length()).map { events.getJSONObject(it).getString("attempt") }
        assertEquals(listOf("att-1", "att-1", "att-2", "att-2"), attempts)
        val secondStart = JSONObject(events.getJSONObject(2).getJSONObject("attrs").toString())
        assertEquals("auto_start", secondStart.getString("startSource"))
    }

    private fun endAttrs(code: String): Map<String, Any?> =
        mapOf(
            "track" to "carplay",
            "code" to code,
            "outcome" to "stopped",
            "elapsedMs" to 1L,
            "videoFrames" to 0L,
            "videoBytes" to 0L,
            "audioChunks" to 0L,
            "audioBytes" to 0L,
            "sourceFrames" to 0L,
            "audioPackets" to 0L,
        )

    @Test
    fun recorderIsInactiveWithoutOpenRunAndDropsNoStateOnHotPath() {
        PhoneTraceRecorder.resetForTest()
        assertFalse(PhoneTraceRecorder.isActive)
        PhoneTraceRecorder.observe("observation", "NOTE", "att-1", noteAttrs(0), 1L)
        assertFalse(PhoneTraceRecorder.isActive)
        assertEquals("STALE_RUN", PhoneTraceRecorder.poll("run-x", null, null, null).code)
    }

    @Test
    fun contractIsVersionedAndUnknownEventOrAttrNeverIngested() {
        assertEquals("phone-trace/v1", PhoneTraceContract.SCHEMA)
        val filtered =
            PhoneTraceContract.validate(
                "observation",
                "NOTE",
                mapOf(
                    "track" to "carplay",
                    "stage" to "BLUETOOTH",
                    "status" to "waiting",
                    "elapsedMs" to 1L,
                    "extra" to "x",
                ),
            )
        assertNotNull(filtered)
        assertFalse(filtered!!.containsKey("extra"))
        assertNull(
            PhoneTraceContract.validate(
                "command",
                "NOTE",
                mapOf(
                    "track" to "carplay",
                    "stage" to "BLUETOOTH",
                    "status" to "waiting",
                    "elapsedMs" to 1L,
                ),
            ),
        )
        assertNull(PhoneTraceContract.validate("observation", "UNKNOWN_EVENT", emptyMap()))
        PhoneTraceRecorder.resetForTest()
        PhoneTraceRecorder.open("run-v", "proc-1", { 0L }, { 0L })
        PhoneTraceRecorder.observeAll(
            listOf(
                TraceObservation(
                    "observation",
                    "NOTE",
                    "att-1",
                    mapOf(
                        "track" to "carplay",
                        "stage" to "BLUETOOTH",
                        "status" to "waiting",
                        "elapsedMs" to 1L,
                        "token" to "leak",
                    ),
                ),
                TraceObservation("observation", "UNKNOWN", null, emptyMap()),
            ),
            3L,
        )
        val data = PhoneTraceRecorder.poll("run-v", null, null, null).data!!
        assertEquals(1, data.getJSONArray("events").length())
        assertFalse(
            data
                .getJSONArray("events")
                .getJSONObject(0)
                .getJSONObject("attrs")
                .has("token"),
        )
    }
}
