# iPhone CarPlay 连接发起参考与 mcarplay Android Sender 技术方案

- 报告日期：2026-12-02
- 参考固件：`iPhone18,3_26.0_23A341_Restore.ipsw`（iPhone 17，iOS 26.0，23A341，`v57ap`，arm64e）
- 参考工程：`mcarplay` `db7b797`（Android 手机作为 CarPlay sender，经 CarWith/CarLife 取媒体）
- 分析方式：AEA 系统卷导出、dyld shared cache 抽取、ObjC/Swift 元数据、符号表、反汇编、项目源码对照
- 证据边界：固件反汇编、源码核对和 JVM 单测。车机兼容性与端到端时序仍需实车或抓包验证。

## 0. 先给结论

`mcarplay` 已实现 **无线 CarPlay 手机端**的主要连接阶段。旧式凭据交换和 StartSession 有各自的触发条件，当前源码支持只从 `0x4301` 获得凭据和迟到端点。

```text
经典蓝牙 RFCOMM
  → iAP2 识别和认证消息处理
  → 按接收端使用 0x5702/0x5703、0x4300/0x4301，或组合两者
  → 关联或绑定车机网络
  → 使用已知端点，或通过 _carplay-ctrl 邀请和 _airplay._tcp 补全
  → AirPlay 协商、SETUP、RECORD
  → CarWith 视频/音频/触控
```

按承载、会话 ID 和端口查消息，请看 [iAP2 消息与端点速查](#34-iap2-消息与端点速查)。

1. **优先验证 iAP2 小窗口差异。** `accessoryd` 在窗口检查开启时按对端协商窗口限流。mcarplay 在部分纯 SYN 应答路径按本地 `127` 计窗，现有测试明确覆盖这一行为。先用对端窗口 `2/4` 验证突发及 ACK 后排空，再看已有车型是否有时序回归。[窗口实现](../app/src/main/java/com/mcarplay/app/iap2/Iap2LinkEngine.kt#L621) · [现有回归](../app/src/test/java/com/mcarplay/app/iap2/Iap2LinkEngineTest.kt#L749)
2. **收口已有的直连、发现和 attempt 归属。** 完整地址和端口已经能跳过 ctrl 邀请等待。把这条快路径、ctrl 辅助和 Bonjour 补全放到统一的决策入口，保留迟到 `0x4301` 与旧 attempt 隔离。[现有路径](../app/src/main/java/com/mcarplay/app/SessionController.kt#L3974)
3. **把认证能力、认证要求和结果分别记录。** `supportsMutualAuth`、AirPlay features、iAP2 认证阶段与 AirPlay 配对结果各自提供信息。只在有可靠证据表明车机强制某种认证而本端无法满足时，才定义为不支持。[认证能力位](../app/src/main/java/com/mcarplay/app/net/AirPlayFeatures.kt#L13)

RFCOMM 主路径已有 CSM 分段，剩余差异集中在部分虚拟链路发送入口。APTransport 的 `180 s` 来自重复停滞通知间隔，项目应继续按自身 UDP、RTSP 和媒体心跳的证据定位问题。[主路径分段](../app/src/main/java/com/mcarplay/app/iap2/Iap2SenderSession.kt#L1154) · [虚拟链路发送](../app/src/main/java/com/mcarplay/app/airplay/VirtualIap2Link.kt#L558) · [UDP 心跳](../app/src/main/java/com/mcarplay/app/airplay/AirPlayClient.kt#L583)

---

## 1. 证据与方法

### 1.1 固件目录

当前 IPSW 的主要文件：

- `iPhone18,3_26.0_23A341_Restore.ipsw`
- `23A341__iPhone18,3/044-21430-559.dmg.aea`

其中 `044-21430-559.dmg.aea` 是 iOS 26.0 的 SystemOS 文件系统镜像。`ipsw` 可以直接挂载并从 AEA 系统卷按文件路径导出：

```bash
ipsw extract --files --pattern 'carkitd|accessoryd|iap2d|iaptransportd|bluetoothd' \
  -o /tmp/ipsw-daemons iPhone18,3_26.0_23A341_Restore.ipsw

ipsw extract --dyld -o /tmp/ios-dyld \
  iPhone18,3_26.0_23A341_Restore.ipsw
```

私有框架的主二进制不在普通文件区，而在 dyld shared cache 中。当前提取并分析的重点包括：

- `CarKit`
- `CarPlayServices`
- `CarPlaySetup`
- `APTransport`
- `AirPlaySender`
- `AirPlaySupport`
- `AirPlayReceiver`
- `IAP`
- `IAPAuthentication`
- `CarAccessoryDaemon`
- `CarAccessoryFramework`
- `SpringBoard`

### 1.2 关键分析方法

```bash
# ObjC 类、方法、IMP 地址（carkitd 是 stripped 的）
dyld_info -objc /path/to/carkitd

# 反汇编；不加 --quiet 时会尝试标注 objc_msgSend 的 selector
ipsw macho disass -a 0x100024974 -c 900 /path/to/carkitd

# DSC 中的框架类和协议
ipsw dyld macho --objc /path/to/dyld_shared_cache_arm64e \
  '/System/Library/PrivateFrameworks/APTransport.framework/APTransport'
```

本文中的地址都是同一构建的静态分析地址。DSC 地址在运行时还可能受 slide 影响；它们用于定位，不应写死到产品逻辑。

### 1.3 需要明确的限制

- **没有真车抓包**：没有验证某个具体车机在某个固件上的实际 iAP2/RTSP 字节序。
- **iAP2 固件覆盖**：`IAP.framework` 和 carkitd 有 `iap2d` 的 XPC 引用。本次在 `CoreAccessories.framework/Support/accessoryd` 已复核 iAP2 Link 协商、CSM 及 CarPlay 消息解析。传输变体与现场封包仍需逐一验证。
- **认证材料与角色**：配件身份校验、AirPlay 配对和 mutual auth 涉及各自的信任材料。当前普通 Android 应用缺少能完成所要求的 Apple mutual auth 的合法实现和材料。
- **没有 runtime 观察**：没有用真机动态 hook，静态符号只能说明代码准备怎样走，不能证明某一车型一定走同一分支。

---

## 2. iPhone 侧组件地图

### 2.1 主要进程/框架

| 组件 | 角色 | 关键对象/证据 |
| --- | --- | --- |
| `carkitd` | CarPlay 高层编排：车辆记录、配对、会话请求、Wi-Fi 凭据、策略 | `CRCarKitServiceAgent`、`CARMessagingServiceConnector`、`CRPairingPromptFlowController`、`CRWiFiCarManager` |
| `CarKit` | CarPlay 客户端/服务接口、车辆和 session 抽象 | `CARSessionRequestClient`、`CARSessionRequestHost`、`CRVehicle`、`CARSessionStatus` |
| `iaptransportd` | USB/iAP 传输、USB NCM、配件认证、端口管理 | `IAPTransportServer`、`hasNCM`、`NCMInterfaceNumber`、AppleAuthCP/IAPAuthentication |
| `accessoryd` | iAP2 Link、CSM、配件识别、Wi-Fi 配置和 CarPlay StartSession | `_iAP2LinkCheckNegotiation`、`_iap2_CarPlayStartSession`。另在 `IAP.framework` 观察到 `iap2d` 的 XPC 引用 |
| `APTransport` | CarPlay/AirPlay 的连接桥：注册 session request handler、选择直接 session 或 Bonjour | `APCarSessionRequestHandler`、`APCarPlayHelperSession`、`APBrowserCarSession`、`APCarPlayControlServer` |
| `AirPlaySender` | AirPlay sender：端点发现、SETUP、pair、MFi、屏幕/音频流 | `APEndpointCarPlayCreateWithTransportDevice`、`APAuthenticationClientMFiMutualAuth` |
| `CarPlay.app` / `CarPlayTemplateUIHost` | CarPlay UI/场景宿主 | `CARSessionStatus`、CarPlay UI 框架 |

### 2.2 carkitd 启动时注册的服务

`/System/Library/LaunchDaemons/com.apple.carkitd.plist` 中的 Mach service 包括：

```text
com.apple.carkit.service
com.apple.carkit.app.service
com.apple.carkit.pairing.service
com.apple.carkit.headUnitPairingPrompt.service
com.apple.carkit.setupPromptDirector.service
com.apple.carkit.sessionBoost.service
com.apple.carkit.reconnectiontime.service
com.apple.carkit.remote-iap.service
com.apple.carkit.theme-asset-library
...
```

plist 的 `com.apple.bluetooth.connections` 为 CarPlay 登记了以下连接事件匹配 UUID。会话内发现的 GATT 服务与 PSM 特征值见 §3.4。

```text
93200A65-FDCF-472C-B1A8-8DB8A48DE8EA
```

固件观察到的蓝牙入口包括：

- 经典蓝牙/RFCOMM 用于传统无线 iAP2。
- CoreBluetooth/BLE 用于发现 CarPlay peripheral、读取 L2CAP PSM、打开 L2CAP 通道。
- carkitd 负责把蓝牙控制链路、Wi-Fi、车辆记录和会话请求串起来。

---

## 3. iPhone 连接发起全流程

### 3.1 有线路径：USB → iAP2 → NCM → AirPlay

#### 步骤 1：USB 枚举和角色

`iaptransportd` 的 `IAPTransportServer` 监听端口变化，并包含 USB 模式与角色切换逻辑。`accessoryd` 的识别处理还可调用 `_platform_usb_configureUSBHostNCMInterface` 和 `_platform_usb_unlockUSBHostInterfaces`（`0x10015d5e8`、`0x10015d5f0`）。实际一轮连接的角色顺序取决于接入方式与车机，需 USB 枚举记录验证。

关键字符串和逻辑：

```text
hasNCM
NCMInterfaceNumber
IOUSBDeviceController
IOAccessoryManagerConfigureUSBMode
```

#### 步骤 2：iAP 接口检测和 NCM 检查

`iaptransportd` 的 `IAPTransportServer` 相关方法：

```text
-[IAPTransportServer _setupiAPInterfaceNotifications]
-[IAPTransportServer _listenForAccessoryPortChanges]
-[IAPTransportServer updatePortManagers]
-[IAPTransportServer iapPortManagerForDevPort:]
```

`hasNCM` 和 `NCMInterfaceNumber` 用于定位 USB NCM 网络接口。NCM 为有线 AirPlay 提供 IP 承载。

#### 步骤 3：配件认证 / MFi

`iaptransportd` 导入并使用：

```text
AppleAuthCP
IAPAuthentication
IOAccessoryManager...
```

它读取配件证书、认证能力、nonce 签名和证书序列号。典型日志/字符串包括：

```text
Authentication passed for portAddr ...
authCertCaps
authCertSerial
IapAuthVerifyCertSerialNumber
```

认证完成后的证书序列号会进入后续 CarPlay 会话身份。

#### 步骤 4：iAP2 Identification 和 StartSession

CarPlay 侧通过 iAP2 识别车机/配件，随后收到 StartSession 或等价的连接请求。carkitd 的入口是：

```text
-[CRCarKitServiceAgent
    handleCarPlayConnectionRequestForConnectionID:
    startSessionProperties:
    reply:]
```

该方法的行为（静态反汇编可见）：

1. 记录 `startSessionProperties`。
2. 启动 start-session 计时器。
3. 根据 iAP connection ID 找到 `CRVehicleAccessory`。
4. 检查 Wi-Fi 凭据键是否存在。
5. 构建 `CARSessionRequestHost`。
6. 调用 `_mainQueue_startSessionForHost:reply:`。

`startSessionProperties` 里可观察到的键包括：

```text
SSID_STR
password
CHANNEL
securityType
wiredIPAddresses
wirelessIPAddresses
port
publicKey
deviceID
sourceVersion
supportsMutualAuth
carplayWiFiUUID
authenticationCertificateSerial
pairedVehicleIdentifier
displayName
```

#### 步骤 5：carkitd 发起 session 请求

```text
-[CRCarKitServiceAgent _mainQueue_startSessionForHost:reply:]
  → -[CARSessionRequestClient
        startSessionWithHost:requestIdentifier:completion:]
```

`CARSessionRequestClient` 通过 `NSXPCConnection` 连接：

```text
com.apple.carkit.sessionRequestHandler
```

进入 `APTransport` 的：

```text
-[APCarSessionRequestHandler
    startSessionWithHost:requestIdentifier:completion:]
```

#### 步骤 6：APTransport 选择直接 Session 路径

`APCarSessionRequestHandler` 的日志会区分：

```text
[Session/USB]
[Session/WiFi]
[Session/WiFi/USB]
```

固件可定位 `APCarPlayHelperSession`、`APBrowserCarSession` 与 `APBrowserCarBonjour`，以及 `Session` / `Bonjour` 和传输组合的日志。可用端点可以服务于直连，具体分支还依赖会话上下文。

#### 步骤 7：AirPlay 端点和认证

`AirPlaySender` 创建 CarPlay 端点：

```text
APEndpointCarPlayCreateWithTransportDevice
```

连接 AirPlay 接收端后进入 RTSP/HTTP 风格控制流程：

```text
RTSP/1.0
/info
/pair-setup
/pair-verify
/fp-setup
```

CarPlay 的“车机身份”不是只靠 Wi-Fi 密码：

- `/pair-setup` / `/pair-verify` 建立 AirPlay 控制通道信任。
- `/fp-setup` 处理 FairPlay/媒体保护。
- `APAuthenticationClientMFiMutualAuth`、`mfiMutualAuth_*` 处理 MFi mutual auth。
- 配件证书序列号、`supportsMutualAuth` 等来自 iAP2 会话。

#### 步骤 8：会话激活和 UI

AirPlay 端点激活后：

```text
AP_SIGNPOST_CAR_STARTSESSION_COMPLETE
AP_SIGNPOST_CAR_INITIALCONNECTION_COMPLETE
```

CarKit 的 `CARSession` / `CARSessionStatus` 通知 UI 和应用场景；CarPlay app/template host 进入前台，随后建立屏幕、音频、HID/事件通道。

### 3.2 无线路径：蓝牙控制链路 → Wi-Fi 上的 AirPlay

固件可见 Classic Bluetooth WiAP/RFCOMM 和 BLE/L2CAP 入口。步骤 1–3 以 BLE 分支为例，后续 CarPlay 消息也可经经典蓝牙 iAP2 路径进入。蓝牙承载的选择与 AirPlay 端点发现是两个决策。

#### 步骤 1：BLE 发现

`CARCarPlayServiceConnector` 使用 `CBDiscovery` 和 `CBCentralManager` 发现、连接外设。`carkitd` 的 launchd 配置还登记了这个蓝牙连接事件：

```text
com.apple.bluetooth.discovery
com.apple.bluetooth.connections
serviceUUIDs = 93200A65-FDCF-472C-B1A8-8DB8A48DE8EA
```

#### 步骤 2：连接 peripheral、读 PSM、打开 L2CAP

`CARBluetoothLEService`：

```text
-[CARBluetoothLEService _discoverService]
-[CARBluetoothLEService peripheral:didDiscoverServices:]
-[CARBluetoothLEService peripheral:didDiscoverCharacteristicsForService:error:]
-[CARBluetoothLEService peripheral:didUpdateValueForCharacteristic:error:]
-[CARBluetoothLEService peripheral:didOpenL2CAPChannel:error:]
```

在 GATT 服务 `FC94` 上读取特征 `F20BFCDB-B5B1-484F-AFBA-29DDE86C972E` 的值，取得本次通道的 PSM，再：

```text
-[CBPeripheral openL2CAPChannel:]
```

`CARBluetoothLEChannel` 处理打开的 L2CAP channel 和字节流。

#### 步骤 3：BLE 配对或经典蓝牙 OOB

BLE peer pairing 路径示意：

```text
CBCentralManager
  → CBPairingAgent pairPeer:
  → peerDidRequestPairing:
  → 用户确认
  → peerDidCompletePairing:
  → 启动 CarPlay service
```

首次配对可能显示数字确认。`CRPairingPromptFlowController` 负责把这些请求转成用户提示。

另一条是 **经典蓝牙 OOB / Car Key / CCC** 路径：

```text
CRWirelessPairingServiceSession
  → BTPairingAgentGetLocalOOBData
  → BTPairingAgentSetOOBDataForDevice
  → 交换 C192/R192/C256/R256
  → BTDeviceConnectServices
  → 等待目标服务连接
```

这里展示的是另一个蓝牙配对入口。适用的车型、触发条件和完整时序取决于现场链路。

#### 步骤 4：Identification 和 CarPlayStartSession

BLE 路径把 L2CAP 收到的字节交给 `CARPropertyListMessenger`。`CARCarPlayServiceConnector` 消费的是 CarPlay 属性列表消息，例如：

```text
ReceivedIdentification
ReceivedCarPlayStartSession
```

Identification 消息字段：

```text
displayName
modelName
PPID
authenticationSerialNumber
accessoryProtocols
supportsWiredCarPlay
supportsWiredToWirelessPairing
supportsEnhancedIntegration
supportsThemeAssets
```

经典蓝牙 iAP2 路径上，`accessoryd` 的 `_iap2_CarPlayStartSession`（`0x100159c10`）解析车机发来的 `0x4301`。以下编号来自 `23A341` 的两张 iAP2 跳转表 `0x10000dc44` 和 `0x10000dc68`。

| 顶层参数 | 字段 |
| --- | --- |
| `0` | 有线 IP 地址组 |
| `1` | 无线组。`0` SSID、`1` 密码、`2` 信道 (`u8`)、`3` 可重复的 IP 字符串、`4` 安全类型 (`u8`) |
| `2` | 端口 (`u32`) |
| `3`、`4` | 设备 ID、公钥 |
| `5`、`6` | source version、SDK version |
| `7` | 主题资产组。`0` 资产 ID、`1` 资产版本 (`u32`) |
| `8` | 支持 mutual auth 的布尔值 |

在使用 `0x4300/0x4301` 的路径中，手机可先用 `0x4300` 通告可用能力，再收到对端的 `0x4301`。旧式路径可请求 `0x5702`，由车机通过 `0x5703` 提供 Wi-Fi 凭据。`carkitd` 把收到的会话属性组装成 `CARSessionRequestHost`。无线地址缺失时，实际能否进入连接仍取决于后续入口与地址发现。[mcarplay 的 0x4301 解析](../app/src/main/java/com/mcarplay/app/iap2/Iap2SenderSession.kt#L1428)

#### 步骤 5：保存 Wi-Fi 并建立连接

carkitd 的 `CRWiFiCarManager`：

```text
-[CRWiFiCarManager saveNetworkCredentials:forCarPlayUUID:]
-[CRWiFiCarManager updateExistingNetwork:password:securityType:channel:carPlayUUID:]
-[CRWiFiCarManager setInCar:carPlayUUID:]
```

使用 MobileWiFi：

```text
WiFiManagerClientCreate
WiFiManagerClientAddNetwork
WiFiManagerClientUpdateNetwork
WiFiManagerClientSetInCarState
WiFiNetworkIsCarPlay
WiFiNetworkSetPasswordSyncable
```

之后 iPhone 关联车机热点，拿到 IP，继续建立 AirPlay。

#### 步骤 6：直接 Session 还是 Bonjour

`CRVehicle` 的 `requiresBonjour` 实现可以精确写成：

```text
supportsStartSessionRequest == nil
    ? true
    : !supportsStartSessionRequest.boolValue
```

含义：

- `CarKit` 的 `requiresBonjour` 在能力明确为 true 时返回 false，缺失或 false 时返回 true。该结论来自 `0x1c73ebd08`。
- `carkitd` 的一个 Wi-Fi UUID 广播查询同时检查已配对、蓝牙连接、UUID 和 `requiresBonjour`。该判断的作用域是 Apple 车辆记录和这一广播入口。mcarplay 现有直连条件是当前 attempt 有可尝试地址及端口，另有 ctrl 和 mDNS 兜底。

`APTransport` 的日志也体现了这个分叉：

```text
[Session/WiFi]
[Bonjour/WiFi]
[Session/WiFi/USB]
[Bonjour/WiFi/USB]
```

#### 步骤 7：AirPlay 端点激活

无线分支向同一 AirPlay 会话层收敛。手机发布 `_carplay-ctrl._tcp` 接收邀请，车机发布 `_airplay._tcp` 提供接收端发现信息。两类服务是否参与由当前连接路径决定。

```text
直接会话或 Bonjour 辅助发现
  → APEndpointCarPlay
  → AirPlay pair/auth
  → endpoint activation
```

### 3.3 重连

iPhone 侧的重连不是“每次从零开始”，而是使用保存的车辆和连接策略：

- 车辆记录：蓝牙地址、CarPlay Wi-Fi UUID、证书序列号、PPID、能力、配对状态。
- `CRVehicle.supportsStartSessionRequest`、`requiresBonjour`、`supportsWiredToWirelessPairing` 等能力位。
- 蓝牙连接后由 carkitd 决定发 availability、请求 Wi-Fi 凭据、等待 StartSession，还是直接恢复 AirPlay。
- 需要一个有界的 session/reconnection 计时器和过程事务；连接失败时必须清理车辆记录之外的临时状态。

对应到 Android 侧，应该把“首次配对”和“已知接收端重连”视为两个不同的策略，不要用一个巨大的 `if` 链覆盖。

### 3.4 iAP2 消息与端点速查

**iAP2 的 Wi‑Fi 凭据和 CarPlay 启动信息走 Control Session。** 经典无线连接中，这个会话由 RFCOMM 承载。收到 `0x4301` 后，里面的 IP 和端口用来建立 AirPlay 主控制连接。AirPlay 再协商事件、视频、音频和可选的网络 iAP2 通道。

#### 蓝牙和 USB 承载

| 承载 | 怎样定位端点 | 传什么 |
| --- | --- | --- |
| 经典蓝牙，车机发起 RFCOMM | 车机连接手机 SDP 的 `00000000-deca-fade-deca-deafdecacafe` 服务。RFCOMM 通道号以 SDP 为准 | 双向 iAP2 Link 字节流。同步完成后按会话 ID 传识别、认证、Wi‑Fi 凭据和 StartSession |
| 经典蓝牙，手机发起 RFCOMM | 手机连接车机 SDP 的 `00000000-deca-fade-deca-deafdecacaff` 服务 | 同类双向 iAP2 Link 字节流。谁拨号和谁发具体 CSM 消息分别判断 |
| 手机的 Classic CarPlay 能力记录 | mcarplay 另行登记 SDP UUID `2d8d2466-e14d-451c-88bc-7301abea291a` | 当前实现仅记录来连及对端匹配情况，应用数据由 iAP2 服务 socket 处理 |
| USB iAP | 根据当前 USB 角色和接口描述符选择 iAP 的 Bulk IN/OUT | iAP2 控制及协商会话数据。USB NCM 是另一网络接口，为有线 AirPlay 提供 IP 承载 |
| BLE CarPlay | GATT 服务 `FC94`，读取特征 `F20BFCDB-B5B1-484F-AFBA-29DDE86C972E` 获得 PSM，再打开 L2CAP 通道 | `carkitd` 此路径使用 CarPlay 属性列表消息。识别、可用性、StartSession 在该分支的消息标识为 `1`、`2`、`3` |

BLE 的 `93200A65-FDCF-472C-B1A8-8DB8A48DE8EA` 来自 launchd 的连接事件匹配，`FC94` 和 PSM 特征 UUID 来自 `CARBluetoothCarPlayService` 实际传给 CoreBluetooth 的常量。GATT 在此用于发现与读取 PSM，消息走随后建立的 L2CAP 通道。USB 的接口号、Bulk 地址和角色切换要以设备枚举为准。当前 mcarplay 的接入基线是经典蓝牙 RFCOMM。[手机 SDP](../app/src/main/java/com/mcarplay/app/bt/PhoneSdpRecords.kt#L16) · [车机 SDP](../app/src/main/java/com/mcarplay/app/bt/Iap2BluetoothClient.kt#L85) · [能力记录处理](../app/src/main/java/com/mcarplay/app/bt/Iap2BluetoothServer.kt#L263)

#### iAP2 Link 层和逻辑会话

在 mcarplay 支持的 Link 格式中，`FF 55 02 00 EE 10` 是 Detect marker。实际 SYN 和 SYN+ACK 也是 `FF 5A` Link 帧，靠 flags 区分。包头的 `sessionId` 是 1 字节，位于从 0 开始的偏移 `7`。SYN 的会话表使用三元组 `(sessionId, sessionType, version)`。先依据当前链路的会话表找到 Control Session，再从其载荷中重组 `40 40` 开头的 CSM 帧，读取 16 位消息 ID。[Link 解析与协商](../app/src/main/java/com/mcarplay/app/iap2/Iap2LinkEngine.kt#L33) · [CSM 编解码](../app/src/main/java/com/mcarplay/app/iap2/Iap2Csm.kt#L28)

| 逻辑会话 | `sessionType` | 负载 | mcarplay 当前行为 |
| --- | --- | --- | --- |
| Control Session | `0` | CSM。消息头有 `0x4040`、总长、`messageId`，参数使用 TLV | 主动提案默认 ID 为 `10`。采纳对端表后优先使用其 Control ID，源码有奥迪对端声明 ID `1` 的记录 |
| File Transfer Session | `1` | 各功能的文件传输数据报。固件使用专门的传输处理器 | 默认提案声明 ID `12`。当前 Link 收包分发没有通用文件数据处理器 |
| External Accessory（EA）Session | `2` | 应用或附件协议字节。在复核的固件数据接收分支中，负载先带 2 字节大端 EA 应用会话号，再跟数据 | 默认提案声明 ID `11`。当前 Link 的 EA 入向分支仍匹配该 ID，并要求安装 `onEaData` 回调 |

`sessionType=0` 表示控制会话的类型。mcarplay 的 SYN、SYN+ACK 和裸 ACK 使用帧头 `sessionId=0`，属于链路控制。`0x4301` 是 CSM 消息号，`130` 是 AirPlay 的 stream type，`eventPort` 是 TCP 端口。EA 还有自己的应用会话号。解析时需要分别取这几个字段。[当前会话分发](../app/src/main/java/com/mcarplay/app/iap2/Iap2LinkEngine.kt#L558) · [本地会话提案及 ACK](../app/src/main/java/com/mcarplay/app/iap2/Iap2LinkEngine.kt#L778)

#### iAP2 控制消息方向

下面均为 Control Session 的 CSM。头几组通常出现在配对后的 iAP2 建连阶段。网络 iAP2 在某些接收端上也会重新交换识别与认证类消息。

| 信息 | 消息 | 方向 | 用途 |
| --- | --- | --- | --- |
| 车机识别与能力 | `0x1D00 StartIdentification` → `0x1D01 IdentificationInformation` → `0x1D02 IdentificationAccepted` | 手机→车机、车机→手机、手机→车机 | 名称、型号、支持的消息列表和组件。`0x1D01` 参数 `6/7` 分别是车机声明的发送和接收列表。固件另有手机发送 `0x1D03 IdentificationRejected` 的路径 |
| iAP2 配件认证 | `0xAA00/0xAA01`、`0xAA02/0xAA03`、`0xAA05` | 手机请求证书和挑战应答，车机送证书和应答，手机报告结果 | iAP2 层的配件认证。AirPlay 的 `/pair-setup`、`/pair-verify` 和会话认证另外走 IP 控制连接 |
| 旧式热点配置 | `0x5702` 请求，`0x5703` 回配置 | 手机→车机，再车机→手机 | mcarplay 从 `0x5703` 参数 `1/2/3/4` 取 SSID、密码、安全类型、信道 |
| CarPlay 启动 | `0x4300 CarPlayAvailability`、`0x4301 CarPlayStartSession` | 手机→车机，再车机→手机 | 手机通告可用性。车机回 AirPlay 主连接地址、端口、设备 ID 等，也可附热点配置。包内编号见 §3.2 |
| 手机状态 | `0x4E09/0x4E0A/0x4E0B`、`0x4E0D/0x4E0E` | 手机→车机 | 项目中分别处理设备信息、语言、时间、无线可用性和传输标识 |
| EA 会话管理 | `0xEA00` 开、`0xEA01` 关、`0xEA03` 状态 | 项目中的开关为手机→车机，状态为车机→手机 | CSM 管理 EA 会话，实际 EA 负载由 Link 会话表里类型为 `2` 的会话承载 |
| iAP2 HID | `0x6800 StartHID`、`0x6802 AccessoryHIDReport` | 车机→手机 | 车机发送 HID 描述符和报告。mcarplay 的虚拟链路用它处理部分车机的方向盘媒体键和旋钮 |

接收端实际使用哪些消息，以本轮识别声明、完整会话日志和应用响应为准。对于稀疏声明，mcarplay 还会参考已有接收端策略。`0x5703` 和 `0x4301` 的字段布局各自独立。Link ACK 只确认链路水位，收到 `0x5702` 的 ACK 后仍需等实际配置或其他端点事件。[消息定义](../app/src/main/java/com/mcarplay/app/iap2/Iap2MessageIds.kt#L23) · [`0x5703` 解析](../app/src/main/java/com/mcarplay/app/iap2/Iap2SenderSession.kt#L1388) · [虚拟链路 HID](../app/src/main/java/com/mcarplay/app/airplay/VirtualIap2Link.kt#L736)

下面是按当前 Link 格式构造的无参数 `0x5702` 示意。假设本轮 Control Session ID 协商为 `1`，序号和确认号为示例值。

```text
FF 5A 00 10 40 64 63 01 8F   40 40 00 06 57 02   21
         Link 头     ↑        └─ CSM 头：0x5702 ─┘  载荷校验
                     sessionId=1，取自本轮 SYN 会话表
```

#### Wi‑Fi 或 USB NCM 上的 AirPlay 端点

以下端口来源取自当前 mcarplay 实现。一个端口的成功只能说明该通道已建立。

| IP 通道 | 谁连接谁 | 地址或端口怎么来 | 传什么 |
| --- | --- | --- | --- |
| Bonjour `_airplay._tcp` | 车机发布，手机浏览 | mDNS 解析出主控制地址、TCP 端口、TXT 能力 | 端点和能力发现 |
| 手机 `_carplay-ctrl._tcp` | 车机 → 手机 TCP | 手机打开本地监听端口并发布 | `GET /ctrl-int/1/connect` 连接邀请 |
| AirPlay 主控制 | 手机 → 车机 TCP | `0x4301` 的 IP 和端口或 `_airplay._tcp` 解析。`7000` 是项目缺端口时的网关兜底值 | `/info`、配对、`SETUP`、`RECORD`、`/feedback`。部分接收端还通过该连接上的 `/command` 接收网络 iAP2 字节 |
| AirPlay Events | 手机连车机 TCP，车机在已建立的 socket 上向手机发命令 | 初始 `SETUP` 的响应 `eventPort` | `hidSendReport`、`requestUI`、`changeModes` 等。部分车型用 `iAPSendMessage` 把 iAP2 字节送给手机 |
| 屏幕流 | 手机 → 车机 TCP | 屏幕 `SETUP` 的 `streams[type=110].dataPort` | H.264 等屏幕数据 |
| 主音频流 | 手机 → 车机 UDP | 音频 `SETUP` 的 `dataPort`，相关控制用 `controlPort`（按流类型和响应） | 音频 RTP 和控制报文 |
| iAP DataStream | 手机 → 车机发起 TCP | 可选 `SETUP` 的 `streams[type=130].dataPort` | DataStream 封装的 iAP 字节。与 Events 或主控制的收发分工依接收端而定 |
| Timing 与 UDP 保活 | Timing 可由车机请求手机并等应答。保活由手机发给车机 | 手机初始 `SETUP` 声明本地 `timingPort`。车机响应可另给 `keepAlivePort` | 媒体时钟同步，或单向 UDP 保活 |

[Bonjour 补全](../app/src/main/java/com/mcarplay/app/net/EndpointResolver.kt#L146) · [手机 ctrl 服务](../app/src/main/java/com/mcarplay/app/net/CarPlayCtrlAdvertiser.kt#L16) · [SETUP 端口](../app/src/main/java/com/mcarplay/app/airplay/AirPlayClient.kt#L1398) · [屏幕 TCP](../app/src/main/java/com/mcarplay/app/video/VideoSender.kt#L561) · [音频协商](../app/src/main/java/com/mcarplay/app/airplay/AirPlayClient.kt#L2369)

#### 网络 iAP2 与触控的分流

- **Audi MIB3 等项目记录的事件形态。** 车机从 `eventPort` 已建立的 TCP 连接发送 `iAPSendMessage`，手机把 `params.data` 送入虚拟 iAP2。手机回包经 AirPlay 主控制连接 `POST /command` 的 `iAPSendMessage`。实现也接收这条请求的响应体中出现的 Link 帧。蓝牙 iAP2 和这条虚拟 iAP2 有各自的 Link 协商。[事件分流](../app/src/main/java/com/mcarplay/app/session/EventCommandRouter.kt#L216) · [主控制回包](../app/src/main/java/com/mcarplay/app/airplay/AirPlayClient.kt#L2120)
- **DiPlay 适配与其他 `type=130` 路径。** 隧道建立时，`VirtualIap2Link` 优先把手机出的 Link 字节写入隧道 TCP。入向既有 Events 的 `iAPSendMessage` 分支，也有独立的隧道 `comm` 数据读取。当前类型 `130` 客户端的 CSM 回调在 `SessionController` 主要记录诊断。各车型的双向路由和触控可用性要以当前连接为准。[虚拟链路出站](../app/src/main/java/com/mcarplay/app/airplay/VirtualIap2Link.kt#L362) · [隧道接收](../app/src/main/java/com/mcarplay/app/airplay/AirPlayClient.kt#L1769) · [隧道回调](../app/src/main/java/com/mcarplay/app/SessionController.kt#L4663)
- **触控和按键的两个已实现入口。** AirPlay Events 的 `hidSendReport` 带 `uuid` 与 `hidReport`，按 `/info` 对应的 HID 描述符解释触控或按键。虚拟 iAP2 内的 `0x6802` 则按 CSM 与 `0x6800` 描述符处理。EA 数据仍由应用协议决定含义。画面已经开始但操作无响应时，先确认实际有报告的通道与 `uuid` 或描述符。[Events HID](../app/src/main/java/com/mcarplay/app/session/EventCommandRouter.kt#L59) · [iAP2 HID](../app/src/main/java/com/mcarplay/app/airplay/VirtualIap2Link.kt#L736)

#### 固件复核落点

- `accessoryd` 的 `_iap2_sessionRouter_processSessionData`（`0x1000bde80`）按描述符中的类型分发。`0` 调 Control 消息解析，`1` 调 File Transfer 数据报处理，`2` 读取 EA 应用会话号并提交数据。
- `accessoryd` 的 `0x100148334`、`0x100148350` 构造并经 Control Session 发出 `0x5702`。`0x100147a58` 检查入向 `0x5703`。`0x10015abf4`、`0x10015acb4` 构造并发送 `0x4300`。`_iap2_CarPlayStartSession`（`0x100159c10`）处理入向 `0x4301`。
- `carkitd` 的 `0x100068b04`、`0x100068b20` 引用 CoreBluetooth 两个 BLE UUID。对应 dyld 符号地址为 `0x1e8311000` 和 `0x1e8311008`。`0x10000f614` 用读出的 PSM 打开 L2CAP，`0x100069ab4`–`0x100069ac4` 将入向数据交给 plist messenger。

排查一轮连接时，记录 **承载与方向 → 本轮 Link `sessionId` / CSM `messageId` → AirPlay 控制地址、Events 及各 stream 的端口**。保留字段和长度即可识别通道，支持报告应脱敏凭据和身份材料。此次端点复核使用固件静态分析与 mcarplay `db7b797` 源码。现有编解码、链路、虚拟链路和事件路由共 79 项 JVM 测试通过，实车的 USB endpoint 号、BLE PSM 与网络端口仍取现场协商结果。

### 3.5 音乐元数据、封面与导航引导

先区分两种显示位置：

- **主机 CarPlay 主屏。** 歌名、专辑封面、地图和转向箭头已经画进手机生成的视频帧，经主屏 `SETUP` 的 `dataPort` 发往车机。车机只负责解码显示时，视频流就是完整通道。
- **车机原生媒体卡、仪表盘或 HUD。** 车机可以另行订阅 iAP2 的 Now Playing 和 Route Guidance 数据，再画到自己的界面。这里传的是结构化字段，与主屏视频是两条并行路径。

两条路径可以同时存在。主屏有箭头，不代表仪表盘已经收到 `0x5202`；反之，车机原生导航卡正常，也不说明视频里一定有同样的箭头。

#### 音乐元数据与封面

| 消息 | 方向 | 内容与用途 |
| --- | --- | --- |
| `0x5000 StartNowPlayingUpdates` | 车机 → 手机 | 请求订阅媒体项、播放状态和可选属性 |
| `0x5001 NowPlayingUpdate` | 手机 → 车机 | 首个快照和后续增量更新 |
| `0x5002 StopNowPlayingUpdates` | 车机 → 手机 | 取消订阅 |
| `0x5003 SetNowPlayingInformation` | 车机 → 手机 | 设置当前播放进度等信息 |

`0x5001` 主要分为两组：

| 参数组 | 常见字段 |
| --- | --- |
| `0` 媒体项 | persistent ID、标题、艺术家、专辑艺术家、专辑、轨道号和碟号、时长、封面传输 ID |
| `1` 播放状态 | 播放/暂停状态、已播放时间、队列索引、应用名称和 bundle ID、播放速度、是否支持 seek |

字段通常是增量更新，不应每首歌都把整张播放队列内联到 Control Session。播放队列和媒体库列表有独立请求/响应消息，适合需要原生列表的车机。

专辑封面不放在 `0x5001` 大字段中。`0x5001` 只给封面传输 ID，实际图片走 Link 会话表里 `sessionType=1` 的 File Transfer Session。固件中可定位以下对应实现：

- `_iap2_nowPlaying_mediaItemAttributesUpdateHandler`（`0x10017fa9c`）
- `_iap2_nowPlaying_playbackAttributesUpdateHandler`（`0x100180cd4`）
- `_iap2_nowPlaying_mediaItemArtworkUpdateHandler`（`0x100180390`）
- `__startNowPlayingUpdatesHandler`（`0x100184c60`）
- `__stopNowPlayingUpdatesHandler`（`0x100186078`）
- `__setNowPlayingInfoHandler`（`0x1001861c8`）

车机的播放/暂停、上一首和下一首控制可能来自 AirPlay Events 的 HID/Consumer 报告，也可能由车机自身媒体接口处理。它们与 `0x5001` 元数据是不同方向，不能把收到按键当成已经完成 Now Playing 订阅。

#### 导航引导与箭头

| 消息 | 方向 | 内容与用途 |
| --- | --- | --- |
| `0x5200 StartRouteGuidanceUpdates` | 车机 → 手机 | 订阅导航引导，可带车机显示组件 ID 和选项 |
| `0x5201 RouteGuidanceUpdate` | 手机 → 车机 | 路线状态、剩余时间/距离、当前道路、目的地、当前和后续 maneuver 索引、lane guidance 状态 |
| `0x5202 RouteGuidanceManeuverUpdate` | 手机 → 车机 | 转向动作类型、动作描述、动作后道路、路口类型/角度等 |
| `0x5203 StopRouteGuidanceUpdates` | 车机 → 手机 | 取消导航订阅 |
| `0x5204 RouteGuidanceLaneGuidanceInformation` | 手机 → 车机 | 车道数量、当前车道、每条车道的方向/角度/可用状态和描述 |

**原生仪表盘的箭头不是一张独立图片。** 车机通常根据 `0x5202` 的 `ManeuverType`、`JunctionType`、进入/退出角度，以及 `0x5204` 的车道方向，自己绘制左转、右转、环岛出口、并线等图标。能定位的字段包括：

```text
ACCNav_MIUpdate_ManeuverType
ACCNav_MIUpdate_ManeuverDescription
ACCNav_MIUpdate_JunctionType
ACCNav_MIUpdate_JunctionElementAngle
ACCNav_MIUpdate_JunctionElementExitAngle
ACCNav_MIUpdate_LinkedLaneGuidanceInfo
ACCNav_RGUpdate_DistanceRemainingToNextManeuver
ACCNav_RGUpdate_TimeRemainingToDestination
ACCNav_RGUpdate_CurrentRoadName
ACCNav_RGUpdate_DestinationName
ACCNav_RGUpdate_RouteGuidanceState
```

因此，`0x5201` 适合仪表盘上的“多少米后转弯”、剩余里程和路线状态；`0x5202` 决定箭头形状和动作描述；`0x5204` 补充多车道和高速出口箭头。主屏地图中的箭头则已经在视频帧里，不需要再走 `0x5202`。

车机是否显示原生导航组件由它声明的能力决定。固件中的显示组件容量字段包括：

```text
ACCNav_DispComp_MaxCurRoadNameLength
ACCNav_DispComp_MaxDestinationNameLength
ACCNav_DispComp_MaxAfterManeuverRoadNameLength
ACCNav_DispComp_MaxManeuverDescriptionLength
ACCNav_DispComp_MaxLaneGuidanceDescriptionLength
ACCNav_DispComp_MaxGuidanceManeuverCapacity
ACCNav_DispComp_MaxLaneGuidanceStorageCapacity
```

这些容量由车机在识别阶段通过 `Identify TLV 0x001E RouteGuidanceDisplayComponent` 声明；随后 `0x5200` 用 component ID 引用它。手机据此裁剪道路名、动作描述和车道描述，并建立仪表盘显示目标。没有组件或容量时，手机仍可把箭头画进主屏视频，但没有可靠的仪表盘显示目标。

#### 代码落点和当前 mcarplay 状态

- mcarplay 已定义 `0x5000`、`0x5200` 和空的 `0x5001` 应答常量，能记录 MIB3 的 Now Playing 订阅。[消息 ID](../app/src/main/java/com/mcarplay/app/iap2/Iap2MessageIds.kt#L64)
- 当前 `0x5000` 处理只发送固定的空 `0x5001`，没有真实歌曲字段、封面传输或播放进度状态。[MIB3 空态应答](../app/src/main/java/com/mcarplay/app/airplay/VirtualIap2Link.kt#L728)
- mcarplay 尚未实现 `0x5201`、`0x5202`、`0x5204` 的编码和发送，也没有从导航源读取 maneuver/车道字段。
- 主屏地图箭头不需要补上述消息；只要 CarWith/CarLife 来源帧里已经有箭头，现有屏幕 TCP 流会原样送达。
- 原生仪表盘箭头需要单独实现 `NowPlayingState`、`RouteGuidanceState`、File Transfer 发送端和显示组件能力，不应从 H.264 画面反推字段。

建议新增的状态流：

```text
车机订阅 0x5000
  → 0x5001 媒体项快照 + 0x5001 播放状态快照
  → 元数据变化时发送增量 0x5001
  → 封面变化时用 0x5001 传输 ID + File Transfer 发送图片

车机订阅 0x5200
  → 0x5201 路线级信息
  → maneuver 变化时发送 0x5202
  → 车道变化时发送 0x5204
  → 0x5203 停止订阅
```

验收时要分别检查：主屏视频是否出现箭头、车机是否收到了订阅、对应 Control Session 上是否出现正确方向的消息，以及仪表盘是否按 `ManeuverType` 绘制了箭头。

### 3.6 Now Playing 与 Route Guidance 的线上结构

完整的字段表、编解码顺序、File Transfer 线格式和 Kotlin 结构已拆到独立文件：[CARPLAY-MEDIA-NAVIGATION-TLV.md](CARPLAY-MEDIA-NAVIGATION-TLV.md)。下面保留主要摘要。

以下字段按 iAP2 CSM TLV 组织。每个参数统一是：

```text
u16 parameterLength      // 包含 4 字节参数头
u16 parameterId
    value
```

字符串是大端长度参数中的 NUL 结尾 UTF-8。组参数的 `value` 又是完整子 TLV 序列。所有整数均为大端。

#### `0x5000 StartNowPlayingUpdates`

车机发给手机，两个组都是“订阅掩码”；子参数一般用空值表示订阅该属性。

```text
0x5000
  group 0: MediaItemAttributeSubscription
    0  persistentId
    1  title
    4  durationMs
    6  album
    12 artist
    14 albumArtist
    16 genre
    26 artworkTransferId
  group 1: PlaybackAttributeSubscription
    0  playbackStatus
    1  elapsedMs
    7  appName
    16 appBundleId
```

订阅字段可以只带一部分。手机首包通常按车机请求的全部属性发初始快照，之后只发变化值或周期性进度。

#### `0x5001 NowPlayingUpdate`

手机发给车机。顶层还是组 `0` 和组 `1`，但子参数带实际值：

```text
0x5001
  group 0: MediaItemAttributes
    0  persistentId       u64
    1  title              UTF-8 + NUL
    4  durationMs         u32
    6  album              UTF-8 + NUL
    12 artist             UTF-8 + NUL
    14 albumArtist        UTF-8 + NUL
    16 genre              UTF-8 + NUL
    26 artworkTransferId  u8
  group 1: PlaybackAttributes
    0  playbackStatus     u8
    1  elapsedMs          u32
    2  queueIndex         u32
    7  appName            UTF-8 + NUL
    12 playbackSpeed      u16，100 = 1.0x
    13 canSetElapsedTime  bool
    16 appBundleId        UTF-8 + NUL
```

`playbackStatus`：`0` stopped、`1` playing、`2` paused、`3` seek forward、`4` seek backward。核心标题不需要发送播放队列；车机未请求的字段可省略。

#### `0x5002` / `0x5003`

```text
0x5002 StopNowPlayingUpdates
  body: empty

0x5003 SetNowPlayingInformation
  0 elapsedMs  u32
```

`0x5003` 是车机把绝对播放进度告知手机，不是手机上报元数据。

#### 封面 File Transfer

`0x5001/0/26` 只带 8 位 transfer ID。图片文件经 `sessionType=1` 的 File Transfer Session 传输。当前参考实现使用：

```text
SETUP
  transferId        u8
  command           u8 = 0x04
  fileSize          u64
  fileType          u16 = 0x0002   // JPEG，v2 格式

DATA
  transferId        u8
  flags             u8
  payload           bytes

flags: 0x80 FIRST, 0x00 MIDDLE, 0x40 LAST, 0xC0 FIRST_AND_LAST
status: 0x01 START, 0x02 CANCEL, 0x05 SUCCESS, 0x06 FAILURE
```

实际发送要绑定当前 Link、File Transfer Session 和 transfer ID。新封面到来时应取消同 ID 的旧传输；窗口、重传和 ACK 仍由 iAP2 Link 管理。

#### `Identify TLV 0x001E RouteGuidanceDisplayComponent`

车机在 `0x1D01 IdentificationInformation` 中声明导航显示组件，手机后续用 component ID 引用：

```text
Identify TLV 0x001E
  0 componentId                    u16
  1 name                           UTF-8 + NUL
  2 maxCurrentRoadNameLength       u16
  3 maxDestinationNameLength       u16
  4 maxAfterManeuverRoadNameLength u16
  5 maxManeuverDescriptionLength   u16
  6 maxManeuverCapacity            u16
  7 maxLaneGuidanceDescriptionLen  u16
  8 maxLaneGuidanceCapacity        u16
```

#### `0x5200 StartRouteGuidanceUpdates`

车机发给手机：

```text
0x5200
  0 componentIds          repeated u16
  1 sourceName            UTF-8 + NUL
  2 sourceSupportsRg      bool
  3 supportsExitInfo      bool
```

#### `0x5201 RouteGuidanceUpdate`

手机发给车机，路线级信息：

| TLV | 字段 | 线格式 |
| --- | --- | --- |
| `0x0000` | `componentIds` | 重复 `u16` |
| `0x0001` | `routeGuidanceState` | `u8` |
| `0x0002` | `maneuverState` | `u8` |
| `0x0003` | `currentRoadName` | UTF-8 + NUL |
| `0x0004` | `destinationName` | UTF-8 + NUL |
| `0x0005` | `eta` | `u64` |
| `0x0006` | `timeRemaining` | `u64` |
| `0x0007` | `distanceRemaining` | `u32` |
| `0x0008` | `distanceString` | UTF-8 + NUL |
| `0x0009` | `distanceUnits` | `u8` |
| `0x000A` | `distanceToManeuver` | `u32` |
| `0x000B` | `distanceToManeuverString` | UTF-8 + NUL |
| `0x000C` | `distanceToManeuverUnits` | `u8` |
| `0x000D` | `maneuverList` | 重复 `u16` |
| `0x000E` | `maneuverCount` | `u16` |
| `0x000F` | `visibleInApp` | `bool` |
| `0x0010` | `laneGuidanceIndex` | `u16` |
| `0x0011` | `laneGuidanceTotal` | `u16` |
| `0x0012` | `laneGuidanceShowing` | `bool` |
| `0x0013` | `sourceName` | UTF-8 + NUL |
| `0x0014` | `sourceSupportsRg` | `bool` |

`routeGuidanceState`：`0` no route、`1` route set、`2` arrived、`3` loading、`4` locating、`5` rerouting、`6` proceed to route。`eta` 和 `timeRemaining` 是协议字段；单位与车机显示设置要单独确认。

#### `0x5202 RouteGuidanceManeuverUpdate`

| TLV | 字段 | 线格式 |
| --- | --- | --- |
| `0x0000` | `componentIds` | 重复 `u16` |
| `0x0001` | `maneuverIndex` | `u16` |
| `0x0002` | `description` | UTF-8 + NUL |
| `0x0003` | `maneuverType` | `u8` |
| `0x0004` | `afterManeuverRoadName` | UTF-8 + NUL |
| `0x0005` | `distanceBetween` | `u32` |
| `0x0006` | `distanceString` | UTF-8 + NUL |
| `0x0007` | `distanceUnits` | `u8` |
| `0x0008` | `drivingSide` | `u8` |
| `0x0009` | `junctionType` | `u8` |
| `0x000A` | `junctionAngles` | 重复 `s16` |
| `0x000B` | `exitAngle` | `s16` |
| `0x000C` | `linkedLaneGuidance` | 至少 `u16` index，可带附加数据 |
| `0x000D` | `exitInfo` | 原始/字符串 |

`maneuverType` 决定箭头图标。已确认的起始枚举是：`0` no turn、`1` left turn、`2` right turn、`3` straight、`4` U-turn、`5` follow road、`6` enter roundabout、`7` exit roundabout、`8` off ramp、`9` on ramp、`10` arrival。后续还包括 keep left/right、ferry、高速出口、不同环岛出口编号等，当前规范范围到 `53`。

#### `0x5204 RouteGuidanceLaneGuidanceInformation`

| TLV | 字段 | 线格式 |
| --- | --- | --- |
| `0x0000` | `componentIds` | 重复 `u16` |
| `0x0001` | `laneGuidanceIndex` | `u16` |
| `0x0002` | `laneInformations` | 嵌套 TLV 数组 |
| `0x0003` | `laneGuidanceDescription` | UTF-8 + NUL |

`laneInformations` 的每个 lane 子 TLV：

| 子 TLV | 字段 | 线格式 |
| --- | --- | --- |
| `0x0000` | lane index | `u16` |
| `0x0001` | lane status | `u8` |
| `0x0002` | lane angles | 可重复 `s16` |
| `0x0003` | lane angle highlight | `u8` |

#### 建议的 Kotlin 结构

这些结构用于计划/编码层，不替代现有 `CarPlayEndpoint`：

```kotlin
data class NowPlayingMediaItem(
    val persistentId: ULong? = null,
    val title: String? = null,
    val album: String? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val genre: String? = null,
    val durationMs: UInt? = null,
    val artworkTransferId: UByte? = null,
)

data class NowPlayingPlayback(
    val status: UByte? = null,
    val elapsedMs: UInt? = null,
    val queueIndex: UInt? = null,
    val appName: String? = null,
    val appBundleId: String? = null,
    val playbackSpeedX100: UShort? = null,
    val canSetElapsedTime: Boolean? = null,
)

data class NowPlayingState(
    val media: NowPlayingMediaItem? = null,
    val playback: NowPlayingPlayback? = null,
)

data class LaneGuidanceLane(
    val index: UShort,
    val status: UByte,
    val angles: List<Short>,
    val angleHighlight: UByte? = null,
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
    val type: UByte,
    val description: String? = null,
    val afterRoadName: String? = null,
    val distanceBetween: UInt? = null,
    val drivingSide: UByte? = null,
    val junctionType: UByte? = null,
    val junctionAngles: List<Short> = emptyList(),
    val exitAngle: Short? = null,
    val linkedLaneGuidanceIndex: UShort? = null,
)

data class RouteGuidance(
    val componentIds: List<UShort>,
    val state: UByte,
    val currentRoadName: String? = null,
    val destinationName: String? = null,
    val eta: ULong? = null,
    val timeRemaining: ULong? = null,
    val distanceRemaining: UInt? = null,
    val distanceToManeuver: UInt? = null,
    val maneuvers: List<Maneuver> = emptyList(),
    val laneGuidance: List<LaneGuidance> = emptyList(),
)
```

编码时只写非空字段；`null` 表示本次不下发，不代表清空。清空字段要遵循具体消息的定义，不能用“空字符串”代替省略。

---

## 4. iPhone 首次配对状态机

`CRPairingPromptFlowController` 的状态名称可以直接从固件字符串恢复：

| 状态 | 含义 |
| --- | --- |
| `connect CarPlay [car key]` | Car Key 发起的连接/确认 |
| `Bluetooth confirmation` | 蓝牙配对确认、数字码确认 |
| `Bluetooth contacts sync` | 联系人同步授权 |
| `Bluetooth failed` | 蓝牙失败/超时 |
| `waiting on messaging connection` | 等待 iAP/BLE 消息连接 |
| `allow while locked` | 是否允许锁屏连接 |
| `use wireless` | 是否启用无线 CarPlay |
| `connect CarPlay` | 是否连接当前车机 |
| `paired and connected` | 已配对且消息连接完成 |
| `waiting on start session` | 等待 StartSession |
| `enhanced integration` | 增强集成提示 |
| `asset progress` / `asset unavailable` / `asset ready` / `asset ready soon` | 主题资产/App Clip 准备 |
| `setup car keys` | Car Key 设置 |
| `check software updates` | 软件更新检查 |
| `finished` | 完成 |

Android 侧不需要复制所有提示：

- `allow while locked` 属于 iOS 锁屏策略，Android 应使用前台服务、通知和电池优化适配替代。
- Car Key 相关步骤只在目标接收端真的支持时出现。
- 主题资产不是所有 Android sender 都必须实现。

但**状态分层**值得借鉴：

```text
Unknown receiver
  → identify
  → user approval
  → Bluetooth/Wi-Fi permissions
  → first successful media
  → persist receiver profile

Known receiver
  → compare capability fingerprint
  → reconnect with last successful path
  → if fingerprint changed: re-probe
```

---

## 5. mcarplay 当前实现对照

### 5.1 已有能力

#### iAP2 无线 bring-up

`app/src/main/java/com/mcarplay/app/iap2/Iap2SenderSession.kt` 已经实现：

```text
0x1D00 → 0x1D01 → 0x1D02
0xAA00 → 0xAA01 → 0xAA02 → 0xAA03 → 0xAA05
0x5702 → 0x5703
0x4300 → 0x4301
0x4E0D / 0x4E0E
```

消息目录和注释见：

- `app/src/main/java/com/mcarplay/app/iap2/Iap2MessageIds.kt:7`
- `app/src/main/java/com/mcarplay/app/iap2/Iap2SenderSession.kt:34`

#### 接收端画像与兼容策略

`ReceiverProfile` 已经把三类信号收敛成纯函数：

- 0x1D01 身份帧
- mDNS/`/info` 的 features、srcvers
- 实际行为（MFi 挑战长度、链路断开特征）

相关文件：

- `app/src/main/java/com/mcarplay/app/iap2/ReceiverProfile.kt:43`
- `app/src/main/java/com/mcarplay/app/compat/ReceiverCompatibility.kt:219`

这些现有信号可直接作为连接策略的输入，稀疏清单的缺项保持为未知。

#### 端点发现和 AirPlay

- `EndpointResolver`：ctrl 邀请、mDNS、网关兜底、晚到 0x4301 合并。
- `CarPlayCtrlAdvertiser`：广播 `_carplay-ctrl._tcp`，处理 `GET /ctrl-int/1/connect`。
- `CarPlayServiceBrowser`：发现 `_airplay._tcp` 并解析 TXT。
- `AirPlayClient`：pair-setup/pair-verify、SETUP、RECORD、事件通道、音频和屏幕流。

#### attempt 生命周期

`AttemptScope` / `AttemptRegistry` 已经开始处理：

- 每轮 attempt 的取消
- 旧回调隔离
- 资源已拥有/释放
- 新旧端点交接

相关文件：

- `app/src/main/java/com/mcarplay/app/session/AttemptScope.kt:42`
- `docs/ARCHITECTURE-REFACTOR.md`

### 5.2 当前主要差异

| 主题 | iPhone | mcarplay | 影响 |
| --- | --- | --- | --- |
| USB wired / NCM | 系统管理 USB 角色、iAP 和 NCM | 当前项目面向无线 | 需要 Android 系统或厂商级 USB 能力 |
| BLE CarPlay GATT/L2CAP | carkitd 有完整 BLE discovery/PSM/L2CAP | 主要是经典 RFCOMM | 新车型/未来流程的兼容风险 |
| 连接意图对象 | `CARSessionRequestHost` | `CarPlayEndpoint` + 分散参数 | 容易继续膨胀，路径选择分散 |
| 发现模式 | 车辆记录的 `requiresBonjour`、会话入口与传输上下文 | 完整地址和端口直接连接，其余路径有 ctrl 邀请、mDNS 和网关补全 | 统一表达优先级、发现来源和迟到事件归属 |
| 首次配对 | 明确状态机 | 部分由蓝牙/Wi-Fi 提示承担 | 首次配对和重连边界不够清楚 |
| 认证 | iAP2 配件认证、AirPlay 配对、会话认证各有落点 | 已有 iAP2 阶段、配对结果与会话探测日志，信任强度各不相同 | 按实际验证结果诊断，单个成功里程碑无法证明完整认证 |
| 超时/事务 | carkitd 提示计时器、连接状态计时器和传输保活 | 已有 `AttemptScope`、连接阶段预算和经典蓝牙交接 | 逐段明确每个事件的作用域和取消条件 |
| 诊断阶段 | Apple signposts | `ConnectionMilestone` 已覆盖认证、网络、发现、RTSP 和首包 | 补充端点与策略来源，区分已发送、已响应和已验证 |

### 5.3 当前 `CarPlayEndpoint` 的问题

它现在同时承载了：

```text
SSID / passphrase / channel / securityType
airPlayPort / ipAddresses
deviceIdentifier / publicKey / sourceVersion
advertisedFeatures / receiverSignals
observation / peerAddress
portIsFallback / wifiCredentialSource
```

这对底层解析很方便，但不适合作为完整会话意图：

- Wi-Fi 凭据是“配置”，不是“AirPlay 端点”。
- `observation` 是 attempt 归属，不是 receiver 身份。
- `portIsFallback` 是发现策略的结果，不是媒体端点属性。
- `receiverSignals` 是能力快照，应该独立持久化/比较。

建议保留 `CarPlayEndpoint` 作为“解析结果”，新增只读 `ReceiverSessionPlan` 作为“执行计划”。

---

## 6. 建议的 mcarplay 架构

### 6.1 目标对象

以下只是接口草案，用来表达边界；命名可以按项目现有风格调整。

```kotlin
enum class TransportKind {
    CLASSIC_RFCOMM,
    BLE_L2CAP,
    USB_NCM,
}

enum class DiscoveryMode {
    DIRECT,          // 直接使用 0x4301 / startSessionProperties 的 host + port
    CTRL_ASSISTED,   // 需要 _carplay-ctrl 邀请打开窗口
    BONJOUR,         // 必须解析 _airplay._tcp
}

enum class MfiRequirement {
    UNKNOWN,
    OPTIONAL,
    REQUIRED,
}

data class ReceiverSessionPlan(
    val attemptId: Long,
    val identity: ReceiverIdentity,
    val transport: TransportKind,
    val wifi: WifiPlan,
    val directEndpoint: DirectEndpoint?,
    val discovery: DiscoveryMode,
    val mfiRequirement: MfiRequirement,
    val capabilities: CapabilitySnapshot,
)
```

### 6.2 计划从哪里来

```text
0x1D01
  → ReceiverIdentity + CapabilitySnapshot

0x5703 / 0x4301
  → WifiPlan + DirectEndpoint

features / mDNS / 0x1D01 收发表
  → 能力证据，结合当前端点与接收端策略选择 DiscoveryMode

AttemptScope
  → attemptId + lifecycle
```

`ReceiverSessionPlan` 可以从现有决策点逐步抽出。本轮 attempt 固定接收端身份。新的 `0x4301` 可以在建立会话前受控补全端点和新增能力证据，认证要求由策略单独重评。

### 6.3 执行器

建议把执行器明确拆成：

```text
ClassicIap2Transport
  → Iap2SenderSession

WifiJoiner
  → CarWifiJoiner

AirPlaySession
  → AirPlayClient

CarWithStream
  → CarLife stream / VideoSender / AudioSender
```

上层只负责：

```text
plan → readiness gate → start executor → collect evidence → complete/cancel
```

这基本对应 iPhone 的 `carkitd → CARSessionRequestHost → APTransport.APCarSessionRequestHandler → APCarPlayHelperSession/APBrowserCarSession → AirPlay`。

---

## 7. 关键改造项

### 优先验证：iAP2 发送窗口与分段边界

`_iAP2LinkCheckNegotiation`（`0x100105d20`）保存对端窗口。`_iAP2LinkDeviceActionNotifyConnection`（`0x1001001f0`–`0x10010020c`）复制到生效结构，`_iAP2LinkSendWindowAvailable`（`0x1000093e4`）在窗口检查开启时据此限流。mcarplay 当前部分 SYN 回显走本端 `127`，因此对端窗口 `2/4` 时可观察首批在途帧、累计 ACK 后排空和已有车型的建连时序。`peer=1` 和已有 MIB3 基线是回归护栏。[mcarplay 计窗](../app/src/main/java/com/mcarplay/app/iap2/Iap2LinkEngine.kt#L627)

Apple 的 `NoRetransmit` 降级分支只在本端使用该模式、对端使用普通配置时改写本地提案。对端的最终窗口仍用于相应的发送检查。当前 RFCOMM 上的 CSM 已按对端报文长度分段。虚拟 iAP2 仍有发送整帧的入口，实际差异取决于协商包长和消息大小。[RFCOMM 分段](../app/src/main/java/com/mcarplay/app/iap2/Iap2SenderSession.kt#L1154) · [虚拟链路](../app/src/main/java/com/mcarplay/app/airplay/VirtualIap2Link.kt#L558)

### P0-1：收口 `DiscoveryMode`

#### 目标

把“是否有直接端点”和“是否必须等待 ctrl 邀请”从隐含时序变成明确的计划字段。

#### 实现

从 `SessionController` 和 `EndpointResolver` 的现状抽取决策函数。能力、实际端点与接收端兼容策略都是输入。当前没有对应证据时，能力保留为未知。

```text
当前接收端按既有策略需要邀请 → CTRL_ASSISTED
本轮有可尝试的直接地址与端口 → DIRECT
端点仍待补全                 → 使用现有邀请等待、mDNS 和网关策略
```

广播服务和是否等待邀请是独立决策。同一轮已有直连凭据并选中 `DIRECT` 时，保持当前的快速推进。

#### 验收

- `0x4301` 提供可尝试的地址与端口且策略为 `DIRECT` 时，直接进入 AirPlay 连接。
- `0x4301` 只有链路本地 IPv6、mDNS 有 IPv4：合并 IPv4，再连接。
- 旧接收端无邀请但 `_airplay._tcp` 可用：走 Bonjour 兜底。
- 已知需要邀请的接收端：保持 `CTRL_ASSISTED`，不误跳过。
- 新接收端能力未知时，当前 attempt 收到的有效端点仍能按既有策略推进。

### P0-2：区分 MFi 能力、要求和结果

#### 目标

让诊断能区分 iAP2 阶段完成、AirPlay 配对成功、会话认证响应和身份验证结果。

#### 实现

复用 `ReceiverCompatibility.PairingMode` 和 `ConnectionMilestone`。`0x4301` 顶层 `8` 及 `MFI_SAP`、`UNIFIED_PAIRING_AND_MFI`、`HK_PAIRING_AND_ENCRYPT` 等信息可以作为能力证据。将接收端是否强制某种认证单独建模，默认 `UNKNOWN`。只有可信的接收端策略或经确认的认证结果表明强制要求，且本端缺少受支持的实现时，才诊断为 `MFI_UNSUPPORTED`。单个 feature 位或 HTTP 403 只能提供定位线索。[能力定义](../app/src/main/java/com/mcarplay/app/net/AirPlayFeatures.kt#L13) · [现有里程碑语义](../app/src/main/java/com/mcarplay/app/diagnostics/ConnectionMilestone.kt#L20)

#### 验收

- 设备仅宣告能力时，按当前接收端策略继续验证。
- 已确认的强制认证要求无法满足时，报告具体的认证阶段。
- 诊断分别记录能力、策略选择、已完成的阶段与实际身份验证结果。

### P0-3：统一 readiness gate

#### 目标

在现有 `AttemptScope` 和 AirPlay 资源归属上核对当前轮次、网络绑定、端点选取和会话状态。ctrl 邀请、首次写入 Wi-Fi 凭据、配对建档，以及各认证阶段是否必要由当前路径决定。单个 `authenticated` 布尔值无法表达这些差别。

阶段记录示意，分支相关阶段按实际发生记录：

```text
BT_LINK
→ IAP2_IDENTIFIED
→ IAP2_AUTHENTICATED（现有里程碑只记 iAP2 阶段发送完成）
→ WIFI_CREDENTIALS（收到完整新凭据时）
→ WIFI_JOINED
→ ENDPOINT_RESOLVED
→ AIRPLAY_CONNECTED
→ 当前路径的配对与认证结果
→ SESSION_SETUP
→ RECORD
→ CARWITH_FRAME
→ FIRST_VIDEO / FIRST_AUDIO
```

每个阶段必须绑定：

- 开始时刻
- 结束时刻
- 失败原因
- 阻塞条件
- 当前 attempt id

这比在 `SessionController` 中继续增加布尔标志更容易测试和排障。

### P1-1：首次配对状态机

在现有 attempt 生命周期上为首次配对和重连维护不同的入口条件。Bluetooth bond、保存的 AirPlay 信任和实车媒体验收是三个状态。

```text
UnknownReceiver
  → UserSelectsReceiver
  → BluetoothConfirmation
  → WifiPermission
  → MediaReady
  → PersistReceiverProfile
```

规则：

- 未确认的接收端不自动连接。
- 首次配对失败不写入“已验证”。
- 首包写出只记录本机发送成功。车型支持证据分别记录车机显示、音频和触控反馈。
- 仍持有有效配对记录时，重连优先用已保存的信任。需要补充系统授权时，沿用当前 Android 提示流程。
- 能力变化（features/srcvers/EA/消息清单变化）触发重新探测，不复用旧结论。

### P1-2：晚到/重复 StartSession 仲裁

mcarplay 已经有处理晚到 0x4301、推流中忽略重复端点的逻辑。建议把它正式化为：

```kotlin
sealed class StartSessionDecision {
    data class Accept(val endpoint: CarPlayEndpoint) : StartSessionDecision()
    data class Merge(val endpoint: CarPlayEndpoint) : StartSessionDecision()
    object IgnoreAlreadyStreaming : StartSessionDecision()
    object IgnoreStaleAttempt : StartSessionDecision()
}
```

判断顺序：

1. attempt id、接收端绑定和当前 `Network` 是否匹配？
2. 当前健康会话是否已经推流？
3. 会话建立前，新端点能否补充缺失字段或提供更可靠的候选？

这可以避免两辆接收端/两台车机在同一网络或蓝牙状态附近互相抢会话。

### P1-3：持久化“接收端计划”

如果要记录成功策略，使用接收端实例与能力版本作为归属，再按需要保存以下摘要：

```text
lastSuccessfulTransport
lastSuccessfulDiscoveryMode
requiresCtrlInvite
supportsStartSessionRequest
lastKnownMfiRequirement
lastKnownWifiCredentialSource
lastSuccessfulAirPlaySetupAt
```

但只保存摘要/策略，不保存：

- 明文 Wi-Fi 密码
- 原始证书
- 原始配对材料
- 原始 SSID/MAC 到公开日志

### P2-1：BLE L2CAP 作为独立 TransportKind

iPhone 的 BLE 路径值得预留，但不应成为当前 P0：

- 当前 `Iap2BluetoothClient/Server` 是经典 RFCOMM，已有实测链路。
- BLE 路径需要 Android 侧 GATT client + L2CAP CoC、PSM 读取和新的消息入口。
- 适配新车型时再按接收端证据启用，避免破坏现有 RFCOMM 基线。

### P2-2：有线/NCM 的系统依赖

iPhone wired CarPlay 依赖：

- USB 角色切换及接口配置
- iAP 接口
- NCM 网络接口
- USB gadget/IOKit 级别的端口和角色切换

普通 Android 应用没有等价能力。除非目标设备允许 USB gadget/root/自定义 ROM/厂商接口，否则不要把“wired CarPlay”列为 mcarplay 的近期目标。

---

## 8. 建议的代码落点

| 改动 | 位置 | 说明 |
| --- | --- | --- |
| iAP2 窗口与分段的对照 | `Iap2LinkEngine.kt`、`Iap2SenderSession.kt`、`VirtualIap2Link.kt` | 覆盖角色差异、现有突发语义和 ACK 后排空 |
| `DiscoveryMode` | `ReceiverProfile.kt`、`EndpointResolver.kt` | 使用可用端点、能力和当前接收端策略 |
| `ReceiverSessionPlan` | 可新建 `app/src/main/java/com/mcarplay/app/iap2/ReceiverSessionPlan.kt` | 只读计划对象；不替代 `CarPlayEndpoint` |
| 发现模式输入 | `app/src/main/java/com/mcarplay/app/net/EndpointResolver.kt` | `awaitCtrlInvite()` 接受 `DiscoveryMode` |
| 广播策略 | `app/src/main/java/com/mcarplay/app/net/CarPlayCtrlAdvertiser.kt` | 保留常驻广播；按 receiver policy 控制是否等待邀请 |
| AirPlay 前 gate | `app/src/main/java/com/mcarplay/app/SessionController.kt` | 复用 `AttemptScope` 和已绑定网络的所有权 |
| 认证要求与阶段结果 | `ReceiverCompatibility.kt`、`ConnectionMilestone.kt` | 复用现有配对策略，区分能力、要求与验证 |
| 阶段指标 | `app/src/main/java/com/mcarplay/app/diagnostics/ConnectionMilestone.kt` | 增加 StartSession、发现模式、MFi 模式、邀请年龄 |
| 首次配对 | 可新建 `app/src/main/java/com/mcarplay/app/session/FirstPairingFlow.kt` | 与重连流程分开 |

---

## 9. 测试矩阵

以下是待补的回归场景，可从现有 JVM 测试和受控接收端开始：

| 场景 | 期望 |
| --- | --- |
| 对端窗口 `2/4`，纯 SYN 回显后有待发送队列 | 记录当前在途数和累计 ACK 后排空，与已启用窗口检查的固件语义比较 |
| 虚拟 iAP2 中有合法长 CSM | 按实际协商上限验证发送行为和接收重组 |
| `0x4301` IPv4 + port 完整，无 mDNS | DIRECT，不等待 ctrl 邀请/mDNS |
| `0x4301` 只有链路本地 IPv6，mDNS 有 IPv4 | 合并 IPv4，不丢端点 |
| `0x5703` 到达，ctrl 邀请 1.2s 后到 | 接受邀请，不重复注册/抢跑 |
| 无 ctrl 邀请，但 `_airplay._tcp` 已解析 | Bonjour 兜底成功 |
| 晚到 `0x4301`，未推流 | 热更新端点/重新配对 |
| 推流中重复 `0x4301` | 忽略冗余端点，不重启健康会话 |
| 0x1D01 稀疏，但当前 attempt 的 `0x4301` 地址与端口完整 | 保留已实现的直连快路径 |
| 接收端仅宣告支持 mutual auth | 记录能力，仍按已知接收端策略判断 |
| 经确认强制 MFi，且本端无法满足 | 记录具体原因，结束该次认证尝试 |
| 旧 attempt 的 mDNS/0x4301 回调 | 按 attempt id 丢弃 |
| 已知接收端能力指纹变化 | 重新探测，不沿用旧策略 |
| 未知接收端 | 不自动保存为已验证，不自动重连 |
| 旧接收端只支持明文/无配对 | 既有兼容路径不变 |

建议为这些场景增加测试：

- `ReceiverSessionPlanTest`：纯策略/路径选择。
- `StartSessionDecisionTest`：晚到、重复、旧 attempt。
- `ConnectionProgressTest`：每个 blocker 和里程碑。
- `FirstPairingFlowTest`：首次/已知/能力变化。
- 认证策略测试覆盖“仅声明支持”“已确认强制”和“要求未知”各分支。

---

## 10. 诊断和可观测性

Apple 侧有一组很有用的 signpost，可以作为 mcarplay 设计阶段指标的参考：

```text
AP_SIGNPOST_CAR_INITIALCONNECTION_START
AP_SIGNPOST_CAR_INITIALCONNECTION_COMPLETE
AP_SIGNPOST_CAR_STARTSESSION_START
AP_SIGNPOST_CAR_STARTSESSION_COMPLETE
AP_SIGNPOST_CAR_AUTHORIZE_START
AP_SIGNPOST_CAR_AUTHORIZE_COMPLETE
AP_SIGNPOST_CAR_PAIRING_START
AP_SIGNPOST_CAR_PAIRING_COMPLETE
AP_SIGNPOST_CAR_CONTROLSERVER_STARTEDSERVER
AP_SIGNPOST_CAR_SETUPMESSAGE_START
AP_SIGNPOST_CAR_INFOMESSAGE_START
```

mcarplay 已有 `ConnectionMilestone`，建议补充/区分：

```text
START_SESSION_RECEIVED
ENDPOINT_PATH_DIRECT
ENDPOINT_PATH_CTRL_ASSISTED
ENDPOINT_PATH_BONJOUR
CTRL_INVITE_AGE_MS
MFI_MODE
WIFI_CREDENTIAL_SOURCE
```

排障时应该能一眼看到：

```text
是哪台 receiver
走的是 RFCOMM 还是 BLE
有没有直接端点
是否需要 ctrl invite
Wi-Fi 凭据来自 0x5703 还是 0x4301
观察到的认证能力、认证要求和验证结果
卡在哪个 gate
```

支持报告里继续遵守项目的脱敏规则：不输出明文密码、原始证书、原始 SSID/MAC 或配对材料。

---

## 11. 不建议照搬的部分

### 11.1 不建议复制 carkitd/APTransport 的双 daemon 结构

iPhone 的 carkitd 和 APTransport 是两个独立系统组件，各自有 XPC、launchd、Mach service 生命周期。Android APK 没有必要复制这种进程边界，应该复制的是：

- 计划对象
- 发现模式
- 认证模式
- readiness gate
- attempt 生命周期

### 11.2 不建议把 MFi mutual auth 当作“可以模拟”

当前 `IAP2_AUTHENTICATED` 里程碑记录的是 `0xAA05` 已发送，`AUTH_SETUP` 里程碑记录的是该请求收到 HTTP 200。完整身份验证需要对应的合法信任材料和实际验证结果。车机经确认强制 mutual auth 时，普通 Android 构建应将缺失的能力明确报告给用户。[现有里程碑](../app/src/main/java/com/mcarplay/app/diagnostics/ConnectionMilestone.kt#L20)

### 11.3 不建议优先做 BLE L2CAP

当前 RFCOMM 路径已有实际验证；BLE L2CAP 是新 TransportKind，应该先冻结 baseline，再用真实目标车机驱动。

### 11.4 不建议把有线 CarPlay 作为普通 App 需求

没有 USB gadget/NCM 能力时，不应把 wired CarPlay 写进承诺范围。

---

## 12. 建议的实施顺序

| 顺序 | 内容 | 最小验收 |
| --- | --- | --- |
| 1 | 对端 `2/4` 窗口单变量验证 | 对照当前 `127` 行为，记录 ACK 后排空和既有车型首帧时序 |
| 2 | 收口 `DiscoveryMode` 和 attempt 归属 | 保持完整端点快路径，按当前网络处理迟到、重复和取消事件 |
| 3 | 虚拟链路分段边界和认证诊断 | 协商包长与实际载荷对应，区分能力、强制要求与验证结果 |
| 4 | 首次配对和重连 | 分别记录配对信任、授权状态和真实媒体验收 |
| 5 | BLE L2CAP 研究分支 | 按目标接收端现场证据评估 |

---

## 13. 关键源码索引

### mcarplay

- `app/src/main/java/com/mcarplay/app/iap2/Iap2SenderSession.kt:34`
  iAP2 识别、MFi、Wi-Fi、StartSession 主序列。
- `app/src/main/java/com/mcarplay/app/iap2/Iap2MessageIds.kt:7`
  0x1D/0xAA/0x57/0x43/0x4E 消息目录和注释。
- `app/src/main/java/com/mcarplay/app/iap2/ReceiverProfile.kt:43`
  接收端身份、Wi-Fi 代际、链路代际。
- `app/src/main/java/com/mcarplay/app/compat/ReceiverCompatibility.kt:219`
  能力/策略/MFi feature bit。
- `app/src/main/java/com/mcarplay/app/net/EndpointResolver.kt:56`
  ctrl 邀请、mDNS、网关和晚到端点。
- `app/src/main/java/com/mcarplay/app/net/CarPlayCtrlAdvertiser.kt:36`
  `_carplay-ctrl` 广播和邀请处理。
- `app/src/main/java/com/mcarplay/app/net/CarPlayServiceBrowser.kt:52`
  `_airplay._tcp` 发现。
- `app/src/main/java/com/mcarplay/app/airplay/AirPlayClient.kt:1153`
  AirPlay SETUP/INFO/配对后的会话流程。
- `app/src/main/java/com/mcarplay/app/SessionController.kt:1522`
  mcarplay 当前连接启动入口。
- `app/src/main/java/com/mcarplay/app/session/AttemptScope.kt:42`
  当前 attempt 生命周期。
- `app/src/main/java/com/mcarplay/app/diagnostics/ConnectionMilestone.kt:11`
  阶段里程碑。
- `docs/ARCHITECTURE-REFACTOR.md`
  `SessionController` 分层重构计划。
- `docs/RECEIVER-COMPATIBILITY.md`
  接收端兼容策略和证据边界。

### iPhone 固件

- `/usr/libexec/carkitd`
- `/System/Library/LaunchDaemons/com.apple.carkitd.plist`
- `/System/Library/PrivateFrameworks/CarKit.framework/CarKit`
- `/System/Library/PrivateFrameworks/APTransport.framework/APTransport`
- `/System/Library/PrivateFrameworks/AirPlaySender.framework/AirPlaySender`
- `/System/Library/PrivateFrameworks/IAP.framework/Support/iaptransportd`
- `/System/Library/PrivateFrameworks/CoreAccessories.framework/Support/accessoryd`
- `/System/Library/CoreServices/CarPlay.app/CarPlay`
- `/System/Library/CoreServices/CarPlayTemplateUIHost.app/CarPlayTemplateUIHost`

### 关键静态落点

| 组件 | 方法/类 | 作用 |
| --- | --- | --- |
| accessoryd | `_iap2_CarPlayStartSession` (`0x100159c10`) | `0x4301` 消息解析 |
| accessoryd | `_iAP2LinkCheckNegotiation` (`0x100105b30`)、`_iAP2LinkSendWindowAvailable` (`0x1000093a8`) | 协商窗口和发送检查 |
| carkitd | `-[CRCarKitServiceAgent handleCarPlayConnectionRequestForConnectionID:startSessionProperties:reply:]` | 按 iAP connection ID 接收会话属性 |
| carkitd | `-[CRCarKitServiceAgent _mainQueue_startSessionForHost:reply:]` | 统一构造 session 请求 |
| carkitd | `-[CRCarKitServiceAgent serviceConnector:receivedStartSessionMessage:fromVehicle:]` | 无线 StartSession 入口 |
| carkitd | `CRPairingPromptFlowController` | 首次配对状态机 |
| CarKit | `-[CARSessionRequestClient startSessionWithHost:requestIdentifier:completion:]` | XPC 客户端 |
| CarKit | `-[CRVehicle requiresBonjour]` | 是否必须 Bonjour |
| APTransport | `APCarSessionRequestHandler` | sessionRequestHandler 的服务端 |
| APTransport | `APCarPlayHelperSession` | 会话状态和 USB/Wi-Fi 网络更新 |
| APTransport | `APBrowserCarSession` / `APBrowserCarBonjour` | Bonjour 发现路径 |
| APTransport | `_standardKeepAliveController_timerFiredCallback` (`0x23b45d538`) | 待完成保活的停滞通知与通知间隔 |
| AirPlaySender | `APEndpointCarPlayCreateWithTransportDevice` | 创建 CarPlay AirPlay 端点 |
| AirPlaySender | `APAuthenticationClientMFiMutualAuth` | MFi mutual auth |
| iaptransportd | `IAPTransportServer` | USB iAP、NCM、配件认证 |

---

## 14. 证据和边界声明

### 已证实

- 固件中存在 `carkitd`、`APTransport.APCarSessionRequestHandler`、`CarKit.CARSessionRequestHost`、`CRVehicle.requiresBonjour`。
- carkitd 通过 `CARSessionRequestClient` 访问 `com.apple.carkit.sessionRequestHandler`。
- APTransport 的 `APCarSessionRequestHandler` 注册同一个 Mach service，并持有 `CARSessionRequestAgent`。
- APTransport 的 helper 与 browser 实现包含 Session、Bonjour 及 USB/Wi-Fi 组合的日志标签。
- APTransport 里存在 `/info`、`/pair-setup`、`/pair-verify`、`/fp-setup`、`RTSP/1.0`；AirPlaySender 里存在 CarPlay endpoint、MFi mutual auth 和屏幕/音频流实现。
- iaptransportd 里存在 NCM、配件认证、证书序列号相关逻辑。
- mcarplay 当前确实有 iAP2 RFCOMM、0x5703/0x4301、ctrl/mDNS、AirPlay 配对和 SETUP 流程。
- mcarplay 当前没有 BLE L2CAP/GATT CarPlay 路径，也没有有线 NCM 路径。
- `accessoryd` 的 `0x4301` 字段编号和 iAP2 生效发送窗口已复核。APTransport 标准保活的 `180 s` 是重复停滞通知间隔。真正的 Failed 通知有独立的发送回调路径。
- JVM 验证通过 146 项。覆盖 `Iap2LinkEngineTest`、`Iap2SenderSessionTest`、`ReceiverProfileTest`、`EndpointResolverTest`、`AirPlayPairingTest`、`Iap2CodecsTest`、`VirtualIap2LinkTest` 和 `CarPlayCtrlAdvertiserTest`。

### 推断

- 具体车型是否支持 StartSessionRequest、是否要求 ctrl invite，以及要求哪类认证，需要以接收端日志和实际连接验证。
- APTransport 的具体宿主进程在本次静态快照中没有通过 runtime 观测固定；本文只确认框架/服务实现。
- 字段组合、TXT 记录和超时行为在不同车机/固件上可能不同，不能把某个接收端的阈值写成 Apple 协议常量。

### 未完成

- 现场封包、不同传输的 iAP2 变体与 StartSession 时序仍需抓包。
- 小窗口对具体车机重连的影响，以及虚拟链路是否出现真实超限 CSM，仍需实车或受控接收端对照。
- 车型兼容性以真实 iPhone、同一车机和 mcarplay 的端到端对照为准。

---

## 15. 结论

iPhone 连接发起的主要责任链：

```text
手机与车机建立控制链路，交换身份与会话信息
  → carkitd 形成 CARSessionRequestHost
  → APTransport.APCarSessionRequestHandler 选择直接 Session 或 Bonjour
  → AirPlay 完成 pairing/auth/SETUP
  → CARSession 通知 UI
```

mcarplay 可以先用 `2/4` 窗口的单变量验证定位链路差异，再把已经实现的直连、Bonjour 补全、迟到端点和 attempt 归属收口到可测试的入口。BLE/L2CAP 和有线 NCM 按目标接收端及 Android 系统能力另行评估。
