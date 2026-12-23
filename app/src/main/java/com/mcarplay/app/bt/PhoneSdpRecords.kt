package com.mcarplay.app.bt

import java.io.Closeable
import java.util.UUID

/** 手机的传输服务与 CarPlay 能力公告必须一起注册、一起撤销。 */
internal class PhoneSdpRecords<T : Closeable> private constructor(
    val iap2: T,
    val wirelessIap: T,
    val carPlay: T,
) : Closeable {
    override fun close() {
        runCatching { carPlay.close() }
        runCatching { wirelessIap.close() }
        runCatching { iap2.close() }
    }

    companion object {
        val IPHONE_IAP2_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
        val IPHONE_WIRELESS_IAP_UUID: UUID = UUID.fromString("02030302-1d19-415f-86f2-22a2106a0a77")
        val IPHONE_CARPLAY_UUID: UUID = UUID.fromString("2d8d2466-e14d-451c-88bc-7301abea291a")

        fun <T : Closeable> open(register: (String, UUID) -> T): PhoneSdpRecords<T> {
            // 先注册 iAP2（...decacafe）与 CarPlay（2d8d2466...），再注册 wirelessIap（02030302...）：
            // 部分车机仅缓存 SDP 服务列表中的前 20 个 UUID，先注册核心服务可避免 CarPlay 能力被挤出上限。
            val iap2 = register("iAP2", IPHONE_IAP2_UUID)
            try {
                val carPlay = register("CarPlay", IPHONE_CARPLAY_UUID)
                try {
                    return PhoneSdpRecords(iap2, register("iAP2", IPHONE_WIRELESS_IAP_UUID), carPlay)
                } catch (error: Exception) {
                    runCatching { carPlay.close() }
                    throw error
                }
            } catch (error: Exception) {
                runCatching { iap2.close() }
                throw error
            }
        }
    }
}
