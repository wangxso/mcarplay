package com.mcarplay.app.bt

import com.mcarplay.app.shizuku.Shell
import com.mcarplay.app.util.Bg

/**
 * 经用户确认后调整 BMW 目标的 SDP 服务顺序。
 *
 * 部分 BMW 车机仅缓存手机蓝牙 SDP 服务列表中的前 20 个去重 UUID，超出上限的 CarPlay/iAP2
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
    private var lastPromotedEpoch: Long = -1L

    @Synchronized
    fun promoteIfNeeded(
        epoch: Long,
        targetName: String?,
        isCurrent: () -> Boolean,
    ) {
        if (!isBmwTarget(targetName)) return
        if (!confirmed) return
        if (epoch == lastPromotedEpoch) return
        if (!isShizukuReady()) {
            log("BT: BMW 目标机（$targetName）需 Shizuku 提升 SDP 槽位以避开车机 20 UUID 上限（当前 Shizuku 未就绪，跳过）")
            return
        }
        confirmed = false
        lastPromotedEpoch = epoch
        runAsync("bt-bmw-sdp-promote") {
            var stopped = 0
            for (pkg in SLOT_CONTENDER_PACKAGES) {
                if (!isCurrent()) return@runAsync
                val res = execShell("am force-stop $pkg")
                if (res.ok) {
                    stopped++
                }
            }
            log("BT: BMW 专属 SDP 槽位提升完成（已触发 $stopped/${SLOT_CONTENDER_PACKAGES.size} 个占位服务重排到队尾）")
        }
    }

    companion object {
        @Volatile
        private var confirmed = false

        fun confirm() {
            confirmed = true
        }

        fun clearConfirmation() {
            confirmed = false
        }

        /**
         * 已知在 HyperOS / Android 上占满经典蓝牙 SDP #18~#24 槽位的后台服务包：
         * - `com.xiaomi.mi_connect_service` / `com.milink.service`：小米互联互通 / 澎湃智联（4~5 个 UUID）
         * - `com.google.android.gms`：`nearby_presence` GATT（`0xFCF1` / `0xFEF3`，2 个 UUID）
         */
        val SLOT_CONTENDER_PACKAGES =
            listOf(
                "com.xiaomi.mi_connect_service",
                "com.milink.service",
                "com.google.android.gms",
            )

        fun isBmwTarget(targetName: String?): Boolean {
            val normalized = targetName?.trim()?.uppercase().orEmpty()
            if (normalized.isEmpty()) return false
            return normalized.startsWith("BMW ")
        }
    }
}
