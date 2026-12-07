package com.mcarplay.app.media

import android.media.session.PlaybackState
import com.mcarplay.app.iap2.DistanceUnits
import com.mcarplay.app.iap2.ManeuverType
import com.mcarplay.app.iap2.PlaybackStatus
import com.mcarplay.app.iap2.RouteGuidance
import com.mcarplay.app.iap2.RouteGuidanceStateCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaAndNavigationPipelineTest {
    @Test
    fun mediaToNowPlayingMapsFieldsAndDeterministicPersistentId() {
        val sample =
            MediaSessionsState.NowPlaying(
                title = "Night Drive",
                artist = "Synthwave",
                playing = true,
                pkg = "com.example.music",
                positionMs = 12_000L,
                playbackSpeed = 1.0f,
                durationMs = 180_000L,
                anchoredAtMs = 1_000L,
                album = "Midnight",
                albumArtist = "Synthwave",
                genre = "Electronic",
                trackNumber = 3L,
                trackCount = 10L,
                appName = "Example Music",
                canSetElapsedTime = true,
                playbackStateCode = PlaybackState.STATE_PLAYING,
                artKey = "k1",
                artJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
            )
        val first = MediaToNowPlaying.convert(sample, nowElapsedMs = 4_000L)
        val state = first.state!!
        assertEquals("Night Drive", state.media?.title)
        assertEquals("Synthwave", state.media?.artist)
        assertEquals("Midnight", state.media?.album)
        assertEquals(180_000u, state.media?.durationMs)
        assertEquals(3.toUShort(), state.media?.trackNumber)
        assertEquals(PlaybackStatus.PLAYING, state.playback?.status)
        assertEquals(15_000u, state.playback?.elapsedMs)
        assertEquals(100.toUShort(), state.playback?.playbackSpeedX100)
        assertEquals(true, state.playback?.canSetElapsedTime)
        assertEquals("Example Music", state.playback?.appName)
        assertEquals("com.example.music", state.playback?.appBundleId)

        val second = MediaToNowPlaying.convert(sample.copy(positionMs = 30_000L), nowElapsedMs = 4_000L)
        assertEquals(state.media?.persistentId, second.state?.media?.persistentId)

        val differentTrack = MediaToNowPlaying.convert(sample.copy(title = "Other Song"), nowElapsedMs = 4_000L)
        assertNotEquals(state.media?.persistentId, differentTrack.state?.media?.persistentId)
    }

    @Test
    fun amapBroadcastParserMapsGuideInfoAndStateChanges() {
        val result =
            AmapBroadcastParser.parse(
                mapOf(
                    AmapBroadcastParser.KEY_TYPE to AmapBroadcastParser.TYPE_GUIDE_INFO,
                    AmapBroadcastParser.EXTRA_ICON to 11,
                    AmapBroadcastParser.EXTRA_ROUNDABOUT_NUM to 3,
                    AmapBroadcastParser.EXTRA_SEG_REMAIN_DIS to 450,
                    AmapBroadcastParser.EXTRA_ROUTE_REMAIN_DIS to 12_500,
                    AmapBroadcastParser.EXTRA_ROUTE_REMAIN_TIME to 900,
                    AmapBroadcastParser.EXTRA_CUR_ROAD_NAME to "中关村大街",
                    AmapBroadcastParser.EXTRA_NEXT_ROAD_NAME to "北四环西路",
                    AmapBroadcastParser.EXTRA_DEST_NAME to "首都机场",
                ),
            )
        assertTrue(result is AmapBroadcastParser.ParseResult.Update)
        val rg = (result as AmapBroadcastParser.ParseResult.Update).guidance
        assertEquals(RouteGuidanceStateCode.ROUTE_SET, rg.state)
        assertEquals("中关村大街", rg.currentRoadName)
        assertEquals("首都机场", rg.destinationName)
        assertEquals(450u, rg.distanceToManeuver)
        assertEquals(DistanceUnits.METERS, rg.distanceToManeuverUnits)
        assertEquals(12_500u, rg.distanceRemaining)
        assertEquals(DistanceUnits.KM, rg.distanceUnits)
        assertEquals(900uL, rg.timeRemaining)
        assertEquals(ManeuverType.ROUNDABOUT_EXIT_3, rg.maneuvers.single().type)
        assertEquals("北四环西路", rg.maneuvers.single().afterRoadName)

        val exitResult =
            AmapBroadcastParser.parse(
                mapOf(
                    AmapBroadcastParser.KEY_TYPE to AmapBroadcastParser.TYPE_STATE_CHANGE,
                    AmapBroadcastParser.EXTRA_STATE to 9,
                ),
            )
        assertEquals(AmapBroadcastParser.ParseResult.Clear, exitResult)
    }

    @Test
    fun navigationNotificationParserExtractsChineseAndEnglishDirections() {
        val zh =
            NavigationNotificationParser.parse(
                packageName = "com.autonavi.minimap",
                title = "350米后 环岛第2出口 进入建国路",
                text = "剩余 8.5公里 15分钟",
            )
        assertNotNull(zh)
        assertEquals(ManeuverType.ROUNDABOUT_EXIT_2, zh!!.maneuvers.single().type)
        assertEquals(350u, zh.distanceToManeuver)
        assertEquals(8_500u, zh.distanceRemaining)
        assertEquals(900uL, zh.timeRemaining)
        assertEquals("建国路", zh.maneuvers.single().afterRoadName)

        val en =
            NavigationNotificationParser.parse(
                packageName = "com.google.android.apps.maps",
                title = "200 m Turn right onto Market St",
                text = "1.2 km · 4 min",
            )
        assertNotNull(en)
        assertEquals(ManeuverType.RIGHT_TURN, en!!.maneuvers.single().type)
        assertEquals(200u, en.distanceToManeuver)
        assertEquals(1_200u, en.distanceRemaining)
        assertEquals(240uL, en.timeRemaining)

        // Unsupported package or non-navigation notification is ignored
        assertNull(NavigationNotificationParser.parse("com.example.chat", "Hello", "200 m away"))
    }

    @Test
    fun navigationGuidanceStatePrioritizesAmapBroadcastOverNotification() {
        NavigationGuidanceState.clearAll()
        try {
            val notifRg = RouteGuidance(emptyList(), RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "NotifRoad")
            val amapRg = RouteGuidance(emptyList(), RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "AmapRoad")

            NavigationGuidanceState.publish(NavigationGuidanceState.Source.NOTIFICATION, notifRg)
            assertEquals("NotifRoad", NavigationGuidanceState.current?.currentRoadName)

            NavigationGuidanceState.publish(NavigationGuidanceState.Source.AMAP_BROADCAST, amapRg)
            assertEquals("AmapRoad", NavigationGuidanceState.current?.currentRoadName)

            NavigationGuidanceState.clearSource(NavigationGuidanceState.Source.AMAP_BROADCAST)
            assertEquals("NotifRoad", NavigationGuidanceState.current?.currentRoadName)

            NavigationGuidanceState.clearSource(NavigationGuidanceState.Source.NOTIFICATION)
            assertNull(NavigationGuidanceState.current)
        } finally {
            NavigationGuidanceState.clearAll()
        }
    }

    @Test
    fun navigationNotificationObserverClearsCachedGuidanceWhenNotificationBecomesNonNavigation() {
        NavigationGuidanceState.clearAll()
        NavigationNotificationObserver.onListenerDisconnected()
        try {
            val route1 = RouteGuidance(emptyList(), RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "Road 1")
            val route2 = RouteGuidance(emptyList(), RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "Road 2")

            NavigationNotificationObserver.handleParsedNotification("k1", route1)
            assertEquals("Road 1", NavigationGuidanceState.current?.currentRoadName)

            // Updating k1 in place with non-navigation content (null) removes stale k1 guidance
            NavigationNotificationObserver.handleParsedNotification("k1", null)
            assertNull(NavigationGuidanceState.current)

            // With k2 active, a non-navigation update on k1 falls back to k2; uncached k3 leaves k2 untouched
            NavigationNotificationObserver.handleParsedNotification("k2", route2)
            NavigationNotificationObserver.handleParsedNotification("k1", route1)
            NavigationNotificationObserver.handleParsedNotification("k1", null)
            assertEquals("Road 2", NavigationGuidanceState.current?.currentRoadName)

            NavigationNotificationObserver.handleParsedNotification("k3", null)
            assertEquals("Road 2", NavigationGuidanceState.current?.currentRoadName)
        } finally {
            NavigationNotificationObserver.onListenerDisconnected()
            NavigationGuidanceState.clearAll()
        }
    }

    @Test
    fun selectNowPlayingSessionMatchesDisplayedAndSeekTargetsWhenNoSessionIsPlaying() {
        data class FakeSession(
            val id: String,
            val playing: Boolean,
            val hasMetadata: Boolean,
        )

        val bufferingWithMeta = FakeSession("buffering", playing = false, hasMetadata = true)
        val pausedWithMeta = FakeSession("paused", playing = false, hasMetadata = true)
        val sessions = listOf(bufferingWithMeta, pausedWithMeta)

        val displayed =
            selectNowPlayingSession(
                sessions = sessions,
                isPlaying = { it.playing },
                hasMetadata = { it.hasMetadata },
            )
        val seekTarget =
            selectNowPlayingSession(
                sessions = sessions,
                isPlaying = { it.playing },
                hasMetadata = { it.hasMetadata },
                isPreferred = { it.id == displayed?.id },
            )
        assertEquals(bufferingWithMeta, displayed)
        assertEquals(displayed, seekTarget)
    }
}
