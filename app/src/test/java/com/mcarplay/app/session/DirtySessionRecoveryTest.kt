package com.mcarplay.app.session

import com.mcarplay.app.airplay.AirPlayCrypto
import com.mcarplay.app.airplay.AirPlayRecoveryTeardown
import com.mcarplay.app.airplay.ControlCipher
import com.mcarplay.app.airplay.ControllerIdentity
import com.mcarplay.app.airplay.RtspFramer
import com.mcarplay.app.airplay.Tlv8
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DirtySessionRecoveryTest {
    private class InMemoryBacking : MarkerBacking {
        var value: String? = null
        var fail = false

        override fun read(): String? = value

        override fun writeSync(value: String?) {
            if (fail) throw java.io.IOException("synthetic write failure")
            this.value = value
        }
    }

    @Test
    fun failedConsumptionDoesNotScheduleRecoveryOrBlockPairing() {
        for (inspect in listOf(true, false)) {
            val fixture = Fixture(host = "127.0.0.1")
            fixture.backing.fail = true
            if (inspect) assertFalse(fixture.recovery.inspectAndRecoverOnce())
            fixture.join(endpoint(host = "127.0.0.1"))
            assertEquals(0, fixture.calls)
            assertNull(fixture.queued)
            assertEquals(listOf("SESSION: 未能消费上次会话标记，跳过本次恢复"), fixture.logs)
            fixture.backing.fail = false
            assertEquals("127.0.0.1", fixture.store.consumeIfDirty()?.receiverHost)
            assertNull(fixture.store.consumeIfDirty())
        }
    }

    @Test
    fun cancellationBeforeInspectionLeavesDirtyMarkerUntouched() {
        val backing = InMemoryBacking()
        val store = ActiveSessionMarkerStore(backing)
        store.markActive(
            peerBtAddress = "AA:BB:CC:DD:EE:FF",
            receiverHost = "192.0.2.20",
            receiverPort = 7000,
            pairingId = "pid",
        )
        val logs = mutableListOf<String>()
        val backgroundTasks = AtomicInteger(0)
        val recovery =
            DirtySessionRecovery(
                markerStore = store,
                ports =
                    object : DirtySessionRecoveryPorts {
                        override fun isSessionBusy(): Boolean = false

                        override fun findReachableSocketFactory(host: String): (() -> Socket)? =
                            error("Recovery must not inspect the network")

                        override fun runRecoveryTeardown(
                            record: ActiveSessionRecord,
                            socketFactory: () -> Socket,
                            isCancelled: () -> Boolean,
                            onSocketOpen: (Socket) -> Unit,
                            onSocketClose: (Socket) -> Unit,
                        ): Boolean = error("Recovery must not start teardown")

                        override fun runBackground(
                            name: String,
                            task: () -> Unit,
                        ) {
                            backgroundTasks.incrementAndGet()
                        }

                        override fun log(message: String) {
                            logs += message
                        }
                    },
            )

        recovery.cancel()

        assertFalse(recovery.inspectAndRecoverOnce())
        assertTrue(store.consumeIfDirty() != null)
        assertEquals(0, backgroundTasks.get())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun dirtyRecoveryOnlySelectsTheScopedWifiInterfaceForLinkLocalReceivers() {
        assertTrue(
            DirtySessionRecovery.matchesWifiNetworkHost(
                host = "fe80::1234%wlan0",
                interfaceName = "wlan0",
                interfaceIndex = 12,
                localIpv4 = null,
                localIpv6 = listOf("fe80::abcd%wlan0"),
            ),
        )
        assertTrue(
            DirtySessionRecovery.matchesWifiNetworkHost(
                host = "fe80::1234%12",
                interfaceName = "wlan0",
                interfaceIndex = 12,
                localIpv4 = null,
                localIpv6 = listOf("fe80::abcd%wlan0"),
            ),
        )
        assertFalse(
            DirtySessionRecovery.matchesWifiNetworkHost(
                host = "fe80::1234%wlan0",
                interfaceName = "ap0",
                interfaceIndex = 15,
                localIpv4 = null,
                localIpv6 = listOf("fe80::abcd%ap0"),
            ),
        )
        assertFalse(
            DirtySessionRecovery.matchesWifiNetworkHost(
                host = "fe80::1234",
                interfaceName = "wlan0",
                interfaceIndex = 12,
                localIpv4 = null,
                localIpv6 = listOf("fe80::abcd%wlan0"),
            ),
        )
        assertFalse(
            DirtySessionRecovery.matchesWifiNetworkHost(
                host = "192.0.2.20",
                interfaceName = "wlan0",
                interfaceIndex = 12,
                localIpv4 = null,
                localIpv6 = listOf("fe80::abcd%wlan0"),
            ),
        )
    }

    @Test
    fun recoversEncryptedSessionWithPairVerifyAndTeardownOnce() = encryptedRecovery(deferred = false)

    @Test
    fun reconnectAfterSwipeVerifiesSavedKeyAndTearsDownOnceOnBoundSocket() = encryptedRecovery(deferred = true)

    private fun encryptedRecovery(deferred: Boolean) {
        val controllerKeys = AirPlayCrypto.ed25519Generate()
        val controllerIdentity = ControllerIdentity("ctrl-id", controllerKeys.privateKey, controllerKeys.publicKey)
        val receiverKeys = AirPlayCrypto.ed25519Generate()
        val receiverPairingId = "receiver-id"

        val executor = Executors.newCachedThreadPool()
        val receivedMethods = Collections.synchronizedList(mutableListOf<String>())
        val teardownDone = CountDownLatch(1)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val serverFuture =
                executor.submit {
                    server.accept().use { peer ->
                        peer.soTimeout = 5_000
                        val input = peer.getInputStream()
                        val output = peer.getOutputStream()

                        var pvClientEphemeral = ByteArray(0)
                        var pvServerEphemeral = ByteArray(0)
                        var pvShared = ByteArray(0)
                        var pvEncKey = ByteArray(0)
                        var controlCipher: ControlCipher? = null
                        val framer = RtspFramer()
                        var cipherPending = ByteArray(0)
                        val buf = ByteArray(4096)

                        while (true) {
                            val count = input.read(buf)
                            if (count < 0) break
                            val chunk = buf.copyOf(count)
                            val data =
                                if (controlCipher == null) {
                                    chunk
                                } else {
                                    cipherPending += chunk
                                    val dec = controlCipher.decrypt(cipherPending)
                                    cipherPending = dec.rest
                                    dec.data
                                }
                            if (data.isEmpty()) continue
                            for (msg in framer.offer(data)) {
                                val method = msg.firstLine.substringBefore(' ')
                                val path = msg.firstLine.substringAfter(' ').substringBefore(' ')
                                val cseq =
                                    Regex("CSeq:\\s*(\\d+)", RegexOption.IGNORE_CASE)
                                        .find(msg.head)
                                        ?.groupValues
                                        ?.get(1) ?: "1"
                                receivedMethods += "$method $path"

                                if (method == "POST" && path == "/pair-verify") {
                                    val tlv = Tlv8.decode(msg.body)
                                    val state = tlv[Tlv8.TYPE_STATE]?.firstOrNull()?.toInt() ?: 0
                                    val respBody =
                                        if (state == 1) {
                                            pvClientEphemeral = tlv[Tlv8.TYPE_PUBLIC_KEY]!!
                                            val eph = AirPlayCrypto.x25519Generate()
                                            pvServerEphemeral = eph.publicKey
                                            pvShared = AirPlayCrypto.x25519Shared(eph.privateKey, pvClientEphemeral)
                                            pvEncKey =
                                                AirPlayCrypto.hkdfSha512(
                                                    pvShared,
                                                    "Pair-Verify-Encrypt-Salt".toByteArray(),
                                                    "Pair-Verify-Encrypt-Info".toByteArray(),
                                                )
                                            val accessoryId = receiverPairingId.toByteArray(Charsets.UTF_8)
                                            val sig =
                                                AirPlayCrypto.ed25519Sign(
                                                    receiverKeys.privateKey,
                                                    pvServerEphemeral + accessoryId + pvClientEphemeral,
                                                )
                                            val sub =
                                                Tlv8.encode(
                                                    listOf(
                                                        Tlv8.Item(Tlv8.TYPE_IDENTIFIER, accessoryId),
                                                        Tlv8.Item(Tlv8.TYPE_SIGNATURE, sig),
                                                    ),
                                                )
                                            Tlv8.encode(
                                                listOf(
                                                    Tlv8.Item(Tlv8.TYPE_STATE, byteArrayOf(2)),
                                                    Tlv8.Item(Tlv8.TYPE_PUBLIC_KEY, pvServerEphemeral),
                                                    Tlv8.Item(
                                                        Tlv8.TYPE_ENCRYPTED_DATA,
                                                        AirPlayCrypto.chachaSeal(pvEncKey, AirPlayCrypto.nonceLabel("PV-Msg02"), sub),
                                                    ),
                                                ),
                                            )
                                        } else {
                                            val inner =
                                                Tlv8.decode(
                                                    AirPlayCrypto.chachaOpen(
                                                        pvEncKey,
                                                        AirPlayCrypto.nonceLabel("PV-Msg03"),
                                                        tlv[Tlv8.TYPE_ENCRYPTED_DATA]!!,
                                                    ),
                                                )
                                            val cId = inner[Tlv8.TYPE_IDENTIFIER]!!
                                            val cSig = inner[Tlv8.TYPE_SIGNATURE]!!
                                            assertTrue(
                                                AirPlayCrypto.ed25519Verify(
                                                    controllerIdentity.publicKey,
                                                    pvClientEphemeral + cId + pvServerEphemeral,
                                                    cSig,
                                                ),
                                            )
                                            val readKey =
                                                AirPlayCrypto.hkdfSha512(
                                                    pvShared,
                                                    "Control-Salt".toByteArray(),
                                                    "Control-Write-Encryption-Key".toByteArray(),
                                                )
                                            val writeKey =
                                                AirPlayCrypto.hkdfSha512(
                                                    pvShared,
                                                    "Control-Salt".toByteArray(),
                                                    "Control-Read-Encryption-Key".toByteArray(),
                                                )
                                            controlCipher = ControlCipher(readKey, writeKey)
                                            framer.reset()
                                            Tlv8.encode(listOf(Tlv8.Item(Tlv8.TYPE_STATE, byteArrayOf(4))))
                                        }
                                    val rawResp =
                                        (
                                            "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n" +
                                                "Content-Type: application/pairing+tlv8\r\n" +
                                                "Content-Length: ${respBody.size}\r\n\r\n"
                                        ).toByteArray(Charsets.US_ASCII) + respBody
                                    output.write(rawResp)
                                    output.flush()
                                } else if (method == "TEARDOWN") {
                                    val rawResp =
                                        "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nContent-Length: 0\r\n\r\n"
                                            .toByteArray(Charsets.US_ASCII)
                                    output.write(controlCipher!!.encrypt(rawResp))
                                    output.flush()
                                    teardownDone.countDown()
                                    return@use
                                }
                            }
                        }
                    }
                }

            val backing = InMemoryBacking()
            val store = ActiveSessionMarkerStore(backing)
            store.markActive(
                peerBtAddress = "AA:BB:CC:DD:EE:FF",
                receiverHost = "127.0.0.1",
                receiverPort = server.localPort,
                pairingId = receiverPairingId,
                receiverPairingId = receiverPairingId,
                receiverPublicKeyBase64 = Base64.getEncoder().encodeToString(receiverKeys.publicKey),
                controlEncrypted = true,
            )

            val logs = Collections.synchronizedList(mutableListOf<String>())
            val recovery =
                DirtySessionRecovery(
                    markerStore = store,
                    ports =
                        object : DirtySessionRecoveryPorts {
                            override fun isSessionBusy(): Boolean = false

                            override fun findReachableSocketFactory(host: String): (() -> Socket)? = if (deferred) null else ({ Socket() })

                            override fun runRecoveryTeardown(
                                record: ActiveSessionRecord,
                                socketFactory: () -> Socket,
                                isCancelled: () -> Boolean,
                                onSocketOpen: (Socket) -> Unit,
                                onSocketClose: (Socket) -> Unit,
                            ): Boolean =
                                AirPlayRecoveryTeardown.run(
                                    target =
                                        AirPlayRecoveryTeardown.Target(
                                            host = record.receiverHost!!,
                                            port = record.receiverPort,
                                            controlEncrypted = record.controlEncrypted,
                                            receiverPairingId = record.receiverPairingId,
                                            receiverPublicKey =
                                                record.receiverPublicKeyBase64?.let { Base64.getDecoder().decode(it) },
                                        ),
                                    identity = controllerIdentity,
                                    socketFactory = socketFactory,
                                    isCancelled = isCancelled,
                                    onSocketOpen = onSocketOpen,
                                    onSocketClose = onSocketClose,
                                    log = { logs += it },
                                )

                            override fun runBackground(
                                name: String,
                                task: () -> Unit,
                            ) {
                                if (deferred) task() else executor.execute(task)
                            }

                            override fun log(message: String) {
                                logs += message
                            }
                        },
                )

            assertTrue(recovery.inspectAndRecoverOnce())
            // Marker must be cleared synchronously on inspection so recovery never loops.
            assertNull(store.consumeIfDirty())
            // Repeated call in same or new instance must be a no-op.
            assertFalse(recovery.inspectAndRecoverOnce())

            if (deferred) {
                assertTrue(logs.any { it.contains("待同一车机入网后核验") })
                recovery.cancel()
                repeat(2) {
                    recovery.recoverBeforePairing(
                        RealAttemptScope("bound", null),
                        endpoint(host = "127.0.0.1", port = server.localPort),
                        "aa:bb:cc:dd:ee:ff",
                        { Socket() },
                        { true },
                    )
                }
                assertEquals(1, logs.count { it.contains("延迟 TEARDOWN 已确认") })
            }
            assertTrue(teardownDone.await(5, TimeUnit.SECONDS))
            serverFuture.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("POST /pair-verify", "POST /pair-verify", "TEARDOWN /"), receivedMethods)
            assertTrue(logs.any { it.startsWith("SESSION: 检测到上次会话异常退出（未完成 TEARDOWN）") })
            assertTrue(logs.none { it.contains("AA:BB:CC:DD:EE:FF") || it.contains("127.0.0.1") })
        }
        executor.shutdownNow()
    }

    @Test
    fun cancelsInFlightRecoveryImmediatelyWhenNewConnectionStarts() {
        val executor = Executors.newCachedThreadPool()
        val serverAccepted = CountDownLatch(1)
        val workerFinished = CountDownLatch(1)
        val receivedMethods = Collections.synchronizedList(mutableListOf<String>())

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            executor.submit {
                server.accept().use { peer ->
                    serverAccepted.countDown()
                    // Hold connection open without replying so recovery blocks in read().
                    val buf = ByteArray(1024)
                    while (peer.getInputStream().read(buf) >= 0) {
                        // wait until client closes socket on cancel()
                    }
                }
            }

            val backing = InMemoryBacking()
            val store = ActiveSessionMarkerStore(backing)
            store.markActive(
                peerBtAddress = "AA:BB:CC:DD:EE:FF",
                receiverHost = "127.0.0.1",
                receiverPort = server.localPort,
                pairingId = "pid",
                controlEncrypted = false,
            )

            val recovery =
                DirtySessionRecovery(
                    markerStore = store,
                    ports =
                        object : DirtySessionRecoveryPorts {
                            override fun isSessionBusy(): Boolean = false

                            override fun findReachableSocketFactory(host: String): (() -> Socket) = { Socket() }

                            override fun runRecoveryTeardown(
                                record: ActiveSessionRecord,
                                socketFactory: () -> Socket,
                                isCancelled: () -> Boolean,
                                onSocketOpen: (Socket) -> Unit,
                                onSocketClose: (Socket) -> Unit,
                            ): Boolean =
                                AirPlayRecoveryTeardown.run(
                                    target =
                                        AirPlayRecoveryTeardown.Target(
                                            host = record.receiverHost!!,
                                            port = record.receiverPort,
                                            controlEncrypted = false,
                                        ),
                                    identity = null,
                                    socketFactory = socketFactory,
                                    ioTimeoutMs = 5_000,
                                    isCancelled = isCancelled,
                                    onSocketOpen = onSocketOpen,
                                    onSocketClose = onSocketClose,
                                )

                            override fun runBackground(
                                name: String,
                                task: () -> Unit,
                            ) {
                                executor.execute {
                                    try {
                                        task()
                                    } finally {
                                        workerFinished.countDown()
                                    }
                                }
                            }

                            override fun log(message: String) {}
                        },
                )

            assertTrue(recovery.inspectAndRecoverOnce())
            assertTrue(serverAccepted.await(2, TimeUnit.SECONDS))

            // User clicks Connect -> cancel() must abort in-flight recovery immediately.
            recovery.cancel()
            assertTrue("Cancelled recovery must unblock promptly", workerFinished.await(1, TimeUnit.SECONDS))
            assertTrue(receivedMethods.isEmpty())
        }
        executor.shutdownNow()
    }

    @Test
    fun skipsNetworkTeardownWhenHostIsNotOnActiveWifi() {
        val backing = InMemoryBacking()
        val store = ActiveSessionMarkerStore(backing)
        store.markActive(
            peerBtAddress = "AA:BB:CC:DD:EE:FF",
            receiverHost = "172.16.2.1",
            receiverPort = 7000,
            pairingId = "pid",
        )
        val teardownCalls = AtomicInteger(0)
        val logs = mutableListOf<String>()
        val recovery =
            DirtySessionRecovery(
                markerStore = store,
                ports =
                    object : DirtySessionRecoveryPorts {
                        override fun isSessionBusy(): Boolean = false

                        override fun findReachableSocketFactory(host: String): (() -> Socket)? = null

                        override fun runRecoveryTeardown(
                            record: ActiveSessionRecord,
                            socketFactory: () -> Socket,
                            isCancelled: () -> Boolean,
                            onSocketOpen: (Socket) -> Unit,
                            onSocketClose: (Socket) -> Unit,
                        ): Boolean {
                            teardownCalls.incrementAndGet()
                            return true
                        }

                        override fun runBackground(
                            name: String,
                            task: () -> Unit,
                        ) = task()

                        override fun log(message: String) {
                            logs += message
                        }
                    },
            )

        assertTrue(recovery.inspectAndRecoverOnce())
        assertEquals(0, teardownCalls.get())
        assertNull(store.consumeIfDirty())
        assertTrue(logs.any { it.contains("跳过后台恢复 TEARDOWN") })
    }

    private companion object {
        fun endpoint(
            host: String = "192.168.1.1",
            port: Int = 7000,
            peer: String? = null,
            signals: ReceiverProfile.Signals = ReceiverProfile.Signals(),
        ) = Iap2SenderSession.CarPlayEndpoint(
            ssid = "test",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = port,
            deviceIdentifier = null,
            publicKey = null,
            sourceVersion = null,
            ipAddresses = listOf(host),
            receiverSignals = signals,
            peerAddress = peer,
        )
    }

    private class Fixture(
        peer: String? = null,
        encrypted: Boolean = true,
        key: String? = Base64.getEncoder().encodeToString(ByteArray(32)),
        timeout: Long = 2500,
        host: String = "192.168.1.1",
    ) : DirtySessionRecoveryPorts {
        val backing = InMemoryBacking()
        val store = ActiveSessionMarkerStore(backing)
        val recovery = DirtySessionRecovery(store, this, recoveryBudgetMs = timeout)
        val scope = RealAttemptScope("bound", null)
        val logs = mutableListOf<String>()
        var calls = 0
        var reachable = false
        var queued: (() -> Unit)? = null
        var onOpen: (Socket) -> Unit = {}

        init {
            store.markActive(
                peerBtAddress = peer,
                receiverHost = host,
                receiverPort = 7000,
                pairingId = "test",
                receiverPublicKeyBase64 = key,
                controlEncrypted = encrypted,
            )
        }

        override fun isSessionBusy() = false

        override fun findReachableSocketFactory(host: String): (() -> Socket)? = if (reachable) ({ Socket() }) else null

        override fun runRecoveryTeardown(
            record: ActiveSessionRecord,
            socketFactory: () -> Socket,
            isCancelled: () -> Boolean,
            onSocketOpen: (Socket) -> Unit,
            onSocketClose: (Socket) -> Unit,
        ): Boolean {
            calls++
            socketFactory().use {
                onSocketOpen(it)
                onOpen(it)
                onSocketClose(it)
            }
            return !isCancelled()
        }

        override fun runBackground(
            name: String,
            task: () -> Unit,
        ) {
            queued = task
        }

        override fun log(message: String) {
            logs += message
        }

        fun join(
            target: Iap2SenderSession.CarPlayEndpoint = endpoint(),
            bound: Boolean = true,
        ) = recovery.recoverBeforePairing(scope, target, null, { Socket() }, { bound })
    }

    @Test
    fun deferredRecoveryMatchesNormalizedLinkLocalIpv6Scope() {
        val f = Fixture(host = "fe80::1%3")
        f.join(endpoint(host = "fe80::1%wlan0"))
        assertEquals(1, f.calls)
        assertTrue(f.logs.none { it.contains("延迟恢复跳过") })
    }

    @Test
    fun cancelingInFlightBackgroundRecoveryHandsRecordToDeferredPath() {
        val f = Fixture()
        f.reachable = true
        f.onOpen = { f.recovery.cancel() }
        assertTrue(f.recovery.inspectAndRecoverOnce())
        f.queued!!.invoke()
        assertEquals(1, f.calls)
        assertTrue(f.logs.none { it.contains("延迟 TEARDOWN 已确认") })
        f.onOpen = {}
        f.join()
        assertEquals(2, f.calls)
        assertTrue(f.logs.any { it.contains("延迟 TEARDOWN 已确认") })
        f.join()
        assertEquals(2, f.calls)
    }

    @Test
    fun unknownAndOtherReceiversCanRecoverWhenConnectWinsTheStartupRace() {
        val receivers =
            listOf(
                endpoint(),
                endpoint(peer = "12:34:56:78:90:AB", signals = ReceiverProfile.Signals(manufacturer = "BMW", model = "MGU-44")),
                endpoint(peer = "12:34:56:78:90:CD", signals = ReceiverProfile.Signals(manufacturer = "GWM", model = "ORA ES11")),
            )
        for (receiver in receivers) {
            val f = Fixture(receiver.peerAddress)
            f.recovery.cancel()
            assertFalse(f.recovery.inspectAndRecoverOnce())
            f.join(receiver)
            f.join(receiver)
            assertEquals(1, f.calls)
            assertNull(f.store.consumeIfDirty())
        }
    }

    @Test
    fun backgroundAndBoundAttemptCannotBothOwnRecovery() {
        for (backgroundFirst in listOf(true, false)) {
            val f = Fixture()
            f.reachable = true
            assertTrue(f.recovery.inspectAndRecoverOnce())
            if (backgroundFirst) f.queued!!.invoke()
            f.recovery.cancel()
            f.join()
            if (!backgroundFirst) f.queued!!.invoke()
            assertEquals(1, f.calls)
        }
    }

    @Test
    fun noRecoveryForCleanMismatchedUntrustedOrInactiveAttempts() {
        val cases =
            listOf(
                Fixture().apply {
                    store.clear()
                    join()
                },
                Fixture(peer = "car-A").apply { join(endpoint(peer = "car-B")) },
                Fixture().apply { join(endpoint(host = "192.168.1.2")) },
                Fixture().apply { join(endpoint(port = 7001)) },
                Fixture().apply { join(endpoint().copy(portIsFallback = true)) },
                Fixture(encrypted = false).apply { join() },
                Fixture(key = null).apply { join() },
                Fixture(key = "invalid!").apply { join() },
                Fixture().apply {
                    scope.supersede()
                    join()
                },
                Fixture().apply { join(bound = false) },
                Fixture().apply {
                    recovery.inspectAndRecoverOnce()
                    recovery.discardPending()
                    join()
                },
            )
        cases.forEach { assertEquals(0, it.calls) }
    }

    @Test
    fun confirmedNewSessionCannotBeConsumedAsRecoveryTarget() {
        val f = Fixture()
        f.recovery.cancel()
        f.recovery.discardPending()
        f.store.markActive(
            peerBtAddress = null,
            receiverHost = "192.168.1.1",
            receiverPort = 7000,
            pairingId = "new-session",
            receiverPublicKeyBase64 = Base64.getEncoder().encodeToString(ByteArray(32)),
        )
        f.join()
        assertEquals(0, f.calls)
        assertEquals("new-session", f.store.peek()?.pairingId)
    }

    @Test
    fun cancellationClosesOnlyOldSocketAndDoesNotRetry() {
        val f = Fixture()
        f.onOpen = {
            f.scope.supersede()
            assertTrue(it.isClosed)
        }
        f.join()
        assertEquals(1, f.calls)
        assertTrue(f.logs.none { it.contains("已确认") })
    }

    @Test
    fun watchdogClosesStalledRecoveryAndFailureDoesNotBlockNextPairing() {
        val f = Fixture(timeout = 100)
        f.onOpen = {
            val start = System.nanoTime()
            while (!it.isClosed && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3)) Thread.sleep(10)
            assertTrue(it.isClosed)
        }
        f.join()
        f.join()
        assertEquals(1, f.calls)
        assertTrue(f.logs.any { it.contains("延迟 TEARDOWN 超时") })
        val broken = Fixture()
        broken.onOpen = { throw java.io.IOException("receiver unavailable") }
        broken.join()
        broken.join()
        assertEquals(1, broken.calls)
        assertTrue(broken.logs.any { it.contains("继续正常配对") })
    }
}
