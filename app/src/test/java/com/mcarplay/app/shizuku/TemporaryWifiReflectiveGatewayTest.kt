package com.mcarplay.app.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android 12–17 反射签名分发回归：用假 WifiManager / 假 ActionListener 接口覆盖
 * addNetworkPrivileged int vs AddNetworkResult、connect 重载、allowAutojoin、forget。
 */
class TemporaryWifiReflectiveGatewayTest {
    interface TestActionListener {
        fun onSuccess()

        fun onFailure(reason: Int)
    }

    data class FakeAddNetworkResult(
        val statusCode: Int,
        val networkId: Int,
    )

    class IntAddManager {
        var calls: Int = 0
        var lastUid: Int? = null

        fun addNetworkPrivileged(config: Any): Int {
            calls++
            return 5
        }
    }

    class ResultAddManager {
        fun addNetworkPrivileged(config: Any): FakeAddNetworkResult = FakeAddNetworkResult(statusCode = 0, networkId = 7)
    }

    class FailedResultAddManager {
        fun addNetworkPrivileged(config: Any): FakeAddNetworkResult = FakeAddNetworkResult(statusCode = 2, networkId = 99)
    }

    class TwoArgAddManager {
        var uid: Int = -1

        fun addNetworkPrivileged(
            config: Any,
            uid: Int,
        ): Int {
            this.uid = uid
            return 8
        }
    }

    class UpdateOnlyManager {
        var updateCalls: Int = 0

        fun updateNetwork(config: Any): Int {
            updateCalls++
            return 9
        }
    }

    class ConnectIntManager {
        var seenNetId: Int = -1

        fun connect(
            netId: Int,
            listener: TestActionListener,
        ) {
            seenNetId = netId
            listener.onSuccess()
        }
    }

    class ConnectConfigManager {
        var seenConfig: Any? = null

        fun connect(
            config: Any,
            listener: TestActionListener,
        ) {
            seenConfig = config
            listener.onSuccess()
        }
    }

    class ConnectBothManager {
        var seenNetId: Int = -1
        var seenConfig: Any? = null

        fun connect(
            netId: Int,
            listener: TestActionListener,
        ) {
            seenNetId = netId
            listener.onSuccess()
        }

        fun connect(
            config: Any,
            listener: TestActionListener,
        ) {
            seenConfig = config
            listener.onSuccess()
        }
    }

    class ConnectFailManager {
        fun connect(
            netId: Int,
            listener: TestActionListener,
        ) {
            listener.onFailure(3)
        }
    }

    class AllowAutojoinManager {
        var netId: Int = -1
        var allow: Boolean = true

        fun allowAutojoin(
            netId: Int,
            allow: Boolean,
        ): Boolean {
            this.netId = netId
            this.allow = allow
            return true
        }
    }

    class ForgetManager {
        var forgotten: Int = -1

        fun forget(
            netId: Int,
            listener: TestActionListener,
        ) {
            forgotten = netId
            listener.onSuccess()
        }
    }

    class ForgetFailManager {
        fun forget(
            netId: Int,
            listener: TestActionListener,
        ) {
            listener.onFailure(2)
        }
    }

    class ForgetTimeoutManager {
        fun forget(
            netId: Int,
            listener: TestActionListener,
        ): Unit = Unit
    }

    private fun gateway(logs: MutableList<String> = mutableListOf()): TemporaryWifiReflectiveGateway =
        TemporaryWifiReflectiveGateway(listenerClass = TestActionListener::class.java, log = { logs += it })

    @Test
    fun addNetworkDispatchHandlesIntAndAddNetworkResultSignatures() {
        val intManager = IntAddManager()
        assertEquals(5, gateway().addNetwork(intManager, "config", uid = 2000))
        assertEquals(1, intManager.calls)

        assertEquals(7, gateway().addNetwork(ResultAddManager(), "config", uid = 2000))

        val failed = gateway()
        assertNull(failed.addNetwork(FailedResultAddManager(), "config", uid = 2000))

        val twoArg = TwoArgAddManager()
        assertEquals(8, gateway().addNetwork(twoArg, "config", uid = 2000))
        assertEquals(2000, twoArg.uid)

        val updateOnly = UpdateOnlyManager()
        assertNull(
            "addNetworkPrivileged 失败时绝不回退 updateNetwork（会改写既有用户配置）",
            gateway().addNetwork(updateOnly, "config", uid = 2000),
        )
        assertEquals(0, updateOnly.updateCalls)
    }

    @Test
    fun capabilityProbesAndConnectTimeoutFailClosed() {
        val config = "config-object"
        assertTrue(gateway().hasConnectMethod(ConnectIntManager(), config))
        assertFalse(gateway().hasConnectMethod(IntAddManager(), config))
        assertTrue(gateway().hasForgetMethod(ForgetManager()))
        assertFalse(gateway().hasForgetMethod(IntAddManager()))
        assertTrue(gateway().hasAllowAutojoinMethod(AllowAutojoinManager()))
        assertFalse(gateway().hasAllowAutojoinMethod(IntAddManager()))

        val noCallback =
            object {
                @Suppress("unused")
                fun connect(
                    netId: Int,
                    listener: TestActionListener,
                ): Unit = Unit
            }
        val result =
            TemporaryWifiReflectiveGateway(
                listenerClass = TestActionListener::class.java,
                connectTimeoutMs = 25L,
            ).connectNetwork(noCallback, netId = 9, config = config)
        assertFalse("回调超时必须按失败返回", result.ok)
        assertEquals("timeout", result.reason)
    }

    @Test
    fun connectDispatchPrefersIntOverloadThenFallsBackToConfiguration() {
        val intManager = ConnectIntManager()
        val intResult = gateway().connectNetwork(intManager, netId = 11, config = "config")
        assertTrue(intResult.ok)
        assertEquals("success", intResult.reason)
        assertEquals(11, intManager.seenNetId)

        val config = "config-object"
        val configManager = ConnectConfigManager()
        val configResult = gateway().connectNetwork(configManager, netId = 12, config = config)
        assertTrue(configResult.ok)
        assertEquals(config, configManager.seenConfig)

        val both = ConnectBothManager()
        val bothResult = gateway().connectNetwork(both, netId = 13, config = config)
        assertTrue(bothResult.ok)
        assertEquals(13, both.seenNetId)
        assertNull("存在 connect(int, ActionListener) 时必须优先使用 int 重载", both.seenConfig)

        val failed = gateway().connectNetwork(ConnectFailManager(), netId = 14, config = config)
        assertFalse(failed.ok)
        assertEquals("rejected_3", failed.reason)
    }

    @Test
    fun allowAutojoinAndForgetDispatchAcrossSignatures() {
        val allow = AllowAutojoinManager()
        assertTrue(gateway().setAllowAutojoin(allow, netId = 21, allow = false))
        assertEquals(21, allow.netId)
        assertFalse(allow.allow)

        val forget = ForgetManager()
        assertTrue(gateway().forgetNetwork(forget, netId = 42))
        assertEquals(42, forget.forgotten)

        assertFalse(gateway().setAllowAutojoin(IntAddManager(), netId = 1, allow = false))
        assertFalse(gateway().forgetNetwork(IntAddManager(), netId = 1))
        assertFalse(TemporaryWifiReflectiveGateway(listenerClass = null).forgetNetwork(forget, netId = 2))
    }

    @Test
    fun forgetFailureTimeoutAndInterruptReturnFalseSafely() {
        assertFalse(gateway().forgetNetwork(ForgetFailManager(), netId = 31))

        val logs = mutableListOf<String>()
        val timeoutGateway =
            TemporaryWifiReflectiveGateway(
                listenerClass = TestActionListener::class.java,
                log = { logs += it },
                forgetTimeoutMs = 25L,
            )
        assertFalse("forget 回调超时必须按失败返回", timeoutGateway.forgetNetwork(ForgetTimeoutManager(), netId = 32))
        assertTrue(logs.any { it.contains("forget netId=32 ok=false completed=false") })

        Thread.currentThread().interrupt()
        try {
            assertFalse(
                "forget 中断时必须退出并保持中断标记",
                gateway().forgetNetwork(ForgetTimeoutManager(), netId = 33),
            )
            assertTrue("中断标记必须恢复", Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
