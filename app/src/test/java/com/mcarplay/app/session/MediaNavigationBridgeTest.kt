package com.mcarplay.app.session

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.MediaNavigationTarget
import com.mcarplay.app.carlife.CarLifeHudCue
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ManeuverType
import com.mcarplay.app.iap2.NowPlayingState
import com.mcarplay.app.iap2.RouteGuidance
import com.mcarplay.app.iap2.RouteGuidanceStateCode
import com.mcarplay.app.media.CarLifeHudState
import com.mcarplay.app.media.NavigationGuidanceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class MediaNavigationBridgeTest {
    private class RecordingTarget : MediaNavigationTarget {
        override var onNowPlayingSeek: ((Long) -> Unit)? = null
        val updateThreads = CopyOnWriteArrayList<String>()
        val guidance = CopyOnWriteArrayList<RouteGuidance?>()
        val refreshCount = AtomicInteger()

        override fun updateNowPlaying(
            state: NowPlayingState?,
            artworkJpeg: ByteArray?,
            artworkKey: String?,
        ) {
            updateThreads += Thread.currentThread().name
        }

        override fun updateRouteGuidance(guidance: RouteGuidance?) {
            updateThreads += Thread.currentThread().name
            this.guidance += guidance
        }

        override fun refreshRouteGuidance() {
            updateThreads += Thread.currentThread().name
            refreshCount.incrementAndGet()
        }

        fun awaitUpdates(count: Int) {
            val deadline = System.nanoTime() + 2_000_000_000L
            while (updateThreads.size < count && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
        }

        fun awaitGuidance(predicate: (RouteGuidance?) -> Boolean): Boolean {
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!predicate(guidance.lastOrNull()) && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            return predicate(guidance.lastOrNull())
        }
    }

    private class ThrowingTarget : MediaNavigationTarget {
        override var onNowPlayingSeek: ((Long) -> Unit)? = null

        override fun updateNowPlaying(
            state: NowPlayingState?,
            artworkJpeg: ByteArray?,
            artworkKey: String?,
        ): Unit = throw IllegalStateException("media boom")

        override fun updateRouteGuidance(guidance: RouteGuidance?): Unit = throw IllegalStateException("nav boom")
    }

    @Test
    fun mediaAndNavigationPushesRunOnDispatcherThread() {
        NavigationGuidanceState.clearAll()
        CarLifeHudState.clear()
        val app = RuntimeEnvironment.getApplication()
        val target = RecordingTarget()
        val bridge = MediaNavigationBridge()
        try {
            bridge.attach(app, target)
            target.awaitUpdates(2)
            assertEquals(listOf("media-nav-media", "media-nav-nav"), target.updateThreads.sorted())

            target.updateThreads.clear()
            NavigationGuidanceState.publish(
                NavigationGuidanceState.Source.NOTIFICATION,
                RouteGuidance(emptyList(), RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "BridgeRoad"),
            )
            target.awaitUpdates(1)
            assertEquals(listOf("media-nav-nav"), target.updateThreads.toList())
        } finally {
            bridge.detach()
            NavigationGuidanceState.clearAll()
            CarLifeHudState.clear()
        }
    }

    @Test
    fun dispatcherContainsMediaAndNavigationTargetExceptions() {
        NavigationGuidanceState.clearAll()
        CarLifeHudState.clear()
        val app = RuntimeEnvironment.getApplication()
        val logs = CopyOnWriteArrayList<String>()
        val bridge = MediaNavigationBridge(log = { logs += it })
        try {
            bridge.attach(app, ThrowingTarget())
            val deadline = System.nanoTime() + 2_000_000_000L
            while (logs.count { "推送异常" in it } < 2 && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(2, logs.count { "推送异常" in it })
        } finally {
            bridge.detach()
            NavigationGuidanceState.clearAll()
            CarLifeHudState.clear()
        }
    }

    @Test
    fun carLifeHudIsThirdInputAndFallsBackToAndroidNavigationWhenCleared() {
        NavigationGuidanceState.clearAll()
        CarLifeHudState.clear()
        val app = RuntimeEnvironment.getApplication()
        val target = RecordingTarget()
        val bridge = MediaNavigationBridge(enableCarLifeHud = true)
        try {
            NavigationGuidanceState.publish(
                NavigationGuidanceState.Source.NOTIFICATION,
                RouteGuidance(emptyList(), RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "NotifRoad"),
            )
            bridge.attach(app, target)
            target.awaitUpdates(2)

            CarLifeHudState.publish(CarLifeHudCue(turn = 7, meters = 35))
            assertTrue(
                target.awaitGuidance { guidance ->
                    guidance != null &&
                        guidance.currentRoadName == null &&
                        guidance.maneuvers.singleOrNull()?.type == ManeuverType.LEFT_TURN &&
                        guidance.distanceToManeuver == 35u
                },
            )

            CarLifeHudState.clear()
            assertTrue(
                target.awaitGuidance { guidance ->
                    guidance?.currentRoadName == "NotifRoad" && guidance.maneuvers.isEmpty()
                },
            )
        } finally {
            bridge.detach()
            NavigationGuidanceState.clearAll()
            CarLifeHudState.clear()
        }
    }

    @Test
    fun carLifeHudRefreshesUnchangedGuidanceAndStopsAfterClear() {
        NavigationGuidanceState.clearAll()
        CarLifeHudState.clear()
        val app = RuntimeEnvironment.getApplication()
        val target = RecordingTarget()
        val bridge = MediaNavigationBridge(enableCarLifeHud = true, hudRefreshIntervalMillis = 30)
        try {
            bridge.attach(app, target)
            target.awaitUpdates(2)
            assertEquals(0, target.refreshCount.get())

            CarLifeHudState.publish(CarLifeHudCue(turn = 7, meters = 35))
            assertTrue(
                target.awaitGuidance { guidance ->
                    guidance?.maneuvers?.singleOrNull()?.type == ManeuverType.LEFT_TURN
                },
            )
            val deadline = System.nanoTime() + 2_000_000_000L
            while (target.refreshCount.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            assertTrue("active CarWith cue must be refreshed", target.refreshCount.get() > 0)
            assertEquals("media-nav-nav", target.updateThreads.last())

            CarLifeHudState.clear()
            assertTrue(target.awaitGuidance { it == null })
            Thread.sleep(80)
            val stable = target.refreshCount.get()
            Thread.sleep(120)
            assertEquals("no refresh may continue after clear", stable, target.refreshCount.get())
        } finally {
            bridge.detach()
            NavigationGuidanceState.clearAll()
            CarLifeHudState.clear()
        }
    }

    @Test
    fun carLifeHudIsIgnoredWhenBuildGateIsDisabled() {
        NavigationGuidanceState.clearAll()
        CarLifeHudState.clear()
        val app = RuntimeEnvironment.getApplication()
        val target = RecordingTarget()
        val bridge = MediaNavigationBridge()
        try {
            bridge.attach(app, target)
            target.awaitUpdates(2)
            CarLifeHudState.publish(CarLifeHudCue(turn = 7, meters = 35))
            Thread.sleep(100)
            assertEquals(listOf<RouteGuidance?>(null), target.guidance.toList())
            assertEquals(0, target.refreshCount.get())
        } finally {
            bridge.detach()
            NavigationGuidanceState.clearAll()
            CarLifeHudState.clear()
        }
    }

    @Test
    fun detachClearsStaleAmapBroadcastGuidanceWhilePreservingNotificationSource() {
        NavigationGuidanceState.clearAll()
        CarLifeHudState.clear()
        val app = RuntimeEnvironment.getApplication()
        val endpoint =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "test",
                passphrase = "",
                channel = 36,
                securityType = 0,
                airPlayPort = 7000,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = null,
                ipAddresses = listOf("127.0.0.1"),
            )
        val client =
            AirPlayClient(
                initialEndpoint = endpoint,
                log = {},
                context = app,
            )
        val bridge = MediaNavigationBridge()
        try {
            val notifRg = RouteGuidance(emptyList(), RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "NotifRoad")
            val amapRg = RouteGuidance(emptyList(), RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "AmapRoad")

            NavigationGuidanceState.publish(NavigationGuidanceState.Source.NOTIFICATION, notifRg)
            bridge.attach(app, client)
            NavigationGuidanceState.publish(NavigationGuidanceState.Source.AMAP_BROADCAST, amapRg)
            assertEquals("AmapRoad", NavigationGuidanceState.current?.currentRoadName)

            bridge.detach()
            assertEquals("NotifRoad", NavigationGuidanceState.current?.currentRoadName)

            // When only AMap broadcast was active, detach clears NavigationGuidanceState to idle
            NavigationGuidanceState.clearAll()
            val bridge2 = MediaNavigationBridge()
            bridge2.attach(app, client)
            NavigationGuidanceState.publish(NavigationGuidanceState.Source.AMAP_BROADCAST, amapRg)
            assertEquals("AmapRoad", NavigationGuidanceState.current?.currentRoadName)
            bridge2.detach()
            assertNull(NavigationGuidanceState.current)
        } finally {
            client.close()
            NavigationGuidanceState.clearAll()
            CarLifeHudState.clear()
        }
    }
}
