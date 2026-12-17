# mcarplay Lab Sidecar（P0）

本地 `adb + Lab sidecar` 自动化台架：电脑侧用标准库 Python 进程充当测试编排器
（L2），通过本机 loopback WebSocket 服务器 + `adb reverse` 驱动 mcarplay Remote
Debug APK（L1），用 WinPlay 无头台架的 Control API / SSE 观测连接状态。整个
正常路径是确定性的：不点 UI、不截图、不调用 LLM；只有套件失败后才把脱敏证据包
交给可选的 LLM 分析器（L3）给出根因假设和下一步确定性检查。

> 范围：P0 冷启动测试、20 次连续重连测试、结构化 Device API、WinPlay SSE 接入、
> 失败证据包脱敏与失败时 LLM 分析；P1 增加类型化测试配置与测试会话重置命令。
> UI 自动化/截图、任意 shell/反射执行不在范围内，桥命令始终保持白名单。

## 目录结构

| 文件 | 作用 |
| --- | --- |
| `cli.py` / `__main__.py` | `python -m tools.lab cold-start|reconnect` 入口 |
| `orchestrator.py` | 确定性状态机、冷启动/重连套件、证据落盘、失败时调用分析器 |
| `bridge_server.py` | 仅监听 loopback 的 RFC6455 WebSocket 服务端（hello 配对、cmd/cmd.result、log.batch、ping/pong） |
| `adb.py` | ADB Device API：设备解析、`adb reverse`、安装/进程/前台检查、权限与悬浮窗辅助命令 |
| `winplay.py` | WinPlay 启动器、control 文件解析、Control/SSE 客户端、派生配置生成 |
| `analyzer.py` | OpenAI 兼容 `/chat/completions` 的失败分析器（脱敏证据包、失败才调用） |
| `redaction.py` | 密钥字面量替换 + 密码/配对码/SSID/MAC/IP/邮箱/手机号/长十六进制/URL/私钥块模式脱敏 |
| `tests/` | 纯标准库单元测试（假 ADB / 假 Bridge / 假 WinPlay / 局部 HTTP+SSE 服务） |

## P0 前置条件（一次性准备）

1. **主机环境**：Python 3.10+（项目使用 `X | Y` 类型标注）、Node.js（运行 WinPlay
   `scripts/winplay-bench.cjs`）、可用 `adb`（默认 `LAB_ADB` 或 `PATH`，也可
   `--adb` 指定）、本仓库 `WinPlay4mcarplay`（WinPlay 台架）。
2. **Remote Debug APK**：安装 `com.mcarplay.app.rd`（remote 变体）。在**不入库**的
   仓库根 `local.properties` 中预置 loopback 桥地址与配对码：

   ```properties
   mcarplay.bridgeUrl=ws://127.0.0.1:8787
   mcarplay.bridgeKey=<配对码>
   ```

   配对码只允许 `[A-Za-z0-9_-]`，且至少 4 个字符（sidecar 会拒绝更短的码，避免
   脱敏器无法安全替换任意文本中的短串）。`local.properties` 已被 `.gitignore`
   排除，不要把真实配对码写入仓库文件、命令参数或日志。
3. **首次确认（仅一次）**：remote debug 包首次启动会在调试设置页弹出预置服务器
   确认框，需要点一次「同意并连接」（或在设置页填地址/配对码后点「连接」）。
   之后 `autoConnect` 会持久化，后续测试由 ADB 拉起进程后自动重连桥。配对码
   变更会触发重新确认。
4. **权限与车机环境**：在手机上按需授予蓝牙/定位/录音、悬浮窗、通知监听、电池
   豁免等权限（`adb.py` 提供 `grant_permission` / `allow_overlay` 辅助方法，当前
   P0 热循环不会自动改权限，避免静默改变被测环境）。车机侧的 Wi-Fi/热点条件需
   与 WinPlay profile/场景匹配。
5. **WinPlay 模板**：准备一份 `winplay-bench-run/v1` JSON 配置模板。模板中的
   `auth.dir`/`auth.keyPath`/`auth.certPath`、`state.dir`/`state.seedFrom`、hook
   `cwd` 可写相对模板所在目录的路径（sidecar 派生配置时会解析为绝对路径）；
   `scenario` 先相对模板目录查找，找不到再相对 WinPlay 根目录查找。WinPlay
   引擎/依赖先按其仓库 `docs/HEADLESS-BENCH-PHASE1.md` 准备完成。
6. **配对码环境变量**：sidecar 只从环境变量读取配对码，默认
   `LAB_BRIDGE_PAIR_CODE`，可通过 `--pair-code-env` 改变量名；不会从 argv 读，
   也不会打印。

## 运行

在 mcarplay 仓库根目录执行（把路径换成自己的）：

```bash
export LAB_BRIDGE_PAIR_CODE='你的配对码'

# 冷启动：可选 --restart-app 先 force-stop 再拉起；--audio 请求声音
python -m tools.lab cold-start \
  --winplay-root /path/to/WinPlay4mcarplay \
  --config /path/to/run-template.json \
  --evidence-dir ./lab-evidence \
  --audio --restart-app

# 20 次顺序重连：每个 cycle 一个独立 WinPlay run/runId，共享持久 state.dir
python -m tools.lab reconnect \
  --winplay-root /path/to/WinPlay4mcarplay \
  --config /path/to/run-template.json \
  --evidence-dir ./lab-evidence \
  --cycles 20
```

常用选项：`--package`（默认 `com.mcarplay.app.rd`）、`--adb`、`--serial`（只用于
`adb -s`，会加入脱敏列表）、`--port`（默认 8787）、`--pair-code-env`、`--audio`、
`--no-llm`、`--cycle-timeout`、`--bridge-connect-timeout`、`--cleanup-timeout`、
`--launch-timeout`、`--node`。

### 单个测试 cycle 的确定性步骤

1. 确认 APK 已安装、必要时拉起进程、确保 `adb reverse tcp:<port> tcp:<port>`；
   等待 Remote Bridge 客户端 `hello` 配对（仅 loopback）。
2. 预检查询 `get_app_health` / `get_runtime_capabilities` / `get_permission_state`
   并记录结构化结果。
3. 读取 `get_session_snapshot`；若上一轮会话仍 busy，先 `stop_connection` 并等待
   idle。
4. 启动一次 WinPlay bench run（等待 control 文件 `ok:true && ready:true`）。
5. 发 `ensure_foreground`，成功后发 `start_connection {"audio": <bool>}`；前置
   条件不满足会拿到结构化 `code`（如 `CARWITH_UNAVAILABLE`、
   `SHIZUKU_NOT_READY`、`BLUETOOTH_PERMISSION_DENIED`、
   `AUDIO_PROJECTION_REQUIRED`、`START_REJECTED`）。
6. 轮询 WinPlay `/v1/status` 直至 `streaming`（同时消费 SSE 记录事件，以 status
   为准对账）；轮询手机快照直到 `connected:true && framesSent>0`，并断言
   `audioEnabled == 请求值`。
7. `POST /v1/complete` 触发 WinPlay 收尾，等待进程退出、校验 `summary.json` 与
   退出码；最后 `stop_connection` 并等待手机回到 idle。

任一步失败立即停止后续 cycle（fail-fast），采集当前手机快照、app health、桥事件/
日志尾部、WinPlay status/SSE 事件/摘要/合规检查结果，落盘证据并调用失败分析器。

重连套件自动把模板派生一份配置到临时工作目录（`state.mode=persistent`，
`state.dir` 位于该临时目录内且所有 cycle 共享；`outputDir` 指向套件证据目录）。
套件结束后临时目录被删除，只保留脱敏后的证据。

## 证据、退出码与脱敏

证据目录结构：

```
<evidence-dir>/<suite-id>/
  lab-report.json          # mcarplay-lab-report/v1（始终写入，已脱敏）
  winplay/<run-id>/...     # 每次 WinPlay run 的输出/证据
  failure-bundle.json      # 仅失败时：mcarplay-lab-failure-bundle/v1（脱敏）
  failure-analysis.json    # 仅失败时：mcarplay-lab-failure-analysis/v1
```

CLI 退出码：`0 PASS`、`1 PRODUCT_FAIL`（被测应用/连接行为失败）、
`2 ENV_ERROR`（配置/ADB/桥/WinPlay 启动环境问题）；CLI 自身参数/配对码缺失也
返回 `2` 并输出 `mcarplay-lab-cli-error/v1` JSON。异常分析器不会掩盖原始失败：
原始失败仍写入报告与证据包，分析结果记为 `error`。

脱敏在写入证据和发送 LLM 请求之前执行，覆盖：已知配对码/Bearer token/ADB serial
字面量（并忽略 <4 字符的短串）、PEM 私钥块、`password/token/secret/device_id/
serial=...` 等键值、SSID/BSSID、MAC、IPv4/IPv6、邮箱、手机号、40+ 位十六进制串、
URL；仅在内存保留的桥日志在入队前也先脱敏。报告不包含配对码、token、serial；
手机 `get_session_snapshot` 不返回原始车机 Wi-Fi SSID（`phaseHint` 中的 SSID 被
替换为 `<car-wifi>`，仅提供 `carWifiKnown`）。sidecar 只连接/校验 loopback 地址，
不依赖云端。

## 失败时 LLM 分析（可选）

仅在套件失败且配置了以下环境变量时调用，正常路径不产生任何 LLM 请求：

```bash
export LAB_LLM_BASE_URL='http://127.0.0.1:8000/v1'   # OpenAI 兼容 base，自动追加 /chat/completions
export LAB_LLM_API_KEY='...'
export LAB_LLM_MODEL='...'
export LAB_LLM_TIMEOUT=60
```

请求体带脱敏后的失败证据包（JSON）和固定 system prompt（要求模型做测试工程师：
给出根因假设、已排除项、下一步最小化确定性检查，不复述证据、不输出密钥）。
响应文本再次脱敏后写入 `failure-analysis.json`。使用 `--no-llm` 可显式跳过。

## 测试与校验

```bash
# 只跑 Lab sidecar（标准库，无第三方依赖）
python -m unittest discover -s tools/lab/tests -t .

# 仓库 tools 测试发现（含已有工具）
python -m unittest discover -s tools -p 'test_*.py' -q

# 可选：用真实 WinPlay CLI（其自带 fake bench engine）+ 假手机 WS 客户端做本机集成测试
# 未设置 LAB_WINPLAY_ROOT 时自动跳过；不需要 Android 设备
LAB_WINPLAY_ROOT=/path/to/WinPlay4mcarplay \
  python -m unittest tools.lab.tests.test_integration_winplay -v

# mcarplay Kotlin 侧（remote bridge + usb，及格式检查）
./gradlew spotlessCheck
./gradlew :app:testRemoteDebugUnitTest --tests 'com.mcarplay.app.bridge.*' --tests 'com.mcarplay.app.usb.*'
```

## 协议 v2 白名单命令补充

旧命令 `ping`、`get_state`、`stop_connection`、诊断导出类命令保持不变
（`get_state` 文本格式与旧调用方兼容；`cmd.result` 在旧 `ok/detail` 之外可选携带
`code`/`data`）。`start_connection` 支持参数 `{"audio": bool}` 并在启动前做结构化
前置检查。P0 新增：

- `get_session_snapshot`：结构化会话快照（phase/active/connected/framesSent/
  audioEnabled 等，无原始 SSID）；
- `get_runtime_capabilities`：协议版本、包/版本、Android SDK、视频源、CarWith
  组件与后台启动能力、Shizuku 状态、悬浮窗/通知监听/电池豁免；
- `get_permission_state`：关键权限与 MediaProjection 状态；
- `get_app_health`：桥协议版本、日志序号、进程运行时长、会话运行状态；
- `ensure_foreground`：请求把主界面带到前台（失败返回
  `FOREGROUND_REQUEST_FAILED`）；
- `reset_test_session`（P1）：优雅断开并同步等待清理完成（上限 8s），清除本次
  会话的临时音频请求；不触碰配对码/设备身份（`BridgePrefs`）或用户配置。返回
  `previousActive`/`cleanupComplete`/`audioEnabled`/`snapshot`；超时或仍未空闲返回
  `RESET_TIMEOUT` / `RESET_INCOMPLETE`，不静默成功；
- `set_test_config`（P1）：仅接受类型化白名单配置并整批校验后原子写入，活动会话
  期间返回 `SESSION_ACTIVE`。允许项：`videoSource`（`carwith`|`dashboard`）、
  `displayScalePercent`（30..160 且步进 5 的整数）、`displayFps`（30|60）、
  `screenOffOnConnect`（布尔）、`autoPlayOnConnect`（布尔）；未知 key 返回
  `UNKNOWN_CONFIG_KEY`，非法值/类型返回 `INVALID_CONFIG_VALUE`，返回
  `changed` 与 `current` 并写入脱敏后的主日志。

`BridgeClient` 对本机 loopback 地址（`127.0.0.1`/`localhost`/`::1`）绕过蜂窝
路由兜底，直接走默认 socket，保证 `adb reverse` 的 loopback sidecar 在车机会话
期间可达。
