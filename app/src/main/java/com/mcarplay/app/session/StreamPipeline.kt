package com.mcarplay.app.session

import android.app.Application
import android.view.Surface
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.ModeArbiter
import com.mcarplay.app.audio.CarLifeAudioBridge
import com.mcarplay.app.carlife.CarLifeAudioEvent
import com.mcarplay.app.carlife.CarLifeChannel
import com.mcarplay.app.carlife.CarLifeHudCue
import com.mcarplay.app.carlife.CarLifeJoinGate
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.carlife.CarLifeVideoAccessUnit
import com.mcarplay.app.carlife.CarWithProjectionSource
import com.mcarplay.app.carlife.toCarLifeAudioEvent
import com.mcarplay.app.carlife.toCarLifeChannel
import com.mcarplay.app.carlife.toSourceAudioEvent
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.media.CarLifeHudState
import com.mcarplay.app.media.ProjectionOutput
import com.mcarplay.app.media.ProjectionSource
import com.mcarplay.app.media.SourceAudioEvent
import com.mcarplay.app.video.ExternalVideoFrame
import com.mcarplay.app.video.ExternalVideoSource
import com.mcarplay.app.video.MonotonicVideoFrameTimestamp
import com.mcarplay.app.video.VideoSender

/**
 * Phase 2g：正式 CarLife 源、会话租约、输出去向、主屏发送端与主屏流重建的编排组件。
 *
 * 2g-1 承接正式 CarLife 会话、租约与 [CarLifeOutput]；2g-2 再承接发送端槽
 * （[sender]）、[newScreenSender] 工厂与 [installRecovery] 重建闭包。
 *
 * 边界（见 docs/ARCHITECTURE-REFACTOR.md）：
 *  - 组件不引用 `SessionController` / Activity / `service` / `ui` / `settings` / `SessionUiPort`；
 *    一切日志、时间线、当前 client、音频桥与模式重申都经 [CarLifeStreamPorts] 注入。
 *  - 租约互斥仍用 `synchronized(registry)`（与基线同一监视器），不引入新锁。
 *  - 主屏流重建闭包原在控制器 4 处 `synchronized(this)`；迁入后一律经 [CarLifeStreamPorts.withControllerLock]
 *    回到控制器监视器，组件内不出现裸 `synchronized(this)`。
 *  - B-18：旧 CarLife 源的迟到 `onEnded` 只记「未接入推流的旧会话结束」并释放它自己的租约，
 *    绝不停止新一轮的发送端。
 *
 * 生产视频走 [newFormalSession] 为 [CarWithProjectionSource] 附着的 ProjectionOutput 绑定层
 * （`output?.onVideoFrame`），不经过 [handleAccessUnit]；生产音频经 [handleSourceAudioEvent]
 * 路由并在 output 未发布/恢复窗口回退 nativeBridge，结束与返回车机经 [handleEnded] /
 * [handleReturnToCar]。[handleAccessUnit] 等 internal handler 供 JVM 单测直接驱动，生产绑定层
 * 调用同一实现。
 */
internal class StreamPipeline(
    private val ports: CarLifeStreamPorts,
) {
    private val registry = CarLifeSessionRegistry()

    /** 正式会话到其投影源适配器的绑定；跟随 claim/release 生命周期，用于当前控制面。 */
    private val formalSources = java.util.concurrent.ConcurrentHashMap<CarLifeSession, CarWithProjectionSource>()

    /** Formal CarPlay session currently bridging Xiaomi CarWith. */
    @Volatile
    private var formal: CarLifeSession? = null

    /** Standalone CarWith self-test session (never submitted to CarPlay). */
    @Volatile
    private var diagnostic: CarLifeSession? = null

    /** 正式 CarLife 源本轮的输出去向；null = 发送端尚未启动，帧直接丢弃。 */
    @Volatile
    private var output: CarLifeOutput? = null

    /** 当前主屏发送端（含恢复重建后的 replacement）。null = 本轮尚未建立屏幕流。 */
    @Volatile
    var sender: VideoSender? = null

    /** 主屏流重建闭包；由 [installRecovery] 安装、`RoundRetirement` 清除。 */
    @Volatile
    private var recovery: (() -> ScreenRecoveryResult)? = null

    /** 主屏让出时的屏幕流挂起闭包（停发送端 + TEARDOWN 屏幕流）；由 [installRecovery] 安装、[clearRecovery] 清除。 */
    @Volatile
    private var suspendScreen: (() -> Boolean)? = null

    fun isFormalActive(): Boolean = formal?.isRunning == true

    fun currentFormalSession(): CarLifeSession? = formal

    /** 当前正式源的契约入口；停止/重连后为 null，调用方不得缓存旧 source。 */
    fun currentFormalSource(): ProjectionSource? = formal?.let { formalSources[it] }

    fun runningDiagnosticSession(): CarLifeSession? = diagnostic?.takeIf { it.isRunning }

    fun claim(
        owner: CarLifeSessionRegistry.Owner,
        session: CarLifeSession,
    ): Boolean =
        synchronized(registry) {
            if (!registry.acquire(owner, session.lease)) return@synchronized false
            when (owner) {
                CarLifeSessionRegistry.Owner.FORMAL -> formal = session
                CarLifeSessionRegistry.Owner.DIAGNOSTIC -> diagnostic = session
            }
            if (owner == CarLifeSessionRegistry.Owner.FORMAL) CarLifeHudState.clear()
            true
        }

    fun release(session: CarLifeSession): Boolean =
        synchronized(registry) {
            val released = registry.release(session.lease)
            // 即使租约已提前释放，也要清掉该会话自己的源绑定；键是会话身份，不影响其它轮。
            formalSources.remove(session)
            if (formal === session) {
                formal = null
                CarLifeHudState.clear()
            }
            if (diagnostic === session) diagnostic = null
            released
        }

    fun stopFormal() {
        output = null
        currentFormalSession()?.let {
            it.stop()
            release(it)
        }
        synchronized(registry) {
            formal = null
        }
        formalSources.clear()
    }

    fun currentOutput(): CarLifeOutput? = output

    fun outputSender(): VideoSender? = output?.sender

    fun publishOutput(
        attempt: String,
        sender: VideoSender,
    ) {
        // 本轮源身份在发布时固定：旧轮迟到的 onEnded 只能结算旧会话，不能影响新轮。
        val session = currentFormalSession()
        output =
            CarLifeOutput(
                attempt = attempt,
                sender = sender,
                timeline =
                    object : ProjectionTimelinePort {
                        override fun sourceFrame(attempt: String) = ports.timelineSourceFrame(attempt)

                        override fun note(
                            attempt: String,
                            note: String,
                        ) = ports.timelineNote(attempt, note)

                        override fun media(
                            attempt: String,
                            video: Boolean,
                            bytes: Int,
                        ) = ports.timelineMedia(attempt, video, bytes)
                    },
                log = { line -> ports.log(line) },
                audio = ProjectionAudioSink { channel, event -> ports.nativeBridge()?.submit(channel, event) },
                onEnded = { reason -> session?.let { handleEnded(it, reason) } },
                onReturnToCar = { session?.let { handleReturnToCar(it) } },
            )
    }

    fun clearOutput() {
        output = null
    }

    fun clearOutputIf(sender: VideoSender) {
        if (output?.sender === sender) output = null
    }

    fun recoveryOrNull(): (() -> ScreenRecoveryResult)? = recovery

    fun suspendScreenOrNull(): (() -> Boolean)? = suspendScreen

    fun clearRecovery() {
        recovery = null
        suspendScreen = null
    }

    /**
     * 构造主屏发送端。尺寸/几何/fps、诊断、实验与环境采样均已由控制器算好并经 [ScreenSenderPlan] 传入；
     * 组件只按此计划创建 [VideoSender]，恢复重建时用同一计划配合新的 [AirPlayClient.ScreenStreamInfo] 再建一次。
     */
    fun newScreenSender(
        plan: ScreenSenderPlan,
        screenInfo: AirPlayClient.ScreenStreamInfo,
    ): VideoSender {
        val restartSource = plan.hooks.newPhysicalLayoutFallback()
        lateinit var created: VideoSender
        val hooksVideoObserver = plan.hooks.newVideoFrameObserver()
        created =
            VideoSender(
                host = plan.host,
                dataPort = screenInfo.dataPort,
                frameCipher = screenInfo.cipher,
                // 用收敛后的尺寸：实验面板不得把编码器画布推出资源上限。
                width = plan.width,
                height = plan.height,
                targetFps = plan.targetFps,
                log = { line -> ports.log(line) },
                keepAliveWithStats = plan.keepAliveWithStats,
                externalVideoSource = plan.externalVideoSource,
                onVideoFrameSent = { bytes ->
                    if (sender === created) {
                        ports.currentClient()?.recordMediaStreamActive()
                    }
                    hooksVideoObserver(bytes)
                },
                receiverMaxFps = plan.receiverMaxFps,
                transcodeFromStart = plan.transcodeFromStart,
                // 车机拿走主屏（原车界面、倒车影像等）时暂停屏幕视频，归还后从新的 IDR 恢复
                phoneOwnsScreen = plan.phoneOwnsScreen,
                onScreenOutputSuspended = { suspended ->
                    if (sender === created) {
                        ports.currentClient()?.recordMediaStreamSuspended(suspended)
                    }
                    plan.hooks.onScreenOutputSuspended(suspended)
                },
                transcodeOnGeometryMismatch = plan.transcodeOnGeometryMismatch,
                transcodeOnAspectMismatch = plan.transcodeOnAspectMismatch,
                paceScreenBursts = plan.paceScreenBursts,
                onEnded = {
                    if (sender === created) {
                        ports.currentClient()?.recordMediaStreamDisconnected("video_ended")
                    }
                    plan.hooks.onEnded(created)
                },
                onPhysicalLayoutTranscodeFailed = restartSource?.let { restart -> { restart(created) } },
            )
        created.frameTimestampAllocator = plan.frameTimestampAllocator
        // 实验（issue #62，PR #78 评审 P2）：只在 VideoConfig 真正写出后判定，且尺寸变化时重新判定。
        // 观察器按 sender 各取一份，保留「最近上报尺寸」的逐 sender 语义。
        plan.hooks.newVideoConfigObserver()?.let { observer -> created.onVideoConfigSent = observer }
        plan.hooks.onSenderCreated(created)
        return created
    }

    /**
     * 安装主屏流重建闭包。在同一正式 CarLife 会话内，允许资源归还策略接续被车机借屏打断的重建。
     *
     * 原实现 4 处 `synchronized(this)`（`this` = SessionController 单例）改经 [CarLifeStreamPorts.withControllerLock]，
     * 锁身份保持为控制器监视器。
     */
    fun installRecovery(
        plan: ScreenSenderPlan,
        client: AirPlayClient,
        carLife: () -> CarLifeSession?,
        sessionKey: ByteArray?,
        displayUuid: String?,
        diagnosticAttempt: String,
        port: ScreenRecoveryPort,
        rebuildOnResourceReturn: Boolean = false,
        teardownOnUserReturn: Boolean = false,
        dashboard: DashboardScreenRecovery? = null,
    ) {
        // 主屏流是否已由挂起路径拆掉；重复让出不重复发送 TEARDOWN，重建成功后复位。
        val screenSuspended =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        recovery =
            recover@{
                fun sourceIsCurrent(): Boolean =
                    if (dashboard != null) {
                        dashboard.isCurrent()
                    } else {
                        carLife()?.let { currentFormalSession() === it } == true
                    }

                fun canRestore(): Boolean =
                    port.isScopeActive() &&
                        !port.isClientCancelled(client) &&
                        port.isCurrentClient(client) &&
                        port.phoneOwnsScreen(client)

                fun failure(): ScreenRecoveryResult =
                    if (!canRestore() || !sourceIsCurrent()) {
                        ScreenRecoveryResult.ABORTED
                    } else {
                        ScreenRecoveryResult.FAILED
                    }
                var previousSender: VideoSender? = null
                val detached =
                    ports.withControllerLock {
                        val previous = sender
                        if (!canRestore() ||
                            !sourceIsCurrent() ||
                            (dashboard == null && output?.sender !== previous) ||
                            (previous == null && !rebuildOnResourceReturn && !teardownOnUserReturn)
                        ) {
                            return@withControllerLock false
                        }
                        output = null
                        sender = null
                        previousSender = previous
                        true
                    }
                if (!detached) return@recover ScreenRecoveryResult.ABORTED
                ports.log(
                    when {
                        dashboard != null -> "SCREEN: 回原车界面后仅重建主屏流，保留自绘 UI 与音频"
                        rebuildOnResourceReturn -> "SCREEN: 回原车界面后拿回主屏——仅重建主屏流，保留 CarWith 与音频"
                        else -> "SCREEN: 回原车界面后的 requestUI——仅重建主屏流，保留 CarWith 与音频"
                    },
                )
                dashboard?.detachEncoder()
                previousSender?.stop()
                if (!canRestore() || (!screenSuspended.get() && !port.teardownScreenStream(client))) return@recover failure()
                if (!canRestore()) return@recover ScreenRecoveryResult.ABORTED
                val resumed = port.runScreenStream(client, sessionKey, displayUuid) ?: return@recover failure()
                screenSuspended.set(false)
                if (!canRestore()) return@recover ScreenRecoveryResult.ABORTED
                val replacement = newScreenSender(plan, resumed)
                var restored = false
                try {
                    val published =
                        ports.withControllerLock {
                            if (!canRestore() || !sourceIsCurrent()) {
                                false
                            } else {
                                sender = replacement
                                true
                            }
                        }
                    if (!published) return@recover ScreenRecoveryResult.ABORTED
                    if (!replacement.openDataPort() ||
                        !canRestore() ||
                        !port.record(client) ||
                        !canRestore() ||
                        !replacement.start { surface -> dashboard?.attach(surface) } ||
                        !canRestore()
                    ) {
                        return@recover failure()
                    }
                    val confirmed =
                        ports.withControllerLock {
                            if (!canRestore() || !sourceIsCurrent() || sender !== replacement) {
                                false
                            } else {
                                if (dashboard == null) publishOutput(diagnosticAttempt, replacement)
                                true
                            }
                        }
                    if (!confirmed) return@recover ScreenRecoveryResult.ABORTED
                    port.onScreenStreamRestored(client)
                    replacement.requestKeyFrame(fromReceiver = false)
                    restored = true
                    ports.log("SCREEN: 主屏流已重新 SETUP/RECORD，等待新的 IDR 与触控")
                    ScreenRecoveryResult.RESTORED
                } finally {
                    if (!restored) {
                        ports.withControllerLock {
                            if (sender === replacement) sender = null
                            clearOutputIf(replacement)
                        }
                        replacement.stop()
                    }
                }
            }
        suspendScreen =
            if (rebuildOnResourceReturn || teardownOnUserReturn) {
                suspend@{
                    fun canSuspend(): Boolean =
                        port.isScopeActive() &&
                            !port.isClientCancelled(client) &&
                            port.isCurrentClient(client) &&
                            !port.phoneOwnsScreen(client)

                    if (!canSuspend()) return@suspend false
                    // 连点「返回车机」时屏幕流已拆且无发送端，直接确认幂等，不再重复 TEARDOWN。
                    if (screenSuspended.get() && sender == null) return@suspend true
                    var previousSender: VideoSender? = null
                    var allowed = false
                    ports.withControllerLock {
                        if (!canSuspend()) return@withControllerLock
                        allowed = true
                        val previous = sender
                        if (previous != null) {
                            clearOutputIf(previous)
                            sender = null
                            previousSender = previous
                        }
                    }
                    if (!allowed) return@suspend false
                    if (previousSender != null) {
                        ports.log("SCREEN: 主屏已让出——关闭屏幕流并发送 TEARDOWN，保留 CarWith 与音频")
                        dashboard?.detachEncoder()
                        previousSender?.stop()
                    }
                    if (!canSuspend()) return@suspend false
                    val tornDown = port.teardownScreenStream(client)
                    if (tornDown) screenSuspended.set(true)
                    tornDown
                }
            } else {
                null
            }
    }

    /**
     * 正式 CarLife 源：经 [CarWithProjectionSource] 接入统一 [ProjectionOutput] 契约。
     *
     * 输出仍按当前 [output] 路由，旧轮迟到回调由 [handleAccessUnit] / [handleEnded] 的会话身份
     * 检查与租约释放隔离。会话类型保持不变，控制器无需感知适配层。
     */
    fun newFormalSession(
        application: Application,
        requestedVideoSize: Pair<Int, Int>? = null,
        preferVehicleResolution: Boolean = false,
        enableCarLifeHud: Boolean = false,
        preferPhoneMic: Boolean = false,
    ): CarLifeSession {
        val source =
            CarWithProjectionSource(
                application = application,
                requestedVideoSize = requestedVideoSize,
                preferVehicleResolution = preferVehicleResolution,
                log = { line -> ports.log(line) },
                enableCarLifeHud = enableCarLifeHud,
                onHudGuidance = { sourceSession, cue -> handleHudGuidance(sourceSession, cue) },
                preferPhoneMic = preferPhoneMic,
            )
        val session = source.session
        formalSources[session] = source
        source.attach(
            object : ProjectionOutput {
                override fun onVideoFrame(frame: ExternalVideoFrame) {
                    deliverVideoFrameIfCurrent(session, frame)
                }

                override fun onAudioEvent(event: SourceAudioEvent) {
                    // 复用既有源身份检查和 nativeBridge 回退：publishOutput 前或恢复窗口
                    // （installRecovery 暂时清空 output）音频不得因 output==null 丢失。
                    handleSourceAudioEvent(session, event)
                }

                override fun onEnded(reason: String) {
                    // 旧轮也要结算自己的租约，是否停发送端由 handleEnded 的身份检查决定。
                    handleEnded(session, reason)
                }

                override fun onReturnToCar() {
                    // 返回车机是源控制面事件，与屏幕输出是否已发布无关；沿用基线直接路由。
                    handleReturnToCar(session)
                }
            },
        )
        return session
    }

    private fun deliverVideoFrameIfCurrent(
        session: CarLifeSession,
        frame: ExternalVideoFrame,
    ) {
        val out = output ?: return
        synchronized(out) {
            if (formal !== session || output !== out || out.sourceEnded) return
            out.onVideoFrame(frame)
        }
    }

    internal fun handleHudGuidance(
        session: CarLifeSession,
        cue: CarLifeHudCue?,
    ) {
        if (currentFormalSession() === session) CarLifeHudState.publish(cue)
    }

    fun restartFormalWithBaseline(
        attempt: String,
        expectedSender: VideoSender,
        replacement: CarLifeSession,
        canRestart: () -> Boolean,
        onRebound: (CarLifeSession) -> Unit,
    ): Boolean {
        val previous =
            ports.withControllerLock {
                if (!canRestart() || sender !== expectedSender || !expectedSender.waitingForBaselineSource) {
                    return@withControllerLock null
                }
                val route = output?.takeIf { it.attempt == attempt && it.sender === expectedSender } ?: return@withControllerLock null
                synchronized(route) {
                    if (route.sourceEnded || output !== route) return@synchronized null
                    synchronized(registry) registryLock@{
                        val active = formal ?: return@registryLock null
                        if (!release(active)) return@registryLock null
                        check(claim(CarLifeSessionRegistry.Owner.FORMAL, replacement))
                        output = null
                        onRebound(replacement)
                        active
                    }
                }
            } ?: return false
        previous.stop()
        val restarted =
            ports.withControllerLock {
                if (!canRestart() || sender !== expectedSender || formal !== replacement || !expectedSender.resumeWithBaselineSource()) {
                    release(replacement)
                    return@withControllerLock false
                }
                publishOutput(attempt, expectedSender)
                replacement.start()
            }
        if (!restarted) return false
        if (canRestart() && sender === expectedSender && formal === replacement) return true
        replacement.stop()
        release(replacement)
        return false
    }

    internal fun handleAccessUnit(
        session: CarLifeSession,
        unit: CarLifeVideoAccessUnit,
    ) {
        deliverVideoFrameIfCurrent(session, unit.toExternalVideoFrame())
    }

    internal fun handleEnded(
        session: CarLifeSession,
        reason: String,
    ) {
        // 旧源的迟到回调不能停掉新一轮的发送端
        val out =
            output?.let { route ->
                synchronized(route) {
                    route.takeIf { output === route && formal === session && !route.sourceEnded }?.also { it.sourceEnded = true }
                }
            }
        if (out != null) {
            ports.timelineFinish(out.attempt, session.endDiagnosticCode, true, reason)
            ports.log("CARLIFE: 会话结束 - $reason")
            ports.nativeBridge()?.stop()
            out.sender.stop()
        } else {
            ports.log("CARLIFE: 未接入推流的旧会话结束 - $reason")
        }
        release(session)
    }

    /** 统一源音频事件入口：当前轮经通用输出消费路径；输出尚未发布时保持原有直接入桥行为。 */
    internal fun handleSourceAudioEvent(
        session: CarLifeSession,
        event: SourceAudioEvent,
    ) {
        if (formal !== session) return
        val out = output
        if (out == null) {
            ports.nativeBridge()?.submit(event.channel.toCarLifeChannel(), event.toCarLifeAudioEvent())
            return
        }
        out.onAudioEvent(event)
    }

    internal fun handleAudioEvent(
        session: CarLifeSession,
        channel: CarLifeChannel,
        event: CarLifeAudioEvent,
    ) {
        handleSourceAudioEvent(session, event.toSourceAudioEvent(channel))
    }

    internal fun handleReturnToCar(session: CarLifeSession) {
        if (formal !== session) return
        val client = ports.currentClient() ?: return
        val note = client.modes.onUserReturnedToCar(ModeArbiter.UserReturnSource.CAR_WITH)
        ports.enqueueModesAssert(client, "CarWith 返回车机（→ $note）", requestKeyFrame = false)
    }
}

/** 正式 CarLife 源本轮的输出去向；[sender] 是接收 CarWith 帧的发送端。 */
internal class CarLifeOutput(
    val attempt: String,
    val sender: VideoSender,
    timeline: ProjectionTimelinePort,
    log: (String) -> Unit,
    audio: ProjectionAudioSink,
    onEnded: (String) -> Unit,
    onReturnToCar: () -> Unit,
) : ProjectionOutput {
    private val media =
        ProjectionMediaOutput(
            attempt = attempt,
            video = sender.asProjectionVideoSink(),
            timeline = timeline,
            log = log,
            audio = audio,
            onEnded = onEnded,
            onReturnToCar = onReturnToCar,
        )

    val gate: CarLifeJoinGate get() = media.gate
    var sourceEnded = false

    override fun onVideoFrame(frame: ExternalVideoFrame) = media.onVideoFrame(frame)

    override fun onAudioEvent(event: SourceAudioEvent) = media.onAudioEvent(event)

    override fun onEnded(reason: String) = media.onEnded(reason)

    override fun onReturnToCar() = media.onReturnToCar()
}

/** 通用发送链的时间线窄端口：真实控制器与模拟源 E2E 共用同一消费实现。 */
internal interface ProjectionTimelinePort {
    fun sourceFrame(attempt: String)

    fun note(
        attempt: String,
        note: String,
    )

    fun media(
        attempt: String,
        video: Boolean,
        bytes: Int,
    )
}

/** 通用发送链的视频叶子：真实路径是 [VideoSender]，测试可记录引用而不复制。 */
internal interface ProjectionVideoSink {
    fun isNewSourceSize(
        width: Int,
        height: Int,
    ): Boolean

    fun setVideoDimensions(
        width: Int,
        height: Int,
    )

    fun submit(frame: ExternalVideoFrame): Boolean
}

internal fun VideoSender.asProjectionVideoSink(): ProjectionVideoSink =
    object : ProjectionVideoSink {
        override fun isNewSourceSize(
            width: Int,
            height: Int,
        ): Boolean = this@asProjectionVideoSink.isNewSourceSize(width, height)

        override fun setVideoDimensions(
            width: Int,
            height: Int,
        ) = this@asProjectionVideoSink.setVideoDimensions(width, height)

        override fun submit(frame: ExternalVideoFrame): Boolean = submitExternalFrame(frame)
    }

internal fun interface ProjectionAudioSink {
    fun submit(
        channel: CarLifeChannel,
        event: CarLifeAudioEvent,
    )
}

/**
 * 当前正式投影源的控制面门面。
 *
 * 每次调用都重新解析当前 source；停止、取消或重连后 provider 返回新 source/null，
 * 调用方缓存的旧 source 不会继续收到触控、硬键、夜间模式或要帧。
 */
internal class ProjectionControlSurface(
    private val current: () -> ProjectionSource?,
) {
    fun currentSource(): ProjectionSource? = current()

    fun requestKeyFrame(): Boolean = current()?.requestKeyFrame() == true

    fun sendTouch(
        x: Int,
        y: Int,
        down: Boolean,
    ): Boolean = current()?.sendTouch(x, y, down) == true

    fun sendHardKey(keyCode: Int): Boolean = current()?.sendHardKey(keyCode) == true

    fun setNightMode(night: Boolean): Boolean = current()?.setNightMode(night) == true
}

/**
 * 生产投影消费路径：IDR 门控、时间线、尺寸协商、视频提交与音频桥。
 *
 * 真实 CarWith 的 [CarLifeOutput] 与模拟源 E2E 都构造本类。共享消费不重复判轮：
 * 旧轮身份守卫保留在 [StreamPipeline.newFormalSession] 为 [CarWithProjectionSource] 附着的
 * 输出绑定层，以及 [StreamPipeline] 的 video/audio/return-to-car/onEnded 事件入口；
 * [isCurrent] 仅供直接消费模拟源的 E2E/单测按轮模拟，生产路径保持默认实现。
 * [onEnded] 始终上抛，由持有者按源租约决定是否停发送端。
 */
internal class ProjectionMediaOutput(
    val attempt: String,
    private val video: ProjectionVideoSink,
    private val timeline: ProjectionTimelinePort,
    private val log: (String) -> Unit,
    private val audio: ProjectionAudioSink,
    private val onEnded: (String) -> Unit,
    private val onReturnToCar: () -> Unit = {},
    private val isCurrent: () -> Boolean = { true },
) : ProjectionOutput {
    val gate = CarLifeJoinGate()

    override fun onVideoFrame(frame: ExternalVideoFrame) {
        if (!isCurrent()) return
        // 门控只关心访问单元边界/参数集；不要用秒级 CarLife 时间戳回写 ExternalVideoFrame，
        // 否则模拟源的亚秒 PTS 会被截断。gate 未补齐参数集时直接复用原帧（含 data/SPS/PPS
        // 引用与微秒 PTS）；仅补参数集时才复制 data。
        val unit =
            CarLifeVideoAccessUnit(
                timestamp = 0,
                data = frame.data,
                keyFrame = frame.keyFrame,
                sps = frame.sps,
                pps = frame.pps,
            )
        val joinsBefore = gate.joins
        val admitted = gate.admit(unit) ?: return
        if (gate.joins != joinsBefore) {
            log(
                "CARLIFE: 入流门控第 ${gate.joins} 次接入（此前等 IDR 丢弃 ${gate.droppedBeforeLastJoin} 帧，" +
                    "补参数集=${gate.filledAtLastJoin.ifEmpty { "无（帧内已带齐）" }}）",
            )
        }
        timeline.sourceFrame(attempt)
        val dimensions = admitted.dimensions()
        if (dimensions != null && video.isNewSourceSize(dimensions.first, dimensions.second)) {
            timeline.note(attempt, "CARWITH_VIDEO_FORMAT ${dimensions.first}x${dimensions.second}")
            video.setVideoDimensions(dimensions.first, dimensions.second)
            log("CARLIFE: 实际视频尺寸 ${dimensions.first}x${dimensions.second}")
        }
        val submitted = if (admitted.data === frame.data) frame else frame.copy(data = admitted.data)
        if (!video.submit(submitted)) gate.reset()
    }

    override fun onAudioEvent(event: SourceAudioEvent) {
        if (!isCurrent()) return
        val channel = event.channel.toCarLifeChannel()
        val carLifeEvent = event.toCarLifeAudioEvent()
        when (carLifeEvent) {
            is CarLifeAudioEvent.Init ->
                timeline.note(
                    attempt,
                    "CARWITH_AUDIO_FORMAT channel=$channel rate=${carLifeEvent.sampleRate} " +
                        "channels=${carLifeEvent.channels} bits=${carLifeEvent.bitsPerSample}",
                )

            is CarLifeAudioEvent.Pcm -> timeline.media(attempt, false, carLifeEvent.littleEndian.size)
            is CarLifeAudioEvent.Stop -> Unit
        }
        audio.submit(channel, carLifeEvent)
    }

    override fun onEnded(reason: String) = onEnded.invoke(reason)

    override fun onReturnToCar() {
        if (!isCurrent()) return
        onReturnToCar.invoke()
    }
}

/** 主屏流重建结果：成功 / 因轮次或绑定失效而放弃 / 真正失败。 */
internal enum class ScreenRecoveryResult { RESTORED, ABORTED, FAILED }

/**
 * 主屏发送端的构造计划：只含控制器已算好的值（尺寸/几何/fps/心跳/帧率上限/视频源/主屏归属），
 * 具体数据端口与帧加密随每次 [AirPlayClient.ScreenStreamInfo] 传入。
 */
internal class ScreenSenderPlan(
    val host: String,
    val width: Int,
    val height: Int,
    val targetFps: Int,
    val keepAliveWithStats: Boolean,
    val receiverMaxFps: Int,
    val transcodeFromStart: Boolean = false,
    val externalVideoSource: ExternalVideoSource?,
    val phoneOwnsScreen: () -> Boolean,
    val hooks: ScreenSenderHooks,
    val transcodeOnGeometryMismatch: Boolean = false,
    val transcodeOnAspectMismatch: Boolean = false,
    /** 初始 sender 与同一计划的所有恢复 replacement 共用，保证重建后 PTS 不重置。 */
    val frameTimestampAllocator: MonotonicVideoFrameTimestamp = MonotonicVideoFrameTimestamp(),
    val paceScreenBursts: Boolean = false,
)

/**
 * 发送端回调控件：诊断、S3 收尾、实验判定与环境采样都留在控制器，经此注入。
 * 三个 `new*Observer` 按发送端实例各取一份，保留逐 sender 的 `firstFrameSent` / `lastReported` 语义。
 */
internal interface ScreenSenderHooks {
    fun onScreenOutputSuspended(suspended: Boolean)

    fun newVideoFrameObserver(): (bytes: Int) -> Unit

    /** 实验面板的 VideoConfig 上报观察器；未启用实验面板时返回 null（不挂回调）。 */
    fun newVideoConfigObserver(): ((width: Int, height: Int) -> Unit)?

    fun newPhysicalLayoutFallback(): ((VideoSender) -> Unit)? = null

    /** 记录本次发送端实例建立时的网络与邀请基线，供 [onEnded] 判断断流重连。 */
    fun onSenderCreated(sender: VideoSender) {}

    /** 推流自然结束；[sender] 是真正结束的发送端实例（陈旧判定依赖它）。 */
    fun onEnded(sender: VideoSender)
}

/**
 * 主屏流重建所需的客户端叶子与轮次判据。
 *
 * 全部由控制器按本轮 attempt 装配：`scope.isActive`、`currentClient === client`、`client.cancelled`、
 * `client.modes.phoneOwnsScreen`，以及 teardown/run/record/restored 四个屏幕流叶子。
 */
internal interface DashboardScreenRecovery {
    fun isCurrent(): Boolean

    fun detachEncoder()

    fun attach(surface: Surface)
}

internal interface ScreenRecoveryPort {
    fun isScopeActive(): Boolean

    fun isCurrentClient(client: AirPlayClient): Boolean

    fun isClientCancelled(client: AirPlayClient): Boolean

    fun phoneOwnsScreen(client: AirPlayClient): Boolean

    fun teardownScreenStream(client: AirPlayClient): Boolean

    fun runScreenStream(
        client: AirPlayClient,
        sessionKey: ByteArray?,
        displayUuid: String?,
    ): AirPlayClient.ScreenStreamInfo?

    fun record(client: AirPlayClient): Boolean

    fun onScreenStreamRestored(client: AirPlayClient)
}

/**
 * [StreamPipeline] 依赖的窄端口：控制器提供日志、诊断时间线、当前 client、音频桥与模式重申。
 *
 * 全部使用中性命名，组件因此不反向依赖编排层或界面层。
 */
internal interface CarLifeStreamPorts {
    fun log(line: String)

    fun timelineSourceFrame(attempt: String)

    fun timelineNote(
        attempt: String,
        note: String,
    )

    fun timelineMedia(
        attempt: String,
        video: Boolean,
        bytes: Int,
    )

    fun timelineFinish(
        attempt: String,
        code: DiagnosticCode,
        failed: Boolean,
        detail: String,
    )

    fun currentClient(): AirPlayClient?

    fun enqueueModesAssert(
        client: AirPlayClient,
        reason: String,
        requestKeyFrame: Boolean,
    )

    fun nativeBridge(): CarLifeAudioBridge?

    /**
     * 回到控制器监视器（生产绑定 `synchronized(this@SessionController)`）。
     * 主屏流重建闭包原 4 处 `synchronized(this)` 依赖这把锁；迁入组件后必须显式注入，不得改用组件自身监视器。
     */
    fun <T> withControllerLock(block: () -> T): T
}
