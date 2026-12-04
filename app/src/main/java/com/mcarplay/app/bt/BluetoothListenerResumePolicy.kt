package com.mcarplay.app.bt

internal object BluetoothListenerResumePolicy {
    /**
     * A resume worker may release a lease it acquired only after a newer request has also gone
     * away. A running listener or any non-null current request owns that reused lease.
     */
    fun shouldReleaseAcquiredLease(
        currentRequestToken: Long?,
        listenerRunning: Boolean,
    ): Boolean = !listenerRunning && currentRequestToken == null
}
