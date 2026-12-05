package com.mcarplay.app.bt

internal object BluetoothListenerRecoveryPolicy {
    /** A stale recovery task must not release the lease owned by a newer attempt. */
    fun shouldReleaseLease(
        attemptToken: Long,
        currentRequestToken: Long?,
        listenerRunning: Boolean,
    ): Boolean = !listenerRunning && currentRequestToken == attemptToken
}
