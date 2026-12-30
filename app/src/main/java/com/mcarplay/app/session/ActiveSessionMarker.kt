package com.mcarplay.app.session

import android.content.Context
import org.json.JSONObject
import java.io.IOException

internal data class ActiveSessionRecord(
    val active: Boolean,
    val peerBtAddress: String?,
    val receiverHost: String?,
    val receiverPort: Int,
    val pairingId: String?,
    val receiverPairingId: String? = null,
    val receiverPublicKeyBase64: String? = null,
    val controlEncrypted: Boolean = true,
    val hkpHeader: String = "2",
    val sessionUri: String? = null,
    val timestampMs: Long = 0L,
)

internal interface MarkerBacking {
    fun read(): String?

    fun writeSync(value: String?)
}

internal class SharedPreferencesMarkerBacking(
    context: Context,
) : MarkerBacking {
    private val appContext = context.applicationContext ?: context

    override fun read(): String? =
        appContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_MARKER, null)

    override fun writeSync(value: String?) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: throw IOException("会话标记存储不可用")
        val editor = prefs.edit()
        if (value == null) {
            editor.remove(KEY_MARKER)
        } else {
            editor.putString(KEY_MARKER, value)
        }
        if (!editor.commit()) throw IOException("会话标记同步写入失败")
    }

    private companion object {
        const val PREFS_NAME = "active_airplay_session"
        const val KEY_MARKER = "dirty_session_marker"
    }
}

/**
 * 进程级活跃 AirPlay 会话持久化标记。
 *
 * `RECORD` 成功后写入 `active=true`（同步落盘），整会话 `TEARDOWN` 获得确认后清为 `active=false`。
 * 若上次进程因 `SIGKILL` 或未恢复崩溃直接终止，下次启动通过 [consumeIfDirty] 一次性消费该标记并触发后台兜底清理。
 */
internal class ActiveSessionMarkerStore(
    private val backing: MarkerBacking,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    @Volatile
    private var lastKnownActive: Boolean? = null

    fun markActive(
        peerBtAddress: String?,
        receiverHost: String?,
        receiverPort: Int,
        pairingId: String?,
        receiverPairingId: String? = null,
        receiverPublicKeyBase64: String? = null,
        controlEncrypted: Boolean = true,
        hkpHeader: String = "2",
        sessionUri: String? = null,
    ) {
        val record =
            ActiveSessionRecord(
                active = true,
                peerBtAddress = peerBtAddress?.takeIf { it.isNotBlank() },
                receiverHost = receiverHost?.takeIf { it.isNotBlank() },
                receiverPort = receiverPort,
                pairingId = pairingId?.takeIf { it.isNotBlank() },
                receiverPairingId = receiverPairingId?.takeIf { it.isNotBlank() },
                receiverPublicKeyBase64 = receiverPublicKeyBase64?.takeIf { it.isNotBlank() },
                controlEncrypted = controlEncrypted,
                hkpHeader = hkpHeader.ifBlank { "2" },
                sessionUri = sessionUri?.takeIf { it.isNotBlank() },
                timestampMs = nowMs(),
            )
        synchronized(lock) {
            backing.writeSync(encode(record))
            lastKnownActive = true
        }
    }

    fun clear() {
        if (lastKnownActive == false) return
        synchronized(lock) {
            val current = backing.read()?.let(::decode)
            if (current == null || !current.active) {
                if (current == null && lastKnownActive == null) {
                    lastKnownActive = false
                    return
                }
            }
            backing.writeSync(encodeCleared(nowMs()))
            lastKnownActive = false
        }
    }

    /** 原子读取并消费脏标记：仅当上次留下的记录 `active == true` 时返回一次，随后立即置为 `active=false`。 */
    fun consumeIfDirty(): ActiveSessionRecord? {
        synchronized(lock) {
            val record = backing.read()?.let(::decode)
            if (record == null || !record.active) {
                lastKnownActive = false
                return null
            }
            backing.writeSync(encodeCleared(nowMs()))
            lastKnownActive = false
            return record
        }
    }

    fun peek(): ActiveSessionRecord? = synchronized(lock) { backing.read()?.let(::decode) }

    companion object {
        fun forContext(context: Context): ActiveSessionMarkerStore = ActiveSessionMarkerStore(SharedPreferencesMarkerBacking(context))

        fun formatRedactedDirtyExitLog(
            record: ActiveSessionRecord,
            nowMs: Long = System.currentTimeMillis(),
        ): String {
            val ageMs = if (record.timestampMs > 0L) (nowMs - record.timestampMs).coerceAtLeast(0L) else -1L
            val ageSuffix = if (ageMs >= 0L) " ageMs=$ageMs" else ""
            return "SESSION: 检测到上次会话异常退出（未完成 TEARDOWN）——" +
                "已消费恢复标记（hasPeer=${!record.peerBtAddress.isNullOrBlank()} " +
                "hasHost=${!record.receiverHost.isNullOrBlank()} " +
                "port=${record.receiverPort} " +
                "hasPairing=${!record.pairingId.isNullOrBlank()} " +
                "encrypted=${record.controlEncrypted}$ageSuffix）"
        }

        internal fun encode(record: ActiveSessionRecord): String =
            JSONObject()
                .put("active", record.active)
                .put("peerBtAddress", record.peerBtAddress ?: JSONObject.NULL)
                .put("receiverHost", record.receiverHost ?: JSONObject.NULL)
                .put("receiverPort", record.receiverPort)
                .put("pairingId", record.pairingId ?: JSONObject.NULL)
                .put("receiverPairingId", record.receiverPairingId ?: JSONObject.NULL)
                .put("receiverPublicKeyBase64", record.receiverPublicKeyBase64 ?: JSONObject.NULL)
                .put("controlEncrypted", record.controlEncrypted)
                .put("hkpHeader", record.hkpHeader)
                .put("sessionUri", record.sessionUri ?: JSONObject.NULL)
                .put("timestampMs", record.timestampMs)
                .toString()

        internal fun encodeCleared(timestampMs: Long): String =
            JSONObject()
                .put("active", false)
                .put("timestampMs", timestampMs)
                .toString()

        internal fun decode(raw: String): ActiveSessionRecord? {
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            if (!json.has("active")) return null
            val active = json.optBoolean("active", false)
            return ActiveSessionRecord(
                active = active,
                peerBtAddress = json.optNullableString("peerBtAddress"),
                receiverHost = json.optNullableString("receiverHost"),
                receiverPort = json.optInt("receiverPort", 0),
                pairingId = json.optNullableString("pairingId"),
                receiverPairingId = json.optNullableString("receiverPairingId"),
                receiverPublicKeyBase64 = json.optNullableString("receiverPublicKeyBase64"),
                controlEncrypted = json.optBoolean("controlEncrypted", true),
                hkpHeader = json.optNullableString("hkpHeader") ?: "2",
                sessionUri = json.optNullableString("sessionUri"),
                timestampMs = json.optLong("timestampMs", 0L),
            )
        }

        private fun JSONObject.optNullableString(key: String): String? {
            if (isNull(key)) return null
            return optString(key, "").takeIf { it.isNotBlank() }
        }
    }
}
