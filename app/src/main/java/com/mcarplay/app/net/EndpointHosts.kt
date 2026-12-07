package com.mcarplay.app.net

/**
 * 接收端地址候选的排序与判定（纯函数，单测覆盖）。
 *
 * 背景：安卓端很容易把「有地址」误判成「有 IPv4 地址」——奥迪 MIB3 的
 * `_airplay._tcp` 只发布链路本地 IPv6（`fe80::…%wlan0`）时，旧代码会把它整条
 * 丢掉，然后退到 `网关:7000` 兜底；而 4xxx 固件车机的网关/端口未必是
 * `10.174.189.1:7000`，于是永远连不上（2026-10-19 用户反馈的 4851 即此类）。
 *
 * 排序策略（真 iPhone / catplay 也是直接使用 Bonjour 给的地址）：
 *  1. IPv4 —— 安卓上最稳；
 *  2. 全局 IPv6；
 *  3. 链路本地 IPv6（必须带 scope 才能用，保留原样由调用方补 `%iface`）。
 * 同一个地址的带/不带 scope 形式视为重复，只保留先出现的。
 */
object EndpointHosts {
    fun isIpv4(host: String): Boolean = host.contains('.') && !host.contains(':')

    fun isIpv6(host: String): Boolean = host.contains(':')

    fun isLinkLocalIpv6(host: String): Boolean {
        val normalized = host.substringBefore('%').lowercase()
        return normalized.startsWith("fe80:") ||
            normalized == "fe80" ||
            normalized.startsWith("fe8") ||
            normalized.startsWith("fe9") ||
            normalized.startsWith("fea") ||
            normalized.startsWith("feb")
    }

    /** 去掉 `%wlan0` / `%3` 这类 scope 后缀。 */
    fun stripScope(host: String): String = host.substringBefore('%')

    /** 地址文本是否自带非空 scope（`fe80::1%wlan0` / `fe80::1%3`）。 */
    fun hasExplicitScope(host: String): Boolean = host.substringAfter('%', "").isNotBlank()

    /**
     * 链路本地 IPv6 但缺少实际 scope。
     *
     * 这类地址不能靠猜测其它接口补 scope：Java 会把它发到错误链路，或报
     * `Network is unreachable`。候选竞速计划必须按当前实际绑定网络补 scope 或直接跳过。
     */
    fun isLinkLocalWithoutScope(host: String): Boolean = isLinkLocalIpv6(host) && !hasExplicitScope(host)

    /**
     * 接收端是否给出了可尝试的地址（IPv4 或 IPv6 都算）。
     * 供「端点是否自足」「是否需要 mDNS 补全」判断，勿再写 `contains('.')`。
     */
    fun hasUsable(addresses: List<String>): Boolean = candidates(addresses).isNotEmpty()

    /**
     * 规范化地址键：只解析字面量 IPv4/IPv6，绝不调用 `InetAddress.getByName`（避免在
     * 配对/回退线程上触发无界 DNS）。主机名、畸形点分/冒号文本返回 null。
     */
    fun addressKey(host: String): String? {
        val base = stripScope(host.trim())
        val bytes = ipv4Bytes(base) ?: ipv6Bytes(base) ?: return null
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun ipv4Bytes(host: String): ByteArray? {
        if (!isIpv4(host)) return null
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (index in parts.indices) {
            val value = parts[index].toIntOrNull()?.takeIf { it in 0..255 } ?: return null
            bytes[index] = value.toByte()
        }
        return bytes
    }

    private fun ipv6Bytes(host: String): ByteArray? {
        if (!isIpv6(host)) return null
        val groups = expandIpv6(host) ?: return null
        val bytes = ByteArray(16)
        for (index in 0 until 8) {
            val value = groups[index].toInt(16)
            bytes[index * 2] = (value shr 8).toByte()
            bytes[index * 2 + 1] = value.toByte()
        }
        return bytes
    }

    /** 两个地址文本是否指向同一 IP（忽略 scope 与 IPv6 压缩形式）。 */
    fun sameAddress(
        first: String,
        second: String,
    ): Boolean {
        val a = addressKey(first)
        val b = addressKey(second)
        return if (a != null && b != null) a == b else stripScope(first).equals(stripScope(second), ignoreCase = true)
    }

    /**
     * 竞速候选排序：与 [candidates] 相同的 IPv4 → 全局 IPv6 → 链路本地 IPv6 顺序，
     * 但按 IP 字节去重，并在同一链路本地地址的多个 scope 形式中优先保留显式 scope。
     * 默认单路径仍使用 [candidates]，不改既有文本去重语义。
     */
    fun raceCandidates(addresses: List<String>): List<String> {
        val ipv4 = addresses.filter(::isIpv4)
        val globalIpv6 = addresses.filter { isIpv6(it) && !isLinkLocalIpv6(it) }
        val linkLocal = addresses.filter(::isLinkLocalIpv6)
        val selected = LinkedHashMap<String, String>()

        fun add(host: String) {
            val trimmed = host.trim()
            val key = addressKey(trimmed) ?: return
            val existing = selected[key]
            if (existing == null) {
                selected[key] = trimmed
            } else if (!hasExplicitScope(existing) && hasExplicitScope(trimmed)) {
                selected[key] = trimmed
            }
        }
        ipv4.forEach(::add)
        globalIpv6.forEach(::add)
        linkLocal.forEach(::add)
        return selected.values.toList()
    }

    /** 排序 + 去重。空串/纯 scope 一律剔除。 */
    fun candidates(addresses: List<String>): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>(addresses.size)

        fun add(host: String) {
            val trimmed = host.trim()
            if (trimmed.isEmpty()) return
            val base = stripScope(trimmed)
            if (base.isEmpty()) return
            if (!isIpv4(base) && !isIpv6(base)) return
            val key = base.lowercase()
            if (seen.add(key)) out += trimmed
        }
        addresses.filter(::isIpv4).forEach(::add)
        addresses.filter { isIpv6(it) && !isLinkLocalIpv6(it) }.forEach(::add)
        addresses.filter(::isLinkLocalIpv6).forEach(::add)
        return out
    }

    /**
     * 默认路由网关的兜底候选（mDNS 失败时用网关当车机地址）：剔除未指定地址
     * （`0.0.0.0` / `::`，即无网关的直连默认路由）后按 [candidates] 排序。
     *
     * 只取第一条默认路由会被路由顺序左右：CarPToCarL 1.2.20 在奥迪 4910 上看到排第一的是
     * IPv6 链路本地网关，8 次重连都打在这个从没通过的地址上，而同一会话 mDNS 给过可用的
     * IPv4（`docs/RELATED-PROJECTS-2026-11-05.md` 第 2 项）。
     */
    fun gatewayCandidates(
        defaultRouteGateways: List<String>,
        dhcpServer: String? = null,
    ): List<String> {
        val gateways = candidates(defaultRouteGateways.filterNot(::isUnspecified))
        if (gateways.isNotEmpty()) return gateways
        return candidates(listOfNotNull(dhcpServer).filterNot(::isUnspecified))
    }

    /** `0.0.0.0` 或 `::`（任意写法、可带 scope）。 */
    fun isUnspecified(host: String): Boolean {
        val base = stripScope(host.trim())
        if (isIpv4(base)) return base.split('.').let { parts -> parts.size == 4 && parts.all { it.toIntOrNull() == 0 } }
        return expandIpv6(base)?.all { it == "0000" } == true
    }

    /**
     * 地址是否属于「本机所在的车机网段」。
     *
     * - IPv4：与本地 IPv4 的 /24 前缀一致（沿用旧过滤，防误连同一 WiFi 上的 Mac）；
     * - IPv6 链路本地：天然只在本链路，直接接受；
     * - IPv6 全局：与本地某个 IPv6 地址的前 64 位一致才接受（拿不到本地 IPv6 时拒绝，
     *   宁可退回网关兜底，也不把公网/家庭网络的 AirPlay 设备当车机）。
     */
    fun isSameNetwork(
        host: String,
        localIpv4: String?,
        localIpv6: List<String> = emptyList(),
    ): Boolean {
        if (isIpv4(host)) {
            val prefix = localIpv4?.substringBeforeLast('.')?.plus(".")
            return prefix == null || host.startsWith(prefix)
        }
        if (!isIpv6(host)) return false
        if (isLinkLocalIpv6(host)) return true
        val candidate = ipv6Prefix64(host) ?: return false
        return localIpv6.any { ipv6Prefix64(it) == candidate }
    }

    /** IPv6 的前 64 位（前 4 组 hextet，展开后比较；解析失败返回 null）。 */
    fun ipv6Prefix64(host: String): String? {
        val groups = expandIpv6(stripScope(host)) ?: return null
        return groups.take(4).joinToString(":")
    }

    /** 把 IPv6 文本展开为 8 组（只接受一个合法的 `::` 压缩），返回小写 hextet 列表。 */
    private fun expandIpv6(host: String): List<String>? {
        if (!host.contains(':')) return null
        val doubleColon = host.indexOf("::")
        if (doubleColon >= 0 && host.indexOf("::", doubleColon + 2) >= 0) return null
        val head: List<String>
        val tail: List<String>
        if (doubleColon >= 0) {
            val before = host.substring(0, doubleColon)
            val after = host.substring(doubleColon + 2)
            if (before.startsWith(':') || before.endsWith(':') || after.startsWith(':') || after.endsWith(':')) return null
            head = if (before.isEmpty()) emptyList() else before.split(':')
            tail = if (after.isEmpty()) emptyList() else after.split(':')
            if (head.any { it.isEmpty() } || tail.any { it.isEmpty() }) return null
            if (head.size + tail.size >= 8) return null
        } else {
            head = host.split(':')
            tail = emptyList()
            if (head.size != 8 || head.any { it.isEmpty() }) return null
        }
        val fill = 8 - head.size - tail.size
        val groups = ArrayList<String>(8)
        groups += head
        repeat(fill) { groups += "0" }
        groups += tail
        if (groups.size != 8) return null
        if (groups.any { it.length !in 1..4 || it.any { c -> c.digitToIntOrNull(16) == null } }) return null
        return groups.map { it.lowercase().padStart(4, '0') }
    }
}
