package com.mcarplay.app.compat

import com.mcarplay.app.iap2.ReceiverProfile

/** The newest protocol boundary represented by a read-only compatibility comparison. */
internal enum class CompatibilityStage { BLUETOOTH_IDENTIFICATION, ENDPOINT_DISCOVERY, AIRPLAY_INFO }

/** Where an observed value first entered the compatibility input snapshot. */
internal enum class CompatibilityFactSource { BLUETOOTH_IDENTIFICATION, ENDPOINT_DISCOVERY, MDNS, AIRPLAY_INFO, NONE }

/** A value and its origin before the existing compatibility merge chooses a winner. */
internal data class CompatibilityFact(
    val field: String,
    val value: String?,
    val source: CompatibilityFactSource,
    val stage: CompatibilityStage,
    val selected: Boolean,
) {
    override fun toString(): String =
        "CompatibilityFact(field=$field, source=$source, stage=$stage, selected=$selected, hasValue=${value != null})"
}

/** Supplemental evidence consumed outside [ReceiverCompatibility.Policy]. */
internal data class CompatibilityOverrideCandidate(
    val field: PolicyField,
    val value: Any?,
    val source: DecisionSource,
    val evidence: String,
) {
    init {
        require(source == DecisionSource.LEARNED || source == DecisionSource.LOCAL_HARD_CONSTRAINT)
    }
}

/**
 * Immutable, per-observation inputs for comparing the existing policy path.
 *
 * The profile is merged with the same precedence as `AirPlayClient.receiverCompatibility`: Bluetooth identity first for
 * identity fields, followed by endpoint advertisements and then `/info` for the fields those sources fill today.
 * Supplemental learned values and local constraints are recorded as downstream candidates; they are not applied to the
 * legacy policy during this read-only phase.
 */
internal data class CompatibilityInputs(
    val signals: ReceiverProfile.Signals,
    val mediaCapabilities: String,
    val receiverInstance: String?,
    val receiverObservation: ReceiverObservation?,
    val stage: CompatibilityStage,
    val facts: List<CompatibilityFact>,
    val preset: VehiclePreset,
    val cheryDisableBluetooth: Boolean,
    val transcodeOnGeometryMismatch: Boolean,
    val teardownScreenOnUserReturn: Boolean = false,
    val learnedCandidates: List<CompatibilityOverrideCandidate> = emptyList(),
    val hardConstraints: List<CompatibilityOverrideCandidate> = emptyList(),
) {
    init {
        require(learnedCandidates.all { it.source == DecisionSource.LEARNED })
        require(hardConstraints.all { it.source == DecisionSource.LOCAL_HARD_CONSTRAINT })
    }

    override fun toString(): String =
        "CompatibilityInputs(stage=$stage, receiverInstance=${receiverInstanceFingerprint()?.take(12) ?: "unknown"}, " +
            "preset=$preset, factCount=${facts.size})"

    companion object {
        /**
         * Merge the currently available Bluetooth, discovered endpoint, and `/info` facts without changing their
         * established precedence. `endpointSourceVersion` can originate in 0x4301 or mDNS, so its origin remains the
         * endpoint discovery boundary instead of being guessed more narrowly.
         */
        fun fromSources(
            bluetooth: ReceiverProfile.Signals,
            endpointFeatures: Long?,
            endpointSourceVersion: String?,
            airPlayInfo: ReceiverProfile.Signals?,
            mediaCapabilities: String,
            receiverInstance: String?,
            receiverObservation: ReceiverObservation?,
            stage: CompatibilityStage,
            preset: VehiclePreset,
            cheryDisableBluetooth: Boolean,
            transcodeOnGeometryMismatch: Boolean,
            teardownScreenOnUserReturn: Boolean = false,
            learnedCandidates: List<CompatibilityOverrideCandidate> = emptyList(),
            hardConstraints: List<CompatibilityOverrideCandidate> = emptyList(),
        ): CompatibilityInputs {
            val info = airPlayInfo ?: ReceiverProfile.Signals()
            val merged =
                bluetooth.copy(
                    model = bluetooth.model ?: info.model,
                    manufacturer = bluetooth.manufacturer ?: info.manufacturer,
                    firmwareVersion = bluetooth.firmwareVersion ?: info.firmwareVersion,
                    features = endpointFeatures ?: bluetooth.features ?: info.features,
                    srcvers = endpointSourceVersion ?: bluetooth.srcvers ?: info.srcvers,
                )
            val facts =
                buildList {
                    addCandidates("name", listOf(bluetooth.name to CompatibilityFactSource.BLUETOOTH_IDENTIFICATION), stage)
                    addCandidates(
                        "model",
                        listOf(
                            bluetooth.model to CompatibilityFactSource.BLUETOOTH_IDENTIFICATION,
                            info.model to CompatibilityFactSource.AIRPLAY_INFO,
                        ),
                        stage,
                    )
                    addCandidates(
                        "manufacturer",
                        listOf(
                            bluetooth.manufacturer to CompatibilityFactSource.BLUETOOTH_IDENTIFICATION,
                            info.manufacturer to CompatibilityFactSource.AIRPLAY_INFO,
                        ),
                        stage,
                    )
                    addCandidates(
                        "firmwareVersion",
                        listOf(
                            bluetooth.firmwareVersion to CompatibilityFactSource.BLUETOOTH_IDENTIFICATION,
                            info.firmwareVersion to CompatibilityFactSource.AIRPLAY_INFO,
                        ),
                        stage,
                    )
                    addCandidates(
                        "features",
                        listOf(
                            endpointFeatures?.let { "0x${it.toString(16)}" } to CompatibilityFactSource.MDNS,
                            bluetooth.features?.let { "0x${it.toString(16)}" } to CompatibilityFactSource.BLUETOOTH_IDENTIFICATION,
                            info.features?.let { "0x${it.toString(16)}" } to CompatibilityFactSource.AIRPLAY_INFO,
                        ),
                        stage,
                    )
                    addCandidates(
                        "sourceVersion",
                        listOf(
                            endpointSourceVersion to CompatibilityFactSource.ENDPOINT_DISCOVERY,
                            bluetooth.srcvers to CompatibilityFactSource.BLUETOOTH_IDENTIFICATION,
                            info.srcvers to CompatibilityFactSource.AIRPLAY_INFO,
                        ),
                        stage,
                    )
                    addCandidates(
                        "sendIds",
                        listOf(bluetooth.sendIds?.sorted()?.joinToString(",") to CompatibilityFactSource.BLUETOOTH_IDENTIFICATION),
                        stage,
                    )
                    addCandidates(
                        "receiveIds",
                        listOf(bluetooth.receiveIds?.sorted()?.joinToString(",") to CompatibilityFactSource.BLUETOOTH_IDENTIFICATION),
                        stage,
                    )
                    addCandidates(
                        "externalAccessoryProtocols",
                        listOf(
                            bluetooth.externalAccessoryProtocols.sorted().joinToString(",") to
                                CompatibilityFactSource.BLUETOOTH_IDENTIFICATION,
                        ),
                        stage,
                    )
                    addCandidates(
                        "audioFormats",
                        listOf(mediaCapabilities.takeIf { it.isNotEmpty() } to CompatibilityFactSource.AIRPLAY_INFO),
                        stage,
                    )
                    val instanceHash = receiverInstance?.let { ReceiverFingerprint.digest(listOf(it)) }
                    addCandidates(
                        "receiverInstance",
                        listOf(instanceHash to CompatibilityFactSource.ENDPOINT_DISCOVERY),
                        stage,
                    )
                }
            return CompatibilityInputs(
                signals = merged,
                mediaCapabilities = mediaCapabilities,
                receiverInstance = receiverInstance,
                receiverObservation = receiverObservation,
                stage = stage,
                facts = facts,
                preset = preset,
                cheryDisableBluetooth = cheryDisableBluetooth,
                transcodeOnGeometryMismatch = transcodeOnGeometryMismatch,
                teardownScreenOnUserReturn = teardownScreenOnUserReturn,
                learnedCandidates = learnedCandidates,
                hardConstraints = hardConstraints,
            )
        }

        private fun MutableList<CompatibilityFact>.addCandidates(
            field: String,
            candidates: List<Pair<String?, CompatibilityFactSource>>,
            missingStage: CompatibilityStage,
        ) {
            val selectedIndex = candidates.indexOfFirst { it.first != null }
            if (selectedIndex < 0) {
                add(CompatibilityFact(field, null, CompatibilityFactSource.NONE, missingStage, selected = false))
                return
            }
            candidates.forEachIndexed { index, (value, source) ->
                add(
                    CompatibilityFact(
                        field = field,
                        value = value,
                        source = source,
                        stage = source.toStage(),
                        selected = index == selectedIndex,
                    ),
                )
            }
        }

        private fun CompatibilityFactSource.toStage(): CompatibilityStage =
            when (this) {
                CompatibilityFactSource.BLUETOOTH_IDENTIFICATION -> CompatibilityStage.BLUETOOTH_IDENTIFICATION
                CompatibilityFactSource.ENDPOINT_DISCOVERY, CompatibilityFactSource.MDNS -> CompatibilityStage.ENDPOINT_DISCOVERY
                CompatibilityFactSource.AIRPLAY_INFO -> CompatibilityStage.AIRPLAY_INFO
                CompatibilityFactSource.NONE -> error("Missing fact stage is supplied by the current compatibility snapshot")
            }
    }
}
