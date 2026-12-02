package com.mcarplay.app.replay

import org.json.JSONArray
import org.json.JSONObject

/**
 * Structured protocol interaction transcript (TI-1, Schema v1 JSONL).
 *
 * Line 1 is a metadata header; each subsequent line is one chronological event across
 * iAP2 Link, iAP2 CSM, or AirPlay RTSP layers. Designed for deterministic diffs and
 * lossless binary replay after [ProtocolTranscriptRedactor] scrubs PII/credentials.
 */
data class ProtocolTranscript(
    val scenario: String,
    val transport: String,
    val meta: Map<String, String> = emptyMap(),
    val entries: List<Entry> = emptyList(),
    val redacted: Boolean = false,
) {
    enum class Direction {
        RX,
        TX,
        EVENT,
    }

    enum class Layer {
        IAP2_LINK,
        IAP2_CSM,
        AIRPLAY_RTSP,
    }

    data class Entry(
        val tMs: Long,
        val dir: Direction,
        val layer: Layer,
        val kind: String,
        val fields: Map<String, Any> = emptyMap(),
        val payloadHex: String? = null,
    )

    fun toJsonl(): String {
        val lines = ArrayList<String>(1 + entries.size)
        val header =
            sortedObject(
                linkedMapOf<String, Any>(
                    "kind" to HEADER_KIND,
                    "meta" to sortedObject(meta),
                    "redacted" to redacted,
                    "scenario" to scenario,
                    "schema" to SCHEMA_VERSION,
                    "transport" to transport,
                ),
            )
        lines += header.toString()
        entries.forEach { entry ->
            val map =
                linkedMapOf<String, Any>(
                    "dir" to entry.dir.name,
                    "fields" to sortedObject(entry.fields),
                    "kind" to entry.kind,
                    "layer" to entry.layer.name,
                    "tMs" to entry.tMs,
                )
            if (entry.payloadHex != null) {
                map["payloadHex"] = entry.payloadHex
            }
            lines += sortedObject(map).toString()
        }
        return lines.joinToString("\n") + "\n"
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val HEADER_KIND = "protocol_transcript"

        fun fromJsonl(text: String): ProtocolTranscript {
            val lines =
                text
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toList()
            require(lines.isNotEmpty()) { "Empty protocol transcript JSONL" }
            val header = JSONObject(lines.first())
            val schema = header.getInt("schema")
            require(schema == SCHEMA_VERSION) { "Unsupported transcript schema=$schema" }
            require(header.optString("kind") == HEADER_KIND) { "Unexpected header kind=${header.optString("kind")}" }
            val metaObj = header.optJSONObject("meta") ?: JSONObject()
            val meta = LinkedHashMap<String, String>()
            metaObj.keys().asSequence().sorted().forEach { key ->
                meta[key] = metaObj.optString(key, "")
            }
            val entries =
                lines.drop(1).map { raw ->
                    val obj = JSONObject(raw)
                    val fieldsObj = obj.optJSONObject("fields") ?: JSONObject()
                    val fields = jsonObjectToMap(fieldsObj)
                    Entry(
                        tMs = obj.getLong("tMs"),
                        dir = Direction.valueOf(obj.getString("dir")),
                        layer = Layer.valueOf(obj.getString("layer")),
                        kind = obj.getString("kind"),
                        fields = fields,
                        payloadHex = if (obj.has("payloadHex") && !obj.isNull("payloadHex")) obj.getString("payloadHex") else null,
                    )
                }
            return ProtocolTranscript(
                scenario = header.getString("scenario"),
                transport = header.getString("transport"),
                meta = meta,
                entries = entries,
                redacted = header.optBoolean("redacted", false),
            )
        }

        private fun sortedObject(map: Map<String, *>): JSONObject {
            val obj = JSONObject()
            map.keys.sorted().forEach { key ->
                obj.put(key, toJsonValue(map[key]))
            }
            return obj
        }

        private fun toJsonValue(value: Any?): Any? =
            when (value) {
                null -> JSONObject.NULL
                is Map<*, *> -> {
                    val obj = JSONObject()
                    value.keys
                        .mapNotNull { it?.toString() }
                        .sorted()
                        .forEach { key -> obj.put(key, toJsonValue(value[key])) }
                    obj
                }
                is Iterable<*> -> JSONArray().apply { value.forEach { put(toJsonValue(it)) } }
                is Array<*> -> JSONArray().apply { value.forEach { put(toJsonValue(it)) } }
                is IntArray -> JSONArray().apply { value.forEach { put(it) } }
                is LongArray -> JSONArray().apply { value.forEach { put(it) } }
                is JSONObject, is JSONArray -> value
                is Boolean, is Int, is Long, is Double, is Float, is String -> value
                else -> value.toString()
            }

        private fun jsonObjectToMap(obj: JSONObject): Map<String, Any> {
            val out = LinkedHashMap<String, Any>()
            obj.keys().asSequence().sorted().forEach { key ->
                val value = obj.get(key)
                if (value !== JSONObject.NULL) {
                    out[key] = fromJsonValue(value)
                }
            }
            return out
        }

        private fun fromJsonValue(value: Any): Any =
            when (value) {
                is JSONObject -> jsonObjectToMap(value)
                is JSONArray -> List(value.length()) { index -> fromJsonValue(value.get(index)) }
                else -> value
            }
    }
}

internal fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }

internal fun String.hexToBytes(): ByteArray {
    val clean = replace(" ", "").trim()
    require(clean.length % 2 == 0) { "Odd hex string length: ${clean.length}" }
    return ByteArray(clean.length / 2) { index ->
        clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
}
