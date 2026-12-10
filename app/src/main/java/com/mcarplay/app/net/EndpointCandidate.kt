package com.mcarplay.app.net

import com.mcarplay.app.iap2.CarPlayDeviceIdentifierSource
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.util.DeviceIdentity

/**
 * 一次有界候选竞速中的单个接收端地址。
 *
 * [expectedIdentity] 只取本轮车机端点自带且来源可核对的身份（mDNS 的 `deviceIdentifier`）；
 * 0x4301 参数 3 的命名空间没有公开证据，不能单独授权候选排除或确认胜者。
 */
internal data class EndpointCandidate(
    val host: String,
    val port: Int,
    val expectedIdentity: String,
    val identitySource: EndpointCandidateIdentitySource,
) {
    val label: String get() = "$host:$port"
}

/** 期望身份来自哪个命名空间；只有 Wi-Fi/AirPlay 身份才允许用来排除候选。 */
internal enum class EndpointCandidateIdentitySource { WIFI, TRANSPORT, UNKNOWN }

/** 被候选计划排除的地址及原因（scope 无法核对、身份不可比或实验关闭）。 */
internal data class EndpointCandidateSkip(
    val host: String,
    val reason: String,
)

/**
 * 竞速计划：候选按 [EndpointHosts.raceCandidates] 的 IPv4 → 全局 IPv6 → 链路本地 IPv6
 * 顺序生成，按 IP 字节去重。
 *
 * [blockedReason] 非空表示本轮不进入竞速，调用方必须保持既有单路径解析。
 */
internal data class EndpointCandidatePlan(
    val candidates: List<EndpointCandidate>,
    val skipped: List<EndpointCandidateSkip> = emptyList(),
    val blockedReason: String? = null,
) {
    val raceable: Boolean get() = blockedReason == null && candidates.isNotEmpty()
}

/**
 * 构造竞速计划。
 *
 * 地址来自 [EndpointResolver] 合并后的 `CarPlayEndpoint.ipAddresses`（0x4301、晚到 mDNS
 * 与网关兜底都在这里按同一目标处理），本层只负责有限预算的并行候选。
 * 链路本地 IPv6 只接受当前实际绑定网络的 scope：显式 `%iface` 与绑定接口不一致时改写，
 * 无法核对时只跳过竞速候选；竞速失败后的旧单路径仍可自行补 scope。
 */
internal object EndpointCandidateRacePolicy {
    fun plan(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        enabled: Boolean,
        scopeForLinkLocal: (String) -> String? = { null },
    ): EndpointCandidatePlan {
        if (!enabled) return EndpointCandidatePlan(emptyList(), blockedReason = "experiment-disabled")
        val port = endpoint.airPlayPort
        val expected = endpoint.deviceIdentifier?.trim()?.takeIf { it.isNotEmpty() }
        val expectedMac = EndpointCandidateIdentity.canonicalMac(expected)
        val transportMac = EndpointCandidateIdentity.canonicalMac(endpoint.peerAddress)
        val transportComparable = transportMac != null && !EndpointCandidateIdentity.isPlaceholderMac(transportMac)
        val identitySource =
            when {
                expected == null || expectedMac == null -> EndpointCandidateIdentitySource.UNKNOWN
                EndpointCandidateIdentity.isPlaceholderMac(expectedMac) -> EndpointCandidateIdentitySource.UNKNOWN
                !transportComparable -> EndpointCandidateIdentitySource.UNKNOWN
                transportMac == expectedMac -> EndpointCandidateIdentitySource.TRANSPORT
                endpoint.deviceIdentifierSource == CarPlayDeviceIdentifierSource.MDNS -> EndpointCandidateIdentitySource.WIFI
                else -> EndpointCandidateIdentitySource.UNKNOWN
            }
        val identityBlocked =
            when {
                expected == null -> "identity-unavailable"
                identitySource == EndpointCandidateIdentitySource.UNKNOWN && expectedMac == null -> "identity-unverifiable"
                identitySource == EndpointCandidateIdentitySource.UNKNOWN &&
                    EndpointCandidateIdentity.isPlaceholderMac(requireNotNull(expectedMac)) -> "identity-unverifiable"
                identitySource == EndpointCandidateIdentitySource.UNKNOWN -> "identity-source-unknown"
                identitySource == EndpointCandidateIdentitySource.TRANSPORT -> "identity-transport"
                else -> null
            }
        val hosts = ArrayList<String>()
        val skipped = ArrayList<EndpointCandidateSkip>()
        EndpointHosts.raceCandidates(endpoint.ipAddresses).forEach { rawHost ->
            val host =
                if (EndpointHosts.isLinkLocalIpv6(rawHost)) {
                    val actualScope = scopeForLinkLocal(rawHost)?.trim()?.removePrefix("%")?.takeIf { it.isNotEmpty() }
                    if (actualScope == null) {
                        skipped +=
                            EndpointCandidateSkip(
                                rawHost,
                                if (EndpointHosts.hasExplicitScope(rawHost)) {
                                    "link-local-scope-unverifiable"
                                } else {
                                    "link-local-scope-missing"
                                },
                            )
                        return@forEach
                    }
                    "${EndpointHosts.stripScope(rawHost)}%$actualScope"
                } else {
                    rawHost
                }
            hosts += host
        }
        val blockedReason =
            when {
                port !in 1..65535 -> "port-unavailable"
                identityBlocked != null -> identityBlocked
                hosts.isEmpty() -> "no-candidate"
                else -> null
            }
        val candidates =
            if (blockedReason == null) {
                hosts.map { host ->
                    EndpointCandidate(
                        host = host,
                        port = port,
                        expectedIdentity = requireNotNull(expected),
                        identitySource = identitySource,
                    )
                }
            } else {
                emptyList()
            }
        return EndpointCandidatePlan(
            candidates = candidates,
            skipped = skipped,
            blockedReason = blockedReason,
        )
    }
}

/** 本轮 `/info` 能提供的接收端身份字段。 */
internal data class EndpointCandidateObservedIdentity(
    val deviceId: String?,
    val macAddress: String?,
)

internal enum class EndpointCandidateIdentityVerdict { MATCH, MISMATCH, UNKNOWN }

/**
 * 比较 0x4301/mDNS 给出的期望身份与候选 `/info` 自报身份。
 *
 * 只有期望值和观测值都能规范化为同一个 MAC 命名空间时才允许 MISMATCH；UUID、占位 ID、
 * 非 MAC 文本、蓝牙 MAC（等于 ACL peer）、蓝牙占位/不可用地址和无法规范化的值一律
 * UNKNOWN，让调用方保留旧单路径而不是永久排除可能有效的车机地址。
 *
 * 只有 `CarPlayEndpoint.deviceIdentifierSource == MDNS` 且与蓝牙 peer 不同的身份才允许排除。
 * 0x4301 参数 3、peer 缺失、蓝牙占位地址和无法规范化的值一律保守判 UNKNOWN/TRANSPORT；
 * 该 under-generalization 是默认关闭实验的安全边界，只有 L3/L4 证据才能放宽。
 */
internal object EndpointCandidateIdentity {
    fun verdict(
        expected: String?,
        observed: EndpointCandidateObservedIdentity,
        source: EndpointCandidateIdentitySource,
    ): EndpointCandidateIdentityVerdict {
        if (source != EndpointCandidateIdentitySource.WIFI) return EndpointCandidateIdentityVerdict.UNKNOWN
        val expectedMac = canonicalMac(expected) ?: return EndpointCandidateIdentityVerdict.UNKNOWN
        if (isPlaceholderMac(expectedMac)) return EndpointCandidateIdentityVerdict.UNKNOWN
        val observedMacs =
            listOfNotNull(
                canonicalMac(observed.deviceId),
                canonicalMac(observed.macAddress),
            ).filterNot(::isPlaceholderMac)
        if (observedMacs.isEmpty()) return EndpointCandidateIdentityVerdict.UNKNOWN
        return if (observedMacs.any { it == expectedMac }) {
            EndpointCandidateIdentityVerdict.MATCH
        } else {
            EndpointCandidateIdentityVerdict.MISMATCH
        }
    }

    /** 仅接受标准 MAC 形式；UUID、名称、占位字符串等返回 null。 */
    fun canonicalMac(value: String?): String? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val hex = trimmed.replace(":", "").replace("-", "")
        if (hex.length != 12) return null
        if (!hex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
        return hex.lowercase()
    }

    fun isPlaceholderMac(mac: String): Boolean {
        val normalized = mac.lowercase()
        return normalized == "000000000000" ||
            normalized == "ffffffffffff" ||
            normalized == DeviceIdentity.PLACEHOLDER_MAC.replace(":", "").lowercase()
    }
}
