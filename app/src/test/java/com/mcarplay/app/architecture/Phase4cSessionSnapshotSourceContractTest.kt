package com.mcarplay.app.architecture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Phase4cSessionSnapshotSourceContractTest {
    private val mutableControllerReads =
        listOf(
            "SessionController.sessionStarting",
            "SessionController.videoSender",
            "SessionController.audioSender",
            "SessionController.audioEnabledForSession",
            "SessionController.activeScalePercent",
            "SessionController.activeTargetFps",
            "SessionController.phaseHint",
            "SessionController.currentClient",
            "SessionController.lastCarWifiSsid",
        )

    private fun source(path: String): String = SourceTree.mainKotlinFiles.getValue(path).readText()

    @Test
    fun uiServiceSettingsAndRemoteConsumersDoNotReadMutableControllerState() {
        val consumerPaths =
            listOf(
                "MainActivity.kt",
                "service/CarPlayService.kt",
                "service/ExternalHuService.kt",
                "legal/DisclaimerDialog.kt",
                "settings/DisplayPanelFragment.kt",
                "ui/LogConsoleController.kt",
                "ui/LogExportController.kt",
                "ui/car/CarDashboardActivity.kt",
                "update/UpdateActivity.kt",
            )
        val remoteRoot = File(SourceTree.repoRoot, "app/src/remote/java/com/mcarplay/app")
        val remotePaths =
            listOf(
                File(remoteRoot, "bridge/BridgeCommands.kt"),
                File(remoteRoot, "bridge/ReinstallFlow.kt"),
                File(remoteRoot, "bridge/RemoteDiagnosticCollector.kt"),
                File(remoteRoot, "bridge/UsbMediaBenchActivity.kt"),
                File(remoteRoot, "ui/UsbNcmAutoConnector.kt"),
            )
        val consumers = consumerPaths.map(::source) + remotePaths.map { it.readText() }

        consumers.forEachIndexed { index, text ->
            mutableControllerReads.forEach { field ->
                assertFalse("consumer $index still reads $field", text.contains(field))
            }
        }
    }

    @Test
    fun mainHeroPassesOneSnapshotThroughVisibleStateRendering() {
        val main = source("MainActivity.kt")
        val hero = main.substringAfter("private fun tickHero()").substringBefore("private fun toggleCarLifeSelfTest()")

        assertTrue(hero.contains("val sessionSnapshot = SessionController.refreshSessionSnapshot()"))
        assertTrue(hero.contains("sessionSnapshot.connected"))
        assertTrue(hero.contains("sessionSnapshot.active"))
        assertTrue(hero.contains("applyHeroState(s, sessionSnapshot)"))
        assertTrue(hero.contains("updateHeroStats(sessionSnapshot)"))
        assertTrue(hero.contains("updateAudioTag(sessionSnapshot)"))
    }

    @Test
    fun frameCountersStayOnTheOneSecondMetricsPathWithoutFrameCallbacks() {
        val snapshot = source("session/SessionSnapshot.kt")
        val controller = source("SessionController.kt")
        val frameObserver =
            controller
                .substringAfter("override fun onVideoFrameSent(bytes: Int)")
                .substringBefore("override fun onFirstVideoFrame()")

        assertTrue(snapshot.contains("intervalMs: Long = 1_000L"))
        assertTrue(snapshot.contains("executor.scheduleAtFixedRate"))
        assertFalse("video frame observer must not publish UI snapshots", frameObserver.contains("publishSessionSnapshot"))
        assertFalse("snapshot holder must not own a listener", snapshot.contains("listener"))
    }

    @Test
    fun uiSnapshotReadIsAtomicAndSessionStateSnapshotIsLockFree() {
        val controller = source("SessionController.kt")
        val stateHolder = source("session/SessionStateHolder.kt")
        val snapshot = source("session/SessionSnapshot.kt")

        assertTrue(controller.contains("internal fun sessionSnapshot(): SessionSnapshot = sessionSnapshotHolder.snapshot()"))
        assertTrue(stateHolder.contains("fun snapshot(): SessionStateSnapshot = current"))
        assertTrue(snapshot.contains("fun snapshot(): SessionSnapshot = current.get()"))
        assertTrue(controller.contains("connectionSession.commitTransition(event, liveIdentity).also { publishSessionSnapshot() }"))
    }

    @Test
    fun networkStatusLineIsKeptOutOfSnapshotPublicationAndReadByTheBridge() {
        val controller = source("SessionController.kt")
        val snapshot = source("session/SessionSnapshot.kt")
        val bridge = File(SourceTree.repoRoot, "app/src/remote/java/com/mcarplay/app/bridge/BridgeCommands.kt").readText()
        val snapshotFactory =
            controller
                .substringAfter(
                    "private fun createSessionSnapshot",
                ).substringBefore("internal fun isFormalCarLifeActive")

        assertFalse("snapshot publication must not query the Android network binding", snapshotFactory.contains("statusLine()"))
        assertFalse("the immutable snapshot must not cache the network-backed status line", snapshot.contains("val statusLine: String"))
        assertTrue(bridge.contains("snapshot.bridgeStateDetail(SessionController.statusLine())"))
    }
}
