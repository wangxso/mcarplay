package com.mcarplay.app.bt

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothListenerRecoveryPolicyTest {
    @Test
    fun staleRecoveryTaskCannotReleaseTheNewerLease() {
        assertFalse(
            BluetoothListenerRecoveryPolicy.shouldReleaseLease(
                attemptToken = 1,
                currentRequestToken = 2,
                listenerRunning = false,
            ),
        )
    }

    @Test
    fun exhaustedCurrentRecoveryTaskReleasesItsLease() {
        assertTrue(
            BluetoothListenerRecoveryPolicy.shouldReleaseLease(
                attemptToken = 2,
                currentRequestToken = 2,
                listenerRunning = false,
            ),
        )
    }

    @Test
    fun runningListenerKeepsTheLease() {
        assertFalse(
            BluetoothListenerRecoveryPolicy.shouldReleaseLease(
                attemptToken = 2,
                currentRequestToken = 2,
                listenerRunning = true,
            ),
        )
    }
}
