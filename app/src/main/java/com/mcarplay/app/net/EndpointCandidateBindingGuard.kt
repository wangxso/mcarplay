package com.mcarplay.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * 候选竞速的绑定核对器。
 *
 * 进程级 `bindProcessToNetwork` 仍由 [WifiCarPlayConnector] 持有的 [NetworkBinding] 负责；
 * 本类只观察当前进程绑定，不重新入网、不替换请求。打开时记下绑定网络与实际接口名：
 *  - `scopeInterface` 只能用于给链路本地 IPv6 补**当前绑定网络**的 scope；
 *  - 结算前 [isCurrent] 重新核对仍是同一个 Wi-Fi 绑定，绑定丢失时胜者不得生效。
 */
internal class EndpointCandidateBindingGuard private constructor(
    private val binding: NetworkBinding<Network, Any>,
    val scopeInterface: String?,
) {
    fun isCurrent(): Boolean = binding.current() != null

    fun close() {
        binding.replaceRequest(null)
    }

    internal companion object {
        fun open(context: Context?): EndpointCandidateBindingGuard? {
            val manager =
                context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return null
            val bound = manager.boundNetworkForProcess ?: return null

            fun isCurrentWifiBinding(network: Network): Boolean {
                val current = manager.boundNetworkForProcess ?: return false
                if (network != current) return false
                return runCatching {
                    manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }.getOrDefault(false)
            }

            val binding =
                NetworkBinding<Network, Any>(
                    bindProcess = { candidate -> candidate != null && isCurrentWifiBinding(candidate) },
                    isUsable = ::isCurrentWifiBinding,
                )
            val owner = Any()
            binding.replaceRequest(owner)
            if (!binding.bind(owner, bound)) return null
            val interfaceName =
                runCatching { manager.getLinkProperties(bound)?.interfaceName }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
            return EndpointCandidateBindingGuard(binding, interfaceName)
        }
    }
}
