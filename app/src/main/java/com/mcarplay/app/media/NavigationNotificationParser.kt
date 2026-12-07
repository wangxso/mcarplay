package com.mcarplay.app.media

import android.app.Notification
import android.service.notification.StatusBarNotification
import com.mcarplay.app.iap2.DistanceUnits
import com.mcarplay.app.iap2.Maneuver
import com.mcarplay.app.iap2.ManeuverType
import com.mcarplay.app.iap2.RouteGuidance
import com.mcarplay.app.iap2.RouteGuidanceStateCode

/**
 * Pure parser for ongoing turn-by-turn navigation notifications from popular Android map apps
 * (AMap, Baidu Map, Tencent Map, Google Maps).
 */
object NavigationNotificationParser {
    val SUPPORTED_PACKAGES =
        setOf(
            "com.autonavi.minimap",
            "com.autonavi.amapauto",
            "com.baidu.BaiduMap",
            "com.tencent.map",
            "com.google.android.apps.maps",
        )

    private val roundaboutZh = Regex("""环岛.*?第\s*([1-9]|1[0-9])\s*出口""")
    private val roundaboutEn = Regex("""roundabout.*?(\d+)(?:st|nd|rd|th)?\s*exit""", RegexOption.IGNORE_CASE)
    private val distMetersZh = Regex("""(\d+(?:\.\d+)?)\s*米""")
    private val distKmZh = Regex("""(\d+(?:\.\d+)?)\s*(?:公里|千米)""")
    private val distMetersEn = Regex("""(\d+(?:\.\d+)?)\s*m\b""", RegexOption.IGNORE_CASE)
    private val distKmEn = Regex("""(\d+(?:\.\d+)?)\s*km\b""", RegexOption.IGNORE_CASE)
    private val remainingTimeZh = Regex("""(?:剩余|约)?\s*(\d+)\s*小时\s*(\d+)\s*分|(\d+)\s*分(?:钟)?""")
    private val remainingTimeEn = Regex("""(?:(\d+)\s*hr?\s*)?(\d+)\s*min""", RegexOption.IGNORE_CASE)
    private val nextRoadZh = Regex("""(?:进入|沿|前往|上)\s*([^\s,，。;；]{2,32})""")
    private val nextRoadEn = Regex("""(?:onto|toward|on)\s+([^\n,;]{2,40})""", RegexOption.IGNORE_CASE)

    fun parse(
        packageName: String,
        title: String?,
        text: String?,
        subText: String? = null,
    ): RouteGuidance? {
        if (packageName !in SUPPORTED_PACKAGES) return null
        val combined = listOfNotNull(title, text, subText).joinToString(" ").trim()
        if (combined.isEmpty()) return null
        if (!looksLikeNavigation(combined)) return null

        val maneuverType = parseManeuverType(combined)
        val (distMeters, distText, distUnits) = parseDistance(title ?: combined)
        val (remDistMeters, remDistText, remDistUnits) = parseRemainingDistance(text ?: subText)
        val remTimeSec = parseRemainingTimeSeconds(text ?: subText)
        val afterRoad = parseNextRoad(combined)

        val maneuver =
            Maneuver(
                componentIds = emptyList(),
                index = 0u,
                type = maneuverType,
                description = title?.trim()?.takeIf { it.isNotEmpty() },
                afterRoadName = afterRoad,
                distanceBetween = distMeters,
                distanceString = distText,
                distanceUnits = distUnits,
            )

        return RouteGuidance(
            componentIds = emptyList(),
            state =
                if (maneuverType == ManeuverType.ARRIVE_AT_DESTINATION) {
                    RouteGuidanceStateCode.ARRIVED
                } else {
                    RouteGuidanceStateCode.ROUTE_SET
                },
            timeRemaining = remTimeSec,
            distanceRemaining = remDistMeters,
            distanceString = remDistText,
            distanceUnits = remDistUnits,
            distanceToManeuver = distMeters,
            distanceToManeuverString = distText,
            distanceToManeuverUnits = distUnits,
            maneuvers = listOf(maneuver),
            visibleInApp = true,
            sourceName = sourceNameFor(packageName),
            sourceSupportsRg = true,
        )
    }

    internal fun parseManeuverType(text: String): ManeuverType {
        roundaboutZh.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { exit ->
            return ManeuverType.roundaboutExit(exit)
        }
        roundaboutEn.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { exit ->
            return ManeuverType.roundaboutExit(exit)
        }
        val lower = text.lowercase()
        return when {
            "到达目的地" in text || "已到达" in text || "arrive" in lower -> ManeuverType.ARRIVE_AT_DESTINATION
            "调头" in text || "掉头" in text || "u-turn" in lower || "u turn" in lower -> ManeuverType.U_TURN
            "左后方" in text || "sharp left" in lower -> ManeuverType.SHARP_LEFT_TURN
            "右后方" in text || "sharp right" in lower -> ManeuverType.SHARP_RIGHT_TURN
            "左前方" in text || "向左前方" in text || "slight left" in lower -> ManeuverType.SLIGHT_LEFT_TURN
            "右前方" in text || "向右前方" in text || "slight right" in lower -> ManeuverType.SLIGHT_RIGHT_TURN
            "靠左" in text || "keep left" in lower -> ManeuverType.KEEP_LEFT
            "靠右" in text || "keep right" in lower -> ManeuverType.KEEP_RIGHT
            "左转" in text || "turn left" in lower -> ManeuverType.LEFT_TURN
            "右转" in text || "turn right" in lower -> ManeuverType.RIGHT_TURN
            "进入环岛" in text || "enter roundabout" in lower -> ManeuverType.ENTER_ROUNDABOUT
            "驶出环岛" in text || "exit roundabout" in lower -> ManeuverType.EXIT_ROUNDABOUT
            "匝道" in text || "ramp" in lower -> ManeuverType.OFF_RAMP
            "直行" in text || "straight" in lower || "continue" in lower -> ManeuverType.STRAIGHT_AHEAD
            else -> ManeuverType.STRAIGHT_AHEAD
        }
    }

    private fun looksLikeNavigation(text: String): Boolean {
        val keywords =
            listOf(
                "左转",
                "右转",
                "直行",
                "掉头",
                "调头",
                "环岛",
                "靠左",
                "靠右",
                "左前方",
                "右前方",
                "到达目的地",
                "剩余",
                "米",
                "公里",
                "turn",
                "straight",
                "roundabout",
                "keep left",
                "keep right",
                "exit",
                "arrive",
                "min",
                "km",
            )
        val lower = text.lowercase()
        return keywords.any { it in lower }
    }

    private fun parseDistance(text: String): Triple<UInt?, String?, DistanceUnits?> {
        distKmZh.find(text)?.let { match ->
            val km = match.groupValues[1].toDoubleOrNull() ?: return@let
            val meters = (km * 1000.0).toInt().coerceAtLeast(0)
            return Triple(meters.toUInt(), match.groupValues[1], DistanceUnits.KM)
        }
        distMetersZh.find(text)?.let { match ->
            val m =
                match.groupValues[1]
                    .toDoubleOrNull()
                    ?.toInt()
                    ?.coerceAtLeast(0) ?: return@let
            return Triple(m.toUInt(), m.toString(), DistanceUnits.METERS)
        }
        distKmEn.find(text)?.let { match ->
            val km = match.groupValues[1].toDoubleOrNull() ?: return@let
            val meters = (km * 1000.0).toInt().coerceAtLeast(0)
            return Triple(meters.toUInt(), match.groupValues[1], DistanceUnits.KM)
        }
        distMetersEn.find(text)?.let { match ->
            val m =
                match.groupValues[1]
                    .toDoubleOrNull()
                    ?.toInt()
                    ?.coerceAtLeast(0) ?: return@let
            return Triple(m.toUInt(), m.toString(), DistanceUnits.METERS)
        }
        return Triple(null, null, null)
    }

    private fun parseRemainingDistance(text: String?): Triple<UInt?, String?, DistanceUnits?> {
        if (text.isNullOrBlank()) return Triple(null, null, null)
        return parseDistance(text)
    }

    private fun parseRemainingTimeSeconds(text: String?): ULong? {
        if (text.isNullOrBlank()) return null
        remainingTimeZh.find(text)?.let { match ->
            val hours = match.groupValues[1].toLongOrNull()
            val mins = match.groupValues[2].toLongOrNull() ?: match.groupValues[3].toLongOrNull()
            if (hours != null && mins != null) return ((hours * 60L + mins) * 60L).toULong()
            if (mins != null) return (mins * 60L).toULong()
        }
        remainingTimeEn.find(text)?.let { match ->
            val hours = match.groupValues[1].toLongOrNull() ?: 0L
            val mins = match.groupValues[2].toLongOrNull() ?: return@let
            return ((hours * 60L + mins) * 60L).toULong()
        }
        return null
    }

    private fun parseNextRoad(text: String): String? =
        nextRoadZh
            .find(text)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?: nextRoadEn
                .find(text)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()

    private fun sourceNameFor(packageName: String): String =
        when (packageName) {
            "com.autonavi.minimap", "com.autonavi.amapauto" -> "AMap"
            "com.baidu.BaiduMap" -> "BaiduMap"
            "com.tencent.map" -> "TencentMap"
            "com.google.android.apps.maps" -> "GoogleMaps"
            else -> "Navigation"
        }
}

/** Tracks active map navigation notifications via the existing [MediaListenerService] notification access. */
object NavigationNotificationObserver {
    private val lock = Any()
    private val activeKeys = LinkedHashMap<String, RouteGuidance>()

    fun onListenerConnected(notifications: Array<StatusBarNotification>?) {
        synchronized(lock) {
            activeKeys.clear()
            notifications.orEmpty().forEach { sbn ->
                parseNotification(sbn)?.let { guidance -> activeKeys[sbn.key] = guidance }
            }
            NavigationGuidanceState.publish(NavigationGuidanceState.Source.NOTIFICATION, activeKeys.values.lastOrNull())
        }
    }

    fun onListenerDisconnected() {
        synchronized(lock) {
            activeKeys.clear()
        }
        NavigationGuidanceState.clearSource(NavigationGuidanceState.Source.NOTIFICATION)
    }

    fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName !in NavigationNotificationParser.SUPPORTED_PACKAGES) return
        handleParsedNotification(sbn.key, parseNotification(sbn))
    }

    internal fun handleParsedNotification(
        key: String,
        guidance: RouteGuidance?,
    ) {
        if (guidance != null) {
            synchronized(lock) {
                activeKeys[key] = guidance
            }
            NavigationGuidanceState.publish(NavigationGuidanceState.Source.NOTIFICATION, guidance)
            return
        }
        val latest: RouteGuidance?
        val removed: Boolean
        synchronized(lock) {
            removed = activeKeys.remove(key) != null
            latest = activeKeys.values.lastOrNull()
        }
        if (removed) {
            NavigationGuidanceState.publish(NavigationGuidanceState.Source.NOTIFICATION, latest)
        }
    }

    fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val latest: RouteGuidance?
        val removed: Boolean
        synchronized(lock) {
            removed = activeKeys.remove(sbn.key) != null
            latest = activeKeys.values.lastOrNull()
        }
        if (removed) {
            NavigationGuidanceState.publish(NavigationGuidanceState.Source.NOTIFICATION, latest)
        }
    }

    private fun parseNotification(sbn: StatusBarNotification): RouteGuidance? {
        val extras = sbn.notification?.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        return NavigationNotificationParser.parse(sbn.packageName, title, text, subText)
    }
}
