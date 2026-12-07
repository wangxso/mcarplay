package com.mcarplay.app.bt

import com.mcarplay.app.shizuku.Shell
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.Closeable
import java.util.UUID

class BmwSdpSlotPromoterTest {
    @Before
    fun confirmAdjustment() = BmwSdpSlotPromoter.confirm()

    @After
    fun clearAdjustment() = BmwSdpSlotPromoter.clearConfirmation()

    @Test
    fun doesNotStopServicesWithoutConfirmation() {
        BmwSdpSlotPromoter.clearConfirmation()
        val commands = mutableListOf<String>()
        val promoter =
            BmwSdpSlotPromoter(
                isShizukuReady = { true },
                log = {},
                runAsync = { _, task -> task() },
                execShell = { command ->
                    commands += command
                    Shell.Result(0, "")
                },
            )
        promoter.promoteIfNeeded(1, "BMW TEST", { true })
        assertTrue(commands.isEmpty())
    }

    @Test
    fun retiredListenerNeverStopsServices() {
        val tasks = mutableListOf<() -> Unit>()
        val commands = mutableListOf<String>()
        val promoter =
            BmwSdpSlotPromoter(
                isShizukuReady = { true },
                log = {},
                runAsync = { _, task -> tasks += task },
                execShell = { command ->
                    commands += command
                    Shell.Result(0, "")
                },
            )
        promoter.promoteIfNeeded(2, "BMW TEST", { false })
        tasks.single()()
        assertTrue(commands.isEmpty())
    }

    @Test
    fun shizukuCanBecomeReadyWithinTheSameRegistration() {
        var ready = false
        val commands = mutableListOf<String>()
        val promoter =
            BmwSdpSlotPromoter(
                isShizukuReady = { ready },
                log = {},
                runAsync = { _, task -> task() },
                execShell = { command ->
                    commands += command
                    Shell.Result(0, "")
                },
            )
        promoter.promoteIfNeeded(1, "BMW TEST", { true })
        ready = true
        promoter.promoteIfNeeded(1, "BMW TEST", { true })
        assertEquals(3, commands.size)
    }

    @Test
    fun mguCachesCarPlayServicesAfterContendersRestart() {
        val contenders =
            linkedMapOf(
                "com.xiaomi.mi_connect_service" to (17..19).map { UUID(0, it.toLong()) },
                "com.milink.service" to (20..21).map { UUID(0, it.toLong()) },
                "com.google.android.gms" to (22..23).map { UUID(0, it.toLong()) },
            )
        val advertised = (0L..16L).map { UUID(0, it) }.toMutableList()
        advertised += contenders.values.flatten()
        val required = listOf(PhoneSdpRecords.IPHONE_IAP2_UUID, PhoneSdpRecords.IPHONE_CARPLAY_UUID)
        PhoneSdpRecords
            .open { _, uuid ->
                advertised += uuid
                Closeable { advertised.remove(uuid) }
            }.use {
                assertTrue(required.none { it in advertised.take(20) })
                val promoter =
                    BmwSdpSlotPromoter(
                        isShizukuReady = { true },
                        log = {},
                        runAsync = { _, task -> task() },
                        execShell = { command ->
                            val records = contenders.getValue(command.removePrefix("am force-stop "))
                            advertised.removeAll(records)
                            advertised.addAll(records)
                            Shell.Result(0, "")
                        },
                    )

                promoter.promoteIfNeeded(epoch = 1, targetName = "BMW TEST", isCurrent = { true })

                assertEquals(required, advertised.take(20).filter { it in required })
            }
    }

    @Test
    fun matchesOnlyBmwAndMiniTargetNames() {
        assertTrue(BmwSdpSlotPromoter.isBmwTarget("BMW TEST"))
        assertTrue(BmwSdpSlotPromoter.isBmwTarget("bmw test"))
        assertFalse(BmwSdpSlotPromoter.isBmwTarget("MINI 12345"))
        assertFalse(BmwSdpSlotPromoter.isBmwTarget("VW BT 7094"))
        assertFalse(BmwSdpSlotPromoter.isBmwTarget("Audi MMI 3315"))
        assertFalse(BmwSdpSlotPromoter.isBmwTarget(null))
        assertFalse(BmwSdpSlotPromoter.isBmwTarget("   "))
    }

    @Test
    fun skipsNonBmwTargetsWithoutRunningShell() {
        val commands = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val promoter =
            BmwSdpSlotPromoter(
                isShizukuReady = { true },
                log = logs::add,
                runAsync = { _, task -> task() },
                execShell = { cmd ->
                    commands += cmd
                    Shell.Result(0, "")
                },
            )
        promoter.promoteIfNeeded(epoch = 1L, targetName = "VW BT 7094", isCurrent = { true })
        promoter.promoteIfNeeded(epoch = 2L, targetName = null, isCurrent = { true })
        assertTrue(commands.isEmpty())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun logsAndSkipsWhenShizukuNotReady() {
        val commands = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val promoter =
            BmwSdpSlotPromoter(
                isShizukuReady = { false },
                log = logs::add,
                runAsync = { _, task -> task() },
                execShell = { cmd ->
                    commands += cmd
                    Shell.Result(0, "")
                },
            )
        promoter.promoteIfNeeded(epoch = 1L, targetName = "BMW TEST", isCurrent = { true })
        assertTrue(commands.isEmpty())
        assertEquals(1, logs.size)
        assertTrue(logs[0].contains("Shizuku 未就绪"))
    }

    @Test
    fun forceStopsContenderPackagesOncePerEpochForBmwTarget() {
        val commands = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val promoter =
            BmwSdpSlotPromoter(
                isShizukuReady = { true },
                log = logs::add,
                runAsync = { _, task -> task() },
                execShell = { cmd ->
                    commands += cmd
                    Shell.Result(0, "")
                },
            )
        promoter.promoteIfNeeded(epoch = 1L, targetName = "BMW TEST", isCurrent = { true })
        // 同 epoch 重复调用不再执行
        promoter.promoteIfNeeded(epoch = 1L, targetName = "BMW TEST", isCurrent = { true })
        assertEquals(
            listOf(
                "am force-stop com.xiaomi.mi_connect_service",
                "am force-stop com.milink.service",
                "am force-stop com.google.android.gms",
            ),
            commands,
        )
        assertEquals(1, logs.size)
        assertTrue(logs[0].contains("3/3"))

        // 新 epoch 需要再次确认
        BmwSdpSlotPromoter.confirm()
        promoter.promoteIfNeeded(epoch = 2L, targetName = "BMW TEST", isCurrent = { true })
        assertEquals(6, commands.size)
    }
}
