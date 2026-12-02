package com.mcarplay.app.bt

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21], application = Application::class)
class DashboardA2dpRecoveryStoreTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("dashboard-a2dp-test", Context.MODE_PRIVATE)
    private var now = TimeUnit.DAYS.toMillis(7)
    private val peer = "00:11:22:33:44:55"

    private fun openStore() = DashboardA2dpRecoveryStore(prefs) { now }

    @Test
    fun noMarkerDoesNotAttemptToConnect() {
        assertEquals(DashboardA2dpRecoveryStore.Result.NOT_REQUIRED, openStore().restore(peer) { error("unexpected reconnect") })
    }

    @Test
    fun aNewInstanceKeepsFailedRestoresPendingAndClearsAfterSuccess() {
        assertTrue(openStore().record(peer))
        assertEquals(setOf(peer), openStore().peers())
        assertEquals(DashboardA2dpRecoveryStore.Result.PENDING, openStore().restore(peer) { false })
        assertEquals(setOf(peer), openStore().peers())
        assertEquals(DashboardA2dpRecoveryStore.Result.RESTORED, openStore().restore(peer) { true })
        assertTrue(openStore().peers().isEmpty())
    }

    @Test
    fun expiredMarkerDoesNotAttemptToConnect() {
        assertTrue(openStore().record(peer))
        now += TimeUnit.DAYS.toMillis(2)
        assertEquals(DashboardA2dpRecoveryStore.Result.NOT_REQUIRED, openStore().restore(peer) { error("expired marker") })
        assertTrue(openStore().peers().isEmpty())
    }
}
