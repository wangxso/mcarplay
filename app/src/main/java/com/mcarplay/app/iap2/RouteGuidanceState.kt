package com.mcarplay.app.iap2

/** Head unit navigation display component declared via `0x1D01` Identify TLV `0x001E`. */
data class RouteGuidanceDisplayComponent(
    val componentId: UShort,
    val name: String,
    val maxCurrentRoadNameLength: Int? = null,
    val maxDestinationNameLength: Int? = null,
    val maxAfterManeuverRoadNameLength: Int? = null,
    val maxManeuverDescriptionLength: Int? = null,
    val maxManeuverCapacity: Int? = null,
    val maxLaneGuidanceDescriptionLength: Int? = null,
    val maxLaneGuidanceCapacity: Int? = null,
)

enum class RouteGuidanceStateCode(
    val wireValue: UByte,
) {
    NO_ROUTE_SET(0u),
    ROUTE_SET(1u),
    ARRIVED(2u),
    LOADING(3u),
    LOCATING(4u),
    REROUTING(5u),
    PROCEED_TO_ROUTE(6u),
}

enum class DistanceUnits(
    val wireValue: UByte,
) {
    KM(0u),
    MILES(1u),
    METERS(2u),
    YARDS(3u),
    FEET(4u),
}

enum class DrivingSide(
    val wireValue: UByte,
) {
    RIGHT(0u),
    LEFT(1u),
}

enum class LaneStatus(
    val wireValue: UByte,
) {
    NOT_GOOD(0u),
    GOOD(1u),
    PREFERRED(2u),
}

enum class ManeuverType(
    val wireValue: UByte,
) {
    NO_TURN(0u),
    LEFT_TURN(1u),
    RIGHT_TURN(2u),
    STRAIGHT_AHEAD(3u),
    U_TURN(4u),
    FOLLOW_ROAD(5u),
    ENTER_ROUNDABOUT(6u),
    EXIT_ROUNDABOUT(7u),
    OFF_RAMP(8u),
    ON_RAMP(9u),
    ARRIVE_END_OF_NAVIGATION(10u),
    START_ROUTE(11u),
    ARRIVE_AT_DESTINATION(12u),
    KEEP_LEFT(13u),
    KEEP_RIGHT(14u),
    ENTER_FERRY(15u),
    EXIT_FERRY(16u),
    CHANGE_FERRY(17u),
    START_ROUTE_WITH_U_TURN(18u),
    U_TURN_AT_ROUNDABOUT(19u),
    LEFT_TURN_AT_END(20u),
    RIGHT_TURN_AT_END(21u),
    HIGHWAY_OFF_RAMP_LEFT(22u),
    HIGHWAY_OFF_RAMP_RIGHT(23u),
    ARRIVE_DESTINATION_LEFT(24u),
    ARRIVE_DESTINATION_RIGHT(25u),
    U_TURN_WHEN_POSSIBLE(26u),
    ARRIVE_END_OF_DIRECTIONS(27u),
    ROUNDABOUT_EXIT_1(28u),
    ROUNDABOUT_EXIT_2(29u),
    ROUNDABOUT_EXIT_3(30u),
    ROUNDABOUT_EXIT_4(31u),
    ROUNDABOUT_EXIT_5(32u),
    ROUNDABOUT_EXIT_6(33u),
    ROUNDABOUT_EXIT_7(34u),
    ROUNDABOUT_EXIT_8(35u),
    ROUNDABOUT_EXIT_9(36u),
    ROUNDABOUT_EXIT_10(37u),
    ROUNDABOUT_EXIT_11(38u),
    ROUNDABOUT_EXIT_12(39u),
    ROUNDABOUT_EXIT_13(40u),
    ROUNDABOUT_EXIT_14(41u),
    ROUNDABOUT_EXIT_15(42u),
    ROUNDABOUT_EXIT_16(43u),
    ROUNDABOUT_EXIT_17(44u),
    ROUNDABOUT_EXIT_18(45u),
    ROUNDABOUT_EXIT_19(46u),
    SHARP_LEFT_TURN(47u),
    SHARP_RIGHT_TURN(48u),
    SLIGHT_LEFT_TURN(49u),
    SLIGHT_RIGHT_TURN(50u),
    CHANGE_HIGHWAY(51u),
    CHANGE_HIGHWAY_LEFT(52u),
    CHANGE_HIGHWAY_RIGHT(53u),
    NOT_SET(255u),
    ;

    companion object {
        fun roundaboutExit(exitNumber: Int): ManeuverType =
            if (exitNumber in 1..19) {
                fromWireValue((27 + exitNumber).toUByte()) ?: ENTER_ROUNDABOUT
            } else {
                ENTER_ROUNDABOUT
            }

        fun fromWireValue(value: UByte): ManeuverType? = entries.firstOrNull { it.wireValue == value }
    }
}

const val LANE_ANGLE_HIGHLIGHT_NONE: Short = 1000

data class LaneGuidanceLane(
    val index: UShort,
    val status: UByte,
    val angles: List<Short>,
    val angleHighlight: Short? = null,
)

data class LaneGuidance(
    val componentIds: List<UShort>,
    val index: UShort,
    val lanes: List<LaneGuidanceLane>,
    val description: String? = null,
)

data class Maneuver(
    val componentIds: List<UShort>,
    val index: UShort,
    val type: ManeuverType,
    val description: String? = null,
    val afterRoadName: String? = null,
    val distanceBetween: UInt? = null,
    val distanceString: String? = null,
    val distanceUnits: DistanceUnits? = null,
    val drivingSide: DrivingSide? = null,
    val junctionType: UByte? = null,
    val junctionAngles: List<Short> = emptyList(),
    val exitAngle: Short? = null,
    val linkedLaneGuidanceIndex: UShort? = null,
    val exitInfo: String? = null,
)

data class RouteGuidance(
    val componentIds: List<UShort>,
    val state: RouteGuidanceStateCode,
    val maneuverState: UByte? = null,
    val currentRoadName: String? = null,
    val destinationName: String? = null,
    val eta: ULong? = null,
    val timeRemaining: ULong? = null,
    val distanceRemaining: UInt? = null,
    val distanceString: String? = null,
    val distanceUnits: DistanceUnits? = null,
    val distanceToManeuver: UInt? = null,
    val distanceToManeuverString: String? = null,
    val distanceToManeuverUnits: DistanceUnits? = null,
    val maneuvers: List<Maneuver> = emptyList(),
    val laneGuidance: List<LaneGuidance> = emptyList(),
    val visibleInApp: Boolean? = null,
    val sourceName: String? = null,
    val sourceSupportsRg: Boolean? = null,
)

data class RouteGuidanceSubscription(
    val componentIds: List<UShort>,
    val sourceName: String? = null,
    val sourceSupportsRg: Boolean? = null,
    val supportsExitInfo: Boolean? = null,
)

data class StopRouteGuidanceRequest(
    val componentIds: List<UShort>,
)
