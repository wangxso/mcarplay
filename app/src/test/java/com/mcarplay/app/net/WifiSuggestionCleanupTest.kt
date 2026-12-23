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
    fun phoneModeSessionEndClearsOnlySubmittedSsidsAndReportsFailures() {
        // issue #312：PHONE 会话末只清本应用提交过的 SSID；其它应用建议/用户网络不在候选列表里。
        val existing =
            listOf(
                "CarHotspot-5G", // 本应用提交、仍存在 -> 移除
                "StuckCar-AP", // 本应用提交、移除失败 -> 保留标记重试
                "HomeWiFi", // 本应用的移除器不会被要求按它删除（不在 submittedSsids）
            )
        val removeCalls = mutableListOf<List<String>>()

        val cleanup =
            WifiCarPlayConnector.cleanupSubmittedSuggestions(
                submittedSsids = listOf("CarHotspot-5G", "OldCar-AP", "StuckCar-AP"),
                existing = existing,
                suggestionSsid = { it },
                remove = { matches ->
                    removeCalls += matches
                    "StuckCar-AP" !in matches
                },
            )

        assertEquals(1, cleanup.removed)
        assertEquals(
            "系统侧已不存在的 OldCar-AP 只清本地标记；移除成功的 CarHotspot-5G 也在内；StuckCar-AP 保留重试",
            setOf("CarHotspot-5G", "OldCar-AP"),
            cleanup.clearedSsids,
        )
        assertEquals("仍有未清除的提交建议时必须报告失败以便下次重试", true, cleanup.failed)
        assertTrue("不得对非本应用提交的 SSID 发起移除", removeCalls.flatten().none { it == "HomeWiFi" })
    }

    @Test
    fun phoneModeSessionEndNeverTouchesOtherSsidsAndKeepsMarkersWhenSystemCallThrows() {
        // G0 负向：未知/其它品牌接收端不需要身份判定，只按“本应用是否提交过该 SSID”决定。
        val cleanup =
            WifiCarPlayConnector.cleanupSubmittedSuggestions(
                submittedSsids = listOf("CarHotspot-5G", "UnknownCar-2.4G"),
                existing = listOf("CarHotspot-5G", "UnknownCar-2.4G", "Office-WiFi"),
                suggestionSsid = { it },
                remove = { throw IllegalStateException("wifi service died") },
            )
        assertEquals(0, cleanup.removed)
        assertTrue("移除异常时不得声称已清除任何 SSID", cleanup.clearedSsids.isEmpty())
        assertTrue("移除异常必须保留标记重试", cleanup.failed)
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
