package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * 临时静默入网前清除本应用同名 WifiNetworkSuggestion 的纯逻辑保护：
 * 只匹配目标 SSID、只释放目标 SSID 的本地建议请求，不触碰其它 SSID。
 */
class WifiSuggestionCleanupTest {
    @Test
    fun removesOnlyMatchingSsidSuggestionsFromThisApp() {
        val existing = listOf("Car Hotspot", "Office-WiFi", "Car Hotspot 2", "Car")
        val removedBatches = mutableListOf<List<String>>()

        val count =
            WifiCarPlayConnector.removeMatchingSuggestionEntries(
                ssid = "Car Hotspot",
                existing = existing,
                suggestionSsid = { it },
                remove = { removedBatches += it },
            )

        assertEquals(1, count)
        assertEquals(listOf(listOf("Car Hotspot")), removedBatches)
    }

    @Test
    fun matchingIsExactAndNeverRemovesUnrelatedOrPrefixSuggestions() {
        val existing = listOf("Car Hotspot 2", "My Car Hotspot", "Office-WiFi")
        var removeCalls = 0

        val count =
            WifiCarPlayConnector.removeMatchingSuggestionEntries(
                ssid = "Car Hotspot",
                existing = existing,
                suggestionSsid = { it },
                remove = { removeCalls++ },
            )

        assertEquals(0, count)
        assertEquals(0, removeCalls)
    }

    @Test
    fun blankSsidNeverRemovesSuggestions() {
        var removeCalls = 0
        val count =
            WifiCarPlayConnector.removeMatchingSuggestionEntries(
                ssid = "   ",
                existing = listOf("Car Hotspot"),
                suggestionSsid = { it },
                remove = { removeCalls++ },
            )
        assertEquals(0, count)
        assertEquals(0, removeCalls)
    }

    @Test
    fun matchingSuggestionRequestIsReleasedAndSlotCleared() {
        data class Request(
            val ssid: String,
        )

        val slot = AtomicReference(Request("Car Hotspot"))
        val released = mutableListOf<Request>()

        val ok =
            WifiCarPlayConnector.releaseSuggestionRequestIfMatches(
                ssid = "Car Hotspot",
                slot = slot,
                requestSsid = { it.ssid },
                release = { released += it },
            )

        assertTrue(ok)
        assertNull(slot.get())
        assertEquals(listOf(Request("Car Hotspot")), released)
    }

    @Test
    fun nonMatchingOrMissingSuggestionRequestIsPreserved() {
        data class Request(
            val ssid: String,
        )

        val other = Request("Office-WiFi")
        val slot = AtomicReference(other)
        val released = mutableListOf<Request>()

        val ok =
            WifiCarPlayConnector.releaseSuggestionRequestIfMatches(
                ssid = "Car Hotspot",
                slot = slot,
                requestSsid = { it.ssid },
                release = { released += it },
            )

        assertFalse(ok)
        assertEquals(other, slot.get())
        assertTrue(released.isEmpty())

        val empty = AtomicReference<Request?>(null)
        assertFalse(
            WifiCarPlayConnector.releaseSuggestionRequestIfMatches(
                ssid = "Car Hotspot",
                slot = empty,
                requestSsid = { it.ssid },
                release = { released += it },
            ),
        )
        assertTrue(released.isEmpty())
    }
}
