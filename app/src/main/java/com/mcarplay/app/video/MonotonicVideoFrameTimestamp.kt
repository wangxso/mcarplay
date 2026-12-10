package com.mcarplay.app.video

import com.mcarplay.app.airplay.TimingServer

/**
 * 主屏视频帧头时间戳分配器。
 *
 * 接收端要求同一 `video:main` 流的 PTS 严格递增。系统时钟在高频发送或恢复窗口内可能给出
 * 相同（甚至回退）的值，因此以微秒为粒度做 `max(now, previous + 1)`。同一 `ScreenSenderPlan`
 * 的初始与重建 sender 共用本实例，恢复时不会重置序列。
 */
internal class MonotonicVideoFrameTimestamp(
    private val nowNanos: () -> Long = TimingServer::ntpNanosNow,
) {
    private var lastMicros = 0L

    @Synchronized
    fun nextNanos(): Long {
        val nowMicros = nowNanos() / NANOS_PER_MICRO
        val nextMicros =
            if (lastMicros == 0L) {
                nowMicros
            } else {
                maxOf(nowMicros, lastMicros + 1L)
            }
        lastMicros = nextMicros
        return nextMicros * NANOS_PER_MICRO
    }

    private companion object {
        const val NANOS_PER_MICRO = 1_000L
    }
}
