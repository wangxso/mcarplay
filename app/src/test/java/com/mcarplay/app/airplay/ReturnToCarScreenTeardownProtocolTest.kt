package com.mcarplay.app.airplay

import android.app.Application
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeFrame
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ScreenReturnPolicy
import com.mcarplay.app.compat.ScreenReturnStrategy
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.session.CarLifeStreamPorts
import com.mcarplay.app.session.FakeStreamPorts
import com.mcarplay.app.session.RecordingScreenHooks
import com.mcarplay.app.session.ScreenRecoveryPort
import com.mcarplay.app.session.ScreenRecoveryResult
import com.mcarplay.app.session.StreamPipeline
import com.mcarplay.app.session.StreamPipelineTestSupport
import com.mcarplay.app.session.StreamPipelineTestSupport.annexB
import com.mcarplay.app.session.StreamPipelineTestSupport.idr
import com.mcarplay.app.session.StreamPipelineTestSupport.pps
import com.mcarplay.app.session.StreamPipelineTestSupport.slice
import com.mcarplay.app.session.StreamPipelineTestSupport.sps720
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

/**
 * 真实 TCP 回环（AirPlayClient + ScreenOwnership + StreamPipeline）：验证默认关闭的用户返回拆流实验
 * 只在用户主动返回（0x10021）时按「modesChanged → 仅屏幕 TEARDOWN type=110」顺序执行，
 * 保留控制/音频会话；连点不重复 TEARDOWN，requestUI 重进后重新 SETUP type=110 且不重发 RECORD。
 */
class ReturnToCarScreenTeardownProtocolTest {
    @Test
    fun userReturnSendsModesChangedThenOneScreenTeardownAndRequestUiRestoresStream() {
        val fixture = Fixture()
        try {
            val initial = fixture.connectAndStartScreen()
            val hooks = RecordingScreenHooks()
            val plan = StreamPipelineTestSupport.plan(hooks)
            val original = fixture.startPipelineWithSender(plan, initial)
            val sourceBefore = fixture.pipeline.currentFormalSource()

            // 0x10021：先交还资源并等空应答，再拆主屏流；保留控制、音频与 CarWith 会话。
            fixture.pipeline.handleReturnToCar(fixture.session)
            fixture.runControl()
            val modesOnReturn = fixture.peer.next()!!
            val returnBody = fixture.plistBody(modesOnReturn)
            assertEquals("POST", modesOnReturn.method)
            assertEquals("/command", modesOnReturn.path)
            assertEquals("modesChanged", returnBody["type"])
            val returnResources =
                ((returnBody["params"] as Map<*, *>)["resources"] as List<*>).map { it as Map<*, *> }
            assertEquals(listOf(1L, 2L), returnResources.map { it["resourceID"] })
            assertTrue(returnResources.all { it["entity"] == 2L && it["permanentEntity"] == 2L })

            val teardown = fixture.peer.next()!!
            assertEquals("TEARDOWN", teardown.method)
            assertEquals("/", teardown.path)
            val teardownStreams = fixture.plistBody(teardown)["streams"] as List<*>
            val teardownStream = teardownStreams.single() as Map<*, *>
            assertEquals(110L, teardownStream["type"])
            assertEquals(fixture.displayUuid, teardownStream["uuid"])
            assertFalse("屏幕 TEARDOWN 不得结束整个会话", teardownStreams.isEmpty())
            assertNull("用户返回时只发一次模式声明和屏幕 TEARDOWN", fixture.peer.next(300))

            assertFalse(original.isRunning)
            assertNull(fixture.pipeline.sender)
            assertNull(fixture.pipeline.currentOutput())
            assertTrue("会话/控制/音频通道保持存活", fixture.client.sessionActive)
            assertTrue(fixture.client.modes.screenYieldedByUserReturn)
            assertSame(fixture.session, fixture.pipeline.currentFormalSession())
            assertSame("拆屏流不得替换 CarWith 源（触控仍走同一源）", sourceBefore, fixture.pipeline.currentFormalSource())
            assertTrue("暂停屏幕流不得触发 CarWith 会话结束", hooks.ended.isEmpty())

            // 连点「返回车机」：模式声明可重申，但不得重复 TEARDOWN。
            fixture.pipeline.handleReturnToCar(fixture.session)
            fixture.runControl()
            val secondModes = fixture.peer.next()!!
            assertEquals("modesChanged", fixture.plistBody(secondModes)["type"])
            assertNull("连点返回车机不得重复 TEARDOWN", fixture.peer.next(300))
            assertEquals(1, fixture.teardownCalls)
            assertTrue(fixture.client.sessionActive)

            // 重进入口 requestUI：拿回主屏并重新 SETUP type=110；RECORD 会话级去重，不重发。
            val ui = fixture.client.modes.onUserRequestedUi()
            assertTrue(ui.allowed)
            assertTrue(ui.rebuildStream)
            fixture.ownership.enqueueModesAssert(
                fixture.client,
                "requestUI",
                requestKeyFrame = ui.allowed,
                retakeScreen = ui.retake,
                rebuildStream = ScreenReturnPolicy.rebuildStream(fixture.policy.screenReturn, ui.rebuildStream),
            )
            fixture.runControl()
            val restoreModes = fixture.peer.next()!!
            val restoreBody = fixture.plistBody(restoreModes)
            assertEquals("modesChanged", restoreBody["type"])
            val restoredResources =
                ((restoreBody["params"] as Map<*, *>)["resources"] as List<*>).map { it as Map<*, *> }
            assertEquals(listOf(1L, 2L), restoredResources.map { it["resourceID"] })
            assertEquals(
                "恢复后的 modesChanged 必须报主屏与主音频归手机：$restoredResources",
                listOf(1L to 1L, 1L to 1L),
                restoredResources.map { (it["entity"] as Number).toLong() to (it["permanentEntity"] as Number).toLong() },
            )

            val setup = fixture.peer.next()!!
            assertEquals("SETUP", setup.method)
            assertEquals("/", setup.path)
            val setupStream = (fixture.plistBody(setup)["streams"] as List<*>).single() as Map<*, *>
            assertEquals(110L, setupStream["type"])
            assertEquals(fixture.displayUuid, setupStream["uuid"])
            assertNull("恢复已有会话不得重发 RECORD 或额外 TEARDOWN", fixture.peer.next(300))

            assertNotNull(fixture.pipeline.sender)
            assertSame(fixture.pipeline.sender, fixture.pipeline.currentOutput()!!.sender)
            assertTrue(fixture.client.modes.phoneOwnsScreen)
            assertFalse(fixture.client.modes.screenNeedsRebuild)
            assertFalse(fixture.client.modes.screenYieldedByUserReturn)
            assertSame(fixture.session, fixture.pipeline.currentFormalSession())
            assertSame("重建主屏流后仍使用同一 CarWith 源与触控路由", sourceBefore, fixture.pipeline.currentFormalSource())
            assertTrue(hooks.ended.isEmpty())

            // 重新出画：恢复后的新输出门控接收 CarWith 的下一组 IDR/切片（旧发送端已摘除）。
            fixture.session.handleVideo(fixture.videoFrame(timestamp = 1, payload = annexB(sps720, pps, idr)))
            fixture.session.handleVideo(fixture.videoFrame(timestamp = 2, payload = annexB(slice)))
            assertEquals(
                1,
                fixture.pipeline
                    .currentOutput()!!
                    .gate.joins,
            )
            assertTrue("恢复必须创建新的屏幕发送端", fixture.pipeline.sender !== original)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun failedModesChangedReplyDoesNotTeardownStreamOrEndSession() {
        val fixture = Fixture(modesReplyStatus = 500)
        try {
            val initial = fixture.connectAndStartScreen()
            val hooks = RecordingScreenHooks()
            val plan = StreamPipelineTestSupport.plan(hooks)
            val original = fixture.startPipelineWithSender(plan, initial)

            fixture.pipeline.handleReturnToCar(fixture.session)
            fixture.runControl()
            val modes = fixture.peer.next()!!
            assertEquals("modesChanged", fixture.plistBody(modes)["type"])
            assertNull("非 200 应答不得拆屏幕流", fixture.peer.next(300))

            assertEquals(0, fixture.teardownCalls)
            assertTrue("失败应答不得误判会话结束", fixture.client.sessionActive)
            assertSame(original, fixture.pipeline.sender)
            assertTrue(hooks.ended.isEmpty())
            assertTrue(fixture.client.modes.screenYieldedByUserReturn)
            assertTrue(fixture.client.modes.screenNeedsRebuild)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun dashboardReturnDoesNotTeardownStreamUnderExperimentAndKeepsOriginalPath() {
        val fixture = Fixture()
        try {
            val initial = fixture.connectAndStartScreen()
            val hooks = RecordingScreenHooks()
            val plan = StreamPipelineTestSupport.plan(hooks)
            val original = fixture.startPipelineWithSender(plan, initial)
            val sourceBefore = fixture.pipeline.currentFormalSource()

            // 自绘桌面返回与 SessionController.returnDashboardToCar 相同：DASHBOARD 来源 + 仅声明让出。
            fixture.client.modes.onUserReturnedToCar(ModeArbiter.UserReturnSource.DASHBOARD)
            fixture.ownership.enqueueModesAssert(fixture.client, "自绘 UI 返回车机", requestKeyFrame = false)
            fixture.runControl()
            val modesOnReturn = fixture.peer.next()!!
            assertEquals("modesChanged", fixture.plistBody(modesOnReturn)["type"])
            assertNull("自绘桌面返回不得触发实验性 TEARDOWN", fixture.peer.next(300))
            assertEquals(0, fixture.teardownCalls)
            assertFalse(fixture.client.modes.screenYieldedByUserReturn)
            assertTrue(fixture.client.modes.screenNeedsRebuild)
            assertFalse(fixture.client.modes.phoneOwnsScreen)
            assertSame("自绘桌面返回不得停止现有屏幕流发送端", original, fixture.pipeline.sender)
            assertTrue(original.isRunning)
            assertTrue(fixture.client.sessionActive)
            assertSame(sourceBefore, fixture.pipeline.currentFormalSource())
            assertTrue(hooks.ended.isEmpty())

            // 自绘桌面重进：沿用原 requestUI 路径，不拆流、不重新 SETUP、不替换发送端。
            val ui = fixture.client.modes.onUserRequestedUi(takeAudio = false)
            assertTrue(ui.allowed)
            assertTrue(ui.rebuildStream)
            fixture.ownership.enqueueModesAssert(
                fixture.client,
                "自绘桌面重进 requestUI",
                requestKeyFrame = ui.allowed,
                retakeScreen = ui.retake,
                rebuildStream = ScreenReturnPolicy.rebuildStream(fixture.policy.screenReturn, ui.rebuildStream),
            )
            fixture.runControl()
            val modesOnReentry = fixture.peer.next()!!
            assertEquals("modesChanged", fixture.plistBody(modesOnReentry)["type"])
            assertNull("自绘桌面重进不得拆流或重新 SETUP", fixture.peer.next(300))
            assertEquals(0, fixture.teardownCalls)
            assertSame("自绘桌面重进保持原屏幕流发送端", original, fixture.pipeline.sender)
            assertTrue(original.isRunning)
            assertTrue(fixture.client.modes.phoneOwnsScreen)
            assertSame(sourceBefore, fixture.pipeline.currentFormalSource())
            assertTrue(fixture.client.sessionActive)
        } finally {
            fixture.close()
        }
    }

    private class Fixture(
        private val modesReplyStatus: Int = 200,
    ) : java.io.Closeable {
        val peer = AirPlayRecordLifecycleTest.Peer()
        val dataServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val displayUuid = "loopback-display"
        val sessionKey = ByteArray(32) { 1 }
        val logs = mutableListOf<String>()
        val client: AirPlayClient
        val pipeline: StreamPipeline
        val session: com.mcarplay.app.carlife.CarLifeSession
        val ownership: ScreenOwnership<AirPlayClient>
        val policy: ReceiverCompatibility.Policy
        val control = ArrayDeque<() -> Unit>()
        var teardownCalls = 0
        private lateinit var recoveryPortRef: ScreenRecoveryPort

        init {
            peer.reply = { request ->
                val body = if (request.body.isEmpty()) null else runCatching { BinaryPlist.parse(request.body) as? Map<*, *> }.getOrNull()
                val streams = body?.get("streams") as? List<*>
                val isScreenSetup =
                    request.method == "SETUP" &&
                        request.path == "/" &&
                        streams?.any { (it as? Map<*, *>)?.get("type") == 110L } == true
                when {
                    request.method == "POST" && request.path == "/command" && body?.get("type") == "modesChanged" ->
                        request.respond(modesReplyStatus, BinaryPlist.encode(emptyMap<String, Any>()))
                    isScreenSetup ->
                        request.respond(
                            200,
                            BinaryPlist.encode(
                                mapOf(
                                    "streams" to
                                        listOf(
                                            mapOf(
                                                "type" to 110L,
                                                "dataPort" to dataServer.localPort.toLong(),
                                            ),
                                        ),
                                ),
                            ),
                        )
                    else -> request.respond(200)
                }
            }
            val endpoint =
                Iap2SenderSession.CarPlayEndpoint(
                    ssid = "loopback",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = peer.port,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = "480.7",
                    ipAddresses = listOf("127.0.0.1"),
                    receiverSignals =
                        ReceiverProfile.Signals(
                            name = "Loopback Receiver",
                            manufacturer = "Loopback",
                            model = "ProtocolPeer",
                            srcvers = "480.7",
                            firmwareVersion = "test",
                        ),
                )
            client = AirPlayClient(endpoint, log = { logs += it })
            policy =
                ReceiverCompatibility
                    .resolve(ReceiverProfile.Signals())
                    .copy(teardownScreenOnUserReturn = true, screenReturn = ScreenReturnStrategy.OFF)
            val fake = FakeStreamPorts().apply { this.client = this@Fixture.client }
            lateinit var ownershipRef: ScreenOwnership<AirPlayClient>
            val ports =
                object : CarLifeStreamPorts by fake {
                    override fun enqueueModesAssert(
                        client: AirPlayClient,
                        reason: String,
                        requestKeyFrame: Boolean,
                    ) {
                        ownershipRef.enqueueModesAssert(client, reason, requestKeyFrame)
                    }
                }
            pipeline = StreamPipeline(ports)
            session = pipeline.newFormalSession(Application())
            check(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
            val recoveryPort =
                object : ScreenRecoveryPort {
                    override fun isScopeActive(): Boolean = true

                    override fun isCurrentClient(client: AirPlayClient): Boolean = client === this@Fixture.client

                    override fun isClientCancelled(client: AirPlayClient): Boolean = client.cancelled

                    override fun phoneOwnsScreen(client: AirPlayClient): Boolean = client.modes.phoneOwnsScreen

                    override fun teardownScreenStream(client: AirPlayClient): Boolean {
                        teardownCalls++
                        return client.teardownScreenStream()
                    }

                    override fun runScreenStream(
                        client: AirPlayClient,
                        sessionKey: ByteArray?,
                        displayUuid: String?,
                    ): AirPlayClient.ScreenStreamInfo? = client.runScreenStream(sessionKey, displayUuid)

                    override fun record(client: AirPlayClient): Boolean = client.record()

                    override fun onScreenStreamRestored(client: AirPlayClient) {
                        client.modes.onScreenStreamRestored()
                    }
                }
            ownership =
                ScreenOwnership(
                    clients =
                        object : ScreenOwnershipClient<AirPlayClient> {
                            override fun generation(client: AirPlayClient): Long = client.connectionGeneration

                            override fun isConnectionCurrent(
                                client: AirPlayClient,
                                generation: Long,
                            ): Boolean = client.isConnectionCurrent(generation)

                            override fun isCancelled(client: AirPlayClient): Boolean = client.cancelled

                            override fun phoneOwnsScreen(client: AirPlayClient): Boolean = client.modes.phoneOwnsScreen

                            override fun screenNeedsRebuild(client: AirPlayClient): Boolean = client.modes.screenNeedsRebuild

                            override fun screenYieldedByUserReturn(client: AirPlayClient): Boolean = client.modes.screenYieldedByUserReturn

                            override fun modesDescription(client: AirPlayClient): String = client.modes.describe()

                            override fun assertModes(
                                client: AirPlayClient,
                                releaseScreen: Boolean,
                                expectedEpoch: Long,
                            ): Boolean = client.assertModes(releaseScreen = releaseScreen, expectedEpoch = expectedEpoch)
                        },
                    runtime =
                        object : ScreenOwnershipRuntime<AirPlayClient> {
                            override val currentClient: AirPlayClient? get() = this@Fixture.client
                            override val connectCancelled: Boolean = false
                            override val sessionStarting: Boolean = false
                            override val videoRunning: Boolean = true
                            override val touchCount: Int = 0
                            override val forceKeyFrameCount: Int = 0

                            override fun readRecovery(): (() -> RecoveryOutcome)? =
                                {
                                    when (pipeline.recoveryOrNull()?.invoke()) {
                                        ScreenRecoveryResult.RESTORED -> RecoveryOutcome.RESTORED
                                        ScreenRecoveryResult.FAILED -> RecoveryOutcome.FAILED
                                        ScreenRecoveryResult.ABORTED, null -> RecoveryOutcome.ABORTED
                                    }
                                }

                            override fun suspendScreen(): Boolean = pipeline.suspendScreenOrNull()?.invoke() == true

                            override fun reprime() = Unit

                            override fun requestLocalKeyFrame(): Boolean = true

                            override fun onRecoveryFailed(client: AirPlayClient) = Unit

                            override fun onTakeBackDisconnect(client: AirPlayClient) = Unit

                            override fun reconnectStreaming(client: AirPlayClient) = Unit

                            override fun receiverPolicy(client: AirPlayClient): ReceiverCompatibility.Policy = policy

                            override fun screenReturnPolicy(client: AirPlayClient): ReceiverCompatibility.Policy = policy
                        },
                    scheduling =
                        object : ScreenOwnershipScheduling {
                            override fun executeControl(task: () -> Unit) {
                                control.addLast(task)
                            }

                            override fun runBackground(
                                name: String,
                                task: () -> Unit,
                            ) = Unit

                            override fun uptimeMillis(): Long = 0L

                            override fun sleep(millis: Long) = Unit
                        },
                    log = { logs += it },
                )
            ownershipRef = ownership
            recoveryPortRef = recoveryPort
        }

        fun connectAndStartScreen(): AirPlayClient.ScreenStreamInfo {
            assertTrue(client.reconnect())
            assertTrue(client.record())
            val screen = checkNotNull(client.runScreenStream(sessionKey, displayUuid))
            drainInitialRequests()
            return screen
        }

        private fun drainInitialRequests() {
            while (peer.next(200) != null) {
                // 清空 reconnect/RECORD/首次 SETUP 请求，后续断言只看用户返回后的报文。
            }
        }

        fun startPipelineWithSender(
            plan: com.mcarplay.app.session.ScreenSenderPlan,
            screen: AirPlayClient.ScreenStreamInfo,
        ): com.mcarplay.app.video.VideoSender {
            val sender = pipeline.newScreenSender(plan, screen)
            StreamPipelineTestSupport.setSenderRunning(sender, true)
            pipeline.sender = sender
            pipeline.publishOutput("return-protocol", sender)
            pipeline.installRecovery(
                plan = plan,
                client = client,
                carLife = { session },
                sessionKey = sessionKey,
                displayUuid = displayUuid,
                diagnosticAttempt = "return-protocol",
                port = recoveryPortRef,
                teardownOnUserReturn = true,
            )
            return sender
        }

        fun runControl() {
            val task = control.removeFirstOrNull() ?: error("no queued modesChanged control task")
            task()
        }

        @Suppress("UNCHECKED_CAST")
        fun plistBody(request: AirPlayRecordLifecycleTest.Request): Map<String, Any?> = BinaryPlist.parse(request.body) as Map<String, Any?>

        fun videoFrame(
            timestamp: Int,
            payload: ByteArray,
        ): CarLifeFrame =
            CarLifeFrame(
                channel = CarLifeChannel.VIDEO.port,
                kind = CarLifeProtocol.VIDEO_FRAME,
                timestamp = timestamp,
                reserved = 0,
                payload = payload,
            )

        override fun close() {
            pipeline.sender?.stop()
            pipeline.currentOutput()?.sender?.stop()
            pipeline.clearOutput()
            pipeline.clearRecovery()
            pipeline.stopFormal()
            client.close()
            dataServer.close()
            peer.close()
        }
    }
}
