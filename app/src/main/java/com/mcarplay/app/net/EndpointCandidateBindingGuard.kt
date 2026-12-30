package com.mcarplay.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.util.concurrent.atomic.AtomicBoolean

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
    private val source: EndpointCandidateBindingSource,
    val boundNetwork: Any,
    val scopeInterface: String?,
    val changedOnOpen: Boolean,
) {
    private val expired = AtomicBoolean(changedOnOpen)

    fun isCurrent(): Boolean {
        if (expired.get()) return false
        if (boundNetwork != source.boundNetwork() || !source.isWifi(boundNetwork) || boundNetwork != source.boundNetwork()) {
            expired.set(true)
        }
        return !expired.get()
    }

    fun close() {
        expired.set(true)
    }

    internal companion object {
        fun open(context: Context?): EndpointCandidateBindingGuard? {
            val manager =
                context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return null
            return open(AndroidEndpointCandidateBindingSource(manager))
        }

        internal fun open(source: EndpointCandidateBindingSource): EndpointCandidateBindingGuard? {
            val bound = source.boundNetwork() ?: return null

            val matched = bound == source.boundNetwork()
            val wifi = matched && source.isWifi(bound)
            if (!matched || bound != source.boundNetwork()) {
                return EndpointCandidateBindingGuard(source, bound, null, changedOnOpen = true)
            }
            if (!wifi) return null
            val interfaceName = source.interfaceName(bound)?.takeIf { it.isNotBlank() }
            return EndpointCandidateBindingGuard(source, bound, interfaceName, changedOnOpen = false)
        }
    }
}

internal class AndroidEndpointCandidateBindingSource(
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
