# 上车自动连接

本文说明 mcarplay 的零操作上车流程、首次授权范围、取消规则、冷启动边界和验收方法。

**状态：** 代码路径已实现并通过 JVM/静态门禁；截至 2026-12-01，尚无新增实车样本证明
「锁屏点火 → 车机实际出画/出声/触控」的完整验收。本文不把 HeadUnit-1 台架的蓝牙首连或
首帧发送结果扩大为任意车型兼容结论。

## 目标与前提

用户首次完成以下准备后，手机可以留在锁屏状态。车辆点火使目标车机回连蓝牙时，
mcarplay 自动启动前台服务、完成 iAP2/AirPlay、加入车机网络、启动 CarWith 并发送首帧。

1. 在系统中与目标车机配对，并在 mcarplay 的「目标车机」中选择它。未选择时仍会按蓝牙
   设备类别和名称过滤，但选定目标能显著降低把其它车载音响误当接收端的概率。
2. 允许 `BLUETOOTH_CONNECT`。Android 13+ 还需允许「附近 WLAN 设备」；Android 12/12L
   还需位置权限和位置服务。
3. 允许「显示在其他应用上层」。Android 12+ 后台启动前台服务需要它；已有 Shizuku 时，
   蓝牙触发路径会在启动服务前尝试补授该 appop。Android 15+ 若系统同时要求可见悬浮窗，
   仍以系统实际放行为准。
4. 给 mcarplay 的省电策略设为「无限制」。HyperOS 未豁免时，锁屏后可能冻结进程并断网。
5. 小米 CarWith 需要「后台弹出界面」权限。没有该权限时，CarPlay 链路可能建立到
   `RECORD`，但 CarWith 入口无法在后台打开，诊断会落在 `CARWITH_ENTRY_BLOCKED`、
   `CARWITH_ENTRY_NOT_OBSERVED` 等状态。
6. Shizuku 是可选辅助能力。没有它时仍可走手动连接和系统允许的 Wi-Fi 路径，但静默
   `cmd wifi connect-network`、通知使用权补授、CarWith 后台入口和触控注入会退化。

首次 Wi-Fi 加入可能由 Android 显示网络确认框。用户完成一次选择并被系统记住后，同一网络
可以无弹窗绑定。应用不能把「已记住」当作可删除或可绕过的授权；如果系统再次询问，仍需要
用户确认，或改用「始终系统 WLAN（车机网络）」+ Shizuku 的静默路径。三态「互联网网络」策略
仅在每次连接开始时按 Shizuku 是否就绪冻结一次；会话中途状态变化不会翻转本轮策略。

## 触发与启动顺序

1. 清单静态注册的 `CarBluetoothReceiver` 接收目标车机的 `ACTION_ACL_CONNECTED`；
   进程被系统回收时也会被该广播拉起。
2. 接收器按目标地址、车机类别、手动断开冷却和自动重连熔断过滤，随后生成一个
   `AutoConnectRequest`。同一地址 2 秒内、中间没有 `ACTION_ACL_DISCONNECTED` 的重复
   `CONNECTED` 广播不会再次排队。
3. `goAsync()` 保持广播完成权；后台线程在需要时补授悬浮窗 appop，然后调用
   `startForegroundService`。请求号随 intent 传给服务。
4. 服务**先**声明 `connectedDevice` 前台类型，再检查开关、请求号、30 秒手动断开冷却和
   自动重连熔断。任何拒绝都先进入前台再停止，避免冷启动时触发
   `ForegroundServiceDidNotStartInTimeException`。
5. 会话初始化前后各复核一次开关和请求号；通过后才创建会话、选择音频默认值并调用
   `SessionController.startConnection(automatic = true)`。
6. 控制器再次复核开关和请求号，然后执行既有蓝牙、Wi-Fi、AirPlay、RECORD、CarWith
   首帧和视频发送流程。

## 取消与重试上限

- 关闭「上车自动连接」会立即作废尚未进入会话的请求。已经建立的会话不会被设置页直接拆除；
  用户仍可用「断开连接」结束它。
- 手动点「连接」会取消待执行的自动启动，并清除手动断开冷却与自动重连熔断。
- 手动断开在取消排队请求的同时记录 30 秒冷却，只作用于当前目标车机。
- 同一接收端连续 3 轮在出画前失败后，自动重连暂停 3 分钟。手动连接不受该熔断限制。
- 若启动被上一轮 teardown 延迟，服务与已领取的投屏令牌会保留到重试完成；只有重试被取消、
  超时或 ACL 断开进入普通收尾时才释放空闲前台服务。
- Wi-Fi 手动加入、WLAN 开关等待和系统确认框各有有限等待时间，不会无限重试。
- 车机如果只能由用户在车机侧点按发起 CarPlay，手机端不能伪造这一步；请按车机提示操作，
  并把诊断报告和操作时刻一起提供。

## 冷启动与系统边界

| 状态 | 当前行为 |
| --- | --- |
| 应用退到后台 | 静态接收器、前台服务和部分唤醒锁继续工作；锁屏前必须已允许必要权限并豁免省电限制。 |
| 锁屏/Doze 下需要请求 CarWith 入口（实验，`compat_carwith_entry_retry`，默认关） | 开启后不立即做无效的一次性入口请求；亮屏解锁并退出 Doze 后由电源广播在后台补请求一次。若七路等待窗口内仍未解锁，本轮按超时结束并报 `CARWITH_ENTRY_DEFERRED`；入口请求后再次锁屏并恢复时最多再补一次（3 s 节流、节流内唤醒会定时补发、每会话最多两次）。七口就绪或视频到达后不再因锁屏/解锁重新拉起入口；无法注册电源广播时回退旧的一次性入口请求。开关关闭（默认）时保持 #251 之前的行为：首次连接失败立即请求一次入口，不注册电源广播。 |
| 进程被系统回收 | 目标车机下一次 ACL 连上时可冷启动进程并走同一流程。 |
| 用户「强行停止」应用 | Android 会移除静态接收器、Job、闹钟等投递，直到用户再次手动打开应用。mcarplay 不绕过这一系统限制。 |
| 重启后、首次解锁前 | 应用不是 direct-boot-aware，凭据存储、SharedPreferences 和 Shizuku 均不可按普通路径使用；重启广播也未注册。解锁后是否收到迟到的 ACL 广播取决于系统；不能假定会自动补发，需以实测记录为准。 |
| Shizuku 未运行 | 蓝牙与网络路径可按系统授权情况继续；静默 Wi-Fi、入口和触控可能不可用。诊断会记录 Shizuku 状态和具体失败阶段。 |
| 旧版 CarWith 入口不可用 | 七路端口不会就绪；诊断停在 CarWith 入口/监听阶段，不能把「通知出现」当成已经投屏。 |

「进程被回收」与「强行停止」是不同系统状态。前者可由豁免广播重新拉起，后者只能由用户
主动解除；验收报告必须写清是哪一种。

## 诊断关联

自动连接在会话时间线开始前先写独立的 `AUTO_CONNECT` JSONL 事件：

- `stage=ACL_TRIGGER`：`ACCEPTED` 或 `DUPLICATE`；
- `stage=FOREGROUND_SERVICE`：`STARTED`、`REQUESTED`、`FAILED`；
- `stage=SESSION_START`：`REQUESTED`、`STARTED` 或 `REJECTED`；
- `stage=CANCEL`：`CANCELLED` 或 `REJECTED`，附固定原因（如 `auto_connect_disabled`、
  `manual_stop_cooldown`、`request_cancelled`）。

请求号只在本进程内关联广播、服务和控制器；进入会话后，事件中的 `attempt` 与既有
`BT_LINK`、`WIFI_JOINED`、`RECORD`、`CARWITH_FRAME`、`FIRST_VIDEO` 里程碑使用同一个
attempt id。事件不记录蓝牙地址、SSID、密码或原始异常文本。

## 实车验收记录

每组至少记录：

- 手机型号、HyperOS/Android 版本；
- CarWith、小米 CarLife、mcarplay 版本；
- 车机品牌/型号/固件和接收端固件；
- 连接步骤、点火时刻、锁屏状态，以及应用原本在后台还是进程已被回收；
- 首次 Wi-Fi 授权是否已经记住，是否出现任何系统弹窗；
- 诊断报告 ID，以及 `AUTO_CONNECT`、`WIFI_JOINED`、`RECORD`、`CARWITH_FRAME`、
  `FIRST_VIDEO` 的时间；
- 用户对车机实际画面、所选音频模式和触控的确认。

必须分别覆盖：后台、进程回收、手动断开取消、关闭自动连接取消、冷却/熔断、强行停止、
重启后首次解锁前、Shizuku 未运行和旧版 CarWith 入口不可用。未取得上述证据前，不把某个
手机、车型或固件标记为已支持。
