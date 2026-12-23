package com.mcarplay.app.airplay

import java.util.EnumMap

/**
 * C2 observe-only liveness monitor for AirPlay control, RTSP `/feedback`, UDP keep-alive,
 * and media stream channels.
 *
 * Strictly diagnostic/observational: records per-channel health (`2_017 ms` probe due,
 * `10_000 ms` stalled, and repeat stall notifications every `180_000 ms` while stalled)
 * with explicit fault precedence (`TCP_CONTROL` > `RTSP_FEEDBACK` > `MEDIA_STREAM` >
 * `UDP_KEEPALIVE`). Real transport failures arrive through independent disconnect callbacks
 * and immediately produce [State.CONFIRMED_DISCONNECTED] without waiting for any timeout.
 *
 * `UDP_KEEPALIVE` thresholds are calibrated against mcarplay's `2_000 ms` UDP send cadence:
 * a send stays healthy through `3_999 ms`, becomes `PROBE_DUE` at `4_000 ms` (interval plus
 * `2_000 ms` grace), and `STALLED` at `10_000 ms`, while remaining advisory-only.
 */
class AirPlayLivenessMonitor(
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    udpKeepAliveIntervalMs: Long = DEFAULT_UDP_KEEPALIVE_INTERVAL_MS,
) {
    private val udpIntervalMs: Long = udpKeepAliveIntervalMs.coerceAtLeast(1_000L)
    val udpProbeThresholdMs: Long = udpIntervalMs + UDP_KEEPALIVE_PROBE_GRACE_MS
    val udpStalledThresholdMs: Long = maxOf(STALLED_THRESHOLD_MS, udpIntervalMs * 2L, udpProbeThresholdMs + 1_000L)

    enum class Channel(
        val priority: Int,
    ) {
        TCP_CONTROL(priority = 4),
        RTSP_FEEDBACK(priority = 3),
        MEDIA_STREAM(priority = 2),
        UDP_KEEPALIVE(priority = 1),
    }

    enum class State(
        val severity: Int,
    ) {
        IDLE(0),
        HEALTHY(1),
        PROBE_DUE(2),
        STALLED(3),
        CONFIRMED_DISCONNECTED(4),
    }

    data class ChannelSnapshot(
        val channel: Channel,
        val state: State,
        val silentMs: Long,
        val errorCount: Int,
        val stalledNotificationCount: Int = 0,
        val lastDetail: String? = null,
    )

    data class Snapshot(
        val overallState: State,
        val dominantChannel: Channel?,
        val confirmedDisconnected: Boolean,
        val confirmedDisconnectReason: String?,
        val channels: Map<Channel, ChannelSnapshot>,
        val stopping: Boolean = false,
        val stalledNotificationCount: Int = 0,
    ) {
        fun describe(): String {
            val dominant = dominantChannel?.name ?: "NONE"
            val summary =
                Channel.entries.joinToString(" ") { ch ->
                    val snap = channels[ch]
                    if (snap == null || snap.state == State.IDLE) {
                        "${ch.name}=IDLE"
                    } else {
                        val noticePart = if (snap.stalledNotificationCount > 0) ",notice=${snap.stalledNotificationCount}" else ""
                        "${ch.name}=${snap.state.name}(${snap.silentMs}ms,err=${snap.errorCount}$noticePart)"
                    }
                }
            val stallNoticePart =
                if (overallState == State.STALLED && stalledNotificationCount > 0) {
                    " stallNotice=$stalledNotificationCount"
                } else {
                    ""
                }
            val reasonPart = confirmedDisconnectReason?.let { " reason=$it" }.orEmpty()
            val stoppingPart = if (stopping && !confirmedDisconnected) " stopping=true" else ""
            return "overall=${overallState.name} dominant=$dominant$stallNoticePart$reasonPart$stoppingPart | $summary"
        }
    }

    private class ChannelTracker(
        var active: Boolean = false,
        var lastActivityMs: Long = 0L,
        var errorCount: Int = 0,
        var confirmedDisconnect: Boolean = false,
        var suspended: Boolean = false,
        var lastDetail: String? = null,
    ) {
        fun reset() {
            active = false
            lastActivityMs = 0L
            errorCount = 0
            confirmedDisconnect = false
            suspended = false
            lastDetail = null
        }
    }

    private val lock = Any()
    private val trackers =
        EnumMap<Channel, ChannelTracker>(Channel::class.java).apply {
            Channel.entries.forEach { put(it, ChannelTracker()) }
        }
    private var stoppingIntent: Boolean = false
    private var stoppingDetail: String? = null

    fun resetForNewConnection() {
        synchronized(lock) {
            trackers.values.forEach(ChannelTracker::reset)
            stoppingIntent = false
            stoppingDetail = null
        }
    }

    fun recordOrderlyStopping(reason: String = "orderly_stop") {
        synchronized(lock) {
            stoppingIntent = true
            stoppingDetail = reason
        }
    }

    fun recordTcpConnected() {
        val now = nowMillis()
        synchronized(lock) {
            val tcp = trackers.getValue(Channel.TCP_CONTROL)
            tcp.active = true
            tcp.lastActivityMs = now
            tcp.confirmedDisconnect = false
            tcp.lastDetail = "connected"
            stoppingIntent = false
            stoppingDetail = null
        }
    }

    fun recordTcpConfirmedDisconnect(reason: String? = null) {
        val now = nowMillis()
        synchronized(lock) {
            val tcp = trackers.getValue(Channel.TCP_CONTROL)
            if (tcp.confirmedDisconnect) return
            tcp.active = true
            tcp.lastActivityMs = now
            tcp.confirmedDisconnect = true
            tcp.lastDetail = reason ?: "socket_closed"
        }
    }

    fun recordRtspFeedbackStarted() {
        val now = nowMillis()
        synchronized(lock) {
            val feedback = trackers.getValue(Channel.RTSP_FEEDBACK)
            if (!feedback.active) {
                feedback.active = true
                feedback.lastActivityMs = now
                feedback.confirmedDisconnect = false
                feedback.lastDetail = "started"
            }
        }
    }

    fun recordRtspFeedbackOk() {
        val now = nowMillis()
        synchronized(lock) {
            val feedback = trackers.getValue(Channel.RTSP_FEEDBACK)
            feedback.active = true
            feedback.lastActivityMs = now
            feedback.confirmedDisconnect = false
            feedback.lastDetail = "ok"
            val tcp = trackers.getValue(Channel.TCP_CONTROL)
            if (tcp.active && !tcp.confirmedDisconnect) {
                tcp.lastActivityMs = now
            }
        }
    }

    fun recordRtspFeedbackError(reason: String? = null) {
        val now = nowMillis()
        synchronized(lock) {
            val feedback = trackers.getValue(Channel.RTSP_FEEDBACK)
            if (!feedback.active) feedback.lastActivityMs = now
            feedback.active = true
            feedback.errorCount += 1
            feedback.lastDetail = reason ?: "feedback_error"
        }
    }

    fun recordUdpKeepAliveSent() {
        val now = nowMillis()
        synchronized(lock) {
            val udp = trackers.getValue(Channel.UDP_KEEPALIVE)
            udp.active = true
            udp.lastActivityMs = now
            udp.confirmedDisconnect = false
            udp.lastDetail = "sent"
        }
    }

    fun recordUdpKeepAliveError(reason: String? = null) {
        val now = nowMillis()
        synchronized(lock) {
            val udp = trackers.getValue(Channel.UDP_KEEPALIVE)
            if (!udp.active) udp.lastActivityMs = now
            udp.active = true
            udp.errorCount += 1
            udp.lastDetail = reason ?: "udp_error"
        }
    }

    fun recordMediaStreamActive(clearSuspended: Boolean = true) {
        val now = nowMillis()
        synchronized(lock) {
            val media = trackers.getValue(Channel.MEDIA_STREAM)
            media.active = true
            media.lastActivityMs = now
            media.confirmedDisconnect = false
            if (clearSuspended) media.suspended = false
            media.lastDetail = "active"
        }
    }

    fun recordMediaStreamSuspended(suspended: Boolean) {
        val now = nowMillis()
        synchronized(lock) {
            val media = trackers.getValue(Channel.MEDIA_STREAM)
            if (media.confirmedDisconnect) return
            media.suspended = suspended
            if (suspended) {
                media.lastDetail = "suspended"
            } else if (media.active) {
                media.lastActivityMs = now
                media.lastDetail = "resumed"
            }
        }
    }

    fun recordMediaStreamDisconnected(reason: String? = null) {
        val now = nowMillis()
        synchronized(lock) {
            val media = trackers.getValue(Channel.MEDIA_STREAM)
            media.active = true
            media.lastActivityMs = now
            media.confirmedDisconnect = true
            media.suspended = false
            media.lastDetail = reason ?: "media_closed"
        }
    }

    fun snapshot(): Snapshot {
        val now = nowMillis()
        synchronized(lock) {
            val snapshots = EnumMap<Channel, ChannelSnapshot>(Channel::class.java)
            Channel.entries.forEach { ch ->
                val tracker = trackers.getValue(ch)
                snapshots[ch] = evaluateChannel(ch, tracker, now)
            }
            val tcp = snapshots.getValue(Channel.TCP_CONTROL)
            val dominant =
                snapshots.values
                    .filter { it.state != State.IDLE }
                    .maxWithOrNull(
                        compareBy<ChannelSnapshot> { effectiveSeverity(it) }
                            .thenBy { it.channel.priority },
                    )
            val confirmedChannel =
                when {
                    tcp.state == State.CONFIRMED_DISCONNECTED -> tcp
                    dominant?.state == State.CONFIRMED_DISCONNECTED -> dominant
                    else -> null
                }
            val confirmed = confirmedChannel != null
            val overallState =
                when {
                    confirmed -> State.CONFIRMED_DISCONNECTED
                    dominant == null -> State.IDLE
                    dominant.channel == Channel.UDP_KEEPALIVE && dominant.state.severity > State.HEALTHY.severity -> State.HEALTHY
                    else -> dominant.state
                }
            val stalledNotificationCount =
                if (overallState == State.STALLED) {
                    dominant?.stalledNotificationCount ?: 0
                } else {
                    0
                }
            return Snapshot(
                overallState = overallState,
                dominantChannel = dominant?.channel,
                confirmedDisconnected = confirmed,
                confirmedDisconnectReason = confirmedChannel?.lastDetail,
                channels = snapshots.toMap(),
                stopping = stoppingIntent,
                stalledNotificationCount = stalledNotificationCount,
            )
        }
    }

    private fun evaluateChannel(
        channel: Channel,
        tracker: ChannelTracker,
        now: Long,
    ): ChannelSnapshot {
        if (!tracker.active) {
            return ChannelSnapshot(channel, State.IDLE, silentMs = 0L, errorCount = tracker.errorCount, lastDetail = tracker.lastDetail)
        }
        val silentMs = (now - tracker.lastActivityMs).coerceAtLeast(0L)
        if (tracker.confirmedDisconnect) {
            return ChannelSnapshot(
                channel = channel,
                state = State.CONFIRMED_DISCONNECTED,
                silentMs = silentMs,
                errorCount = tracker.errorCount,
                lastDetail = tracker.lastDetail,
            )
        }
        if (tracker.suspended) {
            return ChannelSnapshot(
                channel = channel,
                state = State.IDLE,
                silentMs = 0L,
                errorCount = tracker.errorCount,
                lastDetail = tracker.lastDetail,
            )
        }
        val state =
            when (channel) {
                Channel.TCP_CONTROL -> State.HEALTHY
                Channel.UDP_KEEPALIVE ->
                    when {
                        silentMs >= udpStalledThresholdMs -> State.STALLED
                        silentMs >= udpProbeThresholdMs -> State.PROBE_DUE
                        else -> State.HEALTHY
                    }
                Channel.RTSP_FEEDBACK,
                Channel.MEDIA_STREAM,
                ->
                    when {
                        silentMs >= STALLED_THRESHOLD_MS -> State.STALLED
                        silentMs >= PROBE_THRESHOLD_MS -> State.PROBE_DUE
                        else -> State.HEALTHY
                    }
            }
        val stalledNotificationCount =
            if (state == State.STALLED && channel != Channel.UDP_KEEPALIVE) {
                val repeats =
                    ((silentMs - STALLED_THRESHOLD_MS) / STALLED_REPEAT_NOTIFY_INTERVAL_MS)
                        .coerceAtMost(Int.MAX_VALUE - 1L)
                        .toInt()
                1 + repeats
            } else {
                0
            }
        return ChannelSnapshot(
            channel = channel,
            state = state,
            silentMs = silentMs,
            errorCount = tracker.errorCount,
            stalledNotificationCount = stalledNotificationCount,
            lastDetail = tracker.lastDetail,
        )
    }

    /**
     * UDP keep-alive is advisory: it cannot promote overall liveness into PROBE_DUE, STALLED,
     * or CONFIRMED_DISCONNECTED, nor can UDP silence supersede an active HEALTHY TCP/RTSP channel.
     */
    private fun effectiveSeverity(snap: ChannelSnapshot): Int =
        if (snap.channel == Channel.UDP_KEEPALIVE) {
            minOf(snap.state.severity, State.HEALTHY.severity)
        } else {
            snap.state.severity
        }

    companion object {
        const val PROBE_THRESHOLD_MS = 2_017L
        const val STALLED_THRESHOLD_MS = 10_000L
        const val STALLED_REPEAT_NOTIFY_INTERVAL_MS = 180_000L
        const val DEFAULT_UDP_KEEPALIVE_INTERVAL_MS = 2_000L
        const val UDP_KEEPALIVE_PROBE_GRACE_MS = 2_000L
        const val UDP_KEEPALIVE_PROBE_THRESHOLD_MS = DEFAULT_UDP_KEEPALIVE_INTERVAL_MS + UDP_KEEPALIVE_PROBE_GRACE_MS
        const val UDP_KEEPALIVE_STALLED_THRESHOLD_MS = STALLED_THRESHOLD_MS
    }
}
