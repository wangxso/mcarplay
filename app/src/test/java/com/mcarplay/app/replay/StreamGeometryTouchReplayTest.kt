package com.mcarplay.app.replay

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.DisplaySurfaceReport
import com.mcarplay.app.airplay.ModeArbiter
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.input.TouchReports
import com.mcarplay.app.session.AttemptScope
import com.mcarplay.app.session.EventCommandRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * C4-3 `video_hid_round_trip`：同一份生效几何驱动屏幕协商与 HID 逆映射。
 *
 * 用一轮合成的 `/info`（非方像素、有效视区、initialViewArea）确定编码画布，再把接收端
 * HID 绝对坐标经真实 [EventCommandRouter] 送进 CarWith 源画布。关闭实验或快照不可用时，
 * 视频尺寸与触控都必须回到现行基线。
 */
class StreamGeometryTouchReplayTest {
    private val displayUuid = "6d1c2f9a-0b3e-4a55-9d8c-1f2e3a4b5c6d"

    /** 1920x720 车机屏，视频只占中间 1600x720；290x110mm 让它不是方像素。 */
    private val infoRoot =
        mapOf(
            "displays" to
                listOf(
                    mapOf(
                        "uuid" to displayUuid,
                        "widthPixels" to 1920L,
                        "heightPixels" to 720L,
                        "widthPhysical" to 290L,
                        "heightPhysical" to 110L,
                        "viewAreas" to
                            listOf(
                                mapOf("originXPixels" to 160L, "originYPixels" to 0L, "widthPixels" to 1600L, "heightPixels" to 720L),
                            ),
                        "initialViewArea" to 0L,
                    ),
                ),
        )

    private val hidRange = TouchReports.CoordinateRange(0, 1919, 0, 719)

    @Test
    fun effectiveGeometryDrivesEncodedCanvasAndHidRoundTrip() {
        val geometry =
            DisplaySurfaceReport.streamGeometry(
                display = (infoRoot["displays"] as List<*>).single() as Map<*, *>,
                panels = null,
                displayUuid = displayUuid,
            )!!
        val legacyWidth = 1920
        val legacyHeight = 720
        val (effectiveWidth, effectiveHeight) =
            DisplaySurfaceReport.effectiveStreamSize(legacyWidth, legacyHeight, geometry)
        assertEquals("非方像素修正后的编码画布", 1920 to 728, effectiveWidth to effectiveHeight)

        val experimental = Harness(setup(geometry, effectiveWidth, effectiveHeight, legacyWidth, legacyHeight))
        experimental.sendTouch(160, 360)
        experimental.sendTouch(1760, 360)
        assertEquals(
            "视频左缘/右缘必须落在源画布边缘，而不是按整屏线性拉伸",
            listOf(0 to 360, 1279 to 360),
            experimental.target.sends.map { it.first to it.second },
        )
        assertTrue(experimental.output.logs.any { it.contains("C4-3 触摸按同一流几何逆映射") })

        val baseline = Harness(setup(streamGeometry = null, displayWidth = legacyWidth, displayHeight = legacyHeight))
        baseline.sendTouch(160, 360)
        baseline.sendTouch(1760, 360)
        assertEquals(listOf(107 to 360, 1173 to 360), baseline.target.sends.map { it.first to it.second })
        assertFalse(baseline.output.logs.any { it.contains("C4-3") })
    }

    @Test
    fun panelConflictKeepsBothVideoAndInputAtBaseline() {
        val display = (infoRoot["displays"] as List<*>).single() as Map<*, *>
        val conflictingPanel =
            mapOf(
                "widthPixels" to 1920L,
                "heightPixels" to 1728L,
                "initialVideoStreams" to listOf(mapOf("uuid" to displayUuid)),
            )
        val geometry = DisplaySurfaceReport.streamGeometry(display, listOf(conflictingPanel), displayUuid)
        assertEquals("视频表面冲突时不产生快照", null, geometry)

        val harness = Harness(setup(streamGeometry = null, displayWidth = 1920, displayHeight = 720))
        harness.sendTouch(160, 360)
        assertEquals(listOf(107 to 360), harness.target.sends.map { it.first to it.second })
    }

    @Test
    fun staleGenerationKeepsTheExistingRejectAndReleasePath() {
        val geometry =
            DisplaySurfaceReport.streamGeometry(
                display = (infoRoot["displays"] as List<*>).single() as Map<*, *>,
                panels = null,
                displayUuid = displayUuid,
            )!!
        val harness = Harness(setup(geometry, 1920, 728, 1920, 720))
        harness.stale = true
        harness.sendTouch(160, 360)
        assertTrue("旧 generation 事件沿用既有 stale 守卫", harness.target.sends.isEmpty())
        assertTrue("旧 generation 不得产生触摸诊断", harness.output.logs.isEmpty())

        // A live generation still maps the release (UP) contact through the same snapshot.
        harness.stale = false
        harness.sendTouch(160, 360, down = true)
        harness.sendTouch(160, 360, down = false)
        assertEquals(
            listOf(Triple(0, 360, true), Triple(0, 360, false)),
            harness.target.sends,
        )
    }

    @Test
    fun noHidLogicalRangeFallsBackToLegacyDisplayFrameEvenWithSnapshot() {
        val display =
            mapOf(
                "widthPixels" to 1280L,
                "heightPixels" to 720L,
                "widthPhysical" to 290L,
                "heightPhysical" to 110L,
            )
        val geometry = DisplaySurfaceReport.streamGeometry(display, null, displayUuid)!!
        assertTrue("实验编码画布应宽于 1280，才能区分两个回退分母", geometry.encodedWidth > 1280)

        val harness =
            Harness(
                setup(geometry, geometry.encodedWidth, geometry.encodedHeight, legacyWidth = 1280, legacyHeight = 720),
                hidRange = null,
            )
        harness.sendTouch(640, 360)
        // Legacy 0..1279 -> 640. If the encoded 0..1897 range leaked through it would be ~432.
        assertEquals(listOf(640 to 360), harness.target.sends.map { it.first to it.second })
        assertTrue(
            harness.output.logs.any { it.contains("无可用描述符，按 displays[0] 回退 1280x720") },
        )
    }

    @Test
    fun experimentIsDefaultOffAndManualGenericForcesThePairedBaseline() {
        val off =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(manufacturer = "Unknown", model = "Receiver"),
                streamGeometryExperiment = false,
            )
        assertFalse("默认关闭", off.useStreamGeometry)
        assertFalse(off.rules.contains("compat.stream-geometry"))

        val on =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(manufacturer = "Unknown", model = "Receiver"),
                streamGeometryExperiment = true,
            )
        assertTrue(on.useStreamGeometry)
        assertTrue(on.rules.contains("compat.stream-geometry"))

        val generic =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(manufacturer = "Unknown", model = "Receiver"),
                preset = VehiclePreset.GENERIC,
                streamGeometryExperiment = true,
            )
        assertFalse("手动「通用」必须成对回到基线", generic.useStreamGeometry)
        assertFalse(generic.rules.contains("compat.stream-geometry"))
    }

    private fun setup(
        streamGeometry: com.mcarplay.app.airplay.DisplayGeometry.StreamGeometry?,
        displayWidth: Int,
        displayHeight: Int,
        legacyWidth: Int = displayWidth,
        legacyHeight: Int = displayHeight,
    ): AirPlayClient.SetupInfo =
        AirPlayClient.SetupInfo(
            eventPort = 1,
            timingPort = 2,
            keepAlivePort = null,
            enabledFeatures = listOf("viewAreas"),
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            streamGeometry = streamGeometry,
            legacyDisplayWidth = legacyWidth,
            legacyDisplayHeight = legacyHeight,
            displayUuid = displayUuid,
            maxFps = 30,
            hidDeviceUuids = listOf(TOUCH_UUID),
            hidDescriptors = mapOf(TOUCH_UUID to byteArrayOf(0x05, 0x0D)),
        )

    private class Harness(
        setup: AirPlayClient.SetupInfo,
        hidRange: TouchReports.CoordinateRange? = TouchReports.CoordinateRange(0, 1919, 0, 719),
    ) {
        val scope = FakeScope()
        val output = FakeOutput()
        val counters = FakeCounters()
        val target = FakeTouchTarget(videoWidth = 1280, videoHeight = 720)
        val inputs = FakeInputs(hidRange = hidRange)
        var stale = false

        private val router =
            EventCommandRouter(
                scope = scope,
                setup = setup,
                isStaleClient = { stale },
                client =
                    object : EventCommandRouter.EventClient {
                        override val modes = ModeArbiter()

                        override fun onIapEventBytes(data: ByteArray) = Unit
                    },
                counters = counters,
                nowUptimeMillis = { 1_000L },
                output = output,
                currentVideoSender = { null },
                currentTouchTarget = { target },
                audioEnabled = { false },
                audioStreamRunning = { false },
                resolveScreenReturnRebuild = { false },
                inputs = inputs,
            )

        fun sendTouch(
            x: Int,
            y: Int,
            down: Boolean = true,
        ) {
            inputs.contact = TouchReports.Contact(slot = 0, xPixels = x, yPixels = y, down = down)
            router.onCommand(
                linkedMapOf(
                    "type" to "hidSendReport",
                    "uuid" to TOUCH_UUID,
                    "hidReport" to byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00),
                ),
            )
        }
    }

    private class FakeInputs(
        val hidRange: TouchReports.CoordinateRange?,
    ) : EventCommandRouter.EventInputs {
        var contact: TouchReports.Contact? = null

        override fun rawLogEnabled(): Boolean = false

        override fun handleNavigation(
            uuid: String,
            descriptor: ByteArray?,
            report: ByteArray,
        ): List<Int> = emptyList()

        override fun navigationName(keyCode: Int): String = "$keyCode"

        override fun touchFormat(descriptor: ByteArray): TouchReports.Format? = null

        override fun touchRange(descriptor: ByteArray): TouchReports.CoordinateRange? = hidRange

        override fun parseTouch(
            report: ByteArray,
            format: TouchReports.Format?,
        ): List<TouchReports.Contact>? = contact?.let { listOf(it) }
    }

    private class FakeTouchTarget(
        override val videoWidth: Int,
        override val videoHeight: Int,
    ) : EventCommandRouter.TouchTarget {
        val sends = mutableListOf<Triple<Int, Int, Boolean>>()

        override fun sendTouch(
            x: Int,
            y: Int,
            down: Boolean,
        ): Boolean {
            sends += Triple(x, y, down)
            return true
        }
    }

    private class FakeCounters : EventCommandRouter.EventCounters {
        override var touchLogCount = 0
        override var consumerReleaseCount = 0
        override var iapEventMessageCount = 0
        override var forceKeyFrameCount = 0
        override var requestUiCount = 0
    }

    private class FakeOutput : EventCommandRouter.EventOutput {
        val logs = mutableListOf<String>()

        override fun appendLog(line: String) {
            logs += line
        }

        override fun routeCarMediaKey(
            keyCode: Int,
            label: String,
        ) = Unit

        override fun injectNavigationKey(keyCode: Int) = Unit

        override fun enqueueModesAssert(
            reason: String,
            requestKeyFrame: Boolean,
            retakeScreen: Boolean,
            rebuildStream: Boolean,
        ) = Unit

        override fun runBackground(
            name: String,
            task: () -> Unit,
        ) = Unit

        override fun retryAudioAfterClaimReturned() = Unit

        override fun onTouchSent() = Unit
    }

    private class FakeScope : AttemptScope {
        override val id = "geometry-replay"
        override val observation: ReceiverObservation? = null
        override val isCurrent: Boolean = true
        override val cancelReason: DiagnosticCode? = null
        override val isActive: Boolean = true

        override fun claimWifiLoss(): Boolean = isActive

        override fun cancel(reason: DiagnosticCode) = Unit

        override fun checkActive() = Unit

        override fun <T : AutoCloseable> own(resource: T): T = resource

        override fun await(
            latch: CountDownLatch,
            timeoutMs: Long,
        ): Boolean = latch.await(timeoutMs, TimeUnit.MILLISECONDS)

        override fun sleep(ms: Long) = true
    }

    private companion object {
        const val TOUCH_UUID = "touch"
    }
}
