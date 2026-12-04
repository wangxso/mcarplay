package com.mcarplay.app.ui

import com.mcarplay.app.bt.AutoReconnectGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ReconnectGuidancePolicyTest {
    private val block = AutoReconnectGuard.Block(failures = 3, untilMs = 10_000L, remainingMs = 5_000L)

    @Test
    fun idleMainScreenQueriesOnlyTheSelectedReceiver() {
        var requestedAddress: String? = null
        val result =
            reconnectGuidanceBlock(
                heroIdle = true,
                residualPending = false,
                startupCheckRunning = false,
                selectedAddress = "AA:BB:CC:DD:EE:01",
            ) { address ->
                requestedAddress = address
                block
            }

        assertEquals("AA:BB:CC:DD:EE:01", requestedAddress)
        assertSame(block, result)
    }

    @Test
    fun anotherReceiversBlockDoesNotShowForAKnownTarget() {
        val result =
            reconnectGuidanceBlock(
                heroIdle = true,
                residualPending = false,
                startupCheckRunning = false,
                selectedAddress = "AA:BB:CC:DD:EE:01",
            ) { address ->
                if (address == "BB:CC:DD:EE:FF:02") block else null
            }

        assertNull(result)
    }

    @Test
    fun startupResidualOrConnectedStateSuppressesTheQuery() {
        var queries = 0
        listOf(
            Triple(false, false, false),
            Triple(true, true, false),
            Triple(true, false, true),
        ).forEach { (idle, residual, startup) ->
            val result =
                reconnectGuidanceBlock(
                    heroIdle = idle,
                    residualPending = residual,
                    startupCheckRunning = startup,
                    selectedAddress = "AA:BB:CC:DD:EE:01",
                ) {
                    queries++
                    block
                }
            assertNull(result)
        }
        assertEquals(0, queries)
    }
}
