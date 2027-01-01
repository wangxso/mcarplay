# P0-2 车机 Socket 租约与 VPN 诊断设计草案

**默认关闭。** Stage A、B（#285、#310）、控制通道通用修订 R6（#349）、Stage C（#350，`22ef1c55`）
与 Stage D（#351，`5f2d8042`）均已合入 `dev`。Stage E 仅为本地候选，整理开关说明和离线诊断。
设备、真实 VPN、切网与长稳证据仍缺，整包关闭契约 P2 未豁免。默认开启与移除开关均未获批准。

关联：[`ARCHITECTURE-REFACTOR.md`](ARCHITECTURE-REFACTOR.md)、[`DIAGNOSTICS.md`](DIAGNOSTICS.md)、
[`RECEIVER-COMPATIBILITY.md`](RECEIVER-COMPATIBILITY.md)。

## 1. 问题

默认车机会话只做**进程级** `bindProcessToNetwork`（`WifiCarPlayConnector`），主路径没有显式
`Network.bindSocket`。关闭实验时存在三个盲区：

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
  └─ AttemptInput.socketLease（每轮至多一个，由 attempt scope 收尾）
       ├─ SocketProvider（已验证网络直接创建或按轮次延迟解析）
       └─ SocketBindDiagnostics（异常分类，租约按原因去重）

AirPlayClient ── TimingServer
              ├─ control / event / keepalive / side probe
              ├─ EndpointCandidateProbe
              ├─ AudioSender（data + sync UDP）
              └─ VideoSender（屏幕首发与恢复重建 TCP）

EndpointCandidateBindingGuard ── 提供进程绑定的 Wi-Fi 句柄与租约核对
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
- **网络来源**：显式确认走 `AttemptInput.verifiedCurrentNetwork.network`。常规入网后按本轮标识读取
  `WifiCarPlayConnector.networkFor(diagnosticAttempt)`。取不到时走原路径，不用 `activeNetwork` 猜测。
- **一致性**：在认领网络及配对、重建时核对本轮网络。若已认领句柄、已验证句柄或候选 guard 的绑定网络不一致，本轮停止显式绑定，
  记录一次 `NETWORK: socket lease skipped reason=network_mismatch`，避免 probe 与数据面使用不同接口。
- **ServerSocket**：不在租约内；ctrl 监听口继续依赖进程绑定。

### 3.2 生命周期与所有权

- `SessionController` 在创建 attempt 时读取实验开关和 `verifiedCurrentNetwork`，创建一个
  `SocketLease`，注入 `vpnActive`（`activeNetwork`/`boundNetworkForProcess` 的 `TRANSPORT_VPN` 快照），
  交给 `attempt.scope.own(lease)` 作为取消兜底。
- 同一轮内重建的 `AirPlayClient` 共享同一个租约；`AirPlayClient.close()` **不关闭**租约，
  避免 replacement client 使用已关闭的租约。租约只由 attempt 收尾关闭。
- `EndpointCandidateProbe` 通过 `socketFactory` 取本轮 TCP，只有与 guard 的 Wi-Fi 句柄一致才显式绑定；
  guard 的 `isCurrent()` 仍是发布胜者的前提。
- `TimingServer`、`AudioSender`、`VideoSender` 接受可选 `SocketLease?`（默认 null），
  默认 null 保持现有测试与 USB/有线路径不变。
- 所有 Socket 创建路径在租约关闭后返回一个已关闭的 Socket 或抛 `SocketException`；
  调用方按现有失败处理，不新增状态机。

### 3.3 实验开关

`CompatibilityPrefs` 保留原有读写接口和 `settings` 中的布尔键。

```kotlin
private const val KEY_SOCKET_LEASE = "compat_socket_lease"
const val SOCKET_LEASE_DEFAULT = false

fun socketLeaseExperiment(context: Context): Boolean
fun setSocketLeaseExperiment(context: Context, enabled: Boolean)
```

- 无保存值时默认 `false`，已有用户选择继续生效。`SessionController` 创建连接轮次时读取一次。
  关闭、USB 或空 SSID 时不创建租约，不查询租约网络，不产生租约日志。
- 在车机设置「兼容兜底与实验开关」中关闭「实验：车机 Socket 显式绑定本轮网络」，断开后重新连接即可恢复原路径。
  开关可随时切换，下次连接生效。当前轮次及其恢复重建继续使用原选择。

## 4. 调用点清单

### 4.1 Stage B 的 UDP 路径

| 文件 | Socket | 角色 | 绑定方式 |
| --- | --- | --- | --- |
| `TimingServer.kt` | UDP | NTP/timesync 监听 | 通过 `socketLease.udp()` 取得本地端口 |
| `AudioSender.kt` | UDP | 主音频 RTP | `socketLease.udp()` 后 `connect` |
| `AudioSender.kt` | UDP | RTP↔NTP 同步包 | 同上 |
| `AirPlayClient.kt` | UDP | keepAlive | `socketLease.udp()` 后 `send` |

### 4.2 Stage C 和 D 的 TCP 路径

| 文件 | Socket | 角色 | 绑定方式 |
| --- | --- | --- | --- |
| `EndpointCandidateProbe.kt` | TCP | 身份探测 | 核对 guard 后由 `AirPlayClient` 工厂取得一次性连接 |
| `AirPlayClient.kt` | TCP | 控制通道 / `/info` 侧信道 / 胜者地址新连接 | 绑定后 `connect`，已有连接不重绑 |
| `AirPlayClient.kt` | TCP | 事件通道 | 绑定后 `connect` |
| `VideoSender.kt` | TCP | 屏幕数据口 | 首发与恢复重建沿用同一计划中的租约，在 `connect` 前尝试绑定 |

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

应用可能输出以下运行日志。示例中的各行可来自不同轮次。

```
NETWORK: socket lease active vpn=false
NETWORK: socket lease active vpn=true
NETWORK: socket lease bind_failed kind=tcp reason=eperm vpn=true
NETWORK: socket lease bind_failed kind=udp reason=network_unreachable vpn=false
NETWORK: socket lease skipped reason=network_mismatch
```

- `active` 在 provider 成功创建或绑定 Socket 后每轮至多一次。它不能证明 `connect` 成功或所有通道均已绑定。
  只有 `active vpn=true` 触发 `socket_lease_vpn_active`。`active vpn=false` 不产生提示。
- `bind_failed` 对应 `socket_lease_bind_failed`。`kind` 仅为 `tcp` 或 `udp`，`reason` 仅为
  `eperm`、`security`、`network_unreachable`、`socket`、`other`。同一轮按原因去重，跨 TCP/UDP 共用计数。
  解析异常或绑定失败时，本次创建改用未显式绑定的 Socket。延迟解析暂缺网络时可在后续创建时重试，
  若此时探测到 VPN 也会报告 `network_unreachable`，即使尚未调用绑定接口。
- `skipped reason=network_mismatch` 对应 `socket_lease_network_mismatch`，仅作信息提示。
  本轮已验证、认领或候选核对的网络不符，或候选观察到绑定丢失时，租约记录一次，
  此后本轮新建的 TCP/UDP Socket 均跳过显式绑定。已建立的连接不重绑，原所有者不变。
  该行不能证明 VPN 活跃、调用绑定失败或会话失败。

`vpn` 取日志发出前的快照，系统默认或进程绑定网络带 `TRANSPORT_VPN` 时为 `true`，探测异常也可能得到 `false`。
租约关闭或网络失配后，尚在查询 VPN 的成功或失败日志会被抑制。租约日志不含原始异常、SSID、BSSID、IP 或接口名。

### 5.2 报告与终态码

logbot 在报告的运行日志区或已识别的原始日志中按完整行匹配租约信号。换行用 LF 或 CRLF，可带 `[HH:mm:ss.SSS] ` 前缀。
每条规则独立汇总，重复命中显示次数和最后一条证据。回复中的重点连接另按时间线选取，租约记录可能来自其他轮次。
失配只影响该租约后续新建的 Socket。不要把不同 Socket 或不同轮次的记录拼作同一次故障，也不能从缺少日志推断开关状态。
以上观察不引入 `DiagnosticCode`，不决定连接成败。以对应轮次的时间线及结束码为准。

## 6. 测试与证据

### JVM

- `SocketLeaseTest`：
  - 实验关闭 / provider null → 使用 legacy Socket，不调用绑定；
  - provider 正常 → TCP 使用 network-bound factory，UDP 先 bind 再 connect；
  - `EPERM`/`SecurityException` → 分类为 `eperm`/`security`，只记一次，回退未绑定；
  - `close()` 幂等，关闭后新建 Socket 不会泄漏。
- `SocketLeaseTest`、`SocketLeaseFactoryTest` 覆盖异常分类、VPN 快照、延迟解析、跨协议去重与失配回退。
- `CompatibilityPrefsSocketLeaseTest` 与 `SocketLeaseWiringTest` 核对持久化键、开关往返、默认值、入口及双语资源。
- `EndpointCandidateProbeTest` 覆盖候选身份核验、竞速与取消，竞速用例固定 `isBindingValid = { true }`。
  `AirPlayTcpSocketLeaseTest` 验证探测建连前绑定、guard 失配后跳过绑定，以及建连或能力查询期间绑定变化时丢弃胜者。
- `AttemptScreenPlanFactoryTest` 验证屏幕计划传递租约及默认 null。`StreamPipelineIntegrationTest` 验证首发和恢复重建
  共享同一轮租约。`SocketLeaseWiringTest` 核对两条路径的源码接线。
- `VideoSenderSocketLeaseTest` 覆盖空租约旧路径、租约 TCP 建连及取消清理。
- `AudioSenderTest` 覆盖主音频和同步 UDP，`TimingServerTest` 覆盖时序请求与应答。两者均验证无租约路径、
  使用提供方 Socket 和绑定失败回退。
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
| C | #350 已合入，接入 `EndpointCandidateProbe` 和 `AirPlayClient` 控制、事件、侧信道 | 默认关 |
| D | #351 已合入，接入 `VideoSender` 首发和恢复重建 | 默认关 |
| E | 本地候选，保留开关，更新双语说明、诊断规则、契约与文档 | 默认关 |

默认开启与开关退场是两项独立决定，均需设备证据、可执行的回退方案及 owner 明确批准。

## 8. 风险与待定

1. **`DatagramSocket` 绑定时机**：部分 ROM 可能不允许对已 bind 的 UDP Socket 再 `bindSocket`；
   需要台架验证 `DatagramSocket(null)` + 先绑网络再 bind 端口。
2. **IPv6 link-local**：绑定网络不改变 `%iface` scope；现有 `InetSocketAddress` 构造保持不变，需实测。
3. **VPN 语义**：部分 VPN 不允许 App 绕过；影子期只记录，默认开启时是否 fail-closed 需证据。
4. **`ServerSocket`**：ctrl 监听口无法显式绑定；如果未来 Android 提供 API，再扩展租约。
5. **`ScreenSenderPlan` 参数传递**：首发和恢复都从计划中取本轮租约，默认 null 保留原路径。
6. **网络生命周期**：没有 `verifiedCurrentNetwork` 的合格无线轮次可延迟解析本轮认领的网络，
   不用 `activeNetwork` 猜测。暂缺句柄允许重试，已观察到失配则本轮不再显式绑定。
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
  台架/实车验证，因此保持默认关闭。当时尚未接入控制与屏幕数据口 TCP，后续接线见 8.3 和 8.4。

## 8.2 控制通道通用修订（2026-12-30，已随 #349 合入）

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
上述安全修订与热更新、并发收尾的行为改变已由 owner 审定并随 #349 合入 `dev`（`27ecaf49`）。
对原始基准的严格日志差异仍保留在关闭契约记录中，Stage C 不据此宣称关闭时完全无差异。

## 8.3 Stage C 实施与验证边界（2026-12-31，已随 PR #350 合入 `dev`）

- 本节保留 Stage C 候选的本地验证边界；最终随 PR #350 合入 `dev`（`22ef1c55`），仍保持默认关闭。
- `SessionController` 沿用 Stage B 的轮次开关、USB 和空 SSID 排除条件。显式确认后仍核对本轮实际认领的
  网络，配对前、恢复后和客户端重建时复核，竞速关闭或 guard 不可用也适用。网络按值比较。延迟解析只接受
  本轮已认领的网络，首次成功后固定句柄和 provider。开关关闭时不查询租约网络，不产生租约日志。
- 候选竞速和 Socket 租约是两个独立开关。竞速开启且 guard 可用时，以网络值相等核对进程绑定与本轮
  已验证句柄。两者不符或竞速过程中丢失绑定时，整轮后续 TCP 和 UDP 都跳过显式绑定，沿用原路径。
  首次核验已发现改绑或丢失时，在回退前停用旧 provider。从未取得可核验绑定时仍按本轮认领结果处理。
  能力查询期间改绑则放弃旧胜者并按原规则回退。活性日志、连通日志和成功回调返回后在客户端与租约锁外
  复核绑定，随后核对原控制对象、代数和取消。提交后发现失配时停用整轮旧 provider，已建通道仍由原客户端持有。
  无法竞速时也在释放已打开的 guard 前复核。在途工厂迟到返回的旧绑定 Socket 会关闭。
  `NETWORK: socket lease skipped reason=network_mismatch` 每轮一次。它不触发连接失败，也不代表 VPN 拦截。
- 探测只发送一次 `/info`，随后关闭。胜者只交出地址，控制连接重新创建，保留 CSeq、身份排除、超时、
  端点代数、连接代数及发布前 guard 校验。完整应答中明确错误的 Wi-Fi 身份即使在丢绑定时也从回退列表排除，
  身份无法核验时仍允许旧路径。报告接纳与竞速封口互斥，封口前已入队的明确拒绝一并计入排除集合，
  不等待迟到报告，也不从未消费的结果中补选胜者。控制通道发布前在锁外复核 guard，随后在客户端锁内
  复查端点、代数、取消和 Socket 状态，再由租约锁保护提交。普通连接共用该提交路径，已连接的控制通道
  直接复用，不改变原所有权。
  绑定失败按既有 `kind=tcp` 和 `reason` 归类，每轮每个原因一次，改用普通 Socket。连接失败仍由原策略处理。
  成功与失败日志都在锁外读取 VPN 状态，若返回时租约已关闭或网络已不符则不再输出过期结果。
- 同轮重建客户端共享租约。`client.close()` 只关自身通道。取消或取代轮次时，租约关闭在途与临时连接，
  迟到的创建结果立即关闭。正常有序断开时，已建立会话的控制和事件连接从租约保留给原客户端，由 R6
  客户端收尾在 `finally` 关闭；控制确认、登记、清理及超时/中断后的关闭契约沿用 8.2 的 R6 实现。
  旧轮 `/info` 解码后核对代数、控制通道和租约开启状态，在客户端锁与策略冻结锁内提交，发布后才通知能力观察；
  HID 发送保留原代数。事件连接复核工厂及连接结果，只调整原控制通道。事件读线程取流失败时静默注销并关闭。
- `AirPlayTcpSocketLeaseTest` 使用回环 TCP 和可控工厂验证时序、回退、候选过期、重建、取消与有序断开。
  Android 网络句柄核对另由 Robolectric 覆盖。尚无设备报告对照、真实 VPN、切网、长稳或车型兼容性结论。

## 8.4 Stage D 实施与验证边界（已随 #351 合入 `dev`，`5f2d8042`）

- `VideoSender` 新增可选 `SocketLease? = null`。租约非空时由 `lease.tcp()` 提供屏幕数据口 TCP，
  租约为空时仍走 `Socket()`；不在租约非空或已关闭时另建普通 Socket，租约内部影子回退保持原样。
  连接仍使用 5 秒超时、可选发送缓冲、`tcpNoDelay` 与 `TcpLiveness`。
- 数据口发布在 `lease.ifOpen` 与 `lifecycleLock` 内复核 stopped/quiescing 与 Socket 状态；连接中、
  连接后发布前或发布后遇到租约关闭/停止时关闭自有 Socket 并返回 false，不输出成功或连接失败伪日志。
  已有 Socket 的复用同样在租约锁内复核关闭状态。连接失败会关闭候选 Socket，允许后续重试；
  `VideoSender` 不关闭共享租约，租约仍归 attempt scope。外部透传与编码两条 drain 路径在租约已关闭时
  只停止自身，不写推流失败伪日志、不触发 `onEnded`；租约为 null 时保持原结束通知行为。
- 数据口“已连通”日志在缓冲区大小求值后由 `lease.ifOpen` 保护。启动状态发布按 `lease.ifOpen` → `lifecycleLock`
  的锁序复核。租约先发布关闭状态，再在锁外逆序关闭各 Socket。为覆盖视频 Socket 延迟关闭的窗口，
  `leasedStartCancelled()` 先读已发布 Socket 状态，再检查 `stopped`/`quiescing`，最后读取 `lease.isClosed()`。
  启动步骤前后和日志返回后均复核取消。回调或日志重入关闭租约时，在锁外停止线程、关闭自有 Socket，
  编码资源只释放一次并返回 false。原 null 路径的立即日志、回调与生命周期保持原样。
- `AttemptScreenPlanFactory` 将 `attempt.input.socketLease` 放入 `ScreenSenderPlan`（默认 null），
  `StreamPipeline` 创建首次 `VideoSender` 与 `installRecovery` 重建的 replacement 均透传同一租约；
  USB、有线及既有直接构造调用保持默认 null。
- `VideoSenderSocketLeaseTest` 用回环 TCP 与可控 provider/假 Socket 覆盖 null 旧路径、租约绑定建连、
  关闭/取消/停止与复用竞态、发布前与发布后（外部告警回调、启动日志回调、`onSurfaceReady` 回调及
  测试接缝）取消、多 Socket 延迟关闭时 `leasedStartCancelled`/外部最终检查/编码 `onSurfaceReady` 前检查的
  TOCTOU 回归、编码资源释放一次、数据口成功日志求值期间取消、等待写入/空闲 drain 取消、
  接收端自然 EOF、失败重试、幂等与并发打开及租约所有权；
  `AttemptScreenPlanFactoryTest`、
  `StreamPipelineIntegrationTest` 与 `SocketLeaseWiringTest` 覆盖本轮计划、恢复共享与源码接线。
- 合入时仍默认关闭，JVM 回环与可控工厂没有覆盖设备网络、真实 VPN 或音画触控长稳。

## 8.5 Stage E 本地候选（2027-01-01）

保留持久化键、用户选择、入口及下次连接生效的语义。设置页和两份 README 同步 B/C/D 的适用范围与回退方法。
logbot 为已有的网络失配日志增加独立说明，按完整字段区分绑定失败与 VPN 活跃提示。应用日志、网络绑定、
连接决策、租约所有权、协议及错误码均不变。规则按运行行为识别，不依赖车型或品牌。
本地回归只验证覆盖到的场景，不能代替同一候选的开关对照和实机验收。

## 9. 验收标准

- 同一候选、同一场景做关、开、再关三次连接，记录阶段、终态码与脱敏运行日志。关闭时另与基线做
  `tools/compare_diagnostics.py` 对照。空日志单列，不能算作日志一致。整包关闭契约 P2 仍须单独处理。
- 分别在无 VPN、真实 VPN（含直连和分应用配置）、热点切换下核对实际选网、绑定与回退。
  逐项验证控制、事件、屏幕首发和恢复、音频与时序等适用路径，连续 10 分钟检查画面、声音和触控。
- 取消、断开及重连时核实资源回收、无旧句柄复用，下一轮可正常连接。覆盖未知接收端、另一品牌及正常接收端负例。
- 记录第 6 节矩阵的设备证据及关闭回退结果，交由 owner 决定是否默认开启。移除开关需独立评估和批准。
