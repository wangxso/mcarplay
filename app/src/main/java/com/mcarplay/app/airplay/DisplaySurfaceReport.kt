package com.mcarplay.app.airplay

import com.mcarplay.app.carlife.CarLifeProtocol
import java.util.Locale

/**
 * `/info` 显示屏几何与「车机实际接收视频的表面」的对照（只描述，不改协商结果）。
 *
 * issue #62（奔驰 MB_E-P-4，AirPlay 480.7.4）里 `/info` 有**两套自相矛盾的几何**，
 * 共用同一个 display UUID：
 *
 * ```
 * displays[0]      heightPixels=1278  primaryInputDevice=2  type=110（输入/HID 表面）
 * displayPanels[0] heightPixels=1728  initialVideoStreams=[{uuid=<同一 UUID>}]
 * ```
 *
 * 屏幕流 SETUP 用的是 `displays[0]` 的 UUID（[AirPlayClient.uuidText]），但真正挂在
 * `initialVideoStreams` 上的面板高度不同。若车机按 panel 建立解码画布，我们按 1278
 * 编的流会「送达但不显示」。本类只把这两组几何并列写进日志，供报告判断属于哪种情况；
 * **不改变**现有协商（换成 panel 几何必须先有实车对照，见 docs/CARWITH-ENTRY-FINDINGS.md）。
 */
internal object DisplaySurfaceReport {
    /** 一组几何：宽、高与它来自 `/info` 的哪个键。 */
    data class Geometry(
        val width: Int?,
        val height: Int?,
        val source: String,
    ) {
        val text: String get() = "${width ?: "?"}x${height ?: "?"}"
    }

    /**
     * 一行对照说明。`display` = `displays[0]`；`panels` = `displayPanels`；
     * 两者高度不同时明确写出，让「流送到却没画面」的报告能一眼看到几何冲突。
     *
     * **不打印原始 display UUID**：它是接收端提供的稳定标识，`DiagnosticRedactor` 的
     * longHex 只匹配 32 位以上连续十六进制，带连字符的规范 UUID 会原样进支持报告（也会经
     * 调试桥导出）。这里只报「是否与 `displays[0]` 同一表面」：相同写「同 displays[0]」，
     * 不同则按本行首次出现顺序给 `<DISPLAY-2>` 这类**报告内别名**——既能比较各表面，
     * 又不把接收端标识写出去。
     */
    fun describe(
        display: Map<*, *>?,
        panels: List<*>?,
    ): String {
        val displayGeometry = geometryOf(display, "displays[0]")
        val displayUuid = uuidOf(display)
        val videoSurfaces = videoSurfaceGeometry(panels)
        if (displayGeometry == null && videoSurfaces.isEmpty()) {
            return "无显示屏几何（/info 未声明 displays/displayPanels）"
        }
        val head =
            buildString {
                append("displays[0]=${displayGeometry?.text ?: "缺"}")
                if (displayUuid == null) append("（无 uuid）")
                describeInitialViewArea(display)?.let { append("；$it") }
                aspectMismatchNote(display, displayGeometry)?.let { append("；$it") }
            }
        if (videoSurfaces.isEmpty()) return "$head；displayPanels 未声明可用的初始视频表面"
        // 同一表面多次出现必须拿同一个别名，否则「表面之间能否比较」就没了意义。
        val otherAliases = LinkedHashMap<String, String>()
        val panelText =
            videoSurfaces.joinToString("; ") { surface ->
                "${surface.source} uuid=${uuidLabel(surface.uuid, displayUuid, otherAliases)} ${surface.text}"
            }
        val mismatch =
            displayGeometry?.height?.let { displayHeight ->
                videoSurfaces.any { it.geometry.height != null && it.geometry.height != displayHeight }
            } ?: false
        return "$head；车机视频表面：$panelText" +
            if (mismatch) "（与 displays[0] 高度不同——按 displays 发送的流可能落在不显示的面板上）" else ""
    }

    /**
     * C4-0 observe-only capability snapshot for `/info`: summarizes PPID, sourceVersion,
     * model/manufacturer/firmware, physical dimensions (mm), `viewAreas`, `displayPanels`
     * (via [describe] UUID aliasing), and optional final canvas dimensions without exposing
     * raw receiver UUIDs or altering display negotiation.
     */
    fun describeCapabilities(
        infoRoot: Map<*, *>?,
        canvasWidth: Int? = null,
        canvasHeight: Int? = null,
    ): String {
        if (infoRoot == null) return "无 /info 能力（infoRoot=null）"
        val displays = infoRoot["displays"] as? List<*>
        val primaryDisplay = displays?.firstOrNull() as? Map<*, *>
        val panels = infoRoot["displayPanels"] as? List<*>

        val ppid = (infoRoot["ppid"] ?: infoRoot["PPID"])?.toString()?.takeIf { it.isNotBlank() } ?: "缺"
        val sourceVersion = infoRoot["sourceVersion"]?.toString()?.takeIf { it.isNotBlank() } ?: "缺"
        val model = infoRoot["model"]?.toString()?.takeIf { it.isNotBlank() } ?: "缺"
        val manufacturer = infoRoot["manufacturer"]?.toString()?.takeIf { it.isNotBlank() } ?: "缺"
        val firmware =
            (infoRoot["firmwareRevision"] ?: infoRoot["firmwareVersion"] ?: infoRoot["fwVersion"])
                ?.toString()
                ?.takeIf { it.isNotBlank() } ?: "缺"

        val wPhys = (primaryDisplay?.get("widthPhysical") as? Number)?.toDouble()
        val hPhys = (primaryDisplay?.get("heightPhysical") as? Number)?.toDouble()
        val physText =
            if (wPhys != null && hPhys != null) {
                "${wPhys.toInt()}x${hPhys.toInt()}mm"
            } else {
                "缺"
            }

        val viewAreas = DisplayGeometry.parseViewAreas(primaryDisplay?.get("viewAreas"))
        val viewAreasText =
            if (viewAreas.isEmpty()) {
                "0"
            } else {
                viewAreas.joinToString(",", prefix = "${viewAreas.size}[", postfix = "]") {
                    "${it.width}x${it.height}@(${it.originX},${it.originY})"
                }
            }
        val surfaceSummary = describe(primaryDisplay, panels)
        val canvasText =
            if (canvasWidth != null && canvasHeight != null) {
                " canvas=${canvasWidth}x$canvasHeight"
            } else {
                ""
            }
        return "ppid=$ppid sourceVersion=$sourceVersion manufacturer=$manufacturer model=$model " +
            "firmware=$firmware physicalMm=$physText viewAreas=$viewAreasText$canvasText | $surfaceSummary"
    }

    /**
     * C4-2 observe-only shadow geometry diff line comparing [DisplayGeometry.resolve] against
     * legacy `displays[0]` dimensions without altering SETUP or exposing raw receiver UUIDs.
     */
    fun describeShadowDiff(
        infoRoot: Map<*, *>?,
        legacyWidth: Int? = null,
        legacyHeight: Int? = null,
    ): String {
        if (infoRoot == null) return "legacy=${legacyWidth ?: "?"}x${legacyHeight ?: "?"} shadow=缺 diff=missing_display"
        val primaryDisplay = (infoRoot["displays"] as? List<*>)?.firstOrNull() as? Map<*, *>
        val panels = infoRoot["displayPanels"] as? List<*>
        val displayGeometry = geometryOf(primaryDisplay, "displays[0]")
        val rawPixelW = displayGeometry?.width
        val rawPixelH = displayGeometry?.height
        val panelHeightMismatch = hasPanelHeightMismatch(primaryDisplay, panels)

        val resolvedLegacyW = legacyWidth ?: rawPixelW?.takeIf { it >= MIN_DIMENSION }
        val resolvedLegacyH = legacyHeight ?: rawPixelH?.takeIf { it >= MIN_DIMENSION }
        val input =
            if (rawPixelW != null && rawPixelH != null) {
                DisplayGeometry.DisplayInput(
                    pixelWidth = rawPixelW,
                    pixelHeight = rawPixelH,
                    physicalWidthMm = (primaryDisplay?.get("widthPhysical") as? Number)?.toDouble(),
                    physicalHeightMm = (primaryDisplay?.get("heightPhysical") as? Number)?.toDouble(),
                    rotationDegrees = rotationOf(primaryDisplay),
                    viewAreas = DisplayGeometry.parseViewAreas(primaryDisplay?.get("viewAreas")),
                    initialViewAreaIndex = initialViewAreaIndex(primaryDisplay),
                )
            } else {
                null
            }
        val comparison =
            DisplayGeometry.compareShadow(
                input = input,
                legacyWidth = resolvedLegacyW,
                legacyHeight = resolvedLegacyH,
                panelHeightMismatch = panelHeightMismatch,
            )
        val legacyText =
            if (comparison.legacyWidth != null && comparison.legacyHeight != null) {
                "${comparison.legacyWidth}x${comparison.legacyHeight}"
            } else {
                "缺"
            }
        val resolved = comparison.resolved
        val diffText = if (comparison.diffs.isEmpty()) "none" else comparison.diffs.joinToString(",")
        if (resolved == null) {
            return "legacy=$legacyText shadow=缺 diff=$diffText"
        }
        val aspectText = String.format(Locale.US, "%.3f", resolved.aspectCorrection)
        val viewAreaText =
            resolved.activeViewArea?.let { " viewArea=${it.width}x${it.height}@(${it.originX},${it.originY})" }.orEmpty()
        val fallbackText =
            if (resolved.fallbackReasons.isNotEmpty()) {
                " fallback=[${resolved.fallbackReasons.joinToString(",")}]"
            } else {
                ""
            }
        return "legacy=$legacyText shadow=${resolved.squaredWidth}x${resolved.squaredHeight} " +
            "scale=${resolved.recommendedScale}x aspect=$aspectText rot=${resolved.effectiveRotationDegrees}" +
            "$viewAreaText$fallbackText diff=$diffText"
    }

    /**
     * C4-3: build the one effective stream geometry shared by display negotiation and HID input.
     *
     * Returns null when `/info displays[0]` has no usable pixel geometry, when the same-UUID
     * `displayPanels` video surface disagrees with `displays[0]`, or when the dimensions are
     * outside the encoder budget. In all of those cases the caller must keep the current
     * negotiation and touch mapping: a paired switch is only safe when the video surface is
     * unambiguous. Physical size is optional ([DisplayGeometry.resolve] falls back to raw pixels).
     */
    fun streamGeometry(
        display: Map<*, *>?,
        panels: List<*>?,
        displayUuid: String?,
    ): DisplayGeometry.StreamGeometry? {
        val width = validDimension(display?.get("widthPixels")) ?: return null
        val height = validDimension(display?.get("heightPixels")) ?: return null
        if (!validGeometry(width, height)) return null
        // Any same-UUID video surface that is unusable or disagrees with displays[0] makes the
        // video surface ambiguous; a paired video/input switch is only safe when it is unique.
        if (hasAmbiguousVideoSurface(displayUuid, width, height, panels)) return null
        val input =
            DisplayGeometry.DisplayInput(
                pixelWidth = width,
                pixelHeight = height,
                physicalWidthMm = (display?.get("widthPhysical") as? Number)?.toDouble(),
                physicalHeightMm = (display?.get("heightPhysical") as? Number)?.toDouble(),
                rotationDegrees = rotationOf(display),
                viewAreas = DisplayGeometry.parseViewAreas(display?.get("viewAreas")),
                initialViewAreaIndex = initialViewAreaIndex(display),
            )
        val resolved = DisplayGeometry.resolve(input, useInitialViewArea = true)
        val activeViewArea = resolved.activeViewArea
        // View areas live in the pre-rotation raw displays[0] frame. Anything extending past that
        // frame cannot be interpreted safely, so keep the current geometry instead of guessing.
        if (activeViewArea != null &&
            (
                activeViewArea.originX.toLong() + activeViewArea.width > width ||
                    activeViewArea.originY.toLong() + activeViewArea.height > height
            )
        ) {
            return null
        }
        // The encoded canvas is the exact value screen negotiation requests; validate it with the
        // same CarWith request budget the encoder path uses. An over-budget canvas returns null so
        // video and touch both stay on the current baseline instead of diverging.
        val encoded =
            CarLifeProtocol.vehicleResolutionRequestFor(resolved.squaredWidth, resolved.squaredHeight)
                ?: return null
        return DisplayGeometry.buildStreamGeometry(
            input = input,
            displayWidth = width,
            displayHeight = height,
            encodedWidth = encoded.first,
            encodedHeight = encoded.second,
            useInitialViewArea = true,
        )
    }

    /**
     * The canvas that screen negotiation should request: the effective geometry when the
     * experiment produced a valid snapshot, otherwise the legacy value unchanged.
     */
    fun effectiveStreamSize(
        legacyWidth: Int,
        legacyHeight: Int,
        geometry: DisplayGeometry.StreamGeometry?,
    ): Pair<Int, Int> = if (geometry != null) geometry.encodedWidth to geometry.encodedHeight else legacyWidth to legacyHeight

    /** One PII-free diagnostic line for the C4-3 snapshot. */
    fun describeStreamGeometry(geometry: DisplayGeometry.StreamGeometry?): String = geometry?.describe() ?: "缺"

    private fun rotationOf(display: Map<*, *>?): Int =
        ((display?.get("rotation") ?: display?.get("rotationDegrees")) as? Number)?.toInt() ?: 0

    private fun initialViewAreaIndex(display: Map<*, *>?): Int? {
        val raw = display?.get("initialViewArea") as? Number ?: return null
        val value = raw.toDouble()
        // Reject fractional values and Int truncation (e.g. 4294967296L would silently become 0).
        if (!value.isFinite() || value % 1.0 != 0.0 || value < 0.0 || value > Int.MAX_VALUE.toDouble()) return null
        return value.toInt()
    }

    /**
     * All video surfaces that claim to be this display must agree with `displays[0]`.
     *
     * A same-UUID surface with missing/invalid geometry, a different size, or a mixed stream list
     * makes the video surface ambiguous. The caller then keeps the current negotiation and touch
     * mapping rather than pairing one guess with the other side.
     */
    private fun hasAmbiguousVideoSurface(
        displayUuid: String?,
        displayWidth: Int,
        displayHeight: Int,
        panels: List<*>?,
    ): Boolean {
        if (displayUuid == null || panels == null) return false
        for (entry in panels) {
            val panel = entry as? Map<*, *> ?: continue
            val streams = (panel["initialVideoStreams"] as? List<*>).orEmpty()
            if (streams.isEmpty()) continue
            val streamUuids = streams.map { uuidOf(it as? Map<*, *>) }.filterNotNull()
            val pointsHere =
                if (streamUuids.isNotEmpty()) {
                    streamUuids.any { it == displayUuid }
                } else {
                    uuidOf(panel) == displayUuid
                }
            if (!pointsHere) continue
            // A stream list naming both this display and another one cannot be interpreted safely.
            if (streamUuids.isNotEmpty() && !streamUuids.all { it == displayUuid }) return true
            val panelWidth = validDimension(panel["widthPixels"]) ?: return true
            val panelHeight = validDimension(panel["heightPixels"]) ?: return true
            if (!validGeometry(panelWidth, panelHeight)) return true
            if (panelWidth != displayWidth || panelHeight != displayHeight) return true
        }
        return false
    }

    private fun hasPanelHeightMismatch(
        display: Map<*, *>?,
        panels: List<*>?,
    ): Boolean {
        val height = geometryOf(display, "displays[0]")?.height ?: return false
        return videoSurfaceGeometry(panels).any { it.geometry.height != null && it.geometry.height != height }
    }

    /**
     * 表面 UUID 的可报告写法：缺失 / 与 `displays[0]` 相同 / 报告内稳定别名。
     * [otherAliases] 让同一接收端 UUID 在多个表面条目上始终得到同一个 `<DISPLAY-N>`，
     * 同时不把这个标识本身写进日志。
     */
    private fun uuidLabel(
        uuid: String?,
        displayUuid: String?,
        otherAliases: MutableMap<String, String>,
    ): String =
        when {
            uuid == null -> "缺"
            uuid == displayUuid -> "同 displays[0]"
            else -> otherAliases.getOrPut(uuid) { "<DISPLAY-${otherAliases.size + 2}>" }
        }

    /** `displayPanels[].initialVideoStreams[]` 各自指向的表面与其父面板几何。 */
    fun videoSurfaceGeometry(panels: List<*>?): List<VideoSurface> {
        if (panels == null) return emptyList()
        val out = ArrayList<VideoSurface>()
        panels.forEachIndexed { index, entry ->
            val panel = entry as? Map<*, *> ?: return@forEachIndexed
            val geometry = geometryOf(panel, "displayPanels[$index]") ?: return@forEachIndexed
            val streams = (panel["initialVideoStreams"] as? List<*>).orEmpty()
            if (streams.isEmpty()) {
                out += VideoSurface(geometry, uuid = null, source = "displayPanels[$index]")
            } else {
                streams.forEachIndexed { streamIndex, stream ->
                    val map = stream as? Map<*, *>
                    out +=
                        VideoSurface(
                            geometry,
                            uuid = uuidOf(map),
                            source = "displayPanels[$index].initialVideoStreams[$streamIndex]",
                        )
                }
            }
        }
        return out
    }

    /** 一个 `initialVideoStreams` 条目：它指向的 display UUID 与父面板几何。 */
    data class VideoSurface(
        val geometry: Geometry,
        val uuid: String?,
        val source: String = "displayPanels",
    ) {
        val text: String get() = geometry.text
    }

    /** view area 是 CarPlay 在视频画布内布局 UI 的区域。 */
    private fun describeInitialViewArea(display: Map<*, *>?): String? {
        val areas = display?.get("viewAreas") as? List<*> ?: return null
        val index =
            (display["initialViewArea"] as? Number)
                ?.toDouble()
                ?.takeIf { it >= 0 && it < areas.size && it % 1.0 == 0.0 }
                ?.toInt()
                ?: return "viewAreas=${areas.size}项，未声明有效 initialViewArea"
        val area = areas[index] as? Map<*, *>
        val width = validDimension(area?.get("widthPixels"))
        val height = validDimension(area?.get("heightPixels"))
        return "初始 UI 区域 viewAreas[$index]=${width ?: "?"}x${height ?: "?"}"
    }

    private fun aspectMismatchNote(
        display: Map<*, *>?,
        pixel: Geometry?,
    ): String? {
        val width = pixel?.width?.takeIf { it > 0 } ?: return null
        val height = pixel.height?.takeIf { it > 0 } ?: return null
        val widthMm = positiveNumber(display?.get("widthPhysical")) ?: return null
        val heightMm = positiveNumber(display?.get("heightPhysical")) ?: return null
        val relativeDifference = (width.toDouble() / height) / (widthMm / heightMm) - 1.0
        if (!relativeDifference.isFinite() || kotlin.math.abs(relativeDifference) < ASPECT_MISMATCH_THRESHOLD) return null
        val physicalWidth = widthMm.toString().removeSuffix(".0")
        val physicalHeight = heightMm.toString().removeSuffix(".0")
        return "像素/物理宽高比不一致（像素 ${pixel.text}，物理 ${physicalWidth}x${physicalHeight}mm）"
    }

    /** 取整数像素字段：bplist 解析成 Long，个别接收端给 Int。仅用于日志描述，不做有效性约束。 */
    private fun geometryOf(
        map: Map<*, *>?,
        source: String,
    ): Geometry? {
        if (map == null) return null
        val width = (map["widthPixels"] as? Number)?.toInt()
        val height = (map["heightPixels"] as? Number)?.toInt()
        if (width == null && height == null) return null
        return Geometry(width, height, source)
    }

    private fun positiveNumber(raw: Any?): Double? {
        val value = (raw as? Number)?.toDouble() ?: return null
        return value.takeIf { it.isFinite() && it > 0.0 }
    }

    /**
     * 取一个**可用**的像素尺寸：它会被写进 SETUP 并成为编码画布，因此必须先校验再转换。
     *
     * `Number.toInt()` 会静默截断超出 `Int` 范围的值（`Long.MAX_VALUE.toInt() == -1`），
     * 也会放行 0/负数；下游 `mapCarLifeTouch` 在源尺寸非正时会返回 null（触摸全部失效），
     * 编码器也可能拿到非法宽高。这里统一拒绝：非有限值、**非整数值**（如 `1.9` 不能被截成 `1`）、
     * 越界、小于 2 一律返回 null，调用方保持 `displays[0]` 原值。
     *
     * 下限取 2：H.264 画布按 2 对齐，`1` 对齐后仍不足一个宏块，无法表示有效画布。
     *
     * 上限必须按**实际资源**定，不能随手给一个大数（PR #78 Codex 复审 P2）：这些尺寸来自
     * 车机自报，畸形/故意报告会让本机替一个 16K 画布分配编码器；而「显示」缩放最高 160%，
     * 会把请求放大到 26214×26214。上限取 [MAX_DIMENSION]（4K 级别），并另按像素总量
     * [MAX_PIXELS] 约束，两者都拒绝时回退 `displays[0]`（已知的 2288×1728 实验远低于此）。
     */
    private fun validDimension(raw: Any?): Int? {
        val value =
            when (raw) {
                is Int -> raw.toLong()
                is Long -> raw
                is Short -> raw.toLong()
                is Byte -> raw.toLong()
                is Double -> {
                    if (!raw.isFinite() || raw % 1.0 != 0.0) return null
                    raw.toLong()
                }

                is Float -> {
                    if (!raw.isFinite() || raw % 1.0f != 0.0f) return null
                    raw.toLong()
                }

                else -> return null
            }
        if (value !in MIN_DIMENSION..MAX_DIMENSION) return null
        return value.toInt()
    }

    /**
     * 面板几何的整体可用性（**原始尺寸**，不含「显示」缩放）。
     *
     * 这里只挡自报值本身的荒谬与溢出：两维在范围内，总量不超过 [MAX_PIXELS]。
     * 缩放后的画布由 [fitWithinCanvasLimits] 在下游按**实际**缩放值收敛
     * （PR #78 Codex 复审第二轮 P2：`DisplayPrefs` 允许 160%，`SessionController`
     * 用 `setup.displayWidth * scalePct/100` 生成编码画布，因此最终尺寸必须在知道
     * 缩放值的地方再校验一次；这里拒绝 3840×2160@160%=6144×3456 这类组合）。
     */
    private fun validGeometry(
        width: Int?,
        height: Int?,
    ): Boolean {
        if (width == null || height == null) return false
        if (width !in MIN_DIMENSION..MAX_DIMENSION || height !in MIN_DIMENSION..MAX_DIMENSION) return false
        return width.toLong() * height.toLong() <= MAX_PIXELS
    }

    /**
     * 把**已应用缩放的**画布收敛到资源上限内：超限时按比例缩小（宽高都对齐到偶数）。
     *
     * 为什么在这里而不是在面板校验里：缩放值（30%–160%）只有主控知道，`airplay/` 层不能
     * 读 `DisplayPrefs`。`SessionController` 算出 `streamW/streamH` 后调用本函数，实验路径
     * 因此不会请求一个编码器无法承受的画布；被缩小时如实返回较小尺寸，让「实际发送尺寸」
     * 判定说明实验未生效，而不是分配失败。
     *
     * @return 收敛后的 (width, height)；已在上限内时原样返回。
     */
    fun fitWithinCanvasLimits(
        width: Int,
        height: Int,
    ): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return width to height
        var scale = 1.0
        if (width > MAX_SCALED_DIMENSION || height > MAX_SCALED_DIMENSION) {
            scale = minOf(scale, MAX_SCALED_DIMENSION / maxOf(width, height))
        }
        val pixels = width.toDouble() * height
        if (pixels > MAX_SCALED_PIXELS) {
            scale = minOf(scale, kotlin.math.sqrt(MAX_SCALED_PIXELS / pixels))
        }
        if (scale >= 1.0) return width to height

        fun even(value: Double) = ((value * scale).toInt() / 2) * 2
        val fittedWidth = even(width.toDouble()).coerceAtLeast(MIN_DIMENSION)
        val fittedHeight = even(height.toDouble()).coerceAtLeast(MIN_DIMENSION)
        return fittedWidth to fittedHeight
    }

    private fun uuidOf(map: Map<*, *>?): String? =
        when (val raw = map?.get("uuid") ?: map?.get("UUID")) {
            null -> null
            is String -> raw.takeIf { it.isNotBlank() }
            is ByteArray ->
                if (raw.size == 16) {
                    val hex = raw.joinToString("") { "%02x".format(it) }
                    "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                        "${hex.substring(16, 20)}-${hex.substring(20)}"
                } else {
                    raw.joinToString("") { "%02x".format(it) }
                }
            is Number -> raw.toString()
            else -> raw.toString().takeIf { it.isNotBlank() }
        }

    /**
     * 实验（issue #62，仅手动选「奔驰 MB_E-P / GLC（实验）」时启用）：从 `displayPanels` 里挑出
     * 真正承载视频的表面几何，作为 SETUP 的显示屏参数。
     *
     * 规则（无假设之外的自由度）：
     *  1. 只取 `initialVideoStreams` **非空**的面板——没有声明视频表面的面板不是它要画布的对象；
     *  2. 该面板若含 `uuid`，必须与 `displays[0]` 的 uuid 相同：不同表面不能拿来当同一块屏编码
     *     （包括面板条目自身没有 uuid、只有 `initialVideoStreams` 带 uuid 的两种写法）；
     *  3. 取第一个命中的面板；几何缺宽/高则返回 null，由调用方保持 `displays[0]` 原值。
     *
     * 返回 null = 不能按面板协商，调用方必须保持原行为（不回退到兜底分辨率）。
     */
    fun panelVideoGeometry(
        displayUuid: String?,
        panels: List<*>?,
    ): Geometry? {
        if (displayUuid == null || panels == null) return null
        panels.forEachIndexed { index, entry ->
            val panel = entry as? Map<*, *> ?: return@forEachIndexed
            val streams = (panel["initialVideoStreams"] as? List<*>).orEmpty()
            if (streams.isEmpty()) return@forEachIndexed
            val streamUuids = streams.map { uuidOf(it as? Map<*, *>) }.filterNotNull()
            val panelUuid = uuidOf(panel)
            val sameSurface =
                when {
                    streamUuids.isNotEmpty() -> streamUuids.all { it == displayUuid }
                    panelUuid != null -> panelUuid == displayUuid
                    else -> false
                }
            if (!sameSurface) return@forEachIndexed
            val width = validDimension(panel["widthPixels"]) ?: return@forEachIndexed
            val height = validDimension(panel["heightPixels"]) ?: return@forEachIndexed
            if (!validGeometry(width, height)) return@forEachIndexed
            return Geometry(width, height, "displayPanels[$index]")
        }
        return null
    }

    /** 实验是否真的改变了实际输出尺寸（而非只改了请求）。 */
    enum class PanelExperimentOutcome {
        /** 没有面板目标（实验未启用或没有可用面板几何）——无从谈起。 */
        NOT_REQUESTED,

        /** 实际输出与目标面板几何一致（按 H.264 偶数对齐后比较）。 */
        EFFECTIVE,

        /** 实际输出被 CarWith 的返回尺寸覆盖，与目标不同——实验未生效。 */
        CARWITH_DIFFERENT,
    }

    /**
     * 判定实验是否真的对**实际发出的视频尺寸**生效。
     *
     * 背景（PR #78 评审 P2）：把面板几何写进 `SetupInfo` 只是改了「请求」，CarWith 可能不采纳
     * （`CarLifeProtocol.videoRequestFor` 自己也会把长边压到上限），透传路径还会用 CarWith 实际
     * SPS 尺寸覆盖画布。因此不能用「日志说按面板协商」当作实验生效的证据，必须在拿到实际尺寸后比较。
     *
     * 比较前按 2 对齐，与 `VideoSender`/`videoRequestFor` 的偶数处理一致。
     */
    fun panelExperimentOutcome(
        targetWidth: Int?,
        targetHeight: Int?,
        actualWidth: Int,
        actualHeight: Int,
    ): PanelExperimentOutcome {
        if (targetWidth == null || targetHeight == null) return PanelExperimentOutcome.NOT_REQUESTED
        if (actualWidth <= 0 || actualHeight <= 0) return PanelExperimentOutcome.CARWITH_DIFFERENT
        val matched = even(targetWidth) == even(actualWidth) && even(targetHeight) == even(actualHeight)
        return if (matched) PanelExperimentOutcome.EFFECTIVE else PanelExperimentOutcome.CARWITH_DIFFERENT
    }

    private fun even(value: Int): Int = (value / 2) * 2

    /** 单边像素下限 2：H.264 画布按 2 对齐，1 对齐后仍不足一个宏块。 */
    private const val MIN_DIMENSION = 2

    /** 单边像素上限：4K 级别，远高于任何车机面板；挡住溢出/哨兵值与畸形 16K 报告。 */
    private const val MAX_DIMENSION = 4_096

    /** 原始面板像素总量上限（约 4K，4096×2160 以内）。 */
    private const val MAX_PIXELS = 8_847_360L

    /**
     * 缩放后单边上限。`SessionController` 的画布是 `setup.displayWidth * scalePct/100`，
     * 缩放最高 160%，因此 3840 面板可达 6144。
     */
    private const val MAX_SCALED_DIMENSION = 6_144.0

    /**
     * 缩放后像素总量上限（约 3840×2160 = 8.29 MP，4K 编码画布的常见上限）。
     *
     * 实验本身 2288×1728@160% = 3661×2765 ≈ 10.1 MP，超过本预算，因此会被
     * [fitWithinCanvasLimits] 按比例收敛（≈ 0.9×），并让「实际发送尺寸」判定如实说明实验未生效。
     */
    private const val MAX_SCALED_PIXELS = 8_294_400.0

    /** 像素与物理宽高比相差超过此百分比才写告警；留出圆整/测量误差。 */
    private const val ASPECT_MISMATCH_THRESHOLD = 0.10
}
