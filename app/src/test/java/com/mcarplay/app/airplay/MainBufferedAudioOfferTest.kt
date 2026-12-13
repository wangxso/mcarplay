package com.mcarplay.app.airplay

import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3-4A：`mainBuffered` 提议必须由发送端实现门控。
 *
 * 本端只有 UDP type 100（MainAudio/PCM）与 type 102（MainHighAudio/AAC-LC）实时音频，
 * 没有 type 103 缓冲音频发送器。策略层可继续表达接收端意图，但实际会话 SETUP 不能
 * 声明未实现的通道；撤回该提议不得影响 type 100/102 候选、仅视频回退或动态补启。
 */
class MainBufferedAudioOfferTest {
    private val unknown = ReceiverProfile.Signals()
    private val chery = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo")
    private val volkswagen = ReceiverProfile.Signals(manufacturer = "Volkswagen", model = "VW4131", srcvers = "320.17.7")
    private val winPlay =
        ReceiverProfile.Signals(
            name = "WinPlay",
            model = "WinPlay",
            manufacturer = "Roylyl",
            firmwareVersion = "1.2.4",
        )
    private val mib3 =
        ReceiverProfile.Signals(
            model = "AUDI 5163",
            manufacturer = "DELPHI",
            sendIds = setOf(0x4301, 0xea03),
            receiveIds = setOf(0x5703, 0x4e09, 0x4e0b, 0x4e0d, 0x4e0e),
        )

    private fun client() =
        AirPlayClient(
            Iap2SenderSession.CarPlayEndpoint(
                ssid = "DESKTOP-43KNTO6",
                passphrase = "secret",
                channel = 0,
                securityType = 2,
                airPlayPort = 17000,
                deviceIdentifier = null,
                publicKey = null,
                sourceVersion = null,
                ipAddresses = listOf("192.168.137.1"),
            ),
            log = {},
        )

    /**
     * G0 能力事实：门控与接收端身份无关。未知、其他品牌和已登记画像都保留各自的策略值，
     * 但实际提议一律被发送端实现能力撤回；手动奔驰的 false 也继续生效。
     */
    @Test
    fun senderImplementationGatesTheOfferForEveryReceiverIdentity() {
        assertFalse(
            "本端没有 type-103 发送器，能力事实必须为 false",
            ReceiverCompatibility.SENDER_IMPLEMENTS_BUFFERED_AUDIO,
        )
        val automaticSignals = listOf(unknown, chery, volkswagen, winPlay, mib3)
        automaticSignals.forEach { signals ->
            val policy = ReceiverCompatibility.resolve(signals, preset = VehiclePreset.AUTO)
            assertTrue(
                "${signals.manufacturer}/${signals.model} 的策略意图保持原值",
                policy.offerMainBufferedAudio,
            )
            assertFalse(
                "${signals.manufacturer}/${signals.model} 不得在 SETUP 提议未实现的 type-103",
                effectiveMainBufferedAudioOffer(policy),
            )
        }
        // 手动奔驰继续撤回意图，结果同为不提议。
        val mercedes = ReceiverCompatibility.resolve(unknown, preset = VehiclePreset.MERCEDES_MB_E)
        assertFalse(mercedes.offerMainBufferedAudio)
        assertFalse(effectiveMainBufferedAudioOffer(mercedes))
    }

    @Test
    fun setupBodyOmitsBufferedAudioButKeepsEveryOtherCapability() {
        val policy = ReceiverCompatibility.resolve(chery, preset = VehiclePreset.AUTO)
        val gated =
            BinaryPlist.parse(
                client().buildSessionSetupBody(
                    "10:C1:97:1A:C7:44",
                    35449,
                    includeMainBuffered = effectiveMainBufferedAudioOffer(policy),
                ),
            ) as Map<*, *>
        val features = gated["features"] as List<*>
        assertFalse("撤回未实现能力后不得出现 mainBuffered", features.contains("mainBuffered"))
        assertFalse("HEVC 也保持未实现状态", features.contains("hevc"))
        listOf("uiContext", "viewAreas", "cornerMasks", "focusTransfer", "h.264Level5.1", "videoPlayback", "iAPChannel")
            .forEach { capability ->
                assertTrue("撤回 mainBuffered 不得误删 $capability", features.contains(capability))
            }

        // 回滚/实验缝：显式打开仍能构造历史能力集，门控只发生在会话决定处。
        val restored =
            BinaryPlist.parse(
                client().buildSessionSetupBody(
                    "10:C1:97:1A:C7:44",
                    35449,
                    includeMainBuffered = true,
                ),
            ) as Map<*, *>
        assertTrue((restored["features"] as List<*>).contains("mainBuffered"))
    }

    /** 有声：type 102 AAC-LC 与 type 100 PCM 候选不受 mainBuffered 提议撤回影响。 */
    @Test
    fun type100AndType102AudioCandidatesAreIndependentOfTheBufferedOffer() {
        val client = client()
        client.publishNegotiatedInfo(
            mapOf(
                "audioFormats" to
                    listOf(
                        mapOf("type" to 102, "audioType" to "media", "audioOutputFormats" to (1L shl 23)),
                        mapOf("type" to 100, "audioType" to "media", "audioOutputFormats" to (1L shl 15)),
                    ),
            ),
        )
        val candidates = client.audioCandidates()
        assertTrue("必须保留 type=102 AAC-LC 媒体通路", candidates.any { it.streamType == 102L && it.codec == AudioCodec.AAC_LC })
        assertTrue("必须保留 type=100 PCM 媒体通路", candidates.any { it.streamType == 100L && it.codec == AudioCodec.PCM })
        assertFalse("候选不包含 type-103", candidates.any { it.streamType == 103L })
        // 动态补启读取同一候选入口：会话中途再次读取不会因为 SETUP 未提议 mainBuffered 而变空。
        assertEquals(candidates, client.audioCandidates())
    }

    /** 仅视频：接收端显式声明空 audioFormats 时保持只推视频，不退回未声明的 PCM 媒体档。 */
    @Test
    fun explicitlyEmptyAudioFormatsKeepTheSessionVideoOnly() {
        val client = client()
        client.publishNegotiatedInfo(mapOf("audioFormats" to emptyList<Any>()))
        assertTrue("显式空清单不得强塞音频", client.audioCandidates().isEmpty())
        assertFalse(effectiveMainBufferedAudioOffer(ReceiverCompatibility.resolve(unknown, preset = VehiclePreset.AUTO)))
    }

    /** 能力缺席：未声明 audioFormats 时仍按协议基线探测 type-100 PCM，而不是被 mainBuffered 撤回连带禁用。 */
    @Test
    fun absentAudioFormatsStillUseTheType100ProtocolBaseline() {
        val client = client()
        client.publishNegotiatedInfo(mapOf("display" to "only"))
        val candidates = client.audioCandidates()
        assertEquals(1, candidates.size)
        assertEquals(100L, candidates.single().streamType)
        assertEquals(AudioCodec.PCM, candidates.single().codec)
        assertEquals(48_000, candidates.single().sampleRate)
    }
}
