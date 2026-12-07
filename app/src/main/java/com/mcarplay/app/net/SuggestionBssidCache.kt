package com.mcarplay.app.net

import java.util.concurrent.ConcurrentHashMap

/** A scan snapshot with no unique match leaves the last observed BSSID available for this frequency. */
internal class SuggestionBssidCache<B : Any> {
    private val entries = ConcurrentHashMap<Pair<String, Int>, B>()

    fun select(
        ssid: String,
        frequency: Int,
        observed: B?,
    ): B? {
        val key = ssid to frequency
        return observed?.also { entries[key] = it } ?: entries[key]
    }
}
