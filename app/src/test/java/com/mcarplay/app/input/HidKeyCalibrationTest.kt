package com.mcarplay.app.input

import android.view.KeyEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HidKeyCalibrationTest {
    @Before
    fun setUp() {
        HidCalibrationSession.resetForTest()
        HidCalibrationMemory.resetForTest()
    }

    @After
    fun tearDown() {
        HidCalibrationSession.resetForTest()
        HidCalibrationMemory.resetForTest()
    }

    private fun frame(
        channel: HidChannel = HidChannel.AIRPLAY,
        sourceId: String = "uuid-1",
        descriptorHash: String? = "deadbeef01020304",
        isBitmap: Boolean = false,
        bytes: ByteArray,
        isTouch: Boolean = false,
        uptimeMs: Long = 1000L,
    ): RawHidFrame =
        RawHidFrame(
            channel = channel,
            sourceId = sourceId,
            descriptorHash = descriptorHash,
            descriptorIsVariableBitmap = isBitmap,
            bytes = bytes,
            isTouchDevice = isTouch,
            uptimeMs = uptimeMs,
        )

    @Test
    fun inferRuleDistinguishesBitmapBitMaskFromArrayByteValue() {
        val bitmapPress = frame(isBitmap = true, bytes = byteArrayOf(0x04))
        val bitmapRule = HidKeyCalibration.inferRule(CalibratedAction.NEXT, bitmapPress, byteArrayOf(0x00))!!
        assertEquals(HidMatchType.BIT_MASK, bitmapRule.matchType)
        assertEquals(0x04, bitmapRule.maskOrValue)
        // Variable bitmask supports simultaneous multi-bit reports
        assertTrue(bitmapRule.matches(frame(isBitmap = true, bytes = byteArrayOf(0x06))))
        assertFalse(bitmapRule.matches(frame(isBitmap = true, bytes = byteArrayOf(0x02))))

        val arrayPress = frame(isBitmap = false, bytes = byteArrayOf(0x01))
        val arrayRule = HidKeyCalibration.inferRule(CalibratedAction.PLAY_PAUSE, arrayPress, byteArrayOf(0x00))!!
        assertEquals(HidMatchType.BYTE_VALUE, arrayRule.matchType)
        assertEquals(0x01, arrayRule.maskOrValue)
        // Array index 0x05 must NOT collide with calibrated index 0x01
        assertTrue(arrayRule.matches(frame(isBitmap = false, bytes = byteArrayOf(0x01))))
        assertFalse(arrayRule.matches(frame(isBitmap = false, bytes = byteArrayOf(0x05))))
    }

    @Test
    fun inferRuleExtractsReportIdAndMultiByteExactMatchAndRejectsTouch() {
        val ridPress = frame(bytes = byteArrayOf(0x02, 0x10))
        val ridRule = HidKeyCalibration.inferRule(CalibratedAction.BACK, ridPress, byteArrayOf(0x02, 0x00))!!
        assertEquals(HidMatchType.BYTE_VALUE, ridRule.matchType)
        assertEquals(0x02, ridRule.reportId)
        assertEquals(1, ridRule.byteIndex)
        assertEquals(0x10, ridRule.maskOrValue)
        assertTrue(ridRule.matches(frame(bytes = byteArrayOf(0x02, 0x10))))
        assertFalse(ridRule.matches(frame(bytes = byteArrayOf(0x01, 0x10))))

        val vendorPress = frame(bytes = byteArrayOf(0xAA.toByte(), 0x55))
        val vendorRule = HidKeyCalibration.inferRule(CalibratedAction.VOICE, vendorPress, byteArrayOf(0x00, 0x00))!!
        assertEquals(HidMatchType.EXACT_BYTES, vendorRule.matchType)
        assertTrue(vendorRule.matches(frame(bytes = byteArrayOf(0xAA.toByte(), 0x55))))

        assertNull(HidKeyCalibration.inferRule(CalibratedAction.NEXT, frame(bytes = byteArrayOf(0x01), isTouch = true), null))
    }

    @Test
    fun memoryIsolatesReceiversAndMatchesDescriptorHashAcrossChangedSourceId() {
        val press = frame(sourceId = "uuid-0", descriptorHash = "abc123", bytes = byteArrayOf(0x05))
        val rule = HidKeyCalibration.inferRule(CalibratedAction.NEXT, press, byteArrayOf(0x00))!!
        HidCalibrationMemory.saveRule(null, "Trumpchi GM8", rule)

        assertTrue(HidCalibrationMemory.load(null, "Audi MIB3").isEmpty)
        val loaded = HidCalibrationMemory.load(null, "Trumpchi GM8").ruleFor(CalibratedAction.NEXT)
        assertNotNull(loaded)
        // Re-enumerated sourceId still matches via descriptorHash
        assertTrue(loaded!!.matches(frame(sourceId = "uuid-7", descriptorHash = "abc123", bytes = byteArrayOf(0x05))))
        assertFalse(loaded.matches(frame(sourceId = "uuid-7", descriptorHash = "other99", bytes = byteArrayOf(0x05))))
    }

    @Test
    fun learningCapturesPressReleaseIgnoresTouchAndPassesThroughUncalibratedKeys() {
        val learnedRules = ArrayList<HidKeyRule>()
        val snapshots = ArrayList<HidCalibrationSession.LiveSnapshot>()
        val listener =
            object : HidCalibrationSession.Listener {
                override fun onSnapshot(snapshot: HidCalibrationSession.LiveSnapshot) {
                    snapshots += snapshot
                }

                override fun onRuleLearned(rule: HidKeyRule) {
                    learnedRules += rule
                }
            }

        HidCalibrationSession.startMonitoring(listener)
        HidCalibrationSession.beginLearning(CalibratedAction.NEXT, nowMs = 100L)

        // Touch frame during learning is intercepted and ignored
        assertEquals(
            HidCalibrationResult.Intercepted,
            HidCalibrationSession.onFrame(null, "CarA", frame(bytes = byteArrayOf(0x01, 0x20), isTouch = true, uptimeMs = 150L)),
        )
        // Idle baseline, then press, then release -> immediately completes rule
        assertEquals(
            HidCalibrationResult.Intercepted,
            HidCalibrationSession.onFrame(null, "CarA", frame(bytes = byteArrayOf(0x00), uptimeMs = 200L)),
        )
        assertEquals(
            HidCalibrationResult.Intercepted,
            HidCalibrationSession.onFrame(null, "CarA", frame(bytes = byteArrayOf(0x05), uptimeMs = 250L)),
        )
        assertTrue(snapshots.last().waitingRelease)
        assertEquals(
            HidCalibrationResult.Intercepted,
            HidCalibrationSession.onFrame(null, "CarA", frame(bytes = byteArrayOf(0x00), uptimeMs = 300L)),
        )
        assertEquals(1, learnedRules.size)
        assertEquals(CalibratedAction.NEXT, learnedRules[0].action)
        assertNull(snapshots.last().learningAction)

        // Runtime mode: calibrated NEXT dispatches once on press, suppresses repeat until release
        assertEquals(
            HidCalibrationResult.Handled(listOf(CalibratedAction.NEXT)),
            HidCalibrationSession.onFrame(null, "CarA", frame(bytes = byteArrayOf(0x05), uptimeMs = 400L)),
        )
        assertEquals(
            HidCalibrationResult.Handled(emptyList()),
            HidCalibrationSession.onFrame(null, "CarA", frame(bytes = byteArrayOf(0x05), uptimeMs = 450L)),
        )
        assertEquals(
            HidCalibrationResult.Handled(emptyList()),
            HidCalibrationSession.onFrame(null, "CarA", frame(bytes = byteArrayOf(0x00), uptimeMs = 500L)),
        )
        // Uncalibrated key byte 0x06 passes through to standard ConsumerKeys parser
        assertEquals(
            HidCalibrationResult.PassThrough,
            HidCalibrationSession.onFrame(null, "CarA", frame(bytes = byteArrayOf(0x06), uptimeMs = 550L)),
        )
        assertEquals(KeyEvent.KEYCODE_MEDIA_NEXT, CalibratedAction.NEXT.keyCode)
        HidCalibrationSession.stopMonitoring(listener)
    }

    @Test
    fun pulseButtonWithoutReleaseFinalizesOnPollTimeout() {
        val learnedRules = ArrayList<HidKeyRule>()
        val listener =
            object : HidCalibrationSession.Listener {
                override fun onSnapshot(snapshot: HidCalibrationSession.LiveSnapshot) = Unit

                override fun onRuleLearned(rule: HidKeyRule) {
                    learnedRules += rule
                }
            }
        HidCalibrationSession.startMonitoring(listener)
        HidCalibrationSession.beginLearning(CalibratedAction.PLAY_PAUSE, nowMs = 1_000L)
        HidCalibrationSession.onFrame(
            null,
            "CarB",
            frame(channel = HidChannel.IAP2, sourceId = "3", descriptorHash = null, bytes = byteArrayOf(0x08), uptimeMs = 1_100L),
        )
        assertNull(HidCalibrationSession.pollLearningTimeout(null, "CarB", nowMs = 1_500L))
        val finalized = HidCalibrationSession.pollLearningTimeout(null, "CarB", nowMs = 2_000L)
        assertNotNull(finalized)
        assertEquals(CalibratedAction.PLAY_PAUSE, finalized!!.action)
        assertEquals(1, learnedRules.size)
        HidCalibrationSession.stopMonitoring(listener)
    }
}
