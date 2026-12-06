package com.mcarplay.app.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteGuidanceCodecTest {
    @Test
    fun startEmitsRouteManeuverAndLaneInOrderWithComponentIdsAndTruncation() {
        val identifyBody =
            Iap2Csm.group(
                RouteGuidanceCodec.IDENTIFY_TLV_ROUTE_GUIDANCE_DISPLAY_COMPONENT,
                Iap2Csm.u16(RouteGuidanceCodec.COMP_ID, 7),
                Iap2Csm.string(RouteGuidanceCodec.COMP_NAME, "Cluster"),
                Iap2Csm.u16(RouteGuidanceCodec.COMP_MAX_CURRENT_ROAD_NAME_LEN, 8),
                Iap2Csm.u16(RouteGuidanceCodec.COMP_MAX_MANEUVER_CAPACITY, 4),
                Iap2Csm.u16(RouteGuidanceCodec.COMP_MAX_LANE_CAPACITY, 2),
            )
        val components = RouteGuidanceCodec.parseDisplayComponents(identifyBody)
        assertEquals(1, components.size)
        assertEquals(7.toUShort(), components.single().componentId)

        val session = RouteGuidanceSession()
        session.onIdentifyComponents(components)
        session.onGuidanceUpdate(
            RouteGuidance(
                componentIds = emptyList(),
                state = RouteGuidanceStateCode.ROUTE_SET,
                currentRoadName = "长安街东延线大街",
                destinationName = "Airport",
                distanceRemaining = 12_000u,
                distanceToManeuver = 300u,
                maneuvers =
                    listOf(
                        Maneuver(
                            componentIds = emptyList(),
                            index = 0u,
                            type = ManeuverType.LEFT_TURN,
                            afterRoadName = "Ring Road",
                            linkedLaneGuidanceIndex = 0u,
                        ),
                    ),
                laneGuidance =
                    listOf(
                        LaneGuidance(
                            componentIds = emptyList(),
                            index = 0u,
                            lanes =
                                listOf(
                                    LaneGuidanceLane(
                                        index = 0u,
                                        status = LaneStatus.PREFERRED.wireValue,
                                        angles = listOf(-90, 0),
                                        angleHighlight = -90,
                                    ),
                                ),
                        ),
                    ),
            ),
        )

        val startBody = Iap2Csm.u16(RouteGuidanceCodec.START_RG_COMPONENT_IDS, 7) + Iap2Csm.string(1, "Maps")
        val frames = session.onStartUpdates(startBody).map { Iap2Csm.Parser().offer(it).single() }
        assertEquals(
            listOf(
                Iap2MessageIds.ROUTE_GUIDANCE_UPDATE,
                Iap2MessageIds.ROUTE_GUIDANCE_MANEUVER_UPDATE,
                Iap2MessageIds.ROUTE_GUIDANCE_LANE_GUIDANCE_INFORMATION,
            ),
            frames.map { it.messageId },
        )

        val rgParams = Iap2Csm.parseParams(frames[0].body).associateBy { it.id }
        assertEquals(7, rgParams[RouteGuidanceCodec.RG_COMPONENT_IDS]?.asU16())
        val roadStr = rgParams[RouteGuidanceCodec.RG_CURRENT_ROAD_NAME]?.asString()!!
        assertTrue("Truncated UTF-8 road name must fit <= 8 bytes", roadStr.encodeToByteArray().size <= 8)

        val maneuverParams = Iap2Csm.parseParams(frames[1].body).associateBy { it.id }
        assertEquals(7, maneuverParams[RouteGuidanceCodec.MANEUVER_COMPONENT_IDS]?.asU16())
        assertEquals(ManeuverType.LEFT_TURN.wireValue.toInt(), maneuverParams[RouteGuidanceCodec.MANEUVER_TYPE]?.asU8())

        val laneParams = Iap2Csm.parseParams(frames[2].body).associateBy { it.id }
        assertEquals(7, laneParams[RouteGuidanceCodec.LANE_RG_COMPONENT_IDS]?.asU16())
    }

    @Test
    fun maneuverTypeRoundaboutExits28Through46MapCorrectly() {
        for (exit in 1..19) {
            val type = ManeuverType.roundaboutExit(exit)
            assertEquals((27 + exit).toUByte(), type.wireValue)
            assertEquals(type, ManeuverType.fromWireValue((27 + exit).toUByte()))
        }
        assertEquals(ManeuverType.ENTER_ROUNDABOUT, ManeuverType.roundaboutExit(20))
    }

    @Test
    fun laneAngleHighlightSentinel1000IsEncodedAndPreserved() {
        val frameBytes =
            RouteGuidanceCodec.encodeLaneGuidanceInfo(
                LaneGuidance(
                    componentIds = listOf(1u),
                    index = 0u,
                    lanes =
                        listOf(
                            LaneGuidanceLane(
                                index = 0u,
                                status = LaneStatus.NOT_GOOD.wireValue,
                                angles = listOf(0, 90),
                                angleHighlight = LANE_ANGLE_HIGHLIGHT_NONE,
                            ),
                        ),
                ),
            )
        val frame = Iap2Csm.Parser().offer(frameBytes).single()
        val topParams = Iap2Csm.parseParams(frame.body)
        val laneGroup = topParams.first { it.id == RouteGuidanceCodec.LANE_RG_INFORMATIONS }
        val laneParams = Iap2Csm.parseParams(laneGroup.value).associateBy { it.id }
        assertEquals(LANE_ANGLE_HIGHLIGHT_NONE, laneParams[RouteGuidanceCodec.LANE_INFO_ANGLE_HIGHLIGHT]?.asS16())
    }

    @Test
    fun stopRouteGuidanceStopsUpdatesForStoppedComponents() {
        val session = RouteGuidanceSession()
        val identifyBody =
            Iap2Csm.group(
                RouteGuidanceCodec.IDENTIFY_TLV_ROUTE_GUIDANCE_DISPLAY_COMPONENT,
                Iap2Csm.u16(RouteGuidanceCodec.COMP_ID, 1),
                Iap2Csm.string(RouteGuidanceCodec.COMP_NAME, "Cluster"),
            ) +
                Iap2Csm.group(
                    RouteGuidanceCodec.IDENTIFY_TLV_ROUTE_GUIDANCE_DISPLAY_COMPONENT,
                    Iap2Csm.u16(RouteGuidanceCodec.COMP_ID, 2),
                    Iap2Csm.string(RouteGuidanceCodec.COMP_NAME, "HUD"),
                )
        session.onIdentifyComponents(RouteGuidanceCodec.parseDisplayComponents(identifyBody))
        session.onStartUpdates(
            Iap2Csm.u16(RouteGuidanceCodec.START_RG_COMPONENT_IDS, 1) +
                Iap2Csm.u16(RouteGuidanceCodec.START_RG_COMPONENT_IDS, 2),
        )
        assertEquals(listOf(1.toUShort(), 2.toUShort()), session.activeComponentIds())

        // Stop component 1 only -> updates continue only for component 2
        assertTrue(session.onStopUpdates(Iap2Csm.u16(RouteGuidanceCodec.START_RG_COMPONENT_IDS, 1)))
        val remainingFrames =
            session.onGuidanceUpdate(
                RouteGuidance(componentIds = emptyList(), state = RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "A"),
            )
        assertEquals(1, remainingFrames.size)
        val parsed = Iap2Csm.Parser().offer(remainingFrames.single()).single()
        val compIds =
            Iap2Csm
                .parseParams(parsed.body)
                .filter { it.id == RouteGuidanceCodec.RG_COMPONENT_IDS }
                .mapNotNull { it.asU16()?.toUShort() }
        assertEquals(listOf(2.toUShort()), compIds)

        // Stop remaining component 2 -> no more updates sent
        assertTrue(session.onStopUpdates(Iap2Csm.u16(RouteGuidanceCodec.START_RG_COMPONENT_IDS, 2)))
        assertTrue(session.activeComponentIds().isEmpty())
        assertTrue(
            session
                .onGuidanceUpdate(
                    RouteGuidance(componentIds = emptyList(), state = RouteGuidanceStateCode.ROUTE_SET, currentRoadName = "B"),
                ).isEmpty(),
        )
        assertFalse(session.onStopUpdates(byteArrayOf(0x00)))
    }
}
