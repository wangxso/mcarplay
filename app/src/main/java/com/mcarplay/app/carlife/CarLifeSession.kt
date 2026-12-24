package com.mcarplay.app.carlife

import android.app.Application
import android.os.SystemClock
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.diagnostics.ConnectionDiagnostics
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.diagnostics.DiagnosticExportPolicy
import com.mcarplay.app.util.Bg
import java.io.EOFException
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Bridges a live CarWith/CarLife session into the CarPlay sender.
 *
 * CarWith owns the seven TCP listeners. mcarplay opens its exported entry with
 * an ordinary app intent, waits until
 * every channel is connected, then starts the authenticated handshake. Any
 * command/video disconnect tears down the media session so stale frames are
 * never submitted.
 */
class CarLifeSession internal constructor(
    application: Application,
    private val onAccessUnit: (CarLifeVideoAccessUnit) -> Unit,
    private val onAudioEvent: (CarLifeChannel, CarLifeAudioEvent) -> Unit = { _, _ -> },
    private val onEnded: (String) -> Unit,
    private val log: (String) -> Unit,
    private val launchStrategy: CarLifeLaunchStrategy = CarLifeLaunchStrategy.COMPATIBLE,
    /** 向 CarWith 请求的编码尺寸；null 时沿用协议默认值。CarWith 可能不采纳。 */
    private val requestedVideoSize: Pair<Int, Int>? = null,
    /** 在功能协商里请求 CarWith 采用车机显示尺寸（DISABLE_RESOLUTION_OPTION=1）。 */
    private val preferVehicleResolution: Boolean = false,
    private val isAppInForeground: () -> Boolean = CarLifeLauncher::isAppInForeground,
    private val connectorFactory: (String, (Int) -> Socket) -> CarLifeChannelConnector =
        { _, connect ->
            CarLifeChannelConnector(connect, log = log)
        },
    private val requestPublicEntry: () -> CarLifeLauncher.EntryLaunchResult = { CarLifeLauncher.requestPublicEntry(application) },
    private val requestLegacyEntry: () -> CarLifeLauncher.EntryLaunchResult = { CarLifeLauncher.requestLegacyCarWithService(application) },
    private val requestSettingsEntry: () -> CarLifeLauncher.EntryLaunchResult = { CarLifeLauncher.requestCarWithSettings(application) },
    private val attachedFirstFrameWaitMs: Long = ATTACHED_FIRST_FRAME_WAIT_MS,
    private val notificationSnapshot: () -> CarWithNotificationSnapshot = CarWithNotificationProbe::snapshot,
    /** CarWith 发来「返回车机」时回调（命令读取线程）。 */
    private val onReturnToCar: () -> Unit = {},
    /** Experimental CarWith structured navigation forwarding (default off at the build layer). */
    enableCarLifeHud: Boolean = false,
    private val onHudGuidance: (CarLifeHudCue?) -> Unit = {},
    private val preferPhoneMic: Boolean = false,
    private val entryPowerState: () -> EntryPowerState = { EntryPowerState.read(application) },
    private val entryPowerWakeRegistrar: (() -> Unit) -> AutoCloseable? = { onWake ->
        CarLifeEntryPowerWatcher.register(application, onWake)
    },
    private val dispatchEntryWork: (() -> Unit) -> Unit = { work -> Bg.run("carlife-entry-wake", work) },
    private val scheduleEntryRetry: (Long, () -> Unit) -> AutoCloseable? = { delayMs, work ->
        CarLifeEntryPowerWatcher.scheduleRetry(delayMs, work)
    },
    private val entryClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** 实验（默认关）：锁屏/Doze 下推迟 CarWith 入口并在电源恢复后补发。关闭时保持旧的一次性请求。 */
    private val entryRetryExperiment: Boolean =
        runCatching { CompatibilityPrefs.carwithEntryRetryExperiment(application) }.getOrDefault(false),
    private val earlyHandshakeRetryDelayMs: Long = EARLY_HANDSHAKE_RETRY_DELAY_MS,
    private val earlyHandshakeRetryMaxAttempts: Int = EARLY_HANDSHAKE_RETRY_MAX_ATTEMPTS,
) {
    private val appContext: Application = application
    internal val lease = CarLifeSessionLease()
    private val running = AtomicBoolean(false)
    private val sourceRun = UUID.randomUUID().toString().take(8)
    private val stateMachine =
        CarLifeStateMachine(
            CarLifeAuthVerifier.xiaomi(),
            CarLifeSeedExchange(),
            preferVehicleResolution = preferVehicleResolution && requestedVideoSize != null,
            preferPhoneMic = preferPhoneMic,
        )
    private val commandRouter = CarLifeCommandRouter(stateMachine)
    private val hudSource = if (enableCarLifeHud) CarLifeHudSource() else null
    private val hudLock = Any()
    private val videoParser = CarLifeVideoParser()
    private val audioParsers =
        listOf(CarLifeChannel.MEDIA, CarLifeChannel.TTS, CarLifeChannel.VOICE)
            .associateWith { CarLifeAudioParser() }

    /** 每个通道已见过的帧类型：首帧各记一行，区分「CarWith 没发」与「发了被丢」。 */
    private val seenAudioKinds = java.util.Collections.synchronizedSet(mutableSetOf<Pair<CarLifeChannel, Int>>())
    private val unparsedAudio = java.util.concurrent.ConcurrentHashMap<CarLifeChannel, Long>()
    private val touchState = CarLifeTouchState()
    private val carWithTheme = CarWithThemeSupport.inspect(application)
    private val carWithThemeSupported = CarWithThemeSupport.supports(carWithTheme.versionCode)
    private val unsupportedThemeLogged = AtomicBoolean(false)
    private val nightModeRelay =
        CarLifeNightModeRelay(
            ready = { stateMachine.state == CarLifeStateMachine.State.VIDEO_RUNNING },
            send = { night -> sendCommand(CarLifeProtocol.HU_THEME_CHANGE, CarLifeProtocol.themeChangePayload(night)) },
            log = log,
        )

    @Volatile
    private var endReported = false

    @Volatile
    private var entryResult = CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED

    @Volatile
    private var entryRoute = EntryRoute.NONE

    private val entryRequestLock = Any()
    private val entryRetryPolicy = CarLifeEntryRetryPolicy()

    /** 实验关闭时沿用旧的一次性入口请求语义。 */
    private var compatibleEntryRequested = false

    /** 首个视频 access unit 只清一次延迟补请求，避免每帧抢锁。 */
    private val entryVideoSeen = AtomicBoolean(false)
    private var entryWakeRegistration: AutoCloseable? = null
    private var entryRetryHandle: AutoCloseable? = null

    @Volatile
    private var entryWakeAvailable = true

    @Volatile
    private var entryDeferred = false

    @Volatile
    private var manualUserStopRequested = false

    private val earlyRetryLock = Any()

    @Volatile
    private var attemptGeneration = 0L

    @Volatile
    private var earlyRetryRequested = false

    private var earlyRetryCount = 0

    private enum class AttemptOutcome { DONE, EARLY_RETRY }

    @Volatile
    private var lastChannelSummary = "not_started"

    @Volatile
    private var startedAtMs: Long? = null

    @Volatile
    private var endedAtMs: Long? = null
    private var sourceThread: Thread? = null
    private var heartbeatThread: Thread? = null
    private var attachWatchThread: Thread? = null

    @Volatile
    private var connector: CarLifeChannelConnector? = null

    @Volatile
    private var notificationBaseline: CarWithNotificationSnapshot? = null

    @Volatile
    private var commandFramesReceived: Long = 0L

    /** 入口请求发出时本应用不在前台；七口超时时据此提示系统可能拦截了入口。 */
    @Volatile
    var entryLaunchedInBackground: Boolean = false
        private set

    /** 七口等待超时且入口是在后台发起的：诊断按 CARWITH_ENTRY_BLOCKED 归类。 */
    @Volatile
    var entryBlockedSuspected: Boolean = false
        private set

    @Volatile
    var endDiagnosticCode: DiagnosticCode = DiagnosticCode.CARWITH_FAILED
        private set

    @Volatile
    var videoWidth: Int = CarLifeProtocol.DEFAULT_WIDTH
        private set

    @Volatile
    var videoHeight: Int = CarLifeProtocol.DEFAULT_HEIGHT
        private set

    private val stats = CarLifeVideoStats()

    val isRunning: Boolean get() = running.get()

    val state: CarLifeStateMachine.State get() = stateMachine.state

    val accessUnitCount: Long get() = stats.snapshot().frames

    val keyFrameCount: Long get() = stats.snapshot().keyFrames

    val receivedVideoBytes: Long get() = stats.snapshot().bytes

    val videoStats: String get() = stats.snapshot().summary()

    /** 固定状态和计数；可在阻塞 connectAll() 时由报告/remote 只读观察。 */
    fun diagnosticSummary(): String {
        val elapsed = startedAtMs?.let { ((endedAtMs ?: monotonicMs()) - it).coerceAtLeast(0) } ?: 0
        val deferredField = if (entryRetryExperiment) "entryDeferred=$entryDeferred " else ""
        return "schema=1 run=$sourceRun running=${running.get() && !endReported} failed=$endReported " +
            "elapsedMs=$elapsed state=${state.name} " +
            "entry=$entryResult route=$entryRoute background=$entryLaunchedInBackground " +
            deferredField +
            "entryBlockedSuspected=$entryBlockedSuspected code=${endDiagnosticCode.name} " +
            "commandFrames=$commandFramesReceived carwithNotification=[${notificationProbeSummary()}] " +
            "listeners=[${connector?.diagnosticSummary() ?: lastChannelSummary}] video=${videoInfo()} ${stats.snapshot().summary()}"
    }

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        synchronized(earlyRetryLock) {
            earlyRetryRequested = false
            earlyRetryCount = 0
        }
        startedAtMs = monotonicMs()
        notificationBaseline = notificationSnapshot()
        ConnectionDiagnostics.runtimeLog(
            "CARLIFE-DIAG run=$sourceRun event=NOTIFICATION_BASELINE ${notificationProbeSummary()}",
        )
        Bg.run("carlife-source-environment") {
            val fields = CarLifeSourceEnvironment.snapshot(appContext).entries.joinToString(" ") { "${it.key}=${it.value}" }
            ConnectionDiagnostics.runtimeLog("CARLIFE-DIAG run=$sourceRun event=ENV $fields")
        }
        if (!CarLifeLauncher.isAvailable(appContext)) {
            fail("未找到 CarWith（${CarLifeLauncher.CARWITH_PACKAGE}）或 CarLife 组件")
            return false
        }
        when (launchStrategy) {
            CarLifeLaunchStrategy.EXPORTED_ENTRY -> {
                entryLaunchedInBackground = !isAppInForeground()
                entryResult = requestPublicEntry()
                ConnectionDiagnostics.runtimeLog(
                    "CARLIFE-DIAG run=$sourceRun event=ENTRY result=$entryResult background=$entryLaunchedInBackground",
                )
                if (entryResult != CarLifeLauncher.EntryLaunchResult.REQUESTED) {
                    fail("当前 CarWith 版本不允许打开兼容入口，请检查 CarWith 设置")
                    return false
                }
                log("CARLIFE: 已通过应用 Intent 请求 CarWith 公开入口，等待七路端口")
                if (entryLaunchedInBackground) {
                    log("CARLIFE: 本应用当前不在前台，系统可能拦截 CarWith 入口（小米需允许「后台弹出界面」）")
                }
            }

            CarLifeLaunchStrategy.COMPATIBLE -> {
                log("CARLIFE: 先附着已有 CarWith 会话；七口未就绪时再请求入口")
            }

            CarLifeLaunchStrategy.ATTACH_EXISTING -> {
                log("CARLIFE: 附着已有 CarWith 会话，等待七路端口")
            }
        }
        if (launchStrategy == CarLifeLaunchStrategy.COMPATIBLE && entryRetryExperiment) startEntryWakeWatch()
        sourceThread =
            thread(name = "carlife-client", isDaemon = true) {
                connectAndRead()
            }
        return true
    }

    fun sendTouch(
        x: Int,
        y: Int,
        down: Boolean,
    ): Boolean {
        val action =
            touchState.onContact(
                x = x,
                y = y,
                down = down,
                width = videoWidth,
                height = videoHeight,
            ) ?: return false
        return sendTouchAction(action, x, y)
    }

    /** CarWith 是否已进入视频阶段；硬按键/触摸只有此时才会被接受。 */
    fun isVideoRunning(): Boolean = stateMachine.state == CarLifeStateMachine.State.VIDEO_RUNNING

    fun requestKeyFrame(): Boolean {
        if (stateMachine.state != CarLifeStateMachine.State.VIDEO_RUNNING) return false
        return sendCommand(
            CarLifeProtocol.VIDEO_ENCODER_RESET,
            ByteArray(0),
        )
    }

    /**
     * 把接收端当前日夜模式同步给 CarWith。发送可能推迟到 VIDEO_RUNNING；重复值不会重复写。
     * 返回 false 只表示当前 CarWith 明确不支持该广播，不代表接收端信号无效。
     */
    fun setNightMode(night: Boolean): Boolean {
        if (carWithThemeSupported == false) {
            if (unsupportedThemeLogged.compareAndSet(false, true)) {
                val version = carWithTheme.versionName ?: carWithTheme.versionCode?.toString() ?: "未知版本"
                log("CARLIFE: CarWith $version 无日夜间主题入口，保持原状")
            }
            return false
        }
        nightModeRelay.observe(night)
        return true
    }

    fun videoInfo(): String = "${videoWidth}x$videoHeight"

    /** 仅由 `disconnect(USER_STOP)` 标记，避免自动 teardown/视频结束误判入口被拦截。 */
    internal fun markManualUserStop() {
        manualUserStopRequested = true
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val (registration, retryHandle) =
            synchronized(entryRequestLock) {
                entryRetryPolicy.finish()
                val wake = entryWakeRegistration.also { entryWakeRegistration = null }
                val retry = entryRetryHandle.also { entryRetryHandle = null }
                wake to retry
            }
        runCatching { registration?.close() }
        runCatching { retryHandle?.close() }
        markEntryBlockedOnManualStop()
        synchronized(hudLock) {
            if (hudSource != null) {
                hudSource.close()
                onHudGuidance(null)
            }
        }
        if (endedAtMs == null) endedAtMs = monotonicMs()
        releaseActiveTouch()
        connector?.let {
            it.close()
            lastChannelSummary = it.diagnosticSummary()
        }
        connector = null
        sourceThread?.interrupt()
        sourceThread = null
        heartbeatThread?.interrupt()
        heartbeatThread = null
        attachWatchThread?.interrupt()
        attachWatchThread = null
        stateMachine.close()
        ConnectionDiagnostics.runtimeLog("CARLIFE-DIAG event=STOP ${diagnosticSummary()}")
        log("CARLIFE: 七路连接已关闭")
    }

    private fun connectAndRead() {
        val host = "127.0.0.1"
        val deadlineMs = monotonicMs() + LISTENER_WAIT_MS
        var retryIndex = 0
        while (running.get()) {
            val generation =
                synchronized(earlyRetryLock) {
                    attemptGeneration++
                    earlyRetryRequested = false
                    attemptGeneration
                }
            val outcome =
                runConnectionAttempt(
                    host = host,
                    generation = generation,
                    allowEntryRequest = retryIndex == 0,
                    deadlineMs = deadlineMs,
                )
            if (outcome != AttemptOutcome.EARLY_RETRY) return
            retryIndex++
            if (!running.get()) return
            val delayMs = earlyHandshakeRetryDelayMs.coerceAtLeast(0L)
            if (delayMs > 0L) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun runConnectionAttempt(
        host: String,
        generation: Long,
        allowEntryRequest: Boolean,
        deadlineMs: Long,
    ): AttemptOutcome {
        val activeConnector =
            connectorFactory(host) { port ->
                connectCarLifeSocket(host, port, CONNECT_TIMEOUT_MS)
            }
        activeConnector.onAttemptFailed = { attempt, _ ->
            if (allowEntryRequest && launchStrategy == CarLifeLaunchStrategy.COMPATIBLE && attempt == 1) {
                requestCompatibleEntry()
            }
        }
        connector = activeConnector
        try {
            activeConnector.connectAll((deadlineMs - monotonicMs()).coerceAtLeast(1L))
            markSevenPortsReady()
            if (!running.get()) return AttemptOutcome.DONE
            if (entryResult == CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED) {
                entryResult = CarLifeLauncher.EntryLaunchResult.ATTACHED
                entryRoute = EntryRoute.ATTACHED
                ConnectionDiagnostics.runtimeLog(
                    "CARLIFE-DIAG run=$sourceRun event=ENTRY result=$entryResult route=$entryRoute",
                )
                log("CARLIFE: 已附着现有 CarWith 七口会话，无需再打开入口")
                if (launchStrategy == CarLifeLaunchStrategy.COMPATIBLE) startAttachedFirstFrameWatch()
            }
            ConnectionDiagnostics.runtimeLog(
                "CARLIFE-DIAG run=$sourceRun event=LISTENERS_CONNECTED ${activeConnector.diagnosticSummary()} " +
                    "notification=[${notificationProbeSummary()}]",
            )
            log("CARLIFE: 七路连接完成，开始协议握手")
            if (!stateMachine.resetForEarlyRetry()) {
                fail("CarLife 握手状态已推进，不能重试")
                return AttemptOutcome.DONE
            }
            stateMachine.onConnected().forEach { sendAction(it, generation) }
            startChannelReader(CarLifeChannel.VIDEO, activeConnector, generation)
            startChannelReader(CarLifeChannel.MEDIA, activeConnector, generation)
            startChannelReader(CarLifeChannel.TTS, activeConnector, generation)
            startChannelReader(CarLifeChannel.VOICE, activeConnector, generation)
            startChannelReader(CarLifeChannel.DATA, activeConnector, generation)
            readCommandLoop(activeConnector, generation)
            if (isEarlyRetryRequested(generation)) return AttemptOutcome.EARLY_RETRY
            return AttemptOutcome.DONE
        } catch (error: Exception) {
            if (!running.get()) return AttemptOutcome.DONE
            if (isEarlyRetryRequested(generation)) return AttemptOutcome.EARLY_RETRY
            if (tryRequestEarlyHandshakeRetry(generation, "CarLife 命令通道读取失败", error)) {
                return AttemptOutcome.EARLY_RETRY
            }
            DiagnosticExportPolicy.exception("CARLIFE_CONNECT_AND_READ", error)
            fail(error)
            return AttemptOutcome.DONE
        } finally {
            // A peer close is already reported by the channel reader. Only
            // report an unexpected return from the command loop here.
            if (
                running.get() &&
                generation == attemptGeneration &&
                !isEarlyRetryRequested(generation) &&
                stateMachine.state != CarLifeStateMachine.State.FAILED
            ) {
                fail("CarLife 命令通道已结束")
            }
        }
    }

    private fun startEntryWakeWatch() {
        if (!entryRetryExperiment) return
        val registration =
            runCatching {
                entryPowerWakeRegistrar {
                    dispatchEntryWork { retryCompatibleEntryOnPowerReady() }
                }
            }.getOrNull()
        if (registration == null) {
            entryWakeAvailable = false
            ConnectionDiagnostics.runtimeLog(
                "CARLIFE-DIAG run=$sourceRun event=ENTRY_WAKE_UNAVAILABLE reason=REGISTER_FAILED",
            )
            return
        }
        entryWakeAvailable = true
        var closeNow = false
        synchronized(entryRequestLock) {
            if (!running.get() || entryWakeRegistration != null) {
                closeNow = true
            } else {
                entryWakeRegistration = registration
            }
        }
        if (closeNow) runCatching { registration.close() }
    }

    /** 视频已到达：附着无视频的延迟补请求不再成立；每个会话只清一次，避免每帧抢锁。 */
    private fun markVideoArrivedOnce() {
        if (!entryRetryExperiment || !entryVideoSeen.compareAndSet(false, true)) return
        val retryHandle =
            synchronized(entryRequestLock) {
                entryRetryPolicy.onVideoArrived()
                entryDeferred = false
                entryRetryHandle.also { entryRetryHandle = null }
            }
        runCatching { retryHandle?.close() }
    }

    private fun markSevenPortsReady() {
        val retryHandle =
            synchronized(entryRequestLock) {
                entryRetryPolicy.onPortsConnected()
                entryDeferred = false
                entryRetryHandle.also { entryRetryHandle = null }
            }
        runCatching { retryHandle?.close() }
    }

    /**
     * 第一次连接失败或入口需要补发时才请求入口。锁屏/Doze 下不消耗这唯一一次请求，
     * 等亮屏解锁/退出 Doze 后由电源广播补发；旧版回退顺序不变。
     */
    private fun requestCompatibleEntry() {
        if (!entryRetryExperiment) {
            // 实验关闭：保持 #251 之前的一次性入口请求，不检查锁屏/Doze，也不产生延迟诊断。
            performCompatibleEntryRequest()
            return
        }
        var deferredState: EntryPowerState? = null
        // binder 读取放在锁外，锁内只做决策。
        val state = entryPowerState()
        val wakeAvailable = entryWakeAvailable
        val decision =
            synchronized(entryRequestLock) {
                if (!running.get()) return
                // 无法注册电源广播时 fail-open：绕过锁屏/Doze 延迟，仍按旧的一次性入口请求。
                val policyState = if (wakeAvailable) state else ENTRY_READY_POWER_STATE
                val result = entryRetryPolicy.onEntryNeeded(entryClockMs(), policyState)
                if (result == CarLifeEntryRetryPolicy.Decision.DEFER) {
                    entryDeferred = true
                    deferredState = state
                }
                result
            }
        when (decision) {
            CarLifeEntryRetryPolicy.Decision.REQUEST,
            CarLifeEntryRetryPolicy.Decision.REQUEST_ATTACHED_DEFERRED,
            -> performCompatibleEntryRequest()
            CarLifeEntryRetryPolicy.Decision.DEFER -> {
                val state = deferredState ?: return
                ConnectionDiagnostics.runtimeLog(
                    "CARLIFE-DIAG run=$sourceRun event=ENTRY_DEFERRED reason=LOCKED_OR_DOZE " +
                        "interactive=${state.interactive} keyguard=${state.keyguardLocked} idle=${state.deviceIdle}",
                )
                log(ENTRY_DEFERRED_MESSAGE)
            }
            CarLifeEntryRetryPolicy.Decision.IGNORE, CarLifeEntryRetryPolicy.Decision.RETRY_LATER -> Unit
        }
    }

    /** 亮屏/解锁/Doze 变化后的后台补请求入口；只在七口未就绪且策略允许时发出。 */
    internal fun retryCompatibleEntryOnPowerReady() {
        if (!entryRetryExperiment) return
        val state = entryPowerState()
        val decision =
            synchronized(entryRequestLock) {
                if (!running.get() || !entryWakeAvailable) return
                entryRetryPolicy.onPowerStateChanged(entryClockMs(), state)
            }
        applyEntryRetryDecision(decision)
    }

    /** 3 秒节流定时器到期后补发被节流挡住的 ready 重试。 */
    internal fun retryCompatibleEntryAfterThrottle() {
        if (!entryRetryExperiment) return
        val state = entryPowerState()
        val decision =
            synchronized(entryRequestLock) {
                if (!running.get() || !entryWakeAvailable) return
                entryRetryPolicy.onRetryTimerFired(entryClockMs(), state)
            }
        applyEntryRetryDecision(decision)
    }

    private fun applyEntryRetryDecision(decision: CarLifeEntryRetryPolicy.Decision) {
        when (decision) {
            CarLifeEntryRetryPolicy.Decision.REQUEST,
            CarLifeEntryRetryPolicy.Decision.REQUEST_ATTACHED_DEFERRED,
            -> {
                val attachedDeferred = decision == CarLifeEntryRetryPolicy.Decision.REQUEST_ATTACHED_DEFERRED
                cancelScheduledEntryRetry()
                performCompatibleEntryRequest(fromRetry = true, allowAttachedDeferred = attachedDeferred)
            }
            CarLifeEntryRetryPolicy.Decision.RETRY_LATER -> {
                val delayMs =
                    synchronized(entryRequestLock) {
                        entryRetryPolicy.pendingRetryDelayMs(entryClockMs()) ?: 0L
                    }
                scheduleEntryRetryWork(delayMs)
            }
            CarLifeEntryRetryPolicy.Decision.DEFER, CarLifeEntryRetryPolicy.Decision.IGNORE -> Unit
        }
    }

    private fun scheduleEntryRetryWork(delayMs: Long) {
        val handle =
            runCatching {
                scheduleEntryRetry(delayMs) {
                    dispatchEntryWork { retryCompatibleEntryAfterThrottle() }
                }
            }.getOrNull() ?: return
        var closeNew = false
        val old: AutoCloseable? =
            synchronized(entryRequestLock) {
                if (!running.get()) {
                    closeNew = true
                    null
                } else {
                    entryRetryHandle.also { entryRetryHandle = handle }
                }
            }
        if (closeNew) runCatching { handle.close() } else runCatching { old?.close() }
    }

    private fun cancelScheduledEntryRetry() {
        val handle =
            synchronized(entryRequestLock) {
                entryRetryHandle.also { entryRetryHandle = null }
            }
        runCatching { handle?.close() }
    }

    private fun performCompatibleEntryRequest(
        fromRetry: Boolean = false,
        allowAttachedDeferred: Boolean = false,
    ) {
        var claimed = false
        var refundRetry = false
        synchronized(entryRequestLock) {
            if (!entryRetryExperiment) {
                if (running.get() && !compatibleEntryRequested) {
                    compatibleEntryRequested = true
                    claimed = true
                }
            } else {
                // 普通重试在决策后若七口已就绪则放弃；附着无视频的延迟补请求仍允许发出一次。
                val ordinaryRetryBlocked = fromRetry && entryRetryPolicy.isPortsConnected && !allowAttachedDeferred
                // 纵深防御：附着补请求只针对「无视频」；视频已到时放弃并清掉延迟标记。
                val videoAlreadyRunning = allowAttachedDeferred && stats.snapshot().frames > 0L
                if (running.get() && !ordinaryRetryBlocked && !videoAlreadyRunning) {
                    entryDeferred = false
                    claimed = true
                } else {
                    entryDeferred = false
                    // 被拒绝的重试没有真正发出入口：退回已消耗的预算，避免占用每会话上限。
                    refundRetry = fromRetry
                }
            }
        }
        if (!claimed) {
            if (refundRetry) {
                synchronized(entryRequestLock) { entryRetryPolicy.refundReadyRequest() }
            }
            return
        }
        if (fromRetry) {
            ConnectionDiagnostics.runtimeLog("CARLIFE-DIAG run=$sourceRun event=ENTRY_RETRY reason=POWER_READY")
        }
        entryLaunchedInBackground = !isAppInForeground()
        val carWithEntry = requestPublicEntry()
        if (!running.get() || Thread.currentThread().isInterrupted) return
        val legacyEntry =
            if (carWithEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED) {
                CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED
            } else {
                requestLegacyEntry()
            }
        if (!running.get() || Thread.currentThread().isInterrupted) return
        val settingsEntry =
            if (
                carWithEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED ||
                legacyEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED
            ) {
                CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED
            } else {
                requestSettingsEntry()
            }
        if (legacyEntry != CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED) {
            ConnectionDiagnostics.runtimeLog(
                "CARLIFE-DIAG run=$sourceRun event=ENTRY_LEGACY result=$legacyEntry " +
                    "from=$carWithEntry background=$entryLaunchedInBackground",
            )
        }
        if (settingsEntry != CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED) {
            ConnectionDiagnostics.runtimeLog(
                "CARLIFE-DIAG run=$sourceRun event=ENTRY_SETTINGS result=$settingsEntry " +
                    "from=$carWithEntry legacy=$legacyEntry background=$entryLaunchedInBackground",
            )
        }
        val plan = planCompatibleEntry(carWithEntry, legacyEntry, settingsEntry)
        entryResult = plan.result
        entryRoute = plan.route
        ConnectionDiagnostics.runtimeLog(
            "CARLIFE-DIAG run=$sourceRun event=ENTRY result=$entryResult route=$entryRoute " +
                "background=$entryLaunchedInBackground notification=[${notificationProbeSummary()}]",
        )
        when (plan.route) {
            EntryRoute.CARWITH_ENTRY ->
                log("CARLIFE: 已请求 CarWith 公开入口，等待七路端口")
            EntryRoute.LEGACY_ROOT_SERVICE ->
                log("CARLIFE: 已通过 root 启动旧版 CarWith CarLife 服务，等待七路端口")
            EntryRoute.CARWITH_SETTINGS ->
                log("CARLIFE: 当前版本需要原厂设置页启动连接；请在 CarWith 中选择百度 CarLife 无线连接")
            EntryRoute.ATTACHED, EntryRoute.NONE ->
                log("CARLIFE: 无法自动打开 CarWith 入口，继续等待已有七口")
        }
        if (entryLaunchedInBackground && plan.route != EntryRoute.LEGACY_ROOT_SERVICE) {
            log("CARLIFE: 本应用当前不在前台，系统可能拦截 CarWith 入口（小米需允许「后台弹出界面」）")
        }
    }

    /**
     * 七口就绪不代表 CarWith 已建虚拟屏和编码器（例如只开了百度 CarLife 首页，见
     * [CarLifeLauncher.requestCarWithSettings]）。附着后限时内没有视频帧，就按兼容顺序补请求一次入口。
     */
    private fun startAttachedFirstFrameWatch() {
        attachWatchThread =
            thread(name = "carlife-attach-watch", isDaemon = true) {
                try {
                    Thread.sleep(attachedFirstFrameWaitMs)
                } catch (_: InterruptedException) {
                    return@thread
                }
                if (!running.get() || stats.snapshot().frames > 0) return@thread
                ConnectionDiagnostics.runtimeLog(
                    "CARLIFE-DIAG run=$sourceRun event=ATTACHED_NO_VIDEO waitMs=$attachedFirstFrameWaitMs",
                )
                log("CARLIFE: 已附着七口但 ${attachedFirstFrameWaitMs / 1000} s 内无视频帧，CarWith 投射可能未就绪，补请求入口")
                requestCompatibleEntry()
            }
    }

    private fun readCommandLoop(
        activeConnector: CarLifeChannelConnector,
        generation: Long,
    ) {
        val socket =
            activeConnector.socket(CarLifeChannel.COMMAND)
                ?: throw EOFException("CarLife command channel is missing")
        val input = socket.getInputStream()
        while (running.get() && generation == attemptGeneration) {
            val frame = readCarLifeSocket(input, CarLifeChannel.COMMAND.port)
            if (generation != attemptGeneration || !running.get()) return
            synchronized(earlyRetryLock) {
                if (generation != attemptGeneration || earlyRetryRequested) return
                commandFramesReceived++
            }
            handleCommand(frame, generation)
            if (stateMachine.state == CarLifeStateMachine.State.FAILED) {
                fail("CarLife 握手失败（未发送伪造成功结果）")
                return
            }
        }
    }

    private var voiceDiagnostics = 0

    private fun handleCommand(frame: CarLifeFrame) {
        handleCommand(frame, attemptGeneration)
    }

    private fun handleCommand(
        frame: CarLifeFrame,
        generation: Long,
    ) {
        if (handleHudFrame(frame)) return
        if (preferPhoneMic && frame.kind in 0x10022..0x10024 && frame.payload.isEmpty()) {
            if (voiceDiagnostics++ < 16) {
                val event =
                    when (frame.kind) {
                        0x10024 -> "CarWith 请求车机收音，请检查「使用手机麦克风」"
                        0x10023 -> "结束收音"
                        else -> "唤醒状态通知"
                    }
                val muted =
                    runCatching {
                        appContext.getSystemService(android.media.AudioManager::class.java)?.isMicrophoneMute
                    }.getOrNull()
                log("VOICE: 0x${frame.kind.toString(16)} $event 手机麦克风静音=$muted")
            }
            return
        }
        val result = commandRouter.route(frame)
        result.log?.let { message -> log(message) }
        result.actions.forEach { sendAction(it, generation) }
        if (result.returnToCar) onReturnToCar()
        if (frame.kind == CarLifeProtocol.MD_PROTOCOL_MATCH && !result.failed) startHeartbeat()
        if (result.encryptionReady) {
            log("CARLIFE: AES 已就绪，请求视频初始化")
            val (width, height) = requestedVideoSize ?: (CarLifeProtocol.DEFAULT_WIDTH to CarLifeProtocol.DEFAULT_HEIGHT)
            log("CARLIFE: 请求编码尺寸 ${width}x$height（以 VIDEO_INIT_DONE 返回为准）")
            stateMachine.requestVideoInit(width, height).forEach { sendAction(it, generation) }
            startHeartbeat()
        }
        if (frame.kind == CarLifeProtocol.VIDEO_ENCODER_INIT_DONE &&
            stateMachine.state != CarLifeStateMachine.State.FAILED
        ) {
            // The router already decrypted and validated the negotiated format.
            val format = stateMachine.videoFormat ?: return
            if (touchState.releasePoint() != null) {
                sendTouchAction(CarLifeTouchAction.UP, videoWidth, videoHeight)
            }
            videoWidth = format.width
            videoHeight = format.height
            // issue #127：把「请求尺寸 / 是否声明 DISABLE_RESOLUTION_OPTION=1 / 实际返回」放在同一行，
            // 支持报告里可直接判断出画协商是否被 CarWith 采纳（实际尺寸始终以此为准）。
            requestedVideoSize?.let { (requestedWidth, requestedHeight) ->
                val adopted = requestedWidth == format.width && requestedHeight == format.height
                val declared =
                    if (preferVehicleResolution) "（已声明 DISABLE_RESOLUTION_OPTION=1）" else "（未声明 DISABLE_RESOLUTION_OPTION）"
                val outcome = if (adopted) "已采纳" else "未采纳（以实际返回为准）"
                log(
                    "CARLIFE: 出画协商请求 ${requestedWidth}x$requestedHeight$declared" +
                        "，CarWith 实际返回 ${format.width}x${format.height}@${format.fps}——$outcome",
                )
            }
            nightModeRelay.onVideoReady()
            if (stateMachine.state == CarLifeStateMachine.State.VIDEO_RUNNING && hudSource?.beginQuery() == true) {
                if (sendCommand(CarLifeHudSource.QUERY, CarLifeHudSource.moduleRequest())) {
                    log("HUD: CarWith 已查询转向导航能力")
                }
            }
        }
    }

    private fun startChannelReader(
        channel: CarLifeChannel,
        activeConnector: CarLifeChannelConnector,
        generation: Long,
    ) {
        thread(name = "carlife-read-${channel.name.lowercase()}", isDaemon = true) {
            val socket = activeConnector.socket(channel) ?: return@thread
            try {
                val input = socket.getInputStream()
                while (running.get() && generation == attemptGeneration) {
                    val frame = readCarLifeSocket(input, channel.port)
                    if (generation != attemptGeneration || !running.get()) return@thread
                    if (channel == CarLifeChannel.VIDEO) {
                        handleVideo(frame)
                    } else if (channel == CarLifeChannel.DATA) {
                        handleHudFrame(frame)
                    } else if (channel != CarLifeChannel.COMMAND) {
                        handleAudio(frame)
                    }
                }
            } catch (_: EOFException) {
                connectionClosed(channel, generation)
            } catch (error: Exception) {
                if (running.get() && generation == attemptGeneration) {
                    DiagnosticExportPolicy.exception("CARLIFE_READ_${channel.name}", error)
                    log("CARLIFE: ${channel.name} 读取失败：${error.message}")
                }
                connectionClosed(channel, generation)
            }
        }
    }

    /** Decrypt optional navigation frames only inside a live, authenticated video session. */
    internal fun handleHudFrame(frame: CarLifeFrame): Boolean {
        val hud = hudSource ?: return false
        val capability = frame.channel == CarLifeProtocol.PORT_COMMAND && frame.kind == CarLifeHudSource.CAPABILITIES
        if (!capability && frame.kind != CarLifeHudSource.NEXT_TURN) return false
        if (!running.get() || stateMachine.state != CarLifeStateMachine.State.VIDEO_RUNNING) return true
        val cipher = stateMachine.payloadCipher ?: return true
        val body = runCatching { cipher.decrypt(frame.payload) }.getOrNull()
        if (capability) {
            when (hud.acceptCapabilities(body)) {
                true -> {
                    if (sendCommand(CarLifeHudSource.SUBSCRIBE, CarLifeHudSource.moduleRequest())) {
                        log("HUD: CarWith 转向导航已订阅")
                    }
                }

                false -> log("HUD: CarWith 未确认支持转向导航，不订阅")
                null -> Unit
            }
        } else {
            synchronized(hudLock) {
                val cue = hud.receiveTurn(body)
                if (running.get()) onHudGuidance(cue)
            }
        }
        return true
    }

    internal fun handleVideo(frame: CarLifeFrame) {
        if (frame.kind != CarLifeProtocol.VIDEO_FRAME) return
        val cipher = stateMachine.payloadCipher
        val payload =
            if (cipher != null && frame.payload.isNotEmpty()) {
                runCatching { cipher.decrypt(frame.payload) }
                    .getOrElse {
                        fail("CarLife 视频解密失败")
                        return
                    }
            } else {
                frame.payload
            }
        videoParser.push(frame.timestamp.toLong() and 0xFFFF_FFFFL, payload).forEach { accessUnit ->
            stats.record(accessUnit)
            markVideoArrivedOnce()
            accessUnit.dimensions()?.let { (width, height) ->
                videoWidth = width
                videoHeight = height
            }
            val snapshot = stats.snapshot()
            if (snapshot.frames == 1L || accessUnit.keyFrame) {
                log("CARLIFE: 视频帧 #${snapshot.frames} ${videoInfo()} ${snapshot.summary()}")
            }
            onAccessUnit(accessUnit)
        }
    }

    internal fun handleAudio(frame: CarLifeFrame) {
        val channel = CarLifeChannel.fromPort(frame.channel) ?: return
        val parser = audioParsers[channel] ?: return
        if (seenAudioKinds.add(channel to frame.kind)) {
            log("CARLIFE: ${channel.name} 首次收到 kind=0x${frame.kind.toString(16)} ${frame.payload.size}B")
        }
        val payload =
            runCatching {
                // This session connects specifically to com.baidu.carlife.xiaomi.
                CarLifeAudioPayload.decode(frame, stateMachine.payloadCipher, CarLifeAudioPayload.Mode.XIAOMI_MIX)
            }.getOrElse {
                parser.reset()
                log("CARLIFE: ${channel.name} 音频解密失败")
                return
            }
        val event = parser.parse(channel, frame.copy(payload = payload))
        if (event == null) {
            // PCM 在没有有效 INIT 时、INIT 字段不合法时、未知 kind 时都会被静默丢弃。
            val count = unparsedAudio.merge(channel, 1L, Long::plus) ?: 1L
            if (count == 1L || count % UNPARSED_AUDIO_LOG_EVERY == 0L) {
                log(
                    "CARLIFE: ${channel.name} 音频帧未解析 kind=0x${frame.kind.toString(16)} ${payload.size}B" +
                        "（累计 $count；PCM 须先有有效 INIT）${initFieldsSummary(frame.kind, payload)}",
                )
            }
            return
        }
        when (event) {
            is CarLifeAudioEvent.Init ->
                log(
                    "CARLIFE: ${channel.name} 音频初始化 " +
                        "${event.sampleRate}Hz ${event.channels}ch ${event.bitsPerSample}bit",
                )

            is CarLifeAudioEvent.Pcm -> Unit
            is CarLifeAudioEvent.Stop -> log("CARLIFE: ${channel.name} 音频停止 0x${frame.kind.toString(16)}")
        }
        onAudioEvent(channel, event)
    }

    private fun sendAction(
        action: CarLifeStateMachine.Action,
        generation: Long = attemptGeneration,
    ) {
        if (!running.get() || generation != attemptGeneration) return
        val socket = connector?.socket(CarLifeChannel.COMMAND)
        if (socket == null) {
            if (!tryRequestEarlyHandshakeRetry(generation, "CarLife 命令通道未连接")) {
                fail("CarLife 命令通道未连接")
            }
            return
        }
        try {
            val cipher = stateMachine.payloadCipher
            val body =
                if (cipher != null) {
                    cipher.encrypt(action.payload)
                } else {
                    action.payload
                }
            synchronized(socket) {
                socket.getOutputStream().apply {
                    write(CarLifeProtocol.encodeCommand(action.kind, body))
                    flush()
                }
            }
            log("CARLIFE: TX 0x${action.kind.toString(16)} ${action.payload.size}B")
            if (action.kind == CarLifeProtocol.HU_FEATURE_RESPONSE) {
                val features = CarLifeProtocol.parseFeatures(action.payload)
                log(
                    "CARLIFE: 功能协商 " +
                        features.entries.joinToString(" ") { (key, value) -> "$key=$value" },
                )
            }
        } catch (error: Exception) {
            DiagnosticExportPolicy.exception("CARLIFE_SEND_COMMAND", error)
            if (!tryRequestEarlyHandshakeRetry(generation, "CarLife 命令发送失败", error)) {
                fail("CarLife 命令发送失败：${error.message}")
            }
        }
    }

    private fun sendCommand(
        kind: Int,
        payload: ByteArray,
    ): Boolean {
        val socket = connector?.socket(CarLifeChannel.COMMAND) ?: return false
        return runCatching {
            val cipher = stateMachine.payloadCipher
            val body = if (cipher != null) cipher.encrypt(payload) else payload
            synchronized(socket) {
                socket.getOutputStream().apply {
                    write(CarLifeProtocol.encodeCommand(kind, body))
                    flush()
                }
            }
            true
        }.getOrElse {
            connectionClosed(CarLifeChannel.COMMAND)
            false
        }
    }

    private fun startHeartbeat() {
        if (heartbeatThread != null) return
        heartbeatThread =
            thread(name = "carlife-video-heartbeat", isDaemon = true) {
                try {
                    while (running.get()) {
                        Thread.sleep(VIDEO_HEARTBEAT_INTERVAL_MS)
                        if (!running.get()) break
                        sendVideoHeartbeat()
                    }
                } catch (_: InterruptedException) {
                    // stop() interrupts the sleeping worker; cancellation is not a session failure.
                    Thread.currentThread().interrupt()
                }
            }
    }

    private fun sendVideoHeartbeat() {
        val socket = connector?.socket(CarLifeChannel.VIDEO) ?: return
        val timestamp = (System.currentTimeMillis() / 1000L).toInt()
        val cipher = stateMachine.payloadCipher
        val payload =
            if (cipher == null) {
                ByteArray(0)
            } else {
                cipher.encrypt(ByteArray(0))
            }
        runCatching {
            synchronized(socket) {
                socket.getOutputStream().apply {
                    write(CarLifeProtocol.encodeVideo(CarLifeProtocol.VIDEO_HEARTBEAT, timestamp, payload))
                    flush()
                }
            }
        }.onFailure { connectionClosed(CarLifeChannel.VIDEO) }
    }

    private fun sendTouchAction(
        action: CarLifeTouchAction,
        x: Int,
        y: Int,
    ): Boolean {
        if (stateMachine.state != CarLifeStateMachine.State.VIDEO_RUNNING) return false
        val socket = connector?.socket(CarLifeChannel.TOUCH) ?: return false
        val kind =
            when (action) {
                CarLifeTouchAction.DOWN -> CarLifeProtocol.TOUCH_DOWN
                CarLifeTouchAction.MOVE -> CarLifeProtocol.TOUCH_MOVE
                CarLifeTouchAction.UP -> CarLifeProtocol.TOUCH_UP
            }
        return runCatching {
            val cipher = stateMachine.payloadCipher
            val payload = CarLifeProtocol.touchPayload(x, y)
            val body = if (cipher != null) cipher.encrypt(payload) else payload
            synchronized(socket) {
                socket.getOutputStream().apply {
                    write(CarLifeProtocol.encodeCommand(kind, body))
                    flush()
                }
            }
            true
        }.getOrElse {
            connectionClosed(CarLifeChannel.TOUCH)
            false
        }
    }

    /** 车机硬按键 → CarWith（0x68008）；未进入视频阶段或发送失败返回 false。 */
    fun sendHardKey(keyCode: Int): Boolean {
        if (stateMachine.state != CarLifeStateMachine.State.VIDEO_RUNNING) return false
        val socket = connector?.socket(CarLifeChannel.TOUCH) ?: return false
        return runCatching {
            val payload = CarLifeProtocol.hardKeyPayload(keyCode)
            val body = stateMachine.payloadCipher?.encrypt(payload) ?: payload
            synchronized(socket) {
                socket.getOutputStream().apply {
                    write(CarLifeProtocol.encodeCommand(CarLifeProtocol.TOUCH_CAR_HARD_KEY_CODE, body))
                    flush()
                }
            }
            true
        }.getOrElse {
            connectionClosed(CarLifeChannel.TOUCH)
            false
        }
    }

    private fun releaseActiveTouch() {
        val (x, y) = touchState.releasePoint() ?: return
        sendTouchAction(CarLifeTouchAction.UP, x, y)
    }

    /** INIT 解析失败时附上三个 protobuf 字段，便于判断是格式不合法还是解密不对。 */
    private fun initFieldsSummary(
        kind: Int,
        payload: ByteArray,
    ): String {
        if (kind != CarLifeProtocol.MEDIA_INIT && kind != CarLifeProtocol.NAVI_TTS_INIT && kind != CarLifeProtocol.VR_AUDIO_INIT) return ""
        val fields = (1..3).map { field -> runCatching { CarLifeAudioParser.firstIntField(payload, field) }.getOrNull() }
        return " INIT 字段 rate=${fields[0]} channels=${fields[1]} format=${fields[2]}"
    }

    private fun connectionClosed(channel: CarLifeChannel) {
        connectionClosed(channel, attemptGeneration)
    }

    private fun connectionClosed(
        channel: CarLifeChannel,
        generation: Long,
    ) {
        if (!running.get() || generation != attemptGeneration) return
        if (channel == CarLifeChannel.COMMAND || channel == CarLifeChannel.VIDEO) {
            val message = "CarLife 关键通道 ${channel.name} 已断开"
            if (tryRequestEarlyHandshakeRetry(generation, message)) return
            fail(message)
        } else {
            if (channel == CarLifeChannel.DATA) {
                synchronized(hudLock) {
                    hudSource?.clear()
                    if (hudSource != null) onHudGuidance(null)
                }
            }
            log("CARLIFE: 非关键通道 ${channel.name} 已断开")
        }
    }

    private fun isEarlyRetryRequested(generation: Long): Boolean =
        synchronized(earlyRetryLock) {
            generation == attemptGeneration && earlyRetryRequested
        }

    private fun canRetryEarlyHandshake(): Boolean {
        if (manualUserStopRequested || endReported) return false
        if (commandFramesReceived > 0L || stats.snapshot().frames > 0L) return false
        val state = stateMachine.state
        if (state != CarLifeStateMachine.State.CONNECTED && state != CarLifeStateMachine.State.VERSION_SENT) return false
        return connector?.progressSnapshot()?.allConnectedOnce == true
    }

    /**
     * CarWith 冷启动时旧服务可能先接受七口再 reset。只有尚未收到任何 CarLife 命令/视频、
     * 状态机仍停在版本探测、应用仍在前台且不是用户停止时，才关闭当前七口并在有界预算内重试。
     */
    private fun tryRequestEarlyHandshakeRetry(
        generation: Long,
        reason: String,
        error: Exception? = null,
    ): Boolean {
        val foreground = isAppInForeground()
        val retry: Int
        val maxAttempts: Int
        val target: CarLifeChannelConnector?
        synchronized(earlyRetryLock) {
            if (generation != attemptGeneration || !running.get()) return false
            if (earlyRetryRequested) return true
            if (!foreground || !canRetryEarlyHandshake()) return false
            val max = earlyHandshakeRetryMaxAttempts.coerceAtLeast(0)
            if (earlyRetryCount >= max) return false
            earlyRetryCount++
            retry = earlyRetryCount
            maxAttempts = max
            earlyRetryRequested = true
            target = connector
        }
        error?.let { DiagnosticExportPolicy.exception("CARLIFE_EARLY_HANDSHAKE_RETRY", it) }
        ConnectionDiagnostics.runtimeLog(
            "CARLIFE-DIAG run=$sourceRun event=EARLY_HANDSHAKE_RETRY attempt=$retry/$maxAttempts reason=$reason",
        )
        log("CARLIFE: 七路已连上但握手前断开（$reason），${earlyHandshakeRetryDelayMs}ms 后重试七路连接（$retry/$maxAttempts）")
        runCatching { target?.close() }
        return true
    }

    private fun fail(error: Exception) {
        fail("CarLife 客户端失败", error)
    }

    private fun fail(
        message: String,
        error: Exception? = null,
    ) {
        if (!endReported) {
            val code = classifyTerminalFailure(error)
            endDiagnosticCode = code
            entryBlockedSuspected = code == DiagnosticCode.CARWITH_ENTRY_BLOCKED
            endReported = true
            if (endedAtMs == null) endedAtMs = monotonicMs()
            val finalMessage =
                if (error == null) {
                    clientFailureMessage(message, code)
                } else {
                    clientFailureMessage(error, code)
                }
            ConnectionDiagnostics.runtimeLog("CARLIFE-DIAG event=FAILED ${diagnosticSummary()}")
            log("CARLIFE: $finalMessage")
            onEnded(finalMessage)
        }
        stop()
    }

    /**
     * 仅手动停止路径保留入口疑点：后台入口请求未观察到七口，不能因 USER_STOP 掩盖入口阶段问题。
     * 已延迟的入口由 summary 的 entryDeferred 字段标记；自动 teardown/视频结束不在此列。
     */
    private fun markEntryBlockedOnManualStop() {
        // 实验关闭时不新增入口疑点字段，保持 #251 之前的 summary 与错误码。
        if (!entryRetryExperiment || !manualUserStopRequested || endReported || entryDeferred) return
        val connectedOnce = connector?.progressSnapshot()?.allConnectedOnce == true
        if (
            !connectedOnce &&
            entryLaunchedInBackground &&
            entryResult != CarLifeLauncher.EntryLaunchResult.NOT_REQUESTED
        ) {
            entryBlockedSuspected = true
            endDiagnosticCode = DiagnosticCode.CARWITH_ENTRY_BLOCKED
        }
    }

    private fun classifyTerminalFailure(error: Exception?): DiagnosticCode {
        val listenerProgress = connector?.progressSnapshot()
        return CarWithEntryDiagnosis.classify(
            CarWithEntryDiagnosis.Evidence(
                listenersTimedOut = error is CarLifeListenerTimeoutException,
                listenersConnectedOnce = listenerProgress?.allConnectedOnce == true,
                commandFramesReceived = commandFramesReceived,
                entryLaunchedInBackground = entryLaunchedInBackground,
                notification = notificationSnapshot(),
                notificationBaseline = notificationBaseline,
                entryDeferred = entryDeferred,
            ),
        )
    }

    private fun notificationProbeSummary(): String =
        runCatching {
            notificationSnapshot().diagnosticSummary(SystemClock.elapsedRealtime(), notificationBaseline)
        }.getOrElse { "unavailable:${it.javaClass.simpleName}" }

    /** 连接前已有七口，或实际请求到的入口及回退层级。 */
    enum class EntryRoute { NONE, ATTACHED, CARWITH_ENTRY, LEGACY_ROOT_SERVICE, CARWITH_SETTINGS }

    internal companion object {
        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000

        const val UNPARSED_AUDIO_LOG_EVERY = 2_000L

        data class EntryPlan(
            val result: CarLifeLauncher.EntryLaunchResult,
            val route: EntryRoute,
        )

        /**
         * 选入口：CarWith 自己的公开入口优先，其次 root 启动旧版内部服务，
         * 最后打开原厂设置页让用户完成无线连接。百度 CarLife 首页不在此列。
         */
        fun planCompatibleEntry(
            carWithEntry: CarLifeLauncher.EntryLaunchResult,
            legacyEntry: CarLifeLauncher.EntryLaunchResult,
            settingsEntry: CarLifeLauncher.EntryLaunchResult,
        ): EntryPlan =
            when {
                carWithEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED ->
                    EntryPlan(carWithEntry, EntryRoute.CARWITH_ENTRY)
                legacyEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED ->
                    EntryPlan(legacyEntry, EntryRoute.LEGACY_ROOT_SERVICE)
                settingsEntry == CarLifeLauncher.EntryLaunchResult.REQUESTED ->
                    EntryPlan(settingsEntry, EntryRoute.CARWITH_SETTINGS)
                else -> EntryPlan(settingsEntry, EntryRoute.NONE)
            }

        fun clientFailureMessage(
            error: Exception,
            code: DiagnosticCode,
        ): String = clientFailureMessage("CarLife 客户端失败：${error.message ?: error.javaClass.simpleName}", code)

        fun clientFailureMessage(
            base: String,
            code: DiagnosticCode,
        ): String =
            when (code) {
                DiagnosticCode.CARWITH_ENTRY_BLOCKED ->
                    "$ENTRY_BLOCKED_HINT（小米需允许「后台弹出界面」，或保持 mcarplay 在前台后重连）；$base"
                DiagnosticCode.CARWITH_ENTRY_DEFERRED ->
                    "$ENTRY_DEFERRED_HINT；$base"
                DiagnosticCode.CARWITH_ENTRY_NOT_OBSERVED ->
                    "$ENTRY_NOT_OBSERVED_HINT；$base"
                DiagnosticCode.CARWITH_ENTRY_STATUS_UNKNOWN ->
                    "$ENTRY_STATUS_UNKNOWN_HINT；$base"
                DiagnosticCode.CARWITH_LISTENERS_PENDING ->
                    "$LISTENERS_PENDING_HINT；$base"
                DiagnosticCode.CARWITH_PROTOCOL_SILENT ->
                    "$PROTOCOL_SILENT_HINT；$base"
                else -> base
            }

        const val ENTRY_DEFERRED_MESSAGE = "CARLIFE: 手机处于锁屏/Doze，暂不请求 CarWith 入口，等待解锁或退出 Doze 后重试"
        const val ENTRY_DEFERRED_HINT = "七路未就绪；手机处于锁屏或 Doze，CarWith 入口请求已推迟，请解锁手机并退出 Doze 后重试"
        const val ENTRY_BLOCKED_HINT = "CarWith 入口在后台发起，可能被系统拦截"
        private val ENTRY_READY_POWER_STATE = EntryPowerState(interactive = true, keyguardLocked = false, deviceIdle = false)
        const val ENTRY_NOT_OBSERVED_HINT = "七路未就绪，且通知使用权开启时未观察到 CarWith 通知"
        const val ENTRY_STATUS_UNKNOWN_HINT = "七路未就绪；通知使用权不足，无法判断 CarWith 入口是否执行"
        const val LISTENERS_PENDING_HINT = "已观察到 CarWith 通知，但七路端口未就绪"
        const val PROTOCOL_SILENT_HINT = "七路已连接，但未收到 CarLife 协议响应"

        const val CONNECT_TIMEOUT_MS = 800
        const val LISTENER_WAIT_MS = 25_000L

        /** 七口刚连上、尚未收到任何协议响应时的冷启动早期重置重试上限。 */
        const val EARLY_HANDSHAKE_RETRY_MAX_ATTEMPTS = 2
        const val EARLY_HANDSHAKE_RETRY_DELAY_MS = 400L

        /** 附着已有七口后等待首个视频帧的时长；超时才补请求入口。 */
        const val ATTACHED_FIRST_FRAME_WAIT_MS = 8_000L
        const val VIDEO_HEARTBEAT_INTERVAL_MS = 1_000L
    }
}
