package com.mcarplay.app.session

import android.app.Application
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeFrame
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.session.StreamPipelineTestSupport.annexB
import com.mcarplay.app.session.StreamPipelineTestSupport.idr
import com.mcarplay.app.session.StreamPipelineTestSupport.pps
import com.mcarplay.app.session.StreamPipelineTestSupport.sender
import com.mcarplay.app.session.StreamPipelineTestSupport.slice
import com.mcarplay.app.session.StreamPipelineTestSupport.sps720
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** S1（Issue #205）：真实 CarWith 会话经统一投影契约进入原有门控与发送链。 */
class StreamPipelineProjectionContractTest {
    private val ports = FakeStreamPorts()
    private val pipeline = StreamPipeline(ports)

    @Test
    fun carWithSessionRoutesVideoThroughProjectionContract() {
        val session = pipeline.newFormalSession(Application())
        assertTrue(pipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, session))
        pipeline.publishOutput("projection", sender(running = true))

        session.handleVideo(videoFrame(timestamp = 1, payload = annexB(sps720, pps, idr)))
        // 时间戳推进才冲刷最后一个 NAL；这正是真实视频口的访问单元切分方式。
        session.handleVideo(videoFrame(timestamp = 2, payload = annexB(slice)))

        assertEquals("真实 CarWith 源必须经适配器进入同一 IDR 门控", 1, pipeline.currentOutput()!!.gate.joins)
        assertEquals(1, ports.sourceFrames)
        assertTrue(ports.notes.any { it.second == "CARWITH_VIDEO_FORMAT 1280x720" })
    }

    private fun videoFrame(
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
}
