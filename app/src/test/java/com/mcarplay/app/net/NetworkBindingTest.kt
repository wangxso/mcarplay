package com.mcarplay.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkBindingTest {
    @Test
    fun lossWithRecreatedNetworkValueClearsProcessBinding() {
        val environment = Environment()
        val owner = Any()
        val available = environment.liveNetwork(111)
        val lost = TestNetwork(111)
        assertNotSame(available, lost)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, available))
        assertSame(available, environment.binding.claim("discovery"))

        var affected: String? = null
        assertTrue(environment.binding.lost(owner, lost) { affected = it })
        assertEquals("discovery", affected)
        assertNull(environment.binding.claim("next"))
        assertNull(environment.binding.current())
        assertEquals(listOf(available, null), environment.bindings)
    }

    @Test
    fun deadNetworkIsNotReusedEvenWhenLossCallbackWasMissed() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))
        assertSame(network, environment.binding.claim("discovery"))
        environment.liveIds.clear()

        assertNull(environment.binding.currentFor("discovery"))
        assertNull(environment.binding.current())
        assertEquals(listOf(network, null), environment.bindings)
    }

    @Test
    fun sameRequestReplacementRetainsConsumerUntilLossIsDelivered() {
        val environment = Environment()
        val owner = Any()
        val first = environment.liveNetwork(111)
        val second = environment.liveNetwork(112)
        val losses = mutableListOf<String?>()
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, first))
        assertSame(first, environment.binding.claim("discovery"))
        assertTrue(environment.binding.bind(owner, second))

        assertFalse(environment.binding.lost(owner, first) { losses += it })
        assertSame(second, environment.binding.currentFor("discovery"))
        assertTrue(environment.binding.lost(owner, second) { losses += it })
        assertTrue(environment.binding.bind(owner, second))
        assertNull(environment.binding.currentFor("discovery"))
        assertTrue(environment.binding.lost(owner, second) { losses += it })
        assertEquals(listOf("discovery", null), losses)
    }

    @Test
    fun joinRequestReplacementPreservesClaimUntilNewRequestBinds() {
        val environment = Environment()
        val oldOwner = Any()
        val newOwner = Any()
        val first = environment.liveNetwork(111)
        val second = environment.liveNetwork(112)
        environment.binding.replaceRequest(oldOwner)
        assertTrue(environment.binding.bind(oldOwner, first))
        assertSame(first, environment.binding.claim("attempt-A"))

        assertSame(oldOwner, environment.binding.replaceRequest(newOwner, preserveClaim = true))
        assertSame("旧绑定在新请求完成前仍属于本轮", first, environment.binding.currentFor("attempt-A"))
        assertFalse("退役回调不能再绑定", environment.binding.bind(oldOwner, first))

        assertTrue(environment.binding.bind(newOwner, second))
        assertSame("重绑完成后 claim 跟随新网络", second, environment.binding.currentFor("attempt-A"))
        val losses = mutableListOf<String?>()
        assertTrue(environment.binding.lost(newOwner, second) { losses += it })
        assertEquals(listOf("attempt-A"), losses)
        assertNull(environment.binding.currentFor("attempt-A"))
    }

    @Test
    fun joinRequestReplacementWithoutConsumerDoesNotKeepStaleNetwork() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))

        assertSame(owner, environment.binding.replaceRequest(Any(), preserveClaim = true))
        assertNull(environment.binding.current())
        assertEquals(listOf(network, null), environment.bindings)
    }

    @Test
    fun joinRequestReplacementAfterInvalidationDropsClaim() {
        val environment = Environment()
        val oldOwner = Any()
        val newOwner = Any()
        val first = environment.liveNetwork(111)
        environment.binding.replaceRequest(oldOwner)
        assertTrue(environment.binding.bind(oldOwner, first))
        assertSame(first, environment.binding.claim("attempt-A"))
        environment.liveIds.clear()
        assertNull(environment.binding.currentFor("attempt-A"))

        assertSame(oldOwner, environment.binding.replaceRequest(newOwner, preserveClaim = true))
        val second = environment.liveNetwork(112)
        assertTrue(environment.binding.bind(newOwner, second))
        assertNull("已失效网络不得把 claim 带入新请求", environment.binding.currentFor("attempt-A"))
        assertSame(second, environment.bindings.last())
    }

    @Test
    fun retiredRequestCannotBindOrClearReplacementNetwork() {
        val environment = Environment()
        val oldOwner = Any()
        val newOwner = Any()
        val oldNetwork = environment.liveNetwork(111)
        val newNetwork = environment.liveNetwork(112)
        environment.binding.replaceRequest(oldOwner)
        assertTrue(environment.binding.bind(oldOwner, oldNetwork))
        assertSame(oldNetwork, environment.binding.claim("old"))
        assertSame(oldOwner, environment.binding.replaceRequest(newOwner))
        assertTrue(environment.binding.bind(newOwner, newNetwork))
        assertNull(environment.binding.currentFor("old"))
        assertSame(newNetwork, environment.binding.claim("new"))
        assertNull(environment.binding.currentFor("old"))
        assertSame(newNetwork, environment.binding.currentFor("new"))

        assertFalse(environment.binding.bind(oldOwner, oldNetwork))
        assertFalse(environment.binding.lost(oldOwner, TestNetwork(112)))
        assertSame(newNetwork, environment.binding.current())
        assertEquals(listOf(oldNetwork, null, newNetwork), environment.bindings)
    }

    @Test
    fun failedProcessBindingIsNotReportedAsConnected() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        environment.allowBinding = false

        assertFalse(environment.binding.bind(owner, network))
        assertNull(environment.binding.current())
        assertTrue(environment.bindings.isEmpty())
    }

    @Test
    fun failuresSeparateRetiredOwnersDeadCandidatesAndSystemBindResults() {
        val owner = Any()
        val target = TestNetwork(111)
        var available = false
        var calls = 0
        val failures = mutableListOf<NetworkBinding.Failure>()
        val binding =
            NetworkBinding<TestNetwork, Any>(
                bindProcess = {
                    when (++calls) {
                        1 -> false
                        2 -> throw SecurityException("sensitive detail")
                        else -> true
                    }
                },
                isUsable = { available },
                isProcessBound = { false },
            )

        fun attempt() = assertFalse(binding.bind(owner, target) { failures += it })
        attempt()
        binding.replaceRequest(Any())
        attempt()
        binding.replaceRequest(owner)
        attempt()
        assertEquals(0, calls)
        available = true
        repeat(3) { attempt() }
        assertEquals(
            listOf(
                NetworkBinding.Failure.REQUEST_RELEASED,
                NetworkBinding.Failure.REQUEST_REPLACED,
                NetworkBinding.Failure.CANDIDATE_UNAVAILABLE,
                NetworkBinding.Failure.PROCESS_FALSE,
                NetworkBinding.Failure.PROCESS_EXCEPTION,
                NetworkBinding.Failure.PROCESS_MISMATCH,
            ),
            failures,
        )
        assertNull(binding.current())
        assertNull(binding.claim("next"))
    }

    @Test
    fun unconfirmedProcessChangeIsNeverClaimableAndIsReclaimedOnceWhenReadable() {
        for (throwsAfterBinding in listOf(false, true)) {
            val owner = Any()
            val target = TestNetwork(111)
            val calls = mutableListOf<TestNetwork?>()
            var process: TestNetwork? = null
            var readable = false
            val binding =
                NetworkBinding<TestNetwork, Any>(
                    bindProcess = {
                        calls += it
                        process = it
                        if (it != null && throwsAfterBinding) error("after process change")
                        true
                    },
                    isUsable = { true },
                    isProcessBound = { readable && process == it },
                )
            binding.replaceRequest(owner)
            val results = mutableListOf<NetworkBinding.Failure>()
            assertFalse(binding.bind(owner, target) { results += it })
            val failure = if (throwsAfterBinding) NetworkBinding.Failure.PROCESS_EXCEPTION else NetworkBinding.Failure.PROCESS_MISMATCH
            assertEquals(listOf(failure), results)
            assertNull(binding.current())
            assertNull(binding.claim("failed"))
            assertNull(binding.requestFor(target))
            assertEquals(target, process)
            readable = true
            binding.replaceRequest(null)
            assertNull(process)
            binding.replaceRequest(null)
            assertEquals(listOf(target, null), calls)
        }
    }

    @Test
    fun mismatchOrExceptionRollsBackOnlyAConfirmedProcessSideEffectOnFailure() {
        for (throwsAfterBinding in listOf(true, false)) {
            var process: TestNetwork? = null
            var reads = 0
            val binding =
                NetworkBinding<TestNetwork, Any>(
                    bindProcess = { target ->
                        process = target
                        if (target != null && throwsAfterBinding) error("binding applied")
                        true
                    },
                    isUsable = { true },
                    isProcessBound = { candidate ->
                        process == candidate && (throwsAfterBinding || ++reads > 1)
                    },
                )
            val owner = Any()
            binding.replaceRequest(owner)
            assertFalse(binding.bind(owner, TestNetwork(111)))
            assertNull(process)
            assertNull(binding.current())
            binding.replaceRequest(null)
            assertNull(process)
        }
    }

    @Test
    fun unconfirmedReleaseCannotClearAnotherProcessNetworkOrALaterSameHandleOwner() {
        val first = Any()
        val next = Any()
        val target = TestNetwork(111)
        val other = TestNetwork(112)
        var process: TestNetwork? = other
        val calls = mutableListOf<TestNetwork?>()
        val binding =
            NetworkBinding<TestNetwork, Any>(
                bindProcess = {
                    calls += it
                    if (calls.size > 1) process = it
                    true
                },
                isUsable = { true },
                isProcessBound = { process == it },
            )
        binding.replaceRequest(first)
        assertFalse(binding.bind(first, target))
        binding.replaceRequest(next, verifiedNetwork = target)
        assertEquals(other, process)
        assertTrue(binding.bind(next, target))
        assertFalse(binding.retireIfUnclaimed(first))
        assertFalse(binding.lost(first, target))
        assertEquals(target, binding.claim("next"))
        assertEquals(target, process)
        binding.replaceRequest(null)
        binding.replaceRequest(null)
        assertEquals(listOf(target, target, null), calls)
    }

    @Test
    fun failedReadbackCannotExposeTheNetworkAndReleaseChecksOnlyItsOwnSlot() {
        for (initiallyConfirmed in listOf(false, true)) {
            val owner = Any()
            val target = TestNetwork(111)
            var readable = initiallyConfirmed
            var process: TestNetwork? = null
            var releases = 0
            val binding =
                NetworkBinding<TestNetwork, Any>(
                    bindProcess = {
                        if (it == null) releases++
                        process = it
                        true
                    },
                    isUsable = { true },
                    isProcessBound = {
                        if (!readable) throw SecurityException("readback failed")
                        process == it
                    },
                )
            binding.replaceRequest(owner)
            assertEquals(initiallyConfirmed, binding.bind(owner, target))
            readable = false
            assertNull(binding.current())
            assertNull(binding.claim("next"))
            assertEquals(0, releases)
            readable = true
            binding.replaceRequest(null)
            assertNull(process)
            process = target
            binding.replaceRequest(null)
            assertEquals(target, process)
            assertEquals(1, releases)
        }
    }

    @Test
    fun anUncertainReleaseNeverTriesToClearAnUnreadableOrForeignRoute() {
        val target = TestNetwork(111)
        val owner = Any()
        var process: TestNetwork? = null
        var readable = false
        var reads = 0
        val binding =
            NetworkBinding<TestNetwork, Any>(
                bindProcess = {
                    assertEquals(target, it)
                    process = it
                    true
                },
                isUsable = { true },
                isProcessBound = {
                    reads++
                    readable && process == it
                },
            )
        binding.replaceRequest(owner)
        assertFalse(binding.bind(owner, target))
        binding.replaceRequest(null)
        assertEquals(4, reads)
        readable = true
        binding.replaceRequest(null)
        assertEquals(4, reads)
        assertEquals(target, process)
    }

    @Test
    fun confirmedReleaseNeverClaimsAPreexistingIndependentRoute() {
        val target = TestNetwork(111)
        val owner = Any()
        var process: TestNetwork? = target
        val binding =
            NetworkBinding<TestNetwork, Any>(
                bindProcess = {
                    process = it
                    true
                },
                isUsable = { true },
                isProcessBound = { process == it },
            )
        binding.replaceRequest(owner)
        assertTrue(binding.bind(owner, target))
        assertEquals(target, binding.claim("borrowed"))
        binding.replaceRequest(null)
        binding.replaceRequest(null)
        assertEquals(target, process)
    }

    @Test
    fun sameHandleBorrowedRefreshUnknownThenSuccess() = checkSuccessfulRefresh(borrowed = true, unavailable = true)

    @Test
    fun sameHandleBorrowedRefreshReadableThenSuccess() = checkSuccessfulRefresh(borrowed = true, unavailable = false)

    @Test
    fun sameHandleOwnedRefreshUnknownThenSuccess() = checkSuccessfulRefresh(borrowed = false, unavailable = true)

    private fun checkSuccessfulRefresh(
        borrowed: Boolean,
        unavailable: Boolean,
    ) {
        var process = if (borrowed) 101 else null
        var failRead = false
        val calls = mutableListOf<Int?>()
        val binding =
            NetworkBinding<Int, Any>(
                bindProcess = { target ->
                    calls.add(target)
                    process = target
                    true
                },
                isUsable = { true },
                isProcessBound = { candidate ->
                    if (failRead) {
                        failRead = false
                        error("one unavailable read")
                    }
                    process == candidate
                },
            )
        val first = Any()
        val second = Any()
        binding.replaceRequest(first)
        assertTrue(binding.bind(first, 101))
        assertEquals(101, binding.claim("invitation"))
        binding.replaceRequest(second, verifiedNetwork = 101)
        failRead = unavailable
        assertTrue(binding.bind(second, 101))
        assertFalse(failRead)
        assertEquals(101, binding.currentFor("invitation"))
        assertFalse(binding.lost(first, 101))
        binding.replaceRequest(null)
        assertEquals("calls=$calls", if (borrowed) 101 else null, process)
        assertEquals(if (borrowed) 0 else 1, calls.count { it == null })
    }

    @Test
    fun sameHandleBorrowedRefreshCannotClaimOnCancellationOrASecondUnknownSnapshot() {
        for (event in listOf("cancel", "retry", "newOwner", "routeChanged")) {
            var process: Int? = 101
            var readsFail = false
            var calls = 0
            var releases = 0
            lateinit var binding: NetworkBinding<Int, Any>
            val next = Any()
            binding =
                NetworkBinding(
                    bindProcess = { target ->
                        if (target == null) releases++
                        if (++calls == 2 && event == "retry") {
                            false
                        } else {
                            process = target
                            if (calls == 2 && event == "cancel") binding.replaceRequest(null)
                            true
                        }
                    },
                    isUsable = { true },
                    isProcessBound = {
                        if (readsFail) {
                            readsFail = false
                            error("unavailable")
                        }
                        process == it
                    },
                )
            val original = Any()
            binding.replaceRequest(original)
            assertTrue(binding.bind(original, 101))
            if (event == "routeChanged") {
                process = 102
                assertNull(binding.current())
            }
            binding.replaceRequest(next, verifiedNetwork = if (event == "newOwner") null else 101)
            if (event == "retry") {
                readsFail = true
                assertFalse(binding.bind(next, 101))
            }
            readsFail = true
            assertEquals(event, event != "cancel", binding.bind(next, 101))
            assertFalse(binding.lost(original, 101))
            binding.replaceRequest(null)
            binding.replaceRequest(null)
            assertEquals(event, if (event == "routeChanged") null else 101, process)
            assertEquals(event, if (event == "routeChanged") 1 else 0, releases)
        }
    }

    @Test
    fun failedSameHandleRefreshDefersOnlyThePreviouslyOwnedRoute() {
        for (throws in listOf(false, true)) {
            for (borrowed in listOf(false, true)) {
                for (replacement in listOf(101, 102, null)) {
                    var process = if (borrowed) 101 else null
                    var failRead = false
                    var binds = 0
                    var releases = 0
                    val binding =
                        NetworkBinding<Int, Any>(
                            bindProcess = { target ->
                                if (target != null && ++binds == 2) {
                                    if (throws) error("refused")
                                    false
                                } else {
                                    if (target == null) releases++
                                    process = target
                                    true
                                }
                            },
                            isUsable = { true },
                            isProcessBound = {
                                if (failRead) {
                                    failRead = false
                                    error("unreadable")
                                }
                                process == it
                            },
                        )
                    val original = Any()
                    val refresh = Any()
                    binding.replaceRequest(original)
                    assertTrue(binding.bind(original, 101))
                    assertEquals(101, binding.claim("invitation"))
                    binding.replaceRequest(refresh, verifiedNetwork = 101)
                    failRead = true
                    assertFalse(binding.bind(refresh, 101))
                    assertEquals(2, binds)
                    assertNull(binding.current())
                    assertNull(binding.claim("late"))
                    assertEquals(0, releases)
                    process = replacement
                    repeat(3) { binding.replaceRequest(null) }
                    val release = !borrowed && replacement == 101
                    assertEquals(if (release) null else replacement, process)
                    assertEquals(if (release) 1 else 0, releases)
                }
            }
        }
    }

    @Test
    fun failedSameHandleRefreshCannotRetireTheNextClaim() {
        val route = PublishedRoute()
        val refresh = Any()
        route.binding.replaceRequest(refresh, verifiedNetwork = route.target)
        route.readable = false
        route.rejectReplacement = true
        assertFalse(route.binding.bind(refresh, route.target))
        route.readable = true
        route.rejectReplacement = false
        assertTrue(route.binding.bind(refresh, route.target))
        assertEquals(route.target, route.binding.claim("refresh"))
        assertFalse(route.binding.lost(route.owner, route.target))
        assertFalse(route.binding.retireIfUnclaimed(refresh))
        assertEquals(route.target, route.binding.currentFor("refresh"))
        assertEquals(0, route.unbinds)
        route.assertRecovered(previousAttempts = 0)
    }

    @Test
    fun secondRefusalAfterRouteChangeCannotReclaimAReusedHandle() {
        val route = PublishedRoute()
        val refresh = Any()
        route.binding.replaceRequest(refresh, verifiedNetwork = route.target)
        route.readable = false
        route.refuseReplacement = true
        assertFalse(route.binding.bind(refresh, route.target))
        route.readable = true
        route.process = TestNetwork(112)
        assertFalse(route.binding.bind(refresh, route.target))
        route.process = route.target
        route.release()
        assertEquals(route.target, route.process)
        assertEquals(0, route.unbinds)
    }

    @Test
    fun confirmedReleaseDoesNotReclaimAHandleAfterCurrentObservedAnotherRoute() {
        val route = PublishedRoute()
        route.process = TestNetwork(112)
        assertNull(route.binding.current())
        route.process = route.target
        route.release()
        assertEquals(route.target, route.process)
        assertEquals(0, route.unbinds)
    }

    @Test
    fun confirmedReleaseRecoversAfterOneUnreadableProcessSnapshot() {
        val route = PublishedRoute()
        route.readable = false
        route.release()
        assertEquals(0, route.unbinds)
        route.assertDetached()
        route.readable = true
        route.assertRecovered(previousAttempts = 0)
    }

    @Test
    fun confirmedReleaseRecoversAfterTheSystemRefusedToUnbind() {
        val route = PublishedRoute()
        route.allowUnbind = false
        route.release()
        assertEquals(1, route.unbinds)
        route.assertDetached()
        route.allowUnbind = true
        route.assertRecovered(previousAttempts = 1)
    }

    @Test
    fun confirmedReleaseDoesNotPollOrRetainOwnershipIndefinitely() {
        val route = PublishedRoute()
        route.allowUnbind = false
        route.release()
        assertEquals(1, route.unbinds)
        route.release()
        assertEquals(2, route.unbinds)
        route.allowUnbind = true
        route.release()
        assertEquals(2, route.unbinds)
        assertEquals(route.target, route.process)
    }

    @Test
    fun confirmedReleaseForgetsOwnershipAsSoonAsTheRouteIsDifferentOrEmpty() {
        for (deferred in listOf(true, false)) {
            for (other in listOf(TestNetwork(112), null)) {
                val route = PublishedRoute()
                if (deferred) {
                    route.readable = false
                    route.release()
                    route.readable = true
                }
                route.process = other
                route.release()
                assertEquals(other, route.process)
                route.process = route.target
                route.release()
                assertEquals(route.target, route.process)
                assertEquals(0, route.unbinds)
            }
        }
    }

    @Test
    fun confirmedReleaseStillOwnsTheEarlierClaimWhenAReplacementThrowsBeforeChangingTheRoute() {
        val route = PublishedRoute()
        route.rejectReplacement = true
        assertFalse(route.binding.bind(route.owner, TestNetwork(112)))
        assertEquals(route.target, route.binding.currentFor("published"))
        route.assertRecovered(previousAttempts = 0)
    }

    @Test
    fun confirmedReleaseCannotDetachANewerSameHandleRequestDuringReadback() {
        val route = PublishedRoute()
        route.readable = false
        route.release()
        route.readable = true
        val next = Any()
        route.onRead = {
            route.onRead = {}
            route.binding.replaceRequest(next)
            assertTrue(route.binding.bind(next, route.target))
            assertEquals(route.target, route.binding.claim("next"))
        }
        route.release()
        assertTrue(route.binding.isCurrent(next))
        assertFalse(route.binding.lost(route.owner, route.target))
        assertFalse(route.binding.retireIfUnclaimed(route.owner))
        assertEquals(route.target, route.binding.currentFor("next"))
        assertEquals(route.target, route.process)
        assertEquals(0, route.unbinds)
        route.release()
        assertNull(route.process)
        assertEquals(1, route.unbinds)
    }

    @Test
    fun confirmedReleaseDropsTheOldCleanupWhenTheSameHandleIsTakenOver() {
        val route = PublishedRoute()
        val next = Any()
        route.allowUnbind = false
        route.binding.replaceRequest(next, preserveClaim = false)
        route.allowUnbind = true
        assertTrue(route.binding.bind(next, route.target))
        assertEquals(route.target, route.binding.claim("next"))
        assertFalse(route.binding.lost(route.owner, route.target))
        assertEquals(1, route.unbinds)
        assertEquals(route.target, route.binding.currentFor("next"))
        route.assertRecovered(previousAttempts = 1)
    }

    private class PublishedRoute {
        val target = TestNetwork(111)
        val owner = Any()
        var process: TestNetwork? = null
        var readable = true
        var allowUnbind = true
        var rejectReplacement = false
        var refuseReplacement = false
        var unbinds = 0
        var onRead: () -> Unit = {}
        val binding =
            NetworkBinding<TestNetwork, Any>(
                bindProcess = { network ->
                    if (rejectReplacement && network != null) throw SecurityException()
                    if (network == null) unbinds++
                    (if (network != null) !refuseReplacement else allowUnbind).also { if (it) process = network }
                },
                isUsable = { true },
                isProcessBound = {
                    check(readable)
                    onRead()
                    process == it
                },
            )

        init {
            binding.replaceRequest(owner)
            assertTrue(binding.bind(owner, target))
            assertEquals(target, binding.claim("published"))
        }

        fun release() {
            binding.replaceRequest(null)
        }

        fun assertDetached() {
            assertEquals(target, process)
            assertNull(binding.currentFor("published"))
            assertNull(binding.current())
            assertNull(binding.claim("late"))
        }

        fun assertRecovered(previousAttempts: Int) {
            release()
            assertNull(process)
            process = target
            release()
            assertEquals(target, process)
            assertEquals(previousAttempts + 1, unbinds)
        }
    }

    @Test
    fun exceptionBeforeChangingAnAlreadyBoundProcessDoesNotOwnItsRoute() {
        val target = TestNetwork(111)
        val owner = Any()
        var process: TestNetwork? = target
        val binding =
            NetworkBinding<TestNetwork, Any>(
                bindProcess = {
                    if (it != null) throw SecurityException("rejected")
                    process = null
                    true
                },
                isUsable = { true },
                isProcessBound = { process == it },
            )
        binding.replaceRequest(owner)
        assertFalse(binding.bind(owner, target))
        assertNull(binding.claim("rejected"))
        binding.replaceRequest(null)
        assertEquals(target, process)
    }

    @Test
    fun replacingTheOwnerDuringProcessReadbackCannotPublishOrUndoTheNewBinding() {
        val first = Any()
        val next = Any()
        val target = TestNetwork(111)
        var process: TestNetwork? = null
        var replace = true
        lateinit var binding: NetworkBinding<TestNetwork, Any>
        binding =
            NetworkBinding(
                bindProcess = {
                    process = it
                    true
                },
                isUsable = { true },
                isProcessBound = {
                    if (process == target && replace) {
                        replace = false
                        binding.replaceRequest(next)
                        assertTrue(binding.bind(next, target))
                        assertEquals(target, binding.claim("next"))
                    }
                    process == it
                },
            )
        binding.replaceRequest(first)
        assertFalse(binding.bind(first, target))
        assertFalse(binding.retireIfUnclaimed(first))
        assertEquals(target, binding.currentFor("next"))
        assertEquals(target, process)
        binding.replaceRequest(null)
        assertNull(process)
    }

    @Test
    fun lossOfAnotherNetworkDoesNotClearCurrentBinding() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(112)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))

        assertFalse(environment.binding.lost(owner, TestNetwork(111)))
        assertSame(network, environment.binding.current())
    }

    @Test
    fun releaseRejectsCallbacksThatArriveAfterUnregistration() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))

        assertSame(owner, environment.binding.replaceRequest(null))
        assertFalse(environment.binding.isCurrent(owner))
        assertFalse(environment.binding.bind(owner, network))
        assertNull(environment.binding.current())
        assertEquals(listOf(network, null), environment.bindings)
    }

    @Test
    fun delayedLossCannotChangeItsOwnerAfterRebindingTheSameNetwork() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))
        environment.binding.claim("old")
        val losses = mutableListOf<String?>()

        environment.binding.lost(owner, network) { affected ->
            assertTrue(environment.binding.bind(owner, network))
            assertSame(network, environment.binding.claim("new"))
            losses += affected
        }
        environment.binding.lost(owner, network) { losses += it }

        assertEquals(listOf("old", "new"), losses)
    }

    @Test
    fun lossAfterProactiveInvalidationIsStillReportedOnce() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))
        environment.binding.claim("discovery")
        environment.liveIds.clear()
        assertNull(environment.binding.current())

        var affected: String? = null
        assertTrue("Async onLost after current() must still notify", environment.binding.lost(owner, TestNetwork(111)) { affected = it })
        assertEquals("discovery", affected)
        assertFalse("Notification is one-shot", environment.binding.lost(owner, TestNetwork(111)))
        assertEquals(listOf(network, null), environment.bindings)
    }

    @Test
    fun invalidatedNetworkOfRetiredRequestIsNotReported() {
        val environment = Environment()
        val owner = Any()
        val network = environment.liveNetwork(111)
        environment.binding.replaceRequest(owner)
        assertTrue(environment.binding.bind(owner, network))
        environment.liveIds.clear()
        assertNull(environment.binding.current())
        val next = Any()
        environment.binding.replaceRequest(next)

        assertFalse(environment.binding.lost(owner, network))
        assertFalse(environment.binding.lost(next, network))
    }

    private data class TestNetwork(
        val id: Int,
    )

    private class Environment {
        val liveIds = mutableSetOf<Int>()
        val bindings = mutableListOf<TestNetwork?>()
        var allowBinding = true
        val binding =
            NetworkBinding<TestNetwork, Any>(
                bindProcess = { network ->
                    if (network != null && !allowBinding) {
                        false
                    } else {
                        bindings += network
                        true
                    }
                },
                isUsable = { it.id in liveIds },
            )

        fun liveNetwork(id: Int): TestNetwork = TestNetwork(id).also { liveIds += id }
    }
}
