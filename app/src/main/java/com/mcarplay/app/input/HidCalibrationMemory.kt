package com.mcarplay.app.input

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * HID 按键校准配置的**按车机持久化记忆**（对标 [com.mcarplay.app.iap2.MfiLengthMemory] 与
 * [com.mcarplay.app.audio.AudioProfileMemory]）。
 *
 * 仅存储动作名、HID 通道、16 位 hex 描述符指纹、源标识及字节掩码/值规则；记忆按接收端身份摘要
 * 隔离，不含车机 MAC/SSID 等敏感信息。
 */
object HidCalibrationMemory {
    data class Profile(
        val rules: List<HidKeyRule> = emptyList(),
    ) {
        val isEmpty: Boolean get() = rules.isEmpty()

        fun ruleFor(action: CalibratedAction): HidKeyRule? = rules.firstOrNull { it.action == action }
    }

    const val UNKNOWN_RECEIVER_KEY = "unknown"

    private const val FILE = "hid_key_calibration_v1"
    private const val KEY_PROFILE = "profile_"
    private const val SCHEMA_VERSION = 1
    private val NON_PERSISTABLE_KEYS = setOf(UNKNOWN_RECEIVER_KEY, "default")

    private val memory = HashMap<String, Profile>()

    private val nonAlphanumeric = Regex("[^a-z0-9]+")

    private fun normalizeKey(identityText: String): String =
        identityText
            .lowercase()
            .replace(nonAlphanumeric, "_")
            .trim('_')
            .take(64)

    fun receiverKey(identityText: String): String = normalizeKey(identityText).ifBlank { UNKNOWN_RECEIVER_KEY }

    /**
     * 可持久化的车机存储键；未知或默认身份（`""` / `"unknown"` / `"default"`）返回 `null`，
     * 防止不同未识别车机共享同一套 HID 按键校准规则。
     */
    fun persistableReceiverKey(identityText: String?): String? {
        val normalized = identityText?.let(::normalizeKey)?.takeIf { it.isNotBlank() } ?: return null
        return normalized.takeUnless { it in NON_PERSISTABLE_KEYS }
    }

    fun isPersistableIdentity(identityText: String?): Boolean = persistableReceiverKey(identityText) != null

    fun load(
        context: Context?,
        receiverIdentity: String,
    ): Profile {
        val key = persistableReceiverKey(receiverIdentity) ?: return Profile()
        synchronized(memory) {
            memory[key]?.let { return it }
            val loaded =
                prefs(context)
                    ?.getString(KEY_PROFILE + key, null)
                    ?.let(::decodeProfile)
                    ?: Profile()
            memory[key] = loaded
            return loaded
        }
    }

    fun saveRule(
        context: Context?,
        receiverIdentity: String,
        rule: HidKeyRule,
    ): Profile {
        val key = persistableReceiverKey(receiverIdentity) ?: return Profile()
        synchronized(memory) {
            val current = load(context, receiverIdentity)
            val updatedRules = current.rules.filterNot { it.action == rule.action } + rule
            val next = Profile(rules = updatedRules)
            persist(context, key, next)
            return next
        }
    }

    fun removeAction(
        context: Context?,
        receiverIdentity: String,
        action: CalibratedAction,
    ): Profile {
        val key = persistableReceiverKey(receiverIdentity) ?: return Profile()
        synchronized(memory) {
            val current = load(context, receiverIdentity)
            val next = Profile(rules = current.rules.filterNot { it.action == action })
            persist(context, key, next)
            return next
        }
    }

    fun clear(
        context: Context?,
        receiverIdentity: String,
    ) {
        val key = persistableReceiverKey(receiverIdentity) ?: return
        synchronized(memory) {
            memory.remove(key)
            prefs(context)?.edit()?.remove(KEY_PROFILE + key)?.apply()
        }
    }

    internal fun resetForTest() {
        synchronized(memory) {
            memory.clear()
        }
    }

    private fun persist(
        context: Context?,
        key: String,
        profile: Profile,
    ) {
        if (profile.isEmpty) {
            memory[key] = Profile()
            prefs(context)?.edit()?.remove(KEY_PROFILE + key)?.apply()
        } else {
            memory[key] = profile
            prefs(context)?.edit()?.putString(KEY_PROFILE + key, encodeProfile(profile))?.apply()
        }
    }

    private fun prefs(context: Context?): SharedPreferences? = context?.applicationContext?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun encodeProfile(profile: Profile): String {
        val rulesJson = JSONArray()
        for (rule in profile.rules) {
            rulesJson.put(
                JSONObject().apply {
                    put("action", rule.action.key)
                    put("channel", rule.channel.name)
                    put("sourceId", rule.sourceId)
                    if (rule.descriptorHash != null) put("descriptorHash", rule.descriptorHash)
                    put("reportLength", rule.reportLength)
                    if (rule.reportId != null) put("reportId", rule.reportId)
                    put("byteIndex", rule.byteIndex)
                    put("matchType", rule.matchType.name)
                    put("maskOrValue", rule.maskOrValue)
                    if (rule.exactHex != null) put("exactHex", rule.exactHex)
                },
            )
        }
        return JSONObject()
            .apply {
                put("schemaVersion", SCHEMA_VERSION)
                put("rules", rulesJson)
            }.toString()
    }

    private fun decodeProfile(raw: String): Profile =
        runCatching {
            val obj = JSONObject(raw)
            if (obj.optInt("schemaVersion", SCHEMA_VERSION) != SCHEMA_VERSION) return Profile()
            val arr = obj.optJSONArray("rules") ?: return Profile()
            val rules = ArrayList<HidKeyRule>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val action = CalibratedAction.fromKey(item.optString("action")) ?: continue
                val channel =
                    runCatching { HidChannel.valueOf(item.optString("channel")) }.getOrNull()
                        ?: continue
                val matchType =
                    runCatching { HidMatchType.valueOf(item.optString("matchType")) }.getOrNull()
                        ?: continue
                val sourceId = item.optString("sourceId")
                val reportLength = item.optInt("reportLength", -1)
                if (reportLength <= 0) continue
                val descriptorHash = item.optString("descriptorHash").takeIf { it.isNotEmpty() }
                val reportId = if (item.has("reportId")) item.optInt("reportId") else null
                val exactHex = item.optString("exactHex").takeIf { it.isNotEmpty() }
                rules +=
                    HidKeyRule(
                        action = action,
                        channel = channel,
                        sourceId = sourceId,
                        descriptorHash = descriptorHash,
                        reportLength = reportLength,
                        reportId = reportId,
                        byteIndex = item.optInt("byteIndex", 0),
                        matchType = matchType,
                        maskOrValue = item.optInt("maskOrValue", 0),
                        exactHex = exactHex,
                    )
            }
            Profile(rules = rules)
        }.getOrDefault(Profile())
}
