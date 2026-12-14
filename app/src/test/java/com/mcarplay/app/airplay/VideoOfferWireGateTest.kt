package com.mcarplay.app.airplay

import com.mcarplay.app.compat.ReceiverCompatibility.LocalVideoCapability
import com.mcarplay.app.compat.ReceiverCompatibility.VideoCodec
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3-4V：SETUP 的 `hevc` 提议由本端真实发送能力收敛，而不是接收端单方声明。
 *
 * `SessionSetupBodyTest` 继续守住序列化层“显式 opt-in 才写 hevc”的旧契约；本测试直接调用
 * `AirPlayClient.runSetup` 使用的同一个门控实现 [AirPlayClient.sessionSetupHevcFeatureEnabled]，
 * 证明本端编码器只有 AVC/H.264 时，策略即使请求 true 也不会进入 SETUP。
 */
class VideoOfferWireGateTest {
    @Test
    fun wireGateWithdrawsHevcWhileTheLocalSenderOnlyProducesAvc() {
        val requestedByPolicy = true
        val gated = client().sessionSetupHevcFeatureEnabled(policyRequest = requestedByPolicy)
        assertFalse("本端没有 HEVC 编码/透传实现时必须撤回提议", gated)

        val features = setupFeatures(includeHevc = gated)
        assertFalse(features.contains("hevc"))
        assertTrue("H.264 能力必须保留", features.contains("h.264Level5.1"))
        assertTrue("视频管线能力必须保留", features.contains("videoPlayback"))
        assertTrue("其余协商能力不得被误删", features.contains("viewAreas"))
    }

    @Test
    fun hevcOfferRequiresBothReceiverDeclarationAndALocalEncoder() {
        val capability = LocalVideoCapability
        assertFalse("未知接收端声明按交集保守处理", capability.offerHevc(receiverDeclaresHevc = null))
        assertFalse("接收端仅 H.264", capability.offerHevc(receiverDeclaresHevc = false))
        assertFalse("本端只有 H.264，接收端声明 HEVC 也不能提议", capability.offerHevc(receiverDeclaresHevc = true))

        val futureCodecs = setOf(VideoCodec.H264, VideoCodec.HEVC)
        assertTrue(
            "未来实现 HEVC 且接收端声明后才允许提议",
            capability.offerHevc(receiverDeclaresHevc = true, codecs = futureCodecs),
        )
        assertFalse(capability.offerHevc(receiverDeclaresHevc = false, codecs = futureCodecs))
        assertFalse(capability.offerHevc(receiverDeclaresHevc = null, codecs = futureCodecs))
    }

    /** 未来能力路径仍复用同一序列化契约：只有能力交集为 true 时才写入 `hevc`。 */
    @Test
    fun serializerStillSupportsTheFutureHevcPathWithoutChangingTheDefault() {
        val futureCodecs = setOf(VideoCodec.H264, VideoCodec.HEVC)
        val offered = LocalVideoCapability.offerHevc(receiverDeclaresHevc = true, codecs = futureCodecs)
        assertTrue(offered)

        val features =
            setupFeatures(
                includeHevc = client().sessionSetupHevcFeatureEnabled(policyRequest = offered, codecs = futureCodecs),
            )
        assertTrue(features.contains("hevc"))
        assertTrue(features.contains("h.264Level5.1"))
    }

    private fun setupFeatures(includeHevc: Boolean): List<String> {
        val root = BinaryPlist.parse(client().buildSessionSetupBody(DEVICE_ID, 35_449, includeHevc = includeHevc)) as Map<*, *>
        return (root["features"] as List<*>).map { it.toString() }
    }

    private fun client() =
        AirPlayClient(
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "VIRTUAL-HEVC",
                passphrase = "secret",
                channel = 0,
                securityType = 2,
                airPlayPort = 17_000,
                deviceIdentifier = "hevc-offer-wire-gate",
                publicKey = null,
                sourceVersion = "480.7.4",
                ipAddresses = listOf("127.0.0.1"),
                receiverSignals = ReceiverProfile.Signals(model = "HEVC Virtual", manufacturer = "Other"),
            ),
            log = {},
        )

    private companion object {
        const val DEVICE_ID = "10:C1:97:1A:C7:44"
    }
}
