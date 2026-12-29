package com.mcarplay.app.session

import android.app.Application
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayLivenessMonitor
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.session.StreamPipelineTestSupport.cipher
import com.mcarplay.app.session.StreamPipelineTestSupport.client
import com.mcarplay.app.session.StreamPipelineTestSupport.plan
import com.mcarplay.app.session.StreamPipelineTestSupport.sender
import com.mcarplay.app.session.StreamPipelineTestSupport.setSenderRunning
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Phase 2g-2 J 层：`StreamPipeline` 的发送端槽与主屏流重建三态/原子回滚。
 *
 * 端口全部为假实现；只在需要 `openDataPort()` 成功的分支起一个本机回环 [ServerSocket]，
 * 不触达设备或实车。真实 [VideoSender] 用来观察停止与身份。
 */
class StreamPipelineScreenTest {
    private val ports = FakeStreamPorts()
    private val pipeline = StreamPipeline(ports)
    private val client = client()
    private val hooks = RecordingScreenHooks()
    private val session = pipeline.newFormalSession(Application())

    @Test
    fun senderSlotReadsAndWritesThroughComponent() {
        assertNull(pipeline.sender)
        val first = sender()
        pipeline.sender = first
        assertSame(first, pipeline.sender)
        pipeline.sender = null
        assertNull(pipeline.sender)
    }

    @Test
    fun recoveryReplacementSharesMonotonicFrameTimestampSequence() {
        val senderPlan = plan(hooks)
        val first = pipeline.newScreenSender(senderPlan, AirPlayClient.ScreenStreamInfo(1L, 9, cipher()))
        val replacement = pipeline.newScreenSender(senderPlan, AirPlayClient.ScreenStreamInfo(2L, 9, cipher()))
        try {
            assertSame(first.frameTimestampAllocator, replacement.frameTimestampAllocator)
            val beforeRebuild = first.frameTimestampAllocator.nextNanos()
            val afterRebuild = replacement.frameTimestampAllocator.nextNanos()
            assertTrue("重建后的 sender 必须继续严格递增 PTS", afterRebuild > beforeRebuild)
            assertTrue("PTS 至少前进 1 微秒", afterRebuild >= beforeRebuild + 1_000L)
        } finally {
            first.stop()
            replacement.stop()
        }
    }

    @Test
    fun abortsBeforeAnySideEffectWhenScopeInactive() {
        val port = FakeRecoveryPort().apply { scopeActive = false }
        val original = prepare(port)

        assertEquals(ScreenRecoveryResult.ABORTED, recover())

        assertSame(original, pipeline.sender)
        assertSame(original, pipeline.currentOutput()!!.sender)
        assertEquals(emptyList<String>(), port.calls)
        assertFalse(original.isRunning)
    }

    @Test
    fun abortsWhenOutputSlotIsEmpty() {
        val port = FakeRecoveryPort()
        val original = sender()
        pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session)
        pipeline.sender = original
        pipeline.installRecovery(plan(hooks), client, { session }, null, "display", "a", port)

        assertEquals(ScreenRecoveryResult.ABORTED, recover())

        assertSame(original, pipeline.sender)
        assertNull(pipeline.currentOutput())
        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun abortsWhenSenderSlotIsEmpty() {
        val port = FakeRecoveryPort()
        val original = sender()
        pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session)
        pipeline.publishOutput("a", original)
        pipeline.installRecovery(plan(hooks), client, { session }, null, "display", "a", port)

        assertEquals(ScreenRecoveryResult.ABORTED, recover())

        assertNull(pipeline.sender)
        assertSame(original, pipeline.currentOutput()!!.sender)
        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun abortsWhenClientIsNoLongerCurrent() {
        val port = FakeRecoveryPort().apply { currentClientMatches = false }
        val original = prepare(port)

        assertEquals(ScreenRecoveryResult.ABORTED, recover())

        assertSame(original, pipeline.sender)
        assertSame(original, pipeline.currentOutput()!!.sender)
        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun abortsWhenFormalSessionBindingChanged() {
        val port = FakeRecoveryPort()
        val original = prepare(port, carLife = { null })

        assertEquals(ScreenRecoveryResult.ABORTED, recover())

        assertSame(original, pipeline.sender)
        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun abortsWhenScreenNoLongerOwnedByPhone() {
        val port = FakeRecoveryPort().apply { phoneOwns = false }
        val original = prepare(port)

        assertEquals(ScreenRecoveryResult.ABORTED, recover())

        assertSame(original, pipeline.sender)
        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun failsAndLeavesBothSlotsEmptyWhenTeardownFails() {
        val port = FakeRecoveryPort().apply { teardownResult = false }
        prepare(port, originalRunning = true)

        assertEquals(ScreenRecoveryResult.FAILED, recover())

        assertNull(pipeline.sender)
        assertNull(pipeline.currentOutput())
        assertEquals(listOf("teardown"), port.calls)
        assertTrue("恢复必须经控制器锁端口", ports.lockCalls >= 1)
    }

    @Test
    fun abortsWhenScopeIsLostDuringTeardown() {
        val port =
            FakeRecoveryPort().apply {
                onTeardown = { scopeActive = false }
            }
        prepare(port)

        assertEquals(ScreenRecoveryResult.ABORTED, recover())

        assertNull(pipeline.sender)
        assertNull(pipeline.currentOutput())
        assertEquals(listOf("teardown"), port.calls)
    }

    @Test
    fun resumesInterruptedRebuildWhenReceiverReturnsScreenAgain() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { dataServer ->
            val port =
                FakeRecoveryPort().apply {
                    screenInfo = AirPlayClient.ScreenStreamInfo(7L, dataServer.localPort, cipher())
                    onTeardown = { phoneOwns = false }
                }
            prepare(port, rebuildOnResourceReturn = true)

            assertEquals(ScreenRecoveryResult.ABORTED, recover())
            assertNull(pipeline.sender)
            assertNull(pipeline.currentOutput())

            port.onTeardown = {}
            port.phoneOwns = true
            assertEquals(ScreenRecoveryResult.RESTORED, recover())
            try {
                assertSame(pipeline.sender, pipeline.currentOutput()!!.sender)
                assertEquals(listOf("teardown", "teardown", "run", "record", "restored"), port.calls)
            } finally {
                pipeline.sender?.stop()
            }
        }
    }

    @Test
    fun suspendScreenDetachesSenderStopsStreamTearsDownAndAllowsLaterRebuild() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { dataServer ->
            val port =
                FakeRecoveryPort().apply {
                    phoneOwns = false
                    screenInfo = AirPlayClient.ScreenStreamInfo(8L, dataServer.localPort, cipher())
                }
            prepare(port, originalRunning = true, rebuildOnResourceReturn = true)

            assertTrue(pipeline.suspendScreenOrNull()!!.invoke())
            assertNull(pipeline.sender)
            assertNull(pipeline.currentOutput())
            assertEquals(listOf("teardown"), port.calls)
            assertTrue(hooks.ended.isEmpty())

            // Idempotent when called again while already suspended: no duplicate TEARDOWN
            assertTrue(pipeline.suspendScreenOrNull()!!.invoke())
            assertEquals(listOf("teardown"), port.calls)

            // Changes while suspended but stream slot is already empty: still no duplicate TEARDOWN
            assertTrue(pipeline.suspendScreenOrNull()!!.invoke())
            assertEquals(listOf("teardown"), port.calls)

            // Rebuilds cleanly when screen ownership returns without re-sending TEARDOWN
            port.phoneOwns = true
            assertEquals(ScreenRecoveryResult.RESTORED, recover())
            try {
                assertSame(pipeline.sender, pipeline.currentOutput()!!.sender)
                assertEquals(listOf("teardown", "run", "record", "restored"), port.calls)
            } finally {
                pipeline.sender?.stop()
            }
        }
    }

    @Test
    fun suspendIsIdempotentAfterFailedTeardownRetriesWhenCalledAgain() {
        val port =
            FakeRecoveryPort().apply {
                phoneOwns = false
                teardownResult = false
            }
        prepare(port, originalRunning = true, teardownOnUserReturn = true)

        assertFalse(pipeline.suspendScreenOrNull()!!.invoke())
        assertNull(pipeline.sender)
        assertNull(pipeline.currentOutput())
        assertEquals(listOf("teardown"), port.calls)

        port.teardownResult = true
        assertTrue(pipeline.suspendScreenOrNull()!!.invoke())
        assertEquals(listOf("teardown", "teardown"), port.calls)
    }

    @Test
    fun teardownOnUserReturnAllowsRecoveryWithEmptyPreviousSenderAndNoCarWithEnd() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { dataServer ->
            val port =
                FakeRecoveryPort().apply {
                    phoneOwns = false
                    screenInfo = AirPlayClient.ScreenStreamInfo(11L, dataServer.localPort, cipher())
                }
            val original = prepare(port, originalRunning = true, teardownOnUserReturn = true)

            assertTrue(pipeline.suspendScreenOrNull()!!.invoke())
            assertNull(pipeline.sender)
            assertNull(pipeline.currentOutput())
            assertEquals(listOf("teardown"), port.calls)
            assertTrue(hooks.ended.isEmpty())

            port.phoneOwns = true
            assertEquals(ScreenRecoveryResult.RESTORED, recover())
            try {
                assertTrue(pipeline.sender != null && pipeline.sender !== original)
                assertSame(pipeline.sender, pipeline.currentOutput()!!.sender)
                assertEquals(listOf("teardown", "run", "record", "restored"), port.calls)
                assertTrue(hooks.ended.isEmpty())
            } finally {
                pipeline.sender?.stop()
            }
        }
    }

    @Test
    fun teardownOnUserReturnInstallsSuspendAndClearsWithRecovery() {
        val port = FakeRecoveryPort().apply { phoneOwns = false }
        prepare(port, teardownOnUserReturn = false)
        assertNull(pipeline.suspendScreenOrNull())

        prepare(port, teardownOnUserReturn = true)
        assertTrue(pipeline.suspendScreenOrNull() != null)
        assertTrue(pipeline.recoveryOrNull() != null)
        pipeline.clearRecovery()
        assertNull(pipeline.suspendScreenOrNull())
        assertNull(pipeline.recoveryOrNull())
    }

    @Test
    fun suspendScreenStillStopsDetachedSenderWhenOwnershipReturnsAfterDetach() {
        val delegate = FakeRecoveryPort()
        var ownershipChecks = 0
        val racingPort =
            object : ScreenRecoveryPort by delegate {
                override fun phoneOwnsScreen(client: AirPlayClient): Boolean {
                    ownershipChecks++
                    // 摘除 sender（withControllerLock 清空槽位）后立即模拟并发抢回主屏
                    delegate.phoneOwns = pipeline.sender == null
                    return delegate.phoneOwns
                }
            }
        val original = sender()
        setSenderRunning(original, true)
        pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session)
        pipeline.sender = original
        pipeline.publishOutput("a", original)
        pipeline.installRecovery(plan(hooks), client, { session }, null, "display", "a", racingPort, rebuildOnResourceReturn = true)

        assertFalse(pipeline.suspendScreenOrNull()!!.invoke())
        assertEquals(3, ownershipChecks)
        assertTrue("归还后跳过 TEARDOWN", delegate.calls.isEmpty())
        assertNull(pipeline.sender)
        assertNull(pipeline.currentOutput())
        assertFalse("已摘除的 sender 必须无条件 stop", original.isRunning)
    }

    @Test
    fun suspendScreenIsNotInstalledWithoutRebuildPolicyAndClearedByClearRecovery() {
        val port = FakeRecoveryPort().apply { phoneOwns = false }
        prepare(port, rebuildOnResourceReturn = false)
        assertNull(pipeline.suspendScreenOrNull())

        prepare(port, rebuildOnResourceReturn = true)
        assertTrue(pipeline.suspendScreenOrNull() != null)
        port.phoneOwns = true
        assertFalse(pipeline.suspendScreenOrNull()!!.invoke())
        assertTrue(port.calls.isEmpty())

        pipeline.clearRecovery()
        assertNull(pipeline.recoveryOrNull())
        assertNull(pipeline.suspendScreenOrNull())
    }

    @Test
    fun failsWhenRunScreenStreamReturnsNull() {
        val port = FakeRecoveryPort().apply { screenInfo = null }
        prepare(port)

        assertEquals(ScreenRecoveryResult.FAILED, recover())

        assertNull(pipeline.sender)
        assertNull(pipeline.currentOutput())
        assertEquals(listOf("teardown", "run"), port.calls)
    }

    @Test
    fun abortsAndStopsReplacementWhenClientChangesBeforePublish() {
        val port =
            FakeRecoveryPort().apply {
                screenInfo = unreachableStream()
                onRun = { currentClientMatches = false }
            }
        prepare(port)

        assertEquals(ScreenRecoveryResult.ABORTED, recover())

        assertNull(pipeline.sender)
        assertNull(pipeline.currentOutput())
        assertEquals(listOf("teardown", "run"), port.calls)
    }

    @Test
    fun failsWhenDataPortCannotOpen() {
        val port = FakeRecoveryPort().apply { screenInfo = unreachableStream() }
        prepare(port)

        assertEquals(ScreenRecoveryResult.FAILED, recover())

        assertNull(pipeline.sender)
        assertNull(pipeline.currentOutput())
        assertEquals(listOf("teardown", "run"), port.calls)
    }

    @Test
    fun failsAndRollsBackReplacementWhenRecordFails() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { dataServer ->
            val port =
                FakeRecoveryPort().apply {
                    screenInfo = AirPlayClient.ScreenStreamInfo(7L, dataServer.localPort, cipher())
                    recordResult = false
                }
            prepare(port)

            assertEquals(ScreenRecoveryResult.FAILED, recover())

            assertNull(pipeline.sender)
            assertNull(pipeline.currentOutput())
            assertEquals(listOf("teardown", "run", "record"), port.calls)
            assertTrue("失败回滚必须经控制器锁端口", ports.lockCalls >= 2)
        }
    }

    @Test
    fun activeScreenSenderForwardsVideoActivityAndEndToClientMonitor() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val endpoint =
                com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint(
                    ssid = "test",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = peer.port,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = null,
                    ipAddresses = listOf("127.0.0.1"),
                )
            val liveClient = AirPlayClient(endpoint, log = {})
            try {
                assertTrue(liveClient.reconnect())
                ports.client = liveClient

                val stale = pipeline.newScreenSender(plan(hooks), AirPlayClient.ScreenStreamInfo(1L, 9, cipher()))
                val active = pipeline.newScreenSender(plan(hooks), AirPlayClient.ScreenStreamInfo(2L, 9, cipher()))
                pipeline.sender = active

                // Stale sender callbacks must not affect active client's media liveness
                invokeVideoCallback(stale, "onVideoFrameSent", 512)
                assertEquals(
                    AirPlayLivenessMonitor.State.IDLE,
                    liveClient.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state,
                )
                invokeVideoCallback(stale, "onEnded")
                assertFalse(liveClient.livenessSnapshot().confirmedDisconnected)

                // Active sender forwards frame activity & termination
                invokeVideoCallback(active, "onVideoFrameSent", 1024)
                assertEquals(
                    AirPlayLivenessMonitor.State.HEALTHY,
                    liveClient.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state,
                )
                invokeVideoCallback(active, "onEnded")
                val endedSnap = liveClient.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.CONFIRMED_DISCONNECTED, endedSnap.overallState)
                assertEquals(AirPlayLivenessMonitor.Channel.MEDIA_STREAM, endedSnap.dominantChannel)
                assertEquals("video_ended", endedSnap.confirmedDisconnectReason)
                assertEquals(listOf(512, 1024), hooks.frames)
                assertEquals(listOf(stale, active), hooks.ended)
            } finally {
                liveClient.close()
            }
        }
    }

    @Test
    fun activeScreenSenderForwardsScreenPauseAndResumeToClientMonitor() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val endpoint =
                com.mcarplay.app.iap2.Iap2SenderSession.CarPlayEndpoint(
                    ssid = "test",
                    passphrase = "",
                    channel = 0,
                    securityType = 0,
                    airPlayPort = peer.port,
                    deviceIdentifier = null,
                    publicKey = null,
                    sourceVersion = null,
                    ipAddresses = listOf("127.0.0.1"),
                )
            val liveClient = AirPlayClient(endpoint, log = {})
            val clock =
                java.util.concurrent.atomic
                    .AtomicLong(1_000L)
            liveClient.configureLivenessForTest(nowMillis = { clock.get() })
            try {
                assertTrue(liveClient.reconnect())
                ports.client = liveClient

                val stale = pipeline.newScreenSender(plan(hooks), AirPlayClient.ScreenStreamInfo(1L, 9, cipher()))
                val active = pipeline.newScreenSender(plan(hooks), AirPlayClient.ScreenStreamInfo(2L, 9, cipher()))
                pipeline.sender = active

                invokeVideoCallback(active, "onVideoFrameSent", 512)
                assertEquals(
                    AirPlayLivenessMonitor.State.HEALTHY,
                    liveClient.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state,
                )

                // Stale sender pause must not suspend active client monitor
                invokeVideoBooleanCallback(stale, "onScreenOutputSuspended", true)
                assertEquals(
                    AirPlayLivenessMonitor.State.HEALTHY,
                    liveClient.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state,
                )

                // Active sender pause suspends watchdog across long silence; resume restores HEALTHY with silentMs=0
                invokeVideoBooleanCallback(active, "onScreenOutputSuspended", true)
                clock.set(200_000L)
                val pausedSnap = liveClient.livenessSnapshot()
                assertEquals(AirPlayLivenessMonitor.State.HEALTHY, pausedSnap.overallState)
                assertEquals(AirPlayLivenessMonitor.State.IDLE, pausedSnap.channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]?.state)

                invokeVideoBooleanCallback(active, "onScreenOutputSuspended", false)
                val resumedMedia = liveClient.livenessSnapshot().channels[AirPlayLivenessMonitor.Channel.MEDIA_STREAM]
                assertEquals(AirPlayLivenessMonitor.State.HEALTHY, resumedMedia?.state)
                assertEquals(0L, resumedMedia?.silentMs)
                assertEquals(listOf(true, true, false), hooks.suspended)
            } finally {
                liveClient.close()
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeVideoBooleanCallback(
        target: VideoSender,
        fieldName: String,
        arg: Boolean,
    ) {
        val field = VideoSender::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
        val callback = field.get(target) as (Boolean) -> Unit
        callback.invoke(arg)
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeVideoCallback(
        target: VideoSender,
        fieldName: String,
        arg: Int? = null,
    ) {
        val field = VideoSender::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
        val callback = field.get(target)
        if (arg != null) {
            (callback as (Int) -> Unit).invoke(arg)
        } else {
            (callback as () -> Unit).invoke()
        }
    }

    private fun unreachableStream(): AirPlayClient.ScreenStreamInfo = AirPlayClient.ScreenStreamInfo(7L, 9, cipher())

    /** 安装恢复闭包并预先发布一个输出；返回原发送端以便断言未被误停/误换。 */
    private fun prepare(
        port: FakeRecoveryPort,
        originalRunning: Boolean = false,
        carLife: () -> CarLifeSession? = { session },
        rebuildOnResourceReturn: Boolean = false,
        teardownOnUserReturn: Boolean = false,
    ): VideoSender {
        val original = sender()
        if (originalRunning) setSenderRunning(original, true)
        pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session)
        pipeline.sender = original
        pipeline.publishOutput("a", original)
        pipeline.installRecovery(
            plan(hooks),
            client,
            carLife,
            null,
            "display",
            "a",
            port,
            rebuildOnResourceReturn,
            teardownOnUserReturn,
        )
        return original
    }

    private fun recover(): ScreenRecoveryResult = pipeline.recoveryOrNull()!!.invoke()
}
