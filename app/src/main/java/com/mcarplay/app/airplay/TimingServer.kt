package com.mcarplay.app.airplay

import com.mcarplay.app.net.SocketLease
import java.net.DatagramPacket
import java.net.DatagramSocket

/**
 * AirPlay 计时服务（NTP over RTCP，对照 catplay clock/timing_server.rs + rtcp_timesync.rs）。
 *
 * 初始 SETUP 通告本端口（timingPort）；车机（媒体时钟主）向它发 32 字节 timesync 请求，
 * 我们按 NTP 语义应答：t1=回显请求 t3（客户端发送时刻）、t2=本地接收时刻、t3=本地发送时刻。
 * 缺失时序：此前通告 timingPort=0，车机无法与我们同步媒体时钟——屏幕流 SETUP 被 400 的
 * 头号嫌疑（catplay 真车实现始终绑定真实端口）。
 *
 * 线格式（大端）：[0x80][pt][length=7][rtp_ts=0][t1(8)][t2(8)][t3(8)]，
 * pt：0xD2 请求 / 0xD3 应答；时间 = NTP 64 位（秒<<32 | 2^32 分数），取自单调时钟并平移到 1900 纪元。
 */
class TimingServer(
    private val log: (String) -> Unit = {},
    private val socketLease: SocketLease? = null,
) {
    private var socket: DatagramSocket? = null

    @Volatile
    private var running = false

    /** 收到的 timesync 请求计数（诊断：车机是否真的来同步媒体时钟）。 */
    private var syncRequests = 0L
    private var lastSyncLogAt = 0L

    /** 车机时钟与本机单调时钟之差（诊断：漂移或跳变会让车机按错误时刻排帧）。 */
    @Volatile
    private var clockTracker = ClockOffsetTracker()

    /** 非 timesync 包计数（诊断：有没有别的 UDP 报文打到这个端口）。 */
    private var unexpected = 0L

    val port: Int get() = socket?.localPort ?: 0

    fun start(): Boolean {
        if (port != 0 && running) return true
        clockTracker = ClockOffsetTracker()
        return try {
            val s = socketLease?.udp() ?: DatagramSocket()
            s.reuseAddress = true
            socket = s
            running = true
            Thread({ loop(s) }, "airplay-timing").apply {
                isDaemon = true
                start()
            }
            true
        } catch (error: Exception) {
            log("TIMING: 启动失败 - ${error.message}")
            false
        }
    }

    fun stop() {
        running = false
        socket?.close()
        socket = null
    }

    private fun loop(s: DatagramSocket) {
        val buffer = ByteArray(256)
        while (running) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                s.receive(packet)
            } catch (_: Exception) {
                return // socket closed
            }
            val request = buffer.copyOfRange(0, packet.length)
            val nowNanos = ntpNanosNow()
            val response = buildResponse(request, nowNanos)
            if (response == null) {
                unexpected++
                if (unexpected <= 5) {
                    log("TIMING: 收到非 timesync 报文 ${request.size}B（累计 $unexpected）")
                }
                continue
            }
            syncRequests++
            val clockNote = clockTracker.record(requestTransmitNanos(request), nowNanos)
            val now = System.currentTimeMillis()
            if (syncRequests <= 3 || now - lastSyncLogAt >= 30_000L || clockNote.jumped) {
                lastSyncLogAt = now
                log("TIMING: timesync 应答 #$syncRequests → ${packet.address.hostAddress}:${packet.port}；${clockNote.text}")
            }
            try {
                s.send(DatagramPacket(response, response.size, packet.address, packet.port))
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val PT_TIMESYNC_REQUEST: Byte = 0xD2.toByte()
        private const val PT_TIMESYNC_RESPONSE: Byte = 0xD3.toByte()
        private const val PACKET_BYTES = 32

        /** 1900-01-01（NTP 纪元）到 1970-01-01（Unix 纪元）的秒数。 */
        private const val NTP_UNIX_OFFSET_SECONDS = 2_208_988_800L

        /**
         * 单调时钟 → NTP 纪元纳秒的固定偏移（进程内只取一次墙钟，之后不随墙钟跳变）。
         * 使用 1900 纪元 NTP；此前直接用开机以来的纳秒，
         * NTP 值只有约 40 位：DiPlay 0.2.22 把同步后的时间按 BigInteger 编进 /feedback 应答，
         * 6 字节的值触发其 bplist 编码越界，每次 /feedback 都回 500（2026-10-30 有线台架）。
         */
        private val epochOffsetNanos: Long by lazy {
            val wallMillis = System.currentTimeMillis()
            NTP_UNIX_OFFSET_SECONDS * 1_000_000_000L + wallMillis * 1_000_000L - System.nanoTime()
        }

        /** 当前 NTP 纪元纳秒（单调递增，供 timesync 应答与音频同步包共用同一时钟）。 */
        fun ntpNanosNow(): Long = System.nanoTime() + epochOffsetNanos

        /** 当前时刻的 NTP 64 位大端时间戳。 */
        fun ntpNow(): ByteArray = ntpFromNanos(ntpNanosNow())

        /**
         * 构造 timesync 应答；非 timesync 请求返回 null。
         * [nowNanos]：NTP 纪元纳秒（运行时取 [ntpNanosNow]；测试可传任意起点，差值计算只用相对量）。
         */
        fun buildResponse(
            request: ByteArray,
            nowNanos: Long,
        ): ByteArray? {
            if (request.size < PACKET_BYTES) return null
            val version = (request[0].toInt() and 0xFF) shr 6
            if (version != 2) return null
            if (request[1] != PT_TIMESYNC_REQUEST) return null
            val length = ((request[2].toInt() and 0xFF) shl 8) or (request[3].toInt() and 0xFF)
            if (length != PACKET_BYTES / 4 - 1) return null

            val response = ByteArray(PACKET_BYTES)
            response[0] = (2 shl 6).toByte()
            response[1] = PT_TIMESYNC_RESPONSE
            response[2] = 0
            response[3] = (PACKET_BYTES / 4 - 1).toByte()
            // rtp_ts(4..8) = 0
            System.arraycopy(request, 24, response, 8, 8) // t1 = 请求的 t3（ntp_xmit 回显）
            val now = ntpFromNanos(nowNanos)
            System.arraycopy(now, 0, response, 16, 8) // t2 = 接收时刻
            System.arraycopy(now, 0, response, 24, 8) // t3 = 发送时刻
            return response
        }

        /** 请求的 t3（车机发送时刻，NTP 64 位大端，字节 24..32）换算为纳秒。 */
        fun requestTransmitNanos(request: ByteArray): Long {
            var packed = 0L
            for (index in 24 until 32) packed = (packed shl 8) or (request[index].toLong() and 0xFF)
            val secs = packed ushr 32
            val frac = packed and 0xFFFF_FFFFL
            return secs * 1_000_000_000L + (frac * 1_000_000_000L ushr 32)
        }

        /** 单调纳秒 → NTP 64 位（秒<<32 | (纳秒分数 * 2^32 / 1e9)），大端 8 字节。 */
        fun ntpFromNanos(nanos: Long): ByteArray {
            val secs = Math.floorDiv(nanos, 1_000_000_000L)
            val fracNanos = Math.floorMod(nanos, 1_000_000_000L)
            val frac = (fracNanos.toLong() shl 32) / 1_000_000_000L
            val packed = (secs shl 32) or (frac and 0xFFFF_FFFFL)
            return ByteArray(8) { index -> (packed ushr (8 * (7 - index))).toByte() }
        }
    }
}

/**
 * 跟踪「本机时钟 − 车机时钟」：首个样本为基准，之后报告相对基准的漂移与请求间隔。
 * 两端时钟起点不同，绝对差值本身无意义；漂移持续增大或突然跳变（> [jumpMillis]）才是异常信号。
 */
internal class ClockOffsetTracker(
    private val jumpMillis: Long = 50L,
    private val rebaseMillis: Long = 3_600_000L,
) {
    data class Note(
        val text: String,
        val jumped: Boolean,
    )

    private var baseOffsetNanos: Long? = null
    private var lastOffsetNanos = 0L
    private var lastLocalNanos = 0L
    private var firstLocalNanos = 0L
    private var maxIntervalMillis = 0L

    fun record(
        receiverNanos: Long,
        localNanos: Long,
    ): Note {
        val offset = localNanos - receiverNanos
        val base = baseOffsetNanos
        if (base == null) {
            baseOffsetNanos = offset
            lastOffsetNanos = offset
            lastLocalNanos = localNanos
            firstLocalNanos = localNanos
            return Note("车机时钟基准已记录", jumped = false)
        }
        val intervalMillis = (localNanos - lastLocalNanos) / 1_000_000L
        if (intervalMillis > maxIntervalMillis) maxIntervalMillis = intervalMillis
        // 车机首个请求可能用另一个时间基准（帕萨特 2026-11-01：第 1、2 个请求的时钟差相差约 70 年，接近 NTP 与 Unix 纪元之差），
        // 超过 [rebaseMillis] 的差值不是漂移，换基准重算
        val stepFromLast = (offset - lastOffsetNanos) / 1_000_000L
        if (kotlin.math.abs(stepFromLast) > rebaseMillis) {
            baseOffsetNanos = offset
            lastOffsetNanos = offset
            lastLocalNanos = localNanos
            firstLocalNanos = localNanos
            return Note("车机时钟换基准（与上一请求相差 ${stepFromLast / 1000}s，按新基准重算漂移）", jumped = true)
        }
        val driftMillis = (offset - base) / 1_000_000.0
        val stepMillis = (offset - lastOffsetNanos) / 1_000_000L
        val elapsedMinutes = (localNanos - firstLocalNanos) / 60_000_000_000.0
        lastOffsetNanos = offset
        lastLocalNanos = localNanos
        val jumped = kotlin.math.abs(stepMillis) > jumpMillis
        val rate = if (elapsedMinutes > 0.05) " (%.2fms/min)".format(driftMillis / elapsedMinutes) else ""
        return Note(
            "相对车机时钟漂移 %.1fms$rate，本次间隔 ${intervalMillis}ms（最长 ${maxIntervalMillis}ms）".format(driftMillis) +
                if (jumped) "，时钟差跳变 ${stepMillis}ms" else "",
            jumped,
        )
    }
}
