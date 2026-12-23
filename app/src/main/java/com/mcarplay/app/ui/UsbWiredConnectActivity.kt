package com.mcarplay.app.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.mcarplay.app.MainActivity
import com.mcarplay.app.R
import com.mcarplay.app.compat.CompatibilityPrefs

/** 实验性 USB 有线 CarPlay 入口：打开页面不会自动申请 root，需用户确认后才开始。 */
class UsbWiredConnectActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var stop: Button
    private lateinit var audio: CheckBox
    private lateinit var iphoneIdentity: CheckBox
    private lateinit var directHost: EditText
    private var returnedToMain = false
    private var stopObserving: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!CompatibilityPrefs.experimentalWiredUsb(this)) {
            finish()
            return
        }
        title = getString(R.string.wired_title)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(pad, pad, pad, pad)
            }
        root.addView(
            TextView(this).apply {
                text = getString(R.string.wired_title)
                setTextColor(Color.WHITE)
                textSize = 25f
                gravity = Gravity.CENTER
            },
            matchWrap(),
        )
        root.addView(
            TextView(this).apply {
                text =
                    getString(R.string.wired_risk_banner)
                setTextColor(0xFFB8C2C8.toInt())
                textSize = 14f
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.25f)
            },
            matchWrap(top = 12),
        )
        status =
            TextView(this).apply {
                setTextColor(0xFF3DD6C4.toInt())
                textSize = 18f
                gravity = Gravity.CENTER
            }
        detail =
            TextView(this).apply {
                setTextColor(0xFFE0E0E5.toInt())
                textSize = 13f
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.25f)
            }
        root.addView(status, matchWrap(top = 28))
        root.addView(detail, matchWrap(top = 10))
        audio =
            CheckBox(this).apply {
                text = "发送 CarWith 声音（AAC-LC → PCM 自动降级）"
                isChecked = true
                setTextColor(Color.WHITE)
                textSize = 14f
            }
        root.addView(audio, matchWrap(top = 18))
        iphoneIdentity =
            CheckBox(this).apply {
                text = "优先使用 iPhone 兼容 USB 身份（失败自动回退）"
                isChecked = true
                setTextColor(Color.WHITE)
                textSize = 14f
            }
        root.addView(iphoneIdentity, matchWrap(top = 6))
        directHost =
            EditText(this).apply {
                hint = "自动发现失败时的直连地址（可选，端口固定 17000）"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                setSingleLine(true)
                setTextColor(Color.WHITE)
                setHintTextColor(0xFF8E989D.toInt())
                textSize = 13f
            }
        root.addView(directHost, matchWrap(top = 10))
        root.addView(
            Button(this).apply {
                text = "开始 / 重试"
                setOnClickListener {
                    AlertDialog
                        .Builder(this@UsbWiredConnectActivity)
                        .setTitle(R.string.wired_confirm_title)
                        .setMessage(R.string.wired_confirm_message)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            returnedToMain = false
                            UsbNcmAutoConnector.connect(
                                this@UsbWiredConnectActivity,
                                enableAudio = audio.isChecked,
                                manualHost = directHost.text?.toString(),
                                preferIphoneIdentity = iphoneIdentity.isChecked,
                            )
                        }.show()
                }
            },
            matchWrap(top = 24),
        )
        stop =
            Button(this).apply {
                text = "停止并恢复 USB"
                setOnClickListener {
                    UsbNcmAutoConnector.stop(this@UsbWiredConnectActivity)
                }
            }
        root.addView(stop, matchWrap(top = 8))
        setContentView(ScrollView(this).apply { addView(root) })

        stopObserving =
            UsbNcmAutoConnector.observe { snapshot ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    status.text =
                        when (snapshot.phase) {
                            UsbNcmAutoConnector.Phase.IDLE -> "等待连接"
                            UsbNcmAutoConnector.Phase.REQUESTING_ROOT -> "正在请求 root"
                            UsbNcmAutoConnector.Phase.PREPARING_USB -> "正在建立 USB 有线设备"
                            UsbNcmAutoConnector.Phase.FINDING_PEER -> "正在查找接收端（DiPlay/MacPlay）"
                            UsbNcmAutoConnector.Phase.STARTING_AIRPLAY -> "正在连接 AirPlay"
                            UsbNcmAutoConnector.Phase.CONNECTED -> "USB 有线 CarPlay 已启动"
                            UsbNcmAutoConnector.Phase.STOPPING -> "正在断开"
                            UsbNcmAutoConnector.Phase.FAILED -> "连接失败"
                        }
                    detail.text = snapshot.detail
                    stop.visibility =
                        if (snapshot.phase == UsbNcmAutoConnector.Phase.IDLE) View.GONE else View.VISIBLE
                    if (snapshot.phase == UsbNcmAutoConnector.Phase.CONNECTED && !returnedToMain) {
                        returnedToMain = true
                        Toast.makeText(this, "USB 有线 CarPlay 已启动，正在返回主界面", Toast.LENGTH_SHORT).show()
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        )
                        finish()
                    }
                }
            }
    }

    override fun onDestroy() {
        stopObserving?.invoke()
        stopObserving = null
        super.onDestroy()
    }

    private fun matchWrap(top: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (top * resources.displayMetrics.density).toInt()
        }
}
