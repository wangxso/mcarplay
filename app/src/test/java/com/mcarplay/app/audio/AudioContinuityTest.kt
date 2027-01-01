package com.mcarplay.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.PortUnreachableException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * MCA-324 / #339：PCM 断流、静音补偿与同步发送错误分离的确定性测试。
 *
 * 全程使用虚拟时钟、脚本化外部 PCM 来源和脚本化同步发送结果，不依赖真实计时器或网络；
 * 断言同时覆盖事件字段、聚合限频、stop 后旧流隔离与压力下有界输出。
 */
class AudioContinuityTest {
    private data class Observation(
        val name: String,
        val attrs: Map<String, Any>,
    )

    private class RecordingSink : AudioObservationSink {
        val events = CopyOnWriteArrayList<Observation>()

        override fun emit(
            name: String,
            attrs: Map<String, Any>,
        ) {
            events += Observation(name, attrs.toMap())
        }

        fun named(name: String): List<Observation> = events.filter { it.name == name }
    }

    private class VirtualClock(
        var nowNanos: Long = 0L,
    )

    /**
     * 按虚拟时钟送整帧 PCM 的上游：帧 i 的名义到达时刻为 `i * frameSamples / sampleRate`；
     * [inGap] 命中的帧视为 CarWith 断流期间没有送达（断流样本不会补发）。
     */
    private class ScriptedPcmSource(
        private val sampleRate: Int,
        private val frameSamples: Int,
        private val frameBytes: Int,
        private val durationNanos: Long,
        private val clock: VirtualClock,
        private val inGap: (Long) -> Boolean = { false },
        private val pattern: Byte = 0x2A,
    ) : ExternalPcmFrameSource {
        private var frameIndex = 0L
        private var ready = false

        override fun assemble(frame: ByteArray): Boolean {
            if (!ready) {
                val at = nextArrival() ?: return false
                if (at <= clock.nowNanos) {
                    frame.fill(pattern)
                    frameIndex++
                    ready = true
                }
            }
            return ready
        }

        override fun onRealFrameSent() {
            ready = false
        }

        override fun onGapStarted() {
            ready = false
        }

        override fun await(nanos: Long) = Unit

        private fun nominalTime(index: Long): Long = index * frameSamples * 1_000_000_000L / sampleRate

        /** 下一次不被断流吞掉的帧到达时刻；没有更多帧则为 null。 */
        fun nextArrival(): Long? {
            while (true) {
                val at = nominalTime(frameIndex)
                if (at >= durationNanos) return null
                if (!inGap(at)) return at
                frameIndex++
            }
        }
    }

    private class GapResult(
        val reporter: AudioContinuityReporter,
        val runner: ExternalAudioPacerRunner,
        val sink: RecordingSink,
    )

    /**
     * 用与 `AudioSender.runExternalLoop` 相同的步进循环驱动 [ExternalAudioPacerRunner]：
     * `Wait` 时推进虚拟时钟到下一个帧到达或等待期限；`Send`/`Fill` 记录本地发送结果。
     */
    private fun simulateExternalLoop(
        gapStartNanos: Long?,
        gapMs: Long?,
        sampleRate: Int,
        frameSamples: Int,
        frameBytes: Int,
        durationNanos: Long,
        codec: AudioCodec,
        streamType: Long,
        sink: RecordingSink = RecordingSink(),
        minPaddingIntervalNanos: Long = AudioContinuityReporter.DEFAULT_PADDING_INTERVAL_NANOS,
        onSendResult: (frameIndex: Long, real: Boolean) -> Boolean = { _, _ -> true },
    ): GapResult {
        val clock = VirtualClock(0L)
        val gapEndNanos = gapStartNanos?.let { it + (gapMs ?: 0L) * 1_000_000L }
        val inGap: (Long) -> Boolean = { at ->
            gapStartNanos != null && gapEndNanos != null && at >= gapStartNanos && at < gapEndNanos
        }
        val source =
            ScriptedPcmSource(
                sampleRate = sampleRate,
                frameSamples = frameSamples,
                frameBytes = frameBytes,
                durationNanos = durationNanos,
                clock = clock,
                inGap = inGap,
            )
        val reporter =
            AudioContinuityReporter(
                streamId = "test-stream",
                sampleRate = sampleRate,
                frameSamples = frameSamples.toLong(),
                frameBytes = frameBytes,
                codec = codec,
                streamType = streamType,
                minPaddingIntervalNanos = minPaddingIntervalNanos,
                sink = sink,
            )
        val epoch = reporter.beginStream(0L, "external_pcm")
        var sendIndex = 0L
        val runner =
            ExternalAudioPacerRunner(
                sampleRate = sampleRate,
                samplesPerFrame = frameSamples,
                frameBytes = frameBytes,
                startupDelayNanos = 0L,
                silenceFadeMs = 0,
                observations = reporter,
                epoch = epoch,
                clock = { clock.nowNanos },
                sendFrame = { _, real ->
                    val result = onSendResult(sendIndex++, real)
                    result
                },
            )
        while (clock.nowNanos < durationNanos) {
            when (val step = runner.step(source)) {
                is ExternalAudioPacerRunner.Step.Wait -> {
                    val wake = clock.nowNanos + step.nanos
                    val next = source.nextArrival()
                    clock.nowNanos =
                        if (step.frameReady || next == null) {
                            wake
                        } else {
                            minOf(wake, maxOf(next, clock.nowNanos + 1L))
                        }
                }
                is ExternalAudioPacerRunner.Step.Send -> if (!step.sent) break
                is ExternalAudioPacerRunner.Step.Fill -> if (!step.sent) break
                is ExternalAudioPacerRunner.Step.Skip -> Unit
            }
        }
        return GapResult(reporter, runner, sink)
    }

    @Test
    fun gapSizesMatchAccumulatedPaddingFramesAndFloorMs() {
        // #296 报告的四段断流（AAC-LC 48kHz / 1024 采样帧，即实际协商档位 t102/media）。
        // 48kHz 下 1 帧 = 1024/48000 = 21.333…ms；补帧总量与 floor(gapMs) 的关系如下。
        val aacExpected =
            linkedMapOf(
                448L to 21L, // 21 × 1024 / 48000 = 448.000ms（恰好整毫秒）
                1962L to 92L, // 92 × 1024 / 48000 = 1962.667ms，floor=1962ms，误差 +0.667ms
                16192L to 759L, // 759 × 1024 / 48000 = 16192.000ms
                55914L to 2621L, // 2621 × 1024 / 48000 = 55914.667ms，floor=55914ms，误差 +0.667ms
            )
        val pcmExpected =
            linkedMapOf(
                448L to 56L, // 56 × 352 / 44100 = 446.984ms，floor=446ms，误差 -1.016ms
                1962L to 246L, // 246 × 352 / 44100 = 1963.537ms，floor=1963ms，误差 +1.537ms
                16192L to 2029L, // 2029 × 352 / 44100 = 16195.193ms，floor=16195ms，误差 +3.193ms
                55914L to 7005L, // 7005 × 352 / 44100 = 55912.925ms，floor=55912ms，误差 -1.075ms
            )
        assertGapTable(
            expected = aacExpected,
            sampleRate = 48_000,
            frameSamples = 1024,
            frameBytes = 1024 * AudioSender.CHANNELS * 2,
            codec = AudioCodec.AAC_LC,
            streamType = 102L,
            maxErrorFrames = 1.0,
        )
        assertGapTable(
            expected = pcmExpected,
            sampleRate = 44_100,
            frameSamples = AudioSender.SAMPLES_PER_PACKET,
            frameBytes = AudioSender.PACKET_BYTES,
            codec = AudioCodec.PCM,
            streamType = 100L,
            maxErrorFrames = 2.0,
        )
    }

    /**
     * 逐段断流核对：补帧数 × 帧长核算实际补静音时长，并与名义 gapMs 比较量化/取整误差。
     *
     * 误差来源：
     * 1) 事件 `gapMs` 由累计补帧样本数向下取整到毫秒（与既有日志一致，截断误差在 [0,1)ms）；
     * 2) 补帧按帧槽对齐（帧长 21.333ms 或 7.982ms）+ 120ms 补静音宽限，断流起止会量化到
     *    帧槽边界，因此实际补帧时长相对名义断流可差不足 2 个帧长；表内逐值断言。
     */
    private fun assertGapTable(
        expected: Map<Long, Long>,
        sampleRate: Int,
        frameSamples: Int,
        frameBytes: Int,
        codec: AudioCodec,
        streamType: Long,
        maxErrorFrames: Double,
    ) {
        val gapStart = 2_000_000_000L
        val frameMs = frameSamples * 1000.0 / sampleRate
        for ((gapMs, expectedFrames) in expected) {
            val duration = gapStart + gapMs * 1_000_000L + 2_000_000_000L
            val result =
                simulateExternalLoop(
                    gapStartNanos = gapStart,
                    gapMs = gapMs,
                    sampleRate = sampleRate,
                    frameSamples = frameSamples,
                    frameBytes = frameBytes,
                    durationNanos = duration,
                    codec = codec,
                    streamType = streamType,
                )
            val sink = result.sink
            assertEquals("$gapMs ms: one gap", 1, sink.named(AudioObservationNames.SOURCE_GAP).size)
            assertEquals("$gapMs ms: gaps counted by pacer", 1L, result.runner.gapCount)
            assertEquals("$gapMs ms: continuous control has no skip", 0L, result.runner.skippedFrames)
            val resumed = sink.named(AudioObservationNames.SOURCE_RESUMED)
            assertEquals("$gapMs ms: one resume", 1, resumed.size)
            val attrs = resumed.single().attrs
            val frames = attrs.long(AudioContinuityReporter.EVENT_ATTR_COMPENSATED_FRAMES)
            assertEquals("$gapMs ms compensated frames", expectedFrames, frames)
            assertEquals("$gapMs ms pacer filled frames", expectedFrames, result.runner.filledFrames)
            assertEquals(
                "$gapMs ms compensated samples",
                expectedFrames * frameSamples,
                attrs.long(AudioContinuityReporter.EVENT_ATTR_COMPENSATED_SAMPLES),
            )
            assertEquals(
                "$gapMs ms compensated bytes",
                expectedFrames * frameBytes,
                attrs.long("compensatedBytes"),
            )
            assertEquals(AudioContinuityReporter.UNIT_FRAME, attrs[AudioContinuityReporter.EVENT_ATTR_COMPENSATED_UNIT])
            val floorMs = expectedFrames * frameSamples * 1000L / sampleRate
            assertEquals("$gapMs ms floor gapMs", floorMs, attrs.long(AudioContinuityReporter.EVENT_ATTR_GAP_MS))
            // 舍入/量化误差说明：精确补帧时长与名义断流之差必须在帧槽量化范围内。
            val exactMs = expectedFrames * frameSamples * 1000.0 / sampleRate
            val exactErrorMs = exactMs - gapMs
            assertTrue(
                "$gapMs ms: exact error ${"%.3f".format(exactErrorMs)}ms exceeds $maxErrorFrames frames ($frameMs ms)",
                abs(exactErrorMs) < maxErrorFrames * frameMs,
            )
            // floorMs 相对精确值只向下取整，误差在 [0,1)ms。
            assertTrue(exactMs - floorMs >= 0.0 && exactMs - floorMs < 1.0 + 1e-9)
            assertEquals("$gapMs ms: streamId", "test-stream", attrs[AudioContinuityReporter.EVENT_ATTR_STREAM_ID])
            assertEquals("$gapMs ms: sampleRate", sampleRate, attrs["sampleRate"])
            assertEquals("$gapMs ms: frameSamples", frameSamples.toLong(), attrs["frameSamples"])
            assertEquals(codec.name, attrs["codec"])
            assertEquals(streamType, attrs["streamType"])
            assertEquals("LOCAL_PCM_INPUT", attrs["recoveryScope"])
            assertFalse("$gapMs ms: source resume is not remote delivery", attrs["remoteDeliveryObserved"] as Boolean)
            assertFalse("$gapMs ms: padding is not remote packet loss", attrs["remotePacketLoss"] as Boolean)
            assertEquals("SOURCE_INPUT", attrs["lossDomain"])
        }
    }

    @Test
    fun continuousInputEmitsNoSourceGapPaddingOrResumedEvents() {
        for ((sampleRate, frameSamples, frameBytes, codec, streamType) in listOf(
            AudioConfig(48_000, 1024, 1024 * AudioSender.CHANNELS * 2, AudioCodec.AAC_LC, 102L),
            AudioConfig(44_100, AudioSender.SAMPLES_PER_PACKET, AudioSender.PACKET_BYTES, AudioCodec.PCM, 100L),
        )) {
            val result =
                simulateExternalLoop(
                    gapStartNanos = null,
                    gapMs = null,
                    sampleRate = sampleRate,
                    frameSamples = frameSamples,
                    frameBytes = frameBytes,
                    durationNanos = 10_000_000_000L,
                    codec = codec,
                    streamType = streamType,
                )
            assertTrue("continuous ${codec.name} must not emit events: ${result.sink.events}", result.sink.events.isEmpty())
            assertEquals(0L, result.runner.filledFrames)
            assertEquals(0L, result.runner.skippedFrames)
        }
    }

    private data class AudioConfig(
        val sampleRate: Int,
        val frameSamples: Int,
        val frameBytes: Int,
        val codec: AudioCodec,
        val streamType: Long,
    )

    @Test
    fun paddingDuringPcmGapIsLocalSourceLossNotRemotePacketLoss() {
        val result =
            simulateExternalLoop(
                gapStartNanos = 2_000_000_000L,
                gapMs = 1_962L,
                sampleRate = 48_000,
                frameSamples = 1024,
                frameBytes = 1024 * AudioSender.CHANNELS * 2,
                durationNanos = 6_000_000_000L,
                codec = AudioCodec.AAC_LC,
                streamType = 102L,
            )
        val padding = result.sink.named(AudioObservationNames.SOURCE_PADDING)
        val gap = result.sink.named(AudioObservationNames.SOURCE_GAP)
        val resumed = result.sink.named(AudioObservationNames.SOURCE_RESUMED)
        assertTrue("padding must be reported during a gap", padding.isNotEmpty())
        assertEquals(1, gap.size)
        assertEquals(1, resumed.size)
        for (event in padding + gap) {
            assertFalse("padding/gap is not a remote packet loss", event.attrs["remotePacketLoss"] as Boolean)
            assertEquals("SOURCE_INPUT", event.attrs["lossDomain"])
        }
        // 补静音属于本地填充：真实 PCM 输入为未观测/本地填充，而不是远端断包。
        assertEquals("UNOBSERVED", gap.single().attrs["inputKind"])
        assertTrue(padding.all { it.attrs["inputKind"] == "LOCAL_PADDING" })
        assertEquals("REAL_PCM", resumed.single().attrs["inputKind"])
        // 没有任何同步发送错误事件由 PCM 断流产生。
        assertEquals(0, result.sink.named(AudioObservationNames.SYNC_ERROR).size)
        assertEquals(0, result.sink.named(AudioObservationNames.SYNC_RECOVERED).size)
        // 后续 padding 事件聚合累计补帧，最后 resumed 给出本次断流总量。
        val frames = padding.map { it.attrs.long(AudioContinuityReporter.EVENT_ATTR_COMPENSATED_FRAMES) }
        assertEquals(frames.sorted(), frames)
        assertEquals(92L, resumed.single().attrs.long(AudioContinuityReporter.EVENT_ATTR_COMPENSATED_FRAMES))
    }

    private fun syncSetup(graceMillis: Long = 3_000L): Triple<SyncSendPolicy, AudioSyncObserver, RecordingSink> {
        val clock = VirtualClock(0L)
        val sink = RecordingSink()
        val reporter =
            AudioContinuityReporter(
                streamId = "sync-stream",
                sampleRate = 48_000,
                frameSamples = 1024,
                frameBytes = 1024 * AudioSender.CHANNELS * 2,
                codec = AudioCodec.AAC_LC,
                streamType = 102L,
                sink = sink,
            )
        val epoch = reporter.beginStream(0L, "external_pcm")
        val policy = SyncSendPolicy(graceMillis = graceMillis)
        val observer = AudioSyncObserver(policy, reporter, epoch, nowNanos = { clock.nowNanos })
        return Triple(policy, observer, sink)
    }

    @Test
    fun alternatingTransientSyncFailuresReportErrorThenLocalRecoveryPerEpisode() {
        val clock = VirtualClock(0L)
        val sink = RecordingSink()
        val reporter = syncReporter(sink)
        val epoch = reporter.beginStream(0L, "external_pcm")
        val policy = SyncSendPolicy()
        val observer = AudioSyncObserver(policy, reporter, epoch, nowNanos = { clock.nowNanos })
        val transient = IOException("Network is unreachable")
        val outcomes = mutableListOf<SyncSendPolicy.Outcome>()
        repeat(4) { cycle ->
            clock.nowNanos = (cycle * 2L + 1L) * 1_000_000_000L
            outcomes += observer.onSendFailure(transient)
            clock.nowNanos = (cycle * 2L + 2L) * 1_000_000_000L
            outcomes += observer.onSendSuccess()
            // 正常成功不产生额外恢复事件。
            clock.nowNanos += 500_000_000L
            outcomes += observer.onSendSuccess()
        }
        assertTrue((outcomes[0] as SyncSendPolicy.Outcome.TransientRetry).firstFailure)
        assertTrue(((outcomes[1] as SyncSendPolicy.Outcome.TransientRecovered).dropped) == 1)
        assertEquals(SyncSendPolicy.Outcome.None, outcomes[2])
        val errors = sink.named(AudioObservationNames.SYNC_ERROR)
        val recovered = sink.named(AudioObservationNames.SYNC_RECOVERED)
        assertEquals(4, errors.size)
        assertEquals(4, recovered.size)
        assertEquals(List(4) { 1L }, errors.map { it.attrs.long(AudioContinuityReporter.EVENT_ATTR_CONSECUTIVE_FAILURES) })
        assertEquals(List(4) { 1L }, recovered.map { it.attrs.long(AudioContinuityReporter.EVENT_ATTR_CONSECUTIVE_FAILURES) })
        assertTrue(errors.all { it.attrs["errorCategory"] == SyncFailureKind.TRANSIENT.name })
        assertTrue(recovered.all { it.attrs["errorCategory"] == SyncFailureKind.TRANSIENT.name })
        assertTrue(recovered.all { it.attrs["recoveryKind"] == SyncRecoveryKind.TRANSIENT.name })
        assertTrue(recovered.all { it.attrs["recoveryScope"] == "LOCAL_WRITE" })
        assertTrue(recovered.all { it.attrs["remoteDeliveryObserved"] == false })
        assertEquals(0, sink.named(AudioObservationNames.SOURCE_GAP).size)
    }

    @Test
    fun refusedPortAlternatingFailureSuccessDoesNotEmitFalseRecovery() {
        val clock = VirtualClock(0L)
        val sink = RecordingSink()
        val reporter = syncReporter(sink)
        val epoch = reporter.beginStream(0L, "external_pcm")
        val policy = SyncSendPolicy()
        val observer = AudioSyncObserver(policy, reporter, epoch, nowNanos = { clock.nowNanos })
        val refused = PortUnreachableException("sendto failed: ECONNREFUSED (Connection refused)")
        clock.nowNanos = 1_000_000_000L
        assertTrue(observer.onSendFailure(refused) is SyncSendPolicy.Outcome.EnteredDegraded)
        clock.nowNanos = 2_000_000_000L
        assertTrue(observer.onSendSuccess() is SyncSendPolicy.Outcome.DegradedConfirm)
        clock.nowNanos = 3_000_000_000L
        assertTrue(observer.onSendFailure(refused) is SyncSendPolicy.Outcome.RetryDegraded)
        clock.nowNanos = 4_000_000_000L
        assertTrue(observer.onSendSuccess() is SyncSendPolicy.Outcome.DegradedConfirm)
        assertEquals("单次成功仍不退出降级", SyncSendPolicy.State.DEGRADED, policy.state)
        assertEquals(0, sink.named(AudioObservationNames.SYNC_RECOVERED).size)
        clock.nowNanos = 5_000_000_000L
        val recovered = observer.onSendSuccess()
        assertTrue(recovered is SyncSendPolicy.Outcome.DegradedRecovered)
        val events = sink.named(AudioObservationNames.SYNC_RECOVERED)
        assertEquals(1, events.size)
        assertEquals(SyncRecoveryKind.DEGRADED.name, events.single().attrs["recoveryKind"])
        assertEquals(SyncFailureKind.PORT_REFUSED.name, events.single().attrs["errorCategory"])
        assertEquals(2L, events.single().attrs.long(AudioContinuityReporter.EVENT_ATTR_CONSECUTIVE_FAILURES))
        val errors = sink.named(AudioObservationNames.SYNC_ERROR)
        assertEquals("首个失败立即上报，5s 内再次失败被聚合", 1, errors.size)
        assertEquals(1L, errors.single().attrs.long(AudioContinuityReporter.EVENT_ATTR_CONSECUTIVE_FAILURES))
    }

    @Test
    fun continuousSyncFailuresAreThrottledAndRecoverOnlyAfterPolicyConfirmsRecovery() {
        val clock = VirtualClock(0L)
        val sink = RecordingSink()
        val reporter = syncReporter(sink)
        val epoch = reporter.beginStream(0L, "external_pcm")
        val policy = SyncSendPolicy(graceMillis = 60_000L)
        val observer = AudioSyncObserver(policy, reporter, epoch, nowNanos = { clock.nowNanos })
        val transient = IOException("Network is unreachable")
        // 20 次连续短暂失败（每 1s 一次），超过 5s 聚合间隔，但未超过 60s 宽限。
        repeat(20) { index ->
            clock.nowNanos = (index + 1L) * 1_000_000_000L
            assertTrue(observer.onSendFailure(transient) is SyncSendPolicy.Outcome.TransientRetry)
        }
        clock.nowNanos = 21_000_000_000L
        val recovered = observer.onSendSuccess()
        assertTrue(recovered is SyncSendPolicy.Outcome.TransientRecovered)
        assertEquals(20, (recovered as SyncSendPolicy.Outcome.TransientRecovered).dropped)
        val errors = sink.named(AudioObservationNames.SYNC_ERROR)
        // 1s, 6s, 11s, 16s 上报；其余聚合，事件数远小于失败次数。
        assertEquals(4, errors.size)
        assertTrue("错误事件必须被限频：${errors.size}", errors.size < 20)
        assertEquals(listOf(1L, 6L, 11L, 16L), errors.map { it.attrs.long(AudioContinuityReporter.EVENT_ATTR_CONSECUTIVE_FAILURES) })
        assertTrue(errors.drop(1).all { it.attrs.long("suppressedEvents") > 0L })
        assertEquals(SyncFailureKind.TRANSIENT.name, errors.last().attrs["errorCategory"])
        val recoveredEvents = sink.named(AudioObservationNames.SYNC_RECOVERED)
        assertEquals(1, recoveredEvents.size)
        val attrs = recoveredEvents.single().attrs
        assertEquals(20L, attrs.long(AudioContinuityReporter.EVENT_ATTR_CONSECUTIVE_FAILURES))
        assertEquals(20_000L, attrs.long(AudioContinuityReporter.EVENT_ATTR_GAP_MS))
        assertEquals(SyncFailureKind.TRANSIENT.name, attrs["errorCategory"])
        // 同步错误属于同步写入域，不是 PCM 断流。
        assertTrue(sink.named(AudioObservationNames.SOURCE_GAP).isEmpty())
        assertTrue(sink.named(AudioObservationNames.SOURCE_PADDING).isEmpty())
        assertTrue(sink.named(AudioObservationNames.SOURCE_RESUMED).isEmpty())
        assertEquals("SYNC_WRITE", attrs["lossDomain"])
        assertFalse(attrs["remotePacketLoss"] as Boolean)
    }

    @Test
    fun continuousRefusedPortReportsCumulativeFailuresThenDegradedRecovery() {
        val clock = VirtualClock(0L)
        val sink = RecordingSink()
        val reporter = syncReporter(sink)
        val epoch = reporter.beginStream(0L, "external_pcm")
        val policy = SyncSendPolicy()
        val observer = AudioSyncObserver(policy, reporter, epoch, nowNanos = { clock.nowNanos })
        val refused = IOException("sendto failed: ECONNREFUSED")
        // 首次进入降级 + 30s 持续重试失败。
        clock.nowNanos = 0L
        assertTrue(observer.onSendFailure(refused) is SyncSendPolicy.Outcome.EnteredDegraded)
        for (index in 1..30) {
            clock.nowNanos = index * 1_000_000_000L
            assertTrue(observer.onSendFailure(refused) is SyncSendPolicy.Outcome.RetryDegraded)
        }
        val errors = sink.named(AudioObservationNames.SYNC_ERROR)
        assertEquals(7, errors.size) // 0s,5s,...,30s
        assertEquals(
            (0..30 step 5).map {
                (it + 1).toLong()
            },
            errors.map { it.attrs.long(AudioContinuityReporter.EVENT_ATTR_CONSECUTIVE_FAILURES) },
        )
        assertTrue(errors.all { it.attrs["errorCategory"] == SyncFailureKind.PORT_REFUSED.name })
        assertEquals(0, sink.named(AudioObservationNames.SYNC_RECOVERED).size)
        // 降级期间需要连续两次成功探测才算恢复；单次成功只聚合确认。
        clock.nowNanos = 40_000_000_000L
        assertTrue(observer.onSendSuccess() is SyncSendPolicy.Outcome.DegradedConfirm)
        assertEquals(0, sink.named(AudioObservationNames.SYNC_RECOVERED).size)
        clock.nowNanos = 41_000_000_000L
        assertTrue(observer.onSendSuccess() is SyncSendPolicy.Outcome.DegradedRecovered)
        val recovered = sink.named(AudioObservationNames.SYNC_RECOVERED)
        assertEquals(1, recovered.size)
        val attrs = recovered.single().attrs
        assertEquals(31L, attrs.long(AudioContinuityReporter.EVENT_ATTR_CONSECUTIVE_FAILURES))
        assertEquals(SyncRecoveryKind.DEGRADED.name, attrs["recoveryKind"])
        assertEquals(SyncFailureKind.PORT_REFUSED.name, attrs["errorCategory"])
        assertEquals(41_000L, attrs.long(AudioContinuityReporter.EVENT_ATTR_GAP_MS))
        // 单次成功不产生恢复；恢复后下一次成功也不重复上报。
        clock.nowNanos += 1_000_000_000L
        assertEquals(SyncSendPolicy.Outcome.None, observer.onSendSuccess())
        assertEquals(1, sink.named(AudioObservationNames.SYNC_RECOVERED).size)
    }

    @Test
    fun noPcmGapWithSyncErrorsReportsOnlySyncNamespace() {
        val clock = VirtualClock(0L)
        val sink = RecordingSink()
        val reporter =
            AudioContinuityReporter(
                streamId = "sync-only",
                sampleRate = 48_000,
                frameSamples = 1024,
                frameBytes = 1024 * AudioSender.CHANNELS * 2,
                codec = AudioCodec.AAC_LC,
                streamType = 102L,
                sink = sink,
            )
        val epoch = reporter.beginStream(0L, "external_pcm")
        // 连续 PCM 输入（无断流），同时注入同步失败/恢复三组结果。
        val result =
            simulateExternalLoop(
                gapStartNanos = null,
                gapMs = null,
                sampleRate = 48_000,
                frameSamples = 1024,
                frameBytes = 1024 * AudioSender.CHANNELS * 2,
                durationNanos = 5_000_000_000L,
                codec = AudioCodec.AAC_LC,
                streamType = 102L,
                sink = sink,
                onSendResult = { _, _ ->
                    clock.nowNanos += 1_000_000L
                    true
                },
            )
        val policy = SyncSendPolicy()
        val syncObserver = AudioSyncObserver(policy, reporter, epoch, nowNanos = { clock.nowNanos })
        clock.nowNanos = 1_000_000_000L
        syncObserver.onSendFailure(IOException("Network is unreachable"))
        clock.nowNanos = 2_000_000_000L
        syncObserver.onSendSuccess()
        clock.nowNanos = 3_000_000_000L
        syncObserver.onSendFailure(PortUnreachableException("ECONNREFUSED"))
        clock.nowNanos = 4_000_000_000L
        syncObserver.onSendFailure(PortUnreachableException("ECONNREFUSED"))
        assertNotNull(result.reporter)
        assertTrue(sink.named(AudioObservationNames.SOURCE_GAP).isEmpty())
        assertTrue(sink.named(AudioObservationNames.SOURCE_PADDING).isEmpty())
        assertTrue(sink.named(AudioObservationNames.SOURCE_RESUMED).isEmpty())
        val syncNames =
            sink.events
                .map { it.name }
                .filter { it.startsWith("sender.audio.sync.") }
        assertTrue(syncNames.isNotEmpty())
        assertTrue(sink.events.all { it.name.startsWith("sender.audio.sync.") })
        assertTrue(sink.events.all { it.attrs["remotePacketLoss"] == false })
        assertTrue(sink.events.all { it.attrs["lossDomain"] == "SYNC_WRITE" })
    }

    @Test
    fun stoppedStreamIgnoresLateOldEpochAndNextStreamIsIsolated() {
        val sink = RecordingSink()
        val reporter =
            AudioContinuityReporter(
                streamId = "stream-lifecycle",
                sampleRate = 48_000,
                frameSamples = 1024,
                frameBytes = 1024 * AudioSender.CHANNELS * 2,
                codec = AudioCodec.AAC_LC,
                streamType = 102L,
                sink = sink,
            )
        val oldEpoch = reporter.beginStream(0L, "external_pcm")
        reporter.onPaddingFrame(oldEpoch, 1_000_000_000L)
        assertTrue(sink.events.isNotEmpty())
        val beforeStop = sink.events.size
        reporter.endStream()
        // stop 后旧 epoch 的迟到回调（发送线程/同步线程）一律丢弃，不再上报旧流。
        reporter.onPaddingFrame(oldEpoch, 2_000_000_000L)
        reporter.onRealSourceFrame(oldEpoch, 3_000_000_000L)
        reporter.onSyncFailure(oldEpoch, 3_000_000_000L, SyncFailureKind.TRANSIENT)
        reporter.onSyncRecovered(oldEpoch, 4_000_000_000L, SyncRecoveryKind.TRANSIENT, 1L)
        assertEquals(beforeStop, sink.events.size)

        val newEpoch = reporter.beginStream(5_000_000_000L, "external_pcm")
        assertTrue(newEpoch != oldEpoch)
        reporter.onPaddingFrame(oldEpoch, 6_000_000_000L)
        assertEquals(beforeStop, sink.events.size)
        reporter.onPaddingFrame(newEpoch, 7_000_000_000L)
        assertEquals(beforeStop + 2, sink.events.size)
        val newGap = sink.events.drop(beforeStop).first { it.name == AudioObservationNames.SOURCE_GAP }
        assertEquals(2_000L, newGap.attrs.long(AudioContinuityReporter.EVENT_ATTR_ELAPSED_MS))
        assertEquals("stream-lifecycle", newGap.attrs[AudioContinuityReporter.EVENT_ATTR_STREAM_ID])
        // 再次 stop 后新流事件也立即停止。
        reporter.endStream()
        val afterSecondStop = sink.events.size
        reporter.onPaddingFrame(newEpoch, 8_000_000_000L)
        assertEquals(afterSecondStop, sink.events.size)
    }

    @Test
    fun stressKeepsEventOutputAndPcmQueueBounded() {
        // 输入队列：容量有界，持续提交大量数据块只会丢弃最旧块。
        val source = ExternalPcmQueueSource(capacity = 16)
        repeat(100_000) { index ->
            source.submit(ByteArray(4) { (index + it).toByte() })
        }
        assertEquals(16, source.queuedChunks())

        // 事件聚合：500,000 帧补静音（10 小时模拟 48k/1024 帧）在 1s 聚合间隔下只输出
        // 约 36000 条 padding，而不是逐帧 500,000 条；没有事件队列。
        val sink = RecordingSink()
        val reporter =
            AudioContinuityReporter(
                streamId = "stress",
                sampleRate = 48_000,
                frameSamples = 1024,
                frameBytes = 1024 * AudioSender.CHANNELS * 2,
                codec = AudioCodec.AAC_LC,
                streamType = 102L,
                minPaddingIntervalNanos = 1_000_000_000L,
                sink = sink,
            )
        val epoch = reporter.beginStream(0L, "external_pcm")
        val frameNanos = 1024L * 1_000_000_000L / 48_000
        val frames = 500_000
        for (index in 0 until frames) {
            reporter.onPaddingFrame(epoch, index * frameNanos)
        }
        val paddingEvents = sink.named(AudioObservationNames.SOURCE_PADDING).size
        // 500,000 帧 × 1024/48000 ≈ 10,666.7 s；按 1s 聚合输出约 10,667 条，远小于逐帧数量。
        assertTrue("padding events must be aggregated: $paddingEvents", paddingEvents <= frames / 40 + 10)
        assertTrue("padding events must still be emitted: $paddingEvents", paddingEvents in 10_000..11_000)
        val lastPadding = sink.named(AudioObservationNames.SOURCE_PADDING).last()
        assertTrue(lastPadding.attrs.long(AudioContinuityReporter.EVENT_ATTR_COMPENSATED_FRAMES) <= 500_000L)
        assertEquals(1, sink.named(AudioObservationNames.SOURCE_GAP).size)

        // 同步失败：1,000,000 次连续失败在 5s 聚合间隔下只输出约 4 天/5s 量级的有界事件。
        val syncSink = RecordingSink()
        val syncReporter =
            AudioContinuityReporter(
                streamId = "stress-sync",
                sampleRate = 48_000,
                frameSamples = 1024,
                frameBytes = 1024 * AudioSender.CHANNELS * 2,
                codec = AudioCodec.AAC_LC,
                streamType = 102L,
                sink = syncSink,
            )
        val syncEpoch = syncReporter.beginStream(0L, "external_pcm")
        val step = 100_000_000L // 100ms
        val failures = 1_000_000
        for (index in 0 until failures) {
            syncReporter.onSyncFailure(syncEpoch, index * step, SyncFailureKind.PORT_REFUSED)
        }
        val errorEvents = syncSink.named(AudioObservationNames.SYNC_ERROR).size
        assertTrue("sync error events must be throttled: $errorEvents", errorEvents <= failures / 20)
    }

    @Test
    fun audioSenderExternalGapReportsThroughInjectedSinkWithoutRemoteLoss() {
        java.net.DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 2_000
            val sink = RecordingSink()
            // 该集成用例只验证 AudioSender 接线与停止闸门，使用真实单调节拍；确定性节拍由上方
            // fake clock 用例覆盖。
            val sender =
                AudioSender(
                    host = "127.0.0.1",
                    dataPort = receiver.localPort,
                    streamKey = ByteArray(32) { (it * 7 + 1).toByte() },
                    log = {},
                    sampleRate = 48_000,
                    codec = AudioCodec.PCM,
                    streamType = 100L,
                    silenceFadeMs = 0,
                    observationSink = sink,
                    streamIdFactory = { "sender-test-stream" },
                )
            try {
                assertTrue(sender.startExternalSource())
                // 真实本地 UDP 发送第一帧，然后等待超过补静音宽限后停止。
                sender.submitExternalPcm(ByteArray(AudioSender.PACKET_BYTES) { 0x11 })
                receiver.receive(java.net.DatagramPacket(ByteArray(4096), 4096))
                Thread.sleep(260L)
                val gaps = sink.named(AudioObservationNames.SOURCE_GAP)
                assertTrue("expected source gap event", gaps.isNotEmpty())
                assertTrue(sink.named(AudioObservationNames.SOURCE_PADDING).isNotEmpty())
                assertTrue(gaps.all { it.attrs["remotePacketLoss"] == false })
                assertTrue(gaps.all { it.attrs["lossDomain"] == "SOURCE_INPUT" })
                assertTrue(gaps.all { it.attrs["streamId"] == "sender-test-stream" })
            } finally {
                sender.stopExternalSource()
            }
            val afterStop = sink.events.size
            // stop 后不再上报旧流。
            Thread.sleep(80L)
            assertEquals(afterStop, sink.events.size)
        }
    }

    private fun syncReporter(sink: RecordingSink): AudioContinuityReporter =
        AudioContinuityReporter(
            streamId = "sync-stream",
            sampleRate = 48_000,
            frameSamples = 1024,
            frameBytes = 1024 * AudioSender.CHANNELS * 2,
            codec = AudioCodec.AAC_LC,
            streamType = 102L,
            sink = sink,
        )

    private fun Map<String, Any>.long(key: String): Long = (this[key] as Number).toLong()
}
