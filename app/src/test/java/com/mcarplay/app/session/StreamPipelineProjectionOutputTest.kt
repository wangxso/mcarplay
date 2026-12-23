package com.mcarplay.app.session

import com.mcarplay.app.carlife.CarLifeAudioEvent
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.media.SourceAudioChannel
import com.mcarplay.app.media.SourceAudioEvent
import com.mcarplay.app.video.ExternalVideoFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** S1（Issue #205）：生产消费路径的共享回调、轮次隔离与零拷贝断言。 */
class StreamPipelineProjectionOutputTest {
    private val timeline = RecordingTimeline()
    private val audio = ArrayList<Pair<CarLifeChannel, CarLifeAudioEvent>>()
    private val ends = ArrayList<String>()
    private var returnToCarCalls = 0
    private val video = RecordingVideoSink()

    private fun output(current: () -> Boolean = { true }): ProjectionMediaOutput =
        ProjectionMediaOutput(
            attempt = "round",
            video = video,
            timeline = timeline,
            log = {},
            audio = { channel, event -> audio += channel to event },
            onEnded = { ends += it },
            onReturnToCar = { returnToCarCalls++ },
            isCurrent = current,
        )

    @Test
    fun videoFrameKeepsReferencesAndJoinsOnlyOnIdr() {
        val output = output()
        video.newSize = true
        val sps = StreamPipelineTestSupport.sps720
        val pps = StreamPipelineTestSupport.pps
        val data = StreamPipelineTestSupport.annexB(sps, pps, StreamPipelineTestSupport.idr)

        output.onVideoFrame(
            ExternalVideoFrame(
                data = StreamPipelineTestSupport.annexB(StreamPipelineTestSupport.slice),
                keyFrame = false,
                timestampUs = 0,
            ),
        )
        assertTrue("P frame before IDR must be dropped", video.frames.isEmpty())

        output.onVideoFrame(ExternalVideoFrame(data = data, keyFrame = true, timestampUs = 33_333, sps = sps, pps = pps))

        val submitted = video.frames.single()
        assertSame("data must not be copied", data, submitted.data)
        assertSame("SPS must not be copied", sps, submitted.sps)
        assertSame("PPS must not be copied", pps, submitted.pps)
        assertEquals(1, output.gate.joins)
        assertEquals(1, timeline.frames)
        assertEquals(listOf("CARWITH_VIDEO_FORMAT 1280x720"), timeline.notes)
    }

    @Test
    fun subSecondPtsSurvivesSharedConsumptionWithoutRepackingFrame() {
        val output = output()
        val idrFrame =
            ExternalVideoFrame(
                data =
                    StreamPipelineTestSupport.annexB(
                        StreamPipelineTestSupport.sps720,
                        StreamPipelineTestSupport.pps,
                        StreamPipelineTestSupport.idr,
                    ),
                keyFrame = true,
                timestampUs = 16_667,
                sps = StreamPipelineTestSupport.sps720,
                pps = StreamPipelineTestSupport.pps,
            )

        output.onVideoFrame(idrFrame)

        assertSame("已接入后不得为消费重复包装 ExternalVideoFrame", idrFrame, video.frames.single())
        assertEquals(16_667L, video.frames.single().timestampUs)

        val interFrame =
            ExternalVideoFrame(
                data = StreamPipelineTestSupport.annexB(StreamPipelineTestSupport.slice),
                keyFrame = false,
                timestampUs = 50_000,
                sps = StreamPipelineTestSupport.sps720,
                pps = StreamPipelineTestSupport.pps,
            )
        output.onVideoFrame(interFrame)

        assertSame("非 IDR 帧同样保留原对象与 PTS", interFrame, video.frames.last())
        assertEquals(listOf(16_667L, 50_000L), video.frames.map { it.timestampUs })
        assertEquals("每个被接收的访问单元都必须计入节拍", 2, timeline.frames)
    }

    @Test
    fun parameterSetInjectionKeepsSubSecondPtsAndCachedReferences() {
        val output = output()
        val sps = StreamPipelineTestSupport.sps720
        val pps = StreamPipelineTestSupport.pps
        val frame =
            ExternalVideoFrame(
                data = StreamPipelineTestSupport.annexB(StreamPipelineTestSupport.idr),
                keyFrame = true,
                timestampUs = 16_667,
                sps = sps,
                pps = pps,
            )

        output.onVideoFrame(frame)

        val submitted = video.frames.single()
        assertNotSame("补参数集只允许复制 data", frame.data, submitted.data)
        assertSame("SPS 必须保留缓存引用", sps, submitted.sps)
        assertSame("PPS 必须保留缓存引用", pps, submitted.pps)
        assertEquals("补参数集不得改写微秒 PTS", 16_667L, submitted.timestampUs)
        assertEquals(1, output.gate.joins)
        assertEquals(1, timeline.frames)
    }

    @Test
    fun pcmKeepsPayloadReferenceThroughAudioCallback() {
        val output = output()
        val pcm = byteArrayOf(4, 5, 6, 7)

        output.onAudioEvent(SourceAudioEvent.Format(SourceAudioChannel.MEDIA, 48_000, 2, 16))
        output.onAudioEvent(SourceAudioEvent.Pcm(SourceAudioChannel.MEDIA, pcm, 48_000, 2))

        assertEquals(
            listOf("CARWITH_AUDIO_FORMAT channel=MEDIA rate=48000 channels=2 bits=16"),
            timeline.notes,
        )
        assertEquals(listOf(4), timeline.mediaBytes)
        val received = audio.last().second as CarLifeAudioEvent.Pcm
        assertSame("PCM payload must not be copied", pcm, received.littleEndian)
    }

    @Test
    fun endedRoundDropsLateMediaButStillReportsEnd() {
        var current = true
        val output = output(current = { current })

        output.onVideoFrame(idrFrame(1L))
        assertEquals(1, video.frames.size)

        current = false
        output.onVideoFrame(idrFrame(2L))
        output.onAudioEvent(SourceAudioEvent.Pcm(SourceAudioChannel.MEDIA, byteArrayOf(1), 48_000, 2))
        output.onEnded("source_closed")

        assertEquals("late video from an ended round must be isolated", 1, video.frames.size)
        assertTrue("late audio from an ended round must be isolated", audio.isEmpty())
        assertEquals(listOf("source_closed"), ends)
    }

    @Test
    fun staleRoundDropsLateReturnToCar() {
        var current = true
        val output = output(current = { current })

        output.onReturnToCar()
        assertEquals("当前轮返回车机必须上抛", 1, returnToCarCalls)

        current = false
        output.onReturnToCar()
        output.onEnded("source_closed")

        assertEquals("旧轮迟到的返回车机不得改变全局模式", 1, returnToCarCalls)
        assertEquals("旧轮结束仍须上抛给租约持有者", listOf("source_closed"), ends)
    }

    @Test
    fun failedSubmitResetsGateUntilNextIdr() {
        val output = output()
        video.accept = false

        output.onVideoFrame(idrFrame(1L))
        assertEquals(1, output.gate.joins)

        video.accept = true
        output.onVideoFrame(
            ExternalVideoFrame(StreamPipelineTestSupport.annexB(StreamPipelineTestSupport.slice), keyFrame = false, timestampUs = 1),
        )
        assertTrue(video.frames.isEmpty())

        output.onVideoFrame(idrFrame(2L))
        assertEquals(2, output.gate.joins)
        assertEquals(1, video.frames.size)
    }

    private fun idrFrame(timestampUs: Long): ExternalVideoFrame =
        ExternalVideoFrame(
            data =
                StreamPipelineTestSupport.annexB(
                    StreamPipelineTestSupport.sps720,
                    StreamPipelineTestSupport.pps,
                    StreamPipelineTestSupport.idr,
                ),
            keyFrame = true,
            timestampUs = timestampUs,
            sps = StreamPipelineTestSupport.sps720,
            pps = StreamPipelineTestSupport.pps,
        )

    private class RecordingVideoSink : ProjectionVideoSink {
        val frames = ArrayList<ExternalVideoFrame>()
        var accept = true
        var newSize = false

        override fun isNewSourceSize(
            width: Int,
            height: Int,
        ): Boolean = newSize

        override fun setVideoDimensions(
            width: Int,
            height: Int,
        ) = Unit

        override fun submit(frame: ExternalVideoFrame): Boolean {
            if (accept) frames += frame
            return accept
        }
    }

    private class RecordingTimeline : ProjectionTimelinePort {
        var frames = 0
        val notes = ArrayList<String>()
        val mediaBytes = ArrayList<Int>()

        override fun sourceFrame(attempt: String) {
            frames++
        }

        override fun note(
            attempt: String,
            note: String,
        ) {
            notes += note
        }

        override fun media(
            attempt: String,
            video: Boolean,
            bytes: Int,
        ) {
            mediaBytes += bytes
        }
    }
}
