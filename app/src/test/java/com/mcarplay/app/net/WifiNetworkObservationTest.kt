package com.mcarplay.app.net

import android.Manifest
import android.app.Application
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.NetworkSpecifier
import android.net.TransportInfo
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiSsid
import android.os.SystemClock
import android.provider.Settings
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession.WifiConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import android.net.wifi.WifiConfiguration as FrameworkWifiConfiguration

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = Application::class,
    shadows = [WifiNetworkObservationTest.Connectivity::class],
)
class WifiNetworkObservationTest {
    private val application = RuntimeEnvironment.getApplication()
    private val manager = application.getSystemService(ConnectivityManager::class.java)
    private val connectivity = shadowOf(manager) as Connectivity
    private val connector =
        WifiCarPlayConnector(application, automaticRetries = { false }, log = {}).also {
            shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    @Test
    fun trustedWifiSsidReadsAndLossMonitorRequireTrusted() {
        connectivity.addWifi(101, "Untrusted", trusted = false)
        val target = connectivity.addWifi(102, "System Wi-Fi", trusted = true)
        connectivity.active = target
        val lost = mutableListOf<String>()
        connector.onNetworkLost = { ssid, _ -> lost += ssid }

        assertEquals("System Wi-Fi", connector.currentWifiSsid())
        assertEquals(target, connector.verifiedWifiNetwork("System Wi-Fi"))
        assertEquals(CarWifiLink.SystemWifiState.TARGET, connector.systemActiveWifiState("System Wi-Fi"))
        assertTrue(connector.bindVerifiedNetwork(target, "System Wi-Fi"))

        assertEquals(4, connectivity.requests.size)
        assertTrue(connectivity.requests.all { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) })
        assertTrue(connectivity.requests.none { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) })
        assertTrue("默认绑定不得注册主动保活请求", connectivity.activeCallbacks.isEmpty())
        connectivity.lose(target)
        assertEquals(listOf("System Wi-Fi"), lost)
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun keepAliveRequestIsActiveWhileBoundAndNeverOverwritesVerifiedHandle() {
        val other = connectivity.addWifi(101, "Office-WiFi", trusted = true)
        val target = connectivity.addWifi(102, "Car hotspot", trusted = true)
        // 手机流量优先场景：系统默认 activeNetwork 仍是蜂窝（这里用 null 模拟非 Wi-Fi 默认网络）。
        connectivity.active = null
        val lost = mutableListOf<String>()
        connector.onNetworkLost = { ssid, _ -> lost += ssid }

        assertTrue(connector.bindVerifiedNetwork(target, "Car hotspot", keepAlive = true))
        assertEquals(target, manager.boundNetworkForProcess)
        assertEquals(target, connector.currentNetwork)

        val request = connectivity.activeRequests.single()
        assertTrue(request.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertFalse(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        val keepAlive = connectivity.activeCallbacks.single()
        keepAlive.onAvailable(other)
        keepAlive.onCapabilitiesChanged(
            other,
            shadowOf(NetworkCapabilities()).addTransportType(NetworkCapabilities.TRANSPORT_WIFI),
        )
        keepAlive.onLost(other)
        assertEquals("保活回调不得覆盖已核验句柄", target, connector.currentNetwork)
        assertEquals(target, manager.boundNetworkForProcess)
        assertTrue(lost.isEmpty())

        connector.release()
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
        assertNull(connector.currentNetwork)
    }

    @Test
    fun keepAliveStopsOnNextBindAndLoss() {
        val first = connectivity.addWifi(101, "Car hotspot", trusted = true)
        val second = connectivity.addWifi(102, "Car hotspot 2", trusted = true)
        assertTrue(connector.bindVerifiedNetwork(first, "Car hotspot", keepAlive = true))
        assertEquals(1, connectivity.activeCallbacks.size)

        // 下一次默认绑定先释放上一轮保活，且自己不额外注册。
        assertTrue(connector.bindVerifiedNetwork(second, "Car hotspot 2"))
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertEquals(second, connector.currentNetwork)

        assertTrue(connector.bindVerifiedNetwork(second, "Car hotspot 2", keepAlive = true))
        assertEquals(1, connectivity.activeCallbacks.size)
        connectivity.lose(second)
        assertTrue("网络断开后必须释放保活请求", connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun staleOnLostFromOlderBindingCannotReleaseNewKeepAlive() {
        val first = connectivity.addWifi(101, "Car hotspot 1", trusted = true)
        val second = connectivity.addWifi(102, "Car hotspot 2", trusted = true)

        assertTrue(connector.bindVerifiedNetwork(first, "Car hotspot 1", keepAlive = true))
        val firstPassive = connectivity.registeredPassiveCallbacks.single()
        assertEquals(1, connectivity.activeCallbacks.size)

        assertTrue(connector.bindVerifiedNetwork(second, "Car hotspot 2", keepAlive = true))
        val secondKeepAlive = connectivity.activeCallbacks.single()
        assertEquals(second, connector.currentNetwork)

        // 模拟旧绑定的被动回调在下一轮绑定后才迟到：不得注销新绑定的保活请求。
        firstPassive.onLost(first)
        assertEquals(1, connectivity.activeCallbacks.size)
        assertTrue(secondKeepAlive in connectivity.activeCallbacks)
        assertEquals(second, connector.currentNetwork)
        assertEquals(second, manager.boundNetworkForProcess)
    }

    @Test
    fun lostCallbackCarriesOnlyTheAttemptThatClaimedThisBinding() {
        val first = connectivity.addWifi(101, "Car hotspot", trusted = true)
        val replacement = connectivity.addWifi(102, "Car hotspot", trusted = false)
        val affected = mutableListOf<String?>()
        connector.onNetworkLost = { _, attemptId -> affected += attemptId }

        assertTrue(connector.bindVerifiedNetwork(first, "Car hotspot"))
        assertEquals(first, connector.claimNetwork("old"))
        val oldCallback = connectivity.registeredPassiveCallbacks.single()
        assertTrue(connector.bindVerifiedNetwork(replacement, "Car hotspot"))
        assertNull(connector.networkFor("old"))
        assertEquals(replacement, connector.claimNetwork("current"))
        oldCallback.onLost(first)
        assertTrue(affected.isEmpty())

        connectivity.lose(replacement)
        assertEquals(listOf("current"), affected)
        assertNull(connector.claimNetwork("next"))
    }

    @Test
    fun learningTheSsidOnTheSameVerifiedNetworkPreservesDiscoveryAndUpdatesLossCallback() {
        val target = connectivity.addWifi(101, "Car hotspot", trusted = true)
        val affected = mutableListOf<Pair<String, String?>>()
        connector.onNetworkLost = { ssid, attemptId -> affected += ssid to attemptId }
        assertTrue(connector.bindVerifiedNetwork(target, "(Invited Wi-Fi)"))
        assertEquals(target, connector.claimNetwork("discovery"))
        val oldCallback = connectivity.registeredPassiveCallbacks.single()

        assertTrue(connector.bindVerifiedNetwork(target, "Car hotspot"))
        oldCallback.onLost(target)
        assertTrue(affected.isEmpty())
        assertEquals(target, connector.networkFor("discovery"))
        assertEquals(target, manager.boundNetworkForProcess)

        connectivity.lose(target)
        assertEquals(listOf("Car hotspot" to "discovery"), affected)
        assertNull(connector.networkFor("discovery"))
    }

    @Test
    fun sameHandleBorrowedOnConnectorAfterReadFailure() = checkBorrowedRefresh(true)

    @Test
    fun sameHandleBorrowedOnConnectorWithReadableRoute() = checkBorrowedRefresh(false)

    private fun checkBorrowedRefresh(failRead: Boolean) {
        val target = connectivity.addWifi(101, "Car hotspot", trusted = true)
        assertTrue(manager.bindProcessToNetwork(target))
        assertTrue(connector.bindVerifiedNetwork(target, "(Invited Wi-Fi)"))
        assertEquals(target, connector.claimNetwork("discovery"))
        val oldCallback = connectivity.registeredPassiveCallbacks.single()
        connectivity.failNextBindingRead = failRead
        assertTrue(connector.bindVerifiedNetwork(target, "Car hotspot"))
        assertFalse(connectivity.failNextBindingRead)
        oldCallback.onLost(target)
        assertEquals(target, connector.networkFor("discovery"))
        connector.release()
        assertEquals(0, connectivity.listenerCount)
        assertEquals(target, manager.boundNetworkForProcess)
    }

    @Test
    fun activeAttemptClaimSurvivesBindCurrentWifiReplacementAndRealLossStillNotifies() {
        val target = connectivity.addWifi(101, "Car hotspot", trusted = true)
        val affected = mutableListOf<String?>()
        connector.onNetworkLost = { _, attemptId -> affected += attemptId }
        assertTrue(connector.bindVerifiedNetwork(target, "Car hotspot"))
        assertEquals(target, connector.claimNetwork("attempt-A"))

        val results = mutableListOf<Network?>()
        connector.bindCurrentWifi(ssidHint = "Car hotspot", expectedSsid = "Car hotspot") { results += it }

        assertEquals(listOf(target), results)
        assertEquals("重绑请求不得清掉 active attempt 的 claim", target, connector.networkFor("attempt-A"))
        assertTrue(affected.isEmpty())

        connectivity.lose(target)
        assertEquals("真实 onLost 仍只通知原 claim", listOf<String?>("attempt-A"), affected)
        assertNull(connector.networkFor("attempt-A"))
    }

    @Test
    fun activeAttemptClaimSurvivesSpecifierJoinReplacementAndRealLossStillNotifies() {
        val target = connectivity.addWifi(101, "Car hotspot", trusted = true)
        val affected = mutableListOf<String?>()
        connector.onNetworkLost = { _, attemptId -> affected += attemptId }
        assertTrue(connector.bindVerifiedNetwork(target, "Car hotspot"))
        assertEquals(target, connector.claimNetwork("attempt-B"))

        val joined =
            connector.joinCarPlayNetwork(
                ssid = "Car hotspot",
                passphrase = "test-passphrase",
                securityType = 2,
                channel = 0,
                timeoutMillis = 2_000L,
                requireReceiverBand = false,
                isCancelled = { false },
                quickFallback = null,
                deepFallback = null,
                userChoicePending = null,
                awaitLatch = { latch, ms -> latch.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS) },
            )

        assertTrue("替换入网应成功: $joined", joined is CarWifiLink.JoinResult.Joined)
        assertEquals("替换入网不得清掉 active attempt 的 claim", target, connector.networkFor("attempt-B"))
        assertTrue(affected.isEmpty())

        connectivity.lose(target)
        assertEquals("真实 onLost 仍只通知原 claim", listOf<String?>("attempt-B"), affected)
        assertNull(connector.networkFor("attempt-B"))
    }

    private fun deliverPrivate(
        callback: ConnectivityManager.NetworkCallback,
        id: Int = 102,
        ssid: String = "Car hotspot",
        redactSpecifier: Boolean = false,
    ): Network {
        val request = connectivity.activeRequests.last()
        val specifier = request.networkSpecifier as WifiNetworkSpecifier
        val configuration =
            FrameworkWifiConfiguration(ReflectionHelpers.getField<FrameworkWifiConfiguration>(specifier, "wifiConfiguration"))
        configuration.SSID = "\"$ssid\""
        configuration.BSSID = "02:00:00:00:00:11"
        val agent =
            Class
                .forName("android.net.wifi.WifiNetworkAgentSpecifier")
                .getConstructor(FrameworkWifiConfiguration::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .newInstance(configuration, ScanResult.WIFI_BAND_5_GHZ, true) as NetworkSpecifier
        val target = connectivity.addWifi(id, ssid, trusted = true)
        val capabilities = checkNotNull(manager.getNetworkCapabilities(target))
        shadowOf(capabilities).setNetworkSpecifier(agent)
        assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
        assertTrue(request.canBeSatisfiedBy(capabilities))
        shadowOf(capabilities).removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
        assertFalse(request.canBeSatisfiedBy(capabilities))
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
        if (redactSpecifier) shadowOf(capabilities).setNetworkSpecifier(null as NetworkSpecifier?)
        callback.onAvailable(target)
        callback.onCapabilitiesChanged(target, capabilities)
        return target
    }

    private fun arrangePrivate(): Network {
        connectivity.onSpecifier = { _, callback -> deliverPrivate(callback) }
        return ShadowNetwork.newInstance(102)
    }

    private fun privateJoin(
        channel: Int,
        client: WifiCarPlayConnector = connector,
        requireBand: Boolean = channel != 0,
        localOnly: Boolean = false,
        cancelled: () -> Boolean = { false },
        picker: ((Long) -> Boolean)? = null,
        await: (CountDownLatch, Long) -> Boolean = { latch, millis ->
            if (latch.count != 0L) SystemClock.sleep(millis)
            latch.count == 0L
        },
    ) = client.joinCarPlayNetwork(
        ssid = "Car hotspot",
        passphrase = syntheticWifiFixture("private"),
        securityType = 2,
        channel = channel,
        timeoutMillis = 12_000L,
        requireReceiverBand = requireBand,
        localOnly = localOnly,
        isCancelled = cancelled,
        userChoicePending = picker,
        awaitLatch = await,
    )

    @Test
    fun nearDeadlinePickerReturnKeepsFirstRequestUntilItsAssociationCallback() {
        val visibility = WifiChoiceVisibility()
        val client = WifiCarPlayConnector(application, choiceReturnedAt = visibility::returnedAt, log = {})
        val started = SystemClock.uptimeMillis()
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        lateinit var first: ConnectivityManager.NetworkCallback
        connectivity.onSpecifier = { _, callback ->
            if (connectivity.activeRequests.size == 1) first = callback
        }
        val result =
            privateJoin(
                36,
                client,
                picker = visibility::pending,
                await = { latch, millis ->
                    SystemClock.sleep(millis)
                    val now = SystemClock.uptimeMillis()
                    if (now - started == 400L) visibility.visibilityChanged(false, now)
                    if (now - started == 4_800L) visibility.visibilityChanged(true, now)
                    if (now - started == 5_400L) {
                        first.onAvailable(target)
                        first.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
                    }
                    latch.count == 0L
                },
            )
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(CarWifiLink.JoinResult.Joined(target), result)
        assertEquals(target, manager.boundNetworkForProcess)
        client.release()
        assertTrue(connectivity.activeCallbacks.isEmpty())
    }

    @Test
    fun silentRequestWithoutPickerReturnsToNormalRetryAndReleasesBothOwners() {
        verifySilentTimeout(resumeAt = null, expectedResend = 5_400L)
    }

    @Test
    fun pickerReturnOnlyAddsTheRemainingGraceAndNeverExtendsTheTotalBudget() {
        verifySilentTimeout(resumeAt = 4_800L, expectedResend = 6_200L)
    }

    @Test
    fun earlyPickerReturnKeepsOriginalFirstWindow() {
        verifySilentTimeout(resumeAt = 1_000L, expectedResend = 5_400L)
    }

    @Test
    fun stoppedUiCannotExtendARequestOnReturningToTheForeground() {
        verifySilentTimeout(resumeAt = 4_800L, expectedResend = 5_400L, stopped = true)
    }

    private fun verifySilentTimeout(
        resumeAt: Long?,
        expectedResend: Long,
        stopped: Boolean = false,
    ) {
        val visibility = WifiChoiceVisibility()
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, choiceReturnedAt = visibility::returnedAt, log = logs::add)
        val started = SystemClock.uptimeMillis()
        val issued = mutableListOf<Long>()
        val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
        connectivity.onSpecifier = { _, callback ->
            issued += SystemClock.uptimeMillis() - started
            callbacks += callback
            assertEquals(setOf(callback), connectivity.activeCallbacks)
        }
        val result =
            privateJoin(0, client, picker = visibility::pending) { _, millis ->
                SystemClock.sleep(millis)
                val now = SystemClock.uptimeMillis()
                if (resumeAt != null && now - started == 400L) visibility.visibilityChanged(false, now)
                if (stopped && now - started == 600L) visibility.stopped()
                if (now - started == resumeAt) visibility.visibilityChanged(true, now)
                false
            }
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertEquals(listOf(0L, expectedResend), issued)
        assertEquals(12_000L, SystemClock.uptimeMillis() - started)
        assertEquals(expectedResend > 5_400L, logs.any { "短等本次申请" in it })
        assertTrue(connectivity.activeCallbacks.isEmpty())
        val late = connectivity.addWifi(102, "Car hotspot", trusted = false)
        callbacks.forEach {
            it.onAvailable(late)
            it.onCapabilitiesChanged(late, checkNotNull(manager.getNetworkCapabilities(late)))
        }
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun unavailableDuringReturnGraceEndsTheRequestWithoutResending() {
        val visibility = WifiChoiceVisibility()
        val client = WifiCarPlayConnector(application, choiceReturnedAt = visibility::returnedAt, log = {})
        val started = SystemClock.uptimeMillis()
        lateinit var active: ConnectivityManager.NetworkCallback
        connectivity.onSpecifier = { _, callback -> active = callback }
        val result =
            privateJoin(0, client, picker = visibility::pending) { latch, millis ->
                SystemClock.sleep(millis)
                val now = SystemClock.uptimeMillis()
                when (now - started) {
                    400L -> visibility.visibilityChanged(false, now)
                    4_800L -> visibility.visibilityChanged(true, now)
                    5_200L -> active.onUnavailable()
                }
                latch.count == 0L
            }
        assertEquals(CarWifiLink.JoinResult.Blocked.NOT_ALLOWED, result)
        assertEquals(5_200L, SystemClock.uptimeMillis() - started)
        assertEquals(1, connectivity.activeRequests.size)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun cancelDuringReturnGraceRetiresOnceAndIgnoresLateCallbacks() {
        val visibility = WifiChoiceVisibility()
        val client = WifiCarPlayConnector(application, choiceReturnedAt = visibility::returnedAt, log = {})
        val started = SystemClock.uptimeMillis()
        lateinit var old: ConnectivityManager.NetworkCallback
        connectivity.onSpecifier = { _, callback -> old = callback }
        var cancelled = false
        val result =
            privateJoin(149, client, cancelled = { cancelled }, picker = visibility::pending) { _, millis ->
                SystemClock.sleep(millis)
                val now = SystemClock.uptimeMillis()
                when (now - started) {
                    400L -> visibility.visibilityChanged(false, now)
                    4_800L -> visibility.visibilityChanged(true, now)
                    5_200L -> cancelled = true
                }
                false
            }
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertEquals(5_200L, SystemClock.uptimeMillis() - started)
        assertEquals(1, connectivity.activeRequests.size)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        val late = connectivity.addWifi(102, "Car hotspot", trusted = false, frequency = 5745)
        val replacement = connectivity.addWifi(103, "Replacement", trusted = true)
        assertTrue(client.bindVerifiedNetwork(replacement, "Replacement"))
        old.onAvailable(late)
        old.onCapabilitiesChanged(late, checkNotNull(manager.getNetworkCapabilities(late)))
        old.onUnavailable()
        old.onLost(late)
        assertEquals(replacement, manager.boundNetworkForProcess)
        client.release()
    }

    @Test
    fun privateRequestWorksOnBandRejectingFrameworkWithOtherWifiAndKnownOrMissingChannel() {
        val other = connectivity.addWifi(101, "Office", trusted = true)
        connectivity.active = other
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, log = logs::add)
        lateinit var target: Network
        connectivity.onSpecifier = { specifier, callback ->
            if (specifier.band != ScanResult.UNSPECIFIED) {
                callback.onUnavailable()
            } else {
                target = connectivity.addWifi(101 + connectivity.activeRequests.size, "Car hotspot", trusted = true, frequency = 5765)
                callback.onAvailable(target)
                callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
            }
        }
        for (channel in listOf(153, 0)) {
            val result = privateJoin(channel, client)
            assertTrue(result is CarWifiLink.JoinResult.Joined)
            assertEquals(CarWifiLink.JoinResult.Joined(target), result)
            assertEquals(other, manager.activeNetwork)
            assertEquals(target, manager.boundNetworkForProcess)
            assertFalse(connectivity.activeRequests.last().hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
            client.release()
            assertNull(manager.boundNetworkForProcess)
            assertTrue(connectivity.activeCallbacks.isEmpty())
            connectivity.lose(target)
        }
        assertEquals(2, connectivity.activeRequests.size)
        val successes = logs.filter { "已加入应用专属网络" in it }
        assertEquals(2, successes.size)
        assertTrue(successes.all { "新句柄=true" in it })
        assertTrue(successes.none { "Car hotspot" in it || "Office" in it })
    }

    @Test
    fun previouslyVisibleHandleIsNeverReportedAsNew() {
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, log = logs::add)

        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(0, client))
        assertTrue(logs.single { "已加入应用专属网络" in it }.contains("新句柄=false"))
        client.release()
    }

    @Test
    fun nearbyOnlyCannotBindRedactedIdentityAndOffersLocationRecovery() {
        shadowOf(application).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, log = logs::add)
        val target = connectivity.addWifi(102, WifiManager.UNKNOWN_SSID, trusted = false)
        connectivity.onSpecifier = { _, callback ->
            callback.onAvailable(target)
            callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
        }

        val result = privateJoin(0, client)

        assertEquals(CarWifiLink.JoinResult.Blocked.IDENTITY_UNAVAILABLE, result)
        assertNull(manager.boundNetworkForProcess)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertEquals(1, connectivity.activeRequests.size)
        assertTrue(logs.any { "精确位置" in it })
        val permission = WifiConnectionPermissions.identitySettingsIntent(application)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, permission.action)
        assertEquals(application.packageName, permission.data?.schemeSpecificPart)
        shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(application.getSystemService(LocationManager::class.java)).setLocationEnabled(false)
        assertEquals(Settings.ACTION_LOCATION_SOURCE_SETTINGS, WifiConnectionPermissions.identitySettingsIntent(application).action)
    }

    @Test
    fun incompleteFirstCapabilitiesWaitForTheSameHandlesIdentityBeforeBinding() {
        shadowOf(application.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        val target = connectivity.addWifi(102, WifiManager.UNKNOWN_SSID, trusted = false)
        connectivity.onSpecifier = { _, callback ->
            callback.onAvailable(target)
            callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
            assertNull(manager.boundNetworkForProcess)
            val readable = connectivity.addWifi(102, "Car hotspot", trusted = false)
            callback.onCapabilitiesChanged(readable, checkNotNull(manager.getNetworkCapabilities(readable)))
        }

        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36))
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(target, manager.boundNetworkForProcess)
        connector.release()
    }

    @Test
    fun claimedPrivateHandleSurvivesRedactionButStillRejectsConflictingEvidence() {
        val lost = mutableListOf<String?>()
        connector.onNetworkLost = { _, attempt -> lost += attempt }
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36))
        assertEquals(target, connector.claimNetwork("streaming"))
        val callback = connectivity.activeCallbacks.single()
        val redacted =
            connectivity.addWifi(
                102,
                WifiManager.UNKNOWN_SSID,
                trusted = false,
                frequency = 0,
                security = WifiInfo.SECURITY_TYPE_UNKNOWN,
                bssid = "02:00:00:00:00:00",
            )
        callback.onCapabilitiesChanged(redacted, checkNotNull(manager.getNetworkCapabilities(redacted)))
        assertEquals(target, connector.networkFor("streaming"))
        assertEquals(target, manager.boundNetworkForProcess)
        assertTrue(lost.isEmpty())

        val conflict = connectivity.addWifi(102, WifiManager.UNKNOWN_SSID, trusted = false, frequency = 2412)
        callback.onCapabilitiesChanged(conflict, checkNotNull(manager.getNetworkCapabilities(conflict)))
        callback.onLost(target)
        assertEquals(listOf("streaming"), lost)
        assertNull(manager.boundNetworkForProcess)
        assertTrue(connectivity.activeCallbacks.isEmpty())
    }

    @Test
    fun lateEndpointKeepsItsVerifiedPrivateRequestButChangedTargetMustRevalidate() {
        val target = arrangePrivate()
        val wifi = WifiConfiguration("Car hotspot", syntheticWifiFixture("private"), 36, 2, ReceiverObservation("ORA", 1, 1))
        val joiner = fallbackJoiner(connector, CarWifiInternetPreference.PHONE) {}
        val first = joiner.joinCarWifiSpecifier(wifi, allowExistingSystemWifi = false)
        assertEquals(CarWifiLink.JoinResult.Joined(target), first)
        val owner = connectivity.activeCallbacks.single()
        connectivity.addWifi(102, wifi.ssid, trusted = true, frequency = 0)
        owner.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
        val outcomes = mutableListOf<Boolean>()

        fun handoff(configuration: WifiConfiguration) {
            joiner.dispatchHandoff(
                CarWifiHandoffRequest(
                    sourceLabel = "endpoint",
                    source = CarWifiHandoffSource.ACCESSORY,
                    ssid = configuration.ssid,
                    accessoryWifi = configuration,
                    cachedWifi = null,
                    targetBinding = configuration.observation?.binding,
                    verifiedCurrentNetwork = null,
                    requireCurrentBinding = false,
                    pendingEndpoint = null,
                    targetCurrent = { true },
                    scopeActive = { true },
                    retryCancelled = { configuration != wifi },
                    handoffCancelled = { false },
                    freshInvite = { false },
                    continueWithNetwork = { outcomes += it },
                    releaseHandoff = {},
                    clearCachedCredentials = { error("unexpected clear") },
                    earlyJoin = CompletableFuture.completedFuture(EarlyWifiJoinResult.JOINED),
                ),
            )
        }
        handoff(wifi)
        handoff(wifi.copy(observation = ReceiverObservation("BMW", 1, 1)))
        handoff(wifi.copy(observation = ReceiverObservation("ORA", 1, 2)))
        handoff(wifi.copy(passphrase = syntheticWifiFixture("changed")))
        handoff(wifi.copy(channel = 1))
        assertEquals(listOf(true, false, false, false, false), outcomes)
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(owner, connectivity.activeCallbacks.single())
        assertEquals(target, manager.boundNetworkForProcess)
        connector.release()
    }

    @Test
    fun liveBindingRechecksTheTargetAndSecurityEvenWithReadableFrequencyOrNoChannel() {
        for (channel in listOf(0, 149)) {
            val wifi = WifiConfiguration("Car hotspot", syntheticWifiFixture("private"), channel, 2, ReceiverObservation("BMW", 1, 1))
            val target = arrangePrivate()
            val joiner = fallbackJoiner(connector, CarWifiInternetPreference.PHONE) {}
            val first = joiner.joinCarWifiSpecifier(wifi, allowExistingSystemWifi = false)
            assertEquals(CarWifiLink.JoinResult.Joined(target), first)
            assertTrue(joiner.hasLiveBinding(wifi, "BMW"))
            assertFalse(joiner.hasLiveBinding(wifi, "ORA"))
            assertFalse(joiner.hasLiveBinding(wifi.copy(passphrase = syntheticWifiFixture("changed")), "BMW"))
            connectivity.addWifi(102, wifi.ssid, trusted = true, frequency = 5745, security = WifiInfo.SECURITY_TYPE_OPEN)
            assertFalse(joiner.hasLiveBinding(wifi, "BMW"))
            connectivity.addWifi(102, "Other", trusted = true, frequency = 5745)
            assertFalse(joiner.hasLiveBinding(wifi, "BMW"))
            connectivity.setNetworkCapabilities(target, null)
            assertFalse(joiner.hasLiveBinding(wifi, "BMW"))
            connector.release()
            connectivity.lose(target)
        }
    }

    @Test
    fun verifiedBandSurvivesTemporaryRedactionOnlyOnTheSameLiveRequestAndHandle() {
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        val other = connectivity.addWifi(103, "Other", trusted = true, frequency = 0)
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36))
        val callback = connectivity.activeCallbacks.single()
        connectivity.addWifi(102, "Car hotspot", trusted = false, frequency = 0)
        callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))

        assertTrue(connector.matchesReceiverBand(target, 36))
        assertFalse(connector.matchesReceiverBand(other, 36))
        assertFalse(connector.matchesReceiverBand(target, 1))
        assertEquals(target, connector.currentNetwork)
        connector.release()
        assertFalse(connector.matchesReceiverBand(target, 36))
        assertEquals(CarWifiLink.JoinResult.Blocked.IDENTITY_UNAVAILABLE, privateJoin(36))
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun conflictDuringSuccessLogMustNotReturnJoinedOrLeaveABinding() {
        val inLog = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val client =
            WifiCarPlayConnector(application) { message ->
                if ("已加入应用专属网络" in message) {
                    inLog.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }
            }
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        val joined = CompletableFuture.supplyAsync { privateJoin(36, client) }
        try {
            assertTrue(inLog.await(5, TimeUnit.SECONDS))
            assertEquals(target, manager.boundNetworkForProcess)
            val callback = connectivity.activeCallbacks.single()
            connectivity.addWifi(102, "Car hotspot", trusted = false, frequency = 2412)
            callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
            assertNull(manager.boundNetworkForProcess)
            resume.countDown()
            assertEquals(CarWifiLink.JoinResult.Blocked.IDENTITY_CONFLICT, joined.get(5, TimeUnit.SECONDS))
            assertTrue(connectivity.activeCallbacks.isEmpty())
        } finally {
            resume.countDown()
            client.release()
        }
    }

    @Test
    fun sameWindowConflictMustRevokeMatchBeforeBlockingInLog() {
        val inLog = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val client =
            WifiCarPlayConnector(application) { message ->
                if ("未通过热点身份" in message) {
                    inLog.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }
            }
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        lateinit var rejected: CompletableFuture<Void>
        connectivity.onSpecifier = { _, callback ->
            callback.onAvailable(target)
            callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
            connectivity.addWifi(102, "Car hotspot", trusted = false, frequency = 2412)
            val conflict = checkNotNull(manager.getNetworkCapabilities(target))
            rejected = CompletableFuture.runAsync { callback.onCapabilitiesChanged(target, conflict) }
            assertTrue(inLog.await(5, TimeUnit.SECONDS))
        }

        try {
            assertEquals(CarWifiLink.JoinResult.Blocked.IDENTITY_CONFLICT, privateJoin(36, client))
            assertNull(manager.boundNetworkForProcess)
            assertEquals(1, connectivity.activeRequests.size)
        } finally {
            resume.countDown()
            rejected.get(5, TimeUnit.SECONDS)
            client.release()
        }
    }

    @Implements(NetworkCapabilities::class)
    class PausedCapabilities : ShadowNetworkCapabilities() {
        var onRead: () -> Unit = {}
        var onIdentityRead: () -> Unit = {}

        @Implementation
        fun getTransportInfo(): TransportInfo? {
            onIdentityRead()
            return ReflectionHelpers.getField(realNetworkCapabilities, "mTransportInfo")
        }

        @Implementation
        fun getSignalStrength(): Int {
            onRead()
            return -50
        }
    }

    @Test
    @Config(shadows = [PausedCapabilities::class])
    fun inFlightFirstWindowRejectionCannotPoisonResend() {
        val readingFirst = CountDownLatch(1)
        val resumeFirst = CountDownLatch(1)
        val client = WifiCarPlayConnector(application, log = {})
        val other = connectivity.addWifi(101, "Other", trusted = true)
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        lateinit var rejected: CompletableFuture<Void>
        connectivity.onSpecifier = { _, callback ->
            if (connectivity.activeRequests.size == 1) {
                callback.onAvailable(other)
                val capabilities = checkNotNull(manager.getNetworkCapabilities(other))
                (shadowOf(capabilities) as PausedCapabilities).onRead = {
                    readingFirst.countDown()
                    check(resumeFirst.await(5, TimeUnit.SECONDS))
                }
                rejected = CompletableFuture.runAsync { callback.onCapabilitiesChanged(other, capabilities) }
                assertTrue(readingFirst.await(5, TimeUnit.SECONDS))
            } else {
                resumeFirst.countDown()
                rejected.get(5, TimeUnit.SECONDS)
                callback.onAvailable(target)
                callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
            }
        }

        try {
            assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36, client))
            assertEquals(2, connectivity.activeRequests.size)
            assertEquals(1, connectivity.activeCallbacks.size)
            assertEquals(target, manager.boundNetworkForProcess)
        } finally {
            resumeFirst.countDown()
            client.release()
        }
    }

    private fun fallbackJoiner(
        client: WifiCarPlayConnector,
        preference: CarWifiInternetPreference = CarWifiInternetPreference.CAR,
        verifyLocal: Boolean = false,
        resolvedPreference: CarWifiInternetPreference = preference,
        paused: () -> Unit,
    ) = CarWifiJoiner<Network, Any>(
        link = { client },
        state = CarWifiState(),
        bindingLock = Any(),
        globalCancelled = { false },
        ui =
            object : CarWifiUiPort {
                override fun phase(hint: String?) = Unit

                override fun hint(message: () -> String) = Unit
            },
        text = { resource, _ -> resource.toString() },
        askChoice = { _, _, _, _ -> null },
        captureToken = { null },
        matchesToken = { _, _, _ -> false },
        shellReady = { true },
        shell =
            CarWifiShellPort { _, _ ->
                CarWifiShellResult(
                    0,
                    if (connectivity.activeRequests.isEmpty()) "Wifi is enabled" else "Wifi is connected to \"Car hotspot\"",
                )
            },
        readPreference = { preference },
        effectivePreference = { resolvedPreference },
        bindVerifiedAndRegister = { ssid, network, cancelled, _ ->
            verifyLocal && network != null && !cancelled() && client.bindVerifiedNetwork(network, ssid)
        },
        verifiedNetworkFor = { if (verifyLocal) client.verifiedWifiNetwork(it) else null },
        reannounce = { _, _, _ -> },
        background = { _, work -> work() },
        uptimeMillis = SystemClock::uptimeMillis,
        sleep = { millis ->
            paused()
            SystemClock.sleep(millis)
        },
        openWlanSettings = {},
        copyHotspotPsk = {},
        log = {},
        invitedWifiLabel = "invited",
    )

    @Test
    fun preemptedQuickFallbackCannotBindAfterItsRequestHasEnded() {
        val client = WifiCarPlayConnector(application, log = {})
        val wifi = WifiConfiguration("Car hotspot", syntheticWifiFixture("private"), 36, 2)
        lateinit var pending: ConnectivityManager.NetworkCallback
        lateinit var joiner: CarWifiJoiner<Network, Any>
        joiner =
            fallbackJoiner(client) {
                pending = connectivity.activeCallbacks.single()
                CompletableFuture
                    .runAsync { assertNull(joiner.bindExistingCarWifi(client, "Replacement", verifySsid = false)) }
                    .get(5, TimeUnit.SECONDS)
                val early = connectivity.addWifi(102, wifi.ssid, trusted = true)
                pending.onAvailable(early)
                assertNull(manager.boundNetworkForProcess)
            }
        connectivity.onSpecifier = { _, _ -> }
        val result =
            joiner.joinCarWifiSpecifier(
                wifi,
                awaitLatchFn = { _, millis ->
                    SystemClock.sleep(millis)
                    false
                },
            )
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertEquals(2, connectivity.activeRequests.size)
        val late = connectivity.addWifi(102, wifi.ssid, trusted = true)
        pending.onAvailable(late)
        pending.onCapabilitiesChanged(late, checkNotNull(manager.getNetworkCapabilities(late)))
        assertNull(manager.boundNetworkForProcess)
        assertNull(client.currentNetwork)
        assertTrue(connectivity.activeCallbacks.isEmpty())
    }

    @Test
    fun timedOutFallbackCannotPublishAnotherOwnersNetworkAsItsOwn() {
        val client = WifiCarPlayConnector(application, log = {})
        val waiting = fallbackJoiner(client) {}
        assertNull(waiting.bindExistingCarWifi(client, "Car hotspot"))
        assertTrue(connectivity.activeCallbacks.isEmpty())
        lateinit var replacement: Network
        var replacedOnce = false
        val replaced =
            fallbackJoiner(client) {
                if (!replacedOnce) {
                    replacedOnce = true
                    replacement = connectivity.addWifi(105, "Replacement", trusted = true)
                    assertTrue(client.bindVerifiedNetwork(replacement, "Replacement"))
                }
            }
        assertNull(replaced.bindExistingCarWifi(client, "Car hotspot"))
        assertEquals(replacement, client.currentNetwork)
        assertEquals(replacement, manager.boundNetworkForProcess)
        client.release()
    }

    @Test
    fun privateJoinRejectsWrongSsidBandSecurityOrDeadNetworkBeforeBinding() {
        val other = connectivity.addWifi(101, "Office", trusted = true)
        connectivity.active = other
        val wrongBand = connectivity.addWifi(102, "Car hotspot", trusted = true, frequency = 2412)
        val open = connectivity.addWifi(103, "Car hotspot", trusted = true, security = WifiInfo.SECURITY_TYPE_OPEN)
        val dead = connectivity.addWifi(104, "Car hotspot", trusted = true)
        val redacted = connectivity.addWifi(105, WifiManager.UNKNOWN_SSID, trusted = true)
        val unknownBand = connectivity.addWifi(106, "Car hotspot", trusted = true, frequency = 0)
        val unknownSecurity = connectivity.addWifi(107, "Car hotspot", trusted = true, security = WifiInfo.SECURITY_TYPE_UNKNOWN)
        for (network in listOf(other, wrongBand, open, dead, redacted, unknownBand, unknownSecurity)) {
            connectivity.onSpecifier = { _, callback ->
                val capabilities = checkNotNull(manager.getNetworkCapabilities(network))
                callback.onAvailable(network)
                assertNull(manager.boundNetworkForProcess)
                if (network == dead) connectivity.setNetworkCapabilities(network, null)
                callback.onCapabilitiesChanged(network, capabilities)
            }
            val expected =
                when (network) {
                    dead -> CarWifiLink.JoinResult.Unavailable
                    redacted, unknownBand, unknownSecurity -> CarWifiLink.JoinResult.Blocked.IDENTITY_UNAVAILABLE
                    else -> CarWifiLink.JoinResult.Blocked.IDENTITY_CONFLICT
                }
            assertEquals(expected, privateJoin(36))
            assertNull(manager.boundNetworkForProcess)
            assertNull(connector.currentNetwork)
            assertTrue(connectivity.activeCallbacks.isEmpty())
        }
    }

    @Test
    fun onlyFreshUniqueMatchingAccessPointPinsBssidAndRequiresItOnTheReturnedNetwork() {
        val first = "02:00:00:00:00:11"
        val second = "02:00:00:00:00:22"
        val managerShadow = shadowOf(application.getSystemService(WifiManager::class.java))
        val target = connectivity.addWifi(102, "Car hotspot", trusted = true, bssid = second)

        fun scan(address: String) =
            ScanResult().apply {
                ReflectionHelpers.setField(this, "wifiSsid", WifiSsid.fromBytes("Car hotspot".toByteArray()))
                BSSID = address
                frequency = 5180
                capabilities = "[WPA2-PSK-CCMP][ESS]"
                timestamp = SystemClock.elapsedRealtimeNanos() / 1_000L
            }

        val pinned =
            WifiNetworkSpecifier
                .Builder()
                .setSsid("Car hotspot")
                .setIsHiddenSsid(true)
                .setWpa2Passphrase(syntheticWifiFixture("private"))
                .setBssid(MacAddress.fromString(first))
                .build()
        managerShadow.setScanResults(listOf(scan(first), scan(second).apply { timestamp -= 31_000_000L }))
        assertEquals(CarWifiLink.JoinResult.Blocked.IDENTITY_CONFLICT, privateJoin(36))
        assertEquals(pinned, connectivity.activeRequests.single().networkSpecifier)
        assertNull(manager.boundNetworkForProcess)

        val matching = connectivity.addWifi(102, "Car hotspot", trusted = true, bssid = first)
        assertEquals(CarWifiLink.JoinResult.Joined(matching), privateJoin(36))
        assertEquals(matching, connector.claimNetwork("pinned"))
        val callback = connectivity.activeCallbacks.single()
        val masked = connectivity.addWifi(102, "Car hotspot", trusted = true, bssid = "02:00:00:00:00:00")
        callback.onCapabilitiesChanged(masked, checkNotNull(manager.getNetworkCapabilities(masked)))
        assertEquals(matching, connector.networkFor("pinned"))
        val changed = connectivity.addWifi(102, "Car hotspot", trusted = true, bssid = second)
        callback.onCapabilitiesChanged(changed, checkNotNull(manager.getNetworkCapabilities(changed)))
        assertNull(connector.networkFor("pinned"))
        assertNull(manager.boundNetworkForProcess)

        managerShadow.setScanResults(listOf(scan(first), scan(second)))
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36))
        assertEquals(ScanResult.UNSPECIFIED, (connectivity.activeRequests.last().networkSpecifier as WifiNetworkSpecifier).band)
        connector.release()
    }

    @Test
    fun supersededPrivateRequestCannotUndoANewerVerifiedBinding() {
        val target = connectivity.addWifi(102, "New hotspot", trusted = true)
        connectivity.onSpecifier = { _, _ -> assertTrue(connector.bindVerifiedNetwork(target, "New hotspot")) }

        assertEquals(CarWifiLink.JoinResult.Unavailable, privateJoin(36))
        assertEquals(target, manager.boundNetworkForProcess)
        assertEquals(target, connector.currentNetwork)
        assertTrue(connectivity.activeCallbacks.isEmpty())
    }

    @Test
    fun timeoutRetiresFirstCallbackAndIgnoresItsLateUnavailableDuringResend() {
        val client = WifiCarPlayConnector(application, log = {})
        val target = connectivity.addWifi(102, "Car hotspot", trusted = true)
        lateinit var previous: ConnectivityManager.NetworkCallback
        connectivity.onSpecifier = { _, callback ->
            if (connectivity.activeRequests.size == 1) {
                previous = callback
            } else {
                assertFalse(previous in connectivity.activeCallbacks)
                callback.onAvailable(target)
                callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
                previous.onUnavailable()
                previous.onLost(target)
            }
        }

        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36, client))
        assertEquals(2, connectivity.activeRequests.size)
        assertEquals(1, connectivity.activeCallbacks.size)
        assertEquals(target, manager.boundNetworkForProcess)
        connectivity.activeCallbacks.single().onUnavailable()
        assertNull(client.currentNetwork)
        assertNull(manager.boundNetworkForProcess)
        assertTrue(connectivity.activeCallbacks.isEmpty())
    }

    @Test
    fun pendingPickerExpiresWithoutReopeningIt() {
        val client = WifiCarPlayConnector(application, log = {})
        val started = SystemClock.uptimeMillis()

        assertEquals(CarWifiLink.JoinResult.Blocked.NOT_ALLOWED, privateJoin(0, client, picker = { true }))
        assertEquals(12_000L, SystemClock.uptimeMillis() - started)
        assertEquals(1, connectivity.activeRequests.size)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun unavailableRevokesEarlyAvailableAndCannotRebindOrTriggerAnotherPicker() {
        val target = connectivity.addWifi(102, "Car hotspot", trusted = true)
        val client = WifiCarPlayConnector(application, log = {})
        lateinit var stale: ConnectivityManager.NetworkCallback
        connectivity.onSpecifier = { _, callback ->
            stale = callback
            callback.onAvailable(target)
            callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
            callback.onUnavailable()
        }

        assertEquals(CarWifiLink.JoinResult.Blocked.NOT_ALLOWED, privateJoin(36, client, requireBand = false))
        assertEquals(1, connectivity.activeRequests.size)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        stale.onAvailable(target)
        stale.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
        assertNull(client.currentNetwork)
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun explicitDenialOfKnownChannelRequestIsFinalEvenWhenBandIsOptional() {
        val client = WifiCarPlayConnector(application, log = {})
        connectivity.onSpecifier = { _, callback -> callback.onUnavailable() }

        assertEquals(CarWifiLink.JoinResult.Blocked.NOT_ALLOWED, privateJoin(36, client, requireBand = false))
        assertEquals(1, connectivity.activeRequests.size)
        assertTrue(connectivity.activeCallbacks.isEmpty())
    }

    @Test
    fun cancelledOrLostPrivateJoinNeverPublishesAvailableAsSuccess() {
        val target = connectivity.addWifi(102, "Car hotspot", trusted = true)
        for (lose in listOf(false, true)) {
            var cancelled = false
            val logs = mutableListOf<String>()
            val client = WifiCarPlayConnector(application, log = logs::add)
            connectivity.onSpecifier = { _, callback ->
                callback.onAvailable(target)
                callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
                if (lose) callback.onLost(target) else cancelled = true
            }

            assertEquals(CarWifiLink.JoinResult.Unavailable, privateJoin(0, client, cancelled = { cancelled }))
            assertTrue(logs.none { "已加入应用专属网络" in it })
            assertTrue(connectivity.activeCallbacks.isEmpty())
            assertNull(manager.boundNetworkForProcess)
        }
    }

    @Test
    fun pairingCheckDetectsLostWifiWithoutWaitingForOnLost() {
        val target = connectivity.addWifi(101, "Car hotspot", trusted = true)
        val affected = mutableListOf<String?>()
        connector.onNetworkLost = { _, attemptId -> affected += attemptId }
        assertTrue(connector.bindVerifiedNetwork(target, "Car hotspot"))
        assertEquals(target, connector.claimNetwork("current"))
        assertNull(connector.networkFor("old"))
        assertEquals(target, connector.networkFor("current"))

        connectivity.setNetworkCapabilities(target, null)

        assertNull(connector.networkFor("current"))
        assertNull(manager.boundNetworkForProcess)
        assertTrue(affected.isEmpty())
        connectivity.lose(target)
        assertEquals(listOf("current"), affected)
    }

    @Test
    fun untrustedBoundHotspotIsReadableAndOnlyItsLossUnbindsIt() {
        val other = connectivity.addWifi(101, "System Wi-Fi", trusted = true)
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        connectivity.active = other
        val lost = mutableListOf<String>()
        connector.onNetworkLost = { ssid, _ -> lost += ssid }

        assertTrue(connector.bindVerifiedNetwork(target, "Car hotspot"))
        assertEquals("Car hotspot", connector.currentWifiSsid())
        assertEquals(target, connector.verifiedWifiNetwork("Car hotspot"))
        assertNull(connector.verifiedWifiNetwork("System Wi-Fi"))
        assertEquals(CarWifiLink.SystemWifiState.TARGET, connector.systemActiveWifiState("System Wi-Fi"))

        val requests = connectivity.requests
        assertEquals(5, requests.size)
        assertTrue(requests.dropLast(1).none { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) })
        assertTrue(requests.last().hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
        connectivity.lose(other)
        assertTrue(lost.isEmpty())
        assertEquals(target, manager.boundNetworkForProcess)
        connectivity.lose(target)
        assertEquals(listOf("Car hotspot"), lost)
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun trustedCapabilityDistinguishesSavedWifiFromLocalOnlySuggestionHandle() {
        val saved = connectivity.addWifi(101, "Car hotspot", trusted = true)
        val localOnly = connectivity.addWifi(102, "Car hotspot", trusted = false)

        assertTrue(connector.isTrustedWifiNetwork(saved))
        assertFalse(connector.isTrustedWifiNetwork(localOnly))
    }

    @Test
    fun localOnlySuggestionAllowsUntrustedAndRejectsTrustedNetworkWithSameSsid() {
        val target = connectivity.addWifi(101, "Car hotspot", trusted = false)
        connectivity.addWifi(102, "Car hotspot", trusted = true)

        assertTrue(connector.suggestCarPlayNetwork("Car hotspot", "password", 2, 0, localOnly = true))

        assertFalse(connectivity.requests.single().hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
        assertEquals(target, connector.verifiedWifiNetwork("Car hotspot"))
    }

    @Test
    fun persistentSuggestionRequiresSsidVerificationAccess() {
        shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)

        assertFalse(connector.suggestCarPlayNetwork("Car hotspot", "password", 2, 0, localOnly = true))
        assertTrue(connectivity.requests.isEmpty())
    }

    private val localWifi = WifiConfiguration(syntheticWifiFixture("target").take(12), syntheticWifiFixture("local"), 149, 2)

    @Test
    fun phoneAndResolvedAutoRequireANewMatchingSpecifierHandleAcrossWifiStates() {
        for (preference in listOf(CarWifiInternetPreference.PHONE, CarWifiInternetPreference.AUTO)) {
            for (state in listOf("target", "later", "other")) {
                val client = WifiCarPlayConnector(application, log = {})
                val joiner = fallbackJoiner(client, preference, verifyLocal = true, resolvedPreference = CarWifiInternetPreference.PHONE) {}
                val wifi =
                    if (preference == CarWifiInternetPreference.AUTO) {
                        localWifi.copy(observation = ReceiverObservation("BMW", 1, 1))
                    } else {
                        localWifi
                    }

                fun connectSystem() {
                    connectivity.active = connectivity.addWifi(101, if (state == "other") "Office" else wifi.ssid, trusted = true)
                }
                if (state != "later") connectSystem()
                lateinit var local: Network
                connectivity.onSpecifier = { _, callback -> local = deliverPrivate(callback, 102, wifi.ssid) }
                val started = SystemClock.uptimeMillis()
                val result =
                    joiner.joinCarWifi(wifi, shellReady = true, sleepFn = { millis ->
                        SystemClock.sleep(millis)
                        if (connectivity.active == null) connectSystem()
                    })
                val expectedWait =
                    when {
                        state != "later" -> 0L
                        preference == CarWifiInternetPreference.PHONE -> 3_000L
                        else -> 12_000L
                    }
                assertEquals(expectedWait, SystemClock.uptimeMillis() - started)
                val saved = ShadowNetwork.newInstance(101)
                assertEquals(CarWifiLink.JoinResult.Joined(local), result)
                assertEquals(saved, manager.activeNetwork)
                assertEquals(local, manager.boundNetworkForProcess)
                client.release()
                assertNull(manager.boundNetworkForProcess)
                assertEquals(saved, manager.activeNetwork)
                assertTrue(client.isTrustedWifiNetwork(saved))
                assertEquals(0, connectivity.listenerCount)
                connectivity.lose(local)
                connectivity.lose(saved)
            }
        }
    }

    @Test
    fun privateRequestRejectsANonDefaultSavedHandleAndAnUnmatchedNewHandle() {
        val saved = connectivity.addWifi(101, "Car hotspot", trusted = true)
        connectivity.acceptBind = { error("unverified handle") }
        for (scenario in listOf("saved", "untrusted", "other-request", "internet")) {
            connectivity.onSpecifier = { _, callback ->
                val target = if (scenario == "saved") saved else connectivity.addWifi(102, "Car hotspot", trusted = scenario != "untrusted")
                val capabilities = checkNotNull(manager.getNetworkCapabilities(target))
                if (scenario == "other-request") {
                    shadowOf(capabilities).setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsid("Other").build())
                    assertFalse(connectivity.activeRequests.last().canBeSatisfiedBy(capabilities))
                }
                if (scenario == "internet") shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                callback.onAvailable(target)
                callback.onCapabilitiesChanged(target, capabilities)
            }
            assertEquals(CarWifiLink.JoinResult.Blocked.IDENTITY_CONFLICT, privateJoin(36, localOnly = true))
            assertNull(manager.boundNetworkForProcess)
            assertEquals(0, connectivity.listenerCount)
            assertTrue(connector.isTrustedWifiNetwork(saved))
            if (scenario != "saved") connectivity.lose(ShadowNetwork.newInstance(102))
        }
    }

    @Test
    fun callbackTimingStartedDuringBind() = checkPrivateCallbackOrder(CallbackOrder.DURING_BIND)

    @Test
    fun callbackTimingDuringQueryWithoutLogDelay() = checkPrivateCallbackOrder(CallbackOrder.FAILURE_QUERY)

    @Test
    fun callbackTimingNoFreshEvent() = checkPrivateCallbackOrder(CallbackOrder.NO_UPDATE)

    @Test
    fun callbackTimingStartedAfterBind() = checkPrivateCallbackOrder(CallbackOrder.AFTER_REFUSAL)

    @Test
    fun callbackTimingFreshMatchAfterBlockedUpdate() = checkPrivateCallbackOrder(CallbackOrder.BOTH)

    @Test
    fun callbackTimingBlockedUpdateCannotEraseNewerMatch() = checkPrivateCallbackOrder(CallbackOrder.REENTRANT)

    @Test
    fun callbackTimingFirstWindowCannotConfirmResend() = checkPrivateCallbackOrder(CallbackOrder.PREVIOUS_WINDOW)

    @Test
    fun callbackTimingCancellationAfterFreshMatch() = checkPrivateCallbackOrder(CallbackOrder.CANCEL)

    @Test
    fun callbackTimingLossAfterFreshMatch() = checkPrivateCallbackOrder(CallbackOrder.LOSS)

    private enum class CallbackOrder {
        DURING_BIND,
        FAILURE_QUERY,
        NO_UPDATE,
        AFTER_REFUSAL,
        BOTH,
        REENTRANT,
        PREVIOUS_WINDOW,
        CANCEL,
        LOSS,
    }

    private fun checkPrivateCallbackOrder(order: CallbackOrder) {
        val target = ShadowNetwork.newInstance(102)
        val worker = Executors.newSingleThreadExecutor()
        val entered = CompletableFuture<Thread>()
        val query = CountDownLatch(1)
        val logs = mutableListOf<String>()
        var cancelled = false
        var attempts = 0
        lateinit var listener: ConnectivityManager.NetworkCallback
        lateinit var update: NetworkCapabilities
        var retired: ConnectivityManager.NetworkCallback? = null
        var pending: CompletableFuture<Void>? = null
        val early = order in setOf(CallbackOrder.DURING_BIND, CallbackOrder.FAILURE_QUERY, CallbackOrder.BOTH, CallbackOrder.REENTRANT)
        val fresh = order in setOf(CallbackOrder.AFTER_REFUSAL, CallbackOrder.BOTH, CallbackOrder.REENTRANT)
        val client =
            WifiCarPlayConnector(application) { message ->
                if ("network-bind" in message) logs += message
                if ("result=PROCESS_FALSE" in message) {
                    if (order != CallbackOrder.FAILURE_QUERY) {
                        query.countDown()
                        pending?.get(5, TimeUnit.SECONDS)
                    }
                    retired?.let {
                        it.onAvailable(target)
                        it.onCapabilitiesChanged(target, update)
                        it.onLost(target)
                    }
                    if (order in setOf(CallbackOrder.AFTER_REFUSAL, CallbackOrder.BOTH, CallbackOrder.CANCEL, CallbackOrder.LOSS)) {
                        worker.submit { listener.onCapabilitiesChanged(target, update) }.get(5, TimeUnit.SECONDS)
                        if (order == CallbackOrder.CANCEL) cancelled = true
                        if (order == CallbackOrder.LOSS) listener.onLost(target)
                    }
                }
            }
        connectivity.onSpecifier = specifier@{ _, callback ->
            if (order == CallbackOrder.PREVIOUS_WINDOW && retired == null) {
                retired = callback
                return@specifier
            }
            listener = callback
            worker.submit { deliverPrivate(callback, redactSpecifier = true) }.get(5, TimeUnit.SECONDS)
            val full = checkNotNull(manager.getNetworkCapabilities(target))
            val flags = ReflectionHelpers.getStaticField<Long>(NetworkCapabilities::class.java, "REDACT_FOR_ACCESS_FINE_LOCATION")
            val original = full.transportInfo as WifiInfo
            val hidden = WifiInfo::class.java.getMethod("makeCopy", Long::class.javaPrimitiveType).invoke(original, flags) as WifiInfo
            assertEquals(WifiManager.UNKNOWN_SSID, hidden.ssid)
            val masked = NetworkCapabilities(full)
            shadowOf(masked).setTransportInfo(hidden)
            connectivity.setNetworkCapabilities(target, masked)
            update = NetworkCapabilities(full)
            shadowOf(update).setLinkDownstreamBandwidthKbps(full.linkDownstreamBandwidthKbps + 5000)
            assertFalse(full == update)
        }
        connectivity.acceptBind = {
            attempts++
            if (attempts == 1 && early) {
                val caller = Thread.currentThread()
                connectivity.onActiveQuery = {
                    if (Thread.currentThread() !== caller) {
                        assertTrue(query.await(5, TimeUnit.SECONDS))
                        if (order == CallbackOrder.REENTRANT) {
                            connectivity.onActiveQuery = null
                            listener.onCapabilitiesChanged(target, update)
                        }
                    }
                }
                pending =
                    CompletableFuture.runAsync({
                        entered.complete(Thread.currentThread())
                        listener.onCapabilitiesChanged(target, update)
                    }, worker)
                val callbackThread = entered.get(5, TimeUnit.SECONDS)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (callbackThread.state != Thread.State.BLOCKED || callbackThread.stackTrace.none { it.methodName == "isCurrent" }) {
                    check(System.nanoTime() < deadline)
                    Thread.yield()
                }
                if (order == CallbackOrder.FAILURE_QUERY) {
                    connectivity.capabilityRead = {
                        assertSame(caller, Thread.currentThread())
                        assertTrue(caller.stackTrace.any { it.methodName == "logBindFailure" })
                        connectivity.capabilityRead = null
                        query.countDown()
                        checkNotNull(pending).get(5, TimeUnit.SECONDS)
                    }
                }
            }
            attempts == 2
        }
        try {
            val result = privateJoin(36, client, localOnly = true, cancelled = { cancelled })
            assertEquals(if (fresh) 2 else 1, attempts)
            assertEquals(if (fresh) CarWifiLink.JoinResult.Joined(target) else CarWifiLink.JoinResult.Unavailable, result)
            assertEquals(target.takeIf { fresh }, manager.boundNetworkForProcess)
            assertEquals(target.takeIf { fresh }, client.reusableNetwork)
            assertEquals(fresh, logs.any { "RETRY_BOUND" in it })
            if (order == CallbackOrder.PREVIOUS_WINDOW) assertTrue(logs.any { "path=private_resend result=PROCESS_FALSE" in it })
            if (order == CallbackOrder.FAILURE_QUERY) assertEquals(0L, query.count)
            if (!fresh && !cancelled && order != CallbackOrder.LOSS) {
                assertTrue(logs.any { "RETRY_SKIPPED" in it && "evidence=redacted" in it })
            }
            if (!fresh) assertEquals(0, connectivity.listenerCount)
        } finally {
            query.countDown()
            client.release()
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
        listener.onCapabilitiesChanged(target, update)
        assertNull(manager.boundNetworkForProcess)
        assertNull(client.reusableNetwork)
        assertEquals(0, connectivity.listenerCount)
    }

    @Test
    fun privateRetryWithRedactedQueryRequiresACompleteMatchAfterRefusal() {
        for (evidence in listOf("fresh", "none", "in-call", "band", "revoked", "mismatch")) {
            val logs = mutableListOf<String>()
            lateinit var callback: ConnectivityManager.NetworkCallback
            lateinit var full: NetworkCapabilities
            val target = ShadowNetwork.newInstance(102)
            connectivity.onSpecifier = { _, listener ->
                callback = listener
                deliverPrivate(listener)
                full = checkNotNull(manager.getNetworkCapabilities(target))
                connectivity.addWifi(102, WifiManager.UNKNOWN_SSID, trusted = true, frequency = if (evidence == "band") 0 else 5180)
            }
            val client =
                WifiCarPlayConnector(application) { message ->
                    logs += message
                    if ("result=PROCESS_FALSE" in message && evidence != "none" && evidence != "in-call") {
                        callback.onCapabilitiesChanged(target, full)
                        if (evidence == "revoked") shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                        if (evidence == "mismatch") connectivity.addWifi(102, "Other", trusted = true)
                    }
                }
            var attempts = 0
            connectivity.acceptBind = {
                if (evidence == "in-call") callback.onCapabilitiesChanged(target, full)
                ++attempts == 2
            }
            val result = privateJoin(36, client, localOnly = true)
            val success = evidence == "fresh"
            assertEquals(evidence, if (success) CarWifiLink.JoinResult.Joined(target) else CarWifiLink.JoinResult.Unavailable, result)
            assertEquals(evidence, if (success) 2 else 1, attempts)
            assertEquals(success, logs.any { "RETRY_BOUND" in it })
            assertEquals(evidence == "none" || evidence == "in-call", logs.any { "evidence=redacted" in it })
            client.release()
            assertNull(manager.boundNetworkForProcess)
            assertEquals(0, connectivity.listenerCount)
            shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
            connectivity.lose(target)
        }
    }

    @Test
    fun reconnectAfterClaimAndLossRevalidatesThePrivateHandleOnResend() {
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, log = logs::add)
        val joiner = fallbackJoiner(client, CarWifiInternetPreference.PHONE, verifyLocal = true) {}
        val other = connectivity.addWifi(100, "Office", trusted = true)
        connectivity.active = other
        lateinit var first: Network
        lateinit var old: ConnectivityManager.NetworkCallback
        connectivity.onSpecifier = { _, callback ->
            old = callback
            first = deliverPrivate(callback, 101, localWifi.ssid)
        }
        val initial = joiner.joinCarWifi(localWifi, shellReady = false)
        assertEquals(CarWifiLink.JoinResult.Joined(first), initial)
        assertEquals(first, client.claimNetwork("stream"))
        connectivity.lose(first)
        client.release()
        connectivity.lose(other)
        assertNull(manager.boundNetworkForProcess)

        var windows = 0
        lateinit var saved: Network
        lateinit var local: Network
        lateinit var silent: ConnectivityManager.NetworkCallback
        connectivity.onSpecifier = { _, callback ->
            if (++windows == 1) {
                silent = callback
            } else {
                local = deliverPrivate(callback, 103, localWifi.ssid)
            }
        }
        val attempts = mutableListOf<Network>()
        connectivity.acceptBind = { attempts.add(it) && attempts.size > 1 }
        val start = SystemClock.uptimeMillis()
        val joined =
            joiner.joinCarWifi(
                localWifi,
                shellReady = false,
                sleepFn = { millis ->
                    SystemClock.sleep(millis)
                    if (SystemClock.uptimeMillis() - start == 3_000L) {
                        saved = connectivity.addWifi(102, localWifi.ssid, trusted = true)
                        connectivity.active = saved
                    }
                },
                awaitLatchFn = { latch, millis ->
                    if (latch.count != 0L) SystemClock.sleep(millis)
                    latch.count == 0L
                },
            )
        assertEquals(2, windows)
        assertEquals(CarWifiLink.JoinResult.Joined(local), joined)
        assertEquals(listOf(local, local), attempts)
        assertTrue(logs.any { "path=private_resend result=PROCESS_FALSE owner=current candidate=wifi" in it })
        assertTrue(logs.any { "path=private_resend result=RETRY_BOUND" in it })
        assertEquals(local, client.claimNetwork("reconnect"))
        old.onLost(first)
        silent.onLost(local)
        silent.onUnavailable()
        assertEquals(local, client.networkFor("reconnect"))
        assertEquals(local, manager.boundNetworkForProcess)
        assertEquals(saved, manager.activeNetwork)
        assertEquals(1, connectivity.listenerCount)
        client.release()
        assertEquals(0, connectivity.listenerCount)
        assertNull(manager.boundNetworkForProcess)
        assertEquals(saved, manager.activeNetwork)
    }

    @Test
    fun verifiedSuggestionRechecksTheSameLocalTargetAfterOneRejectedProcessBind() {
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, log = logs::add)
        val joiner =
            fallbackJoiner(
                client,
                CarWifiInternetPreference.AUTO,
                verifyLocal = true,
                resolvedPreference = CarWifiInternetPreference.PHONE,
            ) {}
        val wifi = localWifi.copy(observation = ReceiverObservation("ORA", 1, 1))
        val attempts = mutableListOf<Network>()
        connectivity.acceptBind = { attempts.add(it) && attempts.size > 1 }
        lateinit var candidate: Network
        lateinit var saved: Network
        val result =
            joiner.joinCarWifi(wifi, shellReady = true, sleepFn = { millis ->
                SystemClock.sleep(millis)
                if (connectivity.active == null) {
                    saved = connectivity.addWifi(102, localWifi.ssid, trusted = true)
                    connectivity.active = saved
                    candidate = connectivity.addWifi(103, localWifi.ssid, trusted = false)
                    connectivity.activeCallbacks.single().onCapabilitiesChanged(
                        candidate,
                        checkNotNull(manager.getNetworkCapabilities(candidate)),
                    )
                }
            })
        assertEquals(CarWifiLink.JoinResult.Joined(candidate), result)
        assertEquals(listOf(candidate, candidate), attempts)
        assertTrue(logs.any { "path=verified result=PROCESS_FALSE owner=current candidate=wifi" in it })
        assertTrue(logs.any { "path=verified result=RETRY_BOUND" in it })
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(candidate, manager.boundNetworkForProcess)
        assertEquals(saved, manager.activeNetwork)
        client.release()
        assertNull(manager.boundNetworkForProcess)
        assertEquals(0, connectivity.listenerCount)
    }

    @Test
    fun verifiedLossDuringListenerRegistrationCannotPublishSuccess() {
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, log = logs::add)
        val target = connectivity.addWifi(102, localWifi.ssid, trusted = false)
        connectivity.onPassiveRegistration = { connectivity.lose(target) }
        assertFalse(client.bindVerifiedNetwork(target, localWifi.ssid))
        assertTrue(logs.any { "path=verified result=CANDIDATE_LOST" in it })
        assertNull(client.currentNetwork)
        assertNull(manager.boundNetworkForProcess)
        assertEquals(0, connectivity.listenerCount)
    }

    @Test
    fun sameVerifiedHandleRequiresAnActualProcessBinding() {
        val target = connectivity.addWifi(102, localWifi.ssid, trusted = false)
        assertTrue(connector.bindVerifiedNetwork(target, localWifi.ssid))
        assertTrue(manager.bindProcessToNetwork(null))
        assertTrue(connector.bindVerifiedNetwork(target, localWifi.ssid))
        assertEquals(target, manager.boundNetworkForProcess)
        val replacement = connectivity.addWifi(103, "Replacement", trusted = true)
        assertTrue(manager.bindProcessToNetwork(replacement))
        assertNull(connector.currentNetwork)
        connector.release()
        assertEquals(replacement, manager.boundNetworkForProcess)
        assertTrue(manager.bindProcessToNetwork(null))
    }

    @Test
    fun previouslyVerifiedRequestCannotRetireANewerListenerOrKeepAlive() {
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, log = logs::add)
        val target = connectivity.addWifi(101, localWifi.ssid, trusted = false)
        val replacement = connectivity.addWifi(102, "Replacement", trusted = true)
        lateinit var old: AutoCloseable
        val bound =
            client.bindVerifiedNetwork(target, localWifi.ssid, false) { cleanup ->
                old = cleanup
                assertTrue(client.bindVerifiedNetwork(replacement, "Replacement", true))
            }
        old.close()
        assertFalse(bound)
        assertTrue(logs.any { "path=verified result=REQUEST_CHANGED owner=replaced" in it })
        assertEquals(replacement, client.currentNetwork)
        assertEquals(replacement, manager.boundNetworkForProcess)
        assertEquals(2, connectivity.listenerCount)
        client.release()
        assertEquals(0, connectivity.listenerCount)
    }

    @Test
    fun phoneJoinCannotBindAHandleThatBecameTheTrustedSystemWifiAfterItsCallback() {
        val saved = connectivity.addWifi(101, localWifi.ssid, trusted = true)
        connectivity.active = saved
        val joiner =
            fallbackJoiner(
                connector,
                CarWifiInternetPreference.AUTO,
                verifyLocal = true,
                resolvedPreference = CarWifiInternetPreference.PHONE,
            ) {}
        connectivity.acceptBind = { error("A system hotspot must not reach the process binder") }
        connectivity.onSpecifier = { _, callback ->
            connectivity.active = deliverPrivate(callback, 102, localWifi.ssid)
        }
        val result = joiner.joinCarWifi(localWifi, shellReady = true)
        assertEquals(CarWifiLink.JoinResult.Blocked.IDENTITY_CONFLICT, result)
        assertNull(manager.boundNetworkForProcess)
        assertEquals(0, connectivity.listenerCount)
        assertTrue(saved in manager.allNetworks)
    }

    @Test
    fun rejectedPrivateBindIsBoundedAndNeverRetriesAfterLossCancellationOrIdentityChange() {
        val saved = connectivity.addWifi(101, localWifi.ssid, trusted = true)
        connectivity.active = saved
        for (failure in listOf("denied", "exception", "cancelled", "expired", "lost", "ssid", "trusted", "band", "security")) {
            val logs = mutableListOf<String>()
            val client = WifiCarPlayConnector(application, log = logs::add)
            val joiner = fallbackJoiner(client, CarWifiInternetPreference.PHONE, verifyLocal = true) {}
            var cancelled = false
            var attempts = 0
            lateinit var target: Network
            connectivity.onSpecifier = { _, callback ->
                target = deliverPrivate(callback, 102, localWifi.ssid)
                if (failure == "expired") connectivity.setNetworkCapabilities(target, null)
                if (failure == "lost") callback.onLost(target)
            }
            connectivity.acceptBind = { candidate ->
                assertEquals(target, candidate)
                attempts++
                when (failure) {
                    "exception" -> throw SecurityException("private detail ${localWifi.ssid}")
                    "cancelled" -> cancelled = true
                    "ssid" -> connectivity.addWifi(102, "Other", trusted = true)
                    "trusted" -> connectivity.addWifi(102, localWifi.ssid, trusted = false)
                    "band" -> connectivity.addWifi(102, localWifi.ssid, trusted = true, frequency = 2412)
                    "security" -> connectivity.addWifi(102, localWifi.ssid, trusted = true, security = WifiInfo.SECURITY_TYPE_OPEN)
                }
                false
            }
            val issued = connectivity.activeRequests.size
            val result = joiner.joinCarWifi(localWifi, shellReady = false, isCancelled = { cancelled })
            assertEquals(failure, CarWifiLink.JoinResult.Unavailable, result)
            val expected =
                when (failure) {
                    "denied" -> 2
                    "expired", "lost" -> 0
                    else -> 1
                }
            assertEquals(failure, expected, attempts)
            assertEquals(failure, issued + 1, connectivity.activeRequests.size)
            val reason =
                when (failure) {
                    "expired" -> "CANDIDATE_UNAVAILABLE"
                    "lost" -> "CANDIDATE_LOST"
                    "exception" -> "PROCESS_EXCEPTION"
                    else -> "PROCESS_FALSE"
                }
            val diagnostics = logs.filter { "network-bind" in it }
            assertTrue(failure, diagnostics.any { "path=private_first result=$reason" in it })
            assertTrue(diagnostics.none { localWifi.ssid in it || "private detail" in it || "102" in it || "02:00" in it })
            assertNull(client.currentNetwork)
            assertNull(manager.boundNetworkForProcess)
            assertEquals(saved, manager.activeNetwork)
            assertEquals(0, connectivity.listenerCount)
            connectivity.lose(target)
        }
    }

    private enum class RetryWindow { REJECTED, BEFORE_CALL, IN_CALL, BEFORE_PUBLICATION }

    private val retryChanges =
        listOf("TRUSTED", "INTERNET", "ACTIVE", "CANDIDATE_UNAVAILABLE", "IDENTITY_CHANGED", "ACCESS_REVOKED", "CANCELLED")

    private fun assertPrivateBindingRejected(
        window: RetryWindow,
        reason: String,
        retry: Boolean = true,
    ) {
        val logs = mutableListOf<String>()
        val target = arrangePrivate()
        var cancelled = false
        var attempts = 0
        var changed = false
        lateinit var client: WifiCarPlayConnector

        fun change(at: RetryWindow) {
            if (changed || window != at) return
            changed = true
            when (reason) {
                "TRUSTED" -> connectivity.addWifi(102, "Car hotspot", trusted = false)
                "ACCESS_REVOKED" -> shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                "INTERNET" -> {
                    val live = checkNotNull(manager.getNetworkCapabilities(target))
                    shadowOf(live).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
                "ACTIVE" -> connectivity.active = target
                "ROUTE_UNAVAILABLE" -> connectivity.failActiveQuery = true
                "CANDIDATE_UNAVAILABLE" -> connectivity.setNetworkCapabilities(target, null)
                "IDENTITY_CHANGED" -> connectivity.addWifi(102, "Other", trusted = true)
                "CANCELLED" -> cancelled = true
                "LOST" -> connectivity.activeCallbacks.single().onLost(target)
                "REQUEST_CHANGED" -> {
                    connectivity.acceptBind = { true }
                    assertTrue(client.bindVerifiedNetwork(target, "Replacement"))
                    assertEquals(target, client.claimNetwork("new"))
                }
                else -> error(reason)
            }
        }

        client =
            WifiCarPlayConnector(application) { message ->
                logs += message
                if ("result=PROCESS_FALSE" in message) change(RetryWindow.REJECTED)
                if ("已加入应用专属网络" in message) change(RetryWindow.BEFORE_PUBLICATION)
            }
        connectivity.acceptBind = {
            attempts++
            val accept = !retry || attempts == 2
            if (accept) change(RetryWindow.IN_CALL)
            accept
        }
        connectivity.onActiveQuery = { if (attempts == 1) change(RetryWindow.BEFORE_CALL) }
        val result = privateJoin(36, client, localOnly = true, cancelled = { cancelled })
        val context = "$window $reason retry=$retry"
        assertTrue(context, changed)
        assertEquals(context, CarWifiLink.JoinResult.Unavailable, result)
        val skipped = window == RetryWindow.REJECTED || window == RetryWindow.BEFORE_CALL
        assertEquals(context, if (skipped || !retry) 1 else 2, attempts)
        val diagnostics = logs.filter { "network-bind" in it }
        assertFalse(context, diagnostics.any { "RETRY_BOUND" in it })
        if (retry) {
            val expected = if (skipped) "RETRY_SKIPPED" else "RETRY_INVALIDATED"
            val block = if (reason == "LOST") "REQUEST_CHANGED" else reason
            assertTrue("$context $diagnostics", "WiFi: network-bind path=private_first result=$expected reason=$block" in diagnostics)
        } else {
            assertFalse(context, diagnostics.any { "RETRY_" in it })
            if (window == RetryWindow.IN_CALL) assertFalse(context, logs.any { "已加入应用专属网络" in it })
        }
        if (reason == "LOST") assertTrue(diagnostics.any { "result=CANDIDATE_LOST" in it })
        assertTrue(context, diagnostics.none { "Car hotspot" in it || "Other" in it || "102" in it || "02:00" in it })
        if (reason == "REQUEST_CHANGED") {
            assertEquals(target, client.networkFor("new"))
            assertEquals(target, manager.boundNetworkForProcess)
        } else {
            assertNull(context, client.currentNetwork)
            assertNull(context, manager.boundNetworkForProcess)
        }
        client.release()
        shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        connectivity.failActiveQuery = false
        connectivity.onActiveQuery = null
        assertEquals(0, connectivity.listenerCount)
        assertNull(manager.boundNetworkForProcess)
        connectivity.lose(target)
    }

    @Test
    fun privateFirstBindRejectsChangesDuringTheOnlySystemCall() {
        for (reason in retryChanges + listOf("ROUTE_UNAVAILABLE", "LOST", "REQUEST_CHANGED")) {
            assertPrivateBindingRejected(RetryWindow.IN_CALL, reason, retry = false)
        }
    }

    @Test
    fun privateFirstBindRechecksEligibilityAtPublication() {
        for (reason in retryChanges + listOf("ROUTE_UNAVAILABLE", "REQUEST_CHANGED")) {
            assertPrivateBindingRejected(RetryWindow.BEFORE_PUBLICATION, reason, retry = false)
        }
    }

    @Test
    fun privateFirstBindWorksWithoutRetriesAndDoesNotExposeTheProvisionalHandle() {
        val target = arrangePrivate()
        var attempts = 0
        connectivity.acceptBind = { ++attempts == 1 }
        lateinit var client: WifiCarPlayConnector
        var provisional = false
        client =
            WifiCarPlayConnector(application, automaticRetries = { false }) { message ->
                if ("已加入应用专属网络" in message) {
                    provisional = true
                    assertEquals(target, manager.boundNetworkForProcess)
                    assertNull(client.reusableNetwork)
                    assertNull(client.claimNetwork("early"))
                }
            }
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36, client, localOnly = true))
        assertTrue(provisional)
        assertEquals(1, attempts)
        assertEquals(target, client.claimNetwork("accepted"))
        client.release()
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun privateFirstBindLeavesAnIndependentProcessRouteOnInvalidation() {
        val target = ShadowNetwork.newInstance(102)
        connectivity.onSpecifier = { _, callback ->
            deliverPrivate(callback)
            assertTrue(manager.bindProcessToNetwork(target))
            connectivity.acceptBind = {
                connectivity.active = target
                true
            }
        }
        assertEquals(CarWifiLink.JoinResult.Unavailable, privateJoin(36, localOnly = true))
        assertNull(connector.currentNetwork)
        connector.release()
        assertEquals(target, manager.boundNetworkForProcess)
        assertTrue(manager.bindProcessToNetwork(null))
    }

    @Test
    fun privateFirstBindRetriesARefusedReleaseOnlyOnTheNextCleanup() {
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, log = logs::add)
        val target = arrangePrivate()
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36, client, localOnly = true))
        val retired = connectivity.activeCallbacks.single()
        connectivity.refuseUnbind = true
        client.release()
        assertEquals(listOf("WiFi: network-unbind result=failed"), logs.filter { "network-unbind" in it })
        assertEquals(target, manager.boundNetworkForProcess)
        assertNull(client.currentNetwork)
        assertNull(client.claimNetwork("late"))
        assertEquals(0, connectivity.listenerCount)
        connectivity.refuseUnbind = false
        client.release()
        assertNull(manager.boundNetworkForProcess)
        connectivity.lose(target)
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36, client, localOnly = true))
        retired.onLost(target)
        assertEquals(target, client.claimNetwork("next"))
        assertEquals(target, manager.boundNetworkForProcess)
        client.release()
        client.release()
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun privateFirstBindKeepsTheVerifiedCallbackWhenOnlyTheLiveBandIsMasked() {
        val target = arrangePrivate()
        connectivity.acceptBind = {
            connectivity.addWifi(102, "Car hotspot", trusted = true, frequency = 0)
            true
        }
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36, localOnly = true))
        assertTrue(connector.matchesReceiverBand(target, 36))
        assertEquals(target, connector.claimNetwork("stream"))
        connector.release()
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun privateFirstBindAllowsExplicitSystemWifiAndTheExistingClaim() {
        val target = connectivity.addWifi(102, "Car hotspot", trusted = true)
        connectivity.active = target
        shadowOf(checkNotNull(manager.getNetworkCapabilities(target))).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36, localOnly = false))
        assertEquals(target, connector.claimNetwork("system"))
        connectivity.acceptBind = { error("Reusing the same live binding must not call the process binder") }
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36, localOnly = false))
        assertEquals(target, connector.networkFor("system"))
        connector.release()
        assertNull(manager.boundNetworkForProcess)
        assertEquals(target, manager.activeNetwork)
    }

    @Test
    fun privateRetryRechecksEligibilityAtTheActualProcessCall() {
        for (reason in retryChanges + "REQUEST_CHANGED") {
            assertPrivateBindingRejected(RetryWindow.BEFORE_CALL, reason)
        }
    }

    @Test
    fun privateRetryCannotPublishIfTheHandleChangesDuringTheProcessCall() {
        for (reason in retryChanges + listOf("LOST", "REQUEST_CHANGED")) {
            assertPrivateBindingRejected(RetryWindow.IN_CALL, reason)
        }
    }

    @Test
    fun privateRetryCannotPublishAfterLosingEligibilityOrOwnershipInTheSuccessLog() {
        for (reason in retryChanges + "REQUEST_CHANGED") {
            assertPrivateBindingRejected(RetryWindow.BEFORE_PUBLICATION, reason)
        }
    }

    @Test
    fun privateRetrySkippedReasonsAreFixedAndRedacted() {
        for (reason in retryChanges + listOf("REQUEST_CHANGED", "ROUTE_UNAVAILABLE")) {
            assertPrivateBindingRejected(RetryWindow.REJECTED, reason)
        }
    }

    @Test
    fun privateRetryStaysProvisionalUntilTheLastEligibilityCheck() {
        val target = arrangePrivate()
        var attempts = 0
        connectivity.acceptBind = { ++attempts == 2 }
        lateinit var client: WifiCarPlayConnector
        val events = mutableListOf<String>()
        client =
            WifiCarPlayConnector(application) { message ->
                if ("已加入应用专属网络" in message) {
                    events += "provisional"
                    assertEquals(target, manager.boundNetworkForProcess)
                    assertNull(client.reusableNetwork)
                    assertNull(client.claimNetwork("premature"))
                }
                if ("RETRY_BOUND" in message) {
                    events += "published"
                    assertEquals(target, client.reusableNetwork)
                }
            }
        assertEquals(CarWifiLink.JoinResult.Joined(target), privateJoin(36, client, localOnly = true))
        assertEquals(listOf("provisional", "published"), events)
        assertEquals(target, client.claimNetwork("accepted"))
        client.release()
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun processFalseDoesNotRetryWhenDisabledOrWithoutALocalRequest() {
        val logs = mutableListOf<String>()
        val client = WifiCarPlayConnector(application, automaticRetries = { false }, log = logs::add)
        val target = arrangePrivate()
        var calls = 0
        connectivity.acceptBind = {
            calls++
            false
        }
        assertEquals(CarWifiLink.JoinResult.Unavailable, privateJoin(36, client, localOnly = true))
        assertFalse(client.bindVerifiedNetwork(target, "Car hotspot"))
        assertEquals(2, calls)
        assertEquals(
            listOf(
                "WiFi: network-bind path=private_first result=RETRY_SKIPPED reason=DISABLED",
                "WiFi: network-bind path=verified result=RETRY_SKIPPED reason=NOT_LOCAL",
            ),
            logs.filter { "RETRY_SKIPPED" in it },
        )
        assertEquals(0, connectivity.listenerCount)
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun releasedJoinDoesNotReopenAPickerDuringSettle() {
        val client = WifiCarPlayConnector(application, log = {})
        connectivity.onSpecifier = { _, _ -> }
        val result =
            privateJoin(36, client, await = { _, millis ->
                SystemClock.sleep(millis)
                if (connectivity.activeCallbacks.isEmpty()) client.release()
                false
            })
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(0, connectivity.listenerCount)
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun replacementDuringResendSettleCannotBeRetiredByTheOldWindow() {
        val client = WifiCarPlayConnector(application, log = {})
        val replacement = connectivity.addWifi(102, "New hotspot", trusted = false)
        connectivity.onSpecifier = { _, _ -> }
        var replaced = false
        val result =
            privateJoin(36, client, await = { _, millis ->
                SystemClock.sleep(millis)
                if (!replaced && connectivity.activeCallbacks.isEmpty()) {
                    replaced = true
                    assertTrue(client.bindVerifiedNetwork(replacement, "New hotspot"))
                }
                false
            })
        assertTrue(replaced)
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(replacement, manager.boundNetworkForProcess)
        assertEquals(replacement, client.currentNetwork)
        client.release()
    }

    @Test
    fun expiredSuggestionDoesNotReleaseAnIndependentBinding() {
        val joiner = fallbackJoiner(connector, CarWifiInternetPreference.PHONE, verifyLocal = true) {}
        val replacement = connectivity.addWifi(102, "New hotspot", trusted = false)
        val result =
            joiner.joinCarWifi(localWifi, shellReady = false, sleepFn = { millis ->
                SystemClock.sleep(millis)
                if (connector.currentNetwork == null) assertTrue(connector.bindVerifiedNetwork(replacement, "New hotspot"))
            })
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertEquals(replacement, connector.currentNetwork)
        assertEquals(replacement, manager.boundNetworkForProcess)
        assertEquals(1, connectivity.listenerCount)
        connector.release()
    }

    private fun startLocalSuggestion(wifi: WifiConfiguration = localWifi): CarWifiLink.SuggestionOwner {
        val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
        return owner
    }

    private fun joinDuringSecondProbe(
        wifi: WifiConfiguration = localWifi,
        activeOther: Boolean = true,
        cancelled: () -> Boolean = { false },
        duringProbe: (ConnectivityManager.NetworkCallback) -> Unit,
    ): CarWifiLink.JoinResult<Network> {
        val joiner = fallbackJoiner(connector, CarWifiInternetPreference.PHONE, verifyLocal = true) {}
        val start = SystemClock.uptimeMillis()
        lateinit var other: Network
        var injected = false
        connectivity.onSpecifier = { _, callback -> callback.onUnavailable() }
        connectivity.onPassiveRegistration = { request ->
            if (connectivity.registeredPassiveCallbacks.size == 3) {
                assertEquals(3_025L, SystemClock.uptimeMillis() - start)
                assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
                if (!activeOther) assertNull(manager.activeNetwork)
                connectivity.lose(other)
                SystemClock.sleep(285L)
                duringProbe(connectivity.activeCallbacks.single())
                injected = true
                SystemClock.sleep(723L)
            }
        }
        val result =
            joiner.joinCarWifi(wifi, shellReady = false, isCancelled = cancelled, sleepFn = { millis ->
                SystemClock.sleep(millis)
                if (SystemClock.uptimeMillis() - start == 3_000L) {
                    other = connectivity.addWifi(101, syntheticWifiFixture("other").take(12), trusted = true)
                    if (activeOther) connectivity.active = other
                    SystemClock.sleep(25L)
                }
            })
        assertTrue(injected)
        assertEquals(4_033L, SystemClock.uptimeMillis() - start)
        return result
    }

    @Test
    fun discoveryProbeAcceptsOnlyANewActiveHandleForTheSameVerifiedAccessPoint() {
        shadowOf(application.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        val original = connectivity.addWifi(100, localWifi.ssid, trusted = true)
        connectivity.active = original
        assertTrue(connector.bindVerifiedNetwork(original, localWifi.ssid))
        assertEquals(original, connector.claimNetwork("lost"))
        assertNull(connector.discoveryReplacementProbe("other", localWifi.ssid, 2, 149))
        assertNull(connector.discoveryReplacementProbe("lost", localWifi.ssid, 2, 0))
        val replacement = checkNotNull(connector.discoveryReplacementProbe("lost", localWifi.ssid, 2, 149))
        val probe = { replacement(500L) }
        assertNull(probe())
        connectivity.lose(original)
        assertNull(probe())
        connectivity.active = connectivity.addWifi(100, localWifi.ssid, trusted = true)
        assertNull(probe())
        connectivity.active = connectivity.addWifi(101, localWifi.ssid, trusted = true, bssid = "02:00:00:00:00:22")
        assertNull(probe())
        connectivity.active = connectivity.addWifi(102, localWifi.ssid, trusted = true, frequency = 2412)
        assertNull(probe())
        connectivity.active = connectivity.addWifi(103, localWifi.ssid, trusted = true, security = WifiInfo.SECURITY_TYPE_OPEN)
        assertNull(probe())
        connectivity.active = connectivity.addWifi(104, localWifi.ssid, trusted = false)
        assertNull(probe())
        connectivity.active = connectivity.addWifi(105, "Other", trusted = true)
        assertNull(probe())
        val verified = connectivity.addWifi(106, localWifi.ssid, trusted = true)
        connectivity.active = verified
        val confirmation = checkNotNull(probe())
        assertEquals(verified, confirmation.network)
        assertTrue(confirmation.isValid(connector))
        assertNull(connector.networkFor("lost"))
        assertNull(manager.boundNetworkForProcess)
        connectivity.addWifi(106, localWifi.ssid, trusted = true, bssid = "02:00:00:00:00:44")
        assertFalse(confirmation.bind({ false }, {}) { error("Different access point must not bind") })
        connectivity.lose(verified)
        assertFalse(confirmation.isValid(connector))
    }

    @Test
    fun preconnectedPhoneJoinBindsTheNewPrivateHandleAndLeavesTheSavedWifiAlone() {
        val saved = connectivity.addWifi(100, localWifi.ssid, trusted = true)
        connectivity.active = saved
        val joiner = fallbackJoiner(connector, CarWifiInternetPreference.PHONE, verifyLocal = true) {}
        lateinit var local: Network
        connectivity.onSpecifier = { _, callback ->
            local = deliverPrivate(callback, 101, localWifi.ssid)
        }
        val result = joiner.joinCarWifi(localWifi, shellReady = false, sleepFn = { error("Unexpected suggestion wait") })
        assertEquals(CarWifiLink.JoinResult.Joined(local), result)
        assertEquals(saved, manager.activeNetwork)
        assertEquals(local, connector.currentNetwork)
        assertEquals(local, manager.boundNetworkForProcess)
        assertEquals(1, connectivity.activeRequests.size)
    }

    @Test
    fun preconnectedPhoneJoinCannotAdoptSavedWifiReturnedByThePicker() {
        val saved = connectivity.addWifi(100, localWifi.ssid, trusted = true)
        connectivity.active = saved
        val joiner = fallbackJoiner(connector, CarWifiInternetPreference.PHONE, verifyLocal = true) {}
        connectivity.onSpecifier = { _, callback ->
            callback.onAvailable(saved)
            callback.onCapabilitiesChanged(saved, checkNotNull(manager.getNetworkCapabilities(saved)))
        }

        val result = joiner.joinCarWifi(localWifi, shellReady = false, sleepFn = { SystemClock.sleep(it) })

        assertEquals(CarWifiLink.JoinResult.Blocked.IDENTITY_CONFLICT, result)
        assertEquals(saved, manager.activeNetwork)
        assertNull(manager.boundNetworkForProcess)
        assertNull(connector.currentNetwork)
        assertTrue(connectivity.activeCallbacks.isEmpty())
    }

    @Test
    fun phoneSuggestionDuringSecondTrustedProbeKeepsTheMatchingLocalRequest() {
        lateinit var owner: ConnectivityManager.NetworkCallback
        lateinit var target: Network
        val result =
            joinDuringSecondProbe(activeOther = false) { callback ->
                owner = callback
                target = connectivity.addWifi(102, localWifi.ssid, trusted = false, frequency = 5745)
                callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
                assertEquals(target, connector.currentWifiNetwork())
            }

        assertEquals(1, connectivity.activeRequests.size)
        assertTrue(owner in connectivity.activeCallbacks)
        assertEquals(CarWifiLink.JoinResult.Joined(target), result)
        assertEquals(target, manager.boundNetworkForProcess)
        assertEquals(4, connectivity.registeredPassiveCallbacks.size)
    }

    @Test
    fun phoneSuggestionAcceptsTheSameOwnersTargetDuringTheFinalOtherWifiCheck() {
        verifyFinalSuggestionCallback(CarWifiInternetPreference.PHONE)
    }

    @Test
    fun autoResolvedToPhoneAlsoAcceptsTheSameOwnersTargetAtTimeout() {
        verifyFinalSuggestionCallback(CarWifiInternetPreference.AUTO)
    }

    private fun verifyFinalSuggestionCallback(preference: CarWifiInternetPreference) {
        val wifi = localWifi.copy(channel = 0)
        val joiner = fallbackJoiner(connector, preference, verifyLocal = true, resolvedPreference = CarWifiInternetPreference.PHONE) {}
        val start = SystemClock.uptimeMillis()
        lateinit var target: Network
        connectivity.onSpecifier = { _, callback -> callback.onUnavailable() }
        connectivity.onPassiveRegistration = { request ->
            if (request.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)) {
                val owner = connectivity.activeCallbacks.single()
                target = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 2412)
                owner.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
            }
        }
        val result =
            joiner.joinCarWifi(
                wifi,
                shellReady = false,
                sleepFn = { millis ->
                    SystemClock.sleep(millis)
                    if (SystemClock.uptimeMillis() - start == 12_000L) {
                        connectivity.addWifi(101, syntheticWifiFixture("other").take(12), trusted = true)
                    }
                },
            )
        assertEquals(12_000L, SystemClock.uptimeMillis() - start)
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(CarWifiLink.JoinResult.Joined(target), result)
        assertEquals(target, manager.boundNetworkForProcess)
    }

    @Test
    fun phoneSuggestionRechecksTheSlotIfCallbackWinsBetweenReadAndWithdrawal() {
        val wifi = localWifi.copy(channel = 0)
        val owner = startLocalSuggestion(wifi)
        val callback = connectivity.activeCallbacks.single()
        val target = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 2412)
        var delivered = false
        val decision =
            connector.withdrawLocalSuggestion(wifi.ssid, owner) {
                if (!delivered) {
                    callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
                    delivered = true
                }
                true
            }
        assertTrue(delivered)
        assertEquals(CarWifiLink.SuggestionWithdrawal.Candidate(target), decision)
        assertTrue(connector.ownsSuggestion(owner, target))
        assertTrue(callback in connectivity.activeCallbacks)
        assertTrue(connectivity.registeredPassiveCallbacks.isEmpty())
        callback.onLost(target)
        assertFalse(connector.ownsSuggestion(owner, target))
        assertEquals(CarWifiLink.SuggestionWithdrawal.Withdrawn, connector.withdrawLocalSuggestion(wifi.ssid, owner) { true })
        callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
        assertFalse(connector.ownsSuggestion(owner))
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(connector.currentWifiNetwork())
    }

    @Test
    fun phoneSuggestionDoesNotAcceptAnIncorrectBandOrBypassPrivateDenial() {
        val result =
            joinDuringSecondProbe(localWifi.copy(observation = ReceiverObservation("ORA", 1, 1))) { callback ->
                val wrong = connectivity.addWifi(102, localWifi.ssid, trusted = false, frequency = 2412)
                callback.onCapabilitiesChanged(wrong, checkNotNull(manager.getNetworkCapabilities(wrong)))
            }
        assertEquals(CarWifiLink.JoinResult.Blocked.NOT_ALLOWED, result)
        assertEquals(2, connectivity.activeRequests.size)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun phoneSuggestionCannotRescueWrongIdentitySecurityOrTrustedNetwork() {
        val other = syntheticWifiFixture("other").take(12)
        val mismatches =
            listOf(
                { connectivity.addWifi(101, other, trusted = false) },
                { connectivity.addWifi(102, localWifi.ssid, trusted = false, security = WifiInfo.SECURITY_TYPE_OPEN) },
                { connectivity.addWifi(103, localWifi.ssid, trusted = true) },
                { connectivity.addWifi(104, localWifi.ssid, trusted = false, frequency = 0) },
            )
        for (addNetwork in mismatches) {
            val owner = startLocalSuggestion()
            val callback = connectivity.activeCallbacks.single()
            val network = addNetwork()
            callback.onCapabilitiesChanged(network, checkNotNull(manager.getNetworkCapabilities(network)))
            assertEquals(CarWifiLink.SuggestionWithdrawal.Withdrawn, connector.withdrawLocalSuggestion(localWifi.ssid, owner) { true })
            assertTrue(connectivity.activeCallbacks.isEmpty())
            assertNull(manager.boundNetworkForProcess)
            connectivity.lose(network)
        }
    }

    @Test
    fun phoneSuggestionLateCandidateStillNeedsPermissionToVerifyIdentity() {
        val result =
            joinDuringSecondProbe { callback ->
                val target = connectivity.addWifi(102, localWifi.ssid, trusted = false, frequency = 5745)
                callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
                shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertNull(manager.boundNetworkForProcess)
        assertEquals(1, connectivity.activeRequests.size)
    }

    @Test
    fun phoneSuggestionLateCandidateMustStillMatchLiveNetworkBeforeBinding() {
        val result =
            joinDuringSecondProbe { callback ->
                val target = connectivity.addWifi(102, localWifi.ssid, trusted = false, frequency = 5745)
                callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
                connectivity.addWifi(102, localWifi.ssid, trusted = false, frequency = 2412)
            }
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertNull(manager.boundNetworkForProcess)
        assertEquals(1, connectivity.activeRequests.size)
    }

    @Test
    fun phoneSuggestionCancellationDuringSecondProbeDoesNotBindOrSwitch() {
        var cancelled = false
        val result =
            joinDuringSecondProbe(cancelled = { cancelled }) { callback ->
                val target = connectivity.addWifi(102, localWifi.ssid, trusted = false, frequency = 5745)
                callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
                cancelled = true
            }
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertNull(manager.boundNetworkForProcess)
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(1, connectivity.activeCallbacks.size)
        connector.release()
        assertTrue(connectivity.activeCallbacks.isEmpty())
    }

    @Test
    fun phoneSuggestionCannotWithdrawOrBindANewerSameNameSubmissionOnTheReusedCallback() {
        val wifi = localWifi.copy(observation = ReceiverObservation("BMW", 1, 1))
        lateinit var replacement: CarWifiLink.SuggestionOwner
        lateinit var target: Network
        val result =
            joinDuringSecondProbe(wifi) { callback ->
                replacement = startLocalSuggestion(wifi.copy(passphrase = syntheticWifiFixture("updated")))
                assertTrue(callback in connectivity.activeCallbacks)
                target = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 5745)
                callback.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
            }
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertTrue(connector.ownsSuggestion(replacement, target))
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(1, connectivity.activeCallbacks.size)
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun phoneSuggestionOldOwnerCannotClearANewSameNameRequestOrPublishItsLateMatch() {
        val previous = startLocalSuggestion()
        val stale = connectivity.activeCallbacks.single()
        connector.release()
        val replacement = startLocalSuggestion()
        val target = connectivity.addWifi(102, localWifi.ssid, trusted = false, frequency = 5745)
        stale.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
        assertNull(connector.currentWifiNetwork())
        assertEquals(
            CarWifiLink.SuggestionWithdrawal.Superseded,
            connector.withdrawLocalSuggestion(localWifi.ssid, previous) { true },
        )
        assertTrue(connector.ownsSuggestion(replacement))
        assertEquals(1, connectivity.activeCallbacks.size)
        assertFalse(stale in connectivity.activeCallbacks)
    }

    @Test
    fun phoneSuggestionCannotRetireAReplacementPublishedDuringTheWithdrawalCheck() {
        val previous = startLocalSuggestion()
        lateinit var replacement: CarWifiLink.SuggestionOwner
        val result =
            connector.withdrawLocalSuggestion(localWifi.ssid, previous) {
                connector.release()
                replacement = startLocalSuggestion()
                true
            }
        assertEquals(CarWifiLink.SuggestionWithdrawal.Superseded, result)
        assertTrue(connector.ownsSuggestion(replacement))
        assertEquals(1, connectivity.activeCallbacks.size)
    }

    @Test
    fun phoneSuggestionCancellationAfterSubmissionPreservesTheReplacement() {
        val joiner = fallbackJoiner(connector, CarWifiInternetPreference.PHONE, verifyLocal = true) {}
        var replacement: CarWifiLink.SuggestionOwner? = null
        val result =
            joiner.joinCarWifi(
                localWifi,
                shellReady = false,
                isCancelled = {
                    if (replacement == null && connectivity.activeCallbacks.isNotEmpty()) {
                        replacement = startLocalSuggestion()
                    }
                    replacement != null
                },
            )
        assertEquals(CarWifiLink.JoinResult.Unavailable, result)
        assertTrue(connector.ownsSuggestion(checkNotNull(replacement)))
        assertEquals(1, connectivity.activeCallbacks.size)
        assertNull(manager.boundNetworkForProcess)
    }

    @Implements(ConnectivityManager::class)
    class Connectivity : ShadowConnectivityManager() {
        var active: Network? = null
        var failActiveQuery = false
        var failNextBindingRead = false
        var onActiveQuery: (() -> Unit)? = null
        var capabilityRead: (() -> Unit)? = null
        var acceptBind: (Network) -> Boolean = { true }
        var refuseUnbind = false
        val requests = mutableListOf<NetworkRequest>()
        val activeRequests = mutableListOf<NetworkRequest>()
        val activeCallbacks = mutableSetOf<ConnectivityManager.NetworkCallback>()
        val registeredPassiveCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
        var failRequestNetwork: Boolean = false
        var onSpecifier: ((WifiNetworkSpecifier, ConnectivityManager.NetworkCallback) -> Unit)? = null
        var onPassiveRegistration: ((NetworkRequest) -> Unit)? = null
        private val networks = linkedMapOf<Network, NetworkCapabilities>()
        private val listeners = mutableMapOf<ConnectivityManager.NetworkCallback, NetworkRequest>()
        val listenerCount: Int get() = listeners.size

        @Implementation
        override fun getNetworkCapabilities(network: Network?): NetworkCapabilities? {
            capabilityRead?.invoke()
            return super.getNetworkCapabilities(network)
        }

        @Implementation
        override fun getActiveNetwork(): Network? {
            if (failActiveQuery) throw SecurityException("Car hotspot 102 02:00:00:00:00:11")
            return active.also { onActiveQuery?.invoke() }
        }

        @Implementation
        override fun getBoundNetworkForProcess(): Network? {
            if (failNextBindingRead) {
                failNextBindingRead = false
                error("one unavailable read")
            }
            return super.getBoundNetworkForProcess()
        }

        @Implementation
        override fun bindProcessToNetwork(network: Network?): Boolean =
            (if (network == null) !refuseUnbind else acceptBind(network)) && super.bindProcessToNetwork(network)

        @Implementation
        override fun getAllNetworks(): Array<Network> = networks.keys.toTypedArray()

        @Implementation
        override fun registerNetworkCallback(
            request: NetworkRequest,
            callback: ConnectivityManager.NetworkCallback,
        ) {
            requests += request
            registeredPassiveCallbacks += callback
            listeners[callback] = request
            networks.forEach { (network, capabilities) ->
                if (canSatisfy(request, capabilities)) callback.onCapabilitiesChanged(network, capabilities)
            }
            onPassiveRegistration?.invoke(request)
        }

        @Implementation
        override fun requestNetwork(
            request: NetworkRequest,
            callback: ConnectivityManager.NetworkCallback,
        ) {
            if (failRequestNetwork) throw IllegalStateException("too many requests")
            requests += request
            activeRequests += request
            activeCallbacks += callback
            listeners[callback] = request
            val specifier = request.networkSpecifier as? WifiNetworkSpecifier
            if (specifier != null) onSpecifier?.let { return it(specifier, callback) }
            networks.forEach { (network, capabilities) ->
                if (canSatisfy(request, capabilities)) {
                    callback.onAvailable(network)
                    callback.onCapabilitiesChanged(network, capabilities)
                }
            }
        }

        @Implementation
        override fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
            listeners.remove(callback)
            activeCallbacks.remove(callback)
        }

        fun addWifi(
            id: Int,
            ssid: String,
            trusted: Boolean,
            frequency: Int = 5180,
            security: Int = WifiInfo.SECURITY_TYPE_PSK,
            bssid: String = "02:00:00:00:00:11",
        ): Network {
            val network = ShadowNetwork.newInstance(id)
            val capabilities = ShadowNetworkCapabilities.newInstance()
            val shadow = shadowOf(capabilities)
            shadow.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // Android 15 adds NOT_VCN_MANAGED to these requests; model unmanaged Wi-Fi interfaces.
            shadow.addCapability(ReflectionHelpers.getStaticField(NetworkCapabilities::class.java, "NET_CAPABILITY_NOT_VCN_MANAGED"))
            if (!trusted) shadow.removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
            val info =
                WifiInfo
                    .Builder()
                    .setSsid(ssid.toByteArray())
                    .setBssid(bssid)
                    .setCurrentSecurityType(security)
                    .build()
            shadowOf(info).setFrequency(frequency)
            shadow.setTransportInfo(info)
            networks[network] = capabilities
            setNetworkCapabilities(network, capabilities)
            return network
        }

        private fun canSatisfy(
            request: NetworkRequest,
            capabilities: NetworkCapabilities,
        ): Boolean {
            if (request.canBeSatisfiedBy(capabilities)) return true
            val specifier = request.networkSpecifier as? WifiNetworkSpecifier ?: return false
            val ssid =
                (capabilities.transportInfo as? WifiInfo)
                    ?.ssid
                    ?.removeSurrounding("\"")
                    ?.takeIf { it.isNotEmpty() }
                    ?: return false
            return specifier.toString().contains(ssid)
        }

        fun lose(network: Network) {
            val capabilities = networks.remove(network) ?: return
            setNetworkCapabilities(network, null)
            if (active == network) active = null
            listeners.toMap().forEach { (callback, request) ->
                if (canSatisfy(request, capabilities)) callback.onLost(network)
            }
        }
    }

    @Test
    fun keepAliveAcquireFailureLogsActualFalseAndDoesNotClaimTrue() {
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        val logs = mutableListOf<String>()
        val localConnector =
            WifiCarPlayConnector(application, automaticRetries = { false }, log = { logs += it })
        connectivity.failRequestNetwork = true
        assertTrue("保活失败不应导致已核验网络绑定失败", localConnector.bindVerifiedNetwork(target, "Car hotspot", keepAlive = true))
        assertTrue(logs.any { it.contains("已按已核验 Network 绑定") && it.contains("keepAlive=false") })
        assertTrue("acquire 失败时日志绝不能写 keepAlive=true", logs.none { it.contains("keepAlive=true") })
        assertTrue(logs.any { it.contains("启用已核验网络保活请求失败") })
        assertEquals(target, localConnector.currentNetwork)
        localConnector.release()
    }

    @Test
    fun ensureVerifiedKeepAliveReusesActiveTokenAndReportsActualFailure() {
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        val logs = mutableListOf<String>()
        val localConnector =
            WifiCarPlayConnector(application, automaticRetries = { false }, log = { logs += it })
        assertTrue(localConnector.bindVerifiedNetwork(target, "Car hotspot"))
        assertTrue(connectivity.activeCallbacks.isEmpty())

        assertTrue(localConnector.ensureVerifiedKeepAlive())
        assertEquals(1, connectivity.activeCallbacks.size)
        val requestCount = connectivity.requests.size
        assertTrue("应在已有保活时复用 token/回调", localConnector.ensureVerifiedKeepAlive())
        assertEquals(1, connectivity.activeCallbacks.size)
        assertEquals(requestCount, connectivity.requests.size)

        localConnector.release()
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertTrue(localConnector.bindVerifiedNetwork(target, "Car hotspot"))
        connectivity.failRequestNetwork = true
        assertFalse(localConnector.ensureVerifiedKeepAlive())
        assertTrue(logs.any { it.contains("已绑定网络保活确认 keepAlive=false") })
        assertTrue(connectivity.activeCallbacks.isEmpty())
        localConnector.release()
    }

    @Test
    fun verifiedWifiNetworkScansAllNetworksBySsidWhenActiveIsNullAndTwoWifiExist() {
        connectivity.active = null
        val p2p = connectivity.addWifi(101, "P2P-direct", trusted = false)
        val target = connectivity.addWifi(102, "Car hotspot", trusted = false)
        assertNull("两张 Wi-Fi 并存时旧 singleWifiNetwork 无法选唯一句柄", connector.singleWifiNetwork())
        assertEquals(
            "清掉 suggestion request 且 activeNetwork=null 时，应按 SSID 从 allNetworks 找到目标句柄",
            target,
            connector.verifiedWifiNetwork("Car hotspot"),
        )
        assertEquals(p2p, connector.verifiedWifiNetwork("P2P-direct"))
        assertNull(connector.verifiedWifiNetwork("Missing Network"))
    }

    @Test
    fun verifiedWifiNetworkScansAllNetworksWithTrustedTargetAndUntrustedNeighbor() {
        connectivity.active = null
        val other = connectivity.addWifi(101, "P2P-direct", trusted = false)
        val target = connectivity.addWifi(102, "Car hotspot", trusted = true)
        assertEquals(target, connector.verifiedWifiNetwork("Car hotspot"))
        assertEquals(other, connector.verifiedWifiNetwork("P2P-direct"))
    }
}
