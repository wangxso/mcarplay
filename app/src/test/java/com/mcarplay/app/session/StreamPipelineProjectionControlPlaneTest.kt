package com.mcarplay.app.session

import android.content.Context
import android.net.Network
import com.mcarplay.app.CtrlInviteEvidence
import com.mcarplay.app.VideoEndCapture
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.applyClaimNightMode
import com.mcarplay.app.architecture.SourceTree
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.media.ProjectionOutput
import com.mcarplay.app.media.ProjectionSource
import com.mcarplay.app.sendMediaStartIfCurrent
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.atomic.AtomicReference

/** S1（Issue #205）：生产控制面从 CarLifeSession 直连迁移到当前 ProjectionSource。 */
@RunWith(RobolectricTestRunner::class)
class StreamPipelineProjectionControlPlaneTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val observation = ReceiverObservation(binding = "control-plane-binding", epoch = 1, session = 2)

    @Test
    fun controlSurfaceRoutesToCurrentSourceAndNeverUsesStaleSource() {
        val first = RecordingProjectionSource()
        val second = RecordingProjectionSource()
        var current: ProjectionSource? = first
        val controls = ProjectionControlSurface { current }

        assertTrue(controls.requestKeyFrame())
        assertTrue(controls.sendTouch(10, 20, true))
        assertTrue(controls.sendHardKey(CarLifeProtocol.HARD_KEY_MEDIA_START))
        assertTrue(controls.setNightMode(false))
        assertTrue(controls.setNightMode(true))

        assertEquals(1, first.keyFrames)
        assertEquals(listOf(Triple(10, 20, true)), first.touches)
        assertEquals(listOf(CarLifeProtocol.HARD_KEY_MEDIA_START), first.hardKeys)
        assertEquals("初始与变更夜间模式都必须走当前源", listOf(false, true), first.nightModes)

        current = second
        assertTrue(controls.requestKeyFrame())
        assertTrue(controls.sendTouch(30, 40, false))
        assertTrue(controls.sendHardKey(42))
        assertTrue(controls.setNightMode(true))

        assertEquals("重连后旧源不得再收到要帧", 1, first.keyFrames)
        assertEquals("重连后旧源不得再收到触控", 1, first.touches.size)
        assertEquals("重连后旧源不得再收到硬键", 1, first.hardKeys.size)
        assertEquals("重连后旧源不得再收到夜间模式", 2, first.nightModes.size)
        assertEquals(1, second.keyFrames)
        assertEquals(listOf(Triple(30, 40, false)), second.touches)
        assertEquals(listOf(42), second.hardKeys)
        assertEquals(listOf(true), second.nightModes)

        current = null
        assertFalse("停止后不得回退到旧源", controls.requestKeyFrame())
        assertFalse(controls.sendTouch(1, 2, false))
        assertFalse(controls.sendHardKey(7))
        assertFalse(controls.setNightMode(false))
        assertEquals(1, first.keyFrames)
        assertEquals(1, second.keyFrames)
    }

    @Test
    fun streamPipelineFormalSourceFollowsClaimPublishAndRelease() {
        val pipeline = StreamPipeline(FakeStreamPorts())
        val firstSession = pipeline.newFormalSession(context as android.app.Application)
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, firstSession))
        val firstSource = pipeline.currentFormalSource()
        assertNotNull("claim 后必须暴露当前正式源", firstSource)
        assertEquals(1280, firstSource!!.displayWidth)

        pipeline.release(firstSession)
        assertNull("release 后不得暴露已停止的旧源", pipeline.currentFormalSource())

        val secondSession = pipeline.newFormalSession(context as android.app.Application)
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, secondSession))
        val secondSource = pipeline.currentFormalSource()
        assertNotNull(secondSource)
        assertNotSame("重连后控制面必须解析到新源", firstSource, secondSource)

        pipeline.stopFormal()
        assertNull("stopFormal 后不得保留旧源", pipeline.currentFormalSource())
    }

    @Test
    fun screenPlanExternalSourceRequestsCurrentProjectionExactlyOnce() {
        val client = StreamPipelineTestSupport.client()
        val policy = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        val factory = AttemptScreenPlanFactory(environmentSampleMs = 5_000L)
        val first = RecordingProjectionSource()
        val second = RecordingProjectionSource()
        val port =
            FakePlanPort().apply {
                currentSource = first
            }
        try {
            val built =
                factory.build(
                    attempt = Attempt(input(), RealAttemptScope("control-plane", observation)),
                    client = client,
                    setup = setup(),
                    host = "127.0.0.1",
                    screenPolicy = policy,
                    useDashboard = false,
                    scalePercent = 100,
                    targetFps = 30,
                    port = port,
                )
            val external = built.plan.externalVideoSource
            assertNotNull(external)

            assertTrue(external!!.requestKeyFrame())
            assertEquals("一次请求只能命中当前源一次", 1, first.keyFrames)
            assertEquals("生产源存在时不得再走旧 CarLifeSession 直连", 0, port.carLifeCalls)

            port.currentSource = second
            assertTrue(external.requestKeyFrame())
            assertEquals("重连后旧源不得再收到要帧", 1, first.keyFrames)
            assertEquals(1, second.keyFrames)
            assertEquals(0, port.carLifeCalls)

            port.currentSource = null
            assertFalse(external.requestKeyFrame())
            assertEquals("仅兼容旧端口时才允许回退 currentCarLife", 1, port.carLifeCalls)
            assertEquals(1, first.keyFrames)
            assertEquals(1, second.keyFrames)
        } finally {
            client.close()
        }
    }

    @Test
    fun claimNightModeAndMediaStartHelpersUseCurrentSourceOnly() {
        val first = RecordingProjectionSource()
        val second = RecordingProjectionSource()
        var current: ProjectionSource? = first
        val controls = ProjectionControlSurface { current }

        assertTrue(applyClaimNightMode(true, controls))
        assertFalse("未声明夜间模式时不得发送", applyClaimNightMode(null, controls))
        assertEquals(listOf(true), first.nightModes)

        current = second
        assertTrue(applyClaimNightMode(false, controls))
        assertEquals("初始夜间模式不得回写旧源", listOf(true), first.nightModes)
        assertEquals(listOf(false), second.nightModes)

        current = first
        assertTrue(sendMediaStartIfCurrent(first) { current })
        assertEquals(listOf(CarLifeProtocol.HARD_KEY_MEDIA_START), first.hardKeys)
        current = second
        assertFalse("轮次切换后不得向旧 source 发 MEDIA_START", sendMediaStartIfCurrent(first) { current })
        assertEquals(1, first.hardKeys.size)
        assertTrue(sendMediaStartIfCurrent(second) { current })
        assertEquals(listOf(CarLifeProtocol.HARD_KEY_MEDIA_START), second.hardKeys)
    }

    @Test
    fun siriRequestReachesSourceBackedCarLifeAdapter() {
        val client = StreamPipelineTestSupport.client()
        val source = RecordingProjectionSource()
        var dispatch: ((Map<*, *>) -> AirPlayClient.EventReply?)? = null
        try {
            AttemptEventWiring { _, _, _, onCommand -> dispatch = onCommand }.wire(
                scope = RealAttemptScope("siri-source", observation),
                setup = setup(),
                client = client,
                sessionKey = null,
                isStaleClient = { false },
                counters = CountingEventCounters(),
                nowUptimeMillis = { 1_000L },
                useDashboard = false,
                currentDashboard = { null },
                currentCarLife = { sourceBackedCarLife(source) },
                currentVideoSender = { null },
                audioEnabled = { true },
                audioStreamRunning = { true },
                resolveScreenReturnRebuild = { it },
                appendLog = { },
                routeCarMediaKey = { _, _ -> },
                routeCarNavigationKey = { },
                enqueueModesAssert = { _, _, _, _ -> },
                runBackground = { _, task -> task() },
                retryAudioAfterClaimReturned = { },
                onTouchSent = { },
                onNightModeChanged = { },
            )

            requireNotNull(dispatch)(
                mapOf("type" to "requestSiri", "params" to mapOf("siriAction" to 2)),
            )
            assertEquals(
                "Siri 必须经 AttemptEventWiring -> source-backed CarLife 适配器 -> 当前 ProjectionSource",
                listOf(CarLifeProtocol.HARD_KEY_VR_START),
                source.hardKeys,
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun controllerSourceContractPinsProductionWiringOrder() {
        val controller = SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()
        val wiringStart = controller.indexOf("attemptEventWiring.wire(")
        val wiringEnd = controller.indexOf("override fun onRecordUnconfirmed(", wiringStart)
        assertTrue(wiringStart >= 0 && wiringEnd > wiringStart)
        val wiring = controller.substring(wiringStart, wiringEnd)
        val sessionAt = wiring.indexOf("currentCarLifeSession?.let")
        val sourceAt = wiring.indexOf("projectionControls.currentSource()?.takeIf")
        val touchAt = wiring.indexOf("carLife.sendTouch(x, y, down)")
        val hardKeyAt = wiring.indexOf("carLife.sendHardKey(keyCode)")
        assertTrue("生产适配器必须先取 formal session", sessionAt >= 0)
        assertTrue("生产适配器必须再取当前 source 并复核 session", sourceAt > sessionAt)
        assertTrue("触摸必须经捕获的当前 source", touchAt > sourceAt)
        assertTrue("硬键必须经捕获的当前 source", hardKeyAt > sourceAt)

        val armStart = controller.indexOf("private fun armAutoPlayBehavior(")
        val armEnd = controller.indexOf("private fun awaitMediaPcm(", armStart)
        assertTrue(armStart >= 0 && armEnd > armStart)
        val arm = controller.substring(armStart, armEnd)
        val currentGuardAt = arm.indexOf("projectionControls.currentSource() !== source")
        val mediaStartAt = arm.indexOf("sendMediaStartIfCurrent(source)")
        val awaitAt = arm.indexOf("awaitMediaPcm(source")
        assertTrue("自动起播必须先判当前轮 source", currentGuardAt >= 0 && currentGuardAt < mediaStartAt)
        assertTrue("MEDIA_START 必须先于等待媒体 PCM", mediaStartAt in 0 until awaitAt)

        val claimAt = controller.indexOf("val claimed = streamPipeline.claim(")
        val nightAt = controller.indexOf("applyClaimNightMode(receiverNightMode, projectionControls)", claimAt)
        assertTrue("claim 必须先于初始夜间应用", claimAt >= 0 && nightAt > claimAt)
        val initialStart = controller.indexOf("override fun onInitialNightMode(")
        val initialEnd = controller.indexOf("override fun onPreparedCredentials(", initialStart)
        assertTrue(initialStart >= 0 && initialEnd > initialStart)
        assertFalse(
            "初始夜间只记录，不得在 claim 前误发旧 source",
            controller.substring(initialStart, initialEnd).contains("setNightMode"),
        )
    }

    @Test
    fun controllerControlPlaneIsWiredToProjectionSource() {
        val controller = SourceTree.mainKotlinFiles.getValue("SessionController.kt").readText()
        assertTrue("媒体/导航硬键必须走当前源门面", controller.contains("projectionControls.sendHardKey("))
        assertTrue("触摸适配器必须从当前源取当前轮句柄", controller.contains("projectionControls.currentSource()"))
        assertTrue("夜间模式变更必须走当前 source 实例", controller.contains("carLife.setNightMode(nightMode)"))
        assertTrue(
            "初始夜间模式必须在 claim 后经当前源 helper 应用",
            controller.contains("applyClaimNightMode(receiverNightMode, projectionControls)"),
        )
        assertTrue(
            "HARD_KEY_MEDIA_START 必须经当前源 helper 发送",
            controller.contains("sendMediaStartIfCurrent(source) { projectionControls.currentSource() }"),
        )
        assertTrue(
            "图传 keyframe 必须读 AttemptScreenPlanPort 的当前源",
            SourceTree.mainKotlinFiles
                .getValue("session/AttemptScreenPlanFactory.kt")
                .readText()
                .contains("port.currentProjectionSource()"),
        )
        assertFalse(
            "不得再直接调用旧 CarLifeSession 的硬键/夜间入口",
            Regex("""currentCarLifeSession\?\.(sendHardKey|sendTouch|setNightMode)""").containsMatchIn(controller),
        )
        assertFalse("不得再直接用 session 方法引用写夜间模式", controller.contains("carLifeSession::setNightMode"))
        assertFalse("重绑后的夜间模式也必须走当前源门面", controller.contains("rebound::setNightMode"))
    }

    private fun sourceBackedCarLife(source: ProjectionSource): AttemptEventCarLife =
        object : AttemptEventCarLife {
            override val videoWidth: Int
                get() = source.displayWidth

            override val videoHeight: Int
                get() = source.displayHeight

            override fun sendTouch(
                x: Int,
                y: Int,
                down: Boolean,
            ): Boolean = source.sendTouch(x, y, down)

            override fun sendHardKey(keyCode: Int): Boolean = source.sendHardKey(keyCode)
        }

    private class CountingEventCounters : EventCommandRouter.EventCounters {
        override var touchLogCount: Int = 0
        override var consumerReleaseCount: Int = 0
        override var iapEventMessageCount: Int = 0
        override var forceKeyFrameCount: Int = 0
        override var requestUiCount: Int = 0
    }

    private inner class RecordingProjectionSource : ProjectionSource {
        override val displayWidth: Int = 1280
        override val displayHeight: Int = 720
        override val isVideoRunning: Boolean = true
        var keyFrames: Int = 0
            private set
        val touches = mutableListOf<Triple<Int, Int, Boolean>>()
        val hardKeys = mutableListOf<Int>()
        val nightModes = mutableListOf<Boolean>()

        override fun attach(output: ProjectionOutput): Boolean = true

        override fun detach() = Unit

        override fun requestKeyFrame(): Boolean {
            keyFrames++
            return true
        }

        override fun sendTouch(
            x: Int,
            y: Int,
            down: Boolean,
        ): Boolean {
            touches += Triple(x, y, down)
            return true
        }

        override fun sendHardKey(keyCode: Int): Boolean {
            hardKeys += keyCode
            return true
        }

        override fun setNightMode(night: Boolean): Boolean {
            nightModes += night
            return true
        }
    }

    private inner class FakePlanPort : AttemptScreenPlanPort {
        var currentSource: ProjectionSource? = null
        var carLifeCalls: Int = 0
        override var lastEnvironmentSampleAtMs: Long = 0L

        override fun carLife(): CarLifeSession? = null

        override fun currentCarLife(): CarLifeSession? {
            carLifeCalls++
            return null
        }

        override fun currentProjectionSource(): ProjectionSource? = currentSource

        override fun closeDashboard() = Unit

        override fun isCurrentClient(): Boolean = true

        override fun isCurrentVideoSender(sender: VideoSender): Boolean = true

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
        ) = Unit

        override fun handleVideoEnded(capture: VideoEndCapture<VideoSender, CarLifeSession>) = Unit

        override fun onScreenStreamEndedOnSameNetwork(inviteBeforeStream: CtrlInviteEvidence<Network>?) = Unit

        override fun appendLog(line: String) = Unit
    }

    private fun setup(): AirPlayClient.SetupInfo =
        AirPlayClient.SetupInfo(
            eventPort = 1,
            timingPort = 2,
            keepAlivePort = null,
            enabledFeatures = emptyList(),
            displayWidth = 1280,
            displayHeight = 720,
            displayUuid = "display-0",
            maxFps = 30,
        )

    private fun input(): AttemptInput =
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
                    ipAddresses = listOf("127.0.0.1"),
                ),
            source = "test",
            peerAddress = "127.0.0.1",
            verifiedCurrentNetwork = null,
            requireCurrentBinding = false,
            claimLease = null,
        )
}
