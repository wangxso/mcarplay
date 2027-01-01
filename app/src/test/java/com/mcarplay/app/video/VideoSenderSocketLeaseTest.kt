package com.mcarplay.app.video

import android.graphics.SurfaceTexture
import android.view.Surface
import com.mcarplay.app.airplay.StreamFrameCipher
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.SocketProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VideoSenderSocketLeaseTest {
    @Test
    fun nullLeaseKeepsLegacySocketPathAndEmitsNoLeaseLogs() {
        withServer { server ->
            val logs = CopyOnWriteArrayList<String>()
            val sender = sender(server.localPort, socketLease = null, log = logs::add)
            try {
                assertTrue(sender.openDataPort())
                server.accept().use { peer ->
                    assertEquals(1, logs.count { it.startsWith("VIDEO: 数据端口已连通 127.0.0.1:") })
                    assertTrue(logs.none { it.startsWith("NETWORK: socket lease") })
                    sender.stop()
                    peer.soTimeout = 2_000
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                sender.stop()
            }
        }
    }

    @Test
    fun nullLeaseExternalStartKeepsLegacySuccessLogAndNoLeaseLogs() {
        withServer { server ->
            val logs = CopyOnWriteArrayList<String>()
            val sender =
                VideoSender(
                    host = "127.0.0.1",
                    dataPort = server.localPort,
                    frameCipher = StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)),
                    width = 640,
                    height = 360,
                    log = logs::add,
                    externalVideoSource =
                        object : ExternalVideoSource {
                            override fun requestKeyFrame(): Boolean = false
                        },
                    socketLease = null,
                )
            try {
                assertTrue(sender.start {})
                server.accept().use { peer ->
                    assertTrue(sender.isRunning)
                    assertEquals(1, logs.count { it.startsWith("VIDEO: 数据端口已连通 127.0.0.1:") })
                    assertEquals(1, logs.count { it == "VIDEO: 外部 CarWith H.264 输入已启动 640x360@30" })
                    assertTrue(logs.none { it.startsWith("NETWORK: socket lease") })
                    sender.stop()
                    peer.soTimeout = 2_000
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                sender.stop()
            }
        }
    }

    @Test
    fun startRejectsAlreadyClosedLeaseBeforeOpeningSocketOrLogging() {
        val provider = RecordingProvider { Socket() }
        val lease = SocketLease(provider, {}).also { it.close() }
        val logs = CopyOnWriteArrayList<String>()
        val sender = externalSender(port = 1, socketLease = lease, log = logs::add) {}

        try {
            assertFalse(sender.start {})
            assertFalse(sender.isRunning)
            assertEquals(0, provider.tcpCalls.get())
            assertTrue("closed lease must reject before any socket log: $logs", logs.isEmpty())
        } finally {
            sender.stop()
            lease.close()
        }
    }

    @Test(timeout = 10_000L)
    fun leaseClosedBeforeExternalStartPublicationRejectsWithoutThreadsOrSuccessLog() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val ended = AtomicInteger()
            val screenSuspended = AtomicInteger()
            val sender =
                VideoSender(
                    host = "127.0.0.1",
                    dataPort = server.localPort,
                    frameCipher = StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)),
                    width = 640,
                    height = 360,
                    log = logs::add,
                    onEnded = { ended.incrementAndGet() },
                    externalVideoSource =
                        object : ExternalVideoSource {
                            override fun requestKeyFrame(): Boolean = false
                        },
                    onScreenOutputSuspended = { screenSuspended.incrementAndGet() },
                    socketLease = lease,
                )
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            sender.beforeStartPublishForTest = {
                entered.countDown()
                assertTrue("test did not release start publication", release.await(5, TimeUnit.SECONDS))
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<Boolean> { sender.start {} }
                assertTrue("start must reach publication gate", entered.await(2, TimeUnit.SECONDS))
                lease.close()
                release.countDown()

                assertFalse("start must fail after lease closed: $logs", result.get(2, TimeUnit.SECONDS))
                assertFalse("running must not be published", sender.isRunning)
                assertFalse("health thread must not start", sender.isHealthMonitorAlive())
                assertFalse("overflow worker must not start", sender.isOverflowRecoveryAlive())
                assertTrue("owned socket must close", provider.sockets.single().isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertTrue(
                    "startup success must not be logged: $logs",
                    logs.none { it.contains("外部 CarWith H.264 输入已启动") },
                )
                assertTrue(
                    "drain failure pseudo-log must not be emitted: $logs",
                    logs.none { it.contains("外部视频推流中止") || it.contains("VIDEO: 推流中止") },
                )
                assertEquals("drain must not invoke onEnded", 0, ended.get())
                assertEquals("screen callback must not run", 0, screenSuspended.get())
                assertTrue("owner closed lease must remain closed", lease.isClosed())
            } finally {
                release.countDown()
                executor.shutdownNow()
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseClosedBeforeEncodedStartPublicationReleasesEncoderAndSkipsSideEffects() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val ended = AtomicInteger()
            val screenSuspended = AtomicInteger()
            val surfaceReady = AtomicInteger()
            val released = AtomicInteger()
            val created = AtomicInteger()
            val sender =
                VideoSender(
                    host = "127.0.0.1",
                    dataPort = server.localPort,
                    frameCipher = StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)),
                    width = 640,
                    height = 360,
                    log = logs::add,
                    onEnded = { ended.incrementAndGet() },
                    onScreenOutputSuspended = { screenSuspended.incrementAndGet() },
                    socketLease = lease,
                )
            sender.startEncoderForTest = { width, height, fps ->
                assertEquals(640, width)
                assertEquals(360, height)
                assertEquals(30, fps)
                created.incrementAndGet()
                VideoSender.StartEncoderResources(codec = null, surface = null) {
                    released.incrementAndGet()
                }
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            sender.beforeStartPublishForTest = {
                entered.countDown()
                assertTrue("test did not release start publication", release.await(5, TimeUnit.SECONDS))
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<Boolean> { sender.start { surfaceReady.incrementAndGet() } }
                assertTrue("start must reach publication gate", entered.await(2, TimeUnit.SECONDS))
                lease.close()
                release.countDown()

                assertFalse("start must fail after lease closed: $logs", result.get(2, TimeUnit.SECONDS))
                assertEquals("encoder must be created once", 1, created.get())
                assertEquals("encoder resources must release once", 1, released.get())
                assertFalse("running must not be published", sender.isRunning)
                assertFalse("health thread must not start", sender.isHealthMonitorAlive())
                assertFalse("overflow worker must not start", sender.isOverflowRecoveryAlive())
                assertTrue("owned socket must close", provider.sockets.single().isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertTrue(
                    "encoder startup log must not be emitted: $logs",
                    logs.none { it.contains("VIDEO: 启动编码器") },
                )
                assertTrue(
                    "startup failure pseudo-log must not be emitted: $logs",
                    logs.none { it.contains("VIDEO: 启动失败") },
                )
                assertTrue(
                    "drain failure pseudo-log must not be emitted: $logs",
                    logs.none { it.contains("VIDEO: 推流中止") },
                )
                assertEquals("surface callback must not run", 0, surfaceReady.get())
                assertEquals("drain must not invoke onEnded", 0, ended.get())
                assertEquals("screen callback must not run", 0, screenSuspended.get())
                assertTrue("owner closed lease must remain closed", lease.isClosed())
            } finally {
                release.countDown()
                executor.shutdownNow()
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun externalLeaseClosedAfterPublishBeforeSideEffectsCancelsStart() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val ended = AtomicInteger()
            val screenSuspended = AtomicInteger()
            val sender =
                externalSender(
                    port = server.localPort,
                    socketLease = lease,
                    log = logs::add,
                    onEnded = { ended.incrementAndGet() },
                    onScreenOutputSuspended = { screenSuspended.incrementAndGet() },
                )
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            sender.afterStartPublishForTest = {
                entered.countDown()
                assertTrue("test did not release post-publish gate", release.await(5, TimeUnit.SECONDS))
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<Boolean> { sender.start {} }
                assertTrue("start must reach post-publish gate", entered.await(2, TimeUnit.SECONDS))
                lease.close()
                release.countDown()

                assertFalse("start must fail when lease closes after publish: $logs", result.get(2, TimeUnit.SECONDS))
                assertFalse("running must be rolled back", sender.isRunning)
                assertTrue("owned socket must close", provider.sockets.single().isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertEquals("screen callback must not run", 0, screenSuspended.get())
                assertEquals("drain must not invoke onEnded", 0, ended.get())
                assertTrue(
                    "external startup success must not be logged: $logs",
                    logs.none { it.contains("外部 CarWith H.264 输入已启动") },
                )
                assertNoStartupOrDrainFailureLogs(logs)
                assertFalse("health monitor must not be alive", sender.isHealthMonitorAlive())
                assertFalse("overflow worker must not be alive", sender.isOverflowRecoveryAlive())
                awaitNoLiveThreads("video-health", "video-overflow-keyframe", "video-external-drain")
                assertTrue("owner-closed lease must stay closed", lease.isClosed())
                assertFalse("closed lease must reject retry", sender.start {})
                assertEquals("closed lease must not create another socket", 1, provider.tcpCalls.get())
            } finally {
                release.countDown()
                executor.shutdownNow()
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseClosedInScreenSuspendedCallbackCancelsExternalStartAndStopsThreads() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val ended = AtomicInteger()
            val screenSuspended = AtomicInteger()
            val sender =
                externalSender(
                    port = server.localPort,
                    socketLease = lease,
                    log = logs::add,
                    onEnded = { ended.incrementAndGet() },
                    onScreenOutputSuspended = {
                        screenSuspended.incrementAndGet()
                        lease.close()
                    },
                )
            try {
                assertFalse("start must fail when lease closes in screen callback: $logs", sender.start {})
                assertEquals("screen callback must run once", 1, screenSuspended.get())
                assertFalse("running must be rolled back", sender.isRunning)
                assertTrue("owned socket must close", provider.sockets.single().isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertEquals("drain must not invoke onEnded on lease cancellation", 0, ended.get())
                assertTrue(
                    "external startup success must not be logged after cancellation: $logs",
                    logs.none { it.contains("外部 CarWith H.264 输入已启动") },
                )
                assertNoStartupOrDrainFailureLogs(logs)
                assertTrue("health monitor must stop", awaitCondition { !sender.isHealthMonitorAlive() })
                assertFalse("overflow worker must stop", sender.isOverflowRecoveryAlive())
                awaitNoLiveThreads("video-health", "video-overflow-keyframe", "video-external-drain")
                assertTrue("owner-closed lease must stay closed", lease.isClosed())
                assertEquals("closed lease must not create another socket", 1, provider.tcpCalls.get())
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseClosedInExternalSuccessLogCallbackAbortsStartAndStopsThreads() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val ended = AtomicInteger()
            val sender =
                externalSender(
                    port = server.localPort,
                    socketLease = lease,
                    log = { line ->
                        logs += line
                        if (line.startsWith("VIDEO: 外部 CarWith H.264 输入已启动")) lease.close()
                    },
                    onEnded = { ended.incrementAndGet() },
                )
            try {
                assertFalse("start must fail when lease closes in success log callback: $logs", sender.start {})
                assertEquals(
                    "success log was emitted once before the callback closed the lease",
                    1,
                    logs.count { it.startsWith("VIDEO: 外部 CarWith H.264 输入已启动") },
                )
                assertFalse("running must be rolled back", sender.isRunning)
                assertTrue("owned socket must close", provider.sockets.single().isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertEquals("drain must not invoke onEnded on lease cancellation", 0, ended.get())
                assertNoStartupOrDrainFailureLogs(logs)
                assertTrue("health monitor must stop", awaitCondition { !sender.isHealthMonitorAlive() })
                assertFalse("overflow worker must stop", sender.isOverflowRecoveryAlive())
                awaitNoLiveThreads("video-health", "video-overflow-keyframe", "video-external-drain")
                assertTrue("owner-closed lease must stay closed", lease.isClosed())
                assertEquals("closed lease must not create another socket", 1, provider.tcpCalls.get())
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun encodedLeaseClosedAfterPublishBeforeStartupLogReleasesOnceAndSkipsSideEffects() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val surfaceReady = AtomicInteger()
            val prePublishReleased = AtomicInteger()
            val publishedReleased = AtomicInteger()
            val created = AtomicInteger()
            val sender = encodedLeasedSender(server.localPort, lease, logs::add)
            sender.startEncoderForTest = { width, height, fps ->
                assertEquals(640, width)
                assertEquals(360, height)
                assertEquals(30, fps)
                created.incrementAndGet()
                VideoSender.StartEncoderResources(codec = null, surface = Surface(SurfaceTexture(0))) {
                    prePublishReleased.incrementAndGet()
                }
            }
            sender.onVideoResourcesReleasedForTest = { publishedReleased.incrementAndGet() }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            sender.afterStartPublishForTest = {
                entered.countDown()
                assertTrue("test did not release post-publish gate", release.await(5, TimeUnit.SECONDS))
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<Boolean> { sender.start { surfaceReady.incrementAndGet() } }
                assertTrue("start must reach post-publish gate", entered.await(2, TimeUnit.SECONDS))
                lease.close()
                release.countDown()

                assertFalse("start must fail when lease closes after publish: $logs", result.get(2, TimeUnit.SECONDS))
                assertEquals("encoder must be created once", 1, created.get())
                assertEquals("onSurfaceReady must not run", 0, surfaceReady.get())
                assertEquals("pre-publish release path must not run", 0, prePublishReleased.get())
                assertEquals("published resources must release once", 1, publishedReleased.get())
                assertFalse("running must be rolled back", sender.isRunning)
                assertTrue("owned socket must close", provider.sockets.single().isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertNull("released input surface must be cleared", privateField(sender, "inputSurface"))
                assertTrue(
                    "encoder startup log must not be emitted: $logs",
                    logs.none { it.contains("VIDEO: 启动编码器") },
                )
                assertNoStartupOrDrainFailureLogs(logs)
                assertFalse("health monitor must not be alive", sender.isHealthMonitorAlive())
                assertFalse("overflow worker must not be alive", sender.isOverflowRecoveryAlive())
                awaitNoLiveThreads("video-health", "video-overflow-keyframe", "video-drain")
                assertTrue("owner-closed lease must stay closed", lease.isClosed())
                assertFalse("closed lease must reject retry", sender.start {})
                assertEquals("closed lease must not create another socket", 1, provider.tcpCalls.get())
            } finally {
                release.countDown()
                executor.shutdownNow()
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseClosedInEncoderStartupLogCallbackSkipsSurfaceDrainAndReleasesOnce() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val surfaceReady = AtomicInteger()
            val prePublishReleased = AtomicInteger()
            val publishedReleased = AtomicInteger()
            val sender =
                encodedLeasedSender(
                    server.localPort,
                    lease,
                    log = { line ->
                        logs += line
                        if (line.startsWith("VIDEO: 启动编码器")) lease.close()
                    },
                )
            sender.startEncoderForTest = { _, _, _ ->
                VideoSender.StartEncoderResources(codec = null, surface = Surface(SurfaceTexture(0))) {
                    prePublishReleased.incrementAndGet()
                }
            }
            sender.onVideoResourcesReleasedForTest = { publishedReleased.incrementAndGet() }
            try {
                assertFalse(
                    "start must fail when lease closes in encoder startup log: $logs",
                    sender.start { surfaceReady.incrementAndGet() },
                )
                assertEquals(
                    "startup log was emitted once before the callback closed the lease",
                    1,
                    logs.count { it.startsWith("VIDEO: 启动编码器") },
                )
                assertEquals("onSurfaceReady must not run after startup-log cancellation", 0, surfaceReady.get())
                assertEquals("pre-publish release path must not run", 0, prePublishReleased.get())
                assertEquals("published resources must release once", 1, publishedReleased.get())
                assertFalse("running must be rolled back", sender.isRunning)
                assertTrue("owned socket must close", provider.sockets.single().isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertNull("released input surface must be cleared", privateField(sender, "inputSurface"))
                assertNoStartupOrDrainFailureLogs(logs)
                assertFalse("health monitor must not be alive", sender.isHealthMonitorAlive())
                assertFalse("overflow worker must not be alive", sender.isOverflowRecoveryAlive())
                awaitNoLiveThreads("video-health", "video-overflow-keyframe", "video-drain")
                assertTrue("owner-closed lease must stay closed", lease.isClosed())
                assertEquals("closed lease must not create another socket", 1, provider.tcpCalls.get())
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseClosedInSurfaceReadyCallbackStopsBeforeDrainAndReleasesOnce() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val surfaceReady = AtomicInteger()
            val prePublishReleased = AtomicInteger()
            val publishedReleased = AtomicInteger()
            val ended = AtomicInteger()
            val sender = encodedLeasedSender(server.localPort, lease, logs::add, onEnded = { ended.incrementAndGet() })
            sender.startEncoderForTest = { _, _, _ ->
                VideoSender.StartEncoderResources(codec = null, surface = Surface(SurfaceTexture(0))) {
                    prePublishReleased.incrementAndGet()
                }
            }
            sender.onVideoResourcesReleasedForTest = { publishedReleased.incrementAndGet() }
            try {
                assertFalse(
                    "start must fail when lease closes in onSurfaceReady callback: $logs",
                    sender.start {
                        surfaceReady.incrementAndGet()
                        lease.close()
                    },
                )
                assertEquals("onSurfaceReady must run once", 1, surfaceReady.get())
                assertEquals("pre-publish release path must not run", 0, prePublishReleased.get())
                assertEquals("published resources must release once", 1, publishedReleased.get())
                assertFalse("running must be rolled back", sender.isRunning)
                assertTrue("owned socket must close", provider.sockets.single().isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertNull("released input surface must be cleared", privateField(sender, "inputSurface"))
                assertEquals("drain must not start or invoke onEnded", 0, ended.get())
                assertNoStartupOrDrainFailureLogs(logs)
                assertFalse("health monitor must not be alive", sender.isHealthMonitorAlive())
                assertFalse("overflow worker must not be alive", sender.isOverflowRecoveryAlive())
                awaitNoLiveThreads("video-health", "video-overflow-keyframe", "video-drain")
                assertTrue("owner-closed lease must stay closed", lease.isClosed())
                assertEquals("closed lease must not create another socket", 1, provider.tcpCalls.get())
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leasedStartCancelledRejectsLeaseClosedDuringSocketStateReadWithBlockedSecondSocket() {
        val video = PauseOnIsClosedSocket()
        val blocker = BlockingCloseSocket()
        val sockets = mutableListOf<Socket>(video, blocker)
        val provider = RecordingProvider { sockets.removeAt(0) }
        val lease = SocketLease(provider, {})
        val trackedVideo = lease.tcp()
        val trackedBlocker = lease.tcp()
        assertSame("video socket must be allocated first", video, trackedVideo)
        assertSame("blocking socket must be allocated second", blocker, trackedBlocker)
        val sender = externalSender(port = 1, socketLease = lease, log = {}, onEnded = {})
        setDataSocket(sender, trackedVideo)
        val reader = Executors.newSingleThreadExecutor()
        val closer = Executors.newSingleThreadExecutor()
        var cancelled: Future<Boolean>? = null
        var closing: Future<*>? = null
        try {
            cancelled =
                reader.submit<Boolean> {
                    video.arm(Thread.currentThread(), skip = 0)
                    invokeLeasedStartCancelled(sender, lease)
                }
            assertTrue("reader must pause in final socket state read", video.checkEntered.await(2, TimeUnit.SECONDS))
            closing = closer.submit { lease.close() }
            assertTrue("lease.close must block on the second socket", blocker.closeEntered.await(2, TimeUnit.SECONDS))
            assertTrue("lease closed flag must be published while close is blocked", lease.isClosed())
            assertEquals("video socket must still be open in this window", 0, video.closeCalls.get())
            video.releaseCheck.countDown()
            val result = cancelled.get(2, TimeUnit.SECONDS)
            assertTrue(
                "leasedStartCancelled must report cancellation after lease close began: leaseClosed=${lease.isClosed()}",
                result,
            )
        } finally {
            video.releaseCheck.countDown()
            blocker.releaseClose.countDown()
            runCatching { closing?.get(2, TimeUnit.SECONDS) }
            runCatching { cancelled?.get(2, TimeUnit.SECONDS) }
            reader.shutdownNow()
            closer.shutdownNow()
            sender.stop()
            lease.close()
        }
    }

    @Test(timeout = 15_000L)
    fun externalLeaseCloseDuringFinalCheckWithMultiSocketLeaseCancelsStart() {
        withServer { server ->
            val video = PauseOnIsClosedSocket()
            val blocker = BlockingCloseSocket()
            val sockets = mutableListOf<Socket>(video, blocker)
            val provider = RecordingProvider { sockets.removeAt(0) }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val ended = AtomicInteger()
            val screenSuspended = AtomicInteger()
            var blockerTracked: Socket? = null
            val sender =
                VideoSender(
                    host = "127.0.0.1",
                    dataPort = server.localPort,
                    frameCipher = StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)),
                    width = 640,
                    height = 360,
                    log = { line ->
                        logs += line
                        if (line.startsWith("VIDEO: 外部 CarWith H.264 输入已启动")) {
                            assertFalse("success log must be emitted while lease is still open", lease.isClosed())
                            video.arm(Thread.currentThread(), skip = 1)
                        }
                    },
                    onEnded = { ended.incrementAndGet() },
                    externalVideoSource =
                        object : ExternalVideoSource {
                            override fun requestKeyFrame(): Boolean = false
                        },
                    onScreenOutputSuspended = {
                        screenSuspended.incrementAndGet()
                        if (blockerTracked == null) blockerTracked = lease.tcp()
                    },
                    socketLease = lease,
                )
            val starter = Executors.newSingleThreadExecutor()
            val closer = Executors.newSingleThreadExecutor()
            var startResult: Future<Boolean>? = null
            var closing: Future<*>? = null
            try {
                startResult = starter.submit<Boolean> { sender.start {} }
                assertTrue("final socket check must pause", video.checkEntered.await(3, TimeUnit.SECONDS))
                closing = closer.submit { lease.close() }
                assertTrue("lease.close must block on the second socket", blocker.closeEntered.await(2, TimeUnit.SECONDS))
                assertTrue("lease closed flag must be set while blocked", lease.isClosed())
                assertEquals("video socket must still be open before releasing final check", 0, video.closeCalls.get())
                video.releaseCheck.countDown()
                val started = startResult.get(3, TimeUnit.SECONDS)

                assertFalse("start must fail when lease close begins during final check: logs=$logs", started)
                assertFalse("running must be rolled back", sender.isRunning)
                assertTrue("owned video socket must close", video.isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertEquals("drain must not invoke onEnded", 0, ended.get())
                assertEquals(
                    "success log must occur once, while the lease was open before cancellation",
                    1,
                    logs.count { it.startsWith("VIDEO: 外部 CarWith H.264 输入已启动") },
                )
                assertNoStartupOrDrainFailureLogs(logs)
                assertTrue("health monitor must stop", awaitCondition { !sender.isHealthMonitorAlive() })
                assertFalse("overflow worker must stop", sender.isOverflowRecoveryAlive())
                awaitNoLiveThreads("video-health", "video-overflow-keyframe", "video-external-drain")
                assertTrue("owner-closed lease must remain closed", lease.isClosed())
                assertEquals("closed lease must not acquire another socket", 2, provider.tcpCalls.get())
                assertTrue("screen suspended callback must have run before cancellation", screenSuspended.get() >= 1)
            } finally {
                video.releaseCheck.countDown()
                blocker.releaseClose.countDown()
                runCatching { closing?.get(2, TimeUnit.SECONDS) }
                runCatching { startResult?.get(2, TimeUnit.SECONDS) }
                starter.shutdownNow()
                closer.shutdownNow()
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 15_000L)
    fun encodedLeaseCloseDuringPreSurfaceCheckWithMultiSocketLeaseSkipsSurfaceReady() {
        withServer { server ->
            val video = PauseOnIsClosedSocket()
            val blocker = BlockingCloseSocket()
            val sockets = mutableListOf<Socket>(video, blocker)
            val provider = RecordingProvider { sockets.removeAt(0) }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val surfaceReady = AtomicInteger()
            val surfaceReadyAfterClose = AtomicBoolean(false)
            val prePublishReleased = AtomicInteger()
            val publishedReleased = AtomicInteger()
            var blockerTracked: Socket? = null
            val sender =
                encodedLeasedSender(
                    port = server.localPort,
                    socketLease = lease,
                    log = { line ->
                        logs += line
                        if (line.startsWith("VIDEO: 启动编码器")) {
                            assertFalse("encoder startup log must be emitted while lease is open", lease.isClosed())
                            if (blockerTracked == null) blockerTracked = lease.tcp()
                            video.arm(Thread.currentThread(), skip = 3)
                        }
                    },
                )
            sender.startEncoderForTest = { width, height, fps ->
                assertEquals(640, width)
                assertEquals(360, height)
                assertEquals(30, fps)
                VideoSender.StartEncoderResources(codec = null, surface = Surface(SurfaceTexture(0))) {
                    prePublishReleased.incrementAndGet()
                }
            }
            sender.onVideoResourcesReleasedForTest = { publishedReleased.incrementAndGet() }
            val starter = Executors.newSingleThreadExecutor()
            val closer = Executors.newSingleThreadExecutor()
            var startResult: Future<Boolean>? = null
            var closing: Future<*>? = null
            try {
                startResult =
                    starter.submit<Boolean> {
                        sender.start {
                            surfaceReady.incrementAndGet()
                            if (lease.isClosed()) surfaceReadyAfterClose.set(true)
                        }
                    }
                assertTrue("pre-surface socket check must pause", video.checkEntered.await(3, TimeUnit.SECONDS))
                closing = closer.submit { lease.close() }
                assertTrue("lease.close must block on the second socket", blocker.closeEntered.await(2, TimeUnit.SECONDS))
                assertTrue("lease closed flag must be set while blocked", lease.isClosed())
                assertEquals("video socket must still be open before releasing check", 0, video.closeCalls.get())
                video.releaseCheck.countDown()
                val started = startResult.get(3, TimeUnit.SECONDS)

                assertFalse("encoded start must fail after lease close", started)
                assertEquals("onSurfaceReady must not run after lease close began", 0, surfaceReady.get())
                assertFalse("onSurfaceReady must not observe a closed lease", surfaceReadyAfterClose.get())
                assertEquals("pre-publish release path must not run", 0, prePublishReleased.get())
                assertEquals("published encoder resources must release once", 1, publishedReleased.get())
                assertFalse("running must be rolled back", sender.isRunning)
                assertTrue("owned video socket must close", video.isClosed)
                assertNull("socket field must be cleared", dataSocket(sender))
                assertNull("input surface must be cleared", privateField(sender, "inputSurface"))
                assertNoStartupOrDrainFailureLogs(logs)
                assertFalse("health monitor must not be alive", sender.isHealthMonitorAlive())
                assertFalse("overflow worker must not be alive", sender.isOverflowRecoveryAlive())
                awaitNoLiveThreads("video-health", "video-overflow-keyframe", "video-drain")
                assertTrue("owner-closed lease must remain closed", lease.isClosed())
                assertEquals("closed lease must not acquire another socket", 2, provider.tcpCalls.get())
            } finally {
                video.releaseCheck.countDown()
                blocker.releaseClose.countDown()
                runCatching { closing?.get(2, TimeUnit.SECONDS) }
                runCatching { startResult?.get(2, TimeUnit.SECONDS) }
                starter.shutdownNow()
                closer.shutdownNow()
                sender.stop()
                lease.close()
            }
        }
    }

    @Test
    fun leaseCloseDuringReadyLogSendBufferReadSuppressesSuccessAndClearsSocket() {
        assertLeaseCloseDuringReadyLogBufferRead(closeOnReceive = false)
    }

    @Test
    fun leaseCloseDuringReadyLogReceiveBufferReadSuppressesSuccessAndClearsSocket() {
        assertLeaseCloseDuringReadyLogBufferRead(closeOnReceive = true)
    }

    @Test
    fun leasedSenderGetsBoundTcpThroughLeaseAndStoppingSenderDoesNotCloseLease() {
        withServer { server ->
            val order = CopyOnWriteArrayList<String>()
            val provider =
                RecordingProvider {
                    object : Socket() {
                        override fun connect(
                            endpoint: SocketAddress,
                            timeout: Int,
                        ) {
                            assertTrue("租约 Socket 必须先绑定再 connect", isBound)
                            order += "connect"
                            super.connect(endpoint, timeout)
                        }
                    }.also {
                        it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                        order += "bind"
                    }
                }
            val leaseLogs = CopyOnWriteArrayList<String>()
            val senderLogs = CopyOnWriteArrayList<String>()
            val lease = SocketLease(provider, leaseLogs::add)
            val sender = sender(server.localPort, socketLease = lease, log = senderLogs::add)
            try {
                assertTrue(sender.openDataPort())
                server.accept().use { peer ->
                    assertEquals(1, provider.tcpCalls.get())
                    assertEquals(listOf("bind", "connect"), order)
                    assertEquals(listOf("NETWORK: socket lease active vpn=false"), leaseLogs)
                    assertEquals(1, senderLogs.count { it.startsWith("VIDEO: 数据端口已连通 127.0.0.1:") })
                    assertFalse(provider.sockets.single().isClosed)

                    sender.stop()
                    assertTrue(provider.sockets.single().isClosed)
                    assertFalse("VideoSender 不得关闭共享租约", lease.isClosed())
                    val extra = lease.tcp()
                    try {
                        assertFalse(extra.isClosed)
                        assertEquals(2, provider.tcpCalls.get())
                    } finally {
                        extra.close()
                    }
                    peer.soTimeout = 2_000
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    @Test
    fun closedLeaseReturnsFalseWithoutAcquiringSocketOrLogging() {
        val provider = RecordingProvider { Socket() }
        val leaseLogs = CopyOnWriteArrayList<String>()
        val lease = SocketLease(provider, leaseLogs::add).also { it.close() }
        val senderLogs = CopyOnWriteArrayList<String>()
        val sender = sender(port = 1, socketLease = lease, log = senderLogs::add)

        try {
            assertFalse(sender.openDataPort())
            assertEquals(0, provider.tcpCalls.get())
            assertTrue(leaseLogs.isEmpty())
            assertTrue(senderLogs.isEmpty())
            assertNull(dataSocket(sender))
        } finally {
            sender.stop()
            lease.close()
        }
    }

    @Test(timeout = 10_000L)
    fun leaseCloseDuringConnectClosesPendingSocketWithoutFailureLog() {
        val pending = BlockingConnectSocket()
        val provider = RecordingProvider { pending }
        val lease = SocketLease(provider, {})
        val logs = CopyOnWriteArrayList<String>()
        val sender = sender(port = 1, socketLease = lease, log = logs::add)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Boolean> { sender.openDataPort() }
            assertTrue(pending.connectEntered.await(2, TimeUnit.SECONDS))
            lease.close()
            assertTrue(pending.isClosed)
            pending.releaseConnect.countDown()

            assertFalse(result.get(2, TimeUnit.SECONDS))
            assertTrue(pending.isClosed)
            assertNull(dataSocket(sender))
            assertTrue("取消不得伪装成连接失败：$logs", logs.isEmpty())
        } finally {
            pending.releaseConnect.countDown()
            executor.shutdownNow()
            sender.stop()
            lease.close()
        }
    }

    @Test
    fun leaseCloseAfterConnectBeforePublishDoesNotPublishOrLeakSocket() {
        lateinit var lease: SocketLease
        val socket = DisconnectedSuccessSocket { lease.close() }
        val provider = RecordingProvider { socket }
        lease = SocketLease(provider, {})
        val logs = CopyOnWriteArrayList<String>()
        val sender = sender(port = 1, socketLease = lease, log = logs::add)
        try {
            assertFalse(sender.openDataPort())
            assertTrue(socket.isClosed)
            assertNull(dataSocket(sender))
            assertTrue("连接后关闭租约不得留下成功或失败伪日志：$logs", logs.isEmpty())
        } finally {
            sender.stop()
            lease.close()
        }
    }

    @Test
    fun leaseCloseWhileConfiguringConnectionDoesNotLeakOrEmitTransportFailure() {
        lateinit var lease: SocketLease
        val socket = DisconnectedSuccessSocket {}
        val provider = RecordingProvider { socket }
        lease = SocketLease(provider, {})
        val logs = CopyOnWriteArrayList<String>()
        var closedFromLivenessLog = false
        val sender =
            sender(
                port = 1,
                socketLease = lease,
                log = { line ->
                    logs += line
                    if (line.startsWith("TCP: 视频数据口")) {
                        closedFromLivenessLog = true
                        lease.close()
                    }
                },
            )
        try {
            assertFalse(sender.openDataPort())
            assertTrue("测试必须触发配置阶段的租约关闭", closedFromLivenessLog)
            assertTrue(socket.isClosed)
            assertNull(dataSocket(sender))
            assertTrue(
                "取消不得输出数据口成功或失败伪日志：$logs",
                logs.none { it.startsWith("VIDEO: 数据端口已连通") || it.startsWith("VIDEO: 数据端口连接失败") },
            )
        } finally {
            sender.stop()
            lease.close()
        }
    }

    @Test(timeout = 10_000L)
    fun stopDuringConnectRejectsStalePublicationAndCannotReopenStoppedSender() {
        val pending = BlockingConnectSocket()
        val provider = RecordingProvider { pending }
        val lease = SocketLease(provider, {})
        val logs = CopyOnWriteArrayList<String>()
        val sender = sender(port = 1, socketLease = lease, log = logs::add)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Boolean> { sender.openDataPort() }
            assertTrue(pending.connectEntered.await(2, TimeUnit.SECONDS))
            sender.stop()
            pending.releaseConnect.countDown()

            assertFalse(result.get(2, TimeUnit.SECONDS))
            assertTrue(pending.isClosed)
            assertNull(dataSocket(sender))
            assertTrue("停止竞态不得输出成功或失败伪日志：$logs", logs.isEmpty())
            assertFalse(sender.openDataPort())
            assertEquals(1, provider.tcpCalls.get())
        } finally {
            pending.releaseConnect.countDown()
            executor.shutdownNow()
            sender.stop()
            lease.close()
        }
    }

    @Test
    fun connectFailureClosesCandidateAndRetrySucceedsWithoutLeaking() {
        withServer { server ->
            val providerIndex = AtomicInteger()
            val provider =
                RecordingProvider {
                    if (providerIndex.getAndIncrement() == 0) {
                        object : Socket() {
                            override fun connect(
                                endpoint: SocketAddress,
                                timeout: Int,
                            ): Unit = throw SocketException("connect failed")
                        }
                    } else {
                        Socket()
                    }
                }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val sender = sender(server.localPort, socketLease = lease, log = logs::add)
            try {
                assertFalse(sender.openDataPort())
                assertTrue(provider.sockets[0].isClosed)
                assertNull(dataSocket(sender))
                assertEquals(1, logs.count { it == "VIDEO: 数据端口连接失败 - connect failed" })

                assertTrue(sender.openDataPort())
                server.accept().use { peer ->
                    assertEquals(2, provider.tcpCalls.get())
                    assertFalse(provider.sockets[1].isClosed)
                    assertTrue(sender.openDataPort())
                    assertEquals("幂等复用不得再次申请 Socket", 2, provider.tcpCalls.get())
                    assertEquals(1, logs.count { it.startsWith("VIDEO: 数据端口已连通 127.0.0.1:") })

                    sender.stop()
                    assertTrue(provider.sockets[1].isClosed)
                    assertFalse(lease.isClosed())
                    peer.soTimeout = 2_000
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    @Test
    fun concurrentOpenKeepsOnePublishedSocketAndClosesTheLosingCandidate() {
        withServer { server ->
            val firstEntered = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val providerIndex = AtomicInteger()
            val provider =
                RecordingProvider {
                    val index = providerIndex.getAndIncrement()
                    object : Socket() {
                        override fun connect(
                            endpoint: SocketAddress,
                            timeout: Int,
                        ) {
                            if (index == 0) {
                                firstEntered.countDown()
                                assertTrue(releaseFirst.await(2, TimeUnit.SECONDS))
                            }
                            super.connect(endpoint, timeout)
                        }
                    }.also {
                        it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                    }
                }
            val lease = SocketLease(provider, {})
            val sender = sender(server.localPort, socketLease = lease)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val first = executor.submit<Boolean> { sender.openDataPort() }
                assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
                val second = executor.submit<Boolean> { sender.openDataPort() }
                releaseFirst.countDown()

                assertTrue(first.get(2, TimeUnit.SECONDS))
                assertTrue(second.get(2, TimeUnit.SECONDS))
                assertEquals(2, provider.tcpCalls.get())
                assertEquals("重复打开最终只能保留一个活动数据口", 1, provider.sockets.count { !it.isClosed })
                server.accept().use { peer ->
                    sender.stop()
                    assertTrue(provider.sockets.all { it.isClosed })
                    peer.soTimeout = 2_000
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                releaseFirst.countDown()
                executor.shutdownNow()
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseCloseDuringExistingSocketReuseCheckReturnsFalseWithoutAcquiringAnotherSocket() {
        withServer { server ->
            val socket = PauseAfterClosedCheckSocket()
            val provider = RecordingProvider { socket }
            val lease = SocketLease(provider, {})
            val sender = sender(server.localPort, socketLease = lease)
            val executor = Executors.newSingleThreadExecutor()
            try {
                assertTrue(sender.openDataPort())
                server.accept().use { peer ->
                    socket.arm()
                    val reopened = executor.submit<Boolean> { sender.openDataPort() }
                    assertTrue(socket.closedChecked.await(2, TimeUnit.SECONDS))

                    lease.close()

                    assertFalse("租约已关闭时不得把旧 Socket 当作仍可复用", reopened.get(2, TimeUnit.SECONDS))
                    assertEquals("关闭后不得再向 provider 申请数据口", 1, provider.tcpCalls.get())
                    assertTrue(socket.isClosed)
                    peer.soTimeout = 2_000
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                socket.releaseClosedCheck.countDown()
                executor.shutdownNow()
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseCloseWhileExternalDrainIsBlockedStopsWithoutFailureLogOrEndedCallback() {
        withServer { server ->
            val socket = BlockingWriteSocket()
            val provider = RecordingProvider { socket }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val ended = CountDownLatch(1)
            val sender = externalSender(server.localPort, lease, logs::add) { ended.countDown() }
            try {
                assertTrue(sender.start {})
                server.accept().use { peer ->
                    assertTrue(sender.submitExternalFrame(keyFrame(1)))
                    assertTrue("推流线程必须进入被阻塞的写", socket.writeEntered.await(2, TimeUnit.SECONDS))

                    lease.close()

                    assertTrue(socket.isClosed)
                    assertTrue("租约关闭后 drain 必须自行收尾", awaitCondition { !sender.isRunning })
                    assertTrue(
                        "租约取消不得产生推流失败伪日志：$logs",
                        logs.none { it.contains("外部视频推流中止") || it.contains("VIDEO: 推流中止") },
                    )
                    assertFalse("租约取消不得触发自然结束回调", ended.await(250, TimeUnit.MILLISECONDS))
                    peer.soTimeout = 2_000
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                socket.releaseWrite.countDown()
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseCloseWhileExternalDrainIsIdleStopsWithoutEndedCallbackOrAbortLog() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val ended = CountDownLatch(1)
            val sender = externalSender(server.localPort, lease, logs::add) { ended.countDown() }
            try {
                assertTrue(sender.start {})
                server.accept().use { peer ->
                    lease.close()

                    assertTrue("租约关闭后 drain 必须自行收尾", awaitCondition { !sender.isRunning })
                    assertTrue(provider.sockets.single().isClosed)
                    assertTrue(
                        "空闲 drain 取消不得产生推流失败伪日志：$logs",
                        logs.none { it.contains("外部视频推流中止") || it.contains("VIDEO: 推流中止") },
                    )
                    assertFalse("租约取消不得触发自然结束回调", ended.await(250, TimeUnit.MILLISECONDS))
                    peer.soTimeout = 2_000
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun leaseCloseDuringDrainStopSuppressesEndedNotificationEvenAfterRealWriteFailure() {
        withServer { server ->
            lateinit var lease: SocketLease
            val socket = FailOnWriteSocket { lease.close() }
            val provider = RecordingProvider { socket }
            lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val ended = CountDownLatch(1)
            val sender = externalSender(server.localPort, lease, logs::add) { ended.countDown() }
            try {
                assertTrue(sender.start {})
                server.accept().use { peer ->
                    assertTrue(sender.submitExternalFrame(keyFrame(1)))
                    assertTrue("drain 收尾 stop 必须关闭 Socket", awaitCondition { lease.isClosed() })
                    assertTrue("租约关闭后 drain 必须自行收尾", awaitCondition { !sender.isRunning })
                    assertTrue(
                        "写失败发生在租约关闭之前，真实失败日志应保留：$logs",
                        logs.any { it.contains("外部视频推流中止") },
                    )
                    assertFalse("stop 期间才关闭租约也不得触发 onEnded", ended.await(250, TimeUnit.MILLISECONDS))
                    peer.soTimeout = 2_000
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    @Test(timeout = 10_000L)
    fun receiverCloseWhileLeaseOpenStillNotifiesNaturalEnd() {
        withServer { server ->
            val provider = RecordingProvider { Socket() }
            val lease = SocketLease(provider, {})
            val ended = CountDownLatch(1)
            val sender = externalSender(server.localPort, lease, {}) { ended.countDown() }
            try {
                assertTrue(sender.start {})
                server.accept().use { peer ->
                    peer.close()

                    assertTrue("租约仍开放时接收端关闭应触发自然结束", ended.await(2, TimeUnit.SECONDS))
                    assertFalse(sender.isRunning)
                    assertTrue(provider.sockets.single().isClosed)
                    assertFalse("VideoSender 不得因接收端结束而关闭共享租约", lease.isClosed())
                }
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    private fun sender(
        port: Int,
        socketLease: SocketLease?,
        log: (String) -> Unit = {},
    ): VideoSender =
        VideoSender(
            host = "127.0.0.1",
            dataPort = port,
            frameCipher = StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)),
            width = 640,
            height = 360,
            log = log,
            socketLease = socketLease,
        )

    private fun externalSender(
        port: Int,
        socketLease: SocketLease,
        log: (String) -> Unit,
        onScreenOutputSuspended: (Boolean) -> Unit = {},
        onEnded: () -> Unit,
    ): VideoSender =
        VideoSender(
            host = "127.0.0.1",
            dataPort = port,
            frameCipher = StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)),
            width = 640,
            height = 360,
            log = log,
            onEnded = onEnded,
            externalVideoSource =
                object : ExternalVideoSource {
                    override fun requestKeyFrame(): Boolean = false
                },
            onScreenOutputSuspended = onScreenOutputSuspended,
            socketLease = socketLease,
        )

    private fun encodedLeasedSender(
        port: Int,
        socketLease: SocketLease,
        log: (String) -> Unit,
        onEnded: (() -> Unit)? = null,
    ): VideoSender =
        VideoSender(
            host = "127.0.0.1",
            dataPort = port,
            frameCipher = StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)),
            width = 640,
            height = 360,
            log = log,
            onEnded = onEnded,
            socketLease = socketLease,
        )

    private fun dataSocket(sender: VideoSender): Socket? = privateField(sender, "socket") as Socket?

    private fun setDataSocket(
        sender: VideoSender,
        socket: Socket,
    ) {
        VideoSender::class.java
            .getDeclaredField("socket")
            .apply { isAccessible = true }
            .set(sender, socket)
    }

    private fun invokeLeasedStartCancelled(
        sender: VideoSender,
        lease: SocketLease,
    ): Boolean =
        VideoSender::class.java
            .getDeclaredMethod("leasedStartCancelled", SocketLease::class.java)
            .apply { isAccessible = true }
            .invoke(sender, lease) as Boolean

    private fun privateField(
        sender: VideoSender,
        name: String,
    ): Any? =
        VideoSender::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(sender)

    private fun assertNoStartupOrDrainFailureLogs(logs: List<String>) {
        assertTrue(
            "cancellation must not emit startup/drain failure pseudo-logs: $logs",
            logs.none {
                it.contains("VIDEO: 启动失败") ||
                    it.contains("外部视频推流中止") ||
                    it.contains("VIDEO: 推流中止")
            },
        )
    }

    private fun awaitNoLiveThreads(vararg names: String) {
        assertTrue(
            "threads still alive: ${names.filter { name -> Thread.getAllStackTraces().keys.any { it.isAlive && it.name == name } }}",
            awaitCondition { names.none { name -> Thread.getAllStackTraces().keys.any { it.isAlive && it.name == name } } },
        )
    }

    private fun keyFrame(tag: Int): ExternalVideoFrame =
        ExternalVideoFrame(
            listOf(
                byteArrayOf(0x67, 0x42, 0, 0x1f),
                byteArrayOf(0x68, 0xce.toByte(), 6, 0xe2.toByte()),
                byteArrayOf(0x65, tag.toByte()),
            ).fold(ByteArray(0)) { bytes, nal -> bytes + byteArrayOf(0, 0, 0, 1) + nal },
            keyFrame = true,
            timestampUs = tag.toLong(),
            sps = byteArrayOf(0x67, 0x42, 0, 0x1f),
            pps = byteArrayOf(0x68, 0xce.toByte(), 6, 0xe2.toByte()),
        )

    private fun awaitCondition(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && !condition()) {
            Thread.sleep(10)
        }
        return condition()
    }

    private fun assertLeaseCloseDuringReadyLogBufferRead(closeOnReceive: Boolean) {
        withServer { server ->
            lateinit var lease: SocketLease
            val socket = CloseOnBufferReadSocket(closeOnReceive) { lease.close() }
            val provider = RecordingProvider { socket }
            lease = SocketLease(provider, {})
            val logs = CopyOnWriteArrayList<String>()
            val sender = sender(server.localPort, socketLease = lease, log = logs::add)
            try {
                assertFalse("lease close during ready log must fail open", sender.openDataPort())
                assertTrue("ready-log buffer read must trigger cancellation", socket.triggered.get())
                assertTrue("published socket must be closed", socket.isClosed)
                assertNull("stale socket field must be cleared", dataSocket(sender))
                assertTrue(
                    "success log must be suppressed: $logs",
                    logs.none { it.startsWith("VIDEO: 数据端口已连通") },
                )
                assertTrue(
                    "failure pseudo-log must be suppressed: $logs",
                    logs.none { it.startsWith("VIDEO: 数据端口连接失败") },
                )
                assertFalse("closed lease cannot be retried", sender.openDataPort())
                assertEquals("closed lease must not acquire another socket", 1, provider.tcpCalls.get())
            } finally {
                sender.stop()
                lease.close()
            }
        }
    }

    private fun withServer(block: (ServerSocket) -> Unit) {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            block(server)
        }
    }

    private class RecordingProvider(
        private val next: () -> Socket,
    ) : SocketProvider {
        val tcpCalls = AtomicInteger()
        val sockets = CopyOnWriteArrayList<Socket>()

        override fun tcp(): Socket {
            tcpCalls.incrementAndGet()
            return next().also { sockets += it }
        }

        override fun udp(): DatagramSocket = error("video sender must not create UDP")

        override fun bind(socket: Socket) = error("video sender must not bind caller sockets")

        override fun bind(socket: DatagramSocket) = error("video sender must not bind caller sockets")
    }

    private class BlockingConnectSocket : Socket() {
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)

        override fun connect(
            endpoint: SocketAddress,
            timeout: Int,
        ) {
            connectEntered.countDown()
            assertTrue("测试未释放连接", releaseConnect.await(5, TimeUnit.SECONDS))
            if (isClosed) throw SocketException("Socket closed")
        }

        override fun setTcpNoDelay(on: Boolean) = Unit

        override fun setKeepAlive(on: Boolean) = Unit
    }

    private class BlockingWriteSocket : Socket() {
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)

        override fun getOutputStream(): OutputStream =
            object : OutputStream() {
                override fun write(b: Int) {
                    write(byteArrayOf(b.toByte()), 0, 1)
                }

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    writeEntered.countDown()
                    assertTrue("测试未释放写入", releaseWrite.await(5, TimeUnit.SECONDS))
                    if (this@BlockingWriteSocket.isClosed) throw SocketException("Socket closed")
                }

                override fun flush() = Unit
            }

        override fun close() {
            super.close()
            releaseWrite.countDown()
        }
    }

    private class PauseAfterClosedCheckSocket : Socket() {
        val closedChecked = CountDownLatch(1)
        val releaseClosedCheck = CountDownLatch(1)
        private val armed = AtomicBoolean(false)
        private val pauseOnce = AtomicBoolean(true)

        fun arm() = armed.set(true)

        override fun isClosed(): Boolean {
            val closed = super.isClosed()
            if (armed.get() && pauseOnce.compareAndSet(true, false)) {
                closedChecked.countDown()
                assertTrue("测试未释放 isClosed 检查", releaseClosedCheck.await(5, TimeUnit.SECONDS))
            }
            return closed
        }

        override fun close() {
            super.close()
            releaseClosedCheck.countDown()
        }
    }

    private class PauseOnIsClosedSocket : Socket() {
        val checkEntered = CountDownLatch(1)
        val releaseCheck = CountDownLatch(1)
        val closeCalls = AtomicInteger()
        private val pauseOnce = AtomicBoolean(false)
        private val remainingSkips = AtomicInteger(0)

        @Volatile
        private var armedThread: Thread? = null

        fun arm(
            thread: Thread,
            skip: Int,
        ) {
            remainingSkips.set(skip)
            armedThread = thread
            pauseOnce.set(true)
        }

        override fun isClosed(): Boolean {
            val closed = super.isClosed()
            if (Thread.currentThread() === armedThread && pauseOnce.get()) {
                val previous = remainingSkips.getAndUpdate { if (it > 0) it - 1 else it }
                if (previous == 0 && pauseOnce.compareAndSet(true, false)) {
                    checkEntered.countDown()
                    assertTrue("test did not release isClosed pause", releaseCheck.await(5, TimeUnit.SECONDS))
                }
            }
            return closed
        }

        override fun close() {
            closeCalls.incrementAndGet()
            super.close()
        }
    }

    private class BlockingCloseSocket : Socket() {
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)

        override fun close() {
            closeEntered.countDown()
            assertTrue("test did not release blocking socket close", releaseClose.await(5, TimeUnit.SECONDS))
            super.close()
        }
    }

    private class FailOnWriteSocket(
        private val onClose: () -> Unit,
    ) : Socket() {
        override fun getOutputStream(): OutputStream =
            object : OutputStream() {
                override fun write(b: Int) = throw SocketException("write failed")

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) = throw SocketException("write failed")
            }

        override fun close() {
            super.close()
            onClose()
        }
    }

    private class DisconnectedSuccessSocket(
        private val onConnected: () -> Unit,
    ) : Socket() {
        override fun connect(
            endpoint: SocketAddress,
            timeout: Int,
        ) {
            onConnected()
        }

        override fun setTcpNoDelay(on: Boolean) = Unit

        override fun setKeepAlive(on: Boolean) = Unit
    }

    private class CloseOnBufferReadSocket(
        private val closeOnReceive: Boolean,
        private val onRead: () -> Unit,
    ) : Socket() {
        val triggered = AtomicBoolean(false)

        override fun getSendBufferSize(): Int {
            if (!closeOnReceive && triggered.compareAndSet(false, true)) onRead()
            return super.getSendBufferSize()
        }

        override fun getReceiveBufferSize(): Int {
            if (closeOnReceive && triggered.compareAndSet(false, true)) onRead()
            return super.getReceiveBufferSize()
        }
    }
}
