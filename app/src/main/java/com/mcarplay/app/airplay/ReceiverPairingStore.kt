package com.mcarplay.app.airplay

import android.content.Context
import com.mcarplay.app.iap2.Iap2SenderSession
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

internal class ReceiverPairingStore(
    private val context: Context?,
) {
    fun load(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        controllerId: String,
    ): PairSetupClient.ReceiverIdentity? {
        val key = key(endpoint, controllerId) ?: return null
        val value = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString(key, null) ?: return null
        return decode(value)
    }

    fun save(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        controllerId: String,
        receiver: PairSetupClient.ReceiverIdentity,
    ) {
        val key = key(endpoint, controllerId) ?: return
        if (receiver.publicKey.size != 32 || receiver.pairingId.isBlank()) return
        val value =
            JSONObject()
                .put("pairingId", receiver.pairingId)
                .put("publicKey", Base64.getEncoder().encodeToString(receiver.publicKey))
                .toString()
        val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
        synchronized(writeLock) { prefs.edit().putString(key, value).apply() }
    }

    /** 用户确认后只删除弹窗对应的旧记录。后续握手保存的新记录不受先前弹窗影响。 */
    fun forgetIfUnchanged(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        controllerId: String,
        expected: PairSetupClient.ReceiverIdentity,
    ): Boolean {
        val key = key(endpoint, controllerId) ?: return false
        val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return false
        return synchronized(writeLock) {
            val current = prefs.getString(key, null)?.let(::decode) ?: return@synchronized false
            if (current.pairingId != expected.pairingId || !current.publicKey.contentEquals(expected.publicKey)) return@synchronized false
            prefs.edit().remove(key).apply()
            true
        }
    }

    private fun decode(value: String): PairSetupClient.ReceiverIdentity? =
        runCatching {
            val stored = JSONObject(value)
            val publicKey = Base64.getDecoder().decode(stored.getString("publicKey"))
            val receiverId = stored.getString("pairingId")
            if (publicKey.size != 32 || receiverId.isBlank()) return null
            PairSetupClient.ReceiverIdentity(receiverId, publicKey)
        }.getOrNull()

    companion object {
        private const val PREFS = "airplay_receiver_pairings"
        private val writeLock = Any()

        fun key(
            endpoint: Iap2SenderSession.CarPlayEndpoint,
            controllerId: String,
        ): String? {
            val instance =
                endpoint.deviceIdentifier?.takeIf { it.isNotBlank() }?.let { "id:${it.lowercase(Locale.ROOT)}" }
                    ?: endpoint.publicKey?.takeIf { it.isNotBlank() }?.let { "pk:${it.lowercase(Locale.ROOT)}" }
                    ?: return null
            return MessageDigest
                .getInstance("SHA-256")
                .digest("$controllerId\n$instance".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}
