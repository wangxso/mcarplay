package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
                remove = {
                    removedBatches += it
                    true
                },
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
                remove = {
                    removeCalls++
                    true
                },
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
                remove = {
                    removeCalls++
                    true
                },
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

    @Test
    fun removeFailureReturnsZeroAndNeverClaimsSuccessfulRemoval() {
        val events = mutableListOf<String>()
        val count =
            WifiCarPlayConnector.removeMatchingSuggestionEntries(
                ssid = "Car Hotspot",
                existing = listOf("Car Hotspot", "Office-WiFi"),
                suggestionSsid = { it },
                remove = { matches ->
                    events += "remove:${matches.size}"
                    false
                },
            )
        assertEquals("removeNetworkSuggestions 失败时实际删除数必须为 0", 0, count)
        assertEquals(listOf("remove:1"), events)

        val throwing =
            WifiCarPlayConnector.removeMatchingSuggestionEntries(
                ssid = "Car Hotspot",
                existing = listOf("Car Hotspot"),
                suggestionSsid = { it },
                remove = { throw SecurityException("denied") },
            )
        assertEquals(0, throwing)
    }

    @Test
    fun mutationGateSerializesNewSuggestionSubmitAheadOfStaleClearWithLockRecheck() {
        val gate = WifiSuggestionMutationGate()
        val activeSuggestions = CopyOnWriteArrayList<String>()
        val oldCancelled = AtomicBoolean(false)
        val newHoldingLock = CountDownLatch(1)
        val releaseNew = CountDownLatch(1)
        val oldEntered = CountDownLatch(1)
        val oldDone = CountDownLatch(1)

        val newRound =
            Thread {
                gate.run {
                    activeSuggestions += "CarHotspot"
                    newHoldingLock.countDown()
                    releaseNew.await(2, TimeUnit.SECONDS)
                }
            }
        newRound.start()
        assertTrue(newHoldingLock.await(2, TimeUnit.SECONDS))

        val oldRound =
            Thread {
                oldEntered.countDown()
                // old round passed its pre-lock check before waiting for the shared mutation lock
                gate.runIf({ !oldCancelled.get() }) {
                    activeSuggestions.remove("CarHotspot")
                }
                oldDone.countDown()
            }
        oldRound.start()
        assertTrue(oldEntered.await(2, TimeUnit.SECONDS))
        // new round's begin() cancels old token while old clear is blocked on the gate lock
        oldCancelled.set(true)
        releaseNew.countDown()

        assertTrue(oldDone.await(2, TimeUnit.SECONDS))
        assertEquals("旧轮次持锁后复核取消，不得删除新轮次提交的建议", listOf("CarHotspot"), activeSuggestions)
        newRound.join(1_000)
        oldRound.join(1_000)
    }
}
