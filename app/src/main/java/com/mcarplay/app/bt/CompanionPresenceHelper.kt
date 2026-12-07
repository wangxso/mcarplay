package com.mcarplay.app.bt

import android.annotation.SuppressLint
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.Locale

/**
 * 等级 1 伴随设备存在监听（API 31+）：
 * 对已向系统伴随设备管理器关联过的车机蓝牙地址启用 `startObservingDevicePresence`，
 * 作为 `ACL_CONNECTED` 静态广播之外的系统级低功耗保活补充。
 */
object CompanionPresenceHelper {
    enum class Status {
        UNSUPPORTED,
        NO_TARGET,
        NOT_ASSOCIATED,
        OBSERVING,
        STOPPED,
        FAILED,
    }

    fun isSupported(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)) return false
        return context.getSystemService(Context.COMPANION_DEVICE_SERVICE) is CompanionDeviceManager
    }

    fun associatedAddresses(context: Context): Set<String> {
        if (!isSupported(context)) return emptySet()
        val manager = context.getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager ?: return emptySet()
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.myAssociations
                    .mapNotNull { it.deviceMacAddress?.toString()?.uppercase(Locale.ROOT) }
                    .toSet()
            } else {
                @Suppress("DEPRECATION")
                manager.associations
                    .map { it.uppercase(Locale.ROOT) }
                    .toSet()
            }
        }.getOrDefault(emptySet())
    }

    @SuppressLint("MissingPermission")
    fun syncObservation(
        context: Context,
        targetAddress: String?,
        enabled: Boolean,
        log: (String) -> Unit = {},
    ): Status {
        if (!isSupported(context)) return Status.UNSUPPORTED
        val normalized = targetAddress?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT) ?: return Status.NO_TARGET
        val associated = associatedAddresses(context)
        if (normalized !in associated) return Status.NOT_ASSOCIATED
        val manager = context.getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager ?: return Status.UNSUPPORTED
        return runCatching {
            if (enabled) {
                manager.startObservingDevicePresence(normalized)
                log("BT-CDM: 已启用系统伴随设备在场监听")
                Status.OBSERVING
            } else {
                manager.stopObservingDevicePresence(normalized)
                log("BT-CDM: 已关闭系统伴随设备在场监听")
                Status.STOPPED
            }
        }.onFailure { error ->
            log("BT-CDM: 伴随设备监听切换失败 - ${error.message}")
        }.getOrDefault(Status.FAILED)
    }
}
