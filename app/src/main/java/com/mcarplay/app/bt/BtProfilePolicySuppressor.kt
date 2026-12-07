package com.mcarplay.app.bt

import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import com.mcarplay.app.shizuku.CarInputClient
import com.mcarplay.app.shizuku.ShizukuGate
import com.mcarplay.app.util.Bg
import rikka.shizuku.Shizuku
import java.util.Locale

/**
 * 等级 2 / 等级 3 蓝牙音频配置文件连接策略抑制器（HFP / A2DP）。
 *
 * 在真正写入 `CONNECTION_POLICY_FORBIDDEN (0)` 前，先将对端 MAC、原策略及待恢复标志持久化到
 * `bt_policy_restore`；恢复时仅针对仍待恢复的 profile 操作，**只有全部已修改项确认恢复成功才清除标记**。
 */
object BtProfilePolicySuppressor {
    private const val PREFS = "bt_policy_restore"
    private const val KEY_ADDRESS = "address"
    private const val KEY_TIER = "tier"
    private const val KEY_HFP_POLICY = "hfp_policy"
    private const val KEY_A2DP_POLICY = "a2dp_policy"
    private const val KEY_HFP_PENDING = "hfp_pending"
    private const val KEY_A2DP_PENDING = "a2dp_pending"

    private const val POLICY_FORBIDDEN = 0
    private const val POLICY_ALLOWED = 100
    private const val ERR_UNAVAILABLE = -1
    private const val ERR_PERMISSION_DENIED = -2

    private val policyLock = Any()
    private var crashRestoreListenersAdded = false

    enum class Tier {
        NONE,
        SHIZUKU,
        ROOT,
    }

    data class SuppressResult(
        val applied: Boolean,
        val tier: Tier,
        val reason: String,
    )

    internal data class RestoreMarker(
        val address: String,
        val tier: Tier,
        val hfpPolicy: Int,
        val a2dpPolicy: Int,
        val hfpPending: Boolean,
        val a2dpPending: Boolean,
    )

    internal fun nextMarkerAfterShizukuRestore(
        marker: RestoreMarker,
        hfpRestored: Boolean,
        a2dpRestored: Boolean,
    ): RestoreMarker? {
        val nextHfpPending = marker.hfpPending && !hfpRestored
        val nextA2dpPending = marker.a2dpPending && !a2dpRestored
        if (!nextHfpPending && !nextA2dpPending) return null
        return marker.copy(hfpPending = nextHfpPending, a2dpPending = nextA2dpPending)
    }

    internal fun carryForwardOriginalPolicies(
        previous: RestoreMarker?,
        next: RestoreMarker,
    ): RestoreMarker =
        if (previous == null || !previous.address.equals(next.address, ignoreCase = true)) {
            next
        } else {
            next.copy(
                hfpPolicy = if (previous.hfpPending) previous.hfpPolicy else next.hfpPolicy,
                a2dpPolicy = if (previous.a2dpPending) previous.a2dpPolicy else next.a2dpPolicy,
            )
        }

    internal fun pendingMarkerAfterSuppressAttempt(
        previous: RestoreMarker?,
        next: RestoreMarker,
        hfpModified: Boolean,
        a2dpModified: Boolean,
    ): RestoreMarker? {
        val previousSamePeer = previous?.takeIf { it.address.equals(next.address, ignoreCase = true) }
        val hfpPending = hfpModified || previousSamePeer?.hfpPending == true
        val a2dpPending = a2dpModified || previousSamePeer?.a2dpPending == true
        if (!hfpPending && !a2dpPending) return null
        return next.copy(hfpPending = hfpPending, a2dpPending = a2dpPending)
    }

    fun suppress(
        context: Context,
        address: String?,
        log: (String) -> Unit,
    ): SuppressResult =
        synchronized(policyLock) {
            val normalized = normalizeAddress(address) ?: return SuppressResult(false, Tier.NONE, "missing_address")
            val shizukuEnabled = BtEnhancementPrefs.shizukuProfilePolicySuppression(context)
            val rootEnabled = BtEnhancementPrefs.rootProfilePolicyFallback(context)
            if (!shizukuEnabled && !rootEnabled) {
                return SuppressResult(false, Tier.NONE, "disabled")
            }
            val previousMarker = readRestoreMarker(context)
            if (previousMarker != null && !previousMarker.address.equals(normalized, ignoreCase = true)) {
                log("BT-POLICY: 另一车机的 HFP/A2DP 策略仍待恢复，先跳过本轮抑制")
                return SuppressResult(false, Tier.NONE, "other_restore_pending")
            }

            if (shizukuEnabled && ShizukuGate.state(context) == ShizukuGate.State.READY) {
                val service = CarInputClient.awaitReady(context, 1_500L)
                if (service != null) {
                    val hfpPrev =
                        runCatching {
                            service.getBluetoothProfilePolicy(normalized, BluetoothProfile.HEADSET)
                        }.getOrDefault(ERR_UNAVAILABLE)
                    val a2dpPrev =
                        runCatching {
                            service.getBluetoothProfilePolicy(normalized, BluetoothProfile.A2DP)
                        }.getOrDefault(ERR_UNAVAILABLE)
                    if (hfpPrev != ERR_PERMISSION_DENIED &&
                        a2dpPrev != ERR_PERMISSION_DENIED &&
                        (hfpPrev >= 0 || a2dpPrev >= 0)
                    ) {
                        val initialMarker =
                            carryForwardOriginalPolicies(
                                previousMarker,
                                RestoreMarker(
                                    address = normalized,
                                    tier = Tier.SHIZUKU,
                                    hfpPolicy = if (hfpPrev >= 0) hfpPrev else POLICY_ALLOWED,
                                    a2dpPolicy = if (a2dpPrev >= 0) a2dpPrev else POLICY_ALLOWED,
                                    hfpPending = hfpPrev >= 0,
                                    a2dpPending = a2dpPrev >= 0,
                                ),
                            )
                        persistRestoreMarker(context, initialMarker)
                        val hfpRc =
                            if (hfpPrev >= 0) {
                                runCatching {
                                    service.setBluetoothProfilePolicy(normalized, BluetoothProfile.HEADSET, POLICY_FORBIDDEN)
                                }.getOrDefault(ERR_UNAVAILABLE)
                            } else {
                                ERR_UNAVAILABLE
                            }
                        val a2dpRc =
                            if (a2dpPrev >= 0) {
                                runCatching {
                                    service.setBluetoothProfilePolicy(normalized, BluetoothProfile.A2DP, POLICY_FORBIDDEN)
                                }.getOrDefault(ERR_UNAVAILABLE)
                            } else {
                                ERR_UNAVAILABLE
                            }
                        val hfpModified = hfpRc == 0
                        val a2dpModified = a2dpRc == 0
                        val pendingMarker =
                            pendingMarkerAfterSuppressAttempt(
                                previous = previousMarker,
                                next = initialMarker,
                                hfpModified = hfpModified,
                                a2dpModified = a2dpModified,
                            )
                        if (pendingMarker != null) {
                            persistRestoreMarker(context, pendingMarker)
                        }
                        if (hfpModified || a2dpModified) {
                            log("BT-POLICY: 已通过 Shizuku 临时抑制 HFP/A2DP 自动回连（hfp=$hfpRc a2dp=$a2dpRc）")
                            return SuppressResult(true, Tier.SHIZUKU, "shizuku_ok")
                        }
                        if (pendingMarker != null) {
                            log("BT-POLICY: 上一轮 HFP/A2DP 策略仍待恢复，保留原始策略标记")
                            return SuppressResult(false, Tier.NONE, "restore_pending")
                        }
                        clearRestoreMarker(context)
                        if (hfpRc != ERR_PERMISSION_DENIED && a2dpRc != ERR_PERMISSION_DENIED && !rootEnabled) {
                            return SuppressResult(false, Tier.NONE, "shizuku_unavailable")
                        }
                    } else if (hfpPrev == ERR_PERMISSION_DENIED || a2dpPrev == ERR_PERMISSION_DENIED) {
                        log("BT-POLICY: Shizuku 缺少 BLUETOOTH_PRIVILEGED，回退普通断开或 Root 兜底")
                    }
                }
            }

            if (rootEnabled) {
                if (previousMarker != null && (previousMarker.hfpPending || previousMarker.a2dpPending)) {
                    log("BT-POLICY: 上一轮 HFP/A2DP 策略仍待恢复，跳过 Root 抑制以保留原策略")
                    return SuppressResult(false, Tier.NONE, "restore_pending")
                }
                val marker =
                    RestoreMarker(
                        address = normalized,
                        tier = Tier.ROOT,
                        hfpPolicy = POLICY_ALLOWED,
                        a2dpPolicy = POLICY_ALLOWED,
                        hfpPending = true,
                        a2dpPending = true,
                    )
                persistRestoreMarker(context, marker)
                val rootOk = BtRootEnhancements.suppressProfilePolicy(context, normalized, log)
                if (rootOk) {
                    return SuppressResult(true, Tier.ROOT, "root_ok")
                }
                clearRestoreMarker(context)
                return SuppressResult(false, Tier.NONE, "root_failed")
            }
            return SuppressResult(false, Tier.NONE, "unavailable")
        }

    fun restore(
        context: Context,
        log: (String) -> Unit,
    ) = synchronized(policyLock) {
        val marker = readRestoreMarker(context) ?: return@synchronized
        when (marker.tier) {
            Tier.SHIZUKU -> {
                if (ShizukuGate.state(context) != ShizukuGate.State.READY) return@synchronized
                val service = CarInputClient.awaitReady(context, 1_500L) ?: return@synchronized
                val hfpRestored =
                    if (marker.hfpPending) {
                        runCatching {
                            service.setBluetoothProfilePolicy(marker.address, BluetoothProfile.HEADSET, marker.hfpPolicy)
                        }.getOrDefault(ERR_UNAVAILABLE) == 0
                    } else {
                        false
                    }
                val a2dpRestored =
                    if (marker.a2dpPending) {
                        runCatching {
                            service.setBluetoothProfilePolicy(marker.address, BluetoothProfile.A2DP, marker.a2dpPolicy)
                        }.getOrDefault(ERR_UNAVAILABLE) == 0
                    } else {
                        false
                    }
                val remaining = nextMarkerAfterShizukuRestore(marker, hfpRestored, a2dpRestored)
                if (remaining == null) {
                    clearRestoreMarker(context)
                    log("BT-POLICY: 已恢复 HFP/A2DP 策略（hfp=${marker.hfpPolicy} a2dp=${marker.a2dpPolicy}）")
                } else {
                    persistRestoreMarker(context, remaining)
                    log(
                        "BT-POLICY: HFP/A2DP 部分策略恢复失败，保留待恢复标记" +
                            "（hfpPending=${remaining.hfpPending} a2dpPending=${remaining.a2dpPending}）",
                    )
                }
            }

            Tier.ROOT -> {
                val restored = BtRootEnhancements.restoreProfilePolicy(context, marker.address, log)
                if (restored) clearRestoreMarker(context)
            }

            Tier.NONE -> clearRestoreMarker(context)
        }
    }

    fun restoreAfterCrash(
        context: Context,
        log: (String) -> Unit,
    ) {
        val app = context.applicationContext
        Bg.run("bt-policy-crash-restore") {
            if (readRestoreMarker(app) == null) return@run
            addCrashRestoreListeners(app, log)
            restore(app, log)
        }
    }

    @Synchronized
    private fun addCrashRestoreListeners(
        app: Context,
        log: (String) -> Unit,
    ) {
        if (crashRestoreListenersAdded) return
        crashRestoreListenersAdded = true
        runCatching {
            Shizuku.addBinderReceivedListener {
                retryCrashRestore(app, log)
            }
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener { _, result ->
                if (result == PackageManager.PERMISSION_GRANTED) {
                    retryCrashRestore(app, log)
                }
            }
        }
    }

    private fun retryCrashRestore(
        app: Context,
        log: (String) -> Unit,
    ) {
        Bg.run("bt-policy-ready-restore") {
            if (readRestoreMarker(app) != null) restore(app, log)
        }
    }

    private fun readRestoreMarker(context: Context): RestoreMarker? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val address = prefs.getString(KEY_ADDRESS, null) ?: return null
        val tierName = prefs.getString(KEY_TIER, null) ?: Tier.NONE.name
        val tier = runCatching { Tier.valueOf(tierName) }.getOrDefault(Tier.NONE)
        return RestoreMarker(
            address = address,
            tier = tier,
            hfpPolicy = prefs.getInt(KEY_HFP_POLICY, POLICY_ALLOWED),
            a2dpPolicy = prefs.getInt(KEY_A2DP_POLICY, POLICY_ALLOWED),
            hfpPending = prefs.getBoolean(KEY_HFP_PENDING, true),
            a2dpPending = prefs.getBoolean(KEY_A2DP_PENDING, true),
        )
    }

    private fun persistRestoreMarker(
        context: Context,
        marker: RestoreMarker,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ADDRESS, marker.address)
            .putString(KEY_TIER, marker.tier.name)
            .putInt(KEY_HFP_POLICY, marker.hfpPolicy)
            .putInt(KEY_A2DP_POLICY, marker.a2dpPolicy)
            .putBoolean(KEY_HFP_PENDING, marker.hfpPending)
            .putBoolean(KEY_A2DP_PENDING, marker.a2dpPending)
            .commit()
    }

    private fun clearRestoreMarker(context: Context) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    private fun normalizeAddress(address: String?): String? = address?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)
}
