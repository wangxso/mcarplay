package com.mcarplay.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.URL
import java.net.URLConnection

/**
 * 本进程的外网出口选择。
 *
 * 入网路径用 `bindProcessToNetwork` 把默认路由绑到车机热点，而热点可能没有互联网；
 * 更新检查、天气、调试桥等外网请求若直接 `URL.openConnection()`，会跟着进程默认网络撞死在热点上。
 * 这里按能力快照显式挑一个可用网络，再用 `Network.openConnection()` 建连。
 *
 * 快照与判定统一由 [InternetNetworkCandidate]、[InternetRouteSnapshot] 和纯函数
 * [selectInternetNetwork] 提供：俘虏门户（CAPTIVE_PORTAL）一律跳过，VPN 视为普通可用出口，
 * 进程绑定的 Wi-Fi 统一标记为投影 Wi-Fi（[isProjectionWifiBinding]）。
 *
 * 更新场景的选择顺序见 [InternetRoutePreference.PHONE]：
 * 1. 已验证、未绑定为投影 Wi-Fi 的系统默认网络（VPN/蜂窝/家用 Wi-Fi 都算）；
 * 2. 已验证的蜂窝；
 * 3. 其它已验证、非投影 Wi-Fi 的网络；
 * 4. 有 INTERNET 的蜂窝（尚未验证）；
 * 5. 其它非投影 Wi-Fi；
 * 6. 任意已验证网络（包括投影 Wi-Fi）；
 * 7. 任意可用网络（包括未验证的投影 Wi-Fi）。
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
        val snapshot = AndroidInternetRoute.snapshot(connectivityManager)
        val chosen = selectInternetNetwork(InternetRoutePreference.PHONE, snapshot.candidates)
        return selectExplicitNetwork(chosen, snapshot.active, snapshot.bound)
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
}

/**
 * 订阅式的互联网通道选择器（remote 调试桥使用）：持续跟踪蜂窝网络作为兜底。
 *
 * 为什么需要它（2026-10-21 DiPlay 实车会话定谳）：加入车机热点用的是
 * `WifiNetworkSpecifier` + 进程绑定网络——会话期间**本进程所有默认 socket 都路由到
 * 车机热点**，而热点没有互联网，调试桥的 WebSocket 在「加入热点」那一毫秒即断。
 * 多网络 socket 是 Android 的标准解法：从兜底 `Network.socketFactory` 建 socket、
 * DNS 也走该网络，与进程默认路由解耦，车机会话期间照常收日志。
 *
 * 选择策略见 [current]：默认网络已验证（正常 WiFi/蜂窝日常态）→ 走默认；
 * 未验证/投影 Wi-Fi/俘虏门户 → 兜底。持续跟踪蜂窝但不跟踪 WiFi 的原因：车机热点这类
 * specifier 网络同样可能上报 NET_CAPABILITY_INTERNET（未经过验证），
 * 按「WiFi 且有 INTERNET」挑会正好选中车机热点。
 */
class InternetRouteMonitor(
    context: Context,
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val failover = InternetRouteFailover()

    @Volatile
    private var fallback: Network? = null

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                fallback = network
            }

            override fun onLost(network: Network) {
                if (fallback == network) fallback = null
            }
        }

    fun start() {
        val request =
            NetworkRequest
                .Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .build()
        runCatching { connectivityManager.registerNetworkCallback(request, callback) }
    }

    fun stop() {
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        fallback = null
    }

    /** 当前最优先的互联网通道；null = 进程默认网络可用，直接走系统默认路由。
     *
     *  默认网络带 VALIDATED（真通互联网，如家里/公司 WiFi）就优先它——无条件走
     *  蜂窝反而更差：室内 WiFi 环境蜂窝信号弱，15MB APK 实测中途断流
     *  （unexpected end of stream，2026-10-21）。车机会话期间进程默认网络是
     *  车机热点（无互联网、不 VALIDATED 或已绑定为投影 Wi-Fi），此时才退蜂窝。
     *  **但 VALIDATED 是缓存判定 ≠ 当前可达**（2026-10-22 实测：测试台热点无上行
     *  互联网却仍标 VALIDATED，重连每轮 ENETUNREACH 且永不换路）——默认网络近期
     *  连接失败过（[noteFailure]）即改走蜂窝；成功（[noteSuccess]）或默认网络
     *  更换（netId 变化，如会话结束解绑）时复位判定。 */
    fun current(): Network? {
        val snapshot = AndroidInternetRoute.snapshot(connectivityManager)
        val default = snapshot.bound ?: snapshot.active ?: return fallback
        // toString() 即 netId 的十进制串（公开途径拿网络身份）：默认网络更换
        // （会话结束解绑/切网）即视为新网络，失败判定复位
        failover.observeDefault(default.toString())
        return selectSubscriptionFallback(snapshot, fallback, failover.defaultFailed)
    }

    /** 一次走默认网络的连接失败：连续失败即换蜂窝，直到网络变化或成功复位。 */
    fun noteFailure(usedDefaultNetwork: Boolean) {
        failover.noteFailure(usedDefaultNetwork)
    }

    /** 走默认网络的连接成功：清除失败判定，恢复优先默认的快速路径。 */
    fun noteSuccess(usedDefaultNetwork: Boolean) {
        failover.noteSuccess(usedDefaultNetwork)
    }
}

internal enum class InternetRoutePreference {
    /** 手机优先：绕开进程绑定的投影 Wi-Fi，尽量走已验证的非投影出口。 */
    PHONE,

    /**
     * 车机优先：显式 CAR 偏好下先选**已验证**的投影 Wi-Fi（仍需有网且非俘虏门户），
     * 其次已验证 Wi-Fi / 系统默认 / 其它已验证出口；未验证的投影 Wi-Fi 仅作兜底。
     */
    CAR,
}

internal data class InternetNetworkCandidate<T>(
    val token: T,
    val isBoundProjectionWifi: Boolean,
    val isSystemDefault: Boolean,
    val hasInternet: Boolean,
    val isValidated: Boolean,
    val isCellular: Boolean,
    val isWifi: Boolean,
    val isCaptivePortal: Boolean = false,
)

internal data class InternetRouteSnapshot<T>(
    val active: T?,
    val bound: T?,
    val candidates: List<InternetNetworkCandidate<T>>,
)

/** 进程绑定的 Wi-Fi 即投影 Wi-Fi；非 Wi-Fi 绑定（蜂窝/VPN 等）不算投影。 */
internal fun isProjectionWifiBinding(
    token: Any?,
    bound: Any?,
    isWifi: Boolean,
): Boolean = bound != null && token == bound && isWifi

/** 纯选择逻辑，便于 JVM 覆盖；[candidates] 来自 [AndroidInternetRoute.snapshot]。 */
internal fun <T> selectInternetNetwork(
    preference: InternetRoutePreference,
    candidates: List<InternetNetworkCandidate<T>>,
): T? {
    val usable = candidates.filter { it.hasInternet && !it.isCaptivePortal }
    if (usable.isEmpty()) return null
    val chosen =
        when (preference) {
            InternetRoutePreference.PHONE ->
                usable.firstOrNull { !it.isBoundProjectionWifi && it.isSystemDefault && it.isValidated }
                    ?: usable.firstOrNull { !it.isBoundProjectionWifi && it.isCellular && it.isValidated }
                    ?: usable.firstOrNull { !it.isBoundProjectionWifi && it.isValidated }
                    ?: usable.firstOrNull { !it.isBoundProjectionWifi && it.isCellular }
                    ?: usable.firstOrNull { !it.isBoundProjectionWifi }
                    ?: usable.firstOrNull { it.isValidated }
                    ?: usable.firstOrNull()

            InternetRoutePreference.CAR ->
                usable.firstOrNull { it.isBoundProjectionWifi && it.isValidated }
                    ?: usable.firstOrNull { it.isWifi && it.isValidated }
                    ?: usable.firstOrNull { it.isSystemDefault && it.isValidated }
                    ?: usable.firstOrNull { it.isValidated }
                    ?: usable.firstOrNull { it.isBoundProjectionWifi }
                    ?: usable.firstOrNull()
        }
    return chosen?.token
}

/** 纯选择逻辑，便于 JVM 覆盖；[active] 是系统默认网络，[bound] 是进程绑定网络。 */
internal fun <T> selectUpdateNetwork(
    active: T?,
    bound: T?,
    candidates: List<InternetNetworkCandidate<T>>,
): T? {
    val chosen = selectInternetNetwork(InternetRoutePreference.PHONE, candidates)
    return selectExplicitNetwork(chosen, active, bound)
}

/**
 * `active` 是系统默认，`bound` 是进程默认；`URL.openConnection()` 跟随的是后者。
 * 只有当进程默认路由（未绑定时即系统默认）已经等于选中网络时，才不需要显式指定。
 */
internal fun <T> selectExplicitNetwork(
    chosen: T?,
    active: T?,
    bound: T?,
): T? {
    if (chosen == null) return null
    if (chosen == bound || (chosen == active && bound == null)) return null
    return chosen
}

/**
 * 订阅模式的默认/兜底判定：进程默认网络已验证、非投影 Wi-Fi、非俘虏门户且近期未失败时
 * 返回 null（走默认）；否则返回持续跟踪的兜底网络。
 */
internal fun <T> selectSubscriptionFallback(
    snapshot: InternetRouteSnapshot<T>,
    fallback: T?,
    defaultFailed: Boolean,
): T? {
    val default = snapshot.bound ?: snapshot.active ?: return fallback
    val candidate = snapshot.candidates.firstOrNull { it.token == default } ?: return fallback
    val defaultUsable =
        candidate.hasInternet &&
            candidate.isValidated &&
            !candidate.isCaptivePortal &&
            !candidate.isBoundProjectionWifi &&
            !defaultFailed
    return if (defaultUsable) null else fallback
}

/** 订阅模式对「默认网络失败」的复位状态：默认网络更换或成功即清除，连续失败后切换兜底。 */
internal class InternetRouteFailover {
    @Volatile
    private var defaultFailStreak = 0

    private var lastDefaultKey: String? = null

    val defaultFailed: Boolean get() = defaultFailStreak > 0

    @Synchronized
    fun observeDefault(defaultKey: String) {
        if (defaultKey != lastDefaultKey) {
            lastDefaultKey = defaultKey
            defaultFailStreak = 0
        }
    }

    @Synchronized
    fun noteFailure(usedDefaultNetwork: Boolean) {
        if (usedDefaultNetwork) defaultFailStreak++
    }

    @Synchronized
    fun noteSuccess(usedDefaultNetwork: Boolean) {
        if (usedDefaultNetwork) defaultFailStreak = 0
    }
}

internal object AndroidInternetRoute {
    fun snapshot(manager: ConnectivityManager): InternetRouteSnapshot<Network> {
        val active = runCatching { manager.activeNetwork }.getOrNull()
        val bound = runCatching { manager.boundNetworkForProcess }.getOrNull()
        val networks = LinkedHashSet<Network>()
        active?.let { networks += it }
        bound?.let { networks += it }
        @Suppress("DEPRECATION")
        runCatching { manager.allNetworks }.getOrNull()?.forEach { networks += it }
        val candidates =
            networks.mapNotNull { network ->
                val capabilities =
                    runCatching { manager.getNetworkCapabilities(network) }.getOrNull()
                        ?: return@mapNotNull null
                candidate(network, capabilities, active, bound)
            }
        return InternetRouteSnapshot(active = active, bound = bound, candidates = candidates)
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
            isBoundProjectionWifi = isProjectionWifiBinding(network, bound, isWifi),
            isSystemDefault = network == active,
            hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            isCellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            isWifi = isWifi,
            isCaptivePortal = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
        )
    }
}
