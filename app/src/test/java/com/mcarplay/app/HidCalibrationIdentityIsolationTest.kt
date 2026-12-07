package com.mcarplay.app

import com.mcarplay.app.input.CalibratedAction
import com.mcarplay.app.input.HidCalibrationMemory
import com.mcarplay.app.input.HidCalibrationResult
import com.mcarplay.app.input.HidCalibrationSession
import com.mcarplay.app.input.HidChannel
import com.mcarplay.app.input.HidKeyCalibration
import com.mcarplay.app.input.RawHidFrame
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class HidCalibrationIdentityIsolationTest {
    @Before
    fun setUp() {
        HidCalibrationSession.resetForTest()
        HidCalibrationMemory.resetForTest()
        SessionController.resetCalibrationIdentityForTest()
    }

    @After
    fun tearDown() {
        HidCalibrationSession.resetForTest()
        HidCalibrationMemory.resetForTest()
        SessionController.resetCalibrationIdentityForTest()
    }

    private fun sampleFrame(
        bytes: ByteArray = byteArrayOf(0x04),
        uptimeMs: Long = 100L,
    ): RawHidFrame =
        RawHidFrame(
            channel = HidChannel.AIRPLAY,
            sourceId = "hid-src",
            descriptorHash = "deadbeef01020304",
            descriptorIsVariableBitmap = false,
            bytes = bytes,
            isTouchDevice = false,
            uptimeMs = uptimeMs,
            hasReportIdPrefix = false,
        )

    @Test
    fun connectedUnidentifiedReceiverDoesNotInheritPreviousReceiverCalibration() {
        val identityA = "mfg_a|model_a|inst_a"
        val ruleA = HidKeyCalibration.inferRule(CalibratedAction.VOICE, sampleFrame(), byteArrayOf(0x00))!!
        HidCalibrationMemory.saveRule(null, identityA, ruleA)

        // Connected to identified receiver A: calibration profile A applies and is recorded as last disconnected display identity.
        val resolvedA = SessionController.resolveCalibrationIdentity(connected = true, connectedIdentity = identityA)
        assertEquals(identityA, resolvedA)
        assertEquals(
            HidCalibrationResult.Handled(listOf(CalibratedAction.VOICE), residualReport = null),
            HidCalibrationSession.onFrame(null, resolvedA, sampleFrame(uptimeMs = 150L)),
        )

        // When disconnected, UI can still inspect/clear the last identified receiver.
        assertEquals(identityA, SessionController.resolveCalibrationIdentity(connected = false, connectedIdentity = null))

        // Connecting unidentified receiver B with an empty receiverIdentity must NOT fall back to receiver A.
        HidCalibrationSession.clearEdges()
        val resolvedB = SessionController.resolveCalibrationIdentity(connected = true, connectedIdentity = "")
        assertEquals("", resolvedB)
        assertEquals(
            HidCalibrationResult.PassThrough,
            HidCalibrationSession.onFrame(null, resolvedB, sampleFrame(uptimeMs = 250L)),
        )

        // Subsequent identified receiver C updates lastCalibrationIdentity and does not reuse A's rules.
        val identityC = "mfg_c|model_c|inst_c"
        val resolvedC = SessionController.resolveCalibrationIdentity(connected = true, connectedIdentity = identityC)
        assertEquals(identityC, resolvedC)
        assertEquals(
            HidCalibrationResult.PassThrough,
            HidCalibrationSession.onFrame(null, resolvedC, sampleFrame(uptimeMs = 350L)),
        )
        assertEquals(identityC, SessionController.resolveCalibrationIdentity(connected = false, connectedIdentity = null))
    }
}
