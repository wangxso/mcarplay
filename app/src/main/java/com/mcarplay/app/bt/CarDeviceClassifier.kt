package com.mcarplay.app.bt

/**
 * 「这条 ACL 是不是车机」的纯判定（[CarBluetoothReceiver] 用；无 Android 依赖，便于单测）。
 *
 * 顺序：
 * 1. 选定了目标车机：只认目标地址（大小写不敏感），其余一律不是。
 * 2. 未选目标且系统给出了设备类别（Class of Device）：
 *    - 音视频大类下的「车载音响 0x0420」「免提 0x0408」直接认作车机——真车蓝牙名五花八门
 *      （2026-11-03/04 远程日志：奇瑞 `Cloudrive-023564`、大众 `VW BT 7094`、`i8`），
 *      关键词永远列不全，类别更可靠；
 *    - 音视频大类的其它小类（耳机 0x0404、头戴 0x0418 等）与可穿戴大类（手表）直接排除，
 *      即使名字碰巧含关键词（如 `… Buds Mini`）。
 * 3. 其余（手机 0x020C、未分类 0x1F00、电脑、类别未知）按名称关键词兜底：
 *    测试台接收端常跑在手机或电脑上，不能按类别一刀切。
 */
object CarDeviceClassifier {
    /** `BluetoothClass.getDeviceClass()` 的有效位（大类 + 小类，不含服务位）。 */
    private const val DEVICE_CLASS_MASK = 0x1FFC

    /** `BluetoothClass.Device.Major` 掩码。 */
    private const val MAJOR_MASK = 0x1F00

    /** `BluetoothClass.Device.Major.AUDIO_VIDEO`。 */
    const val MAJOR_AUDIO_VIDEO = 0x0400

    /** `BluetoothClass.Device.Major.WEARABLE`（手表等）。 */
    const val MAJOR_WEARABLE = 0x0700

    /** `BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO`。 */
    const val AUDIO_VIDEO_CAR_AUDIO = 0x0420

    /** `BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE`。 */
    const val AUDIO_VIDEO_HANDSFREE = 0x0408

    /** 未选目标且类别不确定时的兜底：常见车机蓝牙名关键词（真车 + 测试台）。 */
    val CAR_KEYWORDS =
        listOf(
            "BMW",
            "MINI",
            "AUDI",
            "PORSCHE",
            "MERCEDES",
            "BENZ",
            "VOLVO",
            "CARPLAY",
            // 奇瑞 Cloudrive 车机（2026-11-03 远程日志 `Cloudrive-023564`）
            "CLOUDRIVE",
            // 大众（2026-11-04 远程日志 `VW BT 7094`）
            "VW BT",
        )

    /**
     * 等级 1 增强识别用的净室车企/车机常用命名（仅在类别未知或未分类且开启增强识别时作为兜底，
     * 音频耳机与手表仍严格被类别排除）。
     */
    val ENHANCED_CAR_KEYWORDS =
        listOf(
            "CAR MULTIMEDIA",
            "HANDSFREELINK",
            "UCONNECT",
            "MYLINK",
            "SYNC",
            "MY-CAR",
            "MIB",
            "CARLINK",
            "CARLETTER",
            "OTTOCAST",
            "AIBOX",
            "HONDA",
            "TOYOTA",
            "LEXUS",
            "NISSAN",
            "MAZDA",
            "SUBARU",
            "FORD",
            "CHEVY",
            "CADILLAC",
            "BUICK",
            "HYUNDAI",
            "KIA",
            "GEELY",
            "BYD",
            "HAVAL",
            "CHERY",
            "CHANGAN",
            "ROEWE",
            "LYNK",
            "ZEEKR",
            "TESLA",
        )

    private val ENHANCED_CAR_PATTERNS =
        ENHANCED_CAR_KEYWORDS.map { keyword ->
            Regex("(?<![\\p{L}])${Regex.escape(keyword)}(?![\\p{L}])", RegexOption.IGNORE_CASE)
        }

    internal fun matchesEnhancedCarName(label: String): Boolean = ENHANCED_CAR_PATTERNS.any { it.containsMatchIn(label) }

    /**
     * 公开 IEEE 注册的常见车载 Tier-1 方案商 OUI 前缀（净室整理，用于无名称或未分类 CoD 时的弱先验）。
     */
    val AUTOMOTIVE_OUIS =
        setOf(
            // Harman / Becker Automotive
            "00:0A:08",
            "00:18:6B",
            "9C:DF:03",
            // Alpine Electronics
            "00:08:7C",
            "00:1B:C1",
            // Robert Bosch
            "00:1C:C0",
            "44:4E:6D",
            // Denso
            "00:1A:7D",
            "38:C0:96",
            // Continental Automotive
            "00:26:B4",
            "A4:08:EA",
            // Clarion
            "00:18:13",
            // Alps Alpine
            "00:0D:18",
            "00:21:4F",
            // Panasonic Automotive
            "00:17:C8",
            "B4:EC:02",
            // Visteon
            "00:0E:9F",
            // Aptiv / Delphi
            "00:14:9A",
            // Magneti Marelli
            "00:24:33",
            // Desay SV Automotive
            "E4:95:6E",
        )

    /** 提取标准大写 OUI 前缀（`XX:XX:XX`）；格式非法返回 null。 */
    fun normalizeOui(address: String?): String? {
        if (address.isNullOrBlank()) return null
        val cleaned = address.trim().uppercase(java.util.Locale.ROOT)
        val parts = cleaned.split(':')
        if (parts.size < 3) return null
        val oui = parts.take(3).joinToString(":")
        if (oui.length != 8) return null
        return oui.takeIf { token ->
            token.all { ch -> ch == ':' || ch in '0'..'9' || ch in 'A'..'F' }
        }
    }

    /** 是否命中公开注册的车载 Tier-1 OUI 前缀。 */
    fun isKnownAutomotiveOui(address: String?): Boolean = normalizeOui(address) in AUTOMOTIVE_OUIS

    /**
     * @param targetAddress 用户选定的目标车机地址；null = 未选定
     * @param deviceClass `BluetoothClass.getDeviceClass()`；null = 系统未给出/无权限
     * @param enhancedMatching 是否启用等级 1 增强识别（扩展净室关键词 + 车载 OUI 兜底）
     */
    fun isCarDevice(
        targetAddress: String?,
        address: String,
        name: String?,
        deviceClass: Int?,
        enhancedMatching: Boolean = false,
    ): Boolean {
        if (targetAddress != null) return address.equals(targetAddress, ignoreCase = true)
        if (deviceClass != null) {
            val cls = deviceClass and DEVICE_CLASS_MASK
            if (cls == AUDIO_VIDEO_CAR_AUDIO || cls == AUDIO_VIDEO_HANDSFREE) return true
            val major = cls and MAJOR_MASK
            if (major == MAJOR_AUDIO_VIDEO || major == MAJOR_WEARABLE) return false
        }
        val label = name?.takeIf { it.isNotBlank() }
        if (label != null && CAR_KEYWORDS.any { label.contains(it, ignoreCase = true) }) return true
        if (!enhancedMatching) return false
        if (label != null && matchesEnhancedCarName(label)) return true
        return isKnownAutomotiveOui(address)
    }

    /** 日志用：`0x0420` 形式。 */
    fun describeClass(deviceClass: Int?): String =
        deviceClass?.let { String.format(java.util.Locale.ROOT, "0x%04X", it and DEVICE_CLASS_MASK) } ?: "?"
}
