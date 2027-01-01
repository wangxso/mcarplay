package com.mcarplay.app.session

import android.app.Application
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.carlife.spsDimensions
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.SocketProvider
import com.mcarplay.app.session.StreamPipelineTestSupport.accessUnit
import com.mcarplay.app.session.StreamPipelineTestSupport.annexB
import com.mcarplay.app.session.StreamPipelineTestSupport.cipher
import com.mcarplay.app.session.StreamPipelineTestSupport.client
import com.mcarplay.app.session.StreamPipelineTestSupport.idr
import com.mcarplay.app.session.StreamPipelineTestSupport.idrUnit
import com.mcarplay.app.session.StreamPipelineTestSupport.plan
import com.mcarplay.app.session.StreamPipelineTestSupport.pps
import com.mcarplay.app.session.StreamPipelineTestSupport.sender
import com.mcarplay.app.session.StreamPipelineTestSupport.setSenderRunning
import com.mcarplay.app.session.StreamPipelineTestSupport.setSessionRunning
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.HexFormat
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Phase 2g-2 I 层：用真实 `VideoSender` + 本机回环数据端口串起「恢复重建 → 重新发布输出」，
 * 并验证旧 CarLife 源迟到 `onEnded` 不会停掉恢复后的新一轮发送端（B-18）。
 *
 * 不触达设备、实车或车机；数据端口只是接受 TCP 连接的本机 [ServerSocket]。
 */
class StreamPipelineIntegrationTest {
    private val ports = FakeStreamPorts()
    private val pipeline = StreamPipeline(ports)
    private val client = client()
    private val hooks = RecordingScreenHooks()
    private val session = pipeline.newFormalSession(Application())

    @Test
    fun recoveryRebuildsSenderAndReattachesOutput() {
        withDataServer { dataServer ->
            val port = readyPort(dataServer)
            val original = install(port, running = true)

            assertEquals(ScreenRecoveryResult.RESTORED, recover())

            assertFalse("旧发送端必须已停止", original.isRunning)
            val replacement = pipeline.sender
            assertNotSame(original, replacement)
            assertTrue("重建后的发送端必须已启动", replacement!!.isRunning)
            assertSame("输出槽必须指向新发送端", replacement, pipeline.currentOutput()!!.sender)
            assertEquals(
                listOf("teardown", "run", "record", "restored"),
                port.calls,
            )
            replacement.stop()
        }
    }

    @Test
    fun initialAndRecoveryReplacementShareTheAttemptSocketLease() {
        withDataServer { dataServer ->
            val provider = RecordingLeaseProvider()
            val lease = SocketLease(provider, {})
            val senderPlan = plan(hooks, socketLease = lease)
            val initial = pipeline.newScreenSender(senderPlan, AirPlayClient.ScreenStreamInfo(6L, dataServer.localPort, cipher()))
            val port = readyPort(dataServer)
            val accepted = mutableListOf<Socket>()
            try {
                pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session)
                pipeline.sender = initial
                pipeline.publishOutput("a", initial)
                pipeline.installRecovery(senderPlan, client, { session }, null, "display", "a", port)

                assertSame(lease, senderPlan.socketLease)
                assertTrue(initial.openDataPort())
                accepted += dataServer.accept()
                assertEquals(1, provider.tcpCalls)
                assertSame(lease, videoSenderLease(initial))

                assertEquals(ScreenRecoveryResult.RESTORED, recover())
                val replacement = pipeline.sender
                assertNotSame(initial, replacement)
                accepted += dataServer.accept()
                assertEquals(2, provider.tcpCalls)
                assertSame(lease, videoSenderLease(replacement!!))
                assertFalse(lease.isClosed())
                assertTrue(provider.sockets.all { it.isBound })
            } finally {
                accepted.forEach { runCatching { it.close() } }
                pipeline.sender?.stop()
                initial.stop()
                lease.close()
            }
        }
    }

    @Test
    fun consecutiveRecoveriesKeepReplacingTheLiveSender() {
        withDataServer { dataServer ->
            val port = readyPort(dataServer)
            install(port, running = true)

            assertEquals(ScreenRecoveryResult.RESTORED, recover())
            val first = pipeline.sender
            assertEquals(ScreenRecoveryResult.RESTORED, recover())
            val second = pipeline.sender

            assertNotSame(first, second)
            assertFalse("第一轮替代发送端必须已停止", first!!.isRunning)
            assertTrue("第二轮替代发送端必须已启动", second!!.isRunning)
            assertSame(second, pipeline.currentOutput()!!.sender)
            assertEquals(
                listOf(
                    "teardown",
                    "run",
                    "record",
                    "restored",
                    "teardown",
                    "run",
                    "record",
                    "restored",
                ),
                port.calls,
            )
            second!!.stop()
        }
    }

    @Test
    fun staleCarLifeEndedAfterRecoveryDoesNotStopNewSender() {
        withDataServer { dataServer ->
            val port = readyPort(dataServer)
            install(port, running = true)
            assertEquals(ScreenRecoveryResult.RESTORED, recover())
            val replacement = pipeline.sender!!

            val staleSession = pipeline.newFormalSession(Application())
            pipeline.handleEnded(staleSession, "旧源迟到结束")

            assertSame("旧源迟到不得换掉当前发送端", replacement, pipeline.sender)
            assertTrue("旧源迟到不得停掉当前发送端", replacement.isRunning)
            assertTrue(ports.logs.any { it == "CARLIFE: 未接入推流的旧会话结束 - 旧源迟到结束" })

            pipeline.handleEnded(session, "会话结束")
            assertFalse("当前会话结束时才停止发送端", replacement.isRunning)
            assertTrue(ports.logs.any { it == "CARLIFE: 会话结束 - 会话结束" })
        }
    }

    @Test
    fun failedPhysicalLayoutRestartsTheSourceWithoutSendingTheWideConfig() {
        withDataServer { dataServer ->
            val failures = ArrayBlockingQueue<VideoSender>(1)
            val guardedHooks =
                object : ScreenSenderHooks by hooks {
                    override fun newPhysicalLayoutFallback(): (VideoSender) -> Unit = { failures.add(it) }
                }
            val stream = AirPlayClient.ScreenStreamInfo(7L, dataServer.localPort, cipher())
            val sender = pipeline.newScreenSender(plan(guardedHooks), stream)
            val baseline = pipeline.newFormalSession(Application(), 1280 to 720, preferVehicleResolution = true)
            val wideSps = HexFormat.of().parseHex("6742c028d9007805bb0110000003001000000303c0f1832480")
            val wideFrame = accessUnit(annexB(wideSps, pps, idr), keyFrame = true, sps = wideSps)
            assertEquals(1920 to 720, wideFrame.dimensions())
            assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
            setSessionRunning(session, true)
            setSessionRunning(baseline, true)
            pipeline.sender = sender
            pipeline.publishOutput("a", sender)
            try {
                assertTrue(sender.start {})
                dataServer.accept().use { receiver ->
                    receiver.soTimeout = 5_000
                    val input = receiver.getInputStream()
                    pipeline.handleAccessUnit(session, wideFrame)
                    assertSame(sender, failures.poll(5, TimeUnit.SECONDS))

                    assertFalse(pipeline.restartFormalWithBaseline("other", sender, baseline, canRestart = { true }, onRebound = {}))
                    assertSame(session, pipeline.currentFormalSession())
                    assertTrue(pipeline.restartFormalWithBaseline("a", sender, baseline, canRestart = { true }, onRebound = {}))
                    assertFalse(session.isRunning)
                    assertSame(baseline, pipeline.currentFormalSession())
                    assertFalse(pipeline.restartFormalWithBaseline("a", sender, session, canRestart = { true }, onRebound = {}))
                    pipeline.handleAccessUnit(session, wideFrame)
                    pipeline.handleEnded(session, "旧源迟到")
                    pipeline.handleAccessUnit(baseline, idrUnit())

                    var opcode: Int
                    var body: ByteArray
                    do {
                        val header = input.readNBytes(128)
                        assertEquals(128, header.size)
                        opcode = header[4].toInt()
                        val length = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).int
                        body = input.readNBytes(length)
                        assertEquals(length, body.size)
                    } while (opcode == 2)
                    assertEquals(1, opcode)
                    val spsLength = ByteBuffer.wrap(body, 6, 2).short.toInt() and 0xFFFF
                    assertEquals(1280 to 720, spsDimensions(body.copyOfRange(8, 8 + spsLength)))
                    assertTrue(sender.isRunning)
                }
            } finally {
                pipeline.stopFormal()
                sender.stop()
            }
        }
    }

    private fun readyPort(dataServer: ServerSocket): FakeRecoveryPort =
        FakeRecoveryPort().apply {
            screenInfo = AirPlayClient.ScreenStreamInfo(7L, dataServer.localPort, cipher())
        }

    private fun install(
        port: FakeRecoveryPort,
        running: Boolean,
    ): VideoSender {
        val original = sender()
        if (running) setSenderRunning(original, true)
        pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session)
        pipeline.sender = original
        pipeline.publishOutput("a", original)
        pipeline.installRecovery(plan(hooks), client, { session }, null, "display", "a", port)
        return original
    }

    private fun recover(): ScreenRecoveryResult = pipeline.recoveryOrNull()!!.invoke()

    private fun videoSenderLease(sender: VideoSender): SocketLease? =
        VideoSender::class.java
            .getDeclaredField("socketLease")
            .apply { isAccessible = true }
            .get(sender) as SocketLease?

    private fun withDataServer(block: (ServerSocket) -> Unit) {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            block(server)
        }
    }

    private class RecordingLeaseProvider : SocketProvider {
        var tcpCalls = 0
            private set
        val sockets = mutableListOf<Socket>()

        override fun tcp(): Socket {
            tcpCalls++
            return Socket().also {
                it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                sockets += it
            }
        }

        override fun udp(): DatagramSocket = error("video sender must not create UDP")

        override fun bind(socket: Socket) = error("video sender must not bind caller sockets")

        override fun bind(socket: DatagramSocket) = error("video sender must not bind caller sockets")
    }
}
