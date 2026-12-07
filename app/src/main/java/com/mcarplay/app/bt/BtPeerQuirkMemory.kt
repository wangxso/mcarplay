package com.mcarplay.app.bt

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * 预握手阶段（Pre-iAP2）按 MAC 地址记忆的 L7 蓝牙行为画像。
 *
 * 仅存在应用私有偏好 `bt_peer_quirks` 中（最多保留 [MAX_PEERS] 台），不写入诊断报告正文，
 * 避免暴露原始蓝牙 MAC；仅由本机实测行为学习写入。
 */
object BtPeerQuirkMemory {
    private const val PREFS = "bt_peer_quirks"
    private const val KEY_MAP = "peers_json"
    internal const val MAX_PEERS = 16

    data class PeerQuirk(
        val inboundOnly: Boolean = false,
        val sensitiveToProfileDisconnect: Boolean = false,
        val lastSdpHasAccessoryIap2: Boolean? = null,
        val updatedAtMs: Long = 0L,
    )

    fun get(
        context: Context,
        address: String?,
    ): PeerQuirk? {
        val key = normalizeKey(address) ?: return null
        return loadMap(context)[key]
    }

    fun recordInboundOnly(
        context: Context,
        address: String?,
        inboundOnly: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        update(context, address, nowMs) { current ->
            current.copy(inboundOnly = inboundOnly, updatedAtMs = nowMs)
        }
    }

    fun recordProfileSensitivity(
        context: Context,
        address: String?,
        sensitive: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        update(context, address, nowMs) { current ->
            current.copy(sensitiveToProfileDisconnect = sensitive, updatedAtMs = nowMs)
        }
    }

    fun recordSdpResult(
        context: Context,
        address: String?,
        hasAccessoryIap2: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        update(context, address, nowMs) { current ->
            current.copy(lastSdpHasAccessoryIap2 = hasAccessoryIap2, updatedAtMs = nowMs)
        }
    }

    fun peerCount(context: Context): Int = loadMap(context).size

    fun clearAll(context: Context) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_MAP)
            .apply()
    }

    internal fun toJson(entries: Map<String, PeerQuirk>): String {
        val root = JSONObject()
        trimToCap(entries).forEach { (address, quirk) ->
            val obj =
                JSONObject().apply {
                    put("inboundOnly", quirk.inboundOnly)
                    put("sensitiveToProfileDisconnect", quirk.sensitiveToProfileDisconnect)
                    if (quirk.lastSdpHasAccessoryIap2 != null) {
                        put("lastSdpHasAccessoryIap2", quirk.lastSdpHasAccessoryIap2)
                    }
                    put("updatedAtMs", quirk.updatedAtMs)
                }
            root.put(address, obj)
        }
        return root.toString()
    }

    internal fun fromJson(raw: String?): Map<String, PeerQuirk> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val result = LinkedHashMap<String, PeerQuirk>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val key = normalizeKey(rawKey) ?: continue
                val obj = root.optJSONObject(rawKey) ?: continue
                val sdp = if (obj.has("lastSdpHasAccessoryIap2")) obj.optBoolean("lastSdpHasAccessoryIap2") else null
                result[key] =
                    PeerQuirk(
                        inboundOnly = obj.optBoolean("inboundOnly", false),
                        sensitiveToProfileDisconnect = obj.optBoolean("sensitiveToProfileDisconnect", false),
                        lastSdpHasAccessoryIap2 = sdp,
                        updatedAtMs = obj.optLong("updatedAtMs", 0L),
                    )
            }
            trimToCap(result)
        }.getOrDefault(emptyMap())
    }

    private fun trimToCap(entries: Map<String, PeerQuirk>): Map<String, PeerQuirk> {
        if (entries.size <= MAX_PEERS) return entries
        return entries.entries
            .sortedBy { it.value.updatedAtMs }
            .takeLast(MAX_PEERS)
            .associate { it.key to it.value }
    }

    private fun update(
        context: Context,
        address: String?,
        nowMs: Long,
        transform: (PeerQuirk) -> PeerQuirk,
    ) {
        val key = normalizeKey(address) ?: return
        val next = loadMap(context).toMutableMap()
        val updated = transform(next[key] ?: PeerQuirk(updatedAtMs = nowMs))
        next[key] = updated
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MAP, toJson(next))
            .apply()
    }

    private fun loadMap(context: Context): Map<String, PeerQuirk> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MAP, null)
        return fromJson(raw)
    }

    private fun normalizeKey(address: String?): String? = address?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)
}
