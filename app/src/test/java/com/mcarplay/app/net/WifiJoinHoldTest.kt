package com.mcarplay.app.net

import com.mcarplay.app.net.CarWifiLink.JoinResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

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
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 5_000L, secondWindowMs = 20_000L, settleDelayMs = 400L),
            WifiCarPlayConnector.computeSpecifierWindows(40_000L),
        )
        assertEquals(
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 5_000L, secondWindowMs = 20_000L, settleDelayMs = 400L),
            WifiCarPlayConnector.computeSpecifierWindows(120_000L),
        )
        assertEquals(
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 5_000L, secondWindowMs = 0L, settleDelayMs = 0L),
            WifiCarPlayConnector.computeSpecifierWindows(5_000L),
        )
        assertEquals(
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 5_000L, secondWindowMs = 200L, settleDelayMs = 0L),
            WifiCarPlayConnector.computeSpecifierWindows(5_200L),
        )
        assertEquals(
            WifiCarPlayConnector.SpecifierWindows(firstWindowMs = 5_000L, secondWindowMs = 600L, settleDelayMs = 400L),
            WifiCarPlayConnector.computeSpecifierWindows(6_000L),
        )
    }

    @Test
    fun normalAndUnknownReceiverAssociateInFirstWindowWithoutSettleOrResend() {
        val windows = ArrayList<String>()
        var releases = 0
        var settled = 0
        val result =
            WifiCarPlayConnector.runSpecifierJoin(
                ssid = "Unknown_AP_0001",
                timeoutMillis = 40_000L,
                nowMs = { 1_000L },
                isCancelled = { false },
                requestWindow = { label, windowMs, _, _ ->
                    windows += "$label:$windowMs"
                    "net-first"
                },
                release = { releases++ },
                quickFallback = { error("quickFallback must not run when first window succeeds") },
                awaitSettle = {
                    settled++
                    true
                },
                deepFallback = { error("deepFallback must not run when first window succeeds") },
                log = {},
            )

        assertEquals(JoinResult.Joined("net-first"), result)
        assertEquals(listOf("首窗:5000"), windows)
        assertEquals(0, releases)
        assertEquals(0, settled)
    }

    @Test
    fun tightReceiverDeadlineRecoversWithinBudgetViaReleaseSettleAndResend() {
        var now = 0L
        val events = ArrayList<String>()
        val result =
            WifiCarPlayConnector.runSpecifierJoin(
                ssid = "Tight_Deadline_AP",
                timeoutMillis = 12_000L,
                nowMs = { now },
                isCancelled = { false },
                requestWindow = { label, windowMs, _, _ ->
                    events += "req:$label:$windowMs"
                    if (label == "首窗") {
                        now += windowMs
                        null
                    } else {
                        now += 1_600L
                        "net-resend"
                    }
                },
                release = { events += "release" },
                quickFallback = {
                    events += "quick"
                    null
                },
                awaitSettle = { ms ->
                    events += "settle:$ms"
                    now += ms
                    true
                },
                deepFallback = {
                    events += "deep"
                    null
                },
                log = {},
            )

        assertEquals(JoinResult.Joined("net-resend"), result)
        // 5000ms first + release + quick + 400ms settle + 1600ms resend = 7000ms <= 9000ms tight car window
        assertEquals(7_000L, now)
        assertEquals(listOf("req:首窗:5000", "release", "quick", "settle:400", "req:重发窗:6600"), events)
    }

    @Test
    fun savedSsidQuickFallbackShortCircuitsSettleAndResend() {
        val events = ArrayList<String>()
        val result =
            WifiCarPlayConnector.runSpecifierJoin(
                ssid = "OtherBrand_AP",
                timeoutMillis = 40_000L,
                nowMs = { 0L },
                isCancelled = { false },
                requestWindow = { label, _, _, _ ->
                    events += "req:$label"
                    null
                },
                release = { events += "release" },
                quickFallback = {
                    events += "quick"
                    "net-quick"
                },
                awaitSettle = {
                    events += "settle"
                    true
                },
                deepFallback = {
                    events += "deep"
                    null
                },
                log = {},
            )

        assertEquals(JoinResult.Joined("net-quick"), result)
        assertEquals(listOf("req:首窗", "release", "quick"), events)
    }

    @Test
    fun explicitUnavailableRejectsResendAndFallbacksNegativeCase() {
        val events = ArrayList<String>()
        val result =
            WifiCarPlayConnector.runSpecifierJoin(
                ssid = "AndroidAP_4726",
                timeoutMillis = 40_000L,
                nowMs = { 0L },
                isCancelled = { false },
                requestWindow = { label, _, _, failure ->
                    events += "req:$label"
                    failure.set(JoinResult.Blocked.NOT_ALLOWED)
                    null
                },
                release = { events += "release" },
                quickFallback = {
                    events += "quick"
                    "unexpected"
                },
                awaitSettle = {
                    events += "settle"
                    true
                },
                deepFallback = {
                    events += "deep"
                    "unexpected"
                },
                log = {},
            )

        assertEquals(JoinResult.Blocked.NOT_ALLOWED, result)
        assertEquals(listOf("req:首窗", "release"), events)
    }

    @Test
    fun cancelDuringResendSettleAbortsBeforeSecondRequest() {
        var now = 0L
        var cancelled = false
        val windows = ArrayList<String>()
        val result =
            WifiCarPlayConnector.runSpecifierJoin(
                ssid = "Cancel_AP",
                timeoutMillis = 40_000L,
                nowMs = { now },
                isCancelled = { cancelled },
                requestWindow = { label, _, _, _ ->
                    windows += label
                    null
                },
                release = {},
                quickFallback = { null },
                awaitSettle = { settleMs ->
                    WifiCarPlayConnector.awaitResendSettle(
                        settleDelayMs = settleMs,
                        nowMs = { now },
                        isCancelled = { cancelled },
                        awaitLatch = { _: CountDownLatch, stepMs: Long ->
                            now += stepMs
                            cancelled = true
                            false
                        },
                    )
                },
                deepFallback = { error("deepFallback must not run after cancel") },
                log = {},
            )

        assertEquals(JoinResult.Unavailable, result)
        assertEquals(listOf("首窗"), windows)
        assertEquals(200L, now)
    }

    @Test
    fun persistentZeroCallbackFallsBackToDeepFallbackAfterSecondWindow() {
        val events = ArrayList<String>()
        val result =
            WifiCarPlayConnector.runSpecifierJoin(
                ssid = "Deep_AP",
                timeoutMillis = 40_000L,
                nowMs = { 0L },
                isCancelled = { false },
                requestWindow = { label, _, _, _ ->
                    events += "req:$label"
                    null
                },
                release = { events += "release" },
                quickFallback = {
                    events += "quick"
                    null
                },
                awaitSettle = { ms ->
                    events += "settle:$ms"
                    true
                },
                deepFallback = {
                    events += "deep"
                    "net-deep"
                },
                log = {},
            )

        assertEquals(JoinResult.Joined("net-deep"), result)
        assertEquals(listOf("req:首窗", "release", "quick", "settle:400", "req:重发窗", "release", "deep"), events)
    }
}
