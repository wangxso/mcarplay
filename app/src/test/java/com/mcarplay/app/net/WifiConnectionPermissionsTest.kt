package com.mcarplay.app.net

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test

class WifiConnectionPermissionsTest {
    @Test
    fun android12RequiresFineAndCoarseLocation() {
        assertEquals(
            listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
            WifiConnectionPermissions.requiredRuntimePermissions(32),
        )
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            WifiConnectionPermissions.essentialRuntimePermissions(32),
        )
    }

    @Test
    fun android13AddsNearbyWifiWhileKeepingLocationForSsidVerification() {
        assertEquals(
            listOf(
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
            WifiConnectionPermissions.requiredRuntimePermissions(33),
        )
        assertEquals(
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES),
            WifiConnectionPermissions.essentialRuntimePermissions(33),
        )
    }
}
