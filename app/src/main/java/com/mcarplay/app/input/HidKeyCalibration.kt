package com.mcarplay.app.input

import android.view.KeyEvent
import java.security.MessageDigest

/** HID 输入来源通道（AirPlay hidSendReport 或 iAP2 0x6802 AccessoryHIDReport）。 */
enum class HidChannel {
    AIRPLAY,
    IAP2,
}

/** 校准动作的派发类型。 */
enum class HidActionKind {
    MEDIA,
    NAVIGATION,
    VOICE,
}

/** 支持用户自助学习的方向盘/中控物理按键目标。 */
enum class CalibratedAction(
    val key: String,
    val keyCode: Int,
    val kind: HidActionKind,
) {
    NEXT("next", KeyEvent.KEYCODE_MEDIA_NEXT, HidActionKind.MEDIA),
    PREVIOUS("previous", KeyEvent.KEYCODE_MEDIA_PREVIOUS, HidActionKind.MEDIA),
    PLAY_PAUSE("play_pause", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, HidActionKind.MEDIA),
    PLAY("play", KeyEvent.KEYCODE_MEDIA_PLAY, HidActionKind.MEDIA),
    PAUSE("pause", KeyEvent.KEYCODE_MEDIA_PAUSE, HidActionKind.MEDIA),
    BACK("back", KeyEvent.KEYCODE_BACK, HidActionKind.NAVIGATION),
    VOICE("voice", 0, HidActionKind.VOICE),
    ;

    companion object {
        fun fromKey(key: String): CalibratedAction? = entries.firstOrNull { it.key == key }
    }
}

/** 单条按键校准规则的匹配方式。 */
enum class HidMatchType {
    BIT_MASK,
    BYTE_VALUE,
    EXACT_BYTES,
}

/** 统一封装来自 AirPlay 或 iAP2 的单帧原始 HID 报文。 */
data class RawHidFrame(
    val channel: HidChannel,
    val sourceId: String,
    val descriptorHash: String?,
    val descriptorIsVariableBitmap: Boolean,
    val bytes: ByteArray,
    val isTouchDevice: Boolean,
    val uptimeMs: Long,
) {
    /** 同一通道下优先按描述符指纹聚合源，避免 uuid/componentId 临时编号波动。 */
    fun sourceKey(): String = "${channel.name}:${descriptorHash ?: sourceId}"

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawHidFrame) return false
        return channel == other.channel &&
            sourceId == other.sourceId &&
            descriptorHash == other.descriptorHash &&
            descriptorIsVariableBitmap == other.descriptorIsVariableBitmap &&
            bytes.contentEquals(other.bytes) &&
            isTouchDevice == other.isTouchDevice &&
            uptimeMs == other.uptimeMs
    }

    override fun hashCode(): Int {
        var result = channel.hashCode()
        result = 31 * result + sourceId.hashCode()
        result = 31 * result + (descriptorHash?.hashCode() ?: 0)
        result = 31 * result + descriptorIsVariableBitmap.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + isTouchDevice.hashCode()
        result = 31 * result + uptimeMs.hashCode()
        return result
    }
}

/** 单条持久化 HID 校准规则。 */
data class HidKeyRule(
    val action: CalibratedAction,
    val channel: HidChannel,
    val sourceId: String,
    val descriptorHash: String?,
    val reportLength: Int,
    val reportId: Int?,
    val byteIndex: Int,
    val matchType: HidMatchType,
    val maskOrValue: Int,
    val exactHex: String? = null,
) {
    fun matchesSource(frame: RawHidFrame): Boolean {
        if (frame.channel != channel) return false
        return if (descriptorHash != null && frame.descriptorHash != null) {
            descriptorHash == frame.descriptorHash
        } else {
            sourceId == frame.sourceId
        }
    }

    fun matches(frame: RawHidFrame): Boolean {
        if (!matchesSource(frame)) return false
        if (frame.bytes.size != reportLength) return false
        if (reportId != null && (frame.bytes.isEmpty() || (frame.bytes[0].toInt() and 0xFF) != reportId)) {
            return false
        }
        return when (matchType) {
            HidMatchType.BIT_MASK ->
                byteIndex in frame.bytes.indices &&
                    maskOrValue != 0 &&
                    ((frame.bytes[byteIndex].toInt() and 0xFF) and maskOrValue) == maskOrValue

            HidMatchType.BYTE_VALUE ->
                byteIndex in frame.bytes.indices &&
                    (frame.bytes[byteIndex].toInt() and 0xFF) == maskOrValue

            HidMatchType.EXACT_BYTES ->
                exactHex != null &&
                    frame.bytes.joinToString("") { "%02x".format(it) }.equals(exactHex, ignoreCase = true)
        }
    }

    fun summary(): String =
        when (matchType) {
            HidMatchType.BIT_MASK -> "${channel.name} b[$byteIndex]&0x%02X".format(maskOrValue)
            HidMatchType.BYTE_VALUE -> "${channel.name} b[$byteIndex]==0x%02X".format(maskOrValue)
            HidMatchType.EXACT_BYTES -> "${channel.name} ==${exactHex.orEmpty().uppercase()}"
        }
}

/** [HidCalibrationSession.onFrame] 的处理结果。 */
sealed class HidCalibrationResult {
    /** 未命中学习态或自定义规则：按默认 HID 协议解析链继续处理。 */
    data object PassThrough : HidCalibrationResult()

    /** 正处于按键学习录制中：消费当前报文，避免测试按键误切歌或触发导航。 */
    data object Intercepted : HidCalibrationResult()

    /** 命中自定义校准规则（或对应按键松开沿）：由上层直接派发（为空列表表示释放，无需再走默认解析）。 */
    data class Handled(
        val actions: List<CalibratedAction>,
    ) : HidCalibrationResult()
}

/**
 * 脱敏 HID 描述符指纹与「按下 vs 基线」规则自动推断器。
 */
object HidKeyCalibration {
    fun descriptorHash(descriptor: ByteArray?): String? {
        if (descriptor == null || descriptor.isEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(descriptor)
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun isVariableBitmapDescriptor(descriptor: ByteArray?): Boolean =
        descriptor?.let(ConsumerKeys::parseDescriptor)?.let { !it.isArray } == true

    /**
     * 根据按下帧 [pressed] 与空闲基线 [idleBytes] 推断最小精确匹配规则：
     * - Variable 位图且仅 1 bit 由 0 翻 1 时生成 [HidMatchType.BIT_MASK]，支持多键并发与 bit 偏移；
     * - 其他单字节跳变生成 [HidMatchType.BYTE_VALUE]，避免 Array 下标 `0x01` 与 `0x05` 误匹配；
     * - 多字节同时变化时退回 [HidMatchType.EXACT_BYTES] 全帧比对。
     */
    fun inferRule(
        action: CalibratedAction,
        pressed: RawHidFrame,
        idleBytes: ByteArray?,
    ): HidKeyRule? {
        if (pressed.bytes.isEmpty() || pressed.isTouchDevice) return null
        val base =
            if (idleBytes != null && idleBytes.size == pressed.bytes.size) {
                idleBytes
            } else {
                ByteArray(pressed.bytes.size)
            }
        val changedIndices = pressed.bytes.indices.filter { pressed.bytes[it] != base[it] }
        if (changedIndices.isEmpty()) return null

        if (changedIndices.size == 1) {
            val idx = changedIndices[0]
            val pVal = pressed.bytes[idx].toInt() and 0xFF
            val bVal = base[idx].toInt() and 0xFF
            val diff = pVal xor bVal
            val reportId =
                if (idx > 0 && pressed.bytes[0] == base[0] && (pressed.bytes[0].toInt() and 0xFF) != 0) {
                    pressed.bytes[0].toInt() and 0xFF
                } else {
                    null
                }
            val useBitMask =
                pressed.descriptorIsVariableBitmap &&
                    Integer.bitCount(diff) == 1 &&
                    (pVal and diff) == diff
            return HidKeyRule(
                action = action,
                channel = pressed.channel,
                sourceId = pressed.sourceId,
                descriptorHash = pressed.descriptorHash,
                reportLength = pressed.bytes.size,
                reportId = reportId,
                byteIndex = idx,
                matchType = if (useBitMask) HidMatchType.BIT_MASK else HidMatchType.BYTE_VALUE,
                maskOrValue = if (useBitMask) diff else pVal,
            )
        }

        val exactHex = pressed.bytes.joinToString("") { "%02x".format(it) }
        return HidKeyRule(
            action = action,
            channel = pressed.channel,
            sourceId = pressed.sourceId,
            descriptorHash = pressed.descriptorHash,
            reportLength = pressed.bytes.size,
            reportId = null,
            byteIndex = 0,
            matchType = HidMatchType.EXACT_BYTES,
            maskOrValue = 0,
            exactHex = exactHex,
        )
    }
}
