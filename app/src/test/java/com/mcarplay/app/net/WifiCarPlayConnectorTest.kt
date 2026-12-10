package com.mcarplay.app.net

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.net.wifi.WifiInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * C2-3：实时 Wi-Fi 身份映射的纯函数测试。真正读取 `WifiInfo` 的路径仍需设备证据，
 * 这里固定「什么算同一安全类型/信道」的判据，避免把 WPA3 过渡或未知字段误判成另一张网络。
 */
class WifiCarPlayConnectorTest {
    @Test
    fun mapsSystemSecurityTypesToKnownIap2Candidates() {
        assertEquals(setOf(0), WifiCarPlayConnector.securityTypesOf(WifiInfo.SECURITY_TYPE_OPEN))
        assertEquals(setOf(1), WifiCarPlayConnector.securityTypesOf(WifiInfo.SECURITY_TYPE_WEP))
        assertEquals(
            "PSK 可能同时是 WPA2 与 WPA3 过渡，不能单值判定",
            setOf(2, 3),
            WifiCarPlayConnector.securityTypesOf(WifiInfo.SECURITY_TYPE_PSK),
        )
        assertEquals(
            "SAE 关联可能是 WPA3 transition，也可能是 SAE-only；target=3/4 的细判由 policy/连接结果决定",
            setOf(3, 4),
            WifiCarPlayConnector.securityTypesOf(WifiInfo.SECURITY_TYPE_SAE),
        )
        assertTrue(WifiCarPlayConnector.securityTypesOf(WifiInfo.SECURITY_TYPE_OWE).isEmpty())
        assertTrue(WifiCarPlayConnector.securityTypesOf(WifiInfo.SECURITY_TYPE_UNKNOWN).isEmpty())
    }

    @Test
    fun mapsWifiFrequencyToChannelFor24And5And6Ghz() {
        assertEquals(null, WifiCarPlayConnector.channelForFrequency(5000))
        assertEquals(null, WifiCarPlayConnector.channelForFrequency(5165))
        assertEquals(34, WifiCarPlayConnector.channelForFrequency(5170))
        assertEquals(1, WifiCarPlayConnector.channelForFrequency(2412))
        assertEquals(13, WifiCarPlayConnector.channelForFrequency(2472))
        assertEquals(14, WifiCarPlayConnector.channelForFrequency(2484))
        assertEquals(36, WifiCarPlayConnector.channelForFrequency(5180))
        assertEquals(149, WifiCarPlayConnector.channelForFrequency(5745))
        assertEquals(1, WifiCarPlayConnector.channelForFrequency(5955))
        assertEquals(2, WifiCarPlayConnector.channelForFrequency(5935))
        assertEquals(197, WifiCarPlayConnector.channelForFrequency(6935))
        assertEquals(233, WifiCarPlayConnector.channelForFrequency(7115))
    }

    @Test
    fun unknownOrNonStandardFrequenciesStayUnknown() {
        assertEquals(null, WifiCarPlayConnector.channelForFrequency(0))
        assertEquals(null, WifiCarPlayConnector.channelForFrequency(2400))
        assertEquals(null, WifiCarPlayConnector.channelForFrequency(5900))
    }
}

@RunWith(RobolectricTestRunner::class)
class WifiCarPlayConnectorProbeTest {
    private class DeniedLocationContext(
        base: Context,
    ) : ContextWrapper(base) {
        override fun checkPermission(
            permission: String,
            pid: Int,
            uid: Int,
        ): Int = PackageManager.PERMISSION_DENIED
    }

    @Test
    fun noLocationPermissionSafelyReturnsUnknownIdentity() {
        val context = DeniedLocationContext(RuntimeEnvironment.getApplication())
        val connector = WifiCarPlayConnector(context) {}
        assertNull("无定位权限时 probe 必须安全失败，不猜网络身份", connector.currentWifiLinkIdentity())
    }

    @Test
    fun wifiSelectionNeverPicksAnUnboundNonWifiOrArbitraryCallback() {
        assertEquals(
            "wifi:car",
            WifiCarPlayConnector.chooseWifiNetworkTarget("wifi:car", "wifi:home") { it.startsWith("wifi:") },
        )
        assertNull(WifiCarPlayConnector.chooseWifiNetworkTarget(null, "cell:5g") { it.startsWith("wifi:") })
    }
}
