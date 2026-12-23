# CarWith HUD 台架实验

更新：2026-12-17。本实验只在构建时显式传入 `-Pmcarplay.carWithRouteGuidance=true` 才启用；默认构建为 `false`。关闭时不会构造 CarLife HUD 解析器、不会注册第三路导航监听，也不会发送 CarWith 模块查询、能力确认或导航订阅/更新。它不影响自绘 UI、CarWith 自检、有线试验或已有的通知/高德广播导航路径。

本功能只接正式 **CarWith** 无线 CarPlay 会话。无需高德 API Key、不读取通知或地图截图、不生成模拟路线，也不把 CarWith 主屏视频当作 HUD 证据。

## 收敛后的链路

- `CarLifeSession` 在视频进入 `VIDEO_RUNNING` 后查询 CarLife 导航模块 0（`0x18043`）。只有收到成功的 `0x10044` 能力确认才发送订阅（`0x18045`）；未确认、畸形或重复确认都不会打开订阅。
- `CarLifeHudSource` 只解析同一已认证、已加密会话的 `NEXT_TURN`（`0x10030`）。它只读取动作、转向类型和字段 5 的“距下一步”距离，不保存道路名、图标、坐标、预计到达时间或目的地。
- 转向类型先转换为 #235 的统一 `iap2/ManeuverType`，再经 `media/CarLifeHudState` 交给 `session/MediaNavigationBridge`。高德广播/通知仍是第二路 Android 导航来源；CarWith 直接来源存在时优先，清空后立即回退到 Android 导航快照或 `null`。
- CarWith 来源存在期间，`MediaNavigationBridge` 每 4 秒调用 `MediaNavigationTarget.refreshRouteGuidance()`；#235 `RouteGuidanceSession.onGuidanceRefresh()` 仅在已订阅且有当前引导时强制重发完整快照（0x5201/0x5202，有车道时含 0x5204）。清空为 `null`、取消导航或停止订阅后不再刷新；空闲 `NO_ROUTE_SET` 不补发。
- 导航最终只走既有的 `AirPlayClient.updateRouteGuidance` → `VirtualIap2Link` → `iap2/RouteGuidanceSession` / `RouteGuidanceCodec`。本收敛不保留第二套 iAP2 导航下发器，也不单独编码 `0x5201/0x5202/0x5204`。
- 收到停止/隐藏动作、无效数据、无法映射的转向（例如没有左右方向的掉头）、DATA 通道断开或会话停止时，CarWith 来源会清空。新一轮正式 CarLife 租约建立或上一轮释放时也会清空，避免旧箭头跨会话残留。

## 台架测试（停车）

1. 使用同签名测试 APK，并确认构建参数包含 `-Pmcarplay.carWithRouteGuidance=true`。将 mcarplay 画面来源选为 **CarWith**。在运行 WinPlay 的电脑上退出旧接收进程，启用 HUD Bench 的「启用 iAP2 导航实收」，打开「模拟 HUD」并切到实收，不播放本地演示。启用后重新连接。
2. 在 CarWith 的高德上开始一段停车可操作的真实导航，选无敏感位置的路线。优先让下一步是左转或右转；比较中控显示的箭头和**距下一步**距离。不要把距离和预计到达时间当成下一步指令。当前版没有经过实测的 U 形掉头方向，遇到这种指令故意留空。
3. 停车保持同一转向至少两分钟，确认 HUD 不会因没有新距离而变空。这是本版的必测项：自 2026-12-17 起 CarWith 来源存在时每 4 秒经 #235 补发当前快照，但接收端是否接受重复快照、是否仍会过期尚未验证；若接收端仍会过期未变化的导航状态，必须在台架记录中判失败，不能按通过处理。取消导航，检查 HUD 清空；再开始一次并断开连接，检查旧箭头不残留。没有地图导航数据时显示空态是正确结果。
4. 若一直空白，导出 mcarplay 脱敏报告以及 WinPlay 当次连接日志。按以下顺序核对：网络 iAP2 `0x5200` 已订阅组件 → CarWith 模块能力确认并订阅 → 网络 iAP2 发送 `0x5202`、`0x5201`。日志出现发送调用不代表 HUD 已显示。

## 技术边界

- CarLife 视频进入运行状态后才查询模块 0；只有成功的 `0x10044` 才订阅。复用本应用已认证并启用加密的 CMD / DATA 通道；解析上限和字段范围在 `CarLifeHudSourceTest` 中覆盖。
- 每条网络 iAP2 链路独立确认对端能力和带组件号的订阅。需完成本轮认证和 AirPlay RECORD；无订阅不发送。新方向先发送 `0x5202` 再发送 `0x5201`，取消使用 `0x5201` 的空闲状态。这些帧的排序、组件隔离和清空由 #235 的 `RouteGuidanceSession` 与 `RouteGuidanceCodec` 负责。
- 2026-12-17 起在 #235 层增加显式快照刷新（4 秒周期，仅 CarWith 来源存在时生效），用于覆盖“同一转向保持两分钟”的接收端过期风险；不新增第二套发布器。该刷新是否被目标 HUD 接受、是否仍会被接收端提前清空，仍需台架/实车验证，不是已证明的保证。
- 没有车速、车道线、仪表视频、蓝牙 iAP2 转向发送或指定车型例外。CarWith 的结构化导航来源按模块能力启用，不按车机品牌/型号放行。
- 参考公开协议行为：[HyperCar CarLife 结构化导航说明](https://github.com/fw867/hypercar/blob/main/docs/NAVIGATION.md#carlife-结构化来源) 及本项目原有 WinPlay HUD 台架的消息字段。实现独立编写，不引入第三方项目代码或依赖。历史样本见本仓库 [CarWith 入口调查](CARWITH-ENTRY-FINDINGS.md) 中的 issue #62 对照。
- WinPlay 实收通过只代表台架通过。真车是否订阅、在哪块屏幕显示及具体显示结果，须另行记录，不作为此次 APK 的已验证功能。

## 历史台架证据（#227 前置实现，不是本收敛版复测）

2026-12-04 曾在与 #227 对应的 `0.1.7.57` 前置实现上做过一次 WinPlay HUD Bench 台架复测：

- 小米 15，Android 17 / HyperOS `OS4.0.4.0.XOCCNXM`，CarWith `4.0.23-20261016`，小米 CarLife `8.8.5`；接收端为 WinPlay HUD Bench，无线 CarPlay，HUD 切为 iAP2 实收（非本地演示）。接收端具体构建号未从运行中的电脑读取。
- 在 CarWith 高德开启真实导航；用户确认复测通过，截图显示中控和 HUD 的右前方箭头、237 米一致。同期手机日志观察到 `0x5202` / `0x5201` 约每 4 秒继续送入链路，其截取窗口超过 2 分钟，未重现旧版约 15 秒发出 inactive 的问题。
- 脱敏发送摘要，仅保留相对时间和消息类型：`t+0 s: 0x5201 31B ok=true`；`t+128 s: 0x5202 23B ok=true, 0x5201 31B ok=true`。`ok=true` 仅指进入手机发送链路；HUD 显示由截图和用户复测另证。原图含路线位置，不入库。
- 本轮只验证导航画面和 HUD，未专项复测音频、触控或实体车机。停止清空、旧会话隔离及无订阅不发送由单元测试覆盖。

该历史证据属于 #227 的另一套发布器的台架路径，**不能替代本收敛版在设备上的复测**。本收敛版删除了重复发布器并改走 #235，`CarLifeHudSource` 的模块查询、订阅、#235 快照合并和失效回退目前只有离线测试证据。

## 2026-12-17 周期快照刷新（仅离线，未实车）

- `RouteGuidanceSession.onGuidanceRefresh()` 复用 `emitSnapshotForTargets(..., fullSnapshot = true)`，只在已订阅组件且 `currentGuidance != null` 时重发；`VirtualIap2Link.refreshRouteGuidance()` 与 `AirPlayClient`/`MediaNavigationTarget` 增设刷新入口。
- `MediaNavigationBridge` 仅在 `enableCarLifeHud=true`（`-Pmcarplay.carWithRouteGuidance=true`）时创建周期调度器（4 秒固定延迟），且 `CarLifeHudState.current != null` 才调用刷新；`detach()` 关闭调度器，清空/取消后保持静默。
- `RouteGuidanceCodecTest`、`VirtualIap2LinkTest`、`MediaNavigationBridgeTest` 覆盖未订阅不刷新、空闲不刷新、快照字节一致、清空/停止订阅后停止刷新与调度器退出。
- 证据边界：只有 JVM 测试；未做 WinPlay HUD Bench 或实车复测，不能据此判定仪表不会自动清空或已支持 CarWith 导航。

## 2026-12-07 验证边界

默认构建与显式 `-Pmcarplay.carWithRouteGuidance=true` 构建均已跑完整本地门禁：

```text
./gradlew spotlessCheck :app:testStandardDebugUnitTest :app:lintStandardDebug \
  :app:assembleStandardDebug :app:testRemoteDebugUnitTest \
  --tests 'com.mcarplay.app.bridge.*' --tests 'com.mcarplay.app.usb.*'
```

- 默认配置：standard 单测 2483 个、remote 过滤单测 114 个，均 0 失败 / 0 跳过；Spotless、`lintStandardDebug`、`assembleStandardDebug` 通过。
- `-Pmcarplay.carWithRouteGuidance=true`：同样 2483 + 114 个单测，0 失败 / 0 跳过；Spotless、lint 和 APK 构建通过。

离线验证证明本次代码路径编译、单元测试和架构约束成立，不证明任何真实车机、仪表或 HUD 已显示导航。
