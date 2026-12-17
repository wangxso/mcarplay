package com.mcarplay.app.bridge

import com.mcarplay.app.net.InternetNetworkCandidate
import com.mcarplay.app.net.InternetRouteFailover
import com.mcarplay.app.net.InternetRouteSnapshot
import com.mcarplay.app.net.selectSubscriptionFallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeInternetRouteTest {
    @Test
    fun defaultValidatedNetworkKeepsPrimaryRoute() {
        val home = candidate("home", default = true, validated = true, wifi = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertNull(selectSubscriptionFallback(snapshot(active = "home", candidates = listOf(home, cell)), "cell", false))
    }

    @Test
    fun boundProjectionWifiFallsBackToCellularEvenWhenValidated() {
        val car = candidate("car", bound = true, default = true, validated = true, wifi = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertEquals(
            "cell",
            selectSubscriptionFallback(
                snapshot(active = "car", bound = "car", candidates = listOf(car, cell)),
                fallback = "cell",
                defaultFailed = false,
            ),
        )
        assertEquals(
            "cell",
            selectSubscriptionFallback(
                snapshot(active = "car", bound = "car", candidates = listOf(car, cell)),
                fallback = "cell",
                defaultFailed = true,
            ),
        )
    }

    @Test
    fun unvalidatedHotspotAndCaptivePortalFallBackToCellular() {
        val hotspot = candidate("hotspot", default = true, wifi = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertEquals(
            "cell",
            selectSubscriptionFallback(
                snapshot(active = "hotspot", candidates = listOf(hotspot, cell)),
                fallback = "cell",
                defaultFailed = false,
            ),
        )
        val portal = hotspot.copy(token = "portal", isValidated = true, isCaptivePortal = true)
        assertEquals(
            "cell",
            selectSubscriptionFallback(
                snapshot(active = "portal", candidates = listOf(portal, cell)),
                fallback = "cell",
                defaultFailed = false,
            ),
        )
    }

    @Test
    fun validatedVpnDefaultIsUsableWithoutFallback() {
        val vpn = candidate("vpn", default = true, validated = true)
        val cell = candidate("cell", validated = true, cellular = true)
        assertNull(
            selectSubscriptionFallback(
                snapshot(active = "vpn", candidates = listOf(vpn, cell)),
                fallback = "cell",
                defaultFailed = false,
            ),
        )
    }

    @Test
    fun missingDefaultReturnsTrackedFallbackOrNull() {
        val cell = candidate("cell", validated = true, cellular = true)
        assertNull(selectSubscriptionFallback(snapshot(active = null, candidates = listOf(cell)), fallback = null, false))
        assertEquals(
            "cell",
            selectSubscriptionFallback(snapshot(active = null, candidates = listOf(cell)), fallback = "cell", false),
        )
    }

    @Test
    fun failoverResetsOnSuccessOrDefaultNetworkChange() {
        val failover = InternetRouteFailover()
        failover.observeDefault("net-1")
        assertFalse(failover.defaultFailed)
        failover.noteFailure(usedDefaultNetwork = false)
        assertFalse("走兜底网络的失败不得累计默认网络失败", failover.defaultFailed)

        failover.noteFailure(usedDefaultNetwork = true)
        assertTrue(failover.defaultFailed)
        failover.observeDefault("net-1")
        assertTrue("默认网络未变时保留失败判定", failover.defaultFailed)

        failover.noteSuccess(usedDefaultNetwork = true)
        assertFalse(failover.defaultFailed)

        failover.noteFailure(usedDefaultNetwork = true)
        assertTrue(failover.defaultFailed)
        failover.observeDefault("net-2")
        assertFalse("默认网络更换（会话结束解绑/切网）时复位失败判定", failover.defaultFailed)
    }

    private fun snapshot(
        active: String?,
        bound: String? = null,
        candidates: List<InternetNetworkCandidate<String>>,
    ): InternetRouteSnapshot<String> = InternetRouteSnapshot(active = active, bound = bound, candidates = candidates)

    private fun candidate(
        token: String,
        bound: Boolean = false,
        default: Boolean = false,
        internet: Boolean = true,
        validated: Boolean = false,
        captive: Boolean = false,
        cellular: Boolean = false,
        wifi: Boolean = false,
    ): InternetNetworkCandidate<String> =
        InternetNetworkCandidate(
            token = token,
            isBoundProjectionWifi = bound,
            isSystemDefault = default,
            hasInternet = internet,
            isValidated = validated,
            isCellular = cellular,
            isWifi = wifi,
            isCaptivePortal = captive,
        )
}
