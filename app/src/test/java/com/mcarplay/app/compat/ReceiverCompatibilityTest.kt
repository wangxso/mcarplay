package com.mcarplay.app.compat

import com.mcarplay.app.carlife.CarWithVideoNegotiation.Layout
import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.net.AirPlayFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverCompatibilityTest {
    @Test
    fun pcmTrialRequiresObservedReceiverModelAndStack() {
        val target = ReceiverProfile.Signals(manufacturer = "General Motors", model = "myCadillac", srcvers = "320.17.3")
        assertTrue(ReceiverCompatibility.resolve(target).preferMediaPcm48)
        assertTrue(ReceiverCompatibility.resolve(target).paceScreenBursts)
        assertTrue(ReceiverCompatibility.resolve(target).syncCarWithPlayback)
        assertTrue(ReceiverCompatibility.resolve(target).preferCarWithPhoneMic)
        assertEquals("4", ReceiverCompatibility.resolve(target).mediaRockerUuid)
        val generic = ReceiverCompatibility.resolve(target, preset = VehiclePreset.GENERIC)
        assertFalse(generic.paceScreenBursts)
        assertFalse(generic.syncCarWithPlayback)
        assertFalse(generic.preferCarWithPhoneMic)
        assertNull(generic.mediaRockerUuid)
        assertFalse(ReceiverCompatibility.resolve(target, preset = VehiclePreset.GENERIC).preferMediaPcm48)
        assertNull(generic.lateCtrlInviteSrcvers)
        listOf(
            ReceiverProfile.Signals(),
            target.copy(model = null),
            target.copy(model = "myChevrolet"),
            target.copy(srcvers = "320.17.4"),
            target.copy(srcvers = null),
            target.copy(manufacturer = "Honda"),
        ).forEach {
            val policy = ReceiverCompatibility.resolve(it)
            assertFalse(policy.preferMediaPcm48)
            assertFalse(policy.paceScreenBursts)
            assertFalse(policy.syncCarWithPlayback)
            assertFalse(policy.preferCarWithPhoneMic)
            assertNull(policy.mediaRockerUuid)
            assertFalse(policy.rules.contains("gm.cadillac.media-pcm48-trial"))
        }
    }

    @Test
    fun inviteWaitRequiresPolicyAndMatchingObservedStackVersion() {
        val target = ReceiverProfile.Signals(manufacturer = "General Motors", model = "myCadillac")
        assertTrue(ReceiverCompatibility.requiresCtrlInviteBeforeMdnsFallback(target, "320.17.3"))
        assertTrue(
            ReceiverCompatibility.requiresCtrlInviteBeforeMdnsFallback(
                target.copy(srcvers = "320.17.3"),
                "320.17.3",
            ),
        )
        assertFalse(ReceiverCompatibility.requiresCtrlInviteBeforeMdnsFallback(target, "320.17.4"))
        assertFalse(ReceiverCompatibility.requiresCtrlInviteBeforeMdnsFallback(target, null))
        assertFalse(
            ReceiverCompatibility.requiresCtrlInviteBeforeMdnsFallback(
                target.copy(srcvers = "320.17.2"),
                "320.17.3",
            ),
        )
        assertFalse(
            ReceiverCompatibility.requiresCtrlInviteBeforeMdnsFallback(
                target.copy(model = "myChevrolet"),
                "320.17.3",
            ),
        )
    }

    private val winPlay =
        ReceiverProfile.Signals(
            name = "WinPlay",
            model = "WinPlay",
            manufacturer = "Roylyl",
            firmwareVersion = "1.2.4",
            features = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
            externalAccessoryProtocols = setOf("io.github.roylyl.winplay"),
        )
    private val diPlay =
        ReceiverProfile.Signals(
            name = "DiPlay",
            model = "custom-hu",
            manufacturer = "custom-maker",
            firmwareVersion = "0.1.0",
            externalAccessoryProtocols = setOf("com.shilapi.xcertplay"),
        )
    private val mib3 =
        ReceiverProfile.Signals(
            model = "AUDI 5163",
            manufacturer = "DELPHI",
            sendIds = setOf(0x4301, 0xea03),
            receiveIds = setOf(0x5703, 0x4e09, 0x4e0b, 0x4e0d, 0x4e0e),
        )
    private val carLetter475 =
        ReceiverProfile.Signals(
            name = "Interface TSL_9859",
            model = "CarPlay",
            manufacturer = "CarLetter",
            srcvers = "475.8.2",
            sendIds = setOf(0x5703),
            receiveIds = setOf(0x5702, 0x4e0d, 0x4e0b),
        )

    @Test
    fun receiverMatrixKeepsRulesSeparate() {
        val windows = ReceiverCompatibility.resolve(winPlay)
        assertEquals(ReceiverCompatibility.Family.WINPLAY, windows.family)
        assertEquals(ReceiverCompatibility.BluetoothRole.NETWORK_HANDOFF, windows.bluetoothRole)
        assertTrue(windows.requiresRealBluetoothIdentity)
        assertTrue(windows.preferVehicleResolution)
        assertFalse(windows.allowBluetoothRetireRetry)
        assertTrue(windows.rules.contains("winplay.1.2.4.network-handoff"))
        assertTrue(windows.rules.contains("winplay.vehicle-resolution"))
        val windows125 = ReceiverCompatibility.resolve(winPlay.copy(firmwareVersion = "1.2.5"))
        assertEquals(ReceiverCompatibility.BluetoothRole.NETWORK_HANDOFF, windows125.bluetoothRole)
        assertTrue(windows125.requiresRealBluetoothIdentity)
        assertTrue(windows125.rules.contains("winplay.1.2.5.network-handoff"))
        assertFalse(windows125.rules.contains("winplay.unverified-firmware"))
        val android = ReceiverCompatibility.resolve(diPlay)
        assertEquals(ReceiverCompatibility.Family.DIPLAY, android.family)
        assertTrue(android.allowBluetoothRetireRetry)
        val classicMib3 = ReceiverCompatibility.resolve(mib3)
        assertEquals(ReceiverCompatibility.Family.CLASSIC_MIB3, classicMib3.family)
        assertFalse(classicMib3.allowBluetoothRetireRetry)
        assertTrue("classic MIB3 is the only default profile that probes the control channel", classicMib3.probeControlIapAfterScreenSetup)
        assertTrue(classicMib3.claimScreenOnExplicitStart)
        assertTrue("behavior.explicit-start-screen-claim" in classicMib3.rules)
        val unknown = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        assertEquals(ReceiverCompatibility.Family.GENERIC, unknown.family)
        assertFalse("unknown event-link receivers must wait for their own marker", unknown.probeControlIapAfterScreenSetup)
        assertTrue(unknown.claimScreenOnExplicitStart)
        assertTrue("behavior.explicit-start-screen-claim" in unknown.rules)
        val otherBrand = ReceiverCompatibility.resolve(ReceiverProfile.Signals(manufacturer = "BMW", model = "iDrive"))
        assertEquals(ReceiverCompatibility.Family.GENERIC, otherBrand.family)
        assertTrue(otherBrand.claimScreenOnExplicitStart)
        assertTrue("behavior.explicit-start-screen-claim" in otherBrand.rules)
        val genericOverride = ReceiverCompatibility.resolve(mib3, preset = VehiclePreset.GENERIC)
        assertFalse(genericOverride.claimScreenOnExplicitStart)
        assertFalse("behavior.explicit-start-screen-claim" in genericOverride.rules)
        val mismatchedIdentity = ReceiverCompatibility.resolve(mib3.copy(manufacturer = "OTHER"))
        assertEquals(ReceiverCompatibility.Family.GENERIC, mismatchedIdentity.family)
        assertTrue(mismatchedIdentity.claimScreenOnExplicitStart)
    }

    @Test
    fun carLetter4758SkipsOnlyItsVerifiedIapTunnelAndNeverProbesFirst() {
        val policy = ReceiverCompatibility.resolve(carLetter475)
        assertEquals(ReceiverCompatibility.Family.CARLETTER, policy.family)
        assertTrue(policy.skipIapTunnel)
        assertTrue("carletter.475.8.2.no-iap-tunnel" in policy.rules)
        assertTrue("carletter.475.8.2.passive-control-iap" in policy.rules)
        assertFalse("CarLetter did not require the classic MIB3 control-channel detect", policy.probeControlIapAfterScreenSetup)

        listOf(
            carLetter475.copy(srcvers = "475.8.3"),
            carLetter475.copy(manufacturer = "OTHER"),
            carLetter475.copy(srcvers = null),
        ).forEach { nearMiss ->
            val other = ReceiverCompatibility.resolve(nearMiss)
            assertFalse("approximate profile must not inherit the tunnel exception: $nearMiss", other.skipIapTunnel)
            assertFalse(other.rules.any { it.startsWith("carletter.") })
            assertFalse(other.probeControlIapAfterScreenSetup)
        }

        val generic = ReceiverCompatibility.resolve(carLetter475, preset = VehiclePreset.GENERIC)
        assertFalse(generic.skipIapTunnel)
        assertFalse(generic.rules.any { it.startsWith("carletter.") })
        assertTrue(
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.CLASSIC_MIB3).probeControlIapAfterScreenSetup,
        )
        assertTrue(
            "the manual Mercedes event-link preset still needs the verified proactive detect",
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.MERCEDES_MB_E).probeControlIapAfterScreenSetup,
        )
    }

    @Test
    fun hevcIsNotOfferedUntilTheVideoEncoderSupportsIt() {
        val receivers =
            listOf(
                ReceiverProfile.Signals(),
                winPlay,
                diPlay,
                mib3,
                ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"),
                ReceiverProfile.Signals(manufacturer = "SAIC", model = "ROEWE", srcvers = "490.0"),
            )

        receivers.forEach { signals ->
            assertFalse(
                "${signals.model}/${signals.manufacturer} 不得协商未实现的 HEVC",
                ReceiverCompatibility.resolve(signals).offerHevc,
            )
        }
    }

    /** C3-4V：即使接收端声明 HEVC，本端能力也决定提议结果；任何手动预设都不能覆盖。 */
    @Test
    fun hevcOfferIsConstrainedByLocalCapabilityAcrossDeclarationsAndPresets() {
        val receivers =
            listOf(
                ReceiverProfile.Signals(), // 未知接收端
                ReceiverProfile.Signals(name = "HEVC receiver", model = "HEVC", manufacturer = "Other"),
                winPlay,
                diPlay,
                mib3,
                ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"),
                ReceiverProfile.Signals(manufacturer = "SAIC", model = "ROEWE", srcvers = "490.0"),
            )
        val declarations = listOf<Boolean?>(true, false, null)

        receivers.forEach { signals ->
            declarations.forEach { declaresHevc ->
                VehiclePreset.entries.forEach { preset ->
                    val policy = ReceiverCompatibility.resolve(signals, preset = preset, receiverDeclaresHevc = declaresHevc)
                    assertFalse(
                        "${signals.model}/${signals.manufacturer} declaresHevc=$declaresHevc preset=$preset 不得提议 HEVC",
                        policy.offerHevc,
                    )
                }
            }
            // 接收端声明只影响能力交集，不得改变 H.264 的其余协商语义。
            assertEquals(
                ReceiverCompatibility.resolve(signals),
                ReceiverCompatibility.resolve(signals, receiverDeclaresHevc = true),
            )
            assertTrue(
                "${signals.model}/${signals.manufacturer} 仍保留 H.264 出画协商",
                ReceiverCompatibility.resolve(signals).preferVehicleResolution,
            )
        }
    }

    @Test
    fun localVideoCapabilityOnlyContainsFormatsTheSenderActuallyProduces() {
        val capability = ReceiverCompatibility.LocalVideoCapability
        assertEquals(
            setOf(ReceiverCompatibility.VideoCodec.H264),
            capability.sendableCodecs,
        )
        ReceiverCompatibility.LocalVideoSendPath.entries.forEach { path ->
            assertEquals("${path.name} 的最终码流必须是 H.264", ReceiverCompatibility.VideoCodec.H264, path.outputCodec)
        }
        assertFalse(capability.supportsHevc)
        assertFalse(capability.canOfferHevc(requested = true))
        assertFalse(capability.offerHevc(receiverDeclaresHevc = true))
        assertFalse(capability.offerHevc(receiverDeclaresHevc = null))

        // 未来实现 HEVC 后仍必须同时满足接收端声明；单独本端能力不能放宽交集。
        val futureCodecs = setOf(ReceiverCompatibility.VideoCodec.H264, ReceiverCompatibility.VideoCodec.HEVC)
        assertTrue(capability.offerHevc(receiverDeclaresHevc = true, codecs = futureCodecs))
        assertFalse(capability.offerHevc(receiverDeclaresHevc = false, codecs = futureCodecs))
        assertFalse(capability.offerHevc(receiverDeclaresHevc = null, codecs = futureCodecs))
    }

    /** C3-4V：解析器必须把 HEVC 撤回归因为本端硬约束，而不是 Generic/AUTO 默认值。 */
    @Test
    fun resolverAttributesHevcWithdrawalToTheLocalHardConstraint() {
        val inputs =
            CompatibilityInputs.fromSources(
                bluetooth = ReceiverProfile.Signals(features = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT),
                endpointFeatures = null,
                endpointSourceVersion = null,
                airPlayInfo = null,
                mediaCapabilities = "",
                receiverInstance = "hevc-local-constraint",
                receiverObservation = null,
                stage = CompatibilityStage.ENDPOINT_DISCOVERY,
                preset = VehiclePreset.AUTO,
                cheryDisableBluetooth = false,
                transcodeOnGeometryMismatch = false,
            )
        val decision = CompatibilityResolver.resolve(inputs).decision(PolicyField.OFFER_HEVC)
        assertEquals(false, decision.value)
        assertEquals(DecisionSource.LOCAL_HARD_CONSTRAINT, decision.source)
        val selected = decision.candidates.filter { it.selectedAsDecisionSource }
        assertEquals(1, selected.size)
        assertEquals(DecisionSource.LOCAL_HARD_CONSTRAINT, selected.single().source)

        // 输入侧补充的本端约束只保留为候选，不重复标记为胜出来源。
        val withDownstreamCandidate =
            inputs.copy(
                hardConstraints =
                    listOf(
                        CompatibilityOverrideCandidate(
                            field = PolicyField.OFFER_HEVC,
                            value = false,
                            source = DecisionSource.LOCAL_HARD_CONSTRAINT,
                            evidence = "duplicate downstream candidate",
                        ),
                    ),
            )
        val candidates =
            CompatibilityResolver
                .resolve(withDownstreamCandidate)
                .decision(PolicyField.OFFER_HEVC)
                .candidates
                .filter { it.source == DecisionSource.LOCAL_HARD_CONSTRAINT }
        assertEquals(2, candidates.size)
        assertEquals(1, candidates.count { it.selectedAsDecisionSource })
        assertTrue(candidates.any { !it.selectedAsDecisionSource })
    }

    /** issue #127：出画协商对所有接收端自动启用，只有手动「通用」预设关闭。 */
    @Test
    fun vehicleResolutionIsAutomaticForEveryReceiverExceptTheGenericPreset() {
        listOf(winPlay, diPlay, mib3, ReceiverProfile.Signals(), ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"))
            .forEach { signals ->
                assertTrue(
                    "${signals.model}/${signals.manufacturer} 应走通用出画协商",
                    ReceiverCompatibility.resolve(signals).preferVehicleResolution,
                )
                assertFalse(
                    "手动通用应关闭出画协商",
                    ReceiverCompatibility.resolve(signals, preset = VehiclePreset.GENERIC).preferVehicleResolution,
                )
            }
        assertTrue(
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.MERCEDES_MB_E).preferVehicleResolution,
        )
        assertTrue(
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.WINPLAY).preferVehicleResolution,
        )
    }

    @Test
    fun namesAndUnverifiedVersionsCannotEnableDestructiveExceptions() {
        val spoofed = ReceiverCompatibility.resolve(diPlay.copy(externalAccessoryProtocols = emptySet()))
        assertEquals(ReceiverCompatibility.Family.GENERIC, spoofed.family)
        assertFalse(spoofed.allowBluetoothRetireRetry)
        assertFalse(ReceiverCompatibility.resolve(diPlay.copy(firmwareVersion = "0.2.0")).allowBluetoothRetireRetry)
        val nextWindows = ReceiverCompatibility.resolve(winPlay.copy(firmwareVersion = "1.3.0"))
        assertEquals(ReceiverCompatibility.BluetoothRole.KEEP_DURING_BRINGUP, nextWindows.bluetoothRole)
        assertTrue(nextWindows.rules.contains("winplay.unverified-firmware"))
        assertTrue("WinPlay 身份仍明确，尺寸协商不依赖固件号", nextWindows.preferVehicleResolution)
    }

    @Test
    fun protocolCapabilitiesTakePrecedenceOverReceiverNameAndStackVersion() {
        val plain = ReceiverCompatibility.resolve(winPlay.copy(features = 0, srcvers = "950.7.1"))
        assertEquals(ReceiverCompatibility.PairingMode.ADVERTISED_PLAIN, plain.pairingMode)
        val modernOldVersion = ReceiverCompatibility.resolve(winPlay.copy(srcvers = "210.81"))
        assertEquals(ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT, modernOldVersion.pairingMode)
        assertEquals(ReceiverCompatibility.PairingMode.PROBE, ReceiverCompatibility.resolve(ReceiverProfile.Signals()).pairingMode)
    }

    @Test
    fun genericPresetStillUsesAdvertisedStandaloneMfiAuthSetup() {
        val standaloneMfi = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT or AirPlayFeatures.MFI_SAP
        val receiver = ReceiverProfile.Signals(features = standaloneMfi)
        val generic = ReceiverCompatibility.resolve(receiver, preset = VehiclePreset.GENERIC)
        assertTrue(generic.authSetupBeforeSession)
        assertFalse(generic.iphoneAuthSequence)
        assertTrue(generic.rules.contains("protocol.mfi-sap-auth-setup"))

        val unified = receiver.copy(features = standaloneMfi or AirPlayFeatures.UNIFIED_PAIRING_AND_MFI)
        assertFalse(ReceiverCompatibility.resolve(unified, preset = VehiclePreset.CHERY).authSetupBeforeSession)
    }

    @Test
    fun liveMediaSurvivesBluetoothLossForEveryFamily() {
        listOf(winPlay, diPlay, mib3, ReceiverProfile.Signals()).forEach { signals ->
            val action = ReceiverCompatibility.bluetoothLossAction(ReceiverCompatibility.resolve(signals), true, false)
            assertEquals(ReceiverCompatibility.BluetoothLossAction.KEEP_NETWORK_SESSION, action)
        }
    }

    @Test
    fun onlyConfirmedBootstrapReceiverCanReleaseBluetoothBeforeVideoStarts() {
        listOf(diPlay, mib3, ReceiverProfile.Signals()).forEach { signals ->
            val action = ReceiverCompatibility.bluetoothLossAction(ReceiverCompatibility.resolve(signals), false, true)
            assertEquals(ReceiverCompatibility.BluetoothLossAction.END_SESSION, action)
        }
        val windows = ReceiverCompatibility.resolve(winPlay)
        assertEquals(
            ReceiverCompatibility.BluetoothLossAction.KEEP_NETWORK_SESSION,
            ReceiverCompatibility.bluetoothLossAction(windows, false, true),
        )
        assertEquals(
            ReceiverCompatibility.BluetoothLossAction.END_SESSION,
            ReceiverCompatibility.bluetoothLossAction(windows, false, false),
        )
    }

    /** 艾瑞泽 8（iAP2 自报 Cloudrive / Tiggo / CHERY）：奇瑞其余适配默认生效，disableBluetooth 默认关、仅开关打开时启用。 */
    @Test
    fun onlyCheryReleasesBluetoothAfterSetup() {
        val chery = ReceiverProfile.Signals(name = "Cloudrive", model = "Tiggo", manufacturer = "CHERY")
        val defaultPolicy = ReceiverCompatibility.resolve(chery)
        assertFalse(defaultPolicy.releaseBluetoothAfterSetup)
        assertFalse("chery.disable-bluetooth" in defaultPolicy.rules)
        assertTrue(defaultPolicy.reportWifiMacInSetup)
        assertTrue("chery.real-wifi-mac" in defaultPolicy.rules)
        assertTrue(defaultPolicy.skipIapTunnel)
        assertTrue("chery.no-iap-tunnel" in defaultPolicy.rules)
        assertTrue(defaultPolicy.sendAppleClientHeaders)
        assertTrue("chery.apple-client-headers" in defaultPolicy.rules)
        assertTrue(defaultPolicy.iphoneAuthSequence)
        assertTrue("chery.iphone-auth-sequence" in defaultPolicy.rules)
        assertEquals(32, defaultPolicy.pinnedMfiChallengeLength)
        assertTrue("chery.mfi-32-only" in defaultPolicy.rules)

        val optInPolicy = ReceiverCompatibility.resolve(chery, cheryDisableBluetooth = true)
        assertTrue(optInPolicy.releaseBluetoothAfterSetup)
        assertTrue("chery.disable-bluetooth" in optInPolicy.rules)

        listOf(winPlay, diPlay, mib3, ReceiverProfile.Signals(), ReceiverProfile.Signals(name = "CHERY")).forEach { signals ->
            val other = ReceiverCompatibility.resolve(signals, cheryDisableBluetooth = true)
            assertFalse(other.releaseBluetoothAfterSetup)
            assertFalse("chery.disable-bluetooth" in other.rules)
            assertFalse(other.reportWifiMacInSetup)
            assertFalse(other.skipIapTunnel)
            assertFalse(other.sendAppleClientHeaders)
            assertFalse(other.iphoneAuthSequence)
            assertNull(other.pinnedMfiChallengeLength)
        }
    }

    @Test
    fun requestedBluetoothReleaseKeepsSessionBeforeVideoStarts() {
        val policy = ReceiverCompatibility.resolve(ReceiverProfile.Signals(manufacturer = "CHERY"))
        assertEquals(
            ReceiverCompatibility.BluetoothLossAction.KEEP_NETWORK_SESSION,
            ReceiverCompatibility.bluetoothLossAction(policy, false, false, bluetoothReleased = true),
        )
        assertEquals(
            ReceiverCompatibility.BluetoothLossAction.END_SESSION,
            ReceiverCompatibility.bluetoothLossAction(policy, false, false, bluetoothReleased = false),
        )
    }

    @Test
    fun gs3PresetUsesMarkerFirstAndKeepsNetworkSessionDuringSetupHandoff() {
        val gs3 = ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.TRUMPCHI_GS3_IAP2_WINDOW)
        assertEquals(Iap2LinkEngine.MAX_OUTGOING_LIMIT, gs3.iap2InitialMaxOutgoing)
        assertTrue(gs3.waitForIap2PeerMarker)
        assertTrue(gs3.keepNetworkSessionDuringSetupHandoffOnBluetoothLoss)
        assertTrue(gs3.claimScreenOnExplicitStart)
        assertTrue("behavior.explicit-start-screen-claim" in gs3.rules)
        assertTrue("manual.trumpchi-gs3.iap2-marker-first" in gs3.rules)
        assertFalse("manual.trumpchi-gs3.explicit-start-screen-claim" in gs3.rules)
        assertEquals(
            ReceiverCompatibility.BluetoothLossAction.END_SESSION,
            ReceiverCompatibility.bluetoothLossAction(gs3, videoRunning = false, networkHandoffReady = false),
        )
        assertEquals(
            ReceiverCompatibility.BluetoothLossAction.KEEP_NETWORK_SESSION,
            ReceiverCompatibility.bluetoothLossAction(
                gs3,
                videoRunning = false,
                networkHandoffReady = false,
                setupHandoffStarted = true,
            ),
        )

        listOf(VehiclePreset.AUTO, VehiclePreset.GENERIC).forEach { preset ->
            val policy = ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = preset)
            assertEquals(Iap2LinkEngine.DEFAULT_MAX_OUTGOING, policy.iap2InitialMaxOutgoing)
            assertFalse(policy.waitForIap2PeerMarker)
            assertFalse(policy.keepNetworkSessionDuringSetupHandoffOnBluetoothLoss)
            assertEquals(preset != VehiclePreset.GENERIC, policy.claimScreenOnExplicitStart)
            assertEquals(
                preset.name,
                ReceiverCompatibility.BluetoothLossAction.END_SESSION,
                ReceiverCompatibility.bluetoothLossAction(
                    policy,
                    videoRunning = false,
                    networkHandoffReady = false,
                    setupHandoffStarted = true,
                ),
            )
        }
    }

    @Test
    fun arrizo8HintMatchesTheObservedCheryIdentity() {
        val observed = ReceiverProfile.Signals(manufacturer = " chery ", model = "TIGGO ", srcvers = " 320.17.7")
        val policy = ReceiverCompatibility.resolve(observed)
        assertTrue(policy.arrizo8ConnectWindowHint)
        listOf(
            observed.copy(manufacturer = "OTHER"),
            observed.copy(model = "OTHER"),
            observed.copy(srcvers = "320.17.8"),
            observed.copy(srcvers = null),
        ).forEach { assertFalse(ReceiverCompatibility.resolve(it).arrizo8ConnectWindowHint) }
        assertTrue(
            "手动车型只改适配开关，不改车型提示",
            ReceiverCompatibility.resolve(observed, preset = VehiclePreset.GENERIC).arrizo8ConnectWindowHint,
        )
    }

    @Test
    fun registeredCheryLayoutTakesPriorityOverPhysicalInference() {
        val info =
            mapOf(
                "manufacturer" to "CHERY",
                "model" to "Tiggo",
                "sourceVersion" to "320.17.7",
                "displays" to listOf(widePhysicalDisplay),
            )
        for (preset in listOf(VehiclePreset.AUTO, VehiclePreset.CHERY)) {
            assertEquals(Layout(1920 to 720, Layout.Kind.REGISTERED), physicalLayout(info, preset))
        }
        assertNull(physicalLayout(info, VehiclePreset.GENERIC))
        assertEquals(Layout.Kind.CANDIDATE, physicalLayout(info + ("sourceVersion" to "490.0"))?.kind)
    }

    @Test
    fun physicalEstimateIsDiagnosticUntilTheExactReceiverAndGeometryAreRegistered() {
        val profile = ReceiverCompatibility.PhysicalLayoutProfile("test maker", "test model", "510.0", "f1", 1280 to 720, 243.0 to 91.0)
        val info =
            mapOf(
                "manufacturer" to "Test Maker",
                "model" to "Test Model",
                "sourceVersion" to "510.0",
                "firmwareRevision" to "F1",
                "displays" to listOf(widePhysicalDisplay),
            )
        val candidate = Layout(1922 to 720, Layout.Kind.CANDIDATE)
        assertEquals(candidate, physicalLayout(info))
        assertEquals(Layout(1922 to 720, Layout.Kind.VERIFIED_PHYSICAL), physicalLayout(info, verified = setOf(profile)))
        assertEquals(candidate, physicalLayout(info + ("firmwareRevision" to "F2"), verified = setOf(profile)))
        assertEquals(
            Layout.Kind.CANDIDATE,
            physicalLayout(
                info + ("displays" to listOf(widePhysicalDisplay + ("widthPhysical" to 244L))),
                verified = setOf(profile),
            )?.kind,
        )
    }

    @Test
    fun explicitDisplayPoliciesTakePriorityOverPhysicalInference() {
        val info = mapOf("displays" to listOf(widePhysicalDisplay))
        val displayVariants =
            listOf(
                widePhysicalDisplay + ("viewAreas" to listOf(mapOf("widthPixels" to 1280L, "heightPixels" to 720L))),
                widePhysicalDisplay + ("initialViewArea" to 0L),
                widePhysicalDisplay + ("viewAreas" to "malformed"),
            )
        for (display in displayVariants) {
            assertNull(physicalLayout(info + ("displays" to listOf(display))))
        }
        assertNull(physicalLayout(info, viewAreasEnabled = true))
        assertNull(physicalLayout(info + ("displayPanels" to listOf(mapOf("widthPixels" to 1920L, "heightPixels" to 720L)))))
        assertNull(physicalLayout(info + ("displays" to listOf(widePhysicalDisplay, widePhysicalDisplay))))
        assertNull(physicalLayout(info, VehiclePreset.MERCEDES_MB_E))
        assertNull(physicalLayout(info, signals = winPlay))
        assertNull(physicalLayout(info, signals = diPlay))
        assertNull(
            physicalLayout(
                info,
                signals = ReceiverProfile.Signals(manufacturer = "SAIC", model = "ROEWE", srcvers = "490.0"),
            ),
        )
    }

    @Test
    fun physicalEstimateRequiresAWiderValidCanvasWithinExistingLimits() {
        val variants =
            listOf(
                widePhysicalDisplay - "widthPhysical",
                widePhysicalDisplay + ("heightPhysical" to 0L),
                widePhysicalDisplay + ("widthPhysical" to Double.NaN),
                widePhysicalDisplay + ("widthPhysical" to 2000L),
                widePhysicalDisplay + ("widthPixels" to 1920L),
                widePhysicalDisplay + ("widthPixels" to 1280.5),
                widePhysicalDisplay + ("heightPixels" to 3000L),
            )
        for (display in variants) {
            assertNull(physicalLayout(mapOf("displays" to listOf(display))))
        }
    }

    private val widePhysicalDisplay =
        mapOf("widthPixels" to 1280L, "heightPixels" to 720L, "widthPhysical" to 243L, "heightPhysical" to 91L)

    private fun physicalLayout(
        info: Map<*, *>,
        preset: VehiclePreset = VehiclePreset.AUTO,
        signals: ReceiverProfile.Signals = ReceiverProfile.Signals(),
        viewAreasEnabled: Boolean = false,
        verified: Set<ReceiverCompatibility.PhysicalLayoutProfile> = emptySet(),
    ): Layout? =
        ReceiverCompatibility.carWithLayout(
            info,
            ReceiverCompatibility.resolve(signals, preset = preset, transcodeOnGeometryMismatch = false),
            viewAreasEnabled = viewAreasEnabled,
            preset = preset,
            verifiedPhysicalLayouts = verified,
        )

    @Test
    fun timeoutAndResetNeverAuthorizePlaintextOrUnknownBluetoothRetirement() {
        listOf(winPlay, mib3, ReceiverProfile.Signals()).forEach { signals ->
            val decision = failedPairing(signals)
            assertFalse(decision.useBtRetireHack)
            assertFalse(decision.usePlainSession)
        }
        assertTrue(failedPairing(diPlay).useBtRetireHack)
        assertFalse(failedPairing(diPlay).usePlainSession)
    }

    @Test
    fun forbiddenPairingBlocksEveryFallbackIncludingKnownBenchException() {
        listOf(winPlay, diPlay, mib3, ReceiverProfile.Signals()).forEach { signals ->
            val decision = failedPairing(signals, forbidden = true, unsupported = true)
            assertFalse(decision.useBtRetireHack)
            assertFalse(decision.usePlainSession)
        }
    }

    @Test
    fun explicitUnsupportedPairingPermitsPlainSession() {
        assertTrue(failedPairing(ReceiverProfile.Signals(), unsupported = true).usePlainSession)
        assertTrue(failedPairing(ReceiverProfile.Signals(features = 0)).usePlainSession)
    }

    @Test
    fun audioMemoryIsScopedToFirmwareStackAndCapabilities() {
        val original = ReceiverCompatibility.resolve(winPlay, "102|media|8388608", "receiver-a").memoryKey
        assertNotEquals(
            original,
            ReceiverCompatibility.resolve(winPlay.copy(firmwareVersion = "1.3.0"), "102|media|8388608", "receiver-a").memoryKey,
        )
        assertNotEquals(
            original,
            ReceiverCompatibility.resolve(winPlay.copy(srcvers = "951.1"), "102|media|8388608", "receiver-a").memoryKey,
        )
        assertNotEquals(original, ReceiverCompatibility.resolve(winPlay, "100|media|32768", "receiver-a").memoryKey)
        assertNotEquals(original, ReceiverCompatibility.resolve(winPlay, "102|media|8388608", "receiver-b").memoryKey)
        assertEquals(
            original,
            ReceiverCompatibility.resolve(winPlay.copy(name = "renamed-device"), "102|media|8388608", "receiver-a").memoryKey,
        )
        assertNull(ReceiverCompatibility.resolve(winPlay).memoryKey)
        assertNull(ReceiverCompatibility.resolve(ReceiverProfile.Signals(name = "unknown-receiver")).memoryKey)
    }

    @Test
    fun switchingReceiverNeverKeepsPreviousSoftwareRules() {
        ReceiverCompatibility.resolve(winPlay)
        val unknown = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        assertEquals(ReceiverCompatibility.Family.GENERIC, unknown.family)
        assertFalse(unknown.requiresRealBluetoothIdentity)
        assertFalse(unknown.allowBluetoothRetireRetry)
        assertEquals(ReceiverCompatibility.BluetoothRole.KEEP_DURING_BRINGUP, unknown.bluetoothRole)
    }

    @Test
    fun policyDiagnosticsDoNotContainRawDeviceIdentity() {
        val policy = ReceiverCompatibility.resolve(winPlay.copy(name = "private-hotspot", manufacturer = "AA:BB:CC:DD:EE:FF"))
        val text = ReceiverCompatibility.describe(policy)
        assertFalse(text.contains("private-hotspot"))
        assertFalse(text.contains("AA:BB:CC:DD:EE:FF"))
        assertTrue(text.contains("protocol.pair_and_encrypt"))
        // issue #127：支持报告里应能直接看到出画协商策略是否开启。
        assertTrue("诊断行应包含 vehicleResolution=true", text.contains("vehicleResolution=true"))
    }

    private fun failedPairing(
        signals: ReceiverProfile.Signals,
        forbidden: Boolean = false,
        unsupported: Boolean = false,
    ): ReceiverCompatibility.PairingFallback =
        ReceiverCompatibility.pairingFallback(
            ReceiverCompatibility.resolve(signals),
            keysEstablished = false,
            noPairing = false,
            pairSetupRejected = false,
            pairingForbidden = forbidden,
            attemptedPairing = true,
            pairingUnsupported = unsupported,
        )

    @Test
    fun onlyVolkswagenModelsReconnectOnStreamingInvites() {
        val id7 =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(model = "VW4131", manufacturer = "Volkswagen", srcvers = "320.17.7"),
            )
        assertTrue(id7.reconnectOnStreamingInvite)
        assertTrue(id7.rules.contains("vw.streaming-invite-reconnect"))
        val passat =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(model = "VW4211", manufacturer = "Toppower", srcvers = "320.17.3"),
            )
        assertTrue(passat.reconnectOnStreamingInvite)
        for (other in listOf(
            winPlay,
            diPlay,
            mib3,
            ReceiverProfile.Signals(model = "Tiggo", manufacturer = "CHERY", srcvers = "320.17.7"),
        )) {
            val policy = ReceiverCompatibility.resolve(other)
            assertFalse(policy.reconnectOnStreamingInvite)
            assertFalse(policy.rules.contains("vw.streaming-invite-reconnect"))
        }
        assertFalse(ReceiverCompatibility.resolve(ReceiverProfile.Signals(model = "VW")).reconnectOnStreamingInvite)
        assertFalse(ReceiverCompatibility.resolve(ReceiverProfile.Signals(model = "VW41310")).reconnectOnStreamingInvite)
        assertFalse(ReceiverCompatibility.resolve(ReceiverProfile.Signals()).reconnectOnStreamingInvite)
    }

    /**
     * issue #230：Volkswagen ID MEB 的 32B 首帧会让 iAP2 停 ACK。只有已登记身份与 `VWxxxx`
     * 型号前缀改走 20B 首试；未知和邻近型号仍保持测试台 32B 基线，由通用静默轮换兜底。
     */
    @Test
    fun legacyMfi20FirstCoversVolkswagenIdentityWithoutLeakingToUnknownReceivers() {
        val idMeb =
            ReceiverProfile.Signals(
                name = "VW BT 7094",
                model = "VW3161",
                manufacturer = "Volkswagen",
            )
        val passat = ReceiverProfile.Signals(model = "VW4211", manufacturer = "Toppower")
        assertTrue(ReceiverCompatibility.resolve(idMeb).preferLegacyMfi20First)
        assertTrue(ReceiverCompatibility.resolve(passat).preferLegacyMfi20First)
        assertTrue(ReceiverCompatibility.resolve(mib3).preferLegacyMfi20First)

        listOf(
            ReceiverProfile.Signals(),
            ReceiverProfile.Signals(model = "iDrive", manufacturer = "BMW"),
            ReceiverProfile.Signals(model = "VW", manufacturer = "Unknown"),
            ReceiverProfile.Signals(model = "VW41310", manufacturer = "Unknown"),
            ReceiverProfile.Signals(model = "XVW3161", manufacturer = "Unknown"),
            ReceiverProfile.Signals(model = "OTHER", manufacturer = "Volkswagen Group"),
        ).forEach { signals ->
            assertFalse("不应把未核验身份纳入 20B 首试：$signals", ReceiverCompatibility.resolve(signals).preferLegacyMfi20First)
        }

        assertTrue(ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.VOLKSWAGEN).preferLegacyMfi20First)
        assertFalse(ReceiverCompatibility.resolve(idMeb, preset = VehiclePreset.GENERIC).preferLegacyMfi20First)
    }

    @Test
    fun sdpAdjustmentRequiresTheManualIdrive8Preset() {
        val reported = ReceiverProfile.Signals(name = "BMW", model = "MGU-44", manufacturer = "BMW Group")
        val unknown = ReceiverProfile.Signals()
        val observed =
            listOf(
                reported,
                ReceiverProfile.Signals(name = "BMW 12345"),
                ReceiverProfile.Signals(model = "MGU21", manufacturer = "BMW Group"),
                ReceiverProfile.Signals(model = "iDrive 7", manufacturer = "BMW Group"),
                ReceiverProfile.Signals(model = "VW4131", manufacturer = "Volkswagen"),
                ReceiverProfile.Signals(model = "Tiggo", manufacturer = "CHERY"),
                unknown,
            )
        val otherPresets = VehiclePreset.entries - VehiclePreset.BMW_IDRIVE_8
        observed.forEach { signals ->
            otherPresets.forEach { preset ->
                assertFalse(ReceiverCompatibility.resolve(signals, preset = preset).adjustSdpSlots)
            }
        }
        listOf(reported, unknown).forEach { signals ->
            val auto = ReceiverCompatibility.resolve(signals, preset = VehiclePreset.AUTO)
            val manual = ReceiverCompatibility.resolve(signals, preset = VehiclePreset.BMW_IDRIVE_8)
            assertEquals(
                auto.copy(adjustSdpSlots = true, rules = auto.rules + "manual.bmw-idrive-8.adjust-sdp-slots"),
                manual,
            )
        }
    }

    @Test
    fun idrive8SdpPresetKeepsTheObservedAirPlayProfileScoped() {
        val observed = ReceiverProfile.Signals(model = "MGU-44", manufacturer = "BMW Group")
        val policy = ReceiverCompatibility.resolve(observed, preset = VehiclePreset.AUTO)
        assertTrue(policy.claimScreenWhenVideoReady)
        assertFalse(policy.refreshWifiConfiguration)
        assertEquals(32, policy.pinnedMfiChallengeLength)

        listOf(
            observed.copy(model = "MGU21"),
            observed.copy(model = "iDrive 8"),
            observed.copy(manufacturer = null),
        ).forEach { signals ->
            val manual = ReceiverCompatibility.resolve(signals, preset = VehiclePreset.BMW_IDRIVE_8)
            assertTrue(manual.adjustSdpSlots)
            assertFalse(manual.claimScreenWhenVideoReady)
            assertTrue(manual.refreshWifiConfiguration)
            assertNull(manual.pinnedMfiChallengeLength)
        }
    }

    // ---- Phase 2e：回屏策略只由「手动大众 + 保存值 + context 可用」决定 ----

    @Test
    fun screenReturnMatrixCoversAllPresetsWithLazyPreferenceRead() {
        assertEquals(
            "车型预设清单变化必须同步更新回屏资格矩阵",
            setOf(
                VehiclePreset.AUTO,
                VehiclePreset.GENERIC,
                VehiclePreset.CHERY,
                VehiclePreset.VOLKSWAGEN,
                VehiclePreset.WINPLAY,
                VehiclePreset.DIPLAY,
                VehiclePreset.CLASSIC_MIB3,
                VehiclePreset.TRUMPCHI_GS3_IAP2_WINDOW,
                VehiclePreset.MERCEDES_MB_E,
                VehiclePreset.BMW_IDRIVE_8,
                VehiclePreset.FENGLANDA_2024,
            ),
            VehiclePreset.entries.toSet(),
        )
        val base = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        VehiclePreset.entries.forEach { preset ->
            var reads = 0
            val overlaid =
                ReceiverCompatibility.withScreenReturnPreference(base, preset) {
                    reads++
                    ScreenReturnStrategy.DISCONNECT_AFTER_FAILURES
                }
            if (preset == VehiclePreset.VOLKSWAGEN) {
                assertEquals("手动大众必须采用保存值", ScreenReturnStrategy.DISCONNECT_AFTER_FAILURES, overlaid.screenReturn)
                assertEquals("手动大众只读一次偏好", 1, reads)
            } else {
                assertEquals("$preset 必须为 OFF", ScreenReturnStrategy.OFF, overlaid.screenReturn)
                assertEquals("$preset 不得调用惰性偏好读取", 0, reads)
            }
        }
        // context 不可用时 Controller 的回调直接返回 OFF，兼容层不额外读 prefs。
        val noContext = ReceiverCompatibility.withScreenReturnPreference(base, VehiclePreset.VOLKSWAGEN) { ScreenReturnStrategy.OFF }
        assertEquals(ScreenReturnStrategy.OFF, noContext.screenReturn)
    }

    @Test
    fun screenReturnIgnoresDetectedManufacturerAndAutoMode() {
        val observed =
            listOf(
                ReceiverProfile.Signals(),
                ReceiverProfile.Signals(model = "Tiggo", manufacturer = "CHERY"),
                ReceiverProfile.Signals(model = "VW4131", manufacturer = "Volkswagen"),
                ReceiverProfile.Signals(model = "VW4211", manufacturer = "Toppower"),
            )
        observed.forEach { signals ->
            // 自动模式即使自报 VWxxxx，也不启用回屏策略，且不读取偏好。
            val auto = ReceiverCompatibility.resolve(signals, preset = VehiclePreset.AUTO)
            var reads = 0
            val overlaid =
                ReceiverCompatibility.withScreenReturnPreference(auto, VehiclePreset.AUTO) {
                    reads++
                    ScreenReturnStrategy.REBUILD_RETRY
                }
            assertEquals(ScreenReturnStrategy.OFF, overlaid.screenReturn)
            assertEquals(0, reads)
            // 邀请重连资格保持自动规则，与回屏偏好分开。
            assertEquals(signals.model?.startsWith("VW") == true, auto.reconnectOnStreamingInvite)
        }
        // 手动大众即使信号明确是别家车机，回屏仍按用户选择执行。
        val chery = ReceiverProfile.Signals(model = "Tiggo", manufacturer = "CHERY")
        val manual = ReceiverCompatibility.resolve(chery, preset = VehiclePreset.VOLKSWAGEN)
        val overlaid =
            ReceiverCompatibility.withScreenReturnPreference(manual, VehiclePreset.VOLKSWAGEN) {
                ScreenReturnStrategy.REBUILD_RETRY
            }
        assertEquals(ScreenReturnStrategy.REBUILD_RETRY, overlaid.screenReturn)
        assertTrue(manual.reconnectOnStreamingInvite)
        assertTrue("manual.volkswagen" in manual.rules)
    }

    @Test
    fun screenReturnOverlayLeavesEveryOtherPolicyFieldAlone() {
        val signalsList =
            listOf(winPlay, diPlay, mib3, ReceiverProfile.Signals(), ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"))
        VehiclePreset.entries.forEach { preset ->
            signalsList.forEach { signals ->
                val base = ReceiverCompatibility.resolve(signals, preset = preset)
                assertEquals("base policy 默认不回屏", ScreenReturnStrategy.OFF, base.screenReturn)
                val overlaid =
                    ReceiverCompatibility.withScreenReturnPreference(base, preset) {
                        ScreenReturnStrategy.REBUILD_RETRY
                    }
                val expected =
                    base.copy(
                        screenReturn =
                            if (preset == VehiclePreset.VOLKSWAGEN) {
                                ScreenReturnStrategy.REBUILD_RETRY
                            } else {
                                ScreenReturnStrategy.OFF
                            },
                    )
                assertEquals("preset=$preset signals=${signals.model}", expected, overlaid)
                assertEquals(base.rules, overlaid.rules)
                assertEquals(base.memoryKey, overlaid.memoryKey)
                assertEquals(base.reconnectOnStreamingInvite, overlaid.reconnectOnStreamingInvite)
                assertEquals(ReceiverCompatibility.describe(base), ReceiverCompatibility.describe(overlaid))
                assertFalse("describe 不得追加回屏字段", ReceiverCompatibility.describe(overlaid).contains("screenReturn"))
            }
        }
    }

    @Test
    fun bicvAutoRequestCarplayUiIsLimitedToObservedMicaReceiver() {
        val bicv =
            ReceiverProfile.Signals(
                manufacturer = "Bicv",
                model = "GSE,EV3,SUV",
                srcvers = "475.8.3",
                firmwareVersion = "MICA3A01",
            )
        val policy = ReceiverCompatibility.resolve(bicv)

        assertTrue(policy.autoRequestCarplayUi)
        assertFalse(policy.reassertCarplayUiWhenPhoneOwns)
        assertTrue(policy.rules.contains("bicv.gse-ev3.475.8.3.auto-request-ui"))

        for (signals in listOf(
            bicv.copy(srcvers = "475.8.4"),
            bicv.copy(model = "GSE,EV3"),
            bicv.copy(manufacturer = "other"),
            bicv.copy(firmwareVersion = "MICA3A02"),
            winPlay,
        )) {
            val other = ReceiverCompatibility.resolve(signals)
            assertFalse(other.autoRequestCarplayUi)
            assertFalse(other.reassertCarplayUiWhenPhoneOwns)
            assertFalse(other.rules.contains("bicv.gse-ev3.475.8.3.auto-request-ui"))
        }
        assertFalse(ReceiverCompatibility.resolve(bicv, preset = VehiclePreset.GENERIC).autoRequestCarplayUi)
    }

    @Test
    fun cadillacPoliciesAreLimitedToObservedGeneralMotorsSourceVersion() {
        val cadillac =
            ReceiverProfile.Signals(
                manufacturer = "General Motors",
                model = "myCadillac",
                srcvers = "320.17.3",
            )
        val policy = ReceiverCompatibility.resolve(cadillac)

        assertTrue(policy.autoRequestCarplayUi)
        assertTrue(policy.reassertCarplayUiWhenPhoneOwns)
        assertTrue(policy.skipScreenHidArming)
        assertTrue(policy.waitForVirtualIapProbe)
        assertTrue(policy.rules.contains("gm.cadillac.auto-request-ui"))
        assertFalse(policy.skipIapTunnel)
        assertTrue(policy.rules.contains("gm.cadillac.no-hid-arming"))
        assertTrue(policy.rules.contains("gm.cadillac.wait-for-iap-probe"))

        for (signals in listOf(
            cadillac.copy(model = "myChevrolet"),
            cadillac.copy(srcvers = "320.17.2"),
            cadillac.copy(srcvers = "320.17.4"),
            cadillac.copy(srcvers = null),
            cadillac.copy(manufacturer = "Other Motors"),
        )) {
            val other = ReceiverCompatibility.resolve(signals)
            assertFalse(other.autoRequestCarplayUi)
            assertFalse(other.skipScreenHidArming)
            assertFalse(other.skipIapTunnel)
            assertFalse(other.waitForVirtualIapProbe)
            assertFalse(other.rules.any { it.startsWith("gm.cadillac.") })
        }
        assertFalse(ReceiverCompatibility.resolve(cadillac, preset = VehiclePreset.GENERIC).autoRequestCarplayUi)
        assertFalse(ReceiverCompatibility.resolve(cadillac, preset = VehiclePreset.GENERIC).skipIapTunnel)
    }

    @Test
    fun transcodeFromStartIsLimitedToObservedSaicRoewe490Receiver() {
        val roeweIap2 =
            ReceiverProfile.Signals(
                manufacturer = "SAIC",
                model = "ROEWE",
                srcvers = "490.0",
            )
        val roeweInfo =
            roeweIap2.copy(
                manufacturer = "Saicmotor Passenger Vehicle Co. Ltd.",
            )
        for (signals in listOf(roeweIap2, roeweInfo)) {
            val policy = ReceiverCompatibility.resolve(signals)
            assertFalse(policy.offerHevc)
            assertTrue(policy.transcodeFromStart)
            assertTrue(policy.rules.contains("saic.roewe.490.0.transcode-from-start"))
            assertEquals(ScreenReturnStrategy.NO_REBUILD, policy.screenReturn)
            assertFalse(policy.rebuildScreenOnResourceReturn)
            assertTrue(policy.rules.contains("saic.roewe.490.0.no-screen-rebuild"))
            val overlaid =
                ReceiverCompatibility.withScreenReturnPreference(policy, VehiclePreset.AUTO) {
                    error("非手动大众不得读取回屏偏好")
                }
            assertEquals(ScreenReturnStrategy.NO_REBUILD, overlaid.screenReturn)
            assertFalse(overlaid.rebuildScreenOnResourceReturn)
        }
        for (signals in listOf(
            roeweInfo.copy(srcvers = "490.1"),
            roeweInfo.copy(model = "MG"),
            roeweInfo.copy(manufacturer = "Other"),
            winPlay,
        )) {
            val other = ReceiverCompatibility.resolve(signals)
            assertFalse(other.transcodeFromStart)
            assertFalse(other.rules.contains("saic.roewe.490.0.transcode-from-start"))
            assertEquals(ScreenReturnStrategy.OFF, other.screenReturn)
            assertFalse(other.rebuildScreenOnResourceReturn)
            assertFalse(other.rules.contains("saic.roewe.490.0.no-screen-rebuild"))
        }
        val generic = ReceiverCompatibility.resolve(roeweInfo, preset = VehiclePreset.GENERIC)
        assertFalse(generic.transcodeFromStart)
        assertEquals(ScreenReturnStrategy.OFF, generic.screenReturn)
        assertFalse(generic.rebuildScreenOnResourceReturn)

        val vwBase = ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.VOLKSWAGEN)
        assertFalse(vwBase.rebuildScreenOnResourceReturn)
        val vwNoRebuild =
            ReceiverCompatibility.withScreenReturnPreference(vwBase, VehiclePreset.VOLKSWAGEN) {
                ScreenReturnStrategy.NO_REBUILD
            }
        assertEquals(ScreenReturnStrategy.NO_REBUILD, vwNoRebuild.screenReturn)
        assertFalse(vwNoRebuild.rebuildScreenOnResourceReturn)

        val mercedes =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(manufacturer = "Mercedes-Benz", model = "MB_E-P-4"),
                preset = VehiclePreset.MERCEDES_MB_E,
            )
        assertTrue(mercedes.rebuildScreenOnResourceReturn)
    }

    @Test
    fun transcodeOnGeometryMismatchIsOptInAndClearedByGenericPreset() {
        val defaultPolicy = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        assertFalse(defaultPolicy.transcodeOnGeometryMismatch)
        assertFalse("compat.transcode-on-geometry-mismatch" in defaultPolicy.rules)

        val enabled = ReceiverCompatibility.resolve(ReceiverProfile.Signals(), transcodeOnGeometryMismatch = true)
        assertTrue(enabled.transcodeOnGeometryMismatch)
        assertTrue("compat.transcode-on-geometry-mismatch" in enabled.rules)

        val generic =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(),
                preset = VehiclePreset.GENERIC,
                transcodeOnGeometryMismatch = true,
            )
        assertFalse(generic.transcodeOnGeometryMismatch)
        assertFalse("compat.transcode-on-geometry-mismatch" in generic.rules)
        assertTrue("manual.generic" in generic.rules)
    }

    @Test
    fun teardownScreenOnUserReturnIsOptInClearedByGenericAndDisabledByNoRebuild() {
        val defaultPolicy = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        assertFalse(defaultPolicy.teardownScreenOnUserReturn)
        assertFalse("compat.teardown-screen-on-user-return" in defaultPolicy.rules)

        // Unknown receiver, other brand and software receiver all follow the same user switch (no identity predicate).
        val unknown = ReceiverCompatibility.resolve(ReceiverProfile.Signals(), teardownScreenOnUserReturn = true)
        assertTrue(unknown.teardownScreenOnUserReturn)
        assertTrue("compat.teardown-screen-on-user-return" in unknown.rules)

        val mercedes =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(manufacturer = "Mercedes-Benz", model = "MB_E-P-4"),
                preset = VehiclePreset.MERCEDES_MB_E,
                teardownScreenOnUserReturn = true,
            )
        assertTrue(mercedes.teardownScreenOnUserReturn)
        assertTrue("compat.teardown-screen-on-user-return" in mercedes.rules)

        val chery =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo", srcvers = "320.17.7"),
                preset = VehiclePreset.CHERY,
                teardownScreenOnUserReturn = true,
            )
        assertTrue(chery.teardownScreenOnUserReturn)
        assertTrue("compat.teardown-screen-on-user-return" in chery.rules)

        val winPlay =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(
                    name = "WinPlay",
                    model = "WinPlay",
                    manufacturer = "Roylyl",
                    externalAccessoryProtocols = setOf("io.github.roylyl.winplay"),
                    firmwareVersion = "1.2.4",
                ),
                preset = VehiclePreset.WINPLAY,
                teardownScreenOnUserReturn = true,
            )
        assertTrue(winPlay.teardownScreenOnUserReturn)
        assertTrue("compat.teardown-screen-on-user-return" in winPlay.rules)

        val generic =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(),
                preset = VehiclePreset.GENERIC,
                teardownScreenOnUserReturn = true,
            )
        assertFalse(generic.teardownScreenOnUserReturn)
        assertFalse("compat.teardown-screen-on-user-return" in generic.rules)
        assertTrue("manual.generic" in generic.rules)

        val roeweBase =
            ReceiverCompatibility.resolve(
                ReceiverProfile.Signals(manufacturer = "SAIC", model = "ROEWE", srcvers = "490.0"),
                teardownScreenOnUserReturn = true,
            )
        assertTrue(roeweBase.teardownScreenOnUserReturn)
        assertEquals(ScreenReturnStrategy.NO_REBUILD, roeweBase.screenReturn)
        val roewe =
            ReceiverCompatibility.withScreenReturnPreference(roeweBase, VehiclePreset.AUTO) {
                ScreenReturnStrategy.OFF
            }
        assertEquals(ScreenReturnStrategy.NO_REBUILD, roewe.screenReturn)
        assertFalse("NO_REBUILD must disable user-return teardown", roewe.teardownScreenOnUserReturn)
        assertFalse(roewe.rebuildScreenOnResourceReturn)

        val vwNoRebuild =
            ReceiverCompatibility.withScreenReturnPreference(
                ReceiverCompatibility.resolve(
                    ReceiverProfile.Signals(),
                    preset = VehiclePreset.VOLKSWAGEN,
                    teardownScreenOnUserReturn = true,
                ),
                VehiclePreset.VOLKSWAGEN,
            ) { ScreenReturnStrategy.NO_REBUILD }
        assertFalse(vwNoRebuild.teardownScreenOnUserReturn)
        assertFalse(vwNoRebuild.rebuildScreenOnResourceReturn)
    }

    @Test
    fun automaticAspectTranscodeIsPolicyControlledAndExcludesSoftwareReceivers() {
        val hardware = ReceiverCompatibility.resolve(ReceiverProfile.Signals())
        assertTrue(hardware.transcodeOnAspectMismatch)
        assertFalse(ReceiverCompatibility.resolve(winPlay).transcodeOnAspectMismatch)
        assertFalse(ReceiverCompatibility.resolve(diPlay).transcodeOnAspectMismatch)
        assertEquals(
            false,
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.WINPLAY).transcodeOnAspectMismatch,
        )
        assertEquals(
            false,
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.DIPLAY).transcodeOnAspectMismatch,
        )
        assertEquals(
            false,
            ReceiverCompatibility.resolve(ReceiverProfile.Signals(), preset = VehiclePreset.GENERIC).transcodeOnAspectMismatch,
        )
    }
}
