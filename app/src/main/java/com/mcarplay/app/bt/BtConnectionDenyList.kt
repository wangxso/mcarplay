package com.mcarplay.app.bt

import android.os.SystemClock
import java.util.Locale

/**
 * 按蓝牙地址（并保留方向隔离）的滑动窗口连接风暴保护（净室实现）；当前用于主动拨号。
 *
 * 在时间窗口 [intervalMillis] 内累计达到 [countThreshold] 次预握手/建连快速失败后，
 * 对该设备该方向进入冷却期，冷却时长按指数退避从 [baseTimeoutMillis] 递增到 [maxTimeoutMillis]。
 * 用户手动点击连接或会话成功交付端点后清零。
 */
class BtConnectionDenyList(
    private val countThreshold: Int = DEFAULT_COUNT_THRESHOLD,
    private val intervalMillis: Long = DEFAULT_INTERVAL_MILLIS,
    private val baseTimeoutMillis: Long = DEFAULT_BASE_TIMEOUT_MILLIS,
    private val maxTimeoutMillis: Long = DEFAULT_MAX_TIMEOUT_MILLIS,
) {
    enum class Direction {
        OUTBOUND,
        INBOUND,
    }

    data class BlockInfo(
        val remainingMillis: Long,
        val failuresInWindow: Int,
        val trips: Int,
    ) {
        val remainingSeconds: Long get() = ((remainingMillis + 999L) / 1_000L).coerceAtLeast(1L)
    }

    data class Decision(
        val blocked: Boolean,
        val justTripped: Boolean,
        val failuresInWindow: Int,
        val remainingMillis: Long,
    )

    private data class Key(
        val address: String,
        val direction: Direction,
    )

    private class Entry {
        val failures = ArrayDeque<Long>()
        var blockedUntilMs: Long = 0L
        var trips: Int = 0
    }

    private val entries = HashMap<Key, Entry>()

    @Synchronized
    fun recordFailure(
        address: String?,
        direction: Direction,
        nowMs: Long,
    ): Decision {
        val normalized = normalize(address) ?: return Decision(false, false, 0, 0L)
        val entry = entries.getOrPut(Key(normalized, direction)) { Entry() }
        pruneExpiredFailures(entry, nowMs)
        if (entry.blockedUntilMs > nowMs) {
            return Decision(
                blocked = true,
                justTripped = false,
                failuresInWindow = entry.failures.size,
                remainingMillis = entry.blockedUntilMs - nowMs,
            )
        }
        if (entry.blockedUntilMs > 0L && nowMs >= entry.blockedUntilMs) {
            entry.blockedUntilMs = 0L
            entry.failures.clear()
        }
        entry.failures.addLast(nowMs)
        val count = entry.failures.size
        if (count >= countThreshold) {
            entry.trips += 1
            val shift = (entry.trips - 1).coerceIn(0, 6)
            val duration = (baseTimeoutMillis shl shift).coerceAtMost(maxTimeoutMillis)
            entry.blockedUntilMs = nowMs + duration
            return Decision(
                blocked = true,
                justTripped = true,
                failuresInWindow = count,
                remainingMillis = duration,
            )
        }
        return Decision(
            blocked = false,
            justTripped = false,
            failuresInWindow = count,
            remainingMillis = 0L,
        )
    }

    @Synchronized
    fun isBlocked(
        address: String?,
        direction: Direction,
        nowMs: Long,
    ): BlockInfo? {
        val normalized = normalize(address) ?: return null
        val key = Key(normalized, direction)
        val entry = entries[key] ?: return null
        pruneExpiredFailures(entry, nowMs)
        if (entry.blockedUntilMs <= nowMs) {
            if (entry.blockedUntilMs > 0L) {
                entry.blockedUntilMs = 0L
                entry.failures.clear()
            }
            return null
        }
        return BlockInfo(
            remainingMillis = entry.blockedUntilMs - nowMs,
            failuresInWindow = entry.failures.size,
            trips = entry.trips,
        )
    }

    @Synchronized
    fun recordHealthy(address: String?) {
        clearPeer(address)
    }

    @Synchronized
    fun clearPeer(address: String?) {
        val normalized = normalize(address) ?: return
        entries.remove(Key(normalized, Direction.OUTBOUND))
        entries.remove(Key(normalized, Direction.INBOUND))
    }

    @Synchronized
    fun clearAll() {
        entries.clear()
    }

    @Synchronized
    fun activeBlockedCount(nowMs: Long): Int {
        var count = 0
        entries.values.forEach { entry ->
            if (entry.blockedUntilMs > nowMs) count += 1
        }
        return count
    }

    private fun pruneExpiredFailures(
        entry: Entry,
        nowMs: Long,
    ) {
        val cutoff = nowMs - intervalMillis
        while (entry.failures.isNotEmpty()) {
            val head = entry.failures.first()
            if (head < cutoff || head > nowMs) {
                entry.failures.removeFirst()
            } else {
                break
            }
        }
    }

    private fun normalize(address: String?): String? = address?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)

    companion object {
        const val DEFAULT_COUNT_THRESHOLD = 3
        const val DEFAULT_INTERVAL_MILLIS = 45_000L
        const val DEFAULT_BASE_TIMEOUT_MILLIS = 120_000L
        const val DEFAULT_MAX_TIMEOUT_MILLIS = 300_000L
    }
}

/** 进程级 L7 风暴保护单例（供 ACL 入口、出站探测与 UI 状态条共用）。 */
object BtStormGuard {
    private val delegate = BtConnectionDenyList()

    @Volatile
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    fun recordFailure(
        address: String?,
        direction: BtConnectionDenyList.Direction,
        nowMs: Long = clock(),
    ): BtConnectionDenyList.Decision = delegate.recordFailure(address, direction, nowMs)

    fun isBlocked(
        address: String?,
        direction: BtConnectionDenyList.Direction,
        nowMs: Long = clock(),
    ): BtConnectionDenyList.BlockInfo? = delegate.isBlocked(address, direction, nowMs)

    fun recordHealthy(address: String?) = delegate.recordHealthy(address)

    fun clearPeer(address: String?) = delegate.clearPeer(address)

    fun clearAll() = delegate.clearAll()

    fun activeBlockedCount(nowMs: Long = clock()): Int = delegate.activeBlockedCount(nowMs)
}
