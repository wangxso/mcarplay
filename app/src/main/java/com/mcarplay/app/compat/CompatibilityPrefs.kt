package com.mcarplay.app.compat

import android.content.Context
import java.util.concurrent.atomic.AtomicLong

/**
 * 兼容兜底开关（均默认关）。打开后恢复统一兼容策略之前的宽松行为，供个别车机
 * 尝试；它们没有实车证据，不是推荐设置，用户指南见 README「兼容兜底开关」。
 */
object CompatibilityPrefs {
    private const val PREFS = "settings"
    private const val KEY_PLAIN_FALLBACK = "compat_plain_fallback"
    private const val KEY_VEHICLE_PRESET = "compat_vehicle_preset"
    private const val KEY_AUDIO_BASELINE = "compat_audio_baseline"
    private const val KEY_AUDIO_FORCE_PCM = "compat_audio_force_pcm"
    private const val KEY_AUDIO_REBUILD_AFTER_BORROW = "compat_audio_rebuild_after_borrow"
    private const val KEY_RETURN_TO_CAR_SCREEN_TEARDOWN = "compat_return_to_car_screen_teardown"

    // 历史持久化键：中性化只改 Kotlin API，不改字符串，老安装的选择继续生效。
    private const val KEY_SCREEN_RETURN = "compat_passat_return_strategy"
    private const val KEY_CHERY_DISABLE_BLUETOOTH = "compat_chery_disable_bluetooth"
    private const val KEY_TRANSCODE_ON_GEOMETRY_MISMATCH = "compat_transcode_geometry_mismatch"

    private const val KEY_EXPERIMENTAL_WIRED_USB = "compat_experimental_wired_usb"
    private const val KEY_ENDPOINT_CANDIDATE_RACE = "compat_endpoint_candidate_race"
    private const val KEY_CREDENTIAL_IDENTITY = "compat_credential_identity"
    private const val KEY_STREAM_GEOMETRY_EXPERIMENT = "compat_stream_geometry_experiment"
    private const val KEY_SOCKET_LEASE = "compat_socket_lease"
    private const val KEY_CARWITH_ENTRY_RETRY = "compat_carwith_entry_retry"
    private const val KEY_TEMPORARY_WIFI_JOIN = "compat_temporary_wifi_join"
    private const val KEY_EXPERIMENTAL_NO_SESSION_WAKE_LOCK = "compat_no_session_wake_lock"

    const val EXPERIMENTAL_WIRED_USB_DEFAULT = false
    const val ENDPOINT_CANDIDATE_RACE_DEFAULT = false
    const val PLAIN_FALLBACK_DEFAULT = false
    const val AUDIO_BASELINE_DEFAULT = false
    const val AUDIO_FORCE_PCM_DEFAULT = false
    const val AUDIO_REBUILD_AFTER_BORROW_DEFAULT = false
    const val RETURN_TO_CAR_SCREEN_TEARDOWN_DEFAULT = false
    const val CHERY_DISABLE_BLUETOOTH_DEFAULT = false
    const val TRANSCODE_ON_GEOMETRY_MISMATCH_DEFAULT = false
    const val CREDENTIAL_IDENTITY_DEFAULT = false
    const val STREAM_GEOMETRY_EXPERIMENT_DEFAULT = false
    const val SOCKET_LEASE_DEFAULT = false
    const val CARWITH_ENTRY_RETRY_DEFAULT = false
    const val TEMPORARY_WIFI_JOIN_DEFAULT = false
    const val EXPERIMENTAL_NO_SESSION_WAKE_LOCK_DEFAULT = false

    /** 进程内缓存，供 [ReceiverCompatibility.resolve] 在无 Context 调用处读取；启动与设置变更时同步。 */
    @Volatile
    var cheryDisableBluetoothRuntime: Boolean = CHERY_DISABLE_BLUETOOTH_DEFAULT
        private set

    /** 进程内缓存，供 [ReceiverCompatibility.resolve] 读取「尺寸不符即转码」实验开关。 */
    @Volatile
    var transcodeOnGeometryMismatchRuntime: Boolean = TRANSCODE_ON_GEOMETRY_MISMATCH_DEFAULT
        private set

    /**
     * 进程内缓存，供 [ReceiverCompatibility.resolve] 读取「CarWith 返回车机后拆主屏流」实验开关。
     *
     * 开启后只在用户主动返回车机（CarLife `0x10021`）让出主屏时，暂停并 `TEARDOWN type=110`
     * 主屏流、保留控制/事件/音频与 CarWith 会话；重进 `requestUI` 或合法归还主屏时重建主屏流。
     * 关闭时保持现行「仅暂停帧门控、不拆流」基线。
     */
    @Volatile
    var returnToCarScreenTeardownRuntime: Boolean = RETURN_TO_CAR_SCREEN_TEARDOWN_DEFAULT
        private set

    /**
     * 进程内缓存：C4-3 同一流几何实验（默认关）。
     *
     * 开启后，同一份生效几何同时驱动屏幕协商和 HID 逆映射；关闭时两者一起回到现行基线。
     * 按接收端连接生效，开关变化在下次策略冻结/重连时整体切换，避免画面与触控短暂使用不同坐标系。
     */
    @Volatile
    var streamGeometryExperimentRuntime: Boolean = STREAM_GEOMETRY_EXPERIMENT_DEFAULT
        private set

    /**
     * 进程内缓存：实验（默认关）手机流量优先模式下经 Shizuku 临时静默加入车机热点。
     *
     * 开启且 Shizuku 就绪时，只对 `PHONE` 模式尝试创建 `allowAutojoin=false` 的隐藏临时配置，
     * 会话末按精确 netId 清理；关闭时行为完全保持原手机流量优先流程。
     */
    @Volatile
    var temporaryWifiJoinRuntime: Boolean = TEMPORARY_WIFI_JOIN_DEFAULT
        private set

    /**
     * 进程内缓存：按车机绑定/凭据摘要识别同名热点轮换（C2-3 实验）。
     *
     * 默认关；关闭时凭据缓存与入网交接保持原 SSID-only 行为。测试可直接写入内部 setter。
     */
    @Volatile
    var credentialIdentityRuntime: Boolean = CREDENTIAL_IDENTITY_DEFAULT
        internal set(value) {
            field = value
            credentialIdentityRevisionAtomic.incrementAndGet()
        }

    private val credentialIdentityRevisionAtomic = AtomicLong(0L)

    /** 单调递增的运行时开关版本；供进程内组件在关闭/开启切换时丢弃旧历史。 */
    internal val credentialIdentityRevision: Long
        get() = credentialIdentityRevisionAtomic.get()

    fun loadRuntime(context: Context) {
        cheryDisableBluetoothRuntime = cheryDisableBluetooth(context)
        transcodeOnGeometryMismatchRuntime = transcodeOnGeometryMismatch(context)
        returnToCarScreenTeardownRuntime = returnToCarScreenTeardown(context)
        credentialIdentityRuntime = credentialIdentity(context)
        streamGeometryExperimentRuntime = streamGeometryExperiment(context)
        temporaryWifiJoinRuntime = temporaryWifiJoin(context)
    }

    /** 实验：USB 有线连接入口（需 root，默认关闭）。 */
    fun experimentalWiredUsb(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_EXPERIMENTAL_WIRED_USB, EXPERIMENTAL_WIRED_USB_DEFAULT)

    fun setExperimentalWiredUsb(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_EXPERIMENTAL_WIRED_USB, enabled)
            .apply()
    }

    /**
     * 实验（默认关）：同一车机的 IPv4/IPv6/mDNS 候选在有限预算内并行探测，
     * 只有 `/info` 身份与当前 Wi-Fi 绑定都核对通过的通道才能胜出。
     *
     * 关闭时保持既有单路径解析与连接顺序；开启后失败仍回退到原单路径候选。
     * 只有 mDNS `deviceid` 来源允许硬身份排除，0x4301 参数 3 仅作连接提示。
     * 该路径尚需目标车机的 L3 证据；回滚方式是保持或写回本开关为 `false`。
     */
    fun endpointCandidateRace(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENDPOINT_CANDIDATE_RACE, ENDPOINT_CANDIDATE_RACE_DEFAULT)

    fun setEndpointCandidateRace(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENDPOINT_CANDIDATE_RACE, enabled)
            .apply()
    }

    /**
     * 实验（默认关）：主会话的车机 Socket 使用本轮已核验 `Network` 的显式租约，
     * 并在绑定失败时记录 VPN/EPERM 诊断。关闭时保持进程级 `bindProcessToNetwork` 路径。
     *
     * 阶段 B 已接 `TimingServer`（timesync UDP）、`AudioSender`（主音频与同步包 UDP）与
     * `AirPlayClient` keepAlive UDP：开启后这些目标 Socket 绑定本轮已验证 `Network`，绑定失败
     * 只记一条稳定诊断并回退未绑定 Socket；控制/事件/侧信道与视频仍走既有路径。默认关闭时不创建
     * 租约、不记录新日志。回滚方式是保持或写回本开关为 `false`。
     */
    fun socketLeaseExperiment(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SOCKET_LEASE, SOCKET_LEASE_DEFAULT)

    fun setSocketLeaseExperiment(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SOCKET_LEASE, enabled)
            .apply()
    }

    /**
     * 实验（默认关）：锁屏/Doze 下推迟 CarWith 入口请求，解锁或退出 Doze 后由电源广播补发一次。
     *
     * 关闭时保持 #251 之前的一次性入口行为：第一次 7240 失败就立即请求入口，不注册电源广播，
     * 不产生 ENTRY_DEFERRED / ENTRY_RETRY / ENTRY_WAKE_UNAVAILABLE 诊断，`entryDeferred` 恒为 false。
     * 该路径尚无真机证据，因此默认关闭；回滚方式是保持或写回本开关为 `false`。
     */
    fun carwithEntryRetryExperiment(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_CARWITH_ENTRY_RETRY, CARWITH_ENTRY_RETRY_DEFAULT)

    fun setCarwithEntryRetryExperiment(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CARWITH_ENTRY_RETRY, enabled)
            .apply()
    }

    /**
     * 实验（默认关）：同名热点按车机绑定、安全类型、频道与凭据摘要重新识别网络身份，
     * 只清理本进程确认由 App 创建的过期 Wi-Fi 配置。
     */
    fun credentialIdentity(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CREDENTIAL_IDENTITY, CREDENTIAL_IDENTITY_DEFAULT)

    fun setCredentialIdentity(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CREDENTIAL_IDENTITY, enabled)
            .apply()
        credentialIdentityRuntime = enabled
    }

    /** 配对失败（非 403）但 RTSP 连上过时，再试一次 et=NONE 明文会话。 */
    fun plainFallback(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PLAIN_FALLBACK, PLAIN_FALLBACK_DEFAULT)

    fun setPlainFallback(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PLAIN_FALLBACK, enabled)
            .apply()
    }

    /** 主页手动选择的车型适配；默认 [VehiclePreset.AUTO]。 */
    fun vehiclePreset(context: Context): VehiclePreset =
        VehiclePreset.parse(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_VEHICLE_PRESET, null))

    fun setVehiclePreset(
        context: Context,
        preset: VehiclePreset,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VEHICLE_PRESET, preset.name)
            .apply()
    }

    /** 接收端没有可用的媒体音频声明时，仍按协议基线（PCM 48k）尝试出声。 */
    fun audioBaseline(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUDIO_BASELINE, AUDIO_BASELINE_DEFAULT)

    fun setAudioBaseline(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUDIO_BASELINE, enabled)
            .apply()
    }

    /**
     * 实验（默认关）：创建音频流时跳过 AAC-LC，只按 PCM（type=100，48k 优先）尝试。
     *
     * 用于 A/B 验证接收端 AAC 解码路径是否导致卡顿/爆音；用户显式开关，不按接收端身份分派。
     * 回滚方式是关闭本开关；关闭时候选顺序与默认行为不变。
     */
    fun audioForcePcm(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUDIO_FORCE_PCM, AUDIO_FORCE_PCM_DEFAULT)

    fun setAudioForcePcm(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUDIO_FORCE_PCM, enabled)
            .apply()
    }

    /**
     * 实验（默认关）：车机借用主音频（例如通话）并归还后，结束旧音频流并重新协商主音频 SETUP。
     *
     * 借用期间车机可能暂停消费，归还后旧流的 AAC 编码器/RTP 序号未必能继续出声；开启后
     * 只在发送端仍运行时重建新流（新 streamConnectionID、密钥、编码器、序号/时间戳与 marker）。
     * 用于 A/B 排查通话后车机无声；回滚方式是关闭本开关，关闭时归还主音频不改变现存音频流。
     */
    fun audioRebuildAfterBorrow(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUDIO_REBUILD_AFTER_BORROW, AUDIO_REBUILD_AFTER_BORROW_DEFAULT)

    fun setAudioRebuildAfterBorrow(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUDIO_REBUILD_AFTER_BORROW, enabled)
            .apply()
    }

    /** 回屏策略（原帕萨特「回主界面再进」实验）；默认关，只有手动选择大众时由兼容层读取。 */
    fun screenReturnStrategy(context: Context): ScreenReturnStrategy =
        ScreenReturnStrategy.fromKey(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SCREEN_RETURN, null))

    fun setScreenReturnStrategy(
        context: Context,
        strategy: ScreenReturnStrategy,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SCREEN_RETURN, strategy.key)
            .apply()
    }

    /**
     * 奇瑞车机在 SETUP 后发送 `disableBluetooth`（请车机关掉自身蓝牙，iPhone 同款）。
     * 默认关：艾瑞泽 8 直接熄火下车时车机可能未及 `setBtEnable`，下次上车蓝牙会保持关闭。
     */
    fun cheryDisableBluetooth(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CHERY_DISABLE_BLUETOOTH, CHERY_DISABLE_BLUETOOTH_DEFAULT)

    fun setCheryDisableBluetooth(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CHERY_DISABLE_BLUETOOTH, enabled)
            .apply()
        cheryDisableBluetoothRuntime = enabled
    }

    /**
     * 实验开关（默认关）：当已取得车机合法主屏几何但 CarWith 实际 SPS 尺寸仍与流尺寸不符时，
     * 不等待车机 `forceKeyFrame` 风暴，直接切换手机端转码（下次连接起效）。
     */
    fun transcodeOnGeometryMismatch(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_TRANSCODE_ON_GEOMETRY_MISMATCH, TRANSCODE_ON_GEOMETRY_MISMATCH_DEFAULT)

    fun setTranscodeOnGeometryMismatch(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TRANSCODE_ON_GEOMETRY_MISMATCH, enabled)
            .apply()
        transcodeOnGeometryMismatchRuntime = enabled
    }

    /**
     * 实验开关（默认关，issue #332）：CarWith 用户主动「返回车机」（CarLife `0x10021`）让出主屏后，
     * 按 iOS 26 MediaExperience 行为暂停并 `TEARDOWN type=110` 主屏流，保留控制/事件/音频与 CarWith 会话；
     * 重进 `requestUI` 或车机合法归还主屏时重新 `SETUP/RECORD` 主屏流并等待新 IDR。
     *
     * 仅由用户主动返回车机产生的让出事实触发；车机 `changeModes` 的 TAKE/BORROW 借屏保持原路径。
     * 关闭时保持现行行为：只暂停帧门控、不关闭屏幕流。回滚方式是保持或写回本开关为 `false` 后重连。
     */
    fun returnToCarScreenTeardown(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_RETURN_TO_CAR_SCREEN_TEARDOWN, RETURN_TO_CAR_SCREEN_TEARDOWN_DEFAULT)

    fun setReturnToCarScreenTeardown(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_RETURN_TO_CAR_SCREEN_TEARDOWN, enabled)
            .apply()
        returnToCarScreenTeardownRuntime = enabled
    }

    /**
     * 实验开关（默认关，C4-3）：同一份生效显示几何同时驱动屏幕协商与 HID 逻辑坐标逆映射。
     *
     * 只有本轮 `/info` 给出可用的 `displays[0]` 几何、且视频表面无 `displayPanels` 冲突时才生效；
     * 无有效元数据时两侧都保持现行几何。回滚方式是关闭本开关（画面和触控成对回到基线），
     * 不需要同时改两个独立设置。
     *
     * 生效时机：`ReceiverCompatibility.resolve` 在策略冻结时读取本值；开关变化在下次策略冻结
     * （新连接/重连）时整体切换，避免同一连接内画面与触控短暂使用不同坐标系。C4-5 会把逐接收端
     * 启用接到设置界面；在那之前本开关没有生产 UI 调用点，调试构建可用 ADB 写入：
     *
     * ```
     * adb shell am force-stop com.mcarplay.app
     * adb shell run-as com.mcarplay.app cat shared_prefs/settings.xml   # 确认文件存在
     * adb shell run-as com.mcarplay.app sh -c \
     *   'sed -i "/compat_stream_geometry_experiment/d" shared_prefs/settings.xml'
     * adb shell run-as com.mcarplay.app sh -c \
     *   'sed -i "s#</map>#    <boolean name=\"compat_stream_geometry_experiment\" value=\"true\" />\n</map>#" shared_prefs/settings.xml'
     * ```
     *
     * 然后重新启动 App 并重连；关闭时把 `true` 改为 `false`（或删掉该行）并按同样步骤重启。
     */
    fun streamGeometryExperiment(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_STREAM_GEOMETRY_EXPERIMENT, STREAM_GEOMETRY_EXPERIMENT_DEFAULT)

    fun setStreamGeometryExperiment(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_STREAM_GEOMETRY_EXPERIMENT, enabled)
            .apply()
        streamGeometryExperimentRuntime = enabled
    }

    /**
     * 实验（默认关）：手机流量优先模式下，Shizuku 就绪时经 shell 身份临时创建
     * `allowAutojoin=false` 的隐藏 Wi-Fi 配置并静默加入车机热点（0 弹窗），保持 4G/5G 为
     * 系统默认网络；只清理本应用创建且精确 netId 的配置，绝不删除用户已保存网络。
     * 关闭时行为保持原 `WifiNetworkSuggestion` → `WifiNetworkSpecifier` → 手动提示流程。
     */
    fun temporaryWifiJoin(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_TEMPORARY_WIFI_JOIN, TEMPORARY_WIFI_JOIN_DEFAULT)

    fun setTemporaryWifiJoin(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TEMPORARY_WIFI_JOIN, enabled)
            .apply()
        temporaryWifiJoinRuntime = enabled
    }

    /**
     * 实验（默认关，issue #301）：会话期间不申请 `CarPlayService` 的 CPU 唤醒锁，
     * 只保留前台服务通知与 Wi‑Fi 推流锁，由 CarWith 链路和网络唤醒 CPU。
     *
     * 关闭时保持既有基线（服务启动后持 `CarPlaySender:session` 唤醒锁）。
     * 小米 15 的本地测试（.82/.83）显示：5 分钟释放再续期仍会在连续熄屏约 21–24 分钟后被
     * `MiResMonitor:wakelock` 结束，而不持该锁连续熄屏 1 小时 10 分未断；但仍是单台手机单次
     * 结果且混入了 #309，需继续在多机型验证后再决定是否默认化。下次连接起效。
     */
    fun experimentalNoSessionWakeLock(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_EXPERIMENTAL_NO_SESSION_WAKE_LOCK, EXPERIMENTAL_NO_SESSION_WAKE_LOCK_DEFAULT)

    fun setExperimentalNoSessionWakeLock(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_EXPERIMENTAL_NO_SESSION_WAKE_LOCK, enabled)
            .apply()
    }
}
