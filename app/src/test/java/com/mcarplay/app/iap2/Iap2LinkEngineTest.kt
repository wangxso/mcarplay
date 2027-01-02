package com.mcarplay.app.iap2

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 两个链路引擎通过直接交换输出字节完成握手与数据往返（无线程、无 I/O）。 */
class Iap2LinkEngineTest {
    @Test
    fun handshakeReachesNormalOnBothSides() {
        val phone = Iap2LinkEngine()
        val accessory = Iap2LinkEngine()

        phone.start(0)
        accessory.start(0)

        exchange(phone, accessory)
        exchange(phone, accessory)
        exchange(phone, accessory)

        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertEquals(Iap2LinkEngine.State.NORMAL, accessory.state)
        assertEquals(4, accessory.peerSynchronization?.maxOutgoing)
        assertTrue(phone.peerSynchronization?.sessions?.any { it.id == Iap2LinkEngine.SESSION_CONTROL } == true)
    }

    @Test
    fun probeFirstWaitsForACompleteMarkerBeforeSendingSyn() {
        val phone = Iap2LinkEngine(maxOutgoing = 0x7F, waitForPeerMarker = true)
        val accessory = Iap2LinkEngine()
        val marker = Iap2LinkEngine.MARKER
        var markerCount = 0
        phone.onPeerMarkerReceived = { markerCount++ }
        phone.start(0)
        assertArrayEquals(marker, phone.takeOutput())

        phone.advanceTime(500)
        assertTrue(phone.takeOutput().isEmpty())
        phone.advanceTime(1_000)
        assertArrayEquals(marker, phone.takeOutput())
        phone.feed(marker.copyOfRange(0, 2) + byteArrayOf(0, 0, 0, 0), 1_010)
        phone.feed(marker.copyOfRange(0, 3), 1_020)
        assertTrue(phone.takeOutput().isEmpty())
        assertEquals(0, markerCount)

        phone.feed(marker.copyOfRange(3, marker.size), 1_030)
        assertEquals(1, markerCount)
        val syn = phone.takeOutput()
        assertEquals(0x80, parseFrames(syn).single().control)
        phone.feed(marker, 1_040)
        assertTrue(phone.takeOutput().isEmpty())
        assertEquals(1, markerCount)

        accessory.enterNegotiating()
        accessory.feed(syn, 1_050)
        assertEquals(0x7F, accessory.peerSynchronization?.maxOutgoing)
        phone.feed(accessory.takeOutput(), 1_060)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    @Test
    fun probeFirstRepliesToPeerSynArrivingWithMarker() {
        val phone = Iap2LinkEngine(waitForPeerMarker = true)
        phone.start(0)
        phone.takeOutput()

        phone.feed(synFrame(peerSequence = 191), 20)
        val reply = parseFrames(phone.takeOutput()).single()
        assertEquals(0xC0, reply.control)
        assertEquals(191, reply.ack)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
        phone.feed(ackFrame(ack = reply.sequence), 21)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    /**
     * 事件通道形态：车机只反复发 marker、一条同步包都不发（Honda HFT 2026-10-20 实测
     * 60 秒 60 个 marker），说明它卡在探测态、在等**我们**的会话表。
     * 已处于 NEGOTIATING 时 [Iap2LinkEngine.initiate] 必须仍能发出「marker + FF5A SYN」，
     * 双方随即收敛到 NORMAL——这是切歌按键通路的入口。
     */
    @Test
    fun initiateFromNegotiatingSendsMarkerAndSynThenReachesNormal() {
        val phone = Iap2LinkEngine()
        val accessory = Iap2LinkEngine()
        // 双方都是静默待命（只发 marker 不发起协商）
        phone.enterNegotiating()
        accessory.enterNegotiating()

        phone.initiate(0)
        val out = phone.takeOutput()
        assertArrayEquals("首帧必须是 marker", Iap2LinkEngine.MARKER, out.copyOfRange(0, 6))
        val frames = parseFrames(out)
        assertEquals("marker 之后必须紧跟一条同步包", 1, frames.size)
        assertTrue("同步包 control 必须带 SYN 位（0x80）", frames[0].control and 0x80 != 0)

        // 车机侧收到「marker + 本表 SYN」→ 回 SYN|ACK（这就是日志里应当出现的推进）
        accessory.feed(out, tick())
        assertEquals("响应方等待最终 ACK", Iap2LinkEngine.State.NEGOTIATING, accessory.state)
        phone.feed(accessory.takeOutput(), tick())
        accessory.feed(phone.takeOutput(), tick())
        assertEquals(Iap2LinkEngine.State.NORMAL, accessory.state)
        assertEquals("实际 phone=${phone.state}", Iap2LinkEngine.State.NORMAL, phone.state)
        assertTrue(
            "双方都必须采纳对方的会话表",
            phone.peerSynchronization != null && accessory.peerSynchronization != null,
        )
    }

    /**
     * 轮次用尽后必须能停手：控制通道上无限 500ms 打点会把车机 CarPlay 栈刷懵，
     * 所以上层按轮次重开、轮次用尽后调 [Iap2LinkEngine.stopNegotiationRetries]。
     * 停手后不得再产出任何出站字节，状态保持 NEGOTIATING（等车机自己发 CSM）。
     */
    @Test
    fun stopNegotiationRetriesSilencesResends() {
        val phone = Iap2LinkEngine()
        phone.enterNegotiating()
        phone.initiate(0)
        phone.takeOutput()

        phone.advanceTime(1_000L)
        assertTrue("未停手时必须仍在重发 marker/同步包", phone.takeOutput().isNotEmpty())

        phone.stopNegotiationRetries()
        phone.advanceTime(60_000L)
        assertTrue("停手后不得再有任何出站字节", phone.takeOutput().isEmpty())
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
    }

    @Test
    fun controlPayloadRoundTripBothDirections() {
        val phone = Iap2LinkEngine()
        val accessory = Iap2LinkEngine()
        phone.start(0)
        accessory.start(0)
        exchangeUntilNormal(phone, accessory)

        val phoneToAccessory = Iap2Csm.encode(0x1D00)
        assertTrue(phone.sendControl(phoneToAccessory, 1))
        exchange(phone, accessory)
        val receivedAtAccessory = pollControls(accessory)
        assertEquals(1, receivedAtAccessory.size)
        assertArrayEquals(phoneToAccessory, receivedAtAccessory[0])

        val accessoryToPhone = Iap2Csm.encode(0x1D01, Iap2Csm.string(0, "CarPlay HU"))
        assertTrue(accessory.sendControl(accessoryToPhone, 2))
        exchange(phone, accessory)
        val receivedAtPhone = pollControls(phone)
        assertEquals(1, receivedAtPhone.size)
        assertArrayEquals(accessoryToPhone, receivedAtPhone[0])
    }

    @Test
    fun duplicateFrameIsReAcknowledgedNotRedelivered() {
        val phone = Iap2LinkEngine()
        val accessory = Iap2LinkEngine()
        phone.start(0)
        accessory.start(0)
        exchangeUntilNormal(phone, accessory)

        val payload = Iap2Csm.encode(0x1D02)
        assertTrue(phone.sendControl(payload, 1))
        // 截获 phone 输出的数据帧，重复喂给 accessory 两次
        val dataFrame = phone.takeOutput()
        accessory.feed(dataFrame, 2)
        accessory.feed(dataFrame, 3)

        assertEquals(1, pollControls(accessory).size)
    }

    @Test
    fun windowBacklogFlushesAfterAcknowledgement() {
        val phone = Iap2LinkEngine(maxOutgoing = 2)
        val accessory = Iap2LinkEngine(maxOutgoing = 8)
        phone.start(0)
        accessory.start(0)
        exchangeUntilNormal(phone, accessory)

        val frames = (0 until 5).map { Iap2Csm.encode(0x5000 + it) }
        frames.forEach { assertTrue(phone.sendControl(it, 10)) }
        // 窗口 2：只有前 2 帧立即发出，其余积压；ACK 后由 handleAcknowledgement 冲刷
        var now = 11L
        while (pollControls(accessory).size < 5) {
            exchange(phone, accessory)
            now += 1
            phone.advanceTime(now)
            accessory.advanceTime(now)
            assertTrue(!phone.isDead && !accessory.isDead)
        }
    }

    // ---- 协商细节回归 ----

    @Test
    fun bluetoothResponderEchoesSplitMarkerAndWaitsForSynAndMatchingAck() {
        val phone = Iap2LinkEngine()
        phone.startBluetoothResponder()
        phone.advanceTime(5_000)
        assertTrue(phone.takeOutput().isEmpty())

        val marker = Iap2LinkEngine.MARKER
        phone.feed(marker.copyOfRange(0, 3), 5_001)
        assertTrue(phone.takeOutput().isEmpty())
        phone.feed(marker.copyOfRange(3, marker.size), 5_002)
        assertArrayEquals(marker, phone.takeOutput())
        phone.advanceTime(7_000)
        assertTrue(phone.takeOutput().isEmpty())

        val syn = synFrame(peerSequence = 42).drop(marker.size).toByteArray()
        phone.feed(syn, 7_001)
        val echo = phone.takeOutput()
        val frame = parseFrames(echo).single()
        assertEquals(0xC0, frame.control)
        assertEquals(42, frame.ack)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
        assertTrue(phone.sendControl(byteArrayOf(1), 7_002))
        assertTrue(phone.takeOutput().isEmpty())

        phone.feed(ackFrame(ack = frame.sequence + 1), 7_003)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
        phone.feed(syn, 7_004)
        assertArrayEquals(echo, phone.takeOutput())
        phone.feed(ackFrame(ack = frame.sequence), 7_005)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    @Test
    fun eventResponderQueuesControlUntilMatchingHandshakeAck() {
        val phone = Iap2LinkEngine()
        phone.enterNegotiating()
        phone.feed(synFrame(peerSequence = 42), 1)
        val echo = parseFrames(phone.takeOutput()).single()
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
        assertTrue(phone.sendControl(Iap2Csm.encode(0x1D00), 2))
        assertTrue(phone.takeOutput().isEmpty())

        phone.feed(ackFrame(ack = echo.sequence + 1), 3)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
        assertTrue(phone.takeOutput().isEmpty())
        phone.feed(ackFrame(ack = echo.sequence), 4)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertEquals(
            0x1D00,
            Iap2Csm
                .Parser()
                .offer(phone.takeOutput().let { it.copyOfRange(Iap2LinkEngine.HEADER_BYTES, it.size - 1) })
                .single()
                .messageId,
        )
    }

    @Test
    fun gs3ResponderCombinesMarkerFirstWithTheWideInitialWindow() {
        val phone = Iap2LinkEngine(maxOutgoing = 0x7F, waitForPeerMarker = true)
        phone.startBluetoothResponder()
        assertTrue(phone.takeOutput().isEmpty())

        phone.feed(Iap2LinkEngine.MARKER, 1)
        assertArrayEquals(Iap2LinkEngine.MARKER, phone.takeOutput())
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)

        phone.feed(synFrame(peerSequence = 77).drop(Iap2LinkEngine.MARKER.size).toByteArray(), 2)
        val echo = phone.takeOutput()
        val synAck = parseFrames(echo).single()
        assertEquals(0xC0, synAck.control)
        assertEquals(77, synAck.ack)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)

        phone.feed(ackFrame(ack = synAck.sequence + 1), 3)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)

        phone.feed(ackFrame(ack = synAck.sequence), 4)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertEquals(4, phone.peerSynchronization?.maxOutgoing)
        val advertisedMaxOutgoing = echo[Iap2LinkEngine.HEADER_BYTES + 1].toInt() and 0xFF
        assertEquals(0x7F, advertisedMaxOutgoing)
    }

    /**
     * SYN-ACK 必须使用**新的**发送序号（对端按 `SYN.seq + 1` 校验）。
     *
     * 2026-10-19 BMW 87866 实车日志：我方 SYN 与 SYN-ACK 同为 seq=99，车机判为重复帧
     * 丢弃，14 轮协商全部超时、133 条 SYN 未换回一条 ACK。catplay 用 `take_own_seq()`
     * 消耗新序号，这里锁死该行为。
     */
    @Test
    fun synAckUsesFreshSequenceNumber() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput() // marker + 我方 SYN（seq=99）

        phone.feed(synFrame(peerSequence = 161), 1)
        val frames = parseFrames(phone.takeOutput())
        val synAck = frames.single { it.control == 0xC0 }

        assertEquals("ack 必须回显对端 SYN 序号", 161, synAck.ack)
        assertEquals("SYN-ACK 序号必须比 SYN 大 1", 100, synAck.sequence)
    }

    /**
     * 协商期间**每一条** SYN 都要回 SYN|ACK。
     *
     * BMW 每轮重试都用新序号重开协商；旧实现只在首次采纳时回显，其余只回裸 ACK，
     * 车机永远走不完协商。catplay `on_recv_neg_host` 对每条 SYN 都发 SYN+ACK。
     */
    @Test
    fun everySynGetsASynAckReply() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        // 车机连续三轮用不同序号重开协商（复刻日志 161 → 191 → 40）
        val sequences = listOf(161, 191, 40)
        val replies = ArrayList<Pair<Int, Int>>() // (synAckSeq, ack)
        sequences.forEachIndexed { index, peerSeq ->
            phone.feed(synFrame(peerSequence = peerSeq), (index + 1).toLong())
            parseFrames(phone.takeOutput())
                .filter { it.control == 0xC0 }
                .forEach { replies += it.sequence to it.ack }
        }

        assertEquals("每条 SYN 都应有 SYN|ACK", sequences.size, replies.size)
        assertEquals(sequences, replies.map { it.second })
        // 序号逐次递增（99 → 100 → 101 → 102）
        assertEquals(listOf(100, 101, 102), replies.map { it.first })
    }

    /** 同一个 SYN 的字节级重发必须幂等：整对帧原样重放，不推进序号、不产生新序号。 */
    @Test
    fun retransmittedSynKeepsTheSameEcho() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        phone.feed(synFrame(peerSequence = 77), 1)
        val first = phone.takeOutput()
        phone.feed(synFrame(peerSequence = 77), 2)
        val again = phone.takeOutput()

        assertArrayEquals("重传同一 SYN 应原样重放", first, again)
        assertEquals(100, parseFrames(first).single { it.control == 0xC0 }.sequence)
    }

    /**
     * 普通蓝牙链路已 NORMAL 时，对端重放**同一条**已采纳 SYN 必须收到同一份
     * SYN|ACK，而不是被静默丢弃拖到控制请求超时。重放不得回退数据序号或重置控制会话。
     */
    @Test
    fun normalLinkReplaysTheSameAdoptedSynWithoutResettingTheSession() {
        val handshake = normalHandshake()
        val phone = handshake.phone
        val accessory = handshake.accessory
        phone.rebuildOnNewSyn = true
        val adopted = phone.peerSynchronization
        val originalAck = parseFrames(handshake.firstEcho).single { it.control == 0xC0 }.ack

        // 先让接收序号前进，再重放旧 SYN：回包仍应确认原 SYN 序号，而不是当前数据序号。
        accessory.sendControl(Iap2Csm.encode(0x5003), tick())
        phone.feed(accessory.takeOutput(), tick())
        phone.takeOutput()

        phone.feed(handshake.accessorySyn, tick())

        assertFalse(phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        val replay = phone.takeOutput()
        assertArrayEquals(handshake.firstEcho, replay)
        assertEquals(originalAck, parseFrames(replay).single { it.control == 0xC0 }.ack)
        assertEquals(adopted, phone.peerSynchronization)

        // 旧 SYN 回放后，控制通道仍可用且序号没有退回。
        val payload = Iap2Csm.encode(0x5001)
        assertTrue(phone.sendControl(payload, tick()))
        accessory.feed(phone.takeOutput(), tick())
        assertArrayEquals(payload, pollControls(accessory).single())
    }

    /**
     * 普通蓝牙链路在 NORMAL 收到不同序号/会话表的新 SYN：当前没有足够证据安全地
     * 原地复用旧认证与热点状态。选择有界重建——立即结束本轮链路，而不是忽略后
     * 让上层控制请求等到未确认超时。
     */
    @Test
    fun newSynInNormalEndsTheOldLinkForBoundedRebuild() {
        val handshake = normalHandshake()
        val phone = handshake.phone
        phone.rebuildOnNewSyn = true
        val adopted = phone.peerSynchronization
        // 链路已承载过控制数据：此后的新 SYN 无法再当作协商重试。
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5001), tick()))
        handshake.accessory.feed(phone.takeOutput(), tick())
        phone.takeOutput()

        phone.feed(synFrame(peerSequence = 161), tick())

        assertTrue("新协商必须结束旧链路", phone.isDead)
        assertEquals("旧端点的会话表不能被新 SYN 覆盖", adopted, phone.peerSynchronization)
        val dead =
            generateSequence { phone.pollEvent() }
                .filterIsInstance<Iap2LinkEngine.Event.Dead>()
                .firstOrNull()
        assertTrue("必须记录有界重建原因，实际 ${dead?.reason}", dead?.reason?.contains("restarted iAP2 negotiation") == true)
        assertFalse("链路死后旧控制请求不能继续排队", phone.sendControl(Iap2Csm.encode(0x5002), tick()))
        assertTrue("链路死时不得输出半截回复", phone.takeOutput().isEmpty())
    }

    @Test
    fun virtualLinkDoesNotTearDownOnNewSynWithoutRebuildCapability() {
        val handshake = normalHandshake()
        val phone = handshake.phone

        phone.feed(synFrame(peerSequence = 161), tick())

        assertFalse("无重建能力的虚拟链路不能因新 SYN 死亡", phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertTrue("旧语义下新 SYN 不应产生半截响应", phone.takeOutput().isEmpty())
    }

    /**
     * 已建立链路上对端连发 marker（NORMAL 态）：开启 [Iap2LinkEngine.renegotiateOnPeerMarker] 后
     * 应回 marker + 新序号 SYN 请对端重开协商；单个 marker 不触发，marker 本身不改变链路代际。
     */
    @Test
    fun normalPeerMarkerBurstRepliesMarkerAndSynWithoutCountingRestart() {
        val handshake = normalHandshake()
        val phone = handshake.phone
        phone.renegotiateOnPeerMarker = true
        val events = ArrayList<String>()
        phone.onPeerRenegotiation = { events += it }
        phone.takeOutput()

        phone.feed(Iap2LinkEngine.MARKER, tick())
        assertTrue("单个 marker 不足以触发重协商", phone.takeOutput().isEmpty())
        assertTrue(events.isEmpty())
        assertEquals(0, phone.peerRestarts)

        phone.feed(Iap2LinkEngine.MARKER, tick() + 1_000)
        val reply = phone.takeOutput()
        assertArrayEquals(
            "先原样回 marker",
            Iap2LinkEngine.MARKER,
            reply.copyOfRange(0, Iap2LinkEngine.MARKER.size),
        )
        val syn = parseFrames(reply.copyOfRange(Iap2LinkEngine.MARKER.size, reply.size)).single()
        assertEquals(0x80, syn.control)
        assertEquals(1, events.size)
        assertEquals("marker 只触发重协商请求，代际要等对端新 SYN 确认", 0, phone.peerRestarts)
        assertFalse(phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    /**
     * NORMAL 态收到对端纯 SYN（新序号/新会话表）且开启重协商：不拆链，清掉旧代际在途帧，
     * 采纳新会话表并用新序号回显 SYN|ACK；对端 ACK 回显后才递增 peerRestarts 并回调。
     */
    @Test
    fun normalPeerNewSynAdoptsNewGenerationAndCountsRestartOnlyAfterEchoAck() {
        val handshake = normalHandshake()
        val phone = handshake.phone
        val accessory = handshake.accessory
        phone.renegotiateOnPeerMarker = true
        phone.rebuildOnNewSyn = true
        val restarts = ArrayList<Int>()
        phone.onPeerLinkRestart = { restarts += it }

        // 链路先承载一条真实控制消息：此后的新 SYN 不再可能只是协商期重试。
        accessory.sendControl(Iap2Csm.encode(0x5003), tick())
        phone.feed(accessory.takeOutput(), tick())
        phone.takeOutput()
        pollControls(phone)

        // 旧代际的一条未确认控制帧。
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5001), tick()))
        val oldFrame = parseFrames(phone.takeOutput()).single()
        assertEquals(0x40, oldFrame.control)

        phone.feed(rawSynFrame(peerSequence = 161, maxOutgoing = 8, maxLength = 4096), tick())

        assertFalse("新 SYN 不能拆链", phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        val echo = parseFrames(phone.takeOutput()).single { it.control == 0xC0 }
        assertEquals("回显必须确认对端新 SYN 序号", 161, echo.ack)
        assertEquals("回显必须分配新的发送序号", (oldFrame.sequence + 1) and 0xFF, echo.sequence)
        assertEquals(4096, phone.peerSynchronization?.maxLength)
        assertEquals(0, phone.peerRestarts)
        assertTrue(restarts.isEmpty())

        phone.feed(ackFrame(ack = echo.sequence), tick() + 10)

        assertEquals(1, phone.peerRestarts)
        assertEquals(listOf(1), restarts)
        // 旧代际未确认帧不能在新代际重传，链路保持健康。
        assertTrue(phone.takeOutput().isEmpty())
        phone.advanceTime(tick() + 60_000)
        assertFalse(phone.isDead)
        assertTrue(phone.takeOutput().isEmpty())
    }

    /** 启用重协商后，NORMAL 态重放同一条已采纳 SYN 仍走幂等回显，不能被误判为链路重启。 */
    @Test
    fun sameAdoptedSynReplayWithRenegotiationEnabledDoesNotCountRestart() {
        val handshake = normalHandshake()
        val phone = handshake.phone
        phone.renegotiateOnPeerMarker = true
        phone.rebuildOnNewSyn = true
        val restarts = ArrayList<Int>()
        phone.onPeerLinkRestart = { restarts += it }

        // 让链路先有真实流量，排除「协商期重试」分支的干扰。
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5001), tick()))
        handshake.accessory.feed(phone.takeOutput(), tick())
        phone.takeOutput()

        phone.feed(handshake.accessorySyn, tick())

        assertFalse(phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertArrayEquals("同一 SYN 重放应原样重放旧回显", handshake.firstEcho, phone.takeOutput())
        assertEquals(0, phone.peerRestarts)
        assertTrue(restarts.isEmpty())
    }

    /** 默认关闭：NORMAL 态 marker 仍被静默丢弃，不产生任何回复。 */
    @Test
    fun peerMarkerInNormalIsIgnoredByDefault() {
        val handshake = normalHandshake()
        val phone = handshake.phone
        phone.takeOutput()

        phone.feed(Iap2LinkEngine.MARKER, tick())
        phone.feed(Iap2LinkEngine.MARKER, tick() + 1_000)

        assertTrue("未启用重协商时 NORMAL 态 marker 不得产生输出", phone.takeOutput().isEmpty())
        assertEquals(0, phone.peerRestarts)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    /**
     * BMW 式重试：对端每次重发 SYN 都换新序号（会话表不变）。若这条重试与我方 SYN|ACK
     * 交叉、而双方此后都还没发过数据，链路上只发生过协商——必须按新序号回显，不能拆链。
     */
    @Test
    fun crossedSynRetryWithSameTableBeforeAnyDataIsReEchoed() {
        val phone = Iap2LinkEngine()
        phone.rebuildOnNewSyn = true
        phone.start(0)
        phone.takeOutput()
        phone.feed(synFrame(peerSequence = 161), tick())
        phone.takeOutput()
        phone.feed(ackFrame(), tick())
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        val adopted = phone.peerSynchronization

        phone.feed(synFrame(peerSequence = 191), tick())

        assertFalse("协商期交叉的同表重试不能拆链", phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertEquals("同一张会话表，不应被替换", adopted, phone.peerSynchronization)
        val echo = parseFrames(phone.takeOutput()).single { it.control == 0xC0 }
        assertEquals("回显必须确认最新的对端 SYN 序号", 191, echo.ack)
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5001), tick()))
    }

    /**
     * 协商期间可收到多条不同会话表的 SYN；lastEchoPeerSequence 指向最新一条，
     * 因此 NORMAL 的幂等判断也必须比较最新回显载荷，而不是首次 adoptedSynchronization。
     */
    @Test
    fun normalLinkRecognizesTheLatestNegotiationSynPayload() {
        val phone = Iap2LinkEngine()
        phone.rebuildOnNewSyn = true
        phone.start(0)
        phone.takeOutput()
        phone.feed(synFrame(peerSequence = 161), tick())
        phone.takeOutput()

        phone.feed(synFrameWithMaxOutgoing(peerSequence = 191, maxOutgoing = 8), tick())
        val latestEcho = phone.takeOutput()
        phone.feed(ackFrame(), tick())
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        phone.feed(synFrameWithMaxOutgoing(peerSequence = 191, maxOutgoing = 8), tick())

        assertFalse("最新 SYN 的重传不能被误判为链路重启", phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertArrayEquals(latestEcho, phone.takeOutput())
    }

    /** 裸 ACK 不能与已发出的 SYN|ACK 撞序号（BMW 会把同序号帧当重复丢弃）。 */
    @Test
    fun ackSequenceNeverDuplicatesTheSynAck() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        val emitted = ArrayList<Int>()
        listOf(161, 191, 40).forEachIndexed { index, peerSeq ->
            phone.feed(synFrame(peerSequence = peerSeq), (index + 1).toLong())
            emitted += parseFrames(phone.takeOutput()).map { it.sequence }
        }
        assertEquals("序号必须严格递增且无重复", emitted.size, emitted.distinct().size)
        assertEquals(emitted.sorted(), emitted)
    }

    /**
     * 对端 SYN 声明短重传超时（如有线 USB 车机常见的 500 ms × 3 = 1.5 s）时，
     * 可靠流（RFCOMM / TCP 虚拟链路）仍保持本端 4_000 ms × 4 预算：否则 MFi 慢应答（3–6 s）
     * 或与 RTSP 控制通道共锁的慢音频 SETUP（2.7–3.2 s）会在重传耗尽时误杀健康链路。
     */
    @Test
    fun shortPeerSynRetransmissionTimeoutKeepsConfiguredStreamBudget() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()
        phone.feed(
            synFrameWithParams(
                peerSequence = 50,
                retransmissionTimeoutMillis = 500L,
                maxRetransmissions = 3,
            ),
            10,
        )
        phone.takeOutput()
        phone.feed(ackFrame(), 20)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertEquals(500, phone.peerSynchronization?.retransmissionTimeoutMillis)
        assertEquals(3, phone.peerSynchronization?.maxRetransmissions)

        assertTrue(phone.sendControl(Iap2Csm.encode(0xAA02), 100))
        val initialTx = parseFrames(phone.takeOutput()).single()

        for (elapsed in listOf(600L, 1_200L, 2_000L, 3_500L)) {
            phone.advanceTime(elapsed)
            assertTrue("未满 4_000 ms 本端预算前不得重传（t=$elapsed）", phone.takeOutput().isEmpty())
            assertFalse("慢应答窗口内链路不得自杀（t=$elapsed）", phone.isDead)
        }

        phone.advanceTime(4_100L)
        val retransmitTx = parseFrames(phone.takeOutput()).single()
        assertEquals("到 4_000 ms 本端预算后原序号重传", initialTx.sequence, retransmitTx.sequence)
        assertFalse(phone.isDead)
    }

    /** 发后不管（0x4E0E / 0x4300 / 0xEA01）在对端不回 ACK 时永不重传、永不因超时杀链。 */
    @Test
    fun fireAndForgetControlPacketNeverRetransmitsOrKillsLink() {
        val phone = normalHandshake().phone
        assertTrue(phone.sendControl(Iap2Csm.encode(0x4E0E), 100, awaitAck = false))
        assertEquals(1, parseFrames(phone.takeOutput()).size)

        for (step in 1..6) {
            phone.advanceTime(100L + step * 5_000L)
            assertTrue(phone.takeOutput().isEmpty())
            assertFalse(phone.isDead)
        }
    }

    /** AirPlay type=130 隧道对端声明 maxRetransmissions=0 时，出站帧不挂重传计时器。 */
    @Test
    fun zeroMaxRetransmissionsFromPeerDisablesRetransmitTracking() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()
        phone.feed(synFrameWithParams(peerSequence = 60, maxRetransmissions = 0), 10)
        phone.takeOutput()
        phone.feed(ackFrame(), 20)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        assertTrue(phone.sendControl(Iap2Csm.encode(0x1D00), 100))
        assertEquals(1, parseFrames(phone.takeOutput()).size)

        for (step in 1..6) {
            phone.advanceTime(100L + step * 5_000L)
            assertTrue(phone.takeOutput().isEmpty())
            assertFalse(phone.isDead)
        }
    }

    // ---- 工具 ----

    private class ParsedFrame(
        val control: Int,
        val sequence: Int,
        val ack: Int,
        val frameLength: Int,
    )

    @Test
    fun fileTransferSessionRoutesOutboundAndInboundDatagramsOnAdoptedSessionId() {
        val h = normalHandshake()
        assertEquals(Iap2LinkEngine.SESSION_FILE_TRANSFER, h.phone.fileTransferSessionId())
        assertEquals(Iap2LinkEngine.SESSION_FILE_TRANSFER, h.accessory.fileTransferSessionId())

        val receivedByPhone = ArrayList<ByteArray>()
        val receivedByAccessory = ArrayList<ByteArray>()
        h.phone.onFileTransferData = { receivedByPhone += it }
        h.accessory.onFileTransferData = { receivedByAccessory += it }

        val setupDatagram = byteArrayOf(0x80.toByte(), FileTransferSender.CMD_SETUP.toByte(), 0, 0, 0, 0, 0, 0, 0, 10, 0, 2)
        assertTrue(h.phone.sendFileTransfer(setupDatagram, tick()))
        exchange(h.phone, h.accessory)

        assertEquals(1, receivedByAccessory.size)
        assertArrayEquals(setupDatagram, receivedByAccessory.single())

        val startDatagram = byteArrayOf(0x80.toByte(), FileTransferSender.CMD_START.toByte())
        assertTrue(h.accessory.sendFileTransfer(startDatagram, tick()))
        exchange(h.accessory, h.phone)

        assertEquals(1, receivedByPhone.size)
        assertArrayEquals(startDatagram, receivedByPhone.single())
    }

    /** 解析一段输出里的所有 FF5A 帧（跳过前置 marker）。 */
    private fun ParsedFrame.messageId(bytes: ByteArray): Int {
        var frameOffset = 0
        while (frameOffset + 9 <= bytes.size) {
            if ((bytes[frameOffset].toInt() and 0xFF) == 0xFF &&
                (bytes[frameOffset + 1].toInt() and 0xFF) == 0x5A &&
                (bytes[frameOffset + 5].toInt() and 0xFF) == sequence
            ) {
                val payloadOffset = frameOffset + Iap2LinkEngine.HEADER_BYTES
                return ((bytes[payloadOffset + 4].toInt() and 0xFF) shl 8) or
                    (bytes[payloadOffset + 5].toInt() and 0xFF)
            }
            frameOffset++
        }
        error("未找到 sequence=$sequence 的 FF5A 帧")
    }

    /**
     * 停等链路的发后不管占槽原语：一个不重传的 ACK 槽可把后继可靠帧挡到 ACK 或
     * 500ms 宽限之后。当前生产会话已不再抢发 0x4E0E（issue #281），这里只锁定链路原语。
     */
    @Test
    fun stopAndWaitSlotHoldsFireAndForgetUntilAckThenReleasesWithoutRetransmit() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        phone.feed(synFrameWithMaxOutgoing(peerSequence = 20, maxOutgoing = 1), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        assertTrue(phone.sendControl(Iap2Csm.encode(0x4E0E), 10, awaitAck = false, holdStopAndWaitSlot = true))
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5702), 10))
        val heldBytes = phone.takeOutput()
        val held = parseFrames(heldBytes)
        assertEquals(1, held.size)
        assertEquals(0x4E0E, held.single().messageId(bytes = heldBytes))
        val heldSequence = held.single().sequence

        phone.feed(ackFrame(ack = heldSequence), 400)
        val releasedBytes = phone.takeOutput()
        val released = parseFrames(releasedBytes)
        assertEquals(1, released.size)
        assertEquals(0x5702, released.single().messageId(bytes = releasedBytes))
        assertEquals((heldSequence + 1) and 0xFF, released.single().sequence)
    }

    /** 停等槽固定为 500ms 宽限：即使 peer=0，也不重传且首个 deadline 放行。 */
    @Test
    fun stopAndWaitSlotReleasesOnFirstDeadlineForZeroRetransmissionPeer() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        phone.feed(synFrameWithMaxOutgoing(peerSequence = 30, maxOutgoing = 1, maxRetransmissions = 0), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        assertTrue(phone.sendControl(Iap2Csm.encode(0x4E0E), 10, awaitAck = false, holdStopAndWaitSlot = true))
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5702), 10))
        val heldBytes = phone.takeOutput()
        val held = parseFrames(heldBytes)
        assertEquals(0x4E0E, held.single().messageId(bytes = heldBytes))

        phone.advanceTime(540)
        val releasedBytes = phone.takeOutput()
        val released = parseFrames(releasedBytes)
        assertEquals(0x5702, released.single().messageId(bytes = releasedBytes))
        assertEquals("首个 deadline 只释放槽位，不得重传 0x4E0E", 1, released.size)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    /** Fire-and-forget hold 的宽限不受 peer 大重传数影响；500ms 后只放行 backlog。 */
    @Test
    fun stopAndWaitHoldIgnoresLargePeerRetryCountAndReleasesAtFirstDeadline() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        phone.feed(synFrameWithMaxOutgoing(peerSequence = 60, maxOutgoing = 1, maxRetransmissions = 255), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        assertTrue(phone.sendControl(Iap2Csm.encode(0x4E0E), 10, awaitAck = false, holdStopAndWaitSlot = true))
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5702), 10))
        val heldBytes = phone.takeOutput()
        val held = parseFrames(heldBytes).single()
        assertEquals(0x4E0E, held.messageId(bytes = heldBytes))

        phone.advanceTime(540)
        val releasedBytes = phone.takeOutput()
        val released = parseFrames(releasedBytes).single()
        assertEquals(0x5702, released.messageId(bytes = releasedBytes))
        assertEquals((held.sequence + 1) and 0xFF, released.sequence)
        assertFalse(phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    @Test
    fun acknowledgementWindowTracksEffectiveSendWindow() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        // 对端声明 maxOutgoing=4，我方回显 0x7F 并突发 16 个包（超过 4 + ACK_SLACK=14）
        phone.feed(synFrameWithMaxOutgoing(peerSequence = 10, maxOutgoing = 4), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        repeat(16) { index ->
            assertTrue(phone.sendControl(Iap2Csm.encode(0x5000 + index), 10))
        }
        val sent = parseFrames(phone.takeOutput())
        assertEquals(16, sent.size)

        // 仅确认第 1 个包：第 2..16 个包仍在有效发送窗口内，不得被误删
        phone.feed(ackFrame(ack = sent.first().sequence), 20)
        // 触发一次重传，应重传第 2 个包（而不是把后排包清空）
        phone.advanceTime(4_010)
        val retransmitted = parseFrames(phone.takeOutput())
        assertTrue(retransmitted.any { it.sequence == sent[1].sequence })
    }

    /** 普通可靠包每次到期只重传一次，下一次重传必须等到新的 4 秒 deadline。 */
    @Test
    fun normalRetryWaitsAnotherTimeoutInsteadOfImmediatePacerTick() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        phone.feed(synFrameWithMaxOutgoing(peerSequence = 50, maxOutgoing = 1), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        assertTrue(phone.sendControl(Iap2Csm.encode(0x5001), 10))
        val original = parseFrames(phone.takeOutput()).single()

        phone.advanceTime(4_010)
        val firstRetry = parseFrames(phone.takeOutput())
        assertEquals(1, firstRetry.size)
        assertEquals(original.sequence, firstRetry.single().sequence)
        assertEquals(original.control, firstRetry.single().control)

        phone.advanceTime(4_040)
        assertEquals("紧邻 pacer tick 不得连续重传", 0, parseFrames(phone.takeOutput()).size)

        phone.advanceTime(8_011)
        val secondRetry = parseFrames(phone.takeOutput())
        assertEquals(1, secondRetry.size)
        assertEquals(original.sequence, secondRetry.single().sequence)
        assertFalse(phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    /** 停等对端声明无重传时，普通 ACK 包也要保留槽位，直到首次到期或 ACK。 */
    @Test
    fun stopAndWaitTracksNormalPacketForZeroRetransmissionPeerUntilAckOrDeadline() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        phone.feed(synFrameWithMaxOutgoing(peerSequence = 40, maxOutgoing = 1, maxRetransmissions = 0), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        val ids = List(5) { 20029 + it }
        repeat(5) { index -> assertTrue(phone.sendControl(Iap2Csm.encode(ids[index]), 10)) }

        val firstBytes = phone.takeOutput()
        val first = parseFrames(firstBytes).single()
        assertEquals(1, parseFrames(firstBytes).size)
        assertEquals(ids[0], first.messageId(bytes = firstBytes))

        phone.feed(ackFrame(ack = first.sequence), 20)
        val secondBytes = phone.takeOutput()
        val second = parseFrames(secondBytes).single()
        assertEquals(ids[1], second.messageId(bytes = secondBytes))
        assertEquals((first.sequence + 1) and 0xFF, second.sequence)

        phone.feed(ackFrame(ack = second.sequence), 30)
        val thirdBytes = phone.takeOutput()
        val third = parseFrames(thirdBytes).single()
        assertEquals(ids[2], third.messageId(bytes = thirdBytes))
        assertEquals((first.sequence + 2) and 0xFF, third.sequence)

        phone.advanceTime(4_040)
        val expiredBytes = phone.takeOutput()
        val expired = parseFrames(expiredBytes).single()
        assertEquals(ids[3], expired.messageId(bytes = expiredBytes))
        assertEquals((third.sequence + 1) and 0xFF, expired.sequence)
        assertTrue("旧帧不得重传", expired.sequence != third.sequence)
        assertFalse(phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    /**
     * 累计 ACK 用模 256 半区间比较；ACK 保留阈值不得超过 127。
     * 127 包突发可推进序号半圈，陈旧 ACK 若被误判为前方包，会保留成永久重传。
     */
    @Test
    fun acknowledgementRetentionStaysInsideModuloHalfRangeForLargeBurst() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()

        phone.feed(synFrameWithMaxOutgoing(peerSequence = 10, maxOutgoing = 4), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        repeat(127) { index -> assertTrue(phone.sendControl(Iap2Csm.encode(0x5000 + index), 10)) }
        val sent = parseFrames(phone.takeOutput())
        assertEquals(127, sent.size)

        phone.feed(ackFrame(ack = sent[126].sequence), 20)
        assertEquals("ACK 以上的陈旧包都必须清除，不允许跨半区间回卷", 0, parseFrames(phone.takeOutput()).size)
    }

    /** 普通窗口（peer.maxOutgoing=4）+ maxRetransmissions=0：突发超过窗口且全程无 ACK，不得卡死或死亡。 */
    @Test
    fun zeroMaxRetransmissionsNormalWindowFlushesBurstLargerThanWindowWithoutDead() {
        val responder = Iap2LinkEngine()
        responder.startBluetoothResponder()
        responder.feed(synFrameWithParams(peerSequence = 10, maxOutgoing = 4, maxRetransmissions = 0), 1)
        val synAck = parseFrames(responder.takeOutput()).single()
        responder.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, responder.state)

        repeat(10) { index -> assertTrue(responder.sendControl(Iap2Csm.encode(0x5000 + index), 10)) }
        assertEquals(10, parseFrames(responder.takeOutput()).size)

        for (step in 1..6) {
            responder.advanceTime(10L + step * 5_000L)
            assertTrue("零重传不得重发", responder.takeOutput().isEmpty())
            assertFalse(responder.isDead)
        }

        // Initiator 路径（本地 maxOutgoing=4）：10 包 > 窗口 4，且无追踪直接推进 lastSentAcknowledged
        val initiator = Iap2LinkEngine(maxOutgoing = 4)
        initiator.start(0)
        val phoneSyn = parseFrames(initiator.takeOutput()).single()
        val peerSynAck =
            synFrameWithParams(peerSequence = 20, maxOutgoing = 4, maxRetransmissions = 0)
                .drop(Iap2LinkEngine.MARKER.size)
                .toByteArray()
        peerSynAck[4] = 0xC0.toByte()
        peerSynAck[6] = phoneSyn.sequence.toByte()
        var sum = 0
        for (i in 0 until 8) sum += peerSynAck[i].toInt() and 0xFF
        peerSynAck[8] = (-sum and 0xFF).toByte()
        initiator.feed(peerSynAck, 5)
        assertEquals(Iap2LinkEngine.State.NORMAL, initiator.state)
        // 排空协商完成时立即发出的最终 ACK
        assertEquals(1, parseFrames(initiator.takeOutput()).size)

        repeat(10) { index -> assertTrue(initiator.sendControl(Iap2Csm.encode(0x5100 + index), 10)) }
        assertEquals(10, parseFrames(initiator.takeOutput()).size)
        initiator.advanceTime(30_000L)
        assertTrue(initiator.takeOutput().isEmpty())
        assertFalse(initiator.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, initiator.state)
    }

    /** 普通窗口 + maxRetransmissions=0 + 0x4E0E 借槽：后继 0x5702 立即放行，500ms 到期释槽不重传、不杀链。 */
    @Test
    fun zeroMaxRetransmissionsNormalWindowReleasesStopAndWaitHoldWithoutRetransmit() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()
        phone.feed(synFrameWithParams(peerSequence = 30, maxOutgoing = 4, maxRetransmissions = 0), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        assertTrue(phone.sendControl(Iap2Csm.encode(0x4E0E), 10, awaitAck = false, holdStopAndWaitSlot = true))
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5702), 10))
        val burst = parseFrames(phone.takeOutput())
        assertEquals(2, burst.size)

        phone.advanceTime(520L)
        assertTrue("到期仅清理槽位，不得重传 0x4E0E", phone.takeOutput().isEmpty())
        phone.advanceTime(10_000L)
        assertTrue(phone.takeOutput().isEmpty())
        assertFalse(phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
    }

    /** 停等 + 零重传：第 1 包超时释槽并放出第 2 包后，迟到的第 1 包 ACK 不得误放行第 3 包。 */
    @Test
    fun stopAndWaitZeroRetryIgnoresLateAckAfterTimeoutAdvancedBacklog() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()
        phone.feed(synFrameWithParams(peerSequence = 40, maxOutgoing = 1, maxRetransmissions = 0), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)

        assertTrue(phone.sendControl(Iap2Csm.encode(0x5001), 10))
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5002), 10))
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5003), 10))

        val first = parseFrames(phone.takeOutput()).single()
        phone.advanceTime(4_040L)
        val second = parseFrames(phone.takeOutput()).single()
        assertEquals((first.sequence + 1) and 0xFF, second.sequence)

        // 迟到的第 1 包 ACK 到达：第 2 包仍在途，不得提前放行第 3 包
        phone.feed(ackFrame(ack = first.sequence), 4_060L)
        assertTrue("第 2 包尚未被 ACK，第 3 包必须继续等待", phone.takeOutput().isEmpty())

        phone.feed(ackFrame(ack = second.sequence), 4_080L)
        val third = parseFrames(phone.takeOutput()).single()
        assertEquals((second.sequence + 1) and 0xFF, third.sequence)
        assertFalse(phone.isDead)
    }

    @Test
    fun badPayloadChecksumAtEndOfBufferDoesNotCorruptReceiveBuffer() {
        val phone = normalHandshake().phone
        val bad =
            rawFrame(
                control = 0x40,
                sequence = 100,
                ack = 0,
                sessionId = 10,
                payload = byteArrayOf(1, 2, 3),
                corruptPayloadChecksum = true,
            )
        phone.feed(bad, tick())
        assertTrue(pollControls(phone).isEmpty())

        val validPayload = Iap2Csm.encode(0x5001)
        val valid = rawFrame(control = 0x40, sequence = 101, ack = 0, sessionId = 10, payload = validPayload)
        phone.feed(valid, tick())
        assertArrayEquals(validPayload, pollControls(phone).single())
    }

    @Test
    fun badPayloadChecksumResynchronizesOnEmbeddedValidFrame() {
        val phone = normalHandshake().phone
        val innerPayload = Iap2Csm.encode(0x5002)
        val innerValid = rawFrame(control = 0x40, sequence = 101, ack = 0, sessionId = 10, payload = innerPayload)
        val outerPayload = ByteArray(1 + innerValid.size) { 0x11 }.also { innerValid.copyInto(it, 1) }
        val outerBad =
            rawFrame(
                control = 0x40,
                sequence = 100,
                ack = 0,
                sessionId = 10,
                payload = outerPayload,
                corruptPayloadChecksum = true,
            )
        phone.feed(outerBad, tick())
        assertArrayEquals(innerPayload, pollControls(phone).single())
    }

    @Test
    fun drainSendWindowKeepsEarliestRetransmitDeadlineWhenSecondPacketSentLater() {
        val phone = Iap2LinkEngine()
        phone.start(1_000)
        phone.takeOutput()
        phone.feed(synFrameWithMaxOutgoing(peerSequence = 10, maxOutgoing = 4), 1_001)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 1_002)

        assertTrue(phone.sendControl(Iap2Csm.encode(0x5001), 1_100))
        val firstSeq = parseFrames(phone.takeOutput()).single().sequence
        assertEquals(5_100L, phone.nextDeadlineMillis())

        assertTrue(phone.sendControl(Iap2Csm.encode(0x5002), 2_500))
        parseFrames(phone.takeOutput()).single()
        assertEquals("second send must not delay first packet retransmit deadline", 5_100L, phone.nextDeadlineMillis())

        phone.advanceTime(5_100)
        val retried = parseFrames(phone.takeOutput()).single()
        assertEquals(firstSeq, retried.sequence)
    }

    @Test
    fun handleDataRejectsStaleSequenceBeyondModuloHalfRangeEvenWithLargePeerWindow() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()
        phone.feed(rawSynFrame(peerSequence = 10, maxOutgoing = 250, maxLength = 0xFFFF), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)

        val valid = Iap2Csm.encode(0x5001)
        phone.feed(rawFrame(control = 0x40, sequence = 11, ack = synAck.sequence, sessionId = 10, payload = valid), 3)
        assertArrayEquals(valid, pollControls(phone).single())
        phone.takeOutput()

        // sequence=10 is behind lastReceivedInOrder=11 (distance=255 > ACK_RETENTION_LIMIT=127) -> must be rejected as stale
        phone.feed(rawFrame(control = 0x40, sequence = 10, ack = synAck.sequence, sessionId = 10, payload = Iap2Csm.encode(0x5002)), 4)
        assertTrue(pollControls(phone).isEmpty())
        assertEquals(11, parseFrames(phone.takeOutput()).single().ack)
    }

    @Test
    fun staleAndBogusFutureAcksAreIgnoredWithoutBreakingRetransmitOrWindow() {
        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()
        phone.feed(synFrameWithMaxOutgoing(peerSequence = 10, maxOutgoing = 4), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)

        assertTrue(phone.sendControl(Iap2Csm.encode(0x5001), 10))
        val p1 = parseFrames(phone.takeOutput()).single()
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5002), 20))
        val p2 = parseFrames(phone.takeOutput()).single()

        // Ack p1 first
        phone.feed(ackFrame(ack = p1.sequence), 30)
        // Regressive ACK (synAck.sequence) and bogus future ACK (p2.sequence + 5) must be ignored
        phone.feed(ackFrame(ack = synAck.sequence), 35)
        phone.feed(ackFrame(ack = (p2.sequence + 5) and 0xFF), 40)

        // p2 must still retransmit on its deadline (4_020), not be dropped or block subsequent frames
        assertEquals(4_020L, phone.nextDeadlineMillis())
        phone.advanceTime(4_020)
        assertEquals(p2.sequence, parseFrames(phone.takeOutput()).single().sequence)

        // Real ACK for p2 clears it cleanly
        phone.feed(ackFrame(ack = p2.sequence), 4_030)
        assertEquals(null, phone.nextDeadlineMillis())
    }

    @Test
    fun sequenceWraparoundAcross255AcknowledgesPacketsAndFlushesBacklog() {
        val phone = Iap2LinkEngine(maxOutgoing = 2)
        phone.start(0)
        phone.takeOutput()
        phone.feed(synFrameWithMaxOutgoing(peerSequence = 10, maxOutgoing = 2), 1)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 2)

        // Advance sentSequence from 100 past 255 -> 0 -> 2 while acknowledging each
        repeat(158) { idx ->
            assertTrue(phone.sendControl(Iap2Csm.encode(0x5000 + idx), 10 + idx.toLong()))
            val tx = parseFrames(phone.takeOutput()).single()
            phone.feed(ackFrame(ack = tx.sequence), 1000 + idx.toLong())
        }
        assertTrue(phone.sendControl(Iap2Csm.encode(0x6001), 2000))
        val wrappedTx = parseFrames(phone.takeOutput()).single()
        assertTrue("expected sequence to wrap past 255 into low range, was ${wrappedTx.sequence}", wrappedTx.sequence < 20)
        phone.feed(ackFrame(ack = wrappedTx.sequence), 2001)
        assertEquals(null, phone.nextDeadlineMillis())
    }

    @Test
    fun echoFirstBoundsInFlightPacketsBeforeFirstAck() {
        val phone = Iap2LinkEngine(maxOutgoing = 2)
        phone.echoFirst = true
        phone.startBluetoothResponder()
        phone.feed(synFrameWithMaxOutgoing(peerSequence = 10, maxOutgoing = 4), 1)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        phone.takeOutput()

        repeat(130) { idx ->
            assertTrue(phone.sendControl(Iap2Csm.encode(0x5000 + idx), 10))
        }
        val firstWave = parseFrames(phone.takeOutput())
        assertEquals("must bound unacked packets even when lastSentAcknowledged is null", 127, firstWave.size)

        // ACK the last frame of the first wave -> backlog flushes remaining 3
        phone.feed(ackFrame(ack = firstWave.last().sequence), 20)
        assertEquals(3, parseFrames(phone.takeOutput()).size)
    }

    @Test
    fun zeroMaxOutgoingClampsAndQueuedOversizedPacketDiesAfterNegotiatedMaxLength() {
        val clamped = Iap2LinkEngine(maxOutgoing = 0)
        clamped.start(0)
        val synPayload = parsePayloadBytes(clamped.takeOutput().drop(Iap2LinkEngine.MARKER.size).toByteArray())
        val decoded = Iap2LinkEngine.SynchronizationPayload.decode(synPayload)!!
        assertEquals(1, decoded.maxOutgoing)

        val phone = Iap2LinkEngine()
        phone.start(0)
        phone.takeOutput()
        // Queue a 40-byte control packet while NEGOTIATING (before peer maxLength is known)
        assertTrue(phone.sendControl(ByteArray(40) { 0x42 }, 1))
        // Peer negotiates maxLength=20 -> only 10 bytes payload allowed -> drainSendWindow must die boundedly
        phone.feed(rawSynFrame(peerSequence = 10, maxOutgoing = 4, maxLength = 20), 2)
        val synAck = parseFrames(phone.takeOutput()).single()
        phone.feed(ackFrame(ack = synAck.sequence), 3)
        assertTrue("queued oversized control payload must terminate link once maxLength shrinks", phone.isDead)
    }

    private fun parsePayloadBytes(frameBytes: ByteArray): ByteArray {
        val length = ((frameBytes[2].toInt() and 0xFF) shl 8) or (frameBytes[3].toInt() and 0xFF)
        return frameBytes.copyOfRange(Iap2LinkEngine.HEADER_BYTES, length - 1)
    }

    private fun rawFrame(
        control: Int,
        sequence: Int,
        ack: Int,
        sessionId: Int,
        payload: ByteArray?,
        corruptPayloadChecksum: Boolean = false,
    ): ByteArray {
        val length = payload?.size?.plus(Iap2LinkEngine.HEADER_BYTES + 1) ?: Iap2LinkEngine.HEADER_BYTES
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
        for (index in 0 until Iap2LinkEngine.HEADER_BYTES - 1) sum += frame[index].toInt() and 0xFF
        frame[Iap2LinkEngine.HEADER_BYTES - 1] = (-sum and 0xFF).toByte()
        if (payload != null) {
            payload.copyInto(frame, Iap2LinkEngine.HEADER_BYTES)
            var payloadSum = 0
            payload.forEach { payloadSum += it.toInt() and 0xFF }
            val checksum = if (corruptPayloadChecksum) (-payloadSum + 1) and 0xFF else (-payloadSum) and 0xFF
            frame[frame.size - 1] = checksum.toByte()
        }
        return frame
    }

    private fun rawSynFrame(
        peerSequence: Int,
        maxOutgoing: Int,
        maxLength: Int,
    ): ByteArray {
        val payload =
            Iap2LinkEngine
                .SynchronizationPayload(
                    maxOutgoing = maxOutgoing,
                    maxLength = maxLength,
                    retransmissionTimeoutMillis = 4_000,
                    acknowledgementTimeoutMillis = 500,
                    maxRetransmissions = 4,
                    maxAcknowledgements = 3,
                    sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.SESSION_CONTROL, 0, 2)),
                ).encode()
        return rawFrame(control = 0x80, sequence = peerSequence, ack = 0, sessionId = 0, payload = payload)
    }

    private fun parseFrames(bytes: ByteArray): List<ParsedFrame> {
        val frames = ArrayList<ParsedFrame>()
        var offset = 0
        while (offset + 9 <= bytes.size) {
            if (bytes[offset] != 0xFF.toByte() || bytes[offset + 1] != 0x5A.toByte()) {
                offset++
                continue
            }
            val frame = parseFrame(bytes, offset)
            frames += frame
            offset += frame.frameLength
        }
        return frames
    }

    /** 解析一帧 FF5A（长度含 9 字节头 + 载荷 + 载荷校验和）。 */
    private fun parseFrame(
        bytes: ByteArray,
        offset: Int,
    ): ParsedFrame {
        require(bytes[offset] == 0xFF.toByte() && bytes[offset + 1] == 0x5A.toByte()) {
            "offset=$offset 不是 FF5A 帧头"
        }
        val length = ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)
        return ParsedFrame(
            control = bytes[offset + 4].toInt() and 0xFF,
            sequence = bytes[offset + 5].toInt() and 0xFF,
            ack = bytes[offset + 6].toInt() and 0xFF,
            frameLength = length,
        )
    }

    /**
     * 构造车机侧的 SYN 帧（含 marker）。
     *
     * 帧头是 **9 字节**：`FF5A | u16 长度 | u8 控制 | u8 seq | u8 ack | u8 会话 | u8 头校验和`，
     * 所以 seq 在帧内偏移 5、头校验和在偏移 8（不是 7——那一位是会话 ID）。
     */
    private fun synFrame(peerSequence: Int): ByteArray = synFrameWithMaxOutgoing(peerSequence, maxOutgoing = 4)

    private fun synFrameWithMaxOutgoing(
        peerSequence: Int,
        maxOutgoing: Int,
        maxRetransmissions: Int = 4,
    ): ByteArray =
        synFrameWithParams(
            peerSequence = peerSequence,
            maxOutgoing = maxOutgoing,
            maxRetransmissions = maxRetransmissions,
        )

    private fun synFrameWithParams(
        peerSequence: Int,
        maxOutgoing: Int = 4,
        retransmissionTimeoutMillis: Long = 4_000L,
        maxRetransmissions: Int = 4,
    ): ByteArray {
        val engine =
            Iap2LinkEngine(
                maxOutgoing = maxOutgoing,
                retransmissionTimeoutMillis = retransmissionTimeoutMillis,
                maxRetransmissions = maxRetransmissions,
            )
        engine.start(0)
        val raw = engine.takeOutput()
        val synOffset = 6 // 前置 marker 6 字节
        raw[synOffset + 5] = peerSequence.toByte()
        // 头校验和 = 前 8 字节之和的补码
        var sum = 0
        for (index in synOffset until synOffset + 8) sum += raw[index].toInt() and 0xFF
        raw[synOffset + 8] = (-sum and 0xFF).toByte()
        return raw
    }

    /** Bare ACK frame with no payload, enough to complete negotiation after a SYN echo. */
    private fun ackFrame(ack: Int = 0): ByteArray {
        val frame = ByteArray(Iap2LinkEngine.HEADER_BYTES)
        frame[0] = 0xFF.toByte()
        frame[1] = 0x5A
        frame[2] = 0
        frame[3] = Iap2LinkEngine.HEADER_BYTES.toByte()
        frame[4] = 0x40
        frame[5] = 0
        frame[6] = ack.toByte()
        frame[7] = 0
        var sum = 0
        for (index in 0 until Iap2LinkEngine.HEADER_BYTES - 1) sum += frame[index].toInt() and 0xFF
        frame[Iap2LinkEngine.HEADER_BYTES - 1] = (-sum and 0xFF).toByte()
        return frame
    }

    private fun exchange(
        a: Iap2LinkEngine,
        b: Iap2LinkEngine,
    ) {
        b.feed(a.takeOutput(), tick())
        a.feed(b.takeOutput(), tick())
    }

    private fun exchangeUntilNormal(
        a: Iap2LinkEngine,
        b: Iap2LinkEngine,
    ) {
        var guard = 0
        while ((a.state != Iap2LinkEngine.State.NORMAL || b.state != Iap2LinkEngine.State.NORMAL) &&
            guard++ < 10
        ) {
            exchange(a, b)
        }
    }

    private data class NormalHandshake(
        val phone: Iap2LinkEngine,
        val accessory: Iap2LinkEngine,
        val accessorySyn: ByteArray,
        val firstEcho: ByteArray,
    )

    private fun normalHandshake(): NormalHandshake {
        val phone = Iap2LinkEngine()
        val accessory = Iap2LinkEngine()
        phone.start(0)
        accessory.start(0)
        val phoneSyn = phone.takeOutput()
        val accessorySyn = accessory.takeOutput()
        accessory.feed(phoneSyn, tick())
        phone.feed(accessorySyn, tick())
        val firstEcho = phone.takeOutput()
        accessory.feed(firstEcho, tick())
        exchangeUntilNormal(phone, accessory)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertEquals(Iap2LinkEngine.State.NORMAL, accessory.state)
        return NormalHandshake(phone, accessory, accessorySyn, firstEcho)
    }

    private fun pollControls(engine: Iap2LinkEngine): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        while (true) {
            when (val event = engine.pollEvent() ?: return out) {
                is Iap2LinkEngine.Event.Control -> out += event.bytes
                is Iap2LinkEngine.Event.Dead -> error("engine died: ${event.reason}")
            }
        }
    }

    private var clock = 0L

    private fun tick(): Long = ++clock
}
