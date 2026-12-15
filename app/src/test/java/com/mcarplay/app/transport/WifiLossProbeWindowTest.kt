package com.mcarplay.app.transport

import com.mcarplay.app.iap2.Iap2LinkEngine
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiLossProbeWindowTest {
    private val marker = Iap2LinkEngine.MARKER

    @Test
    fun repeatedProbesAfterLossReleaseOnce() {
        val window = WifiLossProbeWindow(0L) { true }
        assertFalse(window.shouldRelease(marker, 4_136L))
        assertTrue(window.shouldRelease(marker, 5_154L))
        assertFalse(window.shouldRelease(marker, 6_142L))
    }

    @Test
    fun recoveryCancelsPendingRelease() {
        var lost = true
        val window = WifiLossProbeWindow(0L) { lost }
        assertFalse(window.shouldRelease(marker, 1_000L))
        lost = false
        assertFalse(window.shouldRelease(marker, 2_000L))
        assertTrue(window.finished)
    }

    @Test
    fun ordinaryTrafficCancelsPendingRelease() {
        val window = WifiLossProbeWindow(0L) { true }
        assertFalse(window.shouldRelease(marker, 1_000L))
        assertFalse(window.shouldRelease(byteArrayOf(1, 2), 1_300L))
        assertFalse(window.shouldRelease(marker, 2_000L))
        assertTrue(window.finished)
    }

    @Test
    fun ignoresDuplicatesAndExpires() {
        val window = WifiLossProbeWindow(0L) { true }
        assertFalse(window.shouldRelease(marker, 1_000L))
        assertFalse(window.shouldRelease(marker, 1_010L))
        assertFalse(window.shouldRelease(marker, 29_500L))
        assertFalse(window.shouldRelease(marker, 30_500L))
        assertTrue(window.finished)
    }
}
