package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiJoinHoldTest {
    @Test
    fun pickerShownAfterRequestCountsAsPendingChoice() {
        assertTrue(WifiCarPlayConnector.isUserChoicePending(uiPausedAtMs = 1_015, uiStopped = false, requestedAtMs = 1_000))
    }

    @Test
    fun uiLeftBeforeRequestOrStillInFrontIsNotPendingChoice() {
        assertFalse(
            "Already in another app: cannot tell a hung request from a picker",
            WifiCarPlayConnector.isUserChoicePending(900, false, 1_000),
        )
        assertFalse(WifiCarPlayConnector.isUserChoicePending(null, false, 1_000))
    }

    @Test
    fun homeLockOrAppSwitchAfterRequestKeepsFastRecovery() {
        // 浮窗选择框只 onPause；Home/锁屏/切应用会 onStop，挂起无框时须保留 5 秒快速兜底
        assertFalse(WifiCarPlayConnector.isUserChoicePending(uiPausedAtMs = 1_015, uiStopped = true, requestedAtMs = 1_000))
    }

    @Test
    fun firstWindowExtendsOnlyWhileChoiceIsPendingAndWithinLimit() {
        assertTrue(WifiCarPlayConnector.shouldKeepWaiting(now = 4_000, deadline = 5_000, holdDeadline = 40_000, userChoicePending = false))
        assertFalse(WifiCarPlayConnector.shouldKeepWaiting(now = 5_000, deadline = 5_000, holdDeadline = 40_000, userChoicePending = false))
        assertTrue(WifiCarPlayConnector.shouldKeepWaiting(now = 12_000, deadline = 5_000, holdDeadline = 40_000, userChoicePending = true))
        assertFalse(WifiCarPlayConnector.shouldKeepWaiting(now = 40_000, deadline = 5_000, holdDeadline = 40_000, userChoicePending = true))
    }

    @Test
    fun computeSpecifierWindowsPlansFirstWindowSettleDelayAndSecondWindow() {
        assertEquals(
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 8_000L, secondWindowMs = 20_000L, settleDelayMs = 400L),
            WifiCarPlayConnector.computeSpecifierWindows(40_000L),
        )
        assertEquals(
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 8_000L, secondWindowMs = 20_000L, settleDelayMs = 400L),
            WifiCarPlayConnector.computeSpecifierWindows(120_000L),
        )
        assertEquals(
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 5_000L, secondWindowMs = 0L, settleDelayMs = 0L),
            WifiCarPlayConnector.computeSpecifierWindows(5_000L),
        )
        assertEquals(
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 8_000L, secondWindowMs = 200L, settleDelayMs = 0L),
            WifiCarPlayConnector.computeSpecifierWindows(8_200L),
        )
        assertEquals(
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 8_000L, secondWindowMs = 600L, settleDelayMs = 400L),
            WifiCarPlayConnector.computeSpecifierWindows(9_000L),
        )
    }
}
