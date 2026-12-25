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
import com.mcarplay.app.VerifiedWifiSelection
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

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
    private var afterBind: (Network) -> Unit = {}
    private var onSuccessLog: () -> Unit = {}
    private var onAnnounce: () -> Unit = {}
    private var onPrompt: () -> Unit = {}
    private var onCheck: () -> Unit = {}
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
                assertEquals(R.string.sc_join_failed_title.toString(), prompt.title)
                prompts++
                onPrompt()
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
                val bound = bind.invoke(SessionController, ssid, network, checked, required, false) as Boolean
                if (bound) afterBind(checkNotNull(network))
                bound
            },
            verifiedNetworkFor = { verifyNetwork(it) },
            reannounce = { _, _, _ ->
                announcements++
                onAnnounce()
            },
            background = { _, run -> run() },
            uptimeMillis = SystemClock::uptimeMillis,
            sleep = { millis ->
                SystemClock.sleep(millis)
                onSleep()
            },
            openWlanSettings = {},
            copyHotspotPsk = {},
            log = { if (it.contains("已通过持久 MAC 网络建议加入")) onSuccessLog() },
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

    private fun arrangeDelivery(
        wifi: WifiConfiguration,
        late: Boolean = false,
        duringRegistration: (Network) -> Unit = {},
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
            } else if (late && connectivity.registeredPassiveCallbacks.size == 3) {
                assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED))
                connectivity.lose(other)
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
        network: Network,
        results: MutableList<Boolean>,
    ) {
        val request =
            CarWifiHandoffRequest(
                sourceLabel = "confirmed",
                source = CarWifiHandoffSource.CURRENT_NETWORK,
                ssid = wifi.ssid,
                accessoryWifi = null,
                cachedWifi = null,
                verifiedCurrentNetwork = network,
                requireCurrentBinding = false,
                pendingEndpoint = null,
                targetCurrent = { true },
                scopeActive = { true },
                retryCancelled = { false },
                handoffCancelled = { false },
                freshInvite = { false },
                continueWithNetwork = { results += it },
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
