package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtProfilePolicySuppressorTest {
    private val initial =
        BtProfilePolicySuppressor.RestoreMarker(
            address = "AA:BB:CC:DD:EE:FF",
            tier = BtProfilePolicySuppressor.Tier.SHIZUKU,
            hfpPolicy = 100,
            a2dpPolicy = 100,
            hfpPending = true,
            a2dpPending = true,
        )

    @Test
    fun clearsMarkerOnlyWhenAllPendingProfilesRestore() {
        assertNull(
            BtProfilePolicySuppressor.nextMarkerAfterShizukuRestore(
                marker = initial,
                hfpRestored = true,
                a2dpRestored = true,
            ),
        )
    }

    @Test
    fun retainsPendingFlagForFailedProfileAndClearsAfterRetry() {
        val afterPartial =
            BtProfilePolicySuppressor.nextMarkerAfterShizukuRestore(
                marker = initial,
                hfpRestored = true,
                a2dpRestored = false,
            )
        assertNotNull(afterPartial)
        assertFalse(afterPartial!!.hfpPending)
        assertTrue(afterPartial.a2dpPending)

        assertNull(
            BtProfilePolicySuppressor.nextMarkerAfterShizukuRestore(
                marker = afterPartial,
                hfpRestored = false,
                a2dpRestored = true,
            ),
        )
    }

    @Test
    fun retainsBothFlagsWhenBothRestorationsFail() {
        val afterFailure =
            BtProfilePolicySuppressor.nextMarkerAfterShizukuRestore(
                marker = initial,
                hfpRestored = false,
                a2dpRestored = false,
            )
        assertEquals(initial, afterFailure)
    }

    @Test
    fun singleProfileMarkerClearsWhenItsProfileRestores() {
        val hfpOnly = initial.copy(a2dpPending = false)
        assertNull(
            BtProfilePolicySuppressor.nextMarkerAfterShizukuRestore(
                marker = hfpOnly,
                hfpRestored = true,
                a2dpRestored = false,
            ),
        )
    }

    @Test
    fun reSuppressPreservesOriginalPoliciesFromPendingMarker() {
        val pending = initial.copy(hfpPolicy = 80, a2dpPolicy = 90)
        val next =
            BtProfilePolicySuppressor.RestoreMarker(
                address = initial.address,
                tier = BtProfilePolicySuppressor.Tier.SHIZUKU,
                hfpPolicy = 0,
                a2dpPolicy = 0,
                hfpPending = true,
                a2dpPending = true,
            )

        val merged = BtProfilePolicySuppressor.carryForwardOriginalPolicies(pending, next)

        assertEquals(80, merged.hfpPolicy)
        assertEquals(90, merged.a2dpPolicy)
    }

    @Test
    fun failedReSuppressRetainsPendingMarkerAndOriginalPolicies() {
        val pending = initial.copy(hfpPolicy = 80, a2dpPolicy = 90)
        val currentPolicies = pending.copy(hfpPolicy = 0, a2dpPolicy = 0)
        val next = BtProfilePolicySuppressor.carryForwardOriginalPolicies(pending, currentPolicies)

        val retained =
            BtProfilePolicySuppressor.pendingMarkerAfterSuppressAttempt(
                previous = pending,
                next = next,
                hfpModified = false,
                a2dpModified = false,
            )

        assertNotNull(retained)
        assertEquals(80, retained!!.hfpPolicy)
        assertEquals(90, retained.a2dpPolicy)
        assertTrue(retained.hfpPending)
        assertTrue(retained.a2dpPending)
    }

    @Test
    fun failedFirstSuppressDoesNotLeaveARestoreMarker() {
        val next =
            BtProfilePolicySuppressor.RestoreMarker(
                address = initial.address,
                tier = BtProfilePolicySuppressor.Tier.SHIZUKU,
                hfpPolicy = 0,
                a2dpPolicy = 0,
                hfpPending = true,
                a2dpPending = true,
            )
        assertNull(
            BtProfilePolicySuppressor.pendingMarkerAfterSuppressAttempt(
                previous = null,
                next = next,
                hfpModified = false,
                a2dpModified = false,
            ),
        )
    }
}
