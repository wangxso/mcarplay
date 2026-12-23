package com.mcarplay.app.replay

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.compat.ReceiverCompatibility.LocalVideoCapability
import com.mcarplay.app.compat.ReceiverCompatibility.LocalVideoSendPath
import com.mcarplay.app.compat.ReceiverCompatibility.VideoCodec
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.video.ExternalVideoFrame
import com.mcarplay.app.video.ExternalVideoSource
import com.mcarplay.app.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3-4V 视频提议回放（before/after），按仓库真实的三个基线建模：
 *
 * - **pre-#169**（`0168e993`，后被 `e23d6dec` 撤回）：`offerHevc = !saicRoewe490`，非 Roewe 接收端
 *   **无条件**提议 HEVC，与接收端是否声明 HEVC 无关。
 * - **pre-#216**（本分支起点 `19306681`）：`offerHevc` 恒为 false，但 false 来自各预设/默认值，
 *   没有本端能力硬约束，也没有 `LOCAL_HARD_CONSTRAINT` 来源归因。
 * - **本切片**：提议 = 接收端声明 ∩ 本端可发送；本端三条路径只有 H.264，因此所有声明/路径都为
 *   false，并把 `OFFER_HEVC` 归因为 `LOCAL_HARD_CONSTRAINT`。
 *
 * 由此，线上默认行为在 pre-#216 与本切片之间保持一致；回放证明的是 pre-#169 的无条件提议已被
 * 撤回，以及本切片新增的结构性保证：预设、声明或记忆不能绕过本端能力。12 组矩阵覆盖 4 类接收端
 * 身份 × 三种本端发送路径。
 *
 * 虚拟接收端用例进一步走真实 RTSP/SETUP 与 H.264 屏幕流：接收端在 `/info` 声明 HEVC、SETUP
 * 应答也愿意启用 HEVC，但本端请求的 features 不含 `hevc`，随后仍以 avcC + H.264 帧出流。
 */
class VideoCapabilityFallbackReplayTest {
    @Test
    fun historicalUnconditionalOfferIsWithdrawnByLocalCapability() {
        val receivers =
            listOf(
                ReceiverCase("hevc-declaring", roewe490 = false, declaresHevc = true),
                ReceiverCase("h264-only", roewe490 = false, declaresHevc = false),
                ReceiverCase("unknown", roewe490 = false, declaresHevc = null),
                ReceiverCase("saic-roewe-490.0", roewe490 = true, declaresHevc = true),
            )
        val paths = LocalVideoSendPath.entries

        var cases = 0
        receivers.forEach { receiver ->
            paths.forEach { path ->
                val pre169 = pre169Offer(roewe490 = receiver.roewe490)
                val pre216 = pre216Offer()
                val current = currentOffer(receiver.declaresHevc, path)
                assertEquals(
                    "${receiver.name}/${path.name}: pre-#169 只按接收端身份（Roewe 490.0）决定",
                    !receiver.roewe490,
                    pre169,
                )
                assertFalse("${receiver.name}/${path.name}: pre-#216 已撤回线上提议", pre216)
                assertFalse(
                    "${receiver.name}/${path.name}: 本端只有 H.264 时必须撤回 HEVC",
                    current,
                )
                assertEquals(
                    "${receiver.name}/${path.name}: 本端发送格式仍是 H.264",
                    VideoCodec.H264,
                    path.outputCodec,
                )
                cases++
            }
        }
        assertEquals(12, cases)
    }

    @Test
    fun setupFeatureReplayKeepsH264AndDropsHevc() {
        val before = setupFeatures(includeHevc = pre169Offer(roewe490 = false))
        assertTrue("pre-#169 对非 Roewe 接收端无条件提议 hevc", before.contains("hevc"))
        assertTrue(before.contains("h.264Level5.1"))

        val pre216 = setupFeatures(includeHevc = pre216Offer())
        val after =
            setupFeatures(includeHevc = currentOffer(receiverDeclaresHevc = true, path = LocalVideoSendPath.CARWITH_H264_PASSTHROUGH))
        assertFalse("pre-#216 与本切片都不提议 hevc", pre216.contains("hevc"))
        assertFalse("收敛后不再提议 hevc", after.contains("hevc"))
        assertEquals("本切片线上 features 与 pre-#216 一致", pre216, after)
        assertEquals("撤回 hevc 不得改动其它能力", before.filterNot { it == "hevc" }, after)
        listOf("h.264Level5.1", "videoPlayback", "viewAreas").forEach {
            assertTrue("H.264/视频协商能力不得被误删：$it", after.contains(it))
        }
    }

    @Test
    fun virtualHevcDeclaringReceiverNegotiatesH264AndReceivesAvcFrames() {
        lateinit var receiver: VirtualAirPlayRtspReceiver
        receiver =
            VirtualAirPlayRtspReceiver(
                VirtualAirPlayRtspReceiver.Config(
                    features = 0L,
                    onRequest = { request ->
                        when {
                            request.method == "GET" && request.path.endsWith("/info") ->
                                plistResponse(infoBody())
                            request.method == "SETUP" && request.path == "/setup" -> {
                                val requested =
                                    ((BinaryPlist.parse(request.body) as? Map<*, *>)?.get("features") as? List<*>)
                                        ?.map { it.toString() }
                                        .orEmpty()
                                // 模拟“接收端愿意启用 HEVC”的应答：它只会启用双方交集。
                                val enabled = requested.filter { it in DECLARED_FEATURES }
                                plistResponse(
                                    mapOf(
                                        "eventPort" to receiver.eventPort.toLong(),
                                        "timingPort" to 0L,
                                        "enabledFeatures" to enabled,
                                    ),
                                )
                            }

                            else -> null
                        }
                    },
                ),
            )
        receiver.use {
            val client = AirPlayClient(endpoint(receiver), log = {})
            var sender: VideoSender? = null
            try {
                assertTrue(client.reconnect())
                val setup = requireNotNull(client.runSetup())
                assertEquals("display-hevc", setup.displayUuid)
                assertTrue(
                    "接收端 SETUP 应答按交集启用能力，不得启用 hevc：${setup.enabledFeatures}",
                    setup.enabledFeatures.none { it.equals("hevc", ignoreCase = true) },
                )

                val initialSetup = receiver.receivedRequests.first { it.method == "SETUP" && it.path == "/setup" }
                val offered =
                    (BinaryPlist.parse(initialSetup.body) as Map<*, *>)["features"] as List<*>
                assertFalse("本端 SETUP 不得提议 hevc", offered.map { it.toString() }.contains("hevc"))
                assertTrue(offered.map { it.toString() }.contains("h.264Level5.1"))
                assertTrue(offered.map { it.toString() }.contains("videoPlayback"))

                assertTrue(client.record())
                val screen = requireNotNull(client.runScreenStream(null, setup.displayUuid))
                val source =
                    object : ExternalVideoSource {
                        override fun requestKeyFrame(): Boolean = true
                    }
                sender =
                    VideoSender(
                        host = "127.0.0.1",
                        dataPort = screen.dataPort,
                        frameCipher = screen.cipher,
                        width = setup.displayWidth,
                        height = setup.displayHeight,
                        log = {},
                        externalVideoSource = source,
                        uptimeMs = { System.nanoTime() / 1_000_000L },
                    ).also { assertTrue(it.start {}) }

                val media = SimulatedCarWithMediaSource(setup.displayWidth, setup.displayHeight)
                repeat(3) { index ->
                    assertTrue(
                        "H.264 外部源帧必须进入发送队列",
                        sender.submitExternalFrame(
                            ExternalVideoFrame(
                                data = media.nextVideoAccessUnit(),
                                keyFrame = index == 0,
                                timestampUs = index * 33_000L,
                            ),
                        ),
                    )
                }
                assertTrue(
                    "虚拟接收端必须收到 VideoConfig + 3 帧",
                    receiver.awaitScreenPackets(minCount = 4, timeoutMs = 15_000L),
                )
                val packets = receiver.receivedScreenPackets
                assertEquals("首包必须是 VideoConfig", 1, packets.first().opcode)
                assertEquals(
                    "VideoConfig 必须是 avcC 记录",
                    1,
                    packets
                        .first()
                        .body
                        .firstOrNull()
                        ?.toInt()
                        ?.and(0xFF),
                )
                assertTrue(
                    "屏幕流必须是 H.264 帧（opcode=0）",
                    packets.count { it.opcode == 0 } >= 3,
                )
            } finally {
                sender?.stop()
                client.close()
            }
        }
    }

    private data class ReceiverCase(
        val name: String,
        val roewe490: Boolean,
        val declaresHevc: Boolean?,
    )

    /** Pre-#169：`ReceiverCompatibility.resolve` 写成 `offerHevc = !roewe490`，与能力声明无关。 */
    private fun pre169Offer(roewe490: Boolean): Boolean = !roewe490

    /** Pre-#216（本分支起点）：所有自动/手动路径都返回 false，只有线上值，没有本端能力归因。 */
    private fun pre216Offer(): Boolean = false

    /** 本切片：接收端声明 ∩ 本端实际可发送格式。 */
    private fun currentOffer(
        receiverDeclaresHevc: Boolean?,
        path: LocalVideoSendPath,
    ): Boolean = LocalVideoCapability.offerHevc(receiverDeclaresHevc, setOf(path.outputCodec))

    private fun setupFeatures(includeHevc: Boolean): List<String> {
        val root =
            BinaryPlist.parse(client().buildSessionSetupBody("10:C1:97:1A:C7:44", 35_449, includeHevc = includeHevc)) as Map<*, *>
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
                deviceIdentifier = "video-capability-replay",
                publicKey = null,
                sourceVersion = "480.7.4",
                ipAddresses = listOf("127.0.0.1"),
                receiverSignals = ReceiverProfile.Signals(model = "HEVC Virtual", manufacturer = "Other"),
            ),
            log = {},
        )

    private fun endpoint(receiver: VirtualAirPlayRtspReceiver) =
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "VIRTUAL-HEVC",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = receiver.port,
            deviceIdentifier = "hevc-declaring-instance",
            publicKey = null,
            sourceVersion = "480.7.4",
            ipAddresses = listOf("127.0.0.1"),
            // features=0 = pre-HomeKit 明文会话，虚拟接收端不需要配对实现。
            receiverSignals =
                ReceiverProfile.Signals(
                    model = "HEVC Virtual",
                    manufacturer = "Other",
                    features = 0L,
                    srcvers = "480.7.4",
                ),
        )

    private fun infoBody(): Map<String, Any?> =
        mapOf(
            "model" to "HEVC Virtual",
            "manufacturer" to "Other",
            "sourceVersion" to "480.7.4",
            "features" to 0L,
            // 接收端单方声明视频编码能力；本端不得因此提议未实现的 HEVC。
            "hevcInfo" to
                mapOf(
                    "codec" to "hevc",
                    "width" to 3_840L,
                    "height" to 2_160L,
                ),
            "displays" to
                listOf(
                    linkedMapOf<String, Any?>(
                        "uuid" to "display-hevc",
                        "widthPixels" to 1_280L,
                        "heightPixels" to 720L,
                        "widthPhysical" to 200L,
                        "heightPhysical" to 112L,
                        "maxFPS" to 30L,
                    ),
                ),
        )

    private fun plistResponse(body: Map<String, Any?>): VirtualAirPlayRtspReceiver.RtspResponse =
        VirtualAirPlayRtspReceiver.RtspResponse(
            status = 200,
            body = BinaryPlist.encode(body),
            contentType = "application/x-apple-binary-plist",
        )

    private companion object {
        /** 接收端“愿意启用”的视频能力集合；`hevc` 只有在双方都提议时才会出现。 */
        val DECLARED_FEATURES = setOf("hevc", "h.264Level5.1", "videoPlayback", "viewAreas")
    }
}
