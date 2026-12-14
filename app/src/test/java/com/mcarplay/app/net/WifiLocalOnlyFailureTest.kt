package com.mcarplay.app.net

import android.net.wifi.WifiManager
import org.junit.Assert.assertEquals
import org.junit.Test

@Suppress("NewApi")
class WifiLocalOnlyFailureTest {
    @Test
    fun mapsPlatformFailureReasonsToStableStages() {
        assertEquals(
            "association",
            localOnlyFailureStage(WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_ASSOCIATION),
        )
        assertEquals(
            "authentication",
            localOnlyFailureStage(WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_AUTHENTICATION),
        )
        assertEquals(
            "ip_provisioning",
            localOnlyFailureStage(WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_IP_PROVISIONING),
        )
        assertEquals(
            "not_found",
            localOnlyFailureStage(WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NOT_FOUND),
        )
        assertEquals(
            "no_response",
            localOnlyFailureStage(WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NO_RESPONSE),
        )
    }

    @Test
    fun unknownOrFutureReasonsDoNotGuess() {
        assertEquals(
            "unknown",
            localOnlyFailureStage(WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_UNKNOWN),
        )
        assertEquals("unknown", localOnlyFailureStage(Int.MAX_VALUE))
    }
}
