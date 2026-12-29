# Changelog

Release notes are listed newest first. English is followed by Simplified Chinese.
Test releases are experimental and do not establish real-vehicle compatibility.

## [v0.1.10] - 2026-12-30

### English

- **Reconnecting to car Wi-Fi.** When Android is already on the verified car hotspot, phone-data mode can request a separate local connection immediately. This also applies when Auto chooses phone data. The app keeps your saved hotspot and gives a clearer hint if it cannot bind the local connection.
- **Network loss during discovery.** Losing Wi-Fi ends the current attempt. If you start manually with “Always car Wi-Fi”, you can enable **Experimental · Retry discovery when car Wi-Fi returns** in Display settings. Android has up to four seconds to reconnect to the same verified access point. The app can then retry discovery once. This option is off by default.
- **Connection and playback.** Includes stale pairing recovery, CarWith startup and command handling fixes, cleaner audio after gaps, and more reliable handling of temporary Wi-Fi entries, navigation updates and screen dimming.
- **Validation.** 3,840 standard JVM tests, 121 filtered remote tests and 140 Python tests passed, along with Spotless, Android lint and the standard debug build. Full bench testing and real-vehicle verification of the two reconnection changes are pending.

### 简体中文

- **预连车机热点后重连。** 手机已连到核验过的车机热点时，手机流量优先可直接申请应用专属连接。自动模式选中手机流量时也适用。保留原有热点记录，专属连接绑定失败时给出更准确的提示。
- **发现车机时掉线。** 旧连接仍会结束。选择「始终系统 WLAN」并手动连接时，可在显示设置中开启「实验 · 车机热点恢复后重新发现」。若系统在 4 秒内重新连到同一接入点并通过核验，应用可重新发现一次。默认关闭。
- **连接与播放。** 改进过期配对恢复、CarWith 启动和命令处理，减少音频间断后的杂音，修正临时网络清理、导航刷新和屏幕调暗状态恢复。
- **验证。** 标准版 JVM 3,840 项、远程版筛选测试 121 项、Python 工具测试 140 项通过。Spotless、Android lint 和标准调试包构建通过。本版全量台架测试及两项重连实车复测待完成。

[v0.1.8...v0.1.10](https://github.com/wangxso/mcarplay/compare/v0.1.8...v0.1.10)

## [v0.1.10-test.1] - 2026-12-23

> Test prerelease for the post-test.5 integration train: stale AirPlay pairing recovery, Cadillac XT5 and Toyota
> Frontlander 2024 compatibility, phone-priority hotspot cleanup, CarWith entry retry, audio and build experiments,
> unified internet routing, SocketLease Stage B and the receiver evidence base. Real-vehicle L3 validation is pending.

### English
- **Stale AirPlay pairing recovery (#246):** when a saved pairing identifier changes but the receiver still verifies against the saved public key, the app re-registers once on the new TCP connection and replaces the record only after a fresh `pair-verify`; if the receiver key was replaced, a confirmed reset limited to that receiver is offered. Timeline diagnostics keep the concrete `HOMEKIT_PAIRING(identity_mismatch)` cause, and the virtual AirPlay bench validates `SETUP → /info → RECORD` plus next-connection reuse.
- **Cadillac XT5 CarWith improvements (#303):** ports the contributed XT5 fixes for wireless CarWith reconnection, touch ownership and nested HID reports, 48 kHz PCM audio preference, media catalog and queue updates, adjacent track switching, steering-wheel media keys and the `VOICE_MIC=1` pickup preference (the actual source still depends on CarWith settings). Compatibility rules stay scoped to verified XT5 evidence and its owner retest boundaries; this does not establish support for other vehicles.
- **Toyota Frontlander 2024 preset (#317):** adds the manual `FENGLANDA_2024` vehicle preset (first-time contributor heisenberggit) and a default-off long-hotspot-name WPA3-SAE policy so `Smartphone_connect_*` hotspots reported as `security=2` join with WPA3; the three-state internet policy is unchanged.
- **Phone-priority hotspot cleanup (#318, issue #312):** in sessions whose frozen effective mode is PHONE, the local-only suggestion path no longer adopts an already-saved same-name hotspot, all persistent-MAC suggestions submitted by the app are cleared at session end with retry on failure, and `connect-network` fallback cleanup uses a pre-command `list-networks` diff baseline. The home screen explains a saved system hotspot and links to WLAN settings; the app does not delete user-saved networks.
- **CarWith entry retry after unlock or Doze exit (#309, issue #251):** a pure retry policy defers the CarWith entry request while locked or in Doze and re-sends once after screen-on, unlock or Doze exit, with per-session and 3-second throttling plus cancellation on session stop. Diagnostics and logbot rules add `ENTRY_DEFERRED`/`ENTRY_RETRY`.
- **Audio gap boundary fix (#320, issue #296):** discards the stale partial pre-gap PCM frame on the first silence-fill frame so resumed audio fades in from a clean frame boundary; continuous streams are unchanged.
- **Post-borrow audio rebuild and HUD refresh experiment (#306, issue #305):** adds the default-off `compat_audio_rebuild_after_borrow` switch that rebuilds the audio stream with a new SETUP after main audio is returned by the head unit, and refreshes the CarWith HUD snapshot every 4 s behind the default-off `mcarplay.carWithRouteGuidance` build flag.
- **Default-off no-wakelock experiment and keep-on dim overlay (#304, issue #301):** adds `compat_no_session_wake_lock` so enabling it skips the session CPU wake lock while keeping the foreground service and Wi-Fi streaming locks, and activates the existing keep-screen-on dim overlay during sessions. Default behavior is unchanged.
- **Unified internet route selection (#307, issue #293):** update checks, the dashboard weather card and the remote debug bridge now share `net/InternetRoute` candidate snapshots, selection and failover monitoring instead of three separate implementations; captive-portal skipping, projection Wi-Fi bypass and frozen preference semantics are covered by shared tests.
- **SocketLease Stage B (#310, issue #292, default off):** wires the socket lease into the timing server, audio sender and AirPlay UDP keepalive sockets behind `compat_socket_lease`, with attempt-scoped verified network handles, VPN diagnostics and fallback to unbound sockets on bind failure. Control/event sockets and video remain on the existing path.
- **Traceable receiver evidence knowledge base (#308, issue #208):** documentation-only update of `docs/VEHICLE-COVERAGE.md`, `docs/RECEIVER-COMPATIBILITY.md` and `docs/CARWITH-ENTRY-FINDINGS.md` with 30 receiver samples / 40 `EV-*` records, structured index keys, query/redaction/self-check steps and explicit counterexample/expired/missing ledgers; L1/L2 and bench evidence is not marked as vehicle pass.
- **Validation:** standard JVM 3,435/3,435, filtered remote 121/121 and Python tools 140/140; `spotlessCheck`, `lintStandardDebug` and `assembleStandardDebug` passed. Real-vehicle L3 validation remains pending per receiver and firmware; contributor and owner retests are recorded separately.

### 简体中文
- **AirPlay 陈旧配对恢复（#246）：** 保存的配对标识变化但接收端仍能用旧公钥通过签名验证时，在新 TCP 连接上重新注册一次，并在新的 `pair-verify` 完成后才替换记录；接收端公钥被替换时，提供仅针对该接收端的确认清除。时间线保留 `HOMEKIT_PAIRING(identity_mismatch)` 等具体原因，虚拟 AirPlay 台架覆盖 `SETUP → /info → RECORD` 与下次连接复用。
- **凯迪拉克 XT5 CarWith 改进（#303）：** 移植贡献的 XT5 修复，覆盖无线 CarWith 重连、主屏归属与嵌套 HID 触控、48 kHz PCM 音频优先、媒体目录与队列更新、相邻切歌、方向盘媒体键和 `VOICE_MIC=1` 拾音偏好（实际来源仍由 CarWith 设置决定）。兼容规则限定在已核验的 XT5 证据与车主复测边界内，不构成对其他车型的支持声明。
- **丰田锋兰达 2024 预设（#317）：** 新增手动 `FENGLANDA_2024` 车型预设（首次贡献者 heisenberggit）与默认关闭的长热点名 WPA3-SAE 策略，使 iAP2 `0x5703` 报告 `security=2` 的 `Smartphone_connect_*` 热点使用 WPA3 入网；三态上网策略保持不变。
- **手机优先热点残留清理（#318，issue #312）：** 冻结有效模式为 PHONE 的会话中，local-only 建议路径不再采纳系统里已保存的同名热点；会话末清除本应用提交的全部持久 MAC 建议，失败保留标记待重试；`connect-network` 兜底清理以命令前 `list-networks` 差集为基线。首页说明系统 WLAN 保存了该热点并提供「去 WLAN 设置」入口；应用不自动删除用户保存的网络。
- **解锁或退出 Doze 后重试 CarWith 入口（#309，issue #251）：** 纯策略在锁屏或 Doze 时暂缓 CarWith 入口请求，亮屏、解锁或退出 Doze 后补发一次，并带每会话上限、3 秒节流与会话停止取消。诊断与 logbot 规则新增 `ENTRY_DEFERRED`/`ENTRY_RETRY`。
- **音频断流边界修复（#320，issue #296）：** 在断流后首个补静音帧丢弃断流前不足一帧的残留 PCM，使恢复从干净帧边界淡入；连续流行为不变。
- **归还主音频后重建与 HUD 刷新实验（#306，issue #305）：** 新增默认关闭的 `compat_audio_rebuild_after_borrow` 开关，在车机归还主音频且音频流仍在运行时用新的 SETUP 重建音频流；另在默认关闭的 `mcarplay.carWithRouteGuidance` 构建开关后每 4 秒刷新车机 HUD 快照。
- **默认关闭的息屏不持 CPU 唤醒锁实验与常亮暗幕（#304，issue #301）：** 新增 `compat_no_session_wake_lock`，开启后不申请会话 CPU 唤醒锁，仅保留前台服务与 Wi-Fi 推流锁；同时启用会话期间既有的常亮暗幕遮罩。默认行为不变。
- **统一外网路由选择（#307，issue #293）：** 更新检查、桌面天气卡片与 remote 调试桥统一共享 `net/InternetRoute` 候选快照、选择器与故障切换监视，替代三套独立实现；跳过 captive portal、绕开投影 Wi-Fi 与冻结偏好语义由共享测试覆盖。
- **SocketLease Stage B（#310，issue #292，默认关闭）：** 通过 `compat_socket_lease` 将 Socket 租约接入 timing 服务、音频发送端与 AirPlay UDP 保活 Socket，按 attempt 解析已核验网络句柄，包含 VPN 诊断与绑定失败时回退未绑定 Socket；控制/事件 Socket 与视频保持既有路径。
- **可追溯接收端证据知识库（#308，issue #208）：** 仅文档更新 `docs/VEHICLE-COVERAGE.md`、`docs/RECEIVER-COMPATIBILITY.md` 与 `docs/CARWITH-ENTRY-FINDINGS.md`，扩展到 30 个接收端样本 / 40 条 `EV-*` 记录，并加入结构化索引键、查询/脱敏/自检步骤与反例/过期/缺项台账；L1/L2 与台架证据不标记为实车通过。
- **验证：** standard JVM 3,435/3,435，过滤后的 remote 121/121，Python 工具 140/140；`spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug` 通过。实车 L3 仍需按接收端/固件验证；贡献者与车主复测另行记录。

完整变更： [v0.1.9-test.5...v0.1.10-test.1](https://github.com/wangxso/mcarplay/compare/v0.1.9-test.5...v0.1.10-test.1)

## [v0.1.9-test.5] - 2026-12-17

> Test prerelease for the post-test.4 fixes and experiments: Wi-Fi join lock/preemption fix, audio gap/sync
> improvements, default-off Shizuku temporary silent Wi-Fi join with a 3-state internet selector, deferred
> dirty-session recovery and removal of the ORA 03 special cases. Real-vehicle L3 validation is still required
> per receiver and firmware.

### English
- **Wi-Fi join lock contention fix (#287):** cached-credential recovery and the `0x5703` join no longer hold `wifiBindLock` across the 12-second persistent-MAC suggestion wait. Join rounds carry a generation/cancellation token, so a new round, invitation or confirmed system-Wi-Fi switch preempts old waits immediately, stale dialogs/actions are rejected, and a successful external side effect still keeps its cleanup ownership. Hidden SSID, no-location specifier, no-Shizuku manual guidance and phone-data-first paths are preserved.
- **Audio gaps, pops and diagnostics (#296):** silence-filled gaps use a 5 ms adaptive fade-out/fade-in at real↔silence boundaries (PCM and AAC paths) to avoid clicks; periodic audio logs now report clipping samples, silence segments, fade transitions and the maximum boundary jump. Repeated `controlPort` sync-packet refusals are detected as a degraded state with a single clear diagnostic and progressive 1/2/5/10/30 s backoff instead of per-second false recovery logs. Added a default-off compatibility switch **Force PCM (skip AAC)** for A/B testing receivers whose AAC path is suspected, preferring PCM 48 kHz and falling back to baseline PCM 48 kHz when only AAC is declared.
- **Shizuku temporary silent Wi-Fi join and 3-state internet mode (experimental, default off) (#298):** the new `compat_temporary_wifi_join` switch uses Shizuku's privileged Wi-Fi configuration (`allowAutojoin=false`, verified persisted value, owned `netId` cleanup, keep-alive request) to join the car hotspot silently while another Wi-Fi is connected. The internet preference now has `PHONE` (default), `AUTO` (opt-in; frozen at session start from Shizuku readiness) and `CAR`; weather and status hints follow the session-frozen effective policy. The switch and snapshot are frozen per session and cleared with generation protection.
- **Deferred dirty-session recovery (#299):** if the app was force-killed mid-session and car Wi-Fi returns only after the app restarts, the saved receiver identity/key is verified and one TEARDOWN is sent before a new pairing. The address check handles scoped IPv6 forms and an in-flight recovery cancelled by a new connection is handed to the deferred path.
- **Removed ORA 03 special handling (#300):** retired the early direct-discovery path and the `OEM MODEL / 0.0.1` identity restart warning for ORA 03 after generic-flow retesting; other receivers keep the same behavior.
- **Protocol and networking fixes:** stop sending iAP2 `0x4E0E` before the `0x5702` Wi-Fi request (G0 fix, restores the reference order after the Wi-Fi exchange); route update-check HTTP requests around projection Wi-Fi; add Android 14+ local-only Wi-Fi failure diagnostics; add the default-off `SocketLease` Stage A foundation (not wired) and retire the legacy `SessionShadow` dual-run code path while closing public mutable session fields (behavior-preserving).
- **Validation:** standard JVM 3,309/3,309, filtered remote 115/115 and Python tools 136/136; `spotlessCheck`, `lintStandardDebug` and `assembleStandardDebug` passed. WinPlay L2 checks and contributor real-car retests for specific fixes are recorded separately; this candidate still requires per-receiver L3 validation.

### 简体中文
- **Wi-Fi 入网锁等待修复（#287）：** 缓存凭据恢复与 `0x5703` 入网不再在持有 `wifiBindLock` 时做 12 秒持久 MAC 建议等待。入网轮次带代次与取消令牌，新轮次、新邀请或用户确认切换 Wi-Fi 会立即抢占旧等待；过期弹窗/回调不再执行动作，已经成功的外部副作用仍保留清理责任。隐藏 SSID、无位置权限 specifier、无 Shizuku 手动引导与手机流量优先路径保持不变。
- **音频断流、爆音与诊断（#296）：** 补静音边界加入 5ms 自适应淡出/淡入（PCM 与 AAC 通路），消除交界爆音；周期日志新增削波样本、补静音段数、淡入/淡出次数与静音边界最大跳变。同步包对 `controlPort` 的持续拒绝会识别为降级状态，只记录一次明确诊断并按 1/2/5/10/30 秒渐进退避，不再每秒误报恢复。新增默认关闭的兼容开关**强制 PCM（跳过 AAC）**，用于 A/B 验证，优先 PCM 48 kHz，仅声明 AAC 时回退基线 PCM 48 kHz。
- **Shizuku 临时静默入网与三态网络偏好（实验，默认关闭）（#298）：** 新开关 `compat_temporary_wifi_join` 通过 Shizuku 特权 Wi-Fi 配置（`allowAutojoin=false` 并回读校验、自有 `netId` 精确清理、保活请求）在已连其他 Wi-Fi 时静默加入车机热点。上网偏好升级为 `PHONE`（默认）、`AUTO`（主动选择；会话开始按 Shizuku 就绪冻结解析）和 `CAR`；天气与状态提示按会话冻结后的有效模式处理。开关与快照随会话冻结，并带代次保护清除。
- **延迟清理强退旧会话（#299）：** 投屏时强退应用、重启后车机 Wi-Fi 才恢复时，在新配对前验证已保存的接收端身份/公钥并补发一次 TEARDOWN。地址匹配支持带 scope 的 IPv6 形式；后台清理在途时被新连接取消，也会把未确认记录交给延迟路径。
- **移除欧拉 03 专用处理（#300）：** 经通用流程复测后移除欧拉 03 的提前直连与 `OEM MODEL / 0.0.1` 异常提示，其他接收端行为不变。
- **协议与网络修复：** 不再在 `0x5702` 前抢发 iAP2 `0x4E0E`（G0 修复，恢复 Wi-Fi 交换后的参考顺序）；更新检查 HTTP 绕过投屏 Wi-Fi；增加 Android 14+ local-only Wi-Fi 失败诊断；新增默认关闭、未接线的 `SocketLease` Stage A 基础与行为保持的 `SessionShadow` 双跑退役/公开可变字段收口。
- **验证：** standard JVM 3,309/3,309，过滤后的 remote 115/115，Python 工具 136/136；`spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug` 通过。WinPlay L2 与贡献者在特定修复上的实车复测另行记录；本候选仍需按接收端/固件完成 L3 验证。

完整变更： [v0.1.9-test.4...v0.1.9-test.5](https://github.com/wangxso/mcarplay/compare/v0.1.9-test.4...v0.1.9-test.5)

## [v0.1.9-test.4] - 2026-12-14

> Test prerelease for the C3/C4 architecture train and the Android 13+ Wi-Fi regression fix. Most policy changes are
> behavior-neutral or default-off; real-vehicle L3 validation is still pending.

### English
- **Wi-Fi regression fix (Android 13+):** `NEARBY_WIFI_DEVICES` remains the essential connection permission. Precise location is now optional and only enables persistent-MAC `WifiNetworkSuggestion`; without it the app skips suggestion mode and uses the `WifiNetworkSpecifier` path that worked in v0.1.9-test.1. An accepted-but-timed-out suggestion now falls through to the manual/specifier flow instead of a bare 12-second failure, and the no-Shizuku manual switch works in both internet modes.
- **Frozen compatibility policy (C3-2):** resolves and freezes an immutable `ResolvedPolicy` at iAP2 identification, verified endpoint update and AirPlay `/info`; consumers read the snapshot, while the legacy entry remains for rollback. Observable behavior is unchanged.
- **Instance-scoped compatibility memory (C3-3, default off):** explicit namespace for strong receiver identity + firmware + channel + policy item, 30-day TTL, schema/firmware invalidation, probe budget, manual reset and Bluetooth/tunnel isolation. The first slice is tunnel MFi behind `compat_memory_tunnel_mfi` (default off).
- **HEVC offer constrained to local capability (C3-4V):** all local video paths emit H.264 only, so the SETUP `features` no longer offers `hevc` regardless of receiver declaration or preset; H.264 negotiation, geometry and touch are unchanged.
- **No unimplemented mainBuffered offer (C3-4A):** the app has no type-103 sender, so the initial SETUP no longer advertises `mainBuffered`; type 100/102 audio, video-only, dynamic audio enable, music and navigation prompts remain.
- **Stream geometry + HID experiment (C4-3, default off):** one effective `DisplayGeometry` snapshot can drive both screen negotiation and HID inverse mapping, switched as a pair; default off, and missing/ambiguous metadata stays on the baseline. Dashboard DPI and projection resolution are unchanged.
- **Validation:** standard JVM 3,137/3,137, filtered remote 115/115 and Python tools 124/124; `spotlessCheck`, debug/release lint and assemble passed. L3 is still pending for the Wi-Fi fix, HEVC/mainBuffered wire changes, instance memory and the geometry/HID experiment.

### 简体中文
- **Android 13+ Wi-Fi 回归修复：** `NEARBY_WIFI_DEVICES` 仍是连接必需权限；精确位置改为可选增强，只用于持久 MAC 的 `WifiNetworkSuggestion`。没有精确位置时应用跳过 suggestion，回退到 v0.1.9-test.1 可用的 `WifiNetworkSpecifier` 路径。suggestion 被接受但 12 秒未关联时转入 specifier/手动流程，不再直接失败；无 Shizuku 的手动切换在两种上网模式下都可用。
- **冻结兼容策略（C3-2）：** 在 iAP2 识别、已核验端点更新和 AirPlay `/info` 边界解析并冻结不可变 `ResolvedPolicy`；消费者读取快照，旧入口保留用于回滚。可观察行为不变。
- **稳定实例级兼容记忆（C3-3，默认关闭）：** 显式命名空间 = 强身份 + 固件 + 通道 + 策略项；30 天 TTL、schema/固件失效、探测预算、手动重置、蓝牙/隧道隔离。首个切片为隧道 MFi，开关 `compat_memory_tunnel_mfi` 默认关闭。
- **HEVC 提议按本端能力收敛（C3-4V）：** 本端所有视频路径只输出 H.264，因此 SETUP `features` 不再提议 `hevc`，不受接收端声明或预设影响；H.264 协商、几何和触控不变。
- **不再提议未实现的 mainBuffered（C3-4A）：** 本端没有 type-103 发送端，初始 SETUP 不再声明 `mainBuffered`；type 100/102 音频、仅视频、动态补启、音乐和导航提示保持不变。
- **流几何 + HID 实验（C4-3，默认关闭）：** 同一份生效 `DisplayGeometry` 快照可同时驱动屏幕协商与 HID 逆映射，并按一对切换；默认关闭，缺失/歧义元数据保持基线。仪表盘 DPI 与投影分辨率不变。
- **验证：** standard JVM 3,137/3,137，过滤后的 remote 115/115，Python 工具 124/124；`spotlessCheck`、debug/release lint 与 assemble 均通过。Wi-Fi 修复、HEVC/mainBuffered 线上提议、实例记忆和几何/HID 实验的 L3 仍未做。

完整变更： [v0.1.9-test.3...v0.1.9-test.4](https://github.com/wangxso/mcarplay/compare/v0.1.9-test.3...v0.1.9-test.4)

## [v0.1.9-test.3] - 2026-12-13

> Test prerelease for the Wi-Fi join fixes and the Gitee Go publishing move. It adds a confirmed switch to the car hotspot when another Wi-Fi is connected, hidden-SSID suggestions, and manual guidance for users without Shizuku.

### English
- **Wi-Fi join when another Wi-Fi is connected:** in phone-data mode Android does not leave a validated Wi-Fi for the untrusted car-hotspot suggestion, so the join timed out. After the normal attempt, the app reads the current SSID via Shizuku and offers to switch the system Wi-Fi to the car hotspot with `cmd wifi connect-network`, then retries. The switch requires user confirmation and the app cleans up the network it created at session end. Without Shizuku, a dedicated dialog opens Wi-Fi settings and explains how to disconnect the current Wi-Fi or join the car hotspot manually.
- **Hidden car hotspots:** persistent-MAC suggestions and app-private `WifiNetworkSpecifier` requests now mark the car hotspot as hidden, matching common CarPlay accessory hotspots.
- **Gitee publishing:** the signed release workflow publishes only to GitHub. The Gitee release is produced by the Gitee Go pipeline `.workflow/release-pipeline.yml`, which downloads the signed GitHub assets, verifies the APK SHA-256, generates notes from `CHANGELOG.md` and creates or updates the matching Gitee release. Android build and signing stay in GitHub Actions.
- **Validation:** standard JVM 3,052/3,052, filtered remote 115/115 and Python tools 123/123; `spotlessCheck`, `lintStandardDebug`, `assembleStandardDebug`, `lintStandardRelease` and `assembleStandardRelease` passed.

### 简体中文
- **已连其他 Wi-Fi 时的入网：** 手机流量优先模式下，Android 不会为 untrusted 的车机热点建议离开已 validated 的 Wi-Fi，入网会超时。现在正常入网失败后，应用会通过 Shizuku 读取当前 SSID，提示用户确认后执行 `cmd wifi connect-network` 把系统 Wi-Fi 切到车机热点并重试；会话结束时清理应用创建的网络。没有 Shizuku 时会弹出专门提示，引导用户到 WLAN 设置断开当前 Wi-Fi 或手动加入车机热点。
- **隐藏车机热点：** 持久 MAC 建议和应用专属 `WifiNetworkSpecifier` 都会把车机热点按隐藏 SSID 处理，匹配常见的 CarPlay 配件热点。
- **Gitee 发布：** 签名发行工作流只发布到 GitHub；Gitee release 由 Gitee Go 流水线 `.workflow/release-pipeline.yml` 生成，下载 GitHub 上的签名资产、校验 APK SHA-256、从 `CHANGELOG.md` 生成说明并创建或更新同标签 Gitee Release。Android 构建和签名仍只在 GitHub Actions。
- **验证：** standard JVM 3,052/3,052，过滤后的 remote 115/115，Python 工具 123/123；`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug`、`lintStandardRelease`、`assembleStandardRelease` 均通过。

完整变更： [v0.1.9-test.2...v0.1.9-test.3](https://github.com/wangxso/mcarplay/compare/v0.1.9-test.2...v0.1.9-test.3)

## [v0.1.9-test.2] - 2026-12-12

> Test prerelease for the next integration train. It adds the default-off USB wired CarPlay experiment to the standard
> flavor, the BMW iDrive 8 compatibility preset, the adaptive custom dashboard, default-on update notifications and a
> Gitee update channel with mirrored release publishing. Test releases are experimental and do not establish broader
> real-vehicle compatibility.

### English
- **Default-off USB wired CarPlay experiment (standard):** moved the existing wired UI, root gadget, usbmux/lockdown and NCM bench script into shared app sources. The standard home-screen entry stays hidden until the user enables the experiment in settings; the Activity and connector both reject launch while it is disabled, and turning it off stops an active wired session. The remote debug bridge remains remote-only. No real-vehicle USB evidence is added.
- **BMW iDrive 8 compatibility (manual preset):** adds the opt-in `BMW iDrive 8` vehicle preset. SDP slot promotion runs only for a manually selected target after an explicit per-connection confirmation and with Shizuku ready; the MGU-44 profile also claims the main screen once video is ready and reuses the Bluetooth-stage Wi-Fi configuration. Saved hotspot credentials are restored only for the selected bonded target and require a fresh Control invite. Other BMW generations, unknown receivers and Chery keep the existing path. The BMW 4 Series evidence comes from the original PR; this rebase adds no new real-vehicle validation.
- **Adaptive custom dashboard:** the custom dashboard now chooses three-pane, dual-pane (map + music) or compact map-only layout from the screen geometry, with configurable pane order, refreshed dock/app grid and wallpapers, a clock/weather/driving/spectrum center card, and per-surface buffer isolation for map and app projection. The weather card uses an approximate location (about 1 km) for Open-Meteo; no account, device identifier or precise coordinates are sent.
- **Update notifications:** enabled by default and can be turned off. The app checks the selected release channel at startup and at most once per 24 hours while the main screen is foregrounded and the connection is idle, then shows a dismissible version and release-notes dialog. Nothing is downloaded or installed automatically; manual checks remain available when notifications are off.
- **Gitee update channel:** automatic mode queries Gitee and GitHub together (Gitee up to six seconds, GitHub compared for up to six more seconds, and up to 45 seconds when Gitee is unavailable). Gitee v5 public releases and attachments are parsed anonymously; downloads are restricted to Gitee hosts and verified by package, version, SHA-256 and signing certificate. The release workflow publishes the same signed APK, `SHA256SUMS.txt`, `signing-certificate.txt` and notes to the matching Gitee release through `GITEE_TOKEN`, idempotently and fail-closed.
- **Validation:** standard JVM 3,048/3,048, filtered remote JVM 115/115 (26 bridge + 89 USB) and Python tools 121/121; `spotlessCheck`, `lintStandardDebug`, `assembleStandardDebug`, `lintStandardRelease` and `assembleStandardRelease` passed. The Gitee publisher has independent-review coverage for 200/null release lookup, missing ID re-read, mirror wait, redirect validation, digest checks and bounded retries.

### 简体中文
- **默认关闭的 USB 有线 CarPlay 实验（standard）：** 将既有有线 UI、root gadget、usbmux/lockdown 和 NCM 台架脚本移入共享应用源码。用户在设置中启用前，standard 主界面入口保持隐藏；关闭时 Activity 和连接器都会拒绝启动，关闭设置会停止正在运行的有线会话。remote 调试桥仍只属于 remote。本次不新增实车 USB 证据。
- **BMW iDrive 8 兼容（手动预设）：** 新增可选的「宝马 iDrive 8」车型预设。只有在用户手动选择目标车机、逐次确认且 Shizuku 就绪时才调整 SDP 槽位；MGU-44 画像还会在视频就绪后声明主屏，并复用蓝牙阶段的热点配置。保存的热点凭据只对选定且已配对的目标恢复，并要求本轮新鲜的 Control 邀请。其他 BMW 代际、未知接收端和奇瑞保持原路径。宝马 4 系证据来自原 PR，本次 rebase 不新增实车验收。
- **自适应自绘车机 UI：** 自绘仪表盘根据屏幕几何自动选择三栏、双栏（地图＋音乐）或紧凑单栏，支持三栏顺序配置、更新后的 Dock/应用页/壁纸、时钟/天气/驾驶/频谱中间卡片，以及地图与应用画面的独立缓冲隔离。天气卡片使用约 1 公里精度的大致位置请求 Open-Meteo，不发送账号、设备标识或精确坐标。
- **更新提示：** 默认开启，可手动关闭。应用在启动时及主界面前台、连接空闲时最多每 24 小时检查一次所选发行频道，发现新版本后显示可关闭的版本与说明弹窗；不自动下载或安装。关闭提示后仍可手动检查。
- **Gitee 更新渠道：** 自动模式同时查询 Gitee 和 GitHub（Gitee 最多六秒，GitHub 再用最多六秒比较；Gitee 不可用时 GitHub 最多 45 秒）。匿名读取 Gitee v5 公开发行与附件，下载限制在 Gitee 域名并校验包名、版本、SHA-256 与签名证书。发布工作流通过 `GITEE_TOKEN` 把同一份签名 APK、`SHA256SUMS.txt`、`signing-certificate.txt` 和说明幂等、fail-closed 地发布到同标签 Gitee Release。
- **验证：** standard JVM 3,048/3,048，过滤后的 remote JVM 115/115（26 bridge + 89 USB），Python 工具 121/121；`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug`、`lintStandardRelease`、`assembleStandardRelease` 均通过。Gitee 发布器已由独立复审覆盖 200/null 查找、缺 ID 再读、镜像等待、redirect 校验、digest 校验和有界重试。

完整变更： [v0.1.9-test.1...v0.1.9-test.2](https://github.com/wangxso/mcarplay/compare/v0.1.9-test.1...v0.1.9-test.2)

## [v0.1.9-test.1] - 2026-12-10

> Test prerelease for the G2-L3 Integration Train on candidate `0a88efaa`. It ships the S1
> projection contract (#222), the R4b-1 shadow state machine (#243) and the 2-second
> AirPlay UDP keepalive (#244). The Chery Arrizo 8 L3 passed 7/7 with the known exceptions
> below; scenarios 4/6 were additionally covered by WinPlay L2 and JVM replay. This is a
> test prerelease, not a stable, and does not establish broader vehicle compatibility.

### English
- **S1 projection contract (#222):** unified CarWith and the simulated source under one
  `ProjectionSource`/`ProjectionOutput` contract, preserved the #233 wide-screen fallback,
  #234 screen-return TEARDOWN and #235 media/navigation paths, and added the attempt-scoped
  microsecond-monotonic frame PTS allocator (shared by the initial and recovery senders).
- **R4b-1 shadow state machine (#243):** added the cross-round session shadow and event
  transition matrix used to review attempt ownership, late endpoints and stale media-ready
  events without taking over the live state.
- **UDP keepalive (#244):** aligned the AirPlay UDP keepalive to 2 seconds, leaving multiple
  send opportunities inside the receiver's 10-second watchdog window.
- **Chery Arrizo 8 L3:** 7/7 scenarios passed (cold start with audio, return/re-enter,
  immediate reconnect, Wi-Fi join cancel, same-SSID/credential reconnect, pairing/BT loss
  or late endpoint, wide/HID). Scenarios 4/6 used WinPlay `201-r4b-03/05/06/07` + `203`/`204`
  6/6 `L2_PASS` and JVM 74/74 as bench/replay evidence. Known: the Wi-Fi password change
  needed a first retry on scenario 5, ViewArea switching was not exposed on scenario 7,
  Strict still reports the known IDR/1 ms receiver artifact and feedback/clock items, and
  the bench audio roughness is being tracked separately.
- **Validation:** the dev gate passed (`spotlessCheck`, standard JVM tests, `lintStandardDebug`,
  `assembleStandardDebug`, filtered remote bridge/USB tests) plus WinPlay `npm test 407/407`,
  `bench:fixtures 15/15`, `test:bench 39/39`, the audio-host event-flow and the UI backpressure
  test; the L3 evidence is recorded in `docs/CARWITH-ENTRY-FINDINGS.md` and
  `docs/VEHICLE-COVERAGE.md#KB-2026-12-10`.

### 简体中文
- **S1 投影契约（#222）：** 将 CarWith 与模拟源统一到 `ProjectionSource`/`ProjectionOutput`
  契约，保留 #233 宽屏回退、#234 让出屏幕 TEARDOWN 与 #235 媒体/导航路径，并为帧头 PTS
  增加 attempt 级微秒单调分配器（初始与恢复 sender 共用）。
- **R4b-1 shadow 状态机（#243）：** 增加跨轮会话 shadow 与事件迁移矩阵，用于复核轮次归属、
  晚到端点与旧媒体就绪事件，不接管在线状态。
- **UDP keepalive（#244）：** AirPlay UDP keepalive 对齐到 2 秒，在接收端 10 秒看门狗窗口内
  保留多次发送机会。
- **奇瑞艾瑞泽 8 L3：** 7/7 场景通过（带音频冷启动、回原车再重进、立即重连、Wi-Fi 入网取消、
  同 SSID/凭据重连、配对断蓝牙/晚到端点、宽屏/HID）。第 4/6 场景由 WinPlay
  `201-r4b-03/05/06/07` + `203`/`204` 6/6 `L2_PASS` 与 JVM 74/74 覆盖。已知：第 5 场景改
  Wi-Fi 密码首次需重试、第 7 场景 ViewArea 未暴露、Strict 仍报告既有的 IDR/1 ms 接收端
  artifact 与 feedback/clock 项，台架音频毛刺另行跟踪。
- **验证：** dev 门禁通过（`spotlessCheck`、standard JVM 测试、`lintStandardDebug`、
  `assembleStandardDebug`、过滤后的 remote bridge/USB 测试），以及 WinPlay `npm test 407/407`、
  `bench:fixtures 15/15`、`test:bench 39/39`、audio-host event-flow 与 UI backpressure；L3 证据见
  `docs/CARWITH-ENTRY-FINDINGS.md` 与 `docs/VEHICLE-COVERAGE.md#KB-2026-12-10`。

Full changes / 完整变更: [v0.1.8...v0.1.9-test.1](https://github.com/wangxso/mcarplay/compare/v0.1.8...v0.1.9-test.1)

## [v0.1.8] - 2026-12-05

> Stable release collecting changes since `v0.1.7` from the current `dev` line and the
> `main`-only AirPlay hardening. It includes a remote-flavor wired CarPlay bench experiment;
> the standard flavor excludes its experimental entry and root USB gadget implementation.
> Existing DiPlay evidence is from an earlier smoke candidate, not this release artifact.
> One Chery Arrizo 8 pairing-reset run is recorded below; it does not establish broader vehicle,
> display, audio-output or touch compatibility. On 2026-12-05, the owner reported that the
> standard signed candidate passed real-vehicle acceptance and, after a dashboard audio review
> fix, explicitly confirmed that the exact `signed-37` candidate passed again. No per-item
> results, device model, head-unit model or firmware were supplied with either overall result.

### English
- **Session and reconnection lifecycle:** made connection attempts, event wiring, media startup and teardown ownership more explicit; hardened lock-screen auto-connect, delayed iAP2 endpoint delivery, explicit-start screen claims and reconnect recovery.
- **Reconnect troubleshooting:** when the existing automatic-reconnect circuit breaker pauses after repeated pre-video failures, the main connection screen now gives bilingual steps to remove and restore the pairing on both ends and check for a competing mcarplay, CarPlay or Bluetooth connection. The breaker and RFCOMM outbound/inbound arbitration are unchanged.
- **Cross-package Bluetooth listener lease:** the `standard` flavor has priority for a loopback mutual-exclusion lease; while it owns the lease, `remote-debug` stops its Bluetooth listener/SDP and active dialing so two installed packages cannot race for iAP2 reconnects. Acquire retries a transient busy response from a closing prior owner within the bounded handoff window.
- **Remote USBMUX shutdown:** a combined DATA+FIN segment now acknowledges the FIN at the sequence after its payload, including 32-bit sequence wrap, so macOS lockdown shutdown does not retransmit FIN.
- **iAP2 and AirPlay protocol handling:** bounded and correlated iAP2 fragment/recovery acknowledgements, delayed replies and receiver notifications; added virtual-link fault replay. Merged the AirPlay RTSP framing and H.264-only negotiation fix: control, event and `/info` parsing now use 16 KiB header and 1 MiB body limits and reject malformed or oversized `Content-Length` values.
- **Receiver and media behavior:** gated tunnel Wi-Fi requests on receiver capabilities, restored mid-session audio autoplay, separated app display density from projection geometry, relayed day/night mode, and added observe-only AirPlay liveness and display-geometry diagnostics. The dashboard music base-volume setting now remains active when dedicated map capture is unavailable or falls back to generic playback capture. Added replay and fault-injection coverage for iAP2, screen ownership and display geometry.
- **Experimental paths and documentation:** added a custom dashboard and virtual-display lifecycle work, plus the wired CarPlay bench in the `remote` flavor. The standard APK does not contain the remote-only wired activity, bridge activities or root gadget classes. Updated the iPhone iAP2 sender reference, compatibility guidance and bilingual architecture diagrams.
- **Validation:** on JDK 21, the post-rebase local gate passed: `spotlessCheck`; standard JVM tests **2,328/2,328**; `lintStandardDebug`; `assembleStandardDebug`; and filtered remote JVM tests **114/114** (25 bridge + 89 USB).
- **Device evidence and limits:** On 2026-12-05, the owner reported that the standard signed candidate passed real-vehicle acceptance. After the dashboard music-base-volume P2 fix at `8ba9931`, the owner explicitly confirmed that `signed-37` (`SHA-256 8f1a575c1188afefa69213ed2e87fd95425d33b2bd6fed95441b03028e187cfc`) passed. This release records those overall results; it does not supply per-item results or the phone, head-unit and firmware identities. PR [#199](https://github.com/wangxso/mcarplay/pull/199) records an earlier DiPlay 0.2.22 bench smoke at `f1d62a3` on a Xiaomi 17 Pro Max with a vivo Pad Air receiver: iAP2 identification/authentication, Wi-Fi join, AirPlay SETUP/RECORD, video, HID touch, teardown and reconnect. That run did not trigger the abnormal iAP2 recovery branches, and receiver-owned screen recovery still needs head-unit evidence. On 2026-12-04, a Xiaomi 17 Pro Max (`HyperOS OS4.0.4.0.XPBCNXM`, Android 17) running `0.1.8-rd-debug (1080000)` with CarWith `4.0.23-20261016 (104000023)` and Xiaomi CarLife `8.8.5 (274)` connected to a Chery Arrizo 8 receiver (`CHERY / Tiggo`, sourceVersion `320.17.7`, receiver-reported display `1920x720@30`) after an owner-confirmed remove-and-re-pair recovery. The recorded timings were 17.8 s Bluetooth, 5.8 s Wi-Fi, 7.9 s discovery, 33.6 s to first video and 34.8 s to first audio. The Wi-Fi join recorded a 5 s `WifiNetworkSpecifier` no-callback suspend; after retry, the system Wi-Fi selection dialog appeared and the network joined. That run is limited to the owner-confirmed re-pair recovery and application connection/stream-transport milestones; it is separate from the standard signed real-vehicle acceptance and is not independent confirmation of receiver decode, display quality, audible playback or touch. No broader vehicle compatibility is claimed. Issues [#149](https://github.com/wangxso/mcarplay/issues/149), [#218](https://github.com/wangxso/mcarplay/issues/218) and [#223](https://github.com/wangxso/mcarplay/issues/223) remain open.

### 简体中文
- **会话与重连生命周期：** 明确连接尝试、事件接线、媒体启动和清理的所有权；加固锁屏自动连接、迟到的 iAP2 端点、显式启动主屏接管及重连恢复。
- **重连排障提示：** 现有自动重连熔断因反复出画前失败而暂停时，主连接页会用中英双语提示在手机和车机两端删除并恢复配对，并确认没有其它 mcarplay、CarPlay 或蓝牙连接占用接收端；熔断和 RFCOMM 入站/出站仲裁逻辑均未改动。
- **跨包蓝牙监听租约：** `standard` flavor 优先持有 IPv4 回环互斥租约；其持有期间，`remote-debug` 会停止蓝牙监听/SDP 注册与主动拨号，避免两个同时安装的包争抢 iAP2 回连。获取租约时会在有界交接窗口内重试旧持有者关闭期间的瞬时 busy 应答。
- **Remote USBMUX 关闭：** 同一 TCP 段携带 DATA+FIN 时，FIN|ACK 现在会在负载之后（含 32 位序号回绕）确认 FIN，避免 macOS lockdown 关闭阶段重传 FIN。
- **iAP2 与 AirPlay 协议处理：** 为 iAP2 分段/恢复应答、迟到响应和接收端通知增加有界处理与关联，并加入虚拟链路故障回放。合入 AirPlay RTSP 分帧与 H.264-only 协商修复：控制、事件和 `/info` 解析统一限制为 16 KiB 头部、1 MiB 正文，并拒绝畸形或超限的 `Content-Length`。
- **接收端与媒体行为：** 按接收端能力门控隧道 Wi-Fi 请求，恢复会话中途音频自动播放，分离应用显示密度与投屏几何，转发日夜模式，并新增只观察的 AirPlay 存活与显示几何诊断。dashboard 的“音乐基础音量”现在即使地图专用采集不可用或降级为通用播放采集也会持续生效。扩展 iAP2、主屏归属和显示几何的回放及故障注入覆盖。
- **实验路径与文档：** 增加自定义仪表盘和虚拟显示生命周期工作，以及仅供 `remote` flavor 使用的有线 CarPlay 台架。standard APK 不包含 remote 专属有线入口、调试桥 Activity 或 root gadget 类。更新 iPhone iAP2 发送端参考、兼容性说明和中英架构图。
- **验证：** JDK 21 下 rebase 后的本地门禁通过：`spotlessCheck`；standard JVM 测试 **2,328/2,328**；`lintStandardDebug`；`assembleStandardDebug`；过滤后的 remote JVM 测试 **114/114**（25 项 bridge + 89 项 USB）。
- **设备证据与限制：** 2026-12-05，所有者报告 standard 正式签名候选实车验收通过。dashboard 音乐基础音量的 P2 修复提交 `8ba9931` 完成后，所有者又明确确认 `signed-37`（`SHA-256 8f1a575c1188afefa69213ed2e87fd95425d33b2bd6fed95441b03028e187cfc`）实车通过。本版本只记录这两项总体结论；所有者未提供逐项结果或手机、车机与固件型号。PR [#199](https://github.com/wangxso/mcarplay/pull/199) 记录了较早候选 `f1d62a3` 的 DiPlay 0.2.22 台架冒烟：Xiaomi 17 Pro Max 连接 vivo Pad Air 接收端，验证了 iAP2 识别/认证、Wi-Fi 入网、AirPlay SETUP/RECORD、视频、HID 触控、断开和重连。该轮未触发 iAP2 异常恢复分支，接收端主屏接管仍需车机证据。2026-12-04，Xiaomi 17 Pro Max（`HyperOS OS4.0.4.0.XPBCNXM`、Android 17）运行 `0.1.8-rd-debug (1080000)`，CarWith `4.0.23-20261016 (104000023)`、小米 CarLife `8.8.5 (274)`，接收端为奇瑞艾瑞泽 8（`CHERY / Tiggo`、sourceVersion `320.17.7`、车机自报显示 `1920x720@30`）。车主确认删除并恢复配对后连接成功；记录为蓝牙 17.8 秒、Wi-Fi 5.8 秒、发现 7.9 秒、首帧 33.6 秒、首音频 34.8 秒。Wi-Fi 入网记录了 `WifiNetworkSpecifier` 首窗 5 秒无回调，重发后出现系统 Wi-Fi 选择框并入网。该轮仅限重新配对恢复和应用侧连接/流传输里程碑，属于 remote-debug 证据，与 2026-12-05 的 standard 正式签名候选总体验收分开记录；未据此声称更广泛的车型、显示、音频或触控兼容。Issue [#149](https://github.com/wangxso/mcarplay/issues/149)、[#218](https://github.com/wangxso/mcarplay/issues/218) 和 [#223](https://github.com/wangxso/mcarplay/issues/223) 仍开放。

Full changes / 完整变更: [v0.1.7...v0.1.8](https://github.com/wangxso/mcarplay/compare/v0.1.7...v0.1.8)

## [v0.1.7] - 2026-11-30

> Stable release collecting the work since `v0.1.6`: session and reconnect lifecycle hardening, receiver-specific
> compatibility fixes, iAP2 transport improvements, media/network controls, and expanded diagnostics. Validation is
> offline only for this release; device evidence already recorded in `docs/CARWITH-ENTRY-FINDINGS.md` is retained, but
> this release has not been re-run on every documented phone, receiver, or vehicle combination and does not establish
> broad vehicle compatibility.

### English
- **Session and reconnect recovery:** consolidated the `Phase 0–3b` controller extractions, one `RECORD` per RTSP control
  connection, steering-wheel navigation/Siri key forwarding, `EndedScreen` invite recovery, GS3 explicit-start screen
  arbitration, RFCOMM single-channel arbitration, bounded handoff/startup recovery, and safe RTSP pending-response
  cleanup on disconnect.
- **Receiver compatibility and video:** added vehicle-resolution negotiation, geometry-mismatch transcode with a
  Baseline fallback, HID-descriptor-aware touch mapping and wide-stream cropping, the ROEWE `490.0` white-screen fix and
  re-entry guard, Mercedes MB_E stream recovery, Bicv startup `requestUI`, the ORA 03 generic-identity warning, and an
  opt-in Chery `disableBluetooth` setting.
- **Media, network, and iAP2:** added adjustable CarWith music base volume, navigation PCM ducking, playback-progress
  extrapolation, phone-data-first Internet routing, projection independent of Internet access, and low-latency Wi-Fi
  handling. iAP2 gained legacy stop-and-wait/early `0x4E0E` handling, tunnel MFi guards, and clearer MFi/catalog
  diagnostics.
- **Validation:** On JDK 21, the AGENTS gate passed: 2,038 standard JVM tests, 25 filtered remote bridge JVM tests,
  `spotlessCheck`, `lintStandardDebug`, and `assembleStandardDebug`. The additional `lintStandardRelease` and
  `assembleStandardRelease` also passed, as did 96 Python tool tests and 20 Node debug-bridge tests.
- **Known limits:** Several receiver, vehicle, and display items remain open, including #62, #66, #127, #143, and #149.
  The offline gate does not establish broad vehicle compatibility, and affected paths still need owner retesting.

### 简体中文
- **会话与重连恢复：** 汇总 `Phase 0–3b` 会话控制器拆分、每条 RTSP 控制连接仅一次 `RECORD`、方向盘导航与 Siri
  按键转发、`EndedScreen` 邀约恢复、传祺 GS3 显式启动主屏仲裁、RFCOMM 单通道仲裁、有界交接/启动恢复，以及断链时
  安全的 RTSP 待处理响应清理。
- **接收端兼容与视频：** 新增车机尺寸协商、尺寸不符转码及 Baseline 回退、基于 HID 描述符的触摸映射与宽画面裁切、
  荣威 `490.0` 白屏修复与重进保护、奔驰 MB_E 屏幕流恢复、Bicv 启动 `requestUI`、欧拉 03 通用标识提醒，以及默认
  关闭的奇瑞 `disableBluetooth` 设置。
- **媒体、网络与 iAP2：** 新增 CarWith 音乐基准音量调节、导航 PCM 混音、播放进度外推、手机数据优先的网络策略、
  不依赖外网连接的投屏路径及 Wi-Fi 低延迟处理；iAP2 增加旧接收端 stop-and-wait/早到 `0x4E0E` 处理、隧道 MFi
  防护和更清晰的 MFi/消息目录诊断。
- **验证：** 在 JDK 21 下通过 AGENTS 门禁：standard JVM 测试 2,038 项、过滤后的 remote bridge JVM 测试 25 项、
  `spotlessCheck`、`lintStandardDebug` 与 `assembleStandardDebug`；额外运行的 `lintStandardRelease` 和
  `assembleStandardRelease` 也通过，Python 工具测试 96 项、Node 调试桥测试 20 项均通过。
- **已知限制：** 若干接收端、车型与显示事项仍开放，包括 #62、#66、#127、#143、#149；离线门禁不建立广泛车型
  兼容，受影响路径仍需车主复测。

Full changes / 完整变更: [v0.1.6...v0.1.7](https://github.com/wangxso/mcarplay/compare/v0.1.6...v0.1.7)

## [v0.1.7-test.8] - 2026-11-27

> Experimental prerelease on top of the synchronized `dev`/`main` baseline: consolidates the `Phase 0–3b` session/controller extractions, PR `#106` (single `RECORD` per control connection, steering/Siri key forwarding, `EndedScreen` invite reconnect, fail-safe handoff/startup recovery), PR `#137` (GS3 iAP2 handoff & explicit-start screen arbitration), PR `#134` (RFCOMM single-channel arbitration & faster first connect), PR `#111` (concurrent RTSP pending cleanup), PR `#115` (opt-in Chery `disableBluetooth`), PR `#121` (Bicv startup `requestUI`), PR `#119` (adjustable CarWith music base volume), PR `#120` (ORA 03 generic-identity warning), PR `#127` (vehicle-resolution negotiation), PR `#140` (media playback progress, navigation PCM mixer & frame callbacks), and defaults the Internet routing preference to phone data (`PHONE`). Prior T2 device checks (`9ac1b4c` vs `df4c81d`) ran before merging `#106`/`#137`/`#134`/`#111`/`#115`/`#121`/`#140` and changing the network default; this combined build awaits owner vehicle retesting and does not establish new vehicle compatibility.

### English
- **Phone-data-first default (`InternetNetworkPrefs`):** changed the default Internet preference from `CAR` to `PHONE` on fresh installs or unset preferences, keeping the car hotspot app-private so mobile data stays active for other apps unless the user opts in to "Prefer car network".
- **Session lifecycle, reconnect & arbitration (`#106`, `#137`, `#134`, `#111`):** adopted single-`RECORD` per RTSP control connection (`AirPlayClient.record()`), steering-wheel navigation `Back` and Siri key routing (`EventCommandRouter`), `EndedScreen` invite reconnect recovery, bounded `ExplicitStartScreenClaim` screen ownership for GS3 / explicit-start sessions, RFCOMM `BtSessionGate` outbound-before-accept arbitration (`Iap2BluetoothClient`/`Server`), and lock-protected RTSP `pendingResponses` drain on control channel close.
- **Compatibility & audio/media additions (`#115`, `#119`, `#120`, `#121`, `#127`, `#140`):** made Chery `disableBluetooth` opt-in (off by default); added CarWith music base-volume calibration, navigation PCM ducking mixer, and `elapsedRealtime` playback-progress extrapolation; added generic-identity warnings for known ORA 03 receivers; added startup `requestUI` for Bicv `MICA3A01` (pending vehicle retest); kept CarWith display geometry negotiation (`DISABLE_RESOLUTION_OPTION=1`) and `Phase 2–3b` extracted components (`ScreenOwnership`, `StreamPipeline`, `AudioChannelStarter`, `EndpointResolver`, `CarWifiJoiner`, `AttemptScope`).
- **Validation:** 1,965 standard JVM tests, 25 remote bridge JVM tests, 87 Python tool tests, and 20 Node debug-bridge tests passed, along with `spotlessCheck`, `lintStandardDebug`, `lintStandardRelease`, `assembleStandardDebug`, and `assembleStandardRelease` locally; the signed tag workflow additionally signs `assembleStandardRelease` and publishes this prerelease. Combined build is unverified on vehicles; `dev @ 9ac1b4c` / `main @ df4c81d` passed earlier T2 checks with 0 `SCOPE_MISMATCH`.
- **Known limits:** issues #51, #26, #55, #62 and #66 remain open; `#115` opt-in toggle, `#121` Bicv startup `requestUI`, `#137` GS3 explicit start, `#140` media/mixing primitives, and the merged phone-data default require owner device/vehicle verification.

### 简体中文
- **默认改为手机数据流量优先（`InternetNetworkPrefs`）：** 新安装或未保存过开关时，默认策略由 `CAR` 改为 `PHONE`（默认关闭「优先使用车机网络」），车机热点仅绑定本进程，其它应用保持走手机流量；需要车机上网时仍可在主页手动打开该开关。
- **会话生命周期、回连与通道仲裁（`#106`、`#137`、`#134`、`#111`）：** 采用每条 RTSP 控制连接单次 `RECORD`（`AirPlayClient.record()`）、方向盘返回与 Siri 按键转发（`EventCommandRouter`）、`EndedScreen` 邀约重连、传祺 GS3 显式启动主屏抢占（`ExplicitStartScreenClaim`）、RFCOMM 单通道首拨仲裁（`Iap2BluetoothClient`/`Server`）以及控制通道关闭时加锁提取清理 `pendingResponses`。
- **车型适配与媒体/架构能力（`#115`、`#119`、`#120`、`#121`、`#127`、`#140`）：** 将奇瑞 `disableBluetooth` 改为设置项默认关闭的 opt-in 开关；合入 CarWith 音乐基准音量调节、独立导航 PCM 混音与播放进度外推、已知欧拉 03 返回通用标识提醒、Bicv `MICA3A01` 启动自动 `requestUI`（待实车验证）、CarWith 车机尺寸协商（`DISABLE_RESOLUTION_OPTION=1`）及会话编排层 Phase 2–3b 拆分组件。
- **验证：** 本地通过 `spotlessCheck`、`lintStandardDebug`、`lintStandardRelease`、`assembleStandardDebug`、`assembleStandardRelease`、1,965 项标准 JVM 单测、25 项远程调试桥单测、87 项 Python 工具测试与 20 项 Node 调试桥测试；签名 tag 工作流会另行输出签名 Release APK 并发布本预发布版。合体产物尚未上车实测；此前在 `dev @ 9ac1b4c` / `main @ df4c81d` 完成的 T2 回归显示双判 `SCOPE_MISMATCH` 为 0。
- **已知限制：** issue #51、#26、#55、#62、#66 仍开放；`#115` 奇瑞开关默认关闭、`#121` Bicv `requestUI`、`#137` GS3 显式抢占、`#140` 媒体混音与新的默认手机流量设置均需明天的真机/实车测试确认。

Full changes / 完整变更: [v0.1.7-test.7...v0.1.7-test.8](https://github.com/wangxso/mcarplay/compare/v0.1.7-test.7...v0.1.7-test.8)
## [v0.1.7-test.7] - 2026-11-20

> Experimental prerelease on top of `v0.1.7-test.6`: a Mercedes MB_E-P / GLC compatibility trial that aligns the AirPlay screen-resource sequence with HyperCar and fixes the request to H.264-only. The manual `MERCEDES_MB_E` preset now sends two resource declarations before screen SETUP and skips the optional `hidSetInputMode` arming. It also stops offering HEVC, matching the app's existing H.264 encoder. This build has not been tried on a vehicle, issue #62 remains open, and it does not prove that the black screen is fixed.

### English
- **HyperCar screen-resource sequence (issue #62):** after the early RECORD, the manual `MERCEDES_MB_E` preset now sends `modesChanged` twice before the main-screen SETUP. HyperCar's successful `MB_E-P-4 / 480.7.4` log used the order RECORD → first resource declaration → second resource declaration → screen SETUP, then connected the returned `dataPort` immediately. mcarplay previously sent one declaration and four `hidSetInputMode` commands before the screen SETUP.
- **No screen HID arming on MB_E:** the same HyperCar success did not send AirPlay `hidSetInputMode`; the head unit still sent `hidSendReport` after the first frame. The MB_E preset now skips those four commands, while Audi and other receivers keep the existing touch-arming path.
- **H.264-only session capability:** the MB_E session SETUP no longer proposes `hevc`; with the car's observed feature intersection, the enabled list should become `[h.264Level5.1, viewAreas]`. mcarplay already encodes H.264 only. HyperCar's successful run actually proposed and enabled HEVC, so this is a requested codec-path experiment, not evidence that HEVC caused the black screen.
- **Kept fixes:** MB_E still skips the type-130 iAP tunnel, keeps RECORD before screen SETUP, uses one absolute session URI, withdraws `mainBuffered`, pins the tunnel MFi challenge to 32 bytes and keeps the `displays[0]` 1624x1278 geometry. The screen `dataPort` is connected before the optional tunnel so a non-responsive type-130 SETUP cannot miss the head unit's ~2 s watchdog.
- **Limits:** the vehicle has not been retested. The next report should confirm the two `modesChanged` requests, absence of `hidSetInputMode` and type-130 SETUP, immediate `dataPort` connection, and `enabledFeatures` without `hevc`. Issue #62 remains open; do not claim vehicle compatibility from this build.
- **Validation:** 1260 standard JVM tests and 25 remote bridge tests passed; `spotlessCheck`, `lintStandardDebug` and `assembleStandardDebug` passed locally. The signed tag workflow additionally builds `assembleStandardRelease`.

### 简体中文
- **HyperCar 屏幕资源时序（issue #62）：** 提前 RECORD 后，手动「奔驰 MB_E-P / GLC（实验）」预设现在会在主屏 SETUP 前发送两次 `modesChanged`。HyperCar 在 `MB_E-P-4 / 480.7.4` 的成功日志顺序为 RECORD → 第一次资源声明 → 第二次资源声明 → 屏幕 SETUP，随后立即连接返回的 `dataPort`。mcarplay 之前只声明一次，并在屏幕 SETUP 前连发 4 条 `hidSetInputMode`。
- **MB_E 不再武装屏幕 HID：** 同一份 HyperCar 成功日志没有发送 AirPlay `hidSetInputMode`，首帧后车机仍正常发送 `hidSendReport`。MB_E 预设现在跳过这 4 条命令；奥迪等其他接收端继续保留原有触摸武装路径。
- **会话能力改为 H.264-only：** MB_E 的会话 SETUP 不再提议 `hevc`；按车机此前的能力交集，启用列表应为 `[h.264Level5.1, viewAreas]`。mcarplay 本身只编码 H.264。HyperCar 成功轮实际提议并启用了 HEVC，因此本轮是按要求做的编码路径实验，不能据此认定 HEVC 是黑屏原因。
- **保留的修复：** MB_E 仍跳过 type-130 iAP 隧道、先 RECORD 再建主屏流、使用绝对会话 URI、撤回 `mainBuffered`、把隧道 MFi 固定为 32B，并保持 `displays[0]` 的 1624×1278 几何。主屏 `dataPort` 先于可选隧道连接，避免 type-130 无响应时错过车机约 2 秒的看门狗窗口。
- **限制：** 本构建尚未实车复测。下一份报告应确认两次 `modesChanged`、没有 `hidSetInputMode` 和 type-130 SETUP、`dataPort` 立即连接，以及 `enabledFeatures` 不含 `hevc`。issue #62 仍开放，不能根据本构建声称车型已兼容。
- **验证：** standard JVM 测试 1260 个、remote bridge 测试 25 个通过；`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 在本地通过。签名 tag 工作流还会构建 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.7-test.6...v0.1.7-test.7](https://github.com/wangxso/mcarplay/compare/v0.1.7-test.6...v0.1.7-test.7)

## [v0.1.7-test.6] - 2026-11-19

> Experimental prerelease on top of `v0.1.7-test.5`: a multi-variable MBUX request-shape trial for issue #62, plus a hotspot-confirmation fix. For the manual Mercedes MB_E-P / GLC preset only, the app now sends RECORD before resource declaration and screen SETUP, reuses one absolute session URI for session-scoped RTSP requests, and stops offering the unimplemented `mainBuffered` audio stream. These match the request shape observed in HyperCar 0.1.0.588 on the same head unit. This build has not been tried on a vehicle, does not change the H.264 video path, issue #62 remains open, and this does not prove that the black screen is fixed.

### English
- **MBUX request shape (issue #62):** the manual `MERCEDES_MB_E` preset now sends RECORD before `modesChanged`, HID input mode and the main-screen SETUP, matching HyperCar's successful order. Session SETUP `/setup`, screen SETUP `/`, RECORD `/` and session TEARDOWN `/` share one generated absolute `rtsp://<host>/<sessionId>` URI, including IPv6 link-local scope escaping. The session SETUP no longer offers `mainBuffered`, because mcarplay implements UDP type-100/101 audio but not the type-103 buffered-audio sender. Generic, AUTO and other vehicle presets are unchanged.
- **Evidence:** the `v0.1.7-test.5` report had a complete `0x4301` endpoint and a stable session with `VIDEO_INIT_DONE 1624x1278@30`, 3546 frames, 30 IDRs and about 12 MB sent with zero queue drops, yet the head unit still showed no picture. Its initial SETUP was 739 B and returned `enabledFeatures=[hevc, h.264Level5.1, mainBuffered, viewAreas]`; it sent screen SETUP before RECORD. HyperCar 0.1.0.588 on the same `MB_E-P-4 / 480.7.4` identity sent a 727 B SETUP without `mainBuffered`, recorded before resource declaration and screen SETUP, and used one absolute session URI. Its successful video was HEVC-transcoded from the CarWith H.264 source.
- **Hotspot confirmation:** when a Wi-Fi `Network` handle exists but the SSID cannot be read, the app now still shows the “continue on the head-unit hotspot” prompt instead of silently skipping it. Prompts are deduplicated by SSID or network handle, the network is rechecked after confirmation, and the reason for not prompting is logged when neither identity is available. This makes the intermittent prompt observable; it is not evidence that the prompt caused, or fixes, the black screen.
- **Limits:** this is an experimental multi-variable request-shape trial, not a confirmed display fix. It changes RECORD ordering, URI form and `mainBuffered`, while the hotspot prompt is a separate connection-path change. mcarplay still sends H.264; the HyperCar success used HEVC. If the vehicle still shows no picture, the next experiment should change only the video codec/transcode path. Issue #62 remains open.
- **Validation:** 1257 standard JVM tests and 25 remote bridge tests, 87 Python tool tests and 20 Node debug-bridge tests passed; `spotlessCheck`, `lintStandardDebug` and `assembleStandardDebug` passed locally. The signed tag workflow additionally builds `assembleStandardRelease`.

### 简体中文
- **MBUX 请求形状（issue #62）：** 手动「奔驰 MB_E-P / GLC（实验）」预设现在先发 RECORD，再发 `modesChanged`、HID 输入模式和主屏 SETUP，与 HyperCar 成功轮的顺序一致。会话 SETUP `/setup`、屏幕 SETUP `/`、RECORD `/` 与会话 TEARDOWN `/` 共用一个生成的绝对 `rtsp://<host>/<sessionId>` URI，并处理 IPv6 链路本地地址的 scope 转义。会话 SETUP 不再提议 `mainBuffered`：mcarplay 只实现 UDP type-100/101 音频，没有 type-103 缓冲音频发送端。通用、AUTO 和其他车型预设均不变。
- **证据：** `v0.1.7-test.5` 报告已拿到完整 `0x4301` 端点，稳定会话为 `VIDEO_INIT_DONE 1624x1278@30`，发送 3546 帧、30 个 IDR、约 12 MB，队满丢帧 0，但车机仍无画面。该轮初始 SETUP 为 739 B，返回 `enabledFeatures=[hevc, h.264Level5.1, mainBuffered, viewAreas]`，且屏幕 SETUP 早于 RECORD。HyperCar 0.1.0.588 在同一 `MB_E-P-4 / 480.7.4` 身份上发送 727 B SETUP、不提议 `mainBuffered`，先 RECORD 再声明资源和屏幕 SETUP，并使用一个绝对会话 URI；其成功画面是把 CarWith 的 H.264 源转成 HEVC 后发送的。
- **热点确认：** 有 Wi-Fi `Network` 句柄但读不到 SSID 时，应用现在仍会弹出「按车机热点继续」，不会再静默跳过。弹窗按 SSID 或 Network 句柄去重，用户确认后重新核验网络；两者都拿不到时会记录不弹窗的原因。这只让偶发弹窗变得可观测，不能证明弹窗是黑屏原因，也不能证明本次修复了黑屏。
- **限制：** 这是同时改动 RECORD 顺序、URI 形式和 `mainBuffered` 的实验版，不是已确认的显示修复；热点提示属于另一条连接路径改动。mcarplay 仍发送 H.264，而 HyperCar 成功轮使用 HEVC。若车机仍无画面，下一轮应只改视频编码/转码路径。issue #62 仍开放。
- **验证：** standard JVM 测试 1257 个、remote bridge 测试 25 个、Python 工具测试 87 个、Node debug-bridge 测试 20 个，均通过；`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 在本地通过。签名 tag 工作流还会构建 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.7-test.5...v0.1.7-test.6](https://github.com/wangxso/mcarplay/compare/v0.1.7-test.5...v0.1.7-test.6)

## [v0.1.7-test.5] - 2026-11-19

> Experimental prerelease on top of `v0.1.7-test.4`: a single-variable iAP2 fix for the Mercedes MB_E-P / GLC report. The head unit sent a complete `0x4301` during the optional StartHID wait, but the old receive loop logged and discarded it; the later Wi-Fi-credential window then timed out, the app prompted for hotspot confirmation and fell back to a gateway endpoint. This build defers every unexpected frame in that window and lets the existing `0x5703`/`0x4301` stages consume it in order. The test.4 changes are unchanged: 32-byte tunnel MFi and the post-authentication empty `0x5702` were both observed on the vehicle. Issue #62 remains open, and this build does not establish vehicle compatibility.

### English
- **Early `0x4301` is no longer discarded (issue #62):** `awaitOptionalHid()` now uses the same `expectOrNull()` path as the other optional waits. A complete `0x4301` that arrives during the 2-second StartHID window is stored in `pendingFrames` and consumed by the later credential/start-session stages. The regression test covers subscription noise followed by an early `0x4301` and asserts that the endpoint is delivered without the 8-second "not received" fallback.
- **Test.4 results:** the same `MB_E-P-4 / 480.7.4` vehicle sent 32-byte MFi challenges for both Bluetooth and the Wi-Fi/event link, authenticated in about 0.45 s, received the post-authentication empty `0x5702`, and returned `0x6800`/`0x5000`/`0x4157`/`0x4154`/`0x4170`. A long session sent 1995 frames, 34 IDRs and 19.1 MB with zero queue drops, but the head unit still showed no picture. CarWith geometry, video sending, MFi, `0x5702` and subscription absence are therefore excluded from this report.
- **Limits:** this build changes only the handling of an early `0x4301`. It corrects endpoint selection, not display activation; it does not prove that the black screen is fixed. H.264/HEVC behaviour, `modesChanged` replies, panel geometry and audio are unchanged. The next vehicle report should confirm whether the complete `0x4301` endpoint is retained and whether a stable 30-second session produces a picture.
- **Validation:** 1251 standard JVM tests and 25 remote bridge tests passed; `spotlessCheck`, `lintStandardDebug`, `assembleStandardDebug` and the remote bridge test task passed locally. The signed tag workflow additionally builds `assembleStandardRelease`.

### 简体中文
- **早到 `0x4301` 不再被丢弃（issue #62）：** `awaitOptionalHid()` 改用与其他可选等待一致的 `expectOrNull()` 路径。落在 2 秒 StartHID 窗口内的完整 `0x4301` 会进入 `pendingFrames`，由后续凭据/启动阶段按原顺序消费。新增回归覆盖「先订阅噪声、再早到 `0x4301`」，断言端点正常交付且不再出现 8 秒「未收到」兜底。
- **test.4 结果：** 同一台 `MB_E-P-4 / 480.7.4` 的蓝牙和 Wi-Fi/事件链路都已使用 32B MFi，约 0.45 秒完成认证；认证后收到空 `0x5702`，并收到 `0x6800`/`0x5000`/`0x4157`/`0x4154`/`0x4170`。长会话发送 1995 帧、34 个 IDR、19.1 MB，队满丢帧 0，但车机仍无画面。因此本轮可排除 CarWith 尺寸、视频发送、MFi、`0x5702` 和「订阅完全缺失」。
- **限制：** 本构建只改变早到 `0x4301` 的处理，修正的是端点选择，不是显示激活；不证明黑屏已解决。H.264/HEVC 行为、`modesChanged` 回执、面板几何和音频均未改动。下一份实车报告应确认完整 `0x4301` 端点是否保留，以及稳定 30 秒以上是否出画。
- **验证：** standard JVM 测试 1251 个、remote bridge 测试 25 个通过；`spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 与 remote bridge 测试任务在本地通过。签名 tag 工作流还会构建 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.7-test.4...v0.1.7-test.5](https://github.com/wangxso/mcarplay/compare/v0.1.7-test.4...v0.1.7-test.5)

## [v0.1.7-test.4] - 2026-11-18

> Experimental prerelease on top of `v0.1.7-test.3`: a combined Mercedes MB_E-P / GLC tunnel-authentication trial. The manual preset now sends a 32-byte tunnel MFi challenge first, and the MIB3/event-link burst adds an empty `0x5702` after `0x4e0c`, matching the sequence observed in HyperCar 0.1.0.588 on the same head unit. This is a two-change experiment, so a pass or failure cannot be attributed to either change alone. It has not been tried on a vehicle, issue #62 remains open, and this does not establish vehicle compatibility.

### English
- **Mercedes MB_E-P / GLC tunnel MFi (issue #62):** the manual preset now pins the Wi-Fi/event-link MFi challenge to 32 bytes, sends it once and waits 40 s. The `v0.1.7-test.3` vehicle report showed a 20-byte challenge being silently ignored for 6000 ms before a 32-byte challenge succeeded in 438 ms; HyperCar 0.1.0.588 sends 32 bytes first and authenticates in about 0.5 s on the same `MB_E-P-4 / 480.7.4`. Bluetooth and DiPlay keep their existing challenge policy.
- **Post-authentication `0x5702`:** the MIB3/event-link burst now sends an empty `0x5702` after `0x4e0c`. HyperCar 0.1.0.588 sends this in its authenticated `greetings()` sequence before the head unit emits `0x4301`, `0x5000` and `StartHID`. mcarplay previously skipped it; the test.3 report showed no `StartHID` and no subscription round-trip for 43 s after the burst. `0x5703` remains link-ACK only and does not trigger a new Wi-Fi join.
- **Evidence:** on the same vehicle, test.3 already produced `VIDEO_INIT_DONE 1624x1278@30` and 542 sent frames with 5 IDRs and zero queue drops, so the CarWith size and video-send paths are excluded. The remaining failure is in tunnel activation: 20B was ignored for 6 s, then 32B authenticated, but no `0x6800`/`0x5000`/`0x4157`/`0x4154`/`0x4170` arrived. WinPlay 1.2.4 with test.3 passed video, touch and audio.
- **Limits:** test.4 changes two variables in one build, so it cannot isolate 32B from `0x5702`. If the vehicle still has no picture, the next build will change only one variable. Issue #51, #26, #55, #62 and #66 remain open.
- **Validation:** 1250 standard JVM tests and 25 remote bridge tests, 87 Python tool tests and 20 Node debug-bridge tests passed; `spotlessCheck`, `lintStandardDebug`, `lintStandardRelease` and `assembleStandardDebug` passed locally. The signed tag workflow additionally builds `assembleStandardRelease`.

### 简体中文
- **奔驰 MB_E-P / GLC 隧道 MFi（issue #62）：** 手动预设现在把 Wi-Fi/事件链路的 MFi 挑战固定为 32B，只发一次并等待 40 s。`v0.1.7-test.3` 实车报告显示，20B 挑战被车机静默 6000 ms，之后 32B 才在 438 ms 内成功；HyperCar 0.1.0.588 在同一台 `MB_E-P-4 / 480.7.4` 上直接发 32B，约 0.5 s 完成认证。蓝牙与 DiPlay 的挑战策略不变。
- **认证后 `0x5702`：** MIB3/事件链路突发现在在 `0x4e0c` 后补发一条空 `0x5702`。HyperCar 0.1.0.588 在认证后的 `greetings()` 中固定发送这条，随后车机才发 `0x4301`、`0x5000` 与 `StartHID`。mcarplay 此前跳过它；test.3 报告里突发后 43 s 没有任何 `StartHID` 或订阅往返。`0x5703` 仍只作链路 ACK，不会触发重新入网。
- **证据：** 同一台车的 test.3 已做到 `VIDEO_INIT_DONE 1624x1278@30`、542 帧、5 个 IDR、队满丢帧 0，因此 CarWith 尺寸和视频发送链路已排除。剩余卡点在隧道激活：20B 空等 6 s，32B 认证成功，但车机没有发 `0x6800`/`0x5000`/`0x4157`/`0x4154`/`0x4170`。WinPlay 1.2.4 的 test.3 台架画面、触控、声音均正常。
- **限制：** test.4 在一个包里改了两个变量，无法把结果单独归因到 32B 或 `0x5702`。若实车仍无画面，下一版只改一个变量。issue #51、#26、#55、#62、#66 仍开放。
- **验证：** standard JVM 测试 1250 个、remote bridge 测试 25 个、Python 工具测试 87 个、Node debug-bridge 测试 20 个，均通过；`spotlessCheck`、`lintStandardDebug`、`lintStandardRelease`、`assembleStandardDebug` 在本地通过。签名 tag 工作流还会构建 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.7-test.3...v0.1.7-test.4](https://github.com/wangxso/mcarplay/compare/v0.1.7-test.3...v0.1.7-test.4)

## [v0.1.7-test.3] - 2026-11-18

> Experimental prerelease on top of `v0.1.7-test.2`: a targeted, single-variable issue #62 trial. WinPlay and the manual Mercedes MB_E-P / GLC preset now ask CarWith to encode at the vehicle display size with `DISABLE_RESOLUTION_OPTION=1`, and that preset keeps the `displays[0]` geometry (1624 x 1278) instead of the 1728-high `displayPanels` surface. No mcarplay result on the vehicle is included, issue #62 remains open, and this does not establish vehicle compatibility.

### English
- **CarWith vehicle-resolution request (issue #62):** the `0x18052` feature response now adds `DISABLE_RESOLUTION_OPTION=1` when the receiver policy allows it and the current `/info` actually supplies a valid `displays[0]` width and height. Empty geometry and the 1080 x 2320 phone fallback do not trigger it. WinPlay enables this automatically; the manual Mercedes MB_E-P / GLC preset also enables it; other receiver profiles keep the previous feature list.
- **Mercedes MB_E-P / GLC preset:** the experimental preset no longer takes the `displayPanels` geometry. It keeps `displays[0]` and changes only the CarWith feature negotiation, making this a single-variable trial against `v0.1.7-test.2`. It remains off by default, `AUTO` never enables it, and it still refuses to apply to another reported manufacturer.
- **Diagnostics:** new log lines make the trial directly checkable: `COMPAT: ... vehicleResolution=`, `CARLIFE: 功能协商 ...`, `CARLIFE: 将声明 DISABLE_RESOLUTION_OPTION=1`, and the existing `CARLIFE: VIDEO_INIT_DONE ...`. The line to confirm is `CARLIFE: VIDEO_INIT_DONE 1624x1278@30`; a remaining `1280x720` means CarWith did not accept the request.
- **Validation:** 1250 standard JVM tests and 25 remote bridge tests, 87 Python tool tests and 20 Node debug-bridge tests passed; `spotlessCheck`, `lintStandardDebug`, `lintStandardRelease` and `assembleStandardDebug` passed locally. The supplied WinPlay 1.2.4 log proves only that the receiver accepted a 1624 x 1278 video configuration and received frames; it does not prove that CarWith returned that size. This build was not rerun on WinPlay and has not been tried on a vehicle. The signed tag workflow additionally builds `assembleStandardRelease`.
- **Known limits:** issue #51, #26, #55, #62 and #66 remain open. Do not combine this trial with a forced-transcode or HEVC change in the same report; if CarWith still returns 1280 x 720, the next step is the separate size-mismatch transcode experiment.

### 简体中文
- **CarWith 按车机尺寸编码（issue #62）：** `0x18052` 功能应答在策略允许、且本轮 `/info` 确实给出有效 `displays[0]` 宽高时追加 `DISABLE_RESOLUTION_OPTION=1`。空几何和手机端兜底的 1080 × 2320 不会触发。WinPlay 自动启用；手动「奔驰 MB_E-P / GLC（实验）」预设也启用；其他接收端保持原功能清单。
- **奔驰 MB_E-P / GLC 预设：** 实验预设不再取 `displayPanels` 几何，保持 `displays[0]`，只改 CarWith 功能协商，因此相对 `v0.1.7-test.2` 是单变量对照。它仍默认关闭，`AUTO` 永不启用，识别到别家厂商时拒绝套用。
- **诊断：** 新增 `COMPAT: ... vehicleResolution=`、`CARLIFE: 功能协商 ...`、`CARLIFE: 将声明 DISABLE_RESOLUTION_OPTION=1`，配合原有的 `CARLIFE: VIDEO_INIT_DONE ...` 可直接判断是否生效。重点是看到 `CARLIFE: VIDEO_INIT_DONE 1624x1278@30`；若仍是 `1280x720`，说明 CarWith 没有采纳该请求。
- **验证：** standard JVM 测试 1250 个、remote bridge 测试 25 个、Python 工具测试 87 个、Node debug-bridge 测试 20 个，均通过；`spotlessCheck`、`lintStandardDebug`、`lintStandardRelease`、`assembleStandardDebug` 在本地通过。用户提供的 WinPlay 1.2.4 日志只证明接收端按 1624 × 1278 接受了视频配置并收到帧，**不证明 CarWith 返回了该尺寸**。本构建未在 WinPlay 上复测，也未上车验证。签名 tag 工作流还会构建 `assembleStandardRelease`。
- **已知限制：** issue #51、#26、#55、#62、#66 仍开放。本轮不要同时加入强制转码或 HEVC 改动；若 CarWith 仍回 1280 × 720，下一轮单独验证“尺寸不符强制转码”。

Full changes / 完整变更: [v0.1.7-test.2...v0.1.7-test.3](https://github.com/wangxso/mcarplay/compare/v0.1.7-test.2...v0.1.7-test.3)

## [v0.1.7-test.2] - 2026-11-17

> Experimental prerelease on top of v0.1.7-test.1: video-pipeline hardening (encoder-capability logging, B-frame/frame-repeat keys, an 8-frame passthrough backlog with IDR-on-overflow, a bounded output-stall watchdog), iAP2 and connection fixes from the Porsche/SAIC/StartHID reports, the Mercedes MB_D-PP manual preset, diagnostics for the issue #62 unknowns, and an **experimental Mercedes MB_E-P / GLC panel-geometry preset that is off by default and has not been validated on any vehicle**. Nothing in this build has been tried on a vehicle, and the four-receiver regression (DiPlay, WinPlay, macplay, Chery Arrizo 8) has not been run for it. Issue #51, #26, #55, #62 and #66 remain open. This does not establish real-vehicle compatibility.

### English
- **Experimental Mercedes MB_E-P / GLC preset (issue #62):** a new manual preset labelled *experimental, unverified* takes the SETUP display geometry from the `displayPanels` entry whose `initialVideoStreams` points at `displays[0]`, instead of from `displays[0]` itself. It is off by default, `AUTO` never enables it, it refuses to apply to a receiver that reports another manufacturer, and it falls back to `displays[0]` verbatim when no matching panel is present. The report that motivated it (owner-described 2025 GLC, `Mercedes-Benz / MB_E-P-4`, AirPlay 480.7.4) showed a fully established session streaming for 109 s with no picture, and the three candidate causes are still undetermined. Whether the head unit's HID coordinate range follows the video panel is **unproven**: if it does not, touch will be offset while this preset is active. Panel geometry is bounded (4096 per side, 4K pixel budget) and the scaled canvas is fitted down to encoder limits, so a malformed report cannot request an unallocatable canvas; when the canvas has to be fitted, the log records that the experiment did not take effect.
- **Video pipeline:** the encoder is now probed against the codec that was actually created and the result logged, without refusing to configure (vendor tables commonly under-report); the transcode encoder pins `max-bframes=0` and sets `repeat-previous-frame-after` in microseconds; the passthrough backlog is capped at 8 frames (about 267 ms at 30 fps) and an overflow drops to the next IDR instead of growing latency; a bounded output-stall watchdog distinguishes a blocked socket write from an encoder that stopped producing, a source with no input and an intentional screen pause, and only the encoder case triggers bounded key-frame requests.
- **iAP2 and connection:** `0x4300` is sent inside the credential window for receivers that declare only `0x4300`/`0x4301`; a declared-but-missing StartHID is no longer reported as "receiver does not send StartHID"; a Bluetooth round that fails before delivering an endpoint now settles its timeline and feeds the auto-reconnect breaker; the Wi-Fi handoff cancellation predicate is honoured in every fallback; hotspot prompts are dismissed when the Bluetooth link closes (Porsche MIB2+ report); duplicate "use current Wi-Fi" prompts are gone.
- **Diagnostics:** the issue #62 report now records `displays[0]` next to `displayPanels[]` geometry, classifies `modesChanged` replies and watches MIB3 subscription round-trips, so the three unknowns can be settled from a single owner report.
- **Validation:** 1248 standard JVM tests and 25 remote bridge tests, 87 Python tool tests and 20 Node debug-bridge tests, plus `spotlessCheck`, `lintStandardDebug`, `lintStandardRelease` and `assembleStandardDebug`, passed locally; no device or vehicle was used. The signed tag workflow additionally builds `assembleStandardRelease`.

### 简体中文
- **奔驰 MB_E-P / GLC 实验预设（issue #62）：** 新增一个标注「实验、未验证」的手动预设，把 SETUP 的显示几何改取 `displayPanels` 中 `initialVideoStreams` 指向 `displays[0]` 的面板，而不是 `displays[0]` 本身。它默认关闭，`AUTO` 永不启用，识别到别家厂商时拒绝套用，没有匹配面板时逐字回退 `displays[0]`。触发它的报告（车主称 2025 款 GLC，`Mercedes-Benz / MB_E-P-4`，AirPlay 480.7.4）显示会话完全建立、推流 109 秒却无画面，三条可疑原因**仍未定谳**。车机 HID 坐标范围是否随视频面板变化**没有证据**：若不跟随，启用该预设时触摸会偏移。面板几何受 4096 单边与 4K 像素预算约束，缩放后的画布会被收敛到编码器上限，畸形报告无法请求不可分配的画布；一旦发生收敛，日志会记录实验未生效。
- **视频管线：** 编码能力改为按实际创建的编码器核对并记录，不再据此拒绝配置（厂商能力表常低报）；转码编码器固定 `max-bframes=0`，并以微秒为单位设置 `repeat-previous-frame-after`；透传队列上限降为 8 帧（30fps 约 267ms），溢出时丢弃并等下一个 IDR，不再累积延迟；新增有界输出停滞看门狗，区分「socket 写阻塞」「编码器无输出」「源无新输入」与「主动暂停主屏」，只有编码器无输出才触发有界补要关键帧。
- **iAP2 与连接：** 对只声明 `0x4300`/`0x4301` 的接收端，`0x4300` 改在凭据窗口内发出；声明会发但未到的 StartHID 不再被记成「车机不发 StartHID」；在交付端点前就失败的蓝牙轮次会结束时间线并计入自动重连断路器；Wi-Fi 交接取消判据在所有回退路径生效；蓝牙链路断开时关闭热点提示（保时捷 MIB2+ 报告）；不再重复弹出「使用当前 Wi-Fi」。
- **诊断：** issue #62 报告现在并列记录 `displays[0]` 与 `displayPanels[]` 几何、归类 `modesChanged` 应答并观察 MIB3 订阅往返，三个未知项可从一份车主报告定谳。
- **验证：** 1248 项 standard JVM 测试、25 项 remote 调试桥测试、87 项 Python 工具测试、20 项 Node debug-bridge 测试，以及 `spotlessCheck`、`lintStandardDebug`、`lintStandardRelease`、`assembleStandardDebug` 在本地通过；未使用设备或实车。签名的 tag 工作流还会构建 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.7-test.1...v0.1.7-test.2](https://github.com/wangxso/mcarplay/compare/v0.1.7-test.1...v0.1.7-test.2)

## [v0.1.7-test.1] - 2026-11-13

> Experimental prerelease on top of v0.1.6: CarPlay re-entry audio/input recovery, reconnect Wi-Fi handoff and iAP2 renegotiation fixes, an automatic-reconnect circuit breaker, a notification-access diagnostics entry, and a Mercedes-Benz receiver single-RECORD/audio-selection fix. None of it has been tried on a vehicle, and the four-receiver regression (DiPlay, WinPlay, macplay, Chery Arrizo 8) has not been run for this build. Issue #51 (CarWith not launched, second connection black screen, return-to-car no response on a DiPlay setup), #26 (Chery Tiggo 8 no response) and #55 (Mercedes duplicate RECORD teardown, owner-reported) remain open. This does not establish real-vehicle compatibility.
> 在 v0.1.6 之上的实验性预发布：汇总重进 CarPlay 后的音频/输入恢复、重连 Wi-Fi 交接与 iAP2 重新协商修复、自动重连断路器，诊断页的通知使用权入口，以及奔驰接收端的单次 RECORD / 音频选择修复。以上均未上车验证，本构建也未跑 DiPlay、WinPlay、macplay、奇瑞艾瑞泽 8 的四接收端回归。Issue #51（DiPlay 组合下 CarWith 不自动拉起、第二次连接黑屏、返回车机无反应）、#26（瑞虎 8 无反应）与 #55（奔驰重复 RECORD 后拆链，车主报告）仍开放。不代表实车兼容。

### English
- **Re-entry after the head unit returns to its own UI:** requesting the CarPlay UI again now retakes resources symmetrically with the return path. A session with audio retakes the main screen and main audio; a video-only session retakes the main screen only. After the screen stream is rebuilt, `RECORD` is sent again so the Arrizo 8 single-RECORD policy does not block the new stream. One `0.1.6-debug` observation (2026-11-06) showed audio ownership reported back to the phone, `RECORD` completing and touch `+2` within 3 s; this build has not been retested on that car.
- **Reconnect Wi-Fi handoff and iAP2 renegotiation:** receiver endpoints now carry their provenance (complete credentials, known SSID only, verified current network, or no information). Only complete credentials — or a cached target plus SSID match — join automatically; an SSID-only endpoint goes through current-network verification, user confirmation or manual system join and no longer creates an open hotspot. Bluetooth link loss aborts the join stage, and an AirPlay TCP failure is recorded as `AIRPLAY_CONNECT_FAILED` instead of a pairing-authentication rejection. On the normal iAP2 link, an already adopted SYN is answered with an idempotent SYN|ACK replay; a different SYN terminates the old link and triggers a bounded rebuild. Offline and emulator checks only.
- **Automatic-reconnect circuit breaker:** per target Bluetooth address, three fast failures (a round ending within 60 s without sending a video frame) within five minutes pause automatic reconnects for three minutes. A manual connect or stop, the first sent video frame, or a healthy session clears the state, which is persisted across process restarts; the home card shows "Auto-connect paused" with the remaining time. A 2026-11-12 BMW MGU-86 report showed four connection rounds in about two minutes; the thresholds are not vehicle-tested.
- **Notification-access entry:** the diagnostics tab shows whether notification access is granted and opens the system notification-listener settings (detail page first, list page as fallback), making the existing `CARWITH_ENTRY_STATUS_UNKNOWN` advice actionable when Shizuku is not running. The settings fallback was not exercised on HyperOS.
- **Mercedes-Benz single RECORD and preserved audio choice:** receivers reporting `MB_D-PP-3`/`MB_D-PP-4` with AirPlay `320.17.7` now join the single-RECORD policy, so no second `RECORD` is sent after audio SETUP. Issue #55 (2023 S-Class, owner-reported `0.1.6` report) showed the second RECORD followed by screen-port EOF/reset within 16–559 ms, while video-only sessions with one RECORD stayed up for about 45 s. Automatic Bluetooth reconnect no longer overwrites a user's video-only choice while a session is running, and audio teardown attribution keeps the measured interval (milliseconds below 10 s, one decimal above); only an 8–12 s interval is labeled as the ~10 s watchdog. Owner-reported only, not retested on the vehicle.
- **Also:** DiPlay 0.2.22 `/feedback` 500 fixed by moving AirPlay timing to the NTP epoch; auto-play now presses the CarWith media-start hard key instead of injecting touch; an RTSP pending-response crash on disconnect was fixed; Android 14+ Wi-Fi low latency can be forced through Shizuku; audio channel startup is single-flight.
- **Known issues:** #51, #26 and #55 remain open. The Arrizo 8 re-entry report from 0.1.6 has not been re-verified on this build; the touch and audio evidence above comes from one `0.1.6-debug` run, not from this preview. The Mercedes fix still needs the owner's clean-CarWith retest (video-only 60 s, audio at start, audio enabled mid-session, automatic reconnect).
- **Not validated:** no four-receiver regression; no device run for the reconnect/iAP2 changes, the circuit breaker, the notification-access entry or the Mercedes RECORD/audio changes; no physical-device test of Android 14+ lock-screen low latency; the auto-play full round, steering-wheel/focus matrix and CarWith microphone uplink remain unverified. Build and unit tests are not vehicle compatibility.
- **Validation:** 1050 standard JVM tests and 25 remote bridge tests, 87 Python tool tests and 20 Node debug-bridge tests, plus `spotlessCheck`, `lintStandardDebug`, `lintStandardRelease` and `assembleStandardDebug`, passed locally; no device or vehicle was used. The signed tag workflow additionally builds `assembleStandardRelease`.

### 简体中文
- **车机返回原车界面后重进 CarPlay：** 再次请求 CarPlay 界面时，按与「返回车机」对称的路径拿回资源。带音频的会话同时拿回主屏与主音频；仅视频的会话只拿回主屏。屏幕流重建后强制重发 `RECORD`，避免艾瑞泽 8 的单次 RECORD 策略挡住新流。2026-11-06 的一次 `0.1.6-debug` 观察显示主音频归手机、`RECORD` 完成、3 秒内触控 `+2`；本构建未在该车上复测。
- **重连 Wi-Fi 交接与 iAP2 重新协商：** 接收端端点携带来源标记（完整凭据、仅已知 SSID、已验证当前网络、无信息）。只有完整凭据，或目标实例与 SSID 均命中缓存时才自动入网；仅有 SSID 时走当前网络核对、用户确认或系统 WLAN 手动加入，不再合成开放热点。蓝牙链路断开即中止入网阶段；AirPlay TCP 失败记为 `AIRPLAY_CONNECT_FAILED`，不再当成配对认证拒绝。普通 iAP2 链路对已采纳的 SYN 幂等回放 SYN|ACK；不同序号或会话表的新 SYN 会终止旧链路并有界重建。仅有离线和模拟器检查。
- **自动重连断路器：** 按目标蓝牙地址统计，5 分钟内出现 3 次快速失败（一轮在 60 秒内结束且未发出视频帧）后暂停自动重连 3 分钟。手动连接或停止、首帧发出、会话健康都会清除状态；状态跨进程重启保留；首页卡片显示「自动连接已暂停」和剩余时间。2026-11-12 的一份 BMW MGU-86 报告显示约两分钟内连接四轮；阈值未在实车校准。
- **通知使用权入口：** 诊断页显示通知使用权是否已授权，并可打开系统通知监听设置（先详情页、失败回退列表页），让 Shizuku 未运行时的 `CARWITH_ENTRY_STATUS_UNKNOWN` 建议可操作。设置页回退未在 HyperOS 上验证。
- **奔驰接收端单次 RECORD 与音频选择保留：** 自报 `MB_D-PP-3`/`MB_D-PP-4`、AirPlay `320.17.7` 的接收端纳入单次 RECORD 策略，音频 SETUP 后不再补发第二条 `RECORD`。Issue #55（2023 款 S 级，车主提供的 `0.1.6` 支持包）显示第二条 RECORD 之后 16–559 ms 内屏幕数据口 EOF/reset，而仅视频、只发一次 RECORD 的会话可稳定约 45 秒。蓝牙自动回连不再在会话运行中覆盖车主选择的「仅视频」，音频拆链归因保留真实间隔（10 秒以下按毫秒、以上保留一位小数），只有 8–12 秒才标记为 ~10 秒看门狗。仅车主报告，未在该车上复测。
- **其他：** DiPlay 0.2.22 的 `/feedback` 500 通过把 AirPlay 时间戳改到 NTP 纪元修复；上车自动播放改用 CarWith「媒体开始」硬按键，不再注入触摸；修复断链时 RTSP 待处理响应并发遍历导致的崩溃；Android 14+ 可通过 Shizuku 强制 Wi-Fi 低延迟；音频通道启动改为单飞。
- **已知缺陷：** #51、#26 与 #55 仍开放。0.1.6 记录的艾瑞泽 8 重进问题未在本构建复测；上述触控与音频证据来自一次 `0.1.6-debug` 运行，不属于本预览。奔驰修复仍需车主在干净的 CarWith 进程下复测（仅视频 60 秒、启动时开启声音、会话中开启声音、自动重连）。
- **未验证：** 未做四接收端回归；重连/iAP2 改动、断路器、通知使用权入口与奔驰 RECORD/音频改动均无设备验证；Android 14+ 真锁屏低延迟未在真机验证；自动播放完整一轮、方向盘/焦点矩阵与车机麦克风上行仍未验证。构建与单测通过不等于车辆兼容。
- **验证：** 1050 项 standard JVM 测试、25 项 remote 调试桥测试、87 项 Python 工具测试、20 项 Node debug-bridge 测试，以及 `spotlessCheck`、`lintStandardDebug`、`lintStandardRelease`、`assembleStandardDebug` 在本地通过；未使用设备或实车。签名的 tag 工作流还会构建 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.6...v0.1.7-test.1](https://github.com/wangxso/mcarplay/compare/v0.1.6...v0.1.7-test.1)

## [v0.1.6] - 2026-11-06

> Stable release collecting the screen-ownership, main-audio arbitration, phone SDP recovery, CarWith entry-diagnostics and an auto-play music switch since v0.1.5-test.3. A user-reported DiPlay + Xiaomi 17 Pro Max run was without issues; that report did not record the build, component versions or which media items were checked. The screen and audio candidates were not tried in a vehicle, WinPlay and macplay regressions are still pending, and a Chery Arrizo 8 re-entry issue is under investigation (see Known issue). This does not establish real-vehicle compatibility.
> 正式版，汇总 v0.1.5-test.3 以来屏幕归属、主音频仲裁、手机端 SDP 恢复、CarWith 入口诊断与上车自动播放开关的改动。用户反馈小米 17 Pro Max + DiPlay 组合无问题；该反馈未记录构建版本、各组件版本与具体验证项。屏幕与音频两项候选尚未实车验证，WinPlay 与 macplay 的回归仍未进行；艾瑞泽 8 的重新进入问题在排查中（见「已知缺陷」），不代表实车兼容。

### English
- **Screen video while the head unit owns the main screen:** all frames, including IDRs, are dropped while CarPlay resource arbitration says the main screen belongs to (or is borrowed by) the head unit — the native UI or a reversing camera. The screen socket, CarWith, iAP2, audio and keepAlive stay up. After the screen returns, parameter sets are re-sent and output resumes from a fresh IDR; keyframe requests are retried once per second. `SCREEN_OUTPUT` events and `screenSuspended` in reports separate an intentional pause from a stalled stream. Borrow ownership is tracked explicitly, so a BORROW sent after a permanent TAKE is also bounded by `unborrowConstraint` and `requestUI` cannot steal a reversing camera. The transcode pipeline stops consuming frames while fully paused, and an unreadable ownership callback fails closed.
- **Main audio arbitration:** before audio SETUP, mcarplay reports `mainAudio` as controller (matching the iPhone ordering) and honors `takeConstraint` / `unborrowConstraint`. If the head unit holds or borrows main audio above user-initiated priority (for example a reversing prompt), no SETUP is sent and no format-failure memory is written; the path retries once after `changeModes` returns the resource. A refused claim is no longer reported as `AUDIO_UNAVAILABLE`, and the retry no longer holds the session lock across SETUP. The connection, dynamic-enable and retry paths share one start+RECORD helper.
- **Auto-play music switch:** Settings now has "Auto-play music on connect" (on by default). When off, play keys from the car during the first five seconds after CarWith starts are ignored, and music that starts playing on its own within 15 seconds is paused once. Music already playing before the connection is left alone, and later manual play from the car works normally. Recognising self-started playback needs notification access; without it only the key window applies.
- **Phone SDP lifecycle:** the two iAP2/CarPlay SDP-RFCOMM announcements are managed as a group; if either listener exits, the other is withdrawn, and the pair is re-published from the shared Bluetooth state while the user still wants a connection. User stop, a new round or another Bluetooth-off cancels the restore, which retries at most three times. UUIDs, iAP2/authentication, CHERY/RECORD and media policy are unchanged. HyperOS 3 (API 36) and HyperOS 4 (API 37) emulator runs covered registration, background return and Bluetooth-off recovery; API 33/35 runs were inconclusive.
- **CarWith entry diagnostics:** entry-stage diagnosis plus a notification probe record why the seven CarLife ports do not appear (entry not created, service not started, connection state reset) without root, and the support report carries the stage and probe result. The Arrizo 8 firmware/protocol report was turned into a regression matrix with synthetic iAP2 and diagnostic-timing tests; no new device acceptance.
- **Known issue — Arrizo 8 re-entry (reported 2026-11-06):** after the Chery Arrizo 8 head unit leaves CarPlay for its own UI and the user re-enters, audio and steering-wheel controls were reported dead. The attached 0.1.6-debug report ends with the head unit borrowing both the main screen and main audio and then the Wi-Fi/Bluetooth link dropping; it does not cover the re-entry itself. This is under investigation, not reproduced or fixed, and the screen-suspend/audio-arbitration paths remain unconfirmed on this car. The new auto-play switch is also not vehicle-tested.
- **Validation:** 899 JVM tests and 24 remote bridge tests, plus `spotlessCheck`, `lintStandardDebug` and `assembleStandardDebug`, passed locally; the debug APK reports `0.1.6-debug` (versionCode 1060000). Python and Node tests were not rerun, and no vehicle was used. The user-reported DiPlay + Xiaomi 17 Pro Max run did not record versions or covered media items. The signed tag workflow additionally runs `lintStandardRelease` and `assembleStandardRelease`.

### 简体中文
- **车机持有主屏时的屏幕视频：** CarPlay 资源仲裁判定主屏归车机或正被车机借用（原车界面、倒车影像）时，丢弃全部视频帧（包括 IDR）；屏幕流 socket、CarWith、iAP2、音频与 keepAlive 保持运行。主屏归还后重发参数集，等到新的 IDR 才恢复输出，关键帧请求每秒重试。报告里的 `SCREEN_OUTPUT` 事件与 `screenSuspended` 字段区分“主动暂停”和“传输停滞”。借用状态单独记录，因此永久 TAKE 之后的 BORROW 同样受 `unborrowConstraint` 约束，`requestUI` 不会抢走倒车画面。转码管线在完全暂停时停止吃帧；归属读取失败时按车机持有处理（fail-closed）。
- **主音频仲裁：** 音频 SETUP 前先把 `mainAudio` 报归手机（与 iPhone 时序一致），并遵守 `takeConstraint` / `unborrowConstraint`。车机以高于 userInitiated 的约束持有或借用主音频（如倒车提示音）时不发 SETUP，也不写入“格式不兼容”记忆；`changeModes` 归还后再重试一次。claim 被拒不再记为 `AUDIO_UNAVAILABLE`，重试也不再跨 SETUP 持有会话锁；连接、动态补启和重试三条路径共用同一个“启动音频并补 RECORD”的辅助函数。
- **上车自动播放音乐开关：** 设置新增「上车自动播放音乐」（默认开）。关闭后，CarWith 启动后的前 5 秒忽略车机发来的播放键，15 秒内若有音乐自行开始播放则暂停一次；连接前已在播放的音乐保持不变，之后在车机上手动播放正常。识别自行开始的播放需要通知使用权；未授权时只保留按键拦截窗口。
- **手机端 SDP 生命周期：** 两项 iAP2/CarPlay SDP-RFCOMM 公告成组管理，任一监听结束即撤销另一项；用户仍请求连接时，根据共享蓝牙状态重新发布。用户停止、新一轮连接或再次关闭蓝牙都会取消恢复，自动恢复最多三次。UUID、iAP2/认证、CHERY/RECORD 与媒体策略未改变。HyperOS 3（API 36）与 HyperOS 4（API 37）模拟器覆盖了注册、后台返回与蓝牙重开恢复；API 33/35 的结果不能算通过。
- **CarWith 入口诊断：** 新增入口阶段诊断与通知探测，在无 root 的情况下记录七个 CarLife 端口为何没有出现（入口未创建、服务未启动、连接状态被重置），支持报告会带上阶段与探测结果。艾瑞泽 8 的固件/协议报告转为回归矩阵，补充合成 iAP2 与诊断时序测试；没有新的设备验收。
- **已知缺陷 — 艾瑞泽 8 重新进入 CarPlay（2026-11-06 反馈）：** 奇瑞艾瑞泽 8 车机返回原车界面后重新进入 CarPlay，用户反馈声音与方向盘控制失效。随附的 0.1.6-debug 报告在车机借用主屏与主音频后、Wi-Fi/蓝牙链路断开处结束，没有覆盖重新进入后的时段；问题尚在排查，未复现、未修复，屏幕暂停与主音频仲裁路径也未在该车上确认。新增的上车自动播放开关同样未实车验证。
- **验证：** 899 项 JVM 测试、24 项 remote 调试桥测试，以及 `spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 在本地通过；debug APK 为 `0.1.6-debug`（versionCode 1060000）。未重跑 Python 与 Node 测试，未使用实车。用户反馈的小米 17 Pro Max + DiPlay 组合未记录版本与具体验证项。签名的 tag 工作流还会运行 `lintStandardRelease` 与 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.5-test.3...v0.1.6](https://github.com/wangxso/mcarplay/compare/v0.1.5-test.3...v0.1.6)

## [v0.1.5-test.3] - 2026-11-05

> Experimental prerelease on top of v0.1.5-test.2: fixes the home-page vehicle profile dialog, which showed no choices in test.2. Everything else in test.2 is unchanged and still has not been tried in a vehicle; DiPlay, WinPlay, macplay and Chery Arrizo 8 regressions are still pending. This does not establish real-vehicle compatibility.
> 在 v0.1.5-test.2 之上的实验性预发布：修复首页「车型适配」对话框（test.2 里不显示任何选项）。test.2 的其余改动不变，仍未上车验证；DiPlay、WinPlay、macplay、艾瑞泽 8 的回归尚未进行，不代表实车兼容。

### English
- **Fix:** the home-page "Vehicle profile" dialog (v0.1.5-test.2) showed only its title and the OK button, so no profile could be picked and the Passat experiments, which need the Volkswagen profile, could not be enabled. The hint text now sits in the dialog title and the list of profiles is shown again. Checked on an emulator (HyperOS_3): all seven options appear, choosing Volkswagen updates the home row and is stored.
- Not covered: the Passat experiment row in Display settings and the strategies' effect at runtime were not exercised (no head unit on the emulator), and nothing here has been tried in a car. The test.2 notes on the manual vehicle profile, the Passat experiments and the CarWith "return to car" handler still apply.
- Validation: 839 JVM tests and 24 remote bridge tests, plus `spotlessCheck`, `lintStandardDebug` and `assembleStandardDebug`, passed locally. Python and Node tests were not rerun for this entry. The signed tag workflow additionally runs `lintStandardRelease` and `assembleStandardRelease`.

### 简体中文
- **修复：** 首页「车型适配」对话框（v0.1.5-test.2）只显示标题和「确定」，无法选择车型，需要「大众」车型的帕萨特实验也就无法开启。现在说明文字放在对话框标题里，车型列表重新显示。已在模拟器（HyperOS_3）上检查：七个选项都显示，选「大众」后首页一行更新并已保存。
- 未覆盖：显示设置里的帕萨特实验一行和各策略的实际效果没有测过（模拟器没有车机），也都没有上车验证。test.2 里关于手动车型适配、帕萨特实验和 CarWith「返回车机」的说明仍然适用。
- 验证：839 项 JVM 测试、24 项 remote 调试桥测试，以及 `spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 在本地通过。本条目未重跑 Python 与 Node 测试。签名的 tag 工作流还会运行 `lintStandardRelease` 和 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.5-test.2...v0.1.5-test.3](https://github.com/wangxso/mcarplay/compare/v0.1.5-test.2...v0.1.5-test.3)

## [v0.1.5-test.2] - 2026-11-05

> Experimental prerelease on top of v0.1.5-test.1: a manual vehicle profile, three Passat experiment strategies and a first "return to car" handler. None of it has been tried in a vehicle; DiPlay, WinPlay, macplay and Chery Arrizo 8 regressions are still pending. This does not establish real-vehicle compatibility.
> 在 v0.1.5-test.1 之上的实验性预发布：手动车型适配、三个帕萨特实验策略和首版「返回车机」处理。均未上车验证；DiPlay、WinPlay、macplay、艾瑞泽 8 的回归尚未进行，不代表实车兼容。

### English
- **Manual vehicle profile:** the home page has a "Vehicle profile" row (Auto by default, Generic, Chery Arrizo 8, Volkswagen, WinPlay, DiPlay, Audi classic MIB3). The choice layers existing registered exceptions on top of the detected policy and shows as `manual.*` tags in the `COMPAT:` log; it applies from the next connection. Manual WinPlay and DiPlay skip the firmware checks of automatic detection. The choice persists, so set it back to Auto when you change receiver.
- **Passat "return to CarPlay" experiments:** Passat 2025 (`VW4211`) only sometimes re-enters CarPlay after returning to the native UI. Display settings gain a pick-one experiment (off by default) that runs only when the vehicle profile is set to Volkswagen: rebuild the screen stream once if the car shows no touch and asks for no key frame within 3 s; end the session after two such failures in a row; or never rebuild the screen stream on an icon tap. Logs use the `PASSAT:` prefix. The no-reaction check also holds when the user does not touch the screen, so it can misfire, "disconnect on fail" most of all. Try one at a time and record successes per attempts.
- **CarWith "return to car":** CarLife command `0x10021`, seen about 110 ms after tapping the button in a DiPlay (BYD) report, now hands the main screen and main audio back to the head unit via `modesChanged`; tapping the CarPlay icon can still retake them. The command's meaning is inferred from timing only. Do not treat the button as working until confirmed in a car.
- Validation: 839 JVM tests and 24 remote bridge tests, plus `spotlessCheck`, `lintStandardDebug` and `assembleStandardDebug`, passed locally. Python and Node tests were not rerun for this entry. The signed tag workflow additionally runs `lintStandardRelease` and `assembleStandardRelease`.

### 简体中文
- **手动车型适配：** 首页新增「车型适配」一行（默认自动，另有通用、奇瑞艾瑞泽 8、大众、WinPlay、DiPlay、奥迪经典 MIB3）。所选项在自动判定结果上叠加已登记的例外规则，`COMPAT:` 日志里显示为 `manual.*` 标签，下次连接生效。手动选 WinPlay、DiPlay 会跳过自动判定的固件核对。选择会保留，换接收端时请改回自动。
- **帕萨特「回主界面再进 CarPlay」实验：** 帕萨特 2025（`VW4211`）回原车主界面后再进 CarPlay 只是有概率成功。显示设置新增四选一实验（默认关），仅当车型适配选了「大众」时执行：拿回主屏 3 秒内车机无触控也无要帧则重建一次主屏流；连续两次无反应就结束本轮；或点图标时不重建主屏流。日志前缀 `PASSAT:`。「无反应」判据在用户没碰屏时也成立，可能误判，「失败断开」尤甚。请每次只选一个，记录成功次数/总次数。
- **CarWith「返回车机」：** DiPlay（比亚迪）报告里点按钮约 110 ms 后出现的 CarLife 命令 `0x10021`，现在会经 `modesChanged` 把主屏和主音频交还车机；之后点 CarPlay 图标仍可拿回。该命令含义仅凭时序推断。上车确认前不要认为按钮已可用。
- 验证：839 项 JVM 测试、24 项 remote 调试桥测试，以及 `spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 在本地通过。本条目未重跑 Python 与 Node 测试。签名的 tag 工作流还会运行 `lintStandardRelease` 和 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.5-test.1...v0.1.5-test.2](https://github.com/wangxso/mcarplay/compare/v0.1.5-test.1...v0.1.5-test.2)

## [v0.1.5-test.1] - 2026-11-05

> Experimental prerelease collecting the phone UI redesign, layered connection progress and three connection fixes since v0.1.4. Checked only by unit tests, an emulator and one Xiaomi phone; DiPlay, WinPlay, macplay and Chery Arrizo 8 regressions are still pending. This does not establish real-vehicle compatibility.
> 实验性预发布，汇总 v0.1.4 以来的手机端界面重构、分层连接进度和三项连接修复。只做过单元测试、模拟器和一台小米手机检查；DiPlay、WinPlay、macplay、艾瑞泽 8 的回归尚未进行，不代表实车兼容。

### English
- **Phone UI redesign:** three tabs (Connect, Settings, Diagnostics), Apple-style tokens that follow the system light/dark mode, a status dot instead of the large car illustration on the home page, and transparent status and gesture bars. The diagnostics hint and export button appear only once a connection record exists.
- **Removed the CarDeck virtual-display desktop** (Dock, Grid, wallpaper and their settings), which the CarWith path never reached. The car display settings panel stays. HID arrow and knob keys are now only logged, because the CarWith stream carries no arrow keys.
- **Layered connection progress:** the main card shows a stepper over 16 phone-side milestones (iAP2, Wi-Fi, ctrl invite, AirPlay pairing, SETUP/RECORD, first frames) with the first missing step of the current layer. Support reports gain `STAGE_DURATIONS`, `MILESTONES` and `BLOCKED_AT` lines.
- Pairing: `MaxPeers` and `MaxTries` rejections, and an Authentication rejection of the re-registration pair-setup after the saved trust was refused, now end the 120 s pairing window at once with a hint instead of repeating the same failure. TLV `Backoff` waits 5 s.
- VW head units (model `VWxxxx`, such as ID7 `VW4131` and Passat 2025 `VW4211`): a ctrl invite while streaming now retires the session and reconnects to the same endpoint; invites within 15 s after a reconnect are ignored. Other receivers keep logging only. Not yet tested in a car.
- On an orderly disconnect, send one `0xEA01` StopEASession per started protocol (same parameters as `0xEA00`) before closing the Bluetooth link, so the head unit no longer has to time the EA sessions out. Not yet tested in a car.
- mDNS fallback: when no receiver is found, the head unit's hotspot gateway now prefers IPv4 default routes, drops unspecified addresses, and lists the other candidates in the log. Not yet tested in a car.
- Diagnostics: unhandled CarLife commands are logged with kind, length and field shape, to trace CarWith's "return to car" button. That button still does not hand the head-unit screen back.
- `remote` debug build only: export recent CarWith/CarLife system logs, service dumps and listener state, through Shizuku or `READ_LOGS`/`DUMP` granted over ADB; no root.
- Validation: 827 JVM tests, 24 remote bridge tests, 56 Python tests and 20 Node tests, plus `spotlessCheck`, `lintStandardDebug` and `assembleStandardDebug`, passed locally. The signed tag workflow additionally runs `lintStandardRelease` and `assembleStandardRelease`.

### 简体中文
- **手机端界面重构：** 改为「连接 / 设置 / 诊断」三标签，Apple 风格令牌并跟随系统浅/深色；首页用状态圆点取代大车图；状态栏与手势栏透明。诊断提示与导出按钮只在已有连接记录时出现。
- **移除 CarDeck 虚拟屏桌面**（Dock、Grid、壁纸及相关设置），现行 CarWith 路径无法到达它；「车机显示」设置面板保留。因 CarWith 码流不带方向键，HID 方向键/旋钮现在只记日志。
- **分层连接进度：** 主卡片用步骤条展示手机侧 16 个里程碑（iAP2、Wi-Fi、ctrl 邀请、AirPlay 配对、SETUP/RECORD、首帧），并标出当前层缺失的第一步。诊断报告新增 `STAGE_DURATIONS`、`MILESTONES`、`BLOCKED_AT` 行。
- 配对：`MaxPeers`、`MaxTries` 拒绝，以及已保存信任被拒后重新注册 pair-setup 收到的 Authentication 拒绝，现在会立即结束 120 秒配对窗口并给出提示，不再重复同一失败；TLV `Backoff` 等待 5 秒。
- 大众车机（型号 `VWxxxx`，如 ID7 `VW4131`、帕萨特 2025 `VW4211`）：推流中收到 ctrl 邀请时，退役当前会话并重连同一地址；重连后 15 秒内的邀请忽略。其他车机仍只记日志。尚未上车验证。
- 有序断开时，在关闭蓝牙链路前对每个已启动协议发送一次 `0xEA01` StopEASession（参数同 `0xEA00`），车机不必再等 EA 会话超时。尚未上车验证。
- mDNS 兜底：找不到接收端时，车机热点网关优先选 IPv4 默认路由，剔除未指定地址，并在日志里列出其余候选。尚未上车验证。
- 诊断：未识别的 CarLife 命令会记录 kind、长度和字段形状，用于追查 CarWith 的「返回车机」按钮；该按钮仍然无法把车机屏幕交还车机。
- 仅 `remote` 调试版：导出最近的 CarWith/CarLife 系统日志、服务转储和监听状态，通过 Shizuku 或 ADB 授予的 `READ_LOGS`/`DUMP`，无需 root。
- 验证：827 项 JVM 测试、24 项 remote 调试桥测试、56 项 Python 测试、20 项 Node 测试，以及 `spotlessCheck`、`lintStandardDebug`、`assembleStandardDebug` 在本地通过。签名的 tag 工作流还会运行 `lintStandardRelease` 和 `assembleStandardRelease`。

Full changes / 完整变更: [v0.1.4...v0.1.5-test.1](https://github.com/wangxso/mcarplay/compare/v0.1.4...v0.1.5-test.1)

## [v0.1.4] - 2026-11-04

> Stable release collecting the VW Passat 2025, Chery Arrizo 8, steering-key and Bluetooth auto-connect work since v0.1.3. Only WinPlay was regressed on the final build. The latest Passat and Arrizo 8 candidates, DiPlay and macplay were not retested on it, and the validated vehicle scope is still the manual Chery Arrizo 8 path of v0.1.3.
> 正式版，汇总 v0.1.3 以来大众帕萨特 2025、奇瑞艾瑞泽 8、方向盘按键与蓝牙自动连接的改动。最终构建只在 WinPlay 上回归；帕萨特与艾瑞泽 8 的最新候选、DiPlay 和 macplay 未在此构建上复测，已验证的实车范围仍是 v0.1.3 的奇瑞艾瑞泽 8 手动连接路径。

### English
- VW Passat 2025 (`VW4211`, AirPlay `320.17.3`): try head units whose SDP omits the iAP2 accessory service, keep iAP2 alive when the ctrl invite arrives before the Wi-Fi credentials, and count the invite and mDNS windows from confirmed advert visibility. Audio enabling now runs off the main thread. An earlier build showed picture and touch on this car on 2026-11-01; enabling audio there once reset the session.
- Manual disconnect: a manual stop sets a 30-second cooldown for that receiver, so the head unit's Bluetooth ACL can no longer restart the connection half a second later; tapping Connect overrides it. Screen and session TEARDOWN are sent in the background before Bluetooth and Wi-Fi are released, and a new start waits for the old cleanup.
- Pairing reuse: after a full pairing, the receiver identity is saved only once its signature and pair-verify succeed, and later connections go straight to pair-verify. Only an explicit authentication error clears that trust; EOF, HTTP 403 and busy responses keep it.
- Returning from the head unit's own screen: track real screen ownership. When the receiver took the screen mid-session, the next `requestUI` rebuilds only the screen stream (TEARDOWN, SETUP and RECORD for the same display) while CarWith, audio and the control session keep running. Transcoding is used only when the source and output sizes differ and the receiver keeps asking for key frames.
- Chery Arrizo 8: use a single 32-byte MFi challenge and the iPhone's request headers, wait for the head unit to connect back after fast outbound Bluetooth failures, send RECORD at most once per control connection on `CHERY / Tiggo / srcvers 320.17.7`, and stop heartbeats and new requests before an orderly teardown. A recorded run authenticated in about 0.5 s and showed picture about 12 s after tapping; the single-RECORD and shutdown changes have not been retested in the car.
- Steering-wheel media keys: bitmap and array HID reports are expanded from the descriptor and fire once per press, repeating every 1.5 s while held. Previous/next go to CarWith; other keys go to the active media session. On the Arrizo 8, each of eight presses fired once; whether the track actually changed was not confirmed.
- Lock screen: log screen off/on, unlock, Doze and battery-optimisation state during a session, and ask once before connecting when mcarplay is not exempt from battery optimisation.
- Bluetooth auto-connect: outbound probing now runs only while the head unit's ACL is connected, for 3 minutes after a Connect tap or an ACL auto-start, or for 2 minutes after the stream ends, instead of all night after the car is switched off. Head units are also recognized by Bluetooth device class (car audio, handsfree), and `Cloudrive` and `VW BT` were added to the name keywords; headsets and wearables are excluded. Auto-connect stage timing is logged from the head unit's ACL. Not verified in a car.
- CarWith entry: support current CarWith and older builds without `CarlifeAdbActivity`. mcarplay attaches to channels that are already running, then tries the public entry, then the built-in service when root or a Shizuku UID 0 process is confirmed, and otherwise opens CarWith's settings page. Emulator runs cover these paths; the final commit was not rerun on the emulator matrix or a physical phone.
- Diagnostics: logs and support reports now record the pairing stage and reuse, TEARDOWN responses, screen recovery, receiver events, stream timing and Bluetooth stage timing.
- Tools and documentation: a QQ bot that diagnoses uploaded support reports; a read-only, redacted debug-bridge log API and viewer; duplicate-free log upload in the `remote` debug variant; a HyperOS OS1–OS4 CarWith compatibility matrix; the vehicle coverage table and the README output gallery.
- Validation: 808 JVM tests plus 20 remote bridge tests, 54 Python tests and 20 Node tests; Spotless, standard debug lint and build, standard release lint, remote debug lint and build passed. On 2026-11-04 the merged build was regressed on a WinPlay bench: picture for about 4 minutes, working touch, and sound for the music played in the final seconds. DiPlay, macplay, the VW Passat 2025 and the Chery Arrizo 8 were not retested on this build.

### 简体中文
- 大众帕萨特 2025（`VW4211`，AirPlay `320.17.3`）：SDP 未声明 iAP2 配件服务的车机也会尝试连接；ctrl 邀请先于 Wi-Fi 凭据到达时保持 iAP2；邀请与 mDNS 等待窗口从确认看到广播起算。开启音频改到主线程之外执行。早期构建 2026-11-01 在该车上出画并可触控；当时开启声音曾使会话被车机重置。
- 手动断开：手动停止后对该接收端记 30 秒冷却，车机蓝牙 ACL 不会再在半秒后自动重新拉起连接；手动点「连接」可解除冷却。屏幕流与会话 TEARDOWN 在后台发送后再释放蓝牙和 Wi-Fi，新连接等旧清理结束再开始。
- 配对复用：完整配对后，只有签名与 pair-verify 都通过才保存接收端身份，之后直接 pair-verify。只有明确的认证错误会清除信任；EOF、HTTP 403 和忙碌应答保留信任。
- 从车机原厂界面返回：记录真实的屏幕归属。车机在会话中接管屏幕后，下一次 `requestUI` 只重建屏幕流（同一显示的 TEARDOWN、SETUP、RECORD），CarWith、音频与控制会话保持运行。只有源与输出尺寸不同且车机持续要关键帧时才转码。
- 奇瑞艾瑞泽 8：MFi 固定使用一次 32 字节挑战和 iPhone 的请求头；手机主动蓝牙连接快速失败后等车机回连；`CHERY / Tiggo / srcvers 320.17.7` 每条控制连接最多发一次 RECORD；有序断开前先停心跳与新请求。已记录的一次实车运行约 0.5 秒完成认证、点击后约 12 秒出画；单次 RECORD 与断开改动尚未上车复测。
- 方向盘媒体键：按 HID 描述符展开位图与数组报文，每次按下只触发一次，按住每 1.5 秒连发。上一曲/下一曲交给 CarWith，其余按键交给当前媒体会话。艾瑞泽 8 上 8 次按键各触发一次；是否实际切歌未确认。
- 锁屏：会话期间记录息屏/亮屏、解锁、Doze 与电池优化状态；mcarplay 未豁免电池优化时，连接前提示一次。
- 蓝牙自动连接：出站探测只在车机 ACL 已连上、点「连接」或 ACL 自动拉起后 3 分钟内、推流结束后 2 分钟内进行，车辆熄火后不再整夜探测。车机除名称外也按蓝牙设备类别（车载音响、免提）识别，名称关键词新增 `Cloudrive` 与 `VW BT`；耳机与可穿戴设备排除在外。按车机 ACL 记录自动连接各阶段耗时。未在车上验证。
- CarWith 入口：同时支持当前 CarWith 与没有 `CarlifeAdbActivity` 的旧版。先附着已在运行的通道，再尝试公开入口；确认 root 或 Shizuku 为 UID 0 时启动内置服务，否则打开 CarWith 设置页。模拟器结果覆盖这些路径；最终提交未在模拟器矩阵或实体手机上重跑。
- 诊断：日志与诊断报告新增配对阶段与复用、TEARDOWN 应答、屏幕恢复、车机事件、码流时序和蓝牙阶段耗时。
- 工具与文档：可诊断上传报告的 QQ 机器人；只读、脱敏的调试桥日志 API 与查看页；`remote` 调试版日志上传去重；HyperOS OS1–OS4 CarWith 兼容矩阵；车机覆盖表与 README 效果图。
- 验证：808 项 JVM 测试及 20 项 remote 调试桥测试、54 项 Python 测试、20 项 Node 测试，以及 Spotless、standard debug lint 与构建、standard release lint 和 remote debug lint 与构建均通过。2026-11-04 合并构建在 WinPlay 台架回归：约 4 分钟画面、触控正常，最后几秒播放的音乐有声。DiPlay、macplay、大众帕萨特 2025 与奇瑞艾瑞泽 8 未在此构建上复测。

Full changes / 完整变更: [v0.1.3...v0.1.4](https://github.com/wangxso/mcarplay/compare/v0.1.3...v0.1.4)

## [v0.1.3] - 2026-10-31

> First stable release for the manually initiated wireless path validated on the recorded Xiaomi phone and Chery head-unit firmware. Manual phone locking can still end a session; automatic initiation, full cold-start behavior and broader steering-wheel control are not release promises.
> 首个正式版，验证范围限定于已记录的小米手机与奇瑞车机固件上的手动发起无线连接路径。手动锁屏仍可能结束会话；自动触发、完整冷启动及更完整的方向盘控制不在本版承诺范围内。

### English
- Advertise the phone's CarPlay capability alongside its iAP2 Bluetooth service while connecting, and remove both records on stop. Roll back the transport record if capability registration fails. Clarify that a missing receiver-side `…caff` service does not rule out head-unit-initiated CarPlay.
- On a 2022 Chery Arrizo 8 with firmware `M1E_IC2172/82_03_21.387_250619_R`, the remote debug candidate connected wirelessly after the user selected the phone in the head unit's Bluetooth list. The user reported about two hours of normal use, with one phone-lock-triggered exit followed by successful direct reconnection without restarting the head unit. Remote logs now confirm two media sessions totaling about 107 minutes, the longest about 99 minutes, with reconnection to the first video frame in about 26 seconds. The user confirmed the first exit followed phone locking and the final exit ended the test. Sender audio timing showed no accumulated lag; this is not a direct measurement of playback latency. Phone-lock behavior, automatic initiation, full cold-start behavior and a previously observed receiver AirPlay crash after disconnection remain unresolved.
- Validation: 601 JVM tests, 26 Python tests, Spotless, standard debug lint and build, standard release lint, and remote debug lint and build passed.

### 简体中文
- 连接期间在 iAP2 蓝牙服务之外公告手机的 CarPlay 能力，停止时同时撤销；能力公告注册失败时回收传输记录。澄清接收端未声明 `…caff` 不代表不能由车机主动发起 CarPlay。
- 2022 款奇瑞艾瑞泽 8（固件 `M1E_IC2172/82_03_21.387_250619_R`）在车机蓝牙列表手动点手机后，remote debug 修复候选无线连上；用户确认约两小时使用无其他异常，一次手动锁屏退出后可直接重新连接，无需重启中控。remote 日志已确认两轮媒体累计约 107 分钟、最长约 99 分钟，锁屏退出后约 26 秒重新出画；用户确认末次退出为结束测试。发送端音频时间轴未见累计落后，此项不是实际扬声器延迟测量。锁屏退出、自动触发、完整冷启动及此前断开后的车机 AirPlay 崩溃仍未解决。
- 验证：601 项 JVM 测试、26 项 Python 测试、Spotless、standard debug lint 与构建、standard release lint、remote debug lint 与构建均通过。

Full changes / 完整变更: [v0.1.3-test.4...v0.1.3](https://github.com/wangxso/mcarplay/compare/v0.1.3-test.4...v0.1.3)

## [v0.1.3-test.4] - 2026-10-30

> Experimental fix prerelease. Audio mixing and gap filling were tested separately on WinPlay 1.2.5; their combined build and live duck-level adjustment still need device validation. This does not establish real-car compatibility.
> 实验性修复预发布。混音与断流补静音已分别在 WinPlay 1.2.5 验证；组合构建及连接中调整压低音量仍待实机验证，不代表实车兼容。

### English
- Keep the external CarWith audio RTP timeline aligned with elapsed time across upstream stalls: after the first real frame, fill gaps with encoded silence after a 120 ms grace period; skip overdue slots if the sender thread falls more than one second behind. This addresses persistent silence after navigation or short interruptions. In the 20:26–20:48 WinPlay 1.2.5 bench window, the user confirmed normal sound after navigation, pause/resume, track changes and reconnection; sender logs recorded 2,846 silence frames, no skipped slots and no accumulated timeline lag. These results cover the gap-fill build, separately from the mixing build below.
- Add **界面语言 / Language**: the interface can switch between Simplified Chinese (the default, regardless of the system language) and English, covering the main screen, dialogs, car settings, the detection panel, the update page, notifications, the car dashboard and the disclaimer. Android 13 and later also list both languages in the system per-app language settings. Logs, diagnostic reports and protocol fields stay in Chinese.
- After each update, the first launch shows that version's release notes in the chosen language, from the `CHANGELOG.md` entry bundled into the APK; validation lines are omitted, and a fresh install shows the disclaimer instead. The update page also shows only the chosen language's half of the release notes.
- When a target head unit is selected, log once per connection start which Bluetooth services it advertises over SDP and whether the wireless CarPlay iAP2 service (`…caff`) is among them, so a head unit that lacks wireless CarPlay can be told apart from one that is not in its pairing window. An SDP timeout is reported as undetermined, not as missing.
- Navigation prompts over music: CarWith's navigation (9241) and voice (9242) audio is now mixed on the phone with the music (9240) into the one negotiated AirPlay stream. The music fades to -15 dB over 250 ms before a prompt and back over 400 ms after it, instead of being dropped for 500 ms after every prompt packet. Those drops left holes in the RTP timeline; on WinPlay 1.2.5 the music went silent for the rest of the session after the first prompt. Mixing happens before encoding, so the AAC-LC → PCM fallback is unchanged. Bench-tested on WinPlay 1.2.5 with a Xiaomi 17 Pro Max (2026-10-30): music was lowered during prompts and came back afterwards. DiPlay, MacPlay and real cars are not verified. See `docs/AUDIO-DUCKING.md`.
- Add **Music volume during navigation** under car settings → Display (0 to -30 dB, default -15 dB); changes apply immediately while connected. Values other than -15 dB are not verified on device.
- Make live duck-level handoff atomic so the audio worker cannot discard a newer setting while consuming an older one. Stabilize the discovery port-release test by retrying connection resets while still requiring connection refusal to pass.
- Validation: 598 JVM tests and 26 Python tests, `spotlessCheck`, `lintStandardDebug`, `lintStandardRelease`, `assembleStandardDebug`, `lintRemoteDebug` and `assembleRemoteDebug` passed. The signed tag workflow also runs release checks and verifies the APK signature. The combined mixing/gap-fill build, live duck-level adjustment, SDP log, language switching and the release-notes popup are not yet verified on device.

### 简体中文
- CarWith 外部音频断流时保持 RTP 时间轴跟随实际经过时间：首个真实帧之后，超过 120ms 宽限仍缺数据就补编码静音；发送线程落后超过 1 秒时跳过过期帧槽，处理导航或短暂中断后持续无声的问题。20:26–20:48 的 WinPlay 1.2.5 台架中，用户确认导航、暂停恢复、换曲和重连后声音正常；日志累计补静音 2846 帧、跳帧 0，未见时间轴累计落后。该结果来自补静音构建，与下述混音构建分别验证。
- 新增 **界面语言**：界面可在简体中文（默认，不跟随系统语言）和英文之间切换，覆盖首页、各类弹窗、车机设置、检测面板、更新页、通知、车机仪表盘和免责声明；Android 13 及以上也会出现在系统「应用语言」设置中。日志、诊断报告和协议字段保持中文。
- 每次更新后首次打开，按所选语言弹出该版本的更新内容，来源为打包进 APK 的 `CHANGELOG.md` 条目，不显示验证条目；全新安装则先显示免责声明。更新页的发行说明也只显示所选语言那一半。
- 指定目标车机时，每次启动连接记录一次它通过 SDP 声明的蓝牙服务，以及其中是否有无线 CarPlay 的 iAP2 服务（`…caff`），用于区分「车机不支持无线 CarPlay」与「支持但未进入配对窗口」。SDP 超时记为「未确定」，不记为没有。
- 音乐中插入导航提示：CarWith 的导航（9241）与语音（9242）音频现在在手机侧与音乐（9240）混成唯一一条已协商的 AirPlay 音频流，提示前音乐在 250ms 内淡到 -15dB、结束后 400ms 内淡回，不再在每个提示包后丢弃 500ms 音乐。被丢的样本会在 RTP 时间线上留下空洞，WinPlay 1.2.5 上表现为首次导航提示后整个会话无声。混音在编码之前，AAC-LC → PCM 降级不变。已在 WinPlay 1.2.5 + 小米 17 Pro Max 台架验证（2026-10-30）：提示期间音乐压低、结束后恢复；DiPlay、MacPlay 与真实车机未验证。详见 `docs/AUDIO-DUCKING.md`。
- 新增 **车机设置 → 显示 → 导航时音乐音量**（0 至 -30dB，默认 -15dB），连接中调整立即生效；-15dB 以外的取值未实机验证。
- 音量设置改为原子交接，避免音频线程处理旧值时丢掉刚更新的设置。发现服务端口释放测试遇到连接重置时重试，仍要求连接被拒绝才判定通过，减少 CI 偶发失败。
- 验证：598 项 JVM 测试、26 项 Python 测试、`spotlessCheck`、`lintStandardDebug`、`lintStandardRelease`、`assembleStandardDebug`、`lintRemoteDebug` 和 `assembleRemoteDebug` 均通过。签名标签工作流另执行发布检查及 APK 签名校验。混音与补静音的组合构建、连接中调整压低音量、SDP 日志、语言切换和更新内容弹窗尚未实机验证。

Full changes / 完整变更: [v0.1.3-test.3...v0.1.3-test.4](https://github.com/wangxso/mcarplay/compare/v0.1.3-test.3...v0.1.3-test.4)

## [v0.1.3-test.3] - 2026-10-29

> Experimental prerelease: lets phones without Shizuku supply their real Bluetooth address; the new address flow has not been verified on device and this does not establish real-car compatibility.
> 实验性预发布：未使用 Shizuku 的手机也能提供真实蓝牙地址；新的地址流程尚未实机验证，不代表实车兼容。

### English
- Add **本机蓝牙地址** to the connection checklist: receivers such as WinPlay check the phone's real Bluetooth address, which Android hides from ordinary apps. A live Shizuku (or system settings) read wins and is now saved for later sessions without Shizuku; otherwise a manually entered address is used. Entries are validated (placeholder, random, multicast and malformed addresses are rejected), and logs and the support report state the source (`bluetooth.identitySource`) without the address.
- When Shizuku is not ready and no address has been entered or saved, **启动连接** now asks for the phone's real Bluetooth address first, explains where to find it, and continues the connection after it is saved. **仍然连接** keeps the previous behavior.
- README: native video at the receiver's aspect ratio, touch on DiPlay and WinPlay 1.2.5, media keys, the 25-minute WinPlay run, and WinPlay as a bench receiver.
- Validation: 546 JVM tests, 26 Python tests, `spotlessCheck`, `lintStandardDebug`, `lintStandardRelease`, `assembleStandardRelease` and `assembleRemoteDebug` passed. The manual address flow and the new prompt are not yet verified on device.

### 简体中文
- 「连接准备」新增 **本机蓝牙地址**：WinPlay 等接收端会核对手机真实蓝牙地址，而 Android 不让普通应用读取。Shizuku（或系统设置）实时读取优先，并会保存下来供之后没有 Shizuku 时使用；否则使用手动填写的地址。填写会校验格式（拒绝占位、随机、组播及格式错误的地址），日志与诊断报告只记录来源（`bluetooth.identitySource`），不记录地址本身。
- Shizuku 未就绪、且没有手动填写或保存过地址时，点 **启动连接** 会先提示填写本机真实蓝牙地址并说明查找位置，保存后自动继续连接；选 **仍然连接** 则与以前相同。
- README：更新原生视频按接收端宽高比编码、DiPlay 与 WinPlay 1.2.5 触控、媒体键、WinPlay 约 25 分钟运行，以及 WinPlay 桌面测试说明。
- 验证：546 项 JVM 测试、26 项 Python 测试、`spotlessCheck`、`lintStandardDebug`、`lintStandardRelease`、`assembleStandardRelease` 和 `assembleRemoteDebug` 均通过。手动地址流程与新提示尚未实机验证。

Full changes / 完整变更: [v0.1.3-test.2...v0.1.3-test.3](https://github.com/wangxso/mcarplay/compare/v0.1.3-test.2...v0.1.3-test.3)

## [v0.1.3-test.2] - 2026-10-27

> Experimental prerelease: validated on WinPlay 1.2.5 with a Xiaomi phone (release gate met); this does not establish real-car compatibility.
> 实验性预发布：已在 WinPlay 1.2.5 与小米手机上实机验证（满足发布门槛）；不代表实车兼容。

### English
- Fix no CarWith sound when Bluetooth auto-start races a manual start: the auto-start path no longer turns off sound when native CarWith audio is available. Log the first frame of each CarLife audio kind and count frames the parser drops, so a 0-packet session shows whether CarWith sent anything.
- Add **检测当前车机**: collect connection evidence, confirm picture/sound/touch, and atomically save device-specific settings locally. Try one explicit Bluetooth-stage alternative; limit fallback-port and `/info` method probes; reuse confirmed audio preferences only for matching capabilities. Cancellation preserves previous settings, unknown results stay unverified, and no model list or automatic upload is added.
- Treat WinPlay firmware 1.2.5 like 1.2.4: check the real Bluetooth identity before SETUP and keep the network session when WinPlay releases Bluetooth after network authentication. Other WinPlay versions stay conservative.
- Forward receiver next/previous media keys to CarWith, and request a CarWith encode size that keeps the receiver's aspect ratio.
- Add two opt-in compatibility fallbacks in **车机设置 → 显示**, both off by default: retry with an unencrypted session after an ordinary pairing failure, and try the PCM 48 kHz audio baseline when the receiver lists no usable media format.
- Restyle the detection and update entries, the update page and the detection panel to match the app's dark settings style.
- The remote debug flavor logs phone, HyperOS, CarWith and CarLife versions when it connects to the debug server.
- Device validation (2026-10-27, Xiaomi 2509FPN0BC, HyperOS OS4.0, CarWith 4.0.20, Xiaomi CarLife 8.8.5): on WinPlay 1.2.5 with default settings (both fallbacks off, auto-connect on), picture, touch, music and navigation prompts reached the receiver; a session ran about 25 minutes after Bluetooth release; sessions reconnected after a manual disconnect and after manual network loss. Short WinPlay 1.2.4 and DiPlay runs also delivered picture and sound. The detection wizard's interactive flow and the new WinPlay 1.2.5 policy rule were not exercised on device. Details: `docs/CARWITH-ENTRY-FINDINGS.md`.
- Validation: 543 JVM tests, 26 Python tests, `spotlessCheck`, `lintStandardRelease` and `assembleStandardRelease` passed; `lintRemoteDebug` and `assembleRemoteDebug` passed earlier on this branch.

### 简体中文
- 修复蓝牙自动启动与手动启动相互覆盖导致 CarWith 无声：CarWith 原生音频可用时，自动启动不再关闭声音。CarLife 各音频帧类型首帧入日志，并统计解析器丢弃的帧，0 包会话可据此判断 CarWith 是否发送过数据。
- 新增 **检测当前车机**：收集连接证据，由用户确认画面／声音／触控后，按设备原子保存本地配置。蓝牙阶段可显式对照一次，端口及 `/info` 方法探测有界；音频偏好仅在能力匹配时复用。取消保留旧配置，未知结果保持未验证，无需车型列表，不自动上传。
- WinPlay 固件 1.2.5 与 1.2.4 采用相同处理：SETUP 前检查真实蓝牙身份，网络认证后 WinPlay 释放蓝牙时保留网络会话；其他 WinPlay 版本仍按保守策略。
- 接收端的上一曲／下一曲转发给 CarWith；向 CarWith 请求与接收端宽高比一致的编码尺寸。
- 在 **车机设置 → 显示** 新增两个兼容兜底开关，均默认关闭：普通配对失败后改用明文会话重试；接收端未声明可用的媒体音频格式时按 PCM 48kHz 基线尝试。
- 「检测当前车机」「检查更新」入口、更新页和检测面板改为与应用一致的深色设置风格。
- remote 调试版本连上调试服务器时自动记录手机、HyperOS、CarWith 与 CarLife 版本。
- 实机验证（2026-10-27，小米 2509FPN0BC、HyperOS OS4.0、CarWith 4.0.20、小米 CarLife 8.8.5）：WinPlay 1.2.5 默认设置（两个兜底开关关闭、「上车自动连接」开启）下，画面、触控、音乐和导航提示到达接收端；蓝牙释放后会话持续约 25 分钟；手动断开及手动断网后均能重连。WinPlay 1.2.4 与 DiPlay 短时实测亦出画面和声音。检测向导的实机交互及新的 WinPlay 1.2.5 策略规则未经实机验证。详见 `docs/CARWITH-ENTRY-FINDINGS.md`。
- 验证：543 项 JVM 测试、26 项 Python 测试、`spotlessCheck`、`lintStandardRelease` 和 `assembleStandardRelease` 均通过；`lintRemoteDebug` 与 `assembleRemoteDebug` 已在本分支此前通过。

Full changes / 完整变更: [v0.1.3-test.1...v0.1.3-test.2](https://github.com/wangxso/mcarplay/compare/v0.1.3-test.1...v0.1.3-test.2)

## [v0.1.3-test.1] - 2026-10-27

> Experimental prerelease: receiver policy and Wi-Fi/CarWith fixes passed offline checks; receiver-specific behavior and real-car media stability still need device validation.
> 实验性预发布：接收端策略及 Wi-Fi/CarWith 修复已通过离线检查；接收端专项行为和真实车机媒体稳定性仍待实机验证。

### English
- Add one receiver compatibility policy based on Bluetooth identity/firmware/EA, mDNS features/srcvers, AirPlay `/info` capabilities and current-session state. Pairing, Bluetooth handoff, recovery exceptions, audio selection and compatibility memory now follow the same endpoint evidence; unknown receivers remain conservative.
- Keep active Wi-Fi video sessions alive when a receiver releases Bluetooth after network handoff, and report automatic Bluetooth loss separately from a user disconnect.
- Stabilize same-LAN Wi-Fi and CarWith setup by refreshing stale network bindings and respecting system network-picker and join lifecycles.
- Advance the Android base version to `0.1.3` (`versionCode=1030000`); tagged builds identify `v0.1.3-test.1`.
- Validation: 493 JVM tests, 26 Python tests, `spotlessCheck`, `lintStandardRelease` and `assembleStandardRelease` passed. No new vehicle-compatibility claim is made; receiver behavior and full media regression still need device validation.

### 简体中文
- 新增统一接收端兼容策略，依据蓝牙身份/固件/EA、mDNS features/srcvers、AirPlay `/info` 能力及本轮会话状态，统一决定配对、蓝牙交接、恢复例外、音频选择和兼容记忆；未知接收端继续采用保守策略。
- 接收端完成网络交接并释放蓝牙时，保留仍在运行的 Wi-Fi 视频会话；诊断中区分蓝牙自动断开与用户主动断开。
- 通过刷新过期网络绑定并正确处理系统选网框和入网生命周期，提升同局域网 Wi-Fi 与 CarWith 启动流程的稳定性。
- Android 基础版本升级为 `0.1.3`（`versionCode=1030000`）；标签构建记录 `v0.1.3-test.1`。
- 验证：493 项 JVM 测试、26 项 Python 测试、`spotlessCheck`、`lintStandardRelease` 和 `assembleStandardRelease` 均通过。不新增实车兼容声明；接收端行为及完整媒体回归仍待实机验证。

Full changes / 完整变更: [v0.1.2-test.1...v0.1.3-test.1](https://github.com/wangxso/mcarplay/compare/v0.1.2-test.1...v0.1.3-test.1)

## [v0.1.2-test.1] - 2026-10-26

> Experimental prerelease: GitHub updates have passed offline validation;
> on-device installation, permissions and post-upgrade connection regression remain pending.
> 实验性预发布：GitHub 更新已通过离线验证；手机端安装、权限和升级后连接回归仍待完成。

### English
- Add a main-screen GitHub update flow with release notes, stable/preview channels, cancellable APK downloads and explicit Android installer confirmation.
- Verify download size/SHA-256, package/version, Android requirements and the installed signing certificate; refuse downgrades and standard APK updates for the remote flavor.
- Record release tags in tagged builds to compare preview iterations; explain when older/local builds lack enough metadata to compare the same base version.
- Advance the Android base version to `0.1.2` (`versionCode=1020000`) and record `v0.1.2-test.1` in the tagged APK. In-place upgrades require the same signing key.
- Document update behavior and device acceptance checks. On-device installation and connection regression remain pending.
- Offline validation: 449 JVM tests (37 update tests), 26 Python tests, formatting, standard debug/release lint and standard debug/release plus remote debug APK builds.

### 简体中文
- 首页新增 GitHub 更新入口：更新说明、正式/预发布频道、可取消 APK 下载，最后由用户在 Android 系统安装器确认。
- 检查大小/SHA-256、包名/版本、Android 要求及当前签名证书，阻止降级和 remote 版安装标准发行 APK。
- 标签构建记录发行标签以比较预发布先后；旧版/本地包缺少同基础版本比较信息时明确说明。
- Android 基础版本升级为 `0.1.2`（`versionCode=1020000`），标签 APK 记录 `v0.1.2-test.1`。覆盖升级须使用同一签名密钥。
- 补充更新机制与设备验收文档；手机端安装及连接回归仍待完成。
- 离线验证：449 项 JVM 测试（其中 37 项更新测试）、26 项 Python 测试、格式、standard debug/release lint、standard debug/release 与 remote debug APK 构建。

Full changes / 完整变更: [v0.1.1-test.2...v0.1.2-test.1](https://github.com/wangxso/mcarplay/compare/v0.1.1-test.2...v0.1.2-test.1)

## [v0.1.1-test.2] - 2026-10-26

> Experimental prerelease: diagnostics fixes have passed offline checks only;
> on-device permission prompts, concurrent self-test and Bluetooth-drop reporting remain to be verified.
> 实验性预发布：诊断修复仅完成离线验证，实机权限弹窗、自检与连接并行及蓝牙断开报告仍待确认。

### English
- Diagnostics: a Bluetooth link drop during Wi-Fi join, or an exception after it, is recorded as `BT_LINK_CLOSED` instead of a user stop; exceptions keep the stage-specific code (`SETUP_FAILED`, `CARWITH_FAILED`, …) instead of `CONNECTION_INCOMPLETE`.
- Diagnostics: CarWith self-tests use their own timeline (`track=self_test`), so a self-test and a CarPlay attempt no longer cancel each other's records.
- Diagnostics: showing a permission dialog is no longer recorded as a failed attempt; only a denial is (new code `WIFI_PERMISSION` for Android 13+).
- Diagnostics: a video stream that ends after frames were sent is recorded as a normal stop, not a failure.
- Reports: known names are replaced only as whole words, and a `name` label inside an identifier such as `serviceName=` is no longer treated as a name.
- Diagnostic records are written on a background thread, outside the timeline lock, so video, audio and UI threads no longer wait on disk writes.
- Validation: 412 JVM tests, 26 Python tests, formatting, Android lint and local APK builds passed. No new vehicle-compatibility claim is made.

### 简体中文
- 诊断：加入热点期间蓝牙链路断开（或随后发生异常）记为 `BT_LINK_CLOSED`，不再记成用户停止；异常保留阶段错误码（`SETUP_FAILED`、`CARWITH_FAILED` 等），不再统一记为 `CONNECTION_INCOMPLETE`。
- 诊断：CarWith 自检使用独立时间线（`track=self_test`），自检与 CarPlay 连接不再互相顶掉记录。
- 诊断：弹出权限对话框不再记为连接失败，只有拒绝授权才记录（Android 13+ 新增错误码 `WIFI_PERMISSION`）。
- 诊断：已发出视频帧后视频连接结束记为正常结束，不再算作失败。
- 报告：已知名称只按完整单词替换；`serviceName=` 这类标识符里的 `name` 不再被当作名称。
- 诊断记录改在后台线程、时间线锁外写盘，视频、音频和界面线程不再等待磁盘写入。
- 验证：412 项 JVM 测试、26 项 Python 测试、格式、Android lint 和本地 APK 构建通过；不新增实车适配声明。

Full changes / 完整变更: [v0.1.1-test.1...v0.1.1-test.2](https://github.com/wangxso/mcarplay/compare/v0.1.1-test.1...v0.1.1-test.2)

## [v0.1.1-test.1] - 2026-10-26

> Experimental prerelease: diagnostics changes have passed offline checks only;
> on-device export, permission interactions and Xiaomi connection regression remain pending.
> 实验性预发布：诊断改动仅完成离线验证，实机导出、权限交互及小米连接回归仍待完成。

### English
- Add connection-stage IDs, error codes/advice and a main-screen redacted support-report export button.
- Preserve bounded previous-process logs, critical JSONL events, uncaught stacks and app-only system exit evidence.
- Distinguish native media input from transport writes; include format and memory samples without per-frame disk logging.
- Include APK/signing fingerprints, component versions, permissions and network snapshots; redact common credentials, wire dumps and identifiers.
- Add an offline analyzer and regression tests. No automatic upload is introduced.
- CI: share one build-setup action, cache pip, skip documentation-only changes and add APK size/SHA-256 job summaries.
- Signed workflow: reject a wrong keystore password or alias before building, upload reports on failure, and update an existing release when re-run.
- Validation: 399 JVM tests, 26 Python tests, formatting, Android lint and local APK builds passed. No new vehicle-compatibility claim is made.
- Android app version advances to `0.1.1` (`versionCode=1010000`); GitHub tag `v0.1.1-test.1` identifies the prerelease. Signed upgrades require the same signing certificate; local debug builds use a different certificate.
- Diagnostics are evidence, not guaranteed root-cause attribution. Review redacted reports before sharing; no automatic upload is introduced.

### 简体中文
- 新增连接阶段/会话编号、错误码与处置提示，首页可直接导出脱敏诊断报告。
- 有界保留最近进程日志、关键 JSONL 事件、堆栈及本应用系统退出证据。
- 区分原生媒体输入和实际发送计数，补充格式与内存采样，避免逐帧写盘。
- 报告包含 APK/签名指纹、组件版本、权限和网络快照，处理常见凭据、原始报文和标识信息。
- 新增离线分析器和回归测试，不会自动上传日志。
- CI：两个工作流共用构建环境配置，缓存 pip，仅改文档时跳过构建，并在运行摘要中显示 APK 大小与 SHA-256。
- 签名工作流：构建前即校验 keystore 密码与别名，失败时上传报告，重跑时更新已存在的 Release 而非报错。
- 验证：399 项 JVM 测试、26 项 Python 测试、格式、Android lint 和本地 APK 构建通过；不新增实车适配声明。
- Android 应用版本升级为 `0.1.1`（`versionCode=1010000`），GitHub 标签为 `v0.1.1-test.1`。正式签名覆盖更新需使用同一证书；本地 debug 包使用不同证书。
- 诊断报告只表明已记录的事实，不能保证还原所有根因；分享前仍须检查脱敏结果，不会自动上传。

Full changes / 完整变更: [v0.1.0-test.4...v0.1.1-test.1](https://github.com/wangxso/mcarplay/compare/v0.1.0-test.4...v0.1.1-test.1)

## [v0.1.0-test.4] - 2026-10-26

### English

**Added**
- README badges for Android CI, the latest release, release downloads, Android 12+, MIT licensing, experimental status and GitHub stars.
- A versioned bilingual changelog, linked from both READMEs and included in source upload bundles.

**Changed**
- Tagged releases now use the matching changelog entry as their GitHub release notes, instead of only generating a commit link.
- Missing, empty or duplicate release-note entries stop publication before signing.
- The discovery responder's port-release assertion now allows bounded kernel shutdown latency, avoiding an immediate-connect race seen on hosted CI runners.

**Validation and scope**
- No application runtime changes compared with `v0.1.0-test.3`; this is a documentation and release-process update.
- The existing 364 JVM tests, Android lint, formatting checks and APK build are retained as release gates; release-note extraction has dedicated Python tests.
- The APK still reports Android version `0.1.0`, as in the previous test release. The GitHub tag identifies this prerelease iteration.
- APK, SHA-256 checksums and signing-certificate information are published as release assets. Keep the previous signing key for in-place updates.
- Xiaomi-to-DiPlay video, music and touch have bench-test evidence. Real vehicles, navigation announcements, pause/resume and extended stability still require validation.

### 简体中文

**新增**
- 中英文 README 徽章：构建状态、最新版本、Release 下载量、Android 12+、MIT 许可证、实验状态和 Stars。
- 按版本维护的中英文 changelog；两份 README 均提供入口，源码上传包也包含更新日志。

**调整**
- 标签发布直接读取对应版本的 changelog 作为 GitHub Release 正文，不再只有自动生成的提交链接。
- 对应更新说明缺失、为空或重复时，在签名前终止发布。
- 发现服务的端口释放断言改为有界等待内核完成关闭，避免托管 CI 上立即重连探测产生的竞态误报。

**验证与范围**
- 相比 `v0.1.0-test.3` 没有应用运行逻辑变化，本次为文档与发布流程更新。
- 保留 364 项 JVM 测试、Android lint、格式检查和 APK 构建门槛；为更新说明提取新增 Python 专项测试。
- APK 在 Android 中仍显示 `0.1.0`，与上一测试版一致；GitHub 标签区分本轮预发布。
- Release 附带 APK、SHA-256 校验文件和签名证书信息；覆盖更新需沿用上一版签名密钥。
- 小米到 DiPlay 的画面、音乐和触控已有测试证据；实车、导航提示、暂停恢复和长时间稳定性仍待验证。

Full changes / 完整变更: [v0.1.0-test.3...v0.1.0-test.4](https://github.com/wangxso/mcarplay/compare/v0.1.0-test.3...v0.1.0-test.4)

## [v0.1.0-test.3] - 2026-10-26

### English
- Fixed uncaught heartbeat interruption during normal CarLife shutdown, with a 20-cycle regression test.
- Stopped the session's CarLife source and native audio bridge when video streaming ends; guarded stale video callbacks from cleaning up a replacement session.
- Documented Xiaomi/DiPlay disconnect evidence and intentional receiver-loss, manual-disconnect and reconnect checks; no new heartbeat FATAL was observed in that device regression.
- Shipped mcarplay branding, the Mi-style launcher icon and the existing CarWith video/audio/touch bridge.
- Local verification: 364 JVM tests and 12 Python tests passed, alongside formatting, lint and build checks. The signed GitHub APK workflow completed successfully.

### 简体中文
- 修复 CarLife 正常停止时心跳线程中断产生未捕获异常的问题，新增连续 20 次启停回归。
- 视频结束时停止本轮 CarLife 源和原生音频桥；隔离旧视频回调，避免清理替代会话。
- 补充小米与 DiPlay 断连证据，以及接收端丢失、手动断开和重连记录；设备回归未新增心跳 FATAL。
- 包含 mcarplay 品牌、Mi 风格启动图标和已有 CarWith 视频、音频、触控桥接。
- 本地验证：364 项 JVM 测试、12 项 Python 测试、格式检查、lint 和构建通过；GitHub 签名 APK 流程成功。

[v0.1.0-test.4]: https://github.com/wangxso/mcarplay/releases/tag/v0.1.0-test.4
[v0.1.1-test.1]: https://github.com/wangxso/mcarplay/releases/tag/v0.1.1-test.1
[v0.1.0-test.3]: https://github.com/wangxso/mcarplay/releases/tag/v0.1.0-test.3
