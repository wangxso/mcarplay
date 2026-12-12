package com.mcarplay.app.ui

import android.content.Context
import com.mcarplay.app.compat.CompatibilityPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class WiredExperimentOptInTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        settings().edit().clear().commit()
    }

    @After
    fun tearDown() {
        settings().edit().clear().commit()
    }

    @Test
    fun wiredExperimentIsDefaultOffAndOnlyChangesAfterExplicitOptIn() {
        assertFalse(CompatibilityPrefs.EXPERIMENTAL_WIRED_USB_DEFAULT)
        assertFalse(CompatibilityPrefs.experimentalWiredUsb(context))

        CompatibilityPrefs.setExperimentalWiredUsb(context, true)
        assertTrue(CompatibilityPrefs.experimentalWiredUsb(context))

        CompatibilityPrefs.setExperimentalWiredUsb(context, false)
        assertFalse(CompatibilityPrefs.experimentalWiredUsb(context))
    }

    @Test
    fun connectorRejectsDisabledRequestBeforeStartingRootSetup() {
        var detail = ""
        val dispose = UsbNcmAutoConnector.observe { detail = it.detail }
        try {
            UsbNcmAutoConnector.connect(context)

            assertEquals(UsbNcmAutoConnector.Phase.FAILED, UsbNcmAutoConnector.snapshotPhase())
            assertEquals("请先在设置中启用实验性 USB 有线入口", detail)
        } finally {
            dispose()
        }
    }

    @Test
    fun optingOutWhenNoExperimentIsActiveDoesNotStartRootCleanup() {
        assertFalse(UsbNcmAutoConnector.stopIfActive(context))
    }

    private fun settings() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
}
