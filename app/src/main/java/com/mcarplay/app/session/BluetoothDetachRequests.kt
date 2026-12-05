package com.mcarplay.app.session

/** 两个非终态 BT 拆链请求；终态 `DisconnectLive.detachBt(reason)` 不属于此接口。 */
internal interface BluetoothDetachRequests {
    fun retireBluetoothForPairingRetry()

    fun dropBluetoothAfterEndpointTimeout()
}
