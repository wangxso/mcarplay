package com.mcarplay.app.session

import android.content.Context
import android.net.Network
import com.mcarplay.app.CtrlInviteEvidence
import com.mcarplay.app.VideoEndCapture
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.DisplayGeometry
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.atomic.AtomicReference

/**
 * C4-3 boundary: the snapshot changes the CarPlay projection, but the dashboard keeps the
 * pre-experiment resolution (#186). The HID side still maps receiver coordinates onto the
 * dashboard target, which is documented on [DisplayGeometry.StreamGeometry].
 */
@RunWith(RobolectricTestRunner::class)
class StreamGeometryDashboardTouchTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val observation = ReceiverObservation(binding = "geometry-dashboard", epoch = 3, session = 7)

    private val encoded = 2000 to 1000
    private val legacy = 1920 to 720

    @Test
    fun dashboardKeepsLegacyResolutionWhileCarPlayProjectionUsesTheSnapshot() {
        val client = StreamPipelineTestSupport.client()
        val policy = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        val factory = AttemptScreenPlanFactory(environmentSampleMs = 5_000L)
        val setup = setup()

        try {
            val attempt = Attempt(input("10.0.0.9"), RealAttemptScope("geometry-dashboard", observation))
            val dashboardPort = FakePort()
            val dashboard =
                factory.build(
                    attempt = attempt,
                    client = client,
                    setup = setup,
                    host = "10.0.0.9",
                    screenPolicy = policy,
                    useDashboard = true,
                    scalePercent = 100,
                    targetFps = 30,
                    port = dashboardPort,
                )
            assertEquals(legacy.first, dashboard.width)
            assertEquals(legacy.second, dashboard.height)
            assertNull("仪表盘不参与实验的实际输出核对", dashboard.plan.hooks.newVideoConfigObserver())

            val carPlayPort = FakePort()
            val carPlay =
                factory.build(
                    attempt = Attempt(input("10.0.0.9"), RealAttemptScope("geometry-carpaly", observation)),
                    client = client,
                    setup = setup,
                    host = "10.0.0.9",
                    screenPolicy = policy,
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = carPlayPort,
                )
            assertEquals(encoded.first, carPlay.width)
            assertEquals(encoded.second, carPlay.height)
            val observer = carPlay.plan.hooks.newVideoConfigObserver()
            assertNotNull(observer)
            observer!!.invoke(encoded.first, encoded.second)
            assertEquals(listOf(encoded to encoded), carPlayPort.panelExperimentCalls)
        } finally {
            client.close()
        }
    }

    private fun setup(): AirPlayClient.SetupInfo =
        AirPlayClient.SetupInfo(
            eventPort = 1,
            timingPort = 2,
            keepAlivePort = null,
            enabledFeatures = emptyList(),
            displayWidth = encoded.first,
            displayHeight = encoded.second,
            streamGeometry =
                DisplayGeometry.StreamGeometry(
                    displayWidth = legacy.first,
                    displayHeight = legacy.second,
                    encodedWidth = encoded.first,
                    encodedHeight = encoded.second,
                ),
            legacyDisplayWidth = legacy.first,
            legacyDisplayHeight = legacy.second,
            displayUuid = "display",
            maxFps = 30,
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

    private class FakePort : AttemptScreenPlanPort {
        override var lastEnvironmentSampleAtMs: Long = 0L
        val panelExperimentCalls = mutableListOf<Pair<Pair<Int, Int>, Pair<Int, Int>>>()

        override fun carLife(): CarLifeSession? = null

        override fun currentCarLife(): CarLifeSession? = null

        override fun closeDashboard() = Unit

        override fun isCurrentClient(): Boolean = false

        override fun isCurrentVideoSender(sender: VideoSender): Boolean = false

        override fun currentNetwork(): Network? = null

        override fun currentCtrlInviteEvidence(): CtrlInviteEvidence<Network>? = null

        override fun onScreenOutputSuspended(suspended: Boolean) = Unit

        override fun onVideoFrameSent(bytes: Int) = Unit

        override fun onFirstVideoFrame() = Unit

        override fun onEnvironmentSampleDue() = Unit

        override fun reportPanelExperiment(
            target: Pair<Int, Int>,
            actualWidth: Int,
            actualHeight: Int,
            lastReported: AtomicReference<Pair<Int, Int>?>,
        ) {
            panelExperimentCalls += target to (actualWidth to actualHeight)
        }

        override fun handleVideoEnded(capture: VideoEndCapture<VideoSender, CarLifeSession>) = Unit

        override fun onScreenStreamEndedOnSameNetwork(inviteBeforeStream: CtrlInviteEvidence<Network>?) = Unit

        override fun appendLog(line: String) = Unit
    }
}
