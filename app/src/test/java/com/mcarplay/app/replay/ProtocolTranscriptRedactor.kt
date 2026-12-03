package com.mcarplay.app.replay

import com.mcarplay.app.airplay.BinaryPlist
import com.mcarplay.app.diagnostics.DiagnosticRedactor
import com.mcarplay.app.iap2.Iap2Csm
import com.mcarplay.app.iap2.Iap2LinkPacket
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.asString
import java.io.ByteArrayOutputStream

/**
 * Redacts PII and credentials from a [ProtocolTranscript] while keeping binary iAP2
 * framing, checksums, message structure, negotiated SYN values, capability lists, and
 * MFi challenge/signature byte lengths intact so the output remains directly replayable.
 */
class ProtocolTranscriptRedactor(
    knownNames: List<String> = emptyList(),
) {
    private data class UuidAlias(
        val bytes: ByteArray,
        val text: String,
    )

    private val textRedactor = DiagnosticRedactor(knownNames)
    private val ssids = LinkedHashMap<String, String>()
    private val macs = LinkedHashMap<String, String>()
    private val ipv4s = LinkedHashMap<String, String>()
    private val ipv6s = LinkedHashMap<String, String>()
    private val serials = LinkedHashMap<String, String>()
    private val displayUuids = LinkedHashMap<String, UuidAlias>()

    fun redact(transcript: ProtocolTranscript): ProtocolTranscript =
        transcript.copy(
            scenario = textRedactor.redact(transcript.scenario),
            meta = transcript.meta.mapValues { (key, value) -> redactFieldValue(key, value) as String },
            entries = transcript.entries.map(::redactEntry),
            redacted = true,
        )

    private fun redactEntry(entry: ProtocolTranscript.Entry): ProtocolTranscript.Entry {
        val redactedFields = entry.fields.mapValues { (key, value) -> redactFieldValue(key, value) }
        val redactedHex =
            entry.payloadHex?.let { hex ->
                val raw = hex.hexToBytes()
                val scrubbed =
                    when (entry.layer) {
                        ProtocolTranscript.Layer.IAP2_LINK -> redactLinkBytes(raw)
                        ProtocolTranscript.Layer.IAP2_CSM -> redactCsmBytes(raw)
                        ProtocolTranscript.Layer.AIRPLAY_RTSP -> redactAirPlayRtspBytes(raw)
                    }
                scrubbed.toHexString()
            }
        return entry.copy(fields = redactedFields, payloadHex = redactedHex)
    }

    private fun redactFieldValue(
        key: String,
        value: Any,
    ): Any =
        when (value) {
            is String -> redactKeyedString(key, value)
            is Map<*, *> ->
                value.entries.associate { (k, v) ->
                    val keyStr = k.toString()
                    keyStr to (v?.let { redactFieldValue(keyStr, it) } ?: "")
                }
            is List<*> -> value.map { item -> item?.let { redactFieldValue(key, it) } ?: "" }
            else -> value
        }

    private fun redactKeyedString(
        key: String,
        value: String,
    ): String {
        val lowerKey = key.lowercase()
        return when {
            lowerKey in SECRET_KEYS -> "<redacted>"
            lowerKey == "ssid" && value.isNotEmpty() -> aliasSsid(value)
            lowerKey in MAC_KEYS && MAC_REGEX.matches(value.trim()) -> aliasMac(value.trim())
            lowerKey in IP_KEYS && IPV4_REGEX.matches(value.trim()) -> aliasIpv4(value.trim())
            lowerKey in IP_KEYS && value.contains(':') -> aliasIpv6(value.trim())
            lowerKey in SERIAL_KEYS && value.isNotEmpty() -> aliasSerial(value)
            else -> textRedactor.redact(value)
        }
    }

    private fun redactAirPlayRtspBytes(raw: ByteArray): ByteArray {
        val splitIndex = indexOfHeaderEnd(raw)
        if (splitIndex < 0) return redactCrLfLines(raw.decodeToString()).encodeToByteArray()

        val headText = raw.copyOfRange(0, splitIndex).decodeToString()
        val bodyBytes = raw.copyOfRange(splitIndex + 4, raw.size)
        val redactedHead = redactCrLfLines(headText)
        val redactedBody = redactAirPlayBody(bodyBytes)
        val updatedHead =
            if (CONTENT_LENGTH_REGEX.containsMatchIn(redactedHead)) {
                CONTENT_LENGTH_REGEX.replace(redactedHead, "$1${redactedBody.size}")
            } else {
                redactedHead
            }
        return (updatedHead + "\r\n\r\n").encodeToByteArray() + redactedBody
    }

    private fun redactCrLfLines(text: String): String =
        text.split("\r\n").joinToString("\r\n") { line ->
            textRedactor.redact(line)
        }

    private fun redactAirPlayBody(body: ByteArray): ByteArray {
        if (body.isEmpty()) return body
        if (isBinaryPlist(body)) {
            val parsed = runCatching { BinaryPlist.parse(body) }.getOrNull()
            if (parsed != null) {
                val redactedValue = redactPlistValue(key = null, value = parsed)
                val encoded = runCatching { BinaryPlist.encode(redactedValue) }.getOrNull()
                if (encoded != null) return encoded
            }
            return ByteArray(body.size) { 0x5A }
        }
        return if (isPrintableUtf8(body)) {
            textRedactor.redact(body.decodeToString()).encodeToByteArray()
        } else {
            ByteArray(body.size) { 0x5A }
        }
    }

    private fun redactPlistValue(
        key: String?,
        value: Any?,
    ): Any? =
        when (value) {
            is Map<*, *> -> {
                val out = LinkedHashMap<String, Any?>(value.size)
                value.forEach { (k, v) ->
                    val keyStr = k?.toString() ?: return@forEach
                    out[keyStr] = redactPlistValue(keyStr, v)
                }
                out
            }
            is List<*> -> value.map { item -> redactPlistValue(key, item) }
            is String -> redactPlistString(key, value)
            is ByteArray -> redactPlistBytes(key, value)
            else -> value
        }

    private fun redactPlistString(
        key: String?,
        value: String,
    ): String {
        val lower = key?.lowercase().orEmpty()
        return when {
            lower in SECRET_KEYS && value.isNotEmpty() -> "<redacted>"
            lower == "ssid" && value.isNotEmpty() -> aliasSsid(value)
            lower in MAC_KEYS && (MAC_REGEX.matches(value.trim()) || lower in IDENT_KEYS) && value.isNotEmpty() ->
                aliasMac(value.trim())
            lower in IP_KEYS && IPV4_REGEX.matches(value.trim()) -> aliasIpv4(value.trim())
            lower in IP_KEYS && value.contains(':') -> aliasIpv6(value.trim())
            lower in SERIAL_KEYS && value.isNotEmpty() -> aliasSerial(value)
            lower == "name" && value.isNotEmpty() -> aliasHeadUnitName(value)
            lower in UUID_KEYS && value.isNotEmpty() -> aliasDisplayUuid(value).text
            else -> textRedactor.redact(value)
        }
    }

    private fun redactPlistBytes(
        key: String?,
        value: ByteArray,
    ): ByteArray {
        val lower = key?.lowercase().orEmpty()
        return when {
            lower in SECRET_KEYS -> ByteArray(value.size) { 0x5A }
            lower in MAC_KEYS && value.size == 6 -> syntheticMacBytes()
            lower in UUID_KEYS && value.isNotEmpty() -> aliasDisplayUuid(value).bytes.copyOf()
            else -> value
        }
    }

    private fun indexOfHeaderEnd(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    private fun isBinaryPlist(bytes: ByteArray): Boolean = bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(BPLIST_MAGIC)

    private fun isPrintableUtf8(bytes: ByteArray): Boolean =
        bytes.all { b ->
            val v = b.toInt() and 0xFF
            v == 0x09 || v == 0x0A || v == 0x0D || v in 0x20..0x7E || v >= 0x80
        }

    private fun aliasDisplayUuid(rawText: String): UuidAlias =
        displayUuids.getOrPut(rawText.trim().lowercase()) {
            syntheticUuidAlias(byteLength = 16, index = displayUuids.size + 1)
        }

    private fun aliasDisplayUuid(rawBytes: ByteArray): UuidAlias =
        displayUuids.getOrPut(canonicalUuidKey(rawBytes)) {
            syntheticUuidAlias(byteLength = rawBytes.size, index = displayUuids.size + 1)
        }

    private fun syntheticUuidAlias(
        byteLength: Int,
        index: Int,
    ): UuidAlias {
        if (byteLength == 16) {
            val bytes =
                byteArrayOf(
                    0x02,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    0x40,
                    0x00,
                    0x80.toByte(),
                    0x00,
                    0x00,
                    0x00,
                    ((index ushr 24) and 0xFF).toByte(),
                    ((index ushr 16) and 0xFF).toByte(),
                    ((index ushr 8) and 0xFF).toByte(),
                    (index and 0xFF).toByte(),
                )
            return UuidAlias(bytes = bytes, text = canonicalUuidKey(bytes))
        }
        val bytes = ByteArray(byteLength)
        if (byteLength > 0) bytes[byteLength - 1] = (index and 0xFF).toByte()
        if (byteLength > 1) bytes[0] = 0x02
        return UuidAlias(bytes = bytes, text = canonicalUuidKey(bytes))
    }

    private fun canonicalUuidKey(bytes: ByteArray): String {
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return if (bytes.size == 16) {
            "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                "${hex.substring(16, 20)}-${hex.substring(20)}"
        } else {
            hex
        }
    }

    private fun redactLinkBytes(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size)
        var offset = 0
        while (offset < bytes.size) {
            if (offset + 6 <= bytes.size && matchesMarker(bytes, offset)) {
                out.write(bytes, offset, 6)
                offset += 6
                continue
            }
            if (offset + Iap2LinkPacket.HEADER_BYTES <= bytes.size &&
                u8(bytes[offset]) == 0xFF &&
                u8(bytes[offset + 1]) == 0x5A &&
                Iap2LinkPacket.verify(bytes, offset, offset + Iap2LinkPacket.HEADER_BYTES)
            ) {
                val frameLength = ((u8(bytes[offset + 2]) shl 8) or u8(bytes[offset + 3]))
                if (frameLength >= Iap2LinkPacket.HEADER_BYTES && offset + frameLength <= bytes.size) {
                    val control = u8(bytes[offset + 4])
                    val seq = u8(bytes[offset + 5])
                    val ack = u8(bytes[offset + 6])
                    val sessionId = u8(bytes[offset + 7])
                    val hasPayload = frameLength > Iap2LinkPacket.HEADER_BYTES
                    val isDataPayload =
                        hasPayload &&
                            (control and Iap2LinkPacket.CTRL_ACK) != 0 &&
                            (control and Iap2LinkPacket.CTRL_SYN) == 0 &&
                            (control and Iap2LinkPacket.CTRL_EAK) == 0 &&
                            Iap2LinkPacket.verify(bytes, offset + Iap2LinkPacket.HEADER_BYTES, offset + frameLength)
                    if (isDataPayload) {
                        val payload = bytes.copyOfRange(offset + Iap2LinkPacket.HEADER_BYTES, offset + frameLength - 1)
                        val redactedPayload = redactCsmBytes(payload)
                        val reencoded =
                            Iap2LinkPacket.encode(
                                Iap2LinkPacket.LinkPacket(
                                    control = control,
                                    seq = seq,
                                    ack = ack,
                                    sessionId = sessionId,
                                    payload = redactedPayload,
                                ),
                            )
                        out.write(reencoded)
                    } else {
                        out.write(bytes, offset, frameLength)
                    }
                    offset += frameLength
                    continue
                }
            }
            out.write(bytes[offset].toInt())
            offset += 1
        }
        return out.toByteArray()
    }

    private fun redactCsmBytes(bytes: ByteArray): ByteArray {
        val frames = Iap2Csm.Parser().offer(bytes)
        if (frames.isEmpty()) return bytes
        val encodedLen = frames.sumOf { Iap2Csm.HEADER_BYTES + it.body.size }
        if (encodedLen != bytes.size) {
            return bytes
        }
        val out = ByteArrayOutputStream(bytes.size)
        frames.forEach { frame ->
            val redactedBody = redactCsmBody(frame.messageId, frame.body)
            out.write(Iap2Csm.encode(frame.messageId, redactedBody))
        }
        return out.toByteArray()
    }

    private fun redactCsmBody(
        messageId: Int,
        body: ByteArray,
    ): ByteArray {
        val params = Iap2Csm.parseParams(body)
        if (params.isEmpty()) return body
        val out = ByteArrayOutputStream(body.size)
        when (messageId) {
            Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION -> {
                params.forEach { p ->
                    val encoded =
                        when (p.id) {
                            1 -> {
                                val rawSsid = p.asString()
                                if (!rawSsid.isNullOrEmpty()) Iap2Csm.string(1, aliasSsid(rawSsid)) else encodeParam(p)
                            }
                            2 -> {
                                val rawPsk = p.asString()
                                if (!rawPsk.isNullOrEmpty()) Iap2Csm.string(2, "redacted-psk") else encodeParam(p)
                            }
                            else -> encodeParam(p)
                        }
                    out.write(encoded)
                }
            }

            Iap2MessageIds.CARPLAY_START_SESSION -> {
                params.forEach { p ->
                    val encoded =
                        when (p.id) {
                            1 -> Iap2Csm.param(1, redactStartSessionWirelessGroup(p.value))
                            3 -> {
                                val rawId = p.asString()
                                if (rawId != null) Iap2Csm.string(3, aliasMac(rawId)) else encodeParam(p)
                            }
                            4 -> {
                                val rawKey = p.asString()
                                if (rawKey != null) {
                                    Iap2Csm.string(4, "0".repeat(rawKey.length))
                                } else {
                                    Iap2Csm.param(4, ByteArray(p.value.size))
                                }
                            }
                            else -> encodeParam(p)
                        }
                    out.write(encoded)
                }
            }

            Iap2MessageIds.IDENTIFICATION_INFORMATION -> {
                params.forEach { p ->
                    val encoded =
                        when (p.id) {
                            0 -> {
                                val rawName = p.asString()
                                if (!rawName.isNullOrEmpty()) Iap2Csm.string(0, aliasHeadUnitName(rawName)) else encodeParam(p)
                            }
                            3 -> {
                                val rawSerial = p.asString()
                                if (!rawSerial.isNullOrEmpty()) Iap2Csm.string(3, aliasSerial(rawSerial)) else encodeParam(p)
                            }
                            17 -> Iap2Csm.param(17, redactTransportComponent(p.value))
                            else -> encodeParam(p)
                        }
                    out.write(encoded)
                }
            }

            Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER,
            Iap2MessageIds.CARPLAY_AVAILABILITY,
            -> {
                params.forEach { p ->
                    val rawStr = p.asString()
                    val encoded =
                        when {
                            rawStr != null && MAC_REGEX.matches(rawStr.trim()) -> Iap2Csm.string(p.id, aliasMac(rawStr.trim()))
                            p.value.size == 6 -> Iap2Csm.param(p.id, syntheticMacBytes())
                            Iap2Csm.parseParams(p.value).isNotEmpty() -> Iap2Csm.param(p.id, redactTransportComponent(p.value))
                            else -> encodeParam(p)
                        }
                    out.write(encoded)
                }
            }

            Iap2MessageIds.DEVICE_INFORMATION_UPDATE -> {
                params.forEach { p ->
                    val encoded =
                        if (p.id == 0 && p.asString() != null) {
                            Iap2Csm.string(0, "Phone-1")
                        } else {
                            encodeParam(p)
                        }
                    out.write(encoded)
                }
            }

            Iap2MessageIds.MFI_CERTIFICATE,
            Iap2MessageIds.MFI_REQUEST_CHALLENGE,
            Iap2MessageIds.MFI_RESPONSE,
            -> {
                val fill =
                    when (messageId) {
                        Iap2MessageIds.MFI_CERTIFICATE -> 0xA1.toByte()
                        Iap2MessageIds.MFI_REQUEST_CHALLENGE -> 0xA2.toByte()
                        else -> 0xA3.toByte()
                    }
                params.forEach { p ->
                    out.write(Iap2Csm.param(p.id, ByteArray(p.value.size) { fill }))
                }
            }

            else -> return body
        }
        return out.toByteArray()
    }

    private fun redactStartSessionWirelessGroup(groupBytes: ByteArray): ByteArray {
        val subParams = Iap2Csm.parseParams(groupBytes)
        if (subParams.isEmpty()) return ByteArray(groupBytes.size)
        var nonIpStringIndex = 0
        val out = ByteArrayOutputStream(groupBytes.size)
        subParams.forEach { sub ->
            val str = sub.asString()
            val encoded =
                when {
                    str == null -> encodeParam(sub)
                    str.isEmpty() -> encodeParam(sub)
                    IPV4_REGEX.matches(str) -> Iap2Csm.string(sub.id, aliasIpv4(str))
                    str.contains(':') -> Iap2Csm.string(sub.id, aliasIpv6(str))
                    else -> {
                        val replacement =
                            when (nonIpStringIndex++) {
                                0 -> aliasSsid(str)
                                1 -> "redacted-psk"
                                else -> "redacted"
                            }
                        Iap2Csm.string(sub.id, replacement)
                    }
                }
            out.write(encoded)
        }
        return out.toByteArray()
    }

    private fun redactTransportComponent(componentBytes: ByteArray): ByteArray {
        val subParams = Iap2Csm.parseParams(componentBytes)
        if (subParams.isEmpty()) {
            val asText = componentBytes.dropLastWhile { it == 0.toByte() }.toByteArray().decodeToString()
            return if (MAC_REGEX.matches(asText.trim())) {
                aliasMac(asText.trim()).encodeToByteArray() + byteArrayOf(0)
            } else if (componentBytes.size == 6) {
                syntheticMacBytes()
            } else {
                componentBytes
            }
        }
        val out = ByteArrayOutputStream(componentBytes.size)
        subParams.forEach { sub ->
            val str = sub.asString()
            val encoded =
                when {
                    str != null && MAC_REGEX.matches(str.trim()) -> Iap2Csm.string(sub.id, aliasMac(str.trim()))
                    sub.value.size == 6 -> Iap2Csm.param(sub.id, syntheticMacBytes())
                    else -> encodeParam(sub)
                }
            out.write(encoded)
        }
        return out.toByteArray()
    }

    private fun encodeParam(param: Iap2Csm.Param): ByteArray = Iap2Csm.param(param.id, param.value)

    private fun aliasSsid(raw: String): String = ssids.getOrPut(raw) { "CarPlay-SSID-${ssids.size + 1}" }

    private fun aliasMac(raw: String): String =
        macs.getOrPut(raw.lowercase()) {
            val n = macs.size + 1
            "02:00:00:00:00:%02x".format(n and 0xFF)
        }

    private fun aliasIpv4(raw: String): String =
        ipv4s.getOrPut(raw) {
            "192.0.2.${ipv4s.size + 1}"
        }

    private fun aliasIpv6(raw: String): String =
        ipv6s.getOrPut(raw.lowercase()) {
            "fe80::${ipv6s.size + 1}"
        }

    private fun aliasSerial(raw: String): String = serials.getOrPut(raw) { "SERIAL-${serials.size + 1}" }

    private fun aliasHeadUnitName(raw: String): String {
        val scrubbed = textRedactor.redact(raw)
        return if (scrubbed != raw) scrubbed else "HeadUnit-1"
    }

    private fun syntheticMacBytes(): ByteArray = byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x01)

    private fun matchesMarker(
        bytes: ByteArray,
        offset: Int,
    ): Boolean =
        bytes[offset] == 0xFF.toByte() &&
            bytes[offset + 1] == 0x55.toByte() &&
            bytes[offset + 2] == 0x02.toByte() &&
            bytes[offset + 3] == 0x00.toByte() &&
            bytes[offset + 4] == 0xEE.toByte() &&
            bytes[offset + 5] == 0x10.toByte()

    private fun u8(byte: Byte): Int = byte.toInt() and 0xFF

    private companion object {
        val BPLIST_MAGIC = "bplist00".toByteArray(Charsets.US_ASCII)
        val CONTENT_LENGTH_REGEX = Regex("(?im)^(Content-Length\\s*:\\s*)\\d+")
        val MAC_REGEX = Regex("(?i)(?:[a-f0-9]{2}[:-]){5}[a-f0-9]{2}")
        val IPV4_REGEX = Regex("^(?:\\d{1,3}\\.){3}\\d{1,3}$")
        val SECRET_KEYS =
            setOf(
                "passphrase",
                "psk",
                "password",
                "secret",
                "token",
                "authorization",
                "publickey",
                "pk",
                "privatekey",
                "aeskey",
                "sessionkey",
                "binding",
                "receiverbinding",
                "ed25519",
                "salt",
            )
        val MAC_KEYS = setOf("mac", "macaddress", "peeraddress", "bluetoothmac", "deviceid", "deviceidentifier", "bssid")
        val IDENT_KEYS = setOf("deviceid", "deviceidentifier", "macaddress")
        val IP_KEYS = setOf("ip", "ipaddress", "host", "gateway")
        val SERIAL_KEYS = setOf("serial", "serialnumber")
        val UUID_KEYS = setOf("uuid", "displayuuid", "display_uuid")
    }
}
