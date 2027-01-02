package com.mcarplay.app.iap2

import java.io.ByteArrayOutputStream
import java.util.ArrayDeque

/** 手机端回显 SYN|ACK 时声明的发送窗口（真机 iPhone / AADisplay 同值 0x7F）。 */
private const val PHONE_DECLARED_MAX_OUTGOING = Iap2LinkEngine.MAX_OUTGOING_LIMIT

/**
 * iAP2 链路引擎（发送端实现；链路层协议对称，本实现按「发起方」工作）。
 *
 * 握手（无线模式，手机为发起方——DiPlay/xcertplay 的 openWireless 以
 * initiateNegotiation=false 等待手机发起）：
 *  1. start() 发送 marker `FF 55 02 00 EE 10`，随即发送同步包（FF5A 帧，
 *     control=0x80，载荷 = SynchronizationPayload）
 *  2. 对端收到 marker 后进入协商并发送自己的同步包；双方收到同步包即回 ACK
 *  3. 协商状态下收到 ACK 即进入 NORMAL（控制会话 10 可用）
 *
 * 数据帧：control=0x40（捎带 ACK），seq=发送序号（u8 回绕，初始 99），
 * ack=已按序收到的最新序号，sessionId=10。对端 marker 会被帧头扫描自然丢弃。
 *
 * 协议语义参照 reference/xcertplay transport/Iap2LinkEngine.kt（独立重写）。
 * 简化项（RFCOMM 为可靠有序流）：不做乱序缓冲与主动 EAK，保留重复帧检测、
 * 发送窗口与重传计时。
 */
class Iap2LinkEngine(
    private val maxOutgoing: Int = DEFAULT_MAX_OUTGOING,
    private val retransmissionTimeoutMillis: Long = 4_000L,
    private val maxRetransmissions: Int = 4,
    private val waitForPeerMarker: Boolean = false,
) {
    enum class State { IDLE, NEGOTIATING, NORMAL, DEAD }

    data class SessionDescriptor(
        val id: Int,
        val kind: Int,
        val version: Int,
    )

    data class SynchronizationPayload(
        val maxOutgoing: Int,
        val maxLength: Int,
        val retransmissionTimeoutMillis: Int,
        val acknowledgementTimeoutMillis: Int,
        val maxRetransmissions: Int,
        val maxAcknowledgements: Int,
        val sessions: List<SessionDescriptor>,
    ) {
        fun encode(): ByteArray {
            val out = ByteArrayOutputStream(10 + sessions.size * 3)
            out.write(SYNCHRONIZATION_VERSION)
            out.write(maxOutgoing)
            writeU16(out, maxLength)
            writeU16(out, retransmissionTimeoutMillis)
            writeU16(out, acknowledgementTimeoutMillis)
            out.write(maxRetransmissions)
            out.write(maxAcknowledgements)
            sessions.forEach {
                out.write(it.id)
                out.write(it.kind)
                out.write(it.version)
            }
            return out.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SynchronizationPayload? {
                if (bytes.size < 10 || u8(bytes[0]) != SYNCHRONIZATION_VERSION) return null
                val sessions = ArrayList<SessionDescriptor>()
                var offset = 10
                while (offset + 3 <= bytes.size) {
                    sessions +=
                        SessionDescriptor(
                            u8(bytes[offset]),
                            u8(bytes[offset + 1]),
                            u8(bytes[offset + 2]),
                        )
                    offset += 3
                }
                return SynchronizationPayload(
                    maxOutgoing = u8(bytes[1]),
                    maxLength = readU16(bytes, 2),
                    retransmissionTimeoutMillis = readU16(bytes, 4),
                    acknowledgementTimeoutMillis = readU16(bytes, 6),
                    maxRetransmissions = u8(bytes[8]),
                    maxAcknowledgements = u8(bytes[9]),
                    sessions = sessions,
                )
            }
        }
    }

    sealed class Event {
        class Control(
            val bytes: ByteArray,
            /** 仅保留在接收本帧时已成立的对端 ACK，供上层关联请求。 */
            val acknowledgement: Int?,
        ) : Event()

        class Dead(
            val reason: String?,
        ) : Event()
    }

    private class Packet(
        var sequence: Int,
        val payload: ByteArray,
        var retransmissions: Int = 0,
        var deadlineMillis: Long = 0,
        val awaitAck: Boolean = true,
        val holdStopAndWaitSlot: Boolean = false,
        val onSent: ((Int) -> Unit)? = null,
        val sessionId: Int? = null,
    )

    private data class OutputHandoff(
        val handedToWireSequence: Int? = null,
        val inProgressSequence: Int? = null,
    )

    var state: State = State.IDLE
        private set
    var peerSynchronization: SynchronizationPayload? = null
        private set

    private var sentSequence = INITIAL_SEQUENCE

    @Volatile
    private var outputHandoff = OutputHandoff()
    private var lastSentAcknowledged: Int? = null

    // 零重传路径可以推进本地发送水位，只有收到对端 ACK 才更新这里。
    private var lastPeerAcknowledgement: Int? = null
    private var lastReceivedInOrder = 0

    /**
     * 采纳的对端控制会话 ID（收到对端 sync 载荷时确定）。
     * Audi 真车字节级实测（2026-10-09）：车机（MIB3）以发起方姿态发 SYN，声明
     * 会话表 {1:control, 2:EA}，手机回显其表后它以 **1 号会话**通信——
     * CSM 发在 10 号会被静默丢弃（链路层照常 ACK，极具迷惑性）。
     * 测试台 DiPlay/xcertplay 声明 10，采纳后与本表默认一致，行为不变。
     */
    private var adoptedPeerControlSessionId: Int? = null
    private var adoptedPeerFileTransferSessionId: Int? = null
    private var adoptedPeerFileTransferVersion: Int? = null

    /** 采纳的对端 sync 载荷（协商回显/诊断用）。 */
    private var adoptedSynchronization: SynchronizationPayload? = null

    /**
     * 隧道（type-130）协商模式。DiPlay 的隧道链路引擎（Iap2LinkEngine.openTunnel，
     * initiateNegotiation=true）有两个硬性期望（2026-08 字节级对照源码）：
     *  1. 收到「ACK 但尚未收到对端 SYN」时立即判链路失败（die）——因此回显必须**先于**
     *     裸 ACK 发出（回显帧 control=SYN|ACK 自带确认位，一帧即可完成对端协商）；
     *  2. 其隧道为零 ACK 模式（maxRetransmissions=0/maxAcknowledgements=0），不会回
     *     任何 ACK——等待「对端 ACK」完成协商会死锁，回显即视为协商完成。
     * 默认 false：蓝牙（RFCOMM/事件通道）路径语义不变（Audi 需 ACK+回显、等最终 ACK）。
     */
    var echoFirst: Boolean = false

    /**
     * NORMAL 下收到新序号/新会话表 SYN 时是否允许结束旧链路。
     * 只有具备上层重建能力的传输启用；AirPlay 虚拟链路收到 Dead 后只记日志，
     * 继续沿用旧的忽略语义，避免视频期间丢失触控/控制消息。
     */
    var rebuildOnNewSyn: Boolean = false

    /**
     * 已建立（NORMAL）链路上对端连续发 marker 或换新序号发 SYN 时，视为对端要求重协商链路：
     * 连续 marker → 回 marker + 新序号 SYN；对端新 SYN → 采纳新会话表并回显 SYN|ACK，不拆链。
     *
     * 通用汽车 A2LL / 凯迪拉克 CT5 实测（2026-12-31）：首个 0x4300 后约 260ms 起对端以 1 Hz
     * 连发 FF55 marker，不应答则车机不发 0x4301；随后车机用新 SYN 重开协商。未启用时维持
     * 原有行为（NORMAL 态 marker 被帧头扫描丢弃，新 SYN 交给 [rebuildOnNewSyn] 判定）。
     * 其他车机不会在 NORMAL 态连发 marker，启用后行为不变。
     */
    var renegotiateOnPeerMarker: Boolean = false

    /**
     * 对端在已建立链路上发起并确认的重建次数。仅 [renegotiateOnPeerMarker] 启用时递增：
     * 采纳对端新 SYN 并回显 SYN|ACK 后，**等对端 ACK 了该回显**才计数，确保上层开始重识别时
     * 新链路已经双向闭合，不把旧代际的请求写进未闭合的新代际。
     */
    @Volatile
    var peerRestarts: Int = 0
        private set

    /** 诊断：对端在已建立链路上要求重建/重协商时回调（仅 [renegotiateOnPeerMarker] 启用时）。 */
    var onPeerRenegotiation: ((String) -> Unit)? = null

    /** 一等链路代际事件：对端 ACK 了重建回显，上层必须丢弃旧代际状态并重新识别认证。 */
    var onPeerLinkRestart: ((Int) -> Unit)? = null

    private val peerMarkerTimes = ArrayDeque<Long>()
    private var renegotiateUntilMillis = 0L
    private var restartEchoSequence: Int? = null

    /**
     * 收到有序数据帧时是否推迟独立空 ACK，优先由本轮立即回复的出向数据帧捎带 ACK
     * （先交付上层、仅在无出向帧捎带时经 [flushPendingAck] 补发）。
     */
    var piggybackDataAck: Boolean = false

    private var pendingDataAck: Boolean = false

    /** 诊断：首次采纳对端会话表时回调（打印对端提议的会话表，便于真车排查）。 */
    var onPeerSynchronizationAdopted: ((SynchronizationPayload) -> Unit)? = null

    /** 诊断：丢弃未知会话 ID 的数据帧时回调（(sessionId, bytes)）。 */
    var onUnknownSessionData: ((Int, Int) -> Unit)? = null

    /**
     * EA 会话（2 号）数据帧回调：设置后 EA 帧不再被当作未知会话丢弃，
     * 而是交由此回调（事件通道虚拟链路上的触摸 HID 载体）。
     */
    var onEaData: ((bytes: ByteArray) -> Unit)? = null

    /** File Transfer 会话（sessionType=1）入站数据报回调（START/CANCEL/SUCCESS/FAILURE）。 */
    var onFileTransferData: ((bytes: ByteArray) -> Unit)? = null

    /** 诊断：每个入向链路帧的摘要（control/seq/ack/sessionId/载荷长度），真车排查用。 */
    var onFrameReceived: ((control: Int, sequence: Int, ack: Int, sessionId: Int, size: Int) -> Unit)? = null

    /** 诊断：每个出向链路帧的摘要（仅链路层帧，用于对照真车协商时序）。 */
    var onFrameSent: ((control: Int, sequence: Int, ack: Int, sessionId: Int, size: Int) -> Unit)? = null

    /** 首次收到完整的探测 marker，仅探测优先模式使用。 */
    var onPeerMarkerReceived: (() -> Unit)? = null

    private var unknownSessionDropped = 0

    private val unacknowledged = ArrayList<Packet>()
    private var packetsInFlight = 0
    private val sendBacklog = ArrayDeque<Packet>()
    private val pendingEvents = ArrayDeque<Event>()
    private val output = ByteArrayOutputStream()
    private val receive = ReceiveBuffer()

    private var markerDeadline: Long? = null
    private var syncDeadline: Long? = null
    private var retransmitDeadline: Long? = null
    private var peerMarkerReceived = false

    /** 上一次回显 SYN 时对端的 SYN 序号与我方序号（重传同一 SYN 时原样重放）。 */
    private var lastEchoPeerSequence: Int? = null
    private var lastEchoPeerSync: SynchronizationPayload? = null
    private var lastEchoOwnSequence = 0
    private var lastEchoAck = 0

    val isDead: Boolean get() = state == State.DEAD

    /** 无锁快照供读线程在等待引擎锁前记录输入到达时已发出的序号。 */
    internal fun sentSequenceAtWireSnapshot(): Int? = outputHandoff.inProgressSequence ?: outputHandoff.handedToWireSequence

    internal fun hasPeerAcknowledgedControl(sequence: Int): Boolean =
        lastPeerAcknowledgement?.let { sequenceDistance(it, sequence) < 0x80 } == true

    /** 本引擎是否发起过 SYN（start=发起方；enterNegotiating/startResponder=响应方）。 */
    private var originatedSyn = false
    private var bluetoothResponder = false

    private val configuredMaxOutgoing = maxOutgoing.coerceIn(1, MAX_OUTGOING_LIMIT)

    /**
     * **本方声明的发送窗口**（LSP maxOutgoing 语义 = 声明方自己的未确认包上限）：
     * 发送窗口按此计，而非对端声明值——回显时我们会声明 0x7F（ownSyncOf），
     * 按对端值计窗会把突发消息卡死在对端的小窗口里（MIB3 突发 8 条 × 对端 4）。
     */
    private var declaredMaxOutgoing = configuredMaxOutgoing

    /** 进入协商。默认连续发送 marker 与 SYN，实验模式等对端 marker 后才发起 SYN。 */
    fun start(nowMillis: Long) {
        if (state != State.IDLE) return
        startResponder(nowMillis)
        if (!waitForPeerMarker) originateSynchronization(nowMillis)
    }

    /**
     * 补发协商开场：marker + 本表同步包（允许从 [State.NEGOTIATING] 再次触发）。
     *
     * 用于「对端只发 marker、不发同步包」的形态——它在等**我们**的会话表。
     * Honda HFT（Alpine 8A250-30A）2026-10-20 事件通道实测：车机在 60 秒里发了
     * 60 个 marker `FF 55 02 00 EE 10`，一条 FF5A 同步包都没有（说明它卡在探测态），
     * 而我们此前只回 marker，于是车机一直重发、链路永远建不起来。
     * 对照同一条车机的蓝牙 iAP2 链路：手机首帧正是「marker + FF5A SYN」，车机
     * 50ms 内即回自己的会话表——事件通道上补齐同一组合即可推进。
     */
    fun initiate(nowMillis: Long) {
        if (state == State.DEAD) return
        if (state == State.IDLE) state = State.NEGOTIATING
        appendOutput(MARKER)
        markerDeadline = nowMillis + MARKER_RESEND_MILLIS
        originateSynchronization(nowMillis)
    }

    private fun originateSynchronization(nowMillis: Long) {
        originatedSyn = true
        sendSynchronization()
        syncDeadline = nowMillis + SYNC_RESEND_MILLIS
    }

    /**
     * 停止协商期的自动重发（marker / 同步包），状态保持不变。
     *
     * 用于「对端一直不回同步包」的场景：控制通道上一旦无限 500ms 打点，会把对端
     * CarPlay 栈刷懵（2026-10-11 事件通道实测过的坑），所以由上层按轮次重开、轮次
     * 用尽后显式停手。
     */
    fun stopNegotiationRetries() {
        markerDeadline = null
        syncDeadline = null
    }

    /**
     * 应答者模式：只发 marker，**不发 SYN**——等对端（车机）自己发 SYN 再 ACK+回显。
     * 奥迪事件通道虚拟链路实测（2026-10-11）：车机发 marker 开场后由它发起 SYN；
     * 我们主动发 SYN（且被 500ms 重发洪水放大）会把车机 CarPlay 栈打懵——
     * 表现为事件通道再无响应、连蓝牙链路的 ACK 都停了。
     */
    fun startResponder(nowMillis: Long) {
        if (state != State.IDLE) return
        state = State.NEGOTIATING
        appendOutput(MARKER)
        markerDeadline = nowMillis + MARKER_RESEND_MILLIS
        // syncDeadline 保持 null：不主动发 SYN、不重发 SYN
    }

    /**
     * 静默进入协商（DETECT 语义，对照 catplay LinkLayer server 角色）：
     * 不发任何字节——对端（客户端）每 200ms 重发 DETECT，我们**收到一次回一次**、
     * 绝不主动重发（服务器重发 DETECT 会把客户端状态机打回 Detecting，
     * SYN 永远出不来——2026-10-11 事件通道实测）。
     */
    fun enterNegotiating() {
        if (state != State.IDLE) return
        state = State.NEGOTIATING
    }

    /** RFCOMM 响应方先等车机探测，再等 SYN 与最终 ACK。 */
    fun startBluetoothResponder() {
        if (state != State.IDLE) return
        bluetoothResponder = true
        enterNegotiating()
    }

    fun feed(
        bytes: ByteArray,
        nowMillis: Long,
        sentSequenceAtArrival: Int? = outputHandoff.handedToWireSequence,
    ) {
        if (state == State.DEAD) return
        var offset = 0
        while (offset < bytes.size && state != State.DEAD) {
            val room = receive.remainingCapacity()
            if (room == 0) {
                die("inbound frame exceeds limit")
                return
            }
            val count = minOf(room, bytes.size - offset)
            receive.append(bytes, offset, count, sentSequenceAtArrival)
            offset += count
            while (parseAvailable(nowMillis) && state != State.DEAD) {
                // 排空所有完整帧
            }
        }
        // 探测模式的 SYN 必须在本批完整控制数据处理完之后再发。若同一批里
        // 已有车机 SYN，响应方回显后等待最终 ACK，不能额外制造我方 SYN。
        if (!bluetoothResponder &&
            waitForPeerMarker &&
            peerMarkerReceived &&
            !originatedSyn &&
            adoptedSynchronization == null &&
            state == State.NEGOTIATING
        ) {
            originateSynchronization(nowMillis)
        }
    }

    fun feedEof() = die(null)

    fun takeOutput(markAsHandedToWire: Boolean = true): ByteArray {
        val bytes = output.toByteArray()
        if (markAsHandedToWire && bytes.isNotEmpty()) {
            outputHandoff = OutputHandoff(handedToWireSequence = sentSequence)
        }
        output.reset()
        return bytes
    }

    /** 标记刚取出的输出正在同步写入；此时读线程可把到达的应答绑定到该发送边界。 */
    internal fun beginOutputHandoff() {
        outputHandoff = outputHandoff.copy(inProgressSequence = sentSequence)
    }

    /** 将刚取出的输出标记为已交给同步传输层。 */
    internal fun markOutputHandedToWire() {
        val sequence = outputHandoff.inProgressSequence ?: sentSequence
        outputHandoff = OutputHandoff(handedToWireSequence = sequence)
    }

    internal fun abortOutputHandoff() {
        outputHandoff = outputHandoff.copy(inProgressSequence = null)
    }

    fun pollEvent(): Event? = if (pendingEvents.isEmpty()) null else pendingEvents.removeFirst()

    fun nextDeadlineMillis(): Long? = listOfNotNull(markerDeadline, syncDeadline, retransmitDeadline).minOrNull()

    fun advanceTime(nowMillis: Long) {
        if (state == State.DEAD) return
        if (renegotiateUntilMillis != 0L && nowMillis >= renegotiateUntilMillis) {
            renegotiateUntilMillis = 0L
            peerMarkerTimes.clear()
        }
        if (markerDeadline != null && markerDeadline!! <= nowMillis) {
            markerDeadline = null
            if (state == State.NEGOTIATING && appendOutput(MARKER)) {
                markerDeadline = nowMillis + MARKER_RESEND_MILLIS
            }
        }
        if (syncDeadline != null && syncDeadline!! <= nowMillis) {
            syncDeadline = null
            if (state == State.NEGOTIATING) {
                // 已采纳对端表：只补裸 ACK（回显仅首次发一次，避免协商轮次膨胀）；
                // 未采纳：继续重发本表 SYN（测试台时序）
                if (adoptedSynchronization != null) {
                    sendAcknowledgement()
                } else {
                    sendSynchronization()
                }
                syncDeadline = nowMillis + SYNC_RESEND_MILLIS
            }
        }
        if (retransmitDeadline != null && retransmitDeadline!! <= nowMillis) {
            retransmitDeadline = null
            if (state == State.NORMAL) retransmitDue(nowMillis)
        }
    }

    /**
     * 排入一个完整的控制会话载荷。窗口满时进入积压队列，由 ACK 或 pump 驱动重试。
     * 返回 false 仅代表链路已死。
     *
     * [awaitAck]=false：默认发后不管，用于 Audi 实测中「接受但从不 ACK」的消息
     * （0x4E0E 传输标识）。[holdStopAndWaitSlot]=true 是例外：停等链路上仍保留
     * 一个不重传的未确认槽，避免它和下一条可靠帧合并成同一个 RFCOMM burst；
     * 超时后释放该槽，但**不会因它未被 ACK 杀掉链路**。
     * 会话层已按 issue #281 回退提前 0x4E0E；该原语保留给回放/后续实验。
     * [onSent] 只在首次输出时记录序号，重传沿用原序号。
     */
    fun sendControl(
        bytes: ByteArray,
        nowMillis: Long,
        awaitAck: Boolean = true,
        holdStopAndWaitSlot: Boolean = false,
        onSent: ((Int) -> Unit)? = null,
    ): Boolean {
        if (state == State.DEAD) return false
        val limit = (peerSynchronization?.maxLength ?: 0xFFFF) - HEADER_BYTES - 1
        if (limit <= 0 || bytes.size > limit) {
            die("control payload ${bytes.size} exceeds negotiated limit $limit")
            return false
        }
        sendBacklog +=
            Packet(
                0,
                bytes.copyOf(),
                awaitAck = awaitAck,
                holdStopAndWaitSlot = holdStopAndWaitSlot,
                onSent = onSent,
            )
        drainSendWindow(nowMillis)
        return true
    }

    /** 当前链路可用的 File Transfer 会话 ID；对端会话表未声明类型 1 时返回 null。 */
    fun fileTransferSessionId(): Int? =
        if (peerSynchronization != null) {
            adoptedPeerFileTransferSessionId
        } else {
            SESSION_FILE_TRANSFER
        }

    fun fileTransferVersion(): Int = adoptedPeerFileTransferVersion ?: 2

    fun peerMaxPayload(): Int = ((peerSynchronization?.maxLength ?: 0xFFFF) - HEADER_BYTES - 1).coerceAtLeast(1)

    /** 排入一帧 File Transfer 数据报；协商未包含 File Transfer 或超长时返回 false，不杀链。 */
    fun sendFileTransfer(
        bytes: ByteArray,
        nowMillis: Long,
        awaitAck: Boolean = true,
    ): Boolean {
        if (state == State.DEAD) return false
        val sessionId = fileTransferSessionId() ?: return false
        val limit = peerMaxPayload()
        if (bytes.size > limit) return false
        sendBacklog += Packet(0, bytes.copyOf(), awaitAck = awaitAck, sessionId = sessionId)
        drainSendWindow(nowMillis)
        return true
    }

    // ---- 接收解析 ----

    private fun parseAvailable(nowMillis: Long): Boolean {
        // 扫描帧头，探测优先模式和已配对 RFCOMM 响应方都识别可能拆包的 FF55 marker。
        while (receive.size >= 2 &&
            !(receive[0] == 0xFF.toByte() && receive[1] == 0x5A.toByte())
        ) {
            if (state == State.NORMAL &&
                renegotiateOnPeerMarker &&
                receive[0] == MARKER[0] &&
                receive[1] == MARKER[1]
            ) {
                // 已建立链路上对端发 FF55 开头的 marker = 要求重建链路。实测 marker 字节数
                // 与常量 MARKER 未必一致，RFCOMM 还可能分片；只消费 FF 55 两字节并计入
                // 重协商，余下字节由扫描自然丢弃（紧跟的 FF5A 帧头会被保留给帧解析），
                // 避免严格 6 字节匹配失败后逐字节丢弃，导致 0x4301 永不触发。
                receive.discard(2)
                recordPeerMarkerForRenegotiation(nowMillis)
                continue
            }
            if (state == State.NEGOTIATING &&
                receive[0] == MARKER[0] &&
                receive[1] == MARKER[1]
            ) {
                val available = minOf(receive.size, MARKER.size)
                if ((0 until available).all { receive[it] == MARKER[it] }) {
                    if (available < MARKER.size) return false
                    receive.discard(MARKER.size)
                    if (waitForPeerMarker && !peerMarkerReceived) {
                        peerMarkerReceived = true
                        markerDeadline = null
                        onPeerMarkerReceived?.invoke()
                    }
                    // 已配对链路的车机通常是发起方：原样回探测 marker，随后等它的 SYN。
                    // 未配对/GS3 探测模式则由 feed() 在完整解析后主动补发本表 SYN。
                    if (bluetoothResponder) appendOutput(MARKER)
                    continue
                }
            }
            receive.discard(1)
        }
        if (receive.size < HEADER_BYTES) return false
        val header = receive.peek(HEADER_BYTES)
        if (!checksumValid(header)) {
            receive.discard(1)
            return true
        }
        val length = readU16(header, 2)
        if (length < HEADER_BYTES) {
            receive.discard(1)
            return true
        }
        if (receive.size < length) return false
        val frame = receive.peek(length)
        val sentSequenceAtArrival = receive.sentSequenceAt(6)
        val payloadWithChecksum = frame.copyOfRange(HEADER_BYTES, length)
        if (payloadWithChecksum.isNotEmpty() && !checksumValid(payloadWithChecksum)) {
            receive.discard(1)
            return true
        }
        receive.discard(length)
        val payload =
            if (payloadWithChecksum.isEmpty()) {
                null
            } else {
                payloadWithChecksum.copyOf(payloadWithChecksum.size - 1)
            }
        processFrame(
            control = u8(frame[4]),
            sequence = u8(frame[5]),
            ack = u8(frame[6]),
            sessionId = u8(frame[7]),
            payload = payload,
            nowMillis = nowMillis,
            sentSequenceAtArrival = sentSequenceAtArrival,
        )
        return true
    }

    /**
     * NORMAL 态连续收到对端 marker 只是「对端认为旧链路失效」的提示：
     * 回 marker + 新序号 SYN 请它重开协商，但**不**递增 [peerRestarts]。
     * 真正的链路代际切换须等它的新 SYN 到达、我方回显 SYN|ACK 并被它 ACK 之后确认。
     */
    private fun recordPeerMarkerForRenegotiation(nowMillis: Long) {
        peerMarkerTimes.addLast(nowMillis)
        while (peerMarkerTimes.firstOrNull()?.let { nowMillis - it > PEER_MARKER_WINDOW_MILLIS } == true) {
            peerMarkerTimes.removeFirst()
        }
        if (peerMarkerTimes.size < 2 || nowMillis <= renegotiateUntilMillis) return
        peerMarkerTimes.clear()
        appendOutput(MARKER)
        sentSequence = nextSequence(sentSequence)
        sendSynchronization()
        renegotiateUntilMillis = nowMillis + RENEGOTIATION_WINDOW_MILLIS
        onPeerRenegotiation?.invoke("连续 marker -> 回 marker+SYN(seq=$sentSequence)，等待对端新 SYN")
    }

    /**
     * 已建立（NORMAL）链路上收到对端纯 SYN：对端已丢弃旧链路并开启新代际。
     * 不拆链、不 die——清空旧代际的在途/积压帧，采纳新会话表，用新序号回显 SYN|ACK。
     * 等对端 ACK 了该回显（[restartEchoSequence] 命中）才递增 [peerRestarts] 并通知
     * [onPeerLinkRestart]，让上层在新链路双向闭合后重新识别认证。
     */
    private fun adoptPeerRenegotiatedLink(
        sync: SynchronizationPayload,
        sequence: Int,
    ) {
        unacknowledged.clear()
        sendBacklog.clear()
        packetsInFlight = 0
        retransmitDeadline = null
        // 两代际的累计确认水位互不相干：不清零会拿旧代际水位校验新回显的 ACK。
        lastSentAcknowledged = null
        lastPeerAcknowledgement = null
        pendingDataAck = false
        peerSynchronization = sync
        adoptedSynchronization = sync
        sync.sessions.firstOrNull { it.kind == CONTROL_KIND }?.let {
            adoptedPeerControlSessionId = it.id
        }
        adoptedPeerFileTransferSessionId = null
        adoptedPeerFileTransferVersion = null
        sync.sessions.firstOrNull { it.kind == FILE_TRANSFER_KIND }?.let {
            adoptedPeerFileTransferSessionId = it.id
            adoptedPeerFileTransferVersion = it.version
        }
        lastReceivedInOrder = sequence
        // 强制 sendSynchronizationEcho 走「新回显」分支：分配新发送序号而不是重放旧帧。
        lastEchoPeerSequence = null
        lastEchoPeerSync = null
        sendSynchronizationEcho(sync, sequence)
        restartEchoSequence = lastEchoOwnSequence
        renegotiateUntilMillis = 0L
        peerMarkerTimes.clear()
        val sessions = sync.sessions.joinToString(",") { "${it.id}/k${it.kind}/v${it.version}" }
        onPeerRenegotiation?.invoke(
            "对端新 SYN seq=$sequence sessions=$sessions -> 采纳新会话表并回显 SYN|ACK seq=$lastEchoOwnSequence",
        )
    }

    private fun processFrame(
        control: Int,
        sequence: Int,
        ack: Int,
        sessionId: Int,
        payload: ByteArray?,
        nowMillis: Long,
        sentSequenceAtArrival: Int?,
    ) {
        onFrameReceived?.invoke(control, sequence, ack, sessionId, payload?.size ?: 0)
        if (control and CONTROL_RESET != 0) {
            die("peer sent reset")
            return
        }
        if (control and CONTROL_SYNCHRONIZE != 0) {
            val sync = SynchronizationPayload.decode(payload ?: ByteArray(0))
            // echoFirst 模式下即使本引擎已 NORMAL 也继续处理对端 SYN 重发：对端引擎
            // （DiPlay openTunnel）只从 TCP 读，若其 SYN 到达时我方隧道尚未建立，
            // 首次回显会走错通道；其 500ms 的 SYN 重发让我们在隧道就绪后补上回显
            // （parseAvailable 的帧扫描会丢弃重发中的 FF55 marker，无副作用）。
            //
            // **只有纯 SYN（不带 ACK 位）才回 SYN|ACK**：SYN|ACK 说明对端在回应我们的
            // 发起方 SYN，属于「它已应答」的信号（见下方 ACK 分支），再回一条就会形成
            // 双方互回 SYN|ACK 的无限乒乓（单测暴露：两个引擎互相喂帧时协商永不收敛）。
            val isPureSyn = (control and CONTROL_ACKNOWLEDGEMENT) == 0
            if (sync != null &&
                isPureSyn &&
                state == State.NORMAL &&
                !echoFirst &&
                (rebuildOnNewSyn || renegotiateOnPeerMarker)
            ) {
                val sameAdoptedSyn =
                    sequence == lastEchoPeerSequence &&
                        sync == lastEchoPeerSync
                // 对端换新序号重发**同一张**会话表，且回显之后双方都还没有任何数据帧：
                // 链路上只发生过协商，这正是 BMW 式「每次重试换序号」与我方 SYN|ACK 交叉的形态
                // （2026-10-19 BMW 87866：161→191→40…）。按协商期同样的方式采纳新序号并回显，
                // 不能当成重启协商拆链——否则交叉一次就把健康链路整条重建。
                val negotiationOnlyRetry =
                    !sameAdoptedSyn &&
                        lastEchoPeerSequence != null &&
                        sync == lastEchoPeerSync &&
                        lastReceivedInOrder == lastEchoPeerSequence &&
                        sentSequence == lastEchoOwnSequence
                if (sameAdoptedSyn) {
                    // 普通蓝牙链路：对端重放同一条已采纳 SYN。原样重放 SYN|ACK，
                    // 不推进收发序号、不重置控制会话，也不重复交付上层控制消息。
                    sendSynchronizationEcho(sync, sequence)
                } else if (negotiationOnlyRetry) {
                    lastReceivedInOrder = sequence
                    sendSynchronizationEcho(sync, sequence)
                } else if (renegotiateOnPeerMarker) {
                    // 启用对端重协商时，已建立链路上的新 SYN 不再拆链，而是原地采纳新会话表
                    // 并回显 SYN|ACK（对端确实丢弃了旧链路，需要新一代际继续通信）。
                    adoptPeerRenegotiatedLink(sync, sequence)
                } else {
                    // 序号或会话表变了，无法证明只是旧 SYN 重传。继续沿用旧认证/热点
                    // 状态发送请求会把两代协议混在一起；选择有界重建：终止本链路，
                    // 由 Iap2LinkChannel 关闭 socket，上层释放本轮并等待车机重新连接。
                    val sessions = sync.sessions.joinToString(",") { "${it.id}/k${it.kind}/v${it.version}" }
                    die(
                        "peer restarted iAP2 negotiation (seq=$sequence oldSeq=${lastEchoPeerSequence ?: "?"} " +
                            "sessions=$sessions)",
                    )
                }
                return
            }
            if (sync != null && isPureSyn && (state == State.NEGOTIATING || echoFirst)) {
                val firstAdoption = adoptedSynchronization == null
                peerSynchronization = sync
                if (firstAdoption) adoptedSynchronization = sync
                // Audi 真车实测（2026-10-09，字节级对照）：车机以发起方姿态发 SYN 声明其会话表
                // {1:control,2:EA}，手机必须「ACK + 原样回显其表（SYN|ACK）」——车机见到回显才发
                // 最终 ACK 完成协商（只回裸 ACK 时它永不回 ACK）。回显即声明「我采纳你的表」，
                // 之后 CSM 走采纳表的控制会话 ID（1）；发 10 会被静默丢弃。
                sync.sessions.firstOrNull { it.kind == CONTROL_KIND }?.let {
                    adoptedPeerControlSessionId = it.id
                }
                sync.sessions.firstOrNull { it.kind == FILE_TRANSFER_KIND }?.let {
                    adoptedPeerFileTransferSessionId = it.id
                    adoptedPeerFileTransferVersion = it.version
                }
                lastReceivedInOrder = sequence
                // **每次** SYN 都只回一帧 SYN|ACK（不回裸 ACK）：
                //  ① 语义完整：SYN|ACK 自带确认位与 ack 字段，裸 ACK 是冗余的
                //     （catplay `on_recv_neg_host` 正是只发 SYN+ACK）；
                //  ② 序号不能撞：裸 ACK 用当前 sentSequence，而 SYN|ACK 会自增，下一次
                //     裸 ACK 就复用上一帧 SYN|ACK 的序号——BMW 把同序号帧当重复丢弃；
                //  ③ 重传同一 SYN 时整帧原样重放，字节级幂等。
                // 2026-10-19 BMW 87866 定谳：旧实现在首次采纳后只回裸 ACK，该车机每轮
                // 重试都用新序号重开协商（161→191→40…），因此 14 轮全部卡在协商、
                // 一次 0x1D00 都没走到（日志：133 条 SYN / 0 条 ACK）。
                sendSynchronizationEcho(sync, sequence)
                if (firstAdoption) onPeerSynchronizationAdopted?.invoke(sync)
                // 响应方等待确认本次 SYN|ACK；零 ACK 隧道由回显完成协商。
                if (echoFirst) completeNegotiationIfPending(nowMillis)
            } else if (sync != null &&
                !isPureSyn &&
                !bluetoothResponder &&
                adoptedSynchronization == null &&
                state == State.NEGOTIATING
            ) {
                // 发起方收到 SYN|ACK（对端对我们 SYN 的应答，载荷=对端表）：
                // 只采纳、**不回显**（回显会形成互回 SYN|ACK 的乒乓）。此前只在纯
                // SYN 上采纳，对端是「纯响应方」时发起方永远到不了 NORMAL——
                // MIB3 虚拟链路（手机 arm detect → 车机 SYN → 手机 SYN|ACK）正是
                // 这个形态：车机侧由本分支采纳会话表并立即发送最终 ACK。
                peerSynchronization = sync
                adoptedSynchronization = sync
                sync.sessions.firstOrNull { it.kind == CONTROL_KIND }?.let {
                    adoptedPeerControlSessionId = it.id
                }
                sync.sessions.firstOrNull { it.kind == FILE_TRANSFER_KIND }?.let {
                    adoptedPeerFileTransferSessionId = it.id
                    adoptedPeerFileTransferVersion = it.version
                }
                // Watermark must also advance (the pure SYN branch does the same): when left at 0,
                // the initiator treats the responder's first data frame as an "expired frame", only re-sending ack=0 —
                // the responder's send window gets poisoned by this bogus ack (backlog never flushes, unit test located)
                lastReceivedInOrder = sequence
                sendAcknowledgement()
                completeNegotiationIfPending(nowMillis)
            }
        }
        if ((bluetoothResponder || (!originatedSyn && !echoFirst)) &&
            state == State.NEGOTIATING &&
            (control != CONTROL_ACKNOWLEDGEMENT || lastEchoPeerSequence == null || ack != lastEchoOwnSequence)
        ) {
            return
        }
        val ackHandled =
            control and CONTROL_ACKNOWLEDGEMENT != 0 &&
                handleAcknowledgement(ack, nowMillis, sentSequenceAtArrival)
        val acknowledgedSequence =
            if (ackHandled) {
                // 同一次 feed 中可能因 ACK 产生新出站包，此时对端还没有收到这些包。
                ack.takeIf {
                    outputHandoff.handedToWireSequence?.let { sent -> sequenceDistance(sent, ack) < 0x80 } == true
                }
            } else {
                null
            }
        if (acknowledgedSequence != null) lastPeerAcknowledgement = acknowledgedSequence
        // 对端 ACK 了重建回显的 SYN|ACK 序号 → 新链路代际双向闭合；此刻起上层才可以安全重识别。
        if (ackHandled && restartEchoSequence == ack) {
            restartEchoSequence = null
            peerRestarts++
            onPeerLinkRestart?.invoke(peerRestarts)
        }
        val isDataFrame =
            payload != null &&
                (control and CONTROL_ACKNOWLEDGEMENT) != 0 &&
                (control and CONTROL_SYNCHRONIZE) == 0 &&
                (control and CONTROL_EXTENDED_ACKNOWLEDGEMENT) == 0
        if (isDataFrame) {
            val ftSid = fileTransferSessionId()
            // 控制消息的会话 ID：本国表 10 或采纳表（Audi=1；测试台两者一致）
            if (sessionId == SESSION_CONTROL || sessionId == adoptedPeerControlSessionId) {
                // 收到对端的数据即代表对端认为链路可用；ACK 帧若丢失/被跳过，这里兜底进入 NORMAL
                completeNegotiationIfPending(nowMillis)
                handleData(sequence, acknowledgedSequence, payload!!)
            } else if (ftSid != null && sessionId == ftSid && onFileTransferData != null) {
                completeNegotiationIfPending(nowMillis)
                handleFileTransferData(sequence, payload!!)
            } else if (sessionId == SESSION_EA && onEaData != null) {
                // EA 会话数据（含触摸 HID）：对端序号账法与控制会话独立，直接上抛
                onEaData?.invoke(payload!!)
                sendAcknowledgement()
            } else {
                reportUnknownSessionData(sessionId, payload!!.size)
            }
        }
    }

    private fun completeNegotiationIfPending(nowMillis: Long) {
        if (state == State.NEGOTIATING && peerSynchronization != null) {
            state = State.NORMAL
            markerDeadline = null
            syncDeadline = null
            drainSendWindow(nowMillis)
        }
    }

    private fun reportUnknownSessionData(
        sessionId: Int,
        size: Int,
    ) {
        unknownSessionDropped++
        if (unknownSessionDropped <= 5) onUnknownSessionData?.invoke(sessionId, size)
    }

    /** 诊断：出向同步包回显已生成（隧道模式用于「回显已送达后才允许发 CSM」门闸）。 */
    var onSynchronizationEchoSent: (() -> Unit)? = null

    /**
     * 回显对端 sync（SYN|ACK，载荷与对端完全一致）——声明「手机采纳车机会话表」。
     *
     * **必须消耗一个新发送序号**：对端按自己的序号账法校验回包（catplay
     * `NegotiationTx::SynAck` 用 `take_own_seq()` 自增）。旧实现复用 `sentSequence`
     * （发 SYN 后从未自增），于是 SYN 与 SYN-ACK 同为 seq=99，BMW 判为重复帧丢弃——
     * 14 轮协商全部超时、车机一条 ACK 都没回（2026-10-19 实车日志定谳）。
     *
     * 对**同一个** SYN 的重发保持字节级幂等：重放上次那一帧，不推进序号。
     * DiPlay 隧道模式每 500ms 重发同一 SYN，靠这条维持原有行为。
     */

    /**
     * 回显用的「我方参数」：会话表/超时沿用对端声明（手机端无特殊要求），
     * 但当对端允许并发（maxOutgoing != 1）时将 **maxOutgoing 提到 0x7F**——原样回显会把
     * 我们自己的发送窗口限死在对端的小窗口（MIB3 突发 8 条在 maxOutgoing=4 下积压；
     * 真机 iPhone/AADisplay 均声明 0x7F）。
     *
     * 例外：当对端明确声明 **maxOutgoing == 1**（停等接收端；用户报告称长城 B06 属该形态）
     * 时必须尊重 1——背靠背连发 2 条以上会被车机直接丢弃并引发 4 秒重传雪崩。
     * maxLength 保持对端值（=我们的收包上限，勿放大）。
     */
    private fun ownSyncOf(peer: SynchronizationPayload): SynchronizationPayload {
        val advertised = if (peer.maxOutgoing == 1) 1 else PHONE_DECLARED_MAX_OUTGOING
        declaredMaxOutgoing = advertised
        return peer.copy(maxOutgoing = advertised)
    }

    /** 有效发送窗口：对端声明停等（maxOutgoing == 1）时强制单包在途，否则按本方声明窗口。 */
    private fun effectiveSendWindow(): Int =
        if (peerSynchronization?.maxOutgoing == 1) {
            1
        } else {
            declaredMaxOutgoing
        }

    private fun sendSynchronizationEcho(
        sync: SynchronizationPayload,
        peerSequence: Int,
    ) {
        if (lastEchoPeerSequence == peerSequence && lastEchoPeerSync == sync) {
            writePacket(
                ownSyncOf(sync).encode(),
                lastEchoOwnSequence,
                CONTROL_SYNCHRONIZE or CONTROL_ACKNOWLEDGEMENT,
                0,
                ack = lastEchoAck,
            )
            onSynchronizationEchoSent?.invoke()
            return
        }
        val ownSequence = nextSequence(sentSequence).also { sentSequence = it }
        val ack = lastReceivedInOrder
        writePacket(
            ownSyncOf(sync).encode(),
            ownSequence,
            CONTROL_SYNCHRONIZE or CONTROL_ACKNOWLEDGEMENT,
            0,
            ack = ack,
        )
        lastEchoPeerSequence = peerSequence
        lastEchoPeerSync = sync
        lastEchoOwnSequence = ownSequence
        lastEchoAck = ack
        onSynchronizationEchoSent?.invoke()
    }

    private fun handleAcknowledgement(
        acknowledgement: Int,
        nowMillis: Long,
        sentSequenceAtArrival: Int?,
    ): Boolean {
        if (sentSequenceAtArrival?.let { sequenceDistance(it, acknowledgement) < 0x80 } != true) return false
        completeNegotiationIfPending(nowMillis)
        val prevAck = lastSentAcknowledged
        if (prevAck != null && acknowledgement == prevAck) return true
        val validAdvance =
            prevAck == null ||
                acknowledgement == sentSequence ||
                unacknowledged.any { it.sequence == acknowledgement } ||
                run {
                    val sentSpan = sequenceDistance(sentSequence, prevAck)
                    val advance = sequenceDistance(acknowledgement, prevAck)
                    sentSpan in 1..ACK_RETENTION_LIMIT && advance in 1..sentSpan
                }
        if (!validAdvance) return false
        lastSentAcknowledged = acknowledgement
        // ACK 是累计水位；序号采用模 256 半区间比较，保留量必须小于 128。
        // 超过半区间会让旧 ACK 包重新落入“前方”窗口，永远无法清除并最终重传致死。
        val window =
            (maxOf(effectiveSendWindow(), peerSynchronization?.maxOutgoing ?: configuredMaxOutgoing) + ACK_SLACK)
                .coerceAtMost(ACK_RETENTION_LIMIT)
        unacknowledged.removeAll { sequenceDistance(it.sequence, acknowledgement) !in 1..window }
        packetsInFlight = unacknowledged.size
        retransmitDeadline = unacknowledged.minOfOrNull { it.deadlineMillis }
        drainSendWindow(nowMillis)
        return true
    }

    private fun handleData(
        sequence: Int,
        acknowledgement: Int?,
        payload: ByteArray,
    ) {
        val distance = sequenceDistance(sequence, lastReceivedInOrder)
        val peerWindow = (peerSynchronization?.maxOutgoing ?: configuredMaxOutgoing).coerceAtLeast(1)
        val acceptWindow = (peerWindow + ACK_SLACK).coerceAtMost(ACK_RETENTION_LIMIT)
        if (distance == 0 || distance > acceptWindow) {
            sendAcknowledgement() // 重复或过期：重新确认当前序号
            return
        }
        // RFCOMM 为可靠有序流，不会丢包；序号跳变只可能是对端把 ACK/SYN 也计入了序号
        // （各家实现账法不一致）。因此接受任意前进量并推进水位，避免死锁式丢帧。
        lastReceivedInOrder = sequence
        if (pendingEvents.size >= 256) {
            die("event queue overflow")
            return
        }
        pendingEvents += Event.Control(payload, acknowledgement)
        if (piggybackDataAck) {
            pendingDataAck = true
        } else {
            sendAcknowledgement()
        }
    }

    /** 开启 [piggybackDataAck] 时，若本轮处理后仍有未捎带的数据确认，补发独立空 ACK。 */
    fun flushPendingAck() {
        if (state == State.DEAD || !pendingDataAck) return
        pendingDataAck = false
        sendAcknowledgement()
    }

    private fun handleFileTransferData(
        sequence: Int,
        payload: ByteArray,
    ) {
        val distance = sequenceDistance(sequence, lastReceivedInOrder)
        val peerWindow = (peerSynchronization?.maxOutgoing ?: configuredMaxOutgoing).coerceAtLeast(1)
        val acceptWindow = (peerWindow + ACK_SLACK).coerceAtMost(ACK_RETENTION_LIMIT)
        if (distance == 0 || distance > acceptWindow) {
            sendAcknowledgement()
            return
        }
        lastReceivedInOrder = sequence
        onFileTransferData?.invoke(payload)
        sendAcknowledgement()
    }

    // ---- 发送 ----

    private fun drainSendWindow(nowMillis: Long) {
        if (state != State.NORMAL) return
        while (sendBacklog.isNotEmpty()) {
            val packet = sendBacklog.first()
            val peer = peerSynchronization
            val limit = (peer?.maxLength ?: 0xFFFF) - HEADER_BYTES - 1
            if (limit <= 0 || packet.payload.size > limit) {
                die("control payload ${packet.payload.size} exceeds negotiated limit $limit")
                return
            }
            val window = effectiveSendWindow()
            val windowFull =
                if (window == 1) {
                    packetsInFlight >= 1
                } else {
                    packetsInFlight >= window ||
                        (
                            lastSentAcknowledged != null &&
                                sequenceDistance(sentSequence, lastSentAcknowledged!!) >= window
                        )
                }
            if (windowFull) {
                return
            }
            sendBacklog.removeFirst()
            sentSequence = nextSequence(sentSequence)
            packet.sequence = sentSequence
            packet.deadlineMillis =
                if (packet.holdStopAndWaitSlot) {
                    nowMillis + STOP_AND_WAIT_HOLD_MILLIS
                } else {
                    nowMillis + retransmissionTimeoutMillis
                }
            writePacket(
                packet.payload,
                packet.sequence,
                CONTROL_ACKNOWLEDGEMENT,
                packet.sessionId ?: controlSessionId(),
            )
            packet.onSent?.invoke(packet.sequence)
            if (!packet.awaitAck && !packet.holdStopAndWaitSlot) {
                continue // 发后不管：不追踪、不重传（见 sendControl 注释）
            }
            if (peer == null || window == 1 || peer.maxRetransmissions > 0 || packet.holdStopAndWaitSlot) {
                unacknowledged += packet
                packetsInFlight += 1
                retransmitDeadline = unacknowledged.minOfOrNull { it.deadlineMillis }
            } else {
                lastSentAcknowledged = sentSequence
            }
        }
    }

    /** 出向控制消息的会话 ID：采纳了对端表就用其 control ID（Audi=1），否则本表 10。 */
    private fun controlSessionId(): Int = adoptedPeerControlSessionId ?: SESSION_CONTROL

    private fun retransmitDue(nowMillis: Long) {
        val next = unacknowledged.minByOrNull { it.deadlineMillis } ?: return
        next.deadlineMillis = nowMillis + retransmissionTimeoutMillis
        next.retransmissions += 1
        if (next.holdStopAndWaitSlot) {
            // Fire-and-forget 0x4E0E 只借用一个停等槽位保证 burst 顺序；宽限期
            // 必须短于上层 1.5s WiFi 响应窗口，到点放行 backlog 且不重传、不杀链。
            unacknowledged.remove(next)
            packetsInFlight = unacknowledged.size
            retransmitDeadline = unacknowledged.minOfOrNull { it.deadlineMillis }
            drainSendWindow(nowMillis)
            return
        }
        val maxRetries =
            peerSynchronization?.maxRetransmissions ?: maxRetransmissions
        if (maxRetries == 0) {
            unacknowledged.remove(next)
            packetsInFlight = unacknowledged.size
            retransmitDeadline = unacknowledged.minOfOrNull { it.deadlineMillis }
            drainSendWindow(nowMillis)
            return
        }
        if (next.retransmissions > maxRetries) {
            die("packet ${next.sequence} not acknowledged")
            return
        }
        writePacket(
            next.payload,
            next.sequence,
            CONTROL_ACKNOWLEDGEMENT,
            next.sessionId ?: controlSessionId(),
        )
        retransmitDeadline = unacknowledged.minOfOrNull { it.deadlineMillis }
    }

    private fun sendSynchronization() {
        val payload =
            SynchronizationPayload(
                maxOutgoing = configuredMaxOutgoing,
                maxLength = 0xFFFF,
                retransmissionTimeoutMillis = retransmissionTimeoutMillis.toInt().coerceIn(0, 0xFFFF),
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = maxRetransmissions,
                maxAcknowledgements = 3,
                sessions =
                    listOf(
                        SessionDescriptor(SESSION_CONTROL, 0, 2),
                        SessionDescriptor(SESSION_EA, 2, 1),
                        SessionDescriptor(SESSION_FILE_TRANSFER, 1, 2),
                    ),
            ).encode()
        writePacket(payload, sentSequence, CONTROL_SYNCHRONIZE, 0)
    }

    private fun sendAcknowledgement() {
        writePacket(null, sentSequence, CONTROL_ACKNOWLEDGEMENT, 0)
    }

    private fun writePacket(
        payload: ByteArray?,
        sequence: Int,
        control: Int,
        sessionId: Int,
        ack: Int = lastReceivedInOrder,
    ) {
        if (state == State.DEAD) return
        if ((control and CONTROL_ACKNOWLEDGEMENT) != 0 && ack == lastReceivedInOrder) {
            pendingDataAck = false
        }
        onFrameSent?.invoke(control, sequence, ack, sessionId, payload?.size ?: 0)
        val length = payload?.size?.plus(HEADER_BYTES + 1) ?: HEADER_BYTES
        val frame = ByteArray(length)
        frame[0] = 0xFF.toByte()
        frame[1] = 0x5A
        frame[2] = (length ushr 8).toByte()
        frame[3] = length.toByte()
        frame[4] = control.toByte()
        frame[5] = sequence.toByte()
        frame[6] = ack.toByte()
        frame[7] = sessionId.toByte()
        var sum = 0
        for (index in 0 until HEADER_BYTES - 1) sum += u8(frame[index])
        frame[HEADER_BYTES - 1] = (-sum and 0xFF).toByte()
        if (payload != null) {
            payload.copyInto(frame, HEADER_BYTES)
            var payloadSum = 0
            payload.forEach { payloadSum += u8(it) }
            frame[frame.size - 1] = (-payloadSum and 0xFF).toByte()
        }
        appendOutput(frame)
    }

    private fun die(reason: String?) {
        if (state == State.DEAD) return
        state = State.DEAD
        markerDeadline = null
        syncDeadline = null
        retransmitDeadline = null
        output.reset()
        pendingEvents.clear()
        sendBacklog.clear()
        pendingEvents += Event.Dead(reason)
    }

    private fun appendOutput(bytes: ByteArray): Boolean {
        if (state == State.DEAD) return false
        output.write(bytes)
        return true
    }

    private class ReceiveBuffer {
        private class Segment(
            var size: Int,
            val sentSequenceAtArrival: Int?,
        )

        private val bytes = ByteArray(0xFFFF + 8)
        private val segments = ArrayDeque<Segment>()
        private var head = 0
        private var tail = 0

        val size: Int get() = tail - head

        fun remainingCapacity(): Int {
            compact()
            return bytes.size - tail
        }

        operator fun get(index: Int): Byte = bytes[head + index]

        fun append(
            source: ByteArray,
            offset: Int,
            count: Int,
            sentSequenceAtArrival: Int?,
        ) {
            source.copyInto(bytes, tail, offset, offset + count)
            tail += count
            val last = segments.peekLast()
            if (last != null && last.sentSequenceAtArrival == sentSequenceAtArrival) {
                last.size += count
            } else {
                segments.addLast(Segment(count, sentSequenceAtArrival))
            }
        }

        fun sentSequenceAt(index: Int): Int? {
            if (index !in 0 until size) return null
            var remaining = index
            for (segment in segments) {
                if (remaining < segment.size) return segment.sentSequenceAtArrival
                remaining -= segment.size
            }
            return null
        }

        fun discard(count: Int) {
            val clamped = count.coerceIn(0, size)
            var remaining = clamped
            while (remaining > 0) {
                val first = segments.peekFirst() ?: break
                if (remaining >= first.size) {
                    remaining -= first.size
                    segments.removeFirst()
                } else {
                    first.size -= remaining
                    remaining = 0
                }
            }
            head += clamped
            if (head == tail) {
                head = 0
                tail = 0
            }
        }

        fun peek(count: Int): ByteArray = bytes.copyOfRange(head, head + count)

        fun take(count: Int): ByteArray {
            val out = peek(count)
            discard(count)
            return out
        }

        private fun compact() {
            if (head == 0) return
            if (head < tail) bytes.copyInto(bytes, 0, head, tail)
            tail -= head
            head = 0
        }
    }

    companion object {
        const val DEFAULT_MAX_OUTGOING = 4
        const val MAX_OUTGOING_LIMIT = 0x7F

        const val SESSION_CONTROL = 10
        const val SESSION_EA = 11
        const val SESSION_FILE_TRANSFER = 12

        /** 会话描述符里的类型字段：0 = 控制会话、1 = File Transfer、2 = EA。 */
        private const val CONTROL_KIND = 0
        private const val FILE_TRANSFER_KIND = 1
        private const val EA_KIND = 2

        val MARKER = byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00, 0xEE.toByte(), 0x10)
        const val HEADER_BYTES = 9
        private const val SYNCHRONIZATION_VERSION = 1
        private const val CONTROL_SYNCHRONIZE = 0x80
        private const val CONTROL_ACKNOWLEDGEMENT = 0x40
        private const val CONTROL_EXTENDED_ACKNOWLEDGEMENT = 0x20
        private const val CONTROL_RESET = 0x10
        private const val INITIAL_SEQUENCE = 99
        private const val MARKER_RESEND_MILLIS = 1_000L
        private const val SYNC_RESEND_MILLIS = 500L

        /** 判定「对端在 NORMAL 态连发 marker」的时间窗：窗内至少 2 个 marker 才回 marker+SYN。 */
        private const val PEER_MARKER_WINDOW_MILLIS = 3_000L

        /** 回 marker+SYN 后等待对端新 SYN 的冷却窗，避免一个 marker 序列反复触发 SYN。 */
        private const val RENEGOTIATION_WINDOW_MILLIS = 8_000L
        private const val ACK_SLACK = 10
        private const val ACK_RETENTION_LIMIT = 0x7F
        private const val STOP_AND_WAIT_HOLD_MILLIS = 500L

        private fun sequenceDistance(
            sequence: Int,
            previous: Int,
        ): Int = (sequence - previous) and 0xFF

        private fun nextSequence(sequence: Int): Int = (sequence + 1) and 0xFF

        private fun checksumValid(bytes: ByteArray): Boolean {
            var sum = 0
            bytes.forEach { sum += u8(it) }
            return sum and 0xFF == 0
        }

        private fun readU16(
            bytes: ByteArray,
            offset: Int,
        ): Int = (u8(bytes[offset]) shl 8) or u8(bytes[offset + 1])

        private fun writeU16(
            out: ByteArrayOutputStream,
            value: Int,
        ) {
            out.write(value ushr 8)
            out.write(value)
        }

        private fun u8(byte: Byte): Int = byte.toInt() and 0xFF
    }
}
