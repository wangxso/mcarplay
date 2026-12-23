package com.mcarplay.app.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 运行时构造的可打印 ASCII 测试口令，避免仓库/提交历史出现硬编码口令字面量。 */
private fun syntheticTestPassphrase(): String = CharArray(12) { i -> ('a' + i) }.concatToString()

/**
 * 服务端临时 Wi-Fi 核心回归：输入校验、所有权、未知 forget 拒绝、失败回滚携带 netId、
 * allowAutojoin 真实回读与既有用户配置不改写系统默认路由。
 */
class TemporaryWifiServiceCoreTest {
    private interface TestActionListener {
        fun onSuccess()

        fun onFailure(reason: Int)
    }

    private class FakeConfig(
        var SSID: String = "",
        var networkId: Int = -1,
        var noInternetAccessExpected: Boolean = false,
        var allowAutojoin: Boolean = true,
        var fromWifiNetworkSuggestion: Boolean = false,
        var fromWifiNetworkSpecifier: Boolean = false,
        var methodSsid: String? = null,
    ) {
        fun getSsid(): String? = methodSsid
    }

    private class FakeWifiManager {
        val configs = ArrayList<FakeConfig>()
        var nextNetId: Int = 100
        var addCalls: Int = 0
        var connectCalls: Int = 0
        var forgetCalls: Int = 0
        var allowAutojoinCalls: Int = 0
        var updateCalls: Int = 0
        var failAdd: Boolean = false
        var returnExistingNetId: Int? = null
        var markAddedAsSuggestion: Boolean = false
        var markAddedAsSpecifier: Boolean = false
        var failConfiguredRead: Boolean = false
        var forcePersistedAllowAutojoin: Boolean? = null
        var allowAutojoinMethodResult: Boolean = true
        var applyAllowAutojoin: Boolean = true
        var forgetFailuresRemaining: Int = 0
        var connectMode: String = "success"

        fun getPrivilegedConfiguredNetworks(): List<FakeConfig>? = if (failConfiguredRead) null else configs.toList()

        fun addNetworkPrivileged(config: Any): Int {
            addCalls++
            if (failAdd) return -1
            returnExistingNetId?.let { return it }
            val fake = config as FakeConfig
            val id = nextNetId++
            fake.networkId = id
            if (markAddedAsSuggestion) fake.fromWifiNetworkSuggestion = true
            if (markAddedAsSpecifier) fake.fromWifiNetworkSpecifier = true
            forcePersistedAllowAutojoin?.let { fake.allowAutojoin = it }
            configs += fake
            return id
        }

        fun connect(
            netId: Int,
            listener: TestActionListener,
        ) {
            connectCalls++
            when (connectMode) {
                "success" -> listener.onSuccess()
                "hang" -> Unit
                else -> listener.onFailure(3)
            }
        }

        fun allowAutojoin(
            netId: Int,
            allow: Boolean,
        ): Boolean {
            allowAutojoinCalls++
            if (!allowAutojoinMethodResult) return false
            if (applyAllowAutojoin) {
                configs.firstOrNull { it.networkId == netId }?.allowAutojoin = allow
            }
            return true
        }

        fun forget(
            netId: Int,
            listener: TestActionListener,
        ) {
            forgetCalls++
            if (forgetFailuresRemaining > 0) {
                forgetFailuresRemaining--
                listener.onFailure(1)
                return
            }
            configs.removeAll { it.networkId == netId }
            listener.onSuccess()
        }

        fun updateNetwork(config: Any): Int {
            updateCalls++
            return 999
        }
    }

    private class Rig(
        connectTimeoutMs: Long = 50L,
        forgetTimeoutMs: Long = 50L,
    ) {
        val manager = FakeWifiManager()
        val logs = ArrayList<String>()
        var managerProviderCalls = 0
        var configFactoryHook: ((String, String, Int) -> FakeConfig)? = null
        var configFactoryCalls = 0
        val gateway =
            TemporaryWifiReflectiveGateway(
                listenerClass = TestActionListener::class.java,
                log = { logs += it },
                connectTimeoutMs = connectTimeoutMs,
                forgetTimeoutMs = forgetTimeoutMs,
            )
        val core =
            TemporaryWifiServiceCore(
                gateway = gateway,
                configFactory = { ssid, passphrase, securityType, _ ->
                    configFactoryCalls++
                    configFactoryHook?.invoke(ssid, passphrase, securityType)
                        ?: FakeConfig(SSID = TemporaryWifiProtocol.quoteSsid(ssid))
                },
                readField = ::readReflectiveField,
                writeField = ::writeReflectiveField,
                uidProvider = { 2000 },
                log = { logs += it },
            )

        fun provider(): Any? {
            managerProviderCalls++
            return manager
        }

        fun connect(
            ssid: String? = "Car Hotspot",
            passphrase: String? = syntheticTestPassphrase(),
            securityType: Int = 2,
            channel: Int = 36,
        ): String = core.connectTemporaryWifi({ provider() }, ssid, passphrase, securityType, channel)

        fun forget(netId: Int): Int = core.forgetTemporaryWifi({ provider() }, netId)
    }

    @Test
    fun createsConfigWithVerifiedAllowAutojoinReadbackAndNoCredentialLogs() {
        val rig = Rig()
        val passphrase = syntheticTestPassphrase()
        val result = rig.connect(passphrase = passphrase)
        assertEquals(TemporaryWifiProtocol.encodeCreated(100), result)
        assertEquals(1, rig.manager.addCalls)
        assertEquals(1, rig.manager.connectCalls)
        assertEquals("add + set + post-connect set", 2, rig.manager.allowAutojoinCalls)
        assertEquals("updateNetwork 绝不能被调用", 0, rig.manager.updateCalls)
        val config = rig.manager.configs.single()
        assertEquals(TemporaryWifiProtocol.quoteSsid("Car Hotspot"), config.SSID)
        assertFalse("allowAutojoin 必须真实为 false", config.allowAutojoin)
        assertFalse("noInternetAccessExpected 必须为 false", config.noInternetAccessExpected)
        assertTrue(rig.logs.any { it.contains("allowAutojoin=false") && it.contains("verified=true") })
        assertTrue("日志绝不能包含密码", rig.logs.none { it.contains(passphrase) })
        assertTrue(rig.core.ownedNetIdsForTest() == setOf(100))
    }

    @Test
    fun openNetworkIgnoresNullPassphraseAndInvalidInputFailsBeforeTouchingManager() {
        val rig = Rig()
        assertEquals(TemporaryWifiProtocol.encodeCreated(100), rig.connect(passphrase = null, securityType = 0))
        assertEquals(1, rig.managerProviderCalls)

        val invalidSsid = Rig()
        val result = invalidSsid.connect(ssid = null)
        assertTrue(result.startsWith("unavailable:invalid_ssid"))
        assertEquals("非法输入必须在访问 WifiManager 前失败", 0, invalidSsid.managerProviderCalls)
        assertEquals(0, invalidSsid.manager.addCalls)
        assertEquals(0, invalidSsid.manager.connectCalls)

        val badPass = Rig()
        val badPassphrase = CharArray(4) { i -> ('x' + i) }.concatToString()
        val badResult = badPass.connect(passphrase = badPassphrase)
        assertTrue(badResult.startsWith("unavailable:invalid_passphrase"))
        assertEquals(0, badPass.managerProviderCalls)
        assertTrue(badPass.logs.none { it.contains(badPassphrase) })

        val wep = Rig()
        assertTrue(wep.connect(securityType = 1).startsWith("unavailable:unsupported_security"))
        assertEquals(0, wep.managerProviderCalls)
    }

    @Test
    fun existingUserSavedConfigIsReturnedWithoutSystemConnectOrOwnership() {
        val rig = Rig()
        rig.manager.configs +=
            FakeConfig(
                SSID = TemporaryWifiProtocol.quoteSsid("Car Hotspot"),
                networkId = 7,
                allowAutojoin = false,
            )
        val result = rig.connect()
        assertEquals(TemporaryWifiProtocol.encodeExisting(7, noInternetAccessExpected = false), result)
        assertEquals("PHONE 模式不得调用系统级 connect 改变默认路由", 0, rig.manager.connectCalls)
        assertEquals(0, rig.manager.addCalls)
        assertTrue(rig.core.ownedNetIdsForTest().isEmpty())
        assertTrue(rig.logs.any { it.contains("no system connect") })
        assertEquals(TemporaryWifiProtocol.FORGET_NOT_OWNED, rig.forget(7))
        assertEquals("未知/用户 netId 被拒绝且不调用 forget", 0, rig.manager.forgetCalls)
        assertTrue(rig.manager.configs.any { it.networkId == 7 })
    }

    @Test
    fun suggestionBackedConfigIsIgnoredAsExistingAndAllExistingIdsBlockCollision() {
        val ignored = Rig()
        ignored.manager.configs +=
            FakeConfig(
                SSID = TemporaryWifiProtocol.quoteSsid("Car Hotspot"),
                networkId = 42,
                fromWifiNetworkSuggestion = true,
            )
        assertEquals(TemporaryWifiProtocol.encodeCreated(100), ignored.connect())
        assertEquals(1, ignored.manager.addCalls)
        assertEquals("既有 suggestion 不得被误登记/忘记", 0, ignored.manager.forgetCalls)
        assertTrue(ignored.manager.configs.any { it.networkId == 42 })

        val collision = Rig()
        collision.manager.configs +=
            FakeConfig(
                SSID = TemporaryWifiProtocol.quoteSsid("Car Hotspot"),
                networkId = 42,
                fromWifiNetworkSuggestion = true,
            )
        collision.manager.returnExistingNetId = 42
        val collisionResult = collision.connect()
        assertEquals(TemporaryWifiProtocol.encodeUnavailable("existing_net_id_collision"), collisionResult)
        assertEquals("返回已有 suggestion netId 时绝不能 forget", 0, collision.manager.forgetCalls)
        assertTrue(collision.core.ownedNetIdsForTest().isEmpty())
        assertEquals(TemporaryWifiProtocol.FORGET_NOT_OWNED, collision.forget(42))
        assertEquals(0, collision.manager.forgetCalls)
    }

    @Test
    fun returnedNetIdWithSuggestionOrSpecifierFlagIsNotOwnedOrForgotten() {
        val rig = Rig()
        rig.manager.markAddedAsSuggestion = true
        val result = rig.connect()
        assertEquals(TemporaryWifiProtocol.encodeUnavailable("created_config_not_owned"), result)
        assertEquals("框架标记为 suggestion 的条目绝不删除", 0, rig.manager.forgetCalls)
        assertTrue(rig.core.ownedNetIdsForTest().isEmpty())
    }

    @Test
    fun allowAutojoinMethodFailureOrReadbackMismatchRollsBackWithoutSuccessLog() {
        val methodFail = Rig()
        methodFail.manager.allowAutojoinMethodResult = false
        val failResult = methodFail.connect()
        assertEquals(TemporaryWifiProtocol.encodeUnavailable("allow_autojoin_failed"), failResult)
        assertEquals("失败必须回滚 forget", 1, methodFail.manager.forgetCalls)
        assertEquals("未验证不得继续 connect", 0, methodFail.manager.connectCalls)
        assertTrue(methodFail.logs.none { it.contains("created netId=100") })

        val readbackMismatch = Rig()
        readbackMismatch.manager.applyAllowAutojoin = false
        readbackMismatch.manager.forcePersistedAllowAutojoin = true
        val mismatchResult = readbackMismatch.connect()
        assertEquals(TemporaryWifiProtocol.encodeUnavailable("allow_autojoin_unverified"), mismatchResult)
        assertEquals(1, readbackMismatch.manager.forgetCalls)
        assertEquals(0, readbackMismatch.manager.connectCalls)
        assertTrue(readbackMismatch.logs.none { it.contains("created netId=100") })
        assertTrue(readbackMismatch.logs.any { it.contains("allowAutojoin readback unverified") })
    }

    @Test
    fun connectFailureTimeoutRollbackAndFailedForgetCarryCleanupNetId() {
        val failed = Rig()
        failed.manager.connectMode = "reject"
        assertEquals(TemporaryWifiProtocol.encodeFailed("connect_rejected_3"), failed.connect())
        assertEquals(1, failed.manager.forgetCalls)
        assertTrue(failed.core.ownedNetIdsForTest().isEmpty())

        val timeout = Rig(connectTimeoutMs = 25L)
        timeout.manager.connectMode = "hang"
        assertEquals(TemporaryWifiProtocol.encodeFailed("connect_timeout"), timeout.connect())
        assertEquals(1, timeout.manager.forgetCalls)

        val forgetFail = Rig()
        forgetFail.manager.connectMode = "reject"
        forgetFail.manager.forgetFailuresRemaining = 1
        val result = forgetFail.connect()
        assertEquals(TemporaryWifiProtocol.encodeFailed("connect_rejected_3", cleanupNetId = 100), result)
        assertEquals("回滚失败时服务端仍保留所有权", setOf(100), forgetFail.core.ownedNetIdsForTest())
        assertTrue(forgetFail.manager.configs.any { it.networkId == 100 })
        assertEquals(TemporaryWifiProtocol.FORGET_OK, forgetFail.forget(100))
        assertTrue(forgetFail.core.ownedNetIdsForTest().isEmpty())
        assertEquals(TemporaryWifiProtocol.FORGET_NOT_OWNED, forgetFail.forget(999))
        assertEquals("未知 netId 拒绝且不再调用 gateway", 2, forgetFail.manager.forgetCalls)
    }

    @Test
    fun leftoverServiceOwnedConfigIsRecognizedCleanedBeforeNewJoin() {
        val rig = Rig()
        rig.manager.connectMode = "reject"
        rig.manager.forgetFailuresRemaining = 1
        val first = rig.connect()
        assertTrue(first.contains(":net=100"))
        assertEquals(setOf(100), rig.core.ownedNetIdsForTest())

        rig.manager.connectMode = "success"
        rig.manager.nextNetId = 101
        val second = rig.connect()
        assertEquals(TemporaryWifiProtocol.encodeCreated(101), second)
        assertEquals("遗留临时配置应先被清理", 2, rig.manager.forgetCalls)
        assertEquals(listOf(101), rig.manager.configs.map { it.networkId })
        assertEquals(setOf(101), rig.core.ownedNetIdsForTest())
    }

    @Test
    fun preflightRequiresConnectForgetAndAllowAutojoinMethodsBeforeAdd() {
        class NoConnectManager {
            var addCalls = 0

            fun getPrivilegedConfiguredNetworks(): List<Any> = emptyList<Any>()

            fun addNetworkPrivileged(config: Any): Int {
                addCalls++
                return 100
            }

            fun allowAutojoin(
                netId: Int,
                allow: Boolean,
            ): Boolean = true

            fun forget(
                netId: Int,
                listener: TestActionListener,
            ) = listener.onSuccess()
        }

        val manager = NoConnectManager()
        val rig = Rig()
        val core =
            TemporaryWifiServiceCore(
                gateway = rig.gateway,
                configFactory = { ssid, _, _, _ -> FakeConfig(SSID = TemporaryWifiProtocol.quoteSsid(ssid)) },
                readField = ::readReflectiveField,
                writeField = ::writeReflectiveField,
                uidProvider = { 2000 },
                log = { rig.logs += it },
            )
        val result = core.connectTemporaryWifi({ manager }, "Car", "carplay-pass-1234", 2, 36)
        assertEquals(TemporaryWifiProtocol.encodeUnavailable("connect_method_unavailable"), result)
        assertEquals(0, manager.addCalls)
    }

    @Test
    fun forgetVerifiesConfiguredSsidMatchesOwnedNetId() {
        val reused = Rig()
        assertEquals(TemporaryWifiProtocol.encodeCreated(100), reused.connect())
        reused.manager.configs
            .single()
            .SSID = TemporaryWifiProtocol.quoteSsid("Other Hotspot")
        assertEquals(
            "netId 被复用为其它 SSID 时拒绝 forget 并清除陈旧所有权",
            TemporaryWifiProtocol.FORGET_NOT_OWNED,
            reused.forget(100),
        )
        assertEquals(0, reused.manager.forgetCalls)
        assertTrue(reused.core.ownedNetIdsForTest().isEmpty())
        assertTrue(reused.manager.configs.any { it.networkId == 100 && it.SSID == TemporaryWifiProtocol.quoteSsid("Other Hotspot") })
        assertTrue(reused.logs.any { it.contains("SSID no longer matches owned") })

        val absent = Rig()
        assertEquals(TemporaryWifiProtocol.encodeCreated(100), absent.connect())
        absent.manager.configs.clear()
        assertEquals(TemporaryWifiProtocol.FORGET_OK, absent.forget(100))
        assertEquals("配置已不存在时不得调用 gateway.forget", 0, absent.manager.forgetCalls)
        assertTrue(absent.core.ownedNetIdsForTest().isEmpty())
        assertTrue(absent.logs.any { it.contains("already absent") })

        val unreadable = Rig()
        assertEquals(TemporaryWifiProtocol.encodeCreated(100), unreadable.connect())
        unreadable.manager.failConfiguredRead = true
        assertEquals(TemporaryWifiProtocol.FORGET_UNAVAILABLE, unreadable.forget(100))
        assertEquals(0, unreadable.manager.forgetCalls)
        assertEquals("读取列表失败时保留所有权待重试", setOf(100), unreadable.core.ownedNetIdsForTest())

        val unreadableSsid = Rig()
        assertEquals(TemporaryWifiProtocol.encodeCreated(100), unreadableSsid.connect())
        val config = unreadableSsid.manager.configs.single()
        config.SSID = ""
        config.methodSsid = null
        assertEquals(
            "ROM 读不到配置 SSID 时不得误判为已复用/不匹配，应返回不可用并保留所有权",
            TemporaryWifiProtocol.FORGET_UNAVAILABLE,
            unreadableSsid.forget(100),
        )
        assertEquals(0, unreadableSsid.manager.forgetCalls)
        assertEquals(setOf(100), unreadableSsid.core.ownedNetIdsForTest())
        assertTrue(unreadableSsid.logs.any { it.contains("configured SSID unreadable") })
        // SSID 恢复可读后同一所有权仍可正常完成 forget。
        config.SSID = TemporaryWifiProtocol.quoteSsid("Car Hotspot")
        assertEquals(TemporaryWifiProtocol.FORGET_OK, unreadableSsid.forget(100))
        assertTrue(unreadableSsid.core.ownedNetIdsForTest().isEmpty())
    }

    @Test
    fun configSsidFallbackReadsGetSsidMethodAndMatchesExistingConfig() {
        val rig = Rig()
        rig.manager.configs +=
            FakeConfig(
                SSID = "",
                networkId = 7,
                methodSsid = TemporaryWifiProtocol.quoteSsid("Car Hotspot"),
            )
        val result = rig.connect()
        assertEquals(TemporaryWifiProtocol.encodeExisting(7, noInternetAccessExpected = false), result)
        assertEquals(0, rig.manager.addCalls)
    }

    @Test
    fun returnedNetIdWithSpecifierFlagIsNotOwnedOrForgotten() {
        val rig = Rig()
        rig.manager.markAddedAsSpecifier = true
        val result = rig.connect()
        assertEquals(TemporaryWifiProtocol.encodeUnavailable("created_config_not_owned"), result)
        assertEquals("框架标记为 specifier 的条目绝不删除", 0, rig.manager.forgetCalls)
        assertTrue(rig.core.ownedNetIdsForTest().isEmpty())
    }

    @Test
    fun preflightRejectsMissingForgetOrAllowAutojoinBeforeAdd() {
        class NoForgetManager {
            var addCalls = 0

            fun getPrivilegedConfiguredNetworks(): List<Any> = emptyList<Any>()

            fun addNetworkPrivileged(config: Any): Int {
                addCalls++
                return 100
            }

            fun connect(
                netId: Int,
                listener: TestActionListener,
            ) = listener.onSuccess()

            fun allowAutojoin(
                netId: Int,
                allow: Boolean,
            ): Boolean = true
        }

        class NoAllowManager {
            var addCalls = 0

            fun getPrivilegedConfiguredNetworks(): List<Any> = emptyList<Any>()

            fun addNetworkPrivileged(config: Any): Int {
                addCalls++
                return 101
            }

            fun connect(
                netId: Int,
                listener: TestActionListener,
            ) = listener.onSuccess()

            fun forget(
                netId: Int,
                listener: TestActionListener,
            ) = listener.onSuccess()
        }

        fun run(manager: Any): Pair<String, Int> {
            val rig = Rig()
            val core =
                TemporaryWifiServiceCore(
                    gateway = rig.gateway,
                    configFactory = { ssid, _, _, _ -> FakeConfig(SSID = TemporaryWifiProtocol.quoteSsid(ssid)) },
                    readField = ::readReflectiveField,
                    writeField = ::writeReflectiveField,
                    uidProvider = { 2000 },
                    log = { rig.logs += it },
                )
            val result = core.connectTemporaryWifi({ manager }, "Car", syntheticTestPassphrase(), 2, 36)
            val adds =
                when (manager) {
                    is NoForgetManager -> manager.addCalls
                    is NoAllowManager -> manager.addCalls
                    else -> -1
                }
            return result to adds
        }

        assertEquals(
            TemporaryWifiProtocol.encodeUnavailable("forget_method_unavailable") to 0,
            run(NoForgetManager()),
        )
        assertEquals(
            TemporaryWifiProtocol.encodeUnavailable("allow_autojoin_method_unavailable") to 0,
            run(NoAllowManager()),
        )
    }
}
