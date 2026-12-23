package com.mcarplay.app.iap2

/**
 * Coordinates CarPlay Route Guidance display components (`0x1D01` TLV `0x001E`),
 * subscriptions (`0x5200` / `0x5203`), and ordered emission of `0x5201` -> `0x5202` -> `0x5204`.
 */
class RouteGuidanceSession {
    private val registeredComponents = LinkedHashMap<UShort, RouteGuidanceDisplayComponent>()
    private val activeComponentIds = LinkedHashSet<UShort>()

    private var supportsExitInfo: Boolean = true
    private var currentGuidance: RouteGuidance? = null

    private var lastSentRouteFrame: ByteArray? = null
    private var lastSentManeuvers = LinkedHashMap<UShort, ByteArray>()
    private var lastSentLanes = LinkedHashMap<UShort, ByteArray>()
    private var hadVisibleLanes: Boolean = false

    fun registeredComponents(): List<RouteGuidanceDisplayComponent> = registeredComponents.values.toList()

    fun activeComponentIds(): List<UShort> = activeComponentIds.toList()

    fun onIdentifyComponents(components: List<RouteGuidanceDisplayComponent>) {
        registeredComponents.clear()
        components.forEach { registeredComponents[it.componentId] = it }
    }

    fun onStartUpdates(body: ByteArray): List<ByteArray> {
        val sub = RouteGuidanceCodec.parseStartRouteGuidance(body) ?: return emptyList()
        val resolvedIds = resolveTargetComponents(sub.componentIds)
        if (resolvedIds.isEmpty()) return emptyList()

        activeComponentIds.addAll(resolvedIds)
        sub.supportsExitInfo?.let { supportsExitInfo = it }
        resetSentCache()
        return emitSnapshotForTargets(activeComponentIds.toList(), fullSnapshot = true)
    }

    fun onStopUpdates(body: ByteArray): Boolean {
        val stop = RouteGuidanceCodec.parseStopRouteGuidance(body) ?: return false
        if (stop.componentIds.isEmpty()) {
            activeComponentIds.clear()
        } else {
            activeComponentIds.removeAll(stop.componentIds.toSet())
        }
        resetSentCache()
        return true
    }

    fun onGuidanceUpdate(guidance: RouteGuidance?): List<ByteArray> {
        currentGuidance = guidance
        if (activeComponentIds.isEmpty()) return emptyList()
        return emitSnapshotForTargets(activeComponentIds.toList(), fullSnapshot = false)
    }

    /**
     * Re-emits the current guidance snapshot even when nothing changed.
     *
     * CarWith only sends a new cue when the maneuver or distance changes; receivers that expire
     * stale route guidance need an unchanged repeat. No idle NO_ROUTE_SET heartbeat is sent.
     */
    fun onGuidanceRefresh(): List<ByteArray> {
        if (activeComponentIds.isEmpty() || currentGuidance == null) return emptyList()
        return emitSnapshotForTargets(activeComponentIds.toList(), fullSnapshot = true)
    }

    private fun resolveTargetComponents(requested: List<UShort>): List<UShort> {
        if (registeredComponents.isEmpty()) return requested
        if (requested.isEmpty()) return registeredComponents.keys.toList()
        return requested.filter { it in registeredComponents }
    }

    private fun emitSnapshotForTargets(
        targetIds: List<UShort>,
        fullSnapshot: Boolean,
    ): List<ByteArray> {
        val components = targetIds.mapNotNull { registeredComponents[it] }
        val guidance =
            currentGuidance ?: RouteGuidance(
                componentIds = targetIds,
                state = RouteGuidanceStateCode.NO_ROUTE_SET,
            )

        val maxManeuverCap = components.mapNotNull { it.maxManeuverCapacity }.minOrNull()
        val maxLaneCap = components.mapNotNull { it.maxLaneGuidanceCapacity }.minOrNull()

        val maneuvers =
            if (maxManeuverCap != null) {
                guidance.maneuvers.take(maxManeuverCap.coerceAtLeast(0))
            } else {
                guidance.maneuvers
            }
        val lanes =
            if (maxLaneCap != null) {
                guidance.laneGuidance.take(maxLaneCap.coerceAtLeast(0))
            } else {
                guidance.laneGuidance
            }

        if (lanes.isNotEmpty()) hadVisibleLanes = true
        val emitLaneState = lanes.isNotEmpty() || hadVisibleLanes

        val out = ArrayList<ByteArray>(1 + maneuvers.size + lanes.size)

        val routeFrame =
            RouteGuidanceCodec.encodeRouteGuidanceUpdate(
                guidance = guidance,
                componentIds = targetIds,
                components = components,
                maneuverIds = maneuvers.map { it.index },
                laneGuidanceIndex = lanes.firstOrNull()?.index,
                laneGuidanceTotal = if (emitLaneState) lanes.size.toUShort() else null,
                laneGuidanceShowing = if (emitLaneState) lanes.isNotEmpty() else null,
            )
        if (fullSnapshot || lastSentRouteFrame == null || !lastSentRouteFrame!!.contentEquals(routeFrame)) {
            out += routeFrame
            lastSentRouteFrame = routeFrame
        }

        val nextManeuvers = LinkedHashMap<UShort, ByteArray>(maneuvers.size)
        for (maneuver in maneuvers) {
            val frame =
                RouteGuidanceCodec.encodeManeuverUpdate(
                    maneuver = maneuver,
                    componentIds = targetIds,
                    components = components,
                    supportsExitInfo = supportsExitInfo,
                )
            nextManeuvers[maneuver.index] = frame
            val prev = lastSentManeuvers[maneuver.index]
            if (fullSnapshot || prev == null || !prev.contentEquals(frame)) {
                out += frame
            }
        }
        lastSentManeuvers = nextManeuvers

        val nextLanes = LinkedHashMap<UShort, ByteArray>(lanes.size)
        for (lane in lanes) {
            val frame =
                RouteGuidanceCodec.encodeLaneGuidanceInfo(
                    laneGuidance = lane,
                    componentIds = targetIds,
                    components = components,
                )
            nextLanes[lane.index] = frame
            val prev = lastSentLanes[lane.index]
            if (fullSnapshot || prev == null || !prev.contentEquals(frame)) {
                out += frame
            }
        }
        lastSentLanes = nextLanes

        return out
    }

    private fun resetSentCache() {
        lastSentRouteFrame = null
        lastSentManeuvers.clear()
        lastSentLanes.clear()
        hadVisibleLanes = false
    }
}
