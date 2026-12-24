package com.mcarplay.app.session

import android.net.Network
import android.os.SystemClock
import com.mcarplay.app.CtrlInviteEvidence
import com.mcarplay.app.VideoEndCapture
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.DisplaySurfaceReport
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarWithVideoNegotiation
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ScreenReturnStrategy
import com.mcarplay.app.media.ProjectionSource
import com.mcarplay.app.video.ExternalVideoSource
import com.mcarplay.app.video.VideoSender
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class BuiltScreenPlan(
    val plan: ScreenSenderPlan,
    val width: Int,
    val height: Int,
    val scalePercent: Int,
    val targetFps: Int,
)

internal interface AttemptScreenPlanPort {
    var lastEnvironmentSampleAtMs: Long

    fun carLife(): CarLifeSession?

    fun currentCarLife(): CarLifeSession?

    /** 当前正式投影源；生产实现由 StreamPipeline 的源租约提供。 */
    fun currentProjectionSource(): ProjectionSource? = null

    fun closeDashboard()

    fun isCurrentClient(): Boolean

    fun isCurrentVideoSender(sender: VideoSender): Boolean

    fun currentNetwork(): Network?

    fun currentCtrlInviteEvidence(): CtrlInviteEvidence<Network>?

    fun onScreenOutputSuspended(suspended: Boolean)

    fun onVideoFrameSent(bytes: Int)

    fun onFirstVideoFrame()

    fun onEnvironmentSampleDue()

    fun reportPanelExperiment(
        target: Pair<Int, Int>,
        actualWidth: Int,
        actualHeight: Int,
        lastReported: AtomicReference<Pair<Int, Int>?>,
    )

    fun handleVideoEnded(capture: VideoEndCapture<VideoSender, CarLifeSession>)

    fun onScreenStreamEndedOnSameNetwork(inviteBeforeStream: CtrlInviteEvidence<Network>?)

    fun appendLog(line: String)
}

/**
 * 屏幕发送计划工厂：收敛缩放/画布上限收敛、[ScreenSenderPlan] 与逐实例 [ScreenSenderHooks]。
 *
 * 构建结果只包含本轮只读计划与画布参数；成员绑定与收尾副作用通过 [AttemptScreenPlanPort] 活读，
 * 不复制会话所有权或引入新锁。
 */
internal class AttemptScreenPlanFactory(
    private val nowUptimeMillis: () -> Long = { SystemClock.uptimeMillis() },
    private val environmentSampleMs: Long,
) {
    fun build(
        attempt: Attempt,
        client: AirPlayClient,
        setup: AirPlayClient.SetupInfo,
        host: String,
        screenPolicy: ReceiverCompatibility.Policy,
        useDashboard: Boolean,
        scalePercent: Int,
        targetFps: Int,
        negotiation: CarWithVideoNegotiation.Decision? = null,
        physicalLayoutFallback: ((VideoSender) -> Unit)? = null,
        port: AttemptScreenPlanPort,
    ): BuiltScreenPlan {
        val scope = attempt.scope
        val scale = scalePercent / 100f
        // C4-3 生效几何只切换 CarPlay 投影；仪表盘继续使用实验前的显示尺寸（#186 的
        // 仪表盘 DPI 与投影分辨率行为保持不变）。
        val geometry = setup.streamGeometry
        // 仪表盘有自己的 DPI/投影分辨率路径（#186）：C4-3 只作用于 CarPlay 投影。
        val streamGeometryApplies = geometry != null && !useDashboard
        val baseWidth = if (useDashboard) setup.legacyDisplayWidth else setup.displayWidth
        val baseHeight = if (useDashboard) setup.legacyDisplayHeight else setup.displayHeight
        // 缩放后向下对齐偶数（H.264 要求）：虚拟屏/合成器/编码器
        // 三方必须同一尺寸，故在源头对齐（VideoSender 内另有兜底）
        val streamW = ((baseWidth * scale).toInt().coerceAtLeast(320) / 2) * 2
        val streamH = ((baseHeight * scale).toInt().coerceAtLeast(180) / 2) * 2
        // 缩放后的画布才是交给编码器的最终尺寸。实验面板/生效几何可能把它推到编码器
        // 无法承受的规模（2288×1728@160% ≈ 10.1MP），这里按资源上限收敛；
        // 被缩小时「实际发送尺寸」判定会如实报告实验未生效（PR #78 P2）。
        val (fittedW, fittedH) =
            if (setup.experimentalPanelGeometry != null || streamGeometryApplies) {
                DisplaySurfaceReport.fitWithinCanvasLimits(streamW, streamH)
            } else {
                streamW to streamH
            }
        if (fittedW != streamW || fittedH != streamH) {
            port.appendLog(
                "DISPLAY: 实验画布 ${streamW}x$streamH 超出资源上限 → 收敛为 " +
                    "${fittedW}x$fittedH（不会再请求 ${streamW}x$streamH）",
            )
        }
        val effectiveW = fittedW
        val effectiveH = fittedH
        port.appendLog(
            "DISPLAY: 流 ${baseWidth}x$baseHeight → " +
                "${effectiveW}x$effectiveH（$scalePercent%）@${targetFps}fps",
        )
        if (geometry != null) {
            port.appendLog(
                if (streamGeometryApplies) {
                    "DISPLAY: C4-3 同一流几何 ${geometry.describe()} → 编码 ${effectiveW}x$effectiveH"
                } else {
                    "DISPLAY: C4-3 流几何实验不影响仪表盘投影分辨率（保持 ${effectiveW}x$effectiveH）"
                },
            )
        }
        // 实验（issue #62）：面板几何同时成为触摸映射的源尺寸。目前没有证据
        // 证明车机 HID 坐标范围也随之变化；若它仍按 displays[0] 上报，触摸会偏移。
        // C4-3 用同一份 StreamGeometry 快照同时驱动两侧，不再依赖这条旧说明。
        if (setup.experimentalPanelGeometry != null) {
            port.appendLog(
                "EVENT: 实验面板几何 ${setup.displayWidth}x${setup.displayHeight} " +
                    "仅作为无 HID 触摸范围时的回退；有描述符时优先按 HID Logical Min/Max 映射",
            )
        }
        val carLifeSource =
            object : ExternalVideoSource {
                override fun requestKeyFrame(): Boolean {
                    val source = port.currentProjectionSource()
                    if (source != null) return source.requestKeyFrame()
                    // 兼容只实现旧 currentCarLife 的测试/诊断端口；生产装配总会提供当前 source。
                    return port.currentCarLife()?.requestKeyFrame() == true
                }
            }
        val senderContext =
            Collections.synchronizedMap(
                IdentityHashMap<VideoSender, Pair<Network?, CtrlInviteEvidence<Network>?>>(),
            )
        val rebuildScreenOnReturn =
            screenPolicy.rebuildScreenOnResourceReturn &&
                screenPolicy.screenReturn != ScreenReturnStrategy.NO_REBUILD
        val teardownOnUserReturn =
            screenPolicy.teardownScreenOnUserReturn &&
                screenPolicy.screenReturn != ScreenReturnStrategy.NO_REBUILD
        val screenPlan =
            ScreenSenderPlan(
                host = host,
                width = effectiveW,
                height = effectiveH,
                targetFps = targetFps,
                keepAliveWithStats = setup.keepAliveSendStatsAsBody,
                receiverMaxFps = setup.maxFps,
                transcodeFromStart = screenPolicy.transcodeFromStart,
                externalVideoSource = carLifeSource.takeUnless { useDashboard },
                paceScreenBursts = screenPolicy.paceScreenBursts && !useDashboard,
                phoneOwnsScreen = {
                    client.modes.phoneOwnsScreen &&
                        !(rebuildScreenOnReturn && client.modes.screenNeedsRebuild) &&
                        !(
                            teardownOnUserReturn &&
                                client.modes.screenYieldedByUserReturn &&
                                client.modes.screenNeedsRebuild
                        )
                },
                transcodeOnGeometryMismatch =
                    setup.displayFromInfo &&
                        (
                            screenPolicy.transcodeOnGeometryMismatch ||
                                negotiation?.layoutKind == CarWithVideoNegotiation.Layout.Kind.REGISTERED
                        ),
                // 宽高比自动转码同样受 Policy 约束：手动「通用」关闭，
                // WinPlay/DiPlay 等软件接收端由 Policy 排除。
                transcodeOnAspectMismatch =
                    screenPolicy.transcodeOnAspectMismatch && setup.displayFromInfo,
                hooks =
                    object : ScreenSenderHooks {
                        override fun onScreenOutputSuspended(suspended: Boolean) = port.onScreenOutputSuspended(suspended)

                        override fun newVideoFrameObserver(): (Int) -> Unit {
                            val firstFrameSent = AtomicBoolean(false)
                            return { bytes ->
                                port.onVideoFrameSent(bytes)
                                if (firstFrameSent.compareAndSet(false, true)) {
                                    port.onFirstVideoFrame()
                                }
                                val now = nowUptimeMillis()
                                val lastSample = port.lastEnvironmentSampleAtMs
                                if (lastSample == 0L || now - lastSample >= environmentSampleMs) {
                                    port.lastEnvironmentSampleAtMs = now
                                    port.onEnvironmentSampleDue()
                                }
                            }
                        }

                        override fun newVideoConfigObserver(): ((Int, Int) -> Unit)? {
                            // 实验（issue #62，PR #78 评审 P2）：只在 VideoConfig 真正写出后判定，
                            // 且尺寸变化时重新判定——首个源帧可能未发送，之后还可能切转码/主屏恢复。
                            // C4-3 复用同一报告通路：生效几何的编码尺寸也按实际输出核对。
                            val target =
                                setup.experimentalPanelGeometry
                                    ?: geometry
                                        ?.takeIf { streamGeometryApplies }
                                        ?.let { it.encodedWidth to it.encodedHeight }
                                    ?: return null
                            val lastReported = AtomicReference<Pair<Int, Int>?>(null)
                            return { actualWidth, actualHeight ->
                                port.reportPanelExperiment(target, actualWidth, actualHeight, lastReported)
                            }
                        }

                        override fun onSenderCreated(sender: VideoSender) {
                            senderContext[sender] = port.currentNetwork() to port.currentCtrlInviteEvidence()
                        }

                        override fun newPhysicalLayoutFallback(): ((VideoSender) -> Unit)? = physicalLayoutFallback

                        override fun onEnded(sender: VideoSender) {
                            val (sessionNetwork, inviteBeforeStream) =
                                senderContext.remove(sender) ?: (null to null)
                            if ((
                                    rebuildScreenOnReturn ||
                                        (teardownOnUserReturn && client.modes.screenYieldedByUserReturn)
                                ) &&
                                client.modes.screenNeedsRebuild &&
                                port.isCurrentClient() &&
                                port.isCurrentVideoSender(sender) &&
                                client.sessionActive &&
                                !client.controlChannelClosed &&
                                scope.isActive
                            ) {
                                port.appendLog("SCREEN: 主屏让出后视频端口已关闭，等待车机归还主屏")
                                return
                            }
                            port.handleVideoEnded(
                                object : VideoEndCapture<VideoSender, CarLifeSession> {
                                    override val senderIdentity: () -> VideoSender = { sender }

                                    override val carLifeBinding: () -> CarLifeSession? = { port.carLife() }

                                    override val mediaObservation: () -> Any? =
                                        { client.currentEndpoint.observation }

                                    override val attempt: String = attempt.diagnosticAttempt

                                    override val peerAddress: String? = attempt.input.peerAddress

                                    override fun closeDashboard() = port.closeDashboard()
                                },
                            )
                            if (scope.isActive &&
                                port.isCurrentClient() &&
                                port.isCurrentVideoSender(sender) &&
                                sessionNetwork != null &&
                                port.currentNetwork() == sessionNetwork
                            ) {
                                port.onScreenStreamEndedOnSameNetwork(inviteBeforeStream)
                            }
                        }
                    },
            )
        return BuiltScreenPlan(
            plan = screenPlan,
            width = effectiveW,
            height = effectiveH,
            scalePercent = scalePercent,
            targetFps = targetFps,
        )
    }
}
