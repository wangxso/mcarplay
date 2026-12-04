package com.mcarplay.app.ui

import com.mcarplay.app.bt.AutoReconnectGuard

/**
 * 首页重连引导只跟随当前目标车机的既有熔断状态。
 *
 * 启动残留屏检查、残留屏提示或非空闲状态优先，查询与展示都让位；自动/未知目标传入 null，
 * 由 facade 回退到任意活动熔断，文案保持针对“目标车机”而不指向某一台已识别设备。
 */
internal fun reconnectGuidanceBlock(
    heroIdle: Boolean,
    residualPending: Boolean,
    startupCheckRunning: Boolean,
    selectedAddress: String?,
    activeBlockForTarget: (String?) -> AutoReconnectGuard.Block?,
): AutoReconnectGuard.Block? {
    if (!heroIdle || residualPending || startupCheckRunning) return null
    return activeBlockForTarget(selectedAddress)
}
