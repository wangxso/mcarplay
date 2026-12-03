package com.mcarplay.app.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeNightModeRelayTest {
    @Test
    fun waitsForVideoAndNeverRepeatsTheSameValue() {
        var ready = false
        val sent = mutableListOf<Boolean>()
        val logs = mutableListOf<String>()
        val relay =
            CarLifeNightModeRelay(
                ready = { ready },
                send = {
                    sent += it
                    true
                },
                log = { logs += it },
            )

        relay.observe(true)
        assertTrue(sent.isEmpty())
        assertEquals(listOf("CARLIFE: 记录车机日夜模式=夜间，CarWith 视频未就绪，等待同步"), logs)

        relay.observe(true)
        ready = true
        relay.onVideoReady()
        relay.onVideoReady()
        relay.observe(true)
        assertEquals(listOf(true), sent)
        assertEquals("CARLIFE: 车机日夜模式=夜间 → 主题切换 0x18078 已发送（未等画面回执）", logs.last())

        relay.observe(false)
        relay.observe(false)
        assertEquals(listOf(true, false), sent)
    }

    @Test
    fun failureKeepsOriginalAppearanceAndIsNotRetriedForTheSameValue() {
        val sent = mutableListOf<Boolean>()
        val logs = mutableListOf<String>()
        val relay =
            CarLifeNightModeRelay(
                ready = { true },
                send = {
                    sent += it
                    false
                },
                log = { logs += it },
            )

        relay.observe(true)
        relay.observe(true)
        relay.onVideoReady()
        assertEquals(listOf(true), sent)
        assertEquals(
            listOf("CARLIFE: 车机日夜模式=夜间 → 主题切换 0x18078 发送失败，CarWith 外观保持原状"),
            logs,
        )

        relay.observe(false)
        assertEquals(listOf(true, false), sent)
    }

    @Test
    fun aReplacementCarLifeSessionReceivesTheSameCurrentModeAgain() {
        val sent = mutableListOf<Boolean>()
        val first =
            CarLifeNightModeRelay(
                ready = { true },
                send = {
                    sent += it
                    true
                },
                log = {},
            )
        val second =
            CarLifeNightModeRelay(
                ready = { true },
                send = {
                    sent += it
                    true
                },
                log = {},
            )

        first.observe(true)
        second.observe(true)
        assertEquals(listOf(true, true), sent)
    }
}
