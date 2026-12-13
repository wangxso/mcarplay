package com.mcarplay.app.compat

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.iap2.MfiLengthMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun instance(seed: String): String = "rx1_" + seed.padEnd(40, 'x').take(40)

    private fun namespace(
        seed: String,
        firmware: String = "1.0",
        channel: CompatibilityMemory.Channel = CompatibilityMemory.Channel.IAP2_TUNNEL,
    ): CompatibilityMemory.Namespace =
        CompatibilityMemory.namespace(
            instance = instance(seed),
            firmware = firmware,
            channel = channel,
            item = CompatibilityMemory.Item.MFI_CHALLENGE_LENGTH,
        )!!

    @Test
    fun onlyBindingDerivedInstancesAreStrong() {
        listOf(null, "", "   ", "unknown", "tunnel", "unknown tunnel", "Audi_MMI_3315 AUDI 5163 DELPHI tunnel").forEach {
            assertNull("weak identity must not persist: '$it'", CompatibilityMemory.strongInstance(it))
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

        CompatibilityMemory.setTunnelMfiScope(context, true)
        assertTrue(CompatibilityMemory.tunnelMfiScopeEnabled(context))
        assertTrue(values[CompatibilityMemory.TUNNEL_MFI_SCOPE_KEY] as Boolean)

        CompatibilityMemory.setTunnelMfiScope(context, false)
        assertFalse("回滚只需写回 false", CompatibilityMemory.tunnelMfiScopeEnabled(context))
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
