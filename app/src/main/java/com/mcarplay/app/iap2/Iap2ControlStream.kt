package com.mcarplay.app.iap2

/** 保留控制消息首片和末片各自的链路 ACK，供需要确认请求归属的流程使用。 */
internal class Iap2ControlStream(
    private val parser: Iap2Csm.Parser = Iap2Csm.Parser(),
) {
    data class Message(
        val frame: Iap2Csm.Frame,
        val firstAcknowledgement: Int?,
        val lastAcknowledgement: Int?,
    )

    private var partialAcknowledgement: Int? = null

    fun offer(
        bytes: ByteArray,
        acknowledgement: Int?,
    ): List<Message> {
        val firstAcknowledgement = if (parser.hasIncompleteFrame) partialAcknowledgement else acknowledgement
        val frames = parser.offer(bytes)
        partialAcknowledgement =
            when {
                !parser.hasIncompleteFrame -> null
                // 无完整消息时沿用最早的 ACK，覆盖跨包帧头及非法长度后的重新同步。
                frames.isEmpty() -> firstAcknowledgement
                else -> acknowledgement
            }
        return frames.mapIndexed { index, frame ->
            Message(frame, if (index == 0) firstAcknowledgement else acknowledgement, acknowledgement)
        }
    }
}
