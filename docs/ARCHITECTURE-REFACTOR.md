# 会话编排与通用兼容架构

架构分析基线：`origin/dev` @ `3a771853`（2026-12-15），应用版本 `v0.1.9`。

状态：**Active**。Phase 0–3c、4a-1a、4a-1b、4a-2a 与 4a-2b 已合入 `dev`（PR #162 / #167 / #194）。
Phase S1（#205）、R4b-1 shadow（#201/#243）与 C2 UDP 2s（#244）已在候选 `0a88efaa` 上完成
G2-L3：奇瑞艾瑞泽 8 实车 ①/②/③/⑤/⑦ 通过，④/⑥ 由 WinPlay 6/6 L2 与 JVM 回放覆盖，
2026-12-10 人工判定通过；R4b-1 已由 PR #243 合入（`76b74ff6`）。R4b-2（#207）于 2026-12-12 随 PR #249 合入
`dev`（`8ae320a6`）；R4c（#209）随后随 PR #253 合入（`6b37e899`），UI 与 Remote Bridge 已迁移到只读
`SessionSnapshot`。当前基线已包含该迁移。BMW iDrive 8 兼容路径已由 PR #256 重放到 `dev`（`83f0f8f5`），
仍位于默认关闭的手动预设与逐次确认之后；脏会话标记、一次性恢复与有界优雅断开属于生命周期安全网，
不推进 R 轨状态迁移阶段。随后 #250 自绘 UI 自适应布局、#255 standard 默认关闭有线实验、#257 天气隐私、
#258 更新提示与 #259 Gitee 更新渠道已合入；这些是产品与分发功能，不改变 R/C 轨状态机契约。
2026-12-13 #264 将 Gitee 发布迁移到 Gitee Go；#265/#266 修复已连其他 Wi-Fi 时的入网（Shizuku 强制切换
车机热点 + 无 Shizuku 时手动引导），同样不改变 R/C 轨状态机契约。2026-12-14 W4-A2/A3/A4/A5/B1（冻结
`ResolvedPolicy`、稳定实例记忆、HEVC/mainBuffered 门控、默认关闭的几何/HID 实验）与 Wi-Fi 权限回归 #273
已合入；A2 行为中性，A3/B1 默认关闭，均不改变 R/C 轨状态机契约。
2026-12-15：`v0.1.9-test.4` 由 `f347fe21` 发布（含 W4 列车与 #273），并在 WinPlay L2 台架上完成
离线 8/8、vehicle suite strict 与冷启动 live 媒体链路验证（视频首帧、1,944 帧 0 丢帧、音频、RTSP、
pair-setup/pair-verify）；随后 #279（更新 HTTP 绕开投屏 Wi-Fi）、#282（Android 14+ local-only Wi-Fi
诊断）、#283（撤销 0x5702 前抢发的 0x4E0E，G0）与 #285（`SocketLease` Stage A，默认关闭、不接线）
合入 `dev`。以上均不改变 R/C 轨状态机契约。当时 `SocketLease` 阶段 B–E、C2-2/C2-3 同候选 L3、C4-4~6（#214）
与 #287（手机流量优先下连续 12s 锁内等待）仍待推进。

2026-12-31：`SocketLease` Stage B 已随 #310 合入；控制通道通用修订 R6 经 owner 审定，
随 #349 单独合入 `dev`（`27ecaf49`）。Stage C（#292）已随 PR #350 合入 `dev`（`22ef1c55`），
接入候选探测与 AirPlay 控制、事件、`/info` 侧信道 TCP；仍默认关闭。

截至 2027-01-01，Stage D 已随 #351 合入 `dev`（`5f2d8042`）。屏幕首发与恢复重建的 TCP 共享本轮租约。
启动发布与租约关闭互斥，发布后的外部可见步骤前后复核取消，先读最终 Socket 状态，最后读租约关闭状态。
[Stage E](SOCKET-LEASE.md) 为本地候选，仅整理双语提示、logbot 诊断与契约测试。租约仍归连接轮次所有。
`compat_socket_lease` 默认关闭，关闭后重连回到旧路径。网络失配、绑定回退与 VPN 快照均不改变终态码。
同候选开关对照、真实 VPN 与无 VPN、切网、音画触控长稳、取消清理、断线重连及跨接收端验证仍待完成。
整包关闭契约 P2 未豁免，默认开启和开关退场均需另行批准。

长期目标：构建一个面向 Android 的**高兼容、可自适应、可持续演进的通用无线 CarPlay
发射端**，而不仅仅是 CarWith 转 CarPlay 工具。本文负责 R 轨道的架构契约、C 轨道的目标
边界和阶段不变量；唯一总路线图与验收状态由
[Issue #164](https://github.com/wangxso/mcarplay/issues/164) 维护，已实施事实与历史证据见
[`IMPLEMENTATION_PLAN.md`](../IMPLEMENTATION_PLAN.md)。

## 0. 当前状态与长期架构

| 项 | 当前值 |
| --- | --- |
| R 轨道 | Phase 0–3c、4a-1a/1b/2a/2b、R4b-1/2 与 R4c 已合入 `dev`（PR #162 / #167 / #194 / #243 / #249 / #253）；遗留 `SessionShadow` 双跑代码与公开可变字段收口（R4d）未清理 |
| Phase 4b/4c | R4b-1 shadow、R4b-2（#207）与 R4c（#209）UI/Remote Bridge `SessionSnapshot` 迁移均已合入 PR #243 / #249 / #253；`SessionStateHolder` 与 `SessionSnapshot` 是当前权威。`currentClient`/`currentSharedSecret`/`currentAudioHost`/`audioPreferCompat`/`connectCancelled` 仍为公开 `var` |
| 生命周期安全网 | `ActiveSessionMarkerStore`、`DirtySessionRecovery` 与 `GracefulTeardownCoordinator` 已在 PR #256 合入；不读写 `SessionStateHolder` 或改变快照契约 |
| C 轨道 | C0/C1-1..5、C2-1..3、C3-G/C3-1..4、C4-0..3 已合入（C2-2/C2-3/C3-3/C4-3 实验默认关闭）；待收口：C2-2/C2-3 同候选 L3（#203/#204 仍 OPEN）、C4-4~6 #214（PR #277 冲突）、#208 TI-9、#212 AT-1 |
| 发布与台架 | `v0.1.9-test.4`（`f347fe21`）完成 WinPlay L2 离线 8/8、vehicle suite strict、test:bench 48 pass/0 fail/3 skipped 与冷启动 live 媒体链路验证；#279/#282/#283/#285 已在 test.4 后合入 `dev`；Gitee Go 自动 tag 流水线 #286/#288/#289/#290 已合入，#287 待修 |
| 核心原则 | R 与 C 不共享 PR；行为变更单独验证、可回滚；实车证据独立 |

### 0.1 长期目标架构

```mermaid
flowchart TB
    subgraph SOURCES["内容源层"]
        CW["CarWith（当前）"]
        CL["CarLife（未来）"]
        OT["其他内容源（未来）"]
    end
    subgraph SENDER["Universal CarPlay Sender"]
        MI["统一媒体源接口"]
        CS["ConnectionSession<br/>状态机 · AttemptRunner · 生命周期"]
        CE["自适应兼容引擎<br/>ReceiverProfile · Resolver · Memory"]
        PROTO["iAP2 | AirPlay | Network | Media"]
        GEO["DisplayGeometry / HID Mapping"]
        DIAG["诊断 · 回归 · 协议回放"]
    end
    subgraph RECEIVERS["无线 CarPlay 接收端"]
        OEM["原厂车机"]
        AFTER["后装车机"]
        SOFT["软件接收端"]
    end
    CW --> MI
    CL -.-> MI
    OT -.-> MI
    MI --> CS
    CS --> CE
    CE --> PROTO
    PROTO --> GEO
    GEO --> OEM
    GEO --> AFTER
    GEO --> SOFT
    DIAG -. 横切能力 .-> CS

    classDef future stroke-dasharray: 6 4,stroke:#8a8a8a,color:#666666;
    class CL,OT future;
```

实线 CarWith 是当前实施范围；虚线内容源仅表示未来扩展点，不属于 #164 当前承诺。
虚线中的 `CarLife` 指未来直接接入的内容源；CarWith 当前使用的本机 CarLife 通道仍属于
现有路径。

### 0.2 R/C 轨道职责

- **R 轨道：会话编排重构（行为保持）**：削薄 `SessionController`，显式化用户会话、连接尝试、
  取消和收尾；不顺手修正协议或车型缺陷。日志、诊断时间线和公开门面语义保持。
- **C 轨道：通用兼容性（行为变更）**：每个 PR 只改变一个可观察行为，必须有单元测试、
  协议回放或台架/实车证据、回滚策略，且不得混入 R 轨道重构。
- `ReceiverCompatibility.Policy`、`VehiclePreset` 和既有已验车型规则是迁移起点和兜底，
  不粗暴删除；目标是逐步收敛到统一 `ReceiverProfile`、解析器和有界记忆。

### 0.3 历史阶段进度（截至 2026-11-30，保留追溯）

以下原始进度来自讨论稿时期，用于追溯各 Phase 的上下文；当前状态以 0 节、Issue #164 和
`IMPLEMENTATION_PLAN.md` 为准。

<details>
<summary>展开历史阶段详细进度</summary>

历史基线：`main` @ `ab0cb93`（v0.1.6，文中早期行号与统计均以此为准，搬移后会漂移）。
状态：Phase 0 的代码护栏已在 `refactor/session-phase0-guardrails` 完成（只加测试与工具，不改生产代码）；基线实车报告待采集；
Phase 1a 进行中：`AttemptScope`/`LegacyAttemptScope` 与 `SessionUiPort` 已在此 PR 栈实现（仍待 dev 合入），`SessionLog` 待做；
本 PR 的 S1 已接入后台断连尾段，S2 已接入完成发布与延后 start（未抽 USER_STOP 记账），S3 已接入视频结束处理（未抽
`attributeAudioTeardown`）；统一 `endAttempt` 待做，尚无实车证据。
Phase 2c 的 `CarWifiLink`/`CarWifiState`、四条凭据入网路径与端点交接网络分派已在 `agy/phase2c*-car-wifi-joiner-20261124`
PR 栈迁入 `net/CarWifiJoiner`；端点归属、配对/推流续体与收尾仍在上层，PR #116 的两条 P3 清理已在该栈处理。
Phase 2d（2026-11-24，已合入 `dev` @ `fc9f489` / #122）在 2c-3 / #118 之上合并完成 2d-A 启动/重试控制流与
2d-B 三个独立 volatile 归因槽抽取：`audio/AudioChannelStarter` 通过窄端口共用原控制器 monitor，`AudioChannelState`
供启动和既有 `AudioTeardown` 活读/清理。RECORD 仍在 gate 外，初始 skip 策略、日志、20 秒/看门狗与 UI 提示保持；
未实现统一 `endAttempt`，未做设备或实车验证。
Phase 2e（本 PR，2026-11-25）在 `dev` @ `d61096f`（已合入 2d / #122、RGP08 / #124）上只做回屏策略中性化、不改行为：
`PassatReturnStrategy`/`PassatReturnPolicy` 改名为 `ScreenReturnStrategy`/`ScreenReturnPolicy`（枚举顺序、key、默认值、
失败判据不变），有效策略收敛到 `ReceiverCompatibility.Policy.screenReturn`（默认 OFF），手动大众资格与惰性偏好读取由
`ReceiverCompatibility.withScreenReturnPreference` 承担；`SessionController` 保留原读取时点、锁、PASSAT 日志与副作用，
队列/重申/恢复/3 秒检查/邀请代码未搬移。未做设备或实车验证。
Phase 2f（2026-11-25，基线 `dev` @ `15397d2`，已合入 2e / #125）把 modesChanged 队列、资源重申、拿回主屏检查、
回屏策略与推流中邀请防抖抽取到 `airplay/ScreenOwnership`：组件与控制器同寿命，客户端对象本体作身份（仍用 `===`），
窄端口全部以中性名定义在 `airplay/` 侧，组件不引用 `SessionController`、`session/`、`service/`、UI 或 settings。
控制器保留 `enqueueModesAssert`/`scheduleModesReclaim` 薄委托、显式 `synchronized(this@SessionController)` 的
恢复失败/策略断开出口、`screenStreamRecovery` 闭包与 `reconnectOnStreamingInvite` 本体；新连接仍只在 `!alreadyRunning`
分支做两个精确 reset（`resetInviteReconnectAt`/`resetTakeBackFailures`），不合并成 `resetAll`。三布尔 OR、首条 reason/
generation/takeBackRetried、让出 200ms、3 秒检查、恢复三态、邀请 15s 防抖与绝对时刻重申逐点保持；恢复闭包与视频管线
未搬移（留待 2g）。未做设备或实车验证。
Phase 2g-1（2026-11-25，基线 `dev` @ `a5b96d2`，已合入 2f / #128）把正式 CarLife 源的构造/路由、
`CarLifeSessionRegistry` 租约与输出槽抽到 `session/StreamPipeline`：组件持有 `registry`/`formal`/`diagnostic`/`output`，
租约仍用 `synchronized(registry)`（同一监视器），事件经中性 `CarLifeStreamPorts` 注入。控制器保留
`currentCarLifeSession`/`isFormalCarLifeActive`/`runningDiagnosticCarLifeSession`/`claimCarLifeSession`/
`releaseCarLifeSession`/`stopFormalCarLife` 薄门面与既有 `currentTouchTarget` 读取；`videoSender`、`newScreenSender`、
`screenStreamRecovery`、尺寸/几何/fps 计算与音频桥仍留在控制器（2g-2）。B-18 旧源迟到 `onEnded` 与日志文案逐点保持。
Phase 2g-2（2026-11-25，已合入 `dev` @ `ccd474e` / #131）把发送端槽、`newScreenSender` 工厂与
主屏流重建闭包并入同一 `session/StreamPipeline`：组件持有 `@Volatile sender`、`ScreenSenderPlan`/`ScreenSenderHooks`
与 `recovery`；恢复闭包原 4 处 `synchronized(this)`（`this` = 控制器单例）改为经注入的
`CarLifeStreamPorts.withControllerLock`（生产绑定 `synchronized(this@SessionController)`），组件内无裸 `synchronized(this)`。
控制器把 `videoSender` 降为组件槽的计算属性门面，`readRecovery()` 只保留三态→`RecoveryOutcome` 映射，
`RoundRetirement.clearRecovery()` 委托组件；尺寸/几何/fps、`reportPanelExperiment`、`record()` 失败分支（含 `ui.*`）、
S3 `VideoEndedHandling` 与音频仍留在控制器，`SessionUiPort` 45/10/2/1/1 计数不变。既有
`EndAttemptTraceTest`/`ScreenOwnershipSourceContractTest` 的扫描目标同步改到组件，断言逐字保留、未删除或放宽。
Phase 2h（2026-11-25，已合入 `dev` @ `9772b7f` / #132）完成 Phase 2 收官：
抽取 `session/SessionLog`（接管日志缓冲、NUL 清洗、时间戳格式化、增量监听与快照，控制器保留全部公开门面签名，
`LogContractTest` 零改动通过）与 `service/ScreenPowerController`（接管物理屏启动恢复、断电、偏好切换与
`retireSession`/B-13 `VideoSender.onEnded`/`disconnect` 三路径恢复策略，锁与日志逐字保持）；
同时消除 3.1 节与 `ArchitectureRulesTest` 允许清单中的 4 处引擎→上层反向依赖（`CarLifeDiagnostics` 改为注入
`CarLifeDiagnosticsHost`、`ExternalHuController` 改为注入 `log`、`BtSnoopActivity` 迁入 `ui/` 并同步清单与入口），
`ArchitectureRulesTest` 允许清单缩减至 3.1 节明确保留的唯一静态广播入口 `bt/CarBluetoothReceiver.kt -> com.mcarplay.app.service`。
Phase 3a（本 PR，2026-11-25，基线 `dev` @ `9772b7f`，已合入 2h / #132）落位真实 `AttemptScope` 与并行双判（零行为变化）：
补全 `session/AttemptScope` 契约（`AttemptCancelled`、`cancelReason`/`cancel`/`checkActive`/`own`/`await`/`sleep`），
新增 `session/RealAttemptScope`（单调取消、独立 `supersede`、锁外 LIFO 资源清理、无中断污染 `sleep`、Per-Waiter 叶锁 `await`）、
`session/DualCheckAttemptScope`（权威返回值 100% 取自 `LegacyAttemptScope`，分歧时去重记录 `SESSION: SCOPE_MISMATCH`）与
`session/AttemptRegistry`（活跃轮次槽与对象身份 `client -> scope` 绑定）；在 `SessionController` 的 7 处精确生命周期点接线，
严格保持 `retireSession()` 不取消当前活跃轮次、`EndAttemptTraceTest` 顺序不变、引擎包生产代码零改动、
`SessionUiPort` 45/10/2/1/1 与 `ArchitectureRulesTest` 允许清单不变；未迁移阻塞等待（留待 3b），未删除旧归属判断（留待 3c），未做设备或实车验证。
Phase 3b（2026-11-26，已合入 `dev` @ `9ac1b4c` / #135）把阻塞等待迁移到可取消 `AttemptScope` 端口并完成 T0/T2 验收（2026-11-26–27，对照 `main` @ `df4c81d`）：16 份 `dev` 候选报告（DiPlay S1–S5、WinPlay S1–S5、艾瑞泽 8 S1–S6）全局 `SCOPE_MISMATCH = 0`；艾瑞泽 8 实车 S1–S6 通过且 S1/S2/S3 时间线 `tl_fails=0`；MacPlay `1.2.4` 仅测 `main` S1/S2 后跳过，30 分钟长测与空端点未测；已具备进入 Phase 3c 的设备前提。
Phase 3c（已合入 #161，2026-11-30，基线 `dev` @ `faf46b6`）删除控制器内的 `DualCheckAttemptScope`/`LegacyAttemptScope` 双判接线：
`RealAttemptScope` 注入 `isObservationCurrent` 守卫（检测 epoch/session 每次活读），直接成为轮次归属权威；
`onCarPlayEndpoint` 内不再读取 `connectCancelled`（只保留 handoff `onAcquired` 的清零写入），`runInitialSetup`、断流邀请、
推流邀请与接收端身份提示改读 scope。`handoffOwnership`、CarLife `registry`/lease、`AirPlayClient.connectionGeneration`
与 `currentClient` 身份判据保留；新增 B-5/B-7、晚到端点、拔线/取消、旧 client 回调与新轮接手 JVM 测试及
`Phase3cSourceContractTest`。`DialogSpec`、`SessionUiPort` 45/10/2/1/1、日志文案/顺序、诊断时间线与协议常量不变；
未做设备或实车验证。`currentClient ===/!== client` 的 10 处身份判据因同一 scope 内 BT 退役重试会重建 client，
无法在不改变语义的前提下折进 scope，保留并登记为 Phase 4 边界。
2026-11-10 对照代码复查后修订过一次，改动见文末「修订记录」。本文已从讨论稿转为
Active 架构契约；当前路线以上文和 Issue #164 为准。

</details>

## 1. 背景与目标

产品级目标是通用无线 CarPlay 发送端：协议行为接近真实 iPhone，兼容方式从车型预设迁移到
能力识别与有界自适应，生命周期、媒体和显示几何都有明确边界。R 轨道负责先把现有可用链路
改造成可测试的基础；C 轨道在不破坏既有接收端的前提下逐步改变可观察行为。

协议层（`carlife/`、`iap2/`、`airplay/`、`bt/`、`net/`、`video/`、`audio/`）的分包和单测覆盖整体健康；问题集中在把它们串起来的
编排层 [`SessionController.kt`](../app/src/main/java/com/mcarplay/app/SessionController.kt)。近几个版本的回归（「连上约 3 秒即断」
「僵尸轮次堵门」「SETUP 后控制通道被关」「旧轮迟到回调停掉新一轮发送端」）都出在**轮次归属与收尾时机**上，而这部分恰好没有
单元测试，只能靠实车回归兜底。

目标（按优先级）：

1. **生命周期显式化**：「一次用户连接」与「一轮端点 → 配对 → 推流」成为两个有类型的对象；三处各自维护的收尾列表合成一份
   按结束原因执行的清单，现在写在注释里的「这里绝不能做 X」由结构和单测守住。
2. **轮次归属只有一种机制**：取代现在并存的 8 种标志/代际/身份比较（见 2.3）。
3. **编排逻辑可单测**：阶段转移、取消、晚到事件、收尾竞态能在 JVM 单测里复现。
4. **车型差异在迁移期只经 `ReceiverCompatibility.Policy` 进入流程**，目标逐步收敛到
   `ResolvedPolicy`；流程代码不出现车型名，也不直接读取 `VehiclePreset`。

非目标：不重写协议实现；不改变任何对车机可见的行为；不迁移到协程；不拆 Gradle 多模块（见 3.5、3.7）；
不顺手修正重构中发现的疑似缺陷（单独开「行为变更」PR）。

## 2. 现状评估

### 2.1 保留的设计

- **按协议边界分包**，底层大多可单测（123 个测试文件、约 1.57 万行，含 `replay/` 协议回放）。
- **兼容策略集中**：[`ReceiverCompatibility.Policy`](../app/src/main/java/com/mcarplay/app/compat/ReceiverCompatibility.kt)
  「协议事实 → 可解释策略」，车机例外以带日期证据的字段登记。重构后要让它成为流程读取车型差异的**唯一**入口。
- **诊断体系独立**：`ConnectionTimeline` / `DiagnosticCode` / `DiagnosticRedactor` 与 `tools/logbot/rules.py` 对齐。
- **会话归进程级单例**（2026-10-11 决策）：Activity 只挂屏，销毁重建不影响管线。这条保留，只是单例变薄。
- **[`CarLifeStateMachine`](../app/src/main/java/com/mcarplay/app/carlife/CarLifeStateMachine.kt) 是现成范本**：
  「socket I/O 与定时器在 `CarLifeSession`，本类只管协议顺序、一次性守卫与转移」。CarPlay 侧照此分离。

### 2.2 问题与数据

下列统计来自 2026-10 的重构起点，只用于说明为什么需要拆分；当前行数、字段数和嵌套深度
以源码为准，不作为 2026-12 的验收结果。

| 项 | 数据（基线） |
| --- | --- |
| `SessionController` 体量 | 4216 行；46 个 `@Volatile`、100+ 个可变状态；近 400 次提交中 39 次改动（全仓最高） |
| 会话主流程 | [`onCarPlayEndpoint`](../app/src/main/java/com/mcarplay/app/SessionController.kt:3149) 单个闭包约 980 行，最深缩进 64 列（约 16 层），`Bg.run` 内再嵌 `Bg.run`，内部定义 `newClient()`/`newScreenSender()`/`failure()` |
| 单测覆盖 | 只有尾部纯函数 `pairingFallback` 有测试；另两处测试直接改写单例字段（`currentClient`、`connectCancelled`、`videoSender`） |
| 取消方式 | `connectCancelled` 62 处、`wasCancelled()` 23 处、`ownsConnection()` 17 处、`sessionStarting` 27 处；24 处 latch/sleep/await 阻塞等待，取消只能等它们自己醒来后查标志 |
| 收尾语义混用 | [`retireSession()`](../app/src/main/java/com/mcarplay/app/SessionController.kt:1165) 既是每轮配对起步的重置，也是终态收尾的一部分；注释里记着「绝不能 detach BT」「绝不能 resetAll」 |
| 车型名散落 | 非注释代码行出现车型/接收端名：`SessionController` 132、`AirPlayClient` 65、`AudioSender` 53、`MainActivity` 47 |
| UI 读状态 | 英雄卡靠轮询 `isSessionRunning() \|\| sessionStarting.get()` 与 `videoSender?.framesSentTotal` 推断状态；`ConnectionStage` 只用于诊断展示，不驱动逻辑 |
| 其他大类 | [`AirPlayClient.kt`](../app/src/main/java/com/mcarplay/app/airplay/AirPlayClient.kt) 3609 行、69 个可变字段（RTSP、配对、info 探测、iAP 隧道、音频协商、屏幕流、event channel 同类）；`MainActivity` 2317 行 |

### 2.3 现存的轮次归属机制

同一个问题（「这个回调/线程还属于当前这一轮吗」）现在有 8 种回答方式，彼此没有统一的先后关系：

| # | 机制 | 位置 | 语义 |
| --- | --- | --- | --- |
| 1 | `sessionStarting: AtomicBoolean` | SessionController | 会话建立互斥；被 6 处外部代码读取（MainActivity、UpdateActivity） |
| 2 | `connectCancelled` | SessionController | 用户取消，**也**被 `onSenderLinkClosed` 用来踢掉配对线程 |
| 3 | `ReceiverDetectionRuntime` epoch | `ownsConnection()` | 端点观测是否属于当前连接 |
| 4 | `AirPlayClient.connectionGeneration` | `isConnectionCurrent` 10 处 | 客户端连接代际 |
| 5 | `currentClient !== client` | 13 处 | 引用身份比较 |
| 6 | `currentCarLifeSession !== session` + `CarLifeSessionRegistry` lease | 3 处 + 注册表 | CarLife 源归属 |
| 7 | `userStopGeneration` + `disconnectCompletion` latch | 断开/重连 | 断开清理完成前不启动新连接 |
| 8 | `BtSessionGate.sessionActive` 全局标志 | 多处置位 | 出站探测静默 |

### 2.4 `SessionController` 职责分布与去向

| 行（约） | 职责 | 去向 |
| --- | --- | --- |
| 94–380 | 常量、`ensure`、日志缓冲、媒体键分发 | `session/SessionLog`；媒体键 → `input/` |
| 380–779 | 状态字段、UI 钩子、`ensureSessionObjects` | `ConnectionSession`；UI 钩子 → `SessionUiPort` |
| 779–869 | 正式 CarLife 源与路由 | `session/StreamPipeline` |
| 869–1073 | `startConnection` / `disconnect` | `ConnectionSession.start/close` |
| 1073–1165 | 物理屏断电/恢复 | `service/ScreenPowerController` |
| 1165–1271 | `retireSession`、`maybeStartAudioNow` | 拆成 `Attempt.close()` 与音频模块 |
| 1271–2100、4130–4181 | 车机热点入网（Shizuku shell、specifier、legacy、手动四条路径） | `net/CarWifiJoiner` |
| 2101–2195 | EA 会话收尾、等 ctrl 邀请 | BT 部分 → `ConnectionSession`；邀请 → `net/EndpointResolver` |
| 2195–2486 | 音频通道启动、档位探测、拆链归因 | `audio/AudioChannelStarter` |
| 2486–2526、2768–3011 | modes 重申、主屏让出/拿回、帕萨特回屏、推流中邀请重连 | `airplay/ScreenOwnership` |
| 2526–2768、3011–3149 | 端点解析、mDNS 合并、晚到端点、邀请重试、初始 SETUP 重试 | `net/EndpointResolver` + `AttemptRunner` |
| 3149–3275、4078–4128 | 主流程：前置检查、绑网分派 | `AttemptRunner.run()` |
| 3275–3523 | 配对、降级（BT 退役重试 / 明文 / 加密升级）、SETUP | `AttemptRunner.pair()/setup()` |
| 3523–3717 | event channel 命令分发（hidSendReport / iAPSendMessage / forceKeyFrame / changeModes / requestUI） | `session/EventCommandRouter` |
| 3717–3955 | 屏幕流、发送端、主屏流重建 | `session/StreamPipeline` |
| 3955–4076 | RECORD、CarLife 起流、音频、`finally` 收尾 | `AttemptRunner.stream()` + `Attempt.close()` |

### 2.5 现存的三条收尾路径

收尾步骤目前分三处手工维护，彼此不同步；2026-10-19「会话断了 45 秒后手机屏突然变黑」与 2026-10-23「熄火后 shell 兜底网络遗留」
都是其中一处漏了步骤（附录 B-13、B-14）。

| 步骤 | 每轮重置 [`retireSession()`](../app/src/main/java/com/mcarplay/app/SessionController.kt:1165) | 车机拆流 `VideoSender.onEnded`（[3833](../app/src/main/java/com/mcarplay/app/SessionController.kt:3833) 起） | 终态 [`disconnect()`](../app/src/main/java/com/mcarplay/app/SessionController.kt:972) |
| --- | --- | --- | --- |
| 停视频发送端 | ✓ | 自身已结束 | ✓ |
| 停 CarLife 源并释放 lease | ✓ | ✓ | ✓ |
| 停 CarWith 音频桥 | ✓ | ✓ | ✓ |
| 停 `AudioSender`、清共享密钥 | ✓ | — | ✓ |
| 关 `AirPlayClient` | ✓ | — | ✓（先按 iPhone 顺序 TEARDOWN） |
| `StreamingWifiLock`、`ScreenLockMonitor`、暗幕 | ✓ | ✓ | ✓ |
| 恢复物理屏 | ✓（点亮） | ✓（车机侧断开时直接休眠） | ✓ |
| `BtSessionGate.sessionActive = false` | ✓ | ✓ | ✓（清理完成后） |
| 音频拆链归因 | — | ✓ | — |
| 清 shell 兜底网络 | — | ✓ | ✓ |
| `bluetoothClient.armAfterSessionEnd()` | — | ✓ | — |
| detach BT 控制会话 / `0xEA01` | 注释禁止 | — | ✓ |
| 停 BT/ctrl/发现器、释放 Wi-Fi、停前台服务 | — | — | ✓ |

### 2.6 全局单例

`SessionController` 直接调用 11 个进程级对象，流程代码因此无法在 JVM 单测里替换依赖：

| 对象 | 调用次数 | 用途 |
| --- | --- | --- |
| `ConnectionDiagnostics` | 44 | 时间线阶段、里程碑、错误码 |
| `ReceiverDetectionRuntime` | 20 | 接收端检测、连接 epoch |
| `Bg` | 20 | 后台任务 |
| `ShizukuGate` / `CarInputClient` | 8 / 5 | shell 能力、物理屏电源 |
| `BtSessionGate` | 6 | 出站探测静默 |
| `ScreenDimmer` / `ScreenLockMonitor` / `StreamingWifiLock` | 5 / 1 / 3 | 暗幕、锁屏监测、Wi-Fi 锁 |
| `CarPlayService` / `VehiclePresetRuntime` | 2 / 2 | 前台服务、车型预设 |

另有 `CompatibilityPrefs`、`DisplayPrefs`、`AutoConnectPrefs`、`TargetDevicePrefs` 等经 `Context` 读取的偏好对象。

## 3. 目标结构

### 3.1 分层与依赖方向

```text
MainActivity / CarPlayService / remote bridge
        │  （只经门面）
        ▼
SessionController（object，薄门面：入口转发 + SessionSnapshot 发布 + 日志）
        │
        ▼
session/ ── ConnectionSession ── Attempt(AttemptScope) ── AttemptRunner
        │        │                     ├─ EventCommandRouter
        │        │                     ├─ StreamPipeline（VideoSender / AudioSender / CarLife 桥）
        │        │                     └─ ScreenOwnership
        ▼        ▼
net/CarWifiJoiner  net/EndpointResolver  audio/AudioChannelStarter  airplay/  iap2/  bt/  carlife/  video/
        │
        ▼
compat/（唯一出现接收端家族/车型名的地方）   diagnostics/（被所有层调用，不反向依赖）
```

依赖规则（由 `ArchitectureRulesTest` 守，见 Phase 0）：

- 引擎层 `airplay/ audio/ bt/ carlife/ compat/ diagnostics/ i18n/ iap2/ input/ media/ net/ shizuku/ transport/ util/ video/`
  **不得**引用根包的 `SessionController`/`MainActivity`/`SettingsContentActivity`/`SenderApp`，也不得引用
  `session/ service/ ui/ settings/ update/ legal/`，只通过构造参数里的回调/接口与上层通信。`R`、`BuildConfig` 不受限。
- 允许清单只保留唯一登记的例外：`bt/CarBluetoothReceiver` → `service`。这是清单静态注册的
  系统蓝牙广播入口，冷启动后负责拉起前台服务；其余 Phase 2h 已消除的反向依赖不得重新引入。
- 新增顶层包必须在测试里归类为引擎层或编排/界面层，否则测试失败。
- `session/` 内的流程代码只读 `Policy` 字段，不按车型名分支。

### 3.2 生命周期：两级对象、一份收尾清单

| | `ConnectionSession` | `Attempt` |
| --- | --- | --- |
| 对应 | 一次用户连接（点「连接」到「断开」/BT 终态） | 一轮端点 → 绑网 → 配对 → SETUP → 推流 |
| 持有 | BT server/client、ctrl 广播、`_airplay._tcp` 发现器、Wi-Fi 连接器、邀请与要帧计数 | `AirPlayClient`、`VideoSender`、`AudioSender`、CarLife 源与音频桥、事件路由、`StreamingWifiLock`、暗幕/熄屏 |
| 收尾入口 | `close(reason)`：终态 | `close(EndReason)`：每轮 |

**收尾只有一份有序清单**，按结束原因决定执行哪些步骤，取代 2.5 里三处各自维护的列表：

```kotlin
enum class EndReason { ROUND_RESET, RECEIVER_ENDED, TERMINAL }
```

| 步骤 | `ROUND_RESET`（下一轮起步） | `RECEIVER_ENDED`（车机拆流） | `TERMINAL`（用户断开/BT 终态） |
| --- | --- | --- | --- |
| Attempt 内资源（发送端、CarLife、音频桥、锁、暗幕、物理屏） | ✓ | ✓ | ✓ |
| 关 `AirPlayClient`、清密钥 | ✓ | 按基线保持不关（见下） | ✓（先 TEARDOWN） |
| 音频拆链归因、清 shell 兜底网络 | — | ✓ | 只清网络 |
| detach BT / `0xEA01`、停 BT/ctrl/发现器、释放 Wi-Fi、停前台服务 | **不执行** | — | ✓ |

- 第一步只做「合并清单」，每个原因执行的步骤集合与基线逐项相同。2.5 表里看起来像遗漏的差异（例如车机拆流时不停 `AudioSender`）
  先原样保留并在 PR 里列出，是否修正另开「行为变更」PR，不混在重构里。
- `ROUND_RESET` 不 detach BT 的依据：DiPlay 在隧道就绪前看到 RFCOMM 断开即判 bring-up failed（2026-10-16，附录 B-4）。
- 基线注释里的「`retireSession` 不得 `resetAll`」（奥迪 3315，2026-10-23）指向的强制横屏覆盖已随虚拟屏桌面删除，
  代码里只剩注释；搬移时把这条注释改写为历史说明，不再当作现行约束。

**Attempt 内部有两处合法的 BT detach，不属于收尾：**

| 场景 | 基线位置 | 条件 |
| --- | --- | --- |
| 配对降级的「BT 退役重试」 | [3420](../app/src/main/java/com/mcarplay/app/SessionController.kt:3420) | `pairingFallback().useBtRetireHack`：`Policy.allowBluetoothRetireRetry`、本轮尝试过配对、pair-setup 未被拒、未遇 403 |
| 空端点等待超时 | [2725](../app/src/main/java/com/mcarplay/app/SessionController.kt:2725) | 等晚到 0x4301 满 5 分钟且没有新一轮接手 |

因此 `Attempt` 不直接持有 BT 句柄，但可以通过 `ConnectionSession` 提供的两个具名请求触发：
`retireBluetoothForPairingRetry()` 与 `dropBluetoothAfterEndpointTimeout()`。除这两个入口外，流程代码没有其他 detach 途径；
`Attempt.close()` 的实现里不出现它们（由一条针对 `ROUND_RESET` 的单测守住）。

### 3.3 `AttemptScope`：统一归属与取消（接口先行）

```kotlin
interface AttemptScope {
    val id: String                       // 即诊断时间线的 attempt id（ConnectionDiagnostics.receiverAttempt()）
    val observation: ReceiverObservation? // 检测侧的 (binding, epoch, session)
    val isActive: Boolean
    val cancelReason: DiagnosticCode?

    fun cancel(reason: DiagnosticCode)    // 幂等；唤醒本轮所有等待并关闭登记的资源
    fun checkActive()                     // 已取消则抛 AttemptCancelled（单点 catch）
    fun <T : AutoCloseable> own(resource: T): T
    fun await(latch: CountDownLatch, timeoutMs: Long): Boolean  // 取消即返回 false
    fun sleep(ms: Long)                   // 可被 cancel 打断
}
```

**接口在抽模块之前定义**（Phase 1），先给一个 `LegacyAttemptScope` 实现：`isActive` 读现有的 `connectCancelled` 与
`ReceiverDetectionRuntime.isCurrent(observation)`，`await/sleep` 仍是分片轮询。这样 Phase 2 抽出的模块从第一天就面向最终接口，
Phase 3 只替换实现，不再回头改调用点。

编号统一：一轮只有一个 id，即诊断时间线的 attempt id；检测侧的 `ReceiverObservation` 挂在 scope 上，不再各自判断。

替换实现后的映射（Phase 3）：

- #1 `sessionStarting` → 「`ConnectionSession.activeAttempt != null`」；外部只读 `SessionSnapshot.phase`。
- #2 `connectCancelled` → `scope.cancel(USER_STOP)` 或 `scope.cancel(BT_LINK_CLOSED)`，原因不再混用一个布尔。
- #3、#5 → `scope.isActive`。
- #4 `AirPlayClient.connectionGeneration` 保留在客户端内部：同一轮里客户端会被重建（BT 退役重试）或重连，它回答的是
  「这条控制连接还活着吗」。编排层的延时任务同时检查 `scope.isActive` 与该代际，但不再用它判断跨轮归属。
- #6 CarLife lease 保留（它还管诊断自检的互斥），lease 归 Attempt 持有，迟到回调先过 `scope.isActive`。
- #7 `disconnectCompletion` → `ConnectionSession.closed: CountDownLatch`，下一次 `start` 等它。
- #8 `BtSessionGate.sessionActive` 由 `ConnectionSession` 在 Attempt 进入配对与收尾时统一置位。

现在每个阻塞点之后的样板

```kotlin
if (wasCancelled()) { if (ownsConnection()) retireSession(); appendLog("…"); if (ownsConnection()) sessionStarting.set(false); return@run }
```

收敛为 `scope.checkActive()`，在 `AttemptRunner.run()` 顶层一处 `catch (AttemptCancelled)` 统一记日志、记诊断、收尾。

### 3.4 显式状态：只管跨轮决策

一轮内部「绑网 → 发现 → 配对 → SETUP → 推流」的推进由 `AttemptRunner` 的线性代码决定，阶段只作为进度上报。
状态机只负责真正出过竞态的**跨轮决策**，避免出现两个真相源：

```kotlin
sealed interface SessionPhase {
    data object Idle : SessionPhase
    data object Listening : SessionPhase                                  // BT 组件在跑，尚无端点
    data class AwaitingEndpoint(val since: Long) : SessionPhase            // 空端点，等晚到 0x4301 或 ctrl 邀请
    data class Establishing(val attempt: String, val stage: ConnectionStage) : SessionPhase  // stage 仅为进度
    data class Streaming(val attempt: String, val audio: Boolean) : SessionPhase
    data class Stopping(val reason: DiagnosticCode) : SessionPhase
}

sealed interface SessionEvent { /* UserStart(automatic), UserCancel, UserDisconnect(reason), Endpoint, LateEndpoint,
                                   WifiCredentials, SenderLinkClosed, CtrlInvite, WifiLost, AttemptEnded(outcome), StreamEnded */ }

/** 纯函数：只决定下一状态与要执行的动作，不做 I/O。 */
fun transition(phase: SessionPhase, event: SessionEvent, policy: Policy?): Pair<SessionPhase, List<SessionAction>>
```

- 进入 `transition` 的判断：推流中忽略冗余 0x4301 / 0x5703、「已有会话在处理中」、BT 断开时 `KEEP_NETWORK_SESSION` 与
  `END_SESSION`、空端点等待期间的邀请与晚到端点、收尾时补投暂存的晚到 0x4301、推流中邀请是否重连、运行中再次「启动连接」不清计数。
  附录 B 的每条事故对应一条具名测试。
- `ConnectionStage`（诊断）继续由 `AttemptRunner` 在阶段边界写入时间线，`Establishing.stage` 取同一个值。
- UI 只读 `SessionSnapshot(phase, phaseHint, framesSent, audioActive, scalePercent, targetFps)`，
  取代 `isSessionRunning() || sessionStarting.get()` 与直接读 `videoSender`。

### 3.5 线程模型（决策：不引入协程，不引入事件线程）

- 保留「每个 Attempt 一条阻塞线程，按阶段线性执行」的写法：BluetoothSocket、Socket、`requestNetwork` 回调都是阻塞或回调式 API，
  线性代码最好读，也与 `CarLifeSession` 一致。
- 状态由 `SessionStateHolder` 持有：一把锁内同步执行 `transition` 并更新 `SessionSnapshot`，返回的动作在锁外执行；
  阻塞动作交给 Attempt 线程或 `Bg`。不设单独的事件线程。
- 门面方法保持同步语义：`startConnection()`、`disconnect()`、`cancelConnecting()` 现在是 `@Synchronized`，界面在调用后立刻读状态。
  返回前状态必须已经翻转，这是不变量（见第 4 节）。
- 取消靠 `AttemptScope` 关闭登记的 socket/连接器并唤醒等待，不再依赖「等它自己醒来查标志」。
- 项目当前没有 `kotlinx-coroutines` 依赖；迁移协程的收益（结构化取消）已由 `AttemptScope` 覆盖，成本是全量改写阻塞 I/O，不划算。

### 3.6 车型差异规则

- 流程代码（`session/`、`net/CarWifiJoiner`、`audio/AudioChannelStarter`、`airplay/ScreenOwnership`）只能读 `Policy` 字段。
- `VehiclePreset` 与既有车型规则保留为迁移起点、用户显式兜底和回归基线；C 轨道的目标不是
  立即删除它们，而是把默认路径迁移到 `ReceiverProfile`、能力探测和有界记忆，只有确有必要
  的接收端例外才保留专用规则。
- 现有直接分支（Phase 2e 已把 `passatReturnStrategy()`/`applyPassatReturnStrategy` 改为
  `currentScreenReturnPolicy()`/`applyScreenReturnStrategy` 并收敛到 `Policy.screenReturn`；音频/RECORD 里的车型判断仍留待后续阶段）
  改为 `Policy` 上的具名字段，
  字段 KDoc 保留日期证据，与现有 `Policy` 写法一致。
- 车型名可以继续出现在注释与日志里（日志文本是 logbot 契约，见 4）。架构测试只检查去掉注释和字符串后的标识符：
  按驼峰/下划线拆词后不得出现 passat、audi、honda、cadillac、diplay、winplay、macplay、chery、arrizo、mib3、id7、vw、cinemo。
  上述流程文件建立前，这条规则没有可扫描的文件。
- 因此 `airplay/ScreenOwnership` 不能直接搬：`PassatReturnStrategy`/`PassatReturnPolicy` 这类带车型名的类型已由 Phase 2e 改为
  `Policy.screenReturn` 中性字段（`ScreenReturnStrategy`/`ScreenReturnPolicy`），2f 才可以做抽取。

### 3.7 不拆 Gradle 多模块

单 `app` 模块 + 包边界 + 架构测试已经足够；多模块会牵动 `standard`/`remote` flavor、Spotless、lint baseline 与 CI 门禁，
收益只是编译隔离。若将来想把纯 JVM 协议层抽成 `:protocol` 以加速测试，再单独评估。

### 3.8 依赖注入：`SessionEnvironment`

2.6 的全局对象不改实现，只在编排层前面加一层接口，生产实现逐个转发到现有对象，测试提供假实现：

```kotlin
interface SessionEnvironment {
    val diagnostics: SessionDiagnostics   // ConnectionDiagnostics + timeline
    val detection: ReceiverDetectionPort  // ReceiverDetectionRuntime
    val bluetoothGate: BluetoothGatePort  // BtSessionGate
    val screen: ScreenPort                // ScreenDimmer、ScreenLockMonitor、CarInputClient 的物理屏电源
    val shell: ShellPort                  // ShizukuGate、Shell
    val prefs: SessionPrefs               // 各偏好对象与 VehiclePresetRuntime
    fun background(name: String, block: () -> Unit)   // Bg.run
    fun uptimeMillis(): Long
}
```

按需引入：抽哪个模块，就只把它用到的那几个对象收进来，不一次性包完。`WifiCarPlayConnector` 这类直接依赖
`ConnectivityManager` 的具体类同理，抽 `CarWifiJoiner` 时先提取它用到的方法为 `CarWifiLink` 接口。

### 3.9 自适应兼容目标（C 轨道）

C 轨道不重写整个协议栈，而是在既有 `ReceiverProfile.Signals`、`ReceiverCompatibility.Policy`
和记忆组件上补齐统一决策边界：

- **`ReceiverProfile`**：接收端身份、固件、协议能力和显示能力的客观事实，不直接产生副作用。
- **`CompatibilityResolver`**：把 profile、用户设置和策略来源解析为本轮可执行规则。
- **`CompatibilityMemory`**：有界、可过期、按统一 `receiverKey` 隔离的成功/失败经验，禁止用
  `"unknown"` 等不稳定键跨设备共享。
- **`ResolvedPolicy`**：每轮冻结的策略及来源，供 iAP2、AirPlay、Network、Media、Display 和
  Input 读取；流程代码不得自行按品牌或版本猜测。

策略优先级从高到低：

| 优先级 | 来源 |
| ---: | --- |
| 1 | 本端真实能力与不可突破的安全约束 |
| 2 | 用户显式设置（在合法能力范围内） |
| 3 | 有证据支撑的接收端强制兼容规则 |
| 4 | 已验证的本地接收端记忆 |
| 5 | 现有自动识别策略 |
| 6 | 通用默认策略 |

自适应必须满足以下上限：

- 同一轮连接内的探测次数、单次用户连接的总尝试次数均有界；
- 明确拒绝、网络故障和用户取消分类记录，不把不可归因失败写入接收端记忆；
- 已知可用配置优先，失败记忆有 TTL，固件或能力变化后失效；
- 一次成功只证明该接收端/固件/能力组合，不自动扩大为车型族支持；
- C4 几何和 C3 记忆均先观察或实验开启，失败只回滚对应接收端，不全局关闭通用路径。

## 4. 不变量（每个 PR 都必须保持）

1. **日志文本是契约**：[`tools/logbot/rules.py`](../tools/logbot/rules.py) 按日志文本匹配（如 `CARLIFE:` 前缀、
   `VIDEO: 车机关闭了屏幕数据口`、`POWER: 未豁免电池优化`）。搬移时日志前缀与措辞逐字保留；必须改时同 PR 改 rules.py 与其测试。
2. **诊断时间线与日志序列不变**：同一接收端、同一操作序列，`ConnectionTimeline` 的 stage/milestone 顺序与 `DiagnosticCode` 不变；
   行为保持的 PR 还要求按标签分组、归一化后的日志行序列一致（用 Phase 0 的对比脚本，见第 6 节）。
3. **对车机可见的行为不变**：报文顺序、时序常量（`CTRL_INVITE_WAIT_MS`、`SPECIFIER_JOIN_TIMEOUT_MS` 等）、重试次数原样搬移，常量连同注释一起走。
4. **门面 API 不变**：MainActivity、CarPlayService、UpdateActivity、`remote` flavor 的 `BridgeCommands` 调用的公开成员保持签名，
   内部改为转发；`sessionStarting`、`videoSender` 这类直接暴露的可变字段在 Phase 4c 统一换成 `SessionSnapshot` 后再删。
5. **门面方法保持同步语义**：`startConnection()`、`disconnect()`、`cancelConnecting()` 返回前状态已经翻转，界面随后读到的是新状态。
6. 不在视频、音频、UI 线程上做磁盘 I/O；`applicationId`、`run-as` 路径不动；remote 调试桥、服务器与命令白名单代码不进 `standard`。有线 USB 实验代码仅作为默认关闭的 root opt-in 编入 `standard`，显式启用前入口保持隐藏，且不改变无线/CarWith 的启动路径或 Shizuku 授权。

## 5. 分阶段实施

每个 PR 只做一件事，标题标明类型：

- **行为保持**：对车机和用户不可见；允许新增接口与转发层；日志序列与时间线必须和基准一致。
- **行为变更**：有意改变可见行为（包括修正重构中发现的疑似缺陷），单独开，单独验证。

规模：S 约 200 行以内，M 200–600 行，L 600 行以上（含测试）。回归级别 T1/T2 见第 6 节。

### Phase 0：护栏（不改行为，可随时合入）

已完成（`app/src/test/java/com/mcarplay/app/architecture/`）：

- `ArchitectureRulesTest`：扫描主源码中去掉注释与字符串后的代码，断言 3.1 的依赖方向，并执行 3.6 的车型名规则；
  允许清单只保留 `bt/CarBluetoothReceiver.kt -> service`，例外修复后若不删清单条目，测试同样失败；每个顶层包都必须归类。
- `LogContractTest`：解析 `tools/logbot/rules.py`。`LOG_PATTERNS` 的每条规则都要归入「依赖应用措辞」或「只看系统文本」；
  依赖应用措辞的短语（`CARLIFE:`、`VIDEO: 车机关闭了屏幕数据口`、`VIDEO: CarWith 参数集`、`STREAM_END_SCREEN_OFF`、
  `POWER: 未豁免电池优化`、`VIDEO: 转码统计`）必须仍出现在主源码的字符串字面量里；`STAGE_LABELS` 与 `ConnectionStage` 的名称和
  文案一致，`CODE_ADVICE` 覆盖全部 `DiagnosticCode`。
- `KotlinSourceTest`：覆盖上面两项依赖的词法拆分（嵌套块注释、字符串模板、原始字符串、字符字面量、转义引号）。
- 已做反向验证：在 `net/EndpointHosts.kt` 加一行 `import com.mcarplay.app.SessionController`，并把 `VIDEO: 转码统计` 改成别的措辞，
  对应两个测试都失败；验证后已还原。
- 历史事故对照表（附录 B）。
- 对比脚本 `tools/compare_diagnostics.py`（附 `test_compare_diagnostics.py`），用法与判据见第 6 节。`LogContractTest` 同时守住它依赖的
  报告分节标题、报告头时间和进程起点日志行的格式。脚本只用合成报告和本机的自检日志验证过，还没有在真实支持报告上跑过。

待完成：

- **基线实车报告**：按附录 A 在新阶段起点上跑接收端矩阵，留存脱敏支持报告（不进仓库）。

完成标准：门禁通过；对比脚本可用；基线报告已归档。

### Phase 1：接口先行与收尾合一（行为保持）

改动小，直接针对收尾类回归，放在抽模块之前。

| PR | 内容 | 规模 | 测试 |
| --- | --- | --- | --- |
| 1a | 定义 `AttemptScope`（先用 `LegacyAttemptScope`，读现有标志）、`SessionUiPort`（`phaseHint`/`uiHintSink`/`dialogSink`/`ssidSink`）、`SessionLog`；`SessionController` 内部改为经这些接口访问，不搬代码 | M | `LegacyAttemptScope` 与旧判断等价的表驱动测试 |
| 1b | 引入 `SessionEnvironment`，先只收 `ConnectionDiagnostics`、`BtSessionGate`、屏幕相关对象（收尾清单要用的那些） | M | 假环境可记录调用顺序 |
| 1c | 收尾合一：`retireSession()`、`VideoSender.onEnded` 的收尾段、`disconnect()` 改为调用同一份 `endAttempt(EndReason)` 清单，各原因的步骤集合与 2.5 的表逐项相同 | M | 三种原因各一条「步骤集合与顺序」测试；`ROUND_RESET` 不触发 BT detach；附录 B-4、B-13、B-14 |

完成标准：收尾清单从 3 处降到 1 处；T2 回归通过。

### Phase 2：行为保持的抽取（削薄 `SessionController`）

每项先加必要的接口缝，再把代码移过去。按耦合从低到高排序。

| PR | 内容 | 规模 | 测试 |
| --- | --- | --- | --- |
| 2a | `session/EventCommandRouter`：3523–3717 的 `when(command["type"])` | M | 五类命令的分发；非当前轮丢弃 |
| 2b | `net/EndpointResolver`：`awaitCtrlInvite`、`resolveEndpointHost`、`mergeBrowserEndpoint`、`enrichEndpointFromBrowser`、`preferEndpoint`、`txtValue` | M | 端点合并优先级、IPv6-only、邀请超时（纯函数部分直接测） |
| 2c | `net/CarWifiJoiner`：1271–2100、4130–4181 与 4078–4128 的分派；先提取 `CarWifiLink` 接口；状态 `boundCarSsid`/`lastCarWifiSsid`/`lastWifiPsk` 归入 `CarWifiState`；这段代码里 58 处对会话标志和 UI 钩子的引用改走 1a 的接口 | L | 四条入网路径的回退顺序、取消、超时；附录 B-2 |
| 2d | `audio/AudioChannelStarter`：`startAudioChannel`、`attributeAudioTeardown`、`audioCandidateKeys`、`maybeStartAudioNow`、`retryAudioAfterClaimReturned` 及 `activeAudio*` 状态 | M | 档位候选顺序、20 s 存活窗口归因、看门狗守卫；附录 B-15 |
| 2e（已完成） | 帕萨特回屏改为 `Policy` 上的中性字段（不搬代码）：`ScreenReturnStrategy`/`ScreenReturnPolicy`、`Policy.screenReturn`、`ReceiverCompatibility.withScreenReturnPreference` | S | `ScreenReturnPolicyTest`（原 `PassatReturnPolicyTest` 精确改名）、`ReceiverCompatibilityTest` 资格/叠加矩阵、`CompatibilityPrefsScreenReturnTest` |
| 2f（已完成） | `airplay/ScreenOwnership`：`ModesAction` 队列、`enqueueModesAssert`、`scheduleModesReclaim`、`scheduleTakeBackCheck`、回屏策略、推流中邀请重连 | M | 合并语义、让出/拿回间隔；附录 B-11、B-17 |
| 2g-1（已合入 #130） | `session/StreamPipeline` 的 CarLife 半：正式源构造/路由、`CarLifeSessionRegistry` 租约、输出槽（`CarLifeOutput`）与 `stopFormal`；控制器保留 `videoSender`、`newScreenSender`、`screenStreamRecovery` 与尺寸/几何/fps 计算 | M | `StreamPipelineCarLifeTest`/`StreamPipelineCarLifeIntegrationTest`、`StreamPipelineSourceContractTest`；入流门控、旧源迟到回调隔离；附录 B-18 |
| 2g-2（已合入 #131） | `session/StreamPipeline` 的发送端半：`sender` 槽、`newScreenSender` 工厂与主屏流重建闭包（`recovery`），恢复闭包内的锁改为注入的 `withControllerLock`（绑定控制器监视器） | M | `StreamPipelineScreenTest`/`StreamPipelineIntegrationTest`；恢复三态/原子发布/回滚；改写 `EndAttemptTraceTest` 2 测与 `ScreenOwnershipSourceContractTest` 1 测的扫描目标 |
| 2h（已合入 #132） | `session/SessionLog`、`service/ScreenPowerController`；消除 3.1 列出的反向依赖（`CarLifeDiagnostics`、`ExternalHuController`、`BtSnoopActivity`） | S | `SessionLogTest`、`ScreenPowerControllerTest`（含 B-13 与三路径恢复）、`Phase2hSourceContractTest`；`ArchitectureRulesTest` 允许清单删去 4 项，仅保留 3.1 注明之 `CarBluetoothReceiver` |

完成标准：`SessionController` 的 `@Volatile` 字段从 46 降到 15 以内；全局单例的直接调用只剩在 `SessionEnvironment` 的生产实现里；T2 回归通过。

### Phase 3：统一轮次归属（中风险）

- 用真正的 `AttemptScope` 实现替换 `LegacyAttemptScope`，按 3.3 的映射处理 #1–#8；先让新旧两套并行判断并在不一致时记
  `SCOPE_MISMATCH` 日志，跑一轮实车后再删旧判断。**Phase 3a–3b 已完成；Phase 3c 已删除双判接线。**
- 把 24 处阻塞等待改为 `scope.await/scope.sleep`，取消时立即返回。**Phase 3b 已完成。**
- 测试：在假环境上覆盖「各阶段中途取消」「配对中 BT 断开」「收尾窗口内晚到 0x4301」「断开后立即重连」「旧 CarLife 源迟到回调」；附录 B-5、B-7。**Phase 3c 已补 B-5/B-7、晚到端点、拔线/取消和旧 client 回调测试。**

完成标准：归属机制从 8 种降到 `AttemptScope` 加 CarLife lease 与客户端内部代际；`connectCancelled`、`ownsConnection()`、
`currentClient !== client` 在流程代码中归零；`SCOPE_MISMATCH` 在 T2 回归中未出现。Phase 3c 已让
`onCarPlayEndpoint` 流程内的 `connectCancelled` 读取归零，但 `currentClient` 身份判据与跨轮/空端点路径的
`connectCancelled` 门面仍保留，其中 10 处 client 身份判据作为 Phase 4 的 `ConnectionSession` 边界处理。

### Phase 4：显式状态（中高风险，拆片实施）

| 切片 | 内容 | 状态 | 规模 | 测试 |
| --- | --- | --- | --- | --- |
| 4a-1a | 两个具名非终态蓝牙 detach 请求；只替换配对回退和空端点超时两处；不改 join/discover/pair/setup/stream 算法 | DiPlay 0.2.22 T1 通过，PR #162 已合入 `dev`（`e4e3e11`） | S | B-12 与 timeout 调用条件、原有 server-before-client 顺序 |
| 4a-1b | `ConnectionSession`、`Attempt`、A1/A2 身份测试与四个生命周期委托；`Attempt` 只封装一轮输入和原始 `RealAttemptScope` | 已合入 `dev`（`1529eb9`，PR #167） | M | 同 scope A→B client、同 client 旧 generation、空端点 detach；附录 B-6 |
| 4a-2a | `AttemptRunner` 迁移 join/discover/pair/setup；控制器保留入口接纳、拒绝、暂存和跨轮恢复 | 已合入 `dev`（`1529eb9`，PR #167） | M | 阶段顺序；附录 B-16 |
| 4a-2b | 媒体启动、事件接线与屏幕计划工厂（`AttemptEventWiring`、`AttemptScreenPlanFactory`、`AttemptMediaStartup`）；仍只保留一条执行路径 | 已合入 `dev`（PR #194） | M | RECORD→SETUP→dataPort→隧道/恢复→视频→音频顺序；初始音频不补第二次 RECORD |
| 4b | `SessionPhase` + `transition`，先 shadow 对比状态和动作计划；不得同时执行两套副作用或新增状态写权 | R4b-2（#207）已由 PR #249 合入 `dev`，提交 `8ae320a` | M | 8 类事件矩阵；每个高风险分支断言命中分支与动作；附录 B 中 transition 事故逐条成为具名测试 |
| 4c | UI 改读 `SessionSnapshot`；收口 `sessionStarting`、`videoSender` 等可写入口；调整直接改写单例字段的测试 | PR #253 已合入 `dev`（基线 `origin/dev@6b37e899`） | M | 快照在门面方法返回前已更新；高频帧计数不逐帧回调 UI |

Phase 4c 使用不可变 `SessionSnapshot` 经 `AtomicReference` 发布。界面、服务、设置与 Remote Bridge 每次从同一快照
取连接状态；主线程读取不获取会话状态锁。帧数由独立后台采样器每秒更新，Activity 仍按原 1 秒节奏渲染，不在帧回调
中投递 UI 更新。`get_state` 的原有 `wifi=… bt=… ctrl=… 会话=…` 文本和启动/停止命令的同步返回约定保持不变。
`SessionUiPortInventoryTest`、Phase 4c 源码与快照测试、日志契约及 remote bridge/USB 测试覆盖迁移边界；本阶段不改变
接收端协议或设备行为，不以本地构建结果声明实车兼容性。

完成标准：`onCarPlayEndpoint` 的最深嵌套从 16 层降到 4 层以内，单个阶段方法不超过约 150 行；附录 B 的事故都有对应测试；
`SessionController` 只剩门面；T2 回归通过且与基准一致。

### Phase S1：统一投影源契约（Issue #205）

S1 在现产品源上先验证内容接入与通用发送链解耦，不改发送策略、状态权威或协议字节：

- Rebase（2026-12-08）：本分支基于 `dev@ef12e3b2`（含 Waves 0–1 与 #233/#234/#235/#242）。
  冲突解决保留宽屏协商回退、让出屏幕 TEARDOWN、媒体导航与 CarWith HUD 时序；HUD 是 CarWith
  特定回调，经 `CarWithProjectionSource` 适配器透传，媒体与控制面仍共用统一投影契约。
- `media/ProjectionSource` 定义源的生命周期绑定、要帧、触控/硬按键与日夜模式控制面；
  `media/ProjectionOutput` 定义视频访问单元、类型明确的 `SourceAudioEvent`（格式/PCM/结束）与结束/返回车机事件。
- `carlife/CarWithProjectionSource` 把现有 `CarLifeSession` 七口、握手、解析与反控适配到契约；
  `session/StreamPipeline.newFormalSession` 只负责把契约事件接回原有 IDR 门控、时间线、有界队列与音频桥。
- `SimulatedCarWithMediaSource` 同样实现契约，并接入既有虚拟接收端 E2E；两者共用
  `session/ProjectionMediaOutput` 的 IDR 门控、时间线、视频尺寸协商、音频桥与 `onEnded` 上抛。
  模拟源 E2E 直接消费该输出，覆盖画面、音频、触控、IDR 与源中止后的旧输出隔离，但不经过
  `StreamPipeline` 的源租约；重连/取消由 `StreamPipelineProjectionLifecycleTest` 用测试装配的
  `RoundSlots`/`RoundActions` 驱动真实 `RoundRetirement`（stopSender/stopAudio/stopBridge/
  stopFormalCarLife）和真实 `CarLifeSession` 入口，断言旧源迟到回调不停新 sender、不串音，
  取消后 sender/桥/租约清理与再次 claim；生产 `SessionController.roundRetirement` 的槽位/动作
  装配不在这条测试内。
- 生产未发布/恢复窗口：`CarWithProjectionSource` 的适配输出在 `publishOutput` 前或
  `installRecovery` 清空 `output` 期间，音频仍经 `handleSourceAudioEvent` 回退到 nativeBridge
  （含 MEDIA_STOP/Ended 的 `acceptedMediaStops` 复核），返回车机仍直接走当前会话路由
  （`StreamPipelineProjectionContractTest`）；共享消费不再用秒级 CarLife 时间戳回写
  `ExternalVideoFrame`，保留模拟源亚秒 PTS 与 data/SPS/PPS 引用。
- 共享 `ProjectionMediaOutput` 不重复判轮（`isCurrent` 仅用于直接消费模拟源的 E2E/单测）；
  旧轮身份守卫保留在 `StreamPipeline.newFormalSession` 为 `CarWithProjectionSource` 附着的
  输出绑定层，以及 `StreamPipeline` 的 video、audio、return-to-car、onEnded 各事件入口。
  生产视频与 internal `handleAccessUnit` 共用 `deliverVideoFrameIfCurrent`，在输出锁内复核
  `formal`/`output`/`sourceEnded`，避免结束与逐帧回调竞态在时间线结束后继续提交。
  帧头 `video:main` PTS 由每次 attempt 的 `MonotonicVideoFrameTimestamp` 分配，初始与恢复
  replacement sender 共用并保证至少前进 1 微秒，避免系统时钟同值/回退造成重复 PTS。
- 控制面已迁移：`AttemptScreenPlanFactory` 的 `ExternalVideoSource` 要帧与 `SessionController`
  的触控、硬键、夜间初始/变更（含 HARD_KEY_MEDIA_START、Siri/导航键）都经
  `StreamPipeline.currentFormalSource()` 的当前 `ProjectionSource`；停止/重连后 provider 解析
  不到旧源，命令仍同步返回。`StreamPipelineProjectionControlPlaneTest` 覆盖要帧恰好一次、
  触控、硬键、初始夜间 claim、Siri/VR 适配、HARD_KEY_MEDIA_START 当前源守卫与旧源隔离。
  初始夜间与 MEDIA_START 有生产 helper 行为测试；Siri/VR 由 `AttemptEventWiring` 行为测试
  覆盖。`controllerSourceContractPinsProductionWiringOrder` 只钉住 SessionController 的源码
  顺序/适配器形状（claim→初始夜间、armAutoPlay 守卫→发键、currentCarLife 绑定），属于源码
  契约而非运行行为证据；生产 claim 顺序、armAutoPlay 调用点和 currentCarLife 适配器仍未由
  SessionController 级运行测试覆盖。握手、字节序、心跳、媒体时序和接收端策略未改。
- 回滚边界（原始候选线性历史；rebase 后以当前分支为准）：
  rebase 后当前分支只含 `ef12e3b2` 之后的 PR 提交。完整特性回滚：
  `git revert --no-commit $(git rev-list --reverse ef12e3b2..<pr_head>)`，然后
  `git commit -m "Revert #205 projection source chain"`；不要使用 rebase 前 SHA 或分支名。
  以下原始候选 SHA 仅保留审计信息，当前分支不再包含：
  1. `9ad6aa3`：`ProjectionSource`/`ProjectionOutput`/`SourceAudioEvent` 契约与 CarWith/模拟源接入；
  2. `d2264e3`：生产与模拟源共享 `ProjectionMediaOutput`，引入当前输出/源绑定；
  3. `c4268be`：P1 未发布/恢复窗口音频与返回车机回退、P2 亚秒 PTS 与共享消费引用保留；
  4. `046f264`：控制面要帧/触控/硬键/夜间/Siri 迁移到当前 source，把初始夜间改为 claim 后应用，
     并包含 `CarLifeAudioBridge.acceptedMediaStops` 观测与 `StreamPipelineProjectionLifecycleTest`；
  5. `2f5074b`：仅四行控制面测试断言（初始夜间 helper 契约），不改生产逻辑；
  6. `0531e98`：`applyClaimNightMode`/`sendMediaStartIfCurrent` helper、整链 E2E 与控制面测试；
  7. `93edeac`：仅文档；
  8. `a6ea03f`：整链 E2E 生产分支、控制面源码顺序测试与授权记录；
  9. `3d5eac8`：仅 `#201` 哈希文档；
  10. `4222b6c`：仅回滚范围文档；
  11. 本轮复审提交：E2E VideoConfig/新 IDR/桥 worker/onReturnToCar 守卫与回滚命令文档
     （固定 SHA 见 PR #222 头部与本轮 worker 报告）。
  原始候选固定 SHA 回滚（rebase 前历史，仅作审计）：将 `<candidate_sha>` 替换为旧候选头部 SHA：
  `git revert --no-commit $(git rev-list 21b29b6..<candidate_sha>)`，然后
  `git commit -m "Revert #205 candidate chain"`。**不要**在 rebase/merge 后用
  `21b29b6..HEAD` 或分支名做范围，否则会把 #201/dev 等无关提交一起撤掉；集成后必须改用
  `git revert -m 1 <merge_sha>`（merge）或 `git revert <squash_sha>`（squash）。
  当前链上**不要**直接 `git revert 2f5074b`、`git revert 046f264` 或 `git revert c4268be`：
  后续测试/文档已改同一文件，dry-run 分别在控制面测试、SessionController/文档、StreamPipeline/
  契约测试/文档产生冲突。已在固定候选 SHA 上验证的后缀回滚命令（`git rev-list` 输出新到旧）：
  `git revert --no-commit $(git rev-list 2f5074b^..<candidate_sha>)`（回到 `046f264`，保留控制面）；
  `git revert --no-commit $(git rev-list 046f264^..<candidate_sha>)`（回到 `c4268be`，保留 P1/PTS）；
  `git revert --no-commit $(git rev-list c4268be^..<candidate_sha>)`（回到 `d2264e3`，重新引入
  P1/PTS）；同理 `d2264e3^..<candidate_sha>` 回到 `9ad6aa3`，`9ad6aa3^..<candidate_sha>`
  回到 `21b29b6`。集成后同样改用 merge/squash 回退，不要用分支范围。
  只撤前五笔而保留 `0531e98` 会让测试引用已删除的 `ProjectionSource`/`currentFormalSource`/
  helper 而无法编译；完整回滚必须包含 `0531e98` 及后续测试/文档提交，或对 squash 后的提交
  整体回退。单撤 `2f5074b` 只想移除四行断言时，因后续测试文件改动已冲突，需手工反打该四行
  或连同后续证据一起用后缀命令。单撤 `046f264` 会同时撤控制面源路由与初始夜间 claim 后应用。
  `sendMediaStartIfCurrent` 是有意的当前源守卫行为收窄：旧轮竞态下从“向旧 source 发送”变为
  “不发送”。完整候选链回滚是特性回滚并移除共享输出，不应误写成同一 P1/PTS 缺陷重新引入。
  若只撤回生产 CarWith 接线而保留模拟源，必须保留 `media/*`、`SimulatedCarWithMediaSource` 与
  共享消费测试资产作为独立边界，且不得称为 #205 完整回滚。
- 状态：离线 E2E、JVM 集成、单元与控制面测试已完成；
  `EndToEndVirtualCarPlayTest.endToEndStreamPipelineClaimReconnectCancelWithVirtualReceiver`
  已从 `claim` 经 `publishOutput`、真实消费/发送端和虚拟接收端覆盖首帧、PCM、控制面、
  回原车暂停/VideoConfig+新 IDR 恢复、重连、旧轮隔离与取消清理。恢复前先注入 P 帧并断言
  其不得放行；恢复后断言先重发 opcode=1 VideoConfig、再出现新的 opcode=0 帧，避免“先漏 P
  帧”也通过。该 E2E 的“恢复”是 `VideoSender` 的 `ScreenOutputGate` 暂停后等新 IDR 恢复，
  **不是** AirPlay 主屏流 re-SETUP/RECORD 或 `installRecovery`；后两者仍由
  `StreamPipelineScreenTest`/独立恢复测试和 L3 覆盖。该 E2E
  是 pipeline 级证据：使用真实 client modes 的 `phoneOwnsScreen`，但 sender plan、
  `RoundSlots`/`RoundActions` 为测试装配；逐轮新建 `AudioSender`/`CarLifeAudioBridge` 并验证
  初始化/退役，旧轮音频在新轮 pacer 停止后对虚拟接收端包数做负向断言。所有等待均为有界
  超时，虚拟接收端只使用本机 loopback。`StreamPipelineProjectionContractTest` 另覆盖
  未发布/恢复窗口 Format/PCM/Ended 到真实桥、桥停止后拒绝后续事件（`acceptedMediaStops` 与
  实际发送包数为失败事实）。生产 `AttemptScreenPlanFactory` 计划策略、`SessionController`
  编排装配和 L3 行为仍由独立测试或待验覆盖。同一候选的 L3 首帧、音画同步、触控、原车恢复、
  取消清理仍待实车复核，控制面迁移也未经实车验证；L3 前不得据此宣称实车支持。
- PR 审计与授权（2026-12-04）：协调者在本轮任务中明确授权在 #205 旧 YAML `allowed_files`
  之外修改 `SessionController.kt` 与 `AttemptScreenPlanFactory.kt`；这是实际任务授权，不是
  GitHub 批准。原始候选相对 `21b29b6` 的可观察变化：新增投影源契约与共享输出；P1 未发布/恢复窗口
  音频与返回车机不再因 `output==null` 丢失；P2 共享消费保留亚秒 PTS 与引用；控制面要帧、
  触控、硬键、日夜（初始改为 claim 后应用）和 Siri 改经当前 `ProjectionSource`；
  `sendMediaStartIfCurrent` 在旧轮竞态下不发送而非误发旧源。握手、字节序、心跳、媒体时序、
  接收端策略与 #197 Remote USB 尾部未改。L3 例外边界：同一候选的首帧、音画同步、触控、
  原车恢复、取消清理仍无真机/台架证据，保持 Draft，不得宣称 Ready 或实车支持。
- Dev 集成基线（2026-12-08）：`ef12e3b2` 已包含 Waves 0–1、#233 宽屏协商回退、#234 让出屏幕
  TEARDOWN、#235 媒体导航与 #242 HUD。rebase 保留 `newPhysicalLayoutFallback`、`suspendScreen`、
  当前 `ProjectionSource` 控制面与 HUD 回调；并修复 #235 Siri 路径遗留的旧
  `CarLifeSession.sendHardKey` 直连，统一改经 `projectionControls`。不改握手、字节序、心跳和
  媒体时序。完整 Android 门禁、`ArchitectureRulesTest`、`LogContractTest` 与投影审计通过。

#### Phase 4b 首阶段候选边界

- `SessionPhase` 从既有 `disconnectCompletion`、`videoSender`、活跃 `AttemptRegistry`、`sessionStarting`、空端点和
  BT 运行标志投影；`AttemptRegistry`、`RealAttemptScope` 与 client generation 继续是身份/取消真相源。
  `SessionShadow` 只保存单调 round token 与当前轮最近一次不可变对照，不保存会话状态/身份/phase，也不执行
  `SessionAction`。
- 观察接线涉及交接、取消、停止与重连决策；候选没有移动这些副作用。共享 `disconnect()` 仍走原来的清理顺序与
  `DisconnectTail` USB cleanup；有线 USB 协议测试在 standard 与 remote 变体共用，bridge 测试保持 remote 专属。
- 首帧观察从屏幕计划创建时冻结 scope/client/generation 并与当前身份对照；若旧身份的 `onFirstVideoFrame` 到达，shadow
  预测忽略，现有回调路径仍报告 `MARK_MEDIA_READY` 并执行原副作用，所以会保留 mismatch。候选不新增回调过滤；需由独立复审确认此时序是否可达或应另行立项。
- 观察结果经现有日志面输出 `SHADOW: round=N coverage=... event=... branch=... predictedPhase/Actions=... observedPhase/Actions=...`。
  行内只有轮次号、事件类名、phase 与动作枚举，不含接收端地址、SSID、凭据或会话对象。去重使用有界 seen-key 集合，key
  含 round：同一轮 A-B-A 中第二个 A 不再输出，check-and-insert 在同一把锁内完成，并发交错不会重复；进程内最多 128 个
  不同 key（128 行 cap），达到上限后新增 key 不再输出。`coverage` 只反映当前轮：`startConnection` 新启动、teardown 延迟
  启动和 `disconnect()` 都**先** `beginRound()` 再观察，disconnect 的停止事件就是新轮首个对照。旧轮回调仍可带旧 token
  产生 telemetry，但不能覆盖新轮 `coverage`（包括旧端点、旧链路、旧邀请与旧 `AttemptEnded`）。同一 tuple 在新 round 会再次
  输出；移除 telemetry key 中的 round 会让该保证失效。因为行会被去重、cap 或队列丢弃抑制，**“没有新行”不能推断该场景
  未被观测**；需结合 `round` token、`coverage()` 与已知 cap 状态判断。
- 生产回调在事件出生点捕获 `connectionSession.shadowRound()` 并显式传到 observe：`onLateEndpoint`、`onCarPlayEndpoint`、
  `onCtrlInvite`、`onSenderLinkClosed`，暂存端点 `PendingCarPlayEndpoint` 连同 `shadowRound`/`credentialsRefreshed` 一起回放；
  attempt 的 token 在 `onCarPlayEndpoint` 创建时冻结并沿局部 `startPreparedAttempt` 传入 `AttemptEnded`，不在 `Bg.run`
  启动时重读当前轮。异步邀请/重试链（`scheduleInviteRetry`、`scheduleInviteReconnect`/`reconnectEndedSessionOnInvite`、
  `reconnectOnStreamingInvite`、`continueOnInvitedWifi`）都把出生 round 作为参数或出生点字段传递，并在执行前用
  `connectionSession.shadowRound() == birthRound` 终止新轮后的旧任务；`watchForPendingStartSession` 用
  `pending.shadowRound` 做同样检查。observe 与低层构造没有“读当前 token”或 `0L` 的默认值，临时构造必须显式给出 round。
- telemetry 使用独立的**有界单线程 FIFO**（不是 `Bg` cached 池）：submit 顺序即写文件顺序，最多 128 条 pending；队列满或
  worker 拒绝时 `submit` 返回 false 并释放 seen-key 预留，允许后续观察重试。sink 抛异常由 worker 吞掉，不影响媒体/teardown。
  `flush(timeoutMs)` 仅用于测试/诊断；`close(timeoutMs)` 先停止接收、在有界超时内 drain 已接收行再关 worker，生产 teardown
  不等待它。daemon worker 或进程被杀时队列里的行可能丢失，因此“没有新行”不能推断未观测，需结合 round/coverage/cap 判断。
- 观察侧在真实执行分支内取值：启动的 `START_SESSION`/`PRESERVE_RUNNING_SESSION` 由实际分支记录；`START_DEFERRED` 在
  `teardownCoordination.deferStartIfStopping` 返回 true 的入口上观察，已从纯矩阵变为真实入口可达。ctrl 邀请的事件构造
  保留冻结快照，但执行分支重新读取 `pendingNow`，`START_INVITED_WIFI_HANDOFF`（B-9）只在实际 `pendingNow != null` 时启动，
  observed action 也从 `pendingNow` 推导；快照与执行事实不同时输出 `DIVERGED`，不会用同一快照伪造 `MATCHED`。
  stop guard 在 `hasClient`/`clientEnded` 分支之前检查：`disconnecting || cancelled` 时 observed 动作固定为
  `CHECK_EXISTING_STOP_GUARDS`；ended/active client 分支传入真实 `connectCancelled` 与 `isDisconnecting()`，不会提交
  reconnect 或 streaming 动作，也不会仅以 `DIVERGED` 掩盖一次继续启动。ctrl 邀请的 evidence 与出生 round 作为单个
  `@Volatile CtrlInviteSnapshot` 发布，`retryBufferedInvite` 从同一快照同时取两者，避免 evidence/round 分开读取。
- `onCarPlayEndpoint` 保留原 Boolean 执行返回值，但在每个早退现场记录真实结果：handoff `RETAINED` 记录
  `QUEUE_ENDPOINT_FOR_HANDOFF`（QUEUE）；context 缺失、自动重连熔断、交接 `REJECTED`、获取后 ownership 丢失分别记录
  各自 `IGNORE_*`/`REJECT_ENDPOINT`；成功路径在生产入口记录 `ACCEPT_ENDPOINT`。迟到路径此前已调用
  `rememberEndpointWifi`，最终观察以 `refreshCredentials = credentialsRefreshed` 记录
  `{REFRESH_ENDPOINT_CREDENTIALS, ACCEPT_ENDPOINT}`；非迟到路径默认 false，不误报刷新。`onLateEndpoint` 不再二次观察，
  避免同一迟到端点重复记账。早退分支先执行 `cancel`/`rejectPreAcquired`/release，再异步观察。暂存端点把
  `shadowRound`/`credentialsRefreshed` 存进 `PendingCarPlayEndpoint`，wake、0x5703 晚到、ctrl 邀请迟到 0x4301、交接失败
  与手动入网迟到等回放都沿用出生事实；空 SSID 与 `INVITED_WIFI_LABEL` 不产生 refresh。
- 媒体首帧回调中的 telemetry 不在热路径同步写文件：line 的去重/128 cap 仍同步决定，随后投递到上述有界单线程 FIFO；
  `onFirstVideoFrame` 使用 `startPreparedAttempt` 在 attempt 创建时冻结的 `attemptShadowRound`，不读当前
  `connectionSession.shadowRound()`。旧 attempt 在新 `beginRound` 后进入 plan 时，首帧仍带旧 round 且不能覆盖新轮 coverage。
  监听器抛异常被 worker 隔离，不影响首帧、媒体启动或 #197 USB `onMediaStarted`；每条 telemetry 仍走 `appendLog` 的既有写路径。
- `disconnect()` 先冻结 phase/identity/alreadyStopping，**在观察之前** `beginShadowRound()`，再执行 `blockNewHandoffs()`、
  置 `connectCancelled`、`sessionCancelSignal.cancel()`、`terminalDisconnect()` 等关键入口，最后用 FIFO telemetry 观察；
  慢 I/O 或抛异常的监听器不能改变 teardown 顺序。`isDisconnecting()` 在 `continueOnInvitedWifi` 入口和
  `watchForPendingStartSession` 循环中同样检查，teardown 后的旧 watch/pending 不能取得 handoff。推流邀请只在实际
  `streamingAtInvite && reconnectOnInvite` 时保存 `(client, round)`，并在重连入口调用 `retireSession` **之前**、新轮 start、
  disconnect 时清空；`retireSession`/`retireRound` 的通用退役回调也会清空，覆盖正常退役、失败、重连和取消，不长期强引用
  旧 AirPlayClient。
- `AttemptEnded` 使用本轮自己的 `scope`/`attemptClient`，不再读收尾时的 `currentClient`；`attemptClient` 在本轮
  `prepare` 成功时记录，`connectionGeneration` 在**收尾时**从该 client 读取，表示结束事件时点的代次（MediaReady 使用的
  `mediaConnectionGeneration` 才在媒体计划时冻结）。attempt 的 shadow round 在 `onCarPlayEndpoint` 创建时冻结，收尾时
  即使新轮已 `beginRound` 也只带旧 token；重连后的旧轮结束只能归到老轮且不能覆盖新轮 coverage。本轮从未产出 client 时
  `identityComplete=false`，纯转换显式按 scope 硬门归属，不会把缺失身份误判成当前轮的陈旧事件。
- 八类事件（启动、端点、链路关闭、轮次结束、ctrl 邀请、媒体就绪、断开、Activity 重建）的异常分支在
  `SessionTransitionMatrixTest` 中逐条具名命中动作；B-9 `INVITE_START_WIFI_HANDOFF` 与 `START_DEFERRED` 均有覆盖。
  `Phase4bShadowSourceContractTest` 固定检查八个真实构造、每个测试方法及精确分支/动作，删除任一事件类或测试都会失败。
- Activity 重建仍依赖进程级 `SessionController` 单例；白名单内的 `SessionController`/`ConnectionSession` 没有现成的
  Activity 生命周期回调可复用，`ActivityRecreated` 只进入纯矩阵。**未覆盖说明**：若要现场上报，最小改动是在
  `MainActivity.onCreate`（白名单外）调用一个白名单内的 `SessionController.observeActivityRecreated()`；该改动需另开任务
  并补 Activity 重建的 L1/L2 测试，本候选不擅自越界。现场不能仅凭缺少某条 `SHADOW:` 行判断未观测（去重、cap、队列丢失与
  轮次 token 都可能让行不出现）；需结合 round/coverage 与 cap 状态。
  因此当前七类事件有生产观察接线，**不能宣称八类事件均有生产观察**；Activity 重建仍是纯矩阵覆盖面。Draft PR 可以发布，
  但合入 #201 与 #207 权威切换受该范围及 L3 证据阻塞；#207 不能声称八类事件都已由 shadow 验证。
- #199 只明确记录了 DiPlay 0.2.22 合成接收端的冷启动、蓝牙 iAP2 识别/认证、Wi-Fi 入网、AirPlay SETUP/RECORD、
  持续视频、HID 触控、拆会话和重连。该记录没有触发本矩阵的异常分支；本阶段按任务约束未操控真实设备。

##### 行为变更与审计说明

**生产行为不变，仅有 shadow 观测差异。** `disconnect()` 在 `disconnectCompletion` 置位前已经调用
`handoffOwnership.blockNewHandoffs()`，因此 `disconnecting=true` 时 `continueOnInvitedWifi` 的
`handoffOwnership.begin(...)` 必然返回 false，基线也不会真正启动第二轮。ctrl 邀请 stop guard 优先于 pending 是
defense-in-depth：它让 observed action 直接记为 `CHECK_EXISTING_STOP_GUARDS`，并避免无意义地提交 Bg 任务或进入
ScreenOwnership 的延迟重连策略；下游 `reconnectEndedSessionOnInvite`/`reconnectOnStreamingInvite` 的
`isDisconnecting()`/round 检查本就会拒绝新尝试，因此并非已验证的生产行为 delta；`observable_behavior_changes: 0` 仍成立。L3 第 4 条（邀请与断开竞争）仍用于验证该窗口的设备行为，而不是
为已知 delta 背书。其余接收端策略、握手、字节序、心跳、媒体时序与 #197 Remote USB cleanup tail 未改变。

##### 同一候选的 L3 待验路径（设备/台架）

以下七条是复审报告列出的场景，已由纯矩阵与观察接线覆盖，但尚未在本候选取得真机/台架 L3 证据。**缺少这些证据会阻塞
合并与 #207，但不阻塞 Draft PR**；取得证据后按序回填日期、手机/HyperOS/CarWith 版本、接收端与固件。

1. BT 失联前（SETUP 后、Wi-Fi 交接前）断开：只取消本轮 owner 并释放交接，下一次 0x4301/邀请可重新接手。
2. BT 失联后（Wi-Fi 交接已 detached）断开：保留 Wi-Fi 会话，继续本轮 RECORD/推流。
3. 取消入网：用户断开后晚到 0x4301 不得复活会话，日志应出现 `ENDPOINT_CANCELLED` 且无 `START_SESSION`。
4. 邀请与断开竞争：ctrl 邀请与终态 `disconnect()` 交错时只走既有 stop guard，不启动第二轮。
5. 配对失败补投：配对失败后暂存的 0x4301 只补投一次，`ATTEMPT_END_REPLAY_PENDING` 后不得重复消费。
6. 旧首帧：重连后旧 client 的 `onFirstVideoFrame` 到达时，日志出现 `MEDIA_READY_STALE` 分歧（预测 IGNORE、实际 MARK），
   现有副作用顺序不变。
7. 重连：新旧 `scope`/`client`/generation 并存时，旧轮 `AttemptEnded` 只归老轮，不结束当前轮。

#### R4b-2（#207）状态写入权威切换

- 前置 R4b-1 已通过 PR #243 合入，提交 `76b74ff6668c5a873b76086552e7f9e221f9f079`；本任务按实际开始时的
  `origin/dev` `4de41315571bf10fb522cc9db50673e64feec8e3` 实施，任务拆分基线 `f956ee62` 是其祖先。
- `ConnectionSession` 只装配一个 `SessionStateHolder`。holder 在同一把锁内读当前 phase、计算 reducer 决策，并一起发布
  新 phase、revision 和 `lastDecision`；身份仍由 `AttemptRegistry`/`AttemptScope`、client generation、handoff 和源 lease
  提供。`legacySessionPhase()` 只读现有字段，作为 shadow 对照的 observed 值，不能写入或替代 holder 状态。
- `SessionController` 的 `startConnection()`、`disconnect()` 在同步入口返回前提交状态；`cancelConnecting()` 同步调用
  `disconnect()`，所以也在返回前发布 STOPPING。state lock 内不执行资源操作、磁盘写入或外部回调；start/disconnect
  随后的副作用在 commit 返回后运行。回调入口在各自既有决策边界提交，保留原副作用顺序；shadow 在锁外记录与实际动作的差异。
- `ROUND_RESET` 在 `RoundRetirement.retire()` 读取或改变资源槽之前提交，并保留当前 BT 会话；不会把 BT detach 搬进每轮清理。
  `RECEIVER_ENDED` 在视频结束清理动作之前提交，按实时 BT 运行状态决定回到 LISTENING 或 IDLE；终态 `disconnect()` 先提交
  STOPPING，USB/media teardown 和 BT detach 仍由原 `DisconnectTail` 顺序执行，完成回调在清空 completion latch 前提交 IDLE。
- 回归覆盖 phase/action 同次提交、旧首帧、旧 attempt end、同 client 新 generation 的旧 ctrl invite、三类退役边界、Wi-Fi
  取消后端点隔离、无线重启及 dispatch 锁外执行。共享 USB cleanup 仍由原路径运行，Remote bridge/USB 测试在任务门禁中执行。
- 2026-12-11 当前工作候选的本地门禁通过：`spotlessCheck`、standard JVM 2,732/2,732、`lintStandardDebug`、
  `assembleStandardDebug`、filtered remote JVM 114/114。精确命令和独立复审结果记入 #207 Draft PR。
- 本地候选的 L0/L1/L2 门禁结果及精确候选 SHA 在任务 PR 记录。#164 §14.3 的同候选实车/台架场景仍为合入门槛；包括音频冷启动、
  立即重连和 Wi-Fi 入网取消。没有设备证据时只维持 Draft，不能声称 #207 完成或车辆兼容。
- 2026-12-11 执行本任务时用户确认没有可用 receiver/vehicle。虽有 ADB 手机连接，本候选未做现场操作，也没有同候选 L3
  时间线或协议顺序对照；音频冷启动、立即重连、Wi-Fi 入网取消及 #164 §14.3 三个 L3 场景均标记待验。
- 回滚只撤回 R4b-2 权威切换提交，恢复 R4b-1 shadow 与原状态路径；不撤回 R4b-1、USB 清理或独立协议/媒体变更。

### Phase 5：拆 `AirPlayClient`（可选）

`AirPlayClient` 保留为门面，内部拆出：`RtspConnection`（`ensureConnected`/`request`/`readLoop`/`dispatchResponse`/解析）、
`PairingFlow`（`runPairing`/`runAuthSetup`/`retryWithPairing`）、`InfoProbe`、`IapTunnel`（`IapTunnelClient`/`runIapTunnel`/`prepareVirtualIapLinkAfterScreenSetup`）、
`AudioNegotiation`（`runAudioStream`/`audioCandidates`/`probeAndFixVolume`）、`ScreenStreamControl`（`runScreenStream`/`teardownScreenStream`/`record`）。
现有 `AirPlay*Test` 是这一步的主要护栏。是否做，视 Phase 4 之后的维护情况再定。

### Phase 6：`MainActivity`（低优先级）

把连接前置检查链（`ensureBluetoothReady` → `ensureWifiLocationReady` → … → `continueAfterBackgroundStartCheck`）收成
`ui/ConnectPrecheckFlow`，Shizuku 与残留显示状态收成独立控制器，沿用现有 `ui/*Controller` 的写法。

### Phase C0–C4：通用兼容性（C 轨道）

C 轨道不等待整个 Phase 4 完成；诊断采集、协议回放和纯函数几何可以并行，但不得同时改写
`SessionController`/`AirPlayClient` 主流程。每个子任务必须有独立 issue、`allowed_files`/
`forbidden_files`、T0/T2 验证和回滚策略。

| 工作流 | 核心交付 | 状态与门槛 |
| --- | --- | --- |
| C0 | iAP2 zero-retry 回归审计：`window=1`、普通窗口、`0x4E0E` 借槽、ACK 缺失、backlog 推进 | P0；若现有实现已覆盖，记录证据后关闭，不产生生产修改 |
| C1 | SYN 参数真值表、ACK 边界与序号回绕、CSM 分段/重组、`0x1D03` 降级、`0x4E0D/0x4E0E` 幂等 | C1-1 未确认前禁止按字段名直接改发送窗口 |
| C2 | 分通道 Liveness Monitor、KeepAlive、IPv6 link-local 与 IPv4 候选、Happy Eyeballs、Wi-Fi 身份和凭据安全 | 先只观察；180 s 失败不得阻断已确认的 socket 断开 |
| C3 | 能力声明、MFi 长度、隧道失败归因、主屏接管和有界自适应 | 保留现有策略；统一 `receiverKey`；探测次数、重试预算和记忆 TTL 有界 |
| C4 | 显示能力采集、纯函数 `DisplayGeometry`、shadow 差异、HID 三层映射、记忆与回滚 | C4-0/C4-1 可先做；C4-3 以后必须实验开关，禁止未灰度直接默认开启 |

验收边界：

- C 轨道每个 PR 只改变一个可观察行为，并在 PR 中写明基准、差异、回滚方式和未验证范围。
- 没有 T1/T2 证据时只能标为“实验”或“未验证”，不能标记为“已适配”或“通用兼容”。
- 参考 Apple 固件规则时只使用字段 schema、数值分布和测试向量，不把私有 plist/db 或原始资产
  打包进运行时。

## 6. 回归方案

回归分级，不再要求每个 PR 都跑四台接收端的全矩阵：

| 级别 | 何时 | 内容 |
| --- | --- | --- |
| T0 | 每次提交 | 门禁（Spotless、单测、lint、构建）与架构/契约测试 |
| T1 | 每个行为保持 PR | 一台测试台接收端（DiPlay、WinPlay、macplay 轮换）跑 3 个冒烟场景：带声音冷启动、断开后立即重连、Wi-Fi 入网中取消；对比脚本确认时间线与日志序列和基准一致 |
| T2 | 每个 Phase 结束，以及每个行为变更 PR | 四台接收端（DiPlay、WinPlay、macplay、艾瑞泽 8）全矩阵，发一个 `-test.N` 预发布 |

- **全矩阵场景**：冷启动（带声音/不带声音）；用户断开后立即重连；Wi-Fi 入网中取消；配对中断开蓝牙（车机熄火）；
  推流中回原车界面再点回 CarPlay；持续推流 30 分钟。Phase 3、4 额外跑：空端点等晚到 0x4301（有条件的车机）。
- **工作量估算**：原方案 Phase 1–3 约 14 个 PR 各跑全矩阵，约 390 次场景、14 轮实车。分级后约 16 个 PR 的 T1 共 48 次冒烟，
  加 4 次 T2 共 112 次，实车从 14 轮降到 4 轮。数字是估算，用来说明量级。
- **记录**：按附录 A 的模板；新现象按 AGENTS.md 写进 `docs/CARWITH-ENTRY-FINDINGS.md`。

### 对比脚本

```bash
python3 tools/compare_diagnostics.py 基准报告.txt 候选报告.txt
```

两份报告是同一场景在基准构建和候选构建上各导出的支持报告。退出码 0 表示一致，1 表示有差异。

- **时间线**：取两边最近 N 次连接尝试（`--attempts N`，默认 1，从末尾对齐；默认只看 `carplay` 轨道）。比较阶段顺序、里程碑首次出现的顺序、
  结束状态与错误码、告警码、记录项、首包事件、`SCREEN_OUTPUT` 的暂停/恢复顺序、各媒体计数是否前进。耗时与帧数不计入结论，
  首帧和结束耗时作为提示输出。
- **日志**：只取这些尝试的时间窗内的行（首个事件前 3 秒到末个事件后 15 秒，可用 `--margin-before/--margin-after` 调整）。
  日志行只有时分秒，日期靠每次进程启动写的 `DIAGNOSTICS: … timeMs=…` 行推算；该行被截断时退回报告头的导出时间；都没有就比较全部日志并说明。
- **归一化**：去掉时间戳，数字、长十六进制、UUID、地址和脱敏别名换成占位符；`0x4301` 这类四位以内的协议消息号保留。
- **判据**：按标签分组（`AIRPLAY:`、`SESSION:`、`>>>` 等），比较每个标签下「出现过哪些行」和「各行首次出现的先后」。
  重试次数、周期性输出的次数、不同标签之间的交错都不比较。「基准一次、候选多次」只作为提示，`--strict-counts` 时计入结论。
  过滤后没有任何可比较行时判为失败，而不是「一致」。
- **默认忽略的标签**：`ENV`、`HID`、`HID-RAW`、`TIMING`、`DIMMER`、`UI`、`UPDATE`、`DISCLAIMER`、`BTSNOOP`、`DIAGNOSTICS`、`PRIVACY`、
  `UNREDACTED`。用 `--ignore-tag`、`--keep-tag`、`--ignore-line 正则` 调整。
- **噪声基线**：同一构建跑两次也会有差异（线程竞态导致的先后变化）。把第二次基准运行传给 `--noise-baseline`，
  两次基准之间完全相同的差异会被标为噪声、不计入结论；位置相同但内容不同的差异仍计入。没有可比较日志（过滤后为空）
  或尝试次数不足这类输入问题不会被噪声基线降级。建议每台接收端的基线都采两份。
- 也接受 `run-as` 取出的裸 `main_debug.log`：没有时间线，只比较全部日志。
- **测试台之外的车型**（奥迪 MMI、帕萨特/ID7、本田 HFT、凯迪拉克 CT5 等）有专门分支但不在必测集。主要依靠附录 B：
  每条历史事故在对应 PR 里变成 JVM 测试。能联系到车主时随 T2 的 test 版一并验证；联系不到的在 CHANGELOG 里写明未验证。

## 7. 与发布的关系

- 当前稳定发布基线是 `v0.1.8`，最新预发布是 `v0.1.9-test.4`（`f347fe21`），架构分析基线是
  `origin/dev` @ `3a771853`。Phase 0–3c、4a-1a/1b/2a/2b、R4b-1/2、R4c、S1、C2-2/C2-3（默认关闭）、
  C3-1..4 与 C4-0..3（C3-3/C4-3 默认关闭）已合入 `dev`；G2-L3 已通过，C2-2/C2-3 同候选 L3、C4-4~6、
  R4d 清理与 Wave 5 收尾仍待完成。
- R 轨道每个行为保持 PR 至少过 T1；每个 Phase 结束跑 T2 并更新本文和
  `IMPLEMENTATION_PLAN.md`。不能仅凭 JVM/Remote/Python 通过视为完成。
- C 轨道每个行为变更 PR 独立开子 issue，以最新 `dev` 为基准，写明可观察行为、回滚和
  T1/T2 结果；不与 R 轨道混用分支或 PR。
- 重构和 C 轨道工作期间，其他功能/修复照常进 `dev`；抽取 PR 以最新 `dev` 为准重做冲突段落，
  不长期保留大分支。
- 每个 Phase 结束时更新 Issue #164、`IMPLEMENTATION_PLAN.md` 的当前基线和本文进度；
  文档状态不一致时以 Issue #164 为准并立即修正另外两处。

## 8. 风险

| 风险 | 缓解 |
| --- | --- |
| 抽取时漏掉某个注释里记载的时序约束 | 常量与注释整体搬移；PR 描述列出搬走的每条约束及其新落点；附录 B 对应的测试 |
| 日志措辞变化导致 logbot 规则失配 | `LogContractTest`；改措辞必须同 PR 改 rules.py |
| 收尾合一时无意改变某条路径的步骤 | 1c 先写三种原因的步骤集合测试并让它在旧代码的包装上通过，再合并实现；疑似遗漏不在此修 |
| Phase 3 新旧归属判断不一致 | 并行判断 + `SCOPE_MISMATCH` 日志，确认一轮实车后再删旧逻辑 |
| 状态锁内执行了阻塞动作 | `transition` 是纯函数，动作一律在锁外执行；单测断言 `dispatch` 不调用环境接口 |
| 抽取 PR 与并行的功能修复冲突 | PR 保持小（S/M 为主），以最新 `dev` 为准；L 级的 2c、2g、4a 避开发布窗口 |
| 测试台外车型回归无法覆盖 | 附录 B 的测试；见第 6 节；不在 release 说明里声称这些车型已验证 |
| 自适应记忆跨设备污染或被错误放大 | 统一 `receiverKey`、禁止不稳定身份持久化、TTL、按接收端隔离回滚 |
| 几何规则直接默认开启导致黑屏/触控偏移 | C4 先采集和 shadow，实验开关后按接收端灰度和回滚，不保存原始 Apple 资产 |
| C 轨道失败被误写成重构完成 | R/C 分 PR；T1/T2 与实车证据分开记录，未验证只能标“实验” |

## 9. 待确认问题

1. 新包名用 `session/`（已定，保持现有包边界）。
2. `SessionSnapshot` 使用单一 listener/`AtomicReference`，不引入 `LiveData`/`StateFlow` 新依赖（已定）。
3. T1 只跑一台测试台接收端的三个冒烟场景，Phase 结束和 C 轨道行为变更跑 T2（已接受）。
4. 2.5 表里车机拆流路径不停 `AudioSender`、不关 `AirPlayClient`，在行为变更 PR 明确前原样保留。
5. 测试台之外的车型（奥迪、帕萨特、ID7、本田、凯迪拉克）有没有可以联系上做 test 版验证的车主？
6. Phase 5（拆 `AirPlayClient`）是否纳入计划，还是视 Phase 4 后的维护情况再定？

## 附录 A：回归记录模板

T1、T2 以及 Phase 0 的基线，每台接收端填一份，贴进 PR 描述。支持报告保持脱敏，存放在仓库之外（例如本机
`~/mcarplay-regression/<日期>-<接收端>/`），这里只写文件名。真车上观察到的新现象按 AGENTS.md 另记到 `docs/CARWITH-ENTRY-FINDINGS.md`。
T1 只填前三个场景。

```text
日期：YYYY-MM-DD        级别：<基线 | T1 | T2>
构建：<分支> @ <commit>，versionName=<x.y.z>，flavor=standard，debug/release
基准：<基线 commit>（Phase 0 归档的报告）

手机：<型号> / HyperOS <版本> / Android <版本>
CarWith：<版本>    小米 CarLife：<版本>
接收端：<DiPlay | WinPlay | macplay | 艾瑞泽 8 | 其他> / 固件 <版本>
车机侧连接方式：<车机发起 | 手机主动连 | 测试台回连>

场景（结果：通过 / 失败 / 未测；失败时写现象与报告文件名）
| 场景                                   | 结果 | 首帧耗时 | 备注 |
| -------------------------------------- | ---- | -------- | ---- |
| 冷启动连接（带声音）                   |      |          |      |
| 用户断开后立即重连                     |      |          |      |
| Wi-Fi 入网中取消                       |      |          |      |
| 冷启动连接（不带声音）                 |      |          |      |
| 配对中断开蓝牙（车机熄火/关蓝牙）      |      |          |      |
| 推流中回原车界面，再点回 CarPlay       |      |          |      |
| 持续推流 30 分钟                       |      |          |      |
| 空端点等晚到 0x4301（仅 Phase 3/4）    |      |          |      |

观察：画面 <正常/花屏/黑屏/卡顿>；声音 <正常/无声/断续/未开>；触控 <正常/偏移/无响应>
对比（tools/compare_diagnostics.py）：时间线 <一致 | 不一致：…>；日志序列 <一致 | 第一处分歧：…>；错误码 <一致 | 新增：…>
支持报告：<文件名列表>
结论：<可合并 | 阻塞：…>
```

## 附录 B：历史事故对照表

来源是 `SessionController` 与 `ReceiverCompatibility` 注释里带日期的实车记录（行号为基线）。每条在所列 PR 中成为具名测试；
多数车型不在必测集里，这张表是它们的主要回归手段。「落点」一栏：`transition` 指 3.4 的转移函数，`收尾` 指 3.2 的清单。

| # | 出处 | 事件序列 | 期望 | 落点（PR） |
| --- | --- | --- | --- | --- |
| B-1 | 2026-10-11，Activity 重建（:84） | 管线运行中 Activity 销毁重建，再点「连接」 | 沿用现有会话对象，不建第二套；「断开」能停掉原管线 | `transition`：运行中 `UserStart`（4b） |
| B-2 | 2026-10-15，DiPlay（:1273） | 推流中收到冗余 0x5703 | 只刷新凭据缓存，不重绑网络、不重注册 ctrl | `transition` + `CarWifiJoiner`（2c、4b） |
| B-3 | DiPlay，未记日期（:3159） | 推流中接收端重连后重发 0x4301 | 忽略该端点，不重启配对 | `transition`（4b） |
| B-4 | 2026-10-16，DiPlay（:1002、:1195） | 新一轮配对起步时的重置里 detach 了 BT | `ROUND_RESET` 不 detach BT（否则车机判 bring-up failed，连上约 3 秒即断） | 收尾（1c） |
| B-5 | 2026-10-22，奥迪 3315（:580） | 配对未完成时 BT 链路断开，随后车机重连并送来新端点 | 未推流时取消本轮并释放互斥，新端点被接受；`KEEP_NETWORK_SESSION` 时不取消 | `transition` + `AttemptScope`（3、4b） |
| B-6 | 2026-10-22，奥迪 3315（:601） | 手机已在车机热点上，本轮既无 0x5703 也无 0x4301 | 提供已知 SSID，蓝牙会话不拆链 | `ConnectionSession` 提供 `knownCarSsid`（4a） |
| B-7 | 2026-10-18（:4062） | 配对已失败、互斥尚未释放的窗口内晚到 0x4301 | 暂存，本轮收尾时补投一次（未取消时） | `transition`（3、4b） |
| B-8 | 奥迪 MMI 9310（:120、:2725） | 空端点后 0x4301 晚到 2 分 35 秒；或 5 分钟仍未到 | 保活等待并接受晚到端点；超时才经具名请求 detach BT | `transition` + 具名 detach（4a、4b） |
| B-9 | 2026-10-31，大众（:2689） | 空端点等待期间只收到 ctrl 邀请 | 绑定当前 Wi-Fi 后按邀请继续，每次新邀请最多试一次 | `transition`（4b） |
| B-10 | 2026-11-01 21:45，帕萨特（:934） | 会话进行中再次调用「启动连接」（上车自动连接） | 不清零邀请计数与重试次数 | `transition`：运行中 `UserStart`（4b） |
| B-11 | ID7 / 帕萨特，Cinemo 栈（`Policy.reconnectOnStreamingInvite`） | 推流中车机发 ctrl 邀请 | 该策略为真时退役并按邀请重连；其余车机只记日志 | `ScreenOwnership` + `transition`（2f、4b） |
| B-12 | 2026-10-11、2026-10-21（:3412–3418） | 配对失败后考虑「BT 退役重试」 | 仅当策略允许、本轮尝试过配对、未被 403 时触发 | 已有 `PairingFallbackTest`；补具名 detach 的调用条件（4a） |
| B-13 | 2026-10-19（:3857） | 车机拆流结束会话，没有用户操作 | 暗幕与常亮一并收掉，手机屏不在 45 秒后变黑 | 收尾：`RECEIVER_ENDED`（1c） |
| B-14 | 2026-10-23（:3865） | 车机熄火拆流，用户未点「断开」 | shell 兜底保存的系统网络被清理 | 收尾：`RECEIVER_ENDED`（1c） |
| B-15 | 2026-10-19 Honda HFT；2026-10-23 MIB3（:2397、:2412） | 音频起流后 20 秒内被拆；或链路协商完成前被车机看门狗拆 | 前者记该档位不兼容；后者不记 | `AudioChannelStarter`（2d） |
| B-16 | 2026-10-17，奥迪（:3754、:3948） | 屏幕 SETUP 完成 | 先连数据口；先 RECORD 起视频，再协商音频 | `AttemptRunner` 阶段顺序（4a） |
| B-17 | 2026-11-01 22:47、23:22，帕萨特（:3674、:2781） | 回原车主界面后再点 CarPlay 图标 | 按策略让出/拿回主屏；拿回 3 秒后记录车机反应 | `ScreenOwnership`，已有 `ModeArbiterTest`（2f） |
| B-18 | 未记日期（:824） | 旧 CarLife 源的 `onEnded` 晚于新一轮启动 | 不停掉新一轮的发送端 | `StreamPipeline`（2g） |

不进状态机、但搬移时必须连注释原样保留的时序常量：`CTRL_INVITE_WAIT_MS` 9 秒（帕萨特 2026-11-01 23:02，原 4 秒超时）、
`SPECIFIER_JOIN_TIMEOUT_MS` 40 秒（奥迪 3315 2026-10-22，车机 15 秒拆 BT）、`PENDING_START_SESSION_WAIT_MS` 5 分钟（奥迪 MMI 9310）、
`AUDIO_PROFILE_PROBE_MS` 20 秒（2026-10-19，拆链发生在起流后 6.5 秒）、`WIFI_BIND_WAIT_S` 15 秒。

## 修订记录

**2026-12-15 台账对齐（test.4 L2 与后 test.4 加固）**：

- 同步 `origin/dev @ cdbbc225`：补记 test.4 L2 结果（离线 8/8、vehicle suite strict、test:bench 48/0/3、冷启动 live 视频 1,944 帧 0 丢帧与音频/RTSP/配对证据）。
- 记录 test.4 后合入的 #279、#282、#283、#285 及 Gitee Go 流水线 #286/#288/#289；修正 §0 陈旧的 C 轨道状态行，并标注 R4d 清理项与 #287 未决问题。

**2026-12-12 R4c 基线与有线实验源码边界修订**：

- R4c（#209）UI/Remote Bridge `SessionSnapshot` 迁移已随 PR #253 合入 `dev`；本文件基线更新到 `6b37e899`。
- 将 root-only 有线 CarPlay 实验的 UI、USB gadget、usbmux/lockdown 和台架脚本移入共享 `main` 源码；standard 可编译该实验，但入口默认隐藏，必须显式启用设置后才显示。Activity 与连接器在关闭状态下拒绝启动。
- remote bridge、服务器与命令白名单仍只位于 `remote`；标准 APK 不含 bridge 类、权限或组件。该变化没有新增车辆兼容证据或支持声明。

**2026-12-08 第四次修订**（Wave 2-C / Issue #205 rebase）：

- 将 PR #222 的 13 笔提交 rebase 到 `dev@ef12e3b2`，合并 #233 宽屏回退、#234 屏幕让出 TEARDOWN、
  #235 媒体导航与 #242 HUD；HUD 保持 CarWith 特定适配器回调，共享媒体/控制面继续使用
  `ProjectionSource` 契约。
- 修复 dev 侧 #235 Siri 仍直达 `CarLifeSession` 的遗漏，统一经当前 source 控制面；
  帧头 PTS 增加 attempt 级微秒单调分配器；`EndToEndVirtualCarPlayTest` 连续 3 次通过，
  standard 2519 测、remote 114 测与全量 lint/build 通过。

**2026-12-04 第三次修订**（S1 / Issue #205）：

- 增加 Phase S1：`ProjectionSource` / `ProjectionOutput` 轻量契约，模拟源与 CarWith 共用接入，
  保留 IDR 门控、有界队列、音频混音、触控/要帧/日夜与源租约；生产策略、状态权威和协议字节未改。
- 修复生产适配器在 `publishOutput` 前与恢复窗口内的音频/返回车机丢失，共享消费保留亚秒 PTS；
  补 StreamPipeline 真会话重连/取消租约回归，并区分虚拟接收端 E2E、JVM 集成与 L3 未覆盖范围。
- 控制面从旧 CarLifeSession 直连迁移到当前 ProjectionSource（要帧、触控、硬键、日夜与
  HARD_KEY_MEDIA_START），补当前源/旧源隔离测试；整项回滚按完整候选链撤回，模拟源可保留为独立边界。
- 补 StreamPipeline claim/publishOutput 起点的虚拟接收端整链 E2E（首帧、PCM、控制面、重连、
  旧轮隔离、取消清理），修正回滚链与 RoundRetirement 措辞；L3 仍待同一候选实车证据。

**2026-12-02 第二次修订**（基线对齐 `dev` @ `d7fc19d`）：

- 标题从“会话编排层重构方案（草案）”改为“会话编排与通用兼容架构”，状态转为 Active。
- 增加长期产品目标、通用发送端分层、R/C 双轨和当前 Phase/C 状态。
- 将 Phase 3a–3c 标记为完成，将 Phase 4 拆为 4a-1a/1b、4a-2a/2b、4b、4c，并同步 PR #162 状态。
- 增加 3.9 自适应兼容目标，明确 `ReceiverProfile`、`CompatibilityResolver`、
  `CompatibilityMemory`、`ResolvedPolicy` 和策略优先级。
- 增加 C0–C4 工作流、各阶段门槛和“不复制 Apple 私有资产”的边界。
- 修正过期的允许清单、`main`/`v0.1.6` 发布门槛和已解决的待确认问题。

**2026-11-10 第一次修订**（对照 `ab0cb93` 复查后）：

- 更正：一轮流程内有两处合法的 BT detach（3.2），原稿「Attempt 拿不到 detach 接口」不成立，改为两个具名请求。
- 更正：Phase 1 原称「纯搬移」不准确（Wi-Fi 入网段有 58 处会话标志/UI 钩子引用），改为「行为保持的抽取」，并先定义接口。
- 更正：`retireSession` 不得 `resetAll` 的约束指向已删除的代码，改为历史说明。
- 新增：2.5 三条收尾路径现状、2.6 全局单例、3.8 `SessionEnvironment`、附录 B 历史事故对照表。
- 调整：收尾从「两级」改为一份按原因执行的清单并提前到 Phase 1；状态机收窄到跨轮决策，用锁同步执行，不设事件线程；
  原 Phase 3 拆成 4a–4c；`ScreenOwnership` 抽取前先把帕萨特回屏改为 `Policy` 字段。
- 调整：回归分 T0/T1/T2 三级；Phase 0 增加对比脚本；发布门槛由「1.0.0 之后」改为「当前 main 的回归完成后」；
  完成标准由行数改为字段数、嵌套层数、归属机制数与收尾清单数。
