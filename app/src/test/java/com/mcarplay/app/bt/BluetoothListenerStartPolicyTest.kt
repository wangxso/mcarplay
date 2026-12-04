package com.mcarplay.app.bt

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothListenerStartPolicyTest {
    @Test
    fun closedSessionOrActivePreemptionAbortsQueuedStart() {
        assertTrue(
            BluetoothListenerStartPolicy.shouldAbort(
                connectCancelled = true,
                preemptionInProgress = false,
            ),
        )
        assertTrue(
            BluetoothListenerStartPolicy.shouldAbort(
                connectCancelled = false,
                preemptionInProgress = true,
            ),
        )
    }

    @Test
    fun liveSessionWithoutPreemptionMayStart() {
        assertFalse(
            BluetoothListenerStartPolicy.shouldAbort(
                connectCancelled = false,
                preemptionInProgress = false,
            ),
        )
    }
}
