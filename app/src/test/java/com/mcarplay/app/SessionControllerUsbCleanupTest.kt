package com.mcarplay.app

import android.app.Application
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.session.SessionPhase
import com.mcarplay.app.usb.UsbMediaEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionControllerUsbCleanupTest {
    @Test
    fun disconnectWhileWaitingForUsbReleasesStartingGate() {
        val endpointField = SessionController::class.java.getDeclaredField("usbMediaEndpoint").apply { isAccessible = true }
        val old = endpointField.get(SessionController)
        try {
            endpointField.set(SessionController, UsbMediaEndpoint("usb0", "fe80::1", 7000))
            SessionController.sessionStarting.set(true)
            // A non-user reason keeps disconnect off AutoConnectPrefs (no SharedPreferences in JVM tests).
            synchronized(SessionController) {
                SessionController.disconnect(Application(), DiagnosticCode.VIDEO_CLOSED)
                assertEquals(SessionPhase.STOPPING, SessionController.sessionStateSnapshot().phase)
            }
            assertFalse(SessionController.isUsbMediaBenchConnected())
            assertFalse(SessionController.sessionStarting.get())
            assertTrue(SessionController.sessionStarting.compareAndSet(false, true))
        } finally {
            // Background teardown clears the completion latch; later tests must not see a disconnect in flight.
            val deadline = System.currentTimeMillis() + 5_000L
            while (SessionController.isDisconnecting() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertFalse("background teardown did not finish within 5 seconds", SessionController.isDisconnecting())
            assertEquals(SessionPhase.IDLE, SessionController.sessionStateSnapshot().phase)
            endpointField.set(SessionController, old)
            SessionController.sessionStarting.set(false)
        }
    }
}
