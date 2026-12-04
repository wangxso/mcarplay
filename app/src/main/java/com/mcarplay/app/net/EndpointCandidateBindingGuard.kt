package com.mcarplay.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/** 可注入的绑定查询：生产实现读取 ConnectivityManager，测试可模拟绑定丢失/切换。 */
internal interface EndpointCandidateBindingSource {
    fun boundNetwork(): Any?

    fun isWifi(network: Any): Boolean

    fun interfaceName(network: Any): String?
}

/**
 * 候选竞速的绑定核对器。
 *
 * 进程级 `bindProcessToNetwork` 仍由 [WifiCarPlayConnector] 持有的 [NetworkBinding] 负责；
 * 本类只观察当前进程绑定，不重新入网、不替换请求。打开时记下绑定网络与实际接口名：
 *  - `scopeInterface` 只能用于给链路本地 IPv6 补**当前绑定网络**的 scope；
 *  - 结算/发布前 [isCurrent] 重新核对仍是同一个 Wi-Fi 绑定，绑定丢失时胜者不得生效。
 */
internal class EndpointCandidateBindingGuard private constructor(
    private val binding: NetworkBinding<Any, Any>,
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
            return open(AndroidBindingSource(manager))
        }

        internal fun open(source: EndpointCandidateBindingSource): EndpointCandidateBindingGuard? {
            val bound = source.boundNetwork() ?: return null

            fun isCurrentWifiBinding(network: Any): Boolean = network == source.boundNetwork() && source.isWifi(network)

            val binding =
                NetworkBinding<Any, Any>(
                    bindProcess = { candidate -> candidate != null && isCurrentWifiBinding(candidate) },
                    isUsable = ::isCurrentWifiBinding,
                )
            val owner = Any()
            binding.replaceRequest(owner)
            if (!binding.bind(owner, bound)) return null
            val interfaceName = source.interfaceName(bound)?.takeIf { it.isNotBlank() }
            return EndpointCandidateBindingGuard(binding, interfaceName)
        }
    }

    private class AndroidBindingSource(
        private val manager: ConnectivityManager,
    ) : EndpointCandidateBindingSource {
        override fun boundNetwork(): Any? = manager.boundNetworkForProcess

        override fun isWifi(network: Any): Boolean {
            val wifi = network as? Network ?: return false
            return runCatching {
                manager.getNetworkCapabilities(wifi)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }.getOrDefault(false)
        }

        override fun interfaceName(network: Any): String? =
            (network as? Network)?.let { wifi ->
                runCatching { manager.getLinkProperties(wifi)?.interfaceName }.getOrNull()
            }
    }
}
