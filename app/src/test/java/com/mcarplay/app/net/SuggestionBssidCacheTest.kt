package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SuggestionBssidCacheTest {
    private val cache = SuggestionBssidCache<String>()

    @Test
    fun firstMissingScanLeavesSuggestionUnpinned() {
        assertNull(cache.select("DIRECT-BMW", 5785, observed = null))
    }

    @Test
    fun missingScanReusesLastObservationUntilItIsReplaced() {
        val first = "02:00:00:00:00:01"
        val replacement = "02:00:00:00:00:02"
        assertEquals(first, cache.select("DIRECT-BMW", 5785, observed = first))
        assertEquals(first, cache.select("DIRECT-BMW", 5785, observed = null))
        assertEquals(replacement, cache.select("DIRECT-BMW", 5785, observed = replacement))
        assertEquals(replacement, cache.select("DIRECT-BMW", 5785, observed = null))
    }

    @Test
    fun sameSsidOnAnotherChannelDoesNotReuseTheCachedBssid() {
        val channel157 = "02:00:00:00:00:01"
        val channel149 = "02:00:00:00:00:02"
        cache.select("DIRECT-BMW", 5785, observed = channel157)
        assertNull(cache.select("DIRECT-BMW", 5745, observed = null))
        cache.select("DIRECT-BMW", 5745, observed = channel149)
        assertEquals(channel157, cache.select("DIRECT-BMW", 5785, observed = null))
        assertEquals(channel149, cache.select("DIRECT-BMW", 5745, observed = null))
    }

    @Test
    fun cachedBssidExpiresAfterTwoMinutesWithoutANewObservation() {
        var now = 1_000L
        val expiring = SuggestionBssidCache<String> { now }
        val bssid = "02:00:00:00:00:03"
        assertEquals(bssid, expiring.select("DIRECT-BMW", 5785, observed = bssid))
        now += 119_999L
        assertEquals(bssid, expiring.select("DIRECT-BMW", 5785, observed = null))
        now += 2L
        assertNull(expiring.select("DIRECT-BMW", 5785, observed = null))
    }
}
