package com.mcarplay.app.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardInputLockContractTest {
    @Test
    fun displayOwnershipCheckDoesNotWaitForSynchronousTouchInjection() {
        val projection = SourceTree.scan("ui/car/DashboardProjection.kt").code
        assertTrue(Regex("""@Volatile\s+private var carDisplay\s*=""").containsMatchIn(projection))
        val ownershipCheck =
            checkNotNull(Regex("""fun ownsDisplay\(displayId: Int\): Boolean = ([^\r\n]+)""").find(projection)).groupValues[1]
        assertEquals("displayId > 0 && carDisplay == displayId && !closed.get()", ownershipCheck.trim())
    }
}
