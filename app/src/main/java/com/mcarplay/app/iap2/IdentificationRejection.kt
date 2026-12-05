package com.mcarplay.app.iap2

import java.io.IOException
import java.nio.charset.CharacterCodingException

/** 0x1D03 明确拒绝的可选项。收发方向以配件为准，只影响本轮是否使用该项。 */
internal data class IdentificationRejection(
    val eaProtocolField: Boolean,
    val accessorySends: Set<Int>,
    val accessoryReceives: Set<Int>,
) {
    companion object {
        // 只处理本端有独立开关的可选步骤。身份、MFi、CarPlay 交接消息都不能在此豁免。
        private val optionalSends = setOf(Iap2MessageIds.START_HID, Iap2MessageIds.EA_SESSION_STATUS)
        private val optionalReceives = setOf(Iap2MessageIds.EA_OPEN_SESSION, Iap2MessageIds.EA_CLOSE_SESSION)

        fun parse(body: ByteArray): IdentificationRejection {
            val params = completeParams(body) ?: invalidRejection()
            if (params.isEmpty() || params.distinctBy { it.id }.size != params.size) invalidRejection()
            var eaProtocolField = false
            var sends = emptySet<Int>()
            var receives = emptySet<Int>()
            for (param in params) {
                when (param.id) {
                    6 -> sends = rejectedMessages(param, optionalSends)
                    7 -> receives = rejectedMessages(param, optionalReceives)
                    10 -> {
                        if (param.value.isNotEmpty()) invalidRejection()
                        eaProtocolField = true
                    }
                    else -> invalidRejection()
                }
            }
            return IdentificationRejection(eaProtocolField, sends, receives)
        }

        private fun rejectedMessages(
            param: Iap2Csm.Param,
            optional: Set<Int>,
        ): Set<Int> {
            if (param.value.isEmpty() || param.value.size % 2 != 0) invalidRejection()
            val ids = param.asU16List()
            if (!optional.containsAll(ids) || ids.distinct().size != ids.size) invalidRejection()
            return ids.toSet()
        }

        private fun invalidRejection(): Nothing = throw IOException("iAP2 0x1d03 未明确指出可降级的可选项")
    }
}

/** 首次及补问都用同一个绝对期限。手机只发无参数的 0x1D00，身份始终由车机提供。 */
internal fun readAccessoryIdentification(
    deadline: Long,
    request: (deadline: Long, retry: Boolean) -> Iap2Csm.Frame,
    log: (String) -> Unit,
): Pair<Iap2Csm.Frame, IdentificationRejection?> {
    val first = request(deadline, false)
    if (first.messageId == Iap2MessageIds.IDENTIFICATION_INFORMATION) return first to null
    check(first.messageId == Iap2MessageIds.IDENTIFICATION_REJECTED)
    val rejected = IdentificationRejection.parse(first.body)
    // 只有全为白名单字段和消息号时才记录 TLV，不输出未知载荷。
    log("iap2 rx=0x1d03 本轮可选项被拒 tlv=" + first.body.joinToString("") { "%02x".format(it) } + "，重新请求车机身份")
    val info = request(deadline, true)
    if (info.messageId == Iap2MessageIds.IDENTIFICATION_REJECTED) throw IOException("iAP2 车机再次拒绝识别 0x1d03")
    if (info.messageId != Iap2MessageIds.IDENTIFICATION_INFORMATION || !validIdentity(info.body, rejected)) {
        throw IOException("iAP2 识别降级后未收到有效的 0x1d01")
    }
    return info to rejected
}

/** 只在拒绝后的补问中严格核对身份文本和本端要使用的清单，防止把残帧当成身份。 */
private fun validIdentity(
    body: ByteArray,
    rejected: IdentificationRejection,
): Boolean {
    val params = completeParams(body)?.groupBy { it.id } ?: return false
    if (!(0..5).all { params[it]?.singleOrNull()?.validIdentificationString() == true }) return false
    for (id in 6..7) {
        val entries = params[id] ?: continue
        val value = entries.singleOrNull()?.value ?: return false
        if (value.size % 2 != 0) return false
    }
    for (id in 10..12) {
        val entries = params[id] ?: continue
        // 无值的拒绝项 10 没有协议号，多条同号组件时无法确定应关闭哪一条。
        if (id == 10 && rejected.eaProtocolField && entries.size > 1) return false
        for (field in entries) {
            // 11、12 也可能是普通文本。只有具有协议号和协议名的组才作为本仓库识别的 EA 组件。
            if (id != 10 && field.validIdentificationString()) continue
            val group = completeParams(field.value) ?: return false
            if (group.singleOrNull { it.id == 0 }?.value?.size != 1 ||
                group.singleOrNull { it.id == 1 }?.validIdentificationString() != true
            ) {
                return false
            }
        }
    }
    return true
}

private fun Iap2Csm.Param.validIdentificationString(): Boolean {
    val nul = value.indexOf(0)
    if (nul <= 0 || (nul until value.size).any { value[it] != 0.toByte() }) return false
    return try {
        value.decodeToString(endIndex = nul, throwOnInvalidSequence = true).isNotBlank()
    } catch (_: CharacterCodingException) {
        false
    }
}

/** 认证帧的参数 0 分别承载证书和挑战应答。拒绝后的流程必须等到实际载荷。 */
internal fun hasMfiPayload(frame: Iap2Csm.Frame): Boolean =
    completeParams(frame.body)?.singleOrNull { it.id == 0 }?.value?.isNotEmpty() == true

// 通用 parseParams 会保留合法前缀；做降级决定时须核对整个 TLV 体都已消费。
private fun completeParams(body: ByteArray): List<Iap2Csm.Param>? =
    Iap2Csm.parseParams(body).takeIf { params -> params.sumOf { 4 + it.value.size } == body.size }
