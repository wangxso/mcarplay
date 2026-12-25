package com.mcarplay.app.net

import android.Manifest
import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.mcarplay.app.ActiveReceiverObservations
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession.WifiConfiguration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CompletableFuture

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [WifiNetworkObservationTest.Connectivity::class])
class WifiSuggestionBindingTest {
    private val application = RuntimeEnvironment.getApplication()
    private val manager = application.getSystemService(ConnectivityManager::class.java)
    private val connectivity = shadowOf(manager) as WifiNetworkObservationTest.Connectivity
    private val connector = WifiCarPlayConnector(application, log = {})
    private val observations = ActiveReceiverObservations()
    private val controller = SessionController::class.java
    private val previousConnector = ReflectionHelpers.getStaticField<WifiCarPlayConnector?>(controller, "wifiConnector")
    private val previousSsid = SessionController.carWifiState.boundCarSsid
    private val bind =
        controller
            .getDeclaredMethod(
                "bindCarWifiAndRegister",
                String::class.java,
                Network::class.java,
                Function0::class.java,
                Network::class.java,
                Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
    private var cancelled = false
    private var prompts = 0
    private var response: WifiPromptAnswer? = null
    private var checksAfterCleanup = 0
    private var losses = 0
    private var announcements = 0
    private var onSleep: () -> Unit = {}
    private val joiner =
        CarWifiJoiner<Network, Any>(
            link = { connector },
            state = SessionController.carWifiState,
            bindingLock = ReflectionHelpers.getStaticField(controller, "wifiBindLock"),
            globalCancelled = { cancelled },
            ui =
                object : CarWifiUiPort {
                    override fun phase(hint: String?) = Unit

                    override fun hint(message: () -> String) = Unit
                },
            text = { resource, _ -> resource.toString() },
            askChoice = { prompt, _, stopped, _ ->
                assertFalse(stopped())
                assertEquals(R.string.sc_join_failed_title.toString(), prompt.title)
                prompts++
                response
            },
            captureToken = { null },
            matchesToken = { _, _, _ -> false },
            shellReady = { false },
            shell = CarWifiShellPort { _, _ -> CarWifiShellResult(1, "") },
            readPreference = { CarWifiInternetPreference.PHONE },
            bindVerifiedAndRegister = { ssid, network, invalid, required ->
                val checked = {
                    if (connectivity.activeCallbacks.isEmpty()) checksAfterCleanup++
                    invalid()
                }
                bind.invoke(SessionController, ssid, network, checked, required, false) as Boolean
            },
            verifiedNetworkFor = connector::verifiedWifiNetwork,
            reannounce = { _, _, _ -> announcements++ },
            background = { _, run -> run() },
            uptimeMillis = SystemClock::uptimeMillis,
            sleep = { millis ->
                SystemClock.sleep(millis)
                onSleep()
            },
            openWlanSettings = {},
            copyHotspotPsk = {},
            log = {},
            invitedWifiLabel = "",
        )

    @Before
    fun installConnector() {
        shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        ReflectionHelpers.setStaticField(controller, "wifiConnector", connector)
        SessionController.carWifiState.boundCarSsid = null
        connector.onNetworkLost = { _, claim ->
            assertNull(claim)
            losses++
        }
    }

    @After
    fun restoreConnector() {
        connector.release()
        ReflectionHelpers.setStaticField(controller, "wifiConnector", previousConnector)
        SessionController.carWifiState.boundCarSsid = previousSsid
    }

    private fun configuration(
        channel: Int,
        receiver: String = "unknown",
    ) = WifiConfiguration(
        syntheticWifiFixture("suggestion-binding").take(12),
        syntheticWifiFixture("suggestion-join"),
        channel,
        2,
        ReceiverObservation(receiver, 1, 1),
    )

    private fun reserve(
        wifi: WifiConfiguration,
        automatic: Boolean,
    ): CompletableFuture<EarlyWifiJoinResult> =
        observations.startCredentialJoin(wifi, CompletableFuture(), automatic, false, { cancelled }) {
            joiner.hasLiveBinding(wifi, wifi.observation?.binding)
        }

    private fun start(wifi: WifiConfiguration): CompletableFuture<EarlyWifiJoinResult> {
        observations.begin(wifi.observation)
        val first = reserve(wifi, automatic = true)
        joiner.autoJoinCarWifi(wifi, earlyJoin = first)
        return first
    }

    private fun deliver(
        wifi: WifiConfiguration,
        id: Int,
    ): Network {
        val target = connectivity.addWifi(id, wifi.ssid, trusted = false, frequency = 5745)
        connectivity.activeCallbacks.single().onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
        return target
    }

    private fun loseDuringRegistration(
        wifi: WifiConfiguration,
        late: Boolean = false,
    ) {
        val start = SystemClock.uptimeMillis()
        lateinit var other: Network
        onSleep = {
            val elapsed = SystemClock.uptimeMillis() - start
            if (connectivity.activeRequests.size == 2) {
                deliver(wifi, 103)
            } else if (late && elapsed == 3_000L) {
                other = connectivity.addWifi(101, syntheticWifiFixture("competing").take(12), trusted = true)
                SystemClock.sleep(25L)
            } else if (!late && elapsed == 500L) {
                deliver(wifi, 102)
            }
        }
        connectivity.onPassiveRegistration = { request ->
            val bound = manager.boundNetworkForProcess
            if (bound != null && losses == 0) {
                assertEquals(if (late) 4_033L else 500L, SystemClock.uptimeMillis() - start)
                connectivity.lose(bound)
            } else if (late && connectivity.registeredPassiveCallbacks.size == 3) {
                assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
                connectivity.lose(other)
                SystemClock.sleep(285L)
                assertEquals(3_310L, SystemClock.uptimeMillis() - start)
                deliver(wifi, 102)
                SystemClock.sleep(723L)
            }
        }
    }

    private fun assertRetryAfterLoss(
        wifi: WifiConfiguration,
        late: Boolean = false,
    ) {
        loseDuringRegistration(wifi, late)
        val first = start(wifi)
        assertEquals(1, losses)
        assertEquals(1, checksAfterCleanup)
        assertNull(manager.boundNetworkForProcess)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertEquals(0, announcements)
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, first.getNow(null))
        assertEquals(1, prompts)
        assertSame(first, reserve(wifi.copy(), automatic = false))
        val retry = reserve(wifi.copy(), automatic = true)
        assertNotSame(first, retry)
        assertSame(retry, reserve(wifi.copy(), automatic = true))
        joiner.autoJoinCarWifi(wifi, earlyJoin = retry)
        assertEquals(EarlyWifiJoinResult.JOINED, retry.getNow(null))
        assertEquals(2, connectivity.activeRequests.size)
        assertEquals(1, announcements)
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        assertSame(retry, reserve(wifi.copy(), automatic = true))
    }

    @Test
    fun channelZeroLossDuringRegistrationAllowsAnotherCredentialBroadcast() {
        assertRetryAfterLoss(configuration(0))
    }

    @Test
    fun knownChannelLossDuringRegistrationAllowsAnotherCredentialBroadcast() {
        assertRetryAfterLoss(configuration(149, "BMW"))
    }

    @Test
    fun lateSuggestionLossDuringRegistrationAllowsAnotherCredentialBroadcast() {
        assertRetryAfterLoss(configuration(149, "ORA"), late = true)
    }

    @Test
    fun explicitRetryAfterLossCanBindANewHandleInTheSameRound() {
        val wifi = configuration(149)
        response = WifiPromptAnswer.POSITIVE
        loseDuringRegistration(wifi)
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.JOINED, first.getNow(null))
        assertEquals(1, prompts)
        assertEquals(1, losses)
        assertEquals(2, connectivity.activeRequests.size)
        assertEquals(1, announcements)
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
    }

    @Test
    fun missingRequestWithoutCancellationOrReplacementRemainsRetryable() {
        val wifi = configuration(149)
        onSleep = { connector.release() }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, first.getNow(null))
        assertEquals(1, prompts)
        assertEquals(1, connectivity.activeRequests.size)
        assertNotSame(first, reserve(wifi.copy(), automatic = true))
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun dismissalAfterTransientLossStillStopsCredentialRetries() {
        val wifi = configuration(0)
        response = WifiPromptAnswer.DISMISSED
        loseDuringRegistration(wifi)
        val first = start(wifi)
        assertEquals(1, prompts)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertSame(first, reserve(wifi.copy(), automatic = true))
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun cancellationDuringBindingStillStopsAndCleansTheRequest() {
        val wifi = configuration(149)
        onSleep = { deliver(wifi, 102) }
        connectivity.onPassiveRegistration = {
            if (manager.boundNetworkForProcess != null) cancelled = true
        }
        val first = start(wifi)
        assertTrue(cancelled)
        cancelled = false
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertSame(first, reserve(wifi.copy(), automatic = true))
        assertEquals(0, prompts)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun permissionRevocationDuringBindingDoesNotBecomeRetryableAfterCleanup() {
        val wifi = configuration(149)
        onSleep = { deliver(wifi, 102) }
        connectivity.onPassiveRegistration = {
            if (manager.boundNetworkForProcess != null) shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertSame(first, reserve(wifi.copy(), automatic = true))
        assertEquals(0, prompts)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun cleanupOfSupersededBindingDoesNotReleaseANewerSameNameSuggestion() {
        assertReplacementSurvivesCleanup(bindReplacement = false)
    }

    @Test
    fun cleanupOfSupersededBindingDoesNotUnbindTheReplacement() {
        assertReplacementSurvivesCleanup(bindReplacement = true)
    }

    private fun assertReplacementSurvivesCleanup(bindReplacement: Boolean) {
        val wifi = configuration(149)
        val replacement = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        var expected: Network? = null
        onSleep = { deliver(wifi, 102) }
        connectivity.onPassiveRegistration = {
            if (manager.boundNetworkForProcess != null) {
                connectivity.onPassiveRegistration = null
                check(
                    connector.suggestCarPlayNetwork(
                        wifi.ssid,
                        syntheticWifiFixture("changed"),
                        wifi.securityType,
                        wifi.channel,
                        true,
                        replacement,
                    ),
                )
                if (bindReplacement) {
                    val next = deliver(wifi, 103)
                    check(connector.bindVerifiedNetwork(next, wifi.ssid))
                    expected = next
                }
            }
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertSame(first, reserve(wifi.copy(), automatic = true))
        assertEquals(0, prompts)
        assertEquals(0, announcements)
        assertEquals(expected, manager.boundNetworkForProcess)
        assertEquals(expected, connector.currentNetwork)
        assertTrue(connector.ownsSuggestion(replacement))
        assertEquals(1, connectivity.activeCallbacks.size)
    }

    @Test
    fun accessRevocationDuringWaitRetiresOnlyTheCurrentSuggestion() {
        val wifi = configuration(0)
        onSleep = { shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION) }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertSame(first, reserve(wifi.copy(), automatic = true))
        assertEquals(0, prompts)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
    }

    @Test
    fun suggestionLossBeforeCapabilityRemovalRejectsTheStaleHandleButAllowsRetry() {
        val wifi = configuration(149)
        onSleep = { deliver(wifi, 102) }
        connectivity.onPassiveRegistration = {
            manager.boundNetworkForProcess?.let { network ->
                connectivity.activeCallbacks.single().onLost(network)
                checkNotNull(manager.getNetworkCapabilities(network))
            }
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, first.getNow(null))
        assertEquals(1, prompts)
        assertEquals(0, announcements)
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertNull(manager.boundNetworkForProcess)
        assertNotSame(first, reserve(wifi.copy(), automatic = true))
    }
}
