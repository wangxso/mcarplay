# mcarplay

<img src="docs/branding/mcarplay-icon.png" width="96" height="96" alt="mcarplay 应用图标">

[![Android CI](https://github.com/wangxso/mcarplay/actions/workflows/android-ci.yml/badge.svg)](https://github.com/wangxso/mcarplay/actions/workflows/android-ci.yml)
[![最新版本](https://img.shields.io/github/v/release/wangxso/mcarplay?include_prereleases&logo=android)](https://github.com/wangxso/mcarplay/releases)
[![Release 下载量](https://img.shields.io/github/downloads/wangxso/mcarplay/total?logo=github)](https://github.com/wangxso/mcarplay/releases)
[![Android 12+](https://img.shields.io/badge/Android-12%2B-3DDC84?logo=android&logoColor=white)](#安装和连接)
[![MIT 许可证](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![实验阶段](https://img.shields.io/badge/Status-experimental-orange)](#当前进度)
[![GitHub Stars](https://img.shields.io/github/stars/wangxso/mcarplay?style=flat&logo=github)](https://github.com/wangxso/mcarplay/stargazers)

**[English](README.md) | [简体中文](README.zh-CN.md)**

[更新日志](CHANGELOG.md) · [版本下载](https://github.com/wangxso/mcarplay/releases)

QQ 反馈群：**1128172672**

mcarplay 是一个实验性的 Android 无线 CarPlay 发射端。当前主要内容源是小米 CarWith：
应用通过本机 CarLife 通道读取 CarWith 的原生视频和音频，再经无线 CarPlay 链路发送到接收端，
并把车机的触控和夜间模式变化回传给 CarWith，同时处理接收端媒体键。车机显示的是 CarWith
界面，而不是 iOS 原生 CarPlay 桌面。

长期目标更广：构建一个**面向 Android 的高兼容、可自适应、可持续演进的通用无线 CarPlay
发射端**，而不仅仅是一个 CarWith 转 CarPlay 工具。CarWith 仍是当前内容源，但发送端协议、
会话生命周期、兼容能力和显示几何层应当能够独立演进，不被单一内容源限制。

## 愿景与架构

项目围绕三个关键词推进：**稳定性（Stability）**、**通用性（Universality）**、
**自适应（Adaptability）**。长期工作可以归纳为五个方向：

1. 不打包 Apple 私有资产，而是让发送端协议行为尽可能接近真实 iPhone。
2. 把默认的逐车型适配升级为能力识别、有界探测、回退和本地记忆。
3. 显式化连接生命周期：一次用户会话、独立的连接尝试、确定的取消与资源收尾。
4. 用统一几何模型处理视频尺寸、画布、宽高比和 HID 触控坐标。
5. 用 Agent 辅助实施、协议回放、架构测试、独立审查和设备验收组成可持续研发闭环。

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

实线 CarWith 是当前实施范围；虚线内容源是架构扩展点，不属于 #164 当前承诺的实施范围。
长期核心是发送端、兼容引擎和几何层，而不是某个具体内容源。虚线中的 `CarLife` 指未来
直接接入的 CarLife 内容源；CarWith 当前使用的本机 CarLife 通道仍属于现有路径。

工作拆成两条轨道：

| 轨道 | 目的 | 当前状态 |
| --- | --- | --- |
| **R：架构现代化** | 把已经可工作的编排代码收敛为显式、可测试的生命周期归属，不改变接收端可见行为。 | Phase 0–3c、4a-1a/1b、4a-2a/2b 与 R4b-1 已合入。R4b-2 的 3/3 L3 场景通过，R4c UI/Remote Bridge `SessionSnapshot` 迁移已分别随 PR [#249](https://github.com/wangxso/mcarplay/pull/249) 和 [#253](https://github.com/wangxso/mcarplay/pull/253) 合入。 |
| **C：通用兼容性** | 从车型补丁转向能力协商、有界探测、回退和基于证据的记忆。 | C0/C1 是下一批兼容性门槛；C2–C4 尚未开始。 |

唯一总路线图与验收条件见 [Master Issue #164](https://github.com/wangxso/mcarplay/issues/164)。
架构契约见 [docs/ARCHITECTURE-REFACTOR.md](docs/ARCHITECTURE-REFACTOR.md)，已实施事实和验证证据见
[IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md)。

## 当前进度

项目处于实验阶段。最新正式版为 **`v0.1.8`**（2026-12-05）。当前架构基线是 `dev` @
`6b37e899`（2026-12-12）：R4b-2 的 3/3 L3 场景已通过，R4c UI/Remote Bridge
`SessionSnapshot` 迁移已分别随 PR #249 和 #253 合入。root 有线 USB CarPlay 台架实验也编入
`standard`，但默认关闭；目前没有真实车机 USB 角色切换或车型兼容证据。remote 调试桥仍只在 `remote`。

截至 2026 年 11 月 4 日，CarWith 源端出流已有 HyperOS OS1–OS4 的 AVD 证据；截至 2026 年
10 月 31 日，DiPlay、WinPlay 1.2.5 和一条奇瑞艾瑞泽 8 手动无线路径已有台架或实车证据。
自动连接和日夜模式联动代码已于 2026 年 12 月合入 `dev`；自动连接尚无完整的锁屏与实车
验收，日夜模式联动尚无实车验收。

下表中的“已实现”只表示代码路径存在；只有列出的台架或实车证据才能支撑兼容性结论。
任何一行都不构成对某品牌、车型或接收端的普遍支持声明。

### 当前能力状态

| 能力 | 状态 | 证据边界 |
| --- | --- | --- |
| 蓝牙 iAP2 | 已实现 | 链路建立、身份识别、MFi 挑战、EA 与媒体键路径均存在；只在已记录接收端上验证，不代表全部手机或车机 |
| 无线 Wi-Fi 交接 | 已实现 | 台架与奇瑞手动路径已到达音画触控；自动热点和冷启动尚无广泛验收 |
| USB 有线 CarPlay 实验 | 默认关闭，显式 opt-in | 需 Root 的 NCM/FunctionFS 台架路径；设置启用后才显示入口。没有真实车机 USB 角色切换证据，不构成车型支持声明 |
| mDNS 与端点发现 | 已实现 | 与蓝牙身份和晚到端点处理配合；未知接收端仍可能有不同网络行为 |
| MFi 挑战与认证流程 | 已实现，发送端侧 | 支持挑战长度、隧道认证与 auth-setup；mcarplay **不是** MFi 认证产品 |
| AirPlay 配对、加密与 RTSP | 已实现 | 配对、pair-verify、SETUP、RECORD 和 TEARDOWN 均有协议测试与接收端证据 |
| H.264 视频与转码回退 | 已实现 | 有透传与手机端转码回退；奇瑞显示/触控修复仍待实车复测 |
| 音频 | 已实现 | PCM→AAC-LC、PCM 回退、导航压低和按接收端记忆；通话与麦克风上行不在当前范围 |
| HID 触控与按键 | 已实现 | 触控按 HID 描述符映射；完整方向盘、焦点和通话按键矩阵尚未验证 |
| 车机屏幕资源仲裁 | 已实现 | `ModeArbiter` 与屏幕归属路径存在；车机特定的返回/重进时序仍需证据 |
| 接收端识别与策略 | 部分实现 | `ReceiverProfile`、能力探测和 `ReceiverCompatibility.Policy` 是基础，还不是统一自适应引擎 |
| 上车自动连接 | 已实现代码路径 | ACL 触发、去重、取消、冷却和诊断存在；锁屏点火到音画触控的完整验收未完成 |
| 日夜模式联动 | 已实现代码路径 | 支持的 CarWith 版本可接收接收端夜间模式并切换主题；尚无实车验收 |
| 自适应兼容引擎 | 尚未完成 | 既有 `VehiclePreset` 与策略规则是迁移起点和兜底，不是最终形态 |
| 通用显示几何引擎 | 尚未完成 | 尺寸协商、HID 映射和尺寸不符转码分处不同路径，尚未收敛成统一模型 |

### 接收端证据

这是证据概览，不是设备支持清单。

| 接收端 / 族 | 当前情况 | 边界 |
| --- | --- | --- |
| **DiPlay 0.2.21/0.2.22** | 0.2.21：多场景台架画面、音频与触控；一次音视频组合运行约 6 分 36 秒无音频丢包。0.2.22：仅记录了 `/feedback` 兼容修复 | 当前版本的长时运行与重连仍未完整验证 |
| **WinPlay 1.2.4/1.2.5** | 1.2.5：画面、触控与音乐；释放蓝牙后运行约 25 分钟，手动断开和断网后均可重连。1.2.4：短时画面与声音 | 软件接收端结果不能当作实车结论 |
| **奇瑞艾瑞泽 8** | 手动无线路径已验证画面、声音与触控；S1–S6 回归及两轮媒体累计约 107 分钟，最长约 99 分钟 | 问题报告中的 1280/1920 显示与 HID 触控修复仍待实车复测 |
| **MacPlay** | 部分场景已验证 | 回归矩阵不完整 |
| **大众 Cinemo / MIB3** | 已有针对重连、资源和模式处理的兼容策略 | 专项策略不等于广泛车型支持 |
| **奥迪 MMI** | 已有针对性协议处理 | 当前 CarWith 桥接证据不完整 |
| **宝马** | 已有 iAP2 协商适配 | 验证有限，不作普遍支持声明 |
| **奔驰 MBUX / MB_E** | 已有手动实验预设和多项协议试验 | 黑屏问题 #62 仍开放；预设本身不证明兼容 |
| **未知接收端** | 存在通用连接路径 | 不保证兼容，必须依据诊断证据逐案分析 |

测试手机：小米 17 Pro Max（`2509FPN0BC`），HyperOS `OS4.0.4.0.XPBCNXM`，
Android 17，CarWith `4.0.20-20260923`，小米 CarLife `8.8.5`（早期 DiPlay 测试为 `8.8.4`）。
下方实测覆盖：2022 款奇瑞艾瑞泽 8 车机、PA2353 / Android 14 平板上的 DiPlay 0.2.21，
以及 Windows 上的 WinPlay 1.2.4 / 1.2.5（x64）。
应用最低 SDK 为 Android 12 / API 31，这不代表所有 Android 12 及以上设备均兼容。
上游 CarDeck 的实车测试不能直接作为 mcarplay CarWith 桥接的车型适配结论。

### CarWith 兼容矩阵

2026 年 11 月 4 日，使用小米 CarLife `8.6.8/260`，在 HyperOS OS1–OS4 上测试了公开取得的
CarWith 构建。“持续出流”要求七路 CarLife 通道全部连通，完成 RSA/AES、手机渠道准入和
`VIDEO_INIT_DONE 1280x720@30`，并至少持续 20 秒收到非零 H.264 视频。

| 手机 / HyperOS | Android | 测试 CarWith 构建数 | 持续出流 |
| --- | ---: | ---: | ---: |
| `OS1.0.4.0.TGACNXM`<br>小米 10S / thyme 系统分区 | 13 | 50 | 37 |
| `OS2.0.215.0.VMCCNXM`<br>小米 13 / fuxi 系统分区 | 15 | 50 | 38 |
| `OS3.0.2.0.WMCCNXM`<br>HyperOS AVD | 16 | 50 | 39 |
| `OS4.0.24.0.XFRCNXM`<br>HyperOS AVD | 17 | 5，从系统初始版 `4.0.16-20260907` 开始 | 4 |

关键边界：

- `2.0.0-20231103` 至 `2.3.0-20240606` 共 11 个构建在 OS1–OS3 均未收到视频帧；
  `2.3.1-20240712` 是首个能够持续出流的构建。
- `3.8.2-20260117` 仅在 OS1 上发生 CarWith 自身崩溃；`3.8.3-20260203` 已修复。
- `4.0.20-20261009` 在 APK 内限制为 Android SDK 36，会在 OS1、OS2 和 OS4 主动退出；
  mcarplay 无法绕过该构建自身的平台门禁。
- OS4 测试集为 `4.0.16-20260907`、`4.0.20-20260929`、`4.0.20-20261009`、
  `4.0.21-20260929` 和 `4.0.23-20261016`，其中 4 个成功持续出流。

<a href="docs/screenshots/carwith-hyperos-carlife-matrix-2026-11-04.png"><img src="docs/screenshots/carwith-hyperos-carlife-matrix-2026-11-04.png" width="960" alt="CarWith 2.x 至 4.x 在 HyperOS OS1 至 OS4 上配合小米 CarLife 8.6.8/260 的持续出流矩阵"></a>

以上是 AVD 上的源端出流证据，不构成完整实体设备兼容结论。OS1–OS3 使用小米系统分区与
ranchu vendor/kernel 混合镜像，并运行在 permissive 模式；OS4 为 enforcing，但硬件底座仍是
模拟器。没有当前公开入口的旧版构建使用了 root 辅助的内部服务探针。本矩阵不能证明实体
Qualcomm vendor、接收端解码、声音、触控或长时间稳定性。

### 实测画面

每张图只记录所拍会话。两张奇瑞图片是使用 **AI 图像编辑**从用户实拍生成的脱敏裁图：
移除车窗、周边环境和内饰，并模糊地点文字。它们是 AI 脱敏后的派生图片，不是原始截图；
原图保留在 Git 之外，涉及像素级或时间信息的结论仍以原图和日志为准。点击图片可查看大图。

| 接收端 / 环境 | 实测画面 | 能确认什么 | 边界 |
| --- | --- | --- | --- |
| **2022 款奇瑞艾瑞泽 8**<br>固件 `M1E_IC2172/82_03_21.387_250619_R` | <a href="docs/screenshots/chery-arrizo8-2026-10-31-1237-redacted.png"><img src="docs/screenshots/chery-arrizo8-2026-10-31-1237-redacted.png" width="420" alt="AI 脱敏后的奇瑞艾瑞泽 8 车机在 12:37 显示 CarWith 仪表盘"></a><br>2026-10-31 12:37，手动无线连接 | CarWith 地图、媒体、应用栏和仪表盘到达实体车机；用户另行确认画面、声音和触控正常 | 图片经过 AI 脱敏，单张图不能单独证明声音、触控、时长或地点 |
| **2022 款奇瑞艾瑞泽 8**<br>同一车机固件 | <a href="docs/screenshots/chery-arrizo8-2026-10-31-1305-redacted.png"><img src="docs/screenshots/chery-arrizo8-2026-10-31-1305-redacted.png" width="420" alt="AI 脱敏后的奇瑞艾瑞泽 8 车机在 13:05 显示 CarWith 长距离导航"></a><br>2026-10-31 13:05，长距离导航和媒体会话 | 导航、媒体、天气和转向卡片到达实体车机；日志记录两轮会话累计约 107 分钟，最长约 99 分钟 | 图片经过 AI 脱敏；手动锁屏仍可能结束会话，不据此承诺自动触发和完整冷启动 |
| **WinPlay 1.2.4**<br>Windows x64 | <a href="docs/screenshots/winplay-1.2.4-video-output.png"><img src="docs/screenshots/winplay-1.2.4-video-output.png" width="420" alt="WinPlay 1.2.4 显示 mcarplay 发送的 CarWith 画面"></a><br>2026-10-27 台架截图 | WinPlay 1.2.4 显示了 mcarplay 传来的 CarWith 视频 | 截图只证明视频输出，不证明触控、连续运行 10 分钟、断线重连或实车兼容性 |
| **DiPlay 0.2.21**<br>PA2353 / Android 14 平板 | <a href="docs/screenshots/diplay-carwith-photo.jpg"><img src="docs/screenshots/diplay-carwith-photo.jpg" width="420" alt="PA2353 Android 平板上的 DiPlay 显示 CarWith 网易云音乐界面"></a><br>2026-10-27 22:08，`v0.1.3-test.2` 代码 | DiPlay 显示了 CarWith 网易云音乐界面，CarWith 编码为 1920 × 1080、30fps；拍照时音乐暂停，开始播放后声音正常到达 | 照片只证明该会话的画面输出；当前版本的长时运行与重连仍待验证 |

## 路线与已知限制

| 工作流 | 交付目标 | 状态 |
| --- | --- | --- |
| R Phase 0–3c | 架构护栏、组件抽取、可取消等待与统一轮次归属 | 已完成并合入 |
| R Phase 4a | `ConnectionSession`、`Attempt`、`AttemptRunner` 与按轮次资源归属 | `4a-1a` 为 PR #162，OPEN，待 T1 台架证据；随后是 `4a-1b`、`4a-2a`、`4a-2b` |
| R Phase 4b | 先 shadow 对比、后切换权威的会话状态机 | 未开始 |
| R Phase 4c | 只读 UI 会话快照，删除公开可变门面状态 | 未开始 |
| C0/C1 | iAP2 zero-retry 审计、SYN 参数真值表、ACK/窗口/重组容错 | 下一批兼容性门槛；审计完成前不按字段名猜改协议 |
| C2 | 分通道存活判断、KeepAlive 边界、双栈发现与 Wi-Fi 身份 | 待实施 |
| C3 | `ReceiverProfile` + Resolver + 有界记忆的能力自适应 | 待 R 轨道边界稳定后实施 |
| C4 | 统一显示几何与 HID 映射，先观察和 shadow，再实验开启 | 待实施；可并行做诊断采集和纯函数 |

已知限制：

- 只有一条有记录的奇瑞艾瑞泽 8 手动实车路径具备完整画面、声音和触控证据；其他车型族均无完整端到端证据。
- 2026-11-04 的 AVD 矩阵覆盖小米 HyperOS OS1–OS4 与 CarWith 2.x–4.x；实体设备证据仍限于一套小米 17 Pro Max 配置。
- 完整锁屏点火、日夜切换、长时重连和方向盘/焦点矩阵仍需设备验收。
- 奔驰 MBUX 黑屏及若干显示、触控问题仍开放；实验预设是诊断工具，不是支持声明。
- 目标是不再默认要求每台新车增加一个 `VehiclePreset`；只有证据充分、确实违反通用协议的接收端才保留专用规则。

以上为计划中的验证工作，不构成兼容性保证。

## 安装和连接

1. 在本仓库的 **Actions** 构建产物或 **Releases** 中获取 APK，具体方式见下节。
   本项目没有另外维护外部网盘下载渠道。
2. 安装到已有 CarWith 和小米 CarLife 组件的小米手机。
3. 与无线 CarPlay 接收端完成蓝牙配对，按接收端流程连接 Wi-Fi / 热点，
   在 mcarplay 中选择目标设备，并在「互联网网络」三态选择器中选择策略（下次连接生效）：
   - **始终手机流量优先（默认）**：mcarplay 仅把车机热点绑定到本进程，其他应用的默认上网网络由 Android 决定。
   - **自动（按 Shizuku 切换）**：每次连接开始时按 Shizuku 是否就绪解析并冻结一次——就绪时解析为手机流量优先；
     未就绪时采用系统默认 WLAN 规则提高连接成功率；会话中途状态变化不会改写本轮策略。
   - **始终系统 WLAN（车机网络）**：允许 Android 把车机热点作为系统网络使用。
   热点有保存记录或没有外网都不阻断投屏。只有本地热点加入失败，且系统已连上车机热点时，
   才建议到 WLAN 设置检查、按需手动忘记该热点，或改用「始终系统 WLAN（车机网络）」（或无 Shizuku 的自动模式）再连。
   手机流量优先模式下，mcarplay 不会把系统里同名的已保存热点采纳为本轮网络；会话结束时清除本应用提交的
   持久 MAC 建议和自建的 `connect-network` 配置（不会删除用户自己保存的网络）；若系统仍把车机热点当默认网，
   首页会说明原因并提供「去 WLAN 设置」入口。
4. 按需开启声音。mcarplay 的 CarWith 原生音频无需额外录屏授权。
5. 桌面测试可用另一台 Android 设备运行 [DiPlay](https://github.com/shihabal3amri/DiPlay)，
   或在 Windows 电脑上运行 [WinPlay](https://github.com/Roylyl/WinPlay)。
   启动本机 CarWith 会话前，先断开其他 CarLife 接收端。

具备公开入口的 CarWith 版本通过普通应用 Intent 和本机套接字接入原生画面、音频和触控。
缺少该入口的旧版需要附着已启动的原厂会话、确认 root 后启动内部服务，或在 CarWith 设置页手动操作；
普通 Shizuku shell 身份无法启动受签名权限保护的旧版服务。
WinPlay 1.2.4、1.2.5 等接收端还会校验手机的真实蓝牙身份，而 Android 不允许普通应用直接读取：
启动 [Shizuku](https://shizuku.rikka.app/) 后 mcarplay 会自动读取并保存；不用 Shizuku 时，
在「连接」标签的准备清单里「本机蓝牙地址」中填入手机设置里查到的蓝牙地址。Shizuku 实时读取优先于手动填写。
可选辅助功能也可能使用 Shizuku。
接收端能力、蓝牙交接、配对降级和音频记忆遵循[接收端兼容设计](docs/RECEIVER-COMPATIBILITY.md)。
其中的策略矩阵描述实现与证据边界，不是设备支持清单。
覆盖安装后若配对停住，可重启测试接收端清理旧会话，再重新连接。

### 自绘车机 UI（实验）

连接前在手机端选择 **画面来源 → 自绘车机 UI**。启动 Shizuku 并授权 mcarplay。宽屏默认显示所选地图和并排的音乐卡片。左侧 Dock 显示手机时间、网络和电量，并提供导航、应用和设置入口。应用页可以打开手机上已安装的 Google Maps、Waze、高德地图、百度地图和音乐播放器。高德地图优先使用车载入口。授予通知使用权后，音乐卡片可显示播放器提供的曲目和封面。

自绘 UI 可选申请「电话」权限（`READ_PHONE_STATE`），仅用于显示每张启用 SIM 的信号强度与 4G/5G 制式。拒绝时不显示分卡信号，不影响 CarWith；mcarplay 不记录 SIM 标识或电话号码。

可选的天气卡片会用约 1 公里精度的大致位置向 Open-Meteo 请求当前天气，不发送账号、设备标识或精确坐标；把中间卡片切换到时钟、驾驶或频谱即可停止请求。

连接时选择「开启声音」，授予录音和投屏权限。能送到车机的声音取决于 Android 的播放捕获规则和各应用的捕获策略。两种画面来源均默认用应用专属网络连接车机热点，保留手机原有的互联网路由。「互联网网络」三态选择器（「始终手机流量优先（默认）」「自动（按 Shizuku 切换）」「始终系统 WLAN（车机网络）」）可覆盖默认值，下次连接时生效，并在会话开始时冻结。请先断开连接再切换画面来源。

## 界面

手机端分三个标签：**连接**（状态、启动按钮和连接准备清单）、**设置**（屏幕行为、车机设置、语言、更新、免责声明）和
**诊断**（自检、蓝牙抓包分析、日志），随系统浅色/深色主题切换。截图来自 Android 模拟器，不是真车，
不说明任何车型的兼容性。

<table>
<tr>
<td><img src="docs/screenshots/ui-connect-light.png" width="240" alt="连接标签"></td>
<td><img src="docs/screenshots/ui-settings-light.png" width="240" alt="设置标签"></td>
<td><img src="docs/screenshots/ui-diagnostics-light.png" width="240" alt="诊断标签"></td>
</tr>
</table>

深色主题：[连接](docs/screenshots/ui-connect-dark.png)、[设置](docs/screenshots/ui-settings-dark.png)、
[诊断](docs/screenshots/ui-diagnostics-dark.png)、[车机显示设置](docs/screenshots/ui-display-dark.png)。

## 检查更新

停车并断开连接后，在「设置」标签打开 **检查更新**。默认 **自动** 频道同时查询
[Gitee 镜像](https://gitee.com/wangxs12/mcarplay/releases) 和
[GitHub Releases](https://github.com/wangxso/mcarplay/releases)：Gitee 最多等六秒，GitHub 再用最多六秒
参与版本比较；Gitee 不可用或没有可用发行项时，GitHub 最多等 45 秒。也可在更新页固定选择 GitHub 或 Gitee。本项目处于实验阶段，默认开启 **包含预发布版本**。
**更新提示** 也默认开启：应用启动时检查；成功后，主界面处于前台且连接空闲时至少间隔 24 小时再查，
失败后空闲一小时重试。提示遵循当前所选发行频道，发现新版本会显示可关闭的弹窗。关闭更新提示会停用
自动检查和弹窗，但手动检查仍可用。不会自动下载或安装。详见[更新机制](docs/UPDATES.md)和
[Gitee 发布配置](docs/GITHUB_SETUP.md#gitee-mirror-and-pipeline)。

两个镜像必须提供同一份正式签名 APK。下载后检查 SHA-256、包名/版本、Android 兼容性和当前应用的签名证书。
Debug 包通常无法覆盖更新为正式签名包；未记录发行标签的旧构建无法判断同一基础版本的预发布先后，
请从发行页手动更新。`remote` 调试版不支持标准 APK 更新。
正式签名的 `v0.1.3` APK 已覆盖安装到测试手机的上一版签名包；应用内下载和系统安装器流程
仍需单独做手机端验收。详见 [更新机制、限制与验收项](docs/UPDATES.md)。

## 界面语言与更新说明

界面支持简体中文（默认）和英文，可在「设置」标签的 **界面语言** 中切换；Android 13 及以上也可在系统的
「应用语言」中设置。日志和诊断报告保持中文，便于与已有证据对照。

每次更新后首次打开，会按所选语言弹出该版本的更新内容，来源是打包进 APK 的 `CHANGELOG.md`
对应条目（不显示验证条目）；全新安装则先显示免责声明。更新页里的发行说明同样按所选语言显示。

## 连接问题反馈

在「诊断」标签点导出（有连接记录后，「连接」标签也会出现 **导出脱敏诊断报告**），检查后分享文件，同时提供复现步骤、故障时间、接收端型号/固件和屏幕提示。
意外退出后请重新打开并立即导出，不要先重装或清除数据。报告自动包含最近进程关键记录，
无需电脑或 Shizuku，不会自动上传。详见 [诊断内容、错误码与排查方式](docs/DIAGNOSTICS.md)。

`remote/debug` 诊断版在手机端告知后导出**完整、未脱敏报告**，可能包含真实设备/网络标识、
原始异常和已记录的会话信息；已配置的调试桥也会传输运行日志。standard 版及所有 release 导出继续脱敏。

## 检测并记住当前车机

在 **选择设备** 中选定已配对目标，再打开 **检测当前车机 → 开始检测（含声音）**。
向导复用正常连接流程，展示源端、发送端和输入证据，由你确认实际画面、声音与触控后保存到本机。
可选的蓝牙阶段对照只运行一次，会暂时断开目标的 HFP/A2DP 通话／音乐连接。取消或失败保留旧配置，未知结果保持未验证。
保存后按设备复用，并检查环境与能力变化，无需车型列表，不自动上传。
坐标校准与配置导入属于后续扩展，详见 [实现范围与限制](docs/RECEIVER-AUTODETECT.md)。

## 兼容兜底开关

下表中的兜底与实验开关除特别注明外默认关闭，且均无实车证据；只在遇到对应现象时打开，
然后重新连接。在「设置」标签点 **车机设置 → 显示**，找到：

| 开关 | 适用现象 | 作用 | 风险 |
| --- | --- | --- | --- |
| **兼容兜底：配对失败后尝试明文** | 老接收端每次都配对失败，且确认它只接受不加密的会话 | 已连上接收端但配对普通失败时，再试一次不加密的明文会话（`et=NONE`）；接收端返回 403 时始终不降级 | 占用接收端的重连窗口，会话仍可能被拒 |
| **兼容兜底：音频格式未声明时仍尝试** | 画面正常但总是只推视频，而车机其实能出声 | 接收端没有声明可用的媒体音频格式时，仍按 PCM 48kHz 尝试（也会使用非媒体音频档） | 无声，或开声音后不久接收端断开 |
| **兼容兜底：强制 PCM（跳过 AAC）**（默认关） | 音频卡顿或爆音，想 A/B 排查是否由接收端 AAC-LC 解码路径导致 | 创建音频流时跳过 AAC-LC，只按 PCM（type=100，48k 优先）尝试；已声明格式中没有可用 PCM 档时按协议基线 PCM 48k 尝试；下次连接起效 | 接收端只接受 AAC-LC 时会无声，或开声音后不久接收端断开 |
| **兼容兜底：车机归还主音频后重建音频流**（`compat_audio_rebuild_after_borrow`，默认关） | 通话等场景后车机归还主音频，但 CarWith 媒体恢复后车机仍无声 | 车机借用主音频并归还时，若音频发送端仍在运行，结束旧流并重新协商主音频 SETUP：新编码器、新连接/端口/密钥、RST 序号/时间戳/nonce 归零并重打首包 marker；下次车机归还主音频时生效 | 重建时有短暂停顿与音频缺口，可能仍无声或断开；无实车证据 |
| **奇瑞：连接后请车机关蓝牙**（默认关） | 排查奇瑞车机蓝牙干扰或蓝牙音频抢占问题 | 仅对奇瑞车机在会话建立后发送 `disableBluetooth`（模拟 iPhone 关闭车机蓝牙） | 不主动断开直接熄火下车时，车机可能来不及恢复蓝牙，下次上车蓝牙会保持关闭 |
| **实验：源画面尺寸不符时直接转码**（默认关） | CarWith 实际输出的 H.264 SPS 尺寸与车机流尺寸不符，且车机静默黑屏或画面比例拉伸、不发连续要关键帧请求 | 在本轮拿到合法 `/info displays[0]` 主屏几何且首个源帧 SPS 尺寸仍不符时，不等待 `forceKeyFrame` 风暴，直接启动手机端 H.264 转码 | 增加手机发热、编解码开销与耗电；下次连接起效 |
| **实验：帕萨特回主界面再进 CarPlay**（四选一，默认关；需先在主页「车型适配」选「大众」） | 帕萨特 2025（VW4211）回原车主界面后再点 CarPlay 图标只是有概率进得去 | 失败重建：拿回主屏 3 秒内车机无触控也无要帧时重建一次主屏流；失败断开：连续两次无反应就结束本轮；不重建：点图标时不重建主屏流，只重申归属并补参数集 | 均无实车证据，每次只选一个试；失败断开可能在你没碰屏时误判而断开 |
| **实验：Shizuku 静默临时 Wi-Fi（手机流量优先 / 自动）（`compat_temporary_wifi_join`，默认关）** | 手机流量优先（或自动且会话开始时 Shizuku 就绪）时，希望零弹窗加入且不把车机热点保存为系统默认网络 | 经 Shizuku UserService 创建隐藏的 `allowAutojoin=false` 临时 Wi-Fi 配置，回读验证持久化 `allowAutojoin=false`，附加仅 Wi-Fi 的保活请求，会话结束只按精确 netId 删除本服务创建的配置；非法输入在 add 前拒绝 | 实验功能，未经过实车验证；依赖 Shizuku 与 ROM 反射兼容；不可用路径回退 `cmd wifi connect-network` 或默认流程 |
| **实验：息屏不持 CPU 唤醒锁（`compat_no_session_wake_lock`，默认关）** | HyperOS 在会话持有 CPU 唤醒锁且连续熄屏约 20 分钟后，以 `UserDefined:MiResMonitor:wakelock` 结束进程（issue #301） | 保留前台服务通知与 Wi-Fi 推流锁，但会话期间不申请 `CarPlaySender:session` CPU 唤醒锁，由 CarWith 链路与网络流量唤醒 CPU；关闭时保留既有的唤醒锁基线。下次连接起效 | 仅在小米 15 上一次本地测试中连续熄屏 70 分钟未断，其他机型/ROM 及音频、触控表现仍待验证；不持锁时部分设备可能在 Doze 下阻塞协议或断连 |
| **实验：车机 Socket 显式绑定本轮网络（`compat_socket_lease`，默认关）** | 收集 VPN / 分应用代理拦截证据，或验证按轮次显式绑定网络 | 将时序服务、主音频/同步包与 keepAlive 的 UDP Socket 绑定到本轮已验证 `Network`；绑定失败只记一条稳定 `NETWORK: socket lease bind_failed ...` 诊断并回退未绑定 Socket，不改变连接成败 | 实验功能，仅通过 JVM 测试，未经过台架或实车验证；其他 Socket 仍走既有路径；下次连接起效 |
| **实验：锁屏或 Doze 下推迟 CarWith 入口（`compat_carwith_entry_retry`，默认关）** | 自动连接启动时手机锁屏或在 Doze 中，一次性 CarWith 入口被系统吞掉，七路端口一直未就绪 | 首次入口请求推迟到亮屏解锁且退出 Doze 之后，由电源广播在后台补请求一次（3 秒节流、每会话最多两次；七口就绪或首个视频到达即取消补请求） | 实验功能，仅通过 JVM 测试，未经过实车验证；若七路等待窗口内一直未解锁，本轮以 `CARWITH_ENTRY_DEFERRED` 结束；关闭（默认）时仍在首次连接失败后立即请求一次入口 |
| **实验：返回车机后拆主屏流，重进时重建（`compat_return_to_car_screen_teardown`，默认关）** | 点 CarWith 的「返回车机」后车机停在 CarPlay 最后一帧不动，而普通应答只是空的 `modesChanged` 回复 | 仅在用户主动返回（`0x10021`）时暂停主屏流并发送 AirPlay 屏幕流 TEARDOWN（type=110），保留 CarWith 链路、控制/事件通道与音频会话；再点 CarPlay 图标（`requestUI`）或车机合法归还主屏时重新执行主屏流 SETUP/RECORD，并等待新关键帧与触控。车机主动切换模式和倒车借屏保持原路径；手动「通用」预设与「不重建」屏幕策略会强制关闭 | 实验功能，尚未实车验证；车机不重新请求画面时，视频在重进或重连前保持关闭；音频/控制时序可能与默认路径不同；下次连接起效 |

没有效果请关掉。反馈问题时请说明开了哪些开关；诊断日志里会有 `COMPAT:` 行或音频兜底行。
硬件车机声明了合法显示几何时，CarWith 画面比车机流宽超过 10% 会自动在手机端转码；
手动「通用」预设会关闭这条自动路径，WinPlay/DiPlay 等软件接收端也会被排除（它们自行缩放画面）。
触摸坐标以 HID 描述符的逻辑范围为准，可能比 `displays[0]` 更宽。首次触摸时会记录
`EVENT: 触摸坐标范围 ...`，可用于核对实际使用的范围。

## 实验性 USB 有线 CarPlay

standard APK 包含既有的 root-only USB NCM/FunctionFS 台架实验，但默认关闭。在「设置 → 车机设置 → 显示」
开启「实验：USB 有线连接（需 Root）」后，主界面才显示入口。打开页面不会申请 Root；开始台架操作仍需再次确认。
关闭设置、停止或失败时都会走现有 USB 回滚路径。该功能仅为台架实验：没有真实车机 USB 角色切换证据，也不构成车型支持声明。
remote 调试桥、服务器连接和命令白名单仍只属于 `remote`。

## 工作原理

```text
当前运行路径：

小米 CarWith（当前内容源）
    → 本机鉴权后的 CarLife 通道
    → H.264、原生 PCM 与触控转换
    → 蓝牙 iAP2 + Wi-Fi / AirPlay
    → 无线 CarPlay 接收端
```

![mcarplay 架构图。小米 CarWith 通过本机 CarLife 发送音视频。mcarplay 用蓝牙 iAP2 建立接收端连接，经 Wi-Fi / AirPlay 转发音视频，并把 HID 触控回传给 CarWith。](docs/diagrams/architecture.zh-CN.svg)

目标分层架构见[上文](#愿景与架构)。在当前实现中，源虚拟显示和编码器由 CarWith 创建，
mcarplay 读取其媒体，并负责接收端发现、iAP2、AirPlay、媒体传输、显示/触控映射和诊断。

重构会把当前可用路径拆成明确边界，同时不改变接收端可见行为：

- `ConnectionSession` 负责一次用户连接的完整生命周期。
- `Attempt` 与 `AttemptScope` 负责一轮 endpoint 尝试、资源和取消。
- `AttemptRunner` 执行入网、发现、配对、SETUP 和推流。
- `ReceiverProfile` 与 `ReceiverCompatibility.Policy` 是当前兼容输入；目标形态再增加
  有界解析器和记忆层。
- `DisplaySurfaceReport`、尺寸协商与 HID 描述符解析是未来统一几何引擎的基础。

不变量、历史事故和阶段验收见 [docs/ARCHITECTURE-REFACTOR.md](docs/ARCHITECTURE-REFACTOR.md)。
源码分发包不包含 CarWith、CarLife、OcarPlay 或接收端 APK。

## 本地构建

需要 JDK 21、Android SDK Platform 35 和 Build Tools 35.0.0。
设置 `ANDROID_HOME`，或在不提交的 `local.properties` 中填写
`sdk.dir=/path/to/Android/sdk`。

```bash
./gradlew spotlessCheck :app:testStandardDebugUnitTest \
  :app:lintStandardDebug :app:assembleStandardDebug \
  :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.*' \
  --tests 'com.mcarplay.app.usb.*'
```

APK 路径：`app/build/outputs/apk/standard/debug/app-standard-debug.apk`。
使用 `./gradlew spotlessApply` 格式化 Kotlin 代码。执行一次 `git config core.hooksPath .githooks`，
即可在提交前本地检查。
`standard` 为常规版本，其中的有线 USB 实验默认关闭、启用后才显示入口；`remote` 另带远程调试桥等开发工具。

可选的诊断工具测试：

```bash
python3 -m venv .venv
.venv/bin/python -m pip install -r tools/requirements.txt
.venv/bin/python -m unittest discover -s tools -p 'test_*.py'
```

## Actions 自动生成 APK

工作流无需填写 GitHub 用户名或仓库地址：

| 工作流 | 触发条件 | 产物 |
| --- | --- | --- |
| **Android CI** | 分支 push、pull request 或手动运行（仅改文档时跳过） | Debug APK、SHA-256 校验文件、检查报告 |
| **Signed APK** | 推送 `v*` 标签或手动运行 | 正式签名 APK、校验文件、签名证书报告 |

**普通自动构建不需要签名 Secrets。** 上传源码后，进入
**Actions → Android CI → 成功的运行记录 → Artifacts**，下载
`mcarplay-debug-<运行编号>` 并解压安装；产物保留 14 天。
托管 runner 的 debug 证书可能随运行变化，测试 APK 更新时可能需要先卸载旧版。

如需固定签名，在仓库 **Settings → Secrets and variables → Actions** 添加：

| Secret 名称 | 内容 |
| --- | --- |
| `KEYSTORE_BASE64` | 正式 keystore 文件的 Base64 |
| `KEYSTORE_PASSWORD` | keystore 密码 |
| `KEY_ALIAS` | 签名别名 |
| `KEY_PASSWORD` | 签名密钥密码 |

生成密钥和发布标签的步骤见 [GitHub 上传与发布指南](docs/GITHUB_SETUP.md)。
正式标签如 `v0.1.0`，或测试标签如 `v0.1.0-test.1`，其基础版本须与
`app/build.gradle.kts` 的 `appVersionName` 一致；测试标签会发布为 GitHub 预发布版本。
手动运行只上传 Actions 产物。
推送标签前，在 `CHANGELOG.md` 添加对应的 `## [vX.Y.Z-test.N]`（或正式标签）版本说明；
签名工作流会提取该节作为 Release 正文。
缺少 Secrets 时正式签名工作流明确失败，不会退回 debug 证书。后续更新应始终使用同一私钥。

本地正式签名：复制 `keystore.properties.example` 为 `keystore.properties`，
填写自己的配置后运行：

```bash
./gradlew -Pmcarplay.requireReleaseSigning=true :app:assembleStandardRelease
```

## 目录说明

- `app/src/main/java/com/mcarplay/app/`：CarLife 桥接、CarPlay 传输、媒体和界面。
- `app/src/test/java/`：协议、密码学、音频和生命周期的 JUnit 测试。
- `tools/`：诊断探针、Python 测试、上传目录整理脚本。
- `docs/`：设备记录、接收端兼容、自动连接、架构与发布配置。
- [IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md)：当前基线、已实施证据和历史里程碑。
- [docs/ARCHITECTURE-REFACTOR.md](docs/ARCHITECTURE-REFACTOR.md)：R/C 架构契约、不变量和阶段门槛。
- [docs/RECEIVER-COMPATIBILITY.md](docs/RECEIVER-COMPATIBILITY.md)：当前接收端策略矩阵和证据边界。
- [docs/VEHICLE-COVERAGE.md](docs/VEHICLE-COVERAGE.md)：按协议指纹跟踪车型/接收端证据。
- [docs/AUTO-CONNECT.md](docs/AUTO-CONNECT.md)：锁屏上车自动连接行为与验收方法。
- [AGENTS.md](AGENTS.md)：贡献规范及常用命令。

运行 `python3 tools/prepare_upload.py` 可在 `dist/` 下生成源码上传目录和 ZIP，
排除本机 SDK 配置、签名文件、缓存、日志、抓包和参考 APK。
使用 GitHub 网页上传时，需一并上传 `.github/` 和根目录的点文件。

## Star 趋势

<a href="https://www.star-history.com/#wangxso/mcarplay&Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=wangxso/mcarplay&type=Date&theme=dark" />
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=wangxso/mcarplay&type=Date" />
    <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=wangxso/mcarplay&type=Date" />
  </picture>
</a>

## 开源致谢

mcarplay 基于 shaonialife 及贡献者的
[CarDeck](https://github.com/shaonialife/cardeck) 继续开发，原 MIT 版权声明保留在
[LICENSE](LICENSE) 和 [NOTICE](NOTICE) 中。感谢
[DiPlay](https://github.com/shihabal3amri/DiPlay) 与
[xcertplay](https://github.com/shilapi/xcertplay) 提供接收端研究和测试环境；
这些是独立项目，适用各自许可证。

同时感谢本仓库用到的开源库与开发工具：

| 项目 | 用途 | 许可证 |
| --- | --- | --- |
| [AndroidX](https://developer.android.com/jetpack/androidx) | Core、AppCompat、RecyclerView、ViewPager2 | Apache-2.0 |
| [Kotlin](https://github.com/JetBrains/kotlin) | 开发语言及标准库 | Apache-2.0 |
| [Bouncy Castle](https://github.com/bcgit/bc-java) | 配对和传输密码学 | Bouncy Castle license |
| [JmDNS](https://github.com/jmdns/jmdns) | DNS-SD 服务发现 | Apache-2.0 |
| [SLF4J](https://www.slf4j.org/) | 日志 API 和空实现 | MIT |
| [Shizuku API](https://github.com/RikkaApps/Shizuku-API) | 按需读取蓝牙身份及 shell 辅助功能 | MIT |
| [JUnit 4](https://github.com/junit-team/junit4) | JVM 测试 | EPL-1.0 |
| [JSON-java](https://github.com/stleary/JSON-java) | 本地测试 JSON 实现 | 公有领域 |
| [cryptography](https://github.com/pyca/cryptography) | Python 诊断工具 | Apache-2.0 OR BSD-3-Clause |
| [Gradle](https://github.com/gradle/gradle)、[Spotless](https://github.com/diffplug/spotless)、[ktlint](https://github.com/pinterest/ktlint) | 构建和格式化 | Apache-2.0 / Apache-2.0 / MIT |

依赖版本、实际打包的库与研究参考的区别及许可证文本，见
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 许可与使用说明

源码按 [MIT](LICENSE) 发布，同时保留上游与依赖的许可声明。
本项目是非官方实验作品，与 Apple、小米或汽车厂商无关联。
请在停车状态下配置和测试，权限、测试范围及限制见 [DISCLAIMER.md](DISCLAIMER.md)。
