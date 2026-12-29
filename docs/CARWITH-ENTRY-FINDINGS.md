# CarWith 公开入口调查（2026-10-25）

## 2026-12-24：返回车机后画面冻结（#332 / MCA-319，默认关闭实验，未实车验证）

- **问题与证据（Lantonda）：** 小米 14 Pro（HyperOS 4.0，CarWith `4.0.23`，小米 CarLife 版本未单独记录），
  mcarplay `0.1.9`（issue #332 报告）；接收端自报 Lantonda `0.2.83` / AirPlay `480.7`。投屏、视频、
  音频与触控正常，用户点 CarWith「返回车机」（CarLife `0x10021`）后，mcarplay 让出主屏并停止视频、收到接收端
  200 空 `modesChanged` 应答（42B `{}`、`NO_APP_STATES`），但车机仍停在 CarPlay 最后一帧；触控仍能回传，
  第二轮结束 86.7 s 后最后一帧仍在线。两轮均未观察到 `requestUI` 或车机发起的 `changeModes`。
- **CHERY 对照：** 同一行为序列在 `CHERY / Tiggo 320.17.7` 上（`0a88efaa`，`0.1.8-debug`，2026-12-10
  实车日志）为：20:13:52.018 `0x10021` → .038 停止视频 → .103 `modesChanged` 200 OK / 42B `{}` /
  `NO_APP_STATES`，车机随即回到原车桌面；用户 20:13:58.203 再点 CarPlay 图标才触发 `requestUI`，跳过 73 帧、
  释放 IDR、仅重建主屏流，20:14:00.574 新主屏流关键帧发出。该车 11-27 的 main 2 轮与 dev 3 轮同样通过，
  `0.1.8` 与 `0a88efaa` 的 `ModeArbiter`/`ScreenOutputGate` 行为一致。即 CHERY 的退出发生在收到空应答时，
  拆流/重建发生在其后的再次进入（`requestUI`），不是首次退出时；`requestUI` 是重进入口，不是退出确认，
  空应答、暂停或暂时没收到 `requestUI` 都不能单独判定失败。
- **根因判断：** 两台接收端对同一 42B 空应答的处理不同——CHERY 仅凭 `modesChanged` 就离开 CarPlay；
  Lantonda（480.7，与 `MB_E-P-4` 480.7.4 同代）仍保持 CarPlay 画面，需要屏流本身被挂起/拆除。真 iPhone
  （iOS 26.0 MediaExperience）在主屏让出时除 `modesChanged` 外会关闭视频 TCP 并发送
  `TEARDOWN streams=[{type=110, uuid}]`，同时保留控制/事件/音频；再次进入重新 `SETUP type=110`，会话级
  `RECORD` 去重。`MB_E` 手动断开的 `TEARDOWN` 也在 9 ms 后收到接收端 `requestUI`。
- **方案（G2 默认关闭实验）：** 新增用户开关 `compat_return_to_car_screen_teardown`（界面：「实验：返回车机后
  拆主屏流，重进时重建」，默认关）。仅当用户主动「返回车机」（`0x10021`）让出主屏时，挂起并发送主屏流
  `TEARDOWN type=110`，保留 CarWith 链路、控制/事件与音频会话；再次 `requestUI` 或车机合法归还主屏时重新
  `SETUP/RECORD` 主屏流并等待新 IDR 与触控。车机 `changeModes` TAKE/BORROW 借屏（含倒车影像）不触发；
  手动「通用」预设与 `NO_REBUILD` 强制关闭。触发来源由 `ModeArbiter.UserReturnSource` 显式区分：只有
  `StreamPipeline.handleReturnToCar` 的 CarWith `0x10021` 传 `CAR_WITH` 并置位实验标记；
  `SessionController.returnDashboardToCar`（自绘桌面返回）传 `DASHBOARD`，不置位并覆盖清除该标记，沿用
  原有让屏/重进路径，不拆主屏流。未采用并放弃的方向：全局启用奔驰 `rebuildScreenOnResourceReturn`
  （会把身份专用默认路径泄漏给所有接收端）、在空应答/触控/超时后强制 `changeModes` 抢回主屏（会干扰合法借屏
  与车机 UI）、或直接结束整个会话（过宽，会中断仍工作的控制/音频）。开关默认关闭，CHERY 等现有返回→重进
  路径逐字节不变。
- **回归与验证：** `ReturnToCarScreenTeardownProtocolTest` 用真实 TCP 回环验证：主动返回发 `modesChanged`
  且仅一次 `TEARDOWN type=110`；重复按「返回车机」不重复拆；非 200 应答不拆、不结束会话；`requestUI`
  重新 `SETUP type=110` 且不重复 `RECORD`；新发送端收到后续 CarWith 源帧（触控仍走原 CarWith 源）。
  `ModeArbiterTest`/`ScreenOwnershipTest`/`ScreenOwnershipIntegrationTest`/`AttemptMediaStartupTest`/
  `AttemptScreenPlanFactoryTest`/`StreamPipelineScreenTest` 覆盖主动返回、合法归还、倒车借屏保护与启动/恢复
  门控，并验证开关开启时自绘桌面返回（`DASHBOARD` 来源）不拆流、不额外恢复，保持原归属/`onEnded`/重进路径；
  `ScreenOwnershipSourceContractTest` 锁定两处生产入口分别传 `CAR_WITH` 与 `DASHBOARD`。
  `ReceiverCompatibilityTest`/`CompatibilityResolverPhasePolicyTest`/
  `CompatibilityPrefsReturnToCarTeardownTest` 覆盖默认关、未知/奔驰/CHERY/其他品牌与普通负例、Generic 与
  NO_REBUILD 关闭、冻结策略一致。本轮执行
  `./gradlew spotlessCheck :app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebug :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.*' --tests 'com.mcarplay.app.usb.*'`
  通过：standard 3511 项（0 失败、0 跳过）、remote bridge/USB 121 项（0 失败、0 跳过）。同时修复既有
  `AttemptMediaStartupTest` 顺序断言中数据口 accept 线程与隧道 `SETUP type=130` 线程的调度竞态（CI push
  运行 `51554000688` 失败、同一 SHA 的 PR 运行 `51554017892` 通过），改用 `CountDownLatch` 等待数据口
  accept 事件后再记录隧道 SETUP，不改生产协议顺序。以上为 JVM/回环证据，不是实车兼容结论。
- **待实车验证（Lantonda）：** 开启开关后重连；点「返回车机」确认车机离开 CarPlay 回到原车桌面且不冻结；
  确认 CarWith、触控/旋钮与音频正常；再点 CarPlay 图标确认重建后有新画面且触控有效；重复点返回，并测试倒车
  借屏/倒车影像后主屏归还保持既有路径；导出脱敏报告并登记设备、HyperOS、CarWith/CarLife、接收端与固件版本。
  若无效或异常，关闭开关并重连回退。未验证前不得声明 Lantonda 或任何车型已适配。

## 2026-12-20：同一 #312 现象在 Xiaomi 17 Pro Max + CHERY Tiggo 上复现（修复前发布版，自动模式）

- **报告环境（用户自报，报告已脱敏）：** 报告 `8ed60403-0840-4a32-b782-1a93e43417a5`，生成于
  2026-12-20T08:37Z；`Xiaomi 2509FPN0BC`（17 Pro Max）/ Android 17（SDK=37，
  build `CP2A.260605.016`），CarWith `4.0.25-20261125 (104000025)`，CarLife `8.8.5 (274)`；接收端
  mDNS `srcvers=320.17.7 model=Tiggo`（CHERY）。App 为官方 `standard/release`，`app.version=0.1.9
  (1090000)`，`app.apk.sha256=5a13ce56…a42f3` —— 与 `v0.1.9-test.5` 发布 APK 的 SHA-256 完全一致
  （含 #312 修复的分支尚未发布）。导出时 `network.active=WIFI validated=true`、`network.bound=none`。
- **互联网偏好是 `AUTO`（非显式 PHONE）：** `NETWORK: 互联网网络 自动（按 Shizuku 切换）` 之后
  `NETWORK: 互联网优先=自动（Shizuku 就绪→手机流量优先）`，即 AUTO 在 Shizuku 就绪时解析为 PHONE。
- **复现链与修复前代码一一对应：**
  1. `WiFi: 车机信道 149（5745 MHz）暂未扫到唯一接入点，按 SSID 提交持久 MAC 建议` →
     `WiFi: 提交持久 MAC 网络建议 "<NAME-1>"（无需 Shizuku）status=0 ok=true`。此时 `AUTO→PHONE`，
     `localOnly=true`，建议本应不可作为互联网网络。
  2. `WIFI: 交接决策=JOIN_ACCESSORY` → `WiFi: 已按已核验 Network 绑定 302` →
     `WIFI: 已绑定当前连接的同名用户保存网络（不修改或删除系统保存项）`。这是修复前
     `joinCarWifiBySuggestion` 的 `trustedWifiNetwork()` 采纳分支（`git show v0.1.9-test.5:app/src/main/java/com/mcarplay/app/net/CarWifiJoiner.kt`
     第 2059–2076 行）：系统里已保存同名热点时，AUTO/PHONE 仍直接绑定该 trusted 网络。
  3. `[16:08:09.927] NETWORK: default-route transport=WIFI validated=true preference=AUTO
     matches=false` —— 系统默认网络确实切到车机热点（`preference` 记录的是原始偏好 `AUTO`）。
  4. 两轮会话（`c6cea847` 138,483 帧 / 4,721 s；`d7f540d4` 11,111 帧 / 470 s，均 USER_STOP）结束后
     没有出现任何会话末建议清除或 `forget-network`/`connect-network` 清理日志，与修复前代码
     （建议跨会话保留、`connect-network` 仅在身份实验下登记）一致。运行日志窗口从 `16:02:05`
     开始，首轮会话此前已运行约 4,340 s，因此**看不到该保存网络最初由谁写入**（本应用此前的
     `connect-network`、建议被系统转存，或用户手动保存均无法由本报告区分）；日志窗口在
     `16:15:46` 第二轮 teardown 后结束，也未覆盖“忘记热点后重连”的复发段落。
- **与 2026-12-18 报告的关系：** 同一 G0 根因、不同手机（2210132C → 17 Pro Max）、不同 CarWith
  版本（4.0.23 → 4.0.25）、不同偏好记录（显式 PHONE → AUTO 解析为 PHONE），接收端同为 CHERY
  Tiggo 320.17.7。说明 #312 不限于显式 PHONE，也不需要接收端身份谓词。这是该缺陷第一份完整脱敏
  原始报告（2026-12-18 节只有 issue 摘录），但仍是修复前构建，不构成修复验证。
- **证据边界：** 该报告来自修复前发布版，只证明缺陷在第二台手机/更高 CarWith 版本上复现；
  工作树修复仍需在同一手机/车机上复测（#312 的“忘记热点后 3–5 轮 `matches=true`”验收未完成）。

## 2026-12-20：小米 14 在发现车机时丢失 Wi-Fi 绑定

- 用户截图和报告 `8dd62bd8` 来自小米 14（`23127PN0CC`），Android 17，HyperOS 版本未记录，
  mcarplay `0.1.9` standard/release，CarWith `4.0.25-20261125`，小米 CarLife `8.8.5`。
  用户手选奇瑞 / 艾瑞泽 8，蓝牙上报 `CHERY / Tiggo`，mDNS 上报 `320.17.7`，车机固件未知。
- 手动启动，手机流量优先，Shizuku 未就绪。蓝牙完成 iAP2 交互，`0x5703` 给出热点信息。
  应用绑定同名已保存网络后进入发现阶段。同一进程中三次从 `WIFI_JOINED` 到 `WIFI_LOST`
  分别为 2,922、2,279、1,850 ms。首轮随后空地址重试 60 次，第二轮由用户取消。
  截图轮在启动后 5,661 ms 入网，7,511 ms 丢失绑定，导出时已超过 36 s，仍在等待发现。
  断网后约 1.1 s 收到 mDNS 解析回调，导出时系统默认网络为已验证的 Wi-Fi，应用无网络绑定。
  这些信息无法证明原网络恢复或手机切到了哪个热点。没有本轮控制连接成功、画面、音频或触控证据。
- G0 公共缺陷。旧断网回调只关闭已经创建的客户端，发现期间的等待任务仍会继续创建客户端。
  修复在发现阶段终止失去绑定的尝试，保留 `WIFI_LOST`。若同一条蓝牙链路晚到 `0x4301`，先核验
  `0x5703` 入网时的绑定是否仍适用。创建客户端前和重试时也核验绑定，覆盖系统未回调 `onLost` 的情况。
  两种失效路径都会清除旧邀请和发现缓存。仅补全热点名称、重新核验后仍为同一网络时，保留本轮发现。
  现有材料无法区分手机切网、网络句柄更换和热点关闭。没有新增车型例外，也没有更改手机的网络选择或用户保存项。
- 复查了 `RECEIVER-COMPATIBILITY.md` 的蓝牙交接规则、艾瑞泽 8 回归 A8-05、`NetworkBindingTest`、
  `WifiNetworkObservationTest` 与 `EndpointResolverTest`。历史 #64 涉及入网等待，#311 在出画后断网，
  #223 在 RECORD 后复位，均缺少本次的发现阶段空转证据。`AttemptRunnerTest` 覆盖奇瑞、未知身份及宝马的
  邀请等待和解析期间断网，`ConnectionProgressTest` 复现截图时序，`CarWifiJoinerTest` 覆盖晚到端点。
- 实车复测时保留原网络设置，记录从入网到断开的间隔、断开前后手机 WLAN 显示的网络是否改变和车机端提示。
  若断开，检查该轮 `END` 为 `WIFI_LOST`，且没有继续重试空地址。若再次收到端点，检查新一轮是否重新核验绑定。
  修复后的实车重连与音画触控待测。

## 2026-12-18：手机流量优先下系统仍以车机热点为默认网（#312，用户报告；本地修复未实车复测）

- **报告环境（用户自报，报告已脱敏）：** Xiaomi 2210132C / Android 17（SDK=37），CarWith
  `4.0.23-20261016 (104000023)`，CarLife `8.8.5 (274)`，CHERY Tiggo 车机；四轮手机流量优先会话中两轮
  以 `NETWORK: default-route transport=WIFI validated=true preference=PHONE matches=false` 结束。用户称从未
  点过「切换并继续」，也未手动保存车机热点；在系统 WLAN 删除该热点条目后短暂恢复，之后又复发。
- **根因（G0，公共实现缺陷，不涉及接收端身份）：**
  1. PHONE 模式的 local-only 建议路径把系统里已保存的同名车机热点 `trustedWifiNetwork` 直接采纳为本轮
     网络，等于让系统继续用该热点上网；
  2. 本应用提交的持久 MAC `WifiNetworkSuggestion` 跨会话保留，系统凭旧建议自动加入车机热点；
  3. `cmd wifi connect-network` 创建的配置只在 `compat_credential_identity` 实验开启时登记，默认配置下
     深度/legacy 兜底的系统网络会残留；
  4. `preference=PHONE matches=false` 只有静态副标题，没有原因和可操作入口。
- **修复（详见 `RECEIVER-COMPATIBILITY.md` 2026-12-18 与 issue #312）：** 不再采纳同名受信任网络；
  会话开始按冻结模式记录 PHONE 标志，会话末清除本应用提交的全部持久 MAC 建议；`connect-network`
  统一以命令前 `list-networks` 为差集基线按新建 netId 登记会话末清理；首页在 PHONE 且 `matches=false`
  时显示“系统 WLAN 里保存了该热点”并提供「去 WLAN 设置」入口，不自动删除用户保存的网络。
- **证据边界：** 本次只有 JVM 回归与日志/文案契约测试，**没有**在同一手机/车机上复测；#312 的
  “忘记热点后 3–5 轮会话保持 `matches=true`”验收仍待报告用户或台架验证。报告未附原始日志，以上
  行为归因来自报告中的 `NETWORK: default-route` 行与代码审查，不外推为其它 ROM/车机的共同根因。

## 2026-12-17：issue #305 0.1.9-test.5 通话后车机无声与仪表无导航（离线，未实车复测）

- **来源：** `wangxso/mcarplay#305`，`0.1.9-test.5` 官方 standard/release（APK SHA-256 `5a13ce56e2a40bf9ab9298ebcccfc1c51a8a775885fe7ae04471f670941a42f3`），Xiaomi 24031PN0DC / Android 17 / SDK 37，CarWith `4.0.25-20261125`、CarLife `8.9.1 (279)`，接收端 Mercedes-Benz `MB_E-P-4`（固件 `E354.2_4221`，AirPlay `480.7.4`），主会话 `654fbe7f`。
- **导航证据：** 车机 `0x1D01` 已声明导航显示组件 `ids=[1]` 并在 `16:02:02.209` 订阅 `0x5200`；App 于 `16:02:02.210` 只发了一帧 `0x5201`（17B，初始 `NO_ROUTE_SET`），整轮无 `0x5202`/`0x5204`、无 `NAV:`/`HUD:` 日志、无 `0x18043/0x10044/0x18045/0x10030`。核对官方包 `BuildConfig.CARWITH_ROUTE_GUIDANCE=false`（`app/build.gradle.kts` 默认关闭），`session/MediaNavigationBridge.kt` 不注册 CarWith 第三路监听，`CarLifeSession` 不创建 `CarLifeHudSource`。因此不是仪表或 `0x5201` 编解码故障；仪表通路本身通，但缺少数据源/构建开关。
- **音频证据：** 车机在两轮通话（上一轮 `84a9339f` `16:01:04–16:01:12`、主会话 `654fbe7f` `16:03:04–16:03:18`）以 `changeModes` 借用主音频（`resourceID=2, transferType=3, unborrowConstraint=1000`），CarWith 媒体停止并补静音 508/621 帧；归还后 CarWith 音频重新初始化、车机 `feedback.stream[0].sampleTime` 恢复推进，但主音频只在 `16:02:01.708` 建过一次（`type=102 media AAC-LC`，原始 AAC 帧 + spf=1024），通话后无 `TEARDOWN`/重新 `SETUP`，RTP seq/ts/nonce 与编码器沿用旧流；`0x4155` 仅在 `16:02:02.217` 回答一次无通话，无 active/ended 更新。
- **代码断点：** `changeModes` 只在 `ModeArbiter.consumeAudioClaimRetry()` 为真时重试音频，而该标志只在音频 SETUP 被拒、等待车机归还时置位；音频早已建立时 `AudioChannelStarter.retryAudioAfterClaimReturned()` 因发送器仍在运行直接返回，没有“归还主音频后拆旧流重建”路径。真 iPhone 对照记录（本文件 2026-11-02 艾瑞泽 8 条目）显示媒体停止即拆主音频、恢复播放再建。
- **对应修改（仅离线）：**
  - 音频：`ModeArbiter` 跟踪主音频从车机占用/借用归还给手机（`changeModes` 的 UNBORROW 等），`EventCommandRouter` 只在归还且发送端仍运行时后台调度重建；`AudioChannelStarter.rebuildAudioAfterBorrowReturned()` 在控制器锁内摘除旧 sender/bridge、锁外停止旧流，再重新 claim + 候选 SETUP（新 `streamConnectionID`/端口/密钥、新编码器、序号/时间戳/nonce 归零、首包 marker）。按**兼容策略 G2 行为驱动**放在默认关闭的用户开关 `compat_audio_rebuild_after_borrow` 后，关闭时行为不变，不按接收端身份分派。
  - 导航：仍在默认关闭的构建开关 `mcarplay.carWithRouteGuidance` 后；为覆盖“同一转向静止两分钟”的接收端过期风险，仅在 CarWith 结构化来源存在时由 `MediaNavigationBridge` 每 4 秒经 #235 `RouteGuidanceSession.onGuidanceRefresh()` 重发当前快照（0x5201/0x5202，有车道时 0x5204），清空/取消/停止订阅后停止；不新增第二套发布器、不发送空闲心跳。
- **检索与相似问题：** 已查 #296（音频断流/爆音/同步包 ECONNREFUSED，属 AAC 帧/断流修复，未覆盖通话借用后的主音频流重建）、#84（HUD 功能总项）、#227 前置发布器（4 秒重复发送的 WinPlay 台架通过记录，不适用于当前 #235 收敛版）、#230/#281（iAP2 协议修复，与本轮音频流生命周期无共享根因）。没有新增接收端专用例外。
- **证据边界：** 未做 `compat_audio_force_pcm` 对照、未抓真 iPhone 通话报文、未在真车复测重建或 HUD 刷新；本次只有本地 JVM/架构测试（standard 单测 3,317 个、remote 过滤单测 115 个，均 0 失败 / 0 跳过；`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过；另以 `-Pmcarplay.carWithRouteGuidance=true` 构建 standardDebug APK 验证开关打开可编译）。修复是否让挂断后恢复声音、仪表是否显示 CarWith 导航及两分钟静止行为，仍取决于下一次实车复测。

## 2026-12-17：TI-9 接收端兼容证据索引扩编（#208，文档汇总，无新增设备测试）

- **任务与基线：** #208 / TI-9 本轮实施基线为 `origin/dev @ 4c40e1f6dcad42dcae212f2f26eb66be2b566141`
  （`v0.1.9-test.5`，2026-12-17 核对）。直接前置 #200 C3-G 由 #221 / `a3ac726f` 合入，#206 TI-8 由
  #220 / `472843a3` 合入；#208 拆分基线 `dev @ f956ee6` 只用于任务拆分，不是本轮候选构建。
- **本轮范围：** 只修改允许的三份文档：`docs/VEHICLE-COVERAGE.md`、`docs/RECEIVER-COMPATIBILITY.md`、
  `docs/CARWITH-ENTRY-FINDINGS.md`；不改生产代码、测试、Gradle、Python/Node 工具或 `app/lint-baseline.xml`，
  `observable_behavior_changes=0`。没有新增设备、车辆或台架测试，以下都是对已有带日期记录、公开 Issue/PR、
  文档与历史代码注释的索引整理。
- **知识库产出：** `VEHICLE-COVERAGE.md` 的「接收端兼容证据知识库」新增 `KB-2026-12-17`，样本表扩到 30 个
  已知样本，场景证据表扩到 40 条 `EV-*` 行；分开保留「规则命中与 L1/L2 覆盖」和 L3/L4 设备结果，新增
  `C3G-GAP-*` 规则缺口、`NEG-*` 反例、`EXP-*` 过期与 `MISS-*` 缺项台账，并加入 `receiver_evidence_index`
  结构化键、固件/候选 SHA/手机系统/场景查询表、脱敏归档步骤与自检。2026-12-07 的基线段落已更新为
  `KB-2026-12-17`，其后的 `KB-2026-12-10/11/14` 段落与公开链接保留。
- **新增/整理的已知样本（不新增通过结论）：**
  - `RCV-SW-WINPLAY-130`：2026-12-15 的 WinPlay 1.3.0 Windows 台架与 Shizuku/Wi-Fi `AUTO`/`PHONE` 实验；
    仅 L3 软件台架与 L1/L2/文档证据，声音/触控/完整重连未记录，不代表实车。来源见下方 2026-12-15 节与
    issue #298。
  - `RCV-OEM-VW-IDMEB-VW3161`：issue #230 / 2026-12-05 大众 ID MEB 修复后两轮本地构建实车结果
    （报告 `07a60595-…`），20B 首试取得 `0x5703`，画面/声音/触控通过；修复后完整脱敏报告未附，仍标待验。
  - `RCV-OEM-VW-LAVIDA-OLD`：issue #281 / 2026-12-14 用户自报大众朗逸 Linux 车机的 0.1.9 四轮失败；
    身份/固件未线上核验，#283 的 G0 修复未实车复测；`VW3106` 为 issue #55 评论中的同 320.17.7 音频反例。
  - `RCV-OEM-BMW-IDRIVE8-MGU44`：2026-12-08 节与 PR #241 的 2023 款宝马 4 系 iDrive 8.0 `MGU-44` 实车
    SDP 20 槽位调整恢复重启后回连；拆分后的手动预设/单次确认流程未实车复测。
  - `RCV-OEM-BMW-F34-NBTEVO`：issue #79 的 0.1.7 实车 pair-verify 身份不符反例（229 次失败、8 次到达
    PAIRING、车机 37–48 s 拆链），没有画/声/触结果。
  - `RCV-OEM-HONDA-HFT-ALPINE`、`RCV-OEM-CADILLAC-CT5`：只整理仓库既有历史观察（2026-10-19/20/21 代码注释与
    `AUDIO-DUCKING.md` 等），分别记录默认 44.1k 音频通路拆链与 `type=102` AAC-LC 44.1k 真车出声、HID 位图，
    以及 8 s 端点窗口空/手动热点确认路径；两者缺候选 SHA、固件与完整报告，标待验/缺项，不新增品牌规则。
  - `RCV-OEM-PORSCHE-MIB2P-ALPINE`（issue #66 的重连退化 `0x1d01` 反例）与
    `RCV-OEM-MERCEDES-MBD-PP4`（issue #55 / 2026-11-13 开启声音后第二次 RECORD 拆链反例）按原文登记为失败/反例。
  - 补录 `EV-CHERY-M1E-20261204/20261210/20261211`、`EV-MBEP4-20261206`、`EV-ORA03-20261215-RECOVERY`
    （#299 强停后恢复 Wi-Fi 的延迟 TEARDOWN 样本，明确仅验证恢复与首帧、未验声音和触控）；`#300` 移除欧拉 03
    专用直连/提示记入 `EXP-ORA03-A28A29-20261215`，旧 2026-11-17 记录保留为过期来源。
- **一致性修正与边界：** 修正旧知识库中 `C3G-A31/A32` 仍“默认提议 mainBuffered/HEVC”的过时描述：两项线上
  提议均已按本端能力撤回（本端仅 UDP 100/102 实时音频与 H.264），并补对应 L1/L2 测试引用。BMW MGU-44/SDP
  与 VW 20B 首试登记为 `C3G-GAP-*` 待收编缺口；`C3G-P02` 补入 #283；Honda/Cadillac/Porsche/BMW F34 复用
  现有通用能力/行为规则或反例，不推导新身份谓词。旧 `RCV-CHERY-ARRIZO8` 与旧 MB_E C4 别名统一为样本表规范 ID，证据不变。
- **脱敏与回滚：** 不复制原始日志、SSID、MAC、序列号、VIN、凭据或配对密钥；新增数据继续走
  `VEHICLE-COVERAGE.md` 的自愿 Beta 用户审阅脱敏提交步骤，报告原文留在仓库外。回滚为修订/撤回索引行或恢复
  上轮措辞，保留原始公开 Issue/PR/报告链接；规则回滚仍按各字段/能力开关单独执行。
- **验证：** 仅 L0 文档结构、ID/引用、表格列数与本地链接/锚点自检（结果见 PR 与 `VEHICLE-COVERAGE.md` 索引的
  `receiver_evidence_index` 自检节）；无代码行为改动，不运行应用门禁，不构成本轮设备验收。

## 2026-12-15：Shizuku 临时静默 Wi-Fi 实验与三态 `AUTO` 互联网偏好 WinPlay 台架证据（仅软件接收端，未实车）

- **环境与构建：** Xiaomi `2509FPN0BC`（Xiaomi 17 Pro Max），Android 17，HyperOS `OS4.0.8.0.XPBCNXM`；接收端为 Windows 台架 `WinPlay 1.3.0` + Windows 移动热点（本地留档于台架证据目录 `REPORT-20261215.md` 与 `REPORT-20261215-offline.md`，原始日志不入库）。两轮测试分别使用 `com.mcarplay.app.rd` `0.1.9-rd-debug`：
  - 首轮（`b96e03c4`，APK SHA-256 `ec4e40f520b2ffb5595369769788d2b8478171e01c4b09c623845ed5b082ba6d`）：Windows 移动热点带外网，覆盖场景 A/B/C。
  - 次轮（`a93c6a16`，APK SHA-256 `f96c55849090554ba3cf8bcdc72142f3700474b37e3887f306b8224d86fb7547`）：在手机侧通过可逆 `wlan0 OUTPUT` `iptables` 模拟无外网热点（放行热点子网与组播/广播、拒绝其余出站，DNS 探测确认 `ECONNREFUSED`，蜂窝不受影响），覆盖断外网场景 T1/T2/T3。
  - **执行前提备注：** 该 HyperOS 4.0 构建上 shell UID 的 Shizuku `UserService` 启动失败，本次台架测试实际运行在 **root UID（`uid=0`）Shizuku** 下。
- **首轮（有外网热点）结果：**
  - **场景 A（Shizuku 就绪 + `AUTO` + `compat_temporary_wifi_join=true`）：** `CarInputServiceImpl` 在 Android 17 上经 `WifiManager` `@SystemApi` 反射一次创建临时配置 `netId=46`（0 系统弹窗 `NetworkRequestDialogActivity=0`，无 HyperOS 弹窗）；注册保活请求后稳定浸泡 95.3s / 会话 107s（2,890 帧 `1280×720@30fps`）；会话末通过 Shizuku 精确 `forget(netId=46)`，`cmd wifi list-networks` 无残留。因 Windows 热点本身有外网，系统将其验证为 `validated=true` 并切为默认网（符合有外网热点预期）。首次尝试暴露了一个真实缺陷：本应用先前提交的持久 MAC `WifiNetworkSuggestion`（`netId=42`）出现在 `getPrivilegedConfiguredNetworks()` 中，被误判为「用户预存配置」而跳过了临时创建；已在 `a93c6a16` 中通过临时入网前清理本应用同 SSID 建议并区分 `fromWifiNetworkSuggestion`/`fromWifiNetworkSpecifier` 修复。
  - **场景 B（无 Shizuku + `AUTO`）：** 准确解析为系统默认规则，0 弹窗经持久 MAC 建议入网出画；断开后系统配置保留（无 Shizuku 的预期边界）。
  - **场景 C（无 Shizuku + 显式 `PHONE`）：** 准确锁定手机流量优先，会话期间默认网保持蜂窝（17.9s 出画，`NetworkRequestDialogActivity=0`）；关闭定位权限时准确回退应用专属网络并弹出系统确认框。另观察到一个既有建议路径现象：有外网热点上经 `WifiNetworkSuggestion` 断开会话后热点仍保持关联并将默认网切至 Wi-Fi。
- **次轮（断外网模拟热点，commit `a93c6a16`）结果：**
  - **T2（自建 Suggestion 冲突复测，PASS）：** 日志确认 `WiFi: 已清除本应用为目标热点提交的 1 条持久 MAC 网络建议（不触碰其它应用）`，随后成功创建全新 `netId=74`（0 次误命中用户预存分支），推流 15.1s 并于会话末干净 `forget(netId=74)`，未影响其它应用或用户预存配置。
  - **T1（断外网 + root-UID Shizuku + `AUTO` + 临时静默，部分失败/重要发现）：** 创建 `netId=71`、0 弹窗、保活请求注册、95.3s 浸泡（2,458→2,608 帧不掉线）与会话末 `forget(netId=71)` 均通过；**但尽管 `NetworkMonitor` 的 DNS 探测已返回 `ECONNREFUSED`，HyperOS 仍输出 `"<hotspot>" is created by 0, bail out.` 并强行标记 `validation passed`（`validated=true, default=true`）**，导致 root-UID 创建的系统配置在断外网下仍把默认网从蜂窝抢到了 Wi-Fi。
  - **T3（断外网 + 无 Shizuku + `AUTO`→系统默认规则，失败/重要发现）：** 手机经系统建议关联后，系统正确保持 `validated=false` 且蜂窝 `102 CELLULAR` 为默认网，**但 HyperOS 弹出模态框 `com.android.settings/.wifi.WifiAssistantDialog`（`PROMPT_UNVALIDATED`：“当前 WLAN 无法联网 / 使用数据流量上网 / 保持连接 / 切换 WLAN”）**，应用在关联后约 0.2s 触发 12s 建议超时未能进入推流，并遗留 `netId=73`。
- **三轮补充（2026-12-16，非 root `uid=2000` shell-UID Shizuku 专项排查，`REPORT-20261216-uid2000.md`）：**
  - **shell-UID UserService 失败根因：** 以标准非 root `uid=2000`（`u:r:shell:s0`）启动 `shizuku_server` 后复现，Shizuku 服务端 `attachApplication` 授权阶段因 `uid=2000` 缺少 `android.permission.GRANT_RUNTIME_PERMISSIONS` 抛出 `SecurityException`（即便提前将 Shizuku 管理器置前台亦复现），触发其内部状态机只排队不投递 `sendUserService`，最终 5s `CountDownLatch` 超时退出。
  - **`creatorUid=2000` 断外网对照：** 直接以 `uid=2000` 执行 `cmd wifi connect-network … -d -h -r none` 创建 `netId=76`，在 DNS 探测 `ECONNREFUSED` 下 **HyperOS 同样连续 7 次打印 `"is created by 2000, bail out."` 并强行发出 `ConnectivityService [130 WIFI] validation passed (+VALIDATED)`，将默认网切换至断外网 Wi-Fi**（0 弹窗、稳定保活 >110s、`forget-network 76` 零残留）。这证实：**在该 HyperOS 4.0 固件上，不论 `uid=0` 还是 `uid=2000` 创建的特权系统 Wi-Fi 配置都会绕过无网校验并抢占默认路由**；仅靠 Shizuku `connect + allowAutojoin(false)`（不设 `setAcceptUnvalidated`）无法在 HyperOS 4.0 断外网热点上保留蜂窝为默认网。
  - **App `cmd` 兜底路径额外观察：** UserService 不可用时应用按设计回退至 `uid=2000` `cmd wifi connect-network` 成功入网 `netId=77` 并 0 弹窗推流 70.0s，但因系统 `list-networks` 安全字符串格式与 `WifiSavedNetworks.securityMatches` 不匹配（日志：`cmd 兜底新增配置的 security 与本轮目标不一致——不登记自动清理`），导致 `netId=77` 未登记会话末自动清理（待后续单开小修补齐 Android 17 `list-networks` 词法适配）。
- **代码复审与 PR 决策：** 独立 Codex 二轮交叉复审（`4d356624`）返回 `APPROVE`（P0×0 / P1×0 / P2×0）；`645cfbf0` 按上述台架实证将 `InternetNetworkPrefs.DEFAULT` 保持为 `PHONE`（三态选择器与 `AUTO` 选项保留供主动选择，`compat_temporary_wifi_join` 保持默认关闭），standard 单测 3,223/3,223、filtered remote 115/115 通过。
- **证据边界：** 以上均为 WinPlay 1.3.0 软件接收端台架结果，**不代表任何实车兼容**；`4d356624`/`645cfbf0` 尚未重跑台架；其它 ROM（非 HyperOS 或不同 HyperOS 版本）下 `creatorUid=2000` 是否同样触发 `bail out` 仍需真机实测。
- **PR #298 默认值决策（2026-12-16）：** 结合 T3 无 Shizuku 断外网热点触发 HyperOS `WifiAssistantDialog` 与 12s 建议超时，`InternetNetworkPrefs.DEFAULT` 在本 PR 保持 `PHONE`（恢复未设置偏好的零回归行为）；三态 `AUTO` 与 `PHONE`/`CAR` 选项、会话起始解析冻结、`ProjectionInternetStatus` AUTO 提示和 MainActivity 三态选择器均保留，用户仍可显式选择 `AUTO`，待非 root 与实车离线热点证据再决定是否调整默认值。

## 2026-12-15：强停后先启动应用、后恢复车机 Wi-Fi（G0，旧会话清理时序）

- **环境：** 小米 15，HyperOS 4 / Android 17，CarWith 4.0.25、CarLife 小米插件 8.8.5，欧拉 03（ORA ES11，N220346.2）。
  两个本地 standard/release 测试包均基于 `28bdaf5`，关闭 HUD 和欧拉专属直连等待优化；这些本地差异不属于本修复。
- **原行为（0.1.9.76）：** 投屏时上滑强停，重新启动时车机网段不可达。启动检查消费标记后跳过恢复。
  随后入网及首次配对成功，但 SETUP 超时，导出前又记录 21 次 pair-verify 超时；重启车机后可连接。
  这是未补发清理的证据，不代表已经确认车机内部状态，也不是 #287 的入网锁等待。
- **复测（0.1.9.77）：** 投屏时上滑强停，关闭 Wi-Fi，打开应用，重新开启 Wi-Fi 并连接同一车机。
  启动时车机网段不可达；本轮重新绑定、发现端点后，旧会话验签通过，延迟 TEARDOWN 在 57 ms 内收到 200 OK。
  随后新会话完成 SETUP 和 RECORD；发起连接至首帧发出 9.973 s，导出时已发送 196 帧。未单独验证声音和触控。
  另两轮启动时车机仍可达，走原有立即恢复，不计入延迟恢复样本。
- **边界：** 补充 #241 提出并由 #256 合入的启动恢复路径，不涉及
  #234 的屏幕流让出/重建。只在正式端点匹配且有已保存接收端公钥的加密无线会话上尝试，不能据此认定其他车机已实测。

## 2026-12-14：issue #281 纯旧协议接收端在 0x5702 后拆链（0.1.9，修复未实车复测）

- **环境与来源：** Xiaomi 23049RAD8C（Redmi Note 12 Turbo），Android 13 SDK=33（build `TKQ1.221114.001
  test-keys`）；CarWith `4.0.4-20260522 (104000004)`、Xiaomi CarLife `8.6.6 (258)`；应用 `0.1.9
  (1090000)` standard/release，APK SHA-256 `297df819f3c7485c4a945cf02600895e996b1fb89876a460655e70e9fa24b7f8`；
  脱敏支持报告 `4f93d50b-3489-48ec-aed6-8ce6fe00617b`（导出 `2026-12-14T06:01:37Z`）。接收端由用户自报为
  **大众朗逸 Linux 车机**；品牌/型号/固件没有在 iAP2 线上报文或车机日志中独立核验，不能确认是否为长城 B06。
  它的收发清单（发 `0xea02/0xaa06/0x5000/0x5002/0x5003/0x5700/0x5703`、收
  `0x4e09..0x4e0e/0x5001/0x5701/0x5702`）与本仓库已记录的 `VW_PASSAT`（2025 帕萨特，2 项发/4 项收）
  不是同一形状，不能按品牌合并根因。
- **失败事实：** 4 轮均完成蓝牙识别、MFi 与设备状态问候，但车机在 `0x5702` 后不回 `0x5703`。首轮最后
  ACK 水位为 `0x4E0C`（seq 110），提前发送的 `0x4E0E`（seq 111）与随后的 `0x5702`（seq 112）均未确认，
  14 秒后 RFCOMM 被对端关闭。整份日志没有活链路上的 `0x4300`、`0x4301`、端点或视频帧；后续三轮分别
  33.6s / 30.5s / 11.3s 后拆链。
- **对照：** 同一接收端用 CarMode 3.0（同源 CarDeck 代码）可连接。CarMode 在 `0xAA05` 后同样先发
  设备状态问候；两者差异只在 `0x4E0E` 的位置——CarMode 把它放在 `0x4300`/`0x4301` 之后，不在
  `0x5702` 之前。
- **同形态反例（无抢发 `0x4E0E` 的成功证据）：** 2026-10-31 奇瑞艾瑞泽 8（应用 `v0.1.3-test.4`，早于
  PR #145）的清单同为发 `0xaa06/0x5703`、收 `0x4e09/0x4e0b/0x4e0c/0x4e0d/0x4e0e/0x5702`，不声明
  `0x430x`/EA；该轮没有提前 `0x4E0E`，仍完成无线音画触控。见本文件同名条目。
- **对应修改：** 回退 PR #145 对上述 shape 的抢发 `0x4E0E`，恢复它在 `0x4300`/`0x4301` 之后的
  位置；`0xAA05` 后的问候顺序不变。新增含 `0xEA02` 的接收端清单回放、无 `0x5703` 的确切故障
  shape 和 stop-and-wait 回归。归类为 G0 公共实现缺陷，不增加接收端身份条件。
- **证据边界：** 修复构建未实车复测，不能据此声明该接收端、长城 B06 或其他纯旧协议车机已恢复。
  `0x5703` 是否恢复、以及“更早 `0x4300`”的次假设仍需车主 A/B；本报告也没有黑屏/重启当次的端点或视频
  证据，不能把“连接后黑屏重启”归入同一根因。

## 2026-12-13：Pixel 5 / HyperOS 连接 WinPlay 时的 Wi-Fi 权限与切换问题

- **环境与来源：** Pixel 5，HyperOS `OS1.0.7.0.UMSMIXM` / Android 14；CarWith `3.1.5-20240911`、
  Xiaomi CarLife `8.4.9`；应用 `0.1.9 (1090000)` standard/release；接收端 WinPlay（Windows，AirPlay
  `950.7.1`，应用固件未在报告中独立确认）。原始支持报告与设备日志本地留档，不入库。
- **失败事实：** 蓝牙、iAP2、热点凭据和 AirPlay 端点均正常。首次安装在 Android 13+ 只补授
  `NEARBY_WIFI_DEVICES`，`ACCESS_FINE_LOCATION=false`；系统曾短暂关联 WinPlay 热点，但连接器无法从带位置
  信息的网络回调核验 SSID，12 秒后清理网络，界面持续报“未能加入车机热点”。
- **系统切换行为：** 补授精确位置权限后，HyperOS 仍保留已联网的 `WANG_5G`。网络建议已加入 Wi-Fi 配置且
  扫描到 WinPlay 热点，但系统日志多次记录 `Current connected network already sufficient. Skip network
  selection`；没有 Shizuku 时应用不能执行系统级 `connect-network`，需要用户手动切到 WinPlay 热点。
- **修复后的设备步骤：** 在系统 WLAN 选择 WinPlay 热点并粘贴应用复制到剪贴板的密码后，手机取得
  `192.168.137.x` 地址且可 ping 通接收端主机；Windows 端重新发起连接后，iAP2、配对、会话与 AirPlay
  通道完成。用户确认已接通；应用日志记录 AirPlay keepalive、feedback，以及 CarWith `1280×720` 视频帧发送。
  蓝牙 ACL 在 Wi-Fi/AirPlay 接管后释放属于本次 WinPlay 流程的正常现象。
- **对应修改：** Android 13+ 的启动检查同时申请 `NEARBY_WIFI_DEVICES`、精确和粗略位置权限；无 Shizuku 且
  当前连接其他 Wi-Fi 时，不再受网络优先级选项限制，统一提示手动切换，复制热点密码并等待重新绑定。
- **同类报告交叉核对：** 另一份脱敏报告来自 Xiaomi `25102RKBEC` / Android 17、CarWith `4.0.25`、
  CarLife `8.9.1`，接收端 CHERY `cloudrive_tiggo_chery`，同样为 `ACCESS_FINE_LOCATION=false`。应用进程
  重启后的三次重连都在持久 MAC 网络建议上等待 12 秒；而重启前的应用专属网络会话已经发送 272 个视频帧和
  312 个音频包，随后由接收端关闭控制/媒体 socket。前者与本次 SSID 核验根因一致；后者是另一条接收端会话
  终止路径，不并入本次修复。用户补充同一环境 `v0.1.9-test.1` 可连接，`test.2`、`test.3` 不可连接。
- **版本回归：** `v0.1.9-test.1` 的入网路径没有 `WifiNetworkSuggestion`，应用专属网络成功后进入同一
  CHERY 会话；`test.2` 的 `f64dc710` 新增“持久 MAC 网络建议优先”路径，但启动权限检查仍只要求
  `NEARBY_WIFI_DEVICES`。无精确位置权限时建议请求始终无法核验 SSID，并在 12 秒后结束本轮；`test.3`
  继续保留该组合。故回归来自新增建议路径与权限检查未同步，不是接收端或 CarPlay 协议变化。
- **证据边界：** 实机复现使用修复前 `0.1.9`，通过系统手动授权、切换热点和 WinPlay 重连取得通过；本 PR
  的新 APK 尚未在设备上安装，因此这里证明根因和手动恢复路径，不把新构建标记为已实机验收。声音与触控未单独
  确认。

## 2026-12-14：C4-3 几何/HID 同源快照实验证据矩阵（#214，仅 L1/L2，未上车）

- **任务与基线：** #214 [C4-4~6] 几何灰度证据与按端回退验收；首个实施基线 `dev @ 7c1b9600`，2026-12-15 rebase 到 `dev @ 3a771853` 后复核源码与开关名未变。前置 C4-3 #211 / PR #275 合入 `97489a84`，TI-8 #206 / PR #220 合入 `472843a3`；任务拆分基线 `f956ee6` 只用于拆分，不是本轮候选。
- **本轮范围：** 只新增证据/矩阵文档和 `app/src/test/java/com/mcarplay/app/replay/StreamGeometryReleaseRollbackMatrixTest.kt`；`observable_behavior_changes=0`。C4-3 仍默认关闭，未按任何接收端启用，不新增生产代码、默认值或 lint baseline 变更。
- **C4-3 源码边界：** 关闭时 `streamGeometry=null`，画面与 HID 走既有基线；开启时仅在本轮 `/info displays[0]` 合法、没有同 UUID 的 `displayPanels` 冲突、视区在显示帧内且编码画布在 CarWith 预算内时生成同一快照；缺几何/冲突/超预算时视频和 HID 成对回退。开关在策略冻结/重连时生效，手动“通用”强制关闭。
- **精确匹配候选（未启用）：** P1 `CHERY / Tiggo / 320.17.7`、`displays[0]=1280×720/243×91mm` → 算法编码 `1922×720`，与真 iPhone 同布局创建的 `1922×720` 虚拟屏及 `_carEndpoint_convertNonSquarePixelRectToSquarePixelRect` 对照；P2 同画像 `1920×720/292×109mm` → `1920×720`。两者都缺同候选 C4-3 L3，且同画像在不同报告出现两种 `displays[0]`，不能按身份合并。P1 的登记布局 `carWithLayout` 仍覆盖快照输入，实际 `0x18007` 当前是 `1920×720`。
- **不进入候选：** `MB_E-P-4` 的 `displays[0]=1624×1278` 与同 UUID `displayPanels=1728` 冲突，C4-3 返回 `null`，保留手动 MB_E 预设；WinPlay/DiPlay/MacPlay 等软件端显示面可配置或可自缩放，先按 C4-5 条件验证。
- **证据矩阵：** 逐接收端的 C4-3 关/开出画、比例、关键触点、重连、成对回退均标为未测（`—`）；WinPlay 台架 L2/L3、DiPlay L3 台架、奇瑞艾瑞泽 8 历史 L3/L4 只能作为 C4-3 前证据，不能当成本轮对照。缺测项、候选 SHA、历史证据和 L3 清单见 [RECEIVER-COMPATIBILITY.md](RECEIVER-COMPATIBILITY.md) 的 2026-12-14 节与 [VEHICLE-COVERAGE.md](VEHICLE-COVERAGE.md) 的 `KB-2026-12-14`。
- **验证：** 仅 L0 证据/矩阵复核与 L1/L2 JVM 测试；没有实车或台架 C4-3 复测。L3 通过前不得启用、不得声明任何车型/品牌支持。回滚是保持/写回 `compat_stream_geometry_experiment=false` 并重启；没有按端启用决定，也没有 C4-3 记忆需要失效。

## 2026-12-11：W3-A #207 R4b-2 3 场景 L3（77742aa9）

- **候选/构建：** `77742aa9`（dev `4de41315` + R4b-2 权威切换）；standard `com.mcarplay.app` `0.1.9-debug`（versionCode 1090000），APK SHA-256 `78f386c097199be5f11071e8285287100ba8690cf968bde51018066db59ec53b`；Chery Arrizo 8。
- **3 场景：** ①带音频冷启动；②断开后立即重连（`SCOPE_MISMATCH=0`，旧轮 `AttemptEnded` 不结束新轮）；③Wi-Fi 入网途中取消（`ENDPOINT_CANCELLED`，无 `START_SESSION`，晚到 0x4301 不复活）。3/3 通过。
- **证据：** 脱敏 support report ×3（本地留档）；APK SHA、手机/车机版本；#164 §14.3；PR #249。
- **边界：** 这是 #207 的 3 场景 L3，不替代 2026-12-10 的 G2-L3 7/7；R4b-2 权威切换；下一步 W3-B #209。

## 2026-12-10：奇瑞艾瑞泽 8 G2-L3 实车验收（0a88efaa，人工判定通过）

- **候选/构建：** `0a88efaa`；standard `com.mcarplay.app` `0.1.8-debug`（versionCode 1080000），APK SHA-256 `41e70247adc43ecf6973ce53aec719dbab4442c540d869dc6f8337b4ac4d172d`；手机 Xiaomi 17 Pro Max / HyperOS；CarWith `4.0.23-20261016`、Xiaomi CarLife `8.8.5`；接收端 CHERY / Tiggo `320.17.7`，1920×720@30。
- **7 场景：** ①带音频冷启动；②推流中回原车界面再重进；③断开后立即重连；④Wi-Fi 入网途中取消；⑤同 SSID 凭据/热点重连；⑥配对断蓝牙/晚到端点；⑦宽屏/HID。7/7 通过；其中 ①/②/③/⑤/⑦ 为实车，④/⑥ 由 WinPlay `201-r4b-03/05/06/07` + `203`/`204`（6/6 `L2_PASS`）与 App JVM 6 个相关套件 74 tests / 0 failures 覆盖，按台架/回放证据登记，不标为实车。
- **已知项：** 场景⑤修改 Wi-Fi 密码后首次提示重试、第二次连接成功；场景⑦ ViewArea 切换未暴露（按“如适用”记录），宽屏/触控/HID 正常；Strict 的 `H264_IDR_MISSING_PARAMETER_SETS`、1 ms receiver timestamp artifact、feedback/clock 指标、音频毛刺和 WinPlay bench-only 记录为已知，不影响本次人工 L3。
- **证据：** 两份脱敏 support report（20:19 / 20:26）+ 场景⑤导出一份；`main_debug.log` / `connection-diagnostics` 本地留档（原始日志含环境标识，不入库）；日志记录 `CARLIFE: VIDEO_INIT_DONE 1920x720@30`、`AUDIO: CarWith 原生 PCM 接入 #1 7056B nonzero=true`、`SCOPE_MISMATCH=0`。
- **边界：** 人工 L3 判定；④/⑥ 为台架/回放证据；不据此声明更广车型；后续按 `#222 → #243 → #244` 合入并发布 `v0.1.9-test.1`。

## 2026-12-10：已保存的 AirPlay 配对标识不符后重复校验（#245）

- **设备与报告：** 2026-11-28 的脱敏报告来自 Xiaomi `2211133C`（Android 17 / SDK 37，HyperOS 版本未报告），
  CarWith `4.0.23-20261016`、小米 CarLife `8.8.5`，应用 `0.1.6` standard/release。接收端型号与固件未知。
  `ec51a42f` 入网并建立 AirPlay TCP 后连续 23 次 `pair-verify` 返回 `200 OK` / `159B`，手机报告标识不符；
  `03553be0` 又出现 18 次后 iAP2 关闭。两份报告都卡在 `PAIRING:HOMEKIT_PAIRING`，未进入音画与触控验收。
  `e5ff896c` 的热点加入失败发生在 AirPlay 之前。详见 [#245](https://github.com/wangxso/mcarplay/issues/245)。
- **历史与分类：** [#79](https://github.com/wangxso/mcarplay/issues/79) 的 BMW F34 NBT Evo 报告也先出现标识不符再拆
  iAP2，两者命中同一 G0 缺陷：保存的标识不符走普通 I/O 重试，始终使用同一条记录。[#230](https://github.com/wangxso/mcarplay/issues/230)
  的静默发生在 iAP2 MFi 挑战阶段，[#62](https://github.com/wangxso/mcarplay/issues/62) 已走到媒体会话；两者不经过这个分支。
  核对了接收端兼容策略、`AirPlayPairingTest` 的签名及传输负例，以及 `PairingRejectionTest` 的 TLV 拒绝分类。
- **回归与边界：** `SavedPairingRecoveryTest` 接入 L2 AirPlay RTSP 虚拟台架，用未知接收端和 Volkswagen 标记重放
  `verify M1 → setup M1/M3/M5 → verify M1/M3`。受信公钥签署新标识时最多恢复一次，通过 M4 后才替换记录。
  签名不能由旧公钥验证或重新注册失败时保留旧记录，并给本轮时间线写入配对原因。实车报告没有确认长期公钥是否变化。
  若确认车机确实被重置，可在应用前台按提示只清除这台车机的配对，再重新连接。回环同时覆盖确认后换用新公钥以及取消和端点更替。
  台架检查重新配对后同一 TCP 上的加密 `SETUP → /info → RECORD`，以及下一次连接直接复用配对。台架记录省略配对报文体。
  用例随标准版 JVM 门禁运行，也可单独执行
  `./gradlew :app:testStandardDebugUnitTest --tests 'com.mcarplay.app.replay.SavedPairingRecoveryTest'`。
  待实车复测：先成功配对，再在车机删除手机记录，检查能否走完 `PAIR_SETUP` 和 `PAIR_VERIFY`，并核对音画与触控。

## 2026-12-07：CarWith HUD 导航收敛到 #235（仅离线，未实车）

- 将 #227 的 CarLife 模块查询/能力确认/订阅和 `CarLifeHudSource` 适配到 #235 的 `MediaNavigationBridge` 第三路输入，统一经 `RouteGuidanceSession`/`RouteGuidanceCodec` 下发。删除重复的 `RouteGuidancePublisher` 路径；默认构建保持 `mcarplay.carWithRouteGuidance=false`，关闭时不查询、不订阅、不推送。
- 2026-12-04 的 WinPlay HUD Bench 结果来自 #227 前置实现，不是收敛版复测。本轮没有实车或 HUD Bench 复测，不能据此声明任何车机、仪表或 HUD 已支持；操作步骤、边界和历史证据见 [CarWith HUD 台架实验](CARWITH-HUD-EXPERIMENT.md)。

## 2026-12-07：TI-9 接收端兼容证据索引基线（文档汇总，无新增设备测试）

- **任务与基线：** #208 / TI-9 在实施时的 `origin/dev` 为
  `08d3d44d2973449bb5bcac6267f25bd9d30351ad`（2026-12-06，`v0.1.8-7-g08d3d44d`）。任务拆分基线
  `f956ee62c6b6b902d1ffeef9b1ac19a63d662021` 更早，不能作为本轮候选构建。
- **前置核对：** #200 C3-G 由 #221 / `a3ac726f` 合入，#206 TI-8 由 #220 / `472843a3` 合入；本任务
  只汇总已有记录，不修改这些规则或 Beta 流程的行为。
- **产出：** [`VEHICLE-COVERAGE.md`](VEHICLE-COVERAGE.md#接收端兼容证据知识库) 新增
  `KB-2026-12-07` 索引，按 `RCV-*` 样本和 `EV-*` 场景证据登记接收端类别、固件/协议画像、候选
  SHA/tag/flavor、手机与 CarWith/CarLife、画面/声音/触控/重连、L1–L4 层级、状态、来源、C3-G
  规则和复核期限。规则命中、台架/L1/L2 与 L3/L4 设备结果分栏，虚拟接收端和回放不会标成设备通过。
- **证据边界：** 本节没有新增车辆、手机或接收端测试，也没有把历史报告升级为当前构建通过。既有
  报告缺少 commit、固件或逐项确认时，在索引中保留为「待验」或「缺项」；旧构建仍只对其精确候选有效。
- **验证：** 仅文档数据结构、ID/引用和链接审查；独立 Claude 复核按本任务要求执行，完整意见与修复记录
  随 PR 保留。无生产代码、Gradle、Python 或 Node 变更，因此不运行应用门禁。

## 2026-12-06 奔驰 MB_E-P-4（v0.1.8）：回原车桌面未 `TEARDOWN` 屏幕流且 `changeModes` 事件应答缺体——按 iOS 26.0 策略修复（未实车复测）

- **来源：** 车主诊断报告 `mcarplay-log-20261206-143309-4dd117bc-diagnostics.txt`（报告不入库，主推流轮 `12ba8255`、手动断开对比轮 `be1a4f73`）。应用 `0.1.8` standard/release；手机 Xiaomi 24031PN0DC（HyperOS / Android 17），CarWith `4.0.23-20261016` / CarLife `8.8.5`；接收端 `Mercedes-Benz / MB_E-P-4`（固件 `E354.2_4221`、AirPlay `480.7.4`）。视频（`1624x1278@30`）与音频均正常，但按车机主页键返回车机桌面后无法重进 CarPlay。
- **报告日志定位（两处缺口）：**
  1. `14:32:45.188`（`12ba8255`）车机下发 `changeModes`（`resourceID=1, transferType=1 TAKE, priority=500, takeConstraint=500`）收回主屏后，mcarplay 仅停发视频帧并每秒继续在 `dataPort=6030` TCP 上发 `VIDEO: keepAlive opcode=5`，未停止屏幕发送端也未发 `TEARDOWN type=110`，车机此后始终未发 `requestUI`。而在前一轮 `be1a4f73` 中，持续 `requestUI=0` 约 51 秒后，用户手动断开在 `14:25:53.905` 发出 `AIRPLAY: TEARDOWN（屏幕流）[RTSP/1.0 200 OK]`，**仅 9 ms 后**（`14:25:53.914`）车机立即重新发出 `EVENT: type=requestUI`。
  2. `AirPlayClient.connectEventChannel()` 在事件通道收到车机 `POST /command`（含 `changeModes`）时统一只回 `RTSP/1.0 200 OK` + `Content-Length: 0` 空体。
- **iOS 26.0 IPSW 固件核对（`iPhone18,3_26.0_23A341_Restore.ipsw`：`AirPlaySender.framework` `890.79.1.2.0` / `MediaExperience.framework` `270.76.1.1.0`）：**
  - `_carEndpoint_handleEventCreatingReply`：对 `changeModes` 先更新 `FigStarkModeControllerRequestModeChange`，再在事件通道 `200 OK` 中返回 `Content-Type: application/x-apple-binary-plist` 应答体 `{ "status": 0, "params": { "appStates": ..., "resources": ... } }`；对 `requestUI` 等其余命令返回 `Content-Length: 0` 空 `200 OK`。
  - `MediaExperience` `_fsm_requestModeChange` / `FigStarkModeChangeGetActions`：主屏由 Controller 让给 Accessory 时先发送 `POST /command modesChanged`，同时调用 `SuspendScreenStream_PostScreenBecameUnavailable` → `_screenstream_teardownTransportStream` → `_apsession_teardownStreamInternal`，关闭视频 TCP 通道并发送 `TEARDOWN streams=[{type=110, uuid}]`（保留控制通道、事件通道与音频流）；主屏归还时再 `ResumeScreenStream_PostScreenBecameAvailable` 重新 `SETUP type=110` 而不重复会话级 `RECORD`。
- **对应修改：**
  1. `AirPlayClient`：手动 `MERCEDES_MB_E` 预设开启实验时，事件通道收到 `type == "changeModes"` 先同步执行命令回调更新 `modes`，随后在 `RTSP/1.0 200 OK` 中返回 `{ "status": 0, "params": modesParams() }` bplist；`requestUI`、未开启实验的接收端与其他命令维持空体 `200 OK`。
  2. `StreamPipeline` + `ScreenOwnership` + `AttemptMediaStartup` / `AttemptScreenPlanFactory`：手动 `MERCEDES_MB_E` 预设启用该 iOS 实验，且主屏确实发生让出（`screenNeedsRebuild=true`）、`modesChanged` 已应答后，在控制器锁内摘除 `sender` / `output`（避免 `onEnded` 误触发整轮断开）、停止屏幕发送端并调用 `teardownScreenStream()` 发 `TEARDOWN type=110`，保留控制、事件、音频与 CarWith 会话等待车机发 `requestUI` / 归还主屏后重建；重建路径仍调用 `record()`，但 `AirPlayClient` 对同一会话的 RECORD 去重，不会重发会话级 `RECORD`。其它接收端默认保持原行为，`saic.roewe.490.0` 与 `ScreenReturnStrategy.NO_REBUILD` 始终禁用。
- **验证边界：** 仅通过本地 JVM 单元测试与 CI 门禁（`AirPlayEventChannelReplyTest`、`ScreenOwnershipTest`、`StreamPipelineScreenTest` 及全套架构契约测试），**尚未在真实 `MB_E-P-4` 车机上复测**「按主页键回桌面 → 再点 CarPlay 重进」的完整链路。

## 2026-12-15：XT5 无线 CarWith 复测记录

2022 款 XT5，General Motors / myCadillac，srcvers 320.17.3，1280×768。小米手机 2509FPN0BC，Android 17，CarWith 4.0.23-20261016，CarLife 8.8.5。HyperOS 版本和车机固件号未单独核实。原车接 iPhone 时触摸和滑动正常。

### 现象和方法

- 无线接入和断线重连：在收到对应的 Wi-Fi 能力清单与配置后恢复设备状态，减少不必要的会话等待；收到重复探测时仅在断网窗口内释放旧连接。
- 点击无反应、退回主页：车机主动探测和主屏就绪都满足后再回应。手机已持有主屏时保持画面归属，在握手完成后只初始化唯一识别的触摸屏，兼容嵌套 HID 报告。
- 点击响应慢、QQ 音乐断续：从已协商的媒体候选中优先试用 48 kHz PCM，保留回退；控制起播缓冲、分段写入视频大帧，避免短时空播被记成有效音频。
- 仪表提示“索引中操作无法执行”：对声明支持的接收端返回空目录描述，只在收到匹配的订阅时回应索引完成；按订阅更新曲目与真实队列位置，处理相邻切歌，过滤重复或过期请求。不导出手机曲库。
- 语音提示麦克风异常：向 CarWith 声明 VOICE_MIC=1，使用手机拾音偏好。实际来源由 CarWith 设置决定；不等于实现原车麦克风上行。

### 验证与边界

- 车主在 V11 确认触摸、滑动及 QQ 音乐已流畅；V12 仍有索引和语音问题；V13 后反馈“现在没有问题了”。未收到 V13 逐项日志，不能单独归因，也不代表其他车型已通过。
- 本分支基于 Gitee main 的 a9faadf，保留上游大众车型改动、认证和链路重建策略。排除求助包中的原始通信记录、强制推进链路和同一连接内的重复认证实验。交接依据为本轮能力清单与已收到的 Wi-Fi 配置，不依赖旧分支的重启计数。此分支与车主使用的 V13 有差异，合并前仍需独立复测首次连接和断线重连。
- 本分支已通过 standardDebug Kotlin 编译及 279 项定向 JVM 测试，未完成完整 CI 和跨车型验证。请重点复核通用行为与例外边界。
- 停车复测：无线连接后空闲 90 秒，连续点击与滑动，播放 QQ 音乐两分钟，分别按上一首和下一首，检查仪表索引，再分别从屏幕和方向盘启动语音，最后断开并重新连接。

### 兼容性分类

- G0：触摸事件字段解析与音频有效播放判定。G1：按对端能力、请求和字段订阅返回目录及播放状态。
- G2：断网后重复探测、实际活跃队列和相邻索引校验。G3：型号与协议版本限定的主屏、音视频、播放与拾音实验；其他车机即使声明同样的编解码能力，也未必有大帧拥塞或索引阻塞。蓝牙早期还无法取得 srcvers，需额外核对制造商、型号、完整能力清单与本轮交接状态。
- 对照历史 #50、#106 和仓库的媒体字段说明。#50 讨论原车拾音，与本次手机拾音不同；#106 的按键转发无法单独解决未收到切歌报告的情况。字段参考公开的 [媒体目录实现](https://github.com/fw867/hypercar/blob/HEAD/app/src/main/java/io/github/hypercar/iap2/Iap2MediaLibrary.kt) 和 [CarWith 来源说明](https://github.com/fw867/hypercar/blob/HEAD/docs/CARWITH-SOURCE.md)。

## 2026-12-05：大众 ID MEB（VW3161 / Volkswagen）32B MFi 首帧导致 iAP2 停 ACK（#230）

- **来源：** [issue #230](https://github.com/wangxso/mcarplay/issues/230) 的脱敏诊断与车主后续实车日志。手机
  Xiaomi `22021211RC`（Android 14 / SDK 34），CarWith `3.6.0-20250612 (103006000)`、小米 CarLife
  `8.5.4 (246)`；有 Shizuku 的复现轮使用 `0.1.7 (1070000)`。接收端 `Volkswagen / VW3161`，AirPlay 主屏
  `1354x666`。
- **失败事实：** `0x1D01` 正常完成，车机声明可收 `0x5702`、会发 `0x5703`，不声明 `0x4301`。手机发送
  32B `0xAA02` 后车机连链路层 ACK 都停止；同一连接随后改发 20B/16B、`0xAA05`、设备状态和 `0x5702`
  全部无 ACK，最终以“未拿到车机热点凭据”拆链。连续 6 轮都在 32B 首帧后重复，诊断记忆固定显示
  `静默=16/20/32B → 本轮顺序 32/20/16B`。
- **根因分类：**
  - **G0/G2 公共记忆缺陷：** 没有成功档位且全部候选都静默时，`MfiLengthMemory.beginAttempts()` 不推进
    轮换，`orderAttempts()` 每次回到基线首位。首帧毒化整条 iAP2 会话后，同链路后续档位也会被一并误记为
    静默，未知接收端同样会永久锁死。
  - **G3 已登记身份例外：** Volkswagen ID MEB 未命中已有的旧车系 20B 首试名单。通用轮换只能保证下次
    连接换档，仍会浪费一条被 32B 打僵的链路；因此仅对已核验的 `manufacturer=Volkswagen` 或
    `model=VWdddd` 使用 20B 基线。未知接收端和测试台仍从 32B 开始。
- **历史检索：** #80 处理的是成功档在隧道断链后无法降级，并已有硬拒绝路径；#164/#173 描述 MFi Auth 2.0/3.0
  的首试能力差异；#215 要求兼容记忆按稳定实例隔离。三者都不覆盖“无成功、全静默后跨连接轮换首档”这一根因，
  也不存在可直接复用的 VW MFi 例外。现有 `MfiLengthMemoryTest` 与 `Iap2SenderSessionTest` 已覆盖成功档、
  明确拒绝、断链和未知身份隔离，本次补上全静默轮换与 VW 首试。
- **对应修改：** `MfiLengthMemory` 持久化轮换游标；全静默时跳过已当首帧试过的档位，依次轮换
  `20 → 16 → 32`，全部一轮后回到基线首位；拒绝档不参与，任何成功会清空游标。`ReceiverCompatibility`
  新增 `preferLegacyMfi20First`，集中登记 Audi/Delphi MIB、Harman、Porsche、Volkswagen 和 `VWdddd`
  型号；`Iap2SenderSession` 不再维护局部品牌列表。手动“大众”预设显式开启，手动“通用”关闭。
- **修复后实车证据：** 车主在 issue 评论中报告，同一手机与同一 `VW3161` 使用包含两处修复的本地构建，
  在不安装 Shizuku 的情况下连续两轮均在 20B 首试后取得 `0x5703`，完成入网、AirPlay、CarWith 首帧、
  音频与触控；第 2 轮 119 秒内发生 3 次主屏流重建并恢复。报告 ID
  `07a60595-cdf4-4def-a192-7564f02526ee`，但修复后的完整脱敏报告尚未附到 issue，故此条只确认该身份和
  该构建的实车通过，不扩展为所有 Volkswagen/MEB 车型的兼容声明。
- **未纳入本轮：** 车主同时观察到 `1354x666` 车机流与 `1280x720` 源画面反向比例不符时，
  `sourceWiderThanStream` 不会自动转码；本次只记录现象，未改视频策略。

## 2026-12-05：v0.1.8 standard 正式签名候选车主实车验收通过

- **来源：** 所有者在 2026-12-05 的发布会话中先直接确认「实车验收通过了」，随后在 dashboard
  音乐基础音量的 P2 修复完成后明确确认「signed-37 实车通过」。所有者未提供逐项结果、手机型号、
  HyperOS/CarWith/CarLife 版本或车机型号/固件，因此这里只记录总体通过结论。
- **候选与等价性：** 送交所有者的 `mcarplay-signed-33` 构建自已审查提交 `b0c4053`。发布分支合并提交
  `9021fbb` 的 Git tree 与 `b0c4053` 相同；对应的 `mcarplay-signed-34` 与该 APK 的 552 个 ZIP 条目中有
  551 个代码、资源和 asset 条目完全一致，唯一差异是 `META-INF/version-control-info.textproto` 中的
  revision。该证据只说明两个 standard APK 的应用内容一致，不把构建元数据差异伪装成设备行为。
- **最终复验：** `signed-37` 构建自提交 `8ba9931`，SHA-256 为
  `8f1a575c1188afefa69213ed2e87fd95425d33b2bd6fed95441b03028e187cfc`，包名 `com.mcarplay.app`、
  versionName `0.1.8`、versionCode `1080000`，签名证书与 v0.1.7 一致。所有者确认这个精确候选实车通过。
- **验收边界：** 该结论记录正式 standard 签名候选的总体实车通过，不扩展为其它机型或固件已兼容，也不
  单独证明新装、从 v0.1.7 覆盖、设置保留、更新器或每一个音画触控项目都曾被逐项检查。需要这些结论时，
  仍需所有者后续补充具体结果和设备身份。
- **修复与复验：** 后续审查发现 dashboard 的“音乐基础音量”只在地图专用采集可用时生效，并在采集降级后
  丢失衰减。修复改为由 dashboard 配置独立驱动基础音量，新增无地图采集和通用采集降级路径的回归覆盖。
  修复后的 `signed-37` 已由所有者重新实车验收通过。
- **与早期证据区分：** 2026-12-04 的奇瑞艾瑞泽 8 记录来自 `0.1.8-rd-debug`，只覆盖当时重新配对后的
  连接和流传输里程碑；它不能替代本条的 standard 正式签名候选实车验收。

## 2026-12-04：standard 与 remote-debug 双包争抢 iAP2 回连

- **来源：** 小米 17 Pro Max / Android 17，CarWith `4.0.23-20261016`、小米 CarLife `8.8.5`；
  standard `0.1.7` 与 remote-debug `0.1.8-rd-debug` 同时安装并运行。用户确认目标是奇瑞艾瑞泽 8。
- **现象：** standard 已选择 `Cloudrive-020934`，但车机回连被 remote-debug 实例按“非目标设备”关闭。
  remote-debug 的持久目标仍是 `vivo Pad Air`。同一时刻 standard 只看到 ACL 建立和断开，没有收到入站
  iAP2 socket，因此时间线始终没有 `BT_LINK`。Android 蓝牙历史记录到 RFCOMM server 建立后数毫秒即关闭。
- **对照：** 早先单实例运行时的日志同样出现手机主动拨号 `READ_FAILED`，但车机随后回连并由唯一监听接受，
  说明该车型的预期路径本来就是等待车机反向建立 iAP2；缺少 `…caff` 缓存不是本次根因。
- **对应修改（待实车复测）：** 两个 flavor 共用一个仅监听 IPv4 回环地址的互斥端口。正式版优先级更高；
  调试版先占用时，正式版启动会通知调试版停止蓝牙监听并接管。调试版在正式版占用期间不注册 iAP2/CarPlay
  SDP，并停止主动连接，避免继续制造 ACL churn。旧版 remote-debug 不包含该协议，仍需先退出或升级。
- **验证边界：** standard 2,318 项、remote bridge 25 项 JVM 测试及完整 Gradle 门禁通过，覆盖回环互斥、
  抢占与失败关闭路径；未在手机上重装两包做实车验收，不能据此声明艾瑞泽 8 的端到端问题已关闭。

## 2026-12-04：奇瑞艾瑞泽 8 删除并恢复配对后连接成功（Xiaomi 17 Pro Max，0.1.8-rd-debug）

- **环境与来源：** 手机 Xiaomi 17 Pro Max，HyperOS `OS4.0.4.0.XPBCNXM` / Android 17；CarWith
  `4.0.23-20261016 (104000023)`，小米 CarLife `8.8.5 (274)`；应用 `0.1.8-rd-debug (1080000)`。接收端为
  奇瑞艾瑞泽 8，自报 `CHERY / Tiggo`、sourceVersion `320.17.7`，`/info` 显示 `1920x720@30`。这里的
  1920×720@30 只是接收端自报字段，不是对实际画面输出质量的确认。
- **恢复操作：** 车主确认删除并恢复配对后连接成功。该结果复现了此前 HeadUnit-1
  记录中「清配对后恢复」的现场操作，但本轮没有可归因的密钥错误或接收端内部原因，也没有证明无需清配对
  即可稳定恢复。
- **时间线：** 记录为蓝牙 17.8 秒、Wi-Fi 5.8 秒、发现 7.9 秒、首帧 33.6 秒、首音频 34.8 秒。这里只按
  应用记录复述，不把阶段耗时或首帧/首音频时刻换算成车机画面出现或声音可听的确认。
- **Wi-Fi 入网异常：** `WifiNetworkSpecifier` 首窗持续 5 秒无回调；应用重发请求 17 毫秒后，
  `com.android.settings:remote` 的 `WifiProvider` 启动并弹出系统 Wi-Fi 选择框，网络于 22:08:10.475 加入。
  本轮没有出现应用内 specifier 失败后的「重试 / 打开 WLAN 设置」提示框。本任务在既有跨包蓝牙监听租约的
  交接路径上增加了有界重试，以处理旧持有者关闭期间的瞬时 busy；RFCOMM `BtSessionGate` 入站/出站仲裁和
  自动重连熔断未改动。首页引导只读取并展示这些既有状态。
- **证据边界：** 本轮只记录上述 Xiaomi 17 Pro Max、奇瑞艾瑞泽 8 和 `0.1.8-rd-debug` 组合在删除并恢复
  配对后，由车主确认连接成功，并达到应用侧连接/流传输的首帧与首音频里程碑。没有独立确认车机实际解码、
  显示质量、音频是否可听或触控输入，也没有覆盖其它手机、系统、CarWith/CarLife 版本或艾瑞泽 8 车辆。
  不据此声明车型、显示、音频或触控兼容。

## 2026-12-03：奥迪 3810 连接后黑屏，初始主屏归属与 G2 泛化

- **环境与报告：** 脱敏报告 9d31df1c，mcarplay 0.1.7；手机为 Xiaomi（型号已脱敏）、Android 17 / SDK 37；CarWith 4.0.23-20261016 (104000023)、小米 CarLife 8.8.5 (274)。iAP2 身份自报 AUDI 3810 / DELPHI。报告未提供 HyperOS 版本、车机固件和连接步骤；用户反馈连接后黑屏。
- **根因分类：G2 行为驱动。** 最新会话 87d55e45 的 /info 将主屏交给车机，约束 500；首个 CarWith 帧到达后 ScreenOutputGate 暂停发送。约 13.56 s 收到车机 requestUI（用户点 CarPlay 图标），手机以约束 500 接管主屏，约 14.52 s 通过新 IDR 恢复视频发送。会话 8dfaf8e6 也记录了车机持屏时视频暂停、CarWith 源帧和音频包继续增长。发送计数不能证明车机实际解码或显示。
- **跨案例核对：** GS3 报告 36a2e771 记录了同样明确的初始屏幕归属和 500 约束，用户点图标后的 requestUI 恢复视频；因此没有保留 Audi、MIB3 或 GS3 身份门控。ORA #89 也记录车机持屏、requestUI 后恢复，但没有明确记录 500 约束，只作为相近行为证据。#127 是 CarWith 尺寸协商；#62 是视频持续发送但车机不显示并包含多条未定假设；#150 是交还主屏后重建流引发的循环；#51 未提供相同初始模式证据。不能只按“黑屏”合并这些根因。
- **修复策略：** 所有自动识别或未知身份都使用同一行为策略：本轮有尚未消费的手机端手动启动意图、初始 modes 显示主屏不归手机时，复用 ModeArbiter 的用户请求接管路径。仲裁器继续拒绝高于 userInitiated 的 501/1000 约束；只接管主屏，不接管主音频。自动连接、已归手机的主屏不触发；手动「通用」预设是显式关闭入口。规则记录为 behavior.explicit-start-screen-claim，不附加车型或厂商条件。该策略尚无奥迪、GS3 之外接收端的实车证据。
- **几何边界：** /info displays[0] 为 1412x654，CarWith 已声明 DISABLE_RESOLUTION_OPTION=1 并实际返回 1412x654@30。本报告没有发现 #127 类尺寸协商不匹配证据。
- **回归与验证边界：** 协议测试覆盖 Audi、GS3、未知接收端及其他品牌身份，并检查自动启动、手动「通用」、已持有主屏和 501/1000 约束的负向行为。合并 dev @ 19895fb 后的完整 Gradle 门禁通过：标准单测 2227 项 / 280 suites、remote 桥接单测 25 项 / 6 suites，Spotless、lint 和标准 APK 构建均通过。当前代码测试不能证明车机实际解码或显示；若取得主屏后仍黑屏，需另查接收端解码/渲染。该车尚待实车复测，不能声称奥迪兼容已验证。

## 2026-12-01 奇瑞 `CHERY / Tiggo / 320.17.7`：1920×720 面板的 AirPlay 显示协商

- **来源：** 车主报告 `mcarplay-log-20261201-081534-f69a8b48-diagnostics.txt`（不入库）。应用
  `0.1.7` release，APK SHA-256 `b0dd9005…`；手机 Xiaomi `2410DPN6CC` / Android 17（SDK 37），
  HyperOS 版本未在报告中记录；CarWith `4.0.23-20261016 (104000023)`，小米 CarLife `8.8.5 (274)`。
- **车主确认面板为 1920×720。** 报告内五次 `/info` 都返回 `displays[0]=1280x720@30`、`243x91mm`，
  会话 SETUP 的 `enabledFeatures=[]`。`displays[0]` 没有 `viewAreas`、`initialViewArea`、EDID 或像素上限，
  顶层没有 `displayPanels`。08:08:02 第一帧 CarWith SPS 为 `1920x720`，应用转码发送 `1280x720`。
  11 月 28 日的 `1920x720` 直通曾被车主反馈右侧裁切，反映当时的会话表现。12 月报告缺少完整的音画与触控实拍对照。
- **Apple 发送端静态对照。** iOS 固件 `24A446` 的 `AirPlaySender` 在 `0x251afdbd8` 读取 `displays`，
  在 `0x251a9c11c` / `0x251a9c134` 读像素宽高。`viewAreas` 描述视频画布内的 UI 布局区域，
  `requestViewArea` / `updateViewArea` 使用车机公布的 `viewAreaIndex`。普通 AirPlay 的 `/info`
  支持 `qualifier=["displayCapabilities"]`，同版 `AirPlaySupport` 在 `0x226ec0758` 返回 `protectionBits`。
  [iOS 24A446 提取物](https://github.com/iamr0s/carvex-ios-firmware/tree/b7867867c140a4c7eec4cea827cbbfefa8641568/extracted/24A446/binaries)
  [Apple 动态显示尺寸说明](https://developer.apple.com/videos/play/wwdc2019/252/)
- **本次 iAP2 时序。** 08:08:01.516 主屏流 SETUP 成功，08:08:02.388 发出 VideoConfig，08:08:10.326
  AirPlay 事件通道上的 iAP2 才进入 NORMAL。蓝牙声明认证和热点消息，网络 iAP2 声明的业务消息为通话、
  媒体、定位和导航等，报告里没有显示尺寸更新。另有一台同样自报 `CHERY / Tiggo / 320.17.7` 的艾瑞泽 8，
  11 月 26 日的实测报告通过 `/info` 返回 `1920x720@30`、`292x109mm`。该版本号是 AirPlay 接收端版本，
  完整固件和面板仍按设备核对。
- **真 iPhone 对照（11 月 28 日 UTC，用户提供脱敏日志包 `carplay_logs_sanitized`）。** 完整导出 114,350 条，
  显示子集 20,104 条。以第一轮为例，08:56:14.400 `APEndpointStreamScreen` 记录 `1280x720` 像素与上限、
  `243x91mm`、`EDID: none`、`preferredUIScale: 3`。08:56:14.415 `APEndpointCarPlay` 记录
  `CarPlay ViewAreas: Disabled`。08:56:14.527 `com.apple.CarPlayApp` 记录名为 `Wireless` 的虚拟屏
  `640.667x240@3x 30Hz`，`pixelSize = {1922, 720}`。08:56:20.031 `com.apple.coremedia` 为 CarPlay 初始化
  `1280x720` 编码器，`fvdp_applyUsageMode` 此前记录目标码率 8 Mbps。`720 × 243 / 91 ≈ 1922.6` 与该布局一致。
  静态对照见 `AirPlaySender` 的 `_carEndpoint_convertNonSquarePixelRectToSquarePixelRect`（`0x251af04ac`）。
- **重连复核。** 七轮主屏均记录相同的 `1280x720 / 243x91mm` 显示描述、`1922x720` 虚拟屏以及
  `CarPlay ViewAreas: Disabled`。六轮共 15 条编码器初始化均为 `1280x720`。09:51:08 那轮主屏留在车机，
  到断开仅有屏幕流建好并挂起的记录。
- **车机对照（用户提供 `carplay_HU_logs.zip`，11 月 28 日 UTC+8）。** 车机 `G6SH-r8a7795 / Android 9`，
  应用 `com.desaysv.vehicle.carplayapp`。按 AirPlay 会话开始时间匹配 iPhone 前四轮。前两轮（16:56:14、17:00:27）
  为有线 `T=Enet`，后两轮（17:16:44、17:19:22）为无线 `T=WiFi`。`Wireless` 是 iPhone 记录的虚拟屏名称。
  两路的 `_GetScreenResolution` 和 `videoDecoderOpen datawidth/dataheight` 都是 `1920x720`。
  有线 16:56:20.054 打开本地解码器，16:56:20.181 收到 `ScreenStreamSetWidthHeight width:1280 height:720`
  和 `ScreenStreamSetAVCC`，16:56:20.191 记录视频帧到达（有线日志 1096、1123–1127 行）。无线 17:16:45.408
  打开本地解码器，17:16:45.626 收到同样的流尺寸与 AVC 配置，17:16:45.635 记录视频帧到达
  （无线日志 873、925–928 行）。有线 7 条、无线 5 条流尺寸记录均为 `1280x720`，包括重新拿回主屏后的配置。
- **手机端候选（离线）。** 自动和奇瑞预设仅在实时 `/info` 匹配 `CHERY / Tiggo / 320.17.7`、单屏
  `1280x720`、`243x91mm` 时，为 `0x18007` 请求车主确认的 `1920x720` CarWith 源画布并声明
  `DISABLE_RESOLUTION_OPTION=1`。12 月报告原先请求 `1280x720`，`VIDEO_INIT_DONE` 确认同尺寸，
  实际 SPS 有 `1920x720` 和 `1280x480` 两种。AirPlay 目标在 100% 缩放时为 `1280x720`，
  源 SPS 与目标尺寸不符时走已有转码。触控源坐标取 HID 逻辑范围，按 CarWith 实际尺寸映射。
- **实车取证。** 用候选 APK 核对新请求、实际 CarWith SPS、AirPlay VideoConfig、画面比例、清晰度与触控。
  车机已确认收到 `1280x720` AVC 配置并收帧。两侧日志仍缺完整的首个 VideoConfig/SPS、源与目标矩形
  及 HID 逻辑范围。有线车机仅记 `VirtualTouchScreenInit desclen = 62`。iOS `24A446` 静态实现可在
  VideoConfig 头 `0x20`–`0x3f` 写矩形，实车合成和点击位置以复测为准。

## 2026-12-01 奔驰 MB_E-P-4：视频稳定、会话中开声 0 PCM、回主屏后无 `requestUI`

- **来源：** 车主报告 `mcarplay-log-20261201-063621-686c6d96-diagnostics.txt`（报告不入库）。应用
  `0.1.7 (1070000)` standard/release，APK SHA-256 `b0dd9005…`；手机 Xiaomi 24031PN0DC / Android 17 /
  SDK 37，CarWith `4.0.23-20261016 (104000023)`、CarLife `8.8.5 (274)`；接收端
  `Mercedes-Benz / MB_E-P-4`、AirPlay `480.7.4`，手动选择奔驰 MB_E 预设。
- **视频链路正常：** `VIDEO_INIT_DONE 1624x1278@30`，约 113 秒会话发送 2181 帧、19 个 IDR，队满丢帧 0、
  输出健康看门狗无停滞。06:35:48 车机以 `changeModes` 收回主屏后门控按预期暂停视频，最终由用户手动
  `USER_STOP`，不是连接或解码掉线。
- **声音止于 CarWith 上游：** 06:34:40 会话中动态开启声音，AirPlay 音频以
  `type=102 media AAC-LC 48 kHz` SETUP 返回 200，同步包与外部 PCM 发送端均已启动；但整轮没有
  `CARWITH_AUDIO_FORMAT`，`nativeAudioChunks=0`、`audioPacketsSent=0`。也就是说 CarWith 的 9240
  没有送来任何 PCM，问题不在 AirPlay 编码、RTP 发包或车机音量。车机音量查询返回 501、随后下发音量
  `-25.0 dB` 得到 456，也不能解释 0 个源帧。
- **确认的本地缺口：** 连接时选择仅视频，因此上车自动播放按原逻辑打印
  `本次连接未开启车机侧声音，不主动起播` 后永久跳过；06:34:40 再开声音时只建立 AirPlay 音频流，
  没有补做 CarWith 媒体开始键。现已让动态音频启动返回“是否真正起播”，成功时对当前正式 CarWith 会话
  补做同一套自动起播（仍遵守「上车自动播放音乐」开关）。定向 `AudioChannelStarterTest` 与源码契约测试
  通过；完整离线验证另有 standard JVM 2038 项、remote bridge 25 项（均 0 失败/跳过）、
  `spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug`。仍需实车确认按媒体开始键后
  CarWith 是否产生 PCM。
- **返回车机不是丢事件：** 06:35:48 车机发 `changeModes` 收回主屏，应用在 06:35:48.570 记录
  `screenSuspended=true` 并暂停视频；直到 06:36:15.205 手动断开的约 27 秒内，事件统计始终没有新的
  `requestUI`（首轮唯一一次在 06:34:30）。因此本报告不能证明“车机图标已点击但应用未处理”，也不能
  证明主屏流重建失败；要验证重进，必须在车机主页点 CarPlay 图标后立即导出报告，确认是否出现
  `requestUI`。若仍未出现，问题在车机侧未发出回屏事件，而不是 `ScreenOwnership` 的重建路径。
- **证据边界：** 本报告证明的是“AirPlay 音频流已建立但 CarWith 源无 PCM”和“车机未发 `requestUI`”，
  不证明动态自动起播修复已在车上解决声音，也不证明奔驰 MB_E 的重进问题已修复。

## 2026-11-27：自绘 UI 地图退出后的 Dock 恢复（#142）

- 设备：小米 15（Android 17 / HyperOS 4.0.4.0），欧拉 03 原车无线 CarPlay；同本文实车记录中的 CarWith 4.0.23、CarLife 8.8.5，本轮使用自绘 UI。测试包为 `0.1.7.27`，不包含 #143 的网络试验。
- 停车复测：先结束手机上的 Waze，再连接 CarPlay；当地图窗口退出时，点左侧 Dock 的 Waze 可恢复，不必从应用列表重选。USB 日志确认 Waze 进程退出后重新启动，新任务在地图虚拟屏可见；车主复测未发现问题。
- 本轮只验证地图显示和 Dock 触控恢复，未专项回归导航音频，也未确认 Waze 初次退出的原因。

## 2026-11-22 至 23：自绘车机 UI（此前分支的实车记录）

- 小米 15，HyperOS 4.0.4.0 / Android 17、CarWith 4.0.23-20261016、小米 CarLife 8.8.5；接收端为欧拉 03（GWM ORA ES11，固件 N220346.2）。启动 Shizuku，选择自绘车机 UI，通过蓝牙及车机热点连接。
- 此前版本观察到地图和音乐分屏、触控和 Google Maps 搜索；高德、Google Maps 和 Waze 均有导航播报，其中 Waze 需要在应用内调整声音输出。后续分支确认「返回车机」可用，并通过 1920×1080 分屏修复的测试。
- 上述是原分支的验证，不代表将自绘 UI 移植到 `dev` 并补充资源收尾与音频回退后的版本已完成实车回归。
## 2026-12-01：CarPlay 日夜模式 → CarWith 主题联动（#139，静态取证，未实车验证）

- **目标与边界：** 接收端明确给出日/夜状态时，把它经 CarLife 主题通道转给 CarWith；不使用手机系统
  `UI_MODE_NIGHT` 冒充车机信号，不在没有可靠信号时切换，也不以命令写出代替 CarWith 画面已切换。
- **CarLife 协议证据：** 小米 CarLife `8.6.8`（versionCode 260，APK SHA-256
  `ab7b001a7b3eba95819da6808b29e2038629b30f2bbe3a363256e34ff7cbd4ee`）的
  `CarlifeConnectHsgHandler` 在 `MSG_CMD_CHANGE_MD_THEME=98424 (0x18078)` 中解析
  `CarlifeThemeChange.themeModes`（protobuf 字段 1），调用
  `SkinDisplayModeManager.changeDisplayMode()`（0=日间、1=夜间、2=自动），随后广播
  `carlife_change_theme`，extra 键为 `mode`。同包的 `MSG_CMD_REQUEST_MD_THEME_STATE=98425`
  只用于查询手机当前状态，反向应答类型为 `0x10080`。
- **CarWith 接收证据：** CarWith `4.0.23-20261016`（104000023，APK SHA-256
  `23bc945cdca484e8a5e52325ccfa33b91dcd09b540000ee994fc9799b4d1b54d`）的
  `com.xiaomi.ucar.carlife.k` 接收 `carlife_change_theme`，0/1 映射为日/夜并写入
  `DayNightHelper`。静态扫描 2.0.0、3.3.2、3.4.0、3.4.1 均无该广播字符串；CarWith
  `3.5.0-20250407`（103005000，APK SHA-256
  `bb543dc860719dc3b8cd5ba6f9448e7cafe09f706a749aa289648ca12c425100`）起存在，因此
  mcarplay 对明确低于 3.5.0 的版本只记诊断并保持原状，未知版本才尝试发送。
- **用户设置优先级：** CarWith 的 `day_night_mode` 若不是「跟随车机」（0），现有广播处理会
  直接忽略 CarLife 主题信号。mcarplay 保留这一优先级，不修改 CarWith 私有偏好，也不在
  日志里把「命令已发送」写成「主题已切换」。
- **接收端信号：** AirPlay `/info nightMode` 作为连接初始值；会话中接收端 `/command`
  `setNightMode` 的 `nightMode` Boolean/0/1 作为增量信号。后者与公开 CarPlay/AirPlay
  协议资料及 HyperCar 对 BMW 接收端的观察一致；mcarplay 不把 `setNightMode` 再回发给
  接收端，也不据此修改手机系统主题。
- **实现：** 接收端模式先存入本轮会话；CarWith 的 CarLife 会话在 `VIDEO_RUNNING` 前只
  暂存，视频就绪后发送一次 `0x18078`。同一 CarLife 会话内相同模式去重；发送失败只记
  “外观保持原状”，日志明确标注“未等画面回执”；重连创建新 CarLife 会话时会用最近一次
  接收端模式补发。尚未实现手机系统深色模式回退或手动覆盖。
- **验证边界：** standard JVM 单测 2,073 项、remote bridge 单测 25 项均 0 失败 / 0 跳过；
  `spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过。**没有连接真实车机执行
  日间 → 夜间 → 日间**，因此 issue #139 的验收项（实时切换不断流、重连一致、实车诊断）
  仍未完成，不能据此声明任何车机或 CarWith 组合已支持。

## 2026-11-28：欧拉 03 手机流量优先断开重连（#143）

- 环境：小米 15 / Android 17 / HyperOS `OS4.0.4.0.XOCCNXM`，CarWith `4.0.23-20261016`、
  小米 CarLife `8.8.5`，Shizuku 就绪。接收端为此前实车记录中的欧拉 03 原车无线 CarPlay。
  使用基于 `dev` @ `f4af92b` 的本地测试包 `0.1.7.29`（CarWith，不含 #142）。
- 手机流量优先：首次连接出画；断开后系统仍保留车机热点。保留该条目直接从手机重连，成功出画，
  无须忘记热点。两次首帧路由摘要都是 `transport=CELLULAR validated=true preference=PHONE matches=true`。
- 推流中临时关闭移动数据：系统无默认网络，手机首页提示外网未验证，CarWith 视频帧仍连续发送。
  恢复数据后 Android 默认网络重新为已验证的蜂窝网络。未专项验证离线地图数据或导航播报。
- 车机网络优先：出画正常。该车机热点无可用外网，系统实际选了蜂窝；首页正确提示「仍用手机流量」，
  摘要为 `transport=CELLULAR validated=true preference=CAR matches=false`。
- 断开车机网络模式后，确认系统仍连着车机热点；恢复手机流量优先并连接。首窗 5 秒无回调，
  重发应用专属网络请求后正常出画，默认外网仍是已验证的蜂窝。这台设备未触发最终超时，
  因而失败后的 WLAN 引导只在单元测试验证。未做全面音频与车机触控回归。

## 2026-11-28：上汽荣威（`SAIC / ROEWE / 490.0`）白屏排查与开局转码实车验证

- **测试环境：** 手机 Xiaomi `2602BRT18C`（Android `17` / SDK `37` / `CP2A.260605.016`）；CarWith `4.0.23-20261016 (104000023)`，小米 CarLife `8.8.5 (274)`；车机 iAP2 自报 `ROEWE / SAIC`，`/info` 自报 `ROEWE / Saicmotor Passenger Vehicle Co. Ltd.`，AirPlay `srcvers=490.0`、`features=0x6104040280`，`displays[0]=2560x1200@30`、`displayPanels[0].initialVideoStreams[0]=2560x1440`。
- **三轮单变量实车对照（同车同手机）：**
  1. **基线（`0.1.7` release，报告 `cea82f66`，APK SHA-256 `4f545e5b…`）：** `DISABLE_RESOLUTION_OPTION=1` 已生效，CarWith 返回 `2560x1200@30`，主会话 `32ddd53f` 持续 44 s，发送 `2063` 帧（`screenSuspended=false`），但透传流实际为 `High Profile (100) + CABAC + 8x8 + level=51` 且实测帧率 `51–57 fps`（超车机 `maxFPS=30`）。车机有声、全白屏、点白屏无反应（`hidSendReport=0`、`车机要帧=0`）。手动切「通用」回退分辨率仍白屏。
  2. **实验 1（去掉 `SETUP` 未实现的 `hevc` 提议，`0.1.7-debug`，报告 `784e7318`，APK SHA-256 `20be60e0…`）：** `SETUP` 返回 `features` 不再含 `hevc`，`/info` 不再返回 `hevcInfo`。持续发送 `1563` 帧（实测 `fps=53`）与 `1366` 音频包；实拍确认车机有声、顶部系统栏与底部空调栏之间 `2560x1200` 区域仍为纯白屏、点击无 `hidSendReport`，排除 `hevc` 提议与 `displayPanels` 几何差为白屏主因。
  3. **实验 2（登记 `saic.roewe.490.0.transcode-from-start` 开局转码 + `EncoderFormatPolicy.avcLevelFor` 按宏块选 `AVCLevel5`，`0.1.7-debug`，报告 `218fc02e`，APK SHA-256 `d5015bb4…`）：** 手机端 `c2.mtk.avc.encoder` 在首帧即启动转码，输出 `profile=66 (Baseline) level=50 cabac=0 8x8=无 2560x1200@30`（实测 `fps=31–36`）。两轮会话（`7808b7f3` 69 s / `43cbe9db` 188 s，累计发送 `4014` 帧与 `8490` 音频包）**车机正常出画（全屏 2560×1200）、有声音、触控（点击与滑动 `hidSendReport`）正常**。
- **遗留问题与对应修改（#150，未实车复测）：** 在 `43cbe9db` 会话 121 s 处（`15:42:43.081`）点 CarWith 内「返回车机」（`0x10021`）交还主屏后，荣威未退出 CarPlay 页面导致画面停在最后一帧；随后点 CarPlay 图标触发 `requestUI` 重建主屏流时，每次发送 `TEARDOWN（屏幕流）` 后 16–96 ms 内车机都会反手下发 `changeModes(主屏=车机, 约束 500)`（连续 8 次），使新流刚建好就被门控再次暂停（`screenSuspended=true`）。已对 `saic.roewe.490.0` 登记 `saic.roewe.490.0.no-screen-rebuild`（`ScreenReturnStrategy.NO_REBUILD`），`requestUI` 不再 `TEARDOWN` 重建主屏流，并在 `VideoSender` 转码路径补齐 `reprimeOnNextKeyFrame()` 重发 `VideoConfig` 与暂停跳帧时的断流通知；仍待实车复测确认。
- **验证边界：** 仅覆盖上述单台荣威 `490.0` 车机与 Xiaomi `2602BRT18C` 组合；长时稳定性与 #150 的 `NO_REBUILD` 修复尚未实车复测，不代表荣威全系车型兼容。
## 2026-11-28 奇瑞 `CHERY / Tiggo / 320.17.7`：1280×720 触摸偏移、CarWith 1920×720 显示不全（车主报告，离线修复待复测）

- **来源：** 车主提供 `mcarplay-log-20261128-133727-1615e83a-diagnostics.txt` 与
  `mcarplay-log-20261128-133959-04a8b2bb-diagnostics.txt`（均不入库）。应用 `0.1.7-debug (1070000)`，
  APK SHA-256 `2b57844b…`；手机 Xiaomi 2210132C / Android 16，CarWith `4.0.21-20260929`，
  小米 CarLife `8.8.5 (274)`。接收端 `/info` 自报 `CHERY / Tiggo / 320.17.7`，主屏
  `displays[0]=1280×720@30`。车主未报告车型年款与车机固件，因此只按协议画像记录，不扩大车型结论。
- **第一轮（默认 CarWith 1280×720）：** CarPlay 与 CarWith 均为 `1280x720`，`VIDEO: ✓ CarWith VideoConfig
  已发送 ... 1280x720`，持续发帧；报告有 45 条 `EVENT: 触摸`。车主确认画面完整，但分辨率不对，且触摸位置错误。
- **第二轮（CarWith 调到 1920×720）：** `/info` 仍是 `1280x720@30`，CarWith 实际返回并透传
  `1920x720`；`VIDEO: ✓ CarWith VideoConfig 已发送 ... 1920x720`，42 秒发送 473 帧。车主确认画面右侧
  显示不全，触摸仍错误。整轮没有 `forceKeyFrame` / 要帧风暴，已有的「尺寸不符 + 要帧风暴」转码策略不会触发；
  另出现两次透传队满记录，但无 IDR 丢失证据。
- **根因判断：** 车机把屏幕表面固定为 `1280×720`，1920×720 透传流无法完整落入该表面；同时旧触摸映射把
  `displays[0]` 当成 HID 坐标范围。若触摸数字化仪按物理面板（本报告现象更符合 1920×720）上报，1280 与 1920
  两轮都会出现同一方向的横向偏移。诊断报告把描述符十六进制脱敏为 `[wire payload omitted]`，本报告不能直接
  读出逻辑范围；新构建会在首次触摸记录 `EVENT: 触摸坐标范围 minX..maxX × minY..maxY` 供下一轮确认。
- **对应修改（未上车验证）：** ① 触摸优先使用 HID 描述符的 Logical Minimum/Maximum 映射到 CarWith；
  描述符缺失或范围无效时才回退 `displays[0]`。② 取得合法 `/info` 几何且源画面比车机流宽超过 10% 时，
  首个源帧直接启动手机端转码；1920×720 → 1280×720 命中，1920×1140 → 1280×720（约 5%）保持原透传策略。
  默认关闭的「尺寸不符即转码」开关仍用于宽高比相同但需精确画布的严格接收端。
- **验证：** standard JVM 单测 2,005 项、remote bridge 25 项，均 0 失败 / 0 跳过；`spotlessCheck`、
  `lintStandardDebug`、`assembleStandardDebug` 通过。尚未在车上复测，不能据此声明车型兼容或问题已解决。

## 2026-11-26–27 Phase 3b（`dev` @ `9ac1b4c`）对照 `main`（`df4c81d`）T2 实车与台架验收

- **测试环境：** 手机 Xiaomi `2509FPN0BC` / Android `17` / HyperOS `V816`；CarWith `4.0.23-20261016`，小米 CarLife `8.8.5 (274)`。对比构建均使用同签名本机 debug 包：`main` @ `df4c81d`（`apkSha256=b3479555…`）与 `dev` @ `9ac1b4c`（`apkSha256=2b57844b…`，含 Phase 2/3a/3b 重构及 `#127` CarWith 尺寸协商）。离线门禁：`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 及 standard 1,859 项 / remote bridge 25 项 / Python 87 项 / Node 20 项单测均全通过。16 份 `dev` 脱敏报告（均保留在仓库外 `~/mcarplay-regression/2026-11-26-*/`）中 `SESSION: SCOPE_MISMATCH` 均为 **0 条**。
- **奇瑞艾瑞泽 8 实车（`CHERY / Tiggo / 320.17.7`，车机回连手机 iAP2）：**
  - `main` 与 `dev` 均跑通 S1–S6，命中 `chery.tiggo.320.17.7.single-record`，`VIDEO_INIT_DONE 1920x720@30`、实际 SPS `1920x720`。
  - **S1（冷启动带声音 + 断链观察）：** `main` 首帧 ~12.6 s / 首音频 ~33.6 s（`5991` 帧 / `4456` 音频包）；`dev` 首帧 ~16.3 s / 首音频 ~19.7 s（`6346` 帧 / `5623` 音频包）。两轮手动断开后静置观察车机 **≥ 60 s 均未崩溃**；`compare_diagnostics.py` 对比时间线 `tl_fails=0`。
  - **S2（断开立即重连）：** 两版本现象一致——手机主动出站 `90ms READ_FAILED` 被拒，手动断开后需在车机端断开并重连蓝牙，随后第 2 轮连接、画面、声音与触控均正常（`tl_fails=0`）。
  - **S3（Wi-Fi 入网中取消）：** 两版本均在 `WIFI_JOINED` 后出画前（约 `3.0–4.8 s`）收到 `USER_STOP` 干净取消，重连恢复正常（`tl_fails=0`）。
  - **S4（仅视频 + 推流中动态开声音）：** `main` 于 ~69 s、`dev` 于 ~45.5 s 在推流中开启声音，均保持单次 `RECORD` 不拆链（`4556` / `3688` 帧）。实车观察到**偶发声音卡顿**：日志记录 UDP `AUDIO: 同步包` 偶有 `ECONNREFUSED` 重试，主 PCM 流报告 `补静音 0 帧，跳过 0 帧`。
  - **S5（配对/建链中断开蓝牙）：** `dev` 在 `DISCOVERY`（`5.5 s`）与 `IAP2_IDENTIFIED`（`8.6 s`）阶段断蓝牙均立即以 `BT_LINK_CLOSED` 干净收尾，恢复蓝牙后重连正常（`2414` 帧）。
  - **S6（回原车桌面再点 CarPlay 图标重进）：** `main`（2 轮）与 `dev`（连续 3 轮）均能响应 `requestUI` 重建主屏流、保持音频不断且恢复画面与触控。部分重进出现几秒黑屏后出画，日志确认为重建 `RECORD` 后等待 CarWith 下一个 IDR（如 `main` `20:46:44.596` 到 `20:46:49.875` 丢弃 65 个 P 帧、约 5.28 s；`dev` `21:02:19.389` 到 `21:02:21.574` 丢弃 22 帧、约 2.18 s），属编码器 GOP 间隔所致，非音频中断。
- **WinPlay（`WinPlay / Roylyl / 1.2.5`，命中 `winplay.1.2.5.network-handoff`）：**
  - `main` S1–S6 与 `dev` S1–S5 全部通过（网络交接后蓝牙释放、媒体推流保持正常）。
  - **分辨率协商发现（`dev` #127）：** WinPlay 设为 `3000x2000` 时，`dev` 带 `DISABLE_RESOLUTION_OPTION=1` 请求 `3000x2000`，CarWith 回 `VIDEO_INIT_DONE 3000x2000@30`（日志记为“已采纳”），但 **CarWith 实际输出 SPS 为 `1920x720`** 导致画面比例异常；将 WinPlay 改设 `1920x1080` 后 `VIDEO_INIT_DONE` 与实际 SPS 均为 `1920x1080`，显示正常。
  - **S6（桌面端）：** `main` 下点击 CarWith 内“返回车机”触发 `0x10021` 后 `modesChanged` 收到 `42B {}` 并按策略暂停视频（停在 550 帧），因桌面测试台无原生车机切换与 `requestUI` 回发（`requestUI=0`）导致画面定格，约 16 s 后 CarWith 自身停播。
- **DiPlay（`vivo Pad Air`）：**
  - `main` S1–S6 与 `dev` S1–S5 通过（网络交接与断蓝牙后保留已建网络流按预期工作）。
  - `main` S6 复现已知 issue #51：触发 `0x10021` 让出主屏后视频暂停在 147 帧，平板未切换页面仍在回传触摸（`hidSendReport=78`）且 `requestUI=0`，画面定格。
- **MacPlay（`1.2.4` / macOS `26.6.2`）：**
  - `main` S1 冷启动带声音通过（首帧 ~8.3 s、首音频 ~13.0 s，`6700` 帧 / `6187` 音频包）。
  - `main` S2 三次复测均失败（归档 3 份报告）：MacPlay 拒绝手机出站连接其 `channel=18`（`[cp-sock] bt bring-up failed`），导致手机在约 8 s 内触发 3 轮失败 180 s 断路器关闭监听，刚好错开 MacPlay 约 12 s 的 SDP 刷新与主动反连窗口；S3–S7 及 `dev` 对比跳过。
- **范围边界：** 30 分钟持续推流（S7）与空端点晚到 `0x4301`（S8）本轮未执行；本记录仅代表上述已测手机与接收端组合在该构建下的实测结果，不扩大到其他车型或系统版本。

## 2026-11-26：2023 款传祺 GS3 影速劲享版，偶发 0 帧白屏与 issue #127 分流

- 车主报告 `36a2e771` 对应 `0.1.7-debug`（APK SHA-256
  `3760c28334311d353651bf65c1b9dabaf040017f60bf00b936bc707f5c0c5248`），手机、HyperOS、
  CarWith `4.0.23-20261016` 与 CarLife `8.8.5 (274)`。正常轮次可出画、触控和播放声音；
  偶发轮次只出黑/白屏，声音仍在。
- 两个明确失败轮次的导出快照分别为 `3016` / `2796` 个 CarWith 源视频帧、`0` 个车机视频写入，
  `screenSuspended=true`；同一轮仍发送 `2398` / `2446` 个音频包。`20:21:55.099` 与
  `20:24:31.477` 的 `/info modes` 都把主屏交给车机并记录约束 `500`，于是
  `ModeArbiter.applyInitial()` 置 `phoneOwnsScreen=false`，`ScreenOutputGate` 按现有安全策略丢弃
  全部视频帧。音频资源独立，因而形成“白屏但有声音”。
- 同一报告 `2b31307c` 轮在 `20:23:47.867` 收到车机 `requestUI` 后，现有
  `onUserRequestedUi()` 路径于 `20:23:49.208` 恢复出画并持续发送 `797` 帧。该轮 CarWith 返回
  `1920x1080` 而不是请求的 `1920x720`，说明尺寸不一致本身没有阻止视频管道工作。
- issue #127 是另一类问题：ROEWE 的 AirPlay 主屏为 `2560x1200`，CarWith 返回
  `1920x1080@30`，会话持续 181 秒且有视频写入，但车机渲染异常。这里的失败证据是
  `videoFramesSent=0` 加 `screenSuspended=true`，首先是主屏资源归属门控，不是 #127 的几何协商。
  因此不把 #129 的 `DISABLE_RESOLUTION_OPTION=1` 变更并入本分支。GS3 上若以后出现
  “帧持续增长但仍空白/拉伸”，再按 #127 类问题单独做尺寸 A/B。
- 本分支新增受限策略 `claimScreenOnExplicitStart`，只在手动 GS3 预设启用，且只由用户明确点击连接产生。
  意图带世代号并且只跨越仍活跃的同一连接轮次；不能仅凭时间线里历史的 `BT_LINK_CLOSED` 状态继承。
  真实蓝牙断开会单独登记一次 30 秒内有效的自动重连延续，端点前可重试断开、ctrl 邀请重连和同一端点回放
  会保留该意图，首个 `modesChanged` 获得 `200` 后才确认消费。车机持有主屏且约束不高于
  `userInitiated(500)` 时，手机仅接管主屏；主音频保持原归属。`501` / `1000` 约束、已有手机主屏以及
  CarWith 主动返回车机均不改变。
- 验证边界：策略、模式仲裁和真实 RTSP 回环测试覆盖 `/info` 初始 `500/500`、`501/1000`、自动启动、
  旧意图隔离与主音频不接管，并验证屏幕归属恢复后图像门会放行关键帧；测试未编码真实 IDR，
  **且本修复尚未在 GS3 实车复测**，不能据此宣称偶发白屏已彻底解决。

- **后续策略状态：** 上述记录描述 2026-11-26 首次提交时的 GS3 限定实现。2026-12-03 对照奥迪的相同运行时证据后，屏幕接管规则已改为 G2 行为驱动，GS3 型号不再是该规则的启用条件；详见本文件顶部记录。

## 2026-11-26：2023 款传祺 GS3 影速劲享版，单次 RECORD 合并准备

- 车主报告 `5c1f76dc` 的完整 7 次失败复现了首条 `RECORD` 成功后，在初始音频加入时补发第二条
  `RECORD`，随后控制、事件和视频连接同时关闭。定位该顺序的实验包为
  `dist/mcarplay-gs3-keep-network-final.apk`，SHA-256
  `ddee16ad2dab6a1c40d2082ee4774343b0e8150a66e9a2df1721098fed728722`。
- 该实验包先在其中单独隔离第二个 `RECORD`。随后 `origin/main` 的 `96c73a2`
  已把初始会话流程统一改为：会话级 `SETUP` 后只发一次 `RECORD`，视频、音频和屏幕重建都复用这条
  已激活的会话。GS3 分支因此删除临时的 `singleRecordPerSession`、
  `skipRecordAfterInitialAudioSetup`、`record(force=true)` 和音频后补发路径，避免保留两套重复状态机。
- 合并保留 GS3 的 `0x7F` 初始发送窗口、marker-first 建链，以及初始 `SETUP` 已写出后的蓝牙交接保护。
  iAP2 通道同时采用最新主线的配对角色：首次连接由手机发起，已记录配对后等待车机发起并由手机响应。
  SETUP 交接期间继续持有 handoff ownership 与 `sessionStarting`，车机回连 RFCOMM 不会提前
  `retireSession` 掉仍在等待 `RECORD` 的 AirPlay TCP。
- 旧实验包 `dist/mcarplay-gs3-single-record-20261126.apk` 不包含本次 rebase 后的通用单次 RECORD
  时序，不能用它验证合并结果。
- 验证边界：**本次合并尚未在 GS3 实车复测**。日志中的第二个 RECORD 是最直接的可复现伴因；音频
  SETUP 后无效音量请求及实际 AAC 音频加入仍可能触发车机拆链，如复测仍闪断，下一轮应单独隔离这些变量。

## 2026-11-25：2023 款传祺 GS3 影速劲享版，首个 RECORD 后闪断

- 车主报告 `5c1f76dc` 对应实验 APK SHA-256 `ddee16ad2dab6a1c40d2082ee4774343b0e8150a66e9a2df1721098fed728722`
  （`dist/mcarplay-gs3-keep-network-final.apk`）。手机 Xiaomi `2509FPN0BC`、Android 17 / SDK 37；
  CarWith `4.0.23-20261016`、CarLife `8.8.5 (274)`。手动预设为
  `manual.trumpchi-gs3.iap2-marker-first`。
- 蓝牙兼容阶段已解除。报告中的保留尝试连续走通配对、Wi-Fi 加入、AirPlay `SETUP`、首条 `RECORD` 和
  屏幕数据口，进入 `STREAMING` 并发送过 1 帧视频（12245B）。车机没有在 `RECORD` 前提前放弃。
- 每次闪断都发生在初始音频 `SETUP` 成功后。初始连接路径随后补发第二个网络 `RECORD`，车机在该请求等待
  应答期间关闭控制、事件和视频连接。22:46:08.244 音频加入后，22:46:08.634 事件通道 reset；
  22:46:08.636 记录 `CSeq=18 RECORD` 失败。后续 6 次失败重复同一顺序，音频加入至拆链间隔约 70 到 400 ms。
- 当轮实验只在 GS3 手动预设启用 `skipRecordAfterInitialAudioSetup` 与
  `singleRecordPerSession`。后续主线已将单次 `RECORD` 推广到所有接收端，本分支只保留 GS3 的
  iAP2 与 SETUP 交接部分。
- 同时修正 SETUP 交接期间的所有权：蓝牙断开时只清 `activeReceiverObservations`，继续持有
  `sessionStarting` 与 handoff ownership，防止车机回连端点 `retireSession` 掉等待 RECORD 的 AirPlay TCP。
- 验证边界：策略回归、GS3 单次 RECORD 回环、延迟应答交接与 APK 构建通过。**本轮修复尚未在 GS3
  实车复测**；第二次激活请求是这个闪断最直接的可复现伴因，仍需实车确认控制通道不再被主动关闭。

## 2026-11-23：2023 款传祺 GS3 影速劲享版，iAP2 首发窗口 0x7F 复测

- 车主导出的脱敏报告 `98b2e087` 对应 `0.1.7-debug` 实验 APK。手机 Xiaomi `2509FPN0BC`，
  Android 17 / SDK 37，报告未列 HyperOS 版本。CarWith `4.0.23-20261016`，小米 CarLife `8.8.5 (274)`。
  车机车型由车主提供，固件未知。车主选中 GS3 实验预设，配对后分别试过蓝牙自动启动和 App 内手动连接。
- 抓包摘要中较早的配对轮次里，车机的 SDP 查询收到了手机 iAP2 和 CarPlay 记录。复测运行日志记录了
  15 次主动 RFCOMM 链路使用 `maxOutgoing=127`，始终未解析到对端 iAP2 帧。部分连接在首次发送 SYN 后
  几毫秒收到一段脱敏字节，随后约半秒关闭，其余多次重发直到协商超时。报告中没有链路就绪里程碑，
  画面、声音与触控均未进入验证阶段。SDP 摘要和脱敏报告无法确定这段字节的类型。
- 下一轮实验保留 0x7F，在手机主动连入车机 iAP2 服务时先发送探测 marker。确认收到对端 marker 后再发 SYN。
  如果对端已经发来 SYN，则直接应答。报告中记录协商期初始读取长度和是否解析到 marker，用于区分
  无应答、只应答探测和进入 iAP2 帧交换三种结果。

## 2026-11-24：2023 款传祺 GS3 影速劲享版，蓝牙交接与 SETUP 先行窗口

- 车主报告 `41b7e330` 对应实验 APK SHA-256 `31f7c088d593cc5e9461523c9c4413930b2e4c8556fac12aa844986ea725e146`
  （`dist/mcarplay-gs3-probe-first.apk`）。手机 Xiaomi `2509FPN0BC`、Android 17 / SDK 37；
  CarWith `4.0.23-20261016`、CarLife `8.8.5 (274)`。手动预设为
  `manual.trumpchi-gs3.iap2-marker-first`。报告 `/info` 自报 `Trumpchi GM8`、`Yuanfeng Technology Co.,Ltd`、
  AirPlay `450.14`，显示 `1920x720@60`。
- 第一阶段已不再失败：报告连续多轮走通 `BT_LINK → IAP2_IDENTIFIED → IAP2_AUTHENTICATED →
  WIFI_CREDENTIALS → WIFI_JOINED → CTRL_INVITED → RECEIVER_RESOLVED → AIRPLAY_CONNECTED →
  PAIR_VERIFY → SESSION_SETUP`。车机没有可操作的热点界面不是阻塞条件，`0x5703` 下发了完整 Wi-Fi
  凭据，手机随后成功加入车机提供的网络。
- 失败点是车机在初始 AirPlay `SETUP` 后主动关闭蓝牙。23:00:39.235 日志记录 739B 的初始 `SETUP`
  请求已准备（该行不证明写出完成）；23:00:39.270 车机关闭 RFCOMM；23:00:39.368 `/info` 返回
  200；23:00:39.380 日志记录 `SETUP` 完成（eventPort、timingPort、显示参数均已解析），AirPlay TCP
  当时仍正常；23:00:39.936 ACL 广播报告连接断开，23:00:39.940 AUTO 处理随后到达。旧策略在
  39.272 就把整个会话判成 `BT_LINK_CLOSED` 并置 `connectCancelled=true`，于是 `SETUP` 完成后
  直接在 RECORD 前退出。后续轮次在同一窗口重复失败。
- 第三版仅给 GS3 手动预设增加“初始 `SETUP` 已成功写出”的交接窗口。判定发生在 `flush` 成功之后，
  不等待 200；同时要求 AirPlay 控制 TCP 未关闭且未开始有序停止。RFCOMM 关闭与 ACL 广播共用该策略；
  蓝牙链路断开时只移除该链路的存活标记，继续保留会话互斥，避免车机回连端点拆掉正在等待 RECORD 的会话。
  非 200、写失败、连接更替或 `close()` 都会清除状态。AUTO、GENERIC 和其他接收端保持原行为。
- 验证边界：新增策略测试和延迟应答 TCP 回环测试，完整 `spotlessCheck`、standard debug 单元测试、
  lint 与 APK 构建通过。**尚未在 GS3 实车复测**，本条目不证明 RECORD、视频、声音或触控已经可用。

## 2026-11-14 issue #62：奔驰 MB_E-P-4「链路全通、视频 109 秒、车机无画面」（车主报告，未实车复测）

- **来源：** `wangxso/mcarplay#62`，mcarplay `0.1.7` standard/release 的脱敏报告
  `fa892f38-be89-4f33-82ee-1c7e8d2bdcae`（2026-11-14 09:58:39 UTC+8 导出）。手机 Xiaomi 24031PN0DC /
  Android 17 / SDK 37；CarWith 4.0.20-20260923、CarLife 8.8.5 (274)；接收端 `/info` 为
  `Mercedes-Benz / MB_E-P-4`、`firmwareRevision=E354.2_4221`、AirPlay `srcvers=480.7.4`、`features=0x6104040280`。
  车主描述为 2025 款奔驰 GLC。与 #55 同为 MBUX 平台但 srcvers 代际不同（320.17.7 → 480.7.4）。
- **日志支持的事实：** BT iAP2 认证、0x4301 热点凭据、pair-setup/verify、RECORD 激活、CarLife 七口与协议握手全部成功；
  CarWith 透传 1392 帧 / 9.13 MB / 109 s 后由用户手动停止（`USER_STOP`）。全程无错误、无重连；通信侧
  `WIFI: 已绑定 231（SSID 已知=true）`、rssi −50/−48 dBm、ENV `up=12000kbps`（后一次 2160kbps）；视频侧
  `车机要帧 0 次`、`队满丢帧 0`、`最慢写入 21ms`；`EVENT: 本轮车机命令统计 iAPSendMessage=116`。
  同期车机不显示画面，点绿色 CarPlay 图标无反应。
- **报告里的三条可疑线索（均未定谳）：**
  1. `/info` 有**两套自相矛盾的几何**，同一 display UUID：`displays[0] heightPixels=1278`（`primaryInputDevice=2`、
     `type=110`，偏输入/HID 表面）与 `displayPanels[0] heightPixels=1728 + initialVideoStreams`（车机期望接收视频的表面）。
     我们按 `displays[0]` 的 UUID 与 1278 高编码发送，若车机按 panel 建解码画布，流会「送达但不显示」。
  2. `modesChanged` 应答在 109 s 内恒为 **42B `{}`**，从未出现成功案例里的 `appStateID=1, state=true`；
     车机也从未用 `changeModes` 收回主屏。可能是车机拒绝模式切换，也可能是该固件用别的通道确认。
  3. 隧道 MFi（0xaa02/0xaa03）自报成功后，我们推送了 MIB3 状态突发（0x4157/0x4154/0x4170/0x5000 → 0x4158/0x4155/0x4171/0x5001），
     此后车机**没有任何订阅往返**（0x4156/0x4170 订阅、0x5002 等都没出现）。「图标变绿但点击无反应」更像车机不认为
     这是有效 CarPlay 会话。
  另有一条次要线索：NTP 基准两次采样间出现 ±83 ms 钟差跳变，AirPlay 媒体时钟未稳定；若车机按时间戳调度视频，也可能导致不渲染。
- **本提交只补诊断，不改协议行为（离线验证，无实车）：** 上述三条线索此前在报告里都只能靠「缺席」推断，日志没有直接结论。
  现在：
  - `/info` 解析并列打印 `displays[0]` 与 `displayPanels[].initialVideoStreams` 的几何，高度不同时明确写出
    （`AIRPLAY: /info 显示表面 → …`）；**不打印接收端的原始 display UUID**（规范 UUID 带连字符，绕过了
    `DiagnosticRedactor` 的 longHex，会原样进支持报告和调试桥导出），只写「同 displays[0]」或报告内别名
    `<DISPLAY-2>`，表面之间仍可比较。`displayPanels` 尺寸也纳入能力摘要，面板变化会让缓存能力失效；
  - `modesChanged` 应答体按语义归类并计数（空 / 无 appStates / 有 appStates，是否含 `state=true`），
    事件通道结束时汇总一行（`AIRPLAY: 模式切换应答统计 …`）；
  - MIB3 突发后布防订阅观察：只统计**本次突发之后**到达的订阅（布防即开新窗口并清空上一轮记录；
    布防前的订阅早于本次突发，不能证明车机收到了它），
    60 s 内 0x4157/0x4154/0x4170/0x5000/0x6800 一条都没有时明确告警，会话结束时汇总实际收到的订阅消息号
    （`IAPLINK: MIB3 订阅汇总 …`）。
  **没有**按 `displayPanels` 1728 高发送、没有跳过或改写 `modesChanged` 时序——这两项都需要先有实车对照，
  否则会拿现有可工作的接收端（奥迪 MIB3、DiPlay、WinPlay、艾瑞泽 8）去赌一个未验证的假设。
- **下一步（需下一次车主报告）：** 用本构建复现后看三行新增日志：几何是否冲突、`modesChanged` 是否仍恒为空回执、
  MIB3 是否仍无订阅。三者同时成立才支持「模式切换/资源仲裁未生效」；若只有几何冲突，则优先试
  「按 `displayPanels` 协商」，并同步改触摸坐标映射（`mapCarLifeTouch` 的 source 尺寸）。
- **验证边界：** 仅新增 JVM 单元测试（`DisplaySurfaceReportTest`、`ModesAckClassifierTest`、
  `Mib3SubscriptionWatchdogTest`、`ReceiverCapabilitiesTest` 的面板摘要用例）与本地门禁；**没有在 2025 款 GLC、
  #55 的 S 级或任何其他车上验证**。本条目不代表该车型兼容，也不证明根因。

## 2026-11-18 issue #62 对照：HyperCar 0.1.0.588 在同车机成功出画（用户反馈 + 第三方日志，非 mcarplay 证据）

- **来源与边界：** 车主提供的 HyperCar 调试日志（导出 2026-11-18 06:46:07，保留 15,321 行）。应用 `0.1.0.588`
  （versionCode 10684）；手机 Xiaomi 24031PN0DC / Android 17 / SDK 37，系统 `CP2A.260605.016`
  （`OS4.0.30.0.XEOCNXM`）；车机 iAP2 自报 `MBUX 00081 / MB_E-P-4 / Mercedes-Benz`、
  `firmwareRevision=E354.2_4221`、AirPlay `srcvers=480.7.4`，与 issue #62 同一身份。日志头仍写
  `receiver_display=unknown receiver_audio=unknown`；用户反馈本次已成功连接，且 06:32:16.802 起车机连续下发
  `hidSendReport` 触摸坐标（06:32:16.802、06:32:16.853、06:32:19.836…），可作为“本次确实出画并可操作”的旁证。
  这仍是一次第三方发送端的成功，不是 mcarplay 的兼容性证据。
- **成功时间线：** 06:32:10.553 车机回连 RFCOMM；06:32:11.163 收到 0x4301；06:32:12.627 发 0x4300（37B）；
  06:32:13.000 `/info` 200；06:32:13.033 RECORD 200；06:32:13.052 SCREEN SETUP（type=110、latencyMs=25）；
  06:32:13.074 SETUP 200（dataPort=6030）；06:32:13.424 首个 HEVC IDR；06:32:13.986 `FIRST_VIDEO_FRAME`。
  之后持续推流约 14 分钟；06:33:32 车机 `changeModes` 收回主屏，06:33:36 `requestUI` 后重建，06:34:58 再次收回，
  06:36:12 车机重新交回主屏后再次重建。
- **对 #62 三条假设的修正：**
  1. **`modesChanged` 42B `{}` 不是决定性异常。** HyperCar 的 CSeq=9/11 资源声明同样只收到 42B `{}`；
     首帧时 `requestUI=0`，`requestUI` 到 06:33:36 才首次出现（车机 06:33:32 收回主屏之后）。因此
     “空回执 + requestUI=0”不能解释 #62 的黑屏；它更像该车机的正常初始行为。
  2. **`displayPanels` 1728 高不是必需。** HyperCar 用 `/info` 的 `displays[0]` 1624×1278 与同一 display UUID
     建 type=110 屏幕流，车机出画并回传触摸，没有按 1728 面板协商。此前“必须改发 1728”的假设应降级。
  3. **更值得优先验证的是“CarWith 是否按车机尺寸出流”。** HyperCar 的 CarWith 源为 H.264 1624×1278，
     手机端转码为 HEVC 1624×1278@60，VideoConfig/SPS 均为 1624×1278；仓库里另一份同车机第三方日志
     （BOX OFF）用 H.264 1624×1278@30 同样出画。**两种编码都能成功，精确几何是共同点。** 而 11-12 的
     同车机 mcarplay 报告记录 CarWith 返回 1280×720@30、应用透传。仅按 `TranscodePolicy` 猜测“尺寸不符
     再转码”会漏掉更上游的一层：CarWith 在功能协商时就可以拒绝 1624×1278，直接回 1280×720。
- **源码对照（HyperCar commit `4e8d7ca`，0.1.0.588）：**
  - HyperCar 在 `rust-core/src/carlife/session.rs:175` 回复 `0x18052` 功能清单时，只要本轮已取得显示尺寸，
    就在 `CONTENT_ENCRYPTION`、`VOICE_MIC` 之外加入 **`DISABLE_RESOLUTION_OPTION=1`**。其
    `docs/VIDEO-STREAM-REVIEW.md:23` 记录了依据：CarWith 的 `FeatureConfigManager` 把这个键传给
    `Recorder.useVehicleResolution`。随后 `0x18007` 用本轮 `/info` 尺寸请求，按 2560 长边等比收敛并对齐偶数
    （`canvas_for_receiver`，`session.rs:11`）。
  - **同一份日志内就是 A/B 对照：** 22:24:38、22:35:56、22:42:51、15:41:00、15:41:26、15:43:51 各轮
    `0x18052` 均为 **41B**（两项：`CONTENT_ENCRYPTION` + `VOICE_MIC`，没有 `DISABLE_RESOLUTION_OPTION`），
    `0x18007` 都请求 1624×1278，`0x10008` 都返回 **1280×720**；06:32:11 的成功轮 `0x18052` 为 **72B**
    （增加 `DISABLE_RESOLUTION_OPTION`），同样请求 1624×1278，`0x10008` 返回 **1624×1278**。
    41B/72B 与 2/3 项 feature 的 protobuf 长度逐字节吻合，排除“只是日志轮次不同”的解释。
  - mcarplay 目前只声明 `CONTENT_ENCRYPTION`：`app/src/main/java/com/mcarplay/app/carlife/CarLifeProtocol.kt:205`
    的默认 map 只有这一项，`CarLifeStateMachine.kt:156` 也按默认值发送。因此即使 `0x18007` 请求了 1624×1278，
    CarWith 仍可按自己的分辨率档位回 1280×720；这发生在视频编码和 `TranscodePolicy` 之前，是比“强制转码”
    更直接的根因候选。
- **最小改动建议（仍属单变量）：** 在已取得 `/info` 显示几何时，把 `DISABLE_RESOLUTION_OPTION=1` 加入
  `0x18052`，保持 1624×1278 的 `0x18007` 请求不变，并在日志里记录 feature 名称与 `0x10008` 实际尺寸；
  若担心影响其他接收端，先只在手动 `MERCEDES_MB_E` 预设下启用。不要在同一轮改关键帧风暴转码、HEVC 偏好、
  1728 面板或 modesChanged/iAP2 时序；若 CarWith 真回 1624×1278，转码层根本不需要被触发。
  2560 与 mcarplay 当前 1920 长边上限的差异对本例无影响（1624 小于两者），可等本条验证后再单独评估。
- **实现状态（2026-11-18，已发布 `v0.1.7-test.3`）：** 两个 P0 已按单变量落地：
  ① `ReceiverCompatibility.Policy.preferVehicleResolution` 控制 `0x18052` 是否加入
  `DISABLE_RESOLUTION_OPTION=1`；WinPlay 自动策略启用（台架验证），手动 `MERCEDES_MB_E` 启用，其他接收端保持关闭；
  ② `MERCEDES_MB_E` 预设不再取 `displayPanels` 的 1728 面板，保持 `displays[0]` 的 1624×1278，只打开功能协商。
  只有本轮 `/info` 真的带 `displays[0]` 时才发送该 feature（`displayFromInfo`）；兜底 1080×2320 不会触发。
  新增日志 `COMPAT: ... vehicleResolution=`、`CARLIFE: 功能协商 ...` 和
  `CARLIFE: 将声明 DISABLE_RESOLUTION_OPTION=1`，下一份报告可直接确认它是否真的发出。
  **WinPlay 1.2.4 台架已完成 A/B 闭环：** 14:48:48 轮 `0x18052` 为 26B，请求 1624×1278，但 CarWith 返回
  `1280×720@30`；15:33:25 轮 `0x18052` 为 57B，功能协商含 `DISABLE_RESOLUTION_OPTION=1`，同样请求
  1624×1278，CarWith 返回 **`1624×1278@30`**，随后 `VIDEO: ✓ CarWith VideoConfig ... avcC=34B 1624×1278`。
  WinPlay 侧记录 `requestedWidth=1624 requestedHeight=1278 configBytes=34`，首帧 16147B；手机侧本轮发送 173 帧 /
  3.8MB / 5 个 IDR，WinPlay 收到 160 帧且 `droppedFrames=0`；音频发送 264 包 / 141KB，接收端
  `decryptErrors=0`。用户确认该轮 **画面、触控、声音均正常**。会话在 14.3s 后以 `USER_STOP` 结束，非崩溃。
  本轮 APK SHA-256 与 `v0.1.7-test.3` 资产一致，诊断报告为 `920fd8df-472f-4e95-8836-c1bedc481e24`。
  **边界：** 这是 WinPlay 模拟接收端，不是 2025 款奔驰 GLC / `MB_E-P-4` 实车；手动 `MERCEDES_MB_E`
  预设仍需实车复测。
  本地门禁：`spotlessCheck`、`lintStandardDebug`、`lintStandardRelease`、`assembleStandardDebug` 通过；standard 单测 1250 个、
  remote bridge 单测 25 个，均 0 失败。
- **旧版实车失败对照（2026-11-18 06:29–06:30，报告 `afca67a7…`，非 test.3）：** 同一台 `MB_E-P-4` 车主用上一版
  `0.1.7-debug`（旧 `MERCEDES_MB_E` 的 1728 面板实验）实车复现，三轮均未到首帧：
  06:29:19 轮 `0x18052` 为 26B（无 `DISABLE_RESOLUTION_OPTION`），按 `displayPanels` 请求 1624×1728，
  CarWith 仍返回 1280×720；屏幕流 SETUP 成功后，视频口在首个 RECORD 后约 362ms EOF（启用音频时还有第二次 RECORD），
  CarWith 首帧在 RECORD 后约 882ms 才到，应用发送 0 帧并以 `Broken pipe` 结束。
  06:29:38 轮控制通道被车机 reset，RECORD 未确认，6030 端口 `ECONNREFUSED`。
  06:30:30 轮关闭音频、只发一次 RECORD，视频口仍在 RECORD 后约 120ms EOF；CarWith 首帧约 824ms 后到，
  应用仍发送 0 帧。三轮分别以 `VIDEO_CLOSED` / `SETUP_FAILED` 结束。
  HyperCar 成功轮按 `displays[0]` 1624×1278，RECORD 后约 953ms 才发首帧，车机没有因等待首帧而关闭视频口；
  因此“首帧太慢”不能单独解释旧版失败，旧版的 1728 几何和缺失 feature 仍是主要差异。
  这份报告只证明旧预设在该车机失败。
- **test.3 实车复测（2026-11-18 15:48，报告 `cfe2b32e…`，issue #62 同车）：** 同一台
  `Mercedes-Benz / MB_E-P-4 / 480.7.4`，手机 Xiaomi 24031PN0DC / Android 17 / `CP2A.260605.016`，
  CarWith `4.0.23-20261016`、CarLife `8.8.5 (274)`。APK SHA-256
  `86eef69e3210dc3c7fe58d888797065b8ba6709339419d13fbe3a4b707ea73d7`（`v0.1.7-test.3`）。
  `0x18052` 已含 `DISABLE_RESOLUTION_OPTION=1`，`VIDEO_INIT_DONE 1624x1278@30`，CarWith 首帧同为
  1624×1278；导出前 43 s 发送 542 帧、5 个 IDR，`队满丢帧 0`、`最慢写入 16 ms`。
  **CarWith 尺寸与视频发送链路已排除。** 车机仍无画面，隧道认证暴露新的单点：
  15:48:36.349 先发 20B 挑战，车机静默整整 6000 ms；15:48:42.500 改发 32B，438 ms 后签名成功。
  此后 43 s 内车机没有 `StartHID(0x6800)`、`0x5000`、`0x4157/0x4154/0x4170` 任一订阅；
  `modesChanged` 仍为 42B `{}`，但 HyperCar 成功轮同样如此，不能再用空回执解释黑屏。
  对照 HyperCar 0.1.0.588 同车机成功轮：06:32:13.095 直接发 32B，463 ms 后签名成功，
  06:32:14.146 收到 `StartHID`；其 `WifiIap2Protocol.greetings()` 在 `0x4e0c` 后固定发一条空 `0x5702`
  （源码与单测均如此），mcarplay 的 MIB3 突发此前没有这条。test.3 的蓝牙 iAP2 已按记忆走 32B 并成功，
  说明 32B 本身可用；失败只在隧道仍从 20B 起步。
- **test.4 组合修复（实验，已实车复测，仍无画面）：** ① 手动 `MERCEDES_MB_E` 预设把隧道 MFi 固定为 32B，只发一次、
  窗口 40 s，不再让 20B 占用 6 s；② MIB3/事件链路认证后突发在 `0x4e0c` 后补发空 `0x5702`，与 HyperCar
  一致；`0x5703` 只作链路 ACK，不触发重新入网。32B 仅在该手动预设生效，`0x5702` 仅在 MIB3/事件链路
  突发路径生效，蓝牙与 DiPlay 不变。两项合在一个包里，**无法单独归因**；若 test.4 仍无画面，下一轮只改
  一个变量（优先排查 `StartHID`/显示会话激活），不再同时改编码、`modesChanged` 或面板几何。
- **test.4 实车结果（2026-11-19）：** 同车 `MB_E-P-4 / 480.7.4` 已收到 32B 认证、空 `0x5702`、
  `0x4157/0x4170/0x5000/0x4154` 与 `0x6800` 订阅，长会话发送 1995 帧 / 34 个 IDR / 19.1 MB，
  车机仍无画面；详细时序与随后发现的早到 `0x4301` 丢弃问题见下一条。
- **验证边界：** WinPlay 1.2.4 台架已经证明 `DISABLE_RESOLUTION_OPTION=1` 能让当前 CarWith 返回
  1624×1278，且画面、触控、声音形成闭环；`MB_E-P-4 / 480.7.4` 的 test.3 实车已证明尺寸正确、542 帧无丢帧，
  但车机仍无画面。test.4 是 32B 与 `0x5702` 的组合实验，不构成该车型兼容性声明。

## 2026-11-19 issue #62：test.4 仍无画面；早到的 0x4301 在 StartHID 窗口内被丢弃（实车报告 + 单变量修复）

- **来源与版本：** 车主提供的 `v0.1.7-test.4` 脱敏日志（导出 2026-11-19 06:39:20，日志文件名
  `mcarplay-log-20261119-063920-a445f6ad-diagnostics.txt`；APK SHA-256
  `9e3d0e2aeccfaf4e7e6ce9fbd136f964a741957ec62bad2cebf0a7a91d50183d`）。手机 Xiaomi 24031PN0DC /
  Android 17；CarWith `4.0.23-20261016`、CarLife `8.8.5 (274)`；接收端 `Mercedes-Benz / MB_E-P-4 / 480.7.4`，
  手动选择 `MERCEDES_MB_E`。截图显示入网时应用弹出「检测到已连接 MBUX 00081……是否把当前网络当车机热点，
  直接尝试 mDNS/网关连接？」并选择了「按车机热点继续」——这条弹窗本身就是本轮的关键证据。
- **test.4 两项修复均已生效，不能再归因于 MFi 或 0x5702：** 蓝牙 iAP2 于 06:36:12.463 直接发 32B，约 0.45 s
  签名成功；隧道于 06:38:06.372 直接发 32B，441 ms 后成功；06:38:06.814 已发送空 `0x5702`。随后车机返回
  `0x4157/0x4170/0x5000/0x4154`，会话订阅汇总也包含 `0x6800`。最终长会话从 06:38:05 持续到 06:39:14，
  `VIDEO_INIT_DONE 1624x1278@30`，发送 1995 帧 / 34 个 IDR / 19.1 MB，`队满丢帧 0`、`最慢写入 17 ms`，
  视频口直到用户停止才 EOF。CarWith 尺寸、视频发送链路、20B 空等、缺少认证后 `0x5702`、StartHID/订阅完全缺失
  均已排除。本轮未开启车机侧声音，因此也不能用音频拆链解释黑屏。
- **被忽略的时序矛盾：** 06:36:14.288 已经收到一条 165B `0x4301`（06:36:12.417 的 0x1D01 明确声明
  `CarPlayStartSession=会发`），但 06:36:22.938 仍记录「0x4301 在 8s 窗口内未到」。原因是这条消息恰好落在
  `awaitOptionalHid()` 的 2 秒 StartHID 等待窗口内：旧实现自己 `recvFrame()`，把非 `0x6800` 的帧只打一行日志
  后丢弃，没有像 `expectOrNull()` 那样暂存。车机直到 06:36:48.824 才重发完整 `0x4301`（自带 AP、端口 7000、
  仅 IPv6 地址），期间应用已经弹窗并回退。
- **同一错误在最终长会话前再次发生：** 06:37:42.600 的 `0x4301` 同样落在 HID 窗口内被丢弃；06:37:52.551
  再次按「窗口内未到」处理，只剩已知 SSID，06:38:05 最终改用 IPv4 网关 `<IP-1>:7000` / `6030` 建流。
  06:37:14 另有一轮曾用晚到 `0x4301` 的 IPv6 端点建立会话，但 6 秒后就被下一次 0x4301 触发的重走打断，
  只验证了 IPv6 端点可连通，不能据此判断它是黑屏根因。
- **单变量修复（`v0.1.7-test.5`）：** `awaitOptionalHid()` 改为复用 `expectOrNull()`，等待 StartHID 时把所有
  非预期帧放进 `pendingFrames`，后续 `0x5703` / `0x4301` 阶段按原顺序消费；超时文案与「链路已死」行为不变。
  新增 `startSessionArrivingDuringHidWaitIsDeferredAndConsumed`：BMW iD9 / 奔驰同形的模拟车机在 HID 窗口内
  先发订阅噪声和 0x4301，断言端点拿到 `MockAP`、端口 49152、两条地址，且日志不再出现「0x4301 在 8s 窗口内未到」。
  这只是修复「有完整端点却回退网关」的错误路径，**不证明黑屏已解决**。
- **仍未排除的候选：** ① 车机只在它自报的 IPv6 链路上激活显示资源；本次修复后第一次能得到
  「完整 0x4301 端点 + 稳定长会话」的干净对照。② H.264 与 HEVC 的差异：HyperCar 0.1.0.588 在同车机成功轮
  把 CarWith H.264 1624×1278 转成 HEVC 1624×1278@60，而同机其他 H.264 尝试曾失败；mcarplay 当前仍是
  H.264 透传（SPS level 补到 4.0），本轮没有改编码。③ MBUX 对资源声明/显示激活的额外要求；本轮
  `modesChanged` 仍为 42B `{}`，但 HyperCar 成功轮同样如此，不能单独作为失败证据。
- **下一轮复测步骤（仍只改一个变量）：** 使用含本修复的包，手动 `MERCEDES_MB_E`，与本次一样先不开启车机侧
  声音；入网时若仍弹热点确认，选择「按车机热点继续」并导出报告。重点检查 `0x4301` 是否不再出现「8s 窗口内未到」、
  `AIRPLAY: TCP 已连通` 使用哪个地址族，以及稳定 30 秒以上是否有画面。若仍黑屏，再单独做 HEVC 转码实验，
  不同时改 `modesChanged`、面板几何或音频。
- **验证边界：** 本节来自一份车主报告与离线单测，没有 mcarplay 修复后的实车结果；不构成奔驰兼容声明。

## 2026-11-19 issue #62：test.5 端点已完整仍黑屏；test.6 对照 HyperCar 请求形状（实车报告 + 未验证实验）

- **来源与版本：** 车主提供的脱敏报告
  `mcarplay-log-20261119-172246-39774cc1-diagnostics.txt`（导出 2026-11-19 17:22:46）。手机
  Xiaomi 24031PN0DC / Android 17；CarWith `4.0.23-20261016`、CarLife `8.8.5 (274)`；接收端
  `Mercedes-Benz / MB_E-P-4`、`firmwareRevision=E354.2_4221`、AirPlay `srcvers=480.7.4`，使用手动
  `MERCEDES_MB_E` 预设。导出环境为 `ACCESS_FINE_LOCATION=false`、`network.active=WIFI`、
  `network.bound=none`。
- **test.5 已排除端点回退，但仍无画面：** 稳定会话 `f07b9ce6` 在 17:21:24.248 的 StartHID 窗口内收到
  `0x4301`，17:21:26.175 得到完整端点（非只靠网关），17:21:26.817 直接配对，17:21:28.657
  `VIDEO_INIT_DONE 1624x1278@30`。这轮发送 3546 帧、30 个 IDR、12,074,167 B，队满丢帧 0、
  最慢写入 21 ms，最终由用户停止；车机仍无画面。因此「早到 `0x4301` 被丢弃、只剩网关端点」不再是
  本轮的失败解释。
- **test.5 与 HyperCar 成功轮的请求形状差异：** test.5 初始 SETUP 为 739 B，车机返回
  `enabledFeatures=[hevc, h.264Level5.1, mainBuffered, viewAreas]`；时序为
  `modesChanged 200`（17:21:26.925）→ HID 输入模式 → 屏幕 SETUP（17:21:26.927）→ RECORD 200
  （17:21:27.026）。HyperCar 0.1.0.588 在同身份车机上的成功轮是 727 B SETUP、没有 `mainBuffered`，
  RECORD 200 后声明资源再发 167 B 屏幕 SETUP，并且会话 SETUP、屏幕 SETUP、RECORD、TEARDOWN 共用一个
  绝对 `rtsp://<host>/<sessionId>` URI。HyperCar 的成功视频为 HEVC；CarWith 源是 H.264，
  HEVC 是手机端转码后的输出。
- **热点弹窗不是本轮黑屏的充分解释：** 17:07:10.629 用户确实点击过一次「按车机热点继续」，但
  17:20:53 之后的会话已经通过 `0x4301` 的 AP 信息直接入网，17:21 没有再次请求弹窗。报告里
  `network.bound=none` 与无定位权限会影响应用读取当前网络的稳定性，却不足以解释完整端点、稳定推流
  仍不出画。弹窗有时有、有时无更可能来自「Network 句柄可读但 SSID 不可读」与旧逻辑只在 SSID 非空时
  询问的组合；test.6 改为有 Network 句柄就允许询问，并在确认后重新核验。
- **test.6 实验改动（仅手动 `MERCEDES_MB_E`）：** ① 先 RECORD，再 `modesChanged`、HID 输入模式和
  主屏 SETUP；② 会话级四个 RTSP 请求共用一个生成的绝对会话 URI；③ 撤回本端未实现的
  `mainBuffered` 提议；④ 热点确认在 SSID 不可读但 Network 可用时仍可触发，并按 SSID/Network 去重。
  前三项同时改变，属于请求形状组合实验，不能把结果单独归因给某一项；第四项只改连接提示，不影响视频
  编码或显示协议。
- **仍未处理的最大差异：** mcarplay 仍发送 H.264 透传，HyperCar 同车成功轮使用 HEVC 转码。另一个
  BOX OFF 日志在同一车机用 H.264 出画，说明 H.264 不是绝对不可能，但不能排除 MBUX 480.x 在该发送端
  的请求形状下更接受 HEVC。test.6 没有改编码，因此即使仍黑屏，也不能据此否定 HEVC 假设。
- **复测边界：** 本条目没有任何 test.6 实车结果，也没有证明 `record-first`、绝对 URI 或撤回
  `mainBuffered` 能修复黑屏。建议车主只跑一轮干净连接，保持视频-only 至少 60 秒；若仍黑屏，用该轮报告
  确认四项改动均已生效，下一版再单独做 HEVC 转码实验。不要在 test.6 结果出来前同时改
  `modesChanged`、面板几何或音频。

## 2026-11-20 issue #62：test.6 在首帧前被 type-130 SETUP 拖死（实车报告 + 修复）

- **来源与版本：** 车主提供的脱敏报告
  `mcarplay-log-20261120-154932-47c98363-diagnostics.txt`（导出 2026-11-20 15:49:32），会话
  `1d6ac3cf`，视频-only。手机 Xiaomi 24031PN0DC / Android 17；CarWith `4.0.3-20261016`、
  CarLife `8.8.5 (274)`；接收端仍为 `Mercedes-Benz / MB_E-P-4 / 480.7.4`，手动 `MERCEDES_MB_E`。
  截图停留在「等待 CarWith 首帧」/`CARWITH_FAILED`，CarPlay 图标只短暂由灰变绿后转灰。
- **test.6 的四项请求形状改动均已生效：** 15:48:11.490 生成绝对会话 URI；11.492 初始 SETUP 为 723B；
  11.551 车机接受的能力列表已不含 `mainBuffered`；11.601 提前 RECORD 返回 200；11.643 主屏 SETUP 返回
  200、`dataPort=6030`。因此本轮不是绝对 URI、RECORD 顺序或 `mainBuffered` 提议被直接拒绝。
- **直接失败点在首帧之前：** 11.687 之后控制通道上有一条等待应答的 type-130 `SETUP /`（CSeq=10）；
  车机没有回包，15:48:13.020 reset 控制/事件通道，约 1.38 s 后 13.027 该 SETUP 才以「控制通道已关闭」
  返回。视频口直到 13.042 才开始连接 `6030`，此时车机已拆会话，结果为 `ECONNREFUSED`。CarWith 随后
  才尝试启动并报首帧等待失败，所以 `CARWITH_FAILED` 是下游结果，不是 CarWith 自身先失败。
- **代码原因：** `SessionController` 在屏幕 SETUP 成功后同步调用 `runIapTunnel()`，然后才创建
  `VideoSender` 并执行 `openDataPort()`。type-130 无应答时，这个可选隧道占住了唯一的连接线程，
  主屏 dataPort 不能按车机约 2 s 的看门狗窗口及时连上。test.5 该隧道几乎立即返回
  `streams=null`，所以同一顺序能侥幸连上；test.6 的超时暴露了顺序缺陷。
- **HyperCar 对照：** 重新核对 HyperCar `f22844e` 源码，其成功路径不发送 type-130 DataStream；
  `screen_session.rs` 在屏幕 SETUP 返回 200 后立即用返回的 `dataPort` 建 TCP，再继续 RECORD/媒体
  流程。该仓库没有对应本项目的 type-130 隧道请求。车机对 type-130 的静默与 reset 与这一差异一致，
  但在本车机上尚未做「只跳过 type-130」的实车 A/B。
- **修复（未发布）：** ① 手动 `MERCEDES_MB_E` 预设登记 `skipIapTunnel=true`，不发 type-130；
  ② 所有车型都把主屏 `openDataPort()` 放到可选 `runIapTunnel()` 之前，避免同类阻塞再次让视频口迟到；
  ③ 新增 `VehiclePresetTest` 断言和源码顺序回归 `MediaPortOrderingTest`。其他车型的 type-130 路径保留。
- **热点弹窗：** 本轮没有弹窗不是新故障。15:48:10.937 的 `0x4301` 已带完整 AP 凭据，
  15:48:11.401 绑定到已核验的 Network 238 且 SSID 可读；当前网络已确认是目标热点，旧逻辑本就不应再问。
  test.6 的「Network 可用但 SSID 不可读」修复仍未在实车触发。
- **验证边界：** 本地只证明策略、顺序和编译回归；尚未在 `MB_E-P-4` 上复测，不能声称黑屏已修复。
  下一轮应只验证这条 type-130 修复，保持视频-only、H.264 和既有面板几何不变；若视频口稳定连通但车机
  仍无画面，再单独进入 HEVC/显示激活实验。

## 2026-11-20 issue #62：MB_E 对齐 HyperCar 请求时序并固定 H.264（v0.1.7-test.7）

- **HyperCar 成功轮（2026-11-18 06:32:13，`MB_E-P-4 / 480.7.4`）：** 初始 SETUP 后
  `enabledFeatures=[hevc,h.264Level5.1,viewAreas]`，`mainBuffered_proposed=false`；控制通道顺序为
  RECORD 200 → 第一次 `modesChanged`（383B，应答 42B `{}`）→ 第二次同形 `modesChanged`（383B）→
  屏幕 SETUP（167B，`latencyMs=25`）→ 立即连接 `dataPort=6030`。该轮没有 type-130 DataStream，
  也没有发送 AirPlay `hidSetInputMode`；首帧后车机仍正常发送 `hidSendReport`。
- **与 mcarplay test.6 的差异：** test.6 在 RECORD 后只发一次 `modesChanged`，随后连发 4 条
  `hidSetInputMode`，再发屏幕 SETUP。HyperCar 的第二次资源声明与屏幕资源生命周期绑定，且成功轮
  不依赖 HID 武装。该差异可能影响 MBUX 是否把随后建立的屏幕流接入显示管线，但尚无实车 A/B。
- **本轮实验（仅手动 `MERCEDES_MB_E`）：**
  ① 会话 SETUP 不再提议 `hevc`，与本端固定发送 H.264 的能力一致；HyperCar 成功轮本身提议了 HEVC，
  所以这不是「HEVC 导致黑屏」的结论，只是按用户要求固定编码路径。
  ② 屏幕 SETUP 前补发第二次 `modesChanged`，对齐 HyperCar 的 RECORD → 声明 → 再声明 → 屏幕 SETUP。
  ③ 跳过屏幕 SETUP 前的 4 条 `hidSetInputMode`；触摸仍由车机事件通道的 `hidSendReport` 驱动。
  保留已有的 `skipIapTunnel`、提前 RECORD、绝对会话 URI、撤回 `mainBuffered`、32B MFi 和
  `displays[0]` 几何，不改变其他车型的 type-130、资源声明或 HID 路径。
- **验证边界：** 本地只验证 SETUP 能力集、车型策略和源码顺序回归；尚未在 `MB_E-P-4` 上复测。
  下一轮应只验证这三项对齐（H.264-only、二次声明、无 HID 武装），不要同时改面板几何、音频或
  CarWith 启动参数。若视频口稳定连通但仍无画面，需用报告中的 `enabledFeatures`、第二次
  `modesChanged` 应答和首帧时间线继续定位，不能声称该车型已兼容。

## 2026-11-21 issue #62：test.7 第二轮画面与触控正常，开启声音后掉画面仍待验证

- 车主用 `v0.1.7-test.7` 手动选择奔驰 MB_E-P / GLC 预设，连续测试两轮。日志中手机为 Xiaomi
  24031PN0DC，车机为 `Mercedes-Benz / MB_E-P-4`、固件 `E354.2_4221`、AirPlay `480.7.4`。
  本轮日志未记录 HyperOS、CarWith 和 CarLife 的版本。
- 两轮都使用仅视频模式。RECORD 与两次 `modesChanged` 均返回 200，协商能力为 `[h.264Level5.1, viewAreas]`，
  主屏 SETUP 后约 11–12 ms 连上 dataPort，CarWith 两次均返回 1624×1278@30，并发送相同的首个视频配置。
- 12:30 首轮车主未见画面。手机发送了 1362 帧、35 个 IDR，车机没有发送触控报告，约 69 秒后手动断开。
  12:31 第二轮车主确认画面和触控正常，手机发送 1499 帧、38 个 IDR，收到 130 条 `hidSendReport`，
  约 77 秒后手动断开。两轮屏幕口的 EOF 均发生在手动停止之后。首轮未显示的原因仍待定位。
- 车主另反馈开启声音会断画面，这份 test.7 日志只包含两轮仅视频连接。11 月 19 日同一车机的旧日志有三轮
  type-102 AAC-LC 音频 SETUP 返回 200 后补发 RECORD，事件通道在后续 30–66 ms 内 reset，
  屏幕通道在后续 58–127 ms 内 EOF。HyperCar 同车成功轮先 RECORD，随后建立屏幕与 48 kHz PCM 音频，
  音频加入后未补发 RECORD。音频档位也存在差异，重复 RECORD 是优先验证的触发点。
- 后续本地实验为手动 MB_E 预设复用已有的单次 RECORD 策略。音频启动及仲裁重试沿用首次激活结果。
  需分别验证开启声音后的画面、触控与声音，以及仅视频时的首轮出画率。

## 2026-11-23 issue #62：HyperCar H.264 主屏重进、返回键与仪表对照

- HyperCar `0.1.0.610` 在 Xiaomi 24031PN0DC、HyperOS `OS4.0.30.0.XEOCNXM`、CarWith
  `4.0.23-20261016` 与奔驰 `MB_E-P-4 / 480.7.4` 上运行约 21 分钟。该报告未列 Xiaomi CarLife 版本。
  会话协商撤回 HEVC 和 `mainBuffered`，主屏实际发送 1624×1278 H.264，音频协商为 type-100 PCM
  48 kHz 立体声、每包 352 样本帧、`audioLatencyMs=300`。
- 14:41:40 车机用 `changeModes` 借走主屏，HyperCar 只拆屏幕流。14:42:36 车机用 `changeModes`
  归还主屏，HyperCar 重新声明资源、SETUP type-110、连新 TCP 并写出视频配置及 IDR，沿用原会话 RECORD，
  PCM 继续送出。车主反馈 mcarplay 从车机主页重进时画面冻结。本地 MB_E 预设在收到资源归还后重建主屏，
  重建前暂停旧流，保留原会话 RECORD，并复用原 CarWith 与音频。该重进路径待 mcarplay 实车验证。
- 14:24:03 的返回键为 HID 设备描述符中的 Consumer AC Back（`0x0C:0x0224`），按下/松开分别为
  `01`/`00`。HyperCar 源码将它转成 CarLife `0x68008` 的键值 14。本地按描述符定位该位，
  仅在主屏归手机时将按下边沿交给 CarWith。方向盘切歌沿用现有媒体键通路。
- 车主确认导航显示在仪表。14:21:57 车机在 Wi-Fi iAP2 上用 `0x5200` 订阅组件 1，14:30:48 起
  HyperCar 从 CarWith 结构化导航源下发 `0x5202/0x5201`，车机回链路 ACK。mcarplay 的仪表链路仍需实现
  导航源解析、订阅和更新下发。14:28:08 和 14:29:06 两次 `0xB5` 下一首派发走已有媒体键通路。
- 媒体毛刺与导航切换按 HyperCar 的 PCM 日志分析。14:22:49 起拥塞丢包计数从 0 增至 188，14:22:59 后
  维持 188。14:26:41 开始导航提示时该计数仍为 188，后续两条 `AUDIO-PACING` 各记录丢弃 352 和
  704 个 TTS 样本帧，源码在错过发送期限时会丢弃到期样本并推进时间戳。这个样本支持优先排查调度迟到
  与混音切换，听感根因还需与时间戳对照。本地改动覆盖 mcarplay 主屏与返回键。

## 2026-11-28 issue #62：test.8 连通后黑屏，H.264 SPS 尺寸偏离 CarWith 协商

- 车主使用 Xiaomi 24031PN0DC、CarWith `4.0.23-20261016`、CarLife `8.8.5 (274)`，选择奔驰 MB_E 手动预设并连接
  `MB_E-P-4 / E354.2_4221 / AirPlay 480.7.4`。报告未列 HyperOS 版本。APK 的 SHA-256 与官方签名
  `v0.1.7-test.8` 发布资产一致，对应 `2ce09bb`。
- RECORD、主屏 SETUP 和视频 TCP 均成功。CarWith 的 `VIDEO_INIT_DONE` 回报 1624×1278@30，首个 H.264 SPS 和实际
  `VideoConfig` 却为 1728×1920。手机发送 1778 帧（15 个 IDR），车主始终未见画面，报告未见触控事件。
  约 70 秒后手动断开，屏幕数据口随后 EOF。
- test.8 的预设只选中车机尺寸策略，仍提议 `hevc` 和 `mainBuffered`，主屏 SETUP 前只声明一次资源，
  发送四次 `hidSetInputMode` 并请求 type-130。#117 恢复奔驰 MB_E 的 H.264 专用协商及归还资源后重建主屏，
  仍需实车确认 SPS 和出画。test.7 的两轮里仅第二轮出画，两轮 SPS 均为 1624×1278。
- 12:53:00 动态开启声音后音频 SETUP 返回 200，沿用首次 RECORD，视频持续发送到手动结束。
  本轮音频媒体包为 0，车机实际发声待复测。

## 2026-11-13 issue #55：奔驰 MB_D-PP-4「开声音后 16–559 ms 拆链」（车主报告，未实车复测）

- **来源：** `wangxso/mcarplay#55`，mcarplay `0.1.6` standard/release 的脱敏报告
  `67c2d640-aa16-4a9b-8b2d-7936eb224f89`（2026-11-13 08:26:04 UTC+8 导出）。手机 Xiaomi 25102RKBEC /
  Android 17；接收端 iAP2 自报 `Mercedes-Benz / MB_D-PP-3`，`/info` 为 `MB_D-PP-4`、`firmwareRevision=4.0.0`、
  AirPlay `srcvers=320.17.7`。车主描述为 2023 年 S 级。
- **日志支持的事实（来自报告摘录，本轮未取得原始报告复核）：** 7 次可定位的开启声音会话中，音频 SETUP 均返回 200
  并给出 6000/6011 端口；音频加入后补发 RECORD，随后 16–559 ms 内屏幕数据口 EOF 或 reset，期间视频只发出 0–4 帧、
  音频媒体包 0 包。同一报告里不开启声音的会话只发一次 RECORD，900 帧约 45 秒正常，直到车机 `changeModes` 收回主屏。
- **推测而非已证根因：** 最可疑的触发点是音频加入后的第二次 RECORD。依据是同为 `320.17.7` 的 VW4131 / 艾瑞泽 8
  已有重复 RECORD 后快速拆链的记录，且本报告的单次 RECORD 会话稳定；但本轮没有单变量对照，不能排除音频加入本身
  或车机音频资源状态导致的拆链。最后一次尝试（08:25:37）第二次 RECORD 与控制通道关闭同毫秒，随后首个 CarWith 帧
  `CarLife 视频解密失败`，也可能是连续 8 轮快速重连后的 CarWith 状态残留，需用干净 CarWith 进程单独复测。
- **代码核对（本提交修复）：** 单次 RECORD 原先只匹配 `CHERY / Tiggo / 320.17.7`，奔驰不命中；自动连接在 ACL 回连时
  无条件把 `audioEnabledForSession` 置为 true，即使会话仍在运行、车主已选「仅视频」；音频拆链归因无论实际间隔都写成
  「~10s 看门狗形态」，且存活时间按整秒显示成 `0s`。现在分别登记 `Mercedes-Benz / MB_D-PP-3/4 / 320.17.7` 单次 RECORD、
  运行中会话沿用原音频选择，并保留真实拆链间隔。
- **验证边界：** 仅有 JVM 单元测试与 TCP 回环测试，**没有在 2023 S 级或任何车辆上验证**。仍需车主用干净 CarWith 进程
  分别复测：仅视频 60 s、启动时开启声音 60 s、会话中动态开启声音、车机蓝牙重连后的自动连接；重点确认不再出现
  「补发 RECORD 后立即拆链」，以及声音、视频、触控是否同时正常。

## 2026-11-13 v0.1.7-test.1 发布准备：证据边界

- **构建：** 基于 `main` @ `f4eb2af` 的发布准备分支，`versionName=0.1.7`；测试标签 `v0.1.7-test.1` 由用户后续推送，本次准备提交不打标签、不发布。
- **来自 PR 描述、本轮未复核原始日志的既有记录：** #45 的艾瑞泽 8 `0.1.6-debug`（2026-11-06 23:46–23:47）观察到返回车机后主音频归手机、屏幕流重建后 `RECORD` 完成、重进 3 秒内触控 +2；DiPlay 0.2.22 的 `/feedback` 由 500 恢复为 200；Pixel 5 Android 13 的两项 SDP 公告注册与恢复；Android 16 HyperOS 3 模拟器可安装启动。上述记录不属于 0.1.7 构建的复测。
- **本轮未新增设备或实车证据：** 没有在 DiPlay、WinPlay、macplay、艾瑞泽 8 上运行本构建，没有新增手机、接收端或车辆样本；通知使用权设置页未在 HyperOS 真机验证；Android 14+ 真锁屏低延迟只有模拟器与一次 USB 命令观察。
- **未验证：** 四接收端 T2 全矩阵；#48 的重连 Wi-Fi 交接与 iAP2 重新协商路径；#52 的断路器阈值；#53 的设置页回退；自动播放完整一轮、方向盘/焦点矩阵与车机麦克风上行。Issue #51（DiPlay 组合下 CarWith 不自动拉起、第二次连接黑屏、返回车机无反应）与 #26（瑞虎 8 无反应）仍开放。

结论强度：单元测试、lint 与构建通过只说明代码可编译、离线行为符合预期，不构成车辆兼容结论。

## 2026-11-10 重连修复：代码与离线测试边界

本轮只修改发送端状态机和诊断判定，没有新的手机、车机、接收端或车内实测样本，因此不新增或
改写任何车型兼容结论。改动覆盖两条失败路径：

1. Wi-Fi 交接：仅有 SSID 的端点不再按开放网络加入；完整凭据、目标实例与 SSID 均匹配的
   内存缓存、新鲜 ctrl 邀请和用户确认分别进入不同路径；蓝牙断开中止入网时结束旧阶段，
   AirPlay TCP 失败与配对认证失败分开记录。用户确认返回后重新检查连接轮次；不完整
   0x4301 保留 SSID 并降级为 `KNOWN_SSID`，不会因缺少安全类型/密码而丢弃可用目标。
2. iAP2 重新协商：普通蓝牙链路在 `NORMAL` 收到同一条已采纳 SYN 时幂等回放；不同序号或
   会话表的新 SYN 结束旧链路并保留终止原因，由上层有界重建。

第二轮复核还收紧了链路归属和日志边界：链路关闭通知携带 RFCOMM 观察，只有交付当前端点的
链路能取消入网/配对；当前网络名统一写成 redactor 可识别的 `WiFi "…"`；凭据缓存保留 SSID
首尾空格原值，避免把不同热点合并。

第三轮复核补上取消/替换路径的无条件交接释放，空端点也先识别艾瑞泽 8 指纹；无凭据回退不再
裁剪 SSID；当前 Wi-Fi 查询明确优先进程绑定网络，其次系统 active Wi-Fi，避免多网络时取错。

第四轮复核把断连检查与交接所有权获取合并到同一锁，已有具体诊断码不再被 AirPlay TCP 回退覆盖；
缓存凭据入网失败后会清除条目并回退到当前/手动路径。

第五轮复核继续收紧临界区：mDNS 缓存的轮次检查、写入和上报与 reset 同步；链路关闭的取消回调
在所有权锁内执行；拆卸完成时先允许新交接再发布 completion 结束。

第六轮复核补齐 0x4301 完整凭据缓存；取消状态检查与所有权回调合并；iAP2 NORMAL 的 SYN
幂等判断改为比较最后一次回显载荷，而不是首次采纳载荷。

第七轮复核让 ctrl-invite 在阻塞入网前取得交接所有权，晚到完整 0x4301 也刷新缓存；
mDNS 监听器创建时捕获代次；用户确认当前网络后只用已知目标 SSID，占位标签不再写回。

第八轮复核保留 ctrl-invite 绑定期间的同轮完整 0x4301，绑定使用已核验 Network；不完整
0x5703 也保留 SSID 降级；SYN|ACK 重放保留原 ACK；邀请绑定目标/网络；日志不再输出 SSID 原文。

第九轮复核让手动入网等待也能被晚到完整端点接替；Network 与 SSID 在同一次回调核验；
ctrl 邀请从入站本机地址反查实际网络；虚拟链路不因新 SYN 拆链；网络监听注册后复核所有权。

验证仅来自 JVM 合成帧/内存回环：standard 941 项、remote 24 项、logbot 28 项通过，Spotless、
standard lint 和 standard debug 构建通过。还没有小米 17、保时捷 ALPINE MIB2+ 或其他实车的
连续重连、热点重建、邀请/端点竞争与 iAP2 新协商验收记录；不能把本条目作为实车已解决的证据。
实车验收至少需要记录：目标手机与 HyperOS、CarWith/CarLife 版本、接收端型号/固件、完整连接与
两次重连时序、WLAN 当前网络与提示、蓝牙是否断开、AirPlay TCP/配对结果，以及脱敏日志。

## 样本与环境

- 手机：`2509FPN0BC`，HyperOS `OS4.0.4.0.XPBCNXM`，解锁且亮屏。
- CarWith `4.0.20-20260923`：APK SHA-256 `85ddab72dfed8cf532c6348aac1313c64373f42bf49915cee4d9e064e07c95b6`。
- 百度 CarLife 小米组件 `8.8.4`：APK SHA-256 `00df4aaacbbc5837f3a0ef17fc55dfabf038596dd27b652cfb23c9722770a994`。
- 静态检查使用 JADX `1.5.6` 与设备 `dumpsys package`；动态检查只调用 CarWith 导出的设置页，未更改蓝牙配对。

## 公开入口与限制

| 组件 | 证据 | 作用 |
| --- | --- | --- |
| `UCarScreenSettingsActivity` | Manifest `exported=true`；设备上可用显式 `am start` 打开 | 用户可进入 CarWith 的 CarLife 连接设置 |
| `CarLifeConnectActivity`、`CarLifeWirelessConnectActivity`、`CastingActivity` | Manifest `exported=false` | 只能由 CarWith 自身的 UI 流程启动 |
| `CarlifeAdbActivity` | Manifest `exported=true`；`onCreate()` 启动 `CarlinkService`，`startType=3` | 调试入口；已实测 10 秒投屏失败并清理 |
| `CarlinkService` | Manifest 要求 `miui.carlink.permission.START_CARLINKSERVICE`；设备声明为 `signature\|privileged` | 第三方 APK 不能直接启动正常服务 |
| `CarlifeConnService` | Manifest `exported=true`；`i()` 检查 Binder 调用 UID 对应包是否为 `com.baidu.carlife.xiaomi` 或 `com.baidu.carlife` | 第三方 APK 不能直接调用 `prepareCast()` |

JADX 中的用户路径为 `UCarScreenSettingsActivity` 的 `carlife_connect` 项进入 `CarLifeConnectActivity`，再选无线模式。热点、车辆热点、WLAN 直连的正常流程在启动前检查蓝牙连接及网络状态，之后由 CarWith 内部以 `startType=4` 启动服务。静态代码说明设计意图，不等于当前设备已建立投屏。

10 秒定时器也能从静态代码定位：`CarlifeAdbActivity.c()` 以 `startType=3` 启动 `CarlinkService`；该分支的回调调用 `z(null, 10)`，再由 `CarlinkStateMachine.g1(10)` 安排失败消息。`CarlifeConnService.prepareCast()` 收到有效 Surface 后才通知 `CarlinkService` 的投屏状态机，因此单纯启动七口监听不能代替这一步。

## 本次设备观察

通过导出的设置页依次选择 `CarLife连接 → 无线连接 → 热点连接`，页面显示“当前未连接任何车机蓝牙，前往蓝牙设置”。当时 `ss -ltn` 中没有 `7240/8240/9240/9241/9242/9340/9440` 监听；临时 UI XML 已删除。

用户随后确认 `Test-HU` 是用于模拟车机的 Android Pad（PA2353，Android 14）。只读 `dumpsys bluetooth_manager` 显示它已经与小米配对，但 10:36–10:42 间多次经典蓝牙 ACL 连接成功后约 5–13 秒以 `Local Terminated Connection` 断开。Pad 公布 `0x110A`（A2DP Source）、`0x1112`（HSP Audio Gateway）、`0x111F`（HFP Audio Gateway），没有公布 `0x110B`（A2DP Sink）或 `0x111E`（HFP）。UUID 含义依据 [AOSP BluetoothUuid](https://android.googlesource.com/platform/prebuilts/fullsdk/sources/+/refs/heads/androidx-leanback-release/android-35/android/bluetooth/BluetoothUuid.java)。它表现为普通 Android 设备的音频角色，不能靠配对自动建立车载音频连接。

Pad 前台运行 `dev.h3bridge.hu` 0.3.2，内置百度 CarLife 接收端 SDK。其 SDK 使用 `00001101` 的 RFCOMM 串口连接已配对小米；运行日志重复 `BluetoothDeviceDiscover connect device exception ... read ret: -1`。这是接收端主动连接手机的串口失败，不是视频或 CarPlay 握手失败。10:48 新增 debug 专用 `BtAnchorService`：两机各运行一个服务，以独立 UUID 建立空载 RFCOMM 连接。两端都记录 `RFCOMM anchor connected`，小米 `Test-HU` 的 ACL 变为 `BR/EDR:Y`；当时七个 CarLife 端口仍未监听。这个辅助服务只用于排查 Pad 模拟环境，不进入 release APK，也不作为真实车机验收证据。

10:55 用户通过 CarWith 的 WLAN 直连页面连接 Pad；七个 CarLife TCP 通道均与 Pad 的 `192.168.49.1` 建立连接，`CarlinkService`、`CarlifeConnService` 保持运行。`dumpsys display` 出现 CarWith 的 1280×720 虚拟显示。Pad 实际显示 CarWith 地图和音乐界面（含位置的截图仅留在 `/tmp`，不入仓）。Pad 接收端的脱敏指标显示：10:55:36 传输与协议建立，10:55:38 首帧；10:55:41–10:58:11 的 150 秒内解码帧数由 71 增至 3077，`OMX.qcom.video.decoder.avc` 保持 `RUNNING`、丢帧和解码错误均为 0。安全摘要保存于 `/tmp/mcarplay-0a-pad-evidence.json`。这证明一次正常 Pad 仿真流程能建立真实 CarWith 投屏；尚未完成阶段 0A 要求的 3 次冷启动/至少 2 次成功，也未证明 mcarplay 自己能读取视频。

CarLife `ConnectManager.AcceptThread` 收到同名通道的第二个客户端时会调用 `resetConnectManager()`。因此不能在 Pad 正在投屏时运行 `--attach` 探针，否则会破坏已建立的会话。10:55:41 的在线激活返回 `errno=10004`，同一日志标记 `mIgnoreActiviteFail=true`，且 Pad 随后持续出画；这次激活返回没有阻断当前视频，原因仍需按协议独立分析。

测试辅助链路由 debug APK 提供；`Test-HU` 必须先在两机系统蓝牙中完成配对。已安装且授予 `BLUETOOTH_CONNECT` 后，可复现或清理：

```bash
adb -s PAD_SERIAL shell am start-foreground-service \
  -n com.mcarplay.app/.debug.BtAnchorService \
  -a com.mcarplay.app.debug.BT_ANCHOR_SERVER
adb -s 192.0.2.10:37123 shell am start-foreground-service \
  -n com.mcarplay.app/.debug.BtAnchorService \
  -a com.mcarplay.app.debug.BT_ANCHOR_CLIENT --es peerName Test-HU
# 测试结束时，在两机分别运行：
adb -s PAD_SERIAL shell am stopservice \
  -n com.mcarplay.app/.debug.BtAnchorService
adb -s 192.0.2.10:37123 shell am stopservice \
  -n com.mcarplay.app/.debug.BtAnchorService
```

新增的探针命令：

```bash
.venv/bin/python tools/carlife_probe.py 192.0.2.10:37123 \
  --attach --seconds 35 --full --video \
  --save-h264 /tmp/mcarplay-carwith.h264
```

本次返回码为 `3`，提示七路监听均不存在；检查发生在启动 Activity 与建立 ADB 转发之前。未生成 H.264。探针成功返回还要求签名鉴权、AES 就绪，以及 SPS/PPS、IDR、至少 30 个普通帧、30 秒时间跨度且相邻时间戳间隔不超过 2 秒；最终仍需 `ffmpeg` 解码和画面变化验证。当前结果只证明没有可附着的 CarLife 会话，不能证明正常流程在配对车机后仍会失败。

APK 现默认附着已有 CarWith 会话：首页“设置”打开上述导出设置页，“自检”只等待七口，正式链路也不再自动启动 ADB 调试入口。构建和本地测试已通过；此改动没有提供新的投屏成功证据。

## 下一项实机验证

先保留本轮成功会话证据，再在受控断开 Pad 接收端后由 mcarplay 单独附着 CarLife 通道；若服务随 Pad 断开而停止，需让 mcarplay 实现等效的公开无线 HU 建链流程，不能同时作为第二客户端抢占通道。阶段 0A 还需 3 次冷启动/至少 2 次成功；阶段 0B 必须由 mcarplay 在 8240 获得 30 秒可解码、随页面变化的 H.264。模拟 Pad 的成功仍需真实车机复测。

## 副机 HU 模拟实现（2026-10-25）

**19:22 纠正：** 以下 `_EasyConn`/10930 实现属于亿连发现诊断，不能作为百度 CarLife 无线建链实现。首页已改名，具体源代码依据与本轮设备结果见文末。

APK 新增首页“副机 HU 模拟”，把无线发现链拆成五个可分别验收的状态：

1. `ExternalHuSdpBridge` 监听 CarWith 的 RFCOMM UUID；
2. `ExternalHuP2pCoordinator` 用 autonomous group 接口建组，只采用系统返回的真实名称、MAC、SSID 和本机 P2P IPv4；组和连接信息均确认组主后才就绪；
3. `EasyConnMdnsPublisher` 持有 `MulticastLock`，绑定该 P2P IPv4 并通过 JmDNS 发布 `_EasyConn._tcp.local.`；
4. `CarWithDiscoveryResponder` 只在同一地址监听 10930；
5. 收到 `0x70000010` 后返回 `0x70000011 {"status":"true"}`，状态才记为 `accepted`。

这一步解决的是 CarWith 的无线发现/建网入口，不是媒体桥接。单部手机的蓝牙适配器不能同时作为自己的 RFCOMM 对端，因此测试必须由 Pad 或另一台手机扮演 HU；该拓扑也不证明真实 CarPlay 车机兼容。当前尚未在设备上完成这一新入口的实际 CarWith 会话，10930 未收到请求前不得标记为通过。

本地验证新增 `CarWithDiscoveryResponderTest` 的 loopback 覆盖：完整请求返回 `0x70000011 {"status":"true"}`，错误命令和带载荷请求不标记成功，停止后可重新绑定 10930。全量 JVM 测试 308 项、CarLife 65 项通过，Spotless、lint 和 APK 构建通过；APK SHA-256 为 `2ea731c3693386c5d9d692ee25090645554f1b2b2f2114c41004b55dad188595`。

2026-10-25 12:03 再次尝试覆盖安装 Pad 失败，系统返回 `INSTALL_FAILED_ABORTED: User rejected permissions`；Pad 仍为 10:48 的旧版 APK。小米测试机 `192.0.2.10:37123` 离线，Pad 停在锁屏，因此本轮没有新增设备侧 SDP、P2P、mDNS 或 10930 证据，阶段 1A 仍未验收。

## 离线生命周期验证（2026-10-25）

本轮增加 P2P 就绪变化与异步清理测试、mDNS 注册/组播锁故障回滚测试，并扩展真实 loopback socket 验证。10930 停止时关闭未完成请求、清空成功状态，旧监听线程不能影响重启后的实例；网络变化或组主丢失时撤销 SDP 公告并回收发现服务。mDNS 发布与回收改在串行后台线程执行，P2P 移组等待系统回调或 2 秒超时后关闭通道。复用的已有 P2P 组不由本轮主动删除。

完整离线检查通过：`./gradlew --offline spotlessCheck :app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebug`，329 项 JVM 测试（CarLife 86 项），0 失败/0 跳过；Python 5 项通过，lint 0 error/0 warning。debug 专用蓝牙诊断服务增加 `android.permission.DUMP` 调用限制。最新 APK SHA-256 为 `f751bb700818947ab4cec80bb6b10b420fe8fe871da8cd8898da71e0952c2471`，Android Debug 签名校验通过。

本轮没有操作测试设备。mDNS 注册/组播锁与 P2P 清理使用注入的测试实现，不能证明无线多播可达或系统实际移组；socket 测试使用本机临时端口，不能证明设备上的固定 10930 可达。历史笔记对 RFCOMM 发起方及服务运行端描述不一致，设备恢复后须先核对该分工，再执行阶段 1A、0B 的验收。

## 协议分支纠正与 Pad 回归（2026-10-25 19:20–19:35）

本轮使用普通 shell 读取此前 JADX 1.5.6 的反编译结果；CarWith 与 CarLife APK 的 SHA-256 均与“样本与环境”一致。REA Android provider 因缺少 `REA_JADX_MCP_JAR` 返回 `capability_unavailable`，未产生新的 REA 分析证据，也未修改工具配置。

| 分支 | 静态依据 | 结论与边界 |
| --- | --- | --- |
| 亿连 | `net.easyconn.carman.sdk_communication.SDP.SdpBluetoothUtil.l()` 调用 `createRfcommSocketToServiceRecord(EBT_UUID)` 和 `connect()`；`BluetoothSdpConnectRunnable.run()` 调用该方法 | 该客户端主动连接 HU；现有 RFCOMM 监听、`_EasyConn` 与 10930 属于这一分支。 |
| 百度 CarLife | `BluetoothClient.ListenThread.run()` 调用 `listenUsingRfcommWithServiceRecord()` 和 `accept()`，UUID 为 `00001101-0000-1000-8000-00805F9B34FB` / `a45bc7e5-bb50-4949-9de1-f78299cf6d78` | SDK 内存在手机监听路径；`ConnectClient.startTcpListener()` 只在 `isCarLifeApp()` 且隐私同意时调用它，小米 Mix 的实际运行仍需设备核对。 |
| CarWith 公开 CarLife WLAN 入口 | `CarLifeWlanConnectActivity.j1()` 设置 `startType=4`、`carlife_wireless_type=Baidu_wlan` | 继续沿该用户流程验证阶段 0A/0B；不能用 EasyConn 应答替代百度流程。 |

百度 `BluetoothWirlessHelper` 使用 CarLife 命令帧和 protobuf：`MSG_WIRLESS_INFO_REQUEST/RESPONSE` 为 `0x100001/0x108002`，`TARGETINFO_REQUEST/RESPONSE` 为 `0x100004/0x108005`。这与亿连的 16 字节小端 JSON 帧不同。以上是静态观察，未观察到小米本轮执行这些消息。

Pad 已成功覆盖安装最新版。首次测试复现“只补授 Wi-Fi 权限后服务未启动”：回调错误地把本次结果表中不存在的、先前已授权的权限当作拒绝。改为检查系统当前授权后，19:32:37 仅 `NEARBY_WIFI_DEVICES` 返回 `true` 即自动启动前台服务，未第二次点击启动。

设备日志与网络状态确认：P2P group owner 建立，`p2p0` 为 `192.168.49.1/24`；公开 API 给出的本机 MAC 为隐私占位值，新状态为 `mac-redacted`，因此没有发布 mDNS/10930。19:29:18 和 19:34:31 两次点击停止后约 0.3 秒均收到“本轮 P2P 组已移除”，随后 IPv4 和前台服务消失。没有请求特权 MAC 权限，也没有把 ADB 读到的地址注入应用。

本轮构建、330 项 JVM 测试（CarLife 87 项）及 lint 通过，零失败/零跳过/零 lint warning；APK SHA-256 为 `cd774c62450ee91485ca26a820c5561c3a953bda63aecd52369e541d4f5c4618`。首页将辅助入口标为“亿连发现诊断”，应用标题/版本页脚使用 mcarplay 名称。小米旧 ADB 地址与 Bonjour 广告中的 45381 均返回连接拒绝，双设备协议和媒体验证尚未开始。

## 单机出流与旧判断修正（2026-10-25 19:41–20:27）

用户提供新无线调试端口后，小米恢复连接。19:47 的公开 WLAN 流程再次让 Pad 显示真实 CarWith 视频；本轮未启动 `BtAnchorService`，约 3 分钟解码 3516 帧、丢帧为 0。退出 Pad 接收端后约 0.15 秒七口及虚拟显示均消失，不能把这轮会话直接交给另一个消费者。探针现检查已有 `ESTAB` 通道，拒绝第二消费者。

### 真实握手差异

源码依据仍为前述哈希匹配的 JADX 样本。Pad 原厂接收 SDK 的 `receiver.d.a.a` 在收到 MD_INFO 后发送 HU_INFO 和 `2.0;<nonce>`，不使用旧的 `CarLife_1.0.0`。手机 `PrivateKeyManager.encryptContentProcess()` 的 2.0 分支绑定 `brand + model + sdk + nonce`。本轮还通过 REA/Hopper 观察手机 `libencryption.so`（SHA-256 `09f3b9dc61010b6720cbb0a3fd964b11c43ca5c31382d190dbe86a63254c612e`）：

- `getVerifyResult`，地址 `0x10f40`，Evidence `ev_5e3ac36335947dc1ff32d1ddacf05819345a98fe7f38d96649f9dd217805f253`；
- `std::string::insert` / MD5 构造与输出调用，Evidence `ev_631edc16f5bd2294b12c28bf771e8efc85dcbf0afd03d9586f875286f86e266b`、`ev_57c3fd816557aff175f855b4ae7c4646fa2d5110e9935096e1bc25ac7fec0643`；
- 小写十六进制输出，Evidence `ev_1e3b9402e26f9c7a30fad1a6f6ce1c1f0076a4df6a9a56ada279c9bcdbe15b69`。

该分支比较 `MD5("CARLIFE" + brand + model + sdk + nonce)`，不是 RSA 身份签名。Hopper 不能提供完整函数体范围，其伪代码属于静态重建；随后手机真实响应通过独立 Kotlin/Python 实现的校验，补充了运行时证据。mcarplay 每轮使用 128 位随机 nonce，不记录证明原文，不因校验失败降级或发送成功。

另一处阻塞是 `CarlifeStatisticsInfo` 的 proto2 必填字段：旧实现只有 1–4，缺少 5（connectCount）、6（connectSuccessCount）、7（connectTime），手机无法解析。现发送 1 次尝试、0 次成功、0 时长，未借用 Pad 的渠道凭据或认证身份。`FeatureConfigManager.configSyncDone()` 在 AES 就绪后才派发渠道准入，因此只能在手机证明通过后开始特性/RSA/AES 协商，再等待解密后的 `MD_AUTH_RESULT=true` 才初始化视频。原先把准入放在特性响应前会死锁。

### 已完成的运行验证

| 运行 | 结果 |
| --- | --- |
| 20:10 探针，单客户端 | 40 秒，780 包，20 IDR / 760 非 IDR，7,028,590 字节，SPS/PPS 完整，最大时间戳间隔 1 秒，退出码 0 |
| 20:13 探针，9340 点击应用列表 | 40 秒，437 包，11 IDR / 426 非 IDR，3,515,953 字节；解码画面从启动页变为 CarWith 应用列表，退出码 0 |
| 20:17 APK 内点击“自检” | 普通 Intent 启动 CarWith；1280×720，超过 43 秒 / 841 帧，14 个回环 ESTAB 端点（七对连接），无外部 HU 消费者 |
| 20:25 最新 APK 严格冷启动第 1 轮 | 强制结束 CarWith / CarLife 后，由应用按钮重启；超过 102 秒 / 2041 帧，未出现 10 秒失败 |

两份探针 H.264 均由 `ffprobe` 识别为 Baseline 1280×720，`ffmpeg -v error -i <file> -f null -` 完整解码无错误。Annex B 文件自身不保留传输层时间戳，其 `r_frame_rate` 不用于实际帧率或时长结论；40 秒来自通道时间戳与墙钟。原始流和含位置的截图仅存于 `/tmp`。APK 运行时 Pad 接收端关闭、两机蓝牙辅助服务均未运行，`dumpsys media_projection` 为 `null`。

**修正早期结论：** `CarlifeAdbActivity` 的类名不意味着 APK 要调用 ADB。它是已导出的普通 Activity；应用用标准 Intent 启动，并由 CarWith 自己检查开关、隐私同意和权限。修复握手后，编码器 Surface 及时建立，早期的 10 秒失败不再复现。默认策略已恢复为 `EXPORTED_ENTRY`，仍保留 `ATTACH_EXISTING` 供受控诊断。未启动非导出组件、未伪造 UID，也未使用系统授权或录屏替代视频。

最新版 APK SHA-256 `3e70adc9e0257aa22f26a75b7b01efa42d9700461da5fa7adaab7ed844250f4d`；338 项 JVM 测试（CarLife 95 项）、12 项 Python 测试及 lint 通过。严格 3 次冷启动、10 次启停和无线 CarPlay 接收端验收继续记录。用户已指定 DiPlay，已从其官方 v0.2.21 发布下载并安装到 Pad，SHA-256 `916c0708beb1022d4ea9678ff6a46dfb6d234f707837a2cbd80d615e8e2bb2e3`，APK 签名校验通过；安装本身不代表 CarPlay 已连通。

## 音频桥接修正与当前卡点（2026-10-25 22:10）

旧实现把 9240/9241/9242 的完整媒体帧交给 AES 解密；CarLife 组件源码和运行时都证明只有 12 字节头后的 body 需要解密。修正 `CarLifeSession.handleAudio()` 后，新会话不再出现连续 `MEDIA 音频解密失败`，并新增 `CarLifeAudioParserTest` 覆盖 Init/PCM/畸形帧。最新 APK SHA-256 `2a148f8308b610158f304f6802190b760d6bbb4db06aa226ff8c7712492f6c2f`；348 项 JVM 测试、lint 与构建通过。

当时正式 CarPlay + 开启声音的实测显示 AirPlay 音频通道已协商成功：AudioSender 选择 t102/media/48000Hz AAC-LC，存活 130 秒并写入车机记忆，但只发出 0 包。该观察窗口没有 `MEDIA 音频初始化` 或 `AUDIO: CarWith 原生 PCM 接入`，系统 RemoteSubmix 输入出现 `mute`。当时据此推测 `AppRecorder.AudioCapture` 未激活。**这一根因推断已由下一节持续 MEDIA 帧和小米混合音频源码修正；不能把该窗口的静音推广为原厂未发送音频。**

**下一步优先级：**

1. 用 DiPlay/真车进入 CarWith 的“应用投屏”或可触发 `AudioCapture.startAudioCapture(MediaProjection)` 的原厂流程，确认 9240 INIT/DATA 与 44.1kHz capture 出流；mcarplay 不能伪造投屏状态。
2. 等到 9240 有真实 PCM 后，验证 `CarLifeAudioBridge` 到 48kHz AirPlay 通路；需要实现 44.1k→48k 重采样，避免直接把 44.1k PCM 当 48k 发送。
3. 只有音频 INIT + PCM 连续入队 + 车机有声，才可标记阶段 3 的原生音频通过；`AudioRecordData[mute]` 或零包不算成功。

## 小米原生音乐音频打通（2026-10-25 23:51–10-26 00:07）

23:51 复查时，原 APK 正持续报告 `MEDIA 音频解密失败`，同时视频仍约 20fps。原厂 `com.baidu.carlife.xiaomi` 8.8.4 APK 的 SHA-256 为 `00df4aaacbbc5837f3a0ef17fc55dfabf038596dd27b652cfb23c9722770a994`。本轮使用已有 JADX 输出核对以下静态路径；REA Android provider 缺少 `REA_JADX_MCP_JAR`，因此本轮这些源码观察来自本地 JADX，不标为新增 REA Evidence。

- `RemoteMediaAudioProcessor.onReceiveMediaData()` 调用 `CarLifeAudioManager.onReceiveMedia()`，再到 `PcmHoldHelper.onWriteAudioPcm()`。
- `PcmHoldHelper.sendMusicInitialParameterPackage()` 通过 `PCMPackageHead.setMusicAudioTrackParameter()` 加密 INIT body；`sendMusicPCMData()` 则直接复制 PCM body，没有 AES。12 字节头始终明文。
- `NaviAudioManager.write()` 仍显式加密 TTS body，因此明文规则仅用于小米组件的 MEDIA_DATA；解密失败不会重试明文。
- `EncryptSetupManager.exec()` 由手机发 MD_RSA_REQUEST、HU 回公钥，手机回加密种子，HU ACK 后手机 READY。现有握手方向正确，无需主动发送 MD 请求。MD_INFO 的 sdk 字段实际为 `29`，与内部 `sdk.build.xiaomi` 不同；音频规则依据本会话明确使用的小米组件选择。

实现补齐：每个音频通道独立保存格式；PCM 携带采样率/声道数；有状态整数时钟的线性重采样把 44.1kHz 双声道转换为 48kHz，单声道复制为双声道；外部音频发送器按 1024 样本组织 AAC 帧，初始化编码器后编码并按样本时钟发送 RTP。队列有界，停止时可唤醒等待线程。TTS/VOICE 已有提示优先选择，真实提示打断与恢复尚待验收；线性重采样的音质尚未进行频响测量。

实测时间均为北京时间。00:00:46.682 收到 `MEDIA 音频初始化 44100Hz 2ch 16bit`，随后 `原生 PCM 接入 #1 ... nonzero=true dropped=0`。DiPlay 随即完成 AAC 解密、解码并写入扬声器 AudioTrack。用户明确确认“能听到，音调和速度正常”。至 00:07:23.277（约 6 分 36 秒），DiPlay `outputBuffersTotal=18538`、`totalWrittenFrames=18982912`、`playbackHeadFrames=18968515`，`dropped=0`、`underruns=+0`、`writeErrors=0`、`rebuffers=0`；观察到的认证失败为 0，视频约 20fps、recoveries=0。自然换曲后仍继续出声。本轮尚未完成完整 10 分钟或暂停恢复专项；按用户要求收尾。

稳定性观察构建 SHA-256 为 `94ae9756b71327a3cd991c4c9c007c41194a52e0d0acf4c29c8167c11d133dab`。最终构建另修正原生音频无需录屏授权的提示/启动分支，并为会话中补启声音补发 RECORD；SHA-256 为 `5f47a15ca07e33bb05b2479432655380c7eacb6afba6455a377e0a51477bd099`。362 项 JVM 测试、12 项 Python 测试、格式检查、lint 和构建通过。后续仍需导航提示、暂停恢复、10 分钟专项和真实车机验收。

最终构建已覆盖安装到小米。安装后的自动重连遇到 DiPlay 旧会话 `pair-verify M2 缺少 publicKey`；重启 DiPlay 后重新出视频。新版音频行显示“使用 CarWith 原生声音 · 无需额外录屏授权”，点击“开启”后显示“已开启”，未弹出录屏授权；48kHz AAC-LC SETUP 和补发 RECORD 均成功。这次重连只作安装冒烟检查，不与前轮时长合并计算稳定性。

## 意外退出排查与心跳修复（2026-10-26）

覆盖安装前保存手机 crash buffer、`dumpsys activity exit-info com.mcarplay.app`、应用日志、DropBox 与 Pad 对应记录；原始记录包含设备信息，仅留在本机临时目录，不纳入源码包。

- 小米仍为 `2509FPN0BC / OS4.0.4.0.XPBCNXM`，CarWith `4.0.20-20260923`、CarLife `8.8.4`，接收端为 `PA2353 / Android 14 / DiPlay 0.2.21`。
- 手机 crash buffer 反复出现 `FATAL EXCEPTION: carlife-video-heartbeat`，堆栈均为停止时 `Thread.sleep()` 抛出的 `InterruptedException`。原全局未捕获处理器吞掉异常，因此 FATAL 日志不等于进程实际退出；00:08 后同一手机进程持续存活，系统退出记录未显示对应的崩溃或 ANR，DropBox 没有本应用崩溃条目。
- Pad 的 00:24:44 退出记录明确为 `LOW_MEMORY`，描述 `single-cleaner`，PSS 206MB、RSS 347MB。这是接收端被系统清理的证据，不能归因于手机 APK 崩溃，也不足以定位 DiPlay 内存泄漏。
- 00:38:10 手机隧道和事件连接收到 `Connection reset`，接着视频 `Broken pipe`；Pad 00:38:11 仍输出约 20fps 视频统计，随后记录 `shutdown reason=DiPlay disconnect terminateProcess=false` 并释放无线栈。此时没有接收端崩溃记录；仅凭现有时序无法确定最初的断开触发原因，不能把之前的低内存事件直接套用到这次拆链。
- 原视频结束回调没有停止 CarLife 源，CarWith 在断开后仍继续生成帧。本轮补齐本轮源、所有权和原生音频桥清理，并以视频发送器身份隔离旧轮回调，避免影响新连接。

心跳现在捕获预期中断、恢复中断标志并正常返回。新增 `CarLifeSessionTest` 直接驱动实际心跳线程：连续 20 次在睡眠中停止不进入未捕获处理器，且停止后晚启动的线程立即结束。全量 364 项 JVM 测试、格式检查、standard debug lint 与构建通过。

修复版（含 mcarplay 品牌与 Mi 风格新图标）SHA-256 为 `c8eb9511c0220f6cce8bc4437f7335ba24ddd0fa9cfdb1e28fc9a46e3f72b14d`，00:49 覆盖安装成功，用户自行接受新版免责声明后完成以下回归：

1. 00:53:14 起向 DiPlay 发送真实 CarWith 视频，1920×1140、约 20fps。00:54:49 有意通过 `am force-stop com.shihab.diplay` 关闭接收端，模拟接收端进程丢失，不计为自然崩溃。
2. 手机 00:54:49.115 收到视频连接重置，00:54:49.118 已记录七路连接关闭，随后恢复蓝牙探测。继续观察 10 秒，没有新增 CarLife 视频帧，旧实现断开后持续出流的问题未复现。
3. 重新打开 DiPlay 后，00:55:11.253 再次收到首帧。00:56:13 在手机应用内点击并确认断开，七路通道正常关闭，保活服务停止。
4. 00:56:24.778 再次出画，至 00:57:31 已收到 1321 帧，界面显示约 20fps。安装后的同一手机进程持续存活，按该进程过滤的 crash buffer 为 0 行，未新增心跳 FATAL。

本轮仅覆盖安装冒烟、接收端丢失清理和重连、应用内手动断开后重连；没有重做音乐听感、导航提示或完整 10 分钟专项，不代表真实车机稳定性验收完成。364 项 JVM 测试、12 项 Python 测试、Spotless、standard debug/release lint 与 standard debug/release、remote debug 构建通过。

## 同局域网连接失败与失效网络绑定（2026-10-26 晚间）

本轮为用户授权的无线 ADB 排查。手机为 `2509FPN0BC / OS4.0.4.0.XPBCNXM / Android 17 (SDK 37)`，CarWith `4.0.20-20260923`、小米 CarLife 已更新到 `8.8.5 (274)`。已安装 mcarplay `standard/release 0.1.1 (1010000)`，APK SHA-256 为 `e456b0f17a653c538abb38bc32ae7d2186b8ba669775be6a0be02932bec0c894`。接收端为 `PA2353 / Android 14 / DiPlay 0.2.21`，使用 `Existing Wi-Fi / Same LAN`；两端实际连接同一路由器。原始双端日志和报告仅保存在本机私有临时目录，不入仓、不上传。

1. 手机历史自检曾收到真实 CarWith 视频，报告中最近两轮为 12 / 98 帧；不能因此推断正式 CarPlay 链路也已经出画。
2. 23:28:45 手机获得应用专属网络句柄 `111`；23:28:46 TCP 接通，随后 pair-setup、pair-verify、SETUP 和主屏流协商成功，23:28:47 RECORD 成功。接收端声明主屏 `2800×1840@30`。
3. RECORD 后应用请求 CarWith 公开入口，但本机 `7240` 连续返回 `ECONNREFUSED`，七路连接未建立，源视频和已发送视频均为 0。23:28:53 会话结束。现有证据仅定位到原厂监听未就绪，尚不足以归因于 CarLife 8.8.5 更新、屏幕分辨率或某个原厂权限。
4. 23:29 起手机反复认定“网络已在位”而跳过入网；实际所有新 TCP 均报 `ENONET`。报告 `network.active=WIFI validated=true`、`network.bound=unknown`，系统网络列表仅有当前 Wi-Fi `112`，原句柄 `111` 已不存在。DiPlay 同期蓝牙鉴权成功、已发送启动请求，但等待首个 TCP 超时。本轮两端退出记录未提供对应崩溃证据。
5. 源码的 `AtomicReference.compareAndSet(network, null)` 按引用而非网络值匹配，可能漏掉来自另一 `Network` 实例的断开通知；读取当前绑定也从未检查系统是否仍认识该句柄。Android 明确说明绑定网络失效后，新套接字也会继续失败，必须清除绑定：[bindProcessToNetwork](https://developer.android.com/reference/android/net/ConnectivityManager#bindProcessToNetwork(android.net.Network))。
6. 同局域网捷径通过同步 `getNetworkCapabilities()` 读取 SSID，但该 API 会脱敏位置相关字段。临时授予前台位置权限的对照没有恢复连接；正确方式还需要带 `FLAG_INCLUDE_LOCATION_INFO` 的网络回调。参考 [NetworkCallback](https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback#FLAG_INCLUDE_LOCATION_INFO)。对照结束已撤回精确/大致位置权限，并恢复原权限标志。

修复将请求所有权、绑定、失效清理集中到同一同步状态机；按网络值匹配断开事件，拒绝旧请求回调，绑定失败不报成功，系统已失效的网络不再复用。SSID 改由被动回调读取；用户手动连接时可明确确认接收端处于当前同局域网，从而不依赖位置权限核对 SSID，不自动把任意 Wi-Fi 当作目标网络。

新增 6 项网络生命周期回归，覆盖同值不同实例断开、漏通知失效、旧请求污染、绑定失败、其他网络断开及注销后晚回调。全量 455 项 JVM 测试、Spotless、standard debug lint/构建通过。修复版尚未正式签名覆盖安装；CarWith 首帧、接收端显示/音频/触控与重连仍待验证，不将离线通过记作连接恢复或实车验收。

## RECORD 后 7240 未监听的根因（2026-10-27）

复查 2026-10-26 23:28 的失败轮次（环境同上一节：`2509FPN0BC / OS4.0.4.0.XPBCNXM / SDK 37`，CarWith `4.0.20-20260923`，CarLife `8.8.5`，mcarplay `standard/release 0.1.1`）。手机 main 缓冲已轮转，以下来自 events 缓冲与 app-ops，原始记录不入仓。

1. 23:26:12、23:26:16 mcarplay `MainActivity` 在前台时请求入口：events 有 `wm_create_activity … CarlifeAdbActivity`，随后 `CarlinkService` 以 `PROC_STATE_TOP` 启动，入口有效。
2. 23:28:11 起应用打开系统 WLAN 设置，前台依次为设置 `SubSettings` 和网络请求对话框；23:28:46 对话框关闭后前台回到设置而非 mcarplay，直到 23:29:45。
3. 23:28:47 RECORD 后应用请求入口，但 23:28:40–23:29:45 之间没有任何 `CarlifeAdbActivity` 创建，也没有 `CarlinkService` 启动；`7240` 因此持续 `ECONNREFUSED`。CarWith 没有收到启动请求，不是原厂监听自身异常，与 CarLife 8.8.5 更新、分辨率无关。
4. `cmd appops get com.mcarplay.app 10021` 显示 MIUI「后台弹出界面」为 `ignore`，最近一次拒绝约在 23:49。该字段只保留最后一次拒绝，23:28 的拒绝已被覆盖；但足以证明系统正在静默拒绝本应用的后台界面启动，即使已授予 `SYSTEM_ALERT_WINDOW`。`startActivity()` 被拒时不抛异常，原日志因此仍写“已请求”。
5. 附带观察：空闲的 `CarlinkService` 在 `ACTIVITY_STARTER` 启动约 40 秒后自行 `STOP_SERVICE`（23:25:37、23:27:05），提前打开入口需考虑这个时限。

修复：请求入口时记录应用是否位于前台（`IMPORTANCE_FOREGROUND`）；若在后台发起且七口等待超时，日志与报告给出新诊断码 `CARWITH_ENTRY_BLOCKED`，提示允许「后台弹出界面」或保持前台后重连。原因仍作为推断呈现，不伪装成已确认的系统拒绝。459 项 JVM 测试、Spotless、standard debug lint 与构建通过；尚未在设备上授予该权限复测，修复版亦未安装。

后续修复（同日）：用户点「启动连接」时应用必在前台，此时即打开 CarWith 入口并完成 CarLife 握手（预热），帧在 RECORD 前丢弃；RECORD 后直接接入该会话，不再在后台打开入口。接入点由 `CarLifeJoinGate` 丢帧到下一个 IDR，IDR 未内联 SPS/PPS 时补上解析器缓存的参数集，并请求一次关键帧。每轮配对起步的退役只停已接入上一轮推流的源，预热源保留；用户断开时一并停止。上车自动连接（后台）及推流结束后的重连仍走 RECORD 后请求入口的旧路径，可能报 `CARWITH_ENTRY_BLOCKED`。463 项 JVM 测试、Spotless、standard debug lint 与构建通过；未安装到设备，预热期 CarWith 界面弹出是否干扰系统 WLAN 加入确认框、接入后首帧与音频仍需实机验证。

**预热撤回（同日 00:39–00:47 实测）：** debug 构建 `0.1.2-debug`（SHA-256 `ee60c689400e1859c3de6e2efaad80fda6be233a2634f3ccda3542586328d19e`）全新安装，「后台弹出界面」保持拒绝，DiPlay `0.2.21` 同局域网模式。00:41:27.975 点「启动连接」时前台打开入口成功，15ms 内七口连通，握手与视频（1920×1140、约 20fps）正常；CarWith/高德界面在虚拟屏 21/22，未遮挡主屏。但 CarWith 投屏期间（`wifi_p2p_carlife_connect`）系统 Wi‑Fi 扫描全部 `Scan aborted (reason -7)`，含 `cmd wifi start-scan`；系统入网选择框无网络可选，应用 5 秒后重发请求又撤销了该框（提示“该应用已取消选择设备的请求”），00:42:52 入网失败，未到 RECORD。00:46:14 停止 CarWith 后，00:46:16 起扫描立即恢复。更早 00:38:40 起的扫描失败也与当时的 CarWith 会话重叠；但 00:17–00:30 CarlinkService 运行期间扫描正常，具体触发条件（服务运行还是实际投屏）尚未区分。

结论：入网必须在 CarWith 投屏之前完成，不能在前台预热。已撤回预热，恢复 RECORD 后打开入口；保留 `CarLifeJoinGate` 与旧轮回调隔离。连接前若读取到 MIUI op 10021 为拒绝，首页提示并提供直达权限页的按钮，用户也可选择仍然连接。另记一个独立问题：扫描不可用时“首窗 5 秒重发”会撤销系统选择框，用户来不及选择，入网逻辑尚未修改。

**更正：扫描失败的根因是 mcarplay 自己的 Wi‑Fi 低延迟锁（同日 00:52–01:07）。** 上文“CarWith 投屏导致扫描失败”的结论有混杂：当时停止 CarWith 的同时也断开了 mcarplay。后续对照：

1. 授权提示正常出现，用户经直达入口把「后台弹出界面」设为允许；这一轮未预热，仍卡在入网。
2. 蓝牙连上 `wangpad` 后，CarWith 因 10-25 测试保存的 CarLife 记录自行 `startAutoConnect`（`wifi_p2p_carlife_connect`）；用户删除该记录及另一条 CarLife 记录后不再自启。但 00:52:59–00:54:37 CarWith 已停、mcarplay 仍在连接时扫描依旧全部失败。
3. 每 5 秒一次的 `cmd wifi start-scan` 对照：mcarplay 空闲时 60 次中 58 次成功；01:03:43 点「启动连接」后 01:03:44 起连续失败，早于蓝牙连入（01:04:11）和入网请求（01:04:12）。
4. `dumpsys wifi` 显示 `CarPlayService` 持有 `WIFI_MODE_FULL_LOW_LATENCY`（`CarPlaySender:wifi`，uid 10392 `isFg=true`）。mcarplay 在前台时扫描失败（01:06:40），按 Home 后 `isFg=false`，01:06:49、01:06:54、01:06:59 扫描立即成功。低延迟模式只在持锁应用前台时生效；系统入网选择框浮在 mcarplay 之上，本应用仍算前台。10-26 23:28 那轮应用在系统 WLAN 设置之后，因此能正常扫描、入网。

修复：低延迟锁移出保活服务的启动流程，改为视频发送端启动（入网之后）才持有，推流结束、每轮退役和服务销毁时释放。代价是配对/SETUP 期间不再持有该锁。预热的撤回原本基于错误归因；授权「后台弹出界面」后 RECORD 后打开入口的路径可用，暂不恢复预热。

**修复后复测（同日 01:10）：** 构建 SHA-256 前缀 `8d8445986ef1036e`，「后台弹出界面」已允许，CarWith 的 `wangpad` 等 CarLife 记录已删除，接收端 DiPlay `0.2.21` 同局域网。01:10:31 发出入网请求，选择框可正常选择网络；首窗 5 秒重发又弹出一次框，01:10:40.201 入网成功。01:10:40.771 RECORD 完成，01:10:40.784 `CarlifeAdbActivity` 创建；当时 mcarplay 在前台，故本轮未验证后台启动入口。7240 首次尝试未就绪，01:10:41.191 七路连通，01:10:41.797 首个关键帧发出（1920×1140，约 20fps）。01:10:50 起车机触摸事件到达，01:10:53 原生 MEDIA PCM 44.1kHz→48kHz 接入（nonzero=true、dropped=0）。用户确认连接成功。尚未覆盖：后台打开入口、推流期间低延迟锁对稳定性的长时影响、重连、真实车机。

**后台打开入口复测（同日 01:24–01:25）：** 构建 SHA-256 前缀 `279b953032143712`（另含“系统选择框在等用户时不按 5 秒首窗撤回”）。测前用 `cmd wifi network-requests-remove-user-approved-access-points com.mcarplay.app` 清除系统对本应用入网的记忆授权。用户点「启动连接」后于 01:25:00 回到桌面；01:25:01 系统选择框出现在桌面之上，01:25:05 用户选择，01:25:05.878 入网。01:25:06.592 RECORD 完成，应用日志标记“当前不在前台”；01:25:06.604 `CarlifeAdbActivity` 仍被创建，01:25:07.027 七路连通，01:25:07.342 首个关键帧发出。这证明允许「后台弹出界面」后，应用在后台时也能打开 CarWith 入口。另：上一轮（01:17）系统记住授权后不再弹选择框，3 秒入网。本轮用户在请求发出前已离开应用、且约 4 秒内完成选择，“等待选择框”逻辑未被触发，仍待首次入网且停留超过 5 秒的场景验证。467 项 JVM 测试、Spotless、standard debug lint 与构建通过。

**选择框保持复测（同日 01:31–01:32）：** 清除系统入网记忆授权后，用户停留在 mcarplay 内点「启动连接」。01:31:51.724 系统选择框出现；01:31:56.717 应用记录“系统选择框正等待用户选择——继续等待，不撤回重发”，未再撤回框。期间系统扫描正常（01:31:53、01:32:13 成功）。DiPlay 01:32:23.376 记录 `first TCP timeout`（自 01:31:51 起约 30 秒）后断开蓝牙重建；手机 01:32:21 收到链路断开，结束本轮并撤回请求，框于 01:32:24.966 关闭。下一轮 01:32:29 再弹框，01:32:37 用户选择后入网并 RECORD 成功。结论：5 秒首窗不再撤掉等待中的选择框；框的最长停留受接收端约 30 秒的首 TCP 超时限制（真车预算更短），超过即本轮作废。

## WinPlay 1.2.4 蓝牙交接触发自动断开（2026-10-27）

本轮来自用户提供的脱敏日志和开关对照，接收端为 Windows 上的 WinPlay `V1.2.4`。本轮未提供手机型号、HyperOS、CarWith、CarLife、Windows 版本及 APK 校验值，不能沿用上一轮 DiPlay 环境或作为完整兼容性验收。

1. 初次日志中 AirPlay pair-setup / pair-verify 成功，但会话 SETUP 返回 403；mcarplay 仍使用占位蓝牙 MAC，Shizuku 未运行。WinPlay V1.2.4 的 `run.ts` 按所选手机蓝牙地址过滤，`cpStack.ts` 在 SETUP 的 `deviceID` 不匹配时返回 403。按真实蓝牙身份路径复测后，Shizuku 显示就绪并进入视频发送。
2. 11:00:36.410 已发送第一个关键帧（18399B），11:00:38.705 原生源累计 41 帧、1920×1140；11:00:38.733 发送第 41 帧关键帧，随后约 0.23 秒关闭七路、iAP 隧道、事件通道、蓝牙组件和保活服务。此前 feedback 持续返回 200、timing 和视频 keepAlive 正常；粘贴片段没有先于收尾的网络写入失败证据。发送成功不等于接收端已完成解码。
3. 末尾的「已手动断开」来自 `SessionController.disconnect()` 的统一文案；用户确认没有点击取消/断开。关闭「设置 → 显示 → 上车自动连接」后，用户确认可以连接。该开关也控制 ACL 断开自动收尾，开关对照将问题定位到这条自动路径。
4. 源码调用链为 `CarBluetoothReceiver` 收到目标设备 `ACL_DISCONNECTED` → `CarPlayService.ACTION_AUTO_STOP_SESSION` → `SessionController.disconnect()`。原路径不检查仍在运行的 Wi-Fi 视频，并把诊断写成 `USER_STOP`。WinPlay V1.2.4 在网络 iAP 的 MFi 认证通过后关闭旧配件并结束原生蓝牙桥接：[`run.ts`（标签 V1.2.4）](https://github.com/Roylyl/WinPlay/blob/V1.2.4/src/engine/run.ts#L81-L93)。这一正常蓝牙交接可触发上述误停；尚无完整双端日志给出该次 ACL 事件的精确时刻。

修复：自动收尾命令执行时，若当前 Wi-Fi 视频发送端已启动则保留会话，首帧尚未到达也同样保护；媒体通道继续按既有结束流程清理。视频未启动时仍自动收尾，诊断使用 `BT_LINK_CLOSED`，最终提示区分自动与手动。新增实际 TCP 回环回归，模拟首帧前和首帧后的蓝牙释放，验证后续帧仍能传输；同时覆盖重复 ACL 命令、发送端停止后和没有发送端时的自动结束分支。修复包尚未在用户设备复测，音频、触控及长时稳定性未由本轮日志确认；临时规避为关闭「上车自动连接」后手动启动。

离线验证：新增 2 项服务生命周期回归，全量 475 项 JVM 测试、Spotless、standard debug lint 与 standard debug 构建通过（`--offline`）。本轮没有修改 Python 工具，未重复运行其测试。

## WinPlay 无声的两处原因与 WinPlay / DiPlay 出声复测（2026-10-27 18:26–19:24）

本轮日志来自 remote 调试桥（NAS 上的 `cardeck-bridge`，设备日志 `3c88630b.jsonl`），只在本机临时目录阅读，未纳入仓库。手机环境由新增的 `ENV:` 行自动上报（19:22:41，remote 包 SHA-256 `c6f099b01cdd84eefe2cec591a0f6a808edcdd014498fbd46648fe03746f8006`）：Xiaomi `2509FPN0BC`，Android 17（SDK 37），HyperOS `OS4.0`（ROM `OS4.0.4.0.XPBCNXM`），CarWith `4.0.20-20260923`（104000020），小米 CarLife `8.8.5`（274）。WinPlay 复测早于这一行约 27 分钟、使用上一版 remote 包（`daf5a9428ed20b968d794cce880987754a397d220ba7e563245514aeeeb42ec2`），同一台手机；期间未观察到 CarWith/CarLife 升级，但该时刻的版本并非由日志直接记录。WinPlay 由兼容规则识别为 `winplay.1.2.4`，Windows 版本未记录；DiPlay 运行在 macOS 主机上，其版本号未在日志中记录。

1. **第二次会话（18:36）被自动启动覆盖为「仅推视频」。** 18:36:01.909 用户选择开启声音；18:36:02.047 蓝牙 ACL 触发 `ACTION_AUTO_START_SESSION`，`CarPlayService` 以 `!CarLifeLauncher.isAvailable(app) && acquireProjectionSilently()` 重写 `audioEnabledForSession`，CarWith 可用时恒为 false，18:36:03.298 记录「本次连接未开启车机侧声音」。原生音频不需要投屏授权，已改为 `isAvailable || acquireProjectionSilently()`。
2. **第一次会话（18:26–18:35）协商成功但 0 包。** t102/media/48kHz AAC-LC SETUP 与补发 RECORD 成功，WinPlay 持续回报 `type=102 sampleRate=48000`，约 9 分钟内没有 `MEDIA 音频初始化`/`原生 PCM 接入`，结束时 `共发 0 包`。用户确认期间在播放。旧 `CarLifeAudioParser` 对无有效 INIT 的 PCM、非法 INIT 字段和未知 kind 一律静默返回，日志无法区分「CarWith 未发送」与「发送后被丢弃」，**该次根因未确定**。已在 `CarLifeSession.handleAudio()` 增加每通道每种 kind 的首帧记录、未解析帧计数（首次与每 2000 次）及 INIT 字段摘要。
3. **WinPlay 复测（18:55，修复包）：** 18:55:32.034 协商 t102/media/48kHz AAC-LC；18:55:40.097 首次收到 MEDIA `kind=0x30001`（16B），随即 `MEDIA 音频初始化 44100Hz 2ch 16bit`，40.106 首次收到 `kind=0x30006`（7056B），40.114 `原生 PCM 接入 #1 nonzero=true dropped=0`；18:56:02 累计 1032 包、552KB，无「未解析」行。用户确认画面与声音正常。
4. **DiPlay 复测（19:23，ENV 包）：** 19:23:13.688 协商同一档位；CarWith 返回 `VIDEO_INIT_DONE 1920x1080@30`（请求 1920×1260）；19:23:18.638 收到 MEDIA INIT 44.1kHz/2ch/16bit 与首个 DATA，19:23:43 累计 1180 包、631KB。用户确认画面与声音正常。

两次复测 INIT 均在七路握手后数秒内到达并先于 DATA，未出现静默丢帧。观察窗口均不足 1 分钟（以日志统计行计），没有覆盖暂停/恢复、导航提示、触控和重连；**不满足 `CHANGELOG.md` 中 WinPlay 1.2.4 发布门槛（10 分钟、触控、断开重连），门槛继续有效。**

离线验证：新增 3 项 JVM 测试，全量 543 项、Spotless、standard debug lint、remote debug lint 与构建通过。

## WinPlay 1.2.5 长时观察（2026-10-27 约 19:28–19:53）

接收端版本 WinPlay `1.2.5`（x64）由用户事后提供的「关于」页截图确认，页面同时显示「当前已是最新版本」、状态为未连接；截图晚于本轮测试，按同一安装记录。日志不记录 WinPlay 版本，兼容策略行中的 `winplay.1.2.4` 只是规则名。本轮连接建立早于日志观察窗口起点；事后补读完整日志，19:27:51 的 iAP2 `0x1d01` 自报 `WinPlay/Roylyl` 固件 `1.2.5`，与截图一致。同日 18:26–18:55 的 WinPlay 会话自报固件 `1.2.4`，前文 WinPlay 无声与复测两节对应的是 1.2.4。手机与组件版本同上一节 `ENV:` 行（remote 包 `c6f099b0…`）。一开始曾把本轮误判为 19:23 DiPlay 会话的延续；按音频包计数反推（19:30:21 累计 6820 包，约 47 包/秒）可知音频流约在 19:28 才启动，是一次新会话。

- **声音：** 19:30:21 至 19:53:22 每 30 秒稳定新增约 1407 包（≈48000/1024 包/秒），19:53:22 累计 71488 包、38257KB，观察结束时仍在推流；19:51 RTP 序号从 65535 回绕到 0，属正常 16 位回绕。全程没有「音频帧未解析」。
- **导航语音：** 19:30:19 首次收到 TTS `kind=0x40001`（16B）、`TTS 音频初始化 16000Hz 1ch 16bit` 与 `kind=0x40003` 数据；19:30–19:31 观察到多轮初始化/数据/停止（`0x40002`）。音乐与提示分走 9240/9241。
- **触控：** 19:28:50–19:47:33 记录多次 `EVENT: 触摸` 按下/抬起。
- **画面：** 用户确认正常；本窗口筛选未统计视频帧。

结论：WinPlay 1.2.5 上画面、声音、导航提示和触控均到达接收端，会话至少持续约 25 分钟未断开。**本轮没有执行断开后重连**；且 `CHANGELOG.md` 的发布门槛写明 WinPlay 1.2.4，1.2.5 结果能否替代由维护者决定，门槛暂不改动。**同日维护者决定将门槛改为 WinPlay 1.2.5**（截图显示其为当前最新版本）；本轮已观察到画面、声音和触控并持续约 25 分钟；仍缺断开后重连一次，「上车自动连接」与两个兜底开关的状态也未从日志确认。

## WinPlay 1.2.5 断开与重连（2026-10-27 20:23–20:26）

同一台手机、同一组件版本（20:18:59 `ENV:` 行与上一节一致）。接收端 WinPlay 1.2.5 运行在 Windows 主机 `DESKTOP-…`，与手机同处家庭 Wi-Fi（接收端地址为局域网私有地址），兼容策略识别为 `winplay.unverified-firmware`（`bluetooth=KEEP_DURING_BRINGUP`），即策略尚未把 1.2.5 列为已核对固件；视频运行时的蓝牙丢失保护使会话不受影响。之后核对 WinPlay `13ccb04` 源码与本轮日志，已把固件 `1.2.5` 登记为与 1.2.4 相同的网络交接画像（`winplay.1.2.5.network-handoff`），该新规则本身尚未在实机上复测。每次会话均由「上车自动启动」拉起，RECORD 后约 3–5 秒 WinPlay 释放蓝牙，日志为「兼容策略保留已接入的网络会话」。

| 开始 | 触发 | 结果 | 结束 |
|---|---|---|---|
| 20:23:07 | 蓝牙自动启动 | 出画面，蓝牙释放后会话保留 | 20:23:23 用户手动断开手机网络（`Software caused connection abort`、`sendto EPERM`） |
| 20:23:24 | 断网后约 1 秒自动重连 | 出画面，持续约 87 秒 | 20:24:53 用户点断开 |
| 20:25:12 | 手动断开后蓝牙自动重连 | 出画面 | 20:25:19 用户点断开 |
| 20:25:26 | 自动重连 | 出画面 | 20:25:32 用户手动断开 Wi-Fi（「绑定的 WiFi 网络已断开」） |
| 20:25:50 | 断网后自动重连 | 出画面；20:25:56 MEDIA INIT 44.1kHz/2ch/16bit 与 PCM，推出 278 包 | 20:26:03 用户点断开 |

两次网络中断由用户确认为手动操作，用于验证断网后的恢复。前四次会话 `共发 0 包` 与 CarWith 当时未播放一致（只有播放时才出现 MEDIA 帧）；声音在重连后的第五次会话得到确认。

门槛对照（`CHANGELOG.md` WinPlay 1.2.5 清单）：手机发起连接、画面/触控/声音到达、蓝牙释放后会话持续 10 分钟以上（上节约 25 分钟）、断开后重连、「上车自动连接」开启——均有日志证据；两个兼容兜底开关不在日志中，用户确认测试时均为关闭。**WinPlay 1.2.5 发布门槛满足。** 检测向导的实机交互仍未验证。

## DiPlay 实拍与关闭接收端（2026-10-27 22:08–22:12）

同一台手机、同一组件版本（22:07:06 `ENV:` 行），mcarplay 为 `v0.1.3-test.2` 同代码的 remote 构建。接收端 DiPlay 运行在 Android Pad 上，iAP2 自报固件 `0.1.0`，策略命中 `diplay.wire-0.1.0.bt-retire-retry`。

- 22:08:10 连上 DiPlay；CarWith 请求 1920×1260，`VIDEO_INIT_DONE` 返回 1920×1080@30。用户提供的 22:08 实拍照片显示 Pad 上 DiPlay 窗口完整呈现 CarWith 网易云音乐界面（左侧 Dock、状态栏与内容区正常，迷你播放器处于暂停）。照片只作本记录的观察依据，未纳入仓库。
- 22:12:02 开始播放后收到 `MEDIA 音频初始化 44100Hz 2ch 16bit` 与 PCM（`nonzero=true dropped=0`），4 秒内推出 196 包。
- 22:12:06 接收端 `Connection reset`，会话结束。用户确认此时在 Pad 多任务界面手动关闭了 DiPlay，属于预期结束，不是音频引起的拆链。

本节只补充 DiPlay 画面实拍证据；DiPlay 的触控、长时运行与重连仍未验证（19:23 那次 DiPlay 记录只有约 25 秒带声音的观察，19:28 起的长时会话是 WinPlay 1.2.5）。

## 小米 14 + 小米 SU7 Max 首次实车尝试（2026-10-28 19:44–20:03）

手机：Xiaomi `23127PN0CC`，Android 16（SDK 36），HyperOS `OS3.0`（ROM `OS3.0.307.0.WNCCNXM`），CarWith `4.0.4-20260522`（104000004），未安装 Shizuku；mcarplay 为 `v0.1.3-test.2` 同代码的 remote 构建（SHA-256 `5fe698e8…`）。车机：小米 SU7 Max（蓝牙名），车机软件版本、Tier-1 与 CarPlay 实现均未记录。证据为用户导出的两份脱敏诊断报告与调试服务器日志。

1. 19:46–19:52 共 8 次连接/自检均在预检 1–11ms 内以 `CARWITH_FAILED` 结束：手机未安装小米 CarLife 组件（`carlife.version=unavailable:NameNotFoundException`），`CarLifeLauncher.isAvailable()` 要求 CarWith 与 CarLife 两个包同时存在。
2. 安装小米 CarLife `8.8.5`（274）后，19:59:45 的 CarWith 自检约 3 秒打开入口、七路连接与 AES 握手成功，`VIDEO_INIT_DONE 1280x720@30`，18 秒收到 180 帧：CarWith 4.0.4 + CarLife 8.8.5 + HyperOS OS3.0 可以出流（仅源端，未到接收端）。
3. 20:00:29 与 20:01:49 两次以 SU7 为目标的 CarPlay 连接：ACL 多次连上/断开，连接前 HFP/A2DP 为「未连接」；出站 iAP2 RFCOMM（`…caff`）13 次失败（「车机未就绪或不在无线配对窗口」），车机也未回连，没有 iAP2 `0x1d01`、mDNS `_airplay`、`/info` 或 `COMPAT:` 记录。用户约 77 秒与 2 分钟后取消。
4. 同时存在两个与本次失败无关但会影响后续的条件：Shizuku 未安装，ctrl 广播使用占位蓝牙地址；「后台弹出界面」未允许。

结论：本轮不能判定 SU7 是否提供无线 CarPlay 接收端——指定目标时连接跳过 SDP 闸门，日志没有记录车机声明的服务。已在 wangxso/mcarplay#12 为指定目标增加一次 SDP 服务记录；下次实测应同时尝试在车机上进入 CarPlay/手机互联的添加设备界面，并填写本机真实蓝牙地址（`v0.1.3-test.3`）。不据此声明 SU7 不兼容。

## 「TTS/VOICE 提示优先」的修正（2026-10-30，代码核对，无新设备证据）

前文（原生音频接入一节）记录的「TTS/VOICE 已有提示优先选择」，实际实现是 `CarLifeAudioBridge` 在任何 TTS/VOICE PCM 到达后 500ms 内丢弃全部 MEDIA PCM：音乐被切断而非压低，丢掉的音乐样本也不会补回。该行为已改为手机侧混音与音乐 ducking，方案、参数与台架验证步骤见 `docs/AUDIO-DUCKING.md`。本节只是代码层面的更正；新行为尚无任何接收端或车机的听感证据。

## WinPlay 1.2.5：main 首次导航提示后音乐静音，PR #15 混音版本保持出声（2026-10-30 台架）

环境：小米 17 Pro Max（2509FPN0BC），Android 17 / SDK 37，HyperOS OS4.0.4.0.XPBCNXM，CarWith v4.0.20-20260923，小米 CarLife v8.8.5；接收端 WinPlay 1.2.5（Roylyl，Windows 主机），手机以仅应用网络加入接收端热点。音频档位 t102/media AAC-LC 48kHz，延迟 250ms。两个版本都是 `remote` 渠道包（`com.mcarplay.app.rd`），经 adb 安装。

- **main（09a231d），19:52 会话，用户反馈「先有声后没了」：** 音频首包 19:52:14。19:52:47 / 19:52:54 两次导航提示后，已发音频比墙钟落后 0.64s；19:53:26 再一次提示后落后 1.04s，此后保持（稳态速率 1407 包 / 30s，正好 48kHz）。WinPlay `/feedback` 的 `sampleTime` 从首包起按 48kHz 自走，不跟随我们每秒的同步包，19:54 起领先我们的发送时间线约 0.77s。原因：`CarLifeAudioBridge` 在每个 TTS 包后 500ms 内丢弃 MEDIA PCM，而 RTP 时间戳按样本计数，每次提示都在时间线上留下空洞；累计亏空超过 250ms 缓冲后，之后的每个包都迟到，**整个会话剩余时间无声**，手机日志却一直显示正常推流。
- **PR #15（d04885e），20:02 会话，用户确认「这个版本可以」：** 首包 20:02:31.55；20:02:40.5–20:02:57.8 的提示记录了 `提示音开始，音乐压低到 -15.0dB` / `提示音结束，音乐淡回原音量`。20:02:53 已发 1020 包 = 21.76s，墙钟 21.75s；20:03:23 已发 2427 包 = 51.78s，墙钟 51.76s：提示前后没有亏空。我们的时间线稳定领先 WinPlay 播放位置约 0.28s（≈250ms 延迟），方向正常。
- **同一会话暂停/恢复，用户确认「恢复后有声」：** MEDIA STOP 20:04:13.563，MEDIA INIT 20:04:21.896（约 8.3s 暂停），该 30s 窗口只发 984 包（少 9.0s）。恢复后我们的时间线比 WinPlay `sampleTime` 落后 8.73s 且保持不变，但声音正常，20:04:27 / 20:04:36 / 20:05:11 的提示也正常压低。说明 `sampleTime` 是自走计数而不是播放锚点，「接收端领先」本身不等于无声。修正后的假设（未验证）：短于 WinPlay 空闲重置阈值、又长于 250ms 缓冲的空洞，会让后续包逐个迟到被丢，接收端始终看不到空闲、不会重新锚定；数秒的暂停则让它重置并在下一个包重新锚定。main 每次提示后的 500ms 丢弃正落在这个区间。

结论：在这一台 WinPlay 1.2.5 上，PR #15 的混音修复了 main 「首次导航提示后整段静音」的问题；提示期间音乐压低 -15dB、结束后恢复，用户听感确认可用。仅此一台接收端和一台手机，DiPlay、MacPlay 与真实车机未验证。尚未解决（本节记录时）：短时上游停顿（CarWith 卡顿、Wi-Fi 抖动）仍可能在 RTP 时间线上留下空洞——随后由 PR #17 的发送端断流补静音处理，验收见下一节；WinPlay 的空闲重置阈值未知；两次运行都出现 AAC 自检「本机解码器没解出样本」但实际有声，属于误报。台架后用户提出把 -15dB 做成「车机设置」里可调，已在同一 PR 加入（未另行实机验证）。

## PR #17 外部音频断流补静音台架验收（2026-10-30 20:26–20:48，UTC+8）

本轮安装 PR #17 提交 `6ab4ec86a4df34d08c2a114a81e230a2a5ee7c02` 的 remote debug 包，
版本 `0.1.3-rd-debug`；APK SHA-256 为 `cf301622bbe077b83366abb09db01a64f24574a59966c0b2ab08e56c21123736`，
已通过无线 ADB 核对手机安装的 `base.apk` 与构建包哈希一致。构建前完整 gate 与 remote debug 构建通过，
578 项 JVM 测试、0 失败（本次复用 Gradle 未变化的测试结果）。

手机：Xiaomi `2509FPN0BC`，Android 17（SDK 37），HyperOS `OS4.0` / `OS4.0.4.0.XPBCNXM`，
CarWith `4.0.20-20260923`（104000020），小米 CarLife `8.8.5`（274）。接收端为 WinPlay，
策略命中 `winplay.1.2.5.network-handoff`；Windows 版本未记录。三次会话均选择 t102/media AAC-LC 48kHz、
250ms 延迟；CarWith MEDIA 输入为 44.1kHz 双声道 16bit，由应用重采样。证据为既有远程调试桥的只读脱敏日志与用户反馈；
日志仅保存在本机私有临时目录，未纳入仓库。无线 ADB 在验收结束时已不可连接，未更改手机调试设置。

操作为连接 WinPlay、开启声音并播放音乐，期间触发导航提示、暂停恢复、换曲，再手动断开重连。
用户给出的窗口为 20:26–20:48，并确认上述操作后「均正常，未发现静音或延迟增长」。
具体暂停/换曲次数与每次恢复耗时未单独记录，不按建议清单自动计为完成十次。

| 会话 | 音频发送源启动 | 首次 MEDIA INIT | 手动停止 | 发包总数 |
| --- | --- | --- | --- | --- |
| 1 | 20:26:49.178 | 20:27:09.505 | 20:41:08.609 | 39332 |
| 2 | 20:41:19.863 | 20:41:24.888 | 20:42:54.446 | 4197 |
| 3 | 20:43:08.018 | 20:44:06.802 | 20:48:47.785 | 13170 |

- **实际触发断流补静音：** 首轮共记录 12 次 TTS 初始化。前五次断流恢复摘要分别记录补 20、18、18、20、22 帧，
  对应约 384–469ms；20:31:50–20:33:19 的 MEDIA STOP/INIT 窗口中，累计补静音由 218 增至 2826 帧。
  20:35:19 起累计为 2846 帧（约 60.715 秒），后续不再增加；全部推流统计的跳过帧数均为 0。
  断流摘要按代码限频，不能由五条摘要推断只有五次断流。
- **发送端时间轴：** 首轮 20:27:19.197 为 454 包、ts=464896，20:40:49.586 为 38441 包、ts=39363584。
  两点墙钟差 810.389 秒，RTP 样本差 / 48000 为 810.389333 秒，端点差约 0.33ms；
  所有推流统计均满足 ts=包数×1024、seq=包数模65536。这是发送端统计的一致性，不能代替接收端逐包到达或播放时刻测量。
- **首帧前不补静音：** 第三轮 20:43:08 启动发送源，20:44:06.806 仍为 0 包、补静音 0 帧；
  MEDIA 到达后开始发包，20:44:36.822 为 1407 包。
- **重连与其他媒体：** 日志记录两次手动断开后的重新启动、MEDIA INIT 与持续发包；最终 20:48:47 为手动停止。
  各轮均有 CarWith 视频发送，首轮有 34 条触摸事件记录；用户此次明确反馈的是声音恢复与延迟，未另作图像质量或触控准确度测量。

结论：**PR #17 在 WinPlay 1.2.5 台架上的音频断流恢复验收通过，用户已认可本次验收。**
听感反馈与发送端日志共同支持断流后可恢复声音、时间轴没有在已观测断流中累计落后。
总窗口约 22 分钟分为三次会话，首轮音频约 14 分钟；建议清单中的单次连续 15 分钟及第三次重连尚未完成，
属于补充检查，不作为本次音频修复的验收阻塞项，也不将未做的项目记为通过。
本轮没有修改前版本的同期对照或 WinPlay 解码/播放日志，不确认「接收端丢弃迟到包」的具体根因，
也不新增其他接收端或实车兼容性结论。


## 奇瑞艾瑞泽 8（2022 款）：无线识别与首次音画触控（2026-10-31）

手机：小米 17 Pro Max（`2509FPN0BC`），Android 17 / SDK 37，HyperOS
`OS4.0.4.0.XPBCNXM`，CarWith `4.0.20-20260923`（104000020），小米 CarLife
`8.8.5`（274）。应用为已发布的 standard/release `v0.1.3-test.4`（`783fd63`），
APK SHA-256 `689daa7899c76ee040fc8313a339aa687e6d6550bd4df42f3c17ad56b1302bf9`。
车机由用户确认为 2022 款奇瑞艾瑞泽 8、有无线 CarPlay；ADB 显示 Renesas `G6SH-r8a7795`、
Android 9 / SDK 28，固件 `M1E_IC2172/82_03_21.387_250619_R`（2025-06-19）。
车机 iAP2 自报 `Cloudrive / Tiggo / CHERY`、硬件 `HWS002`；`Tiggo` 是协议字段，
不据此改写用户提供的车型。原始报告、双端日志、APK 和截图仅保存在本机私有临时目录。

### 识别阶段

- 11:36–12:19 的多次连接只到蓝牙阶段；指定目标的 SDP 返回七个服务，其中无
  `00000000-deca-fade-deca-deafdecacaff`，但有 `ec884348-cd41-40a2-9727-575d50bf1fd3`。
  旧日志的“无线 CarPlay iAP2 服务=无”只检查前者，不能判定车机不支持无线 CarPlay。
  12:18 先启动应用再配对也未成功，不能把启动顺序当作已验证修复。
- 使用手机 root + `app_process` 临时注册 120 秒的 CarPlay 手机能力 UUID
  `2d8d2466-e14d-451c-88bc-7301abea291a`，保持应用既有的 `…cafe` iAP2 监听。
  12:27:58 车机日志仍判定该手机 `isSupportCarplay():false`，12:28:48 配对后变为 `true`；
  用户确认出现“支持无线 CarPlay 连接”，当次尚未连上。这项临时 root 操作是诊断手段，
  不计为普通应用自主发布能力的验收。
- 车机 `WirelessCarplayManager.connectBT` 的静态 DEX 中另有
  `00000000-cade-defa-deca-deafdecacafe`。第二个临时探针同时公告该入口与能力 UUID，
  未取得这个入口的首包，不能断言它是成功路径；不将其未经验证地接入 iAP2。

### 成功会话及结束

- **12:36:32.127** 应用既有 `…cafe` 监听收到车机主动回连，iAP2 链路同步和识别成功；
  车机声明可发送 `0xaa06 / 0x5703`，可接收 `0x4e09 / 0x4e0b / 0x4e0c / 0x4e0d / 0x4e0e / 0x5702`。
- **12:36:34.345** 收到 `0x5703` 热点凭据；车机未声明 `0x4301`，应用经 mDNS 发现 AirPlay，
  不额外等待该消息。**12:36:42.371** RECORD 成功，**12:36:43.069** CarWith 返回
  `1920×720@30`，**12:36:43.113** 发出首个视频关键帧；截图显示导航和音乐卡片。
  用户明确确认“已连上，画面声音触控正常”，并确认手机与车机之间没有 USB 数据线。
- 音频采用 `t102/media AAC-LC 44100Hz / 250ms`，结束累计发送 7171 包 / 4154KB。
  首次音频同步 UDP 在启用一秒后返回 `ECONNREFUSED`；虽然本次有声，仍是待查现象。
  event 隧道的控制协商也曾五轮无应答；不能仅凭媒体成功认定所有控制流程正确。
- **12:39:52** 网络/蓝牙/视频链路结束，用户确认当时手动断开或切换网络。
  本次激活到结束约 190 秒，不计为自发断连，也不计为十分钟稳定性验收。
- **12:40:07** 车机原厂 CarPlay 进程在 `libAirPlay_R14_vehicle.so`
  `_PerformPeriodTasks+640` 空指针崩溃；随后有第二次 iAP2/RECORD，12:40:30 用户手动停止，
  **12:40:50** 再次出现同位置崩溃。首次断开早于崩溃约 15 秒；现有证据只能确认断开后的
  清理异常，未证明具体触发字段或根因。原厂库 SHA-256 为
  `9e24ea4577c7eac52d0799bd88647a1a8bea561a179e54bafa7afe7c45b5438d`。

结论：**这一组手机、固件和应用有一次真实无线 CarPlay 音画触控成功证据。**
不能据此声明 2022 艾瑞泽 8 全系支持、无需辅助诊断即可冷启动，或长时稳定性通过。
应用修复现将能力公告与既有 iAP2 监听一同注册/撤销，注册失败回收已打开记录；能力入口不承载协议流。
普通 APK 上该公告的识别、冷启动、断开后重连和十分钟运行仍待复测；断开后的原厂 AirPlay 崩溃另行跟进。


本轮按用户要求将修复候选覆盖安装到 `remoteDebug`（`com.mcarplay.app.rd`，`0.1.3-rd-debug`），
APK SHA-256 `d4772ea9d2457f169ba39802538feff4e19075b59453d8b21ab8c6424ec45847`，
已核对手机 `base.apk` 哈希一致。迁移此次选定车机与本机蓝牙身份，停止 standard 进程以避免双实例竞争；
临时诊断公告已到期，移除手机上的探针 JAR。后续仅读取 remote 日志。
601 项 JVM 测试、Spotless、standard/remote debug lint 和构建通过；安装本身不计为此候选的实车重连验收。


### remote 修复候选复测：车机崩溃残留与手动触发（2026-10-31 12:48–12:58）

仍为上一节哈希 `d4772ea9…` 的 remoteDebug APK，未重新构建。12:48:03、12:49:05
均记录“监听 iAP2 并发布无线 CarPlay 手机能力”；用户反馈“连接不上，无反应”，车机设置仍显示手机支持
无线 CarPlay。12:49 检查车机：`pidof` 无 CarPlay 进程，服务记录 `app=null`，在两次原厂崩溃后尚未恢复，
不是由本次报告推导为手机公告失败。

- **12:50:05** 通过 ADB 显式重新启动车机 CarPlay 服务/界面，进程恢复。**12:50:06**
  remote 收到主动回连，链路同步、`0x1d01`、`0xaa01` 正常；随后 32/20/16B 挑战均无应答，
  也未取得 `0x5703`，本轮失败。没有通过伪造认证应答把它计为成功。
- 原厂日志停在 `Accessory_AuthenticationResponseMessage sem_wait`；此前初始化记录
  `iAP2ReadCertificateDataInit old key = 45`，没有看到对应的锁释放。
  对原厂 `libiAP_vehicle.so`（SHA-256 `0510472c3bdfbaa916fd33d40aeec6725cd3a0ccbf6ca15b1dbacc97c016305a`）
  的静态分析：`iAP2ReadCertificateDataInit`（`0x77088`）通过 `SVPShmem::Get/At` 复用共享内存，
  新建分支才初始化信号量并启动证书读取线程；`Accessory_AuthenticationResponseMessage`（`0x777c8`）
  会在共享内存中的信号量上等待。结合进程此前崩溃，推断存在遗留共享锁；没有直接修改共享内存、
  认证芯片或信号量，也不将“之前的进程持锁崩溃”当作已动态证明的锁持有者身份。
- 用户确认已停车并明确授权 ADB 重启中控。重启后 CarPlay 进程恢复，remote 再次建立蓝牙链路，
  **12:55:26.352** 取得 `0x5703`。手机首次为 remote 请求该车机网络时出现系统 Wi-Fi 选择确认。
  当前保留的手机快照没有覆盖完整的认证应答帧，不能据此补计 `0xaa03` 的次数或长度。
- 用户随后确认“手动点击蓝牙可以”。**12:58** 车机前台是原厂 CarPlay 界面，截图显示实际 CarWith
  导航、音乐卡片和随时间变化的页面。临时探针已移除，本轮能力公告来自修复 APK；用户在车机端手动点蓝牙触发。
  本轮没有再次逐项询问声音和触控，也没有复测断开后的重连。

结论：修复 APK 有一次“重启车机以恢复原厂模块 → remote 启动连接 → 车机手动点手机”的无线出画证据。
**手机单侧启动即可自动触发车机尚未验证，断开后的原厂 AirPlay 崩溃也未修复。**
临时重启恢复不等于崩溃根因已解决；继续保留此限制，不把这次观察扩展为完整冷启动/重连验收。


### remote 修复候选：约两小时使用及锁屏后重连（2026-10-31，用户验收反馈；后续日志补证见下节）

沿用本轮小米 `2509FPN0BC`、CarWith/CarLife、2022 款奇瑞艾瑞泽 8 与上述固件环境，
本轮已安装的 remoteDebug 修复候选 APK 为 `d4772ea9…`（代码 `6417263`）。
12:58 已有车机显示实际 CarWith 页面证据；用户原计划使用一小时，之后反馈实际“完成了大概两个小时无异常”，
唯一退出是“由于我手机手动锁屏导致了退出”。14:50（UTC+8）收到本轮结束反馈；
这不是精确的会话结束时刻，约两小时是用户估计的使用窗口，含一次锁屏退出，不计为单次不间断两小时。

针对该次退出，用户进一步明确确认：**直接重新连接成功，无需重启车机。**
本轮没有提供锁屏和重连的精确时间、恢复耗时及操作次数，也未逐项统计导航提示、暂停/换曲或触控次数。
不把先前建议的专项清单自动全部记为完成。

本轮结束后手机及车机 ADB 均不在线，仅有另一台 Pad；mDNS 也未发现该手机，
当时约两小时窗口的 remote 日志尚未取回，结束时未再次核对安装包哈希；随后已通过 remote 只读 API 补取日志，见下节。
以下结论以此前安装/截图证据及此次用户反馈为依据，不补计帧数、音频包数、精确连续时长或日志级断开根因。

- **本配置的用户侧长时使用验收通过：** 约两小时使用窗口内，用户未反馈其他异常或自发断连。
- **锁屏退出后的直接重连通过：** 用户确认直接重新连接成功，不需要重启中控；仅覆盖本次退出场景。
- **锁屏兼容性仍有问题：** 主动锁屏是明确触发的退出，单独记为待修问题，不归为无操作时的自发断连，
  也不因用户主动操作就将其视为功能正常。具体是 CarWith 生命周期、网络释放或系统后台限制，仍待日志定位。
- 手机单侧自动触发、完整冷启动、异常断网后的恢复与此前原厂 AirPlay 崩溃，均不由本次直接重连结果推定已解决。

本次补齐这一台手机与这一版车机固件的长时实际使用证据；不推广为所有年份/固件的车型兼容承诺。


### 长时窗口 remote 日志核对（2026-10-31，UTC+8）

用户提供 remote 服务地址及只读凭证后，通过受鉴权的只读日志 API 取得同一手机
`2509FPN0BC` / `0.1.3-rd-debug` 的 7 页、12,069 条脱敏记录，时间范围
12:47:46.491–14:52:33.877。分页游标已耗尽；序号 1–12072 中缺 12028、12033、12034，
均位于两轮媒体结束后的重试阶段；本次两轮媒体范围内没有序号缺口。该检查证明取得服务器已有记录，
不等于逐包网络抓取或所有内部事件都有日志。服务地址、凭证、设备标识和原始响应未纳入仓库。
本机脱敏记录副本 SHA-256：`7d6e75fe391850c384b24a1196a9406a1f730d0092e314316be8313bcbdf62a2`。

| 会话 | RECORD 激活 | 首个 CarWith 视频帧发送 | 媒体退出 | 激活至退出 |
| --- | --- | --- | --- | --- |
| 1 | 12:57:25.464 | 12:57:26.234 | 13:05:24.749 | 7 分 59.285 秒 |
| 2 | 13:05:49.760 | 13:05:50.513 | 14:44:49.647 | 98 分 59.887 秒 |

两轮激活时长合计 **106 分 59.172 秒**，整体出画观察窗口约 107 分 24 秒，
与用户“大概两个小时”的使用估计对应；不将其改写为精确两小时或单次不间断两小时。
用户已进一步确认 **13:05:24 对应手动锁屏退出，14:44:49 对应结束测试或离车**。
前一次退出到再次激活约 25.011 秒、到首帧发送约 25.764 秒。重连中存在旧轮退役和一次未完成的中间尝试，
以实际首帧作为恢复证据；未发生新的手机进程启动，用户确认无需重启车机。
补取日志也补齐了重启后的认证证据：12:55:25.658 首次发出 32B 挑战，12:55:26.180
收到 `0xaa03`（68 字节签名），随后 12:55:26.352 收到 `0x5703`；这是早先有限快照未覆盖的内容。


- **画面：** 两轮 `VIDEO_INIT_DONE` 均为 1920×720@30；实际持续推流统计通常约 19–20fps。
  长会话最后一条视频统计在 14:44:31.924，为 117601 帧、2941 个关键帧、899296218 字节，
  对应 5921 秒源端观察。14:44:49.647 才记录媒体退出，末尾约 18 秒没有新的帧统计；
  不据会话时长保证每一秒均有出帧。用户反馈使用时未发现黑屏、卡顿或其他异常。
- **音频：** 两轮为 t102/media AAC-LC 44.1kHz、250ms；首轮结束共发 18242 包 / 10569KB，
  长会话结束共发 254942 包 / 147707KB。长会话有 292 条 TTS 初始化记录，首轮有 13 条，
  不等同于 305 次独立导航提示。14:03:10.841 MEDIA STOP、14:03:13.573 MEDIA INIT，
  停/启间隔约 2.732 秒，之后持续发送。该序列支持音乐停/启后恢复，但不凭日志推定具体按了哪个按钮。
- **时间轴与断流补静音：** 长会话 197 条音频推流统计均满足 `ts=包数×1024`、`seq=包数模65536`。
  从 13:06:19.945（1112 包，ts=1138688）到 14:44:22.280（254443 包，ts=260549632），
  墙钟 5882.335 秒，RTP 样本时长 5882.334331 秒，两端差约 -0.67ms，未见发送端时间轴累计落后。
  稳态统计累计补静音 456 帧（约 10.588 秒），跳过帧均为 0。两次退出后分别记录跳过 165、678 帧；
  这发生在锁屏/结束测试的清理阶段，不把它们隐藏成全程零跳帧，也不解释为运行期间的听感异常。
  这些是发送端一致性证据，不能替代实际扬声器延迟测量；用户“无异常”的听感反馈单独保留。
- **触控与控制：** 首轮有 33 条触摸事件记录，长会话无新的触摸事件记录，不能据此计为两小时持续触控测试。
  长会话 14:03:14.088 蓝牙控制链路结束，但 14:03:14.115 明确记录“蓝牙已断开，兼容策略保留已接入的网络会话”，
  当时已发送 68424 帧；其后持续出帧、音频和 feedback，未形成新的媒体会话。
  因此约 99 分钟是媒体会话时长，不代表蓝牙控制链路全程保持。

  两轮音频同步 UDP 各在启动后约一秒报 `ECONNREFUSED`；event 控制协商各五轮无应答后进入 DEAD，
  但媒体仍持续；之前已记录的这两项协议问题没有因长时出画而消失。
- **结束与清理：** 14:44:49 发生 event/video socket 终止、音频停止；随后车机热点释放，
  14:52:33 用户取消仍在重试的连接。结束清理有一条 `AAC 编码异常 - codec is released already`，
  不是稳态运行期间的音频失败。该 remote 日志不含同期车机进程崩溃记录，不能证明原厂崩溃已修复。

结论：**这组手机/固件的手动连接、长时媒体使用和锁屏后直接重连验收，有日志与用户反馈共同支持。**
最长媒体会话约 99 分钟，满足本轮长时使用检查；锁屏仍会引起退出，须单独修复。
自动触发、完整冷启动和此前原厂 AirPlay 异常断开崩溃仍不属于已解决范围。


### 用户补充的实车实拍与环境索引（2026-10-31）

用户提供两张 3072×4096 原图，均显示同一辆实体车的中控实际呈现 CarWith 页面，
作为既有日志、ADB 截图及用户反馈之外的实拍证据。原图保存在本地被 Git 忽略的
`reference/vehicle-evidence/2026-10-31-chery/`，不随源码提交。

| 本地原图 | 可见证据 | SHA-256 |
| --- | --- | --- |
| `chery-display-1237.jpg` | 车内实体中控、屏幕时钟 12:37、地图和音乐卡片；对应首次 standard 发布版配合临时识别公告的成功窗口 | `66deba3d1da20557d59ba4b79034ef1df0b24b9a5b276d430862f4d6511c6798` |
| `chery-display-1305.jpg` | 车内实体中控、屏幕时钟 13:05、车道级导航、音乐、天气和转向提示；对应 remote 修复候选测试窗口 | `131e0ed3c79b44289b7a5ca90b1d557ee6d08df3fefa8705bfc13b743dc5abc5` |

第二张可见时间只有分钟，不能仅凭图片判断它在 13:05:24 锁屏之前还是 13:05:50 恢复之后。
两张图片不单独证明声音、触控、精确时长或断开原因；这些结论分别由用户反馈和前节日志支持。

README 使用对应用户实拍的 **AI 辅助脱敏裁图**。处理时移除了车窗、道路、内饰、手机支架和
原始 EXIF/GPS，并模糊地图、目的地、街道和天气地点文字；原始照片仍只保存在被 Git 忽略的
本地目录。这两张图是派生证据，不是未处理截图；AI 处理可能改变局部像素，因此像素级、文字级
和时间结论仍以原始照片与日志为准。

| README 脱敏图 | 来源 | SHA-256 |
| --- | --- | --- |
| `docs/screenshots/chery-arrizo8-2026-10-31-1237-redacted.png` | `chery-display-1237.jpg` 的中控屏裁图与地点脱敏 | `a7a18377e21a52d595c26305225414dbb0fc45903d794b979b6a0f9ef22f2241` |
| `docs/screenshots/chery-arrizo8-2026-10-31-1305-redacted.png` | `chery-display-1305.jpg` 的中控屏裁图与地点脱敏 | `389cb44278c062729623343aa1190f330403bcbf9fbb1a2ef8ab18a1133ed9c0` |

本轮收集到的环境汇总如下，型号/版本来自此前 ADB、支持报告、iAP2 自报及用户车型确认：

| 项目 | 已记录值 |
| --- | --- |
| 车型 | 奇瑞艾瑞泽 8，2022 款；用户确认原厂无线 CarPlay |
| 车机设备 | Renesas `G6SH-r8a7795`，product `g6sh_m1e` |
| 车机系统 | Android 9 / SDK 28 |
| 车机固件 | `M1E_IC2172/82_03_21.387_250619_R`，构建号 387，构建日期 2025-06-19 |
| iAP2 自报 | `Cloudrive / Tiggo / CHERY`，硬件 `HWS002`；协议型号 `Tiggo` 不替代用户确认的车型 |
| 实测投屏 | 1920×720，协商 30fps，实际持续推流统计通常约 19–20fps |
| 手机 | 小米 17 Pro Max，`2509FPN0BC`，Android 17 / SDK 37 |
| HyperOS | `OS4.0.4.0.XPBCNXM` |
| CarWith / 小米 CarLife | `4.0.20-20260923`（104000020）/ `8.8.5`（274） |
| 长时测试应用 | remoteDebug `0.1.3-rd-debug`，代码 `6417263`；已安装 APK SHA-256 `d4772ea9d2457f169ba39802538feff4e19075b59453d8b21ab8c6424ec45847` |
| 连接步骤 | 手机启动连接，车机蓝牙列表手动点该手机；手机到车机为无线连接 |
| 结果范围 | 实车音画触控已有证据；两轮媒体累计约 107 分钟、最长约 99 分钟；锁屏退出后约 26 秒直接恢复出画 |

本索引只覆盖这一台车机/固件和这一组手机组件，不补推未采集的车机 MCU、蓝牙芯片或其他车型版本。

### 方向盘媒体键与锁屏冻结定位（2026-10-31 16:43–16:45，UTC+8，本机 ADB 日志）

同一辆奇瑞艾瑞泽 8（用户确认；iAP2 与 `/info` 仍自报 `CHERY / Tiggo`，`sourceVersion=320.17.7`）、
同一台小米 `2509FPN0BC`、HyperOS `OS4.0.4.0.XPBCNXM`、CarWith `4.0.20-20260923`、小米 CarLife `8.8.5`。
测试包为 remoteDebug `0.1.3-rd-debug`，基于 `aeccca7` 加分支 `feat/steering-media-keys` 未提交改动构建，
APK SHA-256 `7bd1f9bee36e3b276fdf8565b778f0a21cd5957e7b5763fb716ed428ee047107`；与正式版 `com.mcarplay.app` 并存安装，
省电策略为安装默认值，两个包都不在 deviceidle 白名单。证据为手机 `main_debug.log` 与同期 logcat，经 ADB 取回，原文不入库。

- **方向盘键位：** 接收端 `/info` hidDevices[0] `Buttons` 描述符为位图（`81 02`）：
  `05 0c 09 01 a1 01 05 0c 09 b6 09 b5 09 b0 09 b1 15 00 25 01 95 04 75 01 81 02 95 01 75 04 81 01 c0`，
  即 bit0=上一首、bit1=下一首、bit2=播放、bit3=暂停。main 旧实现只读首字节且非 Array 时把值直接当 Usage ID，
  这台车的「下一首」`0x02` 会解成无键。本包 16:43:54–16:44:36 记录 8 次按键（下一首 6、上一首 2），每次按下
  只触发一次，分别作为 CarWith 硬按键 16/15 发出；首次「下一首」后约 1 秒 CarWith 媒体音频开始推流。
  曲目是否实际切换、播放/暂停键未在日志出现，待用户反馈，不计为完成验收。
- **锁屏退出时序：** 16:43:47 RECORD、16:43:48 首帧。16:44:39.833 息屏且锁屏（安全锁，电池优化未豁免）。
  其后 CarWith 视频与音频照常发送至 16:44:49；iAP2 虚拟链路 16:44:42 因包未确认判 DEAD，媒体不受影响。
  **16:44:49.17–16:44:54.05 本进程在应用日志与 logcat 中均无任何输出**，同期 Wi‑Fi 发送字节由每秒约 370KB 降到几百字节。
  16:44:54.05 屏幕重新点亮同一毫秒，视频/事件通道 `Software caused connection abort`、keepAlive `sendto EPERM`、
  蓝牙 RFCOMM 与调试桥同时断开，会话结束（约 67 秒）。
- **结论：** 本次锁屏退出不是 CarWith 停流，而与 HyperOS 在息屏约 9 秒后冻结 mcarplay 并切断其网络的特征一致；
  前台服务与 CPU 唤醒锁未能阻止。logcat 未见直接写明冻结的条目，因此记为高度吻合的推断，
  待「省电策略：无限制」后锁屏复测证实或推翻。

### 大众帕萨特 2025 款：有 ctrl 邀请却因无热点凭据拆链（2026-10-31 22:06–23:02，UTC+8，用户提供的脱敏诊断报告）

手机 Xiaomi/Redmi `M098FE`，Android 17（SDK 37，`CP2A.260605.016`），HyperOS 版本未在报告中；CarWith
`4.0.23-20261016`（104000023）、小米 CarLife `8.8.5`（274）；mcarplay `0.1.3` standard/release，APK SHA-256
`a40bcb5deb57ddacee9482f3ec3235fc19715f360aba3f2f6bf200e72d894ffe`。接收端 iAP2 `0x1D01` 自报厂商为大众（画像键
`volkswagen_volkswagen_ag`），型号字段为空；用户确认车型为大众帕萨特 2025 款，车机固件版本未知。报告 ID `db17225a…`、`a3c956f0…`，原文不入库。

- **蓝牙阶段正常：** 指定目标后 RFCOMM 连入 `…caff`，识别与 MFi 认证走完（`0xaa01`/`0xaa03` → `0xaa05`）。
  车机发送清单 `0xaa06 0x5703`、可收清单 `0x4e0c 0x4e0d 0x4e0e 0x5702`，不声明 `0x6800`/`0x4301`。
  SDP 只缓存了 A2DP 接收/AVRCP/HFP/0x1133/0x180F 与一个厂商 UUID，**没有 `…caff`**，RFCOMM 却能连上。
- **卡点：** `0x5702` 发出并重发、问候重发，车机都只回链路 ACK，约 20 秒内没有 `0x5703`；回退 `0x4300` 后也没有
  `0x4301`，会话以「未拿到车机热点凭据」拆链，三轮相同。同一时段车机经 WiFi 向手机 ctrl 端口发了 5 次
  `GET /ctrl-int/1/connect`（22:10:29、22:12:20、22:12:44、22:13:05、22:13:35，同一 receiver ID），说明手机已在车机网络上、
  AirPlay 窗口已开；旧实现只给邀请计数，Phase 1 仍按「无线索」拆链，邀请无人接。报告期间进程被上滑清理 5 次，
  进程内缓存的热点 SSID 每次随之丢失。
- **第二份报告：** 目标车机未指定，`BLUETOOTH_SCAN`/`RECORD_AUDIO` 被重置为未授权；自动模式的 SDP 闸门以「未发现
  iAP2 服务」跳过了全部 6 个候选。结合上一条，大众车机在自动模式下会被同样跳过。该时段无车机蓝牙连接与 ctrl 邀请记录，
  不能确认车机当时在场。
- **代码修正（未上车验证）：** 无 `0x5703`/`0x4301` 但已收到 ctrl 邀请时不再拆链，返回空端点；主控按手机当前 WiFi 绑定后
  接邀请（SSID 不可读时用占位标签，不写入热点缓存）。自动模式下，设备类别为车载音频、曾成功建立 `…caff` RFCOMM，或 SDP 同时有
  HFP 免提、A2DP 接收与 MAP 通知（0x1133，即帕萨特的组合）的设备不再被 SDP 结论否决，跳过日志附设备类别。是否能出画需同一车机复测，复测前不计为大众支持证据。
- **测试包复测（23:50，报告 `4100bdbd…`，remote/debug APK `5c5840f1…`）：** 指定目标后 RFCOMM 与认证照旧完成，
  `0x5703` 照旧不到。用户在系统 WLAN 手动加入车机热点后，ctrl 的 mDNS 于 23:50:33 注册成功，**80 ms 后**车机即发第 1 次
  邀请，23:50:55 第 2 次。但 Phase 1 仍在等 `0x5703`，要到约 90 秒的会话期限才进兜底；用户在 55 秒时导出，兜底尚未执行。
  据此再改：等 `0x5703` 期间每 500 ms 检查邀请，一到即转入兜底（模拟帕萨特的回环测试 3.3 秒返回空端点）。
- **出画失败（23:51–23:59，报告 `ca18677a…`，同一测试包）：** 首次 AirPlay pair-setup 完成后，车机此后每轮都**立即回
  `0x5703`**，应用专属网络自动入网成功——热点凭据只在首次配对时缺失。`/info`：Toppower `VW4211`、`sourceVersion=320.17.3`、
  屏 1280×720、`maxFPS=40`、3 个 HID。两轮会话（23:52:16、23:59:00）屏幕流协商与 RECORD 成功、CarWith 帧持续发送，但：
  1. CarWith 不采纳请求的 1280×720，返回 1920×1140 并被原样透传；车机首帧后约每 300 ms 发一次 `forceKeyFrame`（每轮数百次），
     画面始终未解出。转给 CarWith 的重置编码器请求无效（关键帧仍约每 120 帧一个），旧日志「已强制编码 I 帧」不实。
     同日 20:28 CarWith 对同样请求返回过 1280×720，22:54 起固定 1920×1140，原因未定。
  2. 用户每点一次原生菜单的 CarPlay 图标，车机发一条无参数的 `requestUI`；事件层照常回 RTSP 200，但旧实现不做业务处理、不回 `modesChanged`（录屏中图标为绿、点击无反应）。
  3. 7 次连入中 5 次在初始 SETUP 后被车机关闭控制通道：均为未等邀请、凭 `_airplay._tcp` 直接连入，邀请随后 0.3–0.6 s 才到；
     成功的 2 次距上一次邀请 7 s / 13 s，另一次失败用的是 42 s 前的旧邀请。失败后未重试。
- **对应修改（未上车验证）：** `requestUI` 回 `modesChanged` 并请求关键帧；连入前等 20 s 内的新鲜邀请，`_airplay._tcp` 直连
  仅在 3 s 宽限后作为旧机型兜底，初始 SETUP 后控制通道被关时等下一次邀请自动重连（最多 2 次）；CarWith 尺寸与车机流不符
  且 2 s 内 ≥4 次 `forceKeyFrame` 时，改为手机端硬解 → GL 拉伸 → 车机流尺寸编码（帧率不超 `maxFPS`），对透传正常的接收端
  不触发。`forceKeyFrame` 日志改为限流并如实区分「转给 CarWith」与「本机编码 I 帧」。
- **审查后补充（2026-11-01）：** `modesChanged` 与转码准备移出车机事件读取线程（串行执行、合并密集请求、丢弃会话
  更替后的迟到任务）；转码改用单调时间戳（CarLife 时间戳以秒计，同秒多帧同值）并以 `KEY_MAX_FPS_TO_ENCODER`
  实际限帧；切换转码后丢弃透传线程残留的旧格式帧；邀请时效按当前时刻评估。20 s / 3 s 为单车现场观察得出的
  兼容阈值，不是协议常量。资源仲裁模型、能力声明审计与真机编解码测试留作后续。
- **二次审查补充（2026-11-01）：** 转码解码器起步时，IDR 缺的 SPS/PPS 从 CarLife 解析器缓存补（入流门控只在首次接入时补齐，
  中途切换后的 IDR 不保证内联 PPS，否则会持续黑屏）；转码初始化期间会话停止时，未发布的编码器 / EGL 由初始化方释放；
  CarWith 格式变化按源尺寸判断，不再与转码后固定的流尺寸比较（否则每帧都记一次格式变化并同步写日志）。
- **三次审查补充（2026-11-01）：** 断开时先关屏幕数据 socket 再取转码发布锁，避免「写线程阻塞在 socket、
  转码发布方等写锁、stop 等发布锁」三方卡住断开按钮；转码解码器在停止后才启动完时由创建方释放，不再发布；自动模式
  候选列表在「已缓存 …caff 的设备」之外保留 SDP 闸门放行的例外，离线的旧接收端不再挡住不声明 …caff 的车机。
  转码输出也计入诊断时间线的已发帧数 / 字节（此前切换转码后时间线停更，5 s 后会误报视频停滞）。
- **四次审查补充（2026-11-01）：** 转码解码输入丢帧（输入缓冲繁忙、超出缓冲、入队异常）后视为断流：后续 P 帧不再送解码器，
  等 CarWith 下一个 IDR 再续，等待期间每秒最多向 CarWith 要一次关键帧（`VIDEO_ENCODER_RESET`）。转码后车机的
  `forceKeyFrame` 只作用于手机端编码器，修不好源解码器。
- **第九版测试包复测（2026-11-01 21:44–21:47，报告 `a2a917d6…`，remote/debug APK `1576852d…`）：** 手机与 CarWith/CarLife
  版本同上。连接侧修改在车上生效：
  1. 指定目标后按「车载音频类别」越过 SDP 结论连入 `…caff`；
  2. `.rd` 包与车机重新完整走 pair-setup，`0x5703` 仍未到，收到 ctrl 邀请后 0.3 s 内转入兜底并接邀请；
  3. 初始 SETUP 一次成功，未再被关控制通道；
  4. 用户点 CarPlay 图标约 20 次，每次都回 `modesChanged`（RTSP 200）。

  **仍未出画（推断）：** 这次 CarWith 返回 1280×720，与车机流一致，按旧条件不转码。CarWith 帧与发出帧都是 1067、约 19 fps、
  关键帧约每 40 帧一个，但车机整轮约 0.9 次/秒要关键帧（70 s 内 60 次以上），无任何触控上报，用户反复点图标。
  由此可见，透传解不出画不只由尺寸不符引起。旧的「2 s 内 4 次」阈值在这个频率下即使尺寸不符也不会触发。另外，
  RECORD 后约 1 s 车机断开蓝牙，4.5 s 后重连，上车自动连接在会话进行中再次进入 `startConnection`，把邀请时刻、
  重连次数与要帧计数中途清零。
- **对应修改（未上车验证）：** 10 s 内车机 `forceKeyFrame` 达 6 次即判为持续解码失败，不论尺寸都切换手机端转码；
  原有的尺寸不符 + 密集触发保留。`requestUI` 后我们自己补的 I 帧不计入风暴。会话进行中再次启动连接时不再清零上述计数。
  诊断新增：
  - CarWith 与手机编码器的 SPS/PPS 特征：profile、约束位、level、POC 类型、参考帧数、VUI 帧率、`max_num_reorder_frames`、
    CABAC、8×8 变换；
  - 透传码流统计：I/P/B 片数、每帧片数、帧内 SPS/PPS、AUD、SEI、首个 IDR 的 NAL 组成；
  - 每次要帧距上一个已发 IDR 的毫秒数。

  统计在前 300 帧、切换转码时和会话结束时各写一次运行日志。阈值同样来自单车观察，不是协议常量。
- **诊断补全（2026-11-01，未上车）：** 为区分以下几类原因，再补一批日志：车机解不了码流、车机已断开数据口、链路拥塞、
  时钟异常、资源仲裁没切到 CarPlay。新增内容：
  - avcC 与配置头字节；
  - 帧大小 / IDR 间隔 / 发送停顿 / 慢写 / 队满丢帧；
  - CarWith 对要帧的 IDR 响应时延；
  - 转码管线输入→解码→渲染计数与编解码器输出格式；
  - 屏幕数据口回传与关闭；
  - 车机时钟漂移与跳变；
  - 车机命令按类型计数及首次出现时的结构；
  - `modesChanged` 应答与完整 `/info modes`；
  - 入流门控的重新接入；
  - 每分钟的 Wi-Fi 信号/频段/速率、温控与电量。

  码流统计改为前 300 帧后每 30 s 记一次，避免中途熄火时拿不到结束汇总。
- **再次被拒（2026-11-01 22:07–22:08，用户粘贴的脱敏运行日志片段，片段中无 APK 指纹）：** 指定目标连入，这次车机立即回 `0x5703`
  （.rd 包已配对过），手机本就连在车机热点上。ctrl 广播时序：
  - 59.067 开始等邀请，59.895 广播确认可见；
  - 01.087 按「开始等待后 2 s」强制重公告，注销了刚可见 1.2 s 的广播；
  - 02.052 广播再次可见；
  - 02.097 3 s 宽限（同样从开始等待算）到期，未等邀请直连 `_airplay._tcp`；
  - 初始 SETUP 后车机关闭控制通道。

  此前成功的几轮，邀请都在广播可见后 0.1–0.3 s 到达。另外，读线程退出后 `/info` 在死连接上另起读线程并清掉关闭标记，
  白等 10 s 超时才进入按邀请重连。片段在重连等待处结束，重连结果未知。
- **对应修改（未上车验证）：** 宽限期改从广播确认可见（`onServiceRegistered`）或重公告时刻起算。广播已可见时，可见满 3 s
  仍无邀请才补一次公告；从未确认可见时，仍在 2 s 后补。补公告后再可见满 3 s 才走 mDNS 直连。控制通道读线程已退出时，
  后续 RTSP 请求立即失败。
- **首次出画与触控（2026-11-01 22:45–22:48，报告 `b9c1dae6…`，remote/debug APK `2922543a…`，手机仍为 `M098FE`）：**
  22:24–22:45 多轮车机都不回 `0x5703`。22:45:53 手机在车机热点上、ctrl 广播可见约 100 ms 后车机发来邀请，按邀请连入。
  - **22:45:54 一轮：** `/info modes` 中主屏 `transferPriority/takeConstraint=500/500`，即车机以 userInitiated 持有主屏。
    透传 Baseline 1280×720（SPS profile 66、level 31→补丁 40、无 B 帧、单 slice、无 CABAC），车机约每秒要一次关键帧。
    用户点 CarPlay 图标 7 次，每次都回「手机持有」的 `modesChanged`，均无效。持续要帧触发同尺寸转码（手机编码器
    High 100 + CABAC）后车机仍要帧，13 s 后关闭屏幕数据口。
  - **22:46:22 一轮：** 车机重连并回 `0x5703`，`modes` 中主屏为 `100/100`（niceToHave）。同样的 Baseline 透传，
    **零次要帧，车机发来 832 条触控报文（点击与滑动），用户确认进入了 CarPlay 页面**。22:47:45 用户回原车主界面，
    车机发 `changeModes`（take 主屏 500/500）；手机仍回「手机持有」，之后点图标 6 次都回不到 CarPlay，用户反馈一致。
  - **结论：** 无画面与要帧风暴是资源仲裁问题，不是码流问题。车机以 userInitiated 持有主屏时，手机宣称持有会被无视；
    手机必须先如实承认车机持有，在用户点图标（`requestUI`）时再拿回。另见：用户断开时事件通道未关闭，22:48:05
    新一轮 RECORD 后车机把新旧两路一起 reset；车机首个 timesync 请求与后续请求的时钟基准不同。
- **对应修改（未上车验证）：**
  - 新增手机侧资源仲裁状态：`/info modes` 中 userInitiated 的 take 记为车机持有，`changeModes` 的 take/borrow/
    untake/unborrow 按请求更新，`requestUI` 时拿回主屏（约束 never 时不抢）；`modesChanged` 按当前归属上报。
  - 撤销同尺寸持续要帧即转码（只记日志）；转码编码器改为请求 Baseline。
  - 断开时一并关闭事件通道与计时服务。
  - timesync 漂移遇超过 1 小时的跳变时换基准。
  - 之前把设备名「17 Pro Max」判断为换了手机，这是错的：报告显示手机仍为 `M098FE`，该名称是手机向车机报告的设备名。
- **拿回主屏生效，开启声音断链（2026-11-01 23:01–23:03，报告 `d6111d57…`，remote/debug APK `b1d17eee…`，手机仍为 `M098FE`）：**
  - **23:01:52 一轮：** `/info modes` 主屏 500/500，手机如实回「主屏=车机」。车机先要关键帧 20 次（同尺寸 1280×720 透传，
    只记日志不转码）。23:02:00 用户点 CarPlay 图标（`requestUI`），手机回「主屏=手机」，**0.5 s 后开始收到触控**（共 10 条），
    此后不再要帧；CarWith 开始播放音乐。资源仲裁的拿回路径在车上生效。
  - 23:02:31 用户在手机上点「开启声音」：音频 SETUP 在主线程发出，`AUDIO: 通道启动异常 - null`（按钮在主线程直接调用，推断为
    没有 message 的 `NetworkOnMainThreadException`；新版日志会带异常类名）。抛出时报文已加密、计数已前移，0.6 s 后车机关闭控制通道并 reset 事件通道与屏幕数据口，会话结束。
  - **23:02:42 重连一轮：** 等邀请 4 s 超时（广播可见才 2.6 s），邀请在开始等待 6 s 后才到；mDNS 一直开着，清缓存后不再重报
    `_airplay._tcp`，最终走网关兜底连入。`modes` 主屏 100/100，手机报「主屏=手机」，但车机停在原车界面持续要帧；
    23:02:53 点图标时手机状态没变，重发同样的 `modesChanged`，车机无反应。用户反馈车机断电重启后再连能进入，退回主界面后回不去。
- **对应修改（未上车验证）：** 手机上点「开启声音」改走后台线程，主线程上的 RTSP 请求在加密前拒绝；`requestUI` 时若主屏本就归手机，
  先报一次让出、200 ms 后再报拿回；等邀请上限 4 s → 9 s（覆盖可见 3 s、重公告、再宽限 3 s）；mDNS 清缓存时停掉并重开发现。
- **回原车主界面后切不回（2026-11-01 23:08–23:23，报告 `4e27999a…`；23:08/23:11 两轮为 APK `b1d17eee…`，23:22 一轮为 `9e97beb9…`，手机仍为 `M098FE`）：**
  - 三轮现象一致：开场 `/info` 主屏 500/500，手机回「主屏=车机」，车机持续要关键帧；用户点图标（`requestUI`），手机回「主屏=手机」，
    随即有触控、要帧停止（23:11 一轮触控 1325 条）。用户回原车主界面时车机发 `changeModes`（take 主屏 500/500），手机回「主屏=车机」。
    之后再点图标，手机回「主屏=手机」，**车机既无触控也不再要关键帧**，停在原车界面。23:22 一轮（新包）对后续点击改为先报让出、200 ms 后
    再报拿回，共 10 次，同样无反应。
  - 23:22:49 那次 `requestUI` 带 `url`（12 字符），其余不带参数；带不带都能在开场拿回，与能否二次进入无关。
  - CarWith 透传码流只有首个 IDR 内联 SPS/PPS，参数集仅在开流时随 VideoConfig 发送一次。
  - 新包上 4 s 等邀请、音频补启主线程两处问题未再出现：23:22 一轮收到邀请 0 ms 即连入，音频随连接启动。
- **对应修改（未上车验证）：** 每次 `requestUI` 拿回主屏后，在下一个 CarWith IDR 前重发 VideoConfig，并用解析器缓存给该 IDR 内联 SPS/PPS
  （假设：车机回原车界面时拆掉了解码器，再进入时只等参数集）。拿回 3 s 后记一行「车机触控 +N、要关键帧 +M」，用于区分仲裁未生效与解码失败。

## 奇瑞艾瑞泽 8 雅（2022 款）：手机主动连入全部快速失败、车机未回连（2026-11-02 18:32–18:36，UTC+8，remote 实时日志）

手机小米 `M2102J2SC`，Android 13（SDK 33），HyperOS `OS1.0`，ROM `V816.0.4.0.TGACNXM`；CarWith `4.0.4-20260522`（104000004），
小米 CarLife `8.6.8`（260）；应用 remote/debug `0.1.3-rd-diag3-debug`。车型由用户确认为 2022 款艾瑞泽 8 雅，用户报车机版本
「2.0.4」，与 10-31 那台的固件 `M1E_IC2172/82_03_21.387_250619_R` 是否同一版本无法对应。证据为调试桥实时日志，经只读 API 脱敏
（设备名/地址为占位符），原文不入库。

- **三轮均停在蓝牙阶段**（各约 57 s、39 s、98 s 后由用户取消），没有 iAP2、热点凭据或媒体。每轮都先在本机注册 `…cafe` iAP2 监听与
  CarPlay 能力 UUID 并开始监听；第三轮注册（18:35:15）早于配对完成（18:35:21），顺序与 10-31 成功路径一致。
- **车机不提供 `…caff`：** 18:34:37 SDP 实时查询完成（295 ms），8 项服务为 SPP、A2DP 接收、AVRCP、HFP、0x1133（MAP 通知）、
  `4de17a00-52cb-11e6-bdf4-0800200c9a66`、`ec884348-cd41-40a2-9727-575d50bf1fd3` 及一项 0x0000，与 10-31 那台同样有 `ec884348…` 而无 `…caff`。
- **手机主动连入 34 次全部失败**（第二轮 6 次、第三轮 28 次），都在 43–127 ms 内 `IOException reason=READ_FAILED readRet=-1`；
  如此之快与 SDP 找不到服务一致，重试不会改变结果。
- **车机始终没有回连：** 三轮 `incomingAccepted=0`。日志无法反映用户是否在车机上点选了手机；10-31 的成功均为车机回连，且需用户在车机
  蓝牙列表手动点手机。
- **配对不稳定：** 第一轮 `BONDING→NONE`；第二轮 18:34:37 配对完成，18:34:59 断开后到 18:35:15 第三轮开始时目标已不在已配对列表，
  随后重新配对。应用代码无 `removeBond`，由用户还是车机删除未定。
- 当时目标未配对，日志在「目标不在已配对列表」后又写「没有已配对的蓝牙设备」，而手机上另有 7 台已配对设备，属误导。

**对应修改（未上车验证）：** 对未声明 `…caff` 的车机，出站在 1 s 内 `READ_FAILED` 后改为等车机回连：带 `ec884348…` 时首次即转，
否则连续 3 次；之后每 60 s 才试一次出站，不再每 3 s 一次，也不做配置文件断开对照。声明 `…caff` 的车机、较慢或其它原因的失败不受影响；
帕萨特这类首连成功的车机不会进入此路径。转入时日志与界面提示「请在车机的蓝牙或 CarPlay 设备列表中点选本机」；指定目标未配对时不再
误报「没有已配对的蓝牙设备」。是否因此连上，需同一车机在完整重启中控、两侧删除配对、先启动 mcarplay、再由车机点选手机后复测。

- **修改包复测（18:53–18:56，remote 日志；测试包 SHA-256 `249f5b4e…`，日志版本串仍为 `0.1.3-rd-diag3-debug`）：** 新逻辑按预期生效——
  第二、三轮各只在配对后连一次，75 ms / 174 ms `READ_FAILED` 即转入等待并给出提示，第三轮此后只在 60 s 后探测一次（18:56:53，75 ms 失败），
  不再每 3 s 重试。**车机仍未回连**（`incomingAccepted=0`），能力记录均在配对前注册。配对依旧不稳：第一轮 `BONDING` 持续约 35 s 后随 ACL
  断开回到 `NONE`；第二轮配对成功，用户取消、车机蓝牙断开后，第三轮开始时目标又不在已配对列表。日志不能说明用户是否在车机上点选了手机、
  车机是否显示支持无线 CarPlay，也不能说明配对由谁删除。

## 奇瑞艾瑞泽 8（2022 款，10-31 同一辆）：删除配对后首轮出画，用户断开后车机认证与链路无应答（2026-11-02 19:18–19:22，UTC+8，remote 实时日志）

手机小米 `2509FPN0BC`，Android 17（SDK 37），HyperOS `OS4.0.4.0.XPBCNXM`，CarWith `4.0.23-20261016`（104000023），小米 CarLife `8.8.5`（274）；
应用 remote/debug `0.1.3-rd-diag3-debug`（`fix/chery-inbound-wait` 测试包）。用户反馈此前删除了车机蓝牙配对，「只在开始连上一次」。

- **第一轮成功：** 19:18:53 车机回连 `…cafe`，MFi 32B 应答、`0x5703`、加入热点、AirPlay 配对/SETUP/RECORD 均完成，19:19:11 发出 CarWith 首帧，
  约 9 s 内发送 170 帧。19:19:20 以 `USER_STOP` 结束（手机断开按钮或调试桥 `stop_connection`，二者在设备日志中无法区分）。
- **第二轮（19:21:23 车机回连）：** 链路同步与 `0x1d01` 正常，32/20/16B 三次 MFi 挑战车机都只回链路 ACK、不回 `0xaa03`，之后 `0x5702` 无 `0x5703`，
  19:21:53 车机关闭 RFCOMM。与 10-31 12:50 原厂崩溃后「认证共享锁」的现象一致。
- **第三轮（19:22:15 车机回连）：** 手机每 500 ms 发 iAP2 链路 SYN，车机 28 s 内无任何应答，「链路协商超时」。
- 本轮没有任何车机 ADB 操作；10-31 起对车机的操作仅为重启 CarPlay 服务与经用户授权的中控重启，没有持久改动。
- 另见：车机回连会话进行中，出站客户端仍按本轮候选列表走到该车机并尝试一次 `…caff`（19:19:12、19:21:39），因为
  `BtSessionGate` 只在每轮列表开始时检查。该尝试 100 ms 内失败，是否影响车机未知。

## 奇瑞艾瑞泽 8（2022 款，10-31 同一辆）：真 iPhone 无线 CarPlay 的断开时序（2026-11-02 19:49–19:52，UTC+8，车机 ADB logcat）

车机 `G6SH_r8a7795`，Android 9，固件 `M1E_IC2172/82_03_21.387_250619_R`，19:44 刚重启；车机无 root，只取 logcat（main/system/crash），
原文含定位与设备序列号，仅存本机临时目录，不入库。手机为用户提供的真 iPhone（型号与 iOS 版本未记录）。用户操作：未在 iPhone 上忽略此车时
连不上，忽略后重新配对；连上后先关 iPhone 蓝牙（会话不受影响），再关无线局域网（会话断开）；之后重新打开两者即自动重连。

### 真 iPhone 连接全过程（逐步，19:49:38–19:51:44，车机 ADB logcat）

以下按时间顺序列出同一次会话（会话时长 106 s、`noErr` 结束）在车机日志中的每一步；「+」为距用户在车机蓝牙设置点选 iPhone 的秒数。
地址、热点名与口令已略去。末列为 mcarplay 在 2026-11-02 23:36 复测（APK `a029717a…`）中的对应表现。

| 步骤 | 时刻 | 车机日志证据 | 说明 | mcarplay 现状 |
|---|---|---|---|---|
| 1 点选 | 38.073（+0） | `connectWirelessCarplay: iPhone` → 38.441 `FlcBsmSockConnect` | 车机发起蓝牙 SPP 连向手机的 iAP2 服务；手机不主动连车机 | 相同（手机主动连入在该车上 45 ms 内 `READ_FAILED`，改为等车机回连） |
| 2 iAP2 识别 | 44.422–44.522（+6.4） | `Device_StartIdentificationMessage` → `Accessory_IdentificationInformationMessage`（含 `BluetoothTransportComponent`、`WirelessCarPlayTransportComponent`）→ `Device_IdentificationAcceptedMessage` | 点选到识别约 6 s，为车机侧链路建立耗时 | 相同 |
| 3 蓝牙 MFi 认证 | 44.588–45.399（+7.3） | 证书 608 B → `Accessory_AuthenticationResponseMessage sem_wait` 44.875 → `sem_post` 45.307（0.43 s）→ `iAP AUTHENTICATION_PASS` | 一次挑战即通过；车机芯片为 MFi Auth 3.0，摘要 32 字节 | 修改后相同：只发一次 32 B，0.55 s 收到签名（此前先发 20/16 B，芯片挂起约 35 s） |
| 4 热点凭据 | 45.404 | `Device_RequestAccessoryWiFiConfigurationInformationMessgae` → `Accessory_WiFiConfigurationInformationMessgae`（SSID、口令、`securityType = 2`、`channel = 149`） | iPhone 认证后立即请求车机热点信息（0x5702 → 0x5703） | 相同 |
| 5 车机起 AirPlay | 45.458 | `Registering Bonjour _airplay._tcp. port 7000`、`AirPlay servers started` | 车机在发出凭据的同时开 AirPlay 服务 | 相同 |
| 6 入网 | 49.262（+11.2） | `OnApLinkedStaJoin` | 拿到凭据约 3.9 s 后加入热点 | 相同；手机系统 WLAN 保存过该热点时会以系统身份入网并成为默认网络（无互联网） |
| 7 车机连手机 ctrl | 入网后 | 车机以 `hostName=iPhone.local.` 连 iPhone 的 `_carplay-ctrl` | 车机按手机广播的 ctrl 服务回连 | 相同（手机广播 `_carplay-ctrl._tcp`） |
| 8 配对 | 53.009–53.266（+15.2） | `Control pair-setup HK, type 0` ×3、`Control pair-verify 1/2` | 车机重启后首连做完整 pair-setup（M1/M3/M5）再 pair-verify；19:55、19:57 重连只走 pair-verify | 修改后配对类型相同（`X-Apple-HKP: 0`；原为 `type 2`）；**不同**：mcarplay 每次会话都做完整 pair-setup |
| 9 会话内 MFi | 53.276–53.717 | `MFi _requestProcessAuthSetup` → `MFiSAP_Exchange start/end`（0.44 s） | pair-verify 后、会话开始前做 `/auth-setup` | 修改后相同（0.47–0.51 s，证书 608 B、签名 64 B） |
| 10 会话开始 | 53.789–53.910（+15.8） | `AirPlay session started: From=iPhone … T=WiFi C=?`、`HID started`、`link_BindPort iap2_wificarplay_port` | 只记一次 `session started` | 修改后 `From=iPhone`；补发 RECORD 时可能记两次（重复启动是待验证的崩溃诱因） |
| 11 初始模式 | 53.969 | `Modes changed: screen accessory …, mainAudio accessory …, speech n/a (none)` | iPhone 起步时屏幕与主音频都留给车机 | **不同**：mcarplay 不经此阶段，约 2 s 后直接 `screen controller / mainAudio controller` |
| 12 网络 iAP2 识别 | 54.028 | `field_put_VehicleInformationComponent`、`field_put_LocationInformationComponent` | 经 AirPlay 内的 iAP2 链路再做一次识别 | 相同（23:36 为 39.254）；部分会话该链路未到 NORMAL |
| 13 车机关蓝牙 | 54.041–54.130（+16.0） | `CarplayService_DisableBluetooth`、`CarPlayConnected and setBtDisable`；54.574 ACL 断开 | iPhone 在会话开始约 0.13 s 后发 `disableBluetooth`，会话改走纯 Wi-Fi | 修改后相同 |
| 14 隧道 MFi 认证 | 54.197–54.752（+16.7） | 证书 608 B → `sem_wait` 54.230 → `sem_post` 54.677（0.45 s）→ `Option_WifiCarplay_Wifi AUTHENTICATION_PASS 2` | 网络 iAP2 一次挑战即通过 | 修改后相同（只发一次 32 B，0.48 s；此前先发 20 B，挂起约 37 s 并排队） |
| 15 接管屏幕与主音频 | 55.366–55.549（+17.5） | `Modes changed: screen controller …`（55.366）→ `mainAudio controller`（55.539）→ `ScreenStreamStart`、`video stream status … 0` | 会话开始约 1.5 s 后才接管并出画 | **不同**：mcarplay 的屏幕流在会话开始前（39.063）就已启动 |
| 16 主音频按需 | 58.066（+20.0） | `Main audio setting up AAC-LC/44100/2 for media` | 有媒体播放时才建主音频流 | **不同**：mcarplay 会话开始 0.1 s 即建主音频并全程保持 |
| 17 辅音频（提示音） | 19:50:07.663–13.579 | `Alt audio setting up AAC-ELD/48000/1` → `[duer]Teardown` → `Alt audio torn down` | 约 6 s 的提示音单独建流、单独拆流；19:55、19:57 两次会话没有 | 不建辅音频（与崩溃无关，见下） |
| 18 暂停时拆主音频 | 19:50:30.502 / 19:50:50.311 | `[duer]Teardown` → `Main audio torn down`；20 s 后 `Main audio setting up …` | 媒体停止即拆流，恢复播放再建；会话与屏幕流保持 | **不同**：mcarplay 不中途拆主音频 |
| 19 断开 | 19:51:40.141–.530 | iAP2 `wirelessCarPlayStatus = 0`（0x4E0D）→ .270 第一条 `[duer]Teardown`（屏幕流）→ .494 第二条（整会话，间隔约 220 ms）→ .501 `session ended … noErr` → .530 `AirPlay servers stopped` | 先告知无线不可用，再拆屏幕流，最后拆会话 | 修改后相同（链路未到 NORMAL 时 0x4E0D 无法发送） |
| 20 收尾 | 41.113–44.110 | `CarPlayDisconnected and setBtEnable`；41.346 `OnApLinkedStaLeave`（会话结束后 0.85 s）；44.102 蓝牙适配器 `10->11` 重新开启 | iPhone 立即离开热点；车机恢复蓝牙 | 手机按设置可能留在热点上；离开与否都会崩溃 |
| 21 结束后 | 19:51:41 起 | 无 `Idle for`、无崩溃 | — | **不同**：mcarplay 每次会话结束 +10 s `### Idle for 10 seconds`、+20 s `_PerformPeriodTasks+640` SIGSEGV，原因未定位 |

同日 19:55、19:57 两次 iPhone 重连不再点选：两者都开时 iAP2 报可用（状态 1）→ 入热点 → 车机连 `iPhone.local` → 会话开始，且只走 pair-verify（见下文）。

- **连接（19:49:4x–19:49:55）：** 车机经蓝牙完成 iAP2 后，iPhone 加入车机热点，车机以 `hostName=iPhone.local.` 连 iPhone 的 ctrl，随后
  pair-setup/pair-verify、AirPlay MFiSAP，19:49:53.910 `AirPlay session started: From=iPhone … T=WiFi`，19:49:55 屏幕接收启动。
- **会话中按流拆音频：** 音频结束时 iPhone 单独拆流——19:50:13 `[duer]Teardown` → `Alt audio torn down`，19:50:30 `[duer]Teardown` →
  `Main audio torn down`，会话与屏幕流保持。
- **断开时序（19:51:40）：**
  1. **.141** iAP2 先到（车机蓝牙此时已关，见下，应经 AirPlay 内的 iAP2 隧道）：`SVP_iAP_WirelessCarPlayUpdateCB wirelessCarPlayStatus = 0` → `WirelessCarPlayUpdateStatusCallBack Available=0`，
     即 `0x4E0D WirelessCarPlayUpdate` 置为不可用。
  2. **.270–.475** 第一条 `[duer]Teardown`：只拆屏幕流（`ScreenStreamStop` → `_ScreenTearDown` → `Screen thread exit`）。
  3. **.494** 第二条 `[duer]Teardown`（距上一条约 220 ms）：`HID stopping`、`Main audio torn down`，即整会话拆除。
  4. **.510–.958** 车机自行收尾：连接状态 `Normal_Disconnected(5)` → `StopWirelessCarPlay` → 注销 `_airplay._tcp`、`AirPlay servers stopped`
     → `SVP_iAP_DeactivateDevice`。
  5. **41.345** iPhone 离开车机热点（`AP-STA-DISCONNECTED`）；41.113 车机设置记 `CarPlayDisconnected and setBtEnable`，19:51:44 车机蓝牙适配器
     状态变化。
- **会话期间车机关闭自身蓝牙：** 19:49:54.574（会话开始约 0.7 s 后）iPhone ACL 以 `Adapter State: BLE_TURNING_OFF` 断开；会话结束后
  `CarPlayDisconnected and setBtEnable`，19:51:44 适配器重新开启，蓝牙服务进程号随之变化（19:57 再次变化）。因此关 iPhone 蓝牙不影响会话。
- **配对身份：** 19:49:45 车机记 `Created AirPlay Pairing Identity`（重启后新建；同日 19:19 mcarplay 读到的 `/info pi` 与之不同），首连走
  pair-setup；19:55、19:57 重连只走 pair-verify。用户需先在 iPhone 上忽略此车才能连上，与车机身份更换一致（推断）。
- **只开蓝牙、未开 Wi-Fi（19:54:13–19:54:52）：** iAP2 报 `wirelessCarPlayStatus = 0`，车机状态 6 后停服务，约 39 s 后 ACL 断开。
- **两者都开即自动重连（19:55:14–19:55:28）：** iAP2 报可用（状态 1）→ iPhone 入热点 → 车机连 `iPhone.local` → 会话开始。
- **无拆除请求的断开（19:56:59）：** iPhone 直接离开热点（`AP-STA-DISCONNECTED`），此前无 `0x4E0D` 与 `TEARDOWN`；车机 0.5 s 后由
  `WIFI_AP_STA_LEAVE` 触发 `StopWirelessCarPlay`，先停 AirPlay 服务再拆会话（伴随一条 `kTimeoutErr`），状态 5。19:57:17 起自动重连，19:57:29 会话开始。
  用户此次的具体操作未记录。
- **没有崩溃：** 19:44–19:57 全程 crash 缓冲无记录，匹配 `tombstone` 的只有 SELinux 审计噪声，CarPlay 进程 PID 3652 不变。
- **两种 iPhone 断开对车机都是「先停服务/有序拆除」：** 要么 iPhone 主动 `0x4E0D` + 两次 `TEARDOWN`，要么 iPhone 离开热点由车机自己收尾。
  mcarplay 现在是关闭全部 TCP 后才释放热点，车机先看到连接被断而手机仍在热点上，这条路径 iPhone 两次都没有走过。
- **与 mcarplay 的差异：** mcarplay 断开时不发 `0x4E0D` 不可用、不发 `TEARDOWN`，同时关闭全部 TCP 与蓝牙 RFCOMM；10-31 与今日的崩溃/认证无应答
  均发生在这种断开之后。车机日志只显示 `Teardown` 及所拆部分，不含请求体；按流拆除的请求体格式（`streams` 列表）为按 AirPlay 惯例的推断。
- **认证卡住的直接原因是车机 MFi 芯片 I2C 读不返回（20:00–20:05，同一抓包，另含车机 `dmesg`）：** 车机 iAP2 应答挑战时先取共享信号量，
  再经 `/dev/i2c-4` 写挑战并轮询读取芯片（日志 `i2c_read 133` → 正常约 0.4 s 后到 `143/149/158` 并 `sem_post`）。
  - 19:55:29 **真 iPhone** 的 Wi-Fi 隧道 iAP2 认证（线程 7209）同样停在 `i2c_read 133` 无后续；iPhone 会话不受影响，19:57 重连 BT 认证正常。
  - 20:00:47 iPhone 直接离开热点（无 `TEARDOWN`），车机自行收尾，会话结束原因 `kConnectionErr`。
  - 20:02:23 用户在车机上点选 mcarplay 手机（蓝牙地址与随后 AirPlay 会话 `D=` 相同），车机主动连其 `…cafe`；20:02:26 认证线程 8488 取锁、写挑战后停在
    `i2c_read 133` 不再返回且未释放；车机对后续挑战无处理，20:02:38 手机端关闭 RFCOMM。**此前本次开机内 mcarplay 没有任何连接或断开，车机也没有崩溃。**
  - 20:03:27 再次点选：BT 认证 0.6 s 通过，20:03:38 AirPlay 会话开始，20:03:38.95 车机收到视频；隧道认证（线程 8821）先后两次各等 35 s 超时，
    20:04:48 第三次通过（`Option_WifiCarplay_Wifi AUTHENTICATION_PASS`）。
  - 车机 `dmesg`（20:02:26 之前的条目已被审计日志挤出）记 `i2c-rcar e66d8000.i2c: error -110`（即 `i2c-4`，20:04:00.9）及 `i2c-6` 多次 -110。
  - 结论：「认证锁」是车机读 MFi 芯片挂起、持锁线程不返回所致，真 iPhone 也会碰到；10-31「崩溃后遗留锁」只是其中一种情形的推断，需修正为此。
    车机内部等待约 35 s 超时；手机端在此期间重发的挑战会排队，各再耗 35 s。触发条件未知。
- **mcarplay 断开后复现原厂崩溃（20:11，同一抓包）：** 20:03 的 mcarplay 会话运行约 461 s 后，用户在 mcarplay 点断开：
  20:11:18.558 车机屏幕流先停、18.589 车机读到 mcarplay 关闭蓝牙 RFCOMM（`bt socket closed`）、18.614 会话以 `kConnectionErr` 结束、
  18.643 手机离开热点、18.732 车机才停 AirPlay 服务；19.263 手机以另一 MAC（系统 Wi-Fi 已保存的热点）0.6 s 后重新入网。
  **20:11:39.040（断开后 20.4 s）`SIGSEGV`，`libAirPlay_R14_vehicle.so (_PerformPeriodTasks+640)`，空指针 0xac**——与 10-31 完全相同，
  库 SHA-256 仍为 `9e24ea45…`。CarPlay 进程由 3652 重启为 9935。真 iPhone 当日四次断开（两次有序、两次直接离开热点）均未触发。
- **重启后的进程再次崩溃：** 20:11:51 用户在车机上点选 mcarplay 手机，BT 认证通过，20:11:58 会话开始、20:11:59.95 收到视频；
  **20:12:02.2 `SIGILL`（ILL_ILLOPC）于 Binder 线程的 JIT 代码（`dalvik-jit-code-cache` ← `Binder.execTransact`）**，20:12:03.6 进程退出，
  之后未再拉起（20:13 `pidof` 为空）。这就是用户看到的「出画几秒退出」；20:12:06 手机从系统 Wi-Fi 身份（`.168`）切回 mcarplay 专属网络（`.25`）
  发生在崩溃之后。SIGILL 的原因无直接证据，与 10-31「崩溃后原厂模块不稳定、需重启中控」一致。
- **iPhone 会话开始即发 `disableBluetooth`：** 三次 iPhone 会话分别在 19:49:54.041、19:55:28.893、19:57:29.584（会话开始后约 0.1–0.6 s）
  触发车机 `_AirPlayHandleSessionControl` → `CarplayService_DisableBluetooth Dev_BtAddr=<iPhone 蓝牙地址>`，车机随即
  `CarPlayConnected and setBtDisable` 关闭整个蓝牙适配器，断开后 `setBtEnable` 恢复。车机 `libcarplayserver_R14_vehicle.so` 中该会话控制的类型串为
  `disableBluetooth`、参数键 `deviceID`（静态字符串）。mcarplay 不发此命令，故其会话期间车机蓝牙与 iAP2 RFCOMM 保持，断开时车机多出一路
  蓝牙链路关闭；这是否为崩溃诱因未证实。iPhone 在哪条通道、以何种请求体发送，日志未记录，需按 AirPlay 会话命令惯例实现后上车验证。
- **对应修改（`fix/chery-inbound-wait`，未上车验证）：**
  1. 车机 iAP2/`/info` 自报厂商 CHERY 时（策略规则 `chery.disable-bluetooth`），初始 SETUP 与事件通道建立后、`modesChanged` 前经控制通道
     `POST /command` 发 `{type: disableBluetooth, params: {deviceID: <本机蓝牙地址小写>}}`；发出前即置位，本连接内蓝牙断开（RFCOMM 关闭或 ACL 断开）
     按预期处理、不收会话。其它接收端不发。
  2. 用户断开且会话已激活时，后台按 iPhone 顺序：网络 iAP2 控制会话已建立则先发 `0x4E0D`=0；停本地推流；约 150 ms 后 `TEARDOWN` 屏幕流
     （`{streams: [{type: 110}]}`）；约 150 ms 后 `TEARDOWN` 会话（空体），各等应答最多 1.5 s；之后执行原收尾。会话 `TEARDOWN` 未得 200 时先释放车机热点
     再收尾（模仿 iPhone 直接离网）。期间再点断开或发起新连接立即收尾。车机掉线等非用户断开不变。
  3. MFi 挑战（蓝牙与网络隧道两路）：该车机记忆中成功过的长度等待窗口延长到 40 s（车机内部约 35 s 超时），静默过的仍缩短，未知长度照旧。
  需同一车机验证：会话开始后车机是否关蓝牙且会话保持；断开后 30 s 内车机是否不再崩溃、能否直接重连。
- **修改包实车复测（2026-11-02 20:43–20:46，UTC+8，车机 ADB logcat；remote/debug APK `b42cbef3…`，手机小米 `2509FPN0BC`）：** 中控 20:39 重启后车机
  CarPlay 正常。20:44:18 车机点选 mcarplay 手机，BT 认证通过，20:44:31.773 会话开始，**20:44:31.929 车机执行 `CarplayService_DisableBluetooth`
  并 `setBtDisable`**，蓝牙适配器关闭，会话保持（用户确认车机蓝牙已关）。20:45:09.927 屏幕流 `[duer]Teardown`、20:45:10.221 会话 `[duer]Teardown`，
  **会话结束原因 `noErr`**（此前为 `kConnectionErr`），随后车机停 AirPlay 服务、手机离开热点、车机 `setBtEnable`，与真 iPhone 有序断开的车机侧序列一致。
  **但 20:45:30.293（断开后约 20 s）仍 `SIGSEGV`，`_PerformPeriodTasks+640`、空指针 0xac**，CarPlay 进程重启。可排除蓝牙 iAP2 链路与断开顺序为唯一诱因。
  仍存差异：① 车机记 `mAutoReConnectMacAddress = AA:BB:CC:DD:EE…`，即 mcarplay SETUP `macAddress` 的占位值，真 iPhone 为其真实 Wi-Fi 地址；
  ② 网络 iAP2 认证再次停在车机 MFi 芯片读取（`sem_wait` 无后续），`0x4E0D` 不可用未送达车机；③ 手机系统 Wi-Fi 仍保存车机热点，离开 0.7 s 后以另一 MAC 重新入网。
- **对应修改（未上车验证）：** CHERY 车机（规则 `chery.real-wifi-mac`）的会话 SETUP `macAddress` 改填本机在车机热点上的 Wi-Fi 地址：取控制连接本地地址所在接口，
  依次用接口硬件地址、sysfs 直读、Shizuku 读 sysfs、EUI-64 链路本地 IPv6 反推；都失败时保留占位并记日志。其它接收端不变。
- **SETUP `macAddress` 修改包行车实测（2026-11-02 20:57–22:01，UTC+8，车机 ADB logcat；remote/debug APK `0e8378f5…`，手机小米 `2509FPN0BC`；
  中控 20:51 重启，固件不变）：** 只有车机侧日志，手机端日志未取得。
  - 20:58:15 手机以系统 Wi-Fi 已保存热点的身份（`1e:9a:…`）入网，随后会话开始；车机 `mAutoReConnectMacAddress = 1E:9A:…`，与热点终端 MAC 一致，
    **占位值问题已消除**。会话在行车中持续 **1661 s**（约 28 min），视频 `Glitches 7%, 3 total`。
  - 21:26:05 用户断开：屏幕流 `[duer]Teardown` → 会话 `[duer]Teardown`，**`AirPlay session ended … Reason=0 noErr`**，车机报 `Normal_Disconnected`、停
    AirPlay 服务；21:26:16 手机离开热点。**21:26:25.79（断开后约 20 s）仍 `SIGSEGV`，`_PerformPeriodTasks+640`、空指针 0xac**，进程 5892 → 10255。
    因此 SETUP `macAddress` 不是崩溃诱因；蓝牙释放、有序断开、真实 MAC 三项均已与 iPhone 一致仍崩溃。
  - 21:26:32 手机重新入网，21:26:41 新进程上 pair-setup/pair-verify 通过、会话开始并再次 `DisableBluetooth`（`Dev_BtAddr` 为 mcarplay 手机）；
    21:26:54 会话以 **`kConnectionErr`（Dur=13 s）** 结束，结束前车机认证线程在连续 `i2c_read`，`[duer]Teardown` 未出现（非有序断开，发起方未知）。
    **21:27:14（结束后约 20 s）重启后的进程 10255 同样 `_PerformPeriodTasks+640` 崩溃。** 即该崩溃在 noErr 与 kConnectionErr 两种结束后都会出现，固定约 20 s。
  - 22:00:53 一个新 MAC（`a6:5e:…`）入网，抓包至 22:01:52 未见 AirPlay 会话；ADB 随即断开。
- **中控重启后需在车机上点手机、偶发 pair-setup `bad setup code`（2026-11-02 22:02–22:17，UTC+8，车机 ADB logcat；APK `0e8378f5…`）：**
  - 22:02 中控重启后手机蓝牙（通话/音乐）自动连上，但车机没有发起 CarPlay（无 `connectWirelessCarplay`、手机未入热点）；此前崩溃时车机已清空
    `mAutoReConnectMacAddress`。22:15:28 用户在车机蓝牙设置点手机后车机才连 `…cafe`。
  - 22:15:30 iAP2 认证通过、22:15:32 入网，22:15:40 pair-setup 只走到 M3：**`### Pair-setup server bad setup code`**，随后 pair-verify 报
    `unknown peer`；车机此后未再收到配对请求，22:16:00 `WIRELESS_CONNECT_TIMEOUT` 收尾。此前所有抓包里同一固定码 `3939` 的 pair-setup 均成功，
    22:16:49 第三次点选又一次通过（M1/M3/M5 + verify），会话开始并 `DisableBluetooth`。
  - 判断：SRP 证明对 A、B、S 的补零/去零编码与车机约定不一致时，只在其中某值首字节为 0（各约 1/256）时暴露，与「偶发一次、重试即好」吻合；
    车机具体用哪种编码无直接证据。
- **对应修改（离线通过，未上车验证）：** SRP 客户端重选私钥，直到 A 与 S 均为满 384 字节（补零与否编码相同）；接收端 B 首字节为 0 时
  在提交证明前重发 M1 换 B（最多 3 轮）。模拟接收端新增逐项反向的编码约定，40 轮全部通过；关闭重选时用例失败。
- **用户反馈（22:19）：** 连上后手机走车机热点 Wi-Fi、无互联网。抓包中会话入网 MAC 一直是系统已保存热点的身份（`1e:9a:…`），即手机系统 Wi-Fi
  连着该热点，而不是 mcarplay 的应用专属网络。
- **崩溃前的「Idle」与 type-130（2026-11-02，同一车机，对照当日真 iPhone 抓包）：** mcarplay 每次会话结束（20:11、20:45、21:26、22:27、22:28，
  `noErr` 与 `kConnectionErr` 都有）后，车机 +10 s 记 `### Idle for 10 seconds`，+20 s 在 dispatch 工作线程 `_PerformPeriodTasks+640` SIGSEGV
  （22:28:51 一次直接记 `Idle for 20 seconds` 后同毫秒崩溃）。当日真 iPhone 三次会话结束（19:51 `noErr`；19:57、20:00 iPhone 先离热点、`kConnectionErr`）
  都没有 `Idle` 也没有崩溃。会话开始时只有 mcarplay 触发车机 `### Unsupported stream type: 130`（20:03、20:11、22:16），iPhone 从不请求该流类型。
  推断（未证实）：车机对不支持的 type-130 SETUP 留下了未清理的状态，会话结束后其空闲检查在 20 s 时访问已释放对象。
- **对应修改（离线通过，未上车验证）：** CHERY 车机（规则 `chery.no-iap-tunnel`）不再 SETUP type-130 iAP 隧道；其它接收端不变。需验证会话开始不再出现
  `Unsupported stream type`，结束后无 `Idle for` 与崩溃，触摸照常。
- **不建 type-130 的修改包实车复测（2026-11-02 22:40–22:46，UTC+8；APK `ce466185…`，车机 ADB logcat + 调试桥手机日志）：** 中控 22:39 重启。
  22:44:08 会话开始，手机记「不 SETUP iAP 隧道」，车机**未再报** `Unsupported stream type`，`DisableBluetooth` 生效，视频与音频启动。
  22:45:03 用户断开：手机按 iPhone 顺序发 `0x4E0D`（本次经隧道送达）→ 屏幕流 `TEARDOWN` 200 → 会话 `TEARDOWN` 200，随后关闭控制连接；车机记 `noErr`。
  **22:45:24（+21 s）仍 `_PerformPeriodTasks+640` SIGSEGV**（只在 crash 缓冲区，本次 main 缓冲区无 `Idle for` 行）。**type-130 假设被否定。**
- **同一车机 iPhone 与 mcarplay 会话的车机 AirPlay 日志差异（行模板去数字后比对）：** 只有 iPhone 有：`session started: From=iPhone`（mcarplay 为
  `From=`，空）、`MFi _requestProcessAuthSetup` / `MFiSAP_Exchange`（会话内 auth-setup）、`Alt audio setting up AAC-ELD`（辅音频流）、
  modes 中 `speech n/a (none)`（mcarplay 为 `(?)`）。这些是剩余的可见差异，与崩溃的关系未知。
- **其它观察：** 中控重启后车机立即回连手机 `…cafe`（22:40:20），手机 22:40:23 才开始监听，车机等满 60 s 超时；车机 CarPlay 进程崩溃后曾卡在
  `mConnectStatus = 1`（22:29:38 起），之后点选一律 `return!`，需重启中控。
- **来源名与 speechMode 修改包实车复测（2026-11-02 22:57–22:58，UTC+8；APK `5909a4db…`）：** 发现 mcarplay 的 bplist 把负整数写成 1 字节（`speechMode=-1` → 0xFF），
  车机按无符号读成 255；改为负数一律 8 字节。CHERY 车机控制通道请求加 `X-Apple-Client-Name: iPhone`、`X-Apple-ProtocolVersion: 1`（车机 AirPlay 库含这两个头名）。
  复测中车机记 **`session started: From=iPhone`** 与 **`speech n/a (none)`**，两项与真 iPhone 一致。22:58:15 有序断开、`noErr`；
  **22:58:35（+20 s）仍 `_PerformPeriodTasks+640` SIGSEGV**。来源名与 speechMode 均非崩溃诱因。
  会话结束统计中 `Time Sync` 的 max/avg offset 为 INT_MAX 在 iPhone 会话里同样出现，不是差异。
  剩余可见差异只有：会话内 MFi `auth-setup`（`MFiSAP_Exchange`）与辅音频流（`Alt audio setting up AAC-ELD`）。
- **配对类型与会话内 auth-setup 修改包实车复测（2026-11-02 23:04–23:12，UTC+8；APK `b18cc3db…`）：** CHERY 车机 pair-setup/pair-verify 改发 `X-Apple-HKP: 0`
  （车机对 iPhone 记 `pair-setup HK, type 0`，对 mcarplay 原 `2` 记 `type 2`），pair-verify 后、SETUP 前发 `POST /auth-setup`（0x01 + X25519 公钥）。
  23:04:58 第一次点选时车机 iAP2 认证停在 `Accessory_AuthenticationResponseMessage sem_wait` 两分钟以上，需重启中控。重启后 23:11:22 车机记
  **`pair-setup HK, type 0`** 与 **`MFiSAP_Exchange start/end`（0.47 s，iPhone 为 0.44 s）**，会话正常。23:12:08 有序断开、`noErr`；
  **23:12:29（+20 s）车机记 `### Idle for 20 seconds` 后同毫秒 `_PerformPeriodTasks+640` SIGSEGV**。配对类型与 auth-setup 均非诱因。
  真 iPhone 会话结束后约 0.8 s 即离开热点、无崩溃；mcarplay 离开热点与否（20:11 立即离开、21:26 11 s 后离开）都崩溃，故「断开后手机需继续应答计时」不成立。
  车机日志中与 iPhone 的可见差异只剩辅音频流（`Alt audio setting up AAC-ELD`）。
- **MFi 挑战长度与车机芯片挂起（2026-11-02 全天车机日志 + 调试桥手机日志）：** 车机为 MFi Auth 3.0 芯片（iPhone auth-setup 时车机记
  `Using MFi Auth v.3 chip`、`inDigestLen = 32`）。真 iPhone 每路认证一次、约 0.45 s 通过。mcarplay 的网络隧道按基线先发 20B
  （`TUNNEL_MFI_BASELINE = 20/32/16`），车机认证线程 `Accessory_AuthenticationResponseMessage sem_wait` 约 35–37 s 才返回，其后 32B/16B 排队
  （20:03、20:44、20:59、22:44、22:57、23:11）；蓝牙路径的长度记忆一度把 32B 记为「被拒」，23:20:50 蓝牙首发 20B 后车机认证线程挂死、dmesg 记
  `i2c-rcar e66d8000.i2c: error -110`，车机 30 s 后超时。22:42、23:04 等「点了没反应 / 需重启中控」均在非 32B 挑战之后。
- **对应修改（离线通过，隧道部分上车中）：** CHERY 车机（规则 `chery.mfi-32-only`）蓝牙与隧道两路 MFi 挑战都只发一次 32B、等 40 s、不读写长度记忆。
- **崩溃与挂起认证无关（更正）：** 曾观察到 22:45、22:58、23:12 三次会话结束时都有未完成的隧道认证，但 20:11 与 21:26 两次崩溃前隧道认证早已通过
  （20:04:48、20:59:37 `AUTHENTICATION_PASS`），会话结束时无挂起，仍在 +20 s 崩溃；故「挂起认证导致崩溃」不成立。
- **断开后车机侧 TCP 与停止序列（2026-11-02 23:27–23:30，车机 `/proc/net/tcp*` 每秒采样）：** 会话中车机持有手机 3 条 TCP（`7000` 控制、事件、屏幕数据）。
  23:29:23 会话 `noErr` 结束，两条流连接即刻关闭，控制连接 23:29:24 进入车机侧 `TIME_WAIT`；**会话结束 1 s 内已无任何到手机的 TCP 连接**，
  但 23:29:33 仍记 `Idle for 10 seconds`、23:29:43 `Idle for 20 seconds` 并 SIGSEGV。车机停止序列（`StopWirelessCarPlay` → `DeactiveCarPlay` →
  `carplayserver_stop` → `AirPlay servers stopped` → `CFRunLoopRun end` → `DeactiveWirelessCarPlay end`）与真 iPhone 19:51:40 逐行一致，
  仅 `DeactiveWirelessCarPlay linkid` 为 1（iPhone 为 2）。同一会话车机记两次 `session started`（第二次 `C=AAC-LC`，对应补发 RECORD），
  但 20:03、20:44、22:44、22:57 只记一次的会话同样崩溃；仅凭 started 日志条数不能排除重复 RECORD，见 11 月 3 日补充。
- **当晚结论：** 已对齐并在车上验证的差异：蓝牙释放、有序断开、真实 MAC、type-130、来源名、speechMode、HKP、auth-setup、MFi 32B；
  断开后 +20 s 的 `_PerformPeriodTasks` 崩溃仍在。车机 CarPlay 进程崩溃后约 5 s 自动重启并能回连。
  **更正：** 按上文「真 iPhone 连接全过程」逐步对照，仍有三处行为差异未试：① iPhone 起步时屏幕与主音频都留给车机（`accessory`），约 1.5 s 后才接管；
  ② 主音频只在媒体播放时建立、暂停即拆（会话结束时未必有主音频流），mcarplay 全程保持；③ iPhone 重连只走 pair-verify，mcarplay 每次完整 pair-setup。
- **MFi 32B 固定修改包实车复测（2026-11-02 23:36–23:40，UTC+8；APK `a029717a…`，车机 ADB logcat + 调试桥手机日志）：** 23:36:25 车机点选，
  蓝牙 0xAA02 32B（一次、窗口 40 s）0.55 s 收到 0xAA03，车机芯片读取约 0.43 s；auth-setup 511 ms；23:36:38 会话开始，隧道 0xAA02 32B 一次、0.48 s 收到签名，
  车机记 `Option_WifiCarplay_Wifi AUTHENTICATION_PASS`。点选到出画约 12 s，全程无芯片挂起。会话 204 s（触摸 40 次），23:40:02 有序断开 `noErr`；
  **23:40:22（+20 s）仍 `Idle for 20 seconds` 后 SIGSEGV**。本会话网络 iAP2 控制会话未建立（车机 SYN marker 达 #200、链路 DEAD），0x4E0D 未发；
  而 22:45 等会话链路为 NORMAL、0x4E0D 已送达同样崩溃，二者无关。

### 原厂断开崩溃的静态分析与单次 RECORD 候选（2026-11-03，未上车）

对与上文车机一致的 ARM64 `libAirPlay_R14_vehicle.so`（SHA-256 `9e24ea4577c7eac52d0799bd88647a1a8bea561a179e54bafa7afe7c45b5438d`）
做静态分析，并复核 13 份历史崩溃记录；未运行或修改原厂库，也未操作车机。

- `_PerformPeriodTasks+640` 的 `0x3a420` 从 `[x8+0xac]` 读取字段；13 份崩溃的 `x8=0`。同一函数先从 `session+0x10` 取 server 引用，
  Finalize 会清零该引用。server 的 `+0xac` 默认值为 20 秒，会话将其换算为空闲阈值；两份现场计时寄存器分别约 20.001 / 20.002 秒。
  23:29 日志在 Finalize 后仍出现 Idle 10 / 20 秒并崩溃，说明周期回调未随会话彻底退役。
- 原厂 SessionStart 每次成功都会新建定时器并覆盖 `session+0xd8`，TEARDOWN/Finalize 只能取消当前句柄；若同一 session 成功 Start 多次，
  较早的定时器可能遗留。23:27 会话有两次 started 后崩溃；其他崩溃会话只见一次 started，缺少同一 session 的实际 Start 和定时器计数。
  **更正上文：重复 RECORD 未被排除，是优先验证的触发候选；不能声称已证明全部现场均由它触发。**
- 候选在 `manufacturer=CHERY`、`model=Tiggo`、AirPlay `srcvers=320.17.7` 同时匹配时，同一连接只发一次 RECORD；不同车机维持旧行为。
  并发调用共享结果，超时/拒绝后不在原连接重发；首次 RECORD 未确认则终止本轮。`srcvers` 是栈版本，并非完整车机固件标识。
- 有序停止时禁止新业务请求，终止本代心跳，屏幕推流停止接收新帧但数据 socket 暂留至 TEARDOWN；允许关闭所需的 iAP 通知。
  音频初始化与资源声明按连接代次过滤迟到工作。候选同时包含这些收尾调整，若实车不再崩溃，仍需单变量对照才能归因于单次 RECORD。
- **待实车验证：** 从干净的车机 CarPlay 进程起步，核对策略命中及单次 RECORD，检查画面、声音、触控；手动断开、动态开启声音与异常掉网后各观察至少 60 秒。
  理想情况下记录同一 session 的 Start、timer 创建/取消与 Finalize。尚未验证此候选解决原厂崩溃或避免音频回归。

## 2026-11-03：VW4211 手动断开后的重连、配对窗口关闭与主屏回切

- **环境与证据：** 用户提供的本地报告 `9acfb6ca…`，生成于 2026-11-03 22:14:15（Asia/Shanghai）；当前进程 `35328f0c`，
  `0.1.3-rd-diag3-debug` / APK `a029717a…`。手机小米 `M098FE`，CarWith `4.0.23-20261016` / `104000023`，
  小米 CarLife `8.8.5` / `274`；HyperOS 版本未在本次证据摘要中确认。接收端 `VW4211` / `fv=5739` / `sourceVersion=320.17.3`。
  原始报告含隐私数据，仅在本地读取，不入仓；本节不保留网络名、地址、凭据、密钥或原始协议载荷。
- **复现与用户反馈：** 建立连接、返回原车主界面、再次点 CarPlay 图标；再重复手动断开与连接。用户反馈断开本身不再导致车机异常，
  但三次后无法连接，回到原车主界面后仍无法再次进入。以下日志只证明对应的控制与媒体行为，不能代替用户确认画面、声音和触控。
- **手动断开确有自动抢连：** 22:10:23.184 手动停止，屏幕流与会话 TEARDOWN 分别在 `.284`、`.453` 获 200，
  `.701` 已由 ACL 广播自动重启连接；22:11:30.933 手动停止，22:11:31.044 / `.216` 两次 TEARDOWN 获 200，
  `.556` 再次自动重启。两次额外会话均在数秒内被取消，不能把它们当作成功重连。
- **服务消失早于用户指定的末段：** 第三次有效手动连接始于 22:11:57；22:12:00.233 收到 ctrl 邀请，`.281` 建立 AirPlay TCP，
  `.426` 第一条 pair-setup 获 200 与 SRP 参数；`.555` 控制读取关闭，`.557` 第二条 pair-setup（M3 / CSeq=2）等待失败，
  `.660` mDNS 报服务消失。后续同一 AirPlay 端口持续拒绝连接。
  22:13:39.022–22:14:14.197 窗口有 11 次 `ECONNREFUSED`，蓝牙/iAP2 与应用 Wi-Fi 绑定已完成，但没有新 ctrl 邀请或 AirPlay 发现，
  未取得源视频、未发送视频；22:14:12.640 用户取消。现有证据不能判定接收端进程崩溃、内部资源耗尽或是哪条命令直接触发服务关闭。
- **参数集补发已不足以恢复主屏：** 22:09:45 首次 requestUI 后 3 s 有 17 条触控；22:09:52.077 车机以 500/500 take 主屏。
  后续 requestUI/modesChanged 仍获 200，22:09:55.182–`.196` 已重发 VideoConfig 及内联 SPS/PPS 的 IDR，
  但回切检查为触控 +0、要帧 +0；视频连接仍持续写入，首轮总计 2185 帧。不能继续将这次问题归结为未补发 SPS/PPS。

**当前修复候选（尚未上车验证）：**

1. 手动断开记录接收端级别的 30 s 冷却；ACL 广播、前台服务队列和控制器入口均拦截自动启动，手动连接可解除冷却。
   退出在后台发送屏幕流与会话 TEARDOWN，再释放蓝牙/Wi-Fi；新连接等旧清理结束，避免旧清理拆掉新链路。
2. 首次完整配对后，仅保存经过签名及 pair-verify 验证的接收端身份，按控制器与稳定接收端身份隔离；后续直接 pair-verify，
   避免每次连接都重新注册。仅 TLV authentication=2 允许在新 TCP 上重新注册一次；EOF、403、busy 等保留信任。
   补齐各阶段 TLV 状态/错误及签名检查，用户取消单独记录，避免误记为配对超时。重复注册与服务消失的因果关系仍需接收端日志验证。
3. 真实的会话中主屏让出后，再次 requestUI 先报告归属，然后关闭旧屏幕数据流并发送仅屏幕 TEARDOWN，
   使用同一 display UUID、新的 streamConnectionID/密钥/数据口重新 SETUP/RECORD，重新等待 CarWith IDR。
   首次进入不重建；主音频归属不变，CarWith 源与音频通道保持运行。旧视频结束回调与迟到回切任务按发送器/会话身份隔离，
   取消不会被误当作恢复失败而断开新会话；重建标记直到成功才清除。

**本地验证（2026-11-04）：** 新增 21 项回归，定向 29 项通过，包含连续四轮加密握手只注册一次、信任明确拒绝后修复、EOF/403/busy 保留信任、
错误状态/签名拒绝、接收端缓存隔离、主屏约束/重复 requestUI、手动断开冷却以及真实 TCP 的屏幕重建/完整 TEARDOWN。
最终门禁通过：`spotlessCheck`、`:app:testStandardDebugUnitTest`（113 个测试类、691 项，失败/错误/跳过均为 0）、
`:app:lintStandardDebug`、`:app:assembleStandardDebug`、`:app:assembleRemoteDebug`。
本地 standard/debug APK SHA-256 为 `3af26831de0d58bc3be7fa3f54c79f715e459b9839cb340588c5eb0e1963ca02`，
remote/debug（`0.1.3-rd-debug`）为 `e693eb819783b05111bfa3516060660e0657a5a01cb2b1a65a0f2b91114323ac`；未安装、未发布。
实车仍需连续断开重连至少四轮、确认手动停止后不抢连，
并多次验证「原车主界面 → CarPlay」的实际画面/声音/触控；现有拒连残留状态能否恢复需单独复测。

## HyperOS 3 AVD 与 CarLife 8.6.8 出流排查（2026-11-03）

本轮仅操作 Mac 上的 `HyperOS_3` ARM64 模拟器，未操作同时在线的实体 Pad 或车机。目标是把 CarWith 的七路本地
CarLife 源端从零帧推进到持续 H.264，并区分 AVD 系统集成问题与 mcarplay 协议问题；OS3 的结果不能直接外推为
OS1 或 OS2 兼容性结论。

| 项目 | 本轮最终环境 |
| --- | --- |
| 系统 | HyperOS `OS3.0.2.0.WMCCNXM`，Android 16 / SDK 36，`sdk_gphone64_arm64` |
| 内存 | AVD 默认 2,531,864 KiB，另有约 1.9 GiB swap |
| mcarplay | standard/debug `0.1.3-debug`，`com.mcarplay.app` |
| CarWith | `4.0.4-20260522` / `104000004`，`com.miui.carlink`；通过普通系统应用模块变为 updated system app |
| 小米 CarLife | `8.6.8` / `260`，`com.baidu.carlife.xiaomi`，用户应用 |
| Root / 模块 | KernelSU `3.3.0`，`meta-overlayfs 1.3.1`，模块 `carwith-system` |
| CarWith APK SHA-256 | `a20bd237534d82df08d561974365dc7da66e36899d3e64cc1b137cac0b084605` |
| CarLife APK SHA-256 | `ab7b001a7b3eba95819da6808b29e2038629b30f2bbe3a363256e34ff7cbd4ee` |

测试前已保存 AVD 快照 `before-carwith-system`。CarWith APK 通过 KernelSU 模块暂存到 `/system/app/CarWith`，没有放进
`priv-app`；重启后 `dumpsys package com.miui.carlink` 同时列出 `/system/app/CarWith` 与数据版覆盖，实际包包含
`SYSTEM HAS_CODE ALLOW_CLEAR_USER_DATA UPDATED_SYSTEM_APP`。数据版 `codePath` 仍位于 `/data/app` 是正常覆盖关系。

### 阻塞一：Qualcomm 性能服务调用使应用启动 ANR

- 11:25:09–11:25:34，mcarplay 前台自检记录 `entry=REQUESTED`、`background=false`，25 秒内连接尝试 63 次，
  7240 始终 `ECONNREFUSED`，`allConnectedOnce=false`，视频、关键帧与字节数均为 0。
  `REQUESTED` 仅表示启动请求已提交；摘要中的初始 `state=CONNECTED` 也不能替代七路连通或媒体证据。
- 系统将跨应用启动转给安全中心的 `ConfirmStartActivity`，但安全中心自身启动 ANR。直接由 ADB 请求 CarWith 导出入口也启动 ANR；
  11:41 在亮屏、解锁状态复测仍因 `failed to complete startup` 被终止，因此不能只归因于锁屏或后台启动限制。
- 两份 ANR 都显示主线程等待 `ActivityThreadImpl.waitHandlerThread()`；`ActivityHelper` 线程则同步阻塞在
  `IPerfManager$Stub$Proxy.setClientBinder()` → `Performance.connectPerfServiceLocked()` → `BoostFramework` 初始化。
  对该镜像的 `QPerformance.jar` 做静态检查，确认调用的是 `vendor.perfservice`。
- 利用模拟器已有 root 停止再启动性能服务后，CarWith 入口恢复。最终 `service list` 含
  `vendor.perfservice: [com.qualcomm.qti.IPerfManager]`，`ps` 中 `perfservice` 存活；该服务与 CarWith 持续共存时完成了下述
  142 秒出流。现有证据足以把它列为启动 ANR 的直接环境阻塞，但尚不足以断言原生服务内部的具体死锁原因。

### 阻塞二：安全中心拒绝 CarWith 的 CTA 授权入口

入口能够运行后，CarWith 原先仍是普通用户应用，11:43、11:51 及 11:58 均出现：

```text
CarlifeAdbActivity: onCreate CarlifeAdbActivity
SystemAppPDA: can't launch this for out of whiteList, com.miui.carlink
PermissionActivity: onActivityResult ...-2
```

对安全中心与 CarWith APK 的静态核对表明，CarWith `PermissionActivity` 请求
`miui.intent.action.SYSTEM_PERMISSION_DECLARE_NEW`；安全中心最终接受的任一入口包括内置 CTA 名单、系统应用/系统 UID，
或该 CTA 权限。普通安装身份未通过检查，`-2` 来自白名单拒绝，并非用户点击了拒绝。

本轮的解决办法是让 CarWith 保持原 APK、原签名和用户数据，通过模块获得系统应用身份；没有修改安全中心白名单，
也没有伪造 CTA 权限。重启后安全中心正常打开 CarWith 隐私授权页，用户点击同意后记录
`SystemAppPDA: user agreed! com.miui.carlink` 与 `PermissionActivity: carlife adb connect`，下一轮自检的
`CARLIFE-DIAG event=ENV` 也变为 `systemApp=true updatedSystemApp=true`、`mcarplay.backgroundStartAllowed=true`。

AVD 只有约 2.5 GiB 物理内存。一次较慢的 CTA 操作期间，`lowmemorykiller` 曾以 `oom_score_adj=701` 杀死
`com.miui.carlink`。这不是 CTA 逻辑失败；重新启动并尽快完成同意即可。成功轮中 CarWith 约占用 287–365 MiB，
142 秒内未被 LMKD 杀死，但系统持续回收了天气、设置等低优先级进程。若要求重复冷启动稳定，建议给该 AVD 分配 6 GiB 内存。

### 七路握手与 H.264 验证

mcarplay 保持前台并点击「CarWith 出流自检」后，12:17:25.114 记录 `entry=REQUESTED background=false`；
12:17:26.361 已在 4 次尝试、1,244 ms 内完成：

```text
openedThisAttempt=7240,8240,9240,9241,9242,9340,9440
allConnectedOnce=true timedOut=false
```

随后完成协议握手与准入：

1. 收到前台请求并回 `GO_TO_FOREGROUND`；
2. 发送设备信息，完成 RSA 公钥请求与加密 AES 种子交换；
3. 收到 `ENCRYPT_READY`，手机渠道准入结果为“通过”；
4. 发送视频初始化请求，收到 `VIDEO_INIT_DONE 1280x720@30`；
5. 首个访问单元为关键帧，随后帧数稳定增长。

到 12:19:48.293 的最后一条周期统计，已连续运行约 142 秒：

```text
视频帧 #2001 1280x720 frames=2001 key=51 bytes=31378042 span=142s
```

同一时间 CarWith、小米 CarLife 与 mcarplay 进程都存活，七个监听端口仍在。该结果排除了：

- Qualcomm 性能服务导致的入口 ANR；
- 安全中心 CTA 白名单拒绝；
- CarWith 七路监听未创建；
- RSA/AES/手机渠道准入失败；
- 1280×720@30 H.264 数据未到达 mcarplay。

自检只统计访问单元，没有保存可直接交给 `ffprobe` 的连续 Annex-B 文件；也没有 CarPlay 接收端，因此本轮不能证明
接收端解码、声音或触控通过。日志里 CarLife 的 VOICE 通道首先收到零字节数据，音频没有形成有效 PCM。

测试结束时通过 `am force-stop com.mcarplay.app` 停止 mcarplay；随后设备侧七口全部消失。完整运行日志保存在本机
git 忽略范围的下载文件中，以上为脱敏摘要。

### 复现与排障顺序

1. 在修改系统盘前保存 AVD 快照；启动 KernelSU 与 `meta-overlayfs`，确认 `service list` 可注册
   `vendor.perfservice` 且进程存活。
2. 把 CarWith 原 APK 放入普通 `/system/app/CarWith` 模块并重启，确认包标志包含 `SYSTEM` 与
   `UPDATED_SYSTEM_APP`；再安装原版小米 CarLife 8.6.8。
3. 保持 mcarplay 在前台，直接点「CarWith 出流自检」。CTA 页出现后迅速同意，避免 2.5 GiB 默认镜像在等待期间触发 LMKD。
4. 用 `adb shell su -c "ss -lnt"` 核对七口。看到 `LISTEN` 后继续看
   `adb shell run-as com.mcarplay.app tail -n 200 files/main_debug.log`，至少等到
   `LISTENERS_CONNECTED allConnectedOnce=true`、`VIDEO_INIT_DONE`，以及 `frames`/`bytes` 持续增长。
5. 若仅有 `REQUESTED` 且入口长时间无 `CarlifeAdbActivity.onCreate`，先查性能服务 ANR；若入口立即退出并出现
   `SystemAppPDA ... whiteList` / `-2`，查 CarWith 系统应用身份与 CTA；若七口已监听但无媒体，才进入 mcarplay
   协议层排查。

### OS1/OS2 边界

在上述 OS3 排查结束时，HyperOS-AVD 公开发布只提供 OS3 / Android 16 与 OS4 / Android 17，没有 OS1 或 Android 13 镜像。
之后另建的 OS1 混合 AVD 排查见下一节。HyperOS 版本号也不能单独推出 Android API：
同一大版本会因机型和固件落在不同 Android 基线，必须记录具体设备、HyperOS 版本、`ro.build.version.sdk`。

普通 Android 13 AOSP AVD 只能验证 APK 的基础 API 兼容性，缺少小米安全中心、CTA、性能服务和对应系统权限，不能代替
OS1 结论。要精确复现 OS1 + Android 13，需要一台对应机型的实机，或为该机型制作包含匹配 kernel/vendor 的可启动系统镜像；
仅把 CarWith、CarLife 和安全中心 APK 推进通用模拟器不构成等价环境。OS2 同样需要对应设备固件实测，当前没有可引用的
OS2 AVD 或视频流证据。该段是当时状态；后续 OS2 / Android 15 完整矩阵见文末的跨系统兼容矩阵。

## HyperOS 1 / Android 13 混合 AVD 排查（2026-11-03）

本轮没有操作在线实体设备或车机。单独构建 `HyperOS_1_Thyme_A13`、端口 `5582`，将小米 10S 固件的
`system`、`system_ext`、`product` 和 `mi_ext` 与 Android 13 AVD 的 ranchu vendor/kernel 组合；为启动 framework
修补了模拟器镜像中的灯光服务等兼容项。设备属性设置为 `thyme` / `M2102J2SC`，不表示硬件为真实小米 10S。
启动后 `sys.boot_completed=1`，可 `adb root`；AVD 配置内存 6144 MiB，`MemTotal=6057224 kB`，SELinux 为 permissive。

| 项目 | 本轮环境与 SHA-256 |
| --- | --- |
| ROM | `OS1.0.4.0.TGACNXM`，Android 13 / SDK 33；Fastboot 包 `5cf9f192f9eee191e5f74307af7785a8df27a0c6f0eb257dbd606688603c0ad7` |
| 原厂 CarWith | `2.0.1-20231207` / `102000001`，系统应用；APK `a3d082b867d15a1a2303a791b9c2522e7298afc3e3c07a838a4a7f6e2a51515c` |
| 小米 CarLife | `8.6.8` / `260`；APK `ab7b001a7b3eba95819da6808b29e2038629b30f2bbe3a363256e34ff7cbd4ee` |
| mcarplay | standard/debug `0.1.3-debug`；APK `ab1517d7607197d3b29e84655aeb0b57aab6f8693c811db7f6ce4427fa00b0c8` |
| 对照 CarWith 更新 | `4.0.4-20260522` / `104000004`，原系统应用上的同签名更新；APK `a20bd237534d82df08d561974365dc7da66e36899d3e64cc1b137cac0b084605` |

### 原厂 2.0.1 入口及受控探针

- mcarplay 前台自检立即报告 `ENTRY=MISSING`、`listeners=not_started`。检查 APK manifest 确认原厂 2.0.1
  没有声明 mcarplay 所调用的 `com.miui.carlink.castfwk.usb.CarlifeAdbActivity`；这是一处已证实的入口差异，
  不能单独推出协议不兼容。
- 为继续观察底层链路，以 root / ADB 强制启动 CarWith 的非导出内部服务并指定 `Baidu_ap`，再使用仓库现有
  Python CarLife 探针连接；这不是 mcarplay 无 root 的普通启动方式，也不是正常无线连接。七个端口 `7240`、
  `8240`、`9240`、`9241`、`9242`、`9340`、`9440` 均连通，探针报告 RSA 验证、AES 和手机渠道准入成功，
  收到视频初始化响应并发送启动消息，随后控制通道关闭；总计 `video packets=0 bytes=0`。
- CarLife 创建了 `c2.android.avc.encoder`（1280×720、15 fps），两次周期统计均为 `DQoutput: 0 success out of
  99 tries`。CarWith 的状态机记录 `MSG_CASTCONTROLLER_CAST_FAILURE`；现有日志未确定失败原因，不能仅据此认定
  虚拟显示从未建立。独立 `screenrecord` 对模拟器主屏的短测产生了可由 `ffprobe` 识别的 H.264、720×1280、2 帧，
  只说明基础屏幕编码能产出数据，不证明 CarLife 的虚拟显示链路或持续出流正常。
- 混合镜像中的 Wi-Fi 和蓝牙服务出现崩溃；探针运行时为抑制 Wi-Fi 反复崩溃而关闭了模拟器 Wi-Fi。该环境缺少原机
  Qualcomm vendor/kernel，且使用 permissive 与 root 强制入口，因此零帧不能归因于 OS1、旧版 CarWith 或 mcarplay
  协议中的某一项，也不能作为实体手机不支持的证据。

### 4.0.4 对照复测：持续收到视频

覆盖安装后 CarWith 仍具有 `SYSTEM UPDATED_SYSTEM_APP` 标志；原厂 2.0.1 系统 APK 保留。首次用户须知等待期间的
25 秒监听超时不能视为该版本无法出流的结论。用户处理须知后，通过 ADB 模拟点击 mcarplay 前台的「CarWith 出流自检」，
16:04:26 的新会话由 mcarplay 自身的应用 Intent 请求 CarWith 4.0.4 公开入口；没有用 root 强制启动 CarWith 内部服务。

- 约 1.2 秒内连通七路：`7240,8240,9240,9241,9242,9340,9440`，记录 `allConnectedOnce=true timedOut=false`。
- 收到 RSA 公钥请求和加密 AES 种子、`ENCRYPT_READY`，手机渠道准入通过，随后记录 `VIDEO_INIT_DONE 1280x720@30`。
- 16:04:27 收到首个视频访问单元并识别为关键帧；到 16:09:28 的周期记录为 `frames=4481 key=113 bytes=71549028
  span=301s`。观察期间 CarWith、CarLife、mcarplay 进程存活，七个监听端口仍在。
- 运行中 `dumpsys display` 记录 CarWith 自有的 1280×720 虚拟屏处于 `ON`。协议初始化返回 30 fps，而 CarLife 的
  `c2.android.avc.encoder` 配置为 20 fps；按上述访问单元和时间粗算约 15 个/秒，不将返回值当作实测帧率。
- 该自检未保存可供独立解码的连续视频文件，VOICE 通道只看到零字节记录，没有有效音频证据。没有 CarPlay 接收端，
  因此不能证明车机解码、声音或触控通过；也不能将 4.0.4 的结果归给原厂 2.0.1。

本轮没有修改 mcarplay 源码或协议代码；没有 CarPlay 接收端、有效音频、触控及真实手机验证。该轮没有 OS2 结果；
后续 OS2 / Android 15 完整矩阵见文末的跨系统兼容矩阵。

## CarWith 2.x / 3.x 版本矩阵（2026-11-03）

在上述同一 OS1 / Android 13 混合 AVD、CarLife `8.6.8/260`、mcarplay `0.1.3-debug` 环境下，测试了 37 个
2.x / 3.x 独立构建。来源为公开历史版本目录与用户从 Telegram 公开附件下载的 APK；逐个用 `apksigner verify`
核对包名与版本，签名证书 SHA-256 均为小米 ROM 原厂 CarWith 的
`c9009d01ebf9f5d0302bc71b2fe9aa9a47a432bba17308a3111b75d7b2149025`。相同版本号不同日期的构建单列。
这些是本轮取得的构建，不代表小米发布过的全部内部版本。

3.1.2 及之后的自检从用户已同意条款的干净 3.1.2 数据快照升级，旧版分别清理测试数据。早期复用 4.0.4 数据
触发的 `SQLiteException: Can't downgrade database from version 6 to 3` 已排除，未计入结果。自检通过指当前实际
日期下 mcarplay 调用公开入口，七路、RSA/AES、手机渠道准入与 `VIDEO_INIT_DONE 1280x720@30` 均成功，且视频
访问单元与字节至少增长 20 秒；帧数是日志中的访问单元计数，不是独立解码或车机显示验收。

| CarWith 构建 | 当前日期下 mcarplay 自检 | 补充对照 |
| --- | --- | --- |
| `2.0.0-20231103` | 缺当前入口 | root 探针：有效期内七路已连、0 视频包 |
| `2.0.1-20231129` | 缺当前入口 | root 探针：有效期内七路已连、0 视频包 |
| `2.0.1-20231207` | 缺当前入口 | root 探针：七路已连、0 视频包 |
| `2.1.0-20240118` | 缺当前入口 | root 探针：有效期内七路已连、0 视频包 |
| `2.1.1-20240131` | 缺当前入口 | root 探针：有效期内七路已连、0 视频包 |
| `2.1.2-20240301` | 缺当前入口 | root 探针：七路已连、0 视频包 |
| `2.2.0-20240322` | 缺当前入口 | root 探针：有效期内七路已连、0 视频包 |
| `2.2.1-20240401` | 缺当前入口 | root 探针：七路已连、0 视频包 |
| `2.2.2-20240429` | 缺当前入口 | root 探针：有效期内七路已连、0 视频包 |
| `2.2.2-20240509` | 缺当前入口 | root 探针：七路已连、0 视频包 |
| `2.3.0-20240606` | 缺当前入口 | root 探针：有效期内七路已连、0 视频包 |
| `2.3.1-20240712` | 缺当前入口 | root 探针：有效期内收到 557 个视频包 |
| `3.0.1-20240722` | 缺当前入口 | root 探针：当前日期下收到 515 个视频包 |
| `3.0.2-20240801` | 缺当前入口 | root 探针：当前日期下收到 568 个视频包 |
| `3.1.2-20240828` | 视频 257 个访问单元 / 21 秒 | — |
| `3.1.4-20240904` | 视频 263 个访问单元 / 21 秒 | — |
| `3.1.5-20240911` | 视频 218 个访问单元 / 20 秒 | — |
| `3.2.0-20241009` | 视频 274 个访问单元 / 21 秒 | — |
| `3.2.1-20241105` | 已过期，当前日期下退出 | 有效期内视频 279 / 21 秒 |
| `3.3.0-20241114` | 视频 244 个访问单元 / 22 秒 | — |
| `3.3.2-20241210` | 视频 343 个访问单元 / 24 秒 | — |
| `3.4.0-20250120` | 视频 317 个访问单元 / 20 秒 | — |
| `3.4.1-20250227` | 视频 368 个访问单元 / 20 秒 | — |
| `3.4.2-20250319` | 已过期，当前日期下退出 | 有效期内视频 346 / 22 秒 |
| `3.4.2-20250402` | 已过期，当前日期下退出 | 有效期内视频 304 / 20 秒 |
| `3.5.0-20250407` | 视频 340 个访问单元 / 22 秒 | — |
| `3.5.2-20250521` | 视频 336 个访问单元 / 24 秒 | — |
| `3.5.3-20250528` | 已过期，当前日期下退出 | 有效期内视频 348 / 22 秒 |
| `3.6.0-20250612` | 视频 330 个访问单元 / 21 秒 | — |
| `3.6.2-20250815` | 已过期，当前日期下退出 | 有效期内视频 268 / 22 秒 |
| `3.7.2-20250923` | 视频 334 个访问单元 / 22 秒 | — |
| `3.8.0-20251113` | 视频 265 个访问单元 / 21 秒 | — |
| `3.8.2-20260117` | 4 个访问单元后 CarWith 崩溃 | 同环境四次复现 |
| `3.8.3-20260203` | 视频 285 个访问单元 / 23 秒 | — |
| `3.8.4-20260302` | 已过期，当前日期下退出 | 有效期内视频 295 / 24 秒 |
| `3.8.4-20260313` | 已过期，当前日期下退出 | 有效期内视频 289 / 24 秒 |
| `3.8.4-20260320` | 已过期，当前日期下退出 | 有效期内视频 296 / 24 秒 |

### 两类补充对照

**过期构建。** 反编译 `UCarApplication` 后可见这些内测包内置了截止日期：到期后应用主动退出，
较新的版本还会弹出「CarWith内测版本已到期，请卸载更新后使用」并跳到应用详情页。已确认的截止日期包括
`2.0.0-20231103`（2023-12-10）、`3.2.1-20241105`（2024-11-22）、`3.4.2-20250319`（2025-04-11）、
`3.4.2-20250402`（2025-04-20）、`3.5.3-20250528`（2025-06-18）、`3.6.2-20250815`（2025-08-24）、
`3.8.4-20260302`（2026-03-17）、`3.8.4-20260313`（2026-03-31）、`3.8.4-20260320`（2026-04-09）。
为区分过期与链路兼容性，只把隔离 AVD 的时钟临时调到构建有效期内，再运行同一自检；这八项在有效期内
全部通过七路、认证、准入与视频初始化，之后恢复当前时间。对照不改变这些构建在真实当前日期下已过期的事实。

**缺入口构建。** 另有 14 个 2.0–3.0 构建没有声明 mcarplay 目前调用的
`com.miui.carlink.castfwk.usb.CarlifeAdbActivity`，自检报告 `ENTRY=MISSING`。为继续观察底层链路，另以
root / ADB 强制启动非导出的 `CarlinkService` 并指定 `Baidu_ap`，用 Python 探针连接七路。这不是 mcarplay 的
普通公开入口，也不是实体手机的正常无线连接，模拟器 Wi-Fi 期间关闭。

- 当前日期下，`2.0.0-20231103`、`2.0.1-20231129`、`2.1.0-20240118`、`2.2.0-20240322`、
  `2.2.2-20240429`、`2.3.0-20240606`、`2.3.1-20240712` 因过期直接退出，未观察到监听；
  `2.0.1-20231207`、`2.1.1-20240131`、`2.1.2-20240301`、`2.2.1-20240401`、`2.2.2-20240509`
  能监听七路并完成认证，但 0 视频包。
- 把时钟调到各构建的有效期后，12 个 2.x 构建全部可以监听七路并完成认证；其中 `2.3.1-20240712`
  收到 557 个视频包（37 秒），`2.3.0-20240606` 及更早的 11 项仍是 0 视频包。
- `3.0.1-20240722` 与 `3.0.2-20240801` 在当前日期下即可收到视频，延长到 37 秒后分别收到 515 和 568 个
  视频包并通过探针自身的完整视频判定。保存的 H.264 经 ffprobe 确认为 1280×720，ffmpeg 解码无错误。

**旧版零视频的原因在设备侧。** 对 `2.2.2-20240509` 和 `2.3.0-20240606` 的 logcat 显示，CarLife 已创建
`c2.android.avc.encoder`（1280×720），但周期统计始终是 `Render: 0, Drop: 0, DQoutput: 0 success out of ~95 tries`，
即编码器从未拿到输入帧；`2.3.0` 的 logcat 中完全没有编码器创建记录。`2.3.1-20240712` 与之后的构建则
编码器持续出帧（配置 15 fps）。分界点是 `2.3.1`。该现象发生在 CarLife 侧取帧阶段，与 mcarplay 的协议实现无关，
但混合 AVD 的虚拟显示链路与实体机不同，仍不能据此断定实体机的旧版同样无画面。

### mcarplay 自身协议在旧版 CarWith 上的验证

前面所有旧版结果都来自仓库外的 Python 探针。为回答「不改 mcarplay 能否把旧版 CarWith 的流引出」，
本轮临时把 `CarLifeDiagnostics` 的 `launchStrategy` 从 `EXPORTED_ENTRY` 改为已有的 `ATTACH_EXISTING`，
重新构建并在模拟器上实测，随后已还原该文件（`git status` 中不再出现该文件）。

在 CarWith `2.3.1-20240712`（时钟调到其有效期内）上，mcarplay 自己的代码完成了完整链路：

```text
[20:03:58.426] CARLIFE: 七路连接完成，开始协议握手        attempts=1 waitMs=4 allConnectedOnce=true
[20:03:58.568] CARLIFE: 收到 RSA 公钥请求
[20:03:58.571] CARLIFE: 收到 ENCRYPT_READY
[20:03:58.572] CARLIFE: 手机渠道准入结果 通过
[20:03:58.624] CARLIFE: VIDEO_INIT_DONE 1280x720@30
[20:04:39.030] CARLIFE-DIAG event=FAILED ... video=1280x720 frames=613 key=41 bytes=1243998 span=40s
```

结束原因是 CarWith 自行退出投屏（`CastingActivity` 结束后 `System.exit`），不是 mcarplay 断开；
mcarplay 侧状态为 `VIDEO_RUNNING`，40 秒内收到 613 个访问单元、41 个关键帧、1,243,998 字节。

结论分层如下：

- **协议层无需修改。** mcarplay 既有的认证、种子交换、渠道准入、视频解析与计数逻辑在旧版 CarWith 上原样工作，
  没有为旧版写任何特例代码。
- **入口层是唯一缺口。** 旧版没有 `CarlifeAdbActivity`，当前自检固定使用 `EXPORTED_ENTRY`，因此直接报
  `ENTRY=MISSING`。`ATTACH_EXISTING` 策略在仓库里已定义但没有任何调用方；要支持旧版，需要给自检或正式会话
  增加一个「先尝试公开入口，缺失则附着」的回退分支，属于入口策略改动，不是协议改动。
- **2.3.0 及更早仍不可用。** 用 `ATTACH_EXISTING` 复测 `2.0.1-20231129`：CarWith 短暂监听了七路后自行退出，
  与 root 探针的零视频结论一致。旧版的零视频是设备侧编码器拿不到输入帧，不是 mcarplay 的问题。

### 3.8.2 崩溃定位

`3.8.2-20260117` 四次均在完成七路、RSA/AES、渠道准入与 `VIDEO_INIT_DONE` 后，只收到 1–4 个访问单元，
随后 CarWith 的 `CarlinkSM` 线程崩溃：

```text
FATAL EXCEPTION: CarlinkSM
java.lang.NullPointerException: Attempt to invoke virtual method 'void android.view.Surface.setFrameRate(float, int)' on a null object reference
    at com.miui.carlink.castfwk.CastController.displayConnectedInNormalCast(CastController.java:157)
    at com.miui.carlink.castfwk.CarlinkStateMachine$i.c(CarlinkStateMachine.java:188)
```

对照反编译代码：`displayConnectedInNormalCast` 在 SDK<34 分支调用 `mSurface.setFrameRate(i14, 0)`，
而调用方 `displayConnected` 中的 `mSurface = surface` 赋值发生在该方法返回之后，首次连接时 `mSurface` 仍为 null。
`3.8.3` 把这一行改为使用传入的 `surface`，同环境自检有持续视频。该关联来自模拟器 logcat 与静态代码比较，
仍需实机确认。

### 边界

本轮未修改 mcarplay 的 Kotlin 或协议源码。AVD 使用 ranchu vendor/kernel、root、SELinux permissive，Wi-Fi 因
混合镜像问题关闭；没有真实手机和车机的画面、声音、触控或长时间连接证据，也没有 OS2 测试结果。
过期对照使用修改过的模拟器时钟，root 探针使用非公开入口，两者都不能直接代表实体机的普通使用路径。
第三方 APK、logcat 与 H.264 文件均留在仓库外。

## CarWith 2.x / 3.x / 4.x 跨系统兼容矩阵（2026-11-04）

本轮把同一批 50 个 CarWith 构建分别放入 OS1–OS3 的独立 AVD，并按用户要求让 OS4 只从该系统的初始 CarWith
`4.0.16-20260907` 开始测，不再向上追测 2.x 或更早的 4.x。全部系统固定使用原签名 CarWith、小米 CarLife
`8.6.8/260`。OS1–OS3 矩阵使用 mcarplay standard/debug `0.1.3-debug`，APK SHA-256 为
`42a827a792ef843a92d9d10e7d58ae56b8b148a0c13750ae0dba8ce0d2908aba`；OS4 最后又在当前完整构建
`dff6481f484e04ec6c9ba89c7209b91b7998fd0221f6a249cc89d148f2562b7c` 上重跑 5 项。CarLife APK SHA-256 为
`ab7b001a7b3eba95819da6808b29e2038629b30f2bbe3a363256e34ff7cbd4ee`。

| 系统 | Android / SDK | 固件 | 测试范围 | Root / SELinux |
| --- | --- | --- | --- | --- |
| OS1 | 13 / 33 | `OS1.0.4.0.TGACNXM`，thyme 系统分区 + Android 13 ranchu vendor/kernel | 50 个构建 | `adb root` / permissive |
| OS2 | 15 / 35 | `OS2.0.215.0.VMCCNXM`，fuxi 系统分区 + Android 15 ranchu vendor/kernel | 50 个构建 | `adb root` / permissive |
| OS3 | 16 / 36 | `OS3.0.2.0.WMCCNXM` | 50 个构建 | KernelSU `3.3.0` / permissive |
| OS4 | 17 / 37 | `OS4.0.24.0.XFRCNXM`，6 GiB、4 核 | 从系统初始版开始的 5 个构建 | KernelSU `3.3.1` / enforcing |

每个成功项均要求同时具备：公开入口/旧版 root 服务的 `ENTRY=REQUESTED`，或附着现有会话的 `ENTRY=ATTACHED`、七口
`7240/8240/9240/9241/9242/9340/9440` 全连、RSA、AES `ENCRYPT_READY`、手机渠道准入通过、
`VIDEO_INIT_DONE 1280x720@30`，并持续至少 20 秒收到 H.264 访问单元、关键帧和非零字节。下表“出流”只代表
mcarplay 收到源端媒体，不代表 CarPlay 接收端已解码或有声音。

| CarWith 构建 | OS1/A13 | OS2/A15 | OS3/A16 | OS4/A17 |
| --- | --- | --- | --- | --- |
| `2.0.0-20231103` | 0帧 | 0帧 | 0帧 | — |
| `2.0.1-20231129` | 0帧 | 0帧 | 0帧 | — |
| `2.0.1-20231207` | 0帧 | 0帧 | 0帧 | — |
| `2.1.0-20240118` | 0帧 | 0帧 | 0帧 | — |
| `2.1.1-20240131` | 0帧 | 0帧 | 0帧 | — |
| `2.1.2-20240301` | 0帧 | 0帧 | 0帧 | — |
| `2.2.0-20240322` | 0帧 | 0帧 | 0帧 | — |
| `2.2.1-20240401` | 0帧 | 0帧 | 0帧 | — |
| `2.2.2-20240429` | 0帧 | 0帧 | 0帧 | — |
| `2.2.2-20240509` | 0帧 | 0帧 | 0帧 | — |
| `2.3.0-20240606` | 0帧 | 0帧 | 0帧 | — |
| `2.3.1-20240712` | 出流 | 出流 | 出流 | — |
| `3.0.1-20240722` | 出流 | 出流 | 出流 | — |
| `3.0.2-20240801` | 出流 | 出流 | 出流 | — |
| `3.1.2-20240828` | 出流 | 出流 | 出流 | — |
| `3.1.4-20240904` | 出流 | 出流 | 出流 | — |
| `3.1.5-20240911` | 出流 | 出流 | 出流 | — |
| `3.2.0-20241009` | 出流 | 出流 | 出流 | — |
| `3.2.1-20241105` | 出流 | 出流 | 出流 | — |
| `3.3.0-20241114` | 出流 | 出流 | 出流 | — |
| `3.3.2-20241210` | 出流 | 出流 | 出流 | — |
| `3.4.0-20250120` | 出流 | 出流 | 出流 | — |
| `3.4.1-20250227` | 出流 | 出流 | 出流 | — |
| `3.4.2-20250319` | 出流 | 出流 | 出流 | — |
| `3.4.2-20250402` | 出流 | 出流 | 出流 | — |
| `3.5.0-20250407` | 出流 | 出流 | 出流 | — |
| `3.5.2-20250521` | 出流 | 出流 | 出流 | — |
| `3.5.3-20250528` | 出流 | 出流 | 出流 | — |
| `3.6.0-20250612` | 出流 | 出流 | 出流 | — |
| `3.6.2-20250815` | 出流 | 出流 | 出流 | — |
| `3.7.2-20250923` | 出流 | 出流 | 出流 | — |
| `3.8.0-20251113` | 出流 | 出流 | 出流 | — |
| `3.8.2-20260117` | CarWith 崩溃 | 出流 | 出流 | — |
| `3.8.3-20260203` | 出流 | 出流 | 出流 | — |
| `3.8.4-20260302` | 出流 | 出流 | 出流 | — |
| `3.8.4-20260313` | 出流 | 出流 | 出流 | — |
| `3.8.4-20260320` | 出流 | 出流 | 出流 | — |
| `4.0.2-20260429` | 出流 | 出流 | 出流 | — |
| `4.0.2-20260515` | 出流 | 出流 | 出流 | — |
| `4.0.2-20260528` | 出流 | 出流 | 出流 | — |
| `4.0.4-20260522` | 出流 | 出流 | 出流 | — |
| `4.0.6-20260603` | 出流 | 出流 | 出流 | — |
| `4.0.9-20260629` | 出流 | 出流 | 出流 | — |
| `4.0.12-20260707` | 出流 | 出流 | 出流 | — |
| `4.0.14-20260801` | 出流 | 出流 | 出流 | — |
| `4.0.16-20260907` | 出流 | 出流 | 出流 | 出流 |
| `4.0.20-20260929` | 出流 | 出流 | 出流 | 出流 |
| `4.0.20-20261009` | OS3 门禁 | OS3 门禁 | 出流 | OS3 门禁 |
| `4.0.21-20260929` | 出流 | 出流 | 出流 | 出流 |
| `4.0.23-20261016` | 出流 | 出流 | 出流 | 出流 |

汇总：OS1 为 37/50 出流，OS2 为 38/50，OS3 为 39/50；OS4 的指定 5 个测试点为 4/5。三个系统都复现了
`2.3.0` 及更早 11 个构建的编码器 0 帧，说明该边界跨越 Android 13–16，且此前的 CarLife 编码器诊断不是 OS1
混合镜像的一次性现象。`3.8.2-20260117` 只在 OS1 崩溃；OS2/OS3 同 APK 持续出流，因此不是 mcarplay 的解密或
视频解析问题。OS2 / OS3 的 3.x、4.x 全部出流（OS2/OS4 的 OS3-only 构建除外）。

### OS4 系统初始版本起点

早期 OS4 的 4 条 `listener_timeout` 是在 mcarplay 首次免责声明尚未接受时产生，不能作为 CarWith 兼容结果。
本轮在 1120×2436 模拟屏上将声明滑至底部并接受，确认主界面
`com.mcarplay.app/.MainActivity` 正常前台后重建测试目录并重跑。有效结果为：

| CarWith 构建 | frames | key | bytes | span |
| --- | ---: | ---: | ---: | ---: |
| `4.0.16-20260907` | 276 | 10 | 4,910,918 | 22 s |
| `4.0.20-20260929` | 336 | 9 | 4,802,876 | 22 s |
| `4.0.20-20261009` | 0 | 0 | 0 | 0 s |
| `4.0.21-20260929` | 338 | 9 | 4,943,798 | 22 s |
| `4.0.23-20261016` | 334 | 9 | 4,902,309 | 22 s |

四个成功项的 `entry_result` 均为 `REQUESTED`，`all_channels/rsa/aes_ready/admitted` 均为 true，
`video_init` 均为 `1280x720@30`。没有 `4.0.20-20261029` 这个测试项；本轮测试的是公开取得的
`4.0.20-20260929` 与 `4.0.20-20261009`。

### `4.0.20-20261009` 是 OS3-only 构建

该 APK 在 OS1、OS2、OS4 均表现为入口请求成功但 CarWith 进程立即退出；OS3 / SDK 36 同一 APK 正常出流。
reproducible 两次且 installed `base.apk` SHA-256 与测试 APK 一致，排除了安装未更新。

反编译该 APK 的 `com.carwith.launcher.UCarApplication` 可见：

```java
public static boolean v() {
    return Build.VERSION.SDK_INT == 36;
}

// onCreate()
if (s(2026, 10, 24)) {
    System.exit(0);
    return;
}
```

`s(...)` 在 `v()` 为 false 时显示“该CarWith测试版本只能用于OS3”并返回 true，随后进程主动 `System.exit(0)`。
OS4 logcat 中对应进程在 `onCreate CarlifeAdbActivity` 之前以 status 0 退出，故 7240 始终
`ECONNREFUSED`。这是 CarWith 自身设置的平台门禁。mcarplay 的协议与入口代码即使继续等待也无法解除；直接启动
CarWith 内部服务仍会先执行同一个 `Application.onCreate`。把它当普通 OS4 CarWith 更新测试会得到假失败。

### 边界与复现

- 50 个构建是当前公开取得的集合，不代表小米发布过的全部内部版本。
- OS1–OS3 使用 ranchu vendor/kernel 并与 Xiaomi system 混合，且 permissive；OS4 虽为 enforcing，仍是 AVD
  vendor/kernel。结果证明相应软件栈可建立源端媒体链路，不证明实体 Qualcomm vendor、真实车机、接收端解码、声音或触控。
- 2.x 旧版没有当前公开入口时，矩阵用 root 启动内部服务后由 mcarplay `ATTACH_EXISTING` 连接；这是受控探针，
  不等价于无 root 的正常用户流程。
- 测试脚本把隔离 AVD 时钟临时调到各内测构建有效期内，并在结束后恢复；这不改变构建在当前真实日期已到期的行为。
- 复现入口为仓库外的 `run_carwith_matrix.py`。有效结果目录分别为：
  `os1-thyme-a13/carwith-matrix/v-final`、`os2-fuxi-a15/carwith-matrix/v-final`、
  `instances/HyperOS_3/carwith-matrix/v-final`、`instances/HyperOS_4/carwith-matrix/system-base-v3`。
  OS4 的 `system-base-v1` 含未接受免责声明造成的无效失败，不作为兼容证据；`system-base-v2` 是较旧 mcarplay 构建，
  已由 `system-base-v3` 的当前构建复测取代。

## 入口兼容代码整理（2026-11-04）

正式会话与独立自检统一使用 `COMPATIBLE`：先连接现有七口，第一次连接失败后请求公开入口；入口缺失或不可调用时，
先确认 `su` 或已授权的 Shizuku 进程 UID 为 0，再启动原厂 `CarlinkService`，否则打开已导出的 CarWith 设置页，
提示用户选择百度 CarLife 无线连接。普通 UID 2000 不会被当作 root；命令返回失败仍报告失败；用户停止后不再发起后续入口。
入口过程在源连接线程中执行，不在 UI/媒体线程等待进程。不打开仅启动监听而不创建 CarWith 虚拟屏的百度 CarLife 首页。

这些变更补齐旧版没有 `CarlifeAdbActivity` 的启动路径，不改变认证、AES、视频解析、第三方 APK、系统权限或内测截止日期。
上述矩阵来自已记录的 AVD 和 APK 构建；本次整理还修正了 UID 检查与取消行为，最终提交构建尚未重新跑完整 AVD 矩阵或实体手机。
回归覆盖已有七口不重启入口、首次连接失败后的重试、取消、入口层级选择、非 root 拒绝和 root/Shizuku 服务结果。

## 车机离线后整夜出站探测与未选目标时的车机识别（2026-11-04，代码修正，未在车上验证）

来源：2026-11-03/04 两晚的 remote 调试日志（脱敏），手机 `2509FPN0BC`，车机为上节奇瑞艾瑞泽 8（蓝牙名 `Cloudrive-*`，SDP 未声明 iAP2 `…caff`，手机主动连入约 100 ms 即 `READ_FAILED`，需车机回连）。

- **现象一**：会话中车机 ACL 已断开，推流终止后日志为「CarPlay 会话结束（推流终止）——恢复蓝牙探测」，此后 `Iap2BluetoothClient` 约每 60 s 主动连车机一次；00:16–10:18 每小时约 55 次 `BT-DIAG … event=CONNECT_END outcome=FAILED reason=READ_FAILED`，只在 Doze 期间中断，连续两晚。会话结束只清除了 `BtSessionGate.sessionActive`，没有任何条件让出站循环在车机离线后停下。
- **修正**：清单接收器 `CarBluetoothReceiver` 记录每台设备最近一次 ACL 广播（`BtAclTracker`，与「上车自动连接」开关无关）。出站循环只在以下情况发起连接（`OutboundProbePolicy`）：该设备 ACL 已连上；用户点「连接」或 ACL 自动拉起后的 3 分钟窗口；推流终止后的 2 分钟宽限。窗口打开之后收到该设备的 ACL 断开即停，但本应用自己主动断开 HFP/A2DP 或发起出站 RFCOMM 期间（及其后 10 s 内）的 ACL 断开不算车机离线，重试照常进行到窗口结束（PR #29 审查补充）；本进程未见过 ACL 广播时，窗口过后以 HFP/A2DP 是否在线兜底（每设备 30 s 复查一次）。暂停期间只读内存状态，不发起蓝牙连接；车机重新上电时 ACL 连上，接收器照常拉起会话。
- **现象二**：未选目标车机时，`isCarDevice` 只按名称关键词（BMW/MINI/AUDI/PORSCHE/MERCEDES/BENZ/VOLVO/CARPLAY）判断，用户日志中 `Cloudrive-023564` 被记为「AUTO: 忽略非车机蓝牙」，另见 `VW BT 7094`、`i8` 等车机名。
- **修正**：判定移到纯函数 `CarDeviceClassifier.isCarDevice`。蓝牙设备类别为音视频大类的车载音响 `0x0420` 或免提 `0x0408` 时直接认作车机；音视频大类其它小类（耳机 `0x0404` 等）与可穿戴大类（手表）直接排除，即使名称含关键词。手机 `0x020C`、未分类 `0x1F00`、电脑及类别未知时仍按关键词兜底（台架接收端常跑在手机/电脑上），关键词新增 `Cloudrive`、`VW BT`。日志中的 `0x0404`、`0x020C`、`0x1F00` 设备在名称不含关键词时仍被忽略；`i8` 只有在系统报告车载/免提类别时才会被识别。

验证范围：JVM 单元测试与完整门禁。**未在车上验证**：车机上电时 ACL 广播能否把暂停中的出站循环恢复、奇瑞以外车机的设备类别、以及手机主动 RFCOMM 连接本身是否会产生短暂 ACL 连上广播，均需下一次实车日志确认。

## WinPlay：main 合入 `feat/vw-passat-2025` 后的台架回归（2026-11-04 15:08–15:12，UTC+8）

本轮安装合并提交 `c9b200f`（main `70fcad3` 合入 `feat/vw-passat-2025` `6e650da`）的 remote debug 包，版本 `0.1.3-rd-debug`
（versionCode 1030000）；构建前完整门禁与 remote debug 构建通过。证据为手机导出的诊断报告（原始未脱敏，只留在本机，未纳入仓库）
与用户反馈「WinPlay 已过」。

手机：Xiaomi `2509FPN0BC`，Android 17（SDK 37），HyperOS `OS4.0.4.0.XPBCNXM`，CarWith `4.0.23-20261016`（104000023），
小米 CarLife `8.8.5`（274）。接收端为 WinPlay，`srcvers=950.7.1`，策略命中 `protocol.probe` 与 `winplay.1.2.4.network-handoff`；
WinPlay 与 Windows 版本未记录。

- **连接**：车机经 iAP2 回连，完整 pair-setup（M2/M4/M6）与 pair-verify 一次通过；15:08:42 开始，15:08:52 RECORD，约 11 s 出首帧。
- **视频**：按 1920×1080@60 配置，实际约 20 fps，连续 3 分 56 秒共 4649 帧；IDR 固定每 40 帧，每帧 1 片。
- **触摸**：16 条触摸报文（`hidSendReport=16`），车机命令解析失败 0 条、非 200 应答 0 条。
- **音频**：t102/media AAC-LC 48 kHz。用户确认只在最后才放歌：CarWith MEDIA（44.1 kHz 双声道，由应用重采样）15:12:42 才到达，
  到会话结束共推 356 包（约 7 s）；本机自检没有解出样本（无法证伪），听感未单独确认。
- **蓝牙**：会话期间出站探测暂停，结束后恢复；已配对的奇瑞车机（`Cloudrive-*`）与非 CarPlay 设备按预期跳过，未干扰本次连接。
- **结束**：15:12:49 接收端先关闭屏幕数据口（EOF），音频 UDP 同时被拒；约 3 s 后用户在手机上点断开，TEARDOWN 时控制通道已被接收端关闭，
  按设计直接离开接收端热点。
- 结束时还记录了「会话在链路协商完成前被车机拆掉（~10s 看门狗形态）——不记音频档位」。WinPlay 加密会话会布防 MIB3 链路，
  但不会完成控制会话，这条守卫因此每次结束都命中，后果只是不记录音频档位；main 与 `feat/vw-passat-2025` 原本如此，不是本次合并引入。

结论：合并版本在这台 WinPlay 台架上的连接、视频与触摸通过，音频只覆盖约 7 s。本次合并**未在 DiPlay、macplay 与奇瑞艾瑞泽 8 上回归**
（用户决定直接合入 main），不对这三台作新的兼容性结论。

## 大众 ID7（VW4131）：推流中的 ctrl 邀请无人响应，约 18 s 后黑屏（2026-11-04，代码修正，未在车上验证）

- **来源：** 外部黑屏诊断（`id7-blackscreen-diagnosis.md`，本仓库未收录）。车机 `VW4131`、AirPlay `sourceVersion=320.17.7`。
  这份诊断记录了 15 次断流，每次断流前都有一次 `GET /ctrl-int/1/connect` 邀请。诊断方的结论是：Cinemo 栈车机在推流中发邀请，
  意思是要重建会话；手机不响应时，车机约 18 s 后自行拆掉会话，表现为黑屏。这是二手结论，本仓库没有原始报告可以复核。
- **原行为：** `CarPlayCtrlAdvertiser` 推流中收到邀请只计数、记日志。邀请只在连接阶段被 `awaitCtrlInvite` 和
  `watchForPendingStartSession` 消费，推流期间没有任何动作。
- **对应修改（离线通过，未上车验证）：**
  - **触发条件：** 车机自报型号符合 `VWxxxx`（ID7 `VW4131`、帕萨特 2025 `VW4211`；帕萨特的厂商字段报 Toppower，所以按型号匹配），
    规则 `vw.streaming-invite-reconnect`。
  - **动作：** 推流中收到邀请时，退役当前会话，按当前端点重走连接（刚收到的邀请算新鲜邀请）。
  - **防抖：** 每次重连后 15 s 内的邀请一律忽略。
  - **其他车机：** 只多记一行日志，行为不变。
- **待验证：** 需要在 ID7（`VW4131`）和帕萨特（`VW4211`）上确认两点：推流中的邀请之后重连能出画；重连后不会被下一次邀请反复打断。

## 2026-11-05：CarWith「返回车机」对应 CarLife 命令 0x10021（推断）

- **来源：** 用户提供的 mcarplay 0.1.5 支持报告（已脱敏），接收端 DiPlay（比亚迪，srcvers 950.7.1）。
- **现象：** 用户点 CarWith 界面右上区域的「返回车机」后，约 110 ms 内日志出现 `CARLIFE: 未处理命令 kind=0x10021 len=0 fields=[]`，
  每次点按一条；此前该命令被忽略，车机仍停在 CarPlay 画面。
- **结论强度：** 仅依据时序相关，未见协议文档；`0x10021` 无载荷。
- **对应修改：** 收到后经 AirPlay `modesChanged` 把主屏与主音频报归车机。**未上车验证**，需确认车机切回原生界面与音频交还。

## 2026-11-05 帕萨特 2025（VW4211）回主界面再进 CarPlay：三个实验策略（待实车）

背景：用户反馈帕萨特回原车主界面后再点 CarPlay 图标「有概率能进去」。最新报告（app 0.1.4，会话 b9fe5a45）里视频流本身无问题
（1874/1874 帧），重建主屏流加参数集补发并不能让接收端解码器稳定重新锁定；`scheduleTakeBackCheck` 此前只记日志，失败后没有动作。

本次在「显示设置」加入四选一实验策略（默认关；**仅当主页「车型适配」手动选了「大众」且在显示设置里选了某个策略时生效**，不按车型自动启用）：

1. 失败重建：拿回主屏 3 s 内车机无触控也无要关键帧时，自动重建一次主屏流（每次点图标最多一次）；
2. 失败断开：连续 2 次无反应就结束本轮（`PASSAT:` 日志），让用户重新连接；
3. 不重建：点图标时不重建主屏流，只重申归属 + 下一个 IDR 补参数集。

**证据状态：无。** 只有单元测试（`PassatReturnPolicyTest`）与构建通过，三者都未上车。「无触控且无要帧」的判据在用户拿回后 3 s 内没碰屏时
也会成立，可能误判，策略 2 尤其如此。请每次只选一个，上车反复「回主界面再进」，导出日志看 `PASSAT:` 与 `SESSION: 拿回主屏` 两类行，
把结果（成功次数/总次数）补记到本节后再下结论。

## Pixel 5 / AOSP 七口恢复（2026-11-06，台架临时方案）

Pixel 5（LineageOS/AOSP Android 16）上，CarWith `3.0.1-20240722` 的七个 CarLife 端口一直没有出现，
mcarplay 反复得到 `7240 ECONNREFUSED`。根因不在 mcarplay 的 TCP 或协议实现，而是三层源端阻塞叠加：

1. CarWith 创建 MIUI 私有窗口类型 `2998`、`2006`，AOSP 以 `permission denied for window type 2998`
   拒绝，CarWith 在监听七口前退出；
2. 绕过正常 UI 直接启动服务时，`ConnectTypeUtil` 仍为 `none`，`CarlinkService.prepareCast()` 不进入
   CarLife Wi-Fi AP 准备路径；
3. mcarplay 切到前台后，`CastingActivity.onStop()` 调用 `e1()`，将连接重置为 `none`、结束投屏并清理任务。

台架上用 Frida 最小 hook 补齐 `wifi_ap_carlife_connect`、跳过两个私有窗口辅助调用，并在 CarLife 会话期间
阻止 `e1()` 和 `q.k("none")` 清链；再由 root 以 `startType=4`、`carlife_wireless_type=Baidu_ap` 启动
`CarlinkService`。处理后七口持续监听，mcarplay 建立七路并持续发送视频。截至 10:54（Asia/Shanghai），源端累计约
`43,821` 帧、`729 MB`、观察约 `4,361` 秒；没有据此声明接收端长时间动态画面、音频、触控或真车兼容通过。

Frida/root 仅为 bench 手段，不是产品修复或无 root 方案；它不是完整的 OS1 移植。完整原因、最小 hook、启动顺序和
验证命令见 [CARWITH-PIXEL5-PORT-RECOVERY-2026-11-06.md](CARWITH-PIXEL5-PORT-RECOVERY-2026-11-06.md)。

## 正常小米：CarWith 入口已请求但七口未出现（2026-11-06 复核 2026-11-04 报告）

复核一份 Xiaomi `M2102J2SC` / Android 13 / CarWith `4.0.4-20260522` / CarLife `8.6.8` /
mcarplay `0.1.4` 的脱敏报告。16:21–17:02 的多轮自检中，除 16:57:44 的一次成功附着外，其余各次都在 25 秒内轮询 `7240` 62 次，均为
`ECONNREFUSED`，状态为 `entry=REQUESTED background=false entryBlockedSuspected=false`。导出时
「后台弹出界面」已允许，CarWith 入口 exported/enabled、功能开关和关键权限也正常，因此不能归因于
Pixel 5 的 AOSP 私有窗口崩溃，也不能仅归因于后台启动限制。

`entry=REQUESTED` 只表示 `startActivity()` 返回，不表示 `CarlifeAdbActivity` 被创建或成功启动
`CarlinkService`；CarWith 4.0.4 的入口还可能因无线开关、非 `none` 的遗留连接状态、CTA/权限页或内部服务失败
而静默结束。报告没有 CarWith 私有偏好、Activity/进程状态、logcat 和入口页面证据，无法进一步定因。

同一报告中 16:57:44 曾附着已有的七口（13 ms、`allConnectedOnce=true`），但发送 `0x18001` 后 8 秒无视频帧，
至 16:59:07 七路全部断开，`frames=0`。这证明七口存在不等于 CarWith 已创建有效的投屏会话。完整分析和下一步
取证命令见 [CARWITH-PIXEL5-PORT-RECOVERY-2026-11-06.md](CARWITH-PIXEL5-PORT-RECOVERY-2026-11-06.md)。

## 大众 VW4131：主音频归车机时三档音频 SETUP 全部 400（2026-11-06）

- **来源：** 用户反馈“无声音”的脱敏报告 `56b663a8-6973-4ba9-88ee-213162a99143`，mcarplay `0.1.5`（standard/release）。
  手机 Xiaomi `2509FPN0BC`，Android 17（SDK 37，build `CP2A.260605.016`），CarWith `4.0.23-20261016`（104000023），
  小米 CarLife `8.6.6`（258）。接收端 `/info` 自报 Volkswagen、model `VW4131`、`sourceVersion=320.17.7`；
  复现步骤、HyperOS 版本和接收端固件版本未提供。
- **画面与触摸：** 18:46 一轮视频持续约 29 秒、发出 1081 帧；18:46:17–18:46:27 收到多条 `hidSendReport`，
  因此本轮不是视频链路整体断开。CarLife 源端只记录到 `TTS`（16 kHz 单声道），未见 `MEDIA` INIT；
  报告中的 `audioChunks` 是 CarLife 输入计数，`audioPacketsSent=0` 表示没有任何音频包写到车机。
- **音频时序：**
  - 18:41:09 与 18:41:19 两轮 `/info` 把主音频报为手机持有；`t102/media/AAC-LC/48k` 的 SETUP 均返回 200，
    但接收端随即关闭控制通道，音频发送器在首包前停止。
  - 18:42:19 起重连后，`/info` 的主屏为主车机持有、主音频为车机借用；18:42:22、18:42:24、18:42:26
    对 `t102/media AAC-LC`、`t100/media PCM`、`t100/compatibility PCM` 的 SETUP 全部返回 `400 Bad Request`。
    18:45:42 一轮只有在主屏被 `requestUI` 拿回后画面正常，主音频仍归车机，三档 SETUP 同样全部 400。
  - 因而本次“无声音”的直接原因是没有建立 AirPlay 音频流，不是包已发送但接收端静音；音频包计数为 0。
- **相关性：** 同一份报告内，主音频归手机的两次 SETUP 为 200，归车机的十次为 400。仓库已记录的真 iPhone 时序也在
  `Main audio setting up` 前先报 `mainAudio controller`。因此高置信度指向主音频资源归属，而不是 AAC/PCM 编码器；
  接收端未返回 400 错误体，不能据此声称已取得完整协议解释。
- **对应修改（离线通过，未上车验证）：** 音频 SETUP 前新增一次 `modesChanged`，只把主音频报归手机，屏幕归属保持不变；
  车机以高于 userInitiated 的 take/unborrow 约束持有或借用主音频时不抢占、保持原归属，避免截断倒车提示音等。
  此时本次不发送 SETUP，等 `changeModes` 的 UNBORROW/UNTAKE 归还主音频后重试；claim 未被确认时不把 SETUP 400 写成
  该车机的格式失败记忆。
  `ModeArbiterTest` 覆盖低约束接管、`unborrowConstraint`/`takeConstraint=1000` 拒绝抢占、归还后只重试一次，以及
  “车机持有屏幕并借用主音频”的报告形态。定向单测与 Spotless 通过。需在同一台 VW4131 上复测
  `AUDIO: 音频流建立前主音频资源已报归手机`、SETUP 状态和实际声音，才能确认修复有效。
## 2026-11-06：艾瑞泽 8 固件/协议报告转为回归矩阵（源码对照，无新增设备验收）

输入为用户提供的 `FIRMWARE_PACKAGE_ANALYSIS.md`、`CARPLAY_PROTOCOL_ANALYSIS.md`、`FIRMWARE_CARPLAY_CHAIN.md`
与 `carplay-protocol-report.html/.pdf`。当前实车 SOC `M1E_IC2172/82_03_21.387_250619_R` 与本仓库历史证据相符，
但报告中的真 iPhone 会话不能当作本轮 MCarPlay 的验证。原始包、库、日志、配对材料未复制进仓库。

- **可用结论：** iAP2 PASS、入网、Bonjour/ctrl、pair-verify、MFi auth-setup、SETUP/RECORD 与音画触控独立验收。
  报告中的 `WirelessCarPlayStatus=1` 是能力更新，Linker `Connect(0)` 是会话事件；都不等同于应用已出画。
- **计时修正：** 30.002 s 的精确起点是车机 `TimerThread begin`；手机 `BT_LINK` 只提供近似对时提示。
  失败例执行 TIMEOUT → Stop/Bonjour 注销 → END，随后上层新一次 Start；不证明同轮无缝重连或上层一定自动重试。
- **实现范围：** 补合成 iAP2 回环、诊断时间线与 AirPlay 配对/停止边界，不改变现有 CHERY 匹配、挑战长度、单次 RECORD 或媒体策略。
  没有原始 plist/TLV/pcap，不能声称新增真实报文回放或 84/88 项逐包验证。
- **断开崩溃结论收敛：** 11 月 6 日用户转述另一边分析，与 11 月 3 日本文件保存的静态分析和 13 份历史 tombstone 摘要一致；
  本次未重新复核原始库或崩溃文件。直接机制为 Finalize 后周期回调仍从 `session+0x10` 取得空 server，
  在 `_PerformPeriodTasks+640` 访问 `0xac`；约 20 s 与 server 空闲阈值吻合，区别于建链阶段的 30 s watchdog。
  蓝牙关闭顺序、type-130、真实 MAC、来源名、speechMode、HKP、auth-setup、MFi 32B、结束原因和 TCP 残留的既有对照未消除崩溃。
  重复 RECORD / 多次 SessionStart 仍是优先触发候选；一条 started 日志不能代替实际 Start/timer 计数。
  回归矩阵补充独立观察至少 60 s、进程重启检查、可复现场景至少三轮及同停止逻辑的 RECORD 单变量归因要求。
- **仍未验收：** 当前候选在车上的音画触控、首次/复用配对、动态音频、断开后 60 s 与直接重连；
  11 月 3 日的原厂断开崩溃候选仍未证实修复，且 RECORD 与停止流程同时改变，候选通过也不能直接归因 RECORD。
  有线仍为“未实测”，不因包内存在 USB 模块改变结论。

完整的报告指纹、现有覆盖、新增用例、88 阶段实车检查点和 DiPlay/WinPlay/macplay/艾瑞泽 8 合并门槛见
[艾瑞泽 8 协议回归矩阵](ARRIZO8-PROTOCOL-REGRESSION.md)。新增 9 项测试，定向 49 项通过；完整 standard 848 项、remote 桥 24 项
通过，均 0 失败/0 跳过，Spotless、standard lint/debug 构建通过。上述离线结果不替代设备证据。

## 2026-11-06：HyperOS 手机端 SDP 生命周期与 AVD 检查（无新增实车验收）

两项手机侧 SDP/RFCOMM 公告改为共享生命周期，修复监听异常退出后 `running` 仍为真导致无法重新发布的问题。
复用蓝牙状态广播，在用户仍请求连接时恢复；用户停止、新轮次与蓝牙再次关闭会作废旧任务，自动恢复最多三次。
UUID、iAP2/认证、CHERY/RECORD 和媒体策略未改变，不按 HyperOS 大版本增加手机白名单。
新增生产生命周期回归 11 项，蓝牙定向 67 项通过；最新完整 standard 859 项、remote bridge 24 项均 0 失败/错误/跳过，
Spotless、standard lint/debug 构建通过。

本轮使用保留原数据的 Xiaomi system + ranchu 混合 AVD，保持 SELinux Enforcing，不代表对应实体手机原厂 ROM：

- HyperOS 3 / Android 16 API 36 / `OS3.0.2.0.WMCCNXM`：实际覆盖安装并进入连接流程，初始与蓝牙重开后两项公告均
  `SDP_REGISTER outcome=OK evidence=LOCAL_REGISTRATION_ONLY`；后台返回保留等待状态，确认用户停止后再次蓝牙重开未重新公告。
- HyperOS 4 / Android 17 API 37 / `OS4.0.24.0.XFRCNXM`：同一 APK 安装并通过首页、声音与电池优化提示进入连接流程；
  初始与蓝牙重开后两项公告注册、后台返回、确认停止后不再恢复均与 HyperOS 3 一致。该实例有主副屏，截屏固定使用主屏 ID。
- HyperOS 2 / Android 15 API 35 / `OS2.0.215.0.VMCCNXM`：覆盖安装成功，启动后空白；本轮三份退出记录均为启动阶段 ANR，
  未取得可归因的线程栈，未覆盖公告/连接，不记为通过。
- HyperOS 1 / Android 13 API 33 / `V816.0.4.0.TGACNXM`：追加观察 150 s 后仍处开机动画，zygote 重启、package 服务不存在，
  未达到安装运行 APK 的条件，不能据此判定真实 HyperOS 1 手机兼容性。

APK 指纹、完整矩阵、截图/日志的证据边界及同车换手机步骤见 [HyperOS 手机兼容记录](HYPEROS-PHONE-COMPATIBILITY.md)。
没有操作当前连接的真实手机、车机或接收端，没有新增车机发现、iAP2 回连、媒体、触控或断开后原厂稳定性验收。

## 2026-11-06 帕萨特 2025 车机持有主屏时仍持续发送视频（通用修复）

- **来源：** 帕萨特 2025 车主反馈，mcarplay `0.1.5` 支持报告 `53afaae1-7c74-402f-9f6d-0cf023fa1d9e`。
  接收端 `VW4211` / `firmwareRevision=5739` / AirPlay `320.17.3`；会话 `0266d30e` 本身已稳定推流 191 秒、发送 6141 帧。
- **现象：** 车主报告「倒车应该断开连接」。日志中 `17:02:22.565` 与 `17:04:34.497` 两次主屏被车机拿走
  （`changeModes`，`transferType=1` TAKE，约束 500），此后仍出现
  `VIDEO: CarWith 帧 ... 已发送`；两段分别持续约 10.3 秒和 14.3 秒。导出时 `sourceVideoFrames=6141`、
  `videoFramesSent=6141`，确认不是只收到 CarWith 帧，而是实际写入了屏幕流。
- **归因边界：** 这份日志没有倒挡事件，只有主屏资源从手机转给车机。报告的 `changeModes` 全是 TAKE，没有 BORROW，
  因此不能据此把倒车和「返回原车主界面」区分开。修复不按品牌或倒挡识别，而以 CarPlay 资源归属为准：
  主屏不归手机时，屏幕视频没有输出意义。
- **对应修改（本提交，未在车上验证）：** `VideoSender` 每帧检查 `ModeArbiter.phoneOwnsScreen`。主屏归车机时
  丢弃全部视频帧，包括 IDR；屏幕流 socket、CarWith、iAP2 与音频不关闭，keepAlive 继续发送。主屏归还后等待新的
  IDR，重发参数集，并每秒重试关键帧请求直到 IDR 到达，之后才恢复全帧率。若暂停期间车机重新拿走主屏，门控重新进入暂停。
  诊断层收到 `SCREEN_OUTPUT` 暂停/恢复事件；主屏让出期间不再把 `lastVideoMsAgo` 增长误报成视频停滞。
- **验证范围：** JVM 状态机测试与本地 TCP 传输测试覆盖「暂停时零视频帧」「归还后 P 帧仍被拦住」「首次关键帧请求失败后重试」
  「新 IDR 后恢复」。
  **未在帕萨特或其他车型上实车验证**；仍需确认倒车影像、恢复延迟、触控以及不同车机归还主屏时的 `requestUI`/`UNTAKE` 时序。
- **VW4131 倒车复核（2026-11-06 18:53，旧构建）：** 大众 ID.7（`VW4131`，AirPlay `320.17.7`）日志在
  `18:53:10.197` 收到主屏 `changeModes`：`transferType=3`（BORROW）、`borrowID=4`、
  `unborrowConstraint=1000`；`18:53:38.382` 自动归还主屏。借用持续约 28.2 秒，期间旧版 `0.1.5` 仍从
  `VIDEO: CarWith 帧 #3721` 持续发到 `#5100`（约 1,379 帧），且没有 `SCREEN_OUTPUT`/`screenSuspended` 字段，
  说明该 APK 尚未包含本修复。该载荷也确认：借用状态下 `requestUI` 必须遵守 `unborrowConstraint`，不能把倒车画面抢回；
  本提交已解析该字段并加入精确载荷回归。同一报告的主音频也以 `transferType=3` 归车机，三档音频 SETUP 均回
  `400 Bad Request`；音频候选现在会先检查 `phoneOwnsAudio`，资源被车机占用时不再轮换格式或写入“格式不兼容”记忆。

## 2026-11-06 小米 17 Pro Max + DiPlay：用户确认无问题

- **来源：** 用户口头反馈「diplay+xiaomi 17 pro max没问题」。
- **已知：** 手机 Xiaomi 17 Pro Max，接收端 DiPlay；用户确认本次连接无问题。
- **未记录：** 具体构建版本、HyperOS/CarWith/小米 CarLife/DiPlay 版本、连接步骤，以及视频、声音、触控各自是否覆盖。
  本条目只记录一次用户确认，不扩展为车机兼容或长期稳定性结论；WinPlay、macplay、艾瑞泽 8 与真车仍待回归。

## 2026-11-06 Pixel 5 / Android 13：0.1.6 蓝牙公告与恢复（无接收端验收）

- **环境：** Google Pixel 5（redfin），Android 13 / SDK 33，build `TQ3A.230901.001`（user）；mcarplay `0.1.6-debug`；
  蓝牙开启，本机蓝牙地址可由系统读取（真实地址不在本文记录）。
- **观察：** 点「启动连接」后两项公告 `SDP_REGISTER` 均为 `outcome=OK evidence=LOCAL_REGISTRATION_ONLY`
  （IAP2 `…caff`、CarPlay `2d8d2466…`），两个 listener `listening=true`，界面进入等待车机回连。
- **恢复：** 关闭蓝牙收到 `SERVER_STOPPED` 与 adapter OFF；重新开启后两项公告再次注册并出现
  「已恢复本机 iAP2/CarPlay 公告」。点「取消连接」并确认后监听停止；再次关闭/开启蓝牙，新增 `SDP_REGISTER` 为 0
  （用户停止后不复活）。
- **边界：** 没有实体车机/接收端，只证明本机 SDP 注册、监听与生命周期恢复，不代表车机发现或回连。
  此前 HyperOS 1 / API 33 AVD 未能完成开机，本条补上一个真实 API 33 设备的本地结果。

## 上汽 AH4EM：清单只声明 0x4300/0x4301，0x4300 从未真正发出（2026-11-15，issue #69，代码修正，未在车上验证）

手机 Xiaomi `M098FE`（蓝牙名 REDMI K100 Pro Max），Android 17（SDK 37，`CP2A.260605.016`）；CarWith
`4.0.23-20261016`（104000023）、小米 CarLife `8.8.5`（274）、Shizuku 已就绪；mcarplay `0.1.7`（1070000）
standard/release，签名摘要 `ea628c8b`。接收端 iAP2 `0x1D01` 自报 `AH4EM-ZXD END 01` / model `AH4EM` /
`SAIC MOTOR Overseas Intelligent Mobility Technology Co., Ltd.`，车机屏蓝牙名 `SAIC_7957`；具体车型与车机
固件版本未知。报告 ID `646735b7…`、导出 2026-11-15 04:05Z，原文不入库。本条只来自这一份报告，不据此声明
任何车型或 `SAIC MOTOR` 家族兼容性。

- **蓝牙到认证全部通过：** SDP 8 个服务（含 `…cafe`），主动连入 200–500ms；`0x1d00/0x1d01/0x1d02`、
  `0xaa01/0xaa03/0xaa05` 每轮均到达（识别 23 次）。
- **能力清单（每轮一致）：** 车机发送清单 `0xaa06 0x4301`、可收清单 `0x4e09 0x4300`；`StartHID(0x6800)=不发`、
  `CarPlayStartSession(0x4301)=会发`。没有任何 `0x57xx`，也没有任何 `0xEA` 消息或 EA 协议组件。
- **卡点：** 报告全文 `tx=0x5702` 44 次、`rx=0x5703` 0 次、`rx=0x4301` 0 次、真正发出的 `0x4300` 0 次。
  画像判 `UNKNOWN`（稀疏清单）→ 走旧协议 → 救援循环的退出条件是整轮 `deadline`，于是每轮都等到车机
  自己拆链（23 轮中 15 轮在识别后 55–61s），之后才去发 `0x4300`，通道已死。报告的
  `SESSION 失败 - iAP2 链路在发送 0x4300 时关闭` 因此是「拆链后往死通道写」的误导性措辞，不是 0x4300 导致拆链。
- **代码修正（未上车验证）：**
  1. 车机声明「可收 `0x4300` + 会发 `0x4301` + 未声明 `0x57xx` + 无 EA 组件与 EA 消息」时，`0x4300` 在 `0x5702`
     之后**立即**发出，与 `0x5702` 并行；`0x5703` 的救援等待改由「凭据等待额度」封顶，并让先行到达的
     `0x4301` 提前结束等待。`0x4300` 本轮幂等，只会发一次。
  2. 发送失败文本区分「链路已被对端关闭」与「链路仍在线但写入被拒」，并附链路终止原因。
- **为何不改 `ReceiverProfile.classify()`：** issue #69 建议新增「收 `0x4300` + 发 `0x4301` + 无 `0x57xx` → NEW」。
  本仓库记录的奥迪 MMI 3315 识别帧是收 `{0x4e0c,0x4e09,0x4300,0xea00,0xea01}`、发 `{0x4301,0xea03}`，
  在这条判据上与上汽 AH4EM **同形**；而 2026-10-22 真车日志已定谳跳过 `0x5702` 会让奥迪不启动 AirPlay
  服务（45 次 ECONNREFUSED）。两者只能靠 EA 与旧协议声明区分，所以分派保持不变，只新增按能力门控的时序。
  该决定由 `ReceiverProfileTest.availabilityOnlySparseListsStayUnknownForBothAudiAndSaicShapes` 与
  `Iap2SenderSessionTest.audiSparseEaDeclarationKeepsLegacyTimingAndUsesWifiCredentials` 钉住。
- **未验证：** 车机是否真的会回 `0x4301`（报告只证明它会声明、且 `0x4300` 从未发出）；`0x4300` 与 `0x5702`
  并发的车机侧反应；6 秒凭据等待额度对其它接收端的影响；DiPlay / WinPlay / macplay / 奇瑞艾瑞泽 8 四接收端
  回归未跑。
- **车主复测步骤：** 用含本修改的构建重连该车机，确认日志出现 `tx=0x4300`（且仅一次）、随后 `rx=0x4301`、
  `0x4301 自带 AP` 与 Wi-Fi 入网；同时导出新报告。若 `0x4300` 已发出但 `0x4301` 仍不到，说明车机等的是
  其它前置条件，需要报告中的 `0x1d01` 清单与 `LINK` 帧重新定谳。
- **审查后补充（PR #71）：** 缩短 `0x5703` 等待窗口会引入一个回归——保活期只特殊处理了 `0x4301`，
  晚到的 `0x5703` 会被当普通 keep-alive 只记长度丢掉；对「清单稀疏但实际支持旧协议」的接收端，
  这等于把唯一的热点凭据扔掉，从能入网退化为永不入网。现在保活期也解析并交付晚到的 `0x5703`
  （仅在凭据确有变化或本轮尚无完整配置时回调，避免车机周期重发反复推翻网络绑定）。
  该回归由 `Iap2SenderSessionTest.lateWifiConfigurationAfterPhaseOneIsStillDelivered` 钉住
  （已验证去掉该处理时用例失败）。

## BOX OFF 的出图链路：CarWith 画面 → 编码器 → AirPlay → 车机（2026-11-15，静态分析 + 上述奔驰日志）

本节回答「它为什么能出图」，用的仍是上节那个闭源 APK 与 2026-11-07 的两轮日志（`a13ca61c`、`f72cfee4`）。
所有结论都来自 APK 静态代码与该日志的交叉印证，**没有本仓库代码变更**，也不构成任何车机兼容性证据。

- **链路总览（与 mcarplay 方向相反）：** `prepareCast`（事务 1）写入
  `int 1 / width 1624 / height 1278 / dpi 160 / Parcelable Surface`，这块 Surface 是**它自己编码器的输入面**
  （`Ct5VideoCodecSession.createInputSurface`）。CarWith 收到后直接把 CarLife 界面渲染进这块 Surface，
  手机端只做一次编码，没有解码、缩放或合成。日志两侧对得上：
  `prepareCast accepted size=1624x1278 dpi=160 encoderFPS=30`、
  `Video encoder=c2.qti.avc.encoder size=1624x1278 fps=30 bitrate=7783020 input=CarWith-Surface;
  queue=direct no unbounded buffering`。
  因为像素尺寸在 `prepareCast` 时就按车机 `/info` 原样给定，
  **「CarWith 输出尺寸 ≠ 车机屏尺寸」这个问题在它的架构里不存在**；mcarplay 的 `CarWithTranscoder`
  （硬解 → GL 拉伸 → 编码）在它这里没有对应物。
- **编码器参数（`surfaceInput=true` 分支）：** `color-format=0x7f000789`（Surface）、`bitrate`、`frame-rate`、
  `i-frame-interval = Ct5Variants.keyframeInterval()`（本次 `negotiation profile=modern-base` ⇒ `g==1` ⇒ 1 秒）、
  `profile=1`（Baseline）、`max-bframes=0`；Surface 路径额外写 `max-fps-to-encoder=fps` 与
  `repeat-previous-frame-after = 1e6/fps`（微秒，即 1/fps 秒）。`Ct5EncoderPolicy` 再克隆一份 format 加
  `priority=0`、`latency=1`、`bitrate-mode=2`（CBR），`configure` 抛异常时 `reset()` 并按原 format 重配一次。
  **没有指定 `level`**，交给编码器自选。
- **码率公式：** `coerceIn(w*h*fps/8, 2_000_000, 12_000_000)`。1624×1278@30 = 7,783,020 bps，与日志
  `bitrate=7783020` 逐位吻合，说明本次 clamp 未生效、走的正是这条公式。对照 mcarplay 的
  `w*h*6` clamp 2–10 Mbps：1624×1278 处 mcarplay 会取 10 Mbps（更高），1280×720 处 mcarplay 取 5.5 Mbps 而它取
  3.46 Mbps——两者不是一个量纲的策略，不能直接说谁更清晰。
- **取帧与时间戳：** `Ct5VideoDrain.dequeue` 只在请求超时**恰好等于 2000 µs** 时改按 30 000 µs 取帧（日志
  `timeout-us=30000 original-timeout-us=2000`），避免 2 ms 空转；编码输出 PTS 非递增时整体加偏移修补
  （日志 `same-pts=0 backward-pts=0`）。同一个编码器同时只允许一个 relay 写在途，`Ct5RelayQueue` 用代际号校验，
  重入直接抛 `Overlapping relay sends`。
- **队列与丢弃：** `Sink.frames` 是容量 8 的 `Channel`，初始 `awaitingKey=true`；`trySend` 失败时**清空整个队列**
  （逐个 `tryReceive` 并累计 `dropped`、记 `queue-overflow-drained`），置 `awaitingKey=true`，然后
  **只有当前这一帧是关键帧才重新入队**，否则调 `Ct5RelayRecovery.request`（最多 3 次、间隔 ≥1 s）去要一个 IDR。
  正常路径日志 `produced=151 delivered=151 dropped=0 queue-avg-ms=1.14 queue-max-ms=20.4`，30 fps 全程无堆积；
  写阻塞那次最后的统计窗口只剩 `produced=9 delivered=9`（12:04:25），随后 12:04:26–29 出现 3 条
  `origins=overflow` 要帧请求——这正是 `trySend` 失败 → 清队 → 补 IDR 的路径，只是会话在 12:04:38 结束，
  没能再打出一行带 `dropped` / `queue-overflow-drained` 的统计，因此**丢帧数量未记录**。
- **线格式与 mcarplay 逐字节相同：** config 为 128 字节头 + avcC（u32LE body 长度、`[4]=1`、`[6]=4` 表示加密、
  偏移 16/20 写宽高的 f32LE）；frame 为 128 字节头 + body + 16 字节 tag，头部 `[0]` 写 body+16，NTP 32.32 在
  偏移 8，ChaCha20-Poly1305 以整头作 AAD；NAL 用 4 字节 BE 长度前缀，关键帧判定为 NAL type 5。与
  `app/src/main/java/com/mcarplay/app/video/VideoSender.kt` 的实现一致，没有新增格式发现。
- **NTP 与帧计数的两处差异（仅记录，不建议在无证据时改动）：**
  ① 它把帧时间换算成 wall clock 后**显式加 1904 纪元偏移**
  `((epochMillis/1000 + 2208988800) << 32) | frac`（`baseMillis` 取 `System.currentTimeMillis()`）；mcarplay
  直接拆 `System.nanoTime()`（全仓库搜不到 `2208988800`）。**本日志只证明奔驰接受带纪元的那种**，mcarplay 的
  变体在这台车上没有证据，不能据此说「两种都行」。
  ② ChaCha 帧计数是 session 级 `Ref.LongRef`，只在会话建立时创建；两轮日志各发出 2 条
  `Video codec configuration sent sps-bytes=19 pps-bytes=4`（`a13ca61c` 在 +6.3 s 与 +15.6 s，后者与
  CarWith 把帧率从 30 降到 20 同一秒），期间计数不归零，与 mcarplay 的 `frameCounter` 不因重发 config
  归零一致。**注意 `configurations=` 不是配置包数量**：`a13ca61c` 在只发过 1 条配置时记 `configurations=2`，
  发出第 2 条后记 `configurations=4`；该计数的确切语义未从代码确认，不要拿它当「重发次数」。
- **关键帧请求：** `MediaCodec.setParameters(Bundle{"request-sync"=0})`；`"request-sync"` 就是
  `MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME` 的字符串值，源码里写成字面量，所以按常量名 grep 曾落空。
  请求带来源标记（`peer` / `overflow` / `restore` / `watchdog` / `unattributed`），日志
  `Video keyframe request submitted; origins=…; IDR-output=unverified`。本次两轮日志去重后共 5 条：每轮各 1 条
  `origins=unattributed`（会话建立后 6–15 s，首次出画前），另 3 条 `origins=overflow` 全部落在
  `f72cfee4` 那次写阻塞里（12:04:26/28/29）——**队列溢出丢掉帧之后它会主动补一个 IDR**，
  这与 mcarplay「溢出后等下一个 IDR」的做法是同一目的、不同触发方式。
- **输出停滞看门狗：** `Ct5VideoWatchdog` 每秒读一次「上一次成功写完的时刻」（`sentAt`），20 s 无更新 → 请一次
  关键帧（最多 3 轮，每轮间隔 20 s）→ 仍无输出则停止自动补救并记 `automatic keyframe requests exhausted`，
  **不拆传输**；恢复后记 `output resumed`。本次日志 0 条 `VIDEO_HEALTH`——它一次都没触发。
  同一段日志里确有一次**写阻塞**可作反证：`f72cfee4` 的 `actual-send-fps` 在 12:04:11 → 12:04:16 →
  12:04:21 依次为 12.95 → 2.19 → 0.0，12:04:20 的 `VIDEO_DRAIN` 整 5 s `outputs=0`，同时出现
  `Video transport write pending for 5s` 与 `VIDEO_OUTPUT status=pending stage=write age-ms=5848`；
  看门狗全程没触发（该窗口内的 3 次要帧来源是 `overflow` 而非 `watchdog`），12:04:31 后自行恢复到 20.96，
  恢复原因日志未写明。也就是说**卡在 socket 写上的停滞不会更新 `sentAt`，20 s 阈值对这类停滞偏宽**。
  mcarplay 侧两道相关机制是：
  `TcpLiveness`（keepalive 10 s/3 s×3 + `TCP_USER_TIMEOUT` 20 s，判死约 19 s）与
  `PassthroughStreamStats` 的 ≥500 ms 发送间隔统计（`sendStalls`，只计数不动作）。若要在 mcarplay 补看门狗，
  需要区分「编码器无输出」与「socket 写阻塞」两种情况，不能照抄它这一个 20 s 阈值。
- **几何与编码能力探测：** `Ct5VideoSelection.geometry(display, fallback)` 只要车机 `/info` 尺寸可用
  （偶数、128–4096、w·h ≤ 8,294,400）就原样采用，否则退到第二候选，均不可用直接抛异常（早失败）。
  `NativeVideoSelection` 先用 `MediaCodecList.findEncoderForFormat` + `areSizeAndRateSupported`
  以带/不带 `i-frame-interval` 两种 format 校验，再从所有支持 `COLOR_FormatSurface` 的编码器收集
  `getWidthAlignment`/`getHeightAlignment`，按对齐把车机尺寸向上取整生成候选，挑宽高比最接近且被支持的一组。
  日志 `VIDEO selection receiver=1624x1278 maxFPS=30 maxFPS-present=true selected=1624x1278@30`。
- **帧率跟随 CarWith：** `selectVideo` 从 CarWith 的 settings Bundle 读 `max-fps-to-encoder`，落在 1–60 才采纳为
  `nativeFps`；对外 `selectedFps = min(nativeFps, clamp(receiverFps,1,60))`。运行中 CarWith 改帧率会走
  `formatFor(fps)` 重算 `frame-rate`/`max-fps-to-encoder`/`repeat-previous-frame-after` 与码率
  （`oldBitrate*newFps/origFps`，无 bitrate 键时用 `w*h*fps/8`，仍 clamp 2–12 Mbps）后 `configure` 重配编码器。
  本次两轮日志的 `requested-fps` 都只有开头 1–4 个统计窗口为 30（每个 5 s），此后全部为 20——**CarWith 中途
  把帧率降到 20，它跟随即改编码器**；mcarplay 只在 `VIDEO_INIT_DONE` 把 fps 解析进 `videoFormat` 并记日志，
  发送端帧率始终取面板设置（`DisplayPrefs.fps`），运行中不跟随 CarWith。
- **它没有屏幕流 keepAlive：** 全 APK 找不到 opcode 2/5 的构造，只有车机 `/info` 的 `keepAliveLowPower` /
  `keepAliveSendStatsAsBody` 字段名；`/feedback` 属 RTSP 层、与视频数据口无关。奔驰 12 分钟裸发帧未断流，
  但这不能推翻 mcarplay 的做法（`VideoSender.kt` 注释记录：奥迪 3315 缺这条时 RECORD 后约 10 s 会被 reset
  整轮会话，2026-10-19 两轮实测；该证据只存在于代码注释，本文件尚未收录对应日志）——两条观察指向不同的
  接收端，keepAlive 保留。
- **对本仓库的可用结论（按性价比排序，均需真机验证后才算落地）：**
  ① 编码器补 `max-bframes=0` 与 `repeat-previous-frame-after`，Surface 路径再试
  `priority=0/latency=1/bitrate-mode=2` 并在失败时按原 format 重配——改动小、可回退，且直接针对「首帧慢 / 车机
  等参考帧」这类现象；② 透传队列 64 → 8 帧：64 帧在 30 fps 下允许约 2.1 s 积压，会把「车机慢一拍」放大成
  「越来越慢」，8 帧约 270 ms，溢出丢到下一个 IDR 更符合实时性；③ 增加输出停滞看门狗，但要分两类：
  编码器无输出（补关键帧，最多 3 轮）与数据口写阻塞（不补帧，只记诊断，交给 `TcpLiveness` 判死）；阈值取
  5 s 量级报警、20 s 量级判失败——BOX OFF 的单一 20 s 阈值在它自己的日志里就没覆盖到那次十余秒的写阻塞；
  ④ 把编码能力探测前置到 `configure` 之前（`findEncoderForFormat` + `areSizeAndRateSupported` + 对齐收集），
  选不出可用几何就明确失败。
  **不照抄的：** 省掉 keepAlive、放弃 `KEY_LEVEL=4.0`（`VideoSender.kt` 记录：奥迪 DELPHI 对 level 3.2 静默
  不渲染，2026-10-22 奥迪 0628 真机定谳）、CBR 与 NTP 1904 纪元（两者在本仓库均无证据）、以及「把画面直接
  交给 CarWith 渲染进编码器 Surface」这条路线（依赖同包名冒充，本仓库明确不做）。
- **边界：** 上述全部来自一台车（MBUX `MB_E-P-4`，`maxFPS=30`，CarWith `4.0.20-20260923`）的一段日志与静态代码。
  任何一条落地前都要按本文档的记录要求补手机型号、HyperOS、CarWith/CarLife 版本、接收端与固件、连接步骤与
  观察到的画面/声音/触控，不能据此声称任何车机受支持。

## BOX OFF 的蓝牙公告与「伪装 iPhone」：三层里只有一层是协议层的（2026-11-16，静态分析 + 上述奔驰日志）

本节回答「它在蓝牙侧是怎么被车机当成 iPhone 的、有没有本仓库能借鉴的部分」。对象仍是那个闭源 APK 与
2026-11-07 的两轮日志（`a13ca61c`、`f72cfee4`）。**没有本仓库代码变更**，也不构成任何车机兼容性证据。

- **先看结论最重要的一条：奔驰那两轮成功会话，三层伪装一层都没启用。** 两轮 `Session begin` 都写
  `profile=hangsheng-responder-then-generic wireless-experiment=true reference-handshake=false
  eir-experiment=false native-modify=false`；全文没有 `Module entry` / `Native module loaded` /
  `HFP identity` / `CarPlayEirHook` 任一行（各命中 0 次），也没有 `Requesting system discoverability`。
  蓝牙侧只留 `Inbound iAP2 phone SDP listener registered uuid=00000000-deca-fade-deca-deafdecacafe
  wait=60000ms continuous=true selected-peer=…; discoverability not requested`，
  随后 `RFCOMM inbound accepted`。所以「它像 iPhone 所以奔驰连上了」这个解释在这两轮里不成立——
  连的是应用层默认路径。
- **它确实带了三层伪装，但分别需要不同的代价：**

  | 层 | 做法 | 代价 | 本次是否启用 |
  |---|---|---|---|
  | 系统蓝牙（SDP/EIR） | Xposed 注入 `com.android.bluetooth`，再由 `libcarplay_eir_hook.so` 改 `SDP_AddSequence`、`WriteEIR` | 越权 + 锁死一台 ROM | 否 |
  | HFP AT 身份 | hook `HeadsetStateMachine.processAtCgmi/Cgmm/Cgmr`、`HeadsetNativeInterface.atResponseString` | 越权（AT 应答由系统 BT 栈生成） | 否 |
  | iAP2 协议身份 | 0x4300 里填 Apple 形态的传输标识串 | 纯应用层 | 是 |

- **系统蓝牙层（`hook/BluetoothHook` + native）：** 三重门禁是 SDK==37、整机 fingerprint
  `Xiaomi/pudding/pudding:…OS4.0.0.32.XPCCNXM`、`/apex/com.android.bt/lib64/libbluetooth_jni.so` 的
  SHA-256 `047c9421…`；任一不符只记日志、不装 hook。native 侧两条可观察的日志串说明了它改什么：
  `SDP phone registration handle=0x%08x mode=modify attr=0x0001
  classes=[00000000-deca-fade-deca-deafdecacafe,0x1101] result=%d; existing RFCOMM channel preserved`
  （在系统里补一条「手机 iAP2 + SPP」服务记录，并保留已有 RFCOMM 通道），以及
  `EIR write #%u mode=%s valid=%d used=%zu phoneUUID-before=%d phoneUUID-after=%d patch=%s fec=%u`
  （在 EIR 的 128 位 UUID 列表里塞入手机 UUID，并报告占用字节数与是否被补丁成功）。
  `mode` 有两档，`observe` 是默认，`modify` 由带签名权限的广播开启且**租期 180 秒**
  （`Mode applied=%s; modifying lease=180s; existing EIR refresh requires a system write`）。
  另一条 `EIR write #%u forwarded opcode=0x0c52; controller completion not observed` 是它自述的边界：
  只拦到下发、拿不到控制器完成回执。
- **HFP 身份层（`hook/HfpIdentityHook` + `HfpIdentityProfile`）：** 把 `CGMI`/`CGMM`/`CGMR` 的应答
  分别换成 `Apple Inc.` / `iPhone` / `iOS 26.0`。它自己在安装日志里写明默认是 observe、
  且 `test values are not captured from a real iPhone`；每替换一次都打 `profile=generic-Apple-unverified`。
  也就是说这三条字符串**不是从真 iPhone 抓来的**，是猜的。
- **协议身份层（`Ct5Variants.availabilityBody`）：** 0x4300 参数 0 由 9 字节前缀加
  `00008110` + 本机 MAC（12 位大写无冒号）+ `0000` + NUL 组成，参数 1 是小写冒号 MAC。
  奔驰那轮日志里逐字节对得上（`TX CSM 0x4300 parameter=0x0000 … hex=00 05 00 00 01 00 1D 00 01 30 30 …`，
  `parameter=0x0001` 为 `…39 63 3a 39 65 …`）。取不到 MAC 时回落到硬编码常量
  `00008110000105201EDA801E`——这看着是某台真机的标识，**不能抄**。
  对照本仓库：`Iap2SenderSession` 的 0x4300 用 `Iap2Csm.group(1, u8(0,1), string(1, bluetoothMac))`，
  0x4E0E 也用真实 MAC，设备 UUID 由本机 MAC `nameUUIDFromBytes` 派生——同样“稳定且属于自己”，
  但没有借用别人的标识。
- **它在 0x4E09 里并没有冒充 iPhone：** 日志 `TX CSM 0x4E09 … hex=43 61 72 50 6C 61 79 20 41 6E 64 72 6F 69 64 00`
  就是 `"CarPlay Android"`，mDNS 实例名同样是 `CarPlay Android <后缀>`。本仓库的 0x4E09 发的是本机蓝牙名
  （取不到时回落 `iPhone`）。**在“设备显示名”这一层，它比我们更不像 iPhone**，
  可见显示名不是它被接受的原因。
- **SDP 公告：我们比它更全。** 它定义了 `PHONE_EIR_UUID = 2d8d2466-e14d-451c-88bc-7301abea291a`，
  但全 APK 只把 `ACCESSORY_UUID`（`…caff`）用于设备列表匹配，**从不注册** `2d8d2466…`；
  注册的只有 `listenUsingRfcommWithServiceRecord("CarPlay Probe", …cafe)`。
  本仓库 `PhoneSdpRecords` 同时注册 `…cafe` 与 `2d8d2466…`（后者有 2022 艾瑞泽 8 的正面证据：
  车机 `isSupportCarplay()` 由 false 翻为 true）。这条**不要后退**。
- **可被发现窗口：它走系统弹窗，我们从不请求。** 无指定目标时它在开始等待前发
  `REQUEST_DISCOVERABLE` 300 秒；已处于可被发现（`getScanMode()==23`）时复用现有窗口、不重复弹窗
  （`Already discoverable; reusing current window without another system dialog`）。
  本仓库全源码没有 `REQUEST_DISCOVERABLE` / `setScanMode`，连 `BLUETOOTH_ADVERTISE` 都没声明。
  已配对的真车场景（车机在**自己**的列表里回连手机）不需要它，所以这只在“首次配对、且要在手机列表里
  让车机发现本机”时才有意义——属可选补齐，不是缺陷。
- **RFCOMM 通道：它在无目标时硬编码 29。** `Ct5RfcommServer.listen(adapter, 29)` 反射调
  `listenUsingRfcommOn`。这与它的 SDP 补丁是一套（补丁日志 `existing RFCOMM channel preserved`），
  单拎出来只会和系统通道分配打架。本仓库一律 `listenUsingRfcommWithServiceRecord`，不借鉴。
- **链路协商角色：它先当响应方。** `BluetoothSyncExperiment.HANGSHENG_RESPONDER`
  标 `accessory-initiated`、`peerSynWaitMillis=25000`，日志为
  `SYNC EXPERIMENT round=1/2 profile=hangsheng-accessory-initiated RFCOMM-initiator=car
  iAP2-initiator=car fresh-RFCOMM=true`、`Probe start: … peer-SYN-wait=25000ms; marker-timeout=12000ms`；
  失败一轮后才退到通用档。本仓库 `Iap2LinkChannel` 一律 `engine.start()`（marker + SYN 都主动发），
  `startResponder()` 已实现但只用于虚拟 EA 链路。我们有自己的反向证据：
  事件通道上“主动发 SYN 且被 500 ms 重发放大”会把车机 CarPlay 栈打懵（见 `Iap2LinkEngine` 注释，
  2026-10-11 实测）。**这条值得做成画像档位、默认关闭**，不宜改默认值。
- **最值得借鉴的一条：用对端声明清单过滤可选消息。** `WirelessBootstrap.publish()` 在发
  0x4E0D / 0x4E0E 前逐条查车机在 0x1D01 参数 7 里声明的“可接收”清单，未声明就跳过并记
  `negotiation profile=MODERN skip=0x4E0D reason=accessory-did-not-advertise`（每轮 2 条：iap2 与
  runtime-command 各一条，日志轮转后重复成 6 行）或 `skip=0x4E0E`。奔驰两轮都跳过了 0x4E0D。
  注意它的 0x4300 **不**走这张清单，而是由 `Ct5NegotiationProfile.sendsAvailability4300()` 决定；
  这一点与本仓库按链路代际决定是否发 0x4300 的结构不同，不能照搬。
  本仓库 `sendDeviceStateGreetings()` 无条件发 0x4E0D，0x4E0E 无条件发后不管
  （奥迪对它“接受但从不 ACK”，不 `sendFireAndForget` 会被重传看门狗在 +20 s 杀掉整条蓝牙链路）。
  两者其实是同一根因的两面：**给车机发一条它没要的消息，轻则被无视、重则引发重传风暴**。
  本仓库已有 `accessoryDeclaresReceive()`，目前只用于 0x5702 / 0xEA01；把它接到问候语与 0x4E0E 上
  是十几行的改动。注意边界：奥迪**是**声明了 0x4E0E 却不 ACK 的，过滤救不了它，
  `sendFireAndForget` 必须保留；过滤救的是奔驰这类压根没声明的车机。
- **EIR 空间这条线索值得记住（但不是靠补丁解决）。** native 日志里的 `used=%zu` 说明它自己在数 EIR 的
  240 字节预算。本仓库的 btsnoop 分析器已会报「128 位 UUID 列表标记为不完整（空间或槽位不足）」
  并能判「对端是否收到过含 CarPlay 的 SDP 回复」。真遇到截断，正当解法是减少 128 位记录数量，
  而不是补丁；且 `2d8d2466…` 那条有艾瑞泽 8 的正面证据，**不要**为腾空间先删它。
- **明确不借鉴：** ① Xposed 注入系统蓝牙 + native 改 `SDP_AddSequence`/`WriteEIR`（rva 硬编码到一台
  ROM 的 `.so`，任何 OTA 即失效，且改的是系统进程）；② HFP `CGMI/CGMM/CGMR` 伪造（应用层做不到，
  且它自己标注这三个值未从真机抓取）；③ 硬编码 RFCOMM 通道 29；④ 常量 `00008110000105201EDA801E`
  （借用他人设备标识）。
- **边界：** 本节全部来自一款闭源 APK 的静态代码与一台车（MBUX `MB_E-P-4`，CarWith `4.0.20-20260923`）
  的两轮日志。日志只证明“这两轮没启用伪装也能连上”，**不能**据此断言伪装对任何车机无效；
  也不能据此声称任何车机受支持。

## 2026-12-15：欧拉 03 使用通用邀请流程复测

小米 15（HyperOS 4 / Android 17），CarWith 4.0.25、CarLife 小米插件 8.8.5，
欧拉 03 原车无线 CarPlay（GWM / ORA ES11，N220346.2，AirPlay 365.10.2）。
本地 standard/release 测试包 0.1.9.76、0.1.9.77 基于 `28bdaf5`，均关闭 #93 的欧拉提前直连，保留 #120 的提示。

- .76：手机未连接其他 Wi-Fi 时，收到车机邀请后建立连接，发起至发出首帧 10.519 s；正常断开后再连 7.913 s。
- .77：车机热点仍可用，结束应用后重连两次，分别在 7.881 s 和 4.953 s 发出首帧。两次都收到车机邀请。
  另一次断开 Wi-Fi 后重连还用了旧会话清理（#299），不把该结果归因于移除提前直连。
- 车主反馈通用流程多次连接正常，未再出现 #120 的异常身份提示。上述样本未单独验证声音和触控，
  也未复现当年车机改报 `OEM MODEL / 0.0.1` 的情况。此次删除提示本身未另行实车测试。

没有收到邀请时，沿用通用流程：先补发一次公告，仍无邀请再用已解析的 mDNS 端点连接。
相较旧特例，原本命中的车机在无邀请时可能多等一个窗口。下方保留当时的现场记录。

## ORA 03 N220346.2：车机邀请与重新打开 App 后的配对（2026-11-17）

小米 15（`24129PN74C`），HyperOS `OS4.0.4.0.XOCCNXM` / Android 17，CarWith
`4.0.23-20261016`、小米 CarLife `8.8.5`（来自基线报告）。本地测试包为 `0.1.7-rd`，
手填蓝牙地址，Shizuku 未就绪。iAP2 自报 `GWM / ORA ES11`，mDNS 自报
`fv=N220346.2`、`srcvers=365.10.2`。

- 车主确认首次配对后车机正确出画。会话仍在但车机持有主屏时，手机继续接收 CarWith 帧，
  屏幕输出暂停。车机发来 `requestUI` 后约 183 ms 放行 IDR，车主确认恢复出画，USB 日志证实持续发帧。
- 结束并重新打开 App 后，自动模式在公告可见 14 ms 后即走 mDNS 直连，复用配对成功，
  首个 `SETUP` 超时。该轮车机在公告可见约 1 s 后才发送首次连接邀请。
- 通用模式发起对照时，首次公告可见约 1.6 s 后收到车机邀请。TCP 建立，但复用配对的
  `pair-verify` 请求反复超时，随后 iAP2 链路结束。该结果单独记录，原因待确认。
- 调整 ORA 03 的时序，让邀请优先，并在首次有效公告满 3 s 且端点已解析时使用直连兜底。
  回归测试重放了上述邀请时序。
- 同签名覆盖安装后，自动模式正确等到邀请，旧配对验证仍超时。车主用方向盘左右两侧的向下键
  重启多媒体与仪表后，在同一 APK 和原有配对下重试：收到邀请后约 43 ms 完成加密通道，
  约 213 ms 收到 `RECORD` 成功应答。主屏归还后持续发送视频，车主确认出画。
  该轮确认车机重启可恢复连接。强制结束 App 后直接重连的稳定性仍需验证。

同日另一次重连中，车机前一轮收到 CarWith「返回车机」，随后主动关闭视频和控制通道。
重新连接时，mDNS 与 `/info` 都自报 `OEM MODEL / 0.0.1`，但接收端标识与正常会话一致。
会话及事件通道均建立，CarWith 输入为 `1920x720`。主屏归车机，用户点车机的 CarPlay 图标后
手机未收到 `requestUI`，累计跳过 8361 个源帧，视频发送数为 0。车机端断开后再连仍复现。
车机重启后，同一 App 进程再次收到 `ORA ES11 / N220346.2`。主屏最初仍归车机，随后收到
`requestUI`，恢复 `1280x480@30` 推流，用户确认出画。车机为何进入 `OEM MODEL` 状态仍待查证。

恢复出画后做了退出路径对照。车主在手机 mcarplay 点「断开连接」，日志记录整会话
`TEARDOWN` 获得 `200 OK` 并完成清理。再次连接时车机继续自报 `ORA ES11 / N220346.2`，
主屏初始归手机，首帧按 `1280x480@30` 送出，车主确认无需重启车机即可重连。

随后复测车机侧退出。车主先点 CarWith「返回车机」交还主屏与主音频，再在 ORA 原生界面
点「断开连接」。控制、视频和事件通道在归还后约 6.6 s 由车机关闭，约 0.26 s 后蓝牙断开。
手机日志没有记录独立的断开预告，推流终止后恢复蓝牙探测。此处不能把 CarWith「返回车机」
视为用户终止连接。
约 1 分 54 秒后，日志再次观察到车机自报 `ORA ES11 / N220346.2`。车主在车机仍开机时
重新选手机，车机发邀请并完成会话建立。随后收到 `requestUI` 并送出首帧，车主确认出画。
此轮只记录正常身份出现和重连成功的时间，不据此推定固定恢复等待时间。
下一轮重复同一车屏操作，车机关闭屏幕数据口约 12 s 后即恢复正常身份并发出邀请；
`requestUI` 后发送首帧，距旧轮关闭屏幕口约 17 s。该轮同样未重启车机。

车主补充此前两轮未运行目的地导航。在高德导航进行中复现时，车机原生断开后的第一次重连
仍自报 `ORA ES11 / N220346.2` 并完成 `RECORD`，但约 2.1 s 后就关闭视频口，发送 0 帧，
其后才显示 `OEM MODEL / 0.0.1`。本次连接关闭了车机侧音频，故未发送车机音频流。
车主确认结束导航后重新选手机，接收端再次自报正常，收到 `requestUI` 后成功发送首帧。
此对照记录导航状态与断开后出画的相关性，仍需同样退出方式的复测来确认触发条件。
车主随后重启车机并保留高德目的地导航，接收端自报 `ORA ES11 / N220346.2`，点击图标后
成功出画，首帧后一秒多收到 CarWith TTS 初始化。导航开启的状态可与正常出画同时存在。

之后继续监控车机端断开。第一轮在车机断链后系统记录了 mcarplay 进程的 `FORCE STOP`，新进程
重连并出画。第二轮在同一 App 进程中完成，车机关闭视频口约 7.4 s 后发送新邀请、约 10.9 s 后
发送首帧，两轮均自报 `ORA ES11 / N220346.2`。第二轮重连后的 TTS 初始化与持续发帧并存。

播放音乐时，既有会话内手动开启音频成功，车机端断开前累计发送 1513 个音频包。随后重连
时，接收端初始自报正常，开启车机侧声音并在首次 `RECORD` 后约 91 ms 补发第二次
`RECORD`。收到 `requestUI` 并发送 89 个视频帧后，车机约在第二次 `RECORD` 后 6.3 s
重置事件与视频连接，音频包为 0。之后再次自报 `OEM MODEL / 0.0.1`。
本地候选仅对该固件的初始音频流跳过补发 `RECORD`，保留会话中手动开启音频的行为。
该时序差异是待实车对照的假设。

音频对照包首次测试卡在复用配对，车机已经发邀请但 `pair-verify` 超时，未进入音频阶段。
取消后下一轮复用原有配对成功，`/info` 命中 ORA 音频策略。初始音频流已加入且启动阶段
仅收到一次 `RECORD` 成功应答。首帧之后播放音乐，日志确认至少发送 80 个实际音频包、
超过 1200 个视频帧。该结果验证新时序能启动音视频，尚未重复播放音乐时的车机侧断开流程。

随后复测播放音乐时从车机断开并在车机端重新发起。首轮结束前共发送 2995 个音频包；
车机先关控制、事件、视频端口并断开蓝牙，手机停止推流并恢复探测。新会话复用已有配对，
仍报 `ORA ES11 / N220346.2`，启动音频后沿用首次 `RECORD`，收到 `requestUI` 后出画。
随后至少发送 1127 个音频包与 841 个视频帧，车主确认连接成功。

此后手机正常结束另一轮可用会话，两条 `TEARDOWN` 得到 `200 OK`。再次在启动时选择
「开启声音」，车机在 17 s 内没有蓝牙回连，用户取消，未到音频协商。切到「仅视频」后，
接收端自报 `OEM MODEL / 0.0.1`，配对、`SETUP` 和 `RECORD` 均完成，主屏初始归手机。
手机以 `1920x720` 持续发出超过 600 帧，车主仍无法通过车机图标进入画面。故此前
`OEM MODEL` 时看到的暂停发帧并非此类无画面的唯一表现。

车机设备列表截图显示小米 15 的互联按钮为 `Unavailable`，蓝牙按钮为 `Disconnect`，
左侧为圆形 CarPlay 图标；Pixel 设备显示不同的三角形图标。手机侧仅见 HFP/A2DP，
未收到 iAP2 回连。下一轮选择开启声音后车机重新自报 `ORA ES11 / N220346.2` 并发邀请，
音频沿用首次 `RECORD`，用户确认有声连接成功。日志显示视频持续发送，音频累计至少
1068 包，其中包含补静音帧。

### `OEM MODEL / 0.0.1` 转换的时间对照

- 导航复现轮（报告 `edd0618d`）：20:07:01.138 自报 `N220346.2`；20:07:03.422 车机关闭屏幕口，
  20:07:03.526 发现服务消失，20:07:29.731 同一端点重新出现并自报 `0.0.1`，其间无新的
  RTSP `SETUP`。这一轮没有发送车机侧音频。
- 音乐复现轮（报告 `659ae38f`）：20:58:48.144 自报 `N220346.2`；20:58:54.784 事件和屏幕口收到
  reset，20:58:54.887 发现服务消失，20:59:20.154 同一端点重新出现并自报 `0.0.1`，
  其间无新的 RTSP `SETUP`；此前有音频加入后的第二次 `RECORD`。
- 手机有序结束轮（报告 `a726f21b`）：21:24:25.538 整会话 `TEARDOWN` 收到 `200 OK`；
  后续选择开启声音的一轮没有收到蓝牙回连；21:25:07.473 下一轮首次观察到 `0.0.1`，
  早于同轮 `SETUP`。退出至重新入网期间没有连续的 mDNS 观测，转换时刻未知。
- 四份报告内，mDNS 和 `/info` 一致，接收端实例 ID、AirPlay 栈版本 `365.10.2` 保持一致；
  `/info` 厂商、型号、修订号、图标标签和显示尺寸成组变化。证据支持接收端对外使用了
  通用身份，仍需车机进程日志区分服务重启、配置初始化失败等内部原因。
- 原生断开后保持待机的隔离轮：21:40:33.724 关闭视频口，期间 App 没有发送新 `SETUP`；
  21:41:15.275（约 42 s 后）手机重新解析到的仍是 `ORA ES11 / N220346.2`。
  21:42:10.516 再从车机发起时仍为正常身份，随后配对、首次 `RECORD`、音频建立和首帧均成功。
  本轮未观察到 `OEM MODEL`。该车机端断开动作在这轮可以独立完成，未复现身份变化。

## 2026-11-21：熄火后回车，蓝牙监听误停与 Wi-Fi iAP2 身份识别超时

Xiaomi 15（24129PN74C），接收端自报 HeadUnit-1，固件 1.0.0，AirPlay 450.14.1，屏幕 800×480。
车主确认首次上车时 CarPlay 正常；熄火离开后，再上车时手机激活了 CarWith，车机没有显示 CarPlay，后续出现黑屏并退回。

| 手机时间 | 首次上车 | 回车 |
| --- | --- | --- |
| 蓝牙与热点 | 16:23 车机回连交付热点配置。手机主动拨号已失败。 | 16:50:45 车机回连建立，376 ms 后手机主动拨号也成功。入站链路交付热点配置，另一条蓝牙链路继续发 SYN，与 Wi-Fi 上的身份识别重叠。 |
| Wi-Fi iAP2 | 16:23:09.833 发送 StartIdentification，约 33 ms 后收到车机身份，随后完成隧道认证。 | 16:50:57.131 发送 StartIdentification，外层 RTSP 回 200。约每 4 秒重传，四次后内层序号 101 仍未确认，16:51:17 链路终止。 |
| 视频 | 16:36:52 热点断开时已发送 15,886 帧。 | 手机继续发送至 16:51:47 手动停止，共 984 帧。 |

**蓝牙监听。** 首轮热点消失后，应用关闭 AirPlay socket 和本地 CarLife 七路连接，保留蓝牙监听。
16:50:08 上车广播重新开启探测，但沿用了已结束的推流记录。16:50:19 出站拨号失败后的 ACL 断开被当作下车，服务随即停止监听。
现由连接时间线在上车或实际 RFCOMM 协商开始时进入新的蓝牙阶段；同一轮的重复广播保留原进度，已有的限时探测策略处理拨号引起的 ACL 断开。

**隧道状态。** 两轮均重新建立 AirPlay 控制与事件连接；车机两次报告相同的显示上下文、状态位（4）和主屏初始归属。手机代码在关闭客户端时释放虚拟 iAP2 链路，新客户端分配独立的链路引擎、解析器和重传队列。
回车时 16:50:19 的完整清理也早于 16:50:57 的新隧道。两轮第一处明确的隧道分歧在身份识别应答，位于隧道 MFi 认证之前。
该次行车的构建只在拨号前检查入站会话。现从监听线程接受 iAP2 回连起暂停出站握手；阻塞拨号返回后若已有回连或 CarPlay 会话，仅关闭刚拨通的出站 socket。
复测时可用日志「已关闭本次出站连接，跳过 iAP2 握手」定位这条路径，再核对车机是否应答 Wi-Fi 身份识别请求并显示 CarPlay。

**Apple 发送端静态对照。** 本地 arm64e `AirPlaySender` 样本的 `carEndpoint_deactivateInternal` 路径在
`0x251af17b4` 和 `0x251af17d0` 清空端点和连接两个字段，再使端点失效、关闭配件传输连接并拆除发送会话。
建立路径在 `0x251ae7f4c` 创建所需的配件连接，在 `0x251ae8630` 取得端点，随后激活。入站 iAP 数据交给 CoreAccessories 处理。

**验证边界。** 本次手机日志没有车机侧收包、显示或崩溃记录，无法判断并行蓝牙握手与内层确认缺失的因果关系。
样本未包含 CoreAccessories 的链路实现。HyperOS、CarWith 和小米 CarLife 的具体版本及两轮的音频、触控表现未经独立核对。
蓝牙监听及双向握手修复仍需在同一接收端重复熄火、离开、回车，并以车机实际进入 CarPlay 为验收结果。

## 2026-11-22：HeadUnit-1 首次上车在蓝牙握手前断链，手机重新配对后恢复

Xiaomi 15（24129PN74C），HyperOS OS4.0.4.0.XOCCNXM，CarWith 4.0.23-20261016，小米 CarLife 8.8.5，
mcarplay 0.1.7-rd-debug。接收端自报 HeadUnit-1、固件 1.0.0、AirPlay 450.14.1。
车主报告首次上车蓝牙连接困难，确认在手机上删除并重新配对，随后同日回车可以重连。

- 15:50:07，系统已配对，目标接收端主动建立 ACL；手机完成 SDP 查询并看到车机的无线 iAP2 服务。
  手机首轮出站 RFCOMM 拨号约 9.75 秒后读失败。15:50:23 车机回连成功，手机收到探测标记，发出三次 SYN，未收到车机 SYN。
  约 1.1 秒后 socket 读到 EOF。Android 同一条 ACL 的结束原因为远端终止（0x13），应用保留监听。
  应用上层将这次提前关闭也记为「iAP2 链路协商超时」。这次尝试尚未进入 MFi 认证或 Wi-Fi 阶段。
- 15:52:03 手机端删除旧配对，15:52:07 系统报告重新配对完成。车机再次回连，15:52:08 手机收到车机 SYN 并完成认证，
  15:52:14 发送首帧。这一轮有 13,567 帧发送记录，16:04:10 视频会话结束。
- 16:13:49 使用「重置并重连」。车机维持已配对状态，手机这次主动拨号成功，16:13:58 完成 iAP2 建链，
  16:14:03 发出首帧。16:14:29 第一条视频流结束，第二条于 16:14:31 发出首帧，持续到 16:25:42。

重新配对是这次首连的实际恢复操作。手机记录未给出旧配对失败的密钥错误或车机内部原因。
该时段没有「跳过 iAP2 握手」记录；车主确认的重连结果不能单独验证双向拨号仲裁分支。音频与触控未单独确认。

**相同目标的三次入站握手。** 以手机接受 RFCOMM 回连为零点。三次手机发出的前段字节流相同：
探测标记与 SYN（序号 99），约 0.5 秒后重发 SYN，约 1 秒后再次发送标记与 SYN。三次都收到了车机的六字节探测标记。

| 上车记录 | 配对状态 | 接受回连后首次分歧 |
| --- | --- | --- |
| 11 月 21 日 16:23，首次上车 | 本轮开始时已配对，建链前无配对变更记录 | +1.038 秒收到车机 SYN，+1.063 秒建链 |
| 11 月 22 日 15:50，首次上车 | 沿用已有配对 | 未收到车机 SYN；+1.082 秒系统记录远端断开 ACL |
| 11 月 22 日 15:52，同次上车 | 刚在手机上重新配对 | +1.080 秒收到车机 SYN，随后手机回 SYN+ACK，+1.131 秒建链 |

11 月 22 日 15:51，用户取消后重新启动；日志确认旧会话清理完成，蓝牙监听也重新注册，但直到重新配对才恢复。
前一天的首连证明该接收端可以沿用配对完成相同握手。当天的记录没有验证可重复恢复这次首连故障的免删配对操作。

**iOS 无线重连对照。** [Apple 的车机接入流程](https://developer.apple.com/videos/play/wwdc2017/717/?time=1601)要求车机
等蓝牙和热点就绪，选择已有 CarPlay 记录，在没有活动会话时发起蓝牙 iAP2。对于已建立会话的意外断开，车机先尝试
通过 CarPlay Control 快速重连同一设备，失败再走蓝牙。11 月 2 日奇瑞实车的两次 iPhone 自动重连沿用了已有配对。

本地 arm64e `accessoryd`（Mach-O UUID `B3F36577-C4A2-3960-85AB-9D801B3F2C73`）的设备侧
iAP2 状态表 `_iAP2LinkDeviceStates` 位于 `0x100219600`。attach 进入 Detect，收到探测标记后回标记并进入
Idle，收到 SYN 后转 Pending 并回 SYN+ACK。Detect、Idle、Pending 的 detach 事件均进入 Detached 并通知链路不可用。
端点销毁在 `0x1000310f0` 调用 `_iAP2LinkRunLoopDetached`，新端点在 `0x1001294e0` 创建自己的链路，
随后初始化消息解析器。状态表在仍连通的传输上也有单独的 iAP2 RST 分支。两条路径处理的都是当前链路状态。

应用对已有配对的入站和出站 RFCOMM 都使用响应方模式。收到探测标记就回标记，收到车机 SYN 后回 SYN+ACK，
收到匹配的 ACK 后开始识别。应用观察到新配对时，首次成功交付蓝牙会话前沿用发起方模式。
HeadUnit-1 在约 1.08 秒拆链的原因仍待确认，响应方模式尚未在该接收端复测。

**iOS 主动拨号的静态证据。** 同版 `bluetoothd` 在 `0x1007a3ba4` 有出站 Wireless iAP 分支。它查询远端 SDP，
尝试新 UUID `02030302-1d19-415f-86f2-22a2106a0a78`，并可回退至 mcarplay 使用的
`00000000-deca-fade-deca-deafdecacaff`。选出远端 RFCOMM 通道号后，在 `0x1007a3da4` 调用 RFCOMM 连接例程。
另有一条出站分支在 `0x10087dbf0`，使用对应的 `…0a77` 与 `…cafe` UUID。

`accessoryd` 的 iAP2 端点统一经 `_iAP2LinkRunLoopCreateDevice` 创建，传入固定的设备侧角色。
生成 SYN 的通用函数 `_iAP2PacketCreateSYNPacket` 在 `0x100103160` 按有无确认序号指针区分
`SYN+ACK (0xC0)` 和纯 `SYN (0x80)`。三处直接调用（`0x10002fa44`、`0x10002fe28`、`0x10002ff18`）
均传入确认序号地址。

**RFCOMM 到 iAP2。** 在 [公开的 24A446 固件](https://github.com/iamr0s/carvex-ios-firmware/tree/b7867867c140a4c7eec4cea827cbbfefa8641568/extracted/24A446) 中，
`bluetoothd` 在 `0x1007a3da4` 拨车机 `…caff`，在 `0x1007a41d4` 接受车机连入 `…cafe`，两处都注册
`0x1007a3f08` 作为建连回调。回调转到 `0x1007a4240`，成功时异步执行 `0x1007a4520`，调用 CoreAccessories 的
`acc_transportClient_createConnection` 和 `acc_transportClient_createEndpoint`（类型 2、协议 0、立即发布）。
同一端点的数据经 `0x1007a526c` 的 `acc_transportClient_processIncomingData`，通过
`com.apple.accessories.transport-server` XPC 服务进入 `accessoryd` 的 `ACCTransportServerRemote`。
服务根据端点 UUID 和客户端所属连接校验后，调用 `_acc_manager2_processIncomingDataForConnectionEndpoint`，
再交由 `_acc_endpoint2_processIncomingData`。协议 0 先识别来包，检测到 iAP2 后经 `0x10018e644` 初始化协议层。
路由表的 iAP2 分支在 `0x10017a1c8` 调用 `_iap2_endpoint_create`，随后调用固定设备侧的
`_iAP2LinkRunLoopCreateDevice`。回包经端点创建时注册的回调 `0x1007a48d0` 送回 RFCOMM。
两种 RFCOMM 建连方向都使用设备侧状态机，由手机收到车机 SYN 后回 `SYN+ACK`。

**出站触发。** `bluetoothd` 的 ServiceManager 使用设备和所请求的服务位掩码排队。相同设备的重叠请求去重。
WiAP 的服务位是 `0x80`，profile 已启动且可继续本轮连接时，`0x10062c254` 从虚表调用 `0x1007a3ba4`；
远端 SDP 还须给出可用的 RFCOMM 通道。已确认的上层入口是 `carkitd` 的带外配对流程。其
`_intendedServiceMask` 在 `intent == 2` 时返回 `0x80`，`_mainQueue_connectDevice:session:completion:`
在 `0x100052d00` 调用 `BTDeviceConnectServices`。这条路径属于带外配对。
已保存配对的普通上车场景中，现有二进制证据仍未确定哪个上层事件会给该车安排 WiAP 出站请求。
已启用 CarPlay 且保存 Wi-Fi 凭据的快速重连检查属于另一条路径。

## 2026-11-23：HeadUnit-1 回车时蓝牙在热点接通前断开

Xiaomi 15（24129PN74C），HyperOS OS4.0.4.0.XOCCNXM，CarWith 4.0.23-20261016，小米 CarLife 8.8.5，
mcarplay 0.1.7-rd-debug。接收端为 HeadUnit-1，固件 1.0.0，AirPlay 450.14.1。
车主报告熄火离开一段时间后再次上车无法连接，到目的地重新熄火再连接，经一次重试恢复。

| 手机时间 | 连接结果 |
| --- | --- |
| 14:22–14:34 | 首次车机回连已交付热点凭据，271 ms 后 RFCOMM 断开。应用停止监听。下一轮于 14:22:50 发出首帧，14:34:04 热点掉线时累计发送 12,679 帧。 |
| 14:45:42–14:45:44 | 车机回连。手机使用响应方模式完成 iAP2 建链、身份识别和 MFi 消息交换，并收到 `0x5703`。375 ms 后 RFCOMM 读到 EOF，随后 ACL 断开。应用取消入网并按下车事件停止监听。 |
| 14:45:59–14:59:14 | 自动启动后的车机回连建立了 RFCOMM，双方交换探测标记。手机在用户首次重置前未收到车机 SYN。此后四轮手动重置共记录 32 次出站 `BluetoothSocket.connect()` 读失败，无车机回连记录。 |
| 14:59:52–15:00:14 | 重新熄火后的首轮回连再次交付热点凭据，636 ms 后 RFCOMM 断开，应用取消入网并停止监听。下一轮由手机拨通 RFCOMM，收到车机 SYN 后完成协商。约 586 ms 加入热点，15:00:14 发出首帧。15:01:19 热点掉线前累计发送 1,284 帧。 |

14:45 和 14:59 两次失败均发生在已取得凭据、尚未加入热点的交接窗口。蓝牙 socket 关闭会释放交接所有权并取消入网，
随后 ACL 断开的处理只在蓝牙握手阶段保留重试，因而在 Wi-Fi 阶段将剩余监听一并停止。14:45 的出站仲裁按预期只关闭
后来拨通的出站 socket，入站链路仍交付了热点凭据。15:00 成功轮的蓝牙断开发生在首帧之后，推流持续到热点掉线。

手机端已验证沿用配对时，响应方模式在入站和出站 RFCOMM 上均可完成蓝牙握手。此次最先中断的环节是蓝牙到热点的交接。
手机系统蓝牙历史将 14:22:24、14:45:43 和 14:59:54 的三次 ACL 断开均记为远端终止（`0x13`）。
14:45:58 建立的 ACL 上出现只交换探测标记的 RFCOMM 会话，该 ACL 到 14:59:14 才以连接超时（`0x08`）结束。
成功轮的 ACL 在 15:00:19、首帧发送后也以远端终止结束。车机提前断开和后续回连未收到 SYN 的内部原因仍未确认。
音频与触控未单独确认。

### iOS 24A446 的无线回连与交接

Apple 的[无线回连流程](https://developer.apple.com/videos/play/wwdc2017/717/?time=1601)区分两种场景。点火后，车机等蓝牙和热点就绪，
选中已保存的 CarPlay 设备，并在无活动会话时建立蓝牙 iAP2。已建立的 CarPlay 会话意外断开时，车机先用 CarPlay Control
尝试快速重连同一设备，失败后回到蓝牙。传统交接在手机入网后由车机通过 Bonjour 发起 Control 邀请。支持
[2023 年简化流程](https://developer.apple.com/videos/play/wwdc2023/10150/)的车机可通过现有 iAP2 交换 IP 地址与端口。

静态证据来自同一份 [24A446 提取物](https://github.com/iamr0s/carvex-ios-firmware/tree/b7867867c140a4c7eec4cea827cbbfefa8641568/extracted/24A446)。
以下地址是各 Mach-O 的静态虚拟地址。

| 路径 | iOS 的处理 |
| --- | --- |
| 已配对车机的蓝牙连接 | `carkitd` 的 `handleDidConnectBluetoothAddress:reply:`（`0x100064dcc`）按蓝牙地址找车机，检查已配对记录、CarPlay Wi-Fi UUID 和已有凭据，通过后在 `0x100065120` 调用 `postInCarNotificationForVehicle:`。后者调用 `WiFiManagerClientSetInCarState`（`0x100084e48`），按 `requiresBonjour` 决定是否开放 CarPlay Control 广播（`0x1000717fc`）。这条路径可使用已有凭据开始 Wi-Fi 流程。 |
| 通过蓝牙取得传统热点信息 | `accessoryd` 在 `0x100170c10` 调用发送函数发出 `0x5702`。`0x5703` 的凭据经 `0x100098a38` 交给 `WiFiSharing`（`0x2431186ac`），再经 CarKit 和 XPC 交给 `carkitd` 按车辆保存。保存路径在 `0x1000721fc` 请求保存 CarPlay 网络，有符合条件的车辆连接时在 `0x1000722c4` 通知已上车。 |
| 蓝牙断开 | `carkitd` 的 `handleDidDisconnectBluetoothAddress:reply:`（`0x1000653a4`）取消重新启用 Wi-Fi 的提示并清理蓝牙服务计数。`serviceConnector:didDisconnectVehicle:`（`0x100070b94`）通知当前配对提示流程。这两条回调均未取消 Wi-Fi 入网、退出网络或拆 CarPlay 会话。 |
| CarPlay 会话结束 | `carkitd` 的 `sessionDidDisconnect:`（`0x100079720`）在 `shouldDisconnectOnSessionDisconnect` 成立时才调用退出网络（`0x100079af4`），且网络必须匹配该车的 CarPlay Wi-Fi UUID。 |
| 已有无线端点失联 | `AirPlaySender` 的 `carManager_attemptQuickReconnect` 在无线 Bonjour 端点失活且被判定为信号干扰时调度等待；回调（`0x251a9a08c`）检查端点仍失活、距上次车机命令的时间、发现标识和信号，再向已有发现记录提交连接。这条恢复路径要求已有网络端点。 |

`MobileWiFi` 在 `0x291a16790` 将上车状态和车辆 UUID 提交给 Wi-Fi 守护进程。传统 Control 路径由 `APTransport` 在
`0x24fe01f70` 注册 `_carplay-ctrl._tcp`，在 `0x24fe387fc` 处理车机传入的 `connect`。已有无线端点恢复时，
`AirPlaySender` 则调用 `APTransport` 的本地连接调度（`0x24fdd3544`）。

11 月 2 日奇瑞车机的 iPhone 日志记录了传统路径：iAP2 交付凭据、iPhone 入网、车机发 Control 邀请、AirPlay 建立，
随后车机在收到 `disableBluetooth` 后关闭蓝牙。11 月 23 日 HeadUnit-1 的成功轮同样在入网后收到 Control 邀请。
HeadUnit-1 失败轮没有等到这一阶段：收到完整的 `0x5703` 后，车机提前关闭蓝牙。应用同时终止了当前入网和下一轮监听。

适合修正的状态转换是：完整凭据已交付且具备该接收端所需的发现路径时，蓝牙断开只结束该蓝牙链路，Wi-Fi 交接继续使用
已有时限。等到热点和本轮 Control 邀请，或取得完整的直连端点，再建立 AirPlay。本轮网络交接失败后回到同目标的蓝牙等待，
仍缺少必需凭据或端点的链路按失败处理。车机保持 RFCOMM 但不送 SYN，以及出站拨号失败，是后续需独立验证的路径。

静态分析覆盖了手机侧已配对回连、凭据交付、断链回调和 AirPlay 恢复入口。MobileWiFi 内部的选网与取消条件、
HeadUnit-1 提前结束 ACL 的原因，以及 iPhone 对这台车相同故障的实测表现，仍缺少证据。

## 2026-11-26：HeadUnit-1 采用单通道 RFCOMM 仲裁后的首连

Xiaomi 15（24129PN74C），HyperOS OS4.0.4.0.XOCCNXM，CarWith 4.0.23-20261016。同一设备配置此前记录的小米 CarLife 为
8.8.5。接收端自报 HeadUnit-1，固件 1.0.0。保留现有配对，熄火后重新上车，由蓝牙事件自动发起会话。
耗时从首次「上车自动启动」到应用发出首帧视频，包含中途重试。

| 方案 | 上车到首帧 | 蓝牙过程 |
| --- | --- | --- |
| #106 的拨号期间拒绝入站 | 17.41 秒、64.71 秒 | 两轮的首次出站均失败。一轮随后由入站接手，另一轮经重拨成功。 |
| 单通道仲裁与事件唤醒 | 9.27 秒、9.67 秒 | 上车后分别在 28 毫秒、27 毫秒发起出站拨号，两轮首拨成功。 |

旧方案的 HCI 样本记录到出站发起认证、ACL 加密完成、入站 RFCOMM 建立、出站 `connect()` 返回的顺序。
另一份双通道实验抓包中，入站先完成身份交换和出站先完成身份交换各有一轮。两轮在 App 发送另一条的 RFCOMM DISC 后，
都未收到 `0x1d02` 的 iAP2 ACK，两轮各等待约 20 秒。第三轮在同一 ACL 的单条入站通道上正常收到证书并开始推流。

新版实车覆盖首帧视频发送。测试 APK 与最后一次本地构建字节不同，日志确认了单通道仲裁。
Android `connect()` 在 socket 关闭后仍未返回的超时路径由并发单测验证。音频、触控及该超时路径未单独做实车验证。

## 2026 款江铃易至 EV3 Bicv MICA3A01：初始主屏归属为车机（2026-11-24，手机报告，未实车复测）

- 来源：用户提供 `mcarplay-log-20261124-191911-8e828cb7-diagnostics.txt`（不入库）。手机 Xiaomi 25113PN0EC，
  Android 17；CarWith `4.0.23-20261016 (104000023)`；小米 CarLife `8.8.5 (274)`；应用 `0.1.7 (1070000)`。
- 接收端：`Bicv / GSE,EV3,SUV`，`firmwareRevision=MICA3A01`，`OSInfo=Android 13`，AirPlay `srcvers=475.8.3`。
  用户确认为 2026 款江铃易至 EV3。
- `/info modes` 固定为：主屏 `resourceID=1, transferType=1, transferPriority=500, takeConstraint=500,
  borrowConstraint=100`，`initialPermanentEntity=permanentEntity=2`；主音频初始永久归属为手机。
  因此 `ModeArbiter.applyInitial()` 记录“主屏=车机(约束 500)”符合该报文。
- 多轮链路全通：0x4301 下发 AP、应用专属网络入网、pair-setup/verify、`/info`、SETUP、主屏流 SETUP
  （`dataPort=6030`）、RECORD、CarWith 七路握手、`VIDEO_INIT_DONE` 与首帧。但 CarWith 帧到达后立即被
  `ScreenOutputGate` 拦下，`sourceVideoFrames` 增长而 `videoFramesSent` 为 0。
- 历史上一次成功会话推流到 247s 后收到 `changeModes(BORROW)` 才暂停；其后重连不再出画。最新几轮未见
  车机主动 `requestUI`。`modesChanged` 均为 42B `NO_APP_STATES`，不能确认切换。
- **对应修改（未实车验证）：** 仅对上述身份登记 `bicv.gse-ev3.475.8.3.auto-request-ui`。事件通道建立后、
  初始 `modesChanged` 前，若主屏仍归车机，先发控制器侧 `requestUI`，再复用现有用户点 CarPlay 图标的
  `ModeArbiter.onUserRequestedUi(takeAudio=false)` + `modesChanged` 路径声明主屏归手机。不发送
  `changeModes`（Accessory→Controller 方向），也不改动 VW/ORA 等已验证行为。
- **验证边界：** 本报告只证明链路协商成功和初始报文形状，不证明自动 `requestUI` 在车上生效。下一轮需要
  看 `requestUI（手机→车机）ok=true`、`modesChanged` 是否回显归属、`sourceVideoFrames/videoFramesSent`
  是否同步增长、触摸是否到达，以及音频 `6011` 是否仍 `ECONNREFUSED`。SETUP 隧道应答 `streams=null`
  与音频 controlPort 拒绝暂不改代码。

## 2026-12-05 issue #223：CarLetter / MRKOO 在 RECORD 后复位

- **来源与版本：** `wangxso/mcarplay#223` 附带的脱敏报告
  `mcarplay-log-20261204-102715-11c7df01-diagnostics.txt`（报告不入库）。手机 Xiaomi 18 Pro Max /
  HyperOS 4.0.31.0 / Android 17；CarWith `4.0.23-20261016 (104000023)`、CarLife `8.8.5 (274)`；
  应用 `0.1.7 (1070000)` standard/release。接收端为后装 MRKOO，`/info` 自报
  `manufacturer=CarLetter`、`model=CarPlay`、`sourceVersion=475.8.2`，主屏 `1200×1672@60`。
- **链路边界：** 蓝牙 iAP2、`0x5703` 热点凭据、Wi-Fi、mDNS、ctrl 邀请、pair-setup/verify、
  auth-setup、初始 SETUP、`/info`、EVENT、RECORD、`modesChanged`、`hidSetInputMode`、timesync
  和主屏 SETUP 均成功。视频数据端口 TCP 已连通，但 `videoFrames=0` 时接收端复位，随后 CarWith
  才尝试连接已经消失的端口，因此表面的 `CARWITH_FAILED` 是下游结果。
- **关键时序：** Generic 轮在 10:10:07.611 发 `IAPLINK: MIB3 detect`，10:10:07.626 屏幕数据口连通；
  入站记录到 CSeq=9 `POST /command`（detect）和 CSeq=11 type-130 SETUP 都因控制通道关闭而失败。
  另一轮 10:26:00.429 仍发 detect，10:26:00.440 兼容策略已跳过 type-130，但 10:26:00.736
  控制通道仍因 detect 关闭。至少在这个画像上，跳过 type-130 不足以避免复位。
- **分类：** 主要修复是 **G0**：旧实现只按“加密且没有 type-130 隧道”判断，导致所有 EVENT_LINK
  接收端都先收到 classic MIB3 detect，而不是只有 Audi MIB3/已核验预设收到。改为被动等待车机
  marker，第一枚 marker 即回应；主动 detect 后仍以两枚 marker 过滤探测重复。Honda HFT 的回退保留。
  另登记 **G3** `carletter.475.8.2.no-iap-tunnel`：type-130 与 detect 在同一失败轮同时出现，尚无
  只保留 type-130 的同设备 A/B，且协议里没有可安全判断“支持 type-130”的能力位；因此只在
  `manufacturer=CarLetter` + `srcvers=475.8.2` 时跳过，近似栈版本、改名或未知厂商均不继承。
- **回归：** 策略测试覆盖目标画像、版本近似、其它厂商、手动「通用」和未知身份；虚拟链路测试覆盖
  被动首 marker 与主动 detect 两条路径；真实 TCP 回环测试确认未知/CarLetter 在屏幕 SETUP 后没有
  `POST /command`，classic MIB3 仍有该探测，CarLetter 不发送 type-130 SETUP。
- **验证边界：** 本轮只有手机侧报告，没有接收端串口/tombstone，也不能隔离 type-130 是否单独触发；
  所有 11 轮都没有从事件通道收到车机命令或 marker，385 个 `videoFrames` 快照均为 0，所以“不主动
  detect、只等 marker”只清除了一个未请求的写入，尚未证明 CarLetter 会自行发起链路。自动探测
  「Detect this head unit」沿用同一被动语义，不会为了探测重新发 detect；它是否能在 trial=0 越过
  `CARWITH_FAILED` 仍取决于接收端是否保持视频端口并产生 CarWith 首帧，不能用本轮策略测试推断。
  下一轮应先确认 `IAPLINK: 屏幕 SETUP 完成——等待车机 marker`、没有 `MIB3 detect 已发` 和
  `TUNNEL: ...type-130`，再观察是否出现 `EVENT: 本轮车机命令统计`、视频首帧与触控。若仍需隔离
  type-130，应另建“保留 detect、只跳过 type-130”的单变量构建。即使被动轮通过，也只能更新该固件
  画像的实测记录，不能泛化为所有 CarLetter/AirPlay 475.8.2 设备或车型兼容。
- **2026-12-05 实车复测（成功）：** 车主使用附件
  `mcarplay-issue223-1543164-standard-debug-v1.zip` 内的 standard/debug APK，报告
  `mcarplay-log-20261205-162745-16e7bbfc-diagnostics.txt`，`app.apk.sha256` 与本构建一致
  （`8626e2a2…57705`），车型适配保持 `Automatic`。
  - `0ee88362` 连续 734 s，发送 10,405 帧；`48dadc4a` 运行 105 s，发送 1,262 帧。两轮均以
    `USER_STOP` 结束，MRKOO 未再重启，`1200×1672@30` 画面与 `0..1200 × 0..1672` 触控正常，
    日夜模式切换正常；分别收到 `hidSendReport=938/38` 与 `setNightMode=2`。
  - 两轮均命中 `family=CARLETTER`，打印 `屏幕 SETUP 完成——等待车机 marker，不主动发控制通道
    detect`，没有 `MIB3 detect 已发`，并打印 `接收端兼容策略跳过 type-130`。接收端全程没有发
    iAP marker，但视频与触控仍正常工作，确认该事件链路不是这条视频路径的前置条件。
  - **声音不在本修复范围内且仍无声：** MRKOO `/info` 的音频输出位图为 0，mcarplay 正确跳过
    AirPlay 音频发送（`audioPacketsSent=0`）。CarWith 仍向 CarLife MEDIA 通道产生原生 PCM
    （`nativeAudioChunks=12,811/2,037`），但 `audioEnabledForSession=false` 只阻止 mcarplay
    建立 AirPlay 音频发送器，并不会阻止 CarWith 自己接管/采集媒体音频；让声音保留在手机或
    Tesla 原车蓝牙需要另开音频路由实验，不能把丢弃这些 PCM 当作已修复。
  - **验证边界：** 本次确认的是该 Xiaomi 18 Pro Max、HyperOS/Android、CarWith 4.0.23 与
    MRKOO `mrkoo_v1.0.0.0518 / CarLetter 475.8.2` 画像的视频、触控、日夜模式和无重启行为；
    不扩展到其它 CarLetter 固件、车型、音频或替代视频源。
## 2026-12-08 BMW iDrive 8 SDP 回连

[PR #241](https://github.com/wangxso/mcarplay/pull/241) 记录的 2023 款宝马 4 系搭载 iDrive 8.0，车机协议自报
`MGU-44`。该字符串是这台车的观察值，尚无证据表明它是标准型号名。前 20 个去重 UUID 的缓存上限来自
iDrive 8 MGU21 固件分析。宝马 4 系实车验证了槽位调整可恢复车机重启后的回连；其他 iDrive 8 版本与车型仍待验证。

回归模型按公告顺序填满 20 个 UUID 槽位，模拟后台服务重注册后 iAP2 与 CarPlay UUID 进入缓存窗口。
当前手动预设及单次确认流程尚未实车复测。

## 2024 款丰田锋兰达：长名 CarPlay 热点需 WPA3-SAE（2026-12-21，实验包实车）

- **来源与版本：** 本地未入库的 v15.1 实验包诊断报告（`mcarplay-log-20261221-152845-…-diagnostics-raw.txt`，
  `schema=1`）。手机 `Xiaomi 25113PN0EC`，Android 17（SDK 37）；CarWith `4.0.23-20261016 (104000023)`；
  小米 CarLife `8.8.5 (274)`；应用 `0.1.8-debug (1080000)` standard/debug。接收端为 2024 款丰田锋兰达，
  AirPlay `/info` 自报 `name=CarPlay / model=CAR MULTIMEDIA / srcvers=450.14`，主屏 `1920x720@30`。
- **现象与根因：** 车机 `0x5703` 下发的热点名为长名 `Smartphone_connect_<后缀>`，`security=2`。
  该 AP 实际是 WPA2/WPA3 过渡 + `MFPC`；同类 iPhone sysdiagnose 以 `WPA3 Personal` 加入同一长名。
  之前各版按 `security=2` 执行 `cmd wifi connect-network … wpa2`，长期在关联层失败（常见
  `statusCode=31`）；短名 `Smartphone_<后缀>` 是纯 WPA2，恰好能连，因此历史上只有短名窗口成功。
- **v15.1 实测：** 长名首次静默入网改用 `cmd wifi connect-network '<长名>' wpa3 '<psk>' -r none`
  后，`15:24:49.720` 发起、`15:24:51.265` 报 `wpa3 入网成功`，`cmd wifi list-networks` 为
  `wpa3-sae`、绑定 `netId 519`；`15:26:59.916` 再成功一次并绑定 `netId 520`。AirPlay SETUP、RECORD
  与视频数据端口均连通，说明长名入网卡点已经解除。
- **同轮暴露的独立问题：** v15.1 在拨号前额外 `am force-stop com.miui.carlink`，导致 CarWith
  进程虽被公开入口拉起，但七路本地端口（首先 `7240`）在 13 s 内始终未打开，`sourceVideoFrames=0`、
  `videoFramesSent=0`，车机黑屏。官方预设不应强停 CarWith。
- **对应修改（G3，手动预设隔离）：** 新增 `VehiclePreset.FENGLANDA_2024` 与
  `Policy.forceWpa3ForLongName`；仅该手动预设对 `Smartphone_connect_*` + `security=2/3` 使用 WPA3-SAE，
  覆盖静默 `connect-network`、携带默认网络请求和 `WifiNetworkSpecifier`/`WifiNetworkSuggestion`，
  短名、开放热点和其它车型保持原行为；保持上游“手机流量优先”策略，不把车机热点强制保存为系统
  默认网络（避免车机热点无外网时手机与 CarWith 断网），且不加入任何 CarWith 强停逻辑。
- **验证边界：** 官方 `0.1.9-debug` 底包加本预设后已于 2026-12-22 实车复测：通过持久 MAC 网络建议以
  WPA3 加入长名热点（约 4 s），AirPlay SETUP/RECORD 与 CarWith 七路端口正常，连续出画 382 帧、约
  25 s；同轮 `default-route transport=CELLULAR validated=true preference=PHONE matches=true`，手机
  默认互联网保持在蜂窝网络。车机侧在 25 s 后关闭了该轮 AirPlay 连接，随后自动重绑定成功但被用户手动
  停止。声音未验证（自动起播未成功，`audioPacketsSent=0`），触控未单独验证。手机侧实验包日志里的
  黑屏不作为 CarWith 入口修复的验证。
- **2026-12-22 补充：** v16 实验包在长名热点上以系统级 `connect-network` 入网时，即使选择
  “手机流量优先”，日志仍出现 `default-route transport=WIFI preference=PHONE matches=false`，车机
  热点成为系统默认网络后无外网，导致有画面但手机/CarWith 无网络。官版预设因此不覆盖流量策略，
  让默认/AUTO 走不保存系统网络的应用专属/建议路径，并由 `setWpa3Passphrase` 携带 WPA3-SAE；
  该路径尚未实车复测。

## 2026-12-15 issue #301：小米 15 熄屏约 21 分钟后被 `MiResMonitor:wakelock` 结束（用户报告，代码修正未上车复测）

- **来源与版本：** `wangxso/mcarplay#301` 附带的脱敏报告 `f4f83e69`（不入库）。手机小米 15，HyperOS /
  Android 17，CarWith `4.0.25`，小米 CarLife `8.8.5`；接收端为用户确认的欧拉 03 原厂车机（无线 CarPlay，
  固件未提供）；应用为本地 standard release `0.1.9.78`（基于 dev `28bdaf5`，含 #299/#300 改动，
  CarWith HUD 关闭）。用户当天只遇到一次，未稳定复现。
- **时序（本地 UTC−3，退出记录为 UTC）：** 18:24:53 正常出画；18:26:11 手机熄屏，日志 `batteryExempt=1`；
  18:47:09.467 仍在发送视频帧（`VIDEO: CarWith 帧 #39781`），约 0.3 秒后系统记录进程退出
  `reason=13(OTHER_SYSTEM_REASON) status=0 importance=125 pssKb=64046 rssKb=199420
  description=UserDefined:MiResMonitor:wakelock`；18:47:29 新进程启动并在 18:47:29.146 完成异常退出恢复
  TEARDOWN，18:47:37 手动重连恢复出画。用户确认画面恢复，但未记录音频与触控状态。
- **判断：** 旧实现从 `CarPlayService` 启动到销毁持续持有无超时的 `CarPlaySender:session`
  `PARTIAL_WAKE_LOCK`。息屏后该锁持续不释放，与同一形态的另一应用在 HyperOS 上被 MiResMonitor 按
  `UserDefined:MiResMonitor:wakelock` 清理的记录一致（资源监控针对后台长时持锁，FGS 优先级、电池优化豁免
  与最近任务锁定均不能阻止）。此前 2026-10-31 艾瑞泽 8 的熄屏冻结证据是“未豁免电池优化 + 约 9 秒冻结”；
  本次为“已豁免 + 约 21 分钟被清理”，属于不同的 HyperOS 路径。
- **代码修正（未上车验证）：**
  1. `CarPlayService` 的 CPU 唤醒锁改为 `SessionWakeLock` 限时租约：仅服务活跃且系统非交互（真实熄屏）时持有，
     超时 10 分钟、每 5 分钟释放并重新建立新锁；亮屏、恢复交互或服务销毁时释放，并输出
     `POWER: CPU 唤醒锁…` 诊断行。**该租约方案在 2026-12-19 实车复测中仍被清理，已移除；见下条。**
  2. 推流开始时真正调用 `ScreenDimmer.setSessionActive(true)`（此前 `常亮+暗幕` 只被关闭、从未被开启），
     并在 1px 探针窗口上按会话持 `FLAG_KEEP_SCREEN_ON`，即使 Shizuku 不可用也能阻止系统自动息屏；系统交互态下
     屏幕本身保持 CPU 唤醒，不再依赖应用长时唤醒锁。
  3. `CarPlayService` 前台服务类型增加 `mediaPlayback`（附带 `FOREGROUND_SERVICE_MEDIA_PLAYBACK` 权限），
     使 HyperOS 按用户可感知的音视频前台服务处理，而不是按后台普通前台服务管控。
- **验证边界：** 以上为根因假设与代码修正，没有在小米 15 上复测；不能由此宣称熄屏长时投屏已修复，需用户用
  新构建观察：正常会话是否保持交互/暗幕、息屏后是否还出现 `MiResMonitor:wakelock`、`POWER: CPU 唤醒锁…`
  与 `POWER SCREEN_OFF` 的先后，以及实际出画、声音与触控。


## 2026-12-19/20 issue #301 复测：5 分钟续期仍被 `MiResMonitor:wakelock` 清理，"去 WakeLock" 连续熄屏 1 小时 10 分未断（用户报告）

- **来源与版本：** PR #304 下用户 BaiWolf 的两条实车评论（2026-12-19、2026-12-20，脱敏日志节选仅见评论，
  不入库）。手机与接收端同 2026-12-15 记录：小米 15（HyperOS / Android 17）+ 欧拉 03 原厂车机（无线 CarPlay，
  固件未提供）；评论未重述 CarWith / CarLife 版本，沿用前条 `4.0.25` / `8.8.5` 仅供参考。两次本地测试包：
  - `.82`：基于本 PR `5b6d5b1d`（5 分钟释放再续期），另带未改动唤醒锁逻辑的本地 Wi-Fi 连接/重连改动；
  - `.83`：基于 `.82`，保留前台服务与 Wi-Fi 锁，不再申请或续期 mcarplay 自身会话 CPU 唤醒锁，并合入 #309
    （因此不是严格单变量对照）。
- **`.82` 两次复现时序（本地 UTC−3）：** 脱敏报告 `53c360ca`：14:53:15.977 `POWER SCREEN_OFF interactive=0
  keyguard=1 secure=1 idle=0 batteryExempt=1`；15:08:15.979/981 电池记录 `-wake_lock`/`+wake_lock
  "CarPlaySender:session"`（间隔 2 ms），15:13:15.980 输出 `POWER: CPU 唤醒锁已续期（…timeoutMs=600000）`；
  15:16:57.401 仍在发送视频帧 #59581，15:16:57.759 系统记录 `reason=13 (OTHER KILLS BY SYSTEM)
  description=UserDefined:MiResMonitor:wakelock`，15:16:57.807 `FRAMEWORK_DISCONNECT reason=DISCONNECT_UNWANTED
  lastRssi=-41 lastFreq=5765 lastLinkSpeed=866 screenOn=false`；连续熄屏约 23 分 42 秒。脱敏报告 `fd9c484b`：
  15:27:23.703 熄屏；此后每 5 分钟成对出现 `-wake_lock`/`+wake_lock`（间隔 1 ms），15:42:23.706、15:47:23.708
  续期；15:49:15.203 仍在发送帧 #39211，15:49:15.371 被同一 `MiResMonitor:wakelock` 结束，15:49:15.438 断开
  Wi-Fi（`screenOn=false`）；连续熄屏约 21 分 52 秒。两次都是系统先结束进程、随后 Wi-Fi 才断开。
- **`.83` 对照时序（本地 UTC−3，脱敏报告 `4a1bdbb7`）：** 09:12:47.397 熄屏（`-screen`），09:15:24.884 与
  10:15:57.985 进入 `device_idle=full`（中间 10:15:24.870 退出），持续投屏；10:22:56.310 `POWER SCREEN_ON`，
  11:19:52.651 `POWER USER_PRESENT`；11:19:54.338 用户主动停止 `END code=USER_STOP videoFrames=228857
  audioPacketsSent=359144`，11:19:54.728 `FRAMEWORK_DISCONNECT reason=DISCONNECT_UNWANTED`。用户汇总：连续
  投屏 2 小时 8 分 34 秒、连续熄屏 1 小时 10 分 8 秒，未出现投屏意外中断，进入深度 Doze；本次会话电池历史
  无 `CarPlaySender:session` 持锁记录，系统最新应用退出仍是安装 `.83` 时的 `PACKAGE UPDATED`，Wi-Fi 在用户
  主动停止后才断开。节选只给出视频帧/音频包计数，音频与触控的主观状态未单独记录。
- **判断：** 5 分钟释放再申请、间隔仅 1–2 毫秒仍连续三次（含 `.78`）在连续熄屏约 21–24 分钟被
  `MiResMonitor:wakelock` 结束，说明 HyperOS 不会因极短释放把后台持锁计时清零，或按累计时长/采样判断。
  `.83` 不持会话 CPU 唤醒锁后在同一手机与车机上撑过原复现时长并进入深度 Doze 仍持续推流，支持“CarWith 链路 +
  Wi-Fi 推流 + 前台服务通知/Wi-Fi 锁足以让该场景保持连接”的方向；但仍是单台手机、单次运行且混入 #309，不能
  推断所有机型都不需要 CPU 唤醒锁。
- **代码调整（等待多机型验证）：**
  1. 移除 `SessionWakeLock` 限时租约；在 `CompatibilityPrefs` 增加默认关闭的实验开关
     `compat_no_session_wake_lock`（设置 → 车机设置 → 显示 →「实验：息屏不持 CPU 唤醒锁」）。开启后
     `CarPlayService` 跳过会话 CPU 唤醒锁，只保留前台服务通知与 Wi-Fi 推流锁，并输出
     `POWER: 实验策略生效——息屏不持 CPU 唤醒锁（前台服务与 Wi‑Fi 锁保持）`；关闭时保留既有
     `CarPlaySender:session` 唤醒锁基线。开关在下次连接起效。
  2. 保留 2026-12-15 的 `ScreenDimmer.setSessionActive(true)` 接入与 `FLAG_KEEP_SCREEN_ON` 修复；
     `mediaPlayback` 前台服务类型保留，但实测 `.82` 表明它不能单独避免 `MiResMonitor:wakelock`。
- **验证边界：** 实验策略尚未在更多机型、更多车机及长时间音频/触控场景下复测；不要据此默认移除所有机型的
  会话 CPU 唤醒锁。需要在开启该开关后观察长时间熄屏是否仍被 `MiResMonitor:wakelock` 结束、是否出现
  `POWER: 实验策略生效——息屏不持 CPU 唤醒锁…`、以及实际出画、声音、触控和 Doze 下的断连情况。
