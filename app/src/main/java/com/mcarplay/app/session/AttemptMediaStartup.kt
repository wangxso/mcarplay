package com.mcarplay.app.session

import android.os.SystemClock
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.AirPlayNightMode
import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarLifeSession
import com.mcarplay.app.carlife.CarWithVideoNegotiation
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ScreenReturnStrategy
import com.mcarplay.app.diagnostics.DiagnosticCode
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.net.EndpointHosts
import com.mcarplay.app.video.VideoSender

internal interface AttemptMediaStartupPort {
    fun isCurrentClient(client: AirPlayClient): Boolean

    fun screenReturnPolicy(client: AirPlayClient): ReceiverCompatibility.Policy

    fun onInitialNightMode(nightMode: Boolean?)

    fun onPreparedCredentials(
        sessionKey: ByteArray?,
        audioHost: String?,
    )

    fun prepareVideoSource(): Boolean

    fun wireEvents(
        attempt: Attempt,
        prepared: PreparedAttempt,
        useDashboard: Boolean,
    )

    fun onRecordUnconfirmed()

    fun onRecordConfirmed(client: AirPlayClient) {}

    fun failMediaStartup(
        client: AirPlayClient,
        code: DiagnosticCode,
        detail: String = "",
    )

    fun buildScreenPlan(
        attempt: Attempt,
        client: AirPlayClient,
        setup: AirPlayClient.SetupInfo,
        host: String,
        screenPolicy: ReceiverCompatibility.Policy,
        useDashboard: Boolean,
        carLife: () -> CarLifeSession?,
        negotiation: CarWithVideoNegotiation.Decision,
        physicalLayoutFallback: ((VideoSender) -> Unit)?,
    ): BuiltScreenPlan

    fun recordScreenGeometry(builtPlan: BuiltScreenPlan)

    fun createScreenSender(
        screenPlan: ScreenSenderPlan,
        screen: AirPlayClient.ScreenStreamInfo,
    ): VideoSender

    fun publishVideoSender(sender: VideoSender)

    fun installScreenRecovery(
        plan: ScreenSenderPlan,
        client: AirPlayClient,
        carLife: () -> CarLifeSession?,
        sessionKey: ByteArray?,
        displayUuid: String?,
        rebuildOnResourceReturn: Boolean,
        teardownOnUserReturn: Boolean,
        useDashboard: Boolean,
    )

    fun suspendScreen(): Boolean

    fun startDashboardVideo(
        attempt: Attempt,
        client: AirPlayClient,
        sessionVideoSender: VideoSender,
        width: Int,
        height: Int,
    ): Boolean

    fun markCarWithStage()

    fun createFormalCarLifeSession(
        dimensions: Pair<Int, Int>,
        preferVehicleResolution: Boolean,
    ): CarLifeSession

    fun claimCarLife(carLife: CarLifeSession): Boolean

    fun onCarWithVideoStarted(
        sessionVideoSender: VideoSender,
        carLife: CarLifeSession,
    )

    fun onVideoReady(client: AirPlayClient) {}

    fun startCarLife(carLife: CarLifeSession): Boolean

    fun onCarWithStartFailed(
        client: AirPlayClient,
        sessionVideoSender: VideoSender,
        carLife: CarLifeSession,
        claimed: Boolean,
    )

    fun restartCarWithAtBaseline(
        attempt: Attempt,
        client: AirPlayClient,
        expectedSender: VideoSender,
        baseline: CarWithVideoNegotiation.Decision,
        currentCarLife: () -> CarLifeSession?,
        onRebound: (CarLifeSession) -> Unit,
        onFailure: () -> Unit,
    )

    fun startInitialAudio(
        client: AirPlayClient,
        sessionKey: ByteArray?,
        host: String,
    ): Boolean

    fun audioEnabled(): Boolean

    fun reportAudioUnavailable()

    fun appendLog(line: String)
}

/**
 * 已完成配对/SETUP 轮次的媒体启动编排器：严格维持 RECORD → 屏幕策略声明 →
 * runScreenStream → openDataPort → iAP 隧道 → 恢复钩子 → 视频源 → 初始音频的顺序与分支。
 */
internal class AttemptMediaStartup {
    fun start(
        attempt: Attempt,
        prepared: PreparedAttempt,
        port: AttemptMediaStartupPort,
    ): Boolean {
        val scope = attempt.scope
        val client = prepared.client
        val setup = prepared.setup
        val sessionKey = prepared.sessionKey

        port.onInitialNightMode(setup.nightMode)
        port.appendLog(
            "MODE: 接收端日夜模式=" +
                (setup.nightMode?.let(AirPlayNightMode::label) ?: "未声明"),
        )

        // 记录会话凭据：投影授权晚于连接时用于动态补启音频。
        // 用 client.currentEndpoint 而非 effectiveEndpoint：配对期间
        // mDNS 刷新过端点时，真正连上的是 client 里的地址。
        val audioHost = client.activeHost ?: EndpointHosts.candidates(client.currentEndpoint.ipAddresses).firstOrNull()
        port.onPreparedCredentials(sessionKey, audioHost)

        val useDashboard = port.prepareVideoSource()
        port.wireEvents(attempt, prepared, useDashboard)

        // 初始 SETUP 完成后先激活会话，再协商各条媒体流。
        if (!client.record()) {
            port.appendLog("AIRPLAY: RECORD 未确认——结束本轮，不启动视频或音频")
            if (scope.isCurrent && port.isCurrentClient(client)) {
                port.onRecordUnconfirmed()
            }
            port.failMediaStartup(client, DiagnosticCode.SETUP_FAILED)
            return false
        }
        port.onRecordConfirmed(client)

        // 像 iPhone 一样请车机关蓝牙（真 iPhone 会话开始约 0.1 s 即发，早于屏幕流）
        if (client.receiverCompatibility().releaseBluetoothAfterSetup) client.releaseReceiverBluetooth()
        val compatibility = client.receiverCompatibility()
        val screenPolicy = port.screenReturnPolicy(client)
        val rebuildScreenOnReturn =
            screenPolicy.rebuildScreenOnResourceReturn &&
                screenPolicy.screenReturn != ScreenReturnStrategy.NO_REBUILD
        val teardownScreenOnUserReturn =
            screenPolicy.teardownScreenOnUserReturn &&
                screenPolicy.screenReturn != ScreenReturnStrategy.NO_REBUILD
        var initialModesAsserted = false
        val phoneOwnsScreen = client.modes.phoneOwnsScreen
        if (compatibility.autoRequestCarplayUi && phoneOwnsScreen && compatibility.reassertCarplayUiWhenPhoneOwns) {
            // XT5 已经把主屏交给手机。只请求前台，不制造一次让屏，也不覆盖等待期间的新仲裁结果。
            client.requestOwnedScreenUi()
        } else if (compatibility.autoRequestCarplayUi && !phoneOwnsScreen) {
            if (client.requestCarplayUi()) {
                val request = client.modes.onUserRequestedUi(takeAudio = false)
                if (request.allowed) {
                    if (request.retake) {
                        if (client.assertModes(releaseScreen = true)) {
                            SystemClock.sleep(200L)
                            initialModesAsserted = client.assertModes()
                        }
                    }
                    port.appendLog(
                        "MODE: 自动 requestUI 并按资源仲裁接管主屏" +
                            if (request.retake) "（先让出再拿回，modes=${if (initialModesAsserted) "ok" else "失败"}）" else "",
                    )
                }
            }
        }
        // 资源声明（must）：真车对未声明资源的屏幕流 SETUP 直接 400
        if (!initialModesAsserted) client.assertModes(acknowledgeInitialScreenClaim = true)
        if (screenPolicy.repeatScreenModesDeclaration) {
            port.appendLog("AIRPLAY: MBUX 屏幕 SETUP 前重申主屏资源")
            client.assertModes()
        }
        // HID 输入模式武装：/info hidDevices
        if (!screenPolicy.skipScreenHidArming) {
            setup.hidDeviceUuids.forEach { uuid ->
                client.sendHidSetInputMode(uuid, mode = 0)
            }
        } else {
            port.appendLog("AIRPLAY: 按车型策略跳过屏幕协商前的 HID 初始化")
        }

        val screen = client.runScreenStream(sessionKey, setup.displayUuid)
        if (screen == null) {
            port.failMediaStartup(client, DiagnosticCode.SETUP_FAILED)
            return false
        }
        val host = client.activeHost ?: EndpointHosts.candidates(client.currentEndpoint.ipAddresses).firstOrNull()
        if (host != null && setup.keepAlivePort != null) {
            client.startKeepAlive(host, setup.keepAlivePort!!)
        }
        client.startFeedbackLoop()
        if (host == null) {
            port.failMediaStartup(client, DiagnosticCode.SETUP_FAILED)
            return false
        }
        var carLife: CarLifeSession? = null
        val experimentalPanelWidth = setup.experimentalPanelGeometry?.first
        val experimentalPanelHeight = setup.experimentalPanelGeometry?.second
        val requestMaxLongSide =
            if (experimentalPanelWidth != null && experimentalPanelHeight != null) {
                maxOf(
                    CarLifeProtocol.VIDEO_REQUEST_MAX_LONG_SIDE,
                    experimentalPanelWidth,
                    experimentalPanelHeight,
                )
            } else {
                CarLifeProtocol.VIDEO_REQUEST_MAX_LONG_SIDE
            }
        val negotiation =
            CarWithVideoNegotiation.decide(
                preferVehicleResolution = compatibility.preferVehicleResolution,
                displayFromInfo = setup.displayFromInfo,
                displayWidth = setup.displayWidth,
                displayHeight = setup.displayHeight,
                maxLongSide = requestMaxLongSide,
                layout = setup.carWithLayout,
            )
        val physicalLayoutFallback =
            negotiation.baseline?.takeUnless { useDashboard }?.let { baseline ->
                { sender: VideoSender ->
                    port.restartCarWithAtBaseline(
                        attempt = attempt,
                        client = client,
                        expectedSender = sender,
                        baseline = baseline,
                        currentCarLife = { carLife },
                        onRebound = { replacement -> carLife = replacement },
                        onFailure = { port.failMediaStartup(client, DiagnosticCode.CARWITH_FAILED) },
                    )
                }
            }
        val builtPlan =
            port.buildScreenPlan(
                attempt = attempt,
                client = client,
                setup = setup,
                host = host,
                screenPolicy = screenPolicy,
                useDashboard = useDashboard,
                carLife = { carLife },
                negotiation = negotiation,
                physicalLayoutFallback = physicalLayoutFallback,
            )
        val layout = setup.carWithLayout
        if (!useDashboard &&
            layout?.kind == CarWithVideoNegotiation.Layout.Kind.CANDIDATE &&
            negotiation.exactVehicleGeometry
        ) {
            port.appendLog(
                "DISPLAY: 物理比例布局候选 ${layout.size.first}x${layout.size.second}" +
                    "（仅诊断，AirPlay 目标 ${builtPlan.width}x${builtPlan.height}）",
            )
        } else if (!useDashboard && negotiation.baseline != null) {
            port.appendLog("DISPLAY: 物理比例布局已启用 ${negotiation.width}x${negotiation.height}")
        }
        port.recordScreenGeometry(builtPlan)
        val sessionVideoSender = port.createScreenSender(builtPlan.plan, screen)
        port.publishVideoSender(sessionVideoSender)
        // 屏幕流 SETUP 后立即连接数据口，满足车机等待窗口。
        if (!sessionVideoSender.openDataPort()) {
            port.failMediaStartup(client, DiagnosticCode.SETUP_FAILED)
            return false
        }
        val tunnel = client.runIapTunnel(sessionKey)
        tunnel?.onIapMessage = { frame ->
            if (frame.messageId != 0x0000) {
                val hex = frame.body.joinToString(" ") { "%02x".format(it) }
                port.appendLog(
                    "TUNNEL: rx 0x${frame.messageId.toString(16)} " +
                        "(${Iap2MessageIds.nameOf(frame.messageId)}) ${frame.body.size}B" +
                        if (frame.body.isNotEmpty()) " hex=${hex.take(120)}" else "",
                )
            }
        }

        fun installScreenRecovery() {
            port.installScreenRecovery(
                plan = builtPlan.plan,
                client = client,
                carLife = { carLife },
                sessionKey = sessionKey,
                displayUuid = setup.displayUuid,
                rebuildOnResourceReturn = rebuildScreenOnReturn,
                teardownOnUserReturn = teardownScreenOnUserReturn,
                useDashboard = useDashboard,
            )
        }

        fun suspendScreenRelinquishedDuringStartup() {
            if ((
                    rebuildScreenOnReturn ||
                        (teardownScreenOnUserReturn && client.modes.screenYieldedByUserReturn)
                ) &&
                client.modes.screenNeedsRebuild &&
                !client.modes.phoneOwnsScreen &&
                port.suspendScreen()
            ) {
                port.appendLog("SCREEN: 媒体启动期间主屏已让出——等待归还后重建")
            }
        }

        val videoW = builtPlan.width
        val videoH = builtPlan.height
        if (useDashboard) {
            if (!port.startDashboardVideo(attempt, client, sessionVideoSender, videoW, videoH)) {
                return false
            }
            port.onVideoReady(client)
            installScreenRecovery()
            suspendScreenRelinquishedDuringStartup()
        } else {
            port.markCarWithStage()
            if (setup.experimentalPanelGeometry != null) {
                port.appendLog(
                    "DISPLAY: 实验面板几何 ${experimentalPanelWidth}x$experimentalPanelHeight" +
                        " → 请求 CarWith ${negotiation.width}x${negotiation.height}" +
                        "（长边上限 $requestMaxLongSide）",
                )
            }
            if (negotiation.declareDisableResolutionOption) {
                val exactNote = if (negotiation.exactVehicleGeometry) "（精确几何）" else ""
                port.appendLog(
                    "CARLIFE: 将声明 DISABLE_RESOLUTION_OPTION=1，请求 CarWith 按车机显示尺寸 " +
                        "${negotiation.width}x${negotiation.height} 编码$exactNote",
                )
            } else if (compatibility.preferVehicleResolution) {
                port.appendLog(
                    "CARLIFE: 未取得合法的 /info displays[0] 几何，不声明 DISABLE_RESOLUTION_OPTION，" +
                        "回退 1920 长边请求 ${negotiation.width}x${negotiation.height}",
                )
            }
            val createdCarLife =
                port.createFormalCarLifeSession(
                    negotiation.width to negotiation.height,
                    negotiation.declareDisableResolutionOption,
                )
            carLife = createdCarLife
            val claimed = port.claimCarLife(createdCarLife)
            val videoStarted = claimed && sessionVideoSender.start {}
            if (videoStarted) {
                installScreenRecovery()
                port.onCarWithVideoStarted(sessionVideoSender, createdCarLife)
                port.onVideoReady(client)
                suspendScreenRelinquishedDuringStartup()
            }
            val carLifeStarted = videoStarted && port.startCarLife(createdCarLife)
            port.appendLog(
                "MODE: CarWith ${if (carLifeStarted) "已请求连接，等待真实视频" else "连接请求失败"} " +
                    "${videoW}x$videoH（等待 CarLife 首帧，不代表已完成握手）",
            )
            if (carLifeStarted) {
                port.appendLog("SCREEN: CarWith 尚未收到首帧，保持手机可见以完成原厂连接")
            } else {
                if (!claimed) {
                    port.appendLog("MODE: CarWith 自检正在占用 CarWith，本次 CarPlay 不启动视频桥接")
                }
                port.onCarWithStartFailed(client, sessionVideoSender, createdCarLife, claimed)
                return false
            }
        }

        // 音频通道（可选）：SETUP type=100 → UDP RTP 推流。
        // 会话已激活（RECORD 完成）后再协商；失败不影响视频主链路。
        val audioStarted = port.startInitialAudio(client, sessionKey, host)
        // 主音频被车机约束占用时的“未启动”不是音频故障：不写结论码，
        // 否则它会长期盖住后续真正需要的诊断（如屏幕暂停）。
        if (port.audioEnabled() &&
            !audioStarted &&
            !client.modes.audioClaimAwaitingReturn &&
            client.modes.phoneOwnsAudio
        ) {
            port.reportAudioUnavailable()
        }
        return true
    }
}
