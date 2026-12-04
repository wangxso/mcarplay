package com.mcarplay.app.net

import com.mcarplay.app.iap2.Iap2SenderSession

/**
 * 一次有界候选竞速中的单个接收端地址。
 *
 * [expectedIdentity] 只取本轮车机端点自带的身份（0x4301 的 `deviceIdentifier`）；
 * 没有权威身份时不能仅凭 socket 连通确认胜者，调用方应保持原单路径逻辑。
 */
internal data class EndpointCandidate(
    val host: String,
    val port: Int,
    val expectedIdentity: String,
) {
    val label: String get() = "$host:$port"
}

/** 被候选计划排除的地址及原因（scope 缺失、身份缺失或实验关闭）。 */
internal data class EndpointCandidateSkip(
    val host: String,
    val reason: String,
)

/**
 * 竞速计划：候选按 [EndpointHosts.candidates] 的 IPv4 → 全局 IPv6 → 链路本地 IPv6 顺序生成。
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
 * 链路本地 IPv6 只接受显式 scope，或由调用方按**当前实际绑定的车机网络接口**给出的 scope；
 * 绝不借用其它 Wi-Fi/以太网接口，避免把 `fe80::` 发到错误链路。
 */
internal object EndpointCandidateRacePolicy {
    fun plan(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        enabled: Boolean,
        scopeForLinkLocal: (String) -> String? = { null },
    ): EndpointCandidatePlan {
        if (!enabled) return EndpointCandidatePlan(emptyList(), blockedReason = "experiment-disabled")
        val port = endpoint.airPlayPort
        val identity = endpoint.deviceIdentifier?.trim()?.takeIf { it.isNotEmpty() }
        val hosts = ArrayList<String>()
        val skipped = ArrayList<EndpointCandidateSkip>()
        // 同 base 的显式 scope 形式优先，避免 0x4301 的无 scope 链路本地把 mDNS 的可用 scope 去重掉。
        val orderedAddresses =
            endpoint.ipAddresses.filterNot(EndpointHosts::isLinkLocalWithoutScope) +
                endpoint.ipAddresses.filter(EndpointHosts::isLinkLocalWithoutScope)
        EndpointHosts.candidates(orderedAddresses).forEach { rawHost ->
            val host =
                if (EndpointHosts.isLinkLocalWithoutScope(rawHost)) {
                    val scope = scopeForLinkLocal(rawHost)?.trim()?.removePrefix("%")?.takeIf { it.isNotEmpty() }
                    if (scope == null) {
                        skipped += EndpointCandidateSkip(rawHost, "link-local-scope-missing")
                        return@forEach
                    }
                    "${EndpointHosts.stripScope(rawHost)}%$scope"
                } else {
                    rawHost
                }
            hosts += host
        }
        val blockedReason =
            when {
                port !in 1..65535 -> "port-unavailable"
                identity == null -> "identity-unavailable"
                hosts.isEmpty() -> "no-candidate"
                else -> null
            }
        val candidates =
            if (blockedReason == null) {
                hosts.map { host -> EndpointCandidate(host = host, port = port, expectedIdentity = requireNotNull(identity)) }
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
 * MAC 形式的身份按 12 位十六进制归一（大小写、`:`/`-` 分隔符不敏感）；
 * 只有明确不相等才算 MISMATCH。任一字段缺失或格式不可比时返回 UNKNOWN，
 * 让调用方退回已验证的单路径，而不是误判为错误接收端。
 */
internal object EndpointCandidateIdentity {
    fun verdict(
        expected: String?,
        observed: EndpointCandidateObservedIdentity,
    ): EndpointCandidateIdentityVerdict {
        val expectedKey = canonical(expected) ?: return EndpointCandidateIdentityVerdict.UNKNOWN
        val values = listOfNotNull(observed.deviceId, observed.macAddress).mapNotNull(::canonical)
        if (values.isEmpty()) return EndpointCandidateIdentityVerdict.UNKNOWN
        return if (values.any { it == expectedKey }) {
            EndpointCandidateIdentityVerdict.MATCH
        } else {
            EndpointCandidateIdentityVerdict.MISMATCH
        }
    }

    fun canonical(value: String?): String? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val hex = trimmed.replace(":", "").replace("-", "")
        return if (hex.length == 12 && hex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            hex.lowercase()
        } else {
            trimmed.lowercase()
        }
    }
}
