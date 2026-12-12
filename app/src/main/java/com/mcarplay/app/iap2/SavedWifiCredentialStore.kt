package com.mcarplay.app.iap2

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * 按目标车机持久化保存 CarPlay 热点凭据（`SharedPreferences` 私有存储）。
 *
 * 蓝牙连接已配对车辆时，可按目标地址恢复其热点；入网后仍需本轮车机 Control 邀请才能启动 AirPlay。
 * 凭据不代表本轮 iAP2 已认证。进程重启后使用这里保存的目标与热点关联恢复 [WifiCredentialCache]。
 *
 * 键为规范化的目标车机绑定（不同车机严格隔离）；条目保留到新凭据覆盖、[clear] 清除或应用数据被移除。
 * 密码只保存在应用私有目录，绝不写入日志或诊断报告。
 */
internal object SavedWifiCredentialStore {
    private const val PREFS = "car_wifi_credentials"
    private const val KEY_PREFIX = "wifi_"
    private const val FIELD_SSID = "ssid"
    private const val FIELD_PASSPHRASE = "passphrase"
    private const val FIELD_SECURITY_TYPE = "securityType"
    private const val FIELD_CHANNEL = "channel"

    fun save(
        context: Context,
        targetBinding: String?,
        configuration: Iap2SenderSession.WifiConfiguration,
    ): Boolean {
        val key = keyOf(targetBinding) ?: return false
        val encoded = encode(configuration) ?: return false
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(key, encoded)
            .apply()
        return true
    }

    fun load(
        context: Context,
        targetBinding: String?,
    ): Iap2SenderSession.WifiConfiguration? {
        val key = keyOf(targetBinding) ?: return null
        val raw =
            context
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(key, null)
                ?: return null
        return decode(raw)
    }

    fun clear(
        context: Context,
        targetBinding: String? = null,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        if (targetBinding == null) {
            editor.clear()
        } else {
            val key = keyOf(targetBinding) ?: return
            editor.remove(key)
        }
        editor.apply()
    }

    internal fun keyOf(targetBinding: String?): String? {
        val normalized = targetBinding?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        return KEY_PREFIX + normalized
    }

    internal fun encode(configuration: Iap2SenderSession.WifiConfiguration): String? {
        // 首尾空格可能属于真实 SSID，只拒绝全空白，不得 trim。
        if (configuration.ssid.isBlank() || configuration.securityType !in 0..4) return null
        if (configuration.securityType != 0 && configuration.passphrase.isEmpty()) return null
        return JSONObject()
            .put(FIELD_SSID, configuration.ssid)
            .put(FIELD_PASSPHRASE, configuration.passphrase)
            .put(FIELD_SECURITY_TYPE, configuration.securityType)
            .put(FIELD_CHANNEL, configuration.channel.coerceAtLeast(0))
            .toString()
    }

    internal fun decode(raw: String): Iap2SenderSession.WifiConfiguration? {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val ssid = json.optString(FIELD_SSID, "")
        val passphrase = json.optString(FIELD_PASSPHRASE, "")
        val securityType = json.optInt(FIELD_SECURITY_TYPE, -1)
        val channel = json.optInt(FIELD_CHANNEL, 0).coerceAtLeast(0)
        if (ssid.isBlank() || securityType !in 0..4) return null
        if (securityType != 0 && passphrase.isEmpty()) return null
        return Iap2SenderSession.WifiConfiguration(
            ssid = ssid,
            passphrase = passphrase,
            channel = channel,
            securityType = securityType,
        )
    }
}
