package com.mcarplay.app.session

/**
 * 本次连接的音频选择。
 *
 * [UNSET] 与 [VIDEO_ONLY] 的 [enabled] 都是 false，但前者需要「启动连接」前弹窗询问，
 * 后者是用户已明确选择仅推视频，权限补授等后续流程必须沿用、不得重复询问。
 */
internal enum class AudioSelection(
    val enabled: Boolean,
) {
    UNSET(false),
    ENABLED(true),
    VIDEO_ONLY(false),
}

/** 「启动连接」在音频选择点上的动作。 */
internal enum class AudioStartDecision {
    ASK,
    START_ENABLED,
    START_VIDEO_ONLY,
}

/**
 * 只有尚未选择（且没有已生效的开启声音）时才弹窗。
 * 首页已开启与弹窗已确认的选择都在快照里，后续权限授予后继续时直接沿用。
 */
internal fun audioStartDecision(
    selection: AudioSelection,
    audioEnabled: Boolean,
): AudioStartDecision =
    when {
        audioEnabled || selection == AudioSelection.ENABLED -> AudioStartDecision.START_ENABLED
        selection == AudioSelection.VIDEO_ONLY -> AudioStartDecision.START_VIDEO_ONLY
        else -> AudioStartDecision.ASK
    }
