package com.mcarplay.app.session

import android.content.Context
import android.view.KeyEvent
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.diagnostics.DiagnosticCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Slice 1 (`AttemptEventWiring`) 单元测试：事件通道单次注册、命令分发与 stale/cancel 守卫。 */
@RunWith(RobolectricTestRunner::class)
class AttemptEventWiringTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val observation = ReceiverObservation(binding = "event-wiring-binding", epoch = 1, session = 1)

    @Test
    fun wireRegistersOnceOnConnectEventChannelAndDispatchesCommands() {
        val client = StreamPipelineTestSupport.client()
        val setup = setup()
        val sessionKey = byteArrayOf(1, 2, 3, 4)
        val scope = RealAttemptScope("event-wiring-1", observation)
        val counters = FakeCounters()
        val carLife = FakeCarLife()
        val videoSender = StreamPipelineTestSupport.sender()
        var currentCarLife: AttemptEventCarLife? = carLife
        var registeredCount = 0
        var registeredHandler: ((Map<*, *>) -> AirPlayClient.EventReply?)? = null
        var nowMs = 1_000L
        val logs = mutableListOf<String>()
        val nightModes = mutableListOf<Boolean>()

        try {
            val wiring =
                AttemptEventWiring { wiredClient, wiredKey, wiredSetup, onCommand ->
                    registeredCount++
                    assertSame(client, wiredClient)
                    assertSame(sessionKey, wiredKey)
                    assertSame(setup, wiredSetup)
                    registeredHandler = onCommand
                }

            wiring.wire(
                scope = scope,
                setup = setup,
                client = client,
                sessionKey = sessionKey,
                isStaleClient = { false },
                counters = counters,
                nowUptimeMillis = { nowMs },
                useDashboard = false,
                currentDashboard = { null },
                currentCarLife = { currentCarLife },
                currentVideoSender = { videoSender },
                audioEnabled = { true },
                audioStreamRunning = { true },
                resolveScreenReturnRebuild = { it },
                appendLog = { logs += it },
                routeCarMediaKey = { _, _ -> },
                routeCarNavigationKey = { },
                enqueueModesAssert = { _, _, _, _ -> },
                runBackground = { _, task -> task() },
                retryAudioAfterClaimReturned = { },
                onTouchSent = { },
                onNightModeChanged = { nightModes += it },
            )

            assertEquals(1, registeredCount)
            val dispatch = requireNotNull(registeredHandler)

            dispatch(mapOf("type" to "setNightMode", "nightMode" to true))
            assertEquals(listOf(true), nightModes)

            dispatch(mapOf("type" to "requestSiri", "params" to mapOf("siriAction" to 2)))
            assertEquals(listOf(CarLifeProtocol.HARD_KEY_VR_START), carLife.hardKeys)
            assertTrue(logs.any { it.contains("EVENT: 方向盘语音键 → CarLife VR_START 已发送") })

            nowMs += 10_000L
            currentCarLife = null
            dispatch(mapOf("type" to "requestSiri", "params" to mapOf("siriAction" to 2)))
            assertTrue(logs.any { it.contains("EVENT: 方向盘语音键 → CarLife VR_START 未发送") })

            dispatch(mapOf("type" to "forceKeyFrame"))
            assertEquals(1, counters.forceKeyFrameCount)

            dispatch(mapOf("type" to "iAPSendMessage", "params" to mapOf("data" to byteArrayOf(0x01, 0x02))))
            assertEquals(1, counters.iapEventMessageCount)
        } finally {
            videoSender.stop()
            client.close()
        }
    }

    @Test
    fun wireRoutesNavigationAndTouchBetweenDashboardAndCarLife() {
        val client = StreamPipelineTestSupport.client()
        val setup =
            setup(
                descriptors =
                    mapOf(
                        "nav-dashboard" to NAV_DESCRIPTOR,
                        "nav-carlife" to NAV_DESCRIPTOR,
                        "touch" to TOUCH_DESCRIPTOR,
                    ),
                width = 1280,
                height = 720,
            )
        val navReport = byteArrayOf(0x00, 0x00, 0x7f, 0x00)
        val touchReport = byteArrayOf(0x01, 0x20, 0x02, 0x40, 0x01)

        try {
            val dashboard = FakeDashboard()
            val dashboardCarLife = FakeCarLife()
            val dashboardNavKeys = mutableListOf<Int>()
            var dashboardTouchSent = 0
            lateinit var dashboardDispatch: (Map<*, *>) -> AirPlayClient.EventReply?
            AttemptEventWiring { _, _, _, onCommand -> dashboardDispatch = onCommand }.wire(
                scope = RealAttemptScope("event-wiring-dash", observation),
                setup = setup,
                client = client,
                sessionKey = null,
                isStaleClient = { false },
                counters = FakeCounters(),
                nowUptimeMillis = { 2_000L },
                useDashboard = true,
                currentDashboard = { dashboard },
                currentCarLife = { dashboardCarLife },
                currentVideoSender = { null },
                audioEnabled = { true },
                audioStreamRunning = { true },
                resolveScreenReturnRebuild = { it },
                appendLog = { },
                routeCarMediaKey = { _, _ -> },
                routeCarNavigationKey = { dashboardNavKeys += it },
                enqueueModesAssert = { _, _, _, _ -> },
                runBackground = { _, task -> task() },
                retryAudioAfterClaimReturned = { },
                onTouchSent = { dashboardTouchSent++ },
                onNightModeChanged = { },
            )

            dashboardDispatch(mapOf("type" to "hidSendReport", "uuid" to "nav-dashboard", "hidReport" to navReport))
            dashboardDispatch(mapOf("type" to "hidSendReport", "uuid" to "touch", "hidReport" to touchReport))
            assertEquals(listOf(KeyEvent.KEYCODE_DPAD_DOWN), dashboard.keys)
            assertTrue(dashboardNavKeys.isEmpty())
            assertEquals(1, dashboard.touches.size)
            assertTrue(dashboardCarLife.touches.isEmpty())
            assertEquals(1, dashboardTouchSent)

            val carLife = FakeCarLife()
            val routedNavKeys = mutableListOf<Int>()
            var carLifeTouchSent = 0
            lateinit var carLifeDispatch: (Map<*, *>) -> AirPlayClient.EventReply?
            AttemptEventWiring { _, _, _, onCommand -> carLifeDispatch = onCommand }.wire(
                scope = RealAttemptScope("event-wiring-carlife", observation),
                setup = setup,
                client = client,
                sessionKey = null,
                isStaleClient = { false },
                counters = FakeCounters(),
                nowUptimeMillis = { 3_000L },
                useDashboard = false,
                currentDashboard = { dashboard },
                currentCarLife = { carLife },
                currentVideoSender = { null },
                audioEnabled = { true },
                audioStreamRunning = { true },
                resolveScreenReturnRebuild = { it },
                appendLog = { },
                routeCarMediaKey = { _, _ -> },
                routeCarNavigationKey = { routedNavKeys += it },
                enqueueModesAssert = { _, _, _, _ -> },
                runBackground = { _, task -> task() },
                retryAudioAfterClaimReturned = { },
                onTouchSent = { carLifeTouchSent++ },
                onNightModeChanged = { },
            )

            carLifeDispatch(mapOf("type" to "hidSendReport", "uuid" to "nav-carlife", "hidReport" to navReport))
            carLifeDispatch(mapOf("type" to "hidSendReport", "uuid" to "touch", "hidReport" to touchReport))
            assertEquals(listOf(KeyEvent.KEYCODE_DPAD_DOWN), routedNavKeys)
            assertEquals(1, carLife.touches.size)
            assertEquals(1, carLifeTouchSent)
            assertEquals(1, dashboard.touches.size)
        } finally {
            client.close()
        }
    }

    @Test
    fun wireDropsCommandsWhenClientIsStaleOrScopeInactive() {
        val client = StreamPipelineTestSupport.client()
        val setup = setup()
        val scope = RealAttemptScope("event-wiring-guard", observation)
        var stale = true
        val nightModes = mutableListOf<Boolean>()
        lateinit var dispatch: (Map<*, *>) -> AirPlayClient.EventReply?

        try {
            AttemptEventWiring { _, _, _, onCommand -> dispatch = onCommand }.wire(
                scope = scope,
                setup = setup,
                client = client,
                sessionKey = null,
                isStaleClient = { stale },
                counters = FakeCounters(),
                nowUptimeMillis = { 4_000L },
                useDashboard = false,
                currentDashboard = { null },
                currentCarLife = { null },
                currentVideoSender = { null },
                audioEnabled = { false },
                audioStreamRunning = { false },
                resolveScreenReturnRebuild = { it },
                appendLog = { },
                routeCarMediaKey = { _, _ -> },
                routeCarNavigationKey = { },
                enqueueModesAssert = { _, _, _, _ -> },
                runBackground = { _, task -> task() },
                retryAudioAfterClaimReturned = { },
                onTouchSent = { },
                onNightModeChanged = { nightModes += it },
            )

            dispatch(mapOf("type" to "setNightMode", "nightMode" to false))
            assertTrue(nightModes.isEmpty())

            stale = false
            dispatch(mapOf("type" to "setNightMode", "nightMode" to true))
            assertEquals(listOf(true), nightModes)

            scope.cancel(DiagnosticCode.USER_STOP)
            assertFalse(scope.isActive)
            dispatch(mapOf("type" to "setNightMode", "nightMode" to false))
            assertEquals(listOf(true), nightModes)
        } finally {
            client.close()
        }
    }

    private fun setup(
        descriptors: Map<String, ByteArray> = emptyMap(),
        width: Int = 1280,
        height: Int = 720,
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
            hidDescriptors = descriptors,
        )

    private class FakeCounters : EventCommandRouter.EventCounters {
        override var touchLogCount: Int = 0
        override var consumerReleaseCount: Int = 0
        override var iapEventMessageCount: Int = 0
        override var forceKeyFrameCount: Int = 0
        override var requestUiCount: Int = 0
    }

    private class FakeDashboard : AttemptEventDashboard {
        override val videoWidth: Int = 1280
        override val videoHeight: Int = 720
        val keys = mutableListOf<Int>()
        val touches = mutableListOf<Triple<Int, Int, Boolean>>()

        override fun sendTouch(
            x: Int,
            y: Int,
            down: Boolean,
        ): Boolean {
            touches += Triple(x, y, down)
            return true
        }

        override fun key(keyCode: Int) {
            keys += keyCode
        }
    }

    private class FakeCarLife : AttemptEventCarLife {
        override val videoWidth: Int = 1280
        override val videoHeight: Int = 720
        val hardKeys = mutableListOf<Int>()
        val touches = mutableListOf<Triple<Int, Int, Boolean>>()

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
    }

    private companion object {
        val NAV_DESCRIPTOR =
            (
                "05010908a101050909011500250175019501810275019507810105010901a100093009311581257f750895028102c0" +
                    "09381581257f750895018106c0"
            ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        val TOUCH_DESCRIPTOR =
            byteArrayOf(
                0x05,
                0x0d,
                0x09,
                0x04,
                0xa1.toByte(),
                0x01,
                0x05,
                0x0d,
                0x09,
                0x22,
                0xa1.toByte(),
                0x02,
                0x05,
                0x0d,
                0x09,
                0x33,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0x75,
                0x07,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x01,
                0x05,
                0x01,
                0x09,
                0x30,
                0x15,
                0x00,
                0x26,
                0x84.toByte(),
                0x05,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0x09,
                0x31,
                0x15,
                0x00,
                0x26,
                0x8e.toByte(),
                0x02,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0xc0.toByte(),
                0xc0.toByte(),
            )
    }
}
