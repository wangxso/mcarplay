# P0-2 车机 Socket 租约与 VPN 诊断设计草案

状态：**Stage A 已合入**（#285，`544becb0`）；**Stage B 已实现**（默认关闭，已接 `TimingServer`、`AudioSender` data/sync 与 `AirPlayClient` keepAlive UDP；控制/事件/侧信道与视频仍走既有路径，未做台架/实车验证）；阶段 C–E 由跟踪 Issue #292 推进。
关联：[`ARCHITECTURE-REFACTOR.md`](ARCHITECTURE-REFACTOR.md)、[`DIAGNOSTICS.md`](DIAGNOSTICS.md)、
[`RECEIVER-COMPATIBILITY.md`](RECEIVER-COMPATIBILITY.md)。

## 1. 问题

默认车机会话只做**进程级** `bindProcessToNetwork`（`WifiCarPlayConnector`），主路径没有显式
`Network.bindSocket`（Stage B 实验开启时仅时序/音频/keepAlive UDP 走租约）。这带来三个盲区：

1. **VPN / 分应用代理**：VPN 或企业代理可能劫持车机私网流量，或在绑定/连接时返回 `EPERM`；
   目前没有可被 `tools/logbot` 识别的失败阶段，用户只能看到笼统的连接失败。
2. **旧网络句柄**：入网切换、熄火、teardown 竞态期间，新建 Socket 可能仍指向旧 `Network`；
   进程绑定更新后，已创建的 Socket 不会自动迁移。
3. **可观测性**：支持报告只能记录 `ENONET` 或异常文本，无法区分「绑定失败」「DNS 失败」
   「对端拒绝」和「VPN 拦截」。

`DirtySessionRecovery` 已经用 `Network.socketFactory.createSocket()` 做过显式绑定，证明该机制在本
仓库可用；本设计把它推广到主会话路径，但**默认关闭、先影子观察**。

## 2. 目标与非目标

### 目标

- 为每个车机会话尝试提供一个 **Socket 租约**：只使用该轮已验证的 `Network` 创建/绑定
  TCP/UDP Socket；租约跟随 attempt 生命周期关闭。
- 在绑定失败时记录**稳定、可被 logbot 识别**的诊断（`EPERM`、VPN、网络不可达），每种失败每轮最多一次。
- 不改变默认行为：实验关闭时完全走现有路径；实验开启但绑定失败时先回退未绑定 Socket（影子期）。
- 为后续默认开启收集设备证据：视频/音频/触控稳定、teardown 无泄漏、VPN 场景可解释。

### 非目标

- 不替代进程级 `bindProcessToNetwork`：`NsdManager.registerService` 和 ctrl mDNS 仍依赖进程默认网络。
- 不覆盖 `ServerSocket`：Android 的 `Network` 没有 `ServerSocket` 绑定重载，
  `CarPlayCtrlAdvertiser` 的监听口继续依赖进程绑定。
- 不覆盖 localhost CarWith/CarLife 通道、蓝牙 RFCOMM、USB NCM/lockdown、Wi-Fi Direct；
  这些不是车机 Wi-Fi 数据面。
- 不在本阶段新增正式用户可见的 Wi-Fi/网络设置；只增加默认关闭的实验开关和诊断。
- 不尝试绕过 VPN；只记录事实并给出用户提示。

## 3. 总体结构

```
SessionController
  └─ AttemptInput.verifiedCurrentNetwork : Network?
       └─ SocketLease（每轮一个，可选）
            ├─ SocketProvider（Network-backed 或 legacy）
            └─ SocketBindDiagnostics（每轮去重、稳定 token）

AirPlayClient ── TimingServer
              ├─ control / event / keepalive / side probe
              ├─ EndpointCandidateProbe
              ├─ AudioSender（data + sync UDP）
              └─ VideoSender（data TCP）

EndpointCandidateBindingGuard ── 直接暴露 bound Network 给 probe
DirtySessionRecovery ─────────── 已使用 Network.socketFactory，保持
```

### 3.1 `SocketProvider` 与 `SocketLease`

放在 `net/`（engine 包，不引用 `settings/`、`ui/`、`session/`）：

```kotlin
internal interface SocketProvider {
    fun tcp(): Socket
    fun udp(): DatagramSocket
}

internal class NetworkSocketProvider(private val network: Network) : SocketProvider {
    override fun tcp(): Socket = network.socketFactory.createSocket()

    override fun udp(): DatagramSocket =
        DatagramSocket().also { socket ->
            try {
                network.bindSocket(socket)
            } catch (error: Exception) {
                socket.close()
                throw error
            }
        }
}

internal class SocketLease(
    private val provider: SocketProvider?,       // null = 实验关闭或没有已验证网络
    private val log: (String) -> Unit,
    private val vpnActive: () -> Boolean = { false },
) : AutoCloseable {
    fun tcp(): Socket
    fun udp(): DatagramSocket
    fun bind(socket: Socket): Boolean            // 供自行创建 Socket 的既有调用点
    fun bind(socket: DatagramSocket): Boolean
    override fun close()                          // 关闭本租约创建的 Socket（幂等）
}
```

关键约束：

- **TCP 绑定先于 connect**：`Network.socketFactory.createSocket()` 返回的 Socket 在创建时已绑定到
  目标网络；如使用 `Socket()` + `Network.bindSocket`，必须在 `connect()` 之前调用。
- **UDP 绑定先于 connect/send**：`DatagramSocket()` 构造后先 `Network.bindSocket`，再 `connect`
  或 `send`。若目标 ROM 不允许对已 bind 的 `DatagramSocket` 调 `bindSocket`，退化为
  `DatagramSocket(null)` → `bindSocket` → `bind(InetSocketAddress(0))`；这一点列入台架必测。
- **租约跟踪 Socket**：`tcp()`/`udp()` 创建的 Socket 加入租约，`close()` 逆序关闭；调用方正常路径
  仍自行关闭（幂等），租约只作为取消/异常路径的兜底。
- **网络来源**：`AttemptInput.verifiedCurrentNetwork`（本轮已验证的车机网络）。为 null 时实验不启用，
  绝不拿 `ConnectivityManager.activeNetwork`（可能是蜂窝/VPN）猜。
- **一致性**：若候选竞速 guard 的绑定网络与 `verifiedCurrentNetwork` 不一致，本轮不启用租约，
  记录一次 `NETWORK: socket lease skipped reason=network_mismatch`，避免 probe 与数据面使用不同接口。
- **ServerSocket**：不在租约内；ctrl 监听口继续依赖进程绑定。

### 3.2 生命周期与所有权

- `SessionController` 在创建 attempt 时读取实验开关和 `verifiedCurrentNetwork`，创建一个
  `SocketLease`，注入 `vpnActive`（`activeNetwork`/`boundNetworkForProcess` 的 `TRANSPORT_VPN` 快照），
  交给 `attempt.scope.own(lease)` 作为取消兜底。
- 同一轮内重建的 `AirPlayClient` 共享同一个租约；`AirPlayClient.close()` **不关闭**租约，
  避免 replacement client 使用已关闭的租约。租约只由 attempt 收尾关闭。
- `EndpointCandidateProbe` 使用 `EndpointCandidateBindingGuard` 暴露的绑定网络创建 probe Socket；
  guard 的 `isCurrent()` 仍是发布胜者的前提。
- `TimingServer`、`AudioSender`、`VideoSender` 接受可选 `SocketLease?`（默认 null），
  默认 null 保持现有测试与 USB/有线路径不变。
- 所有 Socket 创建路径在租约关闭后返回一个已关闭的 Socket 或抛 `SocketException`；
  调用方按现有失败处理，不新增状态机。

### 3.3 实验开关

新增 `CompatibilityPrefs`：

```kotlin
private const val KEY_SOCKET_LEASE = "compat_socket_lease"
const val SOCKET_LEASE_DEFAULT = false

fun socketLeaseExperiment(context: Context): Boolean
fun setSocketLeaseExperiment(context: Context, enabled: Boolean)
```

- 默认 `false`；阶段 A 只提供 `CompatibilityPrefs` 读写，UI 开关随首次接线（阶段 B）加入
  车机设置「兼容兜底与实验开关」卡片，文案标注「实验，默认关闭 / 尚未实车验证」。
- 关闭时不创建租约，所有调用点保持既有未绑定 Socket 路径，行为、日志与错误码完全一致。
- 开关按连接轮次生效；切换后下一轮 attempt 使用新值，不热切换当前会话。

## 4. 调用点清单

### 4.1 第一阶段（低风险，先接）

| 文件 | Socket | 角色 | 绑定方式 |
| --- | --- | --- | --- |
| `TimingServer.kt` | UDP | NTP/timesync 监听 | `socketLease.udp()`；先绑定再 `bind` 端口 |
| `AudioSender.kt` | UDP | 主音频 RTP | `socketLease.udp()` 后 `connect` |
| `AudioSender.kt` | UDP | RTP↔NTP 同步包 | 同上 |
| `AirPlayClient.kt` | UDP | keepAlive | `socketLease.udp()` 后 `send` |
| `EndpointCandidateProbe.kt` | TCP | 身份探测 | 来自 guard 绑定网络的 `SocketFactory` |

### 4.2 第二阶段（控制/视频）

| 文件 | Socket | 角色 | 绑定方式 |
| --- | --- | --- | --- |
| `AirPlayClient.kt` | TCP | 控制通道 / `/info` 侧信道 / adopt | 绑定后 `connect` |
| `AirPlayClient.kt` | TCP | 事件通道 | 绑定后 `connect` |
| `VideoSender.kt` | TCP | 屏幕数据口 | 绑定后 `connect` |

### 4.3 明确不改

| 文件 | 原因 |
| --- | --- |
| `CarLifeChannels.kt` | localhost CarWith 端口，不属于车机 Wi-Fi 数据面 |
| `CarWithDiscoveryResponder.kt` | 发现/Wi-Fi Direct 路径 |
| `CarPlayCtrlAdvertiser.kt` | `ServerSocket` 没有 `Network.bindSocket` 重载；保留进程绑定 |
| `BluetoothListenerLease.kt` | 蓝牙 RFCOMM |
| `LockdownUsbServer.kt` | USB NCM/有线实验 |
| `DirtySessionRecovery.kt` | 已使用 `Network.socketFactory.createSocket()` |
| `AirPlayRecoveryTeardown.kt` | 由 `DirtySessionRecovery` 传入按网段匹配的 `Network.socketFactory`，已满足 |

## 5. 诊断

### 5.1 日志

每轮租约最多记录：

```
NETWORK: socket lease active vpn=false
NETWORK: socket lease bind_failed kind=tcp reason=eperm vpn=true
NETWORK: socket lease bind_failed kind=udp reason=network_unreachable vpn=false
```

稳定 token：

- `kind`: `tcp` | `udp`
- `reason`: `eperm` | `security` | `network_unreachable` | `socket` | `other`
- `vpn`: `true` | `false`（`activeNetwork` 或 `boundNetworkForProcess` 带 `TRANSPORT_VPN`）

不记录原始异常消息、SSID、BSSID、IP 或接口名。成功行每轮只记一次；失败行每种 reason 每轮只记一次。
`tools/logbot/rules.py` 增加 `socket_lease_bind_failed` 规则，给出 VPN/分应用代理提示；
`LogContractTest` 登记新短语。

### 5.2 DiagnosticCode

阶段 1 **不新增** `DiagnosticCode`；现有 `WIFI_JOIN_FAILED` 继续作为终态码，日志提供细分。
如果影子期证据表明绑定失败是独立、可行动的终态，再在阶段 2 评估
`SOCKET_BIND_FAILED`（需同步 `DiagnosticText`、中英文字符串、`CODE_ADVICE`、`LogContractTest`）。

### 5.3 失败策略

- **影子期（阶段 1/2）**：绑定失败 → 记一次日志 → 回退到未绑定 Socket，继续现有连接流程。
  实验不得让原本可连的会话失败。
- **默认开启候选（阶段 3）**：绑定成功才使用绑定 Socket；`EPERM`/VPN 场景可选择失败关闭并
  给出明确提示。是否 fail-closed 必须由设备证据决定，不在本设计预先承诺。
- **实验关闭**：不创建租约，不记录新日志，`compare_diagnostics.py` 应无差异。

## 6. 测试与证据

### JVM

- `SocketLeaseTest`：
  - 实验关闭 / provider null → 使用 legacy Socket，不调用绑定；
  - provider 正常 → TCP 使用 network-bound factory，UDP 先 bind 再 connect；
  - `EPERM`/`SecurityException` → 分类为 `eperm`/`security`，只记一次，回退未绑定；
  - `close()` 幂等，关闭后新建 Socket 不会泄漏。
- `SocketBindDiagnosticsTest`：异常文本/类型 → 稳定 token；VPN 注入 → `vpn=true`。
- `EndpointCandidateProbeTest`：guard 提供网络时 probe 使用绑定 factory；guard 失效时不发布胜者。
- `AudioSenderTest` / `VideoSenderTest` / `TimingServerTest`：默认 null provider 保持原行为；
  fake provider 断言被使用。
- `LogContractTest`：新日志短语与 logbot 规则同步。
- `ArchitectureRulesTest`：`net/` 不引用 `session/`、`settings/`、`ui/`。

### 台架/实车矩阵（每个配置记录手机、HyperOS、CarWith、接收端与固件）

1. 无 VPN：连接、视频、音频、触控 10 分钟；确认所有目标 Socket 使用租约。
2. VPN 开启：mcarplay 直连 / 分应用代理两种配置；记录 `reason`/`vpn`，确认影子回退不破坏连接。
3. 热点切换/熄火：旧 Socket 关闭，新轮使用新 Network；无 `ENONET`、无旧句柄。
4. teardown/取消：socket 关闭、租约 `close()` 幂等、下一轮可正常连接。
5. 负例：未知接收端、另一品牌、正常接收端；实验关闭时行为不变。
6. ctrl 邀请：确认 `ServerSocket` 仍能收到车机邀请（进程绑定未受影响）。

### 回归

- 实验关闭：`tools/compare_diagnostics.py` 对比改造前后报告，时间线顺序与日志内容应无差异。
- 实验开启：只允许新增 `NETWORK: socket lease ...` 行；不得改变既有阶段/错误码顺序。
- `LogContractTest`、`tools/logbot` 测试、`spotlessCheck`、标准/remote JVM 测试、lint、assemble 全量通过。

## 7. 分阶段实施

| 阶段 | 内容 | 默认行为 |
| --- | --- | --- |
| A | `SocketLease`/`SocketProvider`/诊断 + 单元测试；实验开关；不接线 | 不变 |
| B | 接 `TimingServer` + `AudioSender`（data/sync）+ keepAlive UDP；加入设置页实验开关（默认关） | 实验关，不变 |
| C | 接 `EndpointCandidateProbe` + `AirPlayClient` 控制/事件/侧信道 | 实验关，不变 |
| D | 接 `VideoSender`；台架/实车矩阵；决定是否默认开启 | 实验关 → 候选默认开 |
| E | 清理开关、更新 `docs/DIAGNOSTICS.md` 与 logbot 规则 | 默认开 |

每个阶段独立 PR；A/B/C 可以先合入但保持默认关闭。D 的默认开启必须附带设备证据和回滚说明。

## 8. 风险与待定

1. **`DatagramSocket` 绑定时机**：部分 ROM 可能不允许对已 bind 的 UDP Socket 再 `bindSocket`；
   需要台架验证 `DatagramSocket(null)` + 先绑网络再 bind 端口。
2. **IPv6 link-local**：绑定网络不改变 `%iface` scope；现有 `InetSocketAddress` 构造保持不变，需实测。
3. **VPN 语义**：部分 VPN 不允许 App 绕过；影子期只记录，默认开启时是否 fail-closed 需证据。
4. **`ServerSocket`**：ctrl 监听口无法显式绑定；如果未来 Android 提供 API，再扩展租约。
5. **`ScreenSenderPlan` 参数传递**：`VideoSender` 经 `StreamPipeline` 创建，需要把租约放进计划对象；
   默认 null 保证旧测试与 USB 路径不变。
6. **网络生命周期**：`verifiedCurrentNetwork` 在部分晚到邀请路径为 null；这些轮次不启用实验，
   不用 `activeNetwork` 猜。
7. **共享租约 vs. client 重建**：同一 attempt 的 replacement client 必须共享租约；租约只由 attempt
   收尾关闭，避免重建期误关。

## 8.1 Stage B 实施与验证边界（2026-12-17）

- 已接线：`TimingServer` 的 timesync UDP；`AudioSender` 的主音频 RTP 与同步包 UDP；`AirPlayClient`
  keepAlive UDP。目标 UDP Socket 经 `SocketLease.udp()` 创建，租约在 `SessionController` 每轮
  attempt 创建并交给 `attempt.scope.own(lease)` 兜底关闭；同一轮重建的 client 共享同一租约。
- 网络句柄：已有显式 `verifiedCurrentNetwork`（邀请/当前网络路径）时直接使用；常规连接轮次在
  attempt 创建时尚未入网，租约在首个目标 Socket 创建时延迟读取本轮 `WifiCarPlayConnector.currentNetwork`
  （经 SSID/绑定核验的进程绑定句柄），不读取 `ConnectivityManager.activeNetwork` 猜测。首个成功解析的
  provider 由租约缓存复用（解析为 null 时回退普通未绑定 Socket 并允许后续重试）；解析不到句柄且未检测到
  VPN 时不输出实验日志。
- 开关关闭（默认）：不创建租约、不构造日志/VPN/解析闭包，目标路径直接使用原有 `DatagramSocket()` 表达式，
  不输出新日志。
- 开关开启：绑定失败只输出一条稳定 `bind_failed` 诊断并回退未绑定 Socket（按 reason 每轮去重）；
  `vpn` 读取系统 `activeNetwork` / `boundNetworkForProcess` 的 `TRANSPORT_VPN`。VPN 活跃且延迟解析拿不到
  网络句柄时输出一条 `bind_failed reason=network_unreachable vpn=true`；VPN 活跃但显式绑定成功时保留
  `active vpn=true`，由 logbot `socket_lease_vpn_active` 规则识别。logbot 同时登记
  `socket_lease_bind_failed` 规则，`LogContractTest` 与 `docs/DIAGNOSTICS.md` 同步登记。
- teardown 语义：租约仍由 attempt scope 兜底关闭；开启租约时音频 data/sync 与 keepAlive 在本地 Socket
  已被租约关闭时按有序停止处理，不记录发送失败或 liveness 错误，避免影子实验产生伪 teardown 日志。
- 本阶段仅以 JVM 单测（含回环 UDP 与并发释放）验证开关关闭行为保持、目标 Socket 走租约、绑定失败
  单条诊断+回退、租约关闭幂等与重复释放；**尚未**完成 VPN 实机、热点切换/熄火、长稳 10 分钟或任何
  台架/实车验证，因此保持默认关闭。控制/事件/侧信道、候选探测与 `VideoSender` 仍留到阶段 C/D。

## 8.2 控制通道通用修订候选（2026-12-30，待独立审定）

本层不将租约接到 TCP。端点地址或端口变化时，在公布新端点前撤下旧控制连接。建连回调、复用和配对起步核对
端点与连接代数，旧回调只清理原代。收尾接管后不再更新端点或重拨。进程绑定在 Wi-Fi 能力查询后也要相符。
首次核验区分没有可核验的绑定和已观察到的绑定变化。绑定变化不可逆，失效的观察结果不能提供接口名或参与竞速。
配对握手、已保存配对的单次恢复、保存和成功回调后重新核对端点代数、控制对象及连接代数。密钥携带控制连接
标识，初始 SETUP、认证及首次 `/info` 只使用对应连接。回调内换端点或重连时，旧调用停止交付。
主通道解析日志返回后，提交 `/info` 和冻结策略前再复核原控制对象与端点、连接代数，同步取出观察对象，
在锁外通知。同端能力更新保留已解析信息，实际换端点后重新选择探测方法，不沿用旧端的 POST 回退。

同代控制连接的优雅退出、普通断开与媒体启动失败共享一次退出结果。先接管的一方决定屏幕和会话退出顺序。
每个会话最多发一次会话 TEARDOWN，屏幕请求另计。普通有序退出保留每步 1,500 毫秒应答预算和 150 毫秒间隔。
首发起算 3.5 秒无进展期限，无线不可用通知确认投递、屏幕及会话请求写完可向后更新该期限。
加入者共享同一进度，中断加入者只结束自己的等待。媒体启动失败的发送与断开等待移交仍各限 3.5 秒。
进程退出入口保留 750 毫秒上限，单步 150 毫秒、间隔 80 毫秒。以上均不代表整个断开流程有总墙钟保证。
控制通道单独回应对端请求。只有 RTSP 或 HTTP 终态响应可以消费同控制连接的待答，临时响应继续等待。
序号只取本条报文唯一的完整 CSeq 字段，忽略字段名大小写，值须为可表示的非负十进制整数。
首个匹配终态为会话 200 且尚未撤销时，在派发时确认。成功日志、标记存储或物理关闭延迟不会撤回该确认。

RECORD 接受时保存控制身份、会话信息和顺序。退出中但未确认仍登记恢复标记，已确认或晚于后代登记的旧记录跳过。
登记和清理串行写存储，写入期间收到确认则补清同一身份。同步写失败最多补偿一次，仍失败则记录错误。
派发锁内不执行存储或外部回调，首发通知由发送线程执行。并发加入者正常等到确认后也各自收到通知，
同身份清理已在进行时不再等标记锁或重复写。协议等待及后代登记仍可能受同步存储耗时影响。
进程优雅入口仍可因收尾超时返回失败。仅无待拆会话的空操作保持成功，
已失败的收尾和过期代次不能借空槽补报成功。
撤销写权限只表示开始关停。每个撤销者均可补关尚未关闭的本代对象，不等待前一撤销者或被阻塞的发送锁。
即使已获会话确认，进程退出兜底仍持有本代两个对象，通道关闭先于断开日志。清理待答表不依赖发送锁。
事件读线程遇到 EOF、取流失败或打开失败时，在锁外关闭，再按对象身份注销。关闭期间保留同代撤销入口。

本层改变了部分关闭实验时的历史行为。明文 SETUP 解析失败后若取消，停止升级并保留 USER_STOP。只开竞速时，
封口前已接纳的明确错身份从回退列表排除，结算日志随之变化。事件连接取流失败时静默注销和关闭。
独立 `/info` 在 connect 前捕获 Socket，连接失败也显式关闭。两层都执行这项资源清理。
上述安全修订与热更新、并发收尾的行为改变都需要独立审定。原始基准和第 9 节关闭验收条件保持不变。

## 9. 验收标准

- 实验关闭：既有行为、日志、错误码、测试全部不变；`compare_diagnostics.py` 无差异。
- 实验开启、无 VPN：车机控制/事件/视频/音频/时序 Socket 均显式绑定到本轮 Network；
  10 分钟视频/音频/触控稳定。
- 实验开启、VPN 拦截：每轮至少一条可被 logbot 识别的稳定诊断——绑定失败（含 VPN 活跃且拿不到
  网络句柄）为 `socket_lease_bind_failed`；VPN 活跃但绑定成功为 `socket_lease_vpn_active`；
  影子回退不破坏连接。两种形态都只记录事实，不改变连接决策。
- 取消/teardown：租约关闭幂等，无 Socket 泄漏，下一轮可连接。
- 设备证据覆盖未知接收端、另一品牌和正常接收端负例；未达到证据前不默认开启。
