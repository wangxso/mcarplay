# CarPlay 接收端兼容策略

更新：2026-12-24。本文件描述代码中的兼容设计与证据范围，不是设备支持清单。软件接收端冒烟、协议回放和 JVM 测试不等于真实车机验收。

逐接收端实例、固件、候选 SHA、手机系统和场景的画面/声音/触控/重连结果、证据层级、反例与复核期限，
统一见 [`VEHICLE-COVERAGE.md` 的「接收端兼容证据知识库」](VEHICLE-COVERAGE.md#接收端兼容证据知识库)
（当前快照 `KB-2026-12-17`，结构化键与查询见 `receiver_evidence_index` 自检）。
下方 C3-G A/M/P 台账只登记规则命中和适用范围；规则命中不是设备通过，设备结果也不能反向扩大规则谓词。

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

### 宝马 iDrive 8 蓝牙回连（G3，手动实验）

已分析的 iDrive 8 MGU21 固件只缓存手机蓝牙 SDP 服务列表中的前 20 个去重 UUID。手机公告的服务较多时，
iAP2 与 CarPlay UUID 可能落在缓存之外，导致车机重启后不发起蓝牙回连。该缓存上限未通过连接能力声明，
而且故障发生时没有可用于识别车机的入站链路。项目中此前的 SDP 记录关注手机端监听注册、恢复或回连时序，
这些现象与车机截断已缓存列表的证据不同。

用户在主页手动选择「宝马 iDrive 8」和具体目标车机后，只有本次手动连接确认且 Shizuku 就绪时，才在新注册的
SDP 监听上调整槽位。执行期间核对目标蓝牙地址和监听实例。跳过、自动连接、设备探测和监听自动恢复沿用正常路径。
SDP 策略以用户手动选择的车型为依据。视频就绪后接管主屏、复用蓝牙热点配置、固定 32 字节 MFi 挑战仍匹配
实车观察到的 `BMW Group / MGU-44` 上报组合。视频管线就绪后只主动声明一次主屏，且由独立的 MGU-44
画像门控；其他 BMW 世代和未知接收端沿用既有资源仲裁。证据与实车范围见
[车型记录](CARWITH-ENTRY-FINDINGS.md#2026-12-08-bmw-idrive-8-sdp-回连)与 [PR #241](https://github.com/wangxso/mcarplay/pull/241)。

车机 `0x5703` 热点凭据保存在应用私有偏好中，并按当前选定车机的蓝牙绑定隔离。条目在新凭据覆盖、显式清除或
应用数据移除前保留；日志与支持报告不包含密码。进程重启后，只会在所选且已配对车机的蓝牙连接期间恢复凭据，
并仍要求本轮新鲜的 Control 邀请才能启动车载 AirPlay。保存的凭据本身不代表本轮 iAP2 已认证。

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
- 已保存的配对标识变化（G0，#245）：`pair-verify` M2 必须通过原长期公钥的签名验证，才在新 TCP 上尝试一次
  `pair-setup`。已保存配对收到 TLV `Authentication` 时也走同一恢复路径。只有 `pair-setup` 返回原公钥且新的
  `pair-verify` 完成才替换配对记录。签名不符或恢复未完成时，保留记录并结束本轮加密配对。车机重置并更换公钥后，
  用户可在应用前台确认清除该车机的本地配对，随后重新连接。
- 配对返回 403：不执行断蓝牙恢复、不降级明文。403 可能对应原厂就绪/信任状态，也可能对应软件接收端设备过滤，需要结合阶段和接收端日志判断。
- 超时、连接复位或普通失败：不据此推断明文能力。未知接收端禁止主动断蓝牙重试。
- 明确能力声明不支持配对，或配对端点明确返回不支持：允许明文路径。
- DiPlay 的恢复只作用于其已识别画像和本轮已连通 RTSP 的情形；恢复许可不意味着允许明文降级，两项决策独立。

## 媒体能力与记忆

- **音频**：继续从 `/info` 的 `(type, audioType, audioOutputFormats)` 生成 AAC-LC/PCM 候选，按各自采样率与延迟协商。没有清单时保留协议基线探测；明确空清单、只有不支持的编码或只有通话档位时仅推视频，不强塞 PCM 媒体流。会话 SETUP 的 `mainBuffered`（type 103）提议由发送端实现门控：本端只有 UDP type 100/102 实时音频时一律不提议，避免接收端启用一条本端发不出数据的通道；该门控不影响上述候选、动态补启或视频能力集（见 A31）。
- **视频**：当前输入固定为 CarWith H.264，首帧由 IDR、SPS/PPS 门控，实际尺寸来自 SPS。接收端窗口、请求尺寸与实际视频尺寸分开记录；本层不能承诺接收端任意分辨率、HEVC 或高帧率。取得合法 `/info displays[0]` 几何时，若源画面比车机流宽超过 10%，首个源帧会自动切换手机端转码（如 1920×720 → 1280×720）；比例接近的 1920×1140 → 1280×720 仍先尝试透传。自动宽高比转码受 `ReceiverCompatibility.Policy` 门控：手动「通用」预设关闭，WinPlay/DiPlay 等软件接收端也排除（它们可自行缩放画面）。
- **CarWith 尺寸协商**：自动判定对所有接收端开启 `preferVehicleResolution`；是否真正在 `0x18052` 追加 `DISABLE_RESOLUTION_OPTION=1` 由 `carlife/CarWithVideoNegotiation` 按本轮 `/info displays[0]` 的合法几何统一决定（手机端兜底的 1080×2320 不算车机几何，不会触发）。取得合法几何时按车机尺寸精确请求，长边可超过默认 1920 上限（如 2560×1200），但仍受维度/像素安全边界约束；几何缺失或非法时回退 1920 长边请求且不声明该 key。手动「通用」（`GENERIC`）预设显式关闭该策略，作为回退出口。实际是否按车机尺寸编码仍以 `0x10008`/SPS 为准。
- **宽屏源画布**按手动预设、已登记的显示策略、物理比例推导的顺序判断。奇瑞 #149 仍按精确设备与几何匹配请求
  `1920×720`。自动模式只在单屏尺寸有效、物理宽高比超过视频宽高比 20%、没有声明或启用 ViewArea、面板几何无冲突，
  且现有策略允许按宽高比转码时，计算 `视频高度 × 物理宽高比` 并校验偶数对齐和像素预算。已配置的面板策略、开局
  转码和尺寸不符转码优先，WinPlay/DiPlay 由自身的转码策略判定。
- 物理比例推导默认只报告候选尺寸。实车确认画面比例和触控后，在 `ReceiverCompatibility.VERIFIED_PHYSICAL_LAYOUTS`
  登记厂商、型号、AirPlay 版本、固件和两组几何。启用时以当前 AirPlay 目标检查实际 SPS，尺寸不同就转码。转码初始化失败
  时清掉待发的试验源帧，在同一 AirPlay 会话内按原尺寸重建一次 CarLife 源。
- **输入**：继续按 HID 描述符、Usage 和报告结构解析触摸、旋钮与媒体键。触摸坐标优先使用描述符声明的 X/Y Logical Minimum/Maximum，而不是 `/info displays[0]`；两者可以不同（例如视频表面 1280×720、物理数字化仪 1920×720）。描述符缺失或范围无效时才回退 `displays[0]`。不因名称相似套用另一款接收端的布局。
- **记忆隔离**：音频记忆键包含接收端实例标识（端点公钥/设备标识）、型号、制造商、固件、AirPlay 栈版本、features、EA 标识与音频能力指纹。持久化仅保存摘要；没有稳定实例和身份时不读写持久化记忆。切换接收端、固件或能力变化不会沿用旧档位结论。C3-3 起另提供实例作用域记忆契约（`compat/CompatibilityMemory`）：只有本机绑定派生的强实例才允许跨会话持久化，命名空间包含实例、固件、通道与策略项，并有 TTL、schema 升级失效、探测预算和手动重置；首个切片只验证隧道 MFi，默认关闭（见下文 2026-12-13 C3-3）。
- **MFi 挑战长度**：`MfiLengthMemory` 按接收端握手身份保存成功、静默、拒绝和回试状态。没有成功档位且所有未拒绝候选都静默时，跨连接轮换首试档位，避免首帧毒化后永远重撞同一长度；成功即固化该档，拒绝档不参与轮换。冷启动基线由 `ReceiverCompatibility.Policy.preferLegacyMfi20First` 决定：已核验的 Audi/Delphi MIB、Harman、Porsche、Volkswagen 与 `VWdddd` 型号先发 20B，未知接收端和软件测试台仍先发 32B。Volkswagen ID MEB（`VW3161 / Volkswagen`）的 32B 停 ACK 证据与修复后实车边界见 `CARWITH-ENTRY-FINDINGS.md`。
- **用户兜底开关**（默认关，`compat/CompatibilityPrefs`，界面在「车机设置 → 显示」）：「配对失败后尝试明文」在已连上 RTSP 的普通配对失败后恢复明文降级，403 与未连通 RTSP 仍禁止，且不影响断蓝牙重试许可；「音频格式未声明时仍尝试」在清单为空或无可用媒体格式时恢复协议基线与非媒体 PCM 档；「实验：源画面尺寸不符时直接转码」（`compat.transcode-on-geometry-mismatch`）在本轮取得合法 `/info displays[0]` 几何且 CarWith 首个 SPS 尺寸仍与车机流尺寸不符时，不等待 `forceKeyFrame` 风暴即启动手机端转码（手动「通用」预设显式关闭）；「兼容兜底：强制 PCM（跳过 AAC）」（`compat_audio_force_pcm`）在创建音频候选时按 `preferCompat=true` 跳过 AAC-LC、只保留 PCM（type 100，48k 优先于 44.1k；同采样率 media 优先于 compatibility），已声明格式中没有可用 PCM 档时回退协议基线 PCM 48k，用于按用户显式选择 A/B 排查接收端 AAC 解码路径，不按品牌/型号分派、关闭时默认候选不变；「兼容兜底：车机归还主音频后重建音频流」（`compat_audio_rebuild_after_borrow`）在车机借用主音频后归还且主音频发送端仍在运行时，结束旧发送器/音频桥并重新执行主音频 claim 与 SETUP（新 streamConnectionID、端口、密钥、编码器、RST 序号/时间戳/nonce 与首包 marker），仅由本轮 `changeModes` 的主音频归还事件触发，不按品牌/型号分派，关闭时归还主音频不改变现存音频流；「实验：返回车机后拆主屏流，重进时重建」（`compat_return_to_car_screen_teardown`，2026-12-24，#332）仅在用户主动经 CarWith「返回车机」（`0x10021`）让出主屏后挂起并 `TEARDOWN` 主屏流（AirPlay `type=110`），保留 CarWith、控制/事件与音频，重进 `requestUI` 或车机合法归还主屏时重新 `SETUP/RECORD`；车机借屏与倒车保持原路径，手动「通用」预设与 `NO_REBUILD` 强制关闭，详见下文「返回车机拆主屏流实验」。以上均为用户按需排查开关，不改变默认策略矩阵。
- **定点恢复**：用户选择开启声音而旧记忆已禁用音频时，仅复位当前作用域；不清除其他接收端的记录。

### HID 媒体键与自助校准（2026-12-07）

- **G0 公共缺陷**：`input/ConsumerKeys` 的 HID 1.11 Consumer 描述符解析补齐 Report ID、bit offset、signed
  Logical Minimum、Usage Minimum/Maximum、Push/Pop、嵌套集合和 4 字节扩展 Usage；`input/ConsumerKeysTest` 覆盖
  Audi Array、Honda bitmap、混合 Report ID、未知设备与前缀缺失负例。对声明 Report ID 却发送无前缀负载的非规范
  接收端，仅在 Consumer Report ID 唯一时回退，多个 Consumer Report ID 时仍拒绝猜测。`VirtualIap2Link` 按
  component id 隔离 StartHID/媒体边沿，避免后到的触摸组件覆盖 Consumer 描述符。
- **G1/G2 通用行为**：媒体键和触摸继续由描述符能力决定；校准只消费本轮 AirPlay/iAP2 原始帧，按接收端身份摘要隔离，
  没有厂商/型号分支或 G3 例外。学习支持位掩码、字节值和精确报文规则，重复按住按边沿去抖；位图部分命中后剥离已校准
  bit，再把剩余报文交给默认解析链，避免自定义键吞掉未校准键。
- **历史检查与证据边界**：实现前核对了 PR #237、本文件 C3G-P18、`ConsumerKeysTest`/`VirtualIap2LinkTest` 既有
  Array/bitmap 回归，以及 `CARWITH-ENTRY-FINDINGS.md` 中已有的 HID/触摸记录；本次没有新的实车报文或设备版本证据。
  `MediaControlActionTest` 只验证纯选择函数，不证明任何车机的 MediaSession 路由。2026-12-07 离线门禁为
  standard 单测 2432 个、remote 过滤单测 114 个，均 0 失败 / 0 跳过；Spotless、Lint 和 standard debug APK
  构建通过。
- **待验**：真实方向盘/中控按键的 AirPlay 与 iAP2 上报、0.8 秒脉冲键、Report ID 非规范回退、校准持久化后重连、
  MediaSession 目标选择。门禁通过不等于车辆兼容，未在 `CARWITH-ENTRY-FINDINGS.md` 登记前不得声明支持。

### CarWith HUD 结构化导航实验（2026-12-07）

本实验**不是接收端例外，也不按车机身份分支**。它属于 G1 能力驱动的默认关闭构建实验：CarLife 源只在视频运行后查询导航模块 0，收到成功的 `0x10044` 才订阅；iAP2 目标仍只按 #235 已实现的车机 `0x5200` 订阅、认证完成和组件声明发送。离线审查覆盖未知接收端和其他品牌不改变该路径，因为这里没有新增 `ReceiverCompatibility` 谓词或 G3 车型判断。

- **启用与回退：** 仅在构建时传入 `-Pmcarplay.carWithRouteGuidance=true`；默认 `false`。只对正式无线 CarWith 视频源启用，USB NCM 台架端点存在时明确禁用。关闭时不构造 CarLife HUD 解析器、`MediaNavigationBridge` 不注册 CarWith 第三路监听，也不发送模块查询、能力确认或订阅/更新。回退方式是不传该属性并重新构建，不影响高德广播/通知导航。
- **输入与优先级：** `CarLifeHudSource` 仅解析 CarWith 模块能力确认后的转向/距下一步字段，转换成 #235 的 `ManeuverType`/`RouteGuidance`。`MediaNavigationBridge` 将 CarWith 直接来源与 `MediaSessionsState`、`NavigationGuidanceState`（高德广播/通知）并列；CarWith 来源存在时优先，清空后回退到 Android 导航快照或 `null`。
- **下发统一：** 只走既有 `AirPlayClient.updateRouteGuidance` → `VirtualIap2Link` → `iap2/RouteGuidanceSession`/`RouteGuidanceCodec`。没有第二套 iAP2 发布器，也不在 `carlife/` 内编码 `0x5201/0x5202/0x5204`。
- **生命周期：** DATA 断开、停止/隐藏动作、无效或无法映射的转向、CarLife 停止、正式租约释放/新轮认领都会清空 CarWith 来源；旧会话回调只在其仍为当前正式会话时发布。相关覆盖见 `CarLifeHudSourceTest`、`CarLifeSessionTest`（含能力/订阅/解密失败/DATA 清理帧级用例）、`MediaNavigationBridgeTest`、`StreamPipelineCarLifeTest` 与 #235 的 `RouteGuidanceCodecTest`。
- **刷新边界：** #235 只发送变化内容，本实验不复制 #227 的 4 秒重复帧；同一转向静止至少两分钟是 HUD 台架必测项，不是已验证保证。
- **证据边界：** 2026-12-04 的 WinPlay HUD Bench 结果来自 #227 前置实现的另一套发布器，不是本收敛版复测；本版只有 JVM/架构门禁证据。真实车机是否订阅、显示位置和显示结果仍未知，不新增任何车辆兼容声明。详见 [`CARWITH-HUD-EXPERIMENT.md`](CARWITH-HUD-EXPERIMENT.md)。

### C2-2 IPv4/IPv6 候选竞速实验（2026-12-08）

本实验**不是接收端例外，也不按车机身份分支**。它是默认关闭的 G2 运行时实验：同一轮端点若有多个 IPv4/全局 IPv6/链路本地 IPv6 候选，在有限预算内并行发送一次无副作用的 `/info`，用当前进程 Wi-Fi 绑定和接收端身份筛出胜者；配对、SETUP、RECORD 仍在胜者上重新建立的控制连接执行。

- **启用与回退：** `CompatibilityPrefs.endpointCandidateRace()` 默认 `false`；关闭时 `ensureConnected` 完全保持原单路径解析、scope 补全和端口回退。回退方式是保持或写回 `compat_endpoint_candidate_race=false` 后重连。本轮不增加用户界面开关，L3 调试验证通过调试构建的共享偏好注入，不把实验暴露为普通用户选项。
- **身份边界：** 只有 mDNS TXT `deviceid` 且与本轮蓝牙 ACL peer 不同的期望身份才允许把 `/info` 的 MAC `MISMATCH` 转成硬排除。0x4301 参数 3 的命名空间没有公开证据，应保守阻断竞速；peer 缺失、占位 MAC、非 MAC 和无法核对的链路本地 scope 同样阻断或只跳过竞速候选，不改变旧路径。
- **预算与回退：** 竞速预算取 `min(2 s, ensureConnected(timeoutMillis))`；无胜者、预算耗尽、guard 不可用或胜者采用失败时回到原候选列表。只有 mDNS 来源身份全部明确不匹配时，才不进入旧路径，避免连到另一台 AirPlay 设备。
- **验证边界：** `EndpointCandidate*` JVM/回放、`EndpointCandidateBindingGuardTest`、`ArchitectureRulesTest` 与 `LogContractTest` 只证明本机算法和依赖边界。probe 身份确认到新建控制连接之间仍有 TOCTOU；真实多地址车机、错误身份优先、双栈断开与重连均未实车验收，不构成任何车型兼容声明。

### L7 蓝牙默认关闭实验

「车机设置 → 蓝牙连接增强（L7）」中的 8 个开关全部默认关闭。它们不是接收端身份例外，也不改变默认策略矩阵：

- **G1 弱先验**：增强识别只在用户开启且未选目标时，对 CoD 未知/未分类设备增加带词边界的净室车机名称与公开 IEEE 车载 OUI 兜底；耳机、手表类别仍先被排除。`CarDeviceClassifierTest` 覆盖跨品牌正例、未知设备负例，以及 `Nokia`/`MiBand`/`Oxford`/`SyncMaster` 等短词碰撞负例。名称/OUI 命中只用于自动拉起候选，不替代协议能力或接收端画像，也不进入 `ReceiverCompatibility.Policy`。
- **G2 运行时保护**：出站拨号风暴 Denylist 只在主动建连快速失败后累计并按地址冷却；本地 peer 记忆最多保存 16 个已识别为车机的地址；BT/Wi-Fi 共存检查只取消应用可见的经典发现；BLE 探测最长 15 秒并在推流开始、停止或超时结束。
- **权限分层**：Shizuku 只在用户开启后临时抑制 HFP/A2DP 连接策略；Root 只在用户确认后调用可逆运行时命令。策略恢复标记先落盘，恢复失败会保留并在 Shizuku 就绪时重试；Root 蓝牙策略兜底只能恢复系统 `CONNECTION_POLICY_ALLOWED (100)`，不能推断或恢复任意原策略，因此仅作为实验兜底。
- **证据边界**：以上只有 JVM 回归、Lint、Spotless 和 APK 构建证据；真实车机上的 Shizuku/Root 策略、BLE `0xFC94` PSM、伴随设备在场监听和车机 UI 仍需按 `AGENTS.md` 记录设备与版本后单独验证。

`COMPAT:` 日志与连接时间线只写固定的家族、策略和规则编号，不增加原始 SSID、MAC、序列号或配对材料。策略识别与实际验证分开记录，命中一条规则不代表视频、声音、触控均已验收。

### 返回车机拆主屏流实验（2026-12-24，#332 / MCA-319）

- **分类与门控：** G2 运行时行为实验，用户开关 `compat_return_to_car_screen_teardown`（`CompatibilityPrefs.returnToCarScreenTeardown` → `ReceiverCompatibility.Policy.teardownScreenOnUserReturn` → `ResolvedPolicy.PolicyField.TEARDOWN_SCREEN_ON_USER_RETURN`，强规则标签 `compat.teardown-screen-on-user-return`），默认关闭，不按接收端身份分派。只在用户经 CarWith「返回车机」（CarLife `0x10021`）主动让出主屏后，挂起并发送主屏流 `TEARDOWN`（AirPlay streams `type=110`），保留 CarWith、控制/事件与音频会话；再点 CarPlay 图标（`requestUI`）或车机合法归还主屏时重新 `SETUP/RECORD` 主屏流，等待新 IDR 与触控。车机 `changeModes` TAKE/BORROW 借屏（倒车影像等）不置位用户返回标记，不挂起、不拆除；自绘桌面返回（`SessionController.returnDashboardToCar`）显式使用 `ModeArbiter.UserReturnSource.DASHBOARD`，不置位并清除该标记，保持原让屏/重进路径，不因实验额外拆流或重建；只有 CarWith `0x10021`（`StreamPipeline.handleReturnToCar` → `UserReturnSource.CAR_WITH`）进入本实验。手动「通用」预设与 `ScreenReturnStrategy.NO_REBUILD` 强制关闭。关闭时默认路径不变。
- **证据与方向取舍：** Lantonda 0.2.83 / AirPlay 480.7（小米 14 Pro，HyperOS 4.0，CarWith 4.0.23，mcarplay 0.1.9）与 CHERY / Tiggo 320.17.7 在主动返回后收到相同的 200 空 `modesChanged` 应答（42B `{}`、`NO_APP_STATES`）；CHERY 据此回到原车桌面，用户再次进入时经 `requestUI` 重建主屏流，Lantonda 则停在 CarPlay 最后一帧。真 iPhone 在 iOS 26.0 主屏让出时除 `modesChanged` 外还会关闭视频连接并发送 `TEARDOWN streams=[{type=110, uuid}]`，控制/事件/音频保留。因此本实验选择 `type=110` 屏流级挂起，而不选择：全局开启奔驰 `rebuildScreenOnResourceReturn`（把身份专用默认路径泄漏给所有接收端）、在空应答/触控/超时后强制 `changeModes` 抢回主屏（会与合法借屏和车机 UI 冲突）、或直接结束整个会话（过宽，会中断仍可工作的控制/音频）。默认关闭使现有 CHERY 正常返回→再进路径及其他接收端行为逐字节不变。
- **回归覆盖：** `ReturnToCarScreenTeardownProtocolTest`（真实 TCP 回环：主动返回发 `modesChanged` 且仅一次 `TEARDOWN type=110`、重复点不重复拆、非 200 应答不拆且不结束会话、`requestUI` 重新 `SETUP type=110` 且不重复 `RECORD`、新发送端收到新源帧；开关开启时 `DASHBOARD` 来源自绘桌面返回与重进不拆流、不重新 SETUP、保持原发送端）、`ModeArbiterTest`/`ScreenOwnershipTest`/`ScreenOwnershipIntegrationTest`（主动返回与合法归还、借屏保护、自绘桌面返回不触发放置/重建）、`AttemptMediaStartupTest`/`AttemptScreenPlanFactoryTest`/`StreamPipelineScreenTest`（挂起/恢复与启动门控、自绘桌面返回保持原归属与 `onEnded` 保护范围）、`ScreenOwnershipSourceContractTest`（两处生产入口分别传 `CAR_WITH`/`DASHBOARD`）、`ReceiverCompatibilityTest`/`CompatibilityResolverPhasePolicyTest`/`CompatibilityPrefsReturnToCarTeardownTest`（默认关、未知/奔驰/CHERY/其他品牌与普通负例、Generic 与 NO_REBUILD 关闭、冻结策略一致性）。以上均为 JVM 与回环证据，不是实车兼容结论。
- **Lantonda 实车验证步骤：** 开启开关后重新连接；在 CarWith 点「返回车机」，观察车机是否离开 CarPlay 回到原车桌面且不冻结；确认 CarWith、触控/旋钮与音频仍工作；再点 CarPlay 图标，确认画面重建、有新的视频帧且触控有效；重复点「返回车机」，并测试倒车借屏/倒车影像后主屏归还保持既有路径；导出脱敏报告并登记手机、HyperOS、CarWith/CarLife、接收端与固件版本。若无效或画面异常，关闭开关并重连回退。
- **证据边界：** 尚未在 Lantonda 或任何真实车机上验证本实验；该开关仅默认关闭的用户 opt-in，不能写成车型支持。回滚：关闭 `compat_return_to_car_screen_teardown` 后重连，或移除该字段/规则还原默认策略。

## 例外证据与版本边界

- WinPlay 1.2.5 发布构建（main [`13ccb04`](https://github.com/Roylyl/WinPlay/commit/13ccb0431b61679425767c3974fd92189c510969)）的[身份声明](https://github.com/Roylyl/WinPlay/blob/13ccb0431b61679425767c3974fd92189c510969/src/engine/iap.ts#L53)自报固件 `1.2.5`，[设备过滤](https://github.com/Roylyl/WinPlay/blob/13ccb0431b61679425767c3974fd92189c510969/src/engine/run.ts#L80)、[SETUP 403](https://github.com/Roylyl/WinPlay/blob/13ccb0431b61679425767c3974fd92189c510969/src/engine/protocol/cpStack.ts#L708)与[网络认证后释放蓝牙](https://github.com/Roylyl/WinPlay/blob/13ccb0431b61679425767c3974fd92189c510969/src/engine/run.ts#L99)与 1.2.4 相同；2026-10-27 实机断开、断网、重连对照见 `CARWITH-ENTRY-FINDINGS.md`。注意 `V1.2.5` 标签指向的提交仍自报 `1.2.4`，按该标签构建的版本会命中 1.2.4 规则。
- WinPlay V1.2.4 的[身份声明](https://github.com/Roylyl/WinPlay/blob/V1.2.4/src/engine/iap.ts#L46-L51)、[设备过滤](https://github.com/Roylyl/WinPlay/blob/V1.2.4/src/engine/run.ts#L64)、[网络认证后释放蓝牙](https://github.com/Roylyl/WinPlay/blob/V1.2.4/src/engine/run.ts#L81-L93)，以及 2026-10-27 用户关闭自动连接后的对照，见 `CARWITH-ENTRY-FINDINGS.md`。
- DiPlay v0.2.21 的[识别配置](https://github.com/shihabal3amri/DiPlay/blob/v0.2.21/common/src/main/java/com/shilapi/xcertplay/CarPlayHostActivity.kt#L194-L206)自报固件 `0.1.0`，实际型号与制造商可配置。该字段不能代表应用发行版本；规则编号因此使用 wire-0.1.0，不把所有 DiPlay 发布版本标为已验证。
- MIB3、旧协议、HFT 的现有判据来自仓库协议记录与回放。当前 CarWith 桥接版本的实车覆盖仍须按 `AGENTS.md` 补齐独立设备证据。
- Volkswagen ID MEB（`VW3161 / Volkswagen`，#230，2026-12-05）的 20B 首试与全静默轮换在该身份上取得修复后两轮实车结果，但修复后完整报告未附，不扩展到其他 MEB 车型；对应规则缺口见 `C3G-GAP-VW-MFI20`。
- BMW iDrive 8（`BMW Group / MGU-44`）的 SDP 20 槽位调整与 `MGU-44` 主屏/热点策略来自 2026-12-08 的 PR #241 实车记录；拆分后的手动预设/单次确认流程尚未实车复测，且规则缺口 `C3G-GAP-BMW-IDRIVE8-SDP`/`C3G-GAP-BMW-MGU44` 待 C3-G 收编。
- WinPlay 1.3.0（2026-12-15）只有 Windows 软件台架与 Shizuku/Wi-Fi 实验证据，不属于已验证固件名单 `1.2.4/1.2.5`，不代表声音、触控或实车通过。
- CarLetter 475.8.2 的 G3 来自 issue #223：Xiaomi 18 Pro Max / HyperOS 4.0.31.0 / Android 17。修复前 mcarplay 0.1.7 的 Generic 轮在 10:10:07.611 发出 detect，CSeq=9 `POST /command` 与 CSeq=11 type-130 SETUP 随后失败；手动 CHERY 轮跳过 type-130，detect 后约 299 ms 控制通道仍关闭。修复后 2026-12-05 使用提交 `1543164` 的 debug APK 复测两轮：报告 `16e7bbfc…` 的 APK SHA 与附件一致，734 s / 10,405 帧与 105 s / 1,262 帧均无重启，`1200×1672` 画面、触控、日夜模式正常；两轮都没发 marker，仍未单独隔离 type-130，因此例外边界保持不变，但该固件画像的视频/触控/无重启已获实车证据。音频无声（接收端输出位图为 0）和替代视频源另列，不计入本修复。

新增例外时，先补脱敏事实、版本范围和失败阶段，再在唯一策略文件登记并加入跨接收端回归。至少检查：未知身份、改名、版本变化、403、普通超时、首帧前后、旧回调、切换目标和记忆隔离。禁止在 Activity、Service 或音视频协议循环里新增零散品牌判断。

CarLetter 规则在 #200 / #221 的 C3-G 盘点之后合入，尚未取得 A/M/P 编号。证据索引暂以
`C3G-GAP-CARLETTER-47582` 记录该缺口；下一次规则盘点应把它收编到稳定编号，并继续保留
`manufacturer=CarLetter` + `srcvers=475.8.2` 的精确谓词，不能因一次实车复测扩大到近似版本或未知厂商。

同样在 #221 盘点之后合入、尚未取得 A/M/P 编号的规则/记录还有：
`C3G-GAP-BMW-MGU44`（`BMW Group` + `MGU-44` 的 claim-screen、reuse-wifi-configuration 与 pinned 32B，
2026-12-08 记录）、`C3G-GAP-BMW-IDRIVE8-SDP`（手动 `BMW_IDRIVE_8` 预设的 SDP 20 槽位调整，
2026-12-08）和 `C3G-GAP-VW-MFI20`（`preferLegacyMfi20First` 对 Volkswagen/`VWdddd` 的 20B 首试，
#230 / 2026-12-05）。它们目前只在 `VEHICLE-COVERAGE.md` 的「规则命中与 L1/L2 覆盖」按缺口键登记；
下一次 C3-G 盘点应收编并补未知、他牌与近似画像负例，不能把缺口键当成稳定 A/M/P 编号。
Honda HFT/Alpine、Cadillac CT5、Porsche MIB2+/ALPINE、BMW F34 NBT Evo 等历史样本的重连/媒体故障没有新增身份分支：
Honda 的 `type=102`/HID 由 `C3G-P06`/`P18` 能力行为解释，被动 marker 等待属「事件通道 iAP2 探测」的 G0 默认；
Cadillac 端点等待由 `C3G-P01`/`P09`/`P19`/`P22` 通用路径覆盖；Porsche 的既有 20B MFi 标记见 `C3G-P03`、名称发现启发式见 `C3G-P11`；
其余失败以 `NEG-*` 反例记录，不推导新规则。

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
2026-12-05：issue #230 增加 MFi 全静默跨连接轮换，并把 Volkswagen/`VWdddd` 的 20B 首试登记进 `ReceiverCompatibility`。standard 单测 2332 个、remote 过滤单测 114 个，均 0 失败，`spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug` 通过；同身份的修复后实车两轮见 `CARWITH-ENTRY-FINDINGS.md`，不构成其它 Volkswagen/MEB 车型的兼容声明。
2026-12-14：issue #281 按 **G0 公共实现缺陷** 修正 iAP2 通知时序：删除 PR #145 对纯旧协议 shape 在 `0x5702` 之前抢发 `0x4E0E` 的分支，恢复它只在 `0x4300`/`0x4301` 之后发送一次（`0xAA05` 后的问候顺序不变），并把 `0xEA02`（RequestAppLaunch）加入消息目录。新增含 `0xEA02` 清单的接收端回放、无 `0x5703` 的确切故障 shape、stop-and-wait 与通知幂等回归；未增加接收端身份例外。接收端由用户自报为大众朗逸 Linux 车机，品牌/固件未从线上报文核验，且与已记录的 VW_PASSAT（2025 帕萨特）不是同一清单。同形态的 2026-10-31 艾瑞泽 8（`v0.1.3-test.4`，PR #145 之前）没有提前 `0x4E0E` 仍完成无线音画触控。standard 单测 3151 个、remote 过滤单测 115 个，均 0 失败，`spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug` 通过；未实车复测，不构成该接收端、长城 B06 或其它纯旧协议车机的兼容声明。
2026-12-07：PR #238 的 L7 蓝牙默认关闭实验 rebase 到 `dev@e212cb50`，补齐短品牌词边界负例、恢复标记重试和 BLE 生命周期防护。离线门禁：standard 单测 2398 个、remote 过滤单测 114 个，均 0 失败 / 0 跳过，`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 通过；未做 Shizuku/Root/BLE/伴随设备的实车验收，不构成设备兼容声明。
2026-12-17：issue #305（0.1.9-test.5，奔驰 MB_E-P-4）通话后车机无声与 CarWith 仪表导航默认关闭。音频按 **G2 行为驱动**增加默认关闭实验开关 `compat_audio_rebuild_after_borrow`：主音频被车机借用后归还时，若发送端仍在运行则重建主音频流；关闭时行为不变。导航部分仍在默认关闭的 `mcarplay.carWithRouteGuidance` 构建开关后面，只在 CarWith 结构化来源存在时由 `MediaNavigationBridge` 每 4 秒经 #235 `RouteGuidanceSession.onGuidanceRefresh()` 补发当前快照，清空/取消/停止订阅后不刷新，不新增第二套发布器；未验证接收端是否会过期静止导航，也未验证本刷新在真车上的显示效果。两项均只有离线 JVM 证据，不构成任何车机或仪表兼容声明。

2026-12-07：CarWith HUD 结构化导航收敛到 #235，并把 CarLife 源接到 `MediaNavigationBridge` 第三路输入；默认构建和 `-Pmcarplay.carWithRouteGuidance=true` 构建都通过完整门禁（standard 单测 2483 个、remote 过滤单测 114 个，均 0 失败 / 0 跳过；Spotless、lint、standard debug APK 通过）。只有 JVM/架构证据；#227 前置实现的 WinPlay 台架数据不迁移为本版通过，未做实车或 HUD Bench 复测，不构成设备兼容声明。

## 2026-12-17：Cadillac XT5 CarWith 规则登记（同步 Gitee PR !1）

- **证据与结论：** 原始实车记录、V11–V13 边界和停车复测步骤见
  [CARWITH-ENTRY-FINDINGS.md 的 2026-12-15 条目](CARWITH-ENTRY-FINDINGS.md)。历史检索已在该条核对
  #50（原车拾音）与 #106（按键转发）：前者不包含手机拾音桥接，后者未覆盖车机未收到切歌报告的场景。
  未把历史 PR 的 279 项定向 JVM 测试或车主反馈当作当前移植或跨车型结果。
- **G3 精确边界：** 仅 `General Motors / myCadillac / srcvers=320.17.3` 启用等待车机 iAP2 探测、
  主屏重申、唯一触摸屏握手后初始化、双格式下优先试用媒体 48 kHz PCM（仍可回退）、大帧分段写入、
  播放中纵向拨键切歌、媒体库/播放订阅同步与 `VOICE_MIC=1` 手机拾音偏好。手动“通用”预设全部关闭；
  近似型号、其他版本、缺失版本或未知接收端均不启用。等待车机邀请的例外还要求 mDNS 自报
  `srcvers=320.17.3`，避免蓝牙阶段尚未取得版本时套用到相邻版本；已知不同版本直接保持通用 mDNS 兜底。
- **为何不是 G0/G1/G2：** 同样的 PCM/AAC 能力或 HID 描述符不能说明某车机是否需要特定的主屏、
  大帧节奏或播放索引时序；这些动作来自已核验的车型/协议版本画像，因此只在策略层按 G3 收窄，
  不进入通用流程分支。
- **通用部分：** 嵌套 `params.hidReport` 解析、按已发送外部源帧估算有效播放、
  仅在订阅声明匹配能力/字段时回应媒体目录与播放更新、断网窗口内重复探测判断及队列相邻索引校验
  均按 G0/G1/G2 实现，不依赖车型身份。`ReceiverCompatibilityTest` 覆盖正例、近似画像、未知与
  Generic 回退；协议和行为回归见 `CadillacHandoffTest`、`VirtualIap2LinkTest`、
  `NowPlayingSessionTest`、`AudioChannelStarterTest`、`AudioTeardownTest`、
  `ExternalAudioPacerTest`、`EventCommandRouterTest`、`WifiLossProbeWindowTest`、
  `ScreenBurstWriterTest`、`CarPlayCtrlAdvertiserTest`、`EndpointResolverTest`、
  `TouchReportsTest`、`HidReportFieldsTest` 与 `CarLifeProtocolTest`。

## 2026-12-15：移除欧拉 03 的两项专用规则

历史条目 A28（#93 提前直连）与 A29（#120 异常身份提示）已退出运行时代码，不再按车型或固件改变连接和提示。
P19/P22 不再有欧拉分支，统一使用新鲜邀请优先、一次重公告、mDNS 有界兜底的通用流程，阈值不变。
`EndpointResolverTest.jW8_resolvedEndpointReannouncesBeforeFallbackRegardlessOfReceiver` 覆盖原欧拉画像、其他品牌及未知设备。
实车记录见 [2026-12-15 欧拉 03 复测](CARWITH-ENTRY-FINDINGS.md)。下方 12 月 4 日盘点保留原基线描述。

## 2026-12-24：已连其他 Wi-Fi 时申请车机专属网络（#313）

- **G0，专属请求与绑定。** [#313 的台架对照](https://github.com/wangxso/mcarplay/issues/313#issuecomment-7993219608)
  记录了 `WifiNetworkFactory` 拒绝指定频段。WinPlay 实际下发 `channel=0`，对照包手动指定了 5 GHz，
  四组跨两个构建，不能把这次拒绝归因于隐藏 SSID 或推断所有 ROM 的行为。`802d4a62` 在信道已知且
  未发现唯一接入点时才指定频段，手机优先的 `requireReceiverBand` 又阻止去掉频段重试。
  专属请求现在保留精确 SSID、隐藏探测和安全类型，近期扫描能唯一匹配时仍锁定 BSSID。频段只用来
  核对回调。`onAvailable` 只登记候选，收到相同句柄的 Wi-Fi 能力、核对 SSID、指定的 BSSID、已知频段和
  安全类型，并复查可用性、代次与取消后才绑定。明确拒绝不再重发，撤销只清理该请求拥有的绑定。
- **G2，首次入网路径。** #313 的本地实验跳过了持久 MAC 建议。默认流程中，即使没有信道，已接受的
  建议也可能因系统保留其他 Wi-Fi 而等待 12 秒后直接提示切网。参见 #265、#266 和
  [12 月 13 日 Pixel 5 / WinPlay 记录](CARWITH-ENTRY-FINDINGS.md#2026-12-13pixel-5--hyperos-连接-winplay-时的-wi-fi-权限与切换问题)。
  仅有效模式为 PHONE、允许交互申请、未强制重入网且系统受信任 Wi-Fi 明确为其他网络时，先复用已核验绑定，
  否则撤回本应用的目标建议，走专属请求。建议超时后再查一次，覆盖等待期间才切到其他 Wi-Fi 的情况。
  未知状态、目标同名、被动准备、CAR 和无 Shizuku 的 AUTO 保留建议策略。用户确认的临时切换与无
  Shizuku 的手动入口保留，不自动断开其他 WLAN。#287 / #295 已处理旧轮持锁，#312 处理会话末残留，
  #311 / #330 关注投屏中断流，#336 关注已建链的网络所有权，均不能证明本轮首次入网成功。
- **回归与验收。** `CarWifiJoinerTest` 用未知、ORA、BMW 的合成绑定覆盖有无信道、PHONE 与 AUTO、
  建议超时、拒绝与复用。`WifiNetworkObservationTest` 模拟框架拒绝带频段的请求、错网、撤销、取消、
  旧轮回调和系统授权等待。`WifiJoinHoldTest`、`CarWifiJoinerJoinRoundTest`、`WifiSuggestionCleanupTest`
  继续检查零回调重发、抢占和建议清理。台架应从已连其他 Wi-Fi、目标未连接开始，按
  [诊断标记](DIAGNOSTICS.md) 区分新专属句柄、复用、持久建议和系统切换。无车型条件，尚无本候选的台架或实车结论。
- **复核修正（G0）。** `09ec2c7f` 上 6 项新增回归失败，覆盖首次脱敏无权限恢复入口、已占用句柄
  再次脱敏被误撤、快速兜底被抢占后迟到绑定、兜底超时遗留回调、首窗在途撤销污染重发窗、同凭据
  端点在用户未选重试后再次申请。首次必须完整核验。缺失时提供位置设置入口，已核验同句柄只因
  明确冲突或网络失效而撤销。每窗独立记录失败，兜底仅注销自己的请求。端点区分成功、可恢复失败
  和停止，保留用户主动重试。`onUnavailable` 不足以区分用户拒绝与热点不在范围，按停止自动申请处理。
  Android 13+ 仅授予附近设备权限、重新授予精确位置、已绑定后信息脱敏与真实断网需分开复测。
- **二次复核（G0）。** `99977147` 上的定向回归复现了缓存凭据遭拒后按同名 SSID 绑到错频网络、
  取消位置提示后重复询问、恢复与重复广播覆盖同一次申请、已验频段暂缺导致端点接手失败，以及
  同窗先匹配后冲突仍返回成功。完整端点和 `KNOWN_SSID` 命中缓存时共用停止判定，停止时保留缓存，
  禁止按 SSID 降级。仅在同一存活 RFCOMM 观察和完整 Wi-Fi 配置相同时共享申请，端点先到也登记结果。
  主动重试、新链路、变更凭据与暂时失败后的恢复单独验证。频率暂缺时仅当前请求、原句柄、同链路
  同目标可用先前核验，首次缺失仍不能入网。冲突先撤销再记录，交付前复查请求归属。闩锁分别覆盖
  冲突日志阻塞、成功日志阻塞与首窗回调跨窗返回。测试只说明本机逻辑，真实 ROM 表现仍需分开记录。
- **三次复核（G0）。** `556c0841` 的 `CarWifiJoinerTest` 复现了有效 PHONE 下建议超时或专属请求
  暂时失败后，缓存信道 149 却绑定到同名受信 2412 MHz 网络。沿用 #312 的约束，保留缓存，禁止降级到
  同名绑定。迟到候选须核对非受信、本次目标的 SSID、安全类型、已知频段和最终句柄。覆盖 0、149、
  同频非受信正例、异频与重公告中途换网。`ActiveReceiverObservationsTest` 和 `WifiNetworkObservationTest`
  验证已成功的恢复须仍有存活且身份匹配的绑定，原手动连接或获准的自动重试可替换失效结果，探测期间
  新凭据、取消和停止结果优先。`WifiPromptBrokerTest` 区分前台返回或点外部与无宿主、销毁及流程撤框，
  配合交接测试验证真实关闭只申请一次，无应答仍可按原策略恢复。无接收端特例。
- **首窗返回时序（G2）。** 可控时钟复现申请后暂停、4.8 秒回前台、5.4 秒首个有效回调时，原请求已在
  5 秒撤回。仅首窗内发出申请后暂停、期间无 `onStop` 且临近截止才恢复时，最多等到恢复后 1 秒，
  受本轮总预算限制。无暂停、早返回、停止、取消、系统 `onUnavailable` 和过期回调各有对照。
  生命周期只能表明界面变化。系统选网界面未登记匹配回调、未列出目标和应用没有网络回调需分别取证，
  该回归不能解释特定手机未列出热点的原因。
- **建议等待期间恢复其他网络（G2）。** `802d4a62` 已有蓝牙恢复旧凭据、新凭据抢占及建议等待。
  `09ec2c7f` 起在入口与超时检查其他系统 Wi-Fi。`b36c29ab` 两次台架记录中，从提交新目标建议到
  超时分别经过 13.591 和 12.097 秒，无法据此得知系统 Wi-Fi 何时恢复。`CarWifiJoinerTest` 在旧目标
  被新凭据抢占、系统网络暂缺或不可读、0.5 秒后明确恢复其他网络的条件下复现了等待满 12 秒。
  仅显式 PHONE 常规交互入网在原 3 秒复扫节点复核，初始为 `NONE` 或 `UNKNOWN` 且当前明确为 `OTHER`
  才考虑提前撤回目标建议。探测前后均优先核验本地候选，清理时复查轮次和连接器。扫描缺失不参与判定。
  保留 #312 的受信网络限制与 #287 的锁外等待。同名目标、持续未知或无网、被动预备、强制重连、
  临时静默实验回退及 CAR / AUTO 保留原策略。覆盖未知接收端和两个合成品牌、信道 0 / 149、取消、
  抢占与拒绝。台架仍需分开测量恢复时点、端点到达、核验和首帧，不据此推断双网并发或实车效果。
- **撤回前到达的本地建议（G0）。** `dea609ee` 的二次核验只在入口读取建议请求，随后可能只观察受信
  网络。`WifiNetworkObservationTest` 用真实连接器复现了信道 149 下，其他受信网络离开、本地请求
  收到正确回调后仍被撤回、专属申请遭拒的时序。复扫和截止时决定撤回前，按本次提交归属原子检查
  回调与退役状态。已到达的候选须通过原绑定核验，包含 #312 的非受信限制。沿用 #287 的锁外探测，
  不新增等待。覆盖未知接收端和两个合成品牌、信道 0 / 149、身份或频段冲突、权限撤回、丢失、
  同名请求替换、取消与拒绝。时间来自受控测试，尚无证据把台架首帧延迟归因于该竞态。
- **绑定时丢网与重试（G0）。** `09221b5e` 在绑定后注册断网监听、端点尚未占用句柄时收到 `onLost`，
  绑定守卫清理后再次检查发现建议已空，误将本轮标记为停止，导致同链路重复凭据无法恢复。
  `WifiSuggestionBindingTest` 通过真实绑定守卫与凭据跟踪器复现信道 0 / 149 的常规及迟到回调。
  候选失效时拒绝绑定，本轮清理或请求消失仍允许原重试提示，无应答时保留暂时失败。实际抢占、
  撤权、取消及用户关闭继续停止。清理仅退役对应监听和建议，验证同名新提交与新绑定不被旧轮删除。
  沿用 #312 的非受信要求和 #287 的锁外等待，覆盖未知身份和其他品牌。尚无实机复测结论。
- **建议采样至交付期间丢网（G0）。** `d41d3192` 在等绑定锁时收到建议 `onLost`，仍可能把能力尚可读
  的旧句柄当作独立核验结果。绑定守卫返回后丢失也会留下进程绑定，导致无人应答时误报成功。
  `WifiSuggestionBindingTest` 用真实控制器覆盖信道 0 / 149、常规与复扫期间到达的回调。采样时关联
  本次提交，失效后不沿用旧候选。绑定、成功日志、重公告和最终交付均核验，清理只退役本次注册且
  未被认领的监听。另一路先在同一句柄上完成的用户确认交接不受影响。保留独立核验、手动重试、
  #312 的非受信限制和 #287 的锁外等待。覆盖未知身份及其他品牌。尚未验证设备时序或首帧影响。
- **建议绑定的跨轮复用（G0）。** 在 `db0a70f8` 上暂停已公告、尚未交付的绑定，另一线程凭同名新凭据
  或当前网络确认提前报成功，旧轮回滚后绑定和监听消失。`WifiSuggestionBindingTest` 用真实控制器复现
  信道 0 / 149 的常规和迟到回调，覆盖未知接收端和其他合成身份。按实际监听和句柄交付，提交前不允许
  另一轮直接复用。独立确认在等锁前和锁内均核对，允许另一个已核验句柄真正重绑。同配置共享在途结果，
  成功交付后保留快速复用。认领前拒绝丢失的候选，认领后保护消费者，断网或能力失效后同网可再申请。
  回归覆盖旧回调迟到和能力暂留。沿用 #287 的锁外等待和 #312 的非受信要求，不改变系统选网或清理
  已保存网络的策略。以上是本机回归，真实应用与系统的回调顺序及首帧影响仍待台架验证。
- **当前网络确认到交付期间失效（G0）。** `05737c99` 在确认后排队、旧轮先收到丢失并回滚时，
  会在后台重新使用能力仍可读的旧句柄。即使句柄已从可枚举网络移除也可复现。核对 #313 历史、
  #312 的非受信限制、#287 的锁外等待，以及 `WifiHandoffPolicyTest`、`CtrlInviteEvidenceTest`，
  问题在本地确认的有效期与监听归属，不涉及接收端能力或品牌。当前网络确认随端点传递原连接器、
  句柄和来源，复核建议请求、连续匹配及监听。丢失、明确身份或已知频段冲突后恢复也要重新确认。
  本次新建的进程绑定在成功日志后复核存活才可交付，失败按监听和建议归属回收。独立绑定及已认领
  会话继续有效，允许同句柄的名称可读性变化、信道 0 跨频段及真正的新确认。
  `WifiSuggestionBindingTest` 用真实控制器、合成凭据和未知及其他合成接收端覆盖信道 0 / 149、
  常规与复扫回调、用户确认、邀请、仅名称端点、等待、取消、替换和交付后才丢失旧建议的对照。
  合成名称外带引号时，原缓存未命中而现网核验通过，可以走 `BIND_KNOWN`，未证明实机如此编码。
  暂停旧轮精确回收可复现新轮成功后主动请求消失。预先确认和后台取样按各自令牌预留同一建议，
  发布与回收按同一观察快照互斥，迟到丢失保留未完成的预约供最后一方清理，不改变缓存匹配策略。
  同一请求改报新句柄时，回收还要检查实际交付的句柄是否仍绑定。只有新回调、没有接手者时仍回收。
  在原轮提交建议前登记归属，与交接抢占共用轮次短锁。系统提交在锁外执行，提交失败结清预约。
  尚未取样时，即使首个通知未到、原目标已丢失或新端点名称不同，也能在排队和弹窗结束后回收
  被抢占的原请求。预约只保护请求，绑定仍要重新核验。取样后由候选负责回滚，包括复扫确认其他
  网络后再次取样即被取消的出口。回归覆盖设置返回、等待超时和同一观察对象的晚到完整凭据接手。
  未增加选网等待，未修改权限要求或实验配置。设备上的回调顺序、系统选网界面和首帧影响仍待验证。

## 2026-12-18：手机流量优先的热点清理与提示（#312，G0 公共缺陷）

- **分类与根因：** 按 **G0 公共实现缺陷** 处理，不增加任何接收端身份谓词。四个缺陷都属于本应用自己的
  Wi-Fi 状态管理：(1) PHONE 模式的 local-only 建议路径仍把系统里已保存的同名车机热点
  （`trustedWifiNetwork`）直接采纳为本轮网络，等价于让系统继续把车机热点当默认网；
  (2) 本应用提交的持久 MAC 建议跨会话保留，系统会凭旧建议自动加入车机热点；
  (3) `cmd wifi connect-network` 创建的配置只在 `compat_credential_identity` 实验开启时登记，
  depth/legacy 兜底在默认配置下会残留系统网络；(4) `preference=PHONE matches=false` 只有静态副标题，
  没有原因说明和可操作入口。
- **修复：** PHONE 建议路径不再采纳同名受信任网络（只接受建议请求/应用专属网络核验过的句柄）；
  会话开始时按冻结的有效模式记录 PHONE 标志，会话末同步清除本应用提交的全部持久 MAC 建议
  （`networkSuggestions`/`removeNetworkSuggestions` 只作用于本应用，失败保留标记待下次重试）；
  `connect-network` 兜底统一以命令前的 `list-networks` 为差集基线，按新建 netId 登记会话末清理
  （`WifiOwnedNetworks.recordSessionEnd`，无需 binding，未开实验也生效）；检测到 PHONE 且
  `matches=false` 时首页给出“系统 WLAN 保存了该热点”的原因与「去 WLAN 设置」入口。
- **边界与负例：** CAR 静默路径保持原有“保存热点供下次自动重连”语义，会话末不清理；命令前已存在
  同名配置、读不到保存状态或 security 变化一律不登记/不清理用户网络；App 不自动删除用户保存的
  WLAN；建议清理只依据本进程记录过的 SSID。“切换并继续”是用户明确同意的临时旁路，因此登记
  会话末清理，与 CAR 静默路径区分。
- **覆盖（与接收端身份无关）：** `CarWifiJoinerTest` 新增
  `phoneModeConfirmedSwitchRegistersSessionEndCleanupWhileCarSilentPathKeepsSavedHotspot`
  （CAR 负例、PHONE 正例、用户已保存负例）、`j12`/`c23` 三态登记、
  `phoneModeNeverAdoptsTrustedSavedHotspotAndFallsThroughToAppPrivateJoin`、失败形态与取消轮次登记；
  `WifiSavedNetworksTest.sessionEndRegistrationIsBindingLessButScopedToItsOwnNetIdAndSecurity`
  覆盖无 binding、其它 SSID 与 security 变化负例；`WifiSuggestionCleanupTest` 覆盖只清本应用
  提交 SSID、系统侧已消失只清标记、移除异常保留重试；`ProjectionInternetStatusTest` 与
  `InternetNetworkUiContractTest` 覆盖 PHONE/CAR/AUTO、未知/蜂窝与中英文案入口。
  `LogContractTest` 与 `tools/logbot/rules.py`（`phone_car_default`）同步新日志短语。
- **验证与边界：** 仅 JVM 测试（standard net/settings/architecture 子集与 Python 工具），
  未在 Xiaomi 2210132C / Android 17（#312 的 `63ace11a…` 报告）上复测 3–5 轮会话；
  因此不声明该手机/车机组合已修复。回滚为：恢复 PHONE 同名网络采纳、去掉会话末建议/`connect-network`
  清理登记与首页入口；四项可独立回退。

## 2026-12-17：TI-9 接收端兼容证据索引扩编（#208，文档汇总，无新增设备测试）

- **任务与基线：** 本轮修订基线为 `origin/dev @ 4c40e1f6dcad42dcae212f2f26eb66be2b566141`
  （`v0.1.9-test.5`，2026-12-17）；#200 C3-G 由 #221 / `a3ac726f` 合入，#206 TI-8 由 #220 / `472843a3`
  合入。只更新允许的三份文档，不改生产代码、测试、Gradle 或 lint baseline，`observable_behavior_changes=0`。
- **知识库补全：** `VEHICLE-COVERAGE.md` 的「接收端兼容证据知识库」新增 `KB-2026-12-17`，在原有 20 个样本
  基础上补齐原厂、后装、软件与未知共 30 个样本及 40 条 `EV-*` 场景证据；分开保留「规则命中」和
  「设备实证」，新增 `C3G-GAP-*` 规则缺口、`NEG-*` 反例、`EXP-*` 过期、`MISS-*` 缺项台账与
  `receiver_evidence_index` 自检。2026-12-07 的基线段落已更新为 `KB-2026-12-17`，历史 `KB-2026-12-10/11/14` 段落和公开链接保留。
- **样本与边界：** 新增/整理 WinPlay 1.3.0（仅 Windows 软件台架）、VW3161 ID MEB（实车两轮，修复后完整
  报告未附）、VW Lavida（用户自报、未线上核验、#283 未实车复测）、VW3106、BMW iDrive 8 MGU-44
  （PR #241，拆分后预设未复测）、BMW F34 NBT Evo（issue #79 pair-verify 反例）、Honda HFT/Alpine
  （历史音频与 HID 观察）、Cadillac CT5（历史端点观察，缺完整报告）、Porsche MIB2+/ALPINE（issue #66
  重连反例）、Mercedes MB_D-PP-4（issue #55 音频反例）；同时把 `EV-ORA03` 拆出普通流程与 #299 恢复样本，
  补录艾瑞泽 8 2026-12-04/10/11 与 MB_E-P-4 2026-12-06 场景。
- **一致性修正：** 旧知识库把 `C3G-A31/A32` 写成默认提议 `mainBuffered`/HEVC，与本文件 2026-12-13 的
  C3-4A/C3-4V 结论矛盾；现改为两项线上提议均已按本端能力撤回（本端只有 UDP 100/102 实时音频与 H.264），
  并补 `MainBufferedAudioOfferTest`/`MainBufferedAudioCapabilityReplayTest`/`VideoCapabilityFallbackReplayTest`/
  `VideoOfferWireGateTest` 的 L1/L2 引用。旧 `RCV-CHERY-ARRIZO8` 与旧 MB_E C4 别名统一到样本表规范 ID，证据内容不变。
- **规则与通用路径：** `C3G-P02`（#283 撤回过早 `0x4E0E`，Lavida 为其修复前失败报告）补入覆盖表；
  BMW MGU-44/SDP、VW 20B 首试登记为待收编缺口，不新增身份谓词。Honda、Cadillac、Porsche、BMW F34
  只登记为现有通用能力/行为规则或失败反例，不推导新规则。
- **证据边界：** 本轮没有新增设备、车辆或台架测试，也没有把历史单次记录升级为当前构建通过；WinPlay
  1.3.0、L1/L2 与虚拟接收端不得标成实车通过。所有样本只对精确候选、固件与场景成立，2027-06-07 前复核。
- **验证与回滚：** 文档内 `receiver_evidence_index` 自检（键唯一性、样本外键、规则引用、表格列数、本地
  链接与脱敏占位）随 PR 记录；回滚为修订/撤回对应索引行或恢复上轮措辞，保留原始公开 Issue/PR/报告链接；
  规则本身的回滚仍使用各字段/能力开关，不能用整体“车型适配”撤销多项规则。

## 2026-12-04：C3-G 接收端规则盘点（#200；候选，不是设备验收）

盘点基线是 `dev @ 21b29b6b14522270e7db95f0b1d6fdc42236cb67`。本节只登记该 SHA 中已经存在的自动判定、手动预设、包级规则和证据边界；不声称新增设备适配通过。审查范围为 `compat/ReceiverCompatibility.kt`、`compat/VehiclePreset.kt`、`iap2/ReceiverProfile.kt`，以及 `iap2/airplay/bt/net/audio/video/input` 的身份、能力、固件、协议栈与专用策略判定和调用点。检查的项目记录包括 Issue #51、#55、#62、#69、#72、#89、#127、#150、#164 §6 C3-G 与 §12、#195、#196、#200，及本文件和 `CARWITH-ENTRY-FINDINGS.md` 中对应条目；包级调用点另核对 `CtrlInviteGateTest`、`Mib3SubscriptionWatchdogTest`、`VirtualIap2LinkTest`、`AudioTeardownTest`、`AudioChannelStarterTest` 与 `SessionController` 的接线。

### 读表方式、优先级与数量

策略实际优先级为：`0x1D01`、mDNS 与 `/info` 等接收端事实先形成画像；`ReceiverCompatibility.resolveDetected()` 形成自动策略；`applyPreset()` 再覆写对应手动字段；`resolve()` 最后按实际 features 重算 `authSetupBeforeSession`（统一配对/MFi 能力优先于 standalone MFi；手动 Generic 不能取消实际声明的 standalone MFi）。AirPlay 调用点再把策略与本轮连接状态合用。`AUTO` 不改自动策略；`GENERIC` 清除部分自动例外；设备信息晚到时重算策略，但元数据更新本身不关闭现有控制 TCP。

本台账共 **32 条自动决策/默认能力记录、56 条手动预设记录、23 条包级补充记录**。自动记录中的 C3G-A30 是唯一一条规则标签一致性待确认记录，已计入 32 条，不另计。手动数量由 52 个独立策略字段覆写、1 个奔驰预设冲突守卫和 3 个仅诊断用画像/代际覆写构成；同一预设的独立字段没有合并成一条。每项按 G0/G1/G2/G3 或待确认归类；“待确认”指现有材料不能证明共同根因或不能确定适用边界，不是适配结论。G1/G2/G3 是根因类别：能力声明、本轮行为事实、已核验身份差异；只找到开关但缺决定性设备证据的，根因标为待确认。每行的证据栏注明支持层级，候选栏列泛化门槛、反例、风险和逐项回滚。

规则编号 `C3G-Axx`、`C3G-Mxx`、`C3G-Pxx` 是本次台账的稳定检索编号。列中的“优先级”说明规则在自动/手动/运行时流程中的覆盖关系；候选只建议一次处理一个行为，未获证据前不扩大身份匹配。

复审时可先核对自动规则 A01–A32、手动字段 M01–M56、包级行为 P01–P23 与上列文件范围及记录数，按 ID 定位遗漏。审查“泛化不足”时逐项看候选列是否仍有可由能力声明或本轮行为事实表达的谓词；审查“过度泛化”时逐项看当前匹配条件、反例/负例、误命中风险及未知/他牌覆盖，尤其是 G3 身份规则和手动预设可以施加到未知接收端的边界。两种审查分开进行，候选建议不等于接受实现。

### 自动判定与默认策略（32 条）

| ID | 文件、符号；分类 | 实际匹配谓词、阶段/通道、覆盖关系 | 现有证据与覆盖 | 泛化候选、反例/风险与回滚 |
| --- | --- | --- | --- | --- |
| C3G-A01 | `iap2/ReceiverProfile.kt` `classify`; G1 | `/info` 或 mDNS features 的 bit 38：未取到为 UNKNOWN，清零为 PRE_HOMEKIT，置位为 MODERN；决定 AirPlay 配对模式。名称、固件和协议栈版本不覆盖能力位。 | `ReceiverProfileTest.unknownWhenNoSignals`、`preHomeKitWhenBit38Clear`、`modernWhenBit38Set`；策略矩阵覆盖普通未知身份。 | 保持按声明能力判定，不把 srcvers/品牌先验提升为分支。若未来出现位图与实际配对能力不符，按可重复的配对回执/故障阶段增加 G2 事实；回滚为 UNKNOWN 探测路径。 |
| C3G-A02 | `iap2/ReceiverProfile.kt` `classify`; G1 | 两份 iAP2 收/发清单声明 0x5702/0x5703 任一则 LEGACY；两份清单合计至少 10 项且没有旧协议标识则 NEW；其余稀疏或缺失清单均 UNKNOWN。NEW 跳过旧凭据请求；UNKNOWN 仍走旧凭据请求及超时救援。 | `wifiGenLegacyWhenListsDeclareOldProtocol`、`wifiGenNewWhenFullListsLackOldProtocol`、`sparseSendListAloneStaysUnknown`、`emptyOrMissingListsStayUnknown`、BMW 完整清单正例、Porsche 降级清单反例。#69 的 Audi/SAIC 成对反例见 `C3G-P01`。 | “完整”目前以数量阈值代理，未发现其适用于所有协议栈的完备性证明。候选仅可在新增独立完整性证据和跨身份负例后单独评估；误判风险是跳过必需的 0x5702。回滚为 UNKNOWN 并保留 0x5702。 |
| C3G-A03 | `iap2/ReceiverProfile.kt` `linkGenerationOf`; G3（诊断画像） | `manufacturer` 含 delphi、`model` 含 audi、收发清单均存在且合计 1–9 项，输出 CLASSIC_MIB3；否则 EVENT_LINK。发生在蓝牙 0x1D01 后。当前 `VirtualIap2Link` 对两代均在连续 marker 后升级控制协商，代际不再改变 marker 动作。 | `delphiAudiWithSparseListsIsClassicMib3`、缺字段/完整清单/非 Audi Delphi 负例；`VirtualIap2LinkTest.markersEscalateRegardlessOfGeneration`。Audi marker 早期推论已被 `ReceiverProfile.kt` 的 2026-10-23 复核记录推翻。 | 当前是保留的画像/日志标签，不应描述为仍生效的 Audi 协议例外。候选可单独审查删除无行为差异的代际标签；若未来有真实分派，必须重新证明谓词。回滚是恢复纯诊断枚举，不改现有 marker 流程。 |
| C3G-A04 | `ReceiverCompatibility.kt` `resolve`; G1 | 统一配对/MFi feature 置位时不提前发 standalone `/auth-setup`；否则声明 MFi SAP 或手动策略要求 iPhone 顺序时在初始 SETUP 前执行。实际 features 在预设覆写之后重新计算并优先。 | `genericPresetStillUsesAdvertisedStandaloneMfiAuthSetup`、`protocolCapabilitiesTakePrecedenceOverReceiverNameAndStackVersion`。 | 可泛化范围仅为 feature 位与既有协议时序。不得让 Generic 关闭能力已声明的认证；出现接收端失败时须保留普通 pairing 负例。回滚到按 features 探测认证，不删除能力门控。 |
| C3G-A05 | `ReceiverCompatibility.kt` `resolveDetected`; G3 | 型号 `WinPlay`、厂商 `Roylyl`、EA `io.github.roylyl.winplay` 三项同时匹配才标记 WINPLAY 家族；阶段为端点画像与诊断策略。家族标签本身不替代固件检查。 | `receiverMatrixKeepsRulesSeparate`、`namesAndUnverifiedVersionsCannotEnableDestructiveExceptions`；WinPlay 源码版本证据见本文件既有例外记录。 | 单独保留可核验的 EA/型号组合；仅名称或 EA 缺失不得升级为专用协议行为。仿冒/可配置身份可能错误分类，回滚为 GENERIC 家族。 |
| C3G-A06 | `ReceiverCompatibility.kt` `resolveDetected`; G3 | C3G-A05 且 0x1D01 firmware 恰为 1.2.4 或 1.2.5 时，设置 NETWORK_HANDOFF；只在 RECORD 成功及网络 iAP 认证完成后允许 BT 交接保护。固件名单不含后续版本。 | `ReceiverCompatibilityIntegrationTest.handoffNeedsRecordAndNetworkAuthenticationAndIsClearedOnClose`、`bothBluetoothClosePathsHonorConfirmedNetworkHandoff`；WinPlay V1.2.4/V1.2.5 源码及 2026-10-27 设备对照见 `CARWITH-ENTRY-FINDINGS.md`。 | 候选可按固件单独扩展，需新增该固件的身份声明与交接时序证据；1.2.5 标签实际自报值与应用版本不一致的边界已登记。风险是过早退休蓝牙或把未知版本当作已验证。回滚仅删除未核验固件号。 |
| C3G-A07 | `ReceiverCompatibility.kt` `resolveDetected` → `AirPlayClient.runSetup`; G3 | 与 C3G-A06 相同的精确画像要求真实 Bluetooth deviceID；占位地址时在发初始 SETUP 前中止本次连接。它与 NETWORK_HANDOFF 是两个不同的副作用。 | `ReceiverCompatibilityIntegrationTest.winPlayRejectsPlaceholderIdentityBeforeOpeningSetupResources`；同一 WinPlay 过滤证据见 A06。Audi/DiPlay 不校验真实值的代码注释是负例，不构成它们不需要身份的普遍证明。 | 只扩展到有设备过滤证据的版本。回滚为拒绝策略只作用 WinPlay；不得用手填值或他牌行为推导全局必填。 |
| C3G-A08 | `ReceiverCompatibility.kt` `resolveDetected`; G3 | 0x1D01 名称等于 DiPlay 且 EA `com.shilapi.xcertplay` 同时命中，才设 DIPLAY 家族；并非只凭 CARLINKIT 证书或显示名。 | `receiverMatrixKeepsRulesSeparate`、名称/未核验版本负例；DiPlay 配置源码证据见本文件例外条目。 | 固定身份组合，配置字段可能变化；新版本先作为未核验身份。回滚为 GENERIC，不扩大到所有测试台或 CARLINKIT 接收端。 |
| C3G-A09 | `ReceiverCompatibility.kt` `resolveDetected`; G3 | C3G-A08 且 0x1D01 firmware 恰为 wire `0.1.0` 时才开启 pairing 失败后的蓝牙退役重试；不是应用发行版本字段。 | `receiverMatrixKeepsRulesSeparate`、`namesAndUnverifiedVersionsCannotEnableDestructiveExceptions`、`timeoutAndResetNeverAuthorizePlaintextOrUnknownBluetoothRetirement`。 | 需逐固件审查，且 pairing 退役许可不能合并成明文降级许可。风险是未知版本主动断 ACL。回滚只关闭未核验版本的 retry。 |
| C3G-A10 | `ReceiverCompatibility.kt` `resolveDetected`; G3 + 手动开关 | 代码命中范围：仅 AUTO、厂商归一化后严格等于 chery、用户开关 `cheryDisableBluetooth` 开启时，`releaseBluetoothAfterSetup=true`，AirPlay 会话 SETUP 后请求关车机蓝牙；默认关闭。同条件不改变配对失败明文路径。 | 设备证据支持范围：2026-11-02 同一辆 2022 艾瑞泽 8 的车机 logcat 证明真 iPhone 与 mcarplay 都会触发 `CarplayService_DisableBluetooth`/`setBtDisable`，会话可继续；mcarplay 的关闭请求在实车复测中生效。`onlyCheryReleasesBluetoothAfterSetup`、`requestedBluetoothReleaseKeepsSessionBeforeVideoStarts` 是 JVM 覆盖。**正例**仅限该车机；**反例/未验证**：其他奇瑞车型/固件、开关关闭、非 CHERY 身份均没有“请求关蓝牙”证据；“熄火下车可能未恢复车机蓝牙”来自代码注释与 iPhone 收尾 `setBtEnable` 时序的推断，未观察到 mcarplay 实车故障。 | G3 依据：关闭蓝牙是本会话控制命令，features 和本轮事件都不声明该命令是否需要；当前只能按用户开关 + 厂商门控。所需对照：非 CHERY 同开关必须不发、CHERY 开关关闭必须不发、目标车熄火后回车复测 `setBtEnable`。风险是关蓝牙后的恢复生命周期；回滚是关闭开关。 |
| C3G-A11 | `ReceiverCompatibility.kt` `resolveDetected` → `AirPlayClient.runSetup`; G3 | 代码命中范围：厂商严格等于 chery 时解析本机 Wi-Fi 地址并写入初始 SETUP `macAddress`；其他接收端保留占位值。通道是 AirPlay 控制 SETUP。 | 设备证据支持范围：2026-11-02 20:57–22:01 同车行车实测，改后车机 `mAutoReConnectMacAddress` 与本机热点终端 MAC 一致，占位值问题消失；改前同字段记录占位值，且占位值下会话也能建立并运行约 45 s。**正例**仅该车/该固件；**反例/边界**：占位值不是本车连接的必要条件，真实 MAC 会话运行 1661 s，其他接收端是否校验无对照。`cheryPresetEnablesCheryRulesOnUnknownReceiver` 只覆盖手动开启。 | G3 依据：auto-reconnect 地址是接收端私有持久化行为，不在 features 中。所需对照：其他 CHERY 车型/固件、非 CHERY 保持占位且正常、目标车重连确认使用该 MAC。风险是泄露本机 Wi-Fi MAC 或写入错误接口；回滚为仅 CHERY 不发送真实地址。 |
| C3G-A12 | `ReceiverCompatibility.kt` `resolveDetected` → `AirPlayClient.startIapTunnel`; G3 | 代码命中范围：厂商严格等于 chery 时跳过 AirPlay type-130；不依赖 Wi-Fi 代际、型号或 srcvers。 | 设备证据支持范围：2026-11-02 艾瑞泽 8 车机记录 `### Unsupported stream type: 130`，真 iPhone 从不请求该流类型；不建 type-130 的修改包实测不再出现该行。**但同轮 +20 s 的 `_PerformPeriodTasks` SIGSEGV 仍复现，type-130 崩溃假设已被否定**，所以只能证明“避开本车机已知不支持的流类型”，不能证明修复崩溃或对其他接收端无副作用。`receiverMatrixKeepsRulesSeparate` 覆盖策略分离；#62 MBUX 的无应答/reset 是不同协议栈与故障阶段。证据见 `CARWITH-ENTRY-FINDINGS.md` 2026-11-02 艾瑞泽 8 条目（`Unsupported stream type: 130` 与不建 type-130 复测）。 | G3 依据：type-130 支持未在 0x1D01/features 中声明，只有该车机日志给出 Unsupported。所需对照：其他 CHERY 车型/固件同跳过、非 CHERY 保留 type-130 正常、目标车长时稳定性。风险是误删其他车机可用的隧道；回滚只移除该跳过。 |
| C3G-A13 | `ReceiverCompatibility.kt` `resolveDetected` → `AirPlayClient` client headers; G3 | 代码命中范围：厂商严格等于 chery 时控制请求增加 X-Apple-Client-Name 与 X-Apple-ProtocolVersion。发生在 AirPlay RTSP 请求构造阶段。 | 设备证据支持范围：2026-11-02 22:57–22:58 同车复测，加头后车机记 `session started: From=iPhone`，此前为空；同轮 +20 s 崩溃仍复现，故头部不是崩溃修复。**正例**仅该车/该固件；**反例**：非 CHERY 路径不加头也能工作，说明并非所有接收端要求；其他 CHERY 固件未测。`receiverMatrixKeepsRulesSeparate` 覆盖策略分离。 | G3 依据：头名和来源是通用协议内容，但“哪些接收端要求 `From=iPhone`”未被 features 声明。所需对照：其他 CHERY 固件、非 CHERY 加头负例（确认不改变行为）。风险是发送非本机身份字段；回滚只移除该头部开关。 |
| C3G-A14 | `ReceiverCompatibility.kt` `iphoneAuthSequence` → `PairingClients`/`AirPlayClient`; G3 | 代码命中范围：CHERY 或手动 CHERY 将 HKP 初始类型设 0，并在初始 SETUP 前走 `/auth-setup`；最终 unified-MFi feature gate 仍压过提前认证。 | 设备证据支持范围：2026-11-02 23:04–23:12 同车复测，车机记 `pair-setup HK, type 0` 与 `MFiSAP_Exchange`，此前为 `type 2`；同轮 +20 s 崩溃仍复现。**正例**仅该车/该固件；**反例**：`genericPresetStillUsesAdvertisedStandaloneMfiAuthSetup` 证明能力位优先，非 CHERY 没有同样的 HKP 顺序需求证据。 | G3 依据：HKP 类型和提前 auth-setup 不是声明能力；features 只区分 unified/standalone MFi。所需对照：其他 CHERY 固件、非 CHERY 同 HKP 负例。风险是认证顺序与栈实际能力不合；回滚恢复默认 HKP 类型和时序。 |
| C3G-A15 | `ReceiverCompatibility.kt` `pinnedMfiChallengeLength`; G3 | 代码命中范围：自动 CHERY 身份固定 32B，蓝牙与 AirPlay type-130 隧道 iAP2 都只发一次、不学习；手动奔驰另有 32B 覆写，见 M49。 | 设备证据支持范围：2026-11-02 全天车机日志和手机日志显示该车为 MFi Auth 3.0 芯片；20B 首发使认证线程挂 35–37 s 并排队，32B 一次约 0.45–0.55 s 通过；23:36 复测蓝牙与隧道 32B 均成功。`receiverMatrixKeepsRulesSeparate`、`VirtualIap2LinkTest.pinnedChallengeIsSentOnceAndNeverQueuesMore` 覆盖策略和发送次数。**正例**仅该车/该固件；**反例/边界**：其他 CHERY 固件、非 CHERY 的 20B 记忆路径（P03/P04）没有 32B 需求。 | G3 依据：MFi 长度不由 0x1D01 声明，且首发 20B 的挂起使本连接来不及完成学习。所需对照：其他 CHERY 芯片/固件、非 CHERY 固定 32B 负例。风险是固件升级后固定长度失效；回滚恢复记忆/基线轮换。 |
| C3G-A16 | `ReceiverCompatibility.kt` `arrizo8ConnectWindowHint` → `SessionController.isArrizo8Fingerprint`/`currentReceiverUsesArrizo8Hint` → `ConnectionProgress.ARRIZO8_CONNECT_WINDOW_MS`/`MainActivity` 诊断提示; G3（提示，不改协议） | 代码命中范围：厂商归一化后严格 `chery`、model 严格 `tiggo`、srcvers 严格 `320.17.7` 三项同时命中才置位；`SessionController` 用该字段给出 `currentReceiverUsesArrizo8Hint()`，`MainActivity` 在 `ConnectionProgress.ARRIZO8_CONNECT_WINDOW_MS`（30 s）时选择 CHERY 专用重置提示，不改变连接或重试。 | 测试：`ReceiverCompatibilityTest.arrizo8HintMatchesTheObservedCheryIdentity` 有目标正例（含首尾空格归一化）、manufacturer/model/srcvers `320.17.8`/`null` 负例，并断言 Generic 保留该字段。设备证据分栏：2026-11-28 `CHERY / Tiggo / 320.17.7` 车主报告只能证明该身份组合以及 1280×720/1920×720 触摸与显示现象，**不能佐证重置提示或 30 s 连接窗口**；30.002 s 窗口计时来自 2026-11-06 艾瑞泽 8 固件/协议报告（车机 `TimerThread begin`）和 `CARWITH-ENTRY-FINDINGS.md`/`ARRIZO8-PROTOCOL-REGRESSION.md`，属于协议报告而非 mcarplay 实车复测。**提示在设备上是否按预期显示仍待验**；其他奇瑞车型/固件无证据。 | G3 仅用于提示：通用 G0/G1/G2 无法从协议事实判断“何时该提示车机重置”，且不能把 2026-11-28 触摸报告当作提示证据。所需对照：目标车实车观察 30 s 提示；其他 CHERY 车型/固件负例；同型号其他 srcvers 负例。风险是版本更新后错过提示或误提示；回滚移除提示。 |
| C3G-A17 | `ReceiverCompatibility.kt` `VW_MODEL`/`reconnectOnStreamingInvite` → `ScreenOwnership`; G3 | 代码命中范围：归一化 model 符合 `vw` 加四位数字即可；厂商不匹配不阻止；只有正在推流时的 `GET /ctrl-int/1/connect` 邀请才触发退役/重连，非推流只记日志。 | 设备证据支持范围：VW4131（ID7，2026-11-04）报告称推流中邀请无人响应、约 18 s 后黑屏；VW4211（Passat 2025，2026-10-31 与 2026-11-03）记录邀请、主屏回切和重连现象，厂商字段为 Toppower。`onlyVolkswagenModelsReconnectOnStreamingInvites` 覆盖条件，两份报告都注明未做修复后实车复测。**正例**仅这两个型号/报告；**反例/边界**：型号正则比观察值宽，其他品牌迟到邀请不证明同根因，其他 VW 型号/固件无正例。证据见 `CARWITH-ENTRY-FINDINGS.md` 2026-11-04 VW4131 与 2026-10-31/11-03 VW4211 条目。 | G3 依据：邀请发生在推流中是可观察运行时事件，本可做 G2，但现有跨品牌反例不足以证明同一谓词安全，故先保留精确型号门控。所需对照：非 VW/未知型号推流中邀请负例、其他 VW 型号/固件正例、同一 G2 谓词的跨身份验证。风险是误重连其他 VW 型号；回滚关闭该重连字段。 |
| C3G-A18 | `ReceiverCompatibility.kt` `preferVehicleResolution` → `CarWithVideoNegotiation`; G1 | 所有自动接收端开启策略；只有本轮 `/info displays[0]` 几何合法时，`0x18052` 才声明 `DISABLE_RESOLUTION_OPTION=1` 并精确请求车机尺寸。缺几何沿用 1920 长边且不带该项。手动 Generic 关闭。 | `ReceiverCompatibilityTest.vehicleResolutionIsAutomaticForEveryReceiverExceptTheGenericPreset`、`CarWithVideoNegotiationTest`；#127 记录 2560x1200 通用几何原因；WinPlay 台架与 Mercedes 实车的证据边界分列在既有记录中。 | 行为条件是本轮几何而非品牌，可继续复用该能力事实。CarWith 可能静默回退 SPS，尺寸请求被采纳不等于实际编码尺寸；回滚是关闭策略但保留旧尺寸安全界限。 |
| C3G-A19 | `ReceiverCompatibility.kt` `bicvGseEv3`/`autoRequestCarplayUi`; G3 | Auto 模式下厂商 bicv、型号 gse,ev3,suv、srcvers 475.8.3、firmware mica3a01 四项同时命中；会话建立后若主屏非手机持有，先请求 CarPlay UI，再沿用户请求路径取回主屏。 | 根因证据是 MICA3A01 `/info` 把 initialPermanentEntity 固定报为车机且不主动发 requestUI；`autoRequestCarplayUiIsLimitedToObservedBicvMicaReceiver` 覆盖身份条件。2026-11-24 记录见 `CARWITH-ENTRY-FINDINGS.md`，没有策略修正后的实车复测。 | 候选考虑以实测初始 modes / permanent entity 与本轮 UI 事件形成运行时门槛；只有静态“车机持屏”不一定足够。风险为自动抢占主屏；回滚关闭该精确身份策略。 |
| C3G-A20 | `ReceiverCompatibility.kt` `roewe490`/`transcodeFromStart`; G3 实验 | 厂商 SAIC 或以 saicmotor 开头、model roewe、srcvers 490.0 同时命中，首帧起 Baseline 转码并按 maxFPS 限帧；仅用于透传白屏的单行为验证。 | 根因候选是透传 High Profile + CABAC + Level 5.1、源 FPS 53–57 超过 `/info maxFPS=30`，且车机不发 forceKeyFrame 而停在占位层；`transcodeFromStartIsLimitedToObservedSaicRoewe490Receiver` 覆盖谓词。2026-11-28 单车实验报告见 `CARWITH-ENTRY-FINDINGS.md`，不代表新设备支持声明。 | 候选按可观察的 profile/level、源 FPS 超过 maxFPS 且严格接收行为做单变量 G1/G2 验证，不以“黑屏”症状泛化。成本是手机编码/延迟和热量；回滚关闭首帧转码。 |
| C3G-A21 | `ReceiverCompatibility.kt` `roewe490`/`screenReturn=NO_REBUILD`; G3 | 与 A20 相同身份，但独立决定车机交还主屏后用户重新请求时不 TEARDOWN/重建屏幕流。使用点在 `ScreenOwnership`，与首帧编码器选择无关。 | 根因候选是 #150 重进时重建屏幕后车机连续反向发 changeModes 收回主屏；`CARWITH-ENTRY-FINDINGS.md` 2026-11-28 荣威条目记录该循环，明确 NO_REBUILD 尚待实车复测。自动转码测试不证明回屏修复。 | #150 的八次 changeModes 反弹与透传 High Profile/高 FPS 是不同阶段、不同根因；相似白屏不能合并 A20/A21。回滚恢复正常的屏幕流重建。 |
| C3G-A22 | `ReceiverCompatibility.kt` `transcodeOnGeometryMismatch`; G2（用户实验） | 用户实验开关为真且本轮实际 SPS 尺寸不同于合法 `/info` 主屏几何时，首个源帧就转码；自动默认关，Generic 显式清除。阶段在 CarWith 首帧之后。 | 根因尚未确认；该开关用于检验严格接收端或 CarWith 静默回退 SPS 的假设。`transcodeOnGeometryMismatchIsOptInAndClearedByGenericPreset` 覆盖开关和实际尺寸门槛，文档注明尚无实车复测。 | 可按尺寸不符和本轮主屏几何作实验；不得把静默要帧风暴本身推成码流缺陷。负例是尺寸相同、无合法几何。回滚关闭 prefs 开关。 |
| C3G-A23 | `ReceiverCompatibility.kt` `transcodeOnAspectMismatch`; G1 + G3 边界 | 自动策略对除 WinPlay/DiPlay 以外接收端为真；仅本轮几何合法且源画面宽高比比车机流高逾 10% 时首帧转码。按策略字段调用 `AttemptScreenPlanFactory` 和 `VideoSender`，不是车型名进入编码循环。 | `automaticAspectTranscodeIsPolicyControlledAndExcludesSoftwareReceivers`、`TranscodePolicyTest.widerSourceAutomaticallyTranscodesOnlyForLargeRatioChanges`；奇瑞 1920x720/1280x720 的现有报告。 | G1 几何谓词可复用；软件端不转码是已知 G3 排除，不能假定所有软件接收端都自行缩放。风险为裁切、宽高比细小差异引入不必要转码。回滚关闭自动 aspect 字段。 |
| C3G-A24 | `ReceiverCompatibility.kt` `claimScreenOnExplicitStart` → `ExplicitStartScreenClaim`/`ModeArbiter`; G2 | 用户明确启动本轮且待消费租约有效；若初始 modes 主屏不归手机，沿 `userInitiated` 路径尝试取屏，仅主屏，约束大于 500 保持车机归属；若已归手机，只等待首个资源声明确认本次意图。自动启动和手动 Generic 不触发。优先级为本轮状态和仲裁约束，不看接收端身份。 | 已合入 #196。`ExplicitStartScreenClaimTest.sharedPolicyAppliesAcrossReceiverIdentitiesWithGenericOptOut`、Audi/GS3/未知/他牌身份、自动启动、租约清理及高约束负例；`CARWITH-ENTRY-FINDINGS.md` 2026-12-03 节引用 Audi 3810 初始 modes 与 requestUI，以及 GS3 相同运行时条件。Audi 尚未在该改动后复测；也没有证据表明接管后一定能解码显示。 | 作为 G2 对照保持“同一轮显式意图 + 初始主屏归属 + 仲裁门槛”，不能从 Audi 黑屏直接外推到视频解码问题。回滚为不在手动启动时主动取屏，保留用户点击后既有路径。 |
| C3G-A25 | `ReceiverCompatibility.kt` `bluetoothLossAction`; G2 状态机，含 G3 许可 | 仅本轮已释放蓝牙、视频已运行、WinPlay 网络交接已准备好、或 GS3 初始 SETUP 写出交接窗口已开始时保留网络会话；其余 BT 断开结束会话。ACL 与 RFCOMM 调用者共用此判断。调用前 `SessionController.bluetoothDisconnectAction` 还先检查 `ReceiverDetectionRuntime.awaitingProfileTrial`：P08 在探测阶段按配置一次性 `DISCONNECT_PROFILES` 后开 5 s 窗口，窗口内蓝牙断开直接保留网络会话，不走下面策略。 | `liveMediaSurvivesBluetoothLossForEveryFamily`、`onlyConfirmedBootstrapReceiverCanReleaseBluetoothBeforeVideoStarts`、两条 close path 集成用例；GS3 setup handoff 测试。P08 的状态确认由 `ReceiverDetectionTest.bluetoothDisconnectIsRememberedOnlyWithPositiveTrialEvidence` 覆盖；`Iap2BluetoothClient` 在 `DISCONNECT_PROFILES` 时调用 `profileTrialStarting/profileTrialCompleted`，`SessionController.bluetoothDisconnectAction` 读取 `awaitingProfileTrial`，但**未发现直接断言该短路保留会话的测试**。 | “视频运行仍继续媒体”是跨身份运行事实；预视频交接许可仍局限 WinPlay/GS3 规则，P08 另有 5 s 探测窗口。不要合并所有 BT 断开症状。负例是无视频、无交接窗口、trial 过期；回滚针对相应许可，保留通用已运行媒体规则。 |
| C3G-A26 | `ReceiverCompatibility.kt` `pairingFallback`; G1/G2/G3 | keys 已建或 pairing forbidden/403 时任何 fallback 均禁；只有无配对声明、明确不支持或策略宣告 plain 才走明文；普通失败只由用户实验开关覆盖；DiPlay 退役重试另看 A09。阶段为 AirPlay pairing/SETUP 回退。 | `timeoutAndResetNeverAuthorizePlaintextOrUnknownBluetoothRetirement`、`forbiddenPairingBlocksEveryFallbackIncludingKnownBenchException`、`explicitUnsupportedPairingPermitsPlainSession`。 | 不把 403、超时、reset 混作一个故障。扩大用户试验开关会降低安全性及协议正确性；回滚始终回到无自动明文失败回退。 |
| C3G-A27 | `ReceiverCompatibility.kt` `memoryKey`; G2（局部学习作用域） | 必须同时有 receiverInstance、公示型号和厂商；哈希再包含规范化身份、固件、features、srcvers、EA 集合及音频能力指纹。缺稳定字段为 null，不共享 unknown 键。用于本车机兼容记忆/音频 profile，而非协议身份验证。 | `audioMemoryIsScopedToFirmwareStackAndCapabilities`、`switchingReceiverNeverKeepsPreviousSoftwareRules`、`policyDiagnosticsDoNotContainRawDeviceIdentity`。 | 能力/固件变更会切新记忆，可能丢弃可复用档位；没有实例键则不保存。风险是身份字段被接收端改写导致未命中。回滚为不读取该摘要记忆，不能降为跨未知接收端共享。 |
| C3G-A28 | `ReceiverCompatibility.kt` `prefersOra03DirectDiscovery` → `SessionController`/`CtrlInviteGate`; G3 | 仅 AUTO；蓝牙厂商 gwm/model `ora es11`，`sendIds`（车机声明“会发送”）含 0x5703、不含 0x4301，`receiveIds`（车机声明“可接收”）含 0x5702；mDNS 同时报 model `ora es11`、fv `n220346.2`、srcvers `365.10.2`。按代码语义：0x5703 是车机发来的热点凭据，0x4301 是车机发来的 Wi-Fi 配置，0x5702 是本机向车机请求凭据。因此这里不是“收到/没收到”0x5703 或 0x4301，而是车机**声明会发 0x5703、未声明会发 0x4301**；观察到的实际收包不参与该谓词。任一清单为 `null`（能力信息缺失）、`sendIds` 缺 0x5703 或含 0x4301、`receiveIds` 缺 0x5702 时条件整体为 false，直接回通用邀请等待，不会把“清单缺失”当成“车机没发”。只改变 CarPlay ctrl 邀请等待/直连发现窗口，不改凭据内容。 | `ora03DirectDiscoveryRequiresMatchingBluetoothAndMdnsEvidenceInAutoMode` 覆盖目标及 manufacturer/model/`sendIds` 加入 0x4301/`receiveIds` 为空/mDNS 三项/preset 负例；`CtrlInviteGateTest.oraDirectPathGivesLateInvitePriorityBeforeFirstFallback` 固定 ORA 直连窗口；2026-11-17 ORA 03 报告见 `CARWITH-ENTRY-FINDINGS.md`。 | 两种身份来源必须同时吻合，缺任何一项回到通用邀请等待；“未声明 0x4301”不等于确认车机不会发，也不等于其他 GWM/ORA 固件同形。其他车机迟到邀请是潜在相似行为但不证明相同根因。回滚为通用 ctrl 邀请门控。 |
| C3G-A29 | `ReceiverCompatibility.kt` `classifyReceiverIdentity`/`receiverIdentityDecision` → AirPlay identity prompt; G3（UI提示） | 仅已知的 GWM/ORA ES11 + N220346.2 + 365.10.2 分类为 EXPECTED；OEM/OEM MODEL/0.0.1 + 365.10.2 分类 GENERIC；有确认记录时显示 generic warning，没有记录且 expected 时才记住 expected。缺字段/其他值为 OTHER。 | `ora03IdentityRecognizesOnlyTheObservedVehicleAndGenericSignatures`、`genericIdentityWarnsOnlyAfterConfirmationAndClearsOnNewEvidence`；`CARWITH-ENTRY-FINDINGS.md` 2026-11-17 ORA identity change records。 | 这只改变身份确认提示，不是连接兼容判定。软件固件更新会改变提示，不能仅凭提示身份改写策略。回滚清除该 warning/remember 行为。 |
| C3G-A30 | `ReceiverCompatibility.kt` `rules` 与 `describe`; 待确认（诊断一致性，计入 32 条，不另计） | `rules` 固定标签是日志，不参与协议分支；Generic 在 `applyPreset` 清 25 个策略字段（`bluetoothRole`、`allowBluetoothRetireRetry` … `screenReturn`），`rules` 却只过滤 explicit-start、geo experiment、两条 Roewe 标签，并追加 `manual.generic`。**Generic 不清 `family`、`linkGeneration`、`arrizo8ConnectWindowHint`**：自动识别到的 CLASSIC_MIB3 家族/代际、以及 Chery Tiggo 320.17.7 的连接窗口提示仍会保留在诊断中。其他已覆写的 Chery/VW/WinPlay/DiPlay/BICV 标签、协议家族标签也可继续出现在诊断里。 | 根因是规则标签与覆写后的 Policy 字段没有保持同一真值，可能造成诊断误读。`VehiclePresetTest.genericPresetDisablesDetectedExceptions` 只断言 `releaseBluetoothAfterSetup`、`sendAppleClientHeaders`、`preferVehicleResolution`、`pinnedMfiChallengeLength` 和 `manual.generic` 五项，不覆盖其余 21 个字段；其余字段依据 `applyPreset` Generic 分支代码或各自测试，见 M 行。`VehiclePresetTest.mercedesMbEPresetRefusesOtherManufacturersButVehicleResolutionIsUniversal` 另断言 Generic 的 `usePanelVideoGeometry`、`offerHevc`、`repeatScreenModesDeclaration`、`skipScreenHidArming`；`ReceiverCompatibilityTest.arrizo8HintMatchesTheObservedCheryIdentity` 已断言 Generic 保留 `arrizo8ConnectWindowHint`。`family` 和 `linkGeneration` 仅由 `applyPreset` 未覆写该字段的代码支持，未发现直接断言。`policyDiagnosticsDoNotContainRawDeviceIdentity` 只验证不写身份原文。 | 修复建议单独让标签反映“已应用策略”，否则日志可能把已关闭规则显示为命中，阻碍现场因果判断；过度清理也会丢失原始能力事实。回滚保持当前 `rules` 作为画像标签并明确区分决策结果；保留上述三个非策略画像字段作为诊断事实，其中 `arrizo8ConnectWindowHint` 已有测试，`family`/`linkGeneration` 缺直接测试。 |
| C3G-A31 | `ReceiverCompatibility.Policy.offerMainBufferedAudio` → `AirPlayClient.runSetup`; G0（已实施：发送端实现门控） | `Policy.offerMainBufferedAudio` 仍表达接收端策略意图；`runSetup` 以 `intent && SENDER_IMPLEMENTS_BUFFERED_AUDIO` 决定初始 SETUP 能力集。本端只有 UDP type 100/102 实时音频，实现事实为 `false`，因此所有身份（含自动与手动预设）都不提议 type-103；手动奔驰的意图仍为 `false`。语音/提示音与视频能力集不变。 | HyperCar 同车机成功日志 `mainBuffered_proposed=false`；mcarplay 无 type-103 发送端实作或成功回归。#164 §6 是能力声明与实现对齐的规划背景。L1/L2 由 `MainBufferedAudioOfferTest` 与 `MainBufferedAudioCapabilityReplayTest` 覆盖。 | 已从通用 SETUP 撤回未实现提议，并对未知身份、CHERY/VW/WinPlay/MIB3 和手动奔驰做了门控矩阵；自动策略的意图为 `true` 正是被能力门控压制的负例。type 100/102、仅视频与动态补启保持独立。L3 音频对照通过前不宣称设备通过。回滚/实验：仅当真正实现 type-103 后将 `SENDER_IMPLEMENTS_BUFFERED_AUDIO` 置为 `true`；策略层撤回可独立保留。 |
| C3G-A32 | `ReceiverCompatibility.Policy.offerHevc` → `AirPlayClient.runSetup`; G0（#216/C3-4V 已收敛） | 默认对所有自动身份撤回 HEVC（#169 起默认 false）；#216 把“接收端声明 ∩ 本端可发送”固化为策略层硬约束，手动预设、兼容记忆和线级调用都不能覆盖。发生在初始 AirPlay SETUP。 | 本端三条发送路径（CarWith H.264 透传、Surface AVC 硬编、手机端 AVC 转码）均只输出 H.264；#216 的跨接收端矩阵、未知/已知接收端、三种声明状态和虚拟接收端 avcC 出流回放见下文 2026-12-13 C3-4V。 | 已按 G0 收敛：本端能力优先，不再依赖单接收端默认值；回滚为撤回 `LocalVideoCapability` 硬约束并恢复调用侧提议位。未来实现 HEVC 后仍须同时满足接收端声明。 |

### 手动车型预设：逐字段记账（56 条）

所有手动字段都在自动策略之后覆盖。除奔驰冲突守卫外，预设不是身份认证：用户可以给未知接收端手动套用实验。GENERIC 的 M01–M25 共同根因/目的，是用户主动请求协议基线以隔离自动策略；每一行仍单独记覆写字段，具体被清除的行为和根因证据引用 A 行。CHERY、VW、WinPlay、DiPlay、GS3 和 Mercedes 行逐项承接对应设备/第三方报告；未经实车或比较证据确认的手动实验明确标为待确认。文件、主要调用者和汇总测试为 `compat/ReceiverCompatibility.kt` `applyPreset()`、`VehiclePreset.kt`、`AirPlayClient`、`ScreenOwnership`、`BtSession`、`AttemptMediaStartup`、`AttemptScreenPlanFactory` 与 `VehiclePresetTest`。

| ID | 预设字段/独立行为；分类 | 谓词、阶段、优先级 | 证据/覆盖 | 候选、风险和回滚 |
| --- | --- | --- | --- | --- |
| C3G-M01 | GENERIC `bluetoothRole`; G3 关闭专用例外 | 手动 Generic 强制 KEEP_DURING_BRINGUP，盖过 WinPlay network role。BT 生命周期。 | 根因/目的为手动基线对照，取消身份例外，不否定视频运行后的公共 BT 保护。该字段由 `applyPreset` Generic 分支代码直接赋值；`genericPresetDisablesDetectedExceptions` 未断言本字段。 | 不会改变视频已运行后的通用 BT 保护；回滚恢复自动 role。 |
| C3G-M02 | GENERIC `allowBluetoothRetireRetry`; G3 | 强制 false，盖过 DiPlay 0.1.0 重试。配对失败阶段。 | 仅由 `applyPreset` Generic 分支代码赋值；`genericPresetDisablesDetectedExceptions` 未断言本字段。`timeoutAndResetNeverAuthorizePlaintextOrUnknownBluetoothRetirement` 覆盖退役重试的安全边界，但不直接测试 Generic 覆写。 | 回滚恢复自动检测结果；不应将明文降级与此合并。 |
| C3G-M03 | GENERIC `requiresRealBluetoothIdentity`; G3 | 强制 false，盖过 WinPlay deviceID 预检。初始 SETUP 前。 | 仅由 `applyPreset` Generic 分支代码赋值；`genericPresetDisablesDetectedExceptions` 未断言本字段。`winPlayRejectsPlaceholderIdentityBeforeOpeningSetupResources` 覆盖 WinPlay 自动拒绝路径，不对 Generic 字段作断言。 | Generic 用户可能主动绕开已验证过滤，故这是明确回退入口。回滚为自动值。 |
| C3G-M04 | GENERIC `releaseBluetoothAfterSetup`; G3 | 强制 false，即使 CHERY 用户开关为真也不请求断车机蓝牙。SETUP 后。 | `genericPresetDisablesDetectedExceptions` 直接断言本字段为 false；`onlyCheryReleasesBluetoothAfterSetup` 覆盖 CHERY 自动/手动开关边界。 | 不改其他设备自行关蓝牙的事实分支。回滚为自动值。 |
| C3G-M05 | GENERIC `reportWifiMacInSetup`; G3 | 强制 false，移除自动/手动 CHERY 的真实 Wi-Fi MAC。初始 SETUP。 | 仅由 `applyPreset` Generic 分支代码赋值；`genericPresetDisablesDetectedExceptions` 未断言本字段。`CARWITH-ENTRY-FINDINGS.md` 艾瑞泽 8 地址记录只证明 CHERY 自动/手动行为，不覆盖 Generic 覆写。 | 回滚为自动值；风险是该接收端自动重连记录缺本机 Wi-Fi 地址。 |
| C3G-M06 | GENERIC `skipIapTunnel`; G3 | 强制 false，恢复 type-130 基线，覆盖 CHERY 手动或自动跳过。AirPlay type-130 SETUP。 | 仅由 `applyPreset` Generic 分支代码赋值；`genericPresetDisablesDetectedExceptions` 未断言本字段。A12 的 CHERY 记录不覆盖 Generic 覆写。 | 该开关只测试路径，不说明 type-130 在目标车机可用；回滚自动值。 |
| C3G-M07 | GENERIC `sendAppleClientHeaders`; G3 | 强制 false，盖过 CHERY headers。AirPlay 控制请求。 | `genericPresetDisablesDetectedExceptions` 直接断言本字段为 false；A13 的 CHERY 记录只覆盖自动/手动 CHERY 分支。 | 头部缺失可能让特定日志中来源为空；回滚自动值。 |
| C3G-M08 | GENERIC `iphoneAuthSequence`; G3 | 强制 false，盖过 CHERY HKP 顺序；但最终 auth-setup 仍按实际 standalone MFi feature 重算。配对阶段。 | `ReceiverCompatibilityTest.genericPresetStillUsesAdvertisedStandaloneMfiAuthSetup` 直接断言 Generic 的 `iphoneAuthSequence=false`，并验证最终 auth-setup 仍由能力位重算。 | 保留最后能力位优先级，避免用户配置抹掉协议事实；回滚自动顺序。 |
| C3G-M09 | GENERIC `pinnedMfiChallengeLength`; G3 | 设 null，恢复按记忆/冷启动基线试长度；覆盖 CHERY/奔驰 pin。蓝牙和隧道 MFi。 | `genericPresetDisablesDetectedExceptions` 直接断言本字段为 null；pinned 与 memory 测试覆盖记忆路径。 | 可能重新等待一次超时；回滚设 null。 |
| C3G-M10 | GENERIC `reconnectOnStreamingInvite`; G3 | 强制 false，推流中的 VW 邀请不再触发重连。RTSP ctrl invite。 | 仅由 `applyPreset` Generic 分支代码赋值；`genericPresetDisablesDetectedExceptions` 未断言本字段。`onlyVolkswagenModelsReconnectOnStreamingInvites` 覆盖自动 VW/他牌矩阵，不覆盖 Generic 覆写。 | 保留邀请日志；回滚自动值。 |
| C3G-M11 | GENERIC `usePanelVideoGeometry`; G3 | 强制 false，不从奔驰实验 displayPanels 选面板几何，改用 displays[0]。SETUP 显示几何。 | `VehiclePresetTest.mercedesMbEPresetRefusesOtherManufacturersButVehicleResolutionIsUniversal` 的 Generic 段直接断言本字段为 false；`genericPresetDisablesDetectedExceptions` 未断言本字段。#62 对照章节称此根因尚未定谳。 | 不将第三方面板推断传给其他身份。回滚自动值。 |
| C3G-M12 | GENERIC `preferVehicleResolution`; G1 回退出口 | 强制 false，禁用 0x18052 `DISABLE_RESOLUTION_OPTION=1` 精确尺寸策略。CarWith 协商。 | `VehiclePresetTest.genericPresetDisablesDetectedExceptions` 与 `ReceiverCompatibilityTest.vehicleResolutionIsAutomaticForEveryReceiverExceptTheGenericPreset` 都直接断言 Generic 为 false；`CarWithVideoNegotiationTest` 覆盖实际尺寸协商。 | 同时可能让 CarWith 回退固定尺寸；回滚 true/自动值。 |
| C3G-M13 | GENERIC `offerHevc`; G0 已收敛 | 当前基线不再强制 true：Generic 与其它自动/手动预设一样由本端能力收敛为 false（A32）。初始 AirPlay SETUP。 | `VehiclePresetTest.mercedesMbEPresetRefusesOtherManufacturersButVehicleResolutionIsUniversal` 的 Generic 段断言 false；#216 的跨预设矩阵直接断言所有 `VehiclePreset` 均为 false。A32 记录能力提议边界。 | 早期“强制 true”描述已过时；回滚保留本端硬约束，不恢复未实现的 HEVC 声明。 |
| C3G-M14 | GENERIC `repeatScreenModesDeclaration`; G3 | 强制 false，关闭奔驰实验的屏幕 SETUP 前第二次资源声明。RTSP/ModeArbiter。 | `VehiclePresetTest.mercedesMbEPresetRefusesOtherManufacturersButVehicleResolutionIsUniversal` 的 Generic 段直接断言本字段为 false；`genericPresetDisablesDetectedExceptions` 未断言本字段。奔驰预设源自 HyperCar 顺序，不是 mcarplay 实车成功轮。 | 回滚自动值。 |
| C3G-M15 | GENERIC `skipScreenHidArming`; G3 | 强制 false，恢复 `hidSetInputMode`。屏幕 SETUP 前。 | `VehiclePresetTest.mercedesMbEPresetRefusesOtherManufacturersButVehicleResolutionIsUniversal` 的 Generic 段直接断言本字段为 false；`genericPresetDisablesDetectedExceptions` 未断言本字段。奔驰第三方记录仅说明其路径不发命令且仍回传触摸。 | 外车触摸路径可能依赖 arming；回滚自动值。 |
| C3G-M16 | GENERIC `rebuildScreenOnResourceReturn`; G3 | 强制 false，关闭手动奔驰中的屏幕挂起/重建实验。Mode return。 | `ReceiverCompatibilityTest` 与 `VehiclePresetTest` 断言 Generic/未知身份为 false；`ScreenOwnershipTest`、`AttemptMediaStartupTest` 与 `AttemptScreenPlanFactoryTest` 覆盖显式开启及 no-rebuild 门控。 | 回滚到自动值；该实验只应由已登记手动预设开启。 |
| C3G-M17 | GENERIC `iap2InitialMaxOutgoing`; G3 | 重置到协议常量 DEFAULT_MAX_OUTGOING，盖过 GS3 0x7F 窗口。蓝牙建链。 | `ReceiverCompatibilityTest.gs3PresetUsesMarkerFirstAndKeepsNetworkSessionDuringSetupHandoff` 对 AUTO 与 GENERIC 都断言 DEFAULT_MAX_OUTGOING；`genericPresetDisablesDetectedExceptions` 未断言本字段。 | 手动 Generic 可能重新出现 GS3 首轮无帧；回滚自动默认。 |
| C3G-M18 | GENERIC `waitForIap2PeerMarker`; G3 | 强制 false，本方不等待对端 marker。初始 SYN。 | `ReceiverCompatibilityTest.gs3PresetUsesMarkerFirstAndKeepsNetworkSessionDuringSetupHandoff` 对 AUTO 与 GENERIC 都断言 false；`genericPresetDisablesDetectedExceptions` 未断言本字段。 | 与 M17 是不同的窗口/先后行为，应独立试验。回滚自动值。 |
| C3G-M19 | GENERIC `keepNetworkSessionDuringSetupHandoffOnBluetoothLoss`; G3 | 强制 false，SETUP 写出但回应未返回时蓝牙断开不再由 GS3 许可保网。 | `ReceiverCompatibilityTest.gs3PresetUsesMarkerFirstAndKeepsNetworkSessionDuringSetupHandoff` 对 AUTO 与 GENERIC 都断言 false；`genericPresetDisablesDetectedExceptions` 未断言本字段。GS3 setup-handoff 集成测试覆盖许可路径。 | 回滚自动值。 |
| C3G-M20 | GENERIC `claimScreenOnExplicitStart`; G2 关闭入口 | 强制 false，即使明确手动启动且 modes 车机持屏也不自动尝试接管。 | #196、`sharedPolicyAppliesAcrossReceiverIdentitiesWithGenericOptOut` 与 M24 对照。 | 用户可用于负向比较；不得改变自动启动语义。回滚 true。 |
| C3G-M21 | GENERIC `autoRequestCarplayUi`; G3 | 强制 false，关闭 Bicv MICA 精确自动 requestUI。会话初始主屏阶段。 | `autoRequestCarplayUiIsLimitedToObservedBicvMicaReceiver`。 | 回滚自动值。 |
| C3G-M22 | GENERIC `transcodeFromStart`; G3 | 强制 false，关闭 SAIC/Roewe 490.0 首帧 Baseline 转码。 | `transcodeFromStartIsLimitedToObservedSaicRoewe490Receiver`。 | 候选是否按 runtime codec facts 泛化见 A20；回滚 true。 |
| C3G-M23 | GENERIC `transcodeOnGeometryMismatch`; G2 | 强制 false，即使 prefs 实验开关已开启也不按任意 SPS/车机尺寸 mismatch 首帧转码。 | `transcodeOnGeometryMismatchIsOptInAndClearedByGenericPreset`。 | 候选开关与手动 Generic 覆盖不可合并。回滚 prefs 派生值。 |
| C3G-M24 | GENERIC `transcodeOnAspectMismatch`; G1/G3 | 强制 false，停止自动宽高比明显溢出首帧转码；与几何 mismatch 实验不同。 | `automaticAspectTranscodeIsPolicyControlledAndExcludesSoftwareReceivers`。 | 回滚自动值。 |
| C3G-M25 | GENERIC `screenReturn`; G3 | 强制 OFF，清除自动 Roewe NO_REBUILD 策略以及大众手动偏好应用后的回屏动作。 | `screenReturnMatrixCoversAllNinePresetsWithLazyPreferenceRead`、`screenReturnIgnoresDetectedManufacturerAndAutoMode`。 | “OFF”是便于基线对照的回退；回滚由当前手动 VW 偏好或自动策略恢复。 |
| C3G-M26 | CHERY `releaseBluetoothAfterSetup`; G3 | 用户手动 CHERY 时取 `cheryDisableBluetooth` 开关值；该字段只控制 iPhone 风格 disableBluetooth 请求。 | `cheryPresetEnablesCheryRulesOnUnknownReceiver`、`onlyCheryReleasesBluetoothAfterSetup`。 | 手动可套给未知身份，且关闭后不退役蓝牙；熄火恢复风险见 A10。回滚关开关。 |
| C3G-M27 | CHERY `reportWifiMacInSetup`; G3 | 无论接收端身份如何，手动选 CHERY 都发送本机 Wi-Fi MAC。 | `cheryPresetEnablesCheryRulesOnUnknownReceiver`、M05。 | 手动身份错误会把真实 MAC 送给另一端；回滚换 Generic/AUTO。 |
| C3G-M28 | CHERY `skipIapTunnel`; G3 | 手动选 CHERY 即跳过 type-130，不要求 `manufacturer=chery`。 | `cheryPresetEnablesCheryRulesOnUnknownReceiver`、A12。 | 回滚 Generic/AUTO。 |
| C3G-M29 | CHERY `sendAppleClientHeaders`; G3 | 手动 CHERY 即加客户端头，不要求身份匹配。 | `cheryPresetEnablesCheryRulesOnUnknownReceiver`、A13。 | 回滚 Generic/AUTO。 |
| C3G-M30 | CHERY `iphoneAuthSequence`; G3 | 手动 CHERY 即设置 iPhone 配对顺序，最后仍受实际 unified/standalone feature gate 约束。 | `cheryPresetEnablesCheryRulesOnUnknownReceiver`、A14。 | 回滚 Generic/AUTO。 |
| C3G-M31 | CHERY `pinnedMfiChallengeLength`; G3 | 手动 CHERY 即固定 32B，跳过该通道长度学习。 | `cheryPresetEnablesCheryRulesOnUnknownReceiver`、A15。 | 两个接收端都能收 32B 不等于共享根因；回滚 Generic/AUTO。 |
| C3G-M32 | VOLKSWAGEN `reconnectOnStreamingInvite`; G3 | 手动预设把 invite 重连开到 true，无 VW model、firmware 或厂商守卫。 | `otherPresetsApplyTheirFlags`、`onlyVolkswagenModelsReconnectOnStreamingInvites`。 | 人工选择即承担过度匹配风险；回滚关闭 VW 预设。 |
| C3G-M33 | VOLKSWAGEN `withScreenReturnPreference`; G3 手动偏好 | 仅当前 `preset == VOLKSWAGEN` 时惰性读取用户回屏偏好；AUTO 即便识别 VW4211 也不读/不启用。 | `screenReturnMatrixCoversAllNinePresetsWithLazyPreferenceRead`、`screenReturnIgnoresDetectedManufacturerAndAutoMode`、`screenReturnOverlayLeavesEveryOtherPolicyFieldAlone`。 | 该策略原型无实车结果；自动身份不推导手动实验。回滚设为 OFF。 |
| C3G-M34 | WINPLAY 家族字段 `family`; 待确认（仅诊断） | 手动 WINPLAY 把 family 标签设 WINPLAY；没有独立协议调用点只读该标签，行为来自接下列字段。 | `otherPresetsApplyTheirFlags`、`ReceiverCompatibility.describe`。 | 不将标签本身记作“已适配”。回滚只改日志分组。 |
| C3G-M35 | WINPLAY `bluetoothRole`; G3 | 手动 WINPLAY 强制 NETWORK_HANDOFF，不核验 firmware。AirPlay RECORD/网络 iAP 认证后适用。 | `otherPresetsApplyTheirFlags`；自动已核验固件范围见 A06。 | 手动可覆盖未知固件，风险是过早退休蓝牙。回滚为 KEEP_DURING_BRINGUP。 |
| C3G-M36 | WINPLAY `requiresRealBluetoothIdentity`; G3 | 手动 WINPLAY 要求真实 deviceID，无身份/固件匹配守卫。初始 SETUP 前。 | `otherPresetsApplyTheirFlags`、A07。 | 错误预设会阻止其他接收端；回滚 false。 |
| C3G-M37 | WINPLAY `preferVehicleResolution`; G1 | 手动 WINPLAY 设 true；自动目前对所有接收端已为 true，因此该预设在当前流程中通常只是显式重置同值。 | `ReceiverCompatibilityTest.vehicleResolutionIsAutomaticForEveryReceiverExceptTheGenericPreset`、M12。 | 这是兼容选项的无新增作用情况；回滚恢复被覆写的自动值。 |
| C3G-M38 | WINPLAY `transcodeOnAspectMismatch`; G3 | 手动关闭自动宽高比转码，不要求软件产品版本或身份。 | `otherPresetsApplyTheirFlags`、A23。 | WinPlay 台架也记录 CarWith 几何/SPS 不一致；不能据“软件可缩放”泛化到透传 SPS 回退问题。回滚 true。 |
| C3G-M39 | DIPLAY 家族字段 `family`; 待确认（仅诊断） | 手动 DIPLAY 设置 family 标签；真正行为见 M40–M41。 | `otherPresetsApplyTheirFlags`、`ReceiverCompatibility.describe`。 | 回滚只改诊断标签。 |
| C3G-M40 | DIPLAY `allowBluetoothRetireRetry`; G3 | 手动允许 pairing 失败后退役 BT 重试，无固件守卫。 | `otherPresetsApplyTheirFlags`、A09。 | 不能同时开启 plain-session fallback；回滚 false。 |
| C3G-M41 | DIPLAY `transcodeOnAspectMismatch`; G3 | 手动关闭自动 aspect 转码。 | `otherPresetsApplyTheirFlags`、A23。 | 软件端可自行缩放是现有假设，未知软件需负例；回滚 true。 |
| C3G-M42 | CLASSIC_MIB3 `family`/`linkGeneration`; 待确认（仅诊断） | 手动设 CLASSIC_MIB3 并覆盖 generation；当前 `VirtualIap2Link` 对两种代际共用 marker threshold。 | `otherPresetsApplyTheirFlags`、`markersEscalateRegardlessOfGeneration`、`fullMib3HandshakeWithBurstAndSubscriptions`。 | 手动覆盖仅改变画像和日志，不代表当前链路顺序差异；候选可独立移除。回滚恢复输入画像。 |
| C3G-M43 | TRUMPCHI_GS3 `iap2InitialMaxOutgoing`; G3 实验 | 手动预设初始 iAP2 outgoing 窗口设 MAX_OUTGOING_LIMIT（0x7F）。RFCOMM 初始协商。 | `gs3PresetUsesMarkerFirstAndKeepsNetworkSessionDuringSetupHandoff`、IAP2 Bluetooth factory test；GS3 2026-11 报告注明仍待复测。 | 不因 15 轮同一症状即称有效；回滚 DEFAULT_MAX_OUTGOING。 |
| C3G-M44 | TRUMPCHI_GS3 `waitForIap2PeerMarker`; G3 实验 | 手动预设暂缓本方 SYN，等 peer marker 再协商。 | 同 M43。 | 与窗口大小是独立变量；回滚 false。 |
| C3G-M45 | TRUMPCHI_GS3 `keepNetworkSessionDuringSetupHandoffOnBluetoothLoss`; G3 实验 | 只在初始 SETUP 已写出后，延迟回应期间蓝牙丢失时允许继续网络会话。 | `setupHandoffStartsOnlyAfterInitialSetupWriteAndSurvivesDelayedResponse`、失败/拒绝清理测试；GS3 证据尚待复测。 | 不泛化到 RECORD 或凭据到达前任意断蓝牙。回滚 false。 |
| C3G-M46 | MERCEDES_MB_E `manualMercedesAllowed`; G3 守卫 | 若 manufacturer 为空或严格为 mercedes-benz 则放行全部 MB_E 覆写；任意其他已知厂商整体阻挡，仅加 `manual.mercedes-mb-e-blocked`。不核验 model、firmware、srcvers 或 EA。 | `mercedesMbEPresetRefusesOtherManufacturersButVehicleResolutionIsUniversal`、`parseFallsBackToAuto`。#62 对照称 MB_E-P-4，尚无 mcarplay 修复后完整成功实车记录。 | 候选独立审查：空厂商放行使目标范围宽；奔驰厂商任意车型也放行使范围宽。可收紧身份条件但现有证据字段可能缺失。风险是错误应用十条协议字段。回滚为目前已知厂商守卫。 |
| C3G-M47 | MERCEDES_MB_E `usePanelVideoGeometry=false`; 待确认 | 允许时显式保持 displays[0]，不启用 displayPanels 匹配表面几何。AirPlay `/info` 协商。 | `mercedesMbEPresetTogglesVehicleResolutionAndTunnelMfi`、#62 与 HyperCar 对照节；原始面板根因被更精确几何证据削弱，当前已不用 1728 高假设。 | 字段值等于默认值，是显式记账但不改变默认。候选可删除无作用赋值；回滚恢复显式 false。 |
| C3G-M48 | MERCEDES_MB_E `preferVehicleResolution=true`; G1 | 手动奔驰被守卫放行后显式开合法 displays[0] 几何协商；自动策略本来已 true。 | `mercedesMbEPresetTogglesVehicleResolutionAndTunnelMfi`、`ReceiverCompatibilityTest.vehicleResolutionIsAutomaticForEveryReceiverExceptTheGenericPreset`。 | 常规 AUTO 下不产生额外作用。回滚为自动值；不得解读为奔驰实车验证。 |
| C3G-M49 | MERCEDES_MB_E `pinnedMfiChallengeLength=32`; G3 实验 | 手动奔驰允许时蓝牙/隧道都固定挑战 32B，不读写可学习长度。 | `mercedesMbEPresetTogglesVehicleResolutionAndTunnelMfi`、pinned memory tests；#62 两轮 test.4 是组合变更且无画面，不能单独证明该长度有效。 | 与 CHERY 32B 即使值相同，芯片/凭据路径不等于同根因。回滚 null 以恢复测量。 |
| C3G-M50 | MERCEDES_MB_E `absoluteSessionUri`; 待确认/G3 实验 | 会话级 SETUP/屏幕/RECORD/TEARDOWN 使用同一个绝对 URI；只在奔驰预设覆盖。 | `ScreenStreamLifecycleTest.mercedesMbEPresetUsesOneAbsoluteSessionUriForSessionScopedRequests`；HyperCar 对照记录绝对 URI，mcarplay 未证实其必要性。 | 已知其他老固件相对 URI敏感；风险为该实验影响接收端会话路由。回滚相对 URI。 |
| C3G-M51 | MERCEDES_MB_E `offerMainBufferedAudio=false`; G0 能力撤回意图 | SETUP 不提议 type-103。A31 的发送端门控已对所有身份撤回实际提议；该手动字段保留为“即使将来实现也先不提议”的策略意图。 | MBE preset test、HyperCar static logs；A31；`MainBufferedAudioOfferTest`。 | 独立保留可避免将来实现 type-103 后把奔驰重新带回未验证组合；回滚 `true` 只恢复意图，发送端能力为 `false` 时线上仍不提议。 |
| C3G-M52 | MERCEDES_MB_E `offerHevc=false`; G0 已由 A32 覆盖 | SETUP 不提议 HEVC，发送能力与固定 H.264 对齐；该显式 false 赋值保留为预设回滚位，不再承担接收端专属语义。 | MBE preset test、#62 HyperCar H.264/HEVC 对照；A32 与 #216 的全局本端硬约束。规则标签 `manual.mercedes-mb-e.no-hevc` 继续作为诊断/回滚标记。 | 无需独立回滚到 true；本端实现并验证 HEVC 后由 A32 的能力交集统一放行。 |
| C3G-M53 | MERCEDES_MB_E `repeatScreenModesDeclaration=true`; G3 实验 | 在屏幕 SETUP 前额外声明一次 modes；仅已放行的手动预设。 | HyperCar 0.1.0.588 时序记录；mcarplay 与该实验组合未证明因果。 | 需把第二次声明单独做协议回放/实车 A/B；回滚 false。 |
| C3G-M54 | MERCEDES_MB_E `skipScreenHidArming=true`; G3 实验 | 屏幕 SETUP 前不发 hidSetInputMode，仍允许之后 hidSendReport。 | HyperCar 对照有触摸回传；本机没有奔驰修复后的 HID 实车验收。 | 不把第三方实现视作所有奔驰固件行为；回滚 false。 |
| C3G-M55 | MERCEDES_MB_E `rebuildScreenOnResourceReturn=true`; G3 实验 | 主屏让出时挂起并 TEARDOWN 屏幕流、归还后重建；仅在手动奔驰预设开启，`changeModes` 的 bplist 应答也复用该门控。`ScreenOwnership`/`AttemptMediaStartup` 的 lifecycle decision。 | `AirPlayEventChannelReplyTest`、`ScreenStreamLifecycleTest` 与 ScreenOwnership tests；2026-12-06 MB_E-P-4 报告尚未实车复测。 | 资源归还后的重建可重复制造循环；回滚 false。 |
| C3G-M56 | MERCEDES_MB_E `skipIapTunnel=true`; G3 实验 | 手动奔驰即跳过 type-130 隧道，不需要 EA/设备能力证明。 | MBE preset test；#62 证据的成功路径和当前 mcarplay 路径不同，不能认定同 CHERY 原因。 | 需在目标固件独立证明；回滚 false。 |

### 包级独立规则与无身份分支的适配器（23 条）

以下记录补齐中心策略之外的协议、记忆与媒体调用点。若没有设备身份谓词，明确记录为能力/运行时处理而非隐藏车型例外。

| ID | 文件/符号、分类 | 实际谓词、阶段/通道、优先级 | 现有测试/问题/设备证据 | 泛化候选、反例/风险、回滚 |
| --- | --- | --- | --- | --- |
| C3G-P01 | `iap2/Iap2SenderSession.kt` earlyCarPlayAvailability; G1 | `0x1D01` 声明可收 0x4300、会发 0x4301，不声明旧 Wi-Fi 0x5702/0x5703，EA 组件及 EA 消息均缺席时，把 0x4300 提前到 0x5702 后的凭据窗口；不把画像判为 NEW。若有 EA 或旧协议声明仍走原顺序。 | **必须保留对照：** `ReceiverProfileTest.availabilityOnlySparseListsStayUnknownForBothAudiAndSaicShapes` 固定 MMI 3315 与 AH4EM 的 0x430x 清单同形、均为 UNKNOWN。AH4EM 的 `saicAvailabilityIsSentInsideTheCredentialWindowExactlyOnce` 验证 0x5702 后及时发送 0x4300 并采用 0x4301 凭据；Audi 的 `audiSparseEaDeclarationKeepsLegacyTimingAndUsesWifiCredentials` 验证继续 0x5702/0x5703。Audi EA：收 `{0x4e0c,0x4e09,0x4300,0xea00,0xea01}`，发 `{0x4301,0xea03}`；AH4EM 只有 2+2 清单，无 EA，声明收 `{0x4e09,0x4300}`、发 `{0xaa06,0x4301}`。#69 的 2026-10-22 Audi 45 次 ECONNREFUSED 是跳过 0x5702 的反例；不据相似黑屏/凭据症状推共同根因。 | 当前 G1 能力谓词优于品牌判断，保持两条路径分开。未采纳“4300+4301 即 NEW”；不要把 0x430x 相似度当共同根因。任何谓词变化都需同时通过 Audi 旧凭据负例和 AH4EM 提前窗口正例。回滚是移除提前时序，保留旧 0x5702/救援与未知画像策略。 |
| C3G-P02 | `iap2/Iap2SenderSession.kt` 0x4E0E 时序；G0 已撤回（2026-12-14，issue #281） | 不再有提前分支：`0x4E0E` 只在 `0x4300`/`0x4301` 处理完之后发送一次（发后不管）。PR #145 曾对「纯旧协议、声明收 `0x4E0E`/`0x5702`、可发 `0x5703`、不声明 `0x430x`/EA」的 shape 在 `0x5702` 之前抢发，依据是未实车确认的长城 B06 推断。 | `Iap2SenderSessionTest.pureLegacyShapeSendsTransportIdentifierAfterWifiExchangeInReferenceOrder`、`legacyReceiverDeclaringEa02DoesNotGetEarlyTransportIdentifier`；`Iap2NotificationSessionTest.issue281ShapeWithout5703NeverSendsIdentifierBeforeWifiRequest`。#281 的 ACK 水位停在 `0x4E0C`；同形态的 2026-10-31 艾瑞泽 8（`v0.1.3-test.4`，PR #145 之前）没有提前 `0x4E0E` 仍完成音画触控，见 `CARWITH-ENTRY-FINDINGS.md`。 | 不得恢复提前发送，除非拿到目标接收端确需它的实车 A/B。若恢复，必须重新以能力/本轮行为判据收窄，并覆盖 `0xEA02` 等清单边界；当前没有接收端身份例外。 |
| C3G-P03 | `iap2/Iap2SenderSession.kt` `LEGACY_RECEIVER_MARKERS`; G3 候选、待确认 | `identityText`（名称/型号/厂商拼接）包含 audi、delphi、mib、harman、porsche 任一子串，则蓝牙 MFi 冷启动基线偏好 20B；记忆或策略 pin 可以继续覆盖基线排序。大小写/边界不是词项匹配。 | `Iap2SenderSessionTest` 覆盖记忆重试与接收端 pin；未发现直接钉住每个 marker 正负边界的测试。`MfiLengthMemory.kt` 有 Audi 6318/3315 和 DiPlay 长度相反的设备记载。 | 谓词很宽，且只影响冷启动顺序；候选单独评估删除/收窄 marker 并依赖已测 MFi 记忆。不能把 Audi 3315 和 6318 的长度行为合并；品牌内也存在正反例。风险是多等一个超时或错误固定首试。回滚恢复 20B 顺序列表。 |
| C3G-P04 | `iap2/Iap2SenderSession.kt` + `compat/ReceiverDetection.kt` `ReceiverFingerprint.handshake`; G2 | Bluetooth MFi 记忆以本机 receiver binding 加规范化 model、manufacturer、firmware、srcvers、features、收发清单和 EA 集合做 SHA-256 键；不含 name 或动态 Wi-Fi 字段。`MfiLengthMemory` 记录成功、静默、明确拒绝、断链与替代尝试；unknown/tunnel 占位不持久化。 | `MfiLengthMemoryTest` 覆盖排序、跨重载、断链回试、拒绝和未知隔离；`Iap2SenderSessionTest.repeatedMfiLinkDropsTryEachAlternateThenReturnToTheSuccessfulLength`。 | 行为学习与身份/协议能力分域；binding 生命周期变化会导致重学。候选无需按品牌合并，需注意 Bluetooth 和 tunnel 的键组成不同（见 P05）。回滚为不读取已存档案并回到协议基线试探。 |
| C3G-P05 | `airplay/VirtualIap2Link.kt` 隧道 MFi 记忆；G2 | MFi `0x1D01` 名称/型号/厂商基础文本追加 tunnel 后缀，与 Bluetooth challenge 档案隔离；无稳定身份不读写，手动/自动 pin 可覆盖学习。阶段为 type-130 内虚拟链路。 | `VirtualIap2LinkTest.tunnelMfiUsesRememberedLengthPerCar`、`tunnelLinkDropHardRejectsThePendingMfiLength`、`anonymousReceiverProbesMfiWithoutWritingUnknownMemory`、`MfiLengthMemoryTest.tunnelAndBluetoothIdentitiesStayDistinctWithUnifiedProvider`。 | tunnel 后缀隔离应保留；与 P04 一样没有固件键，记忆可能跨同身份版本。回滚停用 tunnel 专用记忆，不与 Bluetooth 记忆合并。 |
| C3G-P06 | `airplay/AirPlayClient.kt` `audioCandidates`; G1 | 按 `/info audioFormats` 的 type/audioType/output format 位图生成 AAC-LC 与 PCM 候选，按媒体/compatibility/default 顺序、各自 latency 构造；明确空/通话档/不支持格式不变成媒体 PCM；未声明才协议基线。无品牌 if。 | `ReceiverCompatibilityIntegrationTest.declaredMediaFormatsDriveReceiverSpecificAudioSelection`、`unsupportedAndTelephonyOnlyCapabilitiesNeverBecomeMediaBaseline`、`audioBaselineSwitchRestoresLegacyFallback`。Honda HFT 报告解释 type 102 MainHighAudio 先验。 | 在声明能力范围内通用；候选可提升 type-102 和 PCM/AAC 测试覆盖，但不能从 Honda 的 MainHighAudio 推给其他车机。回滚协议基线只适用于未声明，不能覆盖明确空清单。 |
| C3G-P07 | `audio/AudioProfileMemory.kt`/`AudioChannelStarter`; G2 | 选定档位按接收端兼容 `memoryKey` 记忆；成功优先，拒绝后沉底仍保留回退，全部档位被拒也再次尝试。失败仅在会话结束/格式状态满足条件时写记忆；不像音频格式候选那样按身份硬编码。 | `AudioProfileMemoryTest.emptyMemoryKeepsBaselineOrder`、`workingProfileGoesFirst`、`allRejectedKeepsTryingInsteadOfGoingSilent`、`setupFailureAloneNeverDisablesAudio`；`ReceiverCompatibilityTest.audioMemoryIsScopedToFirmwareStackAndCapabilities`。 | candidate key 改变时重学，保护未知接收端不共享；风险是短暂链路错误误记拒绝。回滚为本轮候选基线顺序并保留重试。 |
| C3G-P08 | `compat/ReceiverDetectionRuntime.kt`; G2 / 用户确认配置 | 以本地蓝牙目标 binding、运行环境指纹与本轮 capabilities digest 查找已确认 profile；可指定 Bluetooth 先断 profiles、GET/POST info 方法与 audio profile。配置写入需用户确认的视频证据；断 profiles trial 仅一次且限当前连接阶段，不按品牌名。`profileTrialStarting` 仅在 `BluetoothBringup.DISCONNECT_PROFILES` 时开 5 s 窗口，`awaitingProfileTrial` 使 A25 在窗口内直接保留网络会话；`ReceiverDetection.profileTrialCompleted` 还需 known + disconnected + hadProfiles 才确认。 | `ReceiverDetectionTest.bluetoothDisconnectIsRememberedOnlyWithPositiveTrialEvidence` 覆盖 profile trial 的 known/unknown 与有无 profiles 组合；`ReceiverConfigurationStoreTest`、`ReceiverDetectionInfoTest` 覆盖保存/删除/环境匹配。`Iap2BluetoothClient` 是 `profileTrialStarting/profileTrialCompleted` 的调用方，`SessionController.bluetoothDisconnectAction` 读取 `awaitingProfileTrial`；该 5 s 短路目前只有代码路径证据，没有直接断言保留会话的测试。 | 是用户确认的逐接收端配置，不构成全局默认能力。环境/绑定变化会不命中；5 s 窗口也可能放过真实意外断开。风险为用户错误确认。回滚删除对应 local configuration。 |
| C3G-P09 | `compat/ReceiverProbePlan.kt` → `AirPlayClient`/`EndpointResolver`; G2 探测 | GET info 遇 405/501 且正在收集检测时才尝试 POST；POST 失败只回 GET。只有 endpoint 明确是 fallback 且正在检测时才试 7001/7100；否则只试已给端口。无品牌谓词。 | `ReceiverDetectionInfoTest.detectingReceiverUsesPostOnlyAfterExplicitGetMethodRejection`、`cachedPostCanRecoverToGetWhenReceiverChanges`；`EndpointResolverTest` J*、W* 探测用例。 | 探测仅允许已实现协议变体，不由一般超时推断新能力。风险是扩大端口探测增加错连；回滚为当前 endpoint 端口和默认 GET。 |
| C3G-P10 | `bt/Iap2BluetoothClient.kt` `sdpGateDecision`; G1/G2 | 未指定目标且 SDP 缺 iAP2 时，只有已记住 receiver、设备类别 car audio，或同时具有 HFP+ A2DP sink+MAP notification 才 CONNECT_DESPITE_SDP；否则跳过。用户指定地址时直接拨号。 | `Iap2BluetoothClientServicesTest` 覆盖无 caff 的 Passat 形状、设备类别、记住设备、耳机/手表与候选排序。2026-10-31 Passat 报告称 SDP 未声明 caff 仍可跑 iAP2。 | 按 Android class/服务组合而非车型名；存在 MAP 的非车机是潜在误拨，已记忆地址也可能过时。回滚是没有充分车机证据时继续 SDP skip。 |
| C3G-P11 | `bt/CarDeviceClassifier.kt` → `CarBluetoothReceiver`; 待确认（候选发现） | 有选定地址则只匹配地址；否则 `0x0420` car audio/`0x0408` handsfree 认车机，audio-video 其它类与 wearable 排除，再用 BMW/MINI/AUDI/PORSCHE/MERCEDES/BENZ/VOLVO/CARPLAY/CLOUDRIVE/VW BT 名称关键词兜底。只决定 ACL 是否启动连接流程，不决定 CarPlay 协议策略。 | `CarDeviceClassifierTest` 目标地址、class、关键词、耳机/手表负例；2026-11-03/04 Cloudrive/VW BT 远程名称记录。 | 品牌词是发现启发式，可能误把手机名含 BMW/CARPLAY 的设备当车机；同时不能穷举真实名称。建议把 SDP 与类别优先级保持独立，增加同词非车机负例。回滚为只接受目标地址/可靠设备类别。 |
| C3G-P12 | `video/ScreenOutputGate.kt`/`VideoSender`; G2 | 每帧按 `ModeArbiter.phoneOwnsScreen` 决定发送；主屏被车机拿走暂停视频帧但保留控制/socket/音频，归还后等 IDR 且节流请求关键帧。无车厂身份分支。 | `ScreenOutputGateTest` 与 screen lifecycle tests；Passat VW4211 的 changeModes 行为见 `CARWITH-ENTRY-FINDINGS.md` 2026-11-06，证据最初是单车日志。#196 是另一规则：开始连接时主动取屏，与此“已经运行后按当前归属停帧”不是同一个根因。 | G2 运行状态可跨身份复用；需保留归手机后 IDR/重复暂停负例。回滚为不暂停 sender 帧，但会恢复已知资源归属期间无意义输出。 |
| C3G-P13 | `video/TranscodePolicy.kt`/`VideoSender`; G2 | 不同尺寸且出现源端车机 `forceKeyFrame` burst/sustained 时触发转码；同尺寸要帧不转码。关键帧风暴只看车机请求，不把本端 requestUI 补帧计入。 | `TranscodePolicyTest.everyStormNeedsSizeMismatch`、`passatKeyFrameCadenceIsAStorm`；Passat 2025 同尺寸正反例见注释/设备记录。 | “黑屏”并不自动等于码流错；Passat 22:45/22:46 的不同资源归属是同尺寸反例。回滚是关闭 storm-triggered transcode，不改变主屏资源门控。 |
| C3G-P14 | `video/TranscodePolicy.kt` 首帧 geometry/ratio; G1/G2 | 用户实验可对任一实际尺寸不符首帧转码；自动路径仅源画面宽高比高出超过 10% 才转码，窄/高图像不自动转。调用受 A22/A23 policy 和本轮 displays[0] 几何门控。 | `proactiveGeometryMismatchTranscodeRequiresBothToggleAndActualMismatch`、`widerSourceAutomaticallyTranscodesOnlyForLargeRatioChanges`；奇瑞尺寸报告。 | 10% 阈值来自固定画布溢出问题，不是 CarPlay 常量。例外继续要求手机比例、实际流尺寸分开；回滚为等待 keyframe storm 或关闭用户开关。 |
| C3G-P15 | `video/TranscodePolicy.kt` maxFPS; G1 | 收到转码目标帧率与接收端 `/info maxFPS` 时，只将目标 FPS 降到有效 maxFPS，不升帧或按身份分派。 | `TranscodePolicyTest.encoderFpsRespectsReceiverMaxFps`；SAIC 490.0 实车观察源流 53–57 fps 对 maxFPS=30 是现有原因候选，不是通用失败证明。 | 候选保持以能力值为条件；未声明 maxFPS 沿用目标值。回滚只移除限帧需先检验延迟和接收端拒绝风险。 |
| C3G-P16 | `video/EncoderFormatPolicy.kt` `avcLevelFor`; G1/尺寸算法 | 按宏块数选择最小合法 AVC level：≤8192 至少 Level 4.0，≤22080 Level 5.0，以上 Level 5.1；宽高取正下限。所有编码器通用，没有 Audi 分支。 | `EncoderFormatPolicyTest.avcLevelScalesUpForWideScreensWhileKeepingLevel4ForStandardSizes`；Audi DELPHI 对 Level 3.1/3.2 的历史拒绝记录仅解释 4.0 下限，不代表 Audi-only 逻辑。 | 按标准 level 算法泛化；编码器厂商可能拒绝声明需有 fallback 测试。回滚按能力合法性级别递进，而非按车型设 level。 |
| C3G-P17 | `input/TouchReports.kt`; G1 | 先从 HID report descriptor 的 Digitizer Usage、X/Y logical min/max、report ID 和 slot 解码触摸；描述符缺范围/无效时才回退 `/info displays[0]`，不按车型名称选布局。 | `TouchReportsTest.touchRangeComesFromDescriptorNotAdvertisedDisplay`、`touchRangeFallsBackWhenDescriptorHasNoLogicalExtents`、Audi/DiPlay descriptor 与复合设备反例。 | 报告描述符是通用能力事实；描述符损坏/厂商非标准需负例。回滚为显示几何 fallback，但不应覆盖有效的 HID 范围。 |
| C3G-P18 | `input/ConsumerKeys.kt`; G1 | 从 HID Consumer page 的 descriptor 确认 usage，Array 报告按 array index 解码，Bitmap 报告按 bit 位解码；不是按 Audi/DiPlay/Honda 型号切换。 | `ConsumerKeysTest.diplayMediaDescriptorUsesIndexSemantics`、`hondaBitmapReportsDecodeToMediaKeys`、`audiArrayReportStillWorksThroughUsagesFor`、非 Consumer 设备负例。 | 通用描述符解释应优先；跨品牌名称只是测试 fixture，不是根因合并证据。回滚为忽略无法解释的 report，而不猜媒体键。 |
| C3G-P19 | `net/EndpointResolver.kt`/`WifiCredentialCache.kt` 与 AirPlay/CarWith 通用通路；G1/G2（无隐藏身份例外） | 地址、端口、SSID/凭据及 late endpoint 按当前端点字段、来源权威度和本轮到达顺序合并；0x4301 晚到时更新端点；credentials 可以来自 0x4301 或 0x5703，且不同来源的完整性不同。除了 A28 的 ORA 直连门控，网络层未见按厂商/车型额外的 endpoint/credential 分支。 | `EndpointResolverTest` J/M/R/E/W 组；`Iap2SenderSessionTest.lateWifiConfigurationAfterPhaseOneIsStillDelivered`、`incompleteStartSessionKeepsSsidAsKnownOnly`、`noCredentialAndNoKnownSsidStillFails`。#69 中 SAIC 使用 0x4301 credentials、Audi 使用 0x5703 credentials 是互补路径，不是可互换的凭据来源。 | 不按相似热点字段推断可替代凭据。若增加来源优先级，需分别保护 SSID-only、晚到完整 0x5703 和空凭据失败负例。回滚到现有 endpoint source precedence。 |
| C3G-P20 | `iap2/Iap2SenderSession.kt` `awaitOptionalHid`; G1 | 进入可选 HID 阶段且未被链路拒绝记录屏蔽时，参数 6 明确不含 0x6800 则跳过 2s 窗口；声明会发或没有清单可判则最多等 2s（受本轮 deadline 限制），收到后回 0x6801。缺失从不阻止后续 Wi-Fi 凭据交换。由 0x1D01 声明控制，没有车型分支。 | `StartHidDeclarationTest.undeclaredStartHidSkipsTheWindowEntirely`、`declaredStartHidThatNeverArrivesTimesOutAndContinues`、`missingDeclarationWaitsConservativelyAndSaysSo`；#66 保时捷报告是“声明会发但两秒内未到”反例，不应误记为不支持；2026-11-15 AH4EM 报告实车声明不发 0x6800、2026-11-19 MBUX 复测实车收到 0x6800，见 `CARWITH-ENTRY-FINDINGS.md`。 | 保留“未声明可跳过、声明或未知则有界等待、超时仍继续”的能力语义；不根据某品牌曾未发就增加品牌跳过表，也不把声明等同于实际按时发送。风险是错误清单造成最多 2s 延迟或跳过预期帧；回滚为每轮固定 2s 可选等待，但不阻塞凭据交换。 |
| C3G-P21 | `iap2/Iap2SenderSession.kt` `expectOrNull` / `pendingFrames`；G0（公共实现缺陷） | 根因是阶段等待曾用会消费并丢弃非目标帧的读取路径。现在 deadline 等待只接受目标消息或明确 alternative；其它收到帧按到达顺序暂存，后续 `recvFrame` 消费。`awaitOptionalHid` 等 0x6800 时如遇到早到 0x4301/订阅帧，必须保留给凭据或后续阶段；暂存区有界，超限丢最旧帧。与 P20 的是否等待决策分开。 | `Iap2SenderSessionTest.startSessionArrivingDuringHidWaitIsDeferredAndConsumed`；`CARWITH-ENTRY-FINDINGS.md` 2026-11-19 MBUX 观察早到 0x4301 被旧实现丢弃，34 秒后才重发；`expectOrNull` 改动由模拟器回归覆盖，设备报告注明仅排除端点回退、未证明黑屏根因已解决。 | 可泛化的是按帧 ID 过滤与保序暂存，不是把不同消息内容或凭据来源互换；保留有界队列/超限行为和空凭据失败负例。回滚为只在同一阶段读取预期消息的旧实现会重新产生早到消息丢失。 |
| C3G-P22 | `net/CtrlInviteGate.kt` `decide`/`isFresh` → `EndpointResolver.awaitCtrlInvite`；G2（单车阈值） | 纯函数门控：20 s 内的新鲜邀请直接 INVITED；只有 `preferResolvedMdns`（当前仅 A28 ORA 直连策略为真）、已解析 mDNS 端点、广播已确认可见且距 `visibleSince`≥3 s 时走 MDNS_DIRECT；未补公告时，广播可见≥3 s 或从未可见≥2 s 发一次 REANNOUNCE；补公告后已发现端点且≥3 s 走 MDNS_FALLBACK，否则 WAIT。`visibleSince` 取等待开始、广播可见、补公告三者的最大值。通用路径不进入 MDNS_DIRECT。 | `CtrlInviteGateTest.recentInviteConnectsImmediately`、`inviteArrivingDuringGraceWins`、`oraDirectPathGivesLateInvitePriorityBeforeFirstFallback`、`inviteExpiresWhileWaiting`；`EndpointResolverWiringTest` 固定接线。设备观察：Passat VW4211 2026-10-31 22:06–23:02 的 7 次连入（5 次在邀请前直连被拆）及 2026-11-01 22:07 公告时序；ORA 03 2026-11-17 重新打开 App 后约 1 s 才发邀请。均见 `CARWITH-ENTRY-FINDINGS.md`。 | 20 s/3 s/2 s 是单车现场阈值，不是 Apple 协议常量；未知接收端只能走 MDNS_FALLBACK，不会获得 ORA 的 MDNS_DIRECT。其他车机“迟到邀请”是相似行为，不能据此扩大直连。风险是阈值过长增加等待、过短重新引入提前连入。回滚为固定等待或删除 ORA 直连，同时保留邀请优先与有界兜底。 |
| C3G-P23 | `airplay/AirPlayClient.armMib3VirtualLink` / `VirtualIap2Link.armMib3` + `Mib3SubscriptionWatchdog`；G2（诊断/链路状态） | 布防只在屏幕流 SETUP 成功后调用：要求已加密（`cipher != null`）且无 iAP 隧道（`iapTunnel == null`）；明文老会话和 DiPlay 隧道都不布防。`armMib3` 幂等，经控制通道只发一次 DETECT，不看 family/厂商，代际只写日志。订阅看门狗在 `sendMib3BurstLocked` 真正发完突发后才 `arm`，观察窗口默认 60 s；只有布防后的 0x4157/0x4154/0x4170/0x5000/0x6800 计入，窗口到期无订阅只报一次；会话结束仅在 `mib3BurstSent` 时输出汇总。音频拆链用 `Mib3LinkWatchdog(armed, controlSessionDone)`：只有已布防且控制会话未完成时才把拆链归因给链路并跳过音频档位记忆。 | `VirtualIap2LinkTest.mib3ArmSendsExactlyOneDetectOnControlChannel`、`preArmMarkerGetsNoReply`、`markersEscalateRegardlessOfGeneration`；`Mib3SubscriptionWatchdogTest` 覆盖未布防、窗口未到、只报一次、订阅抑制、重布防清空旧订阅、布防前订阅不计；`AudioTeardownTest.mib3WatchdogLogsClearsAndSkipsProfileMemory`、`AudioChannelStarterTest.j21AllWatchdogCombinationsUseOnlyArmedAndNotDoneEvenAfterTwentySeconds`。设备观察见 #62 MB_E-P-4 2026-11-19（32B/空 0x5702/往返全通但 0 订阅、车机无画面）与 `CARWITH-ENTRY-FINDINGS.md` 对应条目。 | 这是诊断和拆链归因，不是身份例外；不要因某车机没订阅就推断所有 MIB3 会话无效，也不要把订阅缺失当作解码/显示根因已证明。布防条件变化会改变音频记忆写入。风险是看门狗把真实链路失败误归因或漏报；回滚为只保留日志汇总，不用它拥有音频拆链。 |

### G3 例外的 G0/G1/G2 不足与所需对照

本表只补每个自动/包级 G3 候选“为什么通用规则不足、现有证据支持到哪里、还缺哪组对照”，不改变上文各行的匹配条件。手动预设由用户明确选择，其 G3 根因引用对应 A 行，不在此重复。

| ID | 为什么 G0/G1/G2 不足（直接证据） | 现有证据支持的边界 | 仍需的对照 |
| --- | --- | --- | --- |
| A03 | 当前 `VirtualIap2Link` 对 CLASSIC_MIB3 与 EVENT_LINK 使用同一 marker 升级流程，代际没有行为分派，因此不存在可由 G1/G2 替代的行为差异。 | 仅是 `ReceiverProfile` 的画像/日志标签。 | 若未来按代际分派，需 Audi MMI 3315 正例与非 Audi Delphi 稀疏清单负例。 |
| A05 | WinPlay 的设备过滤是接收端源码里的蓝牙地址检查，features 与 0x1D01 不声明“只接受真实 deviceID”。 | WinPlay 1.2.4/1.2.5 源码与 2026-10-27 设备对照。 | 缺 EA 或改名的 WinPlay 负例、未知软件接收端同 features 负例。 |
| A06 | 网络交接依赖 RECORD 成功和网络 iAP 认证完成，是接收端私有收尾时序，不能从能力位推出。 | 仅 1.2.4/1.2.5 固件。 | 未核验后续固件负例、未知身份负例、交接前视频未运行负例。 |
| A07 | 占位 deviceID 拒绝与设备过滤同源，但 features 只说明配对能力。 | 同 A06 的精确 WinPlay 画像。 | 其他接收端占位 deviceID 不拒绝的负例，证明例外不外溢。 |
| A08 | DiPlay 身份来自名称 + EA 组合，CARLINKIT 证书或显示名单独出现不足以证明。 | DiPlay v0.2.21 配置源码与自报 wire 0.1.0。 | CARLINKIT/仅名称负例、可配置型号变化负例。 |
| A09 | 退役重试是 pairing 失败后的危险副作用，features 不声明“允许断 ACL 重试”。 | 仅 wire 0.1.0。 | 未核验固件负例、明文降级与退役重试分离负例。 |
| A10 | 关闭车机蓝牙是本会话控制命令，能力位和本轮事件都不说明是否需要。 | 仅 2022 艾瑞泽 8 该固件、开关开启、厂商 CHERY。 | 非 CHERY 同开关不发、CHERY 开关关闭不发、目标车熄火回车复测。 |
| A11 | auto-reconnect 地址是接收端私有持久化字段，不是声明能力。 | 仅上述奇瑞车“记录该 MAC”；占位值下会话仍可运行。 | 其他 CHERY 车型/固件、非 CHERY 占位负例、目标车重连实际使用该 MAC。 |
| A12 | type-130 支持未在清单/features 声明；只有该车机日志给出 `Unsupported stream type: 130`。 | 该车机不再报 Unsupported，但 +20 s 崩溃仍在，故不支持“修复崩溃”。 | 其他 CHERY 车型/固件、非 CHERY 保留 type-130 正常、目标车长时稳定性。 |
| A13 | 客户端头名是通用协议内容，但“哪些接收端要求 `From=iPhone`”未被声明。 | 该车机加头后来源变为 iPhone，崩溃未变。 | 其他 CHERY 固件、非 CHERY 加头负例。 |
| A14 | HKP 类型与提前 `/auth-setup` 不在 features 中，features 只区分 unified/standalone MFi。 | 该车机 `type 0` + `MFiSAP_Exchange`，崩溃未变。 | 其他 CHERY 固件、非 CHERY 同顺序负例。 |
| A15 | MFi 长度不由 0x1D01 声明；首发 20B 会挂起 35–37 s，使本连接来不及学习。 | 该车 MFi Auth 3.0、32B 约 0.45–0.55 s 通过。 | 其他 CHERY 芯片/固件、非 CHERY 固定 32B 负例。 |
| A16 | 提示时机没有协议谓词；代码按严格 `CHERY / Tiggo / 320.17.7` 身份组合置位，测试覆盖目标正例、改厂商/型号/srcvers 负例及 Generic 保留，但提示本身不改变协议。 | 身份组合和触摸/显示观察来自 2026-11-28 车主报告；30.002 s 窗口计时来自 2026-11-06 固件/协议报告。2026-11-28 报告不能佐证重置提示或连接窗口，提示显示仍待验。 | 目标车 30 s 提示实车观察、其他 CHERY 车型/固件、同型号其他 srcvers 负例。 |
| A17 | 邀请在推流中是可观察运行时事件，本可做 G2；但缺少跨品牌负例，不能证明同一谓词安全。 | 仅 VW4131、VW4211 两份报告，均未修复后复测。 | 非 VW/未知型号推流中邀请负例、其他 VW 型号/固件正例。 |
| A19 | `/info` 固定报车机持屏且不发 requestUI 是该接收端的静态行为，通用 G2 只看本轮 modes 时不足以主动请求。 | 仅 BICV MICA3A01 2026-11-24 记录。 | 其他 Bicv/他牌同 modes 负例、修复后实车复测。 |
| A20 | 透传 High Profile/CABAC/Level 5.1 + 高 FPS 是可观察事实，但“该接收端严格失败”尚未在别牌验证。 | 仅 SAIC Roewe 490.0 三轮单变量。 | 同 codec/FPS 的其他身份正例、同身份合规流负例。 |
| A21 | 交还主屏后重建流触发反向 changeModes 是该车机可观察循环。 | 仅 Roewe 490.0 #150。 | 其他身份回屏负例、同车 NO_REBUILD 复测。 |
| A23 | 软件接收端可自行缩放是已知排除，但没有覆盖所有软件端的证据。 | WinPlay/DiPlay 现有台架。 | 其他软件接收端同几何负例。 |
| A25 | 预视频交接许可依赖 WinPlay 网络认证/GS3 SETUP 写出等接收端时序；P08 另有 5 s 探测窗口。 | WinPlay 1.2.4/1.2.5、GS3 报告与 JVM 状态机测试。 | 其他身份同窗口负例、trial 过期负例、无视频/无交接负例。 |
| A26 | DiPlay 403 设备过滤与“明确不支持配对”不同，403 不能推出明文能力。 | DiPlay wire 0.1.0 与 403 负例。 | 其他接收端 403 负例、退役重试与明文分离负例。 |
| A28 | 0x5703/0x4301/0x5702 的声明形状与 mDNS 固件组合只在该 ORA 03 画像成立，G1 无法表达“邀请迟到”。 | GWM ORA ES11 + N220346.2 + 365.10.2，清单缺失即回通用。 | 其他 GWM/ORA 固件、清单缺失负例、非 ORA 迟到邀请负例。 |
| A29 | 身份提示依据接收端对外身份变化，不是连接能力。 | 同一 ORA 画像与 `OEM MODEL / 0.0.1` 记录。 | 其他固件、未知身份负例，确认提示不改变协议策略。 |
| P03 | MFi 冷启动长度与品牌/型号没有稳定一对一关系；Audi 6318/3315 与 DiPlay 都有相反长度记载。 | 仅 Audi/DiPlay 记忆记录，未钉住每个 marker 边界。 | 每个 marker 的正负边界、非 marker 20B 负例、跨固件记忆验证。 |
| P22 | 20 s/3 s/2 s 来自 Passat 单车现场，不是协议常量；其他车机邀请行为可能相似但根因不同。 | Passat VW4211、ORA 03 两份设备观察。 | 其他车机迟到邀请/无邀请负例、未知接收端只走 fallback 的验证。 |
| P23 | 布防只由“屏幕 SETUP 成功 + 加密 + 无隧道”决定，没有身份分支；订阅缺失是诊断证据而非能力声明。 | MIB3/事件链路与 #62 设备观察。 | 未布防/隧道/明文路径负例、其他 MIB3 固件、播放正常的同链路正例。 |

### 标签、证据边界与建议拆分

1. 手动 Generic 关闭的是真实字段；其 `rules` 诊断标签只过滤少数规则，不是策略启停真值，且 `family`/`linkGeneration`/`arrizo8ConnectWindowHint` 仍保留。reviewer 检查日志时应同时看字段实际值和运行阶段，避免把标签残留当成规则仍在生效。该情况只对应 C3G-A30 一条记录，已计入 32 条自动记录，不另计“标签一致性发现”，也不顺手修改日志契约。
2. #69 的两份同形 0x430x 清单具有互斥的现有反例：Audi MMI 3315 有 EA，需沿旧 Wi-Fi 请求拿 0x5703 凭据，跳过 0x5702 曾导致 AirPlay 服务不起来；上汽 AH4EM 无 EA 组件或 EA 消息，仍不据此判 NEW，只把 0x4300 提前至 0x5702 后的凭据窗口，并从 0x4301 接受 AP 信息。测试形状支持能力/时序区分，不证明新增设备兼容，也不把症状类似等同根因一致。
3. #196 的 G2 “显式开始 + 初始主屏归属 + 模式约束”用于跨身份对照。Audi 3810 与 GS3 报告是现有行为观察；本轮代码的跨身份/未知身份与 negative tests 是协议测试，Audi 尚未在修复后实车复测。这个证据层级不能与 BICV 初始 permanent entity 的静态身份例外混为一谈。
4. 下列内容应由协调者按单行为切片决定后续工作，台账不把组合实验直接变成实现任务：A31 mainBuffered 提议、A17 VW streaming invite、A19 Bicv auto requestUI、A20 Roewe 首帧转码、A21 Roewe 不重建、A10 CHERY 蓝牙释放、A11–A15 CHERY SETUP/MFi 行为、A06/A07 WinPlay 交接与身份、A09 DiPlay retry、A22 geometry mismatch、A23 软件接收端宽高比排除、M43–M45 GS3 的 0x7F/marker/setup 窗口、M47–M56 Mercedes 十项独立手动策略、P03 MFi 首试 marker、P04/P05 记忆作用域、P10/P11 蓝牙候选发现和分类、P22 ctrl 邀请阈值、P23 MIB3 布防/订阅看门狗。A32 HEVC 提议已由 #216/C3-4V 单独收敛，不再留在待拆分列表。每个 G0/G1/G2 切片仍需未知身份、其他品牌和正常负例；每个 G3 切片需身份/固件近似但不匹配负例及未知身份隔离。
5. 当前证据不足项包括：Mercedes MB_E-P-4 mcarplay 修复后视频/声音/触控全链路复测；MICA3A01 auto requestUI 的实车复测；GS3 marker-first 与初始 SETUP 蓝牙交接复测；DiPlay/WinPlay 未核验后续固件；奇瑞 A10–A17 在其他车型/固件上的正反例；A17 型号正则的非 VW、未知和固件边界；P03 中各子串的冷启动长度覆盖；P22 的 20 s/3 s/2 s 阈值和其他车机迟到邀请；P23 的订阅缺失与其他 MIB3 固件；A30 的 Generic 标签与字段一致性测试；A31 的跨品牌能力交集验证；A32 已由 #216/C3-4V 的跨接收端矩阵与虚拟接收端回放覆盖，但仍缺实车 L3；未知 `0x4E0E` 服务声明反例；Lantonda 0.2.83 / AirPlay 480.7 的「返回车机拆主屏流」实验（#332，`compat_return_to_car_screen_teardown`）尚无实车验证，CHERY 对应路径只有代码/回环回归与既有实车记录。以上记录均不可写成设备已适配。
6. 本轮没有改代码、测试、协议顺序、日志契约、架构 allowlist 或 lint baseline。文档候选的回滚方式为仅反向还原本节及日期行；候选下游改动须按表中具体字段/谓词单独回滚，不能用合并式“车型修复”一次撤销多个无关行为。

## 2026-12-12：C3-1 统一解析器只读对照（#210）

### 基准与实现边界

- 拆分任务基准为 `dev @ f956ee62c6b6b902d1ffeef9b1ac19a63d662021`。依赖 #200 已由 PR #221 合入，merge commit 为 `a3ac726f6f1837061c27b0f1eb8602fd77ce96d1`；依赖 #209 已由 PR #253 合入，merge commit 为 `6b37e89904bc71336ebe6417a8563508cf350147`。本轮开始时工作树正位于后者。
- 根因是 `AirPlayClient.receiverCompatibility()` 以前在调用 `ReceiverCompatibility.resolve()` 前合并 Bluetooth、端点发现和 `/info` 字段，然后只返回 `Policy`。因此策略消费者拿不到本轮阶段、接收端 observation、字段候选值的来源或实际胜出的来源。`Policy.rules` 是诊断标签；C3G-A30 已记录 Generic 覆写后部分标签仍保留，不能把它当成每个字段的启用真值。
- 已查关联历史：#81 处理的是多处接收端记忆键算法不一致；本轮只读取现有 `memoryKey`，不重算或改写键。#173 是减少车型预设依赖的架构方向，不代表同一运行故障。#150 的主屏归还后重建循环与 #196 的显式启动初始接管发生在不同阶段，分别继续由 A21 与 A24 记录。#230 的 32B MFi 静默和学习锁死与 C3G-P03–P05 的记忆优先级相关，但不改 MFi 顺序或记忆行为。协议回归核对 `ReceiverProfileTest`、`ReceiverCompatibilityTest`、`ExplicitStartScreenClaimTest` 与 MFi 长度记忆测试。
- 新增的 `CompatibilityInputs` 按旧顺序合并 `ReceiverProfile.Signals`、mDNS feature 位、端点 source version、`/info` 身份与音频格式，并给候选值记录来源、阶段和选中状态。mDNS 与 `0x4301` 在现有端点对象合并后无法对 `sourceVersion` 分辨来源，故只记录为端点发现阶段，不猜更窄的来源。输入保留本轮 `ReceiverObservation` 与实例指纹，不向对照结果暴露原始端点身份。
- `CompatibilityResolver` 仍调用 `ReceiverCompatibility.resolve()` 产出唯一策略值，再记录每个 `Policy` 字段相对 Generic 基线、AUTO 结果、手动预设、明确规则和已启用用户选项的来源。此入口不应用第二份策略。只有当前输入为真的偏好开关才标为 `USER_OPTION`；偏好运行时值不包含“显式关闭”与默认关闭的区分，因此 false 按协议基线归因。学习值与本端硬约束是策略消费者后续使用的候选事实，作为 `selectedAsDecisionSource=false` 记录，不改写现有 `Policy`。`selectedAsDecisionSource` 表示来源归因，不表示对照入口应用了覆盖。

### 优先级和 C3-G 对照

- 解析器把优先级表示为逐字段候选链，而不是假设所有字段都共享一个全局次序。当前实现先由能力事实与自动规则建立策略，再由该字段对应的手动预设覆盖；`applyPreset` 之后的 MFi feature gate 仍可覆盖手动 `iphoneAuthSequence`。手动来源只归因于相对 AUTO 实际改变的字段，避免复制 `applyPreset` 的字段清单；相同值无法从只读结果确认是否执行过赋值，故保留较低层来源。Generic 预设清除其显式列出的字段，但不清除 A30 指出的 `family`、`linkGeneration` 和 `arrizo8ConnectWindowHint`；CARLETTER 的 Generic 决策会注明诊断标签已过滤、family 画像仍保留。学习和本端硬约束保留为当前 Policy 之外的决策来源，待消费者边界处理。
- 对照 C3G-A01–A32 的自动能力、G0–G3 例外与待确认条目，以及 M01–M56 手动预设和 P01–P23 包级规则。没有改变 G0–G3 分类、谓词、实验默认值或发布范围；手动预设仍可作用于未知接收端，唯一冲突守卫仍是现有 Mercedes 预设逻辑。
- #196 已于 2026-12-03 通过 PR #196 合入，merge commit 为 `f8fc1b0cc68d642638a21d3ad298d4dbc71b9c92`；任务文本中的“尚在评审”已过时。对照把它按 G2 运行行为处理：AUTO 下未知接收端和另一品牌共用显式开始主屏接管策略，手动 Generic 明确退出；ModeArbiter 的 userInitiated 约束仍是本端执行边界。该代码测试不替代 Audi 修复后实车复测。
- `CompatibilityResolverParityMatrixTest` 对每个 `ReceiverCompatibility.Policy` 字段逐项比对旧解析结果，并对关键画像固定策略值，覆盖未知/缺失、另一品牌、WinPlay 已核验与相邻固件、蓝牙/mDNS/`/info` 冲突、仅 `/info` 身份补全、Chery 用户选项开关、非 Chery 手动预设和 MFi feature gate；另断言学习与本端硬约束只作为下游候选，并覆盖 #196 的 Generic opt-out。

独立 Claude 对照审查结论为 APPROVE，无 P0/P1，也未发现新增泛化或限制。已处理的 P2 包括：明确候选来源标记含义、仅对启用的偏好标注用户来源、说明 CARLETTER Generic 标签过滤、从值差异推断手动来源以消除重复清单、标明缺失事实阶段由快照提供，并补充非循环策略期望与来源边界测试。

本阶段没有设备行为改动或新实车验收。若删除对照入口，`ReceiverCompatibility.resolve()` 仍可独立读取并继续供旧消费者使用。

## 2026-12-13：C3-2 协议阶段边界冻结 ResolvedPolicy（#213）

### 基准与实现边界

- 实际实施基线为 `dev @ 0ac3f81f`。前置 C3-1（#210）已由 PR #254 合入，merge commit 为 `94462df9`；W3-B（#253）已由 PR #253 合入，merge commit 为 `6b37e899`。拆分任务登记基线 `f956ee6` 只用于任务拆分，不是本轮起点。
- C3-1 的 `CompatibilityResolver.resolve()` 每次读取都会按当时的 Bluetooth、端点和 `/info` 事实重算同一份 `Policy`，这是隐式动态重算。C3-2 在明确协议边界各解析一次，并把结果保存为不可变 `FrozenPolicy`（`ResolvedPolicy` + 输入事实 + `PolicyFreezeBoundary`）；`AirPlayClient` 内的协议消费者改读该快照，不再每次读取时重算。
- `AirPlayClient` 侧只有三处协议事实变化点：构造时的初始端点快照（`INITIAL_ENDPOINT`；无线 CarWith 通常是识别后的端点，mDNS/USB/合成端点也走同一兜底）、`updateEndpoint()`（`VERIFIED_ENDPOINT_UPDATE`，含晚到 `0x4301` 与配对期间 mDNS 刷新）和 `parseInfoBody()`（`AIRPLAY_INFO`，AirPlay `/info`）。`AirPlayClient.endpoint` 的其余写入只改 `airPlayPort`，不进入策略输入。`Iap2SenderSession` 在 0x1D02 识别接受并合并 EA 声明后以 `IAP2_IDENTIFIED` 冻结一次，供 MFi 首试长度等选择使用。
- `/info` 缓存（`negotiatedInfo`）与冻结快照在同一个 `policyFreezeLock` 临界区发布；端点更新也把 `endpoint` 赋值和快照发布放进同一临界区，并在锁内读取 `negotiatedInfo`。因此晚到 `0x4301` 与 `/info` 交错时，最终快照不会丢失 `/info` 事实。`CompatibilityResolverPhasePolicyTest` 覆盖设置与事实边界，`ReceiverCompatibilityIntegrationTest` 用可控线程锁交错验证该顺序。
- 旧 observation、旧 client/generation 与缺失事实沿用原兜底：`CompatibilityInputs.fromSources()` 仍按 Bluetooth → 端点/mDNS → `/info` 的既有优先级合并；端点更新缺少 observation/身份时保留旧值；缺失字段生成 `CompatibilityFactSource.NONE` 的非选中事实。冻结不改写这些规则。
- 用户预设与兼容开关可能在没有协议边界时变化。`FrozenPolicy.withSettings()` 用最近边界保留的协议事实重新解析，不重新读取更新的端点或 `/info`；因此设置变更立即生效，而晚到事实仍停留在自己的边界。快照的 `boundary` 记录最近触发事件（设置刷新时为 `SETTINGS_CHANGED`），`factsBoundary` 保留这些事实来自哪个协议边界，重复设置刷新不会丢失来源。快照不可变，重复读取返回同一实例。边界冻结执行期间已读取旧快照的消费者仍看到上一个边界的值，旧入口消费者可能短暂看到新事实；这是“冻结在上一边界”的既有语义，不追求边界写入瞬间的跨消费者原子一致。

### 消费者切换与回滚

- 已切换：`AirPlayClient` 内的配对头、Apple 客户端头、iAP2 隧道跳过、MFi 固定长度、事件通道探测、主屏接管、`/info` 后的几何/资源仲裁、`VirtualIap2Link` 的 `refreshWifiConfiguration` 回调，以及 `Iap2SenderSession` 的识别期 MFi 选择。
- 未切换（保持现有动态读取入口）：`SessionController`、`session/` 中的蓝牙断连动作、邀请重连、媒体启动和回屏资格判断仍读 `client.receiverCompatibility()`；`receiverIdentity()` 的记忆键也继续读旧入口，因为它已按 `negotiatedInfo`/`endpoint` 身份自行记忆，切换不改变行为。`receiverCompatibility()` 与 `resolvedCompatibility()` 原样保留，作为只读对照和逐消费者回退目标。
- 回滚方式是逐个消费者改回 `receiverCompatibility()` / `ReceiverCompatibility.resolve()`；只读对照与快照机制可独立保留，不需要整体撤销。

### 对照矩阵与覆盖

- `CompatibilityResolverPhasePolicyTest` 对每个边界 × 每个 `VehiclePreset` 断言冻结策略与旧 `ReceiverCompatibility.resolve()` 完全一致，并逐字段比对 `ResolvedPolicy.decisions`；覆盖设置变更、端点优先于 Bluetooth 与 `/info`、缺失事实、observation 保留和快照不可变。
- `ReceiverCompatibilityIntegrationTest` 用进程内 AirPlay RTSP 对端覆盖实际切换路径：构造后为 `INITIAL_ENDPOINT`，`updateEndpoint()` 后为 `VERIFIED_ENDPOINT_UPDATE` 且与旧入口一致，`runSetup()` 拉取 `/info` 后为 `AIRPLAY_INFO`；另覆盖 `/info` 之后晚到端点、手动预设与设置刷新、运行期兼容开关刷新、Bluetooth 与端点声明冲突（端点胜出）、晚到端点和 `/info` 发布交错，以及同一快照在会话内重复读取的稳定性。关键切换断言同时比对 `receiverCompatibility()` 旧入口；声明冲突用例另外断言胜出来源。`resource-return` 主屏重建与 `VirtualIap2Link.refreshWifiConfiguration` 分支已改读同一访问器，但事件级行为仍由既有 `AirPlayEventChannelReplyTest` / `VirtualIap2LinkTest` 覆盖，本轮新增测试不重复驱动这两条事件链。未解释差异为 0。
- 本阶段没有改变握手、资源仲裁、既有接收端例外、MFi 顺序或媒体时序，也没有新实车证据或车型兼容声明。回放/JVM 结果只证明本机算法与切换路径，不构成车辆支持证据。

## 2026-12-13：C3-3 按稳定实例隔离兼容记忆（#215）

### 分类与历史检查

- 分类：**G2（运行时行为/本地记忆契约）**，不是接收端身份例外。本切片不新增品牌、型号或固件谓词，所有分歧由实例/固件/通道/策略项命名空间和本轮可观察结果驱动。
- 已查关联历史：#180（统一 MFi `receiverKey`、拒绝 `unknown` 跨设备碰撞）、#213/PR #271（协议边界冻结 `ResolvedPolicy`）、#230（MFi 首档静默轮换）、#164 §8.1/§15、`MfiLengthMemoryTest`/`VirtualIap2LinkTest` 既有隧道记忆用例。未发现同型号同固件实例共享同一记忆键的既有修复；相似症状（重连仍撞同一长度）的根因分别是身份键过宽、断链被误记为硬拒绝和全静默无轮换，本切片分别用实例命名空间、有界断链预算和 `beginAttempts` 轮换处理，不合并成接收端身份规则。

### 基准与实际范围

- 实际实施基线为 `dev @ 450613f2`（C3-2 #213 / PR #271 已合入；#180 的 MFi `receiverKey` 统一已合入）。任务拆分登记的 `f956ee6` 只用于拆分，不是本轮起点。
- 生产改动：新增 `compat/CompatibilityMemory.kt`；`iap2/MfiLengthMemory.kt` 抽取纯函数；`airplay/VirtualIap2Link.kt` 接入首个切片；`airplay/AirPlayClient.kt` 仅补 `mfiContext`（仅开关打开时非空）/`memoryScopeOverride`/`sessionCancelled` 接线（review P1-3/P1-B 要求的 scope 扩展）。关闭时旧隧道路径仍使用进程内 `MfiLengthMemory`，与历史生产行为一致；未改策略、握手或媒体时序。测试在 `CompatibilityMemoryTest`、`MfiLengthMemoryTest` 与 `VirtualIap2LinkTest`；未改策略矩阵、蓝牙/音频调用点或 lint baseline。
- 首个生产切片只切换隧道 MFi 读取。实验开关 `compat_memory_tunnel_mfi` 默认 `false`；关闭时 `VirtualIap2Link` 完全保持原 `MfiLengthMemory` 路径。

### 命名空间与强身份

- 命名空间 = 稳定实例 + 固件 + 通道 + 策略项。实例只接受本机绑定派生的完整摘要：`rx1_` + 40 个十六进制字符（`ReceiverCompatibility.Policy.memoryKey`）或 `mfi2_` + 64 个十六进制字符（`ReceiverFingerprint.handshake`）。`rx1_`、`rx1_tunnel`、非十六进制后缀等不完整键一律拒绝。
- 固件取 0x1D01 参数 4；缺失记 `unknown`。通道为 `BLUETOOTH` / `IAP2_TUNNEL` / `AUDIO`，策略项为 `MFI_CHALLENGE_LENGTH` / `AUDIO_PROFILE`；任一维度不同都不共享结论。
- 缺少强实例（空白、`unknown`、`tunnel`、仅 0x1D01 名称/型号/厂商拼接）时不生成键、不读写 SharedPreferences，只保留当轮记忆。同型号同固件的两台车机因此不会共用一条 `unknown` 档。

### 失效、预算与重置

- TTL 默认 30 天；读取时超过 TTL 或 schema 版本不匹配的记录失效并移除。
- 存储上限 64 条，超出后按 `updatedAtMs` 淘汰最旧记录；无法解码或版本不符的坏键也计入上限并优先淘汰。
- 单轮探测预算默认 3 档（与隧道基线 `[20, 32, 16]` 一致），由 `beginAttempts` 的 `budget` 截断。
- 断链预算默认 2 次：同一首长度连续把链路打断达到阈值后移到队尾，但不写成拒绝；成功或任何可归因结果清空该预算。移位只在非拒绝候选内进行，明确拒绝的档位始终留在队尾；非拒绝候选全部被移过时清空预算并回退 `planAttempts` 顺序（按实际候选数，不使用固定阈值），避免永久锁死或把 rejected 顶到首位。
- 手动重置提供 `reset(namespace)`、`resetInstance(instance)` 与 `resetAll()`；只清 `compatibility_memory_v1` 的 `cm1_` 键，不触碰旧的 `mfi_length_memory`。`instance` 通常是 `Policy.memoryKey`，它已包含固件与能力指纹，因此 `resetInstance` 只清当前实例键；固件变化后清旧键需用 `resetAll` 或按旧键单独 `reset`。

### 学习故障矩阵

| 结果 | 来源 | 是否落盘 |
| --- | --- | --- |
| 成功 | 首个候选收到 0xAA03 签名 | 是（长度结论） |
| 明确拒绝 | 0xAA04 | 是（长度结论） |
| 静默 | 链路未断但窗口内无应答 | 是（长度结论） |
| 普通网络失败 | 挑战等待中链路断开/复位 | 否（只推进有界断链预算） |
| 用户取消 | 宿主停止 | 否 |

迟到档位成功仍不训练（与原实现一致）。开关打开后的隧道切片与旧路径有三处有意差异：① 断链不再立即 `recordHardRejected`，改为不写长度结论、连续达到预算后移位；② 全静默时使用 `beginAttempts` 的跨连接轮换（旧隧道只按固定顺序）；③ 新增 TTL/schema/容量/手动重置契约。这些差异只在开关打开后生效。

### 旧键迁移

- 只迁移可证明属于同一实例且语义兼容的旧成功档：旧键必须通过强实例校验（`mfi2_` 绑定摘要），且新命名空间为空。
- 当前隧道旧键由 0x1D01 名称/型号/厂商拼接，无法区分同型号同固件的两台设备，因此**不迁移**；静默/拒绝/回试游标带有旧实现语义，也不跨实现复用。

### 隔离矩阵与覆盖

- `CompatibilityMemoryTest`：同型号同固件双实例交替取回、蓝牙/隧道隔离、TTL、固件变化、schema 升级、手动重置（含固件作用域）、故障矩阵、弱身份当轮结果、探测预算、跨连接轮换、容量上限与坏键淘汰、断链预算（含 rejected 恒在队尾、按实际候选数回退）、旧键迁移、开关默认值与 `tunnelMfiExperiment` 的 Context 门控。
- `VirtualIap2LinkTest`：强实例 A/B 的隧道首试长度互不污染、蓝牙结论不进入隧道、固件变化重新探测、scoped `SUCCESS`/`EXPLICIT_REJECT`/`SILENT` 写路径及下一连接取回、全静默轮换游标、断链预算移位与成功清空、取消不写结论且不推进预算、无强实例时仍按基线。
- `MfiLengthMemoryTest` 与既有隧道/蓝牙用例继续覆盖旧默认路径，证明抽取纯函数没有改变旧排序语义。

### 验证与边界

- 门禁：`./gradlew spotlessCheck :app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebug :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.*' --tests 'com.mcarplay.app.usb.*'`。standard 单测 3093 个、remote 过滤单测 115 个，均 0 失败 / 0 跳过；Spotless、lint、standard debug APK 构建通过。
- 只有 JVM 证据，没有实车验收。L3 仍需：开关打开的 debug 构建在两台同型号同固件接收端上交替重连并各自取回结论；固件升级后旧结论失效；TTL 与手动重置；匿名接收端不写盘；蓝牙与隧道结论隔离；断链预算不会导致永久重试或错误拒绝。
- `AirPlayClient` 现在用 `CompatibilityMemory.tunnelMfiExperiment(context)` 一次判定同时锁定开关与持久化 Context：关闭时 `mfiContext` 传 `null`，旧隧道 `MfiLengthMemory` 路径保持历史进程内语义；打开时才允许跨进程持久化。`sessionCancelled = { sessionStopping }` 区分宿主停止与普通链路失败。`compat_memory_tunnel_mfi` 在下次构造链路时被读取；L3 可通过调试构建的共享偏好注入开启（与 C2-2 相同），默认保持 `false`。
- 回滚：把 `compat_memory_tunnel_mfi` 写回 `false`（或清掉运行时开关），下一次构造隧道链路即回到原 `MfiLengthMemory` 进程内读取；新 `compatibility_memory_v1` 数据可用 `resetAll` 清除，旧 `mfi_length_memory` 未改动。

## 2026-12-13：C3-4V 按本端发送能力收敛 HEVC 提议（#216）

### 分类与历史检查

- 分类：**G0（公共能力声明缺陷）**。根因不是某个接收端选错解码器，而是发送端的 SETUP `features` 可能声明本端无法产出的格式；修复放在兼容策略层，不新增品牌、型号或固件谓词。
- 已查关联历史：#169 已把 `offerHevc` 默认改为 false，并保留 `buildSessionSetupBody(includeHevc=true)` 的显式 opt-in；#62 为手动 `MERCEDES_MB_E` 预设单独撤回 HEVC（M52）；A32 记录“接收端单方能力声明可能让只按交集选解码器的接收端等待永不出现的流”；A31 的 `mainBuffered` 提议是独立行为，未在本切片合并。`ReceiverCompatibilityTest.hevcIsNotOfferedUntilTheVideoEncoderSupportsIt`、`SessionSetupBodyTest` 与 `VehiclePresetTest` 已覆盖既有默认值和手动预设的 false 结果。
- 追溯到的既有值：pre-#169（`0168e993`，`offerHevc = !roewe490`）对非 Roewe 接收端无条件提议 HEVC；#169 起 `Policy.offerHevc` 默认 false，`VehiclePreset.GENERIC` 与 `MERCEDES_MB_E` 显式赋 false，自动身份与其它手动预设均沿用默认 false。CarWith 源始终是 H.264，`VideoSender` 外部源路径原样透传，Surface 路径创建 AVC 硬编码器，`CarWithTranscoder` 解码 H.264 后仍重编码为 AVC；仓库没有 HEVC 解码或编码实现。现有实车记录里 `/info` 的 `hevcInfo` 只在 SETUP 已提议 HEVC 后出现，不能作为提议前声明；因此接收端声明维度的生产输入保持未知，按交集保守处理。既有接收端规则（A32/M13/M52）只是把 false 写在不同层级，未表达“本端能力优先”的优先级。

### 基准与实现边界

- 实际实施基线为 `dev @ 19306681`（W4-A3 #215 / PR #272 已合入）。前置 C3-2（#213 / PR #271）merge commit 为 `450613f2`；任务拆分登记的 `f956ee6` 只用于拆分，不是本轮起点。
- `ReceiverCompatibility` 新增本端能力模型：`VideoCodec`、`LocalVideoSendPath`（CarWith H.264 透传、Surface AVC 硬编、手机端 AVC 转码）与 `LocalVideoCapability`。`sendableCodecs` 由实际发送路径汇总，当前只有 `H264`；`offerHevc(receiverDeclaresHevc)` 表示“接收端声明 ∩ 本端可发送”，未知声明按交集保守处理。
- `ReceiverCompatibility.resolve()` 在 `applyPreset()` 之后统一收敛 `offerHevc`，优先级高于接收端规则、手动预设与兼容记忆；既有预设里的 false 赋值保留为显式回滚位。`CompatibilityResolver` 把 `OFFER_HEVC` 的来源归因为 `LOCAL_HARD_CONSTRAINT`，并保留输入侧候选不标记为胜出，维持每字段恰好一条来源归因。
- `AirPlayClient.runSetup()` 增加线级最终门控：即使 `Policy.offerHevc` 被旧配置、记忆或未来预设误置为 true，本端能力未实现 HEVC 时也不会把它传给 `buildSessionSetupBody`；序列化层原有的显式 opt-in 契约保持不变。
- 未改编码器内部、握手、keepalive、媒体时序、H.264 尺寸/回退/HID 语义、架构 allowlist 或 lint baseline。

### 接收端声明 × 本端能力交叉矩阵

| 接收端声明 | 本端发送路径 | 本端可发送 | 当前提议 `hevc` | H.264 协商 |
| --- | --- | --- | --- | --- |
| HEVC | CarWith H.264 透传 | H.264 | false | 保留 |
| HEVC | Surface AVC 硬编 | H.264 | false | 保留 |
| HEVC | 手机端 AVC 转码 | H.264 | false | 保留 |
| 仅 H.264 | 任一路径 | H.264 | false | 保留 |
| 未知/未声明 | 任一路径 | H.264 | false | 保留 |

矩阵按 4 类接收端身份（HEVC 声明、仅 H.264、未知、SAIC Roewe 490.0）× 三种发送路径展开为 12 组回放用例；未知接收端、WinPlay、DiPlay、MIB3、CHERY、SAIC 490.0 以及全部 `VehiclePreset` 另有策略层断言。接收端声明 HEVC 不会改变除 `offerHevc` 外的任何字段；未来本端实现 HEVC 后仍须接收端声明为 true，单独本端能力不会放宽交集。

### 前后提议回放与虚拟接收端

- 回放按仓库真实基线建模，而不是假设“旧行为只按接收端声明”：pre-#169（`0168e993`，`offerHevc = !roewe490`）对非 Roewe 接收端无条件提议 HEVC，与接收端声明无关；pre-#216（本分支起点）已恒为 false；本切片同样 false，但新增了本端能力硬约束与来源归因。
- `VideoCapabilityFallbackReplayTest.historicalUnconditionalOfferIsWithdrawnByLocalCapability` 对 4 类接收端 × 3 条本端路径断言：pre-#169 仅 Roewe 490.0 撤回、其余无条件提议；pre-#216 与当前决策全部 false。`setupFeatureReplayKeepsH264AndDropsHevc` 直接比对 SETUP `features`：pre-#169 包含 `hevc`，pre-#216 与本切片一致且不含 `hevc`，其余 `h.264Level5.1`、`videoPlayback`、`viewAreas` 不变。
- `VideoCapabilityFallbackReplayTest.virtualHevcDeclaringReceiverNegotiatesH264AndReceivesAvcFrames` 使用 `VirtualAirPlayRtspReceiver`：`/info` 单方声明 `hevcInfo`，SETUP 应答按双方交集启用能力；实际收到的 SETUP `features` 不含 `hevc`，随后主屏流仍发送 avcC VideoConfig 与 H.264 帧，证明回退路径真实走通。
- `VideoOfferWireGateTest` 直接调用 `runSetup` 使用的同一门控 `AirPlayClient.sessionSetupHevcFeatureEnabled`，覆盖当前与未来能力路径；`ReceiverCompatibilityTest` 新增跨声明/跨预设矩阵、本端能力模型和 `LOCAL_HARD_CONSTRAINT` 归因断言。`SessionSetupBodyTest`、`VehiclePresetTest` 未改动。

### 验证与边界

- 门禁：`./gradlew spotlessCheck :app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebug :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.*' --tests 'com.mcarplay.app.usb.*'`。standard 单测 3102 个、remote 过滤单测 115 个，均 0 失败 / 0 跳过；Spotless、lint、standard debug APK 构建通过。
- 只有 JVM 与虚拟接收端证据，没有实车 L3。当前基线的线上行为在默认路径上与此前一致（`offerHevc` 已为 false）；本切片改变的是“任何预设/声明/记忆都不能绕过本端能力”的结构性保证，因此不据此宣称任何车型支持或默认启用新能力。
- L3 要求：在已登记接收端上确认 SETUP `features` 不含 `hevc`、H.264 出画/尺寸/触控与改动前一致；至少覆盖一个未知接收端和一个此前报告过 HEVC 声明的接收端。只有在真实 HEVC 发送实现并验证后才评估把 `HEVC` 加入 `LocalVideoCapability.sendableCodecs`，本切片不提供该默认开启。
- 回滚：撤回 `LocalVideoCapability` 的硬约束与 `runSetup` 线级门控，恢复 `Policy.offerHevc` 的旧调用路径；各手动预设原有的 false 赋值和 `manual.mercedes-mb-e.no-hevc` 诊断标签未删除，可独立保留。

## 2026-12-13：C3-4A 按发送端实现门控 mainBuffered 音频提议（#217）

### 分类与历史检查

- 分类：**G0（公共实现缺陷：声明未实现能力）**。门控依据发送端实现事实，而不是接收端品牌、型号或固件；未知身份、其他品牌和已登记画像使用同一规则。
- 已查关联历史：#164 §6（能力声明与实现对齐）、#190 目标架构、#213/PR #271（策略边界冻结）、#215/PR #272（稳定实例记忆）、C3G-A31/A32/M51、`docs/CARPLAY-REVIEW-2026-11-01.md` 的能力声明审计、`CARWITH-ENTRY-FINDINGS.md` 的 MB_E-P HyperCar 轮（`mainBuffered_proposed=false`）、`SessionSetupBodyTest`、`AudioChannelStarterSourceContractTest` 与既有 AAC/PCM 协商用例。未发现“必须按接收端身份撤回”的既有修复；相同症状（接收端等不到缓冲音频）的根因在发送端缺实现，因此不新增身份例外。
- 与 A32/HEVC 分开：HEVC 由视频编码器实现决定；本切片不修改视频、编码器、握手、keepalive 或媒体时序，只撤回音频能力提议。

### 基准与实际范围

- 实际实施基线：`dev @ 19306681`。前置 C3-2 #213 / PR #271 合入 `450613f2`，W4-A3 #215 / PR #272 合入 `19306681`，均已核对为祖先；任务拆分登记的 `f956ee6` 只用于拆分，不是本轮起点。
- 生产改动：`compat/ReceiverCompatibility.kt` 增加发送端实现事实 `SENDER_IMPLEMENTS_BUFFERED_AUDIO=false`，并澄清 `offerMainBufferedAudio` 只是接收端策略意图；`airplay/AirPlayClient.kt` 的 `runSetup` 以 `intent && implementation` 决定初始 SETUP 能力集，日志同时打印策略意图、发送端实现与最终结果，避免只读决策追踪时把意图误当成线上提议。`buildSessionSetupBody` 保持可独立构造能力集，供测试、诊断与实现 type-103 后的回滚实验使用。
- 策略矩阵保持原值：未知/其他品牌/已登记画像的 `offerMainBufferedAudio` 仍为 `true`，手动奔驰仍为 `false`；改动只发生在线上提议。可观察行为变化 1 项：初始 SETUP 的 `features` 不再包含 `mainBuffered`。

### 追踪与回放矩阵

- `offerMainBufferedAudio` 只被 `AirPlayClient.runSetup` 消费。type 100（MainAudio/PCM）与 type 102（MainHighAudio/AAC-LC）候选仍由 `audioCandidates` 从 `/info audioFormats` 生成；`AudioChannelStarter` 的连接、动态补启、claim 归还重试和音乐/导航音频桥均不读取该字段。
- 三类音频能力样本分别验证：有可用 media PCM/AAC → type 100/102；`audioFormats` 缺席 → 协议基线 type 100；显式空清单 → 仅视频（用户兜底开关仍可动态补启 type 100）。
- L1/L2 覆盖：
  - `MainBufferedAudioOfferTest`：门控矩阵（未知、CHERY、VW、WinPlay、MIB3、手动奔驰；自动策略意图为 `true` 但实际提议被压制）、SETUP 能力集保留其它项、type 100/102 候选、空清单仅视频、缺席基线。
  - `MainBufferedAudioCapabilityReplayTest`：真实 RTSP 报文断言初始 SETUP 无 `mainBuffered` 且其余能力保留；能力样本分别建立 type 100（并实际收到 RTP）/基线/仅视频；显式空清单后动态补启仍回到 type 100；线上不出现 type-103 流 SETUP。
- 既有回归：`SessionSetupBodyTest` 继续覆盖报文构造器的独立撤回/恢复；`AudioChannelStarterSourceContractTest` 固定候选与动态补启接线；`VehiclePresetTest`、`CompatibilityResolver*` 继续断言策略矩阵与冻结快照未变。

### 验证与边界

- 门禁：`./gradlew spotlessCheck :app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebug :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.*' --tests 'com.mcarplay.app.usb.*'`。standard 单测 3101 个、remote 过滤单测 115 个，均 0 失败 / 0 跳过；Spotless、lint、standard debug APK 构建通过。
- 只有 JVM/L1/L2 证据；**L3 待做**：在当前已验证接收端上对照有/无 `mainBuffered` 提议的带音频冷启动、音乐与导航提示、仅视频和动态补启，并记录同一候选的协议顺序与音画结果。L3 通过前不宣称任何车型音频通过，也不把本门控写成设备验证结论。
- 回滚/实验：`SENDER_IMPLEMENTS_BUFFERED_AUDIO` 是唯一实际提议门控，改为 `true` 即恢复旧的“按策略提议”行为（仅应在真正实现 type-103 的构建中使用）；策略层的手动奔驰撤回独立保留。撤回本切片不影响其它音频兼容规则。

## 2026-12-14：C4-4~6 几何灰度证据与按端回退验收（#214）

### 任务与基线

- 分类：**能力驱动的默认关闭实验验收（C4-4~6），不是接收端例外，也不是启用决定**。C4-3 的生效几何只由本轮 `/info` 能力事实和 `displayPanels` 冲突判定驱动，不按车型、品牌或固件分支；本轮不新增 G3 规则，不改变任何默认值或 `app/lint-baseline.xml`。
- 首个实施基线：`dev @ 7c1b9600cae3919f28377a39a5e796816aad8df8`；2026-12-15 rebase 到 `dev @ 3a771853` 后复核：`CompatibilityPrefs` 开关名 `compat_stream_geometry_experiment`、`ReceiverCompatibility` 的 `compat.stream-geometry`/`useStreamGeometry` 与 `DisplaySurfaceReport.streamGeometry`/`CarWithVideoNegotiation.decide` 行为均未变化，`dev` 自 `7c1b9600` 起的新提交（#281 iAP2 时序、Wi-Fi 切换/权限、socket lease、发布流水线）不触及 C4-3 路径。前置 C4-3 #211 / PR #275 合入 `97489a84`，TI-8 #206 / PR #220 合入 `472843a3`，均已核对为当前 HEAD 的祖先；任务拆分基线 `f956ee6` 只用于拆分，不是本轮候选。本任务候选提交 SHA 记录在 #214 Draft PR；本节只登记实施基线，不把它写成设备候选。
- 本轮改动：只新增证据/矩阵文档与 `app/src/test/java/com/mcarplay/app/replay/StreamGeometryReleaseRollbackMatrixTest.kt`；`observable_behavior_changes=0`。实验仍默认关闭，未按任何接收端启用，也没有生产代码、默认策略、Gradle 或 lint baseline 变更。
- 完成边界：本任务停在独立复审与 L3 门禁前。下文所有“候选”都不是设备通过；未取得同候选 L3 前不得启用，也不得写成车型或品牌支持。

### 历史检查与根因边界

- 已查：`docs/ARCHITECTURE-REFACTOR.md` 的 C4 行、[Issue #164](https://github.com/wangxso/mcarplay/issues/164) §4.2/§6/§12/§14、[#190](https://github.com/wangxso/mcarplay/issues/190)、#211/PR #275（C4-3）、#206/PR #220（TI-8）、#62（`displayPanels` 1728 实验）、#127（车机尺寸协商）、#149（奇瑞 1920×720）、#186（仪表盘几何路径）、#214 本任务；`DisplayGeometry`、`DisplaySurfaceReport`、`AirPlayClient` 的 `/info` 分支、`AttemptScreenPlanFactory`、`EventCommandRouter`，以及 `DisplayGeometryTest`、`DisplaySurfaceReportTest`、`StreamGeometryTouchReplayTest`、`StreamGeometryDashboardTouchTest`。
- 规则台账：C3G-A18（`preferVehicleResolution` 通用能力）、A22（尺寸不符转码）、A23（宽高比转码与软件端排除）、M11/M23/M24/M38/M47/M48（手动预设字段）、P14（首帧几何转码）、P17（HID 描述符范围优先）。这些规则都不以 C4-3 为前提，也不被本任务改写。
- 结论：本轮没有发现需要新增接收端例外的根因。C4-3 是“同一份生效几何同时驱动画面与输入”的通用算法；证据缺口在设备侧，不在身份谓词。相似症状（奇瑞 1280/1920 偏移裁切、MB_E 1728 面板冲突）按现有能力/运行时事实分别处理，不合并为一个身份规则。

### C4-3 当前可观察边界（源码事实，非设备结论）

- **关闭（默认）**：`useStreamGeometry=false`，`SetupInfo.streamGeometry=null`；屏幕协商使用既有 `displays[0]`/面板几何，HID 使用描述符逻辑范围（缺失时回退 `displays[0]`）经 `mapCarLifeTouch`。日志不出现 `C4-3`。
- **开启**：仅当本轮 `/info displays[0]` 有合法像素几何、`displayPanels` 中没有同 UUID 的冲突视频表面、视区在原始显示帧内、且修正后的编码画布在 CarWith 精确请求预算内时，才生成 `StreamGeometry` 快照。快照的 `encodedWidth/Height` 是屏幕协商的输入；HID 按“HID 逻辑范围 → 显示 → 有效视区 → 反向旋转 → CarWith 源画布”用同一快照逆映射。**协商优先级**：`CarWithVideoNegotiation.decide` 仍会让非 CANDIDATE 的登记布局覆盖该输入；当前 P1 画像的登记布局是 `1920×720`，因此实际 `0x18007` 请求是 `1920×720`，而不是快照算出的 `1922×720`。L3 必须分别记录快照 encoded、登记布局与实际请求/SPS。
- **成对回退**：几何缺失、面板表面冲突、视区越界、修正画布超预算或实验关闭时，`streamGeometry` 为 `null`；屏幕协商与 HID 同时回到现行基线，不存在只切换一侧的中间态。开关变化在策略冻结/重连时整体生效，避免同一连接内画面和触控短暂使用不同坐标系。
- **旧规则隔离**：C4-3 生效时不叠加 #62 的 `experimentalPanelGeometry`（`AirPlayClient` 在快照非空时把它置空）；仪表盘继续使用实验前的显示尺寸（#186）；`transcodeOnGeometryMismatch`/`transcodeOnAspectMismatch`/`transcodeFromStart` 等策略字段不因本开关改变；HID 描述符缺失时仍保留旧的 `mapCarLifeTouch` 回退。
- **无持久记忆**：当前 C4-3 只有进程内偏好 `compat_stream_geometry_experiment`（默认 `false`，无生产 UI 调用点），没有按接收端的几何记忆或自动启用路径。手动“通用”预设显式清除 `useStreamGeometry` 与 `compat.stream-geometry` 标签。

### C4-4 精确匹配候选（待验证，不启用）

“精确匹配”指本轮 `/info` 输入画像足以无歧义地重建有效几何，并且已记录的面板/真机行为可与算法输出对照；它不是按接收端名称匹配。以下候选都必须先完成同候选 L3，当前不得写入任何启用列表。

| 候选 | 精确输入画像 | 算法输出（L1/L2） | 既有可引用证据 | 为什么仍只是候选 | 所需 L3 |
| --- | --- | --- | --- | --- | --- |
| C4-4-P1 | `CHERY / Tiggo / 320.17.7`；`displays[0]=1280×720`、`243×91mm`；无 `viewAreas`/`initialViewArea`/`displayPanels` | 非方像素修正 → 编码 `1922×720` | 2026-12-01 报告的五次 `/info` 均为该画像；真 iPhone 在同一布局创建 `1922×720` 虚拟屏（`720×243/91≈1922.6`）；2026-11-28 报告同画像存在触摸偏移/右侧裁切反例 | 两份报告都缺完整首个 VideoConfig/SPS、源/目标矩形和 HID 逻辑范围；C4-3 本身没有任何实车对照 | 同一候选、固定手机与车机，A/B 记录实际 SPS、出画比例、四角+中心+黑边触点、重连；关闭实验确认成对回退 |
| C4-4-P2 | `CHERY / Tiggo / 320.17.7`；`displays[0]=1920×720`、`292×109mm`；面板元数据未记录（需复核） | 修正比例约 1.005，在 ±1% 内 → 编码 `1920×720` | 2026-11-26 报告该 `/info` 画像；M1E 样本 2026-10-31 单独记录视频 `1920×720`（不是 `/info` 证据，也未重复 mm）；2026-11-26–27 同画像 T2 轮实际 SPS `1920×720` | 固件/年款/报告实例未与 P1 分开登记；同画像在不同报告出现两种 `displays[0]`，不能按身份合并 | 同上，且必须核对车机固件与 P1 是否同一实例 |
| C4-4-P3（通用回退，不命名） | 任意未知/其他品牌接收端，`displays[0]` 合法 + 无面板冲突 | 由物理尺寸决定修正；无物理尺寸时按原始像素 | 仅 L1/L2 通用算法 | 没有设备证据；不能把 P1/P2 的结论外推到未知身份 | 至少一台未知接收端 + 一台其他品牌负例；正常基线不受影响 |

明确**不进入 C4-4**：

- `Mercedes-Benz / MB_E-P-4`（`1624×1278` + 同 UUID `displayPanels` `1728`）：`streamGeometry` 返回 `null`，画面和 HID 同时保持基线；继续使用手动 MB_E 预设，不把 1728 面板假设自动带给其他接收端。
- WinPlay/DiPlay/MacPlay 等软件接收端：`displays[0]` 由主机配置或可自行缩放，缺少稳定面板画像；先按 C4-5 的软件端条件验证，不作为精确匹配。

### C4-5 有条件启用候选与待验证清单

当前**可启用范围为空**：实验默认关闭，不按任何接收端启用。以下只是按证据强度排序的验证顺序；“条件启用”指在取得同候选 L3 且完成成对回退后，单独评审是否对该画像打开，不是本轮决定。

| 优先级 | 样本 / 画像 | 现有证据（C4-3 前） | 待验证条件 | 不能启用的原因 / 缺测 |
| --- | --- | --- | --- | --- |
| 1 | `RCV-OEM-CHERY-ARRIZO8-M1E` / `RCV-OEM-CHERY-TIGGO-320177`，`CHERY / Tiggo / 320.17.7`；P1/P2 两种 `displays[0]` | 艾瑞泽 8 历史 L3/L4（2026-10-31、11-26、12-10、12-11）；2026-11-28 同画像触摸偏移/裁切反例 | 同候选 C4-3 on/off：出画、比例、四角/中心/黑边触点、断开立即重连；关闭后视频+HID 成对回退 | 同候选 C4-3 未做；P1/P2 固件与实例未分开；历史 L3 不是本轮候选 |
| 2 | `RCV-AM-CARLETTER-47582`（`mrkoo_v1.0.0.0518`、`srcvers=475.8.2`、`1200×1672`） | 2026-12-05 实车两轮画面/触控/日夜正常（L4，候选 `1543164`） | 补 `/info displays[0]` 的像素+物理尺寸、`viewAreas`/`displayPanels`、HID 逻辑范围；C4-3 A/B 与竖屏触点 | 没有 `displays[0]` 物理尺寸和 C4-3 记录；竖屏/后装不能套用奇瑞证据 |
| 3 | `RCV-SW-WINPLAY-125` / `-124` | WinPlay 台架 L2/L3（2026-11-26 S1–S5；`201-r4b-*` 6/6 `L2_PASS`） | 固定 WinPlay 显示配置与固件后做 C4-3 A/B；确认软件端自缩放与 HID 范围 | 显示面由用户配置，无稳定面板画像；C4-3 可能把自报几何变成不必要的编码尺寸 |
| 4 | `RCV-SW-DIPLAY-010` | DiPlay L3 台架 S1–S5（2026-11-26；wire `0.1.0`） | 固定平板分辨率/主机版本；记录 HID 描述符范围；C4-3 A/B 与重连 | 软件端可自缩放；当前 DiPlay 重连本身仍待验 |
| 5 | `RCV-SW-MACPLAY-124` | 2026-11-26 冷启动通过、立即重连失败 | 先解决重连失败，再做 C4-3 | 重连反例；不能作为启用候选 |
| — | `RCV-OEM-MERCEDES-MBE-P4` | 多个单轮/失败报告（issue #62）；面板冲突 | 仅在冲突消除并有同候选 L3 后重评 | 当前 C4-3 必然回退到基线；保留手动预设 |
| — | 未知/其他品牌（`RCV-UNKNOWN-*`、BMW、VW、SAIC 等） | 无 C4-3 证据 | 负例：确认默认关闭和成对回退 | 不能按身份启用；不追求“全覆盖”而绕过 L3 |

每个候选项的 L3 必须同时回答下列问题，缺一项即不能启用：

1. **出画**：同一候选在开/关两轮都出画；记录 `VIDEO: ✓ CarWith VideoConfig`、实际 SPS、`AIRPLAY: C4-3` 快照，以及 `carWithLayout` 登记值 → `CarWithVideoNegotiation.decide` → 实际 `0x18007` 请求尺寸的完整链路（P1 当前预期登记布局 `1920×720` 覆盖快照 `1922×720`）。
2. **比例**：画面无横向/纵向裁切、拉伸或黑边异常；记录接收端实际显示尺寸与请求尺寸的差异。
3. **关键触点**：四角、中心、视频边缘/黑边边界逐点命中；带 `viewAreas` 时黑边外触点应夹到视频边缘，不能落到源画布外。记录 `EVENT: 触摸坐标范围` 与 `EVENT: C4-3 触摸按同一流几何逆映射`。
4. **重连**：断开后立即重连，画面与触控仍使用同一快照；旧 generation 事件不进入新轮。
5. **失败回退**：缺几何/面板冲突/超预算或关闭开关时，视频与 HID 同时回到基线；不得只回退一侧。
6. **成对回退**：A（关）→ B（开）→ C（关）同一设备同一构建，B→C 的画面尺寸、触点结果与 A 一致；保留三轮脱敏报告。

### C4-6 记忆与旧规则收敛建议

- **记忆**：本轮不新增按接收端的 C4-3 持久记忆，也不把 L3 结果自动提升为默认。若后续需要记忆，必须：
  - 只用强实例作用域（本机绑定派生），键包含实例、固件/`srcvers`、`displays[0]` 原始像素、物理尺寸、`viewAreas`/`initialViewArea`、旋转、同 UUID `displayPanels` 是否一致、候选 SHA；
  - 与视频和 HID 成对存储/失效，任一字段变化即失效；有 TTL、schema 升级失效、探测预算和手动重置；
  - 关闭实验、选择手动“通用”或删除记忆后，视频与 HID 必须在下次重连一起回退；
  - 不得仅凭一次 L3 或一个接收端报告跨固件/跨型号继承。
- **旧规则收敛候选**（保留到有证据再动）：
  1. `ReceiverCompatibility.carWithLayout` 对 `CHERY/Tiggo/320.17.7 + 1280×720 + 243×91mm` 请求 `1920×720`，C4-3 的同一画像算出 `1922×720`。两者相差 2 px，来源不同（登记布局 vs 通用非方像素修正）；`CarWithVideoNegotiation.decide` 当前让非 CANDIDATE 的登记布局覆盖快照输入，所以 P1 的实际请求仍是 `1920×720`；P2（`1920×720/292×109mm`）不命中该登记分支，实际请求保持 `1920×720`。启用 C4-3 前必须用 L3 比较车机实际采纳的 SPS，确定唯一真值；`StreamGeometryReleaseRollbackMatrixTest` 已固定“登记布局当前优先”的顺序，不能把 1922 写进登记表。
  2. #62 `usePanelVideoGeometry` 与 C4-3：C4-3 遇到同 UUID 面板冲突直接放弃快照，因此两者不会同时生效；保留手动 MB_E 预设，不把 1728 假设自动泛化。
  3. `AirPlayClient` 写入、`AttemptScreenPlanFactory` 消费的 `experimentalPanelGeometry` 与 `streamGeometry`：快照非空时旧面板实验被置空；需要 L3 确认实际 `VideoConfig` 只跟一个来源。
  4. HID 描述符范围优先于 `/info`（P17）与 C4-3 逆映射：描述符缺失才走 `mapCarLifeTouch` 回退；不要为启用 C4-3 删除该回退。
  5. 仪表盘 #186 继续使用实验前尺寸；C4-3 只作用于 CarPlay 投影。
  6. `transcodeOnGeometryMismatch`/`transcodeOnAspectMismatch`/`transcodeFromStart` 与 C4-3 相互独立；本轮不合并、不移除。
- **可删除/合并范围**：本轮为零。没有同候选 L3 前，删除任何旧回退或登记布局都会把“未验证”写成“已收敛”。

### 证据矩阵（缺测显式标记）

符号：`✓` 设备确认；`△` 仅链路/发送/单轮；`✗` 明确失败；`—` 未测或没有同候选证据。历史设备证据的候选 SHA 与 C4-3 本轮候选不同，不能当作本轮 on/off 对照。

| 样本 / 固件 | 已记录 `/info` 与面板画像 | 历史候选 SHA / 证据（C4-3 前） | C4-3 关：出画/比例/触点/重连 | C4-3 开：出画/比例/触点/重连 | 关→开→关成对回退 | 失败回退（缺几何/冲突/超预算） | C4-4/5/6 判定与缺测 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `RCV-OEM-CHERY-ARRIZO8-M1E`（`M1E_...`，`320.17.7`） | P2 关联：M1E 样本 2026-10-31 记录视频 `1920×720`（非 `/info`）；2026-11-26 同协议画像报告 `/info=1920×720`、`292×109mm`（固件与 `displayPanels` 未记录） | `dev @ 9ac1b4c` / `main @ df4c81d`（2026-11-26 S1–S6 L3）；`783fd63`（0.1.3-test.4，单次 L3/L4）；`6417263`（0.1.3-rd，107 分钟 L3/L4）；`77742aa9`（0.1.9-debug，W3-A 3 场景 L3）；`0a88efaa`（0.1.8-debug，G2-L3 7/7） | —（历史 L3 未跑 C4-3；同候选未测） | —（未测） | —（未测） | —（L1/L2 预期：缺失/冲突→基线；无设备失败回退记录） | C4-4-P2 候选；C4-5 优先级 1；C4-6 与 `carWithLayout` 1920/1922 收敛待 L3 |
| `RCV-OEM-CHERY-TIGGO-320177`（`320.17.7`，固件未记录） | P1：`1280×720`、`243×91mm`（2026-11-28/12-01 报告）；无 viewAreas/面板；车主称面板 1920×720 | `0.1.7-debug`（2026-11-28，两轮 L4 待验：默认完整但触摸错，1920×720 右侧裁切）；`0.1.7` release（2026-12-01，五次 `/info` 同画像，缺音画/触控对照） | —（未测；历史反例不是 C4-3 对照） | —（未测） | —（未测） | —（L1/L2 预期：快照→编码 1922×720；无设备记录） | C4-4-P1 候选；C4-5 优先级 1；必须先补固件与实例 |
| `RCV-AM-CARLETTER-47582`（`mrkoo_v1.0.0.0518`，`475.8.2`） | 竖屏 `1200×1672`；`/info` 物理尺寸、viewAreas、HID 范围未记录 | `1543164`（2026-12-05 两轮 L4：画面/触控/日夜正常，音频无声为独立问题） | —（未测） | —（未测） | —（未测） | —（缺物理尺寸与描述符，暂不能构造快照） | C4-5 优先级 2；后装竖屏缺项 |
| `RCV-SW-WINPLAY-125` / `-124` | 用户在 WinPlay 侧配置（台架曾用 `1920×1080`、`3000×2000`）；无稳定物理尺寸 | `dev @ 9ac1b4c` / `main @ df4c81d`（2026-11-26 S1–S5 L3 台架）；`201-r4b-*` 6/6 L2 | —（未测 C4-3） | —（未测） | —（未测） | —（L1/L2 预期：缺物理尺寸→原始像素；无设备记录） | C4-5 优先级 3；软件端自缩放，非精确匹配 |
| `RCV-SW-DIPLAY-010` | 平板主机配置；HID 描述符与显示可不同 | `main @ df4c81d` / `dev @ 9ac1b4c`（2026-11-26 S1–S5 L3 台架，重连未验） | —（未测） | —（未测） | —（未测） | —（未测） | C4-5 优先级 4；重连本身待验 |
| `RCV-SW-MACPLAY-124` | macOS `26.6.2`；无物理尺寸记录 | `main @ df4c81d`（2026-11-26 冷启动通过，立即重连失败） | —（未测） | —（未测） | —（未测） | —（未测） | 不进入 C4-5；先修重连 |
| `RCV-OEM-MERCEDES-MBE-P4` | `displays[0]=1624×1278`；同 UUID `displayPanels` `1728` | `0168e99`（test.7 单轮画面/触控）、`2ce09bb`（test.8 黑屏）等；均为 issue #62 实验 | —（未测） | —（未测） | —（未测） | L1/L2：同 UUID 面板冲突→`null`，视频+HID 成对基线 | 不进入 C4-4；保留手动 MB_E 预设；需冲突消除后的 L3 |
| 未知 / 其他品牌（如 `RCV-UNKNOWN-HEADUNIT1`、BMW、VW、SAIC） | 未知；只有部分 `displays`/HID 记录 | 无 C4-3 证据 | —（未测） | —（未测） | —（未测） | L1/L2：无合法几何→基线；未知身份不启用 | 负例；C4-5 的通用回退要求至少一台未知 + 一台他牌 L3 |

历史证据的手机/系统/源版本沿用对应 `EV-*` 行，不在此表重复推断：

- `RCV-OEM-CHERY-ARRIZO8-M1E`：Xiaomi 17 Pro Max / Android 17 / HyperOS `OS4.0.4.0.XPBCNXM` / CarWith `4.0.20-20260923` / CarLife `8.8.5`（`EV-CHERY-M1E-20261031`）；2026-12-10 的 G2-L3 记录 Xiaomi 17 Pro Max / CarWith `4.0.23-20261016`；2026-12-11 W3-A 的索引只记录候选与 APK，手机/源未在该行重复。
- `RCV-OEM-CHERY-TIGGO-320177`：Xiaomi 2210132C / Android 16 / CarWith `4.0.21-20260929` / CarLife `8.8.5`（`EV-CHERY-TIGGO-20261128`）；2026-12-01 报告为 Xiaomi `2410DPN6CC` / Android 17 / CarWith `4.0.23-20261016` / CarLife `8.8.5`。
- `RCV-AM-CARLETTER-47582`：Xiaomi 18 Pro Max / Android 17 / HyperOS `4.0.31.0` / CarWith `4.0.23-20261016` / CarLife `8.8.5`（`EV-CARLETTER-20261205`）。
- `RCV-SW-WINPLAY-125` / `-124`：Xiaomi（型号脱敏）/ Android 17 / HyperOS `V816` / CarWith `4.0.23-20261016` / CarLife `8.8.5`（`EV-WINPLAY125-20261126`）；1.2.4 轮的手机/系统未记录。
- `RCV-SW-DIPLAY-010`：Xiaomi（型号脱敏）/ Android 17 / HyperOS `V816` / CarWith `4.0.23-20261016` / CarLife `8.8.5`；DiPlay 主机版本未记录（`EV-DIPLAY-20261126`）。
- `RCV-SW-MACPLAY-124`：Xiaomi（型号脱敏）/ Android 17 / HyperOS `V816` / CarWith `4.0.23-20261016` / CarLife `8.8.5`；macOS `26.6.2`（`EV-MACPLAY-20261126`）。
- `RCV-OEM-MERCEDES-MBE-P4`：Xiaomi 24031PN0DC / Android 17 / CarWith `4.0.23-20261016` / CarLife `8.8.5`（`EV-MBEP4-20261201`）；更早轮次见对应 `EV-MBEP4-*`。
- 未知/其他品牌：以各自 `EV-*` 或报告级记录为准；没有记录就不补推断。

C4-3 本轮的候选 SHA 只到 `dev @ 7c1b9600` / C4-3 合入 `97489a84`，没有任何设备 APK；矩阵中的 `—` 不是“未发现问题”，而是“没有同候选设备记录”。

### 验证与边界

- L0：本矩阵与上述缺测逐项复核；没有把历史 L3、台架或回放写成 C4-3 通过。
- L1/L2：`StreamGeometryReleaseRollbackMatrixTest` 固定“默认关闭、无身份启用、成对回退、P1/P2 精确画像、MB_E 冲突回退、策略字段不因实验改变”；`StreamGeometryTouchReplayTest` 继续覆盖真实 `EventCommandRouter` 的视频/HID 同源回放；`DisplayGeometryTest`/`DisplaySurfaceReportTest` 覆盖纯函数和元数据拒绝边界。
- L3（必须，尚未取得）：按 C4-5 的六项清单，在同一候选上对至少一个原厂画像（优先 P1/P2）完成关→开→关；另加一台未知或其他品牌负例。L3 通过前：不启用、不按端写入默认、不声明任何车型/品牌兼容。
- L4：本轮没有社区实车新证据；历史 L4 只对各自候选 SHA 与固件有效。
- 回滚：保持或写回 `compat_stream_geometry_experiment=false`（调试构建 ADB，见 `CompatibilityPrefs.streamGeometryExperiment`），强制停止并重启 App，下次连接即回到基线；手动“通用”预设同样强制关闭。没有按接收端的启用决定需要撤回，也没有 C4-3 记忆需要失效；若后续增加记忆，按 C4-6 的键与失效规则执行，并保留本轮证据历史。
- 相关文件：`app/src/main/java/com/mcarplay/app/airplay/DisplayGeometry.kt`、`DisplaySurfaceReport.kt`、`AirPlayClient.kt`、`compat/ReceiverCompatibility.kt`、`compat/CompatibilityPrefs.kt`、`session/AttemptScreenPlanFactory.kt`、`session/EventCommandRouter.kt`；本任务未修改这些生产文件。
