package com.mcarplay.app.input

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** [HidCalibrationMemory] 的磁盘编码/解码往返；仅内存缓存测试无法发现 schema 字段遗漏。 */
@RunWith(RobolectricTestRunner::class)
class HidCalibrationMemoryTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val identity = "HID Roundtrip Test Car"
    private val observedIdentity = "HID Press Identity A"
    private val reconnectedIdentity = "HID Press Identity B"

    @Before
    fun setUp() {
        HidCalibrationMemory.clear(context, identity)
        HidCalibrationMemory.clear(context, observedIdentity)
        HidCalibrationMemory.clear(context, reconnectedIdentity)
        HidCalibrationSession.resetForTest()
        HidCalibrationMemory.resetForTest()
    }

    @After
    fun tearDown() {
        HidCalibrationMemory.clear(context, identity)
        HidCalibrationMemory.clear(context, observedIdentity)
        HidCalibrationMemory.clear(context, reconnectedIdentity)
        HidCalibrationSession.resetForTest()
        HidCalibrationMemory.resetForTest()
    }

    @Test
    fun profileSurvivesProcessCacheReset() {
        val rule =
            HidKeyRule(
                action = CalibratedAction.NEXT,
                channel = HidChannel.IAP2,
                sourceId = "component-3",
                descriptorHash = "0011223344556677",
                reportLength = 3,
                reportId = 2,
                byteIndex = 1,
                matchType = HidMatchType.BIT_MASK,
                maskOrValue = 0x20,
            )
        val saved = HidCalibrationMemory.saveRule(context, identity, rule)
        assertEquals(rule, saved.ruleFor(CalibratedAction.NEXT))

        HidCalibrationMemory.resetForTest()
        val loaded = HidCalibrationMemory.load(context, identity)

        assertEquals(saved, loaded)
        assertEquals(rule, loaded.ruleFor(CalibratedAction.NEXT))
        assertTrue(!loaded.isEmpty)
    }

    @Test
    fun pendingPressIsSavedUnderTheIdentityThatObservedIt() {
        HidCalibrationSession.beginLearning(CalibratedAction.NEXT, nowMs = 1_000L)
        HidCalibrationSession.onFrame(
            context,
            observedIdentity,
            RawHidFrame(
                channel = HidChannel.IAP2,
                sourceId = "component-3",
                descriptorHash = "0011223344556677",
                descriptorIsVariableBitmap = false,
                bytes = byteArrayOf(0x05),
                isTouchDevice = false,
                uptimeMs = 1_100L,
            ),
        )

        val learned = HidCalibrationSession.pollLearningTimeout(context, reconnectedIdentity, nowMs = 2_000L)

        assertNotNull(learned)
        assertNotNull(HidCalibrationMemory.load(context, observedIdentity).ruleFor(CalibratedAction.NEXT))
        assertTrue(HidCalibrationMemory.load(context, reconnectedIdentity).isEmpty)
    }
}
