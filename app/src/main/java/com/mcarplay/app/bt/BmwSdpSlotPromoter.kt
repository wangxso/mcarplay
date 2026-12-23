package com.mcarplay.app.bt

import com.mcarplay.app.shizuku.Shell
import com.mcarplay.app.util.Bg
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 经用户确认后调整 iDrive 8 的 SDP 服务顺序。
 *
 * 已分析的 iDrive 8 MGU21 固件只缓存手机蓝牙 SDP 列表中的前 20 个去重 UUID，超出上限的 CarPlay/iAP2
 * 服务可能被截断，导致车机重启后无法自动发起蓝牙回连。
 *
 * 在 `mcarplay` 完成 SDP 注册后，经用户明确确认，通过 Shizuku 停止占靠前槽位的已知后台服务，
 * 使本机 CarPlay 与 iAP2 服务记录前移到车机可缓存的范围内。
 */
internal class BmwSdpSlotPromoter(
    private val isShizukuReady: () -> Boolean,
    private val log: (String) -> Unit,
    private val runAsync: (String, () -> Unit) -> Unit = { name, task -> Bg.run(name, task) },
    private val execShell: (String) -> Shell.Result = { cmd -> Shell.exec(cmd, timeoutMs = 4000L) },
) {
    private val adjustedPackagesByTarget = ConcurrentHashMap<String, MutableSet<String>>()
    private val inFlightTargets = ConcurrentHashMap.newKeySet<String>()

    fun promoteIfConfirmed(
        confirmedAddress: String?,
        currentTarget: () -> TargetDevicePrefs.Target?,
        isCurrent: () -> Boolean,
    ) {
        if (confirmedAddress == null) return

        val target = currentTarget()?.takeIf { TargetDevicePrefs.matches(it, confirmedAddress) } ?: return

        fun stillSelected(): Boolean = currentTarget()?.let { TargetDevicePrefs.matches(it, confirmedAddress) } == true
        if (!isShizukuReady()) {
            log("BT: iDrive 8 SDP 槽位调整跳过（Shizuku 未就绪）")
            return
        }

        val targetKey = target.address.uppercase(Locale.ROOT)
        val adjustedPackages = adjustedPackagesByTarget.computeIfAbsent(targetKey) { ConcurrentHashMap.newKeySet() }
        if (adjustedPackages.containsAll(SLOT_CONTENDER_PACKAGES)) {
            log("BT: iDrive 8 SDP 槽位调整已在本进程处理过当前目标")
            return
        }
        if (!inFlightTargets.add(targetKey)) return

        try {
            runAsync("bt-bmw-sdp-promote") {
                try {
                    var stopped = 0
                    for (pkg in SLOT_CONTENDER_PACKAGES) {
                        if (!isCurrent() || !stillSelected()) return@runAsync
                        if (pkg in adjustedPackages) continue
                        val res = execShell("am force-stop $pkg")
                        if (res.ok) {
                            adjustedPackages += pkg
                            stopped++
                        }
                    }
                    log("BT: iDrive 8 SDP 槽位调整结束（本轮停止 $stopped 个服务；进程内已处理 ${adjustedPackages.size} 个）")
                } finally {
                    inFlightTargets.remove(targetKey)
                }
            }
        } catch (error: Throwable) {
            inFlightTargets.remove(targetKey)
            throw error
        }
    }

    companion object {
        /**
         * 已知在 HyperOS / Android 上占满经典蓝牙 SDP #18~#24 槽位的后台服务包：
         * - `com.xiaomi.mi_connect_service` / `com.milink.service`：小米互联互通 / 澎湃智联（4~5 个 UUID）
         * - `com.google.android.gms`：`nearby_presence` GATT（`0xFCF1` / `0xFEF3`，2 个 UUID）
         */
        private val SLOT_CONTENDER_PACKAGES =
            listOf(
                "com.xiaomi.mi_connect_service",
                "com.milink.service",
                "com.google.android.gms",
            )
    }
}
