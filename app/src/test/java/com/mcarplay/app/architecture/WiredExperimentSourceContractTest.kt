package com.mcarplay.app.architecture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WiredExperimentSourceContractTest {
    @Test
    fun standardSourcesContainWiredExperimentAndNoRemoteBridgePackage() {
        val main = File(SourceTree.repoRoot, "app/src/main/java/com/mcarplay/app")
        val remote = File(SourceTree.repoRoot, "app/src/remote/java/com/mcarplay/app")

        assertTrue(File(main, "ui/UsbWiredConnectActivity.kt").isFile)
        assertTrue(File(main, "ui/UsbNcmAutoConnector.kt").isFile)
        assertTrue(File(main, "usb/root/WiredGadgetMain.kt").isFile)
        assertTrue(File(main, "usb/root/WiredUsbMuxMain.kt").isFile)
        assertFalse(File(main, "bridge").exists())
        assertTrue(File(remote, "bridge").isDirectory)
        assertFalse(File(remote, "ui/UsbWiredConnectActivity.kt").exists())
        assertFalse(File(remote, "ui/UsbNcmAutoConnector.kt").exists())
        assertTrue(File(remote, "usb").walkTopDown().none { it.isFile })

        val sharedScript = File(SourceTree.repoRoot, "app/src/main/res/raw/wired_ncm_bench.sh").readText()
        assertFalse(sharedScript.contains("com.mcarplay.app.bridge"))
        assertFalse(sharedScript.contains("UsbMediaBenchActivity"))
    }

    @Test
    fun wiredActivityIsPrivateAndRegisteredByTheSharedManifest() {
        val mainManifest = File(SourceTree.repoRoot, "app/src/main/AndroidManifest.xml").readText()
        val remoteManifest = File(SourceTree.repoRoot, "app/src/remote/AndroidManifest.xml").readText()

        val privateActivity =
            Regex(
                """<activity\b(?=[^>]*android:name="\.ui\.UsbWiredConnectActivity")(?=[^>]*android:exported="false")[^>]*>""",
            )
        assertTrue(privateActivity.containsMatchIn(mainManifest))
        assertFalse(remoteManifest.contains("UsbWiredConnectActivity"))
        assertTrue(remoteManifest.contains(".bridge.BridgeSetupActivity"))
    }

    @Test
    fun homeEntryAndActivityBothCheckTheDefaultOffPreference() {
        val mainActivity = SourceTree.scan("MainActivity.kt").code
        val wiredActivity = SourceTree.scan("ui/UsbWiredConnectActivity.kt").code
        val connector = SourceTree.scan("ui/UsbNcmAutoConnector.kt").code
        val connectBody = connector.substringAfter("fun connect(").substringBefore("fun stopIfActive(")
        val settings = SourceTree.scan("settings/DisplayPanelFragment.kt").code

        assertTrue(mainActivity.contains("CompatibilityPrefs.experimentalWiredUsb(this)"))
        assertTrue(mainActivity.contains("View.VISIBLE") && mainActivity.contains("View.GONE"))
        assertTrue(wiredActivity.contains("!CompatibilityPrefs.experimentalWiredUsb(this)"))
        val confirmation = wiredActivity.indexOf("setPositiveButton")
        val connect = wiredActivity.indexOf("UsbNcmAutoConnector.connect(")
        assertTrue(confirmation >= 0 && connect > confirmation)
        assertTrue(connector.contains("!CompatibilityPrefs.experimentalWiredUsb(context)"))
        assertTrue(connector.contains("CompatibilityPrefs.experimentalWiredUsb(appContext)"))
        val connectedGuard = connectBody.indexOf("Phase.CONNECTED")
        val disabledGuard = connectBody.indexOf("!CompatibilityPrefs.experimentalWiredUsb(context)")
        val rootSetup = connectBody.indexOf("runRoot(")
        assertTrue(connectedGuard >= 0 && disabledGuard > connectedGuard)
        assertTrue(rootSetup > connectBody.indexOf("CompatibilityPrefs.experimentalWiredUsb(appContext)"))
        assertTrue(settings.contains("UsbNcmAutoConnector.stopIfActive(ctx)"))
        val stopIfActive = connector.substringAfter("fun stopIfActive(").substringBefore("fun stop(")
        val stopBody = connector.substringAfter("fun stop(").substringBefore("private fun installScript(")
        val cleanupBody = connector.substringAfter("private fun stopRootResources(")
        assertTrue(stopIfActive.contains("!rootResourcesStarted"))
        assertTrue(stopBody.contains("else if (!shouldRollbackRoot)"))
        assertTrue(cleanupBody.contains("rootResourcesStarted = false"))
    }
}
