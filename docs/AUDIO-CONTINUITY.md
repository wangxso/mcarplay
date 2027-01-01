# 音频连续性观测（MCA-324 / #339）

本文件记录 #296 / #339 在 [AudioSender](../app/src/main/java/com/mcarplay/app/audio/AudioSender.kt)
及其外部 PCM 源输入边界新增的本地观测：把「CarWith PCM 输入断流」「本地补静音」与
「同步包本地写入失败/恢复」拆成独立事件，避免把补静音误报为远端断包。发送策略、音量、
重试与既有日志文本保持不变。

## 范围与事件接口

- 事件名与关键属性见 `audio/AudioObservability.kt`：`AudioObservationSink`（`emit(name, attrs)`）、
  进程级接入口 `AudioObservationBus.install`，以及 `AudioContinuityReporter`（单流聚合状态机）。
- 上游工单 [A / MCA-323（#338）](https://github.com/wangxso/mcarplay/issues/338) 的 phone-trace/v1
  契约尚未合入本分支；本任务只提供最小、可独立测试的接入点，**不实现 Bridge、不新增 remote
  控制面或监听端口**。A 合入后由它实现 `AudioObservationSink` 并挂到 `AudioObservationBus`
  （或给 `AudioSender` 传 `observationSink`），把事件映射进 envelope。未安装 sink 时 reporter
  不创建、不排队、不做 I/O。
- 属性只含固定枚举、相对时间与计数，不含音频内容、设备标识、原始异常文本或日志原文；不记录
  任何音频。流代号由 `streamIdFactory` 生成（默认 `audio-<streamType>-<进程内递增序号>`），仅用于
  跨事件关联。`elapsedMs` 相对本条流 `beginStream` 的单调时钟，重启/重建后重新计时。

### 事件与字段

| 事件 | 触发边界 | inputKind | lossDomain |
| --- | --- | --- | --- |
| `source.audio.gap` | 连续真实 PCM 输入变为未观测（首帧本地补静音） | `UNOBSERVED` | `SOURCE_INPUT` |
| `source.audio.padding` | 本地生成静音帧补时间轴（含首帧立即报告与后续累计聚合） | `LOCAL_PADDING` | `SOURCE_INPUT` |
| `source.audio.resumed` | 本地重新观测到真实 PCM（恢复帧本地发送成功） | `REAL_PCM` | `SOURCE_INPUT` |
| `sender.audio.sync.error` | 同步包本地 UDP `send` 失败（类别复用 `classifySyncFailure`） | `NOT_APPLICABLE` | `SYNC_WRITE` |
| `sender.audio.sync.recovered` | `SyncSendPolicy` 判定本地写入恢复（临时恢复或降级确认恢复） | `NOT_APPLICABLE` | `SYNC_WRITE` |

共同属性：`streamId`、`elapsedMs`、`sampleRate`、`frameSamples`、`frameBytes`、`codec`、
`streamType`、`path`（`external_pcm` / `capture`）、`gapMs`、`compensatedFrames`、
`compensatedUnit=frame`、`compensatedSamples`、`compensatedBytes`、`consecutiveFailures`、
`errorCategory`（`NONE` / `PORT_REFUSED` / `TRANSIENT`）、`lossDomain`、`remotePacketLoss=false`、
`suppressedEvents`。

- `source.*` 额外带 `gapSequence`、`observedRealFrames`、`paddingEvents`；`padding`/`resumed`
  带 `foldedPaddingFrames`；`resumed` 带 `recoveryScope=LOCAL_PCM_INPUT`、
  `remoteDeliveryObserved=false`。
- `sync.error` 带 `errorEvents`；`sync.recovered` 带 `recoveryKind`（`TRANSIENT`/`DEGRADED`）、
  `recoveryScope=LOCAL_WRITE`、`remoteDeliveryObserved=false`。
- **语义边界**：`source.*` 只说明手机侧输入是否被观测/本地填充；`sender.audio.sync.recovered`
  只表示本地 `send` 恢复，UDP 单次成功不代表接收端收到或处理；补静音期间 `remotePacketLoss`
  始终为 `false`，不得解释为远端断包。接收侧收包/解码/静音判定由跨仓 F / G 的接收端观测负责。
- 同步失败计数：连续失败段内首个失败立即上报；后续失败按 5s 聚合（`suppressedEvents` 记录折叠数）。
  降级恢复时策略 `retries` 是进入降级后的重试次数，连续失败数按 `retries + 1`（含首次进入降级的
  失败）与本流实测计数取较大值；单次 `DegradedConfirm` 不算恢复。

## 聚合与限频

| 路径 | 规则 | 有界性 |
| --- | --- | --- |
| 外部 PCM 输入队列 | `ExternalPcmQueueSource` 容量 64；满时丢弃最旧块再入队（与原实现一致） | 有界队列，不随时间增长 |
| `source.audio.gap` | 每次断流一次（首帧补静音时） | 每次断流 1 条 |
| `source.audio.padding` | 首帧立即报告；之后最小间隔 1s 聚合累计帧数；恢复前补报未上报累计 | ≤ 断流秒数 + 2 条 |
| `source.audio.resumed` | 每次恢复一次，带本次断流总 `gapMs`/`compensatedFrames` | 每次断流 1 条 |
| `sender.audio.sync.error` | 首个失败立即报告；之后最小间隔 5s | ≤ 连续失败窗口秒数 / 5 + 1 |
| `sender.audio.sync.recovered` | 每次策略确认恢复一次；无失败时不报告 | 与失败段数相同 |

网格：reporter 不保存历史事件队列，只有固定标量计数器；仅在真正投递时构造属性表。投递在
独立锁内串行化，`endStream()` 返回后旧 epoch 回调（残留发送线程/同步线程）全部被丢弃，新流用新
epoch，互不串流。`AudioSender.stop()` 先 `endContinuity()` 再关闭 socket/中断线程；若 `stop()` 与
投递并发，`endStream()` 会等待在途投递完成后再返回。

## 舍入误差与补帧核算

`gapMs` 沿用原 `AUDIO: 外部 PCM 断流约 …ms` 日志的算法：`compensatedFrames × frameSamples × 1000 / sampleRate`
（整数向下取整），截断误差在 `[0, 1) ms`；精确时长可由 `compensatedSamples / sampleRate` 求得。
补帧数本身按 `ExternalAudioPacer` 的帧槽对齐（补静音宽限 120ms），相对名义断流会量化到帧槽边界，
误差小于 2 个帧长；下表为 `AudioContinuityTest` 用虚拟时钟、帧槽与 `gapStart=2s` 的确定值。

| 名义断流 | AAC-LC 48kHz / 1024 帧（#296 实际协商档位） | 精确补帧时长 / `gapMs` / 与名义差 | PCM 44.1kHz / 352 帧（CarWith 原始输入帧长） | 精确补帧时长 / `gapMs` / 与名义差 |
| --- | --- | --- | --- | --- |
| 448 ms | 21 帧 | 448.000 ms / 448 / 0 ms | 56 帧 | 446.984 ms / 446 / −1.016 ms |
| 1962 ms | 92 帧 | 1962.667 ms / 1962 / +0.667 ms | 246 帧 | 1963.537 ms / 1963 / +1.537 ms |
| 16192 ms | 759 帧 | 16192.000 ms / 16192 / 0 ms | 2029 帧 | 16195.193 ms / 16195 / +3.193 ms |
| 55914 ms | 2621 帧 | 55914.667 ms / 55914 / +0.667 ms | 7005 帧 | 55912.925 ms / 55912 / −1.075 ms |

AAC-LC 48kHz 的 21 / 92 / 759 / 2621 与 #296 报告中「补 21 / 92 / 759 / 2621 帧」一致；PCM
44.1kHz 是桥接前 CarWith 原始采样率，重采样到 48kHz 后实际由外部发送器按 48kHz/实际 codec
计帧。上表误差逐值由单测断言，不是经验容差。

## 测试与验证分级

- L1（纯软件单测，本仓库 `:app:testStandardDebugUnitTest`）：
  - `audio/AudioContinuityTest`：四档断流 + 连续输入对照（48kHz/AAC 1024 与 44.1kHz/PCM 352）、
    同步交替失败/恢复、降级拒绝交替（无假恢复）、连续失败聚合、无 PCM 断流仅同步事件、
    stop 后旧 epoch 迟到回调丢弃与新流隔离、压力（500k 帧补静音 / 1M 连续同步失败 /
    100k 次队列提交）下事件与队列有界、真实 `AudioSender` + 本地 UDP 回环接线（注入 sink）。
  - 既有 `AudioSenderTest`、`ExternalAudioPacerTest`、`SyncSendPolicyTest`、`PcmSilenceFaderTest`
    及架构护栏保持通过；发送策略、重试/退避、音量与既有日志不变。
- L2 台架离线 replay：上述虚拟时钟/脚本化输入即离线 replay，可重复 PASS；**它只验证手机侧
  观测逻辑，不代表 #296 真实故障已复现**，也不代表接收端收到/播放。
- L2 台架真机 live：**未验收（live 未验收）**。本次执行环境没有 Windows + Redmi K40S，未做
  真机采集，故不提供「K40S 与正常音源对照」实机证据，也不能把离线 PASS 当作实机结论。
- L3：仅用户手动提交的脱敏支持报告/日志，本任务不自动上传任何内容。

### L2 真机对照步骤（K40S + Windows，待具备设备后执行）

1. 用当前分支构建 `standard` debug/候选包安装到 K40S，并按需在 remote 诊断包中启用 A 的
   phone-trace 导出（A 合入后接 `AudioObservationBus`）；采集端只保存事件 NDJSON，不保存
   原始音频、PCM、播放录音或媒体文件。
2. 「正常音源」对照：连接支持 #296 场景的车机（例如 Unisoc UIS8141E / 接收端
   `srcvers=320.17.7` 的环境），持续播放音乐 ≥ 60s 不切歌、不暂停，导出 NDJSON；预期：
   无 `source.audio.gap`/`padding`/`resumed`，`sender.audio.sync.error` 为 0 或仅短暂零星且
   有对应 `recovered`（`recoveryScope=LOCAL_WRITE`），不出现 `remotePacketLoss=true`。
3. 「断流」对照：同一手机会话中分别制造短断流（暂停/切歌停顿，目标 ~0.4s、~2s、~16s）与
   长时间无播放（~56s），同时观察车机 `ECONNREFUSED` 场景（若复现）。预期：每次断流有
   `source.audio.gap`→`source.audio.padding`*→`source.audio.resumed`，`compensatedFrames ×
   frameSamples × 1000 / sampleRate` 与日志「补静音 N 帧」一致；同步拒绝/恢复只出现在
   `sender.audio.sync.*`，与 `source.*` 分列，停流后不再出现旧 `streamId` 事件。
4. 记录手机型号、HyperOS、CarWith 与小米 CarLife 版本、接收端型号/固件、步骤与脱敏 NDJSON
   摘要；合格判据是接收端收包连续性（F/G 跨仓断言）与上述事件分列同时成立，手机侧事件
   本身不宣称用户听感或车机出声。无设备时保留本步骤为待验收项。
