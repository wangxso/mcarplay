package com.mcarplay.app.net

import android.net.ConnectivityManager
import android.net.NetworkRequest

/**
 * 已核验 Wi-Fi 绑定的主动保活请求。
 *
 * 未验证车机热点在 4G/5G 仍是系统默认网络时，`ConnectivityService` 会认为它没有请求/默认用途，
 * 约 30s 后触发 `onNetworkUnwanted` 把 Wi-Fi 拆掉。这里用不带 specifier、移除 INTERNET 的
 * `requestNetwork(TRANSPORT_WIFI)` 让它保持被请求状态；**回调刻意不接触绑定句柄**，
 * 既不调用 `bindProcessToNetwork`，也不改写 `WifiBindPlan` 的单一已核验句柄。
 *
 * 生命周期：每次 [acquire] 返回唯一 token；[release] 仅在 token 仍对应当前保活时释放，
 * 防止旧绑定迟到的 `onLost` 误释放新绑定的保活；[releaseAll] 供 `releaseBinding()` 使用。
 */
internal class VerifiedWifiKeepAlive(
    private val requestNetwork: (NetworkRequest, ConnectivityManager.NetworkCallback) -> Unit,
    private val unregisterNetworkCallback: (ConnectivityManager.NetworkCallback) -> Unit,
    private val log: (String) -> Unit,
) {
    private data class Active(
        val token: Long,
        val callback: ConnectivityManager.NetworkCallback,
    )

    private var active: Active? = null
    private var generation: Long = NO_TOKEN

    @Synchronized
    fun acquire(request: NetworkRequest): Long {
        releaseAllLocked()
        // 只保留请求存在；不对网络句柄做任何读写，避免覆盖已核验的绑定目标。
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) = Unit

                override fun onLost(network: android.net.Network) = Unit
            }
        val token = ++generation
        return try {
            requestNetwork(request, callback)
            active = Active(token, callback)
            log("WiFi: 已注册已核验网络保活请求（TRANSPORT_WIFI 无 INTERNET，避免未验证热点 30s 后被系统回收）")
            token
        } catch (t: Throwable) {
            log("WiFi: 启用已核验网络保活请求失败（${t.javaClass.simpleName}）")
            NO_TOKEN
        }
    }

    /** 已持有活跃保活时复用其 token，不重复注册/扰动回调；否则等价于 [acquire]。 */
    @Synchronized
    fun ensure(request: NetworkRequest): Long {
        active?.let { return it.token }
        return acquire(request)
    }

    @Synchronized
    fun release(token: Long) {
        if (token == NO_TOKEN) return
        val current = active ?: return
        if (current.token != token) return
        active = null
        runCatching { unregisterNetworkCallback(current.callback) }
        log("WiFi: 已释放已核验网络保活请求")
    }

    @Synchronized
    fun releaseAll() = releaseAllLocked()

    @Synchronized
    fun isActive(): Boolean = active != null

    private fun releaseAllLocked() {
        val current = active ?: return
        active = null
        runCatching { unregisterNetworkCallback(current.callback) }
        log("WiFi: 已释放已核验网络保活请求")
    }

    companion object {
        const val NO_TOKEN = 0L
    }
}
