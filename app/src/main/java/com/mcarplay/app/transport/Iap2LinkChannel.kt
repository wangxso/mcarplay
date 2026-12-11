package com.mcarplay.app.transport

import com.mcarplay.app.iap2.Iap2LinkEngine
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 链路通道：一个读线程 + 一个节奏线程驱动 [Iap2LinkEngine]，向会话层暴露
 * 阻塞式的 sendControl/recvControl 与 awaitReady。
 */
class Iap2LinkChannel(
    private val stream: DuplexStream,
    name: String = "iap2-link",
    private val role: Role = Role.INITIATOR,
    private val initialMaxOutgoing: Int = Iap2LinkEngine.DEFAULT_MAX_OUTGOING,
    private val waitForPeerMarker: Boolean = false,
    private val allowInSessionRestart: Boolean = false,
    private val log: (String) -> Unit = {},
) : Closeable {
    internal sealed class ReceiveEvent {
        data class Control(
            val packet: Iap2LinkEngine.Event.Control,
        ) : ReceiveEvent()

        data class NegotiationRestarted(
            val reason: String,
        ) : ReceiveEvent()

        data object Closed : ReceiveEvent()
    }

    enum class Role {
        INITIATOR,
        RESPONDER,
    }

    private val engine = Iap2LinkEngine(maxOutgoing = initialMaxOutgoing, waitForPeerMarker = waitForPeerMarker)
    private val lock = Object()
    private val receiveEvents = LinkedBlockingQueue<ReceiveEvent>()
    private val terminatedLatch = CountDownLatch(1)

    @Volatile
    private var terminated = false
    private var readySignalled = false

    /** 链路被引擎终止时的原因；null = 正常 close 或仍在运行。 */
    @Volatile
    var terminationReason: String? = null
        private set

    /** 对端最后一帧（含纯 ACK）的单调时钟毫秒；从未收到为 -1。 */
    @Volatile
    private var lastPeerFrameAtMillis = -1L

    /** 原始字节转储预算（每方向每连接），真车字节级对照用。 */
    private var rxDumpBudget = RAW_DUMP_LIMIT
    private var txDumpBudget = RAW_DUMP_LIMIT_TX

    /** 逐帧摘要日志预算（每方向每连接）。 */
    private var rxFrameLogs = 0
    private var txFrameLogs = 0
    private var probeReadLogs = 0

    val isAlive: Boolean get() = !terminated

    /** 测试用读线程栅栏：输入序号快照已取、引擎锁尚未获取。 */
    @Volatile
    internal var beforeInboundFeed: ((ByteArray) -> Unit)? = null

    /** 测试用读线程栅栏：模拟 read 已返回、输入序号快照尚未取的调度暂停。 */
    @Volatile
    internal var beforeInboundSnapshot: ((ByteArray, Int) -> Unit)? = null

    /** 测试用写线程栅栏：输出已取出、尚未交给同步传输层。 */
    @Volatile
    internal var beforeOutputHandoff: ((ByteArray) -> Unit)? = null

    /** 测试用读线程栅栏：旧代控制已清除且重启事件已入队。 */
    @Volatile
    internal var afterNegotiationRestart: (() -> Unit)? = null

    init {
        log("LINK: local initial maxOutgoing=$initialMaxOutgoing waitForPeerMarker=$waitForPeerMarker")
        if (waitForPeerMarker) engine.onPeerMarkerReceived = { log("LINK probe rx: peer marker") }
        engine.onPeerSynchronizationAdopted = { sync ->
            log(
                "LINK: 采纳对端会话表 maxOutgoing=${sync.maxOutgoing} maxLen=${sync.maxLength} " +
                    "sessions=" + sync.sessions.joinToString { "${it.id}/k${it.kind}/v${it.version}" },
            )
        }
        engine.onUnknownSessionData = { sessionId, size ->
            log("LINK: 丢弃未知会话 $sessionId 的数据帧（$size 字节）")
        }
        engine.onFrameReceived = { control, sequence, ack, sessionId, size ->
            lastPeerFrameAtMillis = nowMillis()
            // 真车调试关键观测：车机在识别阶段是否回帧、回什么（静默分歧全靠它定位）
            if (rxFrameLogs < FRAME_LOG_LIMIT) {
                rxFrameLogs++
                log(
                    "LINK rx: ctl=0x${"%02x".format(control)} seq=$sequence ack=$ack " +
                        "session=$sessionId len=$size",
                )
            }
        }
        engine.onFrameSent = { control, sequence, ack, sessionId, size ->
            if (txFrameLogs < FRAME_LOG_LIMIT) {
                txFrameLogs++
                log(
                    "LINK tx: ctl=0x${"%02x".format(control)} seq=$sequence ack=$ack " +
                        "session=$sessionId len=$size",
                )
            }
        }
        engine.rebuildOnNewSyn = allowInSessionRestart
        engine.closeOnNewSyn = !allowInSessionRestart
        Thread({ runReader() }, "$name-reader").apply {
            isDaemon = true
            start()
        }
        Thread({ runPacer() }, "$name-pacer").apply {
            isDaemon = true
            start()
        }
    }

    /** 等待链路协商完成（会话 10 可写）。 */
    fun awaitReady(timeoutMillis: Long): Boolean =
        synchronized(lock) {
            val deadline = System.nanoTime() + timeoutMillis.coerceAtLeast(0) * 1_000_000L
            while (!terminated && engine.state != Iap2LinkEngine.State.NORMAL) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) break
                try {
                    lock.wait((remainingNanos / 1_000_000L).coerceAtLeast(1))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            !terminated && engine.state == Iap2LinkEngine.State.NORMAL
        }

    /** 对端最后一帧距今的毫秒数；从未收到过对端帧返回 null。只用于诊断日志。 */
    fun millisSinceLastPeerFrame(): Long? = lastPeerFrameAtMillis.takeIf { it >= 0 }?.let { nowMillis() - it }

    /**
     * 等待链路终结（[close] 或读写失败），最多 [timeoutMillis]；返回是否已终结。
     * 可被中断：调用方若需要在已中断状态下等待，先清除中断标志、等完再恢复。
     */
    fun awaitTerminated(timeoutMillis: Long): Boolean = terminatedLatch.await(timeoutMillis, TimeUnit.MILLISECONDS) || terminated

    /** 对端协商的最大控制载荷（已扣除帧头与校验和），协商前为 null。 */
    fun peerMaxControlPayload(): Int? = synchronized(lock) { engine.peerSynchronization?.maxLength?.minus(Iap2LinkEngine.HEADER_BYTES + 1) }

    /** 排入一个完整控制载荷；链路已死返回 false。窗口满时内部积压，由 ACK 驱动发出。 */
    fun sendControl(
        bytes: ByteArray,
        awaitAck: Boolean = true,
        holdStopAndWaitSlot: Boolean = false,
        onSent: ((Int) -> Unit)? = null,
    ): Boolean {
        synchronized(lock) {
            if (terminated) return false
            val accepted = engine.sendControl(bytes, nowMillis(), awaitAck, holdStopAndWaitSlot, onSent)
            drainOutputLocked()
            return accepted
        }
    }

    /** 取下一个控制载荷；超时或链路结束返回 null。 */
    fun recvControl(timeoutMillis: Long): ByteArray? {
        val deadline = System.nanoTime() + timeoutMillis.coerceAtLeast(0) * 1_000_000L
        while (true) {
            val remainingMillis =
                if (timeoutMillis == Long.MAX_VALUE) {
                    Long.MAX_VALUE
                } else {
                    ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(0)
                }
            when (val event = recvLinkEvent(remainingMillis)) {
                is ReceiveEvent.Control -> return event.packet.bytes
                is ReceiveEvent.NegotiationRestarted -> continue
                ReceiveEvent.Closed, null -> return null
            }
        }
    }

    internal fun recvLinkEvent(timeoutMillis: Long): ReceiveEvent? {
        if (timeoutMillis == 0L && terminated && receiveEvents.isEmpty()) return null
        val polled =
            try {
                receiveEvents.poll(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        return polled
    }

    /** 回放车机主动重启协商；只供协议测试构造同 socket 第二代握手。 */
    internal fun restartNegotiationForTest() {
        synchronized(lock) {
            if (terminated) return
            engine.restartNegotiation(nowMillis())
            processEventsLocked()
            drainOutputLocked()
            signalReadyLocked()
        }
    }

    override fun close() {
        finish(null)
    }

    // ---- 内部 ----

    private fun runReader() {
        try {
            synchronized(lock) {
                when (role) {
                    Role.INITIATOR -> engine.start(nowMillis())
                    Role.RESPONDER -> engine.startBluetoothResponder()
                }
                drainOutputLocked()
            }
            val buffer = ByteArray(4096)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) {
                    finish(null)
                    return
                }
                if (count == 0) continue
                beforeInboundSnapshot?.invoke(buffer, count)
                val sentSequenceAtArrival = engine.sentSequenceAtWireSnapshot()
                val bytes = buffer.copyOf(count)
                beforeInboundFeed?.invoke(bytes)
                synchronized(lock) {
                    if (terminated) return
                    if (waitForPeerMarker && !readySignalled && probeReadLogs < PROBE_READ_LOG_LIMIT) {
                        probeReadLogs++
                        log("LINK probe rx: bytes=$count")
                    }
                    dumpInbound(bytes)
                    engine.feed(bytes, nowMillis(), sentSequenceAtArrival)
                    processEventsLocked()
                    drainOutputLocked()
                    signalReadyLocked()
                }
            }
        } catch (error: Throwable) {
            finish(error.message ?: error.javaClass.simpleName)
        }
    }

    /**
     * 原始字节抓包（真车字节级对照的唯一手段）：每方向仅转储前
     * [RAW_DUMP_LIMIT] 字节，防止长期会话日志爆炸。
     */
    private fun dumpInbound(bytes: ByteArray) {
        if (bytes.isEmpty() || rxDumpBudget <= 0) return
        val shown = minOf(bytes.size, rxDumpBudget)
        log("RAW rx: " + bytes.copyOf(shown).joinToString(" ") { "%02x".format(it) })
        rxDumpBudget -= shown
    }

    private fun runPacer() {
        while (!terminated) {
            val deadline: Long?
            synchronized(lock) {
                if (terminated) return
                engine.advanceTime(nowMillis())
                processEventsLocked()
                drainOutputLocked()
                signalReadyLocked()
                deadline = engine.nextDeadlineMillis()
                if (deadline == null) {
                    try {
                        lock.wait(PACER_POLL_MILLIS)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            }
            if (deadline != null) {
                val sleep = (deadline - nowMillis()).coerceIn(1, PACER_POLL_MILLIS)
                try {
                    Thread.sleep(sleep)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    /** 持锁调用：抽取引擎事件并搬运输出。 */
    private fun processEventsLocked() {
        while (true) {
            when (val event = engine.pollEvent() ?: return) {
                is Iap2LinkEngine.Event.Control -> {
                    if (!receiveEvents.offer(ReceiveEvent.Control(event))) {
                        engine.feedEof()
                        return
                    }
                }

                is Iap2LinkEngine.Event.NegotiationRestarted -> {
                    // 旧代控制消息不得跨过重启代次交给上层；重启事件之后已经排入的
                    // 新代消息保持不变。
                    receiveEvents.removeIf { it is ReceiveEvent.Control }
                    receiveEvents.offer(ReceiveEvent.NegotiationRestarted(event.reason))
                    afterNegotiationRestart?.invoke()
                    log("LINK: ${event.reason}——保留 socket，等待上层重跑认证")
                }

                is Iap2LinkEngine.Event.Dead -> {
                    finishLocked(event.reason?.let { IOException(it) })
                    signalReadyLocked()
                    return
                }
            }
        }
    }

    private fun drainOutputLocked() {
        val bytes = engine.takeOutput(markAsHandedToWire = false)
        if (bytes.isEmpty()) return
        dumpOutbound(bytes)
        beforeOutputHandoff?.invoke(bytes)
        try {
            engine.beginOutputHandoff()
            stream.write(bytes)
            engine.markOutputHandedToWire()
        } catch (error: IOException) {
            engine.abortOutputHandoff()
            finishLocked(error)
        }
        signalReadyLocked()
    }

    private fun dumpOutbound(bytes: ByteArray) {
        if (txDumpBudget <= 0) return
        val shown = minOf(bytes.size, txDumpBudget)
        log("RAW tx: " + bytes.copyOf(shown).joinToString(" ") { "%02x".format(it) })
        txDumpBudget -= shown
    }

    private fun signalReadyLocked() {
        if (!readySignalled && engine.state == Iap2LinkEngine.State.NORMAL) readySignalled = true
        lock.notifyAll()
    }

    private fun finish(reason: String?) {
        synchronized(lock) { finishLocked(reason?.let { IOException(it) }) }
    }

    private fun finishLocked(failure: IOException?) {
        if (terminated) return
        terminated = true
        terminationReason = failure?.message
        receiveEvents.offer(ReceiveEvent.Closed)
        lock.notifyAll()
        runCatching { stream.close() }
        terminatedLatch.countDown()
        if (failure != null) {
            log("LINK closed: ${failure.message}")
        } else {
            log("LINK closed")
        }
    }

    private fun nowMillis(): Long = System.nanoTime() / 1_000_000L

    private companion object {
        const val PACER_POLL_MILLIS = 20L
        const val PROBE_READ_LOG_LIMIT = 8

        /** 原始字节转储预算：rx 需覆盖车机全部协商帧（Audi 实测约 140B），给 512B 余量。 */
        // 预算按字节计。曾为 512/256：一次完整 bring-up 都盖不住（0x1D01 单帧即 565B），
        // 提取重放 fixture（tools/extract_car_fixtures.py）会缺尾部——提到 4096 覆盖
        // 整个识别/MFi/凭据交换，长会话靠预算封顶防日志爆炸
        const val RAW_DUMP_LIMIT = 4096
        const val RAW_DUMP_LIMIT_TX = 4096

        /** 逐帧摘要日志上限（每方向每连接）。 */
        const val FRAME_LOG_LIMIT = 40
    }
}
