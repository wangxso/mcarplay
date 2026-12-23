package com.mcarplay.app.iap2

/**
 * 无线 CarPlay 会话中「发送端（iPhone 角色）」视角的消息目录。
 *
 * 完整无线时序（对照 reference/xcertplay Iap2WirelessControlClient 与
 * reference/carplay-wifi-extractor README 的抓包流程）：
 *
 *  1. 蓝牙 RFCOMM 建链（两台设备需先完成系统级蓝牙配对）
 *  2. 链路层握手：对端发 FF55 SYN → 我方 SYN-ACK → 双方 FF5A 参数协商
 *  3. 手机 → 配件: StartIdentification(0x1D00)
 *     配件 → 手机: IdentificationInformation(0x1D01)   // 车机身份 + 能力清单
 *     手机 → 配件: IdentificationAccepted(0x1D02)
 *  4. MFi 认证（0xAA00 段，配件证明自己；手机侧可跳过校验）
 *  5. 手机 → 配件: RequestAccessoryWiFiConfiguration(0x5702)
 *     配件 → 手机: AccessoryWiFiConfiguration(0x5703)   // 明文 TLV：SSID/密码/信道
 *  6. 手机加入热点，mDNS 解析配件的 _airplay._tcp
 *  7. 手机 → 配件: CarPlayAvailability(0x4300)
 *     配件 → 手机: CarPlayStartSession(0x4301)          // AirPlay 端口/地址/公钥
 *  8. 手机 → 配件: WirelessCarPlayUpdate(0x4E0D)、DeviceTransportIdentifier(0x4E0E)
 *  9. AirPlay 主会话（RTSP 风格 + H.264 流 + HID 触摸回传）—— Phase 2
 */
object Iap2MessageIds {
    // ---- 识别（Identification）----
    const val START_IDENTIFICATION = 0x1D00 // 手机 → 配件
    const val IDENTIFICATION_INFORMATION = 0x1D01 // 配件 → 手机
    const val IDENTIFICATION_ACCEPTED = 0x1D02 // 手机 → 配件
    const val IDENTIFICATION_REJECTED = 0x1D03 // 配件 → 手机

    // ---- 无线 CarPlay ----
    const val CARPLAY_AVAILABILITY = 0x4300 // 手机 → 配件：询问能否开始
    const val CARPLAY_START_SESSION = 0x4301 // 配件 → 手机：无线参数 + AirPlay 端点
    const val WIRELESS_CARPLAY_UPDATE = 0x4E0D // 手机 → 配件：无线可用性通知
    const val DEVICE_TRANSPORT_IDENTIFIER = 0x4E0E // 手机 → 配件：蓝牙/USB 标识通知

    // ---- 设备状态问候（真 iPhone 在 0x4300 之前发送的一批消息）----
    const val DEVICE_INFORMATION_UPDATE = 0x4E09 // 手机 → 配件：设备名
    const val DEVICE_LANGUAGE_UPDATE = 0x4E0A // 手机 → 配件：语言
    const val DEVICE_TIME_UPDATE = 0x4E0B // 手机 → 配件：时间（u64 epoch + u16 tz + u8 dst）

    // 隧道侧同名报文的语义未确认：见 VirtualIap2Link.DEVICE_UUID_OR_SESSION。
    const val DEVICE_UUID_UPDATE = 0x4E0C // 手机 → 配件：UUID

    // ---- WiFi 配置交换 ----
    const val REQUEST_ACCESSORY_WIFI_CONFIGURATION = 0x5702 // 手机 → 配件
    const val ACCESSORY_WIFI_CONFIGURATION = 0x5703 // 配件 → 手机

    // ---- HID（Phase 2：车机触摸回传）----
    const val START_HID = 0x6800 // 配件 → 手机
    const val DEVICE_HID_REPORT = 0x6801 // 手机 → 配件（应答）
    const val ACCESSORY_HID_REPORT = 0x6802 // 配件 → 手机（触摸/旋钮事件）
    const val STOP_HID = 0x6803

    // ---- MFi 认证（单向：手机验证配件；发送端可跳过校验、自报成功）----
    const val MFI_REQUEST_CERTIFICATE = 0xAA00 // 手机 → 配件
    const val MFI_CERTIFICATE = 0xAA01 // 配件 → 手机（参数0=证书）
    const val MFI_REQUEST_CHALLENGE = 0xAA02 // 手机 → 配件（参数0=挑战 16B）
    const val MFI_RESPONSE = 0xAA03 // 配件 → 手机（参数0=签名）

    // 本仓库只处理入站（车机拒绝本次挑战）；其他实现也可能出站，勿据此反向推断。
    const val MFI_AUTHENTICATION_FAILED = 0xAA04 // 配件 → 手机（车机拒绝本次挑战）
    const val MFI_AUTHENTICATION_SUCCEEDED = 0xAA05 // 手机 → 配件（自报结果）

    // ---- 媒体库、Now Playing 与 Route Guidance ----
    const val START_LIBRARY_INFORMATION = 0x4C00
    const val LIBRARY_INFORMATION = 0x4C01
    const val STOP_LIBRARY_INFORMATION = 0x4C02
    const val START_LIBRARY_UPDATES = 0x4C03
    const val LIBRARY_UPDATE = 0x4C04
    const val STOP_LIBRARY_UPDATES = 0x4C05
    const val START_NOW_PLAYING_UPDATES = 0x5000 // 配件 → 手机
    const val NOW_PLAYING_UPDATE = 0x5001 // 手机 → 配件
    const val STOP_NOW_PLAYING_UPDATES = 0x5002 // 配件 → 手机
    const val SET_NOW_PLAYING_INFORMATION = 0x5003 // 配件 → 手机
    const val START_ROUTE_GUIDANCE_UPDATES = 0x5200 // 配件 → 手机
    const val ROUTE_GUIDANCE_UPDATE = 0x5201 // 手机 → 配件
    const val ROUTE_GUIDANCE_MANEUVER_UPDATE = 0x5202 // 手机 → 配件
    const val STOP_ROUTE_GUIDANCE_UPDATES = 0x5203 // 配件 → 手机
    const val ROUTE_GUIDANCE_LANE_GUIDANCE_INFORMATION = 0x5204 // 手机 → 配件
    const val START_POWER_UPDATES = 0xAE00
    const val START_COMMUNICATIONS_UPDATES = 0x4157
    const val START_CALL_STATE_UPDATES = 0x4154

    // ---- ExternalAccessory 会话（链路 2 号会话承载 EA 数据；触摸 HID 高概率载体）----
    const val EA_OPEN_SESSION = 0xEA00 // 手机 → 配件（奥迪可收清单明确支持）
    const val EA_CLOSE_SESSION = 0xEA01 // 手机 → 配件
    const val REQUEST_APP_LAUNCH = 0xEA02 // 配件 → 手机：请求启动指定 App（隧道实拍，见 VirtualIap2Link）
    const val EA_SESSION_STATUS = 0xEA03 // 配件 → 手机（奥迪发送清单明确声明）

    /** 显式目录，供日志名回归测试遍历全部已定义常量。 */
    val ALL_IDS =
        listOf(
            START_IDENTIFICATION,
            IDENTIFICATION_INFORMATION,
            IDENTIFICATION_ACCEPTED,
            IDENTIFICATION_REJECTED,
            CARPLAY_AVAILABILITY,
            CARPLAY_START_SESSION,
            WIRELESS_CARPLAY_UPDATE,
            DEVICE_TRANSPORT_IDENTIFIER,
            DEVICE_INFORMATION_UPDATE,
            DEVICE_LANGUAGE_UPDATE,
            DEVICE_TIME_UPDATE,
            DEVICE_UUID_UPDATE,
            REQUEST_ACCESSORY_WIFI_CONFIGURATION,
            ACCESSORY_WIFI_CONFIGURATION,
            START_HID,
            DEVICE_HID_REPORT,
            ACCESSORY_HID_REPORT,
            STOP_HID,
            MFI_REQUEST_CERTIFICATE,
            MFI_CERTIFICATE,
            MFI_REQUEST_CHALLENGE,
            MFI_RESPONSE,
            MFI_AUTHENTICATION_FAILED,
            MFI_AUTHENTICATION_SUCCEEDED,
            START_LIBRARY_INFORMATION,
            LIBRARY_INFORMATION,
            STOP_LIBRARY_INFORMATION,
            START_LIBRARY_UPDATES,
            LIBRARY_UPDATE,
            STOP_LIBRARY_UPDATES,
            START_NOW_PLAYING_UPDATES,
            NOW_PLAYING_UPDATE,
            STOP_NOW_PLAYING_UPDATES,
            SET_NOW_PLAYING_INFORMATION,
            START_ROUTE_GUIDANCE_UPDATES,
            ROUTE_GUIDANCE_UPDATE,
            ROUTE_GUIDANCE_MANEUVER_UPDATE,
            STOP_ROUTE_GUIDANCE_UPDATES,
            ROUTE_GUIDANCE_LANE_GUIDANCE_INFORMATION,
            START_POWER_UPDATES,
            START_COMMUNICATIONS_UPDATES,
            START_CALL_STATE_UPDATES,
            EA_OPEN_SESSION,
            EA_CLOSE_SESSION,
            REQUEST_APP_LAUNCH,
            EA_SESSION_STATUS,
        )

    fun nameOf(messageId: Int): String =
        when (messageId) {
            START_IDENTIFICATION -> "StartIdentification"
            IDENTIFICATION_INFORMATION -> "IdentificationInformation"
            IDENTIFICATION_ACCEPTED -> "IdentificationAccepted"
            IDENTIFICATION_REJECTED -> "IdentificationRejected"
            CARPLAY_AVAILABILITY -> "CarPlayAvailability"
            CARPLAY_START_SESSION -> "CarPlayStartSession"
            WIRELESS_CARPLAY_UPDATE -> "WirelessCarPlayUpdate"
            DEVICE_TRANSPORT_IDENTIFIER -> "DeviceTransportIdentifier"
            DEVICE_INFORMATION_UPDATE -> "DeviceInformationUpdate"
            DEVICE_LANGUAGE_UPDATE -> "DeviceLanguageUpdate"
            DEVICE_TIME_UPDATE -> "DeviceTimeUpdate"
            DEVICE_UUID_UPDATE -> "DeviceUuidUpdate"
            REQUEST_ACCESSORY_WIFI_CONFIGURATION -> "RequestAccessoryWiFiConfiguration"
            ACCESSORY_WIFI_CONFIGURATION -> "AccessoryWiFiConfiguration"
            START_HID -> "StartHID"
            DEVICE_HID_REPORT -> "DeviceHIDReport"
            ACCESSORY_HID_REPORT -> "AccessoryHIDReport"
            STOP_HID -> "StopHID"
            MFI_REQUEST_CERTIFICATE -> "MfiRequestCertificate"
            MFI_CERTIFICATE -> "MfiCertificate"
            MFI_REQUEST_CHALLENGE -> "MfiRequestChallenge"
            MFI_RESPONSE -> "MfiResponse"
            MFI_AUTHENTICATION_FAILED -> "MfiAuthenticationFailed"
            MFI_AUTHENTICATION_SUCCEEDED -> "MfiAuthenticationSucceeded"
            EA_OPEN_SESSION -> "StartEASession"
            EA_CLOSE_SESSION -> "StopEASession"
            REQUEST_APP_LAUNCH -> "RequestAppLaunch"
            EA_SESSION_STATUS -> "EASessionStatus"
            START_LIBRARY_INFORMATION -> "StartMediaLibraryInformation"
            LIBRARY_INFORMATION -> "MediaLibraryInformation"
            STOP_LIBRARY_INFORMATION -> "StopMediaLibraryInformation"
            START_LIBRARY_UPDATES -> "StartMediaLibraryUpdates"
            LIBRARY_UPDATE -> "MediaLibraryUpdate"
            STOP_LIBRARY_UPDATES -> "StopMediaLibraryUpdates"
            START_NOW_PLAYING_UPDATES -> "StartNowPlayingUpdates"
            NOW_PLAYING_UPDATE -> "NowPlayingUpdate"
            STOP_NOW_PLAYING_UPDATES -> "StopNowPlayingUpdates"
            SET_NOW_PLAYING_INFORMATION -> "SetNowPlayingInformation"
            START_ROUTE_GUIDANCE_UPDATES -> "StartRouteGuidanceUpdates"
            ROUTE_GUIDANCE_UPDATE -> "RouteGuidanceUpdate"
            ROUTE_GUIDANCE_MANEUVER_UPDATE -> "RouteGuidanceManeuverUpdate"
            STOP_ROUTE_GUIDANCE_UPDATES -> "StopRouteGuidanceUpdates"
            ROUTE_GUIDANCE_LANE_GUIDANCE_INFORMATION -> "RouteGuidanceLaneGuidanceInformation"
            START_POWER_UPDATES -> "StartPowerUpdates"
            START_COMMUNICATIONS_UPDATES -> "StartCommunicationsUpdates"
            START_CALL_STATE_UPDATES -> "StartCallStateUpdates"
            else -> "0x%04X".format(messageId)
        }
}
