package com.mcarplay.app.replay

import com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint
import com.mcarplay.app.net.EndpointCandidate
import com.mcarplay.app.net.EndpointCandidateOutcome
import com.mcarplay.app.net.EndpointCandidateRace
import com.mcarplay.app.net.EndpointCandidateRaceAction
import com.mcarplay.app.net.EndpointCandidateRaceHandle
import com.mcarplay.app.net.EndpointCandidateRacePolicy
import com.mcarplay.app.net.EndpointCandidateRaceResult
import com.mcarplay.app.net.EndpointCandidateRaceState
import com.mcarplay.app.net.EndpointCandidateStarter
import com.mcarplay.app.net.EndpointCandidateVerifiedChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Socket

/**
 * C2-2 候选竞速的确定性回放（L1）：事件序列只由本测试驱动，不依赖真实网卡或线程时序。
 *
 * 覆盖 IPv6-only、双栈、错误身份抢先、有效候选晚到、scope 缺失、入网取消、
 * 输家资源释放、绑定丢失和默认关闭的旧单路径。
 */
class EndpointCandidateRaceReplayTest {
    @Test
    fun ipv6OnlyCandidateMustVerifyIdentityBeforeWinning() {
        val only = candidate("fe80::3ca8:64ff:fe7c:293e%wlan0")
        val state = EndpointCandidateRaceState(listOf(only), maxConcurrent = 3)
        assertEquals(EndpointCandidateRaceAction.Launch(listOf(only)), state.begin())

        val action = state.onOutcome(EndpointCandidateOutcome.Verified(only, "AA:BB:CC:DD:EE:FF")) as EndpointCandidateRaceAction.Settle
        val result = action.result as EndpointCandidateRaceResult.Won
        assertEquals(only, result.candidate)
        assertTrue(action.release.isEmpty())
    }

    @Test
    fun dualStackFirstVerifiedWinsAndLateLoserIsIgnored() {
        val ipv6 = candidate("fe80::1%wlan0")
        val ipv4 = candidate("10.0.0.2")
        val state = EndpointCandidateRaceState(listOf(ipv4, ipv6), maxConcurrent = 3)
        assertEquals(EndpointCandidateRaceAction.Launch(listOf(ipv4, ipv6)), state.begin())

        val settled = state.onOutcome(EndpointCandidateOutcome.Verified(ipv6, "AA:BB:CC:DD:EE:FF")) as EndpointCandidateRaceAction.Settle
        assertEquals(ipv6, (settled.result as EndpointCandidateRaceResult.Won).candidate)
        assertEquals(listOf(ipv4), settled.release)
        assertEquals(EndpointCandidateRaceAction.Ignore, state.onOutcome(EndpointCandidateOutcome.Verified(ipv4, "AA:BB:CC:DD:EE:FF")))
    }

    @Test
    fun wrongIdentityFirstCannotWinAndValidCandidateArrivingLaterDoes() {
        val wrong = candidate("10.0.0.2")
        val correct = candidate("fe80::1%wlan0")
        val state = EndpointCandidateRaceState(listOf(wrong, correct), maxConcurrent = 3)
        state.begin()

        val afterWrong =
            state.onOutcome(
                EndpointCandidateOutcome.Rejected(wrong, "11:22:33:44:55:66", "identity-mismatch"),
            )
        assertEquals(EndpointCandidateRaceAction.Wait, afterWrong)

        val settled = state.onOutcome(EndpointCandidateOutcome.Verified(correct, "AA:BB:CC:DD:EE:FF")) as EndpointCandidateRaceAction.Settle
        val result = settled.result as EndpointCandidateRaceResult.Won
        assertEquals(correct, result.candidate)
        assertEquals(
            listOf("identity-mismatch", null),
            result.attempts.map { (it as? EndpointCandidateOutcome.Rejected)?.reason },
        )
    }

    @Test
    fun validCandidateLateAfterSocketFailureIsAdopted() {
        val early = candidate("10.0.0.2")
        val late = candidate("2001:db8::2")
        val state = EndpointCandidateRaceState(listOf(early, late), maxConcurrent = 3)
        state.begin()
        assertEquals(
            EndpointCandidateRaceAction.Wait,
            state.onOutcome(EndpointCandidateOutcome.Failed(early, "timeout")),
        )

        val settled = state.onOutcome(EndpointCandidateOutcome.Verified(late, "AA:BB:CC:DD:EE:FF")) as EndpointCandidateRaceAction.Settle
        assertEquals(late, (settled.result as EndpointCandidateRaceResult.Won).candidate)
    }

    @Test
    fun missingScopeSkipsLinkLocalButKeepsLegacySinglePathForRemainingCandidate() {
        val plan =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("10.0.0.2", "fe80::1")),
                enabled = true,
                scopeForLinkLocal = { null },
            )
        assertEquals(listOf("10.0.0.2"), plan.candidates.map { it.host })
        assertEquals("link-local-scope-missing", plan.skipped.single().reason)

        val onlyLinkLocal =
            EndpointCandidateRacePolicy.plan(
                endpoint(listOf("fe80::1")),
                enabled = true,
                scopeForLinkLocal = { null },
            )
        assertFalse(onlyLinkLocal.raceable)
        assertEquals("no-candidate", onlyLinkLocal.blockedReason)
    }

    @Test
    fun cancelDuringJoinReleasesEveryRunningCandidate() {
        val first = candidate("10.0.0.2")
        val second = candidate("fe80::1%wlan0")
        val state = EndpointCandidateRaceState(listOf(first, second), maxConcurrent = 3)
        state.begin()

        val action = state.onCancelled("cancelled") as EndpointCandidateRaceAction.Settle
        assertTrue(action.result is EndpointCandidateRaceResult.Cancelled)
        assertEquals(listOf(first, second), action.release)
    }

    @Test
    fun bindingLossReleasesVerifiedButUncommittedCandidate() {
        val candidate = candidate("10.0.0.2")
        val state = EndpointCandidateRaceState(listOf(candidate), maxConcurrent = 3)
        state.begin()

        val action = state.onBindingLost() as EndpointCandidateRaceAction.Settle
        val result = action.result as EndpointCandidateRaceResult.NoWinner
        assertEquals("binding-lost", result.reason)
        assertEquals(listOf(candidate), action.release)
    }

    @Test
    fun socketSuccessWithoutIdentityVerificationCannotWin() {
        val candidate = candidate("10.0.0.2")
        val state = EndpointCandidateRaceState(listOf(candidate), maxConcurrent = 3)
        state.begin()

        val action =
            state.onOutcome(EndpointCandidateOutcome.Failed(candidate, "identity-unverifiable"))
                as EndpointCandidateRaceAction.Settle
        val result = action.result as EndpointCandidateRaceResult.NoWinner
        assertEquals("all-candidates-failed", result.reason)
        assertTrue(result.attempts.single() is EndpointCandidateOutcome.Failed)
    }

    @Test
    fun staleResultAfterEndpointGenerationChangeIsDroppedAndReleasesCandidates() {
        val first = candidate("10.0.0.2")
        val second = candidate("fe80::1%wlan0")
        val state = EndpointCandidateRaceState(listOf(first, second), maxConcurrent = 3)
        state.begin()

        val action = state.onCancelled("endpoint-changed") as EndpointCandidateRaceAction.Settle
        assertEquals("endpoint-changed", (action.result as EndpointCandidateRaceResult.Cancelled).reason)
        assertEquals(listOf(first, second), action.release)
        assertEquals(
            EndpointCandidateRaceAction.Ignore,
            state.onOutcome(EndpointCandidateOutcome.Verified(second, "AA:BB:CC:DD:EE:FF")),
        )
    }

    @Test
    fun runtimeReleasesLoserHandlesAndTransfersOnlyWinner() {
        val first = candidate("10.0.0.2")
        val second = candidate("fe80::1%wlan0")
        val handles = LinkedHashMap<EndpointCandidate, FakeHandle>()
        val starter =
            EndpointCandidateStarter { candidate, report ->
                val handle = FakeHandle(if (candidate == first) channel(candidate) else null)
                handles[candidate] = handle
                if (candidate == first) report.report(EndpointCandidateOutcome.Verified(candidate, "AA:BB:CC:DD:EE:FF"))
                handle
            }

        val result =
            EndpointCandidateRace(
                clock = { 0L },
                log = {},
                launcher = { it.run() },
            ).run(
                candidates = listOf(first, second),
                budgetMillis = 1_000,
                isCancelled = { false },
                isBindingValid = { true },
                starter = starter,
            )

        val won = result as EndpointCandidateRaceResult.Won
        assertEquals(first, won.candidate)
        assertNotNull(won.channel)
        assertTrue(handles.getValue(first).taken)
        assertFalse(handles.getValue(first).released)
        assertTrue(handles.getValue(second).released)
        assertFalse(handles.getValue(second).taken)
    }

    @Test
    fun runtimeDeadlineAndBindingLossReleaseAllUnusedWork() {
        val candidate = candidate("10.0.0.2")
        var now = 0L
        val deadlineHandles = ArrayList<FakeHandle>()
        val deadline =
            EndpointCandidateRace(
                clock = { now.also { now += 100 } },
                log = {},
                launcher = { it.run() },
            ).run(
                candidates = listOf(candidate),
                budgetMillis = 1,
                isCancelled = { false },
                isBindingValid = { true },
                starter =
                    EndpointCandidateStarter { _, _ ->
                        FakeHandle(null).also { deadlineHandles += it }
                    },
            )
        assertEquals("deadline", (deadline as EndpointCandidateRaceResult.NoWinner).reason)
        assertTrue(deadlineHandles.single().released)

        val bindingHandles = ArrayList<FakeHandle>()
        val bindingLost =
            EndpointCandidateRace(
                clock = { 0L },
                log = {},
                launcher = { it.run() },
            ).run(
                candidates = listOf(candidate),
                budgetMillis = 1_000,
                isCancelled = { false },
                isBindingValid = { false },
                starter =
                    EndpointCandidateStarter { target, report ->
                        report.report(EndpointCandidateOutcome.Verified(target, "AA:BB:CC:DD:EE:FF"))
                        FakeHandle(channel(target)).also { bindingHandles += it }
                    },
            )
        assertEquals("binding-lost", (bindingLost as EndpointCandidateRaceResult.NoWinner).reason)
        assertTrue(bindingHandles.single().released)
        assertFalse(bindingHandles.single().taken)
    }

    @Test
    fun runtimeCancellationReleasesAllRunningHandles() {
        val candidate = candidate("10.0.0.2")
        val handle = FakeHandle(null)
        val result =
            EndpointCandidateRace(
                clock = { 0L },
                log = {},
                launcher = { it.run() },
            ).run(
                candidates = listOf(candidate),
                budgetMillis = 1_000,
                isCancelled = { true },
                isBindingValid = { true },
                starter = { _, _ -> handle },
            )
        assertEquals("cancelled", (result as EndpointCandidateRaceResult.Cancelled).reason)
        assertTrue(handle.released)
    }

    private class FakeHandle(
        private val candidateChannel: EndpointCandidateVerifiedChannel?,
    ) : EndpointCandidateRaceHandle {
        var released = false
        var taken = false

        override fun cancelAndRelease() {
            released = true
            candidateChannel?.socket?.close()
        }

        override fun takeVerifiedChannel(): EndpointCandidateVerifiedChannel? {
            taken = true
            return candidateChannel
        }
    }

    private fun channel(candidate: EndpointCandidate): EndpointCandidateVerifiedChannel =
        EndpointCandidateVerifiedChannel(candidate, Socket(), InetAddress.getLoopbackAddress())

    private fun candidate(host: String): EndpointCandidate =
        EndpointCandidate(host = host, port = 7000, expectedIdentity = "AA:BB:CC:DD:EE:FF")

    private fun endpoint(addresses: List<String>): CarPlayEndpoint =
        CarPlayEndpoint(
            ssid = "car",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = 7000,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = null,
            sourceVersion = null,
            ipAddresses = addresses,
        )
}
