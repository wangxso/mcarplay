# EX-00 单轮结果模板

按[操作手册](../EX00.md)在授权本地复制，每个 attempt 一份。默认 `BLOCKED`，无直接证据的事实填 `UNKNOWN`。
只摘录人工审阅通过的元数据。原始文件、绝对时间、设备信息和私有映射表留在本地。

| 字段 | 本轮 |
| --- | --- |
| 层级 / 场景 / 参考或候选 | L2、L3、L4 分列 / 已知可连、可复现失败分列 / `role` |
| `run_id` / `attempt_id` / `peer_alias` | 待填 |
| 重试归属 | 时间线 BEGIN、进程、目标、窗口和拨号编号能否排除跨 `bt_retry`，不确定填 `UNKNOWN` |
| 标准发布版 tag / commit / variant / APK SHA-256 | 待核对 |
| 冻结候选 commit / variant / APK SHA-256 | 待核对 |
| 对照条件 | 同手机、系统、接收端实例和固件、配对状态、设置、步骤是否一致，有何偏差 |
| 观察范围 | 相对窗口长度、各时钟域及 ±ms、首尾漂移、是否跨重启或校时 |
| 标准版 `BT-DIAG` 对时 | 本地 `HH:mm:ss.SSS` 为异步写盘时间。记录 `date_anchored`、时区与换日是否核实、事件时刻依据和 `queue_error_ms` 上界。无法限定时该行 `at_ms=UNKNOWN` 或整源不完整 |
| 抓包质量 | 文件数、记录数、起讫相对时间、完整、过滤、截断/SDP 截断、丢包、轮转/缺段、目标映射依据 |
| 缺失与替代 | `incomplete_sources`、`excluded`、不可判原因、可用替代来源及局限 |

相对时间以窗口开始为零。每项标注 `source`、审阅表行号、`t_ms ± error_ms` 和适用的 `Snn` 或 `Dnn`。多次事件逐行扩展。

| 观察 | 事实 / 结果 | 来源与时间 |
| --- | --- | --- |
| 本机 EIR、Inquiry Scan、SDP 注册和缓存 | UNKNOWN | |
| 应用 `SDP_QUERY` 结果及是否继续拨号 | UNKNOWN | |
| 手机发现对端 / 对端发现手机 / 车机入口显示与点选 | UNKNOWN | |
| ACL 发起方、完成状态、断开原因与重连分段（不填 handle） | UNKNOWN | |
| 对端查本机 → 本机响应，查询范围、续传及最终结果 | UNKNOWN | |
| 本机查对端 → 对端响应，查询范围、续传及最终结果 | UNKNOWN | |
| RFCOMM PSM 发起方 / 目标数据 DLC 建立方向 / TX、RX | UNKNOWN | |
| 目标 DLC 关闭方、信令、原因是否可知 | UNKNOWN | |
| App create / connect / accept / 能力口，接收端独立观察 | UNKNOWN | |
| App `BT_LINK` / `IAP2_IDENTIFIED` | UNKNOWN | |
| 首败之前最后成功里程碑 | UNKNOWN | |
| 首个明确失败阶段和原因 / 后续恢复 | UNKNOWN | |
| 现场最终结果（与首败独立）及未证实的假设 | UNKNOWN | |

| 验收账本 | 新成功轨迹 | 新失败轨迹 |
| --- | --- | --- |
| L2 虚拟接收端 | 未测 | 未测 |
| L3 本地实体台架或停车实车 | BLOCKED | BLOCKED |
| L4 社区授权实体样本 | BLOCKED | BLOCKED |

- [ ] 已获本轮授权，已安全停车或在隔离台架，已关闭采集。
- [ ] 两个构建和本轮身份核对无误，目标服务、时钟误差与证据出处均可在本地复核。
- [ ] 已逐项审阅摘要并排除标识、认证、凭据、载荷、无关流量及任何原文，参与者单独同意分享所选元数据。
