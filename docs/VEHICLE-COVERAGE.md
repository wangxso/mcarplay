# 车机适配覆盖表

更新：2026-12-17。覆盖矩阵是筛选视图；逐接收端、固件、构建和场景的证据以本文
「接收端兼容证据知识库」为准。矩阵中的勾选不能反推知识库字段，知识库中的规则命中也不能反推设备通过。

本表用于决定**先测哪些车机**，并记录每台车机走到了哪一步。它不是支持列表：只有按
`AGENTS.md` 要求在 `CARWITH-ENTRY-FINDINGS.md` 留下带日期的实机证据后，某一行才能标为通过。
「公开线索」列来自外部调研（2026-10-28 整理），本项目尚未逐条核实，只作测试优先级参考。

长期目标是让这张表成为 `ReceiverProfile`、兼容解析器和有界记忆的证据输入，而不是运行时
按车型查表的预设数据库。协议指纹相同而品牌不同时，应优先复用能力模型；只有确有专用协议
缺陷的接收端才保留兼容规则。总路线见
[Issue #164](https://github.com/wangxso/mcarplay/issues/164)。

提交新结果请使用 GitHub issue 表单「Vehicle compatibility report / 车机适配报告」，并附导出的脱敏诊断报告。
该表单同时用于**自愿 Beta**：参与者可审阅后再自愿提交，流程与分级见下节。

## 接收端兼容证据知识库

### KB-2026-12-17 — TI-9 证据索引扩编与查询自检（#208，文档汇总，无新增设备测试）

| 字段 | 内容 |
| --- | --- |
| 样本 ID | 原厂、后装、软件与未知样本共 30 个；新增 BMW MGU-44、BMW F34 NBT Evo、VW3161 ID MEB、VW Lavida（自报）、VW3106、Honda HFT/Alpine、Cadillac CT5、Porsche MIB2+/ALPINE、Mercedes MB_D-PP-4、WinPlay 1.3.0 等；待验/缺项逐条标注 |
| 固件 / 画像 | 样本表逐项列出 `firmwareVersion`、`srcvers`、EA、型号与厂商；未知写「未记录」/「缺项」；同一自报型号不自动合并实例 |
| 候选 | 索引基线 `origin/dev @ 4c40e1f6dcad42dcae212f2f26eb66be2b566141`（v0.1.9-test.5）；历史候选逐条保留原 SHA/tag；本轮未生成设备候选 APK |
| 场景 | 冷启动、音频加入、回原车再进、断开/立即重连、Wi-Fi 入网取消、强停后恢复、SDP 回连、C4-3 关/开；结果分画/声/触/重连 |
| 结果 | 设备结果与规则命中分表；虚拟接收端、离线回放、WinPlay 等软件台架不得标成车辆通过 |
| 层级 | L1 协议回放；L2 虚拟接收端/自动化；L3 本地台架或本地实车；L4 社区实车；同一行的层级与结果一并读取 |
| 状态 | `回归通过`、`历史通过`、`待验`、`实验`、`失败`、`缺项`、`过期`；反例另有 `NEG-*` 记录，过期另有 `EXP-*` 记录 |
| 来源 | 保留公开 Issue/PR 链接、仓库带日期条目、历史代码注释与文档出处；不复制原始日志、SSID、MAC、序列号或凭据 |
| 规则 | 复用 `RECEIVER-COMPATIBILITY.md` 的 C3G-A/M/P 台账、C4 能力实验和明确列出的 `C3G-GAP-*` 缺口；规则命中不等于设备通过 |
| 有效期 | 全库 2027-06-07 复核；任一候选 SHA、固件、默认策略或场景变化即对该行重评，不沿用旧结论 |
| 自检 | 见下方「receiver_evidence_index 自检」：键唯一性、样本外键、规则引用、表格列数、本地链接锚点与脱敏占位检查 |

本轮只修订三份允许文档（`VEHICLE-COVERAGE.md`、`RECEIVER-COMPATIBILITY.md`、`CARWITH-ENTRY-FINDINGS.md`），
不修改生产代码、测试、Gradle 或 `app/lint-baseline.xml`；`observable_behavior_changes=0`。2026-12-07 的基线段落已更新为 `KB-2026-12-17`；其后的
`KB-2026-12-10/11/14` 段落与公开链接继续保留，不删除、不改写历史结论。

### KB-2026-12-14 — C4-3 几何/HID 实验（#214）：仅 L1/L2，未做设备验收

| 字段 | 内容 |
| --- | --- |
| 样本 ID | 候选画像：`RCV-OEM-CHERY-ARRIZO8-M1E`、`RCV-OEM-CHERY-TIGGO-320177`、`RCV-AM-CARLETTER-47582`、`RCV-SW-WINPLAY-125/124`、`RCV-SW-DIPLAY-010`、`RCV-SW-MACPLAY-124`、`RCV-OEM-MERCEDES-MBE-P4`、未知样本；均未做 C4-3 |
| 固件 / 画像 | 见下方矩阵；精确匹配候选为 `CHERY / Tiggo / 320.17.7` 的 P1（`1280×720/243×91mm`）与 P2（`1920×720/292×109mm`） |
| 候选 | 文档/矩阵首个基线 `dev @ 7c1b9600`，2026-12-15 rebase 到 `dev @ 3a771853`；C4-3 前置合入 `97489a84`；本任务未生成设备候选 APK |
| 场景 | C4-3 关→开→关：出画、比例、四角/中心/黑边关键触点、断开立即重连、失败回退 |
| 结果 | 未测（`—`）。没有同候选设备报告；历史 L3/L4 未运行 C4-3 |
| 层级 | L1/L2（JVM/replay 证据矩阵）；无 L3/L4 |
| 状态 | 实验（未启用；默认关闭） |
| 来源 | `docs/RECEIVER-COMPATIBILITY.md` 2026-12-14 节；`docs/CARWITH-ENTRY-FINDINGS.md` 2026-12-14；`StreamGeometryReleaseRollbackMatrixTest.kt` |
| 规则 | C4-4~6（能力驱动、非 G3）；`compat.stream-geometry`；旧规则收敛见 `RECEIVER-COMPATIBILITY.md` |
| 有效期 | 2027-06-14；候选 SHA、固件、面板画像或 L3 结果变化即重评 |

**缺测矩阵**（`—` = 未测；历史证据不能代替同候选 C4-3 对照）：

| 样本 / 固件 | 面板画像 | C4-3 关 | C4-3 开 | 成对回退 | 判定 / 缺测 |
| --- | --- | --- | --- | --- | --- |
| `RCV-OEM-CHERY-ARRIZO8-M1E` | M1E 样本 2026-10-31 记录视频 `1920×720`（非 `/info`）；2026-11-26 同协议画像报告 `/info=1920×720`、`292×109mm`（固件与 `displayPanels` 未记录） | —（历史 L3 未跑 C4-3） | — | — | P2 候选；同候选 L3 未做 |
| `RCV-OEM-CHERY-TIGGO-320177` | `1280×720`、`243×91mm`；无 viewAreas/面板；车主称面板 1920×720 | — | — | — | P1 候选；固件/实例未记录 |
| `RCV-AM-CARLETTER-47582` | 竖屏 `1200×1672`；物理尺寸、viewAreas、HID 范围未记录 | — | — | — | 后装竖屏缺项 |
| `RCV-SW-WINPLAY-125/124` | 用户配置；台架曾用 `1920×1080`、`3000×2000`；无稳定物理尺寸 | — | — | — | 软件端自缩放，非精确匹配 |
| `RCV-SW-DIPLAY-010` | 平板主机配置；HID 描述符与显示可不同 | — | — | — | 重连本身待验 |
| `RCV-SW-MACPLAY-124` | macOS `26.6.2`；无物理尺寸记录 | — | — | — | 立即重连失败，先修重连 |
| `RCV-OEM-MERCEDES-MBE-P4` | `1624×1278` + 同 UUID `displayPanels` `1728` | — | — | — | 面板冲突，C4-3 成对回退；保留手动预设 |
| 未知 / 其他品牌 | 未知 | — | — | — | 负例未做；不能按身份启用 |

本条目没有新增 `EV-*` 场景行，因为没有任何同候选 C4-3 设备操作；历史 `EV-*` 行只对各自候选 SHA 与固件有效。

### KB-2026-12-11 — 奇瑞艾瑞泽 8 / 77742aa9 / W3-A #207 3 场景 L3

| 字段 | 内容 |
| --- | --- |
| 样本 ID | `RCV-OEM-CHERY-ARRIZO8-M1E` |
| 候选 | `77742aa9`，standard `0.1.9-debug (1090000)`，APK SHA-256 `78f386c097199be5f11071e8285287100ba8690cf968bde51018066db59ec53b` |
| 场景 | W3-A #207 3 场景：带音频冷启动、断开后立即重连、Wi-Fi 入网途中取消 |
| 结果 | 3/3 通过；`SCOPE_MISMATCH=0`；`ENDPOINT_CANCELLED`，无 `START_SESSION` |
| 层级 | L3 实车 |
| 状态 | 回归通过（W3-A L3，2026-12-11） |
| 来源 | `docs/CARWITH-ENTRY-FINDINGS.md` 2026-12-11；PR #249 |
| 规则 | R4b-2 跨轮状态写入权威切换 |
| 有效期 | 2027-06-11；候选 SHA、固件或场景变化即重评 |

### KB-2026-12-10 — 奇瑞艾瑞泽 8 / 0a88efaa / G2-L3

| 字段 | 内容 |
| --- | --- |
| 样本 ID | `RCV-OEM-CHERY-ARRIZO8-M1E` |
| 固件 | CHERY / Tiggo，`sourceVersion 320.17.7`，1920×720@30 |
| 候选 | `0a88efaa`，standard `0.1.8-debug (1080000)`，APK SHA-256 `41e70247adc43ecf6973ce53aec719dbab4442c540d869dc6f8337b4ac4d172d` |
| 手机与源 | Xiaomi 17 Pro Max / HyperOS；CarWith `4.0.23-20261016`；Xiaomi CarLife `8.8.5` |
| 场景 | G2-L3 7 场景：冷启动带音频、回原车再重进、断开立即重连、Wi-Fi 入网取消、同 SSID/热点重连、配对断蓝牙/晚到端点、宽屏/HID |
| 结果 | 画面/声音/触控/重连通过；场景⑤改 Wi-Fi 密码首次重试后成功；场景⑦ ViewArea 未暴露，宽屏/触控/HID 正常 |
| 层级 | L3 实车（①/②/③/⑤/⑦）+ L2 台架/回放（④/⑥：WinPlay 6/6 L2_PASS、App JVM 74/74） |
| 状态 | 回归通过（人工 L3，2026-12-10） |
| 来源 | `docs/CARWITH-ENTRY-FINDINGS.md` 2026-12-10；脱敏 support report 20:19 / 20:26；WinPlay `201-r4b-03/05/06/07`、`203`、`204` |
| 规则 | 无新增 G3 例外；WinPlay bench-only，不替代实车 |
| 有效期 | 2027-06-10；候选 SHA、固件或场景变化即重评 |

本节是 #208 / TI-9 的可追溯索引。它沿用 [Issue #164](https://github.com/wangxso/mcarplay/issues/164)
§10.2 的字段建议、§12 的评审边界和 §14 的 L0–L4 验证层级，不新增设备结论。当前索引快照为
`KB-2026-12-17`，代码基线是 `origin/dev @ 4c40e1f6dcad42dcae212f2f26eb66be2b566141`
（`v0.1.9-test.5`，2026-12-17 核对）；上一轮 2026-12-07 快照的基线
`dev @ 08d3d44d2973449bb5bcac6267f25bd9d30351ad`（2026-12-06）及历史条目保留在表中；
#208 拆分基线 `dev @ f956ee6` 更早，不能代替实施时的精确基线。
直接前置 #200 C3-G 由 #221 / `a3ac726f` 合入，#206 TI-8 由 #220 / `472843a3` 合入。
本索引的 `receiver_evidence_index` 结构化键以 `RCV-*`、`EV-*`、`C3G-*`、`C4-*`、`NEG-*`、`EXP-*`、
`MISS-*` 和 `C3G-GAP-*` 表示；同一键在同一张表内唯一，修订时保留旧键并把状态改为「过期」。

### 索引契约与状态

每个接收端先分配一个样本 ID，每个构建/场景组合再分配一个证据 ID。ID 在修订时保持不变，
撤回时标记「过期」而不是复用或删除。字段含义固定如下：

| 字段 | 必填内容 |
| --- | --- |
| `样本 ID` | `RCV-*`；区分原厂（`OEM`）、后装（`AM`）和软件接收端（`SW`） |
| `实例` | 脱敏的实例键或 `报告级`；不保存 MAC、序列号、端点公钥或原始接收端名称 |
| `固件` | 接收端固件、`sourceVersion`/`srcvers`、EA/型号/厂商；未知写「未记录」 |
| `候选` | mcarplay tag/commit、flavor、versionCode、APK SHA-256；未知写「未记录」 |
| `手机与源` | 手机型号、Android/HyperOS、CarWith、小米 CarLife |
| `场景` | 冷启动、断链、立即重连、回主屏、取消、音频加入等可复现操作 |
| `结果` | 画面/声音/触控/重连逐项填写；`—` 为未测或没有证据，不能用发送计数代替 |
| `层级` | `L1` 协议回放、`L2` 虚拟接收端/自动化、`L3` 本地台架或本地实车、`L4` 社区实车；记录未区分本地/社区时写 `L3/L4` |
| `状态` | `回归通过`、`历史通过`、`待验`、`实验`、`失败`、`缺项`、`过期` |
| `来源` | 仓库内日期条目、公开 Issue/PR 或当时保留在仓库外的脱敏报告编号 |
| `规则` | C3-G A/M/P 规则、策略矩阵行或明确标记的「规则缺口」；按样本/证据在规则表关联 |
| `有效期` | 只对候选 SHA + 固件 + 场景成立；2027-06-07 前复核，任一字段变化即重评；全库统一复核 |

状态含义：

- **回归通过**：同一候选提交在 L3 或 L4 上确认了本行列出的必要场景；仍不是车型、品牌或固件全系支持声明。
- **历史通过**：只对已归档的精确旧候选成立，代表当时观察到的场景；不能作为当前 `dev` 或后续固件的通过声明。
- **待验**：已有真实设备或台架观察，但候选、重复次数、重连或逐项确认不完整。
- **实验**：只有 L1/L2、组合实验、未核验开关或候选构建缺失；不得当成设备通过。
- **失败**：有明确反例或负向结果，保留原始证据与失败阶段。
- **缺项**：缺少接收端身份、固件、构建、逐项结果或可追溯链接。
- **过期**：新固件、新候选或策略变更使原结论不再适用；原始记录和链接仍保留。

符号：`✓` 为观察者确认，`△` 为仅链路/发送/单轮观察，`✗` 为明确失败，`—` 为未测或未记录。
L1/L2 永远不是设备通过；软件接收端台架记为 L3，不等于车辆通过。

为控制表格宽度，字段按三张表规范化：样本身份在「已知样本」，逐场景的构建/结果在「场景证据」，
规则和 L1/L2 证据在「规则命中与 L1/L2 覆盖」按样本关联；有效期由全库 `2027-06-07` 复核规则统一约束。
任何 `EV-*` 行都必须能通过样本 ID 追到规则行；新增规则或改变候选时必须同步更新对应样本链接。

### 已知样本

| 样本 ID | 类别 | 接收端实例/画像 | 固件与协议 | 实例可追溯性 | 主要记录 |
| --- | --- | --- | --- | --- | --- |
| `RCV-SW-WINPLAY-125` | 软件 | WinPlay / Roylyl / Windows | wire `1.2.5`；EA `io.github.roylyl.winplay` | 报告级；未保留端点稳定键 | [例外证据与版本边界](RECEIVER-COMPATIBILITY.md)、[2026-10-27](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-SW-WINPLAY-124` | 软件 | WinPlay / Roylyl / Windows | wire `1.2.4`；`V1.2.5` 标签的提交仍自报 `1.2.4` | 报告级 | [例外证据与版本边界](RECEIVER-COMPATIBILITY.md)、[2026-10-27](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-SW-DIPLAY-010` | 软件 | DiPlay / Android 或 macOS 主机 | wire `0.1.0`；应用 `0.2.21/0.2.22`；EA `com.shilapi.xcertplay` | 画像级，跨主机实例不合并 | [2026-10-25/27](CARWITH-ENTRY-FINDINGS.md)、[2026-11-26](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-SW-MACPLAY-124` | 软件 | MacPlay / macOS | `1.2.4` / macOS `26.6.2` | 报告级 | [2026-11-26–27](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-CHERY-ARRIZO8-M1E` | 原厂 | 2022 款奇瑞艾瑞泽 8；`CHERY / Tiggo / HWS002` | 车机固件 `M1E_IC2172/82_03_21.387_250619_R`；`srcvers=320.17.7` | 单车报告级；有固件与硬件画像 | [2026-10-31](CARWITH-ENTRY-FINDINGS.md)、[2026-11-02](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-CHERY-ARRIZO8-YA` | 原厂 | 2022 款奇瑞艾瑞泽 8 雅 | 用户报车机版本 `2.0.4`；完整协议指纹未取得 | 缺项 | [2026-11-02](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-CHERY-TIGGO-320177` | 原厂 | 奇瑞瑞虎；`CHERY / Tiggo` | `320.17.7`；车机固件、年款未记录 | 报告级，不能与上面的 M1E 实例合并 | [2026-11-28](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-SAIC-ROEWE-4900` | 原厂 | 上汽荣威；`SAIC / ROEWE` | `srcvers=490.0`；车机固件未记录 | 单车报告级 | [2026-11-28](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-SAIC-AH4EM` | 原厂 | 上汽海外 `AH4EM` / `AH4EM-ZXD END 01` | 固件、车型、年款未记录；稀疏 0x430x 清单 | 报告级 | [2026-11-15](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-VW-PASSAT-VW4211` | 原厂 | 大众帕萨特 2025；`VW4211` | `fv=5739`、`srcvers=320.17.3`；厂商字段 Toppower | 报告级 | [2026-10-31–11-01](CARWITH-ENTRY-FINDINGS.md)、[2026-11-03](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-VW-ID7-VW4131` | 原厂 | 大众 ID7；`Volkswagen / VW4131` | `srcvers=320.17.7`；固件未记录 | 二手报告，原始诊断未入库 | [2026-11-04](CARWITH-ENTRY-FINDINGS.md)、[2026-11-06](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-GWM-ORA03` | 原厂 | 欧拉 03；`GWM / ORA ES11` | `fv=N220346.2`、`srcvers=365.10.2`；固件字段未单独记录 | 报告级；多次报告保持同一画像 | [2026-11-17](CARWITH-ENTRY-FINDINGS.md)、[2026-12-15](CARWITH-ENTRY-FINDINGS.md)、#299/#300 |
| `RCV-OEM-GAC-GS3` | 原厂 | 2023 款广汽传祺 GS3 影速劲享版 | 车机固件未记录；使用手动 GS3 预设 | 报告级 | [2026-11-23–26](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-BICV-EV3-MICA3A01` | 原厂 | 2026 款江铃易至 EV3；`Bicv / GSE,EV3,SUV` | `firmwareRevision=MICA3A01`、`srcvers=475.8.3`、Android 13 | 报告级 | [2026-11-24](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-MERCEDES-MBE-P4` | 原厂 | 奔驰 GLC（MBUX）`Mercedes-Benz / MB_E-P-4` | `firmwareRevision=E354.2_4221`、`srcvers=480.7.4` | 单车报告级；多次报告同一画像 | [issue #62](https://github.com/wangxso/mcarplay/issues/62)、[2026-11-14–28](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-AUDI-3810` | 原厂 | 奥迪 3810；`AUDI / DELPHI` | 车机固件、HyperOS 未记录 | 报告级 | [2026-12-03](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-AM-CARLETTER-47582` | 后装 | MRKOO 无线 CarPlay；`CarLetter / CarPlay` | `mrkoo_v1.0.0.0518`、`sourceVersion=475.8.2`；竖屏 `1200×1672` | Tesla Model X（issue #223）脱敏报告级 | [issue #223](https://github.com/wangxso/mcarplay/issues/223)、[2026-12-05](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-UNKNOWN-HEADUNIT1` | 待定 | `HeadUnit-1`；具体 OEM/后装归属未记录 | `1.0.0`、AirPlay `450.14.1`、`800×480` | 报告级 | [2026-11-21–26](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-UNKNOWN-SIGNED37` | 缺项 | 未记录 | 未记录 | 缺项；所有者仅确认总体实车通过 | [2026-12-05](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-OEM-XIAOMI-SU7` | 原厂 | 小米 SU7 Max | 未取得 iAP2 协议指纹 | 缺项；不能判定无线 CarPlay 支持 | [2026-10-28](CARWITH-ENTRY-FINDINGS.md) |
| `RCV-SW-WINPLAY-130` | 软件 | WinPlay / Roylyl / Windows（1.3.0；AirPlay 版本未记录） | 应用 `1.3.0`；wire 固件字段未独立记录 | 报告级；Windows 台架 | [2026-12-15](CARWITH-ENTRY-FINDINGS.md)、[issue #298](https://github.com/wangxso/mcarplay/issues/298) |
| `RCV-OEM-VW-IDMEB-VW3161` | 原厂 | 大众 ID MEB；`Volkswagen / VW3161` | 固件字段未记录；AirPlay 主屏 `1354×666`；HID `0..1354×0..666` | 报告级；报告 `07a60595-…` | [2026-12-05](CARWITH-ENTRY-FINDINGS.md)、[issue #230](https://github.com/wangxso/mcarplay/issues/230) |
| `RCV-OEM-VW-LAVIDA-OLD` | 待定 | 用户自报大众朗逸 Linux 车机；型号/固件未线上核验 | `0.1.9` 报告；收发清单与 `VW_PASSAT` 不同形 | 报告级；报告 `4f93d50b-…` | [2026-12-14](CARWITH-ENTRY-FINDINGS.md)、[issue #281](https://github.com/wangxso/mcarplay/issues/281) |
| `RCV-OEM-VW-VW3106` | 原厂 | 大众 `Volkswagen / VW3106` | `srcvers=320.17.7`；`/info` 主屏 `1920×840@60` | 报告级；issue #55 评论中的脱敏报告 | [issue #55](https://github.com/wangxso/mcarplay/issues/55)、[issue #127](https://github.com/wangxso/mcarplay/issues/127) |
| `RCV-OEM-BMW-IDRIVE8-MGU44` | 原厂 | 2023 款宝马 4 系 iDrive 8.0；`BMW Group / MGU-44` | 上报型号 `MGU-44`；固件/源版本未记录 | 报告级；实车观察来自 PR #241 | [2026-12-08](CARWITH-ENTRY-FINDINGS.md)、[PR #241](https://github.com/wangxso/mcarplay/pull/241) |
| `RCV-OEM-BMW-F34-NBTEVO` | 原厂 | BMW F34 NBT Evo（3 系 GT）；`F34-NBTEvo-0716` | `fv=NBTevo_X20511I`、AirPlay `srcvers=280.33.8`、`features=0x44540380,0x61` | 报告级；报告 `08ba3866-…` | [issue #79](https://github.com/wangxso/mcarplay/issues/79) |
| `RCV-OEM-HONDA-HFT-ALPINE` | 原厂 | Honda HFT / Alpine `8A250-30A`；Telechips tcc805x Android 10 | 固件未记录；`type=102` AAC-LC 44.1k 为实测媒体通路 | 历史代码注释与文档记录，未入日期条目 | [AUDIO-DUCKING](AUDIO-DUCKING.md)、`AudioProfile.kt`/`ConsumerKeys.kt` 注释（2026-10-19/20） |
| `RCV-OEM-CADILLAC-CT5` | 原厂 | 凯迪拉克 CT5（myCadillac / GM Cinemo 新协议同族） | 固件未记录；无 0x5703、仅 0x4301 路径 | 历史代码注释记录（2026-10-21 日志），缺完整报告 | `Iap2SenderSession.kt`/`SessionController.kt` 注释（历史观察，缺完整报告） |
| `RCV-OEM-PORSCHE-MIB2P-ALPINE` | 原厂 | 保时捷 MIB2+；CarPlay 中间件指纹 ALPINE | 固件未记录；报告 `e8d08d37` | 报告级 | [issue #66](https://github.com/wangxso/mcarplay/issues/66) |
| `RCV-OEM-MERCEDES-MBD-PP4` | 原厂 | 奔驰 S 级（用户描述 2023 年）；`Mercedes-Benz / MB_D-PP-4`（iAP2 model `MB_D-PP-3`） | `firmwareRevision=4.0.0`、`srcvers=320.17.7`、display `2570×1080@60` | 报告级；报告 `67c2d640-…` | [issue #55](https://github.com/wangxso/mcarplay/issues/55)、[2026-11-13](CARWITH-ENTRY-FINDINGS.md) |

### 场景证据

下表每行只代表该候选、固件、手机和环境组合。`APP` 列的标签/APK 前缀来自原始记录；`未记录`
不能由相邻版本、相邻设备或同品牌推断。来源列只指向仓库内有日期的小节，报告附件本身仍不入库。
一个 `EV-*` 行只有在同一场景、同一结果下才可并列两个候选做 A/B；两个候选的实际结果不同时必须拆行。

| 证据 ID | 样本 / 固件 | 候选 APP（SHA/tag/flavor） | 手机 / 系统 / 源 | 场景 | 画 | 声 | 触 | 重连 | 层级 / 状态 | 来源 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `EV-WINPLAY125-20261126` | `RCV-SW-WINPLAY-125` / `1.2.5` | `dev @ 9ac1b4c`；`main @ df4c81d`；APK SHA 见来源 | Xiaomi（型号脱敏）/ Android 17 / HyperOS `V816` / CarWith `4.0.23-20261016` / CarLife `8.8.5` | Windows 台架 A/B：冷启动、动态音频、断蓝牙、立即重连 | ✓ | ✓ | ✓ | ✓ | L3 台架 / 回归通过（仅该画像） | [2026-11-26](CARWITH-ENTRY-FINDINGS.md) |
| `EV-WINPLAY124-20261118` | `RCV-SW-WINPLAY-124` / `1.2.4` | `v0.1.7-test.3 @ 331b92e`；APK SHA 与资产一致，具体值未记录 | 手机 / CarWith / CarLife / HyperOS 均未记录 | Windows 台架：车机尺寸协商 A/B；14.3 s 后 `USER_STOP` | ✓ | ✓ | ✓ | — | L3 台架 / 待验（14.3 s） | [2026-11-18](CARWITH-ENTRY-FINDINGS.md) |
| `EV-DIPLAY-20261126` | `RCV-SW-DIPLAY-010` / wire `0.1.0` | `main @ df4c81d` / `dev @ 9ac1b4c`；APK `b3479555…` / `2b57844b…` | Xiaomi（型号脱敏）/ Android 17 / HyperOS `V816` / CarWith `4.0.23-20261016` / CarLife `8.8.5`；DiPlay 主机版本未记录 | Android 平板台架 S1–S5：冷启动、动态音频、断蓝牙 | ✓ | ✓ | ✓ | — | L3 台架 / 待验 | [2026-11-26](CARWITH-ENTRY-FINDINGS.md) |
| `EV-MACPLAY-20261126` | `RCV-SW-MACPLAY-124` / `1.2.4` | `main @ df4c81d`；APK `b3479555…` | Xiaomi（型号脱敏）/ Android 17 / HyperOS `V816` / CarWith `4.0.23-20261016` / CarLife `8.8.5`；macOS `26.6.2` | macOS 台架：冷启动后断开立即重连 | ✓ | ✓ | — | ✗ | L3 台架 / 失败（重连） | [2026-11-26–27](CARWITH-ENTRY-FINDINGS.md) |
| `EV-CHERY-M1E-20261031` | `RCV-OEM-CHERY-ARRIZO8-M1E` / `M1E_IC2172/82_03_21.387_250619_R` | `v0.1.3-test.4 @ 783fd63`；APK `689daa78…` | Xiaomi 17 Pro Max / Android 17 / HyperOS `OS4.0.4.0.XPBCNXM` / CarWith `4.0.20-20260923` / CarLife `8.8.5` | 实车一次冷启动：出画、声音、触控；断链后车机原厂崩溃另记 | ✓ | ✓ | ✓ | — | L3/L4 实车 / 历史通过（单次） | [2026-10-31](CARWITH-ENTRY-FINDINGS.md) |
| `EV-CHERY-M1E-20261031-LONG` | 同上 | `0.1.3-rd-debug` / `6417263`；APK `d4772ea9…` | 同上 | 实车约 107 分钟、锁屏后直接重连；触控仅首轮有事件 | ✓ | ✓ | △ | ✓ | L3/L4 实车 / 历史通过（已知车机崩溃） | [2026-10-31](CARWITH-ENTRY-FINDINGS.md) |
| `EV-CHERY-TIGGO-20261128` | `RCV-OEM-CHERY-TIGGO-320177` / `320.17.7` | `0.1.7-debug`；APK `2b57844b…` | Xiaomi 2210132C / Android 16 / HyperOS 未记录 / CarWith `4.0.21-20260929` / CarLife `8.8.5` | 实车：默认 1280×720 与请求 1920×720 两轮 | △ | — | ✗ | — | L4 实车 / 待验（反例） | [2026-11-28](CARWITH-ENTRY-FINDINGS.md) |
| `EV-CHERY-ARRIZO8-YA-20261102` | `RCV-OEM-CHERY-ARRIZO8-YA` / `2.0.4` | `0.1.3-rd-diag3-debug`；APK 未记录 | Xiaomi M2102J2SC / Android 13 / HyperOS `OS1.0` / CarWith `4.0.4-20260522` / CarLife `8.6.8` | 实车：手机主动连入 34 次均在 43–127 ms 失败，车机未回连 | — | — | — | — | L4 实车 / 缺项 | [2026-11-02 艾瑞泽 8 雅](CARWITH-ENTRY-FINDINGS.md) |
| `EV-ROEWE-20261128` | `RCV-OEM-SAIC-ROEWE-4900` / `490.0` | `0.1.7-debug`；APK `d5015bb4…` | Xiaomi 2602BRT18C / Android 17 / HyperOS 未记录 / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车两轮：开局 Baseline 转码；回主屏后重建循环另记 | ✓ | ✓ | ✓ | ✗（回屏重建） | L4 实车 / 待验 | [2026-11-28](CARWITH-ENTRY-FINDINGS.md) |
| `EV-AH4EM-20261115` | `RCV-OEM-SAIC-AH4EM` / 未记录 | `0.1.7` standard/release；签名摘要 `ea628c8b`，commit/APK SHA 未记录 | M098FE / Android 17 / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：0x4300 未发出、23 轮在 55–61 s 被拆链 | — | — | — | — | L4 实车 / 待验（链路失败） | [2026-11-15](CARWITH-ENTRY-FINDINGS.md) |
| `EV-VW4211-20261101` | `RCV-OEM-VW-PASSAT-VW4211` / `fv=5739`、`320.17.3` | `0.1.3-rd-diag3-debug`；APK `2922543a…` | M098FE / Android 17 / HyperOS 未记录 / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：22:46 出画与触控；23:02 开启声音后拆链；回主界面再进失败 | ✓ | ✗ | ✓ | ✗ | L4 实车 / 待验（反例） | [2026-10-31–11-01](CARWITH-ENTRY-FINDINGS.md) |
| `EV-VW4131-20261106` | `RCV-OEM-VW-ID7-VW4131` / `320.17.7` | `0.1.5` standard/release；APK/commit 未记录 | Xiaomi（型号脱敏）/ Android 17 / HyperOS 未记录 / CarWith `4.0.23-20261016` / CarLife `8.6.6` | 实车：画面持续、主音频归车机时三档音频 SETUP 全部 400 | ✓ | ✗ | ✓ | — | L4 实车 / 待验（音频反例） | [2026-11-06](CARWITH-ENTRY-FINDINGS.md) |
| `EV-ORA03-20261215` | `RCV-OEM-GWM-ORA03` / `N220346.2`、`365.10.2` | 本地 standard/release `0.1.9.76`（`28bdaf5`，关闭提前直连） | Xiaomi 15 / Android 17 / HyperOS 4 / CarWith `4.0.25` / CarLife `8.8.5` | 实车连接、正常断开后重连；通用邀请流程 | △ | — | — | ✓ | L4 实车 / 待验（仅连接与重连；声触未验） | [2026-12-15](CARWITH-ENTRY-FINDINGS.md)、[issue #300](https://github.com/wangxso/mcarplay/issues/300) |
| `EV-ORA03-20261117` | `RCV-OEM-GWM-ORA03` / `N220346.2`、`365.10.2` | `0.1.7-rd`；commit/APK 未记录 | Xiaomi 15 / Android 17 / HyperOS `OS4.0.4.0.XOCCNXM` / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车多轮：首次连接、回主屏、断链后重连、音频加入 | ✓ | ✓ | — | ✓ | L4 实车 / 过期（历史记录；A28/A29 已由 #300 移除） | [2026-11-17](CARWITH-ENTRY-FINDINGS.md) |
| `EV-GS3-20261126` | `RCV-OEM-GAC-GS3` / 未记录 | `0.1.7-debug`；APK `3760c283…` | 小米（型号未记录）/ Android 17 / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：正常轮与偶发 0 帧白屏轮；声音仍在 | △ | ✓ | △ | — | L4 实车 / 待验（实验） | [2026-11-26](CARWITH-ENTRY-FINDINGS.md) |
| `EV-BICV-20261124` | `RCV-OEM-BICV-EV3-MICA3A01` / `MICA3A01`、`475.8.3` | `0.1.7 (1070000)`；commit/APK 未记录 | Xiaomi 25113PN0EC / Android 17 / HyperOS 未记录 / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：链路全通但主屏归车机、`videoFramesSent=0` | ✗ | — | — | — | L4 实车 / 待验（反例） | [2026-11-24](CARWITH-ENTRY-FINDINGS.md) |
| `EV-MBEP4-20261121` | `RCV-OEM-MERCEDES-MBE-P4` / `E354.2_4221`、`480.7.4` | `v0.1.7-test.7 @ 0168e99`；APK SHA 未记录 | Xiaomi 24031PN0DC / Android、HyperOS、CarWith、CarLife 均未记录 | 实车两轮仅视频：一轮无画面，一轮画面与触控正常 | △ | — | ✓ | — | L4 实车 / 待验（单轮） | [2026-11-21](CARWITH-ENTRY-FINDINGS.md) |
| `EV-MBEP4-20261128` | 同上 | `v0.1.7-test.8 @ 2ce09bb`；官方签名资产 | Xiaomi 24031PN0DC / Android、HyperOS 未记录 / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：SPS 1728×1920 与 CarWith 1624×1278 偏离；始终黑屏 | ✗ | — | ✗ | — | L4 实车 / 失败 | [2026-11-28](CARWITH-ENTRY-FINDINGS.md) |
| `EV-MBEP4-20261201` | 同上 | `0.1.7 (1070000)` standard/release；APK `b0dd9005…`、commit 未记录 | Xiaomi 24031PN0DC / Android 17 / HyperOS 未记录 / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：视频稳定、开声后 CarWith 0 PCM、回主屏无 requestUI | ✓ | ✗ | — | ✗ | L4 实车 / 待验（声音/回屏反例） | [2026-12-01](CARWITH-ENTRY-FINDINGS.md) |
| `EV-AUDI3810-20261203` | `RCV-OEM-AUDI-3810` / 未记录 | `0.1.7`；commit/APK 未记录 | Xiaomi（型号脱敏）/ Android 17 / HyperOS 未记录 / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：初始 modes 与 500 约束导致黑屏；requestUI 只恢复发送 | ✗ | — | — | — | L4 实车 / 待验（反例） | [2026-12-03](CARWITH-ENTRY-FINDINGS.md) |
| `EV-CARLETTER-20261204` | `RCV-AM-CARLETTER-47582` / `475.8.2`、`mrkoo_v1.0.0.0518` | `0.1.7 (1070000)` standard/release；commit/APK 未记录 | Xiaomi 18 Pro Max / Android 17 / HyperOS `4.0.31.0` / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：RECORD 后 detect/type-130 轮次内接收端复位，0 帧 | ✗ | ✗ | ✗ | — | L4 实车 / 失败 | [issue #223](https://github.com/wangxso/mcarplay/issues/223)、[2026-12-05](CARWITH-ENTRY-FINDINGS.md) |
| `EV-CARLETTER-20261205` | 同上 | `1543164` standard/debug；APK `8626e2a2…57705` | 同上 | 实车两轮：G0 被动等待 marker + G3 跳过 type-130；734 s/10,405 帧与 105 s/1,262 帧 | ✓ | ✗ | ✓ | — | L4 实车 / 待验（仅该画像） | [issue #223](https://github.com/wangxso/mcarplay/issues/223)、[2026-12-05](CARWITH-ENTRY-FINDINGS.md) |
| `EV-HEADUNIT1-20261122` | `RCV-UNKNOWN-HEADUNIT1` / `1.0.0`、`450.14.1` | `0.1.7-rd-debug`；commit/APK 未记录 | Xiaomi 15 / Android 17 / HyperOS `OS4.0.4.0.XOCCNXM` / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：首连握手/清配对恢复、首帧发送；音频触控未确认 | △ | — | — | △ | L4 实车 / 待验 | [2026-11-21–26](CARWITH-ENTRY-FINDINGS.md) |
| `EV-SIGNED37-20261205` | `RCV-UNKNOWN-SIGNED37` / 未记录 | `8ba9931`；APK `8f1a575c…`、versionCode `1080000` | 所有者手机/系统/CarWith/CarLife/接收端均未记录 | 总体实车验收确认；无逐项手机、接收端和场景矩阵 | △ | △ | △ | △ | L3/L4 实车 / 缺项 | [2026-12-05](CARWITH-ENTRY-FINDINGS.md) |
| `EV-XIAOMI-SU7-20261028` | `RCV-OEM-XIAOMI-SU7` / 未取得 | `v0.1.3-test.2` 同代码 remote 构建；APK `5fe698e8…` | Xiaomi 23127PN0CC / Android 16 / HyperOS `OS3.0` / CarWith `4.0.4-20260522` / CarLife `8.8.5` | 实车首次尝试：iAP2 RFCOMM 未被接受，车机未回连 | — | — | — | — | L4 实车 / 缺项 | [2026-10-28](CARWITH-ENTRY-FINDINGS.md) |
| `EV-WINPLAY130-20261215` | `RCV-SW-WINPLAY-130` / `1.3.0` | `0.1.9-rd-debug`：`b96e03c4`（APK `ec4e40f5…`）、`a93c6a16`（APK `f96c5584…`） | Xiaomi 17 Pro Max / Android 17 / HyperOS `OS4.0.8.0.XPBCNXM`；CarWith/CarLife 未记录；Windows 移动热点 | WinPlay 台架：Shizuku 临时静默 Wi-Fi 与三态 `AUTO`/`PHONE`，含断外网模拟 | △ | — | — | — | L3 台架 / 实验（仅软件接收端，不代表实车） | [2026-12-15](CARWITH-ENTRY-FINDINGS.md)、[issue #298](https://github.com/wangxso/mcarplay/issues/298) |
| `EV-VW3161-20261205` | `RCV-OEM-VW-IDMEB-VW3161` / 固件未记录 | `0.1.8-ID_MEB-ux-debug`（本地构建，commit 未记录） | Xiaomi 22021211RC / Android 14 / SDK 34 / CarWith `3.6.0-20250612` / CarLife `8.5.4` | 实车连续两轮：20B 首试取得 `0x5703`，入网、首帧、音频、触控；第 2 轮 119s 内 3 次主屏流重建恢复 | ✓ | ✓ | ✓ | △ | L4 实车 / 待验（修复后完整报告未附；仅该身份与构建） | [2026-12-05](CARWITH-ENTRY-FINDINGS.md)、[issue #230](https://github.com/wangxso/mcarplay/issues/230) |
| `EV-BMW-MGU44-20261208` | `RCV-OEM-BMW-IDRIVE8-MGU44` / `MGU-44` | PR #241 分支；拆分后的手动预设/单次确认流程未在实车复测 | 未记录 | 实车：首次连接、车机重启后 SDP 20 槽位调整恢复回连；当前通用/预设接线待复测 | — | — | — | △ | L4 实车 / 待验（拆分后待复测；不构成当前构建通过） | [2026-12-08](CARWITH-ENTRY-FINDINGS.md)、[PR #241](https://github.com/wangxso/mcarplay/pull/241) |
| `EV-BMW-F34-20261116` | `RCV-OEM-BMW-F34-NBTEVO` / `NBTevo_X20511I`、`280.33.8` | `0.1.7 (1070000)` standard/release；APK `44e5b193…` | Xiaomi 23127PN0CC / Android 16 / SDK 36 / HyperOS；CarWith `4.0.21-20261016` / CarLife `8.8.4` | 实车：8 次到达 PAIRING，229 次 pair-verify 身份不符，`BLOCKED_AT PAIRING:HOMEKIT_PAIRING` | — | — | — | — | L4 实车 / 失败（反例；随后 iAP2 被车机 37–48s 拆链） | [issue #79](https://github.com/wangxso/mcarplay/issues/79) |
| `EV-HONDA-HFT-20261020` | `RCV-OEM-HONDA-HFT-ALPINE` / 固件未记录 | 未记录 | 未记录 | 实车历史观察：默认 `type=100` 44.1k 音频通路数秒后拆整链；`type=102` AAC-LC 44.1k 真车出声；HID 位图媒体键 | — | △ | — | — | L3/L4 实车（历史观察）/ 待验（缺候选与完整报告） | [AUDIO-DUCKING](AUDIO-DUCKING.md)、`AudioProfile.kt`/`ConsumerKeys.kt` 注释（2026-10-19/20） |
| `EV-CADILLAC-CT5-20261021` | `RCV-OEM-CADILLAC-CT5` / 固件未记录 | 未记录 | 未记录 | 实车历史观察：8s 端点窗口全空，拆链后 6 轮静默；手动连车机热点后确认路径 | — | — | — | — | L3/L4 实车（历史观察）/ 缺项（无完整报告/候选） | `Iap2SenderSession.kt`/`SessionController.kt` 注释（2026-10-21） |
| `EV-PORSCHE-MIB2P-20261114` | `RCV-OEM-PORSCHE-MIB2P-ALPINE` / 固件未记录 | `0.1.7-test.1`；报告 `e8d08d37` | Xiaomi 25113PN0EC（Android/HyperOS 同 #64）；CarWith/CarLife 同 #64 | 实车重连：退化 `0x1d01` 触发 iAP2 协商重启死循环，`BLOCKED_AT BLUETOOTH:WIFI_INFO` 224s+；画面/声音未到达 | — | — | — | ✗ | L4 实车 / 失败（重连反例） | [issue #66](https://github.com/wangxso/mcarplay/issues/66) |
| `EV-MBD-PP4-20261113` | `RCV-OEM-MERCEDES-MBD-PP4` / `4.0.0`、`320.17.7` | `0.1.6 (1060000)` standard/release；APK `908ebf04…b8a89` | Xiaomi 25102RKBEC / Android 17 / SDK 37 / HyperOS；CarWith `4.0.20-20260923` / CarLife `8.6.6` | 实车：不开声音视频 900 帧/45s；开声音后第二次 RECORD 16–559 ms 内车机拆链，音频 0 包 | ✗ | ✗ | — | — | L4 实车 / 失败（音频反例） | [issue #55](https://github.com/wangxso/mcarplay/issues/55)、[2026-11-13](CARWITH-ENTRY-FINDINGS.md) |
| `EV-VW3106-20261125` | `RCV-OEM-VW-VW3106` / `320.17.7` | `0.1.7 (1070000)`（`v0.1.7-test.7`）；报告 `f599a0d2…` | 小米 15 Ultra / CarWith `4.0.20-20260923` | 实车：音频加入后第二次 RECORD 54 ms 拆链，视频 0 帧、音频 0 包，随后 6s 蓝牙断链 | ✗ | ✗ | — | — | L4 实车 / 失败（音频反例） | [issue #55 评论](https://github.com/wangxso/mcarplay/issues/55) |
| `EV-VW-LAVIDA-20261214` | `RCV-OEM-VW-LAVIDA-OLD` / 固件未记录 | `0.1.9 (1090000)` standard/release；APK `297df819…` | Xiaomi 23049RAD8C / Android 13 / SDK 33；CarWith `4.0.4-20260522` / CarLife `8.6.6` | 实车 4 轮：0x5702 后、0x5703 前拆链；活链无 0x4300/0x4301/视频 | — | — | — | — | L4 实车 / 失败（反例；G0 #283 未实车复测） | [2026-12-14](CARWITH-ENTRY-FINDINGS.md)、[issue #281](https://github.com/wangxso/mcarplay/issues/281) |
| `EV-ORA03-20261215-RECOVERY` | `RCV-OEM-GWM-ORA03` / `N220346.2`、`365.10.2` | 本地 standard/release `0.1.9.77`（`28bdaf5`） | Xiaomi 15 / Android 17 / HyperOS 4 / CarWith `4.0.25` / CarLife `8.8.5` | 实车：强停后关 Wi-Fi、重开应用再恢复 Wi-Fi；延迟 TEARDOWN 57 ms，发起至首帧 9.973 s，导出 196 帧 | △ | — | — | ✓ | L4 实车 / 待验（仅清理恢复与首帧；声触未验） | [2026-12-15](CARWITH-ENTRY-FINDINGS.md)、[issue #299](https://github.com/wangxso/mcarplay/issues/299) |
| `EV-CHERY-M1E-20261204` | `RCV-OEM-CHERY-ARRIZO8-M1E` / `M1E_IC2172/82_03_21.387_250619_R` | `0.1.8-rd-debug (1080000)` | Xiaomi 17 Pro Max / Android 17 / HyperOS `OS4.0.4.0.XPBCNXM` / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：删除并恢复配对后连接成功，首帧 33.6s、首音频 34.8s | △ | △ | — | — | L4 实车 / 待验（未独立确认车机显示/可听/触控） | [2026-12-04](CARWITH-ENTRY-FINDINGS.md) |
| `EV-CHERY-M1E-20261210` | `RCV-OEM-CHERY-ARRIZO8-M1E` / `320.17.7`、`1920×720@30` | `0a88efaa`；`0.1.8-debug (1080000)`，APK SHA `41e70247…` | Xiaomi 17 Pro Max / HyperOS；CarWith `4.0.23-20261016` / CarLife `8.8.5` | G2-L3 7 场景：①带音频冷启动、②回原车再进、③断开立即重连、④入网取消、⑤同 SSID 重连、⑥配对断蓝牙/晚到端点、⑦宽屏/HID | ✓ | ✓ | ✓ | ✓ | L3 实车（①/②/③/⑤/⑦）+ L2 台架/回放（④/⑥）/ 回归通过（人工） | [2026-12-10](CARWITH-ENTRY-FINDINGS.md) |
| `EV-CHERY-M1E-20261211` | 同上 | `77742aa9`；standard `0.1.9-debug (1090000)`，APK SHA `78f386c0…` | Xiaomi 17 Pro Max / HyperOS / Android 17 / CarWith `4.0.23` / CarLife `8.8.5` | W3-A #207 3 场景：带音频冷启动、断开立即重连、Wi-Fi 入网途中取消 | — | — | — | ✓ | L3 实车 / 回归通过（3/3，`SCOPE_MISMATCH=0`） | [2026-12-11](CARWITH-ENTRY-FINDINGS.md)、PR #249 |
| `EV-MBEP4-20261206` | `RCV-OEM-MERCEDES-MBE-P4` / `E354.2_4221`、`480.7.4` | `0.1.8` standard/release | Xiaomi 24031PN0DC / HyperOS / Android 17 / CarWith `4.0.23-20261016` / CarLife `8.8.5` | 实车：视频 `1624×1278@30` 与音频正常；主页键回原车桌面后无法重进 CarPlay | ✓ | ✓ | — | ✗ | L4 实车 / 待验（回屏反例；2026-12-06 修复未实车复测） | [2026-12-06](CARWITH-ENTRY-FINDINGS.md) |

### 规则命中与 L1/L2 覆盖

本表只记录代码/画像命中、离线回归和回滚入口，不能替代上方设备结果。「规则命中」表示当前
`ReceiverCompatibility.Policy` 在给定画像上会选择该分支；它不证明接收端实际显示、发声或响应触摸。
C3-G 编号是 `docs/RECEIVER-COMPATIBILITY.md` 的稳定规则索引。CarLetter 规则在 #221 之后才合入，
尚未取得 A/M/P 编号，先记为 `C3G-GAP-CARLETTER-47582`，下一次 C3-G 盘点应收编而不是另造身份条件。

| 规则/策略 | 命中画像或样本 | 规则事实与设备边界 | L1/L2 证据 | 回滚线索 |
| --- | --- | --- | --- | --- |
| `C3G-A05`–`C3G-A07` | `RCV-SW-WINPLAY-124`、`RCV-SW-WINPLAY-125`、`RCV-SW-WINPLAY-130` | WinPlay 家族、wire `1.2.4/1.2.5` 才可进入网络交接和真实 deviceID 检查；名称或 EA 缺失不命中；WinPlay 1.3.0 未在已验证固件名单，按未核验固件处理 | [ReceiverCompatibilityIntegrationTest.kt](../app/src/test/java/com/mcarplay/app/airplay/ReceiverCompatibilityIntegrationTest.kt) 的 `winPlayRejectsPlaceholderIdentityBeforeOpeningSetupResources`、`handoffNeedsRecordAndNetworkAuthenticationAndIsClearedOnClose`、`bothBluetoothClosePathsHonorConfirmedNetworkHandoff` | 关闭网络交接或真实身份要求，回到通用蓝牙保活 |
| `C3G-A08/A09/A23/A26` | `RCV-SW-DIPLAY-010` | DiPlay 名称 + EA + wire `0.1.0` 才允许危险退役重试；软件接收端不自动宽高比转码；403/普通超时不得复用明文或断蓝牙许可 | [ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `receiverMatrixKeepsRulesSeparate`、`namesAndUnverifiedVersionsCannotEnableDestructiveExceptions`、`timeoutAndResetNeverAuthorizePlaintextOrUnknownBluetoothRetirement`；[VirtualIap2ReceiverTest.kt](../app/src/test/java/com/mcarplay/app/replay/VirtualIap2ReceiverTest.kt) 的 MFi 拒绝切换 | 删除 DiPlay 退役重试/软件端转码例外，回到通用配对与几何基线 |
| `C3G-A10`–`C3G-A16` | `RCV-OEM-CHERY-ARRIZO8-M1E`、`RCV-OEM-CHERY-TIGGO-320177` | CHERY 的断蓝牙、SETUP MAC、type-130、客户端头、HKP 顺序、32B MFi 与提示是多个独立副作用；2026-11-28 报告只支持身份/触摸反例，不支持把这些扩到所有奇瑞 | [Arrizo8ProtocolRegressionTest.kt](../app/src/test/java/com/mcarplay/app/airplay/Arrizo8ProtocolRegressionTest.kt)；[TouchReportsTest.kt](../app/src/test/java/com/mcarplay/app/input/TouchReportsTest.kt) 的 `touchRangeComesFromDescriptorNotAdvertisedDisplay`；[ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `onlyCheryReleasesBluetoothAfterSetup`、`arrizo8HintMatchesTheObservedCheryIdentity` | 逐字段回到自动基线；不能用一个“CHERY 修复”开关撤回全部行为 |
| `C3G-A17` | `RCV-OEM-VW-PASSAT-VW4211`、`RCV-OEM-VW-ID7-VW4131` | 仅 `vw` + 四位数字型号在推流中收到 ctrl 邀请时重连；非 VW/未知身份只记日志；两份设备报告均未证明修复后通过 | [CtrlInviteGateTest.kt](../app/src/test/java/com/mcarplay/app/net/CtrlInviteGateTest.kt)；[StreamingInviteReconnectTest.kt](../app/src/test/java/com/mcarplay/app/net/StreamingInviteReconnectTest.kt)；[ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `onlyVolkswagenModelsReconnectOnStreamingInvites` | 关闭 `reconnectOnStreamingInvite`，恢复推流中只记录邀请 |
| `C3G-A18` | 所有样本 | 只有本轮合法 `/info displays[0]` 几何才声明 `DISABLE_RESOLUTION_OPTION=1` 并精确请求；几何缺失回到 1920 长边基线 | [CarWithVideoNegotiationTest.kt](../app/src/test/java/com/mcarplay/app/carlife/CarWithVideoNegotiationTest.kt)；[ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `vehicleResolutionIsAutomaticForEveryReceiverExceptTheGenericPreset`；[VehiclePresetTest.kt](../app/src/test/java/com/mcarplay/app/compat/VehiclePresetTest.kt) 的 `genericPresetDisablesDetectedExceptions` | 手动 Generic 或关闭 `preferVehicleResolution`，回到固定长边请求 |
| `C4-4~6`（`compat.stream-geometry`） | 所有样本；精确候选 P1/P2 | 同一份生效几何同时驱动屏幕协商与 HID 逆映射；默认关，手动 Generic 强制关；缺几何/同 UUID 面板冲突/超预算时成对回退；不按身份启用，也没有持久记忆 | [StreamGeometryReleaseRollbackMatrixTest.kt](../app/src/test/java/com/mcarplay/app/replay/StreamGeometryReleaseRollbackMatrixTest.kt)；[StreamGeometryTouchReplayTest.kt](../app/src/test/java/com/mcarplay/app/replay/StreamGeometryTouchReplayTest.kt)；[DisplayGeometryTest.kt](../app/src/test/java/com/mcarplay/app/airplay/DisplayGeometryTest.kt)；[DisplaySurfaceReportTest.kt](../app/src/test/java/com/mcarplay/app/airplay/DisplaySurfaceReportTest.kt) | 保持或写回 `compat_stream_geometry_experiment=false`，重启后视频与 HID 成对回退；不删除旧 HID/面板回退 |
| `C3G-A19` | `RCV-OEM-BICV-EV3-MICA3A01` | 仅 `Bicv/GSE,EV3,SUV + 475.8.3 + MICA3A01` 自动 requestUI；其他身份初始主屏归车机时仍等待用户 | [ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `autoRequestCarplayUiIsLimitedToObservedBicvMicaReceiver`；[ModeArbiterTest.kt](../app/src/test/java/com/mcarplay/app/airplay/ModeArbiterTest.kt) | 关闭 `autoRequestCarplayUi`，保留用户点 CarPlay 图标路径 |
| `C3G-A20/A21` | `RCV-OEM-SAIC-ROEWE-4900` | 仅 `SAIC/ROEWE/490.0` 首帧 Baseline 转码、交还主屏不重建；两轮画面/声音/触控通过，但 #150 重连反例待复测 | [TranscodePolicyTest.kt](../app/src/test/java/com/mcarplay/app/video/TranscodePolicyTest.kt)；[EncoderFormatPolicyTest.kt](../app/src/test/java/com/mcarplay/app/video/EncoderFormatPolicyTest.kt)；[ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `transcodeFromStartIsLimitedToObservedSaicRoewe490Receiver` | 关闭 `transcodeFromStart`/`NO_REBUILD`，回到透传和普通屏幕重建 |
| `C3G-A24/A25` | `RCV-OEM-GAC-GS3`；`RCV-OEM-AUDI-3810` 作为跨身份运行状态 | 用户明确启动且初始主屏不归手机时按 G2 尝试取屏；蓝牙丢失只在视频运行/已完成网络交接/GS3 SETUP 窗口内保网；GS3 证据不足 | [ExplicitStartScreenClaimTest.kt](../app/src/test/java/com/mcarplay/app/airplay/ExplicitStartScreenClaimTest.kt)；[ScreenOwnershipTest.kt](../app/src/test/java/com/mcarplay/app/airplay/ScreenOwnershipTest.kt)；[ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt)；`gs3PresetUsesMarkerFirstAndKeepsNetworkSessionDuringSetupHandoff` | 关闭 `claimScreenOnExplicitStart` 或 GS3 交接窗口，恢复手动点图标/结束会话 |
| `C3G-A28/A29`（已移除） | `RCV-OEM-GWM-ORA03` | 2026-12-15 取消提前直连与身份提示（#300），回到通用邀请流程；旧记录与 `EXP-ORA03-A28A29-20261215` 保留，不能作为当前构建命中 | [EndpointResolverTest.kt](../app/src/test/java/com/mcarplay/app/net/EndpointResolverTest.kt) 的 J-W8；[实车复测](CARWITH-ENTRY-FINDINGS.md)；[issue #300](https://github.com/wangxso/mcarplay/issues/300) | 旧逻辑见 #93、#120；回滚需重新评审，不能恢复身份例外到未知接收端 |
| `C3G-A31/A32` | 所有自动画像；手动 MB_E 覆写 | 两项线上提议均已按本端实现能力撤回：初始 SETUP 不提议 `mainBuffered`（`SENDER_IMPLEMENTS_BUFFERED_AUDIO=false`，本端仅 UDP 100/102 实时音频），也不提议 HEVC（仅 H.264 发送路径）；策略字段保留意图，不能再描述为“默认提议”。这是 G0 能力门控，不是设备通过 | [MainBufferedAudioOfferTest.kt](../app/src/test/java/com/mcarplay/app/airplay/MainBufferedAudioOfferTest.kt)、[MainBufferedAudioCapabilityReplayTest.kt](../app/src/test/java/com/mcarplay/app/replay/MainBufferedAudioCapabilityReplayTest.kt)、[VideoCapabilityFallbackReplayTest.kt](../app/src/test/java/com/mcarplay/app/replay/VideoCapabilityFallbackReplayTest.kt)、[VideoOfferWireGateTest.kt](../app/src/test/java/com/mcarplay/app/airplay/VideoOfferWireGateTest.kt)；[ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) | 仅当真正实现 type-103 或 HEVC 时才分别改发送端能力常量；保留手动 MB_E 意图与能力门控，单独回滚，不恢复未实现提议 |
| `C3G-M43`–`C3G-M45` | `RCV-OEM-GAC-GS3` | 手动 GS3:0x7F 窗口、等待 peer marker、SETUP 写出后断蓝牙保网；均为待复测实验字段 | [ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `gs3PresetUsesMarkerFirstAndKeepsNetworkSessionDuringSetupHandoff`；[Iap2BluetoothLinkPolicyTest.kt](../app/src/test/java/com/mcarplay/app/bt/Iap2BluetoothLinkPolicyTest.kt) | 清空 `iap2InitialMaxOutgoing`、`waitForIap2PeerMarker`、`keepNetworkSessionDuringSetupHandoffOnBluetoothLoss` |
| `C3G-M46`–`C3G-M56` | `RCV-OEM-MERCEDES-MBE-P4` | 手动 MB_E 的 0x7F/32B 等字段独立覆盖；32B、绝对 URI、二次 modes、跳 HID、跳 type-130 均有组合实验或无实车闭环，不能把一个字段的成功外推到整组 | [VehiclePresetTest.kt](../app/src/test/java/com/mcarplay/app/compat/VehiclePresetTest.kt)；[ScreenStreamLifecycleTest.kt](../app/src/test/java/com/mcarplay/app/airplay/ScreenStreamLifecycleTest.kt)；[Mib3SubscriptionWatchdogTest.kt](../app/src/test/java/com/mcarplay/app/airplay/Mib3SubscriptionWatchdogTest.kt) | 按 M46–M56 逐字段恢复 false/默认值，不整体删除手动预设 |
| `C3G-P01` | `RCV-OEM-SAIC-AH4EM`、`RCV-OEM-AUDI-3810` | 稀疏 0x430x 清单不能只凭形状升级为 NEW；Audi 需要 0x5703，SAIC 才在 0x5702 后提前 0x4300 | [ReceiverProfileTest.kt](../app/src/test/java/com/mcarplay/app/iap2/ReceiverProfileTest.kt) 的 `availabilityOnlySparseListsStayUnknownForBothAudiAndSaicShapes`；[Iap2SenderSessionTest.kt](../app/src/test/java/com/mcarplay/app/iap2/Iap2SenderSessionTest.kt) 的 `audiSparseEaDeclarationKeepsLegacyTimingAndUsesWifiCredentials`、`saicAvailabilityIsSentInsideTheCredentialWindowExactlyOnce` | 恢复旧 0x5702/0x5703 顺序，删除提前 0x4300 窗口 |
| `C3G-P03`–`C3G-P05` | WinPlay、DiPlay、Audi 记忆样本 | 冷启动长度、蓝牙/隧道记忆必须按接收端绑定/身份/固件/能力隔离；匿名或占位身份不得持久化 | [MfiLengthMemoryTest.kt](../app/src/test/java/com/mcarplay/app/iap2/MfiLengthMemoryTest.kt)；[ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `audioMemoryIsScopedToFirmwareStackAndCapabilities`、`policyDiagnosticsDoNotContainRawDeviceIdentity` | 不读取持久记忆，回到 20B→32B→16B 基线与每轮重试 |
| `C3G-P13`–`C3G-P17` | 奇瑞、大众、DiPlay、Audi | 只有尺寸不符 + 关键帧风暴触发转码；HID 逻辑范围优先于 `/info`；不能按车型名选择触摸布局 | [TranscodePolicyTest.kt](../app/src/test/java/com/mcarplay/app/video/TranscodePolicyTest.kt)；[TouchReportsTest.kt](../app/src/test/java/com/mcarplay/app/input/TouchReportsTest.kt)；[ConsumerKeysTest.kt](../app/src/test/java/com/mcarplay/app/input/ConsumerKeysTest.kt) | 关闭风暴转码/宽高比转码；触摸回退到 `displays[0]` 但不得覆盖有效描述符 |
| `C3G-P20`–`C3G-P23` | AH4EM、MB_E-P-4、VW、ORA、CarLetter | HID 声明、早到 0x4301、邀请阈值和 MIB3 布防只是协议/运行时事实；不能把发送成功或订阅缺失写成画面/声音结论 | [StartHidDeclarationTest.kt](../app/src/test/java/com/mcarplay/app/iap2/StartHidDeclarationTest.kt)；[Iap2SenderSessionTest.kt](../app/src/test/java/com/mcarplay/app/iap2/Iap2SenderSessionTest.kt)；[VirtualIap2LinkTest.kt](../app/src/test/java/com/mcarplay/app/airplay/VirtualIap2LinkTest.kt) 的 `passiveReceiverMarkerTriggersWithoutAnUnsolicitedDetect`；[Mib3SubscriptionWatchdogTest.kt](../app/src/test/java/com/mcarplay/app/airplay/Mib3SubscriptionWatchdogTest.kt) | 恢复有界等待/固定阈值/布防日志，保留未知身份不主动探测 |
| `C3G-P02` | `RCV-OEM-VW-LAVIDA-OLD` | 2026-12-14 #283 撤回 `0x5702` 前抢发 `0x4E0E` 的早期分支；`0x4E0E` 只在 `0x4300`/`0x4301` 之后发送一次。Lavida 的 4 轮失败是本 G0 修复前的报告，修复构建未实车复测 | [Iap2SenderSessionTest.kt](../app/src/test/java/com/mcarplay/app/iap2/Iap2SenderSessionTest.kt) 的 `pureLegacyShapeSendsTransportIdentifierAfterWifiExchangeInReferenceOrder`；[Iap2NotificationSessionTest.kt](../app/src/test/java/com/mcarplay/app/replay/Iap2NotificationSessionTest.kt) 的 `issue281ShapeWithout5703NeverSendsIdentifierBeforeWifiRequest` | 不得恢复提前发送；如复测仍无 `0x5703`，下一步仅做“更早 `0x4300`”的单变量 A/B，不新增 Lavida 身份例外 |
| `C3G-GAP-BMW-MGU44` | `RCV-OEM-BMW-IDRIVE8-MGU44` | 规则缺口：自动策略只匹配 `manufacturer=BMW Group` + `model=MGU-44`，命中 `bmw.mgu-44.claim-screen-when-video-ready`、`bmw.mgu-44.reuse-wifi-configuration` 与 pinned 32B；尚未取得 C3-G A/M/P 编号。近似型号、缺厂商、`MGU21`、`iDrive 8` 不命中 | [ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `idrive8SdpPresetKeepsTheObservedAirPlayProfileScoped`；[2026-12-08](CARWITH-ENTRY-FINDINGS.md)；[PR #241](https://github.com/wangxso/mcarplay/pull/241) | 下一次 C3-G 盘点应收编并补未知/他牌/近似画像负例；当前按 G3 精确画像保守使用，回滚逐字段关闭 claim/reuse/pin |
| `C3G-GAP-BMW-IDRIVE8-SDP` | `RCV-OEM-BMW-IDRIVE8-MGU44`、未知手动预设 | 规则缺口：手动 `BMW_IDRIVE_8` 预设只打开 `adjustSdpSlots`，规则标签 `manual.bmw-idrive-8.adjust-sdp-slots`；手动预设不是身份认证，未知接收端也可手动选择。尚未取得 C3-G M 编号 | [ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `sdpAdjustmentRequiresTheManualIdrive8Preset`、`idrive8SdpPresetKeepsTheObservedAirPlayProfileScoped`；[BmwSdpSlotPromoter.kt](../app/src/main/java/com/mcarplay/app/bt/BmwSdpSlotPromoter.kt) | 补进下一次 C3-G 手动预设台账；只在手动选择且 Shizuku 就绪时修改槽位，回滚为关闭 `adjustSdpSlots` 或切回 AUTO/Generic |
| `C3G-GAP-VW-MFI20` | `RCV-OEM-VW-IDMEB-VW3161`、`RCV-OEM-VW-PASSAT-VW4211`、`RCV-OEM-VW-VW3106`、`RCV-OEM-VW-ID7-VW4131` | 规则缺口：`preferLegacyMfi20First` 对 `manufacturer=Volkswagen`、`VWdddd` 型号和 Audi/Delphi/Harman/Porsche 旧车项启用 20B 首试；#230 的记录尚未收编进 C3-G A 行。未知厂商、`VW41310`、`XVW3161` 不命中 | [ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `legacyMfi20FirstCoversVolkswagenIdentityWithoutLeakingToUnknownReceivers`；[2026-12-05](CARWITH-ENTRY-FINDINGS.md)；[issue #230](https://github.com/wangxso/mcarplay/issues/230) | 下一次 C3-G 盘点收编为独立规则并保留其他 VW/MEB 固件负例；回滚为 `preferLegacyMfi20First=false` 并依赖全静默轮换 |
| 通用能力路径（无新增身份例外） | `RCV-OEM-HONDA-HFT-ALPINE`、`RCV-OEM-CADILLAC-CT5`、`RCV-OEM-PORSCHE-MIB2P-ALPINE`、`RCV-OEM-BMW-F34-NBTEVO` | Honda 的 `type=102` AAC-LC、HID bitmap 分别由 `C3G-P06`、`C3G-P18` 的能力/行为路径解释；被动 marker 等待且不主动 detect 属 `RECEIVER-COMPATIBILITY.md`「事件通道 iAP2 探测」的 G0 默认（不是身份例外）。Cadillac 空端点等待与 Audi/Saic 的稀疏清单对照由 `C3G-P01`/`C3G-P09`/`C3G-P19`/`C3G-P22` 覆盖；Porsche 本样本的重连故障不新增身份分支（既有 20B MFi 标记见 `C3G-P03`，名称发现启发式见 `C3G-P11`），BMW pair-verify 为失败反例 | [StartHidDeclarationTest.kt](../app/src/test/java/com/mcarplay/app/iap2/StartHidDeclarationTest.kt)；[ConsumerKeysTest.kt](../app/src/test/java/com/mcarplay/app/input/ConsumerKeysTest.kt)；[ReceiverProfileTest.kt](../app/src/test/java/com/mcarplay/app/iap2/ReceiverProfileTest.kt)；[Iap2SenderSessionTest.kt](../app/src/test/java/com/mcarplay/app/iap2/Iap2SenderSessionTest.kt)；[VirtualIap2LinkTest.kt](../app/src/test/java/com/mcarplay/app/airplay/VirtualIap2LinkTest.kt) 的 `passiveReceiverMarkerTriggersWithoutAnUnsolicitedDetect` | 保持能力/行为谓词；任何品牌专属分支出现前必须先补 C3-G 记录、未知/他牌/近似画像负例与回滚；不要按症状相似合并根因 |
| 通用基线（无专用规则） | `RCV-SW-MACPLAY-124`、`RCV-OEM-CHERY-ARRIZO8-YA`、`RCV-UNKNOWN-HEADUNIT1`、`RCV-UNKNOWN-SIGNED37`、`RCV-OEM-XIAOMI-SU7`、`RCV-OEM-MERCEDES-MBD-PP4` | 这些样本没有已核验的接收端专用分支；失败、缺项或平台限制不推导新身份规则。MB_D-PP4 开声后第二次 RECORD 拆链作为通用音频反例记入 `NEG-MBD-PP4-20261113`，不按品牌新增分支。后续新增例外必须先补 C3-G 记录、未知/他牌/近似画像负例和回滚。 | [EndToEndVirtualCarPlayTest.kt](../app/src/test/java/com/mcarplay/app/replay/EndToEndVirtualCarPlayTest.kt)；[VirtualAirPlayRtspReceiverTest.kt](../app/src/test/java/com/mcarplay/app/replay/VirtualAirPlayRtspReceiverTest.kt)；[ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `liveMediaSurvivesBluetoothLossForEveryFamily` | 目前没有专用规则可回滚；若以后新增实验，仅删除该实验分支并保留通用路径 |
| `C3G-GAP-CARLETTER-47582` | `RCV-AM-CARLETTER-47582` | 现有 CarLetter 专用 G3 规则只在 `manufacturer=CarLetter` + `srcvers=475.8.2` 时跳过 type-130；近似版本、改名、未知厂商不得继承。“不主动 detect”是所有未核验 EVENT_LINK 的 G0 默认，不是 CarLetter 身份谓词的一部分。该 G3 规则尚无 C3-G A/M/P 编号。 | [ReceiverCompatibilityTest.kt](../app/src/test/java/com/mcarplay/app/compat/ReceiverCompatibilityTest.kt) 的 `carLetter4758SkipsOnlyItsVerifiedIapTunnelAndNeverProbesFirst` 同时断言 CarLetter 类型与未知接收端都不主动 detect；[ReceiverCompatibilityIntegrationTest.kt](../app/src/test/java/com/mcarplay/app/airplay/ReceiverCompatibilityIntegrationTest.kt) 的 `carLetter4758SkipsTheType130TunnelWithoutSendingARequest`；[VirtualIap2LinkTest.kt](../app/src/test/java/com/mcarplay/app/airplay/VirtualIap2LinkTest.kt) 的 `passiveReceiverMarkerTriggersWithoutAnUnsolicitedDetect` | 只删除 CarLetter 的 type-130 精确画像分支；保留所有未核验 EVENT_LINK 的被动等待 G0 默认，不把 G0 回滚绑定到 CarLetter |

### 结构化索引键（`receiver_evidence_index`）

`#208` 的 `test_asset: receiver_evidence_index` 以文档内稳定键和表格实现，不另存机器文件：

| 键类型 | 格式 | 示例 | 定义位置 | 修订规则 |
| --- | --- | --- | --- | --- |
| 样本键 | `RCV-<OEM/AM/SW/UNKNOWN>-<标识>` | `RCV-OEM-CHERY-ARRIZO8-M1E` | 「已知样本」 | 同实例沿用原键；拆分实例新增键，不合并同型号不同固件 |
| 场景/证据键 | `EV-<样本短名>-<YYYYMMDD>[-<场景>]` | `EV-CARLETTER-20261205` | 「场景证据」 | 同候选同场景追加后缀；结果不同必须拆行 |
| 规则键 | `C3G-A/M/P##`、`C4-4~6`、`C3G-GAP-*` | `C3G-A10`、`C3G-GAP-BMW-MGU44` | 「规则命中与 L1/L2 覆盖」 | C3-G 编号沿用 `RECEIVER-COMPATIBILITY.md` 台账；缺口在下次盘点收编 |
| 反例键 | `NEG-<样本短名>-<YYYYMMDD>[-<原因>]` | `NEG-MBD-PP4-20261113` | 「反例、过期与缺项台账」 | 保留原始来源；新结果出现时新增键，不覆盖旧反例 |
| 过期键 | `EXP-<对象>-<YYYYMMDD>` | `EXP-ORA03-A28A29-20261215` | 同上 | 只标记不再适用；原 `RCV-*`/`EV-*` 行与公开链接保留 |
| 缺项键 | `MISS-<对象>` | `MISS-VW-MEB-REPORT` | 同上 | 补齐后把状态改为待验/回归通过，保留原缺项说明 |
| 快照键 | `KB-<YYYY-MM-DD>` | `KB-2026-12-17` | 本节顶部各节 | 每次全库复核新增快照；旧快照段落不删除 |

`receiver_evidence_index` 自检（2026-12-17 修订）记录在下方同名小节；任一自检失败都视为索引未完成，不进入设备结论。

### 查询、维护与回滚

查询可按固件、候选 SHA、手机系统、场景、结果与证据层级定位；`rg` 查询同时覆盖 `RECEIVER-COMPATIBILITY.md` 的
规则台账与 `CARWITH-ENTRY-FINDINGS.md` 的带日期记录：

| 查询目标 | 命令（仓库根目录） | 结果查看列 |
| --- | --- | --- |
| 固件 / 协议画像 | `rg -n -e '320\.17\.7' -e 'VW3161' -e 'MGU-44' -e 'N220346\.2' docs/VEHICLE-COVERAGE.md` | 样本表「固件与协议」→ `EV-*` 行「样本 / 固件」 |
| 候选 SHA / APK | `rg -n -e '1543164' -e '8626e2a2' -e '297df819' -e '0a88efaa' docs/VEHICLE-COVERAGE.md` | `EV-*` 行「候选 APP」与「层级 / 状态」 |
| 手机系统 / 源版本 | `rg -n -e 'Android 17' -e 'Android 13' -e '4\.0\.23-20261016' -e 'HyperOS' docs/VEHICLE-COVERAGE.md` | 「手机 / 系统 / 源」列 |
| 场景 | `rg -n -e '冷启动' -e '立即重连' -e '回主屏' -e '入网取消' -e 'Wi-Fi 入网' -e '强停' docs/VEHICLE-COVERAGE.md` | 「场景」列 → 画/声/触/重连四列 |
| 结果 / 反例 | `rg -n -e '✗' -e '失败（反例）' -e 'NEG-' docs/VEHICLE-COVERAGE.md` | 「层级 / 状态」与反例台账 |
| 证据层级 / 状态 | `rg -n -e 'L1/L2' -e 'L3 台架' -e 'L3 实车' -e 'L4 实车' -e '待验' -e '实验' -e '缺项' -e '过期' docs/VEHICLE-COVERAGE.md` | 同一行「层级 / 状态」；L1/L2 不得当作设备通过 |
| 规则命中 / 回滚 | `rg -n -e 'C3G-' -e 'C4-4~6' -e '回滚' docs/RECEIVER-COMPATIBILITY.md docs/VEHICLE-COVERAGE.md` | 规则表「规则事实与设备边界」「回滚线索」 |

新增记录：

1. 先查 Issue、本文件、C3-G A/M/P 规则和 `CARWITH-ENTRY-FINDINGS.md` 是否已有同一实例/固件/候选；同现象不自动合并根因。
2. 按自愿 Beta 流程取得用户审阅后的脱敏报告，记录候选 commit、flavor、APK SHA-256、手机/系统/源、接收端固件/画像和逐场景结果。
3. 在「已知样本」补实例；在「场景证据」逐行记录画/声/触/连，不把发送计数、L1/L2 或虚拟接收端写成设备通过；在「规则命中」补 C3-G 或明确规则缺口；必要时在反例/过期/缺项台账新增 `NEG-*`、`EXP-*`、`MISS-*` 键。
4. 证据只能在精确候选和固件范围内引用。2027-06-07 前未复核、固件/默认策略变化、出现新反例或稳定性结论被撤回时，把状态改为「过期」，保留原始链接并新增替代条目。

### 反例、过期与缺项台账

本表把无法升级为通过、已被替代或仍缺证据的记录单独登记；它们不改变上述样本/场景行，但必须能被查询追到。

| 记录键 | 类型 | 样本 / 证据 | 事实与边界 | 追溯与复核 |
| --- | --- | --- | --- | --- |
| `NEG-VW4211-20261101` | 反例 | `RCV-OEM-VW-PASSAT-VW4211` / `EV-VW4211-20261101` | 22:46 出画与触控，23:02 开启声音后拆链，回主界面再进失败；修复未同车复测 | [2026-10-31–11-01](CARWITH-ENTRY-FINDINGS.md)；`C3G-A17`/`M32` |
| `NEG-VW4131-20261106` | 反例 | `RCV-OEM-VW-ID7-VW4131` / `EV-VW4131-20261106` | 画面持续，主音频归车机时三档音频 SETUP 全部 400 | [2026-11-06](CARWITH-ENTRY-FINDINGS.md)；`C3G-A17` |
| `NEG-MBD-PP4-20261113` | 反例 | `RCV-OEM-MERCEDES-MBD-PP4` / `EV-MBD-PP4-20261113` | 开声音后第二次 RECORD 16–559 ms 内拆链，音频 0 包；与 MB_E 不同 srcvers/故障阶段 | [issue #55](https://github.com/wangxso/mcarplay/issues/55)；`NEG-VW3106-20261125` 同形态但不同身份 |
| `NEG-VW3106-20261125` | 反例 | `RCV-OEM-VW-VW3106` / `EV-VW3106-20261125` | 同样第二次 RECORD 后 54 ms 拆链；`/info 1920×840` 与 CarWith `1920×1080` 尺寸/触控偏移另记 | [issue #55 评论](https://github.com/wangxso/mcarplay/issues/55)、[issue #127](https://github.com/wangxso/mcarplay/issues/127) |
| `NEG-MBEP4-20261128` | 反例 | `RCV-OEM-MERCEDES-MBE-P4` / `EV-MBEP4-20261128` | SPS 1728×1920 与 CarWith 1624×1278 偏离；始终黑屏；属 test.8 组合实验 | [2026-11-28](CARWITH-ENTRY-FINDINGS.md)；`C3G-M46`–`M56` |
| `NEG-MBEP4-20261201` | 反例 | 同上 / `EV-MBEP4-20261201` | 视频稳定，开声后 CarWith 0 PCM、回主屏无 requestUI；未实车复测修复 | [2026-12-01](CARWITH-ENTRY-FINDINGS.md) |
| `NEG-MBEP4-20261206` | 反例 | 同上 / `EV-MBEP4-20261206` | 视频与音频正常，返回车机桌面后无法重进；2026-12-06 修复只有 JVM 证据 | [2026-12-06](CARWITH-ENTRY-FINDINGS.md) |
| `NEG-BICV-20261124` | 反例 | `RCV-OEM-BICV-EV3-MICA3A01` / `EV-BICV-20261124` | 链路全通但主屏归车机、`videoFramesSent=0`；auto requestUI 修复未实车复测 | [2026-11-24](CARWITH-ENTRY-FINDINGS.md)；`C3G-A19` |
| `NEG-AUDI3810-20261203` | 反例 | `RCV-OEM-AUDI-3810` / `EV-AUDI3810-20261203` | 初始 modes 与 500 约束导致黑屏；requestUI 只恢复发送；Audi 未在改动后复测 | [2026-12-03](CARWITH-ENTRY-FINDINGS.md)；`C3G-A24` |
| `NEG-CARLETTER-20261204` | 反例 | `RCV-AM-CARLETTER-47582` / `EV-CARLETTER-20261204` | 0.1.7 RECORD 后 detect/type-130 轮次内接收端复位、0 帧；修复两轮见 `EV-CARLETTER-20261205`，音频仍无声 | [issue #223](https://github.com/wangxso/mcarplay/issues/223)；`C3G-GAP-CARLETTER-47582` |
| `NEG-CHERY-TIGGO-20261128` | 反例 | `RCV-OEM-CHERY-TIGGO-320177` / `EV-CHERY-TIGGO-20261128` | 1280×720 完整但触摸错误；1920×720 右侧裁切；不能外推到所有 CHERY 或当作提示证据 | [2026-11-28](CARWITH-ENTRY-FINDINGS.md)；`C3G-A16` |
| `NEG-ROEWE-20261128-150` | 反例 | `RCV-OEM-SAIC-ROEWE-4900` / `EV-ROEWE-20261128` | 两轮音画触通过，但回主屏重建循环（changeModes 500）仍在；NO_REBUILD 待实车复测 | [2026-11-28](CARWITH-ENTRY-FINDINGS.md)、[issue #150](https://github.com/wangxso/mcarplay/issues/150)；`C3G-A21` |
| `NEG-AH4EM-20261115` | 反例 | `RCV-OEM-SAIC-AH4EM` / `EV-AH4EM-20261115` | 0x4300 未发出，23 轮 55–61 s 拆链；修复后未实车复测 | [2026-11-15](CARWITH-ENTRY-FINDINGS.md)、[issue #69](https://github.com/wangxso/mcarplay/issues/69)；`C3G-P01` |
| `NEG-BMW-F34-20261116` | 反例 | `RCV-OEM-BMW-F34-NBTEVO` / `EV-BMW-F34-20261116` | 229 次 pair-verify 身份不符，8 次到达 PAIRING，车机 37–48 s 拆链；根因为旧配对记录不失效路径 | [issue #79](https://github.com/wangxso/mcarplay/issues/79) |
| `NEG-HONDA-HFT-20261020` | 反例/缺项 | `RCV-OEM-HONDA-HFT-ALPINE` / `EV-HONDA-HFT-20261020` | 默认 44.1k 媒体通路数秒后拆整链；`type=102` AAC-LC 44.1k 真车出声；缺候选/完整报告 | [AUDIO-DUCKING](AUDIO-DUCKING.md)、`AudioProfile.kt` 注释；`C3G-P06` |
| `NEG-CADILLAC-CT5-20261021` | 缺项 | `RCV-OEM-CADILLAC-CT5` / `EV-CADILLAC-CT5-20261021` | 8 s 端点窗口全空、拆链后 6 轮静默；手动热点确认路径；缺完整报告/候选 | `Iap2SenderSession.kt` 注释（2026-10-21）；不新增品牌分支 |
| `NEG-PORSCHE-MIB2P-20261114` | 反例 | `RCV-OEM-PORSCHE-MIB2P-ALPINE` / `EV-PORSCHE-MIB2P-20261114` | 重连退化 0x1d01 触发 iAP2 重启死循环，卡在 `BLUETOOTH:WIFI_INFO` 224s+ | [issue #66](https://github.com/wangxso/mcarplay/issues/66)；`C3G-P20`/`P01` 反例 |
| `NEG-VW-LAVIDA-20261214` | 反例 | `RCV-OEM-VW-LAVIDA-OLD` / `EV-VW-LAVIDA-20261214` | 纯旧协议清单 4 轮均在 0x5702 后拆链；G0 #283 修复后未实车复测；身份未线上核验 | [issue #281](https://github.com/wangxso/mcarplay/issues/281)、[2026-12-14](CARWITH-ENTRY-FINDINGS.md)；`C3G-P02` |
| `NEG-MACPLAY-20261126` | 反例 | `RCV-SW-MACPLAY-124` / `EV-MACPLAY-20261126` | 冷启动通过、立即重连失败；无重连修复后复测 | [2026-11-26–27](CARWITH-ENTRY-FINDINGS.md) |
| `EXP-ORA03-A28A29-20261215` | 过期 | `RCV-OEM-GWM-ORA03` | A28 提前直连与 A29 身份提示已由 #300 移除；旧 2026-11-17 记录保留，不得作为当前策略命中 | [2026-12-15](CARWITH-ENTRY-FINDINGS.md)、[issue #300](https://github.com/wangxso/mcarplay/issues/300) |
| `EXP-KB-20261207-SNAPSHOT` | 过期 | 全库 | 2026-12-07 基线段落已更新为 `KB-2026-12-17`；历史 `KB-2026-12-10/11/14` 段落与各行保留，“过期”只指旧基线不再作为当前快照 | 本文件 `KB-2026-12-17`；`CARWITH-ENTRY-FINDINGS.md` 2026-12-07 节；`2027-06-07` 前复核 |
| `EXP-CHERY-M1E-OLD-CANDIDATES` | 过期（范围） | `RCV-OEM-CHERY-ARRIZO8-M1E` | `v0.1.3-test.4`、`0.1.3-rd-debug` 等旧候选只对其精确 SHA 成立，不能当作当前 `dev` 通过 | `EV-CHERY-M1E-20261031`/`-LONG`；新候选见 `EV-CHERY-M1E-20261210/11` |
| `MISS-UNKNOWN-SIGNED37` | 缺项 | `RCV-UNKNOWN-SIGNED37` / `EV-SIGNED37-20261205` | 仅总体实车通过，无逐项手机、接收端、场景矩阵 | [2026-12-05](CARWITH-ENTRY-FINDINGS.md) |
| `MISS-XIAOMI-SU7` | 缺项 | `RCV-OEM-XIAOMI-SU7` / `EV-XIAOMI-SU7-20261028` | iAP2 RFCOMM 未被接受、车机未回连；未取得协议指纹，不能判定不支持无线 CarPlay | [2026-10-28](CARWITH-ENTRY-FINDINGS.md) |
| `MISS-CADILLAC-CT5` | 缺项 | `RCV-OEM-CADILLAC-CT5` | 缺候选 SHA、固件、完整报告与逐场景音画触结果 | `NEG-CADILLAC-CT5-20261021` |
| `MISS-HONDA-HFT-DETAIL` | 缺项 | `RCV-OEM-HONDA-HFT-ALPINE` | 缺候选 SHA、固件、完整报告；仅保留音频通路与 HID 位图历史观察 | `NEG-HONDA-HFT-20261020` |
| `MISS-PORSCHE-MIB2P` | 缺项 | `RCV-OEM-PORSCHE-MIB2P-ALPINE` | 缺修复后实车复测和完整音画触矩阵 | [issue #66](https://github.com/wangxso/mcarplay/issues/66) |
| `MISS-BMW-MGU44-POST-MERGE` | 缺项 | `RCV-OEM-BMW-IDRIVE8-MGU44` | 拆分后的手动 iDrive 8 预设/单次确认流程未实车复测；完整媒体矩阵未记录 | [2026-12-08](CARWITH-ENTRY-FINDINGS.md)、[PR #241](https://github.com/wangxso/mcarplay/pull/241) |
| `MISS-VW-MEB-REPORT` | 缺项 | `RCV-OEM-VW-IDMEB-VW3161` | 修复后完整脱敏报告未附到 issue；仅确认该手机/该身份/该构建两轮实车结果 | [issue #230](https://github.com/wangxso/mcarplay/issues/230)、[2026-12-05](CARWITH-ENTRY-FINDINGS.md) |
| `MISS-WINPLAY130-MEDIA` | 缺项 | `RCV-SW-WINPLAY-130` | 只有 Wi-Fi/Shizuku 台架证据；声音、触控、完整重连矩阵未记录 | [2026-12-15](CARWITH-ENTRY-FINDINGS.md) |
| `MISS-VW-LAVIDA-FIRMWARE` | 缺项 | `RCV-OEM-VW-LAVIDA-OLD` | 品牌/型号/固件仅用户自报、未线上核验；修复后未复测 | [issue #281](https://github.com/wangxso/mcarplay/issues/281) |

### 脱敏归档与用户审阅边界

新增数据沿用 [自愿 Beta 与 L3/L4 设备验收流程](#自愿-beta-与-l3l4-设备验收流程) 的用户审阅步骤：

- 参与者先在设备上停车测试、导出脱敏诊断报告并在本地审阅，再由用户自愿提交 GitHub Issue；应用不自动上传。
- 仓库内只写日期条目、报告编号/短哈希、版本与协议画像，不复制原始日志、截图原文件、SSID、MAC、序列号、VIN、凭据、配对密钥或端点公钥。
- `remote/debug` 或未脱敏导出不得作为附件；脱敏字段与例外边界以 [DIAGNOSTICS.md](DIAGNOSTICS.md) 和 `DiagnosticRedactor` 为准。
- 每次归档同时更新样本键、场景证据、规则命中/缺口与必要的反例/缺项/过期键，并在 `CARWITH-ENTRY-FINDINGS.md` 留带日期条目；未满足字段时状态保持「待验」「实验」「缺项」，不得升级。

回滚只修订索引行或撤回对应条目：不删除原始公开 Issue/PR/报告链接，不把旧记录改写为通过。
若规则本身需要回滚，使用上表对应字段/能力开关的分钟级入口；不得以整体“车型适配”替换多个无关规则。

### receiver_evidence_index 自检（2026-12-17）

| 检查项 | 方法 | 结果 |
| --- | --- | --- |
| 允许文件范围 | `git diff --name-only` | 仅 `docs/VEHICLE-COVERAGE.md`、`docs/RECEIVER-COMPATIBILITY.md`、`docs/CARWITH-ENTRY-FINDINGS.md`；无生产代码、测试、Gradle 或 lint baseline |
| 样本键唯一性 | 匹配「已知样本」表首列的 `RCV-*` | 30 行 / 30 个唯一键；正文引用的 `RCV-*` 0 个未解析；30/30 样本均在规则/覆盖表被显式引用 |
| 场景证据键唯一性 | 匹配「场景证据」表首列的 `EV-*` | 40 行 / 40 个唯一键；全部行的样本 ID 均存在；`EV-*` 0 个未解析 |
| 规则命中与缺口 | 匹配规则表行与 `C3G-*` 引用 | 24 条规则/路径行；31 个唯一 C3G-A/M/P 引用全部存在于 `RECEIVER-COMPATIBILITY.md`；4 个 `C3G-GAP-*` 键均已定义 |
| 反例 / 过期 / 缺项键 | 匹配台账首列 `NEG-*`、`EXP-*`、`MISS-*` | 31 行：`NEG-*` 19、`EXP-*` 3、`MISS-*` 9；0 个重复或未解析引用 |
| 状态与层级分离 | 人工/脚本核对「层级 / 状态」列 | 每条设备行均带 L1–L4 或台架/实车层级；L1/L2、WinPlay 软件台架与虚拟接收端未标为车辆通过；实验/待验/失败/缺项/历史通过独立 |
| 表格结构 | 逐表检查未转义竖线的列数 | 三份文档所有 Markdown 表格列数一致（0 处异常） |
| 本地链接与锚点 | 检查相对路径文件存在与同文档锚点 | 三份文档本地链接/锚点 0 处失效（含 62 处 `../app/src/test/...` 测试引用） |
| 脱敏边界 | 检查新增文本与差异 | 未复制原始日志、SSID、MAC、序列号、VIN、凭据或配对密钥；沿用已有报告短哈希/日期链接与仓库既有占位；报告原文仍在仓库外 |
| 无新增行为改动 | 差异范围与任务约束 | `observable_behavior_changes=0`；仅文档索引、一致性修正和自检 |

自检命令可由仓库根目录重放：使用 `rg` 查询表逐项定位键，再用 Markdown 表格列数/相对链接检查脚本复核；本表不替代真实设备测试。

## 自愿 Beta 与 L3/L4 设备验收流程

本流程让每次兼容 Beta 用同一份可复用说明与脱敏提交记录；Beta **完全自愿**，不是发布门槛。
参与者可随时停止或撤回，撤回不修改已提交的记录。不得由维护者代替参与者填写结果，不得把软件端或合成回放
（`app/src/test/java/com/mcarplay/app/replay/`，见 #183）写成实车结论。

### 参与者步骤（提交前逐项审阅）

1. **自愿参与**：确认自愿、可停止/撤回；理解这是实验构建，可能失败或需要重试。
2. **停车测试**：仅停车状态连接；结束后立即在主页点 **导出脱敏诊断报告**，先审阅文本再提交，应用不自动上传。
   导出方法、报告字段与未脱敏的 `remote/debug` 例外见 [DIAGNOSTICS.md](DIAGNOSTICS.md)；`remote/debug` 原始导出不得作为本表单附件。
3. **记录构建**：提交 SHA、版本/versionCode、构建 flavor、APK SHA-256（或报告表头值）与报告编号。
4. **记录环境**：手机型号、HyperOS/Android/SDK、CarWith 与小米 CarLife 版本（有 `ENV:` 行照抄）；接收端固件/协议画像逐项注明来源；车机信息未知写「待查」。
5. **记录开关**：默认设置保持原样；任何实验或手动 `VehiclePreset` 写明名称及是否默认开启。
6. **逐场景结果**：冷启动首帧/首声、实际音画、触控/旋钮/方向盘按键、断开后立即重连；未测写「未测」，发送计数不等于车机已显示/发声。
7. **隐私复核**：附件不含车架号、车牌、精确位置、凭据或配对密钥；未知字段留空或「待查」，不按品牌臆测。
8. **提交并分级**：选 L3/L4 层级，维护者复核后再晋级；「收到源数据」「已发送」「接收端显示/有声」是不同证据层级（见 [DIAGNOSTICS.md](DIAGNOSTICS.md)）。

### 可复用勾选点

- [ ] 自愿参与，可停止/撤回；已知为实验构建
- [ ] 停车测试，结束后立即导出脱敏报告，提交前已审阅
- [ ] 提交 SHA / 版本 / flavor / APK SHA-256 / 报告编号已填
- [ ] 手机、HyperOS/Android、CarWith、CarLife 版本与接收端固件/协议画像已填或标注未知
- [ ] 默认开关与实验/手动预设分别记录，含是否默认开启
- [ ] 冷启动首帧、实际音画、触控、断开重连逐项填写；未测写「未测」
- [ ] 附件无 VIN/车牌/位置/凭据/配对密钥；重复与待验项如实留空

### 证据分级与晋级

L1/L2 是仓库内自动化证据（协议回放、虚拟接收端、故障注入、标准 JVM/remote 门禁，见 #183 与
[RECEIVER-COMPATIBILITY.md](RECEIVER-COMPATIBILITY.md)）；L3/L4 才是设备级：

| 状态 | 含义 | 进入条件 |
| --- | --- | --- |
| 实验 | 台架/回放/单次实车，未形成结论 | 有候选 SHA、flavor、环境与时限，结果不写入通过 |
| 待验 | 有单次实车证据但未重复或未覆盖重连 | 有报告与逐场景记录，缺项如实留空 |
| 回归通过（L3/L4） | 同一候选提交的实车复测通过，含首帧、音画、触控、断开重连 | 由维护者按 `AGENTS.md`在 [CARWITH-ENTRY-FINDINGS.md](CARWITH-ENTRY-FINDINGS.md) 补带日期证据 |
| 稳定版覆盖 | 重复实车、多环境一致，进入覆盖矩阵 | 同时具备稳定 SHA、手机/系统/源版本、接收端固件与可复查报告 |

晋级把 L1/L2 的可重复回放与 L3/L4 的实车结果并列引用，而不是互相替代：L1/L2 通过不能推出实车通过，
单次实车也不能替代回归回放。未取得某项证据时该行保持「待验」，不扩大到车型全系。

### 脱敏示例（复用已记录证据，缺项留空）

下表只用 [CARWITH-ENTRY-FINDINGS.md](CARWITH-ENTRY-FINDINGS.md) 已有脱敏记录，具体报告原文不入库。
「—未记录—」表示原始证据未提供，不得按品牌或版本推断。这是填写示范，不新增车辆兼容声明。

| 字段 | 示例 A（单次实车、待验） | 示例 B（实验构建、待验） |
| --- | --- | --- |
| 提交 SHA / 版本 / flavor | `0.1.7 (1070000)` standard/release，APK SHA-256 `b0dd9005…`，提交 SHA —未记录— | `0.1.7-debug`，实验 APK SHA-256 `d5015bb4…`，提交 SHA —未记录— |
| 报告编号 | `686c6d96`（2026-12-01） | `218fc02e` |
| 手机 / 系统 / 源版本 | Xiaomi 24031PN0DC / Android 17 / CarWith 4.0.23-20261016、CarLife 8.8.5；HyperOS —未记录— | Xiaomi 2602BRT18C / Android 17 / SDK 37 / CarWith 4.0.23-20261016、CarLife 8.8.5 |
| 接收端固件 | `Mercedes-Benz / MB_E-P-4`，AirPlay `480.7.4`，手动 MB_E 预设；`firmwareRevision` —未记录— | iAP2 `ROEWE / SAIC`，`/info srcvers=490.0`，固件 —未记录— |
| 默认/实验开关 | 仅视频连接；会话中开声音（本地存在未实车验证的自动起播缺口） | 手动 `saic.roewe.490.0.transcode-from-start`，默认关闭的 `EncoderFormatPolicy.avcLevelFor` |
| 冷启动 / 首帧 | 视频稳定，约 113 s 会话发送 2181 帧；首帧耗时 —未记录— | 开局转码，首帧即 Baseline/level 50；首帧耗时 —未记录— |
| 音 / 画 / 触控 | 车机有声（AirPlay 流已建立）；CarWith 0 PCM，音频实际未出声；车机画面正常；触控 —未记录— | 实拍确认全屏出画、有声、触控正常 |
| 断开重连 | 未测（车机收回主屏后 27 s 内无 `requestUI`，用户手动停止） | 未测（另有 #150 的 `NO_REBUILD` 修复待实车复测） |
| 层级 / 结果 | L3 单次实车 → 待验；0 PCM 与 `requestUI` 缺口需复测 | L3 实验 → 待验；仅覆盖单台荣威 490.0 与 Xiaomi 2602BRT18C |

示例 A/B 都只能作为「待验」记录：A 的声音与回屏问题未解决，B 是组合实验且长时稳定性与重连未复测；
两者均不得升级为「稳定版覆盖」或推广到车型全系。

### 回滚

撤回或修订 Beta 模板的新增字段即可回退流程，**已提交证据保留原记录**，不删除、不改写参与者的脱敏报告。
若某项字段造成歧义，先在该行标注「待查」并保留原值，再在新 PR 中修订模板与本文档。

## 为什么按供应链分族

同一品牌的不同车型可能来自不同 Tier-1；不同品牌也可能共用同一套 CarPlay 接收端中间件。
mcarplay 真正面对的是**接收端协议实现**，所以记录分三层，逐步把「未知」补成实据：

| 层级 | 字段 | 来源 |
| --- | --- | --- |
| 车辆 | OEM、车型、年款、市场 | 车主 |
| 车机 | HU Tier-1、SoC、操作系统、IVI 平台、车机软件版本 | 车机设置页、铭牌、公开资料、固件分析 |
| CarPlay 实现 | CarPlay 中间件（如 Tier-1 自研、AllGo、其他供应商、未知） | 固件中的库名/进程名/许可证；不能只凭外观或品牌推断 |
| 协议指纹 | iAP2 `0x1d01` 名称/型号/制造商/固件/EA 协议；mDNS `srcvers`/`features`；AirPlay `/info` 型号、`sourceVersion`、音频格式；`COMPAT:` 家族与规则 | mcarplay 运行日志与诊断报告（自动采集） |
| mcarplay 结果 | 蓝牙、iAP2、Wi-Fi、AirPlay 配对、视频、音频、触控/按键、重连 | 实测 + 诊断报告 |

协议指纹相同而车机品牌不同，往往说明共用中间件；指纹应当优先于品牌决定兼容策略
（见 [接收端兼容设计](RECEIVER-COMPATIBILITY.md)）。

## 目标族

优先级按「公开线索强度 × 国内保有量 × 对 mcarplay 的代表性」排序。状态均为本项目实测状态。

| 族编号 | 厂商 | 公开线索（待核实） | 已知 OEM 线索（待核实） | 优先级 | mcarplay 状态 |
| --- | --- | --- | --- | --- | --- |
| `DESAY_SV` | 德赛西威 | 自称国内首家申请 CarPlay 认证的汽车电子企业；奇瑞、荣威、MG 车型 CarPlay 车机配套（[1](https://www.desaysv.com/newsDetails/75.html)、[2](https://www.desaysv.com/newsDetails/76.html)、[3](https://www.desaysv.com/newsDetails/575.html)） | 奇瑞（瑞虎、艾瑞泽）、荣威、MG、理想海外车型 | 1 | 艾瑞泽 8（2022）已通过；同族第二台未通过（见矩阵） |
| `ECARX_CLOUDPEAK` | 亿咖通 | Cloudpeak 软件栈声明原生 CarPlay/无线 CarPlay（[1](https://www.ecarxgroup.com/press/ecarx-hosts-2026-global-partner-conference-accelerating-innovation-led-global-expansion/)、[2](https://ir.ecarxgroup.com/news-releases/news-release-details/ecarx-cloudpeak-digital-cockpit-software-stack-will-be-essential)） | 吉利、领克、Volvo EX30、Galaxy 海外车型、VW/Škoda 部分平台 | 1 | 未测 |
| `NEUSOFT_NAGIVI` | 东软 | NAGIVI 全球 IVI 声明有线/无线 CarPlay、Android Auto、CarLife、HiCar（[1](https://www.neusoft.com/cn/products/%E6%99%BA%E8%83%BD%E6%B1%BD%E8%BD%A6%E4%BA%92%E8%81%94/%E6%99%BA%E8%83%BD%E5%BA%A7%E8%88%B1/nagivi%E5%85%A8%E7%90%83ivi%E8%BD%AF%E4%BB%B6%E4%BA%A7%E5%93%81/)、[2](https://www.neusoft.com/cn/%E4%B8%9C%E8%BD%AF%E8%8E%B7%E5%90%89%E5%88%A9%E6%B1%BD%E8%BD%A6%E6%96%B0%E8%AE%A2%E5%8D%95/)） | 吉利、领克、几何（经亿咖通定点）、一汽红旗 | 1 | 未测 |
| `ADAYO` | 华阳通用 | 智能座舱手机互联列出 CarPlay、Android Auto、HiCar、CarLife | 国内前装 OEM、海外 OEM/ODM | 1 | 未测 |
| `HARMAN` | HARMAN | 2017 年宣布首个商用无线 CarPlay 集成（[1](https://news.harman.com/releases/harman-pioneers-first-ever-integration-of-apple-carplay-through-wireless-connectivity)） | 德系豪华品牌、Suzuki、Toyota | 2 | 未测 |
| `VISTEON_ALLGO` | 伟世通（含 AllGo 中间件） | SmartCore 支持无线 CarPlay；2016 年收购做手机互联中间件的 AllGo | Mercedes A 级、Mahindra、VW | 2 | 未测 |
| `PANASONIC_SKIPGEN` | Panasonic Automotive | SkipGen IVI 声明深度集成 CarPlay（[1](https://automotive.panasonic.com/en/newsroom/20230104-02)、[2](https://news.panasonic.com/global/de/press/en260319-4)） | Toyota（2026 RAV4）、日系/北美 OEM | 3 | 未测 |
| `CONTINENTAL` | Continental Automotive | 官方称 Apple CarPlay 合作伙伴（[1](https://www.continental-automotive.com/en/career/what-we-are-working-on/infotainment.html)） | 欧洲 OEM、商用车 | 3 | 未测 |

**观察名单（暂不单独建族）：** Bosch、Denso、LG VS、Marelli、Aptiv、博泰 PATEO。它们做过带
CarPlay 的座舱项目，但「提供 IVI」不等于 CarPlay 接收端协议栈是自研的。找到具体车型的库名、
进程名、许可证或供应商材料后再升级为独立族。

## 覆盖矩阵

`✓` 通过（有实机证据）、`△` 仅部分/单轮/链路观察、`✗` 失败、`·` 未测、`—` 不适用。桌面接收端行作为对照基线。

| 车型 / 接收端 | 族 | Tier-1 / SoC / OS | 中间件 | 蓝牙 | iAP2 | Wi-Fi | 配对 | 视频 | 音频 | 触控 | 重连 | 证据 | 知识库 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| WinPlay 1.2.5（Windows） | 桌面基线 | — | WinPlay（开源） | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | [2026-10-27](CARWITH-ENTRY-FINDINGS.md) | [EV-WINPLAY125-20261126](#场景证据) |
| DiPlay（Android 平板） | 桌面基线 | — | DiPlay（开源） | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | · | [2026-10-25/27](CARWITH-ENTRY-FINDINGS.md) | [EV-DIPLAY-20261126](#场景证据) |
| WinPlay 1.3.0（Windows 台架） | 桌面基线 | — | WinPlay（开源） | ✓ | ✓ | ✓ | ✓ | △ | · | · | · | [2026-12-15](CARWITH-ENTRY-FINDINGS.md)：仅 Shizuku/Wi-Fi 台架，不代表音频/触控或实车 | [EV-WINPLAY130-20261215](#场景证据) |
| 小米 SU7 Max | 未知 | 小米（待查）/ 待查 / 待查 | 未知 | ✗ | · | · | · | · | · | · | · | [2026-10-28](CARWITH-ENTRY-FINDINGS.md)：iAP2 RFCOMM 未被接受，车机未回连，未拿到协议指纹；尚不能判定是否支持无线 CarPlay | [EV-XIAOMI-SU7-20261028](#场景证据) |
| 奇瑞 艾瑞泽 8（2022 款） | `DESAY_SV` | 德赛西威 / Renesas R-Car H3（`r8a7795`）/ Android 9，固件 `M1E_IC2172/82_03_21.387_250619_R` | Apple CarPlay 接收端 R14 库（`libAirPlay_R14_vehicle.so`、`libcarplayserver_R14_vehicle.so`），德赛西威集成 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | [2026-10-31](CARWITH-ENTRY-FINDINGS.md)：首次音画触控、两轮媒体约 107 分钟、直接重连验收；[2026-11-02](CARWITH-ENTRY-FINDINGS.md)：MFi 固定 32B 后点选到出画约 12 s。蓝牙须由车机回连（手机主动连入不被接受），中控重启或车机 CarPlay 崩溃后需在车机蓝牙设置点选手机。**已知问题：** 每次断开约 20 s 后车机 CarPlay 进程崩溃（`_PerformPeriodTasks+640`），约 5 s 后自动重启并可回连 | [EV-CHERY-M1E-20261031](#场景证据)、[EV-CHERY-M1E-20261031-LONG](#场景证据) |
| 奇瑞 艾瑞泽 8 雅（2022 款，用户报车机版本「2.0.4」） | `DESAY_SV` | 德赛西威（推断）/ 待查 / 待查 | 未知；SDP 与上一行同为无 `…caff`、带 `ec884348…` 厂商服务 | ✗ | · | · | · | · | · | · | · | [2026-11-02](CARWITH-ENTRY-FINDINGS.md)：手机主动连入 34 次均在 43–127 ms 内 `READ_FAILED`，车机未回连；「等车机回连」修改待该车复测 | [EV-CHERY-ARRIZO8-YA-20261102](#场景证据) |
| 奇瑞 瑞虎（`CHERY / Tiggo / 320.17.7`，车型与固件待查） | `DESAY_SV` | 德赛西威（推断）/ 待查 / 待查 | 未知 | ✓ | ✓ | ✓ | ✓ | △ | · | ✗ | · | [2026-11-28](CARWITH-ENTRY-FINDINGS.md)：车主报告两轮均持续发帧；默认分辨率画面完整但触摸错误，请求 1920×720 时右侧裁切；声音未记录，修复未实车复测 | [EV-CHERY-TIGGO-20261128](#场景证据) |
| 大众 帕萨特 2025 款 | 未知 | 待查（iAP2 自报厂商大众，型号字段为空）/ 待查 / 待查 | 未知 | ✓ | ✓ | ✓ | ✓ | ✓ | ✗ | ✓ | ✗ | [2026-10-31 至 11-01](CARWITH-ENTRY-FINDINGS.md)：SDP 无 `…caff` 但 RFCOMM 可连入；收到 ctrl 邀请后入网、配对、推流；11-01 22:46 首次出画并可触控。手机端「开启声音」曾使会话被车机重置，重连后点 CarPlay 图标无效，对应修复待同车复测 | [EV-VW4211-20261101](#场景证据) |
| 大众 ID MEB VW3161 | 未知 | 待查 / 待查 / 待查 | 未知 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | △ | [2026-12-05](CARWITH-ENTRY-FINDINGS.md)：修复后本地构建两轮，20B 首试取得 0x5703，出画/出声/触控；第 2 轮 119s 内 3 次主屏重建恢复；完整报告未附 | [EV-VW3161-20261205](#场景证据) |
| 大众 VW3106 | 未知 | 待查 / 待查 / 待查 | 未知 | ✓ | ✓ | ✓ | ✓ | △ | ✗ | · | · | [issue #55 评论](https://github.com/wangxso/mcarplay/issues/55)：音频加入后第二次 RECORD 54 ms 拆链（音频开启场景） | [EV-VW3106-20261125](#场景证据) |
| 大众朗逸 Linux（用户自报） | 未知 | 待查 / 待查 / 待查 | 未知 | ✓ | ✗ | · | · | · | · | · | · | [issue #281](https://github.com/wangxso/mcarplay/issues/281)：纯旧协议 4 轮在 0x5702 后拆链；身份未线上核验，G0 #283 未实车复测 | [EV-VW-LAVIDA-20261214](#场景证据) |
| BMW 4 系 iDrive 8.0（MGU-44） | 待查 | 待查 / 待查 / 待查 | 未知 | ✓ | ✓ | ✓ | ✓ | · | · | · | △ | [2026-12-08](CARWITH-ENTRY-FINDINGS.md)、[PR #241](https://github.com/wangxso/mcarplay/pull/241)：SDP 槽位调整恢复重启后回连；拆分后预设/单次确认未实车复测 | [EV-BMW-MGU44-20261208](#场景证据) |
| BMW F34 NBT Evo（3 系 GT） | 待查 | 待查 / 待查 / 待查 | 未知 | ✓ | ✓ | ✓ | ✗ | · | · | · | · | [issue #79](https://github.com/wangxso/mcarplay/issues/79)：pair-verify 身份不符，8 次到达 PAIRING，车机 37–48s 拆链 | [EV-BMW-F34-20261116](#场景证据) |
| Honda HFT / Alpine 8A250-30A | 待查 | Telechips tcc805x / Android 10 / 待查 | 未知 | · | · | · | · | · | △ | · | · | [AUDIO-DUCKING](AUDIO-DUCKING.md)、代码注释（2026-10-19/20）：默认 44.1k 通路拆链，`type=102` AAC-LC 44.1k 真车出声；缺候选/完整报告 | [EV-HONDA-HFT-20261020](#场景证据) |
| 凯迪拉克 CT5（GM/Cinemo） | 待查 | 待查 / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | 代码注释（2026-10-21）：8s 端点窗口空、拆链后 6 轮静默；手动热点确认路径；缺完整报告 | [EV-CADILLAC-CT5-20261021](#场景证据) |
| 保时捷 MIB2+ / ALPINE | 待查 | 待查 / 待查 / 待查 | ALPINE（指纹） | ✓ | ✗ | · | · | · | · | · | · | [issue #66](https://github.com/wangxso/mcarplay/issues/66)：重连退化 0x1d01 触发 iAP2 重启死循环 | [EV-PORSCHE-MIB2P-20261114](#场景证据) |
| 奔驰 S 级 2023（MB_D-PP-4） | 待查 | 待查 / 待查 / 待查 | 未知 | ✓ | ✓ | ✓ | ✓ | △ | ✗ | · | · | [issue #55](https://github.com/wangxso/mcarplay/issues/55)、[2026-11-13](CARWITH-ENTRY-FINDINGS.md)：开启声音后第二次 RECORD 内拆链（音频开启场景） | [EV-MBD-PP4-20261113](#场景证据) |
| 吉利 / 领克（车型待定） | `ECARX_CLOUDPEAK` 或 `NEUSOFT_NAGIVI` | 待查 | 未知 | · | · | · | · | · | · | · | · | — | — |
| Volvo EX30 | `ECARX_CLOUDPEAK` | 亿咖通 / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | — | — |
| 华阳配套车型（待定） | `ADAYO` | 华阳 / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | — | — |
| 德系车型（HARMAN 配套，待定） | `HARMAN` | HARMAN / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | — | — |
| Mercedes A 级 | `VISTEON_ALLGO` | 伟世通 / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | — | — |
| Audi MIB3（DELPHI 画像） | 既有 `CLASSIC_MIB3` | 待查 | 未知 | · | · | · | · | · | · | · | · | 早期 CarDeck 记录，未在 CarWith 桥接上复测 | — |

DiPlay 的重连尚未在当前版本上验证；WinPlay 与 DiPlay 都是桌面接收端，不能代表任何车机。

**`DESAY_SV` 协议指纹（艾瑞泽 8，2026-10-31 / 11-02）：** iAP2 `0x1d01` 自报 `Cloudrive / Tiggo / CHERY`、硬件 `HWS002`；SDP 不提供 `…caff`，
带厂商 UUID `ec884348-cd41-40a2-9727-575d50bf1fd3`；MFi 为 Auth 3.0 芯片，只接受 32 字节挑战（20/16 字节会让芯片挂起约 35 s）；
AirPlay 端口 7000，车机不支持 type-130 流。兼容策略按 iAP2 厂商 `CHERY` 登记 `chery.*` 规则（见 [接收端兼容设计](RECEIVER-COMPATIBILITY.md)）；
同族其他车机的指纹核对后再决定是否扩展到 `DESAY_SV` 全族。

## 晋级规则

1. 新车型先按「车型 → Tier-1 → SoC → OS → 中间件」填已知信息，未知就写「待查」，不要按品牌推断。
2. 每次实测导出脱敏诊断报告，记录手机型号、HyperOS、CarWith 与小米 CarLife 版本（远程调试包会自动写 `ENV:` 行）。
3. 某一列标 `✓` 需要对应现象的日志证据与车主确认；只看到「已发送」计数不算通过。
4. 两台不同品牌车机的协议指纹一致时，在「中间件」列注明「与 X 指纹一致」，并在兼容策略里按指纹而不是品牌登记例外。

## 下一步

1. 艾瑞泽 8：定位断开后约 20 s 的车机崩溃。按 [findings「真 iPhone 连接全过程」](CARWITH-ENTRY-FINDINGS.md) 逐项试仍未对齐的三处 iPhone 行为：
   起步时屏幕与主音频先留给车机、主音频按需建拆、重连只走 pair-verify。
2. 艾瑞泽 8 雅：用含「等车机回连」与 MFi 32B 的测试包复测，并记录车机固件版本，核对是否与艾瑞泽 8 同一指纹。
3. 帕萨特 2025：复测「开启声音」与「进入 → 回主界面 → 再进入」。
4. 按「车型 → Tier-1 → SoC → OS → CarPlay 中间件」反查奇瑞、吉利、长安、上汽、广汽、比亚迪的常见车型，
   补齐上表「待查」，得到最少需要实测的车机清单。
