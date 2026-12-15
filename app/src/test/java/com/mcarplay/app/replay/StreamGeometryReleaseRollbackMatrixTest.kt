package com.mcarplay.app.replay

import com.mcarplay.app.airplay.DisplayGeometry
import com.mcarplay.app.airplay.DisplaySurfaceReport
import com.mcarplay.app.carlife.CarWithVideoNegotiation
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.input.TouchReports
import com.mcarplay.app.net.AirPlayFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C4-4~6 `geometry_release_and_rollback_matrix`：docs/RECEIVER-COMPATIBILITY.md 2026-12-14 节与
 * docs/VEHICLE-COVERAGE.md `KB-2026-12-14` 的可执行对照。
 *
 * 本测试不声称任何设备覆盖。它固定文档中「未测」列所依赖的代码级矩阵：实验对所有身份默认关闭、
 * 不按接收端启用、画面与 HID 共用同一快照或一起回退；精确匹配画像只由本轮 `/info` 几何决定；
 * 打开实验只改变 `useStreamGeometry`，不改动其它接收端策略。
 */
class StreamGeometryReleaseRollbackMatrixTest {
    private val displayUuid = "6d1c2f9a-0b3e-4a55-9d8c-1f2e3a4b5c6d"

    private data class ReceiverCase(
        val id: String,
        val signals: ReceiverProfile.Signals,
        val preset: VehiclePreset = VehiclePreset.AUTO,
        val aspectTranscode: Boolean,
    )

    private fun receiverCases(): List<ReceiverCase> =
        listOf(
            ReceiverCase(
                id = "chery-arrizo8-p2",
                signals =
                    ReceiverProfile.Signals(
                        name = "Tiggo",
                        model = "Tiggo",
                        manufacturer = "CHERY",
                        srcvers = "320.17.7",
                        firmwareVersion = "M1E_IC2172/82_03_21.387_250619_R",
                    ),
                aspectTranscode = true,
            ),
            ReceiverCase(
                id = "chery-tiggo-p1",
                signals =
                    ReceiverProfile.Signals(
                        name = "Tiggo",
                        model = "Tiggo",
                        manufacturer = "CHERY",
                        srcvers = "320.17.7",
                    ),
                aspectTranscode = true,
            ),
            ReceiverCase(
                id = "winplay-1.2.5",
                signals =
                    ReceiverProfile.Signals(
                        name = "WinPlay",
                        model = "WinPlay",
                        manufacturer = "Roylyl",
                        firmwareVersion = "1.2.5",
                        features = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                        externalAccessoryProtocols = setOf("io.github.roylyl.winplay"),
                    ),
                aspectTranscode = false,
            ),
            ReceiverCase(
                id = "diplay-wire-0.1.0",
                signals =
                    ReceiverProfile.Signals(
                        name = "DiPlay",
                        model = "custom-hu",
                        manufacturer = "custom-maker",
                        firmwareVersion = "0.1.0",
                        externalAccessoryProtocols = setOf("com.shilapi.xcertplay"),
                    ),
                aspectTranscode = false,
            ),
            ReceiverCase(
                id = "mercedes-mb-e-p4",
                signals =
                    ReceiverProfile.Signals(
                        manufacturer = "Mercedes-Benz",
                        model = "MB_E-P-4",
                        firmwareVersion = "E354.2_4221",
                        srcvers = "480.7.4",
                    ),
                preset = VehiclePreset.MERCEDES_MB_E,
                aspectTranscode = true,
            ),
            ReceiverCase(
                id = "carletter-475.8.2",
                signals =
                    ReceiverProfile.Signals(
                        name = "Interface TSL_9859",
                        model = "CarPlay",
                        manufacturer = "CarLetter",
                        srcvers = "475.8.2",
                        sendIds = setOf(0x5703),
                        receiveIds = setOf(0x5702, 0x4e0d, 0x4e0b),
                    ),
                aspectTranscode = true,
            ),
            ReceiverCase(
                id = "macplay-1.2.4",
                signals =
                    ReceiverProfile.Signals(
                        name = "MacPlay",
                        model = "MacPlay",
                        manufacturer = "MacPlay",
                        firmwareVersion = "1.2.4",
                        features = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                    ),
                aspectTranscode = true,
            ),
            ReceiverCase(
                id = "unknown",
                signals = ReceiverProfile.Signals(),
                aspectTranscode = true,
            ),
            ReceiverCase(
                id = "other-brand",
                signals = ReceiverProfile.Signals(manufacturer = "BMW", model = "iDrive"),
                aspectTranscode = true,
            ),
        )

    @Test
    fun experimentDefaultsOffWithoutAnyIdentitySpecificEnablement() {
        assertFalse(CompatibilityPrefs.STREAM_GEOMETRY_EXPERIMENT_DEFAULT)
        receiverCases().forEach { case ->
            val policy = ReceiverCompatibility.resolve(case.signals, preset = case.preset)
            assertFalse("${case.id}: 默认关闭", policy.useStreamGeometry)
            assertFalse("${case.id}: 默认无实验标签", policy.rules.contains(STREAM_GEOMETRY_RULE))
        }
        assertFalse(
            ReceiverCompatibility
                .resolve(ReceiverProfile.Signals(), preset = VehiclePreset.AUTO)
                .useStreamGeometry,
        )
    }

    @Test
    fun experimentOnlySwitchesTheStreamGeometryFieldAndKeepsOtherPolicies() {
        receiverCases().forEach { case ->
            val off = ReceiverCompatibility.resolve(case.signals, preset = case.preset)
            val on =
                ReceiverCompatibility.resolve(
                    case.signals,
                    preset = case.preset,
                    streamGeometryExperiment = true,
                )
            assertTrue("${case.id}: 打开实验", on.useStreamGeometry)
            assertEquals(
                "${case.id}: 只出现一个通用实验标签",
                listOf(STREAM_GEOMETRY_RULE),
                on.rules.filter { it == STREAM_GEOMETRY_RULE },
            )
            assertEquals("${case.id}: 宽高比转码策略", case.aspectTranscode, on.transcodeOnAspectMismatch)
            assertEquals("${case.id}: 宽高比转码未被实验改写", off.transcodeOnAspectMismatch, on.transcodeOnAspectMismatch)
            assertEquals("${case.id}: 尺寸不符转码未被实验改写", off.transcodeOnGeometryMismatch, on.transcodeOnGeometryMismatch)
            assertEquals("${case.id}: 开局转码未被实验改写", off.transcodeFromStart, on.transcodeFromStart)
            assertEquals("${case.id}: 车机尺寸协商未被实验改写", off.preferVehicleResolution, on.preferVehicleResolution)
            assertEquals("${case.id}: 旧面板实验未被实验改写", off.usePanelVideoGeometry, on.usePanelVideoGeometry)
            assertEquals("${case.id}: 接收端家族未被实验改写", off.family, on.family)
        }
    }

    @Test
    fun genericPresetForcesThePairedBaselineEvenWhenTheExperimentIsForcedOn() {
        val generic =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo", srcvers = "320.17.7"),
                preset = VehiclePreset.GENERIC,
                streamGeometryExperiment = true,
            )
        assertFalse("手动「通用」必须成对回到基线", generic.useStreamGeometry)
        assertFalse(generic.usePanelVideoGeometry)
        assertFalse(generic.preferVehicleResolution)
        assertFalse(generic.rules.contains(STREAM_GEOMETRY_RULE))
        assertTrue(generic.rules.contains("manual.generic"))
    }

    @Test
    fun exactMatchProfilesProduceTheDocumentedEncodedCanvas() {
        // P1: 2026-12-01/11-28 CHERY/Tiggo 320.17.7 reports. Apple's own sender created a
        // 1922x720 virtual screen for the same 1280x720 / 243x91mm layout; the generic
        // correction reproduces it (720 * 243 / 91 ≈ 1922.6).
        val p1 =
            DisplaySurfaceReport.streamGeometry(
                display =
                    mapOf(
                        "uuid" to displayUuid,
                        "widthPixels" to 1280L,
                        "heightPixels" to 720L,
                        "widthPhysical" to 243L,
                        "heightPhysical" to 91L,
                    ),
                panels = null,
                displayUuid = displayUuid,
            )!!
        assertEquals(1922, p1.encodedWidth)
        assertEquals(720, p1.encodedHeight)
        assertEquals(1280, p1.displayWidth)
        assertEquals(720, p1.displayHeight)
        assertFalse(p1.usedFallback)

        // P2: 2026-11-26 CHERY/Tiggo 320.17.7 report. The correction is inside ±1%, so the
        // exact 1920x720 panel is requested unchanged.
        val p2 =
            DisplaySurfaceReport.streamGeometry(
                display =
                    mapOf(
                        "uuid" to displayUuid,
                        "widthPixels" to 1920L,
                        "heightPixels" to 720L,
                        "widthPhysical" to 292L,
                        "heightPhysical" to 109L,
                    ),
                panels = null,
                displayUuid = displayUuid,
            )!!
        assertEquals(1920, p2.encodedWidth)
        assertEquals(720, p2.encodedHeight)
        assertFalse(p2.usedFallback)
    }

    @Test
    fun ambiguousMissingOrOverBudgetMetadataKeepsBothSidesOnTheLegacyPath() {
        val legacy = 1624 to 1278
        val mercedesDisplay =
            mapOf(
                "uuid" to displayUuid,
                "widthPixels" to 1624L,
                "heightPixels" to 1278L,
            )
        val conflictingPanel =
            mapOf(
                "widthPixels" to 1624L,
                "heightPixels" to 1728L,
                "initialVideoStreams" to listOf(mapOf("uuid" to displayUuid)),
            )
        val conflict = DisplaySurfaceReport.streamGeometry(mercedesDisplay, listOf(conflictingPanel), displayUuid)
        assertNull("同 UUID 面板冲突不产生快照", conflict)
        assertEquals(legacy, DisplaySurfaceReport.effectiveStreamSize(legacy.first, legacy.second, conflict))
        assertEquals("缺", DisplaySurfaceReport.describeStreamGeometry(conflict))

        // The policy intent may be true for the manual preset, but the runtime snapshot is null;
        // this is the paired-fallback case the matrix marks as unmeasured on a device.
        val mercedesPolicy =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(manufacturer = "Mercedes-Benz", model = "MB_E-P-4"),
                preset = VehiclePreset.MERCEDES_MB_E,
                streamGeometryExperiment = true,
            )
        assertTrue(mercedesPolicy.useStreamGeometry)

        assertNull(DisplaySurfaceReport.streamGeometry(null, null, displayUuid))
        assertEquals(legacy, DisplaySurfaceReport.effectiveStreamSize(legacy.first, legacy.second, null))

        val outOfBoundsViewArea =
            mapOf(
                "uuid" to displayUuid,
                "widthPixels" to 1280L,
                "heightPixels" to 720L,
                "viewAreas" to
                    listOf(
                        mapOf("originXPixels" to 1000L, "originYPixels" to 0L, "widthPixels" to 500L, "heightPixels" to 720L),
                    ),
            )
        assertNull(DisplaySurfaceReport.streamGeometry(outOfBoundsViewArea, null, displayUuid))

        val overBudget =
            mapOf(
                "uuid" to displayUuid,
                "widthPixels" to 4096L,
                "heightPixels" to 2000L,
                "widthPhysical" to 500L,
                "heightPhysical" to 240L,
            )
        assertNull(DisplaySurfaceReport.streamGeometry(overBudget, null, displayUuid))
    }

    @Test
    fun validSnapshotSwitchesVideoAndHidTogetherAndRollbackRevertsBoth() {
        val display =
            mapOf(
                "uuid" to displayUuid,
                "widthPixels" to 1920L,
                "heightPixels" to 720L,
                "widthPhysical" to 290L,
                "heightPhysical" to 110L,
            )
        val geometry = DisplaySurfaceReport.streamGeometry(display, null, displayUuid)!!
        assertEquals(1920 to 728, geometry.encodedWidth to geometry.encodedHeight)
        assertEquals(
            geometry.encodedWidth to geometry.encodedHeight,
            DisplaySurfaceReport.effectiveStreamSize(1920, 720, geometry),
        )

        val range = TouchReports.CoordinateRange(0, 1919, 0, 719)
        assertEquals(
            "同一快照必须能驱动 HID 逆映射",
            107 to 360,
            DisplayGeometry.mapHidToSource(160, 360, range, geometry, 1280, 720),
        )
        val line = DisplaySurfaceReport.describeStreamGeometry(geometry)
        assertTrue(line, line.contains("display=1920x720 encoded=1920x728"))
        assertFalse("原始接收端 UUID 不得进入诊断", line.contains(displayUuid))

        // Closing the experiment passes a null snapshot to the same consumers; video and HID
        // therefore return to the legacy geometry together.
        val rolledBack: DisplayGeometry.StreamGeometry? = null
        assertEquals(1920 to 720, DisplaySurfaceReport.effectiveStreamSize(1920, 720, rolledBack))
        assertEquals("缺", DisplaySurfaceReport.describeStreamGeometry(rolledBack))
    }

    @Test
    fun registeredLayoutWinsOverTheSnapshotUntilAnL3DecidesTheSourceOfTruth() {
        val signals =
            ReceiverProfile.Signals(
                name = "Tiggo",
                model = "Tiggo",
                manufacturer = "CHERY",
                srcvers = "320.17.7",
            )
        val display =
            mapOf(
                "widthPixels" to 1280L,
                "heightPixels" to 720L,
                "widthPhysical" to 243L,
                "heightPhysical" to 91L,
            )
        val policy = ReceiverCompatibility.resolve(signals, streamGeometryExperiment = true)
        val registered =
            ReceiverCompatibility.carWithLayout(
                info =
                    mapOf(
                        "manufacturer" to "CHERY",
                        "model" to "Tiggo",
                        "sourceVersion" to "320.17.7",
                        "displays" to listOf(display),
                    ),
                policy = policy,
                viewAreasEnabled = false,
                preset = VehiclePreset.AUTO,
            )
        assertEquals(1920 to 720, registered?.size)
        assertEquals(CarWithVideoNegotiation.Layout.Kind.REGISTERED, registered?.kind)

        val snapshot = DisplaySurfaceReport.streamGeometry(display, null, null)!!
        assertEquals(1922 to 720, snapshot.encodedWidth to snapshot.encodedHeight)

        // The snapshot is only the input to negotiation. For this exact profile the REGISTERED
        // layout currently wins, so 0x18007 asks for 1920x720 rather than the snapshot's 1922x720.
        // C4-6 therefore records the 2 px divergence, not a merged value.
        val decision =
            CarWithVideoNegotiation.decide(
                preferVehicleResolution = policy.preferVehicleResolution,
                displayFromInfo = true,
                displayWidth = snapshot.encodedWidth,
                displayHeight = snapshot.encodedHeight,
                layout = registered,
            )
        assertEquals(1920, decision.width)
        assertEquals(720, decision.height)
        assertEquals(CarWithVideoNegotiation.Layout.Kind.REGISTERED, decision.layoutKind)
        assertFalse(decision.exactVehicleGeometry)
    }

    private companion object {
        const val STREAM_GEOMETRY_RULE = "compat.stream-geometry"
    }
}
