package com.mcarplay.app.compat

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.iap2.MfiLengthMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * C3-3：实例作用域兼容记忆的命名空间、失效、预算、迁移与故障矩阵。
 *
 * 关键约束：只有本机绑定派生的强实例才允许跨会话持久化；同型号同固件的两台车机必须
 * 各自取回自己的结果；蓝牙/隧道/音频与不同策略项之间不能互相继承结论。
 */
class CompatibilityMemoryTest {
    private val baseline = listOf(20, 32, 16)

    private fun instance(seed: String): String =
        "rx1_" +
            seed
                .toByteArray(Charsets.UTF_8)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                .padEnd(40, '0')
                .take(40)

    private fun namespace(
        seed: String,
        firmware: String = "1.0",
        channel: CompatibilityMemory.Channel = CompatibilityMemory.Channel.IAP2_TUNNEL,
    ): CompatibilityMemory.Namespace = namespaceFor(instance(seed), firmware, channel)

    private fun namespaceFor(
        instanceKey: String,
        firmware: String = "1.0",
        channel: CompatibilityMemory.Channel = CompatibilityMemory.Channel.IAP2_TUNNEL,
    ): CompatibilityMemory.Namespace =
        CompatibilityMemory.namespace(
            instance = instanceKey,
            firmware = firmware,
            channel = channel,
            item = CompatibilityMemory.Item.MFI_CHALLENGE_LENGTH,
        )!!

    @Test
    fun onlyBindingDerivedInstancesAreStrong() {
        listOf(
            null,
            "",
            "   ",
            "unknown",
            "tunnel",
            "unknown tunnel",
            "Audi_MMI_3315 AUDI 5163 DELPHI tunnel",
            "rx1_",
            "rx1_tunnel",
            "rx1_" + "g".repeat(40),
            "mfi2_x",
            "mfi2_" + "a".repeat(63),
        ).forEach {
            assertNull("weak or malformed identity must not persist: '$it'", CompatibilityMemory.strongInstance(it))
        }
        assertEquals(
            "rx1_0123456789abcdef0123456789abcdef01234567",
            CompatibilityMemory.strongInstance("RX1_0123456789ABCDEF0123456789ABCDEF01234567")?.value,
        )
        assertEquals(
            "mfi2_" + "a".repeat(64),
            CompatibilityMemory.strongInstance("mfi2_" + "A".repeat(64))?.value,
        )
        assertNull(
            CompatibilityMemory.namespace(
                instance = null,
                firmware = "1.0",
                channel = CompatibilityMemory.Channel.IAP2_TUNNEL,
                item = CompatibilityMemory.Item.MFI_CHALLENGE_LENGTH,
            ),
        )
    }

    /**
     * 两台同型号同固件（firmware 相同）的实例交替重连，必须各自取回自己的结论。
     * 旧隧道键只用 0x1D01 名称/型号/厂商，无法区分这两台设备。
     */
    @Test
    fun sameModelSameFirmwareInstancesKeepSeparateResultsAcrossReconnects() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val first = namespace("instance-a")
        val second = namespace("instance-b")

        CompatibilityMemory.record(
            context,
            first,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
            nowMs = 1_000,
        )
        CompatibilityMemory.record(
            context,
            second,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            20,
            nowMs = 1_000,
        )

        repeat(3) {
            assertEquals(MfiLengthMemory.Entry(succeeded = 32), CompatibilityMemory.load(context, first, nowMs = 2_000))
            assertEquals(MfiLengthMemory.Entry(succeeded = 20), CompatibilityMemory.load(context, second, nowMs = 2_000))
        }
        assertEquals(2, values.keys.count { it.startsWith(CompatibilityMemory.PREFIX) })
    }

    @Test
    fun bluetoothAndTunnelConclusionsAreIsolated() {
        val lesson = "shared instance"
        val bluetooth = namespace(lesson, channel = CompatibilityMemory.Channel.BLUETOOTH)
        val tunnel = namespace(lesson, channel = CompatibilityMemory.Channel.IAP2_TUNNEL)
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)

        CompatibilityMemory.record(
            context,
            bluetooth,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            20,
            nowMs = 1_000,
        )

        assertEquals(MfiLengthMemory.Entry(succeeded = 20), CompatibilityMemory.load(context, bluetooth, nowMs = 2_000))
        assertEquals(
            "隧道不能继承蓝牙结论",
            MfiLengthMemory.Entry(),
            CompatibilityMemory.load(context, tunnel, nowMs = 2_000),
        )

        CompatibilityMemory.record(
            context,
            tunnel,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
            nowMs = 1_100,
        )
        assertEquals(MfiLengthMemory.Entry(succeeded = 20), CompatibilityMemory.load(context, bluetooth, nowMs = 2_000))
        assertEquals(MfiLengthMemory.Entry(succeeded = 32), CompatibilityMemory.load(context, tunnel, nowMs = 2_000))
    }

    @Test
    fun ttlExpiryInvalidatesAndRemovesTheEntry() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val target = namespace("ttl")

        CompatibilityMemory.record(
            context,
            target,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
            nowMs = 1_000,
        )
        assertEquals(
            "TTL 边界内仍有效",
            MfiLengthMemory.Entry(succeeded = 32),
            CompatibilityMemory.load(context, target, nowMs = 1_000 + CompatibilityMemory.DEFAULT_TTL_MS),
        )
        assertEquals(
            "超过 TTL 必须失效",
            MfiLengthMemory.Entry(),
            CompatibilityMemory.load(context, target, nowMs = 1_001 + CompatibilityMemory.DEFAULT_TTL_MS),
        )
        assertTrue("过期条目应被移除", values.keys.none { it.startsWith(CompatibilityMemory.PREFIX) })
    }

    @Test
    fun firmwareChangeDoesNotReuseTheOldConclusion() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val oldFirmware = namespace("firmware", firmware = "1.2.4")
        val newFirmware = namespace("firmware", firmware = "1.2.5")

        CompatibilityMemory.record(
            context,
            oldFirmware,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
            nowMs = 1_000,
        )
        assertEquals(MfiLengthMemory.Entry(succeeded = 32), CompatibilityMemory.load(context, oldFirmware, nowMs = 2_000))
        assertEquals(
            "固件变化后不得沿用旧记忆",
            MfiLengthMemory.Entry(),
            CompatibilityMemory.load(context, newFirmware, nowMs = 2_000),
        )
    }

    @Test
    fun schemaUpgradeInvalidatesUnreadableRecords() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val target = namespace("schema")
        values[CompatibilityMemory.storageKey(target)] = "v=0\u001fat=1000\u001fok=32"

        assertEquals(MfiLengthMemory.Entry(), CompatibilityMemory.load(context, target, nowMs = 2_000))
        assertTrue("不兼容记录应被移除", values.keys.none { it.startsWith(CompatibilityMemory.PREFIX) })
    }

    @Test
    fun manualResetTargetsOneScopeInstanceOrEverything() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val firstTunnel = namespace("reset-a")
        val firstBluetooth = namespace("reset-a", channel = CompatibilityMemory.Channel.BLUETOOTH)
        val secondTunnel = namespace("reset-b")

        listOf(firstTunnel, firstBluetooth, secondTunnel).forEach { target ->
            CompatibilityMemory.record(
                context,
                target,
                MfiLengthMemory.Entry(),
                CompatibilityMemory.Outcome.SUCCESS,
                32,
                nowMs = 1_000,
            )
        }

        CompatibilityMemory.reset(context, firstTunnel)
        assertEquals(MfiLengthMemory.Entry(), CompatibilityMemory.load(context, firstTunnel, nowMs = 2_000))
        assertEquals(MfiLengthMemory.Entry(succeeded = 32), CompatibilityMemory.load(context, firstBluetooth, nowMs = 2_000))
        assertEquals(MfiLengthMemory.Entry(succeeded = 32), CompatibilityMemory.load(context, secondTunnel, nowMs = 2_000))

        CompatibilityMemory.resetInstance(context, instance("reset-a"))
        assertEquals(MfiLengthMemory.Entry(), CompatibilityMemory.load(context, firstBluetooth, nowMs = 2_000))
        assertEquals(
            "其他实例不受影响",
            MfiLengthMemory.Entry(succeeded = 32),
            CompatibilityMemory.load(context, secondTunnel, nowMs = 2_000),
        )

        CompatibilityMemory.resetAll(context)
        assertEquals(MfiLengthMemory.Entry(), CompatibilityMemory.load(context, secondTunnel, nowMs = 2_000))
        assertTrue(values.keys.none { it.startsWith(CompatibilityMemory.PREFIX) })
    }

    /** 故障矩阵：明确拒绝、静默超时和成功可归因；普通网络失败与取消不写入。 */
    @Test
    fun failureMatrixWritesOnlyAttributableOutcomes() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)

        fun recordOutcome(
            seed: String,
            outcome: CompatibilityMemory.Outcome,
            length: Int,
        ): MfiLengthMemory.Entry {
            val target = namespace(seed)
            val updated =
                CompatibilityMemory.record(
                    context,
                    target,
                    MfiLengthMemory.Entry(),
                    outcome,
                    length,
                    nowMs = 1_000,
                )
            assertEquals("可归因结果必须落盘", updated, CompatibilityMemory.load(context, target, nowMs = 2_000))
            return updated
        }

        assertEquals(
            MfiLengthMemory.Entry(),
            CompatibilityMemory.applyOutcome(
                MfiLengthMemory.Entry(),
                CompatibilityMemory.Outcome.NETWORK_FAILURE,
                20,
            ),
        )
        assertEquals(
            "取消不改变已有当轮记忆",
            MfiLengthMemory.Entry(succeeded = 20),
            CompatibilityMemory.applyOutcome(
                MfiLengthMemory.Entry(succeeded = 20),
                CompatibilityMemory.Outcome.CANCELLED,
                20,
            ),
        )

        val silent = recordOutcome("strict-silent", CompatibilityMemory.Outcome.SILENT, 20)
        assertEquals(MfiLengthMemory.Entry(silent = setOf(20)), silent)
        val rejected = recordOutcome("strict-reject", CompatibilityMemory.Outcome.EXPLICIT_REJECT, 20)
        assertEquals(MfiLengthMemory.Entry(rejected = setOf(20)), rejected)
        val success = recordOutcome("strict-success", CompatibilityMemory.Outcome.SUCCESS, 20)
        assertEquals(MfiLengthMemory.Entry(succeeded = 20), success)

        listOf("network-failure", "cancelled").forEach { seed ->
            val target = namespace(seed)
            CompatibilityMemory.record(
                context,
                target,
                MfiLengthMemory.Entry(),
                if (seed == "cancelled") {
                    CompatibilityMemory.Outcome.CANCELLED
                } else {
                    CompatibilityMemory.Outcome.NETWORK_FAILURE
                },
                20,
                nowMs = 1_000,
            )
            assertEquals(MfiLengthMemory.Entry(), CompatibilityMemory.load(context, target, nowMs = 2_000))
        }
    }

    @Test
    fun weakIdentityUsesRoundResultWithoutPersisting() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val weak =
            CompatibilityMemory.namespace(
                instance = null,
                firmware = "1.0",
                channel = CompatibilityMemory.Channel.IAP2_TUNNEL,
                item = CompatibilityMemory.Item.MFI_CHALLENGE_LENGTH,
            )
        assertNull("弱身份没有可持久化命名空间", weak)

        val round =
            CompatibilityMemory.record(
                context,
                weak,
                MfiLengthMemory.Entry(),
                CompatibilityMemory.Outcome.SUCCESS,
                20,
                nowMs = 1_000,
            )
        assertEquals(MfiLengthMemory.Entry(succeeded = 20), round)
        assertTrue("弱身份不得写 SharedPreferences", values.keys.none { it.startsWith(CompatibilityMemory.PREFIX) })

        val (entry, order) = CompatibilityMemory.beginAttempts(context, weak, round, baseline, nowMs = 2_000)
        assertEquals(MfiLengthMemory.Entry(succeeded = 20), entry)
        assertEquals(listOf(20, 32, 16), order)
    }

    @Test
    fun probeBudgetBoundsAttemptsPerRound() {
        val (_, bounded) =
            CompatibilityMemory.beginAttempts(
                context = null,
                namespace = null,
                current = MfiLengthMemory.Entry(),
                baseline = listOf(20, 32, 16, 15),
                budget = 2,
            )
        assertEquals(listOf(20, 32), bounded)

        val (_, unbounded) =
            CompatibilityMemory.beginAttempts(
                context = null,
                namespace = null,
                current = MfiLengthMemory.Entry(),
                baseline = listOf(20, 32, 16, 15),
                budget = 0,
            )
        assertEquals(listOf(20, 32, 16, 15), unbounded)
    }

    @Test
    fun persistedRotationCursorSurvivesReconnect() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val target = namespace("rotation")

        baseline.forEach { length ->
            CompatibilityMemory.record(
                context,
                target,
                CompatibilityMemory.load(context, target, nowMs = 1_000),
                CompatibilityMemory.Outcome.SILENT,
                length,
                nowMs = 1_000,
            )
        }

        val first = CompatibilityMemory.beginAttempts(context, target, MfiLengthMemory.Entry(), baseline, nowMs = 2_000).second.first()
        val second = CompatibilityMemory.beginAttempts(context, target, MfiLengthMemory.Entry(), baseline, nowMs = 3_000).second.first()
        assertEquals("全静默后跨连接轮换首试档位", listOf(32, 16), listOf(first, second))
    }

    @Test
    fun boundedStoragePrunesTheOldestEntry() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val targets = (0..CompatibilityMemory.DEFAULT_MAX_ENTRIES).map { namespace("bounded-$it") }

        targets.forEachIndexed { index, target ->
            CompatibilityMemory.record(
                context,
                target,
                MfiLengthMemory.Entry(),
                CompatibilityMemory.Outcome.SUCCESS,
                32,
                nowMs = index.toLong(),
            )
        }

        assertEquals(
            CompatibilityMemory.DEFAULT_MAX_ENTRIES,
            values.keys.count { it.startsWith(CompatibilityMemory.PREFIX) },
        )
        assertNull("最旧条目应被淘汰", values[CompatibilityMemory.storageKey(targets.first())])
        assertTrue(values[CompatibilityMemory.storageKey(targets.last())] != null)
    }

    @Test
    fun storageBoundAlsoEvictsUndecodableRecords() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        repeat(CompatibilityMemory.DEFAULT_MAX_ENTRIES) { index ->
            CompatibilityMemory.record(
                context,
                namespace("valid-$index"),
                MfiLengthMemory.Entry(),
                CompatibilityMemory.Outcome.SUCCESS,
                32,
                nowMs = index.toLong(),
            )
        }
        val corrupt = CompatibilityMemory.PREFIX + "corrupt"
        values[corrupt] = "not-a-record"

        CompatibilityMemory.record(
            context,
            namespace("capacity-trigger"),
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
            nowMs = 1_000_000,
        )

        assertNull("无法解码的键也必须计入并最先淘汰", values[corrupt])
        assertEquals(
            CompatibilityMemory.DEFAULT_MAX_ENTRIES,
            values.keys.count { it.startsWith(CompatibilityMemory.PREFIX) },
        )
    }

    /**
     * 连续断链只推进有界重试预算，不把长度写成拒绝；成功会清空预算。
     * 这是 P1-1 的对象级语义，link 级覆盖见 `VirtualIap2LinkTest`。
     */
    @Test
    fun repeatedNetworkFailuresMoveTheLeadingLengthBackWithoutRulingItOut() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val target = namespace("drop-budget")
        CompatibilityMemory.record(
            context,
            target,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            20,
            nowMs = 1_000,
        )

        CompatibilityMemory.record(
            context,
            target,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.NETWORK_FAILURE,
            20,
            nowMs = 1_100,
        )
        assertEquals(
            "单次网络失败不写长度结论",
            MfiLengthMemory.Entry(succeeded = 20),
            CompatibilityMemory.load(context, target, nowMs = 2_000),
        )
        assertEquals(
            listOf(20, 32, 16),
            CompatibilityMemory.beginAttempts(context, target, MfiLengthMemory.Entry(), baseline, nowMs = 2_000).second,
        )

        CompatibilityMemory.record(
            context,
            target,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.NETWORK_FAILURE,
            20,
            nowMs = 1_200,
        )
        assertEquals(
            "达到断链预算也不把长度写成拒绝",
            MfiLengthMemory.Entry(succeeded = 20),
            CompatibilityMemory.load(context, target, nowMs = 2_100),
        )
        assertEquals(
            "达到预算后该档移到队尾",
            listOf(32, 16, 20),
            CompatibilityMemory.beginAttempts(context, target, MfiLengthMemory.Entry(), baseline, nowMs = 2_100).second,
        )

        CompatibilityMemory.record(
            context,
            target,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
            nowMs = 3_000,
        )
        assertEquals(
            "成功清空断链预算",
            listOf(32, 20, 16),
            CompatibilityMemory.beginAttempts(context, target, MfiLengthMemory.Entry(), baseline, nowMs = 3_100).second,
        )
    }

    /**
     * P1-A：断链预算只能移动非拒绝候选，明确拒绝的档位必须保持在队尾；
     * 非拒绝候选全部被移过时回退 plan 顺序，不能把 rejected 顶到首位。
     */
    @Test
    fun dropBudgetNeverPromotesAnExplicitlyRejectedLength() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val target = namespace("rejected-drop")

        CompatibilityMemory.record(
            context,
            target,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.EXPLICIT_REJECT,
            16,
            nowMs = 1_000,
        )
        repeat(2) { index ->
            CompatibilityMemory.record(
                context,
                target,
                MfiLengthMemory.Entry(),
                CompatibilityMemory.Outcome.NETWORK_FAILURE,
                20,
                nowMs = 1_100L + index,
            )
        }
        assertEquals(
            "拒绝档 16 必须留在队尾",
            listOf(32, 20, 16),
            CompatibilityMemory.beginAttempts(context, target, MfiLengthMemory.Entry(), baseline, nowMs = 2_000).second,
        )

        repeat(2) { index ->
            CompatibilityMemory.record(
                context,
                target,
                MfiLengthMemory.Entry(),
                CompatibilityMemory.Outcome.NETWORK_FAILURE,
                32,
                nowMs = 2_100L + index,
            )
        }
        val afterAllMovableDemoted =
            CompatibilityMemory.beginAttempts(context, target, MfiLengthMemory.Entry(), baseline, nowMs = 3_000).second
        assertEquals("非拒绝候选全被移过时回退 plan 顺序", listOf(20, 32, 16), afterAllMovableDemoted)
        assertEquals("明确拒绝的 16 仍必须在最后", 16, afterAllMovableDemoted.last())
    }

    /** 断链预算的清空阈值取决于实际候选数，不是固定 3。 */
    @Test
    fun dropBudgetFallbackUsesTheActualCandidateCount() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val target = namespace("drop-two")
        repeat(2) { index ->
            CompatibilityMemory.record(
                context,
                target,
                MfiLengthMemory.Entry(),
                CompatibilityMemory.Outcome.NETWORK_FAILURE,
                20,
                nowMs = 1_000L + index,
            )
        }
        repeat(2) { index ->
            CompatibilityMemory.record(
                context,
                target,
                MfiLengthMemory.Entry(),
                CompatibilityMemory.Outcome.NETWORK_FAILURE,
                32,
                nowMs = 1_100L + index,
            )
        }
        assertEquals(
            "两档都被移过时按实际候选清空预算",
            listOf(20, 32),
            CompatibilityMemory.beginAttempts(context, target, MfiLengthMemory.Entry(), listOf(20, 32), nowMs = 2_000).second,
        )
    }

    /**
     * `Policy.memoryKey` 已包含固件，因此 `resetInstance` 只清当前实例键（当前固件）；
     * 全部固件需要 `resetAll`。这是 P2-1 明确后的契约。
     */
    @Test
    fun resetInstanceIsFirmwareScopedWhileResetAllClearsEveryFirmware() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val oldInstance = instance("firmware-old")
        val newInstance = instance("firmware-new")
        val oldFirmware = namespaceFor(oldInstance, "1.0")
        val newFirmware = namespaceFor(newInstance, "2.0")

        CompatibilityMemory.record(
            context,
            oldFirmware,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            20,
            nowMs = 1_000,
        )
        CompatibilityMemory.record(
            context,
            newFirmware,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
            nowMs = 1_000,
        )

        CompatibilityMemory.resetInstance(context, newInstance)
        assertEquals(MfiLengthMemory.Entry(), CompatibilityMemory.load(context, newFirmware, nowMs = 2_000))
        assertEquals(
            "旧固件的实例键不会被新键重置",
            MfiLengthMemory.Entry(succeeded = 20),
            CompatibilityMemory.load(context, oldFirmware, nowMs = 2_000),
        )

        CompatibilityMemory.resetAll(context)
        assertEquals(MfiLengthMemory.Entry(), CompatibilityMemory.load(context, oldFirmware, nowMs = 2_000))
    }

    @Test
    fun legacySuccessMigratesOnlyWithAnInstanceBoundLegacyKey() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        val boundKey = "mfi2_" + "a".repeat(64)
        val tunnelKey = "Audi_MMI_3315 AUDI 5163 DELPHI tunnel"

        val bound = namespace("legacy-bound")
        assertEquals(
            MfiLengthMemory.Entry(succeeded = 32),
            CompatibilityMemory.migrateLegacySuccess(
                context,
                bound,
                boundKey,
                MfiLengthMemory.Entry(succeeded = 32),
                nowMs = 1_000,
            ),
        )

        val weak = namespace("legacy-weak")
        assertEquals(
            "0x1D01 拼接的旧隧道键无法证明实例，不得迁移",
            MfiLengthMemory.Entry(),
            CompatibilityMemory.migrateLegacySuccess(
                context,
                weak,
                tunnelKey,
                MfiLengthMemory.Entry(succeeded = 32),
                nowMs = 1_000,
            ),
        )

        val occupied = namespace("legacy-occupied")
        CompatibilityMemory.record(
            context,
            occupied,
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            20,
            nowMs = 1_000,
        )
        assertEquals(
            "已有新记忆时不被旧键覆盖",
            MfiLengthMemory.Entry(succeeded = 20),
            CompatibilityMemory.migrateLegacySuccess(
                context,
                occupied,
                boundKey,
                MfiLengthMemory.Entry(succeeded = 32),
                nowMs = 2_000,
            ),
        )
    }

    @Test
    fun tunnelScopeExperimentDefaultsOffAndCanBeEnabledExplicitly() {
        val values = mutableMapOf<String, Any?>()
        val context = preferenceContext(values)
        CompatibilityMemory.setTunnelMfiScope(context, false)

        assertFalse(CompatibilityMemory.tunnelMfiScopeEnabled(context))
        assertFalse(CompatibilityMemory.TUNNEL_MFI_SCOPE_DEFAULT)
        val off = CompatibilityMemory.tunnelMfiExperiment(context)
        assertFalse(off.enabled)
        assertNull("关闭时不得把 Context 交给旧 MfiLengthMemory 路径", off.context)

        CompatibilityMemory.setTunnelMfiScope(context, true)
        assertTrue(CompatibilityMemory.tunnelMfiScopeEnabled(context))
        assertTrue(values[CompatibilityMemory.TUNNEL_MFI_SCOPE_KEY] as Boolean)
        val on = CompatibilityMemory.tunnelMfiExperiment(context)
        assertTrue(on.enabled)
        assertSame("开启时才允许跨进程持久化", context, on.context)

        CompatibilityMemory.setTunnelMfiScope(context, false)
        assertFalse("回滚只需写回 false", CompatibilityMemory.tunnelMfiScopeEnabled(context))
        assertNull("回滚后旧路径恢复进程内记忆", CompatibilityMemory.tunnelMfiExperiment(context).context)
    }

    @Suppress("UNCHECKED_CAST")
    private fun preferenceContext(values: MutableMap<String, Any?>): Context {
        val editorType = SharedPreferences.Editor::class.java
        val editor =
            Proxy.newProxyInstance(editorType.classLoader, arrayOf(editorType)) { proxy, method, args ->
                when (method.name) {
                    "putString", "putInt", "putBoolean", "putLong", "putFloat", "putStringSet" ->
                        proxy.also { values[args[0] as String] = args.getOrNull(1) }
                    "remove" -> proxy.also { values.remove(args[0]) }
                    "clear" -> proxy.also { values.clear() }
                    "commit" -> true
                    "apply" -> null
                    else -> error("unexpected editor method ${method.name}")
                }
            }
        val prefsType = SharedPreferences::class.java
        val prefs =
            Proxy.newProxyInstance(prefsType.classLoader, arrayOf(prefsType)) { _, method, args ->
                when (method.name) {
                    "getString" -> values[args[0]] as? String ?: args[1]
                    "getInt" -> values[args[0]] as? Int ?: args[1]
                    "getBoolean" -> values[args[0]] as? Boolean ?: args[1]
                    "getLong" -> values[args[0]] as? Long ?: args[1]
                    "getFloat" -> values[args[0]] as? Float ?: args[1]
                    "getStringSet" -> values[args[0]]
                    "contains" -> values.containsKey(args[0])
                    "getAll" -> HashMap(values)
                    "edit" -> editor
                    "registerOnSharedPreferenceChangeListener", "unregisterOnSharedPreferenceChangeListener" -> null
                    else -> error("unexpected preference method ${method.name}")
                }
            } as SharedPreferences
        return object : ContextWrapper(null) {
            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences = prefs
        }
    }
}
