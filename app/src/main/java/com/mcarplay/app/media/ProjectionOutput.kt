package com.mcarplay.app.media

import com.mcarplay.app.video.ExternalVideoFrame

/**
 * 统一投影输出契约（S1，Issue #205）。
 *
 * 真实 CarWith 源与模拟源都只通过这一个接口输出内容；接收方负责有界队列、IDR 接入门控、
 * 时间线统计与最终发送。实现必须把回调转到既有发送链，不新增逐帧拷贝或阻塞 I/O。
 */
interface ProjectionOutput {
    /** 一个完整 H.264 访问单元；[ExternalVideoFrame.sps]/[ExternalVideoFrame.pps] 是源缓存的最近参数集。 */
    fun onVideoFrame(frame: ExternalVideoFrame)

    fun onAudioEvent(event: SourceAudioEvent)

    fun onEnded(reason: String)

    /** CarWith 侧「返回车机」控制事件；没有该控制面的源不会触发。 */
    fun onReturnToCar() = Unit
}
