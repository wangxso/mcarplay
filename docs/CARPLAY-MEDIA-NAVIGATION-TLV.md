# CarPlay iAP2 Now Playing 与 Route Guidance 消息结构

- 整理日期：2026-12-03
- 目标工程：`mcarplay`（Android 作为 CarPlay 手机端 / AirPlay sender）
- 固件基准：`iPhone18,3_26.0_23A341_Restore.ipsw`（iOS 26.0，Build `23A341`）
- 主要证据：`CoreAccessories.framework/Support/accessoryd` 的 Now Playing、Navigation handler；公开 iAP2 Accessory Interface Specification 字段映射
- 用途：给 mcarplay 增加原生媒体卡、仪表盘导航和车道箭头能力

## 1. 两条显示路径

CarPlay 主屏和车机原生界面使用不同数据路径：

| 目标界面 | 数据通道 |
| --- | --- |
| CarPlay 主屏 | 手机生成的 H.264 视频，通过主屏 `SETUP` 的 `type=110 dataPort` 发出 |
| 车机原生媒体卡 | iAP2 Control Session 的 `0x5000/0x5001` |
| 车机仪表盘或 HUD 导航 | iAP2 Control Session 的 `0x5200/0x5201/0x5202/0x5204` |

歌名和地图箭头只要已经绘制在视频帧中，就会沿主屏视频路径显示，不需要额外发送 iAP2 元数据。只有车机要在自己的原生界面重复绘制时才需要 Now Playing 和 Route Guidance。

## 2. 传输外壳

### 2.1 iAP2 Link 帧

Classic RFCOMM、USB iAP、网络虚拟 iAP2 都可能承载同一套 iAP2 Link 和 CSM。具体承载不影响下面的 CSM 字段。

```text
u16 start          = 0xFF5A
u16 totalLength    // 包含头、payload 和尾部 checksum
u8  control
u8  sequence
u8  acknowledgement
u8  sessionId
u8  headerChecksum
bytes payload
u8  payloadChecksum
```

Control Session 的 `sessionId` 以本轮 SYN 会话表为准。mcarplay 本地提案默认是 `10`；对端也可能声明其他 ID，例如奥迪路径中的 `1`。

### 2.2 CSM 消息

Control Session 的 payload 是连续 CSM 帧：

```text
u16 start       = 0x4040
u16 totalLength // 包含 6 字节 CSM 头
u16 messageId
bytes body
```

### 2.3 TLV 参数

CSM body 由参数组成：

```text
u16 parameterLength // 包含 4 字节参数头
u16 parameterId
bytes value
```

组参数的 `value` 又是完整子 TLV 序列。所有整数为大端。字符串为 NUL 结尾 UTF-8。

```text
group 0
  child 0: value
  child 1: value
group 1
  child 0: value
```

空标记参数只包含 4 字节头，用于订阅或表示“该属性存在”。未知字段可以忽略；已知字段结构错误时，应拒绝整条更新，避免把半条状态写入缓存。

## 3. Now Playing

### 3.1 消息目录

| 消息 | 方向 | 用途 |
| --- | --- | --- |
| `0x5000 StartNowPlayingUpdates` | 车机 → 手机 | 订阅媒体项和播放状态字段 |
| `0x5001 NowPlayingUpdate` | 手机 → 车机 | 初始快照和后续增量更新 |
| `0x5002 StopNowPlayingUpdates` | 车机 → 手机 | 停止订阅 |
| `0x5003 SetNowPlayingInformation` | 车机 → 手机 | 设置手机报告的播放进度 |

### 3.2 `0x5000` 订阅结构

```text
0x5000
  group 0: MediaItemAttributeSubscription
    0 persistentId
    1 title
    4 durationMs
    6 album
    7 albumTrackNumber
    8 albumTrackCount
    12 artist
    14 albumArtist
    21 likeSupported
    23 liked
    26 artworkTransferId
  group 1: PlaybackAttributeSubscription
    0 playbackStatus
    1 elapsedMs
    2 queueIndex
    3 queueCount
    5 shuffleMode
    6 repeatMode
    7 appName
    8 libraryUniqueId
    12 playbackSpeed
    13 canSetElapsedTime
    16 appBundleId
```

订阅字段使用空值标记。车机可以只请求其中一部分；手机首包发送请求字段的当前值，后续只发送发生变化的字段和必要进度。

### 3.3 `0x5001` 媒体项字段

顶层参数组 `0`：

| 字段号 | 字段 | 线格式 | 说明 |
| --- | --- | --- | --- |
| `0` | `persistentId` | `u64` | 跨更新稳定的媒体项标识 |
| `1` | `title` | string | 歌曲或媒体标题 |
| `2` | `mediaTypes` | `u32` | 位图，可组合 Music、Podcast、AudioBook |
| `4` | `durationMs` | `u32` | 时长，毫秒 |
| `6` | `album` | string | 专辑名 |
| `7` | `albumTrackNumber` | `u16` | 专辑轨道号 |
| `8` | `albumTrackCount` | `u16` | 专辑轨道总数 |
| `12` | `artist` | string | 艺术家 |
| `14` | `albumArtist` | string | 专辑艺术家 |
| `21` | `likeSupported` | bool | 支持“喜欢” |
| `22` | `banSupported` | bool | 支持“屏蔽” |
| `23` | `liked` | bool | 当前已喜欢 |
| `24` | `banned` | bool | 当前已屏蔽 |
| `25` | `residentOnDevice` | bool | 媒体已驻留本机 |
| `26` | `artworkTransferId` | `u8` | 封面 File Transfer ID |
| `27` | `chapterCount` | `u16` | 章节数量 |

核心字段 `0/1/4/6/12/14/26` 已由公开 R32 映射和参考发送端共同使用。`2/7/8/21..27` 为可选扩展，未订阅时不要发送。

### 3.4 `0x5001` 播放状态字段

顶层参数组 `1`：

| 字段号 | 字段 | 线格式 | 说明 |
| --- | --- | --- | --- |
| `0` | `playbackStatus` | `u8` | 见下表 |
| `1` | `elapsedMs` | `u32` | 当前播放进度 |
| `2` | `queueIndex` | `u32` | 播放队列索引 |
| `3` | `queueCount` | `u32` | 队列项目数 |
| `4` | `queueChapterIndex` | `u32` | 队列内章节索引 |
| `5` | `shuffleMode` | `u8` | 随机播放模式 |
| `6` | `repeatMode` | `u8` | 重复播放模式 |
| `7` | `appName` | string | 媒体应用显示名 |
| `8` | `libraryUniqueId` | `u64` | 媒体库唯一 ID |
| `9` | `radioAdvertisement` | bool | 当前为广播广告 |
| `10` | `radioStationName` | string | 广播电台名 |
| `12` | `playbackSpeed` | `u16` | `100 = 1.0x`，`0` 表示未知 |
| `13` | `canSetElapsedTime` | bool | 是否接受车机设置进度 |
| `14` | `queueListAvailable` | bool | 队列列表是否可用 |
| `15` | `queueListTransferId` | `u8` | 队列列表 File Transfer ID |
| `16` | `appBundleId` | string | 媒体应用 bundle ID |
| `17` | `queueListContentTransferStartIndex` | `u32` | 队列窗口起点 |

播放状态：

| 值 | 含义 |
| --- | --- |
| `0` | stopped |
| `1` | playing |
| `2` | paused |
| `3` | seek forward |
| `4` | seek backward |

### 3.5 `0x5002` 和 `0x5003`

```text
0x5002 StopNowPlayingUpdates
  body: empty

0x5003 SetNowPlayingInformation
  0 elapsedMs: u32
  1 queueIndex: u32
  2 queueListContentTransferStartIndex: u32
```

`0x5003` 是车机把绝对进度、队列位置或队列窗口写给手机，不应被手机当作元数据回发。只有最近一次播放状态声明了 `canSetElapsedTime=true` 时，手机才应接受进度设置。

### 3.6 建议状态结构

```kotlin
data class NowPlayingMediaItem(
    val persistentId: ULong? = null,
    val title: String? = null,
    val mediaTypes: UInt? = null,
    val album: String? = null,
    val trackNumber: UShort? = null,
    val trackCount: UShort? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val durationMs: UInt? = null,
    val artworkTransferId: UByte? = null,
    val likeSupported: Boolean? = null,
    val banSupported: Boolean? = null,
    val liked: Boolean? = null,
    val banned: Boolean? = null,
    val residentOnDevice: Boolean? = null,
    val chapterCount: UShort? = null,
)

data class NowPlayingPlayback(
    val status: PlaybackStatus? = null,
    val elapsedMs: UInt? = null,
    val queueIndex: UInt? = null,
    val queueCount: UInt? = null,
    val queueChapterIndex: UInt? = null,
    val shuffleMode: UByte? = null,
    val repeatMode: UByte? = null,
    val appName: String? = null,
    val libraryUniqueId: ULong? = null,
    val radioAdvertisement: Boolean? = null,
    val radioStationName: String? = null,
    val appBundleId: String? = null,
    val playbackSpeedX100: UShort? = null,
    val canSetElapsedTime: Boolean? = null,
    val queueListAvailable: Boolean? = null,
    val queueListTransferId: UByte? = null,
    val queueListContentTransferStartIndex: UInt? = null,
)

data class NowPlayingState(
    val media: NowPlayingMediaItem? = null,
    val playback: NowPlayingPlayback? = null,
)

enum class PlaybackStatus(val wireValue: UByte) {
    STOPPED(0u),
    PLAYING(1u),
    PAUSED(2u),
    SEEK_FORWARD(3u),
    SEEK_BACKWARD(4u),
}
```

`null` 表示本次不下发该字段，不要把它编码成空字符串或 `0`。

### 3.7 发送示例

```kotlin
fun encodeNowPlayingUpdate(state: NowPlayingState): ByteArray {
    val media = state.media?.let { item ->
        buildGroup(0) {
            item.persistentId?.let { addU64(0, it) }
            item.title?.let { addString(1, it) }
            item.durationMs?.let { addU32(4, it) }
            item.album?.let { addString(6, it) }
            item.trackNumber?.let { addU16(7, it) }
            item.trackCount?.let { addU16(8, it) }
            item.artist?.let { addString(12, it) }
            item.albumArtist?.let { addString(14, it) }
            item.mediaTypes?.let { addU32(2, it) }
            item.likeSupported?.let { addBool(21, it) }
            item.banSupported?.let { addBool(22, it) }
            item.liked?.let { addBool(23, it) }
            item.banned?.let { addBool(24, it) }
            item.residentOnDevice?.let { addBool(25, it) }
            item.artworkTransferId?.let { addU8(26, it) }
            item.chapterCount?.let { addU16(27, it) }
        }
    }

    val playback = state.playback?.let { item ->
        buildGroup(1) {
            item.status?.let { addU8(0, it.wireValue) }
            item.elapsedMs?.let { addU32(1, it) }
            item.queueIndex?.let { addU32(2, it) }
            item.queueCount?.let { addU32(3, it) }
            item.queueChapterIndex?.let { addU32(4, it) }
            item.shuffleMode?.let { addU8(5, it) }
            item.repeatMode?.let { addU8(6, it) }
            item.appName?.let { addString(7, it) }
            item.libraryUniqueId?.let { addU64(8, it) }
            item.radioAdvertisement?.let { addBool(9, it) }
            item.radioStationName?.let { addString(10, it) }
            item.playbackSpeedX100?.let { addU16(12, it) }
            item.canSetElapsedTime?.let { addBool(13, it) }
            item.queueListAvailable?.let { addBool(14, it) }
            item.queueListTransferId?.let { addU8(15, it) }
            item.appBundleId?.let { addString(16, it) }
            item.queueListContentTransferStartIndex?.let { addU32(17, it) }
        }
    }

    return encodeCsm(
        messageId = 0x5001,
        body = listOfNotNull(media, playback).reduce(ByteArray::plus),
    )
}
```

首次更新发送完整快照。后续可以只发送标题变化、播放状态变化、进度或封面 ID 变化。是否把进度设为周期上报，应结合车机 `0x5000` 订阅字段和现有媒体源刷新频率。

## 4. 封面 File Transfer

封面不使用 `0x5001` 携带大块图片。`0x5001/0/26` 只带 8 位 transfer ID，图片在 Link 会话表里 `sessionType=1` 的 File Transfer Session 中发送。

### 4.1 参考线格式

```text
SETUP
  transferId       u8
  command          u8 = 0x04
  fileSize         u64
  fileType         u16 = 0x0002    // JPEG，v2 格式

DATA
  transferId       u8
  flags            u8
  payload          bytes

flags:
  0x80 FIRST
  0x00 MIDDLE
  0x40 LAST
  0xC0 FIRST_AND_LAST

status command:
  0x01 START
  0x02 CANCEL
  0x05 SUCCESS
  0x06 FAILURE
```

### 4.2 发送约束

- JPEG 需要完整文件，不接受不完整图片作为成功结果。
- 新封面开始时应取消同一 transfer ID 的旧传输。
- transfer ID 必须与当前 `NowPlayingMediaItem.artworkTransferId` 一致。
- 图片传输与 CSM 共用同一 Link 的窗口、ACK、重传和关闭语义。
- 当前参考实现建议把图片限制在 4 MiB 内，并在背景缩小到最长边 512 px。
- `SETUP` 可能早于 `0x5001` 元数据到达时，应设置短的未关联截止时间。

## 5. Route Guidance

### 5.1 识别阶段：RouteGuidanceDisplayComponent

车机在 `0x1D01 IdentificationInformation` 内用 `Identify TLV 0x001E` 声明可显示的导航组件：

```text
Identify TLV 0x001E
  0 componentId                     u16
  1 name                            string
  2 maxCurrentRoadNameLength        u16
  3 maxDestinationNameLength        u16
  4 maxAfterManeuverRoadNameLength  u16
  5 maxManeuverDescriptionLength    u16
  6 maxManeuverCapacity             u16
  7 maxLaneGuidanceDescriptionLen   u16
  8 maxLaneGuidanceCapacity         u16
```

手机只向存在的 component ID 发送导航数据，并按最大长度裁剪字符串。没有显示组件时，主屏视频仍可显示箭头，但原生仪表盘没有目标。

### 5.2 消息目录

| 消息 | 方向 | 用途 |
| --- | --- | --- |
| `0x5200 StartRouteGuidanceUpdates` | 车机 → 手机 | 开始导航订阅 |
| `0x5201 RouteGuidanceUpdate` | 手机 → 车机 | 路线级信息 |
| `0x5202 RouteGuidanceManeuverUpdate` | 手机 → 车机 | 转向动作和路口信息 |
| `0x5203 StopRouteGuidanceUpdates` | 车机 → 手机 | 停止导航订阅 |
| `0x5204 RouteGuidanceLaneGuidanceInformation` | 手机 → 车机 | 车道信息 |

### 5.3 `0x5200` 开始订阅

```text
0x5200
  0 componentIds       repeated u16
  1 sourceName         string
  2 sourceSupportsRg   bool
  3 supportsExitInfo   bool
```

`componentIds` 引用识别阶段声明的组件。手机可据此决定向哪些仪表盘或 HUD 发送更新。

### 5.4 `0x5203` 停止订阅

`0x5203 StopRouteGuidanceUpdates` 由车机发给手机。停止后不再发送该 component 的路线更新。

### 5.5 `0x5201` 路线信息

| TLV | 字段 | 线格式 | 说明 |
| --- | --- | --- | --- |
| `0x0000` | `componentIds` | repeated `u16` | 目标显示组件 |
| `0x0001` | `routeGuidanceState` | `u8` | 路线状态 |
| `0x0002` | `maneuverState` | `u8` | 动作状态 |
| `0x0003` | `currentRoadName` | string | 当前道路 |
| `0x0004` | `destinationName` | string | 目的地 |
| `0x0005` | `eta` | `u64` | ETA |
| `0x0006` | `timeRemaining` | `u64` | 剩余时间 |
| `0x0007` | `distanceRemaining` | `u32` | 剩余距离 |
| `0x0008` | `distanceString` | string | 车机可直接显示的距离 |
| `0x0009` | `distanceUnits` | `u8` | 距离单位 |
| `0x000A` | `distanceToManeuver` | `u32` | 距下一动作 |
| `0x000B` | `distanceToManeuverString` | string | 显示字符串 |
| `0x000C` | `distanceToManeuverUnits` | `u8` | 距离单位 |
| `0x000D` | `maneuverList` | repeated `u16` | 动作索引列表 |
| `0x000E` | `maneuverCount` | `u16` | 动作总数 |
| `0x000F` | `visibleInApp` | bool | 导航是否在前台可见 |
| `0x0010` | `laneGuidanceIndex` | `u16` | 当前车道组 |
| `0x0011` | `laneGuidanceTotal` | `u16` | 车道组总数 |
| `0x0012` | `laneGuidanceShowing` | bool | 是否显示车道 |
| `0x0013` | `sourceName` | string | 导航源名称 |
| `0x0014` | `sourceSupportsRg` | bool | 源是否支持导航 |

路线状态：

| 值 | 含义 |
| --- | --- |
| `0` | no route set |
| `1` | route set |
| `2` | arrived |
| `3` | loading |
| `4` | locating |
| `5` | rerouting |
| `6` | proceed to route |

距离单位：

| 值 | 含义 |
| --- | --- |
| `0` | km |
| `1` | miles |
| `2` | m |
| `3` | yards |
| `4` | ft |

### 5.6 `0x5202` 动作信息

| TLV | 字段 | 线格式 | 说明 |
| --- | --- | --- | --- |
| `0x0000` | `componentIds` | repeated `u16` | 目标显示组件 |
| `0x0001` | `maneuverIndex` | `u16` | 动作索引 |
| `0x0002` | `description` | string | 动作描述 |
| `0x0003` | `maneuverType` | `u8` | 箭头和动作类型 |
| `0x0004` | `afterManeuverRoadName` | string | 动作后的道路 |
| `0x0005` | `distanceBetween` | `u32` | 动作间距 |
| `0x0006` | `distanceString` | string | 显示字符串 |
| `0x0007` | `distanceUnits` | `u8` | 距离单位 |
| `0x0008` | `drivingSide` | `u8` | `0` 右侧通行，`1` 左侧通行 |
| `0x0009` | `junctionType` | `u8` | 路口结构 |
| `0x000A` | `junctionAngles` | repeated `s16` | 路口进入/离开方向 |
| `0x000B` | `exitAngle` | `s16` | 环岛出口角度 |
| `0x000C` | `linkedLaneGuidance` | `u16` index + optional data | 关联车道组 |
| `0x000D` | `exitInfo` | raw/string | 出口信息 |

`maneuverType` 决定车辆仪表盘绘制的箭头。完整枚举：

| 值 | 含义 |
| --- | --- |
| `0` | no turn |
| `1` | left turn |
| `2` | right turn |
| `3` | straight ahead |
| `4` | U-turn |
| `5` | follow road |
| `6` | enter roundabout |
| `7` | exit roundabout |
| `8` | off ramp |
| `9` | on ramp |
| `10` | arrive, end of navigation |
| `11` | start route |
| `12` | arrive at destination |
| `13` | keep left |
| `14` | keep right |
| `15` | enter ferry |
| `16` | exit ferry |
| `17` | change ferry |
| `18` | start route with U-turn |
| `19` | U-turn at roundabout |
| `20` | left turn at end |
| `21` | right turn at end |
| `22` | highway off ramp left |
| `23` | highway off ramp right |
| `24` | arrive destination left |
| `25` | arrive destination right |
| `26` | U-turn when possible |
| `27` | arrive, end of directions |
| `28..46` | roundabout exit 1..19 |
| `47` | sharp left turn |
| `48` | sharp right turn |
| `49` | slight left turn |
| `50` | slight right turn |
| `51` | change highway |
| `52` | change highway left |
| `53` | change highway right |
| `255` | not set |

### 5.7 `0x5204` 车道信息

| TLV | 字段 | 线格式 |
| --- | --- | --- |
| `0x0000` | `componentIds` | repeated `u16` |
| `0x0001` | `laneGuidanceIndex` | `u16` |
| `0x0002` | `laneInformations` | nested TLV array |
| `0x0003` | `laneGuidanceDescription` | string |

`laneInformations` 每个车道：

| 子 TLV | 字段 | 线格式 |
| --- | --- | --- |
| `0x0000` | `laneIndex` | `u16` |
| `0x0001` | `laneStatus` | `u8` |
| `0x0002` | `laneAngles` | repeated `s16` |
| `0x0003` | `laneAngleHighlight` | `s16`，允许哨兵值 `1000` |

`laneStatus`：

| 值 | 含义 |
| --- | --- |
| `0` | not good |
| `1` | good |
| `2` | preferred |

`laneAngles` 的第一项可以作为方向回退；存在 `laneAngleHighlight` 时以它为准。

### 5.8 建议状态结构

```kotlin
data class LaneGuidanceLane(
    val index: UShort,
    val status: UByte,
    val angles: List<Short>,
    val angleHighlight: Short? = null,
)

data class LaneGuidance(
    val componentIds: List<UShort>,
    val index: UShort,
    val lanes: List<LaneGuidanceLane>,
    val description: String? = null,
)

data class Maneuver(
    val componentIds: List<UShort>,
    val index: UShort,
    val type: ManeuverType,
    val description: String? = null,
    val afterRoadName: String? = null,
    val distanceBetween: UInt? = null,
    val distanceString: String? = null,
    val distanceUnits: DistanceUnits? = null,
    val drivingSide: DrivingSide? = null,
    val junctionType: UByte? = null,
    val junctionAngles: List<Short> = emptyList(),
    val exitAngle: Short? = null,
    val linkedLaneGuidanceIndex: UShort? = null,
    val exitInfo: String? = null,
)

data class RouteGuidance(
    val componentIds: List<UShort>,
    val state: RouteGuidanceState,
    val maneuverState: UByte? = null,
    val currentRoadName: String? = null,
    val destinationName: String? = null,
    val eta: ULong? = null,
    val timeRemaining: ULong? = null,
    val distanceRemaining: UInt? = null,
    val distanceString: String? = null,
    val distanceUnits: DistanceUnits? = null,
    val distanceToManeuver: UInt? = null,
    val maneuvers: List<Maneuver> = emptyList(),
    val laneGuidance: List<LaneGuidance> = emptyList(),
    val visibleInApp: Boolean? = null,
)
```

### 5.9 发送顺序

```text
收到 0x5200
  → 保存 component ID 和容量
  → 发送 0x5201 初始路线快照
  → 对当前动作发送 0x5202
  → 有车道时发送 0x5204
  → 路线状态或距离变化时更新 0x5201
  → 动作变化时更新 0x5202
  → 车道变化时更新 0x5204
  → 收到 0x5203 后停止该组件更新
```

`0x5201` 可以独立更新路线状态和剩余距离；`0x5202` 应与 `0x5201.maneuverList` 中的动作索引一致；`0x5204.laneGuidanceIndex` 应与 `0x5202.linkedLaneGuidanceIndex` 对应。

## 6. mcarplay 实现边界

PR #235 的实现落点：

| 功能 | 位置 |
| --- | --- |
| Now Playing 状态与增量 | `iap2/NowPlayingState.kt` |
| Now Playing 订阅、增量与 CSM 编码 | `iap2/NowPlayingSession.kt`、`iap2/NowPlayingCodec.kt` |
| 封面 File Transfer | `iap2/FileTransferSender.kt`、`Iap2LinkEngine` 的 `sessionType=1` 路由 |
| Route Guidance 状态 | `iap2/RouteGuidanceState.kt` |
| Route Guidance 订阅、增量和 CSM 编码 | `iap2/RouteGuidanceSession.kt`、`iap2/RouteGuidanceCodec.kt` |
| 控制消息分发 | `airplay/VirtualIap2Link.kt` |
| Android 媒体与导航来源 | `media/MediaListenerService.kt`、`media/MediaToNowPlaying.kt`、`media/NavigationNotificationParser.kt`、`media/AmapBroadcastParser.kt`；可选的 CarWith 结构化来源见 `carlife/CarLifeHudSource.kt`、`media/CarLifeHudState.kt` |
| 会话桥接 | `session/MediaNavigationBridge.kt`、`SessionController` |

当前边界：

- Android 媒体会话提供 Now Playing 字段、播放状态和已压缩的 JPEG 封面；导航来源支持高德广播和导航通知。实验构建可在 CarWith 视频会话内确认并订阅 CarLife 导航模块，把同一权威会话的转向和距下一步作为第三路输入；该路径默认关闭，未实车验证。
- MIB3 的 `0x5000` 在订阅解析失败或没有可发送字段时仍回退到既有固定空态，保持仪表盘媒体通道存活。
- 主屏视频中已有的地图和箭头不重复通过 iAP2 发送；iAP2 路线引导用于车机原生仪表盘/HUD。
- JPEG 尺寸、字段省略和增量更新仍以车机实际接受情况为准，尚未形成统一车辆兼容性结论。

## 7. 验证清单

至少覆盖以下 JVM 测试：

1. `0x5000` 只订阅 title/artist 时，首包只发送已请求字段。
2. 播放状态变化只发送 `0x5001/1`，不清除媒体项。
3. `0x5003/0` 进度写入状态，但不触发媒体元数据重发。
4. 封面 SETUP 早于 `0x5001` 时进入有限等待。
5. JPEG 跨多个 File Transfer 分片时，FIRST/DATA/LAST 组合正确。
6. 新 transfer ID 取消旧图片，失败图片不覆盖上一张有效图片。
7. `0x5200` 后发送 `0x5201`、`0x5202`、`0x5204` 的顺序和 component ID 正确。
8. `maneuverType=28..46` 映射到环岛出口编号。
9. `laneAngleHighlight=1000` 不被当成无效角度丢弃。
10. `0x5203` 后不再发送对应组件的路线更新。

实车验证还需确认：

- 车机是否声明 `Identify TLV 0x001E`，以及它会请求哪些 component。
- 车机原生媒体卡是否接受空字段省略、增量更新和 `playbackSpeed=100`。
- 车机是否要求 JPEG 规格、最大尺寸或特定 `fileType`。
- 仪表盘是否按 `ManeuverType` 绘图，是否还需要 `JunctionAngles` 和 `LaneAngles`。

## 8. 证据与限制

固件中可定位的实现：

| 组件 | 符号 | 地址 |
| --- | --- | --- |
| accessoryd | `_iap2_nowPlaying_mediaItemAttributesUpdateHandler` | `0x10017fa9c` |
| accessoryd | `_iap2_nowPlaying_mediaItemArtworkUpdateHandler` | `0x100180390` |
| accessoryd | `_iap2_nowPlaying_playbackAttributesUpdateHandler` | `0x100180cd4` |
| accessoryd | `__startNowPlayingUpdatesHandler` | `0x100184c60` |
| accessoryd | `__stopNowPlayingUpdatesHandler` | `0x100186078` |
| accessoryd | `__setNowPlayingInfoHandler` | `0x1001861c8` |
| accessoryd | `_iap2_navigation_startRouteGuidanceHandler` | `0x10014e700` |
| accessoryd | `_iap2_navigation_stopRouteGuidanceHandler` | `0x10014ef34` |
| accessoryd | `_iap2_navigation_routeGuidanceManeuverUpdateHandler` | `0x100151b9c` |
| accessoryd | `_iap2_navigation_laneGuidanceInfoUpdateHandler` | `0x10015229c` |
| accessoryd | `_iap2_navigation_routeGuidanceUpdateHandler` | `0x100003184` |

公开字段映射参考：

- Apple Accessory Interface Specification R32 的 Now Playing 与 Route Guidance 章节
- WheelPlay `docs/MEDIA_SESSION.md` 的媒体字段映射
- `pvc1/mib2q-carplay-rgi` 的 `rgd_tlv.h` 和 `rgd_tlv.c` 导航 TLV 定义

限制：

- Now Playing 表中只列了当前实现和公开映射共同确认的核心字段；R32 的其他可选媒体属性和播放队列消息没有逐项复现。
- 参考 File Transfer 线格式用于指导实现，具体车机仍应通过 SETUP 应答和实际数据确认。
- 导航字段来自公开映射和固件 handler 对照，尚未对所有车型逐一实车验证。
- 本文件是协议与实现参考，不是车辆兼容性声明。
