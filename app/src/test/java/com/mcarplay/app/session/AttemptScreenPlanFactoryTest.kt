package com.mcarplay.app.session

import android.content.Context
import android.net.Network
import com.mcarplay.app.CtrlInviteEvidence
import com.mcarplay.app.VideoEndCapture
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest
import com.mcarplay.app.airplay.DisplaySurfaceReport
import com.mcarplay.app.airplay.ModeArbiter
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.compat.ScreenReturnStrategy
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowNetwork
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Slice 1 (`AttemptScreenPlanFactory`) 单元测试：缩放对齐、实验几何收敛、帧采样节流与 onEnded 守卫。 */
@RunWith(RobolectricTestRunner::class)
class AttemptScreenPlanFactoryTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val observation = ReceiverObservation(binding = "screen-plan-binding", epoch = 2, session = 4)

    @Test
    fun buildScalesEvenAlignedWithMinimumBoundsAndDashboardOmitsExternalSource() {
        val client = StreamPipelineTestSupport.client()
        val policy = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        val factory = AttemptScreenPlanFactory(environmentSampleMs = 5_000L)
        val dashboardPort = FakePort()
        val carLifePort = FakePort()

        try {
            val smallAttempt = Attempt(input("10.0.0.1"), RealAttemptScope("plan-small", observation))
            val dashboardBuilt =
                factory.build(
                    attempt = smallAttempt,
                    client = client,
                    setup = setup(width = 401, height = 201),
                    host = "10.0.0.1",
                    screenPolicy = policy,
                    useDashboard = true,
                    scalePercent = 50,
                    targetFps = 30,
                    port = dashboardPort,
                )

            assertEquals(320, dashboardBuilt.width)
            assertEquals(180, dashboardBuilt.height)
            assertEquals(50, dashboardBuilt.scalePercent)
            assertEquals(30, dashboardBuilt.targetFps)
            assertNull(dashboardBuilt.plan.externalVideoSource)
            assertTrue(dashboardPort.logs.any { it.contains("DISPLAY: 流 401x201 → 320x180（50%）@30fps") })

            val normalAttempt = Attempt(input("10.0.0.1"), RealAttemptScope("plan-normal", observation))
            val carLifeBuilt =
                factory.build(
                    attempt = normalAttempt,
                    client = client,
                    setup = setup(width = 1281, height = 721),
                    host = "10.0.0.1",
                    screenPolicy = policy,
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 60,
                    port = carLifePort,
                )

            assertEquals(1280, carLifeBuilt.width)
            assertEquals(720, carLifeBuilt.height)
            assertNotNull(carLifeBuilt.plan.externalVideoSource)
            carLifeBuilt.plan.externalVideoSource!!.requestKeyFrame()
            assertEquals(1, carLifePort.currentCarLifeCalls)
        } finally {
            client.close()
        }
    }

    @Test
    fun buildCapsExperimentalPanelGeometryWithinCanvasLimitsAndWiresConfigObserver() {
        val client = StreamPipelineTestSupport.client()
        val policy = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        val factory = AttemptScreenPlanFactory(environmentSampleMs = 5_000L)
        val expPort = FakePort()
        val normalPort = FakePort()

        try {
            val targetGeometry = 2560 to 1600
            val (expectedW, expectedH) =
                DisplaySurfaceReport.fitWithinCanvasLimits(
                    ((2560 * 1.6f).toInt().coerceAtLeast(320) / 2) * 2,
                    ((1600 * 1.6f).toInt().coerceAtLeast(180) / 2) * 2,
                )
            val expAttempt = Attempt(input("10.0.0.2"), RealAttemptScope("plan-exp", observation))
            val expBuilt =
                factory.build(
                    attempt = expAttempt,
                    client = client,
                    setup = setup(width = 2560, height = 1600, experimental = targetGeometry),
                    host = "10.0.0.2",
                    screenPolicy = policy,
                    useDashboard = false,
                    scalePercent = 160,
                    targetFps = 30,
                    port = expPort,
                )

            assertEquals(expectedW, expBuilt.width)
            assertEquals(expectedH, expBuilt.height)
            assertTrue(expPort.logs.any { it.contains("DISPLAY: 实验画布") })
            assertTrue(expPort.logs.any { it.contains("EVENT: 实验面板几何 2560x1600") })

            val observer = expBuilt.plan.hooks.newVideoConfigObserver()
            assertNotNull(observer)
            observer!!.invoke(1920, 1080)
            assertEquals(1, expPort.panelExperimentCalls.size)
            assertEquals(targetGeometry to (1920 to 1080), expPort.panelExperimentCalls.single())

            val normalAttempt = Attempt(input("10.0.0.2"), RealAttemptScope("plan-no-exp", observation))
            val normalBuilt =
                factory.build(
                    attempt = normalAttempt,
                    client = client,
                    setup = setup(width = 1280, height = 720, experimental = null),
                    host = "10.0.0.2",
                    screenPolicy = policy,
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = normalPort,
                )

            assertNull(normalBuilt.plan.hooks.newVideoConfigObserver())
        } finally {
            client.close()
        }
    }

    @Test
    fun videoFrameObserverFiresFirstFrameOnceAndThrottlesEnvironmentSampling() {
        val client = StreamPipelineTestSupport.client()
        val policy = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        var nowMs = 1_000L
        val factory =
            AttemptScreenPlanFactory(
                nowUptimeMillis = { nowMs },
                environmentSampleMs = 5_000L,
            )
        val port = FakePort()

        try {
            val attempt = Attempt(input("10.0.0.3"), RealAttemptScope("plan-frames", observation))
            val built =
                factory.build(
                    attempt = attempt,
                    client = client,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.3",
                    screenPolicy = policy,
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = port,
                )

            val observer = built.plan.hooks.newVideoFrameObserver()
            observer(100)
            nowMs = 3_000L
            observer(200)
            nowMs = 6_000L
            observer(300)

            assertEquals(listOf(100, 200, 300), port.frameBytes)
            assertEquals(1, port.firstFrameCount)
            assertEquals(2, port.environmentSampleCount)
            assertEquals(6_000L, port.lastEnvironmentSampleAtMs)
        } finally {
            client.close()
        }
    }

    @Test
    fun onEndedShortCircuitsDuringRebuildAndNotifiesSameNetworkOtherwise() {
        val rebuildPolicy =
            ReceiverCompatibility
                .resolve(ReceiverProfile.Signals())
                .copy(rebuildScreenOnResourceReturn = true)
        val factory = AttemptScreenPlanFactory(environmentSampleMs = 5_000L)
        val sender = StreamPipelineTestSupport.sender()
        val peer = AirPlayRecordLifecycleTest.Peer()
        val liveClient = connectedClient(peer.port)
        val inactiveClient = StreamPipelineTestSupport.client()
        val executor = Executors.newSingleThreadExecutor()

        try {
            assertTrue(
                executor
                    .submit(Callable { liveClient.reconnect() && liveClient.record() })
                    .get(5, TimeUnit.SECONDS),
            )
            assertNotNull(peer.next())
            liveClient.modes.onChangeModes(
                mapOf(
                    "resources" to
                        listOf(
                            mapOf(
                                "resourceID" to 1L,
                                "transferType" to 3L,
                                "transferPriority" to 500L,
                                "takeConstraint" to 100L,
                                "borrowConstraint" to 100L,
                            ),
                        ),
                ),
            )
            assertTrue(liveClient.modes.screenNeedsRebuild)
            assertTrue(liveClient.sessionActive)

            val rebuildPort =
                FakePort(
                    currentClient = true,
                    currentSender = { it === sender },
                )
            val rebuildAttempt = Attempt(input("10.0.0.4"), RealAttemptScope("plan-rebuild", observation))
            val rebuildPlan =
                factory.build(
                    attempt = rebuildAttempt,
                    client = liveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.4",
                    screenPolicy = rebuildPolicy,
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = rebuildPort,
                )

            rebuildPlan.plan.hooks.onSenderCreated(sender)
            rebuildPlan.plan.hooks.onEnded(sender)

            assertTrue(rebuildPort.logs.any { it.contains("SCREEN: 主屏让出后视频端口已关闭，等待车机归还主屏") })
            assertTrue(rebuildPort.endedCaptures.isEmpty())
            assertTrue(rebuildPort.sameNetworkInvites.isEmpty())

            liveClient.modes.onUserRequestedUi(takeAudio = false)
            assertTrue(liveClient.modes.phoneOwnsScreen)
            assertTrue(liveClient.modes.screenNeedsRebuild)
            val noRebuildPort =
                FakePort(
                    currentClient = true,
                    currentSender = { it === sender },
                )
            val noRebuildPlan =
                factory.build(
                    attempt = rebuildAttempt,
                    client = liveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.4",
                    screenPolicy = rebuildPolicy.copy(screenReturn = ScreenReturnStrategy.NO_REBUILD),
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = noRebuildPort,
                )
            assertTrue(noRebuildPlan.plan.phoneOwnsScreen())
            noRebuildPlan.plan.hooks.onSenderCreated(sender)
            noRebuildPlan.plan.hooks.onEnded(sender)
            assertEquals(1, noRebuildPort.endedCaptures.size)
            assertFalse(noRebuildPort.logs.any { it.contains("SCREEN: 主屏让出后视频端口已关闭，等待车机归还主屏") })

            val networkA = ShadowNetwork.newInstance(101)
            val networkB = ShadowNetwork.newInstance(202)
            val invite = CtrlInviteEvidence(receivedAtMillis = 42L, target = "10.0.0.5", localAddress = null, network = networkA)
            val sameNetPort =
                FakePort(
                    currentClient = true,
                    currentSender = { it === sender },
                    network = networkA,
                    inviteEvidence = invite,
                )
            val sameNetAttempt = Attempt(input("10.0.0.5"), RealAttemptScope("plan-same-net", observation))
            val sameNetPlan =
                factory.build(
                    attempt = sameNetAttempt,
                    client = inactiveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.5",
                    screenPolicy = ReceiverCompatibility.resolve(ReceiverProfile.Signals()),
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = sameNetPort,
                )

            sameNetPlan.plan.hooks.onSenderCreated(sender)
            sameNetPlan.plan.hooks.onEnded(sender)

            assertEquals(1, sameNetPort.endedCaptures.size)
            val capture = sameNetPort.endedCaptures.single()
            assertSame(sender, capture.senderIdentity())
            assertEquals(sameNetAttempt.diagnosticAttempt, capture.attempt)
            assertEquals("10.0.0.5", capture.peerAddress)
            capture.closeDashboard()
            assertEquals(1, sameNetPort.closeDashboardCount)
            assertEquals(listOf<CtrlInviteEvidence<Network>?>(invite), sameNetPort.sameNetworkInvites)

            val diffNetPort =
                FakePort(
                    currentClient = true,
                    currentSender = { it === sender },
                    network = networkA,
                    inviteEvidence = invite,
                )
            val diffNetPlan =
                factory.build(
                    attempt = Attempt(input("10.0.0.6"), RealAttemptScope("plan-diff-net", observation)),
                    client = inactiveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.6",
                    screenPolicy = ReceiverCompatibility.resolve(ReceiverProfile.Signals()),
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = diffNetPort,
                )

            diffNetPlan.plan.hooks.onSenderCreated(sender)
            diffNetPort.network = networkB
            diffNetPlan.plan.hooks.onEnded(sender)

            assertEquals(1, diffNetPort.endedCaptures.size)
            assertTrue(diffNetPort.sameNetworkInvites.isEmpty())
        } finally {
            sender.stop()
            liveClient.close()
            inactiveClient.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun userReturnTeardownPolicyGatesPhoneOwnershipAndEndedOnlyWhileUserYieldPending() {
        val teardownPolicy =
            ReceiverCompatibility
                .resolve(ReceiverProfile.Signals())
                .copy(teardownScreenOnUserReturn = true)
        val factory = AttemptScreenPlanFactory(environmentSampleMs = 5_000L)
        val sender = StreamPipelineTestSupport.sender()
        val peer = AirPlayRecordLifecycleTest.Peer()
        val liveClient = connectedClient(peer.port)
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(
                executor
                    .submit(Callable { liveClient.reconnect() && liveClient.record() })
                    .get(5, TimeUnit.SECONDS),
            )
            assertNotNull(peer.next())
            liveClient.modes.onUserReturnedToCar()
            assertTrue(liveClient.modes.screenYieldedByUserReturn)
            assertTrue(liveClient.modes.screenNeedsRebuild)

            val returnPort = FakePort(currentClient = true, currentSender = { it === sender })
            val returnPlan =
                factory.build(
                    attempt = Attempt(input("10.0.0.4"), RealAttemptScope("plan-user-return", observation)),
                    client = liveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.4",
                    screenPolicy = teardownPolicy,
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = returnPort,
                )
            assertFalse(returnPlan.plan.phoneOwnsScreen())
            returnPlan.plan.hooks.onSenderCreated(sender)
            returnPlan.plan.hooks.onEnded(sender)
            assertTrue(returnPort.logs.any { it.contains("SCREEN: 主屏让出后视频端口已关闭，等待车机归还主屏") })
            assertTrue(returnPort.endedCaptures.isEmpty())

            val noRebuildPort = FakePort(currentClient = true, currentSender = { it === sender })
            val noRebuildPlan =
                factory.build(
                    attempt = Attempt(input("10.0.0.4"), RealAttemptScope("plan-no-rebuild", observation)),
                    client = liveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.4",
                    screenPolicy = teardownPolicy.copy(screenReturn = ScreenReturnStrategy.NO_REBUILD),
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = noRebuildPort,
                )
            noRebuildPlan.plan.hooks.onSenderCreated(sender)
            noRebuildPlan.plan.hooks.onEnded(sender)
            assertEquals(1, noRebuildPort.endedCaptures.size)
            assertFalse(noRebuildPort.logs.any { it.contains("SCREEN: 主屏让出后视频端口已关闭，等待车机归还主屏") })

            liveClient.modes.onUserRequestedUi(takeAudio = false)
            assertTrue(liveClient.modes.phoneOwnsScreen)
            assertTrue(liveClient.modes.screenYieldedByUserReturn)
            val pendingPort = FakePort(currentClient = true, currentSender = { it === sender })
            val pendingPlan =
                factory.build(
                    attempt = Attempt(input("10.0.0.4"), RealAttemptScope("plan-pending-return", observation)),
                    client = liveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.4",
                    screenPolicy = teardownPolicy,
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = pendingPort,
                )
            assertFalse("待重建的用户返回仍须暂停新帧", pendingPlan.plan.phoneOwnsScreen())
            liveClient.modes.onScreenStreamRestored()
            assertFalse(liveClient.modes.screenYieldedByUserReturn)
            assertTrue("重建完成并归还主屏后可恢复输出", pendingPlan.plan.phoneOwnsScreen())

            liveClient.modes.onChangeModes(
                mapOf(
                    "resources" to
                        listOf(
                            mapOf(
                                "resourceID" to 1L,
                                "transferType" to 1L,
                                "transferPriority" to 500L,
                                "takeConstraint" to 500L,
                            ),
                        ),
                ),
            )
            liveClient.modes.onUserRequestedUi(takeAudio = false)
            assertTrue(liveClient.modes.phoneOwnsScreen)
            assertTrue(liveClient.modes.screenNeedsRebuild)
            assertFalse(liveClient.modes.screenYieldedByUserReturn)
            val borrowPort = FakePort(currentClient = true, currentSender = { it === sender })
            val borrowPlan =
                factory.build(
                    attempt = Attempt(input("10.0.0.4"), RealAttemptScope("plan-borrow", observation)),
                    client = liveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.4",
                    screenPolicy = teardownPolicy,
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = borrowPort,
                )
            assertTrue("车机借屏归还后保持原输出归属", borrowPlan.plan.phoneOwnsScreen())
            borrowPlan.plan.hooks.onSenderCreated(sender)
            borrowPlan.plan.hooks.onEnded(sender)
            assertEquals(1, borrowPort.endedCaptures.size)
            assertFalse(borrowPort.logs.any { it.contains("SCREEN: 主屏让出后视频端口已关闭，等待车机归还主屏") })
        } finally {
            sender.stop()
            liveClient.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun dashboardReturnWithTeardownPolicyKeepsOriginalOwnershipAndEndedPath() {
        val teardownPolicy =
            ReceiverCompatibility
                .resolve(ReceiverProfile.Signals())
                .copy(teardownScreenOnUserReturn = true)
        val factory = AttemptScreenPlanFactory(environmentSampleMs = 5_000L)
        val sender = StreamPipelineTestSupport.sender()
        val peer = AirPlayRecordLifecycleTest.Peer()
        val liveClient = connectedClient(peer.port)
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(
                executor
                    .submit(Callable { liveClient.reconnect() && liveClient.record() })
                    .get(5, TimeUnit.SECONDS),
            )
            assertNotNull(peer.next())
            liveClient.modes.onUserReturnedToCar(ModeArbiter.UserReturnSource.DASHBOARD)
            assertTrue(liveClient.modes.screenNeedsRebuild)
            assertFalse("自绘桌面返回不得标记 CarWith 用户返回实验", liveClient.modes.screenYieldedByUserReturn)
            assertFalse(liveClient.modes.phoneOwnsScreen)

            val returnPort = FakePort(currentClient = true, currentSender = { it === sender })
            val returnPlan =
                factory.build(
                    attempt = Attempt(input("10.0.0.4"), RealAttemptScope("plan-dashboard-return", observation)),
                    client = liveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.4",
                    screenPolicy = teardownPolicy,
                    useDashboard = true,
                    scalePercent = 100,
                    targetFps = 30,
                    port = returnPort,
                )
            assertFalse(returnPlan.plan.phoneOwnsScreen())
            returnPlan.plan.hooks.onSenderCreated(sender)
            returnPlan.plan.hooks.onEnded(sender)
            assertEquals("自绘桌面返回不套用用户返回的 onEnded 保护", 1, returnPort.endedCaptures.size)
            assertFalse(returnPort.logs.any { it.contains("SCREEN: 主屏让出后视频端口已关闭，等待车机归还主屏") })

            liveClient.modes.onUserRequestedUi(takeAudio = false)
            assertTrue(liveClient.modes.phoneOwnsScreen)
            assertFalse(liveClient.modes.screenYieldedByUserReturn)
            val reentryPort = FakePort(currentClient = true, currentSender = { it === sender })
            val reentryPlan =
                factory.build(
                    attempt = Attempt(input("10.0.0.4"), RealAttemptScope("plan-dashboard-reentry", observation)),
                    client = liveClient,
                    setup = setup(width = 1280, height = 720),
                    host = "10.0.0.4",
                    screenPolicy = teardownPolicy,
                    useDashboard = true,
                    scalePercent = 100,
                    targetFps = 30,
                    port = reentryPort,
                )
            assertTrue("自绘桌面重进保持原输出归属", reentryPlan.plan.phoneOwnsScreen())
        } finally {
            sender.stop()
            liveClient.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    private fun connectedClient(port: Int): AirPlayClient {
        val endpoint =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "test",
                passphrase = "",
                channel = 0,
                securityType = 0,
                airPlayPort = port,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = "320.17.7",
                ipAddresses = listOf("127.0.0.1"),
                receiverSignals = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"),
            )
        return AirPlayClient(endpoint, log = {})
    }

    private fun setup(
        width: Int,
        height: Int,
        experimental: Pair<Int, Int>? = null,
    ): AirPlayClient.SetupInfo =
        AirPlayClient.SetupInfo(
            eventPort = 1,
            timingPort = 2,
            keepAlivePort = null,
            enabledFeatures = emptyList(),
            displayWidth = width,
            displayHeight = height,
            displayUuid = "display-0",
            maxFps = 30,
            experimentalPanelGeometry = experimental,
        )

    private fun input(peerAddress: String): AttemptInput =
        AttemptInput(
            context = context,
            endpoint =
                Iap2SenderSession.CarPlayEndpoint(
                    ssid = "ssid",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = 7000,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = null,
                    ipAddresses = listOf(peerAddress),
                ),
            source = "test",
            peerAddress = peerAddress,
            verifiedCurrentNetwork = null,
            requireCurrentBinding = false,
            claimLease = null,
        )

    private class FakePort(
        var currentClient: Boolean = false,
        var currentSender: (VideoSender) -> Boolean = { false },
        var network: Network? = null,
        var inviteEvidence: CtrlInviteEvidence<Network>? = null,
    ) : AttemptScreenPlanPort {
        override var lastEnvironmentSampleAtMs: Long = 0L
        var currentCarLifeCalls = 0
        var closeDashboardCount = 0
        val frameBytes = mutableListOf<Int>()
        var firstFrameCount = 0
        var environmentSampleCount = 0
        val panelExperimentCalls = mutableListOf<Pair<Pair<Int, Int>, Pair<Int, Int>>>()
        val endedCaptures = mutableListOf<VideoEndCapture<VideoSender, CarLifeSession>>()
        val sameNetworkInvites = mutableListOf<CtrlInviteEvidence<Network>?>()
        val logs = mutableListOf<String>()

        override fun carLife(): CarLifeSession? = null

        override fun currentCarLife(): CarLifeSession? {
            currentCarLifeCalls++
            return null
        }

        override fun closeDashboard() {
            closeDashboardCount++
        }

        override fun isCurrentClient(): Boolean = currentClient

        override fun isCurrentVideoSender(sender: VideoSender): Boolean = currentSender(sender)

        override fun currentNetwork(): Network? = network

        override fun currentCtrlInviteEvidence(): CtrlInviteEvidence<Network>? = inviteEvidence

        override fun onScreenOutputSuspended(suspended: Boolean) = Unit

        override fun onVideoFrameSent(bytes: Int) {
            frameBytes += bytes
        }

        override fun onFirstVideoFrame() {
            firstFrameCount++
        }

        override fun onEnvironmentSampleDue() {
            environmentSampleCount++
        }

        override fun reportPanelExperiment(
            target: Pair<Int, Int>,
            actualWidth: Int,
            actualHeight: Int,
            lastReported: AtomicReference<Pair<Int, Int>?>,
        ) {
            panelExperimentCalls += target to (actualWidth to actualHeight)
        }

        override fun handleVideoEnded(capture: VideoEndCapture<VideoSender, CarLifeSession>) {
            endedCaptures += capture
        }

        override fun onScreenStreamEndedOnSameNetwork(inviteBeforeStream: CtrlInviteEvidence<Network>?) {
            sameNetworkInvites += inviteBeforeStream
        }

        override fun appendLog(line: String) {
            logs += line
        }
    }
}
