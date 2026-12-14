package com.mcarplay.app.compat

import android.content.Context
import com.mcarplay.app.iap2.MfiLengthMemory
import java.security.MessageDigest
import java.util.Locale

/**
 * 实例隔离的兼容记忆（C3-3 契约）。
 *
 * 旧实现把 MFi、隧道和音频结果分散在各自的“身份字符串 + 后缀”键上，缺少统一的失效边界：
 * 同型号同固件的两台车机可能共享同一个键，普通网络失败也会被当成长度结论，且没有 TTL、
 * 升级、探测预算或手动重置。本对象提供一层显式命名空间：
 *
 *  - **稳定实例**：只接受由本机绑定派生的强键（`ReceiverCompatibility.Policy.memoryKey`
 *    的 `rx1_` 或 `ReceiverFingerprint.handshake` 的 `mfi2_`）。缺失、`unknown`、旧
 *    0x1D01 名称/型号/厂商拼接等弱身份一律不落盘，只用当轮结果。
 *  - **固件**：同一实例的固件变化产生新命名空间；旧固件条目不会被新固件复用。
 *  - **通道**：蓝牙 MFi、iAP2 隧道、音频各自独立，互不继承结论。
 *  - **策略项**：同一通道下的不同学习项（挑战长度、音频档位）各自独立。
 *
 * 失效与预算：
 *  - 条目带 `updatedAtMs`，超过 [DEFAULT_TTL_MS] 视为失效并移除；
 *  - 存储格式带 [SCHEMA_VERSION]，不兼容的旧记录直接失效；
 *  - [beginAttempts] 的 `budget` 限制单轮探测档位数量；
 *  - [reset] / [resetInstance] / [resetAll] 提供按命名空间、实例和全部的手动重置。
 *
 * 学习写入只接受可归因结果，见 [Outcome]：明确拒绝、静默超时和成功落盘；普通网络失败与
 * 用户取消不写入，避免把不可归因故障变成下一轮的先验。
 *
 * 旧键迁移：[migrateLegacySuccess] 只复用本机绑定参与的旧成功档位。当前隧道旧键由
 * 0x1D01 名称/型号/厂商拼接而成，无法区分同型号同固件的两台设备，因此不迁移。
 *
 * 实验开关：[tunnelMfiScopeEnabled] 默认关；关闭时 [com.mcarplay.app.airplay.VirtualIap2Link]
 * 保持原有 [MfiLengthMemory] 读取，只有显式开启后才走本对象。L3 实车/台架验证通过前不得
 * 改变默认值。
 */
object CompatibilityMemory {
    /** 记忆所属链路通道；通道之间不共享结论。 */
    enum class Channel {
        BLUETOOTH,
        IAP2_TUNNEL,
        AUDIO,
    }

    /** 通道内的学习项；新增项必须给定稳定名称，不能复用别的语义。 */
    enum class Item {
        MFI_CHALLENGE_LENGTH,
        AUDIO_PROFILE,
    }

    /**
     * 一次学习结果。只有 [SUCCESS]、[EXPLICIT_REJECT] 与 [SILENT] 可归因到挑战长度；
     * [NETWORK_FAILURE]（链路断开/复位）与 [CANCELLED]（用户取消或宿主停止）不写记忆。
     */
    enum class Outcome {
        SUCCESS,
        EXPLICIT_REJECT,
        SILENT,
        NETWORK_FAILURE,
        CANCELLED,
        ;

        val attributable: Boolean get() = this == SUCCESS || this == EXPLICIT_REJECT || this == SILENT
    }

    /**
     * 强实例键：必须来自本机绑定摘要。[strongInstance] 只接受 [STRONG_PREFIXES] 中的前缀，
     * 防止把 0x1D01 名称/型号/厂商串或不稳定占位当成实例。
     */
    @JvmInline
    value class StrongInstance(
        val value: String,
    )

    /** 稳定实例 + 固件 + 通道 + 策略项的完整命名空间。 */
    data class Namespace(
        val instance: StrongInstance,
        val firmware: String,
        val channel: Channel,
        val item: Item,
    )

    const val SCHEMA_VERSION = 1
    const val PREFIX = "cm1_"

    /** 30 天；过期的学习结论不再代表当前固件行为。 */
    const val DEFAULT_TTL_MS = 30L * 24 * 60 * 60 * 1000

    /** 单轮 MFi 探测档位上限；与当前隧道基线 `[20, 32, 16]` 一致。 */
    const val DEFAULT_PROBE_BUDGET = 3

    /**
     * 连续链路断开后把当前首试档位移到队尾的阈值。
     *
     * 链路断开本身不可归因到挑战长度，因此不写“拒绝/静默”结论；但若同一首长度连续
     * [DEFAULT_DROP_BUDGET] 次把链路打断，继续原顺序会永久锁死。这里只推进一个有界重试
     * 预算：把该档位移到队尾，成功或任何可归因结果会清空该预算。
     */
    const val DEFAULT_DROP_BUDGET = 2

    /** 持久化条目上限；超出后按 `updatedAtMs` 淘汰最旧记录。 */
    const val DEFAULT_MAX_ENTRIES = 64

    const val TUNNEL_MFI_SCOPE_KEY = "compat_memory_tunnel_mfi"
    const val TUNNEL_MFI_SCOPE_DEFAULT = false

    private const val SETTINGS_PREFS = "settings"
    private const val MEMORY_PREFS = "compatibility_memory_v1"
    private const val FIELD_SEP = '\u001f'

    /** 只接受 `rx1_`+40 hex（[ReceiverCompatibility] 记忆键）或 `mfi2_`+64 hex（握手键）。 */
    private val STRONG_INSTANCE = Regex("^(rx1_[0-9a-f]{40}|mfi2_[0-9a-f]{64})$")

    /** 进程内视图，只用于无 Context 的单测/纯 JVM；有 Context 时以 SharedPreferences 为准。 */
    private val memory = HashMap<String, Record>()

    /** L3/单测可显式打开的运行时开关；默认关，界面/诊断入口可调用 [setTunnelMfiScope]。 */
    @Volatile
    var tunnelMfiScopeRuntime: Boolean = TUNNEL_MFI_SCOPE_DEFAULT
        internal set

    private data class Record(
        val entry: MfiLengthMemory.Entry,
        val updatedAtMs: Long,
        val dropStreak: Int = 0,
        val lastDropLength: Int? = null,
        val demoted: Set<Int> = emptySet(),
    )

    /** 实验开关：隧道 MFi 是否读取实例作用域记忆。默认关，关闭时完全保持旧路径。 */
    fun tunnelMfiScopeEnabled(context: Context?): Boolean {
        if (tunnelMfiScopeRuntime) return true
        val prefs = context?.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE) ?: return false
        return prefs.getBoolean(TUNNEL_MFI_SCOPE_KEY, TUNNEL_MFI_SCOPE_DEFAULT)
    }

    fun setTunnelMfiScope(
        context: Context?,
        enabled: Boolean,
    ) {
        tunnelMfiScopeRuntime = enabled
        context
            ?.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(TUNNEL_MFI_SCOPE_KEY, enabled)
            ?.apply()
    }

    /** 隧道 MFi 实验的一次性决策：开关值与是否把 Context 交给持久化。 */
    data class TunnelMfiExperiment(
        val enabled: Boolean,
        val context: Context?,
    )

    /**
     * 关闭时必须返回 `context = null`，保证旧 [MfiLengthMemory] 隧道路径仍按历史生产行为
     * 使用进程内记忆；只有显式打开后才允许跨进程持久化。
     */
    fun tunnelMfiExperiment(context: Context?): TunnelMfiExperiment {
        val enabled = tunnelMfiScopeEnabled(context)
        return TunnelMfiExperiment(enabled, context?.takeIf { enabled })
    }

    /** 只接受本机绑定派生的强实例键；弱身份或不完整摘要返回 null（调用方退化为当轮结果）。 */
    fun strongInstance(value: String?): StrongInstance? {
        val normalized = value?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        return if (STRONG_INSTANCE.matches(normalized)) StrongInstance(normalized) else null
    }

    /**
     * 构造命名空间。固件缺失记作 `unknown`；强实例缺失时返回 null，绝不生成跨设备共享键。
     */
    fun namespace(
        instance: String?,
        firmware: String?,
        channel: Channel,
        item: Item,
    ): Namespace? {
        val strong = strongInstance(instance) ?: return null
        val normalizedFirmware = firmware?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: "unknown"
        return Namespace(strong, normalizedFirmware, channel, item)
    }

    /** 不包含原始身份文本或实例摘要的日志描述。 */
    fun describe(namespace: Namespace?): String =
        namespace?.let {
            "firmware=${it.firmware} channel=${it.channel} item=${it.item} ttl=${DEFAULT_TTL_MS / 3_600_000}h"
        } ?: "无强实例（仅本轮结果）"

    fun describeEntry(entry: MfiLengthMemory.Entry): String = MfiLengthMemory.describe(entry)

    /** 读取某命名空间的记忆；过期、版本不符或弱命名空间都返回空记忆。 */
    fun load(
        context: Context?,
        namespace: Namespace?,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS,
    ): MfiLengthMemory.Entry {
        val target = namespace ?: return MfiLengthMemory.Entry()
        val key = keyOf(target)
        val record = synchronized(memory) { read(context, key, nowMs, ttlMs) }
        return record?.entry ?: MfiLengthMemory.Entry()
    }

    /**
     * 为一条新链路规划尝试顺序。强实例存在时以持久化记忆为准；否则以调用方传入的当轮记忆为准。
     * [budget] > 0 时限制本轮尝试数。
     */
    fun beginAttempts(
        context: Context?,
        namespace: Namespace?,
        current: MfiLengthMemory.Entry,
        baseline: List<Int>,
        budget: Int = DEFAULT_PROBE_BUDGET,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS,
    ): Pair<MfiLengthMemory.Entry, List<Int>> {
        val target =
            namespace ?: run {
                val plan = MfiLengthMemory.planAttempts(current, baseline, budget)
                return plan.entry to plan.order
            }
        synchronized(memory) {
            val stored = read(context, keyOf(target), nowMs, ttlMs)
            val entry = stored?.entry ?: MfiLengthMemory.Entry()
            val plan = MfiLengthMemory.planAttempts(entry, baseline, budget)
            // 断链预算只在非拒绝候选内移位；rejected 是明确拒绝证据，必须保持在队尾。
            val movable = plan.order.filter { it !in entry.rejected }
            val rejectedTail = plan.order.filter { it in entry.rejected }
            var demoted =
                stored
                    ?.demoted
                    .orEmpty()
                    .filter { it in movable }
                    .toSet()
            val order =
                if (demoted.isEmpty()) {
                    plan.order
                } else {
                    val front = movable.filterNot { it in demoted }
                    if (front.isEmpty()) {
                        // 非拒绝候选都已被移过：清空预算并回退 plan 顺序，避免永久锁死。
                        demoted = emptySet()
                        plan.order
                    } else {
                        front + movable.filter { it in demoted } + rejectedTail
                    }
                }
            if (plan.persist || (stored != null && stored.demoted != demoted)) {
                save(
                    context,
                    target,
                    Record(plan.entry, nowMs, stored?.dropStreak ?: 0, stored?.lastDropLength, demoted),
                )
            }
            return plan.entry to order
        }
    }

    /**
     * 记录一次学习结果并返回更新后的当轮记忆。
     *
     * 明确拒绝、静默超时和成功落盘；普通网络失败只推进有界断链预算（不写长度结论）；
     * 用户取消不落盘。即使没有强实例，也在当轮记忆里保留可归因结果，供本轮后续选档使用。
     */
    fun record(
        context: Context?,
        namespace: Namespace?,
        current: MfiLengthMemory.Entry,
        outcome: Outcome,
        length: Int,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS,
    ): MfiLengthMemory.Entry {
        val target = namespace ?: return applyOutcome(current, outcome, length)
        synchronized(memory) {
            val key = keyOf(target)
            val stored = read(context, key, nowMs, ttlMs)
            // 强实例以已落盘条目为准，避免并发调用用旧当轮副本覆盖。
            val updated = applyOutcome(stored?.entry ?: current, outcome, length)
            when (outcome) {
                Outcome.CANCELLED -> return updated

                Outcome.NETWORK_FAILURE -> {
                    if (length <= 0) return updated
                    val streak = if (stored?.lastDropLength == length) stored.dropStreak + 1 else 1
                    var demoted = stored?.demoted.orEmpty()
                    val nextStreak =
                        if (streak >= DEFAULT_DROP_BUDGET) {
                            // 只记录“该档连续断链”这一预算事实；是否清除由 [beginAttempts]
                            // 按实际候选与 rejected 集合决定，避免固定阈值与后端候选数不一致。
                            demoted = demoted + length
                            0
                        } else {
                            streak
                        }
                    save(context, target, Record(updated, nowMs, nextStreak, length, demoted))
                }

                Outcome.SUCCESS, Outcome.EXPLICIT_REJECT, Outcome.SILENT -> {
                    if (length > 0) {
                        // 可归因结果清空断链预算，并刷新 TTL（重复观察也是新证据）。
                        save(context, target, Record(updated, nowMs))
                    }
                }
            }
            return updated
        }
    }

    /** 纯函数形式的学习语义，便于单测和当轮记忆复用。 */
    fun applyOutcome(
        entry: MfiLengthMemory.Entry,
        outcome: Outcome,
        length: Int,
    ): MfiLengthMemory.Entry =
        when (outcome) {
            Outcome.SUCCESS -> MfiLengthMemory.applySuccess(entry, length)
            Outcome.EXPLICIT_REJECT -> MfiLengthMemory.applyRejected(entry, length)
            Outcome.SILENT -> MfiLengthMemory.applySilent(entry, length)
            Outcome.NETWORK_FAILURE, Outcome.CANCELLED -> entry
        }

    /**
     * 旧键迁移：只复用可证明属于同一实例且语义兼容的成功档位。
     *
     * [legacyIdentityText] 必须能通过 [strongInstance]（即旧键包含本机绑定摘要）。当前隧道
     * 旧键只有 0x1D01 名称/型号/厂商，无法区分同型号同固件的两台设备，因此不会迁移。
     * 静默/拒绝/回试游标带有旧实现语义，不做跨实现复用。
     */
    fun migrateLegacySuccess(
        context: Context?,
        namespace: Namespace?,
        legacyIdentityText: String?,
        legacyEntry: MfiLengthMemory.Entry,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS,
    ): MfiLengthMemory.Entry {
        val target = namespace ?: return MfiLengthMemory.Entry()
        val current = load(context, target, nowMs, ttlMs)
        if (!current.isEmpty) return current
        val success = legacyEntry.succeeded?.takeIf { it > 0 } ?: return current
        if (strongInstance(legacyIdentityText) == null) return current
        val migrated = MfiLengthMemory.Entry(succeeded = success)
        save(context, target, Record(migrated, nowMs))
        return migrated
    }

    /** 按完整命名空间手动重置。 */
    fun reset(
        context: Context?,
        namespace: Namespace?,
    ) {
        val target = namespace ?: return
        remove(context, keyOf(target))
    }

    /**
     * 重置某实例键在所有通道和策略项下的记录。
     *
     * [instance] 通常是 `Policy.memoryKey`，它已经包含固件与能力指纹；固件变化会产生新的
     * 实例键，因此本方法不会清除旧固件记录。需要清空全部固件时用 [resetAll]，或按旧键
     * 单独调用 [reset]。
     */
    fun resetInstance(
        context: Context?,
        instance: String?,
    ) {
        val strong = strongInstance(instance) ?: return
        val prefix = PREFIX + digest(strong.value).take(INSTANCE_DIGEST_CHARS) + "_"
        synchronized(memory) { memory.keys.removeAll { it.startsWith(prefix) } }
        val prefs = prefs(context) ?: return
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith(prefix) }
            .forEach(editor::remove)
        editor.apply()
    }

    /** 清空全部实例作用域记忆（不影响旧的 `mfi_length_memory` 文件）。 */
    fun resetAll(context: Context?) {
        synchronized(memory) { memory.clear() }
        val prefs = prefs(context) ?: return
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith(PREFIX) }
            .forEach(editor::remove)
        editor.apply()
    }

    // ---- 存储 ----

    /** 测试/诊断用的稳定存储键；只含摘要、固件摘要、通道与策略项，不含原始身份。 */
    internal fun storageKey(namespace: Namespace): String = keyOf(namespace)

    private fun keyOf(namespace: Namespace): String =
        PREFIX +
            digest(namespace.instance.value).take(INSTANCE_DIGEST_CHARS) + "_" +
            digest(namespace.firmware).take(FIRMWARE_DIGEST_CHARS) + "_" +
            namespace.channel.name + "_" + namespace.item.name

    private fun read(
        context: Context?,
        key: String,
        nowMs: Long,
        ttlMs: Long,
    ): Record? {
        val prefs = prefs(context)
        val raw = prefs?.getString(key, null)
        val record = if (prefs == null) memory[key] else decode(raw)
        if (record == null) {
            // 损坏或 schema 不兼容的记录直接失效，避免反复读取同一份不可用数据。
            if (prefs != null && raw != null) remove(context, key)
            return null
        }
        val expired = ttlMs > 0 && nowMs - record.updatedAtMs > ttlMs
        if (!expired) return record
        remove(context, key)
        return null
    }

    private fun save(
        context: Context?,
        namespace: Namespace,
        record: Record,
    ) {
        val key = keyOf(namespace)
        synchronized(memory) { memory[key] = record }
        prefs(context)?.edit()?.putString(key, encode(record))?.apply()
        prune(context)
    }

    private fun remove(
        context: Context?,
        key: String,
    ) {
        synchronized(memory) { memory.remove(key) }
        prefs(context)?.edit()?.remove(key)?.apply()
    }

    private fun prune(context: Context?) {
        val prefs = prefs(context) ?: return
        val keys = prefs.all.keys.filter { it.startsWith(PREFIX) }
        if (keys.size <= DEFAULT_MAX_ENTRIES) return
        val oldest =
            keys
                // 无法解码/版本不符的记录按最旧处理，避免容量上限被坏键永久占满。
                .map { key -> key to (decode(prefs.getString(key, null))?.updatedAtMs ?: Long.MIN_VALUE) }
                .sortedBy { it.second }
                .take(keys.size - DEFAULT_MAX_ENTRIES)
        if (oldest.isEmpty()) return
        val editor = prefs.edit()
        oldest.forEach { editor.remove(it.first) }
        editor.apply()
        synchronized(memory) { oldest.forEach { memory.remove(it.first) } }
    }

    private fun prefs(context: Context?): android.content.SharedPreferences? =
        context?.getSharedPreferences(MEMORY_PREFS, Context.MODE_PRIVATE)

    private fun encode(record: Record): String =
        buildString {
            append("v=").append(SCHEMA_VERSION)
            append(FIELD_SEP).append("at=").append(record.updatedAtMs)
            append(FIELD_SEP).append("ok=").append(record.entry.succeeded ?: "")
            append(FIELD_SEP).append("silent=").append(
                record.entry.silent
                    .sorted()
                    .joinToString(","),
            )
            append(FIELD_SEP).append("rejected=").append(
                record.entry.rejected
                    .sorted()
                    .joinToString(","),
            )
            append(FIELD_SEP).append("drops=").append(record.entry.successDrops)
            append(FIELD_SEP).append("tried=").append(
                record.entry.triedAlternates
                    .sorted()
                    .joinToString(","),
            )
            append(FIELD_SEP).append("drop=").append(record.dropStreak)
            append(FIELD_SEP).append("dropLen=").append(record.lastDropLength ?: "")
            append(FIELD_SEP).append("demoted=").append(record.demoted.sorted().joinToString(","))
        }

    private fun decode(raw: String?): Record? {
        if (raw.isNullOrBlank()) return null
        val fields =
            raw
                .split(FIELD_SEP)
                .mapNotNull { part ->
                    val separator = part.indexOf('=')
                    if (separator <= 0) null else part.substring(0, separator) to part.substring(separator + 1)
                }.toMap()
        if (fields["v"]?.toIntOrNull() != SCHEMA_VERSION) return null
        val updatedAtMs = fields["at"]?.toLongOrNull() ?: return null
        return Record(
            entry =
                MfiLengthMemory.Entry(
                    succeeded = fields["ok"]?.toIntOrNull()?.takeIf { it > 0 },
                    silent = parseLengths(fields["silent"]),
                    rejected = parseLengths(fields["rejected"]),
                    successDrops = fields["drops"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                    triedAlternates = parseLengths(fields["tried"]),
                ),
            updatedAtMs = updatedAtMs,
            dropStreak = fields["drop"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            lastDropLength = fields["dropLen"]?.toIntOrNull()?.takeIf { it > 0 },
            demoted = parseLengths(fields["demoted"]),
        )
    }

    private fun parseLengths(raw: String?): Set<Int> =
        raw
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.filter { it > 0 }
            ?.toSet()
            .orEmpty()

    private fun digest(value: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private const val INSTANCE_DIGEST_CHARS = 24
    private const val FIRMWARE_DIGEST_CHARS = 12
}
