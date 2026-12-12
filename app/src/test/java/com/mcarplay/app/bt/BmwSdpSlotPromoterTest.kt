package com.mcarplay.app.bt

import com.mcarplay.app.shizuku.Shell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.UUID

class BmwSdpSlotPromoterTest {
    private val target = TargetDevicePrefs.Target("02:00:00:00:00:AA", "My car")

    @Test
    fun missingConfirmationOrDifferentTargetDoesNotRunShell() {
        val commands = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val promoter =
            BmwSdpSlotPromoter(
                isShizukuReady = { true },
                log = logs::add,
                runAsync = { _, task -> task() },
                execShell = { command ->
                    commands += command
                    Shell.Result(0, "")
                },
            )

        promoter.promoteIfConfirmed(null, { target }) { true }
        promoter.promoteIfConfirmed("02:00:00:00:00:BB", { target }) { true }
        promoter.promoteIfConfirmed(target.address, { null }) { true }

        assertTrue(commands.isEmpty())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun repeatedConfirmationDoesNotForceStopTheSameTargetServicesAgainInOneProcess() {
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

        promoter.promoteIfConfirmed(target.address, { target }) { true }
        promoter.promoteIfConfirmed(target.address.lowercase(), { target }) { true }

        assertEquals(
            listOf(
                "am force-stop com.xiaomi.mi_connect_service",
                "am force-stop com.milink.service",
                "am force-stop com.google.android.gms",
            ),
            commands,
        )
    }

    @Test
    fun targetSwitchOrListenerRetirementCancelsQueuedAdjustment() {
        val commands = mutableListOf<String>()
        val tasks = mutableListOf<() -> Unit>()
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
        var selected = target
        var current = true

        promoter.promoteIfConfirmed(target.address, { selected }) { current }
        selected = target.copy(address = "02:00:00:00:00:BB")
        tasks.removeAt(0)()

        selected = target
        promoter.promoteIfConfirmed(target.address, { selected }) { current }
        current = false
        tasks.removeAt(0)()

        assertTrue(commands.isEmpty())
    }

    @Test
    fun adjustmentRechecksTargetAndConnectionBetweenCommands() {
        for (switchTarget in listOf(false, true)) {
            val commands = mutableListOf<String>()
            var selected = target
            var current = true
            val promoter =
                BmwSdpSlotPromoter(
                    isShizukuReady = { true },
                    log = {},
                    runAsync = { _, task -> task() },
                    execShell = { command ->
                        commands += command
                        if (switchTarget) {
                            selected = target.copy(address = "02:00:00:00:00:BB")
                        } else {
                            current = false
                        }
                        Shell.Result(0, "")
                    },
                )

            promoter.promoteIfConfirmed(target.address, { selected }) { current }

            assertEquals(listOf("am force-stop com.xiaomi.mi_connect_service"), commands)
        }
    }

    @Test
    fun skipsWhenShizukuIsUnavailable() {
        val logs = mutableListOf<String>()
        val promoter =
            BmwSdpSlotPromoter(
                isShizukuReady = { false },
                log = logs::add,
                runAsync = { _, _ -> error("Adjustment should not be queued") },
            )

        promoter.promoteIfConfirmed(target.address, { target }) { true }

        assertTrue(logs.single().contains("Shizuku 未就绪"))
    }

    @Test
    fun idrive8CachesCarPlayServicesAfterContendersRestart() {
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

                promoter.promoteIfConfirmed(target.address, { target }) { true }

                assertEquals(required, advertised.take(20).filter { it in required })
            }
    }
}
