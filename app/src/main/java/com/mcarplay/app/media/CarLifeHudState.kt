package com.mcarplay.app.media

import com.mcarplay.app.carlife.CarLifeHudCue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide snapshot of CarWith's structured navigation source.
 *
 * [CarLifeHudSource] owns parsing and capability negotiation inside one CarLife session; this
 * object only relays the latest validated cue to [com.mcarplay.app.session.MediaNavigationBridge].
 * The bridge gives this direct source priority over Android notification/AMap guidance while a
 * cue exists and falls back to [NavigationGuidanceState] as soon as the CarWith source clears.
 */
internal object CarLifeHudState {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    var current: CarLifeHudCue? = null
        private set

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun publish(cue: CarLifeHudCue?) {
        val changed: Boolean
        synchronized(lock) {
            changed = current != cue
            if (changed) current = cue
        }
        if (!changed) return
        listeners.forEach { runCatching { it() } }
    }

    fun clear() {
        publish(null)
    }
}
