package com.mcarplay.app.replay

import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.audio.AudioSender
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3-4A 协议回放：撤回 `mainBuffered` 提议后，会话仍按能力/缺席/显式空清单三种
 * 接收端音频声明走 type 100/102 通路；仅视频与动态补启路径保持独立。
 *
 * 使用 [VirtualAirPlayRtspReceiver] 记录真实 RTSP 报文，断言的是**线上能力集与流类型**，
 * 不是策略字段。L1/L2 结果不替代 L3 实车音频对照。
 */
class MainBufferedAudioCapabilityReplayTest {
    private enum class AudioCapabilitySample { CAPABLE, ABSENT, EXPLICITLY_EMPTY }

    private fun infoFor(audioFormats: AudioCapabilitySample): Map<String, Any?> {
        val info =
            linkedMapOf<String, Any?>(
                "model" to "VirtualReceiver",
                "manufacturer" to "VirtualOEM",
                "sourceVersion" to "320.17.7",
                "features" to 0L,
                "displays" to
                    listOf(
                        linkedMapOf<String, Any?>(
                            "uuid" to DISPLAY_UUID,
                            "widthPixels" to 1280L,
                            "heightPixels" to 720L,
                            "maxFPS" to 30L,
                        ),
                    ),
            )
        when (audioFormats) {
            AudioCapabilitySample.CAPABLE ->
                info["audioFormats"] =
                    listOf(
                        linkedMapOf<String, Any?>(
                            "type" to 100L,
                            "audioType" to "media",
                            "audioOutputFormats" to (1L shl 15),
                        ),
                        linkedMapOf<String, Any?>(
                            "type" to 102L,
                            "audioType" to "media",
                            "audioOutputFormats" to (1L shl 23),
                        ),
                    )
            AudioCapabilitySample.ABSENT -> Unit
            AudioCapabilitySample.EXPLICITLY_EMPTY -> info["audioFormats"] = emptyList<Any>()
        }
        return info
    }

    private fun receiver(audioFormats: AudioCapabilitySample): VirtualAirPlayRtspReceiver {
        val info = infoFor(audioFormats)
        return VirtualAirPlayRtspReceiver(
            VirtualAirPlayRtspReceiver.Config(
                onRequest = { request ->
                    if (request.method == "GET" && request.path.endsWith("/info")) {
                        VirtualAirPlayRtspReceiver.RtspResponse(
                            status = 200,
                            body = BinaryPlist.encode(info),
                            contentType = "application/x-apple-binary-plist",
                        )
                    } else {
                        null
                    }
                },
            ),
        )
    }

    private fun clientFor(
        receiver: VirtualAirPlayRtspReceiver,
        signals: ReceiverProfile.Signals = ReceiverProfile.Signals(),
        logs: MutableList<String> = mutableListOf(),
    ): AirPlayClient =
        AirPlayClient(
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "VirtualCar-5G",
                passphrase = "",
                channel = 0,
                securityType = 0,
                airPlayPort = receiver.port,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = "320.17.7",
                ipAddresses = listOf("127.0.0.1"),
                receiverSignals = signals,
            ),
            log = { logs += it },
        )

    /**
     * 能力声明：接收端声明 media PCM/AAC 时，线上 SETUP 仍不出现 type-103；
     * 音频按 type 100/102 建立，并能实际收到 RTP 包（L1 的“有声”证据）。
     */
    @Test
    fun capableReceiverGetsNoBufferedOfferAndAudibleType100Stream() {
        receiver(AudioCapabilitySample.CAPABLE).use { receiver ->
            val client = clientFor(receiver)
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()
                assertNotNull(setup)
                assertTrue(
                    "策略意图仍为 true，证明撤回来自发送端能力门控而不是身份分支",
                    client.receiverCompatibility(VehiclePreset.AUTO).offerMainBufferedAudio,
                )

                val initialSetup = receiver.receivedRequests.first { it.method == "SETUP" && it.path.endsWith("/setup") }
                val requested = featuresOf(initialSetup.body)
                assertFalse("线上 SETUP 不得提议未实现的 mainBuffered", requested.contains("mainBuffered"))
                assertFalse(requested.contains("hevc"))
                listOf("viewAreas", "h.264Level5.1", "videoPlayback", "iAPChannel").forEach {
                    assertTrue("撤回 mainBuffered 不得误删 $it", requested.contains(it))
                }

                assertTrue(client.record())
                assertNotNull(client.runScreenStream(null, setup!!.displayUuid))

                // 动态补启读取同一候选入口：会话中途加入音频，仍走原有 type 100/102 通路。
                val pcm = client.audioCandidates().first { it.streamType == 100L }
                val audio = client.runAudioStream(ByteArray(32) { (it + 1).toByte() }, pcm)
                assertNotNull(audio)
                assertEquals(receiver.audioDataPort, audio!!.dataPort)
                receiver.assertNoBufferedStreamType()

                val sender =
                    AudioSender(
                        host = "127.0.0.1",
                        dataPort = audio.dataPort,
                        streamKey = audio.streamKey,
                        log = {},
                        context = null,
                        sampleRate = pcm.sampleRate,
                        codec = AudioCodec.PCM,
                        streamType = pcm.streamType,
                    )
                try {
                    assertTrue(sender.startExternalSource())
                    sender.submitExternalPcm(ByteArray(AudioSender.PACKET_BYTES))
                    assertTrue(
                        "type-100 实时音频仍应到达接收端",
                        receiver.awaitAudioPackets(minCount = 1, timeoutMs = 3_000L),
                    )
                    assertEquals(100, receiver.receivedAudioPackets.first()[1].toInt() and 0x7F)
                } finally {
                    sender.stop()
                }
            } finally {
                client.close()
            }
        }
    }

    /** 能力缺席：未声明 audioFormats 时保持协议基线 type-100 PCM，不被 mainBuffered 撤回连带禁用。 */
    @Test
    fun absentAudioCapabilityFallsBackToType100Baseline() {
        receiver(AudioCapabilitySample.ABSENT).use { receiver ->
            val client = clientFor(receiver, ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"))
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()
                assertNotNull(setup)
                val initialSetup = receiver.receivedRequests.first { it.method == "SETUP" && it.path.endsWith("/setup") }
                assertFalse(featuresOf(initialSetup.body).contains("mainBuffered"))

                val candidates = client.audioCandidates()
                assertEquals(1, candidates.size)
                assertEquals(100L, candidates.single().streamType)
                assertEquals(AudioCodec.PCM, candidates.single().codec)

                val audio = client.runAudioStream(ByteArray(32) { 1 }, candidates.single())
                assertNotNull(audio)
                assertEquals(receiver.audioDataPort, audio!!.dataPort)
                receiver.assertNoBufferedStreamType()
            } finally {
                client.close()
            }
        }
    }

    /** 显式空清单：只推视频且不建立音频流；之后用户动态补启仍可回到 type-100 基线。 */
    @Test
    fun explicitlyEmptyAudioCapabilityStaysVideoOnlyUntilDynamicEnable() {
        receiver(AudioCapabilitySample.EXPLICITLY_EMPTY).use { receiver ->
            val client = clientFor(receiver, ReceiverProfile.Signals(manufacturer = "Volkswagen", model = "VW4131"))
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()
                assertNotNull(setup)
                val initialSetup = receiver.receivedRequests.first { it.method == "SETUP" && it.path.endsWith("/setup") }
                assertFalse(featuresOf(initialSetup.body).contains("mainBuffered"))
                assertTrue("显式空清单必须仅推视频", client.audioCandidates().isEmpty())

                assertTrue(client.record())
                assertNotNull(client.runScreenStream(null, setup!!.displayUuid))
                assertFalse("仅视频轮不得打开音频流", receiver.receivedRequests.any { it.isAudioStreamSetup() })

                // 动态补启：用户打开「音频格式未声明时仍尝试」时仍可走 type-100 基线，
                // 与 mainBuffered 提议无关。
                val baseline = client.audioCandidates(allowBaseline = true)
                assertEquals(100L, baseline.single().streamType)
                val audio = client.runAudioStream(ByteArray(32) { 2 }, baseline.single())
                assertNotNull(audio)
                assertEquals(receiver.audioDataPort, audio!!.dataPort)
                receiver.assertNoBufferedStreamType()
            } finally {
                client.close()
            }
        }
    }

    private fun featuresOf(body: ByteArray): List<String> {
        val root = BinaryPlist.parse(body) as Map<*, *>
        return (root["features"] as? List<*>).orEmpty().map { it.toString() }
    }

    private fun VirtualAirPlayRtspReceiver.RtspRequest.isAudioStreamSetup(): Boolean {
        if (method != "SETUP") return false
        val root = runCatching { BinaryPlist.parse(body) as? Map<*, *> }.getOrNull() ?: return false
        val streams = root["streams"] as? List<*> ?: return false
        val type = ((streams.firstOrNull() as? Map<*, *>)?.get("type") as? Number)?.toLong() ?: return false
        return type == 100L || type == 102L
    }

    private fun VirtualAirPlayRtspReceiver.assertNoBufferedStreamType() {
        val types =
            receivedRequests
                .filter { it.method == "SETUP" }
                .flatMap { request ->
                    val root = runCatching { BinaryPlist.parse(request.body) as? Map<*, *> }.getOrNull()
                    ((root?.get("streams") as? List<*>).orEmpty())
                        .mapNotNull { ((it as? Map<*, *>)?.get("type") as? Number)?.toLong() }
                }
        assertFalse("线上不得出现 type-103 mainBuffered 流 SETUP：$types", types.contains(103L))
    }

    private companion object {
        const val DISPLAY_UUID = "main-display-uuid"
    }
}
