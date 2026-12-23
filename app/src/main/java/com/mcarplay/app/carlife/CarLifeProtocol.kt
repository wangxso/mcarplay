package com.mcarplay.app.carlife

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** CarLife 4.x command and video socket framing used by Xiaomi CarWith. */
object CarLifeProtocol {
    const val PORT_COMMAND = 7240
    const val PORT_VIDEO = 8240
    const val PORT_MEDIA = 9240
    const val PORT_TTS = 9241
    const val PORT_VOICE = 9242
    const val PORT_TOUCH = 9340
    const val PORT_DATA = 9440

    val ports: IntArray =
        intArrayOf(PORT_COMMAND, PORT_VIDEO, PORT_MEDIA, PORT_TTS, PORT_VOICE, PORT_TOUCH, PORT_DATA)

    const val HU_PROTOCOL_VERSION = 0x18001
    const val HU_INFO = 0x18003
    const val VIDEO_ENCODER_INIT = 0x18007
    const val VIDEO_ENCODER_START = 0x18009
    const val VIDEO_ENCODER_RESET = 0x1800B
    const val HU_GO_TO_FOREGROUND = 0x18025
    const val HU_STATISTICS = 0x18027
    const val HU_AUTH_REQUEST = 0x18048
    const val HU_AUTH_RESULT = 0x1804A
    const val HU_MD_AUTH_RESULT_ACK = 0x1804C
    const val HU_FEATURE_RESPONSE = 0x18052

    /** 车机 → 手机的主题切换命令；payload 为 CarlifeThemeChange.themeModes。 */
    const val HU_THEME_CHANGE = 0x18078
    const val HU_RSA_PUBLIC_KEY = 0x1806B
    const val HU_AES_ACK = 0x1806D

    const val MD_PROTOCOL_MATCH = 0x10002
    const val MD_INFO = 0x10004
    const val MD_FOREGROUND = 0x1001B

    /** 用户在 CarWith 点「返回车机」后车机侧发来的无载荷命令（2026-11-05 DiPlay 日志按时序推断，协议未公开）。 */
    const val MD_RETURN_TO_CAR = 0x10021
    const val MD_AUTH_RESPONSE = 0x10049
    const val MD_AUTH_RESULT = 0x1004B
    const val MD_FEATURE_REQUEST = 0x10051
    const val MD_RSA_KEY_REQUEST = 0x1006A
    const val MD_AES_SEED = 0x1006C
    const val MD_ENCRYPT_READY = 0x1006E
    const val VIDEO_ENCODER_INIT_DONE = 0x10008
    const val TOUCH_DOWN = 425986
    const val TOUCH_UP = 425987
    const val TOUCH_MOVE = 425988

    /** CarlifeCarHardKeyCode{int32 keycode=1}，与触摸同走 9340 通道。 */
    const val TOUCH_CAR_HARD_KEY_CODE = 0x68008

    // 百度 CarLife 车机端（MyMediaButtonReceiver）实际发送的值：媒体上一首 → 15、下一首 → 16。
    const val HARD_KEY_SEEK_SUB = 15
    const val HARD_KEY_SEEK_ADD = 16

    // 取自 CarLife SDK 的 com.baidu.carlife.core.CommonParams：媒体开始/停止是 31/32，
    // 与上一首/下一首（15/16）不同。自动起播用 31，避免切歌。
    const val HARD_KEY_MEDIA_START = 31
    const val HARD_KEY_MEDIA_STOP = 32
    const val HARD_KEY_VR_START = 33

    // CarLife 触摸通道的旋钮、返回和选择器按键。
    const val HARD_KEY_KNOB_CLOCKWISE = 6
    const val HARD_KEY_KNOB_COUNTERCLOCKWISE = 7
    const val HARD_KEY_BACK = 14
    const val HARD_KEY_SELECTOR_OK = 20
    const val HARD_KEY_SELECTOR_LEFT = 21
    const val HARD_KEY_SELECTOR_RIGHT = 22
    const val HARD_KEY_SELECTOR_UP = 23
    const val HARD_KEY_SELECTOR_DOWN = 24
    const val VIDEO_FRAME = 0x20001
    const val VIDEO_HEARTBEAT = 0x20002
    const val MEDIA_INIT = 196609
    const val MEDIA_STOP = 196610
    const val MEDIA_PAUSE = 196611
    const val MEDIA_RESUME_PLAY = 196612
    const val MEDIA_DATA = 196614
    const val NAVI_TTS_INIT = 262145
    const val NAVI_TTS_END = 262146
    const val NAVI_TTS_DATA = 262147
    const val VR_AUDIO_INIT = 327682
    const val VR_AUDIO_DATA = 327683
    const val VR_AUDIO_STOP = 327684

    const val LEGACY_CHALLENGE = "CarLife_1.0.0"
    const val DEFAULT_WIDTH = 1280
    const val DEFAULT_HEIGHT = 720
    const val DEFAULT_FPS = 30

    /** CarLife 主题模式：0=日间、1=夜间、2=自动。mcarplay 只转发确定的日/夜值。 */
    const val THEME_MODE_DAY = 0
    const val THEME_MODE_NIGHT = 1

    /** `videoRequestFor` 默认的长边上限（请求尺寸，不是实际输出尺寸）。 */
    const val VIDEO_REQUEST_MAX_LONG_SIDE = 1920

    /**
     * `DISABLE_RESOLUTION_OPTION=1` 生效时，按车机 `displays[0]` 精确请求的单边上限。
     * 取 4K 级别：远高于已知车机主屏（2560x1200/2560x1440），只挡车机自报的溢出/哨兵值。
     */
    const val VIDEO_REQUEST_MAX_EXACT_DIMENSION = 4_096

    /** 精确请求的像素总量上限（约 3840×2160），避免畸形自报值把编码器画布撑爆。 */
    const val VIDEO_REQUEST_MAX_EXACT_PIXELS = 8_294_400L

    private const val COMMAND_HEADER_SIZE = 8
    private const val VIDEO_HEADER_SIZE = 12
    private const val MAX_COMMAND_BODY = 65_535
    private const val MAX_VIDEO_BODY = 2_000_000
    private const val MAX_FEATURE_COUNT = 128

    data class CommandFrame(
        val kind: Int,
        val payload: ByteArray,
    )

    data class VideoFrame(
        val timestamp: Int,
        val kind: Int,
        val payload: ByteArray,
    )

    data class VideoFormat(
        val width: Int,
        val height: Int,
        val fps: Int,
    )

    data class DeviceInfo(
        val brand: String,
        val model: String,
        val sdk: String,
    )

    /** >HHI: body length, reserved, service type. */
    fun encodeCommand(
        kind: Int,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        require(payload.size <= MAX_COMMAND_BODY) { "CarLife command body is too large" }
        return ByteBuffer
            .allocate(COMMAND_HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putShort(payload.size.toShort())
            .putShort(0)
            .putInt(kind)
            .put(payload)
            .array()
    }

    /** >III: body length, timestamp, service type. */
    fun encodeVideo(
        kind: Int,
        timestamp: Int,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        require(payload.size <= MAX_VIDEO_BODY) { "CarLife video body is too large" }
        return ByteBuffer
            .allocate(VIDEO_HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(payload.size)
            .putInt(timestamp)
            .putInt(kind)
            .put(payload)
            .array()
    }

    fun decodeCommandHeader(header: ByteArray): Pair<Int, Int> {
        require(header.size == COMMAND_HEADER_SIZE) { "Invalid command header size" }
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val length = buffer.short.toInt() and 0xFFFF
        buffer.short
        val kind = buffer.int
        require(length <= MAX_COMMAND_BODY) { "Invalid command body length $length" }
        return length to kind
    }

    fun decodeVideoHeader(header: ByteArray): Triple<Int, Int, Int> {
        require(header.size == VIDEO_HEADER_SIZE) { "Invalid video header size" }
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val length = buffer.int
        val timestamp = buffer.int
        val kind = buffer.int
        require(length in 0..MAX_VIDEO_BODY) { "Invalid video body length $length" }
        return Triple(length, timestamp, kind)
    }

    fun videoHeaderSize(port: Int): Int =
        when (port) {
            PORT_VIDEO, PORT_MEDIA, PORT_TTS, PORT_VOICE -> VIDEO_HEADER_SIZE
            else -> COMMAND_HEADER_SIZE
        }

    fun protocolVersionPayload(): ByteArray = pbInt(1, 4) + pbInt(2, 1)

    fun authRequestPayload(challenge: String = LEGACY_CHALLENGE): ByteArray = pbString(1, challenge)

    fun authResultPayload(success: Boolean): ByteArray = pbInt(1, if (success) 1 else 0)

    /** CarLife `CarlifeThemeChange`：字段 1 是 themeModes。 */
    fun themeChangePayload(night: Boolean): ByteArray = pbInt(1, if (night) THEME_MODE_NIGHT else THEME_MODE_DAY)

    /**
     * Reads the fields used by CarLife's handshake binding. Missing, blank,
     * oversized, or malformed values are rejected so an incomplete MD_INFO
     * can never be treated as a valid authentication input.
     */
    fun parseDeviceInfo(payload: ByteArray): DeviceInfo? =
        runCatching {
            val brand = requiredStringField(payload, 4)
            val model = requiredStringField(payload, 14)
            val sdk = requiredStringField(payload, 20)
            DeviceInfo(brand = brand, model = model, sdk = sdk)
        }.getOrNull()

    /**
     * CarLife feature map: count plus repeated {key, value} entries.
     *
     * CarWith requires CONTENT_ENCRYPTION=1 for media. Advertising it commits
     * both sides to the RSA/AES exchange before video initialization.
     *
     * [preferVehicleResolution] adds DISABLE_RESOLUTION_OPTION=1. CarWith maps
     * that key to Recorder.useVehicleResolution, so the later 0x18007 request is
     * kept instead of being reduced to CarWith's own resolution tier.
     */
    fun featureResponsePayload(
        features: Map<String, Int> = linkedMapOf("CONTENT_ENCRYPTION" to 1),
        preferVehicleResolution: Boolean = false,
        preferPhoneMic: Boolean = false,
    ): ByteArray {
        val actual = LinkedHashMap(features)
        // CarWith chooses the actual recorder; the bridge has no vehicle microphone uplink.
        if (preferPhoneMic) actual["VOICE_MIC"] = 1
        if (preferVehicleResolution) actual["DISABLE_RESOLUTION_OPTION"] = 1
        require(actual.size <= MAX_FEATURE_COUNT) { "Too many CarLife features" }
        val out = ByteArrayOutputStream()
        out.write(pbInt(1, actual.size))
        actual.forEach { (key, value) ->
            val entry = pbString(1, key) + pbInt(2, value)
            out.write(pbBytes(2, entry))
        }
        return out.toByteArray()
    }

    /** Parses the feature map so tests and diagnostics inspect actual wire bytes. */
    fun parseFeatures(payload: ByteArray): Map<String, Int> {
        val features = linkedMapOf<String, Int>()
        var offset = 0
        while (offset < payload.size) {
            val (tag, tagSize) = readVarint(payload, offset)
            offset += tagSize
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 7).toInt()
            when (wireType) {
                0 -> {
                    val (_, valueSize) = readVarint(payload, offset)
                    offset += valueSize
                }

                2 -> {
                    val (length, lengthSize) = readVarint(payload, offset)
                    offset += lengthSize
                    require(length <= (payload.size - offset).toLong()) {
                        "Invalid feature length"
                    }
                    if (field == 2) {
                        val entry = payload.copyOfRange(offset, offset + length.toInt())
                        val key = firstStringField(entry, 1)
                        val value = firstIntField(entry, 2)
                        if (key != null && value != null) features[key] = value
                    }
                    offset += length.toInt()
                }

                else -> return emptyMap()
            }
        }
        return features
    }

    fun videoInitPayload(
        width: Int = DEFAULT_WIDTH,
        height: Int = DEFAULT_HEIGHT,
        fps: Int = DEFAULT_FPS,
    ): ByteArray = pbInt(1, width) + pbInt(2, height) + pbInt(3, fps)

    fun hardKeyPayload(keyCode: Int): ByteArray = pbInt(1, keyCode)

    /** 只映射有证据的媒体键；其余返回 null，由调用方退回 Android 媒体键。 */
    fun hardKeyFor(androidKeyCode: Int): Int? =
        when (androidKeyCode) {
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> HARD_KEY_SEEK_ADD
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> HARD_KEY_SEEK_SUB
            else -> null
        }

    fun navigationHardKeyFor(androidKeyCode: Int): Int? =
        when (androidKeyCode) {
            android.view.KeyEvent.KEYCODE_NAVIGATE_NEXT -> HARD_KEY_KNOB_CLOCKWISE
            android.view.KeyEvent.KEYCODE_NAVIGATE_PREVIOUS -> HARD_KEY_KNOB_COUNTERCLOCKWISE
            android.view.KeyEvent.KEYCODE_BACK -> HARD_KEY_BACK
            android.view.KeyEvent.KEYCODE_DPAD_CENTER -> HARD_KEY_SELECTOR_OK
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> HARD_KEY_SELECTOR_LEFT
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> HARD_KEY_SELECTOR_RIGHT
            android.view.KeyEvent.KEYCODE_DPAD_UP -> HARD_KEY_SELECTOR_UP
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> HARD_KEY_SELECTOR_DOWN
            else -> null
        }

    /**
     * 请求 CarWith 按接收端屏幕比例编码：长边不超过 [maxLongSide]，宽高取偶数。
     * CarWith 可能不采纳请求（10-27 请求 1280×720 时实际返回 1920×1140），
     * 实际尺寸始终以 VIDEO_ENCODER_INIT_DONE 为准。
     */
    fun videoRequestFor(
        displayWidth: Int,
        displayHeight: Int,
        maxLongSide: Int = VIDEO_REQUEST_MAX_LONG_SIDE,
    ): Pair<Int, Int> {
        if (displayWidth <= 0 || displayHeight <= 0) return DEFAULT_WIDTH to DEFAULT_HEIGHT
        val scale = minOf(1.0, maxLongSide.toDouble() / maxOf(displayWidth, displayHeight))

        fun even(value: Double) = ((value.toInt() / 2) * 2).coerceAtLeast(2)
        return even(displayWidth * scale) to even(displayHeight * scale)
    }

    /**
     * 声明 `DISABLE_RESOLUTION_OPTION=1` 时，按车机 `/info displays[0]` 的**精确**几何生成请求。
     *
     * issue #127：车机主屏 2560x1200 会先被 [videoRequestFor] 的 1920 长边上限压成 1920x900；
     * CarWith 不接受时回退自己的档位（实车报告 1920x1080），车机不出画。声明该 key 后不再压缩，
     * 直接请求车机几何本身。宽高按 H.264 偶数对齐。
     *
     * 安全门控：宽/高必须为正且在 [2, VIDEO_REQUEST_MAX_EXACT_DIMENSION] 内，像素总量不超过
     * [VIDEO_REQUEST_MAX_EXACT_PIXELS]。几何缺失或非法时返回 null，调用方回退 [videoRequestFor]
     * 并**不声明**该 key（绝不把非法自报值交给编码器）。
     */
    fun vehicleResolutionRequestFor(
        displayWidth: Int,
        displayHeight: Int,
    ): Pair<Int, Int>? {
        if (displayWidth !in 2..VIDEO_REQUEST_MAX_EXACT_DIMENSION) return null
        if (displayHeight !in 2..VIDEO_REQUEST_MAX_EXACT_DIMENSION) return null
        if (displayWidth.toLong() * displayHeight.toLong() > VIDEO_REQUEST_MAX_EXACT_PIXELS) return null

        fun even(value: Int) = ((value / 2) * 2).coerceAtLeast(2)
        return even(displayWidth) to even(displayHeight)
    }

    fun touchPayload(
        x: Int,
        y: Int,
        pointerX: Int = 0,
        pointerY: Int = 0,
    ): ByteArray {
        val out = pbInt(1, x) + pbInt(2, y)
        return if (pointerX != 0 || pointerY != 0) {
            out + pbInt(3, pointerX) + pbInt(4, pointerY)
        } else {
            out
        }
    }

    fun huInfoPayload(): ByteArray =
        pbString(1, "Android") +
            pbString(4, "mcarplay") +
            pbString(14, "Xiaomi") +
            pbString(20, "CarWith")

    fun statisticsPayload(): ByteArray =
        pbString(1, "mcarplay-local") +
            pbString(2, "0.1.0") +
            pbInt(3, 1) +
            pbString(4, "29999999") +
            pbInt(5, 1) +
            pbInt(6, 0) +
            pbInt(7, 0)

    /** Reads the first length-delimited protobuf field, used for encryptValue. */
    fun firstStringField(
        payload: ByteArray,
        fieldNumber: Int,
    ): String? {
        var offset = 0
        while (offset < payload.size) {
            val (tag, tagSize) = readVarint(payload, offset)
            offset += tagSize
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 7).toInt()
            when (wireType) {
                0 -> {
                    val (_, valueSize) = readVarint(payload, offset)
                    offset += valueSize
                }

                1 -> offset += 8
                2 -> {
                    val (length, lengthSize) = readVarint(payload, offset)
                    offset += lengthSize
                    require(length <= (payload.size - offset).toLong()) { "Invalid protobuf length" }
                    if (field == fieldNumber) {
                        return payload.copyOfRange(offset, offset + length.toInt()).toString(Charsets.UTF_8)
                    }
                    offset += length.toInt()
                }

                5 -> offset += 4
                else -> error("Unsupported protobuf wire type $wireType")
            }
            require(offset <= payload.size) { "Truncated protobuf field" }
        }
        return null
    }

    private fun requiredStringField(
        payload: ByteArray,
        fieldNumber: Int,
    ): String {
        val value = firstStringField(payload, fieldNumber)?.trim().orEmpty()
        require(value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= MAX_DEVICE_FIELD_BYTES) {
            "Invalid CarLife device info field $fieldNumber"
        }
        return value
    }

    fun firstIntField(
        payload: ByteArray,
        fieldNumber: Int,
    ): Int? {
        var offset = 0
        while (offset < payload.size) {
            val (tag, tagSize) = readVarint(payload, offset)
            offset += tagSize
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 7).toInt()
            when (wireType) {
                0 -> {
                    val (value, valueSize) = readVarint(payload, offset)
                    offset += valueSize
                    if (field == fieldNumber) return value.toInt()
                }

                1 -> offset += 8
                2 -> {
                    val (length, lengthSize) = readVarint(payload, offset)
                    offset += lengthSize
                    require(length <= (payload.size - offset).toLong()) { "Invalid protobuf length" }
                    offset += length.toInt()
                }

                5 -> offset += 4
                else -> error("Unsupported protobuf wire type $wireType")
            }
            require(offset <= payload.size) { "Truncated protobuf field" }
        }
        return null
    }

    fun parseVideoFormat(payload: ByteArray): VideoFormat? {
        val width = firstIntField(payload, 1) ?: return null
        val height = firstIntField(payload, 2) ?: return null
        val fps = firstIntField(payload, 3) ?: return null
        if (width !in 1..8192 || height !in 1..8192 || fps !in 1..240) return null
        return VideoFormat(width, height, fps)
    }

    fun pbInt(
        fieldNumber: Int,
        value: Int,
    ): ByteArray = varint((fieldNumber shl 3).toLong()) + varint(value.toLong())

    fun pbString(
        fieldNumber: Int,
        value: String,
    ): ByteArray {
        val encoded = value.toByteArray(Charsets.UTF_8)
        return varint(((fieldNumber shl 3) or 2).toLong()) + varint(encoded.size.toLong()) + encoded
    }

    fun pbBytes(
        fieldNumber: Int,
        value: ByteArray,
    ): ByteArray = varint(((fieldNumber shl 3) or 2).toLong()) + varint(value.size.toLong()) + value

    fun varint(value: Long): ByteArray {
        var remaining = value
        val out = ByteArrayOutputStream()
        while (remaining and 0x7FL.inv() != 0L) {
            out.write(((remaining and 0x7F) or 0x80).toInt())
            remaining = remaining ushr 7
        }
        out.write(remaining.toInt())
        return out.toByteArray()
    }

    internal fun readVarint(
        bytes: ByteArray,
        start: Int,
    ): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var offset = start
        while (offset < bytes.size && shift < 64) {
            val byte = bytes[offset].toInt() and 0xFF
            value = value or ((byte and 0x7F).toLong() shl shift)
            offset++
            if (byte and 0x80 == 0) return value to (offset - start)
            shift += 7
        }
        error("Invalid protobuf varint")
    }

    private const val MAX_DEVICE_FIELD_BYTES = 128
}

/**
 * Encrypts and decrypts control and media bodies after CarLife enables
 * content encryption. Empty bodies remain empty on the wire.
 *
 * CarLife 8.8.4 mandates AES-ECB with PKCS#5 padding on the wire. The mode is
 * therefore a protocol compatibility requirement, not an independent choice.
 * Each session uses a fresh random AES key from the RSA exchange.
 */
class CarLifePayloadCipher(
    key: ByteArray,
) {
    private val key = key.copyOf()

    init {
        require(this.key.size in intArrayOf(16, 24, 32)) { "Invalid CarLife AES key length" }
    }

    fun encrypt(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) return ByteArray(0)
        @Suppress("GetInstance")
        return Cipher
            .getInstance("AES/ECB/PKCS5Padding")
            .run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
                doFinal(payload)
            }
    }

    fun decrypt(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) return ByteArray(0)
        @Suppress("GetInstance")
        return Cipher
            .getInstance("AES/ECB/PKCS5Padding")
            .run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
                doFinal(payload)
            }
    }
}

/**
 * Verifies the signature returned by CarLife for the legacy challenge.
 *
 * CarLife uses its bundled private key to sign the challenge with
 * PKCS#1 v1.5 padding. That is raw RSA over a private exponent, not a JCA
 * "RSA/ECB/PKCS1Padding" decrypt, so verify with modPow and strict structure.
 * The matching private key must never be included in this application.
 */
class CarLifeAuthVerifier(
    private val publicKeyBase64: String,
) {
    fun verify(
        challenge: String,
        payload: ByteArray,
        deviceInfo: CarLifeProtocol.DeviceInfo? = null,
    ): Boolean {
        val encrypted = CarLifeProtocol.firstStringField(payload, 1) ?: return false
        if (CarLifeAuthentication.isVersion2(challenge)) {
            return CarLifeAuthentication.verifyVersion2(challenge, deviceInfo, encrypted)
        }
        return runCatching {
            val signatureBytes = Base64.getDecoder().decode(encrypted)
            val keyBytes = Base64.getDecoder().decode(publicKeyBase64)
            val key =
                KeyFactory
                    .getInstance("RSA")
                    .generatePublic(X509EncodedKeySpec(keyBytes)) as RSAPublicKey
            verifyRawSignature(key, signatureBytes, challenge.toByteArray(Charsets.UTF_8))
        }.getOrDefault(false)
    }

    private fun verifyRawSignature(
        key: RSAPublicKey,
        signatureBytes: ByteArray,
        expected: ByteArray,
    ): Boolean {
        val keySize = (key.modulus.bitLength() + 7) / 8
        if (expected.isEmpty() || expected.size > keySize - 11) return false

        val encoded =
            BigInteger(1, signatureBytes)
                .modPow(key.publicExponent, key.modulus)
                .toByteArray()
                .let { value ->
                    when {
                        value.size > keySize -> value.copyOfRange(value.size - keySize, value.size)
                        value.size < keySize -> ByteArray(keySize - value.size) + value
                        else -> value
                    }
                }
        val delimiter = keySize - expected.size - 1
        if (encoded.size != keySize ||
            encoded[0] != 0.toByte() ||
            encoded[1] != 1.toByte() ||
            encoded[delimiter] != 0.toByte() ||
            (2 until delimiter).any { encoded[it] != 0xFF.toByte() }
        ) {
            encoded.fill(0)
            return false
        }
        val matches = java.security.MessageDigest.isEqual(expected, encoded.copyOfRange(delimiter + 1, encoded.size))
        encoded.fill(0)
        return matches
    }

    companion object {
        /**
         * Public half of the key bundled with the Xiaomi CarLife component.
         * This is a verification key only; the matching private key is not
         * present in this repository or application.
         */
        const val XIAOMI_CARLIFE_PUBLIC_KEY =
            "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQC86AUdyKOcMUB/iDMtHpFBOdLPWThDziP8t20sF0mRKlNBIAxlUZxQWIa/DEhJL9kx05+RyrFDN4B3d66UIURtia3GhWPoiBCbNornl73ynfFKk1BUDma3O8Qs9Z6YOCkXrGOFQBDfltfXs/w7CogkuS2sZsBPOOMVom04I7KWPQIDAQAB"

        fun xiaomi(): CarLifeAuthVerifier = CarLifeAuthVerifier(XIAOMI_CARLIFE_PUBLIC_KEY)
    }
}

internal fun ByteArray.isAnnexB(): Boolean {
    if (size < 4) return false
    return (this[0].toInt() == 0 && this[1].toInt() == 0 && this[2].toInt() == 1) ||
        (
            this[0].toInt() == 0 &&
                this[1].toInt() == 0 &&
                this[2].toInt() == 0 &&
                this[3].toInt() == 1
        )
}

internal fun ByteArray.nalType(): Int? {
    val start =
        when {
            size >= 4 && this[0].toInt() == 0 && this[1].toInt() == 0 && this[2].toInt() == 0 && this[3].toInt() == 1 -> 4
            size >= 3 && this[0].toInt() == 0 && this[1].toInt() == 0 && this[2].toInt() == 1 -> 3
            else -> return null
        }
    return if (start < size) this[start].toInt() and 0x1F else null
}
