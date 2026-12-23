package com.mcarplay.app.net

/**
 * 构造 Shizuku 静默入网用的 `cmd wifi connect-network` 命令（纯函数，单测覆盖）。
 *
 * 语法（AOSP `WifiShellCommand#connect-network`）：
 * ```
 * cmd wifi connect-network <ssid> open|owe|wpa2|wpa3 [<passphrase>] [-m] [-d] [-b <bssid>]
 * ```
 * 要点：
 *  - SSID/密码一律走 [quote]（单引号 + 内嵌单引号转义），名字带空格/中文/引号都不会被
 *    shell 拆开，也不存在命令注入；
 *  - 安全类型按 0x5703 的 `Iap2WirelessSecurity` 映射（0=NONE 1=WEP 2=WPA/WPA2
 *    3=WPA3 过渡 4=WPA3）。WEP 没有对应关键字，按 `wpa2` 试一次（与旧兜底路径一致）；
 *    WPA3 过渡模式同时接受 WPA2，故与 specifier 路径一样用 `wpa2`；
 *  - **命令的 exit=0 不代表已连上**：它只把配置投给 WifiService 就返回，调用方必须
 *    轮询 `cmd wifi status` 等 SSID（见 `SessionController.waitForCarSsid`）。
 */
object WifiConnectCommand {
    /** 车机 CarPlay 长名热点前缀：`Smartphone_connect_<后缀>`。 */
    private const val LONG_HOTSPOT_PREFIX = "Smartphone_connect_"

    /** POSIX shell 单引号字面量（`$`/空格/中文/双引号都原样保留）。 */
    fun quote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"

    internal fun isLongHotspotName(ssid: String): Boolean = ssid.startsWith(LONG_HOTSPOT_PREFIX)

    /**
     * 锋兰达 2024 等车型的 0x5703 把 WPA2/WPA3 过渡 AP 报成 security=2，但车机实际要求 SAE；
     * 启用预设后只对 `Smartphone_connect_*` 强制 wpa3，短名、短密码/开放热点和其它车型保持不变。
     */
    internal fun shouldForceWpa3ForLongName(
        ssid: String,
        passphrase: String,
        securityType: Int,
        enabled: Boolean,
    ): Boolean = enabled && securityType in 2..3 && passphrase.isNotEmpty() && isLongHotspotName(ssid)

    /**
     * live 身份校验使用的有效安全类型候选：启用预设且命中长名强制 WPA3 时按 SAE
     *（iAP2 3/4，对应 `securityTypesOf(SECURITY_TYPE_SAE) = {3, 4}`）校验，其余场景保持
     * 原 [securityType]；非法类型返回空集（调用方按未知处理，不据此判冲突）。
     */
    internal fun effectiveSecurityTypes(
        ssid: String,
        passphrase: String,
        securityType: Int,
        forceWpa3ForLongName: Boolean,
    ): Set<Int> =
        when {
            shouldForceWpa3ForLongName(ssid, passphrase, securityType, forceWpa3ForLongName) -> setOf(3, 4)
            securityType in 0..4 -> setOf(securityType)
            else -> emptySet()
        }

    /**
     * 系统已保存网络行匹配与所有权候选使用的有效 iAP2 安全类型：强制长名 WPA3 时按纯
     * SAE(4)（与实际下发的 `wpa3` 命令一致），否则保持原 [securityType]，保留
     * `WifiSavedNetworks.securityMatches(2, "sae") == false` 的严格语义。
     */
    internal fun effectiveSavedSecurityType(
        ssid: String,
        passphrase: String,
        securityType: Int,
        forceWpa3ForLongName: Boolean,
    ): Int = if (shouldForceWpa3ForLongName(ssid, passphrase, securityType, forceWpa3ForLongName)) 4 else securityType

    /**
     * 完整命令行。仅 [securityType]=0=NONE 且密码为空时按开放热点处理；
     * 安全类型但空密码返回 null，调用方不得合成开放热点。
     *
     * iAP2 securityType=3 是 WPA3 Transition。AOSP 的 `connect-network` 只有 wpa2/wpa3
     * 两种 PSK 配置，过渡 AP 接受 WPA2-PSK，因此默认下发 wpa2；关联后可能是 PSK 也可能是
     * SAE，live identity 对 target=3 同时接受 PSK 与 SAE，避免误判为另一张网络。
     * [forceWpa3ForLongName] 为 true 时，`Smartphone_connect_*` 改用 wpa3（锋兰达 2024 实车
     * 实测可绕过 WPA2 关联的 statusCode=31）。
     *
     * [disableAutojoin] 追加 AOSP `connect-network` 的 `-d`（关闭该网络自动回连）；
     * [hiddenSsid] 追加 `-h`（隐藏 SSID，仅 Android 13+/API 33+ 的 shell 命令支持，由调用方按版本决定）。
     */
    fun build(
        ssid: String,
        passphrase: String,
        securityType: Int,
        macRandomization: String? = null,
        disableAutojoin: Boolean = false,
        hiddenSsid: Boolean = false,
        forceWpa3ForLongName: Boolean = false,
    ): String? {
        if (securityType != 0 && passphrase.isEmpty()) return null
        val open = securityType == 0
        val forceWpa3 = shouldForceWpa3ForLongName(ssid, passphrase, securityType, forceWpa3ForLongName)
        val security =
            when {
                open -> "open"
                securityType == 4 || forceWpa3 -> "wpa3"
                else -> "wpa2"
            }
        // WPA/WPA2 的 64 位十六进制原始 PSK 必须原样作为单个参数传递（不能加引号语义改变）；
        // 由 hex 字符组成的裸参数也不存在 shell 元字符注入风险。
        val rawPskHex =
            !forceWpa3 &&
                (securityType == 2 || securityType == 3) &&
                passphrase.length == 64 &&
                passphrase.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        val credentials = if (open) "" else " " + if (rawPskHex) passphrase else quote(passphrase)
        val randomization =
            when {
                macRandomization.isNullOrBlank() -> ""
                macRandomization in setOf("none", "persistent", "non_persistent") -> " -r $macRandomization"
                else -> return null
            }
        val extraFlags =
            buildString {
                if (disableAutojoin) append(" -d")
                if (hiddenSsid) append(" -h")
            }
        return "cmd wifi connect-network " + quote(ssid) + " " + security + credentials + randomization + extraFlags
    }
}
