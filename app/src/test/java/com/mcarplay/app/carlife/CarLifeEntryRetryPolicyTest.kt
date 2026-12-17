package com.mcarplay.app.carlife

import org.junit.Assert.assertEquals
import org.junit.Test

/** 锁屏/Doze 下 CarWith 入口请求门槛的纯策略覆盖。 */
class CarLifeEntryRetryPolicyTest {
    private val lockedDoze =
        EntryPowerState(
            interactive = false,
            keyguardLocked = true,
            deviceIdle = true,
        )
    private val unlocked =
        EntryPowerState(
            interactive = true,
            keyguardLocked = false,
            deviceIdle = false,
        )

    @Test
    fun lockedDozeDefersUntilUnlockAndDozeExitThenRequestsOnlyOnce() {
        val policy = CarLifeEntryRetryPolicy(minRetryIntervalMs = 1_000L)

        assertEquals(CarLifeEntryRetryPolicy.Decision.DEFER, policy.onEntryNeeded(0, lockedDoze))
        assertEquals(CarLifeEntryRetryPolicy.Decision.IGNORE, policy.onEntryNeeded(100, lockedDoze))
        assertEquals(
            "Screen on while still locked must not request",
            CarLifeEntryRetryPolicy.Decision.IGNORE,
            policy.onPowerStateChanged(200, lockedDoze.copy(interactive = true)),
        )
        assertEquals(
            "Unlocked while still in Doze must not request",
            CarLifeEntryRetryPolicy.Decision.IGNORE,
            policy.onPowerStateChanged(300, lockedDoze.copy(interactive = true, keyguardLocked = false)),
        )
        assertEquals(
            "Leaving Doze with an unlocked screen releases the deferred request",
            CarLifeEntryRetryPolicy.Decision.REQUEST,
            policy.onPowerStateChanged(400, unlocked),
        )
        repeat(4) { index ->
            assertEquals(
                CarLifeEntryRetryPolicy.Decision.IGNORE,
                policy.onPowerStateChanged(500L + index, unlocked),
            )
        }
        assertEquals(CarLifeEntryRetryPolicy.Decision.IGNORE, policy.onEntryNeeded(900, unlocked))
    }

    @Test
    fun initialUnlockedEntryRequestsOnceAndIgnoresWakeEvents() {
        val policy = CarLifeEntryRetryPolicy()

        assertEquals(CarLifeEntryRetryPolicy.Decision.REQUEST, policy.onEntryNeeded(0, unlocked))
        assertEquals(CarLifeEntryRetryPolicy.Decision.IGNORE, policy.onEntryNeeded(100, unlocked))
        assertEquals(CarLifeEntryRetryPolicy.Decision.IGNORE, policy.onPowerStateChanged(200, unlocked))
    }

    @Test
    fun portsConnectedClearsDeferredWithoutBlockingAttachedFallbackRequest() {
        val policy = CarLifeEntryRetryPolicy()

        assertEquals(CarLifeEntryRetryPolicy.Decision.DEFER, policy.onEntryNeeded(0, lockedDoze))
        policy.onPortsConnected()
        assertEquals(
            "A wake after ports connected must not replay the stale deferred request",
            CarLifeEntryRetryPolicy.Decision.IGNORE,
            policy.onPowerStateChanged(100, unlocked),
        )
        assertEquals(
            "Attached sessions may still request the entry once without video",
            CarLifeEntryRetryPolicy.Decision.REQUEST,
            policy.onEntryNeeded(200, unlocked),
        )
        assertEquals(CarLifeEntryRetryPolicy.Decision.IGNORE, policy.onEntryNeeded(300, unlocked))
    }

    @Test
    fun retryAfterLockIsThrottledAndBoundedPerSession() {
        val policy = CarLifeEntryRetryPolicy(minRetryIntervalMs = 1_000L)

        assertEquals(CarLifeEntryRetryPolicy.Decision.REQUEST, policy.onEntryNeeded(0, unlocked))
        assertEquals(CarLifeEntryRetryPolicy.Decision.IGNORE, policy.onPowerStateChanged(100, lockedDoze))
        assertEquals(
            "Unlock inside the throttle window must not relaunch CarWith",
            CarLifeEntryRetryPolicy.Decision.IGNORE,
            policy.onPowerStateChanged(200, unlocked),
        )
        assertEquals(
            "A new ready transition after the throttle may retry once",
            CarLifeEntryRetryPolicy.Decision.REQUEST,
            policy.onPowerStateChanged(1_000, unlocked),
        )
        assertEquals(CarLifeEntryRetryPolicy.Decision.IGNORE, policy.onPowerStateChanged(2_000, lockedDoze))
        assertEquals(
            "Per-session request budget stops further launches",
            CarLifeEntryRetryPolicy.Decision.IGNORE,
            policy.onPowerStateChanged(10_000, unlocked),
        )
    }

    @Test
    fun finishStopsAllFutureRequests() {
        val policy = CarLifeEntryRetryPolicy()

        assertEquals(CarLifeEntryRetryPolicy.Decision.DEFER, policy.onEntryNeeded(0, lockedDoze))
        policy.finish()
        assertEquals(CarLifeEntryRetryPolicy.Decision.IGNORE, policy.onPowerStateChanged(100, unlocked))
        assertEquals(CarLifeEntryRetryPolicy.Decision.IGNORE, policy.onEntryNeeded(200, unlocked))
    }
}
