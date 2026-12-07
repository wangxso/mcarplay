package com.mcarplay.app.bt

import android.bluetooth.BluetoothProfile
import android.content.Context
import com.mcarplay.app.shizuku.CarInputClient
import com.mcarplay.app.shizuku.ShizukuGate
import com.mcarplay.app.util.Bg
import java.util.Locale

/**
 * 等级 2 / 等级 3 蓝牙音频配置文件连接策略抑制器（HFP / A2DP）。
 *
 * 在真正写入 `CONNECTION_POLICY_FORBIDDEN (0)` 前，先将对端 MAC 与原策略持久化到
 * `bt_policy_restore`，确保异常杀进程或崩溃后下次启动 [restoreAfterCrash] 能自动还原。
 */
object BtProfilePolicySuppressor {
    private const val PREFS = "bt_policy_restore"
    private const val KEY_ADDRESS = "address"
    private const val KEY_TIER = "tier"
    private const val KEY_HFP_POLICY = "hfp_policy"
    private const val KEY_A2DP_POLICY = "a2dp_policy"

    private const val POLICY_FORBIDDEN = 0
    private const val POLICY_ALLOWED = 100
    private const val ERR_UNAVAILABLE = -1
    private const val ERR_PERMISSION_DENIED = -2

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

    fun suppress(
        context: Context,
        address: String?,
        log: (String) -> Unit,
    ): SuppressResult {
        val normalized = normalizeAddress(address) ?: return SuppressResult(false, Tier.NONE, "missing_address")
        val shizukuEnabled = BtEnhancementPrefs.shizukuProfilePolicySuppression(context)
        val rootEnabled = BtEnhancementPrefs.rootProfilePolicyFallback(context)
        if (!shizukuEnabled && !rootEnabled) {
            return SuppressResult(false, Tier.NONE, "disabled")
        }

        if (shizukuEnabled && ShizukuGate.state(context) == ShizukuGate.State.READY) {
            val service = CarInputClient.awaitReady(context, 1_500L)
            if (service != null) {
                val hfpPrev =
                    runCatching {
                        service.getBluetoothProfilePolicy(
                            normalized,
                            BluetoothProfile.HEADSET,
                        )
                    }.getOrDefault(ERR_UNAVAILABLE)
                val a2dpPrev =
                    runCatching {
                        service.getBluetoothProfilePolicy(
                            normalized,
                            BluetoothProfile.A2DP,
                        )
                    }.getOrDefault(ERR_UNAVAILABLE)
                if (hfpPrev != ERR_PERMISSION_DENIED &&
                    a2dpPrev != ERR_PERMISSION_DENIED &&
                    (hfpPrev >= 0 || a2dpPrev >= 0)
                ) {
                    persistRestoreMarker(
                        context = context,
                        address = normalized,
                        tier = Tier.SHIZUKU,
                        hfpPolicy = if (hfpPrev >= 0) hfpPrev else POLICY_ALLOWED,
                        a2dpPolicy = if (a2dpPrev >= 0) a2dpPrev else POLICY_ALLOWED,
                    )
                    val hfpRc =
                        if (hfpPrev >= 0) {
                            runCatching { service.setBluetoothProfilePolicy(normalized, BluetoothProfile.HEADSET, POLICY_FORBIDDEN) }
                                .getOrDefault(ERR_UNAVAILABLE)
                        } else {
                            ERR_UNAVAILABLE
                        }
                    val a2dpRc =
                        if (a2dpPrev >= 0) {
                            runCatching { service.setBluetoothProfilePolicy(normalized, BluetoothProfile.A2DP, POLICY_FORBIDDEN) }
                                .getOrDefault(ERR_UNAVAILABLE)
                        } else {
                            ERR_UNAVAILABLE
                        }
                    if (hfpRc == 0 || a2dpRc == 0) {
                        log("BT-POLICY: 已通过 Shizuku 临时抑制 HFP/A2DP 自动回连（hfp=$hfpRc a2dp=$a2dpRc）")
                        return SuppressResult(true, Tier.SHIZUKU, "shizuku_ok")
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
            val rootOk = BtRootEnhancements.suppressProfilePolicy(context, normalized, log)
            if (rootOk) {
                persistRestoreMarker(
                    context = context,
                    address = normalized,
                    tier = Tier.ROOT,
                    hfpPolicy = POLICY_ALLOWED,
                    a2dpPolicy = POLICY_ALLOWED,
                )
                return SuppressResult(true, Tier.ROOT, "root_ok")
            }
            return SuppressResult(false, Tier.NONE, "root_failed")
        }
        return SuppressResult(false, Tier.NONE, "unavailable")
    }

    fun restore(
        context: Context,
        log: (String) -> Unit,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val address = prefs.getString(KEY_ADDRESS, null) ?: return
        val tierName = prefs.getString(KEY_TIER, null) ?: Tier.NONE.name
        val tier = runCatching { Tier.valueOf(tierName) }.getOrDefault(Tier.NONE)
        val hfpPolicy = prefs.getInt(KEY_HFP_POLICY, POLICY_ALLOWED)
        val a2dpPolicy = prefs.getInt(KEY_A2DP_POLICY, POLICY_ALLOWED)

        when (tier) {
            Tier.SHIZUKU -> {
                if (ShizukuGate.state(context) != ShizukuGate.State.READY) return
                val service = CarInputClient.awaitReady(context, 1_500L) ?: return
                val hfpRc =
                    runCatching {
                        service.setBluetoothProfilePolicy(address, BluetoothProfile.HEADSET, hfpPolicy)
                    }.getOrDefault(ERR_UNAVAILABLE)
                val a2dpRc =
                    runCatching {
                        service.setBluetoothProfilePolicy(address, BluetoothProfile.A2DP, a2dpPolicy)
                    }.getOrDefault(ERR_UNAVAILABLE)
                if (hfpRc == 0 || a2dpRc == 0) {
                    log("BT-POLICY: 已恢复 HFP/A2DP 策略（hfp=$hfpPolicy a2dp=$a2dpPolicy）")
                }
                clearRestoreMarker(context)
            }

            Tier.ROOT -> {
                BtRootEnhancements.restoreProfilePolicy(context, address, log)
                clearRestoreMarker(context)
            }

            Tier.NONE -> clearRestoreMarker(context)
        }
    }

    fun restoreAfterCrash(
        context: Context,
        log: (String) -> Unit,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_ADDRESS, null).isNullOrBlank()) return
        Bg.run("bt-policy-crash-restore") {
            restore(context, log)
        }
    }

    private fun persistRestoreMarker(
        context: Context,
        address: String,
        tier: Tier,
        hfpPolicy: Int,
        a2dpPolicy: Int,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ADDRESS, address)
            .putString(KEY_TIER, tier.name)
            .putInt(KEY_HFP_POLICY, hfpPolicy)
            .putInt(KEY_A2DP_POLICY, a2dpPolicy)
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
