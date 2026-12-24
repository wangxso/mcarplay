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
