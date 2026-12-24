package com.mcarplay.app.compat

import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.net.AirPlayFeatures

/**
 * Read-only adapter around [ReceiverCompatibility.resolve].
 *
 * C3-1 records the legacy answer and its inputs/sources. C3-2 additionally freezes the result per explicit protocol
 * boundary via [freeze]; consumers that read the frozen snapshot keep the legacy value while no longer recomputing it on
 * every call. The resolver still never selects a second policy or applies learned values. The one local constraint it
 * reports is the sender-capability HEVC gate: [ReceiverCompatibility.resolve] already applies it, so the resolver marks
 * that `LOCAL_HARD_CONSTRAINT` candidate as the winning source for `OFFER_HEVC` instead of recomputing a second policy.
 */
internal object CompatibilityResolver {
    private val genericDefaults =
        ReceiverCompatibility.resolve(
            signals = ReceiverProfile.Signals(),
            preset = VehiclePreset.GENERIC,
            cheryDisableBluetooth = false,
            transcodeOnGeometryMismatch = false,
            teardownScreenOnUserReturn = false,
        )

    /**
     * 本端能力约束（架构优先级 1）。当前视频发送路径只有 AVC/H.264，所以 HEVC 提议必须为 false，
     * 且来源应归因为 [DecisionSource.LOCAL_HARD_CONSTRAINT]，而不是某个接收端默认值或手动预设。
     * 能力实现并验证后再移除此约束，届时 [ReceiverCompatibility.LocalVideoCapability.supportsHevc] 为 true。
     */
    private val localHardConstraints: List<CompatibilityOverrideCandidate> =
        if (ReceiverCompatibility.LocalVideoCapability.supportsHevc) {
            emptyList()
        } else {
            listOf(
                CompatibilityOverrideCandidate(
                    field = PolicyField.OFFER_HEVC,
                    value = false,
                    source = DecisionSource.LOCAL_HARD_CONSTRAINT,
                    evidence = "本端视频发送路径只有 AVC/H.264（CarWith 透传、硬编、软转码）",
                ),
            )
        }

    fun resolve(inputs: CompatibilityInputs): ResolvedPolicy {
        val automatic = inputs.resolveLegacy(VehiclePreset.AUTO)
        val legacy = if (inputs.preset == VehiclePreset.AUTO) automatic else inputs.resolveLegacy(inputs.preset)
        val hardConstraints = localHardConstraints + inputs.hardConstraints
        val decisions =
            PolicyField.entries.map { field ->
                val value = legacy.value(field)
                val automaticValue = automatic.value(field)
                val defaultValue = genericDefaults.value(field)
                val strongRule = strongRuleEvidence(field, automatic, inputs.preset)
                // Attribute a manual preset only when it changes this observable legacy value. This avoids keeping
                // a duplicate field list that could drift from ReceiverCompatibility.applyPreset.
                val manual = inputs.preset != VehiclePreset.AUTO && value != automaticValue
                val userOptionEvidence = userOptionEvidence(field, inputs)
                val (source, evidence) =
                    sourceFor(
                        field = field,
                        value = value,
                        automaticValue = automaticValue,
                        defaultValue = defaultValue,
                        strongRule = strongRule,
                        manual = manual,
                        userOptionEvidence = userOptionEvidence,
                        inputs = inputs,
                        automatic = automatic,
                    )
                val candidates =
                    buildList {
                        add(
                            PolicyCandidate(
                                defaultValue,
                                DecisionSource.GENERIC_DEFAULT,
                                "协议基线 / Generic 对照",
                                source == DecisionSource.GENERIC_DEFAULT,
                            ),
                        )
                        add(
                            PolicyCandidate(
                                automaticValue,
                                DecisionSource.AUTOMATIC,
                                "AUTO 的既有 ReceiverCompatibility.resolve",
                                source == DecisionSource.AUTOMATIC,
                            ),
                        )
                        if (strongRule != null) {
                            add(
                                PolicyCandidate(
                                    automaticValue,
                                    DecisionSource.VERIFIED_STRONG_RULE,
                                    strongRule,
                                    source == DecisionSource.VERIFIED_STRONG_RULE,
                                ),
                            )
                        }
                        if (manual) {
                            add(
                                PolicyCandidate(
                                    value,
                                    DecisionSource.MANUAL_PRESET,
                                    "VehiclePreset.${inputs.preset.name}",
                                    source == DecisionSource.MANUAL_PRESET,
                                ),
                            )
                        }
                        userOptionEvidence?.let {
                            add(
                                PolicyCandidate(
                                    userOptionValue(field, inputs, automatic),
                                    DecisionSource.USER_OPTION,
                                    it,
                                    source == DecisionSource.USER_OPTION,
                                ),
                            )
                        }
                        inputs.learnedCandidates.filter { it.field == field }.forEach {
                            add(PolicyCandidate(it.value, it.source, it.evidence, selectedAsDecisionSource = false))
                        }
                        hardConstraints
                            .filter { it.field == field }
                            .forEachIndexed { index, candidate ->
                                add(
                                    PolicyCandidate(
                                        candidate.value,
                                        candidate.source,
                                        candidate.evidence,
                                        // 同一字段只标记首个本端约束为胜出来源，保持“每字段恰好一条”归因。
                                        selectedAsDecisionSource =
                                            source == DecisionSource.LOCAL_HARD_CONSTRAINT && index == 0,
                                    ),
                                )
                            }
                    }
                PolicyDecision(field, value, source, evidence, candidates)
            }
        return ResolvedPolicy(
            legacyPolicy = legacy,
            genericDefaults = genericDefaults,
            automaticPolicy = automatic,
            stage = inputs.stage,
            receiverObservation = inputs.receiverObservation,
            receiverInstanceFingerprint = inputs.receiverInstanceFingerprint(),
            facts = inputs.facts,
            decisions = decisions,
        )
    }

    /**
     * Resolve once at [boundary] and retain the exact inputs that produced the answer.
     *
     * C3-2 consumers read the returned snapshot instead of calling [resolve] implicitly on every policy read. The
     * snapshot value still comes from `ReceiverCompatibility.resolve`, so the frozen and legacy entries agree at the
     * moment of freezing.
     */
    fun freeze(
        inputs: CompatibilityInputs,
        boundary: PolicyFreezeBoundary,
        reason: String,
    ): FrozenPolicy {
        require(boundary != PolicyFreezeBoundary.SETTINGS_CHANGED) { "freeze requires an explicit protocol boundary" }
        return FrozenPolicy(resolve(inputs), boundary, boundary, reason, inputs)
    }

    private fun CompatibilityInputs.resolveLegacy(preset: VehiclePreset): ReceiverCompatibility.Policy =
        ReceiverCompatibility.resolve(
            signals = signals,
            mediaCapabilities = mediaCapabilities,
            receiverInstance = receiverInstance,
            preset = preset,
            cheryDisableBluetooth = cheryDisableBluetooth,
            transcodeOnGeometryMismatch = transcodeOnGeometryMismatch,
            teardownScreenOnUserReturn = teardownScreenOnUserReturn,
        )

    private fun sourceFor(
        field: PolicyField,
        value: Any?,
        automaticValue: Any?,
        defaultValue: Any?,
        strongRule: String?,
        manual: Boolean,
        userOptionEvidence: String?,
        inputs: CompatibilityInputs,
        automatic: ReceiverCompatibility.Policy,
    ): Pair<DecisionSource, String> {
        // resolve() intentionally recomputes this capability gate after applyPreset(). It is an existing protocol
        // precedence boundary, so it must remain ahead of the manual iPhone-auth sequence in the trace.
        if (field == PolicyField.AUTH_SETUP_BEFORE_SESSION && hasAuthFeature(inputs.signals.features)) {
            return DecisionSource.AUTOMATIC to "AirPlay MFi feature 位在手动预设后重算"
        }
        // 本端能力约束优先于手动预设：HEVC 未实现时，任何预设或接收端声明都不能改变该提议。
        if (field == PolicyField.OFFER_HEVC && !ReceiverCompatibility.LocalVideoCapability.supportsHevc) {
            return DecisionSource.LOCAL_HARD_CONSTRAINT to
                "本端视频发送路径只有 AVC/H.264（CarWith 透传、硬编、软转码）"
        }
        if (manual) return DecisionSource.MANUAL_PRESET to "VehiclePreset.${inputs.preset.name} 覆写字段"
        if (userOptionEvidence != null && value == userOptionValue(field, inputs, automatic)) {
            return DecisionSource.USER_OPTION to userOptionEvidence
        }
        if (field == PolicyField.PAIRING_MODE || field == PolicyField.LINK_GENERATION) {
            return DecisionSource.AUTOMATIC to "ReceiverProfile 根据本轮能力声明/清单分类"
        }
        if (strongRule != null) return DecisionSource.VERIFIED_STRONG_RULE to strongRule
        if (field == PolicyField.CLAIM_SCREEN_ON_EXPLICIT_START && automatic.claimScreenOnExplicitStart) {
            return DecisionSource.AUTOMATIC to "G2 behavior.explicit-start-screen-claim（#196，已合入）"
        }
        if (value != defaultValue || automaticValue != defaultValue) {
            return DecisionSource.AUTOMATIC to "AUTO 与 Generic 协议基线的字段对照"
        }
        return DecisionSource.GENERIC_DEFAULT to "AUTO 与 Generic 对照均为协议基线值"
    }

    private fun userOptionValue(
        field: PolicyField,
        inputs: CompatibilityInputs,
        automatic: ReceiverCompatibility.Policy,
    ): Any? =
        when (field) {
            PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP ->
                if (inputs.cheryDisableBluetooth &&
                    (inputs.preset == VehiclePreset.CHERY || normalize(inputs.signals.manufacturer) == "chery")
                ) {
                    true
                } else {
                    automatic.releaseBluetoothAfterSetup
                }

            PolicyField.TRANSCODE_ON_GEOMETRY_MISMATCH -> inputs.transcodeOnGeometryMismatch
            PolicyField.TEARDOWN_SCREEN_ON_USER_RETURN -> inputs.teardownScreenOnUserReturn
            else -> null
        }

    private fun userOptionEvidence(
        field: PolicyField,
        inputs: CompatibilityInputs,
    ): String? =
        when (field) {
            PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP ->
                if (inputs.cheryDisableBluetooth &&
                    (inputs.preset == VehiclePreset.CHERY || normalize(inputs.signals.manufacturer) == "chery")
                ) {
                    "CompatibilityPrefs.cheryDisableBluetooth=${inputs.cheryDisableBluetooth}"
                } else {
                    null
                }

            PolicyField.TRANSCODE_ON_GEOMETRY_MISMATCH ->
                "CompatibilityPrefs.transcodeOnGeometryMismatch=true".takeIf { inputs.transcodeOnGeometryMismatch }

            PolicyField.TEARDOWN_SCREEN_ON_USER_RETURN ->
                "CompatibilityPrefs.returnToCarScreenTeardown=true".takeIf { inputs.teardownScreenOnUserReturn }

            else -> null
        }

    private fun hasAuthFeature(features: Long?): Boolean {
        val advertised = features ?: return false
        return advertised and AirPlayFeatures.UNIFIED_PAIRING_AND_MFI != 0L ||
            advertised and AirPlayFeatures.MFI_SAP != 0L
    }

    /** The IDs here are already present in the legacy `rules` list or are explicit G2/G1 facts. */
    private fun strongRuleEvidence(
        field: PolicyField,
        policy: ReceiverCompatibility.Policy,
        preset: VehiclePreset,
    ): String? {
        val rules = policy.rules

        fun active(prefix: String): String? = rules.firstOrNull { it.startsWith(prefix) }
        return when (field) {
            PolicyField.FAMILY -> {
                val carLetterRule = active("carletter.")
                when {
                    active("winplay.")?.endsWith("network-handoff") == true -> active("winplay.")
                    active("diplay.wire-0.1.0.bt-retire-retry") != null -> active("diplay.wire-0.1.0.bt-retire-retry")
                    carLetterRule != null && preset == VehiclePreset.GENERIC ->
                        "$carLetterRule (filtered by GENERIC from final rules; FAMILY remains ${policy.family})"

                    carLetterRule != null -> carLetterRule
                    else -> active("iap2.classic-mib3")
                }
            }

            PolicyField.BLUETOOTH_ROLE, PolicyField.REQUIRES_REAL_BLUETOOTH_IDENTITY ->
                active(
                    "winplay.",
                )?.takeIf { it.endsWith("network-handoff") }
            PolicyField.ALLOW_BLUETOOTH_RETIRE_RETRY -> active("diplay.wire-0.1.0.bt-retire-retry")
            PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP -> active("chery.disable-bluetooth")
            PolicyField.REPORT_WIFI_MAC_IN_SETUP -> active("chery.real-wifi-mac")
            PolicyField.SKIP_IAP_TUNNEL -> active("chery.no-iap-tunnel") ?: active("carletter.475.8.2.no-iap-tunnel")
            PolicyField.PROBE_CONTROL_IAP_AFTER_SCREEN_SETUP -> active("iap2.classic-mib3")
            PolicyField.SEND_APPLE_CLIENT_HEADERS -> active("chery.apple-client-headers")
            PolicyField.IPHONE_AUTH_SEQUENCE -> active("chery.iphone-auth-sequence")
            PolicyField.AUTH_SETUP_BEFORE_SESSION -> active("chery.iphone-auth-sequence")
            PolicyField.PINNED_MFI_CHALLENGE_LENGTH -> active("chery.mfi-32-only")
            PolicyField.RECONNECT_ON_STREAMING_INVITE -> active("vw.streaming-invite-reconnect")
            PolicyField.AUTO_REQUEST_CARPLAY_UI -> active("bicv.gse-ev3.475.8.3.auto-request-ui")
            PolicyField.TRANSCODE_FROM_START -> active("saic.roewe.490.0.transcode-from-start")
            PolicyField.TRANSCODE_ON_GEOMETRY_MISMATCH -> active("compat.transcode-on-geometry-mismatch")
            PolicyField.TEARDOWN_SCREEN_ON_USER_RETURN -> active("compat.teardown-screen-on-user-return")
            PolicyField.PREFER_LEGACY_MFI_20_FIRST -> "legacy MFi-20 receiver identity markers".takeIf { policy.preferLegacyMfi20First }
            PolicyField.ARRIZO8_CONNECT_WINDOW_HINT ->
                "exact CHERY/TIGGO/320.17.7 predicate".takeIf { policy.arrizo8ConnectWindowHint }

            PolicyField.TRANSCODE_ON_ASPECT_MISMATCH ->
                "software-receiver identity exclusion".takeIf {
                    !policy.transcodeOnAspectMismatch &&
                        (policy.family == ReceiverCompatibility.Family.WINPLAY || policy.family == ReceiverCompatibility.Family.DIPLAY)
                }

            PolicyField.SCREEN_RETURN -> active("saic.roewe.490.0.no-screen-rebuild")
            else -> null
        }
    }

    private fun normalize(value: String?): String = value.orEmpty().trim().lowercase()
}
