package com.mcarplay.app.diagnostics

import org.json.JSONObject

/**
 * Translates persisted `schema=1` ConnectionTimeline records into `phone-trace/v1` observations.
 *
 * Only fixed-value fields and whitelisted detail tokens survive; free-form `detail` text and every
 * other schema=1 field are never copied into attrs. Records that do not map to a contract event are
 * dropped rather than forwarded with unknown attributes.
 */
internal object PhoneTraceAdapter {
    const val STALL_THRESHOLD_MS = 5_000L

    private class Mapped(
        val source: String,
        val event: String,
        val attrs: Map<String, Any?>,
    )

    fun fromTimeline(record: JSONObject): List<TraceObservation> {
        if (record.optInt("schema", 0) != 1) return emptyList()
        val attempt = record.optString("attempt").takeIf { it.isNotEmpty() }
        val mapped = map(record)
        return mapped.map { TraceObservation(it.source, it.event, attempt, it.attrs) }
    }

    fun fromAutoConnect(record: JSONObject): List<TraceObservation> {
        if (record.optString("event") != "AUTO_CONNECT") return emptyList()
        val attrs = linkedMapOf<String, Any?>("track" to "carplay")
        val stage = record.optString("stage")
        val result = record.optString("result")
        if (stage.isEmpty() || result.isEmpty()) return emptyList()
        attrs["autoStage"] = stage
        attrs["result"] = result
        record.optLong("requestId", 0L).takeIf { it > 0L }?.let { attrs["requestId"] = it }
        val attempt = record.optString("attempt").takeIf { it.isNotEmpty() }
        return listOf(TraceObservation(PhoneTraceContract.SOURCE_OBSERVATION, "AUTO_CONNECT", attempt, attrs))
    }

    private fun map(record: JSONObject): List<Mapped> {
        val event = record.optString("event")
        val track = record.optString("track")
        if (track.isEmpty()) return emptyList()
        val status = record.optString("status")
        val stage = record.optString("stage")
        val elapsed = record.optLong("elapsedMs", 0L)
        val observation = PhoneTraceContract.SOURCE_OBSERVATION
        val common = linkedMapOf<String, Any?>("track" to track, "stage" to stage, "status" to status, "elapsedMs" to elapsed)
        return when (event) {
            "BEGIN" ->
                listOf(
                    Mapped(
                        observation,
                        "BEGIN",
                        linkedMapOf("track" to track, "startSource" to PhoneTraceContract.startSource(record.optString("detail"))),
                    ),
                )

            "STAGE" ->
                listOf(
                    Mapped(
                        observation,
                        "STAGE",
                        linkedMapOf(
                            "track" to track,
                            "stage" to stage,
                            "status" to status,
                            "elapsedMs" to elapsed,
                        ),
                    ),
                )
            "MILESTONE" -> milestone(record, track, stage, status, elapsed)
            "END" ->
                listOf(
                    Mapped(
                        observation,
                        "END",
                        linkedMapOf(
                            "track" to track,
                            "stage" to stage,
                            "status" to status,
                            "code" to record.optString("code"),
                            "outcome" to (if (status == "failed") "failed" else "stopped"),
                            "elapsedMs" to elapsed,
                            "videoFrames" to record.optLong("videoFrames", 0L),
                            "videoBytes" to record.optLong("videoBytes", 0L),
                            "audioChunks" to record.optLong("audioChunks", 0L),
                            "audioBytes" to record.optLong("audioBytes", 0L),
                            "sourceFrames" to record.optLong("sourceVideoFrames", 0L),
                            "audioPackets" to record.optLong("audioPacketsSent", 0L),
                        ),
                    ),
                )

            "WARNING" ->
                listOf(
                    Mapped(
                        observation,
                        "WARNING",
                        linkedMapOf(
                            "track" to track,
                            "stage" to stage,
                            "status" to status,
                            "code" to record.optString("code"),
                            "stage" to stage,
                            "status" to status,
                            "elapsedMs" to elapsed,
                        ),
                    ),
                )

            "NOTE" -> listOf(Mapped(observation, "NOTE", common))
            "FIRST_CARWITH_VIDEO" -> listOf(Mapped(observation, "screen.source.first-frame", common))
            "FIRST_VIDEO" ->
                listOf(
                    Mapped(
                        observation,
                        "screen.output.first-frame",
                        common + mediaCounters(record),
                    ),
                )

            "FIRST_NATIVE_AUDIO" ->
                listOf(
                    Mapped(
                        observation,
                        "audio.native.first-chunk",
                        linkedMapOf(
                            "track" to track,
                            "stage" to stage,
                            "status" to status,
                            "elapsedMs" to elapsed,
                            "audioChunks" to record.optLong("audioChunks", 0L),
                            "audioBytes" to record.optLong("audioBytes", 0L),
                        ),
                    ),
                )

            "FIRST_AUDIO_PACKET" ->
                listOf(
                    Mapped(
                        observation,
                        "audio.output.first-packet",
                        linkedMapOf(
                            "track" to track,
                            "stage" to stage,
                            "status" to status,
                            "elapsedMs" to elapsed,
                            "audioPackets" to record.optLong("audioPacketsSent", 0L),
                        ),
                    ),
                )

            "SCREEN_OUTPUT" ->
                listOf(
                    Mapped(
                        observation,
                        "screen.output",
                        linkedMapOf(
                            "track" to track,
                            "suspended" to record.optBoolean("screenSuspended", false),
                            "stage" to stage,
                            "status" to status,
                            "elapsedMs" to elapsed,
                        ),
                    ),
                )

            "MEDIA_SAMPLE" -> sample(record, track, stage, status, elapsed)
            else -> emptyList()
        }
    }

    private fun milestone(
        record: JSONObject,
        track: String,
        stage: String,
        status: String,
        elapsed: Long,
    ): List<Mapped> {
        val attrs =
            linkedMapOf<String, Any?>(
                "track" to track,
                "milestone" to record.optString("milestone"),
                "stage" to stage,
                "status" to status,
                "elapsedMs" to elapsed,
            )
        parseFixedTokens(record.optString("detail")).forEach { (key, value) -> attrs[key] = value }
        return listOf(Mapped(PhoneTraceContract.SOURCE_OBSERVATION, "MILESTONE", attrs))
    }

    /** Only fixed key=value tokens produced by the production milestone call sites are mapped. */
    private fun parseFixedTokens(detail: String): Map<String, Any?> {
        val result = linkedMapOf<String, Any?>()
        if (detail.isBlank()) return result
        for (token in detail.split(' ')) {
            val key = token.substringBefore('=', "")
            val value = token.substringAfter('=', "")
            when (key) {
                "source" -> if (value == "endpoint" || value == "0x5703") result["via"] = value
                "port" -> if (value == "advertised" || value == "fallback") result["port"] = value
                "savedTrust" -> if (value == "true" || value == "false") result["savedTrust"] = value == "true"
                "elapsedMs" -> value.toLongOrNull()?.takeIf { it >= 0L }?.let { result["stepElapsedMs"] = it }
            }
        }
        return result
    }

    private fun sample(
        record: JSONObject,
        track: String,
        stage: String,
        status: String,
        elapsed: Long,
    ): List<Mapped> {
        val observations = mutableListOf<Mapped>()
        val media = mediaCounters(record)
        val screenAttrs =
            linkedMapOf<String, Any?>(
                "track" to track,
                "stage" to stage,
                "status" to status,
                "elapsedMs" to elapsed,
                "videoFrames" to media["videoFrames"],
                "videoBytes" to media["videoBytes"],
                "sourceFrames" to media["sourceFrames"],
                "screenSuspended" to record.optBoolean("screenSuspended", false),
            )
        if (record.has("lastVideoMsAgo") && !record.isNull("lastVideoMsAgo")) {
            screenAttrs["lastVideoMsAgo"] = record.optLong("lastVideoMsAgo", 0L)
        } else {
            screenAttrs["lastVideoMsAgo"] = null
        }
        observations += Mapped(PhoneTraceContract.SOURCE_OBSERVATION, "screen.sample", screenAttrs)
        observations +=
            Mapped(
                PhoneTraceContract.SOURCE_OBSERVATION,
                "audio.sample",
                linkedMapOf(
                    "track" to track,
                    "stage" to stage,
                    "status" to status,
                    "elapsedMs" to elapsed,
                    "audioChunks" to record.optLong("audioChunks", 0L),
                    "audioBytes" to record.optLong("audioBytes", 0L),
                    "audioPackets" to record.optLong("audioPacketsSent", 0L),
                ),
            )
        val idleMs = if (record.isNull("lastVideoMsAgo")) null else record.optLong("lastVideoMsAgo", 0L)
        if (status == "streaming" && !record.optBoolean("screenSuspended", false) && idleMs != null && idleMs >= STALL_THRESHOLD_MS) {
            observations +=
                Mapped(
                    PhoneTraceContract.SOURCE_INFERENCE,
                    "screen.stall.inferred",
                    linkedMapOf("idleMs" to idleMs, "thresholdMs" to STALL_THRESHOLD_MS),
                )
        }
        return observations
    }

    private fun mediaCounters(record: JSONObject): Map<String, Any?> =
        linkedMapOf(
            "videoFrames" to record.optLong("videoFrames", 0L),
            "videoBytes" to record.optLong("videoBytes", 0L),
            "sourceFrames" to record.optLong("sourceVideoFrames", 0L),
            "audioChunks" to record.optLong("audioChunks", 0L),
            "audioBytes" to record.optLong("audioBytes", 0L),
            "audioPackets" to record.optLong("audioPacketsSent", 0L),
        )
}
