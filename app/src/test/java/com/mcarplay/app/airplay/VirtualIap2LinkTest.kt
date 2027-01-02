package com.mcarplay.app.airplay

import com.mcarplay.app.compat.CompatibilityMemory
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.iap2.DistanceUnits
import com.mcarplay.app.iap2.FileTransferSender
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2LinkPacket
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.Iap2Notifications
import com.mcarplay.app.iap2.LaneGuidance
import com.mcarplay.app.iap2.LaneGuidanceLane
import com.mcarplay.app.iap2.LaneStatus
import com.mcarplay.app.iap2.Maneuver
import com.mcarplay.app.iap2.ManeuverType
import com.mcarplay.app.iap2.MfiLengthMemory
import com.mcarplay.app.iap2.NowPlayingCodec
import com.mcarplay.app.iap2.NowPlayingMediaItem
import com.mcarplay.app.iap2.NowPlayingPlayback
import com.mcarplay.app.iap2.NowPlayingState
import com.mcarplay.app.iap2.PlaybackStatus
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.iap2.RouteGuidance
import com.mcarplay.app.iap2.RouteGuidanceCodec
import com.mcarplay.app.iap2.RouteGuidanceStateCode
import com.mcarplay.app.iap2.asString
import com.mcarplay.app.iap2.asU16
import com.mcarplay.app.util.DeviceIdentity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MIB3 WiFi 隧道握手（VirtualIap2Link 服务端 × 裸引擎扮演车机客户端）。
 *
 * 时序即 AADisplay 以 Frida 抓到的真机行为：手机 arm（发一次 detect）→ 车机 SYN →
 * 手机 SYN|ACK →（链路 NORMAL）手机 0x1D00 → 车机 0x1D01 → 手机 0x1D02+0xAA00 →
 * （0xAA06 → 0xAA00）→ 0xAA01 → 手机 0xAA02 挑战 **20B** → 车机 0xAA03 → 手机
 * 0xAA05 + 突发 → 车机订阅（0x5000/0x4157/0x4154/0x4170）→ 对应空态应答。
 */

/**
 * 按链路帧头拆分（FF5A + u16 长度 + 9B 头）：引擎一次 takeOutput 可能拼多帧，
 * marker（6B，非 FF5A）跳过。
 */
private fun splitLinkFrames(chunk: ByteArray): List<ByteArray> {
    val out = ArrayList<ByteArray>()
    var off = 0
    while (off + 9 <= chunk.size) {
        if (chunk[off] != 0xFF.toByte() || chunk[off + 1] != 0x5A.toByte()) {
            off += 1
            continue
        }
        // 长度字段 = 整帧长度（含 9B 头），非载荷长
        val frameLen = ((chunk[off + 2].toInt() and 0xFF) shl 8) or (chunk[off + 3].toInt() and 0xFF)
        // 帧结构：9B 头（含头校验）+ 载荷 + 1B 尾部载荷校验（len=整帧长度）；
        // 裸 ACK/回显帧无载荷（整帧恰 9B）——跳过而非中断，同块其后的数据帧照常解析
        if (frameLen < 9 || off + frameLen > chunk.size) break
        if (frameLen > 9) out.add(chunk.copyOfRange(off + 9, off + frameLen - 1))
        off += frameLen
    }
    return out
}

/** 9B 纯 reset 帧：用于模拟车机在 MFi 挑战等待期拆掉链路。 */
private fun resetLinkFrame(): ByteArray {
    val frame = ByteArray(9)
    frame[0] = 0xFF.toByte()
    frame[1] = 0x5A.toByte()
    frame[3] = 9
    frame[4] = 0x10
    var sum = 0
    for (index in 0 until frame.size - 1) sum += frame[index].toInt() and 0xFF
    frame[8] = (-sum and 0xFF).toByte()
    return frame
}

class VirtualIap2LinkTest {
    @Test
    fun controlFrameSplitterRejectsTruncatedHeadersAndLengthsBeforeSending() {
        val valid =
            Iap2LinkPacket.encode(
                Iap2LinkPacket.LinkPacket(
                    control = Iap2LinkPacket.CTRL_ACK,
                    seq = 1,
                    ack = 2,
                    sessionId = 0,
                    payload = byteArrayOf(0x01),
                ),
            )
        assertEquals(listOf(valid.toList()), VirtualIap2Link.splitControlFrames(valid)?.map { it.toList() })

        val headerOnly = ByteArray(Iap2LinkPacket.HEADER_BYTES)
        headerOnly[0] = 0xFF.toByte()
        headerOnly[1] = 0x5A
        headerOnly[3] = Iap2LinkPacket.HEADER_BYTES.toByte()
        headerOnly[4] = Iap2LinkPacket.CTRL_ACK.toByte()
        headerOnly[8] = Iap2LinkPacket.checksum(headerOnly, 0, 8).toByte()
        assertEquals(listOf(headerOnly.toList()), VirtualIap2Link.splitControlFrames(headerOnly)?.map { it.toList() })

        val errors = mutableListOf<String>()
        assertNull(VirtualIap2Link.splitControlFrames(valid.copyOf(valid.size - 1), errors::add))
        assertNull(VirtualIap2Link.splitControlFrames(byteArrayOf(0xFF.toByte(), 0x5A), errors::add))
        assertEquals(2, errors.size)
    }

    @Test
    fun cadillacProbeBeforeScreenWaitsAndRepliesOnlyOnce() {
        val h = Harness()
        h.link.begin()
        repeat(2) { h.link.onCarBytes(Iap2LinkEngine.MARKER) }
        assertTrue(h.controlSent.isEmpty())
        var armed = 0
        repeat(2) { h.link.replyWhenProbed { armed++ } }
        assertEquals(1, armed)
        assertArrayEquals(Iap2LinkEngine.MARKER, h.controlSent.single())
        assertTrue(h.eventSent.isEmpty())
    }

    @Test
    fun cadillacProbeAfterScreenRequiresAnExactMarker() {
        val h = Harness()
        h.link.begin()
        var armed = 0
        h.link.replyWhenProbed { armed++ }
        assertTrue(h.controlSent.isEmpty())
        h.link.onCarBytes(Iap2LinkEngine.MARKER.clone().apply { this[5] = 0 })
        assertEquals(0, armed)
        assertTrue(h.controlSent.isEmpty())
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        assertEquals(1, armed)
        assertArrayEquals(Iap2LinkEngine.MARKER, h.controlSent.single())
        assertTrue(h.eventSent.isEmpty())
    }

    internal class Harness(
        notificationIdempotence: Boolean = Iap2Notifications.IDEMPOTENCE_ENABLED,
        memoryKey: String? = null,
        // 显式默认关闭：避免测试顺序改变时被进程级运行时开关带到实验路径。
        scopedMemory: Boolean = false,
        sessionCancelled: () -> Boolean = { false },
        syncCarWithPlayback: Boolean = false,
        suppressUndeclaredBurst: Boolean = false,
    ) {
        var deviceUuid: String? = null
        var deliverControl: ((ByteArray) -> Unit)? = null
        val controlSent = ArrayList<ByteArray>()
        val allControl = ArrayList<ByteArray>()
        val eventSent = ArrayList<ByteArray>()
        val car = Iap2LinkEngine()
        val link =
            VirtualIap2Link(
                log = { },
                sendEventIap = {
                    eventSent.add(it)
                    true
                },
                sendControlIap = {
                    controlSent.add(it)
                    allControl.add(it)
                    deliverControl?.invoke(it)
                },
                tunnelWriter = { null },
                // 关闭节拍线程：测试内确定性驱动（无重传干扰）
                alive = { false },
                nowMillis = { clock },
                notificationIdempotence = notificationIdempotence,
                // C3-3 实例作用域记忆：memoryKey 非空时模拟本机绑定派生的强实例。
                compatibility = {
                    ReceiverCompatibility.Policy(
                        family = ReceiverCompatibility.Family.GENERIC,
                        pairingMode = ReceiverCompatibility.PairingMode.PROBE,
                        bluetoothRole = ReceiverCompatibility.BluetoothRole.KEEP_DURING_BRINGUP,
                        linkGeneration = ReceiverProfile.LinkGeneration.EVENT_LINK,
                        allowBluetoothRetireRetry = false,
                        requiresRealBluetoothIdentity = false,
                        memoryKey = memoryKey,
                        rules = emptyList(),
                        syncCarWithPlayback = syncCarWithPlayback,
                    )
                },
                memoryScopeOverride = scopedMemory,
                sessionCancelled = sessionCancelled,
                deviceUuid = { deviceUuid },
                suppressUndeclaredBurst = { suppressUndeclaredBurst },
            )
        var clock = 0L
        var now = 1L

        /** 车机→手机：喂字节并冲刷链路出站。 */
        fun carToLink() {
            val out = car.takeOutput()
            if (out.isNotEmpty()) link.onCarBytes(out)
        }

        /** 手机→车机：把控制通道出站字节喂回车机引擎。 */
        fun linkToCar() {
            while (controlSent.isNotEmpty()) {
                val batch = controlSent.toList()
                controlSent.clear()
                batch.forEach { car.feed(it, now) }
            }
        }

        fun exchange() {
            carToLink()
            linkToCar()
            now += 600
            clock += 600
            // 车机侧驱动计时器：采纳对端表后按超时机制补裸 ACK（真机行为同此——
            // BT 日志里我们的 SYN|ACK 之后车机立即回 ACK）
            car.advanceTime(now)
            linkToCar()
        }

        fun exchangeUntilNormal(rounds: Int = 8) {
            repeat(rounds) {
                exchange()
                if (car.state == Iap2LinkEngine.State.NORMAL) {
                    carToLink()
                    linkToCar()
                    return
                }
            }
        }

        /** 车机发一条 CSM，返回手机随后经控制通道发出的 CSM 消息号序列。 */
        fun carSends(
            messageId: Int,
            body: ByteArray = ByteArray(0),
        ): List<Int> {
            val before = controlFrames().size
            assertTrue(car.sendControl(Iap2Csm.encode(messageId, body), now))
            exchange()
            val ids = controlFrames().drop(before).map { it.second }
            return ids
        }

        /** 控制通道出站 →（链路帧拆分）→ 完整 CSM 帧字节与其消息号。
         *  每个链路帧载荷恰好一条 CSM：必须逐帧新建 Parser——SYN|ACK 的 LSP 载荷
         *  不是 CSM，共用有状态解析器会污染后续帧的边界。 */
        fun controlFrames(): List<Pair<ByteArray, Int>> {
            val out = ArrayList<Pair<ByteArray, Int>>()
            for (chunk in allControl) {
                splitLinkFrames(chunk).forEach { payload ->
                    Iap2Csm.Parser().offer(payload).forEach { frame ->
                        out.add(payload to frame.messageId)
                    }
                }
            }
            return out
        }

        /** 最近一条指定消息号的完整 CSM 帧字节（Frida 常量逐字节比对用）。 */
        fun lastRawFrameOf(messageId: Int): ByteArray? = controlFrames().lastOrNull { it.second == messageId }?.first

        /** 已发 0xAA02 挑战的长度序列（param 0 长度；多条时按出现顺序）。 */
        fun challengeLengths(): List<Int> =
            controlFrames()
                .filter { it.second == 0xAA02 }
                .map { (raw, _) ->
                    Iap2Csm
                        .parseParams(raw.copyOfRange(6, raw.size))
                        .first()
                        .value.size
                }
    }

    @Test
    fun wirelessUnavailableIsQueuedOncePerReadyTunnelWithExperimentEnabled() {
        for ((h, expectedCount) in listOf(Harness() to 2, Harness(true) to 1, Harness(true) to 1)) {
            assertFalse(h.link.announceWirelessUnavailable())
            h.link.armMib3()
            h.car.start(0)
            h.exchangeUntilNormal()
            assertTrue(h.link.announceWirelessUnavailable())
            assertTrue(h.link.announceWirelessUnavailable())
            val updates = h.controlFrames().filter { it.second == 0x4E0D }
            assertEquals(expectedCount, updates.size)
            updates.forEach { (raw, _) ->
                assertArrayEquals(byteArrayOf(0x40, 0x40, 0, 11, 0x4E, 0x0D, 0, 5, 0, 0, 0), raw)
            }
        }
    }

    @Test
    fun mib3ArmSendsExactlyOneDetectOnControlChannel() {
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.link.armMib3()
        assertEquals(listOf(Iap2LinkEngine.MARKER.toList()), h.controlSent.map { it.toList() })
        assertTrue(h.eventSent.isEmpty())
    }

    @Test
    fun preArmMarkerGetsNoReply() {
        val h = Harness()
        h.link.begin()
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        assertTrue(h.controlSent.isEmpty())
        assertTrue(h.eventSent.isEmpty())
    }

    @Test
    fun passiveReceiverMarkerTriggersWithoutAnUnsolicitedDetect() {
        val h = Harness()
        var linkStarts = 0
        h.link.onControlLinkStarted = { linkStarts++ }
        h.link.setGeneration(ReceiverProfile.LinkGeneration.EVENT_LINK)
        h.link.prepareForReceiverMarkers()
        assertTrue("passive preparation must not send POST /command", h.controlSent.isEmpty())
        assertTrue(h.eventSent.isEmpty())

        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        assertTrue("the receiver's first marker must trigger the control-channel handshake", h.controlSent.isNotEmpty())
        assertTrue("all negotiation bytes must stay on the control channel", h.eventSent.isEmpty())
        assertEquals(1, linkStarts)
    }

    /**
     * Honda HFT（2026-10-20 实测）：车机在事件通道上 1Hz 反复发 marker，说明它卡在
     * 探测态、在等**我们**的会话表。连着第 2 个 marker 起必须升级为「marker + 本表
     * 同步包」，且**只能走控制通道**——出站写在事件通道上车机不读（r6 踩过的坑）。
     *
     * 2026-10-23 二次定谳：该行为是**全代际**的（不再按 EVENT_LINK 分派）——奥迪
     * 同样要求链路 NORMAL，否则 RECORD 后 ~10s 被拆（0.1.9/0.1.17 双日志实证）。
     * 当年「协商挂起奥迪 UI」的真因是协商完成后缺 modesChanged 重申。
     */
    @Test
    fun repeatedMarkersUpgradeToControlChannelHandshake() {
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.EVENT_LINK)
        h.link.armMib3()
        val detect = h.controlSent.size
        // 第 1 个：还不判定（MIB3 会再发一次探测重发）
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        assertEquals("首个 marker 不应额外发字节", detect, h.controlSent.size)
        // 第 2 个：升级为 marker + 同步包
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        val sent = h.controlSent.drop(detect)
        assertTrue("重复 marker 后必须补发协商字节", sent.isNotEmpty())
        val payload = sent.fold(ByteArray(0)) { acc, bytes -> acc + bytes }
        assertTrue(
            "补发的第一批必须含 marker（FF 55）",
            payload.size >= 6 && payload[0] == 0xFF.toByte() && payload[1] == 0x55.toByte(),
        )
        assertTrue(
            "marker 之后必须紧跟 FF5A 会话表（车机等的就是它）",
            payload.size >= 12 && payload[6] == 0xFF.toByte() && payload[7] == 0x5A.toByte(),
        )
        assertTrue(
            "会话表必须带 SYN 位（0x80）",
            (payload[10].toInt() and 0x80) != 0,
        )
        assertTrue("出站绝不能落到事件通道", h.eventSent.isEmpty())
    }

    /**
     * 2026-10-23 二次定谳：**所有代际都必须响应 marker 完成链路协商**。车机的
     * marker 以 1Hz 无限重发（0.1.17 车主日志：远超旧注释的「2~5 个后静默」），
     * 不回应则链路永远到不了 NORMAL，RECORD 后 ~10s 被车机拆整条会话（0.1.9 实测
     * 10.17s、0.1.17 实测 10.18s）。当年「协商挂起奥迪 UI」的真因是协商完成后缺
     * modesChanged 重申（SessionController.scheduleModesReclaim）。
     */
    @Test
    fun markersEscalateRegardlessOfGeneration() {
        for (generation in ReceiverProfile.LinkGeneration.entries) {
            val h = Harness()
            h.link.setGeneration(generation)
            h.link.armMib3()
            val detect = h.controlSent.size
            // 第 1 个：还不判定（车机会再发探测重发）
            h.link.onCarBytes(Iap2LinkEngine.MARKER)
            assertEquals("$generation 首个 marker 不应额外发字节", detect, h.controlSent.size)
            // 第 2 个：升级为 marker + 会话表
            h.link.onCarBytes(Iap2LinkEngine.MARKER)
            assertTrue(
                "$generation 第 2 个 marker 必须触发协商字节（0.1.17 证伪「忽略」路线）",
                h.controlSent.size > detect,
            )
            assertTrue("$generation 出站不得落到事件通道", h.eventSent.isEmpty())
        }
    }

    @Test
    fun fullMib3HandshakeWithBurstAndSubscriptions() {
        val h = Harness()
        var authenticated = 0
        h.link.onAuthenticationComplete = { authenticated++ }
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        assertEquals(Iap2LinkEngine.State.NORMAL, h.car.state)
        // detect(1) + SYN|ACK + 0x1D00 已走控制通道；车机已收到 0x1D00
        assertTrue(h.controlFrames().map { it.second }.contains(0x1D00))

        // 0x1D01 → 0x1D02 + 0xAA00
        assertEquals(
            listOf(0x1D02, 0xAA00),
            h.carSends(
                0x1D01,
                Iap2Csm.string(0, "ConfigCapableCar") +
                    Iap2Csm.param(6, byteArrayOf(0x57, 0x03)) +
                    Iap2Csm.param(7, byteArrayOf(0x57, 0x02)),
            ),
        )

        // 0xAA06（auth serial）→ 再发 0xAA00
        assertEquals(listOf(0xAA00), h.carSends(0xAA06, Iap2Csm.string(0, "serial")))
        assertEquals(6, checkNotNull(h.lastRawFrameOf(0xAA00)).size)

        // 0xAA01（证书）→ 0xAA02 挑战 20B（MIB3 真机长度；DiPlay 形态为 32B）
        val challengeFrames = h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        assertEquals(listOf(0xAA02), challengeFrames)
        val challengeBody =
            h
                .lastRawFrameOf(0xAA02)!!
                .copyOfRange(6, h.lastRawFrameOf(0xAA02)!!.size)
                .let { Iap2Csm.parseParams(it).first() }
        assertEquals(20, challengeBody.value.size)
        assertEquals(0, authenticated)

        h.deviceUuid = DeviceIdentity.iap2DeviceUuid("02:00:00:00:00:02")
        // 0xAA03（签名应答）→ 0xAA05 + 突发（0x4E0C/0x5702/0xA100/0x4E0A/0x4E0B/0x4E09/0xFFFA/0xFFF0）
        assertEquals(
            listOf(0xAA05, 0x4E0C, 0x5702, 0xA100, 0x4E0A, 0x4E0B, 0x4E09, 0xFFFA, 0xFFF0),
            h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96))),
        )
        val uuid = checkNotNull(h.lastRawFrameOf(0x4E0C))
        val identity = Iap2Csm.parseParams(uuid.copyOfRange(6, uuid.size)).single()
        assertEquals(0, identity.id)
        assertEquals("00865256-196D-32D9-A63E-AD08C67CE04E\u0000", identity.value.decodeToString())
        // 0x5702 是空体。
        assertEquals(6, h.lastRawFrameOf(0x5702)!!.size)
        assertEquals(1, authenticated)

        // 订阅应答：0x5000 → 0x5001 空态；0x4157 → 0x4158；0x4154 → 0x4155；0x4170 → 0x4171
        assertEquals(listOf(0x5001), h.carSends(0x5000))
        assertEquals(listOf(0x4158), h.carSends(0x4157))
        assertEquals(listOf(0x4155), h.carSends(0x4154))
        assertEquals(listOf(0x4171), h.carSends(0x4170))
    }

    /**
     * GM A2LL（凯迪拉克 CT5）在 0x1D01 未声明可收 0xA100/0xFFFA/0xFFF0：这三条初始突发会让
     * Cinemo 在约 0.1 秒内重建链路（出画约 20 秒后断连）。抑制只对 A2LL 打开，其余突发照常发送。
     */
    @Test
    fun ct5A2llSkipsUndeclaredBurstMessages() {
        val h = Harness(suppressUndeclaredBurst = true)
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        assertEquals(
            listOf(0x1D02, 0xAA00),
            h.carSends(
                0x1D01,
                Iap2Csm.string(0, "General Motors A2LL") +
                    Iap2Csm.param(6, byteArrayOf(0x57, 0x03)) +
                    Iap2Csm.param(7, byteArrayOf(0x57, 0x02)),
            ),
        )
        assertEquals(listOf(0xAA00), h.carSends(0xAA06, Iap2Csm.string(0, "serial")))
        assertEquals(listOf(0xAA02), h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642))))
        h.deviceUuid = DeviceIdentity.iap2DeviceUuid("02:00:00:00:00:02")
        val burst = h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertEquals(listOf(0xAA05, 0x4E0C, 0x5702, 0x4E0A, 0x4E0B, 0x4E09), burst)
        assertFalse(burst.contains(0xA100))
        assertFalse(burst.contains(0xFFFA))
        assertFalse(burst.contains(0xFFF0))
    }

    @Test
    fun serialCapabilityRequestsSerialThenCertificate() {
        for (declaresSerial in listOf(false, true)) {
            val h = Harness()
            h.link.armMib3()
            h.car.start(0)
            h.exchangeUntilNormal()
            val sends = if (declaresSerial) byteArrayOf(0xAA.toByte(), 0x06) else ByteArray(0)
            assertEquals(listOf(0x1D02, 0xAA00), h.carSends(0x1D01, Iap2Csm.param(6, sends)))
            assertEquals(if (declaresSerial) 10 else 6, checkNotNull(h.lastRawFrameOf(0xAA00)).size)
            if (declaresSerial) {
                assertEquals(listOf(0xAA00), h.carSends(0xAA06, Iap2Csm.string(0, "serial")))
                assertEquals(6, checkNotNull(h.lastRawFrameOf(0xAA00)).size)
            }
        }
    }

    @Test
    fun emptyCatalogSynchronizesOnlyWithDeclaredUpdateSupportAndMatchingId() {
        for (supported in listOf(false, true)) {
            val h = Harness(syncCarWithPlayback = true)
            h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
            h.link.armMib3()
            h.car.start(0)
            h.exchangeUntilNormal()
            val sends = Iap2Csm.u16List(6, intArrayOf(0x4C00, 0x4C03))
            val receives = Iap2Csm.u16List(7, if (supported) intArrayOf(0x4C01, 0x4C04) else intArrayOf(0x4C01))
            h.carSends(0x1D01, sends + receives)
            h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
            h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
            val sync = Iap2Csm.param(4, ByteArray(0))
            assertTrue(h.carSends(0x4C03, sync).isEmpty())
            assertEquals(listOf(0x4C01), h.carSends(0x4C00))
            val info = h.lastRawFrameOf(0x4C01)!!
            assertTrue(h.carSends(0x4C03, Iap2Csm.string(0, "other") + sync).isEmpty())
            if (!supported) {
                assertEquals(6, info.size)
                continue
            }
            val group = Iap2Csm.parseParams(info.copyOfRange(6, info.size)).single()
            assertEquals(0, group.id)
            val description = Iap2Csm.parseParams(group.value).associateBy { it.id }
            assertEquals("CarWith", description.getValue(0).asString())
            val id = Iap2Csm.param(0, description.getValue(1).value)
            assertTrue(h.carSends(0x4C03, id + id + sync).isEmpty())
            assertTrue(h.carSends(0x4C03, id + sync + byteArrayOf(1)).isEmpty())
            assertEquals(listOf(0x4C04), h.carSends(0x4C03, id + sync))
            val done = h.lastRawFrameOf(0x4C04)!!
            val reply = Iap2Csm.parseParams(done.copyOfRange(6, done.size)).associateBy { it.id }
            assertEquals(setOf(0, 1, 6, 7), reply.keys)
            assertTrue(reply.getValue(0).value.contentEquals(description.getValue(1).value))
            assertEquals(
                100,
                reply
                    .getValue(7)
                    .value
                    .single()
                    .toInt(),
            )
        }
    }

    @Test
    fun cadillacQueueStepRoutesOnlyAdjacentStepsOfTheCurrentQueue() {
        for (enabled in listOf(false, true)) {
            val h = Harness(syncCarWithPlayback = enabled)
            val keys = ArrayList<Int>()
            h.link.onMediaKey = { keys += it }
            h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
            h.link.armMib3()
            h.car.start(0)
            h.exchangeUntilNormal()
            h.carSends(0x1D01, Iap2Csm.string(0, "ClusterCar") + Iap2Csm.string(1, "ModelX"))
            h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
            h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))

            fun nowPlaying(index: UInt) =
                NowPlayingState(
                    media =
                        NowPlayingMediaItem(
                            persistentId = 1uL,
                            title = "Song",
                            artist = "Artist",
                        ),
                    playback =
                        NowPlayingPlayback(
                            status = PlaybackStatus.PLAYING,
                            queueIndex = index,
                            queueCount = 5u,
                        ),
                )
            h.link.updateNowPlaying(nowPlaying(1u))
            h.linkToCar()
            val subscription =
                Iap2Csm.group(
                    NowPlayingCodec.GROUP_PLAYBACK,
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_STATUS, ByteArray(0)),
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_QUEUE_INDEX, ByteArray(0)),
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_QUEUE_COUNT, ByteArray(0)),
                )
            assertEquals(listOf(Iap2MessageIds.NOW_PLAYING_UPDATE), h.carSends(0x5000, subscription))
            assertTrue(h.carSends(0x5003, Iap2Csm.u32(1, 2L)).isEmpty())
            assertTrue(h.carSends(0x5003, Iap2Csm.u32(1, 2L)).isEmpty())
            assertTrue(h.carSends(0x5003, Iap2Csm.u32(1, 4L)).isEmpty())
            if (enabled) {
                assertEquals(listOf(android.view.KeyEvent.KEYCODE_MEDIA_NEXT), keys)
                h.link.updateNowPlaying(nowPlaying(2u))
                h.linkToCar()
                assertTrue(h.carSends(0x5003, Iap2Csm.u32(1, 1L)).isEmpty())
                assertEquals(
                    listOf(
                        android.view.KeyEvent.KEYCODE_MEDIA_NEXT,
                        android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                    ),
                    keys,
                )
            } else {
                assertTrue(keys.isEmpty())
            }
        }
    }

    @Test
    fun cadillacSuppressesAPausedNotificationOnTheInitialSubscription() {
        for (enabled in listOf(false, true)) {
            val h = Harness(syncCarWithPlayback = enabled)
            h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
            h.link.armMib3()
            h.car.start(0)
            h.exchangeUntilNormal()
            h.carSends(0x1D01, Iap2Csm.string(0, "ClusterCar") + Iap2Csm.string(1, "ModelX"))
            h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
            h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
            h.link.updateNowPlaying(
                NowPlayingState(
                    media = NowPlayingMediaItem(persistentId = 1uL, title = "Paused"),
                    playback = NowPlayingPlayback(status = PlaybackStatus.PAUSED),
                ),
            )
            h.linkToCar()
            val subscription = Iap2Csm.group(NowPlayingCodec.GROUP_PLAYBACK, Iap2Csm.param(0, ByteArray(0)))
            assertEquals(listOf(Iap2MessageIds.NOW_PLAYING_UPDATE), h.carSends(0x5000, subscription))
            val frame = checkNotNull(h.lastRawFrameOf(Iap2MessageIds.NOW_PLAYING_UPDATE))
            val playback = Iap2Csm.parseParams(frame.copyOfRange(6, frame.size)).single().value
            val status =
                Iap2Csm
                    .parseParams(playback)
                    .single()
                    .value
                    .single()
                    .toInt()
            assertEquals(if (enabled) PlaybackStatus.STOPPED.wireValue.toInt() else PlaybackStatus.PAUSED.wireValue.toInt(), status)
        }
    }

    @Test
    fun wifiConfigurationRequestRequiresBothTunnelDeclarations() {
        val sends = Iap2Csm.param(6, byteArrayOf(0x57, 0x03))
        val receives = Iap2Csm.param(7, byteArrayOf(0x57, 0x02))
        val otherMessages = Iap2Csm.param(6, byteArrayOf(0x41, 0x54)) + Iap2Csm.param(7, byteArrayOf(0x41, 0x55))

        for (capabilities in listOf(ByteArray(0), sends, receives, otherMessages)) {
            val h = Harness()
            h.link.setGeneration(ReceiverProfile.LinkGeneration.EVENT_LINK)
            h.link.armMib3()
            h.car.start(0)
            h.exchangeUntilNormal()
            h.carSends(0x1D01, Iap2Csm.string(0, "HeadUnit-1") + capabilities)
            h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))

            assertEquals(
                listOf(0xAA05, 0x4E0C, 0xA100, 0x4E0A, 0x4E0B, 0x4E09, 0xFFFA, 0xFFF0),
                h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96))),
            )
        }
    }

    @Test
    fun nowPlayingIdleReplyIsTheFridaConstantVerbatim() {
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "x"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        h.carSends(0x5000)
        // 逐字节等于 Frida 抓包常量——字段布局只存在于真机行为里，重新编码极易走样
        assertEquals(
            VirtualIap2Link.MIB3_NOW_PLAYING_UPDATE_IDLE.toList(),
            h.lastRawFrameOf(0x5001)!!.toList(),
        )
        assertEquals(
            VirtualIap2Link.MIB3_COMMUNICATIONS_UPDATE_IDLE.toList(),
            run {
                h.carSends(0x4157)
                h.lastRawFrameOf(0x4158)!!.toList()
            },
        )
    }

    @Test
    fun mib3MalformedNowPlayingSubscriptionStillGetsIdleFallback() {
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "MalformedSub"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))

        assertEquals(listOf(Iap2MessageIds.NOW_PLAYING_UPDATE), h.carSends(0x5000, byteArrayOf(0x00, 0x05)))
        assertEquals(
            VirtualIap2Link.MIB3_NOW_PLAYING_UPDATE_IDLE.toList(),
            h.lastRawFrameOf(Iap2MessageIds.NOW_PLAYING_UPDATE)!!.toList(),
        )
    }

    @Test
    fun mib3MediaOnlySubscriptionWithoutSnapshotStillGetsIdleFallback() {
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "MediaOnlySub"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))

        val body =
            Iap2Csm.group(
                NowPlayingCodec.GROUP_MEDIA_ITEM,
                Iap2Csm.param(NowPlayingCodec.MEDIA_TITLE, ByteArray(0)),
            )
        assertEquals(listOf(Iap2MessageIds.NOW_PLAYING_UPDATE), h.carSends(0x5000, body))
        assertEquals(
            VirtualIap2Link.MIB3_NOW_PLAYING_UPDATE_IDLE.toList(),
            h.lastRawFrameOf(Iap2MessageIds.NOW_PLAYING_UPDATE)!!.toList(),
        )
    }

    @Test
    fun tunnelMfiUsesRememberedLengthPerCar() {
        // 与其它测试不同身份，避免进程内记忆串扰
        val identity = "MemCar MemModel MemMfr tunnel"
        MfiLengthMemory.recordSuccess(null, identity, 32)
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "MemCar") + Iap2Csm.string(1, "MemModel") + Iap2Csm.string(2, "MemMfr"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        // 记忆命中：32B 直接排第一，不再从 20B 试起
        assertEquals(listOf(32), h.challengeLengths())
    }

    @Test
    fun silentChallengeRetriesNextLengthWithinSession() {
        val identity = "LateCar LateModel LateMfr tunnel"
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(
            0x1D01,
            Iap2Csm.string(0, "LateCar") +
                Iap2Csm.string(1, "LateModel") +
                Iap2Csm.string(2, "LateMfr"),
        )
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        assertEquals(listOf(20), h.challengeLengths())
        // 20B 静默：推进时钟越过 6s 窗口，喂一个 marker 触发节拍检查（drainLocked）
        h.clock += 7_000
        h.link.onCarBytes(ByteArray(0))
        assertEquals(listOf(20, 32), h.challengeLengths())
        // 32B 得到应答 → 0xAA05 + 突发照常
        val after = h.controlFrames().size
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertTrue(
            "frames=${h.controlFrames().drop(after).map { it.second }}",
            h
                .controlFrames()
                .drop(after)
                .map { it.second }
                .containsAll(listOf(0xAA05, 0x4E0C, 0xFFFA)),
        )
        assertEquals(
            "迟到档位成功不得被训练为成功长度",
            MfiLengthMemory.Entry(silent = setOf(20)),
            MfiLengthMemory.load(null, identity),
        )
    }

    @Test
    fun tunnelLinkDropHardRejectsThePendingMfiLength() {
        val identity = "DropCar DropModel DropMfr tunnel"
        MfiLengthMemory.recordSuccess(null, identity, 20)
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(
            0x1D01,
            Iap2Csm.string(0, "DropCar") +
                Iap2Csm.string(1, "DropModel") +
                Iap2Csm.string(2, "DropMfr"),
        )
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        assertEquals(listOf(20), h.challengeLengths())

        h.link.onCarBytes(resetLinkFrame())

        assertEquals(
            "断链后原成功档必须退出首选并进入硬拒绝",
            MfiLengthMemory.Entry(rejected = setOf(20)),
            MfiLengthMemory.load(null, identity),
        )
    }

    @Test
    fun duplicateMfiResponseAfterCompletionDoesNotOverwriteMemory() {
        val identity = "RepeatCar RepeatModel RepeatMfr tunnel"
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(
            0x1D01,
            Iap2Csm.string(0, "RepeatCar") +
                Iap2Csm.string(1, "RepeatModel") +
                Iap2Csm.string(2, "RepeatMfr"),
        )
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertEquals(MfiLengthMemory.Entry(succeeded = 20), MfiLengthMemory.load(null, identity))

        val duplicateFrames = h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))

        assertEquals(emptyList<Int>(), duplicateFrames)
        assertEquals(MfiLengthMemory.Entry(succeeded = 20), MfiLengthMemory.load(null, identity))
    }

    /** 固定长度：只发一次 32B，静默到窗口结束也不追加挑战，直接 0xAA05（不让车机排队多个认证）。 */
    @Test
    fun pinnedChallengeIsSentOnceAndNeverQueuesMore() {
        val h = Harness()
        h.link.pinnedMfiLength = 32
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "PinCar") + Iap2Csm.string(1, "PinMfr"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        assertEquals(listOf(32), h.challengeLengths())
        // 20B 档的 6 s 窗口早已过去也不换档
        h.clock += 7_000
        h.link.onCarBytes(ByteArray(0))
        assertEquals(listOf(32), h.challengeLengths())
        h.clock += VirtualIap2Link.PINNED_MFI_WINDOW_MS
        h.link.onCarBytes(ByteArray(0))
        assertEquals(listOf(32), h.challengeLengths())
        assertTrue(h.controlFrames().any { it.second == 0xAA05 })
    }

    /**
     * 0x6802 取参数：本田 HFT 实测帧 `00 06 00 00 00 03 | 00 05 00 01 04`。
     *
     * param 0 恒为 `00 03`（报告类型），param 1 才是 HID 报文（0x04 = 下一首）。
     * 旧实现取「第一个短参数」→ 永远拿到 00 03 → 位图全 0 → 按键点不出动作。
     */
    @Test
    fun hidReportComesFromParamOneNotParamZero() {
        // 单行书写：ktlint 对该规则要求「多行则一参数一行」，单行更贴近原始帧的可读形式
        val body = byteArrayOf(0x00, 0x06, 0x00, 0x00, 0x00, 0x03, 0x00, 0x05, 0x00, 0x01, 0x04)
        val report = VirtualIap2Link.hidReportFromParams(Iap2Csm.parseParams(body))
        assertEquals(listOf<Byte>(0x04), report?.toList())
    }

    @Test
    fun anonymousReceiverProbesMfiWithoutWritingUnknownMemory() {
        MfiLengthMemory.recordSuccess(null, "unknown", 32)
        MfiLengthMemory.recordSuccess(null, "tunnel", 32)
        MfiLengthMemory.recordSuccess(null, "", 32)

        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        // Empty 0x1D01 (no name/model/manufacturer): must still challenge from baseline 20B -> 32B -> 0xAA05
        h.carSends(0x1D01)
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        assertEquals(listOf(20), h.challengeLengths())

        h.clock += 7_000
        h.link.onCarBytes(ByteArray(0))
        assertEquals(listOf(20, 32), h.challengeLengths())

        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertTrue(h.controlFrames().any { it.second == 0xAA05 })
        assertEquals(MfiLengthMemory.Entry(), MfiLengthMemory.load(null, "unknown"))
        assertEquals(MfiLengthMemory.Entry(), MfiLengthMemory.load(null, "tunnel"))
        assertEquals(MfiLengthMemory.Entry(), MfiLengthMemory.load(null, ""))
    }

    private fun scopedNamespace(
        memoryKey: String,
        firmware: String,
        channel: CompatibilityMemory.Channel = CompatibilityMemory.Channel.IAP2_TUNNEL,
    ): CompatibilityMemory.Namespace =
        CompatibilityMemory.namespace(
            instance = memoryKey,
            firmware = firmware,
            channel = channel,
            item = CompatibilityMemory.Item.MFI_CHALLENGE_LENGTH,
        )!!

    /** 驱动一次 MIB3 握手到首条挑战，返回 Harness 与实际挑战长度列表。 */
    private fun firstTunnelChallenge(
        memoryKey: String?,
        firmware: String = "1.0",
        scopedMemory: Boolean = true,
        sessionCancelled: () -> Boolean = { false },
    ): Pair<Harness, List<Int>> {
        val h = Harness(memoryKey = memoryKey, scopedMemory = scopedMemory, sessionCancelled = sessionCancelled)
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(
            0x1D01,
            Iap2Csm.string(0, "SameCar") +
                Iap2Csm.string(1, "SameModel") +
                Iap2Csm.string(2, "SameMfr") +
                Iap2Csm.string(4, firmware),
        )
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        return h to h.challengeLengths()
    }

    /**
     * C3-3：两台同型号同固件的车机（0x1D01 身份完全相同）交替重连，隧道 MFi 结论按
     * 本机绑定派生的强实例隔离，各自取回自己的长度。
     */
    @Test
    fun scopedTunnelMemoryIsolatesSameModelFirmwareInstances() {
        val keyA = "rx1_" + "a".repeat(40)
        val keyB = "rx1_" + "b".repeat(40)
        CompatibilityMemory.record(
            null,
            scopedNamespace(keyA, "1.0"),
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
        )
        CompatibilityMemory.record(
            null,
            scopedNamespace(keyB, "1.0"),
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            16,
        )

        repeat(2) {
            assertEquals("实例 A 必须取回 32B", listOf(32), firstTunnelChallenge(keyA).second)
            assertEquals("实例 B 必须取回 16B，不得命中 A 的记忆", listOf(16), firstTunnelChallenge(keyB).second)
        }
    }

    @Test
    fun scopedTunnelMemoryDoesNotInheritBluetoothConclusion() {
        val key = "rx1_" + "c".repeat(40)
        CompatibilityMemory.record(
            null,
            scopedNamespace(key, "1.0", CompatibilityMemory.Channel.BLUETOOTH),
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
        )

        assertEquals("隧道按自身基线 20B 起步", listOf(20), firstTunnelChallenge(key).second)
        assertEquals(
            "隧道结果不得写回蓝牙通道",
            MfiLengthMemory.Entry(succeeded = 32),
            CompatibilityMemory.load(null, scopedNamespace(key, "1.0", CompatibilityMemory.Channel.BLUETOOTH)),
        )
    }

    @Test
    fun scopedTunnelMemoryInvalidatesOnFirmwareChange() {
        val key = "rx1_" + "d".repeat(40)
        CompatibilityMemory.record(
            null,
            scopedNamespace(key, "1.0"),
            MfiLengthMemory.Entry(),
            CompatibilityMemory.Outcome.SUCCESS,
            32,
        )

        assertEquals("固件变化后从基线重新探测", listOf(20), firstTunnelChallenge(key, firmware = "1.1").second)
        assertEquals(
            "旧固件记忆仍保留给旧固件",
            MfiLengthMemory.Entry(succeeded = 32),
            CompatibilityMemory.load(null, scopedNamespace(key, "1.0")),
        )
    }

    /** 普通网络失败不再把成功档降级；回滚只是关闭实验开关或恢复旧路径。 */
    @Test
    fun scopedTunnelNetworkFailureDoesNotDemoteKnownGoodLength() {
        val key = "rx1_" + "e".repeat(40)
        val namespace = scopedNamespace(key, "1.0")
        CompatibilityMemory.record(null, namespace, MfiLengthMemory.Entry(), CompatibilityMemory.Outcome.SUCCESS, 20)

        val (h, challenges) = firstTunnelChallenge(key)
        assertEquals(listOf(20), challenges)
        h.link.onCarBytes(resetLinkFrame())

        assertEquals(
            "链路断开属于普通网络失败，不写入长度结论",
            MfiLengthMemory.Entry(succeeded = 20),
            CompatibilityMemory.load(null, namespace),
        )
    }

    @Test
    fun scopedTunnelCancellationDoesNotWriteALengthConclusion() {
        val key = "rx1_" + "f".repeat(40)
        val namespace = scopedNamespace(key, "1.0")
        CompatibilityMemory.record(null, namespace, MfiLengthMemory.Entry(), CompatibilityMemory.Outcome.SUCCESS, 20)

        val (h, _) = firstTunnelChallenge(key, sessionCancelled = { true })
        h.link.onCarBytes(resetLinkFrame())

        assertEquals(
            "用户取消同样不归因到挑战长度",
            MfiLengthMemory.Entry(succeeded = 20),
            CompatibilityMemory.load(null, namespace),
        )
        repeat(3) {
            val (cancelled, _) = firstTunnelChallenge(key, sessionCancelled = { true })
            cancelled.link.onCarBytes(resetLinkFrame())
        }
        assertEquals(
            "重复取消不推进断链预算",
            listOf(20),
            firstTunnelChallenge(key).second,
        )
    }

    @Test
    fun scopedTunnelMemoryWithoutStrongInstanceStaysPerRound() {
        val (h, challenges) = firstTunnelChallenge(memoryKey = null)
        assertEquals(listOf(20), challenges)
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertTrue(h.controlFrames().any { it.second == 0xAA05 })

        assertEquals("无强实例时新链路仍从基线开始", listOf(20), firstTunnelChallenge(memoryKey = null).second)
    }

    /** scoped 路径的 SUCCESS/EXPLICIT_REJECT 写路径以及下一连接取回。 */
    @Test
    fun scopedTunnelWritesSuccessAndExplicitRejection() {
        val key = "rx1_" + "1".repeat(40)
        val namespace = scopedNamespace(key, "1.0")

        val (first, firstChallenges) = firstTunnelChallenge(key)
        assertEquals(listOf(20), firstChallenges)
        first.carSends(0xAA04)
        assertEquals("明确拒绝必须落盘", MfiLengthMemory.Entry(rejected = setOf(20)), CompatibilityMemory.load(null, namespace))
        assertEquals("同一链路换下一档", listOf(20, 32), first.challengeLengths())

        // 下一连接 20 沉底，32 在位置 0；成功即训练 32。
        val (second, secondChallenges) = firstTunnelChallenge(key)
        assertEquals(listOf(32), secondChallenges)
        second.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertEquals(
            MfiLengthMemory.Entry(succeeded = 32, rejected = setOf(20)),
            CompatibilityMemory.load(null, namespace),
        )

        assertEquals("成功档在下一连接直接首选", listOf(32), firstTunnelChallenge(key).second)
    }

    /** scoped 路径的 SILENT 写路径与下一连接重排。 */
    @Test
    fun scopedTunnelWritesSilence() {
        val key = "rx1_" + "2".repeat(40)
        val namespace = scopedNamespace(key, "1.0")

        val (first, firstChallenges) = firstTunnelChallenge(key)
        assertEquals(listOf(20), firstChallenges)
        first.clock += 7_000
        first.link.onCarBytes(ByteArray(0))
        assertEquals("静默必须落盘", MfiLengthMemory.Entry(silent = setOf(20)), CompatibilityMemory.load(null, namespace))
        assertEquals("同一链路换下一档", listOf(20, 32), first.challengeLengths())

        val (second, secondChallenges) = firstTunnelChallenge(key)
        assertEquals("静默档沉底，32 在位置 0", listOf(32), secondChallenges)
        second.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertEquals(
            MfiLengthMemory.Entry(succeeded = 32, silent = setOf(20)),
            CompatibilityMemory.load(null, namespace),
        )
    }

    /** scoped 路径的全静默跨连接轮换（旧 tunnel 只按固定顺序，不写轮换游标）。 */
    @Test
    fun scopedTunnelRotationCursorAdvancesAcrossConnections() {
        val key = "rx1_" + "3".repeat(40)
        val namespace = scopedNamespace(key, "1.0")
        listOf(20, 32, 16).forEach { length ->
            CompatibilityMemory.record(
                null,
                namespace,
                CompatibilityMemory.load(null, namespace),
                CompatibilityMemory.Outcome.SILENT,
                length,
            )
        }

        assertEquals("第一次全静默轮换首试 32", listOf(32), firstTunnelChallenge(key).second)
        assertEquals("第二次轮换首试 16", listOf(16), firstTunnelChallenge(key).second)
    }

    /**
     * P1-1：链路断开不写长度拒绝，但同一首长度连续断开达到预算后移到队尾；
     * 成功会清空预算。旧路径一次断链就 hard-reject，这是有意的差异。
     */
    @Test
    fun scopedTunnelLinkDropsRotateAfterBudgetWithoutRulingOutTheLength() {
        val key = "rx1_" + "4".repeat(40)
        val namespace = scopedNamespace(key, "1.0")
        CompatibilityMemory.record(null, namespace, MfiLengthMemory.Entry(), CompatibilityMemory.Outcome.SUCCESS, 20)

        val (first, firstChallenges) = firstTunnelChallenge(key)
        assertEquals(listOf(20), firstChallenges)
        first.link.onCarBytes(resetLinkFrame())
        assertEquals(
            "单次网络失败不写长度结论",
            MfiLengthMemory.Entry(succeeded = 20),
            CompatibilityMemory.load(null, namespace),
        )
        assertEquals("预算未耗尽仍从 20 开始", listOf(20), firstTunnelChallenge(key).second)

        val (second, secondChallenges) = firstTunnelChallenge(key)
        assertEquals(listOf(20), secondChallenges)
        second.link.onCarBytes(resetLinkFrame())
        assertEquals(
            "达到预算后仍不把长度写成拒绝",
            MfiLengthMemory.Entry(succeeded = 20),
            CompatibilityMemory.load(null, namespace),
        )

        val (third, thirdChallenges) = firstTunnelChallenge(key)
        assertEquals("达到断链预算后 20 移到队尾，32 首试", listOf(32), thirdChallenges)
        third.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertEquals(
            "成功后清空断链预算",
            MfiLengthMemory.Entry(succeeded = 32),
            CompatibilityMemory.load(null, namespace),
        )
    }

    @Test
    fun hidReportFallsBackToLastShortParamWhenOnlyOneGiven() {
        val body = byteArrayOf(0x00, 0x05, 0x00, 0x00, 0x08)
        val report = VirtualIap2Link.hidReportFromParams(Iap2Csm.parseParams(body))
        assertEquals(listOf<Byte>(0x08), report?.toList())
    }

    @Test
    fun nowPlayingMetadataArtworkFileTransferAndSeekWorkEndToEnd() {
        val h = Harness()
        val seeks = ArrayList<Long>()
        val ftFromPhone = ArrayList<ByteArray>()
        h.link.onNowPlayingSeek = { seeks += it }
        h.car.onFileTransferData = { ftFromPhone += it }

        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "Audi_MMI") + Iap2Csm.string(1, "MIB3"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))

        val jpeg =
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0x33, 0x44, 0xFF.toByte(), 0xD9.toByte())
        h.link.updateNowPlaying(
            NowPlayingState(
                media = NowPlayingMediaItem(persistentId = 1uL, title = "Song 1", artist = "Artist 1"),
                playback = NowPlayingPlayback(status = PlaybackStatus.PLAYING, elapsedMs = 2_000u, canSetElapsedTime = true),
            ),
            artworkJpeg = jpeg,
            artworkKey = "art-1",
        )
        h.linkToCar()

        val subBody =
            Iap2Csm.group(
                NowPlayingCodec.GROUP_MEDIA_ITEM,
                Iap2Csm.param(NowPlayingCodec.MEDIA_TITLE, ByteArray(0)),
                Iap2Csm.param(NowPlayingCodec.MEDIA_ARTIST, ByteArray(0)),
                Iap2Csm.param(NowPlayingCodec.MEDIA_ARTWORK_TRANSFER_ID, ByteArray(0)),
            ) +
                Iap2Csm.group(
                    NowPlayingCodec.GROUP_PLAYBACK,
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_STATUS, ByteArray(0)),
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_ELAPSED_MS, ByteArray(0)),
                    Iap2Csm.param(NowPlayingCodec.PLAYBACK_CAN_SET_ELAPSED_TIME, ByteArray(0)),
                )
        assertEquals(listOf(Iap2MessageIds.NOW_PLAYING_UPDATE), h.carSends(Iap2MessageIds.START_NOW_PLAYING_UPDATES, subBody))

        // Phone sent SETUP datagram over File Transfer session
        assertEquals(1, ftFromPhone.size)
        val tid = ftFromPhone.single()[0]
        assertEquals(FileTransferSender.CMD_SETUP, ftFromPhone.single()[1].toInt() and 0xFF)

        // Car requests START -> phone sends JPEG DATA -> car responds SUCCESS
        assertTrue(h.car.sendFileTransfer(byteArrayOf(tid, FileTransferSender.CMD_START.toByte()), h.now))
        h.exchange()
        assertEquals(2, ftFromPhone.size)
        assertEquals(FileTransferSender.FLAG_FIRST_AND_LAST, ftFromPhone[1][1].toInt() and 0xFF)
        assertEquals(jpeg.toList(), ftFromPhone[1].copyOfRange(2, ftFromPhone[1].size).toList())

        assertTrue(h.car.sendFileTransfer(byteArrayOf(tid, FileTransferSender.CMD_SUCCESS.toByte()), h.now))
        h.exchange()

        // Car sends 0x5003 seek -> triggers onNowPlayingSeek outside lock
        h.carSends(Iap2MessageIds.SET_NOW_PLAYING_INFORMATION, Iap2Csm.u32(0, 33_000L))
        assertEquals(listOf(33_000L), seeks)
    }

    @Test
    fun routeGuidanceHandshakeAndUpdatesWorkEndToEnd() {
        val h = Harness()
        h.link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()

        val identifyBody =
            Iap2Csm.string(0, "ClusterCar") +
                Iap2Csm.string(1, "ModelX") +
                Iap2Csm.group(
                    RouteGuidanceCodec.IDENTIFY_TLV_ROUTE_GUIDANCE_DISPLAY_COMPONENT,
                    Iap2Csm.u16(RouteGuidanceCodec.COMP_ID, 3),
                    Iap2Csm.string(RouteGuidanceCodec.COMP_NAME, "Cluster"),
                )
        h.carSends(0x1D01, identifyBody)
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))

        // Push active guidance before 0x5200 arrives
        h.link.updateRouteGuidance(
            RouteGuidance(
                componentIds = emptyList(),
                state = RouteGuidanceStateCode.ROUTE_SET,
                currentRoadName = "Main St",
                distanceToManeuver = 150u,
                distanceToManeuverUnits = DistanceUnits.METERS,
                maneuvers = listOf(Maneuver(emptyList(), 0u, ManeuverType.RIGHT_TURN, afterRoadName = "2nd Ave")),
                laneGuidance =
                    listOf(
                        LaneGuidance(
                            emptyList(),
                            0u,
                            listOf(LaneGuidanceLane(0u, LaneStatus.PREFERRED.wireValue, listOf(90), 90)),
                        ),
                    ),
            ),
        )
        h.linkToCar()

        val sentOnStart = h.carSends(Iap2MessageIds.START_ROUTE_GUIDANCE_UPDATES, Iap2Csm.u16(0, 3))
        assertEquals(
            listOf(
                Iap2MessageIds.ROUTE_GUIDANCE_UPDATE,
                Iap2MessageIds.ROUTE_GUIDANCE_MANEUVER_UPDATE,
                Iap2MessageIds.ROUTE_GUIDANCE_LANE_GUIDANCE_INFORMATION,
            ),
            sentOnStart,
        )

        val rgFrame = Iap2Csm.Parser().offer(h.lastRawFrameOf(Iap2MessageIds.ROUTE_GUIDANCE_UPDATE)!!).single()
        val compId = Iap2Csm.parseParams(rgFrame.body).first { it.id == RouteGuidanceCodec.RG_COMPONENT_IDS }.asU16()
        assertEquals(3, compId)

        // Unchanged refresh re-emits the full snapshot for receivers that expire stale guidance.
        val beforeRefresh = h.controlFrames().size
        h.link.refreshRouteGuidance()
        h.linkToCar()
        assertEquals(
            listOf(
                Iap2MessageIds.ROUTE_GUIDANCE_UPDATE,
                Iap2MessageIds.ROUTE_GUIDANCE_MANEUVER_UPDATE,
                Iap2MessageIds.ROUTE_GUIDANCE_LANE_GUIDANCE_INFORMATION,
            ),
            h.controlFrames().drop(beforeRefresh).map { it.second },
        )

        // Stop updates -> subsequent guidance changes and refreshes emit nothing
        val beforeStop = h.controlFrames().size
        h.carSends(Iap2MessageIds.STOP_ROUTE_GUIDANCE_UPDATES, Iap2Csm.u16(0, 3))
        h.link.updateRouteGuidance(RouteGuidance(emptyList(), RouteGuidanceStateCode.ARRIVED))
        h.link.refreshRouteGuidance()
        h.linkToCar()
        assertEquals(beforeStop, h.controlFrames().size)
    }

    @Test
    fun oversizedOptionalNowPlayingIsDroppedWithoutConfirmedReassemblyAndChunksWhenConfirmed() {
        fun setupSmallLink(
            maxLength: Int,
            probeOversized: Boolean,
        ): Triple<Iap2LinkEngine, VirtualIap2Link, ArrayList<ByteArray>> {
            val car = Iap2LinkEngine()
            val controlOut = ArrayList<ByteArray>()
            val link =
                VirtualIap2Link(
                    log = {},
                    sendEventIap = { true },
                    sendControlIap = { controlOut += it },
                    tunnelWriter = { null },
                    alive = { false },
                    controlIapOutputIsSynchronous = probeOversized,
                ).apply {
                    probeOversizedCsm = probeOversized
                }
            link.setGeneration(ReceiverProfile.LinkGeneration.CLASSIC_MIB3)
            link.armMib3()

            val customSyn =
                Iap2LinkEngine
                    .SynchronizationPayload(
                        maxOutgoing = 8,
                        maxLength = maxLength,
                        retransmissionTimeoutMillis = 4_000,
                        acknowledgementTimeoutMillis = 500,
                        maxRetransmissions = 4,
                        maxAcknowledgements = 3,
                        sessions = listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2)),
                    ).encode()
            val synPacket = ByteArray(9 + customSyn.size + 1)
            synPacket[0] = 0xFF.toByte()
            synPacket[1] = 0x5A
            synPacket[2] = (synPacket.size ushr 8).toByte()
            synPacket[3] = synPacket.size.toByte()
            synPacket[4] = 0x80.toByte()
            synPacket[5] = 99
            synPacket[6] = 0
            synPacket[7] = 0
            var hsum = 0
            for (i in 0 until 8) hsum += synPacket[i].toInt() and 0xFF
            synPacket[8] = (-hsum and 0xFF).toByte()
            customSyn.copyInto(synPacket, 9)
            var psum = 0
            for (b in customSyn) psum += b.toInt() and 0xFF
            synPacket[synPacket.size - 1] = (-psum and 0xFF).toByte()

            car.enterNegotiating()
            link.onCarBytes(synPacket)
            controlOut.forEach { car.feed(it, 10L) }
            controlOut.clear()
            car.advanceTime(600L)
            link.onCarBytes(car.takeOutput())
            return Triple(car, link, controlOut)
        }

        fun driveCarCsm(
            car: Iap2LinkEngine,
            link: VirtualIap2Link,
            controlOut: ArrayList<ByteArray>,
            id: Int,
            body: ByteArray,
            clockStart: Long,
        ) {
            assertTrue(car.sendControl(Iap2Csm.encode(id, body), clockStart))
            var t = clockStart + 10L
            for (step in 0 until 16) {
                val carOut = car.takeOutput()
                if (carOut.isNotEmpty()) link.onCarBytes(carOut)
                val hadControlOut = controlOut.isNotEmpty()
                if (hadControlOut) {
                    controlOut.toList().forEach { car.feed(it, t) }
                    controlOut.clear()
                }
                if (carOut.isEmpty() && !hadControlOut) break
                t += 10L
            }
        }

        val longTitle = "Very Long Song Title That Exceeds Small MTU Limit Easily 0123456789"
        val mediaGroupSub =
            Iap2Csm.group(
                NowPlayingCodec.GROUP_MEDIA_ITEM,
                Iap2Csm.param(NowPlayingCodec.MEDIA_TITLE, ByteArray(0)),
                Iap2Csm.param(NowPlayingCodec.MEDIA_ARTIST, ByteArray(0)),
            )

        // 1) Without confirmed CSM reassembly, oversized optional 0x5001 is dropped without killing the link.
        run {
            val (car, link, controlOut) = setupSmallLink(maxLength = 64, probeOversized = false)
            driveCarCsm(car, link, controlOut, 0x1D01, Iap2Csm.string(0, "UnconfirmedCar"), 700L)
            driveCarCsm(car, link, controlOut, 0xAA01, Iap2Csm.param(0, ByteArray(32)), 800L)
            driveCarCsm(car, link, controlOut, 0xAA03, Iap2Csm.param(0, ByteArray(32)), 900L)
            link.updateNowPlaying(
                NowPlayingState(
                    media = NowPlayingMediaItem(persistentId = 1uL, title = longTitle, artist = "Long Artist Name"),
                    playback = NowPlayingPlayback(status = PlaybackStatus.PLAYING),
                ),
            )
            driveCarCsm(car, link, controlOut, Iap2MessageIds.START_NOW_PLAYING_UPDATES, mediaGroupSub, 1000L)
            assertFalse(car.isDead)
            val parser = Iap2Csm.Parser()
            val frames = ArrayList<Iap2Csm.Frame>()
            while (true) {
                val ev = car.pollEvent() ?: break
                if (ev is Iap2LinkEngine.Event.Control) frames += parser.offer(ev.bytes)
            }
            assertFalse(frames.any { it.messageId == Iap2MessageIds.NOW_PLAYING_UPDATE })
        }

        // 2) With CSM reassembly confirmed (via probed oversized first challenge), long 0x5001 chunks & reassembles.
        run {
            // maxLength=39 -> controlPayloadLimit=29B: 20B challenge is 30B (probes in 2 chunks), 16B fallback is 26B.
            val (car, link, controlOut) = setupSmallLink(maxLength = 39, probeOversized = true)
            driveCarCsm(car, link, controlOut, 0x1D01, Iap2Csm.string(0, "ConfirmedCar"), 700L)
            driveCarCsm(car, link, controlOut, 0xAA01, Iap2Csm.param(0, ByteArray(16)), 800L)
            driveCarCsm(car, link, controlOut, 0xAA03, Iap2Csm.param(0, ByteArray(16)), 900L)

            link.updateNowPlaying(
                NowPlayingState(
                    media = NowPlayingMediaItem(persistentId = 1uL, title = longTitle, artist = "Long Artist Name"),
                    playback = NowPlayingPlayback(status = PlaybackStatus.PLAYING),
                ),
            )
            var t = 1000L
            repeat(6) {
                controlOut.toList().forEach { car.feed(it, t) }
                controlOut.clear()
                val ack = car.takeOutput()
                if (ack.isNotEmpty()) link.onCarBytes(ack)
                t += 10L
            }
            driveCarCsm(car, link, controlOut, Iap2MessageIds.START_NOW_PLAYING_UPDATES, mediaGroupSub, 1200L)

            val csmParser = Iap2Csm.Parser()
            val frames = ArrayList<Iap2Csm.Frame>()
            while (true) {
                val ev = car.pollEvent() ?: break
                if (ev is Iap2LinkEngine.Event.Control) {
                    frames += csmParser.offer(ev.bytes)
                }
            }
            val npFrame = frames.last { it.messageId == Iap2MessageIds.NOW_PLAYING_UPDATE }
            val mediaGroup = Iap2Csm.parseParams(npFrame.body).first { it.id == NowPlayingCodec.GROUP_MEDIA_ITEM }
            val mediaMap = Iap2Csm.parseParams(mediaGroup.value).associateBy { it.id }
            assertEquals(
                longTitle,
                mediaMap[NowPlayingCodec.MEDIA_TITLE]
                    ?.value
                    ?.dropLast(1)
                    ?.toByteArray()
                    ?.decodeToString(),
            )
            assertEquals(
                "Long Artist Name",
                mediaMap[NowPlayingCodec.MEDIA_ARTIST]
                    ?.value
                    ?.dropLast(1)
                    ?.toByteArray()
                    ?.decodeToString(),
            )
        }
    }

    @Test
    fun multiComponentStartHidPreservesConsumerDescriptorWhenTouchRegistersLater() {
        val h = Harness()
        val firedKeys = ArrayList<Int>()
        h.link.onMediaKey = { firedKeys += it }
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        assertEquals(Iap2LinkEngine.State.NORMAL, h.car.state)

        val consumerDescriptor =
            byteArrayOf(
                0x05,
                0x0C,
                0x09,
                0x01,
                0xA1.toByte(),
                0x01,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95.toByte(),
                0x04,
                0x09,
                0xB0.toByte(),
                0x09,
                0xB1.toByte(),
                0x09,
                0xB5.toByte(),
                0x09,
                0xB6.toByte(),
                0x81.toByte(),
                0x02,
                0x75,
                0x04,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x03,
                0xC0.toByte(),
            )
        val touchDescriptor =
            byteArrayOf(
                0x05,
                0x0D,
                0x09,
                0x04,
                0xA1.toByte(),
                0x01,
                0x09,
                0x22,
                0xA1.toByte(),
                0x02,
                0x09,
                0x33,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0xC0.toByte(),
                0xC0.toByte(),
            )

        // 先注册 componentId=1（媒体键），再注册 componentId=2（触摸屏）
        h.carSends(0x6800, Iap2Csm.param(0, byteArrayOf(0x00, 0x01)) + Iap2Csm.param(4, consumerDescriptor))
        h.carSends(0x6800, Iap2Csm.param(0, byteArrayOf(0x00, 0x02)) + Iap2Csm.param(4, touchDescriptor))

        // componentId=1 按下「下一首」(0x04) → 触发 NEXT；componentId=2 触摸报文不影响边沿状态
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x01)) + Iap2Csm.param(1, byteArrayOf(0x04)))
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x02)) + Iap2Csm.param(1, byteArrayOf(0x00)))
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x01)) + Iap2Csm.param(1, byteArrayOf(0x04)))
        assertEquals(listOf(android.view.KeyEvent.KEYCODE_MEDIA_NEXT), firedKeys)

        // componentId=1 松开后再按「暂停」(0x02) → 触发 PAUSE
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x01)) + Iap2Csm.param(1, byteArrayOf(0x00)))
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x01)) + Iap2Csm.param(1, byteArrayOf(0x02)))
        assertEquals(
            listOf(android.view.KeyEvent.KEYCODE_MEDIA_NEXT, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE),
            firedKeys,
        )
    }

    @Test
    fun iap2HidCalibrationHookOverridesDefaultParserWhenHandledOrIntercepted() {
        val h = Harness()
        val firedMedia = ArrayList<Int>()
        var voiceTriggered = 0
        val seenFrames = ArrayList<com.mcarplay.app.input.RawHidFrame>()
        h.link.onMediaKey = { firedMedia += it }
        h.link.onVoiceKey = { voiceTriggered++ }
        h.link.onHidFrame = { frame ->
            seenFrames += frame
            when {
                frame.bytes.contentEquals(byteArrayOf(0x7F)) ->
                    com.mcarplay.app.input.HidCalibrationResult.Handled(
                        listOf(com.mcarplay.app.input.CalibratedAction.PLAY_PAUSE),
                    )
                frame.bytes.contentEquals(byteArrayOf(0x7E)) ->
                    com.mcarplay.app.input.HidCalibrationResult.Handled(
                        listOf(com.mcarplay.app.input.CalibratedAction.VOICE),
                    )
                frame.bytes.contentEquals(byteArrayOf(0x7D)) ->
                    com.mcarplay.app.input.HidCalibrationResult.Intercepted
                else -> com.mcarplay.app.input.HidCalibrationResult.PassThrough
            }
        }
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()

        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(1, byteArrayOf(0x7F)))
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(1, byteArrayOf(0x7E)))
        // 0x7D 被 Intercepted 消费，即使没有描述符也不走旧回退
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(1, byteArrayOf(0x7D)))
        assertEquals(3, seenFrames.size)
        assertEquals("3", seenFrames[0].sourceId)
        assertEquals(listOf(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE), firedMedia)
        assertEquals(1, voiceTriggered)
    }

    @Test
    fun iap2ResidualBitmapReportContinuesToDefaultDecoder() {
        val h = Harness()
        val firedMedia = ArrayList<Int>()
        var voiceTriggered = 0
        h.link.onMediaKey = { firedMedia += it }
        h.link.onVoiceKey = { voiceTriggered++ }
        val consumerDescriptor =
            byteArrayOf(
                0x05,
                0x0C,
                0x09,
                0x01,
                0xA1.toByte(),
                0x01,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95.toByte(),
                0x04,
                0x09,
                0xB0.toByte(),
                0x09,
                0xB1.toByte(),
                0x09,
                0xB5.toByte(),
                0x09,
                0xB6.toByte(),
                0x81.toByte(),
                0x02,
                0x75,
                0x04,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x03,
                0xC0.toByte(),
            )
        h.link.onHidFrame = { frame ->
            if ((frame.bytes[0].toInt() and 0x04) != 0) {
                com.mcarplay.app.input.HidCalibrationResult.Handled(
                    actions = listOf(com.mcarplay.app.input.CalibratedAction.VOICE),
                    residualReport = byteArrayOf((frame.bytes[0].toInt() and 0x04.inv()).toByte()),
                )
            } else {
                com.mcarplay.app.input.HidCalibrationResult.PassThrough
            }
        }
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()

        h.carSends(0x6800, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(4, consumerDescriptor))
        // Bit 0x04 handled as VOICE, remaining bit 0x02 decoded by default ConsumerKeys as PAUSE
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(1, byteArrayOf(0x06)))
        assertEquals(1, voiceTriggered)
        assertEquals(listOf(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE), firedMedia)
    }

    @Test
    fun iap2DefaultMediaKeyEdgeIsolatedByReportId() {
        val h = Harness()
        val firedMedia = ArrayList<Int>()
        h.link.onMediaKey = { firedMedia += it }
        // Report ID 1 = Keypad; Report ID 2 = Consumer bitmap (B0, B1, B5, B6)
        val compositeDescriptor =
            byteArrayOf(
                0x05,
                0x01,
                0x09,
                0x06,
                0xA1.toByte(),
                0x01,
                0x85.toByte(),
                0x01,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95.toByte(),
                0x08,
                0x09,
                0x30,
                0x81.toByte(),
                0x02,
                0xC0.toByte(),
                0x05,
                0x0C,
                0x09,
                0x01,
                0xA1.toByte(),
                0x01,
                0x85.toByte(),
                0x02,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95.toByte(),
                0x04,
                0x09,
                0xB0.toByte(),
                0x09,
                0xB1.toByte(),
                0x09,
                0xB5.toByte(),
                0x09,
                0xB6.toByte(),
                0x81.toByte(),
                0x02,
                0x75,
                0x04,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x03,
                0xC0.toByte(),
            )
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()

        h.carSends(0x6800, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(4, compositeDescriptor))
        // Note: Harness.exchange() advances clock by 600ms per carSends(), wait: two steps is 1200ms (<1500ms)
        h.clock = 10_000L
        // Report ID 2 NEXT pressed (02 04) -> fires once
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(1, byteArrayOf(0x02, 0x04)))
        // Unrelated Report ID 1 (01 00) interleaved while clock hasn't hit 1500ms -> must NOT reset Report ID 2's edge
        h.clock = 10_100L
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(1, byteArrayOf(0x01, 0x00)))
        h.clock = 10_200L
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(1, byteArrayOf(0x02, 0x04)))
        assertEquals(listOf(android.view.KeyEvent.KEYCODE_MEDIA_NEXT), firedMedia)

        // Report ID 2 idle (02 00) then press (02 04) -> fires second time
        h.clock = 10_300L
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(1, byteArrayOf(0x02, 0x00)))
        h.clock = 10_400L
        h.carSends(0x6802, Iap2Csm.param(0, byteArrayOf(0x00, 0x03)) + Iap2Csm.param(1, byteArrayOf(0x02, 0x04)))
        assertEquals(
            listOf(android.view.KeyEvent.KEYCODE_MEDIA_NEXT, android.view.KeyEvent.KEYCODE_MEDIA_NEXT),
            firedMedia,
        )
    }
}
