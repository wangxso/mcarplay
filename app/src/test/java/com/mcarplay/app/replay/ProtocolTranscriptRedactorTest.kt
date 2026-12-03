package com.mcarplay.app.replay

import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkPacket
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.asString
import com.mcarplay.app.iap2.asU16List
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTranscriptRedactorTest {
    @Test
    fun jsonlRoundTripIsDeterministicAndLossless() {
        val original =
            ProtocolTranscript(
                scenario = "syn_truth_table",
                transport = "iap2-rfcomm",
                meta = linkedMapOf("role" to "responder", "carModel" to "TestCar"),
                entries =
                    listOf(
                        ProtocolTranscript.Entry(
                            tMs = 0L,
                            dir = ProtocolTranscript.Direction.RX,
                            layer = ProtocolTranscript.Layer.IAP2_LINK,
                            kind = "SYN",
                            fields = linkedMapOf("seq" to 161, "maxOutgoing" to 4),
                            payloadHex = "ff5a001480a10000",
                        ),
                        ProtocolTranscript.Entry(
                            tMs = 5L,
                            dir = ProtocolTranscript.Direction.EVENT,
                            layer = ProtocolTranscript.Layer.IAP2_LINK,
                            kind = "STATE",
                            fields = linkedMapOf("state" to "NORMAL"),
                        ),
                    ),
            )

        val jsonl = original.toJsonl()
        val parsed = ProtocolTranscript.fromJsonl(jsonl)
        assertEquals(original, parsed)
        assertEquals(jsonl, parsed.toJsonl())
    }

    @Test
    fun redacts5703InsideValidLinkFrameWhilePreservingChecksumsAndChannel() {
        val rawSsid = "MySecretCarWifi-5G"
        val rawPsk = "SuperSecretPass99"
        val csm =
            Iap2Csm.encode(
                Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION,
                Iap2Csm.string(1, rawSsid) +
                    Iap2Csm.string(2, rawPsk) +
                    Iap2Csm.u8(3, 2) +
                    Iap2Csm.u8(4, 149),
            )
        val linkPacket =
            Iap2LinkPacket.encode(
                Iap2LinkPacket.LinkPacket(
                    control = Iap2LinkPacket.CTRL_ACK,
                    seq = 42,
                    ack = 99,
                    sessionId = 10,
                    payload = csm,
                ),
            )
        val transcript =
            ProtocolTranscript(
                scenario = "wifi_config",
                transport = "iap2-rfcomm",
                meta = mapOf("ssid" to rawSsid, "passphrase" to rawPsk),
                entries =
                    listOf(
                        ProtocolTranscript.Entry(
                            tMs = 120L,
                            dir = ProtocolTranscript.Direction.RX,
                            layer = ProtocolTranscript.Layer.IAP2_LINK,
                            kind = "DATA",
                            fields = mapOf("ssid" to rawSsid, "passphrase" to rawPsk, "channel" to 149),
                            payloadHex = linkPacket.toHexString(),
                        ),
                    ),
            )

        val redacted = ProtocolTranscriptRedactor().redact(transcript)
        val jsonl = redacted.toJsonl()
        assertTrue(redacted.redacted)
        assertFalse(jsonl.contains(rawSsid))
        assertFalse(jsonl.contains(rawPsk))
        assertFalse(jsonl.contains(rawSsid.encodeToByteArray().toHexString()))
        assertFalse(jsonl.contains(rawPsk.encodeToByteArray().toHexString()))

        val redactedFrameBytes =
            redacted.entries
                .single()
                .payloadHex!!
                .hexToBytes()
        val decoded = Iap2LinkPacket.decode(redactedFrameBytes)!!
        assertEquals(42, decoded.seq)
        assertEquals(99, decoded.ack)
        assertEquals(10, decoded.sessionId)
        val parsedCsm = Iap2Csm.Parser().offer(decoded.payload).single()
        assertEquals(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION, parsedCsm.messageId)
        val params = Iap2Csm.parseParams(parsedCsm.body).associateBy { it.id }
        assertEquals("CarPlay-SSID-1", params[1]?.asString())
        assertEquals("redacted-psk", params[2]?.asString())
        assertEquals(
            2,
            params[3]
                ?.value
                ?.single()
                ?.toInt()
                ?.and(0xFF),
        )
        assertEquals(
            149,
            params[4]
                ?.value
                ?.single()
                ?.toInt()
                ?.and(0xFF),
        )
    }

    @Test
    fun redacts4301NestedCredentialsIpsPublicKeyAndDeviceId() {
        val rawSsid = "BmwCarPlayAP"
        val rawPsk = "BmwPassphrase123"
        val rawIp4 = "192.168.43.1"
        val rawIp6 = "fe80::1234:5678:9abc:def0"
        val rawDevId = "AA:BB:CC:DD:EE:FF"
        val rawPubKey = "deadbeefcafebabe0123456789abcdef"
        val wirelessGroup =
            Iap2Csm.group(
                1,
                Iap2Csm.string(0, rawSsid),
                Iap2Csm.string(1, rawPsk),
                Iap2Csm.u8(2, 36),
                Iap2Csm.string(3, rawIp4),
                Iap2Csm.string(3, rawIp6),
                Iap2Csm.u8(4, 2),
            )
        val csm =
            Iap2Csm.encode(
                Iap2MessageIds.CARPLAY_START_SESSION,
                wirelessGroup +
                    Iap2Csm.u32(2, 7000L) +
                    Iap2Csm.string(3, rawDevId) +
                    Iap2Csm.string(4, rawPubKey) +
                    Iap2Csm.string(5, "480.7.4"),
            )
        val transcript =
            ProtocolTranscript(
                scenario = "start_session",
                transport = "iap2-rfcomm",
                entries =
                    listOf(
                        ProtocolTranscript.Entry(
                            tMs = 50L,
                            dir = ProtocolTranscript.Direction.RX,
                            layer = ProtocolTranscript.Layer.IAP2_CSM,
                            kind = "0x4301",
                            payloadHex = csm.toHexString(),
                        ),
                    ),
            )

        val redacted = ProtocolTranscriptRedactor().redact(transcript)
        val jsonl = redacted.toJsonl()
        listOf(rawSsid, rawPsk, rawIp4, rawIp6, rawDevId, rawPubKey).forEach { secret ->
            assertFalse("Secret leaked: $secret", jsonl.contains(secret))
            assertFalse("Secret hex leaked: $secret", jsonl.contains(secret.encodeToByteArray().toHexString()))
        }
        assertTrue(jsonl.contains("480.7.4".encodeToByteArray().toHexString()))

        val frame =
            Iap2Csm
                .Parser()
                .offer(
                    redacted.entries
                        .single()
                        .payloadHex!!
                        .hexToBytes(),
                ).single()
        val params = Iap2Csm.parseParams(frame.body).associateBy { it.id }
        assertEquals("480.7.4", params[5]?.asString())
        assertEquals("02:00:00:00:00:01", params[3]?.asString())
        val sub = Iap2Csm.parseParams(params[1]!!.value)
        assertEquals("CarPlay-SSID-1", sub[0].asString())
        assertEquals("redacted-psk", sub[1].asString())
        assertEquals(36, sub[2].value.single().toInt() and 0xFF)
        assertEquals("192.0.2.1", sub[3].asString())
        assertEquals("fe80::1", sub[4].asString())
        assertEquals(2, sub[5].value.single().toInt() and 0xFF)
    }

    @Test
    fun redacts1D01SerialAndPreservesCapabilitiesAndMfiLengths() {
        val rawSerial = "SN-9988776655"
        val rawName = "OwnerVehicleBT"
        val ident =
            Iap2Csm.encode(
                Iap2MessageIds.IDENTIFICATION_INFORMATION,
                Iap2Csm.string(0, rawName) +
                    Iap2Csm.string(1, "MIB3") +
                    Iap2Csm.string(2, "Harman") +
                    Iap2Csm.string(3, rawSerial) +
                    Iap2Csm.string(4, "FW-3315") +
                    Iap2Csm.u16List(6, intArrayOf(0x5703, 0xEA03)) +
                    Iap2Csm.u16List(7, intArrayOf(0x5702, 0x4300)) +
                    Iap2Csm.param(17, Iap2Csm.string(2, "11:22:33:44:55:66")),
            )
        val mfiChallenge = ByteArray(20) { (0x10 + it).toByte() }
        val challengeFrame = Iap2Csm.encode(Iap2MessageIds.MFI_REQUEST_CHALLENGE, Iap2Csm.param(0, mfiChallenge))
        val transportFrame = Iap2Csm.encode(Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER, Iap2Csm.string(0, "66:55:44:33:22:11"))
        val deviceNameFrame = Iap2Csm.encode(Iap2MessageIds.DEVICE_INFORMATION_UPDATE, Iap2Csm.string(0, "Alice's Xiaomi 15"))

        val transcript =
            ProtocolTranscript(
                scenario = "ident_mfi",
                transport = "iap2-rfcomm",
                entries =
                    listOf(
                        ProtocolTranscript.Entry(
                            1,
                            ProtocolTranscript.Direction.RX,
                            ProtocolTranscript.Layer.IAP2_CSM,
                            "0x1D01",
                            payloadHex = ident.toHexString(),
                        ),
                        ProtocolTranscript.Entry(
                            2,
                            ProtocolTranscript.Direction.TX,
                            ProtocolTranscript.Layer.IAP2_CSM,
                            "0xAA02",
                            payloadHex = challengeFrame.toHexString(),
                        ),
                        ProtocolTranscript.Entry(
                            3,
                            ProtocolTranscript.Direction.TX,
                            ProtocolTranscript.Layer.IAP2_CSM,
                            "0x4E0E",
                            payloadHex = transportFrame.toHexString(),
                        ),
                        ProtocolTranscript.Entry(
                            4,
                            ProtocolTranscript.Direction.TX,
                            ProtocolTranscript.Layer.IAP2_CSM,
                            "0x4E09",
                            payloadHex = deviceNameFrame.toHexString(),
                        ),
                    ),
            )

        val redacted = ProtocolTranscriptRedactor(knownNames = listOf(rawName)).redact(transcript)
        val jsonl = redacted.toJsonl()
        listOf(rawSerial, rawName, "11:22:33:44:55:66", "66:55:44:33:22:11", "Alice's Xiaomi 15", mfiChallenge.toHexString()).forEach {
            assertFalse("Sensitive material leaked: $it", jsonl.contains(it))
        }

        val identFrame = Iap2Csm.Parser().offer(redacted.entries[0].payloadHex!!.hexToBytes()).single()
        val identParams = Iap2Csm.parseParams(identFrame.body).associateBy { it.id }
        assertEquals("MIB3", identParams[1]?.asString())
        assertEquals("Harman", identParams[2]?.asString())
        assertEquals("SERIAL-1", identParams[3]?.asString())
        assertEquals("FW-3315", identParams[4]?.asString())
        assertEquals(listOf(0x5703, 0xEA03), identParams[6]?.asU16List())
        assertEquals(listOf(0x5702, 0x4300), identParams[7]?.asU16List())

        val challengeOut = Iap2Csm.Parser().offer(redacted.entries[1].payloadHex!!.hexToBytes()).single()
        val challengeParam = Iap2Csm.parseParams(challengeOut.body).single()
        assertEquals(20, challengeParam.value.size)

        val phoneOut = Iap2Csm.Parser().offer(redacted.entries[3].payloadHex!!.hexToBytes()).single()
        assertEquals(
            "Phone-1",
            Iap2Csm
                .parseParams(phoneOut.body)
                .single()
                .asString(),
        )
    }

    @Test
    fun redactsAirPlayRtspPayloadsAndMeta() {
        val transcript =
            ProtocolTranscript(
                scenario = "rtsp_setup",
                transport = "airplay-tcp",
                meta = mapOf("host" to "192.168.50.2", "deviceId" to "AA:BB:CC:DD:EE:FF"),
                entries =
                    listOf(
                        ProtocolTranscript.Entry(
                            tMs = 10L,
                            dir = ProtocolTranscript.Direction.TX,
                            layer = ProtocolTranscript.Layer.AIRPLAY_RTSP,
                            kind = "SETUP",
                            fields = mapOf("url" to "rtsp://192.168.50.2/12345", "token" to "secret-jwt"),
                            payloadHex =
                                "SETUP rtsp://192.168.50.2/12345 RTSP/1.0\r\nAuthorization: Bearer top-secret-token\r\n"
                                    .encodeToByteArray()
                                    .toHexString(),
                        ),
                    ),
            )
        val redacted = ProtocolTranscriptRedactor().redact(transcript)
        val jsonl = redacted.toJsonl()
        assertFalse(jsonl.contains("192.168.50.2"))
        assertFalse(jsonl.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(jsonl.contains("secret-jwt"))
        assertFalse(jsonl.contains("top-secret-token"))
        val rtspText =
            redacted.entries
                .single()
                .payloadHex!!
                .hexToBytes()
                .decodeToString()
        assertFalse(rtspText.contains("192.168.50.2"))
        assertFalse(rtspText.contains("top-secret-token"))
    }

    @Test
    fun redactsAirPlayBinaryPlistBodyAndUpdatesContentLength() {
        val rawBody =
            BinaryPlist.encode(
                mapOf(
                    "deviceID" to "AA:BB:CC:DD:EE:FF",
                    "name" to "Owner's Audi",
                    "model" to "Audi_MMI",
                    "ssid" to "SecretCarAP",
                    "passphrase" to "SecretCarPass",
                    "displays" to
                        listOf(
                            mapOf(
                                "uuid" to "deadbeef-1111-2222-3333-444455556666",
                                "widthPixels" to 1920L,
                                "heightPixels" to 720L,
                            ),
                        ),
                ),
            )
        val rawWire =
            (
                "RTSP/1.0 200 OK\r\nCSeq: 2\r\nContent-Type: application/x-apple-binary-plist\r\n" +
                    "Content-Length: ${rawBody.size}\r\n\r\n"
            ).encodeToByteArray() + rawBody
        val transcript =
            ProtocolTranscript(
                scenario = "rtsp_bplist_redaction",
                transport = "airplay-tcp",
                entries =
                    listOf(
                        ProtocolTranscript.Entry(
                            tMs = 20L,
                            dir = ProtocolTranscript.Direction.TX,
                            layer = ProtocolTranscript.Layer.AIRPLAY_RTSP,
                            kind = "RTSP_RESPONSE",
                            payloadHex = rawWire.toHexString(),
                        ),
                    ),
            )

        val redacted = ProtocolTranscriptRedactor(knownNames = listOf("Owner's Audi")).redact(transcript)
        val jsonl = redacted.toJsonl()
        listOf(
            "AA:BB:CC:DD:EE:FF",
            "Owner's Audi",
            "SecretCarAP",
            "SecretCarPass",
            "deadbeef-1111-2222-3333-444455556666",
        ).forEach { secret ->
            assertFalse("Sensitive material leaked: $secret", jsonl.contains(secret))
            assertFalse("Sensitive hex leaked: $secret", jsonl.contains(secret.encodeToByteArray().toHexString()))
        }

        val wire =
            redacted.entries
                .single()
                .payloadHex!!
                .hexToBytes()
        val sep = "\r\n\r\n".encodeToByteArray()
        var delim = -1
        for (i in 0..wire.size - sep.size) {
            if (wire.copyOfRange(i, i + sep.size).contentEquals(sep)) {
                delim = i
                break
            }
        }
        assertTrue(delim >= 0)
        val head = wire.copyOfRange(0, delim).decodeToString()
        val body = wire.copyOfRange(delim + 4, wire.size)
        val advertisedLen =
            Regex("(?im)^Content-Length:\\s*(\\d+)")
                .find(head)
                ?.groupValues
                ?.get(1)
                ?.toInt()
        assertEquals(body.size, advertisedLen)

        val decoded = BinaryPlist.parse(body) as Map<*, *>
        assertEquals("02:00:00:00:00:01", decoded["deviceID"])
        assertEquals("Audi_MMI", decoded["model"])
        assertEquals("CarPlay-SSID-1", decoded["ssid"])
        assertEquals("<redacted>", decoded["passphrase"])
        val disp = (decoded["displays"] as List<*>).single() as Map<*, *>
        assertEquals("02000000-0000-4000-8000-000000000001", disp["uuid"])
        assertEquals(1920L, disp["widthPixels"])
        assertEquals(720L, disp["heightPixels"])
    }

    @Test
    fun redactsBinaryDisplayUuidConsistentlyWithStringSetupUuid() {
        val rawBinaryUuid = ByteArray(16) { it.toByte() }
        val rawUuidString = "00010203-0405-0607-0809-0a0b0c0d0e0f"
        val infoBody =
            BinaryPlist.encode(
                mapOf(
                    "displays" to
                        listOf(
                            mapOf(
                                "uuid" to rawBinaryUuid,
                                "widthPixels" to 1920L,
                                "heightPixels" to 1278L,
                            ),
                        ),
                    "displayPanels" to
                        listOf(
                            mapOf(
                                "widthPixels" to 1920L,
                                "heightPixels" to 1728L,
                                "initialVideoStreams" to listOf(mapOf("uuid" to rawBinaryUuid)),
                            ),
                        ),
                ),
            )
        val setupBody =
            BinaryPlist.encode(
                mapOf(
                    "streams" to
                        listOf(
                            mapOf(
                                "type" to 110L,
                                "uuid" to rawUuidString,
                            ),
                        ),
                ),
            )
        val infoWire =
            (
                "RTSP/1.0 200 OK\r\nCSeq: 2\r\nContent-Type: application/x-apple-binary-plist\r\n" +
                    "Content-Length: ${infoBody.size}\r\n\r\n"
            ).encodeToByteArray() + infoBody
        val setupWire =
            (
                "SETUP rtsp://127.0.0.1/ RTSP/1.0\r\nCSeq: 4\r\nContent-Type: application/x-apple-binary-plist\r\n" +
                    "Content-Length: ${setupBody.size}\r\n\r\n"
            ).encodeToByteArray() + setupBody

        val transcript =
            ProtocolTranscript(
                scenario = "binary_uuid_consistency",
                transport = "airplay-tcp",
                entries =
                    listOf(
                        ProtocolTranscript.Entry(
                            tMs = 10L,
                            dir = ProtocolTranscript.Direction.TX,
                            layer = ProtocolTranscript.Layer.AIRPLAY_RTSP,
                            kind = "RTSP_RESPONSE",
                            payloadHex = infoWire.toHexString(),
                        ),
                        ProtocolTranscript.Entry(
                            tMs = 20L,
                            dir = ProtocolTranscript.Direction.RX,
                            layer = ProtocolTranscript.Layer.AIRPLAY_RTSP,
                            kind = "RTSP_REQUEST",
                            payloadHex = setupWire.toHexString(),
                        ),
                    ),
            )

        val redacted = ProtocolTranscriptRedactor().redact(transcript)
        val jsonl = redacted.toJsonl()
        assertFalse(jsonl.contains(rawUuidString))
        assertFalse(jsonl.contains(rawBinaryUuid.toHexString()))
        assertFalse(jsonl.contains(rawUuidString.encodeToByteArray().toHexString()))

        fun extractBody(entry: ProtocolTranscript.Entry): Map<*, *> {
            val wire = entry.payloadHex!!.hexToBytes()
            val sep = "\r\n\r\n".encodeToByteArray()
            var delim = -1
            for (i in 0..wire.size - sep.size) {
                if (wire.copyOfRange(i, i + sep.size).contentEquals(sep)) {
                    delim = i
                    break
                }
            }
            assertTrue(delim >= 0)
            val head = wire.copyOfRange(0, delim).decodeToString()
            val body = wire.copyOfRange(delim + 4, wire.size)
            val len =
                Regex("(?im)^Content-Length:\\s*(\\d+)")
                    .find(head)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt()
            assertEquals(body.size, len)
            return BinaryPlist.parse(body) as Map<*, *>
        }

        val redactedInfo = extractBody(redacted.entries[0])
        val redactedSetup = extractBody(redacted.entries[1])
        val dispUuid = ((redactedInfo["displays"] as List<*>).single() as Map<*, *>)["uuid"] as ByteArray
        val firstPanel = (redactedInfo["displayPanels"] as List<*>).single() as Map<*, *>
        val firstPanelStream = (firstPanel["initialVideoStreams"] as List<*>).single() as Map<*, *>
        val panelUuid = firstPanelStream["uuid"] as ByteArray
        assertEquals(16, dispUuid.size)
        assertFalse(rawBinaryUuid.contentEquals(dispUuid))
        assertTrue(dispUuid.contentEquals(panelUuid))

        val formattedHex = dispUuid.joinToString("") { "%02x".format(it) }
        val formattedUuid =
            "${formattedHex.substring(0, 8)}-${formattedHex.substring(8, 12)}-${formattedHex.substring(12, 16)}-" +
                "${formattedHex.substring(16, 20)}-${formattedHex.substring(20)}"
        val setupUuid = ((redactedSetup["streams"] as List<*>).single() as Map<*, *>)["uuid"] as String
        assertEquals("02000000-0000-4000-8000-000000000001", formattedUuid)
        assertEquals(formattedUuid, setupUuid)
    }
}
