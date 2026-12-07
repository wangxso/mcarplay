package com.mcarplay.app.settings

import android.content.Intent
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.mcarplay.app.R
import com.mcarplay.app.SessionController
import com.mcarplay.app.bt.BtEnhancementPrefs
import com.mcarplay.app.bt.BtPeerQuirkMemory
import com.mcarplay.app.bt.BtRootEnhancements
import com.mcarplay.app.bt.BtStormGuard
import com.mcarplay.app.bt.CompanionPresenceHelper
import com.mcarplay.app.bt.TargetDevicePrefs
import com.mcarplay.app.shizuku.ShizukuGate
import com.mcarplay.app.ui.kit.UiButtonKind
import com.mcarplay.app.ui.kit.UiDialog
import com.mcarplay.app.util.Bg
import com.mcarplay.app.util.DebugFileLog

/**
 * 「蓝牙连接增强（L7）」三档分层设置面板：
 * 等级 1（标准应用层）→ 等级 2（Shizuku 增强层）→ 等级 3（Root 实验层）。
 */
class BtEnhancementPanelFragment : SettingsPanelFragment() {
    private var rootProbedOnce = false
    private var chipShizuku: TextView? = null
    private var chipRoot: TextView? = null
    private var bannerShizuku: View? = null
    private var btnShizukuAction: TextView? = null
    private var bannerRootUnavailable: View? = null
    private var tvLearnedPeers: TextView? = null
    private var rowStormBlocked: View? = null
    private var tvStormBlocked: TextView? = null
    private var tvCompanionStatus: TextView? = null
    private var dynamicStatusRequest = 0

    private var switchEnhancedRecognition: SwitchCompat? = null
    private var switchStormDenyList: SwitchCompat? = null
    private var switchCoexGuard: SwitchCompat? = null
    private var switchBleDiscovery: SwitchCompat? = null
    private var switchCompanionPresence: SwitchCompat? = null
    private var switchShizukuPolicy: SwitchCompat? = null
    private var switchRootPolicy: SwitchCompat? = null
    private var switchRootBleScan: SwitchCompat? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_panel_bt_enhancement, container, false)

    override fun onResume() {
        super.onResume()
        refreshDynamicStatus()
        if (!rootProbedOnce) {
            rootProbedOnce = true
            probeRootAsync(force = false)
        }
    }

    override fun onViewCreated(view: View) {
        val ctx = requireContext()

        chipShizuku = view.findViewById(R.id.chipShizukuStatus)
        chipRoot = view.findViewById(R.id.chipRootStatus)
        bannerShizuku = view.findViewById(R.id.bannerShizuku)
        btnShizukuAction = view.findViewById(R.id.btnShizukuAction)
        bannerRootUnavailable = view.findViewById(R.id.bannerRootUnavailable)
        tvLearnedPeers = view.findViewById(R.id.tvLearnedPeers)
        rowStormBlocked = view.findViewById(R.id.rowStormBlocked)
        tvStormBlocked = view.findViewById(R.id.tvStormBlocked)
        tvCompanionStatus = view.findViewById(R.id.tvCompanionStatus)

        switchEnhancedRecognition = view.findViewById(R.id.switchEnhancedRecognition)
        switchStormDenyList = view.findViewById(R.id.switchStormDenyList)
        switchCoexGuard = view.findViewById(R.id.switchCoexGuard)
        switchBleDiscovery = view.findViewById(R.id.switchBleDiscovery)
        switchCompanionPresence = view.findViewById(R.id.switchCompanionPresence)
        switchShizukuPolicy = view.findViewById(R.id.switchShizukuPolicy)
        switchRootPolicy = view.findViewById(R.id.switchRootPolicy)
        switchRootBleScan = view.findViewById(R.id.switchRootBleScan)

        chipShizuku?.setOnClickListener { handleShizukuAction() }
        btnShizukuAction?.setOnClickListener { handleShizukuAction() }
        chipRoot?.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            probeRootAsync(force = true)
        }

        // 恢复全部默认
        view.findViewById<View>(R.id.btnResetBtL7).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BtEnhancementPrefs.resetAll(ctx)
            BtStormGuard.clearAll()
            SessionController.onBtEnhancementsReset()
            val targetAddr = TargetDevicePrefs.get(ctx)?.address
            Bg.run("bt-l7-reset-companion") {
                CompanionPresenceHelper.syncObservation(ctx, targetAddr, enabled = false) {
                    DebugFileLog.append(ctx, it)
                }
            }
            syncAllSwitchesFromPrefs()
            refreshDynamicStatus()
            hostToast(getString(R.string.bt_l7_reset_done))
        }

        // 等级 1：标准层
        bindSwitch(
            row = view.findViewById(R.id.rowEnhancedRecognition),
            toggle = switchEnhancedRecognition!!,
            labelRes = R.string.bt_l7_enhanced_rec_title,
            get = { BtEnhancementPrefs.enhancedRecognition(ctx) },
            set = { BtEnhancementPrefs.setEnhancedRecognition(ctx, it) },
        )
        view.findViewById<View>(R.id.btnClearLearned).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BtPeerQuirkMemory.clearAll(ctx)
            refreshDynamicStatus()
            hostToast(getString(R.string.bt_l7_cleared_learned))
        }

        bindSwitch(
            row = view.findViewById(R.id.rowStormDenyList),
            toggle = switchStormDenyList!!,
            labelRes = R.string.bt_l7_storm_title,
            get = { BtEnhancementPrefs.unifiedStormDenyList(ctx) },
            set = { BtEnhancementPrefs.setUnifiedStormDenyList(ctx, it) },
        )
        view.findViewById<View>(R.id.btnClearStorm).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            BtStormGuard.clearAll()
            refreshDynamicStatus()
            hostToast(getString(R.string.bt_l7_storm_cleared))
        }

        bindSwitch(
            row = view.findViewById(R.id.rowCoexGuard),
            toggle = switchCoexGuard!!,
            labelRes = R.string.bt_l7_coex_title,
            get = { BtEnhancementPrefs.btWifiCoexGuard(ctx) },
            set = { BtEnhancementPrefs.setBtWifiCoexGuard(ctx, it) },
        )
        bindSwitch(
            row = view.findViewById(R.id.rowBleDiscovery),
            toggle = switchBleDiscovery!!,
            labelRes = R.string.bt_l7_ble_title,
            get = { BtEnhancementPrefs.bleCarPlayDiscovery(ctx) },
            set = { BtEnhancementPrefs.setBleCarPlayDiscovery(ctx, it) },
        )
        bindSwitch(
            row = view.findViewById(R.id.rowCompanionPresence),
            toggle = switchCompanionPresence!!,
            labelRes = R.string.bt_l7_cdm_title,
            get = { BtEnhancementPrefs.companionPresence(ctx) },
            set = { enabled ->
                BtEnhancementPrefs.setCompanionPresence(ctx, enabled)
                val targetAddr = TargetDevicePrefs.get(ctx)?.address
                Bg.run("bt-cdm-sync") {
                    CompanionPresenceHelper.syncObservation(ctx, targetAddr, enabled) {
                        DebugFileLog.append(ctx, it)
                    }
                }
            },
        )

        // 等级 2：Shizuku 层
        bindSwitch(
            row = view.findViewById(R.id.rowShizukuPolicy),
            toggle = switchShizukuPolicy!!,
            labelRes = R.string.bt_l7_shizuku_policy_title,
            get = { BtEnhancementPrefs.shizukuProfilePolicySuppression(ctx) },
            set = { BtEnhancementPrefs.setShizukuProfilePolicySuppression(ctx, it) },
        )
        // 等级 3：Root 实验层（开启前弹出确认框）
        bindRootSwitch(
            row = view.findViewById(R.id.rowRootPolicy),
            toggle = switchRootPolicy!!,
            labelRes = R.string.bt_l7_root_policy_title,
            get = { BtEnhancementPrefs.rootProfilePolicyFallback(ctx) },
            set = { BtEnhancementPrefs.setRootProfilePolicyFallback(ctx, it) },
        )
        bindRootSwitch(
            row = view.findViewById(R.id.rowRootBleScan),
            toggle = switchRootBleScan!!,
            labelRes = R.string.bt_l7_root_ble_title,
            get = { BtEnhancementPrefs.rootBleScanThrottle(ctx) },
            set = { BtEnhancementPrefs.setRootBleScanThrottle(ctx, it) },
        )

        // 采集脱敏蓝牙栈诊断快照
        view.findViewById<View>(R.id.rowRootDiagnostics).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            hostToast(getString(R.string.bt_l7_root_diag_running))
            Bg.run("bt-root-diag") {
                val snap = BtRootEnhancements.captureRedactedBtDiagnostics(ctx) { DebugFileLog.append(ctx, it) }
                val act = activity ?: return@run
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    UiDialog.show(
                        activity = act,
                        title = getString(R.string.bt_l7_root_diag_result_title),
                        message = snap.summary,
                        actions =
                            listOf(
                                UiDialog.Action(
                                    label = getString(android.R.string.ok),
                                    kind = UiButtonKind.PRIMARY,
                                    onClick = {},
                                ),
                            ),
                    )
                }
            }
        }

        syncAllSwitchesFromPrefs()
        refreshDynamicStatus()
    }

    private fun syncAllSwitchesFromPrefs() {
        val ctx = context ?: return
        val snap = BtEnhancementPrefs.snapshot(ctx)
        switchEnhancedRecognition?.isChecked = snap.enhancedRecognition
        switchStormDenyList?.isChecked = snap.unifiedStormDenyList
        switchCoexGuard?.isChecked = snap.btWifiCoexGuard
        switchBleDiscovery?.isChecked = snap.bleCarPlayDiscovery
        switchCompanionPresence?.isChecked = snap.companionPresence
        switchShizukuPolicy?.isChecked = snap.shizukuProfilePolicySuppression
        switchRootPolicy?.isChecked = snap.rootProfilePolicyFallback
        switchRootBleScan?.isChecked = snap.rootBleScanThrottle
    }

    private fun refreshDynamicStatus() {
        val ctx = context ?: return
        val shizukuState = ShizukuGate.state(ctx)
        chipShizuku?.apply {
            when (shizukuState) {
                ShizukuGate.State.READY -> {
                    setBackgroundResource(R.drawable.bg_badge_ok)
                    setTextColor(ctx.getColor(R.color.ui_ok_text))
                    setText(R.string.bt_l7_chip_shizuku_ready)
                }
                ShizukuGate.State.UNAUTHORIZED -> {
                    setBackgroundResource(R.drawable.bg_badge_warn)
                    setTextColor(ctx.getColor(R.color.ui_warn_text))
                    setText(R.string.bt_l7_chip_shizuku_unauth)
                }
                ShizukuGate.State.NOT_RUNNING -> {
                    setBackgroundResource(R.drawable.bg_chip)
                    setTextColor(ctx.getColor(R.color.ui_text_secondary))
                    setText(R.string.bt_l7_chip_shizuku_off)
                }
                ShizukuGate.State.NOT_INSTALLED -> {
                    setBackgroundResource(R.drawable.bg_chip)
                    setTextColor(ctx.getColor(R.color.ui_text_secondary))
                    setText(R.string.bt_l7_chip_shizuku_none)
                }
            }
        }

        bannerShizuku?.visibility = if (shizukuState == ShizukuGate.State.READY) View.GONE else View.VISIBLE
        btnShizukuAction?.setText(
            if (shizukuState == ShizukuGate.State.UNAUTHORIZED) {
                R.string.bt_l7_shizuku_action_auth
            } else {
                R.string.bt_l7_shizuku_action_open
            },
        )

        renderRootStatus(BtRootEnhancements.cachedRootStatus())

        val blockedCount = BtStormGuard.activeBlockedCount()
        rowStormBlocked?.visibility = if (blockedCount > 0) View.VISIBLE else View.GONE
        if (blockedCount > 0) {
            tvStormBlocked?.text = getString(R.string.bt_l7_storm_clear_row, blockedCount)
        }

        refreshLearnedAndCompanionAsync(ctx)
    }

    private fun refreshLearnedAndCompanionAsync(ctx: android.content.Context) {
        val act = activity ?: return
        val request = ++dynamicStatusRequest
        val appContext = ctx.applicationContext
        Bg.run("bt-l7-status") {
            val peerCount = BtPeerQuirkMemory.peerCount(appContext)
            val targetAddr = TargetDevicePrefs.get(appContext)?.address
            val companionStatus =
                when {
                    !CompanionPresenceHelper.isSupported(appContext) -> R.string.bt_l7_cdm_status_unsupported
                    targetAddr.isNullOrBlank() -> R.string.bt_l7_cdm_status_no_target
                    targetAddr.uppercase(java.util.Locale.ROOT) !in CompanionPresenceHelper.associatedAddresses(appContext) ->
                        R.string.bt_l7_cdm_status_unassociated
                    else -> R.string.bt_l7_cdm_status_ready
                }
            act.runOnUiThread {
                if (!isAdded || request != dynamicStatusRequest) return@runOnUiThread
                tvLearnedPeers?.text = getString(R.string.bt_l7_learned_summary, peerCount)
                tvCompanionStatus?.setText(companionStatus)
            }
        }
    }

    private fun renderRootStatus(status: BtRootEnhancements.RootStatus) {
        val ctx = context ?: return
        chipRoot?.apply {
            when (status) {
                BtRootEnhancements.RootStatus.AVAILABLE -> {
                    setBackgroundResource(R.drawable.bg_badge_ok)
                    setTextColor(ctx.getColor(R.color.ui_ok_text))
                    setText(R.string.bt_l7_chip_root_ready)
                }
                BtRootEnhancements.RootStatus.UNAVAILABLE -> {
                    setBackgroundResource(R.drawable.bg_badge_warn)
                    setTextColor(ctx.getColor(R.color.ui_warn_text))
                    setText(R.string.bt_l7_chip_root_none)
                }
                BtRootEnhancements.RootStatus.UNKNOWN -> {
                    setBackgroundResource(R.drawable.bg_chip)
                    setTextColor(ctx.getColor(R.color.ui_text_secondary))
                    setText(R.string.bt_l7_chip_root_probing)
                }
            }
        }
        val rootAvailable = status == BtRootEnhancements.RootStatus.AVAILABLE
        bannerRootUnavailable?.visibility = if (status == BtRootEnhancements.RootStatus.UNAVAILABLE) View.VISIBLE else View.GONE
        switchRootPolicy?.isEnabled = rootAvailable
        switchRootBleScan?.isEnabled = rootAvailable
    }

    private fun probeRootAsync(force: Boolean) {
        if (force) renderRootStatus(BtRootEnhancements.RootStatus.UNKNOWN)
        Bg.run("bt-root-probe") {
            val status = BtRootEnhancements.probeRoot(forceRefresh = force)
            val act = activity ?: return@run
            act.runOnUiThread {
                if (isAdded) renderRootStatus(status)
            }
        }
    }

    private fun handleShizukuAction() {
        val ctx = context ?: return
        when (ShizukuGate.state(ctx)) {
            ShizukuGate.State.UNAUTHORIZED -> ShizukuGate.requestPermission()
            ShizukuGate.State.NOT_RUNNING -> {
                val launch = ctx.packageManager.getLaunchIntentForPackage(ShizukuGate.PACKAGE_NAME)
                if (launch != null) {
                    runCatching { startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
            }
            ShizukuGate.State.NOT_INSTALLED -> hostToast(getString(R.string.bt_l7_chip_shizuku_none))
            ShizukuGate.State.READY -> hostToast(getString(R.string.bt_l7_chip_shizuku_ready))
        }
    }

    private fun bindSwitch(
        row: View,
        toggle: SwitchCompat,
        labelRes: Int,
        get: () -> Boolean,
        set: (Boolean) -> Unit,
    ) {
        toggle.isChecked = get()
        row.setOnClickListener {
            val next = !toggle.isChecked
            toggle.isChecked = next
            row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            set(next)
            val label = getString(labelRes)
            hostToast(getString(if (next) R.string.bt_l7_saved_on else R.string.bt_l7_saved_off, label))
        }
    }

    private fun bindRootSwitch(
        row: View,
        toggle: SwitchCompat,
        labelRes: Int,
        get: () -> Boolean,
        set: (Boolean) -> Unit,
    ) {
        toggle.isChecked = get()
        row.setOnClickListener {
            val rootOk = BtRootEnhancements.cachedRootStatus() == BtRootEnhancements.RootStatus.AVAILABLE
            if (!rootOk && !toggle.isChecked) {
                hostToast(getString(R.string.bt_l7_chip_root_none))
                return@setOnClickListener
            }
            if (toggle.isChecked) {
                toggle.isChecked = false
                row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                set(false)
                hostToast(getString(R.string.bt_l7_saved_off, getString(labelRes)))
                return@setOnClickListener
            }
            val act = activity ?: return@setOnClickListener
            UiDialog.show(
                activity = act,
                title = getString(R.string.bt_l7_root_confirm_title),
                message = getString(R.string.bt_l7_root_confirm_body),
                actions =
                    listOf(
                        UiDialog.Action(
                            label = getString(R.string.bt_l7_root_confirm_cancel),
                            kind = UiButtonKind.SECONDARY,
                            onClick = {},
                        ),
                        UiDialog.Action(
                            label = getString(R.string.bt_l7_root_confirm_enable),
                            kind = UiButtonKind.PRIMARY,
                            onClick = {
                                toggle.isChecked = true
                                row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                set(true)
                                hostToast(getString(R.string.bt_l7_saved_on, getString(labelRes)))
                            },
                        ),
                    ),
            )
        }
    }
}
