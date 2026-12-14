package com.mcarplay.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.URL
import java.net.URLConnection

/**
 * 本进程的外网出口选择。
 *
 * 入网路径用 `bindProcessToNetwork` 把默认路由绑到车机热点，而热点可能没有互联网；
 * 更新检查等外网请求若直接 `URL.openConnection()`，会跟着进程默认网络撞死在热点上。
 * 这里按能力快照显式挑一个可用网络，再用 `Network.openConnection()` 建连。
 *
 * 选择顺序（更新场景）：
 * 1. 已验证、未绑定为投影 Wi-Fi 的系统默认网络（VPN/蜂窝/家用 Wi-Fi 都算）；
 * 2. 已验证的蜂窝；
 * 3. 其它已验证、非投影 Wi-Fi 的网络；
 * 4. 有 INTERNET 的蜂窝（尚未验证）；
 * 5. 任意已验证网络（包括投影 Wi-Fi）；
 * 6. 任意非投影 Wi-Fi。
 * 俘虏门户（CAPTIVE_PORTAL）一律跳过。
 *
 * [select] 返回 null 表示默认路由已满足，调用方应继续使用 `URL.openConnection()`；
 * 只有需要绕开当前默认网络时才返回显式 [Network]。
 */
object InternetRoute {
    @Volatile
    private var manager: ConnectivityManager? = null

    /** 必须在进程入口调用一次；未初始化时 [select] 返回 null，行为退回系统默认路由。 */
    fun initialize(context: Context) {
        manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    }

    /** 返回需要显式使用的网络；null = 当前默认网络可用或没有更好的选择。 */
    fun select(): Network? {
        val connectivityManager = manager ?: return null
        val active = runCatching { connectivityManager.activeNetwork }.getOrNull()
        val bound = runCatching { connectivityManager.boundNetworkForProcess }.getOrNull()
        val networks = LinkedHashSet<Network>()
        active?.let { networks += it }
        bound?.let { networks += it }
        @Suppress("DEPRECATION")
        runCatching { connectivityManager.allNetworks }.getOrNull()?.forEach { networks += it }
        val candidates =
            networks.mapNotNull { network ->
                val capabilities =
                    runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()
                        ?: return@mapNotNull null
                candidate(network, capabilities, active, bound)
            }
        return selectUpdateNetwork(active, bound, candidates)
    }

    /** 按 [select] 的策略打开连接；没有显式路由时退回默认网络。 */
    fun openConnection(url: URL): URLConnection {
        val selected = select() ?: return url.openConnection()
        return try {
            selected.openConnection(url)
        } catch (_: Exception) {
            // 选中的网络在打开瞬间失效时，退回默认路由让上层拿到真实错误。
            url.openConnection()
        }
    }

    private fun candidate(
        network: Network,
        capabilities: NetworkCapabilities,
        active: Network?,
        bound: Network?,
    ): InternetNetworkCandidate<Network> {
        val isWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        return InternetNetworkCandidate(
            token = network,
            isBoundProjectionWifi = network == bound && isWifi,
            isSystemDefault = network == active,
            hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            isCaptivePortal = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
            isCellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            isWifi = isWifi,
        )
    }
}

internal data class InternetNetworkCandidate<T>(
    val token: T,
    val isBoundProjectionWifi: Boolean,
    val isSystemDefault: Boolean,
    val hasInternet: Boolean,
    val isValidated: Boolean,
    val isCaptivePortal: Boolean,
    val isCellular: Boolean,
    val isWifi: Boolean,
)

/** 纯选择逻辑，便于 JVM 覆盖；[active] 是系统默认网络，[bound] 是进程绑定网络。 */
internal fun <T> selectUpdateNetwork(
    active: T?,
    bound: T?,
    candidates: List<InternetNetworkCandidate<T>>,
): T? {
    val usable = candidates.filter { it.hasInternet && !it.isCaptivePortal }
    val chosen =
        usable.firstOrNull { !it.isBoundProjectionWifi && it.isSystemDefault && it.isValidated }
            ?: usable.firstOrNull { !it.isBoundProjectionWifi && it.isCellular && it.isValidated }
            ?: usable.firstOrNull { !it.isBoundProjectionWifi && it.isValidated }
            ?: usable.firstOrNull { !it.isBoundProjectionWifi && it.isCellular }
            ?: usable.firstOrNull { it.isValidated }
            ?: usable.firstOrNull { !it.isBoundProjectionWifi }
            ?: return null
    // `active` 是系统默认，`bound` 是进程默认；URL.openConnection() 跟随的是后者。
    // 只有当进程默认路由（未绑定时即系统默认）已经等于选中网络时，才不需要显式指定。
    if (chosen.token == bound || (chosen.token == active && bound == null)) return null
    return chosen.token
}
