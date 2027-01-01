package com.mcarplay.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Network
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Surface
import androidx.annotation.StringRes
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayNightMode
import com.mcarplay.app.airplay.DisplaySurfaceReport
import com.mcarplay.app.airplay.ExplicitStartClaimRetryTracker
import com.mcarplay.app.airplay.ExplicitStartScreenClaim
import com.mcarplay.app.airplay.PairVerifyClient
import com.mcarplay.app.airplay.RecoveryOutcome
import com.mcarplay.app.airplay.ScreenOwnership
import com.mcarplay.app.airplay.ScreenOwnershipClient
import com.mcarplay.app.airplay.ScreenOwnershipRuntime
import com.mcarplay.app.airplay.ScreenOwnershipScheduling
import com.mcarplay.app.airplay.automaticStartContinuesManualTrip
import com.mcarplay.app.airplay.shouldCancelExplicitStartScreenClaim
import com.mcarplay.app.audio.AudioChannelStarter
import com.mcarplay.app.audio.AudioChannelState
import com.mcarplay.app.audio.AudioClaim
import com.mcarplay.app.audio.AudioClientPort
import com.mcarplay.app.audio.AudioDetectionPort
import com.mcarplay.app.audio.AudioDuckingPrefs
import com.mcarplay.app.audio.AudioProfile
import com.mcarplay.app.audio.AudioProfileMemory
import com.mcarplay.app.audio.AudioSender
import com.mcarplay.app.audio.AudioSenderSpec
import com.mcarplay.app.audio.AudioSessionPort
import com.mcarplay.app.audio.AudioSetup
import com.mcarplay.app.audio.AudioSourcePort
import com.mcarplay.app.audio.AudioStartDiagnostics
import com.mcarplay.app.audio.AudioStartMemory
import com.mcarplay.app.audio.AudioTeardown
import com.mcarplay.app.audio.AudioTeardownOutput
import com.mcarplay.app.audio.AudioTeardownState
import com.mcarplay.app.audio.AudioTuning
import com.mcarplay.app.audio.CarLifeAudioBridge
import com.mcarplay.app.audio.Mib3LinkWatchdog
import com.mcarplay.app.bt.AutoConnectPrefs
import com.mcarplay.app.bt.AutoConnectRequests
import com.mcarplay.app.bt.AutoReconnectGuard
import com.mcarplay.app.bt.BleCarPlayDiscovery
import com.mcarplay.app.bt.BluetoothDiagnostics
import com.mcarplay.app.bt.BluetoothListenerStartPolicy
import com.mcarplay.app.bt.BtCoexGuard
import com.mcarplay.app.bt.BtEnhancementPrefs
import com.mcarplay.app.bt.BtProfilePolicySuppressor
import com.mcarplay.app.bt.BtProfiles
import com.mcarplay.app.bt.BtRootEnhancements
import com.mcarplay.app.bt.BtSessionGate
import com.mcarplay.app.bt.BtStormGuard
import com.mcarplay.app.bt.CompanionPresenceHelper
import com.mcarplay.app.bt.DashboardA2dpGuard
import com.mcarplay.app.bt.Iap2BluetoothClient
import com.mcarplay.app.bt.Iap2BluetoothServer
import com.mcarplay.app.bt.TargetDevicePrefs
import com.mcarplay.app.bt.countsAsAutoReconnectFailure
import com.mcarplay.app.bt.peerUnknownOrMatches
import com.mcarplay.app.carlife.CarLifeLauncher
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarLifeSessionRegistry
import com.mcarplay.app.carlife.CarWithVideoNegotiation
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ReceiverDetectionRuntime
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.compat.ScreenReturnPolicy
import com.mcarplay.app.compat.ScreenReturnStrategy
import com.mcarplay.app.compat.VehiclePresetRuntime
import com.mcarplay.app.diagnostics.AutoConnectTraceResult
import com.mcarplay.app.diagnostics.AutoConnectTraceStage
import com.mcarplay.app.diagnostics.ConnectionDiagnostics
import com.mcarplay.app.diagnostics.ConnectionMilestone
import com.mcarplay.app.diagnostics.ConnectionStage
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.diagnostics.DiagnosticRedactor
import com.mcarplay.app.diagnostics.StreamEnvironment
import com.mcarplay.app.i18n.AppLanguage
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.iap2.SavedWifiCredentialStore
import com.mcarplay.app.iap2.WifiCredentialCache
import com.mcarplay.app.iap2.WifiCredentialLookup
import com.mcarplay.app.iap2.WifiCredentialSource
import com.mcarplay.app.iap2.rememberEndpoint
import com.mcarplay.app.input.HidCalibrationResult
import com.mcarplay.app.input.HidCalibrationSession
import com.mcarplay.app.input.HidNavigation
import com.mcarplay.app.input.RawHidFrame
import com.mcarplay.app.media.AutoPlaySuppressor
import com.mcarplay.app.media.MediaSessionsState
import com.mcarplay.app.media.ProjectionSource
import com.mcarplay.app.net.AirPlayFeatures
import com.mcarplay.app.net.CarPlayCtrlAdvertiser
import com.mcarplay.app.net.CarPlayServiceBrowser
import com.mcarplay.app.net.CarWifiHandoffRequest
import com.mcarplay.app.net.CarWifiHandoffSource
import com.mcarplay.app.net.CarWifiInternetPreference
import com.mcarplay.app.net.CarWifiJoiner
import com.mcarplay.app.net.CarWifiLink
import com.mcarplay.app.net.CarWifiPendingEndpointPort
import com.mcarplay.app.net.CarWifiShellPort
import com.mcarplay.app.net.CarWifiShellResult
import com.mcarplay.app.net.CarWifiState
import com.mcarplay.app.net.CarWifiTemporaryForgetResult
import com.mcarplay.app.net.CarWifiTemporaryJoinResult
import com.mcarplay.app.net.CarWifiUiPort
import com.mcarplay.app.net.CtrlInviteGate
import com.mcarplay.app.net.DiscoveredEndpoint
import com.mcarplay.app.net.EarlyWifiJoinResult
import com.mcarplay.app.net.EndpointHosts
import com.mcarplay.app.net.EndpointResolver
import com.mcarplay.app.net.InviteView
import com.mcarplay.app.net.SocketLease
import com.mcarplay.app.net.SocketLeaseFactory
import com.mcarplay.app.net.WifiCarPlayConnector
import com.mcarplay.app.net.WifiChoiceVisibility
import com.mcarplay.app.net.WifiConfirmation
import com.mcarplay.app.net.WifiConnectionPermissions
import com.mcarplay.app.net.WifiPromptAnswer
import com.mcarplay.app.service.CarPlayService
import com.mcarplay.app.service.ScreenLockMonitor
import com.mcarplay.app.service.ScreenPowerController
import com.mcarplay.app.service.StreamingWifiLock
import com.mcarplay.app.session.ActiveSessionMarkerStore
import com.mcarplay.app.session.Attempt
import com.mcarplay.app.session.AttemptClientPort
import com.mcarplay.app.session.AttemptEventCarLife
import com.mcarplay.app.session.AttemptEventDashboard
import com.mcarplay.app.session.AttemptEventWiring
import com.mcarplay.app.session.AttemptInput
import com.mcarplay.app.session.AttemptJoinPort
import com.mcarplay.app.session.AttemptLifecyclePort
import com.mcarplay.app.session.AttemptMediaStartup
import com.mcarplay.app.session.AttemptMediaStartupPort
import com.mcarplay.app.session.AttemptNetworkPort
import com.mcarplay.app.session.AttemptOutcome
import com.mcarplay.app.session.AttemptOutput
import com.mcarplay.app.session.AttemptRegistry
import com.mcarplay.app.session.AttemptRunFacts
import com.mcarplay.app.session.AttemptRunner
import com.mcarplay.app.session.AttemptScope
import com.mcarplay.app.session.AttemptScreenPlanFactory
import com.mcarplay.app.session.AttemptScreenPlanPort
import com.mcarplay.app.session.AudioSelection
import com.mcarplay.app.session.BluetoothDetachRequests
import com.mcarplay.app.session.BuiltScreenPlan
import com.mcarplay.app.session.CarLifeStreamPorts
import com.mcarplay.app.session.ConnectionSession
import com.mcarplay.app.session.CurrentClientSlot
import com.mcarplay.app.session.DashboardScreenRecovery
import com.mcarplay.app.session.DirtySessionRecovery
import com.mcarplay.app.session.DiscoveryWifiRetry
import com.mcarplay.app.session.EventCommandRouter
import com.mcarplay.app.session.GracefulTeardownCoordinator
import com.mcarplay.app.session.GracefulTeardownTarget
import com.mcarplay.app.session.LegacySessionUiPort
import com.mcarplay.app.session.MediaNavigationBridge
import com.mcarplay.app.session.PairingPreferences
import com.mcarplay.app.session.PreparedAttempt
import com.mcarplay.app.session.ProjectionControlSurface
import com.mcarplay.app.session.RealAttemptScope
import com.mcarplay.app.session.ScreenRecoveryPort
import com.mcarplay.app.session.ScreenRecoveryResult
import com.mcarplay.app.session.ScreenSenderPlan
import com.mcarplay.app.session.SessionAction
import com.mcarplay.app.session.SessionCancelSignal
import com.mcarplay.app.session.SessionEvent
import com.mcarplay.app.session.SessionIdentity
import com.mcarplay.app.session.SessionLog
import com.mcarplay.app.session.SessionSnapshot
import com.mcarplay.app.session.SessionSnapshotHolder
import com.mcarplay.app.session.SessionSnapshotMetrics
import com.mcarplay.app.session.SessionStateCommit
import com.mcarplay.app.session.SessionStateSnapshot
import com.mcarplay.app.session.SessionUiPort
import com.mcarplay.app.session.StreamPipeline
import com.mcarplay.app.session.canRecoverWifiLoss
import com.mcarplay.app.session.stopDiscoveryOnWifiLoss
import com.mcarplay.app.settings.DashboardMaps
import com.mcarplay.app.settings.DisplayPrefs
import com.mcarplay.app.settings.InternetNetwork
import com.mcarplay.app.settings.InternetNetworkPolicy
import com.mcarplay.app.settings.InternetNetworkPrefs
import com.mcarplay.app.settings.MediaPrefs
import com.mcarplay.app.settings.ProjectionInternetStatus
import com.mcarplay.app.settings.SessionInternetSnapshotStore
import com.mcarplay.app.settings.VideoSource
import com.mcarplay.app.settings.VideoSourcePrefs
import com.mcarplay.app.shizuku.CarInputClient
import com.mcarplay.app.shizuku.Shell
import com.mcarplay.app.shizuku.ShizukuGate
import com.mcarplay.app.shizuku.TemporaryWifiForgetOutcome
import com.mcarplay.app.shizuku.TemporaryWifiJoinOutcome
import com.mcarplay.app.ui.ScreenDimmer
import com.mcarplay.app.ui.car.DashboardProjection
import com.mcarplay.app.usb.UsbMediaEndpoint
import com.mcarplay.app.util.Bg
import com.mcarplay.app.util.DebugFileLog
import com.mcarplay.app.video.VideoSender
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Claim 成功后把本轮初始夜间模式经当前 source 应用；null 表示接收端未声明。 */
internal fun applyClaimNightMode(
    nightMode: Boolean?,
    controls: ProjectionControlSurface,
): Boolean = nightMode?.let(controls::setNightMode) ?: false

/** 自动起播的 MEDIA_START 只能在 source 仍是当前轮时发送，旧轮 source 不得收到。 */
internal fun sendMediaStartIfCurrent(
    source: ProjectionSource,
    currentSource: () -> ProjectionSource?,
): Boolean =
    if (currentSource() === source) {
        source.sendHardKey(CarLifeProtocol.HARD_KEY_MEDIA_START)
    } else {
        false
    }

/**
 * Observed ctrl-invite action. [pendingNowAvailable] must be read at the execution branch; a frozen
 * [hasClient]/[hasPendingEndpoint] snapshot belongs to the event record only and must never start a handoff.
 */
internal fun observedCtrlInviteAction(
    hasClient: Boolean,
    clientEnded: Boolean,
    streaming: Boolean,
    reconnectPolicyEnabled: Boolean,
    pendingNowAvailable: Boolean,
    cancelled: Boolean,
    disconnecting: Boolean,
    sessionStarting: Boolean,
): SessionAction =
    when {
        // 停止/取消优先于任何 client/ended/pending 分支；ended client 也不得提交 reconnect。
        disconnecting || cancelled -> SessionAction.CHECK_EXISTING_STOP_GUARDS
        !hasClient -> {
            when {
                pendingNowAvailable && !sessionStarting -> SessionAction.START_INVITED_WIFI_HANDOFF
                sessionStarting -> SessionAction.DEFER_INVITE_TO_CURRENT_ATTEMPT
                else -> SessionAction.IGNORE_UNOWNED_INVITE
            }
        }
        clientEnded -> SessionAction.RECONNECT_ENDED_SESSION
        streaming && reconnectPolicyEnabled -> SessionAction.DELEGATE_STREAMING_INVITE_POLICY
        streaming -> SessionAction.PRESERVE_STREAMING_SESSION
        else -> SessionAction.DEFER_INVITE_TO_CURRENT_ATTEMPT
    }

/** Immutable ctrl-invite+round snapshot; evidence and its birth round are observed atomically. */
internal data class CtrlInviteSnapshot<N : Any>(
    val evidence: CtrlInviteEvidence<N>,
    val round: Long,
)

/** Returns the round only when the buffered evidence is the same object from this snapshot. */
internal fun <N : Any> CtrlInviteSnapshot<N>?.roundFor(buffered: CtrlInviteEvidence<N>?): Long? =
    if (this != null && buffered != null && evidence === buffered) round else null

/** Empty and placeholder SSIDs never represent a credential refresh; used by remember/replay facts. */
internal fun endpointWifiRefreshApplicable(ssid: String): Boolean = ssid.isNotBlank() && ssid != SessionController.INVITED_WIFI_LABEL

/**
 * 进程级会话中枢：**日志缓冲**与**会话管线所有权**的唯一持有者。
 *
 * 背景（2026-10-11 用户实测发现三个连带问题）：投屏管线运行在 MainActivity 派生线程里，
 * 划掉界面（Activity 销毁）后进程被前台服务保活、管线继续跑；但重进应用创建的是**新
 * Activity 实例**——
 *  1. 老线程的日志写进老实例（已销毁）的 UI → 新界面"日志断联"（文件日志实际未断）
 *  2. 「断开连接」操作新实例的新对象 → 老管线无人持有，断不掉
 *  3. 重开连接会建第二套对象 → 双会话风险
 *
 * 本对象把这些状态提升为进程级单例：Activity 只是"挂屏"（订阅日志、转发按钮），
 * 销毁/重建对其无影响。会话逻辑线程通过 [appContext] 运行，不依赖任何 Activity。
 */
object SessionController {
    private val sessionSnapshotHolder = SessionSnapshotHolder()
    private val sessionSnapshotMetrics =
        SessionSnapshotMetrics(publish = { framesSent ->
            sessionSnapshotHolder.publishMetrics(framesSent, ::createSessionSnapshot)
        })

    // ---- 日志缓冲（Phase 2h 起由 session/SessionLog 持有；门面签名不变）----

    private val sessionLog =
        SessionLog(
            logcat = { clean -> android.util.Log.i("CarPlaySender", clean) },
            fileSink = { clean ->
                appContext?.let {
                    DebugFileLog
                        .append(it, clean)
                }
            },
        )

    /** 当前挂屏 Activity 的渲染回调（收到**本条新增日志行**，含时间戳前缀）；Activity onDestroy 时清空。 */
    var logListener: ((String) -> Unit)?
        get() = sessionLog.listener
        set(value) {
            sessionLog.listener = value
        }

    /** Controls UI buffering/rendering only; bounded private file diagnostics remain enabled. */
    var logEnabled: Boolean
        get() = sessionLog.enabled
        set(value) {
            sessionLog.enabled = value
        }

    @Volatile
    private var appContext: Context? = null

    /** 加入确认弹窗的应答等待上限（无人应答按中止处理）。 */
    private const val JOIN_DIALOG_TIMEOUT_S = 90L

    /**
     * 本轮接收端的蓝牙地址：自动重连熔断按它对接收端隔离。
     * 来自端点（0x5703/0x4301 所在控制链路）或 ACL 广播；未知时为 null，此时不计数也不拦。
     */
    @Volatile
    private var activePeerAddress: String? = null

    /**
     * [address] 是否属于本轮车机；任一方地址未知时按兼容处理（true）。
     * 自动收摊、迟到链路断开用它避免把另一台车机的动作算到当前会话上。
     */
    fun matchesActivePeer(address: String?): Boolean = peerUnknownOrMatches(activePeerAddress, address)

    /**
     * ACL 自动收摊专用：只有本轮地址已知且与广播地址一致才算匹配。
     *
     * 手动连接、Wi-Fi 邀请或尚未拿到 RFCOMM peer 时 [activePeerAddress] 为 null；若沿用
     * [matchesActivePeer] 的未知即匹配语义，另一台车（或 0x0408 免提）断开 ACL 就会误停会话。
     */
    fun matchesKnownActivePeer(address: String?): Boolean {
        val active = activePeerAddress ?: return false
        return !address.isNullOrBlank() && active.equals(address, ignoreCase = true)
    }

    /**
     * 空端点（车机声明会发 0x4301 但窗口内未到）的等待上限。
     * 奥迪 MMI 9310 实测 0x4301 晚到 2 分 35 秒——保活窗口必须显著长于它；
     * 超时拆链让 BT 重连循环接管（与旧「8s 拆链」的区别只在窗口长度）。
     */
    private const val PENDING_START_SESSION_WAIT_MS = 5 * 60_000L

    /** 车机经 ctrl 邀请证明「同网」但 SSID 不可读时的绑定键/日志标签（不是真实 SSID）。 */
    internal const val INVITED_WIFI_LABEL = "(车机所在 WLAN)"

    /** SETUP 被车机关通道后，按邀请自动重连的次数上限与每次等待上限。 */
    private const val MAX_INVITE_RETRIES = 2

    /** 推流期间每隔这么久记一次 Wi-Fi/温控/电量（首帧时先记一次）。 */
    private const val ENVIRONMENT_SAMPLE_MS = 60_000L
    private const val INVITE_RETRY_WAIT_MS = 60_000L

    /**
     * 等车机 ctrl 邀请的上限（事件驱动，收到即走）。
     * catplay 以邀请为连接触发点；实测邀请在 ctrl 重注册后 ~1.0-1.3s 到达。
     * 车机不发邀请时（旧机型）由「已发现 _airplay._tcp」提前放行，最坏也只等这么久。
     * 必须盖住 [CtrlInviteGate] 的整条路径：广播可见 3 s → 重公告 → 重新可见（约 1 s）→ 再宽限 3 s。
     * 原来的 4 s 在广播可见 2.6 s 时就超时（帕萨特 2026-11-01 23:02:38），邀请在开始等待 6 s 后才到。
     */
    private const val CTRL_INVITE_WAIT_MS = 9_000L

    /** ctrl 邀请用于“当前网络归属”判定的新鲜度；旧邀请不得复活上一轮。 */
    private const val CTRL_INVITE_FRESH_MS = 30_000L

    /** 端点不完整时等 mDNS 缓存命中：绑网时已开始发现，通常几百毫秒内命中。 */
    private const val ENDPOINT_RESOLVE_WAIT_MS = 3_000L

    /**
     * 明文 SETUP 被拒后「加密升级」补配对的上限（catplay handle_setup_result 路径）。
     * 只在实际被拒时才走到这里，正常车机零成本；不支持配对的接收端会在
     * pair-setup 收到 404/405/455 后立刻放弃，不会等满这个窗口。
     */
    private const val PAIRING_UPGRADE_WINDOW_MS = 30_000L

    /**
     * 明文会话初始 SETUP 的重试窗口。pre-HomeKit 车机的 AirPlay 端口常在
     * 「用户点车机上的手机图标」后才开放；端口晚开 1~2 秒不该让整轮失败。
     */
    private const val INITIAL_SETUP_WINDOW_MS = 30_000L

    /**
     * `requestNetwork(WIFI)` 等 onAvailable 的上限（秒）。
     * 用户正在系统设置里手动加入热点时，回调要等关联+DHCP 完成才来，实测可达 10s+。
     * 旧值 5s 会在成功前 116ms 误判失败并放弃整轮会话（见 bindCarWifiAndRegister）。
     */
    private const val WIFI_BIND_WAIT_S = 15L

    /**
     * `cmd wifi connect-network` 之后等系统真正关联上热点的时间窗。
     * 命令本身只把「连接」投给 WifiService 就返回（exit=0 不代表已连上），
     * 断开旧网 → 扫描 → 关联 → DHCP 实测 2~10s，5GHz 热点偏慢时更久。
     */
    private const val CAR_WIFI_JOIN_WAIT_MS = 25_000L

    /** `cmd wifi set-wifi-enabled enabled` 之后等 WLAN 真正开启的时间窗。 */
    private const val WIFI_ENABLE_WAIT_MS = 10_000L

    /**
     * 等用户确认「连接车机热点」系统弹窗的上限（应用专属网络）。
     * 系统确认框可能停留很久；用户取消连接时 [connectCancelled] 会即时退出。
     */
    // 40s 总窗 = 20s 首段 + 20s 重发段（连接器内部分段）。车机 15s 拆 BT 看门狗
    // 决定了等待必须远短于旧值 120s——旧值下首轮卡满 120s 时车机早已拆链重邀
    // 并被僵尸轮次堵门（2026-10-22 奥迪 3315 真机定谳）。
    private const val SPECIFIER_JOIN_TIMEOUT_MS = 40_000L

    /** Activity onCreate 时调用：登记 applicationContext 并创建会话对象（幂等）。 */
    fun ensure(context: Context) {
        val app = context.applicationContext
        appContext = app
        recoverDirtyExitIfNeeded(app)
        ReceiverDetectionRuntime.initialize(app)
        VehiclePresetRuntime.load(app)
        CompatibilityPrefs.loadRuntime(app)
        ReceiverDetectionRuntime.onBudgetExpired = { epoch ->
            Bg.run("detection-budget") {
                synchronized(this) {
                    // disconnect 第一步即 blockNewHandoffs()：所有权已无条件释放，无需再 release。
                    if (ReceiverDetectionRuntime.isEpoch(epoch)) disconnect(app, DiagnosticCode.DETECTION_TIMEOUT)
                }
            }
        }
        ensureSessionObjects(context.applicationContext)
        // 主线程调用 shell 的告警（历史上两次真机 ANR 都源于此；HKS 下 logcat 不可读）
        Shell.violationSink = ::appendLog
        // HID 原始日志开关（键位校准）：静态标志从偏好初始化，进程冷启动也要生效
        HidNavigation.rawLogEnabled = DisplayPrefs.hidRawLog(appContext!!)
    }

    /** 追加一行日志：logcat + 文件 + 进程级缓冲 + 挂屏渲染（增量行直送）。任意线程可调。 */
    fun appendLog(message: String) = sessionLog.append(message)

    fun logText(): String = sessionLog.snapshot()

    /**
     * 派发系统媒体键（AudioManager 全局路由给**当前活跃媒体会话**，无需权限）。
     * 桌面音乐卡的按钮与车机/方向盘媒体键（Consumer HID）共用这一路径。
     */
    fun dispatchMediaKey(keyCode: Int) {
        val ctx = appContext ?: return
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val now = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
    }

    /** 上车自动播放抑制状态；只在设置关闭时启用，见 [armAutoPlaySuppression]。 */
    private val autoPlaySuppressor = AutoPlaySuppressor()
    private var autoPlayListener: (() -> Unit)? = null
    private val autoPlayHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val autoPlayTimeout = Runnable { stopAutoPlayWatch() }

    /**
     * 「上车自动播放音乐」关闭时，在 CarWith 连接后的一小段窗口内抑制自动播放：
     *  - 前 [AutoPlaySuppressor.KEY_WINDOW_MILLIS] 内丢弃车机的播放键；
     *  - [AutoPlaySuppressor.WATCH_WINDOW_MILLIS] 内音乐自行开始时暂停一次。
     * 连接前已经在播放的音乐不处理；用户随后在车机上按播放会先解除抑制。
     */
    private fun armAutoPlaySuppression() {
        stopAutoPlayWatch()
        val context = appContext ?: return
        if (MediaPrefs.autoPlayOnConnect(context)) return
        if (MediaSessionsState.nowPlaying?.playing == true) {
            appendLog("MEDIA: 上车自动播放已关闭——连接前已在播放，保持现状")
            return
        }
        autoPlaySuppressor.arm(alreadyPlaying = false, nowMs = SystemClock.uptimeMillis())
        val listener = {
            if (MediaSessionsState.nowPlaying?.playing == true &&
                autoPlaySuppressor.shouldPauseStartedPlayback(SystemClock.uptimeMillis())
            ) {
                appendLog("MEDIA: 上车自动播放已关闭——暂停连接后自行开始的音乐")
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            }
        }
        autoPlayListener = listener
        MediaSessionsState.addListener(listener)
        autoPlayHandler.postDelayed(autoPlayTimeout, AutoPlaySuppressor.WATCH_WINDOW_MILLIS + 1_000L)
        appendLog(
            "MEDIA: 上车自动播放已关闭——${AutoPlaySuppressor.KEY_WINDOW_MILLIS / 1000}s 内忽略车机自动播放键，" +
                if (MediaSessionsState.accessGranted) {
                    "${AutoPlaySuppressor.WATCH_WINDOW_MILLIS / 1000}s 内暂停自行开始的音乐"
                } else {
                    "通知使用权未授予，无法识别自行开始的音乐"
                },
        )
    }

    /**
     * 开关打开时的主动起播。CarWith 的音乐走原生 PCM，不产生系统媒体会话/通知，普通媒体键
     * 无法恢复；这里在 CarWith **视频就绪后**用「媒体开始」硬按键起播一次。
     * 无法确认媒体卡是否可见，因此不自动注入触摸。若已经收到 MEDIA PCM（正在播放）则不动。
     * 开关关闭时仍走 [armAutoPlaySuppression]。
     */
    private fun armAutoPlayBehavior(
        source: ProjectionSource,
        scope: AttemptScope,
    ) {
        val context = appContext ?: return
        if (!MediaPrefs.autoPlayOnConnect(context)) {
            armAutoPlaySuppression()
            return
        }
        if (!audioEnabledForSession) {
            appendLog("AUTO-PLAY: 本次连接未开启车机侧声音，不主动起播")
            return
        }
        Bg.run("auto-play-start") {
            try {
                val readyDeadline = SystemClock.uptimeMillis() + AUTO_PLAY_READY_TIMEOUT_MS
                if (!scope.sleep(2_000L)) return@run
                if (projectionControls.currentSource() !== source) return@run
                // CarWith 的硬按键/触摸在 VIDEO_RUNNING 之前会被静默拒绝；冷启动可能远慢于 2s。
                if (!awaitVideoRunning(source, readyDeadline, scope)) {
                    appendLog("AUTO-PLAY: CarWith 视频未就绪（等待超时），跳过自动起播")
                    return@run
                }
                var bridge = nativeAudioBridge
                while (bridge == null && SystemClock.uptimeMillis() < readyDeadline) {
                    if (!scope.sleep(500L)) return@run
                    if (projectionControls.currentSource() !== source) return@run
                    bridge = nativeAudioBridge
                }
                if (bridge == null) {
                    // 此入口只用于 CarWith；桥未建立可能是音频协商失败，不能误播手机其他媒体。
                    appendLog("AUTO-PLAY: CarWith 音频桥未就绪，跳过自动起播")
                    return@run
                }
                if (bridge.lastMediaPcmAtMs > 0L) {
                    appendLog("AUTO-PLAY: CarWith 媒体已在播放，跳过")
                    return@run
                }
                // 1) 先发 CarWith「媒体开始」硬按键；只有 source 仍是当前轮时才生效。
                if (sendMediaStartIfCurrent(source) { projectionControls.currentSource() }) {
                    appendLog("AUTO-PLAY: 已发送 CarWith 媒体开始键，等待媒体 PCM")
                    if (awaitMediaPcm(source, bridge, 6_000L, scope)) {
                        appendLog("AUTO-PLAY: CarWith 媒体已起播（媒体开始键）")
                        return@run
                    }
                }
                appendLog("AUTO-PLAY: 未能自动起播（可在车机上手动点播放键）")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** 等待 CarWith 媒体 PCM 出现；true = 已开始播放。 */
    private fun awaitMediaPcm(
        source: ProjectionSource,
        bridge: CarLifeAudioBridge,
        timeoutMs: Long,
        scope: AttemptScope,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (projectionControls.currentSource() !== source) return false
            if (bridge.lastMediaPcmAtMs > 0L) return true
            if (!scope.sleep(200L)) return false
        }
        return bridge.lastMediaPcmAtMs > 0L && projectionControls.currentSource() === source
    }

    /** CarWith 冷启动可能慢于 2s；等视频阶段最多 25s（与连接等待上限一致）。 */
    private const val AUTO_PLAY_READY_TIMEOUT_MS = 25_000L

    /** 等待 CarWith 进入视频阶段；硬按键/触摸在此之前会被静默拒绝。 */
    private fun awaitVideoRunning(
        source: ProjectionSource,
        deadlineMs: Long,
        scope: AttemptScope,
    ): Boolean {
        var logged = false
        while (SystemClock.uptimeMillis() < deadlineMs) {
            if (projectionControls.currentSource() !== source) return false
            if (source.isVideoRunning) return true
            if (!logged) {
                appendLog("AUTO-PLAY: 等待 CarWith 视频就绪（最多 25s）")
                logged = true
            }
            if (!scope.sleep(200L)) return false
        }
        return source.isVideoRunning && projectionControls.currentSource() === source
    }

    private fun stopAutoPlayWatch() {
        autoPlayListener?.let(MediaSessionsState::removeListener)
        autoPlayListener = null
        autoPlaySuppressor.disarm()
        autoPlayHandler.removeCallbacks(autoPlayTimeout)
    }

    /**
     * 车机/方向盘媒体键的统一出口（AirPlay `hidSendReport` 与 iAP2 0x6802 共用）。
     *
     * 上一首/下一首在 CarWith 出画时作为 CarLife 硬按键交给 CarWith，由它决定控制哪个
     * 播放器（与原厂 CarLife 车机一致）；CarWith 未在出画或其余按键（播放/暂停/停止/快进）
     * 优先直控当前 MediaSession，兼容只声明 ACTION_PLAY/PLAY_PAUSE 或 actions=0 的播放器；
     * 无法确定目标会话时再交给 AudioManager。两条路都必须保持锁屏时可用。
     *
     * @param source 日志用来源（通路 + 按键名）
     */
    private fun routeCarMediaKey(
        keyCode: Int,
        source: String,
    ) {
        val isPlayKey = keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        if (isPlayKey && autoPlaySuppressor.shouldDropPlayKey(SystemClock.uptimeMillis())) {
            appendLog("EVENT: 车机媒体键（$source）→ 已忽略（设置「上车自动播放音乐」已关闭）")
            return
        }
        // 用户/车机主动按播放：解除观察窗口，别把它当成“自行开始”再暂停。
        if (isPlayKey) autoPlaySuppressor.disarm()
        val trackKey = keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT
        val owner = currentClient
        if (trackKey &&
            owner != null &&
            sessionVideoSource == VideoSource.CAR_WITH &&
            owner.modes.phoneOwnsAudio &&
            owner.stagedReceiverCompatibility().syncCarWithPlayback
        ) {
            val generation = owner.connectionGeneration
            autoPlayHandler.post {
                if (currentClient !== owner || !owner.isConnectionCurrent(generation) || !owner.modes.phoneOwnsAudio) return@post
                val context = appContext
                val player = MediaSessionsState.nowPlaying
                val lastPcm = nativeAudioBridge?.lastMediaPcmAtMs ?: 0L
                val playingNow =
                    MediaSessionsState.accessGranted &&
                        player?.playing == true &&
                        lastPcm > 0L &&
                        SystemClock.uptimeMillis() - lastPcm in 0L..1_500L
                if (context != null &&
                    playingNow &&
                    MediaSessionsState.controlCurrentPlayer(context, keyCode)
                ) {
                    appendLog("PLAYBACK: 切歌指令已交当前播放器 keyCode=$keyCode")
                } else {
                    appendLog("PLAYBACK: 当前播放器不可直接控制，转交 CarWith keyCode=$keyCode")
                    sendCarMediaKey(keyCode, source)
                }
            }
            return
        }
        sendCarMediaKey(keyCode, source)
    }

    private fun sendCarMediaKey(
        keyCode: Int,
        source: String,
    ) {
        val isPlayKey = keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        val hardKey = CarLifeProtocol.hardKeyFor(keyCode)
        if (hardKey != null && projectionControls.sendHardKey(hardKey)) {
            appendLog("EVENT: 车机媒体键（$source）→ CarWith 硬按键 $hardKey")
            return
        }
        val compactMediaKeys = dashboardProjection.get()?.compactMediaKeys
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
            compactMediaKeys?.cancelPendingResume()
        }
        val ctx = appContext
        if (ctx != null && MediaSessionsState.controlCurrentPlayer(ctx, keyCode)) {
            if (isPlayKey) compactMediaKeys?.cancelPendingResume()
            appendLog("EVENT: 车机媒体键（$source）→ MediaSession 直接控制 keyCode=$keyCode")
            return
        }
        if (isPlayKey && MediaSessionsState.accessGranted && compactMediaKeys?.resumeAfterUnhandledPlay() == true) {
            appendLog("EVENT: 车机媒体键（$source）→ 紧凑布局恢复上次选择的播放器")
            return
        }
        dispatchMediaKey(keyCode)
        appendLog("EVENT: 车机媒体键（$source）→ 系统媒体键 keyCode=$keyCode")
    }

    @Volatile
    private var lastCalibrationIdentity: String = ""

    fun isCalibrationConnected(): Boolean = currentClient != null

    internal fun resolveCalibrationIdentity(
        connected: Boolean,
        connectedIdentity: String?,
    ): String {
        if (!connected) return lastCalibrationIdentity
        val identity = connectedIdentity?.trim().orEmpty()
        if (identity.isNotBlank()) {
            lastCalibrationIdentity = identity
        }
        return identity
    }

    internal fun resetCalibrationIdentityForTest() {
        lastCalibrationIdentity = ""
    }

    fun currentCalibrationIdentity(): String {
        val client = currentClient
        return resolveCalibrationIdentity(connected = client != null, connectedIdentity = client?.receiverIdentity())
    }

    private fun handleHidCalibrationFrame(
        client: AirPlayClient,
        frame: RawHidFrame,
    ): HidCalibrationResult {
        val identity = resolveCalibrationIdentity(connected = true, connectedIdentity = client.receiverIdentity())
        return HidCalibrationSession.onFrame(appContext, identity, frame)
    }

    private fun triggerCarVoiceKey(source: String) {
        val sent = projectionControls.sendHardKey(CarLifeProtocol.HARD_KEY_VR_START)
        appendLog("EVENT: 方向盘语音键（$source）→ CarLife VR_START " + if (sent) "已发送" else "未发送")
    }

    private fun routeCarNavigationKey(keyCode: Int) {
        if (dashboardProjection.get()?.key(keyCode) == true) return
        val name = HidNavigation.nameOf(keyCode)
        val hardKey = CarLifeProtocol.navigationHardKeyFor(keyCode)
        if (hardKey == null) {
            appendLog("HID: 导航键 $name 无 CarWith 硬按键映射")
            return
        }
        if (projectionControls.sendHardKey(hardKey)) {
            appendLog("HID: 导航键 $name → CarWith 硬按键 $hardKey")
        } else {
            appendLog("HID: 导航键 $name → CarWith 硬按键 $hardKey 未发送")
        }
    }

    /**
     * 清空进程级日志缓冲（UI 刷新是调用方的事：显式 `renderConsole(logText())`）。
     * 历史上这里靠 `logListener?.invoke("")` 通知 UI——那是「每行全量 setText」时代的
     * 语义；改为增量 appendConsole 后空串等于追加空行，UI 原地不动（「清除按钮点了
     * 没反应」根因，2026-10-16）。不要恢复该调用：空串与真实日志行无法区分。
     */
    fun clearLog() = sessionLog.clear()

    // ---- 会话对象（进程级所有权；Activity 重建不影响）----

    private var wifiConnector: WifiCarPlayConnector? = null

    internal val carWifiState = CarWifiState()

    /**
     * 当前已绑定到哪个车机热点（bindCarWifiAndRegister 成功后写入）。
     * 端点交接时若已绑定到同一 SSID，跳过二次 bindCurrentWifi——它内部先
     * release() 解绑，会打断刚注册好的 ctrl mDNS 广播并白等系统重连。
     */
    private var boundCarSsid: String?
        get() = carWifiState.boundCarSsid
        set(value) {
            carWifiState.boundCarSsid = value
        }

    /** 本次进程内已就「是否清除系统保存热点」询问过的 SSID（避免重试时重复弹窗）。 */
    private val forgetPromptHandled: MutableSet<String>
        get() = carWifiState.forgetPromptHandled

    /** WiFi 绑定互斥：auto-join 与端点交接两条路径可能同时绑定同一热点。 */
    private val wifiHandoffGuard = HandoffWifiGuard()
    private val wifiBindLock = wifiHandoffGuard.lock

    /** 仅进程内保存的车机凭据；键为目标实例 + SSID，避免同名热点串用密码。 */
    private val wifiCredentialCache = WifiCredentialCache()
    private val wifiRecoveries = java.util.concurrent.ConcurrentHashMap<ReceiverObservation, WifiRecovery>()

    /** 当前连接是否已识别为艾瑞泽 8 指纹；只影响该车型专属提示。 */
    @Volatile
    private var currentReceiverMatchesArrizo8 = false

    private val bluetoothDiagnostics = BluetoothDiagnostics(ConnectionDiagnostics::runtimeLog)

    fun bluetoothDiagnosticSummary(): String = bluetoothDiagnostics.summary()

    /** DCL 双检锁的可发布字段（无 volatile 的双检锁是坏发布——虽然当前仅主线程调用，别留隐患）。 */
    @Volatile
    private var bluetoothServer: Iap2BluetoothServer? = null
    private var bluetoothClient: Iap2BluetoothClient? = null

    @Volatile
    private var bleCarPlayDiscovery: BleCarPlayDiscovery? = null
    private var ctrlAdvertiser: CarPlayCtrlAdvertiser? = null

    /**
     * 常驻 `_airplay._tcp` 发现器（对照 catplay 的常驻 Bonjour cache）。
     * 加入热点即开始后台发现，交接端点时地址多半已就绪，不再现查现等。
     */
    private var endpointBrowser: CarPlayServiceBrowser? = null

    /** 当前主屏发送端门面（Phase 2g-2 起由 [streamPipeline] 持有）；消费者通过 [sessionSnapshot] 只读状态。 */
    internal var videoSender: VideoSender?
        get() = streamPipeline.sender
        set(value) {
            val changed = streamPipeline.sender !== value
            streamPipeline.sender = value
            if (changed) {
                sessionSnapshotMetrics.stop()
                sessionSnapshotHolder.resetFrames(::createSessionSnapshot)
                if (value != null) {
                    sessionSnapshotMetrics.start { streamPipeline.sender?.framesSentTotal ?: 0L }
                }
            }
            publishSessionSnapshot()
        }

    // ---- 「显示」运行时生效值（会话建立时快照；英雄卡展示运行时值而非偏好值）----

    /** 本会话流分辨率缩放百分比（按车机分辨率的百分比生成；100=原尺寸）。 */
    @Volatile
    private var activeScalePercent: Int = 100
        set(value) {
            field = value
            publishSessionSnapshot()
        }

    /** 本会话目标帧率（合成节奏上限；「显示」设置运行中切换可实时生效）。 */
    @Volatile
    private var activeTargetFps: Int = 30
        set(value) {
            field = value
            publishSessionSnapshot()
        }

    @Volatile
    private var audioSender: AudioSender? = null
        set(value) {
            field = value
            publishSessionSnapshot()
        }

    private val audioChannelState = AudioChannelState()

    // 启动器与拆链归因共享同一个状态容器；真实叶子保持在编排层装配。
    private val audioChannelStarter = createAudioChannelStarter()

    private val audioTeardown =
        AudioTeardown(
            probeMillis = AUDIO_PROFILE_PROBE_MS,
            state = {
                AudioTeardownState(
                    profile = audioChannelState.profile,
                    startedAtMs = audioChannelState.startedAtMs,
                    receiverKey = audioChannelState.receiverKey,
                    externalMediaMillis = audioSender?.externalMediaMillis,
                )
            },
            clearState = { clearActiveAudioState() },
            watchdog = {
                currentClient?.let { client ->
                    Mib3LinkWatchdog(
                        armed = client.controlIapLinkArmed,
                        controlSessionDone = client.mib3ControlSessionDone,
                    )
                }
            },
            nowMs = { SystemClock.uptimeMillis() },
            context = { appContext?.applicationContext },
            allCandidateKeys = ::audioCandidateKeys,
            output =
                object : AudioTeardownOutput {
                    override fun linkTeardown(livedMillis: Long) {
                        appendLog(audioLinkTeardownNote(livedMillis))
                    }

                    override fun working(
                        profile: AudioProfile,
                        livedMillis: Long,
                    ) {
                        appendLog(
                            "AUDIO: 档位 ${profile.label} 存活 ${livedMillis / 1000}s——记为本车机可用档位",
                        )
                    }

                    override fun rejected(
                        profile: AudioProfile,
                        livedMillis: Long,
                        allDisabled: Boolean,
                    ) {
                        appendLog(
                            "AUDIO: ⚠ 档位 ${profile.label} 起流 ${audioLivedLabel(livedMillis)} 后整条会话被车机拆掉——" +
                                "判定为本车机不兼容档位（已记入名单）。" +
                                if (allDisabled) {
                                    "全部档位均不兼容：下次连接将自动只推视频（车机侧无声音）。"
                                } else {
                                    "下次点「启动连接」会自动换用下一档；也可直接选「开启声音（兼容档）」。"
                                },
                        )
                    }

                    override fun hint(allDisabled: Boolean) {
                        ui.hint {
                            if (allDisabled) {
                                t(R.string.sc_audio_all_incompatible)
                            } else {
                                t(R.string.sc_audio_profile_rejected)
                            }
                        }
                    }
                },
        )

    @Volatile
    private var currentClient: AirPlayClient? = null
        set(value) {
            field = value
            publishSessionSnapshot()
        }

    internal fun currentClientForTest(): AirPlayClient? = currentClient

    internal fun setCurrentClientForTest(client: AirPlayClient?) {
        currentClient = client
    }

    private val currentClientSlot =
        object : CurrentClientSlot {
            override var current: AirPlayClient?
                get() = currentClient
                set(value) {
                    currentClient = value
                    val ctx = appContext
                    if (value != null && ctx != null) {
                        mediaNavigationBridge.attach(ctx, value)
                    } else if (value == null) {
                        mediaNavigationBridge.detach()
                    }
                }
        }

    /** Phase 2g：正式 CarLife 源、租约、输出去向、发送端槽与主屏流重建的编排组件。 */
    private val streamPipeline = createStreamPipeline()
    private val mediaNavigationBridge =
        MediaNavigationBridge(
            log = ::appendLog,
            enableCarLifeHud = BuildConfig.CARWITH_ROUTE_GUIDANCE,
        )

    /** 投影源控制面：每次调用都取当前正式 source，停止/重连后旧源不会被命中。 */
    private val projectionControls = ProjectionControlSurface { streamPipeline.currentFormalSource() }

    private val currentCarLifeSession: CarLifeSession?
        get() = streamPipeline.currentFormalSession()

    @Volatile
    private var sessionVideoSource = VideoSource.CAR_WITH

    private fun carWithRouteGuidanceEnabled(): Boolean =
        BuildConfig.CARWITH_ROUTE_GUIDANCE &&
            usbMediaEndpoint == null &&
            sessionVideoSource == VideoSource.CAR_WITH

    private val dashboardProjection = AtomicReference<DashboardProjection?>()

    internal fun dashboardFor(displayId: Int): DashboardProjection? = dashboardProjection.get()?.takeIf { it.ownsDisplay(displayId) }

    internal fun dashboardDisplayIds(): Set<Int> = dashboardProjection.get()?.displayIds().orEmpty()

    @Synchronized
    internal fun returnDashboardToCar(source: DashboardProjection): Boolean {
        val client = currentClient ?: return false
        if (dashboardProjection.get() !== source || connectCancelled || !client.sessionActive) return false
        val note = client.modes.onUserReturnedToCar()
        enqueueModesAssert(client, "自绘 UI 返回车机（→ $note）", requestKeyFrame = false)
        return true
    }

    @Synchronized
    internal fun selectVideoSource(
        context: Context,
        source: VideoSource,
    ): Boolean {
        if (isSessionRunning() || sessionStarting.get() || isDisconnecting()) return false
        VideoSourcePrefs.set(context, source)
        return true
    }

    private fun createStreamPipeline(): StreamPipeline =
        StreamPipeline(
            object : CarLifeStreamPorts {
                override fun log(line: String) = appendLog(line)

                override fun timelineSourceFrame(attempt: String) = ConnectionDiagnostics.timeline.sourceFrame(attempt)

                override fun timelineNote(
                    attempt: String,
                    note: String,
                ) = ConnectionDiagnostics.timeline.note(attempt, note)

                override fun timelineMedia(
                    attempt: String,
                    video: Boolean,
                    bytes: Int,
                ) = ConnectionDiagnostics.timeline.media(attempt, video, bytes)

                override fun timelineFinish(
                    attempt: String,
                    code: DiagnosticCode,
                    failed: Boolean,
                    detail: String,
                ) = ConnectionDiagnostics.timeline.finish(attempt, code, failed, detail)

                override fun currentClient(): AirPlayClient? = this@SessionController.currentClient

                override fun enqueueModesAssert(
                    client: AirPlayClient,
                    reason: String,
                    requestKeyFrame: Boolean,
                ) = this@SessionController.enqueueModesAssert(client, reason, requestKeyFrame)

                override fun nativeBridge(): CarLifeAudioBridge? = nativeAudioBridge

                override fun <T> withControllerLock(block: () -> T): T = synchronized(this@SessionController) { block() }
            },
        )

    @Volatile
    private var disconnectCompletion: java.util.concurrent.CountDownLatch? = null
        set(value) {
            field = value
            publishSessionSnapshot()
        }

    private class MediaFailureTeardown(
        val scope: AttemptScope,
        client: AirPlayClient,
    ) {
        val completed = java.util.concurrent.CountDownLatch(1)
        val pending = PendingTeardown(completed, client)
    }

    private var mediaFailureTeardown: MediaFailureTeardown? = null

    private val disconnectTail = DisconnectTail(NamedTasks { name, task -> Bg.run(name, task) })

    private val reconnectAttribution =
        ReconnectAttribution(
            context = { appContext },
            snapshot = {
                ConnectionDiagnostics.timeline.snapshot()?.let { snapshot ->
                    ReconnectAttemptSnapshot(
                        id = snapshot.id,
                        videoFrames = snapshot.videoFrames,
                        elapsedMs = snapshot.elapsedMs,
                    )
                }
            },
            appendLog = ::appendLog,
        )

    private val teardownCoordination =
        TeardownCoordination(
            ownerMonitor = SessionController,
            state =
                object : CompletionState {
                    override var completion: java.util.concurrent.CountDownLatch?
                        get() = disconnectCompletion
                        set(value) {
                            disconnectCompletion = value
                        }

                    override val userStopGeneration: Long
                        get() = this@SessionController.userStopGeneration

                    override fun setSessionActive(active: Boolean) {
                        BtSessionGate.sessionActive = active
                    }

                    override fun allowNewHandoffs() {
                        handoffOwnership.allowNewHandoffs()
                    }

                    override fun completeSessionState() {
                        val identity = sessionIdentity()
                        commitSessionTransition(SessionEvent.TeardownCompleted(identity), identity)
                    }
                },
            tasks = NamedTasks { name, task -> Bg.run(name, task) },
        )

    private val disconnectLive: DisconnectLive =
        object : DisconnectLive {
            override fun log(message: String) = appendLog(message)

            override fun detachBt(reason: String) = detachActiveBtSessions(eaStopReason = reason)

            override fun stopBtServer() {
                bluetoothServer?.stop()
            }

            override fun stopBtClient() {
                bluetoothClient?.stop()
            }

            override fun finishBtDiagnostics() = bluetoothDiagnostics.finish()

            override fun withWifiLock(body: () -> Unit) = wifiHandoffGuard.cleanup(body)

            override fun stopCtrlAdvertiser() {
                ctrlAdvertiser?.stop()
            }

            override fun stopEndpointBrowser() {
                endpointBrowser?.stop()
            }

            override fun cleanupShellFallback() = cleanupShellFallbackNetwork()

            override fun completeOuter(completed: java.util.concurrent.CountDownLatch) {
                teardownCoordination.complete(completed) {
                    appendLog("SESSION: 旧会话 TEARDOWN 与蓝牙/WiFi 清理完成")
                }
            }
        }

    private var userStopGeneration = 0L

    /** 最近一次 ctrl 邀请与出生 round 的单一原子快照；换目标/换网后旧邀请不能继续免除确认。 */
    /** Single atomic snapshot (evidence + birth round); never read those two as separate volatiles. */
    @Volatile
    private var ctrlInviteEvidence: CtrlInviteSnapshot<Network>? = null

    private val activeReceiverObservations = ActiveReceiverObservations()

    internal fun isDisconnecting(): Boolean = disconnectCompletion != null

    internal fun sessionStateSnapshot(): SessionStateSnapshot = connectionSession.stateSnapshot()

    /** Lock-free read for UI, service and bridge consumers; the returned value is immutable. */
    internal fun sessionSnapshot(): SessionSnapshot = sessionSnapshotHolder.snapshot()

    /** Refresh the published state before a synchronous facade response; consumers still receive one immutable value. */
    internal fun refreshSessionSnapshot(): SessionSnapshot {
        publishSessionSnapshot()
        return sessionSnapshot()
    }

    /** 用户（首页按钮/启动弹窗）明确选择本次会话是否开启车机侧声音。 */
    internal fun setAudioEnabledForSession(enabled: Boolean) {
        audioSelectionForSession = if (enabled) AudioSelection.ENABLED else AudioSelection.VIDEO_ONLY
        audioEnabledForSession = enabled
    }

    /** 自动连接的新会话默认策略：只决定本会话是否出声，不把默认静音记成用户明确选择「仅视频」。 */
    internal fun applyAutomaticAudioDefault(enabled: Boolean) {
        audioSelectionForSession = if (enabled) AudioSelection.ENABLED else AudioSelection.UNSET
        audioEnabledForSession = enabled
    }

    /** 清除本次会话的音频选择，避免断开后的残留被当成下一次手动连接的选择。 */
    internal fun resetAudioSelectionForSession() {
        audioSelectionForSession = AudioSelection.UNSET
        audioEnabledForSession = false
    }

    internal fun setActiveTargetFps(fps: Int) {
        activeTargetFps = fps
    }

    private fun setSessionStarting(starting: Boolean) {
        sessionStarting.set(starting)
        publishSessionSnapshot()
    }

    private fun publishSessionSnapshot() {
        sessionSnapshotHolder.publishState(::createSessionSnapshot)
    }

    private fun createSessionSnapshot(framesSent: Long): SessionSnapshot {
        val sender = videoSender
        val videoRunning = sender?.isRunning == true
        val sessionRunning =
            videoRunning ||
                bluetoothServer?.isRunning == true ||
                bluetoothClient?.isRunning == true
        return SessionSnapshot(
            phase = connectionSession.stateSnapshot().phase,
            phaseHint = phaseHint,
            sessionRunning = sessionRunning,
            sessionStarting = sessionStarting.get(),
            disconnecting = disconnectCompletion != null,
            videoRunning = videoRunning,
            framesSent = framesSent,
            audioActive = audioEnabledForSession && audioSender?.isRunning == true,
            audioEnabled = audioEnabledForSession,
            audioSelection = audioSelectionForSession,
            scalePercent = activeScalePercent,
            targetFps = activeTargetFps,
            lastCarWifiSsid = lastCarWifiSsid,
            usbMediaBenchConnected = usbMediaEndpoint != null,
            bluetoothHandoffStarted = currentClient?.setupHandoffStarted == true,
        )
    }

    private val activeSessionMarkerLock = Any()
    private val activeSessionMarkerRef =
        java.util.concurrent.atomic
            .AtomicReference<ActiveSessionMarkerStore?>(null)
    private val dirtySessionRecoveryRef =
        java.util.concurrent.atomic
            .AtomicReference<DirtySessionRecovery?>(null)

    private enum class MarkerState { ACTIVE, CLEARING, CLEARED, FAILED }

    private class MarkerControl(
        val identity: Any,
        val store: ActiveSessionMarkerStore,
    ) {
        val state = AtomicReference(MarkerState.ACTIVE)
    }

    private var lastRegistrationOrder = 0L

    @Volatile
    private var markerControl: MarkerControl? = null

    private fun markerStore(context: Context? = appContext): ActiveSessionMarkerStore? {
        activeSessionMarkerRef.get()?.let { return it }
        val app = context?.applicationContext ?: context ?: return null
        val store = ActiveSessionMarkerStore.forContext(app)
        if (app === appContext) {
            synchronized(activeSessionMarkerLock) {
                return activeSessionMarkerRef.get() ?: store.also { activeSessionMarkerRef.set(it) }
            }
        }
        return store
    }

    private fun dirtyRecovery(context: Context): DirtySessionRecovery {
        dirtySessionRecoveryRef.get()?.let { return it }
        val app = context.applicationContext ?: context
        val store = markerStore(app)!!
        return synchronized(activeSessionMarkerLock) {
            dirtySessionRecoveryRef.get()
                ?: DirtySessionRecovery
                    .create(
                        context = app,
                        markerStore = store,
                        isSessionBusy = { isSessionRunning() || sessionStarting.get() || currentClient != null },
                        log = ::appendLog,
                    ).also { dirtySessionRecoveryRef.set(it) }
        }
    }

    /** 进程启动时一次性检查上次是否异常退出；若存在脏标记则记录脱敏日志并在后台尽力 TEARDOWN。 */
    fun recoverDirtyExitIfNeeded(context: Context) {
        val app = context.applicationContext ?: context
        if (appContext == null) appContext = app
        val recovery = dirtyRecovery(app)
        Bg.run("dirty-session-recovery-inspect") { recovery.inspectAndRecoverOnce() }
    }

    private fun markActiveAirPlaySession(
        context: Context,
        peerAddress: String?,
        record: AirPlayClient.RecordedSession,
    ) {
        val info = record.info
        val store = markerStore(context) ?: return
        val marker = MarkerControl(record.control, store)
        val written: Boolean
        synchronized(activeSessionMarkerLock) {
            if (record.order <= lastRegistrationOrder) return
            lastRegistrationOrder = record.order
            dirtyRecovery(context).discardPending()
            if (record.confirmed) return
            written =
                writeSessionMarker {
                    store.markActive(
                        peerBtAddress = peerAddress,
                        receiverHost = info.host,
                        receiverPort = info.port,
                        pairingId = info.pairingId,
                        receiverPairingId = info.receiverPairingId,
                        receiverPublicKeyBase64 =
                            info.receiverPublicKey?.let {
                                java.util.Base64
                                    .getEncoder()
                                    .encodeToString(it)
                            },
                        controlEncrypted = info.controlEncrypted,
                        hkpHeader = info.hkpHeader,
                        sessionUri = info.sessionUri,
                    )
                }
            if (!written) marker.state.set(MarkerState.FAILED)
            markerControl = marker
        }
        if (!written) appendLog("SESSION: 活跃会话标记写入失败")
        if (record.confirmed) clearActiveSessionMarker(record.control)
    }

    private fun clearActiveSessionMarker(identity: Any) {
        val marker = markerControl ?: return
        if (marker.identity !== identity || !marker.state.compareAndSet(MarkerState.ACTIVE, MarkerState.CLEARING)) return
        val cleared =
            synchronized(activeSessionMarkerLock) {
                if (markerControl !== marker) return
                writeSessionMarker { marker.store.clear() }
            }
        marker.state.set(if (cleared) MarkerState.CLEARED else MarkerState.FAILED)
        if (!cleared) appendLog("SESSION: 已确认会话退出，清除活跃会话标记失败")
    }

    private inline fun writeSessionMarker(write: () -> Unit): Boolean {
        var interrupted = false
        try {
            repeat(2) {
                try {
                    write()
                    return true
                } catch (error: Exception) {
                    if (error is InterruptedException) interrupted = true
                }
            }
            return false
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private val gracefulTeardownCoordinator =
        GracefulTeardownCoordinator(
            isDisconnecting = ::isDisconnecting,
            currentTarget = {
                currentClient?.let { client ->
                    val epoch = client.connectionGeneration
                    object : GracefulTeardownTarget {
                        override val identity = client.controlIdentity
                        private val revoke = client.captureTeardownAbort(epoch)

                        override val isSessionActive: Boolean
                            get() = client.connectionGeneration == epoch && client.sessionActive

                        override fun quiesceOutput() {
                            val sender = videoSender
                            if (connectionSession.isCurrentClient(client) && client.connectionGeneration == epoch) {
                                sender?.quiesceForOrderlyStop()
                            }
                        }

                        override fun stopOrderly(
                            stepPauseMs: Long,
                            requestTimeoutMs: Int,
                        ): Boolean = client.stopLikeIphone(stepPauseMs, requestTimeoutMs, epoch, ::clearMarker)

                        override fun clearMarker() {
                            clearActiveSessionMarker(identity)
                        }

                        override fun closeQuietly() {
                            client.closeIfCurrent(epoch)
                        }

                        override fun abort() = revoke()
                    }
                }
            },
            onBeforeStop = {
                connectCancelled = true
                sessionCancelSignal.cancel()
            },
        )

    /** 当前是否仍有活跃且控制通道未关闭的 AirPlay 会话（无锁读取，供崩溃/销毁钩子快速判定）。 */
    fun hasActiveAirPlaySession(): Boolean = currentClient?.sessionActive == true

    /**
     * 有界同步优雅断开（默认 750ms 上限，覆盖三个 150ms 网络步骤和两个 80ms 间隔；幂等且不获取控制器锁）：
     * 供 ShutdownHook 与 `CarPlayService.onDestroy` 调用。
     */
    fun boundedGracefulTeardown(timeoutMs: Long = GracefulTeardownCoordinator.DEFAULT_TIMEOUT_MS): Boolean =
        gracefulTeardownCoordinator.teardown(timeoutMs)

    /** 供 `CarPlayService.ACTION_GRACEFUL_STOP` 等待在途断开完成（有界阻塞，避免阻塞过久）。 */
    internal fun awaitDisconnect(timeoutMs: Long): Boolean {
        val pending = disconnectCompletion ?: return true
        return try {
            pending.await(timeoutMs.coerceAtLeast(1L), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    internal fun isFormalCarLifeActive(): Boolean = streamPipeline.isFormalActive()

    val runningDiagnosticCarLifeSession: CarLifeSession?
        get() = streamPipeline.runningDiagnosticSession()

    internal fun claimCarLifeSession(
        owner: CarLifeSessionRegistry.Owner,
        session: CarLifeSession,
    ): Boolean = streamPipeline.claim(owner, session)

    internal fun releaseCarLifeSession(session: CarLifeSession): Boolean = streamPipeline.release(session)

    /** 当前会话的共享密钥与接收端地址：投影授权晚于连接时，动态补启音频用。 */
    @Volatile
    private var currentSharedSecret: ByteArray? = null

    @Volatile
    private var currentAudioHost: String? = null

    /** 本次会话是否在车机侧播放声音（由「启动连接」弹窗或首页已开启选择）。 */
    @Volatile
    private var audioEnabledForSession: Boolean = false
        set(value) {
            field = value
            publishSessionSnapshot()
        }

    /** 与 [audioEnabledForSession] 并用：区分未选择和明确仅视频，并随会话结束清除。 */
    @Volatile
    private var audioSelectionForSession: AudioSelection = AudioSelection.UNSET

    /** 接收端最近一次明确提供的日夜模式；新连接清空，避免把上一台车机的状态带到下一台。 */
    @Volatile
    private var receiverNightMode: Boolean? = null
    private val receiverNightModeLock = Any()

    /**
     * 「开启声音（兼容档）」：候选里把非 media 档（compatibility 等）排前面。
     * 2026-10-19 Honda HFT 实测——media 档只声明 44.1k，该车机音频通路只吃得下 48k，
     * 走默认档会「上线几秒后整车机拆链」。
     */
    @Volatile
    private var audioPreferCompat: Boolean = false

    /** 兼容档已停用；保留显式入口供启动连接路径清零。 */
    internal fun setAudioPreferCompat(enabled: Boolean) {
        audioPreferCompat = enabled
    }

    /** Active bridge from CarWith's native media/TTS channels into CarPlay. */
    @Volatile
    private var nativeAudioBridge: CarLifeAudioBridge? = null

    /**
     * 音频「存活窗口」（ms）：超过它才认为该档位可用。
     * 依据 2026-10-19 实测：拆链发生在音频起流后 6.5s；取 20s 留足车机音频通路初始化
     * 与首个欠载周期的余量。
     */
    private const val AUDIO_PROFILE_PROBE_MS = 20_000L

    /** 会话建立互斥（端点交接 → 配对 → 推流全程只允许一条）。 */
    internal val sessionStarting = AtomicBoolean(false)

    /** 只允许交付了当前端点的 RFCOMM 链路取消这次交接。 */
    private val handoffOwnership = SessionHandoffOwnership(sessionStarting)

    /** 维护当前活跃轮次与 client -> scope 绑定（Phase 3a 并行双判前置缝，零行为变化）。 */
    private val attemptRegistry = AttemptRegistry()

    /** Phase 4a-1a：两个非终态 BT 拆链请求；终态 DisconnectLive 仍直接走原 helper。 */
    private val bluetoothDetachRequests =
        object : BluetoothDetachRequests {
            override fun retireBluetoothForPairingRetry() = this@SessionController.detachActiveBtSessions(eaStopReason = null)

            override fun dropBluetoothAfterEndpointTimeout() = this@SessionController.detachActiveBtSessions(eaStopReason = "空端点等待超时")
        }

    /** Phase 4a-1b：代理现有 scope、交接、client 槽与具名 BT 请求，不新增生命周期状态。 */
    private val connectionSession = ConnectionSession(attemptRegistry, handoffOwnership, currentClientSlot, bluetoothDetachRequests)

    @Volatile
    private var manualWifiRound: Long? = null

    /** Phase 4a-2b：单轮事件通道装配、屏幕发送计划工厂与媒体启动编排器。 */
    private val attemptEventWiring = AttemptEventWiring()
    private val attemptScreenPlanFactory = AttemptScreenPlanFactory(environmentSampleMs = ENVIRONMENT_SAMPLE_MS)
    private val attemptMediaStartup = AttemptMediaStartup()

    private fun sessionIdentity(
        scope: AttemptScope? = attemptRegistry.activeScope(),
        observation: Any? = scope?.observation ?: pendingStartSessionEndpoint.get()?.endpoint?.observation,
        client: AirPlayClient? = currentClient,
    ): SessionIdentity =
        SessionIdentity(
            scope = scope,
            observation = observation,
            client = client,
            generation = client?.connectionGeneration,
        )

    private fun commitSessionTransition(
        event: SessionEvent,
        currentIdentity: SessionIdentity = sessionIdentity(),
    ): SessionStateCommit {
        // Re-read identity sources at the decision point. The holder never replaces scope, registry, generation or lease checks.
        val liveIdentity = sessionIdentity(observation = currentIdentity.observation)
        return connectionSession.commitTransition(event, liveIdentity).also { publishSessionSnapshot() }
    }

    /** 会话级（跨轮次）取消信号：只由终态 disconnect 置位，新一轮 startConnection 换发新代次。 */
    private val sessionCancelSignal = SessionCancelSignal()
    private val discoveryWifiRetry = DiscoveryWifiRetry()

    /** 仅用户点「连接」时置位；自动连接和内部重试不会新建该意图。 */
    private val explicitStartScreenClaim = ExplicitStartScreenClaim()
    private val explicitStartScreenClaimRetries = ExplicitStartClaimRetryTracker()
    private val pendingAutomaticClaimLease = AtomicReference<ExplicitStartScreenClaim.Lease?>(null)
    private val automaticClaimLeaseLock = Any()

    /**
     * 自动接续在重试结束前先预留一次候选，避免「读 tracker → 最后重试撤销 claim → 自动启动」
     * 的间隙清掉显式启动意图。候选发布与 [ExplicitStartScreenClaim.beginAutomatic] 共用
     * [automaticClaimLeaseLock]，避免端点在两者之间取走后又撤销候选。第一个端点会原子取走
     * 该候选，后续晚到端点再创建自己的尝试。
     */
    private fun prepareAutomaticClaimLease(
        generation: Long?,
        ordinaryContinuation: Boolean,
    ): ExplicitStartScreenClaim.Lease? =
        synchronized(automaticClaimLeaseLock) {
            val existing = pendingAutomaticClaimLease.get()
            val continuation =
                explicitStartScreenClaimRetries.leaseForAutomaticContinuation(
                    generation,
                    explicitStartScreenClaim,
                    existingLease = existing,
                    ordinaryContinuation = ordinaryContinuation,
                )
            val automaticLease =
                when {
                    continuation === existing -> continuation
                    continuation == null -> {
                        if (existing != null && pendingAutomaticClaimLease.compareAndSet(existing, null)) {
                            explicitStartScreenClaim.cancel(existing)
                        }
                        null
                    }
                    pendingAutomaticClaimLease.compareAndSet(existing, continuation) -> continuation
                    else -> {
                        explicitStartScreenClaim.cancel(continuation)
                        existing?.takeIf { it.isRetained() }
                    }
                }
            explicitStartScreenClaim.beginAutomatic(
                ordinaryContinuation || automaticLease?.isRetained() == true,
            )
            automaticLease
        }

    private fun claimLeaseForEndpoint(observation: ReceiverObservation?): ExplicitStartScreenClaim.Lease? =
        synchronized(automaticClaimLeaseLock) {
            // epoch 推进与候选发布不在本锁内，但候选只能被当前 observation 取走：
            // 旧链路在 epoch 已推进后不会拿走新一轮刚发布、却尚未来得及验证的候选。
            if (observation == null || !ReceiverDetectionRuntime.isCurrent(observation)) return@synchronized null
            val automatic = pendingAutomaticClaimLease.getAndSet(null)
            if (automatic?.isRetained() == true) return@synchronized automatic
            explicitStartScreenClaim.lease()
        }

    /**
     * 暂存端点必须连同创建它的显式启动租约、会话 round 与已发生的凭据刷新事实一起回放。
     * round/refresh 是事件出生点事实：回放时不得读取当时的当前轮或重新猜测。
     */
    private data class PendingCarPlayEndpoint(
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
        val claimLease: ExplicitStartScreenClaim.Lease?,
        val round: Long,
        val credentialsRefreshed: Boolean = false,
    )

    /** 同槽回调可能乱序；claim 的 generation/attempt 比到达顺序更能代表端点新旧。 */
    private fun mergePendingEndpoints(
        previous: PendingCarPlayEndpoint,
        latest: PendingCarPlayEndpoint,
    ): PendingCarPlayEndpoint {
        val previousLease = previous.claimLease
        val latestLease = latest.claimLease
        val previousRetained = previousLease?.takeIf { it.isRetained() }
        val latestRetained = latestLease?.takeIf { it.isRetained() }
        val previousWins =
            previousRetained != null &&
                (
                    latestRetained == null ||
                        previousRetained.generation > latestRetained.generation ||
                        (
                            previousRetained.generation == latestRetained.generation &&
                                previousRetained.attempt > latestRetained.attempt
                        )
                )
        if (previousWins) {
            if (previousLease !== latestLease) explicitStartScreenClaim.cancel(latestLease)
            return previous.copy(
                endpoint = preferEndpoint(previous.endpoint, latest.endpoint),
                credentialsRefreshed = previous.credentialsRefreshed || latest.credentialsRefreshed,
            )
        }
        val retainedLease = latestRetained ?: previousRetained
        if (previousLease !== retainedLease) explicitStartScreenClaim.cancel(previousLease)
        return PendingCarPlayEndpoint(
            endpoint = preferEndpoint(latest.endpoint, previous.endpoint),
            claimLease = retainedLease,
            round = latest.round,
            credentialsRefreshed = previous.credentialsRefreshed || latest.credentialsRefreshed,
        )
    }

    /** 连接阶段收到 ctrl 邀请时，至多启动一次“绑定当前网络”的交接。 */
    private val inviteHandoffInProgress = AtomicBoolean(false)

    /**
     * 交接流程已在跑、但 AirPlayClient 尚未创建时收到的晚到端点（0x4301）。
     * 配对线程起步时只取用**同一 RFCOMM observation** 的端点——A 的交接期间先到的
     * B 端点必须单独暂存，不能混进 A 的客户端，也不能在 A 释放后无人消费。
     */
    private val pendingEndpointUpdate =
        PendingHandoffUpdate<PendingCarPlayEndpoint>({ sessionStarting.get() }) { it.endpoint.observation }

    /**
     * 已交付但还没有网络信息的本轮端点；ctrl 邀请可据此立即触发交接。
     * 对象身份同时是等待任务的令牌：被替换或清空即表示该等待已失效。
     */
    private val pendingStartSessionEndpoint = AtomicReference<PendingCarPlayEndpoint?>(null)

    /** USB NCM media session owned by the experimental wired entry. */
    @Volatile
    private var usbMediaEndpoint: UsbMediaEndpoint? = null

    @Volatile
    private var usbMediaCleanup: (() -> Unit)? = null

    @Volatile
    private var usbMediaStartedCallback: (() -> Unit)? = null

    internal fun isUsbMediaBenchConnected(): Boolean = usbMediaEndpoint != null

    internal fun hasUsbMediaCleanup(): Boolean = usbMediaCleanup != null

    private val wifiChoiceVisibility = WifiChoiceVisibility()

    fun onMainUiVisibilityChanged(resumed: Boolean) {
        wifiChoiceVisibility.visibilityChanged(resumed, SystemClock.uptimeMillis())
    }

    fun onMainUiStopped() {
        wifiChoiceVisibility.stopped()
    }

    /** 用户取消连接：配对线程在关键检查点看到后中止（mDNS/配对等待无法中途打断，粒度秒级）。 */
    @Volatile
    private var connectCancelled: Boolean = false

    internal fun connectCancelledForTest(): Boolean = connectCancelled

    internal fun setConnectCancelledForTest(cancelled: Boolean) {
        connectCancelled = cancelled
    }

    /**
     * 当前连接阶段的一句话提示（英雄卡副标题用，详细过程看日志）。
     * 由各阶段显式设置；null 时 UI 显示默认文案。
     */
    @Volatile
    private var phaseHint: String? = null
        set(value) {
            field = value
            publishSessionSnapshot()
        }

    /** 取消「连接中」：停链路 + 置取消标志，卡在错误网络/等待回连时用户可主动脱身。 */
    @Synchronized
    fun cancelConnecting(context: Context) {
        appendLog("SESSION: 用户取消连接——正在停止蓝牙/WiFi 链路")
        // 用户已明确中止：上一轮弹窗的答案不能留给下一次连接复用。
        wifiPromptBroker.clear()
        // disconnect 第一步 blockNewHandoffs() 即强制释放互斥：配对流程线程可能阻塞在
        // 不可中断的连接/mDNS 等待上（如手机不在热点网段时连热点 IP），finally 遥遥无期——
        // 用户显式取消即解锁，否则英雄卡永久「正在连接」（旧流程产出已被 retireSession 清理，无冲突）
        disconnect(context)
        ui.phase(t(R.string.sc_cancelled))
    }

    @Synchronized
    fun retryReceiverDetection(context: Context): Boolean {
        val target = TargetDevicePrefs.get(context) ?: return false
        if (ReceiverDetectionRuntime.binding(target.address) != ReceiverDetectionRuntime.detection.snapshot()?.binding) return false
        if (videoSender?.isRunning == true || sessionStarting.get() || !ReceiverDetectionRuntime.retryBluetooth()) return false
        disconnect(context, DiagnosticCode.SUPERSEDED, preserveDetection = true)
        startConnection(context)
        return true
    }

    /** 完整凭据交付后，Wi-Fi 交接可独立完成；仍依赖蓝牙的交接应释放给下一条链路。 */
    fun onSenderLinkClosed(
        observation: ReceiverObservation? = null,
        peerAddress: String? = null,
    ) {
        val linkIdentity = sessionIdentity(observation = observation)
        val lossAction = bluetoothDisconnectAction()
        if (lossAction == ReceiverCompatibility.BluetoothLossAction.KEEP_NETWORK_SESSION) {
            commitSessionTransition(
                SessionEvent.SenderLinkClosed(
                    identity = linkIdentity,
                    keepNetworkByPolicy = true,
                    wifiHandoffDetached = false,
                    ownedHandoff = false,
                    // 与后面的收尾判定一致：取消标志也属于 teardown，不能只看 disconnectCompletion。
                    teardownPending = connectCancelled || isDisconnecting(),
                ),
                linkIdentity,
            )
            // 保留会话期间不能释放交接所有权。车机可能在 SETUP 后立即回连并重发
            // 0x4301，而 sessionStarting 仍被本轮占用；释放后会放行这个端点，
            // 进而 retireSession 掉仍在等待 RECORD 的 AirPlay TCP。
            return
        }
        // BT 客户端与服务端可能同时各有一条链路：迟到的非本轮链路断开不能释放本轮互斥，
        // 也不能把失败记到当前车机头上。
        val attemptPeer = activePeerAddress
        if (!peerUnknownOrMatches(peerAddress, attemptPeer)) {
            appendLog(">>> 非本轮控制链路（$peerAddress）断开——忽略（本轮 ${attemptPeer ?: "未知"}）")
            return
        }
        val wifiHandoffDetached = handoffOwnership.keepWifiAfterLinkLoss(observation)
        if (wifiHandoffDetached) {
            commitSessionTransition(
                SessionEvent.SenderLinkClosed(
                    identity = linkIdentity,
                    keepNetworkByPolicy = false,
                    wifiHandoffDetached = true,
                    ownedHandoff = false,
                    teardownPending = connectCancelled || isDisconnecting(),
                ),
                linkIdentity,
            )
            appendLog("WIFI: 蓝牙控制链路已断开——继续本轮 Wi-Fi 交接")
            return
        }
        val closedHint = t(R.string.sc_bt_link_closed_while_joining)
        var clientToClose: AirPlayClient? = null
        var leaseToDefer: ExplicitStartScreenClaim.Lease? = null
        // 已关闭的 RFCOMM 链路不会再有 0x4301：删除它的暂存条目；
        // 其他仍 active 的 observation 必须保留（A 断开不代表 B 的端点失效）。
        if (observation != null) {
            pendingEndpointUpdate
                .retainIf { it.endpoint.observation != observation }
                .forEach { explicitStartScreenClaim.cancel(it.claimLease) }
        }
        // 用户断开 / 正在清理时的链路关闭不是车机故障，不计入熔断
        val teardownInProgress = connectCancelled || disconnectCompletion != null
        // 空端点候选会先写入 pendingStartSessionEndpoint 再释放 handoff ownership；
        // 必须在清理前记住它，否则这条链路的真实失败会被熔断过滤掉。
        val pendingStart = pendingStartSessionEndpoint.get()
        val ownsPendingStartSession = pendingStart?.endpoint?.observation == observation
        // cancelIfOwnedBy 在“已被取消”时也会释放所有权但返回 false；先记住是否 owner，
        // 以免漏掉对仍 active 的其他 observation 的唤醒。
        val ownedHandoff = handoffOwnership.owns(observation)
        val ownedHandoffEnded =
            handoffOwnership.cancelIfOwnedBy(observation, isAlreadyCancelled = { connectCancelled }) { endedOwnerContext ->
                // 所有权状态、取消标志与待处理状态必须在同一锁内转换，
                // 否则新 begin 的 onAcquired 清掉 connectCancelled 后会被这里重新置位。
                connectCancelled = true
                attemptRegistry.cancelIfObservation(observation, DiagnosticCode.BT_LINK_CLOSED)
                ConnectionDiagnostics.issueCurrent(DiagnosticCode.BT_LINK_CLOSED)
                pendingStartSessionEndpoint.set(null)
                ui.phase(closedHint)
                clientToClose =
                    currentClient?.takeIf { it.pairingInProgress }?.also { client ->
                        client.cancelled = true
                    }
                // AirPlay client 尚未创建时，ownership 中的精确 lease 仍是这条 owner 链路的身份。
                leaseToDefer =
                    clientToClose?.explicitStartScreenClaimLease
                        ?: endedOwnerContext
            }
        commitSessionTransition(
            SessionEvent.SenderLinkClosed(
                identity = linkIdentity,
                keepNetworkByPolicy = false,
                wifiHandoffDetached = false,
                ownedHandoff = ownedHandoffEnded,
                teardownPending = teardownInProgress,
            ),
            linkIdentity,
        )
        if (ownedHandoffEnded) {
            appendLog(">>> 本轮蓝牙链路断开——释放「会话处理中」，等待车机重连端点接手")
            if (!teardownInProgress) {
                explicitStartScreenClaim.deferBluetoothRetry(leaseToDefer)
            }
            clientToClose?.let { client ->
                Bg.run("bt-link-closed-pairing") { runCatching { client.close() } }
            }
        } else {
            // 空端点不占交接所有权：它所属的链路断开后，晚到 0x4301 已不可能经它到达，
            // 也不能再让 ctrl 邀请以这条死链路的身份发起交接（否则新链路的真实端点会被拒）。
            if (clearPendingStartSessionOf(observation)) {
                appendLog(">>> 空端点所属蓝牙链路已断开——放弃该等待端点，等待车机重连")
            } else if (!connectCancelled && observation != null) {
                appendLog(">>> 非当前交接链路的关闭通知——保留当前入网/配对")
            }
        }
        // 单条 RFCOMM 链路失效不是用户断开：A 已取消，但 B 仍 active，应让它接手；
        // cancelIfOwnedBy 置位的 connectCancelled 会由下一轮 begin 清除。
        // 曾经是 owner（即使取消回调因“已取消”未执行）也要释放后唤醒其他 active 链路。
        if ((ownedHandoffEnded || ownedHandoff) && !isDisconnecting()) {
            wakePendingHandoffs(observation, allowAfterCancel = true)
        }
        if (teardownInProgress) return
        // 自动重连熔断按接收端地址累计；同一 peer 可能同时有客户端/服务端两条 RFCOMM
        // 链路。只有当前交接 owner（或已交付当前会话的链路）的关闭才是失败——
        // 另一条链路关闭不能把健康交接记成 BT_LINK_CLOSED，否则连续三次就误熔断。
        val ownsCurrentSession = currentClient?.currentEndpoint?.observation == observation
        if (!countsLinkCloseForAutoReconnect(ownedHandoffEnded, ownedHandoff, ownsCurrentSession, ownsPendingStartSession)) {
            appendLog(">>> 非当前交接链路的关闭通知——不计入自动重连熔断")
            return
        }
        val active =
            ConnectionDiagnostics.timeline
                .snapshot()
                ?.takeIf { it.status == "waiting" || it.status == "streaming" }
                ?: return
        if (recordAutoReconnectOutcome(active.id, DiagnosticCode.BT_LINK_CLOSED, peerAddress ?: attemptPeer)) {
            appContext?.let { disconnect(it, DiagnosticCode.BT_LINK_CLOSED) }
        }
    }

    /** 只清除属于 [observation] 这条链路的空端点；别的链路的等待态保持不动。 */
    private fun clearPendingStartSessionOf(observation: ReceiverObservation?): Boolean {
        if (observation == null) return false
        val pending = pendingStartSessionEndpoint.get() ?: return false
        if (pending.endpoint.observation != observation) return false
        return pendingStartSessionEndpoint.compareAndSet(pending, null)
    }

    /**
     * 本进程已知的车机热点 SSID：优先取已绑定的那个，其次取最近一次凭据的 SSID。
     *
     * 供给 [Iap2SenderSession] 做「本轮既无 0x5703 也无 0x4301」时的兜底：只要知道
     * 车机热点是哪个，就不必拆链——按当前网络走 mDNS/网关，晚到的 0x4301 仍会热更新。
     * 2026-10-22 奥迪 3315 日志：第 2 轮起手机就已在车机热点上，却因「无凭据」每轮
     * 8 秒自杀一次，把车机侧邀请窗口反复清零（真 iPhone 实录要约 21 秒才邀请）。
     */

    private fun knownCarHotspotSsid(): String? = usableKnownCarSsid(boundCarSsid, lastCarWifiSsid)

    /**
     * 本轮车机是否发过**新鲜** ctrl 邀请。
     *
     * 邀请只在当前网络可达时出现，可证明手机与车机同网；但上一轮遗留的旧时刻不能
     * 用来复活新轮次，所以同时检查时间窗。
     */
    private fun receiverHasInvited(observation: ReceiverObservation? = activeReceiverObservations.single()): Boolean =
        verifiedInviteNetwork(observation) != null

    private fun verifiedInviteNetwork(observation: ReceiverObservation? = activeReceiverObservations.single()): Network? {
        val connector = wifiConnector ?: return null
        val selected = currentTargetBinding()
        if (selected == null &&
            (
                observation == null ||
                    !ReceiverDetectionRuntime.isCurrent(observation)
            )
        ) {
            return null
        }
        val invite = ctrlInviteEvidence?.evidence ?: return null
        val now = SystemClock.uptimeMillis()
        val currentNetwork = connector.currentWifiNetwork()
        val recovery = observation?.let(wifiRecoveries::get)
        return if (recovery != null) {
            recovery.invitedNetwork(
                invite = invite,
                nowMillis = now,
                freshnessMillis = CTRL_INVITE_FRESH_MS,
                currentTarget = selected,
                currentSsid = boundCarSsid ?: connector.currentWifiSsid(),
                currentNetwork = currentNetwork,
                networkForAddress = connector::wifiNetworkWithLocalAddress,
            )
        } else {
            invite.verifiedNetwork(
                nowMillis = now,
                freshnessMillis = CTRL_INVITE_FRESH_MS,
                currentTarget = selected ?: observation?.binding,
                currentNetwork = currentNetwork,
                currentObservation = observation,
                requireObservation = selected == null,
                networkForAddress = connector::wifiNetworkWithLocalAddress,
            )
        }
    }

    private fun hasRecentUnverifiedInvite(): Boolean {
        val at = ctrlAdvertiser?.lastInviteAtMillis ?: 0L
        return at > 0L && SystemClock.uptimeMillis() - at in 0..CTRL_INVITE_FRESH_MS
    }

    private fun onReceiverObservation(
        observation: ReceiverObservation?,
        started: Boolean,
    ) {
        if (started) {
            activeReceiverObservations.begin(observation)
            if (ReceiverDetectionRuntime.isCurrent(observation)) {
                beginPreEndpointRetryAttempt()
                if (observation != null) restoreSavedWifiForObservation(observation)
            }
        } else {
            activeReceiverObservations.end(observation)
            observation?.let(wifiRecoveries::remove)
        }
    }

    /** Only restore credentials for the selected, still-bonded target after an active Bluetooth link begins. */
    private fun restoreSavedWifiForObservation(observation: ReceiverObservation) {
        val context = appContext ?: return
        val target = TargetDevicePrefs.get(context) ?: return
        if (ReceiverDetectionRuntime.binding(target.address) != observation.binding || !isTargetBonded(context, target)) return
        val saved = SavedWifiCredentialStore.load(context, observation.binding) ?: return
        val recovery =
            WifiRecovery.begin(
                target = observation.binding,
                ssid = saved.ssid,
                pairedVehicle = true,
                bluetoothConnected = true,
                nowMillis = SystemClock.uptimeMillis(),
            ) ?: return
        val wifi = saved.copy(observation = observation)
        if (!wifiCredentialCache.remember(observation.binding, wifi)) return
        wifiRecoveries[observation] = recovery
        carWifiState.remember(wifi.ssid, wifi.passphrase)
        appendLog("WIFI: 已恢复所选车机的本地热点凭据——等待当前蓝牙链路和新鲜车机邀请核验")
        startWifiCredentialJoin(wifi, sourceLabel = "已保存车机热点", accessoryCredential = false)
    }

    private fun isTargetBonded(
        context: Context,
        target: TargetDevicePrefs.Target,
    ): Boolean {
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return false
        return runCatching {
            val manager = context.getSystemService(android.bluetooth.BluetoothManager::class.java) ?: return false
            manager.adapter?.bondedDevices?.any { TargetDevicePrefs.matches(target, it.address) } == true
        }.getOrDefault(false)
    }

    private fun currentTargetBinding(): String? =
        appContext?.let { context ->
            TargetDevicePrefs.get(context)?.address?.let(ReceiverDetectionRuntime::binding)
        }

    /**
     * 凭据缓存键：优先下发凭据/端点的那条链路所属车机实例，缺失时才退回已选目标。
     * 0x5703 与 0x4301 必须走同一规则，否则车机回连（对端 ≠ 已选目标）时写入与查询的键不一致。
     */
    private fun wifiCacheBinding(observation: ReceiverObservation?): String? = observation?.binding ?: currentTargetBinding()

    private fun rememberAccessoryWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        targetBinding: String?,
    ) {
        if (!wifiCredentialCache.remember(targetBinding, wifi)) {
            appendLog("WIFI: 完整凭据未进入缓存（目标实例或 SSID 不可用）——仅本轮内存使用")
        }
        appContext?.let { SavedWifiCredentialStore.save(it, targetBinding, wifi) }
    }

    /** 0x4301 端点（含晚到）也要在进入配对前刷新目标+SSID 缓存。返回是否真的刷新了可用凭据。 */
    private fun rememberEndpointWifi(endpoint: Iap2SenderSession.CarPlayEndpoint): Boolean {
        if (!endpointWifiRefreshApplicable(endpoint.ssid)) return false
        // SSID 与密码成对替换：仅 SSID（KNOWN_SSID）时密码为 null，必须清掉上一轮，
        // 否则手动 WLAN 兜底按钮会把上一台车的密码复制给用户。
        val wifi = endpoint.accessoryWifiOrNull()
        carWifiState.remember(endpoint.ssid, wifi?.passphrase)
        if (wifi == null) return true
        val binding = wifiCacheBinding(endpoint.observation)
        val remembered = wifiCredentialCache.rememberEndpoint(binding, endpoint)
        if (!remembered) {
            appendLog("WIFI: 0x4301 完整凭据未进入缓存（目标实例或 SSID 不可用）——仅本轮内存使用")
        } else {
            appContext?.let { SavedWifiCredentialStore.save(it, binding, wifi) }
        }
        return true
    }

    /**
     * 与 [ReceiverCompatibility] 共用同一份艾瑞泽 8 身份判定（规范化规则一致）。空端点没有 0x4301
     * 的 srcvers，此时沿用识别阶段自报的 srcvers——等待晚到 0x4301 时也要能给出该车型提示。
     */
    private fun Iap2SenderSession.CarPlayEndpoint.isArrizo8Fingerprint(): Boolean =
        ReceiverCompatibility
            .resolve(receiverSignals.copy(srcvers = sourceVersion ?: receiverSignals.srcvers))
            .arrizo8ConnectWindowHint

    /** 仅艾瑞泽 8 指纹显示 30s 车机窗口提示；其它车型只显示通用说明。 */
    fun currentReceiverUsesArrizo8Hint(): Boolean = currentReceiverMatchesArrizo8

    /**
     * 最近一次 0x5703 的热点密码（仅内存，不落盘）。
     * 「车机热点 → 去连接」按钮复制到剪贴板用（手动加入兜底场景）。
     */
    val lastWifiPsk: String? get() = carWifiState.passphrase

    /**
     * 最近一次从车机拿到的热点 SSID（0x5703 或 0x4301，两条路径都写）。
     *
     * 与 [boundCarSsid] 的区别：boundCarSsid 只在**绑定成功**后才有值，而这里在
     * 「拿到凭据」时就写——用于无新凭据时判断「这台车机应该连哪个热点」。
     * 与密码是同一份原子快照，`KNOWN_SSID`（只有名称）不会沿用上一台车的密码。
     */
    val lastCarWifiSsid: String? get() = carWifiState.ssid

    /** 挂屏 UI 钩子：SSID 变化时通知当前 Activity 回填输入框（可空）。 */
    @Volatile
    var ssidSink: ((String) -> Unit)? = null

    /** 挂屏 UI 钩子：重要连接提示（WiFi 未开启/热点加入限制等）弹给用户看。 */
    @Volatile
    var uiHintSink: ((String) -> Unit)? = null

    /** 弹窗规格（加入热点确认等两按钮询问）。 */
    data class DialogSpec(
        val title: String,
        val message: String,
        val positive: String,
        val negative: String,
        /** 本次询问的标识：取消等待时只关这一次的弹窗，不误关后续轮次的提问。 */
        val requestId: Long = 0L,
        val onUserDismiss: (() -> Unit)? = null,
    )

    /**
     * 挂屏 UI 钩子：两按钮确认弹窗。
     * onChoice：true=positive；false=negative；null=无人应答/被关闭（调用方兜底）。
     */
    @Volatile
    var dialogSink: ((DialogSpec, onChoice: (Boolean?) -> Unit) -> Unit)? = null

    /**
     * 同一轮连接内相同问题（且同一张网络）的弹窗单飞：0x5703 与 0x4301 两条后台链路
     * 可能同时走到「使用当前 Wi-Fi？」，只显示一次并复用答案。随新一轮连接清空。
     */
    private val wifiPromptBroker =
        WifiPromptBroker<DialogSpec, WifiNetworkToken<Network>>(
            tokensMatch = { shown, current -> shown.matches(current.network, current.ssid) },
        )

    /**
     * 关闭仍在等待的某一次询问（参数与 [DialogSpec.requestId] 相同）。
     *
     * [WifiPromptBroker] 只负责「停止等待」，不会关掉已经显示的 AlertDialog：取消连接或
     * 蓝牙拆链让等待提前返回后，弹窗仍留在屏上无人消费（用户会看到一个点了也没用的框）。
     * 等待方退出时必须同时撤框，因此按 requestId 单独登记。
     */
    @Volatile
    var dialogDismissSink: ((Long) -> Unit)? = null

    private val ui: SessionUiPort<DialogSpec> =
        LegacySessionUiPort(
            setPhase = { phaseHint = it },
            hintSink = { uiHintSink },
            ssidSink = { ssidSink },
            dialogSink = { dialogSink },
            dismissSink = { dialogDismissSink },
        )

    private val dialogRequestIds =
        java.util.concurrent.atomic
            .AtomicLong()

    private val savedPairingResetDialogId = AtomicLong()

    private fun offerSavedPairingReset(
        attempt: Attempt,
        forget: () -> Boolean,
    ) {
        if (!attempt.scope.isActive) return
        val requestId = dialogRequestIds.incrementAndGet()
        val previous = savedPairingResetDialogId.getAndSet(requestId)
        if (previous != 0L) ui.dismiss(previous)
        val shown =
            ui.ask(
                DialogSpec(
                    title = t(R.string.sc_pairing_reset_title),
                    message = t(R.string.sc_pairing_reset_body),
                    positive = t(R.string.sc_pairing_reset_action),
                    negative = t(R.string.sc_cancel),
                    requestId = requestId,
                ),
            ) { confirmed ->
                if (savedPairingResetDialogId.compareAndSet(requestId, 0L) && confirmed == true) {
                    Bg.run("forget-airplay-pairing") {
                        if (forget()) ui.hint { t(R.string.sc_pairing_reset_done) }
                    }
                }
            }
        if (!shown) savedPairingResetDialogId.compareAndSet(requestId, 0L)
    }

    private fun ensureSessionObjects(context: Context) {
        if (bluetoothServer != null) return
        synchronized(this) {
            if (bluetoothServer != null) return
            wifiConnector =
                WifiCarPlayConnector(
                    context,
                    // Auto-connect preference gates whether automatic sessions start; it must not weaken
                    // the Wi-Fi recovery windows used by manual connections.
                    automaticRetries = { true },
                    choiceReturnedAt = wifiChoiceVisibility::returnedAt,
                    log = ::appendLog,
                    forceWpa3LongName = ::forceWpa3ForLongNameJoinEnabled,
                ).also { connector ->
                    // 应用专属网络被系统断开（车机熄火/离开范围）：明确告知用户，
                    // 而不是让英雄卡在「已连接」与失败之间静默摇摆
                    connector.onNetworkLost = lost@{ ssid, attemptId ->
                        val affected = attemptRegistry.activeScope()?.takeIf { it.id == attemptId } ?: return@lost
                        stopOnWifiLoss(affected, ssid)
                    }
                }
            val wifiCredentialHook: (Iap2SenderSession.WifiConfiguration) -> Unit =
                { wifi -> onWifiCredentials(wifi) }
            // 目标车机动态读取：选择后下一轮连接尝试/下一次连入即生效，无需重启链路
            val targetProvider: () -> TargetDevicePrefs.Target? = {
                appContext?.let { TargetDevicePrefs.get(it) }
            }
            bluetoothServer =
                Iap2BluetoothServer(
                    context,
                    log = { line -> appendLog(line) },
                    onEndpoint = { endpoint -> onCarPlayEndpoint(endpoint, "车机回连", round = connectionSession.roundToken()) },
                    onWifiCredentials = wifiCredentialHook,
                    onEndpointUpdate = { endpoint -> onLateEndpoint(endpoint, "车机回连") },
                    onLinkClosed = ::onSenderLinkClosed,
                    onPreEndpointFailure = ::onPreEndpointRoundFailed,
                    knownCarSsid = ::knownCarHotspotSsid,
                    receiverInvited = ::receiverHasInvited,
                    onObservation = ::onReceiverObservation,
                    unverifiedInvitePending = ::hasRecentUnverifiedInvite,
                    onGeneration = { g ->
                        appendLog("IAPLINK: 本条蓝牙会话链路代际 → $g（随端点传递到 AirPlay）")
                    },
                    targetProvider = targetProvider,
                    onPreempted = {
                        appendLog("SESSION: 正式版 mcarplay 已接管蓝牙监听——当前调试实例停止连接，避免回连被错误目标拒绝")
                        disconnect(context, DiagnosticCode.SUPERSEDED)
                        ui.phase(t(R.string.sc_bt_listener_conflict))
                        ui.hint { t(R.string.sc_bt_listener_conflict_hint) }
                    },
                    diagnostics = bluetoothDiagnostics,
                )
            bluetoothClient =
                Iap2BluetoothClient(
                    context,
                    log = { line -> appendLog(line) },
                    onEndpoint = { endpoint -> onCarPlayEndpoint(endpoint, "主动连车机", round = connectionSession.roundToken()) },
                    onWifiCredentials = wifiCredentialHook,
                    onEndpointUpdate = { endpoint -> onLateEndpoint(endpoint, "主动连车机") },
                    onLinkClosed = ::onSenderLinkClosed,
                    onPreEndpointFailure = ::onPreEndpointRoundFailed,
                    knownCarSsid = ::knownCarHotspotSsid,
                    receiverInvited = ::receiverHasInvited,
                    onObservation = ::onReceiverObservation,
                    unverifiedInvitePending = ::hasRecentUnverifiedInvite,
                    onGeneration = { g ->
                        appendLog("IAPLINK: 本条蓝牙会话链路代际 → $g（随端点传递到 AirPlay）")
                    },
                    targetProvider = targetProvider,
                    diagnostics = bluetoothDiagnostics,
                    onAdapterStateChanged = { state -> bluetoothServer?.onAdapterStateChanged(state) },
                    onAwaitingReceiverTap = { name ->
                        // 艾瑞泽 8 这类车机只能由车机端发起，需要用户在车机上操作（2026-11-02）
                        ui.phase(t(R.string.sc_tap_phone_on_receiver, name))
                        ui.hint { t(R.string.sc_tap_phone_on_receiver_hint, name) }
                    },
                    wifiHandoffDetached = handoffOwnership::wifiDetached,
                )
            ctrlAdvertiser =
                CarPlayCtrlAdvertiser(context) { line -> appendLog(line) }.also { advertiser ->
                    advertiser.onInvite = { localAddress ->
                        ConnectionDiagnostics.milestoneCurrent(ConnectionMilestone.CTRL_INVITED)
                        onCtrlInvite(localAddress)
                    }
                }
            endpointBrowser =
                CarPlayServiceBrowser(
                    context,
                    log = { line -> appendLog(line) },
                    accept = { info ->
                        // 手机双归属（连车机热点 + 自己开热点共享给电脑）时 mDNS 会跨网
                        // 发现电脑的 AirPlay 接收器（macOS 自带）——2026-10-11 实测把
                        // MacBook 当成车机连了 120s。非本网段一律不算车机。
                        // 地址判定统一走 EndpointHosts：IPv4 按 /24 前缀，链路本地 IPv6
                        // 天然只在本链路，全局 IPv6 按 /64 比对。旧实现只认 IPv4，会把
                        // 只广播 fe80:: 的奥迪 4xxx 直接丢掉（2026-10-19）。
                        val ip = info.host?.hostAddress ?: return@CarPlayServiceBrowser false
                        EndpointHosts.isSameNetwork(
                            ip,
                            wifiConnector?.localIpv4Address(),
                            wifiConnector?.localIpv6Addresses().orEmpty(),
                        )
                    },
                )
        }

        // 上次进程若在物理息屏期间崩溃/被杀，面板会停在 OFF；新进程启动时恢复一次（委托 ScreenPowerController）。
        screenPowerController.restoreAtStartup()
    }

    /** 状态行文本（Activity 渲染 statusText 用）。 */
    fun statusLine(): String =
        "wifi=${wifiConnector?.currentNetwork != null} " +
            "bt=${bluetoothServer?.isRunning == true} ctrl=${(ctrlAdvertiser?.port ?: -1) > 0}"

    /** 会话是否活跃（推出流进程或 BT 任一在跑）。 */
    fun isSessionRunning(): Boolean = refreshSessionSnapshot().sessionRunning

    /** Root has already prepared the NCM interface and route. This method starts only the shared media session. */
    @Synchronized
    internal fun startUsbMediaBench(
        context: Context,
        endpoint: UsbMediaEndpoint,
        audioEnabled: Boolean = true,
        cleanup: (() -> Unit)? = null,
        onMediaStarted: (() -> Unit)? = null,
    ) {
        ensure(context)
        check(!isSessionRunning() && !sessionStarting.get() && runningDiagnosticCarLifeSession == null) {
            "请先停止现有连接或自检"
        }
        check(usbMediaEndpoint == null) { "USB 有线会话已在运行" }

        wifiConnector?.release()
        ctrlAdvertiser?.stop()
        endpointBrowser?.stop()
        val diagnosticAttempt = ConnectionDiagnostics.begin("usb_ncm_media_bench")
        try {
            ReceiverDetectionRuntime.connectionStarted(diagnosticAttempt)
            CarPlayService.start(context)
        } catch (error: Exception) {
            ConnectionDiagnostics.timeline.finish(diagnosticAttempt, DiagnosticCode.SETUP_FAILED, true, error.message.orEmpty())
            ReceiverDetectionRuntime.stop(DiagnosticCode.SETUP_FAILED.name, cancelled = false)
            throw error
        }
        usbMediaEndpoint = endpoint
        usbMediaCleanup = cleanup
        usbMediaStartedCallback = onMediaStarted
        audioSelectionForSession = if (audioEnabled) AudioSelection.ENABLED else AudioSelection.UNSET
        audioEnabledForSession = audioEnabled
        appendLog(
            "USB-BENCH: ${endpoint.interfaceName} scope=${endpoint.scopeId ?: "auto"} " +
                "addresses=${endpoint.addresses} audio=$audioEnabled；仅为 USB NCM 台架媒体连接",
        )
        setSessionStarting(true)

        Bg.run("usb-media-ready") {
            try {
                val deadline = SystemClock.uptimeMillis() + 10_000L
                while (usbMediaEndpoint === endpoint) {
                    if (runCatching { endpoint.requireActiveInterface() }.isSuccess) {
                        val admitted =
                            synchronized(this) {
                                if (usbMediaEndpoint !== endpoint) {
                                    false
                                } else {
                                    setSessionStarting(false)
                                    onCarPlayEndpoint(
                                        endpoint.receiver,
                                        "USB NCM 实验入口",
                                        usb = endpoint,
                                        claimLease = null,
                                        round = connectionSession.roundToken(),
                                    )
                                }
                            }
                        if (!admitted && usbMediaEndpoint === endpoint) {
                            disconnect(context, DiagnosticCode.SETUP_FAILED)
                        }
                        return@run
                    }
                    check(SystemClock.uptimeMillis() < deadline) { "USB 网卡未就绪" }
                    Thread.sleep(200L)
                }
            } catch (error: Exception) {
                synchronized(this) {
                    if (usbMediaEndpoint === endpoint) {
                        appendLog("USB-BENCH: ${error.message ?: error.javaClass.simpleName}")
                        disconnect(context, DiagnosticCode.SETUP_FAILED)
                    }
                }
            }
        }
    }

    /** Ends the experimental USB media session and restores the root-managed USB gadget. */
    private fun finishUsbMediaBench(
        endpoint: UsbMediaEndpoint,
        reason: DiagnosticCode,
    ) {
        val context = appContext ?: return
        Bg.run("usb-media-finish") {
            synchronized(this) {
                if (usbMediaEndpoint !== endpoint) return@run
                appendLog("USB-BENCH: 会话结束（${reason.name}），正在恢复 Android USB")
                disconnect(context, reason)
            }
        }
    }

    private fun finishUsbMediaJoinFailure(endpoint: UsbMediaEndpoint) = finishUsbMediaBench(endpoint, DiagnosticCode.WIFI_JOIN_FAILED)

    /** ACL 广播与 RFCOMM 关闭共用策略，避免两条路径对网络交接做出相反判断。 */
    fun bluetoothDisconnectAction(): ReceiverCompatibility.BluetoothLossAction {
        if (ReceiverDetectionRuntime.awaitingProfileTrial) return ReceiverCompatibility.BluetoothLossAction.KEEP_NETWORK_SESSION
        val client = currentClient
        val policy = client?.receiverCompatibility() ?: ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        return ReceiverCompatibility.bluetoothLossAction(
            policy,
            videoSender?.isRunning == true,
            client?.networkHandoffReady == true,
            client?.bluetoothReleaseRequested == true,
            client?.setupHandoffStarted == true,
        )
    }

    internal fun keepWifiHandoffAfterAclLoss(address: String?): Boolean {
        if (connectCancelled || address == null) return false
        if (handoffOwnership.keepWifiAfterAclLoss(address)) return true
        return activeReceiverObservations.hasWifiReady(ReceiverDetectionRuntime.binding(address), ReceiverDetectionRuntime::isCurrent)
    }

    @Synchronized
    private fun retryAfterWifiHandoff(
        observation: ReceiverObservation?,
        attempt: String,
    ): Boolean {
        val peer = handoffOwnership.detachedWifiPeer(observation) ?: return false
        if (connectCancelled || !ReceiverDetectionRuntime.isCurrent(observation)) return false
        bluetoothClient?.retryAfterWifiHandoff(peer)
        ConnectionDiagnostics.timeline.retryBluetooth(attempt)
        ui.phase(t(R.string.sc_bt_ready))
        appendLog("WIFI: Wi-Fi 交接结束——保留蓝牙监听，重试同一车机")
        return true
    }

    internal fun keepBluetoothRetryAfterAclLoss(address: String?): Boolean {
        val attempt = ConnectionDiagnostics.timeline.snapshot() ?: return false
        if (connectCancelled || attempt.stage != ConnectionStage.BLUETOOTH) return false
        val client = bluetoothClient ?: return false
        val negotiating = activeReceiverObservations.hasAny()
        val handshakeFailed = attempt.status == "failed" && attempt.code == DiagnosticCode.BT_LINK_CLOSED
        val retry = client.canRetryAfterAclLoss(address) || (client.hasProbeWindow() && (negotiating || handshakeFailed))
        if (retry) {
            explicitStartScreenClaim.deferBluetoothRetry(currentClient?.explicitStartScreenClaimLease)
        }
        return retry
    }

    private fun stopFormalCarLife() {
        streamPipeline.stopFormal()
    }

    /**
     * 实验（issue #62，PR #78 评审 P2）：在 **VideoConfig 实际写出之后**判定面板几何是否生效。
     *
     * 只在发送成功的尺寸上判定，不能用「请求值」或「首个源帧到达时的画布」代替；同一尺寸只报一次，
     * 尺寸变化（源尺寸变化、切换转码、主屏恢复重发）时重新判定，避免一次过早结论覆盖后续事实。
     */
    private fun reportPanelExperiment(
        target: Pair<Int, Int>,
        actualWidth: Int,
        actualHeight: Int,
        lastReported: AtomicReference<Pair<Int, Int>?>,
    ) {
        val aligned = ((actualWidth / 2) * 2) to ((actualHeight / 2) * 2)
        if (lastReported.getAndSet(aligned) == aligned) return
        when (DisplaySurfaceReport.panelExperimentOutcome(target.first, target.second, actualWidth, actualHeight)) {
            DisplaySurfaceReport.PanelExperimentOutcome.EFFECTIVE ->
                appendLog(
                    "VIDEO: 实验面板几何已生效——实际发送 ${actualWidth}x$actualHeight" +
                        " = 目标 ${target.first}x${target.second}",
                )
            DisplaySurfaceReport.PanelExperimentOutcome.CARWITH_DIFFERENT ->
                appendLog(
                    "VIDEO: 实验面板几何未生效——目标 ${target.first}x${target.second}，" +
                        "实际发送 ${actualWidth}x$actualHeight" +
                        "（CarWith 未采纳请求或本机「显示」缩放非 100%）",
                )
            DisplaySurfaceReport.PanelExperimentOutcome.NOT_REQUESTED -> Unit
        }
    }

    /**
     * 「启动连接」主体（权限检查由 Activity 完成后调用）：前台保活服务 + 双向蓝牙。
     * 幂等：已有会话时 BT 组件的 start() 自行短路，不会双开。
     */
    @Synchronized
    fun startConnection(
        context: Context,
        automatic: Boolean = false,
        /** 自动启动时可带的 ACL 对端地址；未选定目标车机时用它隔离熔断。 */
        automaticPeerAddress: String? = null,
        /** 延迟重试最终被取消/超时时通知调用方释放空闲服务；真正启动时不会调用。 */
        onDeferredStartAbandoned: (() -> Unit)? = null,
        /** 本次手动启动确认调整 SDP 的目标地址。 */
        confirmedSdpAddress: String? = null,
    ): Boolean {
        if (automatic) {
            if (!AutoConnectPrefs.enabled(context)) {
                ConnectionDiagnostics.autoConnect(
                    stage = AutoConnectTraceStage.SESSION_START,
                    result = AutoConnectTraceResult.REJECTED,
                    requestId = AutoConnectRequests.active()?.id,
                    detail = "auto_connect_disabled",
                )
                appendLog("AUTO: 上车自动连接已关闭——丢弃已排队的自动连接")
                return false
            }
            // 会话已建立时，ACL 回连可能只是同一轮的网络交接/重试。即使用户在会话期间
            // 切换过开关，只要现在已重新开启，也不要用已作废的请求号拆掉现有监听。
            if (!AutoConnectRequests.isActiveForPeer(automaticPeerAddress) && !isSessionRunning()) {
                ConnectionDiagnostics.autoConnect(
                    stage = AutoConnectTraceStage.SESSION_START,
                    result = AutoConnectTraceResult.REJECTED,
                    requestId = null,
                    detail = "request_cancelled",
                )
                appendLog("AUTO: 自动启动请求已取消——丢弃已排队的自动连接")
                return false
            }
            if (AutoConnectPrefs.isManualStopCoolingDown(context)) {
                ConnectionDiagnostics.autoConnect(
                    stage = AutoConnectTraceStage.SESSION_START,
                    result = AutoConnectTraceResult.REJECTED,
                    requestId = AutoConnectRequests.active()?.id,
                    detail = "manual_stop_cooldown",
                )
                appendLog("AUTO: 手动断开后的 30 秒冷却期——丢弃已排队的自动连接")
                return false
            }
            val peer = automaticPeerAddress ?: TargetDevicePrefs.get(context)?.address
            reconnectAttribution.block(peer)?.let { block ->
                appendLog(
                    "AUTO: 连续 ${block.failures} 次会话在出画前被车机断开——暂停自动重连 ${block.remainingSeconds} 秒" +
                        "（可在 App 内手动连接）",
                )
                return false
            }
        } else {
            AutoConnectRequests.cancelAll()?.let { cancelled ->
                ConnectionDiagnostics.autoConnect(
                    stage = AutoConnectTraceStage.CANCEL,
                    result = AutoConnectTraceResult.CANCELLED,
                    requestId = cancelled.id,
                    detail = "manual_start",
                )
                appendLog("AUTO: 用户手动连接——取消待执行的自动启动")
            }
        }
        dirtyRecovery(context).cancel()
        val startIdentity = sessionIdentity()
        val waitingForTeardown =
            teardownCoordination.deferStartIfStopping(
                retryOriginalEntry = {
                    val started =
                        startConnection(
                            context = context,
                            automatic = automatic,
                            automaticPeerAddress = automaticPeerAddress,
                            onDeferredStartAbandoned = onDeferredStartAbandoned,
                            confirmedSdpAddress = confirmedSdpAddress,
                        )
                    if (automatic && !started) onDeferredStartAbandoned?.invoke()
                },
                logTimeout = {
                    appendLog("SESSION: 上一轮链路清理尚未结束，本次连接不启动")
                    if (automatic) onDeferredStartAbandoned?.invoke()
                },
                onAbandoned = {
                    if (automatic) onDeferredStartAbandoned?.invoke()
                },
            )
        if (waitingForTeardown) {
            // 这一分支真实执行的是「等上一轮收尾」而不是启动；从现场记录，才能让 START_DEFERRED 可达。
            connectionSession.beginRound()
            commitSessionTransition(
                SessionEvent.StartRequested(
                    identity = startIdentity,
                    alreadyRunning = false,
                    sessionStarting = sessionStarting.get(),
                    teardownPending = true,
                ),
                startIdentity,
            )
            return true
        }
        if (!automatic) {
            AutoConnectPrefs.clearManualStop(context)
            // 用户主动点「连接」= 明确的再试意愿：清空自动重连熔断，不拦手动路径
            clearReconnectGuard(context)
        }
        val alreadyRunning = isSessionRunning()
        if (!alreadyRunning) clearStreamingInvite()
        if (!alreadyRunning) manualWifiRound = connectionSession.beginRound().takeUnless { automatic }
        val previousAttempt = ConnectionDiagnostics.timeline.snapshot()
        var rawInternetNetworkAtStart: InternetNetwork? = null
        var temporaryWifiJoinAtStart = false
        var shizukuReadyAtStart = false
        if (!alreadyRunning) {
            val selectedSource = VideoSourcePrefs.get(context)
            val shizukuReadyAtSessionStart = ShizukuGate.state(context) == ShizukuGate.State.READY
            shizukuReadyAtStart = shizukuReadyAtSessionStart
            if (selectedSource == VideoSource.DASHBOARD) {
                if (!shizukuReadyAtSessionStart) {
                    appendLog("DASHBOARD: Shizuku 尚未就绪")
                    ui.hint { t(R.string.car_dashboard_unavailable) }
                    return false
                }
                CarInputClient.ensure(context)
            }
            sessionVideoSource = selectedSource
            rawInternetNetworkAtStart = InternetNetworkPrefs.get(context)
            temporaryWifiJoinAtStart = CompatibilityPrefs.temporaryWifiJoinRuntime
            // 新一轮从已知对端起步；手动连接不沿用上一台车机的地址，避免失败记到别人头上。
            val selected = TargetDevicePrefs.get(context)?.address
            activePeerAddress = if (automatic) automaticPeerAddress ?: selected else selected
            synchronized(receiverNightModeLock) { receiverNightMode = null }
        }
        commitSessionTransition(
            SessionEvent.StartRequested(
                identity = startIdentity,
                alreadyRunning = alreadyRunning,
                sessionStarting = sessionStarting.get(),
                teardownPending = false,
            ),
            startIdentity,
        )
        val diagnosticAttempt =
            ConnectionDiagnostics.timeline.bluetoothStarted(
                if (automatic) "auto_start" else "user_start",
                alreadyRunning,
            )
        if (!alreadyRunning) {
            val rawInternetNetwork = rawInternetNetworkAtStart ?: InternetNetworkPrefs.get(context)
            // AUTO 与实验开关都只在会话开始时按 Shizuku 就绪快照冻结一次；会话中途变化不影响本轮。
            sessionInternetSnapshotStore.startSession(
                token = diagnosticAttempt,
                rawPreference = rawInternetNetwork,
                shizukuReadyAtStart = shizukuReadyAtStart,
                temporaryWifiJoinEnabled = temporaryWifiJoinAtStart,
            )
            // 手机流量优先：会话末清理由本应用提交的持久 MAC 建议（issue #312）。按冻结模式判定，
            // 不用会话结束后可能已变化的实时偏好。
            phoneModeSession.set(preferredEffectiveInternetNetwork() == InternetNetwork.PHONE)
        }
        if (automatic && !alreadyRunning) {
            ConnectionDiagnostics.autoConnect(
                stage = AutoConnectTraceStage.SESSION_START,
                result = AutoConnectTraceResult.STARTED,
                requestId = AutoConnectRequests.active()?.id,
                attempt = diagnosticAttempt,
            )
        }
        val ordinaryContinuation =
            automatic &&
                automaticStartContinuesManualTrip(
                    previousStatus = previousAttempt?.status,
                    sessionStarting = sessionStarting.get(),
                    claimRetryInFlight = false,
                )
        if (!alreadyRunning) bluetoothDiagnostics.begin(diagnosticAttempt)
        synchronized(automaticClaimLeaseLock) {
            // 候选发布、epoch 推进和取消标志清理保持原子：旧 observation 的 claim 领取
            // 会拿同一把锁并在锁内校验 epoch，因此不能抢走刚为新轮次准备的候选。
            if (!alreadyRunning) {
                ReceiverDetectionRuntime.connectionStarted(diagnosticAttempt)
                wifiRecoveries.clear()
                attemptRegistry.supersedeAll()
            }
            if (automatic) {
                prepareAutomaticClaimLease(
                    generation = explicitStartScreenClaim.generation(),
                    ordinaryContinuation = ordinaryContinuation,
                )
            } else {
                pendingAutomaticClaimLease
                    .getAndSet(null)
                    ?.let(explicitStartScreenClaim::cancel)
                explicitStartScreenClaim.manualStart()
                BtStormGuard.clearAll()
            }
            sessionCancelSignal.reset()
            connectCancelled = false
        }
        ui.phase(t(R.string.sc_bt_ready))
        when (
            ShizukuGate
                .state(context)
        ) {
            ShizukuGate.State.READY ->
                appendLog("SHIZUKU: 就绪（触摸注入可用）")

            ShizukuGate.State.UNAUTHORIZED -> {
                appendLog("SHIZUKU: 未授权本应用——已发起授权请求，请在弹窗点允许后重连")
                ShizukuGate
                    .requestPermission()
            }

            ShizukuGate.State.NOT_RUNNING ->
                appendLog("SHIZUKU: 服务未运行——打开 Shizuku App 点「启动」")

            ShizukuGate.State.NOT_INSTALLED ->
                appendLog("SHIZUKU: 未安装（隐形屏模式需要）")
        }
        CarPlayService
            .start(context)
        // 能力发布先于连接（catplay 的做法：CarPlayCtrlServer 在会话一开始就常驻广播
        // `_carplay-ctrl._tcp`，之后每 1s force_announce，收到车机邀请才建 AirPlay）。
        // 我们此前要等 0x5703 才注册，导致「车机发现手机」这一步总落在热点绑定之后，
        // 每轮多花 1~3 秒；现在启动连接即发布，换网时 ensureForNetwork 会自动重注册。
        // 会话进行中再次调用（如上车自动连接在车机蓝牙重连时触发）不得清零：邀请时刻与重试次数
        // 还在被当前会话使用（帕萨特 2026-11-01 21:45：RECORD 后蓝牙断开 4.5 s 又连上，计数被中途清零）
        if (!alreadyRunning) {
            // 上一轮弹窗的答案不代表用户这一次的选择：新一轮从干净状态开始。
            wifiPromptBroker.clear()
            ctrlAdvertiser?.resetInviteCount()
            ctrlInviteEvidence = null
            pendingStartSessionEndpoint.set(null)
            currentReceiverMatchesArrizo8 = false
            inviteRetryCount = 0
            screenOwnership.resetInviteReconnectAt()
            forceKeyFrameCount = 0
            requestUiCount = 0
            screenOwnership.resetTakeBackFailures()
            touchLogCount = 0
        } else {
            appendLog("SESSION: 蓝牙传输已在运行——保留监听与当前邀请计数")
        }
        // 后台发布：start() 首次要向 Shizuku 解析真实蓝牙 MAC（shell），不能在主线程做
        Bg.run("ctrl-publish") { ctrlAdvertiser?.start() }
        // 真车路径：手机主动连车机（SDP …caff 配件服务）
        // 测试台路径：监听手机侧 iPhone UUID，等 DiPlay/xcertplay 回连
        val listenerGeneration = bluetoothServer?.listenerGeneration()
        val sdpAddress =
            confirmedSdpAddress?.takeIf {
                !automatic && !alreadyRunning && ReceiverCompatibility.resolve(ReceiverProfile.Signals()).adjustSdpSlots
            }
        Bg.run("bt-start") {
            fun cancelled(): Boolean =
                BluetoothListenerStartPolicy.shouldAbort(
                    connectCancelled = synchronized(this@SessionController) { connectCancelled },
                    preemptionInProgress = bluetoothServer?.isPreemptionInProgress() == true,
                )

            if (cancelled()) return@run
            val listenerStart =
                bluetoothServer?.start(listenerGeneration, sdpAddress) {
                    connectCancelled || sessionCancelSignal.isCancelled
                }
            if (cancelled()) {
                bluetoothServer?.stop()
                return@run
            }
            if (listenerStart == Iap2BluetoothServer.StartResult.STALE_START) return@run
            if (listenerStart == Iap2BluetoothServer.StartResult.BLOCKED_BY_OTHER_INSTANCE) {
                appendLog("SESSION: 检测到另一个 mcarplay 正在使用蓝牙监听——本实例停止，避免两个版本争抢车机回连")
                bluetoothClient?.stop()
                disconnect(context, DiagnosticCode.SUPERSEDED)
                ui.phase(t(R.string.sc_bt_listener_conflict))
                ui.hint { t(R.string.sc_bt_listener_conflict_hint) }
                return@run
            }
            if (!cancelled()) bluetoothClient?.start()
            if (!cancelled() && BtEnhancementPrefs.bleCarPlayDiscovery(context)) {
                val discovery =
                    bleCarPlayDiscovery
                        ?: BleCarPlayDiscovery(
                            context = context.applicationContext,
                            log = ::appendLog,
                            targetAddressProvider = { appContext?.let { TargetDevicePrefs.get(it)?.address } },
                        ).also { bleCarPlayDiscovery = it }
                discovery.startIfEnabled()
            }
            if (!cancelled() && BtEnhancementPrefs.companionPresence(context)) {
                val targetAddr = appContext?.let { TargetDevicePrefs.get(it)?.address }
                CompanionPresenceHelper.syncObservation(context, targetAddr, enabled = true, log = ::appendLog)
            }
            if (cancelled()) {
                bleCarPlayDiscovery?.stop()
                bluetoothClient?.stop()
                bluetoothServer?.stop()
            }
        }
        // 诊断（奥迪实测：手机与车机「蓝牙已连接」时车机不开放 CarPlay）：
        // 连之前把目标设备的蓝牙配置文件状态打出来，失败时一眼看出是不是这个原因。
        Bg.run("bt-profile-diag") {
            val target = appContext?.let { TargetDevicePrefs.get(it) } ?: return@run
            val connected = BtProfiles.connectedNames(context.applicationContext, target.address)
            appendLog(
                "BT-PROFILE: 连接前「${target.name}」的蓝牙配置文件状态=" +
                    (connected.takeIf { it.isNotEmpty() }?.joinToString("/") ?: "未连接"),
            )
        }
        return true
    }

    /**
     * 结束连接；自动蓝牙断开必须保留实际原因，不能记成用户手动停止。
     *
     * 用户断开且会话已激活时，后台按 iPhone 顺序拆会话（[AirPlayClient.stopLikeIphone]）；
     * 车机不回 TEARDOWN 时先离开车机热点，模仿 iPhone 直接离网（车机自行收尾）。
     * 新连接等这轮清理完成（[disconnectCompletion]）再启动。
     */
    @Synchronized
    fun disconnect(
        context: Context,
        reason: DiagnosticCode = DiagnosticCode.USER_STOP,
        preserveDetection: Boolean = false,
    ) {
        val identityBeforeDisconnect = sessionIdentity()
        val alreadyStopping = disconnectCompletion != null
        // disconnect 本身开始一个新的会话轮次；旧轮迟到回调携带的旧 token 随之失效。
        connectionSession.beginRound()
        commitSessionTransition(
            SessionEvent.DisconnectRequested(
                identity = identityBeforeDisconnect,
                alreadyStopping = alreadyStopping,
            ),
            identityBeforeDisconnect,
        )
        clearStreamingInvite()
        if (reason == DiagnosticCode.USER_STOP) {
            AutoConnectRequests.cancelAll()?.let { cancelled ->
                ConnectionDiagnostics.autoConnect(
                    stage = AutoConnectTraceStage.CANCEL,
                    result = AutoConnectTraceResult.CANCELLED,
                    requestId = cancelled.id,
                    detail = "manual_stop",
                )
            }
        }
        // 先原子关闭交接入口并释放所有权，再置取消标志；否则端点线程可能在
        // “看到 disconnectCompletion=null” 后重新 begin 并清掉 connectCancelled。
        handoffOwnership.blockNewHandoffs()
        connectCancelled = true
        sessionCancelSignal.cancel()
        currentClient?.preserveChannelsForTeardown()
        attemptRegistry.cancelActive(reason)
        synchronized(automaticClaimLeaseLock) { pendingAutomaticClaimLease.getAndSet(null) }
        explicitStartScreenClaim.terminalDisconnect()
        // 先读本轮 attempt：retireSession 后时间线仍保留结果，但这里尽早固定标识
        val autoAttempt = ConnectionDiagnostics.timeline.snapshot()?.id
        if (reason == DiagnosticCode.USER_STOP) {
            userStopGeneration++
            AutoConnectPrefs.recordManualStop(context)
            // 用户主动断开：自动重连熔断一并清零
            clearReconnectGuard(context)
            streamPipeline.currentFormalSession()?.markManualUserStop()
        }
        if (disconnectCompletion != null) return
        val completed = java.util.concurrent.CountDownLatch(1)
        disconnectCompletion = completed
        val retiringClient = currentClient
        val pendingTeardown = mediaFailureTeardown?.takeIf { retiringClient == null && it.scope === identityBeforeDisconnect.scope }
        val retiringWifi = wifiConnector
        val retiringVideo = videoSender
        val hadProjection = CarPlayService.mediaProjection != null
        val usbCleanup = usbMediaCleanup
        try {
            ConnectionDiagnostics.finishCurrent(reason, false)
            recordAutoReconnectOutcome(autoAttempt, reason)
            if (preserveDetection) {
                ReceiverDetectionRuntime.retireConnection()
            } else {
                ReceiverDetectionRuntime.stop(reason.name, cancelled = reason == DiagnosticCode.USER_STOP)
            }
            attemptRegistry.supersedeAll()
            pendingEndpointUpdate.clear()
            pendingStartSessionEndpoint.set(null)
            usbMediaEndpoint = null
            usbMediaCleanup = null
            usbMediaStartedCallback = null
            // An interface waiter may still be polling. Release the shared start gate here so it
            // exits without being able to reopen a session after this disconnect.
            setSessionStarting(false)
            // 终态收尾清除本次选择；preserveDetection 的内部重试沿用原选择。
            if (!preserveDetection) resetAudioSelectionForSession()
            retireSession(closeClient = false, preserveScreenSocket = true)
            BtSessionGate.sessionActive = true
            // BT 控制会话只在这里（用户终态）退役，socket close 让保活读循环立刻退出：
            // 否则它阻塞到对端超时（实测 ~24s）才结束，用户取消后英雄卡持续转圈。
            // 配对中绝不能断——DiPlay 在隧道 iAP2 就绪前看到 RFCOMM 断开即判
            // bring-up failed 并拆整轮无线栈（含推流中的 AirPlay 会话，2026-10-16 实测）。
            ui.phase(null)
            CarPlayService
                .stop(context)
            boundCarSsid = null
            sessionInternetSnapshotStore.clearCurrent()
            // shell 兜底存下的系统网络（connect-network）自动 forget 还原：无互联网热点
            // 被系统当默认网会挤掉移动数据。失败只记日志（用户可到 WLAN 手动删）。
        } finally {
            disconnectTail.enqueue(
                DisconnectSnapshot(
                    reason = reason,
                    client = retiringClient?.let { RetiringAirPlayClient(it) },
                    stopCapturedVideo = { retiringVideo?.stop() },
                    releaseCapturedWifi = { retiringWifi?.release() },
                    completed = completed,
                    cleanupUsbMedia = usbCleanup,
                    pendingTeardown = pendingTeardown?.pending,
                ),
                disconnectLive,
            )
            bleCarPlayDiscovery?.stop()
            BtRootEnhancements.requestBleScanRestore(context, ::appendLog)
            Bg.run("bt-l7-restore") {
                BtProfilePolicySuppressor.restore(context, ::appendLog)
            }
        }
        val endAction = if (reason == DiagnosticCode.USER_STOP) "手动断开" else "自动断开（${reason.name}）"
        if (hadProjection) {
            // Android 14+：MediaProjection 与保活服务（mediaProjection FGS 类型）绑定，
            // 停服务会连带失效授权——下次连接需重新点「申请投屏权限」
            appendLog("已${endAction}并停止保活服务（常亮已恢复）；投屏授权已随服务停止失效，下次连接如需声音请重新申请")
        } else {
            appendLog("已${endAction}并停止保活服务（常亮已恢复）")
        }
    }

    /**
     * 设置面板关闭「上车自动连接」时调用：作废尚未进入会话的自动启动。
     * 已建立的会话不在这里拆除，避免用户在设置页切换选项时直接中断正在使用的车机画面。
     */
    fun onAutoConnectDisabled() {
        val cancelled = AutoConnectRequests.cancelAll()
        ConnectionDiagnostics.autoConnect(
            stage = AutoConnectTraceStage.CANCEL,
            result = AutoConnectTraceResult.CANCELLED,
            requestId = cancelled?.id,
            detail = "auto_connect_disabled",
        )
        if (cancelled != null) {
            appendLog("AUTO: 上车自动连接已关闭——取消待执行的自动启动")
        }
    }

    /** L7 设置恢复默认时同步撤销当前进程内仍生效的可逆增强。 */
    fun onBtEnhancementsReset() {
        val context = appContext ?: return
        bleCarPlayDiscovery?.stop()
        BtRootEnhancements.requestBleScanRestore(context, ::appendLog)
        Bg.run("bt-l7-reset-restore") {
            BtProfilePolicySuppressor.restore(context, ::appendLog)
        }
    }

    /**
     * Phase 1（拿到端点）之前就失败的 BT 轮次。
     *
     * [Iap2BluetoothServer]/[Iap2BluetoothClient] 的 `onLinkClosed` 只在已交付端点后触发
     * （语义是「已交付会话的链路断了」），因此协商超时/识别失败/车机在 Phase 1 拆链这类
     * 轮次此前只写一行 `SESSION 失败`：时间线不会结束，`elapsedMs` 一直累加到诊断报告里，
     * 熔断也完全看不到这些失败（bug #66：保时捷退化 0x1d01 反复协商重启，卡在
     * BLUETOOTH:WIFI_INFO 224s+，自动重连无限重试）。
     *
     * 只结束仍处于建立阶段的当前时间线，并在本轮仍是当前轮次、当前对端时记账；
     * 用户断开/正在收尾、以及已被新一轮取代的轮次一律不动。
     *
     * 未触发熔断时，下一条实际进入 iAP2 协商的链路在 [onReceiverObservation] 开新时间线。
     * 触发熔断时沿用已记账的轮次，由 [disconnect] 停掉蓝牙监听与客户端。
     */
    @Synchronized
    private fun onPreEndpointRoundFailed(
        reason: String,
        peerAddress: String?,
    ) {
        if (isDisconnecting() || connectCancelled) return
        if (!peerUnknownOrMatches(peerAddress, activePeerAddress)) {
            appendLog(">>> 非本轮蓝牙链路（$peerAddress）在端点前结束——忽略（本轮 ${activePeerAddress ?: "未知"}）")
            return
        }
        val app = appContext ?: return
        val snapshot = ConnectionDiagnostics.timeline.snapshot() ?: return
        // 空端点（等晚到 0x4301）也停在 waiting+BLUETOOTH，但那是**有意**的等待，
        // 由 watchForPendingStartSession 自己收尾，不能被别的链路在这里结束。
        // 还有别的链路活着时同样不判定：无法证明这条失败属于正在等待的那一轮，
        // 宁可少收尾一次，也不能把别家的失败记到当前轮次头上（会误触发熔断）。
        // 必须用 hasAny() 而不是 single()!=null：只要有未知身份的链路、或剩下两条以上
        // 已知链路，single() 就返回 null，那正是「还有链路在协商/即将交付端点」的情形。
        // 目标形态（协商超时后车机才重连）里失败链路已从集合移除，hasAny() 为 false。
        if (!settlesOnPreEndpointFailure(
                status = snapshot.status,
                stage = snapshot.stage,
                waitingForLateEndpoint = pendingStartSessionEndpoint.get() != null,
                anotherLinkLive = activeReceiverObservations.hasAny(),
            )
        ) {
            return
        }
        ConnectionDiagnostics.timeline.finish(
            snapshot.id,
            DiagnosticCode.BT_LINK_CLOSED,
            true,
            "endpoint not delivered: ${DiagnosticRedactor.scrubAtSource(reason).take(120)}",
        )
        explicitStartScreenClaim.deferBluetoothRetry()
        // 与其它失败出口共用同一套判据，只额外说明这是「端点交付前」的轮次：
        // 这类轮次从未进入界面交接，不受 60s 快速失败门限约束（见
        // [countsAsAutoReconnectFailure] 的 beforeEndpoint）。
        val ended = ConnectionDiagnostics.timeline.snapshot() ?: return
        if (!countsAsAutoReconnectFailure(DiagnosticCode.BT_LINK_CLOSED, ended.videoFrames, ended.elapsedMs, beforeEndpoint = true)) {
            return
        }
        val blocked = AutoReconnectGuard.recordFastFailure(app, peerAddress, snapshot.id) ?: return
        appendLog(
            "AUTO: 连续 ${blocked.failures} 轮在端点交付前失败——暂停自动重连 ${blocked.remainingSeconds} 秒" +
                "（可在 App 内手动连接）",
        )
        disconnect(app, DiagnosticCode.BT_LINK_CLOSED)
    }

    @Synchronized
    private fun beginPreEndpointRetryAttempt() {
        if (isDisconnecting() || connectCancelled) return
        if (bluetoothClient?.isRunning != true && bluetoothServer?.isRunning != true) return
        ConnectionDiagnostics.timeline.bluetoothLinkStarted()
    }

    /**
     * 自动重连熔断的唯一记账点：只统计「零帧」轮次（车机在出画前拆链），成功出画重置。
     * 返回 true 表示**本轮刚触发熔断**——调用方应收掉 BT 监听与保活服务，避免车机一
     * ACL 连上就再拉一整轮（2026-11-12 宝马 MGU-86：2 分钟内 4 轮全在 RECORD 后秒断）。
     *
     * 所有不走 [disconnect] 的失败出口（SETUP/RECORD、配对、加入热点）也必须调用本函数：
     * 这些出口只结束时间线并关客户端，漏记会让快速失败无限循环。
     */
    private fun recordAutoReconnectOutcome(
        attempt: String?,
        code: DiagnosticCode?,
        address: String? = activePeerAddress,
    ): Boolean = reconnectAttribution.record(attempt, code, address)

    /** 首页展示用薄 facade；已知目标只查询该接收端，空地址才回退到任意活动熔断。 */
    internal fun activeReconnectBlock(
        context: Context,
        targetAddress: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): AutoReconnectGuard.Block? = reconnectAttribution.blockForTarget(context, targetAddress, nowMs)

    /** 手动清空自动重连熔断的薄 facade。 */
    internal fun clearReconnectGuard(context: Context) {
        reconnectAttribution.clear(context)
    }

    // ---- 物理屏真息屏（Phase 2h 起由 service/ScreenPowerController 持有）----

    private val screenPowerController =
        ScreenPowerController.create(
            context = { appContext },
            isStreaming = { videoSender?.isRunning == true },
            log = ::appendLog,
        )

    /** 「导航时音乐音量」在会话中调整：交给当前音频源。 */
    fun applyDuckDb(duckDb: Int) {
        nativeAudioBridge?.setDuckDb(duckDb.toFloat())
        audioSender?.setNavigationDuckDb(duckDb.toFloat())
    }

    fun applyMusicAttenuationDb(db: Int) {
        nativeAudioBridge?.setMusicAttenuationDb(db.toFloat())
        audioSender?.setMusicAttenuationDb(db.toFloat())
    }

    /**
     * 设置面板切「连接时真息屏」：会话中立即收放（没有会话时什么都不做）。
     *
     * 车机屏上就能操作，所以手机面板黑着也不影响切换；关掉会立刻把面板点亮。
     */
    fun applyScreenOffPreference(enabled: Boolean) = screenPowerController.applyPreference(enabled)

    /**
     * 恢复物理屏点亮。幂等：没关过就什么都不做。
     *
     * @param sleepIfCarSide 车机侧断开（人在车外、手机在口袋）为 true：直接让手机休眠，
     *   不先点亮面板（否则口袋里的手机会先亮一下再熄）；用户手动断开走 false。
     */
    private fun restorePhoneScreen(sleepIfCarSide: Boolean) = screenPowerController.restore(sleepIfCarSide)

    private val roundRetirement =
        RoundRetirement(
            object : RoundSlots<AirPlayClient, VideoSender, AudioSender, CarLifeAudioBridge, Context> {
                override var client: AirPlayClient?
                    get() = currentClient
                    set(value) {
                        currentClient = value
                    }

                override var sender: VideoSender?
                    get() = videoSender
                    set(value) {
                        videoSender = value
                    }

                override var audio: AudioSender?
                    get() = audioSender
                    set(value) {
                        audioSender = value
                    }

                override var bridge: CarLifeAudioBridge?
                    get() = nativeAudioBridge
                    set(value) {
                        nativeAudioBridge = value
                    }

                override val context: Context?
                    get() = appContext

                override fun clearEndedScreen() {
                    endedScreen = null
                    mediaNavigationBridge.detach()
                    // 所有 retireSession/retireRound 路径统一清空延迟推流邀请引用，不只依赖重连入口。
                    clearStreamingInvite()
                }

                override fun clearRecovery() {
                    streamPipeline.clearRecovery()
                }

                override fun clearSharedSecret() {
                    currentSharedSecret = null
                }

                override fun clearAudioHost() {
                    currentAudioHost = null
                }

                override fun markCancelled(client: AirPlayClient) {
                    client.cancelled = true
                }

                override fun setSessionInactive() {
                    // 注意：这里绝不能 detach BT 控制会话。本方法在每轮配对起步时也会执行，
                    // 而 DiPlay 在 WiFi 隧道就绪前看到 RFCOMM 断开即判 bring-up failed、
                    // closeWirelessStack 拆掉整轮无线栈（Bonjour/热点/AirPlay 服务），把已建立
                    // 甚至正在推流的 AirPlay 会话一起拆掉——「连上约 3 秒即断」循环的根因
                    // （2026-10-16 实测）。BT 退役只在用户终态做，见 disconnect()。
                    BtSessionGate.sessionActive = false
                }
            },
            object : RoundActions<AirPlayClient, VideoSender, AudioSender, CarLifeAudioBridge, Context> {
                override fun beginClient(client: AirPlayClient) {
                    client.beginOrderlyStop()
                }

                override fun stopAutoPlayWatch() {
                    this@SessionController.stopAutoPlayWatch()
                }

                override fun stopSender(sender: VideoSender) {
                    sender.stop()
                }

                override fun quiesceSender(sender: VideoSender) {
                    sender.quiesceForOrderlyStop()
                }

                override fun closeDashboard() {
                    dashboardProjection.getAndSet(null)?.close()
                }

                override fun releaseWifiLock() {
                    StreamingWifiLock.release()
                }

                override fun stopScreenMonitor(context: Context) {
                    ScreenLockMonitor.stop(context)
                }

                override fun setDimmerInactive() {
                    // 暗幕/常亮随会话收掉（本方法在每轮配对起步也会执行，新一轮推流起来后会重新置位）
                    ScreenDimmer.setSessionActive(false)
                }

                override fun restorePhoneScreen(sleepIfCarSide: Boolean) {
                    // 物理屏兜底恢复：崩溃/异常路径若把面板留在 OFF，这里不会让它烂在黑屏里
                    this@SessionController.restorePhoneScreen(sleepIfCarSide)
                }

                override fun stopAudio(audio: AudioSender) {
                    audio.stop()
                }

                override fun stopBridge(bridge: CarLifeAudioBridge) {
                    bridge.stop()
                }

                override fun stopFormalCarLife() {
                    this@SessionController.stopFormalCarLife()
                }

                override fun closeClient(client: AirPlayClient) {
                    client.close()
                }
            },
            beforeRetire = {
                val identity = sessionIdentity()
                commitSessionTransition(SessionEvent.RoundReset(identity), identity)
            },
        )

    private val videoEndedHandling =
        VideoEndedHandling(
            object : VideoEndSlots<VideoSender, Iap2BluetoothClient, CarLifeAudioBridge, Context> {
                override val currentSender: VideoSender?
                    get() = videoSender

                override val outputSender: VideoSender?
                    get() = streamPipeline.outputSender()

                override val nativeBridge: CarLifeAudioBridge?
                    get() = nativeAudioBridge

                override val btClient: Iap2BluetoothClient?
                    get() = bluetoothClient

                override val context: Context?
                    get() = appContext

                override val forceKeyFrames: Int
                    get() = forceKeyFrameCount

                override val requestUi: Int
                    get() = requestUiCount

                override val touches: Int
                    get() = touchLogCount

                override val consumerReleases: Int
                    get() = consumerReleaseCount

                override fun clearCarLifeOutput() {
                    streamPipeline.clearOutput()
                }

                override fun clearNativeBridge() {
                    nativeAudioBridge = null
                }

                override fun setSessionInactive() {
                    BtSessionGate.sessionActive = false
                }

                override fun setDimmerInactive() {
                    ScreenDimmer.setSessionActive(false)
                }

                override fun resetEnvironmentSampleAt() {
                    lastEnvironmentSampleAt = 0L
                }
            },
            object : VideoEndActions<VideoSender, CarLifeSession, Iap2BluetoothClient, CarLifeAudioBridge, Context> {
                override fun log(message: String) {
                    appendLog(message)
                }

                override fun videoEndedTimeline(attempt: String) {
                    val identity = sessionIdentity()
                    commitSessionTransition(
                        SessionEvent.ReceiverEnded(
                            identity = identity,
                            bluetoothActive = bluetoothServer?.isRunning == true || bluetoothClient?.isRunning == true,
                        ),
                        identity,
                    )
                    ConnectionDiagnostics.timeline.videoEnded(attempt)
                }

                override fun mediaEnded(observation: Any?) {
                    @Suppress("UNCHECKED_CAST")
                    ReceiverDetectionRuntime.mediaEnded(observation as? ReceiverObservation)
                }

                override fun stopCarLife(carLife: CarLifeSession) {
                    carLife.stop()
                }

                override fun releaseCarLife(carLife: CarLifeSession) {
                    releaseCarLifeSession(carLife)
                }

                override fun releaseWifiLock() {
                    StreamingWifiLock.release()
                }

                override fun stopScreenMonitor(context: Context) {
                    ScreenLockMonitor.stop(context)
                }

                override fun stopNativeBridge(bridge: CarLifeAudioBridge) {
                    bridge.stop()
                }

                override fun armBluetoothAfterSessionEnd(btClient: Iap2BluetoothClient) {
                    btClient.armAfterSessionEnd()
                }

                override fun restorePhoneScreen(sleepIfCarSide: Boolean) {
                    this@SessionController.restorePhoneScreen(sleepIfCarSide)
                }

                override fun cleanupShellFallbackNetwork() {
                    this@SessionController.cleanupShellFallbackNetwork()
                }

                override fun clearSessionInternetSnapshot(attempt: String?) {
                    this@SessionController.clearSessionInternetSnapshotState(attempt)
                }

                override fun attributeAudioTeardown() {
                    this@SessionController.attributeAudioTeardown()
                }

                override fun recordAutoReconnectOutcome(
                    attempt: String?,
                    peer: String?,
                ): Boolean = this@SessionController.recordAutoReconnectOutcome(attempt, DiagnosticCode.VIDEO_CLOSED, peer)

                override fun disconnect(context: Context) {
                    this@SessionController.disconnect(context, DiagnosticCode.VIDEO_CLOSED)
                }
            },
        )

    /** 会话结束/新周期开始前彻底退役上一代会话（旧管线泄漏会累积编码器/虚拟显示器，最终 dequeueBuffer -19）。 */
    fun retireSession(
        closeClient: Boolean = true,
        preserveScreenSocket: Boolean = false,
    ) {
        roundRetirement.retire(closeClient, preserveScreenSocket)
        // 「强制应用横屏」覆盖的复原**不在这里做**（2026-10-23 奥迪 3315 真机日志定谳）：
        // 本方法在每轮配对起步时也会执行，此时距离上一轮会话结束只有几秒——上一轮的
        // 桌面/地图应用（与新一轮是同一批包）多半还活着；而本会话的应用在 attach 里
        // 随即拉起。resetAll 的 am compat disable 若在此窗口执行，杀掉的正是**新一轮
        // 刚拉起的应用** → 虚拟屏只剩静态壁纸 → 车机收到的画面永远不变 → 不切换
        // CarPlay UI（用户看到「推流中但车机还在原界面」）。
        // 复原只在真实终态执行：disconnect()（用户断开）与推流 onEnded（车机拆链），
        // 两处各自调用 resetAllAsync。新一轮的 applyAll 与旧覆盖幂等（enable 覆盖
        // enable），无需先复原再写入。
    }

    /** 会话已建立且投影就绪、但音频尚未启动时，动态补启（投影授权晚于连接的场景）。 */
    @Synchronized
    fun maybeStartAudioNow(context: Context) {
        if (audioChannelStarter.maybeStartAudioNow(context)) {
            val carLife = projectionControls.currentSource() ?: return
            val scope = attemptRegistry.activeScope() ?: return
            val ctx = appContext ?: return
            if (!MediaPrefs.autoPlayOnConnect(ctx)) return
            appendLog("AUTO-PLAY: 中途开启声音——等待音频桥就绪后补做自动起播")
            armAutoPlayBehavior(carLife, scope)
        }
    }

    /** 启动音频并在成功后补 RECORD；连接、动态补启和仲裁重试三条入口共用。 */
    private fun startAudioAndRecord(
        context: Context,
        client: AirPlayClient,
        secret: ByteArray?,
        host: String?,
        logLine: String,
        recordAfterSetup: Boolean = true,
    ): Boolean = audioChannelStarter.startAudioAndRecord(context, client, secret, host, logLine, recordAfterSetup)

    private fun retryAudioAfterClaimReturned(client: AirPlayClient) {
        audioChannelStarter.retryAudioAfterClaimReturned(client)
    }

    private fun rebuildAudioAfterBorrowReturned(client: AirPlayClient) {
        if (appContext?.let(CompatibilityPrefs::audioRebuildAfterBorrow) != true) {
            appendLog("AUDIO: 车机归还主音频——重建开关未开启，跳过重建")
            return
        }
        appendLog("AUDIO: 车机归还主音频——结束旧音频流并重建")
        audioChannelStarter.rebuildAudioAfterBorrowReturned(client)
    }

    /**
     * 0x5703 到达（拿到车机热点凭据）立即执行——真车 0x4301 的前置条件：
     * 车机在 WiFi 网络上发现手机的 `_carplay-ctrl._tcp`（TXT id=真实蓝牙 MAC）后
     * 主动发 `GET /ctrl-int/1/connect` 邀请，邀请被接受才发 0x4301。
     * 因此这里必须：绑车机 WiFi → 广播 ctrl；晚于 0x4300 则双方互等死锁（Audi 实测）。
     */
    fun onWifiCredentials(wifi: Iap2SenderSession.WifiConfiguration) =
        startWifiCredentialJoin(wifi, sourceLabel = "0x5703", accessoryCredential = true)

    private fun startWifiCredentialJoin(
        wifi: Iap2SenderSession.WifiConfiguration,
        sourceLabel: String,
        accessoryCredential: Boolean,
    ) {
        val advertiser = ctrlAdvertiser ?: return
        // 与旧会话的广播注销串行；注册 mDNS 时保持主控锁可用，允许用户随时重置。
        val pending =
            synchronized(advertiser) {
                if (connectCancelled || !ReceiverDetectionRuntime.isCurrent(wifi.observation)) return
                if (accessoryCredential) activeReceiverObservations.observeAccessoryCredentials(wifi)
                // 会话推流中收到的 0x5703 是冗余凭据（DiPlay 控制器周期重连会重发一轮
                // Phase 1，2026-10-15 实测「连上后自动断开」循环的推手之一）：此时再走绑定
                // 流程会 release+重绑进程网络（扰动正在推流的 socket）、force 重注册 ctrl
                // mDNS（DiPlay 视为手机重新上线、再拉一轮 RFCOMM）。只刷新密码缓存。
                // 发现/配对阶段若本轮已占用可用的 WiFi 绑定，同样不能为冗余凭据重绑网络：
                // 新请求会撤掉正在使用的回调；保持当前绑定与 claim，等本轮失败/取消后再入网。
                val streaming = videoSender?.isRunning == true
                val activeClaimed =
                    !streaming &&
                        attemptRegistry
                            .activeScope()
                            ?.takeIf { it.isActive }
                            ?.let { wifiConnector?.networkFor(it.id) } != null
                if (streaming || activeClaimed) {
                    if (wifi.ssid.isNotBlank() && accessoryCredential) {
                        carWifiState.remember(wifi.ssid, wifi.passphrase)
                        rememberAccessoryWifi(wifi, wifiCacheBinding(wifi.observation))
                    }
                    val reason = if (streaming) "会话推流中" else "本轮已绑定 WiFi"
                    appendLog("$sourceLabel 冗余凭据（$reason）——保持现有 WiFi 绑定与 ctrl 广播不变")
                    return
                }
                val observation = wifi.observation
                // 新回连先交付端点，等旧的 Wi-Fi 交接释放后再入网，避免重绑正在使用的网络。
                if (handoffOwnership.wifiDetached() && !handoffOwnership.owns(observation)) return
                val round = wifiPromptBroker.currentGeneration()
                val sessionRound = connectionSession.roundToken()

                fun cancelled() =
                    connectCancelled ||
                        connectionSession.roundToken() != sessionRound ||
                        wifiPromptBroker.currentGeneration() != round ||
                        !ReceiverDetectionRuntime.isCurrent(wifi.observation)

                val join = CompletableFuture<EarlyWifiJoinResult>()
                val shared =
                    activeReceiverObservations.startCredentialJoin(
                        wifi,
                        join,
                        automaticRetry = appContext?.let(AutoConnectPrefs::enabled) == true,
                        manualConnection = manualWifiRound == sessionRound,
                        isCancelled = ::cancelled,
                        hasLiveBinding = { carWifiJoiner.hasLiveBinding(wifi, wifiCacheBinding(observation)) },
                    )
                if (cancelled() || observation != null && !activeReceiverObservations.isActive(observation)) {
                    join.complete(EarlyWifiJoinResult.STOPPED)
                    return
                }
                val peer = activePeerAddress
                if (observation != null && peer != null && ReceiverDetectionRuntime.binding(peer) == observation.binding) {
                    handoffOwnership.setWifiPeer(observation, peer)
                }
                ui.ssidChanged { wifi.ssid }
                if (wifi.ssid.isNotBlank()) {
                    carWifiState.remember(wifi.ssid, wifi.passphrase)
                    if (accessoryCredential) rememberAccessoryWifi(wifi, wifiCacheBinding(wifi.observation))
                }
                if (shared !== join) {
                    appendLog("WIFI: 同一蓝牙链路重复下发相同热点凭据——沿用已有入网结果")
                    return@synchronized pendingStartSessionEndpoint.get()?.takeIf { it.endpoint.observation == observation }
                }
                if (accessoryCredential) {
                    ConnectionDiagnostics.milestoneCurrent(ConnectionMilestone.WIFI_CREDENTIALS, "source=0x5703")
                    ui.phase(t(R.string.sc_got_credentials))
                    appendLog(">>> 拿到车机热点凭据（0x5703）——立即绑定 WiFi + 广播 _carplay-ctrl")
                } else {
                    appendLog(">>> 使用 $sourceLabel——立即绑定 WiFi + 广播 _carplay-ctrl")
                }
                // ctrl 广播已在 startConnection 时发布（catplay：连接前保持发布能力在线）。
                // 这里登记 SSID 并让注册对齐一次（手机若已手动连在车机热点上、Shizuku 不可用
                // 时这是唯一一次重注册机会）；加入热点后 bindCarWifiAndRegister 还会 force
                // 重注册，把组播落到车机所在网络（真车实测必需）。
                advertiser.ensureForNetwork(wifi.ssid)
                appendLog("CTRL: 广播已在启动连接时发布，此处对齐到热点 ${wifi.ssid}")

                // 绑定与切换统一走自动加入流程：bindCurrentWifi 是「任意 WiFi 即成功」的盲绑，
                // 手机连着公司 WiFi 时会误判已在车机热点（ctrl 广播落在错误网络 → 双方互等死锁），
                // 必须先核对真实 SSID 再决定绑定或切换
                fun canPrompt() = !cancelled() && !handoffOwnership.wifiDetached(wifi.observation)

                autoJoinCarWifi(
                    wifi = wifi,
                    cancelled = ::cancelled,
                    canPrompt = ::canPrompt,
                    targetBinding = wifiCacheBinding(wifi.observation),
                    earlyJoin = join,
                )
                pendingStartSessionEndpoint.get()?.takeIf { observation != null && it.endpoint.observation == observation }
            }
        if (pending != null) {
            val endpoint =
                pending.endpoint.copy(
                    ssid = wifi.ssid,
                    passphrase = wifi.passphrase,
                    channel = wifi.channel,
                    securityType = wifi.securityType,
                    wifiCredentialSource = WifiCredentialSource.ACCESSORY,
                )
            onCarPlayEndpoint(
                endpoint,
                "$sourceLabel 恢复端点",
                claimLease = pending.claimLease,
                round = pending.round,
                credentialsRefreshed = endpointWifiRefreshApplicable(wifi.ssid),
            )
        }
    }

    private val carWifiJoiner =
        CarWifiJoiner<Network, WifiNetworkToken<Network>>(
            link = { wifiConnector },
            state = carWifiState,
            bindingLock = wifiBindLock,
            globalCancelled = { connectCancelled },
            ui =
                object : CarWifiUiPort {
                    override fun phase(hint: String?) {
                        ui.phase(hint)
                    }

                    override fun hint(message: () -> String) {
                        ui.hint(message)
                    }
                },
            text = { id, args -> t(id, *args) },
            askChoice = { prompt, shownToken, isCancelled, awaitLatch ->
                askWifiJoinChoice(
                    spec =
                        DialogSpec(
                            title = prompt.title,
                            message = prompt.message,
                            positive = prompt.positive,
                            negative = prompt.negative,
                        ),
                    shownNetwork = shownToken,
                    isCancelled = isCancelled,
                    awaitLatch = awaitLatch,
                )
            },
            captureToken = ::currentNetworkToken,
            matchesToken = { token, currentNetwork, currentSsid ->
                token.matches(currentNetwork, currentSsid)
            },
            shellReady = ::shellWifiReady,
            shell =
                CarWifiShellPort { command, timeoutMs ->
                    val result = Shell.exec(command, timeoutMs)
                    CarWifiShellResult(result.exitCode, result.output)
                },
            readPreference = { preferredInternetNetwork().toCarWifiPreference() },
            // 只用会话冻结的 effective 模式；Shizuku 实时值仅作为命令能力门控显式传入。
            effectivePreference = { _ -> preferredEffectiveInternetNetwork().toCarWifiPreference() },
            useSystemWifi = { preference, shizukuReady ->
                shizukuReady &&
                    InternetNetworkPolicy.useSystemWifi(
                        preference.toInternetNetwork(),
                        sessionPolicyShizukuReady(),
                    )
            },
            allowExistingSystemWifi = { preference, _ ->
                InternetNetworkPolicy.allowExistingSystemWifi(
                    preference.toInternetNetwork(),
                    sessionPolicyShizukuReady(),
                )
            },
            allowSystemFallback = { preference, shizukuReady ->
                shizukuReady &&
                    InternetNetworkPolicy.allowSystemFallback(
                        preference.toInternetNetwork(),
                        sessionPolicyShizukuReady(),
                    )
            },
            bindVerifiedAndRegister = { ssid, verifiedNetwork, isCancelled, requiredCurrent ->
                bindCarWifiAndRegister(
                    ssid = ssid,
                    verifiedNetwork = verifiedNetwork,
                    isCancelled = isCancelled,
                    requiredCurrent = requiredCurrent,
                )
            },
            useTemporarySilentWifi = { preference, shizukuReady ->
                shizukuReady &&
                    InternetNetworkPolicy.useTemporarySilentWifi(
                        preference.toInternetNetwork(),
                        sessionPolicyShizukuReady(),
                        temporaryWifiJoinEnabledForSession(),
                    )
            },
            temporaryWifiJoin = { ssid, passphrase, securityType, channel ->
                val context = appContext
                if (context == null) {
                    CarWifiTemporaryJoinResult.Unavailable("no_context")
                } else {
                    CarInputClient
                        .connectTemporaryWifi(context, ssid, passphrase, securityType, channel)
                        .toTemporaryJoinResult()
                }
            },
            temporaryWifiForget = { netId ->
                val outcome =
                    appContext?.let { context -> CarInputClient.forgetTemporaryWifi(context, netId) }
                        ?: TemporaryWifiForgetOutcome.UNAVAILABLE
                when (outcome) {
                    TemporaryWifiForgetOutcome.FORGOTTEN -> CarWifiTemporaryForgetResult.FORGOTTEN
                    TemporaryWifiForgetOutcome.NOT_OWNED -> CarWifiTemporaryForgetResult.REJECTED_NOT_OWNED
                    TemporaryWifiForgetOutcome.NOT_OWNED_UNVERIFIED ->
                        CarWifiTemporaryForgetResult.NOT_OWNED_UNVERIFIED

                    TemporaryWifiForgetOutcome.UNAVAILABLE -> CarWifiTemporaryForgetResult.UNAVAILABLE
                    TemporaryWifiForgetOutcome.SERVICE_RESTARTED -> CarWifiTemporaryForgetResult.SERVICE_RESTARTED
                }
            },
            releaseTemporaryWifiTracking = { netId ->
                CarInputClient.releaseTemporaryWifiTracking(netId)
            },
            bindVerifiedWithKeepAlive = { ssid, verifiedNetwork, isCancelled, requiredCurrent ->
                bindCarWifiAndRegister(
                    ssid = ssid,
                    verifiedNetwork = verifiedNetwork,
                    isCancelled = isCancelled,
                    requiredCurrent = requiredCurrent,
                    keepAlive = true,
                )
            },
            verifiedNetworkFor = ::verifiedWifiNetworkFor,
            reannounce = { ssid, force, network ->
                ctrlAdvertiser?.ensureForNetwork(ssid, force = force, network = network)
            },
            background = { name, block -> Bg.run(name, block) },
            uptimeMillis = { android.os.SystemClock.uptimeMillis() },
            sleep = { millis -> sessionCancelSignal.sleep(millis) },
            awaitLatch = { latch, millis -> sessionCancelSignal.await(latch, millis) },
            openWlanSettings = ::openWlanSettings,
            openWifiIdentitySettings = ::openWifiIdentitySettings,
            copyHotspotPsk = ::copyHotspotPsk,
            userChoicePending = wifiChoiceVisibility::pending,
            log = ::appendLog,
            invitedWifiLabel = INVITED_WIFI_LABEL,
            forceWpa3LongName = ::forceWpa3ForLongNameJoinEnabled,
        )

    /** 手动车型预设开启时，长名 `Smartphone_connect_*` 热点强制使用 WPA3-SAE。 */
    private fun forceWpa3ForLongNameJoinEnabled(): Boolean = ReceiverCompatibility.resolve(ReceiverProfile.Signals()).forceWpa3ForLongName

    private fun InternetNetwork.toCarWifiPreference(): CarWifiInternetPreference =
        when (this) {
            InternetNetwork.AUTO -> CarWifiInternetPreference.AUTO
            InternetNetwork.PHONE -> CarWifiInternetPreference.PHONE
            InternetNetwork.CAR -> CarWifiInternetPreference.CAR
        }

    private fun CarWifiInternetPreference.toInternetNetwork(): InternetNetwork =
        when (this) {
            CarWifiInternetPreference.AUTO -> InternetNetwork.AUTO
            CarWifiInternetPreference.PHONE -> InternetNetwork.PHONE
            CarWifiInternetPreference.CAR -> InternetNetwork.CAR
        }

    private fun TemporaryWifiJoinOutcome.toTemporaryJoinResult(): CarWifiTemporaryJoinResult =
        when (this) {
            is TemporaryWifiJoinOutcome.Created -> CarWifiTemporaryJoinResult.Created(netId)
            is TemporaryWifiJoinOutcome.Existing -> CarWifiTemporaryJoinResult.Existing(netId, noInternetAccessExpected)
            is TemporaryWifiJoinOutcome.Failed -> CarWifiTemporaryJoinResult.Failed(reason, cleanupNetId)
            is TemporaryWifiJoinOutcome.Unavailable -> CarWifiTemporaryJoinResult.Unavailable(reason, cleanupNetId)
        }

    /** 校对真实 WiFi 并加入车机热点（Phase 2c-2 委托给 [carWifiJoiner]）。 */
    private fun autoJoinCarWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        cancelled: () -> Boolean,
        canPrompt: () -> Boolean,
        targetBinding: String?,
        earlyJoin: CompletableFuture<EarlyWifiJoinResult>,
    ) {
        carWifiJoiner.autoJoinCarWifi(wifi, cancelled, canPrompt, targetBinding, earlyJoin = earlyJoin)
    }

    /** 端点先于 0x5703 到达（或上一轮换网失败）时的入网入口，遵循「互联网网络」偏好。 */
    private fun joinCarWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        shellReady: Boolean,
    ): CarWifiLink.JoinResult<Network> = carWifiJoiner.joinCarWifi(wifi, shellReady)

    /** 会话开始时冻结不可变的 raw/effective/Shizuku/实验开关快照；teardown 时按 session token 清除。 */
    private val sessionInternetSnapshotStore =
        SessionInternetSnapshotStore(
            storedPreference = { appContext?.let(InternetNetworkPrefs::get) ?: InternetNetworkPrefs.DEFAULT },
            storedTemporaryWifiJoin = { CompatibilityPrefs.temporaryWifiJoinRuntime },
            liveShizukuReady = { shellWifiReady() },
        )

    private fun preferredInternetNetwork(): InternetNetwork = sessionInternetSnapshotStore.rawPreference()

    private fun preferredEffectiveInternetNetwork(): InternetNetwork = sessionInternetSnapshotStore.effectivePreference()

    /** 策略冻结位：会话中固定为开始时的 Shizuku 就绪状态；实时 shellWifiReady 仅作显式能力门控。 */
    private fun sessionPolicyShizukuReady(): Boolean = sessionInternetSnapshotStore.policyShizukuReady()

    /** 实验开关在会话开始时冻结；会话中切换只影响下次连接。 */
    private fun temporaryWifiJoinEnabledForSession(): Boolean = sessionInternetSnapshotStore.temporaryWifiJoinEnabled()

    internal fun currentSessionEffectiveInternetNetwork(): InternetNetwork = preferredEffectiveInternetNetwork()

    private fun clearSessionInternetSnapshotState(sessionToken: String? = null) {
        if (sessionToken == null) {
            sessionInternetSnapshotStore.clearCurrent()
        } else {
            sessionInternetSnapshotStore.clearForSession(sessionToken)
        }
    }

    internal fun projectionInternetStatus(context: Context): ProjectionInternetStatus {
        val raw = preferredInternetNetwork()
        val effective = preferredEffectiveInternetNetwork()
        val ready = sessionPolicyShizukuReady()
        return ProjectionInternetStatus.read(
            context = context,
            preference = raw,
            projection = wifiConnector?.currentNetwork,
            carSsid = boundCarSsid,
            shizukuReady = ready,
            effectivePreference = effective,
        )
    }

    /**
     * 旧 SSID 级会话末清理通道（`disconnect` 与推流 onEnded 共用）。`connect-network` 路径已改为
     * 按新建 netId 登记（[CarWifiJoiner.cleanupOwnedNetworksAtSessionEnd]，issue #312），因此当前
     * 生产代码不再写入它；字段保留为 [CarWifiState] 门面契约与未知写入方的兜底，SSID 级删除
     * 无法区分用户保存的网络，不得恢复为新路径的登记方式。
     */
    private var shellFallbackCleanupSsid: String?
        get() = carWifiState.shellFallbackCleanupSsid
        set(value) {
            carWifiState.shellFallbackCleanupSsid = value
        }

    /** 绑定当前已连接的 WiFi 并短等绑定完成（兜底路径共用）。返回绑定的网络或 null。 */
    private fun bindExistingCarWifi(
        connector: CarWifiLink<Network>,
        ssid: String,
        verifySsid: Boolean = true,
    ): Network? = carWifiJoiner.bindExistingCarWifi(connector, ssid, verifySsid)

    /**
     * 本轮会话是否以手机流量优先（PHONE）的冻结有效模式运行。会话开始时写入；会话末清理建议
     * 必须按这个值判定，而不是按可能已变化的实时偏好（issue #312）。不是会话级冻结值本身，
     * 因为 [sessionInternetSnapshotStore] 在 [disconnect] 早期就被清除。
     */
    private val phoneModeSession = AtomicBoolean(false)

    /** 会话终态清理 shell 兜底存的系统网络（[disconnect] 与推流 onEnded 共用）。 */
    private fun cleanupShellFallbackNetwork() {
        // 手机流量优先：清除本应用提交的持久 MAC 建议，避免跨会话自动加入车机热点（issue #312）。
        // 建议的移除是系统侧副作用，与是否走 owned netId 清理/SSID 兜底无关，两者都要先做。
        // 同步执行：本方法在 teardown 后台线程运行，且新会话要等 teardown 完成才启动，
        // 异步清理可能误删新会话刚提交的建议。
        if (phoneModeSession.compareAndSet(true, false)) {
            wifiConnector?.clearPhoneModeCarPlayNetworkSuggestions()
        }
        if (carWifiJoiner.usesOwnedNetworkCleanup()) {
            // C2-3 实验：只按本进程登记的 netId 清理，不再按 SSID 删除。
            shellFallbackCleanupSsid = null
            Bg.run("wifi-owned-cleanup") { carWifiJoiner.cleanupOwnedNetworksAtSessionEnd() }
            return
        }
        val ssid = shellFallbackCleanupSsid ?: return
        shellFallbackCleanupSsid = null
        Bg.run("wifi-fallback-cleanup") {
            val r = Shell.exec("cmd wifi forget-network ${shellQuote(ssid)}", 5_000L)
            appendLog(
                "WIFI: 会话末清除 shell 兜底保存的 \"$ssid\" ok=" + r.ok +
                    (if (!r.ok) "（请到 系统设置>WLAN 手动删除）" else ""),
            )
        }
    }

    /** Shizuku 就绪才可跑 `cmd wifi`（与其它 shell 调用同一守卫）。 */
    private fun shellWifiReady(): Boolean = appContext?.let { ShizukuGate.state(it) == ShizukuGate.State.READY } == true

    /** 静默路径与应用专属网络都失败：让用户重试或转手动连接。 */
    private fun promptSpecifierFailed(
        wifi: Iap2SenderSession.WifiConfiguration,
        shellReady: Boolean,
        isCancelled: () -> Boolean = { connectCancelled },
    ) {
        carWifiJoiner.promptSpecifierFailed(wifi, shellReady, isCancelled)
    }

    /**
     * 绑定**已核验**的车机 WiFi 网络并重注册 ctrl 广播；绑定失败给出指引。
     *
     * 只接受调用方核验过的 [verifiedNetwork] 句柄：没有句柄时返回 false，绝不发起
     * 不带 specifier 的通配 `requestNetwork`——两张 Wi-Fi 并存时回调可能先绑另一张，
     * 随后却把车机 SSID 记到它上面，AirPlay 就走了错网络。需要用户确认的场景由
     * `CarWifiJoiner` 的确认/手动等待路径负责。
     *
     * 绑定动作用 [wifiBindLock] 串行化：auto-join 线程与端点交接线程都可能触发，
     * 并发绑定会互相 release（解绑瞬间 mDNS 广播直接失效）。
     *
     * 等待窗口 [WIFI_BIND_WAIT_S] 必须够长：旧版通配 `requestNetwork(WIFI)` 的
     * onAvailable 在「手机还没连上任何 WiFi、用户正在系统设置里手动加入热点」时，
     * 要等到真正关联+DCHP 完成才回调。旧值 5s 在奥迪实测中是致命竞态——20:02:09.352
     * 判定「不在热点」放弃整轮会话，20:02:09.467（**116ms 后**）onAvailable 就到了并
     * 绑定成功；用户被迫多等一轮 BT 重连（+13s）。宁可可中断地多等，也不要假失败。
     *
     * @return 进程网络是否绑定成功
     */
    private fun bindCarWifiAndRegister(
        ssid: String,
        verifiedNetwork: Network? = null,
        isCancelled: () -> Boolean = { connectCancelled },
        requiredCurrent: Network? = null,
        keepAlive: Boolean = false,
    ): Boolean {
        // 仅临时静默入网路径显式要求 keepAlive；且必须同时满足实验开启 + 本轮冻结有效模式 PHONE
        // + 会话开始时 Shizuku 就绪。普通 suggestion/specifier 回退路径绝不附带保活请求。
        val keepAliveRequested =
            keepAlive &&
                temporaryWifiJoinEnabledForSession() &&
                preferredEffectiveInternetNetwork() == InternetNetwork.PHONE &&
                sessionPolicyShizukuReady()
        var cleanup = AutoCloseable { if (keepAliveRequested) wifiConnector?.release() }
        val eligible = wifiConnector?.takeIf { it.canBindVerifiedNetwork(verifiedNetwork) }
        val bound =
            wifiHandoffGuard.bind(
                isCancelled = isCancelled,
                connect = {
                    val connector = eligible ?: return@bind false
                    if (connector !== wifiConnector || !connector.canBindVerifiedNetwork(verifiedNetwork)) return@bind false
                    val current = connector.reusableNetwork
                    when (
                        val plan =
                            WifiBindPlan.decide(
                                ssid = ssid,
                                boundSsid = boundCarSsid,
                                verifiedNetwork = verifiedNetwork,
                                currentNetwork = current,
                                requiredCurrent = requiredCurrent,
                            )
                    ) {
                        WifiBindPlan.Decision.AlreadyBound -> {
                            if (keepAliveRequested) {
                                val ensured = connector.ensureVerifiedKeepAlive()
                                appendLog("NETWORK: 已绑定网络再次确认保活请求 keepAlive=$ensured")
                                if (!ensured) {
                                    appendLog("WIFI: 活跃保活请求未能重新确认（keepAlive=false）")
                                }
                            }
                            true
                        }

                        is WifiBindPlan.Decision.BindVerified -> {
                            val ok =
                                connector.bindVerifiedNetwork(plan.network, ssid, keepAlive = keepAliveRequested) {
                                    cleanup = it
                                }
                            if (ok) boundCarSsid = ssid
                            ok
                        }
                        WifiBindPlan.Decision.NeedsConfirmation -> {
                            // 绝不回退为不带 specifier 的通配 requestNetwork：两张 Wi-Fi 并存
                            // 时回调可能先把另一张交给进程，随后却把车机 SSID 记到它上面。
                            appendLog("WIFI: 没有核验过的 \"$ssid\" Network 句柄——不发起通配绑定请求")
                            false
                        }
                        WifiBindPlan.Decision.Rejected -> false
                    }
                },
                release = { cleanup.close() },
                onBound = {
                    ui.phase(t(R.string.sc_joined))
                    val network = wifiConnector?.currentNetwork ?: return@bind
                    if (isCancelled()) return@bind
                    ctrlAdvertiser?.ensureForNetwork(ssid, force = true, network = network)
                    appendLog(">>> WiFi 已绑定车机热点，ctrl 广播已重新注册，等待车机 ctrl 邀请（随后才回 0x4301）")
                },
            )
        if (!bound && !isCancelled()) {
            ui.phase(t(R.string.sc_bind_channel_failed, ssid))
            appendLog(
                ">>> 等待 ${WIFI_BIND_WAIT_S}s 仍未拿到 \"$ssid\" 的 WiFi 网络句柄——" +
                    "请确认 WLAN 已连上该热点后重新连接",
            )
        }
        return bound
    }

    /**
     * 弹窗询问用户（阻塞调用线程直到选择/关闭/90 秒超时）：
     * 按钮和用户关闭分别传递，null 只表示无人应答或等待已失效。
     *
     * 同一轮里相同问题只有在**同一张网络**上才复用答案：`shownNetwork` 是弹窗展示时
     * 采样的网络快照，手机换网后不会复用它，也不会并入正为旧网络展示的弹窗
     * （见 [WifiPromptBroker]）。`null` = 调用方没有网络快照，此问题不合并。
     *
     * 取消或轮次变化时立即返回 null，并且不再为新网络补弹旧轮次的框。
     *
     * [isCancelled] 必须是本轮的有效性判定（通常含 [connectCancelled] 与交接所有权）：
     * 车机拆链后等待要立刻退出。broker 只负责停止等待，**不会**关掉已显示的
     * AlertDialog，因此提前退出时还要按 requestId 撤框，否则用户会看到一个点了也
     * 没用的框（见 [dialogDismissSink]）。
     */
    private fun askWifiJoinChoice(
        spec: DialogSpec,
        shownNetwork: WifiNetworkToken<Network>? = null,
        isCancelled: () -> Boolean = { connectCancelled },
        awaitLatch: (CountDownLatch, Long) -> Boolean = { latch, millis -> sessionCancelSignal.await(latch, millis) },
    ): WifiPromptAnswer? {
        val round = wifiPromptBroker.currentGeneration()

        fun expired(): Boolean =
            isCancelled() ||
                sessionCancelSignal.isCancelled ||
                wifiPromptBroker.currentGeneration() != round
        // 旧请求可能正为另一张网络展示：等它收尾后重新提问，而不是把不匹配的答案
        // 当成用户拒绝（那会让一次本可完成的交接直接失败）。
        repeat(CarWifiJoiner.CONFIRM_CURRENT_MAX_ATTEMPTS) {
            if (expired()) return null
            when (val claim = wifiPromptBroker.claim(spec, shownNetwork)) {
                is WifiPromptBroker.Claim.Answered -> return claim.answer

                is WifiPromptBroker.Claim.Follower -> {
                    val answer =
                        wifiPromptBroker.await(claim.future, JOIN_DIALOG_TIMEOUT_S * 1_000, ::expired, awaitLatch)
                    // 只有本请求真的被取消/跨轮才放弃；否则为当前网络重新提问。
                    if (claim.matches) return answer
                    if (expired()) return null
                    return@repeat
                }

                is WifiPromptBroker.Claim.Owner -> {
                    // 本次询问的标识：提前退出时按它撤掉对应的那个弹窗。
                    val requestId = dialogRequestIds.incrementAndGet()
                    val answered =
                        java.util.concurrent.atomic
                            .AtomicBoolean(false)

                    fun finish(answer: WifiPromptAnswer?) {
                        if (answered.compareAndSet(false, true)) {
                            wifiPromptBroker.finish(claim, answer, cache = answer != null)
                        }
                    }
                    val request = spec.copy(requestId = requestId, onUserDismiss = { finish(WifiPromptAnswer.DISMISSED) })
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        if (claim.future.isDone || expired()) return@post
                        val handled =
                            ui.ask(request) { result ->
                                finish(WifiPromptAnswer.fromButton(result))
                            }
                        if (!handled) {
                            // 无 UI 宿主（Activity 销毁窗口）：宁可中止也不默认替用户决定加入
                            wifiPromptBroker.finish(claim, null, cache = false)
                            return@post
                        }
                    }
                    try {
                        val answer =
                            wifiPromptBroker.await(claim.future, JOIN_DIALOG_TIMEOUT_S * 1_000, ::expired, awaitLatch)
                        if (!claim.future.isDone) wifiPromptBroker.timeout(claim)
                        return answer
                    } finally {
                        // 提前退出（取消/跨轮/超时）时撤掉仍显示的弹窗；已应答时是无害 no-op
                        // （UI 侧按 requestId 只关对应那一个）。
                        if (!answered.get()) runCatching { ui.dismiss(requestId) }
                    }
                }
            }
        }
        return null
    }

    private fun openWifiIdentitySettings() {
        val context = appContext ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { context.startActivity(WifiConnectionPermissions.identitySettingsIntent(context)) }
                .onFailure { appendLog("WIFI: 无法打开位置设置，请在应用权限中开启精确位置并检查位置服务") }
        }
    }

    private fun openWlanSettings() {
        appContext?.let { ctx ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    ctx.startActivity(
                        android.content
                            .Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
        }
    }

    /** 热点密码复制到剪贴板（手动到 WLAN 页连接时粘贴），并提示用户。 */
    private fun copyHotspotPsk(passphrase: String) {
        appContext?.let { ctx ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    val cm =
                        ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                    cm.setPrimaryClip(
                        android.content.ClipData.newPlainText("carplay-wifi", passphrase),
                    )
                    ui.hint { t(R.string.sc_psk_copied, passphrase.length) }
                }
            }
        }
    }

    /** 当前 Wi-Fi SSID：优先系统 API（有定位权限时），否则用 Shizuku 的 shell 状态。 */
    private fun liveWifiSsid(): String? = carWifiJoiner.liveWifiSsid()

    /** 日志只记录可读性，不输出可能包含引号而绕过 redactor 的 SSID 原文。 */
    private fun wifiForLog(
        ssid: String?,
        unknown: String = "SSID 不可读",
    ): String = carWifiJoiner.wifiForLog(ssid, unknown)

    private fun liveWifiMatches(ssid: String): Boolean? = carWifiJoiner.liveWifiMatches(ssid)

    /**
     * 目标 SSID 对应的、可安全绑定的 `Network` 句柄。
     *
     * 有定位权限时优先用 [WifiCarPlayConnector.verifiedWifiNetwork]（同一回调里核验句柄与 SSID）。
     * Android 13+ 本应用只申请 `NEARBY_WIFI_DEVICES`，没有定位权限时该方法恒为 null——
     * 此时若 Shizuku 读到的站端 SSID 与目标一致、且系统只有这一张 Wi-Fi，
     * 唯一性已经成立，不必再弹「使用当前 Wi-Fi？」。句柄与 SSID 是两次系统查询，
     * 必须连续两次采样都成立且句柄相同才采信（见 [VerifiedWifiSelection.confirmed]），
     * 否则手机恰在两次查询之间换网就会把 A 的句柄贴成 B。两张及以上并存或采样不一致时
     * 仍返回 null，交给用户确认，绝不猜网络。
     */
    private fun verifiedWifiNetworkFor(ssid: String): Network? {
        val connector = wifiConnector ?: return null
        connector.verifiedWifiNetwork(ssid)?.let { return it }

        fun sample() =
            VerifiedWifiSelection.Sample(
                network = connector.singleWifiNetwork(),
                ssid = liveWifiSsid(),
            )
        return VerifiedWifiSelection.confirmed(ssid, sample(), sample())
    }

    /** 单引号包裹的 POSIX shell 字面量（SSID/密码可能含空格与特殊字符）。 */
    private fun shellQuote(s: String): String = carWifiJoiner.shellQuote(s)

    /**
     * 断开当前任一路径的 iAP2 控制会话。
     *
     * [eaStopReason] 非空 = 本轮控制会话到此结束，先发 0xEA01 收掉 EA 会话再关；
     * null = 复现「BT 控制已结束」状态（DiPlay 只在此状态应答 RTSP），保持原有立即关闭。
     */
    private fun detachActiveBtSessions(eaStopReason: String?) {
        bluetoothServer?.detachCurrentSession(eaStopReason)
        bluetoothClient?.detachCurrentSession(eaStopReason)
    }

    private class RetiringAirPlayClient(
        private val client: AirPlayClient,
    ) : RetiringClient {
        private val epoch = client.connectionGeneration
        private val identity = client.controlIdentity
        override val sessionActive: Boolean get() = client.connectionGeneration == epoch && client.sessionActive

        override fun stopLikeIphone(): Boolean = client.stopLikeIphone(epoch) { clearActiveSessionMarker(identity) }

        override fun teardownSession() {
            client.teardownSession(epoch) { clearActiveSessionMarker(identity) }
        }

        override fun close() {
            client.closeIfCurrent(epoch)
        }
    }

    /**
     * 等车机 ctrl 邀请（`GET /ctrl-int/1/connect`）——catplay 的连接触发点。
     *
     * 邀请意味着「车机已在 WiFi 上发现我们，且已把 AirPlay 端口打开」，此时连
     * AirPlay 才不会被 Connection refused。无邀请时可在发现 `_airplay._tcp` 后走直连；
     * 通用路径会先给公告及重公告留出宽限期。
     *
     * @return true = 收到邀请 / 已发现端点；false = 等待窗口耗尽
     */
    private fun awaitCtrlInvite(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        timeoutMillis: Long,
        isCancelled: () -> Boolean = { connectCancelled },
        sleep: (Long) -> Unit = sessionCancelSignal::sleep,
    ): Boolean {
        val signals =
            endpoint.receiverSignals.copy(
                features = endpoint.advertisedFeatures,
                srcvers = endpoint.sourceVersion,
            )
        val requireInvite = {
            val observedVersion =
                endpointBrowser
                    ?.awaitEndpoint(0)
                    ?.attributes
                    ?.get("srcvers")
                    ?.toString(Charsets.UTF_8)
                    ?.trimEnd('\u0000')
            ReceiverCompatibility.requiresCtrlInviteBeforeMdnsFallback(signals, observedVersion)
        }
        return endpointResolver.awaitCtrlInvite(
            endpoint,
            timeoutMillis,
            isCancelled = isCancelled,
            requireInviteBeforeMdnsFallback = requireInvite,
            lateInviteTimeoutMillis = 22_000L,
            sleep = sleep,
        )
    }

    // ---- 以下方法体自 MainActivity 原样迁入（会话逻辑不依赖 Activity）----

    private fun createAudioChannelStarter() =
        AudioChannelStarter(
            session =
                object : AudioSessionPort<AirPlayClient, Context, AudioSender, CarLifeAudioBridge> {
                    override val currentClient get() = this@SessionController.currentClient
                    override val context get() = appContext
                    override val secret get() = currentSharedSecret
                    override val host get() = currentAudioHost
                    override val enabled get() = audioEnabledForSession
                    override val preferCompat get() = audioPreferCompat || appContext?.let(CompatibilityPrefs::audioForcePcm) == true
                    override var sender: AudioSender?
                        get() = audioSender
                        set(value) {
                            audioSender = value
                        }
                    override var bridge: CarLifeAudioBridge?
                        get() = nativeAudioBridge
                        set(value) {
                            nativeAudioBridge = value
                        }

                    override fun baselineAllowed() = audioBaselineAllowed()

                    override fun <T> withControllerLock(block: () -> T): T = synchronized(this@SessionController) { block() }
                },
            clients =
                object : AudioClientPort<AirPlayClient> {
                    override fun generation(client: AirPlayClient) = client.connectionGeneration

                    override fun isConnectionCurrent(
                        client: AirPlayClient,
                        generation: Long,
                    ) = client.isConnectionCurrent(generation)

                    override fun isSessionActive(client: AirPlayClient) = client.sessionActive

                    override fun isStopping(client: AirPlayClient) = client.sessionStopping

                    override fun onMediaActive(
                        client: AirPlayClient,
                        generation: Long,
                    ) = client.recordMediaStreamActive(expectedEpoch = generation, clearSuspended = false)

                    override fun receiverIdentity(client: AirPlayClient) = client.receiverIdentity()

                    override fun preferMediaPcm48(client: AirPlayClient) = client.stagedReceiverCompatibility().preferMediaPcm48

                    override fun candidates(
                        client: AirPlayClient,
                        preferCompat: Boolean,
                        allowBaseline: Boolean,
                    ) = client.audioCandidates(preferCompat = preferCompat, allowBaseline = allowBaseline)

                    override fun claim(
                        client: AirPlayClient,
                        generation: Long,
                    ): AudioClaim {
                        val claim = client.claimMainAudioForStreaming(generation)
                        return AudioClaim(claim.note, claim.claimed, claim.announced)
                    }

                    override fun phoneOwnsAudio(client: AirPlayClient) = client.modes.phoneOwnsAudio

                    override fun setup(
                        client: AirPlayClient,
                        secret: ByteArray,
                        profile: AudioProfile,
                        tuning: AudioTuning,
                        expectedEpoch: Long,
                    ): AudioSetup? =
                        client.runAudioStream(secret, profile, tuning, expectedEpoch = expectedEpoch)?.let {
                            AudioSetup(it.streamConnectionId, it.dataPort, it.controlPort, it.streamKey, it.sampleRate)
                        }

                    override fun record(client: AirPlayClient) = client.record()

                    override fun socketLease(client: AirPlayClient): SocketLease? = client.socketLease
                },
            source =
                object : AudioSourcePort<Context, android.media.projection.MediaProjection, AudioSender, CarLifeAudioBridge> {
                    override fun projection() = CarPlayService.mediaProjection

                    override fun nativeAvailable(context: Context) =
                        sessionVideoSource == VideoSource.CAR_WITH && CarLifeLauncher.isAvailable(context)

                    override fun applicationContext(context: Context): Context = context.applicationContext

                    override fun isRunning(sender: AudioSender) = sender.isRunning

                    override fun createSender(
                        spec: AudioSenderSpec,
                        context: Context,
                        log: (String) -> Unit,
                        onPacketSent: () -> Unit,
                    ): AudioSender {
                        val dashboard = sessionVideoSource == VideoSource.DASHBOARD
                        val peer = currentClient?.currentEndpoint?.peerAddress ?: activePeerAddress
                        val guard = peer?.takeIf { dashboard }?.let { DashboardA2dpGuard(context, it, log) }
                        return AudioSender(
                            host = spec.host,
                            dataPort = spec.dataPort,
                            streamKey = spec.streamKey,
                            log = log,
                            context = context,
                            sampleRate = spec.sampleRate,
                            codec = spec.codec,
                            streamType = spec.streamType,
                            adtsFrames = spec.adtsFrames,
                            controlPort = spec.controlPort,
                            bufferExternalPcm = spec.bufferExternalPcm,
                            onPacketSent = onPacketSent,
                            mapAudioUids = if (dashboard) DashboardMaps.installedUids(context) else intArrayOf(),
                            navigationDucking = if (dashboard) AudioDuckingPrefs.config(context) else null,
                            onCaptureStarting = guard?.let { it::start },
                            onStopped = guard?.let { it::close },
                            socketLease = spec.socketLease,
                        )
                    }

                    override fun createBridge(
                        sender: AudioSender,
                        sampleRate: Int,
                        context: Context,
                        log: (String) -> Unit,
                    ): CarLifeAudioBridge = CarLifeAudioBridge(sender, sampleRate, AudioDuckingPrefs.config(context), log)

                    override fun startCapture(
                        sender: AudioSender,
                        projection: android.media.projection.MediaProjection,
                    ) = sender.start(projection)

                    override fun startExternal(sender: AudioSender) = sender.startExternalSource()

                    override fun startBridge(bridge: CarLifeAudioBridge) {
                        appContext?.let { bridge.initializeMusicAttenuationDb(AudioDuckingPrefs.musicAttenuationDb(it).toFloat()) }
                        bridge.start()
                    }

                    override fun stopSender(sender: AudioSender) = sender.stop()

                    override fun stopBridge(bridge: CarLifeAudioBridge) = bridge.stop()
                },
            memory =
                object : AudioStartMemory<Context> {
                    override fun load(
                        context: Context,
                        identity: String,
                    ) = AudioProfileMemory.load(context, identity)

                    override fun reset(
                        context: Context,
                        identity: String,
                    ) = AudioProfileMemory.reset(context, identity)

                    override fun recordRejected(
                        context: Context,
                        identity: String,
                        key: String,
                        allCandidates: Set<String>,
                        markExhausted: Boolean,
                    ) = AudioProfileMemory.recordRejected(context, identity, key, allCandidates, markExhausted)
                },
            detection =
                object : AudioDetectionPort<AirPlayClient> {
                    override fun collecting(client: AirPlayClient) = ReceiverDetectionRuntime.collecting(client.currentEndpoint.observation)

                    override fun preferredAudio(client: AirPlayClient) =
                        ReceiverDetectionRuntime.preferredAudio(client.currentEndpoint.observation, client.capabilityDigest)

                    override fun audioSelected(
                        client: AirPlayClient,
                        key: String,
                    ) = ReceiverDetectionRuntime.audioSelected(client.currentEndpoint.observation, key)
                },
            diagnostics =
                object : AudioStartDiagnostics {
                    override fun currentAttemptId() = ConnectionDiagnostics.timeline.snapshot()?.id

                    override fun note(
                        attempt: String,
                        line: String,
                    ) = ConnectionDiagnostics.timeline.note(attempt, line)

                    override fun audioPacket(attempt: String) = ConnectionDiagnostics.timeline.audioPacket(attempt)
                },
            active = audioChannelState,
            nowMs = { SystemClock.uptimeMillis() },
            log = ::appendLog,
        )

    /**
     * 音频通道（手机 → 车机，RTP over UDP）：SETUP type=100 协商 → 播放捕获 → ChaCha 封包推流。
     *
     * 依赖 MediaProjection（AudioPlaybackCapture 的授权来源），且需用户在「启动连接」
     * 弹窗中选择「开启声音」——音视频同时推流显著增加负载（实测会卡顿/断连）。
     *
     * @return 音频通道是否真正启动
     */
    fun startAudioChannel(
        context: Context,
        client: AirPlayClient,
        sharedSecret: ByteArray?,
        host: String?,
    ): Boolean = audioChannelStarter.startAudioChannel(context, client, sharedSecret, host)

    /**
     * 会话结束时的**音频拆链归因**（2026-10-19 Honda HFT / Alpine 实测新增）。
     *
     * 现象：选了「视频+音频」后会话能建立、视频也正常，但音频起流约 6s 后车机把整条
     * AirPlay 会话拆掉（`EVENT: 读取结束 - Connection reset`），只推视频则稳定。
     * 车机侧不会告诉我们「哪一档音频不兼容」，只能用存活时间反推：
     *  - 音频起流后**没跑满** [AUDIO_PROFILE_PROBE_MS] 就整链被拆 → 判该档位不兼容，
     *    记入本车机名单（全部档位都被判死则置 disabled，下次直接只推视频）；
     *  - 跑满了 → 记为该档位可用，下次连接直接首选。
     *
     * 注意只在「确实起过音频」时归因；纯视频会话结束不做任何记忆改写。
     */
    private fun attributeAudioTeardown() {
        audioTeardown.attribute()
    }

    private fun clearActiveAudioState() {
        audioChannelState.clear()
    }

    /** 界面提示文案（阶段提示、Snackbar、确认弹窗；随界面语言）。日志仍写中文。 */

    /**
     * 当前网络的快照：Network 句柄 + 可读 SSID。弹窗答案只能在**同一张网络**上复用
     * （见 [WifiPromptBroker]）；两者都读不到时返回 null——此时不合并、不缓存答案。
     */
    private fun currentNetworkToken(): WifiNetworkToken<Network>? =
        WifiNetworkToken(wifiConnector?.currentWifiNetwork(), liveWifiSsid()).takeIf { it.hasIdentity }

    private fun t(
        @StringRes id: Int,
        vararg args: Any,
    ): String = appContext?.let { AppLanguage.localized(it).getString(id, *args) }.orEmpty()

    private fun audioBaselineAllowed(): Boolean = usbMediaEndpoint != null || appContext?.let(CompatibilityPrefs::audioBaseline) == true

    /** 该车机上「所有可能用到的档位键」——用于判断是否已全部试穿。 */
    private fun audioCandidateKeys(identity: String): Set<String> = audioChannelStarter.audioCandidateKeys(identity)

    /**
     * modesChanged 资源重申调度（MIB3 控制会话完成事件驱动）。
     *
     * 绝对时刻、burst 后等待与取消门禁都在 [ScreenOwnership] 内；AADisplay r17 时序证据随实现保留。
     */
    private fun scheduleModesReclaim(client: AirPlayClient) = screenOwnership.scheduleModesReclaim(client)

    private fun discoveredEndpoint(info: android.net.nsd.NsdServiceInfo): DiscoveredEndpoint =
        object : DiscoveredEndpoint {
            override val hostAddress: String?
                get() = info.host?.hostAddress
            override val port: Int
                get() = info.port

            override fun txtBytes(key: String): ByteArray? = info.attributes[key]
        }

    private val endpointResolver =
        EndpointResolver(
            uptimeMillis = { android.os.SystemClock.uptimeMillis() },
            sleepMillis = { millis -> sessionCancelSignal.sleep(millis) },
            isConnectCancelled = { connectCancelled },
            captureInviteView = {
                val advertiser = ctrlAdvertiser
                advertiser?.let { captured ->
                    object : InviteView {
                        override val inviteCount: Int
                            get() = captured.inviteCount
                        override val lastInviteAtMillis: Long
                            get() = captured.lastInviteAtMillis
                        override val advertisedAtMillis: Long
                            get() = captured.advertisedAtMillis
                    }
                }
            },
            awaitEndpoint = { timeoutMs ->
                val scope = attemptRegistry.activeScope()
                endpointBrowser
                    ?.awaitEndpoint(
                        timeoutMs,
                        isCancelled = {
                            scope?.isActive == false ||
                                sessionCancelSignal.isCancelled ||
                                connectCancelled
                        },
                        sleepMillis = { millis -> (scope?.sleep(millis) ?: sessionCancelSignal.sleep(millis)) },
                    )?.let(::discoveredEndpoint)
            },
            forceAnnounce = { ssid ->
                ctrlAdvertiser?.ensureForNetwork(ssid, force = true, network = wifiConnector?.currentNetwork)
            },
            gatewayCandidates = {
                wifiConnector?.gatewayCandidates().orEmpty()
            },
            log = ::appendLog,
            resolveWaitMillis = ENDPOINT_RESOLVE_WAIT_MS,
        )

    /**
     * 端点补全：优先吸收 mDNS 解析出的地址，再决定是否等待/兜底。
     *
     * 关键（2026-10-19 奥迪 4851 实车日志）：0x4301 只给了
     * `fe80::3ca8:64ff:fe7c:293e`（IPv6 链路本地），而 `_airplay._tcp` 解析出的是
     * `10.174.189.1:7000`——车机实际用 IPv4 通的。**不能因为 0x4301 带了 IPv6 就不看
     * mDNS**：那样会把唯一验证过的 IPv4 路径丢掉。这里先做一次「零等待」缓存合并，
     * 拿到 IPv4 就按 EndpointHosts 的优先级（IPv4 → IPv6）使用；缓存没命中才按需等。
     */
    @Suppress("ktlint:standard:function-expression-body")
    private fun resolveEndpointHost(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        allowGatewayFallback: Boolean = true,
    ): Iap2SenderSession.CarPlayEndpoint {
        return endpointResolver.resolveEndpointHost(
            endpoint = endpoint,
            source = source,
            onResolutionNeeded = { ui.phase(t(R.string.sc_mdns)) },
            allowGatewayFallback = allowGatewayFallback,
        )
    }

    /**
     * Phase 1 之后车机补发 0x4301（CarPlay 窗口晚开）时的热更新入口。
     *
     * 三种归属：
     *  - 正在推流：冗余端点，忽略（与 [onCarPlayEndpoint] 同一防护，避免拆掉健康会话）；
     *  - 交接/配对进行中：热更新当前 AirPlayClient 的端点，配对循环下一轮即用新地址；
     *    若 client 尚未创建（还在绑网/等邀请）先暂存，配对线程起步时并入；
     *  - 上一轮已失败（无会话在跑）：按新端点重走一轮完整交接——Audi MMI 9310
     *    实测 0x4301 在 120s 配对窗口耗尽后 28s 才到，旧实现把它当日志垃圾丢掉，
     *    车机等 15s 无人连入即拆链，表现为「连上后自动断开」。
     */
    private fun onLateEndpoint(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
    ) {
        // 事件出生点捕获 round：即使回调在 disconnect/start 的 beginRound 之后才提交，
        // 也必须带旧轮 token，不能覆盖新轮的 round 归属。
        val lateRound = connectionSession.roundToken()
        val initialIdentity = sessionIdentity()
        val observationCurrent = ReceiverDetectionRuntime.isCurrent(endpoint.observation)
        if (!observationCurrent) {
            commitEndpointDecision(
                endpoint,
                observationCurrent = false,
                cancelled = false,
                refreshCredentials = false,
                streaming = false,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = true,
                currentIdentity = initialIdentity,
            )
            return
        }
        if (connectCancelled) {
            commitEndpointDecision(
                endpoint,
                observationCurrent = true,
                cancelled = true,
                refreshCredentials = false,
                streaming = false,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = true,
                currentIdentity = initialIdentity,
            )
            appendLog(">>> [$source] 0x4301 晚到（已取消连接）——忽略")
            return
        }
        // 晚到端点即使只供当前 client 热更新，也要把完整配置留给下一轮仅 SSID 重连。
        // 返回值是出生点事实：空 SSID/占位标签不会误报 refresh。
        val lateCredentialsRefreshed = rememberEndpointWifi(endpoint)
        if (endpoint.hasCompleteWifiCredentials) {
            endpoint.peerAddress?.let { handoffOwnership.setWifiPeer(endpoint.observation, it) }
        }
        if (videoSender?.isRunning == true) {
            commitEndpointDecision(
                endpoint,
                observationCurrent = true,
                cancelled = false,
                refreshCredentials = lateCredentialsRefreshed,
                streaming = true,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = true,
                currentIdentity = initialIdentity,
            )
            appendLog(">>> [$source] 0x4301 晚到（推流中）——忽略冗余端点")
            return
        }
        val claimLease = claimLeaseForEndpoint(endpoint.observation)
        if (endpoint.observation != null &&
            claimLease == null &&
            explicitStartScreenClaim.generation() != null
        ) {
            commitEndpointDecision(
                endpoint,
                observationCurrent = false,
                cancelled = false,
                refreshCredentials = lateCredentialsRefreshed,
                streaming = false,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = true,
                currentIdentity = initialIdentity,
            )
            appendLog(">>> [$source] 0x4301 晚到（检测轮次已更替）——忽略")
            return
        }
        var pairingClient: AirPlayClient? = null
        if (pendingEndpointUpdate.routeIfActive(
                PendingCarPlayEndpoint(endpoint, claimLease, lateRound, lateCredentialsRefreshed),
                merge = ::mergePendingEndpoints,
            ) {
                pairingClient =
                    currentClient?.takeIf { client ->
                        // 直接热更新只允许同一 RFCOMM observation：A 的配对进行中收到
                        // B 的 0x4301 时必须留在 B 自己的暂存槽位，不能写进 A 的客户端。
                        client.pairingInProgress &&
                            pendingEndpointUpdate.sameSlot(
                                PendingCarPlayEndpoint(client.currentEndpoint, null, lateRound),
                                PendingCarPlayEndpoint(endpoint, claimLease, lateRound, lateCredentialsRefreshed),
                            )
                    }
                pairingClient != null
            }
        ) {
            val client = pairingClient
            // 先释放不再需要的 claim，再提交事件；merge/queue 的副作用顺序保持原路径。
            if (client != null) {
                explicitStartScreenClaim.cancel(claimLease)
            }
            commitEndpointDecision(
                endpoint,
                observationCurrent = true,
                cancelled = false,
                refreshCredentials = lateCredentialsRefreshed,
                streaming = false,
                samePairingSlot = client != null,
                handoffBusyForPeer = client == null,
                bluetoothActive = true,
                currentIdentity = initialIdentity,
            )
            if (client != null) {
                // 合并而非替换：0x4301 可能不带 IPv4（Audi MMI 9310 实测端点解析依赖
                // mDNS/网关），直接替换会把已解析到的地址抹掉，配对循环反而连不上。
                val merged = preferEndpoint(endpoint, client.currentEndpoint)
                val changed = client.updateEndpoint(merged, "0x4301 晚到")
                appendLog(
                    if (changed) {
                        ">>> [$source] 0x4301 晚到（配对进行中）——端点已热更新，下一轮重试用新地址"
                    } else {
                        ">>> [$source] 0x4301 晚到（配对进行中）——端点无变化，忽略"
                    },
                )
            } else {
                appendLog(">>> [$source] 0x4301 晚到（交接尚未创建配对客户端）——暂存，配对起步时采用")
            }
            return
        }
        // 用户已断开（BT 组件已停）时不得用晚到消息复活会话
        if (bluetoothClient?.isRunning != true && bluetoothServer?.isRunning != true) {
            // retired 必须先取消 claim，再提交事件；避免释放顺序与事件记录交错。
            explicitStartScreenClaim.cancel(claimLease)
            commitEndpointDecision(
                endpoint,
                observationCurrent = true,
                cancelled = false,
                refreshCredentials = lateCredentialsRefreshed,
                streaming = false,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = false,
                currentIdentity = initialIdentity,
            )
            appendLog(">>> [$source] 0x4301 晚到（蓝牙链路已退役）——忽略")
            return
        }
        appendLog(">>> [$source] 0x4301 晚到（上一轮已结束）——按新端点重走一轮连接")
        // 生产入口 onCarPlayEndpoint 已按真实结果提交 ACCEPT/QUEUE/REJECT；这里不再二次提交同一端点。
        onCarPlayEndpoint(
            endpoint,
            "$source/0x4301 晚到",
            claimLease = claimLease,
            round = lateRound,
            credentialsRefreshed = lateCredentialsRefreshed,
        )
    }

    private fun commitEndpointDecision(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        observationCurrent: Boolean,
        cancelled: Boolean,
        refreshCredentials: Boolean,
        streaming: Boolean,
        samePairingSlot: Boolean,
        handoffBusyForPeer: Boolean,
        bluetoothActive: Boolean,
        currentIdentity: SessionIdentity,
        late: Boolean = true,
        contextAvailable: Boolean = true,
        reconnectBlocked: Boolean = false,
        admissionRejected: Boolean = false,
        ownershipLost: Boolean = false,
    ) {
        val event =
            SessionEvent.EndpointObserved(
                identity = SessionIdentity(observation = endpoint.observation),
                observationCurrent = observationCurrent,
                cancelled = cancelled,
                late = late,
                refreshCredentials = refreshCredentials,
                endpointHasWifi = endpoint.ssid.isNotEmpty(),
                streaming = streaming,
                samePairingSlot = samePairingSlot,
                handoffBusyForPeer = handoffBusyForPeer,
                bluetoothActive = bluetoothActive,
                contextAvailable = contextAvailable,
                reconnectBlocked = reconnectBlocked,
                admissionRejected = admissionRejected,
                ownershipLost = ownershipLost,
            )
        commitSessionTransition(event, currentIdentity)
    }

    /** 把交接期间暂存的晚到端点并入新建的客户端（建 client 与收到 0x4301 的竞态窗口）。 */
    private fun drainPendingEndpoint(client: AirPlayClient) {
        val observation = client.currentEndpoint.observation
        // 只取同一 observation：另一条 RFCOMM 链路先到的端点属于它自己的交接。
        val late = pendingEndpointUpdate.takeIf { it.endpoint.observation === observation } ?: return
        if (client.updateEndpoint(preferEndpoint(late.endpoint, client.currentEndpoint), "交接期间晚到 0x4301")) {
            appendLog("AIRPLAY: 交界窗口的 0x4301 端点已并入配对客户端")
        }
        if (late.claimLease !== client.explicitStartScreenClaimLease) {
            explicitStartScreenClaim.cancel(late.claimLease)
        }
    }

    /**
     * 释放交接所有权，唤醒等待中的 ctrl 邀请和晚到 RFCOMM 端点。
     */
    private fun releaseHandoffOwnership(observation: ReceiverObservation?) {
        if (handoffOwnership.endIfOwnedBy(observation)) wakePendingHandoffs(observation)
    }

    /** observation 既属于当前轮次，其 RFCOMM 链路也仍然存活。 */
    private fun isActiveObservation(observation: ReceiverObservation?): Boolean =
        ReceiverDetectionRuntime.isCurrent(observation) && activeReceiverObservations.isActive(observation)

    /**
     * 交接所有权释放后唤醒仍暂存的晚到端点。
     *
     * 只补投刚结束的 observation 会让另一条链路（B）先到的 0x4301 永远无人消费：
     * 它在本轮交接期间被 [PendingHandoffUpdate.routeIfActive] 暂存，却等不到自己的交接。
     * 一次只唤醒一条，避免后续项因交接互斥而丢失；优先刚释放 observation 自己的
     * late endpoint，防止 B 抢在 A 的补投前面。
     */
    private fun wakePendingHandoffs(
        released: ReceiverObservation?,
        allowAfterCancel: Boolean = false,
    ) {
        if (connectCancelled && !allowAfterCancel) return
        Bg.run("late-endpoint-wake") {
            val wake =
                PendingEndpointWake(
                    pending = pendingEndpointUpdate,
                    isActive = {
                        !isDisconnecting() &&
                            isActiveObservation(it.endpoint.observation) &&
                            it.claimLease?.isRetained() != false
                    },
                    deliver = { pending ->
                        onCarPlayEndpoint(
                            pending.endpoint,
                            "0x4301 晚到（交接释放后唤醒）",
                            claimLease = pending.claimLease,
                            round = pending.round,
                            credentialsRefreshed = pending.credentialsRefreshed,
                        ) ||
                            handoffOwnership.owns(pending.endpoint.observation) ||
                            pendingStartSessionEndpoint.get()?.endpoint === pending.endpoint
                    },
                    discard = { pending -> explicitStartScreenClaim.cancel(pending.claimLease) },
                )
            if (wake.wake(prefer = { it.endpoint.observation === released })) {
                appendLog(">>> 交接释放后唤醒暂存的 0x4301 端点")
            }
        }
    }

    /**
     * 空端点等待期（车机声明会发 0x4301 但迟迟未到）的观察任务：
     * 1. 每 5s 轮询当前 WiFi——用户手动连上车机热点后弹窗确认，确认即以该 SSID
     *    合成端点重走 [onCarPlayEndpoint]（无端口 → mDNS/网关兜底）；
     * 2. 本轮空端点被真实/合成端点接手、被同链路新空端点替换、或所属链路断开
     *    （[pendingStartSessionEndpoint] 不再是 [endpoint]）时让位退出；ctrl 邀请触发的
     *    临时交接只会暂停观察——绑定失败释放后继续等，而不是永久退出；
     * 3. 超过 [PENDING_START_SESSION_WAIT_MS] 无进展：记日志并拆掉保活链路，
     *    让 BT 重连循环接管（与旧「8s 拆链」的区别只在窗口长度）。
     */
    private fun watchForPendingStartSession(
        pending: PendingCarPlayEndpoint,
        source: String,
    ) {
        Bg.run("pending-start-session-watch") {
            val endpoint = pending.endpoint
            var promptedSsid: String? = null
            var loggedNoWifi = false
            var triedInvites = 0
            var tick = 0
            val deadline = android.os.SystemClock.uptimeMillis() + PENDING_START_SESSION_WAIT_MS

            fun stillPending(): Boolean = pendingStartSessionEndpoint.get() === pending
            while (!connectCancelled && android.os.SystemClock.uptimeMillis() < deadline) {
                // 晚到 0x4301 / 合成端点已接手本轮（或链路已断）——观察任务让位。
                // 新轮 beginRound 或 teardown 后旧 watch 必须退出，不能在新轮取得 handoff/attempt。
                if (isDisconnecting() || connectionSession.roundToken() != pending.round) return@run
                if (!stillPending()) return@run
                // 交接临时占用（如 ctrl 邀请正在绑定当前网络）：暂停观察，失败释放后继续。
                if (sessionStarting.get()) {
                    if (!sessionCancelSignal.sleep(1_000)) return@run
                    continue
                }
                // 车机 ctrl 邀请 = 手机已在车机网络上（大众 2026-10-31：首次配对前不回 0x5703、不发 0x4301，
                // 只发邀请）。无需 Shizuku 读 SSID、也无需询问用户：绑定当前 WiFi 后直接接邀请。
                // 每来一次新邀请最多试一次绑定，失败后继续等下一次。
                val invites = ctrlAdvertiser?.inviteCount ?: 0
                if (invites > triedInvites) {
                    triedInvites = invites
                    if (continueOnInvitedWifi(pending, source, pending.round)) return@run
                }
                if (!sessionCancelSignal.sleep(1_000)) return@run
                if (connectCancelled) return@run
                if (++tick % 5 != 0) continue
                val ssid = liveWifiSsid()?.takeIf { it.isNotBlank() }
                val network = wifiConnector?.currentWifiNetwork()
                val shown = WifiNetworkToken(network, ssid)
                if (!shown.hasIdentity) {
                    if (!loggedNoWifi) appendLog(">>> [$source] 当前无 WiFi Network 句柄和 SSID，继续等待 0x4301/邀请")
                    loggedNoWifi = true
                    continue
                }
                loggedNoWifi = false
                val label = ssid?.takeIf { it.isNotEmpty() } ?: INVITED_WIFI_LABEL
                // 同一 SSID 只问一次（用户选「继续等待」后不再打扰）；换网络再问。
                val promptKey = ssid ?: network.toString()
                if (promptedSsid == promptKey) continue
                promptedSsid = promptKey
                val choice =
                    askWifiJoinChoice(
                        DialogSpec(
                            title =
                                if (ssid == null) t(R.string.sc_use_current_title) else t(R.string.sc_detected_title, ssid),
                            message =
                                if (ssid == null) {
                                    t(R.string.sc_use_current_body, t(R.string.sc_current_network))
                                } else {
                                    t(R.string.sc_detected_body, ssid)
                                },
                            positive = if (ssid == null) t(R.string.sc_use_current) else t(R.string.sc_continue_as_hotspot),
                            negative = t(R.string.sc_keep_waiting),
                        ),
                        // 同一张网络只问一次；答案也只能在这张网络上复用。
                        shownNetwork = shown,
                    )
                if (choice == WifiPromptAnswer.POSITIVE && !connectCancelled && !sessionStarting.get() && stillPending()) {
                    val confirmation = wifiConnector?.confirmNetwork()
                    if (confirmation == null ||
                        !shown.matches(confirmation.network, liveWifiSsid()) ||
                        !confirmation.isValid(wifiConnector)
                    ) {
                        promptedSsid = null
                        appendLog(">>> [$source] 用户确认期间当前网络已变化——重新等待确认")
                        continue
                    }
                    appendLog(">>> [$source] 用户确认当前网络为车机热点——以合成端点重走连接")
                    onCarPlayEndpoint(
                        endpoint.copy(
                            ssid = label,
                            wifiCredentialSource = WifiCredentialSource.CURRENT_NETWORK,
                        ),
                        "$source/手动入网",
                        verifiedCurrentNetwork = confirmation,
                        claimLease = pending.claimLease,
                        round = pending.round,
                        credentialsRefreshed = pending.credentialsRefreshed,
                    )
                    return@run
                }
            }
            if (isDisconnecting()) return@run
            if (!connectCancelled &&
                !sessionStarting.get() &&
                pendingStartSessionEndpoint.compareAndSet(pending, null)
            ) {
                appendLog(
                    ">>> [$source] 空端点等待 ${PENDING_START_SESSION_WAIT_MS / 60_000} 分钟超时——" +
                        "车机未下发 0x4301。拆掉保活链路让重连循环接管，请导出日志反馈",
                )
                connectionSession.dropBluetoothAfterEndpointTimeout()
            }
        }
    }

    /**
     * 空端点 + 车机已发 ctrl 邀请：按手机当前 WiFi 绑定并以合成端点重走连接。
     *
     * 邀请只可能经手机与车机共享的网络到达，所以「当前 WiFi」就是车机网络；
     * SSID 读不到（没有 Shizuku/定位权限）时用 [INVITED_WIFI_LABEL] 占位——
     * 它只作为绑定键与日志标签，不会写进 [lastCarWifiSsid]，也不会被拿去按 SSID 入网。
     */
    private fun continueOnInvitedWifi(
        pending: PendingCarPlayEndpoint,
        source: String,
        inviteRound: Long,
    ): Boolean {
        val endpoint = pending.endpoint
        val claimLease = pending.claimLease

        // 只接手仍在等待的那个空端点：它被接手、替换或所属链路断开后，邀请不能再以它的身份交接。
        fun stillPending(): Boolean = pendingStartSessionEndpoint.get() === pending
        if (isDisconnecting() ||
            connectionSession.roundToken() != inviteRound ||
            connectCancelled ||
            sessionStarting.get() ||
            !stillPending() ||
            !receiverHasInvited(endpoint.observation) ||
            !ReceiverDetectionRuntime.isCurrent(endpoint.observation) ||
            !inviteHandoffInProgress.compareAndSet(false, true)
        ) {
            return false
        }
        try {
            if (!handoffOwnership.begin(
                    observation = endpoint.observation,
                    ownerContext = claimLease,
                ) {
                    connectCancelled = false
                }
            ) {
                return false
            }
            var transferred = false
            try {
                val liveSsid = liveWifiSsid()?.takeIf { it.isNotEmpty() }
                val label = liveSsid ?: INVITED_WIFI_LABEL
                appendLog(
                    ">>> [$source] 车机已在 WiFi 上发 ctrl 邀请（无 0x5703/0x4301）——按手机当前 " +
                        wifiForLog(liveSsid) + " 绑定后继续",
                )
                val invitation = wifiConnector?.confirmNetwork { verifiedInviteNetwork(endpoint.observation) }
                val invalid = {
                    connectCancelled ||
                        invitation?.isValid(wifiConnector) != true ||
                        !ReceiverDetectionRuntime.isCurrent(endpoint.observation) ||
                        !handoffOwnership.owns(endpoint.observation)
                }
                val bound =
                    invitation?.bind(
                        invalid,
                        whenUnbound = { if (invitation.connector === wifiConnector && boundCarSsid == label) boundCarSsid = null },
                    ) { bindCarWifiAndRegister(label, invitation.network, isCancelled = invalid) }
                if (bound != true) {
                    val late = completePendingOrRelease(endpoint) { releaseHandoffOwnership(endpoint.observation) }
                    if (late != null) {
                        appendLog(">>> [$source] 当前网络绑定失败，但已收到完整 0x4301——改用其凭据继续")
                        onCarPlayEndpoint(
                            late.endpoint,
                            "$source/ctrl邀请晚到0x4301",
                            ownershipPreAcquired = true,
                            claimLease = late.claimLease,
                            round = late.round,
                            credentialsRefreshed = late.credentialsRefreshed,
                        )
                        transferred = true
                        return true
                    }
                    // completePendingOrRelease 已释放；不能让 finally 释放同观察的新交接。
                    transferred = true
                    appendLog(">>> [$source] 未能绑定当前 WiFi——继续等待下一次车机邀请或晚到的 0x4301")
                    return false
                }
                if (connectCancelled || !stillPending() || !handoffOwnership.owns(endpoint.observation)) return false
                val late = completePendingFor(endpoint)
                val handoffEndpoint =
                    late?.endpoint ?: endpoint.copy(
                        ssid = label,
                        wifiCredentialSource = WifiCredentialSource.CURRENT_NETWORK,
                    )
                onCarPlayEndpoint(
                    handoffEndpoint,
                    "$source/ctrl邀请",
                    ownershipPreAcquired = true,
                    verifiedCurrentNetwork = if (late == null) invitation else null,
                    requireCurrentBinding = late == null,
                    claimLease = if (late != null) late.claimLease else claimLease,
                    // 无 late 时用 pending 的出生 round，不在异步执行点读当前轮。
                    round = late?.round ?: pending.round,
                    credentialsRefreshed = late?.credentialsRefreshed ?: false,
                )
                transferred = true
                return true
            } finally {
                if (!transferred) releaseHandoffOwnership(endpoint.observation)
            }
        } finally {
            inviteHandoffInProgress.set(false)
        }
    }

    /** 取走同一轮、同一 RFCOMM 观察上的完整 0x4301；等待绑定期间它不能被新一轮清掉。 */
    private fun completePendingFor(endpoint: Iap2SenderSession.CarPlayEndpoint): PendingCarPlayEndpoint? =
        pendingEndpointUpdate.takeIf {
            it.endpoint.observation === endpoint.observation && it.endpoint.hasCompleteWifiCredentials
        }

    /** 无完整端点时在同一锁内释放；新端点不能恰好落在检查与释放之间。 */
    private fun completePendingOrRelease(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        release: () -> Unit,
    ): PendingCarPlayEndpoint? =
        pendingEndpointUpdate.takeIfOrRelease(
            matches = {
                !connectCancelled &&
                    ReceiverDetectionRuntime.isCurrent(endpoint.observation) &&
                    it.endpoint.observation === endpoint.observation &&
                    it.endpoint.hasCompleteWifiCredentials
            },
            release = release,
        )

    /**
     * 资源声明（modesChanged）的串行执行器：事件读取线程只负责接收、应答与投递。
     * assertModes 要等控制通道的 RTSP 回应，放在事件线程上会挡住同一连接后续的
     * 触摸/iAP 消息（2026-11-01 审查）。密集请求合并：已有一条待执行时不再排队。
     */
    private val controlActions =
        java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "carplay-control-actions").apply { isDaemon = true }
        }

    /** 屏幕归属组件：模式队列、资源重申、拿回检查、回屏策略与推流邀请防抖；与控制器同寿命。 */
    private val screenOwnership = createScreenOwnership()

    private fun createScreenOwnership() =
        ScreenOwnership(
            clients =
                object : ScreenOwnershipClient<AirPlayClient> {
                    override fun generation(client: AirPlayClient) = client.connectionGeneration

                    override fun isConnectionCurrent(
                        client: AirPlayClient,
                        generation: Long,
                    ) = client.isConnectionCurrent(generation)

                    override fun isCancelled(client: AirPlayClient) = client.cancelled

                    override fun phoneOwnsScreen(client: AirPlayClient) = client.modes.phoneOwnsScreen

                    override fun screenNeedsRebuild(client: AirPlayClient) = client.modes.screenNeedsRebuild

                    override fun modesDescription(client: AirPlayClient) = client.modes.describe()

                    override fun assertModes(
                        client: AirPlayClient,
                        releaseScreen: Boolean,
                        expectedEpoch: Long,
                    ) = client.assertModes(releaseScreen = releaseScreen, expectedEpoch = expectedEpoch)
                },
            runtime =
                object : ScreenOwnershipRuntime<AirPlayClient> {
                    override val currentClient get() = this@SessionController.currentClient
                    override val connectCancelled get() = this@SessionController.connectCancelled
                    override val sessionStarting get() = this@SessionController.sessionStarting.get()
                    override val videoRunning get() = videoSender?.isRunning == true
                    override val touchCount get() = this@SessionController.touchLogCount
                    override val forceKeyFrameCount get() = this@SessionController.forceKeyFrameCount

                    override fun readRecovery(): (() -> RecoveryOutcome)? =
                        streamPipeline.recoveryOrNull()?.let { recover ->
                            {
                                when (recover()) {
                                    ScreenRecoveryResult.RESTORED -> RecoveryOutcome.RESTORED
                                    ScreenRecoveryResult.ABORTED -> RecoveryOutcome.ABORTED
                                    ScreenRecoveryResult.FAILED -> RecoveryOutcome.FAILED
                                }
                            }
                        }

                    override fun suspendScreen(): Boolean = streamPipeline.suspendScreenOrNull()?.invoke() == true

                    override fun reprime() {
                        videoSender?.reprimeOnNextKeyFrame()
                    }

                    override fun requestLocalKeyFrame(): Boolean = videoSender?.requestKeyFrame(fromReceiver = false) == true

                    override fun onRecoveryFailed(client: AirPlayClient) {
                        synchronized(this@SessionController) {
                            if (!connectCancelled && !client.cancelled && currentClient === client) {
                                appendLog("SCREEN: 主屏流恢复失败——结束本轮，等待用户重新连接")
                                appContext?.let { disconnect(it, DiagnosticCode.VIDEO_CLOSED) }
                            }
                        }
                    }

                    override fun onTakeBackDisconnect(client: AirPlayClient) {
                        synchronized(this@SessionController) {
                            if (!connectCancelled && !client.cancelled && currentClient === client) {
                                appContext?.let { disconnect(it, DiagnosticCode.VIDEO_CLOSED) }
                            }
                        }
                    }

                    override fun reconnectStreaming(client: AirPlayClient) = reconnectOnStreamingInvite(client)

                    override fun receiverPolicy(client: AirPlayClient): ReceiverCompatibility.Policy = client.receiverCompatibility()

                    override fun screenReturnPolicy(client: AirPlayClient): ReceiverCompatibility.Policy = currentScreenReturnPolicy(client)
                },
            scheduling =
                object : ScreenOwnershipScheduling {
                    override fun executeControl(task: () -> Unit) = controlActions.execute(task)

                    override fun runBackground(
                        name: String,
                        task: () -> Unit,
                    ) = Bg.run(name, task)

                    override fun uptimeMillis(): Long = SystemClock.uptimeMillis()

                    override fun sleep(millis: Long) {
                        sessionCancelSignal.sleep(millis)
                    }

                    override fun sleepFor(
                        client: Any,
                        millis: Long,
                    ) {
                        (attemptRegistry.scopeForClient(client)?.sleep(millis) ?: sessionCancelSignal.sleep(millis))
                    }
                },
            log = ::appendLog,
        )

    /**
     * 回屏策略在当前时点的有效值：只有主页「车型适配」手动选了大众，兼容层才在这里读取用户偏好；
     * 其他车型选择或自动判定一律 OFF。`client.receiverCompatibility()` 只作为中性 Policy 载体，
     * 不用它的 family/rules/邀请重连判资格；资格与惰性读取都在
     * [ReceiverCompatibility.withScreenReturnPreference] 内完成。
     */
    private fun currentScreenReturnPolicy(client: AirPlayClient): ReceiverCompatibility.Policy =
        ReceiverCompatibility.withScreenReturnPreference(
            client.receiverCompatibility(),
            VehiclePresetRuntime.current,
        ) { appContext?.let(CompatibilityPrefs::screenReturnStrategy) ?: ScreenReturnStrategy.OFF }

    private fun enqueueModesAssert(
        client: AirPlayClient,
        reason: String,
        requestKeyFrame: Boolean,
        retakeScreen: Boolean = false,
        rebuildStream: Boolean = false,
        takeBackRetried: Boolean = false,
        modesAlreadyReported: Boolean = false,
    ) = screenOwnership.enqueueModesAssert(
        client,
        reason,
        requestKeyFrame,
        retakeScreen,
        rebuildStream,
        takeBackRetried,
        modesAlreadyReported,
    )

    /** 当前推流会话的诊断轮次（邀请重连时在时间线上收口本轮）。 */
    @Volatile
    private var streamingDiagnosticAttempt: String? = null

    @Volatile
    private var endedScreen: EndedScreen<Network>? = null

    private fun retryBufferedInvite(client: AirPlayClient) {
        val ended = endedScreen ?: return
        if (ended.client !== client) return
        val snapshot = ctrlInviteEvidence ?: return
        val invite = ended.bufferedInvite(snapshot.evidence) ?: return
        val inviteRound = snapshot.roundFor(invite) ?: return
        scheduleInviteReconnect(client, invite, inviteRound)
    }

    /**
     * 车机 ctrl 邀请回调（应答线程）。
     *
     * - 连接阶段：已有本轮空端点时立即触发“绑定当前网络”的交接，不再等下一次 1s 轮询；
     * - 意外断流后：同一车机网络上的邀请复用现有绑定重建会话；
     * - 推流阶段：委托 [ScreenOwnership.onStreamingInvite]，由组件按登记策略与防抖决定是否重建，
     *   真正的退役与端点重交付仍由 [reconnectOnStreamingInvite] 执行。
     */
    private fun onCtrlInvite(localAddress: String? = null) {
        val inviteRound = connectionSession.roundToken()
        val local = localAddress?.substringBefore('%')?.takeIf { it.isNotBlank() }
        val observation = activeReceiverObservations.single()
        val invite =
            CtrlInviteEvidence(
                receivedAtMillis = SystemClock.uptimeMillis(),
                target = currentTargetBinding() ?: observation?.binding,
                localAddress = local,
                network = local?.let { wifiConnector?.wifiNetworkWithLocalAddress(it) },
                observation = observation,
            )
        ctrlInviteEvidence = CtrlInviteSnapshot(invite, inviteRound)
        val client = currentClient
        // 事件构造用的冻结快照；真正启动交接必须在执行分支重新读取 pendingNow。
        val pendingAtEvent = pendingStartSessionEndpoint.get()
        val identityAtInvite = sessionIdentity(observation = invite.observation)
        val cancelledAtInvite = connectCancelled
        val disconnectingAtInvite = isDisconnecting()
        val startingAtInvite = sessionStarting.get()
        val clientEnded = client != null && endedScreen?.client === client
        val streamingAtInvite = videoSender?.isRunning == true
        val reconnectOnInvite = client?.receiverCompatibility()?.reconnectOnStreamingInvite == true
        val inviteEvent =
            SessionEvent.CtrlInvite(
                identity = identityAtInvite,
                cancelled = cancelledAtInvite,
                disconnecting = disconnectingAtInvite,
                sessionStarting = startingAtInvite,
                hasPendingEndpoint = pendingAtEvent != null,
                hasClient = client != null,
                clientEnded = clientEnded,
                streaming = streamingAtInvite,
                reconnectPolicyEnabled = reconnectOnInvite,
            )
        // 动作在真正执行的入口计算：执行分支重新读取 pendingNow，不用事件快照决策。
        val observedInviteAction =
            if (client == null) {
                val pendingNow = pendingStartSessionEndpoint.get()
                val action =
                    observedCtrlInviteAction(
                        hasClient = false,
                        clientEnded = false,
                        streaming = false,
                        reconnectPolicyEnabled = false,
                        pendingNowAvailable = pendingNow != null,
                        cancelled = connectCancelled,
                        disconnecting = isDisconnecting(),
                        sessionStarting = sessionStarting.get(),
                    )
                if (action == SessionAction.START_INVITED_WIFI_HANDOFF && pendingNow != null) {
                    Bg.run("ctrl-invite-wifi-handoff") {
                        continueOnInvitedWifi(pendingNow, "CTRL邀请", inviteRound)
                    }
                }
                action
            } else {
                val action =
                    observedCtrlInviteAction(
                        hasClient = true,
                        clientEnded = clientEnded,
                        streaming = streamingAtInvite,
                        reconnectPolicyEnabled = reconnectOnInvite,
                        pendingNowAvailable = false,
                        // 真实 stop 状态，不能硬编码 false；ended client 在 disconnecting 时也不得提交 reconnect。
                        cancelled = connectCancelled,
                        disconnecting = isDisconnecting(),
                        sessionStarting = sessionStarting.get(),
                    )
                when (action) {
                    SessionAction.RECONNECT_ENDED_SESSION -> scheduleInviteReconnect(client, invite, inviteRound)
                    SessionAction.CHECK_EXISTING_STOP_GUARDS -> Unit
                    else -> {
                        // 只在确实会进入 ScreenOwnership 延迟重连策略时保存 client/round，避免长期强引用。
                        if (streamingAtInvite && reconnectOnInvite) {
                            streamingInviteClient = client
                            streamingInviteRound = inviteRound
                        }
                        screenOwnership.onStreamingInvite(client)
                    }
                }
                action
            }
        commitSessionTransition(inviteEvent)
    }

    private fun scheduleInviteReconnect(
        client: AirPlayClient,
        invite: CtrlInviteEvidence<Network>,
        inviteRound: Long,
    ) {
        Bg.run("ended-session-invite-reconnect") { reconnectEndedSessionOnInvite(client, invite, inviteRound) }
    }

    private fun reconnectEndedSessionOnInvite(
        client: AirPlayClient,
        invite: CtrlInviteEvidence<Network>,
        inviteRound: Long,
    ) {
        if (isDisconnecting() || connectionSession.roundToken() != inviteRound) return
        val endpoint = client.currentEndpoint
        val network = invite.network ?: return
        val confirmation = wifiConnector?.confirmNetwork { network } ?: return
        val reconnectEndpoint =
            synchronized(this) {
                val ssid = boundCarSsid ?: return
                val ended = endedScreen ?: return
                val activeScope = attemptRegistry.scopeForClient(client)
                if (activeScope?.isActive != true ||
                    currentClient !== client ||
                    ended.client !== client ||
                    ctrlInviteEvidence?.evidence !== invite ||
                    connectionSession.roundToken() != inviteRound ||
                    SystemClock.uptimeMillis() - invite.receivedAtMillis !in 0..CTRL_INVITE_FRESH_MS ||
                    wifiConnector?.currentNetwork != network
                ) {
                    return
                }
                val target = currentTargetBinding()
                if (target != null && target != endpoint.observation?.binding) return
                val observation = ReceiverDetectionRuntime.observation(endpoint.peerAddress)
                if (!ended.beginReconnect(observation, invite) { scheduleInviteReconnect(client, it, inviteRound) }) return
                clearStreamingInvite()
                retireSession()
                endpoint.copy(ssid = ssid, observation = observation, wifiCredentialSource = WifiCredentialSource.CURRENT_NETWORK)
            }
        appendLog(">>> 车机在旧推流结束后发来 ctrl 邀请——复用现有 WiFi 重连 AirPlay")
        onCarPlayEndpoint(
            reconnectEndpoint,
            "断流后 ctrl 邀请",
            ownershipPreAcquired = true,
            verifiedCurrentNetwork = confirmation,
            requireCurrentBinding = true,
            round = inviteRound,
        )
    }

    private fun reconnectOnStreamingInvite(client: AirPlayClient) {
        val inviteRound = streamingInviteRoundFor(client)
        if (inviteRound == 0L || isDisconnecting() || connectionSession.roundToken() != inviteRound) {
            appendLog("CTRL: 推流中邀请已过期或会话已更替——放弃")
            return
        }
        val endpoint = client.currentEndpoint
        val activeScope = attemptRegistry.scopeForClient(client)
        if (activeScope?.isActive != true ||
            currentClient !== client ||
            sessionStarting.get() ||
            videoSender?.isRunning != true
        ) {
            appendLog("CTRL: 推流中邀请重连——会话已更替或结束，放弃")
            return
        }
        appendLog(">>> 推流中收到车机 ctrl 邀请（车机要求重建会话）——退役当前会话，按邀请重连")
        streamingDiagnosticAttempt?.let { attempt ->
            ConnectionDiagnostics.timeline.note(attempt, "CTRL invite while streaming: reconnect")
            ConnectionDiagnostics.timeline.videoEnded(attempt)
        }
        streamingDiagnosticAttempt = null
        attemptRegistry.supersedeClient(client, DiagnosticCode.SUPERSEDED)
        clearStreamingInvite(client)
        retireSession()
        // 本地窄入口：把邀请出生 round 固定进本次重交付，保持原二参调用形态且不读当前轮。
        val onCarPlayEndpoint: (Iap2SenderSession.CarPlayEndpoint, String) -> Boolean = { replayEndpoint, replaySource ->
            this@SessionController.onCarPlayEndpoint(replayEndpoint, replaySource, round = inviteRound)
        }
        onCarPlayEndpoint(endpoint, "推流中邀请重连")
    }

    /** 推流邀请由 ScreenOwnership 延迟回调；只对该 client 保存出生 round。 */
    @Volatile
    private var streamingInviteClient: AirPlayClient? = null

    @Volatile
    private var streamingInviteRound = 0L

    private fun streamingInviteRoundFor(client: AirPlayClient): Long = if (streamingInviteClient === client) streamingInviteRound else 0L

    private fun clearStreamingInvite(client: AirPlayClient? = null) {
        if (client == null || streamingInviteClient === client) {
            streamingInviteClient = null
            streamingInviteRound = 0L
        }
    }

    /** 本次连接内「SETUP 被车机关通道后等邀请重连」已用次数（startConnection 清零）。 */
    @Volatile
    private var inviteRetryCount = 0

    /**
     * 初始 SETUP 被车机立即关通道后：等车机下一次 ctrl 邀请（比当前更新的那次）再重走连接。
     * 帕萨特 2025 实测邀请在被拒后 0.3–0.6s 就会再来；不重试的话本轮只能等用户手动重连。
     */
    private fun scheduleInviteRetry(
        attempt: Attempt,
        round: Long,
    ): Boolean {
        val endpoint = attempt.input.endpoint
        val source = attempt.input.source
        val claimLease = attempt.input.claimLease
        if (inviteRetryCount >= MAX_INVITE_RETRIES) {
            appendLog(">>> [$source] 已按车机邀请重连 $MAX_INVITE_RETRIES 次仍被拒——不再自动重试，请导出日志反馈")
            return false
        }
        val attemptNumber = ++inviteRetryCount
        val baseline = ctrlAdvertiser?.lastInviteAtMillis ?: 0L
        explicitStartScreenClaimRetries.begin(claimLease)
        Bg.run("invite-retry") {
            var handedOff = false
            try {
                val deadline = android.os.SystemClock.uptimeMillis() + INVITE_RETRY_WAIT_MS
                while (!connectCancelled &&
                    connectionSession.roundToken() == round &&
                    android.os.SystemClock.uptimeMillis() < deadline
                ) {
                    val latest = ctrlAdvertiser?.lastInviteAtMillis ?: 0L
                    if (latest > baseline && !sessionStarting.get()) {
                        appendLog(">>> [$source] 收到车机新邀请——第 $attemptNumber 次重连 AirPlay")
                        val admitted =
                            onCarPlayEndpoint(
                                endpoint,
                                "$source/邀请重连",
                                claimLease = claimLease,
                                round = round,
                            )
                        handedOff =
                            admitted ||
                            sessionStarting.get() ||
                            handoffOwnership.owns(endpoint.observation) ||
                            pendingStartSessionEndpoint.get()?.endpoint === endpoint
                        return@run
                    }
                    if (!sessionCancelSignal.sleep(200)) break
                }
                if (!connectCancelled) {
                    appendLog(">>> [$source] ${INVITE_RETRY_WAIT_MS / 1000}s 内未收到车机新邀请——不再重试")
                }
            } finally {
                explicitStartScreenClaimRetries.finish(handedOff, claimLease) { failedLeases ->
                    failedLeases
                        .filterNot(explicitStartScreenClaim::isBluetoothRetryDeferred)
                        .forEach(explicitStartScreenClaim::cancel)
                }
            }
        }
        return true
    }

    /**
     * 配对循环的端点刷新器（非阻塞）：只读浏览器缓存的 `_airplay._tcp`，
     * 有则并入 IP/端口/公钥等字段。返回 null = 无新信息（配对循环继续用当前端点）。
     */
    private fun enrichEndpointFromBrowser(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
    ): Iap2SenderSession.CarPlayEndpoint? = endpointResolver.enrichEndpointFromBrowser(endpoint, source)

    /**
     * 晚到端点优先：车机明确告知的端口/公钥优先于 mDNS 合成值，
     * 但 IP 列表取并集（0x4301 可能不带 IPv4，Audi MMI 9310 实测即如此）。
     */
    private fun preferEndpoint(
        late: Iap2SenderSession.CarPlayEndpoint,
        fallback: Iap2SenderSession.CarPlayEndpoint,
    ): Iap2SenderSession.CarPlayEndpoint = EndpointResolver.preferEndpoint(late, fallback)

    private fun stopOnWifiLoss(
        affected: AttemptScope,
        lostSsid: String? = null,
    ) {
        if (usbMediaEndpoint != null ||
            connectCancelled ||
            !affected.isActive ||
            attemptRegistry.activeScope() !== affected
        ) {
            return
        }
        if (!affected.claimWifiLoss()) return
        if (!affected.isActive || attemptRegistry.activeScope() !== affected) return
        val ssid = usableKnownCarSsid(lostSsid, knownCarHotspotSsid()) ?: ""
        ui.phase(t(R.string.sc_hotspot_lost, ssid))
        ui.hint { t(R.string.sc_hotspot_lost_hint, ssid) }
        boundCarSsid = null
        ctrlAdvertiser?.resetInviteCount()
        ctrlInviteEvidence = null
        endpointBrowser?.resetCache()
        appendLog(">>> 车机热点已断开——网络绑定、发现缓存与旧 socket 一并失效")
        affected.stopDiscoveryOnWifiLoss(ConnectionDiagnostics.timeline)
        val client = currentClient?.takeIf { attemptRegistry.scopeForClient(it) === affected } ?: return
        if (client.stagedReceiverCompatibility().waitForVirtualIapProbe && !connectCancelled) {
            val peer = client.currentEndpoint.peerAddress ?: activePeerAddress
            val connector = wifiConnector
            val watching =
                bluetoothServer?.watchAfterWifiLoss(peer) {
                    !connectCancelled &&
                        disconnectCompletion == null &&
                        wifiConnector === connector &&
                        connector?.currentNetwork == null &&
                        !sessionStarting.get() &&
                        videoSender?.isRunning != true &&
                        (currentClient == null || connectionSession.isCurrentClient(client))
                }
            appendLog("BT: XT5 V9 断网后监听旧连接重复探测=${watching == true}")
        }
        client.cancelled = true
        Bg.run("wifi-lost-close-client") { runCatching { client.close() } }
    }

    private fun networkForPairing(attempt: Attempt): Network? {
        val network = wifiConnector?.networkFor(attempt.diagnosticAttempt)
        if (network == null) stopOnWifiLoss(attempt.scope, attempt.input.endpoint.ssid)
        if (network != null) attempt.input.socketLease?.observeClaimedNetwork(network)
        return network
    }

    private fun createAttemptClient(
        attempt: Attempt,
        effectiveEndpoint: Iap2SenderSession.CarPlayEndpoint,
        onMilestone: (ConnectionMilestone, String) -> Unit,
        usb: UsbMediaEndpoint? = null,
    ): AirPlayClient =
        AirPlayClient(
            effectiveEndpoint,
            log = { line -> appendLog(line) },
            context = attempt.input.context.applicationContext,
            // 链路代际：蓝牙侧 0x1D01 画像已判定（CLASSIC_MIB3/EVENT_LINK），
            // AirPlay 阶段的 MIB3 布防据此分派 marker 策略（2026-10-23 分代重构）
            linkGeneration = ReceiverProfile.linkGenerationOf(effectiveEndpoint.receiverSignals),
            endpointRefresher =
                if (usb == null) {
                    { current ->
                        if (networkForPairing(attempt) == null) null else enrichEndpointFromBrowser(current, attempt.input.source)
                    }
                } else {
                    null
                },
            initialInfoRequest = ReceiverDetectionRuntime.infoRequest(effectiveEndpoint.observation),
            detecting = ReceiverDetectionRuntime.collecting(effectiveEndpoint.observation),
            explicitStartScreenClaim = attempt.input.claimLease,
            socketLease = attempt.input.socketLease,
            retryTick =
                if (usb == null) {
                    tick@{ attemptNumber ->
                        val network = networkForPairing(attempt) ?: return@tick
                        // 配对重试期间车机仍可能没探测到 ctrl（Bonjour 漏掉首次公告）：
                        // 周期性强制重播一次，并把 mDNS 现状写进日志。
                        ctrlAdvertiser?.ensureForNetwork(
                            attempt.input.endpoint.ssid,
                            force = true,
                            network = network,
                        )
                        val invites = ctrlAdvertiser?.inviteCount ?: 0
                        val found = endpointBrowser?.awaitEndpoint(0)
                        appendLog(
                            "AIRPLAY: 重试 #$attemptNumber —— 已重新公告 ctrl；" +
                                "车机邀请=$invites 次，mDNS _airplay._tcp=" +
                                (found?.let { "${it.host?.hostAddress}:${it.port}" } ?: "未发现"),
                        )
                    }
                } else {
                    null
                },
        ).also { created ->
            created.onControlChannelClosed = { retryBufferedInvite(created) }
            created.onMilestone = onMilestone
            created.onSavedPairingIssue = { detail -> ConnectionDiagnostics.timeline.note(attempt.diagnosticAttempt, detail) }
            created.onSavedPairingResetAvailable = { forget -> offerSavedPairingReset(attempt, forget) }
            // 车机媒体键（iAP2 0x6802 通路）：方向盘/面板的上一曲、下一曲。
            // 放在这里而不是调用点，保证重连重建 client 时也挂得上。
            created.onMediaKey = { keyCode -> routeCarMediaKey(keyCode, "iAP2 0x6802") }
            // 旋钮/四向拨杆（iAP2 0x6802 通路）：转发 CarWith 硬按键。
            created.onNavKey = { keyCode -> routeCarNavigationKey(keyCode) }
            created.onVoiceKey = { triggerCarVoiceKey("iAP2 0x6802") }
            HidCalibrationSession.clearEdges()
            created.onHidFrame = { frame -> handleHidCalibrationFrame(created, frame) }
            // MIB3 控制会话完成 → modesChanged 资源重申 burst（082446 定谳：
            // 只在会话早期声明过一次的话，第二控制会话把车机资源仲裁重置，
            // 车机全程健康却永不切 CarPlay 画面）。
            created.onTunnelControlSessionComplete = {
                scheduleModesReclaim(created)
            }
        }

    /** BT 会话交接点：拿到 0x5703/0x4301 后两条路径流程一致——绑 WiFi → AirPlay 配对 → SETUP → 推流。 */
    private fun onCarPlayEndpoint(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        ownershipPreAcquired: Boolean = false,
        verifiedCurrentNetwork: WifiConfirmation<Network>? = null,
        requireCurrentBinding: Boolean = false,
        claimLease: ExplicitStartScreenClaim.Lease? = claimLeaseForEndpoint(endpoint.observation),
        usb: UsbMediaEndpoint? = null,
        round: Long,
        credentialsRefreshed: Boolean = false,
        replacementGeneration: Long? = null,
    ): Boolean {
        val explicitStartScreenClaimLease = claimLease
        val identityAtEndpoint = sessionIdentity()

        fun releaseHandoff() {
            releaseHandoffOwnership(endpoint.observation)
        }

        // 预先持有所有权的调用方（ctrl 邀请）把释放责任交给本函数：任何提前返回都要归还。
        fun rejectPreAcquired() {
            if (ownershipPreAcquired) releaseHandoff()
        }
        val context = appContext
        if (context == null) {
            explicitStartScreenClaim.cancel(explicitStartScreenClaimLease)
            rejectPreAcquired()
            commitEndpointDecision(
                endpoint,
                observationCurrent = true,
                cancelled = false,
                refreshCredentials = credentialsRefreshed,
                streaming = false,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = true,
                currentIdentity = identityAtEndpoint,
                late = false,
                contextAvailable = false,
            )
            return false
        }

        // 熔断按实际发起本轮的控制链路对端隔离；未选定目标车机时也不会误拦其它车机。
        val peerAddress =
            if (usb == null) {
                endpoint.peerAddress ?: TargetDevicePrefs.get(context)?.address
            } else {
                null
            }

        // 入口在构造 attempt scope 之前直查检测归属：过期端点不得触碰交接互斥。
        if (usb == null) {
            if (!ReceiverDetectionRuntime.isCurrent(endpoint.observation)) {
                explicitStartScreenClaim.cancel(explicitStartScreenClaimLease)
                rejectPreAcquired()
                commitEndpointDecision(
                    endpoint,
                    observationCurrent = false,
                    cancelled = false,
                    refreshCredentials = credentialsRefreshed,
                    streaming = false,
                    samePairingSlot = false,
                    handoffBusyForPeer = false,
                    bluetoothActive = true,
                    currentIdentity = identityAtEndpoint,
                    late = false,
                )
                return false
            }
        }
        // 自动重连熔断中：车机回连的端点也忽略。手动连接会先清空熔断，不受影响。
        if (usb == null && reconnectAttribution.block(peerAddress) != null) {
            appendLog(">>> [$source] 自动重连已暂停——忽略车机回连端点（手动连接可解除）")
            explicitStartScreenClaim.cancel(explicitStartScreenClaimLease)
            rejectPreAcquired()
            commitEndpointDecision(
                endpoint,
                observationCurrent = true,
                cancelled = false,
                refreshCredentials = credentialsRefreshed,
                streaming = false,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = true,
                currentIdentity = identityAtEndpoint,
                late = false,
                reconnectBlocked = true,
            )
            return false
        }
        // 冗余端点防护：接收端控制器（DiPlay 实测）在我们配对推流后才完成既有的
        // RFCOMM 重连并重发 0x4301。此时重启配对会 retireSession 掉健康会话
        // （编码器 stop 竞态 = 「连上后自动断开」循环的根因）。推流中的端点一律忽略；
        // 真断连时推流自行终止（isRunning=false），下一个端点自然接续重连。
        if (videoSender?.isRunning == true) {
            explicitStartScreenClaim.cancel(explicitStartScreenClaimLease)
            rejectPreAcquired()
            appendLog(">>> [$source] 会话推流中——忽略冗余端点（接收端周期重连的重复 0x4301）")
            commitEndpointDecision(
                endpoint,
                observationCurrent = true,
                cancelled = false,
                refreshCredentials = credentialsRefreshed,
                streaming = true,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = true,
                currentIdentity = identityAtEndpoint,
                late = false,
            )
            return false
        }
        val wifiPeer = endpoint.peerAddress?.takeIf { endpoint.hasCompleteWifiCredentials }
        if (ownershipPreAcquired) {
            if (wifiPeer != null) handoffOwnership.setWifiPeer(endpoint.observation, wifiPeer)
        } else {
            // 获取所有权与清除上一轮取消标志在同一锁内完成；断开流程先关闭入口，
            // 因此不会出现“begin 后又清掉 connectCancelled”的竞态。
            val admission =
                pendingEndpointUpdate.withLock {
                    handoffOwnership.beginOrRetain(
                        observation = endpoint.observation,
                        ownerContext = explicitStartScreenClaimLease,
                        wifiPeer = wifiPeer,
                        retainWhenBusy = {
                            if (!matchesActivePeer(peerAddress)) {
                                false
                            } else {
                                pendingEndpointUpdate.mergeOrPut(
                                    PendingCarPlayEndpoint(
                                        endpoint,
                                        explicitStartScreenClaimLease,
                                        round,
                                        credentialsRefreshed,
                                    ),
                                    ::mergePendingEndpoints,
                                )
                                true
                            }
                        },
                        onAcquired = { connectCancelled = false },
                    )
                }
            when (admission) {
                SessionHandoffOwnership.BeginResult.ACQUIRED -> Unit
                SessionHandoffOwnership.BeginResult.RETAINED -> {
                    appendLog(">>> [$source] 交接已被并发端点占用——端点已暂存，等待该轮释放")
                    commitEndpointDecision(
                        endpoint,
                        observationCurrent = true,
                        cancelled = false,
                        refreshCredentials = credentialsRefreshed,
                        streaming = false,
                        samePairingSlot = false,
                        handoffBusyForPeer = true,
                        bluetoothActive = true,
                        currentIdentity = identityAtEndpoint,
                        late = false,
                    )
                    return true
                }
                SessionHandoffOwnership.BeginResult.REJECTED -> {
                    if (!matchesActivePeer(peerAddress)) {
                        appendLog(">>> [$source] 端点属于其它车机，忽略")
                    } else {
                        appendLog(">>> [$source] 交接入口已关闭——忽略本次端点")
                    }
                    explicitStartScreenClaim.cancel(explicitStartScreenClaimLease)
                    commitEndpointDecision(
                        endpoint,
                        observationCurrent = true,
                        cancelled = false,
                        refreshCredentials = credentialsRefreshed,
                        streaming = false,
                        samePairingSlot = false,
                        handoffBusyForPeer = false,
                        bluetoothActive = true,
                        currentIdentity = identityAtEndpoint,
                        late = false,
                        admissionRejected = true,
                    )
                    return false
                }
            }
        }
        if (!handoffOwnership.owns(endpoint.observation)) {
            appendLog(">>> [$source] 交接在获取后被断开流程释放——忽略本次端点")
            explicitStartScreenClaim.cancel(explicitStartScreenClaimLease)
            commitEndpointDecision(
                endpoint,
                observationCurrent = true,
                cancelled = false,
                refreshCredentials = credentialsRefreshed,
                streaming = false,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = true,
                currentIdentity = identityAtEndpoint,
                late = false,
                ownershipLost = true,
            )
            return false
        }
        explicitStartScreenClaim.adopt(explicitStartScreenClaimLease)
        val diagnosticAttempt = ConnectionDiagnostics.receiverAttempt()
        // 本轮失败/成功的熔断记账都以这条控制链路的对端地址为键。
        activePeerAddress = peerAddress

        ReceiverDetectionRuntime.attach(endpoint.observation, diagnosticAttempt)
        // Phase 3c：RealAttemptScope 直接成为轮次归属权威；检测 epoch/session 通过守卫活读折入 scope。
        val realScope =
            RealAttemptScope(
                id = diagnosticAttempt,
                observation = endpoint.observation,
                isObservationCurrent = {
                    if (usb == null) {
                        ReceiverDetectionRuntime.isCurrent(endpoint.observation)
                    } else {
                        usbMediaEndpoint === usb
                    }
                },
            )
        val socketLease =
            if (!CompatibilityPrefs.socketLeaseExperiment(context) || usb != null || endpoint.ssid.isEmpty()) {
                null
            } else {
                val log: (String) -> Unit = { line -> appendLog(line) }
                val vpnActive = SocketLeaseFactory.vpnProbe(context)
                if (verifiedCurrentNetwork != null) {
                    SocketLeaseFactory.create(
                        experimentEnabled = true,
                        verifiedNetwork = verifiedCurrentNetwork.network,
                        log = log,
                        vpnActive = vpnActive,
                    )
                } else {
                    SocketLeaseFactory.createResolving(
                        experimentEnabled = true,
                        log = log,
                        vpnActive = vpnActive,
                        networkResolver = { wifiConnector?.networkFor(diagnosticAttempt) },
                    )
                }
            }
        val attempt =
            connectionSession.activateAttempt(
                AttemptInput(
                    context = context,
                    endpoint = endpoint,
                    source = source,
                    peerAddress = peerAddress,
                    verifiedCurrentNetwork = verifiedCurrentNetwork,
                    requireCurrentBinding = requireCurrentBinding,
                    claimLease = explicitStartScreenClaimLease,
                    socketLease = socketLease,
                ),
                realScope,
            )
        val scope: AttemptScope = realScope
        socketLease?.let { lease -> attempt.scope.own(lease) }

        ConnectionDiagnostics.timeline.note(
            diagnosticAttempt,
            "RECEIVER srcvers=${endpoint.sourceVersion} features=${endpoint.advertisedFeatures}",
        )
        // 新一轮交接开始：清掉已失效轮次或已关闭链路的晚到端点暂存。仍在 active 上的
        // 其他 observation（另一条 RFCOMM 链路先到的 0x4301）必须保留——drain 已按
        // observation 过滤，不会再覆盖本会话刚解析出的端点；它们等本次交接释放后单独唤醒。
        // ctrl-invite 绑定期间收到的同轮 0x4301 同样保留；配对线程稍后会合并它。
        pendingEndpointUpdate
            .retainIf { isActiveObservation(it.endpoint.observation) }
            .forEach { explicitStartScreenClaim.cancel(it.claimLease) }
        if (endpoint.ssid.isNotEmpty()) {
            pendingStartSessionEndpoint.set(null)
        }
        // 指纹与是否有 AP 信息无关：CHERY/Tiggo 在空端点等待晚到 0x4301 时也要能
        // 显示该车型的 30 秒窗口提示。
        currentReceiverMatchesArrizo8 = endpoint.isArrizo8Fingerprint()
        // 空端点 = 新协议车机声明会发 0x4301 但窗口内未到（Iap2SenderSession 已不拆链，
        // 保活泵会把晚到的 0x4301 经 onLateEndpoint 送回本函数重走完整流程）。
        // 这里不占 sessionStarting：晚到端点走「上一轮已结束」分支；等待期间轮询手机
        // WiFi——用户手动连上车机热点（密码车机设置可知，凯迪拉克 CT5 实测）后经确认
        // 可直接以该 SSID 合成端点走 mDNS/网关路径。
        if (endpoint.ssid.isEmpty()) {
            val pending = PendingCarPlayEndpoint(endpoint, explicitStartScreenClaimLease, round, credentialsRefreshed)
            pendingStartSessionEndpoint.set(pending)
            ConnectionDiagnostics.timeline.stage(diagnosticAttempt, ConnectionStage.BLUETOOTH)
            ConnectionDiagnostics.timeline.issue(diagnosticAttempt, DiagnosticCode.ENDPOINT_PENDING)
            appendLog(
                ">>> [$source] 端点无 AP 信息（车机未在窗口内下发 0x4301）——蓝牙保持保活等待晚到 0x4301；" +
                    "检测到手机已连 WiFi 时会询问是否按车机热点继续",
            )
            ui.phase(t(R.string.sc_waiting_4301))
            connectionSession.detachEmptyEndpointAttempt(attempt)
            releaseHandoff()
            commitEndpointDecision(
                endpoint,
                observationCurrent = true,
                cancelled = false,
                streaming = false,
                samePairingSlot = false,
                handoffBusyForPeer = false,
                bluetoothActive = true,
                currentIdentity = identityAtEndpoint,
                late = false,
                refreshCredentials = credentialsRefreshed,
            )
            watchForPendingStartSession(pending, source)
            return true
        }
        commitEndpointDecision(
            endpoint,
            observationCurrent = true,
            cancelled = false,
            streaming = false,
            samePairingSlot = false,
            handoffBusyForPeer = false,
            bluetoothActive = true,
            currentIdentity = identityAtEndpoint,
            late = false,
            refreshCredentials = credentialsRefreshed,
        )
        when (endpoint.wifiCredentialSource) {
            WifiCredentialSource.ACCESSORY -> {
                ConnectionDiagnostics.timeline.milestone(
                    diagnosticAttempt,
                    ConnectionMilestone.WIFI_CREDENTIALS,
                    "source=endpoint",
                )
                appendLog(
                    ">>> [$source] 拿到车机完整热点配置：SSID 已读取 security=${endpoint.securityType}；" +
                        "密码=${if (endpoint.securityType == 0) "(空，车机声明开放)" else "已获取"}",
                )
            }

            WifiCredentialSource.KNOWN_SSID -> {
                appendLog(
                    ">>> [$source] 只有已知 SSID，没有安全类型/密码——" +
                        "先核对当前网络，绝不按开放热点重新加入",
                )
            }

            WifiCredentialSource.CURRENT_NETWORK -> {
                appendLog(">>> [$source] 复用已验证的当前车机网络（$source）——只绑定，不按 SSID 重新加入")
            }

            WifiCredentialSource.NONE -> {
                appendLog(">>> [$source] 端点没有可用 Wi-Fi 信息——等待车机补发或用户确认")
            }
        }
        ui.phase(t(R.string.sc_resolving_hotspot))
        if (endpoint.ssid != INVITED_WIFI_LABEL) ui.ssidChanged { endpoint.ssid }
        // 只有完整配置才写密码缓存；仅 SSID 不得把空密码合成开放网络。
        // 占位标签不是真实 SSID，也不能写进缓存。
        rememberEndpointWifi(endpoint)
        // 诊断（老车机排查必看）：地址是 IPv4 还是只有 IPv6、TXT features 是否声明配对能力。
        // 奥迪 4xxx 两种「连不上」都源于这里——旧版日志里完全没有这两项。
        val addresses = endpoint.ipAddresses
        val hasIpv4 = addresses.any { EndpointHosts.isIpv4(it) }
        val pairingFlag = AirPlayFeatures.supportsPairing(endpoint.advertisedFeatures)
        appendLog(
            ">>> [$source] 端点诊断：地址=${addresses.ifEmpty { listOf("(无)") }}" +
                "（${if (hasIpv4) {
                    "IPv4"
                } else if (addresses.isEmpty()) {
                    "无地址"
                } else {
                    "仅 IPv6"
                }}）" +
                " features=" + (endpoint.advertisedFeatures?.let { "0x${it.toString(16)}" } ?: "未知") +
                " HomeKit配对=" +
                when (pairingFlag) {
                    true -> "声明支持"
                    false -> "未声明（按 pre-HomeKit 明文会话处理）"
                    null -> "未知（按需配对）"
                },
        )
        // 端点携带本轮蓝牙事实，mDNS 的能力补充到同一份策略，不丢失接收端身份。
        appendLog(
            ReceiverCompatibility.describe(
                ReceiverCompatibility.resolve(
                    endpoint.receiverSignals.copy(
                        features = endpoint.advertisedFeatures,
                        srcvers = endpoint.sourceVersion,
                    ),
                ),
            ),
        )

        fun recoverHandoff(
            code: DiagnosticCode?,
            retry: Boolean = true,
        ): Boolean =
            if (usb != null) {
                false
            } else {
                recoverWifiHandoffFailure(
                    recordFailure = {
                        recordAutoReconnectOutcome(diagnosticAttempt, code, peerAddress) ||
                            (retry && (scope.isActive || scope.canRecoverWifiLoss) && reconnectAttribution.block(peerAddress) != null)
                    },
                    retryBluetooth = {
                        retry &&
                            (scope.isActive || scope.canRecoverWifiLoss) &&
                            retryAfterWifiHandoff(endpoint.observation, diagnosticAttempt)
                    },
                    stop = {
                        appContext?.let { app ->
                            Bg.run("auto-reconnect-trip") { disconnect(app, code ?: DiagnosticCode.CONNECTION_INCOMPLETE) }
                        }
                    },
                )
            }

        fun reportJoinFailure() {
            if (scope.isActive) {
                if (preferredEffectiveInternetNetwork() == InternetNetwork.PHONE) {
                    ui.phase(t(R.string.sc_phone_join_failed_retry))
                    appendLog(">>> [$source] 手机流量优先——未能建立车机专属网络")
                    return
                }
                ui.phase(t(R.string.sc_not_on_hotspot_endpoint, endpoint.ssid))
                appendLog(">>> [$source] 手机当前不在该热点——请到 设置>WLAN 加入 \"${endpoint.ssid}\" 后断开重连")
            } else {
                appendLog(">>> [$source] 网络交接已被取消或蓝牙链路失效——结束本轮入网阶段")
            }
        }

        val attemptRunner =
            AttemptRunner(
                session = connectionSession,
                network =
                    object : AttemptNetworkPort {
                        override fun endpointSelfContained(endpoint: Iap2SenderSession.CarPlayEndpoint): Boolean =
                            usb != null || (endpoint.airPlayPort > 0 && EndpointHosts.hasUsable(endpoint.ipAddresses))

                        override fun hasUsableAddresses(endpoint: Iap2SenderSession.CarPlayEndpoint): Boolean =
                            usb != null || EndpointHosts.hasUsable(endpoint.ipAddresses)

                        override fun awaitInvite(
                            attempt: Attempt,
                            timeoutMillis: Long,
                        ): Boolean =
                            awaitCtrlInvite(
                                attempt.input.endpoint,
                                timeoutMillis,
                                { connectionSession.handoffCancelled(attempt) },
                            ) { millis ->
                                if (!attempt.scope.sleep(millis)) throw InterruptedException("attempt cancelled")
                            }

                        override fun resolve(
                            attempt: Attempt,
                            allowGatewayFallback: Boolean,
                        ): Iap2SenderSession.CarPlayEndpoint =
                            if (usb != null) {
                                attempt.input.endpoint
                            } else {
                                resolveEndpointHost(
                                    attempt.input.endpoint,
                                    attempt.input.source,
                                    allowGatewayFallback = allowGatewayFallback,
                                )
                            }

                        override fun wifiDetached(attempt: Attempt): Boolean =
                            usb == null && handoffOwnership.wifiDetached(attempt.input.endpoint.observation)

                        override fun mergePending(
                            attempt: Attempt,
                            resolved: Iap2SenderSession.CarPlayEndpoint,
                        ): Iap2SenderSession.CarPlayEndpoint {
                            if (usb != null) return resolved
                            var merged = resolved
                            pendingEndpointUpdate
                                .takeIf { it.endpoint.observation === attempt.input.endpoint.observation }
                                ?.let { late ->
                                    merged = preferEndpoint(late.endpoint, merged)
                                    appendLog(
                                        "AIRPLAY: 并入交接期间晚到的 0x4301 端点 → " +
                                            "${merged.ipAddresses.firstOrNull()}:${merged.airPlayPort}",
                                    )
                                    if (late.claimLease !== attempt.input.claimLease) {
                                        explicitStartScreenClaim.cancel(late.claimLease)
                                    }
                                }
                            return merged
                        }

                        override fun drainPending(client: AirPlayClient) {
                            if (usb == null) drainPendingEndpoint(client)
                        }
                    },
                join =
                    object : AttemptJoinPort {
                        override fun dispatch(
                            attempt: Attempt,
                            onResult: (Boolean) -> Unit,
                        ): Boolean =
                            if (usb != null) {
                                onResult(true)
                                true
                            } else {
                                dispatchJoinHandoff(attempt, onResult, replacementGeneration)
                            }

                        override fun reportJoinFailure(attempt: Attempt) = reportJoinFailure()

                        override fun recoverHandoff(
                            attempt: Attempt,
                            code: DiagnosticCode?,
                        ): Boolean = recoverHandoff(code)

                        override fun finishFailedJoin(attempt: Attempt) {
                            if (usb != null) {
                                finishUsbMediaJoinFailure(usb)
                            } else {
                                finishFailedJoinHandoff(attempt)
                            }
                        }

                        override fun cancelClaim(attempt: Attempt) = cancelJoinClaim(attempt)

                        override fun prepareDiscovery(attempt: Attempt): Boolean = usb != null || prepareAttemptDiscovery(attempt)
                    },
                clients =
                    object : AttemptClientPort {
                        override fun create(
                            attempt: Attempt,
                            endpoint: Iap2SenderSession.CarPlayEndpoint,
                            onMilestone: (ConnectionMilestone, String) -> Unit,
                        ): AirPlayClient? {
                            if (usb == null) {
                                val network = networkForPairing(attempt) ?: return null
                                dirtyRecovery(attempt.input.context).recoverBeforePairing(
                                    scope = attempt.scope,
                                    endpoint = endpoint,
                                    fallbackPeer = attempt.input.peerAddress,
                                    socketFactory = { network.socketFactory.createSocket() },
                                    stillBound = {
                                        currentClient == null &&
                                            wifiConnector?.networkFor(attempt.diagnosticAttempt) == network &&
                                            !connectionSession.handoffCancelled(attempt)
                                    },
                                )
                                if (networkForPairing(attempt) == null) return null
                            }
                            return createAttemptClient(attempt, endpoint, onMilestone, usb)
                        }

                        override fun runPairing(client: AirPlayClient): PairVerifyClient.ControlKeys? = client.runPairing()

                        override fun skipPairing(
                            client: AirPlayClient,
                            reason: String,
                        ) {
                            client.skipPairing(reason)
                        }

                        override fun reconnect(
                            client: AirPlayClient,
                            timeoutMillis: Int,
                        ): Boolean = client.reconnect(timeoutMillis)

                        override fun close(client: AirPlayClient) {
                            client.closeUnlessTeardown()
                        }

                        override fun runSetup(
                            client: AirPlayClient,
                            keys: PairVerifyClient.ControlKeys?,
                        ): AirPlayClient.SetupInfo? = client.runSetup(keys)

                        override fun retryWithPairing(
                            client: AirPlayClient,
                            windowMillis: Long,
                        ): PairVerifyClient.ControlKeys? = client.retryWithPairing(windowMillis)
                    },
                lifecycle =
                    object : AttemptLifecyclePort {
                        override fun releaseHandoff(attempt: Attempt) {
                            releaseHandoffOwnership(attempt.input.endpoint.observation)
                        }

                        override fun retireRound() {
                            clearStreamingInvite()
                            retireSession()
                        }

                        override fun setBtSessionActive(active: Boolean) {
                            BtSessionGate.sessionActive = active
                        }

                        override fun scheduleInviteRetry(attempt: Attempt): Boolean = usb == null && scheduleInviteRetry(attempt, round)

                        override fun setupRejected(
                            attempt: Attempt,
                            client: AirPlayClient,
                        ) {
                            if (!attempt.scope.isActive || client.teardownOwnsChannels) return
                            ui.phase(t(R.string.sc_setup_rejected))
                            ConnectionDiagnostics.timeline.finish(attempt.diagnosticAttempt, DiagnosticCode.SETUP_FAILED, true)
                            val tripped =
                                usb == null &&
                                    recordAutoReconnectOutcome(
                                        attempt.diagnosticAttempt,
                                        DiagnosticCode.SETUP_FAILED,
                                        attempt.input.peerAddress,
                                    )
                            appendLog("AIRPLAY: 会话建立失败——主动关闭控制通道，本轮结束")
                            ui.hint { t(R.string.sc_setup_rejected_hint) }
                            runCatching { client.closeUnlessTeardown() }
                            if (tripped && attempt.scope.isActive && !client.teardownOwnsChannels) {
                                appContext?.let { app ->
                                    Bg.run("auto-reconnect-trip") { disconnect(app, DiagnosticCode.SETUP_FAILED) }
                                }
                            }
                        }
                    },
                prefs =
                    object : PairingPreferences {
                        override fun allowPlainAfterFailure(): Boolean = appContext?.let(CompatibilityPrefs::plainFallback) == true
                    },
                output =
                    object : AttemptOutput {
                        override fun log(line: String) = appendLog(line)

                        override fun text(
                            id: Int,
                            vararg args: Any,
                        ): String = t(id, *args)

                        override val ui: SessionUiPort<DialogSpec>
                            get() = this@SessionController.ui

                        override fun stage(
                            attemptId: String,
                            stage: ConnectionStage,
                        ) = ConnectionDiagnostics.timeline.stage(attemptId, stage)

                        override val currentStage: ConnectionStage?
                            get() = ConnectionDiagnostics.timeline.snapshot()?.stage

                        override fun milestone(
                            attemptId: String,
                            milestone: ConnectionMilestone,
                            detail: String,
                        ) = ConnectionDiagnostics.timeline.milestone(attemptId, milestone, detail)

                        override fun note(
                            attemptId: String,
                            detail: String,
                        ) = ConnectionDiagnostics.timeline.note(attemptId, detail)

                        override fun finish(
                            attemptId: String,
                            code: DiagnosticCode,
                            failed: Boolean,
                        ) = ConnectionDiagnostics.timeline.finish(attemptId, code, failed)

                        override fun abandon(
                            attemptId: String,
                            cancelled: Boolean,
                            fallback: DiagnosticCode?,
                        ) = ConnectionDiagnostics.timeline.abandon(attemptId, cancelled, fallback)

                        override fun currentCode(attemptId: String): DiagnosticCode? = ConnectionDiagnostics.timeline.snapshot()?.code
                    },
                uptimeMillis = { SystemClock.uptimeMillis() },
                ctrlInviteWaitMs = CTRL_INVITE_WAIT_MS,
                pairingUpgradeWindowMs = PAIRING_UPGRADE_WINDOW_MS,
                initialSetupWindowMs = INITIAL_SETUP_WINDOW_MS,
            )

        fun startPreparedAttempt(facts: AttemptRunFacts) {
            Bg.run("airplay-pairing") {
                // 本轮自己的 client 身份：收尾时只读它，不能读 currentClient（重连后已指向新轮）。
                var attemptClient: AirPlayClient? = null
                var replacementProbe: ((Long) -> WifiConfirmation<Network>?)? = null
                val discoveryConnector = wifiConnector
                val joinGeneration = carWifiJoiner.currentJoinGeneration()
                try {
                    val discoveryWifi = endpoint.accessoryWifiOrNull()?.copy(observation = endpoint.observation)
                    if (usb == null &&
                        manualWifiRound == round &&
                        discoveryWifi != null &&
                        endpoint.observation != null &&
                        preferredInternetNetwork() == InternetNetwork.CAR &&
                        CompatibilityPrefs.discoveryWifiRetry(context)
                    ) {
                        replacementProbe =
                            discoveryConnector?.discoveryReplacementProbe(
                                diagnosticAttempt,
                                endpoint.ssid,
                                carWifiJoiner.effectiveSavedSecurityTypeOf(discoveryWifi),
                                endpoint.channel,
                                await = sessionCancelSignal::await,
                                credentialsCurrent = { activeReceiverObservations.canRediscover(discoveryWifi) },
                            )
                    }
                    val prepared = attemptRunner.prepare(attempt, facts)
                    if (prepared != null) {
                        val client = prepared.client
                        attemptClient = client
                        val setup = prepared.setup
                        val sessionKey = prepared.sessionKey

                        fun failMediaStartup(
                            code: DiagnosticCode,
                            detail: String = "",
                        ) {
                            var pendingTeardown: MediaFailureTeardown? = null
                            val epoch: Long
                            val identity: Any
                            val sender =
                                synchronized(this) {
                                    if (currentClient !== client) return
                                    epoch = client.connectionGeneration
                                    identity = client.controlIdentity
                                    ConnectionDiagnostics.timeline.finish(diagnosticAttempt, code, true, detail)
                                    if (usb == null &&
                                        scope.isActive &&
                                        recordAutoReconnectOutcome(diagnosticAttempt, code, peerAddress)
                                    ) {
                                        disconnect(context, code)
                                        return
                                    }
                                    videoSender.also {
                                        retireSession(closeClient = false, preserveScreenSocket = true)
                                        pendingTeardown = MediaFailureTeardown(scope, client)
                                        if (client.teardownOwnsChannels) mediaFailureTeardown = pendingTeardown
                                    }
                                }
                            try {
                                if (!client.controlChannelClosed) {
                                    client.teardownSession(epoch) { clearActiveSessionMarker(identity) }
                                }
                            } finally {
                                try {
                                    try {
                                        sender?.stop()
                                    } finally {
                                        client.closeIfCurrent(epoch)
                                    }
                                } finally {
                                    pendingTeardown?.let {
                                        it.completed.countDown()
                                        synchronized(this) {
                                            if (mediaFailureTeardown === it) mediaFailureTeardown = null
                                        }
                                    }
                                }
                            }
                        }
                        val dashboard = AtomicReference<DashboardProjection?>()
                        attemptMediaStartup.start(
                            attempt = attempt,
                            prepared = prepared,
                            port =
                                object : AttemptMediaStartupPort {
                                    override fun isCurrentClient(client: AirPlayClient): Boolean = currentClient === client

                                    override fun screenReturnPolicy(client: AirPlayClient): ReceiverCompatibility.Policy =
                                        currentScreenReturnPolicy(client)

                                    override fun onInitialNightMode(nightMode: Boolean?) {
                                        synchronized(receiverNightModeLock) {
                                            // 只记录；等本轮 source 创建并 claim 后再应用，避免误发到上一轮遗留 source。
                                            receiverNightMode = nightMode
                                        }
                                    }

                                    override fun onPreparedCredentials(
                                        sessionKey: ByteArray?,
                                        audioHost: String?,
                                    ) {
                                        currentSharedSecret = sessionKey
                                        currentAudioHost = audioHost
                                    }

                                    override fun prepareVideoSource(): Boolean {
                                        val videoSource = sessionVideoSource
                                        ConnectionDiagnostics.timeline.note(diagnosticAttempt, "VIDEO_SOURCE ${videoSource.id}")
                                        return videoSource == VideoSource.DASHBOARD
                                    }

                                    override fun wireEvents(
                                        attempt: Attempt,
                                        prepared: PreparedAttempt,
                                        useDashboard: Boolean,
                                    ) {
                                        val setup = prepared.setup
                                        val client = prepared.client
                                        val sessionKey = prepared.sessionKey
                                        attemptEventWiring.wire(
                                            scope = attempt.scope,
                                            setup = setup,
                                            client = client,
                                            sessionKey = sessionKey,
                                            isStaleClient = { currentClient !== client },
                                            counters =
                                                object : EventCommandRouter.EventCounters {
                                                    override var touchLogCount: Int
                                                        get() = this@SessionController.touchLogCount
                                                        set(value) {
                                                            this@SessionController.touchLogCount = value
                                                        }

                                                    override var consumerReleaseCount: Int
                                                        get() = this@SessionController.consumerReleaseCount
                                                        set(value) {
                                                            this@SessionController.consumerReleaseCount = value
                                                        }

                                                    override var iapEventMessageCount: Int
                                                        get() = this@SessionController.iapEventMessageCount
                                                        set(value) {
                                                            this@SessionController.iapEventMessageCount = value
                                                        }

                                                    override var forceKeyFrameCount: Int
                                                        get() = this@SessionController.forceKeyFrameCount
                                                        set(value) {
                                                            this@SessionController.forceKeyFrameCount = value
                                                        }

                                                    override var requestUiCount: Int
                                                        get() = this@SessionController.requestUiCount
                                                        set(value) {
                                                            this@SessionController.requestUiCount = value
                                                        }
                                                },
                                            nowUptimeMillis = { SystemClock.uptimeMillis() },
                                            useDashboard = useDashboard,
                                            currentDashboard = {
                                                dashboard.get()?.takeIf { dashboardProjection.get() === it }?.let { active ->
                                                    object : AttemptEventDashboard {
                                                        override val videoWidth: Int
                                                            get() = active.videoWidth

                                                        override val videoHeight: Int
                                                            get() = active.videoHeight

                                                        override fun sendTouch(
                                                            x: Int,
                                                            y: Int,
                                                            down: Boolean,
                                                        ): Boolean = active.sendTouch(x, y, down)

                                                        override fun key(keyCode: Int) {
                                                            active.key(keyCode)
                                                        }
                                                    }
                                                }
                                            },
                                            currentCarLife = {
                                                currentCarLifeSession?.let { session ->
                                                    val carLife =
                                                        projectionControls.currentSource()?.takeIf {
                                                            currentCarLifeSession === session
                                                        }
                                                    if (carLife == null) {
                                                        null
                                                    } else {
                                                        object : AttemptEventCarLife {
                                                            override val videoWidth: Int
                                                                get() = carLife.displayWidth

                                                            override val videoHeight: Int
                                                                get() = carLife.displayHeight

                                                            override fun sendTouch(
                                                                x: Int,
                                                                y: Int,
                                                                down: Boolean,
                                                            ): Boolean = carLife.sendTouch(x, y, down)

                                                            override fun sendHardKey(keyCode: Int): Boolean = carLife.sendHardKey(keyCode)
                                                        }
                                                    }
                                                }
                                            },
                                            currentVideoSender = { videoSender },
                                            audioEnabled = { audioEnabledForSession },
                                            audioStreamRunning = { audioSender?.isRunning == true },
                                            lastMediaPcmAtMs = { nativeAudioBridge?.lastMediaPcmAtMs ?: 0L },
                                            resolveScreenReturnRebuild = { requested ->
                                                ScreenReturnPolicy.rebuildStream(currentScreenReturnPolicy(client).screenReturn, requested)
                                            },
                                            appendLog = ::appendLog,
                                            routeCarMediaKey = ::routeCarMediaKey,
                                            routeCarNavigationKey = ::routeCarNavigationKey,
                                            onModesReplied = { reason ->
                                                this@SessionController.enqueueModesAssert(
                                                    client,
                                                    reason,
                                                    requestKeyFrame = false,
                                                    modesAlreadyReported = true,
                                                )
                                            },
                                            hidCalibration = { frame -> handleHidCalibrationFrame(client, frame) },
                                            enqueueModesAssert = { reason, requestKeyFrame, retakeScreen, rebuildStream ->
                                                this@SessionController.enqueueModesAssert(
                                                    client,
                                                    reason,
                                                    requestKeyFrame = requestKeyFrame,
                                                    retakeScreen = retakeScreen,
                                                    rebuildStream = rebuildStream,
                                                )
                                            },
                                            runBackground = { name, task -> Bg.run(name, task) },
                                            retryAudioAfterClaimReturned = {
                                                this@SessionController.retryAudioAfterClaimReturned(client)
                                            },
                                            rebuildAudioAfterBorrowReturned = {
                                                this@SessionController.rebuildAudioAfterBorrowReturned(client)
                                            },
                                            onTouchSent = { ReceiverDetectionRuntime.touch(client.currentEndpoint.observation) },
                                            onNightModeChanged = { nightMode ->
                                                val label = AirPlayNightMode.label(nightMode)
                                                synchronized(receiverNightModeLock) {
                                                    this@SessionController.receiverNightMode = nightMode
                                                    val carLife = projectionControls.currentSource()
                                                    if (carLife == null) {
                                                        appendLog("EVENT: 车机日夜模式 → $label，等待 CarWith 会话")
                                                    } else {
                                                        appendLog("EVENT: 车机日夜模式 → $label")
                                                        carLife.setNightMode(nightMode)
                                                    }
                                                }
                                            },
                                        )
                                    }

                                    override fun onRecordUnconfirmed() {
                                        ui.phase(t(R.string.sc_record_unconfirmed))
                                        ui.hint { t(R.string.sc_record_unconfirmed) }
                                    }

                                    override fun onRecordConfirmed(record: AirPlayClient.RecordedSession) {
                                        markActiveAirPlaySession(context, peerAddress, record)
                                    }

                                    override fun failMediaStartup(
                                        client: AirPlayClient,
                                        code: DiagnosticCode,
                                        detail: String,
                                    ) = failMediaStartup(code, detail)

                                    override fun buildScreenPlan(
                                        attempt: Attempt,
                                        client: AirPlayClient,
                                        setup: AirPlayClient.SetupInfo,
                                        host: String,
                                        screenPolicy: ReceiverCompatibility.Policy,
                                        useDashboard: Boolean,
                                        carLife: () -> CarLifeSession?,
                                        negotiation: CarWithVideoNegotiation.Decision,
                                        physicalLayoutFallback: ((VideoSender) -> Unit)?,
                                    ): BuiltScreenPlan {
                                        // 「显示」偏好：流画布/虚拟屏按车机分辨率百分比生成。
                                        // 只在会话建立时生效——编码器与虚拟屏尺寸此时定型；
                                        // 密度同步缩放，逻辑布局（dp）与 100% 完全一致。
                                        val scalePct = appContext?.let(DisplayPrefs::scalePercent) ?: 100
                                        val fps = appContext?.let(DisplayPrefs::fps) ?: 30
                                        val defaultRouteLogged = AtomicBoolean(false)
                                        val mediaConnectionGeneration = client.connectionGeneration
                                        return attemptScreenPlanFactory.build(
                                            attempt = attempt,
                                            client = client,
                                            setup = setup,
                                            host = host,
                                            screenPolicy = screenPolicy,
                                            useDashboard = useDashboard,
                                            scalePercent = scalePct,
                                            targetFps = fps,
                                            negotiation = negotiation,
                                            physicalLayoutFallback = physicalLayoutFallback,
                                            port =
                                                object : AttemptScreenPlanPort {
                                                    override var lastEnvironmentSampleAtMs: Long
                                                        get() = this@SessionController.lastEnvironmentSampleAt
                                                        set(value) {
                                                            this@SessionController.lastEnvironmentSampleAt = value
                                                        }

                                                    override fun carLife(): CarLifeSession? = carLife()

                                                    override fun currentCarLife(): CarLifeSession? = currentCarLifeSession

                                                    override fun currentProjectionSource(): ProjectionSource? =
                                                        projectionControls.currentSource()

                                                    override fun closeDashboard() {
                                                        dashboard.get()?.let {
                                                            if (dashboardProjection.compareAndSet(it, null)) it.close()
                                                        }
                                                    }

                                                    override fun isCurrentClient(): Boolean = currentClient === client

                                                    override fun isCurrentVideoSender(sender: VideoSender): Boolean = videoSender === sender

                                                    override fun currentNetwork(): Network? = wifiConnector?.currentNetwork

                                                    override fun currentCtrlInviteEvidence(): CtrlInviteEvidence<Network>? =
                                                        ctrlInviteEvidence?.evidence

                                                    override fun onScreenOutputSuspended(suspended: Boolean) {
                                                        ConnectionDiagnostics.timeline.screenOutput(diagnosticAttempt, suspended)
                                                    }

                                                    override fun onVideoFrameSent(bytes: Int) {
                                                        ConnectionDiagnostics.timeline.media(diagnosticAttempt, true, bytes)
                                                    }

                                                    override fun onFirstVideoFrame() {
                                                        val identityAtMediaReady = sessionIdentity()
                                                        val mediaIdentity =
                                                            SessionIdentity(
                                                                scope = attempt.realScope,
                                                                observation = endpoint.observation,
                                                                client = client,
                                                                generation = mediaConnectionGeneration,
                                                            )
                                                        commitSessionTransition(
                                                            SessionEvent.MediaReady(mediaIdentity),
                                                            identityAtMediaReady,
                                                        )
                                                        if (usb != null && usbMediaEndpoint === usb) {
                                                            val onMediaStarted = usbMediaStartedCallback
                                                            usbMediaStartedCallback = null
                                                            runCatching { onMediaStarted?.invoke() }.onFailure {
                                                                appendLog("USB-BENCH: 首帧状态通知失败：${it.message}")
                                                            }
                                                        }
                                                        // 真出画了：清空自动重连熔断计数（本轮已是健康会话）
                                                        appContext?.let { app ->
                                                            if (defaultRouteLogged.compareAndSet(false, true)) {
                                                                val mode = preferredInternetNetwork()
                                                                val effective = preferredEffectiveInternetNetwork()
                                                                val shizukuReady = sessionPolicyShizukuReady()
                                                                val projection = wifiConnector?.currentNetwork
                                                                val carSsid = boundCarSsid
                                                                Bg.run("projection-internet") {
                                                                    appendLog(
                                                                        ProjectionInternetStatus
                                                                            .read(
                                                                                context = app,
                                                                                preference = mode,
                                                                                projection = projection,
                                                                                carSsid = carSsid,
                                                                                shizukuReady = shizukuReady,
                                                                                effectivePreference = effective,
                                                                            ).logLine(),
                                                                    )
                                                                }
                                                            }
                                                            AutoReconnectGuard.recordHealthy(
                                                                app,
                                                                peerAddress,
                                                                diagnosticAttempt,
                                                            )
                                                        }
                                                    }

                                                    override fun onEnvironmentSampleDue() {
                                                        appContext?.let { app ->
                                                            Bg.run("stream-environment") {
                                                                appendLog("ENV: ${StreamEnvironment.describe(app)}")
                                                            }
                                                        }
                                                    }

                                                    override fun reportPanelExperiment(
                                                        target: Pair<Int, Int>,
                                                        actualWidth: Int,
                                                        actualHeight: Int,
                                                        lastReported: AtomicReference<Pair<Int, Int>?>,
                                                    ) = this@SessionController.reportPanelExperiment(
                                                        target,
                                                        actualWidth,
                                                        actualHeight,
                                                        lastReported,
                                                    )

                                                    override fun handleVideoEnded(capture: VideoEndCapture<VideoSender, CarLifeSession>) {
                                                        videoEndedHandling.handle(capture)
                                                        if (usb != null) {
                                                            finishUsbMediaBench(usb, DiagnosticCode.VIDEO_CLOSED)
                                                        }
                                                    }

                                                    override fun onScreenStreamEndedOnSameNetwork(
                                                        inviteBeforeStream: CtrlInviteEvidence<Network>?,
                                                    ) {
                                                        endedScreen = EndedScreen(client, inviteBeforeStream, handoffOwnership)
                                                        retryBufferedInvite(client)
                                                    }

                                                    override fun appendLog(line: String) = this@SessionController.appendLog(line)
                                                },
                                        )
                                    }

                                    override fun recordScreenGeometry(builtPlan: BuiltScreenPlan) {
                                        activeScalePercent = builtPlan.scalePercent
                                        activeTargetFps = builtPlan.targetFps
                                    }

                                    override fun createScreenSender(
                                        screenPlan: ScreenSenderPlan,
                                        screen: AirPlayClient.ScreenStreamInfo,
                                    ): VideoSender = streamPipeline.newScreenSender(screenPlan, screen)

                                    override fun publishVideoSender(sender: VideoSender) {
                                        videoSender = sender
                                    }

                                    override fun installScreenRecovery(
                                        plan: ScreenSenderPlan,
                                        client: AirPlayClient,
                                        carLife: () -> CarLifeSession?,
                                        sessionKey: ByteArray?,
                                        displayUuid: String?,
                                        rebuildOnResourceReturn: Boolean,
                                        useDashboard: Boolean,
                                    ) {
                                        streamPipeline.installRecovery(
                                            plan = plan,
                                            client = client,
                                            carLife = carLife,
                                            sessionKey = sessionKey,
                                            displayUuid = displayUuid,
                                            diagnosticAttempt = diagnosticAttempt,
                                            rebuildOnResourceReturn = rebuildOnResourceReturn,
                                            dashboard =
                                                if (useDashboard) {
                                                    object : DashboardScreenRecovery {
                                                        override fun isCurrent(): Boolean =
                                                            dashboard.get()?.let { dashboardProjection.get() === it } == true

                                                        override fun detachEncoder() {
                                                            dashboard.get()?.detachEncoder()
                                                        }

                                                        override fun attach(surface: Surface) {
                                                            checkNotNull(dashboard.get()).attach(surface)
                                                        }
                                                    }
                                                } else {
                                                    null
                                                },
                                            port =
                                                object : ScreenRecoveryPort {
                                                    override fun isScopeActive(): Boolean = scope.isActive

                                                    override fun isCurrentClient(client: AirPlayClient): Boolean = currentClient === client

                                                    override fun isClientCancelled(client: AirPlayClient): Boolean = client.cancelled

                                                    override fun phoneOwnsScreen(client: AirPlayClient): Boolean =
                                                        client.modes.phoneOwnsScreen

                                                    override fun teardownScreenStream(client: AirPlayClient): Boolean =
                                                        client.teardownScreenStream()

                                                    override fun runScreenStream(
                                                        client: AirPlayClient,
                                                        sessionKey: ByteArray?,
                                                        displayUuid: String?,
                                                    ): AirPlayClient.ScreenStreamInfo? = client.runScreenStream(sessionKey, displayUuid)

                                                    override fun record(client: AirPlayClient): Boolean = client.record()

                                                    override fun onScreenStreamRestored(client: AirPlayClient) {
                                                        client.modes.onScreenStreamRestored()
                                                    }
                                                },
                                        )
                                    }

                                    override fun suspendScreen(): Boolean = streamPipeline.suspendScreenOrNull()?.invoke() == true

                                    override fun startDashboardVideo(
                                        attempt: Attempt,
                                        client: AirPlayClient,
                                        sessionVideoSender: VideoSender,
                                        width: Int,
                                        height: Int,
                                    ): Boolean {
                                        val projection = DashboardProjection(context.applicationContext, width, height, ::appendLog)
                                        dashboard.set(projection)
                                        synchronized(this@SessionController) {
                                            if (connectionSession.handoffCancelled(attempt) ||
                                                currentClient !== client ||
                                                videoSender !== sessionVideoSender
                                            ) {
                                                projection.close()
                                                return false
                                            }
                                            dashboardProjection.getAndSet(projection)?.close()
                                        }
                                        if (!sessionVideoSender.start(projection::attach)) {
                                            ui.hint { t(R.string.car_dashboard_unavailable) }
                                            failMediaStartup(DiagnosticCode.SETUP_FAILED, "Could not start custom dashboard display")
                                            return false
                                        }
                                        synchronized(this@SessionController) {
                                            if (connectionSession.handoffCancelled(attempt) ||
                                                currentClient !== client ||
                                                videoSender !== sessionVideoSender
                                            ) {
                                                return false
                                            }
                                            StreamingWifiLock.acquire(context)
                                            // 会话推流期间启用「常亮+暗幕」：保持系统交互态，
                                            // 避免自动息屏后依赖后台 CPU 唤醒锁
                                            ScreenDimmer.setSessionActive(true)
                                            onStreamingBtCoexStarted(context)
                                            streamingDiagnosticAttempt = diagnosticAttempt
                                            ScreenLockMonitor.start(
                                                context,
                                                log = ::appendLog,
                                                note = { ConnectionDiagnostics.timeline.note(diagnosticAttempt, it) },
                                            )
                                        }
                                        return true
                                    }

                                    override fun markCarWithStage() {
                                        ConnectionDiagnostics.timeline.stage(diagnosticAttempt, ConnectionStage.CARWITH)
                                    }

                                    override fun createFormalCarLifeSession(
                                        dimensions: Pair<Int, Int>,
                                        preferVehicleResolution: Boolean,
                                    ): CarLifeSession =
                                        streamPipeline.newFormalSession(
                                            context.applicationContext as android.app.Application,
                                            dimensions,
                                            preferVehicleResolution = preferVehicleResolution,
                                            enableCarLifeHud = carWithRouteGuidanceEnabled(),
                                            preferPhoneMic = currentClient?.stagedReceiverCompatibility()?.preferCarWithPhoneMic == true,
                                        )

                                    override fun claimCarLife(carLifeSession: CarLifeSession): Boolean {
                                        val claimed = streamPipeline.claim(CarLifeSessionRegistry.Owner.FORMAL, carLifeSession)
                                        if (claimed) {
                                            synchronized(receiverNightModeLock) {
                                                applyClaimNightMode(receiverNightMode, projectionControls)
                                            }
                                        }
                                        return claimed
                                    }

                                    override fun onCarWithVideoStarted(
                                        sessionVideoSender: VideoSender,
                                        carLifeSession: CarLifeSession,
                                    ) {
                                        // 入网已完成，此时才拿低延迟锁（持锁会让入网所需的 Wi‑Fi 扫描失败）
                                        StreamingWifiLock.acquire(context)
                                        // 会话推流期间启用「常亮+暗幕」，保持系统交互态，避免自动息屏（同 startDashboardVideo）
                                        ScreenDimmer.setSessionActive(true)
                                        onStreamingBtCoexStarted(context)
                                        streamingDiagnosticAttempt = diagnosticAttempt
                                        // 锁屏/息屏/Doze 迁移写进日志与时间线（锁屏退出的定位依据，只读不改状态）
                                        ScreenLockMonitor.start(
                                            context,
                                            log = ::appendLog,
                                            note = { ConnectionDiagnostics.timeline.note(diagnosticAttempt, it) },
                                        )
                                        streamPipeline.publishOutput(diagnosticAttempt, sessionVideoSender)
                                        // 在 CarWith 启动前布防：CarWith 可能在 start() 内就恢复媒体，
                                        // 启动后再取 nowPlaying 会把自动播放误当成“连接前已在播放”。
                                        projectionControls.currentSource()?.let { armAutoPlayBehavior(it, scope) }
                                    }

                                    override fun onVideoReady(client: AirPlayClient) {
                                        client.claimInitialScreenWhenVideoReady()
                                    }

                                    override fun startCarLife(carLifeSession: CarLifeSession): Boolean = carLifeSession.start()

                                    override fun onCarWithStartFailed(
                                        client: AirPlayClient,
                                        sessionVideoSender: VideoSender,
                                        carLifeSession: CarLifeSession,
                                        claimed: Boolean,
                                    ) {
                                        stopAutoPlayWatch()
                                        streamPipeline.clearOutputIf(sessionVideoSender)
                                        streamPipeline.release(carLifeSession)
                                        failMediaStartup(if (claimed) DiagnosticCode.CARWITH_FAILED else DiagnosticCode.CARWITH_BUSY)
                                    }

                                    override fun restartCarWithAtBaseline(
                                        attempt: Attempt,
                                        client: AirPlayClient,
                                        expectedSender: VideoSender,
                                        baseline: CarWithVideoNegotiation.Decision,
                                        currentCarLife: () -> CarLifeSession?,
                                        onRebound: (CarLifeSession) -> Unit,
                                        onFailure: () -> Unit,
                                    ) {
                                        Bg.run("carwith-layout-baseline") {
                                            fun ownsSender(): Boolean =
                                                attempt.scope.isActive &&
                                                    currentClient === client &&
                                                    videoSender === expectedSender &&
                                                    expectedSender.isRunning &&
                                                    currentCarLife() === streamPipeline.currentFormalSession() &&
                                                    client.sessionActive &&
                                                    !client.controlChannelClosed

                                            if (!ownsSender()) return@run
                                            val replacement =
                                                streamPipeline.newFormalSession(
                                                    context.applicationContext as android.app.Application,
                                                    baseline.width to baseline.height,
                                                    preferVehicleResolution = baseline.declareDisableResolutionOption,
                                                    enableCarLifeHud = carWithRouteGuidanceEnabled(),
                                                    preferPhoneMic = client.stagedReceiverCompatibility().preferCarWithPhoneMic,
                                                )
                                            val restarted =
                                                runCatching {
                                                    streamPipeline.restartFormalWithBaseline(
                                                        attempt = attempt.diagnosticAttempt,
                                                        expectedSender = expectedSender,
                                                        replacement = replacement,
                                                        canRestart = ::ownsSender,
                                                        onRebound = { rebound ->
                                                            synchronized(receiverNightModeLock) {
                                                                receiverNightMode?.let { projectionControls.setNightMode(it) }
                                                            }
                                                            onRebound(rebound)
                                                            appendLog(
                                                                "DISPLAY: 物理比例布局回退，重新请求 CarWith " +
                                                                    "${baseline.width}x${baseline.height}",
                                                            )
                                                        },
                                                    )
                                                }.getOrElse { error ->
                                                    appendLog(
                                                        "CARLIFE: 按原尺寸重新连接失败 - " +
                                                            "${error.javaClass.simpleName}",
                                                    )
                                                    false
                                                }
                                            if (!restarted) {
                                                // newFormalSession 会登记 source 绑定；任何未成功重绑的路径都必须清掉，
                                                // 包括 runCatching 捕获的异常和提前返回 false。
                                                streamPipeline.release(replacement)
                                                if (ownsSender()) onFailure()
                                            }
                                        }
                                    }

                                    override fun startInitialAudio(
                                        client: AirPlayClient,
                                        sessionKey: ByteArray?,
                                        host: String,
                                    ): Boolean =
                                        startAudioAndRecord(
                                            context,
                                            client,
                                            sessionKey,
                                            host,
                                            "AUDIO: 音频流已加入——检查会话激活",
                                            recordAfterSetup = false,
                                        )

                                    override fun audioEnabled(): Boolean = audioEnabledForSession

                                    override fun reportAudioUnavailable() {
                                        ConnectionDiagnostics.timeline.issue(diagnosticAttempt, DiagnosticCode.AUDIO_UNAVAILABLE)
                                    }

                                    override fun appendLog(line: String) = this@SessionController.appendLog(line)
                                },
                        )
                    }
                } catch (error: Throwable) {
                    // 配对线程任何异常都不能留下「已有会话在处理中」的卡死状态
                    appendLog("AIRPLAY: 配对线程异常 - ${error.message ?: error.javaClass.simpleName}")
                    // 只记异常，不在此结束本轮：finally 按阶段/取消原因统一判定结果
                    ConnectionDiagnostics.timeline.note(diagnosticAttempt, "EXCEPTION ${error.stackTraceToString()}")
                } finally {
                    var recovered = false
                    var retryDiscovery = false
                    var pending: PendingCarPlayEndpoint? = null
                    var lateRetryLease: ExplicitStartScreenClaim.Lease? = null
                    try {
                        // 配对未成功建立推流（fail/异常/start 失败提前退出）时解除静默降噪，
                        // 否则 BT-C 会永久停在门闸外、连真车路径失效。
                        // 推流活跃时保持关闭，由 VideoSender.onEnded（推流终止）负责解除。
                        if (scope.isCurrent && videoSender?.isRunning != true) {
                            ConnectionDiagnostics.timeline.abandon(
                                diagnosticAttempt,
                                !scope.isActive,
                                if (!facts.airPlayConnected.get() && scope.isActive) DiagnosticCode.AIRPLAY_CONNECT_FAILED else null,
                                cancelReason = scope.cancelReason,
                            )
                            // 配对/加入/异常等失败都从这里收尾，且不经过 disconnect：按实际结束码记账。
                            val abandonCode = ConnectionDiagnostics.timeline.snapshot()?.code
                            recovered =
                                if (usb == null) {
                                    recoverHandoff(abandonCode, retry = !facts.airPlayConnected.get())
                                } else {
                                    false
                                }
                            BtSessionGate.sessionActive = false
                            if (usb != null && usbMediaEndpoint === usb) {
                                finishUsbMediaBench(usb, abandonCode ?: DiagnosticCode.CONNECTION_INCOMPLETE)
                            }
                        }
                    } finally {
                        val canReplayPending =
                            scope.isCurrent && videoSender?.isRunning != true
                        pending =
                            pendingEndpointUpdate.takeIfAndRelease(
                                matches = {
                                    canReplayPending &&
                                        !recovered &&
                                        scope.isActive &&
                                        it.endpoint.observation === endpoint.observation
                                },
                                release = ::releaseHandoff,
                                beforeRelease = { queuedEndpoint ->
                                    if (queuedEndpoint != null) {
                                        explicitStartScreenClaimRetries.begin(queuedEndpoint.claimLease)
                                        lateRetryLease = queuedEndpoint.claimLease
                                    }
                                },
                                afterRelease = { queuedEndpoint ->
                                    if (shouldCancelExplicitStartScreenClaim(
                                            recovered = recovered,
                                            pendingEndpoint = queuedEndpoint != null,
                                            retryScheduled = facts.inviteRetryScheduled,
                                            bluetoothRetryDeferred =
                                                explicitStartScreenClaim.isBluetoothRetryDeferred(explicitStartScreenClaimLease),
                                        )
                                    ) {
                                        retryDiscovery =
                                            !recovered &&
                                            queuedEndpoint == null &&
                                            attemptClient == null &&
                                            scope.canRecoverWifiLoss &&
                                            replacementProbe != null &&
                                            discoveryConnector != null
                                        if (!retryDiscovery) explicitStartScreenClaim.cancel(explicitStartScreenClaimLease)
                                    }
                                },
                            )
                    }
                    // 结束事件的来源身份：本轮自己的 scope/client/generation。currentClient 在重连后已指向新轮，
                    // 用它会把旧轮结束误归因/误判为当前轮。本轮从未产出 client 时 client/generation 为空，
                    // 只保留 scope 硬门（identityComplete=false），由纯转换显式按 scope 归属。
                    val attemptEndGeneration = attemptClient?.connectionGeneration
                    val attemptEndIdentity =
                        SessionIdentity(
                            scope = scope,
                            observation = endpoint.observation,
                            client = attemptClient,
                            generation = attemptEndGeneration,
                        )
                    val currentIdentityAtEnd = sessionIdentity()
                    commitSessionTransition(
                        SessionEvent.AttemptEnded(
                            identity = attemptEndIdentity,
                            outcome = if (pending != null) AttemptOutcome.PAIRING_FAILED else AttemptOutcome.OTHER_FAILURE,
                            scopeActive = attempt.scope.isActive,
                            cancelled = !attempt.scope.isActive,
                            recovered = recovered,
                            pendingEndpoint = pending != null,
                            identityComplete = attemptClient != null && attemptEndGeneration != null,
                            bluetoothActive = bluetoothServer?.isRunning == true || bluetoothClient?.isRunning == true,
                        ),
                        currentIdentityAtEnd,
                    )
                    // 收尾竞态：晚到 0x4301 若恰好在「配对已失败、互斥尚未释放」的
                    // 窗口内到达，会被暂存但没人消费。此处补投一次——车机等 15s
                    // 无人连入就拆链，错过这一投就是整轮失败（2026-10-18 分析）。
                    if (pending != null && scope.isActive) {
                        appendLog(">>> 收尾时发现暂存的晚到 0x4301——立即按新端点重走一轮")
                        Bg.run("late-endpoint-retry") {
                            var admitted = false
                            try {
                                admitted =
                                    onCarPlayEndpoint(
                                        pending.endpoint,
                                        "0x4301 晚到（本轮收尾补投）",
                                        claimLease = pending.claimLease,
                                        round = pending.round,
                                        credentialsRefreshed = pending.credentialsRefreshed,
                                    )
                            } finally {
                                explicitStartScreenClaimRetries.finish(admitted, lateRetryLease) { failedLeases ->
                                    if (!sessionStarting.get() &&
                                        !handoffOwnership.owns(pending.endpoint.observation) &&
                                        pendingStartSessionEndpoint.get()?.endpoint !== pending.endpoint
                                    ) {
                                        failedLeases
                                            .filterNot(explicitStartScreenClaim::isBluetoothRetryDeferred)
                                            .forEach(explicitStartScreenClaim::cancel)
                                    }
                                }
                            }
                        }
                    } else if (lateRetryLease != null) {
                        explicitStartScreenClaimRetries.finish(false, lateRetryLease) { failedLeases ->
                            failedLeases
                                .filterNot(explicitStartScreenClaim::isBluetoothRetryDeferred)
                                .forEach(explicitStartScreenClaim::cancel)
                        }
                    }
                    if (retryDiscovery && replacementProbe != null && discoveryConnector != null) {
                        var admitted = false
                        try {
                            admitted = retryDiscoveryOnReplacement(attempt, round, discoveryConnector, joinGeneration, replacementProbe)
                        } finally {
                            if (!admitted) cancelJoinClaim(attempt)
                        }
                    }
                }
            }
        }
        // 先绑网络再解析端点：mDNS 组播跟随 bindProcessToNetwork 的网络，解析放前面
        // 只会拿到旧网络的结果（此前靠 resolveEndpointHost 内部重试掩盖，白等数秒）。
        // 绑定完成后再并行做三件事：ctrl 广播针对新网络重注册、后台发现 _airplay._tcp、
        // 等车机 ctrl 邀请（车机已发现我们的权威信号）。
        return attemptRunner.joinWifi(attempt, ::startPreparedAttempt)
    }

    private fun retryDiscoveryOnReplacement(
        attempt: Attempt,
        round: Long,
        connector: WifiCarPlayConnector,
        joinGeneration: Long,
        probe: (Long) -> WifiConfirmation<Network>?,
    ): Boolean {
        val endpoint = attempt.input.endpoint
        val observation = endpoint.observation ?: return false
        val wifi = endpoint.accessoryWifiOrNull()?.copy(observation = observation) ?: return false
        val scope = attempt.scope

        fun current(): Boolean =
            !connectCancelled &&
                !isDisconnecting() &&
                connectionSession.roundToken() == round &&
                manualWifiRound == round &&
                attemptRegistry.activeScope() === scope &&
                isActiveObservation(observation) &&
                carWifiJoiner.currentJoinGeneration() == joinGeneration &&
                activeReceiverObservations.canRediscover(wifi) &&
                matchesActivePeer(attempt.input.peerAddress) &&
                usbMediaEndpoint == null &&
                wifiConnector === connector &&
                connector.currentNetwork == null &&
                currentClient == null &&
                videoSender?.isRunning != true &&
                ConnectionDiagnostics.timeline.snapshot()?.let {
                    it.id == scope.id && it.stage == ConnectionStage.DISCOVERY && it.code == DiagnosticCode.WIFI_LOST
                } == true

        val confirmed =
            discoveryWifiRetry.await(
                round,
                scope,
                current = { !sessionStarting.get() && current() },
                probe = probe,
                now = SystemClock::uptimeMillis,
                sleep = sessionCancelSignal::sleep,
            ) ?: return false
        if (!handoffOwnership.begin(observation, ownerContext = attempt.input.claimLease)) return false
        if (!scope.canRecoverWifiLoss || !current() || !confirmed.isValid(connector)) {
            releaseHandoffOwnership(observation)
            return false
        }
        appendLog("WIFI: 发现期间已核验同一接入点的新网络——重新发现一次")
        return onCarPlayEndpoint(
            discoveryWifiRetry.endpointForRediscovery(endpoint),
            "车机热点重建",
            ownershipPreAcquired = true,
            verifiedCurrentNetwork = confirmed,
            claimLease = attempt.input.claimLease,
            round = round,
            replacementGeneration = joinGeneration,
        )
    }

    /**
     * P1 的可执行选择 seam：实验开走严格端点查询，关走旧 lookup，非 KNOWN_SSID 不查缓存。
     * 由 [dispatchJoinHandoff] 生产调用，测试用 fake lambda 固定 source/flag/stale 语义。
     */

    /** 可注入的 identity 输入 seam；生产 request 与测试共用。 */
    internal data class HandoffIdentityInputs(
        val endpointChanged: Boolean,
        val endpointFingerprint: String?,
        val targetSecurityType: Int?,
        val targetChannel: Int?,
        val experimental: Boolean,
    )

    internal fun resolveHandoffIdentityInputs(
        cache: WifiCredentialCache,
        experimentEnabled: Boolean,
        targetBinding: String?,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
    ): HandoffIdentityInputs {
        val endpointChanged =
            experimentEnabled && cache.endpointChangedSinceBound(targetBinding, endpoint)
        val endpointFingerprint = if (experimentEnabled) cache.endpointFingerprint(endpoint) else null
        val targetSecurityType =
            if (experimentEnabled) {
                (endpoint.accessoryWifiOrNull()?.securityType ?: endpoint.securityType.takeIf { it in 1..4 })
            } else {
                null
            }
        return HandoffIdentityInputs(
            endpointChanged = endpointChanged,
            endpointFingerprint = endpointFingerprint,
            targetSecurityType = targetSecurityType,
            targetChannel = if (experimentEnabled) endpoint.channel.takeIf { it in 1..233 } else null,
            experimental = experimentEnabled,
        )
    }

    internal fun resolveHandoffCacheLookup(
        experimentEnabled: Boolean,
        sourceKind: WifiCredentialSource,
        legacyLookup: () -> Iap2SenderSession.WifiConfiguration?,
        endpointLookup: () -> WifiCredentialLookup,
    ): WifiCredentialLookup =
        if (sourceKind == WifiCredentialSource.KNOWN_SSID) {
            if (experimentEnabled) endpointLookup() else WifiCredentialLookup(legacyLookup(), stale = false)
        } else {
            WifiCredentialLookup(null, stale = false)
        }

    private fun dispatchJoinHandoff(
        attempt: Attempt,
        onResult: (Boolean) -> Unit,
        replacementGeneration: Long? = null,
    ): Boolean {
        val endpoint = attempt.input.endpoint
        val source = attempt.input.source
        val scope = attempt.scope
        val targetBinding = wifiCacheBinding(endpoint.observation)
        val sourceKind =
            when {
                endpoint.hasCompleteWifiCredentials -> WifiCredentialSource.ACCESSORY
                endpoint.wifiCredentialSource == WifiCredentialSource.KNOWN_SSID -> WifiCredentialSource.KNOWN_SSID
                endpoint.wifiCredentialSource == WifiCredentialSource.CURRENT_NETWORK -> WifiCredentialSource.CURRENT_NETWORK
                else -> WifiCredentialSource.NONE
            }
        // 实验关闭保留原 lookup 调用（源码契约与旧行为）；开启时改用严格端点查询：
        // UUID/公钥、security、channel 或凭据摘要变化会显式返回 stale，不让旧密码进入 JOIN_CACHED。
        val cachedLookup =
            resolveHandoffCacheLookup(
                experimentEnabled = CompatibilityPrefs.credentialIdentityRuntime,
                sourceKind = sourceKind,
                legacyLookup = { wifiCredentialCache.lookup(targetBinding, endpoint.ssid) },
                endpointLookup = { wifiCredentialCache.lookupEndpointState(targetBinding, endpoint) },
            )

        val experimentalIdentity = CompatibilityPrefs.credentialIdentityRuntime
        val identityInputs =
            resolveHandoffIdentityInputs(
                cache = wifiCredentialCache,
                experimentEnabled = experimentalIdentity,
                targetBinding = targetBinding,
                endpoint = endpoint,
            )
        val endpointChanged = identityInputs.endpointChanged
        val endpointFingerprint = identityInputs.endpointFingerprint
        val targetSecurityType = identityInputs.targetSecurityType
        val targetChannel = identityInputs.targetChannel
        val recordBoundEndpoint: (() -> Unit)? =
            if (experimentalIdentity) {
                ({ wifiCredentialCache.rememberBoundEndpoint(targetBinding, endpoint) })
            } else {
                null
            }
        val accessoryWifiConfig = endpoint.accessoryWifiOrNull()?.copy(observation = endpoint.observation)
        val cachedWifiConfig = cachedLookup.configuration?.copy(observation = endpoint.observation)
        val joinWifi = accessoryWifiConfig ?: cachedWifiConfig?.takeUnless { cachedLookup.stale || endpointChanged }
        return carWifiJoiner.dispatchHandoff(
            CarWifiHandoffRequest(
                sourceLabel = source,
                source =
                    when (sourceKind) {
                        WifiCredentialSource.ACCESSORY -> CarWifiHandoffSource.ACCESSORY
                        WifiCredentialSource.KNOWN_SSID -> CarWifiHandoffSource.KNOWN_SSID
                        WifiCredentialSource.CURRENT_NETWORK -> CarWifiHandoffSource.CURRENT_NETWORK
                        WifiCredentialSource.NONE -> CarWifiHandoffSource.NONE
                    },
                ssid = endpoint.ssid,
                accessoryWifi = accessoryWifiConfig,
                cachedWifi = cachedWifiConfig,
                staleCachedCredentials = cachedLookup.stale,
                targetBinding = targetBinding,
                endpointChanged = endpointChanged,
                endpointFingerprint = endpointFingerprint,
                targetSecurityType = targetSecurityType,
                targetChannel = targetChannel,
                onBound = recordBoundEndpoint,
                verifiedCurrentNetwork = attempt.input.verifiedCurrentNetwork?.network,
                currentConfirmation = attempt.input.verifiedCurrentNetwork,
                replacementGeneration = replacementGeneration,
                requireCurrentBinding = attempt.input.requireCurrentBinding,
                pendingEndpoint = pendingEndpointPort(endpoint, source),
                targetCurrent = { scope.isCurrent },
                scopeActive = { scope.isActive },
                retryCancelled = { !scope.isActive || appContext?.let(AutoConnectPrefs::enabled) != true },
                manualConnection = { manualWifiRound == connectionSession.roundToken() },
                handoffCancelled = { connectionSession.handoffCancelled(attempt) },
                sleep = { millis -> scope.sleep(millis) },
                awaitLatch = { latch, millis -> scope.await(latch, millis) },
                freshInvite = { receiverHasInvited(endpoint.observation) },
                continueWithNetwork = onResult,
                releaseHandoff = { releaseHandoffOwnership(endpoint.observation) },
                clearCachedCredentials = { wifiCredentialCache.clear() },
                inviteNetwork = { verifiedInviteNetwork(endpoint.observation) },
                detached = { handoffOwnership.wifiDetached(endpoint.observation) },
                earlyJoin = joinWifi?.let { activeReceiverObservations.wifiJoin(it) },
                reserveJoin = { proposed, retryOf ->
                    if (joinWifi ==
                        null
                    ) {
                        proposed
                    } else {
                        activeReceiverObservations.startWifiJoin(joinWifi, proposed, retryOf, retryBroadcast = false)
                    }
                },
            ),
        )
    }

    private fun finishFailedJoinHandoff(attempt: Attempt) {
        val endpoint = attempt.input.endpoint
        val source = attempt.input.source
        val late = completePendingOrRelease(endpoint) { releaseHandoffOwnership(endpoint.observation) }
        if (late != null) {
            appendLog(">>> [$source] 网络交接失败时收到完整 0x4301——接替本轮连接")
            onCarPlayEndpoint(
                late.endpoint,
                "$source/交接失败晚到0x4301",
                ownershipPreAcquired = true,
                claimLease = late.claimLease,
                round = late.round,
                credentialsRefreshed = late.credentialsRefreshed,
            )
        } else {
            cancelJoinClaim(attempt)
        }
    }

    private fun cancelJoinClaim(attempt: Attempt) {
        if (!explicitStartScreenClaim.isBluetoothRetryDeferred(attempt.input.claimLease)) {
            explicitStartScreenClaim.cancel(attempt.input.claimLease)
        }
    }

    private fun prepareAttemptDiscovery(attempt: Attempt): Boolean =
        wifiHandoffGuard.runIfActive({ connectionSession.handoffCancelled(attempt) }) {
            val network = wifiConnector?.claimNetwork(attempt.diagnosticAttempt)
            if (network == null) {
                stopOnWifiLoss(attempt.scope, attempt.input.endpoint.ssid)
                return@runIfActive
            }
            attempt.input.socketLease?.observeClaimedNetwork(network)
            ctrlAdvertiser?.ensureForNetwork(attempt.input.endpoint.ssid, force = true, network = network)
            endpointBrowser?.restart()
        }

    /** 等待已知 SSID 时，把晚到完整 0x4301 交回上层接替（端点对象不进入 net）。 */
    private fun pendingEndpointPort(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
    ): CarWifiPendingEndpointPort =
        object : CarWifiPendingEndpointPort {
            override fun tryContinueDuringWait(onClaimed: () -> Unit): Boolean = continueWithLateEndpoint(endpoint, source, onClaimed)

            override fun tryContinueBeforeTimeout(onClaimed: () -> Unit): Boolean = continueWithLateEndpoint(endpoint, source, onClaimed)
        }

    private fun continueWithLateEndpoint(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        onClaimed: () -> Unit,
    ): Boolean {
        val late = completePendingFor(endpoint) ?: return false
        onClaimed()
        onCarPlayEndpoint(
            late.endpoint,
            "$source/手动入网晚到0x4301",
            ownershipPreAcquired = true,
            claimLease = late.claimLease,
            round = late.round,
            credentialsRefreshed = late.credentialsRefreshed,
        )
        return true
    }

    /** 触摸/隧道事件低频计数（迁移自 MainActivity 字段，保持日志节流行为一致）。 */
    @Volatile
    private var touchLogCount = 0

    /** 车机媒体键「释放」报文计数（值为 0 的 1 字节报告，静默丢弃，仅计数备查）。 */
    @Volatile
    private var consumerReleaseCount = 0

    /** 车机 requestUI 计数（用户点 CarPlay 图标的次数；反复点通常意味着没切到 CarPlay 画面）。 */
    @Volatile
    private var requestUiCount = 0

    /** 上次记录推流环境（Wi-Fi/温控/电量）的时刻；0 = 本轮尚未记录。 */
    @Volatile
    private var lastEnvironmentSampleAt = 0L

    /** 车机 forceKeyFrame 计数（日志限流用）。 */
    @Volatile
    private var forceKeyFrameCount = 0

    @Volatile
    private var iapEventMessageCount = 0

    private fun onStreamingBtCoexStarted(context: Context) {
        bleCarPlayDiscovery?.stop()
        if (BtEnhancementPrefs.btWifiCoexGuard(context)) {
            BtCoexGuard.onStreamingStarted(context, ::appendLog)
        }
        if (BtEnhancementPrefs.rootBleScanThrottle(context)) {
            BtRootEnhancements.requestBleScanSuppression(context, ::appendLog)
        }
    }
}

/** 配对失败后的兜底路径决策（纯函数，真机抓包场景由 PairingFallbackTest 钉死）。 */
internal data class PairingFallback(
    /** 「断 BT 复现控制结束再试」二段 hack（仅测试台 DiPlay 形态）。 */
    val useBtRetireHack: Boolean,
    /** et=NONE 明文会话降级，只接受能力声明或明确不支持配对的证据。 */
    val usePlainSession: Boolean,
)

/**
 * 403 不代表支持明文或应该断蓝牙：原厂接收端可能尚未就绪，软件接收端也可能拒绝
 * 不匹配的设备身份。能力声明、接收端例外及失败事实由统一兼容策略共同决策。
 */
internal fun pairingFallback(
    keysEstablished: Boolean,
    noPairing: Boolean,
    pairSetupRejected: Boolean,
    pairingForbidden: Boolean,
    attemptedPairing: Boolean,
    pairingUnsupported: Boolean,
    policy: ReceiverCompatibility.Policy = ReceiverCompatibility.resolve(ReceiverProfile.Signals()),
    allowPlainAfterFailure: Boolean = false,
): PairingFallback {
    val decision =
        ReceiverCompatibility.pairingFallback(
            policy,
            keysEstablished,
            noPairing,
            pairSetupRejected,
            pairingForbidden,
            attemptedPairing,
            pairingUnsupported,
            allowPlainAfterFailure,
        )
    return PairingFallback(decision.useBtRetireHack, decision.usePlainSession)
}

/** [requestUiAudioDecision] 的结果。 */
internal data class RequestUiAudioDecision(
    /** 是否在 requestUI 的 modesChanged 里把主音频（resourceID=2）声明给手机。 */
    val takeMainAudio: Boolean,
    /** 是否应后台重试建立音频流（此前 SETUP 因车机高约束占用主音频被推迟）。 */
    val retryAfterPendingClaim: Boolean,
)

/**
 * 用户点 CarPlay 图标（`requestUI`）时的主音频决策。
 *
 * [audioEnabled] 只是用户在「启动连接」里的选择，不代表本轮音频流已建立：无共享密钥、
 * 无投屏授权或所有音频档位 SETUP 失败时 `startAudioChannel` 都返回 false，发送器不存在。
 * 此时若在 modesChanged 里把主音频声明给手机，车机会停掉自己的音频，而 CarPlay 没有
 * 发送端接替——重进 CarPlay 后静音，或抢走车机正在播放的本地音频。因此只在
 * [audioStreamRunning] 时随 requestUI 接管主音频。
 *
 * [audioClaimAwaitingReturn] 表示音频 SETUP 因车机以高于 userInitiated 的约束持有/借用
 * 主音频而推迟。这条路径不在这里声明归属，而是交给 [retryAfterPendingClaim] 的后台重试，
 * 由 `ModeArbiter.onAudioStreamStarting()` 按重试时的约束决定是否接管（倒车提示音等不抢）。
 */
internal fun requestUiAudioDecision(
    audioEnabled: Boolean,
    audioStreamRunning: Boolean,
    audioClaimAwaitingReturn: Boolean,
): RequestUiAudioDecision =
    RequestUiAudioDecision(
        takeMainAudio = audioStreamRunning,
        retryAfterPendingClaim = audioEnabled && !audioStreamRunning && audioClaimAwaitingReturn,
    )

/** 占位标签只能作为本次绑定键，不能伪装成后续轮次可复用的真实 SSID。 */
internal fun usableKnownCarSsid(
    bound: String?,
    last: String?,
): String? =
    listOf(bound, last)
        .firstOrNull { !it.isNullOrBlank() && it != SessionController.INVITED_WIFI_LABEL }

/**
 * 端点交付前失败时，是否应结束当前时间线并计入自动重连熔断。
 *
 * 只收尾仍能继续的轮次：已失败/已结束的轮次不再覆盖记录；已经推进到 DISCOVERY
 * 及以后的轮次说明端点早已交付（那属于 `onLinkClosed` 的语义），这里不重复处理。
 * [waitingForLateEndpoint] 为 true 表示本轮已收到**空端点**、正在有意等待晚到的
 * 0x4301——它同样停在 waiting+BLUETOOTH，但必须由 `watchForPendingStartSession`
 * 自己收尾，不能当成失败。抽成纯函数是为了单测覆盖（bug #66）。
 */
internal fun settlesOnPreEndpointFailure(
    status: String,
    stage: ConnectionStage,
    waitingForLateEndpoint: Boolean = false,
    anotherLinkLive: Boolean = false,
): Boolean =
    status == "waiting" &&
        stage == ConnectionStage.BLUETOOTH &&
        !waitingForLateEndpoint &&
        !anotherLinkLive

/**
 * 链路关闭是否应进入自动重连熔断记账。
 *
 * 熔断按对端地址累计，但同一台车机可能同时有多条 RFCOMM 链路（客户端/服务端并存、
 * 空端点候选）。只有当前交接 owner、取消回调已释放的 owner、已交付当前会话的链路、
 * 或正在等待晚到 0x4301 的空端点候选关闭才算失败；其余链路关闭只清理自身状态，
 * 不能把健康交接累计成 BT_LINK_CLOSED。
 */
internal fun countsLinkCloseForAutoReconnect(
    ownedHandoffEnded: Boolean,
    ownedHandoff: Boolean,
    ownsCurrentSession: Boolean,
    ownsPendingStartSession: Boolean,
): Boolean = ownedHandoffEnded || ownedHandoff || ownsCurrentSession || ownsPendingStartSession

/** 先记当前轮次，避免蓝牙重试替换诊断 attempt 后漏计。 */
internal fun recoverWifiHandoffFailure(
    recordFailure: () -> Boolean,
    retryBluetooth: () -> Boolean,
    stop: () -> Unit,
): Boolean {
    if (recordFailure()) {
        stop()
        return true
    }
    return retryBluetooth()
}

/** 音频起流后的存活时间：不足 10 s 用毫秒，避免拆链窗口附近的整秒取整丢失间隔。 */
internal fun audioLivedLabel(livedMillis: Long): String =
    when {
        livedMillis < 0 -> "未知间隔"
        livedMillis < 10_000L -> "${livedMillis}ms"
        else -> java.lang.String.format(java.util.Locale.ROOT, "%.1fs", livedMillis / 1_000.0)
    }

/**
 * 链路协商未完成时音频会话被拆的归因文案。
 *
 * 只有间隔落在实测 ~10s 看门狗窗口内才写「看门狗形态」；更短或更长都保留实测间隔并明确
 * 标出差异。issue #55 中奔驰车机在音频 SETUP 后 16–559 ms 就关闭屏幕口，固定写成
 * ~10s 看门狗会误导排查。
 */
internal fun audioLinkTeardownNote(livedMillis: Long): String {
    val shape =
        when {
            livedMillis < 0 -> "间隔未知"
            livedMillis < AUDIO_LINK_WATCHDOG_MIN_MS -> "${audioLivedLabel(livedMillis)}，短于 ~10s 看门狗"
            livedMillis <= AUDIO_LINK_WATCHDOG_MAX_MS -> "${audioLivedLabel(livedMillis)}，符合 ~10s 看门狗形态"
            else -> "${audioLivedLabel(livedMillis)}，长于 ~10s 看门狗"
        }
    return "AUDIO: 音频加入后会话被车机拆掉（链路协商未完成，$shape）——不记音频档位"
}

/** 实测 ~10s 链路看门狗为 10.17–10.18 s；只有落在该窗口内才按看门狗形态归因。 */
private const val AUDIO_LINK_WATCHDOG_MIN_MS = 8_000L
private const val AUDIO_LINK_WATCHDOG_MAX_MS = 12_000L
