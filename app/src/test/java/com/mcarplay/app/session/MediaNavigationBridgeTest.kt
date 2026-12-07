package com.mcarplay.app.session

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.MediaNavigationTarget
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.NowPlayingState
import com.mcarplay.app.iap2.RouteGuidance
import com.mcarplay.app.iap2.RouteGuidanceStateCode
import com.mcarplay.app.media.NavigationGuidanceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class MediaNavigationBridgeTest {
    private class RecordingTarget : MediaNavigationTarget {
        override var onNowPlayingSeek: ((Long) -> Unit)? = null
        val updateThreads = CopyOnWriteArrayList<String>()

        override fun updateNowPlaying(
            state: NowPlayingState?,
            artworkJpeg: ByteArray?,
            artworkKey: String?,
        ) {
            updateThreads += Thread.currentThread().name
        }

        override fun updateRouteGuidance(guidance: RouteGuidance?) {
            updateThreads += Thread.currentThread().name
        }

        fun awaitUpdates(count: Int) {
            val deadline = System.nanoTime() + 2_000_000_000L
            while (updateThreads.size < count && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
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
        }
    }

    @Test
    fun dispatcherContainsMediaAndNavigationTargetExceptions() {
        NavigationGuidanceState.clearAll()
        val app = RuntimeEnvironment.getApplication()
        val logs = CopyOnWriteArrayList<String>()
        val bridge = MediaNavigationBridge { logs += it }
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
        }
    }

    @Test
    fun detachClearsStaleAmapBroadcastGuidanceWhilePreservingNotificationSource() {
        NavigationGuidanceState.clearAll()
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
        }
    }
}
