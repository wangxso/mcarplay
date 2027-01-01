# mcarplay：CarWith 转无线 CarPlay 实施计划

更新于 2027-01-01。目标是在小米手机上取得 CarWith 的真实画面、声音和触控，再由 mcarplay 充当 CarPlay 手机端，连接支持无线 CarPlay 的车机。

v0.1.10 的 #346 已改善 #345 预连目标时的入网分流。1 月 1 日复测的两轮手机优先重连均在 `WIFI_JOINED` 前绑定失败。
本地候选隔离过期请求和建议清理，在首次和重试调用前后及发布时复核本地网络资格。
专属请求只接收本窗新交付、符合请求的非默认本地句柄。已核验的非受信建议可以稳定声明 `INTERNET`，
但不能同时通过互联网验证或成为默认网络。主动建议请求改选时立即作废尚未交付的旧候选，即使没有失网回调。
同步查询脱敏时，本轮独立观察可为无 `INTERNET` 的本地句柄补足首绑身份。稳定声明 `INTERNET` 的建议仍须主动匹配，
同一临时观察与主动匹配一致或仅缺少字段时保留匹配。脱敏重试只采信进程绑定被拒后进入的本轮同句柄完整主动回调。
拒绝前进入、等锁后才完成的回调不能补证，也不能覆盖后来取得的完整匹配。
监听预留期间失网也回收本轮未交付的建议。同句柄重绑前读回异常时，保留原本方路由的回收机会和已有独立绑定的归属。
释放已确认绑定时若读回异常或系统拒绝解绑，下次释放或替换请求时按归属复查一次。
脱敏日志区分候选失效、请求变化、系统拒绝和阻止交付的原因。实车失败分支待新日志确认。
发现掉网恢复实验仍默认关闭。复测步骤见 [#345 现场记录](docs/CARWITH-ENTRY-FINDINGS.md)。
实车验收分开记录两条路径的首帧、默认路由和原保存项，车机模式还要核对取消和新旧尝试隔离。
修复前候选的全量 L2 有 33 项通过、7 项阻塞。新包的全量 L2 和两项实车复测待完成。

#292 控制通道通用修订 R6 已由 owner 审定并经 #349 单独合入 `dev`（`27ecaf49`）；取消升级、身份排除与异常清理对原始基准的差异记录保留。
保留事件半关闭、普通逐步慢应答、会话确认与标记、首次 `/info` 策略归属的 JVM 回归。
本轮补测 RECORD 延迟登记、主动请求和临时应答、CSeq 归属、进程退出中断与标记存储失败。
#292 [SocketLease](docs/SOCKET-LEASE.md) Stage C 随 #350 合入 `dev`（`22ef1c55`），覆盖候选探测、AirPlay 控制、事件与独立 `/info` TCP。
Stage D 随 #351 合入 `dev`（`5f2d8042`），屏幕首发与恢复重建共享本轮租约，发布前后复核取消。
Stage E 为本地候选，仅更新双语开关说明、日志诊断、测试与文档。`compat_socket_lease` 保留原选择，默认关闭，关闭后重连恢复原路径。
仍需同候选开关对照、无 VPN 与真实 VPN、切网、10 分钟音画触控、取消清理及断线重连，覆盖未知接收端、另一品牌和正常负例。
整包关闭契约 P2 未豁免，默认开启与开关退场均未获 owner 批准。

首版完成范围为：手机内手动发起连接、CarWith 画面、车机扬声器声音、车机触控回传。自动重连、车机麦克风、通话和语音上行不作为首版承诺。未在真实车机验证前，不声明任何车型“已适配”。

实线 CarWith 是当前范围；虚线内容源是未来扩展点，不属于 #164 当前承诺。即使以后更换内容源，
CarPlay 发送端、会话编排、兼容与几何层仍应保持独立。虚线中的 `CarLife` 指未来直接接入的
内容源；CarWith 当前使用的本机 CarLife 通道仍属于现有路径。

### R/C 双轨

| 轨道 | 边界 | 当前状态 |
| --- | --- | --- |
| **R：会话编排重构** | 行为保持；不顺手修协议或车型缺陷；日志、时间线和门面语义不变 | Phase 0–3c、4a-1a/1b/2a/2b、R4b-1/2 与 R4c 已合入 `dev`（PR #162/#167/#194/#243/#249/#253）。遗留 `SessionShadow` 双跑与公开可变字段收口（R4d）尚未清理 |
| **C：通用兼容性** | 每个 PR 只改变一个可观察行为；独立验证、可回滚；不与 R 混用 | C0/C1/C2-1..3/C3-G/C3-1..4/C4-0..3 已合入（C2-2/C2-3/C3-3/C4-3 实验默认关闭）；C2-2/C2-3 同候选 L3（#203/#204 仍 OPEN）、C4-4~6 #214（PR #277 冲突）、#208 TI-9、#212 AT-1 待收口 |

| R 阶段 | 核心交付 | 状态 |
| --- | --- | --- |
| Phase 0–3c | 组件拆分、架构护栏、可取消等待、统一轮次归属 | 已完成并合入 |
| Phase 4a-1a | 两个具名非终态蓝牙 detach 请求 | PR #162 已合入 `dev`（`e4e3e11`），[DiPlay 0.2.22 T1 台架验收通过](https://github.com/wangxso/mcarplay/pull/162#issuecomment-7352119099) |
| Phase 4a-1b | `ConnectionSession`、`Attempt`、A1/A2 与四个生命周期委托 | 已合入 `dev` |
| Phase 4a-2a | `AttemptRunner` 的 join/discover/pair/setup | 已合入 `dev` |
| Phase 4a-2b | 媒体启动、事件接线与屏幕计划工厂 | 已合入 `dev` |
| Phase 4b | shadow `SessionPhase` 与事件矩阵，确认后切换权威 | R4b-1/#243 与 R4b-2/#249 已合入 `dev`；影子双跑代码仍留在 `SessionController`，需在 R4d 清理 |
| Phase 4c | `SessionSnapshot` 与 UI 只读状态 | R4c/#209 随 PR #253 合入 `dev@6b37e899`；`currentClient`/`currentSharedSecret`/`currentAudioHost`/`audioPreferCompat`/`connectCancelled` 仍为公开 `var` |
| R4d（遗留） | 退役 `SessionShadow` 影子双跑并收口剩余公开可变字段 | 未开始（2026-12-15 台账对齐新增的收尾切片） |
| Phase 5/6 | `AirPlayClient`、`MainActivity` 后续治理 | 可选/低优先级 |

| C 阶段 | 核心交付 | 状态/门槛 |
| --- | --- | --- |
| C0 | iAP2 zero-retry 回归审计 | 已关闭；基线与回归用例经 #175 合入 `dev`（`59ab48f`） |
| C1 | SYN 参数、ACK/回绕、CSM 分段、识别拒绝与幂等 | C1-1..5 已合入并随 `v0.1.8` 交付；C1-3/4/5 实验默认关闭 |
| C2 | 分通道存活、KeepAlive、IPv4/IPv6、候选竞速与 Wi-Fi 身份 | C2-1 (#219) 已合入；C2-2 (#224) 与 C2-3 (#229) 默认关闭实验已合入 `dev`；同候选 L3 待补（#203/#204 仍 OPEN） |
| C3 | 能力声明、MFi、隧道、主屏接管与有界自适应 | C3-G (#221)、C3-1 (#254)、C3-2 (#271)、C3-3 (#272，默认关闭)、C3-4V (#276)、C3-4A (#274) 已合入；A2 行为中性，其余提议与既有默认一致 |
| C4 | 显示能力采集、纯函数几何、shadow、HID 映射和回滚 | C4-0/1/2 (#179/#182) 与 C4-3 (#275，默认关闭) 已合入；C4-4~6 (#214，PR #277) 冲突待解 |

## 当前能力状态

| 模块 | 状态 | 证据边界 |
| --- | --- | --- |
| 蓝牙 iAP2 | 已实现 | 身份、窗口、链路协商、MFi、EA 和媒体键路径存在；仅在已记录接收端上验证 |
| 无线 Wi-Fi 交接 | 已实现 | `v0.1.9-test.4` 在 WinPlay L2 台架完成冷启动 live 验证（视频首帧、1,944 帧 0 丢帧、音频、RTSP、pair-setup/pair-verify）；#287 锁等待修复已合入；#313 其他 Wi-Fi 起步的专属入网待台架复测，回调核验需可读 SSID |
| USB 有线实验入口 | `standard` 默认关闭、显式 opt-in；root 台架实验 | UI/USB gadget 代码编入共享 `main`，入口仅在启用设置后出现；关闭设置会停止正在运行的 wired session；remote bridge 仍只在 `remote`。MacPlay/DiPlay 台架记录见 `docs/WIRED-CARPLAY.md`；没有真实车机 USB 角色切换证据，不构成车辆支持声明 |
| mDNS 与端点发现 | 已实现 | 与蓝牙身份、晚到 `0x4301` 和 ctrl 邀请共同工作；未知接收端仍有差异 |
| MFi 认证流程 | 已实现，发送端侧 | 挑战长度、auth-setup 和隧道认证；mcarplay 不是 MFi 认证产品 |
| AirPlay 配对与加密 | 已实现 | pair-setup、pair-verify、流加密与信任恢复均有协议测试与设备证据 |
| AirPlay RTSP 会话 | 已实现 | SETUP、RECORD、TEARDOWN、事件通道和 pending response 清理 |
| H.264 视频推流与转码 | 已实现 | 透传、尺寸不符转码和 Baseline 回退；部分显示/触控修复待复测 |
| 音频传输 | 已实现 | PCM→AAC-LC、PCM 回退、导航压低和按接收端记忆；通话/麦克风上行除外 |
| HID 触控回传 | 已实现 | 按 HID 描述符逻辑范围映射；完整方向盘/焦点矩阵未验证 |
| 车机屏幕资源仲裁 | 已实现 | `ModeArbiter`、主屏让出/拿回和显式启动接管；部分车机时序仍需证据 |
| 接收端能力识别 | 部分实现 | `ReceiverProfile`、mDNS/`/info` 能力和探测计划是统一画像的基础 |
| 车型/接收端兼容策略 | 已实现 | `ReceiverCompatibility.Policy` 与 `VehiclePreset` 是迁移起点和兜底 |
| 上车自动连接 | 已实现代码路径 | ACL 去重、取消、冷却、前台服务和诊断；完整锁屏点火验收待实车 |
| 日夜模式联动 | 已实现代码路径 | 接收端 night mode → CarLife `0x18078` → CarWith 主题；未实车验收 |
| 统一自适应兼容引擎 | 已实现，部分实验默认关闭 | `ReceiverProfile` + Resolver + 有界 `CompatibilityMemory` + 冻结 `ResolvedPolicy`（C3-1 #254、C3-2 #271、C3-3 #272、C3-4V #276、C3-4A #274 已合入）；C3-3 记忆由 `compat_memory_tunnel_mfi` 控制默认关闭，按接收端灰度与回退证据待补 |
| 通用显示几何引擎 | 部分实现，默认关闭实验 | C4-0/1/2（#179/#182）完成能力采集、纯函数几何与只读对照；C4-3（#275）实现同一份 `DisplayGeometry` 驱动屏幕协商与 HID 逆映射并按对回退，默认关闭；C4-4~6（#214，PR #277 冲突）证据矩阵待合入 |

## 当前兼容情况

| 接收端 | 当前情况 | 边界 |
| --- | --- | --- |
| DiPlay 0.2.21/0.2.22 | 0.2.21 多场景台架画面、音频和触控；约 6 分 36 秒组合播放无音频丢包。0.2.22 仅记录 `/feedback` 兼容修复 | 当前版本长时运行和重连待验证 |
| WinPlay 1.2.4/1.2.5 | 1.2.5 台架画面、触控、声音，约 25 分钟并可重连；1.2.4 短时画面与声音 | 软件接收端结果不代表实车 |
| 奇瑞艾瑞泽 8 | S1–S6 实车回归，部分后续修复待复测；两轮约 107 分钟，最长约 99 分钟 | 1280/1920 显示与 HID 触控修复待同车复测 |
| MacPlay | 部分验证，回归矩阵不完整 | 不作稳定支持声明 |
| 大众 Cinemo / MIB3 | 已有针对性重连、资源和模式策略 | 专项策略不等于车型适配完成 |
| 奥迪 MMI | 已有针对性协议处理 | 当前 CarWith 桥接证据有限 |
| 宝马 | 已有 iAP2 协商适配 | 验证有限 |
| 奔驰 MBUX / MB_E | 黑屏等问题仍存在；手动实验预设有多次协议试验 | #62 仍开放，不能声明兼容 |
| 未知接收端 | 通用连接路径存在 | 无法保证兼容，必须依据日志和证据分析 |

## 文档职责

| 文档 | 职责 |
| --- | --- |
| Issue #164 | 唯一总路线图、任务依赖、状态和验收 |
| `README.md` / `README.zh-CN.md` | 对外产品定位、当前能力边界和长期架构 |
| `docs/ARCHITECTURE-REFACTOR.md` | R 轨架构契约、C 轨目标边界、不变量与阶段设计 |
| `IMPLEMENTATION_PLAN.md` | 已实施事实、当前基线、验证结果和历史记录 |

阶段状态变化时先更新 #164，再同步本文件与架构文档；不得各自维护一套矛盾的 Phase 状态。

## 实施记录（倒序）

- **12 月 25 日，当前网络确认与建议交接（#313）。** 从用户确认到后台绑定及最终交付核对同一网络和监听，
  避免丢失回调后凭暂留的能力重新绑定。抢占未取样的建议时按原请求交接，取样后取消则精确回滚，
  保留独立交付和已认领连接。复现与反例见[接收端兼容记录](docs/RECEIVER-COMPATIBILITY.md)。
  专项 1,101/1,101。标准首轮仅视频阻塞写采样一项失败，该类单跑 11/11，原参数完整复跑
  standard JVM 3,812/3,812、过滤 remote 121/121，`spotlessCheck`、`lintStandardDebug`、
  `assembleStandardDebug` 通过。现场表现待验证。

- **12 月 25 日，建议绑定的跨轮复用（#313）。** 待交付的建议绑定只供本轮核验，防止另一轮提前报成功后
  被旧轮回滚。独立确认在等锁前和锁内核对句柄，保护已认领连接，断网后允许同网重新申请。
  复现与反例见[接收端兼容记录](docs/RECEIVER-COMPATIBILITY.md)。专项 889/889、standard JVM 3,619/3,619、
  过滤 remote 121/121，`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过。实际表现待复测。

- **12 月 25 日，建议候选从采样到交付的失效处理（#313）。** 等锁时丢网不再降级为独立核验成功。
  绑定后丢网按实际注册归属清理，保留新绑定、独立监听和已认领会话，端点不再拾取本轮失效句柄。
  复现与反例见[接收端兼容记录](docs/RECEIVER-COMPATIBILITY.md)。专项 868/868、standard JVM 3,598/3,598、
  过滤 remote 121/121，`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过。实际表现待复测。

- **12 月 25 日，建议绑定期间丢网后的重试（#313）。** 绑定守卫检查句柄失效时不再取消整个入网轮次。
  未被占用的网络短暂丢失后，保留手动重试与自动重试开关的原语义。旧轮清理按监听与提交归属执行。
  复现与反例见[接收端兼容记录](docs/RECEIVER-COMPATIBILITY.md)。专项 844/844、standard JVM 3,574/3,574、
  过滤 remote 121/121，`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过。实际表现待复测。

- **12 月 25 日，撤回建议前保留已核验的本地网络（#313）。** 显式 PHONE 在复扫或超时确认其他
  Wi-Fi 后，以本次建议请求的回调和提交归属决定是否撤回。二次探测期间到达的目标仍须通过绑定核验，
  被抢占的旧轮不能撤回同名新建议。保留原等待预算。详见[接收端兼容记录](docs/RECEIVER-COMPATIBILITY.md)。
  专项 829/829、standard JVM 3,562/3,562、过滤 remote 121/121，`spotlessCheck`、`lintStandardDebug`、
  `assembleStandardDebug` 通过。时序已在 JVM 复现，真实双网和首帧影响待台架复测。

- **12 月 25 日，其他 Wi-Fi 恢复后的建议等待（#313）。** 显式 PHONE 常规入网时，若初始系统网络暂缺
  或不可读，在原复扫节点重新确认其他 Wi-Fi 后，优先复核本地候选，无可用目标才撤回本应用的目标建议并
  转专属请求。保留 12 秒预算和原有超时处理。假时钟覆盖旧缓存被新凭据抢占、0 / 149、迟到候选和取消。
  详见 [接收端兼容记录](docs/RECEIVER-COMPATIBILITY.md)。standard JVM 3,550/3,550、过滤 remote 121/121，
  `spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过。恢复时点和首帧收益待同条件台架复测。

- **12 月 24 日，其他 Wi-Fi 起步的应用专属入网（#313）。** 有效 PHONE 模式识别到其他系统 Wi-Fi 时，
  在建议提交前或超时后转专属请求。保留唯一 BSSID，移除请求阶段的硬性频段参数，绑定前核验同一网络的
  身份、频段和安全类型。复核后补齐首次身份不可读的位置设置入口，已核验同句柄仅脱敏时保持绑定。
  分离两窗失败状态，按请求归属清理被抢占的兜底。同凭据端点遇到拒绝不自动重复申请，保留主动重试。
  同链路的已配对恢复、相同完整凭据广播和缓存端点共享入网结果。停止后不清缓存或按同名网络降级，
  已验证频段暂缺时限原请求和原句柄复用，明确冲突先撤销再记录。PHONE 暂时失败仍保留缓存约束，
  交接复核绑定归属与存活，手动轮次可恢复失效的成功结果。用户关闭提示时停止，界面缺失单独处理。
  首窗临近截止才回前台时，在总预算内最多等到恢复后 1 秒。范围和负例见
  [接收端兼容记录](docs/RECEIVER-COMPATIBILITY.md)。standard JVM 3,543/3,543、过滤 remote 121/121，
  `spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过。待台架复测。

- **12 月 23 日 test.1 候选（#308/#307/#310/#309/#317/#303/#246/#318/#304/#320/#306）：** post-test.5 修复、兼容、实验与文档汇总：#246 恢复陈旧 AirPlay 配对并在接收端公钥被替换时提供定向确认清除；#303 移植凯迪拉克 XT5 无线 CarWith 连接、触控、音频、方向盘切歌与 `VOICE_MIC=1` 语音拾音偏好（不构成其他车型或当前构建的实车验收）；#317 新增丰田锋兰达 2024 手动预设与默认关闭的长热点名 WPA3-SAE 策略（首次贡献者 heisenberggit）；#318 修复手机优先会话残留车机热点默认网络并清理持久建议（issue #312）；#309 在锁屏/Doze 后解锁或退出时补发 CarWith 入口请求（issue #251）；#320 修复断流边界残留半帧 PCM 爆音（issue #296）；#306 新增默认关闭的车机归还主音频后重建音频流实验与默认关闭构建开关后的 HUD 每 4 秒刷新（issue #305）；#304 新增默认关闭的「息屏不持 CPU 唤醒锁」实验并启用常亮暗幕（issue #301）；#307 将更新检查、天气与 remote 调试桥选网统一到 `net/InternetRoute`（issue #293）；#310 将 `SocketLease` 接入 timing、音频与 AirPlay UDP 保活（Stage B，默认关闭，issue #292）；#308 扩充可追溯的接收端兼容证据知识库（docs-only，issue #208）。验证：standard JVM 3,435/3,435、过滤 remote 121/121、Python 140/140，`spotlessCheck`/`lintStandardDebug`/`assembleStandardDebug` 通过；L3 仍需按接收端/固件验证。

- **12 月 24 日，发现阶段断网（G0，PR #314）**。已绑定网络丢失时停止本轮发现，保留 `WIFI_LOST` 并撤下“已入网”的等待提示。
  晚到端点和配对前重新核验绑定；同轮入网/重绑保留当前占用轮的绑定与 claim，只有真实丢失才结束本轮；丢失副作用与 UI 提示按 attempt 原子首次占用，过期回调不再覆盖新轮次，主动探测与回调提示一致。standard JVM 3,486/3,486、过滤 remote 121/121、Python 诊断测试 140/140，
  `spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过。小米 14 的三轮失败时序和复测步骤见
  [设备记录](docs/CARWITH-ENTRY-FINDINGS.md)。实际掉线原因与修复后重连待实车核对。

- **12 月 20 日 #312 第二份用户报告：同一 G0 缺陷在修复前发布版上复现（无代码改动）：** 报告
  `8ed60403-0840-4a32-b782-1a93e43417a5`（`Xiaomi 2509FPN0BC` / Android 17、CarWith
  `4.0.25-20261125`、CHERY Tiggo `srcvers=320.17.7`），APK SHA-256 `5a13ce56…a42f3` 与
  `v0.1.9-test.5` 发布资产一致，即含修复的分支尚未发布。关键差异：本次偏好是 **`AUTO` 在 Shizuku
  就绪时解析为 PHONE**（`NETWORK: 互联网优先=自动（Shizuku 就绪→手机流量优先）`），随后仍出现
  `已绑定当前连接的同名用户保存网络` 与 `NETWORK: default-route transport=WIFI validated=true
  preference=AUTO matches=false`；两轮会话结束均无建议清除/`forget-network` 日志。这验证了修复按
  **冻结有效模式**（而不是只看原始 `preference=PHONE`）判定是必要的，也说明缺陷不需要接收端身份
  谓词。已把该报告作为带日期证据补入 `docs/CARWITH-ENTRY-FINDINGS.md`（2026-12-20 节）；不影响
  上条修复的代码与测试状态，3–5 轮实机复测仍待用含修复的构建完成。

- **12 月 18 日手机流量优先的热点残留修复（#312，G0）：** 按 issue 的四项修复方向处理，不增加接收端身份谓词。(1) PHONE 模式的 local-only 建议路径不再采纳系统里已保存的同名车机热点，只接受建议请求/应用专属网络核验过的句柄；(2) 会话开始时按冻结的有效模式记录 PHONE 标志，会话末同步清除本应用提交的全部持久 MAC 建议，失败保留标记待下次重试；(3) `cmd wifi connect-network`（深度兜底、legacy 兜底与用户确认的「切换并继续」）统一以命令前 `list-networks` 为差集基线，按新建 netId 登记会话末清理，不再依赖 `compat_credential_identity`；命令前已存在的同名配置、读不到列表或 security 变化的行一律不动；(4) `preference=PHONE` 且 `matches=false` 时首页给出“系统 WLAN 里保存了该热点”的原因与「去 WLAN 设置」入口，App 不自动删除用户保存的网络。CAR 静默路径仍按设计保存热点供下次重连。验证：standard net/settings/architecture 子集 679 个 JVM 测试、Python 工具 139 个通过；未在 #312 的 Xiaomi 2210132C / Android 17 报告设备上复测 3–5 轮会话，不构成该组合已修复的声明。

- **12 月 17 日 test.5 候选（#279/#282/#283/#285/#294/#295/#296/#297/#298/#299/#300）：** post-test.4 修复与实验汇总：#283 不再在 `0x5702` 前抢发 `0x4E0E`（G0）；#279 更新检查绕开投屏 Wi-Fi、#282 Android 14+ local-only Wi-Fi 诊断；#287/#295 入网轮次与锁等待修复；#296/#297 音频静音边界淡化、同步包端口拒绝退避、诊断计数与强制 PCM 开关；#298 默认关闭 Shizuku 临时静默入网 + 三态 `InternetNetwork`；#299 强退后延迟清理旧会话；#300 移除欧拉 03 专用直连/异常提示；#285 SocketLease Stage A（默认关闭、未接线）、#294 退役 SessionShadow 双跑并收口公开可变字段（行为保持）。验证：standard JVM 3,309/3,309、过滤 remote 115/115、Python 136/136，`spotlessCheck`/`lintStandardDebug`/`assembleStandardDebug` 通过；L3 仍需按接收端/固件验证。

- **12 月 15 日 v0.1.9-test.4 L2 台架与后 test.4 加固合入：**
  - L2（候选 `f347fe21`，WinPlay 台架）：8/8 离线场景 `L2_PASS`，vehicle suite strict 通过（15 个 profile），`test:bench` 51 项中 48 pass、0 fail、3 skipped；冷启动 live 在先 force-stop + `forget-network` 后由手机自行入网并出画：视频首帧 `elapsedMs=4672`，soak 结束 1,944 帧 / 14.5 MB、`droppedFrames=0`、`recoveries=0`，音频首包解密、RTSP、pair-setup M4/M6、pair-verify 全部通过，`status.json` 为 `timedOut=false`、`failedSteps=[]`、`assertionFailures=[]`。无位置权限对照（撤销 FINE/COARSE）回退到 `WifiNetworkSpecifier`，Android 17 弹出系统「连接到设备」确认框，未人工点击时接收端 47.65s 后按设计报网络交接超时；验证结束后权限已恢复。
  - test.4 后合入 `dev`：#279（更新 HTTP 绕开投屏 Wi-Fi）、#282（Android 14+ local-only Wi-Fi 失败诊断）、#283（撤销 `0x5702` 前抢发的 `0x4E0E`，G0）、#285（`SocketLease` Stage A，默认关闭、不接线）；`SocketLease` 阶段 B–E、#287（手机流量优先连续 12s 锁内等待）待推进。
  - Gitee Go 发布流水线：#286（自动取最新 GitHub release tag + `--check-published`）、#288（显式 `if` 写法）、#289（修复含 `: ` 的 echo 行被 YAML 解析为 map）；#290（`${VAR}` 变量语法与 Gitee tag 回退，`3a771853`）已合入。`v0.1.9-test.4` 的 Gitee release 尚未发布。

- **12 月 14 日 C3/C4 架构列车与 Wi-Fi 回归修复合入（test.4）：** W4-A2 #213（协议边界冻结 `ResolvedPolicy`）、W4-A3 #215（稳定实例兼容记忆，`compat_memory_tunnel_mfi` 默认关闭）、W4-A4 #216（HEVC 提议按本端 H.264 能力收敛）、W4-A5 #217（mainBuffered 发送端实现门控）、W4-B1 #211（默认关闭的流几何/HID 实验）以及 Wi-Fi #273（Android 13+ 权限模型、无精确位置时 specifier 回退、suggestion 超时转手动）已合入 dev。A2 行为中性；A3/B1 默认关闭；A4/A5 的线上提议与既有默认一致。验证：standard 3,137、过滤 remote 115、Python 124；各切片的 L3 仍未做。

- **12 月 13 日 Wi-Fi 入网修复（#265/#266）：** 手机流量优先且已连其他 validated Wi-Fi 时，系统不会采纳 untrusted 的持久 MAC 建议，入网 3×12s 超时。新增 Shizuku 读取当前 SSID、用户确认后 `cmd wifi connect-network` 强制切到车机热点并绑定，会话末清理自建网络；无 Shizuku 时弹出专门提示，引导到 WLAN 设置手动断开/加入。持久 MAC 建议与 `WifiNetworkSpecifier` 均按隐藏 SSID 提交。真车验证：Chery 车机在确认后成功切网；无 Shizuku 路径为 UI 引导，待更多设备验证。验证：standard JVM 3,052、过滤 remote 115、Python 123。
- **12 月 13 日 Gitee 发布迁移到 Gitee Go（#264）：** GitHub 签名工作流只发布 GitHub；`.workflow/release-pipeline.yml` 在 Gitee Go 下载签名资产、校验 SHA-256、从 CHANGELOG 生成说明并用 `release@gitee` 创建/更新 Gitee Release。GitHub runner 到 Gitee 上传 17.6MB APK 超过 30 分钟任务上限，故不再由 GitHub Actions 发布 Gitee。

- **12 月 12 日 standard 默认关闭的 root 有线 CarPlay 实验入口（本地验证，不新增车辆证据）：** 将既有 wired UI、FunctionFS gadget、usbmux/lockdown、host-side iAP2 与 NCM root 脚本从 `remote` 移入共享 `main`，使 standard 可包含该功能；设置开关沿用默认 `false`，关闭时主页不显示入口，Activity 与连接器再次校验开关后才可请求 root，开始操作仍需用户确认，关闭设置会停止正在运行的 wired session。remote 调试桥、服务器、命令白名单和 bridge 组件继续仅属于 `remote`；未改无线/CarWith 正常启动、CarPlayService、Shizuku grants 或 standard 包名。该功能仍标记为 root 台架实验；本次没有实车 USB 角色切换或车辆兼容性证据。验证通过：`./gradlew spotlessCheck :app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebug :app:lintStandardRelease :app:assembleStandardRelease`（standard JVM 2,838/2,838）及 `./gradlew :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.*' --tests 'com.mcarplay.app.usb.*'`（115/115：26 bridge + 89 USB）；两 flavor APK dex/manifest 检查确认 standard 无 bridge 类与 remote-only 权限。

- **12 月 12 日 W3-B #209 R4c UI 快照迁移合入：** UI、服务和 Remote Bridge 统一读取只读 `SessionSnapshot`；PR #253 已合入 `dev`，当前架构基线为 `6b37e899`。

- **12 月 12 日 wired experiment review follow-up：** 修正 Python 台架工具与等待测试对共享 `main` 脚本路径的引用，`--peer` 只保留 USB peer route 语义并与 root 脚本参数对齐；root 资源启动前关闭设置会取消启动而跳过无效回滚，回滚失败时保留重试状态。Python 工具测试 104/104 通过。
- **12 月 12 日 自绘 UI 自适应布局与天气隐私（#250/#257）：** 自绘仪表盘按屏幕几何自动选择三栏、双栏或紧凑单栏，支持三栏顺序配置、Dock/应用页/壁纸刷新、时钟/天气/驾驶/频谱中间卡片与地图/应用画面独立缓冲；天气卡片使用约 1 公里精度的大致位置请求 Open-Meteo，README 中英补充说明。提交者已在 WinPlay 复测布局；合入前通过当前 dev 基线 CI，天气隐私跟进单独合入 `dfd7315a`。
- **12 月 12 日 更新提示（#258）：** 默认开启、可手动关闭；启动时及主界面前台且连接空闲时最多每 24 小时检查一次所选频道，发现新版本弹出可关闭的版本与说明对话框；不自动下载或安装，关闭提示后仍可手动检查；免责声明升级并披露更新网络请求。PR #258 合入 `64595ebd`。
- **12 月 12 日 Gitee 更新渠道（#259）：** 新增统一 `ReleaseSource`，自动模式并发查询 Gitee 与 GitHub（Gitee 6 秒、GitHub 6 秒比较窗口、Gitee 不可用时 45 秒回退）；匿名读取 Gitee v5 发行与附件，下载限制 Gitee 域名并校验包名、版本、SHA-256 与签名证书；`android-release.yml` 用 `GITEE_TOKEN` 将同一份签名制品幂等、fail-closed 发布到同标签 Gitee Release，代码镜像仍由 GitHub→Gitee 同步。独立复审两轮 `CHANGES_REQUESTED` 后 `APPROVE`；Gradle 3,048 项、Python 121 项通过。PR #259 合入 `7be87245`。
- **12 月 12 日 BMW iDrive 8 PR #241 rebase（基于 `origin/dev@6b37e899`，离线门禁通过）：** 将原提交 `7a791929` 移植到含 #249/#253 的当前基线。冲突处理中，`SessionController` 生命周期接线沿用 #249 的 `SessionStateHolder` 权威与 #253 的只读 `SessionSnapshot`；保留 #222 `ProjectionSource`、#229 目标绑定 Wi-Fi 凭据、#243 shadow 状态与 #244 UDP 2 秒预算。BMW SDP 槽位调整仍只由用户手动选择 iDrive 8 并在连接时确认触发；MGU-44 的画面接管由画像门控，其他 BMW 代际、未知接收端及 CHERY 负例保持正常路径。补齐脏会话恢复取消/接口 scope、保存热点凭据恢复与新邀请核验、同 SSID 已保存网络绑定、Suggestion 信任模式切换、750 ms 有界断开和逐帧有效性检查。未进行新实车验收，不扩大支持声明。
  独立 Claude 复审报告为 `CHANGES_REQUESTED`（1 个 P0、5 个 P1）：修复 `EventCommandRouter` 与测试的 `EventReply?` 返回类型；接入启动新连接时取消恢复、视频就绪时主屏一次性声明、已连接受信同名网络回退、按 untrusted 模式替换建议，以及选定已配对目标的保存凭据恢复并要求本轮新鲜邀请。另补 2 分钟 BSSID 缓存过期、断开 750 ms 总预算、非取消确认对话框、避免同目标重复停止系统服务、记录 Wireless iAP SDP 诊断、链路本地 IPv6 scope 限定及持久凭据保留说明。
  完整门禁命令 `./gradlew spotlessCheck :app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebug :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.*' --tests 'com.mcarplay.app.usb.*'` 通过；standard JVM 2,840 项、过滤 remote bridge/USB 115 项，均 0 失败 / 0 错误 / 0 跳过，Spotless、lint 与 standard debug APK 构建通过。另运行 BMW/Wi-Fi/teardown、screen ownership 与 event reply 聚焦测试并通过。

- **12 月 11 日 W3-A #207 R4b-2 3 场景 L3 通过（77742aa9）：** `SessionStateHolder`/`ConnectionSession` 跨轮状态写入权威切换完成；带音频冷启动、断开后立即重连（`SCOPE_MISMATCH=0`）、Wi-Fi 入网途中取消（`ENDPOINT_CANCELLED`，无 `START_SESSION`）3/3 通过；APK SHA-256 `78f386c0…`。证据见 `docs/CARWITH-ENTRY-FINDINGS.md` 2026-12-11；PR #249。下一步 W3-B #209。
- **12 月 10 日奇瑞艾瑞泽 8 G2-L3（0a88efaa）人工通过：** 7 场景（带音频冷启动、回原车界面再重进、断开后立即重连、Wi-Fi 入网途中取消、同 SSID/凭据/热点重连、配对断蓝牙/晚到端点、宽屏/HID）通过；①/②/③/⑤/⑦ 为实车，④/⑥ 由 WinPlay `201-r4b-03/05/06/07` + `203`/`204` 6/6 `L2_PASS` 与 App JVM 74/74 覆盖。已知项：场景⑤改 Wi-Fi 密码首次重试后成功、场景⑦ ViewArea 切换未暴露、Strict 的 IDR/1 ms receiver artifact、feedback/clock、音频毛刺与 WinPlay bench-only。证据见 `docs/CARWITH-ENTRY-FINDINGS.md` 2026-12-10 与 `docs/VEHICLE-COVERAGE.md#KB-2026-12-10`。下一步 `#222 → #243 → #244` 与 `v0.1.9-test.1`。
- **12 月 8–9 日 Phase S1 投影源契约 rebase（G2-L3 通过，0a88efaa）：** PR #222 的 13 笔提交已 rebase 到
  `dev@ef12e3b2`，保留 #233 宽屏协商回退、#234 让出屏幕 TEARDOWN、#235 媒体导航与 #242 HUD；
  HUD 继续作为 CarWith 特定适配器回调，媒体与控制面共用 `ProjectionSource` 契约。修复 #235 Siri
  路径仍直接调用旧 `CarLifeSession` 的遗漏，在输出锁内复核视频/结束竞态，并为帧头 PTS 增加
  attempt 级微秒单调分配器（初始与恢复 sender 共用）。整链 `EndToEndVirtualCarPlayTest`
  连续 3 次通过；standard 2519 / remote 114 单测、`ArchitectureRulesTest`、`LogContractTest`、
  Spotless、lint 与 debug APK 构建通过。G2-L3 于 2026-12-10 在 `0a88efaa` 上通过，仍以 `CARWITH-ENTRY-FINDINGS.md`
  的实车/台架分栏证据为准。
- **12 月 8 日 C2-2 IPv4/IPv6 候选竞速（默认关闭实验，待 L3）：**
  Draft PR #224 的候选竞速 rebase 到 `dev@ef12e3b2`，保留 #234 屏幕让出/`changeModes`、#235 媒体与导航、
  #242 HUD 会话桥行为。`CompatibilityPrefs.ENDPOINT_CANDIDATE_RACE_DEFAULT` 仍为 `false`；开启后仅在当前
  进程 Wi-Fi 绑定有效、链路本地 scope 可核对且身份来自 mDNS `deviceid` 时，才对同一接收端的多个地址做
  有界 `/info` 竞速。0x4301 参数 3 因命名空间未证实不授权身份排除；无胜者或预算耗尽完整回退旧单路径。
  回滚为保持 `compat_endpoint_candidate_race=false`。probe 身份确认到控制连接采用之间的 TOCTOU、真实多地址
  车机和错误身份优先场景尚未实车验证，不构成车型兼容声明。实验边界与启用方式见
  [`docs/RECEIVER-COMPATIBILITY.md`](docs/RECEIVER-COMPATIBILITY.md) 的 C2-2 小节。
  本地完整门禁、EndpointCandidate 回放、`ArchitectureRulesTest` 与 `LogContractTest` 结果记录在 PR #224 正文。

- **12 月 4 日 standard / remote-debug 双包蓝牙争抢保护（离线通过，待双包实车复测）：**
  艾瑞泽 8 回连时，standard `0.1.7` 与 remote-debug `0.1.8-rd-debug` 同时注册相同 iAP2/CarPlay UUID；
  回连被仍选择 `vivo Pad Air` 的调试实例接收并按非目标设备关闭，正式版因此一直停在蓝牙阶段。
  新增仅回环可见的跨包租约：正式版优先，调试版先占用时由正式版通知其停止监听并接管；正式版占用期间，
  调试版不注册 SDP 且停止主动连接。旧版调试包不含租约协议，升级前仍需手动退出。
  standard JVM 2,318 项、remote bridge 25 项以及 `spotlessCheck`、`lintStandardDebug`、
  `assembleStandardDebug` 全部通过；未重装双包做实车验收。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **12 月 2 日奇瑞蓝牙首次识别排查（固件静态核对，待同车抓包）：** iOS 26.0 的 CarPlay Gateway 分支追加 `2d8d2466…`，
  手机侧现有 SDP 已注册该能力 UUID 和 `…cafe`。抓包摘要现在标识 WiAP 角色、Classic EIR 中的 `0xFC94` 和 SDP PnP 厂商字段，
  方便将手机的命令及回复与车机的识别结果对照。艾瑞泽 8 雅仍缺车机对手机的 SDP 查询及该轮车机识别结果。
  standard JVM 单测 2,097 项、remote bridge 单测 25 项、`spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug` 通过。
  [固件核对与对照步骤](docs/ARRIZO8-PROTOCOL-REGRESSION.md#蓝牙首次识别2026-12-02)

- **12 月 1 日奇瑞宽屏布局兼容（iPhone 与车机双端对照，候选待实车复测）：** `1280×720`、`243×91mm` 的
  显示描述下，iPhone 虚拟屏均为 `1922×720`，六轮记录的 15 次编码器初始化均为 `1280×720`。车机一侧
  本地屏幕为 `1920×720`，有线和无线共 12 条 `ScreenStreamSetWidthHeight` 均为 `1280×720`。候选向
  CarWith 请求 `1920×720` 源画布，AirPlay 按车机声明的画布编码，以实车画面、触控和实际 SPS 验收。
  [设备证据与取证点](docs/CARWITH-ENTRY-FINDINGS.md)

- **物理比例推导（离线）：** 手动预设和已登记的显示策略优先。符合条件的自动模式会话报告推导画布，并按已验证的
  接收端及几何登记启用。启用后以实际 SPS 判定是否转码，初始化失败时在同一 AirPlay 会话内按原尺寸重开一次
  CarLife。实车画面比例和触控仍待验证。[规则与登记方式](docs/RECEIVER-COMPATIBILITY.md)

- **12 月 1 日 CarWith 日夜模式联动（#139，静态取证，未实车验证）：**
  从 AirPlay `/info nightMode` 与接收端 `/command setNightMode` 取得日/夜信号，经 CarLife
  `0x18078`（`CarlifeThemeChange.themeModes`，0=日、1=夜）触发 CarWith 的
  `carlife_change_theme`。CarLife 8.6.8 反编译确认 `0x18078` 与广播链路；CarWith 3.5.0
  起包含接收端，2.0–3.4.1 的核对样本没有该入口，故明确旧版不发送、只记诊断并保持原状。
  模式按 CarLife 会话去重，视频就绪前暂存，重连新会话补发；发送日志不把“已写出命令”
  写成“CarWith 已切换”。CarWith 用户手动选择日/夜/自动时，其 `day_night_mode` 仍优先，
  mcarplay 不覆盖该偏好。尚未连接真实车机做日间→夜间→日间、断流/音频/触控与重连验收，
  也未实现手机系统主题回退或 mcarplay 侧手动覆盖。
- **12 月 1 日上车自动连接代码侧收敛（issue #107，待实车验收）：** 静态蓝牙接收器为每次
  ACL 拉起点生成 2 秒去重请求号，并用 `goAsync()` 在后台完成悬浮窗 appop 补授和
  `startForegroundService`；请求号传入服务与控制器，开关关闭、手动连接、手动断开都可
  作废尚未进入会话的排队启动。服务在任何自动启动拒绝前先声明前台类型，修复冷启动遇到
  冷却/开关关闭时未调用 `startForeground` 的系统崩溃风险；旧 Bg 任务只在自己仍是最新
  `startId` 时移除前台通知。新增 `AUTO_CONNECT` JSONL 事件关联蓝牙触发、服务启动、
  会话 attempt 和取消原因，补授/超时/冷却均使用固定 token，不记录地址或 SSID。
  `docs/AUTO-CONNECT.md` 记录首次授权、无弹窗入网边界、进程回收/强行停止/重启未解锁/
  Shizuku 未运行行为及实车验收表。本地完整门禁通过：standard JVM 单测 2,088 项、
  remote bridge 单测 25 项、Python 工具测试 97 项，均通过；`spotlessCheck`、
  `lintStandardDebug`、`assembleStandardDebug` 通过。**本轮没有新增手机或实车样本，
  不把代码测试当作锁屏点火、车机实际出画/出声/触控已完成验收。**

- **12 月 1 日奔驰 MB_E（#62 车主新报告，离线修复待实车复测）：** 视频稳定，动态开启声音后
  AirPlay `AAC-LC 48 kHz` SETUP 成功，但 CarWith 9240 全程未产生 PCM（`nativeAudioChunks=0`、
  `audioPacketsSent=0`）；确认连接时仅视频会让自动起播永久跳过。现已让会话中动态启动音频成功后补做
  CarWith 媒体开始键，仍受「上车自动播放音乐」开关控制。车机 06:35:48 收回主屏后约 27 秒没有新
  `requestUI`，因此本次“回不去”缺少车机侧回屏事件，不能归因于视频门控或主屏流重建。详见
  `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 28 日 v0.1.7-test.8 奇瑞 1280/1920 显示与触摸报告（离线修复，待实车复测）：**
  两份脱敏报告显示接收端固定声明 `displays[0]=1280×720@30`；CarWith 默认 1280×720 时画面完整但触摸偏移，
  手动调到 1920×720 后透传 `1920×720`、画面右侧显示不全，且整轮无 `forceKeyFrame` 风暴。
  根因按两层处理：① 触摸改用 HID 描述符的 Logical Minimum/Maximum 映射到 CarWith，描述符缺失时才回退
  `displays[0]`（旧实现把视频表面尺寸当成 HID 范围，1280/1920 两轮都可能横向偏移）；
  ② 取得合法 `/info` 几何且源画面比车机流宽超过 10% 时，首个源帧自动启动手机端转码
  （`1920×720 → 1280×720` 命中；`1920×1140 → 1280×720` 约 5%，保持原策略）。该自动路径由
  `ReceiverCompatibility.Policy` 门控：手动「通用」关闭，WinPlay/DiPlay 软件接收端排除。
  默认关闭的「尺寸不符即转码」开关继续覆盖宽高比相同但需精确画布的严格接收端。离线通过 standard JVM
  2,005 项、remote bridge 25 项，`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 0 失败；
  未实车复测，不能据此声明该车型已适配。

- **11 月 28 日奔驰 MB_E（#117，待实车复测）：** 恢复手动预设的 H.264 专用协商、回原车主页后重建主屏和返回键映射，
  沿用会话单次 RECORD。test.8 报告中 CarWith 回报 1624×1278，实际 SPS 为 1728×1920，车主未见画面。
  出画、重进和声音仍待同车复测。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 27 日蓝牙拨号与回连等待（待实车复测）：** 入站或出站成功保存的 iAP2 配对记录均可启用 11 秒拨号超时，自动模式与指定目标一致。
  配对记录不豁免快速失败后的回连等待；等待期间每 60 秒放行一次探测。自动候选在原 SDP 筛选后优先 ACL 在线设备，
  均未在线时保持原顺序；没有应用内配对完成记录的候选仍使用系统拨号超时。单通道门闸与迟到结果隔离保持不变。

- **11 月 28 日 HyperCar 增量洁净室复盘与蓝牙/转码适配落地（无新增设备或实车验证）：**
  对 `fw867/hypercar`（GPL-3.0，严格洁净室对照，不克隆仓库、不复制任何代码/注释/文档原文）完成增量复盘并归档于
  `docs/HYPERCAR-REVIEW-2026-11-28.md`，同步落地三项工程改进：
  ① 修复 `bt/CarBluetoothReceiver` 在关闭「上车自动连接」时提前短路 `ACTION_ACL_DISCONNECTED` 的缺陷（抽出纯函数 `decideAclBroadcastAction` 与
  `CarBluetoothReceiverPolicyTest`），确保手动发起的会话在车机熄火断蓝牙时仍向 `CarPlayService` 投递 `ACTION_AUTO_STOP_SESSION`；
  ② 优化蓝牙出入站仲裁与秒断退避：`BtSessionGate` 允许真实入站抢占仍在 `connect()` 阻塞中的在途出站拨号（已连通出站仍受保护），`InboundWaitPolicy`
  将 `connected` 重置移至端点真正交付时，并对「RFCOMM 连通后 5 s 内无端点快速关闭」连续 2 次的出站尝试（含 `boundedDial=true`）退避 30 s 以让出无竞争回连窗口，
  避免 8 s 内连败 3 轮误触 180 s 熔断关停入站监听（保持 60 s/90 s 慢协商超时的原有 3 轮熔断不变）；
  ③ 新增默认关闭的兼容实验开关「实验：源画面尺寸不符时直接转码」（`CompatibilityPrefs.transcodeOnGeometryMismatch` →
  `ReceiverCompatibility.Policy.transcodeOnGeometryMismatch` → `ScreenSenderPlan` → `VideoSender`，手动「通用」预设关闭），在拿到合法 `/info displays[0]`
  几何但 CarWith 首个源帧 SPS 尺寸仍不符时不等 `forceKeyFrame` 风暴直接启动手机端转码，避免写出错误尺寸的透传 `VideoConfig`；同步更新中英文 `README` 与
  `docs/RECEIVER-COMPATIBILITY.md`。网络隧道非 MIB3 脉冲等缺乏自有实车证据的改动暂不合入。
  本地门禁通过：standard JVM 单测 1,977 项、remote bridge 单测 25 项、Python 工具 90 项，`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug`
  全部 0 失败 / 0 错误 / 0 跳过；离线测试不构成任何车型兼容性结论。

- **11 月 28 日 OrangeCar（有线 CarPlay 发射端）洁净室调研与离线诊断增强（未改 APK 生产代码，无新增设备或实车验证）：**
  对 `sbuysse/orangecar`（GPL-3.0，只做公开协议现象与机制对照，不克隆仓库、不复制代码/注释/文档原文）完成逐层评估并归档于
  `docs/ORANGECAR-RESEARCH-2026-11-28.md`：明确有线 USB OTG 角色翻转与内核 `cdc_ncm`/LPM 补丁不适用于免 root 安卓手机；梳理本仓库已覆盖的共享层机制（`0xAA05` 免芯片自报、`et=1` + AES-128-CTR 零密钥连续流、已存信任优先 `pair-verify` 与 `MAX_PEERS` 熔断、RTSP 按 `CSeq` 异步派发、`TimingServer` 早于 `SETUP` 启动、`ModeArbiter` 资源仲裁、HID 描述符动态解析及大端 PCM）以及不可照搬到无线场景的 4 条单车/有线结论（仅走 `fe80::`、`_carplay-ctrl` `srcvers=566.25.21` 与不等邀请、`0x0007` 硬门控、固定 32B MFi 挑战）。
  离线改进评估与落地：① `Iap2LinkEngine` 在可靠流（RFCOMM / TCP）且与慢 MFi/慢 RTSP `SETUP` 共用写锁的架构下不能照搬对端 SYN 的 `500 ms` 短重传预算，保持 `4_000 ms × 4` 不变，并在 `Iap2LinkEngineTest` 新增 3 项回归单测锁死边界；② `tools/analyze_diagnostics.py` 新增 `--align-end` 多报告断链反向对齐与最小方差分析（默认剔除 `USER_STOP`/`SUPERSEDED`/`NONE`/`ENDPOINT_PENDING`，单报告无参数输出结构不变），同步更新 `tools/test_analyze_diagnostics.py`（+3 项）与 `docs/DIAGNOSTICS.md`；③ 多地址 Happy Eyeballs 竞速后续由 C2-2 默认关闭实验承接，未以 OrangeCar 观察扩大默认适用性；非 MIB3 额外订阅应答仍留待自有支持报告确认同款现象后再评估。
  本地门禁通过：standard JVM 单测 1,968 项、remote bridge 单测 25 项、Python 工具 90 项，`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 全部 0 失败 / 0 错误 / 0 跳过；外部项目实车观察不作为本项目兼容性证据。

- **11 月 27 日自绘车机 UI（实验，移植至含 #140 的 `dev`）：** 复用媒体进度和混音，接入触控、返回车机及会话收尾；补上双虚拟屏释放、启动失败诊断和独立导航静音回退。1920×1080 分屏保留此前分支验证的调整；本次移植仍待实车复测。两种画面来源沿用 `dev` 的手机流量默认值。

- **11 月 26–27 日会话编排层重构 Phase 3b（`dev` @ `9ac1b4c` / #135，对照 `main` @ `df4c81d` 完成 T2 实车与台架验收）：**
  本地完整门禁通过：standard JVM 单测 1,859 项、remote bridge 单测 25 项、Python 工具 87 项、Node debug-bridge 20 项，`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 全部 0 失败 / 0 错误 / 0 跳过。
  使用同签名构建（`main` `b3479555` vs `dev` `2b57844b`）在 Xiaomi `2509FPN0BC`（Android 17 / HyperOS `V816` / CarWith `4.0.23-20261016` / CarLife `8.8.5`）完成跨接收端回归（报告脱敏归档在仓库外）：
  - **Phase 3 双判门槛通过：** 全部 16 份 `dev` 候选报告（DiPlay S1–S5、WinPlay S1–S5、艾瑞泽 8 S1–S6）全局检索 `SCOPE_MISMATCH` 为 **0 条**，满足进入 Phase 3c 删除旧归属判断的前提；
  - **艾瑞泽 8（实车 `CHERY / Tiggo / 320.17.7`）：** `main` 与 `dev` 的 S1–S6 全部通过；`S1`/`S2`/`S3` 经 `tools/compare_diagnostics.py` 对比时间线 `tl_fails=0`；S1 手动断开后静置观察车机 ≥ 60 s 未崩溃，S4 仅视频推流中动态开声音保持单次 `RECORD` 未拆链，S6 连续三次切回原车桌面并重进恢复正常（重进等待新 IDR 时偶有几秒黑屏、偶发声音卡顿）；手动断开后仍需在车机端断/重连蓝牙再起；
  - **WinPlay（`1.2.5 / Roylyl`）与 DiPlay（`vivo Pad Air`）：** `main` S1–S6、`dev` S1–S5 通过（桌面端 S6 复现已知无 `requestUI` / Issue #51 行为）；WinPlay 上还观察到 `dev`（#127）设 `3000x2000` 时 CarWith 回 `VIDEO_INIT_DONE 3000x2000@30` 但实际 SPS 回退为 `1920x720`，设 `1920x1080` 正常；
  - **边界与未测项：** 30 分钟持续推流与空端点晚到 `0x4301` 本轮未测；MacPlay `1.2.4` 仅跑 `main` S1（通过）及 S2（复现 `[cp-sock]` 拒连触发 8 s 断路器、错开 12 s 反连窗口），后续跳过。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 25 日会话编排层重构 Phase 3a（基线 `dev` @ `9772b7f`，已合入 2h / #132，零行为变化，无设备或实车验证）：**
  补全 `session/AttemptScope` 契约（`AttemptCancelled`、`cancelReason`/`cancel`/`checkActive`/`own`/`await`/`sleep`），
  新增 `session/RealAttemptScope`（单调取消、独立 `supersede`、锁外 LIFO 清理、无中断污染 `sleep`、Per-Waiter 叶锁 `await`）、
  `session/DualCheckAttemptScope`（权威返回恒等于 `LegacyAttemptScope`，分歧去重记录 `SESSION: SCOPE_MISMATCH`）与
  `session/AttemptRegistry`（活跃轮次与对象身份 `client -> scope` 绑定）。在 `SessionController` 的 7 处生命周期点接入
  （`onSenderLinkClosed`、`startConnection`、`disconnect` 两点、`reconnectOnStreamingInvite`、`onCarPlayEndpoint` 构造/空端点摘除与两次 `bindClient`），
  `retireSession()` 零改动防配对自杀；引擎包生产代码零改动，`ArchitectureRulesTest` 允许清单、`LogContractTest`、
  `EndAttemptTraceTest`、`SessionUiPort` 45/10/2/1/1 与 `app/lint-baseline.xml` 保持不变。未提前迁移阻塞等待（3b）或删除旧归属判断（3c）；
  新增 `RealAttemptScopeTest`、`DualCheckAttemptScopeTest`、`AttemptRegistryTest`（B-5/B-7）、
  `AttemptScopeConcurrencyIntegrationTest`（锁序与中断位压测）与 `Phase3aSourceContractTest`。完整门禁与测试计数见 PR，
  不以离线测试宣称任何车型兼容性，仍待 T1/T2 实车确认零 `SCOPE_MISMATCH`。

- **11 月 25 日会话编排层重构 Phase 2h（已合入 `dev` @ `9772b7f` / #132，无设备或实车验证）：**
  完成 Phase 2 收官：抽取 `session/SessionLog`（接管日志缓冲、NUL 清洗、时间戳格式化、40k→20k 截断、增量监听与快照，
  控制器保留 `logListener`/`logEnabled`/`appendLog`/`logText`/`clearLog` 薄门面，`LogContractTest` 零改动通过）与
  `service/ScreenPowerController`（接管物理屏启动恢复、推流中断电、偏好切换与 `retireSession`/B-13 `VideoSender.onEnded`/
  `disconnect` 三路径恢复策略，私有锁串行化与日志文案逐字保持）；消除 3.1 节与 `ArchitectureRulesTest` 允许清单中的
  4 处引擎→上层反向依赖（`CarLifeDiagnostics` 改为注入 `CarLifeDiagnosticsHost`、`ExternalHuController` 改为注入 `log`、
  `BtSnoopActivity` 迁入 `ui/` 并同步 Manifest 与 `MainActivity` 入口），允许清单缩减至 3.1 节明确保留的唯一静态广播入口
  `bt/CarBluetoothReceiver.kt -> com.mcarplay.app.service`。未提前做 Phase 1c 统一 `endAttempt` 或 Phase 3 `AttemptScope`，
  `SessionUiPort` 45/10/2/1/1 计数不变；新增 `SessionLogTest`、`ScreenPowerControllerTest`（含 B-13 与三路径恢复）及
  `Phase2hSourceContractTest`。完整门禁与测试计数见 PR，不以离线测试宣称任何车型兼容性。

- **11 月 25 日会话编排层重构 Phase 2g-2（已合入 `dev` @ `ccd474e` / #131，无设备或实车验证）：**
  在已合入的 2g-1 之上把发送端槽、`newScreenSender` 工厂与主屏流重建闭包并入 `session/StreamPipeline`；组件持有
  `@Volatile sender`、`ScreenSenderPlan`/`ScreenSenderHooks` 与 `recovery`。恢复闭包原 4 处 `synchronized(this)`
  （`this` = 控制器单例）改经注入的 `CarLifeStreamPorts.withControllerLock`（生产绑定
  `synchronized(this@SessionController)`），组件内无裸 `synchronized(this)`。控制器把 `videoSender` 降为组件槽的
  计算属性门面，`readRecovery()` 只保留三态→`RecoveryOutcome` 映射，`RoundRetirement.clearRecovery()` 委托组件；
  尺寸/几何/fps、`reportPanelExperiment`、`record()` 失败分支（含 `ui.*`）、S3 `VideoEndedHandling` 与音频仍留在控制器，
  `SessionUiPort` 45/10/2/1/1 计数不变。既有 `EndAttemptTraceTest`（2 测）与 `ScreenOwnershipSourceContractTest`（1 测）
  的扫描目标同步改到组件，断言逐字保留、未删除或放宽；新增 J/I/S JVM 测试覆盖恢复三态、原子发布/回滚与旧源迟到隔离。
  完整门禁与测试计数见 PR，不以离线测试宣称任何车型兼容性。

- **11 月 25 日会话编排层重构 Phase 2g-1（2026-11-25，基线 `dev` @ `a5b96d2`，已合入 2f / #128，无设备或实车验证）：**
  把正式 CarLife 源的构造与事件路由（`onAccessUnit`/`onEnded`/`onAudioEvent`/`onReturnToCar`）、
  `CarLifeSessionRegistry` 租约与输出槽（`CarLifeOutput`）抽到 `session/StreamPipeline`；组件持有
  `registry`/`formal`/`diagnostic`/`output`，租约仍用同一 `synchronized(registry)` 监视器，日志、诊断时间线、当前 client、
  音频桥与模式重申经中性 `CarLifeStreamPorts` 注入，组件不反向依赖编排层/界面层。控制器保留
  `currentCarLifeSession`/`isFormalCarLifeActive`/`runningDiagnosticCarLifeSession`/`claimCarLifeSession`/
  `releaseCarLifeSession`/`stopFormalCarLife` 薄门面及既有 `currentTouchTarget` 读取；`videoSender`、`newScreenSender`、
  `screenStreamRecovery`、尺寸/几何/fps 计算与音频桥仍留在控制器（2g-2）。B-18 旧源迟到 `onEnded` 只记旧会话结束并
  释放自身租约，绝不停止新一轮发送端；入流门控、日志文案与时间线模板逐字保持。新增 J/I/S JVM 测试覆盖租约精确性、
  输出发布/清理、门控重置和旧源隔离；完整门禁与测试计数见 PR，不以离线测试宣称任何车型兼容性。

- **11 月 25 日会话编排层重构 Phase 2f（本 PR，基线 `dev` @ `15397d2`，无设备或实车验证）：**
  在已合入的 2e（#125）之上把 `ModesAction` 合并队列、`scheduleModesReclaim` 绝对时刻重申、拿回主屏 3 秒检查、
  回屏策略动作与推流中邀请防抖抽取到 `airplay/ScreenOwnership`；组件与控制器同寿命，客户端身份仍用 `===`，
  窄端口以中性名定义在 `airplay/` 侧，不反向依赖 `SessionController`/`session/`/`service/`/UI/settings。控制器保留
  `enqueueModesAssert`/`scheduleModesReclaim` 薄委托、显式 `synchronized(this@SessionController)` 的恢复失败与策略断开
  出口，以及 `screenStreamRecovery` 闭包和 `reconnectOnStreamingInvite` 本体（视频管线留待 2g）；新连接只在
  `!alreadyRunning` 分支做两个精确 reset。三布尔 OR、首条 reason/generation/takeBackRetried、让出 200ms、恢复三态、
  3 秒检查、邀请 15s 防抖与 burst 绝对时刻均逐点保持。新增 J/S/I JVM 测试覆盖队列轨迹、策略动作、邀请防抖与
  B-11/B-17；完整门禁与测试计数见 PR，不以离线测试宣称任何车型兼容性。

- **11 月 25 日会话编排层重构 Phase 2e（本 PR，基线 `dev` @ `d61096f`，无设备或实车验证）：**
  回屏策略中性化、不改行为：`PassatReturnStrategy`/`PassatReturnPolicy` 改名为 `ScreenReturnStrategy`/`ScreenReturnPolicy`
  （枚举顺序、key、默认值与失败判据不变），有效策略收敛到 `ReceiverCompatibility.Policy.screenReturn`（默认 OFF），
  手动大众资格与惰性偏好读取由 `ReceiverCompatibility.withScreenReturnPreference` 承担；`CompatibilityPrefs` 暴露
  `screenReturnStrategy`/`setScreenReturnStrategy`，持久化键 `compat_passat_return_strategy` 与 `apply()` 语义不变；
  `DisplayPanelFragment` 只改类型/API 引用，UI、文案与按钮顺序未动。`SessionController` 保留 3 秒检查、失败计数、
  断开门禁锁与 `PASSAT:` 日志，在原时点动态解析；队列、重申、恢复与邀请代码未搬移（留待 2f）。
  新增/扩充 JVM 测试覆盖九预设 × 四策略资格、惰性零读取、`takeBackFailed` 负值、重试/断开矩阵与旧持久化键往返；
  完整门禁与测试计数见 PR。不以离线测试宣称任何车型兼容性。

- **11 月 24 日会话编排层重构 Phase 2d（`dev` @ `fc9f489` / #122，无设备或实车验证）：**
  合并实现 2d-A `audio/AudioChannelStarter` 启动、候选、动态补启与归还重试控制流，及 2d-B `AudioChannelState` 三个独立
  volatile 槽。原控制器同步门面、同一 monitor、单例 CAS gate、gate 外 RECORD、初始 `skipRecordAfterInitialAudioSetup`、
  真实客户端引用判断及 sender/bridge 清理边界均保留；共享状态发布/读取/清理顺序不变，清理不清 receiverKey。
  归因继续委托既有 `AudioTeardown`，提示留原 UI 装配；新增 J01–J26、S01–S03 及 I01/I03 JVM 组合回归。
  JDK 21 完整门禁通过：standard 1,644 项 + remote bridge 25 项，均 0 失败/0 错误/0 跳过；独立评审见本 PR。
  不以离线测试宣称车型兼容性，设备报告对比仍待验证。

- **11 月 24 日会话编排层重构 Phase 2c（`agy/phase2c*-car-wifi-joiner-20261124`，仅离线验证，无实车验证）：**
  按 `docs/ARCHITECTURE-REFACTOR.md` 的 2c 拆分完成 `net/CarWifiJoiner`：`CarWifiLink`/`CarWifiState`、四条凭据入网路径和端点交接的
  八个网络动作/等待已迁入，`SessionController` 保留端点归属、配对/推流续体与收尾。PR #116 的两条 P3（删除无调用点的
  `bindVerifiedCarWifi`、钉住 `InternetNetworkPolicy` 生产适配器接线）已处理。完整 JVM 门禁通过，standard/remote 均 0 失败/0 错误/0 跳过；
  未做设备或实车回归，不能据此声称任何车型兼容性。

- **11 月 22 日已配对的蓝牙 iAP2 握手（待实车复测）：** 手机主动拨通和车机回连均进入响应方模式。
  手机收到探测标记后回标记，收到车机 SYN 后回 SYN+ACK，确认应答后进入识别。
  应用观察到新配对时，首次成功交付蓝牙会话前沿用原时序。见 [设备证据](docs/CARWITH-ENTRY-FINDINGS.md#2026-11-22headunit-1-首次上车在蓝牙握手前断链手机重新配对后恢复)。

- **11 月 21 日熄火后重连（待实车复测）：** 蓝牙监听跨行程保留时，回车握手使用新尝试，防止拨号失败后的 ACL 断开误停监听。车机先回连时，手机关闭随后拨通的出站连接，由入站链路继续握手。
  HeadUnit-1 首次上车正常，回车后 Wi-Fi iAP2 身份识别包未获确认；双向蓝牙握手重叠与黑屏的关系仍待验证。见 [设备证据](docs/CARWITH-ENTRY-FINDINGS.md#2026-11-21熄火后回车蓝牙监听误停与-wi-fi-iap2-身份识别超时)。
- **11 月 21 日 issue #62 实车反馈：** 奔驰 MB_E-P-4 的 `v0.1.7-test.7` 两轮仅视频连接均持续推流，
  其中第二轮车主确认 H.264 画面与触控正常。首轮未显示仍待定位。开启声音断画面的反馈待新版日志验证，
  本地先为手动 MB_E 预设启用单次 RECORD，依据是同车机旧日志在音频加入后的补发 RECORD 附近拆链。
  详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 14 日 issue #62 诊断补充（仅离线验证，未上车，未改协议行为）：** 奔驰 MB_E-P-4（AirPlay 480.7.4，2025 款 GLC）报告链路全通、CarWith 透传 1392 帧 / 109 s，车机却无画面、点 CarPlay 图标无反应。报告里三条线索此前只能靠「缺席」推断：`/info` 的 `displays[0]`（1278 高）与 `displayPanels[0].initialVideoStreams`（1728 高）几何冲突、`modesChanged` 应答恒为 42B `{}`、MIB3 突发后车机零订阅。本次只新增三类诊断（显示表面对照、模式切换应答归类计数、MIB3 订阅观察），**未**按面板几何改协商、也**未**改 `modesChanged` 时序——两者都需实车对照。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。已通过新增 JVM 单测与本地门禁；无设备或实车证据。

- **11 月 13 日 v0.1.7-test.1 测试预览（已建 tag，触发签名发布；仅门禁与离线验证）：** 汇总 11 月 12 日合入的 #45（重进 CarPlay 音频/输入、DiPlay 0.2.22 `/feedback` 500、自动播放改用 CarWith 硬按键、断链崩溃、Android 14+ Wi-Fi 低延迟）、#47 的重构 Phase 0 护栏测试与 `tools/compare_diagnostics.py`、#48（重连 Wi-Fi 交接与 iAP2 重新协商）、#52（自动重连断路器）、#53（通知使用权入口），以及 #57（奔驰 MB_D-PP 单次 RECORD、仅视频选择在自动回连时保留、音频拆链间隔归因）。四接收端 DiPlay、WinPlay、macplay、艾瑞泽 8 未在本构建上回归；#45 仅有 2026-11-06 一次 `0.1.6-debug` 观察，#57 的证据来自 #55 车主报告，其余改动无设备验证。已通过 1050 项 standard JVM 测试、25 项 remote 调试桥测试、87 项 Python 工具测试、20 项 Node debug-bridge 测试，以及 Spotless、standard lint/debug、`lintStandardRelease` 构建；未使用设备或实车。

- **11 月 10 日会话编排层重构 Phase 0（`refactor/session-phase0-guardrails`，仅护栏测试，未改生产代码，无实车验证）：**
  重构方案见 `docs/ARCHITECTURE-REFACTOR.md`（基线 `main` @ `ab0cb93`）。新增 `ArchitectureRulesTest`（引擎层不得引用
  `SessionController`/界面层，6 处现有例外登记在只减不增的允许清单）、`LogContractTest`（`tools/logbot/rules.py` 依赖的日志短语、
  阶段文案与错误码，以及对比脚本依赖的报告格式）和 `KotlinSourceTest`，共 17 项；新增报告对比脚本 `tools/compare_diagnostics.py`（31 项测试）。本地 916 项 standard JVM 测试 + 24 项 remote 调试桥测试、87 项 Python 工具测试、Spotless、
  standard lint/debug 构建通过。对比脚本尚未在真实支持报告上运行；四台接收端的基线支持报告尚未采集；Phase 1 起的改动在当前 `main` 的四台接收端回归完成后开始。

- **11 月 10 日重连交接与 iAP2 重新协商修复（仅离线验证，未上车）：** 端点新增“车机完整凭据 / 仅已知 SSID / 已验证当前网络 / 无信息”的来源标记，只有完整凭据或目标实例+SSID 均命中缓存时才进入加入网络；仅 SSID 走当前网络核对、用户确认或系统 WLAN 手动加入，不再合成开放热点。ctrl 邀请用于连接阶段交接，旧邀请受新鲜度与目标轮次约束。蓝牙链路断开会立即结束入网阶段并保留 `BT_LINK_CLOSED`，AirPlay TCP 未连通单独记 `AIRPLAY_CONNECT_FAILED`，不再计成配对认证拒绝；30 秒提示只在精确艾瑞泽 8 指纹下显示专用文案。
  普通蓝牙 iAP2 链路在 `NORMAL` 收到同一条已采纳 SYN 时原样回放 SYN|ACK，不推进数据序号；收到不同序号/会话表的新 SYN 时终止旧链路并记录原因，由通道关闭和上层收尾做有界重建。`echoFirst` 隧道模式保持原行为。
  复核修复：用户确认弹窗返回后再次检查连接轮次；不完整 0x4301 只降级为 `KNOWN_SSID` 并保留 SSID；`AIRPLAY_CONNECTED` 只允许从更早阶段推进，不再把已进入的 SETUP 退回 PAIRING。链路关闭通知携带 RFCOMM 观察归属，只有交付当前端点的链路能取消交接；断开/替换会原子关闭新交接入口并释放所有权，取消状态转换与回调在同一锁内完成。0x4301 完整凭据（包括晚到端点）也写入目标+SSID 缓存；ctrl-invite 路径在阻塞入网前取得交接所有权，并保留绑定期间收到的同轮完整端点，手动入网等待也能被完整端点接替。已有 `WIFI_LOST` 等具体错误码优先于 AirPlay TCP 回退；缓存凭据入网失败后清除并回退到当前/手动路径。等待日志不再输出原始 SSID；缓存与回退端点都保留 SSID 首尾空格原值；空端点也先识别车型指纹；当前 Wi-Fi 明确优先本进程绑定网络，其次系统 active Wi-Fi；占位标签不会写回已知 SSID。mDNS 监听器在创建时捕获代次，缓存写入与上报和 reset 同一临界区，拆卸完成时先开放新交接再清 completion。iAP2 的 NORMAL 幂等判断比较最后一次回显的 SYN 载荷，并在重放 SYN|ACK 时保留原 ACK 序号；不完整 0x5703 保留 SSID 降级为 `KNOWN_SSID`；BIND_KNOWN/手动入网使用同一次回调核验的 Network 句柄；ctrl 邀请从入站连接本机地址反查实际 Network；无重建能力的虚拟链路不因新 SYN 拆链；已核验网络注册回调后复核所有权，避免释放竞态。
  验证：完整门禁通过，standard/remote 单测 0 失败/0 错误/0 跳过；AO 审查通过。没有新增小米 17、保时捷 ALPINE MIB2+ 或其他实车的连接受理证据，不能据此宣称车型兼容性或重连问题已在实车解决。

- **11 月 6 日 v0.1.6 正式版（本地构建，未推 tag）：** 汇总 PR #42 屏幕归属门控、#44 主音频仲裁、#43 手机端 SDP 生命周期与 #41 CarWith 入口诊断；
  新增「上车自动播放音乐」开关（默认开，关闭后连接窗口内拦截车机自动播放并暂停自行开始的音乐）。
  用户反馈小米 17 Pro Max + DiPlay 组合无问题（未记录构建版本、组件版本与具体验证项）。
  主屏/主音频候选尚未在同一构建上实车验证，WinPlay、macplay、艾瑞泽 8 的回归仍待完成。
  本地 899 项 JVM 测试 + 24 项 remote 调试桥测试、Spotless、standard lint/debug 构建通过；debug APK 为 `0.1.6-debug`（versionCode 1060000）。
  tag 创建与签名发布未执行（后于 2026-11-06 22:44 创建 `v0.1.6` 标签并发布签名 APK）。

- **11 月 6 日手机端 SDP 生命周期恢复（无新增实车验收）：** 两项 iAP2/CarPlay 公告改为成组管理，任一监听结束均撤销，
  修复旧 `running=true` 阻止重新监听的问题；复用系统蓝牙广播，重开后只恢复用户仍请求的公告。
  旧回调/恢复令牌不能影响新轮次或在用户停止后复活，连续注册/立即监听失败共用最多三次自动恢复预算。
  未按 HyperOS/手机型号更换 UUID，未改变 iAP2、认证、CHERY/RECORD 或媒体策略。
  新增生命周期测试 11 项，蓝牙定向 67 项通过；最新完整 standard 859 项、remote bridge 24 项，均 0 失败/错误/跳过，
  Spotless、standard lint/debug 构建通过。HyperOS 3/API 36 与 HyperOS 4/API 37 的本地注册、后台返回、蓝牙重开恢复和停止后不恢复已实际观察；
  OS1/API 33 混合 AVD 在 Enforcing 下未完成开机，OS2/API 35 启动应用发生 ANR，不能记为通过。
  具体系统版本、APK 指纹、模拟器矩阵与同车换手机验收见 `docs/HYPEROS-PHONE-COMPATIBILITY.md`；仍需四接收端实体回归。

- **11 月 6 日艾瑞泽 8 报告对照与回归补充（无新增实车结果）：** 对照用户提供的固件包、协议分析、88 阶段证据链和 HTML/PDF 报告，
  确认适用于既有 `IC2172 / …387_250619_R` 车机的分层定位。新增 CHERY 合成 iAP2 与诊断时序回归，并补 AirPlay 配对/生命周期负例；
  30 秒仅作车机窗口参考，手机 `BT_LINK` 不等于车机 `TimerThread begin`，失败后新 Start 另算尝试。
  断开后约 20 秒崩溃的直接机制已由历史证据定位为周期回调读取空 server；重复 RECORD / 多次 SessionStart 仍是触发候选，
  已补充同停止逻辑的单变量归因、至少 60 秒独立观察、PID/重启检查及可复现场景至少三轮要求，无新增原始库/崩溃文件复核。
  未修改连接策略；单次 RECORD 候选、音画触控、动态音频和四接收端实车回归仍待完成。
  新增 9 项测试，定向 49 项通过；完整 standard 848 项、remote 桥 24 项通过，均 0 失败/0 跳过，Spotless、standard lint/debug 构建通过。
  测试清单、认证验证边界、报告指纹和实车验收项见 `docs/ARRIZO8-PROTOCOL-REGRESSION.md`。

- **11 月 5 日 v0.1.5-test.1 测试版（待发布）：** 汇总界面重构（PR #35）与 PR #31、#33、#34 的修复，仅通过单元测试、模拟器和一台小米手机检查，DiPlay、WinPlay、macplay、艾瑞泽 8 的实车回归尚未进行。测试通过后计划升到 1.0.0。

- **11 月 5 日手机端界面重构（`feat/ui-redesign`，仅界面与死代码清理，未做真车回归）：** 手机端改为「连接 / 设置 / 诊断」三标签，Apple 风格令牌并跟随系统浅/深色；首页英雄卡去掉大车图。移除了从 CarDeck 继承、现行 CarWith 路径无法到达的虚拟屏桌面（`launcher/`、Dock、Grid、壁纸等），保留「车机显示」设置面板；HID 方向键因此只记日志不再注入。截图来自 Android 模拟器（HyperOS_3 AVD），门禁通过；DiPlay、WinPlay、macplay、艾瑞泽 8 的回归尚未进行，合并前必须补做。详见 `docs/UI-REDESIGN.md`。

- **11 月 5 日相关项目调研：** 对照 CarPToCarL `70db71e`、AuDiCar AMCar `ce35062`（均为 MIT）和 hypercar
  `739c6b0`（GPL-3.0，只参考思路）。它们修过的 IDR 起流、晚到 `0x4301`、前台请求和音频 SETUP 字段，mcarplay 已覆盖。
  同日已实现两项，单元测试通过，未上车验证：
  - 有序断开时补发 `0xEA01` StopEASession（参数照抄 `0xEA00`，后台发送后等 200 ms 再关链路；`0xEA03` 日志记录参数形状）；
  - 网关兜底在所有默认路由中优先选 IPv4，剔除未指定地址。

  待跟进：
  - 上述两项的实机回归（DiPlay、WinPlay、macplay、艾瑞泽 8），以及在奥迪 MIB3 上确认 `0xEA01` 的效果；
  - 定位「返回车机」命令后，对比 phone→HU `requestUI` 与 `modesChanged`；
  - 查 VW4131 报告中推流时的 ctrl 邀请；
  - 60 fps / 大画布、语音键、GPS 与附着入口作为实验开关。

  外部实车结果不作为本项目证据。详见 `docs/RELATED-PROJECTS-2026-11-05.md`。

- **11 月 4 日远程版 CarWith 系统日志导出：** 调试页增加本机导出/分享与固定桥命令
  `export_carwith_system_logs`，采集最近的 CarWith/CarLife/CTA 与系统启动记录、服务及监听状态。
  支持 Shizuku，或用户通过电脑 ADB 授予 READ_LOGS / DUMP 后在前台确认系统日志访问；无需 root。
  未授权时显示操作命令；输出限量、超时和失败明确标记，独立脱敏保存到下载目录，内容不自动上传。
  仅修改 remote 源集，不改变 CarWith 入口或媒体协议。用法与限制见 `docs/DIAGNOSTICS.md`。


- **11 月 5 日新增：主页「车型适配」手动选择（离线通过，未上车验证）。** 选项：自动（默认）/ 通用 / 奇瑞艾瑞泽 8 / 大众 / WinPlay / DiPlay / 奥迪经典 MIB3，
  存 `settings` 的 `compat_vehicle_preset`，经 `VehiclePresetRuntime` 在 `ReceiverCompatibility.resolve` 的自动结果上叠加已有适配开关
  （规则标签 `manual.*` 进 `COMPAT:` 日志）。只复用已登记的例外规则，不新增未验证的车型行为；下次连接生效。
- **11 月 4 日待解决：CarWith「返回车机」无效。** 投屏中点 CarWith 界面上的「返回车机」按钮，车机屏幕没有切回车机原生界面，
  仍停在 CarPlay 画面（用户反馈，车型与版本待补）。原因尚未确认。此前 `CarLifeCommandRouter` 对未识别的 7240 命令走
  `else -> Result()`，既不处理也不记日志，所以现有报告看不出这个按钮发了哪条 CarLife 命令；AirPlay 侧 `releaseScreen` 只在车机点 CarPlay 图标后
  「先让出、再拿回」时短暂使用（`SessionController` 的 `pendingScreenRetake`），手机这边没有把主屏持续交还车机的路径。已加诊断：未识别命令记为
  `CARLIFE: 未处理命令 kind=0x… len=… fields=[…] 第N次`（只记 kind、长度和 protobuf 字段形状，0..255 的 varint 记数值，不记字符串等内容；
  每种 kind 前 3 次及第 2ⁿ 次记录，最多跟踪 64 种）。下一步：用含此日志的构建复现，记下点按钮的时刻，确认对应命令，再映射为把主屏交还车机的
  `modesChanged`（参照真 iPhone 点 OEM 图标返回车机的序列）。
  **11 月 5 日进展（离线通过，未上车验证）：** DiPlay（比亚迪，srcvers 950.7.1）支持报告里，点「返回车机」后约 110 ms 出现
  `CARLIFE: 未处理命令 kind=0x10021 len=0 fields=[]`，多次点按一一对应；该命令含义未公开，仅凭时序推断。已把 `0x10021`
  映射为 `ModeArbiter.onUserReturnedToCar()`（主屏、主音频报归车机，takeConstraint 放宽），经 `enqueueModesAssert` 发 `modesChanged`；
  之后点 CarPlay 图标（`requestUI`）仍可拿回并重建流。待上车确认车机是否真的切回原生界面、音频是否交还。
  上车确认前不要宣称「返回车机」可用。

- **11 月 4 日 v0.1.4 正式版：** 用户决定在 WinPlay 台架回归通过后直接发布，汇总 PR #21、#22（含 #25）、#24、#27、#29、#30。合并构建只在 WinPlay 上回归（约 4 分钟画面、触控正常，最后几秒播放的音乐有声）；DiPlay、macplay、大众帕萨特 2025 与奇瑞艾瑞泽 8 未在此构建上复测，不新增车型支持结论。证据见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 4 日入口兼容代码提交候选：** 正式会话与自检改用 `COMPATIBLE`，先附着已有七口，再按公开入口、确认 UID 0 的旧版服务、已导出的原厂设置页回退。普通 Shizuku shell 不具备旧版签名权限；失败和取消不误报服务成功。不改认证或视频协议。新增 UID 与取消回归，最终整理构建尚待重跑完整 AVD 矩阵和真机验收。

- **11 月 4 日 OS1–OS4 CarWith 兼容矩阵：** 在同一批 50 个公开 CarWith 构建上，OS1 / Android 13 有 37 个持续出流，
  OS2 / Android 15 有 38 个，OS3 / Android 16 有 39 个；其余失败集中在 `2.3.0` 及更早的 11 个构建（七路或
  `VIDEO_INIT_DONE` 可成功，但编码器 0 帧）、OS1 上的 `3.8.2` CarWith Surface 空指针崩溃，以及
  `4.0.20-20261009` 的 OS3-only 门禁。OS4 / Android 17 按本轮要求不测全局最低版，只从系统初始 CarWith
  `4.0.16-20260907` 开始测该初始版及其后取得的 4 个构建：4 个持续出流，
  `4.0.20-20261009` 因 APK 内固定 `SDK_INT == 36` 而只能用于 OS3。OS4 的有效结果是在接受 mcarplay 首次免责声明后重跑所得；
  此前免责声明未处理时产生的 `listener_timeout` 不计兼容性。OS1–OS3 矩阵使用 SHA-256 `42a827a792ef843a92d9d10e7d58ae56b8b148a0c13750ae0dba8ce0d2908aba`
  的 mcarplay 构建；OS4 又在当前完整构建 `dff6481f484e04ec6c9ba89c7209b91b7998fd0221f6a249cc89d148f2562b7c`
  上复测同一组 5 项，结论不变。CarLife 固定为 `8.6.8/260`。这些均为源端 AVD
  证据，不能证明接收端解码、声音、触控或实体 Qualcomm vendor/kernel 等价性。完整矩阵和逐项限制见
  `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 3 日 CarWith 2.x / 3.x 矩阵（37 个构建，已完成）：** 在 OS1 混合 AVD 上逐版测得 18 个构建在当前日期下
  由 mcarplay 公开入口完成七路、RSA/AES、手机渠道准入与 `VIDEO_INIT_DONE 1280x720@30`，访问单元持续增长 20–24 秒；
  9 个内测包因内置截止日期已过而主动退出，把隔离 AVD 时钟调进有效期后这 9 项全部出流；`3.8.2-20260117` 在收到
  1–4 个访问单元后崩溃，已定位为 `CastController.displayConnectedInNormalCast` 在 SDK<34 分支先于
  `mSurface = surface` 赋值调用 `mSurface.setFrameRate()`，3.8.3 改为传入的 `surface` 后不再崩溃；14 个 2.0–3.0 构建
  没有 mcarplay 当前调用的 `CarlifeAdbActivity`，用 root 强制启动内部服务的对照探针显示 2.3.1 起开始出流、
  2.3.0 及更早零视频的原因是 CarLife 编码器拿不到输入帧（`DQoutput: 0 success out of ~95 tries`），
  3.0.1／3.0.2 的 H.264 经 ffprobe 确认为 1280×720 且可完整解码。另把 `CarLifeDiagnostics` 临时切到已有的
  `ATTACH_EXISTING` 策略实测：mcarplay 自己的代码在 CarWith 2.3.1 上完成七路、RSA、ENCRYPT_READY、渠道准入与
  `VIDEO_INIT_DONE 1280x720@30`，40 秒收到 613 个访问单元（测试后已还原该文件）。因此旧版出流不需要改协议代码，
  缺的是入口策略——旧版没有 `CarlifeAdbActivity`，而 `ATTACH_EXISTING` 在仓库里已定义但没有调用方。
  详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 3 日 HyperOS 1 混合 AVD 排查：** 以小米 10S `OS1.0.4.0.TGACNXM` 的系统分区和 Android 13 模拟器 vendor/kernel 构建 6 GiB root AVD，SELinux 为 permissive。原厂 CarWith `2.0.1-20231207` 缺少 mcarplay 当前调用的 `CarlifeAdbActivity`，自检返回 `ENTRY=MISSING`；另用 root 强制启动内部服务并由 Python 探针连接，七路及 RSA/AES、手机渠道准入通过，收到视频初始化响应，但 0 个视频包。覆盖安装 CarWith `4.0.4-20260522` 后，mcarplay 自检完成七路、RSA/AES、准入和 `VIDEO_INIT_DONE 1280x720@30`，持续 301 秒收到 4,481 个访问单元及 71,549,028 字节；虚拟屏处于运行状态。模拟器 Wi-Fi 已关闭，混合 AVD 与实机不等价，结果不能证明真实手机、车机音频及触控兼容。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 3 日 HyperOS 3 模拟器出流与 OS1 边界：** Apple Silicon AVD 上通过 KernelSU 普通系统应用模块解决 CarWith 的 CTA 白名单拒绝，并在 `vendor.perfservice` 运行状态下完成 CarWith `4.0.4-20260522` → 小米 CarLife `8.6.8/260` 的七路连接、RSA/AES、准入、`VIDEO_INIT_DONE 1280x720@30` 与连续 H.264。实跑约 142 秒累计 2,001 个访问单元、51 个关键帧、31,378,042 字节，CarWith 与 CarLife 进程未被 LMKD 杀死；这排除了 OS3 / Android 16 AVD 的入口、CTA、七口监听和视频源到达阻塞。自检未保存连续 Annex-B，也没有 CarPlay 接收端、有效音频或触控证据。默认 2.5 GiB 内存在 CTA 较慢时曾杀死 CarWith，重复测试建议 6 GiB。公开 HyperOS-AVD 目前只有 OS3/A16 与 OS4/A17，不提供 OS1/A13；普通 AOSP A13 不能替代小米安全中心与 CARWITH 系统集成。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。


- **11 月 4 日候选整合：** 合并远程大众手动断开、配对复用、主屏回切修复；保留奇瑞单次 RECORD 与连接代次保护。断开先暂停媒体并保留屏幕 socket，待 TEARDOWN 后关闭；停止状态仍允许屏幕流和会话 TEARDOWN，新增实际 TCP 回归。候选仍待实车复测。

- **11 月 3 日艾瑞泽 8 断开崩溃候选（待实车验证）：** 原厂库和历史 tombstone 确认，Finalize 后周期回调仍访问已清零的 server 指针；20 秒来自原厂空闲超时。原厂重复 SessionStart 会覆盖旧定时器句柄，重复 RECORD 为首要待验证诱因，此前仅按日志条数将其排除的结论撤回。对 `CHERY / Tiggo / srcvers 320.17.7` 增加每连接至多一次 RECORD；并发、超时及旧世代受保护，首次激活失败不再启动媒体。停止时阻止新业务请求、停止本代心跳并保留屏幕连接至 TEARDOWN，同时保护迟到音频/资源声明。候选尚未在车上验证，且同时改变了停止行为；须检查声音并观察断开后至少 60 秒，不能据此宣称崩溃已修复或单独证明 RECORD 的因果。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 3 日候选离线验证：** Spotless、standard/remote 两变体各 751 项 JVM 测试（0 失败 / 0 跳过）、两变体 lint 与 debug APK 构建通过。回环测试覆盖并发 RECORD、应答超时/迟到、重连、停止期间 iAP 通知、旧世代音频和资源请求，以及屏幕 socket 的有序收尾。该轮测试使用空的 remote 调试桥预设；随后按用户要求使用本机私有预设重新构建 remote APK，已核对预设写入，首次使用仍需确认。上述结果均不替代实车音画触控和断开后复测。

- **11 月 3 日大众 VW4211 连续重连与主屏回切修复候选（待实车复测）：** 报告 `9acfb6ca…` / APK `a029717a…` 显示，两次手动断开后的屏幕流与会话 TEARDOWN 均获 200，但约半秒后 ACL 广播立即自动拉起额外连接。第三次有效手动连接在 22:12:00 的 pair-setup M3 等待期间关闭控制通道，随后 AirPlay 服务消失；22:13:39.022–22:14:14.197 窗口是该故障的后续，未进入媒体协商。当前增加 30 秒手动断开冷却、旧链路清理完成后才允许再启动，并保存已签名验证的接收端身份，后续连接优先 pair-verify；仅明确的认证拒绝才重新 pair-setup。回切方面，diag3 已重发参数集/IDR 仍无触控，因此在真实主屏让出后的 requestUI 改为仅重建屏幕流（TEARDOWN → SETUP → RECORD），保留原 CarWith、音频及控制会话。定向回归 29 项通过；完整门禁结果见 `docs/CARWITH-ENTRY-FINDINGS.md`。这些是发送端修复候选，不能据此认定车机服务关闭的内部原因或实车问题已解决。

- **11 月 2 日艾瑞泽 8 断开崩溃排查小结：** 车机侧 TCP 采样显示会话结束 1 s 内已无到手机的连接，停止序列与 iPhone 一致，+20 s 崩溃依旧。崩溃后车机 CarPlay 约 5 s 自动重启并可回连。按逐步对照（findings「真 iPhone 连接全过程」）仍有三处未试差异：起步模式先留给车机、主音频按需建拆、重连只走 pair-verify。

- **11 月 2 日艾瑞泽 8 MFi 挑战固定 32B（23:36 实车通过：蓝牙/隧道各一次 0.5 s 内通过，点选到出画约 12 s）：** 车机为 MFi Auth 3.0 芯片，非 32B 挑战会让芯片挂起约 35 s（I2C `error -110`），是当晚连接慢、点了没反应、需重启中控的主因；长度记忆还曾把 32B 误记为被拒。CHERY 车机蓝牙与隧道两路改为只发一次 32B、不学习。断开后 20 s 的原厂崩溃与此无关，仍未定位。

- **11 月 2 日艾瑞泽 8 配对类型与 auth-setup（实车 23:11 复测）：** CHERY 车机改发 `X-Apple-HKP: 0` 并在 SETUP 前做会话内 MFi auth-setup，车机日志与 iPhone 一致（`type 0`、`MFiSAP_Exchange` 0.47 s），断开后 20 s 仍崩溃。可见差异仅剩辅音频流。

- **11 月 2 日艾瑞泽 8 来源名与 speechMode（实车 22:57 复测）：** 修正 bplist 负整数编码（`speechMode=-1` 曾被读成 255），CHERY 车机加 `X-Apple-Client-Name`/`X-Apple-ProtocolVersion`；车机已记 `From=iPhone`、`speech (none)`，但断开后 20 s 仍崩溃。剩余差异：会话内 MFi auth-setup、辅音频流。

- **11 月 2 日艾瑞泽 8 崩溃线索：type-130（离线通过，未上车验证）：** 每次 mcarplay 会话结束后车机 +10 s 记 `Idle for 10 seconds`、+20 s 崩溃；真 iPhone 会话结束后两者皆无。只有 mcarplay 在会话开始时请求车机不支持的 type-130 流。CHERY 车机改为不 SETUP iAP 隧道；22:44 实车复测后仍崩溃，假设被否定（修改保留，与 iPhone 一致）。剩余差异：会话来源名为空、无会话内 MFi auth-setup、无辅音频流、speech 模式为 `?`。

- **11 月 2 日艾瑞泽 8 偶发配对失败与修改（离线通过，未上车验证）：** 中控重启后需在车机蓝牙设置点手机才会发起 CarPlay；一次 pair-setup 被车机判 `bad setup code`，重点后通过。SRP 客户端改为 A、S 恒满长，B 不满长时提交证明前重取，消除补零约定差异。另：系统 WLAN 保存车机热点时手机走无互联网的热点。

- **11 月 2 日艾瑞泽 8 行车实测（20:58–21:27，SETUP macAddress 修改包）：** 车机记下的自动重连地址已是手机在热点上的真实 MAC；会话行车中持续约 28 min，用户断开后车机记 `noErr`，但断开后约 20 s 原厂 `_PerformPeriodTasks` 仍崩溃；重启后的进程上 13 s 的 `kConnectionErr` 会话结束后约 20 s 再次崩溃。蓝牙释放、有序断开、真实 MAC 三项均已与 iPhone 一致，崩溃诱因仍未定位；手机端日志未取得。

- **11 月 2 日艾瑞泽 8 修改包实车复测（20:44）与 SETUP macAddress 修改（未上车验证）：** `disableBluetooth` 生效（车机关蓝牙、会话保持），有序断开后车机记 `noErr` 并按正常路径收尾，但断开后约 20 s 原厂 `_PerformPeriodTasks` 仍崩溃。车机把 SETUP 的占位 `macAddress` 记为自动重连地址，真 iPhone 填真实 Wi-Fi 地址；现对 CHERY 车机改填本机在车机热点上的 Wi-Fi 地址（接口硬件地址 / sysfs / Shizuku / EUI-64 依次尝试，失败保留占位）。需上车验证断开后是否仍崩溃。

- **11 月 2 日艾瑞泽 8 真 iPhone 对照与「照 iPhone 做」三项修改（未上车验证）：** 同一辆艾瑞泽 8（固件 `…387_250619_R`）接车机 ADB 抓 logcat。真 iPhone 四次断开（关无线局域网的有序断开、直接离开热点）车机均未崩溃；有序断开为 `0x4E0D` 不可用 → `TEARDOWN` 屏幕流 → `TEARDOWN` 会话，车机记正常断开。iPhone 每次会话开始约 0.1–0.6 s 发 `disableBluetooth`，车机随即关闭自身蓝牙。小米 `2509FPN0BC` 用 mcarplay 连接正常出画，用户断开后 20.4 s 车机原厂 `_PerformPeriodTasks+640` 空指针崩溃（与 10-31 相同），重启后的进程在下一次会话中 `SIGILL` 再崩，CarPlay 停摆至重启中控。另见车机读 MFi 芯片 I2C 挂起导致的认证卡住，真 iPhone 也遇到过。分支 `fix/chery-inbound-wait`：CHERY 车机在 SETUP 后发 `disableBluetooth` 且其后蓝牙断开不收会话；用户断开时按 iPhone 顺序后台拆会话，车机不确认则先离开热点；已知成功的 MFi 挑战长度等待 40 s。需上车验证会话保持、断开后不崩溃与直接重连。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 2 日艾瑞泽 8 雅蓝牙复测与「等车机回连」修改（未上车验证）：** 同一用户 `M2102J2SC` / HyperOS OS1.0 用 remote `0.1.3-rd-diag3-debug` 复测三轮，均停在蓝牙阶段。车机 SDP 实时查询无 `…caff`、有 `ec884348…`（与 10-31 那台相同），手机主动连入 34 次全部在 43–127 ms 内 `READ_FAILED`，车机始终未回连，配对还被删除过一次。新分支 `fix/chery-inbound-wait`：这类快速失败后改为只等车机回连（带 `ec884348…` 首次即转，否则连续 3 次；每 60 s 仍试一次出站），并在界面提示用户在车机上点选本机；修正指定目标未配对时的「没有已配对设备」误报。需完整重启中控、两侧删除配对后由车机点选手机复测。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **11 月 2 日明文诊断第三版（按用户要求，仅 remote/debug；离线通过）：** 导出摘要、时间线、运行日志和本应用退出记录保留原文，文件带 `-raw` 后缀与明文标记；默认运行日志尾部增至约 4MB。追加存储的蓝牙身份/目标与配对服务缓存、Wi-Fi/网络地址和路由、指定组件的 UID/路径/签名/权限/服务、本进程线程栈及原始系统异常。编译变体策略同时核对 flavor、build type 和 debug 标志，standard 及所有 release 保持脱敏；远程扩展采集器不进入 standard，服务器只读日志 API 的脱敏保持原样。调试页、已有重装续接和导出前告知范围，数据只由既有调试桥与手动分享路径传递。诊断版本为 `0.1.3-rd-diag3-debug`；standard debug、remote debug、remote release 各 695 项 JVM 测试，Spotless、两 debug 变体 lint/构建及 12 项只读日志 API 测试通过。APK 已核对 standard 不含扩展采集器且导出文案仍脱敏，remote/debug 文案为完整未脱敏，签名与用户现有 remote 相同。remote lint 的两项 HardwareIds warning 对应本轮明确要求采集的原始地址，未修改 lint baseline。尚未在该用户手机复测，不声称修复出流故障。

- **11 月 2 日源端诊断第二版（离线通过，待用户复测）：** 用户进一步确认 CarWith 独立出流自检也失败，截图停在“等待 CarWith 七口监听”、源帧为零。已在同一个 remote 诊断包加入原有七路连接的等待时间/失败端口/部分连入进度、入口请求结果、CarWith/CarLife 启用与权限状态、最近一次自检摘要及只读 `get_carlife_diagnostics`；不额外探测端口，不修改原厂授权或媒体协议。新构建参数 `-Pmcarplay.diagnosticsBuild=true` 生成 `0.1.3-rd-diag2-debug`，旧 `btDiagnosticsBuild` 参数保留为别名。standard/remote 各 691 项 JVM 测试、两变体 lint/构建、Spotless 及 12 项只读日志 API 测试通过；签名与用户现有 remote 一致，bridge 与两个远程只读命令均未进入 standard。截图不足以判断具体端口或权限根因，用户设备仍待复测。

- **11 月 2 日 CarWith 4.0.4 APK 静态核对：** 用户提供的 `4.0.4-20260522` / 104000004（SHA-256 `a20bd237…`）保留了已导出的 `CarlifeAdbActivity`，mcarplay 的普通 Intent 入口匹配。该路径自行转为 `startType=3`，再由 CarWith 请求小米 CarLife 服务；组件版本门槛为 versionCode ≥220，用户的 8.6.8 / 260 不会仅因这一门槛被否决。两份旧报告没有覆盖源端自检，无法据此定位所称无流；同版本搭配 8.8.5 在另一台手机已有 180 帧源端证据。未执行 APK、未修改协议，Android 13 / 8.6.8 组合仍待自检报告；详见 `docs/CARWITH-4.0.4-ANALYSIS.md`。

- **11 月 2 日蓝牙建链诊断包（待用户复测）：** 用户提供的小米 `M2102J2SC` / Android 13、CarWith `4.0.4-20260522`、小米 CarLife `8.6.8` 的两份报告，分别为 standard/release 与 remote/debug；车型由用户补充为 2022 款艾瑞泽 8 雅，HyperOS 与车机固件未提供。两份均停在蓝牙阶段，没有 iAP2 成功、车机回连或媒体输入，不能据此判定 Android 13 不兼容。已补本地 SDP 注册/监听、配对/ACL、SDP 结果、RFCOMM 阶段/耗时/固定异常、回连接受/拒绝及取消计数；同轮摘要进入脱敏报告和远程只读命令。异常任意原文不写日志，晚到的旧轮事件不能覆盖新轮。`-Pmcarplay.btDiagnosticsBuild=true` 构建 `0.1.3-rd-btdiag1-debug`（包名仍为 `com.mcarplay.app.rd`），不新增权限或协议兜底。standard/remote 各 686 项 JVM 测试、两变体 lint/构建、Spotless 及 12 项只读日志 API 测试通过；已核对 APK 的远程命令与 bridge 代码未进入 standard，诊断包签名与用户现有 remote 报告一致。尚未在该用户手机/车机验证，不能把本地公告成功视为车机识别成功。用法见 `docs/DIAGNOSTICS.md`。

- **10 月 31 日艾瑞泽 8 remote 长时使用与直接重连验收通过（日志已补证）：** 同一小米 `2509FPN0BC`、2022 款奇瑞艾瑞泽 8 / 固件 `M1E_IC2172/82_03_21.387_250619_R`，候选 `6417263` / APK `d4772ea9…`。remote 只读 API 的 12,069 条记录确认两轮媒体激活累计 106 分 59 秒，最长一轮 98 分 59 秒；用户确认 13:05 手动锁屏退出，约 26 秒后重新出画，14:44 结束测试，使用中无其他异常。长会话发送端音频时间轴跨 5882.335 秒的端点差约 -0.67ms，有 292 条 TTS 初始化与一次 MEDIA STOP/INIT 后持续发包。锁屏退出仍须修复；自动触发、完整冷启动、同步 UDP/控制协商问题及此前原厂崩溃仍未验证解决。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **10 月 31 日奇瑞艾瑞泽 8 首次实车音画触控：** 小米 `2509FPN0BC` + standard `v0.1.3-test.4`，车机固件 `M1E_IC2172/82_03_21.387_250619_R`。临时 root 公告 CarPlay 手机能力后，车机识别为可用手机；12:36:32 主动回连应用既有 iAP2 服务，12:36:43 发出 1920×720 首帧，用户确认无线连接、画面/声音/触控正常。约 190 秒后由用户主动断网结束。应用已补入随连接生命周期发布能力公告的修复，该小节记录时普通 APK 的冷启动、重连和十分钟稳定性待复测（后续长时与锁屏后重连结果见上条）；原厂 AirPlay 库在断开后出现空指针崩溃，另行跟进。12:48 起 remote 修复包在车机崩溃残留状态下无响应；仅重启 CarPlay 进程后卡在原厂认证共享锁。用户授权重启中控后，12:55 再次取得热点凭据，12:58 通过车机手动点蓝牙出画，已无需临时探针。该时点自动触发、再次断开后重连与原厂崩溃仍未验证解决；锁屏后直接重连后来由用户确认通过。完整边界见 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **v0.1.3-test.4（10 月 30 日）：** 发布修复范围为已合入 main 的 PR #15、#16、#17：导航提示混音与可调压低音量、音量设置原子交接、外部音频断流补静音、发现端口释放测试重试。混音和补静音分别有 WinPlay 1.2.5 听感证据；组合构建及连接中调整设置仍待设备验证。发布 standard 签名 APK，不包含 PR #14 的有线实验；中英文说明见 `CHANGELOG.md` 对应条目，不新增实车兼容性结论。
- **PR #17 外部音频断流补静音验收通过（10 月 30 日 20:26–20:48）：** `6ab4ec8` 的 remote debug 包已在小米 `2509FPN0BC` + WinPlay 1.2.5 台架复测。用户确认导航、暂停恢复、换曲和重连后声音均正常，无静音或延迟增长，并认可本次 PR 验收。日志记录 12 次 TTS 初始化、累计补静音 2846 帧、跳帧 0，以及两次手动断开后的重连。首轮推流统计跨 810.389 秒，RTP 样本时长为 810.389333 秒，未见时间轴累积落后。总体约 22 分钟分为三次会话；建议清单中的单次连续 15 分钟及第三次重连属于补充检查，不作为本次音频修复的验收阻塞项。接收端丢弃迟到包的根因仍未由接收端日志证实，不新增实车支持结论。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- **v0.1.3-test.3（10 月 29 日）：** 新增「本机蓝牙地址」：Shizuku 实时读取优先并保存，否则使用手动填写；Shizuku 未就绪且无地址时，启动连接前提示填写。起因是小米 23127PN0CC（HyperOS OS3.0）无 Shizuku 时只能发占位地址。手动地址流程尚未实机验证。
- **v0.1.3-test.2（10 月 27 日）：** WinPlay 1.2.5 发布门槛已满足（默认设置下画面、触控、声音到达，蓝牙释放后持续约 25 分钟，手动断开与断网后均可重连），准备以 `v0.1.3-test.2` 预发布。检测向导实机交互与 WinPlay 1.2.5 新策略规则仍待实机验证。证据见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- **发布门槛（10 月 27 日，后续已补齐）：** `v0.1.3-test.1` 之后先在 WinPlay 1.2.5 上完成默认设置音画触控、蓝牙释放后至少 10 分钟运行及断开重连，再继续实车验收。该门槛及后续奇瑞实车证据已记录在 `CHANGELOG.md` 与 `docs/CARWITH-ENTRY-FINDINGS.md`。

- **车机本地检测（10 月 27 日）：** 已实现「检测当前车机」：复用正式连接采集阶段与媒体证据，由用户逐项确认后原子保存本地配置；下次按实例、环境和能力核对后复用，无需车型列表或远程品牌档案。初次保留 HFP/A2DP，蓝牙阶段允许一次显式对照；网关端口与 `/info` 方法探测有界。取消保留原配置，未知结果不记为不支持；握手记忆隔离实例与固件，旧轮回调不得清理新轮连接。540 项 JVM 测试、Spotless、standard debug lint/构建通过；向导实机交互、完整音画触控与重连仍待验证，不新增设备支持结论。范围与操作见 `docs/RECEIVER-AUTODETECT.md`。
- **接收端兼容策略（10 月 27 日）：** 新增统一 `ReceiverCompatibility`，将本轮蓝牙身份/固件/EA、mDNS features/srcvers 和 `/info` 能力保留在同一端点事实链中。WinPlay、DiPlay、既有 MIB3 与未知接收端分别选择已核对的策略；危险恢复不按名称泛化，普通配对失败不触发明文降级。ACL 与 RFCOMM 断开共用网络交接判断；音频按实例、固件和能力隔离记忆，明确不支持的音频清单仅推视频。493 项 JVM 测试、Spotless、standard debug lint/构建通过。设计、版本范围及离线验证边界见 `docs/RECEIVER-COMPATIBILITY.md`，不据此新增实车支持声明。
- **10 月 30 日导航提示混音（WinPlay 1.2.5 台架已验证）：** 根因是 `CarLifeAudioBridge` 在 TTS/VOICE 包到达后 500ms 内整段丢弃音乐 PCM：导航一来音乐即断，且被丢的样本在 RTP 时间线上留下空洞，WinPlay 1.2.5 上首次提示后整个会话无声。改为手机侧混音：音乐驱动时钟，提示等音乐淡到 -15dB（250ms）后叠加，结束保持 400ms 后淡回（400ms）；音乐静止时提示单独输出。混音在编码前，不影响 AAC-LC → PCM 降级。压低幅度可在「车机设置 → 显示」调整（0 至 -30dB），会话中生效。小米 17 Pro Max + WinPlay 1.2.5 台架确认提示期间压低、结束后恢复、暂停 8.3s 后恢复有声；DiPlay、MacPlay、真实车机和设置项的其他取值待验证；短时上游停顿由 PR #17 的断流补静音处理，二者合并后的组合待台架复测。详见 `docs/AUDIO-DUCKING.md` 与 `docs/CARWITH-ENTRY-FINDINGS.md`。
- **10 月 27 日 WinPlay 无声修正：** 蓝牙自动启动曾在 CarWith 可用时把「开启声音」改回关闭，已修正；CarLife 音频首帧与丢帧现可从日志区分。修复后 WinPlay 与 DiPlay 短时复测均收到 MEDIA INIT 44.1kHz 和连续 PCM，用户确认有画面和声音；此前一次 0 包会话根因未定。观察不足 1 分钟，未覆盖触控、10 分钟和重连，发布门槛不变。remote 包连上调试服务器时自动上报手机/HyperOS/CarWith/CarLife 版本。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- **10 月 27 日 WinPlay 1.2.4 连接后立即断开：** 用户日志显示真实视频已发送（1920×1140，至少 41 帧），随后应用进入全量断开；用户确认未手动操作，关闭「上车自动连接」后可以连接。源码核对发现该开关同时控制 ACL 断开自动收尾，未区分网络 iAP 接入后的正常蓝牙释放；WinPlay 正会在网络认证通过后关闭蓝牙桥接。已加保护：Wi-Fi 视频发送端运行时不因 ACL 断开结束会话；未启动视频仍按原路径收尾，自动断开不再记录为 `USER_STOP` 或提示「已手动断开」。回环回归覆盖首帧前、发送首帧后、重复 ACL 事件及视频结束后的分支。475 项 JVM 测试、Spotless、standard debug lint/构建通过；修复包与完整 WinPlay 音画触控仍待设备复测，详见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- **10 月 26 日晚间连接回归排查：** 小米 `0.1.1` 正式包向 DiPlay 同局域网模式连接失败。23:28 曾完成 AirPlay 配对、SETUP 和 RECORD，但 CarWith 七路端口未启动；后续进程保留失效网络句柄，反复报 `ENONET`。已修复网络断开按对象引用匹配、失效句柄复用和过期回调重新绑定问题，并修正同步查询拿不到 SSID 的同局域网识别；无位置权限时提供用户明确确认当前同局域网的手动路径。455 项 JVM 测试、Spotless、standard debug lint/构建通过；修复包尚未覆盖安装，首次 CarWith 端口未启动的原因与恢复出画仍待设备验证。临时位置权限对照已恢复原状态，详见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- **GitHub 更新（本轮离线验证）：** 首页新增检查更新，支持正式版/预发布筛选、更新说明、可取消的 APK 下载、哈希与包/版本/签名校验，再由用户授权 Android 系统安装器。来源固定为本项目 GitHub Releases；连接和自检期间阻止更新，不自动卸载、清数据或上传日志。标签构建记录精确发行标签；旧包同基础版本无法判断预发布先后时提供发行页入口。手机端权限、覆盖安装及断网回归待完成，机制与验收见 `docs/UPDATES.md`。
- **连接体验与诊断：** 首页新增会话编号、连接阶段、错误码与处置提示，可直接导出脱敏报告；“已连接”需视频发送器实际写出帧，不再只凭发送线程启动。报告包含 APK/签名指纹、组件/权限/网络快照、最近进程关键事件、输入/发送媒体计数、内存采样、堆栈及本应用系统退出记录。提供离线摘要脚本与 GitHub 反馈表。日志有界滚动并保留前一段，不自动上传。本轮已从手机上的 0.1.1 正式包真实导出报告，并通过离线摘要和双端日志定位连接阶段；其余权限交互与修复后连接回归仍待完成。详见 `docs/DIAGNOSTICS.md`。
- **10 月 26 日退出排查：** 已修复 `CarLifeSession` 心跳睡眠被 `stop()` 中断时未捕获 `InterruptedException` 的问题；新增实际心跳线程停止回归，连续 20 次启停不进入未捕获异常处理器。CarPlay 视频结束时现在同时停止本轮 CarLife 源并释放所有权、停止原生音频桥，旧轮回调不得清理新轮状态。覆盖安装前的小米系统退出记录未显示对应时段的崩溃/ANR；Pad 在 00:24 被系统以 `LOW_MEMORY / single-cleaner` 清理，00:38 为链路重置及 DiPlay 主动拆链记录，不能混为一次 mcarplay 进程崩溃。详情见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- **修复版设备回归：** 覆盖安装并由用户确认免责声明后，在 DiPlay 上恢复 1920×1140、约 20fps 画面；有意关闭接收端后手机关闭七路通道，观察 10 秒无残留视频帧。重新打开接收端可再出画，手机内手动断开后也可再次连接；同一手机进程保持存活，未新增 FATAL。仅为定向回归，不替代 10 分钟/实车验收。
- **10 月 26 日 00:07 更新：音乐音频已打通并获用户听感确认。** 小米原生 9240 INIT 为加密参数、混合模式 MEDIA_DATA 为明文 PCM；修正按帧类型解析，补齐 44.1kHz → 48kHz 双声道重采样、AAC 编码和 RTP 节奏。00:00:46–00:07:23 持续约 6 分 36 秒；DiPlay 解码输出 18,538 个缓冲，累计写入 18,982,912 样本帧，播放游标正常增长，解码丢包、欠载及写入错误均为 0。用户确认“能听到，音调和速度正常”。视频约 20fps、recoveries=0。该结果来自 Pad 仿真；导航提示、暂停恢复专项、完整 10 分钟和真实车机验收仍待完成。
- **修正前轮音频判断：** 23:51 起已观察到连续 MEDIA 帧，被统一 AES 解密规则拒绝。小米实际走 `RemoteMediaAudioProcessor → CarLifeAudioManager → PcmHoldHelper`；`AppRecorder` 不是这条通路的必经入口。现有 RSA/AES 顺序已与原厂一致，本轮没有增加特性或逆向发送 MD 请求。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- **20:26 更新：已打通单机 CarWith 出流。** 修复 2.0 鉴权、统计 protobuf 必填字段、加密命令解析和渠道准入时序后，探针两次各收到 40 秒可解码 H.264（1280×720，780 / 437 帧）；第二轮通过 9340 点击进入应用列表，画面变化已核对。两份流均通过 `ffmpeg` 完整解码。
- **APK 已独立出流。** 用户点击“自检”后，由普通应用 Intent 打开已导出的 `CarlifeAdbActivity`，无需电脑执行启动命令或端口转发。20:17 起首轮超过 40 秒；最新版强制结束 CarWith/CarLife 后重启，超过 100 秒、2041 帧。Pad 接收端及蓝牙辅助服务均关闭，MediaProjection 为 `null`。3 次严格冷启动和 10 次启停统计继续补齐。
- 当前手机端默认策略恢复为 `EXPORTED_ENTRY`，保留显式 `ATTACH_EXISTING`；界面要求先断开其他接收端。普通 Intent 可用仅在上述测试版本成立，不推断所有 HyperOS/CarWith 版本兼容。
- 下一步按用户指定，在 Test-HU 安装 DiPlay 0.2.21 验证无线 CarPlay；Pad 仿真不替代真实车机验收。详细证据和旧判断修正见 `docs/CARWITH-ENTRY-FINDINGS.md`。

以下为早期诊断记录；其中“ADB 入口必然 10 秒失败”和“握手不是第一阻塞”的判断已被本轮成功实验修正：

- 测试机为 `2509FPN0BC`，HyperOS `OS4.0.4.0.XPBCNXM`，CarWith `4.0.20-20260923`，百度 CarLife 小米组件 `8.8.4`。
- 七路端口 `7240/8240/9240/9241/9242/9340/9440` 由 CarWith/CarLife 监听，mcarplay 已能作为客户端连接。严格签名鉴权、AES 交换和视频解析已有实现及单测覆盖，但当前 ADB 入口下未走到 `MD_AUTH_RESPONSE`，实机端到端仍未验证。
- **CarLife 握手不是当前第一阻塞。** 最新一次已确认设备处于解锁、亮屏状态，但 CarWith 自己宣告投屏失败：

```text
10:09:13.891 CarlinkSM sends MSG_CASTCONTROLLER_CAST_FAILURE delayMillis:10000
10:09:13.905 CastingActivity onCreate; 10:09:13.978 onDestroy
10:09:23.906 timeout processed
10:09:23.918 CastingActivity mode=9, "Casting fail:false"
10:09:25.986 onStop mCarlifeAdbActivityReOpen=false
10:09:26.007 completeDisconnect
```

- 从 `CarlifeAdbActivity` 启动后，10:12:56 七路 TCP 已连接，mcarplay 发出协议版本、前台、设备和鉴权消息；10:13:09 连接被 CarWith 重置。期间没有 `MD_AUTH_RESPONSE`、特性协商、RSA/AES 或视频初始化。七路连接只是传输层证据，不能视为投屏成功。
- `CarlifeAdbActivity` 是当前可见的导出入口，但会触发上述合成投屏生命周期；正常的 `CastingActivity` 和 `CarLifeConnectActivity` 不导出。CarWith 的 `CarlifeConnService` 只接受匹配的 CarLife UID/包，mcarplay 不能冒充系统 UID。
- 真实 CarWith 视频依赖 CarWith 的虚拟显示、`prepareCast()` 和编码器 Surface。只启动 CarLife 权限页或连接端口，不足以产生媒体。
- OcarPlay 的经验只证明“本机 CarLife 七通道 → CarPlay 桥接”这个结构可行；它启动的是 OPPO 原生 Car+，且对 OPPO 包和签名有硬编码检查，不能直接用于小米。其日志也没有把通道连接等同于鉴权或媒体成功。
- 10:27 复查：CarWith 导出的设置页可进入 `CarLife连接 → 无线连接 → 热点连接`，当前设备提示“未连接任何车机蓝牙”，七口均未监听。`--attach` 探针在建立转发前返回码 `3`；无 H.264。入口与设备证据见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- 10:48 使用 Android Pad `Test-HU` 模拟车机：Pad 上 `dev.h3bridge.hu` 的 CarLife 接收端 SDK 已启动，但反复连接小米的蓝牙串口失败。debug 专用 `BtAnchorService` 在两机之间建立真实 RFCOMM 链路后，手机已显示 Pad 的经典蓝牙 ACL 连接；此时仍未观察到七口或视频。该辅助链路只用于排查模拟环境，不计入阶段 0A 的无 ADB 验收或实车兼容性证据。
- 10:55 Pad 通过 CarWith 公开的 WLAN 直连流程成功连接：七路通道均已与 Pad 建立 TCP 连接，CarWith 创建 1280×720 虚拟显示，Pad 解码并显示真实 CarWith 画面。150 秒内解码帧数从 71 增至 3077，丢帧/解码错误为 0。阶段 0A 已有一次成功的仿真证据，但 3 次冷启动的验收尚未完成。CarLife 服务对同名通道的第二个连接会重置整个会话，故不能在 Pad 投屏时直接运行 `--attach`；阶段 0B 的 mcarplay 自行出流仍未通过。脱敏证据见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- APK 默认改为附着已有 CarWith 会话；首页“设置”打开 CarWith 的导出设置页，“自检”等待已有七口，不再自动请求会 10 秒超时的 ADB 入口。正式链路在首帧前保留手机可见，日志只称“等待已有会话”。此改动已构建和通过本地测试，尚未在真实 CarLife 车机上验收。
- 19:22 重新核对哈希匹配的 APK/JADX 结果：`SdpBluetoothUtil`、UUID `9f03b326-5d75-46f1-9a39-b71f144d1d97`、`_EasyConn._tcp.local.` 和 10930 属于亿连路径；其客户端主动连接 HU。百度 CarLife 的 `BluetoothClient.ListenThread` 则监听 SPP/SPP_PLUS，且启动受 `isCarLifeApp()` 等条件约束。两条路径必须分别验证；原先将 EasyConn 发现链视作 CarLife 前置的判断撤回。
- 首页现已接入“副机 HU 模拟”前台服务：真实 SDP 监听、Wi-Fi Direct group owner、P2P 身份、JmDNS 发布和 10930 应答共用一条状态链。纯协议、身份/组就绪和 EasyConn 帧已有 JVM 单测。该入口要求另一台设备扮演 HU；同一部手机的蓝牙适配器不能作为自己的 RFCOMM 对端，因此它不是单机 CarWith 直连方案，也不代表 CarLife 视频或 CarPlay 已出流。

**历史状态（2026-10-31）：mcarplay 已能独立取得 CarWith 视频/音频，并在 WinPlay/DiPlay 及本轮艾瑞泽 8 实车显示。实车环境、两张用户实拍、长时媒体和锁屏后直接重连均已记录；`v0.1.3` 正式版按这一手动连接范围发布，2026-11-04 的 `v0.1.4` 正式版沿用同一已验证实车范围。锁屏保持连接、异常断开清理、完整冷启动与更完整的方向盘控制转入后续版本。**

## 运行路径与安全边界

```text
mcarplay 界面 / 受支持的用户入口
  → CarWith 建立虚拟显示与编码器
  → 本机七路 CarLife 通道
  → mcarplay 严格鉴权、解密、解析 H.264/PCM
  → 蓝牙 iAP2 + Wi-Fi/AirPlay + HID
  → 无线 CarPlay 车机
```

当前实现仍是“CarWith 内容源 → CarPlay 发送端”的单一路径；目标分层架构、R/C 双轨和
未来内容源扩展见[上文](#长期目标与架构)及
[docs/ARCHITECTURE-REFACTOR.md](docs/ARCHITECTURE-REFACTOR.md)。发送端协议、
生命周期和兼容层不依赖 CarWith 的内部实现。

不得通过启动未导出 Activity、伪造 UID/包名、绕过锁屏、注入系统授权、跳过协议校验或伪造握手成功来推进验收。当前原厂 2.0 证明使用绑定设备字段及本次随机 nonce 的 MD5 摘要，并非 RSA 身份签名；旧版 RSA 校验保留为独立兼容路径，不因 2.0 校验失败而降级。RSA/AES 媒体交换每次生成新密钥，AES-ECB/PKCS#5 仅用于本次会话。

> 以下阶段 0A–4 是项目早期形成的验收记录，保留用于回归与证据追溯；未完成项以上文
> 当前基线、R/C 双轨表及 Issue #164 为准。

## 阶段 0A：建立受支持的 CarWith 投屏生命周期

**目标：** 找到普通应用或用户操作可以合法触发的 CarWith 投屏流程，并证明它会建立虚拟显示和编码器 Surface。

**实施：**

1. 枚举 CarWith/CarLife 的导出组件、Intent 参数和用户可达设置页，区分“CarLife 服务启动”“CarWith 车载投屏”“ADB 调试入口”三种状态。
2. 只测试受支持的用户流程，例如 CarWith 设置/投屏入口、蓝牙配对流程或真实车机触发；ADB 仅用于观察，不作为最终依赖。
3. 将 APK 启动策略抽象为“用户触发”“观察并附着到已有会话”“诊断入口”三类。诊断工具已有 `--attach`，附着前检查七口监听，不自行启动 CarWith。
4. 补充时序日志：入口请求、CarWith 进程/服务存活、七口监听、`CastingActivity` 状态、虚拟显示创建、`prepareCast`、编码器 Surface、失败回调和会话断开。只记录脱敏状态，不记录密钥、签名原文或配对材料。
5. 删除任何以“端口已连接”“Activity 已启动”推导投屏成功的文案。计时观察至少 35 秒，覆盖当前的 10 秒失败点。

**验收：**

- 在解锁、亮屏、未授权特殊系统权限的测试机上，使用普通应用可触发的受支持流程，35 秒内不再出现 `MSG_CASTCONTROLLER_CAST_FAILURE delayMillis:10000`。
- CarWith 的投屏会话保持活动，虚拟显示和编码器 Surface 已建立；七口会话不因 10 秒超时被重置。
- 连续冷启动 3 次，至少 2 次完整进入活动状态；失败时保留可定位的脱敏时间线和明确错误。
- 全程没有直接启动未导出 Activity、伪造 UID/包名、root 或系统权限绕过。

**停止条件：** 若公开入口和普通用户流程都无法建立投屏，且唯一可行方式是系统权限、未导出组件或冒充 CarLife，则阶段 0A 失败。此时停止集成，不以录屏或旧启动器冒充 CarWith。

## 阶段 0B：取得真实 8240 媒体流

**目标：** 证明 CarWith 在稳定投屏状态下确实向本机 8240 输出经鉴权加密的 H.264，并能被 mcarplay 解析。

**实施：**

1. 使用 `tools/carlife_probe.py --attach` 连接由受支持流程启动的会话；探针已使用临时转发端口并只清理自己建立的七口连接。
2. 在隔离环境安装依赖并保留原始 H.264、脱敏日志和统计：

```bash
python3 -m venv .venv
.venv/bin/pip install cryptography
.venv/bin/python tools/carlife_probe.py 192.0.2.10:37123 \
  --attach --seconds 35 --full --video \
  --save-h264 /tmp/mcarplay-carwith.h264
```

3. 核对真实顺序：协议匹配后发送完整统计消息；收到 `MD_INFO` 后发送 HU 信息及 2.0 挑战。特性请求可能先到，需等手机证明校验通过再响应；随后完成 `RSA → AES → ENCRYPT_READY`。4.x 的 `MD_AUTH_RESULT` 在加密就绪后到达，需解密、校验为通过并回 ACK，才允许视频初始化。任何证明、准入或填充错误均失败，不用准入结果反向阻塞必需的 RSA/AES 协商。
4. 用 `ffprobe`/`ffmpeg` 验证 SPS/PPS、IDR、普通帧、时间戳和解码结果；同时抓取 CarWith 页面变化作为对照，而不是用静态启动器截图代替。
5. 若 0A 已通过但仍无帧，依次定位：虚拟显示是否绑定编码器、Surface 是否有效、视频初始化是否到达、加密是否匹配、8240 是否被提前关闭。不得先猜协议并修改鉴权。

**验收：**

- 8240 收到可解码的 SPS/PPS、至少一个 IDR、连续非 IDR 帧，时间戳跨度不少于 30 秒。
- `ffprobe` 能识别 H.264 流，`ffmpeg -v error -i <file> -f null -` 无持续解码错误；画面内容随 CarWith 页面变化。
- 3 次受控运行中至少 2 次取得满足上述条件的流；日志无重复 `Configured state` 异常。
- `--full` 的成功只建立在原厂协议的手机证明校验、手机渠道准入和 AES 交换之后；零帧或仅心跳一律判定失败。

**停止条件：** 若 CarWith 仅允许系统 UID 读取视频，或编码器只能在不可获得的系统进程中建立，记录精确断点和证据后暂停项目，不以普通 MediaProjection 录屏替代。

## 阶段 1：把稳定链路集成进 APK

**实施：**

1. 首页自检及正式链路通过普通 Intent 打开 CarWith 已导出的兼容入口，前台服务保持连接；保留附着策略供受控诊断使用。继续补齐冷启动、反复启停及失败提示验收。
2. 把 0B 的已注册鉴权、AES 解密、视频统计和断线回收接入正式会话；探针与 APK 共用相同协议实现，避免两份逻辑漂移。
3. 状态至少区分：入口已请求、CarWith 存活、七口已连接、握手进行中、首个媒体字节、30 秒稳定观察、失败原因。
4. 增加单元测试覆盖启动策略、状态转换、重复连接、部分连接回滚和视频统计；保留并扩展现有 CarLife 测试。

**验收：**

- 安装 APK 后，用户只点击应用内按钮即可完成连接，不运行 `adb shell am`、`adb forward` 或 root 命令。
- 应用统计到真实 8240 帧，而不是只显示七口 TCP 成功。
- 连续启动/断开 10 次无端口占用、残留服务、崩溃或误报成功；3 次冷启动均可复现。
- 缺少 CarWith、版本不匹配、蓝牙/Wi-Fi 未就绪时显示可操作错误，并明确区分“未连接”和“未出流”。

### 阶段 1A：亿连发现诊断（辅助实验）

**目标：** 用第二台 Android 设备验证 CarWith 内亿连客户端的无线发现流程。此阶段独立于百度 CarLife 主线；通过 10930 不作为阶段 0B 的证据。

**实现边界：**

1. Pad 上的 `ExternalHuService` 提供亿连 RFCOMM 监听、P2P group owner、mDNS 与 10930 应答；小米上的亿连客户端作为对端。首页入口现标为“亿连发现诊断”。百度 CarLife 入口不使用这条链，不能据此推断同机 CarLife 媒体可读。
2. 只有从 `requestDeviceInfo`/`THIS_DEVICE_CHANGED` 取得真实身份，且 `WifiP2pGroup` 与 `WifiP2pInfo` 均确认本机是组主、SSID 与本机 P2P IPv4 接口完整时，才允许发布 SDP 公告；禁止用蓝牙名称、占位 MAC 或猜测 SSID 代替。
3. JmDNS 必须绑定 P2P IPv4，持有 `MulticastLock` 后发布 `_EasyConn._tcp.local.`；10930 只在同一 P2P 地址监听，只接受 `0x70000010`，返回 `0x70000011` 和字符串 `"true"`。
4. 首页/日志的“SDP、HU、P2P、mDNS、10930”是逐级证据，不得把任一前序状态显示为“CarPlay 已连接”。
5. 停止时必须注销 JmDNS、释放 `MulticastLock`、关闭 10930、关闭 RFCOMM、注销广播并按需移除 P2P 组。

**验收：**

- JVM 测试覆盖 SDP 帧、EasyConn 帧、实例名、TXT 字段、P2P 组就绪门槛和错误帧拒绝。
- 在至少一组已系统蓝牙配对的测试设备上，CarWith 能完成 `BUILD_NET_FINISH`；10930 收到真实请求后，mcarplay 日志记录 `accepted`，且可观察到 mDNS 记录与监听端口。
- 停止后 10930、RFCOMM、JmDNS 和 P2P 组均释放；再次启动可复现，且无端口占用或残留前台服务。
- 全流程不启动未导出 Activity、不伪造 UID/包名、不 root、不跳过签名校验。
- 真实 8240 媒体流仍须按阶段 0B 单独验收；本阶段通过不等于 CarPlay 实车可用。

#### 离线可靠性补强（2026-10-25）

- 已实现：P2P 身份持续轮询、身份/IP/SSID 变化重新发布、失去组主身份立即撤销公告；发布和回收在串行后台线程执行，过期回调不能恢复旧会话。
- 已实现：10930 每轮监听独立持有客户端，停止时关闭未完成请求并清空 `accepted`；更换绑定失败也关闭旧监听，最多同时处理 8 个客户端。
- 已实现：mDNS 部分启动失败按逆序回收注册对象和组播锁；P2P 仅移除本轮创建或正在创建的组，等待回调或 2 秒超时后再关闭通道，复用已有组时不主动移组。
- 离线测试覆盖：真实 loopback 请求、坏帧拒绝、占用端口失败、20 次连续重启、未完成请求回收，以及 P2P 就绪/变化/丢失、异步移组和 mDNS 故障回滚。单测使用临时端口，生产仍固定 10930。
- 待设备验收：亿连发现真实可达、冷启动稳定性，以及百度 CarLife 主线的真实 8240 视频；两条链分别记录结果。

#### Pad 回归与主线修正（2026-10-25 19:20–19:35）

- 最新 APK 已安装到解锁的 PA2353 / Android 14。修复权限回调仅检查本次请求结果的问题：仅补授 `NEARBY_WIFI_DEVICES`、蓝牙/通知已授权时，服务自动启动，已在 Pad 系统授权弹窗上复现并验证修复。
- Pad 确实建立 P2P group owner 和 `192.168.49.1`；公开 API 返回的本机 MAC 为隐私占位值，状态明确显示 `mac-redacted`，mDNS/10930 没有发布，未标记成功。
- 两次应用内停止均收到系统移组成功回调，P2P IPv4 和前台服务消失；该结果只覆盖 Pad 本轮建组/清理。

### 下一优先项：百度 CarLife 无线入口与 8240

1. 小米接入后记录系统、CarWith/CarLife 版本、当前会话和七口状态，先保留已有会话证据。
2. 从 CarWith 的公开设置进入百度 CarLife WLAN 直连；该用户流程内部以 `startType=4`、`carlife_wireless_type=Baidu_wlan` 启动服务。继续复用已有 Pad 接收端完成阶段 0A 的冷启动复测。
3. 核对小米 Mix 组件是否实际启动 SPP/SPP_PLUS。通用 CarLife SDK 中的监听受 `ConnectClient.startTcpListener()` 条件限制；没有设备监听证据前，不默认存在可连接的蓝牙串口，也不新增一个相同 UUID 的手机监听器来冒充原厂行为。
4. 在受控、单客户端条件下由 mcarplay 取得 8240 媒体；若需要实现副机 CarLife HU 建链，应依据百度的 8 字节命令帧及无线 protobuf 消息，独立实现，不能复用亿连的 16 字节 JSON 发现帧。

**验收仍按 0A/0B：** 原厂虚拟显示持续活动，mcarplay 自行收到并严格鉴权解密至少 30 秒可解码、随页面变化的 H.264。蓝牙配对、P2P 建组或亿连 10930 单项通过均不替代此门槛。

## 阶段 2：视频进入 CarPlay

**实施：**

1. 将 `CarLifeVideoParser` 的 Annex B 访问单元接入 `SessionController → VideoSender`，生成正确的 `avcC`、长度前缀和关键帧时序。
2. 优先直通协商分辨率；只有车机拒绝 profile/level、尺寸或裁剪时才启用 MediaCodec 解码/重编码，并记录决策依据。
3. 把车机 `forceKeyFrame` 映射到 CarLife 视频控制，处理断开、重连和首帧超时。

**验收：**

- 在至少一台真实无线 CarPlay 车机上显示实际 CarWith 页面；页面切换可见，导航、音乐等应用操作能反映到画面。
- 从第一个可显示关键帧到车机出现画面不超过 5 秒；连续 10 分钟无黑屏、停帧或非预期断连。
- 断开后重新连接能再次出画；记录车机型号、固件、分辨率、帧率、首帧耗时及是否重编码。

## 阶段 3：触控与音频

**触控实施：** 将 CarPlay HID 坐标映射到 CarWith 画布，经 9340 发送按下、移动、抬起；断线和退出必须释放触点。

**触控验收：** 5×5 网格点击误差不超过画布短边的 3%；连续 100 次点击/滑动无粘连；返回、导航和媒体控制可用。

**音频实施：** 解析 9240 媒体、9241 TTS、9242 语音通道的真实封装，统一为带时间戳 PCM 或可验证编码后接入 CarPlay 音频；保留导航提示优先级。未解析出真实样本前，不把 `AudioPlaybackCapture` 内录声称为 CarWith 原生音频。

**音频验收：** 音乐和导航提示均从车机扬声器播放；提示打断、恢复和音量变化正常；连续 10 分钟无明显卡顿、重复或失步。车机麦克风上行作为独立后续项。

## 阶段 4：发布门槛

2026-10-31 用户确认：不等非必须增强，先发布第一个正式版本。首版范围是已由实车、日志和
用户反馈共同支持的手动无线连接、音画触控、长时媒体与锁屏后直接重连；版本按 `v0.1.3`
非 prerelease 标签发布，中英更新说明明确适用设备与未覆盖场景，升级继续使用原有正式签名密钥。

2026-11-04 用户确认：WinPlay 台架回归通过后直接发布 `v0.1.4` 正式版，不等待 DiPlay、macplay 与两台实车复测；
更新说明写明这些未复测范围。

后续版本按以下顺序推进：

1. 锁屏不断连：区分自动息屏与手动锁屏，完成 Wi-Fi/网络、蓝牙和媒体生命周期修复，并以正式签名包覆盖锁屏、恢复和重连回归。
2. 上车自动连接：在更多冷启动与车机蓝牙状态下验证触发、去重、取消和失败恢复，不把本轮手动车机触发成功视为自动连接已实现。
3. 方向盘控制：补齐媒体键、焦点状态和按键映射矩阵，完成多轮换曲、暂停恢复、导航提示及电话打断回归。

进展（2026-10-31，仅代码与单测，未上车）：AirPlay `hidSendReport` 与 iAP2 0x6802 两条媒体键通路改为共用
按描述符展开（Array/位图）、按设备边沿判定（按住只触发一次，长按 1.5 秒连发）和同一出口（上一曲/下一曲交
CarWith 硬按键，其余交手机媒体会话）；补 0xCD 播放/暂停、0xB7 停止，0xB9 按 HID 规范改为随机播放并忽略。
锁屏方面先补只读观测：推流期间的息屏/亮屏/解锁/Doze 与锁屏、电池优化豁免状态写入日志和诊断时间线，
息屏期间结束的会话记录距息屏的毫秒数。同日 16:44 艾瑞泽 8 锁屏复现：CarWith 息屏后照常出帧，
未豁免电池优化的 mcarplay 在锁屏约 9 秒后整进程无输出、亮屏时全部套接字已被系统关闭，与 HyperOS 冻结断网一致；
连接前改为在未豁免时提示一次并打开系统豁免页（HyperOS 4 重定向到单应用省电策略），待「无限制」后锁屏复测验收。

进展（2026-12-07，PR #237 变基到含 #238 的 dev，仅代码与单测，未上车）：方向盘/中控物理键新增按车机身份隔离的
自助校准共享引擎，AirPlay `hidSendReport` 与 iAP2 0x6802 都可在不触发切歌的情况下学习按下/释放（脉冲键 0.8 秒
超时），支持位掩码、字节值和精确报文规则；多组件 StartHID 按 component id 隔离，Consumer 描述符支持 Report ID、
LogicalMin、UsageMin/Max、Push/Pop、嵌套集合与 4 字节扩展 Usage。对声明 Report ID 但发送无前缀报文的非规范
接收端，仅在 Consumer Report ID 唯一时回退；设置页以整行校准入口嵌入 #238 的分组卡片。校准规则按接收端身份摘要
持久化，未知身份只监测不保存。离线门禁：standard 单测 2432 个、remote 过滤单测 114 个，均 0 失败 / 0 跳过；
`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过。实车按键上报、保存和重连后回放仍未验证，
不构成任何车型兼容声明。

进展（2026-10-31 晚，仅代码与单测，未上车）：大众车机诊断报告显示蓝牙 iAP2 认证完成、车机经 WiFi 发出 ctrl 邀请，
但（首次 AirPlay 配对前）不回 0x5703/0x4301，旧实现因「无热点凭据」拆链。现改为收到邀请即不拆链、按手机当前 WiFi 接邀请；自动模式 SDP 闸门
不再跳过车载音频类别或曾成功建链的设备。详见 `docs/CARWITH-ENTRY-FINDINGS.md`，待同车复测。
同晚续测：帕萨特已能完成 AirPlay 配对、SETUP、RECORD 与持续推流（之后每轮自动拿到 `0x5703`），但车机解不了 CarWith
透传的 1920×1140 流（屏 1280×720）、点 CarPlay 图标发出的 `requestUI` 未做业务处理（只回 RTSP 200）、未等邀请抢先连入被拒。已补 `requestUI`
应答、新鲜邀请门槛与被拒后按邀请重连、解码失败时切换手机端转码；均为代码与单测，待同车复测出画与触控。
11-01 第九版复测：蓝牙 SDP 例外、无 `0x5703` 时接邀请、新鲜邀请门槛与 `requestUI` 应答均在车上生效；但 CarWith 输出与车机同为
1280×720 时车机仍持续要关键帧、无触控，判断仍未出画。已改为持续要帧即转码（不论尺寸），并在日志中记录 CarWith 码流特征与要帧时序，
待同车复测。
11-01 22:46 帕萨特首次出画并可触控（同尺寸 Baseline 透传，主屏 niceToHave 持有时）；回原车主界面后切不回 CarPlay，
根因是资源仲裁：手机始终宣称持有主屏。已改为按车机 modes/changeModes 如实上报归属、requestUI 时拿回，撤销同尺寸转码，
待同车复测「进入 → 回主界面 → 再进入」。
11-01 23:02 复测：车机以 userInitiated 持有主屏时，点图标后拿回主屏随即有触控、要帧停止（拿回生效）。同轮在手机上点「开启声音」
导致会话被车机 reset（主线程发 RTSP 抛异常、加密计数错位）；重连后主屏本就归手机、车机仍停在原车界面，点图标无效。
已改为音频补启走后台线程且主线程拒发 RTSP、点图标时主屏本就归手机则先报让出再拿回、邀请等待放宽到 9 s、mDNS 清缓存时重开发现；
待同车复测。
11-01 23:22 复测（含上述修改）：开场拿回主屏仍有效；回原车主界面后再点图标，先让出再拿回也无效，车机不出画也不要帧。
已改为拿回主屏后重发 VideoConfig 并给下一个 IDR 内联 SPS/PPS，并记录拿回 3 s 内的触控/要帧数，待同车复测。

异常断开/原厂 AirPlay 恢复仍作为稳定性问题持续验证。原始实拍发布使用时先整理其中的位置等个人信息。

- 将应用名、首页、日志目录和 README 统一为 mcarplay；移除会误导的 OPPO/Car+ 或“自动适配”文案。
- 启动时提示 CarWith/CarLife 版本、蓝牙、Wi-Fi 和所需权限；CarWith 主链路不得暗依赖 Shizuku。
- 补充上游 MIT 许可、第三方组件说明和隐私说明；保护签名密钥、配对数据和日志。
- 发布前在测试机完成 3 次冷启动、30 分钟导航/音乐/触控及断线重连；在真实车机完成相同验证并记录型号与固件。

## 诊断功能后续设备验收

1. 在小米上验证蓝牙关闭、附近设备权限拒绝、原厂组件不可用、配对/SETUP 失败时，界面提示与报告阶段、错误码一致。
2. 正常连接后核对 CarWith 输入、视频实际发送、PCM 输入及音频包计数，不能把写入计数视为接收端已显示或有声。
3. 关闭接收端、手动取消、重启应用后立即导出：区分故障、用户操作和未知中断，并保留最近上一进程证据。
4. 验证关闭“显示日志”后仍可导出，文件在 Download/mcarplay 可见、能分享；检查真实日志脱敏效果和导出耗时。
5. 将实际脱敏文件交给 `python3 tools/analyze_diagnostics.py <报告>`，确认摘要与手机/接收端观察一致；缺证据时补取接收端日志，不臆测根因。

## 验证、证据与完成定义

每次合入执行：

```bash
./gradlew spotlessCheck :app:testStandardDebugUnitTest \
  :app:lintStandardDebug :app:assembleStandardDebug \
  :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.*'
```

当前网络修复基线：455 项 JVM 测试、Spotless、standard debug lint 和 standard debug 构建通过，其中新增 6 项网络生命周期回归。按用户要求暂不安装修复 APK，设备恢复出画仍未验证。

前轮更新功能离线基线：449 项 JVM 测试（其中 37 项覆盖更新功能）、26 项 Python 测试全部通过；Spotless、standard debug/release lint、standard debug/release 和 remote debug 构建通过。更新专项覆盖标签/频道、可信地址、下载边界、哈希、取消/失败清理，以及包名/版本/签名拒绝；诊断专项覆盖脱敏、会话代际隔离、失败原因保留、媒体计数、历史滚动、导出事务清理，以及实际 TCP/UDP 回环中的观察回调异常隔离。该轮 Gradle 检查使用 `--offline`。测试 APK 为 `dist/mcarplay-debug.apk`，校验值在 `dist/mcarplay-debug.apk.sha256`；未在手机验证该 APK。前轮音乐稳定性观察来自构建 `94ae9756b71327a3cd991c4c9c007c41194a52e0d0acf4c29c8167c11d133dab`，不与后续离线结果合并计算稳定性。

验收证据统一记录：日期、手机型号与系统、CarWith/CarLife 版本、APK 与 H.264 的 SHA-256、完整命令、脱敏时序日志、`ffprobe` 结果和车机型号/固件。认证签名、AES 密钥、配对材料和个人日志不得入仓。

完成顺序为：

1. 0A 通过：受支持的 CarWith 投屏会话稳定建立。
2. 0B 通过：8240 取得连续 30 秒可解码 H.264。
3. 阶段 1–2 通过：应用内无 ADB 连接，CarPlay 实车看到 CarWith 画面。
4. 阶段 3–4 通过：触控、音频、稳定性、合规和发布材料齐全。

任何阶段失败时，先固定错误证据并更新本计划；不得跳过前序门槛、把端口连接当作媒体成功，或把未测车型写成已适配。
