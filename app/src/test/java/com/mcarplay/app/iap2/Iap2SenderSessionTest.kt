package com.mcarplay.app.iap2

import com.mcarplay.app.compat.ReceiverFingerprint
import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.transport.Iap2LinkChannel
import com.mcarplay.app.transport.InMemoryStreamPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 发送端会话对 mock 配件端的端到端回环测试：
 * 内存双工流两端各跑一个链路通道，mock 按 DiPlay/xcertplay 的配件侧时序应答，
 * 验证 Phase 1 全序列（识别→MFi 跳过→HID→WiFi 配置→CarPlay 启动→通知）。
 */
class Iap2SenderSessionTest {
    @Test
    fun repeatedMfiLinkDropsTryEachAlternateThenReturnToTheSuccessfulLength() {
        val binding = "mfi-disconnect-test"
        val identity =
            checkNotNull(
                ReceiverFingerprint.handshake(
                    binding,
                    ReceiverProfile.Signals(
                        name = "MockCarPlay",
                        model = "MU-1",
                        manufacturer = "Mock Manufacturer",
                        firmwareVersion = "test-1.0",
                    ),
                ),
            )
        MfiLengthMemory.recordSuccess(null, identity, 32)

        assertMfiLinkDrop(binding, 32)
        assertEquals(MfiLengthMemory.Entry(succeeded = 32, successDrops = 1), MfiLengthMemory.load(null, identity))
        assertMfiLinkDrop(binding, 32)
        assertMfiLinkDrop(binding, 20)
        assertMfiLinkDrop(binding, 16)
        assertMfiLinkDrop(binding, 32)
    }

    private fun assertMfiLinkDrop(
        binding: String,
        length: Int,
    ) {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-mfi")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-mfi")
        val accessory = MockAccessory(accessoryChannel, closeAfterMfiChallenge = true)
        val worker = Thread(accessory::run, "mock-accessory-mfi").apply { isDaemon = true }
        worker.start()
        try {
            val failure =
                runCatching {
                    Iap2SenderSession(phoneChannel, log = {}, receiverBinding = binding).run(timeoutMillis = 5_000L)
                }.exceptionOrNull()
            worker.join(1_000)
            assertTrue(failure?.message.orEmpty().contains("${length}B MFi 挑战等待应答时断开"))
            assertEquals(listOf(length), accessory.mfiChallengeSizes)
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
        }
    }

    /**
     * issue #230：VW3161 / Volkswagen 在干净链路上必须直接从 20B 开始。32B 会让该车机
     * 连 iAP2 ACK 都停掉，同链路重试 20B/16B 也无法恢复。
     */
    @Test
    fun volkswagenIdMebColdStartSends20ByteMfiChallenge() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-vw-meb")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-vw-meb")
        val accessory =
            MockAccessory(
                accessoryChannel,
                reportedName = "VW BT 7094",
                reportedModel = "VW3161",
                reportedManufacturer = "Volkswagen",
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-vw-meb")
        accessoryThread.isDaemon = true
        accessoryThread.start()
        try {
            val endpoint =
                Iap2SenderSession(
                    phoneChannel,
                    log = { line -> println("PHONE-VW $line") },
                    receiverBinding = "vw-meb-mfi-20b-test",
                ).run(timeoutMillis = 10_000L)

            assertEquals("VW ID MEB 首轮不得发送 32B", listOf(20), accessory.mfiChallengeSizes)
            assertEquals("MockAP", endpoint.ssid)
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            accessoryThread.join(2_000)
        }
    }

    /** issue #247：Cadillac myCadillac / GM Cinemo 冷启动必须先发 20B，避免 32B 毒化整轮。 */
    @Test
    fun cadillacCinemoColdStartSends20ByteMfiChallenge() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-cadillac-mfi")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-cadillac-mfi")
        val accessory =
            MockAccessory(
                accessoryChannel,
                reportedName = "Cadillac myCadillac",
                reportedModel = "myCadillac",
                reportedManufacturer = "General Motors (Cinemo)",
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-cadillac-mfi")
        accessoryThread.isDaemon = true
        accessoryThread.start()
        try {
            val endpoint =
                Iap2SenderSession(
                    phoneChannel,
                    log = { line -> println("PHONE-CADILLAC-MFI $line") },
                    receiverBinding = "cadillac-mycadillac-mfi-20b-test",
                ).run(timeoutMillis = 10_000L)

            assertEquals("Cadillac Cinemo 首轮不得发送 32B", listOf(20), accessory.mfiChallengeSizes)
            assertEquals("MockAP", endpoint.ssid)
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            accessoryThread.join(2_000)
        }
    }

    @Test
    fun fullBringUpAgainstMockAccessory() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory = MockAccessory(accessoryChannel)

        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val milestones = mutableListOf<ConnectionMilestone>()
        val endpoint =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
                onMilestone = { synchronized(milestones) { milestones.add(it) } },
            ).run(timeoutMillis = 10_000L)

        assertEquals(
            listOf(ConnectionMilestone.BT_LINK, ConnectionMilestone.IAP2_IDENTIFIED, ConnectionMilestone.IAP2_AUTHENTICATED),
            synchronized(milestones) { milestones.toList() },
        )
        assertEquals("MockAP", endpoint.ssid)
        assertEquals(WifiCredentialSource.ACCESSORY, endpoint.wifiCredentialSource)
        assertEquals("secret-passphrase", endpoint.passphrase)
        assertEquals(36, endpoint.channel)
        assertEquals(2, endpoint.securityType)
        assertEquals(49152, endpoint.airPlayPort)
        assertEquals("mock-device-id", endpoint.deviceIdentifier)
        assertEquals(CarPlayDeviceIdentifierSource.IAP2, endpoint.deviceIdentifierSource)
        assertNotNull(endpoint.publicKey)
        assertEquals(listOf("192.168.49.1", "fd00::1"), endpoint.ipAddresses)
        assertEquals("MockCarPlay", endpoint.receiverSignals.name)
        assertEquals("MU-1", endpoint.receiverSignals.model)
        assertEquals("test-1.0", endpoint.receiverSignals.firmwareVersion)
        assertEquals("未知测试台仍应保持 32B 首试", listOf(32), accessory.mfiChallengeSizes)

        phoneChannel.close()
        accessoryChannel.close()
    }

    /**
     * Issue #247 / GM Cinemo：车机在 0x5702 后发新 SYN，要求同一 RFCOMM socket
     * 重跑识别与 MFi；第二次流程会先发 0xAA06 要求 auth serial。
     */
    @Test
    fun sameSocketRestartReplaysIdentificationAndMfiThenHandlesAuthSerial() {
        val pair = InMemoryStreamPair()
        val phoneChannel =
            Iap2LinkChannel(
                pair.sideA,
                name = "phone-in-session-restart",
                allowInSessionRestart = true,
            )
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-in-session-restart")
        val restartStarted = AtomicBoolean(false)
        val accessory =
            MockAccessory(
                accessoryChannel,
                restartAfterWifiRequest = true,
                sendAuthSerialAfterRestart = true,
                onRestart = {
                    restartStarted.set(true)
                    accessoryChannel.restartNegotiationForTest()
                },
                reportedName = "Cadillac myCadillac",
                reportedModel = "myCadillac",
                reportedManufacturer = "General Motors (Cinemo)",
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-same-socket-restart")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        try {
            val endpoint =
                Iap2SenderSession(
                    phoneChannel,
                    log = { line -> println("PHONE-RESTART $line") },
                ).run(timeoutMillis = 15_000L)

            assertTrue("车机必须触发同 socket 重启", restartStarted.get())
            assertEquals("两代都必须完成 Wi-Fi 请求", 2, accessory.wifiRequestCount)
            assertEquals("重启代必须先等待 0xAA06", 1, accessory.authSerialCount)
            assertEquals("两代都必须完成 MFi 挑战", 2, accessory.mfiChallengeSizes.size)
            assertEquals("MockAP", endpoint.ssid)
            assertTrue(phoneChannel.isAlive)
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            accessoryThread.join(2_000)
        }
    }

    @Test
    fun repeatedSameSocketRestartStopsAtTheConfiguredLimit() {
        val pair = InMemoryStreamPair()
        val phoneChannel =
            Iap2LinkChannel(
                pair.sideA,
                name = "phone-restart-limit",
                allowInSessionRestart = true,
            )
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-restart-limit")
        val accessory =
            MockAccessory(
                accessoryChannel,
                restartAfterWifiRequest = true,
                restartCount = 4,
                onRestart = accessoryChannel::restartNegotiationForTest,
            )
        val accessoryThread = Thread({ runCatching(accessory::run) }, "mock-accessory-restart-limit")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        try {
            val failure =
                assertThrows(IOException::class.java) {
                    Iap2SenderSession(phoneChannel, log = {}).run(timeoutMillis = 20_000L)
                }
            assertTrue(
                "失败文本必须指出上限，实际 ${failure.message}",
                failure.message.orEmpty().contains("第 4 次重启超过上限 3"),
            )
            assertEquals(4, accessory.wifiRequestCount)
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            accessoryThread.join(2_000)
        }
    }

    @Test
    fun keepAliveRestartReauthenticatesAndPublishesTheRenewedEndpoint() {
        val pair = InMemoryStreamPair()
        val phoneChannel =
            Iap2LinkChannel(
                pair.sideA,
                name = "phone-keepalive-restart",
                allowInSessionRestart = true,
            )
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-keepalive-restart")
        val generations = CountDownLatch(3)
        val firstEndpointUpdate = CountDownLatch(1)
        val secondEndpointUpdate = CountDownLatch(1)
        val endpointUpdateCount = AtomicInteger()
        val renewedEndpoints = java.util.Collections.synchronizedList(ArrayList<Iap2SenderSession.CarPlayEndpoint>())
        val accessory =
            MockAccessory(
                accessoryChannel,
                serveRestartsAfterHandoff = true,
                onGenerationComplete = { generations.countDown() },
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-keepalive-restart")
        accessoryThread.isDaemon = true
        accessoryThread.start()
        val session =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE-KEEPALIVE $line") },
                onEndpointUpdate = {
                    renewedEndpoints += it
                    if (endpointUpdateCount.incrementAndGet() == 1) {
                        firstEndpointUpdate.countDown()
                    } else {
                        secondEndpointUpdate.countDown()
                    }
                },
            )
        var pump: Thread? = null

        try {
            assertEquals("MockAP", session.run(timeoutMillis = 10_000L).ssid)
            pump = Thread({ session.pumpIncomingForever() }, "phone-keepalive-restart-pump")
            pump.isDaemon = true
            pump.start()
            accessoryChannel.restartNegotiationForTest()

            assertTrue("第一次恢复必须发布新端点", firstEndpointUpdate.await(10_000L, TimeUnit.MILLISECONDS))

            accessoryChannel.restartNegotiationForTest()

            assertTrue("第二代认证未完成", generations.await(10_000L, TimeUnit.MILLISECONDS))
            assertTrue("第二次恢复必须发布新端点", secondEndpointUpdate.await(10_000L, TimeUnit.MILLISECONDS))
            assertEquals(listOf("MockAP", "MockAP"), renewedEndpoints.map { it.ssid })
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            pump?.join(2_000L)
            accessoryThread.join(2_000L)
        }
    }

    /** 合成 CHERY 旧协议会话：高位信道字节与 iAP2 安全枚举原样传递，先通知入网，再交接端点。 */
    @Test
    fun cheryWifiCallbackPrecedesEndpointHandoffWithoutStartSession() {
        val wifi = Iap2SenderSession.WifiConfiguration("Synthetic-Car-AP", "synthetic-password", 149, 2)
        val milestones = mutableListOf<ConnectionMilestone>()
        val delivered = mutableListOf<Iap2SenderSession.WifiConfiguration>()
        val endpoint =
            cheryBringUp(wifi, providesStartSession = false, milestones = milestones) { credentials ->
                assertEquals(
                    listOf(ConnectionMilestone.BT_LINK, ConnectionMilestone.IAP2_IDENTIFIED, ConnectionMilestone.IAP2_AUTHENTICATED),
                    milestones,
                )
                delivered += credentials
            }

        assertEquals(listOf(wifi), delivered)
        assertEquals(wifi.ssid, endpoint.ssid)
        assertEquals(wifi.passphrase, endpoint.passphrase)
        assertEquals(149, endpoint.channel)
        assertEquals(2, endpoint.securityType)
        assertEquals("CHERY", endpoint.receiverSignals.manufacturer)
        assertEquals("Tiggo", endpoint.receiverSignals.model)
        assertEquals(0, endpoint.airPlayPort)
        assertTrue(endpoint.ipAddresses.isEmpty())
        assertFalse("iAP2 结束尚未经过 AirPlay 配对", milestones.contains(ConnectionMilestone.PAIR_VERIFY))
        assertFalse(milestones.contains(ConnectionMilestone.RECORD))
        assertFalse(milestones.contains(ConnectionMilestone.FIRST_VIDEO))
    }

    @Test
    fun completeCredentialsStillReachHandoffWhenBluetoothClosesBeforeStartSession() {
        val pair = InMemoryStreamPair()
        val phone = Iap2LinkChannel(pair.sideA, name = "phone-wifi-handoff")
        val peer = Iap2LinkChannel(pair.sideB, name = "car-wifi-handoff")
        val wifi = Iap2SenderSession.WifiConfiguration("Synthetic-Car-AP", "synthetic-password", 48, 2)
        val accessory = MockAccessory(peer, shape = MockAccessory.Shape.CHERY, wifiConfiguration = wifi)
        val worker =
            Thread({ runCatching(accessory::run) }, "accessory-wifi-handoff").apply {
                isDaemon = true
                start()
            }
        try {
            val endpoint =
                Iap2SenderSession(
                    phone,
                    log = {},
                    onWifiCredentials = {
                        assertEquals(wifi, it)
                        peer.close()
                        assertTrue(phone.awaitTerminated(2_000))
                    },
                ).run(timeoutMillis = 5_000)

            assertEquals(wifi, endpoint.accessoryWifiOrNull())
            assertEquals(0, endpoint.airPlayPort)
            assertFalse(phone.isAlive)
        } finally {
            phone.close()
            peer.close()
            worker.join(2_000)
        }
    }

    /** TCP 7000 是该车日志的观测值，发送端仍须保留 0x4301 声明的地址和动态端口。 */
    @Test
    fun cheryAdvertisedEndpointKeepsItsPortAndLegacyWifiParameters() {
        for (port in listOf(7000, 47001)) {
            val wifi = Iap2SenderSession.WifiConfiguration("Synthetic-Car-AP", "synthetic-password", 149, 2)
            val endpoint = cheryBringUp(wifi, airPlayPort = port)
            assertEquals(port, endpoint.airPlayPort)
            assertEquals(listOf("192.168.49.1", "fd00::1"), endpoint.ipAddresses)
            assertEquals(wifi.ssid, endpoint.ssid)
            assertEquals(149, endpoint.channel)
            assertEquals(2, endpoint.securityType)
            assertEquals("CHERY", endpoint.receiverSignals.manufacturer)
        }
    }

    private fun cheryBringUp(
        wifi: Iap2SenderSession.WifiConfiguration,
        providesStartSession: Boolean = true,
        airPlayPort: Int = 7000,
        milestones: MutableList<ConnectionMilestone> = mutableListOf(),
        onWifi: (Iap2SenderSession.WifiConfiguration) -> Unit = {},
    ): Iap2SenderSession.CarPlayEndpoint {
        val pair = InMemoryStreamPair()
        val phone = Iap2LinkChannel(pair.sideA, name = "chery-phone")
        val accessory = Iap2LinkChannel(pair.sideB, name = "synthetic-chery")
        val mock =
            MockAccessory(
                accessory,
                shape = MockAccessory.Shape.CHERY,
                wifiConfiguration = wifi,
                providesStartSession = providesStartSession,
                airPlayPort = airPlayPort,
            )
        val failure = AtomicReference<Throwable?>()
        val worker =
            Thread({ runCatching { mock.run() }.onFailure { failure.set(it) } }, "synthetic-chery-accessory").apply {
                isDaemon = true
                start()
            }
        try {
            val endpoint =
                Iap2SenderSession(
                    phone,
                    log = {},
                    bluetoothMac = "02:00:00:00:00:01",
                    onWifiCredentials = onWifi,
                    onMilestone = { milestones += it },
                ).run(timeoutMillis = 5_000)
            worker.join(2_000)
            assertFalse("合成车机会话未结束", worker.isAlive)
            failure.get()?.let { throw AssertionError("合成车机会话失败", it) }
            assertEquals("CHERY 首次 MFi 必须只发 32B 挑战", listOf(32), mock.mfiChallengeSizes)
            return endpoint
        } finally {
            phone.close()
            accessory.close()
            worker.join(2_000)
        }
    }

    /**
     * 奥迪 MMI 9310 形态：识别帧只声明发 0x5703/0xea03（不发 0x4301），Phase 1
     * 因此不等待；车机在保活期间（Phase 1 之后）才补发 0x4301。
     * 旧实现把这条消息当 keep-alive 只记长度，配对永远不会重启——本用例锁住
     * 「晚到 0x4301 必须解析成端点并回调」这一行为。
     */
    @Test
    fun lateStartSessionAfterPhaseOneTriggersEndpointUpdate() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory = MockAccessory(accessoryChannel, shape = MockAccessory.Shape.AUDI_9310, lateStartSession = true)

        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val updates = AtomicReference<Iap2SenderSession.CarPlayEndpoint?>()
        val updateLatch = CountDownLatch(1)
        val session =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
                onEndpointUpdate = {
                    updates.set(it)
                    updateLatch.countDown()
                },
            )

        val phaseOne = session.run(timeoutMillis = 10_000L)
        // 车机声明不发 0x4301：Phase 1 必须立即返回空端点，而不是白等 3s 窗口
        assertTrue(phaseOne.ipAddresses.isEmpty())

        val pump = Thread({ session.pumpIncomingForever() }, "phone-pump")
        pump.isDaemon = true
        pump.start()

        assertTrue("晚到 0x4301 未触发端点回调", updateLatch.await(5, TimeUnit.SECONDS))
        val late = updates.get()
        assertNotNull(late)
        assertEquals("MockAP", late!!.ssid)
        assertEquals(49152, late.airPlayPort)
        assertEquals(listOf("192.168.49.1", "fd00::1"), late.ipAddresses)
        assertEquals("mock-device-id", late.deviceIdentifier)
        assertEquals(CarPlayDeviceIdentifierSource.IAP2, late.deviceIdentifierSource)
        assertEquals(phaseOne.receiverSignals, late.receiverSignals)

        phoneChannel.close()
        accessoryChannel.close()
        pump.join(2_000)
    }

    @Test
    fun addressOnlyLateEndpointKeepsKnownSsidWithoutInventingCredentials() {
        for (ssidFromExchange in listOf(true, false)) {
            val pair = InMemoryStreamPair()
            val phone = Iap2LinkChannel(pair.sideA, name = "phone-known-ssid")
            val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-address-only")
            val accessory =
                MockAccessory(
                    accessoryChannel,
                    shape = MockAccessory.Shape.AUDI_9310,
                    lateStartSession = true,
                    completeWifiConfiguration = false,
                    provideWifiSsid = ssidFromExchange,
                    includeWirelessSsid = false,
                    completeWirelessAp = false,
                )
            val worker =
                Thread({ accessory.run() }, "mock-address-only").apply {
                    isDaemon = true
                    start()
                }
            val update = AtomicReference<Iap2SenderSession.CarPlayEndpoint?>()
            val received = CountDownLatch(1)
            val session =
                Iap2SenderSession(
                    phone,
                    log = {},
                    bluetoothMac = "02:00:00:00:00:01",
                    knownCarSsid = { "MockAP" },
                    onEndpointUpdate = {
                        update.set(it)
                        received.countDown()
                    },
                )
            var pump: Thread? = null
            try {
                val initial = session.run(timeoutMillis = 10_000L)
                assertEquals("MockAP", initial.ssid)
                assertEquals(WifiCredentialSource.KNOWN_SSID, initial.wifiCredentialSource)
                pump =
                    Thread({ session.pumpIncomingForever() }, "phone-pump-address-only").apply {
                        isDaemon = true
                        start()
                    }
                assertTrue("晚到地址/端口未被交付", received.await(5, TimeUnit.SECONDS))
                val late = update.get()!!
                assertEquals("MockAP", late.ssid)
                assertEquals(WifiCredentialSource.KNOWN_SSID, late.wifiCredentialSource)
                assertNull(late.accessoryWifiOrNull())
                assertEquals(49152, late.airPlayPort)
                assertEquals(listOf("192.168.49.1", "fd00::1"), late.ipAddresses)
            } finally {
                phone.close()
                accessoryChannel.close()
                pump?.join(2_000)
                worker.join(2_000)
            }
        }
    }

    /**
     * PR #19（凯迪拉克 CT5）：新协议车机声明会发 0x4301 但窗口内未到——
     * **不拆链**，返回空端点进入保活；保活泵把晚到的 0x4301 解析成完整端点
     * 经 onEndpointUpdate 回调（Audi MMI 9310 晚到 2 分 35 秒的同族形态）。
     */
    @Test
    fun newProtocolCarWithoutCredentialsKeepsLinkForLateStartSession() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory =
            MockAccessory(
                accessoryChannel,
                shape = MockAccessory.Shape.CT5_NEW_PROTOCOL,
                lateStartSession = true,
            )

        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val updates = AtomicReference<Iap2SenderSession.CarPlayEndpoint?>()
        val updateLatch = CountDownLatch(1)
        val session =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
                onEndpointUpdate = {
                    updates.set(it)
                    updateLatch.countDown()
                },
            )

        val endpoint = session.run(timeoutMillis = 10_000L)
        assertEquals("", endpoint.ssid)

        val pumpThread = Thread({ session.pumpIncomingForever() }, "phone-pump")
        pumpThread.isDaemon = true
        pumpThread.start()
        assertTrue("晚到 0x4301 未在 10s 内经 onEndpointUpdate 回调", updateLatch.await(10, TimeUnit.SECONDS))
        val late = updates.get()
        assertNotNull(late)
        assertEquals("MockAP", late!!.ssid)
        assertEquals("secret-passphrase", late.passphrase)
        assertEquals(49152, late.airPlayPort)

        phoneChannel.close()
        accessoryChannel.close()
    }

    /**
     * **奥迪 MMI 3315 真实形态必须发 0x5702**（2026-10-22 回归的钉子）。
     *
     * 它的可收清单只有 5 项且不含 0x5702，旧实现据此判「跳过旧协议」→ 整轮一次
     * 0x5702 都没发 → 车机 AirPlay 服务**始终没起来**（45 次连接全部 ECONNREFUSED，
     * `_airplay._tcp` 也没广播）。而同一台车在旧版本（无脑发 0x5702）下 122~368ms
     * 就回 0x5703，入网 30ms 后端口即可连通。
     *
     * 判据是 `ReceiverProfile.wifiGen`：稀疏清单 → UNKNOWN → 保守走旧协议。
     */
    @Test
    fun sparseDeclarationsStillSendWifiRequest() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory = MockAccessory(accessoryChannel, shape = MockAccessory.Shape.AUDI_3315)

        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val endpoint =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
            ).run(timeoutMillis = 10_000L)

        assertTrue("奥迪 3315 形态必须发 0x5702（跳过会让车机不开 AirPlay 服务）", accessory.sawWifiRequest)
        // 且必须采用 0x5703 给的凭据
        assertEquals("MockAP", endpoint.ssid)
        assertEquals("secret-passphrase", endpoint.passphrase)
        assertEquals(36, endpoint.channel)

        phoneChannel.close()
        accessoryChannel.close()
    }

    /**
     * **宝马 iD9 形态不能发 0x5702**（同一处改动的另一半钉子）。
     *
     * 它两份清单都完整（合计 ≥10 项）仍无 0x57xx → 画像判 NEW → 跳过 0x5702，
     * AP 信息完全由 0x4301 自带。若误发 0x5702 并傻等 0x5703，就是 8b64147
     * 当初要修的「每轮死等超时」老毛病。
     */
    @Test
    fun fullDeclarationsWithoutOldProtocolSkipWifiRequest() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory = MockAccessory(accessoryChannel, shape = MockAccessory.Shape.BMW_ID9)

        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val endpoint =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
            ).run(timeoutMillis = 10_000L)

        assertTrue("宝马 iD9 形态不应发 0x5702（AP 信息由 0x4301 自带）", !accessory.sawWifiRequest)
        // AP 信息来自 0x4301 的无线组
        assertEquals("MockAP", endpoint.ssid)
        assertEquals(49152, endpoint.airPlayPort)

        phoneChannel.close()
        accessoryChannel.close()
    }

    /**
     * 2026-11-19 奔驰 MBUX（MB_E-P-4 / 480.7.4）实车回归：
     *
     * 车机在 StartHID 等待窗口内先发 0x4301，之后 34 秒才重发。旧实现把窗口内的
     * 非 0x6800 帧直接丢掉，随后 8 秒窗口空等，误弹「车机尚未经蓝牙下发连接信息
     * （0x4301）」并回退到网关地址，丢掉了车机自带热点配置里的 IPv6 端点。
     *
     * 断言：早到的 0x4301 必须被暂存并在后续阶段解析成完整端点，且不应再走
     * 「8s 窗口内未到」的兜底。
     */
    @Test
    fun startSessionArrivingDuringHidWaitIsDeferredAndConsumed() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-early-start")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-early-start")
        val accessory =
            MockAccessory(
                accessoryChannel,
                shape = MockAccessory.Shape.BMW_ID9,
                startSessionDuringHidWait = true,
            )
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-early-start")
        accessoryThread.isDaemon = true
        accessoryThread.start()
        try {
            val startedAt = System.nanoTime()
            val endpoint =
                Iap2SenderSession(
                    phoneChannel,
                    log = { line ->
                        logs += line
                        println("PHONE $line")
                    },
                    bluetoothMac = "34:86:DA:86:BB:96",
                    deviceName = "test-device",
                ).run(timeoutMillis = 20_000L)
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L

            assertEquals("MockAP", endpoint.ssid)
            assertEquals("secret-passphrase", endpoint.passphrase)
            assertEquals(49152, endpoint.airPlayPort)
            assertEquals(listOf("192.168.49.1", "fd00::1"), endpoint.ipAddresses)
            assertTrue("早到 0x4301 不得触发 8s 空等（实际 ${elapsedMs}ms）", elapsedMs < 7_000L)
            assertFalse(
                "早到 0x4301 被丢弃了：$logs",
                logs.any { it.contains("0x4301 在 8s 窗口内未到") },
            )
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            accessoryThread.join(2_000)
        }
    }

    /**
     * **上汽 AH4EM（issue #69）**：清单只声明收 `0x4300`、发 `0x4301`，完全不参与
     * `0x57xx`、也没有任何 EA 消息。旧实现要等旧协议救援循环耗尽整轮预算
     * （真实车机约在识别后 60 秒拆链）才去发 `0x4300`，通道已死，`0x4300` 一次都
     * 没真正发出，日志却写成「链路在发送 0x4300 时关闭」。
     *
     * 断言三件事：
     *  1. `0x5702` 照发（清单不完整不能反证「不支持」，奥迪 3315 的教训）；
     *  2. `0x4300` 在 `0x5702` **之后**、且在远小于会话预算的时间内到达（时序）；
     *  3. 整轮只发一次 `0x4300`（幂等，避免未经证实的重复请求）。
     */
    @Test
    fun saicAvailabilityIsSentInsideTheCredentialWindowExactlyOnce() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-saic")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-saic")
        val accessory = MockAccessory(accessoryChannel, shape = MockAccessory.Shape.SAIC_AH4EM)
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-saic")
        accessoryThread.isDaemon = true
        accessoryThread.start()
        try {
            val endpoint =
                Iap2SenderSession(
                    phoneChannel,
                    log = { line -> println("PHONE $line") },
                    bluetoothMac = "34:86:DA:86:BB:96",
                    deviceName = "test-device",
                ).run(timeoutMillis = 30_000L)

            assertTrue("无论如何都要先发 0x5702（漏发 0x5702 的代价见奥迪 3315）", accessory.sawWifiRequest)
            assertEquals("整轮只发一次 0x4300", 1, accessory.carPlayAvailabilityCount)
            assertTrue(
                "0x4300 必须晚于 0x5702，实际顺序=${accessory.receivedOrder}",
                accessory.receivedOrder.indexOf(Iap2MessageIds.CARPLAY_AVAILABILITY) >
                    accessory.receivedOrder.indexOf(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION),
            )
            assertTrue(
                "0x4300 必须在凭据窗口内发出（实际 ${accessory.carPlayAvailabilityAfterMs}ms）",
                accessory.carPlayAvailabilityAfterMs in 0..5_000L,
            )
            // 0x4301 自带的 AP 信息必须被采用
            assertEquals("MockAP", endpoint.ssid)
            assertEquals("secret-passphrase", endpoint.passphrase)
            assertEquals(49152, endpoint.airPlayPort)
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            accessoryThread.join(2_000)
        }
    }

    /**
     * PR #71 审查 P2：凭据等待窗口缩短后，**晚到的 0x5703 不得被丢弃**。
     *
     * 场景：接收端清单与上汽 AH4EM 同形（稀疏、只声明 0x4300/0x4301），但实际也支持
     * 旧协议，只是 0x5703 比窗口慢。窗口结束后端点按 0x4301 交出；若保活期把
     * 0x5703 当普通 keep-alive 只记长度，唯一的热点凭据就丢了，这类接收端会从
     * 「能入网」退化成「永不入网」。
     */
    @Test
    fun lateWifiConfigurationAfterPhaseOneIsStillDelivered() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-late-5703")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-late-5703")
        val accessory =
            MockAccessory(
                accessoryChannel,
                shape = MockAccessory.Shape.SAIC_AH4EM,
                lateWifiConfigurationAfterMs = 300L,
                // 0x4301 的无线组只给 SSID、不给完整 AP 配置：本轮唯一的完整凭据只能
                // 来自晚到的 0x5703。旧实现在保活期把它丢掉 → 该接收端永不入网。
                completeWirelessAp = false,
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-late-5703")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val delivered = java.util.Collections.synchronizedList(ArrayList<Iap2SenderSession.WifiConfiguration>())
        val latch = CountDownLatch(1)
        val session =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
                onWifiCredentials = {
                    delivered += it
                    latch.countDown()
                },
            )
        var pump: Thread? = null
        try {
            // 首轮按新协议交出端点（0x5703 尚未到达）；保活泵必须在 run() 之后启动，
            // 否则它会抢走 Phase 1 的帧（同一通道只能有一个消费者）。
            val phaseOne = session.run(timeoutMillis = 20_000L)
            assertEquals("MockAP", phaseOne.ssid)
            assertNull("0x4301 未给完整 AP 配置时不得凭空生成凭据", phaseOne.accessoryWifiOrNull())
            pump =
                Thread({ session.pumpIncomingForever() }, "phone-pump-late-5703").apply {
                    isDaemon = true
                    start()
                }
            assertTrue("晚到 0x5703 必须在保活期交付", latch.await(5, TimeUnit.SECONDS))
            val wifi = delivered.first()
            assertEquals("MockAP", wifi.ssid)
            assertEquals("secret-passphrase", wifi.passphrase)
            assertEquals(36, wifi.channel)
            assertEquals(2, wifi.securityType)
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            pump?.join(2_000)
            accessoryThread.join(2_000)
        }
    }

    /**
     * **奥迪 MMI 3315 不得获得提前发送的 0x4300，且必须继续等 0x5703**
     * （issue #69 的同一处改动，反向钉子）。
     *
     * 奥迪 3315 的识别清单是收 `{0x4e0c,0x4e09,0x4300,0xea00,0xea01}`、发
     * `{0x4301,0xea03}`——在「0x4300/0x4301」这一维度上与上汽 AH4EM 同形。
     * issue #69 建议的 `classify()` 规则会把两者都判成 NEW，从而跳过 0x5702；
     * 2026-10-22 真车日志已定谳这样做会让该车不启动 AirPlay 服务（45 次
     * ECONNREFUSED）。区分它们的是 EA 声明与旧协议声明，所以这里锁住：
     * 有 EA/有 0x57xx 声明时，0x4300 保持原来的末尾时序，0x5703 照常采用。
     */
    @Test
    fun audiSparseEaDeclarationKeepsLegacyTimingAndUsesWifiCredentials() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-audi")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-audi")
        val accessory = MockAccessory(accessoryChannel, shape = MockAccessory.Shape.AUDI_3315)
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-audi")
        accessoryThread.isDaemon = true
        accessoryThread.start()
        try {
            val endpoint =
                Iap2SenderSession(
                    phoneChannel,
                    log = { line -> println("PHONE $line") },
                    bluetoothMac = "34:86:DA:86:BB:96",
                    deviceName = "test-device",
                ).run(timeoutMillis = 10_000L)

            assertTrue("奥迪 3315 必须发 0x5702", accessory.sawWifiRequest)
            assertEquals("奥迪 3315 必须采用 0x5703 的凭据", "MockAP", endpoint.ssid)
            assertEquals("secret-passphrase", endpoint.passphrase)
            assertEquals(36, endpoint.channel)
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            accessoryThread.join(2_000)
        }
    }

    /**
     * 链路在等待 0x5703 期间被对端关闭：不得再往死通道写 0x4300，也不得把
     * 失败归因成「发送 0x4300 时关闭」（issue #69 第 3 条）。
     */
    @Test
    fun linkClosedWhileWaitingForCredentialsDoesNotBlameAvailability() {
        val pair = InMemoryStreamPair()
        val phone = Iap2LinkChannel(pair.sideA, name = "phone-link-closed")
        val peer = Iap2LinkChannel(pair.sideB, name = "accessory-link-closed")
        val accessory = MockAccessory(peer, shape = MockAccessory.Shape.VW_PASSAT, closeAfterWifiRequest = true)
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val failure = AtomicReference<Throwable?>()
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-link-closed")
        accessoryThread.isDaemon = true
        accessoryThread.start()
        val session =
            Iap2SenderSession(
                phone,
                log = { line -> logs += line },
                bluetoothMac = "02:00:00:00:00:01",
            )
        val worker =
            Thread(
                { failure.set(runCatching { session.run(timeoutMillis = 20_000L) }.exceptionOrNull()) },
                "session-link-closed",
            ).apply {
                isDaemon = true
                start()
            }
        try {
            worker.join(15_000)
            assertFalse("会话应在链路关闭后结束", worker.isAlive)
            assertTrue("必须真的走过发 0x5702 的路径", accessory.sawWifiRequest)
            val message = failure.get()?.message
            if (message != null) {
                assertFalse(
                    "不得把对端拆链写成 0x4300 导致：$message",
                    message.contains("在发送 0x4300 时关闭"),
                )
            }
            assertTrue("链路关闭后不得再发 0x4300", logs.none { it.contains("tx=0x4300") })
        } finally {
            phone.close()
            peer.close()
            worker.join(2_000)
            accessoryThread.join(2_000)
        }
    }

    /**
     * **无新凭据但知道热点 SSID 时不得拆链**（2026-10-22 奥迪回归的第二根钉子）。
     *
     * 关键时序证据：真 iPhone 14:23:02 入网、14:23:23 才收到车机 ctrl 邀请
     * （21 秒）；旧实现「8 秒没 0x4301 就抛异常」每轮自杀，车机侧的等待永远
     * 从 0 重新计时。只要还知道该连哪个热点，就必须让主控按当前网络继续等。
     */
    @Test
    fun knownCarSsidAvoidsCredentiallessAbort() {
        val endpoint = credentiallessEndpoint("Audi_MMI_3315_5GHz")
        assertNotNull("已知热点时必须合成兜底端点，而不是拆链", endpoint)
        assertEquals("Audi_MMI_3315_5GHz", endpoint!!.ssid)
        assertEquals(WifiCredentialSource.KNOWN_SSID, endpoint.wifiCredentialSource)
        assertNull("仅 SSID 不得被当成可加入的开放热点", endpoint.accessoryWifiOrNull())
        // 必须是「不自足端点」：主控据此才走「等 ctrl 邀请 → mDNS/网关」路径
        assertEquals(0, endpoint.airPlayPort)
        assertTrue(endpoint.ipAddresses.isEmpty())
    }

    @Test
    fun explicitOpenAccessoryConfigurationRemainsJoinable() {
        val endpoint =
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "OpenCarAP",
                passphrase = "",
                channel = 6,
                securityType = 0,
                airPlayPort = 7000,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = null,
                ipAddresses = emptyList(),
                wifiCredentialSource = WifiCredentialSource.ACCESSORY,
            )

        assertEquals(
            Iap2SenderSession.WifiConfiguration("OpenCarAP", "", 6, 0),
            endpoint.accessoryWifiOrNull(),
        )
    }

    /**
     * 重连的 0x4301 可能只带 SSID、缺少安全类型/口令。此时不能把它当完整凭据，
     * 但也不能丢掉 SSID：主控还要用目标+SSID 缓存或当前同名网络恢复。
     */
    @Test
    fun incompleteStartSessionKeepsSsidAsKnownOnly() {
        val ssid = "Guest\"PrivateWing"
        val logs = mutableListOf<String>()
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-incomplete-ap")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-incomplete-ap")
        val accessory =
            MockAccessory(
                accessoryChannel,
                shape = MockAccessory.Shape.BMW_ID9,
                completeWirelessAp = false,
                wifiConfiguration = Iap2SenderSession.WifiConfiguration(ssid, "secret-passphrase", 36, 2),
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-incomplete-ap")
        accessoryThread.isDaemon = true
        accessoryThread.start()
        try {
            val endpoint =
                Iap2SenderSession(
                    phoneChannel,
                    log = { line -> logs.add(line) },
                    bluetoothMac = "34:86:DA:86:BB:96",
                    deviceName = "test-device",
                ).run(timeoutMillis = 10_000L)

            assertEquals(ssid, endpoint.ssid)
            assertEquals(WifiCredentialSource.KNOWN_SSID, endpoint.wifiCredentialSource)
            assertNull("缺少安全类型/密码不得生成完整入网配置", endpoint.accessoryWifiOrNull())
            assertEquals(49152, endpoint.airPlayPort)
            assertTrue("SSID 不应出现在协议日志中", logs.none { it.contains("PrivateWing") })
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            accessoryThread.join(2_000)
        }
    }

    @Test
    fun incompleteWifiConfigurationKeepsSsidAsKnownOnly() {
        val ssid = "Guest\"PrivateWing"
        val logs = mutableListOf<String>()
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone-incomplete-5703")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-incomplete-5703")
        val accessory =
            MockAccessory(
                accessoryChannel,
                completeWifiConfiguration = false,
                providesStartSession = false,
                wifiConfiguration = Iap2SenderSession.WifiConfiguration(ssid, "secret-passphrase", 36, 2),
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory-incomplete-5703")
        accessoryThread.isDaemon = true
        accessoryThread.start()
        try {
            val endpoint =
                Iap2SenderSession(
                    phoneChannel,
                    log = { line -> logs.add(line) },
                    bluetoothMac = "34:86:DA:86:BB:96",
                    deviceName = "test-device",
                ).run(timeoutMillis = 10_000L)

            assertEquals(ssid, endpoint.ssid)
            assertEquals(WifiCredentialSource.KNOWN_SSID, endpoint.wifiCredentialSource)
            assertNull("不完整 0x5703 不能生成完整入网配置", endpoint.accessoryWifiOrNull())
            assertTrue("SSID 不应出现在协议日志中", logs.none { it.contains("PrivateWing") })
        } finally {
            phoneChannel.close()
            accessoryChannel.close()
            accessoryThread.join(2_000)
        }
    }

    /** 连 SSID 都不知道才允许失败（继续等只会空转）。 */
    @Test
    fun noCredentialAndNoKnownSsidStillFails() {
        assertEquals(null, credentiallessEndpoint(null))
        assertEquals(null, credentiallessEndpoint(""))
        assertEquals(null, credentiallessEndpoint("   "))
    }

    @Test
    fun credentiallessEndpointPreservesSsidWhitespace() {
        val endpoint = credentiallessEndpoint(" Car_AP ")
        assertNotNull(endpoint)
        assertEquals(" Car_AP ", endpoint!!.ssid)
        assertEquals(WifiCredentialSource.KNOWN_SSID, endpoint.wifiCredentialSource)
    }

    /**
     * 大众车机（2026-10-31 诊断报告）：已入网的手机拿不到 0x5703，车机也不声明 0x4301，
     * 却在 WiFi 上反复发 ctrl 邀请。邀请到达就说明同网——不能再按「无线索」拆链。
     */
    @Test
    fun ctrlInviteWithoutCredentialsKeepsLinkInsteadOfAborting() {
        assertEquals(
            CredentiallessFallback.RECEIVER_INVITED,
            credentiallessFallback(knownSsid = null, declaresStartSession = false, receiverInvited = true),
        )
        assertEquals(
            CredentiallessFallback.RECEIVER_INVITED,
            credentiallessFallback(knownSsid = "  ", declaresStartSession = null, receiverInvited = true),
        )
    }

    /**
     * 帕萨特 2025 端到端：首次 AirPlay 配对前车机不回 0x5703。ctrl 邀请已到时，发送端必须在救援剧本后
     * 立即转入兜底返回空端点，而不是干等到会话期限（真车 23:50 日志白等约 60 秒）。
     */
    @Test
    fun passatInviteStopsWaitingForWifiCredentials() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory = MockAccessory(accessoryChannel, shape = MockAccessory.Shape.VW_PASSAT)
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val startedAt = System.nanoTime()
        val endpoint =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
                receiverInvited = { true },
            ).run(timeoutMillis = 60_000L)
        val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L

        assertTrue("应发过 0x5702", accessory.sawWifiRequest)
        assertEquals("", endpoint.ssid)
        assertEquals(0, endpoint.airPlayPort)
        assertTrue("收到邀请后不应等满会话期限（实际 ${elapsedMillis}ms）", elapsedMillis < 10_000L)

        phoneChannel.close()
        accessoryChannel.close()
    }

    /** 同一车机、没有邀请也没有已知热点：仍按「无线索」拆链（不改变旧行为）。 */
    @Test
    fun passatWithoutInviteStillAbortsAtDeadline() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory = MockAccessory(accessoryChannel, shape = MockAccessory.Shape.VW_PASSAT)
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val error =
            runCatching {
                Iap2SenderSession(
                    phoneChannel,
                    log = { line -> println("PHONE $line") },
                    bluetoothMac = "34:86:DA:86:BB:96",
                    deviceName = "test-device",
                    receiverInvited = { false },
                ).run(timeoutMillis = 6_000L)
            }.exceptionOrNull()
        assertTrue("应因无凭据拆链，实际 $error", error?.message?.contains("未拿到车机热点凭据") == true)

        phoneChannel.close()
        accessoryChannel.close()
    }

    @Test
    fun unverifiedRecentInviteKeepsLinkForUserConfirmation() {
        val pair = InMemoryStreamPair()
        val phone = Iap2LinkChannel(pair.sideA, name = "phone-unverified-invite")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory-unverified-invite")
        val accessory = MockAccessory(accessoryChannel, shape = MockAccessory.Shape.VW_PASSAT)
        val worker =
            Thread({ accessory.run() }, "mock-unverified-invite").apply {
                isDaemon = true
                start()
            }
        try {
            val endpoint =
                Iap2SenderSession(
                    phone,
                    log = {},
                    receiverInvited = { false },
                    unverifiedInvitePending = { true },
                ).run(timeoutMillis = 10_000L)
            assertEquals("", endpoint.ssid)
            assertEquals(WifiCredentialSource.NONE, endpoint.wifiCredentialSource)
            assertEquals(0, endpoint.airPlayPort)
        } finally {
            phone.close()
            accessoryChannel.close()
            worker.join(2_000)
        }
    }

    @Test
    fun credentiallessFallbackPriorityIsKnownSsidThenStartSessionThenInvite() {
        assertEquals(
            CredentiallessFallback.KNOWN_SSID,
            credentiallessFallback(knownSsid = "Car_AP", declaresStartSession = true, receiverInvited = true),
        )
        assertEquals(
            CredentiallessFallback.AWAIT_LATE_START_SESSION,
            credentiallessFallback(knownSsid = null, declaresStartSession = true, receiverInvited = true),
        )
        assertEquals(
            CredentiallessFallback.AWAIT_USER_CONFIRMATION,
            credentiallessFallback(
                knownSsid = null,
                declaresStartSession = false,
                receiverInvited = false,
                unverifiedInvitePending = true,
            ),
        )
        assertEquals(
            CredentiallessFallback.ABORT,
            credentiallessFallback(knownSsid = null, declaresStartSession = false, receiverInvited = false),
        )
        assertEquals(
            CredentiallessFallback.ABORT,
            credentiallessFallback(knownSsid = null, declaresStartSession = null, receiverInvited = false),
        )
    }

    /**
     * Audi MMI 3315 形态：0x4301 的地址字段按定长 NUL 填充（IPv6 后 22 个、IPv4 后 5 个）。
     * 旧实现只去掉**一个**尾部 NUL，得到 `"10.174.189.1\0\0\0\0\0"`——它 contains('.')=true、
     * contains(':')=false，能骗过所有「是不是 IPv4」的判断，但 Android 的 getaddrinfo 解不了，
     * 表现为 `Unable to resolve host "10.174.189.1"`（2026-10-18 实测：配对成功后视频端口
     * 与 keepAlive 全挂、会话 10 秒被拆）。
     */
    @Test
    fun nulPaddedAddressesAreStrippedCompletely() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory = MockAccessory(accessoryChannel, padAddresses = true)

        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val endpoint =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
            ).run(timeoutMillis = 10_000L)

        // 每个地址都必须干净：没有 NUL、没有空白
        endpoint.ipAddresses.forEach { address ->
            check(address.none { it == '\u0000' }) { "地址含 NUL：${address.toByteArray().toList()}" }
            check(address.trim() == address) { "地址含首尾空白：'$address'" }
        }
        assertEquals(listOf("192.168.49.1", "fd00::1"), endpoint.ipAddresses)
        // 端口解析不受填充影响（同一帧里的 u32 参数）
        assertEquals(49152, endpoint.airPlayPort)

        phoneChannel.close()
        accessoryChannel.close()
    }

    /**
     * 纯旧协议能力 shape（用户报告为长城 B06，未实车复测）：发 0xaa06/0x5703、
     * 收 0x5702/0x4e09..0x4e0e，无 0x4300/0x4301、无 EA。发送端必须在 0x5702 之前
     * 先发 0x4E0E（设备传输标识）。无 0x4301/handoff 的 shape 不会进入后续 0x4301
     * 发送路径，因此整轮只发生这次 0x4E0E，避免重复风暴。
     */
    @Test
    fun pureLegacyShapeSendsTransportIdentifierBeforeWifiRequestWithoutDuplicateHandoffSend() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory =
            MockAccessory(
                accessoryChannel,
                shape = MockAccessory.Shape.GWM_B06,
                providesStartSession = false,
            )

        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val endpoint =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
            ).run(timeoutMillis = 15_000L)

        assertEquals("MockAP", endpoint.ssid)
        assertTrue(accessory.sawWifiRequest)
        assertTrue("mock 未及时完成纯旧协议消息序列", accessory.processingComplete.await(5, TimeUnit.SECONDS))
        assertEquals(1, accessory.transportIdentifierCount)
        assertEquals(
            listOf(
                Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER,
                Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION,
            ),
            accessory.receivedOrder,
        )

        phoneChannel.close()
        accessoryChannel.close()
    }

    /**
     * 0x5703 迟迟不答：发送端必须在等待窗口内**重发设备状态问候**、再**重发 0x5702**，
     * 而不是干等到车机拆链（BMW iD8.5 卡在 0x5703 的修复点）。
     */
    @Test
    fun slowWifiConfigurationTriggersResends() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory = MockAccessory(accessoryChannel, slowWifi = true)

        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val endpoint =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
            ).run(timeoutMillis = 15_000L)

        assertEquals("MockAP", endpoint.ssid)
        assertEquals(49152, endpoint.airPlayPort)

        phoneChannel.close()
        accessoryChannel.close()
    }

    /** 按 DiPlay Iap2WirelessControlClient 的时序脚本化应答。 */

    /**
     * 断开时的 0xEA01：为本轮每个已开的 EA 协议各发一条，参数与对应的 0xEA00 相同，
     * 且每轮至多一次（奥迪 3315 形态的可收清单含 0xEA01）。
     */
    @Test
    fun stopEaSessionsMirrorsStartParamsOnce() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory =
            MockAccessory(
                accessoryChannel,
                shape = MockAccessory.Shape.AUDI_3315,
                eaProtocols = listOf(1 to "com.audi.cpp.eadata0", 2 to "com.audi.cpp.eadata1"),
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val session =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
            )
        session.run(timeoutMillis = 10_000L)
        accessoryThread.join(5_000)
        assertEquals(2, accessory.eaOpenBodies.size)

        assertTrue(session.hasEaSessionsToStop())
        assertEquals(2, session.stopEaSessions("test"))
        val stops = List(2) { accessory.awaitFrame(2_000) }
        stops.forEach { assertEquals(Iap2MessageIds.EA_CLOSE_SESSION, it?.messageId) }
        assertEquals(accessory.eaOpenBodies.toList(), stops.map { it!!.body.toList() })

        assertFalse(session.hasEaSessionsToStop())
        assertEquals(0, session.stopEaSessions("again"))
        assertNull("同一轮不能发第二次 0xEA01", accessory.awaitFrame(300))

        phoneChannel.close()
        accessoryChannel.close()
    }

    /** 车机可收清单明确不含 0xEA01（凯迪拉克 CT5 形态）：开过 EA 会话也不发。 */
    @Test
    fun stopEaSessionsSkipsWhenReceiverOmitsEa01() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory =
            MockAccessory(
                accessoryChannel,
                shape = MockAccessory.Shape.CT5_NEW_PROTOCOL,
                eaProtocols = listOf(1 to "com.example.ea"),
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val session =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
            )
        session.run(timeoutMillis = 10_000L)
        accessoryThread.join(5_000)
        assertEquals(1, accessory.eaOpenBodies.size)

        assertFalse(session.hasEaSessionsToStop())
        assertEquals(0, session.stopEaSessions("test"))
        assertNull(accessory.awaitFrame(300))

        phoneChannel.close()
        accessoryChannel.close()
    }

    /** 没有可收清单（奥迪 9310 形态）照发；链路关闭后不再尝试。 */
    @Test
    fun stopEaSessionsWithoutReceiveListStopsOnlyWhileLinkAlive() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory =
            MockAccessory(
                accessoryChannel,
                shape = MockAccessory.Shape.AUDI_9310,
                eaProtocols = listOf(1 to "com.audi.cpp.eadata0"),
            )
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val session =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
            )
        session.run(timeoutMillis = 10_000L)
        accessoryThread.join(5_000)

        assertTrue("无清单不能反证不支持", session.hasEaSessionsToStop())
        phoneChannel.close()
        assertFalse(session.hasEaSessionsToStop())
        assertEquals(0, session.stopEaSessions("closed"))

        accessoryChannel.close()
    }

    /** 未声明 EA 协议的车机：从未发 0xEA00，断开时也没有 0xEA01。 */
    @Test
    fun noEaProtocolsMeansNothingToStop() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        val accessory = MockAccessory(accessoryChannel)
        val accessoryThread = Thread({ accessory.run() }, "mock-accessory")
        accessoryThread.isDaemon = true
        accessoryThread.start()

        val session =
            Iap2SenderSession(
                phoneChannel,
                log = { line -> println("PHONE $line") },
                bluetoothMac = "34:86:DA:86:BB:96",
                deviceName = "test-device",
            )
        session.run(timeoutMillis = 10_000L)
        accessoryThread.join(5_000)

        assertFalse(session.hasEaSessionsToStop())
        assertEquals(0, session.stopEaSessions("test"))

        phoneChannel.close()
        accessoryChannel.close()
    }

    /**
     * 保活线程被中断而链路仍开（BT 客户端 stop 落在 0xEA01 冲刷宽限期内）：
     * 旧实现每次 recv 立即返回、无限空转；现在等链路关闭（有界）后退出。
     */
    @Test
    fun interruptedPumpExitsInsteadOfSpinning() {
        val pair = InMemoryStreamPair()
        val phoneChannel = Iap2LinkChannel(pair.sideA, name = "phone")
        val accessoryChannel = Iap2LinkChannel(pair.sideB, name = "accessory")
        assertTrue(phoneChannel.awaitReady(5_000))
        val session = Iap2SenderSession(phoneChannel, log = { line -> println("PHONE $line") })

        val pump = Thread({ session.pumpIncomingForever() }, "phone-pump")
        pump.isDaemon = true
        pump.start()
        Thread.sleep(100)
        pump.interrupt()
        Thread.sleep(100)
        phoneChannel.close()
        pump.join(2_000)
        assertFalse("中断后保活线程应在链路关闭时退出", pump.isAlive)

        // 链路一直不关：等满上限后也必须退出
        val pair2 = InMemoryStreamPair()
        val stuckChannel = Iap2LinkChannel(pair2.sideA, name = "phone2")
        val stuckPeer = Iap2LinkChannel(pair2.sideB, name = "accessory2")
        assertTrue(stuckChannel.awaitReady(5_000))
        val stuckSession = Iap2SenderSession(stuckChannel, log = { line -> println("PHONE2 $line") })
        val stuckPump = Thread({ stuckSession.pumpIncomingForever() }, "phone-pump2")
        stuckPump.isDaemon = true
        stuckPump.start()
        Thread.sleep(100)
        stuckPump.interrupt()
        stuckPump.join(3_000)
        assertFalse("链路未关闭时中断也不能无限空转", stuckPump.isAlive)
        assertTrue(stuckChannel.isAlive)

        accessoryChannel.close()
        stuckChannel.close()
        stuckPeer.close()
    }

    private class MockAccessory(
        private val channel: Iap2LinkChannel,
        /**
         * 车机形态（0x1D01 双清单 + 是否应答 0x5702）。
         *
         * 这四种形态是 WiFi 凭据协议分派的**全部**依据来源，任何一个判错都会
         * 让对应车型连不上，所以逐个钉死：
         *  - [Shape.TEST_BENCH]：DiPlay/xcertplay 测试台，无清单、走 0x5702→0x5703；
         *  - [Shape.AUDI_9310]：发清单 2 项（含 0x5703），走旧协议；
         *  - [Shape.AUDI_3315]：发 2 项（**不含** 0x5703）收 5 项（**不含** 0x5702）
         *    ——稀疏且不完整，但**实际完整支持旧协议**；判成「跳过 0x5702」会让车机
         *    压根不启动 AirPlay 服务（2026-10-22 真车日志：45 次 ECONNREFUSED）；
         *  - [Shape.BMW_ID9]：两清单完整（10+ 项）仍无 0x57xx，AP 信息只在 0x4301。
         */
        private val shape: Shape = Shape.TEST_BENCH,
        /** Phase 1 结束后再补发 0x4301（车机窗口晚开的真实时序）。 */
        private val lateStartSession: Boolean = false,
        /**
         * 地址字段按真实车机的定长填充（Audi MMI 3315 实测：IPv6 后跟 22 个 NUL、
         * IPv4 后跟 5 个）。用于锁定「必须去掉全部尾部 NUL」这一行为。
         */
        private val padAddresses: Boolean = false,
        /** 0x5703 迟迟不答：发送端应重发问候、再重发 0x5702（而不是干等到车机拆链）。 */
        private val slowWifi: Boolean = false,
        /** 0x1D01 声明的 EA 协议（协议号、名称），依次放在参数 10、11、12。 */
        private val eaProtocols: List<Pair<Int, String>> = emptyList(),
        /** 合成参数；不包含报告中的真实热点凭据。 */
        private val wifiConfiguration: Iap2SenderSession.WifiConfiguration =
            Iap2SenderSession.WifiConfiguration("MockAP", "secret-passphrase", 36, 2),
        private val providesStartSession: Boolean = true,
        private val airPlayPort: Int = 49152,
        /** false = 0x4301 无线组只给 SSID，模拟重连时缺少安全类型/口令。 */
        private val completeWirelessAp: Boolean = true,
        /** false = 0x5703 只给 SSID，模拟缺少安全类型/口令的旧协议凭据。 */
        private val completeWifiConfiguration: Boolean = true,
        private val provideWifiSsid: Boolean = true,
        private val includeWirelessSsid: Boolean = true,
        /** 收到 0x5702 后立即关闭链路（模拟对端主动拆链，issue #69）。 */
        private val closeAfterWifiRequest: Boolean = false,
        /** ≥0 = 发出 0x4301 后延迟这么久再补发 0x5703（旧协议凭据晚到，PR #71 审查 P2）。 */
        private val lateWifiConfigurationAfterMs: Long = -1L,
        /**
         * 0x4301 在 StartHID 等待窗口内先到（奔驰 MBUX 2026-11-19 实车），
         * 本轮不再重发。仅与 [Shape.BMW_ID9] 搭配使用。
         */
        private val startSessionDuringHidWait: Boolean = false,
        private val closeAfterMfiChallenge: Boolean = false,
        /** 第一次收到 0x5702 后由车机在同一 socket 发新 SYN，并从头重跑 mock 流程。 */
        private val restartAfterWifiRequest: Boolean = false,
        private val restartCount: Int = if (restartAfterWifiRequest) 1 else 0,
        /** 重启后的识别完成时先发 0xAA06，要求发送端重发 0xAA00。 */
        private val sendAuthSerialAfterRestart: Boolean = false,
        private val onRestart: (() -> Unit)? = null,
        /** 首个 CarPlay 端点完成后继续服务外部触发的同 socket 重启。 */
        private val serveRestartsAfterHandoff: Boolean = false,
        private val onGenerationComplete: ((Int) -> Unit)? = null,
        private val reportedName: String? = null,
        private val reportedModel: String? = null,
        private val reportedManufacturer: String? = null,
    ) {
        private val parser = Iap2Csm.Parser()
        private val pending = ArrayDeque<Iap2Csm.Frame>()

        /** 发送端是否发过 0x5702（分派断言用）。 */
        @Volatile
        var sawWifiRequest: Boolean = false
            private set

        /** 收到的消息 ID 顺序（时序断言用；仅 SAIC 形态记录）。 */
        val receivedOrder = java.util.Collections.synchronizedList(ArrayList<Int>())

        @Volatile
        var wifiRequestCount: Int = 0
            private set

        @Volatile
        var authSerialCount: Int = 0
            private set

        private var generation = 0

        /** 发送端发出的 0x4E0E 次数（幂等断言用）。 */
        @Volatile
        var transportIdentifierCount: Int = 0
            private set

        /** 纯旧协议 mock 已处理完本轮最后一个必收消息，避免主线程过早断言。 */
        val processingComplete = CountDownLatch(1)

        /** SAIC 形态下收到 0x4300 的次数（幂等断言：必须恰好 1 次）。 */
        @Volatile
        var carPlayAvailabilityCount: Int = 0
            private set

        /** SAIC 形态下从会话开始到收到 0x4300 的毫秒数（时序断言用）。 */
        @Volatile
        var carPlayAvailabilityAfterMs: Long = -1L
            private set

        private val startedAtNanos = System.nanoTime()

        /** 实际从发送端收到的挑战长度，不能只测试策略常量。 */
        val mfiChallengeSizes = java.util.Collections.synchronizedList(ArrayList<Int>())

        /** 收到的 0xEA00 载荷（与 0xEA01 逐条比对）。 */
        val eaOpenBodies = java.util.Collections.synchronizedList(ArrayList<List<Byte>>())

        /** bring-up 之后读下一帧（断开阶段断言用）；须在 [run] 结束后调用。 */
        fun awaitFrame(timeoutMillis: Long): Iap2Csm.Frame? = recvFrame(timeoutMillis)

        /** 车机形态。 */
        enum class Shape {
            TEST_BENCH,

            // 只复用报告确认的身份/旧 WiFi 语义；消息声明清单是合成的，不是实车报文。
            CHERY,
            AUDI_9310,
            AUDI_3315,
            BMW_ID9,

            // 凯迪拉克 CT5（GM/Cinemo）：声明会发 0x4301、无 0x5702/0x5703——
            // AP 信息只能在 0x4301 里，且窗口内常不到（PR #19，2026-10-21 日志）
            CT5_NEW_PROTOCOL,

            // 大众帕萨特 2025（2026-10-31 诊断报告）：声明发 0x5703、收 0x5702，
            // 但首次 AirPlay 配对前不回 0x5703，也不发 0x4301——只在 WiFi 上发 ctrl 邀请
            VW_PASSAT,

            // 上汽 AH4EM（issue #69，0.1.7，2026-11-15 车主报告）：清单只声明
            // 收 {0x4e09, 0x4300}、发 {0xaa06, 0x4301}，完全不参与 0x57xx、也不开 EA。
            // 车机约在识别后 60 秒拆链；0x4300 必须在凭据窗口内发出才有意义。
            SAIC_AH4EM,

            // 用户报告的长城 B06 形态：发 {0xaa06, 0x5703}、
            // 收 {0x5702, 0x4e09, 0x4e0a, 0x4e0b, 0x4e0c, 0x4e0d, 0x4e0e}，无 0x430x、无 EA。
            GWM_B06,
        }

        /** 老式奥迪/测试台：不声明接收清单，也不发 StartHID。 */
        private val legacyHid: Boolean get() = shape != Shape.TEST_BENCH

        /** 是否应答 0x5702（旧协议在网络侧有凭据交换）。CT5 与 BMW 同为纯新协议。 */
        private val answersWifiRequest: Boolean
            get() = shape != Shape.BMW_ID9 && shape != Shape.CT5_NEW_PROTOCOL && shape != Shape.SAIC_AH4EM

        fun run() {
            check(channel.awaitReady(10_000)) { "mock link not ready" }
            val currentGeneration = generation++
            val restartThisGeneration = currentGeneration < restartCount
            val sendAuthSerial = sendAuthSerialAfterRestart && currentGeneration > 0

            expect(Iap2MessageIds.START_IDENTIFICATION)
            send(
                Iap2MessageIds.IDENTIFICATION_INFORMATION,
                Iap2Csm.string(0, reportedName ?: identityName()),
                Iap2Csm.string(1, reportedModel ?: if (shape == Shape.CHERY) "Tiggo" else "MU-1"),
                Iap2Csm.string(2, reportedManufacturer ?: if (shape == Shape.CHERY) "CHERY" else "Mock Manufacturer"),
                Iap2Csm.string(4, "test-1.0"),
                *declarationParams(),
                *eaProtocols
                    .mapIndexed { index, (id, name) -> Iap2Csm.group(10 + index, Iap2Csm.u8(0, id), Iap2Csm.string(1, name)) }
                    .toTypedArray(),
            )
            expect(Iap2MessageIds.IDENTIFICATION_ACCEPTED)

            if (sendAuthSerial) {
                authSerialCount++
                send(Iap2MessageIds.MFI_AUTH_SERIAL, Iap2Csm.param(0, byteArrayOf(1)))
                // 重启代先等 auth serial，再只发一次 0xAA00。
                expect(Iap2MessageIds.MFI_REQUEST_CERTIFICATE)
            } else {
                expect(Iap2MessageIds.MFI_REQUEST_CERTIFICATE)
            }
            send(Iap2MessageIds.MFI_CERTIFICATE, Iap2Csm.param(0, ByteArray(64) { it.toByte() }))
            val challenge = expectFrame(Iap2MessageIds.MFI_REQUEST_CHALLENGE)
            mfiChallengeSizes +=
                Iap2Csm
                    .parseParams(challenge.body)
                    .single { it.id == 0 }
                    .value.size
            if (closeAfterMfiChallenge) {
                channel.close()
                return
            }
            send(Iap2MessageIds.MFI_RESPONSE, Iap2Csm.param(0, ByteArray(70) { (it * 7).toByte() }))
            expect(Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED)

            // 设备状态问候紧跟 0xAA05（真机次序，早于订阅与 0x5702；PR17 分段等待也靠它）
            expectDeviceStateGreetings()

            // EA 会话：每个声明的协议一条 0xEA00；声明会发 0xEA03 的奥迪形态回一条状态
            repeat(eaProtocols.size) {
                eaOpenBodies += expectFrame(Iap2MessageIds.EA_OPEN_SESSION).body.toList()
            }
            if (eaProtocols.isNotEmpty() && (shape == Shape.AUDI_9310 || shape == Shape.AUDI_3315)) {
                send(Iap2MessageIds.EA_SESSION_STATUS, Iap2Csm.u16(0, 1), Iap2Csm.u8(1, 0))
            }

            // 订阅 + StartHID（奥迪/宝马/CT5 形态不发，发送端应直接跳过等待）
            if (!legacyHid) {
                send(Iap2MessageIds.START_NOW_PLAYING_UPDATES)
                send(Iap2MessageIds.START_POWER_UPDATES)
                send(
                    Iap2MessageIds.START_HID,
                    Iap2Csm.u16(0, 0),
                    Iap2Csm.u16(1, 2),
                    Iap2Csm.u16(2, 1),
                    Iap2Csm.param(4, byteArrayOf(0x05, 0x0c)),
                )
                expect(Iap2MessageIds.DEVICE_HID_REPORT)
            }

            if (startSessionDuringHidWait) {
                check(shape == Shape.BMW_ID9) { "startSessionDuringHidWait 只用于 BMW_ID9" }
                // 先来一条订阅噪声，再发 0x4301——锁定「窗口内所有非 HID 帧都不得丢」。
                send(Iap2MessageIds.START_NOW_PLAYING_UPDATES)
                sendStartSession()
            }

            // 上汽 AH4EM（issue #69）：收 0x5702 但从不回 0x5703；一旦收到 0x4300
            // 立即回 0x4301（自带 AP 信息）。真实车机约在识别后 60 秒拆链，所以
            // 「0x4300 是否在凭据窗口内发出」是这条路径的关键断言。
            if (shape == Shape.SAIC_AH4EM) {
                expect(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
                sawWifiRequest = true
                receivedOrder += Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION
                val availability = expectFrame(Iap2MessageIds.CARPLAY_AVAILABILITY)
                receivedOrder += Iap2MessageIds.CARPLAY_AVAILABILITY
                carPlayAvailabilityCount++
                carPlayAvailabilityAfterMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
                if (providesStartSession) {
                    sendStartSession()
                }
                // 车机继续响应后续帧（0x4e0e）；若发送端打破幂等再发 0x4300，
                // awaitFrame 会在测试末尾把它算进计数，断言即可发现。
                while (true) {
                    val frame = awaitFrame(2_000) ?: break
                    receivedOrder += frame.messageId
                    if (frame.messageId == Iap2MessageIds.CARPLAY_AVAILABILITY) carPlayAvailabilityCount++
                    if (frame.messageId == Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER) break
                }
                if (lateWifiConfigurationAfterMs >= 0) {
                    // 车机在凭据窗口之后才回 0x5703（旧协议慢响应）。
                    // 发送端必须解析并交付，不能只当 keep-alive 记长度丢掉。
                    Thread.sleep(lateWifiConfigurationAfterMs)
                    send(
                        Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION,
                        Iap2Csm.string(1, wifiConfiguration.ssid),
                        Iap2Csm.string(2, wifiConfiguration.passphrase),
                        Iap2Csm.u8(3, wifiConfiguration.securityType),
                        Iap2Csm.u8(4, wifiConfiguration.channel),
                    )
                }
                return
            }

            // WiFi 配置：BMW/CT5 形态不发 0x5702（AP 信息由 0x4301 自带）。
            // 若发送端在 BMW 形态下仍发 0x5702，下面第一个 expect(0x4e0d) 会立刻
            // 报「expected 0x4e0d got 0x5702」——分派错误无处可藏。
            if (shape == Shape.VW_PASSAT) {
                // 纯旧协议且声明可收 0x4E0E：发送端在 0x5702 之前先发 0x4E0E
                expect(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER)
                transportIdentifierCount += 1
                // 只收 0x5702、永不应答（链路层 ACK 由通道自动完成）
                expect(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
                sawWifiRequest = true
                if (closeAfterWifiRequest) {
                    // 车机收到凭据请求后直接拆链（#69 报告形态的压缩版）
                    channel.close()
                }
                return
            }
            if (shape == Shape.GWM_B06) {
                expect(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER)
                transportIdentifierCount += 1
                receivedOrder += Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER
                expect(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
                receivedOrder += Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION
                sawWifiRequest = true
                send(
                    Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION,
                    Iap2Csm.string(1, wifiConfiguration.ssid),
                    Iap2Csm.string(2, wifiConfiguration.passphrase),
                    Iap2Csm.u8(3, wifiConfiguration.securityType),
                    Iap2Csm.u8(4, wifiConfiguration.channel),
                )
                expect(Iap2MessageIds.CARPLAY_AVAILABILITY)
                processingComplete.countDown()
                return
            }
            if (answersWifiRequest) {
                expect(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
                sawWifiRequest = true
                wifiRequestCount++
                if (restartThisGeneration) {
                    checkNotNull(onRestart).invoke()
                    run()
                    return
                }
                if (slowWifi) {
                    // 发送端 1.5s 未等到 0x5703 → 重发问候；再 1.3s → 重发 0x5702
                    // （PR17 分段等待救援剧本，BMW iD8.5 实测）
                    expectDeviceStateGreetings()
                    expect(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION)
                }
                // 迟到一条订阅请求（真实车机 bring-up 常见：0x5000 与 0x5703 相邻到达）。
                // 它必须被暂存而不是在 expectOrNull 里被反复重读——旧实现把非预期帧塞回
                // 「自己下一轮优先读取」的队列，同一帧无限循环（2026-10-18 日志刷屏根因）。
                send(Iap2MessageIds.START_NOW_PLAYING_UPDATES)
                val wifiParams =
                    mutableListOf<ByteArray>().apply {
                        if (provideWifiSsid) add(Iap2Csm.string(1, wifiConfiguration.ssid))
                        if (completeWifiConfiguration) {
                            add(Iap2Csm.string(2, wifiConfiguration.passphrase))
                            add(Iap2Csm.u8(3, wifiConfiguration.securityType))
                            add(Iap2Csm.u8(4, wifiConfiguration.channel))
                        }
                    }
                send(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION, *wifiParams.toTypedArray())
            }

            // CarPlay 启动
            expect(Iap2MessageIds.CARPLAY_AVAILABILITY)
            if (providesStartSession && !lateStartSession && !startSessionDuringHidWait) {
                sendStartSession()
            }

            expect(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER)
            transportIdentifierCount += 1
            if (providesStartSession && lateStartSession) {
                // 车机打开 CarPlay 窗口后补发（Phase 1 早已结束）
                Thread.sleep(150)
                sendStartSession()
            }
            onGenerationComplete?.invoke(currentGeneration)
            if (serveRestartsAfterHandoff) {
                while (true) {
                    val next = recvFrame(30_000L) ?: return
                    if (next.messageId == Iap2MessageIds.START_IDENTIFICATION) {
                        pending.addFirst(next)
                        run()
                        return
                    }
                }
            }
        }

        /** 设备状态问候五连（0x4E0D/0x4E0A/0x4E09/0x4E0B/0x4E0C）。 */
        private fun expectDeviceStateGreetings() {
            expect(Iap2MessageIds.WIRELESS_CARPLAY_UPDATE)
            expect(Iap2MessageIds.DEVICE_LANGUAGE_UPDATE)
            expect(Iap2MessageIds.DEVICE_INFORMATION_UPDATE)
            expect(Iap2MessageIds.DEVICE_TIME_UPDATE)
            expect(Iap2MessageIds.DEVICE_UUID_UPDATE)
        }

        /** 0x1D01 的 name（奥迪/宝马/CT5 形态用真实车机名，MFi 记忆与画像键才一致）。 */
        private fun identityName(): String =
            when (shape) {
                Shape.AUDI_9310, Shape.AUDI_3315 -> "Audi_MMI_3315"
                Shape.BMW_ID9 -> "BMW 87866"
                Shape.CT5_NEW_PROTOCOL -> "CADILLAC_2179"
                Shape.VW_PASSAT -> "Volkswagen"
                Shape.SAIC_AH4EM -> "AH4EM-ZXD END 01"
                Shape.GWM_B06 -> "B06"
                Shape.TEST_BENCH -> "MockCarPlay"
                Shape.CHERY -> "Cloudrive"
            }

        /**
         * 0x1D01 的参数 6（车机会发）与参数 7（车机可收）。
         *
         * 奥迪 3315 的 5 项接收清单取自真实识别帧（2026-10-22 日志），宝马 iD9 的
         * 两份完整清单取自 ReceiverProfileTest 的同款形态——两者都是「分派判错的现场」。
         */
        private fun declarationParams(): Array<ByteArray> =
            when (shape) {
                // 大众帕萨特 2025：发 2 项、收 4 项（真实识别帧）
                Shape.VW_PASSAT ->
                    arrayOf(
                        Iap2Csm.u16List(6, intArrayOf(0xaa06, 0x5703)),
                        Iap2Csm.u16List(7, intArrayOf(0x4e0c, 0x4e0d, 0x4e0e, 0x5702)),
                    )
                // CHERY 合成旧协议清单：验证省略 0x4301 时仍能交接凭据给 WiFi/mDNS。
                Shape.CHERY ->
                    arrayOf(
                        Iap2Csm.u16List(6, if (providesStartSession) intArrayOf(0x5703, 0x4301) else intArrayOf(0x5703)),
                        Iap2Csm.u16List(7, intArrayOf(0x5702, 0x4300, 0x4e0d, 0x4e0e)),
                    )
                // 测试台：完全不声明 → 画像 UNKNOWN → 走旧协议
                Shape.TEST_BENCH -> emptyArray()
                // 奥迪 MMI 9310：只声明发 0x5703/0xea03（无接收清单）
                Shape.AUDI_9310 -> arrayOf(Iap2Csm.u16List(6, intArrayOf(0x5703, 0xea03)))
                // 奥迪 MMI 3315：发 2 项（0x4301/0xea03）、收 5 项（均无 0x57xx）
                Shape.AUDI_3315 ->
                    arrayOf(
                        Iap2Csm.u16List(6, intArrayOf(0x4301, 0xea03)),
                        Iap2Csm.u16List(7, intArrayOf(0x4e0c, 0x4e09, 0x4300, 0xea00, 0xea01)),
                    )
                // 宝马 iD9：两清单各 10 项、合计 20（≥10）仍无 0x57xx → NEW
                Shape.BMW_ID9 ->
                    arrayOf(
                        Iap2Csm.u16List(
                            6,
                            intArrayOf(0xaa01, 0xaa03, 0x5000, 0x5002, 0x5200, 0x5203, 0xae00, 0xae02, 0x4157, 0x4301),
                        ),
                        Iap2Csm.u16List(
                            7,
                            intArrayOf(0xaa00, 0xaa02, 0xaa04, 0xaa05, 0xea00, 0xea01, 0x5001, 0x5201, 0x4300, 0x4e0d),
                        ),
                    )
                // 凯迪拉克 CT5（PR #19）：发 11 项含 0x4301、收 9 项，均无 0x57xx → NEW
                Shape.CT5_NEW_PROTOCOL ->
                    arrayOf(
                        Iap2Csm.u16List(
                            6,
                            intArrayOf(0xaa06, 0x6800, 0x6802, 0x6803, 0x4c00, 0x4c02, 0x4c03, 0x4c05, 0x5000, 0x5002, 0x4301),
                        ),
                        Iap2Csm.u16List(
                            7,
                            intArrayOf(0x6801, 0x4c01, 0x4c04, 0x5001, 0x4e09, 0x4e0a, 0x4e0b, 0x4e0c, 0x4300),
                        ),
                    )
                // 上汽 AH4EM（issue #69）：发 {0xaa06,0x4301}、收 {0x4e09,0x4300}，
                // 没有任何 0x57xx、也没有任何 EA 消息——与奥迪 3315 在 0x430x 上同形，
                // 只能靠「缺 EA/缺旧协议声明」区分。清单数字来自车主报告，未增删。
                Shape.SAIC_AH4EM ->
                    arrayOf(
                        Iap2Csm.u16List(6, intArrayOf(0xaa06, 0x4301)),
                        Iap2Csm.u16List(7, intArrayOf(0x4e09, 0x4300)),
                    )
                Shape.GWM_B06 ->
                    arrayOf(
                        Iap2Csm.u16List(6, intArrayOf(0xaa06, 0x5703)),
                        Iap2Csm.u16List(7, intArrayOf(0x5702, 0x4e09, 0x4e0a, 0x4e0b, 0x4e0c, 0x4e0d, 0x4e0e)),
                    )
            }

        private fun sendStartSession() {
            val wireless = ArrayList<ByteArray>()
            if (includeWirelessSsid) wireless += Iap2Csm.string(0, wifiConfiguration.ssid)
            if (completeWirelessAp) {
                wireless += Iap2Csm.string(1, "secret-passphrase")
                wireless += Iap2Csm.u8(2, 36)
            }
            wireless += addressParam(3, "192.168.49.1", padTo = 17)
            wireless += addressParam(3, "fd00::1", padTo = 47)
            if (completeWirelessAp) wireless += Iap2Csm.u8(4, 2)
            send(
                Iap2MessageIds.CARPLAY_START_SESSION,
                Iap2Csm.group(1, *wireless.toTypedArray()),
                Iap2Csm.u32(2, airPlayPort.toLong()),
                Iap2Csm.string(3, "mock-device-id"),
                Iap2Csm.string(4, "a".repeat(64) + "publickeyhex"),
                Iap2Csm.string(5, "560.20"),
            )
        }

        /** 地址参数：真实车机按定长 NUL 填充；默认（不填充）与之前行为一致。 */
        private fun addressParam(
            id: Int,
            value: String,
            padTo: Int,
        ): ByteArray {
            val raw = value.encodeToByteArray()
            if (!padAddresses) return Iap2Csm.param(id, raw + byteArrayOf(0))
            // 至少保留一个 NUL 结尾（CSM 字符串语义），其余补到固定宽度
            val width = maxOf(padTo, raw.size + 1)
            val padded = raw + ByteArray(width - raw.size)
            return Iap2Csm.param(id, padded)
        }

        private fun send(
            messageId: Int,
            vararg body: ByteArray,
        ) {
            val joined =
                when (body.size) {
                    0 -> ByteArray(0)
                    1 -> body[0]
                    else -> body.reduce { acc, bytes -> acc + bytes }
                }
            val frame = Iap2Csm.encode(messageId, joined)
            var offset = 0
            val limit = channel.peerMaxControlPayload() ?: 2048
            while (offset < frame.size) {
                val end = minOf(offset + limit, frame.size)
                check(channel.sendControl(frame.copyOfRange(offset, end))) { "mock send failed" }
                offset = end
            }
        }

        private fun expect(messageId: Int) {
            expectFrame(messageId)
        }

        private fun expectFrame(messageId: Int): Iap2Csm.Frame {
            println("MOCK expect 0x${messageId.toString(16)}")
            val frame =
                recvFrame(10_000)
                    ?: error("mock timed out waiting 0x${messageId.toString(16)}")
            check(frame.messageId == messageId) {
                "mock expected 0x${messageId.toString(16)} got 0x${frame.messageId.toString(16)}"
            }
            println("MOCK got 0x${frame.messageId.toString(16)}")
            return frame
        }

        private fun recvFrame(timeoutMillis: Long): Iap2Csm.Frame? {
            pending.firstOrNull()?.let {
                pending.removeFirst()
                return it
            }
            val bytes = channel.recvControl(timeoutMillis) ?: return null
            val frames = parser.offer(bytes)
            if (frames.isEmpty()) return null
            frames.forEachIndexed { index, frame -> if (index > 0) pending += frame }
            return frames.first()
        }
    }
}
