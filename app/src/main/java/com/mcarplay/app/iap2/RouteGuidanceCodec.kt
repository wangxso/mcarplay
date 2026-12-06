package com.mcarplay.app.iap2

/**
 * CSM TLV codec for CarPlay iAP2 Route Guidance:
 * - `0x1D01` Identify TLV `0x001E` (`RouteGuidanceDisplayComponent`)
 * - `0x5200` `StartRouteGuidanceUpdates`
 * - `0x5201` `RouteGuidanceUpdate`
 * - `0x5202` `RouteGuidanceManeuverUpdate`
 * - `0x5203` `StopRouteGuidanceUpdates`
 * - `0x5204` `RouteGuidanceLaneGuidanceInformation`
 */
object RouteGuidanceCodec {
    const val IDENTIFY_TLV_ROUTE_GUIDANCE_DISPLAY_COMPONENT = 0x001E

    // Identify TLV 0x001E sub-TLVs
    const val COMP_ID = 0
    const val COMP_NAME = 1
    const val COMP_MAX_CURRENT_ROAD_NAME_LEN = 2
    const val COMP_MAX_DESTINATION_NAME_LEN = 3
    const val COMP_MAX_AFTER_MANEUVER_ROAD_NAME_LEN = 4
    const val COMP_MAX_MANEUVER_DESC_LEN = 5
    const val COMP_MAX_MANEUVER_CAPACITY = 6
    const val COMP_MAX_LANE_DESC_LEN = 7
    const val COMP_MAX_LANE_CAPACITY = 8

    // 0x5200 StartRouteGuidanceUpdates
    const val START_RG_COMPONENT_IDS = 0
    const val START_RG_SOURCE_NAME = 1
    const val START_RG_SOURCE_SUPPORTS_RG = 2
    const val START_RG_SUPPORTS_EXIT_INFO = 3

    // 0x5201 RouteGuidanceUpdate
    const val RG_COMPONENT_IDS = 0x0000
    const val RG_STATE = 0x0001
    const val RG_MANEUVER_STATE = 0x0002
    const val RG_CURRENT_ROAD_NAME = 0x0003
    const val RG_DESTINATION_NAME = 0x0004
    const val RG_ETA = 0x0005
    const val RG_TIME_REMAINING = 0x0006
    const val RG_DISTANCE_REMAINING = 0x0007
    const val RG_DISTANCE_STRING = 0x0008
    const val RG_DISTANCE_UNITS = 0x0009
    const val RG_DISTANCE_TO_MANEUVER = 0x000A
    const val RG_DISTANCE_TO_MANEUVER_STRING = 0x000B
    const val RG_DISTANCE_TO_MANEUVER_UNITS = 0x000C
    const val RG_MANEUVER_LIST = 0x000D
    const val RG_MANEUVER_COUNT = 0x000E
    const val RG_VISIBLE_IN_APP = 0x000F
    const val RG_LANE_GUIDANCE_INDEX = 0x0010
    const val RG_LANE_GUIDANCE_TOTAL = 0x0011
    const val RG_LANE_GUIDANCE_SHOWING = 0x0012
    const val RG_SOURCE_NAME = 0x0013
    const val RG_SOURCE_SUPPORTS_RG = 0x0014

    // 0x5202 RouteGuidanceManeuverUpdate
    const val MANEUVER_COMPONENT_IDS = 0x0000
    const val MANEUVER_INDEX = 0x0001
    const val MANEUVER_DESCRIPTION = 0x0002
    const val MANEUVER_TYPE = 0x0003
    const val MANEUVER_AFTER_ROAD_NAME = 0x0004
    const val MANEUVER_DISTANCE_BETWEEN = 0x0005
    const val MANEUVER_DISTANCE_STRING = 0x0006
    const val MANEUVER_DISTANCE_UNITS = 0x0007
    const val MANEUVER_DRIVING_SIDE = 0x0008
    const val MANEUVER_JUNCTION_TYPE = 0x0009
    const val MANEUVER_JUNCTION_ANGLES = 0x000A
    const val MANEUVER_EXIT_ANGLE = 0x000B
    const val MANEUVER_LINKED_LANE_GUIDANCE = 0x000C
    const val MANEUVER_EXIT_INFO = 0x000D

    // 0x5204 RouteGuidanceLaneGuidanceInformation
    const val LANE_RG_COMPONENT_IDS = 0x0000
    const val LANE_RG_INDEX = 0x0001
    const val LANE_RG_INFORMATIONS = 0x0002
    const val LANE_RG_DESCRIPTION = 0x0003

    // 0x5204 nested lane info sub-TLVs
    const val LANE_INFO_INDEX = 0x0000
    const val LANE_INFO_STATUS = 0x0001
    const val LANE_INFO_ANGLES = 0x0002
    const val LANE_INFO_ANGLE_HIGHLIGHT = 0x0003

    fun parseDisplayComponents(identifyBody: ByteArray): List<RouteGuidanceDisplayComponent> {
        val out = ArrayList<RouteGuidanceDisplayComponent>()
        for (param in Iap2Csm.parseParams(identifyBody)) {
            if (param.id != IDENTIFY_TLV_ROUTE_GUIDANCE_DISPLAY_COMPONENT) continue
            val children = Iap2Csm.parseParamsStrict(param.value) ?: continue
            val byId = children.associateBy { it.id }
            val componentId = byId[COMP_ID]?.asU16()?.toUShort() ?: continue
            val name = byId[COMP_NAME]?.asString() ?: ""
            out +=
                RouteGuidanceDisplayComponent(
                    componentId = componentId,
                    name = name,
                    maxCurrentRoadNameLength = byId[COMP_MAX_CURRENT_ROAD_NAME_LEN]?.asU16(),
                    maxDestinationNameLength = byId[COMP_MAX_DESTINATION_NAME_LEN]?.asU16(),
                    maxAfterManeuverRoadNameLength = byId[COMP_MAX_AFTER_MANEUVER_ROAD_NAME_LEN]?.asU16(),
                    maxManeuverDescriptionLength = byId[COMP_MAX_MANEUVER_DESC_LEN]?.asU16(),
                    maxManeuverCapacity = byId[COMP_MAX_MANEUVER_CAPACITY]?.asU16(),
                    maxLaneGuidanceDescriptionLength = byId[COMP_MAX_LANE_DESC_LEN]?.asU16(),
                    maxLaneGuidanceCapacity = byId[COMP_MAX_LANE_CAPACITY]?.asU16(),
                )
        }
        return out
    }

    fun parseStartRouteGuidance(body: ByteArray): RouteGuidanceSubscription? {
        val params = Iap2Csm.parseParamsStrict(body) ?: return null
        val componentIds = ArrayList<UShort>()
        var sourceName: String? = null
        var sourceSupportsRg: Boolean? = null
        var supportsExitInfo: Boolean? = null
        for (param in params) {
            when (param.id) {
                START_RG_COMPONENT_IDS -> {
                    if (param.value.isEmpty() || param.value.size % 2 != 0) return null
                    param.asU16List().forEach { componentIds += it.toUShort() }
                }

                START_RG_SOURCE_NAME -> {
                    sourceName = param.asString() ?: return null
                }

                START_RG_SOURCE_SUPPORTS_RG -> {
                    sourceSupportsRg = param.asBool() ?: return null
                }

                START_RG_SUPPORTS_EXIT_INFO -> {
                    supportsExitInfo = param.asBool() ?: return null
                }
            }
        }
        return RouteGuidanceSubscription(
            componentIds = componentIds,
            sourceName = sourceName,
            sourceSupportsRg = sourceSupportsRg,
            supportsExitInfo = supportsExitInfo,
        )
    }

    fun parseStopRouteGuidance(body: ByteArray): StopRouteGuidanceRequest? {
        val params = Iap2Csm.parseParamsStrict(body) ?: return null
        val componentIds = ArrayList<UShort>()
        for (param in params) {
            if (param.id == START_RG_COMPONENT_IDS) {
                if (param.value.isEmpty() || param.value.size % 2 != 0) return null
                param.asU16List().forEach { componentIds += it.toUShort() }
            }
        }
        return StopRouteGuidanceRequest(componentIds)
    }

    /** Truncates [value] at a valid UTF-8 codepoint boundary so its encoded byte length <= [maxBytes]. */
    fun truncateUtf8(
        value: String,
        maxBytes: Int?,
    ): String {
        val clean = value.replace("\u0000", "")
        if (maxBytes == null) return clean
        if (maxBytes <= 0) return ""
        val bytes = clean.encodeToByteArray()
        if (bytes.size <= maxBytes) return clean
        val out = StringBuilder()
        var used = 0
        var index = 0
        while (index < clean.length) {
            val cp = clean.codePointAt(index)
            val charCount = Character.charCount(cp)
            val cpBytes =
                when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
            if (used + cpBytes > maxBytes) break
            out.appendCodePoint(cp)
            used += cpBytes
            index += charCount
        }
        return out.toString()
    }

    fun encodeRouteGuidanceUpdate(
        guidance: RouteGuidance,
        componentIds: List<UShort> = guidance.componentIds,
        components: Collection<RouteGuidanceDisplayComponent> = emptyList(),
        maneuverIds: List<UShort> = guidance.maneuvers.map { it.index },
        laneGuidanceIndex: UShort? = guidance.laneGuidance.firstOrNull()?.index,
        laneGuidanceTotal: UShort? =
            guidance.laneGuidance.size
                .takeIf { it > 0 }
                ?.toUShort(),
        laneGuidanceShowing: Boolean? = guidance.laneGuidance.isNotEmpty().takeIf { it },
    ): ByteArray {
        val maxRoadLen = minLimit(components) { it.maxCurrentRoadNameLength }
        val maxDestLen = minLimit(components) { it.maxDestinationNameLength }
        val parts = ArrayList<ByteArray>(20)

        componentIds.forEach { parts += Iap2Csm.u16(RG_COMPONENT_IDS, it.toInt()) }
        parts += Iap2Csm.u8(RG_STATE, guidance.state.wireValue.toInt())
        guidance.maneuverState?.let { parts += Iap2Csm.u8(RG_MANEUVER_STATE, it.toInt()) }
        guidance.currentRoadName?.let {
            parts += Iap2Csm.safeString(RG_CURRENT_ROAD_NAME, truncateUtf8(it, maxRoadLen))
        }
        guidance.destinationName?.let {
            parts += Iap2Csm.safeString(RG_DESTINATION_NAME, truncateUtf8(it, maxDestLen))
        }
        guidance.eta?.let { parts += Iap2Csm.u64(RG_ETA, it) }
        guidance.timeRemaining?.let { parts += Iap2Csm.u64(RG_TIME_REMAINING, it) }
        guidance.distanceRemaining?.let { parts += Iap2Csm.u32(RG_DISTANCE_REMAINING, it.toLong()) }
        guidance.distanceString?.let { parts += Iap2Csm.safeString(RG_DISTANCE_STRING, it) }
        guidance.distanceUnits?.let { parts += Iap2Csm.u8(RG_DISTANCE_UNITS, it.wireValue.toInt()) }
        guidance.distanceToManeuver?.let { parts += Iap2Csm.u32(RG_DISTANCE_TO_MANEUVER, it.toLong()) }
        guidance.distanceToManeuverString?.let { parts += Iap2Csm.safeString(RG_DISTANCE_TO_MANEUVER_STRING, it) }
        guidance.distanceToManeuverUnits?.let { parts += Iap2Csm.u8(RG_DISTANCE_TO_MANEUVER_UNITS, it.wireValue.toInt()) }
        maneuverIds.forEach { parts += Iap2Csm.u16(RG_MANEUVER_LIST, it.toInt()) }
        if (maneuverIds.isNotEmpty() || guidance.state != RouteGuidanceStateCode.NO_ROUTE_SET) {
            parts += Iap2Csm.u16(RG_MANEUVER_COUNT, maneuverIds.size)
        }
        guidance.visibleInApp?.let { parts += Iap2Csm.bool(RG_VISIBLE_IN_APP, it) }
        laneGuidanceIndex?.let { parts += Iap2Csm.u16(RG_LANE_GUIDANCE_INDEX, it.toInt()) }
        laneGuidanceTotal?.let { parts += Iap2Csm.u16(RG_LANE_GUIDANCE_TOTAL, it.toInt()) }
        laneGuidanceShowing?.let { parts += Iap2Csm.bool(RG_LANE_GUIDANCE_SHOWING, it) }
        guidance.sourceName?.let { parts += Iap2Csm.safeString(RG_SOURCE_NAME, it) }
        guidance.sourceSupportsRg?.let { parts += Iap2Csm.bool(RG_SOURCE_SUPPORTS_RG, it) }

        return Iap2Csm.encode(Iap2MessageIds.ROUTE_GUIDANCE_UPDATE, joinParts(parts))
    }

    fun encodeManeuverUpdate(
        maneuver: Maneuver,
        componentIds: List<UShort> = maneuver.componentIds,
        components: Collection<RouteGuidanceDisplayComponent> = emptyList(),
        supportsExitInfo: Boolean = true,
    ): ByteArray {
        val maxDescLen = minLimit(components) { it.maxManeuverDescriptionLength }
        val maxAfterRoadLen = minLimit(components) { it.maxAfterManeuverRoadNameLength }
        val parts = ArrayList<ByteArray>(16)

        componentIds.forEach { parts += Iap2Csm.u16(MANEUVER_COMPONENT_IDS, it.toInt()) }
        parts += Iap2Csm.u16(MANEUVER_INDEX, maneuver.index.toInt())
        maneuver.description?.let {
            parts += Iap2Csm.safeString(MANEUVER_DESCRIPTION, truncateUtf8(it, maxDescLen))
        }
        parts += Iap2Csm.u8(MANEUVER_TYPE, maneuver.type.wireValue.toInt())
        maneuver.afterRoadName?.let {
            parts += Iap2Csm.safeString(MANEUVER_AFTER_ROAD_NAME, truncateUtf8(it, maxAfterRoadLen))
        }
        maneuver.distanceBetween?.let { parts += Iap2Csm.u32(MANEUVER_DISTANCE_BETWEEN, it.toLong()) }
        maneuver.distanceString?.let { parts += Iap2Csm.safeString(MANEUVER_DISTANCE_STRING, it) }
        maneuver.distanceUnits?.let { parts += Iap2Csm.u8(MANEUVER_DISTANCE_UNITS, it.wireValue.toInt()) }
        maneuver.drivingSide?.let { parts += Iap2Csm.u8(MANEUVER_DRIVING_SIDE, it.wireValue.toInt()) }
        maneuver.junctionType?.let { parts += Iap2Csm.u8(MANEUVER_JUNCTION_TYPE, it.toInt()) }
        maneuver.junctionAngles.forEach { parts += Iap2Csm.s16(MANEUVER_JUNCTION_ANGLES, it) }
        maneuver.exitAngle?.let { parts += Iap2Csm.s16(MANEUVER_EXIT_ANGLE, it) }
        maneuver.linkedLaneGuidanceIndex?.let { parts += Iap2Csm.u16(MANEUVER_LINKED_LANE_GUIDANCE, it.toInt()) }
        if (supportsExitInfo) {
            maneuver.exitInfo?.let { parts += Iap2Csm.safeString(MANEUVER_EXIT_INFO, it) }
        }

        return Iap2Csm.encode(Iap2MessageIds.ROUTE_GUIDANCE_MANEUVER_UPDATE, joinParts(parts))
    }

    fun encodeLaneGuidanceInfo(
        laneGuidance: LaneGuidance,
        componentIds: List<UShort> = laneGuidance.componentIds,
        components: Collection<RouteGuidanceDisplayComponent> = emptyList(),
    ): ByteArray {
        val maxDescLen = minLimit(components) { it.maxLaneGuidanceDescriptionLength }
        val parts = ArrayList<ByteArray>(8 + laneGuidance.lanes.size)

        componentIds.forEach { parts += Iap2Csm.u16(LANE_RG_COMPONENT_IDS, it.toInt()) }
        parts += Iap2Csm.u16(LANE_RG_INDEX, laneGuidance.index.toInt())
        for (lane in laneGuidance.lanes) {
            val laneChildren = ArrayList<ByteArray>(4 + lane.angles.size)
            laneChildren += Iap2Csm.u16(LANE_INFO_INDEX, lane.index.toInt())
            laneChildren += Iap2Csm.u8(LANE_INFO_STATUS, lane.status.toInt())
            lane.angles.forEach { angle -> laneChildren += Iap2Csm.s16(LANE_INFO_ANGLES, angle) }
            // Preserve sentinel 1000 and any explicit s16 highlight value.
            lane.angleHighlight?.let { highlight ->
                laneChildren += Iap2Csm.s16(LANE_INFO_ANGLE_HIGHLIGHT, highlight)
            }
            parts += Iap2Csm.group(LANE_RG_INFORMATIONS, laneChildren)
        }
        laneGuidance.description?.let {
            parts += Iap2Csm.safeString(LANE_RG_DESCRIPTION, truncateUtf8(it, maxDescLen))
        }

        return Iap2Csm.encode(Iap2MessageIds.ROUTE_GUIDANCE_LANE_GUIDANCE_INFORMATION, joinParts(parts))
    }

    private inline fun minLimit(
        components: Collection<RouteGuidanceDisplayComponent>,
        selector: (RouteGuidanceDisplayComponent) -> Int?,
    ): Int? = components.mapNotNull(selector).minOrNull()

    private fun joinParts(parts: List<ByteArray>): ByteArray = if (parts.isEmpty()) ByteArray(0) else parts.reduce(ByteArray::plus)
}
