package com.mcarplay.app.bt

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothListenerResumePolicyTest {
    @Test
    fun runningReplacementKeepsTheReusedLease() {
        assertFalse(
            BluetoothListenerResumePolicy.shouldReleaseAcquiredLease(
                currentRequestToken = 2L,
                listenerRunning = true,
            ),
        )
    }

    @Test
    fun stoppedNewerRequestKeepsTheReusedLease() {
        assertFalse(
            BluetoothListenerResumePolicy.shouldReleaseAcquiredLease(
                currentRequestToken = 2L,
                listenerRunning = false,
            ),
        )
    }

    @Test
    fun idleListenerReleasesTheResumeLease() {
        assertTrue(
            BluetoothListenerResumePolicy.shouldReleaseAcquiredLease(
                currentRequestToken = null,
                listenerRunning = false,
            ),
        )
    }
}
