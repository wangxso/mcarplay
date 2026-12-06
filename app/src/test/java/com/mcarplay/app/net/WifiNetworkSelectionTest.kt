package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiNetworkSelectionTest {
    @Test
    fun boundCarNetworkWinsOverAnyOtherActiveNetwork() {
        assertEquals(
            "wifi:car",
            WifiCarPlayConnector.chooseWifiNetworkTarget("wifi:car", "wifi:home") { it.startsWith("wifi:") },
        )
    }

    @Test
    fun activeWifiIsUsedOnlyWhenNothingIsBound() {
        assertEquals(
            "wifi:home",
            WifiCarPlayConnector.chooseWifiNetworkTarget(null, "wifi:home") { it.startsWith("wifi:") },
        )
        assertNull(WifiCarPlayConnector.chooseWifiNetworkTarget(null, "cell:5g") { it.startsWith("wifi:") })
    }

    @Test
    fun lostBoundNetworkFallsBackToActiveWifiInsteadOfWaitingForACallback() {
        // 绑定的车机网络已丢失（能力查询不到 Wi-Fi）：不能再选它白等回调。
        assertEquals(
            "wifi:home",
            WifiCarPlayConnector.chooseWifiNetworkTarget("gone:car", "wifi:home") { it.startsWith("wifi:") },
        )
        assertNull(WifiCarPlayConnector.chooseWifiNetworkTarget("gone:car", null) { it.startsWith("wifi:") })
    }

    @Test
    fun systemWifiNetworksIncludeUnvalidatedCarWifiWhileCellularIsActive() {
        assertEquals(
            listOf("wifi:car"),
            WifiCarPlayConnector.systemWifiNetworks(
                bound = null,
                active = "cell:5g",
                all = listOf("cell:5g", "wifi:car"),
            ) { it.startsWith("wifi:") },
        )
    }

    @Test
    fun systemWifiNetworksExcludeProcessBoundNetworkAndDeduplicateActive() {
        assertEquals(
            listOf("wifi:home", "wifi:car"),
            WifiCarPlayConnector.systemWifiNetworks(
                bound = "wifi:bound",
                active = "wifi:home",
                all = listOf("wifi:bound", "wifi:home", "wifi:car", "cell:5g"),
            ) { it.startsWith("wifi:") },
        )
    }

    @Test
    fun classifySystemWifiStateHandlesEmptyPermissionTargetOtherAndPartialObservations() {
        assertEquals(
            CarWifiLink.SystemWifiState.NONE,
            WifiCarPlayConnector.classifySystemWifiState(
                "CarAP",
                systemWifiCount = 0,
                hasLocationPermission = false,
                observedSsids = emptyList(),
            ),
        )
        assertEquals(
            CarWifiLink.SystemWifiState.UNKNOWN,
            WifiCarPlayConnector.classifySystemWifiState(
                "CarAP",
                systemWifiCount = 1,
                hasLocationPermission = false,
                observedSsids = emptyList(),
            ),
        )
        assertEquals(
            CarWifiLink.SystemWifiState.TARGET,
            WifiCarPlayConnector.classifySystemWifiState(
                "CarAP",
                systemWifiCount = 2,
                hasLocationPermission = true,
                observedSsids = listOf("\"HomeWiFi\"", "\"CarAP\""),
            ),
        )
        assertEquals(
            CarWifiLink.SystemWifiState.OTHER,
            WifiCarPlayConnector.classifySystemWifiState(
                "CarAP",
                systemWifiCount = 2,
                hasLocationPermission = true,
                observedSsids = listOf("\"HomeWiFi\"", "\"OfficeWiFi\""),
            ),
        )
        assertEquals(
            CarWifiLink.SystemWifiState.UNKNOWN,
            WifiCarPlayConnector.classifySystemWifiState(
                "CarAP",
                systemWifiCount = 2,
                hasLocationPermission = true,
                observedSsids = listOf("\"HomeWiFi\""),
            ),
        )
    }
}
