package com.mcarplay.app

import com.mcarplay.app.net.WifiIdentity

/** 已配对车辆本轮蓝牙连接发起的缓存热点恢复；入网本身不授予 AirPlay 启动资格。 */
internal class WifiRecovery private constructor(
    private val target: String,
    private val ssid: String,
    private val startedAtMillis: Long,
) {
    fun <N : Any> invitedNetwork(
        invite: CtrlInviteEvidence<N>,
        nowMillis: Long,
        freshnessMillis: Long,
        currentTarget: String?,
        currentSsid: String?,
        currentNetwork: N?,
        networkForAddress: (String) -> N?,
    ): N? {
        if (target != currentTarget || !WifiIdentity.matches(ssid, currentSsid)) return null
        if (invite.receivedAtMillis < startedAtMillis) return null
        return invite.verifiedNetwork(nowMillis, freshnessMillis, target, currentNetwork, networkForAddress = networkForAddress)
    }

    companion object {
        fun begin(
            target: String,
            ssid: String,
            pairedVehicle: Boolean,
            bluetoothConnected: Boolean,
            nowMillis: Long,
        ): WifiRecovery? = if (pairedVehicle && bluetoothConnected) WifiRecovery(target, ssid, nowMillis) else null
    }
}
