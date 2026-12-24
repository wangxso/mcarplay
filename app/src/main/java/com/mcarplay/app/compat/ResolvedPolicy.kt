package com.mcarplay.app.compat

/** Policy fields captured by the read-only parity trace. */
internal enum class PolicyField {
    FAMILY,
    PAIRING_MODE,
    BLUETOOTH_ROLE,
    LINK_GENERATION,
    ALLOW_BLUETOOTH_RETIRE_RETRY,
    REQUIRES_REAL_BLUETOOTH_IDENTITY,
    MEMORY_KEY,
    RULES,
    RELEASE_BLUETOOTH_AFTER_SETUP,
    REPORT_WIFI_MAC_IN_SETUP,
    SKIP_IAP_TUNNEL,
    PROBE_CONTROL_IAP_AFTER_SCREEN_SETUP,
    SEND_APPLE_CLIENT_HEADERS,
    IPHONE_AUTH_SEQUENCE,
    AUTH_SETUP_BEFORE_SESSION,
    PINNED_MFI_CHALLENGE_LENGTH,
    PREFER_LEGACY_MFI_20_FIRST,
    ARRIZO8_CONNECT_WINDOW_HINT,
    RECONNECT_ON_STREAMING_INVITE,
    USE_PANEL_VIDEO_GEOMETRY,
    PREFER_VEHICLE_RESOLUTION,
    ABSOLUTE_SESSION_URI,
    OFFER_MAIN_BUFFERED_AUDIO,
    OFFER_HEVC,
    REPEAT_SCREEN_MODES_DECLARATION,
    SKIP_SCREEN_HID_ARMING,
    REBUILD_SCREEN_ON_RESOURCE_RETURN,
    TEARDOWN_SCREEN_ON_USER_RETURN,
    SCREEN_RETURN,
    IAP2_INITIAL_MAX_OUTGOING,
    WAIT_FOR_IAP2_PEER_MARKER,
    KEEP_NETWORK_SESSION_DURING_SETUP_HANDOFF_ON_BLUETOOTH_LOSS,
    CLAIM_SCREEN_ON_EXPLICIT_START,
    AUTO_REQUEST_CARPLAY_UI,
    TRANSCODE_FROM_START,
    TRANSCODE_ON_GEOMETRY_MISMATCH,
    TRANSCODE_ON_ASPECT_MISMATCH,
    FORCE_WPA3_FOR_LONG_NAME,
}

/** A source label for explanation; C3-1 does not use these labels to select runtime behavior. */
internal enum class DecisionSource {
    GENERIC_DEFAULT,
    AUTOMATIC,
    VERIFIED_STRONG_RULE,
    LEARNED,
    USER_OPTION,
    MANUAL_PRESET,
    LOCAL_HARD_CONSTRAINT,
}

internal data class PolicyCandidate(
    val value: Any?,
    val source: DecisionSource,
    val evidence: String,
    /** Whether this candidate is the single source label attributed to the legacy decision. */
    val selectedAsDecisionSource: Boolean,
)

internal data class PolicyDecision(
    val field: PolicyField,
    val value: Any?,
    val source: DecisionSource,
    val evidence: String,
    val candidates: List<PolicyCandidate>,
)

/**
 * Read-only comparison result. [legacyPolicy] remains the value returned to existing protocol consumers.
 *
 * The decisions expose the value and its inferred source while the candidate list preserves evidence from later
 * learning and local hard-constraint stages without applying it to the old policy path. `selectedAsDecisionSource` marks
 * the candidate whose label best explains the legacy answer; it does not mean this resolver applied an override.
 */
internal data class ResolvedPolicy(
    val legacyPolicy: ReceiverCompatibility.Policy,
    val genericDefaults: ReceiverCompatibility.Policy,
    val automaticPolicy: ReceiverCompatibility.Policy,
    val stage: CompatibilityStage,
    val receiverObservation: ReceiverObservation?,
    val receiverInstanceFingerprint: String?,
    val facts: List<CompatibilityFact>,
    val decisions: List<PolicyDecision>,
) {
    fun decision(field: PolicyField): PolicyDecision = decisions.first { it.field == field }

    override fun toString(): String =
        "ResolvedPolicy(stage=$stage, receiverInstance=${receiverInstanceFingerprint?.take(12) ?: "unknown"}, " +
            "fieldCount=${decisions.size}, factCount=${facts.size})"
}

internal fun ReceiverCompatibility.Policy.value(field: PolicyField): Any? =
    when (field) {
        PolicyField.FAMILY -> family
        PolicyField.PAIRING_MODE -> pairingMode
        PolicyField.BLUETOOTH_ROLE -> bluetoothRole
        PolicyField.LINK_GENERATION -> linkGeneration
        PolicyField.ALLOW_BLUETOOTH_RETIRE_RETRY -> allowBluetoothRetireRetry
        PolicyField.REQUIRES_REAL_BLUETOOTH_IDENTITY -> requiresRealBluetoothIdentity
        PolicyField.MEMORY_KEY -> memoryKey
        PolicyField.RULES -> rules
        PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP -> releaseBluetoothAfterSetup
        PolicyField.REPORT_WIFI_MAC_IN_SETUP -> reportWifiMacInSetup
        PolicyField.SKIP_IAP_TUNNEL -> skipIapTunnel
        PolicyField.PROBE_CONTROL_IAP_AFTER_SCREEN_SETUP -> probeControlIapAfterScreenSetup
        PolicyField.SEND_APPLE_CLIENT_HEADERS -> sendAppleClientHeaders
        PolicyField.IPHONE_AUTH_SEQUENCE -> iphoneAuthSequence
        PolicyField.AUTH_SETUP_BEFORE_SESSION -> authSetupBeforeSession
        PolicyField.PINNED_MFI_CHALLENGE_LENGTH -> pinnedMfiChallengeLength
        PolicyField.PREFER_LEGACY_MFI_20_FIRST -> preferLegacyMfi20First
        PolicyField.ARRIZO8_CONNECT_WINDOW_HINT -> arrizo8ConnectWindowHint
        PolicyField.RECONNECT_ON_STREAMING_INVITE -> reconnectOnStreamingInvite
        PolicyField.USE_PANEL_VIDEO_GEOMETRY -> usePanelVideoGeometry
        PolicyField.PREFER_VEHICLE_RESOLUTION -> preferVehicleResolution
        PolicyField.ABSOLUTE_SESSION_URI -> absoluteSessionUri
        PolicyField.OFFER_MAIN_BUFFERED_AUDIO -> offerMainBufferedAudio
        PolicyField.OFFER_HEVC -> offerHevc
        PolicyField.REPEAT_SCREEN_MODES_DECLARATION -> repeatScreenModesDeclaration
        PolicyField.SKIP_SCREEN_HID_ARMING -> skipScreenHidArming
        PolicyField.REBUILD_SCREEN_ON_RESOURCE_RETURN -> rebuildScreenOnResourceReturn
        PolicyField.TEARDOWN_SCREEN_ON_USER_RETURN -> teardownScreenOnUserReturn
        PolicyField.SCREEN_RETURN -> screenReturn
        PolicyField.IAP2_INITIAL_MAX_OUTGOING -> iap2InitialMaxOutgoing
        PolicyField.WAIT_FOR_IAP2_PEER_MARKER -> waitForIap2PeerMarker
        PolicyField.KEEP_NETWORK_SESSION_DURING_SETUP_HANDOFF_ON_BLUETOOTH_LOSS -> keepNetworkSessionDuringSetupHandoffOnBluetoothLoss
        PolicyField.CLAIM_SCREEN_ON_EXPLICIT_START -> claimScreenOnExplicitStart
        PolicyField.AUTO_REQUEST_CARPLAY_UI -> autoRequestCarplayUi
        PolicyField.TRANSCODE_FROM_START -> transcodeFromStart
        PolicyField.TRANSCODE_ON_GEOMETRY_MISMATCH -> transcodeOnGeometryMismatch
        PolicyField.TRANSCODE_ON_ASPECT_MISMATCH -> transcodeOnAspectMismatch
        PolicyField.FORCE_WPA3_FOR_LONG_NAME -> forceWpa3ForLongName
    }

/** Kept in enum order so parity snapshots remain stable and easy to diff. */
internal fun ReceiverCompatibility.Policy.valuesByField(): Map<PolicyField, Any?> = PolicyField.entries.associateWith(::value)

/** A stable digest for grouping inputs without exposing a receiver key in the comparison result. */
internal fun CompatibilityInputs.receiverInstanceFingerprint(): String? = receiverInstance?.let { ReceiverFingerprint.digest(listOf(it)) }

/**
 * An explicit protocol boundary that produces a frozen per-stage [ResolvedPolicy].
 *
 * [ResolvedPolicy] itself is immutable; the boundary label records where a consumer-visible snapshot came from, so
 * diagnostics and tests can tell a protocol fact change apart from a user-settings refresh.
 */
internal enum class PolicyFreezeBoundary {
    /**
     * The endpoint snapshot present when `AirPlayClient` is constructed.
     *
     * In the wireless CarWith path this is normally the post-identification endpoint, but mDNS, USB and synthetic
     * endpoints also construct an `AirPlayClient` without an iAP2 identification, so this boundary stays neutral.
     */
    INITIAL_ENDPOINT,

    /** iAP2 identification accepted in `Iap2SenderSession`: Bluetooth identity, firmware and EA/declaration facts are final. */
    IAP2_IDENTIFIED,

    /** A verified endpoint (late 0x4301 or mDNS refresh) replaced the current one. */
    VERIFIED_ENDPOINT_UPDATE,

    /** AirPlay `/info` was parsed and cached. */
    AIRPLAY_INFO,

    /** User preset/compatibility switches changed; protocol facts stay at the last boundary. */
    SETTINGS_CHANGED,
}

/**
 * The user-controlled inputs that may legitimately change without a protocol boundary.
 *
 * A frozen snapshot compares this value on every read. When it differs, the policy is re-resolved from the retained
 * protocol facts instead of re-reading a newer endpoint or `/info`; that keeps late facts on their boundary while a
 * settings change still takes effect. Add a field here whenever `ReceiverCompatibility.resolve` starts reading another
 * runtime setting, otherwise that setting would not invalidate the frozen snapshot.
 */
internal data class PolicySettings(
    val preset: VehiclePreset,
    val cheryDisableBluetooth: Boolean,
    val transcodeOnGeometryMismatch: Boolean,
    val teardownScreenOnUserReturn: Boolean = false,
)

internal fun CompatibilityInputs.policySettings(): PolicySettings =
    PolicySettings(preset, cheryDisableBluetooth, transcodeOnGeometryMismatch, teardownScreenOnUserReturn)

/**
 * Immutable policy snapshot resolved once at a protocol boundary.
 *
 * [inputs] are retained so a later user-settings change can be re-resolved from the same protocol facts. Consumers read
 * [resolved] instead of recomputing `ReceiverCompatibility.resolve` on every call; the legacy entry
 * (`AirPlayClient.receiverCompatibility`) stays available as the rollback and comparison path.
 *
 * [boundary] is the latest event that produced this snapshot; [factsBoundary] stays on the protocol boundary whose facts
 * are retained, so a settings refresh never hides whether the inputs came from iAP2, an endpoint update or `/info`.
 */
internal data class FrozenPolicy(
    val resolved: ResolvedPolicy,
    val boundary: PolicyFreezeBoundary,
    val factsBoundary: PolicyFreezeBoundary,
    val reason: String,
    val inputs: CompatibilityInputs,
) {
    init {
        require(factsBoundary != PolicyFreezeBoundary.SETTINGS_CHANGED) {
            "factsBoundary must be an explicit protocol boundary"
        }
    }

    val policy: ReceiverCompatibility.Policy get() = resolved.legacyPolicy

    /** Re-resolve from the frozen protocol facts with newer user settings; otherwise keep this snapshot. */
    fun withSettings(settings: PolicySettings): FrozenPolicy {
        if (inputs.policySettings() == settings) return this
        val nextInputs =
            inputs.copy(
                preset = settings.preset,
                cheryDisableBluetooth = settings.cheryDisableBluetooth,
                transcodeOnGeometryMismatch = settings.transcodeOnGeometryMismatch,
                teardownScreenOnUserReturn = settings.teardownScreenOnUserReturn,
            )
        return FrozenPolicy(
            resolved = CompatibilityResolver.resolve(nextInputs),
            boundary = PolicyFreezeBoundary.SETTINGS_CHANGED,
            factsBoundary = factsBoundary,
            reason = "用户预设/兼容开关变更（沿用 $factsBoundary 的协议事实）",
            inputs = nextInputs,
        )
    }

    override fun toString(): String =
        "FrozenPolicy(boundary=$boundary, facts=$factsBoundary, stage=${resolved.stage}, preset=${inputs.preset}, " +
            "factCount=${inputs.facts.size}, receiver=${resolved.receiverInstanceFingerprint?.take(12) ?: "unknown"})"
}
