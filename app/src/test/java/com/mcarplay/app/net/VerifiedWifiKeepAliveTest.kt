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

        val firstToken = keepAlive.acquire(request)
        assertTrue(firstToken != VerifiedWifiKeepAlive.NO_TOKEN)
        assertTrue(keepAlive.isActive())
        assertEquals(1, registered.size)
        assertTrue(unregistered.isEmpty())
        assertTrue("保活请求必须带 TRANSPORT_WIFI", requested.single().hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertFalse(
            "保活请求必须移除 INTERNET 能力",
            requested.single().hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        )

        val first = registered.single()
        val secondToken = keepAlive.acquire(request)
        assertTrue(secondToken != firstToken && secondToken != VerifiedWifiKeepAlive.NO_TOKEN)
        assertEquals(listOf(first), unregistered)
        assertEquals(2, registered.size)
        assertTrue(keepAlive.isActive())

        // 旧 token（例如上一轮绑定迟到的 onLost）不得释放当前新绑定保活。
        keepAlive.release(firstToken)
        assertTrue(keepAlive.isActive())
        assertEquals(listOf(first), unregistered)

        val second = registered.last()
        keepAlive.release(secondToken)
        assertFalse(keepAlive.isActive())
        assertEquals(listOf(first, second), unregistered)

        // release 幂等，不重复 unregister。
        keepAlive.release(secondToken)
        assertEquals(2, unregistered.size)
        assertTrue(logs.any { it.contains("保活请求") })

        val thirdToken = keepAlive.acquire(request)
        assertTrue(keepAlive.isActive())
        keepAlive.releaseAll()
        assertFalse(keepAlive.isActive())
        assertEquals(registered.last(), unregistered.last())
        assertTrue(thirdToken != VerifiedWifiKeepAlive.NO_TOKEN)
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
        val token = keepAlive.acquire(request)
        assertEquals(VerifiedWifiKeepAlive.NO_TOKEN, token)
        assertFalse(keepAlive.isActive())
        assertTrue(logs.any { it.contains("启用已核验网络保活请求失败") })
        keepAlive.release(token)
        keepAlive.releaseAll()
    }

    @Test
    fun ensureReusesActiveTokenWithoutReplacingCallbackAndReportsFailure() {
        val registered = mutableListOf<ConnectivityManager.NetworkCallback>()
        val unregistered = mutableListOf<ConnectivityManager.NetworkCallback>()
        val logs = mutableListOf<String>()
        val keepAlive =
            VerifiedWifiKeepAlive(
                requestNetwork = { _, callback -> registered += callback },
                unregisterNetworkCallback = { unregistered += it },
                log = { logs += it },
            )
        val first = keepAlive.ensure(request)
        assertTrue(first != VerifiedWifiKeepAlive.NO_TOKEN)
        val again = keepAlive.ensure(request)
        assertEquals(first, again)
        assertEquals(1, registered.size)
        assertTrue(unregistered.isEmpty())
        keepAlive.release(first)
        keepAlive.releaseAll()
        assertTrue(unregistered.size == 1)

        var fail = false
        val failing =
            VerifiedWifiKeepAlive(
                requestNetwork = { _, _ -> if (fail) throw IllegalStateException("failed") else Unit },
                unregisterNetworkCallback = {},
                log = { logs += it },
            )
        fail = true
        assertEquals(VerifiedWifiKeepAlive.NO_TOKEN, failing.ensure(request))
        assertFalse(failing.isActive())
        fail = false
        val token = failing.ensure(request)
        assertTrue(token != VerifiedWifiKeepAlive.NO_TOKEN)
        assertEquals(token, failing.ensure(request))
    }
}
