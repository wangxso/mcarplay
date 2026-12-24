package com.mcarplay.app.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeStateMachineResetTest {
    @Test
    fun earlyResetAllowsFreshVersionProbeBeforeAnyPeerResponse() {
        val machine = CarLifeStateMachine(null)

        assertEquals(CarLifeStateMachine.State.CONNECTED, machine.state)
        assertTrue(machine.resetForEarlyRetry())
        val first = machine.onConnected()
        assertEquals(listOf(CarLifeProtocol.HU_PROTOCOL_VERSION), first.map { it.kind })
        assertEquals(CarLifeStateMachine.State.VERSION_SENT, machine.state)

        assertTrue(machine.resetForEarlyRetry())
        assertEquals(CarLifeStateMachine.State.CONNECTED, machine.state)
        val second = machine.onConnected()
        assertEquals(listOf(CarLifeProtocol.HU_PROTOCOL_VERSION), second.map { it.kind })
        assertEquals(CarLifeStateMachine.State.VERSION_SENT, machine.state)
    }

    @Test
    fun earlyResetRejectedOnceProtocolMatched() {
        val machine = CarLifeStateMachine(null)
        machine.onConnected()
        machine.onProtocolMatched()
        assertEquals(CarLifeStateMachine.State.PROTOCOL_MATCHED, machine.state)

        assertFalse(machine.resetForEarlyRetry())
        assertEquals(CarLifeStateMachine.State.PROTOCOL_MATCHED, machine.state)
    }

    @Test
    fun earlyResetRejectedAfterFailure() {
        val machine = CarLifeStateMachine(null)
        // MD_PROTOCOL_MATCH is invalid before the version probe, forcing FAILED.
        machine.onProtocolMatched()
        assertEquals(CarLifeStateMachine.State.FAILED, machine.state)

        assertFalse(machine.resetForEarlyRetry())
        assertEquals(CarLifeStateMachine.State.FAILED, machine.state)
    }
}
