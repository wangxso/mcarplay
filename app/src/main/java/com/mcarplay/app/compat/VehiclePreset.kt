package com.mcarplay.app.compat

import android.content.Context

/**
 * 主页手动选择的车型适配。[AUTO] 按车机自报信号自动判定；其余在自动结果之上叠加该车型已登记的适配开关，
 * 供自动判定认不出（固件号未登记、型号字段缺失）的车机使用。选项只对应仓库里已有的策略，
 * 不代表该车型已被实车验证，见 docs/CARWITH-ENTRY-FINDINGS.md。
 * 手动选择 [GENERIC] 会关闭按当前连接行为触发的主屏接管策略。
 *
 * [MERCEDES_MB_E] 是 issue #62（`MB_E-P-4 / 480.7.4`）的**实验开关**：保持 `displays[0]` 车机几何；
 * issue #127 起 `DISABLE_RESOLUTION_OPTION=1` 已是所有接收端在取得合法 displays[0] 几何时的自动策略，
 * 本预设保留显式置位，不代表该车型已验证。
 */
enum class VehiclePreset {
    AUTO,
    GENERIC,
    CHERY,
    VOLKSWAGEN,
    WINPLAY,
    DIPLAY,
    CLASSIC_MIB3,

    /** 2023 款传祺 GS3 影速：iAP2 先探测再发 SYN（窗口 0x7F），手动实验。 */
    TRUMPCHI_GS3_IAP2_WINDOW,

    /**
     * 奔驰 MB_E-P / 2025 GLC（issue #62，AirPlay 480.7.4）：**实验选项，尚无成功实车验证**。
     *
     * 保持 `displays[0]` 的车机几何，并显式打开
     * [ReceiverCompatibility.Policy.preferVehicleResolution]（CarWith `DISABLE_RESOLUTION_OPTION=1`）；
     * 不再使用 `displayPanels` 的 1728 高假设。该协商自 issue #127 起已是通用自动策略，
     * 预设保留显式置位，并启用 H.264 主屏协商与资源归还后的主屏重建。
     */
    MERCEDES_MB_E,

    /** 允许对选定的 iDrive 8 车机在手动连接时询问是否调整 SDP 槽位。 */
    BMW_IDRIVE_8,

    /**
     * 2024 款丰田锋兰达：车机 CarPlay 热点 `Smartphone_connect_*` 为 WPA2/WPA3 过渡 AP，
     * 且 iAP2 `0x5703` 仍报 security=2。首次入网强制按 WPA3-SAE 加入，避免 WPA2 关联被
     * 车机以 `statusCode=31` 拒绝；不涉及 CarWith 强停。仅在手动选择本预设时生效。
     */
    FENGLANDA_2024,
    ;

    companion object {
        fun parse(name: String?): VehiclePreset = entries.firstOrNull { it.name == name } ?: AUTO
    }
}

/** 当前生效的手动车型（进程内；启动时从 [CompatibilityPrefs] 载入，设置变更时同步）。 */
object VehiclePresetRuntime {
    @Volatile
    var current: VehiclePreset = VehiclePreset.AUTO

    fun load(context: Context) {
        current = CompatibilityPrefs.vehiclePreset(context)
    }

    fun set(
        context: Context,
        preset: VehiclePreset,
    ) {
        CompatibilityPrefs.setVehiclePreset(context, preset)
        current = preset
    }
}
