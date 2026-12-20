package com.mcarplay.app.settings

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import androidx.annotation.StringRes
import com.mcarplay.app.R
import com.mcarplay.app.net.WifiIdentity

/**
 * Observes Android's default route, not mcarplay's process binding for projection.
 *
 * Match/hint always follow the session-frozen effective policy (PHONE/CAR). For AUTO, callers
 * pass the frozen Shizuku readiness or the resolved effective mode; this type never re-resolves
 * AUTO from live Shizuku state.
 */
internal data class ProjectionInternetStatus(
    val preference: InternetNetwork,
    val transport: Transport,
    val validated: Boolean,
    val carIsDefault: Boolean?,
    val shizukuReady: Boolean = false,
    val effectivePreference: InternetNetwork =
        InternetNetworkPolicy.effective(preference, shizukuReady),
) {
    constructor(
        preference: InternetNetwork,
        effectivePreference: InternetNetwork,
        transport: Transport,
        validated: Boolean,
        carIsDefault: Boolean?,
    ) : this(
        preference = preference,
        transport = transport,
        validated = validated,
        carIsDefault = carIsDefault,
        shizukuReady = false,
        effectivePreference = effectivePreference,
    )

    enum class Transport { NONE, CELLULAR, WIFI, ETHERNET, VPN, OTHER }

    /** AUTO must resolve to PHONE/CAR; guard malformed explicit combinations without live Shizuku reads. */
    val effectiveMode: InternetNetwork
        get() =
            when (effectivePreference) {
                InternetNetwork.AUTO ->
                    InternetNetworkPolicy.effective(preference, shizukuReady).let {
                        if (it == InternetNetwork.AUTO) InternetNetwork.CAR else it
                    }

                InternetNetwork.PHONE,
                InternetNetwork.CAR,
                -> effectivePreference
            }

    val preferenceMatches: Boolean?
        get() = carIsDefault?.let { it == (effectiveMode == InternetNetwork.CAR) }

    /**
     * 手机流量优先（PHONE）下系统默认仍是车机热点。
     *
     * 本模式只提交不可作为互联网网络的应用专属/本地建议，因此系统默认仍落在车机热点
     * 只可能来自系统 WLAN 里保存的同名热点（用户保存或其它应用建议，issue #312）。
     * 用户界面据此给出原因与「去 WLAN 设置」入口；App 不自动删除用户保存的网络。
     */
    val phoneModeCarHotspotDefault: Boolean
        get() = effectiveMode == InternetNetwork.PHONE && carIsDefault == true

    @get:StringRes
    val hint: Int?
        get() =
            when (effectiveMode) {
                InternetNetwork.PHONE ->
                    when {
                        carIsDefault == true && !validated -> R.string.main_internet_phone_car_default_offline
                        carIsDefault == true -> R.string.main_internet_phone_car_default
                        validated -> null
                        transport == Transport.CELLULAR -> R.string.main_internet_cellular_offline
                        else -> R.string.main_internet_default_offline
                    }

                InternetNetwork.CAR ->
                    when {
                        carIsDefault == true && validated -> null
                        carIsDefault == true -> R.string.main_internet_car_default_offline
                        transport == Transport.CELLULAR && validated -> R.string.main_internet_car_using_cellular
                        transport == Transport.CELLULAR -> R.string.main_internet_cellular_offline
                        carIsDefault == false && validated -> R.string.main_internet_car_other_route
                        !validated -> R.string.main_internet_default_offline
                        else -> null // Wi-Fi identity may be redacted; do not guess.
                    }

                InternetNetwork.AUTO -> null
            }

    fun logLine(): String =
        "NETWORK: default-route transport=$transport validated=$validated preference=$preference matches=${preferenceMatches ?: "unknown"}"

    companion object {
        fun read(
            context: Context,
            preference: InternetNetwork,
            projection: Network?,
            carSsid: String?,
            shizukuReady: Boolean = false,
            effectivePreference: InternetNetwork = InternetNetworkPolicy.effective(preference, shizukuReady),
        ): ProjectionInternetStatus {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val active = manager?.activeNetwork
            val caps = active?.let { manager?.getNetworkCapabilities(it) }
            val transport =
                when {
                    active == null -> Transport.NONE
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> Transport.VPN
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> Transport.WIFI
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> Transport.CELLULAR
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> Transport.ETHERNET
                    else -> Transport.OTHER
                }
            val defaultSsid = WifiIdentity.normalizeSsid((caps?.transportInfo as? WifiInfo)?.ssid)
            val carIsDefault =
                when {
                    active != null && active == projection -> true
                    transport == Transport.WIFI && carSsid != null && defaultSsid != null -> WifiIdentity.matches(carSsid, defaultSsid)
                    transport == Transport.CELLULAR || transport == Transport.ETHERNET -> false
                    else -> null
                }
            return ProjectionInternetStatus(
                preference = preference,
                transport = transport,
                validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
                carIsDefault = carIsDefault,
                shizukuReady = shizukuReady,
                effectivePreference = effectivePreference,
            )
        }
    }
}
