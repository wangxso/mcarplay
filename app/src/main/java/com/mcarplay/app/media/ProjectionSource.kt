package com.mcarplay.app.media

/**
 * 统一投影源契约（S1，Issue #205）。
 *
 * 内容源（CarWith、模拟源，以及未来独立接入的 CarLife）只负责把视频访问单元、音频事件与结束
 * 事件推给 [ProjectionOutput]，并通过这里暴露的少量控制面接受接收端反向操作。源本身不持有
 * [com.mcarplay.app.video.VideoSender] / AudioSender，也不决定本轮是否仍在推流；这些仍由
 * [ProjectionOutput] 的持有者（会话编排层）按轮次与源租约裁决。
 *
 * [attach] 只建立绑定，不启动源；[detach] 解除绑定后，源必须停止向旧输出回调。
 */
interface ProjectionSource {
    val displayWidth: Int

    val displayHeight: Int

    val isVideoRunning: Boolean

    /** 绑定本轮输出；返回 false 表示已有其它输出或源不接受该绑定。 */
    fun attach(output: ProjectionOutput): Boolean

    fun detach()

    fun requestKeyFrame(): Boolean

    fun sendTouch(
        x: Int,
        y: Int,
        down: Boolean,
    ): Boolean

    fun sendHardKey(keyCode: Int): Boolean = false

    fun setNightMode(night: Boolean): Boolean = false

    /** 停止源并解除绑定；重复调用幂等。 */
    fun stop() {
        detach()
    }
}
