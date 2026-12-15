package com.mcarplay.app.net

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VerifiedWifiKeepAliveTest {
    private val request =
        NetworkRequest
            .Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

    @Test
    fun acquireReleaseAndReplacementLifecycle() {
        val registered = mutableListOf<ConnectivityManager.NetworkCallback>()
        val unregistered = mutableListOf<ConnectivityManager.NetworkCallback>()
        val requested = mutableListOf<NetworkRequest>()
        val logs = mutableListOf<String>()
        val keepAlive =
            VerifiedWifiKeepAlive(
                requestNetwork = { request, callback ->
                    requested += request
                    registered += callback
                },
                unregisterNetworkCallback = { unregistered += it },
                log = { logs += it },
            )
        assertFalse(keepAlive.isActive())

        keepAlive.acquire(request)
        assertTrue(keepAlive.isActive())
        assertEquals(1, registered.size)
        assertTrue(unregistered.isEmpty())
        assertTrue("保活请求必须带 TRANSPORT_WIFI", requested.single().hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertFalse(
            "保活请求必须移除 INTERNET 能力",
            requested.single().hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        )

        val first = registered.single()
        keepAlive.acquire(request)
        assertEquals(listOf(first), unregistered)
        assertEquals(2, registered.size)
        assertTrue(keepAlive.isActive())

        val second = registered.last()
        keepAlive.release()
        assertFalse(keepAlive.isActive())
        assertEquals(listOf(first, second), unregistered)

        // release 幂等，不重复 unregister。
        keepAlive.release()
        assertEquals(2, unregistered.size)
        assertTrue(logs.any { it.contains("保活请求") })
    }

    @Test
    fun requestFailureDoesNotThrowAndLeavesInactive() {
        val logs = mutableListOf<String>()
        val keepAlive =
            VerifiedWifiKeepAlive(
                requestNetwork = { _, _ -> throw IllegalStateException("too many requests") },
                unregisterNetworkCallback = { error("不应注销未注册的回调") },
                log = { logs += it },
            )
        keepAlive.acquire(request)
        assertFalse(keepAlive.isActive())
        assertTrue(logs.any { it.contains("启用已核验网络保活请求失败") })
        keepAlive.release()
    }
}
