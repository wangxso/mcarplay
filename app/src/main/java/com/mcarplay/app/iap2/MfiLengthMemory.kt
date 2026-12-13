package com.mcarplay.app.iap2

import android.content.Context

/**
 * MFi 挑战长度的**按车机持久化记忆**。
 *
 * 为什么需要（2026-10-19 奥迪 MMI 3315 实测）：20B 挑战在该车机上静默 6 秒无应答，
 * 改发 32B 后 0.64 秒就回签名——每次连接白等 6 秒。而不同接收端对长度的偏好相反：
 *  - DiPlay（Carlinkit AuthV3）：只接受 **32B**，长度不符直接断链；
 *  - Audi MMI 6318：20B 秒答，32B 曾 0.4 秒拆链；
 *  - Audi MMI 3315：20B 静默，**32B** 才应答。
 * 所以既不能全局写死某一档，也不能只靠进程内记忆（App 重启即丢，每次重连都重付
 * 6 秒）。这里按「车机身份（model + manufacturer）」持久化：
 *
 *  - [Entry.succeeded]：最近一次**成功拿到签名**的长度 → 下次直接首选，省掉试探；
 *  - [Entry.silent]：尚未拿到签名，且等待超时或链路断开的长度 → 排到后面；
 *  - [Entry.rejected]：0xAA04 明确拒绝的长度 → 排到最后。
 *  - [Entry.successDrops]：成功档位在等待签名时的连续断链次数。
 *  - [Entry.triedAlternates]：已在新连接上优先试过的档位；既用于成功档连续断链后的回试，
 *    也用于无成功档、全部候选均静默时的跨连接轮换。
 *
 * 排序规则见 [orderAttempts]：成功档位优先，连续断链后每条新连接先试一个未试过的档位，随后回试成功档位。其余沿用
 * 调用方给的基线顺序（真车 20B 优先 / 测试台 32B 优先），最后才是 silent 与
 * rejected。若没有成功档位且所有未拒绝档位都静默过，则在连接之间轮换首试档位；全部试过一轮后重新
 * 从基线首位开始。若基线里所有档位都被判过 rejected，则全部照常尝试，避免永久卡死。
 */
object MfiLengthMemory {
    /** 单个车机的 MFi 记忆。 */
    data class Entry(
        val succeeded: Int? = null,
        val silent: Set<Int> = emptySet(),
        val rejected: Set<Int> = emptySet(),
        val successDrops: Int = 0,
        val triedAlternates: Set<Int> = emptySet(),
    ) {
        val isEmpty: Boolean get() = succeeded == null && silent.isEmpty() && rejected.isEmpty()

        internal val demoted: Boolean get() = successDrops >= DROP_LIMIT
    }

    const val UNKNOWN_RECEIVER_KEY = "unknown"

    private const val FILE = "mfi_length_memory"
    private const val KEY_OK = "ok_"
    private const val KEY_SILENT = "silent_"
    private const val KEY_REJECTED = "rejected_"
    private const val KEY_SUCCESS_DROPS = "success_drops_"
    private const val KEY_TRIED_ALTERNATES = "tried_alternates_"
    private const val DROP_LIMIT = 2
    private val NON_PERSISTABLE_KEYS = setOf(UNKNOWN_RECEIVER_KEY, "tunnel", "unknown_tunnel")

    /** 车机身份 → 存储键（用于展示/日志）。只用稳定字段，避免蓝牙名里的可变后缀影响命中。 */
    fun receiverKey(identityText: String): String = normalizeKey(identityText).ifBlank { UNKNOWN_RECEIVER_KEY }

    /**
     * 可持久化的车机存储键；未知或仅含通道后缀的身份（`""` / `"unknown"` / `"tunnel"` / `"unknown tunnel"`）
     * 返回 `null`，禁止把多台未知车机的记忆写进同一条目。
     */
    fun persistableReceiverKey(identityText: String?): String? {
        val normalized = identityText?.let(::normalizeKey)?.takeIf { it.isNotBlank() } ?: return null
        return normalized.takeUnless { it in NON_PERSISTABLE_KEYS }
    }

    /** 基于已校验的稳定基础身份生成隧道隔离记忆键；基础身份不可持久化时返回 `null`。 */
    fun tunnelIdentityText(baseIdentity: String?): String? =
        baseIdentity?.takeIf { persistableReceiverKey(it) != null }?.let { "$it tunnel" }

    private fun normalizeKey(identityText: String): String =
        identityText
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(64)

    /** 读取某车机的记忆（无 context 时退化为进程内内存表，便于单测；不可识别身份返回空记忆）。 */
    fun load(
        context: Context?,
        identityText: String,
    ): Entry {
        val key = persistableReceiverKey(identityText) ?: return Entry()
        val prefs = prefs(context)
        if (prefs == null) {
            return synchronized(memory) { memory[key] ?: Entry() }
        }
        val ok = prefs.getInt(KEY_OK + key, 0).takeIf { it > 0 }
        return Entry(
            succeeded = ok,
            silent = readLengths(prefs.getString(KEY_SILENT + key, null)),
            rejected = readLengths(prefs.getString(KEY_REJECTED + key, null)),
            successDrops = if (ok == null) 0 else prefs.getInt(KEY_SUCCESS_DROPS + key, 0),
            triedAlternates = readLengths(prefs.getString(KEY_TRIED_ALTERNATES + key, null)),
        )
    }

    /** 一轮尝试规划：记忆与截断后的顺序，以及是否需要把轮换/回试游标写回持久化。 */
    internal data class AttemptPlan(
        val entry: Entry,
        val order: List<Int>,
        val persist: Boolean,
    )

    /** 为一条新链路选档，并推进连续断链后的回试或全静默轮换。 */
    internal fun beginAttempts(
        context: Context?,
        identityText: String,
        baseline: List<Int>,
    ): Pair<Entry, List<Int>> {
        val key = persistableReceiverKey(identityText) ?: return Entry() to orderAttempts(baseline, Entry())
        return synchronized(memory) {
            val plan = planAttempts(load(context, identityText), baseline)
            if (plan.persist) save(context, key, plan.entry)
            plan.entry to plan.order
        }
    }

    fun recordSuccess(
        context: Context?,
        identityText: String,
        length: Int,
    ) {
        if (length <= 0) return
        update(context, identityText) { entry -> applySuccess(entry, length) }
    }

    fun recordSilent(
        context: Context?,
        identityText: String,
        length: Int,
    ) {
        update(context, identityText) { entry -> applySilent(entry, length) }
    }

    fun recordLinkDrop(
        context: Context?,
        identityText: String,
        length: Int,
    ) {
        update(context, identityText) { entry ->
            when {
                length in entry.rejected -> entry
                entry.succeeded == length -> entry.copy(successDrops = minOf(DROP_LIMIT, entry.successDrops + 1))
                else -> entry.copy(silent = entry.silent + length)
            }
        }
    }

    fun recordRejected(
        context: Context?,
        identityText: String,
        length: Int,
    ) {
        update(context, identityText) { entry -> applyRejected(entry, length) }
    }

    /**
     * 纯函数：成功档位的学习。成功即证伪该档位的 silent/rejected 旧结论（固件升级后行为可能变）。
     *
     * C3-3 的实例作用域记忆复用同一语义，避免新旧路径对成功/静默/拒绝的解释分叉。
     */
    internal fun applySuccess(
        entry: Entry,
        length: Int,
    ): Entry =
        if (length <= 0) {
            entry
        } else {
            Entry(succeeded = length, silent = entry.silent - length, rejected = entry.rejected - length)
        }

    /** 纯函数：等待窗口结束后仍无应答（链路未断）的学习。 */
    internal fun applySilent(
        entry: Entry,
        length: Int,
    ): Entry =
        when {
            entry.succeeded == length && !entry.demoted -> entry.copy(successDrops = 0)
            entry.succeeded == length || length in entry.rejected -> entry
            else -> entry.copy(silent = entry.silent + length)
        }

    /** 纯函数：0xAA04 一类明确拒绝的学习；拒绝优先于旧成功结论。 */
    internal fun applyRejected(
        entry: Entry,
        length: Int,
    ): Entry =
        entry.copy(
            succeeded = entry.succeeded?.takeUnless { it == length },
            rejected = entry.rejected + length,
            silent = entry.silent - length,
            successDrops = if (entry.succeeded == length) 0 else entry.successDrops,
            triedAlternates = if (entry.succeeded == length) emptySet() else entry.triedAlternates,
        )

    /**
     * 纯函数：根据记忆决定本轮顺序。
     *
     * [budget] > 0 时只返回前 [budget] 个候选，作为本轮有界探测预算；0 或负数表示不截断。
     * [persist] 只表示记忆中的游标发生变化，调用方决定是否落盘。
     */
    internal fun planAttempts(
        entry: Entry,
        baseline: List<Int>,
        budget: Int = 0,
    ): AttemptPlan {
        val rotated = rotateSilentAttempts(entry, baseline)
        if (rotated != null) {
            val order = orderAttempts(baseline, rotated)
            val next = rotated.copy(triedAlternates = rotated.triedAlternates + order.first())
            return AttemptPlan(next, order.limitAttempts(budget), true)
        }
        val order = orderAttempts(baseline, entry)
        if (!entry.demoted) return AttemptPlan(entry, order.limitAttempts(budget), false)

        val first = order.first()
        val next =
            if (first == entry.succeeded) {
                entry.copy(successDrops = 0, triedAlternates = emptySet())
            } else {
                entry.copy(triedAlternates = entry.triedAlternates + first)
            }
        return AttemptPlan(next, order.limitAttempts(budget), true)
    }

    private fun List<Int>.limitAttempts(budget: Int): List<Int> = if (budget > 0 && size > budget) take(budget) else this

    /** 链路由当前挑战主动断开：长度必须退出成功位并进入硬拒绝，避免下次仍排第一。 */
    fun recordHardRejected(
        context: Context?,
        identityText: String,
        length: Int,
    ) {
        if (length <= 0) return
        recordRejected(context, identityText, length)
    }

    /**
     * 已成功过的长度的等待窗口。2026-11-02 艾瑞泽 8：车机读自身 MFi 芯片偶发卡住，内部约 35 s 才超时
     * （真 iPhone 也碰到过）；3–6 s 就换档重发的挑战只会在车机里排队，每个再耗 35 s。
     */
    const val KNOWN_GOOD_WINDOW_MS = 40_000L

    /**
     * 本次挑战的等待窗口（纯函数）：仍优先的成功长度等足 [KNOWN_GOOD_WINDOW_MS]；
     * 静默过的长度缩到 [silentRetryWindow]；其余用调用方给的基础窗口。
     */
    fun challengeWindow(
        length: Int,
        entry: Entry,
        baseWindow: Long,
        silentRetryWindow: Long,
    ): Long =
        when {
            length == entry.succeeded && length !in entry.rejected && !entry.demoted -> maxOf(baseWindow, KNOWN_GOOD_WINDOW_MS)
            length in entry.silent -> minOf(baseWindow, silentRetryWindow)
            else -> baseWindow
        }

    /** 打印用：把记忆压成一行日志（便于对照实测）。 */
    fun describe(entry: Entry): String =
        if (entry.isEmpty) {
            "无"
        } else {
            buildList {
                entry.succeeded?.let { add("成功=${it}B") }
                if (entry.successDrops > 0) add("成功档断链=${entry.successDrops}次")
                if (entry.silent.isNotEmpty()) add("静默=${entry.silent.sorted().joinToString("/")}B")
                if (entry.rejected.isNotEmpty()) add("被拒=${entry.rejected.sorted().joinToString("/")}B")
            }.joinToString("，")
        }

    /**
     * 计算本轮的尝试顺序（纯函数）。
     *
     * @param baseline 调用方按接收端类型给出的基线顺序（长度列表）。
     * @param entry 该车机的持久化记忆。
     * @return 依次尝试的长度；保证非空且覆盖 baseline 的全部档位。
     */
    fun orderAttempts(
        baseline: List<Int>,
        entry: Entry,
    ): List<Int> {
        // 兼容记忆中同时标为成功与被拒的档位，以拒绝为准。
        val succeeded = entry.succeeded?.takeIf { it !in entry.rejected }
        val rest = baseline.filter { it != succeeded }
        // 只有「还存在没被判死的档位」时才把 rejected 排到最后；
        // 全部 rejected 说明与记忆矛盾（换固件/换车同一身份），照常全试。
        val allRejected = rest.isNotEmpty() && rest.all { it in entry.rejected }
        val rejected = if (allRejected) emptySet() else entry.rejected.filter { it in baseline }.toSet()
        val silent = entry.silent.filter { it in rest && it !in rejected }.toSet()
        val silentCandidates = rest.filter { it !in rejected }
        if (succeeded == null && silentCandidates.size > 1 && silentCandidates.all { it in silent }) {
            val tried = entry.triedAlternates.filter { it in silentCandidates }.toSet()
            val untried = silentCandidates.filter { it !in tried }
            val alreadyTried = silentCandidates.filter { it in tried }
            return (untried + alreadyTried + rest.filter { it in rejected }).distinct()
        }
        val normal = rest.filter { it !in silent && it !in rejected }
        val silentOrdered = rest.filter { it in silent }
        val rejectedOrdered = rest.filter { it in rejected }
        val others = normal + silentOrdered + rejectedOrdered
        val remembered = listOfNotNull(succeeded)
        val alternates = if (entry.demoted && succeeded != null) others.filter { it !in entry.triedAlternates } else emptyList()
        return (alternates + remembered + others).distinct()
    }

    // ---- 内部 ----

    private val memory = HashMap<String, Entry>()

    /**
     * 没有成功档位、所有未拒绝档位都静默时，避免每次重连都先撞同一个可能毒化会话的首档。
     * 旧记忆没有轮换游标时，把基线首位视为上一轮已经试过，从下一档开始；全部试过一轮后重新
     * 从基线首位开始。拒绝档位不参与轮换。
     */
    private fun rotateSilentAttempts(
        entry: Entry,
        baseline: List<Int>,
    ): Entry? {
        if (entry.succeeded != null) return null
        val candidates = baseline.distinct().filter { it !in entry.rejected }
        if (candidates.size <= 1 || candidates.any { it !in entry.silent }) return null
        val candidateSet = candidates.toSet()
        var tried = entry.triedAlternates.filter { it in candidateSet }.toSet()
        if (tried.size >= candidates.size) {
            tried = emptySet()
        } else if (tried.isEmpty()) {
            tried = setOf(candidates.first())
        }
        return entry.copy(triedAlternates = tried)
    }

    private fun prefs(context: Context?): android.content.SharedPreferences? = context?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun update(
        context: Context?,
        identityText: String,
        transform: (Entry) -> Entry,
    ) {
        val key = persistableReceiverKey(identityText) ?: return
        synchronized(memory) {
            save(context, key, transform(load(context, identityText)))
        }
    }

    private fun save(
        context: Context?,
        key: String,
        entry: Entry,
    ) {
        memory[key] = entry
        prefs(context)
            ?.edit()
            ?.apply {
                if (entry.succeeded != null) putInt(KEY_OK + key, entry.succeeded) else remove(KEY_OK + key)
                putString(KEY_SILENT + key, entry.silent.sorted().joinToString(","))
                putString(KEY_REJECTED + key, entry.rejected.sorted().joinToString(","))
                if (entry.successDrops > 0) putInt(KEY_SUCCESS_DROPS + key, entry.successDrops) else remove(KEY_SUCCESS_DROPS + key)
                if (entry.triedAlternates.isNotEmpty()) {
                    putString(KEY_TRIED_ALTERNATES + key, entry.triedAlternates.sorted().joinToString(","))
                } else {
                    remove(KEY_TRIED_ALTERNATES + key)
                }
            }?.apply()
    }

    private fun readLengths(raw: String?): Set<Int> =
        raw
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.filter { it > 0 }
            ?.toSet()
            .orEmpty()
}
