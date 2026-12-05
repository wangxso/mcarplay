package com.mcarplay.app.iap2

import com.mcarplay.app.net.AirPlayFeatures

/**
 * **车机画像**：把散落的版本/能力信号收口成一份可解释的判定。
 *
 * 信号来自三处、到达时机不同：0x1D01 身份帧（蓝牙 bring-up 早期）、mDNS/`/info` 的
 * features 与 srcvers（端点解析期）、实车行为（挑战长度/拆链特征，走既有 Memory 学习）。
 * 每次有新信号到达都可重算——[classify] 是纯函数，同一输入恒同一输出。
 *
 * 两条铁律（HID 描述符教训的推广）：
 *  1. **按能力分支，不按版本号/品牌硬编码**——srcvers/features 只做先验提示，
 *     真正分派以能力清单（收/发清单、audioFormats、hidDescriptors）与实测行为为准；
 *  2. **判定必须可解释**——[describe] 把依据写进日志，判错时一眼能看出是哪条信号误导。
 */
object ReceiverProfile {
    /** 三时代（对照 catplay 分类，§9f）。UNKNOWN = 信号缺失，保持旧路径不激进。 */
    enum class Era { PRE_HOMEKIT, OPTIONAL_PAIRING, MODERN, UNKNOWN }

    /** WiFi 凭据交换协议代际（PR #10 的分派依据，收口进画像）。 */
    enum class WifiGen { LEGACY, NEW, UNKNOWN }

    /**
     * iAP2 虚拟链路代际（2026-10-23 判定，纯函数）。
     *
     * **2026-10-23 二次定谳：代际不再分派 marker 行为**——所有车机都必须完成链路
     * 协商（marker = 车机在等我们的会话表，1Hz 无限重发；不回应则链路到不了
     * NORMAL，RECORD 后 ~10s 被拆：0.1.9 实测 10.17s、0.1.17 车主实测 10.18s）。
     * 曾据此对 CLASSIC_MIB3 忽略 marker（0.1.16/0.1.17），其依据「0.1.9 忽略 marker
     * 时奥迪照常进入」被 0.1.9 自己的日志推翻；「协商挂起车机 UI」的真因是协商完成
     * 后缺 modesChanged 资源重申（AADisplay r17 时序）。判定保留用于日志与未来
     * 分派（如 MFi 挑战长度先验、隧道内消息差异）。
     *
     * 判据（全部来自协议自报，零品牌猜测之外的新依赖）：
     * DELPHI 制造 + AUDI 型号 + 稀疏清单（合计 <10 项，实测 2+5）→ CLASSIC_MIB3。
     * 三条同时命中才算——单条都可能误伤（清单稀疏的其它车机、非奥迪的 DELPHI 件）。
     * 其余一切（含未知车机）→ EVENT_LINK。
     */
    enum class LinkGeneration { CLASSIC_MIB3, EVENT_LINK }

    /**
     * 从 0x1D01 自报信号判定链路代际（见 [LinkGeneration] 文档）。
     * 信号不足（清单未提供/身份缺失）→ EVENT_LINK（0.1.13 前兼容行为）。
     */
    fun linkGenerationOf(signals: Signals): LinkGeneration {
        val manufacturer = signals.manufacturer?.lowercase().orEmpty()
        val model = signals.model?.lowercase().orEmpty()
        val listTotal = (signals.sendIds?.size ?: 0) + (signals.receiveIds?.size ?: 0)
        val listsSparse = signals.sendIds != null && signals.receiveIds != null && listTotal in 1..9
        val isDelphiAudi = manufacturer.contains("delphi") && model.contains("audi")
        return if (isDelphiAudi && listsSparse) {
            LinkGeneration.CLASSIC_MIB3
        } else {
            LinkGeneration.EVENT_LINK
        }
    }

    /** 画像输入：全字段可空——信号到多少算多少。 */
    data class Signals(
        val name: String? = null,
        val model: String? = null,
        val manufacturer: String? = null,
        /** AirPlay features 位图（mDNS TXT / /info）；null = 未取到。 */
        val features: Long? = null,
        /** AirPlay 栈版本（mDNS TXT srcvers / 0x4301 sourceVersion）。 */
        val srcvers: String? = null,
        /** 0x1D01 参数 6：车机声明「会发送」的消息号清单；null = 未提供。 */
        val sendIds: Set<Int>? = null,
        /** 0x1D01 参数 7：车机声明「可接收」的消息号清单；null = 未提供。 */
        val receiveIds: Set<Int>? = null,
        /** 0x1D01 参数 4；应用发行版本与协议自报固件版本可能不同。 */
        val firmwareVersion: String? = null,
        /** 0x1D01 的 EA 协议标识；用于确认软件接收端，不能只匹配蓝牙显示名。 */
        val externalAccessoryProtocols: Set<String> = emptySet(),
    )

    data class Profile(
        val era: Era,
        val wifiGen: WifiGen,
        /** 可读身份原文，仅用于日志 slug；实际 MFi 持久化键由 [describe] 单独注入。 */
        val identityKey: String,
        /** 判定依据（可解释性：每条结论对应的信号原文）。 */
        val reasons: List<String>,
    )

    fun classify(signals: Signals): Profile {
        val reasons = ArrayList<String>()
        val pairing = AirPlayFeatures.supportsPairing(signals.features)
        val era =
            when {
                pairing == null -> Era.UNKNOWN
                !pairing -> {
                    reasons += "features(${signals.features?.let { "0x${it.toString(16)}" } ?: "?"}) 无 bit38=HK_PAIRING_AND_ENCRYPT"
                    Era.PRE_HOMEKIT
                }

                else -> {
                    reasons += "features bit38=HK_PAIRING_AND_ENCRYPT 已声明"
                    Era.MODERN
                }
            }
        if (signals.srcvers != null) reasons += "srcvers=${signals.srcvers}"
        if (era != Era.PRE_HOMEKIT && signals.srcvers != null) {
            // 先验提示（不改变判定）：老版本号 + 未声明配对 → v280 可选配对档
            val v = signals.srcvers.toDoubleOrNull()?.let { (it * 100).toInt() } ?: 0
            if (v in 1..36599 && era == Era.UNKNOWN) reasons += "srcvers 提示 v280 可选配对档（仅先验）"
        }

        val wifiGen =
            when {
                signals.sendIds == null && signals.receiveIds == null -> {
                    reasons += "0x1D01 未提供收/发清单"
                    WifiGen.UNKNOWN
                }

                signals.sendIds?.contains(Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION) == true ||
                    signals.receiveIds?.contains(Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION) == true -> {
                    reasons += "清单声明 0x5703/0x5702（旧协议在场）"
                    WifiGen.LEGACY
                }

                (signals.sendIds?.size ?: 0) + (signals.receiveIds?.size ?: 0) >= 10 -> {
                    // 清单齐且相当完整仍无 0x5703/0x5702——BMW iD9 形态（两清单均 10+ 项）。
                    // 不能仅凭「未声明」判新：奥迪清单只列 CarPlay 生命周期消息（实测
                    // 发送清单 2 项/可收 5 项，均无 0x57xx），但旧协议工作正常——
                    // 稀疏清单不算数，保守 UNKNOWN 走旧协议（0x5703 有超时兜底）
                    //
                    // 反例（issue #69，2026-11-15）：曾建议在稀疏分支之前加一条
                    // 「收 0x4300 + 发 0x4301 + 无 0x57xx → NEW」，依据是上汽 AH4EM
                    // 的 2+2 清单。**未采纳**：本仓库记录的奥迪 MMI 3315 识别帧是
                    // 收 {0x4e0c,0x4e09,0x4300,0xea00,0xea01}、发 {0x4301,0xea03}，
                    // 在 0x430x 维度上与之同形，而跳过 0x5702 会让奥迪不启动 AirPlay
                    // 服务（2026-10-22 真车：45 次 ECONNREFUSED）。两者只能靠 EA 与
                    // 旧协议声明区分，因此该时序差异改在 [Iap2SenderSession] 里按
                    // 能力门控处理，画像判定保持不变。
                    reasons += "清单完整（${(signals.sendIds?.size ?: 0) + (signals.receiveIds?.size ?: 0)} 项）仍无 0x5703/0x5702——AP 信息由 0x4301 提供"
                    WifiGen.NEW
                }

                (signals.sendIds != null || signals.receiveIds != null) -> {
                    reasons += "清单稀疏且未声明 0x5703/0x5702——不构成「新协议」证据，保守按旧协议（超时兜底）"
                    WifiGen.UNKNOWN
                }
                else -> WifiGen.UNKNOWN
            }
        return Profile(era, wifiGen, identityKeyOf(signals), reasons)
    }

    /** 稳定的车机身份原文（name+model+manufacturer）；不可持久化（空或 unknown/tunnel 占位）时返回 `null`。 */
    fun stableIdentityKeyOf(signals: Signals): String? {
        val joined =
            listOfNotNull(
                signals.name?.takeIf { it.isNotBlank() },
                signals.model?.takeIf { it.isNotBlank() },
                signals.manufacturer?.takeIf { it.isNotBlank() },
            ).joinToString(" ")
        return joined.takeIf { MfiLengthMemory.persistableReceiverKey(it) != null }
    }

    /** 身份原文（name+model+manufacturer，与 0x1D01 逐字一致；空档跳过，缺失时回退 [MfiLengthMemory.UNKNOWN_RECEIVER_KEY] 供日志展示）。 */
    fun identityKeyOf(signals: Signals): String = stableIdentityKeyOf(signals) ?: MfiLengthMemory.UNKNOWN_RECEIVER_KEY

    /**
     * 一行可读判定（进文件日志）。
     *
     * [mfiStorageKey] 是本轮蓝牙 MFi 实际使用的持久化键。旧 [Profile.identityKey] slug
     * 仍保留用于对照历史日志，但主键必须与 `mfi_length_memory.xml` 中的条目字符串相等。
     */
    fun describe(
        profile: Profile,
        mfiStorageKey: String? = null,
    ): String =
        "PROFILE: era=${profile.era} wifiGen=${profile.wifiGen}" +
            (mfiStorageKey?.let { " mfiKey=$it" }.orEmpty()) +
            " slug=${MfiLengthMemory.receiverKey(profile.identityKey)}" +
            " 依据[" + profile.reasons.joinToString("；") + "]"
}
