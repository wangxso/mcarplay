package com.mcarplay.app.input

/**
 * 触摸 HID 报文解析。
 *
 * 两种报文格式，**由设备 HID 描述符区分**（不按车机型号或 uuid 写死）：
 *  - **多槽格式**（DiPlay 测试台）：12 字节 = 2 槽 × 6 字节
 *    [槽号][按下 0/1][X u16LE][Y u16LE]；描述符是 Digitizer(0x0D) 页、每指含
 *    Tip Switch + X/Y 两个 16bit 字段。
 *  - **单指绝对坐标**（奥迪 MIB3 eso_touchScreen）：5 字节
 *    [tip 1bit + 7bit 填充][X u16LE][Y u16LE]；描述符同为 Digitizer 页但字段布局不同。
 *
 * 判定顺序：先看描述符里 X/Y 的 Report Size（16bit）与是否只有一个手指 Collection；
 * 描述符不可用时回退到「报文长度」判据（5B → 单指，12B+ → 多槽）。
 */
object TouchReports {
    const val TOUCH_UUID_HEX = "2a2a2a2a"
    const val KNOB_UUID_HEX = "2a2a2a2b"
    private const val SLOTS = 2
    private const val BYTES_PER_FINGER = 6

    data class Contact(
        val slot: Int,
        val xPixels: Int,
        val yPixels: Int,
        val down: Boolean,
    )

    /** 触摸报文格式（由描述符或报文长度判定）。 */
    enum class Format { MULTI_SLOT, SINGLE_ABSOLUTE }

    /**
     * 描述符声明的 HID 逻辑坐标范围（两端都含）。
     *
     * CarPlay 车机的触摸数字化仪不一定按 `/info displays[0]` 上报：例如车机对外声明
     * 1280×720 视频表面，触摸屏却按物理面板 1920×720 报绝对坐标。映射 CarWith 触摸时
     * 必须用这份范围，不能拿视频表面尺寸当分母。
     */
    data class CoordinateRange(
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int,
    ) {
        val isValid: Boolean get() = maxX > minX && maxY > minY

        fun describe(): String = "$minX..$maxX × $minY..$maxY"
    }

    /**
     * 按描述符判定触摸格式；非 Digitizer 页（触摸设备）返回 null。
     *
     * 识别依据：Digitizer 页（0x0D）出现且含 X/Y 的 16bit 输入 → 触摸设备；
     * 单指 Collection（描述符里只有一个 0x22=Contact Identifier 的 Application）
     * 且报文为 5 字节布局 → SINGLE_ABSOLUTE。
     */
    fun formatFromDescriptor(descriptor: ByteArray): Format? = inspect(descriptor).format

    fun singleTouchDevice(descriptors: Map<String, ByteArray>): String? =
        descriptors.entries
            .singleOrNull { (uuid, bytes) ->
                uuid.isNotBlank() && formatFromDescriptor(bytes) != null
            }?.key

    /**
     * 读取描述符中 X/Y 的逻辑最小/最大值。仅对确认是 Digitizer 的描述符返回。
     *
     * HID 全局项会一直生效到下一个同名项，因此按三个环节取值：记录当前 Logical Minimum/Maximum；
     * 收集本主项前的 Usage；遇到 Input 时若 Usage 含 Generic Desktop X(0x30)/Y(0x31)，保存其范围。
     * 多指描述符的多个 Finger Collection 通常声明相同范围，取第一条即可。
     */
    fun coordinateRange(descriptor: ByteArray): CoordinateRange? = inspect(descriptor).range

    /**
     * 把 16 位无符号报文按描述符的负数逻辑范围还原为有符号值。
     *
     * HID 报文本身不带符号；Logical Minimum < 0 时，0xFFFF 应解释为 -1，而不是 65535。
     */
    fun signedContacts(
        contacts: List<Contact>,
        range: CoordinateRange,
    ): List<Contact> {
        if (range.minX >= 0 && range.minY >= 0) return contacts
        return contacts.map { contact ->
            contact.copy(
                xPixels = signedAxis(contact.xPixels, range.minX),
                yPixels = signedAxis(contact.yPixels, range.minY),
            )
        }
    }

    private data class Usage(
        val page: Int,
        val id: Int,
    )

    private data class UsageRange(
        val page: Int,
        val min: Int,
        val max: Int,
    )

    private data class DescriptorInfo(
        val format: Format?,
        val range: CoordinateRange?,
    )

    private data class GlobalState(
        val usagePage: Int,
        val logicalMinRaw: Int,
        val logicalMinBytes: Int,
        val logicalMaxRaw: Int,
        val logicalMaxBytes: Int,
        val reportSize: Int,
    )

    private fun inspect(descriptor: ByteArray): DescriptorInfo = DescriptorScanner(descriptor).scan()

    /**
     * 单遍扫描 HID 描述符。只把 Digitizer Collection 内 Data/Variable/Absolute、16bit 的
     * Generic Desktop X/Y 当作触摸坐标；复合描述符里的鼠标 X/Y 不会覆盖触摸范围。
     */
    private class DescriptorScanner(
        private val descriptor: ByteArray,
    ) {
        private var usagePage = 0
        private var reportSize = 0
        private var logicalMinRaw = 0
        private var logicalMinBytes = 0
        private var logicalMaxRaw = 0
        private var logicalMaxBytes = 0
        private val usages = ArrayList<Usage>()
        private val usageRanges = ArrayList<UsageRange>()
        private var usageMinimum: Usage? = null
        private var usageMaximum: Usage? = null
        private val collections = java.util.ArrayDeque<Boolean>()
        private val globalStack = java.util.ArrayDeque<GlobalState>()
        private var fingerCollections = 0
        private var has16BitAbsoluteXy = false
        private var xRange: Pair<Int, Int>? = null
        private var yRange: Pair<Int, Int>? = null

        fun scan(): DescriptorInfo {
            var index = 0
            while (index < descriptor.size) {
                val prefix = descriptor[index].toInt() and 0xFF
                if (prefix == 0xFE) {
                    // Long Item: 0xFE, dataSize, longItemTag, data...
                    if (index + 2 >= descriptor.size) break
                    val longSize = descriptor[index + 1].toInt() and 0xFF
                    val next = index + 3 + longSize
                    if (next > descriptor.size) break
                    index = next
                    continue
                }
                val size = prefix and 0x03
                val type = (prefix shr 2) and 0x03
                val tag = (prefix shr 4) and 0x0F
                val dataBytes =
                    when (size) {
                        0 -> 0
                        1 -> 1
                        2 -> 2
                        else -> 4
                    }
                if (index + 1 + dataBytes > descriptor.size) break
                val value = readValue(index + 1, dataBytes)
                index += 1 + dataBytes
                when (type) {
                    0 ->
                        when (tag) {
                            0x8 -> {
                                commitUsageRange()
                                input(value)
                                clearLocal()
                            }
                            0x9, 0xB -> clearLocal()
                            0xA -> {
                                commitUsageRange()
                                collection()
                                clearLocal()
                            }
                            0xC -> {
                                if (collections.isNotEmpty()) collections.removeLast()
                                clearLocal()
                            }
                            else -> clearLocal()
                        }
                    1 ->
                        when (tag) {
                            0xA -> globalStack.addLast(snapshotGlobals())
                            0xB -> if (globalStack.isNotEmpty()) restoreGlobals(globalStack.removeLast())
                            0x0 -> usagePage = value and 0xFFFF
                            0x1 -> {
                                logicalMinRaw = value
                                logicalMinBytes = dataBytes
                            }
                            0x2 -> {
                                logicalMaxRaw = value
                                logicalMaxBytes = dataBytes
                            }
                            0x7 -> reportSize = value
                        }
                    2 ->
                        when (tag) {
                            0x0 -> addUsage(value, dataBytes)
                            0x1 -> usageMinimum = usageOf(value, dataBytes)
                            0x2 -> usageMaximum = usageOf(value, dataBytes)
                        }
                }
            }
            val format =
                if (has16BitAbsoluteXy) {
                    if (fingerCollections <= 1) Format.SINGLE_ABSOLUTE else Format.MULTI_SLOT
                } else {
                    null
                }
            val x = xRange
            val y = yRange
            val range =
                if (format != null && x != null && y != null) {
                    CoordinateRange(x.first, x.second, y.first, y.second).takeIf { it.isValid }
                } else {
                    null
                }
            return DescriptorInfo(format, range)
        }

        private fun snapshotGlobals(): GlobalState =
            GlobalState(
                usagePage = usagePage,
                logicalMinRaw = logicalMinRaw,
                logicalMinBytes = logicalMinBytes,
                logicalMaxRaw = logicalMaxRaw,
                logicalMaxBytes = logicalMaxBytes,
                reportSize = reportSize,
            )

        private fun restoreGlobals(state: GlobalState) {
            usagePage = state.usagePage
            logicalMinRaw = state.logicalMinRaw
            logicalMinBytes = state.logicalMinBytes
            logicalMaxRaw = state.logicalMaxRaw
            logicalMaxBytes = state.logicalMaxBytes
            reportSize = state.reportSize
        }

        private fun collection() {
            val parentDigitizer = collections.peekLast() ?: false
            val insideDigitizer = parentDigitizer || hasUsagePage(0x0D)
            collections.addLast(insideDigitizer)
            if (insideDigitizer && hasUsage(0x0D, 0x22)) fingerCollections++
        }

        private fun input(flags: Int) {
            if (!(collections.peekLast() ?: false)) return
            val data = (flags and 0x01) == 0
            val variable = (flags and 0x02) != 0
            val absolute = (flags and 0x04) == 0
            if (!data || !variable || !absolute || reportSize != 16) return
            val min = signedValue(logicalMinRaw, logicalMinBytes)
            val max = logicalMaxValue(min)
            val hasX = hasUsage(0x01, 0x30)
            val hasY = hasUsage(0x01, 0x31)
            if (hasX || hasY) has16BitAbsoluteXy = true
            if (hasX && xRange == null) xRange = min to max
            if (hasY && yRange == null) yRange = min to max
        }

        private fun logicalMaxValue(min: Int): Int =
            if (min < 0) {
                signedValue(logicalMaxRaw, logicalMaxBytes)
            } else {
                unsignedValue(logicalMaxRaw, logicalMaxBytes)
            }

        private fun commitUsageRange() {
            val min = usageMinimum ?: return
            val max = usageMaximum ?: return
            val page = if (min.page == max.page) min.page else usagePage
            usageRanges += UsageRange(page, minOf(min.id, max.id), maxOf(min.id, max.id))
        }

        private fun clearLocal() {
            usages.clear()
            usageRanges.clear()
            usageMinimum = null
            usageMaximum = null
        }

        private fun addUsage(
            value: Int,
            dataBytes: Int,
        ) {
            usages += usageOf(value, dataBytes)
        }

        private fun usageOf(
            value: Int,
            dataBytes: Int,
        ): Usage {
            val extendedPage = if (dataBytes >= 4) (value ushr 16) and 0xFFFF else 0
            val page = if (extendedPage != 0) extendedPage else usagePage
            return Usage(page, value and 0xFFFF)
        }

        private fun hasUsage(
            page: Int,
            id: Int,
        ): Boolean =
            usages.any { it.page == page && it.id == id } ||
                usageRanges.any { it.page == page && id in it.min..it.max }

        private fun hasUsagePage(page: Int): Boolean = usages.any { it.page == page } || usageRanges.any { it.page == page }

        private fun readValue(
            offset: Int,
            dataBytes: Int,
        ): Int {
            var value = 0
            for (index in 0 until dataBytes) {
                value = value or ((descriptor[offset + index].toInt() and 0xFF) shl (8 * index))
            }
            return value
        }
    }

    private fun signedValue(
        value: Int,
        dataBytes: Int,
    ): Int =
        when (dataBytes) {
            1 -> value.toByte().toInt()
            2 -> value.toShort().toInt()
            4 -> value
            else -> 0
        }

    private fun unsignedValue(
        value: Int,
        dataBytes: Int,
    ): Int =
        when (dataBytes) {
            1 -> value and 0xFF
            2 -> value and 0xFFFF
            else -> value
        }

    private fun signedAxis(
        value: Int,
        minimum: Int,
    ): Int = if (minimum < 0 && value > 0x7FFF) value - 0x10000 else value

    /**
     * 解析触摸报文。
     * @param format 描述符判定的格式；null 时按报文长度回退（5B=单指，≥12B=多槽）
     */
    fun parse(
        report: ByteArray,
        format: Format? = null,
    ): List<Contact>? {
        val resolved =
            format ?: when {
                report.size == 5 -> Format.SINGLE_ABSOLUTE
                report.size >= SLOTS * BYTES_PER_FINGER -> Format.MULTI_SLOT
                else -> return null
            }
        return when (resolved) {
            Format.SINGLE_ABSOLUTE -> parseSingleTouch(report)
            Format.MULTI_SLOT -> parseMultiSlot(report)
        }
    }

    /** 兼容旧调用点：按 uuid 选择解析器（描述符不可得时的回退路径）。 */
    fun parseByUuid(
        uuid: String?,
        report: ByteArray,
    ): List<Contact>? =
        when (uuid) {
            TOUCH_UUID_HEX -> parseMultiSlot(report)
            // 单指设备（各车机 uuid 不同）：用报文长度自证
            else -> parse(report, format = null)
        }

    /** 多槽格式解析（DiPlay 测试台：12 字节 2 槽）。 */
    fun parseMultiSlot(report: ByteArray): List<Contact> {
        if (report.size < SLOTS * BYTES_PER_FINGER) return emptyList()
        return (0 until SLOTS).mapNotNull { slot ->
            val offset = slot * BYTES_PER_FINGER
            Contact(
                slot = slot,
                down = report[offset + 1].toInt() and 0xFF == 1,
                xPixels = readU16Le(report, offset + 2),
                yPixels = readU16Le(report, offset + 4),
            )
        }
    }

    /** 单指绝对坐标：5 字节 [tip 1bit][X u16LE][Y u16LE]。 */
    fun parseSingleTouch(report: ByteArray): List<Contact> {
        if (report.size < 5) return emptyList()
        return listOf(
            Contact(
                slot = 0,
                down = report[0].toInt() and 0x01 != 0,
                xPixels = readU16Le(report, 1),
                yPixels = readU16Le(report, 3),
            ),
        )
    }

    private fun readU16Le(
        source: ByteArray,
        offset: Int,
    ): Int = (source[offset].toInt() and 0xFF) or ((source[offset + 1].toInt() and 0xFF) shl 8)
}
