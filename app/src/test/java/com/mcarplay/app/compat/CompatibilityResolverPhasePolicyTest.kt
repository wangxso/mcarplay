package com.mcarplay.app.compat

import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.net.AirPlayFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3-2 per-phase parity: every frozen snapshot must equal the legacy read-time answer for the exact facts and settings
 * that produced it. These cases mirror the three protocol boundaries (iAP2 identified, verified endpoint update and
 * AirPlay `/info`) plus the user-settings refresh path.
 */
class CompatibilityResolverPhasePolicyTest {
    @Test
    fun frozenPolicyMatchesLegacyAtEveryBoundary() {
        val cases =
            listOf(
                phase(
                    name = "iAP2 identified",
                    boundary = PolicyFreezeBoundary.IAP2_IDENTIFIED,
                    stage = CompatibilityStage.BLUETOOTH_IDENTIFICATION,
                    bluetooth = winPlaySignals(),
                    expectedPairing = ReceiverCompatibility.PairingMode.PROBE,
                ),
                phase(
                    name = "verified endpoint update",
                    boundary = PolicyFreezeBoundary.VERIFIED_ENDPOINT_UPDATE,
                    stage = CompatibilityStage.ENDPOINT_DISCOVERY,
                    endpointFeatures = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                    endpointSourceVersion = "300.3",
                    expectedPairing = ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT,
                ),
                phase(
                    name = "airplay info",
                    boundary = PolicyFreezeBoundary.AIRPLAY_INFO,
                    stage = CompatibilityStage.AIRPLAY_INFO,
                    info =
                        ReceiverProfile.Signals(
                            model = "Info model",
                            manufacturer = "Info maker",
                            firmwareVersion = "INFO-2",
                            features = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                            srcvers = "480.1",
                        ),
                    mediaCapabilities = "102|media|8388608",
                    expectedPairing = ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT,
                ),
            )

        cases.forEach { case ->
            VehiclePreset.entries.forEach { preset ->
                val inputs = inputs(case, preset)
                val frozen = CompatibilityResolver.freeze(inputs, case.boundary, case.name)
                val legacy = legacy(inputs)

                assertEquals("${case.name}/$preset legacy", legacy, frozen.policy)
                assertEquals("${case.name}/$preset boundary", case.boundary, frozen.boundary)
                assertEquals("${case.name}/$preset facts boundary", case.boundary, frozen.factsBoundary)
                assertEquals("${case.name}/$preset stage", case.stage, frozen.resolved.stage)
                assertEquals("${case.name}/$preset pairing", case.expectedPairing, frozen.policy.pairingMode)
                assertEquals(
                    "${case.name}/$preset fields",
                    legacy.valuesByField(),
                    frozen.resolved.decisions.associate {
                        it.field to
                            it.value
                    },
                )
            }
        }
    }

    @Test
    fun settingsChangeReResolvesFromFrozenFactsWithoutReadingNewFacts() {
        val inputs = inputs(airplayInfoPhase(), VehiclePreset.AUTO)
        val frozen = CompatibilityResolver.freeze(inputs, PolicyFreezeBoundary.AIRPLAY_INFO, "AirPlay /info")

        val chery =
            frozen.withSettings(
                PolicySettings(VehiclePreset.CHERY, cheryDisableBluetooth = false, transcodeOnGeometryMismatch = false),
            )
        val expectedLegacy = legacy(inputs.copy(preset = VehiclePreset.CHERY))

        assertEquals(PolicyFreezeBoundary.SETTINGS_CHANGED, chery.boundary)
        assertEquals("a settings refresh must remember its protocol facts boundary", PolicyFreezeBoundary.AIRPLAY_INFO, chery.factsBoundary)
        assertEquals("settings must not replace protocol facts", inputs.signals, chery.inputs.signals)
        assertEquals("settings must keep the frozen fact list", inputs.facts, chery.inputs.facts)
        assertEquals(CompatibilityStage.AIRPLAY_INFO, chery.resolved.stage)
        assertEquals(expectedLegacy, chery.policy)
        assertTrue(chery.policy.skipIapTunnel)

        val secondRefresh =
            chery.withSettings(
                PolicySettings(VehiclePreset.GENERIC, cheryDisableBluetooth = false, transcodeOnGeometryMismatch = false),
            )
        assertEquals(PolicyFreezeBoundary.SETTINGS_CHANGED, secondRefresh.boundary)
        assertEquals(
            "repeated settings refreshes keep the original facts boundary",
            PolicyFreezeBoundary.AIRPLAY_INFO,
            secondRefresh.factsBoundary,
        )
        assertEquals(legacy(inputs.copy(preset = VehiclePreset.GENERIC)), secondRefresh.policy)

        val cheryInputs =
            CompatibilityInputs.fromSources(
                bluetooth = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo", srcvers = "320.17.7"),
                endpointFeatures = null,
                endpointSourceVersion = null,
                airPlayInfo = null,
                mediaCapabilities = "",
                receiverInstance = null,
                receiverObservation = null,
                stage = CompatibilityStage.ENDPOINT_DISCOVERY,
                preset = VehiclePreset.AUTO,
                cheryDisableBluetooth = false,
                transcodeOnGeometryMismatch = false,
            )
        val cheryFrozen = CompatibilityResolver.freeze(cheryInputs, PolicyFreezeBoundary.VERIFIED_ENDPOINT_UPDATE, "verified endpoint")
        val optedInChery =
            cheryFrozen.withSettings(PolicySettings(VehiclePreset.AUTO, cheryDisableBluetooth = true, transcodeOnGeometryMismatch = false))
        assertFalse("the default Chery snapshot must not release Bluetooth", cheryFrozen.policy.releaseBluetoothAfterSetup)
        assertTrue("a real Chery identity must honor the runtime opt-in", optedInChery.policy.releaseBluetoothAfterSetup)
        assertEquals(legacy(cheryInputs.copy(cheryDisableBluetooth = true)), optedInChery.policy)

        val transcoded =
            frozen.withSettings(PolicySettings(VehiclePreset.AUTO, cheryDisableBluetooth = false, transcodeOnGeometryMismatch = true))
        assertTrue("a runtime transcode switch must enter the frozen snapshot", transcoded.policy.transcodeOnGeometryMismatch)
        assertEquals(legacy(inputs.copy(transcodeOnGeometryMismatch = true)), transcoded.policy)

        val teardownSettings =
            PolicySettings(
                VehiclePreset.AUTO,
                cheryDisableBluetooth = false,
                transcodeOnGeometryMismatch = false,
                teardownScreenOnUserReturn = true,
            )
        val teardown = frozen.withSettings(teardownSettings)
        assertTrue("the user-return teardown switch must enter the frozen snapshot", teardown.policy.teardownScreenOnUserReturn)
        assertTrue("compat.teardown-screen-on-user-return" in teardown.policy.rules)
        assertEquals(legacy(inputs.copy(teardownScreenOnUserReturn = true)), teardown.policy)
        val decision = teardown.resolved.decision(PolicyField.TEARDOWN_SCREEN_ON_USER_RETURN)
        assertEquals(DecisionSource.USER_OPTION, decision.source)
        assertEquals(true, decision.value)
        assertTrue(decision.evidence.contains("returnToCarScreenTeardown"))
        assertTrue(decision.candidates.any { it.source == DecisionSource.USER_OPTION && it.value == true })
        assertEquals(
            "unchanged teardown setting keeps the same immutable snapshot",
            teardown,
            teardown.withSettings(teardownSettings),
        )
        assertSame("unchanged settings must keep the same immutable snapshot", frozen, frozen.withSettings(inputs.policySettings()))
    }

    @Test
    fun frozenFactsKeepEndpointOverBluetoothAndInfoPrecedence() {
        val observation = ReceiverObservation("binding", epoch = 2, session = 5)
        val inputs =
            CompatibilityInputs.fromSources(
                bluetooth =
                    ReceiverProfile.Signals(
                        model = "Bluetooth model",
                        manufacturer = "Bluetooth maker",
                        features = AirPlayFeatures.MFI_SAP,
                    ),
                endpointFeatures = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                endpointSourceVersion = "200.2",
                airPlayInfo =
                    ReceiverProfile.Signals(
                        model = "Info model",
                        manufacturer = "Info maker",
                        features = 0,
                        srcvers = "300.3",
                    ),
                mediaCapabilities = "",
                receiverInstance = "endpoint-key",
                receiverObservation = observation,
                stage = CompatibilityStage.AIRPLAY_INFO,
                preset = VehiclePreset.AUTO,
                cheryDisableBluetooth = false,
                transcodeOnGeometryMismatch = false,
            )
        val frozen = CompatibilityResolver.freeze(inputs, PolicyFreezeBoundary.AIRPLAY_INFO, "AirPlay /info")

        assertEquals(ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT, frozen.policy.pairingMode)
        assertEquals("Bluetooth identity survives endpoint/info merge", "Bluetooth maker", frozen.inputs.signals.manufacturer)
        assertEquals(observation, frozen.resolved.receiverObservation)
        val selectedFeatures = frozen.inputs.facts.single { it.field == "features" && it.selected }
        assertEquals(CompatibilityFactSource.MDNS, selectedFeatures.source)
        assertEquals("0x${AirPlayFeatures.HK_PAIRING_AND_ENCRYPT.toString(16)}", selectedFeatures.value)
    }

    @Test
    fun frozenSnapshotKeepsExistingFallbacksForMissingFacts() {
        val inputs =
            CompatibilityInputs.fromSources(
                bluetooth = ReceiverProfile.Signals(),
                endpointFeatures = null,
                endpointSourceVersion = null,
                airPlayInfo = null,
                mediaCapabilities = "",
                receiverInstance = null,
                receiverObservation = null,
                stage = CompatibilityStage.ENDPOINT_DISCOVERY,
                preset = VehiclePreset.AUTO,
                cheryDisableBluetooth = false,
                transcodeOnGeometryMismatch = false,
            )
        val frozen = CompatibilityResolver.freeze(inputs, PolicyFreezeBoundary.IAP2_IDENTIFIED, "iAP2 识别完成")

        assertEquals(ReceiverCompatibility.Family.GENERIC, frozen.policy.family)
        assertEquals(ReceiverCompatibility.PairingMode.PROBE, frozen.policy.pairingMode)
        assertNull(frozen.resolved.receiverObservation)
        assertNull(frozen.resolved.receiverInstanceFingerprint)
        val missingModel = frozen.inputs.facts.single { it.field == "model" }
        assertNull(missingModel.value)
        assertFalse(missingModel.selected)
    }

    @Test
    fun frozenSnapshotIsImmutableAcrossRepeatedReads() {
        val inputs = inputs(verifiedEndpointPhase(), VehiclePreset.AUTO)
        val frozen = CompatibilityResolver.freeze(inputs, PolicyFreezeBoundary.VERIFIED_ENDPOINT_UPDATE, "verified endpoint")
        val copy = frozen.copy()
        assertEquals(frozen, copy)
        assertEquals(frozen.policy, CompatibilityResolver.resolve(inputs).legacyPolicy)
        assertFalse(frozen.toString().contains("endpoint-key"))
    }

    private fun inputs(
        case: PhaseCase,
        preset: VehiclePreset,
    ): CompatibilityInputs =
        CompatibilityInputs.fromSources(
            bluetooth = case.bluetooth,
            endpointFeatures = case.endpointFeatures,
            endpointSourceVersion = case.endpointSourceVersion,
            airPlayInfo = case.info,
            mediaCapabilities = case.mediaCapabilities,
            receiverInstance = "instance-${case.name}",
            receiverObservation = null,
            stage = case.stage,
            preset = preset,
            cheryDisableBluetooth = false,
            transcodeOnGeometryMismatch = false,
        )

    private fun legacy(inputs: CompatibilityInputs): ReceiverCompatibility.Policy =
        ReceiverCompatibility.resolve(
            signals = inputs.signals,
            mediaCapabilities = inputs.mediaCapabilities,
            receiverInstance = inputs.receiverInstance,
            preset = inputs.preset,
            cheryDisableBluetooth = inputs.cheryDisableBluetooth,
            transcodeOnGeometryMismatch = inputs.transcodeOnGeometryMismatch,
            teardownScreenOnUserReturn = inputs.teardownScreenOnUserReturn,
        )

    private fun airplayInfoPhase(): PhaseCase =
        phase(
            name = "airplay info",
            boundary = PolicyFreezeBoundary.AIRPLAY_INFO,
            stage = CompatibilityStage.AIRPLAY_INFO,
            info =
                ReceiverProfile.Signals(
                    model = "Info model",
                    manufacturer = "Info maker",
                    features = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                    srcvers = "480.1",
                ),
            mediaCapabilities = "102|media|8388608",
        )

    private fun verifiedEndpointPhase(): PhaseCase =
        phase(
            name = "verified endpoint",
            boundary = PolicyFreezeBoundary.VERIFIED_ENDPOINT_UPDATE,
            stage = CompatibilityStage.ENDPOINT_DISCOVERY,
            endpointFeatures = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
            endpointSourceVersion = "300.3",
        )

    private fun phase(
        name: String,
        boundary: PolicyFreezeBoundary,
        stage: CompatibilityStage,
        bluetooth: ReceiverProfile.Signals = ReceiverProfile.Signals(),
        endpointFeatures: Long? = null,
        endpointSourceVersion: String? = null,
        info: ReceiverProfile.Signals? = null,
        mediaCapabilities: String = "",
        expectedPairing: ReceiverCompatibility.PairingMode = ReceiverCompatibility.PairingMode.PROBE,
    ): PhaseCase =
        PhaseCase(
            name = name,
            boundary = boundary,
            stage = stage,
            bluetooth = bluetooth,
            endpointFeatures = endpointFeatures,
            endpointSourceVersion = endpointSourceVersion,
            info = info,
            mediaCapabilities = mediaCapabilities,
            expectedPairing = expectedPairing,
        )

    private fun winPlaySignals(): ReceiverProfile.Signals =
        ReceiverProfile.Signals(
            name = "WinPlay",
            model = "WinPlay",
            manufacturer = "Roylyl",
            firmwareVersion = "1.2.4",
            externalAccessoryProtocols = setOf("io.github.roylyl.winplay"),
        )

    private data class PhaseCase(
        val name: String,
        val boundary: PolicyFreezeBoundary,
        val stage: CompatibilityStage,
        val bluetooth: ReceiverProfile.Signals,
        val endpointFeatures: Long?,
        val endpointSourceVersion: String?,
        val info: ReceiverProfile.Signals?,
        val mediaCapabilities: String,
        val expectedPairing: ReceiverCompatibility.PairingMode,
    )
}
