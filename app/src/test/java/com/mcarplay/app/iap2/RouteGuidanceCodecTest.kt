package com.mcarplay.app.iap2

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteGuidanceCodecTest {
    @Test
    fun malformedOptionalRouteGuidanceFieldsDoNotRejectComponentSubscription() {
        val body =
            Iap2Csm.u16(RouteGuidanceCodec.START_RG_COMPONENT_IDS, 7) +
                Iap2Csm.param(RouteGuidanceCodec.START_RG_SOURCE_NAME, byteArrayOf(0x4D)) +
                Iap2Csm.param(RouteGuidanceCodec.START_RG_SOURCE_SUPPORTS_RG, byteArrayOf(0x02)) +
                Iap2Csm.param(RouteGuidanceCodec.START_RG_SUPPORTS_EXIT_INFO, byteArrayOf(0x00, 0x01))
        val subscription = RouteGuidanceCodec.parseStartRouteGuidance(body)
        assertNotNull(subscription)
        assertEquals(listOf(7.toUShort()), subscription!!.componentIds)
        assertNull(subscription.sourceName)
        assertNull(subscription.sourceSupportsRg)
        assertNull(subscription.supportsExitInfo)
    }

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

    @Test
    fun refreshReemitsUnchangedSnapshotOnlyWhileSubscribedWithActiveGuidance() {
        val session = RouteGuidanceSession()
        val identifyBody =
            Iap2Csm.group(
                RouteGuidanceCodec.IDENTIFY_TLV_ROUTE_GUIDANCE_DISPLAY_COMPONENT,
                Iap2Csm.u16(RouteGuidanceCodec.COMP_ID, 1),
                Iap2Csm.string(RouteGuidanceCodec.COMP_NAME, "Cluster"),
            )
        session.onIdentifyComponents(RouteGuidanceCodec.parseDisplayComponents(identifyBody))
        assertTrue("unsubscribed session must not refresh", session.onGuidanceRefresh().isEmpty())

        session.onStartUpdates(Iap2Csm.u16(RouteGuidanceCodec.START_RG_COMPONENT_IDS, 1))
        assertTrue("idle NO_ROUTE_SET must not be refreshed", session.onGuidanceRefresh().isEmpty())

        val guidance =
            RouteGuidance(
                componentIds = emptyList(),
                state = RouteGuidanceStateCode.ROUTE_SET,
                distanceToManeuver = 120u,
                distanceToManeuverUnits = DistanceUnits.METERS,
                maneuvers = listOf(Maneuver(emptyList(), 1u, ManeuverType.LEFT_TURN)),
            )
        val emitted = session.onGuidanceUpdate(guidance)
        assertEquals(
            listOf(Iap2MessageIds.ROUTE_GUIDANCE_UPDATE, Iap2MessageIds.ROUTE_GUIDANCE_MANEUVER_UPDATE),
            emitted.map {
                Iap2Csm
                    .Parser()
                    .offer(it)
                    .single()
                    .messageId
            },
        )

        val refreshed = session.onGuidanceRefresh()
        assertEquals(
            listOf(Iap2MessageIds.ROUTE_GUIDANCE_UPDATE, Iap2MessageIds.ROUTE_GUIDANCE_MANEUVER_UPDATE),
            refreshed.map {
                Iap2Csm
                    .Parser()
                    .offer(it)
                    .single()
                    .messageId
            },
        )
        assertArrayEquals(emitted[0], refreshed[0])
        assertArrayEquals(emitted[1], refreshed[1])

        session.onGuidanceUpdate(null)
        assertTrue("cleared guidance stops refreshing", session.onGuidanceRefresh().isEmpty())

        session.onGuidanceUpdate(guidance)
        assertTrue(session.onStopUpdates(Iap2Csm.u16(RouteGuidanceCodec.START_RG_COMPONENT_IDS, 1)))
        assertTrue("stopped component must not refresh", session.onGuidanceRefresh().isEmpty())
    }

    @Test
    fun disappearingLaneGuidanceExplicitlyClearsLaneTotalAndShowing() {
        val session = RouteGuidanceSession()
        session.onStartUpdates(Iap2Csm.u16(RouteGuidanceCodec.START_RG_COMPONENT_IDS, 1))

        val withLanes =
            RouteGuidance(
                componentIds = listOf(1u),
                state = RouteGuidanceStateCode.ROUTE_SET,
                currentRoadName = "Main St",
                laneGuidance =
                    listOf(
                        LaneGuidance(
                            componentIds = listOf(1u),
                            index = 0u,
                            lanes =
                                listOf(
                                    LaneGuidanceLane(
                                        index = 0u,
                                        status = LaneStatus.PREFERRED.wireValue,
                                        angles = listOf(0),
                                        angleHighlight = 0,
                                    ),
                                ),
                        ),
                    ),
            )
        val firstFrames = session.onGuidanceUpdate(withLanes).map { Iap2Csm.Parser().offer(it).single() }
        assertTrue(firstFrames.any { it.messageId == Iap2MessageIds.ROUTE_GUIDANCE_LANE_GUIDANCE_INFORMATION })
        val firstRg =
            Iap2Csm
                .parseParams(
                    firstFrames.first { it.messageId == Iap2MessageIds.ROUTE_GUIDANCE_UPDATE }.body,
                ).associateBy { it.id }
        assertEquals(1, firstRg[RouteGuidanceCodec.RG_LANE_GUIDANCE_TOTAL]?.asU16())
        assertEquals(true, firstRg[RouteGuidanceCodec.RG_LANE_GUIDANCE_SHOWING]?.asBool())

        // Subsequent update has no lanes -> 0x5201 must explicitly send total=0 and showing=false
        val withoutLanes = withLanes.copy(currentRoadName = "2nd Ave", laneGuidance = emptyList())
        val clearedFrames = session.onGuidanceUpdate(withoutLanes).map { Iap2Csm.Parser().offer(it).single() }
        assertFalse(clearedFrames.any { it.messageId == Iap2MessageIds.ROUTE_GUIDANCE_LANE_GUIDANCE_INFORMATION })
        val clearedRg =
            Iap2Csm
                .parseParams(clearedFrames.first { it.messageId == Iap2MessageIds.ROUTE_GUIDANCE_UPDATE }.body)
                .associateBy { it.id }
        assertEquals(0, clearedRg[RouteGuidanceCodec.RG_LANE_GUIDANCE_TOTAL]?.asU16())
        assertEquals(false, clearedRg[RouteGuidanceCodec.RG_LANE_GUIDANCE_SHOWING]?.asBool())

        // Repeating identical empty-lane update is deduplicated cleanly
        assertTrue(session.onGuidanceUpdate(withoutLanes).isEmpty())
    }
}
