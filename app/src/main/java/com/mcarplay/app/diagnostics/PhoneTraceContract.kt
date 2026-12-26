package com.mcarplay.app.diagnostics

/**
 * Phone-side trace contract `phone-trace/v1` (docs/phone-trace/v1).
 *
 * This table is the runtime source of truth for the closed event and attribute whitelist.
 * The JSON Schema under `docs/phone-trace/v1/` mirrors it and the unit tests keep both in sync.
 * Unknown events are dropped, unknown attributes are ignored, and required attributes with
 * invalid values reject the whole record so a live stream can never emit unchecked text.
 */
internal enum class TraceAttrType {
    STRING,
    INTEGER,
    BOOLEAN,
    NULLABLE_INTEGER,
}

internal class TraceAttrRule(
    val type: TraceAttrType,
    val values: Set<String>? = null,
    val pattern: Regex? = null,
    val min: Long = 0L,
) {
    fun validate(value: Any?): Boolean =
        when (type) {
            TraceAttrType.STRING ->
                value is String &&
                    value.length <= MAX_ATTR_STRING_LENGTH &&
                    (values == null || value in values) &&
                    (pattern == null || pattern.matches(value))

            TraceAttrType.INTEGER -> value is Number && isIntegral(value) && value.toLong() >= min

            TraceAttrType.BOOLEAN -> value is Boolean

            TraceAttrType.NULLABLE_INTEGER ->
                value == null || (value is Number && isIntegral(value) && value.toLong() >= min)
        }

    fun normalize(value: Any?): Any? =
        when (type) {
            TraceAttrType.STRING -> value as String
            TraceAttrType.INTEGER -> (value as Number).toLong()
            TraceAttrType.BOOLEAN -> value as Boolean
            TraceAttrType.NULLABLE_INTEGER -> value?.let { (it as Number).toLong() }
        }

    private fun isIntegral(value: Number): Boolean {
        val asDouble = value.toDouble()
        return asDouble.isFinite() && asDouble == value.toLong().toDouble()
    }

    companion object {
        const val MAX_ATTR_STRING_LENGTH = 64
    }
}

internal class TraceEventSpec(
    val source: String,
    val required: Set<String>,
    val attrs: Map<String, TraceAttrRule>,
)

internal class AttemptCheck(
    val valid: Boolean,
    val value: String?,
)

internal object PhoneTraceContract {
    const val SCHEMA = "phone-trace/v1"
    const val BENCH_SCHEMA = "phone-trace-bench/v1"

    const val SOURCE_COMMAND = "command"
    const val SOURCE_OBSERVATION = "observation"
    const val SOURCE_INFERENCE = "inference"

    val SOURCES = setOf(SOURCE_COMMAND, SOURCE_OBSERVATION, SOURCE_INFERENCE)

    private val tracks = setOf("carplay", "self_test")
    private val startSources =
        setOf(
            "auto_start",
            "user_start",
            "bt_retry",
            "receiver_endpoint",
            "precheck",
            "carwith_self_test",
            "usb_ncm_media_bench",
            "other",
        )
    private val statuses = setOf("waiting", "streaming", "receiving_source", "failed", "stopped")
    private val outcomes = setOf("failed", "stopped")
    private val stages = ConnectionStage.entries.map { it.name }.toSet()
    private val milestones = ConnectionMilestone.entries.map { it.name }.toSet()
    val codes = DiagnosticCode.entries.map { it.name }.toSet()
    private val autoStages = setOf("ACL_TRIGGER", "FOREGROUND_SERVICE", "SESSION_START", "CANCEL")
    private val autoResults = setOf("ACCEPTED", "DUPLICATE", "REQUESTED", "STARTED", "REJECTED", "CANCELLED", "FAILED")
    private val frameUnits = setOf("pcm_frames", "ms", "samples", "aac_frames")
    private val errorKinds =
        setOf("CONNECTION_REFUSED", "NETWORK_UNREACHABLE", "BROKEN_PIPE", "TIMEOUT", "IO_FAILED", "UNKNOWN")
    private val returnOrigins = setOf("carwith", "ui", "bridge", "unknown")
    private val commandActions =
        setOf("start_connection", "stop_connection", "confirm_prompt", "open_settings", "return_to_receiver", "other")
    private val resources = setOf("screen", "audio", "main_audio", "other")
    private val streamPattern = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$")
    private val attemptPattern = Regex("^[A-Za-z0-9_-]{1,40}$")

    val tracksForTest: Set<String> get() = tracks
    val startSourcesForTest: Set<String> get() = startSources
    val stagesForTest: Set<String> get() = stages
    val milestonesForTest: Set<String> get() = milestones
    val autoStagesForTest: Set<String> get() = autoStages
    val autoResultsForTest: Set<String> get() = autoResults
    val frameUnitsForTest: Set<String> get() = frameUnits
    val errorKindsForTest: Set<String> get() = errorKinds
    val returnOriginsForTest: Set<String> get() = returnOrigins
    val commandActionsForTest: Set<String> get() = commandActions
    val resourcesForTest: Set<String> get() = resources
    val statusesForTest: Set<String> get() = statuses
    val outcomesForTest: Set<String> get() = outcomes

    private fun string(values: Set<String>? = null): TraceAttrRule = TraceAttrRule(TraceAttrType.STRING, values = values)

    private fun stringPattern(pattern: Regex): TraceAttrRule = TraceAttrRule(TraceAttrType.STRING, pattern = pattern)

    private fun integer(min: Long = 0L): TraceAttrRule = TraceAttrRule(TraceAttrType.INTEGER, min = min)

    private fun bool(): TraceAttrRule = TraceAttrRule(TraceAttrType.BOOLEAN)

    private fun nullableInteger(min: Long = 0L): TraceAttrRule = TraceAttrRule(TraceAttrType.NULLABLE_INTEGER, min = min)

    private val track = string(tracks)
    private val stage = string(stages)
    private val status = string(statuses)
    private val elapsedMs = integer()
    private val videoFrames = integer()
    private val videoBytes = integer()
    private val audioChunks = integer()
    private val audioBytes = integer()
    private val sourceFrames = integer()
    private val audioPackets = integer()
    private val suspended = bool()
    private val screenSuspended = bool()
    private val stream = stringPattern(streamPattern)

    private fun spec(
        source: String,
        required: Set<String>,
        attrs: Map<String, TraceAttrRule>,
    ): TraceEventSpec {
        require(required.all { it in attrs }) { "required attribute missing from whitelist: ${required - attrs.keys}" }
        return TraceEventSpec(source, required, attrs)
    }

    /** Bounds of a single attrs object: at most 16 keys, only the event's whitelist. */
    const val MAX_ATTRS = 16

    val events: Map<String, TraceEventSpec> =
        linkMap(
            // Connection lifecycle (mapped from ConnectionTimeline schema=1 records).
            "BEGIN" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "startSource"),
                    mapOf("track" to track, "startSource" to string(startSources)),
                ),
            "STAGE" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "stage", "status", "elapsedMs"),
                    mapOf("track" to track, "stage" to stage, "status" to status, "elapsedMs" to elapsedMs),
                ),
            "MILESTONE" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "milestone", "stage", "status", "elapsedMs"),
                    mapOf(
                        "track" to track,
                        "milestone" to string(milestones),
                        "stage" to stage,
                        "status" to status,
                        "elapsedMs" to elapsedMs,
                        "via" to string(setOf("endpoint", "0x5703")),
                        "port" to string(setOf("advertised", "fallback")),
                        "savedTrust" to bool(),
                        "stepElapsedMs" to integer(),
                    ),
                ),
            "END" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf(
                        "track",
                        "code",
                        "outcome",
                        "elapsedMs",
                        "videoFrames",
                        "videoBytes",
                        "audioChunks",
                        "audioBytes",
                        "sourceFrames",
                        "audioPackets",
                    ),
                    mapOf(
                        "track" to track,
                        "stage" to stage,
                        "status" to status,
                        "code" to string(codes),
                        "outcome" to string(outcomes),
                        "elapsedMs" to elapsedMs,
                        "videoFrames" to videoFrames,
                        "videoBytes" to videoBytes,
                        "audioChunks" to audioChunks,
                        "audioBytes" to audioBytes,
                        "sourceFrames" to sourceFrames,
                        "audioPackets" to audioPackets,
                    ),
                ),
            "WARNING" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "code", "stage", "status", "elapsedMs"),
                    mapOf(
                        "track" to track,
                        "code" to string(codes),
                        "stage" to stage,
                        "status" to status,
                        "elapsedMs" to elapsedMs,
                    ),
                ),
            "NOTE" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "stage", "status", "elapsedMs"),
                    mapOf("track" to track, "stage" to stage, "status" to status, "elapsedMs" to elapsedMs),
                ),
            "AUTO_CONNECT" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("autoStage", "result"),
                    mapOf(
                        "track" to track,
                        "autoStage" to string(autoStages),
                        "result" to string(autoResults),
                        "requestId" to integer(1L),
                    ),
                ),
            // Screen namespace.
            "screen.output" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "suspended", "stage", "status", "elapsedMs"),
                    mapOf(
                        "track" to track,
                        "suspended" to suspended,
                        "stage" to stage,
                        "status" to status,
                        "elapsedMs" to elapsedMs,
                    ),
                ),
            "screen.source.first-frame" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "stage", "status", "elapsedMs"),
                    mapOf("track" to track, "stage" to stage, "status" to status, "elapsedMs" to elapsedMs),
                ),
            "screen.output.first-frame" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf(
                        "track",
                        "stage",
                        "status",
                        "elapsedMs",
                        "videoFrames",
                        "videoBytes",
                        "sourceFrames",
                        "audioChunks",
                        "audioBytes",
                        "audioPackets",
                    ),
                    mapOf(
                        "track" to track,
                        "stage" to stage,
                        "status" to status,
                        "elapsedMs" to elapsedMs,
                        "videoFrames" to videoFrames,
                        "videoBytes" to videoBytes,
                        "sourceFrames" to sourceFrames,
                        "audioChunks" to audioChunks,
                        "audioBytes" to audioBytes,
                        "audioPackets" to audioPackets,
                    ),
                ),
            "screen.sample" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf(
                        "track",
                        "stage",
                        "status",
                        "elapsedMs",
                        "videoFrames",
                        "videoBytes",
                        "sourceFrames",
                        "screenSuspended",
                    ),
                    mapOf(
                        "track" to track,
                        "stage" to stage,
                        "status" to status,
                        "elapsedMs" to elapsedMs,
                        "videoFrames" to videoFrames,
                        "videoBytes" to videoBytes,
                        "sourceFrames" to sourceFrames,
                        "screenSuspended" to screenSuspended,
                        "lastVideoMsAgo" to nullableInteger(),
                    ),
                ),
            "screen.stall.inferred" to
                spec(
                    SOURCE_INFERENCE,
                    setOf("idleMs"),
                    mapOf("idleMs" to integer(), "thresholdMs" to integer()),
                ),
            "screen.return.requested" to
                spec(
                    SOURCE_COMMAND,
                    setOf("origin"),
                    mapOf("origin" to string(returnOrigins)),
                ),
            // Audio namespace.
            "audio.native.first-chunk" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "stage", "status", "elapsedMs", "audioChunks", "audioBytes"),
                    mapOf(
                        "track" to track,
                        "stage" to stage,
                        "status" to status,
                        "elapsedMs" to elapsedMs,
                        "audioChunks" to audioChunks,
                        "audioBytes" to audioBytes,
                    ),
                ),
            "audio.output.first-packet" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "stage", "status", "elapsedMs", "audioPackets"),
                    mapOf(
                        "track" to track,
                        "stage" to stage,
                        "status" to status,
                        "elapsedMs" to elapsedMs,
                        "audioPackets" to audioPackets,
                    ),
                ),
            "audio.sample" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("track", "stage", "status", "elapsedMs", "audioChunks", "audioBytes", "audioPackets"),
                    mapOf(
                        "track" to track,
                        "stage" to stage,
                        "status" to status,
                        "elapsedMs" to elapsedMs,
                        "audioChunks" to audioChunks,
                        "audioBytes" to audioBytes,
                        "audioPackets" to audioPackets,
                    ),
                ),
            "source.audio.gap" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("stream", "gapMs"),
                    mapOf(
                        "stream" to stream,
                        "gapMs" to integer(),
                        "relativeMs" to integer(),
                    ),
                ),
            "source.audio.resumed" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("stream", "gapMs"),
                    mapOf(
                        "stream" to stream,
                        "gapMs" to integer(),
                        "relativeMs" to integer(),
                    ),
                ),
            "source.audio.padding" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("stream", "frames", "frameUnit"),
                    mapOf(
                        "stream" to stream,
                        "frames" to integer(),
                        "frameUnit" to string(frameUnits),
                        "relativeMs" to integer(),
                    ),
                ),
            "sender.audio.sync.error" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("stream", "consecutiveFailures", "errorKind"),
                    mapOf(
                        "stream" to stream,
                        "consecutiveFailures" to integer(1L),
                        "errorKind" to string(errorKinds),
                        "relativeMs" to integer(),
                    ),
                ),
            "sender.audio.recovered" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("stream", "consecutiveFailures"),
                    mapOf(
                        "stream" to stream,
                        "consecutiveFailures" to integer(),
                        "relativeMs" to integer(),
                    ),
                ),
            // Command and resource observations for the receiver/driver bench layer.
            "command.ui" to
                spec(
                    SOURCE_COMMAND,
                    setOf("action"),
                    mapOf("action" to string(commandActions)),
                ),
            "resource.request" to
                spec(
                    SOURCE_COMMAND,
                    setOf("resource"),
                    mapOf("resource" to string(resources)),
                ),
            "resource.response" to
                spec(
                    SOURCE_OBSERVATION,
                    setOf("resource", "accepted"),
                    mapOf("resource" to string(resources), "accepted" to bool()),
                ),
        )

    /** Validates [source], [event] and [attrs]; returns only whitelisted attributes or null when rejected. */
    fun validate(
        source: String,
        event: String,
        attrs: Map<String, Any?>,
    ): Map<String, Any?>? {
        if (source !in SOURCES) return null
        val spec = events[event] ?: return null
        if (spec.source != source) return null
        if (attrs.size > MAX_ATTRS) return null
        val normalized = LinkedHashMap<String, Any?>()
        for ((key, rule) in spec.attrs) {
            val present = attrs.containsKey(key)
            if (!present) {
                if (key in spec.required) return null
                continue
            }
            val value = attrs[key]
            val valid = rule.validate(value)
            if (!valid) {
                if (key in spec.required) return null
                continue
            }
            normalized[key] = rule.normalize(value)
        }
        return normalized
    }

    fun checkAttempt(raw: String?): AttemptCheck {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return AttemptCheck(valid = true, value = null)
        if (!attemptPattern.matches(value)) return AttemptCheck(valid = false, value = null)
        return AttemptCheck(valid = true, value = value)
    }

    fun startSource(detail: String): String = detail.takeIf { it in startSources && it != "other" } ?: "other"

    private fun <K, V> linkMap(vararg pairs: Pair<K, V>): Map<K, V> = linkedMapOf(*pairs)
}
