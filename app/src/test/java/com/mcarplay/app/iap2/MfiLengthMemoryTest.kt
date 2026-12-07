package com.mcarplay.app.iap2

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.compat.ReceiverFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * MFi 挑战长度的按车机持久化记忆。
 *
 * 背景（2026-10-19 奥迪 MMI 3315 实测）：20B 挑战该车机静默 6 秒无应答，32B 才在
 * 0.64 秒回签名。不同接收端偏好相反（DiPlay 只认 32B、MMI 6318 认 20B），所以
 * 记忆必须按车机身份分开存，且冷启动仍要有合理基线。
 */
class MfiLengthMemoryTest {
    @Test
    fun explicitRejectionDisplacesLastSuccessAndSurvivesASilentAttempt() {
        val receiver = "explicit-mfi-rejection-test"
        MfiLengthMemory.recordSuccess(null, receiver, 32)
        MfiLengthMemory.recordRejected(null, receiver, 32)
        MfiLengthMemory.recordSilent(null, receiver, 32)

        assertEquals(MfiLengthMemory.Entry(rejected = setOf(32)), MfiLengthMemory.load(null, receiver))
    }

    @Test
    fun zeroLengthSuccessCannotReplaceARecordedLength() {
        val receiver = "zero-length-success-test"
        MfiLengthMemory.recordSuccess(null, receiver, 20)
        MfiLengthMemory.recordSuccess(null, receiver, 0)
        MfiLengthMemory.recordSuccess(null, receiver, -1)

        assertEquals(MfiLengthMemory.Entry(succeeded = 20), MfiLengthMemory.load(null, receiver))
    }

    private val baselineCar = listOf(20, 32, 16) // 真车系：20B 优先
    private val baselineTestBench = listOf(32, 20, 16) // 测试台：32B 优先

    @Test
    fun receiverKeyIsStableAndFilesystemFriendly() {
        // 0x1D01 的 name + model + manufacturer 拼接（会带空格与大小写差异）
        val a = MfiLengthMemory.receiverKey("audi_mmi_3315 audi 5163 delphi")
        val b = MfiLengthMemory.receiverKey("Audi_MMI_3315  AUDI 5163 DELPHI")
        assertEquals(a, b)
        assertTrue(a.matches(Regex("[a-z0-9_]+")))
        // 不同车机必须落到不同键（3315 与 6318 不能互相污染记忆）
        assertFalse(a == MfiLengthMemory.receiverKey("audi_mmi_6318 audi 3260 delphi"))
    }

    @Test
    fun emptyMemoryKeepsBaselineOrder() {
        assertEquals(baselineCar, MfiLengthMemory.orderAttempts(baselineCar, MfiLengthMemory.Entry()))
        assertEquals(
            baselineTestBench,
            MfiLengthMemory.orderAttempts(baselineTestBench, MfiLengthMemory.Entry()),
        )
    }

    @Test
    fun rememberedSuccessGoesFirst() {
        // MMI 3315 记住了 32B 成功 → 下一轮直接 32B，不再先撞 20B 的 6 秒静默
        val entry = MfiLengthMemory.Entry(succeeded = 32)
        assertEquals(listOf(32, 20, 16), MfiLengthMemory.orderAttempts(baselineCar, entry))
        // 测试台场景同理（32B 本来就在最前，顺序不变）
        assertEquals(listOf(32, 20, 16), MfiLengthMemory.orderAttempts(baselineTestBench, entry))
    }

    @Test
    fun persistedSuccessIsRetriedAfterEachAlternateAcrossReloads() {
        val receiver = "stale_mfi_success"
        val values = mutableMapOf<String, Any>("ok_$receiver" to 20, "silent_$receiver" to "32,16")
        val context = preferenceContext(values)

        fun nextLength() = MfiLengthMemory.beginAttempts(preferenceContext(values), receiver, baselineCar).second.first()

        assertEquals(20, nextLength())
        MfiLengthMemory.recordLinkDrop(context, receiver, 20)
        assertEquals(20, nextLength())
        MfiLengthMemory.recordLinkDrop(context, receiver, 20)

        assertEquals(32, nextLength())
        MfiLengthMemory.recordLinkDrop(context, receiver, 32)
        assertEquals(16, nextLength())
        MfiLengthMemory.recordLinkDrop(context, receiver, 16)
        assertEquals(20, nextLength())
        assertEquals(MfiLengthMemory.Entry(succeeded = 20, silent = setOf(32, 16)), MfiLengthMemory.load(context, receiver))

        MfiLengthMemory.recordSuccess(context, receiver, 32)
        assertEquals(MfiLengthMemory.Entry(succeeded = 32, silent = setOf(16)), MfiLengthMemory.load(context, receiver))
    }

    /**
     * issue #230：32B 首帧可把真车打僵，同链路再试 20/16B 也会一起静默。没有成功档位时，
     * 下一次连接必须从未在干净链路上当首帧试过的档位开始，避免永久锁死 32B。
     */
    @Test
    fun allSilentLengthsRotateAcrossConnectionsForEveryIdentity() {
        assertEquals(
            listOf(20, 16, 32),
            MfiLengthMemory.orderAttempts(
                baselineTestBench,
                MfiLengthMemory.Entry(silent = baselineTestBench.toSet(), triedAlternates = setOf(32)),
            ),
        )

        listOf(
            "vw_bt_3161 vw3161 volkswagen",
            "unknown_receiver",
            "another_brand_receiver",
        ).forEach { receiver ->
            val values = mutableMapOf<String, Any>()
            val context = preferenceContext(values)
            baselineTestBench.forEach { MfiLengthMemory.recordSilent(context, receiver, it) }

            val firstAttempts =
                List(4) {
                    MfiLengthMemory.beginAttempts(preferenceContext(values), receiver, baselineTestBench).second.first()
                }
            assertEquals("$receiver 应轮换首档，而不是每轮重撞 32B", listOf(20, 16, 32, 20), firstAttempts)
            assertEquals(
                "轮换游标必须持久化，供下次连接跳过已试过的首档",
                setOf(32, 20),
                MfiLengthMemory.load(context, receiver).triedAlternates,
            )
        }
    }

    /**
     * 严格只认 32B 的接收端（DiPlay/Carlinkit AuthV3）：错误长度会直接断链，记忆只能把它们记成静默。
     * 三轮都静默后轮换会先付一次 20B 的失败连接，但必须在一个轮次内回到 32B；明确拒绝的长度不应再参与轮换。
     */
    @Test
    fun strict32ReceiverAllSilentRotationIsBoundedAndStopsAfterExplicitRejection() {
        val receiver = "strict-32b-receiver"
        val values = mutableMapOf<String, Any>()
        val context = preferenceContext(values)
        baselineTestBench.forEach { MfiLengthMemory.recordSilent(context, receiver, it) }

        val firstAttempts =
            List(4) {
                MfiLengthMemory.beginAttempts(preferenceContext(values), receiver, baselineTestBench).second.first()
            }
        assertEquals(listOf(20, 16, 32, 20), firstAttempts)

        MfiLengthMemory.recordRejected(context, receiver, 20)
        MfiLengthMemory.recordRejected(context, receiver, 16)
        repeat(2) {
            assertEquals(
                "明确拒绝其他长度后，32B 必须保持在首位",
                32,
                MfiLengthMemory.beginAttempts(preferenceContext(values), receiver, baselineTestBench).second.first(),
            )
        }
    }

    @Test
    fun allSilentRotationSkipsRejectedLengthsAndResetsAfterSuccess() {
        val receiver = "silent-rotation-rejected"
        val values = mutableMapOf<String, Any>()
        val context = preferenceContext(values)
        MfiLengthMemory.recordSilent(context, receiver, 32)
        MfiLengthMemory.recordSilent(context, receiver, 20)
        MfiLengthMemory.recordRejected(context, receiver, 16)

        val firstAttempts =
            List(3) {
                MfiLengthMemory.beginAttempts(preferenceContext(values), receiver, baselineTestBench).second.first()
            }
        assertEquals("被拒档不参与轮换，剩余两档交替首试", listOf(20, 32, 20), firstAttempts)

        MfiLengthMemory.recordSuccess(context, receiver, 20)
        assertEquals(
            MfiLengthMemory.Entry(succeeded = 20, silent = setOf(32), rejected = setOf(16)),
            MfiLengthMemory.load(context, receiver),
        )
        assertEquals(
            "成功档应清空轮换游标并重新排到首位",
            20,
            MfiLengthMemory.beginAttempts(context, receiver, baselineTestBench).second.first(),
        )
    }

    @Test
    fun timeoutWithLinkStillUpBreaksTheDropStreak() {
        val receiver = "mfi_drop_then_timeout"
        MfiLengthMemory.recordSuccess(null, receiver, 20)
        MfiLengthMemory.recordLinkDrop(null, receiver, 20)
        MfiLengthMemory.recordSilent(null, receiver, 20)
        MfiLengthMemory.recordLinkDrop(null, receiver, 20)

        assertEquals(MfiLengthMemory.Entry(succeeded = 20, successDrops = 1), MfiLengthMemory.load(null, receiver))
    }

    @Test
    fun silentAndRejectedLengthsSinkButStayAsFallback() {
        val entry = MfiLengthMemory.Entry(silent = setOf(20), rejected = setOf(16))
        val order = MfiLengthMemory.orderAttempts(baselineCar, entry)
        // 成功档位没有；20B 静默、16B 被拒都排到最后，32B 提前
        assertEquals(listOf(32, 20, 16), order)
        // 不丢档位：记忆只影响顺序，不会让某个长度永远不被尝试
        assertEquals(baselineCar.toSet(), order.toSet())
    }

    @Test
    fun allRejectedFallsBackToTryingEverything() {
        // 记忆与现状矛盾（换了固件/同一身份的不同车）：全部被拒过也要照常试，避免永久卡死
        val entry = MfiLengthMemory.Entry(rejected = setOf(20, 32, 16))
        val order = MfiLengthMemory.orderAttempts(baselineCar, entry)
        assertEquals(baselineCar, order)
    }

    @Test
    fun onlySucceededLengthIsDroppedFromDuplicateCandidates() {
        val entry = MfiLengthMemory.Entry(succeeded = 20)
        val order = MfiLengthMemory.orderAttempts(baselineCar, entry)
        assertEquals(20, order.first())
        assertEquals(order.size, order.distinct().size)
    }

    @Test
    fun succeededAndRejectedContradictionDemotesMemory() {
        // 2026-10-24 DiPlay 实测：迟到应答把 20B 误记成功，随后每轮 20B 被断链。
        // 矛盾态（成功 ∧ 被拒）下 20B 不得再排第一——降级参与正常排序
        val entry = MfiLengthMemory.Entry(succeeded = 20, rejected = setOf(20))
        val order = MfiLengthMemory.orderAttempts(baselineCar, entry)
        assertEquals("被硬拒绝的档位不得再排第一", 32, order.first())
        assertTrue("矛盾档位仍在候选内（固件可能变）", 20 in order)
    }

    @Test
    fun describeShowsWhatWasRemembered() {
        assertEquals("无", MfiLengthMemory.describe(MfiLengthMemory.Entry()))
        val text =
            MfiLengthMemory.describe(
                MfiLengthMemory.Entry(succeeded = 32, silent = setOf(20), rejected = setOf(16)),
            )
        assertTrue(text.contains("成功=32B"))
        assertTrue(text.contains("静默=20B"))
        assertTrue(text.contains("被拒=16B"))
    }

    /** 艾瑞泽 8 车机读 MFi 芯片偶发卡住约 35 s（2026-11-02）：成功过的长度等足，不急着换档排队。 */
    @Test
    fun knownGoodLengthWaitsOutSlowReceiverChip() {
        val entry = MfiLengthMemory.Entry(succeeded = 32, silent = setOf(20))
        assertEquals(MfiLengthMemory.KNOWN_GOOD_WINDOW_MS, MfiLengthMemory.challengeWindow(32, entry, 3_000L, 1_500L))
        assertEquals(1_500L, MfiLengthMemory.challengeWindow(20, entry, 6_000L, 1_500L))
        assertEquals(3_000L, MfiLengthMemory.challengeWindow(16, entry, 3_000L, 1_500L))
        assertEquals(6_000L, MfiLengthMemory.challengeWindow(20, MfiLengthMemory.Entry(), 6_000L, 1_500L))
    }

    /** 成功又被硬拒（迟到应答误记）时不享受长窗口，以免每轮白等 40 s。 */
    @Test
    fun contradictedSuccessGetsNoLongWindow() {
        val entry = MfiLengthMemory.Entry(succeeded = 20, rejected = setOf(20))
        assertEquals(6_000L, MfiLengthMemory.challengeWindow(20, entry, 6_000L, 1_500L))
    }

    @Test
    fun nonPersistableIdentitiesNeverPersistOrCollideAcrossUnknownReceivers() {
        val invalidIdentities = listOf(null, "", "   ", "---", "unknown", "UNKNOWN", "tunnel", "unknown tunnel")
        invalidIdentities.forEach { raw ->
            assertNull("expected null persistable key for '$raw'", MfiLengthMemory.persistableReceiverKey(raw))
            assertNull("expected null tunnel identity for '$raw'", MfiLengthMemory.tunnelIdentityText(raw))
        }

        val values = mutableMapOf<String, Any>()
        val context = preferenceContext(values)
        listOf("", "---", "unknown", "UNKNOWN", "tunnel", "unknown tunnel").forEach { identity ->
            MfiLengthMemory.recordSuccess(context, identity, 32)
            MfiLengthMemory.recordSilent(context, identity, 20)
            MfiLengthMemory.recordLinkDrop(context, identity, 32)
            MfiLengthMemory.recordRejected(context, identity, 16)
            val (entry, order) = MfiLengthMemory.beginAttempts(context, identity, baselineCar)
            assertEquals(MfiLengthMemory.Entry(), entry)
            assertEquals(baselineCar, order)
            assertEquals(MfiLengthMemory.Entry(), MfiLengthMemory.load(null, identity))
            assertEquals(MfiLengthMemory.Entry(), MfiLengthMemory.load(context, identity))
        }
        assertTrue("unknown/blank identities must not write SharedPreferences: $values", values.isEmpty())
    }

    @Test
    fun tunnelAndBluetoothIdentitiesStayDistinctWithUnifiedProvider() {
        val base = "Audi_MMI_3315 AUDI 5163 DELPHI"
        val tunnel = MfiLengthMemory.tunnelIdentityText(base)
        assertNotEquals(MfiLengthMemory.persistableReceiverKey(base), MfiLengthMemory.persistableReceiverKey(tunnel))

        val signals =
            ReceiverProfile.Signals(
                name = "Audi_MMI_3315",
                model = "AUDI 5163",
                manufacturer = "DELPHI",
                firmwareVersion = "1.0",
            )
        val stable = ReceiverProfile.stableIdentityKeyOf(signals)
        assertEquals(base, stable)
        assertEquals(MfiLengthMemory.receiverKey(base), MfiLengthMemory.persistableReceiverKey(stable))

        val handshakeKey = ReceiverFingerprint.handshake("binding", signals)!!
        assertEquals(MfiLengthMemory.receiverKey(handshakeKey), MfiLengthMemory.persistableReceiverKey(handshakeKey))
    }

    private fun preferenceContext(values: MutableMap<String, Any>): Context {
        val editorType = SharedPreferences.Editor::class.java
        val editor =
            Proxy.newProxyInstance(editorType.classLoader, arrayOf(editorType)) { proxy, method, args ->
                when (method.name) {
                    "putInt", "putString" -> proxy.also { values[args[0] as String] = args[1] }
                    "remove" -> proxy.also { values.remove(args[0]) }
                    "apply" -> null
                    else -> error(method.name)
                }
            }
        val prefsType = SharedPreferences::class.java
        val prefs =
            Proxy.newProxyInstance(prefsType.classLoader, arrayOf(prefsType)) { _, method, args ->
                when (method.name) {
                    "getInt", "getString" -> values[args[0]] ?: args[1]
                    "edit" -> editor
                    else -> error(method.name)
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
