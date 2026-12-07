package com.mcarplay.app.input

import android.view.KeyEvent

/**
 * 车机 Consumer Control HID 报告 → Android 媒体键。
 *
 * 车机/方向盘媒体键在 CarPlay 里走 HID 通路（不是 AirPlay 事件命令），设备通常是
 * `eso_playback`（奥迪 `/info` hidDevices[0]，uuid=0）。
 *
 * **报文字节是 Usage 数组的下标，不是 Usage ID**（2026-10-17 实测定谳）：
 * 奥迪描述符 `LogicalMin 0 / LogicalMax 8 + ReportSize 8 + ReportCount 1 +
 * Input(Data,Array,Abs)`，Usage 列表按序声明 9 项（0x0000、0xB0、0xB1、0xB3、0xB4、
 * 0xB5、0xB6、0xB9、0xBC）——Array 语义下 1 字节报告给出的是「第几项」。
 * 实测：按下「下一首」收到 0x05、按下「上一首」收到 0x06，分别对应 usages[5]=0xB5、
 * usages[6]=0xB6；若把字节直接当 Usage ID 会得到 0x05/0x06 → 无对应键（原先的 bug）。
 *
 * 因此这里**解析设备自带的 HID 描述符**得到 Usage 数组顺序（不写死某一台车机），
 * 再按下标取值；描述符不可用时回退「字节即 Usage ID」的直读语义。
 */
object ConsumerKeys {
    const val USAGE_AC_BACK = 0x224

    /** Consumer 页面（Generic Desktop 之外最常用的多媒体页）。 */
    private const val USAGE_PAGE_CONSUMER = 0x0C

    /**
     * 描述符中单个带 Consumer 语义的 Input 字段（HID 1.11 规范）。
     *
     * @param reportId Report ID（描述符未使用 Report ID 时为 0）
     * @param bitOffset 字段在报文主体（去掉可选 1B Report ID 后）中的起始 bit 偏移
     * @param reportSize 每个元素占用的 bit 数（8 / 16 / 1 等）
     * @param reportCount 字段包含的元素数量
     * @param isArray true=Array（报文值减去 logicalMin 为下标）；false=Variable（逐元素位图/值）
     * @param logicalMin 逻辑最小值（已按有符号整数解码）
     * @param slotUsages 按槽位排列的 Consumer Usage（非 Consumer 槽位为 0）
     * @param usageRange 由 UsageMin..UsageMax 声明的连续 Usage 范围（避免大范围展开内存开销）
     */
    data class InputField(
        val reportId: Int,
        val bitOffset: Int,
        val reportSize: Int,
        val reportCount: Int,
        val isArray: Boolean,
        val logicalMin: Int,
        val slotUsages: List<Int>,
        val usageRange: IntRange? = null,
    ) {
        internal fun resolveArray(rawValue: Int): Int? {
            if (rawValue == 0) return null
            val index = rawValue - logicalMin
            if (index < 0) return null
            val usage =
                usageRange?.let { range ->
                    val candidate = range.first + index
                    if (candidate <= range.last) candidate else null
                } ?: slotUsages.getOrNull(index)
            return usage?.takeIf { it != 0 }
        }

        internal fun usageForVariableSlot(slotIndex: Int): Int? =
            (
                usageRange?.let { range ->
                    val candidate = range.first + slotIndex
                    if (candidate <= range.last) candidate else null
                } ?: slotUsages.getOrNull(slotIndex)
            )?.takeIf { it != 0 }
    }

    /**
     * 一台 HID 设备的 Consumer 键映射。
     *
     * 支持多字段、任意 bitOffset、Report ID 前缀、LogicalMin 偏移与嵌套 Collection。
     *
     * @param usages 声明的 Consumer Usage 列表（保留向后兼容与结构摘要）
     * @param isArray 主模式是否为 Array（true=报文值是 usages 下标；false=位图/Variable）
     * @param fields 解析出的全部 Consumer Input 字段（按出现顺序）
     * @param hasReportIds 描述符是否启用了 1 字节 Report ID 前缀
     */
    class KeyMap internal constructor(
        val usages: List<Int>,
        val isArray: Boolean,
        val fields: List<InputField>,
        val hasReportIds: Boolean,
        private val declaredReportIds: Set<Int>,
    ) {
        constructor(
            usages: List<Int>,
            isArray: Boolean,
        ) : this(
            usages = usages,
            isArray = isArray,
            fields =
                if (usages.isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        InputField(
                            reportId = 0,
                            bitOffset = 0,
                            reportSize = if (isArray) 8 else 1,
                            reportCount = if (isArray) 1 else usages.size,
                            isArray = isArray,
                            logicalMin = 0,
                            slotUsages = usages,
                        ),
                    )
                },
            hasReportIds = false,
            declaredReportIds = emptySet(),
        )

        private fun reportLayout(report: ByteArray): Pair<Int, Int>? {
            if (!hasReportIds) return 0 to 0
            if (report.isEmpty()) return null
            val first = report[0].toInt() and 0xFF
            if (first in declaredReportIds && report.size > 1) return first to 1
            val consumerReportIds = fields.map { it.reportId }.filter { it != 0 }.distinct()
            // 非规范接收端可能声明 Report ID 却发送无前缀负载；单字节报文不可能是合法的
            // “只有 Report ID、没有数据”的 Consumer 输入，因此仅在 Consumer Report ID 唯一时回退。
            if (consumerReportIds.size == 1 && (first !in declaredReportIds || report.size == 1)) {
                return consumerReportIds.single() to 0
            }
            return null
        }

        /** 报告值 → Usage ID；0 或越界返回 null（0 = 无按键/释放）。 */
        fun usageFor(reportValue: Int): Int? {
            if (reportValue == 0) return null
            val arrayField = fields.firstOrNull { it.isArray }
            if (arrayField != null) return arrayField.resolveArray(reportValue)
            return if (!isArray) reportValue else usages.getOrNull(reportValue)?.takeIf { it != 0 }
        }

        /** 用于诊断摘要的脱敏结构描述（不含原始 hex）。 */
        fun describe(): String {
            val modes =
                fields
                    .map { if (it.isArray) "Array" else "Var" }
                    .distinct()
                    .joinToString("+")
                    .ifEmpty { "-" }
            val rids = fields.map { it.reportId }.filter { it != 0 }.distinct()
            return "fields=${fields.size}($modes) usages=${usages.size}" +
                if (rids.isNotEmpty()) " reportIds=${rids.joinToString(",")}" else ""
        }

        /**
         * 判断 [report] 内 [byteIndex]（含可选 1B Report ID 前缀）处发生变化的 [changedBitMask]
         * 是否完全落在 1-bit Variable（非 Array）输入字段内；复合描述符含 Array 字段时不误判为位图。
         */
        fun isVariableBitField(
            report: ByteArray,
            byteIndex: Int,
            changedBitMask: Int,
        ): Boolean {
            if (changedBitMask == 0 || report.isEmpty()) return false
            val (reportId, payloadStartByte) = reportLayout(report) ?: return false
            if (byteIndex < payloadStartByte || byteIndex >= report.size) return false
            for (bit in 0 until 8) {
                if ((changedBitMask and (1 shl bit)) == 0) continue
                val absBit = (byteIndex - payloadStartByte) * 8 + bit
                val inVariableBitField =
                    fields.any { field ->
                        field.reportId == reportId &&
                            !field.isArray &&
                            field.reportSize == 1 &&
                            absBit >= field.bitOffset &&
                            absBit < field.bitOffset + field.reportSize * field.reportCount
                    }
                if (!inVariableBitField) return false
            }
            return true
        }

        /**
         * HID 报文 → 本次**按下**的 Usage 集合。
         *
         * 两种报告语义必须分开，混用会一个键都点不出来：
         *  - Array（`81 00`）：字节/字值是 usages 下标（减去 LogicalMin）；
         *  - Variable / 位图（`81 02`）：每个 usage 按声明的 bitOffset 与 reportSize 解码。
         *
         * 本田 HFT（Alpine 8A250-30A）的 StartHID 描述符正是位图：
         * `… 75 01 95 05 09 B0 09 B1 09 B5 09 B6 09 B9 81 02 …` → 1 字节报告，
         * bit0=播放(0xB0)、bit1=暂停(0xB1)、bit2=下一首(0xB5)、bit3=上一首(0xB6)、
         * bit4=随机播放(0xB9)；报告 0x04 = 下一首、0x00 = 全部松开。
         */
        fun usagesFor(report: ByteArray): List<Int> {
            if (report.isEmpty()) return emptyList()
            val (reportId, payloadStartByte) = reportLayout(report) ?: return emptyList()
            val pressed = ArrayList<Int>(4)
            for (field in fields) {
                if (field.reportId != reportId) continue
                for (slot in 0 until field.reportCount) {
                    val value =
                        readUnsignedBits(
                            bytes = report,
                            payloadStartByte = payloadStartByte,
                            bitOffset = field.bitOffset + slot * field.reportSize,
                            bitCount = field.reportSize,
                        ) ?: break
                    if (field.isArray) {
                        val usage = field.resolveArray(value)
                        if (usage != null) pressed += usage
                    } else if (value != 0) {
                        val usage = field.usageForVariableSlot(slot)
                        if (usage != null) pressed += usage
                    }
                }
            }
            return pressed
        }
    }

    private data class GlobalState(
        val usagePage: Int = 0,
        val logicalMin: Int = 0,
        val reportSize: Int = 0,
        val reportCount: Int = 0,
        val reportId: Int = 0,
    )

    private fun readUnsignedBits(
        bytes: ByteArray,
        payloadStartByte: Int,
        bitOffset: Int,
        bitCount: Int,
    ): Int? {
        if (bitCount <= 0 || bitCount > 32) return null
        val endBit = bitOffset + bitCount
        val requiredBytes = payloadStartByte + (endBit + 7) / 8
        if (requiredBytes > bytes.size) return null
        var result = 0
        for (bit in 0 until bitCount) {
            val absBit = bitOffset + bit
            val byteIdx = payloadStartByte + (absBit ushr 3)
            val bitVal = (bytes[byteIdx].toInt() ushr (absBit and 0x07)) and 0x01
            result = result or (bitVal shl bit)
        }
        return result
    }

    private fun signExtend(
        value: Int,
        dataBytes: Int,
    ): Int =
        when (dataBytes) {
            1 -> value.toByte().toInt()
            2 -> value.toShort().toInt()
            else -> value
        }

    /**
     * 按 USB HID 1.11 规范解析描述符里的 Consumer Input 字段。
     *
     * 支持：
     * - 全局状态栈（Push / Pop）与 Report ID（0x85）
     * - 嵌套 Logical/Physical/Application Collection
     * - 同页或混页 Input 字段的精确 bit 偏移累计（含 Constant 补齐与非 Consumer 前置字段）
     * - Array 的 Logical Minimum 偏移与 Usage Minimum / Maximum 范围
     * - 4 字节扩展 Usage（高 16 位为 Usage Page）与长条目跳过（0xFE）
     *
     * 描述符不含 Consumer Input 字段时返回 null。
     */
    fun parseDescriptor(descriptor: ByteArray): KeyMap? {
        var index = 0
        var global = GlobalState()
        val globalStack = ArrayList<GlobalState>()
        val bitOffsets = HashMap<Int, Int>()
        var hasReportIds = false

        val localUsages = ArrayList<Pair<Int, Int>>()
        var usageMin: Pair<Int, Int>? = null
        var usageMax: Pair<Int, Int>? = null

        val fields = ArrayList<InputField>()
        val summaryUsages = ArrayList<Int>()
        val declaredReportIds = LinkedHashSet<Int>()

        fun clearLocal() {
            localUsages.clear()
            usageMin = null
            usageMax = null
        }

        fun resolveUsagePair(
            rawValue: Int,
            dataBytes: Int,
        ): Pair<Int, Int> {
            val extendedPage = if (dataBytes == 4) (rawValue ushr 16) and 0xFFFF else 0
            val page = if (extendedPage != 0) extendedPage else global.usagePage
            val usage = if (dataBytes == 4) rawValue and 0xFFFF else rawValue
            return page to usage
        }

        while (index < descriptor.size) {
            val prefix = descriptor[index].toInt() and 0xFF
            if (prefix == 0xFE) {
                // HID 长条目：0xFE, bDataSize, bLongItemTag, data...
                if (index + 2 >= descriptor.size) break
                val longSize = descriptor[index + 1].toInt() and 0xFF
                if (index + 3 + longSize > descriptor.size) break
                index += 3 + longSize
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
            var value = 0
            for (offset in 0 until dataBytes) {
                value = value or ((descriptor[index + 1 + offset].toInt() and 0xFF) shl (8 * offset))
            }
            index += 1 + dataBytes

            when (type) {
                // 全局项（Global）
                1 -> {
                    when (tag) {
                        0x0 -> global = global.copy(usagePage = value)
                        0x1 -> global = global.copy(logicalMin = signExtend(value, dataBytes))
                        0x7 -> global = global.copy(reportSize = value)
                        0x8 -> {
                            val rid = value and 0xFF
                            if (rid != 0) {
                                hasReportIds = true
                                declaredReportIds += rid
                            }
                            global = global.copy(reportId = rid)
                        }
                        0x9 -> global = global.copy(reportCount = value)
                        0xA -> globalStack += global
                        0xB -> if (globalStack.isNotEmpty()) global = globalStack.removeAt(globalStack.lastIndex)
                    }
                }
                // 局部项（Local）
                2 -> {
                    when (tag) {
                        0x0 -> localUsages += resolveUsagePair(value, dataBytes)
                        0x1 -> usageMin = resolveUsagePair(value, dataBytes)
                        0x2 -> usageMax = resolveUsagePair(value, dataBytes)
                    }
                }
                // 主项（Main）：仅标准 Main tag（0x8..0xC）会重置 Local 状态，忽略 0x00/0x02 等保留字节
                0 -> {
                    when (tag) {
                        0x8 -> {
                            val isConstant = (value and 0x01) != 0
                            val isArray = (value and 0x02) == 0
                            val count = if (global.reportCount > 0) global.reportCount else 1
                            val itemSize =
                                when {
                                    global.reportSize > 0 -> global.reportSize
                                    isArray -> 8
                                    else -> 1
                                }
                            val currentBitOffset = bitOffsets.getOrDefault(global.reportId, 0)
                            if (!isConstant) {
                                val minPair = usageMin
                                val maxPair = usageMax
                                if (minPair != null &&
                                    maxPair != null &&
                                    minPair.first == USAGE_PAGE_CONSUMER &&
                                    maxPair.first == USAGE_PAGE_CONSUMER &&
                                    maxPair.second >= minPair.second
                                ) {
                                    val range = minPair.second..maxPair.second
                                    val expanded =
                                        if (range.last - range.first <= 64) {
                                            range.toList()
                                        } else {
                                            emptyList()
                                        }
                                    fields +=
                                        InputField(
                                            reportId = global.reportId,
                                            bitOffset = currentBitOffset,
                                            reportSize = itemSize,
                                            reportCount = count,
                                            isArray = isArray,
                                            logicalMin = global.logicalMin,
                                            slotUsages = expanded,
                                            usageRange = if (expanded.isEmpty()) range else null,
                                        )
                                    summaryUsages += expanded
                                } else if (localUsages.any { it.first == USAGE_PAGE_CONSUMER }) {
                                    val slots =
                                        localUsages.map { (page, usage) ->
                                            if (page == USAGE_PAGE_CONSUMER) usage else 0
                                        }
                                    val consumerDeclared =
                                        localUsages.filter { it.first == USAGE_PAGE_CONSUMER }.map { it.second }
                                    fields +=
                                        InputField(
                                            reportId = global.reportId,
                                            bitOffset = currentBitOffset,
                                            reportSize = itemSize,
                                            reportCount = count,
                                            isArray = isArray,
                                            logicalMin = global.logicalMin,
                                            slotUsages = slots,
                                        )
                                    summaryUsages += consumerDeclared
                                }
                            }
                            bitOffsets[global.reportId] = currentBitOffset + itemSize * count
                            clearLocal()
                        }

                        0x9, 0xA, 0xB, 0xC -> clearLocal()
                    }
                }
            }
        }
        if (fields.isEmpty()) return null
        val primaryIsArray = fields.firstOrNull { !it.isArray } == null
        return KeyMap(
            usages = summaryUsages,
            isArray = primaryIsArray,
            fields = fields,
            hasReportIds = hasReportIds,
            declaredReportIds = declaredReportIds,
        )
    }

    /**
     * Usage ID → Android 媒体键；无对应键返回 0（如 Repeat、Random Play）。
     *
     * 按 HID Usage Tables 的 Consumer 页：0xB7 才是 Stop，0xB9 是 Random Play（随机播放）。
     * 早期把 0xB9 当成「停止」，方向盘上的随机键会直接停掉音乐，且多数播放器停止后
     * 不能再用「播放」恢复——随机播放在 Android 没有标准媒体键，宁可忽略。
     * 0xCD（Play/Pause 切换）是单键车型最常见的播放键，映射到 PLAY_PAUSE。
     */
    fun keyCodeFor(usage: Int): Int =
        when (usage) {
            0xB0 -> KeyEvent.KEYCODE_MEDIA_PLAY
            0xB1 -> KeyEvent.KEYCODE_MEDIA_PAUSE
            0xB3 -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            0xB4 -> KeyEvent.KEYCODE_MEDIA_REWIND
            0xB5 -> KeyEvent.KEYCODE_MEDIA_NEXT
            0xB6 -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            0xB7 -> KeyEvent.KEYCODE_MEDIA_STOP
            0xCD -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            else -> 0
        }

    /** 可读名称（日志用）。 */
    fun nameOf(usage: Int): String =
        when (usage) {
            0xB0 -> "播放"
            0xB1 -> "暂停"
            0xB3 -> "快进"
            0xB4 -> "快退"
            0xB5 -> "下一首"
            0xB6 -> "上一首"
            0xB7 -> "停止"
            0xB9 -> "随机播放"
            0xBC -> "循环"
            0xCD -> "播放/暂停"
            else -> "未知(0x%02x)".format(usage)
        }
}
