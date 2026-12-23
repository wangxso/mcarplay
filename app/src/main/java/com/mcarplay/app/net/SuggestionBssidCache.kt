package com.mcarplay.app.net

import java.util.concurrent.ConcurrentHashMap

/** A scan snapshot with no unique match leaves the last observed BSSID available for this frequency. */
internal class SuggestionBssidCache<B : Any>(
    private val nowMillis: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private data class Entry<B>(
        val bssid: B,
        val observedAtMillis: Long,
    )

    private val entries = ConcurrentHashMap<Pair<String, Int>, Entry<B>>()

    fun select(
        ssid: String,
        frequency: Int,
        observed: B?,
    ): B? {
        val key = ssid to frequency
        val now = nowMillis()
        if (observed != null) {
            entries[key] = Entry(observed, now)
            return observed
        }
        val cached = entries[key] ?: return null
        val age = now - cached.observedAtMillis
        if (age !in 0..TTL_MILLIS) {
            entries.remove(key, cached)
            return null
        }
        return cached.bssid
    }

    fun clear() = entries.clear()

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val TTL_MILLIS = 120_000L
    }
}
