# CarPlay 接收端兼容策略

更新：2026-12-02。本文件描述代码中的兼容设计与证据范围，不是设备支持清单。软件接收端冒烟、协议回放和 JVM 测试不等于真实车机验收。

项目长期目标是建立基于能力识别、有界探测、回退和本地记忆的自适应兼容体系。本文的
`ReceiverCompatibility.Policy` 与策略矩阵是当前可工作的迁移起点和兜底，不是最终架构；
目标结构见 [README「愿景与架构」](../README.zh-CN.md#愿景与架构) 和
[Issue #164](https://github.com/wangxso/mcarplay/issues/164)。在统一解析器落地前，任何
接收端例外仍只能在本文件的策略层登记，禁止散落到 Activity、Service 或媒体协议循环。

艾瑞泽 8 的固件/协议报告适用性、88 阶段检查点、合成回归与合并前实车矩阵见
[艾瑞泽 8 协议回归](ARRIZO8-PROTOCOL-REGRESSION.md)。本轮不扩大 CHERY 策略范围，不新增实车通过结论。
手机端在不同 Android / HyperOS 环境下的 SDP 生命周期、恢复回归和 AVD 检查见
[HyperOS 手机兼容记录](HYPEROS-PHONE-COMPATIBILITY.md)；本地公告恢复不等于车机已识别或媒体已连通。

## 根因优先与适用范围

所有兼容性问题都按“根因优先、能力驱动、行为驱动、接收端例外最后”处理。问题由某个车型或接收端首先报告，
本身不能证明根因属于该车型，也不能成为新增身份门控的理由。先定位公共协议实现、状态机、协商、资源生命周期或
媒体处理中的缺陷，再选择以下类别；每个修复在 Issue / PR 中必须明确标注一个主要类别及证据边界。

| 类别 | 判定标准 | 实施约束 |
| --- | --- | --- |
| **G0 公共缺陷** | 协议实现、状态转换、资源管理或媒体处理违反通用规则；接收端身份与根因无关 | 修复公共实现，不增加接收端身份条件；验证已知失败行为及正常行为 |
| **G1 能力驱动** | 行为由明确协商或声明的协议能力决定 | 以能力事实作条件；区分能力缺失、明确不支持与能力已声明，不能用品牌/型号代替能力判断 |
| **G2 行为驱动** | 行为由本轮连接中可观察、可复现的运行时事件或状态决定 | 使用本轮事实和明确状态门槛；不得把某一接收端的一次行为直接当作所有接收端的默认行为 |
| **G3 接收端专用例外** | 已有证据证明通用能力或行为规则无法安全处理，且该接收端存在可核验的特定差异 | 必须说明为何 G0/G1/G2 不足；只匹配已核验的身份/固件/协议画像，收窄到必要范围，并覆盖近似画像和未知身份 |

### 每项兼容修复的流程

1. **确认根因。** 将复现步骤、协议阶段、输入/输出和故障模式写清楚；相似故障现象不等于相同根因。记录结论的
   置信度、未验证部分及适用范围，不把单车型的未验证推断推广为全局行为。
2. **查找已有证据。** 搜索历史 GitHub Issues（包括已关闭问题）、本文件及其他兼容策略、协议回归测试和已有例外，
   查找其他接收端是否出现同类问题。Issue / PR 应注明检索范围、相关条目，以及为何同类现象共享或不共享根因；
   不能只按车型报告标题或症状相似度决定复用修复。
3. **先分类再编码。** 在 Issue / PR 中标注 G0、G1、G2 或 G3，并说明所依据的协议/运行时事实。新增 G3 前，
   明确解释为何协议能力、运行时行为或其他安全的通用条件不足以解决问题。所有接收端例外仍集中登记在本文策略层，
   不散落到 Activity、Service 或媒体协议循环。
4. **验证范围边界。** G0/G1/G2 必须增加跨接收端身份测试：未知接收端、至少一个其他品牌接收端，以及一个证明正常
   行为不受影响的负向用例。测试应证明决策取决于公共缺陷、声明能力或本轮行为，而非偶然的接收端身份。G3 应覆盖
   经核验的目标画像、身份/固件/能力不完整或近似但不匹配的画像、未知接收端，并确认例外不会外溢；另需覆盖目标
   行为的协议回归用例。
5. **分开适用与发布。** 修复算法可以适用于多个接收端，但发布策略可单独控制。在证据不足时，可用默认关闭的实验
   开关验证通用算法；开关应有明确的启用边界和回退方式，不能借实验结果直接把单设备结论设成全局默认。
6. **沉淀回归材料。** 每次修复都留下可重复的协议行为测试和故障模式记录，写明输入条件、预期事件/状态与验证边界；
   更新对应兼容记录，避免其他接收端复现同类根因时重新排查。新增或已有 G3 画像都应注明证据来源和仍缺少的实车
   验收，不把合成测试描述为车辆支持证据。
7. **复核已有例外。** 遇到同类新问题时先检查已有 G3 规则能否被能力/行为规则覆盖。证据充分且回归通过后，逐步
   泛化、合并或删除旧例外；不重复增加同类身份规则来遮盖公共缺陷。

每项兼容修复必须由独立 Reviewer 审查适用范围：是否存在不必要的车型/厂商/型号/固件限制，是否把未验证的单端
结论过度泛化，跨身份和负向测试是否足够，以及已有例外是否可以复用或收敛。评审意见应记录在对应 Issue / PR。

## 数据与决策分层

```mermaid
flowchart LR
    BT[蓝牙识别：身份、固件、EA、消息清单] --> EP[本轮端点事实快照]
    MDNS[mDNS：features、srcvers、地址] --> EP
    EP --> INFO[AirPlay：配对结果、info、音频与 HID 能力]
    INFO --> POLICY[ReceiverCompatibility 统一策略]
    POLICY --> PAIR[配对与降级]
    POLICY --> BTLOSS[蓝牙断开与网络交接]
    POLICY --> MEMORY[本接收端兼容记忆]
    INFO --> MEDIA[视频、音频与输入协议适配器]
```

1. **接收端事实**：沿用 `ReceiverProfile.Signals`，扩展固件与 EA 协议。每个 `CarPlayEndpoint` 携带本条蓝牙会话的快照，包含晚到的 `0x4301` 和无凭据合成端点。mDNS 只补充已有端点，不能丢掉蓝牙身份；仅能力变化时更新策略，不关闭正在使用的 TCP。
2. **兼容策略**：`compat/ReceiverCompatibility.kt` 统一解析配对方式、蓝牙角色、断蓝牙恢复许可、真实蓝牙身份要求和记忆作用域。判定是纯函数，无进程级“上一个接收端”缓存。
3. **本轮状态**：视频是否运行、RECORD 是否成功、网络 iAP 认证是否完成独立输入。接收端自报支持某能力，不代表本轮已经完成该步骤。客户端关闭时撤回运行状态，旧虚拟链路回调不能完成新链路的认证。

每条控制连接先做初始 SETUP，再发一次 RECORD 激活会话，随后协商各条流。动态添加音频或重建主屏复用已启动的会话。
RECORD 超时或被拒后，本条连接结束，下次连接重新启动。

协议事实优先于名称和版本先验。features 缺失与明确的零位图不同；缺失时探测配对，不能据此判定只支持明文。接收端名称可修改，软件例外需要同时匹配 EA 标识及已核对的固件画像。

## 当前策略矩阵

| 接收端信号 | 配对 | 蓝牙生命周期 | 例外与约束 |
| --- | --- | --- | --- |
| WinPlay，型号 WinPlay、制造商 Roylyl、EA `io.github.roylyl.winplay`、固件 `1.2.4` 或 `1.2.5` | 由 features 决定；SETUP 前检查真实蓝牙身份 | RECORD 和网络 iAP 认证完成后，首帧前也可保留网络会话 | 禁止借用 DiPlay 的断蓝牙重试；占位 deviceID 直接给出明确日志；CarWith `0x18052` 的 `DISABLE_RESOLUTION_OPTION=1` 属所有接收端共用的尺寸协商，不按接收端开关（见「媒体能力与记忆」） |
| DiPlay，固定名称、EA `com.shilapi.xcertplay`、自报固件 `0.1.0` | 由 features 与配对应答决定 | bring-up 期间保留蓝牙；视频运行后由网络通道判断会话结束 | 仅该已识别软件画像允许原有断蓝牙恢复；403、未连通 RTSP、已配对成功仍禁止该恢复 |
| DELPHI/AUDI 且双消息清单稀疏的既有 MIB3 画像 | 由 features 与配对应答决定 | 保留原有链路协商与资源重申；不主动断蓝牙重试 | 链路代际沿用现有证据判据；不能从该画像推断车型已支持 |
| CarLetter，`manufacturer=CarLetter` 且 AirPlay `srcvers=475.8.2`（issue #223 的 MRKOO 后装盒） | 由 features 与配对应答决定 | 不改变通用保留/停止规则 | G3：跳过 type-130；控制通道只被动等待车机 marker，不先发 classic MIB3 detect（后者已是所有未核验 EVENT_LINK 的 G0 默认）。仅匹配厂商与栈版本，近似版本、改名和未知厂商不套用。2026-12-05 同画像实车两轮无重启，`1200×1672` 画面、触控和日夜模式正常；音频仍因接收端输出位图为 0 而无声 |
| 明确未声明 HomeKit 配对能力的旧接收端 | `et=NONE` 起步；SETUP 不接受时仍可尝试加密升级 | 不主动执行软件接收端的危险恢复 | 使用原有明文事件与 AES-CTR 屏幕流路径 |
| 未知接收端、缺失信息或未核对的软件固件 | 优先探测配对；普通失败不降级明文 | bring-up 期间保留保守停止语义，视频运行时保护网络流 | 不套用其他接收端的断蓝牙例外，不共享 unknown 兼容记忆 |

所有接收端只要视频发送端正在运行，单个蓝牙 ACL/RFCOMM 断开都不能直接清理网络媒体。`CarPlayService` 的 ACL 自动收尾与 `SessionController.onSenderLinkClosed()` 的 RFCOMM 关闭共用相同决策。未启动视频、也未完成已知软件接收端网络交接时，仍按原路径取消失败轮次。

### 事件通道 iAP2 探测

屏幕流 SETUP 成功后，classic MIB3 和手动奔驰 MB_E 预设仍主动经控制通道发送一次 classic MIB3 detect；其余接收端只等待车机自己在事件通道发 marker。第一枚 marker 立即回应，主动 detect 后继续用两枚 marker 阈值过滤探测重复。

这是 G0 公共修复：旧实现把所有加密、非 type-130 会话都当成 MIB3，先发一条 `POST /command`。issue #223 的 CarLetter 接收端在发出该未请求命令的轮次里，未收到首帧便复位所有 socket 和模块；但报告没有隔离 detect、type-130 与其它会话步骤的因果，不能断言该命令是唯一或直接原因。新默认改为“不替未核验接收端发起探测”，Honda HFT 的被动 marker 升级路径保留，因此不需要把“未声明主动探测”误写成“不支持事件链路”。目标设备 2026-12-05 实车两轮仍没有发 marker，但在不发 detect/type-130 时连续出画、触控正常，确认这条事件链路不是视频和触控的前置条件；被动等待的价值是避免未请求写入，不是建立视频流所必需。

WinPlay 的“网络交接完成”必须同时满足 RECORD 成功和网络 iAP 认证完成，仅 TCP 接通、配对成功或创建发送器均不足以证明。视频已启动但 CarWith 首帧尚未到达也受媒体路径保护；后续失败由已有 CarLife、媒体与 TCP 存活检查收尾。

## 配对失败不能互相套用

- 已拿到配对密钥：无需任何失败兜底。
- 配对返回 403：不执行断蓝牙恢复、不降级明文。403 可能对应原厂就绪/信任状态，也可能对应软件接收端设备过滤，需要结合阶段和接收端日志判断。
- 超时、连接复位或普通失败：不据此推断明文能力。未知接收端禁止主动断蓝牙重试。
- 明确能力声明不支持配对，或配对端点明确返回不支持：允许明文路径。
- DiPlay 的恢复只作用于其已识别画像和本轮已连通 RTSP 的情形；恢复许可不意味着允许明文降级，两项决策独立。

## 媒体能力与记忆

- **音频**：继续从 `/info` 的 `(type, audioType, audioOutputFormats)` 生成 AAC-LC/PCM 候选，按各自采样率与延迟协商。没有清单时保留协议基线探测；明确空清单、只有不支持的编码或只有通话档位时仅推视频，不强塞 PCM 媒体流。
- **视频**：当前输入固定为 CarWith H.264，首帧由 IDR、SPS/PPS 门控，实际尺寸来自 SPS。接收端窗口、请求尺寸与实际视频尺寸分开记录；本层不能承诺接收端任意分辨率、HEVC 或高帧率。取得合法 `/info displays[0]` 几何时，若源画面比车机流宽超过 10%，首个源帧会自动切换手机端转码（如 1920×720 → 1280×720）；比例接近的 1920×1140 → 1280×720 仍先尝试透传。自动宽高比转码受 `ReceiverCompatibility.Policy` 门控：手动「通用」预设关闭，WinPlay/DiPlay 等软件接收端也排除（它们可自行缩放画面）。
- **CarWith 尺寸协商**：自动判定对所有接收端开启 `preferVehicleResolution`；是否真正在 `0x18052` 追加 `DISABLE_RESOLUTION_OPTION=1` 由 `carlife/CarWithVideoNegotiation` 按本轮 `/info displays[0]` 的合法几何统一决定（手机端兜底的 1080×2320 不算车机几何，不会触发）。取得合法几何时按车机尺寸精确请求，长边可超过默认 1920 上限（如 2560×1200），但仍受维度/像素安全边界约束；几何缺失或非法时回退 1920 长边请求且不声明该 key。手动「通用」（`GENERIC`）预设显式关闭该策略，作为回退出口。实际是否按车机尺寸编码仍以 `0x10008`/SPS 为准。
- **输入**：继续按 HID 描述符、Usage 和报告结构解析触摸、旋钮与媒体键。触摸坐标优先使用描述符声明的 X/Y Logical Minimum/Maximum，而不是 `/info displays[0]`；两者可以不同（例如视频表面 1280×720、物理数字化仪 1920×720）。描述符缺失或范围无效时才回退 `displays[0]`。不因名称相似套用另一款接收端的布局。
- **记忆隔离**：音频记忆键包含接收端实例标识（端点公钥/设备标识）、型号、制造商、固件、AirPlay 栈版本、features、EA 标识与音频能力指纹。持久化仅保存摘要；没有稳定实例和身份时不读写持久化记忆。切换接收端、固件或能力变化不会沿用旧档位结论。
- **用户兜底开关**（默认关，`compat/CompatibilityPrefs`，界面在「车机设置 → 显示」）：「配对失败后尝试明文」在已连上 RTSP 的普通配对失败后恢复明文降级，403 与未连通 RTSP 仍禁止，且不影响断蓝牙重试许可；「音频格式未声明时仍尝试」在清单为空或无可用媒体格式时恢复协议基线与非媒体 PCM 档；「实验：源画面尺寸不符时直接转码」（`compat.transcode-on-geometry-mismatch`）在本轮取得合法 `/info displays[0]` 几何且 CarWith 首个 SPS 尺寸仍与车机流尺寸不符时，不等待 `forceKeyFrame` 风暴即启动手机端转码（手动「通用」预设显式关闭）。三者均为用户按需排查开关，不改变默认策略矩阵。
- **定点恢复**：用户选择开启声音而旧记忆已禁用音频时，仅复位当前作用域；不清除其他接收端的记录。

`COMPAT:` 日志与连接时间线只写固定的家族、策略和规则编号，不增加原始 SSID、MAC、序列号或配对材料。策略识别与实际验证分开记录，命中一条规则不代表视频、声音、触控均已验收。

## 例外证据与版本边界

- WinPlay 1.2.5 发布构建（main [`13ccb04`](https://github.com/Roylyl/WinPlay/commit/13ccb0431b61679425767c3974fd92189c510969)）的[身份声明](https://github.com/Roylyl/WinPlay/blob/13ccb0431b61679425767c3974fd92189c510969/src/engine/iap.ts#L53)自报固件 `1.2.5`，[设备过滤](https://github.com/Roylyl/WinPlay/blob/13ccb0431b61679425767c3974fd92189c510969/src/engine/run.ts#L80)、[SETUP 403](https://github.com/Roylyl/WinPlay/blob/13ccb0431b61679425767c3974fd92189c510969/src/engine/protocol/cpStack.ts#L708)与[网络认证后释放蓝牙](https://github.com/Roylyl/WinPlay/blob/13ccb0431b61679425767c3974fd92189c510969/src/engine/run.ts#L99)与 1.2.4 相同；2026-10-27 实机断开、断网、重连对照见 `CARWITH-ENTRY-FINDINGS.md`。注意 `V1.2.5` 标签指向的提交仍自报 `1.2.4`，按该标签构建的版本会命中 1.2.4 规则。
- WinPlay V1.2.4 的[身份声明](https://github.com/Roylyl/WinPlay/blob/V1.2.4/src/engine/iap.ts#L46-L51)、[设备过滤](https://github.com/Roylyl/WinPlay/blob/V1.2.4/src/engine/run.ts#L64)、[网络认证后释放蓝牙](https://github.com/Roylyl/WinPlay/blob/V1.2.4/src/engine/run.ts#L81-L93)，以及 2026-10-27 用户关闭自动连接后的对照，见 `CARWITH-ENTRY-FINDINGS.md`。
- DiPlay v0.2.21 的[识别配置](https://github.com/shihabal3amri/DiPlay/blob/v0.2.21/common/src/main/java/com/shilapi/xcertplay/CarPlayHostActivity.kt#L194-L206)自报固件 `0.1.0`，实际型号与制造商可配置。该字段不能代表应用发行版本；规则编号因此使用 wire-0.1.0，不把所有 DiPlay 发布版本标为已验证。
- MIB3、旧协议、HFT 的现有判据来自仓库协议记录与回放。当前 CarWith 桥接版本的实车覆盖仍须按 `AGENTS.md` 补齐独立设备证据。
- CarLetter 475.8.2 的 G3 来自 issue #223：Xiaomi 18 Pro Max / HyperOS 4.0.31.0 / Android 17。修复前 mcarplay 0.1.7 的 Generic 轮在 10:10:07.611 发出 detect，CSeq=9 `POST /command` 与 CSeq=11 type-130 SETUP 随后失败；手动 CHERY 轮跳过 type-130，detect 后约 299 ms 控制通道仍关闭。修复后 2026-12-05 使用提交 `1543164` 的 debug APK 复测两轮：报告 `16e7bbfc…` 的 APK SHA 与附件一致，734 s / 10,405 帧与 105 s / 1,262 帧均无重启，`1200×1672` 画面、触控、日夜模式正常；两轮都没发 marker，仍未单独隔离 type-130，因此例外边界保持不变，但该固件画像的视频/触控/无重启已获实车证据。音频无声（接收端输出位图为 0）和替代视频源另列，不计入本修复。

新增例外时，先补脱敏事实、版本范围和失败阶段，再在唯一策略文件登记并加入跨接收端回归。至少检查：未知身份、改名、版本变化、403、普通超时、首帧前后、旧回调、切换目标和记忆隔离。禁止在 Activity、Service 或音视频协议循环里新增零散品牌判断。

## 本轮离线验证范围

回归包含策略矩阵、真实 TCP 视频在 ACL 事件后的持续传输、ACL/RFCOMM 共用交接判断、蓝牙身份随初始/晚到端点传递、mDNS 仅更新能力时不关闭控制连接，以及 AAC/PCM/明确无可用音频能力的选择。构建与测试不替代 WinPlay、DiPlay 或真实车机上的完整音画触控和长时复测。

2026-10-27：493 项 JVM 测试通过（0 失败、0 跳过），`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 均通过；使用仓库完整 standard debug 检查命令离线验证。
2026-11-18：`v0.1.7-test.3` 的 WinPlay 1.2.4 台架 A/B 通过：加入 `DISABLE_RESOLUTION_OPTION=1` 后 CarWith 从 1280×720 改为返回 1624×1278，画面、触控、声音均正常。同一构建在奔驰 `MB_E-P-4 / 480.7.4` 实车上已确认 1624×1278、542 帧、0 丢帧，但车机仍无画面；隧道 20B 挑战静默 6 s 后才换 32B，突发后 43 s 无 `StartHID`/订阅。`v0.1.7-test.4` 是“手动奔驰预设固定 32B + MIB3 认证后补发空 `0x5702`”的组合实验，不能单独归因，也不构成兼容声明。详见 `CARWITH-ENTRY-FINDINGS.md`。
2026-11-19：`v0.1.7-test.4` 实车已证明 32B 蓝牙/隧道认证、空 `0x5702`、`0x6800`/`0x5000`/`0x4157`/`0x4154`/`0x4170` 往返和 1995 帧长会话均成立，但车机仍无画面。同轮发现早到 `0x4301` 在 StartHID 等待窗口内被旧实现丢弃，随后才弹热点确认并回退网关；`v0.1.7-test.5` 仅改为暂存并消费该帧，仍不构成兼容声明，详见 `CARWITH-ENTRY-FINDINGS.md`。
2026-11-18：新增 `preferVehicleResolution` 策略与 `DISABLE_RESOLUTION_OPTION` 单元覆盖；standard 单测 1250 个、remote bridge 单测 25 个，均 0 失败，`spotlessCheck`、debug/release lint 与 `assembleStandardDebug` 通过。WinPlay 台架复测边界见 `CARWITH-ENTRY-FINDINGS.md`。
2026-11-25：`preferVehicleResolution` 改为所有接收端自动开启，`0x18052` 是否声明 `DISABLE_RESOLUTION_OPTION=1` 及请求尺寸统一由 `CarWithVideoNegotiation` 按 `/info displays[0]` 几何决定（含 2560×1200 等超过 1920 长边的精确请求）。仅离线验证：standard 单测 1746 个、remote bridge 单测 25 个，均 0 失败，`spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug` 通过；未做超 1920 实车复测，车机实际采纳尺寸仍以 `0x10008`/SPS 为准。
2026-11-28：新增默认关闭的用户实验开关 `compat.transcode-on-geometry-mismatch`（「实验：源画面尺寸不符时直接转码」，手动「通用」预设显式关闭）。仅离线验证：standard 单测 1977 个、remote bridge 单测 25 个，均 0 失败，`spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug` 通过；未做实车复测。
2026-11-28：根据奇瑞 `1280×720`/`1920×720` 报告，新增 HID 描述符逻辑坐标范围映射与源画面明显更宽时自动转码。仅离线验证：standard 单测 2005 个、remote bridge 单测 25 个，均 0 失败，`spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug` 通过；未做实车复测。
2026-12-05：issue #223 将事件通道控制探测改为“只对已核验画像主动 detect，其余等待车机 marker”，并登记 CarLetter 475.8.2 的 type-130 G3 例外。离线门禁：standard 单测 2333 个、remote 单测 114 个，均 0 失败 / 0 跳过，`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过；独立 Claude reviewer 复核后无 P0–P2。同日 MRKOO 实车两轮通过：报告 APK SHA 与本构建一致，734 s / 10,405 帧与 105 s / 1,262 帧无重启，`1200×1672` 画面、触控、日夜模式正常；接收端仍无 marker。音频仍无声，属于单独的原车蓝牙路由问题。
