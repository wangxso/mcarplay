package com.mcarplay.app.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionInternetSnapshotStoreTest {
    @Test
    fun oldSessionTokenCannotClearNewSnapshotAndMatchingTokenDoes() {
        var storedPreference = InternetNetwork.PHONE
        var storedTemporary = false
        var liveReady = true
        val store =
            SessionInternetSnapshotStore(
                storedPreference = { storedPreference },
                storedTemporaryWifiJoin = { storedTemporary },
                liveShizukuReady = { liveReady },
            )

        store.startSession(
            token = "attempt-old",
            rawPreference = InternetNetwork.AUTO,
            shizukuReadyAtStart = true,
            temporaryWifiJoinEnabled = false,
        )
        storedPreference = InternetNetwork.CAR
        storedTemporary = true
        liveReady = false
        store.startSession(
            token = "attempt-new",
            rawPreference = InternetNetwork.PHONE,
            shizukuReadyAtStart = false,
            temporaryWifiJoinEnabled = true,
        )

        // 旧轮迟到的 teardown 回调携带旧 token，不得清掉新会话快照。
        store.clearForSession("attempt-old")
        val current = store.current()
        assertNotNull(current)
        assertEquals("attempt-new", current?.sessionToken)
        assertEquals(InternetNetwork.PHONE, store.rawPreference())
        assertEquals(InternetNetwork.PHONE, store.effectivePreference())
        assertFalse(store.policyShizukuReady())
        assertTrue(store.temporaryWifiJoinEnabled())

        store.clearForSession("attempt-new")
        assertNull(store.current())
        assertEquals(InternetNetwork.CAR, store.rawPreference())
        assertEquals(InternetNetwork.CAR, store.effectivePreference())
        assertFalse(store.policyShizukuReady())
        assertTrue(store.temporaryWifiJoinEnabled())
    }

    @Test
    fun phoneSpecifierFirstFreezesForSessionAndFollowsLiveValueAfterTeardown() {
        var storedSpecifierFirst = false
        val store =
            SessionInternetSnapshotStore(
                storedPreference = { InternetNetwork.PHONE },
                storedTemporaryWifiJoin = { false },
                liveShizukuReady = { false },
                storedPhoneSpecifierFirst = { storedSpecifierFirst },
            )

        store.startSession(
            token = "attempt-specifier",
            rawPreference = InternetNetwork.PHONE,
            shizukuReadyAtStart = false,
            temporaryWifiJoinEnabled = false,
            phoneSpecifierFirstEnabled = true,
        )
        // 会话中关闭开关：本轮仍按开启执行，下一次连接才回落到默认顺序。
        storedSpecifierFirst = false
        assertTrue(store.phoneSpecifierFirstEnabled())

        store.clearCurrent()
        assertFalse(store.phoneSpecifierFirstEnabled())

        store.startSession(
            token = "attempt-default",
            rawPreference = InternetNetwork.PHONE,
            shizukuReadyAtStart = false,
            temporaryWifiJoinEnabled = false,
            phoneSpecifierFirstEnabled = false,
        )
        storedSpecifierFirst = true
        assertFalse("会话中开启也只影响下次连接", store.phoneSpecifierFirstEnabled())
    }

    @Test
    fun autoPreferenceAndTemporarySwitchFreezeForCurrentSessionThenFollowLiveValues() {
        var storedPreference = InternetNetwork.AUTO
        var storedTemporary = true
        var liveReady = true
        val store =
            SessionInternetSnapshotStore(
                storedPreference = { storedPreference },
                storedTemporaryWifiJoin = { storedTemporary },
                liveShizukuReady = { liveReady },
            )

        store.startSession(
            token = "attempt-1",
            rawPreference = InternetNetwork.AUTO,
            shizukuReadyAtStart = true,
            temporaryWifiJoinEnabled = true,
        )
        // 会话中切换偏好、实验开关和 Shizuku 状态，当前会话快照保持不变。
        storedPreference = InternetNetwork.CAR
        storedTemporary = false
        liveReady = false
        assertEquals(InternetNetwork.AUTO, store.rawPreference())
        assertEquals(InternetNetwork.PHONE, store.effectivePreference())
        assertTrue(store.policyShizukuReady())
        assertTrue(store.temporaryWifiJoinEnabled())

        // teardown 后回到实时值；下一次 startSession 再冻结新的开关。
        store.clearCurrent()
        assertNull(store.current())
        assertEquals(InternetNetwork.CAR, store.rawPreference())
        assertEquals(InternetNetwork.CAR, store.effectivePreference())
        assertFalse(store.policyShizukuReady())
        assertFalse(store.temporaryWifiJoinEnabled())

        storedPreference = InternetNetwork.AUTO
        liveReady = false
        store.startSession(
            token = "attempt-2",
            rawPreference = InternetNetwork.AUTO,
            shizukuReadyAtStart = false,
            temporaryWifiJoinEnabled = false,
        )
        liveReady = true
        storedTemporary = true
        assertEquals(InternetNetwork.AUTO, store.rawPreference())
        assertEquals(InternetNetwork.CAR, store.effectivePreference())
        assertFalse(store.policyShizukuReady())
        assertFalse(store.temporaryWifiJoinEnabled())
    }
}
