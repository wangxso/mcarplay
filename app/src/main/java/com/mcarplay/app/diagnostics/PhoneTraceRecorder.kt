package com.mcarplay.app.diagnostics

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/** One validated observation waiting to be appended to the active run. */
internal class TraceObservation(
    val source: String,
    val event: String,
    val attempt: String?,
    val attrs: Map<String, Any?>,
)

/**
 * Bounded, in-memory live buffer for the `phone-trace/v1` contract.
 *
 * Only the remote debug bridge opens a run (`bench_open`); standard builds never call [open], so
 * [isActive] stays false and the media hot path pays one volatile read with no allocation or I/O.
 * Historical `schema=1` journals are never read here: a run only contains events recorded after
 * [open] in this process.
 */
internal object PhoneTraceRecorder {
    const val CAPACITY = 2048
    const val DEFAULT_POLL_LIMIT = 200
    const val MAX_POLL_LIMIT = 500
    private const val MAX_CLOSED_RUN_IDS = 64

    private val runIdPattern = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
    private val processPattern = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,39}$")

    class Result internal constructor(
        val ok: Boolean,
        val code: String?,
        val detail: String,
        val data: JSONObject?,
    )

    private class Entry(
        val seq: Long,
        val envelope: JSONObject,
    )

    private class Run(
        val runId: String,
        val process: String,
        /** First sequence number this run may allocate. */
        val startSeq: Long,
        val capacity: Int,
        val monoClock: () -> Long,
        val wallClock: () -> Long,
    ) {
        val entries = ArrayDeque<Entry>()
        var recorded = 0L
        var dropped = 0L
        var lastSeq = startSeq - 1L
    }

    private val lock = Any()

    @Volatile
    private var current: Run? = null

    private val closedRunIds = LinkedHashSet<String>()
    private var seq = 0L
    private var configuredCapacity = CAPACITY

    /** One volatile check: when no run is open, callers skip all event building. */
    val isActive: Boolean get() = current != null

    fun open(runId: String): Result =
        open(runId, ConnectionDiagnostics.processId, {
            SystemClock.elapsedRealtime()
        }, { System.currentTimeMillis() })

    internal fun open(
        runId: String,
        processId: String,
        monoClock: () -> Long,
        wallClock: () -> Long,
    ): Result {
        if (!runIdPattern.matches(runId)) return fail("INVALID_ARGUMENT", "runId 缺失或格式非法")
        if (!processPattern.matches(processId)) return fail("INVALID_ARGUMENT", "process 格式非法")
        synchronized(lock) {
            val existing = current
            if (existing != null) {
                if (existing.runId == runId) {
                    return Result(true, null, "run 已开启", openData(existing, alreadyOpen = true))
                }
                return fail("RUN_ACTIVE", "已有活动 run：${existing.runId}")
            }
            if (runId in closedRunIds) return fail("STALE_RUN", "runId 已关闭，请使用新的 runId")
            val run = Run(runId, processId, seq + 1L, configuredCapacity, monoClock, wallClock)
            current = run
            return Result(true, null, "run 已开启", openData(run, alreadyOpen = false))
        }
    }

    internal fun poll(
        runId: String,
        cursor: Long?,
        limit: Int?,
        process: String? = null,
    ): Result {
        if (cursor != null && cursor < 0L) return fail("INVALID_ARGUMENT", "cursor 不能为负")
        if (limit != null && limit < 1) return fail("INVALID_ARGUMENT", "limit 必须为正整数")
        val pageLimit = (limit ?: DEFAULT_POLL_LIMIT).coerceAtMost(MAX_POLL_LIMIT)
        synchronized(lock) {
            val run = current
            if (run == null || run.runId != runId) return fail("STALE_RUN", "run 未开启或已关闭，请重新 bench_open")
            if (process != null && process != run.process) return fail("STALE_RUN", "process 不匹配，请重新 bench_open")
            val effectiveCursor = if (cursor == null || cursor == 0L) run.startSeq - 1L else cursor
            if (effectiveCursor < run.startSeq - 1L || effectiveCursor > run.lastSeq) {
                // Cursor is outside this run's range: it came from another run/process or from the future.
                return fail("STALE_RUN", "cursor 不属于当前 run，请重新 bench_open")
            }
            val earliest = earliestReadable(run)
            val events = JSONArray()
            var last = effectiveCursor
            var hasMore = false
            for (entry in run.entries) {
                if (entry.seq <= effectiveCursor) continue
                if (events.length() >= pageLimit) {
                    hasMore = true
                    break
                }
                events.put(entry.envelope)
                last = entry.seq
            }
            val data =
                JSONObject()
                    .put("schema", PhoneTraceContract.BENCH_SCHEMA)
                    .put("op", "poll")
                    .put("runId", run.runId)
                    .put("process", run.process)
                    .put("cursor", last)
                    .put("earliestReadableSeq", earliest)
                    .put("latestSeq", run.lastSeq)
                    .put("recorded", run.recorded)
                    .put("dropped", run.dropped)
                    .put("hasMore", hasMore)
                    .put("events", events)
                    .put("monoMs", run.monoClock().coerceAtLeast(0L))
                    .put("wallMs", run.wallClock().coerceAtLeast(0L))
            if (effectiveCursor < earliest - 1L) {
                data.put(
                    "gap",
                    JSONObject()
                        .put("fromSeq", effectiveCursor + 1L)
                        .put("toSeq", earliest - 1L)
                        .put("missingCount", earliest - 1L - effectiveCursor),
                )
            }
            return Result(true, null, "已返回 ${events.length()} 条事件", data)
        }
    }

    fun close(runId: String): Result {
        synchronized(lock) {
            val run = current
            if (run == null || run.runId != runId) return fail("STALE_RUN", "run 未开启或已关闭")
            current = null
            closedRunIds.add(runId)
            while (closedRunIds.size > MAX_CLOSED_RUN_IDS) closedRunIds.remove(closedRunIds.first())
            val data =
                JSONObject()
                    .put("schema", PhoneTraceContract.BENCH_SCHEMA)
                    .put("op", "close")
                    .put("runId", run.runId)
                    .put("process", run.process)
                    .put("closed", true)
                    .put("cursor", run.lastSeq)
                    .put("earliestReadableSeq", earliestReadable(run))
                    .put("latestSeq", run.lastSeq)
                    .put("recorded", run.recorded)
                    .put("dropped", run.dropped)
                    .put("monoMs", run.monoClock().coerceAtLeast(0L))
                    .put("wallMs", run.wallClock().coerceAtLeast(0L))
            return Result(true, null, "run 已关闭", data)
        }
    }

    fun observe(
        source: String,
        event: String,
        attempt: String?,
        attrs: Map<String, Any?>,
        monoMs: Long,
    ) {
        if (current == null) return
        observeAll(listOf(TraceObservation(source, event, attempt, attrs)), monoMs)
    }

    internal fun observeAll(
        observations: List<TraceObservation>,
        monoMs: Long,
    ) {
        if (current == null) return
        synchronized(lock) {
            val run = current ?: return
            val safeMono = monoMs.coerceAtLeast(0L)
            for (observation in observations) {
                val normalized = PhoneTraceContract.validate(observation.source, observation.event, observation.attrs) ?: continue
                val attempt = PhoneTraceContract.checkAttempt(observation.attempt)
                if (!attempt.valid) continue
                val attrs = JSONObject()
                for ((key, value) in normalized) attrs.put(key, value ?: JSONObject.NULL)
                seq++
                val envelope =
                    JSONObject()
                        .put("schema", PhoneTraceContract.SCHEMA)
                        .put("runId", run.runId)
                        .put("process", run.process)
                        .put("attempt", attempt.value ?: JSONObject.NULL)
                        .put("seq", seq)
                        .put("monoMs", safeMono)
                        .put("source", observation.source)
                        .put("event", observation.event)
                        .put("attrs", attrs)
                run.entries.addLast(Entry(seq, envelope))
                run.recorded++
                run.lastSeq = seq
                while (run.entries.size > run.capacity) {
                    run.entries.removeFirst()
                    run.dropped++
                }
            }
        }
    }

    internal fun resetForTest(capacity: Int = CAPACITY) {
        synchronized(lock) {
            current = null
            closedRunIds.clear()
            seq = 0L
            configuredCapacity = capacity
        }
    }

    private fun openData(
        run: Run,
        alreadyOpen: Boolean,
    ): JSONObject =
        JSONObject()
            .put("schema", PhoneTraceContract.BENCH_SCHEMA)
            .put("op", "open")
            .put("runId", run.runId)
            .put("process", run.process)
            .put("opened", true)
            .put("alreadyOpen", alreadyOpen)
            .put("capacity", run.capacity)
            .put("cursor", run.lastSeq)
            .put("earliestReadableSeq", earliestReadable(run))
            .put("latestSeq", run.lastSeq)
            .put("recorded", run.recorded)
            .put("dropped", run.dropped)
            .put("monoMs", run.monoClock().coerceAtLeast(0L))
            .put("wallMs", run.wallClock().coerceAtLeast(0L))

    private fun earliestReadable(run: Run): Long = run.entries.firstOrNull()?.seq ?: (run.lastSeq + 1L)

    private fun fail(
        code: String,
        detail: String,
    ): Result = Result(false, code, detail, null)
}

/** Connects ConnectionTimeline / AUTO_CONNECT schema=1 records to an active phone-trace run. */
internal fun PhoneTraceRecorder.onTimelineRecord(
    record: JSONObject,
    monoMs: Long,
) {
    if (!isActive) return
    observeAll(PhoneTraceAdapter.fromTimeline(record), monoMs)
}

internal fun PhoneTraceRecorder.onAutoConnectRecord(
    record: JSONObject,
    monoMs: Long,
) {
    if (!isActive) return
    observeAll(PhoneTraceAdapter.fromAutoConnect(record), monoMs)
}
