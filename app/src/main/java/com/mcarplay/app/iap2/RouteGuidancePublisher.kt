package com.mcarplay.app.iap2

internal data class RouteGuidanceCue(
    val maneuver: Int,
    val meters: Long,
)

/** Network iAP2 subscriptions and last displayed instructions belong to one link only. */
internal class RouteGuidancePublisher {
    private data class Display(
        var last: RouteGuidanceCue? = null,
        var index: Int = 0,
        var sentAtMs: Long = 0,
    )

    private var supported = false
    private val displays = linkedMapOf<Int, Display>()

    fun identify(receiveIds: Set<Int>?) {
        supported = receiveIds == null ||
            (
                Iap2MessageIds.ROUTE_GUIDANCE_UPDATE in receiveIds &&
                    Iap2MessageIds.ROUTE_GUIDANCE_MANEUVER_UPDATE in receiveIds
            )
        displays.clear()
    }

    fun reset() {
        supported = false
        displays.clear()
    }

    /** A component must be named even when the peer omitted the optional message list. */
    fun onControl(frame: Iap2Csm.Frame): Int? {
        val start = frame.messageId == Iap2MessageIds.START_ROUTE_GUIDANCE_UPDATES
        if (!supported || (!start && frame.messageId != Iap2MessageIds.STOP_ROUTE_GUIDANCE_UPDATES)) return null
        if (frame.body.size > 512) return null
        val params = Iap2Csm.parseParams(frame.body)
        if (params.sumOf { 4 + it.value.size } != frame.body.size) return null
        val id = params.singleOrNull { it.id == 0 }?.value?.takeIf { it.size == 2 } ?: return null
        val component = ((id[0].toInt() and 255) shl 8) or (id[1].toInt() and 255)
        if (!start) return if (displays.remove(component) != null) component else null
        if (component in displays || displays.size >= MAX_DISPLAYS) return null
        displays[component] = Display()
        return component
    }

    fun poll(
        cue: RouteGuidanceCue?,
        nowMs: Long,
    ): List<Iap2Csm.Frame> {
        // CarWith may send no new turn while the vehicle is stationary or the instruction is unchanged.
        // The live source clears its cue on stop, invalid data or session teardown; silence is not stop.
        return buildList {
            for ((component, display) in displays) {
                val previous = display.last
                if (cue == null) {
                    if (previous != null) {
                        add(Iap2Csm.Frame(Iap2MessageIds.ROUTE_GUIDANCE_UPDATE, Iap2Csm.u16(0, component) + Iap2Csm.u8(1, 0)))
                        display.last = null
                    }
                    continue
                }
                val newManeuver = previous?.maneuver != cue.maneuver
                val elapsed = nowMs - display.sentAtMs
                val heartbeat = elapsed >= REFRESH_MS
                if (!newManeuver && !heartbeat && (previous?.meters == cue.meters || elapsed < MIN_UPDATE_MS)) continue
                if (newManeuver) display.index = display.index % 0xFFFE + 1
                if (newManeuver || heartbeat) {
                    val maneuver = Iap2Csm.u16(0, component) + Iap2Csm.u16(1, display.index) + Iap2Csm.u8(3, cue.maneuver)
                    add(Iap2Csm.Frame(Iap2MessageIds.ROUTE_GUIDANCE_MANEUVER_UPDATE, maneuver))
                }
                val active =
                    Iap2Csm.u16(0, component) + Iap2Csm.u8(1, 1) +
                        Iap2Csm.u32(10, cue.meters) + Iap2Csm.u16(13, display.index)
                add(Iap2Csm.Frame(Iap2MessageIds.ROUTE_GUIDANCE_UPDATE, active))
                display.last = cue
                display.sentAtMs = nowMs
            }
        }
    }

    private companion object {
        const val MAX_DISPLAYS = 4
        const val REFRESH_MS = 4_000L
        const val MIN_UPDATE_MS = 1_000L
    }
}
