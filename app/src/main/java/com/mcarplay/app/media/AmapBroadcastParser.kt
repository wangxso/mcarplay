package com.mcarplay.app.media

import android.content.Intent
import com.mcarplay.app.iap2.DistanceUnits
import com.mcarplay.app.iap2.LaneGuidance
import com.mcarplay.app.iap2.LaneGuidanceLane
import com.mcarplay.app.iap2.LaneStatus
import com.mcarplay.app.iap2.Maneuver
import com.mcarplay.app.iap2.ManeuverType
import com.mcarplay.app.iap2.RouteGuidance
import com.mcarplay.app.iap2.RouteGuidanceStateCode

/**
 * Pure parser for AMap Auto standard broadcast (`AUTONAVI_STANDARD_BROADCAST_SEND`).
 *
 * Kept independent of Android `Bundle`/`Intent` lookups in [parse] so all mapping logic runs on JVM tests.
 */
object AmapBroadcastParser {
    const val ACTION_SEND = "AUTONAVI_STANDARD_BROADCAST_SEND"
    const val KEY_TYPE = "KEY_TYPE"
    const val TYPE_GUIDE_INFO = 10001
    const val TYPE_STATE_CHANGE = 10019

    const val EXTRA_STATE = "EXTRA_STATE"
    const val EXTRA_ICON = "ICON"
    const val EXTRA_ROUNDABOUT_NUM = "ROUNG_ABOUT_NUM"
    const val EXTRA_SEG_REMAIN_DIS = "SEG_REMAIN_DIS"
    const val EXTRA_ROUTE_REMAIN_DIS = "ROUTE_REMAIN_DIS"
    const val EXTRA_ROUTE_REMAIN_TIME = "ROUTE_REMAIN_TIME"
    const val EXTRA_CUR_ROAD_NAME = "CUR_ROAD_NAME"
    const val EXTRA_NEXT_ROAD_NAME = "NEXT_ROAD_NAME"
    const val EXTRA_DEST_NAME = "DEST_NAME"
    const val EXTRA_SAP_DEST_NAME = "SAP_DEST_NAME"
    const val EXTRA_DRIVE_WAY = "DRIVE_WAY"

    private const val STATE_ARRIVED = 2
    private const val STATE_EXIT_NAVI = 9
    private const val STATE_STOP_SIMULATION = 12
    private const val STATE_NAVI_STOPPED = 39

    sealed class ParseResult {
        data class Update(
            val guidance: RouteGuidance,
        ) : ParseResult()

        data object Clear : ParseResult()
    }

    fun parseIntent(intent: Intent?): ParseResult? {
        if (intent == null || intent.action != ACTION_SEND) return null
        val extras = intent.extras ?: return null
        val map = LinkedHashMap<String, Any?>()
        @Suppress("DEPRECATION")
        for (key in extras.keySet()) {
            map[key] = extras.get(key)
        }
        return parse(map)
    }

    fun parse(extras: Map<String, Any?>): ParseResult? {
        val keyType = asInt(extras[KEY_TYPE]) ?: return null
        return when (keyType) {
            TYPE_GUIDE_INFO -> parseGuideInfo(extras)?.let { ParseResult.Update(it) }
            TYPE_STATE_CHANGE -> parseStateChange(extras)
            else -> null
        }
    }

    private fun parseStateChange(extras: Map<String, Any?>): ParseResult? =
        when (asInt(extras[EXTRA_STATE])) {
            STATE_EXIT_NAVI, STATE_STOP_SIMULATION, STATE_NAVI_STOPPED -> ParseResult.Clear
            STATE_ARRIVED ->
                ParseResult.Update(
                    RouteGuidance(
                        componentIds = emptyList(),
                        state = RouteGuidanceStateCode.ARRIVED,
                        sourceName = "AMap",
                        sourceSupportsRg = true,
                    ),
                )

            else -> null
        }

    private fun parseGuideInfo(extras: Map<String, Any?>): RouteGuidance? {
        val icon = asInt(extras[EXTRA_ICON]) ?: return null
        val roundAboutNum = asInt(extras[EXTRA_ROUNDABOUT_NUM]) ?: 0
        val maneuverType = mapAmapIcon(icon, roundAboutNum)
        val segRemainDis = asInt(extras[EXTRA_SEG_REMAIN_DIS])?.coerceAtLeast(0)
        val routeRemainDis = asInt(extras[EXTRA_ROUTE_REMAIN_DIS])?.coerceAtLeast(0)
        val routeRemainTimeSec = asInt(extras[EXTRA_ROUTE_REMAIN_TIME])?.coerceAtLeast(0)
        val curRoad = asString(extras[EXTRA_CUR_ROAD_NAME])
        val nextRoad = asString(extras[EXTRA_NEXT_ROAD_NAME])
        val destName = asString(extras[EXTRA_DEST_NAME]) ?: asString(extras[EXTRA_SAP_DEST_NAME])

        val (routeDistValue, routeDistString, routeDistUnits) = formatDistance(routeRemainDis)
        val (segDistValue, segDistString, segDistUnits) = formatDistance(segRemainDis)
        val lanes = parseDriveWay(extras[EXTRA_DRIVE_WAY])
        val laneGuidance =
            if (lanes.isNotEmpty()) {
                listOf(
                    LaneGuidance(
                        componentIds = emptyList(),
                        index = 0u,
                        lanes = lanes,
                    ),
                )
            } else {
                emptyList()
            }

        val maneuver =
            Maneuver(
                componentIds = emptyList(),
                index = 0u,
                type = maneuverType,
                afterRoadName = nextRoad,
                distanceBetween = segDistValue,
                distanceString = segDistString,
                distanceUnits = segDistUnits,
                linkedLaneGuidanceIndex = if (laneGuidance.isNotEmpty()) 0u else null,
            )

        return RouteGuidance(
            componentIds = emptyList(),
            state = RouteGuidanceStateCode.ROUTE_SET,
            currentRoadName = curRoad,
            destinationName = destName,
            timeRemaining = routeRemainTimeSec?.toULong(),
            distanceRemaining = routeDistValue,
            distanceString = routeDistString,
            distanceUnits = routeDistUnits,
            distanceToManeuver = segDistValue,
            distanceToManeuverString = segDistString,
            distanceToManeuverUnits = segDistUnits,
            maneuvers = listOf(maneuver),
            laneGuidance = laneGuidance,
            visibleInApp = true,
            sourceName = "AMap",
            sourceSupportsRg = true,
        )
    }

    internal fun mapAmapIcon(
        icon: Int,
        roundAboutNum: Int = 0,
    ): ManeuverType =
        when (icon) {
            2 -> ManeuverType.LEFT_TURN
            3 -> ManeuverType.RIGHT_TURN
            4 -> ManeuverType.SLIGHT_LEFT_TURN
            5 -> ManeuverType.SLIGHT_RIGHT_TURN
            6 -> ManeuverType.SHARP_LEFT_TURN
            7 -> ManeuverType.SHARP_RIGHT_TURN
            8, 19 -> ManeuverType.U_TURN
            9, 20 -> ManeuverType.STRAIGHT_AHEAD
            10 -> ManeuverType.FOLLOW_ROAD
            11, 17 ->
                if (roundAboutNum in 1..19) {
                    ManeuverType.roundaboutExit(roundAboutNum)
                } else {
                    ManeuverType.ENTER_ROUNDABOUT
                }
            12, 18 -> ManeuverType.EXIT_ROUNDABOUT
            13 -> ManeuverType.KEEP_LEFT
            14 -> ManeuverType.KEEP_RIGHT
            15 -> ManeuverType.ARRIVE_AT_DESTINATION
            16 -> ManeuverType.ON_RAMP
            else -> ManeuverType.STRAIGHT_AHEAD
        }

    internal fun formatDistance(meters: Int?): Triple<UInt?, String?, DistanceUnits?> {
        if (meters == null || meters < 0) return Triple(null, null, null)
        return if (meters < 1_000) {
            Triple(meters.toUInt(), meters.toString(), DistanceUnits.METERS)
        } else {
            val km = meters / 1000.0
            val text = if (km >= 10.0) String.format(java.util.Locale.US, "%.0f", km) else String.format(java.util.Locale.US, "%.1f", km)
            Triple(meters.toUInt(), text, DistanceUnits.KM)
        }
    }

    /** Optional lane hint parser if `DRIVE_WAY` contains comma-separated lane action integers. */
    private fun parseDriveWay(raw: Any?): List<LaneGuidanceLane> {
        val text = asString(raw) ?: return emptyList()
        val tokens = text.split(',', ';', '|').mapNotNull { it.trim().toIntOrNull() }
        if (tokens.isEmpty()) return emptyList()
        return tokens.mapIndexed { idx, code ->
            val preferred = code > 0
            val angle: Short =
                when (code) {
                    1, 2 -> -90
                    3, 4 -> 90
                    5 -> -45
                    6 -> 45
                    else -> 0
                }
            LaneGuidanceLane(
                index = idx.toUShort(),
                status = if (preferred) LaneStatus.PREFERRED.wireValue else LaneStatus.NOT_GOOD.wireValue,
                angles = listOf(angle),
                angleHighlight = if (preferred) angle else null,
            )
        }
    }

    private fun asInt(value: Any?): Int? =
        when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }

    private fun asString(value: Any?): String? = (value as? String)?.trim()?.takeIf { it.isNotEmpty() }
}
