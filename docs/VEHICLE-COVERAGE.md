# 车机适配覆盖表

本表用于决定**先测哪些车机**，并记录每台车机走到了哪一步。它不是支持列表：只有按
`AGENTS.md` 要求在 `CARWITH-ENTRY-FINDINGS.md` 留下带日期的实机证据后，某一行才能标为通过。
「公开线索」列来自外部调研（2026-10-28 整理），本项目尚未逐条核实，只作测试优先级参考。

长期目标是让这张表成为 `ReceiverProfile`、兼容解析器和有界记忆的证据输入，而不是运行时
按车型查表的预设数据库。协议指纹相同而品牌不同时，应优先复用能力模型；只有确有专用协议
缺陷的接收端才保留兼容规则。总路线见
[Issue #164](https://github.com/wangxso/mcarplay/issues/164)。

提交新结果请使用 GitHub issue 表单「Vehicle compatibility report / 车机适配报告」，并附导出的脱敏诊断报告。
该表单同时用于**自愿 Beta**：参与者可审阅后再自愿提交，流程与分级见下节。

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

`✓` 通过（有实机证据）、`✗` 失败、`·` 未测、`—` 不适用。桌面接收端行作为对照基线。

| 车型 / 接收端 | 族 | Tier-1 / SoC / OS | 中间件 | 蓝牙 | iAP2 | Wi-Fi | 配对 | 视频 | 音频 | 触控 | 重连 | 证据 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| WinPlay 1.2.5（Windows） | 桌面基线 | — | WinPlay（开源） | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | [2026-10-27](CARWITH-ENTRY-FINDINGS.md) |
| DiPlay（Android 平板） | 桌面基线 | — | DiPlay（开源） | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | · | [2026-10-25/27](CARWITH-ENTRY-FINDINGS.md) |
| 小米 SU7 Max | 未知 | 小米（待查）/ 待查 / 待查 | 未知 | ✗ | · | · | · | · | · | · | · | [2026-10-28](CARWITH-ENTRY-FINDINGS.md)：iAP2 RFCOMM 未被接受，车机未回连，未拿到协议指纹；尚不能判定是否支持无线 CarPlay |
| 奇瑞 艾瑞泽 8（2022 款） | `DESAY_SV` | 德赛西威 / Renesas R-Car H3（`r8a7795`）/ Android 9，固件 `M1E_IC2172/82_03_21.387_250619_R` | Apple CarPlay 接收端 R14 库（`libAirPlay_R14_vehicle.so`、`libcarplayserver_R14_vehicle.so`），德赛西威集成 | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | [2026-10-31](CARWITH-ENTRY-FINDINGS.md)：首次音画触控、两轮媒体约 107 分钟、直接重连验收；[2026-11-02](CARWITH-ENTRY-FINDINGS.md)：MFi 固定 32B 后点选到出画约 12 s。蓝牙须由车机回连（手机主动连入不被接受），中控重启或车机 CarPlay 崩溃后需在车机蓝牙设置点选手机。**已知问题：** 每次断开约 20 s 后车机 CarPlay 进程崩溃（`_PerformPeriodTasks+640`），约 5 s 后自动重启并可回连 |
| 奇瑞 艾瑞泽 8 雅（2022 款，用户报车机版本「2.0.4」） | `DESAY_SV` | 德赛西威（推断）/ 待查 / 待查 | 未知；SDP 与上一行同为无 `…caff`、带 `ec884348…` 厂商服务 | ✗ | · | · | · | · | · | · | · | [2026-11-02](CARWITH-ENTRY-FINDINGS.md)：手机主动连入 34 次均在 43–127 ms 内 `READ_FAILED`，车机未回连；「等车机回连」修改待该车复测 |
| 奇瑞 瑞虎（车型待定） | `DESAY_SV` | 德赛西威 / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | — |
| 大众 帕萨特 2025 款 | 未知 | 待查（iAP2 自报厂商大众，型号字段为空）/ 待查 / 待查 | 未知 | ✓ | ✓ | ✓ | ✓ | ✓ | ✗ | ✓ | ✗ | [2026-10-31 至 11-01](CARWITH-ENTRY-FINDINGS.md)：SDP 无 `…caff` 但 RFCOMM 可连入；收到 ctrl 邀请后入网、配对、推流；11-01 22:46 首次出画并可触控。手机端「开启声音」曾使会话被车机重置，重连后点 CarPlay 图标无效，对应修复待同车复测 |
| 吉利 / 领克（车型待定） | `ECARX_CLOUDPEAK` 或 `NEUSOFT_NAGIVI` | 待查 | 未知 | · | · | · | · | · | · | · | · | — |
| Volvo EX30 | `ECARX_CLOUDPEAK` | 亿咖通 / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | — |
| 华阳配套车型（待定） | `ADAYO` | 华阳 / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | — |
| 德系车型（HARMAN 配套，待定） | `HARMAN` | HARMAN / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | — |
| Mercedes A 级 | `VISTEON_ALLGO` | 伟世通 / 待查 / 待查 | 未知 | · | · | · | · | · | · | · | · | — |
| Audi MIB3（DELPHI 画像） | 既有 `CLASSIC_MIB3` | 待查 | 未知 | · | · | · | · | · | · | · | · | 早期 CarDeck 记录，未在 CarWith 桥接上复测 |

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
