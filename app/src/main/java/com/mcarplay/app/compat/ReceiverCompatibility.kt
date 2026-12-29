package com.mcarplay.app.compat

import com.mcarplay.app.carlife.CarLifeProtocol
import com.mcarplay.app.carlife.CarWithVideoNegotiation.Layout
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.net.AirPlayFeatures
import java.security.MessageDigest

/** 协议事实 → 可解释策略。接收端例外只在这里登记；本轮状态通过参数传入，不跨会话缓存。 */
object ReceiverCompatibility {
    /**
     * 本端 AirPlay 音频发送端实际实现的能力：只有 UDP 实时音频
     * （type 100 MainAudio / 102 MainHighAudio），没有 type 103 `mainBuffered` 缓冲音频发送器。
     *
     * 会话 SETUP 的能力声明必须与发送端实现一致：接收端按「车机能力 ∩ 提议」启用通道，
     * 提议一个本端永远发不出数据的流会让它等一条不存在的通路。只有真正实现并完成 L3
     * 音频对照后才可改为 `true`；`AirPlayClient` 用它门控 [Policy.offerMainBufferedAudio]
     * 的实际提议，避免策略层与发送端实现两处声明漂移。
     */
    internal const val SENDER_IMPLEMENTS_BUFFERED_AUDIO = false

    enum class Family { GENERIC, WINPLAY, DIPLAY, CLASSIC_MIB3, CARLETTER }

    /** 本端视频输出编码。SETUP 只能提议本端真正能发出的格式。 */
    enum class VideoCodec { H264, HEVC }

    /**
     * 本端实际实现的视频发送路径。三条路径的最终码流格式都由编码器固定，不能按接收端能力临时更换：
     * CarWith 源是 H.264，透传保持 H.264；Surface 硬编码和手机端转码也都只创建 AVC 编码器。
     */
    enum class LocalVideoSendPath(
        val outputCodec: VideoCodec,
    ) {
        /** CarWith H.264 原样透传（`VideoSender` 外部源路径）。 */
        CARWITH_H264_PASSTHROUGH(VideoCodec.H264),

        /** 本机 MediaCodec AVC 硬编码（`VideoSender` Surface 输入路径）。 */
        HARDWARE_AVC_ENCODE(VideoCodec.H264),

        /** 手机端解码 CarWith H.264 → GL 缩放 → AVC 重编码（`CarWithTranscoder`）。 */
        SOFTWARE_AVC_TRANSCODE(VideoCodec.H264),
    }

    /**
     * 本端真实发送能力（架构优先级最高的“本端能力与安全约束”）。
     *
     * 当前所有路径只输出 AVC/H.264；HEVC 既没有解码也没有编码实现。因此接收端即使声明 HEVC
     * 解码能力，本端也不能把它写进 SETUP `features`——否则只按能力交集选择解码器的接收端会等
     * 一条永远不会来的 HEVC 流。等真正实现并验证 HEVC 输出后，才允许把 [VideoCodec.HEVC] 加入
     * [sendableCodecs]；在此之前该约束不受接收端规则、手动预设或兼容记忆影响。
     *
     * TODO(#216-followup)：新增 HEVC 发送路径时，必须同时把提议前的接收端声明接入
     * [resolve] 的 `receiverDeclaresHevc`。只翻转本端能力仍会因声明未知而保守返回 false。
     */
    object LocalVideoCapability {
        val sendablePaths: Set<LocalVideoSendPath> = LocalVideoSendPath.entries.toSet()

        /** 本端所有发送路径实际能产出的编码格式。 */
        val sendableCodecs: Set<VideoCodec> = sendablePaths.map { it.outputCodec }.toSet()

        val supportsHevc: Boolean get() = VideoCodec.HEVC in sendableCodecs

        /** 线级最终门控：即使策略字段被误置为 true，能力未实现时也不能写入 SETUP。 */
        fun canOfferHevc(
            requested: Boolean,
            codecs: Set<VideoCodec> = sendableCodecs,
        ): Boolean = requested && VideoCodec.HEVC in codecs

        /**
         * 提议 HEVC 的必要条件是“接收端声明 ∩ 本端可发送”。
         *
         * `receiverDeclaresHevc = null` 表示本轮未取得可靠的接收端视频能力声明；能力未知按交集
         * 保守处理，不猜测支持。当前本端能力已先一步否决，因此该参数不会改变默认提议结果。
         */
        fun offerHevc(
            receiverDeclaresHevc: Boolean?,
            codecs: Set<VideoCodec> = sendableCodecs,
        ): Boolean = VideoCodec.HEVC in codecs && receiverDeclaresHevc == true
    }

    enum class PairingMode { ADVERTISED_PLAIN, PAIR_AND_ENCRYPT, PROBE }

    enum class BluetoothRole { KEEP_DURING_BRINGUP, NETWORK_HANDOFF }

    enum class BluetoothLossAction { KEEP_NETWORK_SESSION, END_SESSION }

    data class Policy(
        val family: Family,
        val pairingMode: PairingMode,
        val bluetoothRole: BluetoothRole,
        val linkGeneration: ReceiverProfile.LinkGeneration,
        val allowBluetoothRetireRetry: Boolean,
        val requiresRealBluetoothIdentity: Boolean,
        /** 无稳定身份时为 null，禁止把所有未知接收端共用一份持久化兼容记忆。 */
        val memoryKey: String?,
        val rules: List<String>,
        /**
         * 会话 SETUP 后像 iPhone 一样发 `disableBluetooth`：车机关闭自身蓝牙，会话只走 Wi-Fi。
         * 2026-11-02 艾瑞泽 8 车机日志：真 iPhone 每次会话开始约 0.1–0.6 s 都发，但已排除与断开后
         * 20 s 原厂 `_PerformPeriodTasks` 崩溃的因果关系；且不主动断开直接熄火下车时，车机休眠前
         * 未走完 `setBtEnable` 会导致下次上车蓝牙保持关闭。奇瑞默认关闭，仅用户显式打开对应开关时发送。
         */
        val releaseBluetoothAfterSetup: Boolean = false,
        /**
         * SETUP `macAddress` 填本机在车机热点上的真实 Wi-Fi 地址（iPhone 同款）。艾瑞泽 8 把它记为
         * `mAutoReConnectMacAddress`；mcarplay 原先填占位 `aa:bb:cc:dd:ee:ff`（2026-11-02 车机日志）。
         */
        val reportWifiMacInSetup: Boolean = false,
        /**
         * 不 SETUP type-130 iAP 隧道。艾瑞泽 8 对它报 `Unsupported stream type: 130`，真 iPhone 从不请求，
         * 隧道在该车机上本就不可用（2026-11-02 车机日志）。MBUX 对该 SETUP 不回包并在约 1.4 s 后
         * reset 控制通道（2026-11-20 issue #62 日志），HyperCar 成功路径也不请求 type-130。
         */
        val skipIapTunnel: Boolean = false,
        /**
         * 屏幕流 SETUP 成功后，主动经控制通道发送 classic MIB3 detect。
         *
         * 该时序只来自 Audi MIB3/事件链路的实车抓包；未知 EVENT_LINK 接收端没有证据要求
         * 手机先发 `POST /command`。issue #223 的 CarLetter/MRKOO 在发出该探测的轮次中复位，
         * 但报告尚未隔离命令与其它会话步骤的因果，因此默认改为被动等待车机 marker；
         * 只有已核验画像显式打开。
         */
        val probeControlIapAfterScreenSetup: Boolean = false,
        /**
         * 控制通道请求带 `X-Apple-Client-Name` / `X-Apple-ProtocolVersion`（车机 AirPlay 库含这两个头名）。
         * 艾瑞泽 8 对 iPhone 记 `session started: From=iPhone`，对 mcarplay 为空 `From=`（2026-11-02）。
         */
        val sendAppleClientHeaders: Boolean = false,
        /**
         * 艾瑞泽 8 兼容顺序：pair-setup/pair-verify 优先使用 `X-Apple-HKP: 0`，初始 SETUP 前尝试 MFi-SAP。
         * 2026-11-02 艾瑞泽 8 车机日志。
         */
        val iphoneAuthSequence: Boolean = false,
        /** 在加密会话的初始 SETUP 前请求 /auth-setup。 */
        val authSetupBeforeSession: Boolean = false,
        /**
         * 蓝牙与网络隧道 iAP2 的 MFi 挑战都固定为该长度、只发一次、不学习（null = 按记忆轮换）。艾瑞泽 8 为 MFi Auth 3.0 芯片
         * （32 字节摘要），真 iPhone 每路认证一次 0.45 s 通过；mcarplay 发 20/16B 时车机芯片挂起（I2C `error -110`、认证线程
         * `sem_wait` 无返回），后续挑战排队，会话结束仍有认证挂起；长度记忆还曾把 32B 误记为被拒（2026-11-02 车机日志）。
         */
        val pinnedMfiChallengeLength: Int? = null,
        /**
         * 冷启动先发 20B MFi 挑战，而不是测试台基线 32B。
         *
         * 真 iPhone 实录与 catplay 使用 20B；Audi/Delphi MIB、Harman、Porsche 和 Volkswagen ID MEB
         * （`VW3161 / Volkswagen`，2026-12-05 issue #230）对 32B 可能在 ACK 挑战帧后整段静默，
         * 同链路再换 20B 也救不回，只能重连。这里只登记已有身份证据的旧车系；未知接收端仍从 32B
         * 开始，并由 [com.mcarplay.app.iap2.MfiLengthMemory] 的全静默轮换兜底。
         */
        val preferLegacyMfi20First: Boolean = false,
        /** 等待超过 30 s 时显示 CHERY/Tiggo/320.17.7 的车机重置提示。 */
        val arrizo8ConnectWindowHint: Boolean = false,
        /**
         * 推流中收到车机 ctrl 邀请（`GET /ctrl-int/1/connect`）时退役当前会话并按邀请重连。大众 Cinemo 栈车机
         * （ID7 `VW4131`、帕萨特 `VW4211`）推流中发邀请表示要重建会话：手机不接，车机约 18 s 后自行拆会话，
         * 用户看到黑屏（ID7 黑屏诊断：15 次断流前各有一次邀请）。其余车机推流中的邀请只记日志。
         */
        val reconnectOnStreamingInvite: Boolean = false,
        /**
         * 实验：显示屏几何改取 `/info displayPanels[].initialVideoStreams` 指向的表面，而不是 `displays[0]`。
         *
         * issue #62（车主称 2025 款奔驰 GLC，iAP2 `/info` 自报 `Mercedes-Benz / MB_E-P-4`、AirPlay 480.7.4）
         * 链路全通、推流 109 s，但车机不显示画面：`/info` 里 `displays[0]` 为 1278 高、`displayPanels[0]`
         * 为 1728 高且其 `initialVideoStreams` 指向同一 UUID。**该根因未定谳**，文档明确要求先有实车对照
         * 才能改协商（docs/CARWITH-ENTRY-FINDINGS.md「issue #62」一节）。因此本开关：
         *  - 默认关，**只在手动选车型时**打开，不从车机自报身份自动启用；
         *  - 只影响 SETUP 的显示几何（编码尺寸与触摸映射随之变化），不改 `modesChanged` / MIB3 订阅；
         *  - 无面板几何时保持 `displays[0]` 原值，不会退化成兜底分辨率。
         */
        val usePanelVideoGeometry: Boolean = false,
        /**
         * 实验开关（默认关，C4-3）：同一份流 generation 的生效显示几何同时驱动屏幕协商与 HID 逆映射。
         *
         * 打开时仅在 `/info displays[0]` 给出可用几何、且 `displayPanels` 没有同 UUID 视频表面冲突时生效；
         * 生效几何会替换 [Policy] 消费方使用的显示尺寸，触控也按同一快照（显示 → 有效视区 → 旋转 → CarWith
         * 源画布）逆映射。无有效元数据或关闭开关时两侧都走现行几何。回滚必须同时恢复画面和触控，
         * 因此它们是同一个开关，而不是两个独立设置。手动「通用」预设强制关闭。
         */
        val useStreamGeometry: Boolean = false,
        /**
         * 出画协商策略：声明 `DISABLE_RESOLUTION_OPTION=1` 时，CarWith 的 `0x18007` 宽高按车机
         * `/info displays[0]` 几何生效，而不是被映射回 CarWith 自己的分辨率档位。
         *
         * issue #127：车机主屏几何超过默认 1920 长边上限（如 2560x1200）时，压小后的请求
         * 可能不被采纳，CarWith 回退到自己的档位后车机不出画。因此自动判定对**所有接收端**
         * 都打开本策略，但**是否真的声明**由流程按本轮 `/info` 几何再门控（见
         * `CarWithVideoNegotiation`）：只有 displays[0] 给出合法几何时才声明并精确请求，
         * 几何缺失/非法时回退 1920 长边请求且不声明该 key。手动「通用」预设会显式关闭。
         *
         * 本字段只表达策略，不直接决定帧尺寸；不要按车型名在流程代码里分支。
         */
        val preferVehicleResolution: Boolean = false,
        /**
         * SETUP `/setup`、屏幕 SETUP `/`、RECORD `/`、TEARDOWN `/` 共用一个绝对会话 URI
         * （`rtsp://<host>/<sessionId>`），而不是相对路径。
         *
         * 同一份 HyperCar 成功日志的每个请求都是绝对 URI；MBUX 的 RTSP 服务可能按 URI 中的
         * 会话标识把屏幕流绑定到显示会话。仅对手动 `MERCEDES_MB_E` 开启。
         */
        val absoluteSessionUri: Boolean = false,
        /**
         * 会话 SETUP 是否**希望**提议 `mainBuffered`（AirPlay type 103 缓冲音频）。
         *
         * 这只是接收端策略意图；实际 SETUP 能力集还要经发送端实现能力门控
         * （[SENDER_IMPLEMENTS_BUFFERED_AUDIO]）。本端只有 type 100/102 的 UDP 实时音频，
         * 因此当前不会实际提议 type 103，设为 `true` 也不会在初始 SETUP 声明该通道。
         * HyperCar 0.1.0.588 在同车机成功轮也明确记录 `mainBuffered_proposed=false`。
         * 手动 `MERCEDES_MB_E` 继续表达“即使将来实现也先不提议”；其它接收端保留原策略值，
         * 由发送端能力统一门控，避免把一条本端永远发不出数据的通道声明出去。
         */
        val offerMainBufferedAudio: Boolean = true,
        /**
         * 会话 SETUP 是否提议 `hevc`。
         *
         * 该字段由 [LocalVideoCapability] 在 [resolve] 末尾统一收敛，表示“接收端声明 ∩ 本端可发送”：
         * 本端视频发送路径固定输出 H.264，因此默认（也是当前唯一可能的）结果是 false，手动预设
         * 也不能覆盖本端硬约束。只有实际实现并验证 HEVC 输出后才可能为 true。
         */
        val offerHevc: Boolean = false,
        /**
         * 屏幕 SETUP 前再发一次 `modesChanged`。HyperCar 0.1.0.588 在 `MB_E-P-4` 成功轮的
         * 顺序是 RECORD → 首次资源声明 → 第二次资源声明 → 屏幕 SETUP；第二次声明与其屏幕
         * 资源生命周期绑定。仅手动 `MERCEDES_MB_E` 开启，其它接收端保持已验证的一次声明。
         */
        val repeatScreenModesDeclaration: Boolean = false,
        /**
         * 屏幕 SETUP 前不发送 AirPlay `hidSetInputMode`。HyperCar 0.1.0.588 在 `MB_E-P-4`
         * 成功轮没有发这些命令，首帧后车机仍正常发送 `hidSendReport` 并完成触控。仅手动
         * `MERCEDES_MB_E` 跳过；其它接收端（奥迪等）继续靠该命令武装触摸。
         */
        val skipScreenHidArming: Boolean = false,
        /** XT5 仅在收到车机探测且屏幕 SETUP 成功后应答，不主动发起。 */
        val waitForVirtualIapProbe: Boolean = false,
        /** 非 null 时延后 mDNS 直连兜底，且只接受该自报 AirPlay 栈版本。 */
        val lateCtrlInviteSrcvers: String? = null,
        /** 仅在已核对的双格式接收端上对照测试 48 kHz 媒体 PCM，仍允许回退。 */
        val preferMediaPcm48: Boolean = false,
        /** 仅对观测到的 CarWith 大帧拥塞画像试用分段写入。 */
        val paceScreenBursts: Boolean = false,
        /** 音乐播放时试用纵向拨键切歌，空值保持导航语义。 */
        val mediaRockerUuid: String? = null,
        /** V11 收到媒体库查询和播放订阅后只有空态，实车仪表持续提示索引中。 */
        val syncCarWithPlayback: Boolean = false,
        val preferCarWithPhoneMic: Boolean = false,
        /**
         * iOS 26.0（AirPlaySender / MediaExperience）策略：主屏被车机拿走且 `modesChanged` 已应答后，
         * 挂起并 `TEARDOWN type=110` 屏幕流（保留控制/事件/音频与 CarWith），等归还时再 `SETUP type=110`
         * 重建主屏流。当前仅在手动 [VehiclePreset.MERCEDES_MB_E] 预设开启；其它接收端保持默认关闭，
         * 待实车复测后再评估泛化。
         */
        val rebuildScreenOnResourceReturn: Boolean = false,
        /**
         * 实验开关（默认关，issue #332）：用户经 CarWith「返回车机」（CarLife `0x10021`）让出主屏后，
         * 按 iOS 26 MediaExperience 行为挂起并 `TEARDOWN type=110` 主屏流（保留控制/事件/音频与 CarWith）；
         * 重进 `requestUI` 或车机合法归还主屏时重新 `SETUP/RECORD` 主屏流并等待新 IDR。
         *
         * 本开关是 G2 行为驱动、默认关闭的用户实验，不按接收端身份分派；只响应用户主动返回车机产生的
         * 让出事实，车机 `changeModes` TAKE/BORROW 借屏保持原路径。手动「通用」预设与
         * [ScreenReturnStrategy.NO_REBUILD] 会关闭本开关。回滚方式是关闭用户开关后重连。
         */
        val teardownScreenOnUserReturn: Boolean = false,
        /**
         * 回屏策略（原帕萨特「回主界面再进」实验）。只由用户在主页「车型适配」**手动**选择大众时经
         * [withScreenReturnPreference] 读取偏好叠加；[VehiclePreset.AUTO] 自动识别到大众也不启用。
         * 默认 [ScreenReturnStrategy.OFF]（2026-11-05：三种做法都没有实车证据，见 docs/CARWITH-ENTRY-FINDINGS.md）。
         */
        val screenReturn: ScreenReturnStrategy = ScreenReturnStrategy.OFF,
        /** 手动车型实验覆盖的首个 iAP2 SYN 发送窗口；协议默认值为 4。 */
        val iap2InitialMaxOutgoing: Int = Iap2LinkEngine.DEFAULT_MAX_OUTGOING,
        /** 手动实验预设要求先等到对端 marker 时，是否暂缓发起本方 SYN。 */
        val waitForIap2PeerMarker: Boolean = false,
        /**
         * 车机在初始 AirPlay SETUP 写出后主动关闭蓝牙，并用已建立的 AirPlay TCP 继续会话。
         *
         * 2023 款传祺 GS3 的首轮实车日志中，RFCOMM 比 `SETUP 200` 早约 110 ms 关闭；
         * 仅等待 [com.mcarplay.app.airplay.AirPlayClient.sessionSetupAccepted] 会错过交接窗口。
         * 只允许手动 GS3 预设启用，其它接收端继续按原蓝牙断开策略收尾。
         */
        val keepNetworkSessionDuringSetupHandoffOnBluetoothLoss: Boolean = false,
        /**
         * G2 行为策略：用户明确在手机上启动本轮连接后，如果初始模式仍由车机持有主屏，
         * 复用 ModeArbiter 的用户请求路径尝试接管。该策略不依赖接收端身份；仲裁器仍拒绝
         * 高于 userInitiated 的约束，且只处理主屏。手动「通用」预设可显式关闭。
         */
        val claimScreenOnExplicitStart: Boolean = true,
        /**
         * 画面准备就绪后主动声明主屏归属（`modesChanged`）。
         * BMW MGU-44 在视频启动就绪后需要手机侧主动声明主屏，避免维持在车机原生界面。
         */
        val claimScreenWhenVideoReady: Boolean = false,
        /** AirPlay 认证后是否再次请求热点配置；BMW MGU-44 沿用蓝牙阶段取得的配置。 */
        val refreshWifiConfiguration: Boolean = true,
        /**
         * 会话建立后主动请求车机切到 CarPlay UI。
         *
         * Bicv MICA3A01 的 `/info` 把主屏的 `initialPermanentEntity` 固定报为车机（resourceID=1），
         * 且不主动发 `requestUI`。按 VW 的“车机 userInitiated 持有”处理会让屏幕门控一直暂停；
         * 这份证据链路全通、主屏 SETUP/RECORD 都成功，因此只对该已登记身份先发 requestUI，
         * 再按用户点图标的同一条资源拿回路径声明主屏归手机。GM `myCadillac srcvers=320.17.3`
         * 使用独立策略，仍待该车实测回归；其它身份不受影响。
         */
        val autoRequestCarplayUi: Boolean = false,
        /** XT5 已报手机持有时仅在控制通道请求前台，保持主屏归属。 */
        val reassertCarplayUiWhenPhoneOwns: Boolean = false,
        /**
         * 实验：首帧即走手机端转码（Baseline + 按车机 `maxFPS` 限帧），不等 `forceKeyFrame` 风暴。
         *
         * 上汽荣威（`SAIC / ROEWE / 490.0`）实车白屏排查：声音正常、几何 `2560x1200` 匹配，但 CarWith
         * 透传输出 High Profile + CABAC + Level 5.1 且实测 53–57 fps（超 `maxFPS=30`），车机不发
         * `forceKeyFrame` 且停在白屏占位层。仅对该身份启用单变量验证，未实车复测前不影响其他车机。
         */
        val transcodeFromStart: Boolean = false,
        /**
         * 实验开关（默认关）：当本轮拿到车机合法主屏几何（`displayFromInfo=true`），但 CarWith 实际输出的
         * SPS 尺寸与车机流尺寸不符时，不等待 `forceKeyFrame` 风暴，首个源帧即启动手机端转码。
         * 用于排查严格车机（零要帧静默黑屏）或 CarWith 口头确认尺寸却静默回退 SPS 的场景；手动「通用」预设关闭。
         */
        val transcodeOnGeometryMismatch: Boolean = false,
        /**
         * 自动宽高比转码：本轮 `/info` 给出合法主屏几何，且 CarWith 源画面明显宽于车机流时，首个源帧
         * 即启动手机端转码，避免固定画布裁掉右侧。只对硬件接收端默认开启；WinPlay/DiPlay 等软件接收端
         * 可自行缩放，手动「通用」预设也会关闭。
         */
        val transcodeOnAspectMismatch: Boolean = true,
        /** 在取得车机协议身份前，由手动车型预设提供调整 SDP 槽位的资格。 */
        val adjustSdpSlots: Boolean = false,
        /**
         * 长名 CarPlay 热点 `Smartphone_connect_*` 强制按 WPA3-SAE 入网。
         *
         * 2024 款锋兰达的 0x5703 security=2，但实际 AP 为 WPA2/WPA3 过渡 + MFPC；WPA2 关联会被
         * 车机回 `statusCode=31`，改用 `wpa3` 后 1~2 s 内入网成功。仅手动 [VehiclePreset.FENGLANDA_2024]
         * 开启，且只作用于 `Smartphone_connect_*`，不影响短名 WPA2 热点和其它车型。
         */
        val forceWpa3ForLongName: Boolean = false,
    )

    data class PairingFallback(
        val useBtRetireHack: Boolean,
        val usePlainSession: Boolean,
    )

    fun resolve(
        signals: ReceiverProfile.Signals,
        mediaCapabilities: String = "",
        receiverInstance: String? = null,
        preset: VehiclePreset = VehiclePresetRuntime.current,
        cheryDisableBluetooth: Boolean = CompatibilityPrefs.cheryDisableBluetoothRuntime,
        transcodeOnGeometryMismatch: Boolean = CompatibilityPrefs.transcodeOnGeometryMismatchRuntime,
        teardownScreenOnUserReturn: Boolean = CompatibilityPrefs.returnToCarScreenTeardownRuntime,
        /**
         * 本轮接收端是否声明 HEVC 解码能力；null = 未声明/未知，按交集保守处理。
         *
         * 当前调用方没有可靠的提议前声明来源：现有实车记录里 `/info` 的 `hevcInfo` 只在 SETUP 已提议
         * HEVC 后出现，不能反过来作为提议前的输入，因此保持 null。本端能力尚未实现 HEVC，两种取值
         * 都不会改变默认提议；接入新证据后也必须先通过 [LocalVideoCapability] 的能力交集。
         */
        receiverDeclaresHevc: Boolean? = null,
        streamGeometryExperiment: Boolean = CompatibilityPrefs.streamGeometryExperimentRuntime,
    ): Policy {
        val policy =
            applyPreset(
                resolveDetected(
                    signals,
                    mediaCapabilities,
                    receiverInstance,
                    cheryDisableBluetooth,
                    transcodeOnGeometryMismatch,
                    streamGeometryExperiment,
                    teardownScreenOnUserReturn,
                ),
                preset,
                signals,
                cheryDisableBluetooth,
            )
        val features = signals.features ?: 0L
        val unifiedMfi = features and AirPlayFeatures.UNIFIED_PAIRING_AND_MFI != 0L
        val standaloneMfi = !unifiedMfi && features and AirPlayFeatures.MFI_SAP != 0L
        return policy.copy(
            authSetupBeforeSession = !unifiedMfi && (standaloneMfi || policy.iphoneAuthSequence),
            // 本端硬约束（优先级高于接收端规则、手动预设与兼容记忆）：视频发送路径只有 AVC/H.264。
            // applyPreset 里的既有 false 赋值保留为各预设的显式回滚位，但最终真值由本端能力收敛。
            offerHevc = LocalVideoCapability.offerHevc(receiverDeclaresHevc),
            rules = if (standaloneMfi) policy.rules + "protocol.mfi-sap-auth-setup" else policy.rules,
        )
    }

    /** Whether this policy should prefer an explicit receiver invite over the generic mDNS fallback. */
    fun requiresCtrlInviteBeforeMdnsFallback(
        signals: ReceiverProfile.Signals,
        observedSrcvers: String?,
    ): Boolean {
        val expected = resolve(signals).lateCtrlInviteSrcvers ?: return false
        return normalize(observedSrcvers) == normalize(expected)
    }

    internal data class PhysicalLayoutProfile(
        val manufacturer: String,
        val model: String,
        val sourceVersion: String,
        val firmwareRevision: String,
        val displaySize: Pair<Int, Int>,
        val physicalSizeMm: Pair<Double, Double>,
    )

    internal fun carWithLayout(
        info: Map<*, *>?,
        policy: Policy,
        viewAreasEnabled: Boolean,
        preset: VehiclePreset = VehiclePresetRuntime.current,
        verifiedPhysicalLayouts: Set<PhysicalLayoutProfile> = VERIFIED_PHYSICAL_LAYOUTS,
    ): Layout? {
        if (info == null || !policy.preferVehicleResolution) return null
        if (preset != VehiclePreset.AUTO && preset != VehiclePreset.CHERY) return null
        val display = (info["displays"] as? List<*>)?.singleOrNull() as? Map<*, *> ?: return null
        val manufacturer = info["manufacturer"] as? String
        val model = info["model"] as? String
        val sourceVersion = info["sourceVersion"] as? String
        val width = (display["widthPixels"] as? Number)?.toDouble() ?: return null
        val height = (display["heightPixels"] as? Number)?.toDouble() ?: return null
        val widthMm = (display["widthPhysical"] as? Number)?.toDouble() ?: return null
        val heightMm = (display["heightPhysical"] as? Number)?.toDouble() ?: return null
        if (isCheryTiggo320(manufacturer, model, sourceVersion) &&
            width == 1280.0 &&
            height == 720.0 &&
            widthMm == 243.0 &&
            heightMm == 91.0
        ) {
            return Layout(1920 to 720, Layout.Kind.REGISTERED)
        }
        if (preset != VehiclePreset.AUTO ||
            policy.usePanelVideoGeometry ||
            policy.transcodeFromStart ||
            !policy.transcodeOnAspectMismatch ||
            policy.transcodeOnGeometryMismatch
        ) {
            return null
        }
        if (viewAreasEnabled || display.containsKey("initialViewArea")) return null
        if (display.containsKey("viewAreas") && (display["viewAreas"] as? List<*>)?.isEmpty() != true) return null
        if (info.containsKey("displayPanels")) {
            val panels = info["displayPanels"] as? List<*> ?: return null
            if (panels.isNotEmpty()) {
                val panel = panels.singleOrNull() as? Map<*, *> ?: return null
                if ((panel["widthPixels"] as? Number)?.toDouble() != width ||
                    (panel["heightPixels"] as? Number)?.toDouble() != height
                ) {
                    return null
                }
            }
        }
        val pixelWidth = width.toInt()
        val pixelHeight = height.toInt()
        if (width != pixelWidth.toDouble() || height != pixelHeight.toDouble()) return null
        if (CarLifeProtocol.vehicleResolutionRequestFor(pixelWidth, pixelHeight) == null) return null
        if (!widthMm.isFinite() || !heightMm.isFinite() || widthMm <= 0.0 || heightMm <= 0.0) return null
        val layoutWidth = height * (widthMm / heightMm)
        if (layoutWidth <= width * PHYSICAL_ASPECT_RATIO_THRESHOLD || layoutWidth > CarLifeProtocol.VIDEO_REQUEST_MAX_EXACT_DIMENSION) {
            return null
        }
        val size = CarLifeProtocol.vehicleResolutionRequestFor(layoutWidth.toInt(), pixelHeight) ?: return null
        val profile =
            PhysicalLayoutProfile(
                manufacturer = normalize(manufacturer),
                model = normalize(model),
                sourceVersion = normalize(sourceVersion),
                firmwareRevision = normalize(info["firmwareRevision"] as? String),
                displaySize = pixelWidth to pixelHeight,
                physicalSizeMm = widthMm to heightMm,
            )
        val kind =
            if (profile in verifiedPhysicalLayouts) Layout.Kind.VERIFIED_PHYSICAL else Layout.Kind.CANDIDATE
        return Layout(size, kind)
    }

    /**
     * 用户在主页手动选择车型后，在自动判定结果之上叠加该车型的适配开关（[VehiclePreset.AUTO] 不改动）。
     *
     * [signals] 用于奔驰尺寸预设的厂商匹配。
     */
    fun applyPreset(
        policy: Policy,
        preset: VehiclePreset,
        signals: ReceiverProfile.Signals,
        cheryDisableBluetooth: Boolean = CompatibilityPrefs.cheryDisableBluetoothRuntime,
    ): Policy =
        when (preset) {
            VehiclePreset.AUTO -> policy
            VehiclePreset.BMW_IDRIVE_8 ->
                policy.copy(
                    adjustSdpSlots = true,
                    rules = policy.rules + "manual.bmw-idrive-8.adjust-sdp-slots",
                )
            VehiclePreset.FENGLANDA_2024 ->
                policy.copy(
                    forceWpa3ForLongName = true,
                    rules = policy.rules + "manual.fenglanda-2024.long-name-wpa3",
                )
            // 通用：关闭所有按车机登记的例外，走协议基线
            VehiclePreset.GENERIC ->
                policy.copy(
                    bluetoothRole = BluetoothRole.KEEP_DURING_BRINGUP,
                    allowBluetoothRetireRetry = false,
                    requiresRealBluetoothIdentity = false,
                    releaseBluetoothAfterSetup = false,
                    reportWifiMacInSetup = false,
                    skipIapTunnel = false,
                    probeControlIapAfterScreenSetup = false,
                    sendAppleClientHeaders = false,
                    iphoneAuthSequence = false,
                    pinnedMfiChallengeLength = null,
                    preferLegacyMfi20First = false,
                    reconnectOnStreamingInvite = false,
                    usePanelVideoGeometry = false,
                    useStreamGeometry = false,
                    preferVehicleResolution = false,
                    // 显式回滚位；resolve() 末尾由本端发送能力统一收敛（C3-4V）。
                    offerHevc = false,
                    repeatScreenModesDeclaration = false,
                    skipScreenHidArming = false,
                    waitForVirtualIapProbe = false,
                    lateCtrlInviteSrcvers = null,
                    preferMediaPcm48 = false,
                    paceScreenBursts = false,
                    mediaRockerUuid = null,
                    syncCarWithPlayback = false,
                    preferCarWithPhoneMic = false,
                    rebuildScreenOnResourceReturn = false,
                    teardownScreenOnUserReturn = false,
                    iap2InitialMaxOutgoing = Iap2LinkEngine.DEFAULT_MAX_OUTGOING,
                    waitForIap2PeerMarker = false,
                    keepNetworkSessionDuringSetupHandoffOnBluetoothLoss = false,
                    claimScreenOnExplicitStart = false,
                    claimScreenWhenVideoReady = false,
                    autoRequestCarplayUi = false,
                    reassertCarplayUiWhenPhoneOwns = false,
                    transcodeFromStart = false,
                    transcodeOnGeometryMismatch = false,
                    transcodeOnAspectMismatch = false,
                    screenReturn = ScreenReturnStrategy.OFF,
                    forceWpa3ForLongName = false,
                    rules =
                        policy.rules.filterNot {
                            it == "behavior.explicit-start-screen-claim" ||
                                it.startsWith("gm.cadillac.") ||
                                it == "compat.transcode-on-geometry-mismatch" ||
                                it == "compat.teardown-screen-on-user-return" ||
                                it == "compat.stream-geometry" ||
                                it == "saic.roewe.490.0.transcode-from-start" ||
                                it == "saic.roewe.490.0.no-screen-rebuild" ||
                                it.startsWith("carletter.")
                        } + "manual.generic",
                )
            VehiclePreset.CHERY ->
                policy.copy(
                    releaseBluetoothAfterSetup = cheryDisableBluetooth,
                    reportWifiMacInSetup = true,
                    skipIapTunnel = true,
                    sendAppleClientHeaders = true,
                    iphoneAuthSequence = true,
                    pinnedMfiChallengeLength = 32,
                    rules =
                        policy.rules +
                            buildList {
                                if (cheryDisableBluetooth && "chery.disable-bluetooth" !in policy.rules) {
                                    add("chery.disable-bluetooth")
                                }
                                add("manual.chery")
                            },
                )
            VehiclePreset.VOLKSWAGEN ->
                policy.copy(
                    preferLegacyMfi20First = true,
                    reconnectOnStreamingInvite = true,
                    rules = policy.rules + "manual.volkswagen",
                )
            VehiclePreset.WINPLAY ->
                policy.copy(
                    family = Family.WINPLAY,
                    bluetoothRole = BluetoothRole.NETWORK_HANDOFF,
                    requiresRealBluetoothIdentity = true,
                    preferVehicleResolution = true,
                    transcodeOnAspectMismatch = false,
                    rules = policy.rules + "manual.winplay",
                )
            VehiclePreset.DIPLAY ->
                policy.copy(
                    family = Family.DIPLAY,
                    allowBluetoothRetireRetry = true,
                    transcodeOnAspectMismatch = false,
                    rules = policy.rules + "manual.diplay",
                )
            VehiclePreset.CLASSIC_MIB3 ->
                policy.copy(
                    family = Family.CLASSIC_MIB3,
                    linkGeneration = ReceiverProfile.LinkGeneration.CLASSIC_MIB3,
                    probeControlIapAfterScreenSetup = true,
                    rules = policy.rules + "manual.classic-mib3",
                )
            // 2023 款传祺 GS3 影速：先等车机 marker，再用 0x7F 窗口发起 iAP2。
            VehiclePreset.TRUMPCHI_GS3_IAP2_WINDOW ->
                policy.copy(
                    iap2InitialMaxOutgoing = Iap2LinkEngine.MAX_OUTGOING_LIMIT,
                    waitForIap2PeerMarker = true,
                    keepNetworkSessionDuringSetupHandoffOnBluetoothLoss = true,
                    rules =
                        policy.rules +
                            listOf(
                                "manual.trumpchi-gs3.iap2-marker-first",
                            ),
                )
            // 奔驰 MB_E-P / 2025 GLC（issue #62）：按同车机成功记录约束视频能力、资源声明和隧道时序。
            // 已知是别家车机时拒绝套用，避免把实验开关带到其它接收端上。
            VehiclePreset.MERCEDES_MB_E ->
                if (manualMercedesAllowed(signals)) {
                    policy.copy(
                        usePanelVideoGeometry = false,
                        preferVehicleResolution = true,
                        pinnedMfiChallengeLength = 32,
                        absoluteSessionUri = true,
                        offerMainBufferedAudio = false,
                        // 保留手动预设的显式回滚位；HEVC 撤回已由 A32 的本端硬约束统一覆盖。
                        offerHevc = false,
                        repeatScreenModesDeclaration = true,
                        skipScreenHidArming = true,
                        rebuildScreenOnResourceReturn = true,
                        skipIapTunnel = true,
                        probeControlIapAfterScreenSetup = true,
                        rules =
                            policy.rules + "manual.mercedes-mb-e.vehicle-resolution" +
                                "manual.mercedes-mb-e.mfi-32" +
                                "manual.mercedes-mb-e.absolute-session-uri" +
                                "manual.mercedes-mb-e.no-iap-tunnel" +
                                "manual.mercedes-mb-e.no-main-buffered" +
                                "manual.mercedes-mb-e.no-hevc" +
                                "manual.mercedes-mb-e.repeat-modes" +
                                "manual.mercedes-mb-e.no-hid-arming" +
                                "manual.mercedes-mb-e.screen-rebuild",
                    )
                } else {
                    policy.copy(rules = policy.rules + "manual.mercedes-mb-e-blocked")
                }
        }

    /**
     * 把用户回屏偏好叠加到 [policy] 的 [Policy.screenReturn]：只有主页「车型适配」**手动**选择
     * [VehiclePreset.VOLKSWAGEN] 时才调用 [readPreference]，其它选择（含 [VehiclePreset.AUTO]，
     * 即使自动识别到 `VWxxxx`）一律 [ScreenReturnStrategy.OFF]，且不触碰偏好读取。
     *
     * 资格只取自 [preset] 这一次读取，不从 [policy] 的 family、rules、邀请重连或制造商推导。
     * [readPreference] 在调用本函数时求值，调用方负责在原动态读取时点调用，不能提前缓存。
     */
    fun withScreenReturnPreference(
        policy: Policy,
        preset: VehiclePreset,
        readPreference: () -> ScreenReturnStrategy,
    ): Policy {
        val resolved =
            if (preset == VehiclePreset.VOLKSWAGEN) {
                readPreference()
            } else {
                policy.screenReturn
            }
        return policy.copy(
            screenReturn = resolved,
            rebuildScreenOnResourceReturn = policy.rebuildScreenOnResourceReturn && resolved != ScreenReturnStrategy.NO_REBUILD,
            teardownScreenOnUserReturn = policy.teardownScreenOnUserReturn && resolved != ScreenReturnStrategy.NO_REBUILD,
        )
    }

    /** 手动奔驰预设的冲突守卫：厂商未知时放行，已知时必须自报 Mercedes-Benz。 */
    private fun manualMercedesAllowed(signals: ReceiverProfile.Signals): Boolean {
        val manufacturer = normalize(signals.manufacturer)
        return manufacturer.isEmpty() || manufacturer == "mercedes-benz"
    }

    private fun resolveDetected(
        signals: ReceiverProfile.Signals,
        mediaCapabilities: String,
        receiverInstance: String?,
        cheryDisableBluetooth: Boolean,
        transcodeOnGeometryMismatch: Boolean = false,
        streamGeometryExperiment: Boolean = false,
        teardownScreenOnUserReturn: Boolean = false,
    ): Policy {
        val profile = ReceiverProfile.classify(signals)
        val generation = ReceiverProfile.linkGenerationOf(signals)
        val pairing =
            when (profile.era) {
                ReceiverProfile.Era.PRE_HOMEKIT -> PairingMode.ADVERTISED_PLAIN
                ReceiverProfile.Era.MODERN -> PairingMode.PAIR_AND_ENCRYPT
                else -> PairingMode.PROBE
            }
        val protocols = signals.externalAccessoryProtocols.map(::normalize).toSet()
        val winPlay =
            normalize(signals.model) == "winplay" &&
                normalize(signals.manufacturer) == "roylyl" &&
                "io.github.roylyl.winplay" in protocols
        val diPlay = normalize(signals.name) == "diplay" && "com.shilapi.xcertplay" in protocols
        val normalizedManufacturer = normalize(signals.manufacturer)
        // issue #223：后装 MRKOO 的 CarLetter 475.8.2 在 RECORD 后收到控制通道
        // iAPSendMessage 或 type-130 SETUP 都会复位。该识别只使用已核验的厂商与
        // AirPlay 栈组合；型号/显示名可被安装商修改，不作为门控条件。
        val carLetter475 = normalizedManufacturer == "carletter" && normalize(signals.srcvers) == "475.8.2"
        val family =
            when {
                winPlay -> Family.WINPLAY
                diPlay -> Family.DIPLAY
                carLetter475 -> Family.CARLETTER
                generation == ReceiverProfile.LinkGeneration.CLASSIC_MIB3 -> Family.CLASSIC_MIB3
                else -> Family.GENERIC
            }
        // WinPlay 1.2.4 与 1.2.5（13ccb04）的源码和 2026-10-27 实机对照：都按目标蓝牙地址过滤 SETUP、
        // 网络 iAP 认证后释放蓝牙。只登记核对过的固件号，不推断后续版本的交接时序。
        val winPlayFirmware = normalize(signals.firmwareVersion)
        val winPlayHandoff = winPlay && winPlayFirmware in WINPLAY_HANDOFF_FIRMWARE
        // DiPlay v0.2.21 自报 firmware=0.1.0（并非应用版本）。同时核对 EA 与名称，
        // 避免把 CARLINKIT 认证证书或单个显示名当成 DiPlay 软件身份。
        val diPlayWire010 = diPlay && normalize(signals.firmwareVersion) == "0.1.0"
        // 艾瑞泽 8（iAP2 自报 Cloudrive / Tiggo / CHERY）：真 iPhone 会话期间会发 disableBluetooth 关闭车机蓝牙，
        // 但直接熄火下车时车机可能来不及 setBtEnable，导致下次上车蓝牙保持关闭；默认不发，仅开关打开时启用。
        val chery = normalize(signals.manufacturer) == "chery"
        val cheryReleasesBluetooth = chery && cheryDisableBluetooth
        val arrizo8ConnectWindowHint = isCheryTiggo320(signals.manufacturer, signals.model, signals.srcvers)
        val bicvGseEv3 =
            normalize(signals.manufacturer) == "bicv" &&
                normalize(signals.model) == "gse,ev3,suv" &&
                normalize(signals.srcvers) == "475.8.3" &&
                normalize(signals.firmwareVersion) == "mica3a01"
        val cadillacVendor =
            normalizedManufacturer == "general motors" && normalize(signals.model) == "mycadillac"
        val myCadillac = cadillacVendor && normalize(signals.srcvers) == "320.17.3"
        val cadillacLateInvite =
            cadillacVendor && (signals.srcvers.isNullOrBlank() || normalize(signals.srcvers) == "320.17.3")
        val roewe490 =
            (normalizedManufacturer == "saic" || normalizedManufacturer.startsWith("saicmotor")) &&
                normalize(signals.model) == "roewe" &&
                normalize(signals.srcvers) == "490.0"
        // 单台实车的自报画像，用于该车上的 AirPlay 行为观察。
        val bmwMgu44 = normalizedManufacturer == "bmw group" && normalize(signals.model) == "mgu-44"
        // 大众车机型号自报 VWxxxx（ID7 VW4131、帕萨特 2025 VW4211），厂商字段并不统一（帕萨特报 Toppower）
        val normalizedModel = normalize(signals.model)
        val vwStreamingInvite = VW_MODEL.matches(normalizedModel)
        val legacyMfi20First =
            LEGACY_MFI_20_FIRST_MARKERS.any { it in normalizeIdentity(signals) } ||
                normalizedManufacturer == "volkswagen" ||
                VW_MODEL.containsMatchIn(normalizedModel)
        val rules =
            buildList {
                add("protocol.${pairing.name.lowercase()}")
                add("behavior.explicit-start-screen-claim")
                if (winPlayHandoff) add("winplay.$winPlayFirmware.network-handoff")
                if (diPlayWire010) add("diplay.wire-0.1.0.bt-retire-retry")
                if (family == Family.CLASSIC_MIB3) {
                    add("iap2.classic-mib3")
                }
                if (carLetter475) add("carletter.475.8.2.no-iap-tunnel")
                if (carLetter475) add("carletter.475.8.2.passive-control-iap")
                if (winPlay && !winPlayHandoff) add("winplay.unverified-firmware")
                if (diPlay && !diPlayWire010) add("diplay.unverified-firmware")
                if (cheryReleasesBluetooth) add("chery.disable-bluetooth")
                if (chery) add("chery.real-wifi-mac")
                if (chery) add("chery.no-iap-tunnel")
                if (chery) add("chery.apple-client-headers")
                if (chery) add("chery.iphone-auth-sequence")
                if (chery) add("chery.mfi-32-only")
                if (vwStreamingInvite) add("vw.streaming-invite-reconnect")
                if (winPlay) add("winplay.vehicle-resolution")
                if (bicvGseEv3) add("bicv.gse-ev3.475.8.3.auto-request-ui")
                if (myCadillac) add("gm.cadillac.auto-request-ui")
                if (roewe490) add("saic.roewe.490.0.transcode-from-start")
                if (roewe490) add("saic.roewe.490.0.no-screen-rebuild")
                if (bmwMgu44) add("bmw.mgu-44.claim-screen-when-video-ready")
                if (bmwMgu44) add("bmw.mgu-44.reuse-wifi-configuration")
                if (myCadillac) add("gm.cadillac.no-hid-arming")
                if (myCadillac) add("gm.cadillac.wait-for-iap-probe")
                if (myCadillac) add("gm.cadillac.late-ctrl-invite")
                if (myCadillac) add("gm.cadillac.media-pcm48-trial")
                if (myCadillac) add("gm.cadillac.screen-pacing-trial")
                if (myCadillac) add("gm.cadillac.media-rocker-trial")
                if (myCadillac) add("gm.cadillac.playback-sync-trial")
                if (myCadillac) add("gm.cadillac.phone-mic-preference")
                if (transcodeOnGeometryMismatch) add("compat.transcode-on-geometry-mismatch")
                if (teardownScreenOnUserReturn) add("compat.teardown-screen-on-user-return")
                if (streamGeometryExperiment) add("compat.stream-geometry")
            }
        return Policy(
            family = family,
            pairingMode = pairing,
            bluetoothRole = if (winPlayHandoff) BluetoothRole.NETWORK_HANDOFF else BluetoothRole.KEEP_DURING_BRINGUP,
            linkGeneration = generation,
            allowBluetoothRetireRetry = diPlayWire010,
            requiresRealBluetoothIdentity = winPlayHandoff,
            memoryKey = memoryKey(signals, mediaCapabilities, receiverInstance),
            rules = rules,
            releaseBluetoothAfterSetup = cheryReleasesBluetooth,
            reportWifiMacInSetup = chery,
            skipIapTunnel = chery || carLetter475,
            probeControlIapAfterScreenSetup = family == Family.CLASSIC_MIB3,
            skipScreenHidArming = myCadillac,
            waitForVirtualIapProbe = myCadillac,
            lateCtrlInviteSrcvers = if (cadillacLateInvite) "320.17.3" else null,
            preferMediaPcm48 = myCadillac,
            paceScreenBursts = myCadillac,
            mediaRockerUuid = if (myCadillac) "4" else null,
            syncCarWithPlayback = myCadillac,
            preferCarWithPhoneMic = myCadillac,
            sendAppleClientHeaders = chery,
            iphoneAuthSequence = chery,
            pinnedMfiChallengeLength = if (chery || bmwMgu44) 32 else null,
            preferLegacyMfi20First = legacyMfi20First,
            arrizo8ConnectWindowHint = arrizo8ConnectWindowHint,
            reconnectOnStreamingInvite = vwStreamingInvite,
            claimScreenOnExplicitStart = true,
            claimScreenWhenVideoReady = bmwMgu44,
            refreshWifiConfiguration = !bmwMgu44,
            // issue #127：出画协商不再限定 WinPlay/奔驰例外。任何接收端都可能出现主屏几何
            // 超出默认 1920 长边上限（2560x1200 等），统一打开策略；实际是否声明由流程按
            // 本轮 /info displays[0] 的合法几何门控（CarWithVideoNegotiation）。
            preferVehicleResolution = true,
            autoRequestCarplayUi = bicvGseEv3 || myCadillac,
            reassertCarplayUiWhenPhoneOwns = myCadillac,
            transcodeFromStart = roewe490,
            transcodeOnGeometryMismatch = transcodeOnGeometryMismatch,
            useStreamGeometry = streamGeometryExperiment,
            // 软件接收端可自行缩放，自动宽高比转码只对硬件车机默认开启。
            transcodeOnAspectMismatch = !winPlay && !diPlay,
            rebuildScreenOnResourceReturn = false,
            teardownScreenOnUserReturn = teardownScreenOnUserReturn,
            screenReturn = if (roewe490) ScreenReturnStrategy.NO_REBUILD else ScreenReturnStrategy.OFF,
        )
    }

    fun bluetoothLossAction(
        policy: Policy,
        videoRunning: Boolean,
        networkHandoffReady: Boolean,
        /** 本会话已请求车机关蓝牙（disableBluetooth）：随后的蓝牙断开是预期结果，不收会话。 */
        bluetoothReleased: Boolean = false,
        /** GS3 初始 SETUP 已写出但应答尚未返回时，车机可能先关闭蓝牙。 */
        setupHandoffStarted: Boolean = false,
    ): BluetoothLossAction =
        if (bluetoothReleased ||
            videoRunning ||
            (policy.bluetoothRole == BluetoothRole.NETWORK_HANDOFF && networkHandoffReady) ||
            (policy.keepNetworkSessionDuringSetupHandoffOnBluetoothLoss && setupHandoffStarted)
        ) {
            BluetoothLossAction.KEEP_NETWORK_SESSION
        } else {
            BluetoothLossAction.END_SESSION
        }

    fun pairingFallback(
        policy: Policy,
        keysEstablished: Boolean,
        noPairing: Boolean,
        pairSetupRejected: Boolean,
        pairingForbidden: Boolean,
        attemptedPairing: Boolean,
        pairingUnsupported: Boolean,
        /** 用户开关「配对失败后尝试明文」：恢复旧兜底，403 仍禁止。 */
        allowPlainAfterFailure: Boolean = false,
    ): PairingFallback {
        if (keysEstablished || pairingForbidden) return PairingFallback(false, false)
        return PairingFallback(
            useBtRetireHack = policy.allowBluetoothRetireRetry && !noPairing && !pairSetupRejected && attemptedPairing,
            // 超时/复位不证明支持明文；只有能力明确声明或端点明确不支持配对才允许降级。
            usePlainSession =
                noPairing ||
                    pairingUnsupported ||
                    policy.pairingMode == PairingMode.ADVERTISED_PLAIN ||
                    (allowPlainAfterFailure && attemptedPairing),
        )
    }

    /** 只输出固定策略标签，不写入 SSID、MAC、序列号或原始身份文本。 */
    fun describe(policy: Policy): String =
        "COMPAT: family=${policy.family} pairing=${policy.pairingMode} bluetooth=${policy.bluetoothRole} " +
            "link=${policy.linkGeneration} btRetireRetry=${policy.allowBluetoothRetireRetry} " +
            "vehicleResolution=${policy.preferVehicleResolution} streamGeometry=${policy.useStreamGeometry} " +
            "rules=${policy.rules.joinToString(",") }"

    private fun memoryKey(
        signals: ReceiverProfile.Signals,
        mediaCapabilities: String,
        receiverInstance: String?,
    ): String? {
        if (signals.model.isNullOrBlank() || signals.manufacturer.isNullOrBlank() || receiverInstance.isNullOrBlank()) return null
        val values =
            listOf(
                normalize(receiverInstance),
                normalize(signals.manufacturer),
                normalize(signals.model),
                normalize(signals.firmwareVersion),
                signals.features?.toString(16).orEmpty(),
                normalize(signals.srcvers),
                signals.externalAccessoryProtocols
                    .map(::normalize)
                    .sorted()
                    .joinToString(","),
                mediaCapabilities,
            )
        val text = values.joinToString("") { "${it.length}:$it" }
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return "rx1_" + hash.take(20).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** WinPlay iAP2 识别消息自报的固件号（`iap.ts` 硬编码）。 */
    private val WINPLAY_HANDOFF_FIRMWARE = setOf("1.2.4", "1.2.5")

    private val VW_MODEL = Regex("\\bvw\\d{4}\\b")

    private val LEGACY_MFI_20_FIRST_MARKERS = listOf("audi", "delphi", "mib", "harman", "porsche")

    private fun normalizeIdentity(signals: ReceiverProfile.Signals): String =
        listOf(signals.name, signals.model, signals.manufacturer).joinToString(" ") { normalize(it) }

    private const val PHYSICAL_ASPECT_RATIO_THRESHOLD = 1.2
    private val VERIFIED_PHYSICAL_LAYOUTS = emptySet<PhysicalLayoutProfile>()

    private fun isCheryTiggo320(
        manufacturer: String?,
        model: String?,
        sourceVersion: String?,
    ): Boolean = normalize(manufacturer) == "chery" && normalize(model) == "tiggo" && normalize(sourceVersion) == "320.17.7"

    private fun normalize(value: String?): String = value.orEmpty().trim().lowercase(java.util.Locale.ROOT)
}
