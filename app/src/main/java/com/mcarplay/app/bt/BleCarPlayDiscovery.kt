package com.mcarplay.app.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** LE CarPlay GATT / L2CAP 协议常量与 PSM 解析器（纯 Kotlin，可单测）。 */
object BleCarPlayProtocol {
    val CARPLAY_BLE_SERVICE_UUID: UUID = UUID.fromString("93200A65-FDCF-472C-B1A8-8DB8A48DE8EA")
    val CARPLAY_GATT_SERVICE_UUID: UUID = UUID.fromString("0000fc94-0000-1000-8000-00805f9b34fb")
    val CARPLAY_PSM_CHAR_UUID: UUID = UUID.fromString("F20BFCDB-B5B1-484F-AFBA-29DDE86C972E")
    const val DEFAULT_SCAN_TIMEOUT_MS = 15_000L

    /** 解析特征值里的小端无符号 16-bit LE L2CAP CoC PSM；空或非法值返回 null。 */
    fun parseL2capPsm(bytes: ByteArray?): Int? {
        if (bytes == null || bytes.size < 2) return null
        val low = bytes[0].toInt() and 0xFF
        val high = bytes[1].toInt() and 0xFF
        val psm = low or (high shl 8)
        return psm.takeIf { it in 0x0001..0xFFFF }
    }
}

/**
 * 等级 1 实验能力：有界 BLE CarPlay 外设扫描与 `0xFC94` L2CAP PSM 探测。
 *
 * 只在连接初期扫描最多 [BleCarPlayProtocol.DEFAULT_SCAN_TIMEOUT_MS]，一旦推流开始、连接
 * 停止或超时即刻停扫，避免在 Wi-Fi 推流期间持续占用 2.4 GHz 射频。
 */
class BleCarPlayDiscovery(
    private val context: Context,
    private val log: (String) -> Unit,
    private val targetAddressProvider: () -> String? = { null },
    private val onPsmDiscovered: (BluetoothDevice, Int) -> Unit = { _, _ -> },
) {
    private val running = AtomicBoolean(false)
    private val gattAttempted = AtomicBoolean(false)
    private val gattLock = Any()
    private var activeCallback: ScanCallback? = null
    private var activeGatt: BluetoothGatt? = null
    private var timeoutFuture: ScheduledFuture<*>? = null
    private val timer =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "ble-carplay-timeout").apply { isDaemon = true }
        }

    @SuppressLint("MissingPermission")
    fun startIfEnabled() {
        if (!BtEnhancementPrefs.bleCarPlayDiscovery(context)) return
        if (!hasPermissions()) {
            log("BT-BLE: 缺少 BLUETOOTH_SCAN / BLUETOOTH_CONNECT 权限，跳过 LE CarPlay 探测")
            return
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null || !adapter.isEnabled) {
            log("BT-BLE: 蓝牙未开启或不支持 BLE 扫描，跳过 LE CarPlay 探测")
            return
        }
        if (!running.compareAndSet(false, true)) return
        gattAttempted.set(false)
        val callback =
            object : ScanCallback() {
                override fun onScanResult(
                    callbackType: Int,
                    result: ScanResult,
                ) {
                    val device = result.device ?: return
                    val target = targetAddressProvider()
                    if (target != null && !device.address.equals(target, ignoreCase = true)) return
                    if (!gattAttempted.compareAndSet(false, true)) return
                    stopScanOnly(scanner, this)
                    readPsmFromGatt(device)
                }

                override fun onScanFailed(errorCode: Int) {
                    log("BT-BLE: BLE 扫描启动失败（error=$errorCode）")
                    stop()
                }
            }
        activeCallback = callback
        val filters =
            listOf(
                ScanFilter.Builder().setServiceUuid(ParcelUuid(BleCarPlayProtocol.CARPLAY_BLE_SERVICE_UUID)).build(),
                ScanFilter.Builder().setServiceUuid(ParcelUuid(BleCarPlayProtocol.CARPLAY_GATT_SERVICE_UUID)).build(),
            )
        val settings =
            ScanSettings
                .Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
        val started =
            runCatching {
                scanner.startScan(filters, settings, callback)
                true
            }.onFailure { error ->
                log("BT-BLE: 启动 BLE 扫描异常 - ${error.message}")
                stop()
            }.getOrDefault(false)
        if (started && !running.get()) {
            stopScanOnly(scanner, callback)
            return
        }
        if (started) {
            log("BT-BLE: 已开启有界 LE CarPlay 探测（最长 ${BleCarPlayProtocol.DEFAULT_SCAN_TIMEOUT_MS / 1000}s）")
            timeoutFuture =
                timer.schedule(
                    {
                        if (running.get()) {
                            log("BT-BLE: LE CarPlay 探测超时结束")
                            stop()
                        }
                    },
                    BleCarPlayProtocol.DEFAULT_SCAN_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS,
                )
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        running.set(false)
        timeoutFuture?.cancel(false)
        timeoutFuture = null
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val scanner = adapter?.bluetoothLeScanner
        val cb = activeCallback
        activeCallback = null
        if (scanner != null && cb != null) {
            stopScanOnly(scanner, cb)
        }
        val gatt = synchronized(gattLock) { activeGatt.also { activeGatt = null } }
        runCatching { gatt?.close() }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanOnly(
        scanner: android.bluetooth.le.BluetoothLeScanner,
        callback: ScanCallback,
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED) {
            runCatching { scanner.stopScan(callback) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun readPsmFromGatt(device: BluetoothDevice) {
        if (!running.get()) return
        val gattCallback =
            object : BluetoothGattCallback() {
                override fun onConnectionStateChange(
                    gatt: BluetoothGatt,
                    status: Int,
                    newState: Int,
                ) {
                    if (!isCurrentGatt(gatt)) {
                        runCatching { gatt.close() }
                        return
                    }
                    if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                        stop()
                        return
                    }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        runCatching { gatt.discoverServices() }.onFailure { stop() }
                    }
                }

                override fun onServicesDiscovered(
                    gatt: BluetoothGatt,
                    status: Int,
                ) {
                    if (!isCurrentGatt(gatt)) {
                        runCatching { gatt.close() }
                        return
                    }
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        stop()
                        return
                    }
                    val service = gatt.getService(BleCarPlayProtocol.CARPLAY_GATT_SERVICE_UUID)
                    val char = service?.getCharacteristic(BleCarPlayProtocol.CARPLAY_PSM_CHAR_UUID)
                    if (char == null) {
                        log("BT-BLE: GATT 未发现 0xFC94 PSM 特征")
                        stop()
                        return
                    }
                    if (!runCatching { gatt.readCharacteristic(char) }.getOrDefault(false)) {
                        stop()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int,
                ) {
                    @Suppress("DEPRECATION")
                    handlePsmRead(gatt, status, characteristic.value)
                }

                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                    status: Int,
                ) {
                    handlePsmRead(gatt, status, value)
                }
            }
        val gatt = runCatching { device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        if (gatt == null) {
            stop()
            return
        }
        val accepted =
            synchronized(gattLock) {
                if (running.get()) {
                    activeGatt = gatt
                    true
                } else {
                    false
                }
            }
        if (!accepted) {
            runCatching { gatt.close() }
            stop()
        }
    }

    private fun isCurrentGatt(gatt: BluetoothGatt): Boolean = synchronized(gattLock) { running.get() && activeGatt === gatt }

    private fun handlePsmRead(
        gatt: BluetoothGatt,
        status: Int,
        value: ByteArray?,
    ) {
        if (!isCurrentGatt(gatt)) return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            val psm = BleCarPlayProtocol.parseL2capPsm(value)
            if (psm != null) {
                log("BT-BLE: 发现 LE CarPlay 外设 PSM=0x${psm.toString(16).uppercase()}")
                onPsmDiscovered(gatt.device, psm)
            } else {
                log("BT-BLE: 0xFC94 特征返回值无法解析为有效 L2CAP PSM")
            }
        }
        stop()
    }

    private fun hasPermissions(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
