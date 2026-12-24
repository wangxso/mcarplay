package com.mcarplay.app.session

import android.app.Application
import android.content.Context
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.airplay.ModeArbiter
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarWithVideoNegotiation
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.compat.ScreenReturnStrategy
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.compat.VehiclePresetRuntime
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Slice 2 (`AttemptMediaStartup`) 单元测试：真实回环下的 RECORD/SETUP/dataPort/隧道/视频/音频顺序与异常分支。 */
@RunWith(RobolectricTestRunner::class)
class AttemptMediaStartupTest {
    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val observation = ReceiverObservation(binding = "media-startup-binding", epoch = 5, session = 7)

    @Test
    fun startExecutesRecordScreenSetupDataPortTunnelRecoveryVideoAndInitialAudioInOrder() {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val videoServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val tunnelServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val client =
            connectedClient(peer.port) { line ->
                if (line.contains("hidSetInputMode")) {
                    events += "HID_SET_INPUT_MODE"
                }
            }
        val acceptedSockets = mutableListOf<java.net.Socket>()
        val peerMethods = mutableListOf<String>()
        val createdSender = AtomicReference<VideoSender?>()
        val dataPortAccepted = CountDownLatch(1)
        val executor = Executors.newCachedThreadPool()

        try {
            peer.reply = { request ->
                peerMethods += request.method
                when {
                    request.method == "RECORD" -> {
                        events += "RTSP_RECORD"
                        request.respond(200)
                    }

                    request.method == "POST" && request.path == "/command" -> {
                        val plist = BinaryPlist.parse(request.body) as? Map<*, *>
                        val type = plist?.get("type")?.toString()
                        events += "CMD_$type"
                        request.respond(200)
                    }

                    request.method == "SETUP" && request.path == "/" -> {
                        val plist = BinaryPlist.parse(request.body) as? Map<*, *>
                        val streams = plist?.get("streams") as? List<*>
                        val streamType = (streams?.firstOrNull() as? Map<*, *>)?.get("type") as? Number
                        when (streamType?.toLong()) {
                            110L -> {
                                events += "SETUP_SCREEN"
                                request.respond(
                                    200,
                                    BinaryPlist.encode(
                                        mapOf("streams" to listOf(mapOf("type" to 110L, "dataPort" to videoServer.localPort.toLong()))),
                                    ),
                                )
                            }

                            130L -> {
                                // 数据口由独立 accept 线程记录；隧道 SETUP 前等待该事件，
                                // 避免断言依赖两个线程的调度先后（CI 偶发顺序错位）。
                                dataPortAccepted.await(5, TimeUnit.SECONDS)
                                events += "SETUP_TUNNEL"
                                request.respond(
                                    200,
                                    BinaryPlist.encode(
                                        mapOf("streams" to listOf(mapOf("type" to 130L, "dataPort" to tunnelServer.localPort.toLong()))),
                                    ),
                                )
                            }

                            else -> request.respond(400)
                        }
                    }

                    else -> request.respond(200)
                }
            }

            executor.execute {
                runCatching {
                    val s = videoServer.accept()
                    synchronized(acceptedSockets) { acceptedSockets += s }
                    events += "DATA_PORT_ACCEPTED"
                    dataPortAccepted.countDown()
                }
            }
            executor.execute {
                runCatching {
                    val s = tunnelServer.accept()
                    synchronized(acceptedSockets) { acceptedSockets += s }
                    events += "TUNNEL_ACCEPTED"
                }
            }

            val scope = RealAttemptScope("startup-order", observation)
            val attempt = Attempt(input(), scope)
            val setup =
                setup(
                    hidDeviceUuids = listOf("0", "1"),
                )
            val prepared = PreparedAttempt(client, setup, ByteArray(32) { 9 })
            val port =
                FakeStartupPort(
                    events = events,
                    context = context,
                    onNewScreenSender = { sender -> createdSender.set(sender) },
                )

            val started =
                executor
                    .submit(
                        Callable {
                            client.reconnect() && AttemptMediaStartup().start(attempt, prepared, port)
                        },
                    ).get(5, TimeUnit.SECONDS)

            assertTrue(started)
            assertEquals(1, peerMethods.count { it == "RECORD" })
            val expectedOrder =
                listOf(
                    "wireEvents",
                    "RTSP_RECORD",
                    "CMD_modesChanged",
                    "HID_SET_INPUT_MODE",
                    "SETUP_SCREEN",
                    "buildScreenPlan",
                    "createScreenSender",
                    "DATA_PORT_ACCEPTED",
                    "SETUP_TUNNEL",
                    "markCarWithStage",
                    "claimCarLife",
                    "installScreenRecovery",
                    "onCarWithVideoStarted",
                    "onVideoReady",
                    "startCarLife",
                    "startInitialAudio",
                )
            var cursor = -1
            expectedOrder.forEach { marker ->
                val at = events.indexOf(marker)
                assertTrue("顺序缺失或错位 $marker in $events", at > cursor)
                cursor = at
            }
        } finally {
            createdSender.get()?.stop()
            client.close()
            synchronized(acceptedSockets) { acceptedSockets.forEach { runCatching { it.close() } } }
            videoServer.close()
            tunnelServer.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun startAbortsOnUnconfirmedRecordWithoutStartingScreenOrAudio() {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val client = connectedClient(peer.port)
        val events = mutableListOf<String>()
        val executor = Executors.newSingleThreadExecutor()

        try {
            peer.reply = { request ->
                if (request.method == "RECORD") {
                    request.respond(500)
                } else {
                    request.respond(200)
                }
            }
            val scope = RealAttemptScope("startup-record-fail", observation)
            val attempt = Attempt(input(), scope)
            val prepared = PreparedAttempt(client, setup(), ByteArray(32))
            val port = FakeStartupPort(events = events, context = context, currentClient = { it === client })

            val started =
                executor
                    .submit(
                        Callable {
                            client.reconnect() && AttemptMediaStartup().start(attempt, prepared, port)
                        },
                    ).get(5, TimeUnit.SECONDS)

            assertFalse(started)
            assertTrue(port.logs.any { it.contains("AIRPLAY: RECORD 未确认——结束本轮，不启动视频或音频") })
            assertTrue(events.contains("onRecordUnconfirmed"))
            assertEquals(listOf(DiagnosticCode.SETUP_FAILED), port.failedCodes)
            assertFalse(events.contains("buildScreenPlan"))
            assertFalse(events.contains("startInitialAudio"))
        } finally {
            client.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun startAbortsWhenDataPortFailsBeforeIapTunnelAndVideo() {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val closedSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val unreachablePort = closedSocket.localPort
        closedSocket.close()
        val client = connectedClient(peer.port)
        val events = mutableListOf<String>()
        val peerMethods = mutableListOf<String>()
        val createdSender = AtomicReference<VideoSender?>()
        val executor = Executors.newSingleThreadExecutor()

        try {
            peer.reply = { request ->
                peerMethods += request.method
                when {
                    request.method == "SETUP" && request.path == "/" -> {
                        val plist = BinaryPlist.parse(request.body) as? Map<*, *>
                        val streams = plist?.get("streams") as? List<*>
                        val streamType = (streams?.firstOrNull() as? Map<*, *>)?.get("type") as? Number
                        if (streamType?.toLong() == 110L) {
                            request.respond(
                                200,
                                BinaryPlist.encode(
                                    mapOf("streams" to listOf(mapOf("type" to 110L, "dataPort" to unreachablePort.toLong()))),
                                ),
                            )
                        } else {
                            events += "UNEXPECTED_TUNNEL_SETUP"
                            request.respond(400)
                        }
                    }

                    else -> request.respond(200)
                }
            }
            val scope = RealAttemptScope("startup-dataport-fail", observation)
            val attempt = Attempt(input(), scope)
            val prepared = PreparedAttempt(client, setup(), ByteArray(32))
            val port =
                FakeStartupPort(
                    events = events,
                    context = context,
                    onNewScreenSender = { createdSender.set(it) },
                )

            val started =
                executor
                    .submit(
                        Callable {
                            client.reconnect() && AttemptMediaStartup().start(attempt, prepared, port)
                        },
                    ).get(5, TimeUnit.SECONDS)

            assertFalse(started)
            assertEquals(listOf(DiagnosticCode.SETUP_FAILED), port.failedCodes)
            assertFalse(events.contains("UNEXPECTED_TUNNEL_SETUP"))
            assertFalse(events.contains("installScreenRecovery"))
            assertFalse(events.contains("markCarWithStage"))
            assertFalse(events.contains("startInitialAudio"))
        } finally {
            createdSender.get()?.stop()
            client.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun startHandlesCarWithBusyAndAudioUnavailableDiagnostics() {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val videoServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val acceptedSockets = mutableListOf<java.net.Socket>()
        val busyClient = connectedClient(peer.port)
        val audioDiagClient = connectedClient(peer.port)
        val executor = Executors.newCachedThreadPool()
        val senders = mutableListOf<VideoSender>()

        try {
            peer.reply = { request ->
                when {
                    request.method == "SETUP" && request.path == "/" ->
                        request.respond(
                            200,
                            BinaryPlist.encode(
                                mapOf("streams" to listOf(mapOf("type" to 110L, "dataPort" to videoServer.localPort.toLong()))),
                            ),
                        )

                    else -> request.respond(200)
                }
            }
            executor.execute {
                while (!videoServer.isClosed) {
                    val s = runCatching { videoServer.accept() }.getOrNull() ?: break
                    synchronized(acceptedSockets) { acceptedSockets += s }
                }
            }

            val busyEvents = mutableListOf<String>()
            val busyPort =
                FakeStartupPort(
                    events = busyEvents,
                    context = context,
                    claimCarLifeResult = false,
                    onNewScreenSender = { senders += it },
                )
            val busyStarted =
                executor
                    .submit(
                        Callable {
                            busyClient.reconnect() &&
                                AttemptMediaStartup().start(
                                    Attempt(input(), RealAttemptScope("startup-busy", observation)),
                                    PreparedAttempt(busyClient, setup(), null),
                                    busyPort,
                                )
                        },
                    ).get(5, TimeUnit.SECONDS)

            assertFalse(busyStarted)
            assertTrue(busyPort.logs.any { it.contains("MODE: CarWith 自检正在占用 CarWith") })
            assertEquals(listOf(false), busyPort.carWithFailedClaimed)
            assertFalse(busyEvents.contains("startInitialAudio"))

            audioDiagClient.modes.applyInitial(null)
            val diagEvents = mutableListOf<String>()
            val diagPort =
                FakeStartupPort(
                    events = diagEvents,
                    context = context,
                    audioStartedResult = false,
                    audioEnabledResult = true,
                    onNewScreenSender = { senders += it },
                )
            val diagStarted =
                executor
                    .submit(
                        Callable {
                            audioDiagClient.reconnect() &&
                                AttemptMediaStartup().start(
                                    Attempt(input(), RealAttemptScope("startup-audio-diag", observation)),
                                    PreparedAttempt(audioDiagClient, setup(), null),
                                    diagPort,
                                )
                        },
                    ).get(5, TimeUnit.SECONDS)

            assertTrue(diagStarted)
            assertEquals(1, diagPort.audioUnavailableCount)
        } finally {
            senders.forEach { it.stop() }
            busyClient.close()
            audioDiagClient.close()
            synchronized(acceptedSockets) { acceptedSockets.forEach { runCatching { it.close() } } }
            videoServer.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun startSupportsDashboardVideoPathAndStopsOnDashboardFailure() {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val videoServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val acceptedSockets = mutableListOf<java.net.Socket>()
        val failClient = connectedClient(peer.port)
        val okClient = connectedClient(peer.port)
        val executor = Executors.newCachedThreadPool()
        val senders = mutableListOf<VideoSender>()

        try {
            peer.reply = { request ->
                when {
                    request.method == "SETUP" && request.path == "/" ->
                        request.respond(
                            200,
                            BinaryPlist.encode(
                                mapOf("streams" to listOf(mapOf("type" to 110L, "dataPort" to videoServer.localPort.toLong()))),
                            ),
                        )

                    else -> request.respond(200)
                }
            }
            executor.execute {
                while (!videoServer.isClosed) {
                    val s = runCatching { videoServer.accept() }.getOrNull() ?: break
                    synchronized(acceptedSockets) { acceptedSockets += s }
                }
            }

            val failEvents = mutableListOf<String>()
            val failPort =
                FakeStartupPort(
                    events = failEvents,
                    context = context,
                    useDashboard = true,
                    dashboardStartResult = false,
                    onNewScreenSender = { senders += it },
                )
            val failStarted =
                executor
                    .submit(
                        Callable {
                            failClient.reconnect() &&
                                AttemptMediaStartup().start(
                                    Attempt(input(), RealAttemptScope("startup-dash-fail", observation)),
                                    PreparedAttempt(failClient, setup(), null),
                                    failPort,
                                )
                        },
                    ).get(5, TimeUnit.SECONDS)

            assertFalse(failStarted)
            assertTrue(failEvents.contains("startDashboardVideo"))
            assertFalse(failEvents.contains("markCarWithStage"))
            assertFalse(failEvents.contains("startInitialAudio"))

            val okEvents = mutableListOf<String>()
            val okPort =
                FakeStartupPort(
                    events = okEvents,
                    context = context,
                    useDashboard = true,
                    dashboardStartResult = true,
                    onNewScreenSender = { senders += it },
                )
            val okStarted =
                executor
                    .submit(
                        Callable {
                            okClient.reconnect() &&
                                AttemptMediaStartup().start(
                                    Attempt(input(), RealAttemptScope("startup-dash-ok", observation)),
                                    PreparedAttempt(okClient, setup(), null),
                                    okPort,
                                )
                        },
                    ).get(5, TimeUnit.SECONDS)

            assertTrue(okStarted)
            assertTrue(okEvents.contains("startDashboardVideo"))
            assertTrue(okEvents.contains("startInitialAudio"))
            assertFalse(okEvents.contains("markCarWithStage"))
        } finally {
            senders.forEach { it.stop() }
            failClient.close()
            okClient.close()
            synchronized(acceptedSockets) { acceptedSockets.forEach { runCatching { it.close() } } }
            videoServer.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun startNormalizesNoRebuildBeforeInstallingScreenRecovery() {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val videoServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val tunnelServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val acceptedSockets = mutableListOf<java.net.Socket>()
        val client = connectedClient(peer.port)
        val executor = Executors.newCachedThreadPool()
        val senders = mutableListOf<VideoSender>()

        try {
            peer.reply = { request ->
                when {
                    request.method == "SETUP" && request.path == "/" -> {
                        val plist = BinaryPlist.parse(request.body) as? Map<*, *>
                        val streamType =
                            ((plist?.get("streams") as? List<*>)?.firstOrNull() as? Map<*, *>)
                                ?.get("type") as? Number
                        val dataPort =
                            when (streamType?.toLong()) {
                                110L -> videoServer.localPort
                                130L -> tunnelServer.localPort
                                else -> null
                            }
                        if (dataPort == null) {
                            request.respond(400)
                        } else {
                            request.respond(
                                200,
                                BinaryPlist.encode(
                                    mapOf(
                                        "streams" to
                                            listOf(
                                                mapOf("type" to streamType!!.toLong(), "dataPort" to dataPort.toLong()),
                                            ),
                                    ),
                                ),
                            )
                        }
                    }

                    else -> request.respond(200)
                }
            }
            executor.execute {
                while (!videoServer.isClosed) {
                    val socket = runCatching { videoServer.accept() }.getOrNull() ?: break
                    synchronized(acceptedSockets) { acceptedSockets += socket }
                }
            }
            executor.execute {
                while (!tunnelServer.isClosed) {
                    val socket = runCatching { tunnelServer.accept() }.getOrNull() ?: break
                    synchronized(acceptedSockets) { acceptedSockets += socket }
                }
            }

            val policy =
                ReceiverCompatibility
                    .resolve(ReceiverProfile.Signals())
                    .copy(
                        screenReturn = ScreenReturnStrategy.NO_REBUILD,
                        rebuildScreenOnResourceReturn = true,
                    )
            val port =
                FakeStartupPort(
                    events = mutableListOf(),
                    context = context,
                    screenPolicyOverride = policy,
                    onNewScreenSender = { senders += it },
                )

            val started =
                executor
                    .submit(
                        Callable {
                            client.reconnect() &&
                                AttemptMediaStartup().start(
                                    Attempt(input(), RealAttemptScope("startup-no-rebuild", observation)),
                                    PreparedAttempt(client, setup(), ByteArray(32)),
                                    port,
                                )
                        },
                    ).get(5, TimeUnit.SECONDS)

            assertTrue(started)
            assertEquals(ScreenReturnStrategy.NO_REBUILD, port.builtScreenPolicy?.screenReturn)
            assertFalse(port.installedRebuildOnResourceReturn ?: true)
        } finally {
            senders.forEach { it.stop() }
            client.close()
            synchronized(acceptedSockets) { acceptedSockets.forEach { runCatching { it.close() } } }
            videoServer.close()
            tunnelServer.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun startSuspendsRelinquishedScreenAfterSenderStartsAndKeepsCarWithAlive() {
        val previousPreset = VehiclePresetRuntime.current
        VehiclePresetRuntime.current = VehiclePreset.MERCEDES_MB_E
        val peer = AirPlayRecordLifecycleTest.Peer()
        val videoServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val acceptedSockets = mutableListOf<java.net.Socket>()
        val client = connectedClient(peer.port)
        val executor = Executors.newCachedThreadPool()
        val senders = mutableListOf<VideoSender>()
        val events = mutableListOf<String>()

        try {
            assertTrue(client.receiverCompatibility().rebuildScreenOnResourceReturn)
            peer.reply = { request ->
                if (request.method == "SETUP" && request.path == "/") {
                    request.respond(
                        200,
                        BinaryPlist.encode(
                            mapOf(
                                "streams" to
                                    listOf(
                                        mapOf("type" to 110L, "dataPort" to videoServer.localPort.toLong()),
                                    ),
                            ),
                        ),
                    )
                } else {
                    request.respond(200)
                }
            }
            executor.execute {
                while (!videoServer.isClosed) {
                    val socket = runCatching { videoServer.accept() }.getOrNull() ?: break
                    synchronized(acceptedSockets) { acceptedSockets += socket }
                }
            }
            val port =
                FakeStartupPort(
                    events = events,
                    context = context,
                    screenPolicyOverride = client.receiverCompatibility(),
                    onNewScreenSender = { senders += it },
                )

            val started =
                executor
                    .submit(
                        Callable {
                            client.reconnect() &&
                                run {
                                    client.modes.onChangeModes(
                                        mapOf(
                                            "resources" to
                                                listOf(
                                                    mapOf(
                                                        "resourceID" to 1L,
                                                        "transferType" to 1L,
                                                        "transferPriority" to 500L,
                                                        "takeConstraint" to 500L,
                                                    ),
                                                ),
                                        ),
                                    )
                                    AttemptMediaStartup().start(
                                        Attempt(input(), RealAttemptScope("startup-relinquished", observation)),
                                        PreparedAttempt(client, setup(), ByteArray(32)),
                                        port,
                                    )
                                }
                        },
                    ).get(5, TimeUnit.SECONDS)

            assertTrue(started)
            assertEquals(1, port.suspendCalls)
            assertTrue(events.indexOf("installScreenRecovery") in 0 until events.indexOf("suspendScreen"))
            assertTrue(events.indexOf("suspendScreen") < events.indexOf("startCarLife"))
            assertTrue(port.logs.any { it.contains("SCREEN: 媒体启动期间主屏已让出——等待归还后重建") })
        } finally {
            senders.forEach { it.stop() }
            client.close()
            synchronized(acceptedSockets) { acceptedSockets.forEach { runCatching { it.close() } } }
            videoServer.close()
            peer.close()
            executor.shutdownNow()
            VehiclePresetRuntime.current = previousPreset
        }
    }

    private data class StartupScreenRun(
        val started: Boolean,
        val suspendCalls: Int,
        val installedRebuildOnResourceReturn: Boolean?,
        val installedTeardownOnUserReturn: Boolean?,
        val logs: List<String>,
        val events: List<String>,
    )

    private fun runRelinquishedStartup(
        screenPolicyOverride: (AirPlayClient) -> ReceiverCompatibility.Policy?,
        relinquish: (AirPlayClient) -> Unit,
    ): StartupScreenRun {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val videoServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val acceptedSockets = mutableListOf<java.net.Socket>()
        val client = connectedClient(peer.port)
        val executor = Executors.newCachedThreadPool()
        val senders = mutableListOf<VideoSender>()
        val events = mutableListOf<String>()
        try {
            peer.reply = { request ->
                if (request.method == "SETUP" && request.path == "/") {
                    request.respond(
                        200,
                        BinaryPlist.encode(
                            mapOf(
                                "streams" to
                                    listOf(
                                        mapOf("type" to 110L, "dataPort" to videoServer.localPort.toLong()),
                                    ),
                            ),
                        ),
                    )
                } else {
                    request.respond(200)
                }
            }
            executor.execute {
                while (!videoServer.isClosed) {
                    val socket = runCatching { videoServer.accept() }.getOrNull() ?: break
                    synchronized(acceptedSockets) { acceptedSockets += socket }
                }
            }
            val port =
                FakeStartupPort(
                    events = events,
                    context = context,
                    screenPolicyOverride = screenPolicyOverride(client),
                    onNewScreenSender = { senders += it },
                )
            val started =
                executor
                    .submit(
                        Callable {
                            client.reconnect() &&
                                run {
                                    relinquish(client)
                                    AttemptMediaStartup().start(
                                        Attempt(input(), RealAttemptScope("startup-screen-policy", observation)),
                                        PreparedAttempt(client, setup(), ByteArray(32)),
                                        port,
                                    )
                                }
                        },
                    ).get(5, TimeUnit.SECONDS)
            return StartupScreenRun(
                started = started,
                suspendCalls = port.suspendCalls,
                installedRebuildOnResourceReturn = port.installedRebuildOnResourceReturn,
                installedTeardownOnUserReturn = port.installedTeardownOnUserReturn,
                logs = port.logs.toList(),
                events = events.toList(),
            )
        } finally {
            senders.forEach { runCatching { it.stop() } }
            client.close()
            synchronized(acceptedSockets) { acceptedSockets.forEach { runCatching { it.close() } } }
            videoServer.close()
            peer.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun startSuspendsUserReturnedScreenOnlyWhenTeardownExperimentEnabled() {
        val defaultOff = runRelinquishedStartup({ null }) { it.modes.onUserReturnedToCar() }
        assertTrue(defaultOff.started)
        assertEquals(0, defaultOff.suspendCalls)
        assertEquals(false, defaultOff.installedRebuildOnResourceReturn)
        assertEquals(false, defaultOff.installedTeardownOnUserReturn)
        assertFalse(defaultOff.logs.any { it.contains("SCREEN: 媒体启动期间主屏已让出——等待归还后重建") })

        val enabled =
            runRelinquishedStartup({ it.receiverCompatibility().copy(teardownScreenOnUserReturn = true) }) {
                it.modes.onUserReturnedToCar(ModeArbiter.UserReturnSource.CAR_WITH)
            }
        assertTrue(enabled.started)
        assertEquals(1, enabled.suspendCalls)
        assertEquals(false, enabled.installedRebuildOnResourceReturn)
        assertEquals(true, enabled.installedTeardownOnUserReturn)
        assertTrue(enabled.events.indexOf("installScreenRecovery") in 0 until enabled.events.indexOf("suspendScreen"))
        assertTrue(enabled.events.indexOf("suspendScreen") < enabled.events.indexOf("startCarLife"))
        assertTrue(enabled.logs.any { it.contains("SCREEN: 媒体启动期间主屏已让出——等待归还后重建") })

        val dashboard =
            runRelinquishedStartup({ it.receiverCompatibility().copy(teardownScreenOnUserReturn = true) }) {
                it.modes.onUserReturnedToCar(ModeArbiter.UserReturnSource.DASHBOARD)
            }
        assertTrue(dashboard.started)
        assertEquals("自绘桌面返回不得触发实验性启动挂起", 0, dashboard.suspendCalls)
        assertEquals(true, dashboard.installedTeardownOnUserReturn)
        assertFalse(dashboard.logs.any { it.contains("SCREEN: 媒体启动期间主屏已让出——等待归还后重建") })
    }

    @Test
    fun startDoesNotSuspendReceiverBorrowUnderTeardownExperiment() {
        val borrowed =
            runRelinquishedStartup({ it.receiverCompatibility().copy(teardownScreenOnUserReturn = true) }) {
                it.modes.onChangeModes(
                    mapOf(
                        "resources" to
                            listOf(
                                mapOf(
                                    "resourceID" to 1L,
                                    "transferType" to 1L,
                                    "transferPriority" to 500L,
                                    "takeConstraint" to 500L,
                                ),
                            ),
                    ),
                )
            }
        assertTrue(borrowed.started)
        assertEquals(0, borrowed.suspendCalls)
        assertEquals(true, borrowed.installedTeardownOnUserReturn)
        assertFalse(borrowed.logs.any { it.contains("SCREEN: 媒体启动期间主屏已让出——等待归还后重建") })
    }

    private fun connectedClient(
        port: Int,
        onLog: (String) -> Unit = {},
    ): AirPlayClient =
        AirPlayClient(
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "test",
                passphrase = "",
                channel = 0,
                securityType = 0,
                airPlayPort = port,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = null,
                ipAddresses = listOf("127.0.0.1"),
                receiverSignals = ReceiverProfile.Signals(),
            ),
            log = onLog,
        )

    private fun setup(hidDeviceUuids: List<String> = emptyList()): AirPlayClient.SetupInfo =
        AirPlayClient.SetupInfo(
            eventPort = 1,
            timingPort = 2,
            keepAlivePort = null,
            enabledFeatures = emptyList(),
            displayWidth = 1280,
            displayHeight = 720,
            displayUuid = "display-0",
            maxFps = 30,
            hidDeviceUuids = hidDeviceUuids,
        )

    private fun input(): AttemptInput =
        AttemptInput(
            context = context,
            endpoint =
                Iap2SenderSession.CarPlayEndpoint(
                    ssid = "ssid",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = 7000,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = null,
                    ipAddresses = listOf("127.0.0.1"),
                ),
            source = "test",
            peerAddress = "127.0.0.1",
            verifiedCurrentNetwork = null,
            requireCurrentBinding = false,
            claimLease = null,
        )

    private class FakeStartupPort(
        private val events: MutableList<String>,
        context: Context,
        private val currentClient: (AirPlayClient) -> Boolean = { true },
        private val useDashboard: Boolean = false,
        private val dashboardStartResult: Boolean = true,
        private val claimCarLifeResult: Boolean = true,
        private val carLifeStartResult: Boolean = true,
        private val audioStartedResult: Boolean = true,
        private val audioEnabledResult: Boolean = false,
        private val onNewScreenSender: (VideoSender) -> Unit = {},
        private val screenPolicyOverride: ReceiverCompatibility.Policy? = null,
    ) : AttemptMediaStartupPort {
        private val pipeline = StreamPipeline(FakeStreamPorts())
        private val app = context.applicationContext as Application
        val failedCodes = mutableListOf<DiagnosticCode>()
        val carWithFailedClaimed = mutableListOf<Boolean>()
        var audioUnavailableCount = 0
        val logs = mutableListOf<String>()
        var builtScreenPolicy: ReceiverCompatibility.Policy? = null
        var installedRebuildOnResourceReturn: Boolean? = null
        var installedTeardownOnUserReturn: Boolean? = null
        var suspendCalls = 0
        var suspendResult = true

        override fun isCurrentClient(client: AirPlayClient): Boolean = currentClient(client)

        override fun screenReturnPolicy(client: AirPlayClient): ReceiverCompatibility.Policy =
            screenPolicyOverride ?: client.receiverCompatibility()

        override fun onInitialNightMode(nightMode: Boolean?) {
            events += "onInitialNightMode"
        }

        override fun onPreparedCredentials(
            sessionKey: ByteArray?,
            audioHost: String?,
        ) {
            events += "onPreparedCredentials"
        }

        override fun prepareVideoSource(): Boolean {
            events += "prepareVideoSource"
            return useDashboard
        }

        override fun wireEvents(
            attempt: Attempt,
            prepared: PreparedAttempt,
            useDashboard: Boolean,
        ) {
            events += "wireEvents"
        }

        override fun onRecordUnconfirmed() {
            events += "onRecordUnconfirmed"
        }

        override fun failMediaStartup(
            client: AirPlayClient,
            code: DiagnosticCode,
            detail: String,
        ) {
            events += "failMediaStartup"
            failedCodes += code
        }

        override fun buildScreenPlan(
            attempt: Attempt,
            client: AirPlayClient,
            setup: AirPlayClient.SetupInfo,
            host: String,
            screenPolicy: ReceiverCompatibility.Policy,
            useDashboard: Boolean,
            carLife: () -> CarLifeSession?,
            negotiation: CarWithVideoNegotiation.Decision,
            physicalLayoutFallback: ((VideoSender) -> Unit)?,
        ): BuiltScreenPlan {
            events += "buildScreenPlan"
            builtScreenPolicy = screenPolicy
            val plan =
                ScreenSenderPlan(
                    host = host,
                    width = 1280,
                    height = 720,
                    targetFps = 30,
                    keepAliveWithStats = false,
                    receiverMaxFps = 30,
                    externalVideoSource =
                        if (useDashboard) {
                            null
                        } else {
                            object : com.mcarplay.app.video.ExternalVideoSource {
                                override fun requestKeyFrame(): Boolean = true
                            }
                        },
                    phoneOwnsScreen = { true },
                    hooks =
                        object : ScreenSenderHooks {
                            override fun onScreenOutputSuspended(suspended: Boolean) = Unit

                            override fun newVideoFrameObserver(): (Int) -> Unit = {}

                            override fun newVideoConfigObserver(): ((Int, Int) -> Unit)? = null

                            override fun onEnded(sender: VideoSender) = Unit
                        },
                )
            return BuiltScreenPlan(plan, width = 1280, height = 720, scalePercent = 100, targetFps = 30)
        }

        override fun recordScreenGeometry(builtPlan: BuiltScreenPlan) {
            events += "recordScreenGeometry"
        }

        override fun createScreenSender(
            screenPlan: ScreenSenderPlan,
            screen: AirPlayClient.ScreenStreamInfo,
        ): VideoSender {
            events += "createScreenSender"
            return VideoSender(
                host = screenPlan.host,
                dataPort = screen.dataPort,
                frameCipher = screen.cipher,
                width = screenPlan.width,
                height = screenPlan.height,
                targetFps = screenPlan.targetFps,
                log = {},
                externalVideoSource = screenPlan.externalVideoSource,
            ).also(onNewScreenSender)
        }

        override fun publishVideoSender(sender: VideoSender) {
            events += "publishVideoSender"
        }

        override fun installScreenRecovery(
            plan: ScreenSenderPlan,
            client: AirPlayClient,
            carLife: () -> CarLifeSession?,
            sessionKey: ByteArray?,
            displayUuid: String?,
            rebuildOnResourceReturn: Boolean,
            teardownOnUserReturn: Boolean,
            useDashboard: Boolean,
        ) {
            events += "installScreenRecovery"
            installedRebuildOnResourceReturn = rebuildOnResourceReturn
            installedTeardownOnUserReturn = teardownOnUserReturn
        }

        override fun suspendScreen(): Boolean {
            events += "suspendScreen"
            suspendCalls++
            return suspendResult
        }

        override fun startDashboardVideo(
            attempt: Attempt,
            client: AirPlayClient,
            sessionVideoSender: VideoSender,
            width: Int,
            height: Int,
        ): Boolean {
            events += "startDashboardVideo"
            return dashboardStartResult
        }

        override fun markCarWithStage() {
            events += "markCarWithStage"
        }

        override fun createFormalCarLifeSession(
            dimensions: Pair<Int, Int>,
            preferVehicleResolution: Boolean,
        ): CarLifeSession = pipeline.newFormalSession(app, dimensions, preferVehicleResolution)

        override fun claimCarLife(carLife: CarLifeSession): Boolean {
            events += "claimCarLife"
            return claimCarLifeResult
        }

        override fun onCarWithVideoStarted(
            sessionVideoSender: VideoSender,
            carLife: CarLifeSession,
        ) {
            events += "onCarWithVideoStarted"
        }

        override fun onVideoReady(client: AirPlayClient) {
            events += "onVideoReady"
        }

        override fun startCarLife(carLife: CarLifeSession): Boolean {
            events += "startCarLife"
            return carLifeStartResult
        }

        override fun onCarWithStartFailed(
            client: AirPlayClient,
            sessionVideoSender: VideoSender,
            carLife: CarLifeSession,
            claimed: Boolean,
        ) {
            events += "onCarWithStartFailed"
            carWithFailedClaimed += claimed
        }

        override fun restartCarWithAtBaseline(
            attempt: Attempt,
            client: AirPlayClient,
            expectedSender: VideoSender,
            baseline: CarWithVideoNegotiation.Decision,
            currentCarLife: () -> CarLifeSession?,
            onRebound: (CarLifeSession) -> Unit,
            onFailure: () -> Unit,
        ) {
            events += "restartCarWithAtBaseline"
        }

        override fun startInitialAudio(
            client: AirPlayClient,
            sessionKey: ByteArray?,
            host: String,
        ): Boolean {
            events += "startInitialAudio"
            return audioStartedResult
        }

        override fun audioEnabled(): Boolean = audioEnabledResult

        override fun reportAudioUnavailable() {
            events += "reportAudioUnavailable"
            audioUnavailableCount++
        }

        override fun appendLog(line: String) {
            logs += line
        }
    }
}
