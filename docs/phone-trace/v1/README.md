# phone-trace/v1 — 手机侧观测事件契约

本方是 MCA-323（#338）的跨仓契约源：`docs/phone-trace/v1/` 下的 JSON Schema、字段语义与脱敏
fixtures 由手机侧（本仓）产生，接收端/Windows 台架（`wangxso/WinPlay4mcarplay`）只消费
`phone-trace/v1` envelope。**版本化规则**：已发布的 `phone-trace/v1` 冻结；任何破坏性修改
（事件名、属性名/类型、必填项、`source` 语义）必须新建 `phone-trace/v2/` 并更新本仓
`PhoneTraceContract.SCHEMA`，同时保留下游可读的 v1 文件与样例。现有诊断报告
`SupportReport schema=1`、连接时间线 `schema=1` 与 `connection-diagnostics.jsonl` 格式保持不变，
本契约不读取、不混入历史多进程记录。

## 文件

| 文件 | 说明 |
| --- | --- |
| `phone-trace.schema.json` | Envelope 与每个事件的 attrs 白名单（JSON Schema draft 2020-12） |
| `fixtures/success.ndjson` | 正常连接、首帧、屏幕暂停/恢复、音频首包、结束时用户停止 |
| `fixtures/failure.ndjson` | Wi-Fi 丢失后失败结束 |
| `fixtures/user_stop.ndjson` | 连接前用户主动停止 |
| `fixtures/unfinished_snapshot.ndjson` | 无 `END` 的进行中快照（仍有效，不能推断失败） |
| `fixtures/overflow.ndjson` | 有界缓冲淘汰早期 seq（最早可读 seq 与 `dropped` 由 `bench_poll` 给出） |
| `fixtures/restart_rebind.ndjson` | 进程重启：旧 run 结束，新 process 新 run，`attempt` 显式 `null` |
| `fixtures/k40s_bench_open_poll_close.ndjson` | K40S 合成样例：`bench_open → 连接 → bench_poll → bench_close` 的手机观测（脱敏，无真机数据） |
| `fixtures/k40s_bench_envelopes.ndjson` | 与上例配套的 `phone-trace-bench/v1` 控制面响应样例（open/poll/close 的初始游标与计数；非手机事件 envelope） |

所有 fixtures 为**合成、脱敏**样例：仅使用随机化的 `runId` / `process` / `attempt` / 数值计数，
不含真实设备标识、SSID、MAC、IP、密钥、日志文本或媒体内容。fixtures 只用于锁定契约和
离线测试；不是实机 live 验收证据。

## Envelope 字段语义

每行一个 JSON 对象（NDJSON），无多余字段：

| 字段 | 类型 | 语义 |
| --- | --- | --- |
| `schema` | `"phone-trace/v1"` | 契约版本 |
| `runId` | string | 一次 `bench_open` 会话；由调用方传入，`^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$` |
| `process` | string | 手机侧进程标识（随机 8 位，跨进程重启必变）；`^[A-Za-z0-9][A-Za-z0-9_.-]{0,39}$` |
| `attempt` | string \| `null` | 连接尝试 ID；未绑定到连接尝试时显式为 `null`（如 `screen.return_requested`），不得省略 |
| `seq` | integer ≥ 1 | 在**进程内**单增；同一 run 内从 `bench_open` 时的下一个值开始，不因 run 结束而回绕 |
| `monoMs` | integer ≥ 0 | 事件产生时刻的 `SystemClock.elapsedRealtime()` 采样（开机单调钟，非 UTC、非 attempt 相对时间） |
| `source` | enum | 证据类别，见下 |
| `event` | enum | 事件名，带命名空间，见下 |
| `attrs` | object | 仅白名单属性（最多 16 个键，无未知键）；自由文本、地址、SSID、密钥、媒体内容一律不进入 |

### `source` 区分命令、观测与推断

- `command`：由控制方/用户意图产生、手机侧确认接收到的动作或请求（`command.ui`、
  `screen.return.requested`、`resource.request`）。
- `observation`：手机侧直接测量或协议栈确认的事实（`BEGIN`/`STAGE`/`MILESTONE`/`END`/
  `WARNING`/`NOTE`、`screen.sample`、`audio.sample` 等）。观测不证明接收端显示/出声。
- `inference`：手机侧由观测派生的判断，例如 `screen.stall.inferred`（`streaming` 且主屏未挂起时
  `lastVideoMsAgo ≥ 5000` 判为疑似停滞）。推断不得当作已确认故障，也不能覆盖观测。

### 事件命名空间

- 连接生命周期：`BEGIN`、`STAGE`、`MILESTONE`、`END`、`WARNING`、`NOTE`、`AUTO_CONNECT`。
- `screen.*`：`screen.source.first-frame`（收到 CarWith 源首帧）、`screen.output.first-frame`
  （首个视频帧写出）、`screen.sample`（约 10 s 一次的样本）、`screen.output`（`suspended=true/false`，
  主屏暂停/IDR 恢复）、`screen.stall.inferred`（推断）、`screen.return.requested`（命令）。
- `audio.*`：`audio.native.first-chunk`（CarWith 原生 PCM 首块）、`audio.output.first-packet`
  （首个发送音频包）、`audio.sample`（同 `MEDIA_SAMPLE` 的音频样本）。
- `source.audio.*`：`source.audio.gap` / `source.audio.resumed` / `source.audio.padding`
  （由 MCA-324 接入：流代号、相对时间、gapMs、补偿帧数及单位 `frameUnit`）。
- `sender.audio.*`：`sender.audio.sync.error` / `sender.audio.recovered`（同步发送连续失败数、
  错误类别；恢复仅指本地写入恢复）。
- 台架/驱动：`command.ui`、`resource.request`、`resource.response`（命令与资源观测）。

### 映射自现有 `schema=1` 诊断记录

`ConnectionTimeline` 的 `BEGIN/STAGE/MILESTONE/END/WARNING/NOTE/FIRST_CARWITH_VIDEO/FIRST_VIDEO/
FIRST_NATIVE_AUDIO/FIRST_AUDIO_PACKET/SCREEN_OUTPUT/MEDIA_SAMPLE` 与 `AUTO_CONNECT` 在事件产生时
通过 `PhoneTraceAdapter` 转换为上述事件：只复制固定枚举/计数，`detail` 自由文本不进入 attrs；
`MILESTONE` 的 `detail` 仅解析固定 token（`source=endpoint|0x5703`、`port=advertised|fallback`、
`savedTrust=true|false`、`elapsedMs=<step>`）。`MEDIA_SAMPLE` 拆为 `screen.sample` 与
`audio.sample`，满足停滞条件时追加 `screen.stall.inferred`。未映射的 `schema=1` 记录直接丢弃，
不会被原样转发。

## remote Bridge 控制面（仅 remote 变体）

`BridgeCommands` 新增三个固定白名单命令，沿用既有授权 WebSocket 通路（`cmd`/`cmd.result`，
协议 v2 结构化 `code`/`data`），不新增监听端口、不接受任意命令/Shell：

| 命令 | args | 返回 `data` 要点 |
| --- | --- | --- |
| `bench_open` | `runId` | `runId`、`process`、`capacity`、`cursor`、`earliestReadableSeq`、`latestSeq`、`dropped`、`monoMs`、`wallMs`。单活：已有其他 run 未关闭时返回 `code=RUN_ACTIVE`；同一 `runId` 重发幂等（`alreadyOpen=true`）；已关闭的旧 `runId` 返回 `code=STALE_RUN` |
| `bench_poll` | `runId`，可选 `cursor`、`limit`（1..500，默认 200）、`process` | `events[]`、`cursor`（下一页起点）、`earliestReadableSeq`、`latestSeq`、`recorded`、`dropped`、`hasMore`、`monoMs`、`wallMs`；游标早于最早可读 seq 时显式返回 `gap{fromSeq,toSeq,missingCount}`；重复读取同一 `cursor` 幂等；`runId`/`process` 不匹配或游标属于旧 run/进程/未来值时 `code=STALE_RUN` |
| `bench_close` | `runId` | `closed=true` 及最终游标/计数；关闭后该 `runId` 不可重用 |

- **单活、有界、非阻塞**：内存环形缓冲容量 2048（测试可配），满时淘汰最旧条目并累加
  `dropped`；只做内存锁内操作，无磁盘/网络 I/O，不阻塞媒体线程。
- **standard 变体隔离**：`BridgeCommands` 与 `bench_*` 仅存在于 `src/remote`，standard 不编译、
  不暴露控制面；`PhoneTraceRecorder.isActive` 为 `false` 时（standard 或 remote 未 `bench_open`）
  事件路径仅做一次 volatile 判空，不分配事件、不写盘、不改变媒体热路径。
- **进程重启必须重绑**：进程重启后 `process` 改变；旧 `runId`/游标一律拒绝（`STALE_RUN`），
  必须重新 `bench_open` 新 `runId`。两次连接通过 `attempt` 隔离，不串事件；无连接绑定的事件
  `attempt` 显式为 `null`。
- **隐私**：`attrs` 仅白名单枚举/数值/布尔；`NOTE` 不携带自由文本；`DiagnosticRedactor` 规则
  继续约束诊断日志与支持报告，本契约不新增任何报告字段。
- **字段补充说明**：
  - `END` 与 `WARNING` 带 `stage`/`status`（结束/告警时刻的已在白名单枚举内的阶段/状态快照）；
    `STAGE`/`MILESTONE`/`screen.*`/`audio.*` 的 `elapsedMs` 是距本 attempt 开始的毫秒数（来自现有 timeline），
    `monoMs` 才是跨设备对齐用的开机单调钟。
  - `screen.sample` 的 `lastVideoMsAgo` 可为 `null`（从未发过视频帧时）。
  - `screen.stall.inferred` 仅在 `status=streaming`、`screenSuspended=false` 且 `lastVideoMsAgo ≥ 5000` 时由
    `MEDIA_SAMPLE` 派生，`source=inference`；接收端不得把它当作已确认故障。
  - `BEGIN.source.startSource` 仅取现有 timeline 出现的固定来源枚举，未知来源折叠为 `other`。
  - `NOTE` 事件只保留 `track/stage/status/elapsedMs`；原 `detail`（可能含 `EXCEPTION` 堆栈或地址）
    绝不进入 attrs。
  - `bench_poll` 缺省 `cursor` 等价于 `0`/“从头读取当前 run”；`cursor` 非整数/负数、`limit` 非正/
    非整数返回 `code=INVALID_ARGUMENT`；`cursor` 早于本 run 第一个 seq 或晚于最新 seq、或
    `process` 不匹配均返回 `code=STALE_RUN`，需重新 `bench_open`。

## K40S 开启 → 拉取 → 关闭示例（合成，脱敏）

前置：在手机上打开 remote 调试包并按现有流程连上调试服务器（授权通路不变）。

```json
{"t":"cmd","id":"1","name":"bench_open","args":{"runId":"k40s-20261226-01"}}
{"t":"cmd","id":"2","name":"start_connection","args":{}}
{"t":"cmd","id":"3","name":"bench_poll","args":{"runId":"k40s-20261226-01","cursor":0,"limit":200,"process":"proc-k40s0001"}}
{"t":"cmd","id":"4","name":"bench_poll","args":{"runId":"k40s-20261226-01","cursor":20,"limit":200,"process":"proc-k40s0001"}}
{"t":"cmd","id":"5","name":"bench_close","args":{"runId":"k40s-20261226-01"}}
```

示例 `cmd.result.data`（`bench_open`，合成）：

```json
{"schema":"phone-trace-bench/v1","op":"open","runId":"k40s-20261226-01","process":"proc-k40s0001","opened":true,"alreadyOpen":false,"capacity":2048,"cursor":0,"earliestReadableSeq":1,"latestSeq":0,"recorded":0,"dropped":0,"monoMs":800000,"wallMs":1798300000000}
```

`bench_poll` 返回的事件即 `k40s_bench_open_poll_close.ndjson` 中的规范 NDJSON（从 `cursor=0`
起按 `seq` 分页；第二页用上一页 `cursor`，重复上一页 `cursor` 得到完全相同的 `events`）。

实机操作步骤（**未在 K40S 上执行，live 未验收**）：

1. 安装 remote 调试包（`./gradlew :app:assembleRemoteDebug`）并连上调试服务器。
2. 发送 `bench_open`（新 `runId`），记录返回的 `process`、`cursor`。
3. 手机与 K40S 接收端复位；发送 `start_connection`，等待连接/首帧/返回车机/停止操作完成。
4. 周期发送 `bench_poll`（带上次 `cursor` 与 `process`）直到 `hasMore=false`，保存全部
   `events` 为 `phone-trace.ndjson`；如出现 `gap` 字段，保留该缺口并在聚合时标为缺失。
5. `finally` 发送 `bench_close`；若进程重启，先观察 `process` 变化并重新 `bench_open`，
   旧游标应返回 `STALE_RUN`。
6. 对照接收端 `trace.ndjson` 时按 `process`/`attempt`/`seq` 去重归并；手机 `monoMs` 与接收端
   时钟只做往返中点估算，区间重叠不推断先后。

## 验收与校验

自动化检查（L1，纯软件）：

- `./gradlew :app:testStandardDebugUnitTest --tests 'com.mcarplay.app.diagnostics.PhoneTraceTest'`
- `./gradlew :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.PhoneTraceBridgeTest'`
- `PhoneTraceTest` 校验 schema 与运行时白名单一致、全部 fixtures 每行可被运行时脱敏/白名单校验
  通过、分页重读幂等、过期游标 `gap`、旧 run/旧进程拒绝、两次连接不串事件、无 free-text 泄漏；
  `PhoneTraceBridgeTest` 校验 remote 命令面与 `cmd.result` 兼容字段。
- standard 隔离：`bench_*` 只存在于 `app/src/remote/java/.../BridgeCommands.kt`，schema/单测
  不依赖 remote；`ArchitectureRulesTest` 保持诊断包不引用 UI/编排层。

**状态**：契约、schema、脱敏 fixtures、手机侧采集与 remote `bench_open/bench_poll/bench_close`
已由 L1 单测覆盖；**K40S + 接收端 live 未验收**（无 K40S/Windows 台架，离线/回放 PASS 不
代表真机 live 验收或真实故障复现）。实机步骤见上，验收时需补充手机型号、HyperOS、CarWith/
CarLife 版本、接收端固件与脱敏 NDJSON 到 `docs/CARWITH-ENTRY-FINDINGS.md`（按 AGENTS.md 要求）。
