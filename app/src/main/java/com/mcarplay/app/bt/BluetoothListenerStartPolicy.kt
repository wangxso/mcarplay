package com.mcarplay.app.bt

internal object BluetoothListenerStartPolicy {
    fun shouldAbort(
        connectCancelled: Boolean,
        preemptionInProgress: Boolean,
    ): Boolean = connectCancelled || preemptionInProgress
}
