package com.mcarplay.app.bt

import android.content.Context
import com.mcarplay.app.diagnostics.DiagnosticRedactor
import com.mcarplay.app.util.Bg
import java.util.concurrent.TimeUnit

/**
 * 等级 3（Root 实验层）蓝牙能力：
 * 1. `su` 环境探测（仅后台线程执行）；
 * 2. 推流期间临时关闭全局后台 BLE 扫描（变更前落盘原值，断开或异常重启后自动恢复）；
 * 3. Root 级 HFP/A2DP 策略抑制兜底；
 * 4. 采集经 [DiagnosticRedactor] 脱敏的 `dumpsys bluetooth_manager` 结构摘要。
 */
object BtRootEnhancements {
    private const val PREFS = "bt_root_restore"
    private const val KEY_BLE_SCAN_PREV = "ble_scan_always_prev"
    private const val KEY_BLE_SCAN_DIRTY = "ble_scan_dirty"

    private const val SU_TIMEOUT_MS = 3_000L
    private const val DUMPSYS_TIMEOUT_MS = 4_000L

    enum class RootStatus {
        UNKNOWN,
        AVAILABLE,
        UNAVAILABLE,
    }

    data class CommandResult(
        val exitCode: Int,
        val output: String,
    ) {
        val ok: Boolean get() = exitCode == 0
    }

    data class DiagnosticSnapshot(
        val ok: Boolean,
        val summary: String,
    )

    @Volatile
    private var cachedStatus: RootStatus = RootStatus.UNKNOWN

    fun cachedRootStatus(): RootStatus = cachedStatus

    fun probeRoot(forceRefresh: Boolean = false): RootStatus {
        if (!forceRefresh && cachedStatus != RootStatus.UNKNOWN) return cachedStatus
        val result = runSu("id", SU_TIMEOUT_MS)
        val status =
            if (result.ok && result.output.contains("uid=0")) {
                RootStatus.AVAILABLE
            } else {
                RootStatus.UNAVAILABLE
            }
        cachedStatus = status
        return status
    }

    fun suppressBleScanWhileStreaming(
        context: Context,
        log: (String) -> Unit,
    ): Boolean {
        if (!BtEnhancementPrefs.rootBleScanThrottle(context)) return false
        if (probeRoot() != RootStatus.AVAILABLE) return false
        val current = runSu("settings get global ble_scan_always_enabled", SU_TIMEOUT_MS)
        if (!current.ok) {
            log("BT-ROOT: 读取 ble_scan_always_enabled 失败")
            return false
        }
        val prev = current.output.trim().ifEmpty { "null" }
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BLE_SCAN_PREV, prev)
            .putBoolean(KEY_BLE_SCAN_DIRTY, true)
            .commit()
        if (prev == "0") {
            log("BT-ROOT: 全局后台 BLE 扫描本已关闭")
            return true
        }
        val put = runSu("settings put global ble_scan_always_enabled 0", SU_TIMEOUT_MS)
        if (put.ok) {
            log("BT-ROOT: 推流期间已临时关闭系统后台 BLE 扫描（原值=$prev）")
            return true
        }
        log("BT-ROOT: 关闭后台 BLE 扫描失败")
        return false
    }

    fun restoreBleScan(
        context: Context,
        log: (String) -> Unit,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_BLE_SCAN_DIRTY, false)) return
        val prev = prefs.getString(KEY_BLE_SCAN_PREV, null)
        if (probeRoot() != RootStatus.AVAILABLE) return
        val cmd =
            if (prev == null || prev == "null") {
                "settings delete global ble_scan_always_enabled"
            } else {
                "settings put global ble_scan_always_enabled ${sanitizeSettingValue(prev)}"
            }
        val result = runSu(cmd, SU_TIMEOUT_MS)
        if (result.ok) {
            log("BT-ROOT: 已恢复系统后台 BLE 扫描设置（原值=${prev ?: "null"}）")
        }
        prefs
            .edit()
            .remove(KEY_BLE_SCAN_DIRTY)
            .remove(KEY_BLE_SCAN_PREV)
            .apply()
    }

    fun restoreAfterCrash(
        context: Context,
        log: (String) -> Unit,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_BLE_SCAN_DIRTY, false)) return
        Bg.run("bt-root-crash-restore") {
            restoreBleScan(context, log)
        }
    }

    fun suppressProfilePolicy(
        @Suppress("UNUSED_PARAMETER") context: Context,
        address: String,
        log: (String) -> Unit,
    ): Boolean {
        if (probeRoot() != RootStatus.AVAILABLE) return false
        val safeAddr = sanitizeMacAddress(address) ?: return false
        // 使用平台提供的 bluetooth_manager shell 命令或断开策略兜底；不同 AOSP 版本支持度不一
        val cmd = "cmd bluetooth_manager set-connection-policy $safeAddr 0"
        val res = runSu(cmd, SU_TIMEOUT_MS)
        if (res.ok && !res.output.contains("Unknown command", ignoreCase = true)) {
            log("BT-ROOT: 已尝试通过 Root 抑制目标设备 HFP/A2DP 连接策略")
            return true
        }
        log("BT-ROOT: 当前系统不支持 bluetooth_manager 策略命令，保留普通断开兜底")
        return false
    }

    fun restoreProfilePolicy(
        @Suppress("UNUSED_PARAMETER") context: Context,
        address: String,
        log: (String) -> Unit,
    ) {
        if (probeRoot() != RootStatus.AVAILABLE) return
        val safeAddr = sanitizeMacAddress(address) ?: return
        val res = runSu("cmd bluetooth_manager set-connection-policy $safeAddr 100", SU_TIMEOUT_MS)
        if (res.ok && !res.output.contains("Unknown command", ignoreCase = true)) {
            log("BT-ROOT: 已恢复目标设备 HFP/A2DP 连接策略")
        }
    }

    fun captureRedactedBtDiagnostics(
        @Suppress("UNUSED_PARAMETER") context: Context,
        log: (String) -> Unit,
    ): DiagnosticSnapshot {
        if (probeRoot() != RootStatus.AVAILABLE) {
            return DiagnosticSnapshot(false, "未检测到 Root（su 不可用）")
        }
        val res = runSu("dumpsys bluetooth_manager", DUMPSYS_TIMEOUT_MS)
        if (!res.ok || res.output.isBlank()) {
            return DiagnosticSnapshot(false, "dumpsys bluetooth_manager 采集失败（exit=${res.exitCode}）")
        }
        val summary = parseDumpsysSummary(res.output)
        log("BT-ROOT-DIAG: $summary")
        return DiagnosticSnapshot(true, summary)
    }

    /**
     * 从 `dumpsys bluetooth_manager` 提取结构化摘要，并用 [DiagnosticRedactor] 清洗任何
     * 可能包含的地址、名称或热点凭据，确保不会在诊断输出泄露隐私。
     */
    internal fun parseDumpsysSummary(raw: String): String {
        if (raw.isBlank()) return "空输出"
        val lines = raw.lineSequence().map { it.trim() }.toList()
        val enabledLine = lines.firstOrNull { it.startsWith("enabled:", ignoreCase = true) } ?: "enabled=?"
        val stateLine = lines.firstOrNull { it.startsWith("state:", ignoreCase = true) } ?: "state=?"
        val leClients = lines.count { it.contains("ClientIf", ignoreCase = true) || it.contains("ScanClient", ignoreCase = true) }
        val hasIap2Uuid =
            raw.contains("deca-fade-deca-deafdecacaff", ignoreCase = true) || raw.contains("deca-fade-deca-deafdecacafe", ignoreCase = true)
        val hasLeCarPlay =
            raw.contains("93200a65-fdcf-472c-b1a8-8db8a48de8ea", ignoreCase = true) || raw.contains("fc94", ignoreCase = true)
        val hasHeadset = lines.any { it.contains("HeadsetService", ignoreCase = true) }
        val hasA2dp = lines.any { it.contains("A2dpService", ignoreCase = true) }
        val rawSummary =
            "$enabledLine | $stateLine | scanClients=$leClients | " +
                "HFP=$hasHeadset A2DP=$hasA2dp | iAP2UUID=$hasIap2Uuid leCarPlay=$hasLeCarPlay"
        return DiagnosticRedactor().redact(rawSummary)
    }

    internal fun sanitizeSettingValue(value: String): String = if (value.trim() == "1") "1" else "0"

    internal fun sanitizeMacAddress(address: String): String? {
        val cleaned = address.trim().uppercase()
        val regex = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
        return cleaned.takeIf { regex.matches(it) }
    }

    private fun runSu(
        command: String,
        timeoutMs: Long,
    ): CommandResult =
        runCatching {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            val output =
                runCatching {
                    process.inputStream
                        .bufferedReader()
                        .readText()
                        .take(65_536)
                        .trim()
                }.getOrDefault("")
            if (!finished) {
                process.destroyForcibly()
                return CommandResult(-1, output)
            }
            CommandResult(process.exitValue(), output)
        }.getOrElse { error ->
            CommandResult(-1, error.message.orEmpty())
        }
}
