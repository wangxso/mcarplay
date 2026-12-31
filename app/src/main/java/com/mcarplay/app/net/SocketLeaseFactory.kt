package com.mcarplay.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * 按连接轮次创建 Socket 租约，并读取 VPN 是否在系统默认或进程绑定网络上生效。
 *
 * 实验开关关闭时返回 null：调用点保持原有未绑定 Socket 路径，不创建租约也不记录新日志。
 * [create] 要求调用时已有已核验 [Network]；[createResolving] 供入网绑定完成后才拿到
 * `networkFor(diagnosticAttempt)` 的常规连接轮次延迟解析。关闭路径不触碰系统服务。
 */
internal object SocketLeaseFactory {
    fun create(
        experimentEnabled: Boolean,
        verifiedNetwork: Network?,
        log: (String) -> Unit,
        vpnActive: () -> Boolean = { false },
        providerFactory: (Network) -> SocketProvider = { NetworkSocketProvider(it) },
    ): SocketLease? {
        if (!experimentEnabled || verifiedNetwork == null) return null
        return SocketLease(VerifiedSocketProvider(verifiedNetwork, providerFactory(verifiedNetwork)), log, vpnActive)
    }

    /**
     * 与 [create] 相同，但允许把已验证 Network 的解析推迟到首个 Socket 创建时：
     * attempt 创建时还没有入网句柄的常规连接轮次，由调用方在入网绑定完成后提供
     * `wifiConnector.networkFor(diagnosticAttempt)`，不根据 `ConnectivityManager.activeNetwork` 猜测。
     * 解析为空时回退普通 Socket，VPN 活跃时按轮次去重记录 `bind_failed reason=network_unreachable`。
     */
    fun createResolving(
        experimentEnabled: Boolean,
        log: (String) -> Unit,
        vpnActive: () -> Boolean = { false },
        networkResolver: () -> Network?,
        providerFactory: (Network) -> SocketProvider = { NetworkSocketProvider(it) },
    ): SocketLease? {
        if (!experimentEnabled) return null
        return SocketLease(
            provider = null,
            log = log,
            vpnActive = vpnActive,
            providerResolver = {
                networkResolver()?.let { VerifiedSocketProvider(it, providerFactory(it)) }
            },
        )
    }

    fun vpnProbe(context: Context): () -> Boolean =
        {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            manager != null && isVpnActive(manager)
        }

    internal fun isVpnActive(manager: ConnectivityManager): Boolean =
        hasVpnTransport(manager, manager.activeNetwork) ||
            hasVpnTransport(manager, manager.boundNetworkForProcess)

    private fun hasVpnTransport(
        manager: ConnectivityManager,
        network: Network?,
    ): Boolean =
        network != null &&
            runCatching {
                manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }.getOrDefault(false)
}
