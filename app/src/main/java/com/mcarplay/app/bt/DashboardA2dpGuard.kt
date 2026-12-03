package com.mcarplay.app.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.mcarplay.app.util.Bg
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Scope temporary A2DP disconnections to the dashboard audio stream and its paired peer. */
internal class DashboardA2dpGuard(
    context: Context,
    peerAddress: String,
    private val log: (String) -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val peerAddress = peerAddress.uppercase(Locale.ROOT)
    private var started = false
    private val worker =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "dashboard-a2dp").apply { isDaemon = true }
        }
    private var pending: Future<*>? = null
    private var nextCheckAt = 0L
    private var registered = false

    @Volatile
    private var closed = false

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (intent.action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED ||
                    intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) != BluetoothProfile.STATE_CONNECTED
                ) {
                    return
                }
                val device =
                    if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    }
                if (peerAddress.equals(device?.address, ignoreCase = true)) scheduleCheck()
            }
        }

    /** Startup runs off the UI thread. Give the phone route time to settle before setting its media volume. */
    fun start() {
        val initial =
            synchronized(this) {
                if (closed || started || !BluetoothAdapter.checkBluetoothAddress(peerAddress)) return
                started = true
                owners[peerAddress] = this
                try {
                    ContextCompat.registerReceiver(
                        app,
                        receiver,
                        IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED),
                        ContextCompat.RECEIVER_EXPORTED,
                    )
                    registered = true
                } catch (_: RuntimeException) {
                    log("DASHBOARD A2DP: 无法监听蓝牙媒体连接")
                }
                scheduleCheck()
            }
        try {
            initial?.get(2_500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: java.util.concurrent.TimeoutException) {
            log("DASHBOARD A2DP: 等待蓝牙媒体断开超时，继续启动音频")
        } catch (_: java.util.concurrent.CancellationException) {
            // 会话在音频启动期间结束。
        } catch (error: java.util.concurrent.ExecutionException) {
            log("DASHBOARD A2DP: 检查失败（${error.cause?.javaClass?.simpleName}）")
        }
    }

    @Synchronized
    private fun scheduleCheck(): Future<*>? {
        if (closed) return null
        pending?.let { return it }
        val delay = (nextCheckAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        return worker
            .schedule({
                synchronized(this) {
                    pending = null
                    if (closed) return@schedule
                    nextCheckAt = SystemClock.elapsedRealtime() + 3_000L
                }
                val result =
                    synchronized(recoveryLock) {
                        val recovery = recoveryStore(app)
                        BtProfiles.disconnectMedia(
                            app,
                            peerAddress,
                            isActive = { !closed && owners[peerAddress] === this },
                            recordRecovery = { recovery.record(peerAddress) },
                            clearRecovery = { recovery.forget(peerAddress) },
                        )
                    }
                when (result) {
                    BtProfiles.MediaDisconnect.DISCONNECTED -> log("DASHBOARD A2DP: 已临时断开车机蓝牙媒体")
                    BtProfiles.MediaDisconnect.FAILED -> log("DASHBOARD A2DP: 未能断开车机蓝牙媒体")
                    BtProfiles.MediaDisconnect.ALREADY_DISCONNECTED, BtProfiles.MediaDisconnect.CANCELLED -> Unit
                }
            }, delay, TimeUnit.MILLISECONDS)
            .also { pending = it }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        pending?.cancel(false)
        pending = null
        worker.shutdownNow()
        if (registered) runCatching { app.unregisterReceiver(receiver) }
        if (started && owners.remove(peerAddress, this)) {
            Bg.run("dashboard-a2dp-restore") { restore(app, peerAddress, log) }
        }
    }

    companion object {
        private const val RECOVERY_PREFS = "dashboard_a2dp_recovery"
        private val recoveryLock = Any()
        private val owners = ConcurrentHashMap<String, DashboardA2dpGuard>()

        private fun recoveryStore(context: Context) =
            DashboardA2dpRecoveryStore(context.getSharedPreferences(RECOVERY_PREFS, Context.MODE_PRIVATE))

        /** Restores only links previously disconnected by this app, without delaying startup. */
        fun restoreAfterCrash(
            context: Context,
            log: (String) -> Unit,
        ) {
            val app = context.applicationContext
            Bg.run("dashboard-a2dp-crash-restore") {
                recoveryStore(app).peers().forEach { restore(app, it, log) }
            }
        }

        private fun restore(
            context: Context,
            peer: String,
            log: (String) -> Unit,
        ) {
            synchronized(recoveryLock) {
                fun canRestore() = !owners.containsKey(peer)
                if (!canRestore()) return
                val recovery = recoveryStore(context)
                if (!BluetoothAdapter.checkBluetoothAddress(peer)) {
                    recovery.forget(peer)
                    return
                }
                when (recovery.restore(peer) { BtProfiles.restoreMedia(context, peer, ::canRestore) }) {
                    DashboardA2dpRecoveryStore.Result.RESTORED -> log("DASHBOARD A2DP: 已完成车机蓝牙媒体恢复检查")
                    DashboardA2dpRecoveryStore.Result.PENDING -> if (canRestore()) log("DASHBOARD A2DP: 暂未恢复车机蓝牙媒体")
                    DashboardA2dpRecoveryStore.Result.NOT_REQUIRED -> Unit
                }
            }
        }
    }
}

/** Local recovery markers are written before a disconnect so a killed app can pick them up. */
internal class DashboardA2dpRecoveryStore(
    private val prefs: SharedPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Result { NOT_REQUIRED, RESTORED, PENDING }

    fun peers(): Set<String> = prefs.all.keys

    @SuppressLint("ApplySharedPref")
    fun record(peer: String): Boolean = prefs.edit().putLong(peer, clock()).commit()

    fun forget(peer: String) {
        prefs.edit().remove(peer).apply()
    }

    fun restore(
        peer: String,
        restoreLink: () -> Boolean,
    ): Result {
        val recordedAt = prefs.all[peer] as? Long ?: return Result.NOT_REQUIRED
        val age = clock() - recordedAt
        if (age !in 0..TimeUnit.DAYS.toMillis(1)) {
            forget(peer)
            return Result.NOT_REQUIRED
        }
        if (!restoreLink()) return Result.PENDING
        forget(peer)
        return Result.RESTORED
    }
}
