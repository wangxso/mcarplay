package com.mcarplay.app.compat

import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.net.AirPlayFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatibilityResolverParityMatrixTest {
    @Test
    fun resolverParityMatrixMatchesEveryLegacyPolicyField() {
        val winPlay =
            ReceiverProfile.Signals(
                name = "WinPlay",
                model = "WinPlay",
                manufacturer = "Roylyl",
                firmwareVersion = "1.2.4",
                externalAccessoryProtocols = setOf("io.github.roylyl.winplay"),
            )
        val chery = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo", srcvers = "320.17.7")
        val cases =
            listOf(
                Case(
                    "unknown missing declarations",
                    emptySignals(),
                    VehiclePreset.AUTO,
                    expectedValues =
                        mapOf(
                            PolicyField.FAMILY to ReceiverCompatibility.Family.GENERIC,
                            PolicyField.PAIRING_MODE to ReceiverCompatibility.PairingMode.PROBE,
                            PolicyField.BLUETOOTH_ROLE to ReceiverCompatibility.BluetoothRole.KEEP_DURING_BRINGUP,
                            PolicyField.LINK_GENERATION to ReceiverProfile.LinkGeneration.EVENT_LINK,
                            PolicyField.CLAIM_SCREEN_ON_EXPLICIT_START to true,
                            PolicyField.PREFER_VEHICLE_RESOLUTION to true,
                        ),
                ),
                Case(
                    "other brand",
                    ReceiverProfile.Signals(manufacturer = "BMW", model = "iDrive"),
                    VehiclePreset.AUTO,
                    expectedValues = mapOf(PolicyField.FAMILY to ReceiverCompatibility.Family.GENERIC),
                ),
                Case(
                    "verified WinPlay firmware",
                    winPlay,
                    VehiclePreset.AUTO,
                    expectedValues =
                        mapOf(
                            PolicyField.FAMILY to ReceiverCompatibility.Family.WINPLAY,
                            PolicyField.BLUETOOTH_ROLE to ReceiverCompatibility.BluetoothRole.NETWORK_HANDOFF,
                            PolicyField.REQUIRES_REAL_BLUETOOTH_IDENTITY to true,
                            PolicyField.TRANSCODE_ON_ASPECT_MISMATCH to false,
                        ),
                ),
                Case(
                    "adjacent WinPlay firmware",
                    winPlay.copy(firmwareVersion = "1.2.6"),
                    VehiclePreset.AUTO,
                    expectedValues =
                        mapOf(
                            PolicyField.FAMILY to ReceiverCompatibility.Family.WINPLAY,
                            PolicyField.BLUETOOTH_ROLE to ReceiverCompatibility.BluetoothRole.KEEP_DURING_BRINGUP,
                            PolicyField.REQUIRES_REAL_BLUETOOTH_IDENTITY to false,
                        ),
                ),
                Case(
                    "Chery automatic with user option",
                    chery,
                    VehiclePreset.AUTO,
                    cheryDisableBluetooth = true,
                    expectedValues =
                        mapOf(
                            PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP to true,
                            PolicyField.REPORT_WIFI_MAC_IN_SETUP to true,
                            PolicyField.SKIP_IAP_TUNNEL to true,
                            PolicyField.PINNED_MFI_CHALLENGE_LENGTH to 32,
                            PolicyField.AUTH_SETUP_BEFORE_SESSION to true,
                        ),
                ),
                Case(
                    "detected Chery with Generic opt-out",
                    chery,
                    VehiclePreset.GENERIC,
                    cheryDisableBluetooth = true,
                    expectedValues =
                        mapOf(
                            PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP to false,
                            PolicyField.REPORT_WIFI_MAC_IN_SETUP to false,
                            PolicyField.SKIP_IAP_TUNNEL to false,
                            PolicyField.CLAIM_SCREEN_ON_EXPLICIT_START to false,
                        ),
                ),
                Case(
                    "manual Chery on unknown receiver",
                    emptySignals(),
                    VehiclePreset.CHERY,
                    expectedValues =
                        mapOf(
                            PolicyField.REPORT_WIFI_MAC_IN_SETUP to true,
                            PolicyField.SKIP_IAP_TUNNEL to true,
                            PolicyField.PINNED_MFI_CHALLENGE_LENGTH to 32,
                            PolicyField.AUTH_SETUP_BEFORE_SESSION to true,
                        ),
                ),
                Case(
                    "Mercedes preset blocked by another brand",
                    ReceiverProfile.Signals(manufacturer = "BMW"),
                    VehiclePreset.MERCEDES_MB_E,
                    expectedValues =
                        mapOf(
                            PolicyField.PREFER_VEHICLE_RESOLUTION to true,
                            PolicyField.ABSOLUTE_SESSION_URI to false,
                        ),
                ),
                Case(
                    "Mercedes preset with missing identity",
                    emptySignals(),
                    VehiclePreset.MERCEDES_MB_E,
                    expectedValues =
                        mapOf(
                            PolicyField.PREFER_VEHICLE_RESOLUTION to true,
                            PolicyField.ABSOLUTE_SESSION_URI to true,
                            PolicyField.OFFER_MAIN_BUFFERED_AUDIO to false,
                            PolicyField.REPEAT_SCREEN_MODES_DECLARATION to true,
                            PolicyField.SKIP_SCREEN_HID_ARMING to true,
                        ),
                ),
                Case(
                    "manual Chery auth order with advertised MFi SAP",
                    ReceiverProfile.Signals(features = AirPlayFeatures.MFI_SAP),
                    VehiclePreset.CHERY,
                    expectedValues = mapOf(PolicyField.AUTH_SETUP_BEFORE_SESSION to true),
                ),
            )

        cases.forEach { case ->
            val inputs =
                CompatibilityInputs.fromSources(
                    bluetooth = case.signals,
                    endpointFeatures = null,
                    endpointSourceVersion = null,
                    airPlayInfo = null,
                    mediaCapabilities = "",
                    receiverInstance = "instance-${case.name}",
                    receiverObservation = ReceiverObservation("binding", epoch = 7, session = 3),
                    stage = CompatibilityStage.ENDPOINT_DISCOVERY,
                    preset = case.preset,
                    cheryDisableBluetooth = case.cheryDisableBluetooth,
                    transcodeOnGeometryMismatch = false,
                )
            val resolved = CompatibilityResolver.resolve(inputs)
            val original =
                ReceiverCompatibility.resolve(
                    signals = inputs.signals,
                    mediaCapabilities = inputs.mediaCapabilities,
                    receiverInstance = inputs.receiverInstance,
                    preset = inputs.preset,
                    cheryDisableBluetooth = inputs.cheryDisableBluetooth,
                    transcodeOnGeometryMismatch = inputs.transcodeOnGeometryMismatch,
                )

            assertEquals(case.name, original, resolved.legacyPolicy)
            assertEquals(case.name, original.valuesByField(), resolved.decisions.associate { it.field to it.value })
            assertEquals(case.name, PolicyField.entries.toSet(), resolved.decisions.map { it.field }.toSet())
            resolved.decisions.forEach { decision ->
                val attributed = decision.candidates.filter { it.selectedAsDecisionSource }
                assertEquals("${case.name}: ${decision.field} source attribution", 1, attributed.size)
                assertEquals("${case.name}: ${decision.field} source", decision.source, attributed.single().source)
            }
            case.expectedValues.forEach { (field, expected) ->
                assertEquals("${case.name}: $field", expected, resolved.legacyPolicy.value(field))
            }
        }
    }

    @Test
    fun infoOnlyIdentityAndCapabilitiesFillMissingBluetoothFacts() {
        val info =
            ReceiverProfile.Signals(
                model = "Info model",
                manufacturer = "Info maker",
                firmwareVersion = "INFO-2",
                features = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                srcvers = "300.3",
            )
        val inputs =
            CompatibilityInputs.fromSources(
                bluetooth = emptySignals(),
                endpointFeatures = null,
                endpointSourceVersion = null,
                airPlayInfo = info,
                mediaCapabilities = "102|media|8388608",
                receiverInstance = "info-only-endpoint",
                receiverObservation = null,
                stage = CompatibilityStage.AIRPLAY_INFO,
                preset = VehiclePreset.AUTO,
                cheryDisableBluetooth = false,
                transcodeOnGeometryMismatch = false,
            )

        assertEquals("Info model", inputs.signals.model)
        assertEquals("Info maker", inputs.signals.manufacturer)
        assertEquals("INFO-2", inputs.signals.firmwareVersion)
        assertEquals(AirPlayFeatures.HK_PAIRING_AND_ENCRYPT, inputs.signals.features)
        assertEquals("300.3", inputs.signals.srcvers)
        assertSelected(inputs, "model", CompatibilityFactSource.AIRPLAY_INFO, "Info model")
        assertSelected(inputs, "manufacturer", CompatibilityFactSource.AIRPLAY_INFO, "Info maker")
        assertSelected(inputs, "firmwareVersion", CompatibilityFactSource.AIRPLAY_INFO, "INFO-2")
        assertSelected(inputs, "features", CompatibilityFactSource.AIRPLAY_INFO, "0x${AirPlayFeatures.HK_PAIRING_AND_ENCRYPT.toString(16)}")
        assertSelected(inputs, "sourceVersion", CompatibilityFactSource.AIRPLAY_INFO, "300.3")
        assertSelected(inputs, "audioFormats", CompatibilityFactSource.AIRPLAY_INFO, "102|media|8388608")
        assertEquals(
            ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT,
            CompatibilityResolver.resolve(inputs).legacyPolicy.pairingMode,
        )
    }

    @Test
    fun endpointAndInfoConflictsKeepExistingFieldPrecedenceAndSourceStages() {
        val observation = ReceiverObservation("binding-a", epoch = 4, session = 9)
        val endpointFeatures = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT or AirPlayFeatures.UNIFIED_PAIRING_AND_MFI
        val inputs =
            CompatibilityInputs.fromSources(
                bluetooth =
                    ReceiverProfile.Signals(
                        model = "Bluetooth model",
                        manufacturer = "Bluetooth maker",
                        firmwareVersion = "BT-1",
                        features = AirPlayFeatures.MFI_SAP,
                        srcvers = "100.1",
                    ),
                endpointFeatures = endpointFeatures,
                endpointSourceVersion = "200.2",
                airPlayInfo =
                    ReceiverProfile.Signals(
                        model = "Info model",
                        manufacturer = "Info maker",
                        firmwareVersion = "INFO-2",
                        features = 0,
                        srcvers = "300.3",
                    ),
                mediaCapabilities = "102|media|8388608",
                receiverInstance = "endpoint-key",
                receiverObservation = observation,
                stage = CompatibilityStage.AIRPLAY_INFO,
                preset = VehiclePreset.AUTO,
                cheryDisableBluetooth = false,
                transcodeOnGeometryMismatch = false,
            )

        assertEquals("Bluetooth model", inputs.signals.model)
        assertEquals("Bluetooth maker", inputs.signals.manufacturer)
        assertEquals("BT-1", inputs.signals.firmwareVersion)
        assertEquals(endpointFeatures, inputs.signals.features)
        assertEquals("200.2", inputs.signals.srcvers)
        assertEquals(observation, CompatibilityResolver.resolve(inputs).receiverObservation)
        assertEquals(CompatibilityStage.AIRPLAY_INFO, CompatibilityResolver.resolve(inputs).stage)
        assertSelected(inputs, "model", CompatibilityFactSource.BLUETOOTH_IDENTIFICATION, "Bluetooth model")
        assertSelected(inputs, "features", CompatibilityFactSource.MDNS, "0x${endpointFeatures.toString(16)}")
        assertSelected(inputs, "sourceVersion", CompatibilityFactSource.ENDPOINT_DISCOVERY, "200.2")
        val resolved = CompatibilityResolver.resolve(inputs)
        assertEquals(ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT, resolved.legacyPolicy.pairingMode)
        assertFalse(resolved.legacyPolicy.authSetupBeforeSession)
        assertFalse(inputs.toString().contains("endpoint-key"))
        assertFalse(resolved.toString().contains("endpoint-key"))
    }

    @Test
    fun missingFactsAndCurrentReceiverObservationStayBoundToTheirStage() {
        val observation = ReceiverObservation("binding-b", epoch = 8, session = 11)
        val inputs =
            CompatibilityInputs.fromSources(
                bluetooth = emptySignals(),
                endpointFeatures = null,
                endpointSourceVersion = null,
                airPlayInfo = null,
                mediaCapabilities = "",
                receiverInstance = null,
                receiverObservation = observation,
                stage = CompatibilityStage.ENDPOINT_DISCOVERY,
                preset = VehiclePreset.AUTO,
                cheryDisableBluetooth = false,
                transcodeOnGeometryMismatch = false,
            )
        val resolved = CompatibilityResolver.resolve(inputs)

        val missingModel = inputs.facts.single { it.field == "model" }
        assertNull(missingModel.value)
        assertEquals(CompatibilityFactSource.NONE, missingModel.source)
        assertEquals(CompatibilityStage.ENDPOINT_DISCOVERY, missingModel.stage)
        assertFalse(missingModel.selected)
        assertEquals(observation, resolved.receiverObservation)
        assertEquals(CompatibilityStage.ENDPOINT_DISCOVERY, resolved.stage)
        assertNull(resolved.receiverInstanceFingerprint)
        assertNotNull(resolved.decision(PolicyField.PAIRING_MODE))
    }

    @Test
    fun explicitStartClaimRemainsTheMergedG2RuleWithTheGenericOptOut() {
        val signals = ReceiverProfile.Signals(manufacturer = "BMW", model = "iDrive")
        val auto = resolve(signals, VehiclePreset.AUTO)
        val generic = resolve(signals, VehiclePreset.GENERIC)

        assertTrue(auto.legacyPolicy.claimScreenOnExplicitStart)
        assertEquals(DecisionSource.AUTOMATIC, auto.decision(PolicyField.CLAIM_SCREEN_ON_EXPLICIT_START).source)
        assertTrue(auto.decision(PolicyField.CLAIM_SCREEN_ON_EXPLICIT_START).evidence.contains("#196"))
        assertFalse(generic.legacyPolicy.claimScreenOnExplicitStart)
        assertEquals(DecisionSource.MANUAL_PRESET, generic.decision(PolicyField.CLAIM_SCREEN_ON_EXPLICIT_START).source)
    }

    @Test
    fun decisionSourceDistinguishesVerifiedFirmwareFromNeighboringFirmwareAndUserOptions() {
        val verifiedWinPlay =
            ReceiverProfile.Signals(
                name = "WinPlay",
                model = "WinPlay",
                manufacturer = "Roylyl",
                firmwareVersion = "1.2.4",
                externalAccessoryProtocols = setOf("io.github.roylyl.winplay"),
            )
        val verified = resolve(verifiedWinPlay, VehiclePreset.AUTO)
        val adjacent = resolve(verifiedWinPlay.copy(firmwareVersion = "1.2.6"), VehiclePreset.AUTO)
        val optedInChery =
            CompatibilityResolver.resolve(
                inputs(cherySignals(), VehiclePreset.AUTO).copy(cheryDisableBluetooth = true),
            )

        assertEquals(DecisionSource.VERIFIED_STRONG_RULE, verified.decision(PolicyField.BLUETOOTH_ROLE).source)
        assertEquals(DecisionSource.GENERIC_DEFAULT, adjacent.decision(PolicyField.BLUETOOTH_ROLE).source)
        assertEquals(DecisionSource.USER_OPTION, optedInChery.decision(PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP).source)
        assertTrue(optedInChery.legacyPolicy.releaseBluetoothAfterSetup)
    }

    @Test
    fun disabledDefaultOffOptionsAreNotAttributedToAnExplicitUserChoice() {
        val defaultChery = resolve(cherySignals(), VehiclePreset.AUTO)
        val defaultTranscode = resolve(emptySignals(), VehiclePreset.AUTO)

        assertEquals(DecisionSource.GENERIC_DEFAULT, defaultChery.decision(PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP).source)
        assertEquals(DecisionSource.GENERIC_DEFAULT, defaultTranscode.decision(PolicyField.TRANSCODE_ON_GEOMETRY_MISMATCH).source)
        assertFalse(
            defaultChery.decision(PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP).candidates.any {
                it.source == DecisionSource.USER_OPTION
            },
        )
        assertFalse(
            defaultTranscode.decision(PolicyField.TRANSCODE_ON_GEOMETRY_MISMATCH).candidates.any {
                it.source == DecisionSource.USER_OPTION
            },
        )
    }

    @Test
    fun nonCheryManualPresetIsAttributedWhenItChangesTheLegacyValue() {
        val manualVolkswagen = resolve(ReceiverProfile.Signals(manufacturer = "BMW", model = "iDrive"), VehiclePreset.VOLKSWAGEN)

        assertTrue(manualVolkswagen.legacyPolicy.preferLegacyMfi20First)
        assertTrue(manualVolkswagen.legacyPolicy.reconnectOnStreamingInvite)
        assertEquals(DecisionSource.MANUAL_PRESET, manualVolkswagen.decision(PolicyField.PREFER_LEGACY_MFI_20_FIRST).source)
        assertEquals(DecisionSource.MANUAL_PRESET, manualVolkswagen.decision(PolicyField.RECONNECT_ON_STREAMING_INVITE).source)
    }

    @Test
    fun manualCheryOnUnknownReceiverRetainsTheEnabledUserOptionCandidate() {
        val manualChery =
            CompatibilityResolver.resolve(
                inputs(emptySignals(), VehiclePreset.CHERY).copy(cheryDisableBluetooth = true),
            )
        val decision = manualChery.decision(PolicyField.RELEASE_BLUETOOTH_AFTER_SETUP)
        val userOption = decision.candidates.single { it.source == DecisionSource.USER_OPTION }

        assertTrue(manualChery.legacyPolicy.releaseBluetoothAfterSetup)
        assertEquals(DecisionSource.MANUAL_PRESET, decision.source)
        assertEquals(true, userOption.value)
        assertFalse(userOption.selectedAsDecisionSource)
    }

    @Test
    fun genericPresetFamilyDecisionExplainsItsFilteredCarLetterDiagnosticTag() {
        val signals = ReceiverProfile.Signals(manufacturer = "CarLetter", srcvers = "475.8.2")
        val automatic = resolve(signals, VehiclePreset.AUTO)
        val generic = resolve(signals, VehiclePreset.GENERIC)

        assertEquals(ReceiverCompatibility.Family.CARLETTER, generic.legacyPolicy.family)
        assertTrue(automatic.legacyPolicy.rules.any { it.startsWith("carletter.") })
        assertFalse(generic.legacyPolicy.rules.any { it.startsWith("carletter.") })
        assertEquals(DecisionSource.VERIFIED_STRONG_RULE, generic.decision(PolicyField.FAMILY).source)
        assertTrue(generic.decision(PolicyField.FAMILY).evidence.contains("filtered by GENERIC"))
    }

    @Test
    fun manualPresetOverridesVerifiedRuleAndProtocolFeatureGateRemainsLater() {
        val chery = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo", srcvers = "320.17.7")
        val automatic = resolve(chery, VehiclePreset.AUTO)
        val generic = resolve(chery, VehiclePreset.GENERIC)
        val manualCheryWithFeature =
            resolve(
                chery.copy(features = AirPlayFeatures.MFI_SAP),
                VehiclePreset.CHERY,
            )

        assertTrue(automatic.legacyPolicy.skipIapTunnel)
        assertEquals(DecisionSource.VERIFIED_STRONG_RULE, automatic.decision(PolicyField.SKIP_IAP_TUNNEL).source)
        assertFalse(generic.legacyPolicy.skipIapTunnel)
        assertEquals(DecisionSource.MANUAL_PRESET, generic.decision(PolicyField.SKIP_IAP_TUNNEL).source)
        assertTrue(generic.legacyPolicy.rules.contains("chery.no-iap-tunnel"))
        assertTrue(manualCheryWithFeature.legacyPolicy.authSetupBeforeSession)
        assertEquals(DecisionSource.AUTOMATIC, manualCheryWithFeature.decision(PolicyField.AUTH_SETUP_BEFORE_SESSION).source)
    }

    @Test
    fun learningAndHardConstraintsAreVisibleButCannotChangeLegacyPolicy() {
        val plain = inputs(emptySignals())
        val withDownstreamEvidence =
            plain.copy(
                learnedCandidates =
                    listOf(
                        CompatibilityOverrideCandidate(
                            field = PolicyField.PINNED_MFI_CHALLENGE_LENGTH,
                            value = 20,
                            source = DecisionSource.LEARNED,
                            evidence = "MFi length memory candidate",
                        ),
                    ),
                hardConstraints =
                    listOf(
                        CompatibilityOverrideCandidate(
                            field = PolicyField.OFFER_HEVC,
                            value = false,
                            source = DecisionSource.LOCAL_HARD_CONSTRAINT,
                            evidence = "sender currently encodes H.264 only",
                        ),
                    ),
            )
        val original = CompatibilityResolver.resolve(plain)
        val observed = CompatibilityResolver.resolve(withDownstreamEvidence)

        assertEquals(original.legacyPolicy, observed.legacyPolicy)
        assertTrue(
            observed.decision(PolicyField.PINNED_MFI_CHALLENGE_LENGTH).candidates.any {
                it.source == DecisionSource.LEARNED && it.value == 20 && !it.selectedAsDecisionSource
            },
        )
        assertTrue(
            observed.decision(PolicyField.OFFER_HEVC).candidates.any {
                it.source == DecisionSource.LOCAL_HARD_CONSTRAINT && it.value == false && !it.selectedAsDecisionSource
            },
        )
    }

    private fun resolve(
        signals: ReceiverProfile.Signals,
        preset: VehiclePreset,
    ): ResolvedPolicy =
        CompatibilityResolver.resolve(
            inputs(
                signals = signals,
                preset = preset,
            ),
        )

    private fun inputs(
        signals: ReceiverProfile.Signals,
        preset: VehiclePreset = VehiclePreset.AUTO,
    ): CompatibilityInputs =
        CompatibilityInputs.fromSources(
            bluetooth = signals,
            endpointFeatures = null,
            endpointSourceVersion = null,
            airPlayInfo = null,
            mediaCapabilities = "",
            receiverInstance = null,
            receiverObservation = null,
            stage = CompatibilityStage.BLUETOOTH_IDENTIFICATION,
            preset = preset,
            cheryDisableBluetooth = false,
            transcodeOnGeometryMismatch = false,
        )

    private fun emptySignals() = ReceiverProfile.Signals()

    private fun cherySignals() = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo", srcvers = "320.17.7")

    private fun assertSelected(
        inputs: CompatibilityInputs,
        field: String,
        source: CompatibilityFactSource,
        value: String,
    ) {
        val selected = inputs.facts.single { it.field == field && it.selected }
        assertEquals(source, selected.source)
        assertEquals(value, selected.value)
    }

    private data class Case(
        val name: String,
        val signals: ReceiverProfile.Signals,
        val preset: VehiclePreset,
        val cheryDisableBluetooth: Boolean = false,
        val expectedValues: Map<PolicyField, Any?> = emptyMap(),
    )
}
