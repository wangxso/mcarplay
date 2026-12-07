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
        hasReportIdPrefix: Boolean = false,
    ): RawHidFrame =
        RawHidFrame(
            channel = channel,
            sourceId = sourceId,
            descriptorHash = descriptorHash,
            descriptorIsVariableBitmap = isBitmap,
            bytes = bytes,
            isTouchDevice = isTouch,
            uptimeMs = uptimeMs,
            hasReportIdPrefix = hasReportIdPrefix,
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

    @Test
    fun reportIdPrefixedIdleFrameIsNotLearnedAsPress() {
        val reportIdDescriptor =
            byteArrayOf(
                0x05,
                0x0C,
                0x09,
                0x01,
                0xA1.toByte(),
                0x01,
                0x85.toByte(),
                0x02,
                0x15,
                0x01,
                0x25,
                0x02,
                0x75,
                0x08,
                0x95.toByte(),
                0x01,
                0x09,
                0xB5.toByte(),
                0x09,
                0xB6.toByte(),
                0x81.toByte(),
                0x00,
                0xC0.toByte(),
            )
        assertTrue(HidKeyCalibration.descriptorHasReportIds(reportIdDescriptor))
        assertFalse(HidKeyCalibration.descriptorHasReportIds(byteArrayOf(0x05, 0x0C, 0x09, 0x01, 0xA1.toByte(), 0x01, 0xC0.toByte())))

        val learnedRules = ArrayList<HidKeyRule>()
        val listener =
            object : HidCalibrationSession.Listener {
                override fun onSnapshot(snapshot: HidCalibrationSession.LiveSnapshot) = Unit

                override fun onRuleLearned(rule: HidKeyRule) {
                    learnedRules += rule
                }
            }
        HidCalibrationSession.startMonitoring(listener)
        HidCalibrationSession.beginLearning(CalibratedAction.NEXT, nowMs = 100L)

        // Idle frame with Report ID prefix `02 00` arrives before press -> must be ignored as baseline
        HidCalibrationSession.onFrame(
            null,
            "CarRid",
            frame(bytes = byteArrayOf(0x02, 0x00), uptimeMs = 150L, hasReportIdPrefix = true),
        )
        // Actual press `02 04` then release `02 00`
        HidCalibrationSession.onFrame(
            null,
            "CarRid",
            frame(bytes = byteArrayOf(0x02, 0x04), uptimeMs = 200L, hasReportIdPrefix = true),
        )
        HidCalibrationSession.onFrame(
            null,
            "CarRid",
            frame(bytes = byteArrayOf(0x02, 0x00), uptimeMs = 250L, hasReportIdPrefix = true),
        )

        assertEquals(1, learnedRules.size)
        assertEquals(2, learnedRules[0].reportId)
        assertEquals(1, learnedRules[0].byteIndex)
        assertEquals(0x04, learnedRules[0].maskOrValue)
        // Must NOT fire on idle `02 00`; MUST fire on `02 04`
        assertEquals(
            HidCalibrationResult.PassThrough,
            HidCalibrationSession.onFrame(
                null,
                "CarRid",
                frame(bytes = byteArrayOf(0x02, 0x00), uptimeMs = 300L, hasReportIdPrefix = true),
            ),
        )
        assertEquals(
            HidCalibrationResult.Handled(listOf(CalibratedAction.NEXT)),
            HidCalibrationSession.onFrame(
                null,
                "CarRid",
                frame(bytes = byteArrayOf(0x02, 0x04), uptimeMs = 350L, hasReportIdPrefix = true),
            ),
        )
        HidCalibrationSession.stopMonitoring(listener)
    }

    @Test
    fun clearingCalibratedKeyPreservesImmediateUncalibratedKeyAndUnrelatedReportIds() {
        val rule =
            HidKeyCalibration.inferRule(
                CalibratedAction.NEXT,
                frame(bytes = byteArrayOf(0x02, 0x04), uptimeMs = 100L, hasReportIdPrefix = true),
                byteArrayOf(0x02, 0x00),
            )!!
        HidCalibrationMemory.saveRule(null, "CarComposite", rule)

        // Calibrated `02 04` held -> fires NEXT
        assertEquals(
            HidCalibrationResult.Handled(listOf(CalibratedAction.NEXT)),
            HidCalibrationSession.onFrame(
                null,
                "CarComposite",
                frame(bytes = byteArrayOf(0x02, 0x04), uptimeMs = 200L, hasReportIdPrefix = true),
            ),
        )
        // Unrelated Report ID `01 01` arrives while `02 04` is held -> passes through AND preserves `02 04` hold edge
        assertEquals(
            HidCalibrationResult.PassThrough,
            HidCalibrationSession.onFrame(
                null,
                "CarComposite",
                frame(bytes = byteArrayOf(0x01, 0x01), uptimeMs = 220L, hasReportIdPrefix = true),
            ),
        )
        assertEquals(
            HidCalibrationResult.Handled(emptyList()),
            HidCalibrationSession.onFrame(
                null,
                "CarComposite",
                frame(bytes = byteArrayOf(0x02, 0x04), uptimeMs = 250L, hasReportIdPrefix = true),
            ),
        )
        // Uncalibrated key `02 06` immediately follows `02 04` (same scope, non-idle) -> must PassThrough and reset edge
        assertEquals(
            HidCalibrationResult.PassThrough,
            HidCalibrationSession.onFrame(
                null,
                "CarComposite",
                frame(bytes = byteArrayOf(0x02, 0x06), uptimeMs = 300L, hasReportIdPrefix = true),
            ),
        )
        // Next `02 04` fires cleanly (and resets default edge from `02 06` via [0x02, 0x00])
        assertEquals(
            HidCalibrationResult.Handled(listOf(CalibratedAction.NEXT), residualReport = byteArrayOf(0x02, 0x00)),
            HidCalibrationSession.onFrame(
                null,
                "CarComposite",
                frame(bytes = byteArrayOf(0x02, 0x04), uptimeMs = 350L, hasReportIdPrefix = true),
            ),
        )
    }

    @Test
    fun compositeDescriptorWithVariableAndArrayFieldsSelectsMatchTypePerField() {
        // Report ID 1 = Variable bitmap (B0, B1, B5, B6); Report ID 2 = Array selector (00, B5, B6, CD)
        val compositeDescriptor =
            byteArrayOf(
                0x05,
                0x0C,
                0x09,
                0x01,
                0xA1.toByte(),
                0x01,
                0x85.toByte(),
                0x01,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95.toByte(),
                0x04,
                0x09,
                0xB0.toByte(),
                0x09,
                0xB1.toByte(),
                0x09,
                0xB5.toByte(),
                0x09,
                0xB6.toByte(),
                0x81.toByte(),
                0x02,
                0x75,
                0x04,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x03,
                0x85.toByte(),
                0x02,
                0x15,
                0x00,
                0x25,
                0x03,
                0x75,
                0x08,
                0x95.toByte(),
                0x01,
                0x09,
                0x00,
                0x09,
                0xB5.toByte(),
                0x09,
                0xB6.toByte(),
                0x09,
                0xCD.toByte(),
                0x81.toByte(),
                0x00,
                0xC0.toByte(),
            )
        val keyMap = ConsumerKeys.parseDescriptor(compositeDescriptor)!!
        assertFalse("Global keyMap.isArray is false because Report ID 1 is Variable", keyMap.isArray)

        // Variable field `01 04` -> BIT_MASK
        val varRule =
            HidKeyCalibration.inferRule(
                CalibratedAction.NEXT,
                frame(
                    bytes = byteArrayOf(0x01, 0x04),
                    hasReportIdPrefix = true,
                    isBitmap = !keyMap.isArray,
                ).copy(consumerKeyMap = keyMap),
                byteArrayOf(0x01, 0x00),
            )!!
        assertEquals(HidMatchType.BIT_MASK, varRule.matchType)

        // Array field `02 01` -> must be BYTE_VALUE (NOT BIT_MASK!) so `02 03` does NOT match
        val arrayRule =
            HidKeyCalibration.inferRule(
                CalibratedAction.PLAY_PAUSE,
                frame(
                    bytes = byteArrayOf(0x02, 0x01),
                    hasReportIdPrefix = true,
                    isBitmap = !keyMap.isArray,
                ).copy(consumerKeyMap = keyMap),
                byteArrayOf(0x02, 0x00),
            )!!
        assertEquals(HidMatchType.BYTE_VALUE, arrayRule.matchType)
        assertEquals(2, arrayRule.reportId)
        assertEquals(1, arrayRule.byteIndex)
        assertEquals(0x01, arrayRule.maskOrValue)
        assertTrue(arrayRule.matches(frame(bytes = byteArrayOf(0x02, 0x01), hasReportIdPrefix = true)))
        assertFalse(arrayRule.matches(frame(bytes = byteArrayOf(0x02, 0x03), hasReportIdPrefix = true)))
    }

    @Test
    fun partiallyMatchedBitmapReportPreservesUncalibratedBitAndReleasesCleanly() {
        val rule =
            HidKeyCalibration.inferRule(
                CalibratedAction.VOICE,
                frame(isBitmap = true, bytes = byteArrayOf(0x04), uptimeMs = 100L),
                byteArrayOf(0x00),
            )!!
        HidCalibrationMemory.saveRule(null, "CarBitmap", rule)

        // Calibrated bit 0x04 + uncalibrated bit 0x02 held together -> VOICE fires + residual [0x02] forwarded
        assertEquals(
            HidCalibrationResult.Handled(listOf(CalibratedAction.VOICE), residualReport = byteArrayOf(0x02)),
            HidCalibrationSession.onFrame(null, "CarBitmap", frame(isBitmap = true, bytes = byteArrayOf(0x06), uptimeMs = 200L)),
        )
        // Uncalibrated bit 0x02 released while 0x04 stays held -> emits one [0x00] residual so default decoder clears edge
        assertEquals(
            HidCalibrationResult.Handled(emptyList(), residualReport = byteArrayOf(0x00)),
            HidCalibrationSession.onFrame(null, "CarBitmap", frame(isBitmap = true, bytes = byteArrayOf(0x04), uptimeMs = 250L)),
        )
        // Holding 0x04 afterwards -> no residual needed
        assertEquals(
            HidCalibrationResult.Handled(emptyList(), residualReport = null),
            HidCalibrationSession.onFrame(null, "CarBitmap", frame(isBitmap = true, bytes = byteArrayOf(0x04), uptimeMs = 300L)),
        )
    }

    @Test
    fun calibratedOnlyReportAfterPassedThroughKeyResetsDefaultEdge() {
        val bitRule =
            HidKeyCalibration.inferRule(
                CalibratedAction.VOICE,
                frame(isBitmap = true, bytes = byteArrayOf(0x04), uptimeMs = 100L),
                byteArrayOf(0x00),
            )!!
        HidCalibrationMemory.saveRule(null, "CarBitTransition", bitRule)

        // Uncalibrated `0x02` passes through -> transition directly to calibrated `0x04` must emit [0x00] to clear default edge
        assertEquals(
            HidCalibrationResult.PassThrough,
            HidCalibrationSession.onFrame(null, "CarBitTransition", frame(isBitmap = true, bytes = byteArrayOf(0x02), uptimeMs = 200L)),
        )
        assertEquals(
            HidCalibrationResult.Handled(listOf(CalibratedAction.VOICE), residualReport = byteArrayOf(0x00)),
            HidCalibrationSession.onFrame(null, "CarBitTransition", frame(isBitmap = true, bytes = byteArrayOf(0x04), uptimeMs = 250L)),
        )
        assertEquals(
            HidCalibrationResult.Handled(emptyList(), residualReport = null),
            HidCalibrationSession.onFrame(null, "CarBitTransition", frame(isBitmap = true, bytes = byteArrayOf(0x00), uptimeMs = 300L)),
        )
        assertEquals(
            HidCalibrationResult.PassThrough,
            HidCalibrationSession.onFrame(null, "CarBitTransition", frame(isBitmap = true, bytes = byteArrayOf(0x02), uptimeMs = 350L)),
        )

        // Same transition for Report-ID Array (`BYTE_VALUE`) rule: `02 06` -> `02 05` emits idle `02 00`
        val arrayRule =
            HidKeyCalibration.inferRule(
                CalibratedAction.VOICE,
                frame(isBitmap = false, bytes = byteArrayOf(0x02, 0x05), uptimeMs = 100L, hasReportIdPrefix = true),
                byteArrayOf(0x02, 0x00),
            )!!
        HidCalibrationMemory.saveRule(null, "CarArrayTransition", arrayRule)
        assertEquals(
            HidCalibrationResult.PassThrough,
            HidCalibrationSession.onFrame(
                null,
                "CarArrayTransition",
                frame(isBitmap = false, bytes = byteArrayOf(0x02, 0x06), uptimeMs = 400L, hasReportIdPrefix = true),
            ),
        )
        assertEquals(
            HidCalibrationResult.Handled(listOf(CalibratedAction.VOICE), residualReport = byteArrayOf(0x02, 0x00)),
            HidCalibrationSession.onFrame(
                null,
                "CarArrayTransition",
                frame(isBitmap = false, bytes = byteArrayOf(0x02, 0x05), uptimeMs = 450L, hasReportIdPrefix = true),
            ),
        )
    }

    @Test
    fun memoryAndSessionRejectNonPersistableIdentitiesWithoutSharingSlots() {
        for (raw in listOf(null, "", "   ", "unknown", "Unknown", "default", "---")) {
            assertNull("expected null persistableReceiverKey for '$raw'", HidCalibrationMemory.persistableReceiverKey(raw))
        }
        assertNotNull(HidCalibrationMemory.persistableReceiverKey("Trumpchi GM8"))

        val press = frame(descriptorHash = "abc123", bytes = byteArrayOf(0x05), uptimeMs = 100L)
        val rule = HidKeyCalibration.inferRule(CalibratedAction.NEXT, press, byteArrayOf(0x00))!!
        HidCalibrationMemory.saveRule(null, "Trumpchi GM8", rule)

        assertTrue(HidCalibrationMemory.load(null, "").isEmpty)
        assertTrue(HidCalibrationMemory.load(null, "unknown").isEmpty)
        assertTrue(HidCalibrationMemory.load(null, "default").isEmpty)

        assertTrue(HidCalibrationMemory.saveRule(null, "", rule).isEmpty)
        assertTrue(HidCalibrationMemory.saveRule(null, "unknown", rule).isEmpty)
        assertTrue(HidCalibrationMemory.saveRule(null, "default", rule).isEmpty)
        assertTrue(HidCalibrationMemory.load(null, "").isEmpty)

        var learnedCallbacks = 0
        val listener =
            object : HidCalibrationSession.Listener {
                override fun onSnapshot(snapshot: HidCalibrationSession.LiveSnapshot) = Unit

                override fun onRuleLearned(rule: HidKeyRule) {
                    learnedCallbacks++
                }
            }
        HidCalibrationSession.startMonitoring(listener)
        try {
            HidCalibrationSession.beginLearning(CalibratedAction.NEXT, nowMs = 50L)
            HidCalibrationSession.onFrame(null, "", frame(descriptorHash = "abc123", bytes = byteArrayOf(0x05), uptimeMs = 100L))
            HidCalibrationSession.onFrame(null, "", frame(descriptorHash = "abc123", bytes = byteArrayOf(0x00), uptimeMs = 150L))
            assertEquals(0, learnedCallbacks)
            assertTrue(HidCalibrationMemory.load(null, "").isEmpty)
            assertEquals(
                HidCalibrationResult.PassThrough,
                HidCalibrationSession.onFrame(null, "", frame(descriptorHash = "abc123", bytes = byteArrayOf(0x05), uptimeMs = 200L)),
            )

            HidCalibrationSession.beginLearning(CalibratedAction.VOICE, nowMs = 300L)
            HidCalibrationSession.onFrame(null, "unknown", frame(descriptorHash = "abc123", bytes = byteArrayOf(0x09), uptimeMs = 350L))
            assertNull(
                HidCalibrationSession.pollLearningTimeout(
                    null,
                    "unknown",
                    nowMs = 350L + HidCalibrationSession.PULSE_FINALIZE_MS + 10L,
                ),
            )
            assertEquals(0, learnedCallbacks)
            assertTrue(HidCalibrationMemory.load(null, "unknown").isEmpty)
        } finally {
            HidCalibrationSession.stopMonitoring(listener)
        }
    }
}
