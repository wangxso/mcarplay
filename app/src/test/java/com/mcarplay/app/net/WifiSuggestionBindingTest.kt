package com.mcarplay.app.net

import android.Manifest
import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiSsid
import android.os.SystemClock
import com.mcarplay.app.ActiveReceiverObservations
import com.mcarplay.app.HandoffWifiGuard
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.VerifiedWifiSelection
import com.mcarplay.app.WifiNetworkToken
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.iap2.Iap2SenderSession.WifiConfiguration
import com.mcarplay.app.iap2.WifiCredentialCache
import com.mcarplay.app.iap2.WifiCredentialSource
import com.mcarplay.app.iap2.credentiallessEndpoint
import com.mcarplay.app.session.AttemptInput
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
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [WifiNetworkObservationTest.Connectivity::class])
class WifiSuggestionBindingTest {
    private val application = RuntimeEnvironment.getApplication()
    private val manager = application.getSystemService(ConnectivityManager::class.java)
    private val connectivity = shadowOf(manager) as WifiNetworkObservationTest.Connectivity
    private var onConnectorLog: () -> Unit = {}
    private val bindLogs = mutableListOf<String>()
    private val connector =
        WifiCarPlayConnector(application) {
            if ("network-bind" in it) bindLogs += it
            onConnectorLog()
        }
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
    private var afterBind: (Network) -> Unit = {}
    private var onSuccessLog: () -> Unit = {}
    private var onNextLog: (() -> Unit)? = null
    private var onAnnounce: () -> Unit = {}
    private var onPrompt: () -> Unit = {}
    private var onCheck: () -> Unit = {}
    private var schedule: (() -> Unit) -> Unit = { it() }
    private var scheduledName = ""
    private var onConfirmed: (() -> Unit)? = null
    private var confirmationAnswer: WifiPromptAnswer? = WifiPromptAnswer.POSITIVE
    private var handoffChoice: ((CarWifiDialogPrompt) -> WifiPromptAnswer?)? = null
    private var handoffPending: CarWifiPendingEndpointPort? = null
    private var onHandoffResult: (Boolean) -> Unit = {}
    private var verifyNetwork: (String) -> Network? = connector::verifiedWifiNetwork
    private val bindingLock = ReflectionHelpers.getStaticField<Any>(controller, "wifiBindLock")
    private val joiner =
        CarWifiJoiner<Network, Any>(
            link = { connector },
            state = SessionController.carWifiState,
            bindingLock = bindingLock,
            globalCancelled = {
                onCheck()
                cancelled
            },
            ui =
                object : CarWifiUiPort {
                    override fun phase(hint: String?) = Unit

                    override fun hint(message: () -> String) = Unit
                },
            text = { resource, _ -> resource.toString() },
            askChoice = { prompt, _, stopped, _ ->
                assertFalse(stopped())
                val choice = handoffChoice
                if (choice != null) {
                    choice(prompt)
                } else if (onConfirmed != null) {
                    assertEquals(R.string.sc_use_current_title.toString(), prompt.title)
                    confirmationAnswer
                } else {
                    assertEquals(R.string.sc_join_failed_title.toString(), prompt.title)
                    prompts++
                    onPrompt()
                    response
                }
            },
            captureToken = { if (onConfirmed == null) null else connector.currentWifiNetwork() },
            matchesToken = { shown, current, _ ->
                onConfirmed?.invoke()
                shown == current
            },
            shellReady = { false },
            shell = CarWifiShellPort { _, _ -> CarWifiShellResult(1, "") },
            readPreference = { CarWifiInternetPreference.PHONE },
            bindVerifiedAndRegister = { ssid, network, invalid, required ->
                val checked = {
                    if (connectivity.activeCallbacks.isEmpty()) checksAfterCleanup++
                    invalid()
                }
                val bound = bind.invoke(SessionController, ssid, network, checked, required, false) as Boolean
                if (bound) afterBind(checkNotNull(network))
                bound
            },
            verifiedNetworkFor = { verifyNetwork(it) },
            reannounce = { _, _, _ ->
                announcements++
                onAnnounce()
            },
            background = { name, run ->
                scheduledName = name
                schedule(run)
            },
            uptimeMillis = SystemClock::uptimeMillis,
            sleep = { millis ->
                SystemClock.sleep(millis)
                onSleep()
            },
            openWlanSettings = {},
            copyHotspotPsk = {},
            log = {
                onNextLog?.also { onNextLog = null }?.invoke()
                if (it.contains("已通过持久 MAC 网络建议加入")) onSuccessLog()
            },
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
        connectivity.activeCallbacks.single().onAvailable(target)
        connectivity.activeCallbacks.single().onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
        return target
    }

    private fun arrangeDelivery(
        wifi: WifiConfiguration,
        late: Boolean = false,
        duringRegistration: (Network) -> Unit = {},
        keepOtherAtRescan: Boolean? = null,
        onDelivery: (Network) -> Unit = {},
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
                onDelivery(deliver(wifi, 102))
            }
        }
        connectivity.onPassiveRegistration = { request ->
            val bound = manager.boundNetworkForProcess
            if (bound != null && connectivity.activeRequests.size == 1) {
                assertEquals(if (late) 4_033L else 500L, SystemClock.uptimeMillis() - start)
                duringRegistration(bound)
            } else if (late && connectivity.registeredPassiveCallbacks.size == (if (keepOtherAtRescan == null) 3 else 2)) {
                assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
                if (keepOtherAtRescan != true) connectivity.lose(other)
                SystemClock.sleep(285L)
                assertEquals(3_310L, SystemClock.uptimeMillis() - start)
                onDelivery(deliver(wifi, 102))
                SystemClock.sleep(723L)
            }
        }
    }

    private fun loseDuringRegistration(
        wifi: WifiConfiguration,
        late: Boolean = false,
    ) = arrangeDelivery(wifi, late, duringRegistration = connectivity::lose)

    private fun loseSuggestionOnly(target: Network) {
        connectivity.activeCallbacks.single().onLost(target)
        checkNotNull(manager.getNetworkCapabilities(target))
    }

    private fun assertReleased() {
        assertNull(manager.boundNetworkForProcess)
        assertNull(connector.currentNetwork)
        assertNull(SessionController.carWifiState.boundCarSsid)
        assertEquals(0, connectivity.listenerCount)
    }

    private fun assertRetryable(
        wifi: WifiConfiguration,
        first: CompletableFuture<EarlyWifiJoinResult>,
        expectedAnnouncements: Int = 0,
    ) {
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, first.getNow(null))
        assertEquals(1, prompts)
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(expectedAnnouncements, announcements)
        assertReleased()
        assertFalse(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        assertNotSame(first, reserve(wifi.copy(), automatic = true))
    }

    private fun whileWaitingForLock(
        wifi: WifiConfiguration,
        late: Boolean = false,
        action: (Network) -> Unit,
    ): CompletableFuture<EarlyWifiJoinResult> {
        val locked = CountDownLatch(1)
        val finished = CompletableFuture<Unit>()
        val joining = Thread.currentThread()
        arrangeDelivery(wifi, late) { target ->
            thread {
                runCatching {
                    synchronized(bindingLock) {
                        locked.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (joining.state != Thread.State.BLOCKED ||
                            joining.stackTrace.firstOrNull()?.methodName != "joinCarWifiBySuggestion"
                        ) {
                            check(System.nanoTime() < deadline)
                            Thread.yield()
                        }
                        action(target)
                    }
                }.fold(finished::complete, finished::completeExceptionally)
            }
            assertTrue(locked.await(5, TimeUnit.SECONDS))
        }
        val first = start(wifi)
        finished.get(5, TimeUnit.SECONDS)
        assertEquals(1, connectivity.activeRequests.size)
        return first
    }

    private fun assertLossWhileWaitingForLock(
        channel: Int,
        late: Boolean = false,
    ) {
        val wifi = configuration(channel)
        val first = whileWaitingForLock(wifi, late, ::loseSuggestionOnly)
        assertRetryable(wifi, first)
    }

    private fun handoffCurrent(
        wifi: WifiConfiguration,
        network: Network?,
        results: MutableList<Boolean>,
        confirmation: WifiConfirmation<Network>? = null,
        required: Boolean = false,
        source: CarWifiHandoffSource = CarWifiHandoffSource.CURRENT_NETWORK,
        earlyJoin: CompletableFuture<EarlyWifiJoinResult>? = null,
    ) {
        val request =
            CarWifiHandoffRequest(
                sourceLabel = "confirmed",
                source = source,
                ssid = wifi.ssid,
                accessoryWifi = wifi.takeIf { source == CarWifiHandoffSource.ACCESSORY },
                cachedWifi = null,
                verifiedCurrentNetwork = network,
                currentConfirmation = confirmation,
                requireCurrentBinding = required,
                earlyJoin = earlyJoin,
                pendingEndpoint = handoffPending,
                targetCurrent = { true },
                scopeActive = { true },
                retryCancelled = { false },
                handoffCancelled = { cancelled },
                freshInvite = { false },
                continueWithNetwork = {
                    results += it
                    onHandoffResult(it)
                },
                reserveJoin = { proposed, retry ->
                    observations.startWifiJoin(wifi, proposed, retry, retryBroadcast = false)
                },
                releaseHandoff = {},
                clearCachedCredentials = { error("unexpected cache change") },
            )
        assertTrue(joiner.dispatchHandoff(request))
    }

    @Test
    fun waitingSuggestionCannotOwnTheCurrentNetworkHandoffListener() {
        val wifi = configuration(149)
        lateinit var independent: Network
        val results = mutableListOf<Boolean>()
        val first =
            whileWaitingForLock(wifi) { target ->
                connectivity.onPassiveRegistration = null
                independent = checkNotNull(connector.currentWifiNetwork())
                assertEquals(target, independent)
                handoffCurrent(wifi, independent, results)
                assertEquals(listOf(true), results)
                assertEquals(independent, manager.boundNetworkForProcess)
                loseSuggestionOnly(target)
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(independent, manager.boundNetworkForProcess)
        assertEquals(independent, connector.currentNetwork)
        assertTrue(SessionController.carWifiState.boundCarSsid == wifi.ssid)
        assertEquals(0, prompts)
        assertEquals(0, announcements)
        connectivity.lose(independent)
        assertEquals(1, losses)
    }

    private fun confirmMatchedNetwork(
        wifi: WifiConfiguration,
        target: Network,
        results: MutableList<Boolean>,
    ) {
        connectivity.onPassiveRegistration = null
        val shown = WifiNetworkToken(connector.currentWifiNetwork(), connector.currentWifiSsid())
        val candidate = checkNotNull(connector.confirmNetwork())
        assertEquals(target, candidate.network)
        assertTrue(shown.matches(candidate.network, connector.currentWifiSsid()))
        assertTrue(candidate.isValid(connector))
        val endpoint =
            CarPlayEndpoint(
                wifi.ssid,
                "",
                wifi.channel,
                wifi.securityType,
                0,
                null,
                null,
                null,
                emptyList(),
                observation = wifi.observation,
                wifiCredentialSource = WifiCredentialSource.CURRENT_NETWORK,
            )
        val input = AttemptInput(application, endpoint, "confirmation", null, candidate, false, null)
        handoffCurrent(wifi, input.verifiedCurrentNetwork?.network, results, input.verifiedCurrentNetwork, input.requireCurrentBinding)
    }

    private fun onAnotherThread(action: () -> Unit) {
        val finished = CompletableFuture<Unit>()
        thread { runCatching(action).fold(finished::complete, finished::completeExceptionally) }
        finished.get(5, TimeUnit.SECONDS)
    }

    private enum class Interruption {
        AFTER_GUARD,
        DURING_LOG,
        CAPABILITIES,
        CANCEL,
        REVOKE,
        BOTH_LISTENERS,
    }

    private fun assertInterruptedConfirmation(
        channel: Int,
        late: Boolean,
        interruption: Interruption,
        waiting: Boolean = true,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        var interrupted = false
        afterBind = { target ->
            val interrupt = {
                assertEquals(target, manager.boundNetworkForProcess)
                assertEquals(if (late && !waiting) 3 else 2, connectivity.listenerCount)
                onAnotherThread {
                    when (interruption) {
                        Interruption.CAPABILITIES -> connectivity.setNetworkCapabilities(target, null)
                        Interruption.CANCEL -> cancelled = true
                        Interruption.REVOKE -> shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                        Interruption.BOTH_LISTENERS -> {
                            connectivity.registeredPassiveCallbacks.last().onLost(target)
                            loseSuggestionOnly(target)
                        }
                        else -> loseSuggestionOnly(target)
                    }
                }
                interrupted = true
            }
            if (interruption == Interruption.AFTER_GUARD) interrupt() else onNextLog = interrupt
        }
        val first =
            if (waiting) {
                whileWaitingForLock(wifi, late) { confirmMatchedNetwork(wifi, it, results) }
            } else {
                arrangeDelivery(wifi, late) { target -> onAnotherThread { confirmMatchedNetwork(wifi, target, results) } }
                start(wifi)
            }
        assertTrue(interrupted)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(listOf(false), results)
        assertFalse(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        assertNull(connector.claimNetwork("failed-confirmation"))
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertReleased()
    }

    @Test
    fun interruptedAfterGuardOnChannelZero() = assertInterruptedConfirmation(0, false, Interruption.AFTER_GUARD)

    @Test
    fun interruptedAfterGuardOnKnownChannel() = assertInterruptedConfirmation(149, false, Interruption.AFTER_GUARD)

    @Test
    fun interruptedAfterGuardOnLateChannelZero() = assertInterruptedConfirmation(0, true, Interruption.AFTER_GUARD)

    @Test
    fun interruptedAfterGuardOnLateKnownChannel() = assertInterruptedConfirmation(149, true, Interruption.AFTER_GUARD)

    @Test
    fun interruptedBeforeOldSamplingOnChannelZero() = assertInterruptedConfirmation(0, false, Interruption.AFTER_GUARD, false)

    @Test
    fun interruptedBeforeOldSamplingOnKnownChannel() = assertInterruptedConfirmation(149, false, Interruption.AFTER_GUARD, false)

    @Test
    fun interruptedBeforeOldSamplingOnLateChannelZero() = assertInterruptedConfirmation(0, true, Interruption.AFTER_GUARD, false)

    @Test
    fun interruptedBeforeOldSamplingOnLateKnownChannel() = assertInterruptedConfirmation(149, true, Interruption.AFTER_GUARD, false)

    @Test
    fun interruptedDuringLogOnChannelZero() = assertInterruptedConfirmation(0, false, Interruption.DURING_LOG)

    @Test
    fun interruptedDuringLogOnKnownChannel() = assertInterruptedConfirmation(149, false, Interruption.DURING_LOG)

    @Test
    fun interruptedDuringLogOnLateChannelZero() = assertInterruptedConfirmation(0, true, Interruption.DURING_LOG)

    @Test
    fun interruptedDuringLogOnLateKnownChannel() = assertInterruptedConfirmation(149, true, Interruption.DURING_LOG)

    @Test
    fun interruptedByMissingCapabilitiesOnChannelZero() = assertInterruptedConfirmation(0, false, Interruption.CAPABILITIES)

    @Test
    fun interruptedByMissingCapabilitiesOnKnownChannel() = assertInterruptedConfirmation(149, false, Interruption.CAPABILITIES)

    @Test
    fun interruptedByMissingCapabilitiesOnLateChannelZero() = assertInterruptedConfirmation(0, true, Interruption.CAPABILITIES)

    @Test
    fun interruptedByMissingCapabilitiesOnLateKnownChannel() = assertInterruptedConfirmation(149, true, Interruption.CAPABILITIES)

    @Test
    fun interruptedByCancellation() = assertInterruptedConfirmation(0, true, Interruption.CANCEL)

    @Test
    fun interruptedByRevocation() = assertInterruptedConfirmation(149, false, Interruption.REVOKE)

    @Test
    fun interruptedByBothListeners() = assertInterruptedConfirmation(149, true, Interruption.BOTH_LISTENERS)

    @Test
    fun unpublishedConfirmationCannotBeReusedAndItsRollbackPreservesANewerListener() {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        val first =
            whileWaitingForLock(wifi, late = true) { target ->
                afterBind = {
                    val previous = connectivity.registeredPassiveCallbacks.last()
                    onNextLog = {
                        onAnotherThread {
                            assertNull(connector.claimNetwork("too-early"))
                            assertFalse(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
                            assertFalse(connector.canBindVerifiedNetwork(target))
                            assertTrue(connector.bindVerifiedNetwork(target, wifi.ssid))
                            assertEquals(target, connector.claimNetwork("replacement"))
                            previous.onLost(target)
                            loseSuggestionOnly(target)
                        }
                    }
                }
                confirmMatchedNetwork(wifi, target, results)
                assertEquals(listOf(false), results)
                assertEquals(target, connector.networkFor("replacement"))
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(2, connectivity.listenerCount)
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        assertEquals(0, losses)
    }

    private fun assertPreservedIndependentBinding(claimed: Boolean) {
        val wifi = configuration(0)
        val target = connectivity.addWifi(103, wifi.ssid, trusted = true)
        connectivity.active = target
        val results = mutableListOf<Boolean>()
        handoffCurrent(wifi, target, results, connector.confirmNetwork())
        if (claimed) assertEquals(target, connector.claimNetwork("original"))
        afterBind = { onNextLog = { cancelled = true } }
        handoffCurrent(wifi, target, results, connector.confirmNetwork(), required = true)
        assertEquals(listOf(true, false), results)
        assertEquals(target, connector.reusableNetwork)
        if (claimed) assertEquals(target, connector.networkFor("original"))
        assertEquals(1, connectivity.listenerCount)
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
    }

    @Test
    fun cancelledConfirmationPreservesAnExistingIndependentListener() = assertPreservedIndependentBinding(false)

    @Test
    fun cancelledConfirmationPreservesAnExistingClaim() = assertPreservedIndependentBinding(true)

    @Test
    fun failedConfirmationLeavesANewerSuggestionWithTheSameName() {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        val replacement = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        val first =
            whileWaitingForLock(wifi) { target ->
                afterBind = {
                    onNextLog = {
                        assertTrue(
                            connector.suggestCarPlayNetwork(
                                wifi.ssid,
                                syntheticWifiFixture("replacement"),
                                wifi.securityType,
                                wifi.channel,
                                true,
                                replacement,
                            ),
                        )
                    }
                }
                confirmMatchedNetwork(wifi, target, results)
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(listOf(false), results)
        assertTrue(connector.ownsSuggestion(replacement))
        assertEquals(1, connectivity.listenerCount)
        assertNull(connector.claimNetwork("stale"))
        assertNull(SessionController.carWifiState.boundCarSsid)
    }

    @Test
    fun queuedConfirmationKeepsTheRequestWhenTheWaitingSuggestionRetires() {
        val wifi = configuration(149)
        lateinit var queued: () -> Unit
        val results = mutableListOf<Boolean>()
        val first =
            whileWaitingForLock(wifi) { target ->
                schedule = { queued = it }
                confirmMatchedNetwork(wifi, target, results)
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(1, connectivity.activeCallbacks.size)
        queued()
        assertEquals(listOf(true), results)
        assertEquals(2, connectivity.listenerCount)
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
    }

    @Test
    fun channelZeroLossBeforeLockCannotBecomeAnIndependentCandidate() {
        assertLossWhileWaitingForLock(0)
    }

    @Test
    fun knownChannelLossBeforeLockCannotBecomeAnIndependentCandidate() {
        assertLossWhileWaitingForLock(149)
    }

    @Test
    fun lateChannelZeroLossBeforeLockCannotBecomeAnIndependentCandidate() {
        verifyNetwork = { ssid ->
            fun sample() = VerifiedWifiSelection.Sample(connector.singleWifiNetwork(), connector.currentWifiSsid())
            connector.verifiedWifiNetwork(ssid) ?: VerifiedWifiSelection.confirmed(ssid, sample(), sample())
        }
        assertLossWhileWaitingForLock(0, late = true)
    }

    @Test
    fun lateLossBeforeWithdrawalDoesNotStartAPrivateRequestForTheStaleCandidate() {
        assertLossWhileWaitingForLock(149, late = true)
    }

    @Test
    fun processRejectionDuringSuggestionDoesNotAnnounceOrReopenTheRequest() {
        val wifi = configuration(149, "BMW")
        arrangeDelivery(wifi)
        var attempts = 0
        connectivity.acceptBind = {
            attempts++
            false
        }
        assertRetryable(wifi, start(wifi))
        assertEquals(2, attempts)
    }

    @Test
    fun suggestionLossDespiteReadableCapabilitiesStopsTheProcessRetry() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        var attempts = 0
        connectivity.acceptBind = { target ->
            attempts++
            loseSuggestionOnly(target)
            false
        }
        assertRetryable(wifi, start(wifi))
        assertEquals(1, attempts)
        assertEquals("WiFi: network-bind path=verified result=RETRY_SKIPPED reason=SUGGESTION_CHANGED", bindLogs.last())
    }

    @Test
    fun cancelledSuggestionCannotRetryARejectedProcessBind() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        var attempts = 0
        connectivity.acceptBind = {
            attempts++
            cancelled = true
            false
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        assertEquals(1, attempts)
        assertEquals(0, announcements)
        assertEquals(0, prompts)
        assertReleased()
        assertEquals("WiFi: network-bind path=verified result=RETRY_SKIPPED reason=CANCELLED", bindLogs.last())
    }

    @Test
    fun suggestionRetrySkippedDoesNotExposeCandidateIdentity() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        connectivity.acceptBind = {
            connectivity.addWifi(102, "Other", trusted = false, frequency = 5745)
            false
        }
        assertRetryable(wifi, start(wifi))
        assertEquals(
            listOf(
                "WiFi: network-bind path=verified result=PROCESS_FALSE owner=current candidate=wifi",
                "WiFi: network-bind path=verified result=RETRY_SKIPPED reason=IDENTITY_CHANGED",
            ),
            bindLogs,
        )
    }

    @Test
    fun suggestionLocalPassivePreparationRejectsAChangedRoute() = assertLocalPreparation(false, Preparation.ACTIVE)

    @Test
    fun suggestionLocalForcedRejoinRejectsAChangedRoute() = assertLocalPreparation(true, Preparation.ACTIVE)

    @Test
    fun suggestionLocalPassivePreparationDoesNotAddABindRetry() = assertLocalPreparation(false, Preparation.REFUSED)

    @Test
    fun suggestionLocalForcedRejoinDoesNotAddABindRetry() = assertLocalPreparation(true, Preparation.REFUSED)

    @Test
    fun suggestionLocalPassivePreparationAcceptsTheVerifiedHandle() = assertLocalPreparation(false, Preparation.ELIGIBLE)

    @Test
    fun suggestionLocalForcedRejoinAcceptsTheVerifiedHandle() = assertLocalPreparation(true, Preparation.ELIGIBLE)

    private enum class Preparation { ACTIVE, REFUSED, ELIGIBLE }

    private fun assertLocalPreparation(
        forceRejoin: Boolean,
        preparation: Preparation,
    ) {
        val wifi = configuration(149)
        val previous = CompatibilityPrefs.credentialIdentityRuntime
        val outcome = CompletableFuture<EarlyWifiJoinResult>()
        var attempts = 0
        try {
            if (forceRejoin) CompatibilityPrefs.credentialIdentityRuntime = true
            arrangeDelivery(wifi)
            connectivity.acceptBind = { target ->
                attempts++
                if (preparation == Preparation.ACTIVE) connectivity.active = target
                preparation != Preparation.REFUSED
            }
            joiner.autoJoinCarWifi(
                wifi,
                allowSpecifier = forceRejoin,
                forceRejoin = forceRejoin,
                earlyJoin = outcome,
                canPrompt = { false },
            )
            assertEquals(1, attempts)
            assertEquals(1, connectivity.activeRequests.size)
            if (preparation == Preparation.ELIGIBLE) {
                assertEquals(EarlyWifiJoinResult.JOINED, outcome.getNow(null))
                assertEquals(1, announcements)
                assertEquals(manager.boundNetworkForProcess, checkNotNull(connector.reusableNetwork))
            } else {
                assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, outcome.getNow(null))
                assertEquals(0, announcements)
                val reason = if (preparation == Preparation.ACTIVE) "BIND_INVALIDATED reason=ACTIVE" else "RETRY_SKIPPED reason=DISABLED"
                assertEquals("WiFi: network-bind path=verified result=$reason", bindLogs.last())
                assertReleased()
            }
        } finally {
            CompatibilityPrefs.credentialIdentityRuntime = previous
        }
    }

    @Test
    fun suggestionFirstBindRejectsInternetDuringTheOnlySystemCall() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        var attempts = 0
        connectivity.acceptBind = { target ->
            attempts++
            shadowOf(checkNotNull(manager.getNetworkCapabilities(target))).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            true
        }
        assertRetryable(wifi, start(wifi))
        assertEquals(1, attempts)
        assertEquals(listOf("WiFi: network-bind path=verified result=BIND_INVALIDATED reason=INTERNET"), bindLogs)
    }

    @Test
    fun independentRaceBeforeLookupInternet() = checkStableSuggestion(ActiveMatch.BEFORE_LOOKUP, internet = true)

    @Test
    fun independentRaceDuringLookupInternet() = checkStableSuggestion(ActiveMatch.DURING_LOOKUP, internet = true)

    @Test
    fun independentRaceDuringObservationInternet() = checkStableSuggestion(ActiveMatch.DURING_OBSERVATION, internet = true)

    @Test
    fun independentRaceDuringLookupLocal() = checkStableSuggestion(ActiveMatch.DURING_LOOKUP, internet = false)

    private enum class ActiveMatch { BEFORE_LOOKUP, DURING_LOOKUP, DURING_OBSERVATION }

    private fun checkStableSuggestion(
        timing: ActiveMatch,
        internet: Boolean,
    ) {
        val wifi = configuration(149, if (timing == ActiveMatch.DURING_OBSERVATION) "BMW" else "unknown")
        val cellular = ShadowNetwork.newInstance(100)
        val mobile = ShadowNetworkCapabilities.newInstance()
        shadowOf(mobile).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(mobile).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(mobile).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        connectivity.setNetworkCapabilities(cellular, mobile)
        connectivity.active = cellular
        var calls = 0
        var delivered = false
        var observed = false
        connectivity.acceptBind = { ++calls == 1 }
        onSleep = {
            onSleep = {}
            val target = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 5745)
            val full = checkNotNull(manager.getNetworkCapabilities(target))
            if (internet) shadowOf(full).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            assertFalse(full.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            assertTrue(connectivity.activeRequests.single().canBeSatisfiedBy(full))
            maskForQuery(target)
            val active = connectivity.activeCallbacks.single()

            fun deliverMatch() {
                assertFalse(delivered)
                delivered = true
                onAnotherThread {
                    active.onAvailable(target)
                    active.onCapabilitiesChanged(target, full)
                }
                assertEquals(target, connector.currentWifiNetwork())
            }
            connectivity.onPassiveRegistration = { request ->
                if (manager.boundNetworkForProcess == null && request.canBeSatisfiedBy(full)) {
                    observed = true
                    if (timing == ActiveMatch.DURING_OBSERVATION && !delivered) deliverMatch()
                }
            }
            when (timing) {
                ActiveMatch.BEFORE_LOOKUP -> deliverMatch()
                ActiveMatch.DURING_LOOKUP ->
                    connectivity.onActiveQuery = {
                        if (Thread.currentThread().stackTrace.any { it.methodName == "verifiedWifiNetwork" }) {
                            connectivity.onActiveQuery = null
                            deliverMatch()
                        }
                    }
                ActiveMatch.DURING_OBSERVATION -> Unit
            }
        }
        val joined = start(wifi).getNow(null)
        assertTrue(delivered)
        if (timing != ActiveMatch.BEFORE_LOOKUP) assertTrue(observed)
        assertEquals(EarlyWifiJoinResult.JOINED, joined)
        assertEquals(1, calls)
        assertEquals(1, announcements)
        assertEquals(0, prompts)
        assertEquals(ShadowNetwork.newInstance(102), manager.boundNetworkForProcess)
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        connector.release()
        assertEquals(0, connectivity.listenerCount)
        assertNull(manager.boundNetworkForProcess)
        assertEquals(cellular, manager.activeNetwork)
    }

    @Test
    fun independentRaceWeakObservationPreservesActiveEvidence() = checkIndependentObservation("weak")

    @Test
    fun independentRaceRejectsMissingProofConflictOrInvalidation() {
        for (event in listOf("passive", "trust", "validated", "added", "removed", "band", "loss", "switch", "cancel")) {
            checkIndependentObservation(event)
        }
    }

    private fun checkIndependentObservation(event: String) {
        val wifi = configuration(149, "ORA")
        val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
        val active = connectivity.activeCallbacks.single()
        val target = connectivity.addWifi(102, wifi.ssid, trusted = false)
        val full = checkNotNull(manager.getNetworkCapabilities(target))
        if (event != "added") shadowOf(full).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        connectivity.addWifi(102, wifi.ssid, trusted = event == "trust", frequency = if (event == "band") 2412 else 5180)
        val observed = checkNotNull(manager.getNetworkCapabilities(target))
        if (event != "removed") shadowOf(observed).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (event == "validated") shadowOf(observed).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (event == "weak") shadowOf(observed.transportInfo as WifiInfo).setFrequency(0)
        connectivity.setNetworkCapabilities(target, full)
        maskForQuery(target)
        connectivity.onActiveQuery = {
            connectivity.onActiveQuery = null
            if (event != "passive") {
                active.onAvailable(target)
                active.onCapabilitiesChanged(target, full)
                assertEquals(target, connector.matchedSuggestion(owner))
            }
        }
        connectivity.onPassiveRegistration = {
            connectivity.onPassiveRegistration = null
            when (event) {
                "loss" -> active.onLost(target)
                "switch" -> active.onAvailable(ShadowNetwork.newInstance(103))
                "cancel" -> cancelled = true
            }
        }
        assertEquals(event, target, connector.verifiedWifiNetwork(wifi.ssid))
        var calls = 0
        connectivity.acceptBind = { ++calls == 1 }
        val sample = connector.sampleSuggestion(owner, target, fromCallback = false) { cancelled }
        val bound = sample.check(false) && sample.register { connector.bindVerifiedNetwork(target, wifi.ssid) }
        assertEquals(event, event == "weak", bound && sample.check(true))
        assertEquals(event, if (event == "weak") 1 else 0, calls)
        if (!bound) sample.rollback {}
        connector.release()
        assertReleased()
        cancelled = false
        connectivity.lose(target)
    }

    @Test
    @Config(shadows = [WifiNetworkObservationTest.PausedCapabilities::class])
    fun suggestionCallbackEnteredDuringBindCannotSupplyRedactedRetryEvidence() = checkSuggestionCallbackOrder(FreshMatch.NONE)

    @Test
    @Config(shadows = [WifiNetworkObservationTest.PausedCapabilities::class])
    fun suggestionCallbackAfterRefusalCanFollowAnOlderBlockedUpdate() = checkSuggestionCallbackOrder(FreshMatch.AFTER)

    @Test
    @Config(shadows = [WifiNetworkObservationTest.PausedCapabilities::class])
    fun suggestionCallbackCannotEraseAReentrantFreshMatch() = checkSuggestionCallbackOrder(FreshMatch.REENTRANT)

    private enum class FreshMatch { NONE, AFTER, REENTRANT }

    private fun checkSuggestionCallbackOrder(timing: FreshMatch) {
        val wifi = configuration(149)
        val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
        val target = deliver(wifi, 102)
        val active = connectivity.activeCallbacks.single()
        val full = checkNotNull(manager.getNetworkCapabilities(target))
        val update = NetworkCapabilities(full)
        shadowOf(update).setLinkDownstreamBandwidthKbps(full.linkDownstreamBandwidthKbps + 5000)
        maskForQuery(target)
        val sample = connector.sampleSuggestion(owner, target, fromCallback = true)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val paused = shadowOf(update) as WifiNetworkObservationTest.PausedCapabilities
        paused.onIdentityRead = {
            paused.onIdentityRead = {}
            entered.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            if (timing == FreshMatch.REENTRANT) active.onCapabilitiesChanged(target, full)
        }
        var calls = 0
        lateinit var pending: CompletableFuture<Void>
        connectivity.acceptBind = {
            if (++calls == 1) {
                pending = CompletableFuture.runAsync { active.onCapabilitiesChanged(target, update) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
            }
            calls == 2
        }
        onConnectorLog = {
            if (bindLogs.lastOrNull()?.contains("result=PROCESS_FALSE") == true) {
                onConnectorLog = {}
                resume.countDown()
                pending.get(5, TimeUnit.SECONDS)
                if (timing == FreshMatch.AFTER) onAnotherThread { active.onCapabilitiesChanged(target, full) }
            }
        }
        try {
            val bound = sample.register { connector.bindVerifiedNetwork(target, wifi.ssid) }
            val fresh = timing != FreshMatch.NONE
            assertEquals(if (fresh) 2 else 1, calls)
            assertEquals(fresh, bound && sample.check(true))
            assertEquals(fresh, bindLogs.any { "RETRY_BOUND" in it })
            assertEquals(!fresh, bindLogs.any { "RETRY_SKIPPED" in it && "evidence=redacted" in it })
            assertEquals(target.takeIf { fresh }, connector.reusableNetwork)
            if (!fresh) sample.rollback {}
        } finally {
            resume.countDown()
            connector.release()
        }
        assertReleased()
    }

    @Test
    fun suggestionCallbackFromReleasedRequestCannotConfirmSameHandleForNewOwner() {
        val wifi = configuration(149, "BMW")

        fun submit(): CarWifiLink.SuggestionOwner {
            val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
            assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
            return owner
        }
        val old = submit()
        val target = deliver(wifi, 102)
        val full = checkNotNull(manager.getNetworkCapabilities(target))
        val retired = connectivity.activeCallbacks.single()
        connector.releaseLocalSuggestion(old)
        val owner = submit()
        assertEquals(target, connector.matchedSuggestion(owner))
        assertNotSame(retired, connectivity.activeCallbacks.single())
        maskForQuery(target)
        val sample = connector.sampleSuggestion(owner, target, fromCallback = true)
        var attempts = 0
        connectivity.acceptBind = { ++attempts == 2 }
        onConnectorLog = {
            if (bindLogs.lastOrNull()?.contains("result=PROCESS_FALSE") == true) {
                onConnectorLog = {}
                onAnotherThread {
                    retired.onCapabilitiesChanged(target, full)
                    retired.onLost(target)
                }
                assertEquals(target, connector.matchedSuggestion(owner))
            }
        }
        assertFalse(sample.register { connector.bindVerifiedNetwork(target, wifi.ssid) })
        assertEquals(1, attempts)
        assertTrue(bindLogs.any { "RETRY_SKIPPED" in it && "evidence=redacted" in it })
        sample.rollback {}
        assertReleased()
    }

    @Test
    fun onlyStableUntrustedOffDefaultSuggestionsCanAdvertiseInternet() {
        val wifi = configuration(149, "ORA")
        val saved = connectivity.addWifi(101, wifi.ssid, trusted = true)
        connectivity.active = saved
        for (scenario in listOf("first", "retry", "unobserved", "active", "validated", "trusted", "removed")) {
            val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
            assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
            val target = connectivity.addWifi(102, wifi.ssid, trusted = false)
            val full = checkNotNull(manager.getNetworkCapabilities(target))
            shadowOf(full).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            assertTrue(connectivity.activeRequests.last().canBeSatisfiedBy(full))
            if (scenario != "unobserved") {
                connectivity.activeCallbacks.single().onAvailable(target)
                connectivity.activeCallbacks.single().onCapabilitiesChanged(target, full)
                assertEquals(target, connector.matchedSuggestion(owner))
            }
            val candidate = connector.sampleSuggestion(owner, target, fromCallback = scenario != "unobserved")
            when (scenario) {
                "active" -> connectivity.active = target
                "validated" -> shadowOf(full).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                "trusted" -> shadowOf(full).addCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
            }
            var attempts = 0
            connectivity.acceptBind = {
                attempts++
                if (scenario == "removed") shadowOf(full).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                scenario == "first" || attempts == 2
            }
            val bound = candidate.register { connector.bindVerifiedNetwork(target, wifi.ssid) }
            val success = scenario == "first" || scenario == "retry"
            assertEquals(scenario, success, bound && candidate.check(true))
            val expected =
                when (scenario) {
                    "retry" -> 2
                    "first", "removed" -> 1
                    else -> 0
                }
            assertEquals(scenario, expected, attempts)
            if (success) {
                assertEquals(target, connector.claimNetwork("stream"))
                assertEquals(saved, manager.activeNetwork)
            } else {
                candidate.rollback {}
                assertReleased()
            }
            connector.release()
            assertReleased()
            connectivity.lose(target)
            connectivity.active = saved
        }
    }

    @Test
    fun redactedSuggestionRetryUsesOnlyAFreshCompleteCallbackAfterRejection() {
        val wifi = configuration(149)
        for (scenario in listOf("fresh", "stale", "during", "lost", "conflict", "revoked", "different")) {
            val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
            assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
            val target = deliver(wifi, 102)
            val request = connectivity.activeCallbacks.single()
            val full = checkNotNull(manager.getNetworkCapabilities(target))
            val flags = ReflectionHelpers.getStaticField<Long>(NetworkCapabilities::class.java, "REDACT_FOR_ACCESS_FINE_LOCATION")
            val masked =
                WifiInfo::class.java
                    .getMethod("makeCopy", Long::class.javaPrimitiveType)
                    .invoke(full.transportInfo, flags) as WifiInfo
            assertEquals(WifiManager.UNKNOWN_SSID, masked.ssid)
            connectivity.addWifi(102, wifi.ssid, trusted = false)
            shadowOf(checkNotNull(manager.getNetworkCapabilities(target))).setTransportInfo(masked)
            val candidate = connector.sampleSuggestion(owner, target, fromCallback = true)
            bindLogs.clear()
            onConnectorLog = {
                if (bindLogs.lastOrNull()?.contains("result=PROCESS_FALSE") == true) {
                    onConnectorLog = {}
                    when (scenario) {
                        "stale", "during" -> Unit
                        "lost" -> {
                            request.onLost(target)
                            request.onCapabilitiesChanged(target, full)
                        }
                        "conflict" -> {
                            val other = connectivity.addWifi(103, "Other", trusted = false)
                            request.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(other)))
                            connectivity.lose(other)
                        }
                        "different" -> {
                            val replacement = connectivity.addWifi(103, wifi.ssid, trusted = false)
                            request.onAvailable(replacement)
                            request.onCapabilitiesChanged(replacement, full)
                        }
                        else -> {
                            request.onCapabilitiesChanged(target, full)
                            if (scenario == "revoked") shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                        }
                    }
                }
            }
            var attempts = 0
            connectivity.acceptBind = {
                if (scenario == "during") request.onCapabilitiesChanged(target, full)
                ++attempts == 2
            }
            val bound = candidate.register { connector.bindVerifiedNetwork(target, wifi.ssid) }
            val success = scenario == "fresh"
            assertEquals(scenario, success, bound && candidate.check(true))
            assertEquals(scenario, if (success) 2 else 1, attempts)
            assertEquals(success, bindLogs.any { "RETRY_BOUND" in it })
            assertEquals(scenario == "stale" || scenario == "during", bindLogs.any { "evidence=redacted" in it })
            if (!success) candidate.rollback {}
            connector.release()
            assertReleased()
            shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
            connectivity.lose(target)
            if (scenario == "different") connectivity.lose(ShadowNetwork.newInstance(103))
        }
    }

    private fun maskForQuery(target: Network): NetworkCapabilities {
        val full = checkNotNull(manager.getNetworkCapabilities(target))
        val flags = ReflectionHelpers.getStaticField<Long>(NetworkCapabilities::class.java, "REDACT_FOR_ACCESS_FINE_LOCATION")
        val original = full.transportInfo as WifiInfo
        val hidden = WifiInfo::class.java.getMethod("makeCopy", Long::class.javaPrimitiveType).invoke(original, flags) as WifiInfo
        assertEquals(WifiManager.UNKNOWN_SSID, hidden.ssid)
        assertEquals("02:00:00:00:00:00", hidden.bssid)
        assertEquals(original.frequency, hidden.frequency)
        assertEquals(original.currentSecurityType, hidden.currentSecurityType)
        val masked = NetworkCapabilities(full)
        shadowOf(masked).setTransportInfo(hidden)
        connectivity.setNetworkCapabilities(target, masked)
        assertTrue(connectivity.activeRequests.last().canBeSatisfiedBy(masked))
        return masked
    }

    private enum class SelectionChange { NONE, BEFORE_RETRY, DURING_REGISTRATION, SWITCH_BACK, BEFORE_PUBLICATION }

    @Test
    fun suggestionBestChangedBeforeRetry() = checkBestChange(SelectionChange.BEFORE_RETRY)

    @Test
    fun suggestionBestChangedAfterRetry() = checkBestChange(SelectionChange.DURING_REGISTRATION)

    @Test
    fun suggestionBestUnchangedAllowsRetry() = checkBestChange(SelectionChange.NONE)

    @Test
    fun suggestionBestSwitchBackCannotReviveTheOldSample() = checkBestChange(SelectionChange.SWITCH_BACK)

    @Test
    fun suggestionBestChangedBeforePublicationWithoutLossOrCapabilities() = checkBestChange(SelectionChange.BEFORE_PUBLICATION)

    @Test
    fun suggestionBestLostRequiresReselectionBeforeLateCapabilitiesCanMatch() {
        val wifi = configuration(149)
        val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
        val previous = deliver(wifi, 102)
        val request = connectivity.activeCallbacks.single()
        val replacement = deliver(wifi, 103)
        request.onLost(replacement)
        for (late in listOf(previous, replacement)) {
            request.onCapabilitiesChanged(late, checkNotNull(manager.getNetworkCapabilities(late)))
            assertNull(connector.matchedSuggestion(owner))
        }
        request.onAvailable(previous)
        request.onCapabilitiesChanged(previous, checkNotNull(manager.getNetworkCapabilities(previous)))
        assertEquals(previous, connector.matchedSuggestion(owner))
    }

    @Test
    fun suggestionBestChangedBeforeFirstCallIgnoresLateCapabilitiesAndLoss() {
        val wifi = configuration(149)
        connectivity.acceptBind = { error("obsolete selection") }
        val result =
            whileWaitingForLock(wifi) { previous ->
                val request = connectivity.activeCallbacks.single()
                val replacement = connectivity.addWifi(103, wifi.ssid, trusted = false, frequency = 5745)
                request.onAvailable(replacement)
                request.onCapabilitiesChanged(replacement, checkNotNull(manager.getNetworkCapabilities(replacement)))
                request.onCapabilitiesChanged(previous, checkNotNull(manager.getNetworkCapabilities(previous)))
                request.onLost(previous)
                assertEquals(replacement, connector.currentWifiNetwork())
            }
        assertRetryable(wifi, result)
    }

    private fun checkBestChange(change: SelectionChange) {
        val wifi = configuration(149)
        lateinit var target: Network
        lateinit var active: ConnectivityManager.NetworkCallback
        lateinit var full: NetworkCapabilities
        var attempts = 0
        var switched = false

        fun switchBest() {
            val saved = connectivity.addWifi(103, "Office", trusted = true)
            connectivity.active = saved
            val other = checkNotNull(manager.getNetworkCapabilities(saved))
            shadowOf(other).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            assertTrue(connectivity.activeRequests.single().canBeSatisfiedBy(other))
            onAnotherThread {
                active.onAvailable(saved)
                if (change != SelectionChange.BEFORE_PUBLICATION) active.onCapabilitiesChanged(saved, other)
                if (change == SelectionChange.SWITCH_BACK) {
                    active.onAvailable(target)
                    active.onCapabilitiesChanged(target, full)
                }
            }
            switched = true
        }
        onSleep = {
            active = connectivity.activeCallbacks.single()
            target = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 5745)
            full = checkNotNull(manager.getNetworkCapabilities(target))
            shadowOf(full).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            assertTrue(connectivity.activeRequests.single().canBeSatisfiedBy(full))
            active.onAvailable(target)
            active.onCapabilitiesChanged(target, full)
            maskForQuery(target)
        }
        onConnectorLog = {
            if (bindLogs.lastOrNull()?.contains("result=PROCESS_FALSE") == true) {
                onConnectorLog = {}
                active.onCapabilitiesChanged(target, full)
                if (change == SelectionChange.BEFORE_RETRY || change == SelectionChange.SWITCH_BACK) switchBest()
            }
        }
        connectivity.onPassiveRegistration = {
            if (change == SelectionChange.DURING_REGISTRATION && manager.boundNetworkForProcess != null && !switched) switchBest()
        }
        onAnnounce = { if (change == SelectionChange.BEFORE_PUBLICATION) switchBest() }
        handoffChoice = {
            assertTrue(it.title in listOf(R.string.sc_no_shizuku_wifi_title.toString(), R.string.sc_join_failed_title.toString()))
            null
        }
        connectivity.acceptBind = {
            assertEquals(target, it)
            ++attempts == 2
        }
        val outcome = start(wifi).getNow(null)
        assertEquals(change != SelectionChange.NONE, switched)
        if (switched) {
            assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, outcome)
            assertEquals(if (change == SelectionChange.BEFORE_RETRY || change == SelectionChange.SWITCH_BACK) 1 else 2, attempts)
            assertEquals(if (change == SelectionChange.BEFORE_PUBLICATION) 1 else 0, announcements)
            assertEquals(ShadowNetwork.newInstance(103), manager.activeNetwork)
            assertFalse(bindLogs.any { "RETRY_BOUND" in it })
            assertReleased()
        } else {
            assertEquals(EarlyWifiJoinResult.JOINED, outcome)
            assertEquals(2, attempts)
            assertEquals(1, announcements)
            assertEquals(target, manager.boundNetworkForProcess)
            assertTrue(bindLogs.any { "RETRY_BOUND" in it })
        }
    }

    private enum class FirstEvidence { PASSIVE_ONLY, PASSIVE_FIRST, ACTIVE_FIRST, WEAK_UPDATE, STALE_RETRY, FRESH_RETRY }

    @Test
    fun suggestionIdentityMaskedPassiveEvidence() = checkFirstEvidence(FirstEvidence.PASSIVE_ONLY)

    @Test
    fun suggestionIdentitySdkPassiveFirst() = checkFirstEvidence(FirstEvidence.PASSIVE_FIRST)

    @Test
    fun suggestionIdentitySdkActiveFirst() = checkFirstEvidence(FirstEvidence.ACTIVE_FIRST)

    @Test
    fun suggestionIdentityIncompleteActiveUpdateCannotEraseIndependentEvidence() = checkFirstEvidence(FirstEvidence.WEAK_UPDATE)

    @Test
    fun suggestionIdentityPassiveMatchCannotAuthorizeARedactedRetry() = checkFirstEvidence(FirstEvidence.STALE_RETRY)

    @Test
    fun suggestionIdentityFreshActiveMatchAfterPassiveFirstAllowsRetry() = checkFirstEvidence(FirstEvidence.FRESH_RETRY)

    private fun checkFirstEvidence(evidence: FirstEvidence) {
        val wifi = configuration(149, "another-brand")
        val retry = evidence == FirstEvidence.STALE_RETRY || evidence == FirstEvidence.FRESH_RETRY
        var attempts = 0
        onSleep = {
            val target = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 5745)
            val full = checkNotNull(manager.getNetworkCapabilities(target))
            val masked = maskForQuery(target)
            val active = connectivity.activeCallbacks.single()
            if (evidence != FirstEvidence.PASSIVE_ONLY) {
                active.onAvailable(target)
                active.onCapabilitiesChanged(target, if (evidence == FirstEvidence.ACTIVE_FIRST) full else masked)
            }
            connectivity.acceptBind = {
                attempts++
                if (evidence == FirstEvidence.WEAK_UPDATE) onAnotherThread { active.onCapabilitiesChanged(target, masked) }
                !retry || attempts == 2
            }
            onConnectorLog = {
                val last = bindLogs.lastOrNull().orEmpty()
                if (evidence == FirstEvidence.PASSIVE_FIRST &&
                    "BIND_INVALIDATED" in last ||
                    evidence == FirstEvidence.FRESH_RETRY &&
                    "PROCESS_FALSE" in last
                ) {
                    onConnectorLog = {}
                    onAnotherThread { active.onCapabilitiesChanged(target, full) }
                }
            }
        }
        val outcome = start(wifi).getNow(null)
        if (evidence == FirstEvidence.STALE_RETRY) {
            assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, outcome)
            assertEquals(1, attempts)
            assertTrue(bindLogs.any { "RETRY_SKIPPED" in it && "evidence=redacted" in it })
            assertReleased()
        } else {
            assertEquals(EarlyWifiJoinResult.JOINED, outcome)
            assertEquals(if (retry) 2 else 1, attempts)
            assertEquals(1, announcements)
            assertEquals(ShadowNetwork.newInstance(102), manager.boundNetworkForProcess)
            assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        }
    }

    @Test
    fun suggestionIdentityRechecksWeakPrewarmEvidenceWhenTheOwnerArrives() {
        val wifi = configuration(149)
        for (signal in listOf("missingBand", "missingSecurity", "wrongBand", "wrongSecurity")) {
            assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true))
            val target = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 5745)
            val weak =
                connectivity.addWifi(
                    103,
                    wifi.ssid,
                    trusted = false,
                    frequency =
                        if (signal == "missingBand") {
                            0
                        } else if (signal == "wrongBand") {
                            2412
                        } else {
                            5745
                        },
                    security =
                        when (signal) {
                            "missingSecurity" -> WifiInfo.SECURITY_TYPE_UNKNOWN
                            "wrongSecurity" -> WifiInfo.SECURITY_TYPE_OPEN
                            else -> WifiInfo.SECURITY_TYPE_PSK
                        },
                )
            val active = connectivity.activeCallbacks.single()
            active.onAvailable(target)
            active.onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(weak)))
            connectivity.lose(weak)
            maskForQuery(target)
            val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
            assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
            assertSame(active, connectivity.activeCallbacks.single())
            assertEquals(target, connector.verifiedWifiNetwork(wifi.ssid))
            val sample = connector.sampleSuggestion(owner, target, fromCallback = false)
            var calls = 0
            connectivity.acceptBind = { ++calls == 1 }
            val bound = sample.check(false) && sample.register { connector.bindVerifiedNetwork(target, wifi.ssid) }
            val eligible = signal.startsWith("missing")
            assertEquals(signal, eligible, bound && sample.check(true))
            assertEquals(signal, if (eligible) 1 else 0, calls)
            sample.rollback {}
            connector.release()
            assertReleased()
            connectivity.lose(target)
        }
    }

    @Test
    fun suggestionIdentityKeepsTheSelectedHandleWhenAnotherSameNameNetworkIsVisible() {
        val wifi = configuration(149)
        lateinit var selected: Network
        var observed = false
        onSleep = {
            connectivity.addWifi(101, wifi.ssid, trusted = false, frequency = 2412)
            selected = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 5745)
            val masked = maskForQuery(selected)
            val request = connectivity.activeCallbacks.single()
            request.onAvailable(selected)
            request.onCapabilitiesChanged(selected, masked)
            connectivity.onPassiveRegistration = {
                if (!observed) {
                    observed = true
                    connectivity.registeredPassiveCallbacks.last().onCapabilitiesChanged(selected, masked)
                }
            }
        }
        assertEquals(EarlyWifiJoinResult.JOINED, start(wifi).getNow(null))
        assertTrue(observed)
        assertEquals(selected, manager.boundNetworkForProcess)
        assertEquals(1, announcements)
    }

    @Test
    fun suggestionIdentityRequiresThePinnedAddressInTheIndependentObservation() {
        val wifi = configuration(149)
        val pinned = "02:00:00:00:00:11"
        val scan =
            ScanResult().apply {
                ReflectionHelpers.setField(this, "wifiSsid", WifiSsid.fromBytes(wifi.ssid.toByteArray()))
                BSSID = pinned
                frequency = 5745
                capabilities = "[WPA2-PSK-CCMP][ESS]"
                timestamp = SystemClock.elapsedRealtimeNanos() / 1_000L
            }
        shadowOf(application.getSystemService(WifiManager::class.java)).setScanResults(listOf(scan))
        for (address in listOf("02:00:00:00:00:22", "02:00:00:00:00:00", pinned)) {
            val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
            assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
            val target = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 5745, bssid = address)
            val masked = maskForQuery(target)
            val active = connectivity.activeCallbacks.single()
            active.onAvailable(target)
            active.onCapabilitiesChanged(target, masked)
            assertEquals(target, connector.verifiedWifiNetwork(wifi.ssid))
            val sample = connector.sampleSuggestion(owner, target, fromCallback = false)
            var calls = 0
            connectivity.acceptBind = { ++calls == 1 }
            val bound = sample.register { connector.bindVerifiedNetwork(target, wifi.ssid) }
            assertEquals(address == pinned, bound && sample.check(true))
            assertEquals(if (address == pinned) 1 else 0, calls)
            sample.rollback {}
            connector.release()
            assertReleased()
            connectivity.lose(target)
        }
    }

    @Test
    fun suggestionIdentityIndependentEvidenceCannotOverrideConflictLossOrTransfer() {
        val wifi = configuration(149)
        for (event in listOf("name", "security", "band", "trust", "internet", "loss", "owner", "permission", "missing")) {
            fun submit(): CarWifiLink.SuggestionOwner {
                val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
                assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
                return owner
            }
            val original = submit()
            val target = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 5745)
            val masked = maskForQuery(target)
            val active = connectivity.activeCallbacks.single()
            active.onAvailable(target)
            active.onCapabilitiesChanged(target, masked)
            assertEquals(target, connector.verifiedWifiNetwork(wifi.ssid))
            val owner = if (event == "owner") submit() else original
            when (event) {
                "owner" -> assertFalse(connector.ownsSuggestion(original))
                "permission" -> shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                "loss" -> active.onLost(target)
                "missing" -> {
                    val weak = NetworkCapabilities(masked)
                    shadowOf(weak).setTransportInfo(WifiInfo.Builder().build())
                    active.onCapabilitiesChanged(target, weak)
                }
                else -> {
                    val other =
                        connectivity.addWifi(
                            103,
                            if (event == "name") "Other" else wifi.ssid,
                            trusted = event == "trust",
                            frequency = if (event == "band") 2412 else 5745,
                            security = if (event == "security") WifiInfo.SECURITY_TYPE_OPEN else WifiInfo.SECURITY_TYPE_PSK,
                        )
                    val conflict = checkNotNull(manager.getNetworkCapabilities(other))
                    if (event == "internet") shadowOf(conflict).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    active.onCapabilitiesChanged(target, conflict)
                    connectivity.lose(other)
                }
            }
            val sample = connector.sampleSuggestion(owner, target, fromCallback = false)
            var calls = 0
            connectivity.acceptBind = { ++calls == 1 }
            val bound = sample.check(false) && sample.register { connector.bindVerifiedNetwork(target, wifi.ssid) }
            assertEquals(event, event == "missing", bound && sample.check(true))
            assertEquals(event, if (event == "missing") 1 else 0, calls)
            sample.rollback {}
            connector.release()
            assertReleased()
            shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
            connectivity.lose(target)
        }
    }

    @Test
    fun lossBeforeListenerInstallationRetiresOnlyTheOriginalSuggestion() {
        val wifi = configuration(149)
        for (replacement in listOf(false, true)) {
            val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
            assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
            val target = deliver(wifi, 102)
            val request = connectivity.activeCallbacks.single()
            val candidate = connector.sampleSuggestion(owner, target, fromCallback = true)
            var cleanup = AutoCloseable {}
            val guard = HandoffWifiGuard()
            val bound =
                candidate.register {
                    guard.bind(
                        isCancelled = { !candidate.check(false) },
                        connect = {
                            connector.bindVerifiedNetwork(target, wifi.ssid, false) {
                                cleanup = it
                                onAnotherThread { request.onLost(target) }
                                if (replacement) {
                                    assertTrue(connector.bindVerifiedNetwork(target, wifi.ssid))
                                    assertEquals(target, connector.claimNetwork("next"))
                                }
                            }
                        },
                        release = { cleanup.close() },
                        onBound = { error("lost before installation") },
                    )
                }
            assertFalse(bound)
            repeat(2) { candidate.rollback {} }
            if (replacement) {
                assertEquals(target, connector.networkFor("next"))
                assertEquals(target, manager.boundNetworkForProcess)
                assertEquals(2, connectivity.listenerCount)
            } else {
                assertTrue(connectivity.activeCallbacks.isEmpty())
                assertNull(connector.claimNetwork("late"))
                assertReleased()
            }
            connector.release()
            connectivity.lose(target)
        }
    }

    @Test
    fun suggestionFirstBindRejectsTrustBeforeListenerRegistration() {
        val wifi = configuration(149, "BMW")
        var registrations = 0
        arrangeDelivery(wifi, duringRegistration = { registrations++ })
        connectivity.acceptBind = {
            connectivity.addWifi(102, wifi.ssid, trusted = true, frequency = 5745)
            true
        }
        assertRetryable(wifi, start(wifi))
        assertEquals(0, registrations)
        assertEquals(listOf("WiFi: network-bind path=verified result=BIND_INVALIDATED reason=TRUSTED"), bindLogs)
    }

    @Test
    fun suggestionFirstBindRejectsDefaultRouteDuringDeferredDelivery() {
        val wifi = configuration(149, "ORA")
        arrangeDelivery(wifi)
        onAnnounce = { connectivity.active = checkNotNull(connector.currentNetwork) }
        assertRetryable(wifi, start(wifi), expectedAnnouncements = 1)
        assertTrue("WiFi: network-bind path=verified result=BIND_INVALIDATED reason=ACTIVE" in bindLogs)
        assertFalse(bindLogs.any { "RETRY_" in it })
    }

    @Test
    fun suggestionFirstBindChecksFinalPublicationAndProtectsTheNextOwner() {
        val wifi = configuration(149)
        val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
        val target = deliver(wifi, 102)
        val candidate = connector.sampleSuggestion(owner, target, fromCallback = true)
        assertTrue(candidate.register { connector.bindVerifiedNetwork(target, wifi.ssid) })
        assertTrue(candidate.check(false))
        connectivity.active = target
        assertNull(connector.claimNetwork("stale"))
        assertFalse(candidate.check(true))
        assertTrue(connector.bindVerifiedNetwork(target, wifi.ssid))
        assertEquals(target, connector.claimNetwork("next"))
        candidate.rollback { error("The first owner cannot release the new listener") }
        assertEquals(target, connector.networkFor("next"))
        assertEquals(target, manager.boundNetworkForProcess)
        connector.release()
        assertReleased()
    }

    @Test
    fun suggestionFirstBindKeepsTheMatchingCallbackWhenOnlyTheLiveNameIsMasked() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        connectivity.acceptBind = {
            connectivity.addWifi(102, WifiManager.UNKNOWN_SSID, trusted = false, frequency = 5745)
            true
        }
        assertEquals(EarlyWifiJoinResult.JOINED, start(wifi).getNow(null))
        assertEquals(1, announcements)
        assertEquals(manager.boundNetworkForProcess, checkNotNull(connector.reusableNetwork))
    }

    @Test
    fun suggestionFirstBindKeepsAnEligibleClaimAndDoesNotRetry() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        var attempts = 0
        connectivity.acceptBind = { ++attempts == 1 }
        afterBind = { target -> assertEquals(target, connector.claimNetwork("early")) }
        assertEquals(EarlyWifiJoinResult.JOINED, start(wifi).getNow(null))
        assertEquals(1, attempts)
        assertEquals(1, announcements)
        assertTrue(bindLogs.isEmpty())
        val accepted = checkNotNull(connector.networkFor("early"))
        assertEquals(accepted, connector.reusableNetwork)
        assertEquals(accepted, manager.boundNetworkForProcess)
    }

    @Test
    fun suggestionRetryCannotPublishIfTheNetworkBecomesTrustedDuringTheSecondCall() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        var attempts = 0
        connectivity.acceptBind = {
            if (++attempts == 2) connectivity.addWifi(102, wifi.ssid, trusted = true, frequency = 5745)
            attempts > 1
        }
        assertRetryable(wifi, start(wifi))
        assertEquals(2, attempts)
        assertInvalidatedRetry("TRUSTED")
    }

    @Test
    fun suggestionRetryCannotPublishIfRegistrationLosesTheSuggestion() {
        val wifi = configuration(149)
        arrangeDelivery(wifi, duringRegistration = ::loseSuggestionOnly)
        var attempts = 0
        connectivity.acceptBind = { ++attempts == 2 }
        assertRetryable(wifi, start(wifi))
        assertEquals(2, attempts)
        assertInvalidatedRetry("SUGGESTION_CHANGED")
    }

    @Test
    fun suggestionRetryCannotAnnounceAnInternetCapableCandidateAfterRegistration() {
        val wifi = configuration(149, "BMW")
        arrangeDelivery(wifi)
        var attempts = 0
        connectivity.acceptBind = { ++attempts == 2 }
        afterBind = { target ->
            shadowOf(checkNotNull(manager.getNetworkCapabilities(target))).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        assertRetryable(wifi, start(wifi))
        assertEquals(2, attempts)
        assertInvalidatedRetry("INTERNET")
    }

    @Test
    fun suggestionRetryRechecksTheDefaultRouteBeforeDeferredPublication() {
        val wifi = configuration(149, "ORA")
        arrangeDelivery(wifi)
        var attempts = 0
        connectivity.acceptBind = { ++attempts == 2 }
        onAnnounce = { connectivity.active = checkNotNull(connector.currentNetwork) }
        assertRetryable(wifi, start(wifi), expectedAnnouncements = 1)
        assertEquals(2, attempts)
        assertInvalidatedRetry("ACTIVE")
    }

    @Test
    fun suggestionRetryValidatesInsideTheFinalCommitAndKeepsANewerOwner() {
        val wifi = configuration(149)
        val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
        val target = deliver(wifi, 102)
        val candidate = connector.sampleSuggestion(owner, target, fromCallback = true)
        var attempts = 0
        connectivity.acceptBind = { ++attempts >= 2 }
        assertTrue(candidate.register { connector.bindVerifiedNetwork(target, wifi.ssid) })
        assertTrue(candidate.check(false))
        assertNull(connector.claimNetwork("provisional"))
        assertNull(connector.reusableNetwork)
        assertEquals(target, manager.boundNetworkForProcess)
        connectivity.active = target
        assertFalse(candidate.check(true))
        assertInvalidatedRetry("ACTIVE")
        assertTrue(connector.bindVerifiedNetwork(target, wifi.ssid))
        assertEquals(target, connector.claimNetwork("next"))
        candidate.rollback { error("old candidate must not own cleanup") }
        assertEquals(target, connector.networkFor("next"))
        assertEquals(target, manager.boundNetworkForProcess)
        connector.release()
        assertReleased()
    }

    @Test
    fun suggestionRetryCancelledDuringTheSecondCallRollsBackWithoutPublishing() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        var attempts = 0
        connectivity.acceptBind = {
            if (++attempts == 2) cancelled = true
            attempts == 2
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        assertEquals(2, attempts)
        assertEquals(0, announcements)
        assertReleased()
        assertInvalidatedRetry("CANCELLED")
    }

    @Test
    fun suggestionRetrySkippedOnRevokedAccessUsesAFixedReason() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        connectivity.acceptBind = {
            shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
            false
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        assertEquals("WiFi: network-bind path=verified result=RETRY_SKIPPED reason=ACCESS_REVOKED", bindLogs.last())
        assertReleased()
    }

    private fun assertInvalidatedRetry(reason: String) {
        assertFalse(bindLogs.toString(), bindLogs.any { "RETRY_BOUND" in it })
        assertTrue(bindLogs.toString(), "WiFi: network-bind path=verified result=RETRY_INVALIDATED reason=$reason" in bindLogs)
    }

    private fun assertLossAfterGuard(
        channel: Int,
        late: Boolean = false,
    ) {
        val wifi = configuration(channel)
        arrangeDelivery(wifi, late)
        afterBind = ::loseSuggestionOnly
        assertRetryable(wifi, start(wifi))
    }

    @Test
    fun channelZeroLossAfterGuardDoesNotTurnIntoSuccessWithoutAnAnswer() {
        assertLossAfterGuard(0)
    }

    @Test
    fun knownChannelLossAfterGuardDoesNotTurnIntoSuccessWithoutAnAnswer() {
        assertLossAfterGuard(149)
    }

    @Test
    fun lateChannelZeroLossAfterGuardDoesNotTurnIntoSuccessWithoutAnAnswer() {
        assertLossAfterGuard(0, late = true)
    }

    @Test
    fun lateKnownChannelLossAfterGuardDoesNotTurnIntoSuccessWithoutAnAnswer() {
        assertLossAfterGuard(149, late = true)
    }

    @Test
    fun retryAfterGuardLossStartsANewRequestAndAnnouncesOnlyTheNewHandle() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        response = WifiPromptAnswer.POSITIVE
        afterBind = { target ->
            afterBind = {}
            loseSuggestionOnly(target)
            onPrompt = {
                assertReleased()
                connectivity.lose(target)
            }
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.JOINED, first.getNow(null))
        assertEquals(1, prompts)
        assertEquals(2, connectivity.activeRequests.size)
        assertEquals(1, announcements)
        assertEquals(2, connectivity.listenerCount)
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
    }

    @Test
    fun dismissalAfterGuardLossReleasesBothListenersAndStops() {
        val wifi = configuration(0)
        arrangeDelivery(wifi)
        afterBind = ::loseSuggestionOnly
        response = WifiPromptAnswer.DISMISSED
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(1, prompts)
        assertSame(first, reserve(wifi.copy(), automatic = true))
        assertReleased()
    }

    @Test
    fun fullLossDuringSuccessLogDoesNotReannounceAnOldHandle() {
        val wifi = configuration(149)
        arrangeDelivery(wifi, late = true)
        onSuccessLog = { connectivity.lose(checkNotNull(connector.currentNetwork)) }
        assertRetryable(wifi, start(wifi))
        assertEquals(1, losses)
    }

    @Test
    fun suggestionLossDuringReannouncementCannotBePublishedAsJoined() {
        val wifi = configuration(0)
        arrangeDelivery(wifi)
        onAnnounce = { loseSuggestionOnly(checkNotNull(connector.currentNetwork)) }
        assertRetryable(wifi, start(wifi), expectedAnnouncements = 1)
    }

    @Test
    fun suggestionLossAfterUnlockBeforePublishingTheResultCannotReportJoined() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        onAnnounce = {
            onCheck = {
                if (!Thread.holdsLock(bindingLock)) {
                    onCheck = {}
                    loseSuggestionOnly(checkNotNull(connector.currentNetwork))
                }
            }
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, first.getNow(null))
        assertEquals(1, announcements)
        assertEquals(1, connectivity.activeRequests.size)
        assertReleased()
        assertNotSame(first, reserve(wifi.copy(), automatic = true))
    }

    private fun beforePublication(
        wifi: WifiConfiguration,
        late: Boolean = false,
        action: (Network) -> Unit,
    ): CompletableFuture<EarlyWifiJoinResult> {
        val finished = CompletableFuture<Unit>()
        arrangeDelivery(wifi, late)
        onAnnounce = {
            onCheck = {
                if (!Thread.holdsLock(bindingLock)) {
                    onCheck = {}
                    onAnnounce = {}
                    onSleep = {}
                    connectivity.onPassiveRegistration = null
                    val provisional = checkNotNull(manager.boundNetworkForProcess)
                    assertEquals(2, connectivity.listenerCount)
                    thread {
                        runCatching { action(provisional) }.fold(finished::complete, finished::completeExceptionally)
                    }
                    finished.get(5, TimeUnit.SECONDS)
                }
            }
        }
        return start(wifi).also { assertTrue(finished.isDone) }
    }

    private fun quotedEndpoint(wifi: WifiConfiguration): CarPlayEndpoint {
        val binding = checkNotNull(wifi.observation).binding
        val cache = WifiCredentialCache()
        assertTrue(cache.remember(binding, wifi))
        assertSame(wifi, cache.lookup(binding, wifi.ssid))
        val endpoint = checkNotNull(credentiallessEndpoint("\"${wifi.ssid}\"")).copy(observation = wifi.observation)
        assertFalse(endpoint.hasCompleteWifiCredentials)
        val lookup =
            SessionController.resolveHandoffCacheLookup(
                false,
                endpoint.wifiCredentialSource,
                { cache.lookup(binding, endpoint.ssid) },
                { error("unexpected endpoint lookup") },
            )
        assertNull(lookup.configuration)
        return endpoint
    }

    private fun handoffKnownName(
        wifi: WifiConfiguration,
        results: MutableList<Boolean>,
        afterVerification: (Network) -> Unit = {},
    ) {
        val endpoint = quotedEndpoint(wifi)
        assertTrue(joiner.liveWifiMatches(endpoint.ssid) == true)
        verifyNetwork = { name -> controllerVerifiedNetwork(name)?.also(afterVerification) }
        handoffCurrent(wifi.copy(ssid = endpoint.ssid), null, results, source = CarWifiHandoffSource.KNOWN_SSID)
    }

    private fun controllerVerifiedNetwork(name: String): Network? =
        controller
            .getDeclaredMethod("verifiedWifiNetworkFor", String::class.java)
            .apply { isAccessible = true }
            .invoke(SessionController, name) as Network?

    private fun whileRetiringSuggestion(
        wifi: WifiConfiguration,
        late: Boolean,
        results: MutableList<Boolean>,
        action: (Network, () -> Unit, () -> Unit) -> Unit,
    ) {
        val gate = ReflectionHelpers.getField<WifiSuggestionMutationGate>(connector, "suggestionMutationGate")
        val retiring = Thread.currentThread()
        val held = CountDownLatch(1)
        val completed = CompletableFuture<Unit>()
        lateinit var queued: () -> Unit
        val first =
            beforePublication(wifi, late) { target ->
                val oldListener = connectivity.registeredPassiveCallbacks.last()
                schedule = { queued = it }
                handoffKnownName(wifi, results)
                thread {
                    runCatching {
                        gate.run {
                            held.countDown()
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (retiring.state != Thread.State.BLOCKED ||
                                retiring.stackTrace.none { it.methodName == "releaseUnboundSuggestion" }
                            ) {
                                check(System.nanoTime() < deadline)
                                Thread.yield()
                            }
                            assertNull(manager.boundNetworkForProcess)
                            assertEquals(1, connectivity.listenerCount)
                            onAnotherThread { action(target, queued) { oldListener.onLost(target) } }
                        }
                    }.fold(completed::complete, completed::completeExceptionally)
                }
                assertTrue(held.await(5, TimeUnit.SECONDS))
            }
        completed.get(5, TimeUnit.SECONDS)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
    }

    private fun assertLateKnownOwnership(
        channel: Int,
        late: Boolean,
        claimed: Boolean,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        lateinit var selected: Network
        lateinit var delayedLoss: () -> Unit
        whileRetiringSuggestion(wifi, late, results) { target, queued, lose ->
            selected = target
            delayedLoss = lose
            queued()
            assertEquals(listOf(true), results)
            assertEquals(2, connectivity.listenerCount)
            if (claimed) assertEquals(target, connector.claimNetwork("known"))
        }
        assertEquals(1, connectivity.activeCallbacks.size)
        delayedLoss()
        assertEquals(selected, connector.reusableNetwork)
        assertEquals(selected, manager.boundNetworkForProcess)
        if (claimed) assertEquals(selected, connector.networkFor("known"))
        assertEquals(1, connectivity.activeCallbacks.size)
        assertEquals(2, connectivity.listenerCount)
        assertEquals(0, losses)
    }

    @Test
    fun knownOwnershipOnZero() = assertLateKnownOwnership(0, false, false)

    @Test
    fun knownOwnershipOnKnown() = assertLateKnownOwnership(149, false, false)

    @Test
    fun knownOwnershipOnLateZero() = assertLateKnownOwnership(0, true, false)

    @Test
    fun knownOwnershipOnLateKnown() = assertLateKnownOwnership(149, true, false)

    @Test
    fun knownOwnershipOnClaimedZero() = assertLateKnownOwnership(0, false, true)

    @Test
    fun knownOwnershipOnClaimedKnown() = assertLateKnownOwnership(149, false, true)

    @Test
    fun knownOwnershipOnClaimedLateZero() = assertLateKnownOwnership(0, true, true)

    @Test
    fun knownOwnershipOnClaimedLateKnown() = assertLateKnownOwnership(149, true, true)

    private fun assertUpdatedSuggestionHandoff(lostAfterDelivery: Boolean) {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        lateinit var updated: Network
        whileRetiringSuggestion(wifi, true, results) { original, queued, lose ->
            updated = deliver(wifi, 103)
            assertFalse(original == updated)
            queued()
            assertEquals(listOf(true), results)
            assertEquals(updated, connector.claimNetwork("updated"))
            lose()
            if (lostAfterDelivery) loseSuggestionOnly(updated)
        }
        assertEquals(updated, connector.networkFor("updated"))
        assertEquals(updated, manager.boundNetworkForProcess)
        assertEquals(1, connectivity.activeCallbacks.size)
        assertEquals(2, connectivity.listenerCount)
    }

    @Test
    fun knownOwnershipKeepsTheSameRequestOnANewHandle() = assertUpdatedSuggestionHandoff(false)

    @Test
    fun knownOwnershipKeepsANewConsumerAfterLateSuggestionLoss() = assertUpdatedSuggestionHandoff(true)

    private enum class NextConfirmation {
        NONE,
        QUEUED,
        CANCELLED,
        DELIVERED,
        CLAIMED,
    }

    private fun assertNewHandleConfirmation(next: NextConfirmation) {
        val wifi = configuration(0)
        val firstResults = mutableListOf<Boolean>()
        val nextResults = mutableListOf<Boolean>()
        lateinit var previous: Network
        lateinit var finishPrevious: () -> Unit
        lateinit var finishNext: () -> Unit
        arrangeDelivery(wifi) { target ->
            previous = target
            onAnotherThread {
                schedule = { finishPrevious = it }
                confirmMatchedNetwork(wifi, target, firstResults)
            }
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        loseSuggestionOnly(previous)
        val updated = deliver(wifi, 103)
        if (next != NextConfirmation.NONE) {
            schedule = { finishNext = it }
            confirmMatchedNetwork(wifi, updated, nextResults)
            if (next != NextConfirmation.QUEUED) {
                cancelled = next == NextConfirmation.CANCELLED
                finishNext()
                assertEquals(listOf(!cancelled), nextResults)
            }
            if (next == NextConfirmation.CLAIMED) assertEquals(updated, connector.claimNetwork("updated"))
        }
        assertEquals(1, connectivity.activeCallbacks.size)
        finishPrevious()
        assertEquals(listOf(false), firstResults)
        if (next == NextConfirmation.NONE || next == NextConfirmation.CANCELLED) {
            assertReleased()
            return
        }
        if (next == NextConfirmation.QUEUED) {
            assertEquals(1, connectivity.listenerCount)
            finishNext()
        }
        assertEquals(listOf(true), nextResults)
        assertEquals(updated, connector.reusableNetwork)
        if (next == NextConfirmation.CLAIMED) assertEquals(updated, connector.networkFor("updated"))
        assertEquals(1, connectivity.activeCallbacks.size)
        assertEquals(2, connectivity.listenerCount)
    }

    @Test
    fun newHandleConfirmationKeepsAnUnclaimedDelivery() = assertNewHandleConfirmation(NextConfirmation.DELIVERED)

    @Test
    fun newHandleConfirmationKeepsAClaimedDelivery() = assertNewHandleConfirmation(NextConfirmation.CLAIMED)

    @Test
    fun newHandleConfirmationKeepsAnotherReservation() = assertNewHandleConfirmation(NextConfirmation.QUEUED)

    @Test
    fun newHandleConfirmationRetiresWhenNobodyTakesOver() = assertNewHandleConfirmation(NextConfirmation.NONE)

    @Test
    fun newHandleConfirmationRetiresWhenTheNewConfirmationIsCancelled() = assertNewHandleConfirmation(NextConfirmation.CANCELLED)

    @Test
    fun knownOwnershipReleasesAReservationInvalidatedByRetiredListenerLoss() {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        lateinit var delayedLoss: () -> Unit
        lateinit var pending: () -> Unit
        whileRetiringSuggestion(wifi, true, results) { target, queued, lose ->
            delayedLoss = lose
            schedule = { pending = it }
            confirmMatchedNetwork(wifi, target, results)
            queued()
            assertEquals(listOf(false), results)
        }
        assertEquals(1, connectivity.listenerCount)
        delayedLoss()
        pending()
        assertEquals(listOf(false, false), results)
        assertNull(connector.claimNetwork("expired"))
        assertReleased()
    }

    @Test
    fun knownOwnershipCannotUseAnAlreadyRetiredSuggestion() {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        val first =
            beforePublication(wifi) {
                schedule = { queued = it }
                handoffKnownName(wifi, results)
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertReleased()
        queued()
        assertEquals(listOf(false), results)
        assertReleased()
    }

    private fun assertOverlappingReservations(queuedFirst: Boolean) {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        val first =
            whileWaitingForLock(wifi) { target ->
                val other = checkNotNull(connector.confirmNetwork())
                if (!queuedFirst) other.reserve()
                schedule = { queued = it }
                confirmMatchedNetwork(wifi, target, results)
                if (queuedFirst) other.reserve()
                other.rollback {}
                assertEquals(1, connectivity.activeCallbacks.size)
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        queued()
        assertEquals(listOf(true), results)
        assertEquals(2, connectivity.listenerCount)
        assertTrue(connector.claimNetwork("accepted") != null)
    }

    @Test
    fun knownOwnershipKeepsAnEarlierQueuedConfirmation() = assertOverlappingReservations(true)

    @Test
    fun knownOwnershipKeepsALaterQueuedConfirmation() = assertOverlappingReservations(false)

    @Test
    fun unsampledVerificationCancelledBeforeGuardCleansTheRequest() {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        arrangeDelivery(wifi) {
            connectivity.onPassiveRegistration = null
            onAnotherThread { handoffKnownName(wifi, results) { cancelled = true } }
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        assertTrue(cancelled)
        assertEquals(listOf(false), results)
        assertReleased()
    }

    private enum class VerifiedEntry {
        KNOWN,
        WAIT_KNOWN,
        WAIT_MANUAL,
    }

    private fun assertUnsampledVerification(
        channel: Int,
        late: Boolean,
        lost: Boolean = true,
        entry: VerifiedEntry = VerifiedEntry.KNOWN,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        var verified = false
        arrangeDelivery(wifi, late) { target ->
            connectivity.onPassiveRegistration = null
            onAnotherThread {
                val checkNetwork = { network: Network ->
                    assertEquals(target, network)
                    verified = true
                    if (lost) loseSuggestionOnly(target)
                }
                verifyNetwork = { name -> controllerVerifiedNetwork(name)?.also(checkNetwork) }
                when (entry) {
                    VerifiedEntry.KNOWN -> handoffKnownName(wifi, results, checkNetwork)
                    VerifiedEntry.WAIT_KNOWN -> joiner.waitForKnownWifiThenContinue(wifi.ssid, "test", null, { false }) { results += it }
                    VerifiedEntry.WAIT_MANUAL -> joiner.waitForManualWifiThenContinue(wifi, { false }) { results += it }
                }
            }
        }
        val first = start(wifi)
        assertTrue(verified)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(listOf(!lost), results)
        if (lost) {
            assertNull(connector.claimNetwork("expired"))
            assertReleased()
        } else {
            assertTrue(connector.claimNetwork("delivered") != null)
            assertEquals(1, connectivity.activeCallbacks.size)
            assertEquals(2, connectivity.listenerCount)
        }
    }

    @Test
    fun unsampledVerificationLostOnZero() = assertUnsampledVerification(0, false)

    @Test
    fun unsampledVerificationLostOnKnown() = assertUnsampledVerification(149, false)

    @Test
    fun unsampledVerificationLostOnLateZero() = assertUnsampledVerification(0, true)

    @Test
    fun unsampledVerificationLostOnLateKnown() = assertUnsampledVerification(149, true)

    @Test
    fun unsampledVerificationLostDuringKnownWait() = assertUnsampledVerification(0, false, entry = VerifiedEntry.WAIT_KNOWN)

    @Test
    fun unsampledVerificationLostDuringManualWait() = assertUnsampledVerification(149, false, entry = VerifiedEntry.WAIT_MANUAL)

    @Test
    fun unsampledVerificationValidOnZero() = assertUnsampledVerification(0, false, false)

    @Test
    fun unsampledVerificationValidOnKnown() = assertUnsampledVerification(149, false, false)

    @Test
    fun unsampledVerificationValidOnLateZero() = assertUnsampledVerification(0, true, false)

    @Test
    fun unsampledVerificationValidOnLateKnown() = assertUnsampledVerification(149, true, false)

    private fun queuedKnownHandoff(
        channel: Int = 149,
        late: Boolean = false,
        action: (WifiConfiguration, Network, () -> Boolean) -> Unit,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        lateinit var old: Network
        lateinit var queued: () -> Unit
        arrangeDelivery(wifi, late) { target ->
            old = target
            connectivity.onPassiveRegistration = null
            onAnotherThread {
                schedule = { queued = it }
                handoffKnownName(wifi, results)
            }
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        assertTrue(results.isEmpty())
        assertEquals(1, connectivity.listenerCount)
        action(wifi, old) {
            queued()
            results.single()
        }
    }

    private enum class BeforeKnownVerification {
        DISCONNECTED,
        LOST,
        VALID,
    }

    private fun assertQueuedKnownHandoff(
        channel: Int,
        late: Boolean,
        state: BeforeKnownVerification,
    ) = queuedKnownHandoff(channel, late) { wifi, target, finish ->
        val old = connectivity.activeCallbacks.single()
        when (state) {
            BeforeKnownVerification.DISCONNECTED -> connectivity.lose(target)
            BeforeKnownVerification.LOST -> loseSuggestionOnly(target)
            BeforeKnownVerification.VALID -> {
                assertTrue(finish())
                assertEquals(target, connector.claimNetwork("known"))
                assertEquals(2, connectivity.listenerCount)
                return@queuedKnownHandoff
            }
        }
        assertFalse(finish())
        assertNull(connector.claimNetwork("lost"))
        val next = connectivity.addWifi(103, wifi.ssid, trusted = false, frequency = 5745)
        old.onCapabilitiesChanged(next, checkNotNull(manager.getNetworkCapabilities(next)))
        assertNull(connector.currentWifiNetwork())
        assertReleased()
    }

    @Test
    fun queuedKnownDisconnectedOnZero() = assertQueuedKnownHandoff(0, false, BeforeKnownVerification.DISCONNECTED)

    @Test
    fun queuedKnownDisconnectedOnKnown() = assertQueuedKnownHandoff(149, false, BeforeKnownVerification.DISCONNECTED)

    @Test
    fun queuedKnownDisconnectedOnLateZero() = assertQueuedKnownHandoff(0, true, BeforeKnownVerification.DISCONNECTED)

    @Test
    fun queuedKnownDisconnectedOnLateKnown() = assertQueuedKnownHandoff(149, true, BeforeKnownVerification.DISCONNECTED)

    @Test
    fun queuedKnownLostOnZero() = assertQueuedKnownHandoff(0, false, BeforeKnownVerification.LOST)

    @Test
    fun queuedKnownLostOnKnown() = assertQueuedKnownHandoff(149, false, BeforeKnownVerification.LOST)

    @Test
    fun queuedKnownLostOnLateZero() = assertQueuedKnownHandoff(0, true, BeforeKnownVerification.LOST)

    @Test
    fun queuedKnownLostOnLateKnown() = assertQueuedKnownHandoff(149, true, BeforeKnownVerification.LOST)

    @Test
    fun queuedKnownValidOnZero() = assertQueuedKnownHandoff(0, false, BeforeKnownVerification.VALID)

    @Test
    fun queuedKnownValidOnKnown() = assertQueuedKnownHandoff(149, false, BeforeKnownVerification.VALID)

    @Test
    fun queuedKnownValidOnLateZero() = assertQueuedKnownHandoff(0, true, BeforeKnownVerification.VALID)

    @Test
    fun queuedKnownValidOnLateKnown() = assertQueuedKnownHandoff(149, true, BeforeKnownVerification.VALID)

    @Test
    fun queuedKnownCancelledBeforeVerification() =
        queuedKnownHandoff { _, _, finish ->
            cancelled = true
            assertFalse(finish())
            assertReleased()
        }

    @Test
    fun queuedKnownLosesAccessBeforeVerification() =
        queuedKnownHandoff { _, _, finish ->
            shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
            assertFalse(finish())
            assertReleased()
        }

    @Test
    fun queuedKnownDoesNotRetainTheRequestAfterAnUnansweredPrompt() =
        queuedKnownHandoff { _, _, finish ->
            verifyNetwork = { null }
            onConfirmed = { error("No response") }
            confirmationAnswer = null
            assertFalse(finish())
            assertReleased()
        }

    @Test
    fun queuedKnownAllowsExplicitConfirmationWithoutAUniqueVerifiedHandle() =
        queuedKnownHandoff { _, target, finish ->
            verifyNetwork = { null }
            var prompted = false
            onConfirmed = { prompted = true }
            assertTrue(finish())
            assertTrue(prompted)
            assertEquals(target, connector.claimNetwork("known"))
            assertEquals(2, connectivity.listenerCount)
        }

    @Test
    fun queuedKnownRechecksTheUpdatedHandle() =
        queuedKnownHandoff { wifi, target, finish ->
            connectivity.lose(target)
            val updated = deliver(wifi, 103)
            assertTrue(finish())
            assertEquals(updated, connector.claimNetwork("fresh"))
            assertEquals(2, connectivity.listenerCount)
        }

    @Test
    fun queuedKnownPreservesAnIndependentBindingWithADifferentName() =
        queuedKnownHandoff { _, _, finish ->
            val other = syntheticWifiFixture("independent").take(12)
            val updated = connectivity.addWifi(103, other, trusted = true)
            assertTrue(connector.bindVerifiedNetwork(updated, other))
            assertEquals(updated, connector.claimNetwork("other"))
            assertFalse(finish())
            assertEquals(updated, connector.networkFor("other"))
            assertEquals(1, connectivity.listenerCount)
            assertTrue(connectivity.activeCallbacks.isEmpty())
        }

    @Test
    fun queuedKnownCancellationProtectsIndependentBindingOnTheSameHandle() =
        queuedKnownHandoff { wifi, target, finish ->
            assertTrue(connector.bindVerifiedNetwork(target, wifi.ssid))
            cancelled = true
            assertFalse(finish())
            assertEquals(target, connector.claimNetwork("independent"))
            assertEquals(2, connectivity.listenerCount)
        }

    @Test
    fun queuedKnownCancellationProtectsAReplacementWithTheSameName() =
        queuedKnownHandoff { wifi, _, finish ->
            val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
            assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
            cancelled = true
            assertFalse(finish())
            assertTrue(connector.ownsSuggestion(owner))
            assertEquals(1, connectivity.listenerCount)
        }

    private fun preemptBeforeSampling(
        channel: Int,
        late: Boolean,
        dispatch: (WifiConfiguration, Network, MutableList<Boolean>) -> Unit,
        run: (WifiConfiguration, Network, MutableList<Boolean>, () -> Unit) -> Unit,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        lateinit var old: Network
        lateinit var queued: () -> Unit
        arrangeDelivery(wifi, late) { target ->
            old = target
            connectivity.onPassiveRegistration = null
            onAnotherThread {
                schedule = { queued = it }
                dispatch(wifi, target, results)
            }
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        assertTrue(results.isEmpty())
        assertEquals(1, connectivity.listenerCount)
        onSleep = {}
        run(wifi, old, results, queued)
    }

    private fun assertLostAfterDispatchRead(
        channel: Int,
        late: Boolean,
        complete: Boolean,
    ) = preemptBeforeSampling(channel, late, { wifi, target, results ->
        var reads = 0
        connectivity.onPassiveRegistration = {
            if (++reads == 2) {
                connectivity.onPassiveRegistration = null
                if (complete) connectivity.lose(target) else loseSuggestionOnly(target)
            }
        }
        handoffKnownName(wifi, results)
        assertEquals(2, reads)
        assertEquals("wifi-bind-handoff", scheduledName)
    }) { _, _, results, run ->
        run()
        assertEquals(listOf(false), results)
        assertNull(connector.claimNetwork("retry"))
        assertReleased()
    }

    @Test
    fun dispatchReadDisconnectedOnZero() = assertLostAfterDispatchRead(0, false, true)

    @Test
    fun dispatchReadDisconnectedOnKnown() = assertLostAfterDispatchRead(149, false, true)

    @Test
    fun dispatchReadDisconnectedOnLateZero() = assertLostAfterDispatchRead(0, true, true)

    @Test
    fun dispatchReadDisconnectedOnLateKnown() = assertLostAfterDispatchRead(149, true, true)

    @Test
    fun dispatchReadLostOnZero() = assertLostAfterDispatchRead(0, false, false)

    @Test
    fun dispatchReadLostOnKnown() = assertLostAfterDispatchRead(149, false, false)

    @Test
    fun dispatchReadLostOnLateZero() = assertLostAfterDispatchRead(0, true, false)

    @Test
    fun dispatchReadLostOnLateKnown() = assertLostAfterDispatchRead(149, true, false)

    private enum class PromptSource {
        OTHER_NAME,
        REVOKED,
        GONE,
    }

    private fun preemptAfterRescanSample(
        channel: Int,
        keepOther: Boolean,
        replace: Boolean = false,
        confirm: Boolean = false,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        val next = CarWifiLink.SuggestionOwner(channel, wifi.securityType)
        lateinit var observation: AtomicReference<*>
        lateinit var sampled: Network

        fun pending() = observation.get()?.let { ReflectionHelpers.getField<Any?>(it, "pending") }
        arrangeDelivery(wifi, late = true, keepOtherAtRescan = keepOther) { target ->
            observation = ReflectionHelpers.getField(connectivity.activeCallbacks.single(), "observation")
            onCheck = {
                if (pending() != null) {
                    onCheck = {}
                    assertFalse(Thread.holdsLock(bindingLock))
                    assertNull(manager.boundNetworkForProcess)
                    sampled = target
                    connectivity.onPassiveRegistration = null
                    onAnotherThread {
                        if (confirm) {
                            confirmMatchedNetwork(wifi, target, results)
                        } else {
                            handoffChoice = { WifiPromptAnswer.DISMISSED }
                            dispatchPrompt(wifi, target, results, PromptSource.OTHER_NAME)
                            if (replace) {
                                assertTrue(
                                    connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, channel, true, next),
                                )
                            }
                        }
                    }
                }
            }
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        assertEquals(listOf(confirm), results)
        assertEquals(1, connectivity.activeRequests.size)
        when {
            confirm -> {
                assertEquals(sampled, connector.claimNetwork("consumer"))
                assertEquals(2, connectivity.listenerCount)
            }
            replace -> {
                assertTrue(connector.ownsSuggestion(next, sampled))
                assertEquals(1, connectivity.listenerCount)
            }
            else -> {
                assertNull(connector.claimNetwork("consumer"))
                assertReleased()
            }
        }
        assertNull(pending())
    }

    @Test
    fun rescanCancelledAfterSamplingOnZero() = preemptAfterRescanSample(0, false)

    @Test
    fun rescanCancelledAfterSamplingOnKnown() = preemptAfterRescanSample(149, false)

    @Test
    fun rescanCancelledWithOtherRemainingOnZero() = preemptAfterRescanSample(0, true)

    @Test
    fun rescanCancelledWithOtherRemainingOnKnown() = preemptAfterRescanSample(149, true)

    @Test
    fun rescanCancellationKeepsTheNextOwner() = preemptAfterRescanSample(0, false, replace = true)

    @Test
    fun rescanCancellationKeepsAnIndependentDelivery() = preemptAfterRescanSample(149, true, confirm = true)

    private fun dispatchPrompt(
        wifi: WifiConfiguration,
        target: Network,
        results: MutableList<Boolean>,
        source: PromptSource,
    ) {
        val name =
            when (source) {
                PromptSource.OTHER_NAME -> syntheticWifiFixture("other").take(12)
                PromptSource.REVOKED -> {
                    shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                    quotedEndpoint(wifi).ssid
                }
                PromptSource.GONE -> {
                    connectivity.addWifi(103, syntheticWifiFixture("other").take(12), trusted = true)
                    connectivity.lose(target)
                    assertNull(manager.activeNetwork)
                    assertNull(connector.currentWifiNetwork())
                    assertTrue(connector.hasExistingWifi())
                    quotedEndpoint(wifi).ssid
                }
            }
        verifyNetwork = ::controllerVerifiedNetwork
        handoffCurrent(wifi.copy(ssid = name), null, results, source = CarWifiHandoffSource.KNOWN_SSID)
        assertEquals(if (source == PromptSource.OTHER_NAME) "wifi-manual-known" else "wifi-confirm-current", scheduledName)
    }

    private fun assertPromptExit(
        channel: Int,
        late: Boolean,
        source: PromptSource,
        elapsed: Long = 0,
        answer: WifiPromptAnswer? = WifiPromptAnswer.DISMISSED,
    ) = preemptBeforeSampling(
        channel,
        late,
        { wifi, target, results -> dispatchPrompt(wifi, target, results, source) },
    ) { _, _, results, run ->
        val started = SystemClock.uptimeMillis()
        val times = mutableListOf<Long>()
        onConfirmed = {}
        handoffChoice = { prompt ->
            val title = if (source == PromptSource.OTHER_NAME) R.string.sc_known_ssid_title else R.string.sc_use_current_title
            assertEquals(title.toString(), prompt.title)
            times += SystemClock.uptimeMillis() - started
            if (elapsed == 0L || (elapsed == 8_000L && times.size == 2)) answer else WifiPromptAnswer.NEGATIVE
        }
        run()
        assertEquals(listOf(false), results)
        assertEquals(elapsed, SystemClock.uptimeMillis() - started)
        assertEquals(if (elapsed > 0 && source != PromptSource.OTHER_NAME) listOf(0L, 8_000L) else listOf(0L), times)
        assertReleased()
    }

    @Test
    fun dispatchPromptOtherNameDismissed() = assertPromptExit(0, false, PromptSource.OTHER_NAME)

    @Test
    fun dispatchPromptOtherNameNoHost() = assertPromptExit(149, true, PromptSource.OTHER_NAME, answer = null)

    @Test
    fun dispatchPromptOtherNameTimeout() = assertPromptExit(149, false, PromptSource.OTHER_NAME, 120_000L)

    @Test
    fun dispatchPromptRevokedDismissed() = assertPromptExit(149, false, PromptSource.REVOKED)

    @Test
    fun dispatchPromptRevokedNoHost() = assertPromptExit(0, true, PromptSource.REVOKED, answer = null)

    @Test
    fun dispatchPromptRevokedAfterSettings() = assertPromptExit(149, true, PromptSource.REVOKED, 8_000L)

    @Test
    fun dispatchPromptRevokedTimeout() = assertPromptExit(0, false, PromptSource.REVOKED, 120_000L)

    @Test
    fun dispatchPromptRevokedConfirmed() = assertPromptExit(149, true, PromptSource.REVOKED, answer = WifiPromptAnswer.POSITIVE)

    @Test
    fun dispatchPromptGoneDismissed() = assertPromptExit(0, false, PromptSource.GONE)

    @Test
    fun dispatchPromptGoneAfterSettings() = assertPromptExit(149, true, PromptSource.GONE, 8_000L)

    @Test
    fun dispatchPromptGoneTimeout() = assertPromptExit(0, true, PromptSource.GONE, 120_000L)

    @Test
    fun dispatchPromptRecoversAccessWhileWaiting() =
        preemptBeforeSampling(149, false, { wifi, target, results -> dispatchPrompt(wifi, target, results, PromptSource.REVOKED) }) {
                _,
                target,
                results,
                run,
            ->
            handoffChoice = { WifiPromptAnswer.NEGATIVE }
            onSleep = { shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION) }
            run()
            assertEquals(listOf(true), results)
            assertEquals(target, connector.claimNetwork("retry"))
            assertEquals(2, connectivity.listenerCount)
        }

    @Test
    fun dispatchPromptCanBindIndependentlyVerifiedNewNetwork() =
        preemptBeforeSampling(0, true, { wifi, target, results -> dispatchPrompt(wifi, target, results, PromptSource.GONE) }) {
                wifi,
                _,
                results,
                run,
            ->
            handoffChoice = { WifiPromptAnswer.NEGATIVE }
            val next = connectivity.addWifi(104, wifi.ssid, trusted = true)
            connectivity.active = next
            run()
            assertEquals(listOf(true), results)
            assertEquals(next, connector.claimNetwork("retry"))
            assertTrue(connectivity.activeCallbacks.isEmpty())
            assertEquals(1, connectivity.listenerCount)
        }

    @Test
    fun dispatchPromptLeavesUnrelatedSuggestionAlone() {
        val wifi = configuration(149)
        val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
        val target = deliver(wifi, 102)
        val results = mutableListOf<Boolean>()
        handoffChoice = { WifiPromptAnswer.DISMISSED }
        dispatchPrompt(wifi, target, results, PromptSource.OTHER_NAME)
        assertEquals(listOf(false), results)
        assertTrue(connector.ownsSuggestion(owner))
        assertEquals(1, connectivity.listenerCount)
    }

    private fun assertHandoffResultReentry(answer: WifiPromptAnswer?) =
        queuedKnownHandoff { wifi, target, finish ->
            connectivity.onPassiveRegistration = {
                connectivity.onPassiveRegistration = null
                connectivity.lose(target)
                connectivity.addWifi(103, syntheticWifiFixture("other").take(12), trusted = true)
            }
            var asked = false
            handoffChoice = {
                assertEquals(R.string.sc_use_current_title.toString(), it.title)
                asked = true
                answer
            }
            val next = mutableListOf<Boolean>()
            onHandoffResult = {
                assertFalse(it)
                assertReleased()
                onHandoffResult = {}
                onAnotherThread {
                    val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
                    assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
                    deliver(wifi, 104)
                    schedule = { it() }
                    handoffKnownName(wifi, next)
                }
            }
            assertFalse(finish())
            assertTrue(asked)
            assertEquals(listOf(true), next)
            assertEquals(2, connectivity.listenerCount)
            assertTrue(connector.claimNetwork("next") != null)
        }

    @Test
    fun dispatchResultReentersAfterDismissal() = assertHandoffResultReentry(WifiPromptAnswer.DISMISSED)

    @Test
    fun dispatchResultReentersWithNoHost() = assertHandoffResultReentry(null)

    private fun lateEndpointPort(
        atDeadline: Boolean,
        dispatch: () -> Unit,
    ) = object : CarWifiPendingEndpointPort {
        fun takeOver(onClaimed: () -> Unit): Boolean {
            onClaimed()
            handoffPending = null
            dispatch()
            return true
        }

        override fun tryContinueDuringWait(onClaimed: () -> Unit): Boolean = !atDeadline && takeOver(onClaimed)

        override fun tryContinueBeforeTimeout(onClaimed: () -> Unit): Boolean = atDeadline && takeOver(onClaimed)
    }

    private fun assertLateEndpoint(
        atDeadline: Boolean,
        takesSuggestion: Boolean,
    ) = preemptBeforeSampling(149, true, { wifi, target, results ->
        handoffPending = lateEndpointPort(atDeadline) { if (takesSuggestion) handoffKnownName(wifi, results) }
        dispatchPrompt(wifi, target, results, PromptSource.OTHER_NAME)
    }) { _, target, results, run ->
        val started = SystemClock.uptimeMillis()
        lateinit var continued: () -> Unit
        schedule = { continued = it }
        handoffChoice = { WifiPromptAnswer.NEGATIVE }
        run()
        assertEquals(if (atDeadline) 120_000L else 0L, SystemClock.uptimeMillis() - started)
        assertNull(handoffPending)
        assertTrue(results.isEmpty())
        if (takesSuggestion) {
            assertEquals(1, connectivity.listenerCount)
            continued()
            assertEquals(listOf(true), results)
            assertEquals(target, connector.claimNetwork("next"))
            assertEquals(2, connectivity.listenerCount)
        } else {
            assertReleased()
        }
    }

    @Test
    fun dispatchLateEndpointInheritsTheRequestDuringWait() = assertLateEndpoint(false, true)

    @Test
    fun dispatchLateEndpointInheritsTheRequestAtTimeout() = assertLateEndpoint(true, true)

    @Test
    fun dispatchLateEndpointReleasesAnUnusedRequestDuringWait() = assertLateEndpoint(false, false)

    @Test
    fun dispatchLateEndpointReleasesAnUnusedRequestAtTimeout() = assertLateEndpoint(true, false)

    private enum class AccessoryDelivery {
        STOPPED,
        CANCELLED,
        IMMEDIATE,
        QUEUED,
    }

    private fun assertLateAccessory(
        atDeadline: Boolean,
        delivery: AccessoryDelivery,
    ) {
        lateinit var config: WifiConfiguration
        val accessoryResults = mutableListOf<Boolean>()
        preemptBeforeSampling(if (atDeadline) 149 else 0, atDeadline, { wifi, target, results ->
            val initial = checkNotNull(credentiallessEndpoint(syntheticWifiFixture("other").take(12))).copy(observation = wifi.observation)
            val endpoint =
                initial.copy(
                    ssid = if (delivery == AccessoryDelivery.STOPPED) wifi.ssid else initial.ssid,
                    passphrase = wifi.passphrase,
                    securityType = wifi.securityType,
                    channel = wifi.channel,
                    wifiCredentialSource = WifiCredentialSource.ACCESSORY,
                )
            handoffPending =
                lateEndpointPort(atDeadline) {
                    assertSame(initial.observation, endpoint.observation)
                    assertTrue(endpoint.hasCompleteWifiCredentials)
                    config = checkNotNull(endpoint.accessoryWifiOrNull()).copy(observation = endpoint.observation)
                    handoffCurrent(
                        config,
                        null,
                        accessoryResults,
                        source = CarWifiHandoffSource.ACCESSORY,
                        earlyJoin = observations.wifiJoin(config),
                    )
                }
            dispatchPrompt(wifi, target, results, PromptSource.OTHER_NAME)
        }) { _, _, results, run ->
            val started = SystemClock.uptimeMillis()
            val previous = connectivity.activeCallbacks.single()
            var received: Network? = null
            lateinit var startJoin: () -> Unit
            schedule = { if (delivery == AccessoryDelivery.IMMEDIATE) it() else startJoin = it }
            handoffChoice = { WifiPromptAnswer.NEGATIVE }
            onSleep = {
                if (connectivity.activeRequests.size == 2 && received == null) received = deliver(config, 104)
            }
            run()
            assertNull(handoffPending)
            assertTrue(results.isEmpty())
            assertFalse(previous in connectivity.activeCallbacks)
            if (delivery != AccessoryDelivery.IMMEDIATE) {
                assertEquals(if (atDeadline) 120_000L else 0L, SystemClock.uptimeMillis() - started)
                assertReleased()
                if (delivery != AccessoryDelivery.STOPPED) {
                    assertTrue(accessoryResults.isEmpty())
                    assertEquals("wifi-join-on-endpoint", scheduledName)
                    cancelled = delivery == AccessoryDelivery.CANCELLED
                    startJoin()
                }
            }
            if (delivery == AccessoryDelivery.STOPPED || delivery == AccessoryDelivery.CANCELLED) {
                assertEquals(listOf(false), accessoryResults)
                assertEquals(EarlyWifiJoinResult.STOPPED, observations.wifiJoin(config)?.getNow(null))
                assertEquals(1, connectivity.activeRequests.size)
                assertReleased()
            } else {
                assertEquals(listOf(true), accessoryResults)
                assertEquals(EarlyWifiJoinResult.JOINED, observations.wifiJoin(config)?.getNow(null))
                assertEquals(checkNotNull(received), connector.claimNetwork("next"))
                assertEquals(2, connectivity.activeRequests.size)
                assertEquals(2, connectivity.listenerCount)
            }
        }
    }

    @Test
    fun dispatchAccessoryDuringWaitInheritsStoppedResult() = assertLateAccessory(false, AccessoryDelivery.STOPPED)

    @Test
    fun dispatchAccessoryAtTimeoutInheritsStoppedResult() = assertLateAccessory(true, AccessoryDelivery.STOPPED)

    @Test
    fun dispatchAccessoryDuringWaitCancelledBeforeDelivery() = assertLateAccessory(false, AccessoryDelivery.CANCELLED)

    @Test
    fun dispatchAccessoryAtTimeoutCancelledBeforeDelivery() = assertLateAccessory(true, AccessoryDelivery.CANCELLED)

    @Test
    fun dispatchAccessoryDuringWaitJoinsBeforeReturning() = assertLateAccessory(false, AccessoryDelivery.IMMEDIATE)

    @Test
    fun dispatchAccessoryAtTimeoutJoinsBeforeReturning() = assertLateAccessory(true, AccessoryDelivery.IMMEDIATE)

    @Test
    fun dispatchAccessoryDuringWaitJoinsAfterReturning() = assertLateAccessory(false, AccessoryDelivery.QUEUED)

    @Test
    fun dispatchAccessoryAtTimeoutJoinsAfterReturning() = assertLateAccessory(true, AccessoryDelivery.QUEUED)

    @Test
    fun dispatchPromptDoesNotExtendAnAlreadySampledLostRequest() {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        val first =
            beforePublication(wifi) { target ->
                schedule = { queued = it }
                loseSuggestionOnly(target)
                shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                handoffCurrent(wifi, null, results, source = CarWifiHandoffSource.KNOWN_SSID)
                assertEquals("wifi-confirm-current", scheduledName)
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertReleased()
        handoffChoice = { WifiPromptAnswer.DISMISSED }
        queued()
        assertEquals(listOf(false), results)
        assertReleased()
    }

    private enum class Preemption {
        BEFORE_REQUEST,
        BEFORE_OWNER,
        BEFORE_OWNER_MATCHED,
        FIRST_SLEEP,
        FIFTH_SLEEP,
        OTHER_NAME,
    }

    private fun beforeFirstMatch(
        channel: Int,
        point: Preemption,
        immediate: Boolean = false,
        run: (WifiConfiguration, () -> Unit) -> Unit,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        var interrupted = false
        handoffChoice = {
            assertEquals(R.string.sc_known_ssid_title.toString(), it.title)
            WifiPromptAnswer.DISMISSED
        }

        fun preempt() {
            onConnectorLog = {}
            onSleep = {}
            assertFalse(interrupted)
            interrupted = true
            if (point == Preemption.BEFORE_OWNER_MATCHED) {
                assertEquals(deliver(wifi, 102), connector.currentWifiNetwork())
            } else {
                assertNull(connector.currentWifiNetwork())
            }
            onAnotherThread {
                schedule = { if (immediate) it() else queued = it }
                val name =
                    if (point == Preemption.BEFORE_OWNER_MATCHED || point == Preemption.OTHER_NAME) {
                        syntheticWifiFixture("other").take(12)
                    } else {
                        quotedEndpoint(wifi).ssid
                    }
                handoffCurrent(wifi.copy(ssid = name), null, results, source = CarWifiHandoffSource.KNOWN_SSID)
                assertEquals("wifi-manual-known", scheduledName)
            }
        }

        val ready = CountDownLatch(1)
        val released = CompletableFuture<Unit>()
        if (point == Preemption.BEFORE_REQUEST) {
            val gate = ReflectionHelpers.getField<WifiSuggestionMutationGate>(connector, "suggestionMutationGate")
            val joining = Thread.currentThread()
            thread {
                runCatching {
                    gate.run {
                        ready.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (joining.state != Thread.State.BLOCKED ||
                            joining.stackTrace.none { it.methodName == "suggestCarPlayNetwork" }
                        ) {
                            check(System.nanoTime() < deadline)
                            Thread.yield()
                        }
                        assertTrue(connectivity.activeRequests.isEmpty())
                        preempt()
                    }
                }.fold(released::complete, released::completeExceptionally)
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
        } else if (point == Preemption.BEFORE_OWNER || point == Preemption.BEFORE_OWNER_MATCHED) {
            onConnectorLog = {
                if (connectivity.activeRequests.isNotEmpty() &&
                    Thread.currentThread().stackTrace.any { it.methodName == "suggestCarPlayNetworkLocked" }
                ) {
                    preempt()
                }
            }
        } else {
            val started = SystemClock.uptimeMillis()
            val delay = if (point == Preemption.FIFTH_SLEEP) 2_500L else 500L
            onSleep = { if (SystemClock.uptimeMillis() - started == delay) preempt() }
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        if (point == Preemption.BEFORE_REQUEST) released.get(5, TimeUnit.SECONDS)
        assertTrue(interrupted)
        assertEquals(1, connectivity.activeRequests.size)
        if (!immediate) assertTrue(results.isEmpty())
        run(wifi) {
            if (!immediate) queued()
            assertEquals(listOf(false), results)
        }
    }

    private fun assertPreemptedBeforeFirstMatch(
        channel: Int,
        point: Preemption,
        notified: Boolean = false,
        immediate: Boolean = false,
    ) = beforeFirstMatch(channel, point, immediate) { wifi, finish ->
        val original = connectivity.activeCallbacks.singleOrNull()
        if (notified) deliver(wifi, 102)
        finish()
        assertReleased()
        val next = connectivity.addWifi(103, wifi.ssid, trusted = false, frequency = 5745)
        original?.onCapabilitiesChanged(next, checkNotNull(manager.getNetworkCapabilities(next)))
        assertNull(connector.currentWifiNetwork())
        assertNull(connector.claimNetwork("stale"))
    }

    @Test
    fun beforeMatchNoNotificationOnZero() = assertPreemptedBeforeFirstMatch(0, Preemption.FIRST_SLEEP)

    @Test
    fun beforeMatchNoNotificationOnKnown() = assertPreemptedBeforeFirstMatch(149, Preemption.FIRST_SLEEP)

    @Test
    fun beforeMatchNoNotificationOnFifthZero() = assertPreemptedBeforeFirstMatch(0, Preemption.FIFTH_SLEEP)

    @Test
    fun beforeMatchNoNotificationOnFifthKnown() = assertPreemptedBeforeFirstMatch(149, Preemption.FIFTH_SLEEP)

    @Test
    fun beforeMatchNotificationAfterQueueOnZero() = assertPreemptedBeforeFirstMatch(0, Preemption.FIRST_SLEEP, notified = true)

    @Test
    fun beforeMatchNotificationAfterQueueOnKnown() = assertPreemptedBeforeFirstMatch(149, Preemption.FIRST_SLEEP, notified = true)

    @Test
    fun beforeMatchNotificationAfterQueueOnFifthZero() = assertPreemptedBeforeFirstMatch(0, Preemption.FIFTH_SLEEP, notified = true)

    @Test
    fun beforeMatchNotificationAfterQueueOnFifthKnown() = assertPreemptedBeforeFirstMatch(149, Preemption.FIFTH_SLEEP, notified = true)

    @Test
    fun beforeMatchQueuedBeforeRegistration() = assertPreemptedBeforeFirstMatch(0, Preemption.BEFORE_REQUEST, notified = true)

    @Test
    fun beforeMatchQueuedBeforeOwner() = assertPreemptedBeforeFirstMatch(149, Preemption.BEFORE_OWNER, notified = true)

    @Test
    fun beforeMatchDismissedBeforeRegistration() = assertPreemptedBeforeFirstMatch(149, Preemption.BEFORE_REQUEST, immediate = true)

    @Test
    fun beforeMatchDismissedBeforeOwner() = assertPreemptedBeforeFirstMatch(0, Preemption.BEFORE_OWNER, immediate = true)

    @Test
    fun beforeMatchQueuedAfterEarlyNotification() = assertPreemptedBeforeFirstMatch(0, Preemption.BEFORE_OWNER_MATCHED)

    @Test
    fun beforeMatchDismissedAfterEarlyNotification() =
        assertPreemptedBeforeFirstMatch(149, Preemption.BEFORE_OWNER_MATCHED, immediate = true)

    @Test
    fun beforeMatchOtherNameWithoutNotification() = assertPreemptedBeforeFirstMatch(149, Preemption.OTHER_NAME)

    @Test
    fun beforeMatchPreservesAnIndependentBinding() =
        beforeFirstMatch(149, Preemption.FIRST_SLEEP) { wifi, finish ->
            val target = deliver(wifi, 102)
            assertTrue(connector.bindVerifiedNetwork(target, wifi.ssid))
            finish()
            assertEquals(target, connector.claimNetwork("consumer"))
            assertEquals(2, connectivity.listenerCount)
        }

    @Test
    fun beforeMatchPreservesTheNextOwnerOnTheSameRequest() =
        beforeFirstMatch(0, Preemption.FIFTH_SLEEP) { wifi, finish ->
            val owner = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
            assertTrue(connector.suggestCarPlayNetwork(wifi.ssid, wifi.passphrase, wifi.securityType, wifi.channel, true, owner))
            finish()
            assertTrue(connector.ownsSuggestion(owner))
            assertEquals(1, connectivity.activeRequests.size)
            assertEquals(1, connectivity.listenerCount)
        }

    @Test
    fun beforeMatchKeepsAnOverlappingReservation() =
        beforeFirstMatch(149, Preemption.FIRST_SLEEP) { wifi, finish ->
            val target = deliver(wifi, 102)
            val next = checkNotNull(connector.confirmNetwork())
            next.reserve()
            finish()
            assertEquals(target, connector.currentWifiNetwork())
            assertEquals(1, connectivity.listenerCount)
            next.rollback {}
            assertReleased()
        }

    @Test
    fun beforeMatchCanConfirmTheFirstDeliveryWhileWaiting() {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        onSleep = {
            onAnotherThread {
                schedule = { queued = it }
                val endpoint = quotedEndpoint(wifi)
                handoffCurrent(wifi.copy(ssid = endpoint.ssid), null, results, source = CarWifiHandoffSource.KNOWN_SSID)
            }
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        lateinit var received: Network
        handoffChoice = { WifiPromptAnswer.NEGATIVE }
        onSleep = {
            onSleep = {}
            received = deliver(wifi, 102)
        }
        queued()
        assertEquals(listOf(true), results)
        assertEquals(received, connector.claimNetwork("consumer"))
        assertEquals(2, connectivity.listenerCount)
    }

    @Test
    fun beforeMatchRejectedSubmissionSettlesPendingHandoffs() {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        connectivity.failRequestNetwork = true
        onConnectorLog = {
            if (Thread.currentThread().stackTrace.any { it.methodName == "suggestCarPlayNetworkLocked" }) {
                onConnectorLog = {}
                onAnotherThread {
                    schedule = { queued = it }
                    handoffCurrent(wifi, null, results, source = CarWifiHandoffSource.KNOWN_SSID)
                }
            }
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        val gate = ReflectionHelpers.getField<WifiJoinRoundGate>(joiner, "joinRounds")
        assertNull(gate.current()?.suggestionHandoff?.acquire())
        handoffChoice = { WifiPromptAnswer.DISMISSED }
        queued()
        assertEquals(listOf(false), results)
        assertReleased()
    }

    @Test
    fun beforeMatchPreemptionWhileCheckingTheBindingPreventsSubmission() {
        val wifi = configuration(0)
        val results = mutableListOf<Boolean>()
        val binding = ReflectionHelpers.getField<Any>(connector, "binding")
        val joining = Thread.currentThread()
        val locked = CountDownLatch(1)
        val done = CompletableFuture<Unit>()
        lateinit var queued: () -> Unit
        onCheck = {
            if (Thread.holdsLock(bindingLock) && joining.stackTrace.any { it.methodName == "joinCarWifiBySuggestion" }) {
                onCheck = {}
                thread {
                    runCatching {
                        synchronized(binding) {
                            locked.countDown()
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (joining.state != Thread.State.BLOCKED || joining.stackTrace.none { it.methodName == "pendingNetwork" }) {
                                check(System.nanoTime() < deadline)
                                Thread.yield()
                            }
                            schedule = { queued = it }
                            handoffCurrent(wifi, null, results, source = CarWifiHandoffSource.KNOWN_SSID)
                        }
                    }.fold(done::complete, done::completeExceptionally)
                }
                assertTrue(locked.await(5, TimeUnit.SECONDS))
            }
        }
        assertEquals(EarlyWifiJoinResult.STOPPED, start(wifi).getNow(null))
        done.get(5, TimeUnit.SECONDS)
        assertTrue(connectivity.activeRequests.isEmpty())
        handoffChoice = { WifiPromptAnswer.DISMISSED }
        queued()
        assertEquals(listOf(false), results)
        assertReleased()
    }

    private fun assertCredentialOverlap(
        channel: Int,
        late: Boolean = false,
        lost: Boolean = false,
    ) {
        val wifi = configuration(channel, "alternate")
        val next = wifi.copy(passphrase = syntheticWifiFixture("replacement"))
        lateinit var second: CompletableFuture<EarlyWifiJoinResult>
        val first =
            beforePublication(wifi, late) { target ->
                if (lost) loseSuggestionOnly(target)
                second = reserve(next, automatic = true)
                joiner.autoJoinCarWifi(next, earlyJoin = second, canPrompt = { false })
                assertTrue(second.isDone)
                assertSame(second, observations.wifiJoin(next))
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertReleased()
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, second.getNow(null))
        assertEquals(1, announcements)
        assertEquals(1, connectivity.activeRequests.size)
        assertNotSame(second, reserve(next, automatic = true))
    }

    private fun assertConfirmedOverlap(
        channel: Int,
        late: Boolean = false,
        lost: Boolean = false,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        val first =
            beforePublication(wifi, late) { target ->
                if (lost) loseSuggestionOnly(target)
                handoffCurrent(wifi, target, results)
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertReleased()
        assertEquals(listOf(false), results)
        assertEquals(1, announcements)
        assertEquals(1, connectivity.activeRequests.size)
    }

    @Test
    fun changedCredentialsCannotReusePendingChannelZero() = assertCredentialOverlap(0)

    @Test
    fun changedCredentialsCannotReusePendingKnownChannel() = assertCredentialOverlap(149)

    @Test
    fun changedCredentialsCannotReuseLatePendingChannelZero() = assertCredentialOverlap(0, late = true)

    @Test
    fun changedCredentialsCannotReuseLatePendingKnownChannel() = assertCredentialOverlap(149, late = true)

    @Test
    fun independentConfirmationCannotReusePendingChannelZero() = assertConfirmedOverlap(0)

    @Test
    fun independentConfirmationCannotReusePendingKnownChannel() = assertConfirmedOverlap(149)

    @Test
    fun independentConfirmationCannotReuseLatePendingChannelZero() = assertConfirmedOverlap(0, late = true)

    @Test
    fun independentConfirmationCannotReuseLatePendingKnownChannel() = assertConfirmedOverlap(149, late = true)

    @Test
    fun credentialsCannotReusePendingAfterLossWithCapabilitiesStillReadable() = assertCredentialOverlap(149, lost = true)

    @Test
    fun independentConfirmationCannotReusePendingAfterLossWithCapabilitiesStillReadable() = assertConfirmedOverlap(0, lost = true)

    private enum class Loss {
        CALLBACKS,
        REMOVED,
        DISCONNECTED,
    }

    private fun assertQueuedLoss(
        channel: Int,
        late: Boolean,
        loss: Loss = Loss.CALLBACKS,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        val first =
            beforePublication(wifi, late) { target ->
                schedule = { queued = it }
                assertEquals(target, connector.currentWifiNetwork())
                val listener = connectivity.registeredPassiveCallbacks.last()
                handoffCurrent(wifi, target, results)
                assertTrue(results.isEmpty())
                when (loss) {
                    Loss.CALLBACKS -> {
                        listener.onLost(target)
                        loseSuggestionOnly(target)
                    }
                    Loss.REMOVED -> {
                        val capabilities = checkNotNull(manager.getNetworkCapabilities(target))
                        connectivity.lose(target)
                        connectivity.setNetworkCapabilities(target, capabilities)
                        assertFalse(target in manager.allNetworks)
                        assertTrue(manager.getNetworkCapabilities(target) != null)
                    }
                    Loss.DISCONNECTED -> connectivity.lose(target)
                }
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertReleased()
        queued()
        assertEquals(listOf(false), results)
        assertNull(connector.claimNetwork("queued"))
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertEquals(1, announcements)
        assertReleased()
    }

    @Test
    fun queuedConfirmationCannotRebindLostChannelZero() = assertQueuedLoss(0, false)

    @Test
    fun queuedConfirmationCannotRebindLostKnownChannel() = assertQueuedLoss(149, false)

    @Test
    fun queuedConfirmationCannotRebindLostLateChannelZero() = assertQueuedLoss(0, true)

    @Test
    fun queuedConfirmationCannotRebindLostLateKnownChannel() = assertQueuedLoss(149, true)

    @Test
    fun queuedConfirmationCannotRebindRemovedNetworkWithStaleCapabilities() = assertQueuedLoss(149, true, Loss.REMOVED)

    @Test
    fun queuedConfirmationRejectsDisconnectedChannelZero() = assertQueuedLoss(0, false, Loss.DISCONNECTED)

    @Test
    fun queuedConfirmationRejectsDisconnectedKnownChannel() = assertQueuedLoss(149, false, Loss.DISCONNECTED)

    @Test
    fun queuedConfirmationRejectsDisconnectedLateChannelZero() = assertQueuedLoss(0, true, Loss.DISCONNECTED)

    @Test
    fun queuedConfirmationRejectsDisconnectedLateKnownChannel() = assertQueuedLoss(149, true, Loss.DISCONNECTED)

    private fun assertLossBeforeDispatch(required: Boolean) {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        assertEquals(EarlyWifiJoinResult.JOINED, start(wifi).getNow(null))
        val original = checkNotNull(connector.confirmNetwork())
        assertTrue(original.isValid(connector))
        connectivity.registeredPassiveCallbacks.last().onLost(original.network)
        loseSuggestionOnly(original.network)
        connector.release()
        SessionController.carWifiState.boundCarSsid = null
        assertReleased()
        val results = mutableListOf<Boolean>()
        handoffCurrent(wifi, original.network, results, original, required)
        assertEquals(listOf(false), results)
        assertNull(connector.claimNetwork("stale"))
        assertReleased()
    }

    @Test
    fun userConfirmationCannotOutliveTheConnectionBeforeDispatch() = assertLossBeforeDispatch(false)

    @Test
    fun requiredInvitationCannotOutliveTheConnectionBeforeDispatch() = assertLossBeforeDispatch(true)

    @Test
    fun userConfirmationOfADirectNetworkNeedsNoSuggestionOrLocationAccess() {
        val wifi = configuration(0)
        val target = connectivity.addWifi(103, wifi.ssid, trusted = true)
        connectivity.active = target
        shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val confirmed = checkNotNull(connector.confirmNetwork())
        assertFalse(confirmed.isValid(WifiCarPlayConnector(application, log = {})))
        val results = mutableListOf<Boolean>()
        handoffCurrent(wifi, confirmed.network, results, confirmed)
        assertEquals(listOf(true), results)
        assertEquals(target, connector.claimNetwork("direct"))
        assertTrue(connectivity.activeCallbacks.isEmpty())
        assertEquals(1, connectivity.listenerCount)
        handoffCurrent(wifi, target, results, connector.confirmNetwork(), required = true)
        assertEquals(listOf(true, true), results)
        assertEquals(target, connector.networkFor("direct"))
        assertEquals(1, connectivity.listenerCount)
    }

    @Test
    fun invitationCannotBindAnUnboundDirectNetwork() {
        val wifi = configuration(0)
        val target = connectivity.addWifi(103, wifi.ssid, trusted = true)
        connectivity.active = target
        val results = mutableListOf<Boolean>()
        handoffCurrent(wifi, target, results, connector.confirmNetwork(), required = true)
        assertEquals(listOf(false), results)
        assertReleased()
    }

    private fun assertLabelChange(
        channel: Int,
        claimed: Boolean,
        lateKnown: Boolean,
    ) {
        val wifi = configuration(channel, "other-brand")
        val target = connectivity.addWifi(103, wifi.ssid, trusted = true)
        connectivity.active = target
        val results = mutableListOf<Boolean>()
        handoffCurrent(wifi, target, results, connector.confirmNetwork())
        if (claimed) assertEquals(target, connector.claimNetwork("invite"))
        val first = connectivity.registeredPassiveCallbacks.last()
        val hidden = wifi.copy(ssid = syntheticWifiFixture("label").take(12))
        shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        handoffCurrent(hidden, target, results, connector.confirmNetwork(), required = true)
        assertEquals(listOf(true, true), results)
        val second = connectivity.registeredPassiveCallbacks.last()
        assertNotSame(first, second)
        first.onLost(target)
        shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        if (lateKnown) {
            handoffCurrent(wifi, null, results, source = CarWifiHandoffSource.KNOWN_SSID)
        } else {
            handoffCurrent(wifi, target, results, connector.confirmNetwork(), required = true)
        }
        assertEquals(listOf(true, true, true), results)
        second.onLost(target)
        if (claimed) assertEquals(target, connector.networkFor("invite"))
        assertEquals(target, connector.claimNetwork("invite"))
        assertEquals(1, connectivity.listenerCount)
    }

    @Test
    fun requiredInvitationCanRebindTheSameNetworkWhenTheLabelChanges() = assertLabelChange(0, claimed = false, lateKnown = false)

    @Test
    fun requiredInvitationCanRebindAClaimedNetworkWhenTheLabelChanges() = assertLabelChange(149, claimed = true, lateKnown = false)

    @Test
    fun lateKnownNameCanReplaceAnInvitationLabelOnChannelZero() = assertLabelChange(0, claimed = false, lateKnown = true)

    @Test
    fun lateKnownNameCanReplaceAnInvitationLabelOnKnownChannel() = assertLabelChange(149, claimed = false, lateKnown = true)

    @Test
    fun lateKnownNameKeepsAnInvitationClaimOnChannelZero() = assertLabelChange(0, claimed = true, lateKnown = true)

    @Test
    fun lateKnownNameKeepsAnInvitationClaimOnKnownChannel() = assertLabelChange(149, claimed = true, lateKnown = true)

    @Test
    fun queuedConfirmationOfAReleasedNetworkDoesNotBlockFreshConfirmation() {
        val wifi = configuration(0)
        val target = connectivity.addWifi(103, wifi.ssid, trusted = true)
        connectivity.active = target
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        schedule = { queued = it }
        handoffCurrent(wifi, target, results, connector.confirmNetwork())
        connector.release()
        queued()
        assertEquals(listOf(false), results)
        assertReleased()
        handoffCurrent(wifi, target, results, connector.confirmNetwork())
        queued()
        assertEquals(listOf(false, true), results)
        assertEquals(target, connector.currentNetwork)
        assertEquals(1, connectivity.listenerCount)
    }

    @Test
    fun queuedConfirmationCannotAdoptANewListenerOnTheSameHandle() {
        val wifi = configuration(149)
        val target = connectivity.addWifi(103, wifi.ssid, trusted = true)
        assertTrue(connector.bindVerifiedNetwork(target, wifi.ssid))
        SessionController.carWifiState.boundCarSsid = wifi.ssid
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        schedule = { queued = it }
        handoffCurrent(wifi, target, results, connector.confirmNetwork())
        val old = connectivity.registeredPassiveCallbacks.last()
        assertTrue(connector.bindVerifiedNetwork(target, wifi.ssid))
        old.onLost(target)
        queued()
        assertEquals(listOf(false), results)
        assertEquals(target, connector.currentNetwork)
        assertEquals(1, connectivity.listenerCount)
    }

    private fun assertInvalidatedSuggestion(
        channel: Int = 149,
        invalidate: (Network, WifiConfiguration) -> Unit,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        val first =
            whileWaitingForLock(wifi) { target ->
                schedule = { queued = it }
                handoffCurrent(wifi, target, results, connector.confirmNetwork())
                invalidate(target, wifi)
                queued()
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(listOf(false), results)
        assertReleased()
    }

    @Test
    fun queuedSuggestionObservationCannotBeRevivedBySameHandleRedelivery() {
        assertInvalidatedSuggestion { target, _ ->
            loseSuggestionOnly(target)
            connectivity.activeCallbacks.single().onAvailable(target)
            connectivity.activeCallbacks.single().onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
        }
    }

    @Test
    fun queuedSuggestionCannotBindAfterPermissionRevocation() {
        assertInvalidatedSuggestion { _, _ -> shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION) }
    }

    @Test
    fun queuedSuggestionCannotSurviveABandConflictAndRestoration() {
        assertInvalidatedSuggestion { target, wifi ->
            for (frequency in listOf(2412, 5745)) {
                val update = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = frequency)
                connectivity.activeCallbacks.single().onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(update)))
            }
        }
    }

    private fun conflictThenRestore(
        target: Network,
        wifi: WifiConfiguration,
        security: Boolean = true,
    ) {
        val conflict =
            connectivity.addWifi(
                102,
                if (security) wifi.ssid else syntheticWifiFixture("conflict").take(12),
                trusted = false,
                frequency = 5745,
                security = if (security) WifiInfo.SECURITY_TYPE_OPEN else WifiInfo.SECURITY_TYPE_PSK,
            )
        connectivity.activeCallbacks.single().onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(conflict)))
        deliver(wifi, 102)
    }

    @Test
    fun queuedSuggestionRejectsRestoredSecurityOnChannelZero() {
        assertInvalidatedSuggestion(0) { target, wifi -> conflictThenRestore(target, wifi) }
    }

    @Test
    fun queuedSuggestionRejectsRestoredSecurityOnKnownChannel() {
        assertInvalidatedSuggestion(149) { target, wifi -> conflictThenRestore(target, wifi) }
    }

    @Test
    fun queuedSuggestionAllowsBandChangesOnChannelZero() {
        val wifi = configuration(0)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        val first =
            whileWaitingForLock(wifi) { target ->
                schedule = { queued = it }
                confirmMatchedNetwork(wifi, target, results)
                val update = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 2412)
                connectivity.activeCallbacks.single().onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(update)))
                queued()
                assertEquals(listOf(true), results)
                assertEquals(target, connector.claimNetwork("channel-zero"))
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(2, connectivity.listenerCount)
    }

    private enum class QueuedChange {
        LOST,
        RENAMED,
        REVOKED,
        CANCELLED,
        NONE,
    }

    private fun assertQueuedBeforeSampling(
        channel: Int,
        late: Boolean,
        change: QueuedChange,
    ) {
        val wifi = configuration(channel)
        val results = mutableListOf<Boolean>()
        lateinit var queued: () -> Unit
        lateinit var selected: Network
        arrangeDelivery(wifi, late) { target ->
            selected = target
            onAnotherThread {
                schedule = { queued = it }
                confirmMatchedNetwork(wifi, target, results)
                assertTrue(results.isEmpty())
            }
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        when (change) {
            QueuedChange.LOST -> {
                loseSuggestionOnly(selected)
                deliver(wifi, 102)
            }
            QueuedChange.RENAMED -> conflictThenRestore(selected, wifi, security = false)
            QueuedChange.REVOKED -> shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
            QueuedChange.CANCELLED -> cancelled = true
            QueuedChange.NONE -> Unit
        }
        queued()
        if (change == QueuedChange.NONE) {
            assertEquals(listOf(true), results)
            loseSuggestionOnly(selected)
            assertEquals(selected, connector.claimNetwork("published"))
            assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
            assertEquals(2, connectivity.listenerCount)
        } else {
            assertEquals(listOf(false), results)
            assertNull(connector.claimNetwork("stopped"))
            assertReleased()
        }
    }

    @Test
    fun unsampledSuggestionReleasesOnLoss() = assertQueuedBeforeSampling(0, false, QueuedChange.LOST)

    @Test
    fun unsampledSuggestionReleasesOnNameConflict() = assertQueuedBeforeSampling(149, true, QueuedChange.RENAMED)

    @Test
    fun unsampledSuggestionReleasesOnRevocation() = assertQueuedBeforeSampling(149, false, QueuedChange.REVOKED)

    @Test
    fun unsampledSuggestionReleasesOnCancellation() = assertQueuedBeforeSampling(0, true, QueuedChange.CANCELLED)

    @Test
    fun unsampledKnownReleasesOnLoss() = assertQueuedBeforeSampling(149, false, QueuedChange.LOST)

    @Test
    fun unsampledLateZeroReleasesOnLoss() = assertQueuedBeforeSampling(0, true, QueuedChange.LOST)

    @Test
    fun unsampledLateKnownReleasesOnLoss() = assertQueuedBeforeSampling(149, true, QueuedChange.LOST)

    @Test
    fun unsampledZeroReleasesOnNameConflict() = assertQueuedBeforeSampling(0, false, QueuedChange.RENAMED)

    @Test
    fun unsampledKnownReleasesOnNameConflict() = assertQueuedBeforeSampling(149, false, QueuedChange.RENAMED)

    @Test
    fun unsampledLateZeroReleasesOnNameConflict() = assertQueuedBeforeSampling(0, true, QueuedChange.RENAMED)

    @Test
    fun unsampledZeroReleasesOnRevocation() = assertQueuedBeforeSampling(0, false, QueuedChange.REVOKED)

    @Test
    fun unsampledLateZeroReleasesOnRevocation() = assertQueuedBeforeSampling(0, true, QueuedChange.REVOKED)

    @Test
    fun unsampledLateKnownReleasesOnRevocation() = assertQueuedBeforeSampling(149, true, QueuedChange.REVOKED)

    @Test
    fun unsampledZeroReleasesOnCancellation() = assertQueuedBeforeSampling(0, false, QueuedChange.CANCELLED)

    @Test
    fun unsampledKnownReleasesOnCancellation() = assertQueuedBeforeSampling(149, false, QueuedChange.CANCELLED)

    @Test
    fun unsampledLateKnownReleasesOnCancellation() = assertQueuedBeforeSampling(149, true, QueuedChange.CANCELLED)

    @Test
    fun unsampledSuggestionSurvivesNormalConfirmation() = assertQueuedBeforeSampling(0, false, QueuedChange.NONE)

    @Test
    fun unsampledSuggestionSurvivesNormalKnownConfirmation() = assertQueuedBeforeSampling(149, false, QueuedChange.NONE)

    @Test
    fun unsampledSuggestionSurvivesLateConfirmation() = assertQueuedBeforeSampling(0, true, QueuedChange.NONE)

    @Test
    fun unsampledSuggestionSurvivesLateKnownConfirmation() = assertQueuedBeforeSampling(149, true, QueuedChange.NONE)

    @Test
    fun currentConfirmationCannotBeRefreshedAfterWaitingForAnEarlyResult() {
        val wifi = configuration(0)
        val target = connectivity.addWifi(103, wifi.ssid, trusted = true)
        connectivity.active = target
        val results = mutableListOf<Boolean>()
        val early = CompletableFuture<EarlyWifiJoinResult>()
        handoffCurrent(wifi, target, results, earlyJoin = early)
        assertTrue(results.isEmpty())
        connector.release()
        early.complete(EarlyWifiJoinResult.RETRYABLE_FAILURE)
        assertEquals(listOf(false), results)
        assertReleased()
    }

    private fun assertLostDuringPrompt(
        readable: Boolean,
        duringVerification: Boolean = false,
        handoff: (WifiConfiguration, MutableList<Boolean>) -> Unit,
    ) {
        val wifi = configuration(149)
        val sampled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CompletableFuture<List<Boolean>>()
        val first =
            try {
                beforePublication(wifi) { target ->
                    val listener = connectivity.registeredPassiveCallbacks.last()
                    if (!readable) shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
                    val pause = {
                        sampled.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    if (duringVerification) {
                        verifyNetwork = { ssid -> connector.verifiedWifiNetwork(ssid).also { pause() } }
                    } else {
                        verifyNetwork = { null }
                        onConfirmed = pause
                    }
                    thread {
                        runCatching {
                            mutableListOf<Boolean>().also { handoff(wifi, it) }
                        }.fold(completed::complete, completed::completeExceptionally)
                    }
                    assertTrue(sampled.await(5, TimeUnit.SECONDS))
                    listener.onLost(target)
                    loseSuggestionOnly(target)
                }
            } finally {
                release.countDown()
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(listOf(false), completed.get(5, TimeUnit.SECONDS))
        assertReleased()
    }

    @Test
    fun knownSsidConfirmationCannotAdoptALostHandleWhileCheckingThePrompt() {
        assertLostDuringPrompt(false) { wifi, results ->
            handoffCurrent(wifi, null, results, source = CarWifiHandoffSource.KNOWN_SSID)
        }
    }

    @Test
    fun waitingForKnownWifiCannotAdoptALostHandleAfterNameOnlyConfirmation() {
        assertLostDuringPrompt(true) { wifi, results ->
            joiner.waitForKnownWifiThenContinue(wifi.ssid, "known", null, { false }) { results += it }
        }
    }

    @Test
    fun waitingForKnownWifiCannotAdoptALostHandleAfterUnreadableConfirmation() {
        assertLostDuringPrompt(false) { wifi, results ->
            joiner.waitForKnownWifiThenContinue(wifi.ssid, "unknown", null, { false }) { results += it }
        }
    }

    @Test
    fun waitingForKnownWifiCannotBindAnExpiredVerifiedHandle() {
        assertLostDuringPrompt(true, duringVerification = true) { wifi, results ->
            joiner.waitForKnownWifiThenContinue(wifi.ssid, "verified", null, { false }) { results += it }
        }
    }

    @Test
    fun lateKnownHandoffCannotBindAnExpiredVerifiedHandle() {
        assertLostDuringPrompt(true, duringVerification = true) { wifi, results ->
            handoffCurrent(wifi, null, results, source = CarWifiHandoffSource.KNOWN_SSID)
        }
    }

    @Test
    fun waitingForManualWifiCannotBindAnExpiredVerifiedHandle() {
        assertLostDuringPrompt(true, duringVerification = true) { wifi, results ->
            joiner.waitForManualWifiThenContinue(wifi, { false }) { results += it }
        }
    }

    @Test
    fun manualConfirmationCannotSwitchToAnotherNetworkAfterCheckingThePrompt() {
        val wifi = configuration(0)
        shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val original = connectivity.addWifi(103, wifi.ssid, trusted = true)
        val replacement = connectivity.addWifi(104, wifi.ssid, trusted = true)
        connectivity.active = original
        onConfirmed = { connectivity.active = replacement }
        joiner.manualJoinCarWifi(wifi)
        assertEquals(replacement, connectivity.active)
        assertReleased()
    }

    @Test
    fun confirmationWaitingForTheGuardCannotRebindALostCandidateAfterRollback() {
        val wifi = configuration(149)
        val waiting = CompletableFuture<Unit>()
        val release = CountDownLatch(1)
        val completed = CompletableFuture<List<Boolean>>()
        val first =
            try {
                beforePublication(wifi) { target ->
                    loseSuggestionOnly(target)
                    thread {
                        synchronized(bindingLock) {
                            val waiter =
                                thread {
                                    runCatching {
                                        mutableListOf<Boolean>().also { handoffCurrent(wifi, target, it) }
                                    }.fold(completed::complete, completed::completeExceptionally)
                                }
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (!completed.isDone &&
                                (waiter.state != Thread.State.BLOCKED || waiter.stackTrace.firstOrNull()?.methodName != "bind") &&
                                System.nanoTime() < deadline
                            ) {
                                Thread.yield()
                            }
                            if (completed.isDone || waiter.state == Thread.State.BLOCKED) {
                                waiting.complete(Unit)
                            } else {
                                waiting.completeExceptionally(AssertionError())
                            }
                            release.await(5, TimeUnit.SECONDS)
                        }
                    }
                    waiting.get(5, TimeUnit.SECONDS)
                }
            } finally {
                release.countDown()
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(listOf(false), completed.get(5, TimeUnit.SECONDS))
        assertReleased()
        assertEquals(1, announcements)
    }

    @Test
    fun sameConfigurationSharesTheFutureAndReusesTheBindingOnlyAfterPublication() {
        val wifi = configuration(149)
        lateinit var shared: CompletableFuture<EarlyWifiJoinResult>
        val first =
            beforePublication(wifi, late = true) { target ->
                shared = reserve(wifi.copy(), automatic = true)
                assertFalse(shared.isDone)
                assertEquals(target, connector.currentNetwork)
                assertFalse(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
                joiner.prewarmPersistentSuggestion(wifi)
            }
        assertSame(first, shared)
        assertEquals(EarlyWifiJoinResult.JOINED, shared.getNow(null))
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        assertSame(first, reserve(wifi.copy(), automatic = true))
        val reuse = CompletableFuture<EarlyWifiJoinResult>()
        joiner.autoJoinCarWifi(wifi, earlyJoin = reuse)
        assertEquals(EarlyWifiJoinResult.JOINED, reuse.getNow(null))
        val results = mutableListOf<Boolean>()
        handoffCurrent(wifi, checkNotNull(connector.currentNetwork), results)
        assertEquals(listOf(true), results)
        assertEquals(1, announcements)
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(2, connectivity.listenerCount)
    }

    @Test
    fun lostSuggestionCannotBeClaimedBeforePublicationEvenIfCapabilitiesRemainVisible() {
        val wifi = configuration(149)
        val first =
            beforePublication(wifi) { target ->
                loseSuggestionOnly(target)
                assertNull(connector.claimNetwork("late"))
            }
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, first.getNow(null))
        assertReleased()
    }

    @Test
    fun cancellationAfterClaimCannotRollBackTheNewConsumer() {
        val wifi = configuration(0)
        val first =
            beforePublication(wifi) { target ->
                assertEquals(target, connector.claimNetwork("earlier"))
                cancelled = true
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        val claimed = checkNotNull(connector.networkFor("earlier"))
        assertEquals(claimed, manager.boundNetworkForProcess)
        assertEquals(2, connectivity.listenerCount)
        var notified = false
        connector.onNetworkLost = { _, claim -> notified = claim == "earlier" }
        connectivity.lose(claimed)
        assertTrue(notified)
    }

    private fun assertRetryAfterClaimLoss(lose: (Network, ConnectivityManager.NetworkCallback) -> Unit) {
        val wifi = configuration(149)
        val first =
            beforePublication(wifi, late = true) { target ->
                assertEquals(target, connector.claimNetwork("consumer"))
                cancelled = true
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        val claimed = checkNotNull(connector.networkFor("consumer"))
        val listener = connectivity.registeredPassiveCallbacks.last()
        connector.onNetworkLost = { _, claim ->
            assertEquals("consumer", claim)
            losses++
        }
        cancelled = false
        lose(claimed, listener)
        assertNull(connector.networkFor("consumer"))
        val stillPending = connector.pendingNetwork != null
        assertFalse(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        if (manager.getNetworkCapabilities(claimed) != null) {
            val results = mutableListOf<Boolean>()
            handoffCurrent(wifi, claimed, results)
            assertEquals(listOf(false), results)
            connectivity.lose(claimed)
        }
        lateinit var newer: Network
        onSleep = { newer = deliver(wifi, 103) }
        val retry = CompletableFuture<EarlyWifiJoinResult>()
        joiner.autoJoinCarWifi(wifi, earlyJoin = retry)
        assertEquals(EarlyWifiJoinResult.JOINED, retry.getNow(null))
        assertFalse(stillPending)
        listener.onLost(claimed)
        assertEquals(newer, connector.currentNetwork)
        assertEquals(newer, manager.boundNetworkForProcess)
        assertEquals(2, announcements)
        assertEquals(2, connectivity.listenerCount)
        assertEquals(0, prompts)
    }

    @Test
    fun suggestionCanJoinAgainAfterTheClaimedNetworkIsLost() {
        assertRetryAfterClaimLoss { claimed, _ -> connectivity.lose(claimed) }
        assertEquals(1, losses)
    }

    @Test
    fun suggestionCanJoinAgainIfLossNotificationTrailsInvalidation() {
        assertRetryAfterClaimLoss { claimed, _ -> connectivity.setNetworkCapabilities(claimed, null) }
        assertEquals(0, losses)
    }

    @Test
    fun lossOfTheClaimedListenerDoesNotAuthorizeAStaleConfirmation() {
        assertRetryAfterClaimLoss { claimed, listener -> listener.onLost(claimed) }
        assertEquals(1, losses)
    }

    @Test
    fun suggestionLossAloneCannotDislodgeTheConsumerWhileListenerLossIsPending() {
        assertRetryAfterClaimLoss { claimed, listener ->
            loseSuggestionOnly(claimed)
            assertEquals(claimed, connector.networkFor("consumer"))
            assertEquals(claimed, manager.boundNetworkForProcess)
            assertEquals(0, losses)
            listener.onLost(claimed)
        }
        assertEquals(1, losses)
    }

    @Test
    fun cancellationWithoutClaimCannotPublishOrLeaveAReusableBinding() {
        val wifi = configuration(0)
        val first = beforePublication(wifi, late = true) { cancelled = true }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertReleased()
        assertEquals(0, prompts)
    }

    @Test
    fun independentHandoffCanReallyRebindAnotherNetworkBeforeOldPublication() {
        val wifi = configuration(149)
        val results = mutableListOf<Boolean>()
        lateinit var newer: Network
        val first =
            beforePublication(wifi) { target ->
                val listener = connectivity.registeredPassiveCallbacks.last()
                newer = connectivity.addWifi(103, wifi.ssid, trusted = false, frequency = 5745)
                handoffCurrent(wifi, newer, results)
                assertEquals(listOf(true), results)
                assertEquals(newer, manager.boundNetworkForProcess)
                listener.onLost(target)
                loseSuggestionOnly(target)
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(newer, connector.currentNetwork)
        assertEquals(newer, manager.boundNetworkForProcess)
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        assertEquals(0, losses)
        connectivity.lose(newer)
        assertEquals(1, losses)
    }

    @Test
    fun endpointCannotAdoptAnotherConfigurationBeforePublication() {
        val wifi = configuration(149)
        val next = wifi.copy(passphrase = syntheticWifiFixture("endpoint-replacement"))
        val results = mutableListOf<Boolean>()
        val first =
            beforePublication(wifi, late = true) {
                handoffCached(next, results)
                assertEquals(listOf(false), results)
                assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, observations.wifiJoin(next)?.getNow(null))
            }
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertReleased()
        assertEquals(1, announcements)
        assertEquals(1, connectivity.activeRequests.size)
    }

    @Test
    fun finalRollbackDoesNotWaitForAnotherJoinHoldingTheBindingLock() {
        val wifi = configuration(149)
        val held = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val completedWithoutLock = CompletableFuture<Boolean>()
        arrangeDelivery(wifi)
        onAnnounce = {
            onCheck = {
                if (!Thread.holdsLock(bindingLock)) {
                    onCheck = {}
                    thread {
                        synchronized(bindingLock) {
                            held.countDown()
                            completedWithoutLock.complete(finished.await(5, TimeUnit.SECONDS))
                        }
                    }
                    assertTrue(held.await(5, TimeUnit.SECONDS))
                    loseSuggestionOnly(checkNotNull(connector.currentNetwork))
                }
            }
        }
        val first =
            try {
                start(wifi)
            } finally {
                finished.countDown()
            }
        assertTrue(completedWithoutLock.get(5, TimeUnit.SECONDS))
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, first.getNow(null))
        assertReleased()
    }

    @Test
    fun rejectedSuggestionDoesNotUnbindAnIndependentlyEstablishedConnection() {
        val wifi = configuration(0)
        lateinit var existing: Network
        onSleep = {
            existing = deliver(wifi, 102)
            check(connector.bindVerifiedNetwork(existing, wifi.ssid))
            SessionController.carWifiState.boundCarSsid = wifi.ssid
        }
        afterBind = ::loseSuggestionOnly
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, first.getNow(null))
        assertEquals(existing, manager.boundNetworkForProcess)
        assertEquals(existing, connector.currentNetwork)
        assertTrue(SessionController.carWifiState.boundCarSsid == wifi.ssid)
        assertEquals(0, announcements)
        connectivity.lose(existing)
        assertEquals(1, losses)
    }

    @Test
    fun aNewBindingListenerCannotBeUsedOrRetiredByThePreviousJoin() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        lateinit var newer: Network
        afterBind = {
            connectivity.onPassiveRegistration = null
            newer = connectivity.addWifi(103, wifi.ssid, trusted = false, frequency = 5745)
            check(connector.bindVerifiedNetwork(newer, wifi.ssid))
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertEquals(0, prompts)
        assertEquals(0, announcements)
        assertEquals(newer, manager.boundNetworkForProcess)
        assertEquals(2, connectivity.listenerCount)
        connectivity.lose(newer)
        assertEquals(1, losses)
    }

    @Test
    fun independentLocalVerificationWithoutASuggestionCallbackStillWorks() {
        val wifi = configuration(149, "another-brand")
        onSleep = { connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 5745) }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.JOINED, first.getNow(null))
        assertSame(first, reserve(wifi.copy(), automatic = true))
        assertTrue(joiner.hasLiveBinding(wifi, wifi.observation?.binding))
        assertEquals(1, connectivity.activeRequests.size)
        assertEquals(2, connectivity.listenerCount)
        assertEquals(1, announcements)
        assertEquals(0, prompts)
    }

    @Test
    fun lostAndRedeliveredSameHandleCannotReviveTheOldCandidate() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        afterBind = { target ->
            loseSuggestionOnly(target)
            connectivity.activeCallbacks.single().onAvailable(target)
            connectivity.activeCallbacks.single().onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
        }
        assertRetryable(wifi, start(wifi))
    }

    @Test
    fun conflictingThenRestoredBandCannotReviveTheSampledCandidate() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        afterBind = { target ->
            val callback = connectivity.activeCallbacks.single()
            val wrong = connectivity.addWifi(102, wifi.ssid, trusted = false, frequency = 2412)
            assertEquals(target, wrong)
            callback.onCapabilitiesChanged(wrong, checkNotNull(manager.getNetworkCapabilities(wrong)))
            assertEquals(target, deliver(wifi, 102))
        }
        assertRetryable(wifi, start(wifi))
    }

    @Test
    fun lostSubmissionCannotClearANewerListenerOnTheSameHandle() {
        val wifi = configuration(149)
        val replacement = CarWifiLink.SuggestionOwner(wifi.channel, wifi.securityType)
        arrangeDelivery(wifi)
        afterBind = { target ->
            loseSuggestionOnly(target)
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
            connectivity.activeCallbacks.single().onAvailable(target)
            connectivity.activeCallbacks.single().onCapabilitiesChanged(target, checkNotNull(manager.getNetworkCapabilities(target)))
            check(connector.bindVerifiedNetwork(target, wifi.ssid))
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertTrue(connector.ownsSuggestion(replacement, checkNotNull(connector.currentNetwork)))
        assertEquals(connector.currentNetwork, manager.boundNetworkForProcess)
        assertEquals(2, connectivity.listenerCount)
        assertEquals(0, announcements)
        assertEquals(0, prompts)
    }

    @Test
    fun changedCredentialAfterLossCannotInheritTheOldProcessBinding() {
        val wifi = configuration(149)
        val next = wifi.copy(passphrase = syntheticWifiFixture("changed"))
        val replacement = CarWifiLink.SuggestionOwner(next.channel, next.securityType)
        arrangeDelivery(wifi)
        afterBind = { target ->
            afterBind = {}
            loseSuggestionOnly(target)
            check(connector.suggestCarPlayNetwork(next.ssid, next.passphrase, next.securityType, next.channel, true, replacement))
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        assertTrue(connector.ownsSuggestion(replacement))
        assertNull(connector.currentNetwork)
        assertEquals(1, connectivity.listenerCount)
        assertEquals(0, prompts)
        onSleep = {}
        val second = start(next)
        assertEquals(EarlyWifiJoinResult.RETRYABLE_FAILURE, second.getNow(null))
        assertEquals(0, announcements)
        assertEquals(1, prompts)
        assertReleased()
    }

    @Test
    fun rollbackAfterCancellationPreservesAClaimAndItsLossListener() {
        val wifi = configuration(149)
        arrangeDelivery(wifi)
        afterBind = { target ->
            assertEquals(target, connector.claimNetwork("consumer"))
            cancelled = true
        }
        val first = start(wifi)
        assertEquals(EarlyWifiJoinResult.STOPPED, first.getNow(null))
        val claimed = checkNotNull(connector.networkFor("consumer"))
        assertEquals(claimed, manager.boundNetworkForProcess)
        assertEquals(2, connectivity.listenerCount)
        assertEquals(0, prompts)
        assertEquals(0, announcements)
        var notified = false
        connector.onNetworkLost = { _, claim -> notified = claim == "consumer" }
        connectivity.lose(claimed)
        assertTrue(notified)
    }

    @Test
    fun lateLossAfterGuardCannotBeAdoptedByTheCachedEndpointFallback() {
        val wifi = configuration(149)
        arrangeDelivery(wifi, late = true)
        afterBind = ::loseSuggestionOnly
        val results = mutableListOf<Boolean>()
        observations.begin(wifi.observation)
        handoffCached(wifi, results)
        assertEquals(listOf(false), results)
        assertRetryable(wifi, checkNotNull(observations.wifiJoin(wifi)))
    }

    private fun handoffCached(
        wifi: WifiConfiguration,
        results: MutableList<Boolean>,
    ) {
        val request =
            CarWifiHandoffRequest<Network>(
                sourceLabel = "cached",
                source = CarWifiHandoffSource.KNOWN_SSID,
                ssid = wifi.ssid,
                accessoryWifi = null,
                cachedWifi = wifi,
                verifiedCurrentNetwork = null,
                requireCurrentBinding = false,
                pendingEndpoint = null,
                targetCurrent = { true },
                scopeActive = { true },
                retryCancelled = { false },
                handoffCancelled = { false },
                freshInvite = { false },
                continueWithNetwork = { results += it },
                releaseHandoff = {},
                clearCachedCredentials = { error("unexpected cache cleanup") },
                reserveJoin = { proposed, retry -> observations.startWifiJoin(wifi, proposed, retry) },
            )
        assertTrue(joiner.dispatchHandoff(request))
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
