package com.mcarplay.app

import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.net.EarlyWifiJoinResult
import com.mcarplay.app.net.syntheticWifiFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture

class ActiveReceiverObservationsTest {
    @Test
    fun changedAccessoryCredentialsInvalidateOnlyThatReceiversDiscoveryRetry() {
        val tracker = ActiveReceiverObservations()
        val first = ReceiverObservation("receiver", 1, 1)
        val other = ReceiverObservation("other", 2, 2)
        val wifi = Iap2SenderSession.WifiConfiguration("ap", syntheticWifiFixture("first"), 149, 2, first)
        val changed = wifi.copy(passphrase = syntheticWifiFixture("changed"))
        tracker.begin(first)
        tracker.begin(other)
        val joined = tracker.startWifiJoin(wifi)
        assertFalse(tracker.canRediscover(wifi))
        joined.complete(EarlyWifiJoinResult.JOINED)
        tracker.observeAccessoryCredentials(wifi.copy())
        tracker.observeAccessoryCredentials(changed.copy(observation = other))
        assertTrue(tracker.canRediscover(wifi))
        tracker.observeAccessoryCredentials(changed)
        assertFalse(tracker.canRediscover(wifi))
        assertSame(joined, tracker.wifiJoin(wifi))
        tracker.startWifiJoin(changed).complete(EarlyWifiJoinResult.JOINED)
        assertTrue(tracker.canRediscover(changed))
        tracker.end(first)
        assertFalse(tracker.canRediscover(changed))
    }

    @Test
    fun recheckingLostBindingDoesNotSupersedeNewOwnershipOrReviveCancelledConnection() {
        val observation = ReceiverObservation("receiver", 1, 1)
        val wifi = Iap2SenderSession.WifiConfiguration("ap", syntheticWifiFixture("restore"), 149, 2, observation)
        val tracker = ActiveReceiverObservations()
        tracker.begin(observation)
        val first = tracker.startWifiJoin(wifi)
        first.complete(EarlyWifiJoinResult.JOINED)
        var cancelled = false

        fun reserve(
            manual: Boolean = true,
            live: () -> Boolean,
        ) = tracker.startCredentialJoin(
            wifi,
            CompletableFuture(),
            automaticRetry = false,
            manualConnection = manual,
            isCancelled = { cancelled },
            live,
        )

        assertSame(first, reserve(false) { true })
        assertEquals(EarlyWifiJoinResult.STOPPED, reserve(false) { false }.join())
        assertSame(first, tracker.wifiJoin(wifi))
        assertSame(first, reserve { true })
        assertEquals(
            EarlyWifiJoinResult.STOPPED,
            reserve {
                cancelled = true
                false
            }.join(),
        )
        assertSame(first, tracker.wifiJoin(wifi))
        cancelled = false
        lateinit var replacement: CompletableFuture<EarlyWifiJoinResult>
        val late =
            reserve {
                replacement = reserve { false }
                false
            }
        assertNotSame(first, replacement)
        assertSame(replacement, late)
        assertSame(replacement, reserve { error("already in flight") })
        replacement.complete(EarlyWifiJoinResult.STOPPED)
        assertSame(replacement, reserve { error("user stopped") })
        tracker.end(observation)
        assertEquals(EarlyWifiJoinResult.STOPPED, reserve { error("closed link") }.join())
        assertNull(tracker.wifiJoin(wifi))
    }

    @Test
    fun credentialReplacementDuringBindingProbeWinsOverLateResult() {
        val observation = ReceiverObservation("receiver", 1, 1)
        val wifi = Iap2SenderSession.WifiConfiguration("ap", syntheticWifiFixture("restore"), 0, 2, observation)
        val changed = wifi.copy(channel = 149)
        for (live in listOf(false, true)) {
            val tracker = ActiveReceiverObservations()
            tracker.begin(observation)
            tracker.startWifiJoin(wifi).complete(EarlyWifiJoinResult.JOINED)
            val late =
                tracker.startCredentialJoin(
                    wifi,
                    CompletableFuture(),
                    automaticRetry = true,
                    manualConnection = false,
                    isCancelled = { false },
                ) {
                    tracker.startWifiJoin(changed)
                    live
                }
            assertEquals(EarlyWifiJoinResult.STOPPED, late.getNow(null))
            assertFalse(checkNotNull(tracker.wifiJoin(changed)).isDone)
            assertNull(tracker.wifiJoin(wifi))
        }
    }

    @Test
    fun restoredCredentialsAndRepeatedBroadcastsSharePendingAndStoppedJoinOnlyOnTheirOwnLink() {
        val observation = ReceiverObservation("receiver", 1, 1)
        val wifi = Iap2SenderSession.WifiConfiguration("ap", syntheticWifiFixture("restore"), 36, 2, observation)
        val tracker = ActiveReceiverObservations()
        tracker.begin(observation)
        val restored = tracker.startWifiJoin(wifi)
        assertSame(restored, tracker.startWifiJoin(wifi.copy()))
        restored.complete(EarlyWifiJoinResult.STOPPED)
        tracker.begin(observation)
        assertSame(restored, tracker.startWifiJoin(wifi.copy()))
        assertSame(restored, tracker.wifiJoin(wifi.copy()))
        val next = ReceiverObservation("receiver", 1, 2)
        tracker.begin(next)
        assertNotSame(restored, tracker.startWifiJoin(wifi.copy(observation = next)))
        tracker.end(observation)
        tracker.begin(observation)
        assertNotSame(restored, tracker.startWifiJoin(wifi))
    }

    @Test
    fun retryCanReplaceItsOwnTransientFailureButCannotReopenAStopOrSupersedeNewCredentials() {
        val tracker = ActiveReceiverObservations()
        val observation = ReceiverObservation("receiver", 1, 1)
        val wifi = Iap2SenderSession.WifiConfiguration("ap", syntheticWifiFixture("restore"), 36, 2, observation)
        tracker.begin(observation)
        val first = tracker.startWifiJoin(wifi)
        first.complete(EarlyWifiJoinResult.RETRYABLE_FAILURE)
        val retry = CompletableFuture<EarlyWifiJoinResult>()
        assertSame(retry, tracker.startWifiJoin(wifi, retry, first))
        assertSame(retry, tracker.startWifiJoin(wifi, retryOf = first))
        retry.complete(EarlyWifiJoinResult.STOPPED)
        assertSame(retry, tracker.startWifiJoin(wifi, retryOf = retry))
        val changed = wifi.copy(passphrase = syntheticWifiFixture("changed"))
        val replacement = tracker.startWifiJoin(changed)
        assertEquals(EarlyWifiJoinResult.STOPPED, tracker.startWifiJoin(wifi, retryOf = first).join())
        assertSame(replacement, tracker.wifiJoin(changed))
        assertNull(tracker.wifiJoin(wifi))
    }

    @Test
    fun transientRestoreFailureCanRecoverOnANewBroadcastWithoutWaitingForAnEndpoint() {
        val tracker = ActiveReceiverObservations()
        val observation = ReceiverObservation("receiver", 1, 1)
        val wifi = Iap2SenderSession.WifiConfiguration("ap", syntheticWifiFixture("restore"), 36, 2, observation)
        tracker.begin(observation)
        val first = tracker.startWifiJoin(wifi)
        first.complete(EarlyWifiJoinResult.RETRYABLE_FAILURE)
        val retry = tracker.startWifiJoin(wifi)
        assertNotSame(first, retry)
        assertFalse(retry.isDone)
        assertSame(retry, tracker.startWifiJoin(wifi))
    }

    @Test
    fun stoppedRestoreDoesNotCoverChangedCredentialsOrDestination() {
        val observation = ReceiverObservation("receiver", 1, 1)
        val wifi = Iap2SenderSession.WifiConfiguration("ap", syntheticWifiFixture("restore"), 36, 2, observation)
        for (changed in listOf(
            wifi.copy(ssid = "new"),
            wifi.copy(passphrase = syntheticWifiFixture("changed")),
            wifi.copy(channel = 0),
            wifi.copy(securityType = 3),
            wifi.copy(observation = ReceiverObservation("other", 1, 1)),
        )) {
            val tracker = ActiveReceiverObservations()
            tracker.begin(observation)
            if (changed.observation != observation) tracker.begin(changed.observation)
            val first = tracker.startWifiJoin(wifi)
            first.complete(EarlyWifiJoinResult.STOPPED)
            assertNotSame(first, tracker.startWifiJoin(changed))
            assertFalse(checkNotNull(tracker.wifiJoin(changed)).isDone)
        }
    }

    @Test
    fun earlyWifiJoinIsReusedOnlyByTheLinkThatDeliveredTheCredentials() {
        val tracker = ActiveReceiverObservations()
        val first = ReceiverObservation("receiver", 1, 1)
        val second = ReceiverObservation("receiver", 1, 2)
        tracker.begin(first)
        tracker.begin(second)
        val wifi = Iap2SenderSession.WifiConfiguration("ap", "password", 48, 2, first)
        val result = tracker.startWifiJoin(wifi)

        assertTrue(tracker.hasWifiReady(first.binding) { it == first })
        assertFalse(tracker.hasWifiReady(second.binding) { it == second })
        assertEquals(result, tracker.wifiJoin(wifi))
        assertNull(tracker.wifiJoin(wifi.copy(observation = second)))
        assertNull(tracker.wifiJoin(wifi.copy(passphrase = "new-password")))
        tracker.end(first)
        assertNull(tracker.wifiJoin(wifi))
    }

    @Test
    fun uniqueLinkCanIdentifyAutoSelectedReceiverButCompetingOrUnknownLinksCannot() {
        val tracker = ActiveReceiverObservations()
        val first = ReceiverObservation("receiver-a", 1, 1)
        val second = ReceiverObservation("receiver-b", 1, 2)
        tracker.begin(first)
        assertEquals(first, tracker.single())
        tracker.begin(second)
        assertNull(tracker.single())
        tracker.end(second)
        assertEquals(first, tracker.single())
        tracker.begin(null)
        assertNull(tracker.single())
        tracker.end(null)
        assertEquals(first, tracker.single())
        tracker.end(first)
        assertNull(tracker.single())
    }

    @Test
    fun closedObservationIsNotActiveEvenWhenDetectionStillCallsItCurrent() {
        val tracker = ActiveReceiverObservations()
        val first = ReceiverObservation("receiver-a", 1, 1)
        val second = ReceiverObservation("receiver-b", 1, 2)
        tracker.begin(first)
        tracker.begin(second)
        assertTrue(tracker.isActive(first))
        tracker.end(first)
        assertFalse(tracker.isActive(first))
        assertTrue(tracker.isActive(second))
        tracker.end(second)
        assertFalse(tracker.isActive(second))
        // 全部链路关闭时，身份未知的 observation 也不能被当成存活。
        assertFalse(tracker.isActive(null))
        tracker.begin(null)
        assertTrue(tracker.isActive(null))
    }

    /**
     * 回归（PR #67 审查 P2）：`single() != null` 不能用来判断「还有别的链路活着」。
     * 只要有未知身份的链路、或剩下两条以上已知链路，[single] 就返回 null，
     * 那会被误读成「没有竞争者」而替一条仍在协商的链路收尾并记一次失败。
     */
    @Test
    fun hasAnyStaysTrueWhereSingleReportsNoUniqueReceiver() {
        val tracker = ActiveReceiverObservations()
        val first = ReceiverObservation("receiver-a", 1, 1)
        val second = ReceiverObservation("receiver-b", 1, 2)

        assertFalse("没有链路时不该说还有链路", tracker.hasAny())
        assertEquals(0, tracker.count())

        tracker.begin(first)
        assertTrue(tracker.hasAny())
        assertEquals(first, tracker.single())
        assertEquals(1, tracker.count())

        // 两条已知链路：single() 为 null，但确实还有链路活着。
        tracker.begin(second)
        assertNull(tracker.single())
        assertTrue("两条已知链路仍算有链路存活", tracker.hasAny())
        assertEquals(2, tracker.count())

        // 失败的那条移除后只剩它自己：single() 能唯一识别，但确实仍有一条链路存活。
        tracker.end(first)
        assertEquals(second, tracker.single())
        assertTrue(tracker.hasAny())
        assertEquals(1, tracker.count())

        // 身份未知的链路：single() 为 null，但确实还有链路（真正的误判来源）。
        tracker.begin(null)
        assertNull("有未知身份链路时 single() 识别不出唯一接收端", tracker.single())
        assertTrue("未知身份的链路也算存活", tracker.hasAny())
        assertEquals(2, tracker.count())

        tracker.end(null)
        tracker.end(second)
        assertNull(tracker.single())
        assertFalse(tracker.hasAny())
        assertEquals(0, tracker.count())
    }
}
