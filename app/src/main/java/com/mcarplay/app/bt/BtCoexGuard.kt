package com.mcarplay.app.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * 等级 1 BT/Wi-Fi 共存缓解：
 * - 推流开始时取消应用可见的经典蓝牙 Discovery（避免持续占用 2.4 GHz 空口）；
 * - 采样当前 Wi-Fi 频段（2.4 GHz / 5 GHz / 6 GHz）并写入结构化共存提示，便于定位偶发卡顿。
 */
object BtCoexGuard {
    enum class WifiBand {
        BAND_2_4_GHZ,
        BAND_5_GHZ,
        BAND_6_GHZ,
        UNKNOWN,
    }

    fun classifyWifiBand(frequencyMhz: Int): WifiBand =
        when (frequencyMhz) {
            in 2400..2500 -> WifiBand.BAND_2_4_GHZ
            in 4900..5899 -> WifiBand.BAND_5_GHZ
            in 5925..7125 -> WifiBand.BAND_6_GHZ
            else -> WifiBand.UNKNOWN
        }

    fun formatCoexSummary(
        frequencyMhz: Int,
        discoveryCancelled: Boolean,
    ): String {
        val bandLabel =
            when (classifyWifiBand(frequencyMhz)) {
                WifiBand.BAND_2_4_GHZ -> "2.4GHz（与蓝牙同频，高负载可能偶发干扰）"
                WifiBand.BAND_5_GHZ -> "5GHz（与蓝牙射频隔离）"
                WifiBand.BAND_6_GHZ -> "6GHz（与蓝牙射频隔离）"
                WifiBand.UNKNOWN -> "未知频段"
            }
        val freqText = if (frequencyMhz > 0) "${frequencyMhz}MHz" else "?"
        val scanNote = if (discoveryCancelled) "；已停止蓝牙扫描" else ""
        return "BT-COEX: Wi-Fi 频段=$bandLabel ($freqText)$scanNote"
    }

    @SuppressLint("MissingPermission")
    fun onStreamingStarted(
        context: Context,
        log: (String) -> Unit,
    ) {
        if (!BtEnhancementPrefs.btWifiCoexGuard(context)) return
        val cancelled = cancelOngoingDiscovery(context)
        val frequency = readCurrentWifiFrequencyMhz(context)
        log(formatCoexSummary(frequency, cancelled))
    }

    @SuppressLint("MissingPermission")
    private fun cancelOngoingDiscovery(context: Context): Boolean {
        val granted =
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        val adapter =
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                ?: return false
        return runCatching {
            if (adapter.isDiscovering) adapter.cancelDiscovery() else false
        }.getOrDefault(false)
    }

    private fun readCurrentWifiFrequencyMhz(context: Context): Int {
        val app = context.applicationContext
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val activeFreq =
                runCatching {
                    val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                    (caps?.transportInfo as? WifiInfo)?.frequency ?: -1
                }.getOrDefault(-1)
            if (activeFreq > 0) return activeFreq
        }
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return -1
        @Suppress("DEPRECATION")
        return runCatching { wifi.connectionInfo?.frequency ?: -1 }.getOrDefault(-1)
    }
}
