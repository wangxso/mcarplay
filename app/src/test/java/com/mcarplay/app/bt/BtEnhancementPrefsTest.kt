package com.mcarplay.app.bt

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class BtEnhancementPrefsTest {
    private lateinit var context: Context

    @Before
    fun clearSettings() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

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
    fun unsetSharedPreferencesReadAsDefaultOff() {
        val snap = BtEnhancementPrefs.snapshot(context)

        assertFalse(snap.enhancedRecognition)
        assertFalse(snap.unifiedStormDenyList)
        assertFalse(snap.btWifiCoexGuard)
        assertFalse(snap.bleCarPlayDiscovery)
        assertFalse(snap.companionPresence)
        assertFalse(snap.shizukuProfilePolicySuppression)
        assertFalse(snap.shizukuCoexWifiBoost)
        assertFalse(snap.rootProfilePolicyFallback)
        assertFalse(snap.rootBleScanThrottle)
        assertEquals(0, snap.tierCounts().total)
    }

    @Test
    fun settingsCanBeEnabledIndividuallyAndResetAllReturnsToOff() {
        BtEnhancementPrefs.setEnhancedRecognition(context, true)
        BtEnhancementPrefs.setShizukuProfilePolicySuppression(context, true)
        BtEnhancementPrefs.setRootBleScanThrottle(context, true)

        val enabled = BtEnhancementPrefs.snapshot(context)
        assertTrue(enabled.enhancedRecognition)
        assertTrue(enabled.shizukuProfilePolicySuppression)
        assertTrue(enabled.rootBleScanThrottle)
        assertEquals(BtEnhancementPrefs.TierCounts(tier1 = 1, tier2 = 1, tier3 = 1), enabled.tierCounts())

        BtEnhancementPrefs.resetAll(context)

        assertEquals(0, BtEnhancementPrefs.snapshot(context).tierCounts().total)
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
