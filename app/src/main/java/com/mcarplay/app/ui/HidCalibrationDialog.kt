package com.mcarplay.app.ui

import android.app.Activity
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.input.CalibratedAction
import com.mcarplay.app.input.HidCalibrationMemory
import com.mcarplay.app.input.HidCalibrationSession
import com.mcarplay.app.input.HidKeyRule

/**
 * 「方向盘与按键校准」自助引导弹窗：
 *
 * - 实时监测 AirPlay `hidSendReport` 与 iAP2 `0x6802` 两路原始 HID 帧；
 * - 用户点击「学习」后按一下方向盘/中控物理按键，自动完成按下/释放基线比对并持久化到 [HidCalibrationMemory]；
 * - 学习开始超过 3 秒仍未收到任何非触摸 HID 帧时，直接给出「未通过 CarPlay HID 上报」零帧诊断提示。
 */
object HidCalibrationDialog {
    private const val TICK_INTERVAL_MS = 300L
    private const val ZERO_FRAME_WARN_MS = 3_000L

    fun actionLabel(
        activity: Activity,
        action: CalibratedAction,
    ): String =
        when (action) {
            CalibratedAction.NEXT -> activity.getString(R.string.hid_cal_action_next)
            CalibratedAction.PREVIOUS -> activity.getString(R.string.hid_cal_action_previous)
            CalibratedAction.PLAY_PAUSE -> activity.getString(R.string.hid_cal_action_play_pause)
            CalibratedAction.PLAY -> activity.getString(R.string.hid_cal_action_play)
            CalibratedAction.PAUSE -> activity.getString(R.string.hid_cal_action_pause)
            CalibratedAction.BACK -> activity.getString(R.string.hid_cal_action_back)
            CalibratedAction.VOICE -> activity.getString(R.string.hid_cal_action_voice)
        }

    fun show(
        activity: Activity,
        onChanged: () -> Unit,
    ): AlertDialog {
        val density = activity.resources.displayMetrics.density

        fun dp(value: Int): Int = (value * density).toInt()

        val body =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(18), dp(18), dp(14))
            }

        fun makeText(
            parent: LinearLayout,
            value: String,
            size: Float,
            colorRes: Int,
            bold: Boolean = false,
            topDp: Int = 6,
        ): TextView =
            TextView(activity).apply {
                text = value
                textSize = size
                setTextColor(activity.getColor(colorRes))
                if (bold) setTypeface(typeface, Typeface.BOLD)
                setLineSpacing(dp(3).toFloat(), 1f)
                parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(topDp) })
            }

        makeText(body, activity.getString(R.string.hid_cal_title), 17f, R.color.m3_on_surface, bold = true, topDp = 0)
        val subtitleView = makeText(body, "", 12.5f, R.color.m3_on_var, topDp = 6)

        val monitorBox =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_ssid_sel)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                body.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            }
        val frameCounterView = makeText(monitorBox, "", 12f, R.color.m3_primary, bold = true, topDp = 0)
        val liveStatusView = makeText(monitorBox, "", 12.5f, R.color.m3_on_surface, topDp = 4)

        val rowsContainer =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                body.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            }

        data class ActionRowViews(
            val action: CalibratedAction,
            val statusView: TextView,
            val learnBtn: TextView,
            val clearBtn: TextView,
        )

        val rowViews = ArrayList<ActionRowViews>(CalibratedAction.entries.size)
        for (action in CalibratedAction.entries) {
            val row =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(7), 0, dp(7))
                    rowsContainer.addView(this, LinearLayout.LayoutParams(-1, -2))
                }
            val left =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    row.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
                }
            makeText(left, actionLabel(activity, action), 14f, R.color.m3_on_surface, bold = true, topDp = 0)
            val statusView = makeText(left, "", 11.5f, R.color.m3_on_var, topDp = 2)

            val clearBtn =
                TextView(activity).apply {
                    text = activity.getString(R.string.hid_cal_btn_clear_one)
                    textSize = 12f
                    setTextColor(activity.getColor(R.color.m3_on_var))
                    setBackgroundResource(R.drawable.bg_tbtn)
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    row.addView(this, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
                }

            val learnBtn =
                TextView(activity).apply {
                    text = activity.getString(R.string.hid_cal_btn_learn)
                    textSize = 12.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setBackgroundResource(R.drawable.bg_cta_fill)
                    setTextColor(activity.getColor(R.color.m3_on_primary))
                    setPadding(dp(14), dp(7), dp(14), dp(7))
                    row.addView(this, LinearLayout.LayoutParams(-2, -2))
                }

            rowViews += ActionRowViews(action, statusView, learnBtn, clearBtn)
        }

        val actionsBar =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                body.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            }

        fun addFooterButton(
            label: String,
            primary: Boolean,
            onClick: () -> Unit,
        ): TextView =
            TextView(activity)
                .apply {
                    text = label
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(dp(16), dp(10), dp(16), dp(10))
                    if (primary) {
                        setBackgroundResource(R.drawable.bg_cta_fill)
                        setTextColor(activity.getColor(R.color.m3_on_primary))
                    } else {
                        setBackgroundResource(R.drawable.bg_tbtn)
                        setTextColor(activity.getColor(R.color.m3_primary))
                    }
                    setOnClickListener { onClick() }
                }.also { btn ->
                    actionsBar.addView(
                        btn,
                        LinearLayout
                            .LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                            .apply { if (actionsBar.childCount > 0) marginStart = dp(6) },
                    )
                }

        var latestSnapshot = HidCalibrationSession.LiveSnapshot()
        var latestProfileIdentity = ""
        var latestProfile = HidCalibrationMemory.Profile()

        fun render(snapshot: HidCalibrationSession.LiveSnapshot) {
            latestSnapshot = snapshot
            val connected = SessionController.isCalibrationConnected()
            val identity = SessionController.currentCalibrationIdentity()
            val persistable = HidCalibrationMemory.isPersistableIdentity(identity)
            val canLearn = connected && persistable
            subtitleView.text =
                when {
                    connected && persistable -> activity.getString(R.string.hid_cal_connected, identity)
                    connected -> activity.getString(R.string.hid_cal_connected_unidentified)
                    else -> activity.getString(R.string.hid_cal_disconnected)
                }
            val profile = if (identity == latestProfileIdentity) latestProfile else HidCalibrationMemory.Profile()
            frameCounterView.text =
                activity.getString(R.string.hid_cal_frames, snapshot.airplayFrames, snapshot.iap2Frames)

            val learning = snapshot.learningAction
            if (learning != null) {
                val totalNow = snapshot.airplayFrames + snapshot.iap2Frames
                val elapsed = SystemClock.uptimeMillis() - snapshot.learningStartMs
                if (snapshot.waitingRelease) {
                    liveStatusView.setTextColor(activity.getColor(R.color.m3_primary))
                    liveStatusView.text = activity.getString(R.string.hid_cal_waiting_release, actionLabel(activity, learning))
                } else if (elapsed >= ZERO_FRAME_WARN_MS && totalNow <= snapshot.framesAtLearningStart) {
                    liveStatusView.setTextColor(activity.getColor(R.color.m3_error))
                    liveStatusView.text = activity.getString(R.string.hid_cal_zero_frame_hint)
                } else {
                    liveStatusView.setTextColor(activity.getColor(R.color.m3_primary))
                    liveStatusView.text = activity.getString(R.string.hid_cal_listening, actionLabel(activity, learning))
                }
            } else {
                val last = snapshot.lastFrame
                if (last == null) {
                    liveStatusView.setTextColor(activity.getColor(R.color.m3_on_var))
                    liveStatusView.text = activity.getString(R.string.hid_cal_idle_prompt)
                } else {
                    val hex = last.bytes.joinToString(" ") { "%02X".format(it) }
                    val matched = snapshot.lastMatchedActions
                    if (matched.isNotEmpty()) {
                        liveStatusView.setTextColor(activity.getColor(R.color.m3_primary))
                        liveStatusView.text =
                            activity.getString(
                                R.string.hid_cal_last_matched,
                                matched.joinToString(" / ") { actionLabel(activity, it) },
                                last.channel.name,
                                hex,
                            )
                    } else {
                        liveStatusView.setTextColor(activity.getColor(R.color.m3_on_var))
                        liveStatusView.text = activity.getString(R.string.hid_cal_last_default, last.channel.name, hex)
                    }
                }
            }

            for (row in rowViews) {
                val rule = profile.ruleFor(row.action)
                val isLearningThis = learning == row.action
                row.statusView.text =
                    if (rule != null) {
                        activity.getString(R.string.hid_cal_status_learned, rule.summary())
                    } else {
                        activity.getString(R.string.hid_cal_status_default)
                    }
                row.statusView.setTextColor(activity.getColor(if (rule != null) R.color.m3_primary else R.color.m3_on_var))
                row.clearBtn.visibility = if (rule != null && !isLearningThis) android.view.View.VISIBLE else android.view.View.GONE
                if (isLearningThis) {
                    row.learnBtn.isEnabled = true
                    row.learnBtn.alpha = 1f
                    row.learnBtn.text = activity.getString(R.string.hid_cal_btn_cancel)
                    row.learnBtn.setBackgroundResource(R.drawable.bg_tbtn)
                    row.learnBtn.setTextColor(activity.getColor(R.color.m3_error))
                } else if (canLearn) {
                    row.learnBtn.isEnabled = true
                    row.learnBtn.alpha = 1f
                    row.learnBtn.text = activity.getString(R.string.hid_cal_btn_learn)
                    row.learnBtn.setBackgroundResource(R.drawable.bg_cta_fill)
                    row.learnBtn.setTextColor(activity.getColor(R.color.m3_on_primary))
                } else {
                    row.learnBtn.isEnabled = false
                    row.learnBtn.alpha = 0.45f
                    row.learnBtn.text = activity.getString(R.string.hid_cal_btn_learn)
                    row.learnBtn.setBackgroundResource(R.drawable.bg_tbtn)
                    row.learnBtn.setTextColor(activity.getColor(R.color.m3_on_var))
                }
            }
        }

        val handler = Handler(Looper.getMainLooper())
        val listener =
            object : HidCalibrationSession.Listener {
                override fun onSnapshot(snapshot: HidCalibrationSession.LiveSnapshot) {
                    handler.post { render(snapshot) }
                }

                override fun onRuleLearned(rule: HidKeyRule) {
                    val identityNow = SessionController.currentCalibrationIdentity()
                    val profile = HidCalibrationMemory.load(activity.applicationContext, identityNow)
                    handler.post {
                        latestProfileIdentity = identityNow
                        latestProfile = profile
                        Toast
                            .makeText(
                                activity,
                                activity.getString(R.string.hid_cal_learned_toast, actionLabel(activity, rule.action)),
                                Toast.LENGTH_SHORT,
                            ).show()
                        onChanged()
                    }
                }
            }

        for (row in rowViews) {
            row.learnBtn.setOnClickListener {
                if (latestSnapshot.learningAction == row.action) {
                    HidCalibrationSession.cancelLearning()
                } else if (SessionController.isCalibrationConnected() &&
                    HidCalibrationMemory.isPersistableIdentity(SessionController.currentCalibrationIdentity())
                ) {
                    HidCalibrationSession.beginLearning(row.action, SystemClock.uptimeMillis())
                }
            }
            row.clearBtn.setOnClickListener {
                val identityNow = SessionController.currentCalibrationIdentity()
                latestProfileIdentity = identityNow
                latestProfile = HidCalibrationMemory.removeAction(activity, identityNow, row.action)
                HidCalibrationSession.clearEdges()
                render(latestSnapshot)
                onChanged()
            }
        }

        val dialog =
            AlertDialog
                .Builder(activity)
                .setView(ScrollView(activity).apply { setBackgroundResource(R.drawable.bg_dialog_panel) }.also { it.addView(body) })
                .create()

        addFooterButton(activity.getString(R.string.hid_cal_btn_clear_all), primary = false) {
            val identityNow = SessionController.currentCalibrationIdentity()
            HidCalibrationSession.cancelLearning()
            HidCalibrationSession.clearEdges()
            HidCalibrationMemory.clear(activity, identityNow)
            latestProfileIdentity = identityNow
            latestProfile = HidCalibrationMemory.Profile()
            Toast.makeText(activity, R.string.hid_cal_cleared_toast, Toast.LENGTH_SHORT).show()
            render(latestSnapshot)
            onChanged()
        }
        addFooterButton(activity.getString(R.string.hid_cal_btn_done), primary = true) { dialog.dismiss() }

        val ticker =
            object : Runnable {
                override fun run() {
                    if (!dialog.isShowing) return
                    HidCalibrationSession.pollLearningTimeout(
                        activity,
                        SessionController.currentCalibrationIdentity(),
                        SystemClock.uptimeMillis(),
                    )
                    render(latestSnapshot)
                    handler.postDelayed(this, TICK_INTERVAL_MS)
                }
            }

        dialog.setOnShowListener {
            PanelWindow.apply(dialog, activity)
            HidCalibrationSession.startMonitoring(listener)
            handler.postDelayed(ticker, TICK_INTERVAL_MS)
        }
        dialog.setOnDismissListener {
            handler.removeCallbacksAndMessages(null)
            HidCalibrationSession.cancelLearning()
            HidCalibrationSession.stopMonitoring(listener)
            onChanged()
        }
        val initialIdentity = SessionController.currentCalibrationIdentity()
        Thread(
            {
                val profile = HidCalibrationMemory.load(activity.applicationContext, initialIdentity)
                handler.post {
                    latestProfileIdentity = initialIdentity
                    latestProfile = profile
                    if (dialog.isShowing) render(latestSnapshot)
                }
            },
            "hid-calibration-profile",
        ).apply { isDaemon = true }.start()
        dialog.show()
        return dialog
    }
}
