package com.mcarplay.app.media

import com.mcarplay.app.iap2.RouteGuidance
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide CarPlay Route Guidance state aggregated from Android navigation sources.
 *
 * Priority: [Source.AMAP_BROADCAST] over [Source.NOTIFICATION].
 * Only non-sensitive metadata (source, state, maneuver type, numeric distances) is emitted to [logSink];
 * road names and destination names are never logged.
 */
object NavigationGuidanceState {
    enum class Source {
        AMAP_BROADCAST,
        NOTIFICATION,
    }

    @Volatile
    var logSink: ((String) -> Unit)? = null

    private val lock = Any()
    private val bySource = LinkedHashMap<Source, RouteGuidance>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    var current: RouteGuidance? = null
        private set

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun publish(
        source: Source,
        guidance: RouteGuidance?,
    ) {
        val changed: Boolean
        val nextEffective: RouteGuidance?
        synchronized(lock) {
            val previousEffective = current
            if (guidance == null) {
                bySource.remove(source)
            } else {
                bySource[source] = guidance
            }
            nextEffective = bySource[Source.AMAP_BROADCAST] ?: bySource[Source.NOTIFICATION]
            current = nextEffective
            changed = previousEffective != nextEffective
        }
        if (!changed) return
        val summary =
            nextEffective?.let { rg ->
                val maneuver =
                    rg.maneuvers
                        .firstOrNull()
                        ?.type
                        ?.name ?: "NONE"
                "state=${rg.state.name} maneuver=$maneuver " +
                    "nextDist=${rg.distanceToManeuver ?: -1} remDist=${rg.distanceRemaining ?: -1}"
            } ?: "idle"
        logSink?.invoke("NAV: source=$source $summary")
        listeners.forEach { runCatching { it() } }
    }

    fun clearSource(source: Source) {
        publish(source, null)
    }

    fun clearAll() {
        val hadCurrent: Boolean
        synchronized(lock) {
            hadCurrent = current != null || bySource.isNotEmpty()
            bySource.clear()
            current = null
        }
        if (!hadCurrent) return
        listeners.forEach { runCatching { it() } }
    }
}
