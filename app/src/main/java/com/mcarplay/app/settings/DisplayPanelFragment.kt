package com.mcarplay.app.settings

import android.content.Context
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.audio.AudioDuckingPrefs
import com.mcarplay.app.bt.AutoConnectPrefs
import com.mcarplay.app.bt.BtEnhancementPrefs
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.ScreenReturnStrategy
import com.mcarplay.app.input.HidCalibrationMemory
import com.mcarplay.app.ui.HidCalibrationDialog
import com.mcarplay.app.ui.UsbNcmAutoConnector

/**
 * 「车机设置」主面板：按车载交互频率分层（连接与蓝牙 → 画面与显示 → 音频平衡 →
 * 折叠的兼容兜底与实验开关），并提供「蓝牙连接增强（L7）」独立入口。
 */
class DisplayPanelFragment : SettingsPanelFragment() {
    private var summaryPill: TextView? = null
    private var btBadge: TextView? = null
    private var compatBadge: TextView? = null
    private var hidCalibrationSummary: TextView? = null
    private var hidCalibrationRefreshSerial = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_panel_display, container, false)

    override fun onResume() {
        super.onResume()
        refreshSummaryAndBadges()
        refreshHidCalibrationSummary()
    }

    override fun onViewCreated(view: View) {
        val ctx = requireContext()
        val selectedText = ctx.getColor(R.color.ui_on_accent)
        val idleText = ctx.getColor(R.color.ui_text_secondary)

        summaryPill = view.findViewById(R.id.carSummaryPill)
        btBadge = view.findViewById(R.id.btEnhancementBadge)
        compatBadge = view.findViewById(R.id.compatBadge)

        // 入口：蓝牙连接增强（L7 三档分层设置）
        view.findViewById<View>(R.id.rowBtEnhancements).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            (activity as? SettingsNavigationHost)?.openBtEnhancements()
        }

        // 上车自动连接（车机蓝牙 ACL 连上时自动拉起会话）：默认开
        val autoConnectRow = view.findViewById<View>(R.id.rowAutoConnect)
        val autoConnectSwitch = view.findViewById<SwitchCompat>(R.id.switchAutoConnect)
        autoConnectSwitch.isChecked = AutoConnectPrefs.enabled(ctx)

        // 保持 applyAutoConnect 方法名与调用顺序（AutoConnectLifecycleTest 契约）
        fun applyAutoConnect(enabled: Boolean) {
            if (enabled == AutoConnectPrefs.enabled(ctx)) return
            if (!enabled) SessionController.onAutoConnectDisabled()
            AutoConnectPrefs.setEnabled(ctx, enabled)
            autoConnectSwitch.isChecked = enabled
            autoConnectRow.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            hostToast(getString(if (enabled) R.string.sf_auto_connect_on else R.string.sf_auto_connect_off))
        }
        autoConnectRow.setOnClickListener { applyAutoConnect(!autoConnectSwitch.isChecked) }

        // 方向盘与按键自助校准（无需开发者看日志即可学习每台车机的物理按键）
        hidCalibrationSummary = view.findViewById(R.id.hidCalibrationSummary)
        refreshHidCalibrationSummary()
        view.findViewById<View>(R.id.rowHidCalibration).setOnClickListener { row ->
            row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            HidCalibrationDialog.show(requireActivity()) { refreshHidCalibrationSummary() }
        }

        // 连接时真息屏（物理面板断电）：会话中切换立即生效
        bindSwitchRow(
            row = view.findViewById(R.id.rowScreenOff),
            toggle = view.findViewById(R.id.switchScreenOff),
            initial = DisplayPrefs.screenOffOnConnect(ctx),
        ) { enabled ->
            DisplayPrefs.setScreenOffOnConnect(ctx, enabled)
            SessionController.applyScreenOffPreference(enabled)
            hostToast(getString(if (enabled) R.string.sf_screen_off_on else R.string.sf_screen_off_off))
        }

        // 目标帧率（30 / 60 fps，实时生效）
        val fps30 = view.findViewById<TextView>(R.id.btnFps30)
        val fps60 = view.findViewById<TextView>(R.id.btnFps60)

        fun refreshFps(active30: Boolean) {
            fps30.setBackgroundResource(if (active30) R.drawable.bg_segment_sel else R.drawable.bg_segment)
            fps30.setTextColor(if (active30) selectedText else idleText)
            fps60.setBackgroundResource(if (active30) R.drawable.bg_segment else R.drawable.bg_segment_sel)
            fps60.setTextColor(if (active30) idleText else selectedText)
        }
        refreshFps(DisplayPrefs.fps(ctx) < 60)

        fun applyFps(fps: Int) {
            DisplayPrefs.setFps(ctx, fps)
            refreshFps(fps < 60)
            val live = SessionController.refreshSessionSnapshot().videoRunning
            hostToast(getString(if (live) R.string.sf_fps_live else R.string.sf_fps_set, fps))
            if (live) SessionController.setActiveTargetFps(fps)
            refreshSummaryAndBadges()
        }
        fps30.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyFps(30)
        }
        fps60.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyFps(60)
        }

        // 流分辨率缩放（30%..160%，步进 5%，带 -/+ 步进按钮）
        val scaleSeek = view.findViewById<SeekBar>(R.id.displayScaleSeek)
        val scaleValue = view.findViewById<TextView>(R.id.displayScaleValue)
        val scaleNote = view.findViewById<TextView>(R.id.displayScaleNote)
        val scaleMinus = view.findViewById<View>(R.id.btnScaleMinus)
        val scalePlus = view.findViewById<View>(R.id.btnScalePlus)

        fun progressOf(percent: Int) = (percent - DisplayPrefs.SCALE_MIN) / DisplayPrefs.SCALE_STEP

        fun percentOf(progress: Int) = DisplayPrefs.SCALE_MIN + progress * DisplayPrefs.SCALE_STEP

        fun refreshScaleNote() {
            val snapshot = SessionController.refreshSessionSnapshot()
            val runningNow = snapshot.videoRunning
            scaleNote.text =
                if (runningNow) {
                    getString(R.string.sf_scale_running, snapshot.scalePercent)
                } else {
                    getString(R.string.lay_next_connection)
                }
        }

        fun commitScale(percent: Int) {
            val clamped = percent.coerceIn(DisplayPrefs.SCALE_MIN, DisplayPrefs.SCALE_MAX)
            scaleSeek.progress = progressOf(clamped)
            scaleValue.text = getString(R.string.car_scale_percent, clamped)
            DisplayPrefs.setScalePercent(ctx, clamped)
            hostToast(getString(R.string.sf_scale_saved, clamped))
            refreshScaleNote()
            refreshSummaryAndBadges()
        }

        val savedScale = DisplayPrefs.scalePercent(ctx)
        scaleSeek.progress = progressOf(savedScale)
        scaleValue.text = getString(R.string.car_scale_percent, savedScale)
        refreshScaleNote()

        scaleSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean,
                ) {
                    if (!fromUser) return
                    scaleValue.text = getString(R.string.car_scale_percent, percentOf(progress))
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    commitScale(percentOf(scaleSeek.progress))
                }
            },
        )
        scaleMinus.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            commitScale(DisplayPrefs.scalePercent(ctx) - DisplayPrefs.SCALE_STEP)
        }
        scalePlus.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            commitScale(DisplayPrefs.scalePercent(ctx) + DisplayPrefs.SCALE_STEP)
        }

        // 导航时音乐音量（ducking：0..-30 dB，步进按钮 ±3 dB）
        val duckSeek = view.findViewById<SeekBar>(R.id.duckLevelSeek)
        val duckValue = view.findViewById<TextView>(R.id.duckLevelValue)
        val duckMinus = view.findViewById<View>(R.id.btnDuckMinus)
        val duckPlus = view.findViewById<View>(R.id.btnDuckPlus)

        fun duckLabel(db: Int) = if (db == 0) getString(R.string.lay_duck_level_off) else getString(R.string.lay_duck_level_value, db)

        fun applyDuck(
            db: Int,
            showToast: Boolean,
        ) {
            val clamped = AudioDuckingPrefs.clamp(db)
            duckSeek.progress = AudioDuckingPrefs.progressOfDb(clamped)
            duckValue.text = duckLabel(clamped)
            AudioDuckingPrefs.setDuckDb(ctx, clamped)
            SessionController.applyDuckDb(clamped)
            if (showToast) {
                hostToast(if (clamped == 0) getString(R.string.sf_duck_off) else getString(R.string.sf_duck_saved, clamped))
            }
        }

        val savedDuck = AudioDuckingPrefs.duckDb(ctx)
        duckSeek.progress = AudioDuckingPrefs.progressOfDb(savedDuck)
        duckValue.text = duckLabel(savedDuck)
        duckSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean,
                ) {
                    if (!fromUser) return
                    duckValue.text = duckLabel(AudioDuckingPrefs.dbOfProgress(progress))
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    applyDuck(AudioDuckingPrefs.dbOfProgress(duckSeek.progress), showToast = true)
                }
            },
        )
        // 右滑压低更多（数值更负）：- 表示减小压低幅度（往 0 dB 靠），+ 表示加大压低幅度（往 -30 dB 靠）
        duckMinus.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyDuck(AudioDuckingPrefs.duckDb(ctx) + 3, showToast = true)
        }
        duckPlus.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyDuck(AudioDuckingPrefs.duckDb(ctx) - 3, showToast = true)
        }

        // 音乐基础音量（0..-20 dB，步进按钮 ±2 dB）
        val musicSeek = view.findViewById<SeekBar>(R.id.musicAttenuationSeek)
        val musicValue = view.findViewById<TextView>(R.id.musicAttenuationValue)
        val musicMinus = view.findViewById<View>(R.id.btnMusicMinus)
        val musicPlus = view.findViewById<View>(R.id.btnMusicPlus)
        musicSeek.max = -AudioDuckingPrefs.MUSIC_ATTENUATION_MIN_DB

        fun applyMusicAttenuation(db: Int) {
            val clamped = AudioDuckingPrefs.clampMusicAttenuationDb(db)
            musicSeek.progress = AudioDuckingPrefs.progressOfMusicAttenuationDb(clamped)
            musicValue.text = getString(R.string.lay_duck_level_value, clamped)
            AudioDuckingPrefs.setMusicAttenuationDb(ctx, clamped)
            SessionController.applyMusicAttenuationDb(clamped)
        }

        val savedMusicDb = AudioDuckingPrefs.musicAttenuationDb(ctx)
        musicSeek.progress = AudioDuckingPrefs.progressOfMusicAttenuationDb(savedMusicDb)
        musicValue.text = getString(R.string.lay_duck_level_value, savedMusicDb)
        musicSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean,
                ) {
                    if (!fromUser) return
                    applyMusicAttenuation(AudioDuckingPrefs.musicAttenuationDbOfProgress(progress))
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            },
        )
        musicMinus.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyMusicAttenuation(AudioDuckingPrefs.musicAttenuationDb(ctx) + 2)
        }
        musicPlus.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyMusicAttenuation(AudioDuckingPrefs.musicAttenuationDb(ctx) - 2)
        }

        // 兼容兜底与实验开关（默认折叠卡片）
        val compatHeader = view.findViewById<View>(R.id.compatHeader)
        val compatBody = view.findViewById<View>(R.id.compatBody)
        val compatChevron = view.findViewById<ImageView>(R.id.compatChevron)
        var compatExpanded = activeCompatCount(ctx) > 0

        fun renderCompatExpand() {
            compatBody.visibility = if (compatExpanded) View.VISIBLE else View.GONE
            compatChevron.rotation = if (compatExpanded) 180f else 0f
        }
        renderCompatExpand()
        compatHeader.setOnClickListener {
            compatExpanded = !compatExpanded
            renderCompatExpand()
        }

        bindSwitchRow(
            view.findViewById(R.id.rowPlainFallback),
            view.findViewById(R.id.switchPlainFallback),
            CompatibilityPrefs.plainFallback(ctx),
        ) { enabled ->
            CompatibilityPrefs.setPlainFallback(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_plain_on else R.string.sf_plain_off))
            refreshSummaryAndBadges()
        }
        bindSwitchRow(
            view.findViewById(R.id.rowAudioBaseline),
            view.findViewById(R.id.switchAudioBaseline),
            CompatibilityPrefs.audioBaseline(ctx),
        ) { enabled ->
            CompatibilityPrefs.setAudioBaseline(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_audio_fallback_on else R.string.sf_audio_fallback_off))
            refreshSummaryAndBadges()
        }
        bindSwitchRow(
            view.findViewById(R.id.rowAudioForcePcm),
            view.findViewById(R.id.switchAudioForcePcm),
            CompatibilityPrefs.audioForcePcm(ctx),
        ) { enabled ->
            CompatibilityPrefs.setAudioForcePcm(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_audio_force_pcm_on else R.string.sf_audio_force_pcm_off))
            refreshSummaryAndBadges()
        }
        bindSwitchRow(
            view.findViewById(R.id.rowAudioRebuildAfterBorrow),
            view.findViewById(R.id.switchAudioRebuildAfterBorrow),
            CompatibilityPrefs.audioRebuildAfterBorrow(ctx),
        ) { enabled ->
            CompatibilityPrefs.setAudioRebuildAfterBorrow(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_audio_rebuild_after_borrow_on else R.string.sf_audio_rebuild_after_borrow_off))
            refreshSummaryAndBadges()
        }
        bindSwitchRow(
            view.findViewById(R.id.rowReturnToCarTeardown),
            view.findViewById(R.id.switchReturnToCarTeardown),
            CompatibilityPrefs.returnToCarScreenTeardown(ctx),
        ) { enabled ->
            CompatibilityPrefs.setReturnToCarScreenTeardown(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_return_to_car_teardown_on else R.string.sf_return_to_car_teardown_off))
            refreshSummaryAndBadges()
        }
        bindSwitchRow(
            view.findViewById(R.id.rowCheryDisableBt),
            view.findViewById(R.id.switchCheryDisableBt),
            CompatibilityPrefs.cheryDisableBluetooth(ctx),
        ) { enabled ->
            CompatibilityPrefs.setCheryDisableBluetooth(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_chery_disable_bt_on else R.string.sf_chery_disable_bt_off))
            refreshSummaryAndBadges()
        }
        bindSwitchRow(
            view.findViewById(R.id.rowTranscodeMismatch),
            view.findViewById(R.id.switchTranscodeMismatch),
            CompatibilityPrefs.transcodeOnGeometryMismatch(ctx),
        ) { enabled ->
            CompatibilityPrefs.setTranscodeOnGeometryMismatch(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_transcode_mismatch_on else R.string.sf_transcode_mismatch_off))
            refreshSummaryAndBadges()
        }
        bindSwitchRow(
            view.findViewById(R.id.rowHidRaw),
            view.findViewById(R.id.switchHidRaw),
            DisplayPrefs.hidRawLog(ctx),
        ) { enabled ->
            DisplayPrefs.setHidRawLog(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_hid_on else R.string.sf_hid_off))
            refreshSummaryAndBadges()
        }

        bindSwitchRow(
            view.findViewById(R.id.rowWiredUsb),
            view.findViewById(R.id.switchWiredUsb),
            CompatibilityPrefs.experimentalWiredUsb(ctx),
        ) { enabled ->
            CompatibilityPrefs.setExperimentalWiredUsb(ctx, enabled)
            if (!enabled) UsbNcmAutoConnector.stopIfActive(ctx)
            hostToast(getString(if (enabled) R.string.sf_wired_usb_on else R.string.sf_wired_usb_off))
            refreshSummaryAndBadges()
        }

        bindSwitchRow(
            view.findViewById(R.id.rowTemporaryWifiJoin),
            view.findViewById(R.id.switchTemporaryWifiJoin),
            CompatibilityPrefs.temporaryWifiJoin(ctx),
        ) { enabled ->
            CompatibilityPrefs.setTemporaryWifiJoin(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_temporary_wifi_on else R.string.sf_temporary_wifi_off))
            refreshSummaryAndBadges()
        }

        bindSwitchRow(
            view.findViewById(R.id.rowNoSessionWakeLock),
            view.findViewById(R.id.switchNoSessionWakeLock),
            CompatibilityPrefs.experimentalNoSessionWakeLock(ctx),
        ) { enabled ->
            CompatibilityPrefs.setExperimentalNoSessionWakeLock(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_no_session_wake_lock_on else R.string.sf_no_session_wake_lock_off))
            refreshSummaryAndBadges()
        }

        bindSwitchRow(
            view.findViewById(R.id.rowSocketLease),
            view.findViewById(R.id.switchSocketLease),
            CompatibilityPrefs.socketLeaseExperiment(ctx),
        ) { enabled ->
            CompatibilityPrefs.setSocketLeaseExperiment(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_socket_lease_on else R.string.sf_socket_lease_off))
            refreshSummaryAndBadges()
        }

        bindSwitchRow(
            view.findViewById(R.id.rowCarwithEntryRetry),
            view.findViewById(R.id.switchCarwithEntryRetry),
            CompatibilityPrefs.carwithEntryRetryExperiment(ctx),
        ) { enabled ->
            CompatibilityPrefs.setCarwithEntryRetryExperiment(ctx, enabled)
            hostToast(getString(if (enabled) R.string.sf_carwith_entry_retry_on else R.string.sf_carwith_entry_retry_off))
            refreshSummaryAndBadges()
        }

        // 帕萨特「回主界面再进」实验策略：四选一
        val passatButtons =
            listOf(
                ScreenReturnStrategy.OFF to view.findViewById<TextView>(R.id.btnPassat0),
                ScreenReturnStrategy.REBUILD_RETRY to view.findViewById<TextView>(R.id.btnPassat1),
                ScreenReturnStrategy.DISCONNECT_AFTER_FAILURES to view.findViewById<TextView>(R.id.btnPassat2),
                ScreenReturnStrategy.NO_REBUILD to view.findViewById<TextView>(R.id.btnPassat3),
            )

        fun refreshPassat(selected: ScreenReturnStrategy) {
            passatButtons.forEach { (strategy, button) ->
                val on = strategy == selected
                button.setBackgroundResource(if (on) R.drawable.bg_segment_sel else R.drawable.bg_segment)
                button.setTextColor(if (on) selectedText else idleText)
            }
        }

        var passatCurrent = CompatibilityPrefs.screenReturnStrategy(ctx)
        refreshPassat(passatCurrent)
        passatButtons.forEach { (strategy, button) ->
            button.setOnClickListener {
                if (strategy == passatCurrent) return@setOnClickListener
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                passatCurrent = strategy
                CompatibilityPrefs.setScreenReturnStrategy(ctx, strategy)
                refreshPassat(strategy)
                refreshSummaryAndBadges()
                hostToast(
                    getString(
                        when (strategy) {
                            ScreenReturnStrategy.OFF -> R.string.sf_passat_off
                            ScreenReturnStrategy.REBUILD_RETRY -> R.string.sf_passat_retry
                            ScreenReturnStrategy.DISCONNECT_AFTER_FAILURES -> R.string.sf_passat_disconnect
                            ScreenReturnStrategy.NO_REBUILD -> R.string.sf_passat_norebuild
                        },
                    ),
                )
            }
        }

        refreshSummaryAndBadges()
    }

    private fun refreshHidCalibrationSummary() {
        val summary = hidCalibrationSummary ?: return
        val appContext = context?.applicationContext ?: return
        val identity = SessionController.currentCalibrationIdentity()
        val serial = ++hidCalibrationRefreshSerial
        Thread(
            {
                val count = HidCalibrationMemory.load(appContext, identity).rules.size
                summary.post {
                    if (serial != hidCalibrationRefreshSerial || !isAdded) return@post
                    summary.text =
                        if (count > 0) {
                            getString(R.string.lay_hid_calibration_count, count)
                        } else {
                            getString(R.string.lay_hid_calibration_none)
                        }
                }
            },
            "hid-calibration-summary",
        ).apply { isDaemon = true }.start()
    }

    private fun refreshSummaryAndBadges() {
        val ctx = context ?: return
        val btActive = BtEnhancementPrefs.snapshot(ctx).tierCounts().total
        val scale = DisplayPrefs.scalePercent(ctx)
        val fps = DisplayPrefs.fps(ctx)
        val btSummaryText =
            if (btActive == 0) {
                getString(R.string.car_summary_bt_off)
            } else {
                getString(R.string.car_summary_bt_on, btActive)
            }
        summaryPill?.text = getString(R.string.car_summary_pill, scale, fps, btSummaryText)

        btBadge?.apply {
            if (btActive == 0) {
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(ctx.getColor(R.color.ui_text_secondary))
                setText(R.string.bt_l7_badge_off)
            } else {
                setBackgroundResource(R.drawable.bg_count)
                setTextColor(ctx.getColor(R.color.ui_accent_text))
                text = getString(R.string.bt_l7_badge_active, btActive)
            }
        }

        val compatActive = activeCompatCount(ctx)
        compatBadge?.apply {
            if (compatActive == 0) {
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(ctx.getColor(R.color.ui_text_secondary))
                setText(R.string.car_compat_all_default)
            } else {
                setBackgroundResource(R.drawable.bg_badge_warn)
                setTextColor(ctx.getColor(R.color.ui_warn_text))
                text = getString(R.string.car_compat_active_count, compatActive)
            }
        }
    }

    private fun activeCompatCount(ctx: Context): Int =
        listOf(
            CompatibilityPrefs.plainFallback(ctx),
            CompatibilityPrefs.audioBaseline(ctx),
            CompatibilityPrefs.audioForcePcm(ctx),
            CompatibilityPrefs.audioRebuildAfterBorrow(ctx),
            CompatibilityPrefs.returnToCarScreenTeardown(ctx),
            CompatibilityPrefs.cheryDisableBluetooth(ctx),
            CompatibilityPrefs.transcodeOnGeometryMismatch(ctx),
            CompatibilityPrefs.screenReturnStrategy(ctx) != ScreenReturnStrategy.OFF,
            DisplayPrefs.hidRawLog(ctx),
            CompatibilityPrefs.experimentalWiredUsb(ctx),
            CompatibilityPrefs.temporaryWifiJoin(ctx),
            CompatibilityPrefs.experimentalNoSessionWakeLock(ctx),
            CompatibilityPrefs.socketLeaseExperiment(ctx),
            CompatibilityPrefs.carwithEntryRetryExperiment(ctx),
        ).count { it }

    private fun bindSwitchRow(
        row: View,
        toggle: SwitchCompat,
        initial: Boolean,
        onChange: (Boolean) -> Unit,
    ) {
        toggle.isChecked = initial
        row.setOnClickListener {
            val next = !toggle.isChecked
            toggle.isChecked = next
            row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onChange(next)
        }
    }
}
