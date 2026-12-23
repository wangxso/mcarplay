package com.mcarplay.app.airplay

import java.io.IOException

internal class PairingRejectedException(
    val path: String,
    val state: Int,
    val errorCode: Int,
) : IOException("$path state=$state TLV error=$errorCode(${PairingErrorCode.of(errorCode).label})")

internal class PairVerifyPeerMismatchException(
    val identifierChanged: Boolean,
    val signatureVerified: Boolean,
) : IOException(
        if (identifierChanged) "pair-verify: 接收端身份与已保存配对不符" else "pair-verify: 接收端签名校验失败",
    )

internal class SavedPairingRecoveryException(
    cause: IOException,
) : IOException("已保存的配对无法恢复 - ${cause.message}", cause) {
    val receiverKeyRejected: Boolean
        get() =
            when (val error = cause) {
                is PairVerifyPeerMismatchException -> !error.signatureVerified
                is PairSetupKeyMismatchException -> true
                else -> false
            }
}

private class PairSetupKeyMismatchException : IOException("pair-setup: 接收端公钥与原长期公钥不符")

internal fun decodePairingResponse(
    path: String,
    expectedState: Int,
    body: ByteArray,
): Map<Int, ByteArray> {
    val response = Tlv8.decode(body)
    val state = response[Tlv8.TYPE_STATE]?.firstOrNull()?.toInt()?.and(0xFF) ?: 0
    val error = response[Tlv8.TYPE_ERROR]?.firstOrNull()?.toInt()?.and(0xFF)
    if (error != null) throw PairingRejectedException(path, state, error)
    if (state != expectedState) throw IOException("$path state=$state expected=$expectedState")
    return response
}

internal class PairingHandshake(
    private val identity: ControllerIdentity,
    private val transport: () -> TlvTransport,
    private val reconnect: () -> Unit,
    private val log: (String) -> Unit,
    private val onSetupForbidden: () -> Unit = {},
    /** 已保存的配对无法复用时，报告固定原因。恢复成功后由调用方替换记录。 */
    private val onSavedPairingIssue: (String) -> Unit = {},
    /** pair-setup 完成（M6 通过）；复用已保存信任或 403 后直接 verify 时不调用。 */
    private val onSetupComplete: () -> Unit = {},
    private val retry: Boolean = true,
) {
    data class Result(
        val keys: PairVerifyClient.ControlKeys,
        val receiver: PairSetupClient.ReceiverIdentity?,
    )

    fun run(
        remembered: PairSetupClient.ReceiverIdentity?,
        advertisedKey: ByteArray?,
    ): Result {
        if (remembered == null) return register(advertisedKey)

        log("PAIRING: stage=VERIFY reuse=true")
        val reason =
            try {
                return Result(verify(remembered.publicKey, remembered.pairingId), remembered)
            } catch (error: PairVerifyPeerMismatchException) {
                onSavedPairingIssue(if (error.signatureVerified) "identity_mismatch" else "signature_mismatch")
                if (!error.signatureVerified) throw SavedPairingRecoveryException(error)
                "已保存的信任与接收端身份不符"
            } catch (error: PairingRejectedException) {
                if (error.code != PairingErrorCode.AUTHENTICATION) throw error
                onSavedPairingIssue("authentication_rejected")
                if (!retry) throw error
                "已保存的信任被明确拒绝"
            }
        log("PAIRING: $reason——换新连接重新注册一次")
        try {
            reconnect()
            return register(advertisedKey, remembered.publicKey)
        } catch (error: IOException) {
            // 恢复只试一次。旧记录保留到同一长期密钥签署的新配对通过 M4。
            throw SavedPairingRecoveryException(error)
        }
    }

    private fun register(
        advertisedKey: ByteArray?,
        savedKey: ByteArray? = null,
    ): Result {
        log("PAIRING: stage=SETUP reuse=false")
        val receiver =
            try {
                PairSetupClient(identity, transport(), log).run()
            } catch (error: IOException) {
                if (savedKey != null || !error.message.orEmpty().contains("403")) throw error
                onSetupForbidden()
                if (!retry) throw error
                log("PAIRING: pair-setup 被 403 拒绝——换新连接尝试 pair-verify")
                reconnect()
                return Result(verify(advertisedKey, null), null)
            }
        if (savedKey != null) {
            if (receiver == null || receiver.pairingId.isBlank()) throw IOException("pair-setup: 接收端未提供可验证的身份")
            if (!receiver.publicKey.contentEquals(savedKey)) {
                onSavedPairingIssue("recovery_key_mismatch")
                throw PairSetupKeyMismatchException()
            }
        }
        onSetupComplete()
        log("PAIRING: stage=VERIFY reuse=false")
        return Result(verify(receiver?.publicKey ?: advertisedKey, receiver?.pairingId), receiver)
    }

    private fun verify(
        publicKey: ByteArray?,
        receiverId: String?,
    ): PairVerifyClient.ControlKeys = PairVerifyClient(identity, transport(), log).run(publicKey, receiverId)
}
