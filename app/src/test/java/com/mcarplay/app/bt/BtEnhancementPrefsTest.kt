package com.mcarplay.app.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BtEnhancementPrefsTest {
    @Test
    fun defaultSnapshotDisablesAllTiers() {
        val snap = BtEnhancementPrefs.Snapshot()
        assertFalse(snap.enhancedRecognition)
        assertFalse(snap.unifiedStormDenyList)
        assertFalse(snap.btWifiCoexGuard)
        assertFalse(snap.bleCarPlayDiscovery)
        assertFalse(snap.companionPresence)
        assertFalse(snap.shizukuProfilePolicySuppression)
        assertFalse(snap.shizukuCoexWifiBoost)
        assertFalse(snap.rootProfilePolicyFallback)
        assertFalse(snap.rootBleScanThrottle)
        assertEquals(BtEnhancementPrefs.TierCounts(tier1 = 0, tier2 = 0, tier3 = 0), snap.tierCounts())
        assertEquals(0, snap.tierCounts().total)
    }

    @Test
    fun tierCountsAggregatePerTierCorrectly() {
        val snap =
            BtEnhancementPrefs.Snapshot(
                enhancedRecognition = true,
                unifiedStormDenyList = true,
                btWifiCoexGuard = true,
                shizukuProfilePolicySuppression = true,
                rootBleScanThrottle = true,
            )
        val counts = snap.tierCounts()
        assertEquals(3, counts.tier1)
        assertEquals(1, counts.tier2)
        assertEquals(1, counts.tier3)
        assertEquals(5, counts.total)
    }
}
